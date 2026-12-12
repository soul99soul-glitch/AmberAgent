// audio_video_attachments.test.ts — 跨端音视频附件统一合同回归测试（HarmonyOS chat-domain）
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import {
  makeProviderModel, makeProviderSettingClaude, makeProviderSettingGoogle,
  makeProviderSettingOpenAIVariant,
} from '../main/ets/chat/provider_settings.ts';
import type { ProviderModel, ProviderSetting } from '../main/ets/chat/provider_settings.ts';
import {
  parseProviderSetting, serializeProviderSetting,
} from '../main/ets/chat/provider_settings_serialize.ts';
import {
  firstImageBlockingIssue, firstImageBlockingIssueForSend,
} from '../main/ets/chat/image_attachment_guard.ts';
import type { ImageGuardSettings } from '../main/ets/chat/image_attachment_guard.ts';
import { buildGoogleCompletionRequestBody } from '../main/ets/chat/google_request.ts';
import { buildChatCompletionRequest } from '../main/ets/chat/openai_request.ts';
import { buildResponsesRequestBody } from '../main/ets/chat/openai_responses_request.ts';
import { buildClaudeMessageRequest } from '../main/ets/chat/claude_request.ts';
import { makeChatModel, makeProviderSettingOpenAI, makeTextGenerationParams } from '../main/ets/chat/provider_model.ts';
import { makeUIMessage, makeUserMessage } from '../main/ets/chat/message.ts';
import type { UIMessage, UIMessagePart, UIMessagePartAudio, UIMessagePartVideo } from '../main/ets/chat/message.ts';
import { makeCompactPolicy, partEstimatedChars, partInputFootprintChars, partSummaryLine } from '../main/ets/chat/context_compact.ts';
import { createMemoryCompactStore, prepareContext } from '../main/ets/chat/context_engine.ts';
import { applyUserMediaRequestBudget } from '../main/ets/chat/tool_image_budget.ts';
import {
  CHAT_BLOB_MIN_CHARS, CHAT_BLOB_MISSING_METADATA_KEY, CHAT_BLOB_MISSING_URL,
  externalizeConversation, resolveConversation,
} from '../main/ets/chat/conversation_blobs.ts';
import type { ChatBlobPort } from '../main/ets/chat/conversation_blobs.ts';
import { makeConversation, toMessageNode } from '../main/ets/chat/conversation.ts';
import {
  normalizeRelayItemMeta, validateRelayCreateRequest,
} from '../main/ets/chat/cloud_dialogue_contract.ts';
import {
  MAX_CLOUD_MEDIA_BYTES, MAX_LOCAL_MEDIA_BYTES,
  estimateAudioTokens, estimateVideoTokens,
} from '../main/ets/chat/media_attachment_utils.ts';
import type { JsonObject } from '../main/ets/chat/json.ts';

const videoPart = (over: Partial<UIMessagePartVideo> = {}): UIMessagePartVideo => ({
  type: 'video',
  url: over.url ?? 'file:///sandbox/clip.mp4',
  mime: over.mime ?? 'video/mp4',
  metadata: over.metadata !== undefined ? over.metadata : { fileName: 'clip.mp4', fileSizeBytes: 2 * 1024 * 1024, durationSeconds: 10 },
});

const audioPart = (over: Partial<UIMessagePartAudio> = {}): UIMessagePartAudio => ({
  type: 'audio',
  url: over.url ?? 'file:///sandbox/voice.mp3',
  fileName: over.fileName ?? 'voice.mp3',
  mime: over.mime ?? 'audio/mpeg',
  metadata: over.metadata !== undefined ? over.metadata : { fileName: 'voice.mp3', fileSizeBytes: 512 * 1024, durationSeconds: 20 },
});

const okCheck = (): void => {};

describe('1. 四模态持久化与旧配置兼容', () => {
  it('provider_settings_serialize 完整往返 text/image/audio/video 并兼容旧 3 模态 JSON', () => {
    const m = makeProviderModel({
      id: 'm-av',
      modelId: 'gemini-3.1-pro',
      inputModalities: ['text', 'image', 'audio', 'video'],
      outputModalities: ['text'],
    });
    const setting = makeProviderSettingGoogle({ id: 'g1', name: 'Google', apiKey: 'k', models: [m] });
    const json = serializeProviderSetting(setting);
    assert.ok(json.includes('"VIDEO"'));
    const parsed = parseProviderSetting(json);
    assert.deepEqual(parsed.models[0].inputModalities, ['text', 'image', 'audio', 'video']);

    // 旧版仅 TEXT/IMAGE JSON 反序列化不崩溃、不丢能力
    const legacyJson = json.replace(',"AUDIO","VIDEO"', '');
    const legacyParsed = parseProviderSetting(legacyJson);
    assert.deepEqual(legacyParsed.models[0].inputModalities, ['text', 'image']);
  });
});

describe('2. 双层能力 + 协议门控与混合附件 AND 校验', () => {
  const fullModel = (): ProviderModel => makeProviderModel({
    id: 'm-full', modelId: 'gemini-3.1-pro', inputModalities: ['text', 'image', 'audio', 'video'],
  });
  const visionOnlyModel = (): ProviderModel => makeProviderModel({
    id: 'm-vis', modelId: 'gpt-5', inputModalities: ['text', 'image'],
  });

  const googleProvider = (m: ProviderModel): ProviderSetting =>
    makeProviderSettingGoogle({ id: 'p-g', name: 'Google', apiKey: 'k', models: [m] });
  const claudeProvider = (m: ProviderModel): ProviderSetting =>
    makeProviderSettingClaude({ id: 'p-c', name: 'Claude', apiKey: 'k', models: [m] });
  const openaiOfficial = (m: ProviderModel, useResponseApi: boolean = false): ProviderSetting =>
    makeProviderSettingOpenAIVariant({
      id: 'p-o', name: 'OpenAI', baseUrl: 'https://api.openai.com/v1', apiKey: 'k', useResponseApi, models: [m],
    });
  const openaiGateway = (m: ProviderModel): ProviderSetting =>
    makeProviderSettingOpenAIVariant({
      id: 'p-gw', name: 'OpenRouter', baseUrl: 'https://openrouter.ai/api/v1', apiKey: 'k', useResponseApi: false, models: [m],
    });

  it('Layer A: 模型未勾选视频/音频时给出合同精确提示', () => {
    const m = visionOnlyModel();
    const s: ImageGuardSettings = { chatModel: m, chatProvider: googleProvider(m), ocrModelId: '', providers: [] };
    const vIssue = firstImageBlockingIssue([videoPart()], s, okCheck);
    assert.equal(vIssue?.message, '当前模型未开启视频输入能力，请切换支持视频的模型，或在「编辑模型」中勾选视频。');
    const aIssue = firstImageBlockingIssue([audioPart()], s, okCheck);
    assert.equal(aIssue?.message, '当前模型未开启音频输入能力，请切换支持音频的模型，或在「编辑模型」中勾选音频。');
  });

  it('Layer B: Claude / OpenAI Responses / OpenAI 官方协议边界精准拦截', () => {
    const m = fullModel();
    // Claude 拒绝视频与音频
    const cSettings: ImageGuardSettings = { chatModel: m, chatProvider: claudeProvider(m), ocrModelId: '', providers: [] };
    assert.match(firstImageBlockingIssue([videoPart()], cSettings, okCheck)?.message ?? '', /Claude 协议暂不支持原生视频\/音频附件/);
    assert.match(firstImageBlockingIssue([audioPart()], cSettings, okCheck)?.message ?? '', /Claude 协议暂不支持原生视频\/音频附件/);

    // OpenAI Responses API 拒绝视频与音频
    const rSettings: ImageGuardSettings = { chatModel: m, chatProvider: openaiOfficial(m, true), ocrModelId: '', providers: [] };
    assert.match(firstImageBlockingIssue([videoPart()], rSettings, okCheck)?.message ?? '', /OpenAI Responses 协议暂不支持/);
    assert.match(firstImageBlockingIssue([audioPart()], rSettings, okCheck)?.message ?? '', /OpenAI Responses 协议暂不支持/);

    // OpenAI 官方 Chat Completions: 拒绝视频；拒绝 m4a；放行 mp3/wav
    const oSettings: ImageGuardSettings = { chatModel: m, chatProvider: openaiOfficial(m, false), ocrModelId: '', providers: [] };
    assert.match(firstImageBlockingIssue([videoPart()], oSettings, okCheck)?.message ?? '', /OpenAI 官方接口暂不支持直接发送视频文件/);
    const m4a = audioPart({ url: 'file:///sandbox/rec.m4a', fileName: 'rec.m4a', mime: 'audio/mp4' });
    assert.match(firstImageBlockingIssue([m4a], oSettings, okCheck)?.message ?? '', /仅支持 MP3 \/ WAV 格式/);
    assert.equal(firstImageBlockingIssue([audioPart({ mime: 'audio/mpeg' })], oSettings, okCheck), null);
    assert.equal(firstImageBlockingIssue([audioPart({ fileName: 'a.wav', mime: 'audio/wav' })], oSettings, okCheck), null);

    // 第三方 OpenAI-compat 网关: 放行视频与 m4a/ogg
    const gwSettings: ImageGuardSettings = { chatModel: m, chatProvider: openaiGateway(m), ocrModelId: '', providers: [] };
    assert.equal(firstImageBlockingIssue([videoPart(), m4a], gwSettings, okCheck), null);
  });

  it('混合附件严格 AND + 大小上限（本机 15 MB / 云端 8 MB）+ 数量上限 4', async () => {
    const m = fullModel();
    const gSettings: ImageGuardSettings = { chatModel: m, chatProvider: googleProvider(m), ocrModelId: '', providers: [] };

    // 本机单项 > 15 MB 拦截
    const bigVideo = videoPart({ metadata: { fileName: 'big.mp4', fileSizeBytes: MAX_LOCAL_MEDIA_BYTES + 1024 } });
    assert.match(firstImageBlockingIssue([bigVideo], gSettings, okCheck)?.message ?? '', /15 MB/);

    // 本机多项合计 > 15 MB 拦截（两项各 9 MB）
    const nineMb = 9 * 1024 * 1024;
    const mixedOver = [
      videoPart({ metadata: { fileName: 'v1.mp4', fileSizeBytes: nineMb } }),
      audioPart({ metadata: { fileName: 'a1.mp3', fileSizeBytes: nineMb } }),
    ];
    assert.match(firstImageBlockingIssue(mixedOver, gSettings, okCheck)?.message ?? '', /总大小不能超过 15 MB/);

    // 云端/Mac 8 MB 拦截
    const cloudSettings: ImageGuardSettings = { ...gSettings, targetMode: 'cloud' };
    const nineMbVideo = videoPart({ metadata: { fileName: 'v.mp4', fileSizeBytes: MAX_CLOUD_MEDIA_BYTES + 512 * 1024 } });
    assert.match(firstImageBlockingIssue([nineMbVideo], cloudSettings, okCheck)?.message ?? '', /云端\/Mac 模式单次附件上限为 8 MB/);

    // 混合超 4 个媒体拦截
    const fiveMedia: UIMessagePart[] = [
      { type: 'image', url: 'data:image/png;base64,AA==', metadata: null },
      { type: 'image', url: 'data:image/png;base64,AA==', metadata: null },
      videoPart(),
      audioPart(),
      audioPart({ fileName: 'a2.mp3' }),
    ];
    assert.match(firstImageBlockingIssue(fiveMedia, gSettings, okCheck)?.message ?? '', /最多发送 4 个媒体附件/);

    // 混合附件（图 + 视频），图片可读且模型支持全部模态 → 放行
    const mixedOk: UIMessagePart[] = [
      { type: 'image', url: 'data:image/png;base64,AA==', metadata: null },
      videoPart(),
      audioPart(),
    ];
    const sendIssue = await firstImageBlockingIssueForSend(
      mixedOk, gSettings, okCheck, () => Promise.resolve({ kind: 'available', label: 'ok' }), () => 1024);
    assert.equal(sendIssue, null);
  });
});

describe('3. Provider 协议编码与历史轮次温和降级', () => {
  it('Gemini: inlineData 编码 video/audio；历史切不支持模型温和降级为文本占位', () => {
    const geminiFull = makeChatModel({ modelId: 'gemini-3.1-pro', inputModalities: ['text', 'image', 'audio', 'video'] });
    const req = buildGoogleCompletionRequestBody({
      messages: [makeUIMessage('user', [{ type: 'text', text: '看看', metadata: null }, videoPart(), audioPart()])],
      params: makeTextGenerationParams({ model: geminiFull }),
      encodeImage: (url: string) => ({
        mimeType: url.endsWith('.mp4') ? 'video/mp4' : 'audio/mpeg',
        base64: 'QUJD',
      }),
    });
    const contents = req['contents'] as JsonObject[];
    assert.deepEqual(contents[0]['parts'], [
      { text: '看看' },
      { inlineData: { mimeType: 'video/mp4', data: 'QUJD' } },
      { inlineData: { mimeType: 'audio/mpeg', data: 'QUJD' } },
    ]);

    // 历史消息切到仅文本模型 → 历史 video/audio 温和降级不调用 encoder
    const textOnly = makeChatModel({ modelId: 'gemini-text', inputModalities: ['text'] });
    const switched = buildGoogleCompletionRequestBody({
      messages: [
        makeUIMessage('user', [videoPart(), audioPart()]),
        makeUIMessage('assistant', [{ type: 'text', text: '收到', metadata: null }]),
        makeUserMessage('继续聊'),
      ],
      params: makeTextGenerationParams({ model: textOnly }),
      encodeImage: () => { throw new Error('should not encode degraded historical media'); },
    });
    const switchedContents = switched['contents'] as JsonObject[];
    assert.deepEqual(switchedContents[0]['parts'], [
      { text: '[历史视频附件: clip.mp4]' },
      { text: '[历史音频附件: voice.mp3]' },
    ]);
  });

  it('OpenAI Chat Completions: input_audio 去 data 前缀；第三方网关 video_url；官方历史降级', () => {
    const gateway = makeProviderSettingOpenAI({ baseUrl: 'https://openrouter.ai/api/v1' });
    const full = makeChatModel({ modelId: 'qwen-omni', inputModalities: ['text', 'image', 'audio', 'video'] });
    const req = buildChatCompletionRequest({
      messages: [makeUIMessage('user', [
        { type: 'text', text: '分析', metadata: null },
        audioPart({ fileName: 'note.m4a', mime: 'audio/mp4', url: 'file:///sandbox/note.m4a' }),
        videoPart(),
      ])],
      params: makeTextGenerationParams({ model: full }),
      setting: gateway,
      stream: true,
      encodeImage: (url: string) => url.endsWith('.m4a')
        ? 'data:audio/mp4;base64,QVVESU8='
        : 'data:video/mp4;base64,VklERU8=',
    });
    const msgs = req['messages'] as JsonObject[];
    assert.deepEqual(msgs[0]['content'], [
      { type: 'text', text: '分析' },
      { type: 'input_audio', input_audio: { data: 'QVVESU8=', format: 'm4a' } },
      { type: 'video_url', video_url: { url: 'data:video/mp4;base64,VklERU8=' } },
    ]);

    // 官方 api.openai.com: 历史视频与非 WAV/MP3 音频降级，当前轮 MP3 正常发 input_audio
    const official = makeProviderSettingOpenAI({ baseUrl: 'https://api.openai.com/v1' });
    const officialReq = buildChatCompletionRequest({
      messages: [
        makeUIMessage('user', [videoPart(), audioPart({ fileName: 'old.m4a', mime: 'audio/mp4' })]),
        makeUIMessage('assistant', [{ type: 'text', text: 'ok', metadata: null }]),
        makeUIMessage('user', [audioPart({ fileName: 'now.mp3', mime: 'audio/mpeg' })]),
      ],
      params: makeTextGenerationParams({ model: full }),
      setting: official,
      stream: false,
      encodeImage: () => 'data:audio/mpeg;base64,TVAz',
    });
    const oMsgs = officialReq['messages'] as JsonObject[];
    assert.deepEqual(oMsgs[0]['content'], [
      { type: 'text', text: '[历史视频附件: clip.mp4]' },
      { type: 'text', text: '[历史音频附件: old.m4a]' },
    ]);
    assert.deepEqual(oMsgs[2]['content'], [
      { type: 'input_audio', input_audio: { data: 'TVAz', format: 'mp3' } },
    ]);
  });

  it('OpenAI Responses API 与 Claude: 历史音视频温和降级为文本占位，不抛 400 载荷', () => {
    const history: UIMessage[] = [
      makeUIMessage('user', [{ type: 'text', text: '旧消息', metadata: null }, videoPart(), audioPart()]),
      makeUIMessage('assistant', [{ type: 'text', text: '回复', metadata: null }]),
      makeUserMessage('新问题'),
    ];
    const respBody = buildResponsesRequestBody({
      messages: history,
      params: makeTextGenerationParams({ model: makeChatModel({ modelId: 'gpt-5' }) }),
      setting: makeProviderSettingOpenAI({ useResponseApi: true }),
      stream: true,
    });
    const respInput = respBody['input'] as JsonObject[];
    assert.deepEqual(respInput[0]['content'], [
      { type: 'input_text', text: '旧消息' },
      { type: 'input_text', text: '[历史视频附件: clip.mp4]' },
      { type: 'input_text', text: '[历史音频附件: voice.mp3]' },
    ]);

    const claudeBody = buildClaudeMessageRequest({
      messages: history,
      params: makeTextGenerationParams({ model: makeChatModel({ modelId: 'claude-sonnet-4-6' }) }),
      setting: makeProviderSettingClaude({ apiKey: 'k' }),
      stream: true,
    });
    const claudeMsgs = claudeBody['messages'] as JsonObject[];
    assert.deepEqual(claudeMsgs[0]['content'], [
      { type: 'text', text: '旧消息' },
      { type: 'text', text: '[历史视频附件: clip.mp4]' },
      { type: 'text', text: '[历史音频附件: voice.mp3]' },
    ]);
  });
});

describe('4. Token 预算公式与跨轮媒体裁剪', () => {
  it('无文件名内联音视频的历史占位与摘要不包含原始数据', () => {
    const parts = [
      audioPart({ fileName: '', url: 'data:audio/mpeg;base64,YWJjL2RlZg==', metadata: null }),
      videoPart({ url: 'data:video/mp4;base64,QUJD/REVG', metadata: null }),
    ];
    const old = makeUIMessage('user', parts);
    const history = applyUserMediaRequestBudget([old, makeUserMessage('2'), makeUserMessage('3')]);
    assert.deepEqual(parts.map(partSummaryLine), ['audio: audio', 'video: video']);
    assert.deepEqual(history[0].parts.map(p => p.type === 'text' ? p.text : ''),
      ['[早期音频附件: audio]', '[早期视频附件: video]']);
  });

  it('请求准备在编码前替换已丢失的沙盒媒体，保留原始历史', async () => {
    const old = makeUIMessage('user', [audioPart(), videoPart()]);
    const prepared = await prepareContext(null, makeCompactPolicy({ enabled: false }), null,
      [old, makeUserMessage('继续')], 0, {
        provider: { streamText: async () => {} }, store: createMemoryCompactStore(),
        isMediaAvailable: (url: string): boolean => !url.endsWith('.mp4'),
      });
    assert.equal(prepared.messages[0].parts[0].type, 'audio');
    assert.deepEqual(prepared.messages[0].parts[1], { type: 'text', text: '[历史视频附件: clip.mp4]', metadata: null });
    assert.equal(old.parts[1].type, 'video');
  });

  it('连续发送大附件时优先保留新一轮，不把超预算的上一轮一起上传', () => {
    const old = makeUIMessage('user', [videoPart({ metadata: { fileSizeBytes: 10 * 1024 * 1024 } })]);
    const current = makeUIMessage('user', [audioPart({ metadata: { fileSizeBytes: 8 * 1024 * 1024 } })]);
    const request = applyUserMediaRequestBudget([old, current]);
    assert.equal(request[0].parts[0].type, 'text');
    assert.equal(request[1], current);
    assert.equal(old.parts[0].type, 'video');
  });

  it('严格对齐 Contract §3.2 音视频 Token 估算且不把 base64 长度计入文本', () => {
    // Video with duration: clamp(ceil(d)*260, 1200, 32000)
    assert.equal(estimateVideoTokens(videoPart({ metadata: { durationSeconds: 2 } })), 1200);
    assert.equal(estimateVideoTokens(videoPart({ metadata: { durationSeconds: 10 } })), 2600);
    assert.equal(estimateVideoTokens(videoPart({ metadata: { durationSeconds: 200 } })), 32000);
    // Video fallback by sizeBytes
    assert.equal(estimateVideoTokens(videoPart({ metadata: { fileSizeBytes: 10 * 1024 * 1024 } })), 5120);
    assert.equal(estimateVideoTokens(videoPart({ metadata: null })), 2400);

    // Audio with duration: clamp(ceil(d)*32, 400, 16000)
    assert.equal(estimateAudioTokens(audioPart({ metadata: { durationSeconds: 5 } })), 400);
    assert.equal(estimateAudioTokens(audioPart({ metadata: { durationSeconds: 60 } })), 1920);
    assert.equal(estimateAudioTokens(audioPart({ metadata: { durationSeconds: 1000 } })), 16000);
    // Audio fallback
    assert.equal(estimateAudioTokens(audioPart({ metadata: null })), 1125);

    // Base64 data URL 不得把字符长度直接当 token 文本
    const hugeBase64Video = videoPart({
      url: `data:video/mp4;base64,${'A'.repeat(200_000)}`,
      metadata: { durationSeconds: 10 },
    });
    assert.equal(partEstimatedChars(hugeBase64Video), 2600 * 4);
    assert.equal(partInputFootprintChars(hugeBase64Video), 2600 * 4);
  });

  it('跨轮裁剪仅保留最近 2 轮用户音视频二进制，更早轮次降级为 [早期...附件] 且不修改原历史', () => {
    const u1 = makeUIMessage('user', [
      { type: 'text', text: '第一轮', metadata: null },
      videoPart({ metadata: { fileName: 'old.mp4', durationSeconds: 18 } }),
    ]);
    const a1 = makeUIMessage('assistant', [{ type: 'text', text: '答1', metadata: null }]);
    const u2 = makeUIMessage('user', [
      audioPart({ fileName: 'recent.mp3', metadata: { durationSeconds: 12 } }),
    ]);
    const a2 = makeUIMessage('assistant', [{ type: 'text', text: '答2', metadata: null }]);
    const u3 = makeUIMessage('user', [
      videoPart({ metadata: { fileName: 'latest.mp4', durationSeconds: 5 } }),
    ]);
    const orig = [u1, a1, u2, a2, u3];
    const budgeted = applyUserMediaRequestBudget(orig, 2);

    // u1（倒数第 3 轮用户消息）被降级
    assert.deepEqual(budgeted[0].parts, [
      { type: 'text', text: '第一轮', metadata: null },
      { type: 'text', text: '[早期视频附件: old.mp4, 0:18]', metadata: null },
    ]);
    // u2 & u3（最近 2 轮用户消息）保留原音视频 part
    assert.equal(budgeted[2].parts[0].type, 'audio');
    assert.equal(budgeted[4].parts[0].type, 'video');
    // 原历史未被修改
    assert.equal(u1.parts[1].type, 'video');
  });
});

describe('5. Blob 外置与端云中继种类兼容', () => {
  it('conversation_blobs 外置 data:video / data:audio，保留 file:// 原样，缺文件标 amber_missing_blob', async () => {
    const store = new Map<string, string>();
    let seq = 0;
    const port: ChatBlobPort = {
      hash: (s: string) => `h${++seq}-${s.length}`,
      write: async (h: string, d: string) => { store.set(h, d); },
      read: async (h: string) => store.get(h) ?? null,
      list: async () => Array.from(store.keys()),
      remove: async (h: string) => { store.delete(h); },
    };
    const bigDataVideo = `data:video/mp4;base64,${'A'.repeat(CHAT_BLOB_MIN_CHARS + 100)}`;
    const bigDataAudio = `data:audio/mpeg;base64,${'B'.repeat(CHAT_BLOB_MIN_CHARS + 100)}`;
    const conv = makeConversation('conv-av', [toMessageNode(makeUIMessage('user', [
      videoPart({ url: bigDataVideo }),
      audioPart({ url: bigDataAudio, fileName: 'rec.mp3' }),
      videoPart({ url: 'file:///sandbox/keep.mp4' }),
    ]))]);
    const ext = await externalizeConversation(conv, port);
    const storedParts = ext.conversation.messageNodes[0].messages[0].parts;
    assert.ok(storedParts[0].type === 'video' && storedParts[0].url.startsWith('blob://'));
    assert.ok(storedParts[1].type === 'audio' && storedParts[1].url.startsWith('blob://'));
    assert.ok(storedParts[2].type === 'video' && storedParts[2].url === 'file:///sandbox/keep.mp4');

    // 正常回读
    const restored = await resolveConversation(ext.conversation, port);
    const rParts = restored.messageNodes[0].messages[0].parts;
    assert.equal(rParts[0].type === 'video' ? rParts[0].url : '', bigDataVideo);
    assert.equal(rParts[1].type === 'audio' ? rParts[1].url : '', bigDataAudio);
    assert.equal(rParts[1].type === 'audio' ? rParts[1].fileName : '', 'rec.mp3');

    // 删除底层 blob 后回读 → 温和缺失标记不崩溃
    store.clear();
    const missing = await resolveConversation(ext.conversation, port);
    const mParts = missing.messageNodes[0].messages[0].parts;
    assert.equal(mParts[0].type === 'video' ? mParts[0].url : '', CHAT_BLOB_MISSING_URL);
    assert.equal(mParts[0].metadata?.[CHAT_BLOB_MISSING_METADATA_KEY], true);
    assert.equal(mParts[1].type === 'audio' ? mParts[1].url : '', CHAT_BLOB_MISSING_URL);
    assert.equal(mParts[1].metadata?.[CHAT_BLOB_MISSING_METADATA_KEY], true);
  });

  it('cloud_dialogue_contract 放行 video 与 audio 中继种类', () => {
    assert.equal(validateRelayCreateRequest({
      kind: 'video', mimeType: 'video/mp4', dataBase64: 'QUJD',
    }), null);
    assert.equal(validateRelayCreateRequest({
      kind: 'audio', mimeType: 'audio/mpeg', dataBase64: 'QUJD',
    }), null);
    const meta = normalizeRelayItemMeta({
      id: 'r1', kind: 'audio', mimeType: 'audio/mpeg', byteSize: 123,
    });
    assert.equal(meta?.kind, 'audio');
  });
});
