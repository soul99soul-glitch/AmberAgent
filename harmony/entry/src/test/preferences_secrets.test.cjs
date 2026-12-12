const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('../../../chat/node_modules/typescript');
require('../../../chat/node_modules/tsx/dist/cjs/index.cjs');
const domain = require('../../../chat/src/main/ets/index.ts');

function load(name, ports = {}) {
  const file = path.resolve(__dirname, '../main/ets/platform_impl', name + '.ets');
  const code = ts.transpileModule(fs.readFileSync(file, 'utf8'), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  }).outputText;
  const exports = {};
  new Function('exports', 'require', 'AppStorage', code)(exports, id => {
    if (id === '@amber/chat-domain') return domain;
    if (id === './AtomicJsonFile.ets') return {
      KeyedAsyncMutex: class { withLock(_, action) { return action(); } },
      writeTextFileAtomic: ports.write,
    };
    if (id in ports) return ports[id];
    throw new Error('unexpected import: ' + id);
  }, { get: () => ({ filesDir: '/mock' }) });
  return exports;
}

function fixture(initial, secrets) {
  const raw = new Map(Object.entries(initial));
  const fields = new Map();
  const pref = {
    get: async (key, fallback) => raw.get(key) ?? fallback,
    put: async (key, value) => raw.set(key, value),
    delete: async key => raw.delete(key),
    flush: async () => {},
  };
  const vault = secrets ?? {
    read: async (id, field) => fields.get(id + '/' + field) ?? null,
    write: async (id, field, value) => fields.set(id + '/' + field, value),
    remove: async (id, field) => fields.delete(id + '/' + field),
    listOwnerKeys: async () => [],
  };
  const { createPreferencesStorage } = load('PreferencesStorage', {
    '@kit.ArkData': { preferences: { getPreferences: async () => pref } },
  });
  const { createChatKvStore } = load('ChatKvStore');
  return { raw, fields, open: () => createChatKvStore(createPreferencesStorage(vault)) };
}

test('both slots and the already-migrated legacy mirror are sealed on read, replacement and unpair', async () => {
  const conn = slot => ({ slot, gatewayId: slot, addrs: ['host'], fingerprint: 'fp', port: 443, token: 'secret-' + slot });
  const f = fixture({
    mac_gateway_slot_v2: JSON.stringify(conn('mac')), cloud_gateway_slot_v2: JSON.stringify(conn('cloud')),
    mac_gateway_connection_v1: JSON.stringify(conn('cloud')), mac_gateway_legacy_migrated_v2: 'true',
    active_dialogue_host_v2: 'cloud',
  });
  const kv = f.open();
  const cfg = await domain.loadDualSlotGatewayConfig(kv);
  assert.equal(cfg.cloud.token, 'secret-cloud');
  assert.equal(cfg.mac.token, 'secret-mac');
  assert.doesNotMatch(JSON.stringify([...f.raw]), /secret-/);
  await domain.saveGatewaySlotConnection(kv, 'mac', { ...conn('mac'), token: 'secret-new' });
  await domain.saveActiveDialogueHost(kv, 'mac');
  const mirror = async () => JSON.parse(await f.open().get(domain.LEGACY_GATEWAY_CONNECTION_KEY));
  assert.equal((await mirror()).token, 'secret-new');
  await domain.removeGatewaySlotConnection(kv, 'mac');
  assert.equal((await mirror()).token, 'secret-cloud');
  assert.doesNotMatch(JSON.stringify([...f.raw]), /secret-/);
  await domain.removeGatewaySlotConnection(kv);
  assert.equal(f.fields.size, 0);
});

test('Feishu refresh replaces migrated account credentials and logout retains only app configuration', async () => {
  const token = { accessToken: 'secret-access', refreshToken: 'secret-refresh' };
  const f = fixture({ webmount_feishu_token: JSON.stringify(token), webmount_feishu_app_secret: 'secret-app' });
  const { createKvWebMountTokenStore } = load('WebMountOAuthSupport', {
    '@kit.CryptoArchitectureKit': {}, '@kit.ArkTS': {}, '@kit.PerformanceAnalysisKit': {},
  });
  const store = createKvWebMountTokenStore(f.open());
  assert.equal((await store.get()).refreshToken, token.refreshToken);
  assert.equal(await f.open().get(domain.FEISHU_APP_SECRET_KEY), 'secret-app');
  assert.doesNotMatch(JSON.stringify([...f.raw]), /secret-/);
  await store.set({ ...token, accessToken: 'secret-new' });
  assert.equal((await createKvWebMountTokenStore(f.open()).get()).accessToken, 'secret-new');
  assert.doesNotMatch(JSON.stringify([...f.raw]), /secret-/);
  await store.set(null);
  assert.equal(await store.get(), null);
  assert.deepEqual([...f.fields.values()], ['secret-app']);
});

test('one damaged or misbound vault entry leaves sibling fields and OAuth usable', async () => {
  for (const fault of ['auth', 'binding', 'encoding']) {
    const entry = (id, field, secret) => ({
      id, field, ivBase64: 'AAAAAAAAAAAAAAAA',
      ciphertextBase64: Buffer.from(JSON.stringify({ id, field, secret })).toString('base64'),
    });
    const bad = entry('providers/p', 'apiKey', 'broken');
    if (fault === 'binding') bad.id = 'providers/q';
    if (fault === 'encoding') bad.ciphertextBase64 = 'invalid';
    let file = { version: 1, entries: [
      bad, entry(bad.id, 'privateKey', 'sibling'), entry('scalar/oauth_tokens/test', 'apiKey', 'oauth'),
    ] };
    const fields = load('ProviderKeyVault', {
      '@kit.AssetStoreKit': { asset: {
        Tag: { SECRET: 'secret' }, ReturnType: {}, ErrorCode: {},
        query: async () => [new Map([['secret', new Uint8Array(32)]])],
        remove: assert.fail,
      } },
      '@kit.CoreFileKit': { fileIo: {
        lstatSync: () => ({ isFile: () => true, isSymbolicLink: () => false, size: 512 }),
        readText: async () => JSON.stringify(file), unlink: assert.fail,
      } },
      '@kit.ArkTS': { util: {
        TextEncoder: { create: () => ({ encodeInto: text => Buffer.from(text) }) },
        TextDecoder: { create: () => ({ decodeToString: bytes => bytes.toString() }) },
        Base64Helper: class { decodeSync(value) { return Buffer.from(value, 'base64'); } },
      } },
      './SyncCryptoPort.ets': { createEntrySyncCryptoPort: () => ({
        decrypt: async bytes => fault === 'auth' && bytes.toString().includes('broken') ? null : bytes,
      }) },
      write: async (_, text) => { file = JSON.parse(text); },
    }).createEntrySecretFieldStore();
    const f = fixture({
      providers: JSON.stringify([{ id: bad.id.split('/')[1], apiKey: '', privateKey: '' }]),
      'oauth_tokens/test': '',
    }, fields);
    const [provider] = JSON.parse(await f.open().get('providers'));
    assert.equal(provider.apiKey, '');
    assert.equal(provider.privateKey, 'sibling');
    assert.equal(file.entries.length, 2);
    assert.equal(await f.open().get('oauth_tokens/test'), 'oauth');
    assert.equal(f.raw.get(domain.SECRET_RECOVERY_NOTICE_KEY), '1');
  }
});
