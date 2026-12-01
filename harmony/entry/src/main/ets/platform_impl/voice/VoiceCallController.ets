// VoiceCallController.ets — Phase 2 全双工级联通话 + 方案 B ChatGPT 极速语音统一控制器
// 负责协调 VoiceCallStateMachine、动态口语 Prompt 注入、级联 ASR+主脑+流式TTS 链路、
// 方案 B 纯 ArkTS Codex Realtime v3 信令 + ArkWeb 音频桥、以及 delegation.created → Amber 主脑委派闭环。

import { hilog } from '@kit.PerformanceAnalysisKit';
import type { Context } from '@kit.AbilityKit';
import type {
  Conversation, MessageNode, UIMessage, UIMessagePart, UIMessagePartTool,
  VoiceSettings, VoiceCallEngineMode, VoiceCallPhase, VoiceCallStateSnapshot,
  CodexRealtimeServerEvent, CodexRealtimeInitialItem, SpokenDirectiveKind,
} from '@amber/chat-domain';
import {
  newId, nowIso, currentMessages, toText, makeUIMessage, cloneUIMessageWithParts,
  makeMessageNode, toMessageNode, nodeCurrentMessage, patchConversation,
  stripAssistantBubbleSplitMarkers, isToolPending, isLocalProactiveResult, toolActivityStatus, toolOutputJson,
  VoiceCallHangup, VoiceCallStateMachine, isVoiceCallPhaseActive,
  keepsVoiceCallSurfaceVisible, recommendedEndpointSilenceMs, shouldTriggerAutomaticBargeIn,
  classifySpokenDirective, VOICE_INTERRUPTED_BANNER_MS, VOICE_FALLBACK_NOTICE_AUTO_CLEAR_MS,
  sharedVoiceCallPromptRegistry,
  CodexRealtimeSignalingClient, buildCodexRealtimeInstructions, buildCodexRealtimeInitialItems,
  localizeCodexRealtimeServerError,
  makeVoiceSettings, formatCallTimelineSummary,
  makeVoiceCallTranscriptMetadata, makeVoiceCallSummaryMetadata, makeVoiceCallSummaryText,
  readVoiceCallMeta, isVoiceCallMessage,
} from '@amber/chat-domain';
import type {
  ConversationRunService, ConversationRunSnapshot, ConversationRunHandle,
  ConversationSendCommand, ConversationVoiceDelegationCommand,
} from '../ConversationRunService.ets';
import { readVoiceSettings } from './VoiceSettingsStore.ets';
import { sharedUnifiedTtsEngine, UnifiedStreamingTtsEngine } from './UnifiedStreamingTtsEngine.ets';
import { HarmonySpeechRecognizer } from './HarmonySpeechRecognizer.ets';
import {
  HarmonyCodexRealtimeCredentialProvider,
  HarmonyCodexRealtimeHttpTransport,
  HarmonyCodexRealtimeWebSocketConnector,
} from './HarmonyCodexRealtimeAdapters.ets';
import { WebRtcAudioBridgeController } from './WebRtcAudioBridge.ets';
import {
  type VoiceCallKeepAliveOptions, acquireVoiceCallKeepAlive, voiceCallKeepAliveActive,
  releaseVoiceCallKeepAlive,
  updateVoiceCallKeepAliveMuted,
} from './VoiceCallKeepAlive.ets';
import { claimVoiceCall, releaseVoiceCall, voiceCallOwnedByAnotherPage } from './VoiceCallTools.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.VoiceCall';

export interface VoiceCallHostPorts {
  runService: ConversationRunService;
  currentConversation: () => Conversation | null;
  agentDisplayName: () => string;
  agentSoulMarkdown: () => string;
  onSyncTimeline?: () => void;
}

// A provider can change item IDs between deltas, or finalize an earlier speaker after a reply begins.
interface RealtimeSpokenTurn {
  role: 'user' | 'assistant';
  text: string;
  itemIds: Set<string>;
  messageId: string;
  savedText: string;
  afterNodeId: string | null;
  acknowledgement: boolean;
}

const CODEX_REALTIME_MODEL_ID: string = 'gpt-live-1.1-codex';

@Observed
export class VoiceCallController {
  // Reactive UI fields read by VoiceCallTalkBar and ChatPage
  phase: VoiceCallPhase = 'idle';
  engineMode: VoiceCallEngineMode = 'cascaded';
  muted: boolean = false;
  durationSeconds: number = 0;
  userTranscript: string = '';
  assistantTranscript: string = '';
  statusLine: string = '';
  errorMessage: string = '';
  fallbackNotice: string = '';
  showLiveTranscript: boolean = true;
  webRtcHostMounted: boolean = false;
  pushToTalkArmed: boolean = false;
  uiTick: number = 0;

  private readonly stateMachine: VoiceCallStateMachine = new VoiceCallStateMachine('cascaded');
  private readonly tts: UnifiedStreamingTtsEngine = sharedUnifiedTtsEngine;
  private readonly asr: HarmonySpeechRecognizer = new HarmonySpeechRecognizer();
  private readonly webRtcBridge: WebRtcAudioBridgeController = new WebRtcAudioBridgeController();
  private readonly signalingClient: CodexRealtimeSignalingClient = new CodexRealtimeSignalingClient({
    credentialProvider: new HarmonyCodexRealtimeCredentialProvider(),
    httpTransport: new HarmonyCodexRealtimeHttpTransport(),
    webSocketConnector: new HarmonyCodexRealtimeWebSocketConnector(),
  });

  private ports: VoiceCallHostPorts | null = null;
  private activeConversationId: string = '';
  private activeVoiceCallId: string = '';
  private activeCallStartedAt: string = '';
  private accumulatedDurationSeconds: number = 0;
  private activeCallHadTranscripts: boolean = false;
  private reconnectVoiceCallId: string = '';
  private reconnectConversationId: string = '';
  private reconnectStartedAt: string = '';
  private reconnectAccumulatedDurationSeconds: number = 0;
  private reconnectHadTranscripts: boolean = false;
  private settings: VoiceSettings = makeVoiceSettings();
  private keepAliveOwner: VoiceCallKeepAliveOptions | null = null;
  private callEpoch: number = 0;
  private readonly scheduledHangup: VoiceCallHangup = new VoiceCallHangup(
    (action: () => void, delayMs: number): number => setTimeout(action, delayMs),
    (timer: number): void => clearTimeout(timer),
    (epoch: number): void => { if (this.callEpoch === epoch) this.finishToolHangUp(); },
  );
  private durationTimer: number = -1;
  private endpointTimer: number = -1;
  private interruptBannerTimer: number = -1;
  private fallbackNoticeTimer: number = -1;
  private pendingPartialText: string = '';

  // Cascaded run tracking
  private activeCascadedRunId: string = '';
  private unsubCascadedRun: (() => void) | null = null;
  private cascadedStreamedLen: number = 0;
  private cascadedTurnSettled: boolean = false;
  private cascadedTurn: number = 0;

  // Scheme B delegation & voice-timeline isolation tracking
  private activeDelegationItemId: string = '';
  private activeDelegationRunId: string = '';
  private unsubDelegationRun: (() => void) | null = null;
  private readonly realtimeTurns: RealtimeSpokenTurn[] = [];
  private liveRealtimeTurn: RealtimeSpokenTurn | null = null;
  private realtimeUserFinalized: boolean = false;
  private realtimePlaybackFinishedAt: number = 0;
  private readonly completedRealtimeTurns: Set<string> = new Set<string>();
  private delegationDone: Promise<void> | null = null;
  private readonly seenDelegationIds: Set<string> = new Set<string>();
  private isDelegationInFlight: boolean = false;

  bind(ports: VoiceCallHostPorts): void {
    this.ports = ports;
  }

  getWebRtcBridge(): WebRtcAudioBridgeController {
    return this.webRtcBridge;
  }

  isCallSurfaceVisible(): boolean {
    return keepsVoiceCallSurfaceVisible(this.phase);
  }

  isCallActive(): boolean {
    return isVoiceCallPhaseActive(this.phase);
  }

  callConversationId(): string {
    return this.activeConversationId;
  }

  activeCallId(): string {
    return this.activeVoiceCallId;
  }

  callGeneration(): number {
    return this.callEpoch;
  }

  isShowingConversation(conversationId: string): boolean {
    return this.ports?.currentConversation()?.id === conversationId;
  }

  requestHangUp(immediate: boolean): string {
    if (immediate) {
      this.finishToolHangUp();
      return 'ended';
    }
    const epoch: number = this.callEpoch;
    this.scheduledHangup.request(epoch, this.engineMode);
    if (this.engineMode === 'codex_realtime' && this.realtimePlaybackFinishedAt > 0) {
      this.scheduledHangup.playbackFinished(epoch, Math.max(0, 1000 - (Date.now() - this.realtimePlaybackFinishedAt)));
    } else if (this.engineMode === 'cascaded' && this.activeCascadedRunId.length === 0 && !this.tts.isSpeaking()) {
      this.scheduledHangup.playbackFinished(epoch, 800);
    }
    return 'ending';
  }

  private finishToolHangUp(): void {
    // Keep the tool's run alive so it can persist the result of its own hang-up.
    this.cancelActiveCascadedRun(false);
    this.cancelActiveDelegation(false, false);
    this.hangUp();
  }

  private syncFromStateMachine(): void {
    const snap: VoiceCallStateSnapshot = this.stateMachine.snapshot();
    this.phase = snap.phase;
    this.engineMode = snap.engineMode;
    this.muted = snap.muted;
    this.durationSeconds = this.accumulatedDurationSeconds + snap.durationSeconds;
    this.userTranscript = snap.userTranscript;
    this.assistantTranscript = snap.assistantTranscript;
    this.statusLine = snap.statusLine;
    this.errorMessage = snap.errorMessage;
    this.fallbackNotice = snap.fallbackNotice;
    this.uiTick++;
  }

  async startCall(overrideMode?: VoiceCallEngineMode): Promise<boolean> {
    if (this.ports === null) return false;
    if (voiceCallOwnedByAnotherPage(this)) {
      this.failCall(this.callEpoch, '另一个对话正在通话，请先结束那通电话。');
      return false;
    }
    const conv: Conversation | null = this.ports.currentConversation();
    if (conv === null) {
      this.failCall(this.callEpoch, '当前会话尚未加载完成，请稍后重试。');
      return false;
    }
    if (!claimVoiceCall(this)) return false;

    this.teardownActiveTransports();
    if (this.activeConversationId.length > 0) sharedVoiceCallPromptRegistry.deactivate(this.activeConversationId);

    const isReconnect: boolean = this.reconnectVoiceCallId.length > 0 && this.reconnectConversationId === conv.id;
    if (isReconnect) {
      this.activeVoiceCallId = this.reconnectVoiceCallId;
      this.activeCallStartedAt = this.reconnectStartedAt;
      this.accumulatedDurationSeconds = this.reconnectAccumulatedDurationSeconds;
      this.activeCallHadTranscripts = this.reconnectHadTranscripts;
    } else {
      this.activeVoiceCallId = newId();
      this.activeCallStartedAt = nowIso();
      this.accumulatedDurationSeconds = 0;
      this.activeCallHadTranscripts = false;
    }
    this.clearReconnectState();

    const epoch: number = ++this.callEpoch;
    this.activeConversationId = conv.id;
    this.stateMachine.beginConnect(overrideMode ?? this.settings.callEngineMode);
    this.syncFromStateMachine();
    this.ports.onSyncTimeline?.();
    let loaded: VoiceSettings;
    try {
      loaded = await readVoiceSettings();
    } catch (err) {
      this.failCall(epoch, err instanceof Error ? err.message : String(err));
      return false;
    }
    if (this.callEpoch !== epoch) return false;
    this.settings = loaded;
    this.showLiveTranscript = loaded.showLiveTranscriptInCall;
    const targetMode: VoiceCallEngineMode = overrideMode ?? loaded.callEngineMode;

    this.pushToTalkArmed = loaded.callInterruptMode !== 'push_to_talk';
    this.stateMachine.beginConnect(targetMode);
    this.syncFromStateMachine();

    sharedVoiceCallPromptRegistry.activate(conv.id);

    if (targetMode === 'codex_realtime') {
      await this.startSchemeBCall(epoch, conv);
    } else {
      await this.startCascadedCall(epoch);
    }
    return this.callEpoch === epoch && this.isCallActive();
  }

  private acquireCallKeepAlive(epoch: number): void {
    if (this.ports === null || this.callEpoch !== epoch) return;
    const displayName: string = this.ports.agentDisplayName().trim();
    const keepAliveTitle: string = displayName.length > 0 ? `${displayName} 语音通话` : 'Amber 语音通话';
    const owner: VoiceCallKeepAliveOptions = {
      title: keepAliveTitle,
      conversationId: this.activeConversationId,
      muted: this.muted,
      onHangUp: (): void => {
        if (this.callEpoch === epoch) {
          this.hangUp();
        }
      },
      onToggleMute: (): void => {
        if (this.callEpoch === epoch) {
          this.toggleMute();
        }
      },
    };
    this.keepAliveOwner = owner;
    acquireVoiceCallKeepAlive(AppStorage.get<Context>('abilityContext'), owner).then((): void => {
      if (this.callEpoch === epoch && !voiceCallKeepAliveActive(owner)) {
        this.showTransientFallbackNotice(epoch, '未能开启后台通话，锁屏可能中断语音。');
      }
    }).catch((err: Error): void => {
      hilog.warn(DOMAIN, TAG, 'acquire voice keep-alive failed: %{public}s', err.message);
    });
  }

  async switchToCascadedMode(): Promise<void> {
    await this.startCall('cascaded');
  }

  async retryCall(): Promise<void> {
    await this.startCall(this.engineMode);
  }

  toggleMute(): void {
    const nextMuted: boolean = !this.muted;
    this.stateMachine.setMuted(nextMuted);
    this.syncFromStateMachine();
    if (this.keepAliveOwner !== null) {
      updateVoiceCallKeepAliveMuted(nextMuted, this.keepAliveOwner).catch((): void => {});
    }
    if (this.engineMode === 'codex_realtime') {
      this.webRtcBridge.setMuted(nextMuted);
    } else if (nextMuted) {
      this.asr.stop();
    } else if (isVoiceCallPhaseActive(this.phase)) {
      const epoch: number = this.callEpoch;
      this.startCascadedAsr(epoch).catch((err: Error): void => {
        this.failCall(epoch, err.message);
      });
    }
  }

  interruptOrSpeakNow(): void {
    if (!isVoiceCallPhaseActive(this.phase)) return;
    if (this.phase === 'speaking' || this.phase === 'thinking' || this.phase === 'acting') {
      this.performBargeIn('已打断，请说');
      return;
    }
    if (this.settings.callInterruptMode === 'push_to_talk') {
      this.pushToTalkArmed = true;
      this.stateMachine.setStatusLine('请说话…', false);
      this.syncFromStateMachine();
      if (this.engineMode === 'cascaded' && !this.muted) {
        const epoch: number = this.callEpoch;
        this.startCascadedAsr(epoch).catch((err: Error): void => {
          this.failCall(epoch, err.message);
        });
      }
    }
  }

  hangUp(): void {
    const convId: string = this.activeConversationId.length > 0
      ? this.activeConversationId : this.reconnectConversationId;
    const callId: string = this.activeVoiceCallId.length > 0
      ? this.activeVoiceCallId : this.reconnectVoiceCallId;
    const startedAt: string = this.activeCallStartedAt.length > 0
      ? this.activeCallStartedAt : this.reconnectStartedAt;
    const mode: VoiceCallEngineMode = this.engineMode;
    const isFailedState: boolean = this.phase === 'failed';
    const totalDuration: number = isFailedState
      ? this.reconnectAccumulatedDurationSeconds
      : (this.accumulatedDurationSeconds + this.stateMachine.snapshot().durationSeconds);

    if (convId.length > 0 && callId.length > 0) {
      this.flushCallTranscripts();
    }
    const hadTranscripts: boolean = this.activeCallHadTranscripts || this.reconnectHadTranscripts;
    const shouldRecordCard: boolean = (totalDuration > 0 || hadTranscripts)
      && this.phase !== 'idle' && this.phase !== 'ended';

    this.callEpoch++;
    this.teardownActiveTransports();
    releaseVoiceCall(this);
    if (convId.length > 0) {
      sharedVoiceCallPromptRegistry.deactivate(convId);
      this.activeConversationId = '';
    }
    this.activeVoiceCallId = '';
    this.activeCallStartedAt = '';
    this.accumulatedDurationSeconds = 0;
    this.activeCallHadTranscripts = false;
    this.clearReconnectState();

    this.webRtcHostMounted = false;
    this.stateMachine.endCall();
    this.stateMachine.resetIdle();
    this.syncFromStateMachine();

    if (shouldRecordCard && callId.length > 0 && convId.length > 0 && this.ports !== null) {
      hilog.info(DOMAIN, TAG, '%{public}s', formatCallTimelineSummary(totalDuration));
      this.saveVoiceCallSummary(convId, callId, totalDuration, mode, startedAt, nowIso());
    } else {
      this.ports?.onSyncTimeline?.();
    }
  }

  dismissFailedState(): void {
    if (this.phase === 'failed') {
      this.hangUp();
    }
  }

  dispose(): void {
    const convId: string = this.activeConversationId.length > 0
      ? this.activeConversationId : this.reconnectConversationId;
    const callId: string = this.activeVoiceCallId.length > 0
      ? this.activeVoiceCallId : this.reconnectVoiceCallId;
    const startedAt: string = this.activeCallStartedAt.length > 0
      ? this.activeCallStartedAt : this.reconnectStartedAt;
    const mode: VoiceCallEngineMode = this.engineMode;
    const totalDuration: number = this.phase === 'failed'
      ? this.reconnectAccumulatedDurationSeconds
      : (this.accumulatedDurationSeconds + this.stateMachine.snapshot().durationSeconds);
    if (convId.length > 0 && callId.length > 0) {
      this.flushCallTranscripts();
    }
    const hadTranscripts: boolean = this.activeCallHadTranscripts || this.reconnectHadTranscripts;
    const shouldRecordCard: boolean = (totalDuration > 0 || hadTranscripts)
      && this.phase !== 'idle' && this.phase !== 'ended';

    this.callEpoch++;
    this.teardownActiveTransports();
    releaseVoiceCall(this);
    if (this.activeConversationId.length > 0) {
      sharedVoiceCallPromptRegistry.deactivate(this.activeConversationId);
      this.activeConversationId = '';
    }
    this.activeVoiceCallId = '';
    this.activeCallStartedAt = '';
    this.accumulatedDurationSeconds = 0;
    this.activeCallHadTranscripts = false;
    this.clearReconnectState();
    this.webRtcHostMounted = false;
    this.asr.dispose();

    if (shouldRecordCard && callId.length > 0 && convId.length > 0 && this.ports !== null) {
      this.saveVoiceCallSummary(convId, callId, totalDuration, mode, startedAt, nowIso());
    }
  }

  // ===== Phase 2: Cascaded Full-Duplex Call =====

  private async startCascadedCall(epoch: number): Promise<void> {
    this.webRtcHostMounted = false;
    try {
      await this.startCascadedAsr(epoch);
      if (this.callEpoch !== epoch) return;
      this.acquireCallKeepAlive(epoch);
      this.stateMachine.markConnected();
      this.syncFromStateMachine();
      this.startDurationClock(epoch);
    } catch (err) {
      const msg: string = err instanceof Error ? err.message : String(err);
      this.failCall(epoch, msg);
    }
  }

  private async startCascadedAsr(epoch: number): Promise<void> {
    await this.asr.start({
      onPartialResult: (text: string): void => {
        if (this.callEpoch !== epoch || this.muted) return;
        this.handleCascadedAsrText(epoch, text, false);
      },
      onFinalResult: (text: string): void => {
        if (this.callEpoch !== epoch || this.muted) return;
        this.handleCascadedAsrText(epoch, text, true);
      },
      onError: (message: string): void => {
        if (this.callEpoch !== epoch) return;
        this.failCall(epoch, message);
      },
    });
  }

  private handleCascadedAsrText(epoch: number, text: string, isFinal: boolean): void {
    const trimmed: string = text.trim();
    if (trimmed.length === 0) return;

    const directive: SpokenDirectiveKind = classifySpokenDirective(trimmed);

    // While agent is speaking / thinking / acting: handle explicit stop vs lightweight backchannel vs barge-in
    if (this.phase === 'speaking' || this.phase === 'thinking' || this.phase === 'acting') {
      if (directive === 'stop') {
        this.performBargeIn('已停止当前回复');
        return;
      }
      if (directive === 'backchannel') {
        // Ignore short acknowledgement ("嗯", "好的", "ok") so we never kill useful speech
        return;
      }
      const allowAutoBargeIn: boolean = shouldTriggerAutomaticBargeIn(
        this.settings.callInterruptMode, this.stateMachine.snapshot().audioRoute);
      if (!allowAutoBargeIn) return;
      if (trimmed.length >= 2 || isFinal) {
        this.performBargeIn('已打断，请说');
      } else {
        return;
      }
    }

    if (this.settings.callInterruptMode === 'push_to_talk' && !this.pushToTalkArmed) {
      return;
    }

    this.pendingPartialText = trimmed;
    this.stateMachine.onUserSpeechPartial(trimmed);
    this.syncFromStateMachine();

    this.clearEndpointTimer();
    const silenceMs: number = isFinal ? 240 : recommendedEndpointSilenceMs(trimmed);
    this.endpointTimer = setTimeout((): void => {
      this.endpointTimer = -1;
      if (this.callEpoch !== epoch) return;
      const toCommit: string = this.pendingPartialText.trim();
      this.pendingPartialText = '';
      if (toCommit.length === 0) return;
      if (this.settings.callInterruptMode === 'push_to_talk') {
        this.pushToTalkArmed = false;
      }
      this.submitCascadedUtterance(epoch, toCommit).catch((err: Error): void => this.failCall(epoch, err.message));
    }, silenceMs);
  }

  private performBargeIn(reasonLine: string): void {
    this.clearEndpointTimer();
    this.clearFallbackNotice();
    this.pendingPartialText = '';
    this.scheduledHangup.playbackResumed();
    this.realtimePlaybackFinishedAt = 0;
    this.tts.stop();
    this.cancelActiveCascadedRun();
    this.cancelActiveDelegation(false);
    this.stateMachine.onInterrupted(reasonLine);
    this.syncFromStateMachine();
    this.clearInterruptBannerTimer();
    const epoch: number = this.callEpoch;
    this.interruptBannerTimer = setTimeout((): void => {
      this.interruptBannerTimer = -1;
      if (this.callEpoch === epoch) {
        this.stateMachine.settleInterruptedToListening();
        this.syncFromStateMachine();
      }
    }, VOICE_INTERRUPTED_BANNER_MS);
  }

  private async submitCascadedUtterance(epoch: number, utterance: string): Promise<void> {
    if (this.ports === null || this.activeConversationId.length === 0) return;
    const directive: SpokenDirectiveKind = classifySpokenDirective(utterance);
    if (directive === 'stop') {
      this.performBargeIn('好的，已停止');
      return;
    }

    this.cancelActiveCascadedRun();
    const turn: number = this.cascadedTurn;
    const isCurrent = (): boolean => this.callEpoch === epoch && this.cascadedTurn === turn;
    this.scheduledHangup.playbackResumed();
    this.clearFallbackNotice();
    this.tts.stop();
    this.stateMachine.onUserTurnSubmitted(utterance);
    this.syncFromStateMachine();

    const convId: string = this.activeConversationId;
    const msgId: string = newId();
    const callId: string = this.activeVoiceCallId;
    const parts: UIMessagePart[] = [{
      type: 'text',
      text: utterance,
      metadata: callId.length > 0 ? makeVoiceCallTranscriptMetadata(callId, 'cascaded') : null,
    }];
    if (callId.length > 0) this.activeCallHadTranscripts = true;
    const cmd: ConversationSendCommand = {
      kind: 'send',
      parts: parts,
      dispatchMessageId: msgId,
      cascadedVoiceCallId: callId,
    };

    this.cascadedStreamedLen = 0;
    this.cascadedTurnSettled = false;
    let playedSpeech: boolean = false;

    await this.tts.beginStream({
      onStart: (): void => {
        if (!isCurrent()) return;
        playedSpeech = true;
        this.stateMachine.onAssistantSpeakingStarted();
        this.syncFromStateMachine();
      },
      onFallbackToSystem: (reason: string): void => {
        if (!isCurrent()) return;
        this.showTransientFallbackNotice(epoch, `云端语音暂不可用，已无感切回系统语音（${reason}）`);
      },
      onComplete: (): void => {
        if (!isCurrent()) return;
        if (this.cascadedTurnSettled) {
          this.stateMachine.onAssistantTurnCompleted();
          this.syncFromStateMachine();
          this.scheduledHangup.playbackFinished(epoch, playedSpeech ? 0 : 800);
        }
      },
      onError: (msg: string): void => {
        if (!isCurrent()) return;
        this.showTransientFallbackNotice(epoch, `语音播报提示：${msg}`);
      },
    }, isCurrent).catch((err: Error): void => {
      hilog.warn(DOMAIN, TAG, 'TTS beginStream failed: %{public}s', err.message);
    });
    if (!isCurrent() || this.ports === null) return;

    try {
      const handle: ConversationRunHandle = this.ports.runService.start(convId, cmd);
      this.activeCascadedRunId = handle.runId;
      this.unsubCascadedRun = this.ports.runService.subscribe(convId, (snap: ConversationRunSnapshot): void => {
        if (this.callEpoch !== epoch || snap.runId !== handle.runId) return;
        this.handleCascadedSnapshot(epoch, snap);
      });
      handle.done.catch((err: Error): void => {
        if (this.callEpoch !== epoch || this.activeCascadedRunId !== handle.runId) return;
        this.cascadedTurnSettled = true;
        this.tts.finishStream();
        this.stateMachine.setStatusLine(`回复失败：${err.message}`, false);
        this.stateMachine.onAssistantTurnCompleted();
        this.syncFromStateMachine();
        if (!this.tts.isSpeaking()) this.scheduledHangup.playbackFinished(epoch, 800);
      });
    } catch (err) {
      const msg: string = err instanceof Error ? err.message : String(err);
      this.cascadedTurnSettled = true;
      this.tts.stop();
      this.failCall(epoch, `无法发起对话：${msg}`);
    }
  }

  private handleCascadedSnapshot(epoch: number, snap: ConversationRunSnapshot): void {
    const assistantText: string = this.extractCascadedReplyText(snap);
    if (assistantText.length > this.cascadedStreamedLen) {
      const delta: string = assistantText.substring(this.cascadedStreamedLen);
      this.cascadedStreamedLen = assistantText.length;
      this.stateMachine.onAssistantSpeakingDelta(delta);
      this.tts.pushStreamDelta(delta);
      this.syncFromStateMachine();
    } else if (snap.sending) {
      const isActing: boolean = snap.liveActivity !== null || snap.awaitingTools;
      if (isActing) {
        const headline: string = snap.thinkingHeadline !== undefined && snap.thinkingHeadline.length > 0
          ? snap.thinkingHeadline : '正在调用工具处理…';
        this.stateMachine.onAssistantActing(headline);
        this.syncFromStateMachine();
      } else if (snap.thinkingHeadline !== undefined && snap.thinkingHeadline.length > 0
        && this.phase === 'thinking') {
        this.stateMachine.setStatusLine(snap.thinkingHeadline, false);
        this.syncFromStateMachine();
      }
    }

    if (!snap.sending && !this.cascadedTurnSettled) {
      this.cascadedTurnSettled = true;
      this.unsubCascadedRun?.();
      this.unsubCascadedRun = null;
      this.activeCascadedRunId = '';
      this.tts.finishStream();
      if (!this.tts.isSpeaking()) {
        this.stateMachine.onAssistantTurnCompleted(assistantText);
        this.syncFromStateMachine();
        this.scheduledHangup.playbackFinished(epoch, 800);
      }
    }
  }

  private extractCascadedReplyText(snap: ConversationRunSnapshot): string {
    let messages: UIMessage[] = snap.streamingTail;
    if (!snap.sending && snap.conversation !== null) {
      messages = currentMessages(snap.conversation).slice(snap.historyNodeCount);
    }
    return messages.filter((message: UIMessage): boolean => message.role === 'assistant' && !isLocalProactiveResult(message))
      .map((message: UIMessage): string => stripAssistantBubbleSplitMarkers(toText(message), snap.sending))
      .filter((text: string): boolean => text.length > 0).join('\n');
  }

  private cancelActiveCascadedRun(cancelRun: boolean = true): void {
    this.cascadedTurn++;
    this.unsubCascadedRun?.();
    this.unsubCascadedRun = null;
    if (this.activeCascadedRunId.length > 0 && this.activeConversationId.length > 0 && this.ports !== null) {
      if (cancelRun) this.ports.runService.cancel(this.activeConversationId, this.activeCascadedRunId);
      this.activeCascadedRunId = '';
    }
  }

  // ===== Scheme B: Codex Realtime v3 (Pure ArkTS Signaling + ArkWeb Audio Bridge) =====

  private async startSchemeBCall(epoch: number, conv: Conversation): Promise<void> {
    this.webRtcHostMounted = true;
    this.uiTick++;

    this.webRtcBridge.setOnConnectionLost((reason: string): void => {
      if (this.callEpoch !== epoch) return;
      this.failCall(epoch, reason);
    });

    try {
      this.stateMachine.setStatusLine('正在初始化本地语音音频通道…', false);
      this.syncFromStateMachine();
      const offerSDP: string = await this.webRtcBridge.createOffer();
      if (this.callEpoch !== epoch) return;
      this.acquireCallKeepAlive(epoch);

      this.stateMachine.setStatusLine('正在连接 ChatGPT 极速语音…', false);
      this.syncFromStateMachine();

      const agentName: string = this.ports !== null ? this.ports.agentDisplayName() : 'Amber';
      const soulMd: string = this.ports !== null ? this.ports.agentSoulMarkdown() : '';
      const instructions: string = buildCodexRealtimeInstructions(agentName, soulMd);
      const initialItems: CodexRealtimeInitialItem[] = buildCodexRealtimeInitialItems(currentMessages(conv));
      const sessionId: string = newId().toLowerCase();

      const created = await this.signalingClient.createCall(offerSDP, instructions, initialItems, sessionId);
      if (this.callEpoch !== epoch) return;

      this.stateMachine.setStatusLine('正在建立媒体通道…', false);
      this.syncFromStateMachine();
      await this.webRtcBridge.setRemoteAnswerAndWaitConnected(created.answerSDP);
      if (this.callEpoch !== epoch) return;

      this.stateMachine.setStatusLine('正在同步实时控制通道…', false);
      this.syncFromStateMachine();
      await this.signalingClient.attachSideband(
        created.callId,
        created.sessionId,
        created.credentials,
        (event: CodexRealtimeServerEvent): void => {
          if (this.callEpoch !== epoch) return;
          this.handleCodexServerEvent(epoch, event);
        },
        (reason: string): void => {
          if (this.callEpoch !== epoch) return;
          this.failCall(epoch, reason);
        },
      );
      if (this.callEpoch !== epoch) return;

      this.stateMachine.markConnected();
      this.syncFromStateMachine();
      this.startDurationClock(epoch);
    } catch (err) {
      const msg: string = err instanceof Error ? err.message : String(err);
      this.failCall(epoch, msg);
    }
  }

  private handleCodexServerEvent(epoch: number, event: CodexRealtimeServerEvent): void {
    if (event.type === 'session.started' || event.type === 'session.updated') {
      if (this.activeDelegationItemId.length === 0 && !this.isDelegationInFlight) {
        this.stateMachine.markConnected();
        this.syncFromStateMachine();
      }
      return;
    }

    if (event.type === 'input_transcript.added' || event.type === 'output_transcript.added') {
      if (event.text.length === 0) return;
      const role = event.type === 'input_transcript.added' ? 'user' : 'assistant';
      const previous = this.liveRealtimeTurn;
      const known = this.findRealtimeTurn(role, event.itemId);
      const turn = known ?? (previous?.role === role ? previous : this.newRealtimeTurn(role));
      if (event.itemId) turn.itemIds.add(event.itemId);
      turn.text += event.text;
      // A late delta for an earlier item belongs in its transcript, not the current subtitle.
      if (turn !== this.realtimeTurns[this.realtimeTurns.length - 1]) return;
      this.liveRealtimeTurn = turn;
      this.clearFallbackNotice();
      if (role === 'user') {
        this.realtimePlaybackFinishedAt = 0;
        this.realtimeUserFinalized = false;
        this.stateMachine.onUserSpeechPartial(turn.text);
      } else {
        const fresh = previous !== turn;
        if (fresh) {
          this.realtimePlaybackFinishedAt = 0;
          this.scheduledHangup.playbackResumed();
        }
        this.stateMachine.onAssistantSpeakingDelta(event.text, fresh);
      }
      this.syncFromStateMachine();
      return;
    }

    if (event.type === 'turn.done') {
      const transcript: string = event.transcript.trim();
      const known = this.findRealtimeTurn(event.role, event.itemId);
      const role = event.role === 'unknown' ? (known ?? this.liveRealtimeTurn)?.role : event.role;
      if (role === undefined) return;
      const turnKey = event.itemId ? role + ':' + event.itemId : '';
      if (turnKey.length > 0) {
        if (this.completedRealtimeTurns.has(turnKey)) return;
        this.completedRealtimeTurns.add(turnKey);
      }
      let turn = known;
      if (turn === null) {
        for (let i = this.realtimeTurns.length - 1; i >= 0; i--) {
          if (this.realtimeTurns[i].role === role) { turn = this.realtimeTurns[i]; break; }
        }
      }
      if (turn === null) {
        if (transcript.length === 0) return;
        turn = this.newRealtimeTurn(role);
      }
      const index = this.realtimeTurns.indexOf(turn);
      const isLatest = index === this.realtimeTurns.length - 1;
      const liveUserTurn = isLatest && turn.messageId.length === 0;
      if (transcript.length > 0) turn.text = transcript;
      this.flushRealtimeBuffers(index);
      this.realtimeTurns.splice(index, 1);
      if (this.liveRealtimeTurn === turn) this.liveRealtimeTurn = null;
      if (role === 'user') {
        if (!this.realtimeTurns.some((other: RealtimeSpokenTurn): boolean => other.role === 'user' && !other.messageId)) {
          this.realtimeUserFinalized = true;
        }
        if (liveUserTurn) {
          this.realtimePlaybackFinishedAt = 0;
          this.stateMachine.onUserTurnSubmitted(turn.text, turn.afterNodeId !== null && !this.isDelegationInFlight);
        }
      } else if (isLatest) {
        this.realtimePlaybackFinishedAt = Date.now();
        this.scheduledHangup.playbackFinished(epoch, 1000);
        if (turn.acknowledgement || this.isDelegationInFlight) {
          this.stateMachine.onDelegationAckCompleted();
          if (!this.isDelegationInFlight) this.stateMachine.settleToListening();
        } else {
          this.stateMachine.onAssistantTurnCompleted(turn.text);
        }
      }
      this.syncFromStateMachine();
      return;
    }

    if (event.type === 'delegation.created') {
      if (event.target !== 'client' || event.prompt.trim().length === 0 || this.seenDelegationIds.has(event.itemId)) return;
      this.seenDelegationIds.add(event.itemId);
      this.clearFallbackNotice();
      this.executeSchemeBDelegation(epoch, event.itemId, event.prompt.trim()).catch((err: Error): void => {
        hilog.warn(DOMAIN, TAG, 'Delegation error: %{public}s', err.message);
      });
      return;
    }

    if (event.type === 'error') {
      const localized: string = localizeCodexRealtimeServerError(event.code, event.message);
      if (!this.isDelegationInFlight && this.phase === 'thinking') {
        this.stateMachine.settleToListening();
      }
      this.showTransientFallbackNotice(epoch, localized);
    }
  }

  // Scheme B main-brain delegation loop:
  // delegation.created -> hidden-trigger Amber main brain (ConversationRunService) -> 500B UTF-8 delegation.context.append
  private async executeSchemeBDelegation(epoch: number, itemId: string, prompt: string): Promise<void> {
    if (this.ports === null || this.activeConversationId.length === 0) return;
    const previousRun: Promise<void> | null = this.delegationDone;
    this.cancelActiveDelegation(false);
    this.activeDelegationItemId = itemId;
    this.isDelegationInFlight = true;
    if (this.liveRealtimeTurn?.role === 'assistant') this.liveRealtimeTurn.acknowledgement = true;
    if (!this.realtimeUserFinalized && !this.realtimeTurns.some((turn: RealtimeSpokenTurn): boolean => turn.role === 'user')) {
      // The user's transcript can arrive after the formal delegation reply was appended.
      const conv = this.ports.runService.snapshot(this.activeConversationId)?.conversation ?? this.ports.currentConversation();
      const nodes: MessageNode[] = conv?.messageNodes ?? [];
      this.newRealtimeTurn('user').afterNodeId = nodes.length > 0 ? nodes[nodes.length - 1].id : '';
    }
    this.flushRealtimeBuffers();
    this.liveRealtimeTurn = null;

    this.stateMachine.onAssistantActing('正在由 Amber 主脑处理任务…');
    this.syncFromStateMachine();

    const convId: string = this.activeConversationId;
    const cmd: ConversationVoiceDelegationCommand = {
      kind: 'voice_delegation',
      prompt: prompt,
      delegationItemId: itemId,
    };

    try {
      if (previousRun !== null) {
        await previousRun.catch((): void => {});
        if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId) return;
      }
      let terminal: ConversationRunSnapshot | null = null;
      const handle: ConversationRunHandle = this.ports.runService.start(convId, cmd);
      this.delegationDone = handle.done;
      this.activeDelegationRunId = handle.runId;

      this.unsubDelegationRun = this.ports.runService.subscribe(convId, (snap: ConversationRunSnapshot): void => {
        if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId || snap.runId !== handle.runId) return;
        if (!snap.sending) {
          terminal = snap;
          return;
        }
        const liveTitle: string = snap.liveActivity !== null && snap.liveActivity.title.trim().length > 0
          ? snap.liveActivity.title.trim() : '';
        const headline: string = liveTitle.length > 0
          ? liveTitle
          : (snap.thinkingHeadline !== undefined && snap.thinkingHeadline.trim().length > 0
            ? snap.thinkingHeadline.trim() : '');
        if (headline.length > 0) {
          this.stateMachine.onAssistantActing(headline);
          this.syncFromStateMachine();
        }
      });

      await handle.done;
      if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId) return;

      const extracted: string = this.extractDelegationRunOutcome(terminal);
      const payload: string = extracted.trim().length > 0
        ? extracted.trim() : '主脑已完成执行，但没有返回额外文本。';
      this.finishActiveDelegation();
      try {
        await this.signalingClient.sendDelegationContextAppend(itemId, payload);
      } catch (sendErr) {
        if (this.callEpoch === epoch && this.activeDelegationItemId.length === 0) {
          const sendMsg: string = sendErr instanceof Error ? sendErr.message : String(sendErr);
          this.showTransientFallbackNotice(epoch, localizeCodexRealtimeServerError(null, sendMsg));
        }
      }
    } catch (err) {
      if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId) return;
      const rawMsg: string = err instanceof Error ? err.message : String(err);
      const localizedReason: string = localizeCodexRealtimeServerError(null, rawMsg);
      const fallbackNote: string = `后台任务未能完成：${localizedReason} 请简短如实告诉用户。`;
      this.finishActiveDelegation();
      this.showTransientFallbackNotice(epoch, localizedReason);
      await this.signalingClient.sendDelegationContextAppend(itemId, fallbackNote);
    }
  }

  private finishActiveDelegation(): void {
    if (this.liveRealtimeTurn?.acknowledgement) this.liveRealtimeTurn = null;
    this.unsubDelegationRun?.();
    this.unsubDelegationRun = null;
    this.activeDelegationItemId = '';
    this.activeDelegationRunId = '';
    this.delegationDone = null;
    this.isDelegationInFlight = false;
    this.stateMachine.settleToListening();
    this.syncFromStateMachine();
  }

  private extractDelegationRunOutcome(finalSnapshot: ConversationRunSnapshot | null): string {
    if (finalSnapshot === null || finalSnapshot.phase === 'cancelled') throw new Error('后台任务已中断。');
    const textSegments: string[] = [];
    let hasPendingToolApproval: boolean = false;
    const blockedReasons: string[] = [];

    if (finalSnapshot.conversation !== null) {
      const nodes: MessageNode[] = finalSnapshot.conversation.messageNodes;
      const startIdx: number = finalSnapshot.historyNodeCount;
      for (let i: number = startIdx; i < nodes.length; i++) {
        const msg: UIMessage = nodeCurrentMessage(nodes[i]);
        if (msg.role !== 'assistant' || msg.modelId === CODEX_REALTIME_MODEL_ID
          || isLocalProactiveResult(msg) || isVoiceCallMessage(msg)) continue;
        const cleaned: string = stripAssistantBubbleSplitMarkers(toText(msg), false).trim();
        for (let pIdx: number = 0; pIdx < msg.parts.length; pIdx++) {
          const part: UIMessagePart = msg.parts[pIdx];
          if (part.type === 'tool') {
            const tp: UIMessagePartTool = part as UIMessagePartTool;
            if (isToolPending(tp)) {
              hasPendingToolApproval = true;
            } else if (tp.approvalState.type === 'denied') {
              blockedReasons.push(`工具 ${tp.toolName} 未获得授权`);
            } else {
              const status = toolActivityStatus(tp, false, toolOutputJson(tp));
              if (status === 'failed' || status === 'cancelled') blockedReasons.push(`工具 ${tp.toolName} 执行未成功`);
            }
          }
        }
        if (cleaned.length > 0) {
          textSegments.push(cleaned);
        }
      }
      if (finalSnapshot.phase === 'awaiting_approval' || finalSnapshot.awaitingTools) {
        hasPendingToolApproval = true;
      }
      if (finalSnapshot.phase === 'failed' && finalSnapshot.errorMsg.trim().length > 0) {
        blockedReasons.push(finalSnapshot.errorMsg.trim());
      }
    }

    let finalText: string = textSegments.join('\n\n').trim();

    if (hasPendingToolApproval) {
      const approvalHint: string = '当前操作需要你在屏幕上确认或授予权限，请查看聊天记录中的工具卡片并确认后继续。';
      finalText = finalText.length > 0 ? `${finalText}\n${approvalHint}` : approvalHint;
    }
    if (blockedReasons.length > 0) {
      finalText = `${finalText}\n执行记录：${blockedReasons.join('；')}。请如实告知用户。`.trim();
    }

    return finalText;
  }

  private cancelActiveDelegation(recoverToListening: boolean = false, cancelRun: boolean = true): void {
    const hadDelegation: boolean = this.activeDelegationItemId.length > 0
      || this.activeDelegationRunId.length > 0 || this.isDelegationInFlight;
    this.unsubDelegationRun?.();
    this.unsubDelegationRun = null;
    if (cancelRun && this.activeDelegationRunId.length > 0 && this.activeConversationId.length > 0 && this.ports !== null) {
      this.ports.runService.cancel(this.activeConversationId, this.activeDelegationRunId);
    }
    this.activeDelegationRunId = '';
    this.activeDelegationItemId = '';
    this.isDelegationInFlight = false;
    if (recoverToListening && hadDelegation && isVoiceCallPhaseActive(this.phase)) {
      this.stateMachine.settleToListening();
      this.syncFromStateMachine();
    }
  }

  private flushCallTranscripts(): void {
    if (this.engineMode === 'cascaded') {
      this.saveSpokenTurn('user', this.pendingPartialText);
      this.pendingPartialText = '';
    } else {
      this.flushRealtimeBuffers();
    }
  }

  private newRealtimeTurn(role: 'user' | 'assistant'): RealtimeSpokenTurn {
    const turn: RealtimeSpokenTurn = { role, text: '', itemIds: new Set<string>(), messageId: '',
      savedText: '', afterNodeId: null, acknowledgement: role === 'assistant' && this.isDelegationInFlight };
    this.realtimeTurns.push(turn);
    return turn;
  }

  private findRealtimeTurn(role: 'user' | 'assistant' | 'unknown', itemId: string | null): RealtimeSpokenTurn | null {
    for (let i = this.realtimeTurns.length - 1; i >= 0; i--) {
      const turn = this.realtimeTurns[i];
      if (role !== 'unknown' && role !== turn.role) continue;
      if (itemId && turn.itemIds.has(itemId)) return turn;
      if (role === 'user' && turn.afterNodeId !== null && turn.text.length === 0) return turn;
    }
    return null;
  }

  private flushRealtimeBuffers(lastIndex: number = this.realtimeTurns.length - 1): void {
    for (let i = 0; i <= lastIndex; i++) {
      const turn = this.realtimeTurns[i];
      const text = turn.text.trim();
      if (text.length === 0 || text === turn.savedText) continue;
      turn.messageId = this.saveSpokenTurn(turn.role, text, turn.afterNodeId, turn.messageId);
      turn.savedText = text;
    }
  }

  private saveSpokenTurn(
    role: 'user' | 'assistant',
    text: string,
    afterNodeId: string | null = null,
    existingId: string = '',
  ): string {
    const trimmed: string = text.trim();
    const convId: string = this.activeConversationId;
    if (this.ports === null || convId.length === 0 || trimmed.length === 0) return '';
    const epoch: number = this.callEpoch;
    const callId: string = this.activeVoiceCallId;
    const parts: UIMessagePart[] = [{
      type: 'text',
      text: trimmed,
      metadata: callId.length > 0 ? makeVoiceCallTranscriptMetadata(callId, this.engineMode) : null,
    }];
    if (callId.length > 0) this.activeCallHadTranscripts = true;
    const message: UIMessage = makeUIMessage(role, parts, {
      id: existingId || newId(), modelId: role === 'assistant' && this.engineMode === 'codex_realtime' ? CODEX_REALTIME_MODEL_ID : null,
    });
    this.ports.runService.mutateVoiceTranscript(convId, (latest: Conversation): Conversation => {
      const nodes = latest.messageNodes.slice();
      const existing = existingId.length === 0 ? -1 : nodes.findIndex((node: MessageNode): boolean =>
        node.messages.some((msg: UIMessage): boolean => msg.id === existingId));
      if (existing >= 0) {
        const node = nodes[existing];
        const messages = node.messages.map((msg: UIMessage): UIMessage =>
          msg.id === existingId ? cloneUIMessageWithParts(msg, parts) : msg);
        nodes[existing] = makeMessageNode(messages, node.selectIndex, node.id);
      } else {
        const anchor = nodes.findIndex((node: MessageNode): boolean => node.id === afterNodeId);
        const index = afterNodeId === '' ? 0 : (anchor >= 0 ? anchor + 1 : nodes.length);
        nodes.splice(index, 0, toMessageNode(message));
      }
      return patchConversation(latest, { messageNodes: nodes, updateAt: nowIso() });
    }).then((saved: Conversation | null): void => {
      if (saved === null) throw new Error('会话已不存在');
      if (this.callEpoch === epoch) this.ports?.onSyncTimeline?.();
    }).catch((err: Error): void => {
      hilog.warn(DOMAIN, TAG, 'voice transcript save failed: %{public}s', err.message);
      this.showTransientFallbackNotice(epoch, '语音转写未能保存到聊天记录。');
    });
    return message.id;
  }

  private saveVoiceCallSummary(
    convId: string,
    callId: string,
    durationSeconds: number,
    engineMode: VoiceCallEngineMode,
    startedAt: string,
    endedAt: string,
  ): void {
    if (this.ports === null || convId.length === 0 || callId.length === 0) return;
    const summaryText: string = makeVoiceCallSummaryText(durationSeconds);
    const summaryMeta = makeVoiceCallSummaryMetadata({
      callId: callId,
      durationSeconds: durationSeconds,
      engineMode: engineMode,
      startedAt: startedAt,
      endedAt: endedAt,
    });
    const parts: UIMessagePart[] = [{ type: 'text', text: summaryText, metadata: summaryMeta }];
    const summaryMessage: UIMessage = makeUIMessage('assistant', parts, {
      createdAt: endedAt,
      finishedAt: endedAt,
    });
    this.ports.runService.mutateVoiceTranscript(convId, (latest: Conversation): Conversation => {
      const nodes: MessageNode[] = latest.messageNodes.slice();
      let existingIdx: number = -1;
      for (let i: number = nodes.length - 1; i >= 0; i--) {
        const meta = readVoiceCallMeta(nodeCurrentMessage(nodes[i]));
        if (meta !== null && meta.callId === callId && meta.kind === 'summary') {
          existingIdx = i;
          break;
        }
      }
      if (existingIdx >= 0) {
        const node: MessageNode = nodes[existingIdx];
        const updatedMsgs: UIMessage[] = node.messages.map((m: UIMessage, idx: number): UIMessage =>
          idx === node.selectIndex ? cloneUIMessageWithParts(m, parts) : m);
        nodes[existingIdx] = makeMessageNode(updatedMsgs, node.selectIndex, node.id);
      } else {
        nodes.push(toMessageNode(summaryMessage));
      }
      return patchConversation(latest, { messageNodes: nodes, updateAt: nowIso() });
    }).then((saved: Conversation | null): void => {
      if (saved !== null) this.ports?.onSyncTimeline?.();
    }).catch((err: Error): void => {
      hilog.warn(DOMAIN, TAG, 'voice call summary save failed: %{public}s', err.message);
    });
  }

  private clearReconnectState(): void {
    this.reconnectVoiceCallId = '';
    this.reconnectConversationId = '';
    this.reconnectStartedAt = '';
    this.reconnectAccumulatedDurationSeconds = 0;
    this.reconnectHadTranscripts = false;
  }

  // ===== Shared Lifecycle & Timers =====

  private showTransientFallbackNotice(
    epoch: number,
    message: string,
    durationMs: number = VOICE_FALLBACK_NOTICE_AUTO_CLEAR_MS,
  ): void {
    const trimmed: string = message.trim();
    if (trimmed.length === 0 || this.callEpoch !== epoch) return;
    this.clearFallbackNoticeTimer();
    this.stateMachine.setFallbackNotice(trimmed);
    this.syncFromStateMachine();
    this.fallbackNoticeTimer = setTimeout((): void => {
      this.fallbackNoticeTimer = -1;
      if (this.callEpoch === epoch && this.fallbackNotice === trimmed) {
        this.stateMachine.setFallbackNotice('');
        this.syncFromStateMachine();
      }
    }, durationMs);
  }

  private clearFallbackNotice(): void {
    this.clearFallbackNoticeTimer();
    if (this.fallbackNotice.length > 0) {
      this.stateMachine.setFallbackNotice('');
      this.syncFromStateMachine();
    }
  }

  private startDurationClock(epoch: number): void {
    this.clearDurationTimer();
    this.durationTimer = setInterval((): void => {
      if (this.callEpoch !== epoch) {
        this.clearDurationTimer();
        return;
      }
      this.stateMachine.tickSecond();
      this.syncFromStateMachine();
    }, 1000);
  }

  private failCall(epoch: number, message: string): void {
    if (this.callEpoch !== epoch) return;
    const convId: string = this.activeConversationId;
    const callId: string = this.activeVoiceCallId;
    if (convId.length > 0 && callId.length > 0) {
      this.flushCallTranscripts();
      this.reconnectVoiceCallId = callId;
      this.reconnectConversationId = convId;
      this.reconnectStartedAt = this.activeCallStartedAt;
      this.reconnectAccumulatedDurationSeconds = this.accumulatedDurationSeconds
        + this.stateMachine.snapshot().durationSeconds;
      this.reconnectHadTranscripts = this.activeCallHadTranscripts;
    }
    this.callEpoch++;
    this.teardownActiveTransports();
    releaseVoiceCall(this);
    this.webRtcHostMounted = false;
    if (this.activeConversationId.length > 0) {
      sharedVoiceCallPromptRegistry.deactivate(this.activeConversationId);
      this.activeConversationId = '';
    }
    this.stateMachine.onFailed(message);
    this.syncFromStateMachine();
  }

  private teardownActiveTransports(): void {
    this.scheduledHangup.clear();
    if (this.keepAliveOwner !== null) {
      releaseVoiceCallKeepAlive(AppStorage.get<Context>('abilityContext'), this.keepAliveOwner).catch((): void => {});
      this.keepAliveOwner = null;
    }
    this.clearDurationTimer();
    this.clearEndpointTimer();
    this.clearInterruptBannerTimer();
    this.clearFallbackNoticeTimer();
    this.pendingPartialText = '';
    this.realtimeTurns.length = 0;
    this.liveRealtimeTurn = null;
    this.realtimePlaybackFinishedAt = 0;
    this.seenDelegationIds.clear();
    this.completedRealtimeTurns.clear();
    this.realtimeUserFinalized = false;
    this.asr.stop();
    if (!voiceCallOwnedByAnotherPage(this)) this.tts.stop();
    this.cancelActiveCascadedRun();
    this.cancelActiveDelegation(false);
    this.webRtcBridge.setOnConnectionLost(null);
    this.webRtcBridge.close();
    this.signalingClient.closeGracefully().catch((): void => {});
  }

  private clearDurationTimer(): void {
    if (this.durationTimer !== -1) {
      clearInterval(this.durationTimer);
      this.durationTimer = -1;
    }
  }

  private clearEndpointTimer(): void {
    if (this.endpointTimer !== -1) {
      clearTimeout(this.endpointTimer);
      this.endpointTimer = -1;
    }
  }

  private clearInterruptBannerTimer(): void {
    if (this.interruptBannerTimer !== -1) {
      clearTimeout(this.interruptBannerTimer);
      this.interruptBannerTimer = -1;
    }
  }

  private clearFallbackNoticeTimer(): void {
    if (this.fallbackNoticeTimer !== -1) {
      clearTimeout(this.fallbackNoticeTimer);
      this.fallbackNoticeTimer = -1;
    }
  }
}
