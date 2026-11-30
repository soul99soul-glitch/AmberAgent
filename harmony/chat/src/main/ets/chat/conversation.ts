// MessageNode / Conversation — HarmonyOS port of
// core/model/src/main/kotlin/app/amber/core/model/Conversation.kt
//        + ai/ui/Message.kt 的 limitContext/finishReasoning/finishPendingTools
//
// 分支语义(DATA_SCHEMA_MATRIX J02):
//   一个 node 的 messages 数组 = 该位置的全部替代分支(alternatives),
//   selectIndex = 当前选中分支;regenerate 追加不覆盖。
// 持久化注意:isFavorite/newConversation 在 Android 是 @Transient(不落库),此处不建模。

import type { UIMessage, UIMessagePart, UIMessagePartTool, MessageRole } from './message.ts';
import { getTools, isToolExecuted } from './message.ts';
import { newId, nowIso } from './ids.ts';

// Android Assistant.kt:290 固定值
export const DEFAULT_ASSISTANT_ID: string = '0950e2dc-9bd5-4801-afa3-aa887aa36b4e';

// ===== MessageNode =====

export interface MessageNode {
  id: string;
  messages: UIMessage[];
  selectIndex: number;
}

export const makeMessageNode = (messages: UIMessage[], selectIndex: number = 0, id?: string): MessageNode => ({
  id: id ?? newId(),
  messages,
  selectIndex,
});

export const toMessageNode = (msg: UIMessage): MessageNode => makeMessageNode([msg], 0);

// currentMessage(Conversation.kt:146):无效状态抛异常(Android IllegalStateException)
export const nodeCurrentMessage = (node: MessageNode): UIMessage => {
  if (node.messages.length === 0 || node.selectIndex < 0 || node.selectIndex >= node.messages.length) {
    throw new Error(
      `MessageNode has no valid current message: messages.size=${node.messages.length}, selectIndex=${node.selectIndex}`,
    );
  }
  return node.messages[node.selectIndex];
};

// role(Conversation.kt:152):首条消息 role,空节点默认 user
export const nodeRole = (node: MessageNode): MessageRole =>
  node.messages.length > 0 ? node.messages[0].role : 'user';

// ===== Conversation =====

export interface Conversation {
  id: string;
  assistantId: string;
  title: string;
  messageNodes: MessageNode[];
  chatSuggestions: string[];
  isPinned: boolean;
  autoApproveToolCalls: boolean;
  createAt: string;
  updateAt: string;
}

export const makeConversation = (
  id: string,
  messageNodes: MessageNode[] = [],
  opts: Partial<Omit<Conversation, 'id' | 'messageNodes'>> = {},
): Conversation => ({
  id,
  assistantId: opts.assistantId ?? DEFAULT_ASSISTANT_ID,
  title: opts.title ?? '',
  messageNodes,
  chatSuggestions: opts.chatSuggestions ?? [],
  isPinned: opts.isPinned ?? false,
  autoApproveToolCalls: opts.autoApproveToolCalls ?? false,
  createAt: opts.createAt ?? nowIso(),
  updateAt: opts.updateAt ?? nowIso(),
});

// patchConversation:不可变更新(语义 = Kotlin data class copy)
// 鸿蒙增补工具:ArkTS entry(.ets)禁用接口对象展开(arkts-no-spread),
// 与 patchAssistant(D-027)同一系统性修法
export const patchConversation = (
  base: Conversation, patch: Partial<Omit<Conversation, 'id'>>,
): Conversation => ({
  ...base,
  ...patch,
});

// currentMessages(Conversation.kt:43):每个 node 取 selectIndex 处消息
export const currentMessages = (conv: Conversation): UIMessage[] =>
  conv.messageNodes.map((n: MessageNode): UIMessage => n.messages[n.selectIndex]);

export const getMessageNodeByMessageId = (conv: Conversation, messageId: string): MessageNode | null =>
  conv.messageNodes.find((n: MessageNode): boolean =>
    n.messages.some((m: UIMessage): boolean => m.id === messageId)) ?? null;

// updateCurrentMessages(Conversation.kt:55):
//   两阶段节点对齐，避免草稿撤回导致下标前移时跨角色/跨消息误分叉（< 2/2 >）：
//   1. 先按稳定 message.id 认领已有节点（哪怕下标前移也复用原节点）；
//   2. 对全新 message.id，仅当原同下标节点未被认领且角色相同时追加为变体，
//      否则创建干净单版本节点，并按 messages.length 截断尾部不再存在的残留节点；
//   3. 全部节点与顺序均无变化时保持引用短路返回 conv。
export const updateCurrentMessages = (conv: Conversation, messages: UIMessage[]): Conversation => {
  const existingNodes: MessageNode[] = conv.messageNodes;
  const nodeIndexByMessageId: Map<string, number> = new Map<string, number>();
  for (let nodeIdx: number = 0; nodeIdx < existingNodes.length; nodeIdx++) {
    const node: MessageNode = existingNodes[nodeIdx];
    for (const m of node.messages) {
      if (!nodeIndexByMessageId.has(m.id)) {
        nodeIndexByMessageId.set(m.id, nodeIdx);
      }
    }
  }

  const claimedOldIndices: Set<number> = new Set<number>();
  const matchedOldIndex: number[] = new Array<number>(messages.length).fill(-1);
  for (let i: number = 0; i < messages.length; i++) {
    const found: number | undefined = nodeIndexByMessageId.get(messages[i].id);
    if (found !== undefined && !claimedOldIndices.has(found)) {
      claimedOldIndices.add(found);
      matchedOldIndex[i] = found;
    }
  }

  const newNodes: MessageNode[] = [];
  let anyNodeChanged: boolean = messages.length !== existingNodes.length;

  for (let i: number = 0; i < messages.length; i++) {
    const message: UIMessage = messages[i];
    const matchedIdx: number = matchedOldIndex[i];

    if (matchedIdx >= 0) {
      const existingNode: MessageNode = existingNodes[matchedIdx];
      const existingMsgIdx: number = existingNode.messages.findIndex((m: UIMessage): boolean => m.id === message.id);
      const existingMsg: UIMessage | undefined = existingMsgIdx >= 0 ? existingNode.messages[existingMsgIdx] : undefined;
      const mergedMessage: UIMessage = existingMsg !== undefined
        && existingMsg.reactions !== undefined
        && message.reactions === undefined
        ? { ...message, reactions: existingMsg.reactions }
        : message;
      if (existingMsgIdx >= 0
        && existingMsg === mergedMessage
        && existingNode.selectIndex === existingMsgIdx) {
        newNodes.push(existingNode);
        if (matchedIdx !== i) anyNodeChanged = true;
      } else {
        const updatedMessages: UIMessage[] = [...existingNode.messages];
        let nextSelectIndex: number = existingNode.selectIndex;
        if (existingMsgIdx >= 0) {
          updatedMessages[existingMsgIdx] = mergedMessage;
          nextSelectIndex = existingMsgIdx;
        } else {
          updatedMessages.push(mergedMessage);
          nextSelectIndex = updatedMessages.length - 1;
        }
        newNodes.push({ ...existingNode, messages: updatedMessages, selectIndex: nextSelectIndex });
        anyNodeChanged = true;
      }
      continue;
    }

    const samePosNode: MessageNode | undefined = i < existingNodes.length ? existingNodes[i] : undefined;
    if (samePosNode !== undefined
      && !claimedOldIndices.has(i)
      && nodeRole(samePosNode) === message.role) {
      claimedOldIndices.add(i);
      const updatedMessages: UIMessage[] = [...samePosNode.messages, message];
      newNodes.push({ ...samePosNode, messages: updatedMessages, selectIndex: updatedMessages.length - 1 });
      anyNodeChanged = true;
      continue;
    }

    newNodes.push(toMessageNode(message));
    anyNodeChanged = true;
  }

  if (!anyNodeChanged) {
    return conv;
  }
  return { ...conv, messageNodes: newNodes };
};

// ===== limitContext(ai/ui/Message.kt:287) =====
// 截断到尾部 size 条,但起点不能孤儿化 tool 依赖:
//   - 起点含已执行 tool(有 output)→ 前扩到对应未执行 tool call 所在消息
//   - 起点含未执行 tool call → 前扩到最近 user 消息
export const limitContext = (messages: UIMessage[], size: number): UIMessage[] => {
  if (size <= 0 || messages.length <= size) return messages;

  const startIndex: number = messages.length - size;
  let adjustedStartIndex: number = startIndex;
  let needsAdjustment = true;
  const visitedIndices = new Set<number>();

  while (needsAdjustment && adjustedStartIndex > 0) {
    needsAdjustment = false;
    if (visitedIndices.has(adjustedStartIndex)) break;
    visitedIndices.add(adjustedStartIndex);

    const currentMessage: UIMessage = messages[adjustedStartIndex];
    const tools: UIMessagePartTool[] = getTools(currentMessage);

    if (tools.some((t: UIMessagePartTool): boolean => isToolExecuted(t))) {
      for (let i = adjustedStartIndex - 1; i >= 0; i--) {
        if (getTools(messages[i]).some((t: UIMessagePartTool): boolean => !isToolExecuted(t))) {
          adjustedStartIndex = i;
          needsAdjustment = true;
          break;
        }
      }
    }

    if (tools.some((t: UIMessagePartTool): boolean => !isToolExecuted(t))) {
      for (let i = adjustedStartIndex - 1; i >= 0; i--) {
        if (messages[i].role === 'user') {
          adjustedStartIndex = i;
          needsAdjustment = true;
          break;
        }
      }
    }
  }

  return messages.slice(adjustedStartIndex);
};

// ===== finishReasoning / finishPendingTools(Message.kt:551-590) =====

export const finishReasoning = (msg: UIMessage): UIMessage => ({
  ...msg,
  parts: msg.parts.map((p: UIMessagePart): UIMessagePart =>
    p.type === 'reasoning' && p.finishedAt === null
      ? { ...p, finishedAt: nowIso() }
      : p),
});

// 对所有未执行 tool 应用 transform;有变化时同时设置 finishedAt 并关闭 reasoning
export const finishPendingTools = (
  msg: UIMessage,
  transform: (t: UIMessagePartTool) => UIMessagePartTool,
): UIMessage => {
  let changed = false;
  const updatedParts: UIMessagePart[] = msg.parts.map((p: UIMessagePart): UIMessagePart => {
    if (p.type === 'tool' && !isToolExecuted(p)) {
      changed = true;
      return transform(p);
    }
    return p;
  });
  if (!changed) return msg;
  return finishReasoning({ ...msg, parts: updatedParts, finishedAt: nowIso() });
};

// ===== 文件引用收集(Conversation.kt:172-184) =====
// 递归展开所有 parts(含 tool output 嵌套),收集 file:// 前缀的 url

const collectAllParts = (parts: UIMessagePart[]): UIMessagePart[] => {
  const nested: UIMessagePart[] = parts
    .filter((p: UIMessagePart): p is UIMessagePartTool => p.type === 'tool')
    .flatMap((t: UIMessagePartTool): UIMessagePart[] => collectAllParts(t.output));
  return [...parts, ...nested];
};

const partFileUrl = (p: UIMessagePart): string | null => {
  switch (p.type) {
    case 'image':
    case 'document':
    case 'video':
    case 'audio':
      return p.url.startsWith('file://') ? p.url : null;
    default:
      return null;
  }
};

export const collectFileUrls = (conv: Conversation): string[] => {
  const allParts: UIMessagePart[] = collectAllParts(
    conv.messageNodes.flatMap((n: MessageNode): UIMessagePart[] =>
      n.messages.flatMap((m: UIMessage): UIMessagePart[] => m.parts)),
  );
  const urls: string[] = [];
  for (const p of allParts) {
    const u = partFileUrl(p);
    if (u !== null) urls.push(u);
  }
  return urls;
};
