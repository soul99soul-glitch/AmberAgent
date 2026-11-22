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
    throw new Error(`Could not transpile ${relPath}: ${result.diagnostics.map(d => d.messageText).join('; ')}`);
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

const SAMPLE_CONNECTION = {
  gatewayId: 'gw-v1',
  name: 'Arquiel-Mac',
  addrs: ['127.0.0.1'],
  port: 8741,
  fingerprint: 'sha256-spki-pin-v1',
  deviceId: 'dev-harmony-v1',
  token: 'bearer-secret-v1',
};

function createJsonResponse(statusCode, payload) {
  return {
    statusCode,
    body: new TextEncoder().encode(typeof payload === 'string' ? payload : JSON.stringify(payload)).buffer,
  };
}

test('Contract v1: MacGatewayClient sends X-Amber-Dialogue-Version: 1 and stable conversationId across write/receipt/event calls', async () => {
  const kv = createMemoryKv();
  const responses = [];
  const { mod, rcpCalls } = loadMacGatewayModule(async () => responses.shift() || createJsonResponse(200, {}), kv);
  const client = mod.MacGatewayClient.of(SAMPLE_CONNECTION);

  responses.push(createJsonResponse(202, {
    eventId: 'ev-m1',
    requestId: 'req-m1',
    topicId: 'topic-1',
    conversationId: 'conv-stable-1',
    workItemIds: ['work-1'],
    state: 'received',
    replayed: false,
    parentRunId: 'run-parent-1',
    executorKind: 'mac_cli',
    executorId: 'exec-mac-1',
    epoch: 3,
  }));
  const msgReceipt = await client.messages('req-m1', '检查 diff', 'conv-stable-1');
  assert.equal(rcpCalls[0].headers['X-Amber-Dialogue-Version'], '1');
  assert.equal(JSON.parse(rcpCalls[0].body).conversationId, 'conv-stable-1');
  assert.equal(msgReceipt.conversationId, 'conv-stable-1');
  assert.equal(msgReceipt.parentRunId, 'run-parent-1');
  assert.equal(msgReceipt.executorKind, 'mac_cli');
  assert.equal(msgReceipt.executorId, 'exec-mac-1');
  assert.equal(msgReceipt.epoch, 3);

  responses.push(createJsonResponse(202, {
    eventId: 'ev-f1',
    requestId: 'req-f1',
    topicId: 'topic-1',
    conversationId: 'conv-stable-1',
    workItemIds: ['work-1'],
    state: 'received',
    replayed: false,
  }));
  await client.inputs('work-1', 'req-f1', '补充限制', 'conv-stable-1');
  assert.equal(rcpCalls[1].headers['X-Amber-Dialogue-Version'], '1');
  assert.equal(JSON.parse(rcpCalls[1].body).conversationId, 'conv-stable-1');

  responses.push(createJsonResponse(200, {
    eventId: 'ev-s1',
    requestId: 'req-s1',
    topicId: 'topic-1',
    workItemIds: ['work-1'],
    state: 'consumed',
    replayed: false,
    stop_too_late: true,
  }));
  const stopReceipt = await client.stop('work-1', 'req-s1', 'conv-stable-1');
  assert.equal(rcpCalls[2].headers['X-Amber-Dialogue-Version'], '1');
  assert.equal(JSON.parse(rcpCalls[2].body).conversationId, 'conv-stable-1');
  assert.equal(stopReceipt.stopTooLate, true);
  assert.equal(stopReceipt.stop_too_late, true);

  responses.push(createJsonResponse(200, {
    eventId: 'ev-f1',
    requestId: 'req-f1',
    topicId: 'topic-1',
    workItemIds: ['work-1'],
    state: 'consumed',
    replayed: true,
    causedByInputId: 'ev-f1',
    causedByRequestId: 'req-f1',
  }));
  const queried = await client.receipts('req-f1', 'conv-stable-1');
  assert.equal(rcpCalls[3].headers['X-Amber-Dialogue-Version'], '1');
  assert.equal(rcpCalls[3].url, 'https://127.0.0.1:8741/v2/dialogue/receipts/req-f1?conversationId=conv-stable-1');
  assert.equal(queried.causedByInputId, 'ev-f1');

  responses.push(createJsonResponse(200, {
    items: [{
      seq: 5,
      id: 'ev-5',
      kind: 'future_custom_event',
      role: 'system',
      text: 'ignored',
      conversationId: 'conv-stable-1',
    }],
    nextCursor: 5,
  }));
  const page = await client.events(0, 50, 'conv-stable-1');
  assert.equal(rcpCalls[4].headers['X-Amber-Dialogue-Version'], '1');
  assert.equal(rcpCalls[4].url, 'https://127.0.0.1:8741/v2/dialogue/events?after=0&limit=50&conversationId=conv-stable-1');
  assert.equal(page.items[0].kind, 'future_custom_event');
});

test('Contract v1: strict causal ID matching (causedByInputId/causedByRequestId) and safe unknown kind cursor advance', async () => {
  const kv = createMemoryKv({
    mac_gateway_connection_v1: JSON.stringify(SAMPLE_CONNECTION),
    mac_gateway_cloud_dialogue_enabled_v1: 'true',
  });
  const { mod: gatewayMod } = loadMacGatewayModule(async () => createJsonResponse(200, {}), kv);
  const cloudMod = loadCloudDialogueModule(gatewayMod);

  let conversation = domain.makeConversation('conv-causal-1');
  let eventQueue = [];
  const receiptMap = new Map();
  const seenConvIds = [];

  const mockClient = {
    async messages(requestId, _text, conversationId) {
      seenConvIds.push(['messages', conversationId]);
      const r = {
        eventId: 'ev-root-1',
        requestId,
        topicId: 'topic-c1',
        conversationId,
        workItemIds: ['work-c1'],
        state: 'received',
        replayed: false,
      };
      receiptMap.set(requestId, r);
      return r;
    },
    async inputs(workItemId, requestId, _text, conversationId) {
      seenConvIds.push(['inputs', conversationId]);
      const id = requestId === 'req-f1' ? 'ev-f1' : 'ev-f2';
      const r = {
        eventId: id,
        requestId,
        topicId: 'topic-c1',
        conversationId,
        workItemIds: [workItemId],
        state: 'received',
        replayed: false,
      };
      receiptMap.set(requestId, r);
      return r;
    },
    async stop() { throw new Error('unused'); },
    async receipts(requestId, conversationId) {
      seenConvIds.push(['receipts', conversationId]);
      return receiptMap.get(requestId);
    },
    async events(after = 0, _limit = 100, conversationId) {
      seenConvIds.push(['events', conversationId]);
      const items = eventQueue.filter(e => e.seq > after);
      return { items, nextCursor: items.length > 0 ? items[items.length - 1].seq : after };
    },
  };

  const session = new cloudMod.ChatCloudDialogueSession();
  session.start({
    kvStore: kv,
    currentConversation: () => conversation,
    mutateConversation: async (_id, update) => {
      const next = update(conversation);
      if (next !== null) conversation = next;
      return conversation;
    },
    error: () => {},
    autoScrollEnabled: () => true,
    jumpToBottom: () => {},
    clientFactory: () => mockClient,
  });
  await session.refreshConfigAndStart();

  await session.sendMessage('主任务', 'req-root-1');
  await session.sendFollowup('work-c1', '补充 1', 'req-f1');
  await session.sendFollowup('work-c1', '补充 2', 'req-f2');

  // Verify stable conversationId passed to every call
  assert.ok(seenConvIds.every(([, cid]) => cid === 'conv-causal-1'));

  // Event with causedByInputId = 'ev-f2' must ONLY consume ev-f2, leaving ev-f1 as received.
  // Event with unknown causal ID must NOT accidentally consume ev-f1.
  // Event with unknown kind must be safely ignored while advancing cursor to 13.
  eventQueue = [
    {
      seq: 11,
      id: 'ev-consume-2',
      kind: 'input_consumed',
      role: 'system',
      text: '',
      topicId: 'topic-c1',
      workItemId: 'work-c1',
      causedByInputId: 'ev-f2',
      causedByRequestId: 'req-f2',
    },
    {
      seq: 12,
      id: 'ev-consume-ghost',
      kind: 'input_consumed',
      role: 'system',
      text: '',
      topicId: 'topic-c1',
      workItemId: 'work-c1',
      causedByInputId: 'ev-does-not-exist',
      causedByRequestId: 'req-does-not-exist',
    },
    {
      seq: 13,
      id: 'ev-unknown-kind',
      kind: 'telemetry_heartbeat_v9',
      role: 'system',
      text: 'should not render',
      topicId: 'topic-c1',
      workItemId: 'work-c1',
    },
  ];
  await session.pollOnce();

  eventQueue.push({ seq: 14, id: 'reply-to-second', kind: 'assistant_reply', text: '已处理',
    workItemId: 'work-c1', topicId: 'topic-c1', causedByInputId: 'ev-f2', causedByRequestId: 'req-f1' });
  assert.equal(session.cursor, 13, 'cursor must advance past unknown event kind');
  await session.pollOnce();
  const f1 = session.inputs.find(i => i.requestId === 'req-f1');
  const f2 = session.inputs.find(i => i.requestId === 'req-f2');
  assert.equal(f2.state, 'consumed', 'causedByInputId matched followup must be consumed');
  assert.equal(f1.state, 'received', 'unrelated followup must remain received');
  const allTexts = conversation.messageNodes.map(n => n.messages[0].parts[0].text).join('\n');
  assert.ok(!allTexts.includes('should not render'), 'unknown kind event must not leak into chat messages');
});

test('Contract v1: stop_too_late preserves completed task result; outcomeUnknown offers recheck/retry/abandon exits', async () => {
  const kv = createMemoryKv({
    mac_gateway_connection_v1: JSON.stringify(SAMPLE_CONNECTION),
    mac_gateway_cloud_dialogue_enabled_v1: 'true',
  });
  const { mod: gatewayMod } = loadMacGatewayModule(async () => createJsonResponse(200, {}), kv);
  const cloudMod = loadCloudDialogueModule(gatewayMod);

  let conversation = domain.makeConversation('conv-outcomes-1');
  let eventQueue = [];
  const submittedMessages = [];
  let receiptQueries = 0;

  const mockClient = {
    async messages(requestId, text) {
      submittedMessages.push({ requestId, text });
      const idx = submittedMessages.length;
      return {
        eventId: `ev-m-${idx}`,
        requestId,
        topicId: `topic-${idx}`,
        workItemIds: [`work-${idx}`],
        state: 'received',
        replayed: false,
      };
    },
    async inputs() { throw new Error('unused'); },
    async stop(workItemId, requestId) {
      return {
        eventId: `ev-stop-${workItemId}`,
        requestId,
        topicId: 'topic-1',
        workItemIds: [workItemId],
        state: 'consumed',
        replayed: false,
        stop_too_late: true,
      };
    },
    async receipts(requestId) {
      receiptQueries++;
      return {
        eventId: 'ev-m-2',
        requestId,
        topicId: 'topic-2',
        workItemIds: ['work-2'],
        state: 'consumed',
        replayed: true,
        outcomeUnknown: true,
      };
    },
    async events(after = 0) {
      const items = eventQueue.filter(e => e.seq > after);
      return { items, nextCursor: items.length > 0 ? items[items.length - 1].seq : after };
    },
  };

  const session = new cloudMod.ChatCloudDialogueSession();
  session.start({
    kvStore: kv,
    currentConversation: () => conversation,
    mutateConversation: async (_id, update) => {
      const next = update(conversation);
      if (next !== null) conversation = next;
      return conversation;
    },
    error: () => {},
    autoScrollEnabled: () => true,
    jumpToBottom: () => {},
    clientFactory: () => mockClient,
  });
  await session.refreshConfigAndStart();

  // 1) stop_too_late on already-completed task must preserve completed status & result
  await session.sendMessage('任务一', 'req-1');
  eventQueue.push({
    seq: 1,
    id: 'ev-res-1',
    kind: 'task_result',
    role: 'assistant',
    text: '最终成果已产出',
    topicId: 'topic-1',
    workItemId: 'work-1',
    outcome: 'completed',
  });
  await session.pollOnce();
  await session.stopCloudTask('work-1', 'req-stop-1');
  const t1 = session.tasks.find(t => t.workItemId === 'work-1');
  assert.equal(t1.status, 'completed', 'stop_too_late must not overwrite completed task to cancelled');
  assert.equal(t1.stopTooLate, true);
  assert.equal(t1.resultText, '最终成果已产出');

  eventQueue.push({ seq: 2, id: 'late-stop', kind: 'stop_too_late', workItemId: 'work-1',
    causedByInputId: 'ev-stop-work-1', causedByRequestId: 'req-stop-1' });
  await session.pollOnce();
  assert.equal(session.inputs.find(i => i.requestId === 'req-stop-1').state, 'cancelled');
  assert.equal(session.tasks.find(t => t.workItemId === 'work-1').resultText, '最终成果已产出');

  // 2) outcomeUnknown task exposes recheck, retry, and abandon exits
  await session.sendMessage('需要重查的任务', 'req-2');
  eventQueue.push({
    seq: 3,
    id: 'ev-res-2',
    kind: 'task_result',
    role: 'assistant',
    text: '网络中断，执行结果未明',
    topicId: 'topic-2',
    workItemId: 'work-2',
    outcome: 'unknown',
    outcomeUnknown: true,
  });
  await session.pollOnce();
  assert.equal(session.unknownTasks().length, 1);
  assert.equal(session.unknownTasks()[0].workItemId, 'work-2');

  // Recheck queries receipt + events without creating a new message write
  const beforeSubmitCount = submittedMessages.length;
  await session.recheckUnknownTask('work-2');
  assert.ok(receiptQueries >= 1, 'recheckUnknownTask must query receipts');
  assert.equal(submittedMessages.length, beforeSubmitCount, 'recheck must never auto-replay writes');

  // Retry retires work-2 and submits a brand new request
  const retryReceipt = await session.retryUnknownTask('work-2');
  assert.ok(retryReceipt !== null);
  assert.equal(submittedMessages.length, beforeSubmitCount + 1);
  assert.equal(submittedMessages[submittedMessages.length - 1].text, '需要重查的任务');
  assert.equal(session.tasks.find(t => t.workItemId === 'work-2').outcomeUnknown, false);

  // Abandon clears a newly unknown work-3 task
  eventQueue.push({
    seq: 4,
    id: 'ev-res-3',
    kind: 'task_result',
    role: 'assistant',
    text: '进程失联',
    topicId: 'topic-3',
    workItemId: 'work-3',
    outcomeUnknown: true,
  });
  await session.pollOnce();
  assert.equal(session.unknownTasks().length, 1);
  await session.abandonUnknownTask('work-3');
  assert.equal(session.unknownTasks().length, 0);
  assert.equal(session.tasks.find(t => t.workItemId === 'work-3').status, 'cancelled');
});

test('Contract v1: source extraction, diff Smart Card, L3/requiresLocalApproval & HTTP 403 remote approval guard', async () => {
  // 1) Pure source extraction & deduplication
  const chips = domain.extractCloudDialogueSources(
    [
      { path: 'harmony/entry/src/main/ets/pages/ChatPage.ets', lineStart: 580, lineEnd: 605 },
      'harmony/entry/src/main/ets/platform_impl/MacGatewayClient.ets',
    ],
    [
      'harmony/entry/src/main/ets/platform_impl/MacGatewayClient.ets',
      'harmony/chat/src/main/ets/chat/cloud_dialogue_contract.ts',
    ],
  );
  assert.equal(chips.length, 3);
  assert.equal(chips[0].label, 'pages/ChatPage.ets');
  assert.equal(chips[0].lineRange, 'L580-L605');
  assert.equal(chips[1].label, 'platform_impl/MacGatewayClient.ets');
  assert.equal(chips[2].label, 'chat/cloud_dialogue_contract.ts');

  // 2) normalizePendingApproval enforces L3 / requiresLocalApproval local-only fail-closed
  const l3Pending = domain.normalizePendingApproval({
    toolCallId: 'tc-l3',
    tool: 'shell_exec',
    riskLevel: 'L3',
    requiresLocalApproval: true,
    highRisk: false,
    targetDevice: 'Arquiel-Mac',
    targetSummary: '执行 rm -rf build',
    diffPreview: '- old\n+ new',
    sourcePaths: ['scripts/clean.sh'],
  });
  assert.equal(l3Pending.highRisk, true, 'L3/requiresLocalApproval must force highRisk=true');
  assert.equal(l3Pending.requiresLocalApproval, true);
  assert.equal(l3Pending.riskLevel, 'L3');

  const nested = domain.normalizeCloudDialogueEvent({ kind: 'approval_required', riskLevel: 'L2',
    requiresLocalApproval: false, approval: { riskLevel: 'L3', requiresLocalApproval: true } });
  assert.equal(domain.extractCloudDialogueCard(nested, 'Mac', 'A').requiresLocalApproval, true);
  const ordinary = domain.normalizeCloudDialogueEvent({ kind: 'task_result', riskLevel: 'L2',
    requiresLocalApproval: false, diffPreview: '+ edit' });
  assert.equal(domain.extractCloudDialogueCard(ordinary, 'Mac', 'A').cardKind, 'diff');

  // 3) End-to-end session Smart Card rendering metadata + L3 block + L2 403 lockdown + reject/revision
  const kv = createMemoryKv({
    mac_gateway_connection_v1: JSON.stringify(SAMPLE_CONNECTION),
    mac_gateway_cloud_dialogue_enabled_v1: 'true',
  });
  const { mod: gatewayMod } = loadMacGatewayModule(async () => createJsonResponse(200, {}), kv);
  const cloudMod = loadCloudDialogueModule(gatewayMod);

  let conversation = domain.makeConversation('conv-cards-1');
  const errors = [];
  const revisions = [];
  const decideCalls = [];
  const inputCalls = [];
  let eventQueue = [];

  const mockClient = {
    async messages(requestId) {
      return {
        eventId: 'ev-m-cards',
        requestId,
        topicId: 'topic-cards',
        conversationId: 'conv-cards-1',
        workItemIds: ['work-cards'],
        state: 'received',
        replayed: false,
      };
    },
    async inputs(workItemId, requestId, text, conversationId) {
      inputCalls.push({ workItemId, requestId, text, conversationId });
      return {
        eventId: `ev-in-${inputCalls.length}`,
        requestId,
        topicId: 'topic-cards',
        conversationId,
        workItemIds: [workItemId],
        state: 'received',
        replayed: false,
      };
    },
    async stop() { throw new Error('unused'); },
    async receipts(requestId) {
      return {
        eventId: 'ev-m-cards',
        requestId,
        topicId: 'topic-cards',
        workItemIds: ['work-cards'],
        state: 'consumed',
        replayed: true,
      };
    },
    async events(after = 0) {
      const items = eventQueue.filter(e => e.seq > after);
      return { items, nextCursor: items.length > 0 ? items[items.length - 1].seq : after };
    },
    async decide(sessionKey, toolCallId, allow) {
      decideCalls.push({ sessionKey, toolCallId, allow });
      if (allow && toolCallId === 'tc-l2-403') {
        throw new gatewayMod.MacGatewayError('server', 'HTTP 403', 403, 'local_approval_required');
      }
    },
  };

  const session = new cloudMod.ChatCloudDialogueSession();
  session.start({
    kvStore: kv,
    currentConversation: () => conversation,
    mutateConversation: async (_id, update) => {
      const next = update(conversation);
      if (next !== null) conversation = next;
      return conversation;
    },
    error: (msg) => errors.push(msg),
    autoScrollEnabled: () => true,
    jumpToBottom: () => {},
    clientFactory: () => mockClient,
    onRequestRevision: (prompt, card) => revisions.push({ prompt, cardId: card.cardId }),
  });
  await session.refreshConfigAndStart();
  await session.sendMessage('帮我重构配置并提交', 'req-cards-1');

  eventQueue = [
    // Diff draft with sourceRefs + diffPreview
    {
      seq: 1,
      id: 'ev-diff-1',
      kind: 'task_result',
      role: 'assistant',
      text: '已生成配置差异稿，请审阅。',
      topicId: 'topic-cards',
      workItemId: 'work-cards',
      conversationId: 'conv-cards-1',
      outcome: 'completed',
      targetDevice: 'Arquiel-Mac',
      targetSummary: '更新云端对话协议头',
      sourceRefs: [{ path: 'harmony/entry/src/main/ets/platform_impl/MacGatewayClient.ets', lineStart: 350, lineEnd: 380 }],
      diffPreview: '@@ -350,2 +350,3 @@\n+headers["X-Amber-Dialogue-Version"] = "1";',
    },
    // L3 approval requiring local approval
    {
      seq: 2,
      id: 'ev-app-l3',
      kind: 'approval_required',
      role: 'assistant',
      text: '需要执行破坏性数据库迁移',
      topicId: 'topic-cards',
      workItemId: 'work-cards',
      conversationId: 'conv-cards-1',
      approvalId: 'appr-l3',
      toolCallId: 'tc-l3',
      sessionKey: 'sess-mac-1',
      riskLevel: 'L3',
      targetDevice: 'Arquiel-Mac',
      targetSummary: '执行生产表结构迁移脚本',
      diffPreview: '- DROP COLUMN legacy_state;\n+ ADD COLUMN v1_state TEXT;',
      sourcePaths: ['migrations/20261122_v1.sql'],
      requiresLocalApproval: true,
    },
    // L2 approval that returns HTTP 403 when remote approve is attempted
    {
      seq: 3,
      id: 'ev-app-l2',
      kind: 'approval_required',
      role: 'assistant',
      text: '需要写入系统配置文件',
      topicId: 'topic-cards',
      workItemId: 'work-cards',
      conversationId: 'conv-cards-1',
      approvalId: 'appr-l2-403',
      toolCallId: 'tc-l2-403',
      sessionKey: 'sess-mac-1',
      riskLevel: 'L2',
      targetDevice: 'Arquiel-Mac',
      targetSummary: '写入 /etc/amber.conf',
      diffPreview: '+ version = 1',
      requiresLocalApproval: false,
    },
  ];
  await session.pollOnce();

  assert.equal(session.smartCards.length, 3);
  const diffCard = session.findSmartCard('card:ev-diff-1');
  assert.equal(diffCard.cardKind, 'diff');
  assert.equal(diffCard.sourceChips.length, 1);
  assert.equal(diffCard.sourceChips[0].lineRange, 'L350-L380');

  // Verify conversation message carries serialized card metadata
  const l3MsgNode = conversation.messageNodes.find(n => n.messages[0].id === 'cloud-approval-ev-app-l3');
  assert.ok(l3MsgNode !== undefined);
  const hydratedL3 = domain.readCloudDialogueCardFromMetadata(l3MsgNode.messages[0].parts[0].metadata);
  assert.equal(hydratedL3.riskLevel, 'L3');
  assert.equal(hydratedL3.requiresLocalApproval, true);
  assert.equal(hydratedL3.remoteApprovalBlockedReason, '此高危操作请在 Mac 上批准');

  // L3 remote approve MUST be blocked locally without calling client.decide
  const l3ApproveRes = await session.approveSmartCard('appr-l3', {
    surface: 'app', trustedForeground: true, biometricVerified: true, gatewayIdMatches: true,
  });
  assert.equal(l3ApproveRes, false);
  assert.equal(decideCalls.length, 0, 'L3 card must never send remote approve');
  assert.equal(errors[errors.length - 1], '此高危操作请在 Mac 上批准');

  // L3 reject & revision MUST still work
  const revPrompt = session.requestSmartCardRevision('appr-l3');
  assert.match(revPrompt, /@task:work-cards/);
  assert.match(revPrompt, /执行生产表结构迁移脚本/);
  assert.equal(revisions.length, 1);

  const l3RejectRes = await session.rejectSmartCard('appr-l3');
  assert.equal(l3RejectRes, true);
  assert.equal(decideCalls.length, 1);
  assert.equal(decideCalls[0].allow, false);
  assert.equal(session.findSmartCard('appr-l3').status, 'rejected');

  // L2 remote approve returning HTTP 403 MUST lock card to local-only & update conversation metadata
  const l2ApproveRes = await session.approveSmartCard('appr-l2-403', {
    surface: 'app', trustedForeground: true, biometricVerified: true, gatewayIdMatches: true,
  });
  assert.equal(l2ApproveRes, false);
  const lockedL2 = session.findSmartCard('appr-l2-403');
  assert.equal(lockedL2.requiresLocalApproval, true);
  assert.equal(lockedL2.remoteApprovalBlockedReason, '此高危操作请在 Mac 上批准');
  assert.equal(errors[errors.length - 1], '此高危操作请在 Mac 上批准');

  // Persisted message metadata must also be locked now
  const l2MsgNode = conversation.messageNodes.find(n => n.messages[0].id === 'cloud-approval-ev-app-l2');
  const hydratedL2 = domain.readCloudDialogueCardFromMetadata(l2MsgNode.messages[0].parts[0].metadata);
  assert.equal(hydratedL2.requiresLocalApproval, true);
  assert.equal(hydratedL2.remoteApprovalBlockedReason, '此高危操作请在 Mac 上批准');

  // Subsequent approve attempt on the 403-locked card must NOT hit network again
  const decideCountBeforeRetry = decideCalls.length;
  const secondL2Approve = await session.approveSmartCard('appr-l2-403', {
    surface: 'app', trustedForeground: true, biometricVerified: true, gatewayIdMatches: true,
  });
  assert.equal(secondL2Approve, false);
  assert.equal(decideCalls.length, decideCountBeforeRetry);
  // A refreshed event for the same approval must preserve the durable 403 lock.
  eventQueue.push({ ...eventQueue[2], seq: 4, id: 'refresh-l2' });
  await session.pollOnce();
  assert.equal(session.findSmartCard('appr-l2-403').requiresLocalApproval, true);
  const refresh = conversation.messageNodes.find(n => n.messages[0].id === 'cloud-approval-refresh-l2');
  assert.equal(domain.readCloudDialogueCardFromMetadata(refresh.messages[0].parts[0].metadata).requiresLocalApproval, true);

  // Two work items can carry a tool-local identifier with the same spelling.
  const left = { ...eventQueue[2], seq: 5, id: 'left', approvalId: null, toolCallId: 'call_0', sessionKey: 'left' };
  const right = { ...left, seq: 6, id: 'right', workItemId: 'work-right', sessionKey: 'right' };
  eventQueue.push(left, right);
  await session.pollOnce();
  const leftNode = conversation.messageNodes.find(n => n.messages[0].id === 'cloud-approval-left');
  const leftCard = domain.readCloudDialogueCardFromMetadata(leftNode.messages[0].parts[0].metadata);
  assert.equal(await session.rejectSmartCard(leftCard), true);
  assert.equal(decideCalls.at(-1).sessionKey, 'left');
  const rightNode = conversation.messageNodes.find(n => n.messages[0].id === 'cloud-approval-right');
  assert.equal(domain.readCloudDialogueCardFromMetadata(rightNode.messages[0].parts[0].metadata).status, 'pending');

  // A task-center decision must reach the matching timeline card and its history metadata.
  await session.syncMacDecisionCards(SAMPLE_CONNECTION, 'right', 'call_0', 'local');
  const rightHistory = () => conversation.messageNodes.find(n => n.messages[0].id === 'cloud-approval-right').messages[0];
  assert.equal(domain.readCloudDialogueCardFromMetadata(rightHistory().parts[0].metadata).requiresLocalApproval, true);
  await session.syncMacDecisionCards(SAMPLE_CONNECTION, 'right', 'call_0', 'rejected');
  assert.equal(domain.readCloudDialogueCardFromMetadata(rightHistory().parts[0].metadata).status, 'rejected');

  // Submitting text to a work item cannot grant permission for a tool call.
  eventQueue.push({ ...left, seq: 7, id: 'no-decision', sessionKey: '', approvalId: 'no-decision-id' });
  await session.pollOnce();
  assert.equal(await session.approveSmartCard('no-decision-id'), false);
  assert.equal(inputCalls.length, 0);

});

test('lost retry receipt survives restart, stays with its conversation and cannot reopen the old task', async () => {
  const kv = createMemoryKv({ mac_gateway_connection_v1: JSON.stringify(SAMPLE_CONNECTION),
    mac_gateway_cloud_dialogue_enabled_v1: 'true' });
  const { mod } = loadMacGatewayModule(async () => createJsonResponse(200, {}), kv);
  const { ChatCloudDialogueSession } = loadCloudDialogueModule(mod);
  let visible = 'A';
  const conversations = new Map(['A', 'B'].map(id => [id, domain.makeConversation(id)]));
  const writes = [];
  let events = [];
  const client = {
    async messages(requestId, text, conversationId) {
      writes.push({ requestId, text, conversationId });
      if (writes.length === 2) throw new Error('lost receipt');
      const wid = writes.length === 1 ? 'original' : 'replacement';
      return { requestId, eventId: wid, workItemIds: [wid], state: 'consumed', conversationId,
        outcomeUnknown: writes.length === 1 };
    },
    async events(after) { return { items: events.filter(e => e.seq > after), nextCursor: after }; },
  };
  const ports = { kvStore: kv, clientFactory: () => client, currentConversation: () => conversations.get(visible),
    mutateConversation: async (id, update) => {
      conversations.set(id, update(conversations.get(id)) || conversations.get(id));
      return conversations.get(id);
    }, error() {}, autoScrollEnabled: () => false, jumpToBottom() {} };
  async function open() {
    const session = new ChatCloudDialogueSession();
    session.start(ports);
    await session.refreshConfigAndStart();
    return session;
  }
  let session = await open();
  await session.sendMessage('原始请求', 'source');
  visible = 'B';
  assert.equal(session.unknownTasks().length, 0, 'chat B must not expose the retry controls for A');
  await session.retryUnknownTask('original').catch(() => {});
  session.dispose();
  session = await open();
  visible = 'A';
  assert.equal(session.unknownTasks().length, 1);
  await session.retryUnknownTask('original');
  assert.deepEqual(writes[1], writes[2]);
  assert.equal(writes[2].conversationId, 'A');
  assert.notEqual(writes[2].requestId, writes[0].requestId);
  events = [{ seq: 1, id: 'late-uncertainty', kind: 'task_result', workItemId: 'original',
    conversationId: 'A', outcomeUnknown: true, text: 'outcome unknown' }];
  await session.pollOnce();
  assert.equal(session.unknownTasks().length, 0);
  assert.equal(conversations.get('B').messageNodes.length, 0);
});

test('decision 403 distinguishes a trust challenge from a local-only restriction', async () => {
  const { mod } = loadMacGatewayModule(async () => createJsonResponse(403, {
    error: 'foreground verification required', riskLevel: 'L2', requiresLocalApproval: false,
  }), createMemoryKv());
  const client = mod.MacGatewayClient.of(SAMPLE_CONNECTION);
  await assert.rejects(client.decide('session', 'call', true, {
    surface: 'app', trustedForeground: true, biometricVerified: true, gatewayIdMatches: true,
  }, async () => true), error => {
    assert.equal(mod.describeMacGatewayError(error), 'foreground verification required');
    return true;
  });
});
