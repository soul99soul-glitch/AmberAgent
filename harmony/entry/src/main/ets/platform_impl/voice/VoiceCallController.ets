// VoiceCallController.ets — Phase 2 全双工级联通话 + 方案 B ChatGPT 极速语音统一控制器
// 负责协调 VoiceCallStateMachine、动态口语 Prompt 注入、级联 ASR+主脑+流式TTS 链路、
// 方案 B 纯 ArkTS Codex Realtime v3 信令 + ArkWeb 音频桥、以及 delegation.created → Amber 主脑委派闭环。

import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  Conversation, UIMessage, UIMessagePart, VoiceSettings, VoiceCallEngineMode,
  VoiceCallPhase, VoiceCallStateSnapshot, CodexRealtimeServerEvent,
  CodexRealtimeInitialItem, SpokenDirectiveKind,
} from '@amber/chat-domain';
import {
  newId, nowIso, currentMessages, toText, makeUIMessage, toMessageNode, patchConversation,
  stripAssistantBubbleSplitMarkers, VoiceCallStateMachine, isVoiceCallPhaseActive,
  keepsVoiceCallSurfaceVisible, recommendedEndpointSilenceMs, shouldTriggerAutomaticBargeIn,
  classifySpokenDirective, VOICE_INTERRUPTED_BANNER_MS, sharedVoiceCallPromptRegistry,
  CodexRealtimeSignalingClient, buildCodexRealtimeInstructions, buildCodexRealtimeInitialItems,
  makeVoiceSettings, formatCallTimelineSummary,
} from '@amber/chat-domain';
import type {
  ConversationRunService, ConversationRunSnapshot, ConversationRunHandle, ConversationSendCommand,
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

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.VoiceCall';

export interface VoiceCallHostPorts {
  runService: ConversationRunService;
  currentConversation: () => Conversation | null;
  agentDisplayName: () => string;
  agentSoulMarkdown: () => string;
  onSyncTimeline?: () => void;
}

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
  private settings: VoiceSettings = makeVoiceSettings();
  private callEpoch: number = 0;
  private durationTimer: number = -1;
  private endpointTimer: number = -1;
  private interruptBannerTimer: number = -1;
  private pendingPartialText: string = '';

  // Cascaded run tracking
  private activeCascadedRunId: string = '';
  private unsubCascadedRun: (() => void) | null = null;
  private cascadedStreamedLen: number = 0;
  private cascadedTurnSettled: boolean = false;

  // Scheme B delegation tracking
  private activeDelegationItemId: string = '';
  private activeDelegationRunId: string = '';
  private unsubDelegationRun: (() => void) | null = null;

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

  private syncFromStateMachine(): void {
    const snap: VoiceCallStateSnapshot = this.stateMachine.snapshot();
    this.phase = snap.phase;
    this.engineMode = snap.engineMode;
    this.muted = snap.muted;
    this.durationSeconds = snap.durationSeconds;
    this.userTranscript = snap.userTranscript;
    this.assistantTranscript = snap.assistantTranscript;
    this.statusLine = snap.statusLine;
    this.errorMessage = snap.errorMessage;
    this.fallbackNotice = snap.fallbackNotice;
    this.uiTick++;
  }

  async startCall(overrideMode?: VoiceCallEngineMode): Promise<void> {
    if (this.ports === null) return;
    const conv: Conversation | null = this.ports.currentConversation();
    if (conv === null) {
      this.stateMachine.onFailed('当前会话尚未加载完成，请稍后重试。');
      this.syncFromStateMachine();
      return;
    }

    this.teardownActiveTransports();
    this.tts.stop();

    const loaded: VoiceSettings = await readVoiceSettings();
    this.settings = loaded;
    this.showLiveTranscript = loaded.showLiveTranscriptInCall;
    const targetMode: VoiceCallEngineMode = overrideMode ?? loaded.callEngineMode;

    const epoch: number = ++this.callEpoch;
    this.activeConversationId = conv.id;
    this.pushToTalkArmed = loaded.callInterruptMode !== 'push_to_talk';
    this.stateMachine.beginConnect(targetMode);
    this.syncFromStateMachine();

    sharedVoiceCallPromptRegistry.activate(conv.id);

    if (targetMode === 'codex_realtime') {
      await this.startSchemeBCall(epoch, conv);
    } else {
      await this.startCascadedCall(epoch);
    }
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
    if (this.engineMode === 'codex_realtime') {
      this.webRtcBridge.setMuted(nextMuted);
    } else if (nextMuted) {
      this.asr.stop();
    } else if (isVoiceCallPhaseActive(this.phase)) {
      this.startCascadedAsr(this.callEpoch).catch((err: Error): void => {
        this.failCall(this.callEpoch, err.message);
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
        this.startCascadedAsr(this.callEpoch).catch((err: Error): void => {
          this.failCall(this.callEpoch, err.message);
        });
      }
    }
  }

  hangUp(): void {
    const duration: number = this.durationSeconds;
    const convId: string = this.activeConversationId;
    const wasConnected: boolean = duration > 0 && this.phase !== 'idle' && this.phase !== 'ended';
    this.callEpoch++;
    this.teardownActiveTransports();
    if (convId.length > 0) {
      sharedVoiceCallPromptRegistry.deactivate(convId);
      this.activeConversationId = '';
    }
    this.webRtcHostMounted = false;
    this.stateMachine.endCall();
    this.stateMachine.resetIdle();
    this.syncFromStateMachine();

    if (wasConnected && convId.length > 0 && this.ports !== null) {
      hilog.info(DOMAIN, TAG, '%{public}s', formatCallTimelineSummary(duration));
    }
  }

  dismissFailedState(): void {
    if (this.phase === 'failed') {
      this.hangUp();
    }
  }

  dispose(): void {
    this.callEpoch++;
    this.teardownActiveTransports();
    if (this.activeConversationId.length > 0) {
      sharedVoiceCallPromptRegistry.deactivate(this.activeConversationId);
      this.activeConversationId = '';
    }
    this.webRtcHostMounted = false;
    this.asr.dispose();
  }

  // ===== Phase 2: Cascaded Full-Duplex Call =====

  private async startCascadedCall(epoch: number): Promise<void> {
    this.webRtcHostMounted = false;
    try {
      await this.startCascadedAsr(epoch);
      if (this.callEpoch !== epoch) return;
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
      this.submitCascadedUtterance(epoch, toCommit);
    }, silenceMs);
  }

  private performBargeIn(reasonLine: string): void {
    this.clearEndpointTimer();
    this.pendingPartialText = '';
    this.tts.stop();
    this.cancelActiveCascadedRun();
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

  private submitCascadedUtterance(epoch: number, utterance: string): void {
    if (this.ports === null || this.activeConversationId.length === 0) return;
    const directive: SpokenDirectiveKind = classifySpokenDirective(utterance);
    if (directive === 'stop') {
      this.performBargeIn('好的，已停止');
      return;
    }

    this.cancelActiveCascadedRun();
    this.tts.stop();
    this.stateMachine.onUserTurnSubmitted(utterance);
    this.syncFromStateMachine();

    const convId: string = this.activeConversationId;
    const msgId: string = newId();
    const parts: UIMessagePart[] = [{ type: 'text', text: utterance, metadata: null }];
    const cmd: ConversationSendCommand = {
      kind: 'send',
      parts: parts,
      dispatchMessageId: msgId,
    };

    this.cascadedStreamedLen = 0;
    this.cascadedTurnSettled = false;

    this.tts.beginStream({
      onStart: (): void => {
        if (this.callEpoch !== epoch) return;
        this.stateMachine.onAssistantSpeakingStarted();
        this.syncFromStateMachine();
      },
      onFallbackToSystem: (reason: string): void => {
        if (this.callEpoch !== epoch) return;
        this.stateMachine.setFallbackNotice(`云端语音暂不可用，已无感切回系统语音（${reason}）`);
        this.syncFromStateMachine();
      },
      onComplete: (): void => {
        if (this.callEpoch !== epoch) return;
        if (this.cascadedTurnSettled) {
          this.stateMachine.onAssistantTurnCompleted();
          this.syncFromStateMachine();
        }
      },
      onError: (msg: string): void => {
        if (this.callEpoch !== epoch) return;
        this.stateMachine.setFallbackNotice(`语音播报提示：${msg}`);
        this.syncFromStateMachine();
      },
    }).catch((err: Error): void => {
      hilog.warn(DOMAIN, TAG, 'TTS beginStream failed: %{public}s', err.message);
    });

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
      });
    } catch (err) {
      const msg: string = err instanceof Error ? err.message : String(err);
      this.cascadedTurnSettled = true;
      this.tts.stop();
      this.failCall(epoch, `无法发起对话：${msg}`);
    }
  }

  private handleCascadedSnapshot(epoch: number, snap: ConversationRunSnapshot): void {
    const assistantText: string = this.extractLatestAssistantText(snap);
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
      }
    }
  }

  private extractLatestAssistantText(snap: ConversationRunSnapshot): string {
    for (let i: number = snap.streamingTail.length - 1; i >= 0; i--) {
      if (snap.streamingTail[i].role === 'assistant') {
        return stripAssistantBubbleSplitMarkers(toText(snap.streamingTail[i]), true);
      }
    }
    if (!snap.sending && snap.conversation !== null) {
      const msgs: UIMessage[] = currentMessages(snap.conversation);
      for (let i: number = msgs.length - 1; i >= 0; i--) {
        if (msgs[i].role === 'assistant') {
          return stripAssistantBubbleSplitMarkers(toText(msgs[i]), false);
        }
      }
    }
    return '';
  }

  private cancelActiveCascadedRun(): void {
    this.unsubCascadedRun?.();
    this.unsubCascadedRun = null;
    if (this.activeCascadedRunId.length > 0 && this.activeConversationId.length > 0 && this.ports !== null) {
      this.ports.runService.cancel(this.activeConversationId, this.activeCascadedRunId);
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
      if (this.activeDelegationItemId.length === 0) {
        this.stateMachine.markConnected();
        this.syncFromStateMachine();
      }
      return;
    }

    if (event.type === 'input_transcript.added') {
      if (event.text.length > 0) {
        const nextText: string = this.userTranscript.length > 0
          ? `${this.userTranscript}${event.text}` : event.text;
        this.stateMachine.onUserSpeechPartial(nextText);
        this.syncFromStateMachine();
      }
      return;
    }

    if (event.type === 'output_transcript.added') {
      if (event.text.length > 0) {
        this.stateMachine.onAssistantSpeakingDelta(event.text);
        this.syncFromStateMachine();
      }
      return;
    }

    if (event.type === 'turn.done') {
      const transcript: string = event.transcript.trim();
      if (event.role === 'user') {
        if (transcript.length > 0) {
          this.stateMachine.onUserTurnSubmitted(transcript);
          this.syncFromStateMachine();
          this.appendRealtimeTurnToTimeline('user', transcript);
        }
      } else if (event.role === 'assistant') {
        const finalText: string = transcript.length > 0 ? transcript : this.assistantTranscript.trim();
        this.stateMachine.onAssistantTurnCompleted(finalText);
        this.syncFromStateMachine();
        if (finalText.length > 0) {
          this.appendRealtimeTurnToTimeline('assistant', finalText);
        }
      }
      return;
    }

    if (event.type === 'delegation.created') {
      if (event.target !== 'client' || event.prompt.trim().length === 0) return;
      this.executeSchemeBDelegation(epoch, event.itemId, event.prompt.trim()).catch((err: Error): void => {
        hilog.warn(DOMAIN, TAG, 'Delegation error: %{public}s', err.message);
      });
      return;
    }

    if (event.type === 'error') {
      this.stateMachine.setStatusLine(event.message, false);
      this.syncFromStateMachine();
    }
  }

  // Scheme B main-brain delegation loop:
  // delegation.created -> Amber Harmony main brain (ConversationRunService) -> 500B UTF-8 delegation.context_append
  private async executeSchemeBDelegation(epoch: number, itemId: string, prompt: string): Promise<void> {
    if (this.ports === null || this.activeConversationId.length === 0) return;
    this.cancelActiveDelegation();
    this.activeDelegationItemId = itemId;
    this.stateMachine.onAssistantActing('正在由 Amber 主脑处理任务…');
    this.syncFromStateMachine();

    const convId: string = this.activeConversationId;
    const cmd: ConversationSendCommand = {
      kind: 'send',
      parts: [{ type: 'text', text: prompt, metadata: null }],
      dispatchMessageId: newId(),
    };

    try {
      let collectedText: string = '';
      const handle: ConversationRunHandle = this.ports.runService.start(convId, cmd);
      this.activeDelegationRunId = handle.runId;

      this.unsubDelegationRun = this.ports.runService.subscribe(convId, (snap: ConversationRunSnapshot): void => {
        if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId || snap.runId !== handle.runId) return;
        const latest: string = this.extractLatestAssistantText(snap);
        if (latest.length > 0) collectedText = latest;
        if (snap.sending && snap.thinkingHeadline !== undefined && snap.thinkingHeadline.length > 0) {
          this.stateMachine.onAssistantActing(snap.thinkingHeadline);
          this.syncFromStateMachine();
        }
      });

      await handle.done;
      if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId) return;

      const finalSnapshot: ConversationRunSnapshot | null = this.ports.runService.snapshot(convId);
      if (finalSnapshot !== null) {
        const finalCandidate: string = this.extractLatestAssistantText(finalSnapshot);
        if (finalCandidate.length > 0) collectedText = finalCandidate;
      }

      const payload: string = collectedText.trim().length > 0
        ? collectedText.trim() : '主脑已完成执行，但没有返回额外文本。';
      await this.signalingClient.sendDelegationContextAppend(itemId, payload);
      if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId) return;

      this.activeDelegationItemId = '';
      this.activeDelegationRunId = '';
      this.unsubDelegationRun?.();
      this.unsubDelegationRun = null;
      this.stateMachine.markConnected();
      this.syncFromStateMachine();
    } catch (err) {
      if (this.callEpoch !== epoch || this.activeDelegationItemId !== itemId) return;
      const msg: string = err instanceof Error ? err.message : String(err);
      const fallbackNote: string = `后台任务未能完成：${msg}。请简短如实告诉用户。`;
      this.signalingClient.sendDelegationContextAppend(itemId, fallbackNote).catch((): void => {});
      this.activeDelegationItemId = '';
      this.activeDelegationRunId = '';
      this.unsubDelegationRun?.();
      this.unsubDelegationRun = null;
      this.stateMachine.markConnected();
      this.syncFromStateMachine();
    }
  }

  private cancelActiveDelegation(): void {
    this.unsubDelegationRun?.();
    this.unsubDelegationRun = null;
    if (this.activeDelegationRunId.length > 0 && this.activeConversationId.length > 0 && this.ports !== null) {
      this.ports.runService.cancel(this.activeConversationId, this.activeDelegationRunId);
    }
    this.activeDelegationRunId = '';
    this.activeDelegationItemId = '';
  }

  private appendRealtimeTurnToTimeline(role: 'user' | 'assistant', text: string): void {
    if (this.ports === null || this.activeConversationId.length === 0) return;
    const trimmed: string = text.trim();
    if (trimmed.length === 0) return;
    const convId: string = this.activeConversationId;
    const textPart: UIMessagePart = { type: 'text', text: trimmed, metadata: null };
    const msg: UIMessage = makeUIMessage(
      role,
      [textPart],
      { modelId: role === 'assistant' ? 'gpt-live-1.1-codex' : null },
    );
    this.ports.runService.mutateStoredConversation(convId, (latest: Conversation): Conversation => {
      const nextNodes = latest.messageNodes.concat([toMessageNode(msg)]);
      return patchConversation(latest, { messageNodes: nextNodes, updateAt: nowIso() });
    }).then((): void => {
      this.ports?.onSyncTimeline?.();
    }).catch((): void => {});
  }

  // ===== Shared Lifecycle & Timers =====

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
    this.teardownActiveTransports();
    if (this.activeConversationId.length > 0) {
      sharedVoiceCallPromptRegistry.deactivate(this.activeConversationId);
    }
    this.stateMachine.onFailed(message);
    this.syncFromStateMachine();
  }

  private teardownActiveTransports(): void {
    this.clearDurationTimer();
    this.clearEndpointTimer();
    this.clearInterruptBannerTimer();
    this.pendingPartialText = '';
    this.asr.stop();
    this.tts.stop();
    this.cancelActiveCascadedRun();
    this.cancelActiveDelegation();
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
}
