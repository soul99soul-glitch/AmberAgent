// voice_delegation_router.ts — 长任务「边干边聊 + 中途口头纠偏 Steer + 里程碑轻播报」纯逻辑（纯 ArkTS，零 SDK 依赖）
// 1. 已有在途委派时绝不无条件取消：区分显式取消、中途纠偏/追加指令、普通闲聊插话；
// 2. 对任务状态/阶段变化做 >= 6 秒节流与去重轻播报，避免刷屏。

import { isExplicitStopCommand, isLightweightBackchannel } from './voice_call_state.ts';

export type InFlightDelegationIntent = 'cancel' | 'steer' | 'chitchat' | 'new_delegation';

export interface InFlightDelegationDecision {
  intent: InFlightDelegationIntent;
  steerText: string;
  reason: string;
}

export const VOICE_MILESTONE_MIN_INTERVAL_MS: number = 6000;

const CANCEL_TASK_PHRASES: string[] = [
  '算了别查了', '别查了', '不用查了', '不用做了', '别做了', '取消任务', '停止任务',
  '停掉任务', '先别查了', '先别做了', '先取消', '算了不用了', '停一下别弄了',
  '取消刚才的', '别执行了', '不要执行了', 'cancel task', 'stop task', 'abort task',
  'never mind cancel', 'forget it',
];

const STEER_PREFIX_OR_MARKERS: string[] = [
  '改成', '换成', '改为', '换为', '顺便', '顺带', '加一个', '加上', '再加',
  '补充一下', '补充', '重点看', '重点查', '主要看', '优先看', '其实我要', '其实我想',
  '不对我要', '不是我要', '不要查', '别查这个查', '再帮我', '对了帮我', '对了再',
  '只看', '只要', '过滤掉', '排除', '范围缩小', '改查', '改看', '改用',
  'instead', 'actually', 'also check', 'also include', 'focus on', 'change to', 'switch to',
];

const PROGRESS_OR_CHITCHAT_PATTERNS: string[] = [
  '好了没', '好了吗', '怎么样了', '进度怎么样', '查到哪了', '还要多久', '快好了吗',
  '好慢', '有点慢', '还在查吗', '你在干嘛', '在干嘛', '在忙什么', '等一下', '我等你',
  '慢慢来', '没事你查', '不着急', '加油', 'how is it going', 'almost done', 'still working',
  'take your time', 'no rush',
];

const GENERIC_NOISE_HEADLINES: string[] = [
  '正在思考', '思考中', '正在思考分析', '正在由 amber 主脑处理任务', '正在由 amber 主脑处理任务…',
  '正在处理', '处理中', '正在准备', '准备中', '正在整理回复', '正在生成回复',
  '正在执行工具', '正在调用工具处理', 'thinking', 'processing',
];

const INTERNAL_STATUS_PREFIX_RE: RegExp =
  /^(?:正在思考|思考中|正在调用|正在执行工具|正在整理回复|正在生成回复|正在思考分析|排队等待|thinking\b|processing\b|calling\s)/i;

const RAW_TOOL_IDENTIFIER_RE: RegExp = /\b[a-z]+_[a-z0-9_]+\b/;

const HANGUP_UTTERANCES: string[] = [
  '挂了吧', '挂断', '挂断通话', '结束通话', '挂断电话', '先挂了', '拜拜', '再见', '先这样', 'bye', 'goodbye',
];

const normalizeCompact = (raw: string): string =>
  raw.trim().toLowerCase().replace(/[\s.,!?;:'"~`()\[\]{}，。！？；：、…—\-·]+/g, '');

const containsAny = (text: string, patterns: string[]): boolean => {
  for (let i: number = 0; i < patterns.length; i++) {
    if (text.indexOf(patterns[i]) >= 0) return true;
  }
  return false;
};

export const isVoiceHangupUtterance = (utterance: string): boolean =>
  HANGUP_UTTERANCES.includes(normalizeCompact(utterance));

export const isVoiceHangupDelegation = (prompt: string): boolean =>
  /\bvoice_call\b/i.test(prompt) && (
    /\baction["']?\s*[:=]\s*["']?end\b/i.test(prompt)
    || /(?:挂断|结束)(?:语音)?(?:通话|电话)/.test(prompt));

export const classifyInFlightDelegationIntent = (
  utterance: string,
  hasActiveDelegation: boolean,
): InFlightDelegationDecision => {
  const trimmed: string = utterance.trim();
  if (!hasActiveDelegation) {
    return {
      intent: 'new_delegation',
      steerText: trimmed,
      reason: '当前无在途任务',
    };
  }
  if (trimmed.length === 0 || isLightweightBackchannel(trimmed)) {
    return {
      intent: 'chitchat',
      steerText: '',
      reason: '轻附和不打断在途任务',
    };
  }

  const compact: string = normalizeCompact(trimmed);
  const lowered: string = trimmed.toLowerCase();

  // 1. Explicit cancellation
  if (isExplicitStopCommand(trimmed)
    || CANCEL_TASK_PHRASES.some((phrase: string): boolean => normalizeCompact(phrase) === compact)) {
    return {
      intent: 'cancel',
      steerText: '',
      reason: '用户显式取消在途任务',
    };
  }

  // 2. Mid-flight steer / amendment / supplemental instruction
  if (containsAny(compact, STEER_PREFIX_OR_MARKERS) || containsAny(lowered, STEER_PREFIX_OR_MARKERS)) {
    return {
      intent: 'steer',
      steerText: trimmed,
      reason: '用户中途纠偏或补充要求',
    };
  }

  // 3. Progress inquiry or casual chitchat -> keep delegation running
  if (containsAny(compact, PROGRESS_OR_CHITCHAT_PATTERNS) || containsAny(lowered, PROGRESS_OR_CHITCHAT_PATTERNS)) {
    return {
      intent: 'chitchat',
      steerText: '',
      reason: '进度询问或边干边聊，保持在途任务',
    };
  }

  // Default while delegation is active: treat short casual utterances as chitchat so we don't kill running work
  return {
    intent: 'chitchat',
    steerText: '',
    reason: '在途任务期间默认边干边聊不中断',
  };
};

// When Codex Realtime itself emits a second delegation.created while one is already running,
// decide whether to cancel, live-steer the existing run, or accept as a replacement.
export const classifyDelegationCreatedWhileBusy = (
  incomingPrompt: string,
  hasActiveDelegation: boolean,
): InFlightDelegationDecision => {
  const trimmed: string = incomingPrompt.trim();
  if (!hasActiveDelegation) {
    return { intent: 'new_delegation', steerText: trimmed, reason: '无在途委派' };
  }
  // Explicit voice_call(action="end") hangup must never be swallowed as steer
  if (isVoiceHangupDelegation(trimmed)) {
    return { intent: 'new_delegation', steerText: trimmed, reason: '挂断通话指令优先执行' };
  }

  return classifyInFlightDelegationIntent(trimmed, true);
};

export const formatMilestoneContextHint = (headline: string): string => {
  const cleaned: string = headline.replace(/[\r\n\t]+/g, ' ').replace(/\s+/g, ' ').trim();
  return `【后台进展轻提示】当前进展：${cleaned}。请顺口用半句极短口语轻轻同步一下，不要长篇展开。`;
};

export class VoiceMilestoneAnnouncer {
  private readonly minIntervalMs: number;
  private lastAnnouncedAt: number = 0;
  private readonly announcedHeadlines: Set<string> = new Set<string>();

  constructor(minIntervalMs: number = VOICE_MILESTONE_MIN_INTERVAL_MS) {
    this.minIntervalMs = Math.max(1000, minIntervalMs);
  }

  consider(rawHeadline: string, nowMs: number = Date.now()): string | null {
    const cleaned: string = rawHeadline.replace(/[\r\n\t]+/g, ' ').replace(/\s+/g, ' ').trim();
    if (cleaned.length < 2) return null;
    const norm: string = normalizeCompact(cleaned);
    if (norm.length === 0) return null;

    for (let i: number = 0; i < GENERIC_NOISE_HEADLINES.length; i++) {
      if (norm === normalizeCompact(GENERIC_NOISE_HEADLINES[i])) {
        return null;
      }
    }
    if (INTERNAL_STATUS_PREFIX_RE.test(cleaned) || RAW_TOOL_IDENTIFIER_RE.test(cleaned)) {
      return null;
    }

    if (this.announcedHeadlines.has(norm)) {
      return null;
    }

    if (this.lastAnnouncedAt > 0 && (nowMs - this.lastAnnouncedAt) < this.minIntervalMs) {
      return null;
    }

    this.lastAnnouncedAt = nowMs;
    this.announcedHeadlines.add(norm);
    return cleaned.length > 48 ? `${cleaned.substring(0, 48)}…` : cleaned;
  }

  reset(): void {
    this.lastAnnouncedAt = 0;
    this.announcedHeadlines.clear();
  }
}
