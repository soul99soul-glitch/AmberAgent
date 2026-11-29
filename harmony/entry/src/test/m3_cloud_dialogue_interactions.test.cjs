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
  assert.equal(rcpCalls[0].headers['X-Amber-Dialogue-Features'], 'reply-ref-v1,reaction-v1');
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
  const summary = await client.getProactiveSummary(true);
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
  const persistedAfter1 = JSON.parse(await kv.get(gatewayMod.CLOUD_DIALOGUE_STATE_KEY));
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

  // 对主动消息贴 👎 → 映射负反馈 dismiss（幂等计一次）；撤回 👎 不解除静音并返回轻量说明
  const rNeg = await session.setMessageReaction(updatedProactive, '👎');
  assert.equal(rNeg.ok, true);
  assert.deepEqual(feedbackCalls, [{ signalId: 'sig_mail_1', action: 'dismiss' }]);

  const afterNeg = conv.messageNodes.map((n) => n.messages[0]).find((m) => m.id === updatedProactive.id);
  const rWithdraw = await session.setMessageReaction(afterNeg, null);
  assert.equal(rWithdraw.ok, true);
  assert.equal(rWithdraw.notice, domain.PROACTIVE_REACTION_WITHDRAW_NOTICE);
  assert.equal(feedbackCalls.length, 1);

  // 再次贴 👎 → 客户端侧也保持同一 signal 幂等计一次
  const afterWithdraw = conv.messageNodes.map((n) => n.messages[0]).find((m) => m.id === updatedProactive.id);
  await session.setMessageReaction(afterWithdraw, '👎');
  assert.equal(feedbackCalls.length, 1);

  // 切到云端发送前，若引用草稿指向未镜像的本地离线消息 → 拦下并提示取消引用，不发出 HTTP 请求
  const localOfflineMsg = domain.makeUIMessage('assistant', [{ type: 'text', text: '本地消息', metadata: null }], {
    id: 'local-only-99',
  });
  const localDraft = domain.buildComposerReplyDraft(localOfflineMsg, 'conv-main');
  const sent = await session.submitComposerText('这条带本地引用', localDraft);
  assert.equal(sent, false);
  assert.ok(errors.some((e) => e.includes('尚未镜像') || e.includes('取消引用')));
  assert.equal(reactionPutCalls.length, 3);
});
