// gemini_transcribe_protocol.ts — Gemini Transcribe Live 1 (gemini-transcribe-live-1) 纯 ArkTS 协议与流式会话控制器
// 严格遵循 Frozen Spec v1.0（gemini-transcribe-live-1-contract.md）与官方文档（ref-gemini-live-transcribe.md）：
// 1. 复用 buildGeminiLiveWebSocketRequest / CodexRealtimeWebSocketConnector，v1beta BidiGenerateContent + x-goog-api-key；
// 2. 固定 models/gemini-transcribe-live-1、responseModalities: ["TEXT"]、languageCodes: []、Hybrid VAD (disabled: false)、VERBATIM 默认模式；
// 3. 绝不发送已废弃 realtimeInput.media/mediaChunks、SMART、wordTimestamp、diarization、sourceText；
// 4. Hybrid VAD 双路径幂等提交（零双触发、用户续说延后定稿、空定稿不提前消费字幕、超时换链隔离迟到回包）；
// 5. PTT 首连握手期松手自动等待 setupComplete 按序补发录音再发 audioStreamEnd；
// 6. TTS 播报期防回声门控 + 300ms 预录缓冲在停播 TTS 前先保存，换链/首连 1.5s 预录不吞开头音频；
// 7. 同帧 goAway 先处理完定稿再换链、9 分 20 秒静默轮转、旧连接回调按 socketEpoch 严格隔离、429 严格限次（首连直降、通话中最多 1 次）。

import type {
  CodexRealtimeSidebandRequestSpec,
  CodexRealtimeWebSocketCallbacks,
  CodexRealtimeWebSocketConnection,
  CodexRealtimeWebSocketConnector,
} from './codex_realtime_protocol.ts';
import { CodexRealtimeWebSocketConnectError } from './codex_realtime_protocol.ts';
import type { GeminiLiveCredentials } from './gemini_live_protocol.ts';
import {
  GEMINI_LIVE_DEFAULT_BASE_URL,
  buildGeminiLiveAudioInputMessage,
  buildGeminiLiveAudioStreamEndMessage,
  buildGeminiLiveWebSocketRequest,
} from './gemini_live_protocol.ts';
import {
  VOICE_SUSTAINED_SPEECH_MS,
  recommendedEndpointSilenceMs,
} from './voice_call_state.ts';

export const GEMINI_TRANSCRIBE_MODEL_ID: string = 'gemini-transcribe-live-1';
export const GEMINI_TRANSCRIBE_MODEL_PATH: string = 'models/gemini-transcribe-live-1';
export const GEMINI_TRANSCRIBE_INPUT_SAMPLE_RATE: number = 16000;
export const GEMINI_TRANSCRIBE_INPUT_MIME: string = 'audio/pcm;rate=16000';
export const GEMINI_TRANSCRIBE_BYTES_PER_MS: number = 32; // 16000 Hz * 2 bytes/sample / 1000 ms

export const GEMINI_TRANSCRIBE_SETUP_TIMEOUT_MS: number = 10000;
export const GEMINI_TRANSCRIBE_SERVER_FINAL_MERGE_MS: number = 550;
export const GEMINI_TRANSCRIBE_FINALIZE_FALLBACK_MS: number = 600;
export const GEMINI_TRANSCRIBE_ROLLOVER_INTERVAL_MS: number = 9 * 60 * 1000 + 20 * 1000; // 9m20s
export const GEMINI_TRANSCRIBE_RECONNECT_DELAYS_MS: number[] = [1000, 2500, 5000];
export const GEMINI_TRANSCRIBE_RATE_LIMIT_RETRY_DELAY_MS: number = 1500;

export const GEMINI_TRANSCRIBE_HANDSHAKE_PREBUFFER_MAX_BYTES: number = 48000; // 1.5s @ 16kHz mono s16le
export const GEMINI_TRANSCRIBE_BARGE_IN_PREBUFFER_MAX_BYTES: number = 9600; // 300ms @ 16kHz mono s16le
export const GEMINI_TRANSCRIBE_AUDIO_CHUNK_BYTES: number = 2560; // 80ms @ 16kHz mono s16le
export const GEMINI_TRANSCRIBE_MAX_AUDIO_CHUNK_BYTES: number = 6400; // 200ms hard cap

export const GEMINI_TRANSCRIBE_CUSTOM_VOCAB_DEFAULT_LIMIT: number = 100;
export const GEMINI_TRANSCRIBE_CUSTOM_VOCAB_HARD_LIMIT: number = 1000;

export const GEMINI_TRANSCRIBE_DEFAULT_SPEECH_RMS_THRESHOLD: number = 0.025;
export const GEMINI_TRANSCRIBE_DEFAULT_BARGE_IN_RMS_THRESHOLD: number = 0.045;

export const GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE: string = '未配置 Gemini API Key，已改用系统语音识别';
export const GEMINI_TRANSCRIBE_AUTH_ERROR_NOTICE: string = 'Gemini 语音识别密钥无效，已临时切回系统识别';
export const GEMINI_TRANSCRIBE_UNSUPPORTED_NOTICE: string = '当前接口暂不支持 Gemini 语音识别，已切回系统识别';
export const GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE: string = 'Gemini 语音识别繁忙，已临时切回系统识别';
export const GEMINI_TRANSCRIBE_NETWORK_FALLBACK_NOTICE: string = '网络不稳定，已临时切回系统识别';
export const GEMINI_TRANSCRIBE_SYSTEM_UNAVAILABLE_NOTICE: string = '语音识别暂不可用，请检查网络或系统语音权限';

export interface CustomVocabularyInput {
  agentDisplayName?: string;
  agentAliases?: string[];
  userNickname?: string;
  extraTerms?: string[];
  maxTerms?: number;
}

export interface GeminiTranscribeSetupOptions {
  customVocabulary?: string[];
  resumptionHandle?: string;
}

export type GeminiTranscribeServerEvent =
  | { type: 'setup.complete' }
  | { type: 'interim_transcript'; text: string }
  | { type: 'final_transcript'; text: string; languageCode: string }
  | { type: 'turn.complete' }
  | { type: 'session.resumption'; handle: string; resumable: boolean }
  | { type: 'go_away'; timeLeft: string }
  | { type: 'error'; code: string | null; status: string | null; message: string };

export type GeminiTranscribeErrorKind =
  'missing_key' | 'auth_error' | 'unsupported_endpoint' | 'rate_limited' | 'transient_network';

export interface GeminiTranscribeClassifiedError {
  kind: GeminiTranscribeErrorKind;
  recoverable: boolean;
  userMessage: string;
}

export interface GeminiTranscribeSessionCallbacks {
  onPartialTranscript: (text: string) => void;
  onFinalTranscript: (text: string) => void;
  onAutoBargeIn?: () => void;
  onFallbackToSystem: (reason: string) => void;
  onSessionRolledOver?: (usedHandle: boolean) => void;
}

export type GeminiTranscribeTimerCancel = () => void;

export interface GeminiTranscribeSessionDeps {
  webSocketConnector: CodexRealtimeWebSocketConnector;
  encodeBase64?: (bytes: Uint8Array) => string;
  scheduleTimer?: (fn: () => void, delayMs: number) => GeminiTranscribeTimerCancel;
  setupTimeoutMs?: number;
  serverFinalMergeMs?: number;
  finalizeFallbackMs?: number;
  rolloverIntervalMs?: number;
  reconnectDelaysMs?: number[];
  rateLimitRetryDelayMs?: number;
  speechRmsThreshold?: number;
  bargeInRmsThreshold?: number;
  sustainedBargeInMs?: number;
  minAudioChunkBytes?: number;
}

export interface GeminiTranscribeSessionStartOptions {
  credentials: GeminiLiveCredentials;
  customVocabulary?: string[];
  pushToTalk?: boolean;
  initiallyPaused?: boolean;
}

// ===== Redaction & URL Normalization =====

export const redactGeminiApiKey = (text: string, apiKey: string = ''): string => {
  let out: string = text.replace(/([?&]key=)[^&\s]+/gi, '$1[REDACTED]');
  const trimmedKey: string = apiKey.trim();
  if (trimmedKey.length > 0) {
    out = out.split(trimmedKey).join('[REDACTED]');
  }
  return out;
};

export const normalizeGeminiTranscribeBaseUrl = (baseUrl: string): string => {
  const raw: string = baseUrl.trim();
  if (raw.length === 0) return GEMINI_LIVE_DEFAULT_BASE_URL;
  const schemeIdx: number = raw.indexOf('://');
  if (schemeIdx <= 0) return raw;
  const afterScheme: string = raw.substring(schemeIdx + 3);
  const hashIdx: number = afterScheme.indexOf('#');
  const withoutHash: string = hashIdx >= 0 ? afterScheme.substring(0, hashIdx) : afterScheme;
  const queryIdx: number = withoutHash.indexOf('?');
  const hostAndPath: string = queryIdx >= 0 ? withoutHash.substring(0, queryIdx) : withoutHash;
  const query: string = queryIdx >= 0 ? withoutHash.substring(queryIdx + 1) : '';
  const proxyParams: string = query.split('&').filter((pair: string): boolean => {
    return pair.length > 0 && pair.split('=')[0].toLowerCase() !== 'key';
  }).join('&');
  const existingQuery: string = proxyParams.length > 0 ? `?${proxyParams}` : '';
  const schemePrefix: string = raw.substring(0, schemeIdx + 3);
  const slashIdx: number = hostAndPath.indexOf('/');
  if (slashIdx < 0 || hostAndPath.indexOf('BidiGenerateContent', slashIdx) >= 0) {
    return `${schemePrefix}${hostAndPath}${existingQuery}`;
  }
  const schemeAndHost: string = schemePrefix + hostAndPath.substring(0, slashIdx);
  let path: string = hostAndPath.substring(slashIdx);

  while (path.endsWith('/')) {
    path = path.substring(0, path.length - 1);
  }
  if (path.endsWith('/models')) {
    path = path.substring(0, path.length - '/models'.length);
    while (path.endsWith('/')) {
      path = path.substring(0, path.length - 1);
    }
  }
  if (path.endsWith('/v1alpha')) {
    path = path.substring(0, path.length - '/v1alpha'.length) + '/v1beta';
  } else if (path.endsWith('/v1')) {
    path = path.substring(0, path.length - '/v1'.length) + '/v1beta';
  }
  return `${schemeAndHost}${path}${existingQuery}`;
};

export const buildGeminiTranscribeWebSocketRequest = (
  credentials: GeminiLiveCredentials,
): CodexRealtimeSidebandRequestSpec => {
  const normalizedCreds: GeminiLiveCredentials = {
    apiKey: credentials.apiKey,
    baseUrl: normalizeGeminiTranscribeBaseUrl(credentials.baseUrl),
    providerId: credentials.providerId,
    providerName: credentials.providerName,
  };
  return buildGeminiLiveWebSocketRequest(normalizedCreds);
};

// ===== Custom Vocabulary Sanitization (§3) =====

const DIGIT_RUN_8_PATTERN: RegExp = /\d{8,}/;
const PATH_OR_JSON_SYMBOL_PATTERN: RegExp = /[{}\[\]\/\\=]/;

const isBlockedVocabularyTerm = (cleaned: string): boolean => {
  const lower: string = cleaned.toLowerCase();
  if (lower.indexOf('sk-') >= 0
    || cleaned.indexOf('AIza') >= 0
    || lower.indexOf('ghp_') >= 0
    || lower.indexOf('gho_') >= 0
    || lower.indexOf('xox') >= 0
    || lower.indexOf('bearer ') >= 0
    || cleaned.indexOf('eyJ') >= 0) {
    return true;
  }
  if (lower.indexOf('http://') >= 0
    || lower.indexOf('https://') >= 0
    || cleaned.indexOf('://') >= 0
    || cleaned.indexOf('@') >= 0) {
    return true;
  }
  if (DIGIT_RUN_8_PATTERN.test(cleaned)) {
    return true;
  }
  if (PATH_OR_JSON_SYMBOL_PATTERN.test(cleaned)) {
    return true;
  }
  return false;
};

export const sanitizeCustomVocabularyTerms = (
  rawTerms: string[],
  maxTerms: number = GEMINI_TRANSCRIBE_CUSTOM_VOCAB_DEFAULT_LIMIT,
): string[] => {
  const cap: number = Math.max(0, Math.min(Math.floor(maxTerms), GEMINI_TRANSCRIBE_CUSTOM_VOCAB_HARD_LIMIT));
  if (cap === 0 || rawTerms.length === 0) return [];

  const result: string[] = [];
  const seenLower: Set<string> = new Set<string>();

  for (let i: number = 0; i < rawTerms.length; i++) {
    if (result.length >= cap) break;
    const raw: string = rawTerms[i];
    if (/[\r\n\u2028\u2029]/.test(raw)) continue;
    const cleaned: string = raw.trim().replace(/\s+/g, ' ');
    if (cleaned.length < 2 || cleaned.length > 40) continue;
    if (isBlockedVocabularyTerm(cleaned)) continue;
    const key: string = cleaned.toLowerCase();
    if (seenLower.has(key)) continue;
    seenLower.add(key);
    result.push(cleaned);
  }
  return result;
};

export const buildCustomVocabulary = (input: CustomVocabularyInput): string[] => {
  const candidates: string[] = ['Amber'];
  if (input.agentDisplayName !== undefined && input.agentDisplayName.length > 0) {
    candidates.push(input.agentDisplayName);
  }
  if (input.agentAliases !== undefined) {
    for (let i: number = 0; i < input.agentAliases.length; i++) {
      candidates.push(input.agentAliases[i]);
    }
  }
  if (input.userNickname !== undefined && input.userNickname.length > 0) {
    candidates.push(input.userNickname);
  }
  if (input.extraTerms !== undefined) {
    for (let i: number = 0; i < input.extraTerms.length; i++) {
      candidates.push(input.extraTerms[i]);
    }
  }
  const limit: number = input.maxTerms !== undefined ? input.maxTerms : GEMINI_TRANSCRIBE_CUSTOM_VOCAB_DEFAULT_LIMIT;
  return sanitizeCustomVocabularyTerms(candidates, limit);
};

// ===== Wire Payload Builders (§2.2 & §2.3) =====

export const buildGeminiTranscribeSetupMessage = (options?: GeminiTranscribeSetupOptions): string => {
  const generationConfig: Record<string, Object> = {
    'responseModalities': ['TEXT'],
  };

  const inputAudioTranscription: Record<string, Object> = {
    'languageCodes': [],
  };
  if (options !== undefined && options.customVocabulary !== undefined && options.customVocabulary.length > 0) {
    const vocab: string[] = sanitizeCustomVocabularyTerms(
      options.customVocabulary,
      GEMINI_TRANSCRIBE_CUSTOM_VOCAB_HARD_LIMIT,
    );
    if (vocab.length > 0) {
      inputAudioTranscription['customVocabulary'] = vocab;
    }
  }

  const automaticActivityDetection: Record<string, Object> = {
    'disabled': false,
  };
  const realtimeInputConfig: Record<string, Object> = {
    'automaticActivityDetection': automaticActivityDetection,
  };

  const sessionResumption: Record<string, Object> = {};
  if (options !== undefined && options.resumptionHandle !== undefined && options.resumptionHandle.trim().length > 0) {
    sessionResumption['handle'] = options.resumptionHandle.trim();
  }

  const setupObj: Record<string, Object> = {
    'model': GEMINI_TRANSCRIBE_MODEL_PATH,
    'generationConfig': generationConfig,
    'inputAudioTranscription': inputAudioTranscription,
    'realtimeInputConfig': realtimeInputConfig,
    'sessionResumption': sessionResumption,
  };
  const envelope: Record<string, Object> = {
    'setup': setupObj,
  };
  return JSON.stringify(envelope);
};

export const buildGeminiTranscribeAudioInputMessage = (
  pcm16Base64: string,
  sampleRate: number = GEMINI_TRANSCRIBE_INPUT_SAMPLE_RATE,
): string => buildGeminiLiveAudioInputMessage(pcm16Base64, sampleRate);

export const buildGeminiTranscribeAudioStreamEndMessage = (): string =>
  buildGeminiLiveAudioStreamEndMessage();

// ===== Inbound Server Event Parser (§2.4 — camelCase & snake_case, ordered) =====

const asRecord = (val: Object | undefined): Record<string, Object> | null => {
  if (val === undefined || val === null || typeof val !== 'object' || Array.isArray(val)) {
    return null;
  }
  return val as Record<string, Object>;
};

const readStr = (rec: Record<string, Object>, key1: string, key2: string = ''): string => {
  const v1 = rec[key1];
  if (typeof v1 === 'string') return v1 as string;
  if (key2.length > 0) {
    const v2 = rec[key2];
    if (typeof v2 === 'string') return v2 as string;
  }
  return '';
};

const readBool = (rec: Record<string, Object>, key1: string, key2: string = ''): boolean | undefined => {
  const v1 = rec[key1];
  if (typeof v1 === 'boolean') return v1 as boolean;
  if (key2.length > 0) {
    const v2 = rec[key2];
    if (typeof v2 === 'boolean') return v2 as boolean;
  }
  return undefined;
};

const readRecord = (rec: Record<string, Object>, key1: string, key2: string = ''): Record<string, Object> | null => {
  const r1: Record<string, Object> | null = asRecord(rec[key1]);
  if (r1 !== null) return r1;
  if (key2.length > 0) {
    return asRecord(rec[key2]);
  }
  return null;
};

export const parseGeminiTranscribeServerMessage = (rawJson: string): GeminiTranscribeServerEvent[] => {
  const events: GeminiTranscribeServerEvent[] = [];
  let rootObj: Record<string, Object> | null = null;
  try {
    const parsed = JSON.parse(rawJson) as Object;
    rootObj = asRecord(parsed);
  } catch (_e) {
    return events;
  }
  if (rootObj === null) return events;

  // 1. Setup complete
  if (rootObj['setupComplete'] !== undefined || rootObj['setup_complete'] !== undefined) {
    events.push({ type: 'setup.complete' });
  }

  // 2. Server content FIRST (before goAway so same-frame final transcript is NEVER lost on goAway)
  const serverContent: Record<string, Object> | null = readRecord(rootObj, 'serverContent', 'server_content');
  if (serverContent !== null) {
    const interimObj: Record<string, Object> | null = readRecord(
      serverContent,
      'interimInputTranscription',
      'interim_input_transcription',
    );
    if (interimObj !== null) {
      const interimText: string = readStr(interimObj, 'text');
      if (interimText.length > 0) {
        events.push({ type: 'interim_transcript', text: interimText });
      }
    }

    const finalObj: Record<string, Object> | null = readRecord(
      serverContent,
      'inputTranscription',
      'input_transcription',
    );
    if (finalObj !== null) {
      const finalText: string = readStr(finalObj, 'text');
      const languageCode: string = readStr(finalObj, 'languageCode', 'language_code');
      events.push({ type: 'final_transcript', text: finalText, languageCode: languageCode });
    }

    const turnComplete: boolean | undefined = readBool(serverContent, 'turnComplete', 'turn_complete');
    const genComplete: boolean | undefined = readBool(serverContent, 'generationComplete', 'generation_complete');
    if (turnComplete === true || genComplete === true) {
      events.push({ type: 'turn.complete' });
    }
  }

  // 3. Session resumption handle update
  const resumption: Record<string, Object> | null = readRecord(
    rootObj,
    'sessionResumptionUpdate',
    'session_resumption_update',
  );
  if (resumption !== null) {
    const handle: string = readStr(resumption, 'newHandle', 'new_handle').trim();
    const resumableFlag: boolean | undefined = readBool(resumption, 'resumable');
    const resumable: boolean = resumableFlag !== false;
    events.push({ type: 'session.resumption', handle: handle, resumable: resumable });
  }

  // 4. GoAway (AFTER serverContent & sessionResumptionUpdate)
  const goAway: Record<string, Object> | null = readRecord(rootObj, 'goAway', 'go_away');
  if (goAway !== null) {
    const timeLeft: string = readStr(goAway, 'timeLeft', 'time_left');
    events.push({ type: 'go_away', timeLeft: timeLeft });
  }

  // 5. Server error envelope
  const errObj: Record<string, Object> | null = asRecord(rootObj['error']);
  if (errObj !== null) {
    const codeRaw = errObj['code'];
    const codeStr: string | null = typeof codeRaw === 'string'
      ? codeRaw as string
      : (typeof codeRaw === 'number' ? String(codeRaw) : null);
    const statusStr: string = readStr(errObj, 'status');
    const msg: string = readStr(errObj, 'message');
    events.push({
      type: 'error',
      code: codeStr,
      status: statusStr.length > 0 ? statusStr : null,
      message: msg,
    });
  }

  return events;
};

// ===== Error Classification (§2.6) =====

export const classifyGeminiTranscribeError = (
  code: string | number | null,
  status: string | null,
  rawMessage: string,
): GeminiTranscribeClassifiedError => {
  const codeStr: string = code === null ? '' : String(code).trim();
  const statusStr: string = status === null ? '' : status.trim();
  const safeRaw: string = redactGeminiApiKey(rawMessage).trim();
  const combined: string = `${codeStr} ${statusStr} ${safeRaw}`.toLowerCase();

  if (combined.indexOf('not_configured') >= 0 || combined.indexOf('missing api key') >= 0) {
    return {
      kind: 'missing_key',
      recoverable: false,
      userMessage: GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE,
    };
  }

  if (codeStr === '401' || codeStr === '403' || codeStr === '1008'
    || combined.indexOf('401') >= 0
    || combined.indexOf('403') >= 0
    || combined.indexOf('1008') >= 0
    || combined.indexOf('unauthenticated') >= 0
    || combined.indexOf('permission_denied') >= 0
    || combined.indexOf('api key not valid') >= 0
    || combined.indexOf('api_key_invalid') >= 0
    || combined.indexOf('invalid api key') >= 0) {
    return {
      kind: 'auth_error',
      recoverable: false,
      userMessage: GEMINI_TRANSCRIBE_AUTH_ERROR_NOTICE,
    };
  }

  if (codeStr === '429'
    || combined.indexOf('429') >= 0
    || combined.indexOf('resource_exhausted') >= 0
    || combined.indexOf('too many requests') >= 0
    || combined.indexOf('quota') >= 0
    || combined.indexOf('rate limit') >= 0) {
    return {
      kind: 'rate_limited',
      recoverable: true,
      userMessage: GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE,
    };
  }

  if (codeStr === '404' || codeStr === '400'
    || combined.indexOf('404') >= 0
    || combined.indexOf('not_found') >= 0
    || combined.indexOf('invalid_argument') >= 0
    || combined.indexOf('400 ') >= 0
    || combined.indexOf('code=400') >= 0
    || combined.indexOf('unsupported model') >= 0
    || combined.indexOf('model not found') >= 0) {
    return {
      kind: 'unsupported_endpoint',
      recoverable: false,
      userMessage: GEMINI_TRANSCRIBE_UNSUPPORTED_NOTICE,
    };
  }

  return {
    kind: 'transient_network',
    recoverable: true,
    userMessage: GEMINI_TRANSCRIBE_NETWORK_FALLBACK_NOTICE,
  };
};

// ===== Audio PCM Helpers (Pure ArkTS) =====

export const computePcm16Rms = (pcmBytes: Uint8Array): number => {
  const sampleCount: number = Math.floor(pcmBytes.byteLength / 2);
  if (sampleCount <= 0) return 0;
  let sumSquares: number = 0;
  for (let i: number = 0; i < sampleCount; i++) {
    const lo: number = pcmBytes[i * 2];
    const hi: number = pcmBytes[i * 2 + 1];
    let sample: number = (hi << 8) | lo;
    if (sample >= 0x8000) {
      sample -= 0x10000;
    }
    const norm: number = sample / 32768.0;
    sumSquares += norm * norm;
  }
  return Math.sqrt(sumSquares / sampleCount);
};

const BASE64_ALPHABET: string = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';

export const encodePcmBytesBase64 = (bytes: Uint8Array): string => {
  const len: number = bytes.byteLength;
  if (len === 0) return '';
  let out: string = '';
  let i: number = 0;
  while (i + 2 < len) {
    const triple: number = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
    out += BASE64_ALPHABET[(triple >> 18) & 0x3F]
      + BASE64_ALPHABET[(triple >> 12) & 0x3F]
      + BASE64_ALPHABET[(triple >> 6) & 0x3F]
      + BASE64_ALPHABET[triple & 0x3F];
    i += 3;
  }
  const rem: number = len - i;
  if (rem === 1) {
    const val: number = bytes[i] << 16;
    out += BASE64_ALPHABET[(val >> 18) & 0x3F]
      + BASE64_ALPHABET[(val >> 12) & 0x3F]
      + '==';
  } else if (rem === 2) {
    const val: number = (bytes[i] << 16) | (bytes[i + 1] << 8);
    out += BASE64_ALPHABET[(val >> 18) & 0x3F]
      + BASE64_ALPHABET[(val >> 12) & 0x3F]
      + BASE64_ALPHABET[(val >> 6) & 0x3F]
      + '=';
  }
  return out;
};

const isAsciiWordChar = (ch: string): boolean => {
  if (ch.length === 0) return false;
  const code: number = ch.charCodeAt(0);
  return (code >= 48 && code <= 57) || (code >= 65 && code <= 90) || (code >= 97 && code <= 122);
};

export const joinTranscriptSegments = (existing: string, incoming: string): string => {
  const left: string = existing.trim();
  const right: string = incoming.trim();
  if (left.length === 0) return right;
  if (right.length === 0) return left;
  const lastLeft: string = left.charAt(left.length - 1);
  const firstRight: string = right.charAt(0);
  if (isAsciiWordChar(lastLeft) && isAsciiWordChar(firstRight)) {
    return `${left} ${right}`;
  }
  return `${left}${right}`;
};

export class PcmByteRingBuffer {
  private readonly maxBytes: number;
  private chunks: Uint8Array[] = [];
  private bytesCount: number = 0;

  constructor(maxBytes: number) {
    this.maxBytes = Math.max(0, Math.floor(maxBytes));
  }

  push(chunk: Uint8Array): void {
    if (chunk.byteLength === 0 || this.maxBytes <= 0) return;
    this.chunks.push(chunk);
    this.bytesCount += chunk.byteLength;
    while (this.bytesCount > this.maxBytes && this.chunks.length > 0) {
      const oldest: Uint8Array = this.chunks[0];
      const excess: number = this.bytesCount - this.maxBytes;
      const trim: number = Math.min(oldest.byteLength, excess + (excess % 2));
      if (trim === oldest.byteLength) {
        this.chunks.shift();
      } else {
        this.chunks[0] = oldest.subarray(trim);
      }
      this.bytesCount -= trim;
    }
  }

  drain(): Uint8Array[] {
    if (this.chunks.length === 0) return [];
    const out: Uint8Array[] = this.chunks;
    this.chunks = [];
    this.bytesCount = 0;
    return out;
  }

  clear(): void {
    this.chunks = [];
    this.bytesCount = 0;
  }

  totalBytes(): number {
    return this.bytesCount;
  }
}

const defaultScheduleTimer = (fn: () => void, delayMs: number): GeminiTranscribeTimerCancel => {
  const handle = setTimeout(fn, delayMs);
  return (): void => {
    clearTimeout(handle);
  };
};

// ===== GeminiTranscribeSessionController =====

export class GeminiTranscribeSessionController {
  private readonly deps: GeminiTranscribeSessionDeps;
  private readonly callbacks: GeminiTranscribeSessionCallbacks;
  private readonly encodeBase64Fn: (bytes: Uint8Array) => string;
  private readonly scheduleTimerFn: (fn: () => void, delayMs: number) => GeminiTranscribeTimerCancel;
  private readonly setupTimeoutMs: number;
  private readonly serverFinalMergeMs: number;
  private readonly finalizeFallbackMs: number;
  private readonly rolloverIntervalMs: number;
  private readonly reconnectDelaysMs: number[];
  private readonly rateLimitRetryDelayMs: number;
  private readonly speechRmsThreshold: number;
  private readonly bargeInRmsThreshold: number;
  private readonly sustainedBargeInThresholdMs: number;
  private readonly minAudioChunkBytes: number;

  private active: boolean = false;
  private fallbackEmitted: boolean = false;
  private sessionEpoch: number = 0;
  private socketSequence: number = 0;
  private activeSocketEpoch: number = 0;
  private pendingSocketEpoch: number = 0;

  private activeConn: CodexRealtimeWebSocketConnection | null = null;
  private pendingConn: CodexRealtimeWebSocketConnection | null = null;
  private socketReady: boolean = false;
  private rollingOver: boolean = false;
  private rolloverPending: boolean = false;
  private hasEstablishedOnce: boolean = false;

  private credentials: GeminiLiveCredentials | null = null;
  private customVocabulary: string[] = [];
  private resumptionHandle: string = '';

  private pushToTalk: boolean = false;
  private endpointSilenceFloorMs: number = 0;
  private listeningPaused: boolean = false;
  private agentSpeaking: boolean = false;
  private allowAutoBargeIn: boolean = false;
  private sustainedBargeInMs: number = 0;
  private isUserSpeakingLocally: boolean = false;

  // Utterance state
  private utteranceToken: number = 0;
  private accumulatedFinal: string = '';
  private interimText: string = '';
  private awaitingServerFinal: boolean = false;
  private awaitingUtteranceToken: number = -1;
  private pendingCommitAfterSetup: boolean = false;
  private hasSentAudioInCurrentUtterance: boolean = false;

  // Prebuffers & chunk accumulator
  private readonly handshakePrebuffer: PcmByteRingBuffer = new PcmByteRingBuffer(
    GEMINI_TRANSCRIBE_HANDSHAKE_PREBUFFER_MAX_BYTES,
  );
  private readonly bargeInPrebuffer: PcmByteRingBuffer = new PcmByteRingBuffer(
    GEMINI_TRANSCRIBE_BARGE_IN_PREBUFFER_MAX_BYTES,
  );
  private pendingAudioTail: Uint8Array[] = [];
  private pendingAudioTailBytes: number = 0;

  // Retry counters
  private networkReconnectAttempts: number = 0;
  private rateLimitRetryUsed: boolean = false;
  private rateLimitRetryPending: boolean = false;

  // Timers (null means inactive)
  private cancelSetupTimer: GeminiTranscribeTimerCancel | null = null;
  private cancelClientSilenceTimer: GeminiTranscribeTimerCancel | null = null;
  private cancelServerFinalMergeTimer: GeminiTranscribeTimerCancel | null = null;
  private cancelFinalizeFallbackTimer: GeminiTranscribeTimerCancel | null = null;
  private cancelRolloverMaxDurationTimer: GeminiTranscribeTimerCancel | null = null;
  private cancelReconnectTimer: GeminiTranscribeTimerCancel | null = null;

  constructor(deps: GeminiTranscribeSessionDeps, callbacks: GeminiTranscribeSessionCallbacks) {
    this.deps = deps;
    this.callbacks = callbacks;
    this.encodeBase64Fn = deps.encodeBase64 !== undefined ? deps.encodeBase64 : encodePcmBytesBase64;
    this.scheduleTimerFn = deps.scheduleTimer !== undefined ? deps.scheduleTimer : defaultScheduleTimer;
    this.setupTimeoutMs = deps.setupTimeoutMs !== undefined ? deps.setupTimeoutMs : GEMINI_TRANSCRIBE_SETUP_TIMEOUT_MS;
    this.serverFinalMergeMs = deps.serverFinalMergeMs !== undefined
      ? deps.serverFinalMergeMs : GEMINI_TRANSCRIBE_SERVER_FINAL_MERGE_MS;
    this.finalizeFallbackMs = deps.finalizeFallbackMs !== undefined
      ? deps.finalizeFallbackMs : GEMINI_TRANSCRIBE_FINALIZE_FALLBACK_MS;
    this.rolloverIntervalMs = deps.rolloverIntervalMs !== undefined
      ? deps.rolloverIntervalMs : GEMINI_TRANSCRIBE_ROLLOVER_INTERVAL_MS;
    this.reconnectDelaysMs = deps.reconnectDelaysMs !== undefined
      ? deps.reconnectDelaysMs : GEMINI_TRANSCRIBE_RECONNECT_DELAYS_MS;
    this.rateLimitRetryDelayMs = deps.rateLimitRetryDelayMs !== undefined
      ? deps.rateLimitRetryDelayMs : GEMINI_TRANSCRIBE_RATE_LIMIT_RETRY_DELAY_MS;
    this.speechRmsThreshold = deps.speechRmsThreshold !== undefined
      ? deps.speechRmsThreshold : GEMINI_TRANSCRIBE_DEFAULT_SPEECH_RMS_THRESHOLD;
    this.bargeInRmsThreshold = deps.bargeInRmsThreshold !== undefined
      ? deps.bargeInRmsThreshold : GEMINI_TRANSCRIBE_DEFAULT_BARGE_IN_RMS_THRESHOLD;
    this.sustainedBargeInThresholdMs = deps.sustainedBargeInMs !== undefined
      ? deps.sustainedBargeInMs : VOICE_SUSTAINED_SPEECH_MS;
    this.minAudioChunkBytes = deps.minAudioChunkBytes !== undefined
      ? Math.max(2, Math.min(deps.minAudioChunkBytes, GEMINI_TRANSCRIBE_MAX_AUDIO_CHUNK_BYTES))
      : GEMINI_TRANSCRIBE_AUDIO_CHUNK_BYTES;
  }

  isActive(): boolean {
    return this.active;
  }

  isSocketReady(): boolean {
    return this.active && this.socketReady && this.activeConn !== null;
  }

  latestResumptionHandle(): string {
    return this.resumptionHandle;
  }

  currentUtteranceToken(): number {
    return this.utteranceToken;
  }

  start(options: GeminiTranscribeSessionStartOptions): void {
    this.teardown();
    const apiKey: string = options.credentials.apiKey.trim();
    if (apiKey.length === 0) {
      this.emitFallbackOnce(GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE);
      return;
    }
    this.sessionEpoch++;
    this.active = true;
    this.fallbackEmitted = false;
    this.hasEstablishedOnce = false;
    this.networkReconnectAttempts = 0;
    this.rateLimitRetryUsed = false;
    this.rateLimitRetryPending = false;
    this.credentials = options.credentials;
    this.customVocabulary = options.customVocabulary !== undefined
      ? sanitizeCustomVocabularyTerms(options.customVocabulary, GEMINI_TRANSCRIBE_CUSTOM_VOCAB_DEFAULT_LIMIT)
      : [];
    this.resumptionHandle = '';
    this.endpointSilenceFloorMs = 0;
    this.pushToTalk = options.pushToTalk === true;
    this.listeningPaused = options.initiallyPaused === true;
    this.agentSpeaking = false;
    this.allowAutoBargeIn = false;
    this.sustainedBargeInMs = 0;
    this.isUserSpeakingLocally = false;
    this.resetUtteranceState(true);
    this.handshakePrebuffer.clear();
    this.bargeInPrebuffer.clear();
    this.clearPendingAudioTail();

    this.openSocket(this.sessionEpoch, '', false);
  }

  setEndpointSilenceFloor(ms: number): void {
    if (this.endpointSilenceFloorMs === ms) return;
    this.endpointSilenceFloorMs = ms;
    if (this.cancelClientSilenceTimer !== null) this.armClientSilenceTimer();
    if (this.cancelServerFinalMergeTimer !== null) this.armServerFinalMergeTimer();
  }

  setPushToTalkMode(enabled: boolean): void {
    this.pushToTalk = enabled;
    if (enabled) {
      this.endpointSilenceFloorMs = 0;
      this.resetUtteranceState(true);
    }
  }

  setAgentSpeaking(speaking: boolean, allowAutoBargeIn: boolean): void {
    if (!this.active) return;
    this.agentSpeaking = speaking;
    this.allowAutoBargeIn = speaking && allowAutoBargeIn && !this.pushToTalk;
    if (speaking) {
      this.sustainedBargeInMs = 0;
      this.isUserSpeakingLocally = false;
      this.bargeInPrebuffer.clear();
      this.clearPendingAudioTail();
      this.resetUtteranceState(true);
      this.listeningPaused = !this.allowAutoBargeIn;
    } else {
      this.sustainedBargeInMs = 0;
      this.bargeInPrebuffer.clear();
    }
  }

  pauseListening(): void {
    if (!this.active) return;
    this.listeningPaused = true;
    this.isUserSpeakingLocally = false;
    this.sustainedBargeInMs = 0;
    this.bargeInPrebuffer.clear();
    this.clearPendingAudioTail();
    this.handshakePrebuffer.clear();
    this.pendingCommitAfterSetup = false;

    const shouldCloseServerSegment: boolean = this.hasSentAudioInCurrentUtterance && this.socketReady && !this.rollingOver;
    this.resetUtteranceState(true);
    if (shouldCloseServerSegment && this.activeConn !== null) {
      this.sendTextSafe(this.activeConn, buildGeminiTranscribeAudioStreamEndMessage());
    }
    this.maybeTriggerRollover();
  }

  resumeListening(): boolean {
    if (!this.active || this.awaitingServerFinal || this.pendingCommitAfterSetup) return false;
    this.listeningPaused = false;
    this.agentSpeaking = false;
    this.allowAutoBargeIn = false;
    this.sustainedBargeInMs = 0;
    this.bargeInPrebuffer.clear();
    return true;
  }

  commitNow(): void {
    if (!this.active || this.listeningPaused) return;
    this.flushPendingAudioTail(true);
    this.listeningPaused = true;
    this.isUserSpeakingLocally = false;
    this.clearClientSilenceTimer();
    this.clearServerFinalMergeTimer();

    // If initial handshake or silent rollover is in flight, NEVER drop recorded audio:
    // keep handshakePrebuffer intact and defer audioStreamEnd until setupComplete flushes all chunks!
    if (!this.socketReady || this.rollingOver) {
      if (this.handshakePrebuffer.totalBytes() > 0 || this.pendingSocketEpoch > 0 || this.cancelReconnectTimer !== null) {
        this.pendingCommitAfterSetup = true;
        return;
      }
      const existing: string = this.currentDisplayText();
      if (existing.length > 0) {
        this.commitCurrentUtteranceOnce(existing, false);
      }
      return;
    }

    if (!this.hasSentAudioInCurrentUtterance && this.currentDisplayText().length === 0) {
      this.maybeTriggerRollover();
      return;
    }

    if (this.hasSentAudioInCurrentUtterance && this.activeConn !== null) {
      this.hasSentAudioInCurrentUtterance = false;
      this.sendTextSafe(this.activeConn, buildGeminiTranscribeAudioStreamEndMessage());
    }
    this.enterAwaitingServerFinal();
  }

  pushAudioPcm(pcmBytes: Uint8Array): void {
    if (!this.active || pcmBytes.byteLength === 0) return;

    // 1. Agent speaking gate: never stream echo/silence to cloud; optionally keep 300ms barge-in ring buffer
    if (this.agentSpeaking) {
      if (!this.allowAutoBargeIn || this.listeningPaused) {
        return;
      }
      this.bargeInPrebuffer.push(pcmBytes);
      const rms: number = computePcm16Rms(pcmBytes);
      const durationMs: number = pcmBytes.byteLength / GEMINI_TRANSCRIBE_BYTES_PER_MS;
      if (rms >= this.bargeInRmsThreshold) {
        this.sustainedBargeInMs += durationMs;
        if (this.sustainedBargeInMs >= this.sustainedBargeInThresholdMs) {
          // CRITICAL: Save 300ms prebuffer BEFORE invoking onAutoBargeIn (which stops TTS / mutates state)
          const savedPrebuffer: Uint8Array[] = this.bargeInPrebuffer.drain();
          this.agentSpeaking = false;
          this.allowAutoBargeIn = false;
          this.sustainedBargeInMs = 0;
          this.listeningPaused = false;
          this.isUserSpeakingLocally = true;
          this.callbacks.onAutoBargeIn?.();
          if (!this.active) return;
          for (let i: number = 0; i < savedPrebuffer.length; i++) {
            this.pendingAudioTail.push(savedPrebuffer[i]);
            this.pendingAudioTailBytes += savedPrebuffer[i].byteLength;
          }
          this.flushPendingAudioTail(true);
        }
      } else {
        this.sustainedBargeInMs = 0;
      }
      return;
    }

    if (this.listeningPaused) return;

    const rms: number = computePcm16Rms(pcmBytes);
    const hasSpeech: boolean = rms >= this.speechRmsThreshold;
    this.isUserSpeakingLocally = hasSpeech;
    if (hasSpeech && !this.pushToTalk) {
      // User kept speaking: cancel short merge timer & postpone client silence finalization
      if (this.cancelServerFinalMergeTimer !== null) {
        this.clearServerFinalMergeTimer();
        this.armClientSilenceTimer();
      } else if (this.cancelClientSilenceTimer !== null && this.currentDisplayText().length > 0) {
        this.armClientSilenceTimer();
      }
    }

    this.acceptLivePcmBytes(pcmBytes, false);
  }

  teardown(): void {
    this.sessionEpoch++;
    this.active = false;
    this.socketReady = false;
    this.rollingOver = false;
    this.rolloverPending = false;
    this.activeSocketEpoch = 0;
    this.pendingSocketEpoch = 0;
    this.pendingCommitAfterSetup = false;
    this.clearAllTimers();
    this.handshakePrebuffer.clear();
    this.bargeInPrebuffer.clear();
    this.clearPendingAudioTail();
    this.resetUtteranceState(true);

    const activeC: CodexRealtimeWebSocketConnection | null = this.activeConn;
    const pendingC: CodexRealtimeWebSocketConnection | null = this.pendingConn;
    this.activeConn = null;
    this.pendingConn = null;
    if (activeC !== null) activeC.close();
    if (pendingC !== null && pendingC !== activeC) pendingC.close();
  }

  // ===== Internal Audio Chunking & Upstream Delivery =====

  private acceptLivePcmBytes(pcmBytes: Uint8Array, flushImmediately: boolean): void {
    if (pcmBytes.byteLength === 0) return;
    this.pendingAudioTail.push(pcmBytes);
    this.pendingAudioTailBytes += pcmBytes.byteLength;
    if (flushImmediately || this.pendingAudioTailBytes >= this.minAudioChunkBytes) {
      this.flushPendingAudioTail(flushImmediately);
    }
  }

  private flushPendingAudioTail(flushPartial: boolean): void {
    if (this.pendingAudioTailBytes === 0) return;
    if (!flushPartial && this.pendingAudioTailBytes < this.minAudioChunkBytes) return;

    const merged: Uint8Array = this.concatChunks(this.pendingAudioTail, this.pendingAudioTailBytes);
    this.pendingAudioTail = [];
    this.pendingAudioTailBytes = 0;

    let offset: number = 0;
    const maxPieceBytes: number = Math.min(
      Math.max(this.minAudioChunkBytes, 3200),
      GEMINI_TRANSCRIBE_MAX_AUDIO_CHUNK_BYTES,
    );
    while (offset < merged.byteLength) {
      const remaining: number = merged.byteLength - offset;
      if (!flushPartial && remaining < this.minAudioChunkBytes) {
        const tail: Uint8Array = merged.slice(offset);
        this.pendingAudioTail.push(tail);
        this.pendingAudioTailBytes = tail.byteLength;
        break;
      }
      const take: number = Math.min(remaining, maxPieceBytes);
      const piece: Uint8Array = offset === 0 && take === merged.byteLength
        ? merged : merged.slice(offset, offset + take);
      offset += take;
      this.enqueueOrSendAudioChunk(piece);
    }
  }

  private concatChunks(chunks: Uint8Array[], totalLen: number): Uint8Array {
    if (chunks.length === 1) return chunks[0];
    const out: Uint8Array = new Uint8Array(totalLen);
    let pos: number = 0;
    for (let i: number = 0; i < chunks.length; i++) {
      out.set(chunks[i], pos);
      pos += chunks[i].byteLength;
    }
    return out;
  }

  private clearPendingAudioTail(): void {
    this.pendingAudioTail = [];
    this.pendingAudioTailBytes = 0;
  }

  private enqueueOrSendAudioChunk(chunk: Uint8Array): void {
    if (!this.active || chunk.byteLength === 0) return;
    if (this.socketReady && !this.rollingOver && this.activeConn !== null) {
      const b64: string = this.encodeBase64Fn(chunk);
      if (b64.length > 0) {
        this.hasSentAudioInCurrentUtterance = true;
        this.sendTextSafe(this.activeConn, buildGeminiTranscribeAudioInputMessage(b64, GEMINI_TRANSCRIBE_INPUT_SAMPLE_RATE));
      }
    } else {
      // Handshake, silent rollover, or transient reconnect: buffer up to 1.5s (48 KB) so leading audio is never swallowed
      this.handshakePrebuffer.push(chunk);
    }
  }

  private sendTextSafe(conn: CodexRealtimeWebSocketConnection, payload: string): void {
    conn.sendText(payload).catch((): void => {
      // Transport errors are delivered via WebSocket onClose callback.
    });
  }

  // ===== WebSocket Handshake, Silent Rollover & Reconnect =====

  private openSocket(sessionEpoch: number, handleToUse: string, isRollover: boolean): void {
    if (!this.active || this.sessionEpoch !== sessionEpoch || this.credentials === null) return;
    this.clearSetupTimer();
    this.clearReconnectTimer();

    // Detach any superseded pending connection
    if (this.pendingConn !== null) {
      const stalePending: CodexRealtimeWebSocketConnection = this.pendingConn;
      this.pendingConn = null;
      this.pendingSocketEpoch = 0;
      stalePending.close();
    }

    const socketEpoch: number = ++this.socketSequence;
    this.pendingSocketEpoch = socketEpoch;
    if (isRollover) {
      this.rollingOver = true;
    } else {
      this.socketReady = false;
    }

    let reqSpec: CodexRealtimeSidebandRequestSpec;
    try {
      reqSpec = buildGeminiTranscribeWebSocketRequest(this.credentials);
    } catch (err) {
      const msg: string = err instanceof Error ? err.message : String(err);
      this.handleSocketFailure(sessionEpoch, socketEpoch, null, null, msg, handleToUse.length > 0);
      return;
    }

    const setupPayload: string = buildGeminiTranscribeSetupMessage({
      customVocabulary: this.customVocabulary,
      resumptionHandle: handleToUse.length > 0 ? handleToUse : undefined,
    });

    const wsCallbacks: CodexRealtimeWebSocketCallbacks = {
      onMessage: (rawText: string): void => {
        if (!this.active || this.sessionEpoch !== sessionEpoch) return;
        const isCurrentActive: boolean = this.activeSocketEpoch === socketEpoch && !this.rollingOver;
        const isCurrentPending: boolean = this.pendingSocketEpoch === socketEpoch;
        if (!isCurrentActive && !isCurrentPending) return;
        this.handleInboundFrame(sessionEpoch, socketEpoch, rawText, handleToUse.length > 0);
      },
      onClose: (reason: string, code?: number): void => {
        if (!this.active || this.sessionEpoch !== sessionEpoch) return;
        const isCurrentActive: boolean = this.activeSocketEpoch === socketEpoch;
        const isCurrentPending: boolean = this.pendingSocketEpoch === socketEpoch;
        if (!isCurrentActive && !isCurrentPending) {
          // Old/superseded socket callback — strictly ignore so it never disturbs reconnect/rollover!
          return;
        }
        if (isCurrentActive && this.rollingOver) {
          // Active socket closed while a replacement socket is already handshaking — let replacement take over!
          this.activeConn = null;
          this.activeSocketEpoch = 0;
          this.socketReady = false;
          return;
        }
        this.handleSocketFailure(
          sessionEpoch, socketEpoch, code ?? null, null, reason, isCurrentPending && handleToUse.length > 0,
        );
      },
    };

    this.cancelSetupTimer = this.scheduleTimerFn((): void => {
      this.cancelSetupTimer = null;
      if (!this.active || this.sessionEpoch !== sessionEpoch || this.pendingSocketEpoch !== socketEpoch) return;
      this.handleSocketFailure(sessionEpoch, socketEpoch, null, null, 'setup_timeout', handleToUse.length > 0);
    }, this.setupTimeoutMs);

    this.deps.webSocketConnector.connect(reqSpec, wsCallbacks).then((conn: CodexRealtimeWebSocketConnection): void => {
      if (!this.active || this.sessionEpoch !== sessionEpoch || this.pendingSocketEpoch !== socketEpoch) {
        conn.close();
        return;
      }
      this.pendingConn = conn;
      conn.sendText(setupPayload).catch((sendErr: Object): void => {
        if (!this.active || this.sessionEpoch !== sessionEpoch || this.pendingSocketEpoch !== socketEpoch) return;
        const msg: string = sendErr instanceof Error ? sendErr.message : String(sendErr);
        this.handleSocketFailure(sessionEpoch, socketEpoch, null, null, msg, handleToUse.length > 0);
      });
    }).catch((err: Object): void => {
      if (!this.active || this.sessionEpoch !== sessionEpoch || this.pendingSocketEpoch !== socketEpoch) return;
      const statusCode: number | null = err instanceof CodexRealtimeWebSocketConnectError ? err.statusCode : null;
      const msg: string = err instanceof Error ? err.message : String(err);
      this.handleSocketFailure(sessionEpoch, socketEpoch, statusCode, null, msg, handleToUse.length > 0);
    });
  }

  private handleInboundFrame(
    sessionEpoch: number,
    socketEpoch: number,
    rawText: string,
    usedResumptionHandle: boolean,
  ): void {
    const events: GeminiTranscribeServerEvent[] = parseGeminiTranscribeServerMessage(rawText);
    if (events.length === 0) return;

    let sawGoAway: boolean = false;
    for (let i: number = 0; i < events.length; i++) {
      if (!this.active || this.sessionEpoch !== sessionEpoch) return;
      const ev: GeminiTranscribeServerEvent = events[i];

      if (ev.type === 'setup.complete') {
        if (this.pendingSocketEpoch === socketEpoch) {
          this.onSetupComplete(sessionEpoch, socketEpoch, usedResumptionHandle);
        }
        continue;
      }

      if (ev.type === 'error') {
        if (this.pendingSocketEpoch === socketEpoch || this.activeSocketEpoch === socketEpoch) {
          this.handleSocketFailure(
            sessionEpoch,
            socketEpoch,
            ev.code,
            ev.status,
            ev.message,
            this.pendingSocketEpoch === socketEpoch && usedResumptionHandle,
          );
          return;
        }
        continue;
      }

      // Only accept live transcription/session events from the active socket
      if (this.activeSocketEpoch !== socketEpoch) continue;

      const acceptsTranscript: boolean = !this.agentSpeaking && (!this.listeningPaused || this.awaitingServerFinal);
      if (ev.type === 'interim_transcript' && acceptsTranscript) {
        this.handleInterimTranscript(ev.text);
      } else if (ev.type === 'final_transcript' && acceptsTranscript) {
        this.handleFinalTranscript(ev.text);
      } else if (ev.type === 'turn.complete') {
        this.handleTurnComplete();
      } else if (ev.type === 'session.resumption') {
        if (!ev.resumable || ev.handle.length > 0) {
          this.resumptionHandle = ev.resumable ? ev.handle : '';
        }
      } else if (ev.type === 'go_away') {
        sawGoAway = true;
        this.rolloverPending = true;
      }
    }

    if (sawGoAway && this.active && this.sessionEpoch === sessionEpoch) {
      this.maybeTriggerRollover();
    }
  }

  private onSetupComplete(sessionEpoch: number, socketEpoch: number, usedResumptionHandle: boolean): void {
    if (!this.active || this.sessionEpoch !== sessionEpoch || this.pendingSocketEpoch !== socketEpoch) return;
    this.clearSetupTimer();

    const newConn: CodexRealtimeWebSocketConnection | null = this.pendingConn;
    if (newConn === null) return;
    const oldConn: CodexRealtimeWebSocketConnection | null = this.activeConn;
    const wasRollover: boolean = this.rollingOver;

    this.pendingConn = null;
    this.pendingSocketEpoch = 0;
    this.activeConn = newConn;
    this.activeSocketEpoch = socketEpoch;
    this.socketReady = true;
    this.rollingOver = false;
    this.rolloverPending = false;
    this.hasEstablishedOnce = true;
    this.networkReconnectAttempts = 0;
    this.rateLimitRetryPending = false;

    if (oldConn !== null && oldConn !== newConn) {
      oldConn.close();
    }

    this.armMaxDurationRolloverTimer(sessionEpoch);

    // Flush buffered audio (from initial handshake, rollover, or barge-in) in strict FIFO order
    const buffered: Uint8Array[] = this.handshakePrebuffer.drain();
    for (let i: number = 0; i < buffered.length; i++) {
      const b64: string = this.encodeBase64Fn(buffered[i]);
      if (b64.length > 0) {
        this.hasSentAudioInCurrentUtterance = true;
        this.sendTextSafe(newConn, buildGeminiTranscribeAudioInputMessage(b64, GEMINI_TRANSCRIBE_INPUT_SAMPLE_RATE));
      }
    }

    // If user released PTT during handshake/rollover, NOW send audioStreamEnd AFTER all recorded audio was flushed!
    if (this.pendingCommitAfterSetup) {
      this.pendingCommitAfterSetup = false;
      if (this.hasSentAudioInCurrentUtterance || this.currentDisplayText().length > 0) {
        if (this.hasSentAudioInCurrentUtterance) {
          this.hasSentAudioInCurrentUtterance = false;
          this.sendTextSafe(newConn, buildGeminiTranscribeAudioStreamEndMessage());
        }
        this.enterAwaitingServerFinal();
      }
    }

    if (wasRollover) {
      this.callbacks.onSessionRolledOver?.(usedResumptionHandle);
    }
  }

  private handleSocketFailure(
    sessionEpoch: number,
    socketEpoch: number,
    code: string | number | null,
    status: string | null,
    rawMessage: string,
    failedWithResumptionHandle: boolean,
  ): void {
    if (!this.active || this.sessionEpoch !== sessionEpoch) return;
    const isPending: boolean = this.pendingSocketEpoch === socketEpoch;
    const isActive: boolean = this.activeSocketEpoch === socketEpoch;
    if (!isPending && !isActive) return;

    this.clearSetupTimer();
    if (isPending) {
      const conn: CodexRealtimeWebSocketConnection | null = this.pendingConn;
      this.pendingConn = null;
      this.pendingSocketEpoch = 0;
      if (conn !== null) conn.close();
    }
    if (isActive) {
      const conn: CodexRealtimeWebSocketConnection | null = this.activeConn;
      this.activeConn = null;
      this.activeSocketEpoch = 0;
      this.socketReady = false;
      if (conn !== null) conn.close();
    }

    const classified: GeminiTranscribeClassifiedError = classifyGeminiTranscribeError(
      code, status, redactGeminiApiKey(rawMessage, this.credentials?.apiKey ?? ''),
    );

    // An invalid/expired handle can reject setup with INVALID_ARGUMENT. Retry without it once.
    if (failedWithResumptionHandle && (classified.recoverable && classified.kind !== 'rate_limited'
      || code === 400 || code === '400' || status === 'INVALID_ARGUMENT')) {
      this.resumptionHandle = '';
      this.openSocket(sessionEpoch, '', this.rollingOver && this.activeConn !== null);
      return;
    }

    // Unrecoverable errors -> immediate graceful fallback to system ASR
    if (!classified.recoverable) {
      this.teardown();
      this.emitFallbackOnce(classified.userMessage);
      return;
    }

    if (this.rateLimitRetryPending) {
      this.teardown();
      this.emitFallbackOnce(GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE);
      return;
    }

    // Rate limit (429 / RESOURCE_EXHAUSTED): immediate fallback on first connect, at most 1 retry in-call
    if (classified.kind === 'rate_limited') {
      if (!this.hasEstablishedOnce || this.rateLimitRetryUsed) {
        this.teardown();
        this.emitFallbackOnce(classified.userMessage);
        return;
      }
      this.rateLimitRetryUsed = true;
      this.rateLimitRetryPending = true;
      this.rollingOver = false;
      this.socketReady = false;
      const oldActive: CodexRealtimeWebSocketConnection | null = this.activeConn;
      this.activeConn = null;
      this.activeSocketEpoch = 0;
      if (oldActive !== null) oldActive.close();
      this.clearReconnectTimer();
      this.cancelReconnectTimer = this.scheduleTimerFn((): void => {
        this.cancelReconnectTimer = null;
        if (!this.active || this.sessionEpoch !== sessionEpoch) return;
        this.openSocket(sessionEpoch, '', false);
      }, this.rateLimitRetryDelayMs);
      return;
    }

    // Transient network / 1006 / 1011 / setup_timeout -> exponential backoff (1s -> 2.5s -> 5s, max 3 times)
    this.rollingOver = false;
    if (this.activeConn !== null) {
      const oldActive: CodexRealtimeWebSocketConnection = this.activeConn;
      this.activeConn = null;
      this.activeSocketEpoch = 0;
      this.socketReady = false;
      oldActive.close();
    }

    if (this.networkReconnectAttempts >= this.reconnectDelaysMs.length) {
      this.teardown();
      this.emitFallbackOnce(classified.userMessage);
      return;
    }

    const delayMs: number = this.reconnectDelaysMs[this.networkReconnectAttempts];
    this.networkReconnectAttempts += 1;
    this.clearReconnectTimer();
    this.cancelReconnectTimer = this.scheduleTimerFn((): void => {
      this.cancelReconnectTimer = null;
      if (!this.active || this.sessionEpoch !== sessionEpoch) return;
      this.openSocket(sessionEpoch, this.resumptionHandle, false);
    }, delayMs);
  }

  private armMaxDurationRolloverTimer(sessionEpoch: number): void {
    this.clearRolloverMaxDurationTimer();
    this.cancelRolloverMaxDurationTimer = this.scheduleTimerFn((): void => {
      this.cancelRolloverMaxDurationTimer = null;
      if (!this.active || this.sessionEpoch !== sessionEpoch) return;
      this.rolloverPending = true;
      this.maybeTriggerRollover();
    }, this.rolloverIntervalMs);
  }

  private isSafeToRolloverNow(): boolean {
    if (!this.active || !this.socketReady || this.rollingOver) return false;
    if (this.awaitingServerFinal || this.pendingCommitAfterSetup) return false;
    if (this.accumulatedFinal.length > 0 || this.interimText.length > 0) return false;
    if (!this.listeningPaused && (this.pushToTalk || this.isUserSpeakingLocally)) return false;
    return true;
  }

  private maybeTriggerRollover(): void {
    if (!this.rolloverPending || !this.isSafeToRolloverNow()) return;
    this.openSocket(this.sessionEpoch, this.resumptionHandle, true);
  }

  private triggerFreshRolloverToIsolateLateReplies(): void {
    if (!this.active) return;
    // Close the old socket immediately and reconnect WITHOUT resumption handle so any late
    // inputTranscription from a timed-out turn on the old socket is permanently dropped.
    const oldConn: CodexRealtimeWebSocketConnection | null = this.activeConn;
    this.activeConn = null;
    this.activeSocketEpoch = 0;
    this.socketReady = false;
    this.resumptionHandle = '';
    this.rolloverPending = false;
    this.rollingOver = true;
    if (oldConn !== null) {
      oldConn.close();
    }
    this.openSocket(this.sessionEpoch, '', true);
  }

  // ===== Hybrid VAD & Utterance Finalization State Machine (§2.5 A) =====

  private currentDisplayText(): string {
    return joinTranscriptSegments(this.accumulatedFinal, this.interimText);
  }

  private handleInterimTranscript(text: string): void {
    const trimmed: string = text.trim();
    if (trimmed.length === 0) return;
    this.interimText = trimmed;
    // User is actively speaking: cancel any pending merge timer so we don't split the sentence
    this.clearServerFinalMergeTimer();
    this.callbacks.onPartialTranscript(this.currentDisplayText());
    if (!this.pushToTalk && !this.awaitingServerFinal) {
      this.armClientSilenceTimer();
    }
  }

  private handleFinalTranscript(text: string): void {
    const trimmed: string = text.trim();
    // CRITICAL: Empty inputTranscription MUST be ignored — NEVER clear interimText or prematurely consume subtitles!
    if (trimmed.length === 0) return;
    this.accumulatedFinal = joinTranscriptSegments(this.accumulatedFinal, trimmed);
    this.interimText = '';
    this.hasSentAudioInCurrentUtterance = false;
    const display: string = this.currentDisplayText();
    this.callbacks.onPartialTranscript(display);

    // If waiting for audioStreamEnd finalization (Path 2 or PTT commitNow): commit immediately ONCE!
    if (this.awaitingServerFinal && this.awaitingUtteranceToken === this.utteranceToken) {
      this.commitCurrentUtteranceOnce(this.accumulatedFinal, false);
      return;
    }

    // PTT mode before release: accumulate across pauses, NEVER auto-commit
    if (this.pushToTalk) {
      return;
    }

    // Hands-free Path 1 (server finalized first): start short merge window
    this.clearClientSilenceTimer();
    this.armServerFinalMergeTimer();
  }

  private handleTurnComplete(): void {
    if (!this.awaitingServerFinal || this.awaitingUtteranceToken !== this.utteranceToken) {
      return;
    }
    // Completion may refer to a preceding segment. Keep waiting if a newer hypothesis is still pending.
    if (this.accumulatedFinal.length > 0 && this.interimText.length === 0) {
      this.commitCurrentUtteranceOnce(this.accumulatedFinal, false);
    }
  }

  private armClientSilenceTimer(): void {
    this.clearClientSilenceTimer();
    const display: string = this.currentDisplayText();
    if (display.length === 0 || this.pushToTalk || this.awaitingServerFinal) return;
    const silenceMs: number = Math.max(recommendedEndpointSilenceMs(display), this.endpointSilenceFloorMs);
    const epoch: number = this.sessionEpoch;
    const token: number = this.utteranceToken;
    this.cancelClientSilenceTimer = this.scheduleTimerFn((): void => {
      this.cancelClientSilenceTimer = null;
      if (!this.active || this.sessionEpoch !== epoch || this.utteranceToken !== token) return;
      if (this.pushToTalk || this.awaitingServerFinal) return;
      if (this.isUserSpeakingLocally && !this.listeningPaused) {
        // User is still actively speaking: defer finalization
        this.armClientSilenceTimer();
        return;
      }
      if (this.currentDisplayText().length === 0) return;

      // Flush any trailing PCM before sending audioStreamEnd
      this.flushPendingAudioTail(true);
      if (this.socketReady && !this.rollingOver && this.activeConn !== null) {
        this.hasSentAudioInCurrentUtterance = false;
        this.sendTextSafe(this.activeConn, buildGeminiTranscribeAudioStreamEndMessage());
      }
      this.enterAwaitingServerFinal();
    }, silenceMs);
  }

  private armServerFinalMergeTimer(): void {
    this.clearServerFinalMergeTimer();
    const epoch: number = this.sessionEpoch;
    const token: number = this.utteranceToken;
    this.cancelServerFinalMergeTimer = this.scheduleTimerFn((): void => {
      this.cancelServerFinalMergeTimer = null;
      if (!this.active || this.sessionEpoch !== epoch || this.utteranceToken !== token) return;
      if (this.pushToTalk || this.awaitingServerFinal) return;
      if (this.isUserSpeakingLocally && !this.listeningPaused) {
        // User resumed talking right across the merge boundary -> defer with silence timer
        this.armClientSilenceTimer();
        return;
      }
      if (this.interimText.length > 0) {
        this.armClientSilenceTimer();
        return;
      }
      const text: string = this.accumulatedFinal.trim();
      if (text.length > 0) {
        this.commitCurrentUtteranceOnce(text, false);
      }
    }, Math.max(this.serverFinalMergeMs, this.endpointSilenceFloorMs));
  }

  private enterAwaitingServerFinal(): void {
    this.clearClientSilenceTimer();
    this.clearServerFinalMergeTimer();
    this.clearFinalizeFallbackTimer();
    this.awaitingServerFinal = true;
    this.awaitingUtteranceToken = this.utteranceToken;

    const epoch: number = this.sessionEpoch;
    const token: number = this.utteranceToken;
    this.cancelFinalizeFallbackTimer = this.scheduleTimerFn((): void => {
      this.cancelFinalizeFallbackTimer = null;
      if (!this.active || this.sessionEpoch !== epoch || this.utteranceToken !== token) return;
      if (!this.awaitingServerFinal) return;
      const fallbackText: string = this.currentDisplayText();
      // Even a blank timeout can have a late server reply on the old socket.
      this.commitCurrentUtteranceOnce(fallbackText, true);
    }, this.finalizeFallbackMs);
  }

  private commitCurrentUtteranceOnce(text: string, rotateSocketToIsolateLateReplies: boolean): void {
    const clean: string = text.trim();
    this.resetUtteranceState(true);
    if (clean.length > 0) {
      this.callbacks.onFinalTranscript(clean);
    }
    if (!this.active) return;
    if (rotateSocketToIsolateLateReplies) {
      this.triggerFreshRolloverToIsolateLateReplies();
    } else {
      this.maybeTriggerRollover();
    }
  }

  private resetUtteranceState(bumpToken: boolean): void {
    if (bumpToken) {
      this.utteranceToken++;
    }
    this.accumulatedFinal = '';
    this.interimText = '';
    this.awaitingServerFinal = false;
    this.awaitingUtteranceToken = -1;
    this.hasSentAudioInCurrentUtterance = false;
    this.clearClientSilenceTimer();
    this.clearServerFinalMergeTimer();
    this.clearFinalizeFallbackTimer();
  }

  private emitFallbackOnce(reason: string): void {
    if (this.fallbackEmitted) return;
    this.fallbackEmitted = true;
    this.callbacks.onFallbackToSystem(reason);
  }

  // ===== Timer Helpers =====

  private clearSetupTimer(): void {
    if (this.cancelSetupTimer !== null) {
      const cancel: GeminiTranscribeTimerCancel = this.cancelSetupTimer;
      this.cancelSetupTimer = null;
      cancel();
    }
  }

  private clearClientSilenceTimer(): void {
    if (this.cancelClientSilenceTimer !== null) {
      const cancel: GeminiTranscribeTimerCancel = this.cancelClientSilenceTimer;
      this.cancelClientSilenceTimer = null;
      cancel();
    }
  }

  private clearServerFinalMergeTimer(): void {
    if (this.cancelServerFinalMergeTimer !== null) {
      const cancel: GeminiTranscribeTimerCancel = this.cancelServerFinalMergeTimer;
      this.cancelServerFinalMergeTimer = null;
      cancel();
    }
  }

  private clearFinalizeFallbackTimer(): void {
    if (this.cancelFinalizeFallbackTimer !== null) {
      const cancel: GeminiTranscribeTimerCancel = this.cancelFinalizeFallbackTimer;
      this.cancelFinalizeFallbackTimer = null;
      cancel();
    }
  }

  private clearRolloverMaxDurationTimer(): void {
    if (this.cancelRolloverMaxDurationTimer !== null) {
      const cancel: GeminiTranscribeTimerCancel = this.cancelRolloverMaxDurationTimer;
      this.cancelRolloverMaxDurationTimer = null;
      cancel();
    }
  }

  private clearReconnectTimer(): void {
    if (this.cancelReconnectTimer !== null) {
      const cancel: GeminiTranscribeTimerCancel = this.cancelReconnectTimer;
      this.cancelReconnectTimer = null;
      cancel();
    }
  }

  private clearAllTimers(): void {
    this.clearSetupTimer();
    this.clearClientSilenceTimer();
    this.clearServerFinalMergeTimer();
    this.clearFinalizeFallbackTimer();
    this.clearRolloverMaxDurationTimer();
    this.clearReconnectTimer();
  }
}
