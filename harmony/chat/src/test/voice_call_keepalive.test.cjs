// Targeted tests for HarmonyOS voice call background keep-alive:
// - audioRecording + audioPlayback continuous task lifecycle
// - coexistence with DATA_TRANSFER generation keep-alive (no premature stop / overwrite)
// - AVSession voice_call + audio fallback + rapid release cleanup
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('typescript');

const PLATFORM_IMPL = path.resolve(__dirname, '../../../entry/src/main/ets/platform_impl');

const createFixture = (opts = {}) => {
  const calls = {
    starts: [],
    updates: [],
    stops: 0,
    sessions: [],
    publishes: [],
  };
  const gates = {
    createSessionDeferred: null,
    failUpdate: Boolean(opts.failUpdate),
    failVoiceCallSession: Boolean(opts.failVoiceCallSession),
    avSessionSupported: opts.avSessionSupported !== undefined ? opts.avSessionSupported : true,
  };
  const storage = new Map();
  const AppStorage = {
    get: (k) => storage.get(k),
    setOrCreate: (k, v) => storage.set(k, v),
  };

  let nextNotifId = 5000;
  const cache = new Map();

  const makeMockSession = (tag, type) => {
    const rec = {
      tag,
      type,
      activated: false,
      deactivated: false,
      destroyed: false,
      callMetadata: null,
      callState: null,
      avMetadata: null,
      playbackState: null,
      launchAbility: null,
      listeners: new Map(),
      offEvents: [],
    };
    calls.sessions.push(rec);
    return {
      setCallMetadata: async (data) => { rec.callMetadata = data; },
      setAVCallState: async (state) => { rec.callState = state; },
      setAVMetadata: async (data) => { rec.avMetadata = data; },
      setAVPlaybackState: async (state) => { rec.playbackState = state; },
      setLaunchAbility: async (agent) => { rec.launchAbility = agent; },
      on: (ev, cb) => { rec.listeners.set(ev, cb); },
      off: (ev) => { rec.offEvents.push(ev); rec.listeners.delete(ev); },
      activate: async () => {
        if (opts.failVoiceActivation && type === 'voice_call') throw new Error('activation rejected');
        rec.activated = true;
      },
      deactivate: async () => { rec.deactivated = true; },
      destroy: async () => { rec.destroyed = true; },
    };
  };

  const baseImports = {
    './ProductIdentity.ets': { getAppBundleName: () => 'app.amber.deepread' },
    '../ProductIdentity.ets': { getAppBundleName: () => 'app.amber.deepread' },
    '@kit.BackgroundTasksKit': {
      backgroundTaskManager: {
        startBackgroundRunning: async (context, modes, want) => {
          calls.starts.push({ context, modes: modes.slice(), want });
          if (opts.rejectRecording && modes.includes('audioRecording')) throw new Error('recording unavailable');
          return { notificationId: ++nextNotifId, slotType: 4, contentType: 5 };
        },
        updateBackgroundRunning: async (context, modes) => {
          calls.updates.push({ context, modes: modes.slice() });
          if (gates.failUpdate) throw new Error('update rejected');
          return { notificationId: nextNotifId, slotType: 4, contentType: 5 };
        },
        stopBackgroundRunning: async () => {
          calls.stops++;
        },
      },
    },
    '@kit.AVSessionKit': {
      avSession: {
        CallState: { CALL_STATE_IDLE: 0, CALL_STATE_INCOMING: 1, CALL_STATE_ACTIVE: 2 },
        PlaybackState: { PLAYBACK_STATE_INITIAL: 0, PLAYBACK_STATE_PREPARE: 1, PLAYBACK_STATE_PLAY: 2 },
        createAVSession: async (_context, tag, type) => {
          if (gates.createSessionDeferred !== null) {
            await gates.createSessionDeferred.promise;
          }
          if (type === 'voice_call' && gates.failVoiceCallSession) {
            throw new Error('voice_call unsupported');
          }
          return makeMockSession(tag, type);
        },
      },
    },
    '@kit.AbilityKit': {
      wantAgent: {
        getWantAgent: async (info) => ({ info }),
        OperationType: { START_ABILITY: 0 },
        WantAgentFlags: { UPDATE_PRESENT_FLAG: 1 },
      },
    },
    '@kit.NotificationKit': {
      notificationManager: {
        publish: async (req) => { calls.publishes.push(req); },
        SlotType: { LIVE_VIEW: 4 },
        ContentType: { NOTIFICATION_CONTENT_SYSTEM_LIVE_VIEW: 5 },
      },
    },
    '@kit.PerformanceAnalysisKit': {
      hilog: { info: () => {}, warn: () => {}, error: () => {} },
    },
  };

  const loadRelative = (relPath) => {
    const abs = path.resolve(PLATFORM_IMPL, relPath);
    if (cache.has(abs)) return cache.get(abs);
    const exports = {};
    cache.set(abs, exports);
    vm.runInNewContext(
      ts.transpileModule(fs.readFileSync(abs, 'utf8'), {
        compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
      }).outputText,
      {
        exports,
        require: (spec) => {
          if (baseImports[spec]) return baseImports[spec];
          if (spec.startsWith('./') || spec.startsWith('../')) {
            const target = path.relative(PLATFORM_IMPL, path.resolve(path.dirname(abs), spec));
            return loadRelative(target);
          }
          throw new Error(`unexpected import ${spec}`);
        },
        AppStorage,
        Error, Promise, Map, JSON, String, Number, Date, setTimeout, clearTimeout,
        canIUse: (cap) => cap === 'SystemCapability.Multimedia.AVSession.Core' ? gates.avSessionSupported : true,
      },
      { filename: abs },
    );
    return exports;
  };

  const bgKeepAlive = loadRelative('BackgroundGenerationKeepAlive.ets');
  const voiceKeepAlive = loadRelative('voice/VoiceCallKeepAlive.ets');
  return { bgKeepAlive, voiceKeepAlive, calls, gates, storage };
};

const flush = async (turns = 6) => {
  for (let i = 0; i < turns; i++) await new Promise((r) => setImmediate(r));
};

const snap = (runId, active, bytes = 0) => ({
  source: 'chat',
  runId,
  generationActive: active,
  receivedChars: bytes,
  receivedBytes: bytes,
});

test('voice call acquires audioRecording + audioPlayback and AVSession, and releases cleanly on hangup', async () => {
  const { bgKeepAlive, voiceKeepAlive, calls } = createFixture();
  const ctx = { kind: 'UIAbilityContext' };
  let hungUp = 0;
  let toggledMute = 0;

  await voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, {
    title: 'Amber 语音通话',
    conversationId: 'conv-1',
    muted: false,
    onHangUp: () => { hungUp++; },
    onToggleMute: () => { toggledMute++; },
  });

  assert.equal(calls.starts.length, 1);
  assert.deepEqual(Array.from(calls.starts[0].modes), ['audioRecording', 'audioPlayback']);
  assert.equal(calls.starts[0].want.info.wants[0].parameters.conversationId, 'conv-1');
  assert.equal(bgKeepAlive.voiceCallContinuousTaskHeld(), true);
  assert.equal(voiceKeepAlive.voiceCallKeepAliveActive(), true);
  assert.equal(voiceKeepAlive.voiceCallAvSessionActive(), true);
  assert.equal(calls.sessions.length, 1);
  assert.equal(calls.sessions[0].type, 'voice_call');
  assert.equal(calls.sessions[0].activated, true);
  assert.equal(calls.sessions[0].callMetadata.name, 'Amber 语音通话');
  assert.equal(calls.sessions[0].callState.muted, false);

  await voiceKeepAlive.updateVoiceCallKeepAliveMuted(true);
  assert.equal(calls.sessions[0].callState.muted, true);

  calls.sessions[0].listeners.get('toggleCallMute')();
  calls.sessions[0].listeners.get('hangUp')();
  assert.equal(toggledMute, 1);
  assert.equal(hungUp, 1);

  await voiceKeepAlive.releaseVoiceCallKeepAlive(ctx);
  assert.equal(calls.stops, 1);
  assert.equal(bgKeepAlive.voiceCallContinuousTaskHeld(), false);
  assert.equal(voiceKeepAlive.voiceCallAvSessionActive(), false);
  assert.equal(calls.sessions[0].deactivated, true);
  assert.equal(calls.sessions[0].destroyed, true);
});

test('voice call coexists with DATA_TRANSFER generation keepalive across lockscreen, generation end, and foreground', async () => {
  const { bgKeepAlive, voiceKeepAlive, calls } = createFixture();
  const ctx = { kind: 'UIAbilityContext' };

  // 1. Start voice call in foreground
  await voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, { title: 'Amber 语音通话', conversationId: 'conv-2' });
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['audioRecording', 'audioPlayback']);

  // 2. Lock screen / go to background with no active generation -> stays on audio modes without restarting
  await bgKeepAlive.setGenerationKeepAliveBackground(ctx, true);
  assert.equal(calls.starts.length, 1);
  assert.equal(calls.stops, 0);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['audioRecording', 'audioPlayback']);

  // 3. AI generation turn starts in background -> upgrades in-place to include dataTransfer
  bgKeepAlive.reportGenerationProgress(ctx, snap('run-1', true, 120));
  await flush();
  assert.equal(calls.stops, 0);
  assert.deepEqual(Array.from(calls.updates.at(-1).modes), ['dataTransfer', 'audioRecording', 'audioPlayback']);
  assert.equal(bgKeepAlive.generationKeepAliveHeld(), true);
  assert.equal(bgKeepAlive.voiceCallContinuousTaskHeld(), true);

  // 4. AI generation turn ends in background -> downgrades to audio modes ONLY, never stops the call!
  bgKeepAlive.reportGenerationProgress(ctx, snap('run-1', false, 120));
  await flush();
  assert.equal(calls.stops, 0);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['audioRecording', 'audioPlayback']);
  assert.equal(bgKeepAlive.generationKeepAliveHeld(), false);
  assert.equal(bgKeepAlive.voiceCallContinuousTaskHeld(), true);

  // 5. Return to foreground while call is still active -> call task remains held!
  await bgKeepAlive.setGenerationKeepAliveBackground(ctx, false);
  assert.equal(calls.stops, 0);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['audioRecording', 'audioPlayback']);

  // 6. Lock screen again with active generation, then hang up call -> keeps DATA_TRANSFER alive!
  await bgKeepAlive.setGenerationKeepAliveBackground(ctx, true);
  bgKeepAlive.reportGenerationProgress(ctx, snap('run-2', true, 64));
  await flush();
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['dataTransfer', 'audioRecording', 'audioPlayback']);

  await voiceKeepAlive.releaseVoiceCallKeepAlive(ctx);
  assert.equal(calls.stops, 0);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['dataTransfer']);
  assert.equal(bgKeepAlive.generationKeepAliveHeld(), true);
  assert.equal(bgKeepAlive.voiceCallContinuousTaskHeld(), false);

  // 7. Generation finishes -> now stops the continuous task completely
  bgKeepAlive.reportGenerationProgress(ctx, snap('run-2', false, 64));
  await flush();
  assert.equal(calls.stops, 1);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), []);
});

test('AVSession falls back to audio type if voice_call fails and cleans up on rapid release', async () => {
  const { voiceKeepAlive, calls, gates } = createFixture({ failVoiceCallSession: true });
  const ctx = { kind: 'UIAbilityContext' };

  await voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, { title: 'Amber 语音通话' });
  assert.equal(calls.sessions.length, 1);
  assert.equal(calls.sessions[0].type, 'audio');
  assert.equal(calls.sessions[0].activated, true);
  assert.equal(calls.sessions[0].avMetadata.title, 'Amber 语音通话');
  assert.equal(calls.sessions[0].playbackState.state, 2);

  await voiceKeepAlive.releaseVoiceCallKeepAlive(ctx);
  assert.equal(calls.sessions[0].destroyed, true);

  const activation = createFixture({ failVoiceActivation: true });
  await activation.voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, { title: 'activation fallback' });
  assert.equal(activation.calls.sessions[0].destroyed, true);
  assert.equal(activation.calls.sessions[1].type, 'audio');
  assert.equal(activation.calls.sessions[1].activated, true);
  await activation.voiceKeepAlive.releaseVoiceCallKeepAlive(ctx);

  // Rapid release while createAVSession is still pending must not leak an active session
  let resolveCreate;
  gates.createSessionDeferred = { promise: new Promise((r) => { resolveCreate = r; }) };
  const acquiring = voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, { title: 'Rapid' });
  await flush();
  const releasing = voiceKeepAlive.releaseVoiceCallKeepAlive(ctx);
  resolveCreate();
  await acquiring;
  await releasing;
  assert.equal(voiceKeepAlive.voiceCallAvSessionActive(), false);
  assert.equal(calls.sessions.at(-1).destroyed, true);
});

test('updateBackgroundRunning failure does not kill an already-held voice call task', async () => {
  const { bgKeepAlive, voiceKeepAlive, calls } = createFixture({ failUpdate: true });
  const ctx = { kind: 'UIAbilityContext' };

  await voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, { title: 'Amber 语音通话' });
  await bgKeepAlive.setGenerationKeepAliveBackground(ctx, true);
  bgKeepAlive.reportGenerationProgress(ctx, snap('run-err', true, 10));
  await flush();

  assert.equal(calls.stops, 0);
  assert.equal(bgKeepAlive.voiceCallContinuousTaskHeld(), true);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['audioRecording', 'audioPlayback']);

  await voiceKeepAlive.disposeVoiceCallKeepAlive(ctx);
  assert.equal(bgKeepAlive.voiceCallContinuousTaskHeld(), false);
  assert.equal(bgKeepAlive.generationKeepAliveHeld(), true);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['dataTransfer']);
  assert.equal(calls.stops, 1);

  await bgKeepAlive.disposeGenerationKeepAlive(ctx);
  assert.equal(bgKeepAlive.generationKeepAliveHeld(), false);
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), []);
  assert.equal(calls.stops, 2);
});

test('redial isolates stale system controls and page disposal from the new call', async () => {
  const { voiceKeepAlive, calls } = createFixture();
  const ctx = {};
  let actions = 0;
  const first = { title: 'first', onHangUp: () => actions++ };
  const next = { title: 'next', conversationId: 'next', onHangUp: () => actions++ };
  await voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, first);
  const staleHangUp = calls.sessions[0].listeners.get('hangUp');
  const releasing = voiceKeepAlive.releaseVoiceCallKeepAlive(ctx, first);
  const acquiring = voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, next);
  await Promise.all([releasing, acquiring]);
  await voiceKeepAlive.releaseVoiceCallKeepAlive(ctx, first);
  await voiceKeepAlive.updateVoiceCallKeepAliveMuted(true, first);
  staleHangUp();
  assert.equal(actions, 0);
  assert.equal(calls.sessions[0].destroyed, true);
  const active = calls.sessions.at(-1);
  assert.equal(active.launchAbility.info.wants[0].parameters.conversationId, 'next');
  assert.equal(active.callState.muted, false);
  active.listeners.get('hangUp')();
  assert.equal(actions, 1);
  await voiceKeepAlive.releaseVoiceCallKeepAlive(ctx, next);
});

test('rejected audio upgrade restores the working dataTransfer lease', async () => {
  const { bgKeepAlive, voiceKeepAlive } = createFixture({ failUpdate: true, rejectRecording: true });
  const ctx = {};
  bgKeepAlive.reportGenerationProgress(ctx, snap('generating', true));
  await bgKeepAlive.setGenerationKeepAliveBackground(ctx, true);
  await voiceKeepAlive.acquireVoiceCallKeepAlive(ctx, { title: 'call' });
  assert.deepEqual(Array.from(bgKeepAlive.heldBackgroundModes()), ['dataTransfer']);
  assert.equal(voiceKeepAlive.voiceCallKeepAliveActive(), false);
  await voiceKeepAlive.releaseVoiceCallKeepAlive(ctx);
  await bgKeepAlive.disposeGenerationKeepAlive(ctx);
});
