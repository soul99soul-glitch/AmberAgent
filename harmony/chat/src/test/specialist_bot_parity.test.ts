import test from 'node:test';
import assert from 'node:assert/strict';

import {
  SpecialistBotStore,
  buildAgentSoulPrompt,
  defaultAgentSoulState,
  BotCollaborationCoordinator,
  PerTargetBotMessageDispatcher,
  extractRelayHopFromMessages,
  BOT_CREATE_TOOL_NAME,
  BOT_LIST_TOOL_NAME,
  BOT_SEND_MESSAGE_TOOL_NAME,
  BOT_RELAY_HOP_METADATA_KEY,
  MAX_BOT_RELAY_HOPS,
  REACT_TO_MESSAGE_TOOL_NAME,
  createMessageReactionTool,
  applyLocalAgentReactionToConversation,
  preserveExistingReactionsOnConversation,
  groupMessageReactions,
  isResidentTool,
  filterToolProfile,
  scopedSubAgentTools,
  toolInvocationPolicy,
  normalizeCloudDialogueEvent,
  extractCloudDialogueCard,
  formatRecentConversationContext,
  resolveCronRoutingTarget,
  isSilentProactiveReply,
  projectLocalProactiveResultToConversation,
  AgentCronManager,
  AgentCronTools,
  AgentTaskStore,
  makeConversation,
  makeUIMessage,
  makeUserMessage,
  toMessageNode,
  updateCurrentMessages,
  withInterjectionMetadata,
  makeAgentTool,
  makeInputSchemaObj,
} from '../main/ets/index.ts';
import type {
  AgentCronPersistencePort,
  AgentCronSchedulerPort,
  AgentTaskFilePort,
  BotRelayCompletion,
  Conversation,
  JsonObject,
  SpecialistBot,
  SpecialistBotPersistencePort,
  UIMessage,
  UIMessagePart,
} from '../main/ets/index.ts';

const parseToolPayload = (parts: UIMessagePart[]): JsonObject => {
  assert.equal(parts.length > 0, true);
  assert.equal(parts[0].type, 'text');
  return JSON.parse((parts[0] as { type: 'text'; text: string }).text) as JsonObject;
};

// ===== 1. SpecialistBotStore =====

test('SpecialistBotStore preserves the backing file on a failed read and retries hydration', async () => {
  let raw: string | null = null;
  let failRead = false;
  const persistence: SpecialistBotPersistencePort = {
    read: async () => {
      if (failRead) throw new Error('read failed');
      return raw;
    },
    writeAtomic: async value => { raw = value; },
  };
  const seed = await new SpecialistBotStore({ persistence }).create({ name: 'Existing', instructions: 'Keep me' });
  const saved = raw;
  const store = new SpecialistBotStore({ persistence });
  failRead = true;
  await assert.rejects(store.create({ name: 'New', instructions: 'New' }), /read failed/);
  assert.equal(raw, saved);
  failRead = false;
  raw = '{"bots":';
  await assert.rejects(store.create({ name: 'New', instructions: 'New' }), /保留原文件/);
  assert.equal(raw, '{"bots":');
  raw = saved;
  await store.ensureLoaded();
  assert.equal(store.findById(seed.id)?.name, 'Existing');
});

test('SpecialistBotStore does not mark a hidden conversation read after hydration', async () => {
  let raw: string | null = null;
  const persistence: SpecialistBotPersistencePort = {
    read: async () => raw,
    writeAtomic: async value => { raw = value; },
  };
  const first = new SpecialistBotStore({ persistence });
  const bot = await first.create({ name: 'Bot', instructions: 'Role' });
  await first.recordIncomingReply({ conversationId: bot.conversationId, preview: 'Unread' });
  const reopened = new SpecialistBotStore({ persistence });
  const pending = reopened.setActiveViewedConversation(bot.conversationId);
  reopened.clearActiveViewedConversation(bot.conversationId);
  await pending;
  assert.equal(reopened.activeViewedConversationId(), null);
  assert.equal(reopened.findById(bot.id)?.unreadCount, 1);
});

test('SpecialistBotStore: atomic write before state mutation, validation, unread & out-of-order protection', async () => {
  let persistedRaw: string | null = null;
  let failNextWrite: boolean = false;
  let now: number = 1000;
  let seq: number = 0;

  const persistence: SpecialistBotPersistencePort = {
    read: async (): Promise<string | null> => persistedRaw,
    writeAtomic: async (raw: string): Promise<void> => {
      if (failNextWrite) {
        failNextWrite = false;
        throw new Error('disk full');
      }
      persistedRaw = raw;
    },
  };

  const store = new SpecialistBotStore({
    persistence,
    clock: (): number => now,
    idGenerator: (): string => `id-${++seq}`,
  });

  // Reserved name & blank validation
  await assert.rejects(() => store.create({ name: 'main', instructions: 'x' }), /保留名称/);
  await assert.rejects(() => store.create({ name: '主对话', instructions: 'x' }), /保留名称/);
  await assert.rejects(() => store.create({ name: '助手', instructions: '   ' }), /职责说明不能为空/);

  // Atomic write failure does not mutate in-memory state
  failNextWrite = true;
  await assert.rejects(() => store.create({ name: '薅羊毛助手', instructions: '帮你找优惠' }), /disk full/);
  assert.equal(store.list().length, 0);

  // Successful create & reload from disk
  const bot: SpecialistBot = await store.create({
    name: '薅羊毛助手',
    instructions: '只看实用性价比',
    avatarEmoji: '🐑',
    tagline: '比价避坑',
  });
  assert.equal(bot.name, '薅羊毛助手');
  assert.equal(bot.avatarEmoji, '🐑');
  assert.equal(store.list().length, 1);

  // Case-insensitive duplicate rejected
  await assert.rejects(() => store.create({ name: '薅羊毛助手', instructions: 'dup' }), /已存在同名/);

  // Unread increment when not viewed + idempotent per messageId
  now = 2000;
  const r1 = await store.recordIncomingReply({
    conversationId: bot.conversationId,
    preview: '最新优惠 50 元',
    timestampMs: 2000,
    messageId: 'm-1',
  });
  assert.equal(r1?.unreadCount, 1);
  assert.equal(r1?.lastMessagePreview, '最新优惠 50 元');
  assert.equal(store.hasUnreadExcluding('main-conv'), true);
  assert.equal(store.hasUnreadExcluding(bot.conversationId), false);

  // Duplicate messageId does not double-count
  const rDup = await store.recordIncomingReply({
    conversationId: bot.conversationId,
    preview: '重复投递',
    timestampMs: 2500,
    messageId: 'm-1',
  });
  assert.equal(rDup?.unreadCount, 1);
  assert.equal(rDup?.lastMessagePreview, '最新优惠 50 元');

  // Out-of-order older timestamp does not overwrite newer preview
  const rOld = await store.recordIncomingReply({
    conversationId: bot.conversationId,
    preview: '旧消息不该覆盖',
    timestampMs: 1500,
    messageId: 'm-old',
  });
  assert.equal(rOld?.unreadCount, 2);
  assert.equal(rOld?.lastMessagePreview, '最新优惠 50 元');
  assert.equal(rOld?.lastMessageAtMs, 2000);

  // Viewing conversation marks read and suppresses unread for incoming replies
  await store.setActiveViewedConversation(bot.conversationId);
  assert.equal(store.findById(bot.id)?.unreadCount, 0);
  const rViewed = await store.recordIncomingReply({
    conversationId: bot.conversationId,
    preview: '当前正在看的回复',
    timestampMs: 3000,
    messageId: 'm-2',
  });
  assert.equal(rViewed?.unreadCount, 0);
  assert.equal(rViewed?.lastMessagePreview, '当前正在看的回复');

  // Reloading a new store instance recovers persisted bots cleanly
  const reloaded = new SpecialistBotStore({ persistence });
  const loadedBots = await reloaded.ensureLoaded();
  assert.equal(loadedBots.length, 1);
  assert.equal(loadedBots[0].name, '薅羊毛助手');

  // Deleting active bot clears activeViewedConversationId
  const deleted = await store.delete(bot.id);
  assert.equal(deleted?.id, bot.id);
  assert.equal(store.activeViewedConversationId(), null);
  assert.equal(store.list().length, 0);
});

// ===== 2. Persona isolation =====

test('buildAgentSoulPrompt isolates main persona in Specialist Bot session while keeping agents_md', () => {
  const mainPersona = {
    ...defaultAgentSoulState(),
    displayName: '赵匡胤',
    userAddressing: '爱卿',
    soulMarkdown: '朕乃大宋太祖',
    isDefault: false,
  };
  const bot: SpecialistBot = {
    id: 'bot-1',
    name: '管钱助手',
    avatarEmoji: '💰',
    tagline: '理性记账',
    instructions: '用客观冷静的口吻分析收支预算。',
    conversationId: 'conv-bot-1',
    createdAtMs: 1,
    updatedAtMs: 1,
    unreadCount: 0,
    lastMessagePreview: '',
    lastMessageAtMs: 0,
  };

  const mainPrompt: string = buildAgentSoulPrompt('# agents.md\n诚实执行工具', mainPersona, true, null);
  assert.match(mainPrompt, /<agents_md>/);
  assert.match(mainPrompt, /朕乃大宋太祖/);
  assert.match(mainPrompt, /agent_soul_update/);

  const botPrompt: string = buildAgentSoulPrompt('# agents.md\n诚实执行工具', mainPersona, true, bot);
  assert.match(botPrompt, /<agents_md>/);
  assert.match(botPrompt, /<specialist_bot_instructions>/);
  assert.match(botPrompt, /用客观冷静的口吻分析收支预算/);
  assert.match(botPrompt, /当前对外表达署名：管钱助手/);
  assert.doesNotMatch(botPrompt, /朕乃大宋太祖/);
  assert.doesNotMatch(botPrompt, /<agent_persona>/);
});

// ===== 3. Bot Collaboration Tools (permissions, loop guard, per-target queue & cross-bot concurrency, subagent exclusion) =====

test('BotCollaborationCoordinator enforces main-only create, self-send block, max_hops=2, and relay reply', async () => {
  const store = new SpecialistBotStore();
  const botA = await store.create({ name: '理财助手', instructions: '理财分析', avatarEmoji: '💰' });
  const botB = await store.create({ name: '购物助手', instructions: '比价分析', avatarEmoji: '🛒' });

  const dispatchedLog: Array<{ target: string; text: string; hop: number }> = [];
  const dispatcher = new PerTargetBotMessageDispatcher(
    async (targetConvId: string, content: UIMessagePart[]): Promise<BotRelayCompletion> => {
      const part = content[0] as { type: 'text'; text: string; metadata: JsonObject | null };
      const hop = Number(part.metadata?.[BOT_RELAY_HOP_METADATA_KEY] ?? 0);
      dispatchedLog.push({ target: targetConvId, text: part.text, hop });
      return { replyText: `完成:${targetConvId}:hop${hop}`, assistantMessageId: `reply-${dispatchedLog.length}` };
    },
  );

  const coordinator = new BotCollaborationCoordinator({
    specialistBotStore: store,
    getMainConversationId: (): string => 'main-conv',
    getMainSoulState: () => ({ ...defaultAgentSoulState(), displayName: 'Amber' }),
    dispatcher,
  });

  // Specialist Bot cannot call bot_create
  const botATools = coordinator.createToolsForConversation(botA.conversationId, 0);
  const botACreate = botATools.find((t) => t.name === BOT_CREATE_TOOL_NAME)!;
  const createRejected = parseToolPayload(await botACreate.execute({ name: '下级Bot', instructions: 'nope' }));
  assert.equal(createRejected['ok'], false);
  assert.equal(createRejected['error'], 'main_session_only');

  // Main session CAN call bot_create
  const mainTools = coordinator.createToolsForConversation('main-conv', 0);
  const mainCreate = mainTools.find((t) => t.name === BOT_CREATE_TOOL_NAME)!;
  const createOk = parseToolPayload(await mainCreate.execute({
    name: '英语陪练',
    instructions: '每日口语练习',
    avatar_emoji: '📚',
    initial_message: '先准备一份口语计划',
  }));
  assert.equal(createOk['ok'], true);
  assert.equal(createOk['initial_message_dispatched'], true);
  await dispatcher.drainAll();

  // Self-send forbidden
  const botASend = botATools.find((t) => t.name === BOT_SEND_MESSAGE_TOOL_NAME)!;
  const selfRes = parseToolPayload(await botASend.execute({ target: botA.name, message: 'hi self' }));
  assert.equal(selfRes['ok'], false);
  assert.equal(selfRes['error'], 'self_send_forbidden');

  // Cross-bot send with reply_to_sender relays back at hop + 1 (hop=1 -> back hop=2)
  dispatchedLog.length = 0;
  const relayRes = parseToolPayload(await botASend.execute({
    target: botB.name,
    message: '查一下耳机最低价',
    reply_to_sender: true,
  }));
  assert.equal(relayRes['ok'], true);
  assert.equal(relayRes['hop'], 1);
  assert.equal(relayRes['reply_to_sender'], true);
  await dispatcher.drainAll();
  assert.equal(dispatchedLog.length, 2);
  assert.equal(dispatchedLog[0].target, botB.conversationId);
  assert.equal(dispatchedLog[0].hop, 1);
  assert.equal(dispatchedLog[1].target, botA.conversationId);
  assert.equal(dispatchedLog[1].hop, 2);

  // max_hops=2 blocks further forwarding
  const hopMsg = makeUIMessage('user', [{
    type: 'text',
    text: 'from relay',
    metadata: { [BOT_RELAY_HOP_METADATA_KEY]: MAX_BOT_RELAY_HOPS },
  }]);
  assert.equal(extractRelayHopFromMessages([hopMsg]), 2);
  const exhaustedSend = coordinator
    .createToolsForConversation(botA.conversationId, extractRelayHopFromMessages([hopMsg]))
    .find((t) => t.name === BOT_SEND_MESSAGE_TOOL_NAME)!;
  const blocked = parseToolPayload(await exhaustedSend.execute({ target: 'main', message: 'loop?' }));
  assert.equal(blocked['ok'], false);
  assert.equal(blocked['error'], 'max_hops_exceeded');
});

test('PerTargetBotMessageDispatcher serializes same target and runs distinct bots concurrently', async () => {
  const events: string[] = [];
  const gates: Map<string, () => void> = new Map();
  let runSeq: number = 0;

  const dispatcher = new PerTargetBotMessageDispatcher(
    async (target: string): Promise<BotRelayCompletion> => {
      const tag: string = `${target}#${++runSeq}`;
      events.push(`start:${tag}`);
      await new Promise<void>((resolve): void => {
        gates.set(tag, resolve);
      });
      events.push(`end:${tag}`);
      return { replyText: `ok:${tag}`, assistantMessageId: tag };
    },
  );

  const d1 = await dispatcher.dispatchAsync('bot-a', [], async (): Promise<void> => {});
  const d2 = await dispatcher.dispatchAsync('bot-a', [], async (): Promise<void> => {});
  const d3 = await dispatcher.dispatchAsync('bot-b', [], async (): Promise<void> => {});

  assert.equal(d1.status, 'dispatched');
  assert.equal(d2.status, 'queued');
  assert.equal(d3.status, 'dispatched');

  await new Promise((r) => setTimeout(r, 10));
  // bot-a#1 and bot-b#2 both started concurrently; bot-a second message is queued behind bot-a#1
  assert.deepEqual(events, ['start:bot-a#1', 'start:bot-b#2']);

  gates.get('bot-b#2')?.();
  gates.get('bot-a#1')?.();
  await new Promise((r) => setTimeout(r, 15));
  // Now bot-a's second queued message starts
  assert.equal(events.includes('start:bot-a#3'), true);
  gates.get('bot-a#3')?.();
  await dispatcher.drainAll();
  assert.equal(events.indexOf('end:bot-a#1') < events.indexOf('start:bot-a#3'), true);
});

test('Tool catalog, policy, and subagent scope for bot_* and react_to_message', () => {
  const dummyTools = [
    BOT_CREATE_TOOL_NAME,
    BOT_LIST_TOOL_NAME,
    BOT_SEND_MESSAGE_TOOL_NAME,
    REACT_TO_MESSAGE_TOOL_NAME,
    'file_read',
  ].map((name: string) => makeAgentTool({
    name,
    description: name,
    needsApproval: false,
    allowsAutoApproval: true,
    parameters: () => makeInputSchemaObj({}),
    execute: async (): Promise<UIMessagePart[]> => [],
  }));

  for (const name of [BOT_CREATE_TOOL_NAME, BOT_LIST_TOOL_NAME, BOT_SEND_MESSAGE_TOOL_NAME, REACT_TO_MESSAGE_TOOL_NAME]) {
    assert.equal(isResidentTool(name, null), true, `${name} must be resident`);
    const tool = dummyTools.find((t) => t.name === name)!;
    const policy = toolInvocationPolicy(tool, {});
    assert.equal(policy.needsApproval, false, `${name} must be approval-free`);
    assert.equal(policy.autoApprovable, true, `${name} must allow auto approval`);
  }

  const minimal = filterToolProfile(dummyTools, 'minimal').tools.map((t) => t.name);
  assert.equal(minimal.includes(BOT_CREATE_TOOL_NAME), true);
  assert.equal(minimal.includes(BOT_LIST_TOOL_NAME), true);
  assert.equal(minimal.includes(BOT_SEND_MESSAGE_TOOL_NAME), true);
  assert.equal(minimal.includes(REACT_TO_MESSAGE_TOOL_NAME), true);

  // Subagents must NOT receive bot_* or react_to_message
  const subagentScoped = scopedSubAgentTools(dummyTools).map((t) => t.name);
  assert.equal(subagentScoped.includes('file_read'), true);
  assert.equal(subagentScoped.includes(BOT_CREATE_TOOL_NAME), false);
  assert.equal(subagentScoped.includes(BOT_LIST_TOOL_NAME), false);
  assert.equal(subagentScoped.includes(BOT_SEND_MESSAGE_TOOL_NAME), false);
  assert.equal(subagentScoped.includes(REACT_TO_MESSAGE_TOOL_NAME), false);
});

// ===== 4. Local react_to_message + Streaming Preservation + Grouped Pill =====

test('react_to_message targets user messages only, deduplicates same emoji, and survives streaming merge', async () => {
  const userMsg = makeUserMessage('今天顺利拿到 offer 了！');
  const assistantMsg = makeUIMessage('assistant', [{ type: 'text', text: '恭喜你！' }]);
  let conv: Conversation = makeConversation('conv-1', [
    toMessageNode(userMsg),
    toMessageNode(assistantMsg),
  ]);

  const tool = createMessageReactionTool(async (targetId: string | null, emoji: string | null) => {
    const res = applyLocalAgentReactionToConversation(conv, targetId, emoji, 5000);
    if (res.applied && res.changed) conv = res.conversation;
    return {
      applied: res.applied,
      messageId: res.messageId,
      emoji: res.emoji,
      changed: res.changed,
      error: res.error,
    };
  });

  // Unsupported emoji rejected
  const badEmoji = parseToolPayload(await tool.execute({ emoji: '💩' }));
  assert.equal(badEmoji['ok'], false);
  assert.equal(badEmoji['error'], 'unsupported_emoji');

  // Targeting assistant message rejected
  const onAssistant = parseToolPayload(await tool.execute({ emoji: '🎉', message_id: assistantMsg.id }));
  assert.equal(onAssistant['ok'], false);
  assert.equal(onAssistant['error'], 'user_message_only');

  // Omitting message_id targets latest user message
  const first = parseToolPayload(await tool.execute({ emoji: '🎉' }));
  assert.equal(first['ok'], true);
  assert.equal(first['changed'], true);
  assert.equal(first['message_id'], userMsg.id);

  // Same emoji deduplicated (changed=false)
  const dup = parseToolPayload(await tool.execute({ emoji: '🎉' }));
  assert.equal(dup['ok'], true);
  assert.equal(dup['changed'], false);

  // Streaming merge via updateCurrentMessages MUST NOT wipe out reactions
  const staleUserCopy = makeUIMessage('user', userMsg.parts, { id: userMsg.id });
  const streamingAssistant = makeUIMessage('assistant', [{ type: 'text', text: '恭喜你！太棒了！' }], { id: assistantMsg.id });
  const merged = updateCurrentMessages(conv, [staleUserCopy, streamingAssistant]);
  assert.equal(merged.messageNodes[0].messages[0].reactions?.agent?.emoji, '🎉');

  // preserveExistingReactionsOnConversation also keeps reactions on checkpoint save
  const staleConv = makeConversation('conv-1', [toMessageNode(staleUserCopy), toMessageNode(streamingAssistant)]);
  const preserved = preserveExistingReactionsOnConversation(staleConv, conv);
  assert.equal(preserved.messageNodes[0].messages[0].reactions?.agent?.emoji, '🎉');

  // Grouped badge combines identical emoji from user & agent
  const grouped = groupMessageReactions({
    agent: { emoji: '🎉', seq: 1 },
    user: { emoji: '🎉', seq: 1 },
  });
  assert.equal(grouped.length, 1);
  assert.equal(grouped[0].count, 2);
  assert.equal(grouped[0].hasAgent, true);
  assert.equal(grouped[0].hasUser, true);
});

// ===== 5. Cloud proactive createdAtMs =====

test('Cloud proactive event preserves server createdAtMs on normalization and card extraction', () => {
  const serverTs = 1795900000123;
  const ev = normalizeCloudDialogueEvent({
    seq: 42,
    id: 'proactive:sig-1',
    kind: 'proactive_message',
    role: 'assistant',
    text: '早报：你有 2 个会议',
    createdAtMs: serverTs,
    diffPreview: '+ summary',
  });
  assert.equal(ev.createdAtMs, serverTs);

  const card = extractCloudDialogueCard(ev, 'Mac', 'conv-main');
  assert.notEqual(card, null);
  assert.equal(card!.createdAt, serverTs);
});

// ===== 6. Local Cron bidirectional bridge & Specialist Bot binding =====

test('Local cron bridge extracts last 8 turns, handles deleted bot fallback, and projects idempotently', async () => {
  const nodes = [];
  for (let i = 1; i <= 10; i++) {
    nodes.push(toMessageNode(makeUserMessage(`消息 ${i}`)));
  }
  // Ephemeral interjection must be skipped
  nodes.push(toMessageNode(makeUIMessage('assistant', withInterjectionMetadata(
    [{ type: 'text', text: '正在处理中' }],
    'status',
  ))));
  const mainConv = makeConversation('main-conv', nodes);

  const ctx = formatRecentConversationContext(mainConv);
  assert.notEqual(ctx, null);
  assert.doesNotMatch(ctx!, /消息 1\b/);
  assert.doesNotMatch(ctx!, /消息 2\b/);
  assert.match(ctx!, /\[用户\] 消息 3/);
  assert.match(ctx!, /\[用户\] 消息 10/);
  assert.doesNotMatch(ctx!, /正在处理中/);

  // Routing target resolves bound bot or falls back to main when deleted
  const store = new SpecialistBotStore();
  const bot = await store.create({ name: '早报官', instructions: '每天汇总早报' });
  const bound = resolveCronRoutingTarget(bot.id, (id) => store.findById(id), 'main-conv');
  assert.equal(bound?.conversationId, bot.conversationId);
  assert.equal(bound?.fellBackToMain, false);

  await store.delete(bot.id);
  const fallback = resolveCronRoutingTarget(bot.id, (id) => store.findById(id), 'main-conv');
  assert.equal(fallback?.conversationId, 'main-conv');
  assert.equal(fallback?.specialistBot, null);
  assert.equal(fallback?.fellBackToMain, true);

  // Silent sentinels are rejected; non-silent projection is idempotent
  assert.equal(isSilentProactiveReply('NO_REPLY'), true);
  assert.equal(isSilentProactiveReply('HEARTBEAT_OK'), true);
  assert.equal(isSilentProactiveReply('无变化。'), true);
  assert.equal(isSilentProactiveReply('发现价格下降 20%'), false);

  const silentRes = projectLocalProactiveResultToConversation(mainConv, {
    targetConversationId: 'main-conv',
    sourceConversationId: 'cron-conv',
    projectionKey: 'cron:t1:run:1',
    taskTitle: '每日巡检',
    replyText: 'NO_REPLY',
  });
  assert.equal(silentRes.status, 'rejected');

  const inserted = projectLocalProactiveResultToConversation(mainConv, {
    targetConversationId: 'main-conv',
    sourceConversationId: 'cron-conv',
    projectionKey: 'cron:t1:run:1',
    taskTitle: '每日巡检',
    replyText: '今天有 1 项待办到期',
  });
  assert.equal(inserted.status, 'inserted');
  assert.equal(inserted.conversation.messageNodes.length, mainConv.messageNodes.length + 1);

  const duplicate = projectLocalProactiveResultToConversation(inserted.conversation, {
    targetConversationId: 'main-conv',
    sourceConversationId: 'cron-conv',
    projectionKey: 'cron:t1:run:1',
    taskTitle: '每日巡检',
    replyText: '今天有 1 项待办到期',
  });
  assert.equal(duplicate.status, 'already_present');
  assert.equal(duplicate.conversation.messageNodes.length, inserted.conversation.messageNodes.length);
});

test('AgentCronManager & AgentCronTools persist targetBotId and rotate execution conversation on rebind', async () => {
  let stored: string | null = null;
  const persistence: AgentCronPersistencePort = {
    read: async (): Promise<string | null> => stored,
    write: async (raw: string): Promise<void> => { stored = raw; },
  };
  const scheduler: AgentCronSchedulerPort = {
    schedule: (): void => {},
    runNow: (): void => {},
    cancel: (): void => {},
  };
  const memFiles: Map<string, string> = new Map();
  const filePort: AgentTaskFilePort = {
    mkdirs: async (): Promise<void> => {},
    listJsonFileNames: async (): Promise<string[]> => [],
    readText: async (p: string): Promise<string | null> => memFiles.get(p) ?? null,
    writeText: async (p: string, text: string): Promise<void> => { memFiles.set(p, text); },
    delete: async (p: string): Promise<void> => { memFiles.delete(p); },
    exists: async (p: string): Promise<boolean> => memFiles.has(p),
    isPathInside: async (): Promise<boolean> => true,
  };
  const taskStore = new AgentTaskStore('/tmp/tasks', filePort);
  const manager = new AgentCronManager(persistence, scheduler, taskStore);
  const botStore = new SpecialistBotStore();
  const bot = await botStore.create({ name: '早报官', instructions: '汇总早报' });

  const tools = new AgentCronTools(manager, {
    findBotIdByIdOrName: (q: string): string | null => botStore.findByIdOrName(q)?.id ?? null,
  }).getTools();
  const createTool = tools.find((t) => t.name === 'cron_task_create')!;
  const updateTool = tools.find((t) => t.name === 'cron_task_update')!;

  const createdPayload = parseToolPayload(await createTool.execute({
    title: '早报',
    prompt: '总结今天天气和待办',
    cron_expression: '30 8 * * *',
    target_bot: '早报官',
  }));
  const createdTask = createdPayload['task'] as JsonObject;
  assert.equal(createdTask['target_bot_id'], bot.id);
  const firstConvId = String(createdTask['conversation_id']);

  // Rebinding back to main rotates conversation_id and clears target_bot_id
  const updatedPayload = parseToolPayload(await updateTool.execute({
    task_id: String(createdTask['id']),
    target_bot: 'main',
  }));
  const updatedTask = updatedPayload['task'] as JsonObject;
  assert.equal(updatedTask['target_bot_id'], undefined);
  assert.notEqual(String(updatedTask['conversation_id']), firstConvId);
});
