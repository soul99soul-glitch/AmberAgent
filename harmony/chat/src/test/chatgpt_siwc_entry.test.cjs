// Entry-layer tests for ChatGptSiwcLoopbackServer + ProviderEditSession/ProviderLoginSession SIWC flows
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');

const domain = require('../main/ets/index.ts');

const transpile = (filePath) => ts.transpileModule(fs.readFileSync(filePath, 'utf8'), {
  compilerOptions: {
    module: ts.ModuleKind.CommonJS,
    target: ts.ScriptTarget.ES2022,
    experimentalDecorators: true,
  },
}).outputText;

test('ChatGptSiwcLoopbackServer: binds 127.0.0.1 ephemeral port, ignores /favicon.ico, assembles segmented headers, guards API 20+ close()', async () => {
  const serverPath = path.resolve(__dirname, '../../../entry/src/main/ets/platform_impl/ChatGptSiwcLoopbackServer.ets');
  const listened = [];
  let serverClosed = false;
  let connectHandler = null;

  const fakeServer = {
    listen: async (addr) => { listened.push(addr); },
    getLocalAddress: async () => ({ address: '127.0.0.1', port: 49152, family: 1 }),
    on: (ev, cb) => { if (ev === 'connect') connectHandler = cb; },
    off: () => {},
    close: async () => { serverClosed = true; },
  };

  const makeClient = (clientId) => {
    const handlers = {};
    const sent = [];
    let closed = false;
    return {
      clientId,
      sent,
      isClosed: () => closed,
      on: (ev, cb) => { handlers[ev] = cb; },
      off: () => {},
      send: async (opts) => { sent.push(opts.data); },
      close: async () => { closed = true; },
      emitMessage: (text) => {
        const buf = new TextEncoder().encode(text);
        handlers.message({ message: buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength) });
      },
    };
  };

  const exportsObj = {};
  const host = {
    exports: exportsObj,
    module: { exports: exportsObj },
    require: (spec) => {
      if (spec === 'libamber_native.so') return {};
      if (spec === '@kit.NetworkKit') {
        return { socket: { constructTCPSocketServerInstance: () => fakeServer } };
      }
      if (spec === '@kit.ArkTS') {
        return {
          util: {
            TextDecoder: {
              create: () => ({ decodeToString: (u8) => new TextDecoder().decode(u8) }),
            },
          },
        };
      }
      if (spec === '@kit.BasicServicesKit') {
        return { deviceInfo: { sdkApiVersion: 20 } };
      }
      if (spec === '@amber/chat-domain') return domain;
      throw new Error(`Unexpected import: ${spec}`);
    },
    canIUse: () => true,
    setTimeout,
    clearTimeout,
    Uint8Array,
    Map,
    Promise,
    Error,
    Number,
  };

  vm.runInNewContext(transpile(serverPath), host);
  const handle = await host.exports.startSiwcLoopbackCallback('state-xyz', null, 5000);
  assert.equal(listened.length, 1);
  assert.equal(listened[0].address, '127.0.0.1');
  assert.equal(listened[0].port, 0);
  assert.equal(handle.redirectUri, 'http://127.0.0.1:49152/auth/callback');

  // 1) /favicon.ico 应返回 404 并继续监听
  const favClient = makeClient(1);
  connectHandler(favClient);
  favClient.emitMessage('GET /favicon.ico HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n');
  await new Promise((r) => setTimeout(r, 15));
  assert.ok(favClient.sent[0].startsWith('HTTP/1.1 404 Not Found'));
  assert.equal(favClient.isClosed(), true);
  assert.equal(serverClosed, false);

  const stale = makeClient(3);
  connectHandler(stale);
  stale.emitMessage('GET /auth/callback?code=old&state=old HTTP/1.1\r\n\r\n');
  await new Promise(setImmediate);
  assert.ok(stale.sent[0].startsWith('HTTP/1.1 400'));
  assert.equal(serverClosed, false);

  // 2) 分段发送有效回调请求头
  const cbClient = makeClient(2);
  connectHandler(cbClient);
  cbClient.emitMessage('GET /auth/callback?code=code-777');
  cbClient.emitMessage('&state=state-xyz&client_id=oaiapp_abc HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n');

  const result = await handle.waitForCallback();
  assert.deepEqual(JSON.parse(JSON.stringify(result)), { code: 'code-777', issuedClientId: 'oaiapp_abc' });
  assert.ok(cbClient.sent[0].startsWith('HTTP/1.1 200 OK'));
  assert.equal(cbClient.isClosed(), true);
  assert.equal(serverClosed, true);
});

test('API 12 loopback uses the native ephemeral listener and waits for close on cancel or timeout', async () => {
  const file = path.resolve(__dirname, '../../../entry/src/main/ets/platform_impl/ChatGptSiwcLoopbackServer.ets');
  const closed = [];
  const host = { exports: {}, canIUse: () => true, setTimeout, clearTimeout, require: spec => {
    if (spec === '@kit.BasicServicesKit') return { deviceInfo: { sdkApiVersion: 12 } };
    if (spec === '@amber/chat-domain') return domain;
    if (spec === 'libamber_native.so') return { default: {
      startGoogleLoopback: async port => { assert.equal(port, 0); return { port: 45678, handleId: 'local' }; },
      closeGoogleLoopback: async id => { await Promise.resolve(); closed.push(id); },
    } };
    return {};
  } };
  vm.runInNewContext(transpile(file), host);
  const first = await host.exports.startSiwcLoopbackCallback('state', null, 1000);
  assert.equal(first.redirectUri, 'http://127.0.0.1:45678/auth/callback');
  await first.cancel();
  assert.deepEqual(closed, ['local']);
  await assert.rejects(first.waitForCallback(), /取消/);
  const second = await host.exports.startSiwcLoopbackCallback('state', null, 1);
  await assert.rejects(second.waitForCallback(), /超时/);
  assert.deepEqual(closed, ['local', 'local']);
});

test('ProviderEditSession: chatgpt_siwc saves without manual apiKey, enforces official URL/Responses, clears apiKey when direct scope missing, preserves host_id on delete', async () => {
  const editPath = path.resolve(__dirname, '../../../entry/src/main/ets/platform_impl/provider/ProviderEditSession.ets');
  const exportsObj = {};
  const host = {
    exports: exportsObj,
    module: { exports: exportsObj },
    Observed: (cls) => cls,
    require: (spec) => {
      if (spec === '@amber/chat-domain') return domain;
      return {};
    },
    setTimeout,
    clearTimeout,
    Promise,
    Error,
  };
  // Strip ArkTS @Observed decorator for Node vm transpilation
  const raw = fs.readFileSync(editPath, 'utf8').replace(/@Observed\s*/g, '');
  vm.runInNewContext(ts.transpileModule(raw, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText, host);

  const kv = domain.createMemoryKeyValueStore();
  await kv.put(domain.SIWC_HOST_ID_STORAGE_KEY, 'urn:uuid:11111111-2222-4333-8444-555555555555');
  await kv.put(domain.siwcTokenStorageKey('p-siwc'), JSON.stringify({ accessToken: 'at-1' }));
  await kv.put(domain.siwcClientIdStorageKey('p-siwc'), 'oaiapp_keep');

  const initial = domain.makeProviderSettingOpenAIVariant({
    id: 'p-siwc',
    name: 'OpenAI (ChatGPT)',
    brand: 'openai',
    authMode: 'chatgpt_siwc',
    baseUrl: 'https://stale.example/v1',
    useResponseApi: false,
    apiKey: '',
  });
  await domain.saveProviders(kv, [initial]);

  let currentTokens = {
    accessToken: 'at-live',
    refreshToken: 'rt-live',
    idToken: 'id',
    expiresAtMillis: Date.now() + 3600_000,
    issuedClientId: 'oaiapp_keep',
    scopes: ['openid', 'chatgpt.tokens.use.direct'],
    hasDirectScope: true,
    sub: 'sub-1',
    email: 'u@test.com',
    name: 'User',
  };

  const session = new host.exports.ProviderEditSession();
  session.start({
    kvStore: kv,
    loadCodexTokens: async () => null,
    loadGrokTokens: async () => null,
    loadSiwcTokens: async () => currentTokens,
    catalogModel: () => undefined,
    siwcModelDisplayName: (slug) => (slug === 'gpt-5.4' ? 'GPT-5.4' : undefined),
    onProviderApplied: () => {},
    cleanupDeletedGoogleProvider: async () => {},
    cleanupWarning: () => {},
  });
  await kv.put(domain.siwcTokenStorageKey('p-siwc'), JSON.stringify(currentTokens));
  session.applyProvider(initial);
  session.modelsText = 'gpt-5.4';
  assert.equal(await session.save(), true);

  let saved = await domain.loadProviders(kv);
  assert.equal(saved[0].apiKey, '');
  assert.equal(domain.hasUsableAuth(saved[0]), true);
  assert.equal((await kv.get('providers')).includes('at-live'), false);
  assert.equal(saved[0].baseUrl, 'https://api.openai.com/v1');
  assert.equal(saved[0].useResponseApi, true);
  assert.equal(saved[0].models[0].modelId, 'gpt-5.4');
  assert.equal(saved[0].models[0].displayName, 'GPT-5.4');

  // 缺少 direct scope 时，保存后 apiKey 清空以禁用套餐推理
  currentTokens = { ...currentTokens, scopes: ['openid'], hasDirectScope: false };
  await kv.put(domain.siwcTokenStorageKey('p-siwc'), JSON.stringify(currentTokens));
  assert.equal(await session.save(), true);
  saved = await domain.loadProviders(kv);
  assert.equal(saved[0].apiKey, '');

  assert.equal(domain.hasUsableAuth(saved[0]), false);

  // 删除 Provider 时清理 token & provider client_id，绝不删除设备级 ext_agent_host_id
  assert.equal(await session.deleteProvider('p-siwc'), true);
  assert.equal(await kv.get(domain.siwcTokenStorageKey('p-siwc')), null);
  assert.equal(await kv.get(domain.siwcClientIdStorageKey('p-siwc')), null);
  assert.equal(await kv.get(domain.SIWC_HOST_ID_STORAGE_KEY), 'urn:uuid:11111111-2222-4333-8444-555555555555');
});
