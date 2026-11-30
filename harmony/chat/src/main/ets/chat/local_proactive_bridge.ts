// local_proactive_bridge — 本机定时任务与主对话 / 专职 Bot 双向桥接（纯 ArkTS，零 SDK 依赖）
// 对齐 Android LocalProactiveMainBridge.kt：
// 1. 注入目标会话近 8 轮只读上下文（有单条与总字符上限，不污染原会话）
// 2. 非静默结果通过确定性 projectionKey 幂等投影回目标会话
// 3. 绑定专职 Bot 路由与已删除 Bot 安全回退主会话

import type { Conversation, MessageNode } from './conversation.ts';
import { patchConversation, toMessageNode } from './conversation.ts';
import type { UIMessage, UIMessagePart } from './message.ts';
import { makeUIMessage } from './message.ts';
import { nowIso } from './ids.ts';
import { LOCAL_ORIGIN_LEDGER_ID } from './message_interactions.ts';
import { readInterjectionKind } from './inbound_turn_triage.ts';
import type { SpecialistBot } from './specialist_bot.ts';

export const PROACTIVE_BRIDGE_MAX_MESSAGES: number = 8;
export const PROACTIVE_BRIDGE_MAX_PER_MESSAGE_CHARS: number = 280;
export const PROACTIVE_BRIDGE_MAX_TOTAL_CHARS: number = 2000;
export const PROACTIVE_BRIDGE_MAX_REPLY_CHARS: number = 4000;

const SILENT_PROACTIVE_SENTINELS: ReadonlyArray<string> = [
  'heartbeat_ok',
  'no_reply',
  '无需汇报',
  '暂无变化',
  '无变化',
];

export interface CronRoutingTarget {
  conversationId: string;
  specialistBot: SpecialistBot | null;
  fellBackToMain: boolean;
}

export interface ProjectLocalProactiveParams {
  targetConversationId: string;
  sourceConversationId: string;
  projectionKey: string;
  taskTitle?: string | null;
  replyText?: string | null;
}

export interface ProjectLocalProactiveResult {
  conversation: Conversation;
  status: 'inserted' | 'already_present' | 'rejected';
  messageId: string;
}

/**
 * 提取目标会话最近 maxMessages 轮只读对话上下文（跳过临时插话消息）。
 */
export const formatRecentConversationContext = (
  conversation: Conversation | null,
  maxMessages: number = PROACTIVE_BRIDGE_MAX_MESSAGES,
  maxPerMessageChars: number = PROACTIVE_BRIDGE_MAX_PER_MESSAGE_CHARS,
  maxTotalChars: number = PROACTIVE_BRIDGE_MAX_TOTAL_CHARS,
): string | null => {
  if (conversation === null || conversation.messageNodes.length === 0) return null;
  const candidates: string[] = [];
  for (const node of conversation.messageNodes) {
    const msg: UIMessage | undefined = node.messages[node.selectIndex];
    if (msg === undefined) continue;
    if (msg.role !== 'user' && msg.role !== 'assistant') continue;
    if (readInterjectionKind(msg) !== null) continue;
    const textParts: string[] = [];
    for (const p of msg.parts) {
      if (p.type === 'text') {
        const trimmed: string = p.text.trim();
        if (trimmed.length > 0) textParts.push(trimmed);
      }
    }
    const body: string = textParts.join('\n').trim().replace(/\n{3,}/g, '\n\n');
    if (body.length === 0) continue;
    const roleLabel: string = msg.role === 'user' ? '用户' : '助手';
    const clipped: string = body.length > maxPerMessageChars
      ? `${body.substring(0, maxPerMessageChars).trimEnd()}…`
      : body;
    candidates.push(`[${roleLabel}] ${clipped}`);
  }
  if (candidates.length === 0) return null;
  const limit: number = Math.max(1, maxMessages);
  const tail: string[] = candidates.length > limit ? candidates.slice(candidates.length - limit) : candidates;

  const selectedReversed: string[] = [];
  let totalChars: number = 0;
  for (let i: number = tail.length - 1; i >= 0; i--) {
    const line: string = tail[i];
    const added: number = line.length + (selectedReversed.length === 0 ? 0 : 1);
    if (selectedReversed.length > 0 && totalChars + added > maxTotalChars) break;
    selectedReversed.push(line);
    totalChars += added;
  }
  if (selectedReversed.length === 0) return null;
  return selectedReversed.reverse().join('\n');
};

/**
 * 解析定时任务的路由目标：优先绑定存在的专职 Bot；若未绑定或 Bot 已删除则安全回退主会话。
 */
export const resolveCronRoutingTarget = (
  targetBotId: string | null | undefined,
  findBot: (id: string) => SpecialistBot | null,
  mainConversationId: string | null | undefined,
): CronRoutingTarget | null => {
  const cleanBotId: string = typeof targetBotId === 'string' ? targetBotId.trim() : '';
  if (cleanBotId.length > 0) {
    const bound: SpecialistBot | null = findBot(cleanBotId);
    if (bound !== null) {
      return {
        conversationId: bound.conversationId,
        specialistBot: bound,
        fellBackToMain: false,
      };
    }
  }
  const cleanMain: string = typeof mainConversationId === 'string' ? mainConversationId.trim() : '';
  if (cleanMain.length === 0) return null;
  return {
    conversationId: cleanMain,
    specialistBot: null,
    fellBackToMain: cleanBotId.length > 0,
  };
};

export const extractProactiveRunReplyText = (
  conversation: Conversation | null,
  messageId?: string | null,
): string | null => {
  if (conversation === null || conversation.messageNodes.length === 0) return null;
  const cleanId: string = typeof messageId === 'string' ? messageId.trim() : '';
  let target: UIMessage | null = null;
  if (cleanId.length > 0) {
    for (const node of conversation.messageNodes) {
      for (const m of node.messages) {
        if (m.id === cleanId && m.role === 'assistant') {
          target = m;
          break;
        }
      }
      if (target !== null) break;
    }
  } else {
    for (let i: number = conversation.messageNodes.length - 1; i >= 0; i--) {
      const node: MessageNode = conversation.messageNodes[i];
      const msg: UIMessage | undefined = node.messages[node.selectIndex];
      if (msg !== undefined && msg.role === 'assistant') {
        target = msg;
        break;
      }
    }
  }
  if (target === null) return null;
  const segments: string[] = [];
  for (const p of target.parts) {
    if (p.type === 'text') {
      const trimmed: string = p.text.trim();
      if (trimmed.length > 0) segments.push(trimmed);
    }
  }
  const joined: string = segments.join('\n\n').trim();
  if (joined.length === 0) return null;
  return joined.length > PROACTIVE_BRIDGE_MAX_REPLY_CHARS
    ? joined.substring(0, PROACTIVE_BRIDGE_MAX_REPLY_CHARS)
    : joined;
};

export const isSilentProactiveReply = (text?: string | null): boolean => {
  const trimmed: string = typeof text === 'string' ? text.trim() : '';
  if (trimmed.length === 0) return true;
  const normalized: string = trimmed.replace(/^[`"'.,。!！]+|[`"'.,。!！]+$/g, '').toLowerCase();
  return SILENT_PROACTIVE_SENTINELS.indexOf(normalized) >= 0;
};

export const formatProjectedProactiveMessage = (
  taskTitle: string | null | undefined,
  replyText: string,
): string => {
  const cleanReply: string = replyText.trim();
  const cleanTitle: string = typeof taskTitle === 'string' ? taskTitle.trim() : '';
  if (cleanTitle.length === 0) return cleanReply;
  if (cleanReply.startsWith(`【${cleanTitle}】`) || cleanReply.startsWith(`**${cleanTitle}**`)) {
    return cleanReply;
  }
  return `【${cleanTitle}】\n\n${cleanReply}`;
};

// 双 32-bit FNV-1a 拼接生成确定性稳定消息 ID（纯 ArkTS，零外部依赖）
export const deterministicLocalProactiveMessageId = (projectionKey: string): string => {
  const input: string = `amber:local-proactive:${projectionKey}`;
  let h1: number = 0x811c9dc5;
  let h2: number = 0x9e3779b9;
  for (let i: number = 0; i < input.length; i++) {
    const c: number = input.charCodeAt(i);
    h1 ^= c;
    h1 = Math.imul(h1, 0x01000193);
    h2 ^= (c + i * 31);
    h2 = Math.imul(h2, 0x85ebca6b);
  }
  const hex1: string = (h1 >>> 0).toString(16).padStart(8, '0');
  const hex2: string = (h2 >>> 0).toString(16).padStart(8, '0');
  return `local-proactive-${hex1}-${hex2}`;
};

/**
 * 幂等投影非静默定时任务结果到目标会话。
 */
export const projectLocalProactiveResultToConversation = (
  targetConversation: Conversation,
  params: ProjectLocalProactiveParams,
): ProjectLocalProactiveResult => {
  const messageId: string = deterministicLocalProactiveMessageId(params.projectionKey);
  if (isSilentProactiveReply(params.replyText)) {
    return { conversation: targetConversation, status: 'rejected', messageId };
  }
  const cleanTarget: string = params.targetConversationId.trim();
  if (cleanTarget.length === 0 || cleanTarget !== targetConversation.id) {
    return { conversation: targetConversation, status: 'rejected', messageId };
  }
  if (cleanTarget === params.sourceConversationId.trim()) {
    return { conversation: targetConversation, status: 'already_present', messageId };
  }
  const eventId: string = `local-proactive:${params.projectionKey}`;
  for (const node of targetConversation.messageNodes) {
    for (const msg of node.messages) {
      if (msg.id === messageId || (msg.originRef !== undefined && msg.originRef.eventId === eventId)) {
        return { conversation: targetConversation, status: 'already_present', messageId };
      }
    }
  }
  const body: string = formatProjectedProactiveMessage(params.taskTitle, (params.replyText ?? '').trim());
  const parts: UIMessagePart[] = [{ type: 'text', text: body, metadata: null }];
  const now: string = nowIso();
  const projectedMsg: UIMessage = makeUIMessage('assistant', parts, {
    id: messageId,
    createdAt: now,
    finishedAt: now,
    originRef: {
      conversationId: cleanTarget,
      originLedgerId: LOCAL_ORIGIN_LEDGER_ID,
      eventId,
    },
  });
  const nextConv: Conversation = patchConversation(targetConversation, {
    messageNodes: targetConversation.messageNodes.concat([toMessageNode(projectedMsg)]),
    updateAt: now,
  });
  return { conversation: nextConv, status: 'inserted', messageId };
};

export const isLocalProactiveResult = (message: UIMessage): boolean =>
  message.originRef?.originLedgerId === LOCAL_ORIGIN_LEDGER_ID
    && message.originRef.eventId.startsWith('local-proactive:');

// A foreground checkpoint can predate a cron result inserted on the same
// conversation write tail. Keep those independently committed messages.
export const preserveLocalProactiveResults = (
  target: Conversation,
  latest: Conversation | null,
): Conversation => {
  if (latest === null) return target;
  const projected: MessageNode[] = latest.messageNodes.filter(
    (node: MessageNode): boolean => node.messages.some(isLocalProactiveResult));
  if (projected.length === 0) return target;
  const existing: Set<string> = new Set<string>(target.messageNodes.map((node: MessageNode): string => node.id));
  const missing: MessageNode[] = projected.filter((node: MessageNode): boolean => !existing.has(node.id));
  return missing.length === 0 ? target : patchConversation(target, {
    messageNodes: target.messageNodes.concat(missing),
  });
};
