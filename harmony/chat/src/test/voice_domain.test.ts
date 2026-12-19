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
  activeSpeechSpeed,
  updateActiveSpeechSpeed,
  resolveProfileNameOnProviderSwitch,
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
  localizeCodexRealtimeServerError,
  buildCodexRealtimeInstructions,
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
import type { MessageChunk, UIMessage } from '../main/ets/chat/message.ts';
import { makeUIMessage, toText } from '../main/ets/chat/message.ts';
import { currentMessages, makeConversation, toMessageNode } from '../main/ets/chat/conversation.ts';
import { makeAssistant } from '../main/ets/chat/assistant.ts';
import { createMemoryConversationStore } from '../main/ets/chat/chat_turn.ts';
import type { ChatStreamProvider, ChatTurnDeps } from '../main/ets/chat/chat_turn.ts';
import { runVoiceDelegationWithTools } from '../main/ets/chat/tool_loop.ts';
import { makeAgentTool } from '../main/ets/chat/tool.ts';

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
  parts: [{ type: 'text', text: text, metadata: null }],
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

  it('reads and updates speech speed for the active system or cloud profile', async () => {
    const kv = makeMemoryKv();
    const initial = makeVoiceSettings({ systemSpeechSpeed: 1.0 });
    assert.equal(activeSpeechSpeed(initial), 1.0);

    // System active: updates systemSpeechSpeed
    const fasterSystem = updateActiveSpeechSpeed(initial, 1.25);
    assert.equal(fasterSystem.systemSpeechSpeed, 1.25);
    assert.equal(activeSpeechSpeed(fasterSystem), 1.25);
    assert.equal(resolveActiveTtsProfile(fasterSystem).speed, 1.25);

    // Cloud active: reads & updates active cloud profile speed without clobbering systemSpeechSpeed
    const minimax = makeTtsProfile('minimax', 'p_minimax', '赵匡胤 · 河南话');
    minimax.voiceId = 'zhao_kuangyin_henan_v2';
    const withMinimax = upsertVoiceTtsProfile(fasterSystem, minimax, true);
    assert.equal(activeSpeechSpeed(withMinimax), 1.0);

    const fasterCloud = updateActiveSpeechSpeed(withMinimax, 1.5);
    assert.equal(fasterCloud.systemSpeechSpeed, 1.25);
    assert.equal(activeSpeechSpeed(fasterCloud), 1.5);
    assert.equal(resolveActiveTtsProfile(fasterCloud).speed, 1.5);

    await saveVoiceSettings(kv, fasterCloud);
    const reloaded = await loadVoiceSettings(kv);
    assert.equal(activeSpeechSpeed(reloaded), 1.5);
    const req = buildCloudTtsRequest('测试语速', resolveActiveTtsProfile(reloaded), 'sk-mm', 'https://api.minimaxi.com/v1');
    const body = JSON.parse(req.bodyJson) as Record<string, Object>;
    const voiceSetting = body['voice_setting'] as Record<string, Object>;
    assert.equal(voiceSetting['speed'], 1.5);
    assert.equal(voiceSetting['voice_id'], 'zhao_kuangyin_henan_v2');
  });

  it('preserves custom profile name when switching providers and updates default or blank names', () => {
    assert.equal(
      resolveProfileNameOnProviderSwitch('OpenAI 兼容', 'openai_compatible', 'minimax'),
      'MiniMax',
    );
    assert.equal(
      resolveProfileNameOnProviderSwitch('', 'openai_compatible', 'minimax'),
      'MiniMax',
    );
    assert.equal(
      resolveProfileNameOnProviderSwitch('   ', 'minimax', 'cosyvoice'),
      'CosyVoice',
    );
    assert.equal(
      resolveProfileNameOnProviderSwitch('赵匡胤 · 河南话', 'openai_compatible', 'minimax'),
      '赵匡胤 · 河南话',
    );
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
    assert.equal(sm.markConnected().phase, 'failed');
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
    assert.equal(CODEX_REALTIME_DEFAULT_MODEL, 'gpt-live-1.2-codex');
    assert.equal(session['model'], CODEX_REALTIME_DEFAULT_MODEL);
    assert.equal(reqNoItems.headers['OpenAI-Alpha'], 'quicksilver=v2');
    assert.deepEqual(Object.keys(session).sort(), ['delegation', 'instructions', 'model']);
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

    const oversizedCluster = 'a' + '\u0301'.repeat(310);
    const splitCluster = chunkUtf8Safe(oversizedCluster);
    assert.equal(splitCluster.join(''), oversizedCluster);
    assert.ok(splitCluster.every(chunk => codexUtf8ByteLength(chunk) <= 500));

    const delPayloads = makeDelegationContextAppendPayloads('del_1', longChinese);
    assert.equal(delPayloads.length, chunks.length);
    const firstPayload = JSON.parse(delPayloads[0]) as Record<string, Object>;
    assert.equal(firstPayload['type'], 'delegation.context.append');
    assert.equal(firstPayload['delegation_item_id'], 'del_1');
    assert.equal('text' in firstPayload, false);
    const firstContent = firstPayload['content'] as Array<Record<string, string>>;
    assert.ok(Array.isArray(firstContent));
    assert.equal(firstContent.length, 1);
    assert.equal(firstContent[0]['type'], 'input_text');
    assert.equal(firstContent[0]['text'], chunks[0]);

    const delWithChannel = JSON.parse(
      makeDelegationContextAppendPayloads('del_2', '结果', 'speakable')[0],
    ) as Record<string, Object>;
    assert.equal(delWithChannel['type'], 'delegation.context.append');
    assert.equal(delWithChannel['channel'], 'speakable');
    assert.deepEqual(delWithChannel['content'], [{ type: 'input_text', text: '结果' }]);

    for (const frames of [
      makeDelegationContextAppendPayloads('del_3', '甲乙', 3),
      makeSessionContextAppendPayloads('甲乙', 3),
    ]) {
      assert.equal(frames.length, 2);
      assert.deepEqual(JSON.parse(frames[0]).content, [{ type: 'input_text', text: '甲' }]);
      assert.equal(JSON.parse(frames[0]).channel, undefined);
    }
    const sessPayloads = makeSessionContextAppendPayloads('hello');
    assert.equal(sessPayloads.length, 1);
    const sessObj = JSON.parse(sessPayloads[0]) as Record<string, Object>;
    assert.equal(sessObj['type'], 'session.context.append');
    assert.equal('text' in sessObj, false);
    assert.deepEqual(sessObj['content'], [{ type: 'input_text', text: 'hello' }]);
    assert.equal(makeSessionClosePayload(), '{"type":"session.close"}');
  });

  it('localizes English Codex Realtime server errors to friendly Chinese and strengthens delegation instructions', () => {
    assert.equal(
      localizeCodexRealtimeServerError('invalid_request_error', "Invalid value: 'delegation.context_append'. Supported values are: 'delegation.context.append'."),
      '实时语音协议同步异常，请重新发起通话。',
    );
    assert.equal(
      localizeCodexRealtimeServerError('rate_limit_exceeded', 'Too many requests'),
      '实时语音请求过于频繁，请稍后再试。',
    );
    assert.equal(
      localizeCodexRealtimeServerError('insufficient_quota', 'Quota exceeded'),
      '当前账号实时语音额度不足，请稍后重试或切回全能模式。',
    );
    assert.equal(
      localizeCodexRealtimeServerError(null, 'Unauthorized token'),
      'ChatGPT 语音通道登录已失效，请前往设置重新登录。',
    );
    assert.equal(
      localizeCodexRealtimeServerError(null, 'Session expired'),
      '当前语音会话已失效，请挂断后重新拨打。',
    );
    assert.equal(
      localizeCodexRealtimeServerError(null, 'Request timed out'),
      '实时语音响应超时，请稍后再试。',
    );
    assert.equal(
      localizeCodexRealtimeServerError(null, '自定义中文提示'),
      '自定义中文提示',
    );
    assert.equal(
      localizeCodexRealtimeServerError(null, 'Unhandled upstream internal failure'),
      '实时语音服务暂时异常，请稍后再试。',
    );

    const instructions = buildCodexRealtimeInstructions('Amber');
    assert.ok(!instructions.includes('delegation.context_append'));
    assert.ok(instructions.includes('不要编造进度'));
    assert.ok(instructions.includes('权限未开启'));
  });

  it('keeps acting phase through delegation ack-filler and settles cleanly back to listening', () => {
    const sm = new VoiceCallStateMachine('codex_realtime');
    sm.beginConnect('codex_realtime');
    sm.markConnected();
    sm.onAssistantActing('正在由 Amber 主脑处理任务…');

    assert.equal(sm.markConnected().phase, 'acting');

    // Ack-filler spoken during delegation keeps acting phase
    assert.equal(sm.onAssistantSpeakingDelta('好的，我来帮你查', true).phase, 'acting');
    assert.equal(sm.onDelegationAckCompleted().phase, 'acting');
    assert.equal(sm.snapshot().assistantTranscript, '');
    assert.equal(sm.snapshot().statusLine, '正在由 Amber 主脑处理任务…');

    // Late user turn.done during acting does not break acting phase
    assert.equal(sm.onUserTurnSubmitted('帮我查下天气').phase, 'acting');

    // Delegation completes or cancels -> settles cleanly to listening with cleared statusLine
    const settled = sm.settleToListening();
    assert.equal(settled.phase, 'listening');
    assert.equal(settled.statusLine, '');
  });

  it('executes hidden-trigger voice delegation with full tool loop without inserting a synthetic user bubble', async () => {
    const baseConv = makeConversation('conv_voice_del', [
      toMessageNode(makeTextMsg('user', '帮我查一下明天天气')),
      toMessageNode(makeTextMsg('assistant', '之前的历史回复')),
    ]);
    const store = createMemoryConversationStore();
    const seenInputs: UIMessage[][] = [];
    let step = 0;

    const makeStepProvider = (): ChatStreamProvider => ({
      streamText: async (messages: UIMessage[], onChunk: (chunk: MessageChunk) => void): Promise<void> => {
        seenInputs.push(messages);
        step++;
        if (step === 1) {
          onChunk({
            id: 'c1',
            model: 'm1',
            usage: null,
            choices: [{
              index: 0,
              delta: makeUIMessage('assistant', [{
                type: 'tool',
                toolCallId: 'call_weather_1',
                toolName: 'check_weather',
                input: '{"city":"上海"}',
                output: [],
                approvalState: { type: 'auto' },
                metadata: null,
              }]),
              message: null,
              finishReason: 'tool_calls',
            }],
          });
        } else {
          onChunk({
            id: 'c2',
            model: 'm1',
            usage: null,
            choices: [{
              index: 0,
              delta: makeUIMessage('assistant', [{ type: 'text', text: '明天上海多云转晴，22度。', metadata: null }]),
              message: null,
              finishReason: 'stop',
            }],
          });
        }
      },
    });

    const weatherTool = makeAgentTool({
      name: 'check_weather',
      description: 'Check weather',
      execute: async () => [{ type: 'text', text: '{"forecast":"多云转晴 22C"}', metadata: null }],
    });

    const deps: ChatTurnDeps = {
      assistant: makeAssistant({ streamOutput: true }),
      inputTransformers: [],
      outputTransformers: [],
      provider: makeStepProvider(),
      store: store,
    };

    const unexecuted = makeUIMessage('assistant', [{
      type: 'tool', toolCallId: 'previous', toolName: 'check_weather', input: '{}',
      output: [], approvalState: { type: 'approved' }, metadata: null,
    }]);
    await assert.rejects(runVoiceDelegationWithTools(
      makeConversation('unfinished', [toMessageNode(unexecuted)]), '新问题', deps,
      { tools: [weatherTool], makeProviderForStep: () => makeStepProvider() },
    ), /上一项工具操作/);
    assert.equal(step, 0);

    const resultConv = await runVoiceDelegationWithTools(
      baseConv,
      '请调用天气工具查询上海明天天气并汇报结果',
      deps,
      {
        tools: [weatherTool],
        autoApproveTools: true,
        makeProviderForStep: () => makeStepProvider(),
      },
    );

    const msgs = currentMessages(resultConv);
    // Original 2 nodes + 1 new authoritative assistant node (NO synthetic delegation user bubble!)
    assert.equal(msgs.length, 3);
    assert.equal(msgs[0].role, 'user');
    assert.equal(msgs[1].role, 'assistant');
    assert.equal(toText(msgs[1]), '之前的历史回复');
    assert.equal(msgs[2].role, 'assistant');
    assert.ok(toText(msgs[2]).includes('明天上海多云转晴'));
    assert.ok(msgs[2].parts.some((p) => p.type === 'tool' && p.toolName === 'check_weather'));
    // Provider saw the hidden delegation prompt before the assistant tool call on both steps
    assert.equal(seenInputs.length, 2);
    assert.ok(seenInputs[0].some((m) => m.role === 'user' && toText(m).includes('请调用天气工具')));
    assert.ok(seenInputs[1].some((m) => m.role === 'user' && toText(m).includes('请调用天气工具')));
  });

  const negotiation = (responses: (number | string | Error)[], credentials = sampleCreds) => {
    const models: string[] = [];
    const refreshes: boolean[] = [];
    const client = new CodexRealtimeSignalingClient({
      credentialProvider: {
        resolveCredentials: async (refresh) => { refreshes.push(refresh); return credentials; },
      },
      httpTransport: {
        send: async (req): Promise<CodexRealtimeHttpResponse> => {
          const session = JSON.parse(req.bodyJson).session;
          models.push(session.model);
          assert.deepEqual(Object.keys(session).sort(), ['delegation', 'instructions', 'model']);
          const response = responses.shift();
          if (response instanceof Error) throw response;
          if (response === 201) return { statusCode: 201, body: 'v=0\ns=ok', headers: { Location: '/v1/live/rtc_live_99' } };
          if (typeof response === 'string') return { statusCode: 400, body: response, headers: {} };
          return { statusCode: response ?? 500, body: 'MODEL_NOT_FOUND', headers: {} };
        },
      },
      webSocketConnector: { connect: async () => { throw new Error('unexpected sideband'); } },
    });
    return { call: () => client.createCall('v=0\r\n', 'sys', [], 'sess'), models, refreshes };
  };

  it('falls back in order on model rejection and remembers only the successful model on this client', async () => {
    const fx = negotiation([400, 'Invalid Value: see Supported Values', 201, 201]);
    assert.equal((await fx.call()).model, 'gpt-live-1.1-codex');
    assert.equal((await fx.call()).model, 'gpt-live-1.1-codex');
    assert.deepEqual(fx.models, ['gpt-live-1.2-codex', 'gpt-live-1.2', 'gpt-live-1.1-codex', 'gpt-live-1.1-codex']);
    assert.equal((await negotiation([201]).call()).model, 'gpt-live-1.2-codex');
  });

  it('keeps negotiated models separate when switching accounts on the same client', async () => {
    const credentials = { ...sampleCreds };
    const fx = negotiation([400, 201, 201, 201], credentials);
    assert.equal((await fx.call()).model, 'gpt-live-1.2');
    credentials.accountId = 'acct_other';
    assert.equal((await fx.call()).model, 'gpt-live-1.2-codex');
    credentials.accountId = sampleCreds.accountId;
    assert.equal((await fx.call()).model, 'gpt-live-1.2');
    assert.deepEqual(fx.models, ['gpt-live-1.2-codex', 'gpt-live-1.2', 'gpt-live-1.2-codex', 'gpt-live-1.2']);
  });

  it('refreshes credentials only once across negotiation and retries the same candidate on 401', async () => {
    const fx = negotiation([404, 401, 201, 201]);
    assert.equal((await fx.call()).model, 'gpt-live-1.2');
    await fx.call();
    assert.deepEqual(fx.models, ['gpt-live-1.2-codex', 'gpt-live-1.2', 'gpt-live-1.2', 'gpt-live-1.2']);
    assert.deepEqual(fx.refreshes, [false, true, false]);
    const denied = negotiation([401, 'INVALID_REQUEST', 401]);
    await assert.rejects(denied.call(), (e: Error) => e instanceof CodexRealtimeError && e.statusCode === 401);
    assert.deepEqual(denied.refreshes, [false, true]);
    assert.deepEqual(denied.models, ['gpt-live-1.2-codex', 'gpt-live-1.2-codex', 'gpt-live-1.2']);
  });

  it('keeps non-model failures on the same model and propagates the final error', async () => {
    for (const response of [403, 429, 500, 503, 'invalid SDP']) {
      const fx = negotiation([response]);
      await assert.rejects(fx.call(), (e: Error) =>
        e instanceof CodexRealtimeError && e.statusCode === (typeof response === 'number' ? response : 400));
      assert.deepEqual(fx.models, ['gpt-live-1.2-codex']);
    }
    const offline = negotiation([new Error('offline')]);
    await assert.rejects(offline.call(), /offline/);
    assert.deepEqual(offline.models, ['gpt-live-1.2-codex']);
    const refused = negotiation(['Unsupported', 'not found', 404, 201]);
    await assert.rejects(refused.call(), (e: Error) => e instanceof CodexRealtimeError && e.statusCode === 404);
    assert.equal((await refused.call()).model, 'gpt-live-1.2-codex');
    assert.deepEqual(refused.models, ['gpt-live-1.2-codex', 'gpt-live-1.2', 'gpt-live-1.1-codex', 'gpt-live-1.2-codex']);
  });

  it('retries Step 1 on 401 refresh and Step 2 Sideband on 404 with [100, 300, 800]ms backoff and sends session.close', async () => {
    let refreshCount = 0;
    let httpAttempts = 0;
    const sleepCalls: number[] = [];
    let wsAttempts = 0;
    const sentFrames: string[] = [];
    let socketClosed = false;
    let holdFrame: Promise<void> | null = null;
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
            sendText: async (text: string): Promise<void> => {
              sentFrames.push(text);
              if (holdFrame !== null) await holdFrame;
            },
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

    let releaseFrame: () => void = () => {};
    holdFrame = new Promise<void>(resolve => { releaseFrame = resolve; });
    const pendingSend = client.sendDelegationContextAppend('old', 'x'.repeat(600));
    const beforeReplacement = sentFrames.length;
    await client.attachSideband(created.callId, 'replacement', created.credentials, () => {}, () => {});
    holdFrame = null;
    releaseFrame();
    await assert.rejects(pendingSend, /原语音控制通道已关闭/);
    assert.equal(sentFrames.length, beforeReplacement);

    await client.closeGracefully();
    assert.equal(sentFrames[sentFrames.length - 1], '{"type":"session.close"}');
    assert.equal(socketClosed, true);
  });
});
