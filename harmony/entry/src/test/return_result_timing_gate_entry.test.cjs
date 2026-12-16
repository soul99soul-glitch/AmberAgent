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

const CLOUD_CONN = {
  gatewayId: 'gw-cloud-1',
  name: 'Amber 云端',
  addrs: ['cloud.amber.example'],
  port: 443,
  fingerprint: 'cloud-spki-fp',
  deviceId: 'dev-hm-1',
  token: 'tok-cloud-1',
  slot: 'cloud',
};

function makeReturnResultHandoff({ id, roundtripId, targetConversationId, text }) {
  return {
    id,
    kind: 'return_result',
    roundtripId,
    autoReturn: false,
    host: 'local',
    sourceDeviceId: 'dev-xiaomi-1',
    sourceDeviceName: '小米 17 Ultra',
    sourcePlatform: 'android',
    targetDeviceId: CLOUD_CONN.deviceId,
    pairedDeviceId: CLOUD_CONN.deviceId,
    gatewayId: CLOUD_CONN.gatewayId,
    targetConversationId,
    summary: text,
    messages: [{ role: 'assistant', text }],
    recentMessages: [{ role: 'assistant', text }],
    createdAtMs: Date.now(),
    expiresAtMs: Date.now() + 300_000,
    slot: 'cloud',
  };
}

/**
 * 构建集成测试环境：真实 ConversationRunService + 真实 CrossDeviceToolsRuntime +
 * 真实 CrossDeviceWave2Runtime + 真实 MacGatewayClient + 真实 ChatConversationPresentation
 * + 真实 ReturnResultTimingGate。
 */
function buildTimingGateEntryHarness({ runChatTurnImpl }) {
  domain.getReturnResultTimingGate().reset();
  const appStorage = new Map([['reduceMotion', false]]);
  globalThis.AppStorage = {
    get: (k) => appStorage.get(k),
    setOrCreate: (k, v) => appStorage.set(k, v),
  };
  globalThis.Observed = (cls) => cls;

  const kv = createMemoryKv({
    [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN),
  });

  const convStore = new Map();
  const repo = {
    async getById(id) { return convStore.get(id) ?? null; },
    async save(c) { convStore.set(c.id, c); },
  };

  const deletedHandoffIds = [];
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
          const url = new URL(req.url);
          if (req.method === 'DELETE' && url.pathname.startsWith('/v2/handoff/')) {
            const id = decodeURIComponent(url.pathname.slice('/v2/handoff/'.length));
            deletedHandoffIds.push(id);
            return createJsonResponse(200, { ok: true, id });
          }
          return createJsonResponse(404, { error: 'not found' });
        },
        cancel() {},
        close() {},
      };
    },
  };
  const utilMock = {
    TextDecoder: {
      create() {
        const dec = new TextDecoder('utf-8');
        return { decodeToString(bytes, opts) { return dec.decode(bytes, { stream: opts?.stream === true }); } };
      },
    },
    TextEncoder: { create() { return { encodeInto(s) { return new TextEncoder().encode(s); } }; } },
    Base64Helper: class Base64Helper {
      async encodeToString(bytes) { return Buffer.from(bytes).toString('base64'); }
      encodeToStringSync(bytes) { return Buffer.from(bytes).toString('base64'); }
      async decode(b64) { return new Uint8Array(Buffer.from(b64, 'base64')); }
    },
  };
  const hilogMock = { info() {}, warn() {}, error() {}, debug() {} };

  // 1. MacGatewayClient
  const gatewayMod = { exports: {} };
  new Function('exports', 'require', 'module', transpileEts('../main/ets/platform_impl/MacGatewayClient.ets'))(
    gatewayMod.exports,
    (id) => {
      if (id === '@kit.RemoteCommunicationKit') return { rcp: rcpMock };
      if (id === '@kit.ArkTS') return { util: utilMock };
      if (id === '@kit.PushKit') return { pushService: { getToken: async () => 'tok' } };
      if (id === '@kit.BasicServicesKit') return { deviceInfo: { marketName: 'HUAWEI Pura 90' } };
      if (id === '@kit.PerformanceAnalysisKit') return { hilog: hilogMock };
      if (id === '@amber/chat-domain') return domain;
      throw new Error(`Unexpected require in MacGatewayClient: ${id}`);
    },
    gatewayMod,
  );

  // 2. CrossDeviceWave2Runtime
  const wave2Mod = { exports: {} };
  new Function('exports', 'require', 'module', transpileEts('../main/ets/platform_impl/CrossDeviceWave2Runtime.ets'))(
    wave2Mod.exports,
    (id) => {
      if (id === '@kit.BasicServicesKit') return { batteryInfo: { batterySOC: 90, chargingStatus: 1 }, deviceInfo: { marketName: 'HUAWEI Pura 90' } };
      if (id === '@kit.NetworkKit') return { connection: { NetBearType: { BEARER_WIFI: 1 }, getDefaultNetSync: () => ({ netId: 1 }), getNetCapabilitiesSync: () => ({ bearerTypes: [1] }) } };
      if (id === '@kit.PerformanceAnalysisKit') return { hilog: hilogMock };
      if (id === '@kit.ImageKit') return { image: { createImageSource: () => ({ getImageInfo: async () => ({ size: { width: 10, height: 10 } }), createPixelMap: async () => ({ release: async () => {} }), release: async () => {} }) } };
      if (id === '@kit.ArkTS') return { util: utilMock };
      if (id === '@kit.CoreFileKit') return { fileIo: { mkdirSync() {}, openSync: () => ({ fd: 1 }), writeSync() {}, closeSync() {}, OpenMode: { CREATE: 1, TRUNC: 2, WRITE_ONLY: 4 } } };
      if (id === '@amber/chat-domain') return domain;
      if (id === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => kv };
      if (id === './PersonalTodoRuntime.ets') return { getPersonalTodoStore: () => ({ ensureLoaded: async () => ({ items: [] }) }) };
      if (id === './MemorySync.ets') return { syncMemoryNow: async () => ({ status: 'noop' }) };
      if (id === './AgentSoulSync.ets') return { getAgentSoulSynchronizer: () => ({ reconcile: async () => null }) };
      if (id === './MacGatewayClient.ets') return gatewayMod.exports;
      if (id === './MacGatewayTrustAuth.ets') return { isMacDecisionUnlockedForeground: async () => true };
      throw new Error(`Unexpected require in CrossDeviceWave2Runtime: ${id}`);
    },
    wave2Mod,
  );

  // 3. ConversationRunService
  const runServiceMod = { exports: {} };
  new Function('exports', 'require', 'module', transpileEts('../main/ets/platform_impl/ConversationRunService.ets'))(
    runServiceMod.exports,
    (id) => {
      if (id === '@amber/chat-domain') {
        return {
          ...domain,
          runChatTurnWithTools: runChatTurnImpl,
        };
      }
      if (id === 'BuildProfile') return { default: { DEBUG: false } };
      if (id === './SSHForegroundApproval.ets') return { assertSSHForegroundApproval: async () => {} };
      if (id === './ConversationRunAuxiliary.ets') return { refreshPersonaStatus() {} };
      if (id === './EntryAbortController.ets') return {
        EntryAbortController: class {
          constructor() {
            this.listeners = new Set();
            this.signal = {
              aborted: false,
              addEventListener: (_e, fn) => { this.listeners.add(fn); },
              removeEventListener: (_e, fn) => { this.listeners.delete(fn); },
            };
          }
          abort() {
            if (this.signal.aborted) return;
            this.signal.aborted = true;
            for (const fn of this.listeners) fn();
          }
        },
      };
      if (id === './ConversationRunGuard.ets') return {
        beginConversationRun: () => () => {},
        beginConversationCompaction: () => () => {},
        isConversationCompacting: () => false,
      };
      if (id === './BackgroundGenerationKeepAlive.ets') return { reportGenerationProgress() {} };
      if (id === './GenerationProgressTracker.ets') return {
        GenerationProgressTracker: class {
          seedBaseline() {}
          observe() { return { chars: 0, bytes: 0 }; }
          totals() { return { chars: 0, bytes: 0 }; }
        },
      };
      if (id === './ConversationBrowserGuard.ets') return { releaseConversationBrowserRun() {} };
      if (id === './NativePluginJsTransport.ets') return { cancelNativePluginJsConversation() {} };
      if (id === './CrossDeviceContinuityRuntime.ets') return {
        clearPendingConversationContinuity: async () => {},
        getCrossDeviceContinuityRuntime: () => ({ recordWakeupWhisper() {} }),
        markContinuityAutoGreeted: async () => {},
        readPendingConversationContinuity: async () => null,
        getPendingRoundtripReply: async () => null,
        findReplyingRoundtripForConversation: async () => null,
        updatePendingRoundtripReply: async () => null,
        dispatchCrossDeviceRoundtripTerminal: async () => {},
      };
      throw new Error(`Unexpected require in ConversationRunService: ${id}`);
    },
    runServiceMod,
  );

  const runService = new runServiceMod.exports.ConversationRunService(
    {
      kv,
      repository: repo,
      compactStore: { getCompacts: async () => [] },
      loadAssistants: async () => [{ id: 'asst-1', regexes: [] }],
    },
    {
      prepareSeed: async () => ({
        runtime: {
          modelContextWindowTokens: 8000,
          params: { model: { modelId: 'm1' } },
          assistant: { localTools: [], regexes: [] },
        },
        agentRuntime: {},
      }),
      materializeConversationDocuments: async (c) => c,
      materializeDocumentParts: async (p) => p,
      buildTurnDeps: (ctx) => ({
        assistant: { streamOutput: true, localTools: [], regexes: [] },
        store: { save: (c) => ctx.save(c) },
        provider: { streamText: async () => {} },
        signal: ctx.signal,
      }),
      buildToolLoop: async () => ({ tools: [] }),
      completeAuxiliary() {},
      evaluateCompletion: async () => null,
      scheduleApprovalTriage() {},
      cancelApprovalTriage() {},
      compactConversation: async () => ({ compacts: [], contextWindowTokens: 8000 }),
    },
  );

  // 4. CrossDeviceToolsRuntime
  const toolsMod = { exports: {} };
  let registeredReturnResultHandler = null;
  new Function('exports', 'require', 'module', transpileEts('../main/ets/platform_impl/CrossDeviceToolsRuntime.ets'))(
    toolsMod.exports,
    (id) => {
      if (id === '@kit.ArkTS') return { util: utilMock };
      if (id === '@kit.CoreFileKit') return { fileIo: { mkdirSync() {}, openSync: () => ({ fd: 1 }), writeSync() {}, closeSync() {}, OpenMode: { CREATE: 1, TRUNC: 2, WRITE_ONLY: 4 } } };
      if (id === '@amber/chat-domain') return domain;
      if (id === './MacGatewayClient.ets') return gatewayMod.exports;
      if (id === './CrossDeviceWave2Runtime.ets') return wave2Mod.exports;
      if (id === './ChatKvStoreProvider.ets') return {
        resolveChatKvStore: () => kv,
        resolveChatRepository: () => repo,
        resolveConversationRunService: () => runService,
      };
      if (id === './CrossDeviceContinuityRuntime.ets') return {
        buildContinuityPacketForConversation: async () => undefined,
        getActiveChatConversationId: () => '',
        getCrossDeviceContinuityRuntime: () => ({ clearHandoffPreviewSignal() {} }),
        getPendingRoundtripReply: async () => null,
        markContinuityAutoGreeted: async () => {},
        readPendingRoundtripReplies: async () => [],
        readPendingConversationContinuity: async () => null,
        registerCrossDeviceRoundtripTerminalHandler() {},
        registerIncomingHandoffHandlers: (_onContinue, onReturn) => { registeredReturnResultHandler = onReturn; },
        registerPendingRoundtripRecoveryHandler() {},
        savePendingConversationContinuity: async () => ({}),
        selectHandoffConversationIfEmpty() {},
        updatePendingRoundtripReply: async () => null,
        upsertPendingRoundtripReply: async () => {},
      };
      if (id === './SpecialistBotRuntime.ets') return { hydrateMainConversationId: async () => null };
      if (id === './AtomicJsonFile.ets') return {
        KeyedAsyncMutex: class { async withLock(_k, fn) { return await fn(); } },
      };
      if (id === './chat/ChatAttachmentIO.ets') return { mimeByName: () => 'text/plain', readUriBytes: () => new Uint8Array() };
      if (id === './voice/VoiceCallTools.ets') return { activeVoiceCallFor: () => null };
      if (id === './ImageCompress.ets') return { compressRemoteScreenBase64IfLarge: async (base64, mimeType) => ({ base64, mimeType }) };
      throw new Error(`Unexpected require in CrossDeviceToolsRuntime: ${id}`);
    },
    toolsMod,
  );

  // 5. ChatConversationPresentation
  const presentationMod = { exports: {} };
  new Function('exports', 'require', 'module', transpileEts('../main/ets/platform_impl/chat/ChatConversationPresentation.ets'))(
    presentationMod.exports,
    (id) => {
      if (id === '@kit.ArkUI') return { promptAction: { showToast() {} } };
      if (id === '@kit.IMEKit') return { inputMethod: { getController: () => ({ stopInputSession() {} }) } };
      if (id === '@kit.SensorServiceKit') return { vibrator: { startVibration() {} } };
      if (id === '@kit.PerformanceAnalysisKit') return { hilog: hilogMock };
      if (id === '@amber/chat-domain') return domain;
      if (id === '../ConversationRunGuard.ets') return { beginConversationRun: () => () => {}, conversationRestoreVersion: () => 0 };
      if (id === '../../components/StreamingFrameRate.ets') return { StreamingFrameRate: class { update() {} } };
      if (id === './ChatCompactionSupport.ets') return { chatCompactionErrorText: (e) => String(e), invalidateChatConversationCompacts: async () => {} };
      throw new Error(`Unexpected require in ChatConversationPresentation: ${id}`);
    },
    presentationMod,
  );

  const createPresentation = (paragraphBubbleMode) => {
    const pres = new presentationMod.exports.ChatConversationPresentation();
    pres.displaySettings = domain.makeDisplaySetting({ paragraphBubbleMode });
    pres.start({
      repository: repo,
      runService,
      recapService: { subscribe: () => () => {} },
      compactStore: { getCompacts: async () => [] },
      bindBrowserPage: () => () => {},
      bindBrowserHooks() {},
      refreshFavorites() {},
      refreshModel() {},
      refreshOcr() {},
      refreshPendingRows() {},
      publishRunDetails() {},
      publishModelContext() {},
      reconcileSmartUi() {},
      clearSmartUi() {},
      timelineState: () => ({ initialized: true }),
      clearTimeline() {},
      syncTimeline() {},
      projectConversation() {},
      resetTimeline() {},
      followStreamingUpdate() {},
      handleGenerateEnd() {},
      settleScroll() {},
      isGenerationActive: () => false,
      closeModelMenu() {},
      onRecapVisibilityChange() {},
      locateRecap() {},
      loadTaskPrompts: async () => ({}),
      resolveTitleChoice: async () => null,
      prepareProviderApi: async () => ({}),
    });
    return pres;
  };

  return {
    kv,
    convStore,
    repo,
    deletedHandoffIds,
    runService,
    tools: toolsMod.exports,
    registeredReturnResultHandler: () => registeredReturnResultHandler,
    createPresentation,
    appStorage,
  };
}

test('Entry Timing Gate: stages & dedups while C is busy (0 persist, 0 ACK), unblocks idle D, flushes FIFO after C completes', async () => {
  let releaseTurnC;
  const turnCStarted = new Promise((resolve) => {
    this._markStarted = resolve;
  });
  const turnCGate = new Promise((resolve) => { releaseTurnC = resolve; });

  const h = buildTimingGateEntryHarness({
    runChatTurnImpl: async (conv, userParts, deps) => {
      const userMsg = domain.makeUIMessage('user', userParts, { id: 'u-1' });
      const withUser = domain.patchConversation(conv, {
        messageNodes: conv.messageNodes.concat([domain.toMessageNode(userMsg)]),
      });
      await deps.store.save(withUser);
      this._markStarted();
      await turnCGate;
      const summaryMsg = domain.makeUIMessage('assistant', [{ type: 'text', text: '我已发给小米了，等它回消息。', metadata: null }], { id: 'asst-local-summary' });
      const finished = domain.patchConversation(withUser, {
        messageNodes: withUser.messageNodes.concat([domain.toMessageNode(summaryMsg)]),
      });
      await deps.store.save(finished);
      return finished;
    },
  });

  h.convStore.set('conv-c', domain.makeConversation('conv-c', [], { assistantId: 'asst-1' }));
  h.convStore.set('conv-d', domain.makeConversation('conv-d', [], { assistantId: 'asst-1' }));

  // Start active turn on C
  const handle = h.runService.send('conv-c', [{ type: 'text', text: '帮我问下小米电量', metadata: null }]);
  await turnCStarted;
  assert.equal(h.runService.isBusy('conv-c'), true);
  assert.equal(h.runService.isBusy('conv-d'), false);

  // While C is busy: arrive return_result #1 (twice via duplicate SSE/poll with different handoffId but same roundtripId) and #2
  const r1 = makeReturnResultHandoff({ id: 'ho-1', roundtripId: 'rt-1', targetConversationId: 'conv-c', text: '小米回复1：电量82%' });
  const r1Dup = makeReturnResultHandoff({ id: 'ho-1-dup', roundtripId: 'rt-1', targetConversationId: 'conv-c', text: '小米回复1：电量82%' });
  const r2 = makeReturnResultHandoff({ id: 'ho-2', roundtripId: 'rt-2', targetConversationId: 'conv-c', text: '小米回复2：已开启省电' });

  assert.equal(await h.tools.handleIncomingReturnResultHandoff(r1, h.kv), 'queued');
  assert.equal(await h.tools.handleIncomingReturnResultHandoff(r1Dup, h.kv), 'queued');
  assert.equal(await h.tools.handleIncomingReturnResultHandoff(r2, h.kv), 'queued');

  // Persist-Before-Ack: NOTHING persisted to C, NOTHING deleted on cloud, NOTHING added to dismissed_handoffs_v1
  assert.equal(domain.currentMessages(h.convStore.get('conv-c')).some((m) => m.id.startsWith('xdev-return-')), false);
  assert.deepEqual(h.deletedHandoffIds, []);
  assert.equal(await h.kv.get('dismissed_handoffs_v1'), null);
  assert.equal(domain.getReturnResultTimingGate().pendingCount('conv-c'), 2);

  // Idle conversation D is NOT blocked while C is busy
  const rD = makeReturnResultHandoff({ id: 'ho-d', roundtripId: 'rt-d', targetConversationId: 'conv-d', text: '另一个会话的回复' });
  assert.equal(await h.tools.handleIncomingReturnResultHandoff(rD, h.kv), 'applied');
  assert.equal(domain.currentMessages(h.convStore.get('conv-d')).map((m) => m.id).includes('xdev-return-rt-d'), true);
  assert.deepEqual(h.deletedHandoffIds, ['ho-d']);

  // Finish C's turn -> automatic FIFO flush & ACK
  releaseTurnC();
  await handle.done;
  await domain.getReturnResultTimingGate().flushConversation('conv-c');

  const finalIds = domain.currentMessages(h.convStore.get('conv-c')).map((m) => m.id);
  assert.deepEqual(finalIds, ['u-1', 'asst-local-summary', 'xdev-return-rt-1', 'xdev-return-rt-2']);
  assert.deepEqual(h.deletedHandoffIds, ['ho-d', 'ho-1', 'ho-2']);
  assert.equal(domain.getReturnResultTimingGate().pendingCount('conv-c'), 0);
  domain.getReturnResultTimingGate().reset();
});

test('Entry Timing Gate: waits for paragraphBubbleMode reveal completion, and flushes C even when user switched to D', async () => {
  let releaseTurn;
  let markStarted;
  const resetTurn = () => {
    const started = new Promise((resolve) => { markStarted = resolve; });
    const gate = new Promise((resolve) => { releaseTurn = resolve; });
    return { started, gate };
  };
  let currentTurn = resetTurn();

  const h = buildTimingGateEntryHarness({
    runChatTurnImpl: async (conv, userParts, deps) => {
      const userMsg = domain.makeUIMessage('user', userParts, { id: `u-${conv.id}` });
      const withUser = domain.patchConversation(conv, {
        messageNodes: conv.messageNodes.concat([domain.toMessageNode(userMsg)]),
      });
      await deps.store.save(withUser);
      markStarted();
      await currentTurn.gate;
      const summaryMsg = domain.makeUIMessage('assistant', [{ type: 'text', text: '整段气泡的最终总结', metadata: null }], { id: `asst-${conv.id}` });
      const finished = domain.patchConversation(withUser, {
        messageNodes: withUser.messageNodes.concat([domain.toMessageNode(summaryMsg)]),
      });
      await deps.store.save(finished);
      return finished;
    },
  });

  h.convStore.set('conv-para', domain.makeConversation('conv-para', [], { assistantId: 'asst-1' }));
  h.convStore.set('conv-bg', domain.makeConversation('conv-bg', [], { assistantId: 'asst-1' }));
  h.convStore.set('conv-other', domain.makeConversation('conv-other', [], { assistantId: 'asst-1' }));

  // Part A: Viewing conv-para with paragraphBubbleMode=true
  const pres = h.createPresentation(true);
  pres.attachConversationRun('conv-para', false);
  const handleA = h.runService.send('conv-para', [{ type: 'text', text: '问小米', metadata: null }]);
  await currentTurn.started;

  const retPara = makeReturnResultHandoff({ id: 'ho-para', roundtripId: 'rt-para', targetConversationId: 'conv-para', text: '小米整段后到达的回复' });
  assert.equal(await h.tools.handleIncomingReturnResultHandoff(retPara, h.kv), 'queued');

  releaseTurn();
  await handleA.done;

  // Run finished, BUT ChatConversationPresentation registered pending reveal handoff -> STILL NOT flushed or ACKed!
  assert.equal(h.runService.isBusy('conv-para'), false);
  assert.equal(domain.getReturnResultTimingGate().isConversationRevealing('conv-para'), true);
  assert.equal(domain.currentMessages(h.convStore.get('conv-para')).some((m) => m.id === 'xdev-return-rt-para'), false);
  assert.deepEqual(h.deletedHandoffIds, []);

  // ParagraphBubbleCard mounts and holds reveal lease until animateTo.onFinish
  const leaseId = domain.getReturnResultTimingGate().beginBubbleReveal('conv-para', 5000);
  assert.equal(domain.currentMessages(h.convStore.get('conv-para')).some((m) => m.id === 'xdev-return-rt-para'), false);
  assert.deepEqual(h.deletedHandoffIds, []);

  // Reveal finishes -> immediately persists and ACKs
  domain.getReturnResultTimingGate().endBubbleReveal('conv-para', leaseId);
  await domain.getReturnResultTimingGate().flushConversation('conv-para');
  assert.deepEqual(
    domain.currentMessages(h.convStore.get('conv-para')).map((m) => m.id),
    ['u-conv-para', 'asst-conv-para', 'xdev-return-rt-para'],
  );
  assert.deepEqual(h.deletedHandoffIds, ['ho-para']);

  // Part B: User switches away from conv-bg to conv-other before conv-bg finishes -> must still flush conv-bg!
  currentTurn = resetTurn();
  pres.attachConversationRun('conv-bg', false);
  const handleB = h.runService.send('conv-bg', [{ type: 'text', text: '后台会话提问', metadata: null }]);
  await currentTurn.started;

  const retBg = makeReturnResultHandoff({ id: 'ho-bg', roundtripId: 'rt-bg', targetConversationId: 'conv-bg', text: '切走后落盘的回复' });
  assert.equal(await h.tools.handleIncomingReturnResultHandoff(retBg, h.kv), 'queued');

  // Switch away to conv-other while conv-bg is still generating
  pres.attachConversationRun('conv-other', false);
  assert.equal(domain.getReturnResultTimingGate().pendingCount('conv-bg'), 1);

  releaseTurn();
  await handleB.done;
  await domain.getReturnResultTimingGate().flushConversation('conv-bg');

  assert.deepEqual(
    domain.currentMessages(h.convStore.get('conv-bg')).map((m) => m.id),
    ['u-conv-bg', 'asst-conv-bg', 'xdev-return-rt-bg'],
  );
  assert.deepEqual(h.deletedHandoffIds, ['ho-para', 'ho-bg']);
  pres.dispose();
  domain.getReturnResultTimingGate().reset();
});

test('Entry Timing Gate: cancelled and failed terminal runs both flush staged return_result and ACK cloud', async () => {
  let mode = 'cancel';
  let markStarted;
  let releaseFail;
  let startedPromise = new Promise((resolve) => { markStarted = resolve; });
  let failGate = new Promise((resolve) => { releaseFail = resolve; });

  const h = buildTimingGateEntryHarness({
    runChatTurnImpl: async (conv, userParts, deps) => {
      const userMsg = domain.makeUIMessage('user', userParts, { id: `u-${mode}` });
      const withUser = domain.patchConversation(conv, {
        messageNodes: conv.messageNodes.concat([domain.toMessageNode(userMsg)]),
      });
      await deps.store.save(withUser);
      markStarted();
      if (mode === 'cancel') {
        await new Promise((resolve) => {
          if (deps.signal.aborted) { resolve(); return; }
          deps.signal.addEventListener('abort', resolve);
        });
        return withUser;
      }
      await failGate;
      throw new Error('simulated provider network error');
    },
  });

  h.convStore.set('conv-cancel', domain.makeConversation('conv-cancel', [], { assistantId: 'asst-1' }));
  h.convStore.set('conv-fail', domain.makeConversation('conv-fail', [], { assistantId: 'asst-1' }));

  // 1. Cancelled terminal state flushes & ACKs
  const cancelHandle = h.runService.send('conv-cancel', [{ type: 'text', text: '先问一下', metadata: null }]);
  await startedPromise;
  const retCancel = makeReturnResultHandoff({ id: 'ho-cancel', roundtripId: 'rt-cancel', targetConversationId: 'conv-cancel', text: '取消后仍要送达的回复' });
  assert.equal(await h.tools.handleIncomingReturnResultHandoff(retCancel, h.kv), 'queued');
  assert.deepEqual(h.deletedHandoffIds, []);

  h.runService.cancel('conv-cancel', cancelHandle.runId);
  await cancelHandle.done.catch(() => {});
  await domain.getReturnResultTimingGate().flushConversation('conv-cancel');

  assert.equal(domain.currentMessages(h.convStore.get('conv-cancel')).some((m) => m.id === 'xdev-return-rt-cancel'), true);
  assert.deepEqual(h.deletedHandoffIds, ['ho-cancel']);

  // 2. Failed terminal state flushes & ACKs
  mode = 'fail';
  startedPromise = new Promise((resolve) => { markStarted = resolve; });
  const failHandle = h.runService.send('conv-fail', [{ type: 'text', text: '触发失败', metadata: null }]);
  await startedPromise;
  const retFail = makeReturnResultHandoff({ id: 'ho-fail', roundtripId: 'rt-fail', targetConversationId: 'conv-fail', text: '失败后仍要送达的回复' });
  assert.equal(await h.tools.handleIncomingReturnResultHandoff(retFail, h.kv), 'queued');
  assert.deepEqual(h.deletedHandoffIds, ['ho-cancel']);

  releaseFail();
  await assert.rejects(() => failHandle.done, /simulated provider network error/);
  await domain.getReturnResultTimingGate().flushConversation('conv-fail');

  assert.equal(domain.currentMessages(h.convStore.get('conv-fail')).some((m) => m.id === 'xdev-return-rt-fail'), true);
  assert.deepEqual(h.deletedHandoffIds, ['ho-cancel', 'ho-fail']);
  domain.getReturnResultTimingGate().reset();
});

test('Entry Timing Gate: SSE handoff.created for busy conversation stages without tearing down stream, then flushes on idle', async () => {
  let markStarted;
  let releaseTurn;
  const started = new Promise((resolve) => { markStarted = resolve; });
  const gate = new Promise((resolve) => { releaseTurn = resolve; });

  const h = buildTimingGateEntryHarness({
    runChatTurnImpl: async (conv, userParts, deps) => {
      const userMsg = domain.makeUIMessage('user', userParts, { id: 'u-sse' });
      const withUser = domain.patchConversation(conv, {
        messageNodes: conv.messageNodes.concat([domain.toMessageNode(userMsg)]),
      });
      await deps.store.save(withUser);
      markStarted();
      await gate;
      const summary = domain.makeUIMessage('assistant', [{ type: 'text', text: '本端总结完毕', metadata: null }], { id: 'asst-sse' });
      const doneConv = domain.patchConversation(withUser, {
        messageNodes: withUser.messageNodes.concat([domain.toMessageNode(summary)]),
      });
      await deps.store.save(doneConv);
      return doneConv;
    },
  });
  h.convStore.set('conv-sse', domain.makeConversation('conv-sse', [], { assistantId: 'asst-1' }));

  // Load real CrossDeviceSseRuntime wired to real CrossDeviceToolsRuntime
  const sseMod = { exports: {} };
  const opened = [];
  let closeCount = 0;
  new Function('exports', 'require', 'module', transpileEts('../main/ets/platform_impl/CrossDeviceSseRuntime.ets'))(
    sseMod.exports,
    (id) => {
      if (id === '@amber/chat-domain') return domain;
      if (id === '@kit.PerformanceAnalysisKit') return { hilog: { info() {}, warn() {}, error() {} } };
      if (id === '../di/AppContainer.ets') return { getChatKvStore: () => h.kv, getConversationRunService: () => h.runService };
      if (id === './MacGatewayClient.ets') return {
        MacGatewayClient: {
          of: () => ({
            openEventStream(opts) { opened.push(opts); return { close() { closeCount++; } }; },
            pollDeviceCalls: async () => [],
          }),
        },
        MacGatewayError: class extends Error {},
        clearRevokedGatewayPairing: async () => {},
        loadDualSlotGateways: async () => ({ cloud: CLOUD_CONN, mac: null }),
      };
      if (id === './DeviceToolMailboxRuntime.ets') return { getDeviceToolMailboxRuntime: () => ({ setSseManaged() {}, handleIncomingSseCall: async () => {} }) };
      if (id === './CrossDeviceContinuityRuntime.ets') return { getCrossDeviceContinuityRuntime: () => ({ onSseConnectionChanged() {}, pullPendingHandoffsNow: async () => {} }) };
      if (id === './CrossDeviceToolsRuntime.ets') return h.tools;
      if (['./CrossDeviceWave2Runtime.ets', './AgentSoulSync.ets', './MemorySync.ets'].includes(id)) return {};
      throw new Error(`Unexpected require in CrossDeviceSseRuntime: ${id}`);
    },
    sseMod,
  );

  const sse = sseMod.exports.getCrossDeviceSseRuntime();
  const handle = h.runService.send('conv-sse', [{ type: 'text', text: '给小米发消息', metadata: null }]);
  await started;

  try {
    sse.onForeground(h.kv);
    await new Promise((r) => setImmediate(r));
    opened[0].onConnected();
    opened[0].onEvent({
      type: 'handoff.created',
      eventSeq: 12,
      payload: {
        id: 'ho-sse-ret',
        kind: 'return_result',
        roundtripId: 'rt-sse-1',
        sourceDeviceId: 'dev-xiaomi-1',
        sourceDeviceName: '小米 17 Ultra',
        sourcePlatform: 'android',
        targetDeviceId: CLOUD_CONN.deviceId,
        targetConversationId: 'conv-sse',
        summary: 'SSE 推送回来的结果',
        messages: [{ role: 'assistant', text: 'SSE 推送回来的结果' }],
        createdAtMs: Date.now(),
        expiresAtMs: Date.now() + 60_000,
      },
    });
    await new Promise((r) => setTimeout(r, 30));

    // SSE stream stayed connected (0 disconnects), item staged, 0 persist, 0 ACK
    assert.equal(closeCount, 0);
    assert.equal(sse.isConnected(), true);
    assert.equal(domain.getReturnResultTimingGate().pendingCount('conv-sse'), 1);
    assert.equal(domain.currentMessages(h.convStore.get('conv-sse')).some((m) => m.id === 'xdev-return-rt-sse-1'), false);
    assert.deepEqual(h.deletedHandoffIds, []);

    // Finish local turn -> staged SSE return_result flushes & ACKs
    releaseTurn();
    await handle.done;
    await domain.getReturnResultTimingGate().flushConversation('conv-sse');

    assert.deepEqual(
      domain.currentMessages(h.convStore.get('conv-sse')).map((m) => m.id),
      ['u-sse', 'asst-sse', 'xdev-return-rt-sse-1'],
    );
    assert.deepEqual(h.deletedHandoffIds, ['ho-sse-ret']);
  } finally {
    sse.onDestroy();
    domain.getReturnResultTimingGate().reset();
  }
});
