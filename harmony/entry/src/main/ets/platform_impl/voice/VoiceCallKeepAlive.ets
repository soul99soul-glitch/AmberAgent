// VoiceCallKeepAlive.ets — 鸿蒙语音通话锁屏不断连与后台音频保活协调器
// 统一管理两层保活能力：
// 1. 通过 BackgroundGenerationKeepAlive 协调 UIAbility 唯一长时任务（audioRecording + audioPlayback），
//    与 AI 生成保活（dataTransfer）和平共存，不互相顶掉、不因单轮回复结束或切回前台而提前释放。
// 2. 轻量 AVSession（@kit.AVSessionKit，优先 voice_call，异常时兜底 audio），满足鸿蒙后台音频播控校验，
//    挂断/失败/销毁时 100% 释放，防止后台残留或锁屏中断。

import { avSession } from '@kit.AVSessionKit';
import { wantAgent } from '@kit.AbilityKit';
import type { Context, Want } from '@kit.AbilityKit';
import type { WantAgent } from '@ohos.wantAgent';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { getAppBundleName } from '../ProductIdentity.ets';
import {
  setVoiceCallContinuousTaskActive,
  voiceCallContinuousTaskHeld,
} from '../BackgroundGenerationKeepAlive.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.VoiceKeepAlive';
const AV_SESSION_TAG: string = 'AmberVoiceCall';
const AV_SESSION_ASSET_ID: string = 'amber_voice_call';

export interface VoiceCallKeepAliveOptions {
  title: string;
  conversationId?: string;
  muted?: boolean;
  onHangUp?: () => void;
  onToggleMute?: () => void;
}

type ActiveSessionKind = 'voice_call' | 'audio' | '';

let currentCall: VoiceCallKeepAliveOptions | null = null;
let currentContext: Context | null = null;
let currentMuted: boolean = false;

let activeSession: avSession.AVSession | null = null;
let activeSessionKind: ActiveSessionKind = '';
let operationTail: Promise<void> = Promise.resolve();

export const voiceCallKeepAliveActive = (owner?: VoiceCallKeepAliveOptions): boolean =>
  currentCall !== null && (owner === undefined || currentCall === owner) && voiceCallContinuousTaskHeld();
export const voiceCallAvSessionActive = (): boolean => activeSession !== null;

const resolveContext = (context?: Context | null): Context | null => {
  if (context !== undefined && context !== null) return context;
  const stored: Context | undefined = AppStorage.get<Context>('abilityContext');
  return stored !== undefined ? stored : currentContext;
};

const buildVoiceLaunchWantAgent = (conversationId: string): Promise<WantAgent> => {
  const parameters: Record<string, string> = {};
  if (conversationId.length > 0) {
    parameters['conversationId'] = conversationId;
  }
  const want: Want = {
    bundleName: getAppBundleName(),
    abilityName: 'EntryAbility',
    parameters: parameters,
  };
  return wantAgent.getWantAgent({
    wants: [want],
    actionType: wantAgent.OperationType.START_ABILITY,
    requestCode: 990004,
    actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG],
  });
};

const destroySessionSafely = async (
  session: avSession.AVSession,
  kind: ActiveSessionKind,
): Promise<void> => {
  try {
    if (kind === 'voice_call') {
      session.off('hangUp');
      session.off('toggleCallMute');
    } else if (kind === 'audio') {
      session.off('stop');
    }
  } catch (_e) {
    // 忽略清理期取消监听异常
  }
  try {
    await session.deactivate();
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession deactivate failed: %{public}s', String(err));
  }
  try {
    await session.destroy();
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession destroy failed: %{public}s', String(err));
  }
};

const configureVoiceCallSession = async (
  session: avSession.AVSession,
  call: VoiceCallKeepAliveOptions,
): Promise<void> => {
  try {
    const metadata: avSession.CallMetadata = { name: call.title.trim() || 'Amber 语音通话' };
    await session.setCallMetadata(metadata);
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession setCallMetadata skipped: %{public}s', String(err));
  }
  try {
    const callState: avSession.AVCallState = {
      state: avSession.CallState.CALL_STATE_ACTIVE,
      muted: currentMuted,
    };
    await session.setAVCallState(callState);
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession setAVCallState skipped: %{public}s', String(err));
  }
  try {
    const launchAgent: WantAgent = await buildVoiceLaunchWantAgent(call.conversationId ?? '');
    await session.setLaunchAbility(launchAgent);
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession setLaunchAbility skipped: %{public}s', String(err));
  }
  try {
    session.on('hangUp', (): void => {
      if (currentCall === call && activeSession === session) call.onHangUp?.();
    });
    session.on('toggleCallMute', (): void => {
      if (currentCall === call && activeSession === session) call.onToggleMute?.();
    });
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession voice_call listener skipped: %{public}s', String(err));
  }
};

const configureAudioFallbackSession = async (
  session: avSession.AVSession,
  call: VoiceCallKeepAliveOptions,
): Promise<void> => {
  try {
    const metadata: avSession.AVMetadata = {
      assetId: AV_SESSION_ASSET_ID,
      title: call.title.trim() || 'Amber 语音通话',
      artist: 'Amber',
    };
    await session.setAVMetadata(metadata);
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession setAVMetadata skipped: %{public}s', String(err));
  }
  try {
    const playbackState: avSession.AVPlaybackState = {
      state: avSession.PlaybackState.PLAYBACK_STATE_PLAY,
    };
    await session.setAVPlaybackState(playbackState);
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession setAVPlaybackState skipped: %{public}s', String(err));
  }
  try {
    const launchAgent: WantAgent = await buildVoiceLaunchWantAgent(call.conversationId ?? '');
    await session.setLaunchAbility(launchAgent);
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession setLaunchAbility skipped: %{public}s', String(err));
  }
  try {
    session.on('stop', (): void => {
      if (currentCall === call && activeSession === session) call.onHangUp?.();
    });
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession audio listener skipped: %{public}s', String(err));
  }
};

const tryActivateSession = async (
  context: Context, call: VoiceCallKeepAliveOptions, kind: 'voice_call' | 'audio',
): Promise<boolean> => {
  let session: avSession.AVSession | null = null;
  try {
    session = await avSession.createAVSession(context, AV_SESSION_TAG, kind);
    if (currentCall === call) {
      if (kind === 'voice_call') await configureVoiceCallSession(session, call);
      else await configureAudioFallbackSession(session, call);
    }
    if (currentCall === call) {
      await session.activate();
      if (currentCall === call) {
        activeSession = session;
        activeSessionKind = kind;
        return true;
      }
    }
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'AVSession %{public}s failed: %{public}s', kind, String(err));
  }
  if (session !== null) await destroySessionSafely(session, kind);
  return false;
};

const activateAvSession = async (context: Context, call: VoiceCallKeepAliveOptions): Promise<void> => {
  if (!canIUse('SystemCapability.Multimedia.AVSession.Core')) return;
  if (!await tryActivateSession(context, call, 'voice_call') && currentCall === call) {
    await tryActivateSession(context, call, 'audio');
  }
};

const releaseAvSessionIfHeld = async (): Promise<void> => {
  const existing: avSession.AVSession | null = activeSession;
  const kind: ActiveSessionKind = activeSessionKind;
  activeSession = null;
  activeSessionKind = '';
  if (existing !== null) {
    await destroySessionSafely(existing, kind);
    hilog.info(DOMAIN, TAG, 'AVSession released kind=%{public}s', kind);
  }
};

const enqueueVoiceKeepAlive = (work: () => Promise<void>): Promise<void> => {
  const run: Promise<void> = operationTail.then(work);
  operationTail = run.then((): void => {}, (): void => {});
  return run;
};

export const acquireVoiceCallKeepAlive = (
  context: Context | null | undefined,
  options: VoiceCallKeepAliveOptions,
): Promise<void> => {
  const previousContext: Context | null = currentCall === null ? null : currentContext;
  const resolved: Context | null = resolveContext(context);
  currentContext = resolved;
  currentCall = options;
  currentMuted = options.muted ?? false;

  return enqueueVoiceKeepAlive(async (): Promise<void> => {
    if (currentCall !== options || resolved === null) return;
    await releaseAvSessionIfHeld();
    if (previousContext !== null) await setVoiceCallContinuousTaskActive(previousContext, false);
    if (currentCall !== options) return;
    await activateAvSession(resolved, options);
    if (currentCall === options) {
      await setVoiceCallContinuousTaskActive(resolved, true, options.conversationId ?? '');
    }
  });
};

export const updateVoiceCallKeepAliveMuted = (muted: boolean, owner?: VoiceCallKeepAliveOptions): Promise<void> => {
  const call: VoiceCallKeepAliveOptions | null = currentCall;
  if (call === null || (owner !== undefined && call !== owner)) return Promise.resolve();
  currentMuted = muted;
  return enqueueVoiceKeepAlive(async (): Promise<void> => {
    if (currentCall !== call || activeSession === null || activeSessionKind !== 'voice_call') return;
    try {
      const callState: avSession.AVCallState = {
        state: avSession.CallState.CALL_STATE_ACTIVE,
        muted: currentMuted,
      };
      await activeSession.setAVCallState(callState);
    } catch (err) {
      hilog.warn(DOMAIN, TAG, 'AVSession mute update skipped: %{public}s', String(err));
    }
  });
};

export const releaseVoiceCallKeepAlive = (
  context?: Context | null, owner?: VoiceCallKeepAliveOptions,
): Promise<void> => {
  if (owner !== undefined && currentCall !== owner) return Promise.resolve();
  const resolved: Context | null = currentContext ?? resolveContext(context);
  currentCall = null;
  currentContext = null;
  return enqueueVoiceKeepAlive(async (): Promise<void> => {
    await releaseAvSessionIfHeld();
    if (resolved !== null) await setVoiceCallContinuousTaskActive(resolved, false);
  });
};

export const disposeVoiceCallKeepAlive = (context: Context): Promise<void> => {
  if (currentContext !== null && currentContext !== context) return Promise.resolve();
  return releaseVoiceCallKeepAlive(context);
};
