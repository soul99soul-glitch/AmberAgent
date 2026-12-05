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

function loadPhase2EntryHarness(rcpFetchImpl, pushGetTokenImpl, ports = {}) {
  const gatewayCode = transpileEts('../main/ets/platform_impl/MacGatewayClient.ets');
  const wave2Code = transpileEts('../main/ets/platform_impl/CrossDeviceWave2Runtime.ets');
  const sessionCode = transpileEts('../main/ets/platform_impl/chat/ChatCloudDialogueSession.ets');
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
        cancel() {},
        close() {},
      };
    },
  };
  const utilMock = {
    TextDecoder: {
      create() {
        const dec = new TextDecoder('utf-8');
        return {
          decodeToString(bytes, opts) {
            return dec.decode(bytes, { stream: opts?.stream === true });
          },
        };
      },
    },
    TextEncoder: { create() { return { encodeInto(s) { return new TextEncoder().encode(s); } }; } },
    Base64Helper: class Base64Helper {
      async encodeToString(bytes) { return Buffer.from(bytes).toString('base64'); }
      encodeToStringSync(bytes) { return Buffer.from(bytes).toString('base64'); }
      async decode(b64) { return new Uint8Array(Buffer.from(b64, 'base64')); }
    },
  };
  const hilogMock = { info() {}, warn() {}, error() {}, debug() {} };
  const appStorageMap = new Map();
  globalThis.AppStorage = {
    setOrCreate(k, v) { appStorageMap.set(k, v); },
    get(k) { return appStorageMap.get(k); },
  };
  globalThis.Observed = (cls) => cls;

  const gatewayModule = { exports: {} };
  new Function('exports', 'require', 'module', gatewayCode)(gatewayModule.exports, (id) => {
    if (id === '@kit.RemoteCommunicationKit') return { rcp: rcpMock };
    if (id === '@kit.ArkTS') return { util: utilMock };
    if (id === '@kit.PushKit') return { pushService: { getToken: pushGetTokenImpl ?? (async () => 'hms-tok-1') } };
    if (id === '@kit.BasicServicesKit') return { deviceInfo: { marketName: 'HUAWEI Pura 90' } };
    if (id === '@kit.PerformanceAnalysisKit') return { hilog: hilogMock };
    if (id === '@amber/chat-domain') return domain;
    throw new Error(`Unexpected require in MacGatewayClient: ${id}`);
  }, gatewayModule);

  const wave2Module = { exports: {} };
  new Function('exports', 'require', 'module', wave2Code)(wave2Module.exports, (id) => {
    if (id === '@kit.BasicServicesKit') return { batteryInfo: { batterySOC: 90, chargingStatus: 1 }, deviceInfo: { marketName: 'HUAWEI Pura 90' } };
    if (id === '@kit.NetworkKit') return { connection: { NetBearType: { BEARER_WIFI: 1 }, getDefaultNetSync: () => ({ netId: 1 }), getNetCapabilitiesSync: () => ({ bearerTypes: [1] }) } };
    if (id === '@kit.PerformanceAnalysisKit') return { hilog: hilogMock };
    if (id === '@kit.ImageKit') return { image: { createImageSource: () => ({ getImageInfo: async () => ({ size: { width: 10, height: 10 } }), createPixelMap: async () => ({ release: async () => {} }), release: async () => {} }) } };
    if (id === '@kit.ArkTS') return { util: utilMock };
    if (id === '@kit.CoreFileKit') return { fileIo: { mkdirSync() {}, openSync: () => ({ fd: 1 }), writeSync() {}, closeSync() {}, OpenMode: { CREATE: 1, TRUNC: 2, WRITE_ONLY: 4 } } };
    if (id === '@amber/chat-domain') return domain;
    if (id === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => createMemoryKv() };
    if (id === './PersonalTodoRuntime.ets') return { getPersonalTodoStore: () => ({ ensureLoaded: async () => ({ items: [] }) }) };
    if (id === './MemorySync.ets') return { syncMemoryNow: async () => ({ status: 'noop' }) };
    if (id === './AgentSoulSync.ets') return { getAgentSoulSynchronizer: () => ({ reconcile: async () => null }) };
    if (id === './MacGatewayClient.ets') return gatewayModule.exports;
    if (id === './MacGatewayTrustAuth.ets') return { isMacDecisionUnlockedForeground: async () => appStorageMap.get('appBackgrounded') === false };
    throw new Error(`Unexpected require in CrossDeviceWave2Runtime: ${id}`);
  }, wave2Module);

  const savedContinuities = new Map();
  const atomicModule = { exports: {} };
  new Function('exports', 'require', 'module', transpileEts('../main/ets/platform_impl/AtomicJsonFile.ets'))(
    atomicModule.exports, () => ({}), atomicModule,
  );
  let activeChatConvId = '';
  const continuityMock = {
    buildContinuityPacketForConversation: async () => undefined,
    getActiveChatConversationId: () => activeChatConvId,
    selectHandoffConversationIfEmpty: (id) => { activeChatConvId ||= id; },
    getCrossDeviceContinuityRuntime: () => ({ clearHandoffPreviewSignal() {} }),
    registerIncomingHandoffHandlers() {},
    savePendingConversationContinuity: async (convId, item, _kv, continuityId, localAttachments) => {
      const rec = {
        continuityId: continuityId || `handoff:${item.id}`,
        conversationId: convId,
        sourceDeviceId: item.sourceDeviceId,
        sourceDeviceName: item.sourceDeviceName,
        sourcePlatform: item.sourcePlatform || 'unknown',
        topicTitle: item.title || '',
        summary: item.summary,
        recentMessages: item.messages || [],
        localAttachments: localAttachments || [],
        acceptedAtMs: Date.now(),
        autoGreeted: false,
      };
      savedContinuities.set(convId, rec);
      return rec;
    },
  };
  const toolsModule = { exports: {} };
  const toolsCode = transpileEts('../main/ets/platform_impl/CrossDeviceToolsRuntime.ets');
  new Function('exports', 'require', 'module', toolsCode)(toolsModule.exports, (id) => {
    if (id === '@amber/chat-domain') return domain;
    if (id === '@kit.ArkTS') return { util: utilMock };
    if (id === '@kit.CoreFileKit' || id === './chat/ChatAttachmentIO.ets') return {};
    if (id === './MacGatewayClient.ets') return gatewayModule.exports;
    if (id === './CrossDeviceWave2Runtime.ets') return wave2Module.exports;
    if (id === './CrossDeviceContinuityRuntime.ets') return continuityMock;
    if (id === './SpecialistBotRuntime.ets') return { hydrateMainConversationId: async () => activeChatConvId };
    if (id === './AtomicJsonFile.ets') return atomicModule.exports;
    if (id === './ChatKvStoreProvider.ets') return {
      resolveChatKvStore: ports.getChatKvStore, resolveChatRepository: ports.getChatRepository,
      resolveConversationRunService: ports.getConversationRunService,
    };
    throw new Error(`Unexpected require in CrossDeviceToolsRuntime: ${id}`);
  }, toolsModule);

  const sessionModule = { exports: {} };
  new Function('exports', 'require', 'module', sessionCode)(sessionModule.exports, (id) => {
    if (id === '@kit.PerformanceAnalysisKit') return { hilog: hilogMock };
    if (id === '@amber/chat-domain') return domain;
    if (id === '../MacGatewayClient.ets') return gatewayModule.exports;
    if (id === '../CrossDeviceWave2Runtime.ets') return wave2Module.exports;
    throw new Error(`Unexpected require in ChatCloudDialogueSession: ${id}`);
  }, sessionModule);

  return {
    gatewayExports: gatewayModule.exports,
    wave2Exports: wave2Module.exports,
    toolsExports: toolsModule.exports,
    sessionExports: sessionModule.exports,
    savedContinuities,
    rcpCalls,
    appStorageMap,
  };
}

const CLOUD_CONN = {
  gatewayId: 'gw-cloud-p2',
  name: 'Amber 云端',
  addrs: ['cloud.amber.example'],
  port: 443,
  fingerprint: 'cloud-spki-fp',
  deviceId: 'dev-hm-p2',
  token: 'tok-p2',
  slot: 'cloud',
};

test('Entry Phase 2 B: SSE stream receives events/pings, falls back cleanly on 404, and HMS missing client_id never crashes', async () => {
  let sseMode = 'stream';
  const { gatewayExports, rcpCalls } = loadPhase2EntryHarness(
    async (req) => {
      const url = new URL(req.url);
      if (req.method === 'GET' && url.pathname === '/v2/events/stream') {
        if (sseMode === '404') {
          const handler = req.configuration?.tracing?.httpEventsHandler;
          handler?.onHeaderReceive?.({ 'content-type': 'application/json' });
          handler?.onDataReceive?.(new TextEncoder().encode('{"error":"not_found"}').buffer);
          return createJsonResponse(404, { error: 'not_found' });
        }
        const handler = req.configuration?.tracing?.httpEventsHandler;
        handler?.onHeaderReceive?.({ 'content-type': 'text/event-stream; charset=utf-8' });
        const chunk = new TextEncoder().encode(
          ': ping 100\n\nid: 55\nevent: approval.created\ndata: {"eventSeq":55,"type":"approval.created","payload":{"id":"apr-55"}}\n\n',
        ).buffer;
        handler?.onDataReceive?.(chunk);
        handler?.onDataEnd?.();
        return { statusCode: 200, headers: { 'content-type': 'text/event-stream' } };
      }
      if (req.method === 'DELETE' && url.pathname === '/v1/push-token') {
        return createJsonResponse(200, {});
      }
      if (req.method === 'POST' && url.pathname === '/v1/test-push') {
        return createJsonResponse(503, { error: 'push_provider_not_configured' });
      }
      throw new Error(`Unexpected ${req.method} ${req.url}`);
    },
    async () => {
      const err = new Error('client_id missing');
      err.code = 1000900010;
      throw err;
    },
  );

  // 1. Missing HMS client_id returns false without throwing
  const uploaded = await gatewayExports.uploadMacGatewayPushToken(CLOUD_CONN);
  assert.equal(uploaded, false);

  // 2. DELETE /v1/push-token succeeds & 503 test-push gives human message
  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);
  await client.unregisterPushToken();
  await assert.rejects(
    () => client.testPush(),
    (err) => err.message === '云端尚未配置该平台推送凭据',
  );

  // 3. SSE stream delivers parsed event + ping activity + Last-Event-ID header
  const received = [];
  let connected = false;
  let activityCount = 0;
  await new Promise((resolve, reject) => {
    client.openEventStream({
      afterSeq: 54,
      deviceState: 'active',
      onConnected: () => { connected = true; },
      onActivity: () => { activityCount += 1; },
      onEvent: (env) => received.push(env),
      onError: (e) => reject(e),
      onClose: () => resolve(),
    });
  });
  assert.equal(connected, true);
  assert.ok(activityCount >= 1);
  assert.equal(received.length, 1);
  assert.equal(received[0].eventSeq, 55);
  const sseReq = rcpCalls.find((r) => r.url.includes('/v2/events/stream'));
  assert.equal(sseReq.headers['last-event-id'], '54');

  // 4. SSE 404 reports 404 error for silent fallback
  sseMode = '404';
  const err404 = await new Promise((resolve) => {
    client.openEventStream({
      onEvent: () => {},
      onConnected: () => assert.fail('404 response must never publish connected'),
      onError: (e) => resolve(e),
    });
  });
  assert.equal(err404.statusCode, 404);
});

test('Entry Phase 2 C & D6: L3 biometric approval trust headers + LAN accel fallback rules', async () => {
  let lanUploadReachable = false;
  let ticket404 = false;
  const { gatewayExports, wave2Exports, rcpCalls, appStorageMap } = loadPhase2EntryHarness(async (req) => {
    const url = new URL(req.url);
    if (req.method === 'POST' && url.pathname === '/v2/approvals/apr-l3/resolve') {
      assert.equal(req.headers['x-amber-surface'], 'app');
      assert.equal(req.headers['x-amber-trusted-foreground'], 'true');
      assert.equal(req.headers['x-amber-biometric-verified'], 'true');
      return createJsonResponse(200, { resolved: true, id: 'apr-l3', status: 'approved' });
    }
    if (req.method === 'POST' && url.pathname === '/v2/devices/dev-mac-1/lan-ticket') {
      if (ticket404) return createJsonResponse(404, { error: 'not_found' });
      return createJsonResponse(200, {
        ticketId: 'lan_t1',
        secret: 'sec_xyz',
        expiresAtMs: Date.now() + 60_000,
        lanAccel: { enabled: true, addresses: ['192.168.1.99'], port: 47823, spkiFingerprint: 'mac-lan-fp' },
      });
    }
    if (req.method === 'PUT' && url.pathname === '/lan/v1/transfers/lan_t1') {
      assert.equal(req.headers['x-amber-lan-ticket'], 'lan_t1.sec_xyz');
      assert.equal(req.configuration.transfer.timeout.connectMs, 1500);
      assert.equal(req.configuration.security.certificatePinning.publicKeyHash, 'mac-lan-fp');
      if (!lanUploadReachable) throw new Error('ETIMEDOUT');
      return createJsonResponse(200, { ok: true });
    }
    if (req.method === 'POST' && url.pathname === '/v2/relay/items') {
      return createJsonResponse(201, {
        id: 'rly-fallback-1',
        kind: 'file',
        mimeType: 'application/pdf',
        filename: 'small.pdf',
        byteSize: 16,
        sourceDeviceId: CLOUD_CONN.deviceId,
        sourceDeviceName: 'Pura 90',
        sourcePlatform: 'harmony',
        createdAtMs: Date.now(),
        expiresAtMs: Date.now() + 900_000,
      });
    }
    throw new Error(`Unexpected ${req.method} ${req.url}`);
  });

  const kv = createMemoryKv({ [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN) });
  const l3Item = domain.normalizePendingApprovalItem({
    id: 'apr-l3',
    kind: 'tool_approval',
    toolName: 'terminal_execute',
    detail: 'rm -rf dist',
    riskLevel: 'L3',
    highRisk: true,
    requiresLocalApproval: true,
    sourcePlatform: 'macos',
    createdAtMs: Date.now(),
  }, 'cloud');
  l3Item.gatewayId = CLOUD_CONN.gatewayId;
  l3Item.pairedDeviceId = CLOUD_CONN.deviceId;

  appStorageMap.set('appBackgrounded', true);
  await assert.rejects(
    () => wave2Exports.resolveCrossDeviceApproval(l3Item, 'approve', undefined, undefined, kv, false, true),
    /前台或配对状态已变更/,
  );
  assert.equal(rcpCalls.some(req => req.url.includes('/approvals/apr-l3/resolve')), false);
  appStorageMap.set('appBackgrounded', false);
  await assert.rejects(
    () => wave2Exports.resolveCrossDeviceApproval(l3Item, 'approve', undefined, undefined, kv, true, true),
  );

  // D6: biometricVerified=true sends trust headers and succeeds
  const resolved = await wave2Exports.resolveCrossDeviceApproval(l3Item, 'approve', undefined, undefined, kv, false, true);
  assert.equal(resolved.status, 'approved');

  // LAN accel: unreachable LAN -> <=8MB silently falls back to cloud /v2/relay/items
  wave2Exports.setCachedOnlineDevices([{
    deviceId: 'dev-mac-1',
    deviceName: 'MacBook Pro',
    platform: 'macos',
    online: true,
    tools: ['mac_run_task'],
    lanAccel: { enabled: true, addresses: ['192.168.1.99'], port: 47823, spkiFingerprint: 'mac-lan-fp' },
  }]);
  const smallOut = await wave2Exports.sendFileWithLanFallback(
    CLOUD_CONN,
    'dev-mac-1',
    new Uint8Array(16).fill(1),
    'application/pdf',
    'small.pdf',
  );
  assert.equal(smallOut.viaLan, false);
  assert.equal(smallOut.relayId, 'rly-fallback-1');

  // LAN accel: >8MB when LAN unreachable gives exact human fallback message
  await assert.rejects(
    () => wave2Exports.sendFileWithLanFallback(
      CLOUD_CONN,
      'dev-mac-1',
      new Uint8Array(domain.AMBER_RELAY_MAX_BYTES + 1024),
      'application/zip',
      'big.zip',
    ),
    (err) => err.message === domain.LAN_OVER_8MB_FALLBACK_MESSAGE,
  );

  // LAN accel: reachable LAN uploads >8MB directly without cloud relay
  lanUploadReachable = true;
  const bigOut = await wave2Exports.sendFileWithLanFallback(
    CLOUD_CONN,
    'dev-mac-1',
    new Uint8Array(domain.AMBER_RELAY_MAX_BYTES + 1024),
    'application/zip',
    'big.zip',
  );
  assert.equal(bigOut.viaLan, true);
  assert.equal(bigOut.ticketId, 'lan_t1');
  assert.ok(rcpCalls.some((r) => r.url.includes('/lan/v1/transfers/lan_t1')));
});

test('Entry Phase 2: ChatCloudDialogueSession strips [received]/[consumed] and consumes SSE process/dialogue events', () => {
  const { sessionExports } = loadPhase2EntryHarness(async () => createJsonResponse(200, {}));
  const badge = sessionExports.formatCloudInputStateBadge('message', 'received', '');
  assert.equal(badge.includes('[received]'), false);
  assert.equal(badge.includes('[consumed]'), false);

  const session = new sessionExports.ChatCloudDialogueSession();
  session.enabled = true;
  session.paired = true;
  session.connection = CLOUD_CONN;
  session.activeHost = 'cloud';
  session.boundConversationId = 'conv-1';
  session.setSseConnected(true);
  session.ingestSseProcessEvent('w-9', 'Mac 正在编译项目', Date.now());
  assert.equal(session.activeProgressText, 'Mac 正在编译项目');
});

test('dual pairing composer writes Mac terminal receipt as plain attributed assistant reply without pending result card', async () => {
  const legacy = { ...CLOUD_CONN, gatewayId: 'old-mac', deviceId: 'legacy-device', slot: 'mac' };
  const kv = createMemoryKv({
    [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN),
    [domain.MAC_GATEWAY_SLOT_KEY]: JSON.stringify(legacy),
  });
  const callId = 'call-mac';
  const pending = { callId, status: 'pending', result: null, error: null };
  let conversation = domain.makeConversation('original-conversation', []);
  const mutateConversation = async (id, update) => {
    assert.equal(id, conversation.id);
    const updated = update(conversation);
    if (updated) conversation = updated;
    return updated;
  };
  const { rcpCalls, toolsExports, sessionExports, appStorageMap } = loadPhase2EntryHarness(async (request) => {
    const path = new URL(request.url).pathname;
    if (path === '/v2/devices/capabilities') {
      return createJsonResponse(200, [{ deviceId: 'mac-online', deviceName: 'MacBook', platform: 'macos',
        live: true, tools: ['mac_run_task'] }]);
    }
    if (path === '/v2/devices/mac-online/calls') {
      const body = JSON.parse(request.body);
      assert.equal(body.tool, 'mac_run_task');
      assert.equal(body.arguments.task, '整理结果');
      assert.equal(body.conversationId, conversation.id);
      return createJsonResponse(200, pending);
    }
    if (path === '/v2/devices/calls/' + callId) return createJsonResponse(200, pending);
    if (path === '/v2/relay/items/relay-output' || path === '/v2/relay/relay-output') {
      return createJsonResponse(200, {
        id: 'relay-output', kind: 'file', mimeType: 'application/pdf', filename: '结果.pdf',
        byteSize: 4, dataBase64: 'JVBERg==', sourceDeviceId: 'mac-online', sourceDeviceName: 'MacBook',
      });
    }
    throw new Error(`Unexpected endpoint ${path}`);
  }, undefined, { getConversationRunService: () => ({ mutateStoredConversation: mutateConversation }) });
  appStorageMap.set('abilityContext', { filesDir: '/tmp/test-files' });
  const session = new sessionExports.ChatCloudDialogueSession();
  session.enabled = true;
  session.paired = true;
  session.activeHost = 'mac';
  session.connection = legacy;
  session.cloudConnection = CLOUD_CONN;
  session.ports = {
    kvStore: kv, currentConversation: () => conversation, mutateConversation,
    error: assert.fail, autoScrollEnabled: () => false,
    submitMacViaCloud: async (id, task, attachments, onSubmitted) =>
      (await toolsExports.trySubmitCloudMacTask(CLOUD_CONN, id, task, kv, attachments, onSubmitted)) !== null,
  };

  assert.equal(await session.submitComposerText('整理结果'), true);
  // §5.1 禁止插入进行中的占位 result 卡片
  assert.equal(domain.findCrossDeviceCardInConversation(conversation, `call-receipt-${callId}`), null);
  assert.equal(rcpCalls.some(req => req.url.includes('/dialogue/messages')), false);
  await toolsExports.persistCloudDeviceCallReceipt(pending, CLOUD_CONN, kv);

  const terminal = { ...pending, status: 'completed', result: {
    workItemId: 'internal-work-item',
    summary: '整理完毕',
    attachments: [{ relayId: 'relay-output', name: '结果.pdf', mimeType: 'application/pdf' }],
  } };
  await toolsExports.persistCloudDeviceCallReceipt(terminal, CLOUD_CONN, kv);
  await toolsExports.persistCloudDeviceCallReceipt(terminal, CLOUD_CONN, kv);
  // 拍板 #3 + §5.2：作为带来源署名的普通 assistant 消息落回原对话，幂等只写一次
  const replyMsgs = domain.currentMessages(conversation).filter(m => m.id === `xdev-call-${callId}`);
  assert.equal(replyMsgs.length, 1);
  assert.equal(replyMsgs[0].role, 'assistant');
  assert.equal(replyMsgs[0].modelId, 'mac-gateway');
  assert.equal(replyMsgs[0].parts[0].type, 'text');
  assert.equal(replyMsgs[0].parts[0].text, '整理完毕');
  assert.equal(replyMsgs[0].parts[1].type, 'document');
  assert.equal(replyMsgs[0].parts[1].fileName, '结果.pdf');
});

test('incoming handoff continues in current conversation, degrades missing attachment gracefully, and auto-greets once', async () => {
  const kv = createMemoryKv({ [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN) });
  let conv = domain.makeConversation('conv-current', [
    domain.toMessageNode(domain.makeUserMessage('旧消息')),
  ]);
  const greeted = [];
  let missingDuringWrite = true;
  const { toolsExports, savedContinuities, rcpCalls } = loadPhase2EntryHarness(async (request) => {
    const path = new URL(request.url).pathname;
    if (request.method === 'DELETE' && path === '/v2/handoff/handoff-file') {
      return createJsonResponse(200, { deleted: true, id: 'handoff-file' });
    }
    return createJsonResponse(404, { error: 'not_found' });
  }, undefined, {
    getChatRepository: () => ({
      getById: async (id) => (id === conv.id ? conv : null),
      save: async (next) => { conv = next; },
      listRecent: async () => [],
    }),
    getConversationRunService: () => ({
      mutateStoredConversation: async (id, update) => {
        assert.equal(id, conv.id);
        if (missingDuringWrite) return null;
        const updated = await update(conv);
        if (updated) conv = updated;
        return updated;
      },
      enqueueHandoffAutoGreet: async (conversationId, continuityId, sourceDeviceName) => {
        greeted.push({ conversationId, continuityId, sourceDeviceName });
      },
    }),
  });
  const item = domain.normalizeConversationHandoffItem({
    id: 'handoff-file',
    sourceDeviceId: 'mac-origin',
    sourceDeviceName: 'Mac',
    targetDeviceId: CLOUD_CONN.deviceId,
    sourceConversationId: 'origin',
    title: '附件排查',
    summary: '继续查看附件',
    createdAtMs: Date.now(),
    expiresAtMs: Date.now() + 60000,
    messages: [{ role: 'user', text: '有附件', attachments: [
      { relayId: 'rly-missing', mimeType: 'application/pdf', name: '附件.pdf' },
    ] }],
  }, 'cloud');
  item.gatewayId = CLOUD_CONN.gatewayId;
  item.pairedDeviceId = CLOUD_CONN.deviceId;

  await assert.rejects(toolsExports.autoAcceptIncomingHandoff(item, kv, conv.id), /尚未保存/);
  assert.equal(rcpCalls.some(req => req.method === 'DELETE'), false);
  assert.equal(savedContinuities.size, 0);
  assert.equal(greeted.length, 0);
  missingDuringWrite = false;
  const res1 = await toolsExports.autoAcceptIncomingHandoff(item, kv, conv.id);
  assert.equal(res1.ok, true);
  assert.equal(res1.conversationId, 'conv-current');
  assert.equal(res1.continuityId, 'handoff:handoff-file');
  // 同一对话内写入一行来源标记，不复制来源历史消息，且单附件失败不阻塞文本接力
  const marker = domain.findCrossDeviceCardInConversation(conv, 'handoff:continued:handoff-file');
  assert.ok(marker !== null);
  assert.equal(marker.kind, 'handoff');
  assert.equal(marker.status, 'done');
  assert.equal(domain.readHandoffCardPayload(marker).direction, 'in');
  assert.match(domain.readHandoffCardPayload(marker).summary, /附件未能下载/);
  assert.equal(savedContinuities.get('conv-current')?.continuityId, 'handoff:handoff-file');
  assert.equal(rcpCalls.some(req => req.method === 'DELETE' && req.url.includes('/v2/handoff/handoff-file')), true);
  assert.equal(greeted.length, 1);
  assert.equal(greeted[0].conversationId, 'conv-current');
  assert.equal(greeted[0].continuityId, 'handoff:handoff-file');

  // 重复触发同一次接力不再重复写入或重复接话
  const res2 = await toolsExports.autoAcceptIncomingHandoff(item, kv, conv.id);
  assert.equal(res2.ok, false);
  assert.equal(res2.expired, true);
  assert.equal(greeted.length, 1);

  // return_result 直接作为带来源署名的普通 assistant 消息落回原对话
  const retItem = domain.normalizeConversationHandoffItem({
    id: 'ret-1',
    kind: 'return_result',
    sourceDeviceId: 'mac-origin',
    sourceDeviceName: 'MacBook Pro',
    targetDeviceId: CLOUD_CONN.deviceId,
    targetConversationId: conv.id,
    summary: '汇总结论',
    createdAtMs: Date.now(),
    expiresAtMs: Date.now() + 60000,
    messages: [{ role: 'assistant', text: 'Mac 这边已经把构建验证跑完了。' }],
  }, 'cloud');
  retItem.gatewayId = CLOUD_CONN.gatewayId;
  retItem.pairedDeviceId = CLOUD_CONN.deviceId;
  assert.equal(await toolsExports.applyIncomingReturnResultHandoff(retItem, kv), true);
  const retMsg = domain.currentMessages(conv).find(m => m.id === 'xdev-return-ret-1');
  assert.ok(retMsg !== undefined);
  assert.equal(retMsg.role, 'assistant');
  assert.equal(retMsg.modelId, 'device:MacBook Pro');
  assert.equal(retMsg.parts[0].text, 'Mac 这边已经把构建验证跑完了。');
});

test('cloud relay decoder accepts private screen recordings and preserves the media metadata', () => {
  const item = domain.normalizeRelayItemDetail({
    id: 'rly-record', kind: 'video', mimeType: 'video/mp4',
    sourceDeviceId: 'mac', targetDeviceId: CLOUD_CONN.deviceId, byteSize: 3, dataBase64: 'eHl6',
  });
  assert.equal(item.kind, 'video');
  assert.equal(item.targetDeviceId, CLOUD_CONN.deviceId);
  assert.equal(item.dataBase64, 'eHl6');
});

test('unsupported device events poll the handoff inbox with SSE connected and stop on background', async () => {
  const code = transpileEts('../main/ets/platform_impl/CrossDeviceContinuityRuntime.ets');
  const runtimeModule = {};
  const win = new Map();
  const kv = createMemoryKv();
  const received = [];
  const intervals = new Map();
  let nextInterval = 0;
  let inboxReads = 0;
  let items = [];
  class GatewayError extends Error {
    statusCode = 404;
  }
  const client = {
    async pollSelfDeviceEvents() { throw new GatewayError(); },
    async getDeviceCheckpoints() { return { checkpoints: [], serverTimeMs: Date.now() }; },
    async getLatestHandoffs() { inboxReads++; return { items, serverTimeMs: Date.now() }; },
    cancelSelfDeviceEventsPoll() {},
  };
  const atomicModule = {};
  new Function('exports', 'require', transpileEts('../main/ets/platform_impl/AtomicJsonFile.ets'))(atomicModule, () => ({}));
  new Function('exports', 'require', 'AppStorage', 'setInterval', 'clearInterval', code)(runtimeModule, id => {
    if (id === '@amber/chat-domain') return domain;
    if (id === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {} } };
    if (id === './AtomicJsonFile.ets') return atomicModule;
    if (id === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => kv };
    if (id === './MacGatewayClient.ets') return {
      MacGatewayClient: { of: () => client }, MacGatewayError: GatewayError,
      loadDualSlotGateways: async () => ({ cloud: CLOUD_CONN, mac: null }),
    };
    if (id === './AgentSoulSync.ets' || id === './MemorySync.ets') return {};
    throw new Error(`Unexpected continuity runtime dependency ${id}`);
  }, { get: key => win.get(key), setOrCreate: (key, value) => win.set(key, value) },
  handler => { intervals.set(++nextInterval, handler); return nextInterval; },
  id => intervals.delete(id));
  runtimeModule.registerIncomingHandoffHandlers(async item => { received.push(item.id); }, async () => {});
  const runtime = runtimeModule.getCrossDeviceContinuityRuntime();
  const turn = () => new Promise(resolve => setImmediate(resolve));
  try {
    runtime.onSseConnectionChanged(true);
    runtime.onForeground(kv);
    await turn();
    assert.equal(inboxReads, 1);
    assert.equal(intervals.size, 1);
    runtime.onSseConnectionChanged(false);
    runtime.onSseConnectionChanged(true);
    const tick = intervals.values().next().value;
    items = [domain.normalizeConversationHandoffItem({
      id: 'fallback-handoff', sourceDeviceId: 'ios-1', targetDeviceId: CLOUD_CONN.deviceId,
      summary: '从手机接力', createdAtMs: Date.now(), expiresAtMs: Date.now() + 60000,
    }, 'cloud')];
    tick();
    await turn();
    assert.deepEqual(received, ['fallback-handoff']);
    runtime.onBackground();
    assert.equal(intervals.size, 0);
    tick();
    await turn();
    assert.equal(inboxReads, 2);
  } finally {
    runtime.onDestroy();
  }
});

test('SSE waits for reset reconciliation, persists the new cursor, and stops on background', async () => {
  const cursorKey = `xdev_sse_cursor_v1:${CLOUD_CONN.gatewayId}:${CLOUD_CONN.deviceId}`;
  const kv = createMemoryKv({ [cursorKey]: '67' });
  const code = transpileEts('../main/ets/platform_impl/CrossDeviceSseRuntime.ets');
  const runtimeModule = {};
  const opened = [];
  const mailboxManaged = [];
  let closeCount = 0;
  const client = {
    openEventStream(options) {
      opened.push(options);
      return { close() { closeCount++; } };
    },
    async pollDeviceCalls(waitSeconds) {
      assert.equal(waitSeconds, 0);
      return [];
    },
  };
  const autoAccepted = [];
  let inboxPulls = 0;
  new Function('exports', 'require', 'AppStorage', code)(runtimeModule, id => {
    if (id === '@amber/chat-domain') return domain;
    if (id === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {} } };
    if (id === '../di/AppContainer.ets') return { getChatKvStore: () => kv };
    if (id === './MacGatewayClient.ets') return {
      MacGatewayClient: { of: () => client },
      loadDualSlotGateways: async () => ({ cloud: CLOUD_CONN, mac: null }),
    };
    if (id === './DeviceToolMailboxRuntime.ets') return {
      getDeviceToolMailboxRuntime: () => ({ setSseManaged: managed => mailboxManaged.push(managed) }),
    };
    if (id === './CrossDeviceContinuityRuntime.ets') return {
      getCrossDeviceContinuityRuntime: () => ({
        onSseConnectionChanged() {},
        pullPendingHandoffsNow: async () => { inboxPulls++; },
      }),
    };
    if (id === './CrossDeviceToolsRuntime.ets') return {
      autoAcceptIncomingHandoff: async (item) => { autoAccepted.push(item.id); return { ok: true }; },
      applyIncomingReturnResultHandoff: async () => true,
      persistCloudDeviceCallReceipt: async () => {},
    };
    if (['./CrossDeviceWave2Runtime.ets', './AgentSoulSync.ets', './MemorySync.ets'].includes(id)) return {};
    throw new Error(`Unexpected SSE runtime dependency ${id}`);
  }, { setOrCreate() {} });
  const runtime = runtimeModule.getCrossDeviceSseRuntime();
  let finishReset;
  const stop = new Promise(resolve => { finishReset = resolve; });
  const seen = [];
  runtime.subscribe(async envelope => {
    if (envelope.type === 'stream.reset') await stop;
    seen.push(envelope.eventSeq);
  });
  const turn = () => new Promise(resolve => setImmediate(resolve));
  try {
    runtime.onForeground(kv);
    await turn();
    assert.equal(opened[0].afterSeq, 67);
    opened[0].onConnected();
    opened[0].onEvent({ type: 'stream.reset', eventSeq: 9, payload: { latestEventSeq: 9 } });
    opened[0].onEvent({ type: 'relay.created', eventSeq: 10, payload: {} });
    opened[0].onEvent({ type: 'relay.created', eventSeq: 10, payload: {} });
    opened[0].onEvent({
      type: 'handoff.created',
      eventSeq: 11,
      payload: {
        id: 'ho-sse-1', sourceDeviceId: 'ios-1', sourceDeviceName: 'iPhone',
        summary: '继续讨论', createdAtMs: Date.now(), expiresAtMs: Date.now() + 60000,
      },
    });
    opened[0].onEvent({
      type: 'handoff.created',
      eventSeq: 12,
      payload: { id: 'ho-sse-notification', sourceDeviceId: 'ios-1' },
    });
    await turn();
    assert.equal(await kv.get(cursorKey), '67');
    assert.deepEqual(seen, []);
    finishReset();
    await turn();
    assert.equal(await kv.get(cursorKey), '12');
    assert.deepEqual(seen, [9, 10, 11, 12]);
    assert.deepEqual(autoAccepted, ['ho-sse-1']);
    assert.equal(inboxPulls, 1);
    runtime.onBackground();
    assert.equal(closeCount, 1);
    assert.equal(runtime.isConnected(), false);
    assert.equal(mailboxManaged.includes(false), false);
    runtime.onForeground(kv);
    await turn();
    assert.equal(opened[1].afterSeq, 12);
  } finally {
    runtime.onDestroy();
  }
});

test('HMS registration sends provider and the installed application ID', async () => {
  const { gatewayExports, appStorageMap, rcpCalls } =
    loadPhase2EntryHarness(async () => createJsonResponse(200, {}));
  appStorageMap.set('abilityContext', { applicationInfo: { name: 'app.amber.deepread' } });
  assert.equal(await gatewayExports.uploadMacGatewayPushToken(CLOUD_CONN), true);
  assert.deepEqual(JSON.parse(rcpCalls[0].body), {
    token: 'hms-tok-1', platform: 'harmony', provider: 'hms', appId: 'app.amber.deepread',
  });
});
