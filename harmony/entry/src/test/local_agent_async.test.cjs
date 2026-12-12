const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('../../../chat/node_modules/typescript');
require('../../../chat/node_modules/tsx/dist/cjs/index.cjs');

const domain = require('../../../chat/src/main/ets/index.ts');
const { loadChatComposerSession } = require('./chat_composer_fixture.cjs');
const { loadChatSmartUiSession } = require('./chat_smart_ui_fixture.cjs');

const etsRoot = path.resolve(__dirname, '../main/ets');

function transpileEts(relPath) {
  const fullPath = path.join(etsRoot, relPath);
  const source = fs.readFileSync(fullPath, 'utf8');
  return ts.transpileModule(source, {
    compilerOptions: {
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.CommonJS,
      experimentalDecorators: true,
    },
    fileName: fullPath,
  }).outputText;
}

function createRuntimeEnvironment() {
  const appStorageMap = new Map();
  globalThis.AppStorage = {
    get: (key) => appStorageMap.get(key),
    setOrCreate: (key, val) => { appStorageMap.set(key, val); },
  };
  appStorageMap.set('abilityContext', { __mockContext: true });

  const keepAliveEvents = [];
  const activeGuards = new Map();

  const guardMod = {
    beginConversationRun: (convId) => {
      activeGuards.set(convId, (activeGuards.get(convId) ?? 0) + 1);
      let released = false;
      return () => {
        if (released) return;
        released = true;
        const next = (activeGuards.get(convId) ?? 1) - 1;
        if (next <= 0) activeGuards.delete(convId);
        else activeGuards.set(convId, next);
      };
    },
    beginConversationCompaction: () => () => {},
    isConversationCompacting: () => false,
    conversationRestoreVersion: () => 0,
  };

  const keepAliveMod = {
    reportGenerationProgress: (_ctx, snapshot) => {
      keepAliveEvents.push({ ...snapshot });
    },
  };

  class MockAbortSignal {
    constructor() {
      this.aborted = false;
      this._listeners = [];
    }
    addEventListener(type, fn) {
      if (type === 'abort') this._listeners.push(fn);
    }
    removeEventListener(type, fn) {
      if (type === 'abort') this._listeners = this._listeners.filter((item) => item !== fn);
    }
    _fire() {
      if (this.aborted) return;
      this.aborted = true;
      for (const fn of this._listeners.slice()) fn();
    }
  }

  class MockEntryAbortController {
    constructor() {
      this.signal = new MockAbortSignal();
    }
    abort() {
      this.signal._fire();
    }
  }

  class MockGenerationProgressTracker {
    constructor() {
      this.chars = 0;
      this.bytes = 0;
    }
    seedBaseline() {}
    observe(messages) {
      let total = 0;
      for (const m of messages) {
        total += domain.toText(m).length;
      }
      const gained = Math.max(0, total - this.chars);
      this.chars = Math.max(this.chars, total);
      this.bytes = this.chars * 2;
      return { chars: gained, bytes: gained * 2 };
    }
    totals() {
      return { chars: this.chars, bytes: this.bytes };
    }
  }

  const macGatewayExports = {};
  new Function('exports', 'require', transpileEts('platform_impl/MacGatewayClient.ets'))(
    macGatewayExports,
    (id) => {
      if (id === '@amber/chat-domain') return domain;
      if (id.startsWith('@kit.')) return { rcp: {}, util: {}, pushService: {}, cert: {}, deviceInfo: {}, hilog: { warn() {}, info() {} } };
      if (id.endsWith('/AppContainer.ets')) return { getChatKvStore: () => ({ get: async () => null, put: async () => {} }) };
      throw new Error('Unexpected import in MacGatewayClient: ' + id);
    },
  );

  const auxiliary = loadEntry('platform_impl/ConversationRunAuxiliary.ets', {
    '@kit.PerformanceAnalysisKit': { hilog: {} },
    './EntryAbortController.ets': { EntryAbortController: MockEntryAbortController },
    './AgentRuntimePrefs.ets': {},
    './ConversationRunGuard.ets': guardMod,
    './SpecialistBotRuntime.ets': { recordSpecialistBotReply: async () => {} },
  });
  const runServiceExports = {};
  new Function('exports', 'require', transpileEts('platform_impl/ConversationRunService.ets'))(
    runServiceExports,
    (id) => {
      if (id === '@amber/chat-domain') return domain;
      if (id === 'BuildProfile') return { default: { DEBUG: false }, DEBUG: false };
      if (id.endsWith('SSHForegroundApproval.ets')) return { assertSSHForegroundApproval: async () => {} };
      if (id.endsWith('EntryAbortController.ets')) return { EntryAbortController: MockEntryAbortController };
      if (id.endsWith('ConversationRunGuard.ets')) return guardMod;
      if (id.endsWith('ConversationRunAuxiliary.ets')) return auxiliary;
      if (id.endsWith('BackgroundGenerationKeepAlive.ets')) return keepAliveMod;
      if (id.endsWith('GenerationProgressTracker.ets')) return { GenerationProgressTracker: MockGenerationProgressTracker };
      if (id.endsWith('ConversationBrowserGuard.ets')) return { releaseConversationBrowserRun: () => {} };
      if (id.endsWith('NativePluginJsTransport.ets')) return { cancelNativePluginJsConversation: () => {} };
      if (id === './CrossDeviceContinuityRuntime.ets') return {
        findReplyingRoundtripForConversation: async () => null,
        readPendingConversationContinuity: async () => null,
      };
      throw new Error('Unexpected import in ConversationRunService: ' + id);
    },
  );

  let cloudSessionExports = null;
  const taskRunnerExports = {};
  cloudSessionExports = {};

  new Function('exports', 'require', 'Observed', transpileEts('platform_impl/chat/ChatCloudDialogueSession.ets'))(
    cloudSessionExports,
    (id) => {
      if (id === '@amber/chat-domain') return domain;
      if (id.endsWith('MacGatewayClient.ets')) return macGatewayExports;
      if (id.endsWith('ConversationTaskRunner.ets')) return taskRunnerExports;
      if (id === '../CrossDeviceWave2Runtime.ets') return { loadDialogueResultAttachments: async () => [] };
      throw new Error('Unexpected import in ChatCloudDialogueSession: ' + id);
    },
    (cls) => cls,
  );

  new Function('exports', 'require', transpileEts('platform_impl/ConversationTaskRunner.ets'))(
    taskRunnerExports,
    (id) => {
      if (id === '@amber/chat-domain') return domain;
      if (id.endsWith('EntryAbortController.ets')) return { EntryAbortController: MockEntryAbortController };
      if (id.endsWith('ConversationRunGuard.ets')) return guardMod;
      if (id.endsWith('ConversationRunAuxiliary.ets')) return auxiliary;
      if (id.endsWith('BackgroundGenerationKeepAlive.ets')) return keepAliveMod;
      if (id.endsWith('GenerationProgressTracker.ets')) return { GenerationProgressTracker: MockGenerationProgressTracker };
      if (id.endsWith('ConversationRunService.ets')) return runServiceExports;
      if (id.endsWith('SpecialistBotRuntime.ets')) return { recordSpecialistBotReply: async () => {} };
      if (id.endsWith('ChatCloudDialogueSession.ets')) return cloudSessionExports;
      throw new Error('Unexpected import in ConversationTaskRunner: ' + id);
    },
  );

  function loadEntry(relPath, imports = {}) {
    const exports = {};
    new Function('exports', 'require', transpileEts(relPath))(exports, (id) => {
      if (id === '@amber/chat-domain') return domain;
      if (id in imports) return imports[id];
      throw new Error('Unexpected import in ' + relPath + ': ' + id);
    });
    return exports;
  }
  const { LocalSuperAgentOrchestrator } = loadEntry('platform_impl/LocalSuperAgentOrchestrator.ets');
  const { buildConversationToolLoop } = loadEntry('platform_impl/ConversationRunTools.ets', {
    '@kit.PerformanceAnalysisKit': { hilog: { warn() {} } },
    './ConversationRunToolScope.ets': loadEntry('platform_impl/ConversationRunToolScope.ets'),
    './ChatKvStoreProvider.ets': {},
    './CrossDeviceWave2Runtime.ets': {},
    './MacGatewayClient.ets': macGatewayExports,
  });
  const { createEntryAgentPromptSettingsPort } = loadEntry('platform_impl/PromptConfigStore.ets', {
    '@kit.CoreFileKit': {},
    '@kit.PerformanceAnalysisKit': {},
    '@kit.ArkTS': {},
    '@amber/deepread-domain': {},
    './AtomicJsonFile.ets': {},
    './AgentRuntimePrefs.ets': { AGENT_RUNTIME_KEY: 'agent_runtime' },
  });

  return {
    LocalSuperAgentOrchestrator,
    buildConversationToolLoop,
    createEntryAgentPromptSettingsPort,
    appStorageMap,
    keepAliveEvents,
    activeGuards,
    ConversationRunService: runServiceExports.ConversationRunService,
    ConversationTaskRunner: taskRunnerExports.ConversationTaskRunner,
    createPersonaStatusRequest: auxiliary.createPersonaStatusRequest,
    LOCAL_ASYNC_TASKS_KEY: taskRunnerExports.LOCAL_ASYNC_TASKS_KEY,
    ChatCloudDialogueSession: cloudSessionExports.ChatCloudDialogueSession,
    formatCloudInputStateBadge: cloudSessionExports.formatCloudInputStateBadge,
  };
}

function createInMemoryStorage(initialConversations = []) {
  const kvMap = new Map();
  const convMap = new Map();
  for (const c of initialConversations) convMap.set(c.id, c);

  const kv = {
    get: async (key) => (kvMap.has(key) ? kvMap.get(key) : null),
    put: async (key, val) => { kvMap.set(key, val); },
    delete: async (key) => { kvMap.delete(key); },
  };
  const repository = {
    getById: async (id) => (convMap.has(id) ? convMap.get(id) : null),
    save: async (conv) => { convMap.set(conv.id, conv); },
  };
  const compactStore = {
    getCompacts: async () => [],
    saveCompacts: async () => {},
  };
  const assistant = domain.makeAssistant({
    id: 'default',
    name: 'Default Assistant',
    systemPrompt: '',
    temperature: 0.7,
    topP: 1,
    contextMessageSize: 32,
    streamOutput: true,
    localTools: [],
    regexes: [],
  });
  return {
    kvMap,
    convMap,
    storage: {
      kv,
      repository,
      compactStore,
      loadAssistants: async () => [assistant],
    },
    assistant,
  };
}

function makeFakeExecution({ streamHandler, tools = [], completeAuxiliaryCalls = [] }) {
  const model = {
    modelId: 'mock-model',
    displayName: 'Mock Model',
    type: 'CHAT',
    inputModalities: ['TEXT'],
    outputModalities: ['TEXT'],
    abilities: ['TOOL'],
    tools: [],
    customHeaders: [],
    customBodies: [],
  };
  const assistant = domain.makeAssistant({
    id: 'default',
    name: 'Default Assistant',
    systemPrompt: '',
    temperature: 0.7,
    topP: 1,
    contextMessageSize: 32,
    streamOutput: true,
    localTools: [],
    regexes: [],
    autoApproveToolCalls: true,
  });
  return {
    prepareSeed: async () => ({
      runtime: {
        api: {},
        resolvedChoice: { provider: {}, model },
        assistant,
        params: { model: domain.toChatModel(model), temperature: 0.7, topP: 1, tools: [] },
        contextMessageSize: 32,
        modelContextWindowTokens: 64000,
        modelSupportsImageInput: true,
        modelAbilities: ['TOOL'],
        allSkills: [],
        terminalRuntime: null,
        pythonRuntime: null,
        moshRuntime: null,
        sshProfiles: null,
      },
      agentRuntime: {
        autoApproveAllToolCalls: true,
        autoApproveHighRiskToolCalls: true,
        maxToolLoopSteps: 8,
        speculativeToolExecution: { enabled: false, maxConcurrentTools: 4 },
      },
      compressChoice: null,
      taskPrompts: { titlePrompt: '', suggestionPrompt: '', compressPrompt: '' },
      searchSettings: {},
      ocrSeed: null,
      miniAppSetting: { enabled: false },
      userNickname: 'User',
      generativeWidgetsEnabled: false,
      webmountGlobalEnabled: false,
      webmountEvalEnabled: false,
      imageGenConfigured: false,
      subAgentEnabled: false,
      subAgentMode: 'roster',
      agentTaskTools: [],
      agentCronTools: [],
      enableGenerationNotification: false,
    }),
    buildTurnDeps: (ctx) => ({
      assistant,
      inputTransformers: [],
      outputTransformers: [],
      provider: {
        streamText: (messages, onChunk, opts) => streamHandler(ctx, messages, onChunk, opts),
      },
      store: { save: (conv) => ctx.save(conv) },
      abortSignal: ctx.signal,
    }),
    buildToolLoop: async (ctx) => ({
      tools,
      makeProviderForStep: () => ({
        streamText: (messages, onChunk, opts) => streamHandler(ctx, messages, onChunk, opts),
      }),
      consumeSteerMessages: () => ctx.consumeSteer(),
      autoApproveTools: true,
      autoApproveHighRiskTools: true,
      maxSteps: 8,
    }),
    completeAuxiliary: (ctx, finalized) => {
      completeAuxiliaryCalls.push({ runId: ctx.runId, conversationId: finalized.id });
    },
    compactConversation: async (conv) => ({ compacts: [], contextWindowTokens: 64000, conversation: conv }),
    evaluateCompletion: async () => null,
    scheduleApprovalTriage: () => {},
    cancelApprovalTriage: () => {},
    materializeDocumentParts: async (parts) => parts,
    materializeConversationDocuments: async (conv) => conv,
  };
}

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

test('local_agent_async: same conversation长 A → 问 B → 补充 A → 停止 A (B finishes first, A consumes follow-up at reasoning boundary, stop A only stops A)', async () => {
  const env = createRuntimeEnvironment();
  const initialConv = domain.patchConversation(domain.makeConversation('conv-local-1'), { title: '本地异步测试会话' });
  const { storage, convMap } = createInMemoryStorage([initialConv]);

  const taskAStep1Started = deferred();
  const releaseTaskAStep1 = deferred();
  const taskAStep2Started = deferred();
  const releaseTaskAStep2 = deferred();
  const taskAPrompts = [];

  const execution = makeFakeExecution({
    streamHandler: async (ctx, messages, onChunk, opts) => {
      const userTexts = messages
        .filter((m) => m.role === 'user')
        .map((m) => domain.toText(m));
      const allUserText = userTexts.join('\n');

      // Short Question B: answers immediately without waiting for A
      if (allUserText.includes('短问题 B') || allUserText.includes('独立问题 B')) {
        const msg = domain.makeUIMessage('assistant', [
          { type: 'text', text: '短问题 B 的回答：1+1=2', metadata: null },
        ]);
        onChunk({ choices: [{ delta: msg, message: null, finishReason: 'stop' }], usage: null });
        return;
      }

      // Long Task A
      taskAPrompts.push(userTexts);
      if (taskAPrompts.length === 1) {
        // Step 1 of Task A: emit initial streaming chunk, then wait for releaseTaskAStep1
        const partialStep1 = domain.makeUIMessage('assistant', [
          { type: 'text', text: '长任务 A 第一阶段分析中…', metadata: null },
        ]);
        onChunk({ choices: [{ delta: partialStep1, message: null, finishReason: null }], usage: null });
        taskAStep1Started.resolve();
        await releaseTaskAStep1.promise;
        const doneStep1 = domain.makeUIMessage('assistant', [
          { type: 'text', text: '（第一阶段完成）', metadata: null },
        ]);
        onChunk({ choices: [{ delta: doneStep1, message: null, finishReason: 'stop' }], usage: null });
        return;
      }

      // Step 2 of Task A (after consuming follow-up 1 at reasoning boundary)
      const partialStep2 = domain.makeUIMessage('assistant', [
        { type: 'text', text: '\n长任务 A 第二阶段（已结合补充说明分析性能）…', metadata: null },
      ]);
      onChunk({ choices: [{ delta: partialStep2, message: null, finishReason: null }], usage: null });
      taskAStep2Started.resolve();
      await Promise.race([
        releaseTaskAStep2.promise,
        new Promise((resolve) => {
          if (opts?.signal?.aborted) resolve();
          else opts?.signal?.addEventListener?.('abort', resolve);
        }),
      ]);
      if (opts?.signal?.aborted) {
        throw new Error('Generation aborted by user');
      }
    },
  });

  const runService = new env.ConversationRunService(storage, execution);
  const taskRunner = new env.ConversationTaskRunner(runService, 3);
  const cloudSession = new env.ChatCloudDialogueSession();
  cloudSession.start({
    kvStore: storage.kv,
    currentConversation: () => convMap.get('conv-local-1') ?? null,
    mutateConversation: (id, update) => runService.mutateStoredConversation(id, update),
    error: (msg) => { throw new Error('Unexpected error: ' + msg); },
    autoScrollEnabled: () => false,
    jumpToBottom: () => {},
    taskRunner: () => taskRunner,
  });

  const ChatComposerSession = loadChatComposerSession({
    ...domain,
    firstImageBlockingIssueForSend: async () => null,
  });
  const ChatSmartUiSession = loadChatSmartUiSession(domain);
  const smartUi = new ChatSmartUiSession();
  smartUi.start({}, () => {});
  const composer = new ChatComposerSession();
  composer.start({
    kvStore: storage.kv,
    runService,
    currentConversation: () => convMap.get('conv-local-1') ?? null,
    isSending: () => runService.snapshot('conv-local-1')?.sending ?? false,
    currentQueue: () => [],
    currentCompletionNotice: () => null,
    setCompletionNotice: () => {},
    error: (msg) => { throw new Error('Composer error: ' + msg); },
    resolveChoice: async () => ({ provider: {}, model: { customHeaders: [], customBodies: [] } }),
    loadOcrSeed: async () => null,
    probeOcrHealth: async () => ({}),
    submit: (cmd) => { runService.start('conv-local-1', cmd); return true; },
    dismissKeyboard: () => {},
    autoScrollEnabled: () => false,
    jumpToBottom: () => {},
    openDeepRead: () => {},
    captureContinuation: () => null,
    continuationAvailable: () => false,
    continuationCurrent: () => true,
    loadMentionRoles: async () => [],
    abilityContext: () => ({}),
    cloudDialogue: () => cloudSession,
  });

  // 1. Send Long Task A via composer
  composer.setInputText('长任务 A：请分析系统架构');
  await composer.send();
  assert.equal(composer.inputText, '', 'Composer should clear immediately after submitting Task A');
  await taskAStep1Started.promise;

  // Verify composer is NOT blocked while Task A is running
  assert.equal(runService.snapshot('conv-local-1')?.sending ?? false, false);
  const activeAfterA = cloudSession.runningTasks();
  assert.equal(activeAfterA.length, 1);
  const taskAId = activeAfterA[0].workItemId;
  assert.equal(activeAfterA[0].status, 'running');
  assert.ok(!activeAfterA[0].progressText.includes('\n'), 'Progress text must be single-line');

  // 2. While Task A is still running Step 1, send Question B (explicit independent prefix -> concurrent task B)
  const source = domain.currentMessages(convMap.get('conv-local-1'))[0];
  const quote = domain.buildComposerReplyDraft(source, 'conv-local-1');
  composer.setReplyDraft(quote);
  composer.setInputText('独立问题 B：1+1等于几？');
  await composer.send();
  assert.equal(composer.inputText, '');

  const tasksInConv = taskRunner.tasksForConversation('conv-local-1');
  assert.equal(tasksInConv.length, 2);
  const taskARec = tasksInConv[0];
  const taskBRec = tasksInConv[1];
  await taskRunner.waitForTask(taskBRec.taskId);

  // Verify Question B finished BEFORE Task A finished!
  assert.equal(taskBRec.status, 'completed');
  assert.equal(taskARec.status, 'running');
  assert.ok(taskBRec.resultText.includes('短问题 B 的回答：1+1=2'));

  // 3. Explicitly select Task A for follow-up (`补充`) and send Follow-up 1 while Task A is still in Step 1
  cloudSession.toggleFollowupTarget(taskAId);
  assert.equal(cloudSession.followupTargetWorkItemId, taskAId);
  composer.setReplyDraft(quote);
  composer.setInputText('请重点补充性能部分');
  await composer.send();
  assert.equal(cloudSession.followupTargetWorkItemId, '', 'Follow-up target should reset after sending');

  // Before Step 1 finishes, Follow-up 1 must be in `received` state
  let inputsForConv = taskRunner.inputsForConversation('conv-local-1');
  const followup1 = inputsForConv.find((i) => i.kind === 'followup' && i.text.includes('请重点补充性能部分'));
  assert.ok(followup1);
  assert.equal(followup1.state, 'received');

  // 4. Release Task A Step 1 so Task A reaches its next reasoning boundary and consumes Follow-up 1
  releaseTaskAStep1.resolve();
  await taskAStep2Started.promise;

  assert.equal(followup1.state, 'consumed', 'Follow-up 1 must transition to consumed at reasoning boundary');
  assert.equal(taskAPrompts.length, 2);
  assert.ok(
    taskAPrompts[1].some((txt) => txt.includes('请重点补充性能部分')),
    'Task A Step 2 reasoning must include consumed Follow-up 1',
  );

  // 5. Send Follow-up 2 during Step 2, then immediately stop Task A before Step 2 finishes
  cloudSession.toggleFollowupTarget(taskAId);
  composer.setInputText('未消费的补充说明 2');
  await composer.send();
  inputsForConv = taskRunner.inputsForConversation('conv-local-1');
  const followup2 = inputsForConv.find((i) => i.kind === 'followup' && i.text.includes('未消费的补充说明 2'));
  assert.ok(followup2);
  assert.equal(followup2.state, 'received');

  await cloudSession.stopTask(taskAId);
  await taskRunner.waitForTask(taskAId);

  assert.equal(taskARec.status, 'cancelled');
  assert.equal(followup1.state, 'consumed');
  assert.equal(followup2.state, 'cancelled', 'Unconsumed follow-up must become cancelled when Task A is stopped');

  // Verify Grok-Bot-style node positions in the conversation:
  // Step 1 uncommitted streaming draft was withdrawn on thinking-phase preemption,
  // so Task B stays anchored right after User B and Task A's replanned continuation anchors right below Follow-up 1.
  const finalConv = convMap.get('conv-local-1');
  for (const body of ['独立问题 B：1+1等于几？', '请重点补充性能部分']) {
    const posted = domain.currentMessages(finalConv).find(m => m.role === 'user' && domain.toText(m).includes(body));
    assert.deepEqual(posted?.replyTo, domain.buildLocalReplyToFromDraft(quote));
  }
  const nodeIds = finalConv.messageNodes.map((n) => n.id);
  const idxUserB = nodeIds.indexOf(taskBRec.userNodeId);
  const idxAssistantB = nodeIds.indexOf(taskBRec.assistantNodeId);
  const idxFollowup1 = finalConv.messageNodes.findIndex(
    (n) => n.messages.some((m) => m.id === followup1.messageId));
  const idxAssistantAStage2 = nodeIds.indexOf(taskARec.assistantNodeId);
  assert.equal(idxAssistantB, idxUserB + 1, 'Task B result must stay anchored right after User B');
  assert.equal(idxAssistantAStage2, idxFollowup1 + 1, 'Task A continuation after follow-up must anchor right below Follow-up 1');

  const assistantAStage2Msg = domain.nodeCurrentMessage(finalConv.messageNodes[idxAssistantAStage2]);
  const assistantBMsg = domain.nodeCurrentMessage(finalConv.messageNodes[idxAssistantB]);
  assert.ok(
    !domain.currentMessages(finalConv).some((m) => m.role === 'assistant' && domain.toText(m).includes('长任务 A 第一阶段')),
    'Uncommitted streaming draft from preempted Step 1 must be withdrawn',
  );
  assert.ok(domain.toText(assistantAStage2Msg).includes('长任务 A 第二阶段'));
  assert.equal(domain.toText(assistantBMsg), '短问题 B 的回答：1+1=2');
});

test('local_agent_async: concurrency cap queues excess tasks with visible queued state and auto-starts on slot release, across multiple conversations', async () => {
  const env = createRuntimeEnvironment();
  const conv1 = domain.patchConversation(domain.makeConversation('conv-1'), { title: '会话 1' });
  const conv2 = domain.patchConversation(domain.makeConversation('conv-2'), { title: '会话 2' });
  const { storage, convMap } = createInMemoryStorage([conv1, conv2]);

  const gates = {
    t1: deferred(),
    t2: deferred(),
    t3: deferred(),
  };
  const started = {
    t1: deferred(),
    t2: deferred(),
    t3: deferred(),
  };

  const execution = makeFakeExecution({
    streamHandler: async (_ctx, messages, onChunk) => {
      const userMsgs = messages.filter((m) => m.role === 'user');
      const lastUserText = userMsgs.length > 0 ? domain.toText(userMsgs[userMsgs.length - 1]) : '';
      const key = lastUserText.includes('任务 3') ? 't3' : (lastUserText.includes('任务 2') ? 't2' : 't1');
      started[key].resolve();
      await gates[key].promise;
      const reply = domain.makeUIMessage('assistant', [
        { type: 'text', text: `${key} 完成`, metadata: null },
      ]);
      onChunk({ choices: [{ delta: reply, message: null, finishReason: 'stop' }], usage: null });
    },
  });

  const runService = new env.ConversationRunService(storage, execution);
  // Set concurrency cap = 2
  const taskRunner = new env.ConversationTaskRunner(runService, 2);

  const t1 = await taskRunner.submitQuestion('conv-1', [{ type: 'text', text: '任务 1', metadata: null }], '任务 1');
  const t2 = await taskRunner.submitQuestion('conv-2', [{ type: 'text', text: '任务 2', metadata: null }], '任务 2');
  const t3 = await taskRunner.submitQuestion('conv-1', [{ type: 'text', text: '任务 3', metadata: null }], '任务 3');

  await Promise.all([started.t1.promise, started.t2.promise]);

  // Task 1 (conv-1) and Task 2 (conv-2) are running concurrently; Task 3 exceeds cap=2 and is queued!
  assert.equal(t1.status, 'running');
  assert.equal(t2.status, 'running');
  assert.equal(t3.status, 'queued');
  assert.ok(t3.progressText.includes('[queued]'));
  assert.equal(taskRunner.runningTaskCount(), 2);
  assert.equal(taskRunner.queuedTaskCount(), 1);

  const t3Input = taskRunner.inputsForConversation('conv-1').find((i) => i.taskId === t3.taskId);
  assert.equal(t3Input.state, 'received', 'Queued task initial input is received until scheduled');

  // Complete Task 1 -> Task 3 should automatically start!
  gates.t1.resolve();
  await taskRunner.waitForTask(t1.taskId);
  await started.t3.promise;

  assert.equal(t1.status, 'completed');
  assert.equal(t3.status, 'running');
  assert.equal(t3Input.state, 'consumed', 'Task 3 input transitions to consumed when scheduled');

  gates.t2.resolve();
  gates.t3.resolve();
  await Promise.all([taskRunner.waitForTask(t2.taskId), taskRunner.waitForTask(t3.taskId)]);

  assert.equal(t2.status, 'completed');
  assert.equal(t3.status, 'completed');
  assert.equal(domain.currentMessages(convMap.get('conv-2')).length, 2);
  assert.equal(domain.currentMessages(convMap.get('conv-1')).length, 4);
});

test('local_agent_async: background keep-alive reporting and honest interrupted recovery on restart after OS kill', async () => {
  const env = createRuntimeEnvironment();
  const conv = domain.patchConversation(domain.makeConversation('conv-recover'), { title: '重启恢复测试' });
  const { storage, convMap } = createInMemoryStorage([conv]);

  const inFlightStarted = deferred();
  const neverResolves = deferred();

  const execution = makeFakeExecution({
    streamHandler: async (_ctx, _messages, onChunk) => {
      const chunk = domain.makeUIMessage('assistant', [
        { type: 'text', text: '输出了一半的内容', metadata: null },
      ]);
      onChunk({ choices: [{ delta: chunk, message: null, finishReason: null }], usage: null });
      inFlightStarted.resolve();
      await neverResolves.promise;
    },
  });

  const runService1 = new env.ConversationRunService(storage, execution);
  const runner1 = new env.ConversationTaskRunner(runService1, 1);

  const runningTask = await runner1.submitQuestion(
    'conv-recover',
    [{ type: 'text', text: '将被系统杀掉的任务', metadata: null }],
    '将被系统杀掉的任务',
  );
  await inFlightStarted.promise;

  const followupInput = await runner1.submitFollowup(
    'conv-recover',
    runningTask.taskId,
    [{ type: 'text', text: '未消费的补充', metadata: null }],
    '未消费的补充',
  );
  assert.equal(followupInput.state, 'received');

  // Verify background keep-alive was reported for runningTask.taskId and AppStorage('chatGenerating') is true
  assert.equal(env.appStorageMap.get('chatGenerating'), true);
  assert.ok(
    env.keepAliveEvents.some((e) => e.runId === runningTask.taskId && e.generationActive === true),
    'BackgroundGenerationKeepAlive must receive generationActive=true for local task runId',
  );

  // Simulate OS kill + app restart: instantiate a brand-new RunService + TaskRunner against the persisted storage
  const runService2 = new env.ConversationRunService(storage, execution);
  const runner2 = new env.ConversationTaskRunner(runService2, 2);
  await runner2.ensureHydrated();

  const recoveredTasks = runner2.tasksForConversation('conv-recover');
  assert.equal(recoveredTasks.length, 1);
  assert.equal(recoveredTasks[0].status, 'interrupted');
  assert.ok(recoveredTasks[0].progressText.includes('[interrupted]'));

  const recoveredInputs = runner2.inputsForConversation('conv-recover');
  const recoveredFollowup = recoveredInputs.find((i) => i.requestId === followupInput.requestId);
  assert.ok(recoveredFollowup);
  assert.equal(recoveredFollowup.state, 'cancelled');

  const recoveredConv = convMap.get('conv-recover');
  const assistantNode = recoveredConv.messageNodes.find((n) => n.id === runningTask.assistantNodeId);
  assert.ok(assistantNode);
  const assistantText = domain.toText(domain.nodeCurrentMessage(assistantNode));
  assert.ok(
    assistantText.includes('[任务因应用退出已中断]'),
    `Expected interrupted marker in assistant message, got: ${assistantText}`,
  );
  neverResolves.resolve();
});

test('P0-3: triageInboundTurn routes stop/status/independent/default-steer, in-place followup receipts, attachment-safe restore, and fillSuggestion prefill', async () => {
  assert.deepEqual(domain.triageInboundTurn('停。'), { route: 'stop', stopAll: false });
  assert.deepEqual(domain.triageInboundTurn('全部停下！'), { route: 'stop', stopAll: true });
  assert.deepEqual(domain.triageInboundTurn('现在到哪了？'), { route: 'status', stopAll: false });
  assert.deepEqual(domain.triageInboundTurn('换个话题：帮我写首诗'), { route: 'independent', stopAll: false });
  assert.deepEqual(domain.triageInboundTurn('改成用严格模式'), { route: 'steer', stopAll: false });
  assert.deepEqual(domain.triageInboundTurn('顺便检查一下边界条件'), { route: 'steer', stopAll: false });
  // Ambiguous defaults to STEER
  assert.deepEqual(domain.triageInboundTurn('只看 chat 模块'), { route: 'steer', stopAll: false });

  // Attachment-safe restorePendingMessage + fillSuggestion prefill (no auto-send)
  const ChatComposerSession = loadChatComposerSession({
    ...domain,
    firstImageBlockingIssueForSend: async () => null,
  });
  let conv = domain.makeConversation('conv-p03');
  let clearedSuggestions = 0;
  let focusedInput = 0;
  let takePendingCalls = 0;
  let submits = 0;
  const errors = [];
  const composer = new ChatComposerSession();
  composer.start({
    kvStore: { get: async () => null, put: async () => {}, delete: async () => {} },
    runService: {
      isBusy: () => false,
      append: async () => {},
      enqueue: async () => {},
      takePending: async () => { takePendingCalls++; return null; },
      cancelPending: async () => {},
      resumePending: async () => {},
      clearPending: async () => {},
      dismissCompletion: () => {},
      snapshot: () => null,
    },
    currentConversation: () => conv,
    isSending: () => false,
    currentQueue: () => [],
    currentCompletionNotice: () => null,
    setCompletionNotice: () => {},
    error: (m) => errors.push(m),
    resolveChoice: async () => null,
    loadOcrSeed: async () => ({}),
    probeOcrHealth: async () => ({}),
    submit: () => { submits++; return true; },
    dismissKeyboard: () => {},
    autoScrollEnabled: () => false,
    jumpToBottom: () => {},
    captureContinuation: () => null,
    continuationAvailable: () => false,
    continuationCurrent: () => true,
    loadMentionRoles: async () => [],
    abilityContext: () => ({}),
    clearSuggestions: () => { clearedSuggestions++; },
    requestInputFocus: () => { focusedInput++; },
  });

  // Restore while pendingImages is non-empty -> blocked, preserves draft & image, zero takePending calls
  composer.setInputText('现有草稿');
  composer.pendingImages = ['file:///tmp/photo.png'];
  composer.restorePendingMessage('pending-1');
  assert.equal(takePendingCalls, 0);
  assert.equal(composer.inputText, '现有草稿');
  assert.deepEqual(composer.pendingImages, ['file:///tmp/photo.png']);
  assert.match(errors.at(-1), /请先发送或移除输入框中的附件/);

  // fillSuggestion prefills draft + clears suggestions + requests focus, NEVER sends
  composer.fillSuggestion('请给出最终改动清单');
  assert.equal(composer.inputText, '请给出最终改动清单');
  assert.equal(clearedSuggestions > 0, true);
  assert.equal(focusedInput, 1);
  assert.equal(submits, 0);

  // LocalTaskRunner in-place followup receipt transitions: queued -> applied / not_applied
  const env = createRuntimeEnvironment();
  const convMap = new Map();
  const baseConv = domain.makeConversation('conv-p03-receipts');
  convMap.set(baseConv.id, baseConv);
  const kvMap = new Map();
  const storage = {
    kv: {
      get: async (k) => (kvMap.has(k) ? kvMap.get(k) : null),
      put: async (k, v) => { kvMap.set(k, String(v)); },
      delete: async (k) => { kvMap.delete(k); },
    },
    repository: {
      getById: async (id) => convMap.get(id) ?? null,
      save: async (c) => { convMap.set(c.id, c); },
    },
    compactStore: { getCompacts: async () => [], deleteByConversation: async () => {} },
    loadAssistants: async () => [domain.makeAssistant({ id: 'a1', name: 'A' })],
  };
  const step1Gate = deferred();
  const step1Started = deferred();
  const step2Started = deferred();
  let calls = 0;
  const execution = makeFakeExecution({
    streamHandler: async (_ctx, _msgs, onChunk, opts) => {
      calls++;
      if (calls === 1) {
        onChunk({ choices: [{ delta: domain.makeAssistantMessage('第一阶段'), message: null, finishReason: null }], usage: null });
        step1Started.resolve();
        await step1Gate.promise;
        onChunk({ choices: [{ delta: domain.makeAssistantMessage('完成阶段一'), message: null, finishReason: 'stop' }], usage: null });
        return;
      }
      onChunk({ choices: [{ delta: domain.makeAssistantMessage('第二阶段'), message: null, finishReason: null }], usage: null });
      step2Started.resolve();
      await new Promise((_res, rej) => {
        if (opts?.signal?.aborted) rej(new Error('aborted'));
        else opts?.signal?.addEventListener?.('abort', () => rej(new Error('aborted')));
      });
    },
  });
  const runService = new env.ConversationRunService(storage, execution);
  const runner = new env.ConversationTaskRunner(runService, 2);
  const task = await runner.submitQuestion(baseConv.id, [{ type: 'text', text: '长任务', metadata: null }], '长任务', baseConv);
  await step1Started.promise;

  const f1 = await runner.submitFollowup(baseConv.id, task.taskId, [{ type: 'text', text: '追问1', metadata: null }], '追问1');
  let msg1 = domain.currentMessages(convMap.get(baseConv.id)).find((m) => m.id === f1.messageId);
  assert.equal(domain.readFollowupReceipt(msg1)?.state, 'queued');

  step1Gate.resolve();
  await step2Started.promise;
  msg1 = domain.currentMessages(convMap.get(baseConv.id)).find((m) => m.id === f1.messageId);
  assert.equal(domain.readFollowupReceipt(msg1)?.state, 'applied');

  const f2 = await runner.submitFollowup(baseConv.id, task.taskId, [{ type: 'text', text: '追问2', metadata: null }], '追问2');
  await runner.stopTask(baseConv.id, task.taskId);
  await runner.waitForTask(task.taskId);
  const msg2 = domain.currentMessages(convMap.get(baseConv.id)).find((m) => m.id === f2.messageId);
  assert.equal(domain.readFollowupReceipt(msg2)?.state, 'not_applied');
});

function emitAssistantParts(onChunk, parts) {
  onChunk({
    choices: [{ delta: domain.makeUIMessage('assistant', parts), message: null, finishReason: 'stop' }],
    usage: null,
  });
}

function emitAssistantText(onChunk, text) {
  emitAssistantParts(onChunk, [{ type: 'text', text, metadata: null }]);
}

function subAgentToolCall(id, name, input) {
  return { type: 'tool', toolCallId: id, toolName: name, input: JSON.stringify(input),
    output: [], approvalState: { type: 'auto' }, metadata: null };
}

async function makeSuperAgentHarness(streamHandler, childStream, storedEnabled) {
  const env = createRuntimeEnvironment();
  const id = 'local-super-agent';
  const { storage, convMap } = createInMemoryStorage([domain.makeConversation(id)]);
  if (storedEnabled !== undefined) {
    await storage.kv.put('agent_runtime', JSON.stringify({ subAgent: { enabled: storedEnabled } }));
  }
  const setting = await env.createEntryAgentPromptSettingsPort(storage.kv).getSubAgentSetting();
  const execution = makeFakeExecution({ streamHandler });
  const originalPrepare = execution.prepareSeed;
  execution.prepareSeed = async () => {
    const seed = await originalPrepare();
    seed.runtime.api.streamText = (messages, params, onChunk, opts) =>
      streamHandler(null, messages, onChunk, opts, params.tools.map((tool) => tool.name));
    seed.agentRuntime.autoApproveAllToolCalls = false;
    seed.agentRuntime.autoApproveHighRiskToolCalls = false;
    seed.subAgentEnabled = setting.enabled;
    return seed;
  };
  const seed = await execution.prepareSeed();
  const childGeneration = new domain.ChatStreamSubAgentGenerationPort({
    resolveModel: async () => seed.runtime.resolvedChoice.model,
    resolveAssistant: async () => ({
      assistant: seed.runtime.assistant,
      generationRetry: domain.makeGenerationRetrySetting({ enabled: false }),
      autoApproveTools: false,
      autoApproveHighRiskTools: false,
    }),
    makeProvider: (_model, params) => ({
      streamText: (messages, onChunk, opts) =>
        childStream(messages, onChunk, opts, params.tools.map((tool) => tool.name)),
    }),
  });
  let nextRun = 0;
  const manager = new domain.SubAgentManager({
    getSubAgentSetting: () => setting,
    runner: new domain.GenerationSubAgentRunner(childGeneration),
    agentTaskStore: { register: async () => {}, update: async () => {} },
    sessionAccessGrantStore: new domain.SessionAccessGrantStore(),
    transcript: { exists: async () => false, appendText: async () => {} },
    newId: () => 'child-' + ++nextRun,
    now: Date.now,
    transcriptPathForRun: (runId) => '/' + runId,
  });
  const service = new env.ConversationRunService(storage, execution);
  const runner = new env.ConversationTaskRunner(service);
  const localDialogue = new env.ChatCloudDialogueSession();
  localDialogue.start({
    kvStore: storage.kv,
    currentConversation: () => convMap.get(id),
    mutateConversation: (conversationId, update) => service.mutateStoredConversation(conversationId, update),
    error: (message) => assert.fail(message),
    autoScrollEnabled: () => false,
    jumpToBottom() {},
    taskRunner: () => runner,
  });
  const orchestrator = new env.LocalSuperAgentOrchestrator(manager, service);
  const searchCalls = [];
  const baseTools = ['search_web', 'scrape_web', 'file_write'].map((name) => domain.makeAgentTool({
    name, description: name,
    execute: async () => {
      searchCalls.push(name);
      return [{ type: 'text', text: 'Controlled evidence', metadata: null }];
    },
  }));
  let toolLoads = 0;
  execution.buildToolLoop = (ctx) => env.buildConversationToolLoop(ctx, {
    prepareTools: async () => ({ profiledTools: baseTools, terminalGuard: null }),
    compressProvider: () => seed.runtime.api,
    warnIfToolAbilityMissing() {},
    createSkillTools: async () => [],
    createCatalog: async () => ({ tools: baseTools, baseTools }),
    createAutoApprovalReview: () => undefined,
    loadSubAgentTools: async () => {
      toolLoads++;
      return new domain.SubAgentTools({
        manager, parentConversationId: id, parentToolsProvider: () => ctx.baseTools,
        dispatchBatchId: ctx.allowAsyncDispatch ? ctx.runId : undefined,
        onAsyncDispatch: ctx.allowAsyncDispatch ? orchestrator.bind(ctx) : undefined,
        isModelCouncilEnabled: () => false,
      }).getTools();
    },
  });
  return {
    manager, service, setting, id, searchCalls,
    toolLoads: () => toolLoads,
    send: async (text) => {
      assert.equal(await localDialogue.submitLocalComposer(id, domain.makeUserMessage(text).parts, text), true);
      const task = runner.recentTasks(12).find((candidate) => candidate.title === text);
      assert.ok(task, 'local composer must create a task');
      await runner.waitForTask(task.taskId);
      assert.equal(task.status, 'completed');
    },
    messages: () => domain.currentMessages(convMap.get(id)),
  };
}

function dispatchCall(id, objective, delivery) {
  return subAgentToolCall(id, 'subagent_start', {
    delivery,
    custom_subagent: { name: objective, tool_profile: 'web_read' },
    task: { objective },
  });
}

test('Super Agent releases the conversation, joins two real child runs and appends one private synthesis',
  { timeout: 5000 }, async () => {
    const first = deferred();
    const second = deferred();
    const bothSearching = deferred();
    const bStarted = deferred();
    const finishB = deferred();
    const synthesisStarted = deferred();
    const finishSynthesis = deferred();
    const delivered = deferred();
    const terminals = [];
    let childrenSearching = 0;
    let wakeups = 0;
    const harness = await makeSuperAgentHarness(async (ctx, messages, onChunk, _opts, tools) => {
      const lastUser = domain.toText(messages.findLast((message) => message.role === 'user'));
      if (ctx?.isWakeupSynthesis) {
        wakeups++;
        assert.equal(ctx.allowAsyncDispatch, false);
        assert.equal(tools, undefined);
        assert.match(lastUser, /证据 Alpha/);
        assert.match(lastUser, /证据 Beta/);
        synthesisStarted.resolve();
        await finishSynthesis.promise;
        emitAssistantText(onChunk, '整理好了，两份来源分别支持 Alpha 和 Beta。');
      } else if (lastUser === '请调查 A') {
        const receipts = messages.at(-1).parts.filter((part) => part.type === 'tool');
        if (receipts.length === 0) {
          assert.ok(tools.includes('subagent_start'));
          emitAssistantParts(onChunk, [dispatchCall('a1', 'Alpha', 'async'), dispatchCall('a2', 'Beta')]);
        } else {
          assert.deepEqual(tools, []);
          const [left, right] = receipts.map((part) => JSON.parse(part.output[0].text));
          assert.equal(left.status, 'dispatched');
          assert.equal(right.status, 'dispatched');
          assert.equal(left.batch_id, right.batch_id);
          assert.notEqual(left.run_id, right.run_id);
          emitAssistantText(onChunk, '我把两部分分头查，整理好就发你。');
        }
      } else if (lastUser === '问题 B') {
        bStarted.resolve();
        await finishB.promise;
        emitAssistantText(onChunk, 'B 的答案是 42。');
      } else {
        assert.equal(lastUser, '问题 C');
        emitAssistantText(onChunk, 'C 的答案是 43。');
      }
    }, async (messages, onChunk, _opts, tools) => {
      const objective = domain.toText(messages.find((message) => message.role === 'user'));
      const alpha = objective.includes('Alpha');
      const label = alpha ? 'Alpha' : 'Beta';
      const childLast = messages.at(-1);
      if (childLast.role === 'user') {
        assert.ok(tools.includes('search_web'));
        assert.ok(tools.includes('scrape_web'));
        assert.ok(!tools.includes('file_write') && !tools.includes('subagent_start'));
        if (++childrenSearching === 2) bothSearching.resolve();
        await (alpha ? first.promise : second.promise);
        emitAssistantParts(onChunk, [subAgentToolCall(label, alpha ? 'search_web' : 'scrape_web', {})]);
      } else if (!childLast.parts.some((part) => part.toolName === 'subagent_report')) {
        emitAssistantParts(onChunk, [subAgentToolCall('report-' + label, 'subagent_report', {
          summary: '证据 ' + label,
          evidence: ['Controlled source ' + label],
        })]);
      } else emitAssistantText(onChunk, '已核对 ' + label);
    });
    harness.manager.onRunTerminal(() => { throw new Error('isolated observer'); });
    const firstTerminal = deferred();
    const secondTerminal = deferred();
    harness.manager.onRunTerminal((run) => {
      terminals.push(run.runId);
      if (terminals.length === 1) firstTerminal.resolve();
      if (terminals.length === 2) secondTerminal.resolve();
    });
    const unsubscribe = harness.service.subscribe(harness.id, (snapshot) => {
      if (!snapshot.sending && harness.messages().some((m) => domain.toText(m).includes('整理好了'))) delivered.resolve();
    });
    assert.equal(harness.setting.enabled, true);
    assert.equal(harness.setting.allowDynamicSubAgents, true);
    assert.ok(harness.setting.maxConcurrentRuns >= 3);
    await harness.send('请调查 A');
    await bothSearching.promise;
    assert.equal(harness.service.isBusy(harness.id), false);
    assert.equal(harness.manager.listActive().length, 2);
    assert.match(domain.toText(harness.messages().at(-1)), /分头查/);

    const b = harness.send('问题 B');
    await bStarted.promise;
    assert.equal(harness.manager.listActive().length, 2);
    first.resolve();
    await firstTerminal.promise;
    assert.equal(wakeups, 0);
    second.resolve();
    await secondTerminal.promise;
    assert.equal(wakeups, 0);
    finishB.resolve();
    await b;
    await synthesisStarted.promise;
    const c = harness.send('问题 C');
    await new Promise(setImmediate);
    assert.ok(!harness.messages().some((message) => domain.toText(message) === '问题 C'));
    finishSynthesis.resolve();
    await delivered.promise;
    await c;
    await harness.manager.cancel(terminals[0]);
    assert.equal(wakeups, 1);
    assert.equal(harness.toolLoads(), 3);
    assert.equal(terminals.length, 2);
    assert.deepEqual(harness.searchCalls, ['search_web', 'scrape_web']);
    const stored = harness.messages();
    assert.deepEqual(stored.map((message) => message.role),
      ['user', 'assistant', 'user', 'assistant', 'assistant', 'user', 'assistant']);
    assert.deepEqual(stored.filter((message) => message.role === 'user').map(domain.toText),
      ['请调查 A', '问题 B', '问题 C']);
    assert.equal(domain.toText(stored[3]), 'B 的答案是 42。');
    assert.equal(domain.toText(stored[4]), '整理好了，两份来源分别支持 Alpha 和 Beta。');
    assert.equal(domain.toText(stored[6]), 'C 的答案是 43。');
    unsubscribe();
  });

test('Super Agent answers light questions directly and skips synthesis when the task center cancels all children',
  { timeout: 5000 }, async () => {
    const childStarted = deferred();
    const childAborted = deferred();
    let wakeups = 0;
    const harness = await makeSuperAgentHarness(async (ctx, messages, onChunk) => {
      if (ctx?.isWakeupSynthesis) { wakeups++; return; }
      const last = messages.at(-1);
      if (last.role === 'user' && domain.toText(last) === '你好') {
        emitAssistantText(onChunk, '你好！');
      } else if (last.role === 'user') {
        emitAssistantParts(onChunk, [dispatchCall('stop', '待取消任务', 'async')]);
      } else emitAssistantText(onChunk, '我去查查。');
    }, async (_messages, _onChunk, opts) => {
      childStarted.resolve();
      await new Promise((resolve) => opts.signal.addEventListener('abort', resolve));
      childAborted.resolve();
    });
    await harness.send('你好');
    assert.equal(harness.manager.recentRuns(10).length, 0);
    assert.equal(domain.toText(harness.messages().at(-1)), '你好！');
    await harness.send('请调查');
    await childStarted.promise;
    const [run] = harness.manager.listActive();
    const payload = await harness.manager.cancel(run.runId);
    await childAborted.promise;
    assert.equal(payload.status, 'cancelled');
    assert.equal(harness.manager.listActive().length, 0);
    assert.equal(wakeups, 0);
    assert.equal(harness.messages().length, 4);
  });

test('Super Agent honors a persisted disabled setting before mounting tools', { timeout: 5000 }, async () => {
  const harness = await makeSuperAgentHarness(async (_ctx, _messages, onChunk, _opts, tools) => {
    assert.ok(tools.every((name) => !name.startsWith('subagent_')));
    emitAssistantText(onChunk, '我来直接回答。');
  }, async () => assert.fail('disabled settings must prevent child provider calls'), false);
  assert.equal(harness.setting.enabled, false);
  await harness.send('请调查 A');
  assert.equal(harness.toolLoads(), 0);
  assert.equal(harness.manager.recentRuns(10).length, 0);
});

test('live_interjection: 问进度不打断原任务（快通道与超时回退均播报真实阶段且不中断）', { timeout: 5000 }, async () => {
  const env = createRuntimeEnvironment();
  const convId = 'conv-live-status';
  const initialConv = domain.patchConversation(domain.makeConversation(convId), { title: '进度测试' });
  const { storage, convMap } = createInMemoryStorage([initialConv]);

  const toolStarted = deferred();
  const releaseTool = deferred();
  let taskAborted = false;
  let toolExecutions = 0;

  const slowTool = domain.makeAgentTool({
    name: 'slow_inspect',
    description: 'slow inspect tool',
    execute: async (_args, signal) => {
      toolExecutions++;
      toolStarted.resolve();
      await releaseTool.promise;
      if (signal?.aborted) taskAborted = true;
      return [{ type: 'text', text: JSON.stringify({ status: 'ok', found: 3 }), metadata: null }];
    },
  });

  let streamStep = 0;
  let fastClassifyCalls = 0;
  const execution = makeFakeExecution({
    tools: [slowTool],
    streamHandler: async (_ctx, _messages, onChunk, opts) => {
      opts?.signal?.addEventListener?.('abort', () => { taskAborted = true; });
      streamStep++;
      if (streamStep === 1) {
        emitAssistantParts(onChunk, [{
          type: 'tool',
          toolCallId: 'call-inspect-1',
          toolName: 'slow_inspect',
          input: '{}',
          output: [],
          approvalState: { type: 'auto' },
          metadata: null,
        }]);
        return;
      }
      emitAssistantText(onChunk, '巡检完成，共发现 3 条记录。');
    },
  });
  execution.classifyLiveInterjection = async (_cid, prompt) => {
    fastClassifyCalls++;
    if (fastClassifyCalls === 1) {
      assert.match(prompt, /executing_tools/);
      assert.match(prompt, /slow_inspect/);
      return JSON.stringify({
        route: 'status',
        stop_all: false,
        reply: '当前正在执行 slow_inspect，没有卡住，完成后立刻把结果发你。',
      });
    }
    // 第二次模拟超时 -> 回退本地真实状态回复
    return await new Promise(() => {});
  };

  const runService = new env.ConversationRunService(storage, execution);
  const runner = new env.ConversationTaskRunner(runService, 3);
  const cloudSession = new env.ChatCloudDialogueSession();
  cloudSession.start({
    kvStore: storage.kv,
    currentConversation: () => convMap.get(convId) ?? null,
    mutateConversation: (id, update) => runService.mutateStoredConversation(id, update),
    error: (msg) => assert.fail('Unexpected error: ' + msg),
    autoScrollEnabled: () => false,
    jumpToBottom: () => {},
    taskRunner: () => runner,
  });

  const taskA = await runner.submitQuestion(convId, domain.makeUserMessage('帮我做一次深度巡检').parts, '帮我做一次深度巡检');
  await toolStarted.promise;

  // 1. 快通道问进度：立刻上屏回调 + 回复真实进展，不打断原任务
  let clearedImmediately = false;
  const res1 = await runner.submitLiveInterjection(
    convId,
    domain.makeUserMessage('怎么了，卡住了吗？').parts,
    '怎么了，卡住了吗？',
    { onUserMessagePersisted: () => { clearedImmediately = true; } },
  );
  assert.equal(clearedImmediately, true);
  assert.equal(res1.route, 'status');
  assert.equal(res1.decision?.source, 'llm_fast');
  assert.equal(taskA.status, 'running');
  assert.equal(taskAborted, false);

  // 2. 超时回退问进度：100ms 超时回退本地真实状态回复，同样不打断
  const res2 = await runner.submitLiveInterjection(
    convId,
    domain.makeUserMessage('还在跑吗').parts,
    '还在跑吗',
    { timeoutMs: 100 },
  );
  assert.equal(res2.route, 'status');
  assert.equal(res2.decision?.source, 'local_fallback');
  assert.match(res2.decision?.replyText ?? '', /正在/);
  assert.doesNotMatch(res2.decision?.replyText ?? '', /slow_inspect/);
  assert.equal(taskA.status, 'running');

  releaseTool.resolve();
  await runner.waitForTask(taskA.taskId);
  assert.equal(taskA.status, 'completed');
  assert.equal(taskAborted, false);
  assert.equal(toolExecutions, 1);

  const msgs = domain.currentMessages(convMap.get(convId));
  assert.ok(msgs.some((m) => m.role === 'assistant' && domain.toText(m).includes('巡检完成，共发现 3 条记录')));
  assert.ok(msgs.some((m) => m.role === 'assistant' && domain.toText(m).includes('没有卡住')));
  // 不重复消息
  assert.equal(msgs.filter((m) => m.role === 'user' && domain.toText(m) === '怎么了，卡住了吗？').length, 1);
});

test('local chat projects a fresh persona status after steering and keeps it out of storage', { timeout: 5000 }, async () => {
  const env = createRuntimeEnvironment();
  const id = 'conv-persona-steer';
  const { storage, convMap } = createInMemoryStorage([domain.makeConversation(id)]);
  const firstStatus = deferred();
  const replanned = deferred();
  const reply = deferred();
  const headlineVisible = deferred();
  const prompts = [];
  let firstSignal;
  let calls = 0;
  const execution = makeFakeExecution({
    streamHandler: async (_ctx, messages, onChunk, opts) => {
      if (++calls === 1) {
        await new Promise((_resolve, reject) =>
          opts.signal.addEventListener('abort', () => reject(new Error('preempted'))));
        return;
      }
      assert.ok(messages.some(message => domain.toText(message).includes('哄我')));
      replanned.resolve();
      await reply.promise;
      emitAssistantText(onChunk, '来，先抱抱你。');
    },
  });
  execution.createPersonaStatus = (_seed, changed) => new domain.PersonaStatusRequest(
    () => new AbortController(),
    async (prompt, signal) => {
      prompts.push(prompt);
      if (prompts.length === 1) {
        firstSignal = signal;
        firstStatus.resolve();
        return new Promise(resolve => signal.addEventListener('abort', () => resolve('旧状态')));
      }
      return '在哄着呢';
    },
    changed,
  );
  const service = new env.ConversationRunService(storage, execution);
  const runner = new env.ConversationTaskRunner(service);
  const off = runner.subscribe(() => {
    if ([...runner.personaHeadlines(id).values()].includes('在哄着呢')) headlineVisible.resolve();
  });

  const task = await runner.submitQuestion(id, domain.makeUserMessage('赵大哥赵大哥').parts, '赵大哥赵大哥');
  await firstStatus.promise;
  assert.equal(calls, 1, 'main response started without waiting for persona status');
  const interjection = await runner.submitLiveInterjection(id, domain.makeUserMessage('哄我').parts, '哄我');
  assert.equal(interjection.route, 'steer');
  assert.equal(firstSignal.aborted, true);
  await replanned.promise;
  await headlineVisible.promise;
  assert.match(prompts[0], /用户最新消息：赵大哥赵大哥/);
  assert.match(prompts[1], /用户刚刚追加：哄我/);
  const messages = domain.currentMessages(convMap.get(id));
  const projections = domain.projectAssistantTurns(messages, new Set([task.assistantMessageId]),
    new Set(), runner.personaHeadlines(id));
  assert.equal(projections[messages.length - 1].turnProgress?.headline, '在哄着呢');
  assert.doesNotMatch(JSON.stringify(convMap.get(id)), /在哄着呢|旧状态/);
  reply.resolve();
  await runner.waitForTask(task.taskId);
  assert.equal(runner.personaHeadlines(id).size, 0);
  assert.doesNotMatch(JSON.stringify(convMap.get(id)), /在哄着呢|旧状态/);
  off();
});

test('createPersonaStatusRequest follows v2 streaming early-abort, model priority, tool stripping, and SIWC support', { timeout: 5000 }, async () => {
  const env = createRuntimeEnvironment();
  const captured = [];
  const resolvedOrder = [];
  let abortedEarly = false;
  let chunksDelivered = 0;
  const baseChoice = {
    providerContainerId: 'p1',
    provider: { type: 'google', id: 'p1', apiKey: 'k' },
    model: {
      id: 'm1',
      modelId: 'gemini-2.5-flash',
      displayName: 'Gemini Flash',
      abilities: ['tool', 'reasoning'],
      inputModalities: ['text'],
      outputModalities: ['text'],
      tools: ['search', 'url_context'],
      customHeaders: [],
      customBodies: [{ key: 'tools', value: ['should_not_pass'] }],
    },
  };
  const seed = { runtime: { resolvedChoice: baseChoice } };
  const ports = {
    readTitleReference: async () => ({ providerId: 'p1', modelId: 'title-model' }),
    readSuggestionReference: async () => ({ providerId: 'p1', modelId: 'suggestion-model' }),
    resolveTaskChoiceChain: async (refs) => {
      resolvedOrder.push(refs.map((r) => r.modelId));
      return baseChoice;
    },
    prepareProviderApi: async () => ({
      streamText: async (_msgs, params, onChunk, opts) => {
        captured.push(params);
        for (const piece of ['\n', '「查GPT6.2」！😊', '\n这段多余解释不应继续消费']) {
          if (opts?.signal?.aborted) {
            abortedEarly = true;
            throw new Error('Generation cancelled');
          }
          chunksDelivered++;
          onChunk({ choices: [{ delta: domain.makeAssistantMessage(piece), message: null, finishReason: null }], usage: null });
          if (opts?.signal?.aborted) {
            abortedEarly = true;
            throw new Error('Generation cancelled');
          }
        }
      },
      generateText: async () => { throw new Error('generateText should not be called'); },
    }),
  };

  const done = deferred();
  const req = env.createPersonaStatusRequest(seed, ports, () => {
    if (req.headline === '查GPT6.2') done.resolve();
  });
  req.refresh('查一下 GPT6.2', false);
  await done.promise;
  assert.deepEqual(resolvedOrder, [['title-model', 'suggestion-model']]);
  assert.equal(captured.length, 1);
  assert.equal(captured[0].maxTokens, 24);
  assert.equal(captured[0].temperature, 0.6);
  assert.equal(captured[0].reasoningLevel, 'off');
  assert.deepEqual(captured[0].tools, []);
  assert.deepEqual(captured[0].model.tools, []);
  assert.deepEqual(captured[0].customBody, []);
  assert.equal(abortedEarly, true, 'stream must abort immediately after first non-empty line');
  assert.equal(chunksDelivered, 3);
  req.dispose();

  // chatgpt_siwc 不再被一刀切跳过：正常短词可流式返回；无换行跑长 >32 字符立即 abort 并静默回退
  let siwcCalls = 0;
  let siwcRunawayAborted = false;
  const siwcChoice = {
    providerContainerId: 'p-siwc',
    provider: { type: 'openai', id: 'p-siwc', authMode: 'chatgpt_siwc', apiKey: '' },
    model: baseChoice.model,
  };
  const siwcPorts = {
    readTitleReference: async () => ({ providerId: '', modelId: '' }),
    readSuggestionReference: async () => ({ providerId: '', modelId: '' }),
    resolveTaskChoiceChain: async () => siwcChoice,
    prepareProviderApi: async () => {
      const callNo = ++siwcCalls;
      return {
        streamText: async (_msgs, _params, onChunk, opts) => {
          if (callNo === 1) {
            onChunk({ choices: [{ delta: domain.makeAssistantMessage('在哄着呢\n多余解释'), message: null, finishReason: null }], usage: null });
            if (opts?.signal?.aborted) throw new Error('Generation cancelled');
            return;
          }
          for (let i = 0; i < 10; i++) {
            onChunk({ choices: [{ delta: domain.makeAssistantMessage('这是一段停不下来的长文本'), message: null, finishReason: null }], usage: null });
            if (opts?.signal?.aborted) {
              siwcRunawayAborted = true;
              throw new Error('Generation cancelled');
            }
          }
        },
        generateText: async () => { throw new Error('generateText should not be called'); },
      };
    },
  };
  const siwcDone = deferred();
  const siwcReq = env.createPersonaStatusRequest({ runtime: { resolvedChoice: siwcChoice } }, siwcPorts, () => {
    if (siwcReq.headline === '在哄着呢') siwcDone.resolve();
  });
  siwcReq.refresh('哄我', false);
  await siwcDone.promise;
  assert.equal(siwcCalls, 1);

  siwcReq.refresh('跑长测试', false);
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(siwcCalls, 2);
  assert.equal(siwcRunawayAborted, true, 'runaway stream >32 chars must abort early');
  assert.equal(siwcReq.headline, '');
  siwcReq.dispose();
});

test('live_interjection: 无工具思考期抢占撤回未提交草稿、静默 steer 不插机器人气泡、并保持 provider role 交替', { timeout: 5000 }, async () => {
  const env = createRuntimeEnvironment();
  const convId = 'conv-live-preempt';
  const initialConv = domain.patchConversation(domain.makeConversation(convId), { title: '思考期抢占' });
  const { storage, convMap } = createInMemoryStorage([initialConv]);

  const step1Started = deferred();
  const step1Aborted = deferred();
  const capturedProviderCalls = [];
  let callIndex = 0;
  let classifyCalls = 0;

  const execution = makeFakeExecution({
    streamHandler: async (_ctx, messages, onChunk, opts) => {
      callIndex++;
      capturedProviderCalls.push(messages.map((m) => ({ role: m.role, text: domain.toText(m) })));
      if (callIndex === 1) {
        onChunk({
          choices: [{ delta: domain.makeAssistantMessage('未提交的旧草稿内容…'), message: null, finishReason: null }],
          usage: null,
        });
        step1Started.resolve();
        await new Promise((_res, rej) => {
          if (opts?.signal?.aborted) { step1Aborted.resolve(); rej(new Error('preempted')); return; }
          opts?.signal?.addEventListener?.('abort', () => { step1Aborted.resolve(); rej(new Error('preempted')); });
        });
        return;
      }
      emitAssistantText(onChunk, '已按 Python 方案给出最终结果。');
    },
  });
  execution.classifyLiveInterjection = async () => {
    classifyCalls++;
    return JSON.stringify({
      route: 'status',
      stop_all: false,
      reply: '我正在准备你刚才的请求，目前还没有开始执行任何工具',
    });
  };

  const runService = new env.ConversationRunService(storage, execution);
  const runner = new env.ConversationTaskRunner(runService, 3);

  const task = await runner.submitQuestion(convId, domain.makeUserMessage('用 Java 写个脚本').parts, '用 Java 写个脚本');
  await step1Started.promise;

  // 纯思考/流式期（无工具执行）插话改向：零延迟静默 steer，不调分类器、不插机器人 ack/status 气泡
  const interjection = await runner.submitLiveInterjection(
    convId,
    domain.makeUserMessage('改成用 Python').parts,
    '改成用 Python',
  );
  assert.equal(interjection.route, 'steer');
  assert.equal(interjection.decision?.replyText, '');
  assert.equal(classifyCalls, 0);
  await step1Aborted.promise;
  await runner.waitForTask(task.taskId);

  assert.equal(task.status, 'completed');
  assert.equal(capturedProviderCalls.length, 2);

  // 第二次 provider 请求不得出现连续同 role（user+user），且包含原始任务与新补充
  const secondRoles = capturedProviderCalls[1].filter((m) => m.role !== 'system').map((m) => m.role);
  for (let i = 1; i < secondRoles.length; i++) {
    assert.notEqual(secondRoles[i], secondRoles[i - 1], `Provider roles must strictly alternate: ${secondRoles.join(',')}`);
  }
  const secondUserJoined = capturedProviderCalls[1].filter((m) => m.role === 'user').map((m) => m.text).join('\n');
  assert.match(secondUserJoined, /用 Java 写个脚本/);
  assert.match(secondUserJoined, /改成用 Python/);

  const finalMsgs = domain.currentMessages(convMap.get(convId));
  // 未提交草稿已撤回，不留在最终时间线中，也不插入任何机器人 ack/status 假气泡
  assert.equal(finalMsgs.some((m) => domain.toText(m).includes('未提交的旧草稿内容')), false);
  assert.equal(finalMsgs.some((m) => domain.readInterjectionKind(m) !== null), false);
  const texts = finalMsgs.map((m) => `${m.role}:${domain.toText(m)}`);
  const idxOrig = texts.findIndex((t) => t === 'user:用 Java 写个脚本');
  const idxSteer = texts.findIndex((t) => t === 'user:改成用 Python');
  const idxFinal = texts.findIndex((t) => t === 'assistant:已按 Python 方案给出最终结果。');
  assert.ok(idxOrig >= 0 && idxSteer === idxOrig + 1 && idxFinal === idxSteer + 1,
    `Unexpected timeline order: ${JSON.stringify(texts)}`);
});

test('live_interjection: 工具期安全边界吸收（原子工具安全完成，同批未启动工具填入 not_sent/replan_required 并重规划）', { timeout: 5000 }, async () => {
  const env = createRuntimeEnvironment();
  const convId = 'conv-live-tool-absorb';
  const initialConv = domain.patchConversation(domain.makeConversation(convId), { title: '工具期吸收' });
  const { storage, convMap } = createInMemoryStorage([initialConv]);

  const tool1Started = deferred();
  const releaseTool1 = deferred();
  const executedTools = [];

  const tool1 = domain.makeAgentTool({
    name: 'step_one_write',
    description: 'atomic step 1',
    execute: async () => {
      executedTools.push('step_one_write');
      tool1Started.resolve();
      await releaseTool1.promise;
      return [{ type: 'text', text: JSON.stringify({ status: 'ok', step: 1 }), metadata: null }];
    },
  });
  const tool2 = domain.makeAgentTool({
    name: 'step_two_write',
    description: 'atomic step 2',
    execute: async () => {
      executedTools.push('step_two_write');
      return [{ type: 'text', text: JSON.stringify({ status: 'ok', step: 2 }), metadata: null }];
    },
  });

  const step2ReceivedMessages = [];
  let callIndex = 0;
  const execution = makeFakeExecution({
    tools: [tool1, tool2],
    streamHandler: async (_ctx, messages, onChunk) => {
      callIndex++;
      if (callIndex === 1) {
        emitAssistantParts(onChunk, [
          { type: 'tool', toolCallId: 't1', toolName: 'step_one_write', input: '{}', output: [], approvalState: { type: 'auto' }, metadata: null },
          { type: 'tool', toolCallId: 't2', toolName: 'step_two_write', input: '{}', output: [], approvalState: { type: 'auto' }, metadata: null },
        ]);
        return;
      }
      step2ReceivedMessages.push(...messages);
      emitAssistantText(onChunk, '已完成第一步并跳过第二步，按新方案处理完毕。');
    },
  });
  execution.classifyLiveInterjection = async () => JSON.stringify({
    route: 'steer',
    stop_all: false,
    reply: '收到，等第一步完成后立刻改用新方案，不再跑第二步。',
  });

  const runService = new env.ConversationRunService(storage, execution);
  const runner = new env.ConversationTaskRunner(runService, 3);

  const task = await runner.submitQuestion(convId, domain.makeUserMessage('依次执行两步写入').parts, '依次执行两步写入');
  await tool1Started.promise;

  // tool1 正在执行时插话改向：不中止 tool1，等待其安全完成后跳过 tool2
  const interjection = await runner.submitLiveInterjection(
    convId,
    domain.makeUserMessage('别执行第二步了，换新方案').parts,
    '别执行第二步了，换新方案',
  );
  assert.equal(interjection.route, 'steer');
  assert.equal(task.status, 'running');

  releaseTool1.resolve();
  await runner.waitForTask(task.taskId);

  assert.equal(task.status, 'completed');
  assert.deepEqual(executedTools, ['step_one_write'], 'tool2 must not execute after steer arrives during tool1');

  // 校验第二轮发往 provider 的 assistant 工具消息配对合法：t1 为真实结果，t2 为 not_sent / replan_required
  const assistantWithTools = step2ReceivedMessages.find((m) => m.role === 'assistant' && m.parts.some((p) => p.type === 'tool'));
  assert.ok(assistantWithTools, 'replan turn must see the paired tool round');
  const t1Part = assistantWithTools.parts.find((p) => p.type === 'tool' && p.toolCallId === 't1');
  const t2Part = assistantWithTools.parts.find((p) => p.type === 'tool' && p.toolCallId === 't2');
  assert.equal(JSON.parse(t1Part.output[0].text).status, 'ok');
  assert.equal(JSON.parse(t2Part.output[0].text).status, 'not_sent');
  assert.equal(JSON.parse(t2Part.output[0].text).reason, 'replan_required');
  assert.ok(step2ReceivedMessages.some((m) => m.role === 'user' && domain.toText(m).includes('别执行第二步了')));
});

test('live_interjection: 终态边界插话自动发起续答且不重复用户消息、移除队列满上限阻断', { timeout: 5000 }, async () => {
  const env = createRuntimeEnvironment();
  const convId = 'conv-live-terminal';
  const initialConv = domain.patchConversation(domain.makeConversation(convId), { title: '终态边界续答' });
  const { storage, convMap } = createInMemoryStorage([initialConv]);

  const toolStarted = deferred();
  const finishTool = deferred();
  const classifyGate = deferred();
  const classifyEntered = deferred();
  let calls = 0;

  const analyzeTool = domain.makeAgentTool({
    name: 'analyze_state',
    description: 'analyze current state',
    execute: async () => {
      toolStarted.resolve();
      await finishTool.promise;
      return [{ type: 'text', text: JSON.stringify({ status: 'ok' }), metadata: null }];
    },
  });

  const execution = makeFakeExecution({
    tools: [analyzeTool],
    streamHandler: async (_ctx, messages, onChunk) => {
      calls++;
      if (calls === 1) {
        emitAssistantParts(onChunk, [
          { type: 'tool', toolCallId: 't-term', toolName: 'analyze_state', input: '{}', output: [], approvalState: { type: 'auto' }, metadata: null },
        ]);
        return;
      }
      if (calls === 2) {
        emitAssistantText(onChunk, '第一轮答案已收尾。');
        return;
      }
      const userTexts = messages.filter((m) => m.role === 'user').map((m) => domain.toText(m)).join('\n');
      assert.match(userTexts, /顺便补一个要点清单/);
      emitAssistantText(onChunk, '续答已补充要点清单。');
    },
  });
  execution.classifyLiveInterjection = async () => {
    classifyEntered.resolve();
    await classifyGate.promise;
    return JSON.stringify({ route: 'steer', stop_all: false, reply: '收到，马上补充要点清单。' });
  };

  const runService = new env.ConversationRunService(storage, execution);
  const runner = new env.ConversationTaskRunner(runService, 2);

  // 1. 验证 ConversationRunService 底层缓冲不再以 20 条上限抛出「消息队列已满」
  const holdRunConv = domain.makeConversation('conv-no-cap');
  convMap.set('conv-no-cap', holdRunConv);
  for (let i = 0; i < 25; i++) {
    await runService.enqueue('conv-no-cap', domain.makeUserMessage(`buf-${i}`).parts, false);
  }
  await runService.clearPending('conv-no-cap');

  // 2. 启动工具任务 A，并在快通道分流窗口内让任务 A 进入 completed 终态
  const taskA = await runner.submitQuestion(convId, domain.makeUserMessage('先分析现状').parts, '先分析现状');
  await toolStarted.promise;

  let persistedBeforeClassify = false;
  const interjectionPromise = runner.submitLiveInterjection(
    convId,
    domain.makeUserMessage('顺便补一个要点清单').parts,
    '顺便补一个要点清单',
    { onUserMessagePersisted: () => { persistedBeforeClassify = true; } },
  );
  await classifyEntered.promise;
  assert.equal(persistedBeforeClassify, true, 'User interjection must persist and clear composer before triage finishes');

  // 任务 A 恰好在此终态边界自然完成
  finishTool.resolve();
  await runner.waitForTask(taskA.taskId);
  assert.equal(taskA.status, 'completed');

  // 快通道返回 steer -> 自动转入一次续答任务，绝不丢用户输入
  classifyGate.resolve();
  const result = await interjectionPromise;
  assert.equal(result.route, 'steer');
  assert.notEqual(result.taskId, taskA.taskId, 'Terminal-boundary interjection must spawn continuation task');
  await runner.waitForTask(result.taskId);

  const finalMsgs = domain.currentMessages(convMap.get(convId));
  assert.equal(
    finalMsgs.filter((m) => m.role === 'user' && domain.toText(m) === '顺便补一个要点清单').length,
    1,
    'Terminal-boundary continuation must reuse the existing user message node without duplication',
  );
  const interjectionUserMsg = finalMsgs.find((m) => m.role === 'user' && domain.toText(m) === '顺便补一个要点清单');
  assert.equal(domain.readFollowupReceipt(interjectionUserMsg)?.state, 'applied');
  assert.ok(finalMsgs.some((m) => m.role === 'assistant' && domain.toText(m).includes('续答已补充要点清单')));
});
