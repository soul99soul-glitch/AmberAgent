const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');
require('tsx/cjs');
const chat = require('../main/ets/index.ts');
const load = (name, imports) => {
  const exports = {};
  const file = path.resolve(__dirname, '../../../entry/src/main/ets/platform_impl', name);
  const code = ts.transpileModule(fs.readFileSync(file, 'utf8'), { compilerOptions: {
    module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022,
  } }).outputText;
  vm.runInNewContext(code, { exports, require: name => {
    assert.ok(imports[name], name); return imports[name];
  }, Error, Promise, Map, Set, JSON, String, Date, Array }, { filename: file });
  return exports;
};

test('actual scoped subagent package setup preserves review on its replacement terminal-hook dispatcher', async () => {
  let effects = 0; let evaluations = 0;
  const review = async () => { evaluations++; return ['破坏性']; };
  const definition = chat.makeAgentTool({ name: 'file_write', description: 'write', execute: async () => {
    effects++; return [{ type: 'text', text: 'written', metadata: null }];
  } });
  const loop = { tools: [definition, chat.makeAgentTool({ name: 'recipes_list', description: 'catalog', execute: async () => [] })],
    dispatcher: new chat.AgentToolDispatcher({ autoApprovalReview: review }) };
  const scoped = load('ScopedRecipeLoop.ets', { '@amber/chat-domain': chat });
  await scoped.configureEntryScopedRecipeLoop(loop, { listInstalled: async () => [] }, null, null, review,
    { file_delete: 'deny' });
  const disabled = chat.makeAgentTool({ name: 'file_delete', description: 'delete', execute: async () => {
    assert.fail('A disabled primitive must never execute');
  } });
  const denied = await loop.dispatcher.execute({ type: 'tool', toolCallId: 'disabled', toolName: 'file_delete',
    input: '{}', output: [], metadata: null, approvalState: { type: 'approved' } }, disabled, false, true, [], 'subagent');
  assert.equal(denied.metadata.permission_trace.source, 'tool_disabled');
  const pending = await loop.dispatcher.execute({ type: 'tool', toolCallId: 'same', toolName: 'file_write', input: '{}',
    output: [], metadata: { terminal_target: 'pinned' }, approvalState: { type: 'auto' } }, definition, true, true);
  assert.equal(pending.approvalState.type, 'pending'); assert.equal(effects, 0); assert.equal(evaluations, 1);
  assert.equal(pending.metadata.terminal_target, 'pinned');
  await loop.dispatcher.execute({ ...pending, approvalState: { type: 'approved' } }, definition, true, true);
  assert.equal(effects, 1); assert.equal(evaluations, 1);
});

test('actual Entry gate binds immutable selected user task, never output/reasoning; per-run callbacks stay separate', async () => {
  const kv = chat.createMemoryKeyValueStore();
  await chat.saveJevSettings(kv, chat.makeJevSettings({ mode: 'active', autoApproval: { mode: 'active', allowToolMetadata: true, allowTaskText: true } }));
  const states = [];
  const prefs = load('AgentRuntimePrefs.ets', { '@amber/chat-domain': chat, '@kit.LocalizationKit': { i18n: {} },
    './AtomicJsonFile.ets': { sharedKvMutex: { withLock: (_key, run) => run() } } });
  const support = load('JevAutoApprovalSupport.ets', { '@amber/chat-domain': chat,
    '../di/AppContainer.ets': { getChatKvStore: () => kv }, './AgentRuntimePrefs.ets': prefs,
    './JevSupport.ets': { jevEvaluatePurpose: async (purpose, state, _questions, _signal, expectedSettings) => {
      assert.equal(expectedSettings.autoApproval.allowTaskText, true); assert.equal(expectedSettings.autoApproval.allowToolMetadata, true);
      assert.equal(purpose, 'auto_approval'); states.push(state);
      return { ok: true, shadow: false, reason: '', evaluation: { model: 'judge', usage: null,
        answers: { destructive: { kind: 'noul', probability: .9 } } } };
    } } });
  const firstMessages = [chat.makeUserMessage('first task'), chat.makeUIMessage('assistant', [
    { type: 'reasoning', reasoning: 'REASONING_SECRET', metadata: null },
    { type: 'tool', toolCallId: 'old', toolName: 'file_read', input: '{}', approvalState: { type: 'auto' }, metadata: null,
      output: [{ type: 'text', text: 'OUTPUT_SECRET', metadata: null }] }])];
  const first = support.createEntryJevAutoApprovalReview(firstMessages);
  firstMessages[0].parts[0].text = 'changed task';
  const second = support.createEntryJevAutoApprovalReview([chat.makeUserMessage('second task')]);
  const call = { type: 'tool', toolCallId: 'same', toolName: 'file_write', input: '{}', output: [], metadata: null, approvalState: { type: 'auto' } };
  const definition = chat.makeAgentTool({ name: 'file_write', description: 'write', execute: async () => [] });
  const off = await new chat.AgentToolDispatcher({ autoApprovalReview: first }).execute(call, definition, false, true);
  assert.equal(off.approvalState.type, 'auto'); assert.equal(states.length, 0);
  await prefs.updateAgentRuntimePermissions(kv, { smartRiskReviewEnabled: true });
  await new chat.AgentToolDispatcher({ autoApprovalReview: first }).execute(call, definition, true, true);
  await new chat.AgentToolDispatcher({ autoApprovalReview: second }).execute(call, definition, true, true);
  assert.equal(states.length, 2); assert.match(JSON.stringify(states[0].user_requests), /first task/);
  assert.match(JSON.stringify(states[1].user_requests), /second task/);
  assert.doesNotMatch(JSON.stringify(states), /OUTPUT_SECRET|REASONING_SECRET|changed task/);
});

test('permission mode round-trips with older versions that change only the legacy flags', async () => {
  const kv = chat.createMemoryKeyValueStore();
  const prefs = load('AgentRuntimePrefs.ets', { '@amber/chat-domain': chat, '@kit.LocalizationKit': { i18n: {} },
    './AtomicJsonFile.ets': { sharedKvMutex: { withLock: (_key, run) => run() } } });
  const key = prefs.AGENT_RUNTIME_KEY;
  await kv.put(key, JSON.stringify({ autoApproveAllToolCalls: false, autoApproveHighRiskToolCalls: true, untouched: 'keep' }));
  assert.equal((await prefs.loadAgentRuntimeSnapshot(kv)).executionMode, 'full_auto');
  assert.equal((await prefs.updateAgentRuntimePermissions(kv, { autoApproveHighRiskToolCalls: false })).executionMode, 'cautious');
  await prefs.updateAgentRuntimePermissions(kv, { executionMode: 'full_auto' });
  const saved = JSON.parse(await kv.get(key));
  assert.equal(saved.autoApproveAllToolCalls, true);
  assert.equal(saved.autoApproveHighRiskToolCalls, true);
  assert.equal(saved.untouched, 'keep');
  await kv.put(key, JSON.stringify({ ...saved, autoApproveHighRiskToolCalls: false }));
  assert.equal((await prefs.loadAgentRuntimeSnapshot(kv)).executionMode, 'standard');
  await kv.put(key, JSON.stringify({ executionMode: 'full_auto' }));
  assert.equal((await prefs.updateAgentRuntimePermissions(kv, { autoApproveHighRiskToolCalls: false })).executionMode, 'standard');
});

test('Q1: fresh install defaults to dailyAuto (standard) while existing persisted users are never silently migrated', async () => {
  const loadPrefs = () => load('AgentRuntimePrefs.ets', {
    '@amber/chat-domain': chat,
    '@kit.LocalizationKit': { i18n: {} },
    './AtomicJsonFile.ets': { sharedKvMutex: { withLock: (_key, run) => run() } },
  });
  const prefs = loadPrefs();
  const key = prefs.AGENT_RUNTIME_KEY;

  // 1. Fresh install (no KV entry) -> standard (dailyAuto)
  const freshKv = chat.createMemoryKeyValueStore();
  const freshSnap = await prefs.loadAgentRuntimeSnapshot(freshKv);
  assert.equal(freshSnap.executionMode, 'standard');
  assert.equal(freshSnap.autoApproveAllToolCalls, true);
  assert.equal(freshSnap.autoApproveHighRiskToolCalls, false);

  await prefs.seedAgentRuntimeForNewInstall(freshKv);
  await chat.saveAssistants(freshKv, [chat.makeAssistant({ name: '默认助手' })]);
  assert.equal((await prefs.loadAgentRuntimeSnapshot(freshKv)).executionMode, 'standard');

  // Toggling an unrelated setting on a fresh install preserves dailyAuto (standard)
  const afterToggle = await prefs.updateAgentRuntimePermissions(freshKv, { smartRiskReviewEnabled: true });
  assert.equal(afterToggle.executionMode, 'standard');
  assert.equal(afterToggle.autoApproveAllToolCalls, true);
  assert.equal(afterToggle.autoApproveHighRiskToolCalls, false);

  // 2. Existing user with legacy JSON lacking executionMode -> stays cautious (zero silent migration)
  const existingLegacyKv = chat.createMemoryKeyValueStore();
  await existingLegacyKv.put(key, JSON.stringify({ enableTimeReminder: true }));
  const legacySnap = await prefs.loadAgentRuntimeSnapshot(existingLegacyKv);
  assert.equal(legacySnap.executionMode, 'cautious');
  assert.equal(legacySnap.autoApproveAllToolCalls, false);
  assert.equal(legacySnap.autoApproveHighRiskToolCalls, false);

  // 3. Existing user with explicit cautious -> stays cautious even after unrelated toggle
  const existingCautiousKv = chat.createMemoryKeyValueStore();
  await existingCautiousKv.put(key, JSON.stringify({ executionMode: 'cautious', autoApproveAllToolCalls: false }));
  const cautiousAfterToggle = await prefs.updateAgentRuntimePermissions(existingCautiousKv, { smartRiskReviewEnabled: true });
  assert.equal(cautiousAfterToggle.executionMode, 'cautious');
  assert.equal(cautiousAfterToggle.autoApproveAllToolCalls, false);
});

test('Q1: a seeded assistant identifies an existing installation even without runtime preferences', async () => {
  const prefs = load('AgentRuntimePrefs.ets', { '@amber/chat-domain': chat, '@kit.LocalizationKit': {},
    './AtomicJsonFile.ets': { sharedKvMutex: { withLock: (_key, run) => run() } } });
  const kv = chat.createMemoryKeyValueStore();
  await chat.saveAssistants(kv, [chat.makeAssistant({ name: '默认助手' })]);
  assert.equal((await prefs.loadAgentRuntimeSnapshot(kv)).executionMode, 'cautious');
  assert.equal((await prefs.updateAgentSoulMarkdown(kv, 'custom')).executionMode, 'cautious');
});

test('Q1: corrupt stored preferences never enable auto approval', async () => {
  const prefs = load('AgentRuntimePrefs.ets', { '@amber/chat-domain': chat, '@kit.LocalizationKit': {},
    './AtomicJsonFile.ets': { sharedKvMutex: { withLock: (_key, run) => run() } } });
  const kv = chat.createMemoryKeyValueStore();
  await kv.put(prefs.AGENT_RUNTIME_KEY, '{');
  assert.equal((await prefs.loadAgentRuntimeSnapshot(kv)).autoApproveAllToolCalls, false);
});

test('Q1: first prompt settings write keeps the new install trust mode', async () => {
  const mutex = { sharedKvMutex: { withLock: (_key, run) => run() } };
  const prefs = load('AgentRuntimePrefs.ets', { '@amber/chat-domain': chat, '@kit.LocalizationKit': {},
    './AtomicJsonFile.ets': mutex });
  const store = load('PromptConfigStore.ets', { '@amber/chat-domain': chat, '@kit.CoreFileKit': {},
    '@kit.PerformanceAnalysisKit': {}, '@kit.ArkTS': {}, '@amber/deepread-domain': {},
    './AtomicJsonFile.ets': mutex, './AgentRuntimePrefs.ets': prefs });
  const kv = chat.createMemoryKeyValueStore();
  const port = store.createEntryAgentPromptSettingsPort(kv);
  await port.updateSubAgentSetting(chat.makeSubAgentRuntimeSetting({ enabled: true }));
  assert.equal((await prefs.loadAgentRuntimeSnapshot(kv)).executionMode, 'standard');
});
