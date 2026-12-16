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

function loadGatewayAndWave2(rcpFetchImpl, kvStore) {
  const gatewayCode = transpileEts('../main/ets/platform_impl/MacGatewayClient.ets');
  const wave2Code = transpileEts('../main/ets/platform_impl/CrossDeviceWave2Runtime.ets');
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
      async decode(b64) { return this.decodeSync(b64); }
      encodeToStringSync(bytes) { return Buffer.from(bytes).toString('base64'); }
    },
    TextDecoder: {
      create() {
        return { decodeToString(bytes) { return Buffer.from(bytes).toString('utf8'); } };
      },
    },
  };
  const gatewayExports = {};
  new Function('exports', 'require', gatewayCode)(gatewayExports, (name) => {
    if (name === '@kit.RemoteCommunicationKit') return { rcp: rcpMock };
    if (name === '@kit.ArkTS') return { util: utilMock };
    if (name === '@kit.PushKit') return { pushService: { async getToken() { return 'push-tok'; } } };
    if (name === '@kit.BasicServicesKit') return { deviceInfo: { marketName: 'HUAWEI Pura X' } };
    if (name === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {}, info() {}, error() {} } };
    if (name === '@amber/chat-domain') return domain;
    throw new Error(`Unexpected gateway import: ${name}`);
  });

  const todoStore = new domain.PersonalTodoStore();
  const appStorageMap = new Map();
  const fakeAppStorage = {
    get(k) { return appStorageMap.get(k); },
    setOrCreate(k, v) { appStorageMap.set(k, v); },
  };
  const wave2Exports = {};
  let peekWidth = 1600;
  new Function('exports', 'require', 'AppStorage', wave2Code)(wave2Exports, (name) => {
    if (name === '@kit.BasicServicesKit') {
      return {
        batteryInfo: {
          batterySOC: 88,
          chargingStatus: 1,
          BatteryChargeState: { NONE: 0, ENABLE: 1, DISABLE: 2, FULL: 3 },
        },
      };
    }
    if (name === '@kit.NetworkKit') {
      return {
        connection: {
          NetBearType: { BEARER_CELLULAR: 0, BEARER_WIFI: 1, BEARER_ETHERNET: 3 },
          getDefaultNetSync() { return { netId: 100 }; },
          getNetCapabilitiesSync() { return { bearerTypes: [1] }; },
        },
      };
    }
    if (name === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {}, info() {}, error() {} } };
    if (name === '@kit.ArkTS') return { util: utilMock };
    if (name === '@kit.CoreFileKit') return { fileIo: {} };
    if (name === '@kit.ImageKit') {
      return { image: {
        createImageSource(bytes) {
          return {
            async getImageInfo() { return { size: { width: peekWidth, height: 800 } }; },
            async createPixelMap(opts) { return { bytes, opts }; },
            async release() {},
          };
        },
      } };
    }
    if (name === '@amber/chat-domain') return domain;
    if (name === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => kvStore };
    if (name === './PersonalTodoRuntime.ets') return { getPersonalTodoStore: () => todoStore };
    if (name === './MemorySync.ets') {
      return {
        syncMemoryNow: async () => ({
          status: 'synced', cursor: 5, pushedBatches: 0, pulledPages: 1, resetHandled: false, purgedTombstones: 0,
        }),
      };
    }
    if (name === './AgentSoulSync.ets') {
      return {
        getAgentSoulSynchronizer: () => ({
          reconcile: async () => ({ displayName: 'Amber' }),
        }),
      };
    }
    if (name === './MacGatewayClient.ets') return gatewayExports;
    if (name === './MacGatewayTrustAuth.ets') return { isMacDecisionUnlockedForeground: async () => true };
    throw new Error(`Unexpected wave2 import: ${name}`);
  }, fakeAppStorage);

  return { gatewayExports, wave2Exports, todoStore, rcpCalls, appStorageMap, setPeekWidth: width => { peekWidth = width; } };
}

const CLOUD_CONN = {
  gatewayId: 'gw-cloud-01',
  name: 'Amber Cloud',
  addrs: ['124.221.1.2'],
  port: 8443,
  fingerprint: 'fp-cloud-01',
  deviceId: 'dev-hm-01',
  token: 'tok-cloud-01',
  slot: 'cloud',
};

const MAC_CONN = {
  gatewayId: 'gw-mac-01',
  name: 'Office-Mac',
  addrs: ['office-mac.local'],
  port: 8741,
  fingerprint: 'fp-mac-01',
  deviceId: 'dev-hm-01',
  token: 'tok-mac-01',
  slot: 'mac',
};

test('Entry MacGatewayClient: Wave 2 routes (#3 approvals, #4 device-context, #5 todos/rules, #7 handoff)', async () => {
  const kv = createMemoryKv({
    [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN),
    [domain.MAC_GATEWAY_SLOT_KEY]: JSON.stringify(MAC_CONN),
  });
  const { gatewayExports, rcpCalls } = loadGatewayAndWave2(async (req) => {
    const url = new URL(req.url);
    assert.equal(req.headers.authorization, `Bearer ${CLOUD_CONN.token}`);
    if (req.method === 'GET' && url.pathname === '/v2/approvals/pending') {
      return createJsonResponse(200, {
        items: [{
          id: 'apr-1', kind: 'tool_approval', toolCallId: 'tc-1', toolName: 'note_add',
          detail: '记录会议纪要', highRisk: false, riskLevel: 'L1', requiresLocalApproval: false,
          sourcePlatform: 'macos', createdAtMs: 1000,
        }],
        serverTimeMs: 2000,
      });
    }
    if (req.method === 'POST' && url.pathname === '/v2/approvals/apr-1/resolve') {
      const body = JSON.parse(req.body);
      assert.equal(body.decision, 'approve');
      assert.equal(body.actorPlatform, 'harmony');
      return createJsonResponse(200, { resolved: true, id: 'apr-1', status: 'approved' });
    }
    if (req.method === 'PUT' && url.pathname === '/v2/device-context/snapshot') {
      const body = JSON.parse(req.body);
      assert.equal(body.platform, 'harmony');
      assert.equal(body.foregroundState, 'active');
      return createJsonResponse(200, { status: 'active', deviceId: 'dev-hm-01', platform: 'harmony', domains: [] });
    }
    if (req.method === 'GET' && url.pathname === '/v2/device-context/snapshot') {
      return createJsonResponse(200, { status: 'active', deviceId: 'dev-hm-01', platform: 'harmony', foregroundState: 'active', domains: [] });
    }
    if (req.method === 'GET' && url.pathname === '/v2/todos') {
      assert.equal(url.searchParams.get('since'), '500');
      return createJsonResponse(200, {
        items: [{ id: 'td-1', title: '买牛奶', status: 'open', updatedAtMs: 1200 }],
        serverTimeMs: 2000,
      });
    }
    if (req.method === 'POST' && url.pathname === '/v2/todos/batch') {
      const body = JSON.parse(req.body);
      assert.equal(body.items.length, 1);
      return createJsonResponse(200, { items: body.items, mergedCount: 1, serverTimeMs: 2500 });
    }
    if (req.method === 'GET' && url.pathname === '/v2/rules') {
      return createJsonResponse(200, {
        rules: [{ id: 'r1', title: '中文', instruction: '用简洁中文', status: 'active', createdAt: 1, updatedAt: 2 }],
        activeCount: 1,
        proposedCount: 0,
      });
    }
    if (req.method === 'POST' && url.pathname === '/v2/handoff') {
      const body = JSON.parse(req.body);
      assert.deepEqual(body, {
        sourceDeviceName: 'HUAWEI Pura X', sourceConversationId: '', host: 'cloud', title: '当前对话',
        summary: '接力摘要', messages: [], recentMessages: [],
      });
      return createJsonResponse(201, {
        id: 'ho-1', host: 'cloud', summary: body.summary,
        sourceDeviceId: 'dev-hm-01', sourceDeviceName: 'Pura X', sourcePlatform: 'harmony',
        createdAtMs: 3000, expiresAtMs: 903000,
      });
    }
    if (req.method === 'GET' && url.pathname === '/v2/handoff/latest') {
      return createJsonResponse(200, {
        items: [{
          id: 'ho-2', host: 'mac', summary: 'Mac 正在排查测试',
          sourceDeviceId: 'dev-mac-1', sourceDeviceName: 'Office-Mac', sourcePlatform: 'macos',
          createdAtMs: 3100, expiresAtMs: 903100,
        }],
        serverTimeMs: 3200,
      });
    }
    if (req.method === 'DELETE' && url.pathname === '/v2/handoff/ho-2') {
      return createJsonResponse(200, { deleted: true, id: 'ho-2' });
    }
    throw new Error(`Unhandled: ${req.method} ${req.url}`);
  }, kv);

  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);
  const pending = await client.getPendingApprovals('cloud');
  assert.equal(pending.items.length, 1);
  assert.equal(pending.items[0].slot, 'cloud');
  const resolved = await client.resolveApproval('apr-1', { decision: 'approve', actorDeviceId: 'dev-hm-01', actorPlatform: 'harmony' });
  assert.equal(resolved.status, 'approved');

  const ctxPayload = domain.buildHarmonyDeviceContextPayload({ foregroundState: 'active', lastActiveAtMs: 1000 }, 1000);
  const putCtx = await client.putDeviceContextSnapshot(ctxPayload);
  assert.equal(putCtx.status, 'active');
  const gotCtx = await client.getDeviceContextSnapshot();
  assert.equal(gotCtx.foregroundState, 'active');

  const todos = await client.getTodos(500);
  assert.equal(todos.items.length, 1);
  const batch = await client.postTodosBatch({ items: [{ id: 'td-2', title: '回邮件', status: 'open', updatedAtMs: 2100 }] });
  assert.equal(batch.mergedCount, 1);
  const rules = await client.getRules();
  assert.equal(rules.activeCount, 1);

  const ho = await client.createHandoff({ host: 'cloud', summary: '接力摘要' }, 'cloud');
  assert.equal(ho.id, 'ho-1');
  const latestHo = await client.getLatestHandoffs(undefined, 'cloud');
  assert.equal(latestHo.items[0].id, 'ho-2');
  const delHo = await client.deleteHandoff('ho-2');
  assert.equal(delHo.deleted, true);

  // loadCloudPreferredGatewayConnection prefers cloud over mac
  const preferred = await gatewayExports.loadCloudPreferredGatewayConnection(kv);
  assert.equal(preferred.gatewayId, CLOUD_CONN.gatewayId);
  assert.ok(rcpCalls.length >= 10);
});

test('Entry CrossDeviceWave2Runtime: dual-slot 404 degradation, unified sync & remote screen peek', async () => {
  const kv = createMemoryKv({
    [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN),
    [domain.MAC_GATEWAY_SLOT_KEY]: JSON.stringify(MAC_CONN),
  });
  let androidOnline = false;
  let todoUnavailable = false;
  let screenshotOwner = 'dev-android-1';
  const oldRemote = { id: 'td-cloud-1', title: '云端待办', status: 'open', updatedAtMs: 5000 };
  const { wave2Exports, todoStore, rcpCalls, setPeekWidth } = loadGatewayAndWave2(async (req) => {
    const url = new URL(req.url);
    const isMac = url.hostname === 'office-mac.local';
    if (url.pathname === '/v2/approvals/pending') {
      // Simulate old Mac gateway returning 404 while Cloud returns 1 item
      if (isMac) return createJsonResponse(404, { error: 'not_found' });
      return createJsonResponse(200, {
        items: [{
          id: 'apr-cloud', kind: 'tool_approval', toolCallId: 'tc-c', toolName: 'reminder_add',
          detail: '明早九点提醒', highRisk: false, riskLevel: 'L1', requiresLocalApproval: false,
          sourcePlatform: 'ios', createdAtMs: Date.now(),
        }],
        serverTimeMs: Date.now(),
      });
    }
    if (url.pathname === '/v2/device-context/snapshot') {
      return createJsonResponse(200, { status: 'active', deviceId: 'dev-hm-01', platform: 'harmony', domains: [] });
    }
    if (url.pathname === '/v2/todos' && req.method === 'GET') {
      assert.equal(url.searchParams.get('since'), null);
      if (todoUnavailable) return createJsonResponse(503, { error: 'temporarily_unavailable' });
      return createJsonResponse(200, {
        items: [oldRemote],
        serverTimeMs: 6000,
      });
    }
    if (url.pathname === '/v2/todos/batch' && req.method === 'POST') {
      const body = JSON.parse(req.body);
      await todoStore.add({ title: '上传期间新增的待办' });
      return createJsonResponse(200, { items: [oldRemote, ...body.items], mergedCount: body.items.length, serverTimeMs: 6500 });
    }
    if (url.pathname === '/v2/rules') {
      return createJsonResponse(200, {
        rules: [{ id: 'rule-1', title: '偏好', instruction: '简洁回答', status: 'active', createdAt: 1, updatedAt: 2 }],
        activeCount: 1,
        proposedCount: 0,
      });
    }
    if (url.pathname === '/v2/devices/screen-peek' && req.method === 'POST') {
      const request = JSON.parse(req.body);
      assert.deepEqual(request, androidOnline
        ? { maxEdgePx: 1280, deviceId: 'dev-android-1', uploadToRelay: true }
        : { maxEdgePx: 1280, uploadToRelay: true });
      return createJsonResponse(200, androidOnline
        ? { status: 'ok', deviceId: 'dev-android-1', deviceName: 'Xiaomi M261DB', relayId: 'rel-shot-1' }
        : { status: 'offline' });
    }
    if (url.pathname === '/v2/relay/items/rel-shot-1' && req.method === 'GET') {
      return createJsonResponse(200, {
        id: 'rel-shot-1', kind: 'image', sourceDeviceId: screenshotOwner, sourceDeviceName: 'Xiaomi M261DB',
        sourcePlatform: 'android', mimeType: 'image/jpeg', byteSize: 1200,
        dataBase64: Buffer.from('fake-jpeg').toString('base64'),
        createdAtMs: Date.now(), expiresAtMs: Date.now() + 600_000,
      });
    }
    throw new Error(`Unhandled: ${req.method} ${req.url}`);
  }, kv);

  // #3 Dual-slot approvals silently degrades 404 on Mac slot
  const pending = await wave2Exports.fetchDualSlotPendingApprovals(kv);
  assert.equal(pending.length, 1);
  assert.equal(pending[0].id, 'apr-cloud');

  // #4 DeviceContext snapshot reports on foreground, throttles immediate duplicate
  const firstReport = await wave2Exports.reportHarmonyDeviceContext('active', 'chat', false, kv);
  assert.equal(firstReport?.status, 'active');
  const throttledReport = await wave2Exports.reportHarmonyDeviceContext('active', 'chat', false, kv);
  assert.equal(throttledReport, null);

  // #5 Unified sync pulls cloud todos + pushes local todos + syncs rules/memory/soul
  await kv.put(`personal_todo_sync_cursor_v1:${CLOUD_CONN.gatewayId}`, String(Date.now() + 60_000));
  await todoStore.add({ title: '本地新建待办' });
  const syncRes = await wave2Exports.syncAllCrossDeviceState(kv);
  assert.equal(syncRes.todos.status, 'synced');
  assert.equal(syncRes.todos.pushedCount, 1);
  assert.equal(syncRes.todos.pulledCount, 1);
  assert.equal(todoStore.list().length, 3);
  assert.ok(todoStore.list().some(item => item.title === '上传期间新增的待办'));
  assert.equal(syncRes.rules.activeCount, 1);
  assert.ok(syncRes.summaryText.includes('待办 3 项'));
  todoUnavailable = true;
  const partial = await wave2Exports.syncAllCrossDeviceState(kv);
  assert.equal(partial.todos.status, 'error');
  assert.equal(partial.rules.status, 'synced');
  assert.ok(partial.summaryText.includes('待办未同步'));

  // #7 Remote screen peek: gentle notice when no Android online
  const noAndroid = await wave2Exports.requestAndroidRemoteScreenPeek(kv);
  assert.equal(noAndroid.status, 'no_device_online');

  // #7 Remote screen peek: fetches relay screenshot when Android is online
  androidOnline = true;
  const peekOk = await wave2Exports.requestRemoteScreenPeek('dev-android-1', kv);
  assert.equal(peekOk.status, 'ok');
  assert.deepEqual(peekOk.pixelMap.opts.desiredSize, { width: 1280, height: 640 });
  assert.ok(rcpCalls.every(req => !['/v2/dialogue/messages', '/v2/relay/items'].includes(new URL(req.url).pathname)));
  screenshotOwner = 'another-android';
  assert.equal((await wave2Exports.requestRemoteScreenPeek('dev-android-1', kv)).status, 'error');
  screenshotOwner = 'dev-android-1';
  setPeekWidth(10_000);
  assert.equal((await wave2Exports.requestRemoteScreenPeek('dev-android-1', kv)).status, 'error');
});

test('Approvals keep their origin on stale or revoked pairings and apply the voice risk gate', async () => {
  const kv = createMemoryKv({
    [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN),
    [domain.MAC_GATEWAY_SLOT_KEY]: JSON.stringify(MAC_CONN),
  });
  let revokeMac = false;
  const { wave2Exports, rcpCalls } = loadGatewayAndWave2(async (req) => {
    const isMac = new URL(req.url).hostname === 'office-mac.local';
    if (req.method === 'GET') {
      if (isMac && revokeMac) return createJsonResponse(401, { error: 'unauthorized' });
      return createJsonResponse(200, { items: [{
        id: isMac ? 'mac-approval' : 'cloud-approval', kind: 'tool_approval', riskLevel: 'L2', highRisk: false,
        requiresLocalApproval: false, expiresAtMs: 61_200,
      }], serverTimeMs: 1200 });
    }
    return createJsonResponse(404, { error: 'approval_not_found' });
  }, kv);
  // Old server clock is valid as long as its reported TTL has not elapsed locally.
  const pending = await wave2Exports.fetchDualSlotPendingApprovals(kv);
  assert.equal(pending.length, 2);
  const mac = pending.find(item => item.slot === 'mac');
  const cloud = pending.find(item => item.slot === 'cloud');
  await assert.rejects(wave2Exports.resolveCrossDeviceApproval(cloud, 'approve', undefined, undefined, kv, true),
    /屏幕上确认/);
  revokeMac = true;
  const remaining = await wave2Exports.fetchDualSlotPendingApprovals(kv);
  assert.deepEqual(remaining.map(item => item.slot), ['cloud']);
  assert.equal(await kv.get(domain.MAC_GATEWAY_SLOT_KEY), null);
  assert.equal(await kv.get(domain.CLOUD_GATEWAY_SLOT_KEY), JSON.stringify(CLOUD_CONN));
  await assert.rejects(wave2Exports.resolveCrossDeviceApproval(mac, 'deny', undefined, undefined, kv), /未配对/);
  assert.equal((await wave2Exports.resolveCrossDeviceApproval(cloud, 'deny', undefined, undefined, kv)).status, 'already_resolved');
  assert.equal(rcpCalls.filter(req => req.method === 'POST').length, 1);
  assert.deepEqual(await wave2Exports.fetchDualSlotPendingApprovals(kv), []);
});

test('Live context publishes the latest lifecycle state and deletes the snapshot after disabling', async () => {
  const kv = createMemoryKv({ [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN) });
  const writes = [];
  let start;
  let resume;
  const firstWriteStarted = new Promise(resolve => { start = resolve; });
  const blockFirstWrite = new Promise(resolve => { resume = resolve; });
  const { wave2Exports, rcpCalls } = loadGatewayAndWave2(async (req) => {
    if (req.method === 'DELETE') return createJsonResponse(200, { deleted: true });
    writes.push(JSON.parse(req.body));
    if (writes.length === 1) {
      start();
      await blockFirstWrite;
    }
    return createJsonResponse(200, { status: 'active' });
  }, kv);
  const foreground = wave2Exports.reportHarmonyDeviceContext('active', 'chat', false, kv);
  await firstWriteStarted;
  const background = wave2Exports.reportHarmonyDeviceContext('background', undefined, false, kv);
  resume();
  await Promise.all([foreground, background]);
  assert.deepEqual(writes.map(payload => payload.foregroundState), ['active', 'background']);
  assert.equal(writes[1].lastActiveAtMs, writes[0].lastActiveAtMs);
  await wave2Exports.setDeviceContextReportEnabled(false, kv);
  assert.equal(rcpCalls.at(-1).method, 'DELETE');
  await wave2Exports.reportHarmonyDeviceContext('active', 'chat', false, kv);
  assert.equal(writes.length, 2);
});

test('Handoff dismissal survives an offline delete and does not use a replacement slot', async () => {
  const kv = createMemoryKv({
    [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN),
    [domain.MAC_GATEWAY_SLOT_KEY]: JSON.stringify(MAC_CONN),
  });
  const respond = async (req) => {
    if (req.method === 'DELETE') return createJsonResponse(503, { error: 'temporary_error' });
    if (new URL(req.url).hostname === 'office-mac.local') return createJsonResponse(200, { items: [] });
    return createJsonResponse(200, { items: [{
      id: 'incoming-handoff', host: 'cloud', summary: '继续对话', sourceDeviceId: 'mac-device', sourcePlatform: 'macos',
      createdAtMs: 1000, expiresAtMs: 901000,
    }], serverTimeMs: 1100 });
  };
  const { wave2Exports, rcpCalls } = loadGatewayAndWave2(respond, kv);
  const handoff = await wave2Exports.fetchLatestIncomingHandoff(kv);
  assert.equal(await wave2Exports.canAcceptIncomingHandoff(handoff, kv), true);
  await wave2Exports.dismissIncomingHandoff(handoff, kv);
  assert.notEqual(new URL(rcpCalls.at(-1).url).hostname, 'office-mac.local');
  const restarted = loadGatewayAndWave2(respond, kv);
  assert.equal(await restarted.wave2Exports.fetchLatestIncomingHandoff(kv), null);
  await kv.delete(domain.CLOUD_GATEWAY_SLOT_KEY);
  assert.equal(await wave2Exports.canAcceptIncomingHandoff(handoff, kv), false);
  await wave2Exports.dismissIncomingHandoff(handoff, kv);
  assert.equal(rcpCalls.filter(req => req.method === 'DELETE').length, 1);
});

test('delegate_to writes quick and recovered results once as attributed replies in the original conversation', async () => {
  const kv = createMemoryKv({ [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN) });
  let acceptedRequestId = '';
  let finished = false;
  const { gatewayExports, wave2Exports, rcpCalls } = loadGatewayAndWave2(async (req) => {
    const { pathname } = new URL(req.url);
    if (pathname === '/v2/dialogue/messages') {
      acceptedRequestId = JSON.parse(req.body).requestId;
      return createJsonResponse(200, { requestId: acceptedRequestId, eventId: 'remote-input',
        state: 'received', workItemIds: ['remote-task'] });
    }
    if (pathname === '/v2/dialogue/events') {
      return createJsonResponse(200, { nextCursor: finished ? 1 : 0, items: finished ? [{
        id: 'remote-result', seq: 1, role: 'assistant', kind: 'task_result', outcome: 'completed',
        conversationId: 'original-conversation', causedByRequestId: acceptedRequestId, text: '云端执行完毕',
      }] : [] });
    }
    throw new Error(`Unhandled: ${req.method} ${req.url}`);
  }, kv);
  let savedConversation = domain.makeConversation('original-conversation', []);
  const runService = {
    isBusy() { return false; },
    async mutateStoredConversation(id, update) {
      assert.equal(id, 'original-conversation');
      savedConversation = update(savedConversation) ?? savedConversation;
      return savedConversation;
    },
  };
  const loadRuntime = (waitForImmediate = false) => {
    const code = transpileEts('../main/ets/platform_impl/CrossDeviceToolsRuntime.ets');
    const runtime = {};
    let timestamp = Date.now();
    const clock = { now() { timestamp += waitForImmediate ? 1 : 40_000; return timestamp; } };
    new Function('exports', 'require', 'Date', code)(runtime, (name) => {
      if (name === '@amber/chat-domain') return domain;
      if (name === '@kit.ArkTS' || name === '@kit.CoreFileKit' || name === './chat/ChatAttachmentIO.ets') return {};
      if (name === './ChatKvStoreProvider.ets') return {
        resolveChatKvStore: () => kv, resolveConversationRunService: () => runService,
      };
      if (name === './MacGatewayClient.ets') return gatewayExports;
      if (name === './CrossDeviceWave2Runtime.ets') return wave2Exports;
      if (name === './CrossDeviceContinuityRuntime.ets') return {
        registerIncomingHandoffHandlers() {},
        registerCrossDeviceRoundtripTerminalHandler() {},
        registerPendingRoundtripRecoveryHandler() {},
      };
      if (name === './SpecialistBotRuntime.ets') return {};
      if (name === './AtomicJsonFile.ets') return { KeyedAsyncMutex: class { async withLock(_k, fn) { return await fn(); } } };
      if (name === './voice/VoiceCallTools.ets') return { activeVoiceCallFor: () => null };
      if (name === './ImageCompress.ets') return { compressRemoteScreenBase64IfLarge: async (base64, mimeType) => ({ base64, mimeType }) };
      throw new Error(`Unexpected runtime import: ${name}`);
    }, clock);
    return runtime;
  };
  const tools = loadRuntime().createEntryCrossDeviceTools({
    conversationId: 'original-conversation', kv, getConversation: () => savedConversation,
  });
  const [status] = await tools.find(tool => tool.name === 'delegate_to').execute(
    { target: 'cloud', task: '执行单测' }, undefined, domain.makeDelegateOutboundAuthorization('cloud', 'original-conversation'),
  );
  assert.equal(JSON.parse(status.text).status, 'running');
  finished = true;
  const restarted = loadRuntime();
  await restarted.refreshPendingCrossDeviceDelegations(kv, () => false);
  assert.equal(savedConversation.messageNodes.length, 0);
  await restarted.refreshPendingCrossDeviceDelegations(kv, () => true);
  const [result] = domain.currentMessages(savedConversation);
  assert.equal(result.role, 'assistant');
  assert.equal(result.modelId, 'cloud-gateway');
  assert.equal(domain.toText(result), '云端执行完毕');
  await restarted.refreshPendingCrossDeviceDelegations(kv, () => true);
  assert.equal(rcpCalls.filter(req => new URL(req.url).pathname === '/v2/dialogue/events').length, 1);
  assert.equal(rcpCalls.filter(req => new URL(req.url).pathname === '/v2/dialogue/messages').length, 1);

  const immediate = loadRuntime(true);
  const quickTools = immediate.createEntryCrossDeviceTools({
    conversationId: 'original-conversation', kv, getConversation: () => savedConversation,
  });
  const [quick] = await quickTools.find(tool => tool.name === 'delegate_to').execute(
    { target: 'cloud', task: '再跑一遍' }, undefined, domain.makeDelegateOutboundAuthorization('cloud', 'original-conversation'),
  );
  assert.equal(JSON.parse(quick.text).status, 'done');
  assert.doesNotMatch(quick.text, /云端执行完毕/);
  assert.equal(domain.currentMessages(savedConversation).length, 2);
  await immediate.refreshPendingCrossDeviceDelegations(kv, () => true);
  assert.equal(domain.currentMessages(savedConversation).length, 2);
});
