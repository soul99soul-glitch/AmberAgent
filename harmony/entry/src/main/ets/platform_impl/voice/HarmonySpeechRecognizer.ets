// HarmonySpeechRecognizer.ets — Phase 2 语音识别适配器（@kit.CoreSpeechKit speechRecognizer）
// 负责动态申请 ohos.permission.MICROPHONE 并驱动实时语音流识别（含局部蹦字与句末回调）。

import { speechRecognizer } from '@kit.CoreSpeechKit';
import { abilityAccessCtrl, bundleManager, type common, type Permissions, type PermissionRequestResult } from '@kit.AbilityKit';
import type { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.VoiceASR';

interface RecognizerOption {
  enablePartialResult: boolean;
}

export interface HarmonySpeechRecognizerCallbacks {
  onPartialResult: (text: string, closeSegment: () => void) => void;
  onFinalResult: (text: string) => void;
  onError: (message: string) => void;
}

const selfTokenId = (): number => {
  const info: bundleManager.BundleInfo = bundleManager.getBundleInfoForSelfSync(
    bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_APPLICATION);
  return info.appInfo.accessTokenId;
};

const MICROPHONE_PERMISSION: Permissions = 'ohos.permission.MICROPHONE';

export const hasMicrophonePermission = (): boolean => {
  try {
    return abilityAccessCtrl.createAtManager().checkAccessTokenSync(selfTokenId(), MICROPHONE_PERMISSION)
      === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
  } catch (_e) {
    return false;
  }
};

export const ensureMicrophonePermission = async (): Promise<boolean> => {
  if (hasMicrophonePermission()) return true;
  const ctx: common.UIAbilityContext | undefined = AppStorage.get<common.UIAbilityContext>('abilityContext');
  if (ctx === undefined) return false;
  try {
    const result: PermissionRequestResult = await abilityAccessCtrl.createAtManager()
      .requestPermissionsFromUser(ctx, [MICROPHONE_PERMISSION]);
    return result.authResults.length > 0 && result.authResults[0] === 0;
  } catch (e) {
    const err: BusinessError = e as BusinessError;
    hilog.warn(DOMAIN, TAG, 'request MICROPHONE permission failed: %{public}s', err.message);
    return false;
  }
};

export class HarmonySpeechRecognizer {
  private engine: speechRecognizer.SpeechRecognitionEngine | null = null;
  private activeSessionId: string = '';
  private listening: boolean = false;
  private wantListening: boolean = false;
  private callbacks: HarmonySpeechRecognizerCallbacks | null = null;
  private restartTimer: number = -1;
  private seq: number = 0;
  private generation: number = 0;

  private endpointSilenceFloorMs: number = 0;

  setEndpointSilenceFloor(ms: number): void {
    this.endpointSilenceFloorMs = ms;
  }

  endpointDelayMs(baseMs: number): number {
    return Math.max(baseMs, this.endpointSilenceFloorMs);
  }

  async start(callbacks: HarmonySpeechRecognizerCallbacks): Promise<void> {
    if (!canIUse('SystemCapability.AI.SpeechRecognizer')) {
      throw new Error('当前设备不支持系统语音识别（CoreSpeechKit）');
    }
    const generation: number = ++this.generation;
    const granted: boolean = await ensureMicrophonePermission();
    if (generation !== this.generation) return;
    if (!granted) {
      throw new Error('未授予麦克风权限，请在系统设置中允许 Amber 使用麦克风后重试。');
    }
    await this.ensureEngine(generation);
    if (generation !== this.generation) return;
    this.callbacks = callbacks;
    this.wantListening = true;
    this.startSession();
  }

  stop(): void {
    this.generation++;
    this.wantListening = false;
    this.clearRestartTimer();
    const sid: string = this.activeSessionId;
    this.activeSessionId = '';
    this.listening = false;
    if (this.engine !== null && sid.length > 0) {
      try { this.engine.cancel(sid); } catch (_e) { /* already stopped */ }
    }
  }

  dispose(): void {
    this.stop();
    if (this.engine !== null) {
      try { this.engine.shutdown(); } catch (_e) { /* ignore */ }
      this.engine = null;
    }
    this.callbacks = null;
  }

  private clearRestartTimer(): void {
    if (this.restartTimer !== -1) {
      clearTimeout(this.restartTimer);
      this.restartTimer = -1;
    }
  }

  private async ensureEngine(generation: number): Promise<void> {
    if (this.engine !== null) return;
    const extraParams: Record<string, Object> = {
      'locate': 'CN',
      'recognizerMode': 'short',
    };
    const initParams: speechRecognizer.CreateEngineParams = {
      language: 'zh-CN',
      online: 1,
      extraParams: extraParams,
    };
    const engine: speechRecognizer.SpeechRecognitionEngine = await speechRecognizer.createEngine(initParams);
    if (generation !== this.generation) {
      if (engine !== this.engine) engine.shutdown();
      return;
    }
    const listener: speechRecognizer.RecognitionListener = {
      onStart: (_sessionId: string, _eventMessage: string): void => {},
      onEvent: (_sessionId: string, _eventCode: number, _eventMessage: string): void => {},
      onResult: (sessionId: string, result: speechRecognizer.SpeechRecognitionResult): void => {
        if (!this.wantListening || sessionId !== this.activeSessionId) return;
        const text: string = result.result.trim();
        if (text.length === 0) return;
        if (result.isFinal || result.isLast) {
          this.callbacks?.onFinalResult(text);
        } else {
          this.callbacks?.onPartialResult(text, (): void => {
            // The local silence threshold can beat CoreSpeechKit's final. Retire only
            // the submitted session, never a new one opened by onComplete.
            if (!this.listening || sessionId !== this.activeSessionId) return;
            this.stop();
            this.wantListening = true;
            this.scheduleRestart(220);
          });
        }
      },
      onComplete: (sessionId: string, _eventMessage: string): void => {
        if (sessionId !== this.activeSessionId) return;
        this.listening = false;
        this.scheduleRestart(220);
      },
      onError: (sessionId: string, errorCode: number, errorMessage: string): void => {
        if (sessionId !== this.activeSessionId) return;
        this.listening = false;
        if (!this.wantListening) return;
        // 普通断句由 onComplete 续听。短语音达到时长上限才重新开一段。
        if (errorCode === 1002200003) {
          this.scheduleRestart(420);
          return;
        }
        hilog.warn(DOMAIN, TAG, 'ASR error %{public}d: %{public}s', errorCode, errorMessage);
        this.stop();
        this.callbacks?.onError('系统语音识别中断，请重试。');
      },
    };
    engine.setListener(listener);
    this.engine = engine;
  }

  private startSession(): void {
    if (!this.wantListening || this.engine === null || this.listening) return;
    this.clearRestartTimer();
    const sid: string = `amber_asr_${Date.now()}_${++this.seq}`;
    this.activeSessionId = sid;
    this.listening = true;
    const option: RecognizerOption = { enablePartialResult: true };
    const extraParams: Record<string, Object> = {
      'recognitionMode': 0,
      'vadBegin': 10000,
      'vadEnd': 2500,
      'maxAudioDuration': 60000,
      'recognizerOption': option,
    };
    const params: speechRecognizer.StartParams = {
      sessionId: sid,
      audioInfo: { audioType: 'pcm', sampleRate: 16000, soundChannel: 1, sampleBit: 16 },
      extraParams: extraParams,
    };
    try {
      this.engine.startListening(params);
    } catch (e) {
      this.listening = false;
      const msg: string = e instanceof Error ? e.message : String(e);
      this.callbacks?.onError(`启动语音识别失败：${msg}`);
    }
  }

  private scheduleRestart(delayMs: number): void {
    if (!this.wantListening) return;
    this.clearRestartTimer();
    this.restartTimer = setTimeout((): void => {
      this.restartTimer = -1;
      this.startSession();
    }, delayMs);
  }
}
