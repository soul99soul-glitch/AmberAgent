import type { Conversation, MessageNode } from '../chat/conversation.ts';
import { makeMessageNode, nodeCurrentMessage, patchConversation } from '../chat/conversation.ts';
import type { UIMessage } from '../chat/message.ts';
import { cloneUIMessageWithParts, toText } from '../chat/message.ts';

export const SEND_TO_CHAT_DESCRIPTION: string = '在语音通话期间，将查到的资料、链接、代码、表格、清单或任何需要用户在屏幕上查看/保存的完整内容真实发送到主对话流中，立即可见。只有收到 visible=true 的成功回执后才告知用户已发到对话里，失败时如实说明，不要口头念出裸网址或 Markdown 符号。';

export const isVoiceChatDelivery = (msg: UIMessage): boolean =>
  msg.role === 'assistant' && msg.parts[0]?.metadata?.['voice_chat_delivery'] === true;

// The tool loop owns its assistant message and may append confirmation to that very message.
// Only remove an exact echo, preserving tool receipts, other media and previous turns.
export const withoutVoiceChatEcho = (msg: UIMessage, deliveries: MessageNode[]): UIMessage | null => {
  if (msg.role !== 'assistant' || deliveries.length === 0) return msg;
  const matches = (text: string): boolean => !!text && deliveries.some(node => {
    const delivery = nodeCurrentMessage(node);
    const delivered = toText(delivery).trim();
    const title = delivery.parts[0]?.metadata?.['voice_chat_title'];
    return delivered === text || (!!title && delivered === `**${title}**\n\n${text}`);
  });
  let start = 0;
  if (!matches(toText(msg).trim())) {
    msg.parts.forEach((part, index) => {
      if (part.type === 'tool' && part.toolName === 'send_to_chat') start = index + 1;
    });
    if (start === 0) return msg;
    const tail = cloneUIMessageWithParts(msg, msg.parts.slice(start));
    if (!matches(toText(tail).trim())) return msg;
  }
  const remaining = msg.parts.filter((part, index) => index < start || part.type !== 'text');
  return remaining.some(part => part.type !== 'reasoning') ? cloneUIMessageWithParts(msg, remaining) : null;
};

export const mergeVoiceChatDeliveries = (
  conversation: Conversation, historyCount: number, deliveries: MessageNode[],
): Conversation => {
  if (deliveries.length === 0) return conversation;
  const nodes = conversation.messageNodes.slice(0, historyCount);
  const tail = conversation.messageNodes.slice(historyCount);
  let inserted = false;
  for (const node of tail) {
    const msg = nodeCurrentMessage(node);
    if (isVoiceChatDelivery(msg) && deliveries.some(d => d.id === node.id)) continue;
    if (!inserted && msg.role === 'assistant') {
      nodes.push(...deliveries);
      inserted = true;
    }
    const clean = withoutVoiceChatEcho(msg, deliveries);
    if (clean === msg) nodes.push(node);
    else if (clean !== null) {
      const messages = node.messages.slice();
      messages[node.selectIndex] = clean;
      nodes.push(makeMessageNode(messages, node.selectIndex, node.id));
    }
  }
  if (!inserted) nodes.push(...deliveries);
  return patchConversation(conversation, { messageNodes: nodes });
};
