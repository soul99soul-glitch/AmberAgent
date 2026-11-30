// message_reaction_tool — 本机常驻免审批 react_to_message 工具（纯 ArkTS）

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessagePart } from './message.ts';
import type { AgentTool } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import { REACTION_EMOJI_WHITELIST } from './message_interactions.ts';

export const REACT_TO_MESSAGE_TOOL_NAME: string = 'react_to_message';

export interface LocalMessageReactionResult {
  applied: boolean;
  messageId: string | null;
  emoji: string | null;
  changed: boolean;
  error?: string;
}

const asObject = (input: JsonValue): JsonObject => {
  if (typeof input !== 'object' || input === null || Array.isArray(input)) return {};
  return input as JsonObject;
};

const readOptString = (obj: JsonObject, primary: string, alias?: string): string | null => {
  const raw: JsonValue | undefined = obj[primary] !== undefined ? obj[primary] : (alias !== undefined ? obj[alias] : undefined);
  if (typeof raw !== 'string') return null;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : null;
};

export const createMessageReactionTool = (
  applyReaction: (targetMessageId: string | null, emoji: string | null) => Promise<LocalMessageReactionResult>,
): AgentTool => makeAgentTool({
  name: REACT_TO_MESSAGE_TOOL_NAME,
  description: 'Attach or remove a compact emoji reaction (tapback / 贴表情 / 给消息点心) on a user message bubble in this conversation. Allowed emojis: 👍, 🫶, 🎉, ❤️. Pass an empty string or omit `emoji` to remove your reaction. Omit `message_id` to react directly to the user\'s latest message. Use sparingly and naturally—only for genuine warmth, praise, celebration, or when the user asks; do not spam reactions on ordinary turns.',
  needsApproval: false,
  allowsAutoApproval: true,
  parameters: () => makeInputSchemaObj({
    emoji: {
      type: 'string',
      description: 'Emoji reaction to set (👍, 🫶, 🎉, ❤️), or empty string to remove your current reaction.',
    },
    message_id: {
      type: 'string',
      description: 'Optional target message ID. Omit to react to the user\'s latest message in this conversation.',
    },
  }),
  execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
    const obj: JsonObject = asObject(input);
    const emoji: string | null = readOptString(obj, 'emoji');
    const targetMessageId: string | null = readOptString(obj, 'message_id', 'messageId');

    if (emoji !== null && REACTION_EMOJI_WHITELIST.indexOf(emoji) < 0) {
      const payload: JsonObject = {
        ok: false,
        error: 'unsupported_emoji',
        emoji,
        allowed_emojis: REACTION_EMOJI_WHITELIST.slice(),
      };
      return [{ type: 'text', text: JSON.stringify(payload), metadata: null }];
    }

    const result: LocalMessageReactionResult = await applyReaction(targetMessageId, emoji);
    const payload: JsonObject = {
      ok: result.applied,
    };
    if (!result.applied) {
      payload['error'] = result.error ?? 'message_not_found';
    } else {
      payload['action'] = result.emoji !== null ? 'set' : 'removed';
      if (result.emoji !== null) payload['emoji'] = result.emoji;
      if (result.messageId !== null) payload['message_id'] = result.messageId;
      payload['changed'] = result.changed;
    }
    return [{ type: 'text', text: JSON.stringify(payload), metadata: null }];
  },
});
