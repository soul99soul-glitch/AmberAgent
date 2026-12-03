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

function loadPhase2EntryHarness(rcpFetchImpl, pushGetTokenImpl) {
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
    if (id === '../di/AppContainer.ets') return { getChatKvStore: () => createMemoryKv() };
    if (id === './PersonalTodoRuntime.ets') return { getPersonalTodoStore: () => ({ ensureLoaded: async () => ({ items: [] }) }) };
    if (id === './MemorySync.ets') return { syncMemoryNow: async () => ({ status: 'noop' }) };
    if (id === './AgentSoulSync.ets') return { getAgentSoulSynchronizer: () => ({ reconcile: async () => null }) };
    if (id === './MacGatewayClient.ets') return gatewayModule.exports;
    throw new Error(`Unexpected require in CrossDeviceWave2Runtime: ${id}`);
  }, wave2Module);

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
    sessionExports: sessionModule.exports,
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
      onError: (e) => resolve(e),
    });
  });
  assert.equal(err404.statusCode, 404);
});

test('Entry Phase 2 C & D6: L3 biometric approval trust headers + LAN accel fallback rules', async () => {
  let lanUploadReachable = false;
  let ticket404 = false;
  const { gatewayExports, wave2Exports, rcpCalls } = loadPhase2EntryHarness(async (req) => {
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
