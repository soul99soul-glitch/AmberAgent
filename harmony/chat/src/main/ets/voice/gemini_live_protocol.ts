// gemini_live_protocol.ts — Gemini Live（gemini-3.8-live）纯 ArkTS 双向 WebSocket 协议与传输客户端（零 SDK 依赖）
// 严格遵循 Gemini 3.8 Live WebSocket 协议：
// 1. 禁用已废弃的 realtimeInput.media，统一使用 realtimeInput.audio / realtimeInput.text / realtimeInput.audioStreamEnd / clientContent；
// 2. 声明非阻塞工具 delegate_to_main_brain（behavior: "NON_BLOCKING"），支持边委派主脑边陪聊与即时打断；
// 3. 启用 contextWindowCompression.slidingWindow + sessionResumption + goAway 静默无缝续连（解除 15 分钟通话上限）；
// 4. 单帧服务端消息解析所有字段与 parts，支持 gemini-3.8-live-extended-thinking 的 interactionStatus。

import type { UIMessage } from '../chat/message.ts';
import type { GeminiLiveModelId, GeminiLiveVoice } from './voice_settings.ts';
import { DEFAULT_GEMINI_LIVE_MODEL, DEFAULT_GEMINI_LIVE_VOICE } from './voice_settings.ts';
import { DEFAULT_PROMPT_RENDERER_VERSION } from '../chat/soul_prompt_v2.ts';
import { resolveVoiceSoulMarkdownReadOnly } from '../chat/agent_soul_defaults.ts';
import { SEND_TO_CHAT_DESCRIPTION } from './voice_chat_delivery.ts';
import { VOICE_CALL_SPOKEN_STYLE_PROMPT, VOICE_DEVICE_DELEGATION } from './voice_call_state.ts';
import type {
  BuildCodexRealtimeInstructionsOptions,
  CodexRealtimeInitialItem,
  CodexRealtimeWebSocketCallbacks,
  CodexRealtimeWebSocketConnection,
  CodexRealtimeWebSocketConnector,
  CodexRealtimeSidebandRequestSpec,
} from './codex_realtime_protocol.ts';
import { buildCodexRealtimeInitialItems } from './codex_realtime_protocol.ts';
import { formatVoiceMemoriesForPrompt, VOICE_DEFAULT_MEMORY_BUDGET_CHARS } from './voice_reconnect.ts';

export const GEMINI_LIVE_DEFAULT_BASE_URL: string = 'https://generativelanguage.googleapis.com/v1beta';
export const GEMINI_LIVE_DELEGATE_TOOL_NAME: string = 'delegate_to_main_brain';
export const GEMINI_LIVE_INPUT_AUDIO_MIME: string = 'audio/pcm;rate=16000';
export const GEMINI_LIVE_INPUT_SAMPLE_RATE: number = 16000;
export const GEMINI_LIVE_OUTPUT_SAMPLE_RATE: number = 24000;
export const GEMINI_LIVE_SETUP_TIMEOUT_MS: number = 15000;

export type GeminiLiveErrorCode =
  'not_configured' | 'invalid_url' | 'connect_failed' | 'setup_timeout' |
  'not_connected' | 'audio_failure' | 'server_error';

export class GeminiLiveError extends Error {
  readonly code: GeminiLiveErrorCode;
  readonly statusCode: number | null;

  constructor(code: GeminiLiveErrorCode, message: string, statusCode: number | null = null) {
    super(message);
    this.name = 'GeminiLiveError';
    this.code = code;
    this.statusCode = statusCode;
  }
}

export interface GeminiLiveCredentials {
  apiKey: string;
  baseUrl: string;
  providerId: string;
  providerName: string;
}

export interface GeminiLiveCredentialProvider {
  resolveCredentials: (preferredProviderId?: string) => Promise<GeminiLiveCredentials>;
}

export interface GeminiLiveSetupOptions {
  model: GeminiLiveModelId;
  voice: GeminiLiveVoice;
  instructions: string;
  allowSendToChat?: boolean;
  resumptionHandle?: string;
  seedHistory?: boolean;
}

export interface GeminiLiveClientTurn {
  role: 'user' | 'model';
  text: string;
}

export type GeminiLiveInteractionStatus = 'IN_PROGRESS' | 'IDLE';

export type GeminiLiveServerEvent =
  | { type: 'setup.complete' }
  | { type: 'audio.chunk'; dataBase64: string; mimeType: string }
  | { type: 'input_transcript'; text: string }
  | { type: 'output_transcript'; text: string }
  | { type: 'interrupted' }
  | { type: 'turn.complete' }
  | { type: 'interaction.status'; status: GeminiLiveInteractionStatus }
  | { type: 'tool.call'; callId: string; name: string; prompt: string; rawArgsJson: string }
  | { type: 'tool.cancel'; ids: string[] }
  | { type: 'session.resumption'; handle: string; resumable: boolean }
  | { type: 'go_away'; timeLeft: string }
  | { type: 'error'; code: string | null; message: string };

export interface GeminiLiveConnectOptions {
  model?: GeminiLiveModelId;
  voice?: GeminiLiveVoice;
  instructions: string;
  allowSendToChat?: boolean;
  initialItems?: CodexRealtimeInitialItem[];
  preferredProviderId?: string;
  resumptionHandle?: string;
}

export interface GeminiLiveTransportCallbacks {
  onEvent: (event: GeminiLiveServerEvent) => void;
  onDisconnect: (reason: string) => void;
  onSessionResumed?: (handle: string) => void;
  onSilentRolloverNotice?: (message: string) => void;
}

export interface GeminiLiveTransportDeps {
  credentialProvider: GeminiLiveCredentialProvider;
  webSocketConnector: CodexRealtimeWebSocketConnector;
  setupTimeoutMs?: number;
}

// ===== URL & Wire Payload Builders =====

export const buildGeminiLiveWebSocketUrl = (
  baseUrl: string,
  apiKey: string,
): string => {
  const key: string = apiKey.trim();
  if (key.length === 0) {
    throw new GeminiLiveError(
      'not_configured',
      '尚未配置可用的 Gemini API Key，请先在「设置 › 模型服务商」中配置 Google Gemini。',
    );
  }
  const rawBase: string = baseUrl.trim().length > 0 ? baseUrl.trim() : GEMINI_LIVE_DEFAULT_BASE_URL;
  const schemeIdx: number = rawBase.indexOf('://');
  if (schemeIdx <= 0) {
    throw new GeminiLiveError('invalid_url', `Gemini 接口地址无效。`);
  }
  const rawScheme: string = rawBase.substring(0, schemeIdx).toLowerCase();
  let wsScheme: string;
  if (rawScheme === 'https' || rawScheme === 'wss') {
    wsScheme = 'wss';
  } else if (rawScheme === 'http' || rawScheme === 'ws') {
    wsScheme = 'ws';
  } else {
    throw new GeminiLiveError('invalid_url', `Gemini 接口地址协议不受支持。`);
  }

  const afterScheme: string = rawBase.substring(schemeIdx + 3);
  const hashIdx: number = afterScheme.indexOf('#');
  const withoutHash: string = hashIdx >= 0 ? afterScheme.substring(0, hashIdx) : afterScheme;
  const queryIdx: number = withoutHash.indexOf('?');
  const hostAndPath: string = queryIdx >= 0 ? withoutHash.substring(0, queryIdx) : withoutHash;
  const existingQuery: string = queryIdx >= 0 ? withoutHash.substring(queryIdx + 1) : '';
  const slashIdx: number = hostAndPath.indexOf('/');
  const host: string = slashIdx >= 0 ? hostAndPath.substring(0, slashIdx) : hostAndPath;
  let path: string = slashIdx >= 0 ? hostAndPath.substring(slashIdx) : '';
  if (host.trim().length === 0 || /[\s@]/.test(host)) {
    throw new GeminiLiveError('invalid_url', `Gemini 接口地址缺少主机名。`);
  }

  while (path.endsWith('/')) {
    path = path.substring(0, path.length - 1);
  }

  let wsPath: string;
  if (path.indexOf('BidiGenerateContent') >= 0) {
    wsPath = path;
  } else {
    let apiVersion: string = 'v1beta';
    let prefix: string = path;
    if (path.endsWith('/v1beta')) {
      apiVersion = 'v1beta';
      prefix = path.substring(0, path.length - '/v1beta'.length);
    } else if (path.endsWith('/v1alpha')) {
      apiVersion = 'v1alpha';
      prefix = path.substring(0, path.length - '/v1alpha'.length);
    } else if (path.endsWith('/v1')) {
      apiVersion = 'v1beta';
      prefix = path.substring(0, path.length - '/v1'.length);
    }
    while (prefix.endsWith('/')) {
      prefix = prefix.substring(0, prefix.length - 1);
    }
    wsPath = `${prefix}/ws/google.ai.generativelanguage.${apiVersion}.GenerativeService.BidiGenerateContent`;
  }

  const queryParts: string[] = [];
  let hasKeyParam: boolean = false;
  if (existingQuery.length > 0) {
    const pairs: string[] = existingQuery.split('&');
    for (let i: number = 0; i < pairs.length; i++) {
      const p: string = pairs[i];
      if (p.length === 0) continue;
      const eq: number = p.indexOf('=');
      const name: string = eq >= 0 ? p.substring(0, eq) : p;
      if (name === 'key') hasKeyParam = true;
      queryParts.push(p);
    }
  }
  if (!hasKeyParam) {
    queryParts.push(`key=${encodeURIComponent(key)}`);
  }
  const queryString: string = queryParts.length > 0 ? `?${queryParts.join('&')}` : '';
  return `${wsScheme}://${host}${wsPath}${queryString}`;
};

export const buildGeminiLiveWebSocketRequest = (
  credentials: GeminiLiveCredentials,
): CodexRealtimeSidebandRequestSpec => {
  const url: string = buildGeminiLiveWebSocketUrl(credentials.baseUrl, credentials.apiKey);
  const headers: Record<string, string> = {
    'x-goog-api-key': credentials.apiKey.trim(),
  };
  return { url: url, headers: headers };
};

export const normalizeGeminiLiveModelPath = (model: GeminiLiveModelId | string): string => {
  const trimmed: string = model.trim();
  const base: string = trimmed.length > 0 ? trimmed : DEFAULT_GEMINI_LIVE_MODEL;
  return base.startsWith('models/') ? base : `models/${base}`;
};

export const buildGeminiLiveSetupMessage = (options: GeminiLiveSetupOptions): string => {
  const modelPath: string = normalizeGeminiLiveModelPath(options.model);
  const voiceName: string = options.voice.trim().length > 0 ? options.voice.trim() : DEFAULT_GEMINI_LIVE_VOICE;

  const prebuiltVoiceConfig: Record<string, Object> = {
    'voiceName': voiceName,
  };
  const voiceConfig: Record<string, Object> = {
    'prebuiltVoiceConfig': prebuiltVoiceConfig,
  };
  const speechConfig: Record<string, Object> = {
    'voiceConfig': voiceConfig,
  };
  const generationConfig: Record<string, Object> = {
    'responseModalities': ['AUDIO'],
    'speechConfig': speechConfig,
  };
  // Per Gemini 3.8 Live protocol: thinkingConfig is ONLY valid on gemini-3.8-live-extended-thinking.
  if (modelPath.indexOf('extended-thinking') >= 0) {
    const thinkingConfig: Record<string, Object> = {
      'thinkingLevel': 'low',
    };
    generationConfig['thinkingConfig'] = thinkingConfig;
  }

  const promptParam: Record<string, Object> = {
    'type': 'STRING',
    'description': '交给 Amber 主脑执行的完整任务说明，保留用户原意、对象与关键细节。',
  };
  const propertiesObj: Record<string, Object> = {
    'prompt': promptParam,
  };
  const parametersObj: Record<string, Object> = {
    'type': 'OBJECT',
    'properties': propertiesObj,
    'required': ['prompt'],
  };
  const delegateDecl: Record<string, Object> = {
    'name': GEMINI_LIVE_DELEGATE_TOOL_NAME,
    'description': '当用户请求查询实时信息、读写文件、操作工具、安排日程/提醒、检索长期记忆、跨设备协作、执行代码或挂断通话等需要主脑处理的操作时，异步委派给 Amber 主脑后台执行；委派后先用 1 句自然口语安抚并继续陪聊，切勿阻塞等待。',
    'behavior': 'NON_BLOCKING',
    'parameters': parametersObj,
  };
  const declarations: Record<string, Object>[] = [delegateDecl];
  if (options.allowSendToChat !== false) {
    const properties: Record<string, Object> = {
      content: { type: 'STRING', description: '要发到主对话流的完整内容，支持 Markdown、链接、代码、表格、清单等。' },
      title: { type: 'STRING', description: '简短标题' },
    };
    const parameters: Record<string, Object> = { type: 'OBJECT', properties, required: ['content'] };
    declarations.push({ name: 'send_to_chat', description: SEND_TO_CHAT_DESCRIPTION, parameters });
  }
  const toolEntry: Record<string, Object> = {
    'functionDeclarations': declarations,
  };

  const slidingWindowObj: Record<string, Object> = {};
  const compressionObj: Record<string, Object> = {
    'slidingWindow': slidingWindowObj,
  };
  const resumptionObj: Record<string, Object> = {};
  if (options.resumptionHandle !== undefined && options.resumptionHandle.trim().length > 0) {
    resumptionObj['handle'] = options.resumptionHandle.trim();
  }

  const systemPart: Record<string, Object> = {
    'text': options.instructions,
  };
  const systemInstruction: Record<string, Object> = {
    'parts': [systemPart],
  };

  const setupObj: Record<string, Object> = {
    'model': modelPath,
    'generationConfig': generationConfig,
    'systemInstruction': systemInstruction,
    'inputAudioTranscription': {},
    'outputAudioTranscription': {},
    'contextWindowCompression': compressionObj,
    'sessionResumption': resumptionObj,
    'tools': [toolEntry],
  };

  if (options.seedHistory === true) {
    setupObj['historyConfig'] = { 'initialHistoryInClientContent': true };
  }
  const envelope: Record<string, Object> = {
    'setup': setupObj,
  };
  return JSON.stringify(envelope);
};

// Strictly uses realtimeInput.audio (NEVER deprecated realtimeInput.media)
export const buildGeminiLiveAudioInputMessage = (
  pcm16Base64: string,
  sampleRate: number = GEMINI_LIVE_INPUT_SAMPLE_RATE,
): string => {
  const audioBlob: Record<string, Object> = {
    'data': pcm16Base64,
    'mimeType': `audio/pcm;rate=${Math.max(8000, Math.floor(sampleRate))}`,
  };
  const realtimeInput: Record<string, Object> = {
    'audio': audioBlob,
  };
  const envelope: Record<string, Object> = {
    'realtimeInput': realtimeInput,
  };
  return JSON.stringify(envelope);
};

export const buildGeminiLiveAudioStreamEndMessage = (): string => {
  const realtimeInput: Record<string, Object> = {
    'audioStreamEnd': true,
  };
  const envelope: Record<string, Object> = {
    'realtimeInput': realtimeInput,
  };
  return JSON.stringify(envelope);
};

export const buildGeminiLiveTextInputMessage = (text: string): string => {
  const realtimeInput: Record<string, Object> = {
    'text': text,
  };
  const envelope: Record<string, Object> = {
    'realtimeInput': realtimeInput,
  };
  return JSON.stringify(envelope);
};

export const buildGeminiLiveClientContentMessage = (
  turns: GeminiLiveClientTurn[],
  turnComplete: boolean = false,
): string => {
  const serializedTurns: Record<string, Object>[] = [];
  for (let i: number = 0; i < turns.length; i++) {
    const t: GeminiLiveClientTurn = turns[i];
    if (t.text.trim().length === 0) continue;
    const partObj: Record<string, Object> = { 'text': t.text };
    const turnObj: Record<string, Object> = {
      'role': t.role,
      'parts': [partObj],
    };
    serializedTurns.push(turnObj);
  }
  const clientContent: Record<string, Object> = {
    'turns': serializedTurns,
    'turnComplete': turnComplete,
  };
  const envelope: Record<string, Object> = {
    'clientContent': clientContent,
  };
  return JSON.stringify(envelope);
};

export const buildGeminiLiveToolResponseMessage = (
  callId: string,
  name: string,
  resultText: string,
  scheduling?: 'INTERRUPT' | 'WHEN_IDLE' | 'SILENT',
): string => {
  const responseBody: Record<string, Object> = {
    'result': resultText,
  };
  const fnResp: Record<string, Object> = {
    'id': callId,
    'name': name,
    'response': name === 'send_to_chat' ? JSON.parse(resultText) as Record<string, Object> : responseBody,
  };
  if (scheduling !== undefined) {
    fnResp['scheduling'] = scheduling;
  }
  const toolResponse: Record<string, Object> = {
    'functionResponses': [fnResp],
  };
  const envelope: Record<string, Object> = {
    'toolResponse': toolResponse,
  };
  return JSON.stringify(envelope);
};

// ===== Instructions & History Context =====

export const buildGeminiLiveInstructions = (
  agentDisplayName: string,
  soulMarkdown: string,
  options?: BuildCodexRealtimeInstructionsOptions,
  allowSendToChat: boolean = true,
): string => {
  const name: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';
  const blocks: string[] = [
    `你是 ${name}，正在通过 Gemini Live 实时语音通话与用户直接交谈。`,
  ];
  const nickname: string = options?.userNickname !== undefined ? options.userNickname.trim() : '';
  if (nickname.length > 0) {
    blocks.push(`用户平时希望你称呼他/她为「${nickname}」，在自然开场或回应时可以顺口使用。`);
  }
  blocks.push(VOICE_CALL_SPOKEN_STYLE_PROMPT, VOICE_DEVICE_DELEGATION);
  blocks.push(allowSendToChat ? '已有完整资料时直接调用 send_to_chat，等回执后再口播。'
    : '当前通道无法本地直发，必须通过 delegate_to_main_brain 委派主脑发送资料。');
  blocks.push([
    '【主脑非阻塞委派规范】',
    `1. 日常闲聊、简单知识问答、口头翻译与情绪陪伴，直接用简短自然口语回复即可。`,
    `2. 当用户需要查询实时信息、检索个人记忆/日程/待办、操作文件、执行代码、跨设备操作或让你结束/挂断通话时，立即调用非阻塞工具 ${GEMINI_LIVE_DELEGATE_TOOL_NAME}，把完整意图写进 prompt 参数。`,
    '3. 委派主脑后先用一句简短口语告知用户“我这就帮你查/办”，同时继续自然接话陪聊；收到工具返回结果后，用 1–2 句自然口语把核心结论播报给用户。',
  ].join('\n'));

  const soul: string = resolveVoiceSoulMarkdownReadOnly(
    soulMarkdown,
    options?.rendererVersion ?? DEFAULT_PROMPT_RENDERER_VERSION,
  );
  if (soul.length > 0) {
    const trimmedSoul: string = soul.length > 2200 ? `${soul.substring(0, 2200)}…` : soul;
    blocks.push(`【人设与相处风格】\n${trimmedSoul}`);
  }
  const memoriesText: string = formatVoiceMemoriesForPrompt(
    options?.coreMemories ?? [],
    options?.memoryBudgetChars ?? VOICE_DEFAULT_MEMORY_BUDGET_CHARS,
  );
  if (memoriesText.length > 0) {
    blocks.push(`【用户核心记忆与长期偏好】\n${memoriesText}`);
  }
  const recentSummary: string = options?.recentContextSummary !== undefined
    ? options.recentContextSummary.trim() : '';
  if (recentSummary.length > 0) {
    blocks.push(`【本会话近期上下文摘要】\n${recentSummary}`);
  }
  if (options?.isReconnect === true) {
    const reconnectTranscript: string = options.reconnectRecentTranscript !== undefined
      ? options.reconnectRecentTranscript.trim() : '';
    const reconnectLines: string[] = [
      '【通话无缝续连提示】刚才网络短暂波动，这仍是同一通电话，请自然顺接刚才的话题继续聊，不要重新打招呼或自我介绍。',
    ];
    if (reconnectTranscript.length > 0) {
      reconnectLines.push(`断线前刚刚聊到：\n${reconnectTranscript}`);
    }
    blocks.push(reconnectLines.join('\n'));
  }
  return blocks.join('\n\n');
};

export const buildGeminiLiveInitialTurns = (messages: UIMessage[]): GeminiLiveClientTurn[] => {
  const items: CodexRealtimeInitialItem[] = buildCodexRealtimeInitialItems(messages);
  const out: GeminiLiveClientTurn[] = [];
  for (let i: number = 0; i < items.length; i++) {
    out.push({
      role: items[i].role === 'assistant' ? 'model' : 'user',
      text: items[i].text,
    });
  }
  return out;
};

// ===== Inbound Multi-Part Server Event Parser =====

const asRecord = (val: Object | undefined): Record<string, Object> | null => {
  if (val === undefined || val === null || typeof val !== 'object' || Array.isArray(val)) {
    return null;
  }
  return val as Record<string, Object>;
};

const readStr = (rec: Record<string, Object>, key: string): string => {
  const v = rec[key];
  return typeof v === 'string' ? v as string : '';
};

const readBool = (rec: Record<string, Object>, key: string): boolean | undefined => {
  const v = rec[key];
  return typeof v === 'boolean' ? v as boolean : undefined;
};

export const parseGeminiLiveServerMessage = (rawJson: string): GeminiLiveServerEvent[] => {
  const events: GeminiLiveServerEvent[] = [];
  let rootObj: Record<string, Object> | null = null;
  try {
    const parsed = JSON.parse(rawJson) as Object;
    rootObj = asRecord(parsed);
  } catch (_e) {
    return events;
  }
  if (rootObj === null) return events;

  // 1. Setup complete
  if (rootObj['setupComplete'] !== undefined) {
    events.push({ type: 'setup.complete' });
  }

  // 2. Server error envelope
  const errObj: Record<string, Object> | null = asRecord(rootObj['error']);
  if (errObj !== null) {
    const codeRaw = errObj['code'];
    const codeStr: string | null = typeof codeRaw === 'string'
      ? codeRaw as string
      : (typeof codeRaw === 'number' ? String(codeRaw) : null);
    const msg: string = readStr(errObj, 'message') || 'Gemini Live 服务端返回错误';
    events.push({ type: 'error', code: codeStr, message: msg });
  }

  // 3. Server content (audio parts, transcriptions, interrupted, turnComplete)
  const serverContent: Record<string, Object> | null = asRecord(rootObj['serverContent']);
  if (serverContent !== null) {
    if (readBool(serverContent, 'interrupted') === true) {
      events.push({ type: 'interrupted' });
    }

    const inputTrans: Record<string, Object> | null = asRecord(serverContent['inputTranscription']);
    if (inputTrans !== null) {
      const text: string = readStr(inputTrans, 'text');
      if (text.length > 0) {
        events.push({ type: 'input_transcript', text: text });
      }
    }

    const modelTurn: Record<string, Object> | null = asRecord(serverContent['modelTurn']);
    if (modelTurn !== null && Array.isArray(modelTurn['parts'])) {
      const parts: Object[] = modelTurn['parts'] as Object[];
      for (let i: number = 0; i < parts.length; i++) {
        const partRec: Record<string, Object> | null = asRecord(parts[i]);
        if (partRec === null) continue;
        const inlineData: Record<string, Object> | null = asRecord(partRec['inlineData']);
        if (inlineData !== null) {
          const data: string = readStr(inlineData, 'data');
          const mimeType: string = readStr(inlineData, 'mimeType') || 'audio/pcm;rate=24000';
          if (data.length > 0) {
            events.push({ type: 'audio.chunk', dataBase64: data, mimeType: mimeType });
          }
        }
      }
    }

    const outputTrans: Record<string, Object> | null = asRecord(serverContent['outputTranscription']);
    if (outputTrans !== null) {
      const text: string = readStr(outputTrans, 'text');
      if (text.length > 0) {
        events.push({ type: 'output_transcript', text: text });
      }
    }

    const status: string = readStr(serverContent, 'interactionStatus');
    if (status === 'IN_PROGRESS' || status === 'IDLE') {
      events.push({ type: 'interaction.status', status: status });
    }
    if (readBool(serverContent, 'turnComplete') === true) {
      events.push({ type: 'turn.complete' });
    }
  }

  // 5. Tool call (async NON_BLOCKING function calls)
  const toolCall: Record<string, Object> | null = asRecord(rootObj['toolCall']);
  if (toolCall !== null && Array.isArray(toolCall['functionCalls'])) {
    const calls: Object[] = toolCall['functionCalls'] as Object[];
    for (let i: number = 0; i < calls.length; i++) {
      const fc: Record<string, Object> | null = asRecord(calls[i]);
      if (fc === null) continue;
      const callId: string = readStr(fc, 'id');
      const name: string = readStr(fc, 'name');
      const argsRec: Record<string, Object> | null = asRecord(fc['args']);
      const prompt: string = argsRec !== null
        ? (readStr(argsRec, 'prompt') || readStr(argsRec, 'task') || readStr(argsRec, 'query'))
        : '';
      const rawArgsJson: string = argsRec !== null ? JSON.stringify(argsRec) : '{}';
      if (name.length > 0 && callId.length > 0) {
        events.push({
          type: 'tool.call',
          callId: callId,
          name: name,
          prompt: prompt,
          rawArgsJson: rawArgsJson,
        });
      }
    }
  }

  // 6. Tool call cancellation
  const toolCancel: Record<string, Object> | null = asRecord(rootObj['toolCallCancellation']);
  if (toolCancel !== null && Array.isArray(toolCancel['ids'])) {
    const rawIds: Object[] = toolCancel['ids'] as Object[];
    const ids: string[] = [];
    for (let i: number = 0; i < rawIds.length; i++) {
      if (typeof rawIds[i] === 'string' && (rawIds[i] as string).trim().length > 0) {
        ids.push((rawIds[i] as string).trim());
      }
    }
    if (ids.length > 0) {
      events.push({ type: 'tool.cancel', ids: ids });
    }
  }

  // 7. Session resumption handle update
  const resumption: Record<string, Object> | null = asRecord(rootObj['sessionResumptionUpdate']);
  if (resumption !== null) {
    const handle: string = readStr(resumption, 'newHandle').trim();
    const resumableFlag: boolean | undefined = readBool(resumption, 'resumable');
    const resumable: boolean = resumableFlag !== false && handle.length > 0;
    events.push({ type: 'session.resumption', handle: handle, resumable: resumable });
  }

  // 8. GoAway warning before server-side connection reset
  const goAway: Record<string, Object> | null = asRecord(rootObj['goAway']);
  if (goAway !== null) {
    const timeLeft: string = readStr(goAway, 'timeLeft');
    events.push({ type: 'go_away', timeLeft: timeLeft });
  }

  return events;
};

export const localizeGeminiLiveError = (code: string | null, rawMessage: string): string => {
  const msg: string = rawMessage.trim();
  const lower: string = `${code ?? ''} ${msg}`.toLowerCase();
  if (lower.includes('api key') || lower.includes('401') || lower.includes('unauthenticated') || lower.includes('invalid_argument') && lower.includes('key')) {
    return 'Gemini API Key 无效或未授权，请检查「设置 › 模型服务商」中的 Google Gemini 配置。';
  }
  if (lower.includes('403') || lower.includes('permission_denied')) {
    return '当前 Gemini 账号或代理无权访问实时语音接口，请检查 API 权限或地区限制。';
  }
  if (lower.includes('429') || lower.includes('quota') || lower.includes('resource_exhausted')) {
    return 'Gemini 实时语音当前配额不足或请求过于频繁，请稍后再试或切换标准语音。';
  }
  if (lower.includes('404') || lower.includes('not_found')) {
    return '所选 Gemini Live 模型当前接口不可用，请检查代理地址或改用官方接口。';
  }
  return 'Gemini Live 实时语音连接异常，请稍后重试。';
};

// ===== GeminiLiveVoiceTransport (Bidirectional WS + Silent GoAway Rollover) =====

interface OpenedSessionResult {
  conn: CodexRealtimeWebSocketConnection;
  socketEpoch: number;
  bufferedEvents: GeminiLiveServerEvent[];
}

export class GeminiLiveVoiceTransport {
  private readonly deps: GeminiLiveTransportDeps;
  private activeConn: CodexRealtimeWebSocketConnection | null = null;
  private callbacks: GeminiLiveTransportCallbacks | null = null;
  private lastConnectOptions: GeminiLiveConnectOptions | null = null;
  private lastCredentials: GeminiLiveCredentials | null = null;
  private resumptionHandle: string = '';
  private model: GeminiLiveModelId = DEFAULT_GEMINI_LIVE_MODEL;
  private transportEpoch: number = 0;
  private activeSocketEpoch: number = 0;
  private socketSequence: number = 0;
  private goAwayPending: boolean = false;
  private pendingToolIds: Set<string> = new Set<string>();
  private toolRevision: number = 0;
  private rolloverDisconnect: string = '';
  private cancelHandshake: (() => void) | null = null;
  private connected: boolean = false;
  private rollingOver: boolean = false;

  constructor(deps: GeminiLiveTransportDeps) {
    this.deps = deps;
  }

  isConnected(): boolean {
    return this.connected && this.activeConn !== null;
  }

  isToolCallPending(callId: string): boolean {
    return this.pendingToolIds.has(callId);
  }

  latestResumptionHandle(): string {
    return this.resumptionHandle;
  }

  activeModel(): GeminiLiveModelId {
    return this.model;
  }

  async connect(
    options: GeminiLiveConnectOptions,
    callbacks: GeminiLiveTransportCallbacks,
  ): Promise<void> {
    this.closeGracefully();
    const epoch: number = ++this.transportEpoch;
    this.callbacks = callbacks;
    this.lastConnectOptions = options;
    this.model = options.model ?? DEFAULT_GEMINI_LIVE_MODEL;
    this.resumptionHandle = options.resumptionHandle !== undefined ? options.resumptionHandle.trim() : '';

    const creds: GeminiLiveCredentials = await this.deps.credentialProvider.resolveCredentials(
      options.preferredProviderId,
    );
    if (this.transportEpoch !== epoch) return;
    this.lastCredentials = creds;

    let opened: OpenedSessionResult;
    try {
      opened = await this.openAndHandshake(epoch, creds, options, this.resumptionHandle);
    } catch (err) {
      // A failed resume must not keep retrying the same server checkpoint.
      if (this.transportEpoch === epoch) this.resumptionHandle = '';
      throw err;
    }
    if (this.transportEpoch !== epoch) {
      opened.conn.close();
      return;
    }

    this.activateSocket(epoch, opened);
  }

  private activateSocket(epoch: number, opened: OpenedSessionResult): void {
    this.activeConn = opened.conn;
    this.activeSocketEpoch = opened.socketEpoch;
    this.connected = true;
    for (const event of opened.bufferedEvents) {
      if (this.transportEpoch !== epoch || this.activeSocketEpoch !== opened.socketEpoch) break;
      this.dispatchSocketEvent(epoch, event);
    }
  }

  private dispatchSocketEvent(epoch: number, event: GeminiLiveServerEvent): void {
    if (event.type === 'session.resumption') {
      this.resumptionHandle = event.resumable ? event.handle : '';
    } else if (event.type === 'tool.call') {
      this.pendingToolIds.add(event.callId);
      this.toolRevision++;
      this.resumptionHandle = '';
    } else if (event.type === 'tool.cancel') {
      for (const id of event.ids) this.pendingToolIds.delete(id);
    } else if (event.type === 'go_away') {
      this.goAwayPending = true;
    }
    if (event.type === 'error') {
      this.callbacks?.onEvent({ type: 'error', code: event.code, message: localizeGeminiLiveError(event.code, event.message) });
    } else {
      this.callbacks?.onEvent(event);
    }
    if (event.type === 'go_away' || event.type === 'session.resumption') this.handleGoAway(epoch);
  }

  private async openAndHandshake(
    transportEpoch: number,
    creds: GeminiLiveCredentials,
    options: GeminiLiveConnectOptions,
    resumptionHandle: string,
  ): Promise<OpenedSessionResult> {
    const socketEpoch: number = ++this.socketSequence;
    const reqSpec: CodexRealtimeSidebandRequestSpec = buildGeminiLiveWebSocketRequest(creds);
    const setupTimeoutMs: number = this.deps.setupTimeoutMs ?? GEMINI_LIVE_SETUP_TIMEOUT_MS;

    let setupResolved: boolean = false;
    let closed: boolean = false;
    let resolveSetup: (() => void) | null = null;
    let rejectSetup: ((err: Error) => void) | null = null;
    const setupDone: Promise<void> = new Promise<void>(
      (resolve: () => void, reject: (err: Error) => void): void => {
        resolveSetup = resolve;
        rejectSetup = reject;
      },
    );
    setupDone.catch((): void => {});
    const bufferedEvents: GeminiLiveServerEvent[] = [];

    const wsCallbacks: CodexRealtimeWebSocketCallbacks = {
      onMessage: (rawText: string): void => {
        if (this.transportEpoch !== transportEpoch || closed) return;
        const events: GeminiLiveServerEvent[] = parseGeminiLiveServerMessage(rawText);
        for (const ev of events) {
          if (ev.type === 'setup.complete') {
            setupResolved = true;
            resolveSetup?.();
          } else if (!setupResolved && ev.type === 'error') {
            rejectSetup?.(new GeminiLiveError('server_error', localizeGeminiLiveError(ev.code, ev.message)));
          } else if (this.activeSocketEpoch === socketEpoch) {
            this.dispatchSocketEvent(transportEpoch, ev);
          } else if (socketEpoch > this.activeSocketEpoch) {
            bufferedEvents.push(ev);
          }
        }
      },
      onClose: (reason: string): void => {
        closed = true;
        if (this.transportEpoch !== transportEpoch) return;
        const message: string = localizeGeminiLiveError(null, reason);
        if (!setupResolved) {
          rejectSetup?.(new GeminiLiveError('connect_failed', message));
          return;
        }
        if (this.activeSocketEpoch !== socketEpoch) return;
        this.connected = false;
        this.activeConn = null;
        if (this.rollingOver) {
          this.rolloverDisconnect = message;
        } else {
          this.callbacks?.onDisconnect(message);
        }
      },
    };

    let conn: CodexRealtimeWebSocketConnection;
    try {
      conn = await this.deps.webSocketConnector.connect(reqSpec, wsCallbacks);
    } catch (err) {
      const msg: string = err instanceof Error ? err.message : String(err);
      throw new GeminiLiveError('connect_failed', localizeGeminiLiveError(null, msg));
    }

    if (this.transportEpoch !== transportEpoch) {
      conn.close();
      throw new GeminiLiveError('not_connected', 'Gemini Live 连接已取消。');
    }
    const turns: GeminiLiveClientTurn[] = [];
    if (resumptionHandle.length === 0 && options.initialItems !== undefined) {
      for (const item of options.initialItems) {
        if (item.text.trim().length > 0) {
          turns.push({ role: item.role === 'assistant' ? 'model' : 'user', text: item.text });
        }
      }
    }
    const setupPayload: string = buildGeminiLiveSetupMessage({
      model: options.model ?? DEFAULT_GEMINI_LIVE_MODEL,
      voice: options.voice ?? DEFAULT_GEMINI_LIVE_VOICE,
      instructions: options.instructions,
      allowSendToChat: options.allowSendToChat,
      resumptionHandle: resumptionHandle.length > 0 ? resumptionHandle : undefined,
      seedHistory: turns.length > 0,
    });
    const cancelHandshake = (): void => {
      conn.close();
      rejectSetup?.(new GeminiLiveError('not_connected', 'Gemini Live 连接已取消。'));
    };
    this.cancelHandshake = cancelHandshake;
    const timeoutTimer = setTimeout((): void => {
      rejectSetup?.(new GeminiLiveError('setup_timeout', 'Gemini Live 握手超时，请检查网络或代理设置。'));
    }, setupTimeoutMs);
    try {
      await Promise.all([conn.sendText(setupPayload), setupDone]);
      if (turns.length > 0 && !closed && this.transportEpoch === transportEpoch) {
        await conn.sendText(buildGeminiLiveClientContentMessage(turns, true));
      }
      if (closed) throw new GeminiLiveError('connect_failed', localizeGeminiLiveError(null, ''));
    } catch (err) {
      conn.close();
      if (err instanceof GeminiLiveError) throw err;
      throw new GeminiLiveError('connect_failed', localizeGeminiLiveError(null, String(err)));
    } finally {
      clearTimeout(timeoutTimer);
      if (this.cancelHandshake === cancelHandshake) this.cancelHandshake = null;
    }
    return { conn: conn, socketEpoch: socketEpoch, bufferedEvents: bufferedEvents };
  }

  private handleGoAway(epoch: number): void {
    if (!this.goAwayPending || this.rollingOver || this.transportEpoch !== epoch) return;
    if (this.lastConnectOptions === null || this.lastCredentials === null ||
      this.resumptionHandle.length === 0 || this.pendingToolIds.size > 0) return;
    this.rollingOver = true;
    this.rolloverDisconnect = '';
    const handleToUse: string = this.resumptionHandle;
    const toolRevision: number = this.toolRevision;
    const oldConn: CodexRealtimeWebSocketConnection | null = this.activeConn;
    this.openAndHandshake(epoch, this.lastCredentials, this.lastConnectOptions, handleToUse)
      .then((opened: OpenedSessionResult): void => {
        if (this.transportEpoch !== epoch) {
          opened.conn.close();
          return;
        }
        // A tool issued on the old socket after its checkpoint belongs to that socket.
        if (this.toolRevision !== toolRevision || this.resumptionHandle.length === 0) {
          opened.conn.close();
          this.rollingOver = false;
          if (this.rolloverDisconnect.length > 0) {
            this.callbacks?.onDisconnect(this.rolloverDisconnect);
          } else {
            this.handleGoAway(epoch);
          }
          return;
        }
        this.goAwayPending = false;
        this.rollingOver = false;
        this.activateSocket(epoch, opened);
        oldConn?.close();
        this.callbacks?.onSessionResumed?.(handleToUse);
      }).catch((): void => {
        if (this.transportEpoch !== epoch) return;
        this.rollingOver = false;
        if (this.rolloverDisconnect.length > 0) {
          this.callbacks?.onDisconnect(this.rolloverDisconnect);
        } else {
          this.callbacks?.onSilentRolloverNotice?.('Gemini Live 续连准备未完成。');
        }
      });
  }

  async sendAudioPcmBase64(
    pcm16Base64: string,
    sampleRate: number = GEMINI_LIVE_INPUT_SAMPLE_RATE,
  ): Promise<void> {
    if (!this.connected || this.activeConn === null || pcm16Base64.length === 0) return;
    await this.activeConn.sendText(buildGeminiLiveAudioInputMessage(pcm16Base64, sampleRate));
  }

  async sendAudioStreamEnd(): Promise<void> {
    if (!this.connected || this.activeConn === null) return;
    await this.activeConn.sendText(buildGeminiLiveAudioStreamEndMessage());
  }

  async sendTextInput(text: string): Promise<void> {
    if (!this.connected || this.activeConn === null) {
      throw new GeminiLiveError('not_connected', 'Gemini Live 语音通道尚未连接。');
    }
    const clean: string = text.trim();
    if (clean.length === 0) return;
    await this.activeConn.sendText(buildGeminiLiveTextInputMessage(clean));
  }

  async sendContextAppend(text: string, interruptActiveGeneration: boolean = false): Promise<void> {
    if (!this.connected || this.activeConn === null) {
      throw new GeminiLiveError('not_connected', 'Gemini Live 语音通道尚未连接。');
    }
    const clean: string = text.trim();
    if (clean.length === 0) return;
    await this.activeConn.sendText(buildGeminiLiveClientContentMessage(
      [{ role: 'user', text: clean }],
      interruptActiveGeneration,
    ));
  }

  async sendToolResponse(
    callId: string,
    resultText: string,
    toolName: string = GEMINI_LIVE_DELEGATE_TOOL_NAME,
  ): Promise<void> {
    if (!this.connected || this.activeConn === null) {
      throw new GeminiLiveError('not_connected', 'Gemini Live 语音通道尚未连接。');
    }
    // Extended thinking does not support function scheduling field; standard 3.8 Live supports WHEN_IDLE.
    const scheduling: 'WHEN_IDLE' | undefined = toolName === 'send_to_chat' || this.model === 'gemini-3.8-live-extended-thinking'
      ? undefined : 'WHEN_IDLE';
    const conn: CodexRealtimeWebSocketConnection = this.activeConn;
    await conn.sendText(buildGeminiLiveToolResponseMessage(callId, toolName, resultText, scheduling));
    if (this.activeConn === conn) {
      this.pendingToolIds.delete(callId);
      this.handleGoAway(this.transportEpoch);
    }
  }

  closeGracefully(): void {
    this.transportEpoch++;
    this.cancelHandshake?.();
    this.cancelHandshake = null;
    this.connected = false;
    this.rollingOver = false;
    this.goAwayPending = false;
    this.pendingToolIds.clear();
    this.resumptionHandle = '';
    this.lastCredentials = null;
    this.lastConnectOptions = null;
    const conn: CodexRealtimeWebSocketConnection | null = this.activeConn;
    this.activeConn = null;
    this.callbacks = null;
    if (conn !== null) {
      conn.close();
    }
  }
}
