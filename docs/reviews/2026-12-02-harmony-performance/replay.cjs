// Run from the repository root with the existing harmony/chat dev dependencies and Node 24+.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { execFileSync } = require('node:child_process');
const { DatabaseSync } = require('node:sqlite');
const { measureWindowGate } = require('./window-gate.cjs');

const median = values => [...values].sort((a, b) => a - b)[Math.floor(values.length / 2)];
const root = path.resolve('harmony');
const scenarios = ['window', 'timeline50', 'timeline2000', 'emptySweep', 'mixedSweep', 'history'];

async function prepareRevision(revision, destination) {
  const sha = execFileSync('git', ['rev-parse', '--verify', revision + '^{commit}'], { encoding: 'utf8' }).trim();
  fs.mkdirSync(destination);
  const folders = ['chat', 'deepread', 'entry'].map(name => 'harmony/' + name + '/src/main/ets');
  const archive = execFileSync('git', ['archive', sha, ...folders], { maxBuffer: 64 * 1024 * 1024 });
  execFileSync('tar', ['-xf', '-', '-C', destination], { input: archive });
  const harmony = path.join(destination, 'harmony');
  const ports = {
    '@kit.ArkData': 'export const relationalStore = globalThis.rdb',
    '@kit.PerformanceAnalysisKit': 'export const hilog = { info() {}, warn() {} }',
    './ConversationBlobStore.ets': 'export const getChatBlobPort = () => globalThis.blobs',
    './ManagedFileStore.ets': 'export const enqueueConversationFileMutation = fn => fn()',
  };
  await require(path.join(root, 'chat/node_modules/esbuild')).build({
    stdin: { resolveDir: harmony, contents: [
      "export { ChatTimelineDataSource } from './entry/src/main/ets/platform_impl/chat/ChatTimelineDataSource.ets'",
      "export { createChatRdbRepository } from './entry/src/main/ets/platform_impl/ChatRdbRepository.ets'",
      "export { projectAssistantTurns, projectVoiceCallTimeline, buildChatTimelineRows } from '@amber/chat-domain'",
    ].join('\n') },
    bundle: true, platform: 'node', format: 'cjs', outfile: path.join(destination, 'app.cjs'),
    loader: { '.ets': 'ts' }, tsconfigRaw: { compilerOptions: { experimentalDecorators: true } },
    plugins: [{ name: 'host-ports', setup(build) {
      for (const name of ['chat', 'deepread']) {
        build.onResolve({ filter: new RegExp('^@amber/' + name + '-domain$') },
          () => ({ path: path.join(harmony, name, 'src/main/ets/index.ts') }));
      }
      build.onResolve({ filter: /^@kit\.|^\.\/(ConversationBlobStore|ManagedFileStore)\.ets$/ },
        args => ({ path: args.path, namespace: 'ports' }));
      build.onLoad({ filter: /.*/, namespace: 'ports' }, args => ({ contents: ports[args.path] }));
    } }],
  });
  return sha;
}

function message(id, role, text) {
  return { id: String(id), role, createdAt: '2026-01-01T00:00:00Z', finishedAt: null,
    parts: [{ type: 'text', text, metadata: null }], annotations: [], usage: null };
}

function timeline(domain, count) {
  const nodes = Array.from({ length: count }, (_, i) => ({
    id: 'n' + i, selectIndex: 0, messages: [message(i, i % 2 ? 'user' : 'assistant', '历史正文' + i + '。内容保持原样。'.repeat(60))],
  }));
  const rows = domain.buildChatTimelineRows(nodes), source = new domain.ChatTimelineDataSource();
  const compacts = [], ledger = { episodes: [] }, active = new Set();
  const starts = source.totalCount();
  let frame = 0;
  const publish = () => source.sync(rows, [message('live', 'assistant', '回复'.repeat(++frame))], null, '',
    () => 0, ledger, domain.projectAssistantTurns, active, domain.projectVoiceCallTimeline, compacts);
  global.gc();
  const emptyHeap = process.memoryUsage().heapUsed;
  publish();
  for (let i = count - 20; i <= count; i++) void source.getData(i).viewState;
  global.gc();
  const retainedBytes = process.memoryUsage().heapUsed - emptyHeap;
  const slot = source.getData(count);
  for (let i = 0; i < 20; i++) publish();
  const times = [];
  for (let round = 0; round < 7; round++) {
    const t = performance.now();
    for (let i = 0; i < 48; i++) publish();
    times.push((performance.now() - t) / 48);
  }
  assert.equal(starts, 0);
  assert.strictEqual(source.getData(count), slot);
  assert.equal(slot.message.parts[0].text, '回复'.repeat(frame));
  return { retainedBytes, msPerFrame: median(times) };
}

function makeDatabase(dir) {
  const db = new DatabaseSync(path.join(dir, 'archive.sqlite'));
  db.exec(`CREATE TABLE conversation(id, assistant_id, title, create_at, update_at, suggestions, is_pinned, auto_approve_tools);
    CREATE TABLE message_node(id, conversation_id, node_index INTEGER, messages, select_index INTEGER);
    CREATE INDEX node_index_idx ON message_node(conversation_id, node_index);
    INSERT INTO conversation VALUES ('c','a','main',0,0,'[]',0,0); BEGIN;`);
  const insert = db.prepare('INSERT INTO message_node VALUES (?, ?, ?, ?, 0)');
  for (let i = 0; i < 12000; i++) {
    const msg = message(i, i % 2 ? 'user' : 'assistant', 'Archive entry ' + i + '. ' + '历史聊天与附件。'.repeat(80));
    if (i === 9000) msg.parts.push({ type: 'image', url: 'blob://' + 'a'.repeat(64), metadata: null });
    insert.run('n' + i, i < 8000 ? 'c' : 'other', i < 8000 ? i : i - 8000, JSON.stringify([msg]));
  }
  db.exec('COMMIT');
  db.close();
}

class Predicates {
  constructor(table) { this.table = table; }
  equalTo(key, val) { this.key = key; this.val = val; }
  orderByAsc(column) { this.order = column; }
  limitAs(count) { this.limit = count; }
  offsetAs(count) { this.offset = count; }
}

async function readArchive(domain, dir, scenario) {
  const db = new DatabaseSync(path.join(dir, 'archive.sqlite'), { readOnly: true });
  const repo = domain.createChatRdbRepository(), removed = [];
  let rows = 0;
  const cursor = (sql, args = []) => {
    const statement = db.prepare(sql);
    statement.setReturnArrays(true);
    const iter = statement.iterate(...args);
    let row;
    return {
      goToNextRow() { const entry = iter.next(); row = entry.value; if (!entry.done) rows++; return !entry.done; },
      getLong: i => row[i], getString: i => row[i], close: () => iter.return(),
    };
  };
  repo.store = {
    querySql: async (sql, args) => cursor(sql, args),
    query: async (pred, cols) => {
      let sql = 'SELECT ' + cols.join(',') + ' FROM ' + pred.table;
      if (pred.key) sql += ' WHERE ' + pred.key + ' = ?';
      if (pred.order) sql += ' ORDER BY ' + pred.order;
      if (pred.limit) sql += ' LIMIT ' + pred.limit + ' OFFSET ' + (pred.offset ?? 0);
      return cursor(sql, pred.key ? [pred.val] : []);
    },
  };
  global.blobs = { list: async () => scenario === 'mixedSweep' ? ['a'.repeat(64), 'b'.repeat(64)] : [],
    read: async () => null, remove: async hash => removed.push(hash) };
  global.gc();
  const t = performance.now();
  if (scenario !== 'history') {
    await repo.sweepOrphanBlobs(repo.store);
    const ms = performance.now() - t;
    assert.deepEqual(removed, scenario === 'mixedSweep' ? ['b'.repeat(64)] : []);
    db.close();
    return { ms, rows, peakRssKiB: process.resourceUsage().maxRSS };
  }
  const conv = await repo.getById('c');
  const openMs = performance.now() - t, peakOpenRssKiB = process.resourceUsage().maxRSS;
  assert.equal(conv.messageNodes.length, 8000);
  const pageTimes = [];
  for (let round = 0; round < 7; round++) {
    const start = performance.now();
    for (let i = 0; i < 80; i++) {
      const page = await repo.getConversationNodePage('c', i * 50, 50);
      assert.equal(page.oldestLoadedIndex, i * 50);
      assert.equal(page.nodes.length, 50);
    }
    pageTimes.push((performance.now() - start) / 80);
  }
  db.close();
  return { openMs, peakOpenRssKiB, pageMs: median(pageTimes) };
}

async function main() {
  const args = process.argv.slice(2);
  if (args[0] === '--sample') {
    const [, dir, version, scenario] = args;
    global.Observed = cls => cls;
    global.rdb = { RdbPredicates: Predicates };
    const tree = path.join(dir, version);
    if (scenario === 'window') return measureWindowGate(path.join(tree, 'harmony'), root);
    const domain = require(path.join(tree, 'app.cjs'));
    if (scenario.startsWith('timeline')) return timeline(domain, Number(scenario.slice('timeline'.length)));
    return readArchive(domain, dir, scenario);
  }
  const [before = '1cb56672c', after = 'HEAD'] = args;
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'amber-harmony-perf-'));
  try {
    const revisions = {};
    revisions.before = await prepareRevision(before, path.join(dir, 'before'));
    revisions.after = await prepareRevision(after, path.join(dir, 'after'));
    makeDatabase(dir);
    const runs = [];
    for (let round = 0; round < 5; round++) {
      for (const scenario of scenarios) {
        for (const version of round % 2 === 0 ? ['before', 'after'] : ['after', 'before']) {
          const output = execFileSync(process.execPath, ['--expose-gc', __filename, '--sample', dir, version, scenario]);
          runs.push({ round, scenario, version, ...JSON.parse(output) });
        }
      }
    }
    return { revisions, node: process.version, arch: process.arch, runs };
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

main().then(result => console.log(JSON.stringify(result, null, 2))).catch(error => {
  console.error(error);
  process.exitCode = 1;
});
