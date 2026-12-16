// voice_call_state.ts — 全双工语音通话状态机、语义端点策略与打断/附和判定（纯 ArkTS，零 SDK 依赖）
// 对齐 iOS VoiceCallState.swift。

import type { VoiceCallEngineMode, VoiceCallInterruptMode } from './voice_settings.ts';

export type VoiceCallPhase =
  'idle' | 'connecting' | 'listening' | 'hearing' | 'thinking' | 'acting' |
  'speaking' | 'interrupted' | 'failed' | 'ended';

export type VoiceAudioRoute = 'speaker' | 'receiver' | 'bluetooth' | 'headphones';

export type SpokenDirectiveKind = 'stop' | 'backchannel' | 'utterance';

export const isVoiceCallPhaseActive = (phase: VoiceCallPhase): boolean =>
  phase === 'connecting' || phase === 'listening' || phase === 'hearing' ||
  phase === 'thinking' || phase === 'acting' || phase === 'speaking' || phase === 'interrupted';

export const keepsVoiceCallSurfaceVisible = (phase: VoiceCallPhase): boolean =>
  isVoiceCallPhaseActive(phase) || phase === 'failed';

export const acceptsUserSpeechInPhase = (phase: VoiceCallPhase): boolean =>
  phase === 'listening' || phase === 'hearing' || phase === 'interrupted';

export const isHeadwornAudioRoute = (route: VoiceAudioRoute): boolean =>
  route === 'bluetooth' || route === 'headphones';

export const voiceCallPhaseTitle = (phase: VoiceCallPhase): string => {
  if (phase === 'connecting') return '正在接通…';
  if (phase === 'listening') return '正在聆听';
  if (phase === 'hearing') return '听见你在说…';
  if (phase === 'thinking') return '正在思考';
  if (phase === 'acting') return '正在处理任务';
  if (phase === 'speaking') return '正在说话';
  if (phase === 'interrupted') return '已打断，请说';
  if (phase === 'failed') return '通话中断';
  if (phase === 'ended') return '通话已结束';
  return '未通话';
};

// ===== Semantic Endpointing Policy =====

export const VOICE_REGULAR_SILENCE_MS: number = 1050;
export const VOICE_INCOMPLETE_CLAUSE_SILENCE_MS: number = 1750;

const INCOMPLETE_TRAILING_PUNCTUATION: string[] = [
  '，', ',', '、', '：', ':', '…', '...', '—', '-', '；', ';',
];

const INCOMPLETE_TRAILING_CONNECTORS: string[] = [
  '然后呢', '然后', '但是', '不过', '因为', '所以', '如果', '就是',
  '那个', '嗯', '啊', '还有', '另外', '我想问一下', '我想问',
  '请问一下', '帮我看一下', '麻烦帮我', '顺便', '其实',
  'and', 'but', 'so', 'because', 'if', 'well', 'um', 'uh', 'like',
];

const isAsciiOnly = (text: string): boolean => {
  for (let i: number = 0; i < text.length; i++) {
    if (text.charCodeAt(i) > 127) return false;
  }
  return true;
};

export const recommendedEndpointSilenceMs = (partialTranscript: string): number => {
  const trimmed: string = partialTranscript.trim();
  if (trimmed.length === 0) return VOICE_REGULAR_SILENCE_MS;

  for (let i: number = 0; i < INCOMPLETE_TRAILING_PUNCTUATION.length; i++) {
    if (trimmed.endsWith(INCOMPLETE_TRAILING_PUNCTUATION[i])) {
      return VOICE_INCOMPLETE_CLAUSE_SILENCE_MS;
    }
  }

  const lowered: string = trimmed.toLowerCase();
  for (let i: number = 0; i < INCOMPLETE_TRAILING_CONNECTORS.length; i++) {
    const connector: string = INCOMPLETE_TRAILING_CONNECTORS[i];
    if (isAsciiOnly(connector)) {
      if (lowered === connector || lowered.endsWith(` ${connector}`)) {
        return VOICE_INCOMPLETE_CLAUSE_SILENCE_MS;
      }
    } else if (lowered.endsWith(connector)) {
      return VOICE_INCOMPLETE_CLAUSE_SILENCE_MS;
    }
  }

  return VOICE_REGULAR_SILENCE_MS;
};

// ===== Barge-in & Backchannel Guard Policy =====

export const VOICE_RAPID_BARGE_IN_WINDOW_MS: number = 5000;
export const VOICE_PATIENCE_FIRST_FLOOR_MS: number = 2400;
export const VOICE_PATIENCE_ESCALATED_FLOOR_MS: number = 3200;

export class VoiceBargeInPatience {
  playbackStartedAt: number | null = null;
  private confirmed: number = 0;
  private pending: number | null = null;

  floorMs(): number {
    return this.pending ?? this.confirmed;
  }

  detect(now: number, thinking: boolean = false): void {
    if (this.pending !== null) return;
    const rapid: boolean = thinking || this.playbackStartedAt === null
      || now - this.playbackStartedAt <= VOICE_RAPID_BARGE_IN_WINDOW_MS;
    this.pending = !rapid ? 0 : (this.confirmed === 0 ? VOICE_PATIENCE_FIRST_FLOOR_MS : VOICE_PATIENCE_ESCALATED_FLOOR_MS);
  }

  confirm(now: number, thinking: boolean = false): void {
    this.detect(now, thinking);
    this.confirmed = this.floorMs();
    this.pending = null;
    this.playbackStartedAt = null;
  }

  discardDetection(): void {
    this.pending = null;
  }

  reset(): void {
    this.pending = null;
    this.confirmed = 0;
    this.playbackStartedAt = null;
  }
}

export const VOICE_SUSTAINED_SPEECH_MS: number = 220;
export const VOICE_INTERRUPT_FADE_OUT_MS: number = 50;
export const VOICE_INTERRUPTED_BANNER_MS: number = 1400;
export const VOICE_FALLBACK_NOTICE_AUTO_CLEAR_MS: number = 4500;

const BACKCHANNEL_TOKENS: string[] = [
  '嗯', '嗯嗯', '哦', '噢', '啊', '好', '好的', '好嘞', '好哒', '行', '行吧',
  '对', '对对', '对的', '是的', '明白', '收到', '了解', '知道了', '继续', '可以',
  'ok', 'okay', 'yeah', 'yep', 'yes', 'uh-huh', 'uh huh', 'mm', 'mhm', 'mm-hmm', 'got it', 'right',
];

const EXPLICIT_STOP_PHRASES: string[] = [
  '停', '停一下', '先停一下', '别说了', '先别说了', '先别发了', '别发了',
  '停止', '暂停', '取消', '算了', '不用了', '打住',
  'stop', 'stop it', 'cancel', 'hold on', 'wait stop', 'never mind',
];

const normalizeDirectiveText = (raw: string): string => {
  return raw
    .trim()
    .replace(/^[\s.,!?;:'"~`()\[\]{}，。！？；：、…—\-·]+|[\s.,!?;:'"~`()\[\]{}，。！？；：、…—\-·]+$/g, '')
    .toLowerCase();
};

export const shouldTriggerAutomaticBargeIn = (
  mode: VoiceCallInterruptMode,
  route: VoiceAudioRoute,
): boolean => {
  if (mode === 'auto') return true;
  if (mode === 'headphones_only') return isHeadwornAudioRoute(route);
  return false;
};

export const isLightweightBackchannel = (text: string): boolean => {
  const normalized: string = normalizeDirectiveText(text);
  if (normalized.length === 0 || normalized.length > 8) return false;
  return BACKCHANNEL_TOKENS.indexOf(normalized) >= 0;
};

export const isExplicitStopCommand = (text: string): boolean => {
  const normalized: string = normalizeDirectiveText(text);
  if (normalized.length === 0 || normalized.length > 14) return false;
  if (EXPLICIT_STOP_PHRASES.indexOf(normalized) >= 0) return true;
  return normalized.startsWith('先别发') || normalized.startsWith('先停') || normalized.startsWith('别说了');
};

export const classifySpokenDirective = (text: string): SpokenDirectiveKind => {
  if (isExplicitStopCommand(text)) return 'stop';
  if (isLightweightBackchannel(text)) return 'backchannel';
  return 'utterance';
};

// ===== Dynamic Voice Call Spoken Prompt =====

export const VOICE_DEVICE_DELEGATION = '向 iPhone、小米、OPPO、鸿蒙或 Mac 发指令、查询在线设备或查看最新跨端回执时，统一委派主脑 delegate_to_main_brain。对端执行中不代表已完成，异步回执会自动推送到当前通话，无需轮询。' +
  '查询用户当前位置、附近地点、导航或打车时也调用 delegate_to_main_brain，先用 get_current_location 获取位置，再配合地图或出行工具。粗略位置不能当作精确上车点。';

export const VOICE_CALL_SPOKEN_STYLE_PROMPT: string = [
  '【语音通话模式（仅本通电话生效）】',
  '你正在与用户进行实时语音通话。请遵守以下口语交流规则：',
  '1. 口播部分像真人打电话一样自然简洁，不念出 Markdown 排版符号与裸网址。',
  '2. 每次先直接给核心结论，控制在 2–4 句短话内，留出对方接话和追问的呼吸感，不要一口气输出长篇大论。',
  '3. 需要把查到的资料、链接、代码、图文、表格或长清单留给用户在屏幕上查看，或用户明确要求“放到对话里”时，必须按当前通道规则调用 send_to_chat（或经主脑委派）真实写入主对话流，收到 visible=true 后才简短口播告知已发送；严禁未实际发送就口头声称已放到对话里。',
  '4. 区分停顿指令与轻附和：若用户明确说“停”“先别发了”“先取消”，立即中止当前回复或任务并简短确认；若仅是极短附和（如“嗯”“好的”），保持自然节奏，不要把它当成打断或新需求反复追问。',
].join('\n');

export class VoiceCallPromptRegistry {
  private activeConversationIds: Set<string> = new Set<string>();
  private anonymousCount: number = 0;

  activate(conversationId: string): void {
    const norm: string = conversationId.trim().toLowerCase();
    if (norm.length > 0) {
      this.activeConversationIds.add(norm);
    } else {
      this.anonymousCount++;
    }
  }

  deactivate(conversationId: string): void {
    const norm: string = conversationId.trim().toLowerCase();
    if (norm.length > 0) {
      this.activeConversationIds.delete(norm);
    } else {
      this.anonymousCount = Math.max(0, this.anonymousCount - 1);
    }
  }

  isActiveFor(conversationId: string): boolean {
    const norm: string = conversationId.trim().toLowerCase();
    if (norm.length > 0) {
      return this.activeConversationIds.has(norm);
    }
    return this.anonymousCount > 0;
  }

  hasAnyActive(): boolean {
    return this.activeConversationIds.size > 0 || this.anonymousCount > 0;
  }

  reset(): void {
    this.activeConversationIds.clear();
    this.anonymousCount = 0;
  }
}

export const sharedVoiceCallPromptRegistry: VoiceCallPromptRegistry = new VoiceCallPromptRegistry();

// ===== Deterministic Call State Machine =====

export interface VoiceCallStateSnapshot {
  phase: VoiceCallPhase;
  engineMode: VoiceCallEngineMode;
  muted: boolean;
  audioRoute: VoiceAudioRoute;
  durationSeconds: number;
  userTranscript: string;
  assistantTranscript: string;
  statusLine: string;
  errorMessage: string;
  fallbackNotice: string;
}

export class VoiceCallStateMachine {
  private state: VoiceCallStateSnapshot;

  constructor(engineMode: VoiceCallEngineMode = 'cascaded') {
    this.state = {
      phase: 'idle',
      engineMode: engineMode,
      muted: false,
      audioRoute: 'speaker',
      durationSeconds: 0,
      userTranscript: '',
      assistantTranscript: '',
      statusLine: '',
      errorMessage: '',
      fallbackNotice: '',
    };
  }

  snapshot(): VoiceCallStateSnapshot {
    return {
      phase: this.state.phase,
      engineMode: this.state.engineMode,
      muted: this.state.muted,
      audioRoute: this.state.audioRoute,
      durationSeconds: this.state.durationSeconds,
      userTranscript: this.state.userTranscript,
      assistantTranscript: this.state.assistantTranscript,
      statusLine: this.state.statusLine,
      errorMessage: this.state.errorMessage,
      fallbackNotice: this.state.fallbackNotice,
    };
  }

  beginConnect(engineMode: VoiceCallEngineMode): VoiceCallStateSnapshot {
    this.state = {
      phase: 'connecting',
      engineMode: engineMode,
      muted: false,
      audioRoute: this.state.audioRoute,
      durationSeconds: 0,
      userTranscript: '',
      assistantTranscript: '',
      statusLine: engineMode === 'gemini_live'
        ? '正在连接 Gemini Live 实时语音…'
        : (engineMode === 'codex_realtime' ? '正在建立极速语音通道…' : '正在准备语音通话…'),
      errorMessage: '',
      fallbackNotice: '',
    };
    return this.snapshot();
  }

  markConnected(): VoiceCallStateSnapshot {
    if (this.state.phase !== 'connecting') return this.snapshot();
    this.state.phase = 'listening';
    this.state.statusLine = '';
    this.state.errorMessage = '';
    return this.snapshot();
  }

  setMuted(muted: boolean): VoiceCallStateSnapshot {
    this.state.muted = muted;
    return this.snapshot();
  }

  setAudioRoute(route: VoiceAudioRoute): VoiceCallStateSnapshot {
    this.state.audioRoute = route;
    return this.snapshot();
  }

  tickSecond(): VoiceCallStateSnapshot {
    if (isVoiceCallPhaseActive(this.state.phase) && this.state.phase !== 'connecting') {
      this.state.durationSeconds += 1;
    }
    return this.snapshot();
  }

  setStatusLine(line: string, acting: boolean = false): VoiceCallStateSnapshot {
    this.state.statusLine = line;
    if (acting && isVoiceCallPhaseActive(this.state.phase)) {
      this.state.phase = 'acting';
    }
    return this.snapshot();
  }

  setFallbackNotice(notice: string): VoiceCallStateSnapshot {
    this.state.fallbackNotice = notice;
    return this.snapshot();
  }

  onUserSpeechPartial(text: string): VoiceCallStateSnapshot {
    const trimmed: string = text.trim();
    if (trimmed.length === 0) return this.snapshot();
    this.state.userTranscript = trimmed;
    if (acceptsUserSpeechInPhase(this.state.phase)) {
      this.state.phase = 'hearing';
    }
    return this.snapshot();
  }

  onUserTurnSubmitted(text: string, transcriptOnly: boolean = false): VoiceCallStateSnapshot {
    this.state.userTranscript = text.trim();
    if (transcriptOnly) return this.snapshot();
    this.state.assistantTranscript = '';
    if (this.state.phase !== 'acting') {
      this.state.phase = 'thinking';
      this.state.statusLine = '';
    }
    return this.snapshot();
  }

  onAssistantActing(statusLine: string): VoiceCallStateSnapshot {
    this.state.phase = 'acting';
    this.state.statusLine = statusLine;
    return this.snapshot();
  }

  clearAssistantTranscript(): VoiceCallStateSnapshot {
    this.state.assistantTranscript = '';
    return this.snapshot();
  }

  onAssistantSpeakingDelta(delta: string, resetPrevious: boolean = false): VoiceCallStateSnapshot {
    if (delta.length === 0) return this.snapshot();
    this.state.assistantTranscript = resetPrevious ? delta : (this.state.assistantTranscript + delta);
    if (this.state.phase !== 'acting') {
      this.state.phase = 'speaking';
    }
    return this.snapshot();
  }

  onAssistantSpeakingStarted(): VoiceCallStateSnapshot {
    if (isVoiceCallPhaseActive(this.state.phase)) {
      this.state.phase = 'speaking';
    }
    return this.snapshot();
  }

  onAssistantTurnCompleted(finalTranscript?: string): VoiceCallStateSnapshot {
    if (finalTranscript !== undefined && finalTranscript.trim().length > 0) {
      this.state.assistantTranscript = finalTranscript.trim();
    }
    if (isVoiceCallPhaseActive(this.state.phase)) {
      this.state.phase = 'listening';
      this.state.statusLine = '';
    }
    return this.snapshot();
  }

  onDelegationAckCompleted(): VoiceCallStateSnapshot {
    this.state.assistantTranscript = '';
    return this.snapshot();
  }

  settleToListening(): VoiceCallStateSnapshot {
    if (isVoiceCallPhaseActive(this.state.phase)) {
      this.state.phase = 'listening';
      this.state.statusLine = '';
    }
    return this.snapshot();
  }

  onInterrupted(reasonLine: string = ''): VoiceCallStateSnapshot {
    if (!isVoiceCallPhaseActive(this.state.phase)) return this.snapshot();
    this.state.phase = 'interrupted';
    this.state.statusLine = reasonLine;
    return this.snapshot();
  }

  settleInterruptedToListening(): VoiceCallStateSnapshot {
    if (this.state.phase === 'interrupted') {
      this.state.phase = 'listening';
      this.state.statusLine = '';
    }
    return this.snapshot();
  }

  onFailed(message: string): VoiceCallStateSnapshot {
    this.state.phase = 'failed';
    this.state.errorMessage = message.trim().length > 0 ? message.trim() : '语音通话意外中断，请重试。';
    this.state.statusLine = '';
    return this.snapshot();
  }

  endCall(): VoiceCallStateSnapshot {
    this.state.phase = 'ended';
    this.state.statusLine = '';
    return this.snapshot();
  }

  resetIdle(): VoiceCallStateSnapshot {
    this.state.phase = 'idle';
    this.state.durationSeconds = 0;
    this.state.userTranscript = '';
    this.state.assistantTranscript = '';
    this.state.statusLine = '';
    this.state.errorMessage = '';
    this.state.fallbackNotice = '';
    return this.snapshot();
  }
}

export const formatCallDuration = (seconds: number): string => {
  const clamped: number = Math.max(0, Math.floor(seconds));
  const mins: number = Math.floor(clamped / 60);
  const secs: number = clamped % 60;
  const mm: string = mins < 10 ? `0${mins}` : `${mins}`;
  const ss: string = secs < 10 ? `0${secs}` : `${secs}`;
  return `${mm}:${ss}`;
};

export const formatCallTimelineSummary = (seconds: number): string =>
  `📞 语音通话 · ${formatCallDuration(seconds)}`;
