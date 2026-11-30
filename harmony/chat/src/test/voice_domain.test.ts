import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

import {
  CODE_BLOCK_SPOKEN_CUE,
  TABLE_SPOKEN_CUE,
  LINK_SPOKEN_CUE,
  normalizeForSpeech,
  StreamingSentenceChunker,
} from '../main/ets/voice/speech_text_normalizer.ts';

import {
  SYSTEM_TTS_PROFILE_ID,
  CODEX_VOICE_AUTH_SLOT_ID,
  makeVoiceSettings,
  makeTtsProfile,
  resolveActiveTtsProfile,
  upsertVoiceTtsProfile,
  deleteVoiceTtsProfile,
  loadVoiceSettings,
  saveVoiceSettings,
} from '../main/ets/voice/voice_settings.ts';

import {
  buildOpenAISpeechEndpoint,
  buildMiniMaxEndpoint,
  buildDashScopeSpeechEndpoint,
  buildCloudTtsRequest,
  decodeMiniMaxT2AResponse,
  extractDashScopeAudioUrl,
} from '../main/ets/voice/cloud_tts_protocol.ts';

import {
  VOICE_REGULAR_SILENCE_MS,
  VOICE_INCOMPLETE_CLAUSE_SILENCE_MS,
  recommendedEndpointSilenceMs,
  shouldTriggerAutomaticBargeIn,
  isLightweightBackchannel,
  isExplicitStopCommand,
  classifySpokenDirective,
  VoiceCallStateMachine,
  VoiceCallPromptRegistry,
  formatCallDuration,
  formatCallTimelineSummary,
} from '../main/ets/voice/voice_call_state.ts';

import {
  CODEX_REALTIME_DEFAULT_MODEL,
  CODEX_REALTIME_ALPHA_VALUE,
  CODEX_REALTIME_ORIGINATOR,
  CODEX_REALTIME_SIDEBAND_404_RETRY_DELAYS_MS,
  CodexRealtimeError,
  CodexRealtimeWebSocketConnectError,
  CodexRealtimeSignalingClient,
  codexUtf8ByteLength,
  chunkUtf8Safe,
  makeCodexRealtimeCreateCallUrl,
  buildCodexRealtimeAuthHeaders,
  buildCodexRealtimeCreateCallRequest,
  decodeAnswerSDP,
  extractCallIdFromLocation,
  makeCodexRealtimeSidebandUrl,
  parseCodexRealtimeServerEvent,
  makeDelegationContextAppendPayloads,
  makeSessionContextAppendPayloads,
  makeSessionClosePayload,
  buildCodexRealtimeInitialItems,
} from '../main/ets/voice/codex_realtime_protocol.ts';
import type {
  CodexRealtimeCredentials,
  CodexRealtimeServerEvent,
  CodexRealtimeWebSocketCallbacks,
  CodexRealtimeWebSocketConnection,
  CodexRealtimeSidebandRequestSpec,
  CodexRealtimeCreateCallRequestSpec,
  CodexRealtimeHttpResponse,
} from '../main/ets/voice/codex_realtime_protocol.ts';

import type { KeyValueStore } from '../main/ets/chat/kv_store.ts';
import type { UIMessage } from '../main/ets/chat/message.ts';

const makeMemoryKv = (): KeyValueStore => {
  const map: Map<string, string> = new Map<string, string>();
  return {
    get: async (key: string): Promise<string | null> => map.get(key) ?? null,
    put: async (key: string, value: string): Promise<void> => { map.set(key, value); },
    delete: async (key: string): Promise<void> => { map.delete(key); },
    keys: async (): Promise<string[]> => Array.from(map.keys()),
  };
};

const makeTextMsg = (role: 'user' | 'assistant', text: string): UIMessage => ({
  id: `msg_${role}`,
  role: role,
  parts: [{ type: 'text', text: text }],
  annotations: [],
  createdAt: '2026-12-01T00:00:00.000Z',
  modelId: null,
  usage: null,
  streamState: 'idle',
  metadata: null,
  originRef: null,
  replyTo: null,
  reactions: null,
});

describe('SpeechTextNormalizer & StreamingSentenceChunker', () => {
  it('strips markdown, code blocks, tables, long URLs, split markers, and emoji', () => {
    const raw = [
      '## 核心结论 🚀',
      '<amber-split/>',
      '请查看 [官网文档](https://example.com/docs/very/long/path/reference) 和 https://example.com/a/very/long/url/that/exceeds/limit',
      '短域名：https://www.openai.com',
      '```ts',
      'const x = 1;',
      '```',
      '| 名称 | 值 |',
      '| --- | --- |',
      '| A | 1 |',
      '最后记住 **重点内容** 和 `inlineCode`。',
    ].join('\n');

    const normalized = normalizeForSpeech(raw);
    assert.ok(!normalized.includes('##'));
    assert.ok(!normalized.includes('🚀'));
    assert.ok(!normalized.includes('<amber-split/>'));
    assert.ok(!normalized.includes('const x = 1'));
    assert.ok(!normalized.includes('**'));
    assert.ok(!normalized.includes('`'));
    assert.ok(normalized.includes('官网文档'));
    assert.ok(normalized.includes('openai.com'));
    assert.ok(normalized.includes(LINK_SPOKEN_CUE));
    assert.ok(normalized.includes(CODE_BLOCK_SPOKEN_CUE));
    assert.ok(normalized.includes(TABLE_SPOKEN_CUE));
    assert.ok(normalized.includes('重点内容'));
    assert.ok(normalized.includes('inlineCode'));
  });

  it('fast-starts first chunk on sentence/clause boundary and guards open code fences', () => {
    const chunker = new StreamingSentenceChunker();
    assert.deepEqual(chunker.append('你好。'), []); // < 6 chars
    const first = chunker.append('欢迎回来！');
    assert.equal(first.length, 1);
    assert.equal(first[0], '你好。欢迎回来！');

    const codeStart = chunker.append('先给你一段代码：\n```python\nprint(1)');
    assert.ok(codeStart.includes(CODE_BLOCK_SPOKEN_CUE));
    assert.deepEqual(chunker.append('\nprint(2)\n```\n好了，代码写完啦。'), []);
    const tail = chunker.finish();
    assert.equal(tail.length, 1);
    assert.ok(tail[0].includes('代码写完啦'));
    assert.ok(!tail[0].includes('print('));
  });

  it('holds incomplete <amber-split suffix until completed', () => {
    const chunker = new StreamingSentenceChunker();
    assert.deepEqual(chunker.append('这是一句完整的话。<amber-sp'), []);
    const emitted = chunker.append('lit/>');
    assert.equal(emitted.length, 1);
    assert.equal(emitted[0], '这是一句完整的话。');
  });
});

describe('VoiceSettings & CloudTTSProtocol', () => {
  it('persists voice settings and manages active profiles cleanly without raw keys', async () => {
    const kv = makeMemoryKv();
    await kv.put('tts_speed', '1.25');
    const migrated = await loadVoiceSettings(kv);
    assert.equal(migrated.systemSpeechSpeed, 1.25);
    assert.equal(resolveActiveTtsProfile(migrated).id, SYSTEM_TTS_PROFILE_ID);

    const minimax = makeTtsProfile('minimax', 'p_minimax', 'MiniMax 主力');
    minimax.groupId = 'g123';
    const withProfile = upsertVoiceTtsProfile(migrated, minimax, true);
    await saveVoiceSettings(kv, withProfile);

    const reloaded = await loadVoiceSettings(kv);
    assert.equal(reloaded.activeTtsProfileId, 'p_minimax');
    assert.equal(resolveActiveTtsProfile(reloaded).groupId, 'g123');
    assert.equal(CODEX_VOICE_AUTH_SLOT_ID, '__amber_codex_voice__');

    const removed = deleteVoiceTtsProfile(reloaded, 'p_minimax');
    assert.equal(removed.activeTtsProfileId, SYSTEM_TTS_PROFILE_ID);
    assert.equal(removed.profiles.length, 0);
  });

  it('builds OpenAI, MiniMax, and DashScope CosyVoice requests and decodes responses', () => {
    assert.equal(buildOpenAISpeechEndpoint('https://api.openai.com'), 'https://api.openai.com/v1/audio/speech');
    assert.equal(
      buildMiniMaxEndpoint('https://api.minimaxi.com', 'grp_9'),
      'https://api.minimaxi.com/v1/t2a_v2?GroupId=grp_9',
    );
    assert.equal(
      buildDashScopeSpeechEndpoint('https://dashscope.aliyuncs.com/compatible-mode/v1'),
      'https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer',
    );

    const oaiProfile = makeTtsProfile('openai_compatible', 'p1');
    oaiProfile.instructions = '温柔自然';
    const oaiReq = buildCloudTtsRequest('你好', oaiProfile, 'sk-test', 'https://api.openai.com/v1');
    assert.equal(oaiReq.responseMode, 'binary');
    const oaiBody = JSON.parse(oaiReq.bodyJson) as Record<string, Object>;
    assert.equal(oaiBody['instructions'], '温柔自然');

    const minimaxBytes = decodeMiniMaxT2AResponse(
      JSON.stringify({ base_resp: { status_code: 0 }, data: { audio: '49443303' } }),
    );
    assert.deepEqual(Array.from(minimaxBytes), [0x49, 0x44, 0x33, 0x03]);

    const dashUrl = extractDashScopeAudioUrl(
      JSON.stringify({ output: { audio: { url: 'http://dashscope-result.oss-cn-beijing.aliyuncs.com/a.mp3' } } }),
    );
    assert.equal(dashUrl, 'https://dashscope-result.oss-cn-beijing.aliyuncs.com/a.mp3');
  });
});

describe('VoiceCallStateMachine, Endpointing & Barge-In Policy', () => {
  it('distinguishes explicit stop commands from lightweight backchannels and utterances', () => {
    assert.equal(isExplicitStopCommand('停'), true);
    assert.equal(isExplicitStopCommand('别说了！'), true);
    assert.equal(isExplicitStopCommand('先别发了'), true);
    assert.equal(classifySpokenDirective('停一下'), 'stop');

    assert.equal(isLightweightBackchannel('嗯'), true);
    assert.equal(isLightweightBackchannel('好的。'), true);
    assert.equal(isLightweightBackchannel('ok'), true);
    assert.equal(classifySpokenDirective('嗯嗯'), 'backchannel');

    assert.equal(classifySpokenDirective('帮我查一下明天上海天气'), 'utterance');

    assert.equal(shouldTriggerAutomaticBargeIn('auto', 'speaker'), true);
    assert.equal(shouldTriggerAutomaticBargeIn('headphones_only', 'speaker'), false);
    assert.equal(shouldTriggerAutomaticBargeIn('headphones_only', 'bluetooth'), true);
    assert.equal(shouldTriggerAutomaticBargeIn('push_to_talk', 'bluetooth'), false);
  });

  it('adapts semantic endpointing silence for incomplete clauses', () => {
    assert.equal(recommendedEndpointSilenceMs('明天天气怎么样'), VOICE_REGULAR_SILENCE_MS);
    assert.equal(recommendedEndpointSilenceMs('我想问一下'), VOICE_INCOMPLETE_CLAUSE_SILENCE_MS);
    assert.equal(recommendedEndpointSilenceMs('帮我看下这个，'), VOICE_INCOMPLETE_CLAUSE_SILENCE_MS);
    assert.equal(recommendedEndpointSilenceMs('well'), VOICE_INCOMPLETE_CLAUSE_SILENCE_MS);
  });

  it('transitions cleanly through all call phases and tracks prompt registry', () => {
    const sm = new VoiceCallStateMachine('cascaded');
    assert.equal(sm.beginConnect('cascaded').phase, 'connecting');
    assert.equal(sm.markConnected().phase, 'listening');
    assert.equal(sm.onUserSpeechPartial('查一下日程').phase, 'hearing');
    assert.equal(sm.onUserTurnSubmitted('查一下日程').phase, 'thinking');
    assert.equal(sm.onAssistantActing('正在读取日历…').phase, 'acting');
    assert.equal(sm.onAssistantSpeakingStarted().phase, 'speaking');
    assert.equal(sm.onAssistantSpeakingDelta('明天上午十点有评审会。').assistantTranscript, '明天上午十点有评审会。');
    assert.equal(sm.onInterrupted('已打断').phase, 'interrupted');
    assert.equal(sm.settleInterruptedToListening().phase, 'listening');
    assert.equal(sm.tickSecond().durationSeconds, 1);
    assert.equal(formatCallDuration(65), '01:05');
    assert.equal(formatCallTimelineSummary(65), '📞 语音通话 · 01:05');
    assert.equal(sm.onFailed('网络断开').phase, 'failed');
    assert.equal(sm.endCall().phase, 'ended');

    const reg = new VoiceCallPromptRegistry();
    reg.activate('Conv-1');
    assert.equal(reg.isActiveFor('conv-1'), true);
    reg.deactivate('CONV-1');
    assert.equal(reg.isActiveFor('conv-1'), false);
  });
});

describe('Codex Realtime v3 Protocol & Signaling Client', () => {
  const sampleCreds: CodexRealtimeCredentials = {
    accessToken: 'tok_secret_123',
    accountId: 'acct_456',
    providerId: CODEX_VOICE_AUTH_SLOT_ID,
  };

  it('builds Step 1 URL, mandatory headers, and Frameless Bidi request body without session.audio', () => {
    const url = makeCodexRealtimeCreateCallUrl();
    assert.equal(url, 'https://chatgpt.com/backend-api/codex/realtime/calls?intent=quicksilver&architecture=avas');

    const reqNoItems = buildCodexRealtimeCreateCallRequest({
      offerSDP: 'v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\n',
      instructions: '你好',
      initialItems: [],
      credentials: sampleCreds,
      sessionId: 'sess-001',
    });

    assert.equal(reqNoItems.headers['Authorization'], 'Bearer tok_secret_123');
    assert.equal(reqNoItems.headers['ChatGPT-Account-Id'], 'acct_456');
    assert.equal(reqNoItems.headers['OpenAI-Alpha'], CODEX_REALTIME_ALPHA_VALUE);
    assert.equal(reqNoItems.headers['originator'], CODEX_REALTIME_ORIGINATOR);
    assert.equal(reqNoItems.headers['x-session-id'], 'sess-001');
    assert.equal(reqNoItems.headers['session-id'], 'sess-001');

    const parsed = JSON.parse(reqNoItems.bodyJson) as Record<string, Object>;
    const session = parsed['session'] as Record<string, Object>;
    assert.equal(session['model'], CODEX_REALTIME_DEFAULT_MODEL);
    assert.equal('audio' in session, false);
    assert.equal('initial_items' in session, false);
    assert.deepEqual(session['delegation'], { type: 'client', ack_filler: true });

    // Non-empty initial_items serialized properly
    const initialItems = buildCodexRealtimeInitialItems([
      makeTextMsg('user', 'hi'),
      makeTextMsg('assistant', 'hello<amber-split/>world'),
    ]);
    const reqWithItems = buildCodexRealtimeCreateCallRequest({
      offerSDP: 'v=0\r\n',
      instructions: '你好',
      initialItems: initialItems,
      credentials: sampleCreds,
      sessionId: 'sess-002',
    });
    const parsedWithItems = JSON.parse(reqWithItems.bodyJson) as Record<string, Object>;
    const sessionWithItems = parsedWithItems['session'] as Record<string, Object>;
    assert.ok(Array.isArray(sessionWithItems['initial_items']));
    assert.equal((sessionWithItems['initial_items'] as Object[]).length, 2);

    // Rejects missing ChatGPT-Account-Id
    assert.throws(() => buildCodexRealtimeAuthHeaders(
      { accessToken: 'tok', accountId: '   ', providerId: 'p' }, 'sid'),
      (e: Error) => e instanceof CodexRealtimeError && e.code === 'missing_account_id',
    );
  });

  it('decodes raw, JSON object, and JSON string Answer SDP with strict RFC 4566 CRLF', () => {
    const rawSdp = '\uFEFF\nv=0\no=- 1 2 IN IP4 127.0.0.1\ns=-\nt=0 0\n\n';
    assert.equal(decodeAnswerSDP(rawSdp), 'v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n');

    const jsonObj = JSON.stringify({ sdp: 'v=0\nm=audio 9 UDP/TLS/RTP/SAVPF 111' });
    assert.equal(decodeAnswerSDP(jsonObj), 'v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n');

    const nestedAnswer = JSON.stringify({ answer: { sdp: 'v=0\r\ns=nested' } });
    assert.equal(decodeAnswerSDP(nestedAnswer), 'v=0\r\ns=nested\r\n');

    const nestedData = JSON.stringify({ data: { sdp: 'v=0\rs=mac-cr' } });
    assert.equal(decodeAnswerSDP(nestedData), 'v=0\r\ns=mac-cr\r\n');

    const jsonString = JSON.stringify('v=0\ns=quoted');
    assert.equal(decodeAnswerSDP(jsonString), 'v=0\r\ns=quoted\r\n');

    assert.throws(() => decodeAnswerSDP('invalid sdp'), (e: Error) =>
      e instanceof CodexRealtimeError && e.code === 'invalid_answer_sdp');
    assert.throws(() => decodeAnswerSDP('{"sdp":"not-sdp"}'), (e: Error) =>
      e instanceof CodexRealtimeError && e.code === 'invalid_answer_sdp');
  });

  it('extracts call_id safely from Location header and blocks path traversal', () => {
    assert.equal(
      extractCallIdFromLocation('https://api.openai.com/v1/realtime/calls/rtc_abc123_XYZ?foo=1'),
      'rtc_abc123_XYZ',
    );
    assert.equal(
      extractCallIdFromLocation('/v1/live/123e4567-e89b-12d3-a456-426614174000'),
      '123e4567-e89b-12d3-a456-426614174000',
    );
    assert.equal(
      makeCodexRealtimeSidebandUrl('rtc_abc123'),
      'wss://api.openai.com/v1/live/rtc_abc123',
    );

    const badLocations: Array<string | null> = [
      null,
      '',
      'https://api.openai.com/v1/realtime/calls/../rtc_evil',
      'https://api.openai.com/v1/%2e%2e/rtc_evil',
      'https://api.openai.com/v1/rtc_a%2fb',
      'https://api.openai.com/v1/a\\rtc_evil',
      'https://api.openai.com/v1/calls/not_valid_id',
    ];
    for (const loc of badLocations) {
      assert.throws(() => extractCallIdFromLocation(loc), (e: Error) =>
        e instanceof CodexRealtimeError && e.code === 'invalid_location_header');
    }
  });

  it('parses all 7 Frameless Bidi server events', () => {
    const e1 = parseCodexRealtimeServerEvent('{"type":"session.started","session":{"id":"s1"}}');
    assert.deepEqual(e1, { type: 'session.started', sessionId: 's1' });

    const e2 = parseCodexRealtimeServerEvent('{"type":"session.updated","session_id":"s2"}');
    assert.deepEqual(e2, { type: 'session.updated', sessionId: 's2' });

    const e3 = parseCodexRealtimeServerEvent('{"type":"input_transcript.added","item":{"id":"u1","text":"帮我查天气"}}');
    assert.deepEqual(e3, { type: 'input_transcript.added', itemId: 'u1', text: '帮我查天气' });

    const e4 = parseCodexRealtimeServerEvent('{"type":"output_transcript.added","item_id":"a1","delta":"好的，我来查"}');
    assert.deepEqual(e4, { type: 'output_transcript.added', itemId: 'a1', text: '好的，我来查' });

    const e5 = parseCodexRealtimeServerEvent('{"type":"turn.done","turn":{"id":"t1","role":"assistant","transcript":"明天晴天"}}');
    assert.deepEqual(e5, { type: 'turn.done', role: 'assistant', transcript: '明天晴天', itemId: 't1' });

    const e6 = parseCodexRealtimeServerEvent(JSON.stringify({
      type: 'delegation.created',
      item: {
        id: 'del_42',
        type: 'delegation',
        target: 'client',
        content: [{ type: 'input_text', text: '查询上海明天天气' }],
      },
    }));
    assert.deepEqual(e6, {
      type: 'delegation.created',
      itemId: 'del_42',
      target: 'client',
      prompt: '查询上海明天天气',
    });

    const e7 = parseCodexRealtimeServerEvent('{"type":"error","error":{"code":"rate_limit","message":"请求过多"}}');
    assert.deepEqual(e7, { type: 'error', code: 'rate_limit', message: '请求过多' });

    // Non-client delegation ignored as unknown
    const nonClient = parseCodexRealtimeServerEvent('{"type":"delegation.created","item":{"id":"d1","target":"server","text":"x"}}');
    assert.deepEqual(nonClient, { type: 'unknown', rawType: 'delegation.created' });
  });

  it('chunks outbound context safely at <= 500 UTF-8 bytes on CJK and emoji boundaries', () => {
    const longChinese = '你好世界👨‍👩‍👧‍👦测试'.repeat(60);
    const chunks = chunkUtf8Safe(longChinese, 500);
    assert.ok(chunks.length > 1);
    assert.equal(chunks.join(''), longChinese);
    for (const c of chunks) {
      assert.ok(codexUtf8ByteLength(c) <= 500, `chunk exceeded 500 bytes: ${codexUtf8ByteLength(c)}`);
      assert.ok(c.length > 0);
    }

    const delPayloads = makeDelegationContextAppendPayloads('del_1', longChinese);
    assert.equal(delPayloads.length, chunks.length);
    const firstPayload = JSON.parse(delPayloads[0]) as Record<string, string>;
    assert.equal(firstPayload['type'], 'delegation.context_append');
    assert.equal(firstPayload['delegation_item_id'], 'del_1');

    const sessPayloads = makeSessionContextAppendPayloads('hello');
    assert.equal(sessPayloads.length, 1);
    assert.equal((JSON.parse(sessPayloads[0]) as Record<string, string>)['type'], 'session.context_append');
    assert.equal(makeSessionClosePayload(), '{"type":"session.close"}');
  });

  it('retries Step 1 on 401 refresh and Step 2 Sideband on 404 with [100, 300, 800]ms backoff and sends session.close', async () => {
    let refreshCount = 0;
    let httpAttempts = 0;
    const sleepCalls: number[] = [];
    let wsAttempts = 0;
    const sentFrames: string[] = [];
    let socketClosed = false;
    let wsCallbacks: CodexRealtimeWebSocketCallbacks | null = null;
    const receivedEvents: CodexRealtimeServerEvent[] = [];

    const client = new CodexRealtimeSignalingClient({
      credentialProvider: {
        resolveCredentials: async (forceRefresh: boolean): Promise<CodexRealtimeCredentials> => {
          if (forceRefresh) refreshCount++;
          return {
            accessToken: forceRefresh ? 'tok_fresh' : 'tok_stale',
            accountId: 'acct_live',
            providerId: CODEX_VOICE_AUTH_SLOT_ID,
          };
        },
      },
      httpTransport: {
        send: async (_req: CodexRealtimeCreateCallRequestSpec): Promise<CodexRealtimeHttpResponse> => {
          httpAttempts++;
          if (httpAttempts === 1) {
            return { statusCode: 401, body: '{"error":{"message":"expired"}}', headers: {} };
          }
          return {
            statusCode: 201,
            body: JSON.stringify({ sdp: 'v=0\ns=ok' }),
            headers: { Location: 'https://api.openai.com/v1/live/rtc_live_99' },
          };
        },
      },
      webSocketConnector: {
        connect: async (
          req: CodexRealtimeSidebandRequestSpec,
          callbacks: CodexRealtimeWebSocketCallbacks,
        ): Promise<CodexRealtimeWebSocketConnection> => {
          wsAttempts++;
          assert.equal(req.url, 'wss://api.openai.com/v1/live/rtc_live_99');
          assert.equal(req.headers['OpenAI-Alpha'], CODEX_REALTIME_ALPHA_VALUE);
          assert.equal(req.headers['ChatGPT-Account-Id'], 'acct_live');
          if (wsAttempts <= 3) {
            throw new CodexRealtimeWebSocketConnectError(404, 'Not Found');
          }
          wsCallbacks = callbacks;
          return {
            sendText: async (text: string): Promise<void> => { sentFrames.push(text); },
            close: (): void => { socketClosed = true; },
          };
        },
      },
      sleep: async (ms: number): Promise<void> => { sleepCalls.push(ms); },
    });

    const created = await client.createCall('v=0\r\n', 'sys', [], 'sess-xyz');
    assert.equal(refreshCount, 1);
    assert.equal(httpAttempts, 2);
    assert.equal(created.callId, 'rtc_live_99');
    assert.equal(created.answerSDP, 'v=0\r\ns=ok\r\n');

    await client.attachSideband(
      created.callId,
      created.sessionId,
      created.credentials,
      (ev: CodexRealtimeServerEvent): void => { receivedEvents.push(ev); },
      (): void => {},
    );
    assert.equal(wsAttempts, 4);
    assert.deepEqual(sleepCalls, CODEX_REALTIME_SIDEBAND_404_RETRY_DELAYS_MS);

    wsCallbacks!.onMessage('{"type":"session.started","session":{"id":"s99"}}');
    assert.equal(receivedEvents.length, 1);
    assert.equal(receivedEvents[0].type, 'session.started');

    await client.sendDelegationContextAppend('del_9', '完成结果');
    assert.equal(sentFrames.length, 1);

    await client.closeGracefully();
    assert.equal(sentFrames[sentFrames.length - 1], '{"type":"session.close"}');
    assert.equal(socketClosed, true);
  });
});
