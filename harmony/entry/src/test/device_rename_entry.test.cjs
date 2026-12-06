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

function loadGatewayAndWave2(rcpFetchImpl, kvStore = createMemoryKv()) {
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
  new Function('exports', 'require', 'AppStorage', wave2Code)(wave2Exports, (name) => {
    if (name === '@kit.BasicServicesKit') {
      return {
        deviceInfo: { marketName: 'HUAWEI Pura X' },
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
    if (name === '@kit.ImageKit') return { image: {} };
    if (name === '@amber/chat-domain') return domain;
    if (name === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => kvStore };
    if (name === './PersonalTodoRuntime.ets') return { getPersonalTodoStore: () => todoStore };
    if (name === './MemorySync.ets') return { syncMemoryNow: async () => ({ status: 'synced' }) };
    if (name === './AgentSoulSync.ets') return { getAgentSoulSynchronizer: () => ({ reconcile: async () => ({}) }) };
    if (name === './MacGatewayClient.ets') return gatewayExports;
    if (name === './MacGatewayTrustAuth.ets') return { isMacDecisionUnlockedForeground: async () => true };
    throw new Error(`Unexpected wave2 import: ${name}`);
  }, fakeAppStorage);

  return { gatewayExports, wave2Exports, rcpCalls };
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

test('MacGatewayClient.renameDevice sends PATCH /v2/devices/{deviceId} with Bearer auth and returns sanitized name', async () => {
  const { gatewayExports, rcpCalls } = loadGatewayAndWave2(async (req) => {
    const url = new URL(req.url);
    assert.equal(req.method, 'PATCH');
    assert.equal(url.pathname, '/v2/devices/dev%2Foppo%201');
    assert.equal(req.headers.authorization, `Bearer ${CLOUD_CONN.token}`);
    assert.deepEqual(JSON.parse(req.body), { name: 'OPPO Find X9 Ultra' });
    return createJsonResponse(200, {
      ok: true,
      deviceId: 'dev/oppo 1',
      name: 'OPPO Find X9 Ultra',
    });
  });

  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);
  const res = await client.renameDevice('  dev/oppo 1  ', '  OPPO Find X9 Ultra  ');
  assert.deepEqual(res, {
    ok: true,
    deviceId: 'dev/oppo 1',
    name: 'OPPO Find X9 Ultra',
  });
  assert.equal(rcpCalls.length, 1);
});

test('MacGatewayClient.renameDevice rejects empty deviceId, blank name, and >64 char name without network call', async () => {
  const { gatewayExports, rcpCalls } = loadGatewayAndWave2(async () => {
    throw new Error('Should not perform network call for invalid rename input');
  });
  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);

  await assert.rejects(
    () => client.renameDevice('   ', 'Xiaomi 18'),
    (err) => err instanceof gatewayExports.MacGatewayError && err.statusCode === 400,
  );
  await assert.rejects(
    () => client.renameDevice('dev-xiaomi', '   '),
    (err) => err instanceof gatewayExports.MacGatewayError && err.statusCode === 400,
  );
  await assert.rejects(
    () => client.renameDevice('dev-xiaomi', 'x'.repeat(65)),
    (err) => err instanceof gatewayExports.MacGatewayError && err.statusCode === 400,
  );
  assert.equal(rcpCalls.length, 0);
});

test('MacGatewayClient.renameDevice surfaces 401 unauthorized, 404 unsupported, and ok:false errors', async () => {
  let mode = '401';
  const { gatewayExports } = loadGatewayAndWave2(async () => {
    if (mode === '401') return createJsonResponse(401, { error: 'unauthorized' });
    if (mode === '404') return createJsonResponse(404, { error: 'not_found' });
    return createJsonResponse(200, { ok: false, deviceId: 'dev-1', name: 'bad' });
  });
  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);

  await assert.rejects(
    () => client.renameDevice('dev-1', 'Xiaomi 18'),
    (err) => err instanceof gatewayExports.MacGatewayError && err.kind === 'unauthorized' && err.statusCode === 401,
  );

  mode = '404';
  await assert.rejects(
    () => client.renameDevice('dev-1', 'Xiaomi 18'),
    (err) => err instanceof gatewayExports.MacGatewayError && err.kind === 'server' && err.statusCode === 404,
  );

  mode = 'ok-false';
  await assert.rejects(
    () => client.renameDevice('dev-1', 'Xiaomi 18'),
    (err) => err instanceof gatewayExports.MacGatewayError && err.kind === 'invalid',
  );
});

test('CrossDeviceWave2Runtime.renameOnlineDevice immediately updates local cache before refreshing cloud list', async () => {
  const observedCachedNameDuringRefresh = [];
  let ctx = null;
  ctx = loadGatewayAndWave2(async (req) => {
    const url = new URL(req.url);
    if (req.method === 'PATCH' && url.pathname === '/v2/devices/dev-oppo') {
      assert.deepEqual(JSON.parse(req.body), { name: 'OPPO Find X9 Ultra' });
      return createJsonResponse(200, { ok: true, deviceId: 'dev-oppo', name: 'OPPO Find X9 Ultra' });
    }
    if (req.method === 'GET' && url.pathname === '/v2/devices/capabilities') {
      const cached = ctx.wave2Exports.getCachedOnlineDevices();
      observedCachedNameDuringRefresh.push(cached.find((d) => d.deviceId === 'dev-oppo')?.deviceName ?? null);
      return createJsonResponse(200, [
        { deviceId: 'dev-oppo', deviceName: 'OPPO Find X9 Ultra', platform: 'android', online: true, lastSeenAtMs: 5000, tools: ['screen.snapshot'] },
        { deviceId: 'dev-xiaomi', deviceName: 'Xiaomi 18', platform: 'android', online: true, lastSeenAtMs: 4900, tools: [] },
      ]);
    }
    throw new Error(`Unexpected request: ${req.method} ${req.url}`);
  });

  const initialDevices = [
    { deviceId: 'dev-oppo', deviceName: 'PMA110', platform: 'android', online: true, lastSeenAtMs: 4000, tools: ['screen.snapshot'] },
    { deviceId: 'dev-xiaomi', deviceName: 'M261DB', platform: 'android', online: true, lastSeenAtMs: 3900, tools: [] },
  ];
  ctx.wave2Exports.setCachedOnlineDevices(initialDevices, CLOUD_CONN);

  const outcome = await ctx.wave2Exports.renameOnlineDevice('dev-oppo', 'OPPO Find X9 Ultra', CLOUD_CONN);
  assert.deepEqual(observedCachedNameDuringRefresh, ['OPPO Find X9 Ultra']);
  assert.equal(outcome.refreshed, true);
  assert.equal(outcome.result.name, 'OPPO Find X9 Ultra');
  assert.equal(outcome.devices.find((d) => d.deviceId === 'dev-oppo')?.deviceName, 'OPPO Find X9 Ultra');
  assert.equal(outcome.devices.find((d) => d.deviceId === 'dev-xiaomi')?.deviceName, 'Xiaomi 18');
  assert.equal(ctx.wave2Exports.getCachedOnlineDevices().find((d) => d.deviceId === 'dev-oppo')?.deviceName, 'OPPO Find X9 Ultra');
});

test('CrossDeviceWave2Runtime.renameOnlineDevice preserves immediate local rename when follow-up refresh fails', async () => {
  const { wave2Exports } = loadGatewayAndWave2(async (req) => {
    const url = new URL(req.url);
    if (req.method === 'PATCH' && url.pathname === '/v2/devices/dev-xiaomi') {
      return createJsonResponse(200, { ok: true, deviceId: 'dev-xiaomi', name: 'Xiaomi 18' });
    }
    if (req.method === 'GET' && url.pathname === '/v2/devices/capabilities') {
      return createJsonResponse(503, { error: 'temporarily_unavailable' });
    }
    throw new Error(`Unexpected request: ${req.method} ${req.url}`);
  });

  wave2Exports.setCachedOnlineDevices([
    { deviceId: 'dev-xiaomi', deviceName: 'M261DB', platform: 'android', appVersion: '2.9.0', online: true, lastSeenAtMs: 4000, tools: ['device_status'] },
  ], CLOUD_CONN);

  const outcome = await wave2Exports.renameOnlineDevice('dev-xiaomi', 'Xiaomi 18', CLOUD_CONN);
  assert.equal(outcome.refreshed, false);
  assert.equal(outcome.result.name, 'Xiaomi 18');
  assert.equal(outcome.devices.length, 1);
  assert.equal(outcome.devices[0].deviceName, 'Xiaomi 18');
  assert.equal(outcome.devices[0].appVersion, '2.9.0');
  assert.equal(wave2Exports.getCachedOnlineDevices()[0].deviceName, 'Xiaomi 18');
});
