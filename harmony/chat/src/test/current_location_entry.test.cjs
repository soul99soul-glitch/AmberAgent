const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');
const { createCurrentLocationTool } = require('../main/ets/chat/weather_tool.ts');
const policy = require('../main/ets/chat/tool_policy.ts');

const source = fs.readFileSync(path.resolve(__dirname, '../../../entry/src/main/ets/platform_impl/WeatherPort.ets'), 'utf8');
const js = ts.transpileModule(source, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
}).outputText;

function fixture() {
  const f = { now: 1800000000000, granted: true, enabled: true, background: false, fixes: 0, lookups: 0, requests: [] };
  const geo = {
    LocationRequestPriority: { LOW_POWER: 1 }, isLocationEnabled: () => f.enabled,
    getCurrentLocation: async request => {
      f.fixes++;
      f.timeout = request.timeoutMs;
      if (f.nativeTimeout) {
        const err = new Error('location timeout');
        err.code = 3301200;
        throw err;
      }
      if (f.stall) return new Promise(() => {});
      return { latitude: 31, longitude: 121, accuracy: 3000, timeStamp: f.now };
    },
    isGeocoderAvailable: () => true,
    getAddressesFromLocation: async () => {
      f.lookups++;
      if (f.offline) throw new Error('offline');
      return [{ countryName: '中国', administrativeArea: '上海市', locality: '上海市',
        subLocality: '黄浦区', roadName: '南京东路', descriptions: f.emptyDescriptions ? [] : ['上海市黄浦区南京东路'] }];
    },
  };
  const manager = {
    checkAccessTokenSync: () => f.granted ? 0 : -1,
    requestPermissionsFromUser: async (_, permissions) => {
      f.requests.push(...permissions);
      f.granted = !!f.accept;
      return { authResults: [f.granted ? 0 : -1], dialogShownResults: [true] };
    },
  };
  const deps = {
    '@kit.LocationKit': { geoLocationManager: geo },
    '@kit.AbilityKit': {
      bundleManager: { getBundleInfoForSelfSync: () => ({ appInfo: { accessTokenId: 1 } }), BundleFlag: {} },
      abilityAccessCtrl: { createAtManager: () => manager, GrantStatus: { PERMISSION_GRANTED: 0 } },
    },
    '@kit.PerformanceAnalysisKit': { hilog: { info() {}, warn() {} } },
  };
  const exports = {};
  vm.runInNewContext(js, { exports, require: name => deps[name], Date: class extends Date { static now() { return f.now; } },
    AppStorage: { get: key => key === 'appBackgrounded' ? f.background : {} },
    setTimeout: (fn, ms) => { if (f.stall) { f.now += ms; fn(); } }, clearTimeout() {} });
  f.tool = () => createCurrentLocationTool(exports.createEntryWeatherPort('zh-CN'));
  f.read = async (args = {}) => JSON.parse((await f.tool().execute(args))[0].text);
  return f;
}

test('foreground location uses approximate permission and a 60s fix across new tool catalogs', async () => {
  const f = fixture(), tool = f.tool();
  assert.equal(tool.name, 'get_current_location');
  assert.equal(tool.needsApproval, false);
  assert.equal(policy.toolMutatesState(tool.name), false);
  assert.equal(policy.toolConcurrencySafe(tool.name), false);
  assert.equal(policy.toolCategory(tool.name), 'system');
  assert.equal(tool.parameters().required, null);
  f.granted = false;
  f.accept = true;
  const first = await f.read();
  assert.deepEqual(f.requests, ['ohos.permission.APPROXIMATELY_LOCATION']);
  assert.deepEqual(first, { ok: true, latitude: 31, longitude: 121, coordinateSystem: 'wgs84',
    accuracyMeters: 3000, precision: 'approximate', timestamp: new Date(f.now).toISOString(), cached: false,
    country: '中国', province: '上海市', city: '上海市', district: '黄浦区', street: '南京东路',
    formattedAddress: '上海市黄浦区南京东路' });
  f.now += 60000;
  assert.equal((await f.read()).cached, true);
  assert.equal((await f.read({ include_address: false })).street, undefined);
  assert.equal(f.lookups, 1);
  f.now++;
  assert.equal((await f.read()).cached, false);
  assert.equal((await f.read({ refresh: true })).cached, false);
  assert.equal((await f.read({ precision: 'precise' })).precision, 'approximate');
  assert.equal(f.fixes, 4);
});

test('background, disabled services and revoked permission cannot read a cached location', async () => {
  const f = fixture();
  await f.read();
  f.background = true;
  assert.equal((await f.read()).errorCode, 'permission_restricted');
  f.background = false;
  f.granted = false;
  const denied = await f.read();
  assert.equal(denied.errorCode, 'permission_denied');
  assert.equal(denied.permissionStatus, 'denied');
  assert.match(denied.message, /系统设置/);
  f.granted = true;
  f.enabled = false;
  assert.equal((await f.read()).errorCode, 'location_services_disabled');
  assert.equal(f.fixes, 1);
});

test('offline geocoder keeps coordinates, optional address avoids lookup and stalled fixes time out', async () => {
  const f = fixture();
  f.offline = true;
  assert.equal((await f.read({ include_address: false })).ok, true);
  assert.equal(f.lookups, 0);
  const result = await f.read();
  assert.equal(result.latitude, 31);
  assert.equal(result.city, undefined);
  assert.equal(f.lookups, 1);
  f.stall = true;
  assert.equal((await f.read({ refresh: true })).errorCode, 'timeout');
  assert.equal(f.timeout, 8000);
});

test('native 3301200 timeout returns timeout immediately and empty descriptions fall back to structured address', async () => {
  const f = fixture();
  f.nativeTimeout = true;
  const timedOut = await f.read({ refresh: true });
  assert.equal(timedOut.ok, false);
  assert.equal(timedOut.errorCode, 'timeout');
  f.nativeTimeout = false;
  f.emptyDescriptions = true;
  const ok = await f.read({ refresh: true });
  assert.equal(ok.ok, true);
  assert.equal(ok.formattedAddress, '上海市黄浦区南京东路');
});
