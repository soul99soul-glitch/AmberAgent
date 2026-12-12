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
    recommendedEndpointSilenceMs: () => opts.endpointMs ?? 800,
    buildCustomVocabulary: () => [],
    shouldTriggerAutomaticBargeIn: require('../main/ets/voice/voice_call_state.ts').shouldTriggerAutomaticBargeIn,
    isHeadwornAudioRoute: require('../main/ets/voice/voice_call_state.ts').isHeadwornAudioRoute,
    classifySpokenDirective: () => 'utterance',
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
    VoiceCallStateMachine: class {
      constructor(mode = 'cascaded') {
        this.s = {
          phase: 'idle', engineMode: mode, muted: false, audioRoute: 'speaker',
          durationSeconds: 0, userTranscript: '', assistantTranscript: '',
          statusLine: '', errorMessage: '', fallbackNotice: '',
        };
      }
      snapshot() { return { ...this.s }; }
      beginConnect(mode) { this.s.phase = 'connecting'; this.s.engineMode = mode; this.s.muted = false; this.s.durationSeconds = 0; this.s.userTranscript = ''; this.s.assistantTranscript = ''; return this.snapshot(); }
      markConnected() { if (this.s.phase === 'connecting') this.s.phase = 'listening'; return this.snapshot(); }
      setMuted(m) { this.s.muted = m; return this.snapshot(); }
      setAudioRoute(route) { this.s.audioRoute = route; return this.snapshot(); }
      tickSecond() { this.s.durationSeconds += 1; return this.snapshot(); }
      setStatusLine(l) { this.s.statusLine = l; return this.snapshot(); }
      setFallbackNotice(n) { this.s.fallbackNotice = n; return this.snapshot(); }
      onUserSpeechPartial(t) { this.s.userTranscript = t.trim(); this.s.phase = 'hearing'; return this.snapshot(); }
      onUserTurnSubmitted(t, only = false) { this.s.userTranscript = t.trim(); if (!only && this.s.phase !== 'acting') this.s.phase = 'thinking'; return this.snapshot(); }
      onAssistantActing(l) { this.s.phase = 'acting'; this.s.statusLine = l; return this.snapshot(); }
      onAssistantSpeakingDelta(d, reset = false) { this.s.assistantTranscript = reset ? d : this.s.assistantTranscript + d; if (this.s.phase !== 'acting') this.s.phase = 'speaking'; return this.snapshot(); }
      onAssistantSpeakingStarted() { this.s.phase = 'speaking'; return this.snapshot(); }
      onAssistantTurnCompleted(t) { if (t) this.s.assistantTranscript = t; this.s.phase = 'listening'; return this.snapshot(); }
      onDelegationAckCompleted() { this.s.assistantTranscript = ''; return this.snapshot(); }
      settleToListening() { this.s.phase = 'listening'; this.s.statusLine = ''; return this.snapshot(); }
      onInterrupted(l) { this.s.phase = 'interrupted'; this.s.statusLine = l; return this.snapshot(); }
      settleInterruptedToListening() { this.s.phase = 'listening'; return this.snapshot(); }
      onFailed(m) { this.s.phase = 'failed'; this.s.errorMessage = m; return this.snapshot(); }
      endCall() { this.s.phase = 'ended'; return this.snapshot(); }
      resetIdle() { this.s.phase = 'idle'; this.s.durationSeconds = 0; this.s.userTranscript = ''; this.s.assistantTranscript = ''; return this.snapshot(); }
    },
    CodexRealtimeSignalingClient: class {
      async createCall(offerSDP, instructions, initialItems, sessionId) {
        createCallCount++;
        createCallHistory.push({ offerSDP, instructions, initialItems, sessionId });
        return {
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
    buildVoiceDualTrackSummary: (raw) => ({ spokenSummary: raw }),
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
    GeminiLiveVoiceTransport: class { closeGracefully() {} latestResumptionHandle() { return ''; } },
    generateVoiceCallRecap: opts.extractVoiceCallRecap ?? ((entries) => ({
      hasMeaningfulContent: entries.length > 0,
      bullets: entries.length > 0 ? [`讨论主题：${entries[0].text}`] : [],
      extractedTodos: [],
      extractedFacts: [],
    })),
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
        async start() { this.running = !opts.geminiFails; return this.running; }
        isRunning() { return this.running === true; }
        pauseListening() {}
        resumeListening() { return true; }
        setAgentSpeaking() {}
        commitNow() {}
        async teardown() { this.running = false; }
        dispose() {}
      },
    },
    './HarmonySpeechRecognizer.ets': {
      HarmonySpeechRecognizer: class {
        async start(callbacks) { asrCallbacks = callbacks; }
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
        currentConv = update(currentConv);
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
    partialAsr: text => asrCallbacks.onPartialResult(text),
    finalAsr: text => asrCallbacks.onFinalResult(text),
    publishPending: () => {
      for (const sub of subscribers) sub({ conversation: currentConv, sending: false });
    },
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
