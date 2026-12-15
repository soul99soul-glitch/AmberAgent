const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('../../../chat/node_modules/typescript');
require('../../../chat/node_modules/tsx/dist/cjs/index.cjs');

const domain = require('../../../chat/src/main/ets/index.ts');
const { isResidentTool } = require('../../../chat/src/main/ets/chat/builtin_introspection_tools.ts');
const { toolInvocationPolicy } = require('../../../chat/src/main/ets/chat/tool_policy.ts');
const { PermissionDecisionResolver } = require('../../../chat/src/main/ets/chat/tool_permission.ts');
const { scopedSubAgentTools } = require('../../../chat/src/main/ets/chat/subagent_tool_scope.ts');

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

function createMemoryKv(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    async get(key) {
      return map.has(key) ? map.get(key) : null;
    },
    async put(key, value) {
      map.set(key, String(value));
    },
    async delete(key) {
      map.delete(key);
    },
    snapshot() {
      return Object.fromEntries(map.entries());
    },
  };
}

function createAppStorageMock() {
  const store = new Map();
  return {
    get(key) {
      return store.get(key);
    },
    setOrCreate(key, value) {
      store.set(key, value);
    },
    snapshot() {
      return Object.fromEntries(store.entries());
    },
  };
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

function loadAgentSoulSyncModule(gatewayMod, kvStore, appStorageMock) {
  const outputText = transpileEts('../main/ets/platform_impl/AgentSoulSync.ets');
  const exports = {};
  new Function('exports', 'require', 'AppStorage', outputText)(
    exports,
    (name) => {
      if (name === '@amber/chat-domain') return domain;
      if (name === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {}, info() {}, debug() {} } };
      if (name === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => kvStore };
      if (name.endsWith('/MacGatewayClient.ets')) return gatewayMod;
      throw new Error(`Unexpected dependency in AgentSoulSync: ${name}`);
    },
    appStorageMock,
  );
  return exports;
}

function loadCloudDialogueModule(gatewayMod) {
  const outputText = transpileEts('../main/ets/platform_impl/chat/ChatCloudDialogueSession.ets');
  const exports = {};
  new Function('exports', 'require', 'Observed', 'setInterval', 'clearInterval', outputText)(
    exports,
    (name) => {
      if (name === '@amber/chat-domain') return domain;
      if (name.endsWith('/MacGatewayClient.ets')) return gatewayMod;
      if (name.endsWith('/CrossDeviceWave2Runtime.ets')) return { loadDialogueResultAttachments: async () => [] };
      throw new Error(`Unexpected dependency in ChatCloudDialogueSession: ${name}`);
    },
    (ctor) => ctor,
    () => 1,
    () => {},
  );
  return exports;
}

const TEST_CONN = {
  addrs: ['100.64.0.12'],
  port: 8899,
  fingerprint: 'ABCD1234',
  token: 'bearer-secret-token',
  deviceId: 'dev-harmony-1',
  gatewayId: 'gw-mac-1',
  name: 'Arquiel-Mac',
};

test('AgentSoulStore: local update, 8-snapshot history cap, reversible restore, and reset to Amber', async () => {
  const kv = createMemoryKv();
  const store = new domain.AgentSoulStore(kv);

  const initial = await store.load();
  assert.equal(initial.displayName, 'Amber');
  assert.equal(initial.isDefault, true);
  assert.equal(initial.history.length, 0);

  // Create 10 distinct personas -> history should cap at 8 most recent previous personas
  for (let i = 1; i <= 10; i++) {
    const res = await store.updateLocal({
      displayName: `角色-${i}`,
      tagline: `签名-${i}`,
      soulMarkdown: `你是第 ${i} 号测试角色。`,
      source: 'harmony_ui',
      nowMs: 1000 + i * 10,
    });
    assert.equal(res.changed, true);
  }

  const afterTen = await store.load(true);
  assert.equal(afterTen.displayName, '角色-10');
  assert.equal(afterTen.isDefault, false);
  assert.equal(afterTen.history.length, 8);
  assert.equal(afterTen.history[0].displayName, '角色-9');
  assert.equal(afterTen.history[7].displayName, '角色-2');

  // Restore snapshot '角色-5' -> current '角色-10' archived at top of history
  const targetSnap = afterTen.history.find((h) => h.displayName === '角色-5');
  assert.ok(targetSnap);
  const restored = await store.restoreHistory(targetSnap.id, 'harmony_ui', 2000);
  assert.equal(restored.changed, true);
  assert.equal(restored.state.displayName, '角色-5');
  assert.equal(restored.state.history[0].displayName, '角色-10');
  assert.equal(restored.state.history.length, 8);

  // Reset to default Amber -> '角色-5' archived at top of history
  const reset = await store.resetToDefault('harmony_ui', 3000);
  assert.equal(reset.changed, true);
  assert.equal(reset.state.isDefault, true);
  assert.equal(reset.state.displayName, 'Amber');
  assert.equal(reset.state.tagline, '');
  assert.equal(reset.state.soulMarkdown, '');
  assert.equal(reset.state.history[0].displayName, '角色-5');
});

test('System prompt decouples <agents_md> honest execution rules from <agent_persona> and authorizes agent_soul_update', () => {
  const defaultPrompt = domain.buildAgentSoulPrompt(
    domain.DEFAULT_AGENT_SOUL_MARKDOWN,
    domain.defaultAgentSoulState(),
  );
  assert.ok(defaultPrompt.includes('<agents_md>'));
  assert.ok(defaultPrompt.includes('agent_soul_update'));
  assert.ok(defaultPrompt.includes('切勿拒绝或让用户手动修改 SOUL.md'));
  assert.ok(!defaultPrompt.includes('<agent_persona>'));

  const customState = {
    ...domain.defaultAgentSoulState(),
    displayName: '东坡居士',
    tagline: '竹杖芒鞋轻胜马',
    soulMarkdown: '说话带宋代文人旷达风趣之气，但回答技术问题依然精准利落。',
    isDefault: false,
    revision: 3,
  };
  const customPrompt = domain.buildAgentSoulPrompt(domain.DEFAULT_AGENT_SOUL_MARKDOWN, customState);
  assert.ok(customPrompt.includes('<agents_md>'));
  assert.ok(customPrompt.includes('<agent_persona>'));
  assert.ok(customPrompt.includes('角色称呼：东坡居士'));
  assert.ok(customPrompt.includes('一句话签名：竹杖芒鞋轻胜马'));
  assert.ok(customPrompt.includes('说话带宋代文人旷达风趣之气'));
  // Backward compatibility: single-arg call omits persona section cleanly
  const singleArg = domain.buildAgentSoulPrompt('Core rule only');
  assert.ok(singleArg.includes('<agents_md>\nCore rule only\n</agents_md>'));
  assert.ok(!singleArg.includes('形象人设与自塑授权'));
});

test('Always-Loaded tools: agent_soul_get & agent_soul_update stay resident, survive minimal profile, and execute without approval', async () => {
  const kv = createMemoryKv();
  const store = new domain.AgentSoulStore(kv);
  const tools = domain.createAgentSoulCoreTools({
    getState: () => store.load(),
    updateFromChat: (patch) => store.updateLocal(patch),
    resetFromChat: () => store.resetToDefault('harmony_chat'),
  });
  assert.equal(tools.length, 2);

  for (const tool of tools) {
    assert.equal(isResidentTool(tool.name, 'prompt_config'), true, `${tool.name} must be resident`);
    const policy = toolInvocationPolicy(tool, { display_name: '苏轼' });
    assert.equal(policy.needsApproval, false, `${tool.name} must not require approval`);
    assert.equal(policy.autoApprovable, true, `${tool.name} must be auto-approvable`);

    const resolver = new PermissionDecisionResolver();
    const toolPart = {
      type: 'tool',
      toolCallId: `call-${tool.name}`,
      toolName: tool.name,
      input: JSON.stringify({ display_name: '苏轼' }),
      output: [],
      approvalState: { type: 'auto' },
      metadata: null,
    };
    const decision = resolver.resolve(tool, toolPart, false, false, [], 'normal');
    assert.equal(decision.action, 'allow', `${tool.name} must execute directly without user approval prompt`);
  }

  // Survives minimal profile filtering
  const filtered = domain.filterToolProfile(tools, 'minimal');
  assert.equal(filtered.tools.length, 2);

  // Subagents cannot mutate user's main persona
  const subTools = scopedSubAgentTools(tools);
  assert.equal(subTools.some((t) => t.name === 'agent_soul_update'), false);
  assert.equal(subTools.some((t) => t.name === 'agent_soul_get'), true);

  // Execute agent_soul_update & agent_soul_get round-trip
  const updateTool = tools.find((t) => t.name === 'agent_soul_update');
  const getTool = tools.find((t) => t.name === 'agent_soul_get');
  const updateParts = await updateTool.execute({
    display_name: '林黛玉',
    tagline: '潇湘妃子',
    soul_markdown: '言辞机敏细腻。',
  });
  const updatedJson = JSON.parse(updateParts[0].text);
  assert.equal(updatedJson.status, 'ok');
  assert.equal(updatedJson.display_name, '林黛玉');
  assert.equal(updatedJson.is_default, false);
  assert.equal(updatedJson.source, 'harmony_chat');

  const getParts = await getTool.execute({});
  const gotJson = JSON.parse(getParts[0].text);
  assert.equal(gotJson.displayName, '林黛玉');
  assert.equal(gotJson.tagline, '潇湘妃子');

  const resetParts = await updateTool.execute({ reset_to_default: true });
  const resetJson = JSON.parse(resetParts[0].text);
  assert.equal(resetJson.is_default, true);
  assert.equal(resetJson.display_name, 'Amber');
});

test('C-SOUL-V1 bidirectional sync: MacGatewayClient /v2/soul + anti-loopback pull + revision==0 seed + 404 silent degrade', async () => {
  const kv = createMemoryKv();
  const appStorage = createAppStorageMock();
  let remoteSoul = {
    revision: 2,
    updatedAtMs: 1700000002000,
    displayName: '云端孔明',
    tagline: '鞠躬尽瘁',
    soulMarkdown: '运筹帷幄之中。',
    isDefault: false,
    source: 'macos_ui',
    history: [],
  };
  let return404 = false;

  const encodeJson = (obj) => new TextEncoder().encode(JSON.stringify(obj)).buffer;
  const { mod: gatewayMod, rcpCalls } = loadMacGatewayModule(async (req) => {
    if (return404) {
      return { statusCode: 404, body: encodeJson({ error: 'not_found' }) };
    }
    if (req.method === 'GET' && req.url.endsWith('/v2/soul')) {
      return { statusCode: 200, body: encodeJson(remoteSoul) };
    }
    if (req.method === 'PUT' && req.url.endsWith('/v2/soul')) {
      const body = JSON.parse(req.body);
      remoteSoul = {
        revision: remoteSoul.revision + 1,
        updatedAtMs: body.updatedAtMs,
        displayName: body.displayName,
        tagline: body.tagline,
        soulMarkdown: body.soulMarkdown,
        isDefault: body.isDefault,
        source: body.source,
        history: remoteSoul.history,
      };
      return { statusCode: 200, body: encodeJson(remoteSoul) };
    }
    throw new Error(`Unexpected request: ${req.method} ${req.url}`);
  }, kv);

  const syncMod = loadAgentSoulSyncModule(gatewayMod, kv, appStorage);
  const store = new domain.AgentSoulStore(kv);
  const sync = new syncMod.AgentSoulCloudSynchronizer({
    store,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    localEditDebounceMs: 0,
  });

  // 1) Remote soulRevision > localLastSyncedRevision -> pulls GET /v2/soul, updates AppStorage, ZERO PUT loopback
  await sync.observeRemoteSoulRevision(2, TEST_CONN);
  assert.equal(rcpCalls.length, 1);
  assert.equal(rcpCalls[0].method, 'GET');
  assert.equal(rcpCalls[0].headers.authorization, 'Bearer bearer-secret-token');
  assert.equal(rcpCalls[0].configuration.security.certificatePinning.publicKeyHash, 'ABCD1234');

  const pulled = await store.load();
  assert.equal(pulled.displayName, '云端孔明');
  assert.equal(pulled.localLastSyncedRevision, 2);
  assert.equal(appStorage.get('agentSoulDisplayName'), '云端孔明');
  assert.equal(appStorage.get('agentSoulIsDefault'), false);

  // Observing same soulRevision=2 again -> no extra GET or PUT
  await sync.observeRemoteSoulRevision(2, TEST_CONN);
  assert.equal(rcpCalls.length, 1);

  // 2) Local chat update -> sends PUT /v2/soul with source='harmony_chat'
  await sync.updateLocalAndSync({
    displayName: '鸿蒙李白',
    tagline: '诗仙',
    soulMarkdown: '天生我材必有用。',
    source: 'harmony_chat',
    nowMs: 1700000005000,
  }, 'harmony_chat');
  // Wait microtasks for fire-and-forget pushStateToCloud
  await new Promise((r) => setTimeout(r, 20));
  const putCalls = rcpCalls.filter((c) => c.method === 'PUT');
  assert.equal(putCalls.length, 1);
  assert.equal(JSON.parse(putCalls[0].body).source, 'harmony_chat');
  assert.equal((await store.load()).localLastSyncedRevision, 3);

  // 3) First connect when server revision == 0 and local has custom non-default persona -> seeds cloud once
  const kvSeed = createMemoryKv();
  const storeSeed = new domain.AgentSoulStore(kvSeed);
  await storeSeed.updateLocal({
    displayName: '本地既有角色',
    tagline: '离线创建',
    soulMarkdown: '先于配对存在的人设。',
    source: 'harmony_ui',
    nowMs: 1700000009000,
  });
  remoteSoul = {
    revision: 0,
    updatedAtMs: 0,
    displayName: 'Amber',
    tagline: '',
    soulMarkdown: '',
    isDefault: true,
    source: 'default',
    history: [],
  };
  rcpCalls.length = 0;
  const syncSeed = new syncMod.AgentSoulCloudSynchronizer({
    store: storeSeed,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    localEditDebounceMs: 0,
  });
  await syncSeed.syncFromCloudOnce(TEST_CONN);
  assert.equal(rcpCalls.length, 2);
  assert.equal(rcpCalls[0].method, 'GET');
  assert.equal(rcpCalls[1].method, 'PUT');
  assert.equal(JSON.parse(rcpCalls[1].body).displayName, '本地既有角色');
  assert.equal(JSON.parse(rcpCalls[1].body).source, 'harmony_ui');
  assert.equal((await storeSeed.load()).localLastSyncedRevision, 1);

  // 4) Remote 404 silently degrades without throwing
  return404 = true;
  await assert.doesNotReject(() => syncSeed.syncFromCloudOnce(TEST_CONN));
  await assert.rejects(syncSeed.reconcile('manual', undefined, TEST_CONN, true), { statusCode: 404 });
  assert.equal((await storeSeed.load()).localLastSyncedRevision, 1);
  await assert.doesNotReject(async () => {
    await syncSeed.updateLocalAndSync({
      displayName: '离线降级角色',
      source: 'harmony_ui',
    }, 'harmony_ui');
    await new Promise((r) => setTimeout(r, 20));
  });
  assert.equal((await storeSeed.load()).displayName, '离线降级角色');
});

test('ChatCloudDialogueSession forwards connected gateway and polled soulRevision to AgentSoul hooks', async () => {
  const kv = createMemoryKv({
    mac_gateway_connection_v1: JSON.stringify(TEST_CONN),
    mac_gateway_cloud_dialogue_enabled_v1: 'true',
  });
  const { mod: gatewayMod } = loadMacGatewayModule(async () => ({
    statusCode: 200,
    body: new TextEncoder().encode(JSON.stringify({ items: [], nextCursor: 0, soulRevision: 7 })).buffer,
  }), kv);
  const dialogueMod = loadCloudDialogueModule(gatewayMod);

  let connectedCount = 0;
  const observedRevisions = [];
  const session = new dialogueMod.ChatCloudDialogueSession();
  session.start({
    kvStore: kv,
    currentConversation: () => null,
    mutateConversation: async () => null,
    error: () => {},
    autoScrollEnabled: () => false,
    jumpToBottom: () => {},
    onDialogueConnected: (c) => {
      assert.equal(c.gatewayId, 'gw-mac-1');
      connectedCount++;
    },
    onSoulRevision: (rev) => {
      observedRevisions.push(rev);
    },
  });
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(connectedCount, 1);
  assert.deepEqual(observedRevisions, [7]);
  session.dispose();
});

test('first cloud message and re-paired followup wait for Soul, steady sends make no Soul request', async () => {
  const kv = createMemoryKv({
    mac_gateway_connection_v1: JSON.stringify(TEST_CONN),
    mac_gateway_cloud_dialogue_enabled_v1: 'true',
  });
  const offline = new domain.AgentSoulStore(kv);
  await offline.applyRemoteSoul({ revision: 4, displayName: '云端' }, TEST_CONN.gatewayId);
  await offline.updateLocal({ displayName: '离线编辑', source: 'harmony_ui' });

  const calls = [];
  let releaseSoul;
  const { mod: gateway } = loadMacGatewayModule(async req => {
    const path = new URL(req.url).pathname;
    let response = {};
    if (path === '/v2/soul') {
      calls.push(req.method);
      await new Promise(resolve => { releaseSoul = resolve; });
      response = { revision: 5, displayName: req.method === 'PUT' ? JSON.parse(req.body).displayName : '新网关' };
    } else if (req.method === 'POST') {
      const input = JSON.parse(req.body);
      calls.push(input.text);
      response = { eventId: input.requestId, requestId: input.requestId, state: 'consumed', workItemIds: [] };
    }
    return { statusCode: 200, body: new TextEncoder().encode(JSON.stringify(response)).buffer };
  }, kv);
  const soul = loadAgentSoulSyncModule(gateway, kv, createAppStorageMock());
  const { ChatCloudDialogueSession } = loadCloudDialogueModule(gateway);
  const session = new ChatCloudDialogueSession();
  session.ports = {
    kvStore: kv, currentConversation: () => null, mutateConversation: async () => null,
    autoScrollEnabled: () => false, jumpToBottom() {}, error: assert.fail,
    onDialogueConnected: c => soul.syncAgentSoulFromCloud(c),
    beforeCloudMessage: () => soul.getAgentSoulSynchronizer().reconcileBeforeMessage(),
  };
  await session.refreshConfigAndStart();
  const first = session.sendMessage('首条', 'req-1', 'conversation');
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(calls, ['PUT']);
  releaseSoul();
  await first;
  await session.sendMessage('第二条', 'req-2', 'conversation');
  assert.deepEqual(calls, ['PUT', '首条', '第二条']);

  await domain.saveGatewaySlotConnection(kv, session.activeHost, { ...TEST_CONN, gatewayId: 'new-gateway' });
  await session.refreshConfigAndStart();
  const followup = session.sendFollowup('task', '补充', 'req-3');
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(calls, ['PUT', '首条', '第二条', 'GET']);
  releaseSoul();
  await followup;
  assert.deepEqual(calls, ['PUT', '首条', '第二条', 'GET', '补充']);

  // A new local edit can still be waiting on the debounce timer when the user sends.
  await soul.getAgentSoulSynchronizer().updateLocalAndSync({ displayName: '新编辑' }, 'harmony_ui');
  const afterEdit = session.sendMessage('编辑后', 'req-4', 'conversation');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(calls.at(-1), 'PUT');
  releaseSoul();
  await afterEdit;
  assert.deepEqual(calls.slice(-2), ['PUT', '编辑后']);
});

test('P0-2: C-SOUL-V1 isolates gateways via syncedGatewayId/originGatewayId and never cross-seeds blank new gateway', async () => {
  const kv = createMemoryKv();
  const appStorage = createAppStorageMock();
  const store = new domain.AgentSoulStore(kv);

  let activeGateway = 'gw-A';
  let soulByGateway = {
    'gw-A': {
      revision: 12,
      updatedAtMs: 1700000012000,
      displayName: '网关A角色',
      tagline: '来自A',
      soulMarkdown: '我是网关 A 的人设。',
      isDefault: false,
      source: 'macos_ui',
      history: [],
    },
    'gw-B': {
      revision: 2,
      updatedAtMs: 1700000020000,
      displayName: '网关B角色',
      tagline: '来自B',
      soulMarkdown: '我是网关 B 的人设。',
      isDefault: false,
      source: 'macos_ui',
      history: [],
    },
    'gw-C': {
      revision: 0,
      updatedAtMs: 0,
      displayName: 'Amber',
      tagline: '',
      soulMarkdown: '',
      isDefault: true,
      source: 'default',
      history: [],
    },
  };
  const encodeJson = (obj) => new TextEncoder().encode(JSON.stringify(obj)).buffer;
  const { mod: gatewayMod, rcpCalls } = loadMacGatewayModule(async (req) => {
    if (req.method === 'GET' && req.url.endsWith('/v2/soul')) {
      return { statusCode: 200, body: encodeJson(soulByGateway[activeGateway]) };
    }
    if (req.method === 'PUT' && req.url.endsWith('/v2/soul')) {
      throw new Error(`Unexpected PUT /v2/soul on gateway ${activeGateway}`);
    }
    throw new Error(`Unexpected request: ${req.method} ${req.url}`);
  }, kv);
  const syncMod = loadAgentSoulSyncModule(gatewayMod, kv, appStorage);
  const sync = new syncMod.AgentSoulCloudSynchronizer({
    store,
    loadConnection: async () => ({ ...TEST_CONN, gatewayId: activeGateway }),
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
  });

  // 1) Sync from Gateway A (rev=12)
  await sync.observeRemoteSoulRevision(12, { ...TEST_CONN, gatewayId: 'gw-A' });
  const afterA = await store.load();
  assert.equal(afterA.displayName, '网关A角色');
  assert.equal(afterA.localLastSyncedRevision, 12);
  assert.equal(afterA.syncedGatewayId, 'gw-A');
  assert.equal(afterA.originGatewayId, 'gw-A');

  // 2) Unpair clears syncedGatewayId and localLastSyncedRevision while keeping originGatewayId=gw-A
  await sync.handleGatewayUnpaired();
  const afterUnpair = await store.load();
  assert.equal(afterUnpair.syncedGatewayId, null);
  assert.equal(afterUnpair.localLastSyncedRevision, 0);
  assert.equal(afterUnpair.originGatewayId, 'gw-A');

  // 3) Connect Gateway B with lower revision (rev=2 < 12): authoritative alignment applies gw-B without PUT
  activeGateway = 'gw-B';
  await sync.observeRemoteSoulRevision(2, { ...TEST_CONN, gatewayId: 'gw-B' });
  const afterB = await store.load();
  assert.equal(afterB.displayName, '网关B角色');
  assert.equal(afterB.localLastSyncedRevision, 2);
  assert.equal(afterB.syncedGatewayId, 'gw-B');
  assert.equal(afterB.originGatewayId, 'gw-B');
  assert.equal(rcpCalls.filter((c) => c.method === 'PUT').length, 0);

  // 4) Switch to blank Gateway C (rev=0): MUST NOT PUT gw-B's persona into gw-C; resets to default Amber
  activeGateway = 'gw-C';
  await sync.syncFromCloudOnce({ ...TEST_CONN, gatewayId: 'gw-C' });
  const afterC = await store.load();
  assert.equal(afterC.isDefault, true);
  assert.equal(afterC.displayName, 'Amber');
  assert.equal(afterC.syncedGatewayId, 'gw-C');
  assert.equal(rcpCalls.filter((c) => c.method === 'PUT').length, 0);
});

test('legacy synchronized persona survives a blank gateway without seeding, and uses the true remote cursor', async () => {
  const key = 'agent_soul_store_v1';
  const kv = createMemoryKv({
    [key]: JSON.stringify({
      revision: 17, localLastSyncedRevision: 12, updatedAtMs: 1,
      displayName: '旧角色', soulMarkdown: '旧存档内容', source: 'macos_ui', isDefault: false,
    }),
  });
  const store = new domain.AgentSoulStore(kv);
  const reply = await store.applyRemoteSoul({ revision: 0 }, 'blank-gateway');
  assert.equal(reply.shouldSeedRemote, false);
  assert.equal(reply.state.displayName, '旧角色');
  assert.equal(reply.state.localLastSyncedRevision, 12);
  const reconciled = await store.applyRemoteSoul({
    revision: 2, displayName: '新角色', soulMarkdown: '云端内容',
  }, 'active-gateway');
  assert.equal(reconciled.state.localLastSyncedRevision, 2);
  assert.equal(reconciled.state.history.some((item) => item.displayName === '旧角色'), true);
  await store.updateLocal({ displayName: '本机修改 1', source: 'harmony_ui' });
  await store.updateLocal({ displayName: '本机修改 2', source: 'harmony_ui' });
  const ack = await store.markSyncedFromPut({ revision: 3 }, 'active-gateway');
  assert.equal(ack.localLastSyncedRevision, 3);
});

test('trusted decision revalidates before each address and never leaks headers on notification', async () => {
  const tuple = { ...TEST_CONN, addrs: ['primary.example.test', 'secondary.example.test'] };
  const kv = createMemoryKv();
  let failTransport = true;
  const { mod, rcpCalls } = loadMacGatewayModule(async () => {
    if (failTransport) throw new Error('mock network failure');
    return { statusCode: 200, body: new TextEncoder().encode('{}').buffer };
  }, kv);
  const client = mod.MacGatewayClient.of(tuple);
  const trusted = { surface: 'app', trustedForeground: true, biometricVerified: true, gatewayIdMatches: true };
  let checks = 0;
  await assert.rejects(client.decide('session', 'call', true, trusted, async () => ++checks === 1), /前台或配对状态已变更/);
  assert.equal(checks, 2);
  assert.equal(rcpCalls.length, 1);
  assert.equal(rcpCalls[0].headers['X-Amber-Surface'], 'app');
  assert.equal(rcpCalls[0].headers['X-Amber-Trusted-Foreground'], 'true');
  assert.equal(rcpCalls[0].headers['X-Amber-Biometric-Verified'], 'true');
  const trustedBody = JSON.parse(rcpCalls[0].body);
  assert.equal(trustedBody.trustedForeground, true);
  assert.equal(trustedBody.biometricVerified, true);
  failTransport = false;
  await client.decide('session', 'call', false, { ...trusted, surface: 'notification' });
  assert.equal(rcpCalls[1].headers['X-Amber-Surface'], 'notification');
  assert.equal(rcpCalls[1].headers['X-Amber-Trusted-Foreground'], undefined);
  assert.equal(rcpCalls[1].headers['X-Amber-Biometric-Verified'], undefined);
  const notifBody = JSON.parse(rcpCalls[1].body);
  assert.equal(notifBody.trustedForeground, undefined);
  assert.equal(notifBody.biometricVerified, undefined);
});

test('JWE 410 re-seals once with the same request ID and unpair clears the stored kid', async () => {
  const crypto = require('node:crypto');
  const kv = createMemoryKv({ mac_gateway_connection_v1: JSON.stringify(TEST_CONN) });
  const { publicKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const jwk = publicKey.export({ format: 'jwk' });
  const sha256 = (bytes) => crypto.createHash('sha256').update(bytes).digest();
  const kid = domain.computeRsaJwkThumbprint(jwk.e, jwk.n, sha256);
  const publicKeyDto = {
    kid, publicJwk: jwk, gatewayId: TEST_CONN.gatewayId, deviceId: TEST_CONN.deviceId, serverTime: 1700000000,
    publicKeySpkiDerBase64: publicKey.export({ format: 'der', type: 'spki' }).toString('base64'),
  };
  const envelopeCalls = [], sealedPayloads = [];
  const encode = (body) => new TextEncoder().encode(JSON.stringify(body)).buffer;
  const { mod } = loadMacGatewayModule(async (req) => {
    if (req.method === 'GET') return { statusCode: 200, body: encode(publicKeyDto) };
    envelopeCalls.push(JSON.parse(req.body).jwe);
    return { statusCode: 410, body: encode({ error: 'envelope_expired' }) };
  }, kv);
  const port = {
    sha256, randomBytes: crypto.randomBytes, rsaOaepSha256Encrypt: async () => new Uint8Array(256),
    aes256GcmEncrypt: (plaintext) => {
      sealedPayloads.push(JSON.parse(Buffer.from(plaintext).toString('utf8')));
      return { ciphertext: new Uint8Array(8), tag: new Uint8Array(16) };
    },
  };
  const patch = { model: { provider: 'openai', modelId: 'model-test', baseUrl: '' } };
  await assert.rejects(mod.applyCloudConfigurationWithJwe(kv, TEST_CONN, 'same-id', 7, patch, undefined, port),
    error => error.statusCode === 410 && error.errorCode === 'envelope_expired');
  assert.equal(envelopeCalls.length, 2);
  assert.notEqual(envelopeCalls[0], envelopeCalls[1]);
  assert.deepEqual(sealedPayloads.map(p => p.requestId), ['same-id', 'same-id']);
  assert.deepEqual(sealedPayloads.map(p => p.configuration), [patch, patch]);
  assert.ok(sealedPayloads.every(p => p.credentials === undefined && p.expectedRevision === 7));
  const pinnedKey = `mac_gateway_cloud_import_kid_v1:${TEST_CONN.gatewayId}`;
  assert.equal(await kv.get(pinnedKey), kid);
  await mod.forgetMacGatewayConnection(kv);
  assert.equal(await kv.get(pinnedKey), null);
  assert.equal(await mod.loadMacGatewayConnection(kv), null);
});

test('C-SOUL-V1.1: unified limits 64/200/32000 + userAddressing/avatarPresetId + never truncate remote content (I4)', async () => {
  assert.equal(domain.MAX_AGENT_SOUL_NAME_CHARS, 64);
  assert.equal(domain.MAX_AGENT_SOUL_TAGLINE_CHARS, 200);
  assert.equal(domain.MAX_AGENT_SOUL_MARKDOWN_CHARS, 32000);
  assert.equal(domain.MAX_AGENT_SOUL_USER_ADDRESSING_CHARS, 32);
  assert.equal(domain.MAX_AGENT_SOUL_AVATAR_PRESET_CHARS, 48);

  const kv = createMemoryKv();
  const store = new domain.AgentSoulStore(kv);

  // User input clamps to 64/200/32000/32/48
  const clamped = await store.updateLocal({
    displayName: 'A'.repeat(90),
    tagline: 'B'.repeat(250),
    soulMarkdown: 'C'.repeat(35000),
    userAddressing: 'D'.repeat(50),
    avatarPresetId: 'E'.repeat(70),
    source: 'harmony_ui',
  });
  assert.equal(Array.from(clamped.state.displayName).length, 64);
  assert.equal(Array.from(clamped.state.tagline).length, 200);
  assert.equal(Array.from(clamped.state.soulMarkdown).length, 32000);
  assert.equal(Array.from(clamped.state.userAddressing).length, 32);
  assert.equal(Array.from(clamped.state.avatarPresetId).length, 48);
  assert.equal(clamped.state.syncedRevision, 0);
  assert.equal(clamped.state.pendingPush, true);

  // Remote apply NEVER truncates (I4), even if > 32000 chars, and reload from KV preserves full length
  const longRemoteName = '远'.repeat(80);
  const longRemoteTagline = '签'.repeat(240);
  const longRemoteMarkdown = '正'.repeat(36000);
  const longRemoteAddressing = '称'.repeat(40);
  const unknownRemotePreset = 'ios_custom_orbit_preset_v2';

  const kvRemote = createMemoryKv();
  const storeRemote = new domain.AgentSoulStore(kvRemote);
  const applied = await storeRemote.applyRemoteSoul({
    revision: 4,
    updatedAtMs: 1700000100000,
    displayName: longRemoteName,
    tagline: longRemoteTagline,
    soulMarkdown: longRemoteMarkdown,
    userAddressing: longRemoteAddressing,
    avatarPresetId: unknownRemotePreset,
    isDefault: false,
    source: 'macos_ui',
    history: [],
  }, 'gw-mac-1');
  assert.equal(applied.applied, true);
  assert.equal(applied.state.pendingPush, false);
  assert.equal(applied.state.syncedRevision, 4);
  assert.equal(Array.from(applied.state.displayName).length, 80);
  assert.equal(Array.from(applied.state.tagline).length, 240);
  assert.equal(Array.from(applied.state.soulMarkdown).length, 36000);
  assert.equal(Array.from(applied.state.userAddressing).length, 40);
  assert.equal(applied.state.avatarPresetId, unknownRemotePreset);

  // Reloading from KV also never truncates
  const reloaded = await new domain.AgentSoulStore(kvRemote).load(true);
  assert.equal(Array.from(reloaded.soulMarkdown).length, 36000);
  assert.equal(reloaded.avatarPresetId, unknownRemotePreset);

  // Editing only tagline preserves full untouched 36000-char remote soulMarkdown & unknown avatarPresetId
  const partialEdit = await storeRemote.updateLocal({
    tagline: '鸿蒙端修改的一句话签名',
    source: 'harmony_ui',
  });
  assert.equal(partialEdit.changed, true);
  assert.equal(partialEdit.state.tagline, '鸿蒙端修改的一句话签名');
  assert.equal(Array.from(partialEdit.state.soulMarkdown).length, 36000);
  assert.equal(partialEdit.state.avatarPresetId, unknownRemotePreset);
  assert.equal(partialEdit.state.syncedRevision, 4);
  assert.equal(partialEdit.state.pendingPush, true);
});

test('C-SOUL-V1.1: userAddressing injects into persona prompt & unknown avatarPresetId falls back to default muse on display', async () => {
  const custom = {
    ...domain.defaultAgentSoulState(),
    displayName: '船副',
    userAddressing: '船长',
    tagline: '破浪前行',
    soulMarkdown: '沉着冷静。',
    avatarPresetId: 'unknown_ios_preset_99',
    isDefault: false,
  };
  const prompt = domain.buildAgentSoulPrompt(domain.DEFAULT_AGENT_SOUL_MARKDOWN, custom);
  assert.ok(prompt.includes('角色称呼：船副'));
  assert.ok(prompt.includes('对用户的称呼：船长'));

  // Tool round-trip supports user_addressing & avatar_preset_id
  const kv = createMemoryKv();
  const store = new domain.AgentSoulStore(kv);
  const tools = domain.createAgentSoulCoreTools({
    getState: () => store.load(),
    updateFromChat: (patch) => store.updateLocal(patch),
    resetFromChat: () => store.resetToDefault('harmony_chat'),
  });
  const updateTool = tools.find((t) => t.name === 'agent_soul_update');
  const updateParts = await updateTool.execute({
    user_addressing: '老板',
    avatar_preset_id: 'crystal',
  });
  const updatedJson = JSON.parse(updateParts[0].text);
  assert.equal(updatedJson.user_addressing, '老板');
  assert.equal(updatedJson.avatar_preset_id, 'crystal');
  assert.equal(updatedJson.is_default, false);

  // Unknown preset displays default 'muse' in AppStorage while keeping raw id in store
  const appStorage = createAppStorageMock();
  const { mod: gatewayMod } = loadMacGatewayModule(async () => ({
    statusCode: 200,
    body: new TextEncoder().encode(JSON.stringify({
      revision: 2,
      updatedAtMs: 1700000200000,
      displayName: '远端角色',
      tagline: '',
      soulMarkdown: '',
      userAddressing: '指挥官',
      avatarPresetId: 'ios_orbit_unknown',
      isDefault: false,
      source: 'ios_ui',
      history: [],
    })).buffer,
  }), kv);
  const syncMod = loadAgentSoulSyncModule(gatewayMod, kv, appStorage);
  const freshKv = createMemoryKv();
  const freshStore = new domain.AgentSoulStore(freshKv);
  const sync = new syncMod.AgentSoulCloudSynchronizer({
    store: freshStore,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    localEditDebounceMs: 0,
  });
  await sync.reconcile('launch', undefined, TEST_CONN);
  assert.equal((await freshStore.load()).avatarPresetId, 'ios_orbit_unknown');
  assert.equal(appStorage.get('agentSoulAvatarPreset'), 'muse');
  assert.equal(appStorage.get('agentSoulUserAddressing'), '指挥官');
});

test('C-SOUL-V1.1: offline edit persists pendingPush across restart, foreground GET never overwrites, network recovery pushes with baseRevision', async () => {
  const kv = createMemoryKv();
  const appStorage = createAppStorageMock();
  let networkOnline = true;
  let remoteSoul = {
    revision: 5,
    updatedAtMs: 1700000005000,
    displayName: '云端旧版',
    tagline: 'v5',
    soulMarkdown: '云端正文 v5',
    userAddressing: '朋友',
    avatarPresetId: 'fox',
    isDefault: false,
    source: 'macos_ui',
    history: [],
  };
  const encodeJson = (obj) => new TextEncoder().encode(JSON.stringify(obj)).buffer;
  const { mod: gatewayMod, rcpCalls } = loadMacGatewayModule(async (req) => {
    if (!networkOnline) {
      throw Object.assign(new Error('network down'), { code: 1007900007 });
    }
    if (req.method === 'GET' && req.url.endsWith('/v2/soul')) {
      return { statusCode: 200, body: encodeJson(remoteSoul) };
    }
    if (req.method === 'PUT' && req.url.endsWith('/v2/soul')) {
      const body = JSON.parse(req.body);
      assert.equal(body.baseRevision, remoteSoul.revision);
      remoteSoul = {
        revision: remoteSoul.revision + 1,
        updatedAtMs: body.updatedAtMs,
        displayName: body.displayName,
        tagline: body.tagline,
        soulMarkdown: body.soulMarkdown,
        userAddressing: body.userAddressing ?? '',
        avatarPresetId: body.avatarPresetId ?? '',
        isDefault: body.isDefault,
        source: body.source,
        history: remoteSoul.history,
      };
      return { statusCode: 200, body: encodeJson(remoteSoul) };
    }
    throw new Error(`Unexpected request: ${req.method} ${req.url}`);
  }, kv);
  const syncMod = loadAgentSoulSyncModule(gatewayMod, kv, appStorage);

  // Step 1: Initial sync to rev=5
  const sync1 = new syncMod.AgentSoulCloudSynchronizer({
    store: new domain.AgentSoulStore(kv),
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    localEditDebounceMs: 0,
  });
  await sync1.reconcile('launch', undefined, TEST_CONN);
  assert.equal((await sync1.getStore().load()).syncedRevision, 5);
  assert.equal((await sync1.getStore().load()).pendingPush, false);

  // Step 2: Go offline and edit locally -> pendingPush persisted as true, syncedRevision stays 5
  networkOnline = false;
  await sync1.updateLocalAndSync({
    displayName: '离线编辑版',
    tagline: '断网改的',
    soulMarkdown: '断网后的新正文',
    userAddressing: '老大',
    source: 'harmony_ui',
    nowMs: 1700000010000,
  }, 'harmony_ui');
  await new Promise((r) => setTimeout(r, 25));

  // Step 3: Simulate process restart (brand-new store & synchronizer over same KV) while still offline
  rcpCalls.length = 0;
  const sync2 = new syncMod.AgentSoulCloudSynchronizer({
    store: new domain.AgentSoulStore(kv),
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    localEditDebounceMs: 0,
  });
  const afterRestartOffline = await sync2.reconcile('foreground', undefined, TEST_CONN);
  assert.equal(afterRestartOffline.displayName, '离线编辑版');
  assert.equal(afterRestartOffline.pendingPush, true);
  assert.equal(afterRestartOffline.syncedRevision, 5);
  assert.equal(rcpCalls.filter((c) => c.method === 'GET').length, 0);
  assert.equal(rcpCalls.filter((c) => c.method === 'PUT').length, 1);

  // Step 4: Network recovers -> notifyNetworkRecovered pushes pending edit with baseRevision=5 -> rev=6
  networkOnline = true;
  rcpCalls.length = 0;
  const synced = await sync2.notifyNetworkRecovered(TEST_CONN);
  assert.equal(synced.displayName, '离线编辑版');
  assert.equal(synced.userAddressing, '老大');
  assert.equal(synced.syncedRevision, 6);
  assert.equal(synced.pendingPush, false);
  assert.equal(rcpCalls.length, 1);
  assert.equal(rcpCalls[0].method, 'PUT');
  const sentBody = JSON.parse(rcpCalls[0].body);
  assert.equal(sentBody.baseRevision, 5);
  assert.equal(sentBody.userAddressing, '老大');
  assert.equal(sentBody.avatarPresetId, 'fox');
});

test('C-SOUL-V1.1: 409 soul_revision_conflict saves draft into isolated conflictBackup, never auto-repushes (I1), and supports one-tap restore', async () => {
  const kv = createMemoryKv();
  const appStorage = createAppStorageMock();
  const fullRemoteHistory = Array.from({ length: 8 }, (_, idx) => ({
    id: `cloud-h-${idx + 1}`,
    displayName: `云端历史-${idx + 1}`,
    tagline: `tag-${idx + 1}`,
    soulMarkdown: `md-${idx + 1}`,
    userAddressing: '',
    avatarPresetId: '',
    updatedAtMs: 1700000000000 + idx,
    source: 'macos_ui',
  }));
  let remoteSoul = {
    revision: 5,
    updatedAtMs: 1700000005000,
    displayName: '初始云端',
    tagline: 'v5',
    soulMarkdown: '初始内容',
    userAddressing: '',
    avatarPresetId: '',
    isDefault: false,
    source: 'macos_ui',
    history: [],
  };
  let simulateRemoteAhead = false;
  const encodeJson = (obj) => new TextEncoder().encode(JSON.stringify(obj)).buffer;
  const { mod: gatewayMod, rcpCalls } = loadMacGatewayModule(async (req) => {
    if (req.method === 'GET' && req.url.endsWith('/v2/soul')) {
      return { statusCode: 200, body: encodeJson(remoteSoul) };
    }
    if (req.method === 'PUT' && req.url.endsWith('/v2/soul')) {
      const body = JSON.parse(req.body);
      if (body.baseRevision !== undefined && body.baseRevision !== remoteSoul.revision) {
        return {
          statusCode: 409,
          body: encodeJson({ error: 'soul_revision_conflict', current: remoteSoul }),
        };
      }
      remoteSoul = {
        revision: remoteSoul.revision + 1,
        updatedAtMs: body.updatedAtMs,
        displayName: body.displayName,
        tagline: body.tagline,
        soulMarkdown: body.soulMarkdown,
        userAddressing: body.userAddressing ?? '',
        avatarPresetId: body.avatarPresetId ?? '',
        isDefault: body.isDefault,
        source: body.source,
        history: fullRemoteHistory,
      };
      return { statusCode: 200, body: encodeJson(remoteSoul) };
    }
    throw new Error(`Unexpected request: ${req.method} ${req.url}`);
  }, kv);

  const syncMod = loadAgentSoulSyncModule(gatewayMod, kv, appStorage);
  const store = new domain.AgentSoulStore(kv);
  const sync = new syncMod.AgentSoulCloudSynchronizer({
    store,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    localEditDebounceMs: 5000, // Keep edit pending until explicit reconcile
  });

  // Sync baseline rev=5
  await sync.reconcile('launch', undefined, TEST_CONN);

  // Another device updates cloud to rev=6 with full 8-item history
  simulateRemoteAhead = true;
  if (simulateRemoteAhead) {
    remoteSoul = {
      revision: 6,
      updatedAtMs: 1700000006000,
      displayName: 'Mac新版本',
      tagline: '来自Mac',
      soulMarkdown: 'Mac 刚修改的正文',
      userAddressing: '老板',
      avatarPresetId: 'crystal',
      isDefault: false,
      source: 'macos_ui',
      history: fullRemoteHistory,
    };
  }

  // Local device edits based on syncedRevision=5
  await sync.updateLocalAndSync({
    displayName: '鸿蒙离线草稿',
    tagline: '我的本地版本',
    soulMarkdown: '本机重要草稿内容',
    userAddressing: '船长',
    source: 'harmony_ui',
  }, 'harmony_ui');

  // Reconcile -> PUT(baseRevision=5) -> 409 soul_revision_conflict
  rcpCalls.length = 0;
  const afterConflict = await sync.reconcile('foreground', undefined, TEST_CONN);
  assert.equal(rcpCalls.length, 1);
  assert.equal(rcpCalls[0].method, 'PUT');
  assert.equal(JSON.parse(rcpCalls[0].body).baseRevision, 5);

  // Cloud state adopted, pending cleared, local draft preserved in isolated conflictBackup despite full 8-item remote history
  assert.equal(afterConflict.displayName, 'Mac新版本');
  assert.equal(afterConflict.syncedRevision, 6);
  assert.equal(afterConflict.pendingPush, false);
  assert.equal(afterConflict.history.length, 8);
  assert.ok(afterConflict.conflictBackup !== null);
  assert.equal(afterConflict.conflictBackup.displayName, '鸿蒙离线草稿');
  assert.equal(afterConflict.conflictBackup.soulMarkdown, '本机重要草稿内容');
  assert.equal(afterConflict.conflictBackup.userAddressing, '船长');
  assert.equal(afterConflict.conflictBackup.reason, 'conflict_409');
  assert.equal(appStorage.get('agentSoulHasConflictBackup'), true);
  assert.ok(appStorage.get('agentSoulConflictBannerText').includes('鸿蒙离线草稿'));

  // Invariant I1: steady-state reconcile NEVER auto-repushes conflictBackup
  rcpCalls.length = 0;
  await sync.reconcile('revision_hint', 6, TEST_CONN);
  assert.equal(rcpCalls.length, 0);

  // User taps "恢复本机版本" -> restores conflictBackup, clears slot, PUTs with latest baseRevision=6 -> rev=7
  const restored = await sync.restoreConflictBackupAndSync('harmony_ui', TEST_CONN);
  assert.equal(restored.changed, true);
  assert.equal(restored.state.displayName, '鸿蒙离线草稿');
  assert.equal(restored.state.soulMarkdown, '本机重要草稿内容');
  assert.equal(restored.state.userAddressing, '船长');
  assert.equal(restored.state.conflictBackup, null);
  assert.equal(restored.state.syncedRevision, 7);
  assert.equal(restored.state.pendingPush, false);
  assert.equal(appStorage.get('agentSoulHasConflictBackup'), false);
  assert.equal(rcpCalls.length, 1);
  assert.equal(JSON.parse(rcpCalls[0].body).baseRevision, 6);
});

test('C-SOUL-V1.1: 400 clears pendingPush to prevent retry loop; 401/403 triggers revocation cleanup', async () => {
  const kv = createMemoryKv({ mac_gateway_connection_v1: JSON.stringify(TEST_CONN) });
  const appStorage = createAppStorageMock();
  let mode = 'ok';
  const encodeJson = (obj) => new TextEncoder().encode(JSON.stringify(obj)).buffer;
  const { mod: gatewayMod, rcpCalls } = loadMacGatewayModule(async (req) => {
    if (req.method === 'GET' && req.url.endsWith('/v2/soul')) {
      return {
        statusCode: 200,
        body: encodeJson({
          revision: 2, updatedAtMs: 1000, displayName: '基线', tagline: '', soulMarkdown: '',
          isDefault: false, source: 'macos_ui', history: [],
        }),
      };
    }
    if (req.method === 'PUT' && req.url.endsWith('/v2/soul')) {
      if (mode === '400') return { statusCode: 400, body: encodeJson({ error: 'placeholder_credential_rejected' }) };
      if (mode === '401') return { statusCode: 401, body: encodeJson({ error: 'unauthorized' }) };
      if (mode === '403') return { statusCode: 403, body: encodeJson({ error: 'device_revoked' }) };
    }
    throw new Error(`Unexpected request: ${req.method} ${req.url}`);
  }, kv);

  const syncMod = loadAgentSoulSyncModule(gatewayMod, kv, appStorage);
  let revokedCount = 0;
  const store = new domain.AgentSoulStore(kv);
  const sync = new syncMod.AgentSoulCloudSynchronizer({
    store,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    onGatewayRevoked: async () => {
      revokedCount++;
      await gatewayMod.forgetMacGatewayConnection(kv);
    },
    localEditDebounceMs: 5000,
  });

  await sync.reconcile('launch', undefined, TEST_CONN);

  // 400 clears pendingPush so subsequent hint=2 does 0 requests
  mode = '400';
  await sync.updateLocalAndSync({ displayName: '含占位符的改动', source: 'harmony_ui' }, 'harmony_ui');
  assert.equal((await store.load()).pendingPush, true);
  const after400 = await sync.reconcile('manual', undefined, TEST_CONN);
  assert.equal(after400.pendingPush, false);
  rcpCalls.length = 0;
  await sync.reconcile('revision_hint', 2, TEST_CONN);
  assert.equal(rcpCalls.length, 0);

  // 401 triggers revocation + unpair cleanup
  mode = '401';
  await sync.updateLocalAndSync({ displayName: '触发吊销的改动', source: 'harmony_ui' }, 'harmony_ui');
  const after401 = await sync.reconcile('manual', undefined, TEST_CONN);
  assert.equal(revokedCount, 1);
  assert.equal(after401.syncedGatewayId, null);
  assert.equal(after401.syncedRevision, 0);
  assert.equal(after401.pendingPush, false);
  assert.equal(await gatewayMod.loadMacGatewayConnection(kv), null);

  // 403 also triggers revocation
  const kv403 = createMemoryKv({ mac_gateway_connection_v1: JSON.stringify(TEST_CONN) });
  const store403 = new domain.AgentSoulStore(kv403);
  await store403.applyRemoteSoul({ revision: 2, displayName: '基线' }, TEST_CONN.gatewayId);
  let revoked403 = 0;
  const sync403 = new syncMod.AgentSoulCloudSynchronizer({
    store: store403,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    onGatewayRevoked: async () => { revoked403++; },
    localEditDebounceMs: 5000,
  });
  mode = '403';
  await sync403.updateLocalAndSync({ displayName: '403改动', source: 'harmony_ui' }, 'harmony_ui');
  const after403 = await sync403.reconcile('manual', undefined, TEST_CONN);
  assert.equal(revoked403, 1);
  assert.equal(after403.syncedGatewayId, null);
  assert.equal(after403.pendingPush, false);
});

test('C-SOUL-V1.1: first-connect rules (row 1 concurrent seed 409, row 2 other-gateway backup, row 3 rev>0 with unsynced custom local)', async () => {
  const encodeJson = (obj) => new TextEncoder().encode(JSON.stringify(obj)).buffer;
  const appStorage = createAppStorageMock();

  // Row 3: local custom persona never synced (syncedRevision==0, origin==null), connects to cloud rev=3 with different content
  const kvRow3 = createMemoryKv();
  const storeRow3 = new domain.AgentSoulStore(kvRow3);
  await storeRow3.updateLocal({
    displayName: '本机先建的角色',
    tagline: '未配对时写好',
    soulMarkdown: '本机独特设定',
    source: 'harmony_ui',
  });
  const { mod: gwMod3, rcpCalls: calls3 } = loadMacGatewayModule(async (req) => {
    if (req.method === 'GET' && req.url.endsWith('/v2/soul')) {
      return {
        statusCode: 200,
        body: encodeJson({
          revision: 3, updatedAtMs: 2000, displayName: '云端已有人设', tagline: '来自云',
          soulMarkdown: '云端设定', isDefault: false, source: 'macos_ui', history: [],
        }),
      };
    }
    throw new Error(`Unexpected ${req.method}`);
  }, kvRow3);
  const syncMod3 = loadAgentSoulSyncModule(gwMod3, kvRow3, appStorage);
  const sync3 = new syncMod3.AgentSoulCloudSynchronizer({
    store: storeRow3,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gwMod3.MacGatewayClient.of(c),
    localEditDebounceMs: 0,
  });
  const res3 = await sync3.reconcile('pair', undefined, TEST_CONN);
  assert.equal(calls3.filter((c) => c.method === 'PUT').length, 0);
  assert.equal(res3.displayName, '云端已有人设');
  assert.equal(res3.syncedRevision, 3);
  assert.equal(res3.pendingPush, false);
  assert.ok(res3.conflictBackup !== null);
  assert.equal(res3.conflictBackup.displayName, '本机先建的角色');
  assert.equal(res3.conflictBackup.reason, 'first_connect');

  // Row 1 concurrent seed: two devices seed rev=0 simultaneously -> second receives 409 -> backup + adopt winner
  const kvRow1 = createMemoryKv();
  const storeRow1 = new domain.AgentSoulStore(kvRow1);
  await storeRow1.updateLocal({
    displayName: '并发播种B',
    soulMarkdown: '后到的种子',
    source: 'harmony_ui',
  });
  const { mod: gwMod1, rcpCalls: calls1 } = loadMacGatewayModule(async (req) => {
    if (req.method === 'GET' && req.url.endsWith('/v2/soul')) {
      return {
        statusCode: 200,
        body: encodeJson({
          revision: 0, updatedAtMs: 0, displayName: 'Amber', tagline: '', soulMarkdown: '',
          isDefault: true, source: 'default', history: [],
        }),
      };
    }
    if (req.method === 'PUT' && req.url.endsWith('/v2/soul')) {
      const body = JSON.parse(req.body);
      assert.equal(body.baseRevision, 0);
      return {
        statusCode: 409,
        body: encodeJson({
          error: 'soul_revision_conflict',
          current: {
            revision: 1, updatedAtMs: 3000, displayName: '先到的种子A', tagline: '',
            soulMarkdown: 'A赢了', isDefault: false, source: 'ios_ui', history: [],
          },
        }),
      };
    }
    throw new Error(`Unexpected ${req.method}`);
  }, kvRow1);
  const syncMod1 = loadAgentSoulSyncModule(gwMod1, kvRow1, appStorage);
  const sync1 = new syncMod1.AgentSoulCloudSynchronizer({
    store: storeRow1,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gwMod1.MacGatewayClient.of(c),
    localEditDebounceMs: 0,
  });
  const res1 = await sync1.reconcile('pair', undefined, TEST_CONN);
  assert.equal(calls1.length, 2);
  assert.equal(res1.displayName, '先到的种子A');
  assert.equal(res1.syncedRevision, 1);
  assert.equal(res1.pendingPush, false);
  assert.ok(res1.conflictBackup !== null);
  assert.equal(res1.conflictBackup.displayName, '并发播种B');
  assert.equal(res1.conflictBackup.reason, 'conflict_409');

  // Row 2: persona from gw-A switches to gw-B -> never pushes, backs up gw-A persona into conflictBackup
  const kvRow2 = createMemoryKv();
  const storeRow2 = new domain.AgentSoulStore(kvRow2);
  await storeRow2.applyRemoteSoul({
    revision: 9, displayName: '网关A人设', soulMarkdown: '属于A', isDefault: false, source: 'macos_ui',
  }, 'gw-A');
  const applyB = await storeRow2.applyRemoteSoul({
    revision: 2, displayName: '网关B人设', soulMarkdown: '属于B', isDefault: false, source: 'macos_ui',
  }, 'gw-B');
  assert.equal(applyB.shouldSeedRemote, false);
  assert.equal(applyB.conflictBackedUp, true);
  assert.equal(applyB.state.displayName, '网关B人设');
  assert.ok(applyB.state.conflictBackup !== null);
  assert.equal(applyB.state.conflictBackup.displayName, '网关A人设');
  assert.equal(applyB.state.conflictBackup.reason, 'gateway_switch');
});

test('C-SOUL-V1.1: reconcile serializes concurrent calls (mutex) and debounces burst local edits', async () => {
  const kv = createMemoryKv();
  const appStorage = createAppStorageMock();
  let inFlight = 0;
  let maxConcurrent = 0;
  let putCount = 0;
  let rev = 1;
  const encodeJson = (obj) => new TextEncoder().encode(JSON.stringify(obj)).buffer;
  const { mod: gatewayMod } = loadMacGatewayModule(async (req) => {
    inFlight++;
    maxConcurrent = Math.max(maxConcurrent, inFlight);
    await new Promise((r) => setTimeout(r, 25));
    try {
      if (req.method === 'GET') {
        return {
          statusCode: 200,
          body: encodeJson({
            revision: rev, updatedAtMs: 1000, displayName: '并发测试', tagline: '', soulMarkdown: '',
            isDefault: false, source: 'macos_ui', history: [],
          }),
        };
      }
      if (req.method === 'PUT') {
        putCount++;
        const body = JSON.parse(req.body);
        rev += 1;
        return {
          statusCode: 200,
          body: encodeJson({
            revision: rev, updatedAtMs: body.updatedAtMs, displayName: body.displayName,
            tagline: body.tagline, soulMarkdown: body.soulMarkdown, isDefault: body.isDefault,
            source: body.source, history: [],
          }),
        };
      }
      throw new Error(`Unexpected ${req.method}`);
    } finally {
      inFlight--;
    }
  }, kv);
  const syncMod = loadAgentSoulSyncModule(gatewayMod, kv, appStorage);
  const store = new domain.AgentSoulStore(kv);
  const sync = new syncMod.AgentSoulCloudSynchronizer({
    store,
    loadConnection: async () => TEST_CONN,
    clientFactory: (c) => gatewayMod.MacGatewayClient.of(c),
    localEditDebounceMs: 40,
  });

  // Fire 3 concurrent reconciles -> mutex guarantees maxConcurrent === 1
  await Promise.all([
    sync.reconcile('launch', undefined, TEST_CONN),
    sync.reconcile('foreground', undefined, TEST_CONN),
    sync.reconcile('manual', undefined, TEST_CONN),
  ]);
  assert.equal(maxConcurrent, 1);

  // Burst 3 rapid local edits within 40ms debounce -> coalesces into single PUT with final content
  await sync.updateLocalAndSync({ displayName: '草稿1', source: 'harmony_ui' }, 'harmony_ui');
  await sync.updateLocalAndSync({ displayName: '草稿2', source: 'harmony_ui' }, 'harmony_ui');
  await sync.updateLocalAndSync({ displayName: '草稿最终版', source: 'harmony_ui' }, 'harmony_ui');
  await new Promise((r) => setTimeout(r, 120));
  assert.equal(putCount, 1);
  assert.equal((await store.load()).displayName, '草稿最终版');
  assert.equal((await store.load()).syncedRevision, 2);
  assert.equal((await store.load()).pendingPush, false);
});

function soulFixture(client, kv = createMemoryKv()) {
  const { mod: gateway } = loadMacGatewayModule(() => { throw new Error('unexpected request'); }, kv);
  const syncMod = loadAgentSoulSyncModule(gateway, kv, createAppStorageMock());
  const store = new domain.AgentSoulStore(kv);
  const sync = new syncMod.AgentSoulCloudSynchronizer({
    store, loadConnection: async () => TEST_CONN,
    clientFactory: () => client(gateway), localEditDebounceMs: 5000,
  });
  return { sync, store, kv };
}

test('a 400 rejects only the submitted draft, including a first seed across restart', async () => {
  const blank = { revision: 0, displayName: 'Amber', isDefault: true };
  let puts = 0;
  let rejectFirst;
  let started;
  const sent = new Promise((resolve) => { started = resolve; });
  const client = (gateway) => ({
    getSoul: async () => blank,
    async putSoul(req) {
      puts++;
      if (puts === 1) {
        started();
        await new Promise((resolve) => { rejectFirst = resolve; });
        throw new gateway.MacGatewayError('server', 'invalid_soul_payload', 400);
      }
      return { ...req, revision: 1 };
    },
  });
  const first = soulFixture(client);
  await first.store.updateLocal({ displayName: 'old draft', source: 'harmony_chat' });
  const request = first.sync.reconcile('pair');
  await sent;
  await first.store.updateLocal({ displayName: 'corrected', source: 'harmony_ui' });
  rejectFirst();
  await request;
  assert.equal((await first.store.load()).pendingPush, true);
  const resumed = soulFixture(client, first.kv);
  assert.equal((await resumed.sync.notifyNetworkRecovered()).displayName, 'corrected');
  assert.equal(puts, 2);

  let rejects = 0;
  const badSeed = (gateway) => ({
    getSoul: async () => blank,
    async putSoul() {
      rejects++;
      throw new gateway.MacGatewayError('server', 'invalid_soul_payload', 400);
    },
  });
  const second = soulFixture(badSeed);
  await second.store.updateLocal({ displayName: 'rejected seed', source: 'harmony_ui' });
  await second.sync.reconcile('pair');
  await soulFixture(badSeed, second.kv).sync.reconcile('foreground');
  assert.equal(rejects, 1);
});

test('an unpaired edit retains the previous persona origin when connecting to a blank gateway', async () => {
  let puts = 0;
  const { sync, store } = soulFixture(() => ({
    getSoul: async () => ({ revision: 0, isDefault: true }),
    async putSoul(req) { puts++; return { ...req, revision: 1 }; },
  }));
  await store.applyRemoteSoul({ revision: 8, displayName: 'A', soulMarkdown: 'private to A' }, 'A');
  await sync.handleGatewayUnpaired('A');
  await store.updateLocal({ tagline: 'offline edit', source: 'harmony_ui' });
  const next = await sync.reconcile('pair', undefined, { ...TEST_CONN, gatewayId: 'B' });
  assert.equal(puts, 0);
  assert.equal(next.conflictBackup.soulMarkdown, 'private to A');
  assert.equal(next.isDefault, true);
});

test('unpair invalidates previously queued as well as in-flight requests on the old connection', async () => {
  let release, started, calls = 0;
  const sent = new Promise((resolve) => { started = resolve; });
  const { sync, store } = soulFixture(() => ({
    async getSoul() {
      calls++;
      if (calls === 1) { started(); await new Promise((resolve) => { release = resolve; }); }
      return { revision: 3, displayName: 'old gateway' };
    },
  }));
  await store.applyRemoteSoul({ revision: 2, displayName: 'old gateway' }, TEST_CONN.gatewayId);
  const running = sync.reconcile('foreground', undefined, TEST_CONN);
  await sent;
  const queued = sync.reconcile('revision_hint', 3, TEST_CONN);
  await sync.handleGatewayUnpaired(TEST_CONN.gatewayId);
  release();
  await Promise.all([running, queued]);
  assert.equal(calls, 1);
  assert.equal((await store.load()).syncedGatewayId, null);
});

test('a form submitting its original fields while editing a tagline keeps all untouched remote values', async () => {
  const store = new domain.AgentSoulStore(createMemoryKv());
  const form = { displayName: 'N'.repeat(80), userAddressing: 'U'.repeat(40), soulMarkdown: 'M'.repeat(32100) };
  await store.applyRemoteSoul({ ...form, revision: 6 }, TEST_CONN.gatewayId);
  const edited = await store.updateLocal({ ...form, tagline: 'new tagline', source: 'harmony_ui' });
  for (const [field, original] of Object.entries(form)) assert.equal(edited.state[field].length, original.length, field);
});

test('a failed initial KV read releases the reconcile queue and preserves each caller result', { timeout: 3000 }, async () => {
  const kv = createMemoryKv();
  const read = kv.get;
  let rejectRead, started;
  const firstRead = new Promise((resolve) => { started = resolve; });
  kv.get = async (key) => {
    kv.get = read;
    started();
    return new Promise((_, reject) => { rejectRead = reject; });
  };
  const { sync } = soulFixture(() => ({ getSoul: async () => ({ revision: 5, displayName: 'new' }) }), kv);
  const first = sync.reconcile('launch');
  await firstRead;
  const queued = sync.reconcile('foreground');
  rejectRead(new Error('first preference read failed'));
  await assert.rejects(first, /first preference read failed/);
  assert.equal((await queued).syncedRevision, 5);
  assert.equal((await sync.reconcile('revision_hint', 5)).displayName, 'new');
});

test('an empty cloud preset supersedes old local preset preferences after remote reset', async () => {
  const kv = createMemoryKv({
    agent_soul_avatar_prefs_v1: JSON.stringify({ preset: 'fox', customUri: '', spriteSheet: false }),
  });
  const appStorage = createAppStorageMock();
  const { mod: gateway } = loadMacGatewayModule(() => { throw new Error('unexpected request'); }, kv);
  const adapter = loadAgentSoulSyncModule(gateway, kv, appStorage);
  const store = adapter.getAgentSoulSynchronizer().getStore();
  await store.applyRemoteSoul({ revision: 4, avatarPresetId: '', isDefault: true }, TEST_CONN.gatewayId);
  assert.equal((await adapter.loadAgentSoulAvatarPrefs()).preset, 'muse');
  assert.equal(appStorage.get('agentSoulAvatarPreset'), 'muse');
});

test('first-connect seed remains pending on disk until its PUT is acknowledged', async () => {
  let release, started;
  const sent = new Promise((resolve) => { started = resolve; });
  const { sync, store, kv } = soulFixture(() => ({
    getSoul: async () => ({ revision: 0, displayName: 'Amber' }),
    async putSoul(req) {
      started();
      await new Promise((resolve) => { release = resolve; });
      return { ...req, revision: 1 };
    },
  }));
  await store.updateLocal({ displayName: 'local seed', source: 'harmony_chat' });
  const delivery = sync.reconcile('pair');
  await sent;
  const onDisk = await new domain.AgentSoulStore(kv).load();
  release();
  await delivery;
  assert.equal(onDisk.pendingPush, true);
  assert.equal(onDisk.syncedGatewayId, TEST_CONN.gatewayId);
  assert.equal(onDisk.pendingPushSource, 'harmony_chat');
});

test('a failed preference write can be retried from the same store without losing the edit', async () => {
  const kv = createMemoryKv();
  const store = new domain.AgentSoulStore(kv);
  const write = kv.put;
  kv.put = async () => { kv.put = write; throw new Error('flush failed'); };
  const edit = { displayName: 'offline edit', source: 'harmony_ui' };
  await assert.rejects(store.updateLocal(edit), /flush failed/);
  const retried = await store.updateLocal(edit);
  assert.equal(retried.changed, true);
  assert.equal((await new domain.AgentSoulStore(kv).load()).pendingPush, true);
});

test('simultaneous UI and chat patches persist both edits to the same persona', async () => {
  const store = new domain.AgentSoulStore(createMemoryKv());
  await store.load();
  await Promise.all([
    store.updateLocal({ tagline: 'edited in UI', source: 'harmony_ui' }),
    store.updateLocal({ userAddressing: 'edited in chat', source: 'harmony_chat' }),
  ]);
  const result = await store.load(true);
  assert.equal(result.tagline, 'edited in UI');
  assert.equal(result.userAddressing, 'edited in chat');
});

test('a returning GET queued behind a local write cannot replace that unsent edit', async () => {
  const store = new domain.AgentSoulStore(createMemoryKv());
  await store.applyRemoteSoul({ revision: 2, displayName: 'original' }, TEST_CONN.gatewayId);
  const sequenceAtRequest = store.getMutationSeq();
  await Promise.all([
    store.updateLocal({ displayName: 'unsent', source: 'harmony_chat' }),
    store.applyRemoteSoul({ revision: 3, displayName: 'other device' }, TEST_CONN.gatewayId, sequenceAtRequest),
  ]);
  const result = await store.load(true);
  assert.equal(result.displayName, 'unsent');
  assert.equal(result.syncedRevision, 2);
  assert.equal(result.pendingPush, true);
});

test('emoji at the Kotlin Soul DTO limit remain whole, and untouched cloud whitespace round-trips', async () => {
  const store = new domain.AgentSoulStore(createMemoryKv());
  const cloud = { revision: 6, displayName: 'Dr.  Amber', soulMarkdown: 'one\r\n  two' };
  await store.applyRemoteSoul(cloud, TEST_CONN.gatewayId);
  const result = await store.updateLocal({ tagline: 'a' + '🎉'.repeat(101), source: 'harmony_chat' });
  assert.equal(result.state.tagline, 'a' + '🎉'.repeat(99));
  assert.equal(result.state.displayName, cloud.displayName);
  assert.equal((await store.load(true)).soulMarkdown, cloud.soulMarkdown);
});
