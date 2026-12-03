// voice_reconnect.ts — 弱网/瞬断指数退避静默重连策略 + 记忆/近期上下文预算组装（纯 ArkTS，零 SDK 依赖）
// 对齐 iOS 语音增强 1 & 2：
// 1. 断连柔和提示音 + 指数退避自动重连（带上限与主动挂断即停保护）；
// 2. 重连后无缝续聊摘要；开场本地零延迟组装人设、核心记忆（尊重字数预算）与近期上下文摘要。

import type { UIMessage } from '../chat/message.ts';
import { toText } from '../chat/message.ts';
import { stripAssistantBubbleSplitMarkers } from '../chat/assistant_bubble_split.ts';
import type { VoiceCallTranscriptEntry } from './voice_call_record.ts';
import { isVoiceCallSummaryMessage } from './voice_call_record.ts';

export const VOICE_RECONNECT_BACKOFF_DELAYS_MS: number[] = [1200, 2500, 5000];
export const VOICE_DEFAULT_MEMORY_BUDGET_CHARS: number = 800;
export const VOICE_DEFAULT_RECENT_SUMMARY_BUDGET_CHARS: number = 600;
export const VOICE_DEFAULT_RECONNECT_DIGEST_BUDGET_CHARS: number = 500;

const NON_RECONNECTABLE_CODES: string[] = [
  'not_signed_in',
  'missing_account_id',
  'invalid_url',
];

const NON_RECONNECTABLE_MESSAGE_PATTERNS: string[] = [
  '尚未登录',
  '登录已失效',
  '重新登录',
  '额度不足',
  '麦克风权限',
  '未授予麦克风',
  '不支持 webrtc',
  '不支持麦克风',
  '另一个对话正在通话',
  'unauthorized',
  'authentication',
  'permission',
  'quota',
  'insufficient credit',
  '401',
  '403',
];

export const isVoiceErrorReconnectable = (
  message: string,
  errorCode: string | null = null,
): boolean => {
  const code: string = errorCode !== null ? errorCode.trim().toLowerCase() : '';
  if (code.length > 0 && NON_RECONNECTABLE_CODES.indexOf(code) >= 0) {
    return false;
  }
  const lowered: string = message.trim().toLowerCase();
  if (lowered.length === 0) return true;
  for (let i: number = 0; i < NON_RECONNECTABLE_MESSAGE_PATTERNS.length; i++) {
    if (lowered.indexOf(NON_RECONNECTABLE_MESSAGE_PATTERNS[i]) >= 0) {
      return false;
    }
  }
  return true;
};

export interface VoiceReconnectScheduleResult {
  shouldRetry: boolean;
  attempt: number;
  maxAttempts: number;
  delayMs: number;
}

export class VoiceReconnectPolicy {
  private readonly delaysMs: number[];
  private attemptCount: number = 0;
  private userCancelled: boolean = false;

  constructor(delaysMs: number[] = VOICE_RECONNECT_BACKOFF_DELAYS_MS) {
    this.delaysMs = delaysMs.length > 0 ? delaysMs.slice() : VOICE_RECONNECT_BACKOFF_DELAYS_MS.slice();
  }

  maxAttempts(): number {
    return this.delaysMs.length;
  }

  currentAttempt(): number {
    return this.attemptCount;
  }

  markUserCancelled(): void {
    this.userCancelled = true;
  }

  isUserCancelled(): boolean {
    return this.userCancelled;
  }

  reset(): void {
    this.attemptCount = 0;
    this.userCancelled = false;
  }

  resetBackoffOnly(): void {
    this.attemptCount = 0;
  }

  nextRetry(errorMessage: string, errorCode: string | null = null): VoiceReconnectScheduleResult {
    const max: number = this.delaysMs.length;
    if (this.userCancelled || !isVoiceErrorReconnectable(errorMessage, errorCode)) {
      return { shouldRetry: false, attempt: this.attemptCount, maxAttempts: max, delayMs: 0 };
    }
    if (this.attemptCount >= max) {
      return { shouldRetry: false, attempt: this.attemptCount, maxAttempts: max, delayMs: 0 };
    }
    const delayMs: number = this.delaysMs[this.attemptCount];
    this.attemptCount += 1;
    return {
      shouldRetry: true,
      attempt: this.attemptCount,
      maxAttempts: max,
      delayMs: delayMs,
    };
  }
}

const clipLine = (text: string, maxChars: number): string => {
  const single: string = text.replace(/[\r\n]+/g, ' ').replace(/\s+/g, ' ').trim();
  const chars: string[] = Array.from(single);
  if (chars.length <= maxChars) return single;
  return `${chars.slice(0, maxChars - 1).join('')}…`;
};

export const formatVoiceMemoriesForPrompt = (
  memories: string[],
  maxChars: number = VOICE_DEFAULT_MEMORY_BUDGET_CHARS,
): string => {
  if (memories.length === 0 || maxChars <= 0) return '';
  const lines: string[] = [];
  let used: number = 0;
  const seen: Set<string> = new Set<string>();
  for (let i: number = 0; i < memories.length; i++) {
    const prefixSize: number = lines.length > 0 ? 3 : 2;
    const budget: number = maxChars - used - prefixSize;
    if (budget <= 0) break;
    const cleaned: string = clipLine(memories[i], Math.min(140, budget));
    if (cleaned.length === 0) continue;
    const dedupKey: string = cleaned.toLowerCase();
    if (seen.has(dedupKey)) continue;
    seen.add(dedupKey);
    const bullet: string = `- ${cleaned}`;
    const nextUsed: number = used + (lines.length > 0 ? 1 : 0) + bullet.length;
    if (nextUsed > maxChars) break;
    lines.push(bullet);
    used = nextUsed;
  }
  return lines.join('\n');
};

export const buildRecentConversationDigestForVoice = (
  messages: UIMessage[],
  agentName: string = 'Amber',
  maxTurns: number = 4,
  maxChars: number = VOICE_DEFAULT_RECENT_SUMMARY_BUDGET_CHARS,
): string => {
  if (messages.length === 0 || maxTurns <= 0 || maxChars <= 0) return '';
  const displayAgent: string = agentName.trim().length > 0 ? agentName.trim() : 'Amber';
  const collected: string[] = [];
  let used: number = 0;

  for (let i: number = messages.length - 1; i >= 0 && collected.length < maxTurns; i--) {
    const msg: UIMessage = messages[i];
    if (msg.role !== 'user' && msg.role !== 'assistant') continue;
    if (isVoiceCallSummaryMessage(msg)) continue;
    const cleaned: string = stripAssistantBubbleSplitMarkers(toText(msg), false).trim();
    if (cleaned.length === 0) continue;
    const speaker: string = msg.role === 'user' ? '用户' : displayAgent;
    const line: string = `${speaker}：${clipLine(cleaned, 120)}`;
    const nextUsed: number = used + (collected.length > 0 ? 1 : 0) + line.length;
    if (nextUsed > maxChars && collected.length > 0) break;
    collected.push(line);
    used = nextUsed;
  }

  collected.reverse();
  return collected.join('\n');
};

export const buildReconnectTranscriptDigest = (
  entries: VoiceCallTranscriptEntry[],
  agentName: string = 'Amber',
  maxEntries: number = 6,
  maxChars: number = VOICE_DEFAULT_RECONNECT_DIGEST_BUDGET_CHARS,
): string => {
  if (entries.length === 0 || maxEntries <= 0 || maxChars <= 0) return '';
  const displayAgent: string = agentName.trim().length > 0 ? agentName.trim() : 'Amber';
  const lines: string[] = [];
  let used: number = 0;

  for (let i: number = entries.length - 1; i >= 0 && lines.length < maxEntries; i--) {
    const entry: VoiceCallTranscriptEntry = entries[i];
    const text: string = entry.text.trim();
    if (text.length === 0) continue;
    const speaker: string = entry.role === 'user' ? '用户' : displayAgent;
    const line: string = `${speaker}：${clipLine(text, 90)}`;
    const nextUsed: number = used + (lines.length > 0 ? 1 : 0) + line.length;
    if (nextUsed > maxChars && lines.length > 0) break;
    lines.push(line);
    used = nextUsed;
  }

  lines.reverse();
  return lines.join('\n');
};
