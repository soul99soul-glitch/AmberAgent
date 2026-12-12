const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('../../../chat/node_modules/typescript');
require('../../../chat/node_modules/tsx/dist/cjs/index.cjs');
const domain = require('../../../chat/src/main/ets/index.ts');

function transpileEts(relPath) {
  const filename = path.resolve(__dirname, relPath);
  const result = ts.transpileModule(fs.readFileSync(filename, 'utf8'), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
    reportDiagnostics: true,
  });
  if (result.diagnostics.length > 0) {
    throw new Error(`Could not transpile ${relPath}: ${result.diagnostics.map((d) => d.messageText).join('; ')}`);
  }
  return result.outputText;
}

function loadMacGatewayModule(rcpFetchImpl, kvStore) {
  const outputText = transpileEts('../main/ets/platform_impl/MacGatewayClient.ets');
  const exports = {};
  const rcpCalls = [];
  const rcpMock = {
    Request: class Request {
      constructor(url, method, headers, body, cookies, transfer, configuration) {
        this.url = url;
        this.method = method;
        this.headers = headers;
        this.body = body;
        this.configuration = configuration;
      }
    },
    createSession() {
      return {
        async fetch(req) {
          rcpCalls.push(req);
          return await rcpFetchImpl(req);
        },
        close() {},
      };
    },
  };
  const utilMock = {
    Base64Helper: class {
      decodeSync(b64) { return new Uint8Array(Buffer.from(b64, 'base64')); }
    },
    TextDecoder: {
      create() {
        return {
          decodeToString(bytes) { return Buffer.from(bytes).toString('utf8'); },
        };
      },
    },
  };
  new Function('exports', 'require', outputText)(exports, (name) => {
    if (name === '@kit.RemoteCommunicationKit') return { rcp: rcpMock };
    if (name === '@kit.ArkTS') return { util: utilMock };
    if (name === '@kit.PushKit') return { pushService: { async getToken() { return 'tok'; } } };
    if (name === '@kit.BasicServicesKit') return { deviceInfo: { marketName: 'HarmonyTest' } };
    if (name === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {}, info() {} } };
    if (name === '@amber/chat-domain') return domain;
    if (name.endsWith('/AppContainer.ets')) return { getChatKvStore: () => kvStore };
    throw new Error(`Unexpected dependency in MacGatewayClient: ${name}`);
  });
  return { mod: exports, rcpCalls };
}

function loadCloudDialogueModule(gatewayMod) {
  const outputText = transpileEts('../main/ets/platform_impl/chat/ChatCloudDialogueSession.ets');
  const exports = {};
  new Function('exports', 'require', 'Observed', 'setInterval', 'clearInterval', outputText)(
    exports,
    (name) => {
      if (name === '@amber/chat-domain') return domain;
      if (name.endsWith('/MacGatewayClient.ets')) return gatewayMod;
      if (name === '../CrossDeviceWave2Runtime.ets') return { loadDialogueResultAttachments: async () => [] };
      if (name === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {}, info() {} } };
      throw new Error(`Unexpected dependency in ChatCloudDialogueSession: ${name}`);
    },
    (ctor) => ctor,
    () => 1,
    () => {},
  );
  return exports;
}

function createMemoryKv(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    map,
    async get(key) { return map.has(key) ? map.get(key) : null; },
    async put(key, value) { map.set(key, String(value)); },
    async delete(key) { map.delete(key); },
  };
}

function createJsonResponse(statusCode, payload, headers = {}) {
  return {
    statusCode,
    headers,
    body: new TextEncoder().encode(typeof payload === 'string' ? payload : JSON.stringify(payload)).buffer,
  };
}

const SAMPLE_CONNECTION = {
  gatewayId: 'gw-m3',
  name: 'Arquiel-Mac',
  addrs: ['127.0.0.1'],
  port: 8741,
  fingerprint: 'sha256-spki-pin-m3',
  deviceId: 'dev-harmony-m3',
  token: 'bearer-secret-m3',
};

test('M3 协议协商：携带 X-Amber-Dialogue-Features，老服务端降级，新服务端支持仅三 ID 引用与 409 反应收敛', async () => {
  const kv = createMemoryKv();
  const responses = [];
  const { mod, rcpCalls } = loadMacGatewayModule(async () => responses.shift() || createJsonResponse(200, {}), kv);
  const client = mod.MacGatewayClient.of(SAMPLE_CONNECTION);

  // 1. 老服务端未回显 X-Amber-Dialogue-Features → 降级关闭
  responses.push(createJsonResponse(200, { items: [], nextCursor: 0 }));
  const legacyPage = await client.events(0, 50, 'conv-1');
  assert.equal(rcpCalls[0].headers['X-Amber-Dialogue-Version'], '1');
  assert.equal(rcpCalls[0].headers['X-Amber-Dialogue-Features'], 'reply-ref-v1,reaction-v1,attachments-v1');
  assert.equal(legacyPage.supportedFeatures.negotiated, false);
  assert.equal(legacyPage.supportedFeatures.replyRef, false);
  assert.equal(legacyPage.supportedFeatures.reaction, false);

  // 2. 新服务端回显支持交集 + POST /v2/dialogue/messages 仅提交三个规范 ID（不带正文 preview）
  responses.push(createJsonResponse(202, {
    eventId: 'evt-u2',
    requestId: 'req-u2',
    conversationId: 'conv-1',
    originLedgerId: 'ledger-cloud',
    workItemIds: ['w-1'],
    state: 'received',
    replayed: false,
  }, { 'x-amber-dialogue-features': 'reply-ref-v1,reaction-v1' }));
  const receipt = await client.messages('req-u2', '收到，按周五排期', 'conv-1', {
    conversationId: 'conv-1',
    originLedgerId: 'ledger-cloud',
    eventId: 'evt-a1',
  });
  assert.equal(receipt.supportedFeatures.replyRef, true);
  assert.equal(receipt.supportedFeatures.reaction, true);
  const sentBody = JSON.parse(rcpCalls[1].body);
  assert.deepEqual(sentBody.replyTo, {
    conversationId: 'conv-1',
    originLedgerId: 'ledger-cloud',
    eventId: 'evt-a1',
  });
  assert.equal(sentBody.replyTo.preview, undefined);

  // 3. PUT /v2/dialogue/messages/{eventId}/reaction 409 返回权威当前状态并收敛
  responses.push(createJsonResponse(409, {
    error: 'reaction_conflict',
    current: {
      eventId: 'evt-a1',
      conversationId: 'conv-1',
      originLedgerId: 'ledger-cloud',
      actor: 'user',
      emoji: null,
      seq: 18,
      updatedAtMs: 1732841111000,
    },
  }, { 'X-Amber-Dialogue-Features': 'reply-ref-v1,reaction-v1' }));
  const conflictRes = await client.putMessageReaction('evt-a1', {
    conversationId: 'conv-1',
    originLedgerId: 'ledger-cloud',
    requestId: 'react-1',
    baseSeq: 12,
    emoji: '❤️',
  });
  assert.equal(rcpCalls[2].method, 'PUT');
  assert.match(rcpCalls[2].url, /\/v2\/dialogue\/messages\/evt-a1\/reaction$/);
  assert.equal(conflictRes.conflict, true);
  assert.equal(conflictRes.emoji, null);
  assert.equal(conflictRes.seq, 18);

  // 4. GET /v2/proactive/summary 与 PATCH /v2/proactive/restraint（仅改动键）
  responses.push(createJsonResponse(200, {
    restraint: {
      quietHoursEnabled: true,
      quietHoursStart: '23:00',
      quietHoursEnd: '08:00',
      zoneId: 'Asia/Shanghai',
      heartbeatIntervalMinutes: 30,
      heartbeatMaxDigsPerDay: 8,
      heartbeatMaxTokensPerDay: 60000,
      heartbeatMaxDeliveriesPerDay: 2,
      heartbeatDigsToday: 2,
      heartbeatTokensUsedToday: 8000,
      heartbeatDeliveriesToday: 1,
    },
    monitors: [],
    webhooks: [],
    wakeups: [],
    recentRuns: [],
  }));
  const summary = await client.getProactiveSummary();
  assert.equal(summary.restraint.heartbeatIntervalMinutes, 30);
  assert.equal(summary.restraint.heartbeatDigsToday, 2);

  responses.push(createJsonResponse(200, {
    restraint: {
      quietHoursEnabled: true,
      quietHoursStart: '23:00',
      quietHoursEnd: '08:00',
      zoneId: 'Asia/Shanghai',
      heartbeatIntervalMinutes: 120,
      heartbeatMaxDigsPerDay: 8,
      heartbeatMaxTokensPerDay: 60000,
      heartbeatMaxDeliveriesPerDay: 2,
    },
  }));
  const updated = await client.patchProactiveRestraint({ heartbeatIntervalMinutes: 120 });
  assert.equal(rcpCalls[4].method, 'PATCH');
  assert.deepEqual(JSON.parse(rcpCalls[4].body), { heartbeatIntervalMinutes: 120 });
  assert.equal(updated.heartbeatIntervalMinutes, 120);
  // ProactiveRoutes ignores unknown fields and returns HTTP 200 with the unchanged restraint.
  responses.push(createJsonResponse(200, { restraint: { heartbeatIntervalMinutes: 120 } }));
  await assert.rejects(client.patchProactiveRestraint({ autoReactionsEnabled: false }), /网关未应用/);
  responses.push(createJsonResponse(200, { restraint: { quietHoursEnabled: true } }));
  assert.equal(await client.getProactiveSummary(), null);
});

test('explicit private card feedback sends the original conversation as a single query parameter', async () => {
  const conversationId = '会话/A&B';
  const { mod, rcpCalls } = loadMacGatewayModule(async req => {
    const url = new URL(req.url);
    return createJsonResponse(url.searchParams.get('conversationId') === conversationId ? 200 : 404, {});
  }, createMemoryKv());
  await mod.MacGatewayClient.of(SAMPLE_CONNECTION).postProactiveSignalFeedback('sig_mail_1', 'opened', conversationId);
  assert.equal(rcpCalls.length, 1);
  assert.equal(rcpCalls[0].method, 'POST');
  assert.equal(new URL(rcpCalls[0].url).pathname, '/v2/proactive/signals/sig_mail_1/feedback');
  assert.deepEqual(JSON.parse(rcpCalls[0].body), { action: 'opened' });
});

test('M3 会话消费：反应先到折叠落盘、双账本同形 ID 隔离、历史回放无动画、主动反馈幂等与切云离线草稿保护', async () => {
  const kv = createMemoryKv({
    mac_gateway_connection_v1: JSON.stringify(SAMPLE_CONNECTION),
    mac_gateway_cloud_dialogue_enabled_v1: 'true',
  });
  let conv = domain.makeConversation('conv-main', [], { assistantId: 'asst-1', title: '主会话' });
  const errors = [];
  const feedbackCalls = [];
  const reactionPutCalls = [];
  const suggestionCalls = [];

  const eventPages = [
    // 第 1 次 poll（历史回放期）：message_reaction 先于目标到达（含双账本同形 ID）
    {
      items: [
        {
          seq: 1,
          id: 'rx-cloud-1',
          kind: 'message_reaction',
          role: 'assistant',
          text: '',
          conversationId: 'conv-main',
          target: { conversationId: 'conv-main', originLedgerId: 'ledger-cloud', eventId: 'evt-same' },
          actor: 'agent',
          emoji: '🫶',
          updatedAtMs: 1000,
        },
        {
          seq: 2,
          id: 'rx-mac-1',
          kind: 'message_reaction',
          role: 'assistant',
          text: '',
          conversationId: 'conv-main',
          target: { conversationId: 'conv-main', originLedgerId: 'ledger-mac', eventId: 'evt-same' },
          actor: 'agent',
          emoji: '🎉',
          updatedAtMs: 1001,
        },
      ],
      nextCursor: 2,
      supportedFeatures: { negotiated: true, replyRef: true, reaction: true, raw: ['reply-ref-v1', 'reaction-v1'] },
    },
    // 第 2 次 poll（实时到达期）：两个不同账本的同形 eventId 气泡到达 + 一条主动消息 + 实时用户反应
    {
      items: [
        {
          seq: 3,
          id: 'evt-same',
          kind: 'assistant_reply',
          role: 'assistant',
          text: '来自云端账本的回复',
          conversationId: 'conv-main',
          originLedgerId: 'ledger-cloud',
          executorKind: 'cloud',
        },
        {
          seq: 4,
          id: 'evt-same',
          kind: 'assistant_reply',
          role: 'assistant',
          text: '来自 Mac 账本的回复',
          conversationId: 'conv-main',
          originLedgerId: 'ledger-mac',
          executorKind: 'mac',
        },
        {
          seq: 5,
          id: 'proactive:sig_mail_1',
          kind: 'proactive_message',
          role: 'assistant',
          text: '项目方改到周五交付',
          conversationId: 'conv-main',
          originLedgerId: 'ledger-cloud',
          proactiveSignalId: 'sig_mail_1',
          replyTo: {
            conversationId: 'conv-main',
            originLedgerId: 'ledger-cloud',
            eventId: 'evt-same',
            role: 'assistant',
            preview: '来自云端账本的回复',
          },
        },
      ],
      nextCursor: 5,
      supportedFeatures: { negotiated: true, replyRef: true, reaction: true, raw: ['reply-ref-v1', 'reaction-v1'] },
    },
    // 第 3 次 poll（实时反应事件到达可见气泡）
    {
      items: [
        {
          seq: 6,
          id: 'rx-live-1',
          kind: 'message_reaction',
          role: 'assistant',
          text: '',
          conversationId: 'conv-main',
          target: { conversationId: 'conv-main', originLedgerId: 'ledger-cloud', eventId: 'proactive:sig_mail_1' },
          actor: 'agent',
          emoji: '👍',
          updatedAtMs: 2000,
        },
      ],
      nextCursor: 6,
      supportedFeatures: { negotiated: true, replyRef: true, reaction: true, raw: ['reply-ref-v1', 'reaction-v1'] },
    },
  ];

  const { mod: gatewayMod } = loadMacGatewayModule(async () => createJsonResponse(200, {}), kv);
  const { ChatCloudDialogueSession } = loadCloudDialogueModule(gatewayMod);

  const mockClient = {
    async messages() { throw new Error('should not send blocked local draft'); },
    async inputs() { throw new Error('should not send'); },
    async stop() { throw new Error('should not stop'); },
    async receipts() { throw new Error('no receipts'); },
    async events() {
      return eventPages.shift() || {
        items: [],
        nextCursor: 6,
        supportedFeatures: { negotiated: true, replyRef: true, reaction: true, raw: ['reply-ref-v1', 'reaction-v1'] },
      };
    },
    async putMessageReaction(eventId, req) {
      reactionPutCalls.push({ eventId, req });
      return {
        eventId,
        conversationId: req.conversationId,
        originLedgerId: req.originLedgerId,
        actor: 'user',
        emoji: req.emoji,
        seq: req.baseSeq + 1,
        updatedAtMs: Date.now(),
      };
    },
    async postProactiveSignalFeedback(signalId, action) {
      feedbackCalls.push({ signalId, action });
      return { ok: true, action, applied: true };
    },
  };

  const session = new ChatCloudDialogueSession();
  session.start({
    kvStore: kv,
    currentConversation: () => conv,
    mutateConversation: async (_id, update) => {
      const next = update(conv);
      if (next !== null) conv = next;
      return conv;
    },
    error: (msg) => errors.push(msg),
    autoScrollEnabled: () => false,
    jumpToBottom: () => {},
    clientFactory: () => mockClient,
    onCloudSuggestionEligible: (evts, replyId) => suggestionCalls.push({ count: evts.length, replyId }),
  });

  // 等待 start() 内置触发的首轮异步初始化 + pollOnce 完成
  await new Promise((resolve) => setTimeout(resolve, 25));
  // 第 1 次 poll（历史期）：两个折叠反应已与游标一同落盘，且不创建任何气泡、不触发建议、不播放动画
  assert.equal(conv.messageNodes.length, 0);
  assert.equal(session.foldedReactions.length, 2);
  assert.equal(session.animatedReactionMessageIds.length, 0);
  assert.equal(suggestionCalls.length, 0);
  const persistedAfter1 = JSON.parse(await kv.get(gatewayMod.dialogueStateKeyForGateway(session.currentConnection())));
  assert.equal(persistedAfter1.cursor, 2);
  assert.equal(persistedAfter1.foldedReactions.length, 2);

  // 第 2 次 poll：云端和 Mac 账本的同形 eventId 气泡同时到达，各自精准关联本账本折叠反应，绝不串贴
  await session.pollOnce();
  const allMsgsAfter2 = conv.messageNodes.map((n) => n.messages[0]);
  const cloudBubble = allMsgsAfter2.find((m) => m.originRef?.originLedgerId === 'ledger-cloud' && m.originRef?.eventId === 'evt-same');
  const macBubble = allMsgsAfter2.find((m) => m.originRef?.originLedgerId === 'ledger-mac' && m.originRef?.eventId === 'evt-same');
  assert.ok(cloudBubble, 'ledger-cloud bubble should exist');
  assert.ok(macBubble, 'ledger-mac bubble should exist');
  assert.equal(cloudBubble.reactions?.agent?.emoji, '🫶');
  assert.equal(macBubble.reactions?.agent?.emoji, '🎉');

  const proactiveMsg = allMsgsAfter2.find((m) => m.originRef?.eventId === 'proactive:sig_mail_1');
  assert.ok(proactiveMsg);
  assert.equal(proactiveMsg.replyTo?.eventId, 'evt-same');
  assert.equal(proactiveMsg.originRef?.originLedgerId, 'ledger-cloud');

  // 第 3 次 poll：实时反应事件到达，触发动画标记
  await session.pollOnce();
  const updatedProactive = conv.messageNodes.map((n) => n.messages[0]).find((m) => m.originRef?.eventId === 'proactive:sig_mail_1');
  assert.equal(updatedProactive.reactions?.agent?.emoji, '👍');
  assert.equal(session.isReactionNewlyAnimated(updatedProactive.id), true);

  // 云端在 PUT 中分别记录 opened 和 dismiss。
  assert.equal((await session.setMessageReaction(updatedProactive, '👍')).ok, true);
  const afterLike = conv.messageNodes.map((n) => n.messages[0]).find((m) => m.id === updatedProactive.id);
  const rNeg = await session.setMessageReaction(afterLike, '👎');
  assert.equal(rNeg.ok, true);
  assert.deepEqual(feedbackCalls, []);

  const afterNeg = conv.messageNodes.map((n) => n.messages[0]).find((m) => m.id === updatedProactive.id);
  const rWithdraw = await session.setMessageReaction(afterNeg, null);
  assert.equal(rWithdraw.ok, true);
  assert.equal(rWithdraw.notice, domain.PROACTIVE_REACTION_WITHDRAW_NOTICE);

  const afterWithdraw = conv.messageNodes.map((n) => n.messages[0]).find((m) => m.id === updatedProactive.id);
  await session.setMessageReaction(afterWithdraw, '👎');
  assert.deepEqual(feedbackCalls, []);
  assert.deepEqual(reactionPutCalls.map(call => [call.req.conversationId, call.req.emoji]), [
    ['conv-main', '👍'], ['conv-main', '👎'], ['conv-main', null], ['conv-main', '👎'],
  ]);

  // 切到云端发送前，若引用草稿指向未镜像的本地离线消息 → 拦下并提示取消引用，不发出 HTTP 请求
  const localOfflineMsg = domain.makeUIMessage('assistant', [{ type: 'text', text: '本地消息', metadata: null }], {
    id: 'local-only-99',
  });
  const localDraft = domain.buildComposerReplyDraft(localOfflineMsg, 'conv-main');
  const sent = await session.submitComposerText('这条带本地引用', localDraft);
  assert.equal(sent, false);
  assert.ok(errors.some((e) => e.includes('尚未镜像') || e.includes('取消引用')));
  assert.equal(reactionPutCalls.length, 4);
});

function dialogueHarness(events, clientOverrides = {}) {
  const kv = createMemoryKv({
    mac_gateway_connection_v1: JSON.stringify(SAMPLE_CONNECTION),
    mac_gateway_cloud_dialogue_enabled_v1: 'true',
  });
  const conversations = new Map(['c1', 'c2'].map(id => [id, domain.makeConversation(id, [], { assistantId: 'agent' })]));
  const harness = { owner: 'c1', failWrite: false, errors: [], kv, conversations };
  const { mod } = loadMacGatewayModule(async () => createJsonResponse(200, {}), kv);
  const { ChatCloudDialogueSession } = loadCloudDialogueModule(mod);
  const session = new ChatCloudDialogueSession();
  // Set ports, then await the normal refresh path so each test decides when the next poll happens.
  session.ports = {
    kvStore: kv,
    currentConversation: () => conversations.get(harness.owner),
    mutateConversation: async (id, update) => {
      const next = update(conversations.get(id));
      if (next && harness.failWrite) throw new Error('injected RDB failure');
      if (next) conversations.set(id, next);
      return next;
    },
    error: msg => harness.errors.push(msg),
    autoScrollEnabled: () => false,
    jumpToBottom() {},
    clientFactory: () => ({
      events: async (after, limit, conversationId) => {
        const items = events.filter(x => x.conversationId === conversationId && x.seq > after).slice(0, limit);
        return { items, nextCursor: items.at(-1)?.seq ?? after,
          supportedFeatures: { negotiated: true, replyRef: true, reaction: true, raw: ['reply-ref-v1', 'reaction-v1'] } };
      },
      ...clientOverrides,
    }),
  };
  return Object.assign(harness, { session, stateKey: mod.dialogueStateKeyForGateway(SAMPLE_CONNECTION),
    messages: (id = harness.owner) => conversations.get(id).messageNodes.map(n => n.messages[0]) });
}

test('cloud-main is the default ledger even for a Mac executor, and ACKs never capture an imported same-ID echo', async () => {
  const events = [];
  const sentRefs = [];
  const h = dialogueHarness(events, {
    messages: async (requestId, _text, conversationId, replyTo) => {
      sentRefs.push(replyTo);
      return { eventId: requestId, requestId, conversationId, ledgerId: null, workItemIds: [], state: 'consumed' };
    },
  });
  await h.session.refreshConfigAndStart();
  await h.session.sendMessage('from cloud', 'same');
  events.push({ seq: 1, id: 'same', conversationId: 'c1', originLedgerId: 'mac-import', kind: 'user_message', role: 'user', text: 'Mac import' },
    { seq: 2, id: 'reply', conversationId: 'c1', executorKind: 'mac', ledgerId: null, kind: 'assistant_reply', role: 'assistant', text: 'Mac executed' });
  await h.session.pollOnce();
  const msgs = h.messages();
  assert.deepEqual(msgs.map(m => m.originRef.originLedgerId), ['cloud-main', 'mac-import', 'cloud-main']);
  const draft = domain.buildComposerReplyDraft(msgs[2], 'c1');
  assert.equal(await h.session.submitComposerText('follow up', draft), true);
  assert.deepEqual(sentRefs.at(-1), { conversationId: 'c1', originLedgerId: 'cloud-main', eventId: 'reply' });
});

test('a failed RDB projection retries before committing its reaction cursor', async () => {
  const target = { conversationId: 'c1', originLedgerId: 'ledger', eventId: 'evt' };
  const events = [{ seq: 1, id: 'evt', conversationId: 'c1', originLedgerId: 'ledger', kind: 'assistant_reply', role: 'assistant', text: 'hi' }];
  const h = dialogueHarness(events);
  await h.session.refreshConfigAndStart();
  events.push({ seq: 2, id: 'reaction', conversationId: 'c1', kind: 'message_reaction', target, actor: 'user', emoji: '👍' });
  h.failWrite = true;
  await h.session.pollOnce();
  assert.equal(h.session.cursor, 1);
  h.failWrite = false;
  await h.session.pollOnce();
  assert.equal(h.messages()[0].reactions?.user?.emoji, '👍');
  assert.equal(JSON.parse(await h.kv.get(h.stateKey)).cursor, 2);
});

test('withdrawal survives reload and supplies the next CAS base, an older PUT reply cannot resurrect it', async () => {
  const target = { conversationId: 'c1', originLedgerId: 'ledger', eventId: 'evt' };
  const events = [
    { seq: 1, id: 'evt', conversationId: 'c1', originLedgerId: 'ledger', kind: 'assistant_reply', role: 'assistant', text: 'hi' },
    { seq: 2, id: 'withdraw', conversationId: 'c1', kind: 'message_reaction', target, actor: 'user', emoji: null },
  ];
  const bases = [];
  const h = dialogueHarness(events, { putMessageReaction: async (_eventId, req) => {
    bases.push(req.baseSeq);
    return { ...target, actor: 'user', seq: 1, emoji: '👍' };
  } });
  await h.session.refreshConfigAndStart();
  h.session.restorePersistedSlice('gw-m3:dev-harmony-m3', await h.kv.get(h.stateKey));
  assert.equal(h.session.supportsCloudReaction(), false);
  await h.session.pollOnce();
  await h.session.setMessageReaction(h.messages()[0], '❤️');
  assert.deepEqual(bases, [2]);
  assert.equal(h.messages()[0].reactions?.user, undefined);
});

test('per-conversation event cursors survive switching to a quieter conversation and returning', async () => {
  const events = ['c2', 'c1'].map((conversationId, i) => ({
    seq: i + 1, id: 'same', conversationId, kind: 'assistant_reply', role: 'assistant', text: conversationId,
  }));
  const h = dialogueHarness(events);
  await h.session.refreshConfigAndStart();
  assert.equal(h.messages().length, 1);
  h.owner = 'c2';
  await h.session.pollOnce();
  assert.equal(h.messages().length, 1);
  h.owner = 'c1';
  await h.session.pollOnce();
  assert.equal(h.messages().length, 1);
});

test('a non-reaction 409 never becomes an authoritative withdrawal', async () => {
  const { mod } = loadMacGatewayModule(async () => createJsonResponse(409, { error: 'idempotency_conflict' }), createMemoryKv());
  await assert.rejects(mod.MacGatewayClient.of(SAMPLE_CONNECTION).putMessageReaction('evt', {
    conversationId: 'c1', originLedgerId: 'cloud-main', requestId: 'req-1', baseSeq: 1, emoji: '👍',
  }), e => e.statusCode === 409 && e.errorCode === 'idempotency_conflict');
});

test('when an older server starts negotiating reactions its previously filtered history is restored', async () => {
  const target = { conversationId: 'c1', originLedgerId: 'cloud-main', eventId: 'one' };
  const archive = [
    { seq: 1, id: 'one', conversationId: 'c1', kind: 'user_message', role: 'user', text: 'one' },
    { seq: 2, id: 'r', conversationId: 'c1', kind: 'message_reaction', target, actor: 'agent', emoji: '🎉' },
    { seq: 3, id: 'two', conversationId: 'c1', kind: 'assistant_reply', role: 'assistant', text: 'two' },
  ];
  let supports = false;
  const calls = [];
  const h = dialogueHarness([], { events: async (after, limit, conv) => {
    calls.push({after, conv});
    const items = archive.filter(e => e.seq > after && (supports || e.kind !== 'message_reaction')).slice(0, limit);
    const raw = supports ? ['reaction-v1'] : [];
    return { items, nextCursor: items.at(-1)?.seq ?? after, supportedFeatures: { negotiated: supports, reaction: supports, replyRef: false, raw } };
  }});
  await h.session.refreshConfigAndStart();
  assert.equal(h.session.cursor, 3);
  supports = true;
  await h.session.pollOnce();
  assert.equal(h.messages()[0].reactions?.agent?.emoji, '🎉');
  assert.equal(h.messages().length, 2);
  assert.equal(h.session.animatedReactionMessageIds.length, 0);
  await h.session.pollOnce();
  assert.equal(calls.filter(c => c.after === 0).length, 2);
});

test('a KV failure leaves the committed cursor in place and the next poll can checkpoint the page', async () => {
  const target = { conversationId: 'c1', originLedgerId: 'cloud-main', eventId: 'one' };
  const events = [{ seq: 1, id: 'r', conversationId: 'c1', kind: 'message_reaction', target, actor: 'agent', emoji: '🎉' }];
  const h = dialogueHarness(events);
  const originalPut = h.kv.put;
  h.kv.put = async () => { throw new Error('injected checkpoint failure'); };
  await h.session.refreshConfigAndStart();
  assert.equal(h.session.cursor, 0);
  h.kv.put = originalPut;
  await h.session.pollOnce();
  const slice = JSON.parse(await h.kv.get(h.stateKey));
  assert.equal(slice.cursor, 1);
  assert.equal(slice.foldedReactions[0].agent.emoji, '🎉');
});

test('folded reactions for targets outside the window survive more than 256 later targets', () => {
  let entries = [];
  for (let i = 0; i < 257; i++) {
    const ref = { conversationId: 'c1', originLedgerId: 'cloud-main', eventId: String(i) };
    entries = domain.foldReactionEvent(entries, ref, 'agent', '🎉', i + 1).entries;
  }
  assert.equal(domain.projectFoldedReactionsForTarget(entries,
    { conversationId: 'c1', originLedgerId: 'cloud-main', eventId: '0' })?.agent?.emoji, '🎉');
});

test('explicit task followup validates quote against the destination task before HTTP', async () => {
  let sends = 0;
  const h = dialogueHarness([], { inputs: async () => { sends++; throw new Error('cross-conversation request'); } });
  await h.session.refreshConfigAndStart();
  h.session.tasks = [{ conversationId: 'c2', workItemId: 'task2', topicId: 't', status: 'running' }];
  const ref = { conversationId: 'c1', originLedgerId: 'cloud-main', eventId: 'one' };
  const draft = domain.buildComposerReplyDraft(domain.makeUIMessage('assistant', [], { id: 'msg', originRef: ref }), 'c1');
  assert.equal(await h.session.submitComposerText('@task:task2 hi', draft), false);
  assert.equal(sends, 0);
});

test('re-pairing during the Soul wait cannot redirect a pending message to the new gateway', async () => {
  const messages = [];
  const h = dialogueHarness([], { messages: async (...args) => { messages.push(args); } });
  await h.session.refreshConfigAndStart();
  let releaseSoul;
  h.session.ports.beforeCloudMessage = () => new Promise(resolve => { releaseSoul = resolve; });
  const pending = h.session.sendMessage('old gateway only', 'req-old');
  await domain.saveGatewaySlotConnection(h.kv, h.session.activeHost, { ...SAMPLE_CONNECTION, gatewayId: 'new-gateway' });
  await h.session.refreshConfigAndStart();
  releaseSoul();
  await assert.rejects(pending, /云端连接已切换/);
  assert.deepEqual(messages, []);
});

test('an offline badge cannot edit cloud CAS state or turn a local target into a cloud reaction', async () => {
  const h = dialogueHarness([{ seq: 1, id: 'evt', conversationId: 'c1', kind: 'assistant_reply', role: 'assistant', text: 'cloud' }]);
  await h.session.refreshConfigAndStart();
  const local = domain.makeUIMessage('assistant', [], { id: 'local' });
  assert.equal((await h.session.setMessageReaction(local, '👍')).ok, false);
  const cloud = h.messages()[0];
  await h.session.setCloudModeEnabled(false);
  assert.equal((await h.session.setMessageReaction(cloud, '👍')).ok, false);
  assert.equal(h.messages()[0].reactions, undefined);
});

test('a user bubble offers only withdrawal of a historical self-reaction and never sends a new one', async () => {
  const target = { conversationId: 'c1', originLedgerId: 'cloud-main', eventId: 'mine' };
  const events = [{ seq: 1, id: target.eventId, conversationId: 'c1', kind: 'user_message', role: 'user', text: 'hello' }];
  const puts = [];
  const h = dialogueHarness(events, {
    putMessageReaction: async (eventId, req) => {
      puts.push([eventId, req.baseSeq, req.emoji]);
      return { ...target, actor: 'user', emoji: req.emoji, seq: 3 };
    },
  });
  await h.session.refreshConfigAndStart();
  const mine = h.messages()[0];
  assert.equal(h.session.canReactToMessageInCurrentMode(mine), false);
  assert.deepEqual(domain.reactionChoicesForMessage(mine), []);
  assert.equal((await h.session.setMessageReaction(mine, '👍')).ok, false);

  events.push({ seq: 2, id: 'old', conversationId: 'c1', kind: 'message_reaction', target, actor: 'user', emoji: '🫶' });
  await h.session.pollOnce();
  const historical = h.messages()[0];
  assert.equal(h.session.canReactToMessageInCurrentMode(historical), true);
  assert.deepEqual(domain.reactionChoicesForMessage(historical), ['🫶']);
  assert.equal((await h.session.setMessageReaction(historical, '🎉')).ok, false);
  assert.equal((await h.session.setMessageReaction(historical, null)).ok, true);
  assert.deepEqual(puts, [['mine', 2, null]]);
  assert.equal(h.session.canReactToMessageInCurrentMode(h.messages()[0]), false);
});

test('same-ID mirrored reaction events use their declared target ledger when no envelope ledger is supplied', async () => {
  const events = ['cloud-main', 'mac-import'].flatMap((ledger, i) => {
    const target = { conversationId: 'c1', originLedgerId: ledger, eventId: 'same' };
    return [
      { seq: 2 * i + 1, id: 'same', conversationId: 'c1', ledgerId: ledger, kind: 'assistant_reply', role: 'assistant', text: ledger },
      { seq: 2 * i + 2, id: 'reaction:same', conversationId: 'c1', kind: 'message_reaction', target, actor: 'agent', emoji: i ? '❤️' : '🎉' },
    ];
  });
  const h = dialogueHarness(events);
  await h.session.refreshConfigAndStart();
  assert.deepEqual(h.messages().map(m => m.reactions?.agent?.emoji), ['🎉', '❤️']);
});

test('proactive_message prefers server createdAtMs and Specialist Bot sessions stay local without altering main cloud host', async () => {
  const serverMs = 1795800000000;
  const events = [{
    seq: 1,
    id: 'proactive:morning-1',
    conversationId: 'c1',
    originLedgerId: 'cloud-main',
    kind: 'proactive_message',
    role: 'assistant',
    text: '早报：今日天气晴',
    createdAtMs: serverMs,
  }];
  const h = dialogueHarness(events);
  h.session.ports.isSpecialistBotConversation = (id) => id === 'c2';
  h.session.ports.mainConversationId = () => 'c1';
  await h.session.refreshConfigAndStart();

  // Historical proactive message uses server createdAtMs
  assert.equal(h.messages('c1').length, 1);
  assert.equal(h.messages('c1')[0].createdAt, new Date(serverMs).toISOString());
  assert.equal(h.session.isActiveMode(), true);
  assert.equal(h.session.activeExecutionTarget(), 'mac');

  // Switching to Specialist Bot forces local execution while preserving main enabled=true
  h.owner = 'c2';
  assert.equal(h.session.isCurrentConversationSpecialistBot(), true);
  assert.equal(h.session.isActiveMode(), false);
  assert.equal(h.session.activeExecutionTarget(), 'local');
  assert.equal(h.session.enabled, true);
  events.push({ ...events[0], seq: 2, id: 'proactive:morning-2', text: 'Another main update' });
  await h.session.pollOnce();
  assert.equal(h.messages('c1').length, 2);
  assert.equal(h.messages('c2').length, 0);

  // Switching back to main conversation restores Mac/remote host
  h.owner = 'c1';
  assert.equal(h.session.isCurrentConversationSpecialistBot(), false);
  assert.equal(h.session.isActiveMode(), true);
  assert.equal(h.session.activeExecutionTarget(), 'mac');
});

test('SSE persists interleaved replies under their owners and leaves gaps for per-owner replay after restart', async () => {
  const events = ['c1', 'c2', 'c2'].map((conversationId, i) => ({
    seq: i + 1, id: 'evt-' + i, conversationId, kind: 'assistant_reply', role: 'assistant', text: 'reply-' + i,
  }));
  const h = dialogueHarness(events);
  const connection = { ...SAMPLE_CONNECTION, slot: 'cloud' };
  Object.assign(h.session, { connection, enabled: true, paired: true, activeHost: 'cloud' });
  await h.session.ingestSseDialogueEvent(events[0]);
  await h.session.ingestSseDialogueEvent(events[1]);
  assert.deepEqual(h.messages('c2').map(m => domain.toText(m)), ['reply-1']);
  h.owner = 'c2';
  await h.session.ingestSseDialogueEvent(events[2]);
  const raw = [...h.kv.map.values()].find(value => value.includes('conversationCursors'));
  const resumed = new h.session.constructor();
  Object.assign(resumed, { connection, ports: h.session.ports, enabled: true, paired: true, activeHost: 'cloud' });
  resumed.restorePersistedSlice(resumed.scopeKey(connection), raw);
  await resumed.pollOnce(true);
  await resumed.ingestSseDialogueEvent(events[2]);
  assert.deepEqual(h.messages('c1').map(m => domain.toText(m)), ['reply-0']);
  assert.deepEqual(h.messages('c2').map(m => domain.toText(m)), ['reply-1', 'reply-2']);
  assert.equal(resumed.cursor, 3);
  resumed.cursor = 151;
  await resumed.ingestSseDialogueEvent({ ...events[2], id: 'evt-8', seq: 8 });
  assert.equal(resumed.conversationCursors.find(c => c.conversationId === 'c2').cursor, 3);
});
