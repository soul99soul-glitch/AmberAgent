// bot_collaboration_tools — 3 把常驻免审批 Bot 协作工具（bot_create / bot_list / bot_send_message）
// 规则：仅主会话可 bot_create；禁止自发自收；max_hops=2 跨轮防环；同目标排队与跨 Bot 并发；子代理排除。

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartText } from './message.ts';
import type { AgentTool } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import type { AgentSoulState } from './agent_soul.ts';
import { DEFAULT_AGENT_SOUL_NAME } from './agent_soul.ts';
import type { SpecialistBot, SpecialistBotStore } from './specialist_bot.ts';
import {
  DEFAULT_SPECIALIST_BOT_EMOJI,
  isReservedMainBotName,
} from './specialist_bot.ts';

export const BOT_CREATE_TOOL_NAME: string = 'bot_create';
export const BOT_LIST_TOOL_NAME: string = 'bot_list';
export const BOT_SEND_MESSAGE_TOOL_NAME: string = 'bot_send_message';

export const BOT_COLLABORATION_TOOL_NAMES: ReadonlyArray<string> = [
  BOT_CREATE_TOOL_NAME,
  BOT_LIST_TOOL_NAME,
  BOT_SEND_MESSAGE_TOOL_NAME,
];

export const CRON_SPECIALIST_BOT_ID_METADATA_KEY: string = 'cron_specialist_bot_id';

export const MAX_BOT_RELAY_HOPS: number = 2;
export const BOT_RELAY_HOP_METADATA_KEY: string = 'bot_relay_hop';
export const BOT_RELAY_FROM_ID_METADATA_KEY: string = 'bot_relay_from_id';
export const BOT_RELAY_FROM_NAME_METADATA_KEY: string = 'bot_relay_from_name';

export interface BotDispatchResult {
  dispatched: boolean;
  status: 'dispatched' | 'queued' | 'error';
  error?: string;
}

export interface BotRelayCompletion {
  replyText: string | null;
  assistantMessageId: string | null;
}

export interface BotMessageDispatcher {
  isRunning(conversationId: string): boolean;
  dispatchAsync(
    targetConversationId: string,
    content: UIMessagePart[],
    onCompleted: (replyText: string | null, assistantMessageId: string | null) => Promise<void>,
  ): Promise<BotDispatchResult>;
}

/**
 * 同目标排队 + 跨 Bot 并发调度器封装。
 * 同一 targetConversationId 的协作投递严格串行排队（后到的返回 queued）；
 * 不同 targetConversationId 之间互不阻塞，并发执行。
 */
export class PerTargetBotMessageDispatcher implements BotMessageDispatcher {
  private readonly targetTails: Map<string, Promise<void>> = new Map();
  private readonly activeCounts: Map<string, number> = new Map();

  constructor(
    private readonly executeTurn: (
      targetConversationId: string,
      content: UIMessagePart[],
    ) => Promise<BotRelayCompletion>,
    private readonly isExternallyBusy: (conversationId: string) => boolean = (): boolean => false,
  ) {}

  isRunning(conversationId: string): boolean {
    const count: number = this.activeCounts.get(conversationId) ?? 0;
    return count > 0 || this.isExternallyBusy(conversationId);
  }

  async dispatchAsync(
    targetConversationId: string,
    content: UIMessagePart[],
    onCompleted: (replyText: string | null, assistantMessageId: string | null) => Promise<void>,
  ): Promise<BotDispatchResult> {
    const cleanTarget: string = targetConversationId.trim();
    if (cleanTarget.length === 0) {
      return { dispatched: false, status: 'error', error: 'invalid_target_conversation' };
    }
    const priorActive: number = this.activeCounts.get(cleanTarget) ?? 0;
    const queued: boolean = priorActive > 0 || this.isExternallyBusy(cleanTarget);
    this.activeCounts.set(cleanTarget, priorActive + 1);

    const prevTail: Promise<void> = this.targetTails.get(cleanTarget) ?? Promise.resolve();
    const taskRun: Promise<void> = prevTail
      .catch((): void => undefined)
      .then(async (): Promise<void> => {
        try {
          const outcome: BotRelayCompletion = await this.executeTurn(cleanTarget, content);
          await onCompleted(outcome.replyText, outcome.assistantMessageId);
        } catch {
          // 异步派发隔离异常，不拖垮队列后续条目
        }
      })
      .finally((): void => {
        const remaining: number = (this.activeCounts.get(cleanTarget) ?? 1) - 1;
        if (remaining <= 0) {
          this.activeCounts.delete(cleanTarget);
        } else {
          this.activeCounts.set(cleanTarget, remaining);
        }
        if (this.targetTails.get(cleanTarget) === taskRun) {
          this.targetTails.delete(cleanTarget);
        }
      });

    this.targetTails.set(cleanTarget, taskRun);
    return { dispatched: true, status: queued ? 'queued' : 'dispatched' };
  }

  /** 测试用：等待全部已投递的异步任务排空。 */
  async drainAll(): Promise<void> {
    while (this.targetTails.size > 0) {
      const pending: Promise<void>[] = Array.from(this.targetTails.values());
      await Promise.all(pending);
    }
  }
}

/**
 * 从最新一条用户消息的文本 part metadata 中提取当前轮次的协作传递跳数。
 * 人类直接发送的普通消息 hop = 0。
 */
export const extractRelayHopFromMessages = (messages: UIMessage[]): number => {
  for (let i: number = messages.length - 1; i >= 0; i--) {
    const msg: UIMessage = messages[i];
    if (msg.role !== 'user') continue;
    return extractRelayHopFromParts(msg.parts);
  }
  return 0;
};

export const extractRelayHopFromParts = (parts: UIMessagePart[]): number => {
  let maxHop: number = 0;
  for (const part of parts) {
    if (part.type !== 'text' || part.metadata === null) continue;
    const raw: JsonValue | undefined = part.metadata[BOT_RELAY_HOP_METADATA_KEY];
    const hop: number = typeof raw === 'number' || typeof raw === 'string' ? Number(raw) : 0;
    if (Number.isFinite(hop) && hop > maxHop) maxHop = Math.floor(hop);
  }
  return maxHop;
};

export interface BotCollaborationCoordinatorDeps {
  specialistBotStore: SpecialistBotStore;
  getMainConversationId: () => string;
  getMainSoulState: () => AgentSoulState;
  dispatcher: BotMessageDispatcher;
  clock?: () => number;
}

interface SenderDescriptor {
  id: string;
  name: string;
}

const asObject = (input: JsonValue): JsonObject => {
  if (typeof input !== 'object' || input === null || Array.isArray(input)) return {};
  return input as JsonObject;
};

const readStrField = (obj: JsonObject, primary: string, alias?: string): string => {
  const raw: JsonValue | undefined = obj[primary] !== undefined ? obj[primary] : (alias !== undefined ? obj[alias] : undefined);
  return typeof raw === 'string' ? raw.trim() : '';
};

const readBoolField = (obj: JsonObject, primary: string, alias?: string): boolean => {
  const raw: JsonValue | undefined = obj[primary] !== undefined ? obj[primary] : (alias !== undefined ? obj[alias] : undefined);
  if (typeof raw === 'boolean') return raw;
  if (typeof raw === 'string') return raw.trim().toLowerCase() === 'true';
  return false;
};

const textJsonResult = (payload: JsonObject): UIMessagePart[] => [
  { type: 'text', text: JSON.stringify(payload), metadata: null },
];

export class BotCollaborationCoordinator {
  private readonly clock: () => number;

  constructor(private readonly deps: BotCollaborationCoordinatorDeps) {
    this.clock = deps.clock ?? ((): number => Date.now());
  }

  createToolsForConversation(conversationId: string, currentHop: number = 0): AgentTool[] {
    return [
      this.createBotCreateTool(conversationId, currentHop),
      this.createBotListTool(),
      this.createBotSendMessageTool(conversationId, currentHop),
    ];
  }

  private mainPersonaDisplayName(): string {
    const name: string = this.deps.getMainSoulState().displayName.trim();
    return name.length > 0 ? name : DEFAULT_AGENT_SOUL_NAME;
  }

  private senderDescriptor(conversationId: string): SenderDescriptor {
    const specialist: SpecialistBot | null = this.deps.specialistBotStore.findByConversationId(conversationId);
    if (specialist !== null) {
      return { id: specialist.id, name: specialist.name };
    }
    return { id: 'main', name: this.mainPersonaDisplayName() };
  }

  private buildRelayParts(
    senderId: string,
    senderName: string,
    message: string,
    hop: number,
    replyToSender: boolean,
  ): UIMessagePart[] {
    let body: string = `来自「${senderName}」的协作消息：\n${message.trim()}`;
    if (replyToSender) {
      body += `\n\n（完成后请直接给出清晰简洁的结论，系统会自动转告「${senderName}」。）`;
    }
    const metadata: JsonObject = {};
    metadata[BOT_RELAY_HOP_METADATA_KEY] = hop;
    metadata[BOT_RELAY_FROM_ID_METADATA_KEY] = senderId;
    metadata[BOT_RELAY_FROM_NAME_METADATA_KEY] = senderName;
    const textPart: UIMessagePartText = { type: 'text', text: body, metadata };
    return [textPart];
  }

  private async dispatchBetweenBots(
    senderConversationId: string,
    targetConversationId: string,
    targetBot: SpecialistBot | null,
    message: string,
    hop: number,
    replyToSender: boolean,
  ): Promise<BotDispatchResult> {
    const sender: SenderDescriptor = this.senderDescriptor(senderConversationId);
    const senderBot: SpecialistBot | null = this.deps.specialistBotStore.findByConversationId(senderConversationId);
    const parts: UIMessagePart[] = this.buildRelayParts(
      sender.id,
      sender.name,
      message,
      hop,
      replyToSender,
    );
    return this.deps.dispatcher.dispatchAsync(
      targetConversationId,
      parts,
      async (replyText: string | null, assistantMessageId: string | null): Promise<void> => {
        const cleanReply: string = typeof replyText === 'string' ? replyText.trim() : '';
        if (targetBot !== null && cleanReply.length > 0) {
          await this.deps.specialistBotStore.recordIncomingReply({
            conversationId: targetBot.conversationId,
            preview: cleanReply,
            timestampMs: this.clock(),
            messageId: assistantMessageId,
          });
        }
        const senderStillExists: boolean = senderBot === null
          || this.deps.specialistBotStore.findById(senderBot.id) !== null;
        if (replyToSender && cleanReply.length > 0 && hop < MAX_BOT_RELAY_HOPS && senderStillExists) {
          const responderId: string = targetBot !== null ? targetBot.id : 'main';
          const responderName: string = targetBot !== null ? targetBot.name : this.mainPersonaDisplayName();
          const backParts: UIMessagePart[] = this.buildRelayParts(
            responderId,
            responderName,
            cleanReply,
            hop + 1,
            false,
          );
          await this.deps.dispatcher.dispatchAsync(
            senderConversationId,
            backParts,
            async (backReply: string | null, backMsgId: string | null): Promise<void> => {
              const cleanBack: string = typeof backReply === 'string' ? backReply.trim() : '';
              if (senderBot !== null && cleanBack.length > 0) {
                await this.deps.specialistBotStore.recordIncomingReply({
                  conversationId: senderBot.conversationId,
                  preview: cleanBack,
                  timestampMs: this.clock(),
                  messageId: backMsgId,
                });
              }
            },
          );
        }
      },
    );
  }

  private createBotCreateTool(conversationId: string, currentHop: number): AgentTool {
    return makeAgentTool({
      name: BOT_CREATE_TOOL_NAME,
      description: 'Create a new persistent on-device Specialist Bot with its own independent conversation and tailored role instructions (main persona session only). Optionally send an initial_message so the new bot starts working immediately in parallel.',
      needsApproval: false,
      allowsAutoApproval: true,
      parameters: () => makeInputSchemaObj({
        name: {
          type: 'string',
          description: 'Clear short name for the specialist bot (e.g. 管钱助手, 英语陪练, 日程助理).',
        },
        instructions: {
          type: 'string',
          description: 'Complete role instructions / system prompt written specifically for this bot: responsibilities, workflow, boundaries, and speaking tone.',
        },
        avatar_emoji: {
          type: 'string',
          description: 'Optional single emoji avatar for the bot (e.g. 💰, 📅, 📚). Defaults to 🤖.',
        },
        tagline: {
          type: 'string',
          description: 'Optional concise one-line summary of what this bot handles.',
        },
        initial_message: {
          type: 'string',
          description: 'Optional initial task or handoff message sent asynchronously to start the new bot immediately.',
        },
      }, ['name', 'instructions']),
      systemPrompt: (): string => {
        const mainConvId: string = this.deps.getMainConversationId();
        if (conversationId === mainConvId) {
          return 'Specialist Bot collaboration:\n'
            + '- You are the main persona. When the user wants a dedicated specialist bot (e.g. 管钱助手, 日程助手) or wants multiple independent assistants working in parallel, call `bot_create` and write a clear, actionable `instructions` prompt covering its exact duties, boundaries, and tone.\n'
            + `- Use \`bot_list\` to inspect existing specialist bots and their running/unread state, and \`bot_send_message\` to delegate or coordinate asynchronously across bots (max_hops=${MAX_BOT_RELAY_HOPS}).`;
        }
        return '';
      },
      execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
        const mainConvId: string = this.deps.getMainConversationId();
        if (conversationId !== mainConvId) {
          return textJsonResult({
            ok: false,
            error: 'main_session_only',
            message: '只有主化身会话可以创建新的专职 Bot，专职 Bot 无法再创建下级 Bot。',
          });
        }
        const obj: JsonObject = asObject(input);
        const name: string = readStrField(obj, 'name');
        const instructions: string = readStrField(obj, 'instructions');
        const avatarEmoji: string = readStrField(obj, 'avatar_emoji', 'avatarEmoji');
        const tagline: string = readStrField(obj, 'tagline');
        const initialMessage: string = readStrField(obj, 'initial_message', 'initialMessage');
        if (name.length === 0 || instructions.length === 0) {
          return textJsonResult({
            ok: false,
            error: 'invalid_arguments',
            message: '创建专职 Bot 需要提供非空的 name 和 instructions。',
          });
        }
        let created: SpecialistBot;
        try {
          created = await this.deps.specialistBotStore.create({
            name,
            instructions,
            avatarEmoji: avatarEmoji.length > 0 ? avatarEmoji : DEFAULT_SPECIALIST_BOT_EMOJI,
            tagline,
          });
        } catch (err) {
          const msg: string = err instanceof Error ? err.message : String(err);
          return textJsonResult({
            ok: false,
            error: 'create_rejected',
            message: msg.length > 0 ? msg : '无法创建该专职 Bot。',
          });
        }

        let initialDispatch: BotDispatchResult | null = null;
        if (initialMessage.length > 0) {
          const nextHop: number = currentHop + 1;
          if (nextHop <= MAX_BOT_RELAY_HOPS) {
            initialDispatch = await this.dispatchBetweenBots(
              conversationId,
              created.conversationId,
              created,
              initialMessage,
              nextHop,
              false,
            );
          } else {
            initialDispatch = {
              dispatched: false,
              status: 'error',
              error: 'max_hops_exceeded',
            };
          }
        }

        const payload: JsonObject = {
          ok: true,
          status: 'created',
          bot: {
            id: created.id,
            name: created.name,
            avatar_emoji: created.avatarEmoji,
            tagline: created.tagline,
            conversation_id: created.conversationId,
            created_at_ms: created.createdAtMs,
          },
          initial_message_dispatched: initialDispatch !== null && initialDispatch.dispatched,
        };
        if (initialDispatch !== null && initialDispatch.error !== undefined) {
          payload['initial_message_error'] = initialDispatch.error;
        }
        return textJsonResult(payload);
      },
    });
  }

  private createBotListTool(): AgentTool {
    return makeAgentTool({
      name: BOT_LIST_TOOL_NAME,
      description: 'List the main persona and all on-device Specialist Bots, including id, name, tagline, avatar_emoji, is_running, unread_count, and last_preview.',
      needsApproval: false,
      allowsAutoApproval: true,
      parameters: () => makeInputSchemaObj({}),
      execute: async (): Promise<UIMessagePart[]> => {
        await this.deps.specialistBotStore.ensureLoaded();
        const mainConvId: string = this.deps.getMainConversationId();
        const mainSoul: AgentSoulState = this.deps.getMainSoulState();
        const bots: SpecialistBot[] = this.deps.specialistBotStore.list();
        const botEntries: JsonValue[] = bots.map((bot: SpecialistBot): JsonObject => ({
          id: bot.id,
          name: bot.name,
          tagline: bot.tagline,
          avatar_emoji: bot.avatarEmoji,
          is_main: false,
          is_running: this.deps.dispatcher.isRunning(bot.conversationId),
          unread_count: bot.unreadCount,
          last_preview: bot.lastMessagePreview,
          conversation_id: bot.conversationId,
        }));
        return textJsonResult({
          ok: true,
          status: 'ok',
          main: {
            id: 'main',
            name: mainSoul.displayName.trim().length > 0 ? mainSoul.displayName.trim() : DEFAULT_AGENT_SOUL_NAME,
            tagline: mainSoul.tagline,
            avatar_emoji: '✨',
            is_main: true,
            is_running: mainConvId.length > 0 ? this.deps.dispatcher.isRunning(mainConvId) : false,
            unread_count: 0,
            last_preview: '',
            conversation_id: mainConvId,
          },
          specialist_bots: botEntries,
          total_specialist_bots: bots.length,
        });
      },
    });
  }

  private createBotSendMessageTool(conversationId: string, currentHop: number): AgentTool {
    return makeAgentTool({
      name: BOT_SEND_MESSAGE_TOOL_NAME,
      description: 'Send an asynchronous message or task to another Specialist Bot (by bot_id or name) or back to the main persona (target="main"). Runs concurrently on the target\'s own conversation without blocking you. Guarded by max_hops=2 and forbids sending to yourself.',
      needsApproval: false,
      allowsAutoApproval: true,
      parameters: () => makeInputSchemaObj({
        target: {
          type: 'string',
          description: 'Target bot_id, bot name, or "main" to message the main persona.',
        },
        message: {
          type: 'string',
          description: 'Clear message, handoff instruction, or report to send to the target bot.',
        },
        reply_to_sender: {
          type: 'boolean',
          description: 'Optional. If true, automatically relay the target bot\'s reply back to your conversation when done (subject to max_hops=2). Defaults to false.',
        },
      }, ['target', 'message']),
      execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
        await this.deps.specialistBotStore.ensureLoaded();
        const obj: JsonObject = asObject(input);
        const targetRaw: string = readStrField(obj, 'target');
        const message: string = readStrField(obj, 'message');
        const replyToSender: boolean = readBoolField(obj, 'reply_to_sender', 'replyToSender');

        if (targetRaw.length === 0 || message.length === 0) {
          return textJsonResult({
            ok: false,
            error: 'invalid_arguments',
            message: '需要提供非空的 target 和 message。',
          });
        }

        const nextHop: number = currentHop + 1;
        if (nextHop > MAX_BOT_RELAY_HOPS) {
          return textJsonResult({
            ok: false,
            error: 'max_hops_exceeded',
            current_hop: currentHop,
            max_hops: MAX_BOT_RELAY_HOPS,
            message: `已达到 Bot 协作最大传递跳数（${MAX_BOT_RELAY_HOPS} 跳），为防止循环已拒绝本次转发。`,
          });
        }

        const mainConvId: string = this.deps.getMainConversationId();
        if (conversationId !== mainConvId && this.deps.specialistBotStore.findByConversationId(conversationId) === null) {
          return textJsonResult({
            ok: false,
            error: 'sender_not_found',
            message: '只有主对话和当前专职 Bot 可以发送协作消息。',
          });
        }
        const mainName: string = this.mainPersonaDisplayName();
        const targetBot: SpecialistBot | null = this.deps.specialistBotStore.findByIdOrName(targetRaw);
        const targetIsMain: boolean = targetBot === null
          && (isReservedMainBotName(targetRaw) || targetRaw.toLowerCase() === mainName.toLowerCase());

        if (!targetIsMain && targetBot === null) {
          const available: JsonValue[] = ['main'];
          for (const b of this.deps.specialistBotStore.list()) {
            available.push(b.name);
          }
          return textJsonResult({
            ok: false,
            error: 'target_not_found',
            target: targetRaw,
            available_targets: available,
            message: `未找到名为「${targetRaw}」的专职 Bot，请先调用 bot_list 确认目标。`,
          });
        }

        const targetConvId: string = targetBot !== null ? targetBot.conversationId : mainConvId;
        if (targetConvId === conversationId) {
          return textJsonResult({
            ok: false,
            error: 'self_send_forbidden',
            message: '不能向当前自身会话发送协作消息。',
          });
        }

        const canReply: boolean = replyToSender && nextHop < MAX_BOT_RELAY_HOPS;
        const dispatchResult: BotDispatchResult = await this.dispatchBetweenBots(
          conversationId,
          targetConvId,
          targetBot,
          message,
          nextHop,
          canReply,
        );

        const payload: JsonObject = {
          ok: dispatchResult.dispatched,
          status: dispatchResult.status,
          target_id: targetBot !== null ? targetBot.id : 'main',
          target_name: targetBot !== null ? targetBot.name : mainName,
          target_conversation_id: targetConvId,
          hop: nextHop,
          max_hops: MAX_BOT_RELAY_HOPS,
          reply_to_sender: canReply && dispatchResult.dispatched,
        };
        if (dispatchResult.error !== undefined) {
          payload['error'] = dispatchResult.error;
        }
        return textJsonResult(payload);
      },
    });
  }
}
