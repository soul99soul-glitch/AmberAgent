import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

import {
  DEFAULT_VOICE_ASR_MODE,
  VOICE_ASR_MODES,
  voiceAsrModeTitle,
  voiceAsrModeSubtitle,
  makeVoiceSettings,
  makeTtsProfile,
  parseVoiceSettings,
  serializeVoiceSettings,
  updateActiveSpeechSpeed,
  upsertVoiceTtsProfile,
  deleteVoiceTtsProfile,
} from '../main/ets/voice/voice_settings.ts';
import type { GeminiLiveCredentials } from '../main/ets/voice/gemini_live_protocol.ts';
import type {
  CodexRealtimeSidebandRequestSpec,
  CodexRealtimeWebSocketCallbacks,
  CodexRealtimeWebSocketConnection,
  CodexRealtimeWebSocketConnector,
} from '../main/ets/voice/codex_realtime_protocol.ts';
import { CodexRealtimeWebSocketConnectError } from '../main/ets/voice/codex_realtime_protocol.ts';
import {
  GEMINI_TRANSCRIBE_MODEL_PATH,
  GEMINI_TRANSCRIBE_INPUT_MIME,
  GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE,
  GEMINI_TRANSCRIBE_AUTH_ERROR_NOTICE,
  GEMINI_TRANSCRIBE_UNSUPPORTED_NOTICE,
  GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE,
  GEMINI_TRANSCRIBE_NETWORK_FALLBACK_NOTICE,
  GEMINI_TRANSCRIBE_BARGE_IN_PREBUFFER_MAX_BYTES,
  redactGeminiApiKey,
  buildGeminiTranscribeWebSocketRequest,
  buildCustomVocabulary,
  sanitizeCustomVocabularyTerms,
  buildGeminiTranscribeSetupMessage,
  buildGeminiTranscribeAudioInputMessage,
  buildGeminiTranscribeAudioStreamEndMessage,
  parseGeminiTranscribeServerMessage,
  classifyGeminiTranscribeError,
  computePcm16Rms,
  PcmByteRingBuffer,
  GeminiTranscribeSessionController,
} from '../main/ets/voice/gemini_transcribe_protocol.ts';
import type { GeminiTranscribeTimerCancel } from '../main/ets/voice/gemini_transcribe_protocol.ts';

interface FakeTimerEntry {
  id: number;
  fireAt: number;
  cancelled: boolean;
  fn: () => void;
}

class FakeTimerScheduler {
  nowMs: number = 0;
  private seq: number = 0;
  private entries: FakeTimerEntry[] = [];

  schedule = (fn: () => void, delayMs: number): GeminiTranscribeTimerCancel => {
    const entry: FakeTimerEntry = {
      id: ++this.seq,
      fireAt: this.nowMs + Math.max(0, delayMs),
      cancelled: false,
      fn: fn,
    };
    this.entries.push(entry);
    return (): void => {
      entry.cancelled = true;
    };
  };

  advance(deltaMs: number): void {
    const target: number = this.nowMs + deltaMs;
    while (true) {
      let next: FakeTimerEntry | null = null;
      for (let i: number = 0; i < this.entries.length; i++) {
        const e: FakeTimerEntry = this.entries[i];
        if (e.cancelled || e.fireAt > target) continue;
        if (next === null || e.fireAt < next.fireAt || (e.fireAt === next.fireAt && e.id < next.id)) {
          next = e;
        }
      }
      if (next === null) break;
      next.cancelled = true;
      this.nowMs = next.fireAt;
      next.fn();
    }
    this.nowMs = target;
  }
}

interface MockSocketRecord {
  request: CodexRealtimeSidebandRequestSpec;
  sent: string[];
  closed: boolean;
  callbacks: CodexRealtimeWebSocketCallbacks;
}

class MockWebSocketConnector implements CodexRealtimeWebSocketConnector {
  sockets: MockSocketRecord[] = [];
  nextConnectError: Error | null = null;
  connectErrorQueue: Array<Error | null> = [];

  connect(
    request: CodexRealtimeSidebandRequestSpec,
    callbacks: CodexRealtimeWebSocketCallbacks,
  ): Promise<CodexRealtimeWebSocketConnection> {
    const queuedErr: Error | null | undefined = this.connectErrorQueue.length > 0
      ? this.connectErrorQueue.shift() : this.nextConnectError;
    if (queuedErr !== null && queuedErr !== undefined) {
      this.nextConnectError = null;
      return Promise.reject(queuedErr);
    }
    const rec: MockSocketRecord = {
      request: request,
      sent: [],
      closed: false,
      callbacks: callbacks,
    };
    this.sockets.push(rec);
    const conn: CodexRealtimeWebSocketConnection = {
      sendText: async (text: string): Promise<void> => {
        if (rec.closed) throw new Error('socket_closed');
        rec.sent.push(text);
      },
      close: (): void => {
        rec.closed = true;
      },
    };
    return Promise.resolve(conn);
  }
}

const flushMicrotasks = async (): Promise<void> => {
  await Promise.resolve();
  await Promise.resolve();
  await Promise.resolve();
};

const makePcmChunk = (durationMs: number, amplitude: number): Uint8Array => {
  const sampleCount: number = Math.floor((16000 * durationMs) / 1000);
  const out: Uint8Array = new Uint8Array(sampleCount * 2);
  const sampleVal: number = Math.max(-32767, Math.min(32767, Math.round(amplitude * 32767)));
  for (let i: number = 0; i < sampleCount; i++) {
    // Alternate polarity to produce clean non-zero RMS
    const s: number = (i & 1) === 0 ? sampleVal : -sampleVal;
    const u16: number = s < 0 ? s + 0x10000 : s;
    out[i * 2] = u16 & 0xFF;
    out[i * 2 + 1] = (u16 >> 8) & 0xFF;
  }
  return out;
};

const TEST_CREDS: GeminiLiveCredentials = {
  apiKey: 'AIzaSyTestKey1234567890',
  baseUrl: 'https://generativelanguage.googleapis.com/v1beta',
  providerId: 'voice_gemini_live',
  providerName: 'Gemini API Key',
};

describe('Gemini Transcribe Live 1: Wire Protocol, Custom Vocabulary & Parser', () => {
  it('builds exact v1beta WS request with proxy normalization, x-goog-api-key header, and key redaction', () => {
    const official = buildGeminiTranscribeWebSocketRequest(TEST_CREDS);
    assert.equal(
      official.url,
      'wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=AIzaSyTestKey1234567890',
    );
    assert.equal(official.headers['x-goog-api-key'], TEST_CREDS.apiKey);

    const withOldKey = buildGeminiTranscribeWebSocketRequest({
      ...TEST_CREDS, baseUrl: 'https://proxy.example/v1alpha/models?region=jp&key=stale',
    });
    assert.equal(new URL(withOldKey.url).searchParams.getAll('key').join(), TEST_CREDS.apiKey);
    assert.equal(new URL(withOldKey.url).searchParams.get('region'), 'jp');

    const proxyWithModels = buildGeminiTranscribeWebSocketRequest({
      apiKey: 'proxy-secret-999',
      baseUrl: 'https://proxy.example.com/gemini/v1alpha/models/',
      providerId: 'g1',
      providerName: 'Proxy',
    });
    assert.equal(
      proxyWithModels.url,
      'wss://proxy.example.com/gemini/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=proxy-secret-999',
    );
    assert.equal(proxyWithModels.headers['x-goog-api-key'], 'proxy-secret-999');

    const redacted = redactGeminiApiKey(
      `connect failed for ${official.url} key=${TEST_CREDS.apiKey}`,
      TEST_CREDS.apiKey,
    );
    assert.ok(!redacted.includes(TEST_CREDS.apiKey));
    assert.ok(redacted.includes('[REDACTED]'));
  });

  it('serializes strict setup frame without SMART / wordTimestamp / diarization / sourceText', () => {
    const setupRaw = buildGeminiTranscribeSetupMessage({
      customVocabulary: ['Amber', '赵匡胤'],
      resumptionHandle: 'handle_abc',
    });
    const parsed = JSON.parse(setupRaw) as Record<string, Record<string, Object>>;
    const setup = parsed['setup'];
    assert.equal(setup['model'], GEMINI_TRANSCRIBE_MODEL_PATH);
    assert.deepEqual(
      (setup['generationConfig'] as Record<string, Object>)['responseModalities'],
      ['TEXT'],
    );
    const iat = setup['inputAudioTranscription'] as Record<string, Object>;
    assert.deepEqual(iat['languageCodes'], []);
    assert.deepEqual(iat['customVocabulary'], ['Amber', '赵匡胤']);
    assert.equal(iat['mode'], undefined);
    assert.equal(iat['wordTimestamp'], undefined);
    assert.equal(iat['diarization'], undefined);
    assert.equal(iat['sourceText'], undefined);
    const rt = setup['realtimeInputConfig'] as Record<string, Record<string, Object>>;
    assert.equal(rt['automaticActivityDetection']['disabled'], false);
    assert.deepEqual(setup['sessionResumption'], { handle: 'handle_abc' });

    // Empty vocabulary MUST omit customVocabulary key
    const setupEmptyVocab = JSON.parse(buildGeminiTranscribeSetupMessage({ customVocabulary: [] })) as Record<
      string,
      Record<string, Record<string, Object>>
    >;
    assert.equal('customVocabulary' in setupEmptyVocab['setup']['inputAudioTranscription'], false);
    assert.deepEqual(setupEmptyVocab['setup']['sessionResumption'], {});

    // Audio input strictly uses realtimeInput.audio, never deprecated media/mediaChunks
    const audioFrame = buildGeminiTranscribeAudioInputMessage('AAAA', 16000);
    assert.ok(audioFrame.includes(GEMINI_TRANSCRIBE_INPUT_MIME));
    assert.ok(audioFrame.includes('"audio"'));
    assert.ok(!audioFrame.includes('"media"'));
    assert.ok(!audioFrame.includes('mediaChunks'));
    assert.equal(buildGeminiTranscribeAudioStreamEndMessage(), '{"realtimeInput":{"audioStreamEnd":true}}');
  });

  it('sanitizes customVocabulary against secrets, URLs, emails, long digits, paths, newlines, duplicates & caps', () => {
    const vocab = buildCustomVocabulary({
      agentDisplayName: '  赵匡胤  ',
      agentAliases: ['赵大哥', 'amber', 'A', '这是一个明显超过四十个字符上限的超长自定义词条应该被安全清洗逻辑直接过滤丢弃掉的测试文本'],
      userNickname: '小王',
      extraTerms: [
        'sk-1234567890abcdef',
        'AIzaSyDummySecret123',
        'ghp_token12345',
        'gho_token12345',
        'xoxb-slack-token',
        'Bearer secret_token',
        'eyJhbGciOiJIUzI1NiJ9',
        'https://example.com',
        'http://foo.bar',
        'user@example.com',
        '13800138000',
        'path/to/file',
        '{"json":1}',
        'key=value',
        '多行\n词条',
        '  BigQuery   SQL  ',
        'bigquery sql',
      ],
    });
    assert.deepEqual(vocab, ['Amber', '赵匡胤', '赵大哥', '小王', 'BigQuery SQL']);

    // Default cap 100 and protocol hard cap 1000
    const many: string[] = [];
    for (let i: number = 0; i < 1200; i++) {
      many.push(`Term${i}`);
    }
    assert.equal(sanitizeCustomVocabularyTerms(many).length, 100);
    assert.equal(sanitizeCustomVocabularyTerms(many, 2000).length, 1000);
    const setupBig = JSON.parse(buildGeminiTranscribeSetupMessage({ customVocabulary: many })) as Record<
      string,
      Record<string, Record<string, string[]>>
    >;
    assert.equal(setupBig['setup']['inputAudioTranscription']['customVocabulary'].length, 1000);
  });

  it('parses camelCase and snake_case server events in order with serverContent before goAway', () => {
    const compositeCamel = JSON.stringify({
      setupComplete: {},
      goAway: { timeLeft: '30s' },
      sessionResumptionUpdate: { newHandle: 'res_1', resumable: true },
      serverContent: {
        interimInputTranscription: { text: '你好' },
        inputTranscription: { text: '你好世界', languageCode: 'cmn-Hans-CN' },
        turnComplete: true,
      },
    });
    const camelEvents = parseGeminiTranscribeServerMessage(compositeCamel);
    assert.deepEqual(
      camelEvents.map((e) => e.type),
      ['setup.complete', 'interim_transcript', 'final_transcript', 'turn.complete', 'session.resumption', 'go_away'],
    );
    const finalIdx = camelEvents.findIndex((e) => e.type === 'final_transcript');
    const goAwayIdx = camelEvents.findIndex((e) => e.type === 'go_away');
    assert.ok(finalIdx >= 0 && goAwayIdx > finalIdx, 'final_transcript must be processed before go_away');

    const snakeFrame = JSON.stringify({
      server_content: {
        interim_input_transcription: { text: 'testing' },
        input_transcription: { language_code: 'en-US' }, // missing text -> ""
        generation_complete: true,
      },
      session_resumption_update: { new_handle: 'res_2', resumable: false },
      go_away: { time_left: '15s' },
    });
    const snakeEvents = parseGeminiTranscribeServerMessage(snakeFrame);
    assert.ok(snakeEvents.some((e) => e.type === 'interim_transcript' && e.text === 'testing'));
    assert.ok(snakeEvents.some((e) => e.type === 'final_transcript' && e.text === '' && e.languageCode === 'en-US'));
    assert.ok(snakeEvents.some((e) => e.type === 'turn.complete'));
    assert.ok(snakeEvents.some((e) => e.type === 'session.resumption' && e.resumable === false));
    assert.ok(snakeEvents.some((e) => e.type === 'go_away' && e.timeLeft === '15s'));
    assert.deepEqual(parseGeminiTranscribeServerMessage('{"sessionResumptionUpdate":{"resumable":true}}'), [
      { type: 'session.resumption', handle: '', resumable: true },
    ]);
  });
});

describe('Gemini Transcribe Live 1: Hybrid VAD, PTT, Barge-In, Rollover & Error Recovery', () => {
  it('Hybrid VAD Path 1 defers 550ms merge when user continues speaking and commits once when silent', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const partials: string[] = [];
    const finals: string[] = [];
    const fallbacks: string[] = [];

    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      {
        onPartialTranscript: (t) => partials.push(t),
        onFinalTranscript: (t) => finals.push(t),
        onFallbackToSystem: (r) => fallbacks.push(r),
      },
    );
    ctrl.start({ credentials: TEST_CREDS, customVocabulary: ['Amber'] });
    await flushMicrotasks();
    connector.sockets[0].callbacks.onMessage('{"setupComplete":{}}');

    // Server finalizes first segment
    connector.sockets[0].callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '帮我查一下' } },
    }));
    // 150ms later (< 550ms), user continues speaking with active PCM energy -> cancels 550ms merge!
    scheduler.advance(150);
    ctrl.pushAudioPcm(makePcmChunk(80, 0.3));
    scheduler.advance(150);
    assert.equal(finals.length, 0, 'must defer commit while user continues speaking');

    // User finishes second part and falls silent
    ctrl.pushAudioPcm(makePcmChunk(80, 0.001));
    connector.sockets[0].callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '明天的天气' } },
    }));
    scheduler.advance(550);
    assert.deepEqual(finals, ['帮我查一下明天的天气']);
    assert.equal(fallbacks.length, 0);
  });

  it('Hybrid VAD Path 2 ignores empty inputTranscription, sends audioStreamEnd on silence, and isolates late replies after 600ms timeout', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const partials: string[] = [];
    const finals: string[] = [];

    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      {
        onPartialTranscript: (t) => partials.push(t),
        onFinalTranscript: (t) => finals.push(t),
        onFallbackToSystem: () => {},
      },
    );
    ctrl.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    const sock1 = connector.sockets[0];
    sock1.callbacks.onMessage('{"setupComplete":{}}');

    // Interim arrives with incomplete connector -> 1750ms silence window
    sock1.callbacks.onMessage(JSON.stringify({
      serverContent: { interimInputTranscription: { text: '我想问一下' } },
    }));
    // Empty inputTranscription arrives -> MUST NOT clear interim or commit early!
    sock1.callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '' } },
    }));
    scheduler.advance(1050);
    assert.equal(finals.length, 0, 'incomplete clause must wait 1750ms, not 1050ms');

    // At 1750ms client sends audioStreamEnd and waits 600ms
    scheduler.advance(700);
    assert.ok(sock1.sent.some((s) => s.includes('"audioStreamEnd":true')));
    assert.equal(finals.length, 0);

    // 600ms timeout expires -> fallback commits ONCE and rotates socket to isolate late replies!
    scheduler.advance(600);
    await flushMicrotasks();
    assert.deepEqual(finals, ['我想问一下']);
    assert.equal(sock1.closed, true, 'old socket must be closed to isolate late replies');
    assert.equal(connector.sockets.length, 2, 'must open fresh socket after finalize timeout');

    // Late inputTranscription from old socket is strictly ignored
    sock1.callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '迟到的旧回包' } },
    }));
    scheduler.advance(1000);
    assert.deepEqual(finals, ['我想问一下']);
  });

  it('PTT released during initial handshake waits for setupComplete, flushes prebuffered audio in order, then sends audioStreamEnd', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const finals: string[] = [];

    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      {
        onPartialTranscript: () => {},
        onFinalTranscript: (t) => finals.push(t),
        onFallbackToSystem: () => {},
      },
    );
    ctrl.start({ credentials: TEST_CREDS, pushToTalk: true, initiallyPaused: false });
    await flushMicrotasks();

    const sock = connector.sockets[0];
    assert.equal(sock.sent.length, 1, 'only setup sent before setupComplete');

    // User speaks and releases PTT BEFORE setupComplete arrives
    ctrl.pushAudioPcm(makePcmChunk(80, 0.25));
    ctrl.pushAudioPcm(makePcmChunk(80, 0.35));
    ctrl.commitNow();
    assert.equal(ctrl.resumeListening(), false, 'a second press must not reopen PCM while the first press is finalizing');
    assert.equal(sock.sent.length, 1, 'must NOT send audioStreamEnd before setupComplete');

    // Now setupComplete arrives -> must flush both audio chunks BEFORE audioStreamEnd!
    sock.callbacks.onMessage('{"setupComplete":{}}');
    assert.equal(sock.sent.length, 4, 'setup + 2 audio chunks + audioStreamEnd');
    assert.ok(sock.sent[1].includes('"audio"'));
    assert.ok(sock.sent[2].includes('"audio"'));
    assert.ok(sock.sent[3].includes('"audioStreamEnd":true'));

    // Server returns finalized transcript -> commits once
    sock.callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '按住说话的完整内容' }, turnComplete: true },
    }));
    assert.deepEqual(finals, ['按住说话的完整内容']);
    assert.equal(ctrl.resumeListening(), true);
  });

  it('PTT accumulates multiple server final segments across pauses until commitNow()', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const finals: string[] = [];

    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      {
        onPartialTranscript: () => {},
        onFinalTranscript: (t) => finals.push(t),
        onFallbackToSystem: () => {},
      },
    );
    ctrl.start({ credentials: TEST_CREDS, pushToTalk: true, initiallyPaused: false });
    await flushMicrotasks();
    const sock = connector.sockets[0];
    sock.callbacks.onMessage('{"setupComplete":{}}');

    sock.callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '第一段话，' } },
    }));
    scheduler.advance(2000);
    assert.equal(finals.length, 0, 'PTT must not auto-commit mid-hold');

    sock.callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '第二段话。' } },
    }));
    scheduler.advance(2000);
    assert.equal(finals.length, 0);

    ctrl.commitNow();
    sock.callbacks.onMessage(JSON.stringify({
      serverContent: { turnComplete: true },
    }));
    assert.deepEqual(finals, ['第一段话，第二段话。']);
  });

  it('gates TTS speaking audio and preserves 300ms barge-in prebuffer before stopping TTS', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    let bargeInCount: number = 0;

    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      {
        onPartialTranscript: () => {},
        onFinalTranscript: () => {},
        onAutoBargeIn: () => {
          bargeInCount++;
          // Simulate host stopping TTS & calling setAgentSpeaking(false, false) synchronously
          ctrl.setAgentSpeaking(false, false);
        },
        onFallbackToSystem: () => {},
      },
    );
    ctrl.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    const sock = connector.sockets[0];
    sock.callbacks.onMessage('{"setupComplete":{}}');

    // Case 1: speaking with allowAutoBargeIn = false -> zero frames sent
    ctrl.setAgentSpeaking(true, false);
    ctrl.pushAudioPcm(makePcmChunk(100, 0.5));
    ctrl.pushAudioPcm(makePcmChunk(100, 0.5));
    ctrl.pushAudioPcm(makePcmChunk(100, 0.5));
    assert.equal(sock.sent.length, 1, 'no PCM sent when auto barge-in disallowed');
    assert.equal(bargeInCount, 0);

    // Case 2: speaking with allowAutoBargeIn = true -> 0 frames sent during first 160ms,
    // then 300ms prebuffer flushed immediately once sustained speech reaches >= 220ms
    ctrl.pauseListening(); // Host previously entered thinking and paused upstream PCM.
    ctrl.setAgentSpeaking(true, true);
    ctrl.pushAudioPcm(makePcmChunk(80, 0.002)); // leading context in 300ms ring
    ctrl.pushAudioPcm(makePcmChunk(80, 0.3));   // 80ms loud
    ctrl.pushAudioPcm(makePcmChunk(80, 0.3));   // 160ms loud (< 220ms)
    assert.equal(bargeInCount, 0);
    assert.equal(sock.sent.length, 1, 'must not stream to WS before barge-in threshold');

    ctrl.pushAudioPcm(makePcmChunk(80, 0.3));   // 240ms loud (>= 220ms -> triggers!)
    assert.equal(bargeInCount, 1);
    const audioFramesSent = sock.sent.filter((s) => s.includes('"audio"'));
    assert.ok(audioFramesSent.length >= 2, 'must flush saved 300ms prebuffer right after barge-in');
    const audioBytes = audioFramesSent.reduce((total, frame) => {
      return total + Buffer.from(JSON.parse(frame).realtimeInput.audio.data, 'base64').length;
    }, 0);
    assert.equal(audioBytes, GEMINI_TRANSCRIBE_BARGE_IN_PREBUFFER_MAX_BYTES);
  });

  it('keeps the PTT tail when a previous segment completes and ignores transcripts while paused', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const finals: string[] = [];
    const partials: string[] = [];
    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      { onPartialTranscript: (t) => partials.push(t), onFinalTranscript: (t) => finals.push(t), onFallbackToSystem: () => {} },
    );
    ctrl.start({ credentials: TEST_CREDS, pushToTalk: true });
    await flushMicrotasks();
    const sock = connector.sockets[0];
    sock.callbacks.onMessage('{"setupComplete":{}}');
    sock.callbacks.onMessage('{"serverContent":{"inputTranscription":{"text":"第一段，"}}}');
    ctrl.pushAudioPcm(makePcmChunk(80, 0.3));
    sock.callbacks.onMessage('{"serverContent":{"interimInputTranscription":{"text":"还有第二段"}}}');
    ctrl.commitNow();
    sock.callbacks.onMessage('{"serverContent":{"turnComplete":true}}');
    assert.deepEqual(finals, []);
    sock.callbacks.onMessage('{"serverContent":{"inputTranscription":{"text":"还有第二段。"}}}');
    assert.deepEqual(finals, ['第一段，还有第二段。']);

    const partialCount = partials.length;
    sock.callbacks.onMessage('{"serverContent":{"inputTranscription":{"text":"迟到的回包"}}}');
    assert.equal(partials.length, partialCount);
    ctrl.resumeListening();
    sock.callbacks.onMessage('{"serverContent":{"inputTranscription":{"text":"下一句话"}}}');
    ctrl.commitNow();
    sock.callbacks.onMessage('{"serverContent":{"turnComplete":true}}');
    assert.deepEqual(finals, ['第一段，还有第二段。', '下一句话']);
  });

  it('retries a timed-out setup with the documented schedule, then falls back', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const fallbacks: string[] = [];
    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      { onPartialTranscript: () => {}, onFinalTranscript: () => {}, onFallbackToSystem: (reason) => fallbacks.push(reason) },
    );
    ctrl.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    for (const [index, delay] of [1000, 2500, 5000].entries()) {
      scheduler.advance(10000 + delay - 1);
      assert.equal(connector.sockets.length, index + 1);
      assert.ok(connector.sockets[index].closed);
      scheduler.advance(1);
      await flushMicrotasks();
      assert.equal(connector.sockets.length, index + 2);
    }
    scheduler.advance(10000);
    assert.deepEqual(fallbacks, [GEMINI_TRANSCRIBE_NETWORK_FALLBACK_NOTICE]);
  });

  it('falls back if the single 429 recovery attempt times out', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const fallbacks: string[] = [];
    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      { onPartialTranscript: () => {}, onFinalTranscript: () => {}, onFallbackToSystem: (reason) => fallbacks.push(reason) },
    );
    ctrl.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    connector.sockets[0].callbacks.onMessage('{"setupComplete":{}}');
    connector.sockets[0].callbacks.onMessage('{"error":{"code":429}}');
    scheduler.advance(1500);
    await flushMicrotasks();
    scheduler.advance(10000);
    assert.deepEqual(fallbacks, [GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE]);
    scheduler.advance(10000);
    assert.equal(connector.sockets.length, 2);
  });

  it('preserves same-frame final transcript on goAway, rolls over silently without swallowing audio, and ignores stale socket callbacks', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const finals: string[] = [];
    const rollovers: boolean[] = [];
    const fallbacks: string[] = [];

    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      {
        onPartialTranscript: () => {},
        onFinalTranscript: (t) => finals.push(t),
        onSessionRolledOver: (usedHandle) => rollovers.push(usedHandle),
        onFallbackToSystem: (r) => fallbacks.push(r),
      },
    );
    ctrl.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    const sock1 = connector.sockets[0];
    sock1.callbacks.onMessage('{"setupComplete":{}}');

    // Same frame carries inputTranscription + sessionResumptionUpdate + goAway
    sock1.callbacks.onMessage(JSON.stringify({
      goAway: { timeLeft: '20s' },
      sessionResumptionUpdate: { newHandle: 'resume_h1', resumable: true },
      serverContent: { inputTranscription: { text: '换链前最后一句' } },
    }));
    // Wait for 550ms merge -> commits transcript FIRST, then triggers rollover!
    scheduler.advance(550);
    await flushMicrotasks();
    assert.deepEqual(finals, ['换链前最后一句']);
    assert.equal(connector.sockets.length, 2, 'must start rollover socket after committing');

    const sock2 = connector.sockets[1];
    assert.ok(sock2.sent[0].includes('"handle":"resume_h1"'));

    // User starts speaking WHILE rollover socket is still handshaking -> buffered, NOT dropped!
    ctrl.pushAudioPcm(makePcmChunk(80, 0.3));
    assert.equal(sock2.sent.length, 1, 'audio buffered until sock2 setupComplete');

    // Stale sock1 closes during rollover -> MUST NOT disrupt sock2 or trigger fallback!
    sock1.callbacks.onClose('1006 going away');

    // sock2 completes handshake -> flushes leading audio onto sock2!
    sock2.callbacks.onMessage('{"setupComplete":{}}');
    assert.deepEqual(rollovers, [true]);
    assert.equal(sock2.sent.length, 2, 'setup + flushed leading audio chunk');
    assert.ok(sock2.sent[1].includes('"audio"'));
    assert.equal(fallbacks.length, 0);

    // Late message or close on sock1 after swap -> strictly ignored
    sock1.callbacks.onMessage(JSON.stringify({
      serverContent: { inputTranscription: { text: '幽灵回包' } },
    }));
    sock1.callbacks.onClose('late close');
    assert.deepEqual(finals, ['换链前最后一句']);
    assert.equal(fallbacks.length, 0);
  });

  it('silently rolls over after 9m20s and automatically retries without handle if resumption handshake fails', async () => {
    const scheduler = new FakeTimerScheduler();
    const connector = new MockWebSocketConnector();
    const rollovers: boolean[] = [];
    const fallbacks: string[] = [];

    const ctrl = new GeminiTranscribeSessionController(
      { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
      {
        onPartialTranscript: () => {},
        onFinalTranscript: () => {},
        onSessionRolledOver: (usedHandle) => rollovers.push(usedHandle),
        onFallbackToSystem: (r) => fallbacks.push(r),
      },
    );
    ctrl.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    const sock1 = connector.sockets[0];
    sock1.callbacks.onMessage('{"setupComplete":{}}');
    sock1.callbacks.onMessage(JSON.stringify({
      sessionResumptionUpdate: { newHandle: 'stale_handle', resumable: true },
    }));

    // Advance 9m20s (560,000ms) while idle -> initiates rollover with stale_handle
    scheduler.advance(560000);
    await flushMicrotasks();
    assert.equal(connector.sockets.length, 2);
    const sock2 = connector.sockets[1];
    assert.ok(sock2.sent[0].includes('"handle":"stale_handle"'));

    // Resumption handshake fails -> must automatically retry fresh WITHOUT handle!
    sock1.callbacks.onMessage('{"error":{"code":401,"message":"stale socket"}}');
    assert.deepEqual(fallbacks, [], 'old socket messages cannot abort an in-flight replacement');
    sock2.callbacks.onMessage('{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"invalid handle"}}');
    await flushMicrotasks();
    assert.equal(connector.sockets.length, 3);
    const sock3 = connector.sockets[2];
    assert.ok(!sock3.sent[0].includes('stale_handle'), 'fallback retry must omit stale handle');
    sock3.callbacks.onMessage('{"setupComplete":{}}');
    assert.deepEqual(rollovers, [false]);
    assert.equal(fallbacks.length, 0);
  });

  it('classifies errors accurately, falls back immediately on 401/404/first-connect 429, and caps in-call 429 to 1 retry', async () => {
    assert.equal(classifyGeminiTranscribeError(401, null, 'Unauthorized').userMessage, GEMINI_TRANSCRIBE_AUTH_ERROR_NOTICE);
    assert.equal(classifyGeminiTranscribeError(1008, null, 'policy').userMessage, GEMINI_TRANSCRIBE_AUTH_ERROR_NOTICE);
    assert.equal(classifyGeminiTranscribeError(404, null, 'Not Found').userMessage, GEMINI_TRANSCRIBE_UNSUPPORTED_NOTICE);
    assert.equal(classifyGeminiTranscribeError(400, 'INVALID_ARGUMENT', 'bad field').userMessage, GEMINI_TRANSCRIBE_UNSUPPORTED_NOTICE);
    assert.equal(classifyGeminiTranscribeError(429, 'RESOURCE_EXHAUSTED', 'quota').userMessage, GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE);
    assert.equal(classifyGeminiTranscribeError(null, null, 'network down').userMessage, GEMINI_TRANSCRIBE_NETWORK_FALLBACK_NOTICE);

    // 1. Missing key -> immediate fallback
    const missingFallbacks: string[] = [];
    const ctrlMissing = new GeminiTranscribeSessionController(
      { webSocketConnector: new MockWebSocketConnector() },
      { onPartialTranscript: () => {}, onFinalTranscript: () => {}, onFallbackToSystem: (r) => missingFallbacks.push(r) },
    );
    ctrlMissing.start({ credentials: { apiKey: '  ', baseUrl: '', providerId: '', providerName: '' } });
    assert.deepEqual(missingFallbacks, [GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE]);

    // 2. First-connect 429 -> immediate fallback (0 retries)
    const sched1 = new FakeTimerScheduler();
    const conn1 = new MockWebSocketConnector();
    conn1.nextConnectError = new CodexRealtimeWebSocketConnectError(429, 'HTTP 429 Too Many Requests');
    const fb1: string[] = [];
    const ctrl1 = new GeminiTranscribeSessionController(
      { webSocketConnector: conn1, scheduleTimer: sched1.schedule },
      { onPartialTranscript: () => {}, onFinalTranscript: () => {}, onFallbackToSystem: (r) => fb1.push(r) },
    );
    ctrl1.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    assert.deepEqual(fb1, [GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE]);

    // 3. In-call 429 -> retries AT MOST ONCE, then falls back (never infinite)
    const sched2 = new FakeTimerScheduler();
    const conn2 = new MockWebSocketConnector();
    const fb2: string[] = [];
    const ctrl2 = new GeminiTranscribeSessionController(
      { webSocketConnector: conn2, scheduleTimer: sched2.schedule, rateLimitRetryDelayMs: 1500 },
      { onPartialTranscript: () => {}, onFinalTranscript: () => {}, onFallbackToSystem: (r) => fb2.push(r) },
    );
    ctrl2.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    conn2.sockets[0].callbacks.onMessage('{"setupComplete":{}}');

    // First in-call 429 -> schedules 1 retry
    conn2.sockets[0].callbacks.onMessage(JSON.stringify({ error: { code: 429, status: 'RESOURCE_EXHAUSTED', message: 'busy' } }));
    assert.equal(fb2.length, 0);
    sched2.advance(1500);
    await flushMicrotasks();
    assert.equal(conn2.sockets.length, 2);

    // A healthy setup and transcript still do not reset the call-wide retry budget.
    conn2.sockets[1].callbacks.onMessage('{"setupComplete":{}}');
    conn2.sockets[1].callbacks.onMessage('{"serverContent":{"interimInputTranscription":{"text":"测试"}}}');
    conn2.sockets[1].callbacks.onMessage(JSON.stringify({ error: { code: 429, status: 'RESOURCE_EXHAUSTED', message: 'still busy' } }));
    assert.deepEqual(fb2, [GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE]);
    sched2.advance(10000);
    assert.equal(conn2.sockets.length, 2);

    // 4. Transient disconnect -> 3 exponential backoff retries (1000 -> 2500 -> 5000), then fallback
    const sched3 = new FakeTimerScheduler();
    const conn3 = new MockWebSocketConnector();
    conn3.connectErrorQueue = [
      null, // initial connect succeeds
      new Error('offline 1'),
      new Error('offline 2'),
      new Error('offline 3'),
    ];
    const fb3: string[] = [];
    const ctrl3 = new GeminiTranscribeSessionController(
      { webSocketConnector: conn3, scheduleTimer: sched3.schedule },
      { onPartialTranscript: () => {}, onFinalTranscript: () => {}, onFallbackToSystem: (r) => fb3.push(r) },
    );
    ctrl3.start({ credentials: TEST_CREDS });
    await flushMicrotasks();
    conn3.sockets[0].callbacks.onMessage('{"setupComplete":{}}');
    conn3.sockets[0].callbacks.onClose('code=1006');
    sched3.advance(1000);
    await flushMicrotasks();
    assert.equal(fb3.length, 0);
    sched3.advance(2500);
    await flushMicrotasks();
    assert.equal(fb3.length, 0);
    sched3.advance(5000);
    await flushMicrotasks();
    assert.deepEqual(fb3, [GEMINI_TRANSCRIBE_NETWORK_FALLBACK_NOTICE]);
  });

  it('persists VoiceSettings.asrMode with default system and backward-compatible parsing', () => {
    assert.deepEqual(VOICE_ASR_MODES, ['system', 'gemini_transcribe_live']);
    assert.equal(DEFAULT_VOICE_ASR_MODE, 'system');
    assert.equal(voiceAsrModeTitle('system'), '系统识别');
    assert.equal(voiceAsrModeTitle('gemini_transcribe_live'), 'Gemini Transcribe Live 1');
    assert.equal(voiceAsrModeSubtitle('system'), '本机实时识别，默认');
    assert.equal(voiceAsrModeSubtitle('gemini_transcribe_live'), '高精度多语种流式识别');

    // Legacy KV JSON without asrMode -> defaults safely to 'system'
    const legacy = parseVoiceSettings(JSON.stringify({
      activeTtsProfileId: 'system',
      systemSpeechSpeed: 1.0,
      profiles: [],
      callEngineMode: 'cascaded',
      callInterruptMode: 'auto',
      showLiveTranscriptInCall: true,
    }));
    assert.equal(legacy.asrMode, 'system');

    // Unknown asrMode -> defaults safely to 'system'
    const unknown = parseVoiceSettings(JSON.stringify({ asrMode: 'unknown_engine' }));
    assert.equal(unknown.asrMode, 'system');

    // Roundtrip & preservation across helper mutations
    const enabled = makeVoiceSettings({ asrMode: 'gemini_transcribe_live' });
    const roundtripped = parseVoiceSettings(serializeVoiceSettings(enabled));
    assert.equal(roundtripped.asrMode, 'gemini_transcribe_live');

    const faster = updateActiveSpeechSpeed(roundtripped, 1.25);
    assert.equal(faster.asrMode, 'gemini_transcribe_live');

    const withProf = upsertVoiceTtsProfile(faster, makeTtsProfile('minimax', 'mm_1', 'MM'), true);
    assert.equal(withProf.asrMode, 'gemini_transcribe_live');

    const deleted = deleteVoiceTtsProfile(withProf, 'mm_1');
    assert.equal(deleted.asrMode, 'gemini_transcribe_live');

    // Sanity check PCM RMS & ring buffer cap
    assert.ok(computePcm16Rms(makePcmChunk(40, 0.5)) > 0.45);
    assert.equal(computePcm16Rms(makePcmChunk(40, 0)), 0);
    const ring = new PcmByteRingBuffer(GEMINI_TRANSCRIBE_BARGE_IN_PREBUFFER_MAX_BYTES);
    ring.push(new Uint8Array(6000));
    ring.push(new Uint8Array(6000));
    assert.equal(ring.totalBytes(), GEMINI_TRANSCRIBE_BARGE_IN_PREBUFFER_MAX_BYTES);
  });
});

it('honors the floor in both timers and retains interim text across empty updates and PTT', async () => {
  const scheduler = new FakeTimerScheduler();
  const connector = new MockWebSocketConnector();
  const finals: string[] = [];
  const ctrl = new GeminiTranscribeSessionController(
    { webSocketConnector: connector, scheduleTimer: scheduler.schedule },
    { onPartialTranscript: () => {}, onFinalTranscript: t => finals.push(t), onFallbackToSystem: assert.fail },
  );
  ctrl.start({ credentials: TEST_CREDS });
  await flushMicrotasks();
  const socket = connector.sockets[0];
  const send = (content: object) => socket.callbacks.onMessage(JSON.stringify({ serverContent: content }));
  socket.callbacks.onMessage('{"setupComplete":{}}');
  ctrl.setEndpointSilenceFloor(2400);
  send({ inputTranscription: { text: '第一段' } });
  scheduler.advance(2399);
  assert.equal(finals.length, 0);
  scheduler.advance(1);
  assert.deepEqual(finals, ['第一段']);
  send({ interimInputTranscription: { text: '第二段' } });
  ctrl.setEndpointSilenceFloor(3200);
  send({ interimInputTranscription: { text: ' ' } });
  scheduler.advance(3199);
  assert.ok(!socket.sent.some(s => s.includes('audioStreamEnd')));
  scheduler.advance(1);
  assert.ok(socket.sent.some(s => s.includes('audioStreamEnd')));
  send({ inputTranscription: { text: '第二段' } });
  send({ inputTranscription: { text: '尚未提交' } });
  ctrl.setPushToTalkMode(true);
  scheduler.advance(5000);
  assert.deepEqual(finals, ['第一段', '第二段']);
  ctrl.teardown();
});
