const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const fsp = fs.promises;
const os = require('node:os');
const path = require('node:path');
const vm = require('node:vm');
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

function createAppStorageMock(initial = {}) {
  const store = new Map(Object.entries(initial));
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

async function createMemoryStoreHarness(initialRecordsJson = null) {
  const dir = await fsp.mkdtemp(path.join(os.tmpdir(), 'harmony-mem-sync-'));
  const sourcePath = path.join(dir, 'memory/memory_records.json');
  if (initialRecordsJson !== null) {
    await fsp.mkdir(path.dirname(sourcePath), { recursive: true });
    await fsp.writeFile(sourcePath, initialRecordsJson, 'utf8');
  }

  const appStorage = createAppStorageMock({ abilityContext: { filesDir: dir } });
  const handles = new Map();
  let nextHandle = 1;
  const fileIo = {
    OpenMode: { READ_WRITE: 1, CREATE: 2, TRUNC: 4 },
    access: async (file) => {
      try { await fsp.access(file); return true; } catch { return false; }
    },
    mkdir: (target) => fsp.mkdir(target, { recursive: true }),
    stat: async (file) => ({ size: (await fsp.stat(file)).size }),
    readText: (file) => fsp.readFile(file, 'utf8'),
    open: async (file) => {
      await fsp.mkdir(path.dirname(file), { recursive: true });
      const fd = nextHandle++;
      handles.set(fd, { file, chunks: [] });
      return { fd };
    },
    write: async (fd, chunk) => {
      const entry = handles.get(fd);
      const buf = typeof chunk === 'string'
        ? Buffer.from(chunk, 'utf8')
        : (chunk instanceof ArrayBuffer ? Buffer.from(new Uint8Array(chunk)) : Buffer.from(chunk));
      entry.chunks.push(buf);
      return buf.byteLength;
    },
    fsync: async (fd) => {
      const entry = handles.get(fd);
      await fsp.writeFile(entry.file, Buffer.concat(entry.chunks));
    },
    close: async (target) => {
      const fd = typeof target === 'object' && target !== null ? target.fd : target;
      const entry = handles.get(fd);
      if (entry) {
        await fsp.writeFile(entry.file, Buffer.concat(entry.chunks));
        handles.delete(fd);
      }
    },
    rename: (src, dst) => fsp.rename(src, dst),
    renameSync: (src, dst) => fs.renameSync(src, dst),
    unlink: (file) => fsp.unlink(file),
    unlinkSync: (file) => fs.unlinkSync(file),
    accessSync: (file) => fs.existsSync(file),
    listFile: (target) => fsp.readdir(target),
  };

  const sandbox = {
    AppStorage: appStorage,
    console,
    Date,
    Error,
    JSON,
    Map,
    Math,
    Number,
    Object,
    Promise,
    Set,
    String,
    Array,
    Uint8Array,
    setTimeout,
    clearTimeout,
  };
  const cache = new Map();
  const loadPlatform = (relFromPlatformImpl) => {
    if (cache.has(relFromPlatformImpl)) return cache.get(relFromPlatformImpl);
    const full = path.resolve(__dirname, '../main/ets/platform_impl', relFromPlatformImpl);
    const code = ts.transpileModule(fs.readFileSync(full, 'utf8'), {
      compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
      reportDiagnostics: true,
    });
    if (code.diagnostics.length > 0) {
      throw new Error(`Transpile failed for ${relFromPlatformImpl}`);
    }
    const mod = { exports: {} };
    cache.set(relFromPlatformImpl, mod.exports);
    const fn = vm.runInNewContext(
      `(function(exports, require, module){${code.outputText}})`,
      sandbox,
      { filename: full },
    );
    fn(mod.exports, (dep) => {
      if (dep === '@amber/chat-domain') return domain;
      if (dep === '@kit.AbilityKit') return {};
      if (dep === '@kit.ArkTS') {
        return {
          util: {
            TextEncoder: {
              create() {
                return { encodeInto(text) { return new Uint8Array(Buffer.from(text, 'utf8')); } };
              },
            },
            TextDecoder: {
              create() {
                return { decodeToString(bytes) { return Buffer.from(bytes).toString('utf8'); } };
              },
            },
          },
        };
      }
      if (dep === '@kit.CoreFileKit') return { fileIo };
      if (dep === '@kit.PerformanceAnalysisKit') return { hilog: { info() {}, warn() {}, error() {} } };
      if (dep === './AtomicJsonFile.ets') return loadPlatform('AtomicJsonFile.ets');
      if (dep === './MemoryDocumentStore.ets') {
        return {
          listMemoryDocuments: async () => [],
          readMemoryDocument: async () => null,
          syncMemoryDocuments: async () => {},
        };
      }
      if (dep === './MemoryOptimizationStore.ets') {
        return {
          refreshMemoryProfile: async () => null,
          writeMemoryProfile: async () => {},
        };
      }
      throw new Error(`Unexpected dependency in MemoryStore: ${dep}`);
    }, mod);
    cache.set(relFromPlatformImpl, mod.exports);
    return mod.exports;
  };

  const memoryStore = loadPlatform('MemoryStore.ets');
  const presentationCode = transpileEts('../main/ets/components/MemoryPresentation.ets');
  const presentationMod = { exports: {} };
  new Function('exports', 'require', presentationCode)(presentationMod.exports, (dep) => {
    if (dep === '@amber/chat-domain') return domain;
    throw new Error(`Unexpected dependency in MemoryPresentation: ${dep}`);
  });

  const loadMemorySync = (gatewayMod, kvStore) => {
    const syncCode = transpileEts('../main/ets/platform_impl/MemorySync.ets');
    const syncExports = {};
    const warnLogs = [];
    const fn = vm.runInNewContext(
      `(function(exports, require){${syncCode}})`,
      sandbox,
      { filename: 'MemorySync.ets' },
    );
    fn(syncExports, (dep) => {
      if (dep === '@kit.PerformanceAnalysisKit') {
        return {
          hilog: {
            info() {},
            warn(_d, _t, fmt, ...args) { warnLogs.push({ fmt, args }); },
            error() {},
          },
        };
      }
      if (dep === '@amber/chat-domain') return domain;
      if (dep === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => kvStore };
      if (dep === './MacGatewayClient.ets') return gatewayMod;
      if (dep === './MemoryStore.ets') return memoryStore;
      throw new Error(`Unexpected dependency in MemorySync: ${dep}`);
    });
    return { mod: syncExports, warnLogs };
  };

  return {
    dir,
    sourcePath,
    appStorage,
    memoryStore,
    presentation: presentationMod.exports,
    loadMemorySync,
    async cleanup() {
      await fsp.rm(dir, { recursive: true, force: true });
    },
  };
}

const TEST_CONN = {
  gatewayId: 'gw-harmony-1',
  name: 'Arquiel Mac',
  addrs: ['127.0.0.1'],
  port: 49152,
  fingerprint: 'fp-1',
  deviceId: 'dev-harmony-1',
  token: 'tok-secret',
};

function jsonRcpResponse(obj, statusCode = 200) {
  const buf = Buffer.from(JSON.stringify(obj), 'utf8');
  return {
    statusCode,
    body: buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength),
  };
}

test('MacGatewayClient parses memoryRev (default 0) and calls C-MEM-V1 endpoints with batch limits', async () => {
  const kv = createMemoryKv();
  let malformedPage = false;
  const { mod, rcpCalls } = loadMacGatewayModule(async (req) => {
    if (req.url.endsWith('/v1/status')) {
      return jsonRcpResponse({
        gateway: { id: 'gw-1', name: 'Mac' },
        device: { id: 'dev-1', name: 'Harmony', pushRegistered: true },
        serverTime: 1000,
        sessions: [],
      });
    }
    if (req.url.includes('/v2/dialogue/events')) {
      return jsonRcpResponse({ items: [], nextCursor: 5, soulRevision: 2, memoryRev: 17 });
    }
    if (req.url.includes('/v2/dialogue/timeline')) {
      return jsonRcpResponse({ items: [], nextCursor: 3 });
    }
    if (req.url.includes('/v2/memory/changes')) {
      if (malformedPage) return jsonRcpResponse({ items: [{ uid: 'incomplete-item' }], nextRev: 55, hasMore: false });
      return jsonRcpResponse({
        items: [
          {
            uid: 'u-remote-1', rev: 18, scope: 'long_term', kind: 'user',
            content: '喜欢深度阅读', pinned: true, archived: false, deleted: false,
            expiresAt: null, confidence: 0.9, createdAtMs: 100, updatedAtMs: 200, originDeviceId: 'dev-mac',
          },
        ],
        nextRev: 18,
        hasMore: false,
        resetRequired: false,
      });
    }
    if (req.url.endsWith('/v2/memory/batch')) {
      return jsonRcpResponse({
        results: [{ opId: 'op-1', uid: 'u-1', status: 'applied', rev: 19 }],
        memoryRev: 19,
      });
    }
    throw new Error(`Unexpected URL: ${req.url}`);
  }, kv);

  const client = mod.MacGatewayClient.of(TEST_CONN);

  // 老服务端缺 memoryRev 时默认 0
  const st = await client.status();
  assert.equal(st.memoryRev, 0);

  // DialoguePage events 解析 memoryRev=17，timeline 缺失默认 0
  const evPage = await client.events(0, 50);
  assert.equal(evPage.memoryRev, 17);
  const tlPage = await client.timeline(50);
  assert.equal(tlPage.memoryRev, 0);

  // GET /v2/memory/changes 参数钳位（limit > 200 钳位到 200）
  const changes = await client.getMemoryChanges(12, 999);
  assert.equal(changes.nextRev, 18);
  assert.equal(changes.hasMore, false);
  assert.equal(changes.resetRequired, false);
  assert.equal(changes.items.length, 1);
  assert.equal(changes.items[0].uid, 'u-remote-1');
  assert.ok(rcpCalls.some(c => c.url.includes('/v2/memory/changes?since=12&limit=200')));
  malformedPage = true;
  await assert.rejects(client.getMemoryChanges(18), /invalid memory change item/);

  // POST /v2/memory/batch 正常发送
  const batchRes = await client.postMemoryBatch({
    ops: [{
      opId: 'op-1', uid: 'u-1', baseRev: 0, op: 'upsert',
      record: {
        uid: 'u-1', rev: 0, scope: 'core', kind: 'note', content: '核心习惯',
        pinned: false, archived: false, deleted: false, expiresAt: null,
        confidence: 1, createdAtMs: 100, updatedAtMs: 100, originDeviceId: 'dev-harmony-1',
      },
    }],
  });
  assert.equal(batchRes.memoryRev, 19);
  assert.equal(batchRes.results[0].status, 'applied');

  // 单批 >50 条被客户端拦截
  const tooManyOps = Array.from({ length: 51 }, (_, i) => ({
    opId: `op-${i}`, uid: `u-${i}`, baseRev: 0, op: 'delete',
  }));
  await assert.rejects(() => client.postMemoryBatch({ ops: tooManyOps }), /50/);

  // 单批 >128 KiB 被客户端拦截
  await assert.rejects(() => client.postMemoryBatch({
    ops: [{
      opId: 'op-big', uid: 'u-big', baseRev: 0, op: 'upsert',
      record: {
        uid: 'u-big', rev: 0, scope: 'long_term', kind: 'note', content: 'x'.repeat(130 * 1024),
        pinned: false, archived: false, deleted: false, expiresAt: null,
        confidence: 1, createdAtMs: 1, updatedAtMs: 1, originDeviceId: 'dev-harmony-1',
      },
    }],
  }), /128 KiB/);
});

test('legacy data lossless migration + scope/localOnly/sensitive filtering never uploads excluded records', async () => {
  // 老数据格式：裸数组，无 uid / syncedRev / dirty / localOnly / deleted
  const legacyRecords = [
    {
      id: 1, content: '用户喜欢安静的咖啡馆', scope: 'long_term', kind: 'user',
      assistantId: '__long_term__', sourceConversationId: null, sourceMessageIds: [],
      supersedesIds: [], expiresAt: null, confidence: 0.9, pinned: false, archived: false,
      createdAt: 1000, updatedAt: 1000, lastUsedAt: null, topicTitle: null, memberIds: [],
    },
    {
      id: 2, content: '今天下午三点要开短会', scope: 'short_term', kind: 'project',
      assistantId: '__short_term__', sourceConversationId: null, sourceMessageIds: [],
      supersedesIds: [], expiresAt: null, confidence: 0.8, pinned: false, archived: false,
      createdAt: 1001, updatedAt: 1001, lastUsedAt: null, topicTitle: null, memberIds: [],
    },
    {
      id: 3, content: '我的 password 是 hunter2', scope: 'core', kind: 'note',
      assistantId: '__global__', sourceConversationId: null, sourceMessageIds: [],
      supersedesIds: [], expiresAt: null, confidence: 1, pinned: false, archived: false,
      createdAt: 1002, updatedAt: 1002, lastUsedAt: null, topicTitle: null, memberIds: [],
    },
    {
      id: 4, content: '主题聚合摘要', scope: 'long_term', kind: 'topic',
      assistantId: '__long_term__', sourceConversationId: null, sourceMessageIds: [],
      supersedesIds: [], expiresAt: null, confidence: 1, pinned: false, archived: false,
      createdAt: 1003, updatedAt: 1003, lastUsedAt: null, topicTitle: '工作', memberIds: [1],
    },
    {
      id: 5, content: 'Hub 隔离项目上下文', scope: 'long_term', kind: 'project',
      assistantId: 'hub-isolated-agent', agentId: 'hub-isolated-agent',
      sourceConversationId: null, sourceMessageIds: [],
      supersedesIds: [], expiresAt: null, confidence: 1, pinned: false, archived: false,
      createdAt: 1004, updatedAt: 1004, lastUsedAt: null, topicTitle: null, memberIds: [],
    },
  ];

  const harness = await createMemoryStoreHarness(JSON.stringify(legacyRecords));
  try {
    const kv = createMemoryKv();
    const { mod: gatewayMod } = loadMacGatewayModule(async () => { throw new Error('unused'); }, kv);
    const { mod: syncMod } = harness.loadMemorySync(gatewayMod, kv);

    // 再新增一条 localOnly 长期记忆
    const localOnlyRec = await harness.memoryStore.getMemoryLibraryOps().addMemory({
      scope: 'long_term', kind: 'note', content: '只在鸿蒙本机保留的私密笔记', localOnly: true,
    });
    assert.equal(localOnlyRec.localOnly, true);
    assert.equal(localOnlyRec.dirty, false);

    const postedBatches = [];
    let uidSeq = 1;
    const synchronizer = new syncMod.MemoryCloudSynchronizer({
      kvStore: kv,
      store: harness.memoryStore.getMemorySyncStorePort(),
      loadConnection: async () => TEST_CONN,
      generateUid: () => `migrated-uid-${uidSeq++}`,
      generateOpId: () => `op-${uidSeq++}`,
      createClient: () => ({
        async postMemoryBatch(req) {
          postedBatches.push(req);
          return {
            results: req.ops.map(op => ({ opId: op.opId, uid: op.uid, status: 'applied', rev: 10 })),
            memoryRev: 10,
          };
        },
        async getMemoryChanges() {
          return { items: [], nextRev: 10, hasMore: false, resetRequired: false };
        },
      }),
    });

    // 同步开关默认开启（§6）
    assert.equal(await synchronizer.isEnabled(), true);

    const runRes = await synchronizer.syncMemory('foreground');
    assert.equal(runRes.status, 'synced');
    assert.equal(runRes.pushedBatches, 1);
    assert.equal(postedBatches.length, 1);

    // 只有 id=1 符合条件被上传；short_term / sensitive / topic / hub-isolated / localOnly 全部被拦截
    assert.equal(postedBatches[0].ops.length, 1);
    assert.equal(postedBatches[0].ops[0].uid, 'migrated-uid-1');
    assert.equal(postedBatches[0].ops[0].record.content, '用户喜欢安静的咖啡馆');

    // 本地 id 主键完整保留，且 id=1 已同步清 dirty
    const all = await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones();
    const rec1 = all.find(r => r.id === 1);
    assert.equal(rec1.uid, 'migrated-uid-1');
    assert.equal(rec1.syncedRev, 10);
    assert.equal(rec1.dirty, false);

    // 关闭开关后不再发起任何请求
    await synchronizer.setEnabled(false);
    assert.equal(await synchronizer.isEnabled(), false);
    const disabledRes = await synchronizer.syncMemory('manual');
    assert.equal(disabledRes.status, 'disabled');
    assert.equal(postedBatches.length, 1);
  } finally {
    await harness.cleanup();
  }
});

test('duplicate, conflict, rejected, network failure retry, and I2 no-echo loop protection', async () => {
  const harness = await createMemoryStoreHarness();
  try {
    const kv = createMemoryKv();
    const { mod: gatewayMod } = loadMacGatewayModule(async () => { throw new Error('unused'); }, kv);
    const { mod: syncMod, warnLogs } = harness.loadMemorySync(gatewayMod, kv);

    let localMutationCount = 0;
    const unsub = harness.memoryStore.registerMemoryLocalMutationListener(() => {
      localMutationCount += 1;
    });

    const ops = harness.memoryStore.getMemoryLibraryOps();
    const rDup = await ops.addMemory({ scope: 'long_term', kind: 'user', content: '喜欢喝手冲咖啡', uid: 'local-dup-uid' });
    const rConflict = await ops.addMemory({ scope: 'core', kind: 'note', content: '本地冲突草稿', uid: 'shared-uid-2' });
    const rRejected = await ops.addMemory({ scope: 'long_term', kind: 'note', content: '被服务端拒绝的占位符', uid: 'reject-uid-3' });
    const rNetwork = await ops.addMemory({ scope: 'long_term', kind: 'routine', content: '网络失败后待重推', uid: 'net-uid-4' });
    assert.equal(localMutationCount, 4);

    // 1. 先模拟网络失败：所有 dirty 必须保留
    let failNetwork = true;
    let pullCalls = 0;
    const longCloudContent = '云端权威内容-' + '远'.repeat(3000);
    const synchronizer = new syncMod.MemoryCloudSynchronizer({
      kvStore: kv,
      store: harness.memoryStore.getMemorySyncStorePort(),
      loadConnection: async () => TEST_CONN,
      createClient: () => ({
        async postMemoryBatch(req) {
          if (failNetwork) throw new Error('network timeout');
          return {
            results: req.ops.map((op) => {
              if (op.uid === 'local-dup-uid') {
                return {
                  opId: op.opId, uid: op.uid, status: 'duplicate', rev: 21,
                  canonicalUid: 'canonical-uid-1',
                  current: {
                    uid: 'canonical-uid-1', rev: 21, scope: 'long_term', kind: 'user',
                    content: '喜欢喝手冲咖啡', pinned: true, archived: false, deleted: false,
                    expiresAt: null, confidence: 1, createdAtMs: 500, updatedAtMs: 900, originDeviceId: 'dev-mac',
                  },
                };
              }
              if (op.uid === 'shared-uid-2') {
                return {
                  opId: op.opId, uid: op.uid, status: 'conflict', rev: 22,
                  current: {
                    uid: 'shared-uid-2', rev: 22, scope: 'core', kind: 'note',
                    content: longCloudContent, pinned: true, archived: false, deleted: false,
                    expiresAt: null, confidence: 1, createdAtMs: 600, updatedAtMs: 950, originDeviceId: 'dev-ios',
                  },
                };
              }
              if (op.uid === 'reject-uid-3') {
                return { opId: op.opId, uid: op.uid, status: 'rejected', rev: 0, reason: 'placeholder_credential' };
              }
              return { opId: op.opId, uid: op.uid, status: 'applied', rev: 23 };
            }),
            memoryRev: 23,
          };
        },
        async getMemoryChanges(since) {
          pullCalls += 1;
          if (since === 0) {
            return {
              items: [{
                uid: 'cloud-only-uid-9', rev: 24, scope: 'long_term', kind: 'reference',
                content: '来自云端的新增长期记忆', pinned: false, archived: false, deleted: false,
                expiresAt: null, confidence: 0.95, createdAtMs: 1000, updatedAtMs: 1100, originDeviceId: 'dev-cloud',
              }],
              nextRev: 24,
              hasMore: false,
              resetRequired: false,
            };
          }
          return { items: [], nextRev: since, hasMore: false, resetRequired: false };
        },
      }),
    });

    const netErrRes = await synchronizer.syncMemory('local_write');
    assert.equal(netErrRes.status, 'error');
    const afterNetErr = await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones();
    assert.equal(afterNetErr.every(r => r.dirty === true), true);

    // 2. 网络恢复后同步成功
    localMutationCount = 0;
    failNetwork = false;
    const okRes = await synchronizer.syncMemory('network_recovered');
    assert.equal(okRes.status, 'synced');
    assert.equal(okRes.cursor, 24);
    assert.equal(okRes.rejectedCount, 1);
    assert.equal(warnLogs.length > 0, true); // rejected 已记录日志

    // I2 核心断言：fromSync 写库绝不触发本地监听、绝不置 dirty！
    assert.equal(localMutationCount, 0);

    const rows = await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones();
    assert.equal(rows.length, 5);
    assert.equal(rows.every(r => r.dirty === false), true);

    // duplicate -> 本地 uid 切换为 canonicalUid，保留原本地 id
    const dupRow = rows.find(r => r.id === rDup.id);
    assert.equal(dupRow.uid, 'canonical-uid-1');
    assert.equal(dupRow.syncedRev, 21);
    assert.equal(dupRow.pinned, true);

    // conflict -> 用 current 覆写本地且不截断（I4），保留原本地 id
    const conflictRow = rows.find(r => r.id === rConflict.id);
    assert.equal(conflictRow.content, longCloudContent);
    assert.equal(conflictRow.syncedRev, 22);
    assert.equal(conflictRow.dirty, false);

    // rejected -> 清 dirty 防死循环
    const rejectedRow = rows.find(r => r.id === rRejected.id);
    assert.equal(rejectedRow.dirty, false);

    // applied -> 推进 syncedRev
    const netRow = rows.find(r => r.id === rNetwork.id);
    assert.equal(netRow.syncedRev, 23);
    assert.equal(netRow.dirty, false);

    // pull 新增云端记忆，dirty=false
    const pulledRow = rows.find(r => r.uid === 'cloud-only-uid-9');
    assert.ok(pulledRow);
    assert.equal(pulledRow.dirty, false);
    assert.equal(pulledRow.syncedRev, 24);

    // rev_hint <= cursor 且无 dirty 时稳态 0 请求
    const prevPullCalls = pullCalls;
    const noopHint = await synchronizer.observeRemoteMemoryRev(24);
    assert.equal(noopHint.status, 'noop');
    assert.equal(pullCalls, prevPullCalls);

    // rev_hint > cursor 时触发拉取
    const activeHint = await synchronizer.observeRemoteMemoryRev(25);
    assert.equal(activeHint.status, 'synced');
    assert.equal(pullCalls, prevPullCalls + 1);

    unsub();
  } finally {
    await harness.cleanup();
  }
});

test('tombstone deletion pushes delete op, hides from UI/recall, and purges after 30 days confirmed', async () => {
  const harness = await createMemoryStoreHarness();
  try {
    const kv = createMemoryKv();
    const { mod: gatewayMod } = loadMacGatewayModule(async () => { throw new Error('unused'); }, kv);
    const { mod: syncMod } = harness.loadMemorySync(gatewayMod, kv);

    let nowMs = 1_700_000_000_000;
    const ops = harness.memoryStore.getMemoryLibraryOps();
    const rec = await ops.addMemory({ scope: 'long_term', kind: 'note', content: '待删除的记忆', uid: 'del-uid-1' });

    const pushedOps = [];
    const synchronizer = new syncMod.MemoryCloudSynchronizer({
      kvStore: kv,
      store: harness.memoryStore.getMemorySyncStorePort(),
      loadConnection: async () => TEST_CONN,
      now: () => nowMs,
      createClient: () => ({
        async postMemoryBatch(req) {
          pushedOps.push(...req.ops);
          return {
            results: req.ops.map(op => ({ opId: op.opId, uid: op.uid, status: 'applied', rev: op.op === 'delete' ? 2 : 1 })),
            memoryRev: 2,
          };
        },
        async getMemoryChanges(since) {
          return { items: [], nextRev: Math.max(since, 2), hasMore: false, resetRequired: false };
        },
      }),
    });

    // 先同步上云
    await synchronizer.syncMemory('manual');
    assert.equal(pushedOps[0].op, 'upsert');

    // UI 删除 -> 改为墓碑（deleted=true, dirty=true），对 UI/召回彻底不可见
    await ops.deleteMemory(rec.id);
    assert.equal((await ops.getAllRecords()).length, 0);
    assert.equal((await harness.memoryStore.getMemoryReadRepository().getActiveRecords(['long_term'], nowMs)).length, 0);
    const rawWithTombstone = await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones();
    assert.equal(rawWithTombstone.length, 1);
    assert.equal(rawWithTombstone[0].deleted, true);
    assert.equal(rawWithTombstone[0].dirty, true);
    assert.equal(harness.presentation.filterMemoryRecords(rawWithTombstone, 'all', '', nowMs).length, 0);

    // 同步推送 delete op（不携带正文 record）
    await synchronizer.syncMemory('local_write');
    assert.equal(pushedOps[1].op, 'delete');
    assert.equal(pushedOps[1].uid, 'del-uid-1');
    assert.equal(pushedOps[1].baseRev, 1);
    assert.equal(pushedOps[1].record, undefined);

    // 未满 30 天（29 天）：保留已确认墓碑
    nowMs += 29 * 24 * 60 * 60 * 1000;
    const day29 = await synchronizer.syncMemory('foreground');
    assert.equal(day29.purgedTombstones, 0);
    assert.equal((await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones()).length, 1);

    // 满 30 天：物理清理
    nowMs += 2 * 24 * 60 * 60 * 1000;
    const day31 = await synchronizer.syncMemory('foreground');
    assert.equal(day31.purgedTombstones, 1);
    assert.equal((await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones()).length, 0);
  } finally {
    await harness.cleanup();
  }
});

test('resetRequired preserves the last known baseRev so a pruned tombstone wins while a new UID can upload', async () => {
  const harness = await createMemoryStoreHarness();
  try {
    const kv = createMemoryKv();
    const { mod: gatewayMod } = loadMacGatewayModule(async () => { throw new Error('unused'); }, kv);
    const { mod: syncMod } = harness.loadMemorySync(gatewayMod, kv);

    // 旧游标下有两条已同步记录，还有一条从未同步的本地记录。
    await harness.memoryStore.getMemorySyncStorePort().mutateFromSync((_records, alloc) => ({
      changed: true,
      result: null,
      records: [
        domain.makeMemoryRecord({
          id: alloc(), uid: 'uid-known-on-cloud', syncedRev: 40, dirty: false,
          scope: 'long_term', kind: 'user', assistantId: '__long_term__', content: '云端已有记录',
          createdAt: 100, updatedAt: 100,
        }),
        domain.makeMemoryRecord({
          id: alloc(), uid: 'uid-lost-on-cloud', syncedRev: 45, dirty: false,
          scope: 'core', kind: 'note', assistantId: '__global__', content: '云端未知需重推的本地记录',
          createdAt: 200, updatedAt: 200,
        }),
        domain.makeMemoryRecord({
          id: alloc(), uid: 'uid-local-new', dirty: false,
          scope: 'core', kind: 'note', assistantId: '__global__', content: '仅本地的新记录',
          createdAt: 300, updatedAt: 300,
        }),
      ],
    }));
    await kv.put(`${syncMod.MEMORY_SYNC_CURSOR_KEY_PREFIX}${TEST_CONN.gatewayId}`, '50');
    await kv.put(`${syncMod.MEMORY_SYNC_MIGRATED_KEY_PREFIX}${TEST_CONN.gatewayId}`, 'true');

    const getCalls = [];
    const postCalls = [];
    const synchronizer = new syncMod.MemoryCloudSynchronizer({
      kvStore: kv,
      store: harness.memoryStore.getMemorySyncStorePort(),
      loadConnection: async () => TEST_CONN,
      createClient: () => ({
        async getMemoryChanges(since) {
          getCalls.push(since);
          if (since === 50) {
            return { items: [], nextRev: 50, hasMore: false, resetRequired: true };
          }
          if (since === 0) {
            return {
              items: [{
                uid: 'uid-known-on-cloud', rev: 80, scope: 'long_term', kind: 'user',
                content: '云端已有记录-新版', pinned: false, archived: false, deleted: false,
                expiresAt: null, confidence: 1, createdAtMs: 100, updatedAtMs: 800, originDeviceId: 'dev-mac',
              }],
              nextRev: 80,
              hasMore: true,
              resetRequired: false,
            };
          }
          return {
            items: [{
              uid: 'uid-new-from-reset', rev: 85, scope: 'long_term', kind: 'project',
              content: '全量拉取第二页新增记录', pinned: false, archived: false, deleted: false,
              expiresAt: null, confidence: 1, createdAtMs: 300, updatedAtMs: 850, originDeviceId: 'dev-ios',
            }],
            nextRev: 85,
            hasMore: false,
            resetRequired: false,
          };
        },
        async postMemoryBatch(req) {
          postCalls.push(req);
          return {
            results: req.ops.map(op => op.baseRev > 0 && op.baseRev <= 60
              ? { opId: op.opId, uid: op.uid, status: 'conflict', rev: 60, reason: 'deleted_wins',
                current: { uid: op.uid, rev: 60, deleted: true, scope: 'core', kind: 'note', content: '' } }
              : { opId: op.opId, uid: op.uid, status: 'applied', rev: 86 }),
            memoryRev: 86,
          };
        },
      }),
    });

    const res = await synchronizer.syncMemory('foreground');
    assert.equal(res.status, 'synced');
    assert.equal(res.resetHandled, true);
    assert.equal(res.cursor, 85);
    assert.deepEqual(getCalls, [50, 0, 80]);

    assert.equal(postCalls.length, 1);
    assert.deepEqual(postCalls[0].ops.map(op => [op.uid, op.baseRev]), [
      ['uid-lost-on-cloud', 45], ['uid-local-new', 0],
    ]);

    const rows = await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones();
    assert.equal(rows.length, 4);
    assert.equal(rows.find(r => r.uid === 'uid-known-on-cloud').content, '云端已有记录-新版');
    const deleted = rows.find(r => r.uid === 'uid-lost-on-cloud');
    assert.equal(deleted.syncedRev, 60);
    assert.equal(deleted.deleted, true);
    assert.equal(deleted.dirty, false);
    assert.equal(rows.find(r => r.uid === 'uid-local-new').syncedRev, 86);
    assert.equal(rows.find(r => r.uid === 'uid-new-from-reset').syncedRev, 85);
  } finally {
    await harness.cleanup();
  }
});

test('batch chunking splits >50 ops and >128 KiB payloads and syncMemory serializes concurrent calls', async () => {
  // 1. 超过 50 条自动切批
  const manyRecords = Array.from({ length: 55 }, (_, i) => domain.makeMemoryRecord({
    id: i + 1, uid: `u-${i + 1}`, dirty: true, scope: 'long_term', kind: 'note',
    assistantId: '__long_term__', content: `记录-${i + 1}`, createdAt: 1000 + i, updatedAt: 1000 + i,
  }));
  const countBatches = domain.buildMemorySyncPushBatches(manyRecords, 'dev-1');
  assert.equal(countBatches.length, 2);
  assert.equal(countBatches[0].ops.length, 50);
  assert.equal(countBatches[1].ops.length, 5);

  // 2. 超过 128 KiB UTF-8 自动切批
  const heavyRecords = Array.from({ length: 4 }, (_, i) => domain.makeMemoryRecord({
    id: i + 1, uid: `h-${i + 1}`, dirty: true, scope: 'long_term', kind: 'note',
    assistantId: '__long_term__', content: '汉'.repeat(15000), // ~45 KB UTF-8 each
    createdAt: 1000 + i, updatedAt: 1000 + i,
  }));
  const sizeBatches = domain.buildMemorySyncPushBatches(heavyRecords, 'dev-1');
  assert.ok(sizeBatches.length >= 2);
  for (const b of sizeBatches) {
    assert.equal(b.byteLength, Buffer.byteLength(JSON.stringify({ ops: b.ops })));
    assert.ok(b.byteLength <= domain.MEMORY_SYNC_BATCH_MAX_BYTES);
  }

  // 3. 并发调用 syncMemory 严格串行互斥
  const harness = await createMemoryStoreHarness();
  try {
    const kv = createMemoryKv();
    const { mod: gatewayMod } = loadMacGatewayModule(async () => { throw new Error('unused'); }, kv);
    const { mod: syncMod } = harness.loadMemorySync(gatewayMod, kv);

    let activeCalls = 0;
    let maxConcurrency = 0;
    const synchronizer = new syncMod.MemoryCloudSynchronizer({
      kvStore: kv,
      store: harness.memoryStore.getMemorySyncStorePort(),
      loadConnection: async () => TEST_CONN,
      createClient: () => ({
        async postMemoryBatch() {
          return { results: [], memoryRev: 1 };
        },
        async getMemoryChanges(since) {
          activeCalls += 1;
          maxConcurrency = Math.max(maxConcurrency, activeCalls);
          await new Promise(resolve => setTimeout(resolve, 25));
          activeCalls -= 1;
          return { items: [], nextRev: since + 1, hasMore: false, resetRequired: false };
        },
      }),
    });

    const [r1, r2, r3] = await Promise.all([
      synchronizer.syncMemory('foreground'),
      synchronizer.syncMemory('manual'),
      synchronizer.syncMemory('network_recovered'),
    ]);
    assert.equal(maxConcurrency, 1);
    assert.equal(r1.status, 'synced');
    assert.equal(r2.status, 'synced');
    assert.equal(r3.status, 'synced');
  } finally {
    await harness.cleanup();
  }
});

test('updateLocalOnly blocks upload and protects localOnly record from remote overwrite, then resumes on opt-in', async () => {
  const harness = await createMemoryStoreHarness();
  try {
    const kv = createMemoryKv();
    const { mod: gatewayMod } = loadMacGatewayModule(async () => { throw new Error('unused'); }, kv);
    const { mod: syncMod } = harness.loadMemorySync(gatewayMod, kv);

    const ops = harness.memoryStore.getMemoryLibraryOps();
    const rec = await ops.addMemory({ scope: 'core', kind: 'note', content: '本机私有偏好', uid: 'local-toggle-uid' });
    await ops.updateLocalOnly(rec.id, true);

    const uploaded = [];
    const synchronizer = new syncMod.MemoryCloudSynchronizer({
      kvStore: kv,
      store: harness.memoryStore.getMemorySyncStorePort(),
      loadConnection: async () => TEST_CONN,
      createClient: () => ({
        async postMemoryBatch(req) {
          uploaded.push(...req.ops);
          return {
            results: req.ops.map(op => ({ opId: op.opId, uid: op.uid, status: 'applied', rev: 30 })),
            memoryRev: 30,
          };
        },
        async getMemoryChanges() {
          return {
            items: [{
              uid: 'local-toggle-uid', rev: 29, scope: 'core', kind: 'note',
              content: '试图覆盖的远端文案', pinned: false, archived: false, deleted: false,
              expiresAt: null, confidence: 1, createdAtMs: 100, updatedAtMs: 200, originDeviceId: 'dev-mac',
            }],
            nextRev: 29,
            hasMore: false,
            resetRequired: false,
          };
        },
      }),
    });

    await synchronizer.syncMemory('manual');
    assert.equal(uploaded.length, 0);
    let current = (await ops.getAllRecords()).find(r => r.id === rec.id);
    assert.equal(current.content, '本机私有偏好');
    assert.equal(current.localOnly, true);

    // 取消 localOnly -> 重新标记 dirty 并推送上云
    await ops.updateLocalOnly(rec.id, false);
    await synchronizer.syncMemory('local_write');
    assert.equal(uploaded.length, 1);
    assert.equal(uploaded[0].uid, 'local-toggle-uid');
    current = (await ops.getAllRecords()).find(r => r.id === rec.id);
    assert.equal(current.localOnly, false);
    assert.equal(current.syncedRev, 30);
    assert.equal(current.dirty, false);
  } finally {
    await harness.cleanup();
  }
});

const syncRecord = (id, extras = {}) => domain.makeMemoryRecord({
  id, uid: 'mem-' + id, scope: 'long_term', kind: 'note', content: 'record ' + id,
  createdAt: 1, updatedAt: 2, dirty: true, ...extras,
});

function syncHarness(harness, kv, client, overrides = {}) {
  const { mod: gateway } = loadMacGatewayModule(async () => { throw new Error('unused'); }, kv);
  const { mod } = harness.loadMemorySync(gateway, kv);
  return new mod.MemoryCloudSynchronizer({
    kvStore: kv, store: harness.memoryStore.getMemorySyncStorePort(),
    loadConnection: async () => TEST_CONN, createClient: () => client, ...overrides,
  });
}

test('an oversized UTF-8 record cannot block other operations; purge requires a cloud acknowledgement date', () => {
  const oversized = syncRecord(1, { content: '汉'.repeat(50_000) });
  const ok = syncRecord(2);
  const batches = domain.buildMemorySyncPushBatches([oversized, ok], 'dev');
  assert.deepEqual(batches.flatMap(b => b.ops.map(op => op.uid)), [ok.uid]);
  const exactSize = Buffer.byteLength(JSON.stringify({ ops: domain.buildMemorySyncPushBatches([ok], 'dev', () => 'op')[0].ops }));
  assert.equal(domain.buildMemorySyncPushBatches([ok], 'dev', () => 'op', 50, exactSize).length, 1);
  assert.equal(domain.buildMemorySyncPushBatches([ok], 'dev', () => 'op', 50, exactSize - 1).length, 0);
  const unconfirmed = syncRecord(1, { deleted: true, dirty: false, deletedSyncedAt: null });
  const confirmed = syncRecord(2, { deleted: true, dirty: false, deletedSyncedAt: 3 });
  assert.deepEqual(domain.purgeExpiredConfirmedTombstones([unconfirmed, confirmed], 100, 10).records, [unconfirmed]);
});

test('late receipts and pull echoes preserve edits, identity and the server redaction', () => {
  const original = syncRecord(1);
  const batch = domain.buildMemorySyncPushBatches([original], 'dev', () => 'op')[0];
  const pinned = { ...original, pinned: true }; // same-millisecond local edit
  const remote = { ...batch.ops[0].record, rev: 3, content: 'server-redacted' };
  for (const status of ['applied', 'unchanged', 'conflict', 'rejected', 'duplicate']) {
    const receipt = { uid: original.uid, opId: 'op', rev: 3, current: remote, status };
    const [ack] = domain.applyMemoryBatchPushResults([pinned], batch, [receipt]).records;
    assert.equal(ack.pinned, true, status);
    assert.equal(ack.dirty, true, status);
    assert.equal(domain.applyRemoteMemoryChanges([ack], [remote], () => 99).records[0].pinned, true, status);
  }
  const receipt = { uid: original.uid, opId: 'op', rev: 3, current: remote, status: 'applied' };
  const clean = domain.applyMemoryBatchPushResults([original], batch, [receipt]).records[0];
  assert.equal(clean.content, 'server-redacted');
  const [replayed] = domain.applyRemoteMemoryChanges([clean], [{ ...remote, rev: 2, content: 'old' }], () => 3).records;
  assert.equal(replayed.content, clean.content);
  const privateRow = { ...original, localOnly: true, dirty: false };
  assert.deepEqual(domain.applyMemoryBatchPushResults([privateRow], batch, [{ ...receipt, status: 'conflict' }]).records[0], privateRow);
  const invalidated = { ...clean, archived: true, invalidatedAt: 100 };
  const restored = domain.applyRemoteMemoryChanges([invalidated], [{ ...remote, rev: 4, archived: false }], () => 3).records[0];
  assert.equal(restored.invalidatedAt, null);
});

test('reset interrupted after page one restarts the full inventory before marking missing uids', async () => {
  const source = syncRecord(1, { dirty: false, syncedRev: 2 });
  const harness = await createMemoryStoreHarness(JSON.stringify([source]));
  try {
    const kv = createMemoryKv();
    const trace = [];
    const sent = [];
    let first = true;
    const client = {
      async getMemoryChanges(since) {
        trace.push(since);
        if (since === 5) return { items: [], nextRev: 9, hasMore: false, resetRequired: true };
        if (since === 0) return { items: [], nextRev: 7, hasMore: true };
        if (first) { first = false; throw new Error('offline during reset'); }
        return { items: [], nextRev: 9, hasMore: false };
      },
      async postMemoryBatch(req) {
        sent.push(...req.ops);
        return { results: req.ops.map(op => ({ opId: op.opId, uid: op.uid, rev: 10, status: 'applied' })), memoryRev: 10 };
      },
    };
    const firstRun = syncHarness(harness, kv, client);
    await firstRun.setCursor(TEST_CONN.gatewayId, 5);
    assert.equal((await firstRun.syncMemory('foreground')).status, 'error');
    const reloaded = syncHarness(harness, kv, client);
    assert.equal((await reloaded.syncMemory('foreground')).status, 'synced');
    assert.deepEqual(trace, [5, 0, 7, 5, 0, 7]);
    assert.deepEqual(sent.map(op => [op.uid, op.baseRev]), [[source.uid, 2]]);
  } finally { await harness.cleanup(); }
});

test('subsequent batch rechecks privacy after the first request and the master switch stops uploads', async () => {
  for (const masterSwitch of [false, true]) {
    const rows = Array.from({ length: 51 }, (_, i) => syncRecord(i + 1));
    const harness = await createMemoryStoreHarness(JSON.stringify(rows));
    try {
      const kv = createMemoryKv();
      const sent = [];
      const client = {
        async postMemoryBatch(req) {
          sent.push(...req.ops.map(op => op.uid));
          if (sent.length === 50) {
            if (masterSwitch) await sync.setEnabled(false);
            else await harness.memoryStore.getMemoryLibraryOps().updateLocalOnly(51, true);
          }
          return { results: req.ops.map(op => ({ opId: op.opId, uid: op.uid, status: 'applied', rev: 1 })), memoryRev: 1 };
        },
        async getMemoryChanges() { return { items: [], nextRev: 1, hasMore: false }; },
      };
      const sync = syncHarness(harness, kv, client);
      await sync.syncMemory('manual');
      assert.equal(sent.length, 50, 'masterSwitch=' + masterSwitch);
      assert.equal(sent.includes('mem-51'), false);
    } finally { await harness.cleanup(); }
  }
});

test('a local storage failure releases queued sync calls and preserves the sync switch on read failure', async () => {
  const harness = await createMemoryStoreHarness();
  try {
    const kv = createMemoryKv();
    const client = { async getMemoryChanges() { return { items: [], nextRev: 1, hasMore: false }; } };
    const port = harness.memoryStore.getMemorySyncStorePort();
    let once = true;
    const sync = syncHarness(harness, kv, client, { store: {
      ...port, async mutateFromSync(cb) {
        if (once) { once = false; throw new Error('store temporarily unavailable'); }
        return await port.mutateFromSync(cb);
      },
    } });
    const first = sync.syncMemory('manual');
    const second = sync.syncMemory('foreground');
    assert.equal((await first).status, 'error');
    assert.equal((await second).status, 'synced');
    const failingKv = { ...kv, async get() { throw new Error('preferences unavailable'); } };
    assert.equal(await syncHarness(harness, failingKv, client).isEnabled(), false);
    const lostCursor = { ...kv, async get(key) {
      if (key.includes('memory_sync_cursor')) throw new Error('cursor unavailable');
      return kv.get(key);
    } };
    assert.equal((await syncHarness(harness, lostCursor, client).syncMemory('manual')).status, 'error');
  } finally { await harness.cleanup(); }
});

test('a queued explicit connection cannot send after unpairing or switching the pairing', async () => {
  const harness = await createMemoryStoreHarness();
  try {
    let conn = TEST_CONN;
    let release, started;
    const firstGet = new Promise(resolve => { started = resolve; });
    const hold = new Promise(resolve => { release = resolve; });
    let requests = 0;
    const client = {
      async getMemoryChanges() {
        requests++;
        started();
        await hold;
        return { items: [], nextRev: 1, hasMore: false };
      },
    };
    const sync = syncHarness(harness, createMemoryKv(), client, { loadConnection: async () => conn });
    const inFlight = sync.syncMemory('foreground', undefined, TEST_CONN);
    await firstGet;
    const queued = sync.syncMemory('rev_hint', 9, TEST_CONN);
    sync.handleGatewayUnpaired(TEST_CONN.gatewayId);
    release();
    assert.equal((await inFlight).status, 'unpaired');
    assert.equal((await queued).status, 'unpaired');
    conn = { ...TEST_CONN, token: 'different-token' };
    assert.equal((await sync.syncMemory('manual', undefined, TEST_CONN)).status, 'unpaired');
    assert.equal(requests, 1);
  } finally { await harness.cleanup(); }
});

test('local-only deletion drops content and evidence, retaining the UID against a late first upload echo', async () => {
  const privateRow = syncRecord(1, { localOnly: true, content: 'private-body', evidence: 'private-evidence' });
  const inFlight = syncRecord(2);
  const harness = await createMemoryStoreHarness(JSON.stringify([privateRow, inFlight]));
  try {
    const ops = harness.memoryStore.getMemoryLibraryOps();
    await ops.deleteMemory(1);
    const sync = syncHarness(harness, createMemoryKv(), {
      async postMemoryBatch({ ops: sent }) {
        assert.deepEqual(sent.map(op => op.uid), ['mem-2']);
        await ops.updateLocalOnly(2, true);
        await ops.deleteMemory(2);
        return { results: [{ opId: sent[0].opId, uid: 'mem-2', status: 'applied', rev: 1 }], memoryRev: 1 };
      },
      async getMemoryChanges() {
        return { items: [{ ...inFlight, rev: 1, createdAtMs: 1, updatedAtMs: 2 }], nextRev: 1, hasMore: false };
      },
    });
    assert.equal((await sync.syncMemory('manual')).status, 'synced');
    const rows = await harness.memoryStore.getMemorySyncStorePort().readAllIncludingTombstones();
    assert.deepEqual(rows.map(row => row.uid), ['mem-1', 'mem-2']);
    assert.ok(rows.every(row => row.deleted && row.localOnly && !row.dirty));
    assert.doesNotMatch(JSON.stringify(rows), /private-body|private-evidence|record 2/);
    assert.equal((await ops.getAllRecords()).length, 0);
    assert.equal(domain.buildMemorySyncPushBatches(rows, 'dev').length, 0);
  } finally { await harness.cleanup(); }
});

test('manual memory sync counts every rejected operation across batches and does not retry them', async () => {
  const rows = Array.from({ length: 51 }, (_, i) => syncRecord(i + 1));
  const harness = await createMemoryStoreHarness(JSON.stringify(rows));
  try {
    let requests = 0;
    const sync = syncHarness(harness, createMemoryKv(), {
      async postMemoryBatch({ ops }) {
        requests++;
        return { results: ops.map(op => ({ opId: op.opId, uid: op.uid, status: 'rejected', reason: 'internal' })) };
      },
      async getMemoryChanges() { return { items: [], nextRev: 0, hasMore: false }; },
    });
    const result = await sync.syncMemory('manual');
    assert.equal(result.rejectedCount, 51);
    assert.equal(result.pushedBatches, 2);
    assert.equal((await sync.syncMemory('manual')).rejectedCount, 0);
    assert.equal(requests, 2);
  } finally { await harness.cleanup(); }
});
