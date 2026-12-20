// Minimal reproduction & regression tests for VoiceCallController Codex Realtime v3
// transcript accumulation, call card persistence, delegation isolation, and reconnect continuity.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');

const VOICE_DIR = path.resolve(__dirname, '../../../entry/src/main/ets/platform_impl/voice');
const CHAT_DOMAIN_DIR = path.resolve(__dirname, '../main/ets');

const transpile = (source, filename) => ts.transpileModule(source, {
  fileName: filename,
  compilerOptions: {
    module: ts.ModuleKind.CommonJS,
    target: ts.ScriptTarget.ES2022,
    experimentalDecorators: true,
  },
}).outputText;

const createVoiceControllerFixture = (opts = {}) => {
  const storage = new Map();
  const AppStorage = {
    get: (k) => storage.get(k),
    setOrCreate: (k, v) => storage.set(k, v),
  };

  let idSeq = 0;
  let clockMs = Date.parse('2026-12-01T12:00:00.000Z');
  const nextId = () => `id_${++idSeq}`;
  const nowIso = () => new Date(clockMs).toISOString();
  const advanceClockMs = (ms) => { clockMs += ms; };

  let currentConv = {
    id: 'conv_1',
    assistantId: 'asst_1',
    title: 'Test',
    messageNodes: [],
    chatSuggestions: [],
    isPinned: false,
    autoApproveToolCalls: false,
    createAt: nowIso(),
    updateAt: nowIso(),
  };

  let syncCount = 0;
  const delegationRuns = [];
  let asrCallbacks;
  let sidebandOnEvent = null;
  let sidebandOnClose = null;
  let createCallCount = 0;
  const createCallHistory = [];
  const offerMuted = [];
  let delegationContextAppends = [];
  let sessionContextAppends = [];
  let softTones = [];
  let liveSteers = [];
  let submittedVerdicts = [];

  const chatDomain = {
    ...require('../main/ets/voice/voice_reading.ts'),
    VoiceReceiptQueue: require("../main/ets/chat/cross_device_receipts.ts").VoiceReceiptQueue,
    VoiceBargeInPatience: require('../main/ets/voice/voice_call_state.ts').VoiceBargeInPatience,
    joinTranscriptSegments: require('../main/ets/voice/gemini_transcribe_protocol.ts').joinTranscriptSegments,
    isVoiceChatDelivery: require('../main/ets/voice/voice_chat_delivery.ts').isVoiceChatDelivery,
    inputStringValue: require('../main/ets/chat/tool_policy.ts').inputStringValue,
    newId: nextId,
    nowIso,
    currentMessages: (conv) => conv.messageNodes.map((n) => n.messages[n.selectIndex]),
    toText: (msg) => msg.parts.map((p) => (p.type === 'text' ? p.text : '')).join('\n'),
    makeUIMessage: (role, parts = [], opts = {}) => ({
      id: opts.id ?? nextId(),
      role,
      parts,
      annotations: opts.annotations ?? [],
      createdAt: opts.createdAt ?? nowIso(),
      finishedAt: opts.finishedAt ?? null,
      modelId: opts.modelId ?? null,
      usage: opts.usage ?? null,
      translation: opts.translation ?? null,
    }),
    cloneUIMessageWithParts: (source, parts) => ({ ...source, parts }),
    makeMessageNode: (messages, selectIndex = 0, id) => ({ id: id ?? nextId(), messages, selectIndex }),
    toMessageNode: (msg) => ({ id: nextId(), messages: [msg], selectIndex: 0 }),
    nodeCurrentMessage: (node) => node.messages[node.selectIndex],
    patchConversation: (base, patch) => ({ ...base, ...patch }),
    stripAssistantBubbleSplitMarkers: (s) => s,
    isToolPending: () => false,
    isLocalProactiveResult: () => false,
    toolActivityStatus: () => 'succeeded',
    toolOutputJson: () => null,
    VOICE_INTERRUPTED_BANNER_MS: 1400,
    VOICE_FALLBACK_NOTICE_AUTO_CLEAR_MS: 4500,
    isVoiceCallPhaseActive: (p) => ['connecting', 'listening', 'hearing', 'thinking', 'acting', 'speaking', 'interrupted'].includes(p),
    keepsVoiceCallSurfaceVisible: (p) => p !== 'idle' && p !== 'ended',
    recommendedEndpointSilenceMs: text => opts.endpointMs ??
      require('../main/ets/voice/voice_call_state.ts').recommendedEndpointSilenceMs(text),
    buildCustomVocabulary: () => [],
    shouldTriggerAutomaticBargeIn: require('../main/ets/voice/voice_call_state.ts').shouldTriggerAutomaticBargeIn,
    isHeadwornAudioRoute: require('../main/ets/voice/voice_call_state.ts').isHeadwornAudioRoute,
    classifySpokenDirective: require('../main/ets/voice/voice_call_state.ts').classifySpokenDirective,
    sharedVoiceCallPromptRegistry: { activate: () => {}, deactivate: () => {} },
    DEFAULT_PROMPT_RENDERER_VERSION: 'v1',
    resolveVoiceSoulMarkdownReadOnly: markdown => markdown,
    buildCodexRealtimeInstructions: () => 'sys',
    buildCodexRealtimeInitialItems: () => [],
    localizeCodexRealtimeServerError: (_c, m) => m || 'err',
    makeVoiceSettings: () => ({ callEngineMode: 'codex_realtime', showLiveTranscriptInCall: true, callInterruptMode: 'auto' }),
    formatCallTimelineSummary: (s) => `📞 语音通话 · ${s}`,
    VoiceCallHangup: class {
      request() {}
      playbackFinished() {}
      playbackResumed() {}
      isPending() { return false; }
      clear() {}
    },
    VoiceCallStateMachine: require('../main/ets/voice/voice_call_state.ts').VoiceCallStateMachine,
    CODEX_REALTIME_DEFAULT_MODEL: require('../main/ets/voice/codex_realtime_protocol.ts').CODEX_REALTIME_DEFAULT_MODEL,
    CODEX_REALTIME_MODEL_FALLBACK_CHAIN: require('../main/ets/voice/codex_realtime_protocol.ts').CODEX_REALTIME_MODEL_FALLBACK_CHAIN,
    CodexRealtimeSignalingClient: class {
      async createCall(offerSDP, instructions, initialItems, sessionId) {
        createCallCount++;
        createCallHistory.push({ offerSDP, instructions, initialItems, sessionId });
        return {
          model: opts.negotiatedModel,
          callId: `rtc_${createCallCount}`,
          answerSDP: 'v=0\r\n',
          sessionId: `sess_${createCallCount}`,
          credentials: { accessToken: 'tok', accountId: 'acct', providerId: 'p' },
        };
      }
      async attachSideband(_callId, _sid, _creds, onEvent, onClose) {
        sidebandOnEvent = onEvent;
        sidebandOnClose = onClose;
      }
      async sendDelegationContextAppend(itemId, payload) {
        delegationContextAppends.push({ itemId, payload });
      }
      async sendSessionContextAppend(payload, channel) {
        sessionContextAppends.push({ payload, channel });
      }
      async closeGracefully() {}
    },
    collectPendingVoiceInteractions: opts.collectPendingVoiceInteractions ?? (() => []),
    buildVoiceInteractionPrompt: (i) => `prompt:${i.toolName}`,
    buildVoiceInteractionSpokenLine: (i) => `spoken:${i.toolName}`,
    resolveSpokenInteractionDecision: opts.resolveSpokenInteractionDecision ?? (() => ({ kind: 'none', answerPayload: '', reason: '', spokenReply: '' })),
    VoiceInteractionTracker: class {
      constructor() { this.p = new Set(); this.r = new Set(); }
      markPromptedIfNew(k) { if (this.p.has(k) || this.r.has(k)) return false; this.p.add(k); return true; }
      tryClaimResolution(k) { if (this.r.has(k)) return false; this.r.add(k); return true; }
      releaseResolution(k) { this.r.delete(k); }
      pruneActiveKeys() {}
      reset() { this.p.clear(); this.r.clear(); }
    },
    formatDelegationOutcomeForRealtime: (raw, extra = []) => [raw, ...extra].filter(Boolean).join('\n'),
    buildVoiceDualTrackSummary: require('../main/ets/voice/voice_dual_track.ts').buildVoiceDualTrackSummary,
    classifyInFlightDelegationIntent: opts.classifyInFlightDelegationIntent ?? (() => ({ intent: 'chitchat', steerText: '', reason: '' })),
    classifyDelegationCreatedWhileBusy: opts.classifyDelegationCreatedWhileBusy ?? ((prompt) => ({ intent: 'steer', steerText: prompt, reason: 'steer' })),
    formatMilestoneContextHint: (h) => `milestone:${h}`,
    isVoiceHangupDelegation: (prompt) => prompt.includes('voice_call(action="end")'),
    isVoiceHangupUtterance: (prompt) => prompt === '挂了吧',
    VoiceMilestoneAnnouncer: class {
      consider(h) { return h && h !== '正在思考' ? h : null; }
      reset() {}
    },
    resolveVoiceHostRoute: opts.resolveVoiceHostRoute ?? ((prompt) => ({
      requestedTarget: null, effectiveTarget: 'local', promptForExecution: prompt, fallbackSpokenNotice: null, changedFromDefault: false,
    })),
    voiceHostDisplayName: (t) => t,
    resolveVoiceHostGatewayMeta: () => ({ gatewayName: 'Mac', gatewayId: 'gateway' }),
    VOICE_RECONNECT_BACKOFF_DELAYS_MS: opts.reconnectDelaysMs ?? [],
    VoiceReconnectPolicy: class {
      constructor(delays = []) { this.delays = delays; this.attempt = 0; this.cancelled = false; }
      maxAttempts() { return this.delays.length; }
      currentAttempt() { return this.attempt; }
      markUserCancelled() { this.cancelled = true; }
      isUserCancelled() { return this.cancelled; }
      reset() { this.attempt = 0; this.cancelled = false; }
      resetBackoffOnly() { this.attempt = 0; }
      nextRetry() {
        if (this.cancelled || this.attempt >= this.delays.length) {
          return { shouldRetry: false, attempt: this.attempt, maxAttempts: this.delays.length, delayMs: 0 };
        }
        const delayMs = this.delays[this.attempt++];
        return { shouldRetry: true, attempt: this.attempt, maxAttempts: this.delays.length, delayMs };
      }
    },
    buildRecentConversationDigestForVoice: () => '',
    buildReconnectTranscriptDigest: (entries) => entries.map((e) => `${e.role}:${e.text}`).join('\n'),
    isRealtimeVoiceEngineMode: (mode) => mode === 'codex_realtime' || mode === 'gemini_live',
    GeminiLiveVoiceTransport: require('../main/ets/voice/gemini_live_protocol.ts').GeminiLiveVoiceTransport,
    extractVoiceCallRecap: require('../main/ets/voice/voice_call_recap.ts').extractVoiceCallRecap,
    generateVoiceCallRecap: opts.extractVoiceCallRecap ?? require('../main/ets/voice/voice_call_recap.ts').generateVoiceCallRecap,
  };

  // Load real voice_call_record.ts if present so we test exact metadata helpers
  const voiceRecordPath = path.join(CHAT_DOMAIN_DIR, 'voice/voice_call_record.ts');
  if (fs.existsSync(voiceRecordPath)) {
    const recMod = { exports: {} };
    vm.runInNewContext(
      transpile(fs.readFileSync(voiceRecordPath, 'utf8'), voiceRecordPath),
      {
        exports: recMod.exports,
        module: recMod,
        require: (spec) => {
          if (spec.endsWith('voice_call_state.ts')) {
            return { formatCallTimelineSummary: chatDomain.formatCallTimelineSummary };
          }
          if (spec.endsWith('message.ts')) {
            return { toText: chatDomain.toText };
          }
          throw new Error(`Unexpected voice_call_record require: ${spec}`);
        },
      },
      { filename: voiceRecordPath },
    );
    Object.assign(chatDomain, recMod.exports);
  }

  let owner = null;
  const imports = {
    '@kit.AudioKit': { audio: {
      getAudioManager: () => ({ getRoutingManager: () => opts.routing }),
      StreamUsage: { STREAM_USAGE_VOICE_ASSISTANT: 1 },
      DeviceType: { WIRED_HEADSET: 1, WIRED_HEADPHONES: 2, USB_HEADSET: 3, BLUETOOTH_SCO: 4 },
    } },
    '@kit.PerformanceAnalysisKit': { hilog: { info: () => {}, warn: () => {}, error: () => {} } },
    '@amber/chat-domain': chatDomain,
    './VoiceSettingsStore.ets': {
      readVoiceSettings: async () => ({
        callEngineMode: 'codex_realtime',
        showLiveTranscriptInCall: true,
        callInterruptMode: opts.interruptMode ?? 'auto',
        asrMode: opts.asrMode ?? 'system',
      }),
    },
    './UnifiedStreamingTtsEngine.ets': {
      sharedUnifiedTtsEngine: { isSpeaking: () => false, isPlayingSpeech: () => false, subscribe: () => () => {}, stop: () => {}, speakMessage: async () => {},
        beginStream: async () => {}, pushStreamDelta: () => {}, finishStream: () => {} },
      UnifiedStreamingTtsEngine: class {},
    },
    './HarmonyGeminiTranscribeRecognizer.ets': {
      HarmonyGeminiTranscribeRecognizer: class {
        async start(_, callbacks) { asrCallbacks = callbacks; this.running = !opts.geminiFails; return this.running; }
        isRunning() { return this.running === true; }
        pauseListening() {}
        resumeListening() { return true; }
        setAgentSpeaking() {}
        setEndpointSilenceFloor(ms) { this.floor = ms; }
        commitNow() {}
        async teardown() { this.running = false; }
        dispose() {}
      },
    },
    './HarmonySpeechRecognizer.ets': {
      HarmonySpeechRecognizer: opts.systemRecognizer ?? class {
        async start(callbacks) { asrCallbacks = callbacks; }
        setEndpointSilenceFloor(ms) { this.floor = ms; }
        endpointDelayMs(ms) { return Math.max(ms, this.floor || 0); }
        stop() {}
        dispose() {}
      },
    },
    './HarmonyCodexRealtimeAdapters.ets': {
      HarmonyCodexRealtimeCredentialProvider: class {},
      HarmonyCodexRealtimeHttpTransport: class {},
      HarmonyCodexRealtimeWebSocketConnector: class {},
    },
    './HarmonyGeminiLiveAdapters.ets': { HarmonyGeminiLiveCredentialProvider: class {} },
    './HarmonyPcmAudioEngine.ets': { HarmonyPcmAudioEngine: class { async stop() {} } },
    '../CrossDeviceContinuityRuntime.ets': {
      getCrossDeviceContinuityRuntime: () => ({ recordVoiceCallRecapWhisper() {} }),
    },
    './WebRtcAudioBridge.ets': {
      WebRtcAudioBridgeController: class {
        setOnConnectionLost(cb) { this.onLost = cb; }
        async createOffer(muted) { offerMuted.push(muted); return 'v=0\r\n'; }
        async setRemoteAnswerAndWaitConnected() {}
        setMuted() {}
        playSoftTone(kind) { softTones.push(kind); }
        close() {}
      },
    },
    './VoiceCallKeepAlive.ets': {
      acquireVoiceCallKeepAlive: async () => {},
      voiceCallKeepAliveActive: () => true,
      releaseVoiceCallKeepAlive: async () => {},
      updateVoiceCallKeepAliveMuted: async () => {},
    },
    './VoiceCallTools.ets': {
      claimVoiceCall: (c) => { owner = c; return true; },
      releaseVoiceCall: (c) => { if (owner === c) owner = null; },
      voiceCallOwnedByAnotherPage: (c) => owner !== null && owner !== c,
    },
  };

  const controllerPath = path.join(VOICE_DIR, 'VoiceCallController.ets');
  const mod = { exports: {} };
  vm.runInNewContext(
    transpile(fs.readFileSync(controllerPath, 'utf8'), controllerPath),
    {
      exports: mod.exports,
      module: mod,
      require: (spec) => {
        if (spec in imports) return imports[spec];
        throw new Error(`Unexpected VoiceCallController import: ${spec}`);
      },
      Observed: (v) => v,
      canIUse: () => Boolean(opts.routing),
      AppStorage,
      setTimeout,
      clearTimeout,
      setInterval,
      clearInterval,
      Date,
      Promise,
      Set,
      Map,
      Error,
      Math,
    },
    { filename: controllerPath },
  );

  let mutateQueue = Promise.resolve();
  const subscribers = new Set();

  const runService = {
    snapshot: () => ({ conversation: currentConv }),
    mutateVoiceTranscript: (_convId, update) => {
      const p = mutateQueue.then(() => {
        const next = update(currentConv);
        opts.beforeWrite?.(next);
        currentConv = next;
        return currentConv;
      });
      mutateQueue = p.catch(() => {});
      return p;
    },
    start: (_convId, cmd) => {
      if (cmd.kind === 'verdict') submittedVerdicts.push(cmd);
      const runId = nextId();
      const historyNodeCount = currentConv.messageNodes.length;
      let resolveDone;
      const done = new Promise((r) => { resolveDone = r; });
      const runRec = {
        runId,
        cmd,
        historyNodeCount,
        completeWithAssistantText: (text) => {
          const msg = chatDomain.makeUIMessage('assistant', [{ type: 'text', text, metadata: null }], { modelId: 'claude-main' });
          currentConv = {
            ...currentConv,
            messageNodes: [...currentConv.messageNodes, chatDomain.toMessageNode(msg)],
          };
          const snap = {
            runId,
            sending: false,
            phase: 'completed',
            conversation: currentConv,
            historyNodeCount,
            streamingTail: [],
            liveActivity: null,
            awaitingTools: false,
            errorMsg: '',
          };
          for (const sub of subscribers) sub(snap);
          resolveDone();
        },
      };
      delegationRuns.push(runRec);
      return { runId, done };
    },
    subscribe: (_convId, cb) => {
      subscribers.add(cb);
      return () => { subscribers.delete(cb); };
    },
    cancel: () => {},
    submitLiveSteer: async (_convId, parts) => {
      liveSteers.push(parts);
    },
  };

  const controller = new mod.exports.VoiceCallController(opts.reconnectDelaysMs ?? []);
  controller.bind({
    runService,
    currentConversation: () => currentConv,
    agentDisplayName: () => 'Amber',
    agentSoulMarkdown: () => '',
    onSyncTimeline: () => { syncCount++; },
    ...(opts.extraPorts ?? {}),
  });

  return {
    controller,
    detectSpeech: () => asrCallbacks.onAutoBargeIn(),
    partialAsr: text => asrCallbacks.onPartialResult(text),
    finalAsr: text => asrCallbacks.onFinalResult(text),
    publishPending: () => {
      for (const sub of subscribers) sub({ conversation: currentConv, sending: false });
    },
    projectVoiceCallTimeline: chatDomain.projectVoiceCallTimeline,
    getConversation: () => currentConv,
    flushWrites: async () => { await mutateQueue; },
    emitServerEvent: (ev) => {
      assert.ok(sidebandOnEvent, 'sideband must be attached');
      sidebandOnEvent(ev);
    },
    triggerSidebandClose: (reason) => {
      assert.ok(sidebandOnClose, 'sideband must be attached');
      sidebandOnClose(reason);
    },
    delegationRuns,
    delegationContextAppends,
    sessionContextAppends,
    createCallHistory,
    offerMuted,
    softTones,
    liveSteers,
    submittedVerdicts,
    advanceClockMs,
    getSyncCount: () => syncCount,
  };
};

test('Task 1 repro: stream of input_transcript.added deltas with varying/null itemIds + turn.done persists strictly 1 user message', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');

    const deltas = [
      { itemId: 'u_1', text: '我' },
      { itemId: 'u_2', text: '到' },
      { itemId: null, text: '家' },
      { itemId: 'u_4', text: '了' },
      { itemId: '', text: '进' },
      { itemId: 'u_6', text: '屋了' },
    ];
    for (const d of deltas) {
      fx.emitServerEvent({ type: 'input_transcript.added', itemId: d.itemId, text: d.text });
    }
    fx.emitServerEvent({ type: 'turn.done', role: 'user', transcript: '', itemId: 'turn_mismatch_99' });
    await fx.flushWrites();

    const userMsgs = fx.getConversation().messageNodes
      .map((n) => n.messages[n.selectIndex])
      .filter((m) => m.role === 'user');
    assert.equal(userMsgs.length, 1);
    assert.equal(userMsgs[0].parts[0].text, '我到家了进屋了');
  } finally {
    fx.controller.dispose();
  }
});

test('Task 1 repro: output_transcript.added deltas with per-delta varying itemIds + turn.done(empty transcript) keep full assistant sentence', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');

    fx.emitServerEvent({ type: 'output_transcript.added', itemId: 'o_1', text: '欢' });
    fx.emitServerEvent({ type: 'output_transcript.added', itemId: 'o_2', text: '迎' });
    fx.emitServerEvent({ type: 'output_transcript.added', itemId: 'o_3', text: '回家' });
    fx.emitServerEvent({ type: 'turn.done', role: 'assistant', transcript: '', itemId: 'turn_a_99' });
    await fx.flushWrites();

    const assistantMsgs = fx.getConversation().messageNodes
      .map((n) => n.messages[n.selectIndex])
      .filter((m) => m.role === 'assistant');
    assert.equal(assistantMsgs.length, 1);
    assert.equal(assistantMsgs[0].parts[0].text, '欢迎回家');
    assert.equal(assistantMsgs[0].modelId, 'gpt-live-1.2-codex');
  } finally {
    fx.controller.dispose();
  }
});

test('Task 1 repro: unfinalized input_transcript.added deltas before assistant turn.done do not get dropped or glued to next turn', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');

    // Turn 1: server sends input deltas but skips user turn.done and goes straight to assistant reply
    fx.emitServerEvent({ type: 'input_transcript.added', itemId: 'u_1', text: '我到' });
    fx.emitServerEvent({ type: 'input_transcript.added', itemId: 'u_2', text: '家了' });
    fx.emitServerEvent({ type: 'output_transcript.added', itemId: 'a_1', text: '欢迎回家' });
    fx.emitServerEvent({ type: 'turn.done', role: 'assistant', transcript: '欢迎回家', itemId: 'a_1' });

    // Turn 2: next user utterance must not inherit Turn 1 buffer
    fx.emitServerEvent({ type: 'input_transcript.added', itemId: 'u_3', text: '晚安' });
    fx.emitServerEvent({ type: 'turn.done', role: 'user', transcript: '', itemId: 'u_3' });
    await fx.flushWrites();

    const userMsgs = fx.getConversation().messageNodes
      .map((n) => n.messages[n.selectIndex])
      .filter((m) => m.role === 'user');
    assert.deepEqual(userMsgs.map((m) => m.parts[0].text), ['我到家了', '晚安']);
  } finally {
    fx.controller.dispose();
  }
});

test('Task 2 controller: reconnect keeps same callId, accumulates turns, and hangUp emits 1 call summary while leaving delegation reply as normal bubble', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');
    const firstCallId = fx.controller.activeCallId();
    assert.ok(firstCallId.length > 0);

    // Round 1: user asks -> triggers main-brain delegation
    fx.emitServerEvent({ type: 'input_transcript.added', itemId: 'u1', text: '帮我查上海天气' });
    fx.emitServerEvent({ type: 'delegation.created', itemId: 'del_1', target: 'client', prompt: '查上海天气' });
    await fx.flushWrites();
    assert.equal(fx.delegationRuns.length, 1);
    fx.delegationRuns[0].completeWithAssistantText('明天上海多云转晴，最高 22 度。');
    fx.emitServerEvent({ type: 'turn.done', role: 'user', transcript: '帮我查上海天气', itemId: 'u1' });
    await fx.flushWrites();

    // Simulate network drop and user tapping Retry (reconnect)
    fx.triggerSidebandClose('network dropped');
    assert.equal(fx.controller.phase, 'failed');
    await fx.controller.retryCall();
    assert.equal(fx.controller.activeCallId(), firstCallId, 'reconnect must reuse same callId');

    // Round 2 after reconnect: casual spoken exchange
    fx.emitServerEvent({ type: 'input_transcript.added', itemId: 'u2', text: '需要带伞吗' });
    fx.emitServerEvent({ type: 'turn.done', role: 'user', transcript: '需要带伞吗', itemId: 'u2' });
    fx.emitServerEvent({ type: 'output_transcript.added', itemId: 'a2', text: '不用带伞，降水概率很低。' });
    fx.emitServerEvent({ type: 'turn.done', role: 'assistant', transcript: '不用带伞，降水概率很低。', itemId: 'a2' });
    await fx.flushWrites();

    // Hang up -> writes 1 summary card
    fx.controller.hangUp();
    await fx.flushWrites();
    assert.equal(fx.controller.activeCallId(), '');

    const msgs = fx.getConversation().messageNodes.map((n) => n.messages[n.selectIndex]);
    const summaries = msgs.filter((m) => m.parts[0]?.metadata?.voice_call_kind === 'summary');
    const transcripts = msgs.filter((m) => m.parts[0]?.metadata?.voice_call_kind === 'transcript');
    const delegationReplies = msgs.filter((m) => m.role === 'assistant' && !m.parts[0]?.metadata?.voice_call_id);

    assert.equal(summaries.length, 1);
    assert.equal(summaries[0].parts[0].metadata.voice_call_id, firstCallId);
    assert.equal(transcripts.length, 3);
    assert.ok(transcripts.every((m) => m.parts[0].metadata.voice_call_id === firstCallId));
    assert.equal(delegationReplies.length, 1);
    assert.equal(delegationReplies[0].parts[0].text, '明天上海多云转晴，最高 22 度。');
  } finally {
    fx.controller.dispose();
  }
});

const recorded = fx => fx.getConversation().messageNodes.map(n => n.messages[n.selectIndex]);
const spoken = fx => recorded(fx).filter(m => m.parts[0].metadata?.voice_call_kind === 'transcript')
  .map(m => [m.role, m.parts[0].text]);
const delta = (fx, role, text, itemId = null) => fx.emitServerEvent({
  type: role === 'user' ? 'input_transcript.added' : 'output_transcript.added', text, itemId,
});
const done = (fx, role, transcript = '', itemId = null) => fx.emitServerEvent({
  type: 'turn.done', role, transcript, itemId,
});

for (const boundary of ['hangUp', 'disconnect', 'dispose', 'roleless done']) {
  test('partial speech survives ' + boundary + ' once, in speaking order', async () => {
    const fx = createVoiceControllerFixture();
    try {
      await fx.controller.startCall('codex_realtime');
      delta(fx, 'user', '到了');
      delta(fx, 'assistant', '欢迎');
      if (boundary === 'disconnect') fx.triggerSidebandClose('offline');
      else if (boundary === 'roleless done') done(fx, 'unknown');
      else fx.controller[boundary]();
      await fx.flushWrites();
      assert.deepEqual(spoken(fx), [['user', '到了'], ['assistant', '欢迎']]);
      fx.controller.hangUp();
      await fx.flushWrites();
      assert.equal(recorded(fx).filter(m => m.parts[0].metadata?.voice_call_kind === 'summary').length, 1);
      assert.equal(spoken(fx).length, 2);
    } finally { fx.controller.dispose(); }
  });
}

test('late user final corrects the implicitly closed turn in place; equal text in a new turn remains separate', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');
    delta(fx, 'user', '到家');
    delta(fx, 'assistant', '欢迎');
    done(fx, 'assistant');
    done(fx, 'user', '到家了', 'late');
    delta(fx, 'user', '到家了');
    done(fx, 'user', '到家了', 'new');
    await fx.flushWrites();
    assert.deepEqual(spoken(fx), [['user', '到家了'], ['assistant', '欢迎'], ['user', '到家了']]);
  } finally { fx.controller.dispose(); }
});

test('delegation keeps spoken acknowledgement and spoken result separate from its formal reply and the next user turn', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');
    delta(fx, 'user', '查天气');
    fx.emitServerEvent({ type: 'delegation.created', itemId: 'd1', target: 'client', prompt: '查天气' });
    delta(fx, 'assistant', '我去', 'a');
    delta(fx, 'assistant', '看看', 'b');
    done(fx, 'assistant');
    await fx.flushWrites();
    fx.delegationRuns[0].completeWithAssistantText('正式天气预报');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(fx.delegationContextAppends.length, 1);
    delta(fx, 'assistant', '明天晴');
    done(fx, 'assistant');
    delta(fx, 'user', '谢谢');
    done(fx, 'user');
    await fx.flushWrites();
    assert.deepEqual(spoken(fx), [['user', '查天气'], ['assistant', '我去看看'], ['assistant', '明天晴'], ['user', '谢谢']]);
    assert.deepEqual(recorded(fx).filter(m => !m.parts[0].metadata).map(m => m.parts[0].text), ['正式天气预报']);
  } finally { fx.controller.dispose(); }
});

test('late acknowledgement final cannot clear the spoken delegation result already in progress', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');
    fx.emitServerEvent({ type: 'delegation.created', itemId: 'del', target: 'client', prompt: '查' });
    delta(fx, 'assistant', '我查查', 'ack');
    fx.delegationRuns[0].completeWithAssistantText('正式结果');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(fx.delegationContextAppends.length, 1);
    delta(fx, 'assistant', '查到了', 'result');
    done(fx, 'assistant', '我查一下', 'ack');
    done(fx, 'assistant', '', 'result');
    await fx.flushWrites();
    assert.deepEqual(spoken(fx), [['assistant', '我查一下'], ['assistant', '查到了']]);
  } finally { fx.controller.dispose(); }
});

test('user interruption during an assistant sentence stays after the assistant and accepts a late corrected final', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');
    delta(fx, 'user', '第一个问', 'first');
    delta(fx, 'assistant', '第一个回答', 'answer');
    delta(fx, 'user', '第二个问题', 'second');
    done(fx, 'assistant', '', 'answer');
    done(fx, 'user', '第一个问题', 'first');
    done(fx, 'user', '', 'second');
    await fx.flushWrites();
    assert.deepEqual(spoken(fx), [['user', '第一个问题'], ['assistant', '第一个回答'], ['user', '第二个问题']]);
  } finally { fx.controller.dispose(); }
});

test('hanging up during cascaded ASR endpointing records the last utterance without starting a model run', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('cascaded');
    fx.finalAsr('就说到这里');
    fx.controller.hangUp();
    await fx.flushWrites();
    assert.deepEqual(spoken(fx), [['user', '就说到这里']]);
    assert.equal(recorded(fx)[0].parts[0].metadata.voice_call_engine_mode, 'cascaded');
    assert.equal(fx.delegationRuns.length, 0);
  } finally { fx.controller.dispose(); }
});

test('Cap 5 controller: silent auto-reconnect plays soft tones, keeps callId, and stops cleanly on hangUp', async () => {
  const fx = createVoiceControllerFixture({ reconnectDelaysMs: [25, 50] });
  try {
    await fx.controller.startCall('codex_realtime');
    const firstCallId = fx.controller.activeCallId();
    fx.controller.toggleMute();
    delta(fx, 'user', '测试弱网断连', 'u_rc_1');
    done(fx, 'user', '测试弱网断连', 'u_rc_1');
    await fx.flushWrites();

    fx.triggerSidebandClose('network blip');
    assert.equal(fx.controller.reconnecting, true);
    assert.equal(fx.controller.phase, 'connecting');
    assert.deepEqual(fx.softTones, ['reconnecting']);

    await new Promise((r) => setTimeout(r, 70));
    assert.equal(fx.controller.reconnecting, false);
    assert.equal(fx.controller.phase, 'listening');
    assert.equal(fx.controller.activeCallId(), firstCallId);
    assert.equal(fx.controller.muted, true);
    assert.deepEqual(fx.offerMuted, [false, true]);
    assert.deepEqual(fx.softTones, ['reconnecting', 'reconnected']);
    assert.equal(fx.createCallHistory.length, 2);

    // Trigger drop again and hang up during backoff -> must cancel retry
    fx.triggerSidebandClose('second drop');
    assert.equal(fx.controller.reconnecting, true);
    fx.controller.hangUp();
    await new Promise((r) => setTimeout(r, 70));
    assert.equal(fx.controller.phase, 'idle');
    assert.equal(fx.createCallHistory.length, 2);
  } finally { fx.controller.dispose(); }
});

test('Cap 3 & 4 controller: busy delegation converts to live steer and in-call image keeps call active', async () => {
  const fx = createVoiceControllerFixture();
  try {
    await fx.controller.startCall('codex_realtime');
    fx.emitServerEvent({ type: 'delegation.created', itemId: 'del_long', target: 'client', prompt: '调研三款耳机' });
    assert.equal(fx.delegationRuns.length, 1);

    // Second delegation while first is still running -> live steer instead of cancelling
    fx.emitServerEvent({ type: 'delegation.created', itemId: 'del_steer', target: 'client', prompt: '顺便只看降噪款' });
    await new Promise((r) => setTimeout(r, 15));
    assert.equal(fx.delegationRuns.length, 1);
    assert.equal(fx.liveSteers.length, 1);
    assert.equal(fx.liveSteers[0][0].text, '顺便只看降噪款');

    fx.delegationRuns[0].completeWithAssistantText('已整理三款降噪耳机对比。');
    await new Promise((r) => setTimeout(r, 15));
    assert.equal(fx.controller.phase, 'listening');

    // In-call image delivery does not hang up call and injects visual summary to voice
    const sendPromise = fx.controller.sendImagesDuringCall(['data:image/jpeg;base64,AAA='], '帮我看这张图');
    assert.equal(fx.delegationRuns.length, 2);
    fx.delegationRuns[1].completeWithAssistantText('图片里是一张咖啡菜单。');
    await sendPromise;
    assert.equal(fx.controller.isCallActive(), true);
    assert.ok(fx.sessionContextAppends.some((e) => e.payload.includes('咖啡菜单')));
  } finally { fx.controller.dispose(); }
});

test('Cap 1 & 7 controller: spoken approval submits verdict and hangUp asynchronously writes recap metadata', async () => {
  const pendingItem = {
    kind: 'approval',
    key: 'msg_p:0:tc_1',
    toolCallId: 'tc_1',
    toolName: 'weather_read',
    locator: { messageId: 'msg_p', partIndex: 0 },
    risk: 'normal',
    highRiskBlocked: false,
    summary: 'weather_read',
    questions: [],
  };
  let pending = pendingItem;
  let persistCalls = 0;
  const fx = createVoiceControllerFixture({
    collectPendingVoiceInteractions: () => (fx.submittedVerdicts.length === 0 ? [pending] : []),
    resolveSpokenInteractionDecision: (text) => text === '同意执行'
      ? { kind: 'approve', answerPayload: '', reason: '用户口头同意', spokenReply: '好的，已同意' }
      : { kind: 'none', answerPayload: '', reason: '', spokenReply: '' },
    extractVoiceCallRecap: () => ({
      digestStatus: 'ready',
      hasMeaningfulContent: true,
      bullets: ['讨论主题：确认天气查询', '顺口待办：明天发方案'],
      extractedTodos: [{ title: '明天发方案', note: '语音通话' }],
      extractedFacts: [],
    }),
    extraPorts: {
      persistRecapTodosAndMemories: async () => {
        persistCalls++;
        return { todosSaved: 1, memoriesSaved: 0 };
      },
    },
  });
  try {
    await fx.controller.startCall('codex_realtime');
    delta(fx, 'user', '同意执行', 'u_approve');
    // The screen resolves this card and exposes the next one before the voice final arrives.
    pending = { ...pendingItem, key: 'next', toolCallId: 'tc_2' };
    fx.publishPending();
    done(fx, 'user', '同意执行', 'u_approve');
    assert.equal(fx.submittedVerdicts.length, 0);
    delta(fx, 'user', '同意执行', 'u_approve_next');
    done(fx, 'user', '同意执行', 'u_approve_next');
    await fx.flushWrites();
    assert.equal(fx.submittedVerdicts.length, 1);
    assert.equal(fx.submittedVerdicts[0].toolCallId, 'tc_2');
    assert.equal(fx.submittedVerdicts[0].verdict.kind, 'approved');
    fx.delegationRuns[0].completeWithAssistantText('天气已确认。');

    fx.controller.hangUp();
    await new Promise((r) => setTimeout(r, 140));
    await fx.flushWrites();

    assert.equal(persistCalls, 1);
    const summaries = recorded(fx).filter((m) => m.parts[0]?.metadata?.voice_call_kind === 'summary');
    assert.equal(summaries.length, 1);
    assert.deepEqual(
      Array.from(summaries[0].parts[0].metadata.voice_call_recap_bullets),
      ['讨论主题：确认天气查询', '顺口待办：明天发方案'],
    );
    assert.equal(summaries[0].parts[0].metadata.voice_call_saved_todos_count, 1);
  } finally { fx.controller.dispose(); }
});

test('cascaded voice resolves a spoken answer while the bar is still acting', async () => {
  const fx = createVoiceControllerFixture({
    collectPendingVoiceInteractions: () => [{
      kind: 'ask_user', key: 'question', toolCallId: 'ask_1', toolName: 'ask_user',
      locator: { messageId: 'question', partIndex: 0 }, questions: [],
    }],
    resolveSpokenInteractionDecision: () => ({ kind: 'answer', answerPayload: '上海' }),
  });
  try {
    await fx.controller.startCall('cascaded');
    fx.controller.stateMachine.onAssistantActing('等待选择');
    fx.controller.syncFromStateMachine();
    fx.finalAsr('上海');
    assert.equal(fx.submittedVerdicts[0]?.verdict.answer, '上海');
  } finally { fx.controller.dispose(); }
});

test('system recognition invalidates pending permissions and releases late engines after redial', async () => {
  const grants = [];
  const creations = [];
  const imports = {
    '@kit.AbilityKit': { abilityAccessCtrl: { createAtManager: () => ({
      requestPermissionsFromUser: () => new Promise(resolve => grants.push(() => resolve({ authResults: [0] }))),
    }) } },
    '@kit.CoreSpeechKit': { speechRecognizer: { createEngine: () => new Promise(resolve => creations.push(resolve)) } },
    '@kit.PerformanceAnalysisKit': { hilog: { warn() {} } },
  };
  const file = path.join(VOICE_DIR, 'HarmonySpeechRecognizer.ets');
  const exports = {};
  vm.runInNewContext(transpile(fs.readFileSync(file, 'utf8'), file), {
    exports, require: id => imports[id], canIUse: () => true, AppStorage: { get: () => ({}) },
  });
  const recognizer = new exports.HarmonySpeechRecognizer();
  const pending = recognizer.start({});
  recognizer.stop();
  grants.shift()();
  await pending;
  assert.equal(creations.length, 0);
  const old = recognizer.start({});
  grants.shift()();
  await new Promise(setImmediate);
  recognizer.dispose();
  const current = recognizer.start({});
  grants.shift()();
  await new Promise(setImmediate);
  const calls = [];
  const engine = name => ({
    setListener() {}, startListening() { calls.push(name); }, shutdown() { calls.push('shutdown ' + name); },
  });
  creations[1](engine('new'));
  await current;
  creations[0](engine('old'));
  await old;
  assert.deepEqual(calls, ['new', 'shutdown old']);
  recognizer.dispose();
  assert.equal(calls.at(-1), 'shutdown new');
});

test('standard system PTT accepts a tap for each turn and mute discards an unfinished sentence', async () => {
  const fx = createVoiceControllerFixture({ interruptMode: 'push_to_talk', endpointMs: 5 });
  try {
    assert.equal(await fx.controller.startCall('cascaded'), true);
    assert.equal(fx.controller.usesCascadedHoldToTalk(), true);
    assert.equal(fx.controller.canHoldToTalk(), false);
    fx.controller.beginPushToTalk();
    fx.partialAsr('撤销这句');
    fx.controller.toggleMute();
    assert.equal(fx.controller.pushToTalkArmed, false);
    assert.equal(fx.controller.pendingPartialText, '');
    assert.equal(fx.controller.endpointTimer, -1);
    fx.controller.toggleMute();
    fx.partialAsr('尚未点击');
    await new Promise(resolve => setTimeout(resolve, 15));
    assert.equal(fx.delegationRuns.length, 0);
    for (const text of ['第一句', '第二句']) {
      fx.controller.beginPushToTalk();
      fx.partialAsr(text);
      await new Promise(resolve => setTimeout(resolve, 20));
      assert.equal(fx.controller.pushToTalkArmed, false);
      const run = fx.delegationRuns.at(-1);
      assert.equal(run.cmd.parts[0].text, text);
      run.completeWithAssistantText('好的');
    }
    fx.controller.hangUp();
    await fx.flushWrites();
    assert.equal(fx.delegationRuns.length, 2);
    assert.equal(spoken(fx).some(([, text]) => text === '撤销这句'), false);
  } finally { fx.controller.dispose(); }
});

test('Gemini PTT uses hold only while Gemini is actually running', async () => {
  for (const geminiFails of [false, true]) {
    const fx = createVoiceControllerFixture({
      interruptMode: 'push_to_talk', asrMode: 'gemini_transcribe_live', geminiFails,
    });
    try {
      assert.equal(await fx.controller.startCall('cascaded'), true);
      assert.equal(fx.controller.usesCascadedHoldToTalk(), true);
      assert.equal(fx.controller.canHoldToTalk(), !geminiFails);
      fx.controller.beginPushToTalk();
      assert.equal(fx.controller.pushToTalkArmed, true);
      fx.controller.toggleMute();
      assert.equal(fx.controller.pushToTalkArmed, false);
    } finally { fx.controller.dispose(); }
  }
});

function loadTtsEngine(system, credentials) {
  const file = path.join(VOICE_DIR, 'UnifiedStreamingTtsEngine.ets');
  const domain = require('../main/ets/index.ts');
  const modules = {
    '@amber/chat-domain': domain,
    '@kit.CoreSpeechKit': { textToSpeech: { createEngine: async () => system } },
    '@kit.PerformanceAnalysisKit': { hilog: { warn() {} } },
    './VoiceSettingsStore.ets': credentials,
    '@kit.NetworkKit': {}, '@kit.MediaKit': {}, '@kit.AudioKit': {}, '@kit.CoreFileKit': {}, '@kit.ArkTS': {},
  };
  const exports = {};
  vm.runInNewContext(transpile(fs.readFileSync(file, 'utf8'), file), {
    exports, require: id => modules[id], canIUse: () => true,
  });
  return new exports.UnifiedStreamingTtsEngine();
}

test('multi-sentence system TTS ends once after first/last synthesis failure or success, never after stop', async () => {
  const play = async (failAt, stop) => {
    const events = [];
    let listener;
    let count = 0;
    const system = {
      setListener(value) { listener = value; },
      speak(text, { requestId }) {
        count++;
        if (count === failAt) throw new Error('synthesis failed');
        listener.onComplete(requestId, {});
      },
    };
    const engine = loadTtsEngine(system, {
      resolveActiveVoiceTtsCredentials: async () => ({ profile: { provider: 'system', speed: 1 } }),
    });
    await engine.beginStream({ onError: () => events.push('error'), onComplete: () => events.push('done') });
    engine.pushStreamDelta('这一段包含足够多的字来测试系统分句播放。'.repeat(20));
    engine.finishStream();
    if (stop) engine.stop();
    await new Promise(setImmediate);
    engine.finishStream();
    assert.equal(engine.isSpeaking(), false);
    assert.deepEqual(events, stop ? [] : failAt ? ['error', 'done'] : ['done']);
    return count;
  };
  const total = await play(0, false);
  assert.ok(total > 1);
  assert.equal(await play(1, false), 1);
  assert.equal(await play(total, false), total);
  await play(0, true);
});

test('short ASR completion and duration limit restart, permanent error reports once and cannot restart', async () => {
  let listener, sid, restart;
  const errors = [];
  const engine = {
    setListener(value) { listener = value; }, startListening(params) { sid = params.sessionId; }, cancel() {},
  };
  const ports = {
    '@kit.AbilityKit': { abilityAccessCtrl: { createAtManager: () => ({
      requestPermissionsFromUser: async () => ({ authResults: [0] }),
    }) } },
    '@kit.CoreSpeechKit': { speechRecognizer: { createEngine: async () => engine } },
    '@kit.PerformanceAnalysisKit': { hilog: { warn() {} } },
  };
  const file = path.join(VOICE_DIR, 'HarmonySpeechRecognizer.ets');
  const exports = {};
  vm.runInNewContext(transpile(fs.readFileSync(file, 'utf8'), file), {
    exports, require: id => ports[id], canIUse: () => true, AppStorage: { get: () => ({}) },
    setTimeout(fn) { restart = fn; return 1; }, clearTimeout() { restart = null; },
  });
  const recognizer = new exports.HarmonySpeechRecognizer();
  const start = () => recognizer.start({ onError: msg => errors.push(msg) });
  await start();
  for (const code of [0, 1002200003]) {
    const before = sid;
    if (code) listener.onError(sid, code, '');
    else listener.onComplete(sid, '');
    assert.equal(typeof restart, 'function');
    restart();
    restart = null;
    assert.notEqual(sid, before);
  }
  for (const code of [1002200004, 1002200006, 1002200012]) {
    const count = errors.length;
    listener.onError(sid, code, 'failed');
    listener.onError(sid, code, 'late');
    listener.onComplete(sid, '');
    assert.equal(errors.length, count + 1);
    assert.equal(restart, null);
    await start();
  }
  recognizer.stop();
  listener.onError(sid, 1002200003, 'late');
  assert.equal(restart, null);
  assert.equal(errors.length, 3);
});

test('standard ASR observes the initial and changing output route and unsubscribes at hangup', async () => {
  let update, removed;
  const routing = {
    on(_, info, cb) { update = cb; }, off(_, cb) { removed = cb; },
    getPreferredOutputDeviceForRendererInfoSync: () => [{ deviceType: 1 }],
  };
  const fx = createVoiceControllerFixture({ interruptMode: 'headphones_only', routing });
  try {
    const c = fx.controller;
    assert.equal(await c.startCall('cascaded'), true);
    assert.equal(c.stateMachine.snapshot().audioRoute, 'headphones');
    c.stateMachine.onAssistantSpeakingStarted();
    c.syncFromStateMachine();
    for (const output of [[{ deviceType: 9 }], []]) {
      update(output);
      fx.partialAsr('插话');
      assert.equal(c.phase, 'speaking');
    }
    update([{ deviceType: 4 }]);
    fx.partialAsr('插话');
    assert.equal(c.pendingPartialText, '插话');
    c.hangUp();
    assert.equal(removed, update);
    const last = c.stateMachine.snapshot().audioRoute;
    update([]);
    assert.equal(c.stateMachine.snapshot().audioRoute, last);
  } finally { fx.controller.dispose(); }
});

test('late playback credentials cannot override stop, a newer reading or a dismissed sample', async () => {
  const pending = [], played = [];
  const resolveLater = () => new Promise(resolve => pending.push(() => resolve({ profile: { provider: 'system' } })));
  const engine = loadTtsEngine({}, { resolveActiveVoiceTtsCredentials: resolveLater, resolveTtsCredentials: resolveLater });
  engine.speakWithSystemEngine = async text => { played.push(text); };
  const old = engine.speakMessage('old', '旧消息');
  engine.stop();
  pending.shift()(); await old;
  const sample = engine.speakSample({}, '试听');
  const newer = engine.speakMessage('new', '新消息');
  pending.pop()(); await newer;
  pending.pop()(); await sample;
  let visible = true;
  const closing = engine.speakSample({}, '退出后', '', {}, () => visible);
  visible = false;
  pending.pop()(); await closing;
  assert.deepEqual(played, ['新消息']);
});

test('send_to_chat waits for persistence, rejects wrong owners, remote mode, save failure and obsolete calls', async () => {
  let remote = false;
  const fx = createVoiceControllerFixture({ extraPorts: { remoteDialogueActive: () => remote } });
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    const epoch = c.callGeneration();
    const send = (input, id = 'conv_1') => c.sendToChat(id, epoch, input);
    let release;
    let node;
    c.ports.runService.appendVoiceDelivery = async (_, n, current) => {
      assert.ok(current());
      node = n;
      return new Promise(resolve => { release = resolve; });
    };
    assert.equal((await send({ content: '  ' })).visible, false);
    assert.equal((await send({ content: 'x' }, 'wrong')).visible, false);
    remote = true;
    assert.equal((await send({ content: 'x' })).visible, false);
    remote = false;
    const syncs = fx.getSyncCount();
    const pending = send({ title: ' 标题 ', content: ' 资料 ' });
    await new Promise(setImmediate);
    assert.equal(fx.getSyncCount(), syncs);
    assert.equal(node.messages[0].parts[0].text, '**标题**\n\n资料');
    release(fx.getConversation());
    const result = await pending;
    assert.equal(result.message_id, node.messages[0].id);
    assert.ok(result.visible && result.ok);
    assert.equal(fx.getSyncCount(), syncs + 1);
    c.ports.runService.appendVoiceDelivery = async () => { throw new Error('disk full'); };
    const failure = await send({ content: 'x' });
    assert.equal(failure.visible, false);
    assert.equal(failure.ok, false);
    c.hangUp();
    assert.equal((await send({ content: 'x' })).visible, false);
    await c.startCall('cascaded');
    assert.equal((await send({ content: 'x' })).status, 'not_in_call');
  } finally { c.dispose(); }
});

test('Gemini Live dispatches one direct send_to_chat per function call, with the real receipt', async () => {
  const fx = createVoiceControllerFixture();
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    const calls = [];
    c.ports.runService.appendVoiceDelivery = async (_, node) => {
      calls.push(node.messages[0].id);
      return fx.getConversation();
    };
    c.geminiLiveTransport.sendToolResponse = async (id, result, name) => {
      calls.push([id, JSON.parse(result).message_id, name]);
    };
    const event = { type: 'tool.call', callId: 'gemini', name: 'send_to_chat', rawArgsJson: '{"content":"资料"}' };
    const transport = c.geminiLiveTransport;
    transport.callbacks = { onEvent: e => c.handleGeminiLiveEvent(c.callGeneration(), e) };
    transport.dispatchSocketEvent(transport.transportEpoch, event);
    transport.dispatchSocketEvent(transport.transportEpoch, event);
    await new Promise(setImmediate);
    assert.equal(calls.length, 2);
    assert.deepEqual(calls[1], ['gemini', calls[0], 'send_to_chat']);
    assert.equal(fx.delegationRuns.length, 0);
  } finally { c.dispose(); }
});

test('remote voice leaves the projected result with the gateway and never announces an unverified link', async () => {
  const fx = createVoiceControllerFixture({
    resolveVoiceHostRoute: () => ({ effectiveTarget: 'mac', promptForExecution: '去查' }),
    extraPorts: { dispatchRemoteHostMessage: async () => '已受理。https://example.org' },
  });
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    let heard;
    c.tts.speakMessage = async (_, text) => { heard = text; };
    await c.submitCascadedUtterance(c.callGeneration(), '问题');
    await fx.flushWrites();
    assert.equal(heard, '已受理。');
    assert.deepEqual(spoken(fx), [['user', '问题']]);
    assert.equal(fx.getConversation().messageNodes.length, 1);
  } finally { c.dispose(); }
});

test('system early finals merge across segments, backchannels do not count and hangup clears the timer', async () => {
  const fx = createVoiceControllerFixture();
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    const speak = () => { c.stateMachine.onAssistantSpeakingStarted(); c.syncFromStateMachine(); };
    speak();
    fx.finalAsr('好的');
    assert.equal(c.phase, 'speaking');
    fx.finalAsr('第一个');
    assert.equal(c.asr.floor, 2400);
    assert.equal(c.geminiTranscribeAsr.floor, 2400);
    fx.partialAsr('补充');
    fx.finalAsr('补充句');
    assert.equal(c.pendingPartialText, '第一个补充句');
    assert.equal(c.endpointTimer._idleTimeout, 2400);
    speak();
    fx.finalAsr('又打断');
    assert.equal(c.asr.floor, 3200);
    assert.equal(c.endpointTimer._idleTimeout, 3200);
    c.hangUp();
    assert.equal(c.endpointTimer, -1);
    assert.equal(c.asr.floor, 0);
  } finally { c.dispose(); }
});

test('Gemini speech detection raises both floors immediately, but noise is cleared at playback completion', async () => {
  const fx = createVoiceControllerFixture({ asrMode: 'gemini_transcribe_live' });
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    let playback;
    c.tts.speakMessage = async (_, text, callbacks) => { playback = callbacks; };
    c.speakCascadedResult(c.callGeneration(), '回答');
    playback.onStart();
    fx.detectSpeech();
    assert.equal(c.geminiTranscribeAsr.floor, 2400);
    assert.equal(c.phase, 'speaking');
    playback.onComplete();
    assert.equal(c.phase, 'listening');
    assert.equal(c.asr.floor, 0);
    playback.onStart();
    fx.detectSpeech();
    fx.partialAsr('嗯');
    fx.finalAsr('嗯');
    assert.equal(c.phase, 'speaking');
    assert.equal(c.geminiTranscribeAsr.floor, 0);
    fx.detectSpeech();
    fx.partialAsr('嗯');
    playback.onComplete();
    fx.finalAsr('嗯');
    assert.equal(fx.delegationRuns.length, 0);
    playback.onStart();
    fx.detectSpeech();
    fx.partialAsr('请继续补充');
    assert.equal(c.geminiTranscribeAsr.floor, 2400);
    assert.equal(c.phase, 'hearing');
  } finally { c.dispose(); }
});

test('TTS starts its interruption window at the first active playback callback, never at synthesis', async () => {
  let listener, request;
  let starts = 0;
  const engine = loadTtsEngine({
    setListener(value) { listener = value; },
    speak(_, { requestId }) { request = requestId; },
  }, { resolveActiveVoiceTtsCredentials: async () => ({ profile: { provider: 'system', speed: 1 } }) });
  await engine.beginStream({ onStart: () => starts++ });
  engine.pushStreamDelta('这是一段等待合成的语音。');
  engine.finishStream();
  await new Promise(setImmediate);
  assert.equal(starts, 0);
  assert.equal(engine.isPlayingSpeech(), false);
  listener.onStart('stale', {});
  assert.equal(starts, 0);
  listener.onStart(request, {});
  listener.onStart(request, {});
  assert.equal(starts, 1);
  assert.equal(engine.isPlayingSpeech(), true);
  listener.onComplete(request, {});
  engine.stop();
});

test('streaming tildes cannot truncate later prose and only visible rich finals earn a cue', async () => {
  for (const kind of ['prose', 'hidden', 'visible']) {
    const fx = createVoiceControllerFixture();
    const c = fx.controller;
    try {
      await c.startCall('cascaded');
      let heard = '';
      c.tts.pushStreamDelta = text => { heard += text; };
      const frame = (text, sending) => {
        const metadata = kind === 'visible' ? null : { voice_call_kind: 'transcript', voice_call_id: 'c' };
        const msg = { role: 'assistant', parts: [{ type: 'text', text, metadata }] };
        const conversation = { messageNodes: [{ selectIndex: 0, messages: [msg] }] };
        c.handleCascadedSnapshot(c.callGeneration(), { sending, conversation, streamingTail: [msg],
          historyNodeCount: 0, phase: sending ? 'generating' : 'completed', liveActivity: null });
      };
      if (kind === 'prose') {
        frame('好呀~', true);
        const prose = '好呀~~我们慢慢聊。' + '很长的一段话。'.repeat(25) + '这是最后一句。';
        frame(prose, true);
        frame(prose, false);
        assert.ok(heard.endsWith('这是最后一句。'), heard);
        assert.equal(heard, '好呀我们慢慢聊。' + '很长的一段话。'.repeat(25) + '这是最后一句。');
      } else {
        frame('先说结论。', true);
        frame('先说结论。\nhttps://example.org', true);
        assert.doesNotMatch(heard, /对话里|example.org/);
        frame('先说结论。\nhttps://example.org', false);
        assert.equal(heard.includes('发在对话里'), kind === 'visible');
        assert.equal(heard.split('先说结论').length, 2);
      }
    } finally { c.dispose(); }
  }
});

test('first audio cannot clear an interruption already being transcribed while thinking or acting', async () => {
  for (const asrMode of ['gemini_transcribe_live', 'system']) {
    for (const phase of ['thinking', 'acting']) {
      const fx = createVoiceControllerFixture({ asrMode });
      const c = fx.controller;
      try {
        await c.startCall('cascaded');
        let playback;
        c.tts.beginStream = async callbacks => { playback = callbacks; };
        await c.submitCascadedUtterance(c.callGeneration(), '问题');
        if (phase === 'acting') {
          c.stateMachine.onAssistantActing('处理中');
          c.syncFromStateMachine();
        }
        assert.equal(c.phase, phase);
        fx.partialAsr('补充一句');
        assert.equal(c.asr.floor, 2400);
        const timer = c.endpointTimer;
        let playing = true;
        c.tts.isPlayingSpeech = () => playing;
        c.tts.stop = () => { playing = false; };
        playback.onStart();
        assert.equal(c.phase, 'hearing');
        assert.equal(playing, false);
        assert.equal(c.pendingPartialText, '补充一句');
        assert.equal(c.endpointTimer, timer);
        assert.equal(c.asr.floor, 2400);
        fx.finalAsr('补充一句完整的话');
        if (asrMode === 'system') {
          assert.equal(c.endpointTimer._idleTimeout, 2400);
          assert.equal(c.pendingPartialText, '补充一句完整的话');
        } else {
          await new Promise(setImmediate);
          assert.equal(fx.delegationRuns.at(-1).cmd.parts[0].text, '补充一句完整的话');
        }
      } finally { c.dispose(); }
    }
  }
});

test('an interrupted remote dispatch cannot start speaking over the next turn', async () => {
  for (const asrMode of ['system', 'gemini_transcribe_live']) {
    let resolve;
    const fx = createVoiceControllerFixture({
      asrMode,
      resolveVoiceHostRoute: () => ({ effectiveTarget: 'mac', promptForExecution: '去查' }),
      extraPorts: { dispatchRemoteHostMessage: () => new Promise(done => { resolve = done; }) },
    });
    const c = fx.controller;
    try {
      await c.startCall('cascaded');
      const heard = [];
      c.tts.speakMessage = async (_, text) => { heard.push(text); };
      const pending = c.submitCascadedUtterance(c.callGeneration(), '远端问题');
      await new Promise(setImmediate);
      fx.partialAsr('换个问题');
      assert.equal(c.phase, 'hearing', asrMode);
      resolve('旧回复。');
      await pending;
      assert.deepEqual(heard, [], asrMode);
      assert.equal(c.phase, 'hearing', asrMode);
      assert.equal(c.asr.floor, 2400, asrMode);
      assert.equal(c.geminiTranscribeAsr.floor, 2400, asrMode);
    } finally { c.dispose(); }
  }
});

test('system barge-in preserves an early final prefix when text deltas flip thinking to speaking', async () => {
  const fx = createVoiceControllerFixture({ asrMode: 'system' });
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    await c.submitCascadedUtterance(c.callGeneration(), '问题');
    assert.equal(c.phase, 'thinking');
    fx.finalAsr('第一个');
    assert.equal(c.pendingPartialText, '第一个');
    assert.equal(c.asr.floor, 2400);
    // Assistant text delta moves phase to speaking before TTS audio onStart fires.
    const msg = { role: 'assistant', parts: [{ type: 'text', text: '好的，先说第一句。', metadata: null }] };
    c.handleCascadedSnapshot(c.callGeneration(), {
      sending: true, conversation: { messageNodes: [{ selectIndex: 0, messages: [msg] }] },
      streamingTail: [msg], historyNodeCount: 0, phase: 'generating', liveActivity: null,
    });
    assert.equal(c.phase, 'speaking');
    fx.finalAsr('补充句');
    assert.equal(c.phase, 'hearing');
    assert.equal(c.pendingPartialText, '第一个补充句');
    assert.equal(c.asr.floor, 2400);
    assert.equal(c.endpointTimer._idleTimeout, 2400);
  } finally { c.dispose(); }
});

test('a cancelled Gemini send_to_chat cannot write or respond after its socket cancellation', async () => {
  const fx = createVoiceControllerFixture(), c = fx.controller;
  try {
    await c.startCall('cascaded');
    const transport = c.geminiLiveTransport;
    transport.callbacks = { onEvent: event => c.handleGeminiLiveEvent(c.callGeneration(), event) };
    const events = [];
    transport.sendToolResponse = async () => events.push('receipt');
    c.ports.runService.appendVoiceDelivery = async (_, node, current) => {
      await new Promise(setImmediate);
      if (!current()) return null;
      events.push('commit');
      return fx.getConversation();
    };
    transport.dispatchSocketEvent(transport.transportEpoch,
      { type: 'tool.call', name: 'send_to_chat', callId: 'one', rawArgsJson: '{"content":"资料"}' });
    transport.dispatchSocketEvent(transport.transportEpoch, { type: 'tool.cancel', ids: ['one'] });
    await new Promise(setImmediate);
    assert.deepEqual(events, []);
  } finally { c.dispose(); }
});

test('a late system final after local silence cannot interrupt the answer to the same segment', async () => {
  let listener, sid;
  const engine = {
    setListener(value) { listener = value; }, startListening(params) { sid = params.sessionId; }, cancel() {},
  };
  const ports = {
    '@kit.AbilityKit': { abilityAccessCtrl: { createAtManager: () => ({
      requestPermissionsFromUser: async () => ({ authResults: [0] }),
    }) } },
    '@kit.CoreSpeechKit': { speechRecognizer: { createEngine: async () => engine } },
    '@kit.PerformanceAnalysisKit': { hilog: { warn() {} } },
  };
  const file = path.join(VOICE_DIR, 'HarmonySpeechRecognizer.ets');
  const exports = {};
  vm.runInNewContext(transpile(fs.readFileSync(file, 'utf8'), file), {
    exports, require: id => ports[id], canIUse: () => true, AppStorage: { get: () => ({}) }, setTimeout, clearTimeout,
  });
  const fx = createVoiceControllerFixture({ systemRecognizer: exports.HarmonySpeechRecognizer, endpointMs: 5 });
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    const first = sid;
    listener.onResult(first, { result: '今天下雨吗', isFinal: false });
    await new Promise(resolve => setTimeout(resolve, 20));
    assert.equal(fx.delegationRuns.length, 1);
    c.stateMachine.onAssistantSpeakingStarted();
    c.syncFromStateMachine();
    listener.onResult(first, { result: '今天下雨吗', isFinal: true });
    assert.equal(c.phase, 'speaking');
    assert.equal(c.endpointTimer, -1);
    assert.equal(c.asr.endpointDelayMs(1050), 1050);
    listener.onComplete(first, '');
    await new Promise(resolve => setTimeout(resolve, 260));
    assert.notEqual(sid, first);
    listener.onResult(sid, { result: '今天下雨吗', isFinal: true });
    assert.equal(c.phase, 'hearing');
    assert.equal(c.asr.endpointDelayMs(1050), 2400);
  } finally { c.dispose(); }
});

test('cross-device receipts wait for idle, stay in their conversation and speak once per call', async () => {
  const fx = createVoiceControllerFixture(), c = fx.controller;
  const receipt = { conversationId: 'conv_1', messageId: 'xdev-return-rt1', source: '小米',
    status: 'failed', summary: '未能连接' };
  try {
    await c.startCall('codex_realtime');
    assert.equal(c.enqueueReceipt({ ...receipt, conversationId: 'other' }), false);
    c.phase = 'speaking';
    assert.equal(c.enqueueReceipt(receipt), true);
    assert.equal(fx.sessionContextAppends.length, 0);
    c.phase = 'listening';
    c.drainReceipts();
    c.enqueueReceipt(receipt);
    assert.deepEqual(fx.sessionContextAppends.map(item => item.channel), ['speakable']);
    assert.match(fx.sessionContextAppends[0].payload, /小米处理失败。未能连接/);
    c.hangUp();
    await c.startCall('cascaded');
    const spoken = [];
    c.tts.speakMessage = async (_, text) => spoken.push(text);
    c.enqueueReceipt(receipt);
    c.enqueueReceipt(receipt);
    assert.deepEqual(spoken, ['小米处理失败。未能连接']);
  } finally {
    c.dispose();
  }
});

test('Gemini Live only requests a spoken receipt after pending PCM playback drains', async () => {
  const fx = createVoiceControllerFixture(), c = fx.controller;
  try {
    await c.startCall('codex_realtime');
    c.engineMode = 'gemini_live';
    const sends = [];
    c.geminiLiveTransport.sendContextAppend = async (text, speakable) => sends.push({ text, speakable });
    c.pcmAudio.hasPendingPlayback = () => true;
    c.enqueueReceipt({ conversationId: 'conv_1', messageId: 'xdev-call-2', source: 'Mac',
      status: 'completed', summary: '已导出' });
    assert.equal(sends.length, 0);
    c.pcmAudio.hasPendingPlayback = () => false;
    c.drainReceipts();
    assert.equal(sends.length, 1);
    assert.equal(sends[0].speakable, true);
    assert.match(sends[0].text, /Mac已回传结果。已导出/);
  } finally {
    c.dispose();
  }
});

test('unsent realtime receipt survives reconnect and replay only once in the same call', async () => {
  const fx = createVoiceControllerFixture({ reconnectDelaysMs: [10] }), c = fx.controller;
  const receipt = { conversationId: 'conv_1', messageId: 'xdev-call-1', source: 'Mac',
    status: 'completed', summary: '导出完成' };
  try {
    await c.startCall('codex_realtime');
    const id = c.activeCallId();
    const send = c.signalingClient.sendSessionContextAppend;
    c.signalingClient.sendSessionContextAppend = async () => { throw new Error('disconnected'); };
    c.enqueueReceipt(receipt);
    fx.triggerSidebandClose('network blip');
    await new Promise(resolve => setTimeout(resolve, 70));
    assert.equal(c.activeCallId(), id);
    assert.equal(c.phase, 'listening');
    c.signalingClient.sendSessionContextAppend = send;
    c.drainReceipts();
    await Promise.resolve();
    c.enqueueReceipt(receipt);
    assert.equal(fx.sessionContextAppends.filter(item => item.payload.includes('导出完成')).length, 1);
  } finally {
    c.dispose();
  }
});

test('hung realtime send across reconnect does not deadlock subsequent receipt delivery', async () => {
  const fx = createVoiceControllerFixture({ reconnectDelaysMs: [10] }), c = fx.controller;
  const receipt = { conversationId: 'conv_1', messageId: 'xdev-call-hung', source: 'Mac',
    status: 'completed', summary: '挂起后重连补发' };
  try {
    await c.startCall('codex_realtime');
    const send = c.signalingClient.sendSessionContextAppend;
    let resolveHung;
    c.signalingClient.sendSessionContextAppend = () => new Promise(resolve => { resolveHung = resolve; });
    c.enqueueReceipt(receipt);
    fx.triggerSidebandClose('hung socket');
    await new Promise(resolve => setTimeout(resolve, 70));
    assert.equal(c.phase, 'listening');
    c.signalingClient.sendSessionContextAppend = send;
    c.drainReceipts();
    resolveHung?.();
    await Promise.resolve();
    assert.equal(fx.sessionContextAppends.filter(item => item.payload.includes('挂起后重连补发')).length, 1);
  } finally {
    c.dispose();
  }
});

test('cascaded voice still speaks a second receipt if an earlier TTS call resolves without onStart', async () => {
  const fx = createVoiceControllerFixture(), c = fx.controller;
  try {
    await c.startCall('cascaded');
    const spoken = [];
    c.tts.speakMessage = async (_, text) => { spoken.push(text); };
    c.enqueueReceipt({ conversationId: 'conv_1', messageId: 'xdev-c1', source: '小米', status: 'completed', summary: '第一条' });
    await Promise.resolve();
    c.enqueueReceipt({ conversationId: 'conv_1', messageId: 'xdev-c2', source: '小米', status: 'completed', summary: '第二条' });
    assert.deepEqual(spoken, ['小米已回传结果。第一条', '小米已回传结果。第二条']);
  } finally {
    c.dispose();
  }
});

test('minutes replace one summary through failure, concurrent retry and regeneration', async () => {
  let calls = 0;
  let finish;
  const states = [];
  const fx = createVoiceControllerFixture({
    extraPorts: {
      generateRecapText: async () => {
        calls++;
        if (calls === 1) throw new Error('offline');
        if (calls === 2) return new Promise(resolve => { finish = resolve; });
        return '{"title":"更新发布会准备方案","overview":"明天彩排。"}';
      },
      onMinutesSaved: conversation => {
        const last = conversation.messageNodes.at(-1);
        states.push(last.messages[last.selectIndex].parts[0].metadata.voice_call_digest_status);
      },
    },
  });
  const card = () => fx.projectVoiceCallTimeline(recorded(fx)).cardsByIndex.values().next().value;
  try {
    await fx.controller.startCall('codex_realtime');
    const text = '今天我们来讨论明天的发布会准备方案';
    delta(fx, 'user', text, 'minutes');
    done(fx, 'user', text, 'minutes');
    await fx.flushWrites();
    fx.controller.hangUp();
    await new Promise(resolve => setImmediate(resolve));
    await fx.flushWrites();
    assert.deepEqual(states, ['generating', 'failed']);
    const id = recorded(fx).at(-1).id;
    assert.deepEqual(Array.from(card().recapBullets), []);
    const failed = card();
    const retry = fx.controller.retryMinutes(failed);
    await fx.controller.retryMinutes(failed);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(calls, 2);
    assert.equal(card().digestStatus, 'generating');
    finish('{"title":"讨论发布会准备方案","overview":"确定彩排时间。","key_points":["明天彩排。"]}');
    await retry;
    assert.equal(card().title, '讨论发布会准备方案');
    await fx.controller.retryMinutes(card());
    assert.equal(card().title, '更新发布会准备方案');
    assert.deepEqual(states, ['generating', 'failed', 'generating', 'ready', 'generating', 'ready']);
    assert.equal(recorded(fx).at(-1).id, id);
    assert.equal(recorded(fx).length, 2);
    assert.deepEqual(spoken(fx), [['user', text]]);
  } finally { fx.controller.dispose(); }
});

test('minutes recover from a rejected final write, retain the last complete result, and unlock retry', async () => {
  let rejectWrite = true;
  let offline = false;
  const notices = [];
  const original = { title: '讨论冰场开放时间安排', overview: '周五开放。', key_points: ['下午开放。'], action_items: ['通知教练'] };
  const fx = createVoiceControllerFixture({
    beforeWrite: next => {
      const last = next.messageNodes.at(-1);
      if (rejectWrite && last.messages[last.selectIndex].parts[0].metadata?.voice_call_digest_status === 'ready') {
        rejectWrite = false;
        throw new Error('write failed');
      }
    },
    extraPorts: {
      generateRecapText: async () => {
        if (offline) throw new Error('offline');
        return JSON.stringify(original);
      },
      onMinutesNotice: message => notices.push(message),
    },
  });
  const card = () => fx.projectVoiceCallTimeline(recorded(fx)).cardsByIndex.values().next().value;
  const assertRetained = () => {
    assert.equal(card().digestStatus, 'ready');
    assert.equal(card().title, original.title);
    assert.equal(card().overview, original.overview);
    assert.deepEqual(Array.from(card().recapBullets), original.key_points);
    assert.deepEqual(Array.from(card().actionItems), original.action_items);
  };
  try {
    await fx.controller.startCall('codex_realtime');
    const text = '我们商量一下周五下午的冰场开放时间';
    delta(fx, 'user', text, 'ice');
    done(fx, 'user', text, 'ice');
    await fx.flushWrites();
    fx.controller.hangUp();
    await new Promise(resolve => setImmediate(resolve));
    await fx.flushWrites();
    assert.equal(rejectWrite, false);
    assert.equal(card().digestStatus, 'failed');
    await fx.controller.retryMinutes(card());
    assertRetained();
    offline = true;
    await fx.controller.retryMinutes(card());
    assertRetained();
    assert.deepEqual(notices, ['整理纪要失败，请稍后重试']);
    offline = false;
    rejectWrite = true;
    await assert.rejects(fx.controller.retryMinutes(card()), /write failed/);
    assertRetained();
    await fx.controller.retryMinutes(card());
    assertRetained();
    assert.equal(recorded(fx).length, 2);
  } finally { fx.controller.dispose(); }
});

test('manual retry with filler-only transcript gives feedback without requesting minutes', async () => {
  const notices = [];
  let calls = 0;
  const fx = createVoiceControllerFixture({ extraPorts: {
    generateRecapText: async () => { calls++; return ''; },
    onMinutesNotice: message => notices.push(message),
  } });
  try {
    await fx.controller.startCall('codex_realtime');
    delta(fx, 'user', '嗯嗯', 'filler');
    done(fx, 'user', '嗯嗯', 'filler');
    await fx.flushWrites();
    fx.controller.hangUp();
    await new Promise(resolve => setImmediate(resolve));
    const card = fx.projectVoiceCallTimeline(recorded(fx)).cardsByIndex.values().next().value;
    assert.equal(card.digestStatus, 'idle');
    await fx.controller.retryMinutes(card);
    assert.equal(calls, 0);
    assert.deepEqual(notices, ['暂无可整理的通话内容']);
  } finally { fx.controller.dispose(); }
});

test('negotiated model is recorded and historical realtime turns stay out of delegation results', async () => {
  const fx = createVoiceControllerFixture({ negotiatedModel: 'gpt-live-1.2' });
  try {
    await fx.controller.startCall('codex_realtime');
    delta(fx, 'assistant', '收到', 'model');
    done(fx, 'assistant', '收到', 'model');
    await fx.flushWrites();
    const spokenMessage = recorded(fx).find(m => m.role === 'assistant');
    assert.equal(spokenMessage.modelId, 'gpt-live-1.2');
    const messageNodes = ['gpt-live-1.1-codex', 'gpt-live-1.2', 'gpt-live-1.2-codex', 'main'].map(modelId => ({
      selectIndex: 0, messages: [{ ...spokenMessage, modelId, parts: [{ type: 'text', text: modelId, metadata: null }] }],
    }));
    const snapshot = { historyNodeCount: 0, phase: 'completed', conversation: { messageNodes } };
    assert.equal(fx.controller.extractDelegationRunOutcomeRaw(snapshot), 'main');
  } finally { fx.controller.dispose(); }
});

for (const mode of ['cascaded', 'codex_realtime']) {
  test('reading can be stopped before playback and interrupted by typing in ' + mode, async () => {
    const fx = createVoiceControllerFixture();
    const c = fx.controller;
    try {
      await c.startCall(mode);
      const book = { fileName: 'book.md', text: '第一章。'.repeat(110) + '\n第二章。' };
      const playback = [];
      let stops = 0;
      c.tts.speakMessage = async (_id, chunk, callbacks) => playback.push({ chunk, callbacks });
      c.tts.stop = () => { stops++; };
      assert.equal(await c.sendCallText('', book), true);
      const before = stops;
      c.controlReading('stop');
      assert.ok(stops > before);
      assert.equal(c.readingState, 'idle');
      assert.equal(await c.sendCallText('', book), true);
      assert.equal(playback.length, 2);
      playback[1].callbacks.onStart();
      assert.equal(await c.sendCallText('主角是谁？'), true);
      assert.equal(c.readingProgress, '朗读《book》1/2 · 已暂停');
      if (mode === 'codex_realtime') {
        assert.equal(fx.sessionContextAppends.length, 1);
        assert.match(fx.sessionContextAppends[0].payload, /主角是谁/);
      } else {
        assert.equal(fx.delegationRuns.length, 1);
      }
      assert.equal(await c.sendCallText('继续读'), true);
      assert.equal(playback[2].chunk, playback[1].chunk);
      playback[1].callbacks.onComplete();
      assert.equal(c.readingAdvanceTimer, -1);
      playback[2].callbacks.onStart();
      playback[2].callbacks.onError('interrupted');
      assert.equal(c.readingState, 'pausedForChat');
      assert.equal(c.phase, 'listening');
      assert.equal(await c.sendCallText('继续读'), true);
      playback[3].callbacks.onStart();
      assert.equal(await c.sendCallText('停止朗读'), true);
      assert.equal(c.readingState, 'idle');
      assert.equal(c.phase, 'listening');
    } finally { c.dispose(); }
  });
}

test('final-only realtime speech pauses reading, and a cancelled picker cannot submit a previous document', async () => {
  const book = { fileName: 'book.md', text: '第一章。' };
  const picks = [book, null];
  const fx = createVoiceControllerFixture({ extraPorts: { onPickDocumentInCall: async () => picks.shift() } });
  const c = fx.controller;
  try {
    await c.startCall('codex_realtime');
    await c.pickDocumentDuringCall();
    assert.equal(c.pendingCallDocName, 'book.md');
    assert.equal(await c.pickDocumentDuringCall(), false);
    assert.equal(c.readingState, 'idle');
    await c.sendCallText('');
    fx.emitServerEvent({ type: 'turn.done', role: 'user', transcript: '主角是谁？', itemId: 'user-final' });
    assert.equal(c.readingState, 'pausedForChat');
    fx.emitServerEvent({ type: 'turn.done', role: 'user', transcript: '继续读', itemId: 'resume' });
    assert.equal(c.readingState, 'reading');
  } finally { c.dispose(); }
});

test('voice recall only reloads structured attachments and uses the preview for chat text paths', async () => {
  const paths = [];
  const fx = createVoiceControllerFixture({ extraPorts: {
    readPreservedAttachmentText: path => { paths.push(path); return '完整文档'; },
  } });
  const c = fx.controller;
  try {
    await c.startCall('cascaded');
    const heard = [];
    c.tts.speakMessage = async (_id, text) => heard.push(text);
    const append = (part) => fx.getConversation().messageNodes.push({
      messages: [{ role: 'user', parts: [part] }], selectIndex: 0,
    });
    append({ type: 'text', text: '[文件上下文]\n来源文件：book.md\n原始文件路径：/uploads/other.md\n内容：\n预览\n[/文件上下文]' });
    await c.sendCallText('念一下文件');
    assert.deepEqual(paths, []);
    assert.deepEqual(heard, ['预览']);
    c.controlReading('stop');
    append({ type: 'document', url: 'file:///uploads/book.md', fileName: 'book.md' });
    await c.sendCallText('读一下文件');
    assert.deepEqual(paths, ['file:///uploads/book.md']);
    assert.deepEqual(heard, ['预览', '完整文档']);
  } finally { c.dispose(); }
});
