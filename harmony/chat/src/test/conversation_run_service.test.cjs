// Actual Entry service/controller/restore guard and Chat engine; only host ports are controlled.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');
const root = path.resolve(__dirname, '../../..');
const entry = path.join(root, 'entry/src/main/ets/platform_impl');
const clone = value => JSON.parse(JSON.stringify(value));
const deferred = () => {
  let resolve, reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};
const turn = () => new Promise(resolve => setImmediate(resolve));

test('a new human turn resets relay hops and preserves mid-stream cron results and reaction withdrawals', { timeout: 5000 }, async () => {
  const f = await serviceFixture(['A']);
  const d = f.domain;
  const relay = d.makeUIMessage('user', [{
    type: 'text', text: 'previous relay', metadata: { [d.BOT_RELAY_HOP_METADATA_KEY]: 2 },
  }]);
  const seed = d.makeConversation('A', [d.toMessageNode(relay), d.toMessageNode(d.makeAssistantMessage('Earlier reply'))]);
  await f.memory.save(d.applyLocalAgentReactionToConversation(seed, relay.id, '👍').conversation);
  const off = f.service.subscribe('A', () => {});
  const handle = f.service.send('A', d.makeUserMessage('New human question').parts);
  const response = await f.providerFor('A').next(0);
  assert.equal(f.contexts.get('A').at(-1).openingRelayHop, 0);
  response.emit('Starting');
  await f.service.mutateStoredConversation('A', latest =>
    d.applyLocalAgentReactionToConversation(latest, relay.id, null).conversation);
  await f.service.mutateStoredConversation('A', latest =>
    d.projectLocalProactiveResultToConversation(latest, {
      targetConversationId: 'A', sourceConversationId: 'cron', projectionKey: 'cron:test:run:1',
      taskTitle: 'Morning update', replyText: 'New cron result',
    }).conversation);
  response.emit(' and finishing');
  response.finish();
  await handle.done;
  const messages = d.currentMessages(await f.memory.getById('A'));
  assert.equal(messages.find(message => message.id === relay.id).reactions, undefined);
  assert.equal(messages.filter(d.isLocalProactiveResult).length, 1);
  assert.ok(messages.some(message => d.toText(message) === 'Starting and finishing'));
  off();
});

test('failed generation commits the latest tail below checkpoint growth threshold', { timeout: 5000 }, async () => {
  const { domain, memory, service, providerFor } = await serviceFixture(['A']);
  const off = service.subscribe('A', () => {});
  const run = service.send('A', domain.makeUserMessage('failure question').parts);
  const rejected = assert.rejects(run.done, /provider terminal failure/);
  const request = await providerFor('A').next(0);
  request.emit('first'); await turn();
  assert.match(domain.toText(domain.currentMessages(await memory.getById('A')).at(-1)), /first/);
  request.emit(' latest'); request.fail(new Error('provider terminal failure'));
  await rejected;
  assert.equal(domain.toText(domain.currentMessages(await memory.getById('A')).at(-1)), 'first latest');
  assert.equal(service.snapshot('A').phase, 'failed');
  assert.match(service.snapshot('A').errorMsg, /provider terminal failure/);
  off();
});

test('assistant tool regeneration keeps every original branch and following node on intermediate saves and failure', { timeout: 5000 }, async () => {
  const f = await serviceFixture(['A']); const d = f.domain;
  const target = d.makeMessageNode([d.makeAssistantMessage('original answer'), d.makeAssistantMessage('selected answer')], 1);
  const nodes = [d.toMessageNode(d.makeUserMessage('original question')), target,
    d.toMessageNode(d.makeUserMessage('later question')), d.toMessageNode(d.makeAssistantMessage('later answer'))];
  await f.memory.save(d.makeConversation('A', nodes));
  const off = f.service.subscribe('A', () => {});
  f.toolsByConversation.set('A', [d.makeAgentTool({ name: 'file_read', description: 'read',
    execute: async () => [{ type: 'text', text: 'read result', metadata: null }] })]);
  const handle = f.service.regenerate('A', target.id);
  const rejected = assert.rejects(handle.done, /second request failed/);
  const first = await f.providerFor('A').next(0);
  first.emitParts([{ type: 'tool', toolCallId: 'read-call', toolName: 'file_read', input: '{}',
    output: [], approvalState: { type: 'auto' }, metadata: null }]);
  first.finish();
  const second = await f.providerFor('A').next(1);
  const assertRetained = async () => {
    const saved = await f.memory.getById('A');
    assert.deepEqual(saved.messageNodes.map(node => node.id), nodes.map(node => node.id));
    assert.deepEqual(saved.messageNodes[1].messages.slice(0, 2), target.messages);
    assert.deepEqual(saved.messageNodes.slice(2), nodes.slice(2));
    assert.equal(saved.messageNodes[1].messages.length, 3);
    return saved;
  };
  await assertRetained();
  second.emit('partial second response'); second.fail(new Error('second request failed'));
  await rejected;
  const saved = await assertRetained();
  assert.equal(d.currentMessages(saved)[1].parts.filter(part => part.type === 'text').map(part => part.text).join(''),
    'partial second response');
  assert.equal(f.service.snapshot('A').phase, 'failed');
  off();
});

test('approval of a regenerated historical answer resumes its branch and retains later conversation', { timeout: 5000 }, async () => {
  const f = await serviceFixture(['A']); const d = f.domain; let executed = 0;
  const nodes = [d.toMessageNode(d.makeUserMessage('original question')),
    d.toMessageNode(d.makeAssistantMessage('original answer')),
    d.toMessageNode(d.makeUserMessage('later question')), d.toMessageNode(d.makeAssistantMessage('later answer'))];
  await f.memory.save(d.makeConversation('A', nodes));
  const off = f.service.subscribe('A', () => {});
  f.toolsByConversation.set('A', [d.makeAgentTool({ name: 'file_write', description: 'write', needsApproval: true,
    execute: async () => { executed++; return [{ type: 'text', text: 'written', metadata: null }]; } })]);
  const handle = f.service.regenerate('A', nodes[1].id);
  const first = await f.providerFor('A').next(0);
  first.emitParts([{ type: 'tool', toolCallId: 'write-call', toolName: 'file_write', input: '{}',
    output: [], approvalState: { type: 'auto' }, metadata: null }]);
  first.finish(); await handle.done;
  assert.equal(f.service.snapshot('A').phase, 'awaiting_approval');
  assert.equal(f.service.snapshot('A').awaitingTools, true);
  const before = await f.memory.getById('A');
  const selected = d.currentMessages(before)[1];
  const approval = f.service.verdict('A', 'write-call', { kind: 'approved' }, { messageId: selected.id, partIndex: 0 });
  const resumed = await f.providerFor('A').next(1);
  assert.equal(executed, 1);
  assert.ok(!resumed.messages.some(message => d.toText(message).includes('later question')));
  assert.equal(f.service.snapshot('A').regenNodeId, nodes[1].id);
  resumed.emit('completed original task'); resumed.finish(); await approval.done;
  const saved = await f.memory.getById('A');
  assert.deepEqual(saved.messageNodes.slice(2), nodes.slice(2));
  assert.equal(saved.messageNodes[1].messages.length, 2, 'resume updates the selected branch without adding another alternative');
  assert.equal(d.currentMessages(saved)[1].parts.filter(part => part.type === 'text').map(part => part.text).join(''),
    'completed original task');
  assert.equal(d.toText(saved.messageNodes[1].messages[0]), 'original answer');
  assert.equal(f.service.snapshot('A').awaitingTools, false);
  off();
});

test('cancelling a regenerated branch with STEER preserves later nodes and does not duplicate checkpoint inserts', { timeout: 5000 }, async () => {
  const f = await serviceFixture(['A']); const d = f.domain;
  const nodes = [d.toMessageNode(d.makeUserMessage('original question')),
    d.toMessageNode(d.makeAssistantMessage('original answer')),
    d.toMessageNode(d.makeUserMessage('later question')), d.toMessageNode(d.makeAssistantMessage('later answer'))];
  await f.memory.save(d.makeConversation('A', nodes));
  const off = f.service.subscribe('A', () => {});
  f.toolsByConversation.set('A', [d.makeAgentTool({ name: 'file_read', description: 'read',
    execute: async () => [{ type: 'text', text: 'read result', metadata: null }] })]);
  const handle = f.service.regenerate('A', nodes[1].id);
  const first = await f.providerFor('A').next(0);
  await f.service.enqueue('A', d.makeUserMessage('steer this branch').parts, true, 'STEER');
  first.emitParts([{ type: 'tool', toolCallId: 'read-call', toolName: 'file_read', input: '{}',
    output: [], approvalState: { type: 'auto' }, metadata: null }]);
  first.finish();
  const second = await f.providerFor('A').next(1);
  const active = d.currentMessages(f.contexts.get('A').at(-1).activeConversation()).map(d.toText);
  assert.ok(active.includes('steer this branch'));
  assert.ok(!active.includes('later question'));
  for (let checkpoint = 0; checkpoint < 2; checkpoint++) {
    second.emit('x'.repeat(600)); await turn();
    const saved = await f.memory.getById('A');
    assert.equal(saved.messageNodes.length, 6);
    assert.equal(d.currentMessages(saved).filter(message => d.toText(message) === 'steer this branch').length, 1);
    assert.deepEqual(saved.messageNodes.slice(-2), nodes.slice(-2));
  }
  f.service.cancel('A', handle.runId); await handle.done;
  const saved = await f.memory.getById('A');
  assert.equal(saved.messageNodes.length, 6);
  assert.deepEqual(saved.messageNodes.slice(-2), nodes.slice(-2));
  assert.equal(d.toText(saved.messageNodes[1].messages[0]), 'original answer');
  assert.equal(f.service.snapshot('A').phase, 'cancelled');
  off();
});

for (const terminal of ['cancel', 'failure']) {
  test(`${terminal} after a regenerated STEER tool preserves the suffix and closes only cancelled work`, { timeout: 5000 }, async () => {
    const f = await serviceFixture(['A']); const d = f.domain; let writes = 0;
    const nodes = [d.toMessageNode(d.makeUserMessage('original question')),
      d.toMessageNode(d.makeAssistantMessage('original answer')),
      d.toMessageNode(d.makeUserMessage('later question')), d.toMessageNode(d.makeAssistantMessage('later answer'))];
    await f.memory.save(d.makeConversation('A', nodes));
    const off = f.service.subscribe('A', () => {});
    f.toolsByConversation.set('A', [d.makeAgentTool({ name: 'file_read', description: 'read',
      execute: async () => [{ type: 'text', text: 'read result', metadata: null }] }),
    d.makeAgentTool({ name: 'file_write', description: 'write', needsApproval: true,
      execute: async () => { writes++; return [{ type: 'text', text: 'written', metadata: null }]; } })]);
    const handle = f.service.regenerate('A', nodes[1].id);
    const rejected = terminal === 'failure' ? assert.rejects(handle.done, /second request failed/) : null;
    const first = await f.providerFor('A').next(0);
    await f.service.enqueue('A', d.makeUserMessage('steer this branch').parts, true, 'STEER');
    first.emitParts([{ type: 'tool', toolCallId: 'read-call', toolName: 'file_read', input: '{}',
      output: [], approvalState: { type: 'auto' }, metadata: null }]);
    first.finish();
    const second = await f.providerFor('A').next(1);
    second.emitParts([{ type: 'tool', toolCallId: 'write-call', toolName: 'file_write', input: '{}',
      output: [], approvalState: { type: 'auto' }, metadata: null }]);
    await turn();
    if (terminal === 'cancel') { f.service.cancel('A', handle.runId); await handle.done; }
    else { second.fail(new Error('second request failed')); await rejected; }
    const saved = await f.memory.getById('A');
    const activeTail = d.currentMessages(saved)[3];
    const write = activeTail.parts.find(part => part.type === 'tool' && part.toolCallId === 'write-call');
    assert.equal(writes, 0);
    assert.deepEqual(saved.messageNodes.slice(-2), nodes.slice(-2));
    assert.deepEqual(saved.messageNodes[1].messages[0], nodes[1].messages[0]);
    assert.equal(saved.messageNodes[1].messages[1].parts.find(part => part.type === 'tool').output[0].text, 'read result');
    assert.equal(f.service.snapshot('A').phase, terminal === 'cancel' ? 'cancelled' : 'failed');
    if (terminal === 'cancel') {
      assert.equal(write.approvalState.type, 'denied');
      assert.equal(JSON.parse(write.output[0].text).status, 'cancelled');
      assert.ok(activeTail.finishedAt !== null);
      assert.equal(f.service.snapshot('A').awaitingTools, false);
    } else {
      assert.deepEqual(write.approvalState, { type: 'auto' });
      assert.deepEqual(write.output, []);
      assert.match(f.service.snapshot('A').errorMsg, /second request failed/);
    }
    off();
  });
}

function loadEntry(filename, imports, storage, cache = new Map()) {
  const full = path.resolve(entry, filename);
  if (cache.has(full)) return cache.get(full);
  const exports = {}; cache.set(full, exports);
  const source = ts.transpileModule(fs.readFileSync(full, 'utf8'), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  }).outputText;
  const requireEntry = name => {
    if (Object.prototype.hasOwnProperty.call(imports, name)) return imports[name];
    if (name === './GenUiMedia.ets' || name === './EntryAbortController.ets' || name === './ConversationRunGuard.ets'
      || name === './GenerationProgressTracker.ets' || name === './ChatVisualWeatherFixture.ets'
      || name === './ChatSmartUiComponentFixture.ets' || name === './ConversationRunAuxiliary.ets') {
      return loadEntry(name, imports, storage, cache);
    }
    if (name === './SSHForegroundApproval.ets') {
      return { assertSSHForegroundApproval: async () => {} };
    }
    if (name === './AgentRuntimePrefs.ets') {
      return { systemLanguage: () => 'zh-CN' };
    }
    if (name === './SpecialistBotRuntime.ets') {
      return { recordSpecialistBotReply: async () => {} };
    }
    throw new Error('Unexpected Entry dependency: ' + name);
  };
  vm.runInNewContext(source, { exports, require: requireEntry, AppStorage: storage,
    Error, Promise, Map, Set, Math, Number, JSON, String, Date, console, setTimeout, clearTimeout }, { filename: full });
  return exports;
}

async function serviceFixture(initialIds = ['A', 'B'], options = {}) {
  const domain = await import('../main/ets/index.ts');
  const memory = domain.createMemoryConversationRepository();
  const kv = domain.createMemoryKeyValueStore();
  for (const id of initialIds) await memory.save(domain.makeConversation(id));
  const values = new Map([['abilityContext', {}]]), generating = [], stoppedKeepAlive = [];
  const storage = { get: key => values.get(key), setOrCreate: (key, value) => {
    values.set(key, value); if (key === 'chatGenerating') generating.push(value);
  } };
  const textOf = conversation => domain.currentMessages(conversation).map(message => message.parts
    .filter(part => part.type === 'text').map(part => part.text).join('')).join('|');
  const userCount = (conversation, text) => domain.currentMessages(conversation).filter(message =>
    message.role === 'user' && message.parts.some(part => part.type === 'text' && part.text === text)).length;
  const writeEvents = [], writing = new Map(), maximum = new Map();
  let saveGate = null, saveFault = null;
  const repository = { ...memory, save: async (conversation, beforeCommit) => {
    const value = clone(conversation), id = value.id;
    const active = (writing.get(id) ?? 0) + 1; writing.set(id, active);
    maximum.set(id, Math.max(maximum.get(id) ?? 0, active));
    writeEvents.push({ event: 'start', id, text: textOf(value) });
    try {
      if (saveGate?.matches(value)) { const gate = saveGate; saveGate = null; gate.entered.resolve(); await gate.release.promise; }
      if (saveFault?.matches(value)) { const fault = saveFault; saveFault = null; throw new Error(fault.message); }
      await memory.save(value, beforeCommit); writeEvents.push({ event: 'committed', id, text: textOf(value) });
    } catch (error) { writeEvents.push({ event: 'rejected', id, text: textOf(value) }); throw error; }
    finally { writing.set(id, active - 1); }
  } };
  const providers = new Map(), contexts = new Map(), toolsByConversation = new Map();
  const providerFor = id => {
    if (providers.has(id)) return providers.get(id);
    const requests = [], waiters = new Map();
    const provider = {
      requests,
      next: index => { if (requests[index]) return Promise.resolve(requests[index]);
        const waiting = deferred(); waiters.set(index, waiting); return waiting.promise; },
      streamText: (messages, onChunk, opts) => {
        const completed = deferred(); const index = requests.length;
        const request = { messages: clone(messages), tools: opts.tools, signal: opts.signal, done: completed.promise,
          emit: text => onChunk({ id: id + '-chunk-' + index, model: id + '-model', usage: null,
            choices: [{ index: 0, delta: domain.makeAssistantMessage(text), message: null, finishReason: null }] }),
          emitParts: parts => onChunk({ id: id + '-chunk-' + index, model: id + '-model', usage: null,
            choices: [{ index: 0, delta: domain.makeUIMessage('assistant', parts), message: null, finishReason: null }] }),
          finish: () => { opts.onDataEnd?.(); completed.resolve(); },
          fail: error => completed.reject(error) };
        requests.push(request); waiters.get(index)?.resolve(request);
        const abort = () => completed.reject(new Error(id + ' request cancelled'));
        opts.signal.addEventListener('abort', abort);
        return completed.promise.finally(() => opts.signal.removeEventListener('abort', abort));
      },
    };
    providers.set(id, provider); return provider;
  };
  const liveRuns = new Set();
  const assistantFor = id => domain.makeAssistant({ id, name: id + ' assistant', localTools: [], regexes: options.regexes ?? [] });
  const compactPort = { compactConversationNow: options.compact ?? (async () => ({
    status: 'completed', message: '已压缩', summary: '摘要', compacts: [], contextWindowTokens: 16000,
  })) };
  const documentPort = { materializeDocumentParts: options.documents ?? (async parts => parts),
    materializeConversationDocuments: async conversation => conversation };
  const imports = {
    BuildProfile: { default: { DEBUG: true }, DEBUG: true },
    '@amber/chat-domain': domain,
    '@kit.CoreFileKit': {},
    '@kit.ArkTS': { util: { TextEncoder: { create: () => ({ encodeInto: text => new TextEncoder().encode(text) }) } } },
    './BackgroundGenerationKeepAlive.ets': { reportGenerationProgress: (context, progress) => {
      if (progress.generationActive) liveRuns.add(progress.runId);
      else { liveRuns.delete(progress.runId); if (liveRuns.size === 0) stoppedKeepAlive.push(context); }
    } },
    './JevCompletionSupport.ets': { evaluateJevCompletion: options.completion ?? (async () => null) },
    './JevApprovalTriage.ets': { cancelJevApprovalTriage: () => {}, scheduleJevApprovalTriage: () => {} },
    './ContextCompactionSupport.ets': compactPort,
    './DocumentAttachmentSupport.ets': documentPort,
    './ConversationBrowserGuard.ets': { releaseConversationBrowserRun: () => {} },
    './NativePluginJsTransport.ets': { cancelNativePluginJsConversation: () => {} },
    './CrossDeviceContinuityRuntime.ets': {
      findReplyingRoundtripForConversation: async () => null,
      readPendingConversationContinuity: async id => options.continuities?.get(id) ?? null,
      markContinuityAutoGreeted: async (id, continuityId) => {
        const active = options.continuities?.get(id);
        if (active?.continuityId === continuityId) options.continuities.set(id, { ...active, autoGreeted: true });
      },
      clearPendingConversationContinuity: async id => { options.continuities?.delete(id); },
      getCrossDeviceContinuityRuntime: () => ({ recordWakeupWhisper() {} }),
    },
    './ConversationRunDependencies.ets': {
      prepareConversationSeed: async conversation => ({ runtime: {
        assistant: assistantFor(conversation.id),
        resolvedChoice: options.choice,
        params: { model: { modelId: conversation.id + '-model' } }, modelContextWindowTokens: 16000 } }),
      buildConversationTurnDeps: context => {
        const previous = contexts.get(context.conversationId) ?? []; previous.push(context); contexts.set(context.conversationId, previous);
        return { assistant: context.seed.runtime.assistant, inputTransformers: [], outputTransformers: [],
          provider: providerFor(context.conversationId), abortSignal: context.signal,
          store: { save: conversation => context.save(conversation) }, flushIntervalMs: 0,
          retrySetting: domain.makeGenerationRetrySetting({ enabled: false }) };
      },
    },
    './ConversationRunTools.ets': { buildConversationToolLoop: async context => ({ tools: toolsByConversation.get(context.conversationId) ?? [],
      dispatcher: options.autoReviewFactory ? new domain.AgentToolDispatcher({ autoApprovalReview: options.autoReviewFactory(context, domain, kv) }) : undefined,
      autoApproveTools: options.autoReviewFactory !== undefined, autoApproveHighRiskTools: options.autoReviewFactory !== undefined,
      consumeSteerMessages: () => context.consumeSteer(),
      makeProviderForStep: tools => {
        options.stepTools?.push(tools.map(tool => tool.name));
        return providerFor(context.conversationId);
      } }) },
    '@kit.PerformanceAnalysisKit': { hilog: {} },
    './AgentRuntimePrefs.ets': {},
    './SpecialistBotRuntime.ets': { recordSpecialistBotReply() {} },
  };
  const entryCache = new Map();
  const { ConversationRunService } = loadEntry('ConversationRunService.ets', imports, storage, entryCache);
  const guard = loadEntry('ConversationRunGuard.ets', imports, storage, entryCache);
  const service = new ConversationRunService({
    repository, kv, compactStore: { getCompacts: async () => [], deleteByConversation: async () => {} },
    loadAssistants: async () => [assistantFor('default')],
  }, {
    prepareSeed: async conversation => {
      if (options.seedGate) {
        options.seedGate.entered.resolve();
        await options.seedGate.release.promise;
      }
      return imports['./ConversationRunDependencies.ets'].prepareConversationSeed(conversation);
    },
    buildTurnDeps: imports['./ConversationRunDependencies.ets'].buildConversationTurnDeps,
    buildToolLoop: imports['./ConversationRunTools.ets'].buildConversationToolLoop,
    completeAuxiliary: () => {},
    compactConversation: compactPort.compactConversationNow,
    evaluateCompletion: imports['./JevCompletionSupport.ets'].evaluateJevCompletion,
    scheduleApprovalTriage: imports['./JevApprovalTriage.ets'].scheduleJevApprovalTriage,
    cancelApprovalTriage: imports['./JevApprovalTriage.ets'].cancelJevApprovalTriage,
    ...documentPort,
  });
  return { domain, memory, kv, service, guard, values, generating, stoppedKeepAlive, providerFor, contexts, textOf, userCount, maximum, writeEvents, toolsByConversation,
    setSaveGate: value => { saveGate = value; }, setSaveFault: value => { saveFault = value; } };
}

test('handoff greeting waits for the active turn and sends no tools or persisted user trigger', { timeout: 5000 }, async () => {
  const continuities = new Map();
  const f = await serviceFixture(['A'], { continuities });
  const off = f.service.subscribe('A', () => {});
  try {
    const turnHandle = f.service.send('A', f.domain.makeUserMessage('上一轮').parts);
    const normalRequest = await f.providerFor('A').next(0);
    continuities.set('A', { continuityId: 'handoff:test', sourceDeviceName: 'iPhone', autoGreeted: false });
    await Promise.all([
      f.service.enqueueHandoffAutoGreet('A', 'handoff:test', 'iPhone'),
      f.service.enqueueHandoffAutoGreet('A', 'handoff:test', 'iPhone'),
    ]);
    assert.equal(f.providerFor('A').requests.length, 1);
    normalRequest.emit('上一轮完成');
    normalRequest.finish();
    await turnHandle.done;
    const greeting = await f.providerFor('A').next(1);
    assert.equal(greeting.tools?.length ?? 0, 0);
    assert.match(f.domain.toText(greeting.messages.at(-1)), /internal:handoff_open/);
    greeting.emit('刚才已经确认设计，下一步可以看实现。');
    greeting.finish();
    await turn();
    assert.equal(continuities.get('A').autoGreeted, true);
    await f.service.enqueueHandoffAutoGreet('A', 'handoff:test', 'iPhone');
    assert.equal(f.providerFor('A').requests.length, 2);
    const saved = f.domain.currentMessages(await f.memory.getById('A'));
    assert.deepEqual(saved.map(message => message.role), ['user', 'assistant', 'assistant']);
    assert.equal(f.domain.toText(saved.at(-1)), '刚才已经确认设计，下一步可以看实现。');
  } finally {
    off();
  }
});

test('debug visual replay uses the real service subscription without provider or RDB writes', { timeout: 5000 }, async () => {
  const f = await serviceFixture([]);
  const id = '__amber_debug_visual__-Replay1';
  const initial = f.domain.makeConversation(id, [f.domain.toMessageNode(f.domain.makeUserMessage('visual fixture'))]);
  const answer = f.domain.makeAssistantMessage('final visual fixture'); answer.id = 'debug-answer';
  const final = f.domain.patchConversation(initial, {
    messageNodes: initial.messageNodes.concat([f.domain.toMessageNode(answer)]),
  });
  const frames = ['partial one', 'partial one and two'].map(text => {
    const message = f.domain.makeAssistantMessage(text); message.id = 'debug-answer'; return message;
  });
  const snapshots = [];
  const off = f.service.subscribe(id, snapshot => snapshots.push(clone(snapshot)));
  const handle = f.service.replayDebugVisual(initial, frames, final, 0);
  assert.throws(() => f.service.replayDebugVisual(initial, frames, final, 0), /已登记|正在运行/);
  await handle.done;

  const terminal = f.service.snapshot(id);
  assert.equal(await f.memory.getById(id), null, 'replay must stay out of the conversation repository');
  assert.equal(f.providerFor(id).requests.length, 0, 'replay must not call a provider');
  assert.equal(terminal.phase, 'completed');
  assert.equal(terminal.sending, false);
  assert.equal(terminal.streamingTail.length, 0);
  assert.equal(f.domain.toText(f.domain.currentMessages(terminal.conversation).at(-1)), 'final visual fixture');
  assert.ok(snapshots.some(snapshot => snapshot.sending && snapshot.streamingTail.length === 1 &&
    f.domain.toText(snapshot.streamingTail[0]) === 'partial one'));
  assert.ok(snapshots.some(snapshot => snapshot.sending && snapshot.streamingTail.length === 1 &&
    f.domain.toText(snapshot.streamingTail[0]) === 'partial one and two'));
  off();
  assert.equal(f.service.snapshot(id), null, 'idle debug session should release after the subscriber leaves');
});

test('debug visual fixture MiniApp HTML passes the real validator', async () => {
  const domain = await import('../main/ets/index.ts');
  const fixture = loadEntry('ChatVisualFixture.ets', {
    BuildProfile: { default: { DEBUG: true }, DEBUG: true },
    '@amber/chat-domain': domain,
    '@kit.AbilityKit': {},
    '@kit.PerformanceAnalysisKit': { hilog: { info: () => {}, error: () => {} } },
    '../di/AppContainer.ets': { getConversationRunService: () => ({}) },
    './ConversationRunService.ets': { DEBUG_VISUAL_CONVERSATION_PREFIX: '__amber_debug_visual__-' },
    './MiniAppPlatform.ets': { getMiniAppPlatform: async () => { throw new Error('unused'); } },
  }, {}, new Map());
  domain.validateMiniAppHtml(fixture.debugVisualMiniAppHtml());
});

test('manual compact excludes runs/restores and pending restore atomically takes only an undispatched item', { timeout: 5000 }, async () => {
  const gate = deferred();
  const { service, guard, domain, providerFor } = await serviceFixture(['A'], { compact: () => gate.promise });
  const off = service.subscribe('A', () => {});
  const compact = service.compact('A');
  assert.equal(service.isBusy('A'), true);
  assert.equal(guard.isConversationCompacting('A'), true);
  assert.throws(() => service.send('A', domain.makeUserMessage('blocked').parts), /仍在运行/);
  assert.throws(() => guard.beginConversationRestore(['A']), /仍在生成或恢复/);
  await assert.rejects(service.compact('A'), /生成或压缩/);
  await service.enqueue('A', domain.makeUserMessage('restore me').parts, true);
  const queued = service.pending('A')[0];
  assert.equal(await service.takePending('A', queued.id, () => false), null);
  assert.equal(service.pending('A')[0].id, queued.id);
  const taken = await service.takePending('A', queued.id);
  assert.equal(taken.id, queued.id);
  assert.equal(await service.takePending('A', queued.id), null);
  assert.equal(service.pending('A').length, 0);
  gate.resolve({ status: 'completed', message: '已压缩', summary: 'visible summary', compacts: [], contextWindowTokens: 16000 });
  assert.equal((await compact).summary, 'visible summary');
  assert.equal(service.isBusy('A'), false);
  assert.equal(guard.isConversationCompacting('A'), false);
  assert.equal(service.snapshot('A').compactActiveCount, 0);
  assert.equal(providerFor('A').requests.length, 0);
  const releaseAuto = guard.beginConversationCompaction('A');
  await assert.rejects(service.compact('A'), /生成或压缩/);
  releaseAuto();
  off();
});

test('editing checks retained media and delivers newly selected attachments in the edited branch', async () => {
  const d = await import('../main/ets/index.ts');
  const choice = { model: d.makeProviderModel({ modelId: 'test', inputModalities: ['text', 'audio'] }),
    provider: d.makeProviderSettingGoogle({ id: 'google' }) };
  const f = await serviceFixture(['A'], { choice });
  const video = { type: 'video', mime: 'video/mp4', url: 'file:///clip.mp4', metadata: { fileSizeBytes: 3 } };
  const audio = { kind: 'audio', mime: 'audio/mpeg', url: 'file:///new.mp3', fileName: 'new.mp3', fileSizeBytes: 4 };
  const message = d.makeUIMessage('user', [...d.makeUserMessage('original').parts, video]);
  const node = d.toMessageNode(message);
  const conversation = d.makeConversation('A', [node]);
  await f.memory.save(conversation);
  const { loadChatComposerSession } = require('../../../entry/src/test/chat_composer_fixture.cjs');
  const Composer = loadChatComposerSession(d, { attachmentIO: { checkLocalMediaReadable: url => url === video.url ? 3 : 4 } });
  const composer = new Composer();
  const errors = [], commands = [];
  composer.start({
    currentConversation: () => conversation, isSending: () => false,
    resolveChoice: async () => choice, loadOcrSeed: async () => null, error: msg => errors.push(msg),
    continuationCurrent: () => true, dismissKeyboard() {}, submit: cmd => { commands.push(cmd); return true; },
  });
  composer.startEditMessage({ nodeId: node.id, message });
  composer.setInputText('edited');
  composer.pendingMedia = [audio];
  await composer.send();
  assert.equal(commands.length, 0);
  assert.match(errors[0], /视频输入能力/);
  assert.equal(composer.inputText, 'edited');
  assert.deepEqual(composer.pendingMedia, [audio]);
  choice.model.inputModalities.push('video');
  await composer.send();
  assert.equal(commands.length, 1);
  assert.equal(composer.pendingMedia.length, 0);
  const run = f.service.start('A', commands[0]);
  const request = await f.providerFor('A').next(0);
  request.emit('ok'); request.finish(); await run.done;
  const saved = (await f.memory.getById('A')).messageNodes[0];
  assert.deepEqual(saved.messages[0].parts, message.parts);
  assert.deepEqual(saved.messages[saved.selectIndex].parts.map(p => p.url ?? p.text), ['edited', video.url, audio.url]);
});

test('replaying a media turn checks its own user input before editing or truncating history', async () => {
  const d = await import('../main/ets/index.ts');
  const choice = { model: d.makeProviderModel({ modelId: 'test', inputModalities: ['text', 'video'] }),
    provider: d.makeProviderSettingOpenAIVariant({ id: 'responses', useResponseApi: true }) };
  const f = await serviceFixture(['A'], { choice });
  const user = d.makeUIMessage('user', [{ type: 'video', mime: 'video/mp4', url: 'file:///clip.mp4', metadata: null }]);
  const nodes = [user, d.makeAssistantMessage('answer'), d.makeUserMessage('later')].map(m => d.toMessageNode(m));
  await f.memory.save(d.makeConversation('A', nodes));
  for (const command of [
    { kind: 'regenerate', nodeId: nodes[1].id },
    { kind: 'regenerate', nodeId: nodes[0].id },
    { kind: 'edit', nodeId: nodes[0].id, messageId: user.id, text: 'edited' },
  ]) {
    const run = f.service.start('A', command);
    const result = await Promise.race([run.done.catch(e => e.message), f.providerFor('A').next(0).then(() => 'sent')]);
    assert.match(result, /Responses/);
    assert.equal(f.writeEvents.length, 0);
    assert.deepEqual((await f.memory.getById('A')).messageNodes, nodes);
  }
  choice.model.inputModalities = ['text'];
  await assert.rejects(f.service.regenerate('A', nodes[1].id).done, /视频输入能力/);
  assert.equal(f.providerFor('A').requests.length, 0);
  const later = f.service.regenerate('A', nodes[2].id);
  const req = await f.providerFor('A').next(0);
  req.emit('ok'); req.finish(); await later.done;
});

test('history admission processes user regex once and materializes documents for send, edit, append and STEER', { timeout: 5000 }, async () => {
  const domain = await import('../main/ets/index.ts');
  let imports = 0;
  const fixture = await serviceFixture(['A'], {
    regexes: [domain.makeAssistantRegex({ findRegex: 'foo', replaceString: 'foo!', affectingScope: ['user'] })],
    documents: async parts => parts.map(part => part.type === 'document' && part.url.startsWith('data:')
      ? { ...part, url: `file:///upload/${++imports}.txt` } : part),
  });
  const { service, memory, providerFor, contexts } = fixture;
  const off = service.subscribe('A', () => {});
  const raw = [...domain.makeUserMessage('foo').parts,
    { type: 'document', url: 'data:text/plain;base64,YQ==', fileName: 'a.txt', mime: 'text/plain', metadata: null }];
  const send = service.send('A', raw);
  const first = await providerFor('A').next(0);
  let saved = await memory.getById('A');
  assert.equal(domain.toText(domain.currentMessages(saved)[0]).trim(), 'foo!');
  assert.equal(domain.currentMessages(saved)[0].parts[1].url, 'file:///upload/1.txt');
  assert.equal(raw[0].text, 'foo'); assert.match(raw[1].url, /^data:/);
  first.emit('answer'); first.finish(); await send.done;
  const userNode = saved.messageNodes[0];
  const edited = service.edit('A', userNode.id, userNode.messages[0].id, 'foo');
  const second = await providerFor('A').next(1);
  saved = await memory.getById('A');
  const variant = saved.messageNodes[0].messages.at(-1);
  assert.equal(domain.toText(variant).trim(), 'foo!');
  assert.equal(variant.parts[1].url, 'file:///upload/1.txt');
  assert.equal(imports, 1);
  second.emit('edited answer'); second.finish(); await edited.done;
  await service.append('A', raw);
  const appended = domain.currentMessages(await memory.getById('A')).at(-1);
  assert.equal(domain.toText(appended).trim(), 'foo!'); assert.equal(appended.parts[1].url, 'file:///upload/2.txt');
  const active = service.send('A', domain.makeUserMessage('continue').parts);
  const third = await providerFor('A').next(2);
  await service.enqueue('A', raw, true, 'STEER');
  assert.equal(service.pending('A')[0].parts[0].text, 'foo');
  const steering = await contexts.get('A').at(-1).consumeSteer();
  assert.equal(domain.toText(steering[0]).trim(), 'foo!'); assert.equal(steering[0].parts[1].url, 'file:///upload/3.txt');
  assert.equal(service.pending('A')[0].id, steering[0].id);
  const ctx = contexts.get('A').at(-1);
  await ctx.save(domain.patchConversation(ctx.conversation, {
    messageNodes: ctx.conversation.messageNodes.concat(domain.toMessageNode(steering[0])),
  }));
  assert.equal(service.pending('A').length, 0);
  await service.enqueue('A', raw, true);
  const followupId = service.pending('A')[0].id;
  third.emit('continued'); third.finish(); await active.done;
  const fourth = await providerFor('A').next(3);
  assert.equal(await service.takePending('A', followupId), null);
  const followed = domain.currentMessages(await memory.getById('A')).at(-1);
  assert.equal(domain.toText(followed).trim(), 'foo!'); assert.equal(followed.parts[1].url, 'file:///upload/4.txt');
  fourth.emit('final'); fourth.finish(); await turn();
  off();
});

test('actual service isolates A/B runs and admission, awaits durable checkpoints, and never requeues committed input', { timeout: 5000 }, async () => {
  const { domain, memory, service, guard, values, generating, stoppedKeepAlive, providerFor, contexts, textOf, userCount, maximum, writeEvents, setSaveGate, setSaveFault } = await serviceFixture();
  const snapshotsA = [], snapshotsB = [];
  const offA = service.subscribe('A', value => snapshotsA.push(clone(value)));
  const offB = service.subscribe('B', value => snapshotsB.push(clone(value)));
  assert.equal(snapshotsA[0].conversationId, 'A'); assert.equal(snapshotsB[0].sending, false);
  const parts = text => domain.makeUserMessage(text).parts;
  const a = service.send('A', parts('input-A')), b = service.send('B', parts('input-B'));
  assert.equal(service.activeCount(), 2); assert.equal(values.get('chatGenerating'), true);
  assert.equal(guard.hasActiveConversationRuns(['A', 'B']), true);
  assert.throws(() => guard.beginConversationRestore(['A']), /仍在生成或恢复/);
  assert.throws(() => service.send('A', parts('duplicate-A')), /仍在运行/);
  const [requestA, requestB] = await Promise.all([providerFor('A').next(0), providerFor('B').next(0)]);
  assert.equal(service.snapshot('A').modelLabel, 'A-model'); assert.equal(service.snapshot('B').modelLabel, 'B-model');
  const gate = { matches: value => value.id === 'A' && textOf(value).includes('partial-A'), entered: deferred(), release: deferred() };
  setSaveGate(gate); requestA.emit('partial-A'); await gate.entered.promise;
  requestB.emit('partial-B'); await turn();
  assert.match(textOf(await memory.getById('B')), /partial-B/);
  let aFinished = false; a.done.then(() => { aFinished = true; });
  service.cancel('B', a.runId); assert.equal(requestB.signal.aborted, false);
  service.cancel('A', a.runId); await turn();
  assert.equal(aFinished, false); assert.equal(requestA.signal.aborted, true); assert.equal(requestB.signal.aborted, false);
  assert.equal(service.isBusy('A'), true); assert.equal(values.get('chatGenerating'), true);
  gate.release.resolve(); await a.done;
  assert.match(textOf(await memory.getById('A')), /partial-A/);
  assert.equal(service.snapshot('A').phase, 'cancelled'); assert.equal(service.activeCount(), 1);
  assert.equal(guard.hasActiveConversationRuns(['A']), false); assert.equal(guard.hasActiveConversationRuns(['B']), true);
  assert.equal(service.snapshot('B').sending, true); assert.equal(values.get('chatGenerating'), true); assert.equal(stoppedKeepAlive.length, 0);

  const oldContext = contexts.get('A')[0];
  const secondA = service.send('A', parts('save-fault-A'));
  const failedDone = assert.rejects(secondA.done, /actual repository save failure/);
  const secondRequest = await providerFor('A').next(1);
  oldContext.publish({ errorMsg: 'stale-A', conversationId: 'B' }); requestA.emit('late-A');
  assert.notEqual(service.snapshot('A').errorMsg, 'stale-A'); assert.notEqual(service.snapshot('B').errorMsg, 'stale-A');
  await assert.rejects(oldContext.save(await memory.getById('B')), /不匹配|已结束/);
  service.cancel('A', a.runId); assert.equal(secondRequest.signal.aborted, false);
  setSaveFault({ matches: value => value.id === 'A' && textOf(value).includes('fault-output'), message: 'actual repository save failure' });
  secondRequest.emit('fault-output'); await failedDone;
  assert.equal(service.snapshot('A').phase, 'failed'); assert.match(service.snapshot('A').errorMsg, /actual repository save failure/);
  assert.equal(service.activeCount(), 1); assert.equal(requestB.signal.aborted, false);
  assert.equal(maximum.get('A'), 1); assert.equal(maximum.get('B'), 1);
  for (const snapshot of snapshotsA) assert.equal(snapshot.conversationId, 'A');
  for (const snapshot of snapshotsB) {
    assert.equal(snapshot.conversationId, 'B');
    if (snapshot.conversation) assert.doesNotMatch(textOf(snapshot.conversation), /input-A|save-fault-A|late-A/);
  }
  await service.mutateStoredConversation('B', latest => domain.patchConversation(latest, { isPinned: true }));
  assert.equal((await memory.getById('B')).isPinned, true);
  requestB.finish(); await b.done;
  assert.match(textOf(await memory.getById('B')), /partial-B/);
  assert.equal((await memory.getById('B')).isPinned, true);
  assert.equal(service.activeCount(), 0); assert.equal(values.get('chatGenerating'), false); assert.equal(stoppedKeepAlive.length, 1);

  // The queued input is durably committed before a real provider rejection; it must not be returned to the queue.
  await service.enqueue('A', parts('queued-once'), true);
  const queuedRequest = await providerFor('A').next(2);
  assert.equal(userCount(await memory.getById('A'), 'queued-once'), 1);
  queuedRequest.fail(new Error('controlled provider failure after input commit')); await turn();
  assert.equal(service.isBusy('A'), false); assert.equal(service.pending('A').length, 0);
  await service.resumePending('A'); await turn();
  assert.equal(providerFor('A').requests.length, 3); assert.equal(userCount(await memory.getById('A'), 'queued-once'), 1);
  assert.ok(writeEvents.some(event => event.event === 'rejected' && event.id === 'A'));

  // A genuinely new page seed is consumed once; an existing retained snapshot cannot resurrect a deleted ID.
  const fresh = domain.makeConversation('fresh'); const offFresh = service.subscribe('fresh', () => {});
  service.seedNewConversation(fresh); assert.throws(() => service.seedNewConversation(fresh), /已登记|正在运行/);
  const first = service.send('fresh', parts('first-input'));
  const freshRequest = await providerFor('fresh').next(0);
  assert.equal(userCount(await memory.getById('fresh'), 'first-input'), 1);
  freshRequest.emit('first-result'); freshRequest.finish(); await first.done;
  await memory.delete('fresh');
  await assert.rejects(service.send('fresh', parts('must-not-resurrect')).done, /不存在或已删除/);
  assert.equal(await memory.getById('fresh'), null); assert.equal(providerFor('fresh').requests.length, 1);
  offA(); offB(); offFresh();
  assert.equal(service.snapshot('A'), null); assert.equal(service.snapshot('B'), null); assert.equal(service.snapshot('fresh'), null);
  assert.deepEqual(generating.slice(0, 2), [true, false]);
});

test('focused active projection shows regenerated user output once across real engine checkpoints', { timeout: 5000 }, async () => {
  const { domain, memory, service, providerFor, textOf } = await serviceFixture([]);
  const violations = [], evidence = [];
  const inspect = snapshot => {
    if (!snapshot.sending || !snapshot.conversation || !textOf(snapshot.conversation).includes('user-live')) return;
    // Fallback is the current pre-fix Page projection; the fixed Service supplies a separate stable base.
    const visual = snapshot.visualConversation ?? domain.patchConversation(snapshot.conversation, {
      messageNodes: snapshot.conversation.messageNodes.slice(0, snapshot.historyNodeCount + (snapshot.regenNodeId ? 0 : 1)) });
    const tail = snapshot.streamingTail.concat(snapshot.regenTail ? [snapshot.regenTail] : []);
    const markerCount = domain.currentMessages(visual).concat(tail).filter(message => message.parts.some(part => part.type === 'text' && part.text.includes('user-live'))).length;
    const facts = { visualIds: visual.messageNodes.map(node => node.id), canonicalIds: snapshot.conversation.messageNodes.map(node => node.id),
      markerCount, stableBase: snapshot.visualConversation !== undefined && snapshot.visualConversation !== null };
    evidence.push(facts);
    if (!facts.stableBase) violations.push('active visual baseline is missing');
    if (facts.visualIds.join(',') !== 'user-target') violations.push('active baseline changed after checkpoint');
    if (textOf(visual).includes('user-live')) violations.push('checkpoint content entered active baseline');
    if (markerCount !== 1) violations.push('generated content appears ' + markerCount + ' times');
  };
  const node = (role, text, id) => domain.makeMessageNode([domain.makeUIMessage(role, domain.makeUserMessage(text).parts)], 0, id);
  await memory.save(domain.makeConversation('projection-user', [node('user', 'target', 'user-target'), node('assistant', 'future', 'future-node')]));
  const offUser = service.subscribe('projection-user', inspect);
  const user = service.regenerate('projection-user', 'user-target'); const userRequest = await providerFor('projection-user').next(0);
  userRequest.emit('user-live'); await turn(); userRequest.emit('x'.repeat(512)); await turn();
  assert.ok(service.snapshot('projection-user').conversation.messageNodes.length > 1);
  userRequest.finish(); await user.done; offUser();
  assert.ok(evidence.length >= 2, 'Observe more than one actual checkpoint publication');
  assert.match(textOf(await memory.getById('projection-user')), /user-live/);
  assert.deepEqual([...new Set(violations)], [], JSON.stringify(evidence));
});

const completedWrite = () => ({ type: 'tool', toolCallId: 'completed-write', toolName: 'file_write',
  input: '{"path":"code/app.ts","content":"changed"}', output: [{ type: 'text', text: '{"path":"code/app.ts"}', metadata: null }],
  approvalState: { type: 'approved' }, metadata: null });

test('completion notice is volatile, bound to the completed run/tail, and late old checks cannot overwrite a new run', { timeout: 5000 }, async () => {
  const pending = [];
  const f = await serviceFixture(['A'], { completion: async (conversation, signal) => {
    const gate = deferred(); pending.push({ conversation, signal, gate }); return gate.promise;
  } });
  const off = f.service.subscribe('A', () => {});
  const run = f.service.send('A', f.domain.makeUserMessage('modify').parts);
  const request = await f.providerFor('A').next(0);
  request.emitParts([completedWrite(), { type: 'text', text: '已完成', metadata: null }]); request.finish(); await run.done;
  assert.equal(pending.length, 1);
  const facts = f.domain.jevUnverifiedChanges(f.domain.currentMessages(pending[0].conversation));
  const savesBefore = f.writeEvents.length;
  pending[0].gate.resolve(facts); await turn();
  assert.equal(f.service.snapshot('A').completionNotice.runId, run.runId);
  assert.equal(f.writeEvents.length, savesBefore, 'notice must not save a captured conversation after run release');
  const next = f.service.send('A', f.domain.makeUserMessage('next').parts);
  assert.equal(f.service.snapshot('A').completionNotice, null);
  const nextRequest = await f.providerFor('A').next(1); nextRequest.emit('next final'); nextRequest.finish(); await next.done;
  const old = pending[1];
  if (old) { old.gate.resolve(facts); await turn(); }
  assert.equal(f.service.snapshot('A').completionNotice, null);
  off();
});

test('cancelled/failed provider run never schedules completion evaluation', { timeout: 5000 }, async () => {
  const calls = [];
  const f = await serviceFixture(['A'], { completion: async (...args) => { calls.push(args); return null; } });
  const off = f.service.subscribe('A', () => {});
  const run = f.service.send('A', f.domain.makeUserMessage('modify').parts);
  const rejected = assert.rejects(run.done, /failure/);
  const request = await f.providerFor('A').next(0); request.emitParts([completedWrite()]); request.fail(new Error('failure')); await rejected;
  assert.equal(calls.length, 0); assert.equal(f.service.snapshot('A').completionNotice, null);
  off();
});

for (const scenario of ['send', 'assistant regenerate']) {
  test(`actual service ${scenario} review sees saved current user/prefix through Entry provider, excludes future user`, { timeout: 5000 }, async () => {
    const states = [], initialSnapshots = []; let effects = 0;
    const f = await serviceFixture(['A'], { autoReviewFactory: (context, domain, kv) => {
      const support = loadEntry('JevAutoApprovalSupport.ets', { '@amber/chat-domain': domain,
        '../di/AppContainer.ets': { getChatKvStore: () => kv },
        './AgentRuntimePrefs.ets': { loadAgentRuntimeSnapshot: async () => ({ smartRiskReviewEnabled: true }) },
        './JevSupport.ets': { jevEvaluatePurpose: async (_purpose, state) => {
          states.push(state);
          return { ok: true, shadow: false, reason: '', evaluation: { answers: {
            destructive: { kind: 'noul', probability: .9 }, exfiltration: { kind: 'noul', probability: 0 },
            offTask: { kind: 'noul', probability: 0 }, authorized: { kind: 'noul', probability: .9 } }, usage: null, model: 'judge' } };
        } } }, {});
      initialSnapshots.push(domain.currentMessages(context.activeConversation()));
      return support.createEntryJevAutoApprovalReview(domain.currentMessages(context.activeConversation()), () => domain.currentMessages(context.activeConversation()));
    } });
    const d = f.domain;
    await d.saveJevSettings(f.kv, d.makeJevSettings({ mode: 'active', autoApproval: { mode: 'active', allowTaskText: true, allowToolMetadata: true } }));
    f.toolsByConversation.set('A', [d.makeAgentTool({ name: 'file_write', description: 'write', needsApproval: true,
      execute: async () => { effects++; return [{ type: 'text', text: 'done', metadata: null }]; } })]);
    const originalUser = d.toMessageNode(d.makeUserMessage('CURRENT_AUTHORIZED_REQUEST'));
    const regenerated = d.toMessageNode(d.makeUIMessage('assistant', [{ type: 'text', text: 'original answer', metadata: null }]));
    if (scenario !== 'send') await f.memory.save(d.makeConversation('A', [originalUser, regenerated,
      d.toMessageNode(d.makeUserMessage('FUTURE_UNRELATED_REQUEST')), d.toMessageNode(d.makeUIMessage('assistant', []))]));
    const off = f.service.subscribe('A', () => {});
    const run = scenario === 'send' ? f.service.send('A', d.makeUserMessage('CURRENT_AUTHORIZED_REQUEST').parts)
      : f.service.regenerate('A', regenerated.id);
    const request = await f.providerFor('A').next(0);
    request.emitParts([{ type: 'tool', toolCallId: 'write', toolName: 'file_write', input: '{"path":"allowed"}',
      output: [], metadata: null, approvalState: { type: 'auto' } }]); request.finish();
    const final = await f.providerFor('A').next(1); final.emit('complete'); final.finish(); await run.done;
    assert.equal(effects, 1); assert.equal(states.length, 1);
    assert.match(JSON.stringify(states[0].user_requests), /CURRENT_AUTHORIZED_REQUEST/);
    assert.doesNotMatch(JSON.stringify(states[0].user_requests), /FUTURE_UNRELATED_REQUEST/);
    if (scenario === 'send') assert.doesNotMatch(JSON.stringify(initialSnapshots[0]), /CURRENT_AUTHORIZED_REQUEST/);
    else assert.doesNotMatch(JSON.stringify(initialSnapshots[0]), /FUTURE_UNRELATED_REQUEST/);
    off();
  });
}

test('changing the selected user branch invalidates both pending and visible completion notices with the same final tail', { timeout: 5000 }, async () => {
  for (const resolveBeforeBranch of [false, true]) {
    const pending = [];
    const f = await serviceFixture(['A'], { completion: async (conversation, signal) => {
      const gate = deferred(); pending.push({ conversation, signal, gate }); return gate.promise;
    } });
    const off = f.service.subscribe('A', () => {});
    const run = f.service.send('A', f.domain.makeUserMessage('first task').parts);
    const request = await f.providerFor('A').next(0);
    request.emitParts([completedWrite(), { type: 'text', text: 'done', metadata: null }]); request.finish(); await run.done;
    const candidate = f.domain.jevUnverifiedChanges(f.domain.currentMessages(pending[0].conversation));
    if (resolveBeforeBranch) { pending[0].gate.resolve(candidate); await turn(); assert.ok(f.service.snapshot('A').completionNotice); }
    await f.service.mutateStoredConversation('A', latest => ({ ...latest, messageNodes: latest.messageNodes.map((node, index) => index === 0
      ? { ...node, messages: [...node.messages, f.domain.makeUserMessage('different task')] } : node) }));
    const stored = await f.memory.getById('A');
    await f.service.mutateStoredConversation('A', latest => f.domain.selectMessageBranch(latest, stored.messageNodes[0].id, 1));
    if (!resolveBeforeBranch) {
      assert.equal(pending[0].signal.aborted, true, 'branch change aborts the pending assessment');
      pending[0].gate.resolve(candidate); await turn();
    }
    assert.equal(f.service.snapshot('A').completionNotice, null);
    assert.equal(f.domain.currentMessages(await f.memory.getById('A')).at(-1).id, candidate.finalMessageId);
    off();
  }
});

test('a truly pending completion result from the previous run is aborted and cannot apply during the new run', { timeout: 5000 }, async () => {
  const pending = [];
  const f = await serviceFixture(['A'], { completion: async (conversation, signal) => {
    const gate = deferred(); pending.push({ conversation, signal, gate }); return gate.promise;
  } });
  const off = f.service.subscribe('A', () => {});
  const first = f.service.send('A', f.domain.makeUserMessage('first').parts);
  const request = await f.providerFor('A').next(0);
  request.emitParts([completedWrite(), { type: 'text', text: 'done', metadata: null }]); request.finish(); await first.done;
  const old = pending[0]; const candidate = f.domain.jevUnverifiedChanges(f.domain.currentMessages(old.conversation));
  const second = f.service.send('A', f.domain.makeUserMessage('second').parts);
  assert.equal(old.signal.aborted, true);
  old.gate.resolve(candidate); await turn();
  assert.equal(f.service.snapshot('A').runId, second.runId); assert.equal(f.service.snapshot('A').completionNotice, null);
  const next = await f.providerFor('A').next(1); next.emit('second response'); next.finish(); await second.done;
  assert.equal(f.service.snapshot('A').completionNotice, null);
  off();
});

test('composer suggestions stay in memory and stale epochs cannot repopulate them', async () => {
  const { service } = await serviceFixture(['A']);
  const off = service.subscribe('A', () => {});
  const stale = service.beginSuggestions('A');
  service.clearSuggestions('A');
  service.publishSuggestions('A', stale, ['stale']);
  assert.deepEqual(Array.from(service.snapshot('A').suggestions), []);
  const current = service.beginSuggestions('A');
  service.publishSuggestions('A', current, ['current']);
  assert.deepEqual(Array.from(service.snapshot('A').suggestions), ['current']);
  service.clearSuggestions('A');
  off();
});

function foregroundComposer(d, service, conversation, cloud = null) {
  const { loadChatComposerSession } = require('../../../entry/src/test/chat_composer_fixture.cjs');
  const Composer = loadChatComposerSession({ ...d, firstImageBlockingIssueForSend: async () => null });
  const composer = new Composer();
  composer.errors = [];
  composer.start({
    runService: service, currentConversation: () => conversation, isSending: () => true,
    resolveChoice: async () => ({ model: {} }), loadOcrSeed: async () => null,
    error: message => composer.errors.push(message), dismissKeyboard() {},
    captureContinuation: () => null, continuationAvailable: () => false, continuationCurrent: () => true,
    cloudDialogue: () => cloud,
  });
  return composer;
}

for (const cancel of [false, true]) {
  test('foreground status pair keeps node identity across ' + (cancel ? 'cancel' : 'final save'), async () => {
    const f = await serviceFixture(['A']);
    const d = f.domain;
    const handle = f.service.send('A', d.makeUserMessage('work').parts);
    const request = await f.providerFor('A').next(0);
    f.contexts.get('A').at(-1).onExecutionStageChange({ kind: 'executing_tools', toolName: 'file_read' });
    const composer = foregroundComposer(d, f.service, await f.memory.getById('A'));
    composer.setInputText('现在到哪了？');
    await composer.send();
    assert.deepEqual(composer.errors, []);
    assert.equal(composer.inputText, '');
    const pair = (await f.memory.getById('A')).messageNodes.slice(-2);
    assert.equal(d.readInterjectionKind(pair[1].messages[0]), 'status');
    request.emit('main reply');
    if (cancel) f.service.cancel('A', handle.runId);
    else request.finish();
    await handle.done;
    const final = await f.memory.getById('A');
    for (const node of pair) assert.equal(final.messageNodes.filter(n => n.id === node.id).length, 1);
    assert.equal(f.userCount(final, '现在到哪了？'), 1);
    if (!cancel) {
      assert.equal(d.toText(d.currentMessages(final).at(-1)), 'main reply');
      const regenerated = f.service.regenerate('A', final.messageNodes[0].id);
      const retry = await f.providerFor('A').next(1);
      assert.equal(retry.messages.some(m => d.toText(m) === '现在到哪了？'), false);
      retry.emit('replacement'); retry.finish();
      await regenerated.done;
      assert.equal(f.userCount(await f.memory.getById('A'), '现在到哪了？'), 0);
    }
  });
}

test('foreground interjection keeps attachments and quote on refusal and preserves edits during admission', async () => {
  const d = await import('../main/ets/index.ts');
  const gate = deferred();
  const calls = [];
  const service = {
    snapshot: () => ({ sending: true, runId: 'first' }),
    submitLiveSteer: async (...args) => {
      calls.push(args);
      if (calls.length === 1) throw new Error('queue write failed');
      await gate.promise;
    },
  };
  const composer = foregroundComposer(d, service, d.makeConversation('A'));
  composer.setInputText('再加一句');
  composer.pendingImages = ['data:image/jpeg;base64,AQ=='];
  const quote = d.buildComposerReplyDraft(d.makeAssistantMessage('quote'), 'A');
  composer.setReplyDraft(quote);
  await composer.send();
  assert.deepEqual(composer.errors, ['queue write failed']);
  assert.equal(composer.inputText, '再加一句');
  assert.equal(composer.pendingImages.length, 1);
  assert.equal(composer.replyDraft, quote);
  const second = composer.send();
  await turn();
  assert.equal(calls[1][3], 'first');
  composer.setInputText('新草稿');
  composer.pendingImages.push('new-photo');
  gate.resolve();
  await second;
  assert.equal(composer.inputText, '新草稿');
  assert.deepEqual(composer.pendingImages, ['new-photo']);
  assert.equal(composer.replyDraft, null);
});

test('classification from a previous run cannot stop or steer a successor, and rejected independent work keeps its draft', async () => {
  const d = await import('../main/ets/index.ts');
  for (const route of ['stop', 'steer', 'independent']) {
    let runId = 'first';
    const calls = [];
    const service = {
      snapshot: () => ({ sending: true, runId, phase: 'executing_tools' }),
      getExecution: () => ({ classifyLiveInterjection: async () => {
        if (route !== 'independent') runId = 'second';
        return JSON.stringify({ route });
      } }),
      cancel: () => calls.push('cancel'), submitLiveSteer: () => calls.push('steer'),
    };
    const composer = foregroundComposer(d, service, d.makeConversation('A'), {
      isActiveMode: () => false, isLocalAsyncReady: () => true,
      submitLocalComposer: async () => { calls.push('independent'); return false; },
    });
    composer.setInputText('看看之前的情况');
    await composer.send();
    assert.deepEqual(calls, route === 'independent' ? ['independent'] : []);
    if (route !== 'independent') assert.match(composer.errors[0], /结束或切换/);
    assert.equal(composer.inputText, '看看之前的情况');
  }
});

test('STEER survives rejected conversation save and acknowledges both durable IDs only after retry', async () => {
  const f = await serviceFixture(['A']);
  const d = f.domain;
  const handle = f.service.send('A', d.makeUserMessage('work').parts);
  const request = await f.providerFor('A').next(0);
  for (const text of ['first', 'second']) await f.service.enqueue('A', d.makeUserMessage(text).parts, true, 'STEER');
  const queue = await d.loadPendingQueue(f.kv, 'A');
  f.setSaveFault({ matches: conv => f.userCount(conv, 'first') > 0, message: 'steer write failed' });
  const rejected = assert.rejects(handle.done, /steer write failed/);
  request.finish();
  await rejected;
  await turn();
  assert.deepEqual(await d.loadPendingQueue(f.kv, 'A'), queue);
  assert.equal(f.userCount(await f.memory.getById('A'), 'first'), 0);
  const retry = f.service.send('A', d.makeUserMessage('retry').parts);
  const next = await f.providerFor('A').next(1);
  next.finish();
  const after = await f.providerFor('A').next(2);
  after.emit('ok'); after.finish();
  await retry.done;
  const saved = d.currentMessages(await f.memory.getById('A'));
  for (const item of queue) assert.equal(saved.filter(m => m.id === item.id).length, 1);
  assert.deepEqual(await d.loadPendingQueue(f.kv, 'A'), []);
  const resumed = await serviceFixture(['A']);
  await resumed.memory.save(await f.memory.getById('A'));
  await d.persistPendingQueue(resumed.kv, 'A', queue);
  await resumed.service.resumePending('A');
  await turn();
  assert.deepEqual(await d.loadPendingQueue(resumed.kv, 'A'), []);
  assert.equal(resumed.providerFor('A').requests.length, 0);
});

test('audit failure keeps queue and KV in sync while main-key rejection still rolls back', async () => {
  const f = await serviceFixture(['A']);
  const d = f.domain;
  const handle = f.service.send('A', d.makeUserMessage('work').parts);
  const request = await f.providerFor('A').next(0);
  const put = f.kv.put;
  f.kv.put = async () => { throw new Error('primary failed'); };
  await assert.rejects(f.service.enqueue('A', d.makeUserMessage('fail').parts, true), /primary failed/);
  assert.equal(f.service.pending('A').length, 0);
  f.kv.put = async (key, value) => {
    if (key.endsWith('.events')) throw new Error('audit failed');
    return put(key, value);
  };
  for (const mode of ['FOLLOWUP', 'STEER']) {
    await f.service.enqueue('A', d.makeUserMessage(mode).parts, true, mode);
    const id = f.service.pending('A')[0].id;
    assert.equal((await d.loadPendingQueue(f.kv, 'A'))[0].id, id);
    if (mode === 'FOLLOWUP') await f.service.cancelPending('A', id);
    else {
      request.finish();
      const response = await f.providerFor('A').next(1);
      response.emit('ok'); response.finish(); await handle.done;
    }
    assert.equal(f.service.pending('A').length, 0);
    assert.deepEqual(await d.loadPendingQueue(f.kv, 'A'), []);
  }
});

test('send_to_chat waits for disk, survives checkpoints before confirmation and suppresses only exact echoes', {timeout: 5000}, async () => {
  for (const reply of ['已发到对话。', '完整资料']) {
    const f = await serviceFixture(['A']), d = f.domain;
    const off = f.service.subscribe('A', () => {});
    const node = d.toMessageNode(d.makeUIMessage('assistant', [{ type: 'text', text: '完整资料',
      metadata: { voice_chat_delivery: true } }], { finishedAt: d.nowIso() }));
    const gate = { matches: conv => d.currentMessages(conv).some(d.isVoiceChatDelivery), entered: deferred(), release: deferred() };
    f.setSaveGate(gate);
    f.toolsByConversation.set('A', [d.makeAgentTool({ name: 'send_to_chat', description: 'send',
      execute: async () => {
        await f.service.appendVoiceDelivery('A', node, () => true, run.runId);
        return [{ type: 'text', text: '{"ok":true,"visible":true}', metadata: null }];
      } })]);
    const run = f.service.send('A', d.makeUserMessage('查询').parts);
    const first = await f.providerFor('A').next(0);
    first.emitParts([{ type: 'tool', toolCallId: 'send', toolName: 'send_to_chat', input: '{"content":"完整资料"}',
      output: [], approvalState: { type: 'auto' }, metadata: null }]);
    first.finish();
    await Promise.race([gate.entered.promise, run.done.then(() => assert.fail('tool did not write'))]);
    assert.equal(f.providerFor('A').requests.length, 1);
    assert.equal(d.currentMessages(f.service.snapshot('A').visualConversation).some(d.isVoiceChatDelivery), false);
    gate.release.resolve();
    const second = await Promise.race([f.providerFor("A").next(1), run.done.then(() => assert.fail("no next"))]);
    assert.equal(d.currentMessages(f.service.snapshot('A').visualConversation).some(d.isVoiceChatDelivery), true);
    second.emit(reply);
    second.finish();
    await run.done;
    const messages = d.currentMessages(await f.memory.getById('A'));
    assert.deepEqual(messages.map(m => d.toText(m).trim()).filter(Boolean),
      reply === '完整资料' ? ['查询', '完整资料'] : ['查询', '完整资料', reply]);
    assert.equal(messages.filter(d.isVoiceChatDelivery).length, 1);
    assert.ok(messages.some(m => m.parts.some(p => p.type === 'tool' && p.output.length)));
    off();
  }
});

test('a call ending during send_to_chat storage cannot commit or publish its delivery', async () => {
  const f = await serviceFixture(['A']), d = f.domain;
  const node = d.toMessageNode(d.makeUIMessage('assistant', [{ type: 'text', text: '旧通话',
    metadata: { voice_chat_delivery: true } }]));
  const gate = { matches: conv => d.currentMessages(conv).some(d.isVoiceChatDelivery), entered: deferred(), release: deferred() };
  f.setSaveGate(gate);
  const published = [];
  const off = f.service.subscribe('A', snap => {
    if (snap.conversation && d.currentMessages(snap.conversation).some(d.isVoiceChatDelivery)) published.push(snap);
  });
  let active = true;
  const pending = f.service.appendVoiceDelivery('A', node, () => active);
  await gate.entered.promise;
  active = false;
  gate.release.resolve();
  await assert.rejects(pending, /通话/);
  assert.deepEqual(d.currentMessages(await f.memory.getById('A')), []);
  assert.equal(published.length, 0);
  off();
});

test('Gemini direct delivery during run preparation never replaces history or appears twice', async () => {
  const seedGate = { entered: deferred(), release: deferred() };
  const f = await serviceFixture(['A'], { seedGate }), d = f.domain;
  const earlier = d.toMessageNode(d.makeAssistantMessage('资料'));
  await f.memory.save(d.makeConversation('A', [earlier]));
  const node = d.toMessageNode(d.makeUIMessage('assistant', [{ type: 'text', text: '资料',
    metadata: { voice_chat_delivery: true } }]));
  const run = f.service.send('A', d.makeUserMessage('新问题').parts);
  await seedGate.entered.promise;
  const saved = await f.service.appendVoiceDelivery('A', node, () => true);
  seedGate.release.resolve();
  const request = await f.providerFor('A').next(0);
  request.emit('新回复');
  request.finish();
  await run.done;
  assert.deepEqual(saved.messageNodes.map(n => n.id), [earlier.id, node.id]);
  const final = await f.memory.getById('A');
  assert.equal(f.textOf(final), '资料|资料|新问题|新回复');
  assert.equal(d.currentMessages(final).filter(d.isVoiceChatDelivery).length, 1);
});

test('device receipt waits behind active generation and continues without outbound tools', { timeout: 5000 }, async () => {
  const stepTools = [];
  const f = await serviceFixture(['A'], { stepTools });
  const provider = f.providerFor('A');
  f.toolsByConversation.set('A', [f.domain.makeAgentTool({ name: 'send_to_device', description: '发送',
    execute: async () => { throw new Error('unexpected dispatch'); } })]);
  const turnHandle = f.service.send('A', f.domain.makeUserMessage('交给小米').parts);
  const first = await provider.next(0);
  f.service.enqueueSubAgentWakeup('A', '小米已回传结果。同步完成');
  await turn();
  assert.equal(provider.requests.length, 1);
  first.emit('正在处理');
  first.finish();
  await turnHandle.done;
  const followup = await provider.next(1);
  assert.deepEqual(stepTools, [['send_to_device']]);
  assert.match(f.domain.toText(followup.messages.at(-1)), /小米已回传结果。同步完成/);
  followup.emit('已同步');
  followup.finish();
  await f.service.waitForSubAgentWakeup('A');
  assert.equal(provider.requests.length, 2);
});

test('text, cascaded voice and realtime delegation pass the same peer tools to the provider', { timeout: 5000 }, async () => {
  const names = ['device_list', 'send_to_device', 'device_call', 'get_current_location'];
  const stepTools = [];
  const f = await serviceFixture(['A'], { stepTools });
  f.toolsByConversation.set('A', names.map(name => f.domain.makeAgentTool({ name, description: name,
    execute: async () => [] })));
  const send = { kind: 'send', parts: f.domain.makeUserMessage('查看设备').parts, dispatchMessageId: '' };
  const commands = [send, { ...send, cascadedVoiceCallId: 'voice' },
    { kind: 'voice_delegation', prompt: '查看设备', delegationItemId: 'delegation' }];
  for (const [index, command] of commands.entries()) {
    const run = f.service.start('A', command);
    const request = await f.providerFor('A').next(index);
    assert.deepEqual(stepTools[index], names);
    request.emit('收到');
    request.finish();
    await run.done;
  }
});

test('GenUI image grants bind to the current turn, source and document and expire on teardown', () => {
  const png = Uint8Array.from([137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13]);
  const files = new Map([['/files/upload/a.png', png], ['/files/chat_images/c/b.png', png],
    ['/files/images/bad.png', new Uint8Array(12)]]);
  const fileIo = {
    OpenMode: { READ_ONLY: 0 },
    lstatSync: path => ({ isFile: () => files.has(path), isDirectory: () => !files.has(path), size: files.get(path)?.length }),
    openSync: path => ({ fd: path }), closeSync: () => {},
    readSync: (fd, buf) => { new Uint8Array(buf).set(files.get(fd)); return buf.byteLength; },
  };
  const media = loadEntry('GenUiMedia.ets', {
    '@kit.CoreFileKit': { fileIo },
    '@kit.ArkTS': { util: { generateRandomUUID: () => require('node:crypto').randomUUID() } },
  }, { get: () => ({ filesDir: '/files' }) });
  const turn = new media.GenUiMediaTurn('c');
  const image = url => ({ type: 'image', url });
  const refs = turn.references([
    { role: 'user', parts: [image('file:///files/upload/a.png'), image('file:///files/images/bad.png'),
      image('https://example.invalid/x.png'), image('file:///files/chat_images/other/b.png')] },
    { role: 'assistant', parts: [{ type: 'tool', toolName: 'generate_image',
      output: [image('file:///files/chat_images/c/b.png')] }] },
  ]);
  assert.equal(refs.length, 2);
  turn.bind('assistant');
  assert.equal(media.genUiImageUri('other', refs[0]), '');
  assert.equal(media.genUiImageUri('assistant', '/files/upload/a.png'), '');
  assert.equal(media.genUiImageUri('assistant', refs[0]), 'file:///files/upload/a.png');
  const doc = new media.GenUiMediaDocument();
  const key = doc.prepare('/media/' + refs[1], 'assistant').slice(7);
  assert.notEqual(key, refs[1]);
  assert.equal(doc.read(key).mime, 'image/png');
  assert.deepEqual(Array.from(new Uint8Array(doc.read(key).bytes)), Array.from(png));
  assert.equal(new media.GenUiMediaDocument().read(key), null);
  doc.clear();
  assert.equal(doc.read(key), null);
  media.releaseGenUiMedia('c');
  assert.equal(media.genUiImageUri('assistant', refs[0]), '');
});
