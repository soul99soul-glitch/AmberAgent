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

  return { gatewayExports, wave2Exports };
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

test('MacGatewayClient.getDeviceCapabilities parses pushReachable and sorts online -> standby -> offline', async () => {
  const { gatewayExports } = loadGatewayAndWave2(async (req) => {
    const url = new URL(req.url);
    assert.equal(req.method, 'GET');
    assert.equal(url.pathname, '/v2/devices/capabilities');
    return createJsonResponse(200, {
      devices: [
        { deviceId: 'off-1', deviceName: 'Offline Phone', platform: 'android', live: false, updatedAtMs: 9000, tools: [] },
        { deviceId: 'st-old', deviceName: 'iPad Standby', platform: 'ios', live: false, pushReachable: true, updatedAtMs: 3000, tools: [] },
        { deviceId: 'st-new', deviceName: 'iPhone Standby', platform: 'ios', live: false, pushReachable: true, updatedAtMs: 7000, tools: [] },
        { deviceId: 'on-1', deviceName: 'Mac Online', platform: 'macos', live: true, pushReachable: false, updatedAtMs: 2000, tools: ['device_status'] },
      ],
    });
  });

  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);
  const devices = await client.getDeviceCapabilities();
  assert.deepEqual(devices.map((d) => d.deviceId), ['on-1', 'st-new', 'st-old', 'off-1']);
  assert.equal(devices[0].online, true);
  assert.equal(devices[0].pushReachable, false);
  assert.equal(devices[1].online, false);
  assert.equal(devices[1].pushReachable, true);
  assert.equal(devices[3].online, false);
  assert.equal(devices[3].pushReachable, false);
});

test('CrossDeviceWave2Runtime preserves pushReachable across rename and re-sorts on presence updates', () => {
  const { wave2Exports } = loadGatewayAndWave2(async () => {
    throw new Error('unexpected network call');
  });

  wave2Exports.setCachedOnlineDevices([
    { deviceId: 'off-1', deviceName: 'Old Android', platform: 'android', online: false, pushReachable: false, lastSeenAtMs: 8000, tools: [] },
    { deviceId: 'ios-1', deviceName: 'iPhone', platform: 'ios', online: false, pushReachable: true, lastSeenAtMs: 4000, tools: [] },
    { deviceId: 'mac-1', deviceName: 'Mac', platform: 'macos', online: true, pushReachable: false, lastSeenAtMs: 1000, tools: [] },
  ], CLOUD_CONN);

  assert.deepEqual(
    wave2Exports.getCachedOnlineDevices().map((d) => d.deviceId),
    ['mac-1', 'ios-1', 'off-1'],
  );

  const renamed = wave2Exports.applyRenamedOnlineDevice(
    wave2Exports.getCachedOnlineDevices(),
    'ios-1',
    'iPhone 18 Pro',
  );
  const renamedIos = renamed.find((d) => d.deviceId === 'ios-1');
  assert.equal(renamedIos?.deviceName, 'iPhone 18 Pro');
  assert.equal(renamedIos?.online, false);
  assert.equal(renamedIos?.pushReachable, true);

  wave2Exports.updateCachedOnlineDevicePresence({
    deviceId: 'ios-1',
    deviceName: 'iPhone 18 Pro',
    platform: 'ios',
    online: true,
    pushReachable: true,
    lastSeenAtMs: 9500,
    tools: [],
  }, CLOUD_CONN);
  assert.deepEqual(
    wave2Exports.getCachedOnlineDevices().map((d) => d.deviceId),
    ['ios-1', 'mac-1', 'off-1'],
  );
});

test('SettingMacGatewayPage wires 3-state dot/label, sorting, and ForEach key with pushReachable', () => {
  const pageSource = fs.readFileSync(
    path.resolve(__dirname, '../main/ets/pages/SettingMacGatewayPage.ets'),
    'utf8',
  );
  assert.match(pageSource, /resolveDevicePresenceState/);
  assert.match(pageSource, /devicePresenceLabel/);
  assert.match(pageSource, /sortOnlineDevicesByPresence/);
  assert.match(pageSource, /if \(state === 'standby'\) return WARNING_FG;/);
  assert.match(pageSource, /dev\.pushReachable === true/);
});

test('peerDirect requires a marked complete pairing response, preserves cloud presence and rejects pin collisions', async () => {
  let headers = { 'x-AmBer-Peer-DireCt': ['1'] };
  const peerDirect = { v: 1, spkiSha256: Buffer.alloc(32, 5).toString('base64') };
  const self = { deviceId: CLOUD_CONN.deviceId, platform: 'harmony', live: true, tools: [] };
  const peer = { deviceId: 'phone', platform: 'android', live: false, pushReachable: true, peerDirect, tools: [] };
  let members = [self, peer];
  const { gatewayExports } = loadGatewayAndWave2(async req => {
    assert.equal(new URL(req.url).search, '?peerDirect=1');
    return createJsonResponse(200, members, headers);
  });
  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);
  const list = await client.getDeviceCapabilities();
  assert.deepEqual(list[1].peerDirect, peerDirect);
  assert.equal(list[1].online, false);
  assert.equal(list[1].pushReachable, true);
  for (const bad of [[peer], [self, peer, peer], [self, peer, { ...peer, deviceId: 'third' }],
    [self, { ...peer, peerDirect: { v: 1, spkiSha256: 'short' } }]]) {
    members = bad;
    await assert.rejects(client.getDeviceCapabilities(), /配对设备/);
  }
  headers = {};
  members = [peer];
  const old = await client.getDeviceCapabilities();
  assert.equal(old[0].peerDirect, undefined);
  assert.equal(old[0].deviceId, 'phone');
});

test('device call has one POST owner even if the gateway has multiple addresses', async () => {
  let posted = 0;
  const { gatewayExports } = loadGatewayAndWave2(async req => {
    assert.equal(req.method, 'POST');
    posted++;
    throw new Error('response lost after write');
  });
  const client = gatewayExports.MacGatewayClient.of({ ...CLOUD_CONN, addrs: ['192.168.1.1', '192.168.1.2'] });
  const request = { tool: 'device_wake', arguments: {}, waitSeconds: 20, conversationId: 'source' };
  await assert.rejects(client.createDeviceCall('phone', request, async () => false), /配对/);
  assert.equal(posted, 0);
  await assert.rejects(client.createDeviceCall('phone', request), { errorCode: 'invocation_unknown' });
  assert.equal(posted, 1);
});
