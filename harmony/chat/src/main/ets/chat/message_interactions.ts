// message_interactions.ts — M3 规范锚点引用、双账本反应折叠与离线/切云保护（纯 ArkTS）

import type { Conversation, MessageNode } from './conversation.ts';
import { makeMessageNode, patchConversation } from './conversation.ts';
import type {
  MessageOriginRef, MessageReactionActor, MessageReactionValue,
  MessageReactions, MessageReplyTo, UIMessage,
} from './message.ts';
import { makeUIMessage, toText } from './message.ts';
import type { CloudDialogueReplyRefInput } from './cloud_dialogue_contract.ts';
import { readProactiveSignalId } from './cloud_dialogue_contract.ts';
import { stripAssistantBubbleSplitMarkers } from './assistant_bubble_split.ts';

export const LOCAL_ORIGIN_LEDGER_ID: string = 'local';
export const DEFAULT_CLOUD_ORIGIN_LEDGER_ID: string = 'cloud-main';
export const MAX_REPLY_PREVIEW_GRAPHEMES: number = 80;
export const REACTION_EMOJI_WHITELIST: ReadonlyArray<string> = ['👍', '🫶', '🎉', '❤️'];
export const PROACTIVE_FEEDBACK_EMOJIS: ReadonlyArray<string> = ['👍', '👎'];
export const PROACTIVE_REACTION_WITHDRAW_NOTICE: string = '已撤回表情；如已触发静音或降频，不会自动解除，可在网关设置中调整';

export interface ComposerReplyDraft {
  conversationId: string;
  originLedgerId: string;
  eventId: string;
  role: 'user' | 'assistant';
  preview: string;
  isCloudAnchored: boolean;
  sourceMessageId: string;
}

export interface ReplyDraftValidation {
  ok: boolean;
  reason: string;
  cloudRef?: CloudDialogueReplyRefInput;
}

export interface FoldedReactionSlot {
  emoji: string | null;
  seq: number;
  streamId: string;
  updatedAtMs?: number;
}

export interface FoldedReactionEntry {
  key: string;
  target: MessageOriginRef;
  user?: FoldedReactionSlot;
  agent?: FoldedReactionSlot;
}

export interface FoldReactionResult {
  entries: FoldedReactionEntry[];
  changed: boolean;
  appliedEmoji: string | null;
}

export interface ApplyReactionMessageResult {
  message: UIMessage;
  changed: boolean;
}

export interface ApplyFoldedReactionsConversationResult {
  conversation: Conversation;
  changed: boolean;
  updatedMessageIds: string[];
}

export const canonicalAnchorKey = (ref: MessageOriginRef): string =>
  JSON.stringify([ref.conversationId.trim(), ref.originLedgerId.trim(), ref.eventId.trim()]);

export const sameOriginRef = (
  a: MessageOriginRef | undefined,
  b: MessageOriginRef | undefined,
): boolean => {
  if (a === undefined || b === undefined) return false;
  return a.conversationId.trim() === b.conversationId.trim()
    && a.originLedgerId.trim() === b.originLedgerId.trim()
    && a.eventId.trim() === b.eventId.trim();
};

export const sanitizeReplyPreview = (raw: string): string => {
  const collapsed: string = raw.replace(/[\r\n\t]+/g, ' ').replace(/\s+/g, ' ').trim();
  if (collapsed.length === 0) return '';
  const chars: string[] = Array.from(collapsed);
  if (chars.length <= MAX_REPLY_PREVIEW_GRAPHEMES) return collapsed;
  return `${chars.slice(0, MAX_REPLY_PREVIEW_GRAPHEMES - 1).join('')}…`;
};

export const isAllowedReactionEmoji = (emoji: string, isProactive: boolean = false): boolean => {
  if (REACTION_EMOJI_WHITELIST.indexOf(emoji) >= 0) return true;
  if (isProactive && PROACTIVE_FEEDBACK_EMOJIS.indexOf(emoji) >= 0) return true;
  return false;
};

export const reactionChoicesForMessage = (message: UIMessage): string[] => {
  if (message.role === 'user') {
    const existing: string | undefined = message.reactions?.user?.emoji;
    return existing ? [existing] : [];
  }
  const choices: string[] = REACTION_EMOJI_WHITELIST.slice();
  if (extractProactiveSignalIdFromMessage(message).length > 0 && choices.indexOf('👎') < 0) {
    choices.push('👎');
  }
  return choices;
};

export const extractProactiveSignalIdFromMessage = (message: UIMessage): string => {
  for (const part of message.parts) {
    if (part.type === 'text' && part.metadata !== null) {
      const fromMeta: string = readProactiveSignalId(part.metadata);
      if (fromMeta.length > 0) return fromMeta;
    }
  }
  const refEventId: string = message.originRef?.eventId ?? '';
  if (refEventId.startsWith('proactive:') && refEventId.length > 'proactive:'.length) {
    return refEventId.substring('proactive:'.length);
  }
  return '';
};

export const resolveProactiveFeedbackActionForEmoji = (emoji: string): 'opened' | 'dismiss' | null => {
  if (emoji === '👍') return 'opened';
  if (emoji === '👎') return 'dismiss';
  return null;
};

export const buildComposerReplyDraft = (
  message: UIMessage,
  conversationId: string,
): ComposerReplyDraft | null => {
  if (message.role !== 'user' && message.role !== 'assistant') return null;
  const cleanConv: string = conversationId.trim();
  const rawText: string = message.role === 'assistant'
    ? stripAssistantBubbleSplitMarkers(toText(message))
    : toText(message);
  const preview: string = sanitizeReplyPreview(rawText) || (message.role === 'assistant' ? '助手消息' : '用户消息');
  if (message.originRef !== undefined
    && message.originRef.conversationId.trim().length > 0
    && message.originRef.originLedgerId.trim().length > 0
    && message.originRef.eventId.trim().length > 0) {
    const isCloudAnchored: boolean = message.originRef.originLedgerId.trim() !== LOCAL_ORIGIN_LEDGER_ID;
    return {
      conversationId: message.originRef.conversationId.trim(),
      originLedgerId: message.originRef.originLedgerId.trim(),
      eventId: message.originRef.eventId.trim(),
      role: message.role,
      preview,
      isCloudAnchored,
      sourceMessageId: message.id,
    };
  }
  if (cleanConv.length === 0 || message.id.trim().length === 0) return null;
  return {
    conversationId: cleanConv,
    originLedgerId: LOCAL_ORIGIN_LEDGER_ID,
    eventId: message.id.trim(),
    role: message.role,
    preview,
    isCloudAnchored: false,
    sourceMessageId: message.id,
  };
};

export const validateReplyDraftForExecutionTarget = (
  draft: ComposerReplyDraft | null,
  isCloudMode: boolean,
  replyRefSupported: boolean,
  targetConversationId: string = '',
): ReplyDraftValidation => {
  if (draft === null) {
    return { ok: true, reason: '' };
  }
  if (!isCloudMode) {
    return { ok: true, reason: '' };
  }
  if (!replyRefSupported) {
    return {
      ok: false,
      reason: '当前连接的 Gateway 暂不支持云端引用回复，请先取消引用后再发送。',
    };
  }
  if (!draft.isCloudAnchored || draft.originLedgerId === LOCAL_ORIGIN_LEDGER_ID) {
    return {
      ok: false,
      reason: '被引用的本地离线消息尚未镜像到云端账本，草稿已保留；请先取消引用后再发送到云端。',
    };
  }
  const cleanTargetConv: string = targetConversationId.trim();
  if (cleanTargetConv.length > 0 && draft.conversationId !== cleanTargetConv) {
    return {
      ok: false,
      reason: '不能跨会话引用消息，草稿已保留；请先取消引用后再发送。',
    };
  }
  return {
    ok: true,
    reason: '',
    cloudRef: {
      conversationId: draft.conversationId,
      originLedgerId: draft.originLedgerId,
      eventId: draft.eventId,
    },
  };
};

export const buildLocalReplyToFromDraft = (draft: ComposerReplyDraft): MessageReplyTo => ({
  conversationId: draft.conversationId,
  originLedgerId: draft.originLedgerId,
  eventId: draft.eventId,
  role: draft.role,
  preview: draft.preview,
});

const normalizeReactionSlot = (
  emoji: string | null,
  seq: number,
  streamId: string,
  updatedAtMs?: number,
): FoldedReactionSlot => {
  const slot: FoldedReactionSlot = {
    emoji: emoji !== null && emoji.trim().length > 0 ? emoji.trim() : null,
    seq: Number.isFinite(seq) && seq >= 0 ? Math.floor(seq) : 0,
    streamId: streamId.trim(),
  };
  if (typeof updatedAtMs === 'number' && Number.isFinite(updatedAtMs)) {
    slot.updatedAtMs = Math.floor(updatedAtMs);
  }
  return slot;
};

export const foldReactionEvent = (
  entries: FoldedReactionEntry[],
  target: MessageOriginRef,
  actor: MessageReactionActor,
  emoji: string | null,
  seq: number,
  updatedAtMs?: number,
): FoldReactionResult => {
  const cleanTarget: MessageOriginRef = {
    conversationId: target.conversationId.trim(),
    originLedgerId: target.originLedgerId.trim(),
    eventId: target.eventId.trim(),
  };
  if (cleanTarget.conversationId.length === 0
    || cleanTarget.originLedgerId.length === 0
    || cleanTarget.eventId.length === 0) {
    return { entries, changed: false, appliedEmoji: null };
  }
  const key: string = canonicalAnchorKey(cleanTarget);
  const incoming: FoldedReactionSlot = normalizeReactionSlot(emoji, seq, cleanTarget.originLedgerId, updatedAtMs);
  const idx: number = entries.findIndex((e: FoldedReactionEntry): boolean => e.key === key);
  if (idx < 0) {
    const created: FoldedReactionEntry = { key, target: cleanTarget };
    if (actor === 'user') created.user = incoming;
    else created.agent = incoming;
    const next: FoldedReactionEntry[] = [...entries, created];
    return { entries: next, changed: true, appliedEmoji: incoming.emoji };
  }
  const existing: FoldedReactionEntry = entries[idx];
  const prevSlot: FoldedReactionSlot | undefined = actor === 'user' ? existing.user : existing.agent;
  if (prevSlot !== undefined && prevSlot.streamId === incoming.streamId) {
    if (incoming.seq < prevSlot.seq) {
      return { entries, changed: false, appliedEmoji: prevSlot.emoji };
    }
    if (incoming.seq === prevSlot.seq && prevSlot.emoji === incoming.emoji) {
      return { entries, changed: false, appliedEmoji: prevSlot.emoji };
    }
  }
  const updatedEntry: FoldedReactionEntry = {
    key: existing.key,
    target: existing.target,
    user: actor === 'user' ? incoming : existing.user,
    agent: actor === 'agent' ? incoming : existing.agent,
  };
  const next: FoldedReactionEntry[] = entries.slice();
  next[idx] = updatedEntry;
  return { entries: next, changed: true, appliedEmoji: incoming.emoji };
};

export const projectFoldedReactionsForTarget = (
  entries: FoldedReactionEntry[],
  target: MessageOriginRef | undefined,
): MessageReactions | undefined => {
  if (target === undefined) return undefined;
  const key: string = canonicalAnchorKey(target);
  const found: FoldedReactionEntry | undefined = entries.find((e: FoldedReactionEntry): boolean => e.key === key);
  if (found === undefined) return undefined;
  const out: MessageReactions = {};
  let hasAny: boolean = false;
  if (found.user !== undefined && found.user.emoji !== null && found.user.emoji.length > 0) {
    const val: MessageReactionValue = { emoji: found.user.emoji, seq: found.user.seq };
    if (found.user.updatedAtMs !== undefined) val.updatedAtMs = found.user.updatedAtMs;
    out.user = val;
    hasAny = true;
  }
  if (found.agent !== undefined && found.agent.emoji !== null && found.agent.emoji.length > 0) {
    const val: MessageReactionValue = { emoji: found.agent.emoji, seq: found.agent.seq };
    if (found.agent.updatedAtMs !== undefined) val.updatedAtMs = found.agent.updatedAtMs;
    out.agent = val;
    hasAny = true;
  }
  return hasAny ? out : undefined;
};

export const mergeReactionsWithFolded = (
  existing: MessageReactions | undefined,
  folded: MessageReactions | undefined,
): MessageReactions | undefined => {
  if (folded === undefined) return existing;
  if (existing === undefined) return folded;
  const out: MessageReactions = {};
  const user: MessageReactionValue | undefined = folded.user !== undefined
    ? (existing.user !== undefined && existing.user.seq > folded.user.seq ? existing.user : folded.user)
    : existing.user;
  const agent: MessageReactionValue | undefined = folded.agent !== undefined
    ? (existing.agent !== undefined && existing.agent.seq > folded.agent.seq ? existing.agent : folded.agent)
    : existing.agent;
  if (user !== undefined) out.user = user;
  if (agent !== undefined) out.agent = agent;
  return (out.user !== undefined || out.agent !== undefined) ? out : undefined;
};

export const applyReactionToUIMessage = (
  message: UIMessage,
  actor: MessageReactionActor,
  emoji: string | null,
  seq: number,
  updatedAtMs?: number,
): ApplyReactionMessageResult => {
  const safeSeq: number = Number.isFinite(seq) && seq >= 0 ? Math.floor(seq) : 0;
  const cleanEmoji: string | null = emoji !== null && emoji.trim().length > 0 ? emoji.trim() : null;
  const current: MessageReactions = message.reactions ?? {};
  const prevSlot: MessageReactionValue | undefined = actor === 'user' ? current.user : current.agent;
  if (prevSlot !== undefined && safeSeq < prevSlot.seq) {
    return { message, changed: false };
  }
  if (prevSlot === undefined && cleanEmoji === null) {
    return { message, changed: false };
  }
  if (prevSlot !== undefined && prevSlot.emoji === cleanEmoji && prevSlot.seq === safeSeq) {
    return { message, changed: false };
  }
  const nextReactions: MessageReactions = {};
  if (actor === 'user') {
    if (cleanEmoji !== null) {
      const val: MessageReactionValue = { emoji: cleanEmoji, seq: safeSeq };
      if (typeof updatedAtMs === 'number' && Number.isFinite(updatedAtMs)) val.updatedAtMs = Math.floor(updatedAtMs);
      nextReactions.user = val;
    }
    if (current.agent !== undefined) nextReactions.agent = current.agent;
  } else {
    if (current.user !== undefined) nextReactions.user = current.user;
    if (cleanEmoji !== null) {
      const val: MessageReactionValue = { emoji: cleanEmoji, seq: safeSeq };
      if (typeof updatedAtMs === 'number' && Number.isFinite(updatedAtMs)) val.updatedAtMs = Math.floor(updatedAtMs);
      nextReactions.agent = val;
    }
  }
  const hasAny: boolean = nextReactions.user !== undefined || nextReactions.agent !== undefined;
  const nextMsg: UIMessage = makeUIMessage(message.role, message.parts, {
    id: message.id,
    annotations: message.annotations,
    createdAt: message.createdAt,
    finishedAt: message.finishedAt,
    modelId: message.modelId,
    usage: message.usage,
    translation: message.translation,
    originRef: message.originRef,
    replyTo: message.replyTo,
    reactions: hasAny ? nextReactions : undefined,
  });
  return { message: nextMsg, changed: true };
};

export const applyFoldedReactionsToConversation = (
  conversation: Conversation,
  entries: FoldedReactionEntry[],
): ApplyFoldedReactionsConversationResult => {
  if (entries.length === 0) {
    return { conversation, changed: false, updatedMessageIds: [] };
  }
  const byKey: Map<string, FoldedReactionEntry> = new Map<string, FoldedReactionEntry>();
  for (const entry of entries) byKey.set(entry.key, entry);

  let changed: boolean = false;
  const updatedMessageIds: string[] = [];
  const nextNodes: MessageNode[] = conversation.messageNodes.map((node: MessageNode): MessageNode => {
    let nodeChanged: boolean = false;
    const nextMsgs: UIMessage[] = node.messages.map((msg: UIMessage): UIMessage => {
      if (msg.originRef === undefined) return msg;
      const key: string = canonicalAnchorKey(msg.originRef);
      const entry: FoldedReactionEntry | undefined = byKey.get(key);
      if (entry === undefined) return msg;
      let curMsg: UIMessage = msg;
      let msgChanged: boolean = false;
      if (entry.user !== undefined) {
        const res = applyReactionToUIMessage(curMsg, 'user', entry.user.emoji, entry.user.seq, entry.user.updatedAtMs);
        if (res.changed) {
          curMsg = res.message;
          msgChanged = true;
        }
      }
      if (entry.agent !== undefined) {
        const res = applyReactionToUIMessage(curMsg, 'agent', entry.agent.emoji, entry.agent.seq, entry.agent.updatedAtMs);
        if (res.changed) {
          curMsg = res.message;
          msgChanged = true;
        }
      }
      if (msgChanged) {
        nodeChanged = true;
        changed = true;
        updatedMessageIds.push(curMsg.id);
      }
      return curMsg;
    });
    return nodeChanged ? makeMessageNode(nextMsgs, node.selectIndex, node.id) : node;
  });
  return {
    conversation: changed ? patchConversation(conversation, { messageNodes: nextNodes }) : conversation,
    changed,
    updatedMessageIds,
  };
};

export const markReplyTargetsUnavailableInConversation = (
  conversation: Conversation,
  deletedRef: MessageOriginRef,
): Conversation => {
  let changed: boolean = false;
  const nextNodes: MessageNode[] = conversation.messageNodes.map((node: MessageNode): MessageNode => {
    let nodeChanged: boolean = false;
    const nextMsgs: UIMessage[] = node.messages.map((msg: UIMessage): UIMessage => {
      if (msg.replyTo === undefined) return msg;
      const replyTarget: MessageOriginRef = {
        conversationId: msg.replyTo.conversationId,
        originLedgerId: msg.replyTo.originLedgerId,
        eventId: msg.replyTo.eventId,
      };
      if (!sameOriginRef(replyTarget, deletedRef)) return msg;
      if (msg.replyTo.unavailable === true && msg.replyTo.preview.length === 0) return msg;
      nodeChanged = true;
      changed = true;
      const nextReply: MessageReplyTo = {
        conversationId: msg.replyTo.conversationId,
        originLedgerId: msg.replyTo.originLedgerId,
        eventId: msg.replyTo.eventId,
        role: msg.replyTo.role,
        preview: '',
        unavailable: true,
      };
      return makeUIMessage(msg.role, msg.parts, {
        id: msg.id,
        annotations: msg.annotations,
        createdAt: msg.createdAt,
        finishedAt: msg.finishedAt,
        modelId: msg.modelId,
        usage: msg.usage,
        translation: msg.translation,
        originRef: msg.originRef,
        replyTo: nextReply,
        reactions: msg.reactions,
      });
    });
    return nodeChanged ? makeMessageNode(nextMsgs, node.selectIndex, node.id) : node;
  });
  return changed ? patchConversation(conversation, { messageNodes: nextNodes }) : conversation;
};

export const findLoadedMessageIndexByReplyTo = (
  messages: UIMessage[],
  replyTo: MessageReplyTo,
  conversationId: string,
): number => {
  if (replyTo.unavailable === true) return -1;
  const targetRef: MessageOriginRef = {
    conversationId: replyTo.conversationId,
    originLedgerId: replyTo.originLedgerId,
    eventId: replyTo.eventId,
  };
  for (let i: number = 0; i < messages.length; i++) {
    const msg: UIMessage = messages[i];
    if (msg.originRef !== undefined && sameOriginRef(msg.originRef, targetRef)) {
      return i;
    }
    if (msg.originRef === undefined && replyTo.originLedgerId === LOCAL_ORIGIN_LEDGER_ID &&
      replyTo.conversationId === conversationId && msg.id === replyTo.eventId) {
      return i;
    }
  }
  return -1;
};

export const describeMessageReactionsAccessibility = (
  reactions: MessageReactions | undefined,
  agentDisplayName: string = 'Amber',
): string => {
  if (reactions === undefined) return '';
  const agentName: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';
  const parts: string[] = [];
  if (reactions.agent !== undefined && reactions.agent.emoji.length > 0) {
    parts.push(`${agentName} 对这条消息回应了 ${reactions.agent.emoji}`);
  }
  if (reactions.user !== undefined && reactions.user.emoji.length > 0) {
    parts.push(`你对这条消息回应了 ${reactions.user.emoji}`);
  }
  return parts.join('；');
};

export interface GroupedReactionBadge {
  emoji: string;
  hasUser: boolean;
  hasAgent: boolean;
  count: number;
}

/**
 * 按相同表情归并用户与 Agent 的反应胶囊（对齐 Android groupMessageReactions）。
 */
export const groupMessageReactions = (reactions: MessageReactions | undefined): GroupedReactionBadge[] => {
  if (reactions === undefined) return [];
  const groups: GroupedReactionBadge[] = [];
  const pushActor = (emoji: string | undefined, isUser: boolean): void => {
    const clean: string = typeof emoji === 'string' ? emoji.trim() : '';
    if (clean.length === 0) return;
    const found: GroupedReactionBadge | undefined = groups.find((g: GroupedReactionBadge): boolean => g.emoji === clean);
    if (found !== undefined) {
      if (isUser) found.hasUser = true;
      else found.hasAgent = true;
      found.count = (found.hasUser ? 1 : 0) + (found.hasAgent ? 1 : 0);
    } else {
      groups.push({
        emoji: clean,
        hasUser: isUser,
        hasAgent: !isUser,
        count: 1,
      });
    }
  };
  pushActor(reactions.agent?.emoji, false);
  pushActor(reactions.user?.emoji, true);
  return groups;
};

export interface ApplyLocalAgentReactionOutcome {
  conversation: Conversation;
  applied: boolean;
  messageId: string | null;
  emoji: string | null;
  changed: boolean;
  error?: string;
}

/**
 * 本机 `react_to_message` 工具状态写入：仅允许对用户消息贴表情、同表情去重、白名单校验。
 */
export const applyLocalAgentReactionToConversation = (
  conversation: Conversation,
  targetMessageId: string | null,
  emoji: string | null,
  updatedAtMs: number = Date.now(),
): ApplyLocalAgentReactionOutcome => {
  const normalizedEmoji: string | null = emoji !== null && emoji.trim().length > 0 ? emoji.trim() : null;
  if (normalizedEmoji !== null && REACTION_EMOJI_WHITELIST.indexOf(normalizedEmoji) < 0) {
    return {
      conversation,
      applied: false,
      messageId: null,
      emoji: normalizedEmoji,
      changed: false,
      error: 'unsupported_emoji',
    };
  }
  const normalizedTarget: string | null = targetMessageId !== null && targetMessageId.trim().length > 0
    ? targetMessageId.trim()
    : null;

  let targetNodeIndex: number = -1;
  if (normalizedTarget !== null) {
    for (let i: number = conversation.messageNodes.length - 1; i >= 0; i--) {
      const selected: UIMessage | undefined = conversation.messageNodes[i].messages[conversation.messageNodes[i].selectIndex];
      if (selected === undefined) continue;
      if (selected.id === normalizedTarget || selected.originRef?.eventId === normalizedTarget) {
        targetNodeIndex = i;
        break;
      }
    }
  } else {
    for (let i: number = conversation.messageNodes.length - 1; i >= 0; i--) {
      const selected: UIMessage | undefined = conversation.messageNodes[i].messages[conversation.messageNodes[i].selectIndex];
      if (selected !== undefined && selected.role === 'user') {
        targetNodeIndex = i;
        break;
      }
    }
  }

  if (targetNodeIndex < 0) {
    return {
      conversation,
      applied: false,
      messageId: null,
      emoji: normalizedEmoji,
      changed: false,
      error: 'message_not_found',
    };
  }

  const targetNode: MessageNode = conversation.messageNodes[targetNodeIndex];
  const targetMessage: UIMessage = targetNode.messages[targetNode.selectIndex];
  if (targetMessage.role !== 'user') {
    return {
      conversation,
      applied: false,
      messageId: targetMessage.id,
      emoji: normalizedEmoji,
      changed: false,
      error: 'user_message_only',
    };
  }

  const prevAgentEmoji: string | null = targetMessage.reactions?.agent?.emoji ?? null;
  if (prevAgentEmoji === normalizedEmoji) {
    return {
      conversation,
      applied: true,
      messageId: targetMessage.id,
      emoji: normalizedEmoji,
      changed: false,
    };
  }

  const nextSeq: number = (targetMessage.reactions?.agent?.seq ?? 0) + 1;
  const appliedRes: ApplyReactionMessageResult = applyReactionToUIMessage(
    targetMessage,
    'agent',
    normalizedEmoji,
    nextSeq,
    updatedAtMs,
  );
  if (!appliedRes.changed) {
    return {
      conversation,
      applied: true,
      messageId: targetMessage.id,
      emoji: normalizedEmoji,
      changed: false,
    };
  }

  const nextMsgs: UIMessage[] = targetNode.messages.slice();
  nextMsgs[targetNode.selectIndex] = appliedRes.message;
  const nextNodes: MessageNode[] = conversation.messageNodes.slice();
  nextNodes[targetNodeIndex] = makeMessageNode(nextMsgs, targetNode.selectIndex, targetNode.id);
  return {
    conversation: patchConversation(conversation, { messageNodes: nextNodes }),
    applied: true,
    messageId: targetMessage.id,
    emoji: normalizedEmoji,
    changed: true,
  };
};

/**
 * 合并来自持久化最新快照的 reactions，避免流式 checkpoint/完成落盘覆盖中途贴上的表情。
 */
export const preserveExistingReactionsOnConversation = (
  target: Conversation,
  reference: Conversation | null,
): Conversation => {
  if (reference === null || reference.messageNodes.length === 0) return target;
  // Reaction writes are serialized in the stored conversation. For a message
  // already present there, an absent reaction can be an intentional removal.
  const refById: Map<string, MessageReactions | undefined> = new Map<string, MessageReactions | undefined>();
  for (const node of reference.messageNodes) {
    for (const msg of node.messages) {
      refById.set(msg.id, msg.reactions);
    }
  }
  if (refById.size === 0) return target;

  let changed: boolean = false;
  const nextNodes: MessageNode[] = target.messageNodes.map((node: MessageNode): MessageNode => {
    let nodeChanged: boolean = false;
    const nextMsgs: UIMessage[] = node.messages.map((msg: UIMessage): UIMessage => {
      if (!refById.has(msg.id)) return msg;
      const merged: MessageReactions | undefined = refById.get(msg.id);
      if (merged === msg.reactions) return msg;
      if (msg.reactions !== undefined
        && merged !== undefined
        && msg.reactions.user?.emoji === merged.user?.emoji
        && msg.reactions.user?.seq === merged.user?.seq
        && msg.reactions.user?.updatedAtMs === merged.user?.updatedAtMs
        && msg.reactions.agent?.emoji === merged.agent?.emoji
        && msg.reactions.agent?.seq === merged.agent?.seq
        && msg.reactions.agent?.updatedAtMs === merged.agent?.updatedAtMs) {
        return msg;
      }
      nodeChanged = true;
      changed = true;
      return makeUIMessage(msg.role, msg.parts, {
        id: msg.id,
        annotations: msg.annotations,
        createdAt: msg.createdAt,
        finishedAt: msg.finishedAt,
        modelId: msg.modelId,
        usage: msg.usage,
        translation: msg.translation,
        originRef: msg.originRef,
        replyTo: msg.replyTo,
        reactions: merged,
      });
    });
    return nodeChanged ? makeMessageNode(nextMsgs, node.selectIndex, node.id) : node;
  });
  return changed ? patchConversation(target, { messageNodes: nextNodes }) : target;
};
