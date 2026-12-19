// codex_realtime_protocol.ts — 方案 B ChatGPT 订阅极速语音（Codex Realtime v3）纯 ArkTS 协议与信令客户端
// 严格对齐已在 iOS 真机跑通的 CodexRealtimeSignalingClient.swift：
//   Step 1: POST https://chatgpt.com/backend-api/codex/realtime/calls?intent=quicksilver&architecture=avas
//   Step 2: wss://api.openai.com/v1/live/<call_id>（含 [100ms, 300ms, 800ms] 404 Instant Connect 退避重试）
//   Step 3: 7 类 Frameless Bidi 事件解析 + 500 字节 UTF-8 字符边界安全分块 + session.close

import type { UIMessage } from '../chat/message.ts';
import type { PromptRendererVersion } from '../chat/soul_prompt_v2.ts';
import { DEFAULT_PROMPT_RENDERER_VERSION } from '../chat/soul_prompt_v2.ts';
import { resolveVoiceSoulMarkdownReadOnly } from '../chat/agent_soul_defaults.ts';
import { stripAssistantBubbleSplitMarkers } from '../chat/assistant_bubble_split.ts';
import { VOICE_CALL_SPOKEN_STYLE_PROMPT, VOICE_DEVICE_DELEGATION } from './voice_call_state.ts';
import { isVoiceCallSummaryMessage } from './voice_call_record.ts';
import { formatVoiceMemoriesForPrompt, VOICE_DEFAULT_MEMORY_BUDGET_CHARS } from './voice_reconnect.ts';

export const CODEX_REALTIME_DEFAULT_BASE_URL: string = 'https://chatgpt.com/backend-api/codex';
export const CODEX_REALTIME_DEFAULT_MODEL: string = 'gpt-live-1.2-codex';
export const CODEX_REALTIME_MODEL_FALLBACK_CHAIN: readonly string[] = [
  CODEX_REALTIME_DEFAULT_MODEL, 'gpt-live-1.2', 'gpt-live-1.1-codex',
];
export const CODEX_REALTIME_ALPHA_HEADER: string = 'OpenAI-Alpha';
export const CODEX_REALTIME_ALPHA_VALUE: string = 'quicksilver=v2';
export const CODEX_REALTIME_ORIGINATOR: string = 'codex_cli_rs';
export const CODEX_REALTIME_SIDEBAND_BASE_URL: string = 'wss://api.openai.com/v1/live';
export const CODEX_REALTIME_SIDEBAND_404_RETRY_DELAYS_MS: number[] = [100, 300, 800];
export const CODEX_REALTIME_MAX_CONTEXT_CHUNK_BYTES: number = 500;

export type CodexRealtimeErrorCode =
  'not_signed_in' | 'missing_account_id' | 'invalid_url' | 'invalid_location_header' |
  'invalid_answer_sdp' | 'http_failure' | 'sideband_connect_failed' |
  'sideband_not_connected' | 'webrtc_failure' | 'server_error';

export class CodexRealtimeError extends Error {
  readonly code: CodexRealtimeErrorCode;
  readonly statusCode: number | null;

  constructor(code: CodexRealtimeErrorCode, message: string, statusCode: number | null = null) {
    super(message);
    this.name = 'CodexRealtimeError';
    this.code = code;
    this.statusCode = statusCode;
  }
}

export class CodexRealtimeWebSocketConnectError extends Error {
  readonly statusCode: number | null;

  constructor(statusCode: number | null, message: string) {
    super(message);
    this.name = 'CodexRealtimeWebSocketConnectError';
    this.statusCode = statusCode;
  }
}

export interface CodexRealtimeCredentials {
  accessToken: string;
  accountId: string;
  providerId: string;
}

export interface CodexRealtimeInitialItem {
  role: 'user' | 'assistant';
  text: string;
}

export interface CodexRealtimeCreateCallRequestSpec {
  url: string;
  method: 'POST';
  headers: Record<string, string>;
  bodyJson: string;
}

export interface CodexRealtimeSidebandRequestSpec {
  url: string;
  headers: Record<string, string>;
}

export interface CodexRealtimeCallCreationResult {
  model?: string;
  callId: string;
  answerSDP: string;
  sessionId: string;
  credentials: CodexRealtimeCredentials;
}

export type CodexRealtimeTurnRole = 'user' | 'assistant' | 'unknown';

export type CodexRealtimeContextAppendChannel = 'speakable' | 'commentary';

export type CodexRealtimeServerEvent =
  | { type: 'session.started'; sessionId: string | null }
  | { type: 'session.updated'; sessionId: string | null }
  | { type: 'input_transcript.added'; itemId: string | null; text: string }
  | { type: 'output_transcript.added'; itemId: string | null; text: string }
  | { type: 'turn.done'; role: CodexRealtimeTurnRole; transcript: string; itemId: string | null }
  | { type: 'delegation.created'; itemId: string; target: string; prompt: string }
  | { type: 'error'; code: string | null; message: string }
  | { type: 'unknown'; rawType: string };

// ===== UTF-8 Safe 500-Byte Character-Boundary Chunker =====

export const codexUtf8ByteLength = (text: string): number => {
  let bytes: number = 0;
  let i: number = 0;
  while (i < text.length) {
    const cp: number | undefined = text.codePointAt(i);
    if (cp === undefined) break;
    if (cp <= 0x7F) {
      bytes += 1;
      i += 1;
    } else if (cp <= 0x7FF) {
      bytes += 2;
      i += 1;
    } else if (cp <= 0xFFFF) {
      bytes += 3;
      i += 1;
    } else {
      bytes += 4;
      i += 2;
    }
  }
  return bytes;
};

// Groups extended grapheme clusters (including emoji ZWJ/VS16/skin-tone modifiers) so
// multi-byte Chinese characters and emoji are never split mid-character.
const splitGraphemeUnits = (text: string): string[] => {
  const units: string[] = [];
  let i: number = 0;
  while (i < text.length) {
    const cp: number | undefined = text.codePointAt(i);
    if (cp === undefined) break;
    let end: number = i + (cp > 0xFFFF ? 2 : 1);
    while (end < text.length) {
      const nextCp: number | undefined = text.codePointAt(end);
      if (nextCp === undefined) break;
      if (nextCp === 0xFE0F || nextCp === 0xFE0E || nextCp === 0x20E3
        || (nextCp >= 0x1F3FB && nextCp <= 0x1F3FF)
        || (nextCp >= 0x0300 && nextCp <= 0x036F)) {
        end += nextCp > 0xFFFF ? 2 : 1;
        continue;
      }
      if (nextCp === 0x200D) {
        end += 1;
        if (end < text.length) {
          const joinedCp: number | undefined = text.codePointAt(end);
          if (joinedCp !== undefined) {
            end += joinedCp > 0xFFFF ? 2 : 1;
          }
        }
        continue;
      }
      break;
    }
    units.push(text.substring(i, end));
    i = end;
  }
  return units;
};

export const chunkUtf8Safe = (
  text: string,
  maxBytes: number = CODEX_REALTIME_MAX_CONTEXT_CHUNK_BYTES,
): string[] => {
  if (text.length === 0) return [];
  const limit: number = Math.max(1, maxBytes);
  if (codexUtf8ByteLength(text) <= limit) return [text];

  const units: string[] = [];
  for (const cluster of splitGraphemeUnits(text)) {
    if (codexUtf8ByteLength(cluster) <= limit) units.push(cluster);
    else for (const codePoint of cluster) units.push(codePoint);
  }
  const chunks: string[] = [];
  let current: string = '';
  let currentBytes: number = 0;

  for (let i: number = 0; i < units.length; i++) {
    const unit: string = units[i];
    const unitBytes: number = codexUtf8ByteLength(unit);
    if (currentBytes > 0 && currentBytes + unitBytes > limit) {
      chunks.push(current);
      current = unit;
      currentBytes = unitBytes;
    } else {
      current += unit;
      currentBytes += unitBytes;
    }
  }
  if (current.length > 0) {
    chunks.push(current);
  }
  return chunks;
};

// ===== Wire Protocol Helpers =====

export const makeCodexRealtimeCreateCallUrl = (
  baseUrl: string = CODEX_REALTIME_DEFAULT_BASE_URL,
): string => {
  const trimmed: string = baseUrl.trim();
  const schemeIdx: number = trimmed.indexOf('://');
  if (schemeIdx <= 0) {
    throw new CodexRealtimeError('invalid_url', `实时语音地址无效：${baseUrl}`);
  }
  const afterScheme: string = trimmed.substring(schemeIdx + 3);
  const qIdx: number = afterScheme.indexOf('?');
  const hIdx: number = afterScheme.indexOf('#');
  let cut: number = afterScheme.length;
  if (qIdx >= 0 && qIdx < cut) cut = qIdx;
  if (hIdx >= 0 && hIdx < cut) cut = hIdx;
  const hostAndPath: string = afterScheme.substring(0, cut);
  const slashIdx: number = hostAndPath.indexOf('/');
  const origin: string = trimmed.substring(0, schemeIdx + 3) +
    (slashIdx >= 0 ? hostAndPath.substring(0, slashIdx) : hostAndPath);
  const rawPath: string = slashIdx >= 0 ? hostAndPath.substring(slashIdx) : '';

  let cleanPath: string = rawPath;
  while (cleanPath.startsWith('/')) cleanPath = cleanPath.substring(1);
  while (cleanPath.endsWith('/')) cleanPath = cleanPath.substring(0, cleanPath.length - 1);
  const fullPath: string = cleanPath.length === 0 ? '/realtime/calls' : `/${cleanPath}/realtime/calls`;

  const existingQuery: string = qIdx >= 0
    ? afterScheme.substring(qIdx + 1, hIdx >= 0 ? hIdx : afterScheme.length) : '';
  const queryParts: string[] = [];
  if (existingQuery.length > 0) {
    const pairs: string[] = existingQuery.split('&');
    for (let i: number = 0; i < pairs.length; i++) {
      const pair: string = pairs[i];
      if (pair.length === 0) continue;
      const eqIdx: number = pair.indexOf('=');
      const name: string = eqIdx >= 0 ? pair.substring(0, eqIdx) : pair;
      if (fullPath.indexOf('/backend-api') >= 0 && (name === 'intent' || name === 'architecture')) {
        continue;
      }
      queryParts.push(pair);
    }
  }
  if (fullPath.indexOf('/backend-api') >= 0) {
    queryParts.push('intent=quicksilver');
    queryParts.push('architecture=avas');
  }
  const queryStr: string = queryParts.length > 0 ? `?${queryParts.join('&')}` : '';
  return `${origin}${fullPath}${queryStr}`;
};

export const buildCodexRealtimeAuthHeaders = (
  credentials: CodexRealtimeCredentials,
  sessionId: string,
): Record<string, string> => {
  const token: string = credentials.accessToken.trim();
  if (token.length === 0) {
    throw new CodexRealtimeError(
      'not_signed_in',
      '尚未登录 ChatGPT 语音通道（Codex），请在「设置 → 语音与朗读」中登录，或切回全能模式。',
    );
  }
  const accountId: string = credentials.accountId.trim();
  if (accountId.length === 0) {
    throw new CodexRealtimeError(
      'missing_account_id',
      'ChatGPT 语音通道缺少账户标识（ChatGPT-Account-Id），请在「设置 → 语音与朗读」重新登录后重试。',
    );
  }
  const sid: string = sessionId.trim();
  return {
    'Authorization': `Bearer ${token}`,
    'ChatGPT-Account-Id': accountId,
    'OpenAI-Alpha': CODEX_REALTIME_ALPHA_VALUE,
    'originator': CODEX_REALTIME_ORIGINATOR,
    'x-session-id': sid,
    'session-id': sid,
  };
};

export interface BuildCreateCallRequestInput {
  baseUrl?: string;
  offerSDP: string;
  instructions: string;
  initialItems?: CodexRealtimeInitialItem[];
  credentials: CodexRealtimeCredentials;
  sessionId: string;
  model?: string;
}

export const buildCodexRealtimeCreateCallRequest = (
  input: BuildCreateCallRequestInput,
): CodexRealtimeCreateCallRequestSpec => {
  const url: string = makeCodexRealtimeCreateCallUrl(input.baseUrl ?? CODEX_REALTIME_DEFAULT_BASE_URL);
  const authHeaders: Record<string, string> = buildCodexRealtimeAuthHeaders(input.credentials, input.sessionId);
  const headers: Record<string, string> = {
    'Authorization': authHeaders['Authorization'],
    'ChatGPT-Account-Id': authHeaders['ChatGPT-Account-Id'],
    'OpenAI-Alpha': authHeaders['OpenAI-Alpha'],
    'originator': authHeaders['originator'],
    'x-session-id': authHeaders['x-session-id'],
    'session-id': authHeaders['session-id'],
    'Content-Type': 'application/json',
    'Accept': 'application/sdp, text/plain, */*',
  };

  const delegationObj: Record<string, Object> = {
    'type': 'client',
    'ack_filler': true,
  };
  const sessionPayload: Record<string, Object> = {
    'model': input.model !== undefined && input.model.trim().length > 0
      ? input.model.trim() : CODEX_REALTIME_DEFAULT_MODEL,
    'instructions': input.instructions,
    'delegation': delegationObj,
  };

  const items: CodexRealtimeInitialItem[] = input.initialItems ?? [];
  if (items.length > 0) {
    const serializedItems: Record<string, Object>[] = [];
    for (let i: number = 0; i < items.length; i++) {
      const item: CodexRealtimeInitialItem = items[i];
      const partObj: Record<string, Object> = {
        'type': item.role === 'assistant' ? 'output_text' : 'input_text',
        'text': item.text,
      };
      const itemObj: Record<string, Object> = {
        'type': 'message',
        'role': item.role,
        'content': [partObj],
      };
      serializedItems.push(itemObj);
    }
    sessionPayload['initial_items'] = serializedItems;
  }

  const bodyObj: Record<string, Object> = {
    'sdp': input.offerSDP,
    'session': sessionPayload,
  };

  return {
    url: url,
    method: 'POST',
    headers: headers,
    bodyJson: JSON.stringify(bodyObj),
  };
};

// Strictly decodes Answer SDP from raw SDP, JSON object ({"sdp"} / {"answer":{"sdp"}} / {"data":{"sdp"}}),
// or JSON-encoded string ("v=0\\r\\n..."), normalizing to RFC 4566 CRLF with trailing \r\n and v=0\r\n prefix.
export const decodeAnswerSDP = (rawBody: string): string => {
  if (rawBody.length === 0) {
    throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
  }
  let raw: string = rawBody;
  if (raw.charCodeAt(0) === 0xFEFF) {
    raw = raw.substring(1);
  }
  const trimmed: string = raw.trim();
  if (trimmed.length === 0) {
    throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
  }

  let extracted: string = '';
  if (trimmed.startsWith('{')) {
    let parsed: Record<string, Object>;
    try {
      parsed = JSON.parse(trimmed) as Record<string, Object>;
    } catch (_e) {
      throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
    }
    if (typeof parsed['sdp'] === 'string') {
      extracted = parsed['sdp'] as string;
    } else {
      const answerObj = parsed['answer'] as Record<string, Object> | undefined;
      const dataObj = parsed['data'] as Record<string, Object> | undefined;
      if (answerObj !== undefined && answerObj !== null && typeof answerObj['sdp'] === 'string') {
        extracted = answerObj['sdp'] as string;
      } else if (dataObj !== undefined && dataObj !== null && typeof dataObj['sdp'] === 'string') {
        extracted = dataObj['sdp'] as string;
      } else {
        throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
      }
    }
  } else if (trimmed.startsWith('"')) {
    try {
      const decoded = JSON.parse(trimmed) as Object;
      if (typeof decoded !== 'string') {
        throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
      }
      extracted = decoded as string;
    } catch (_e) {
      throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
    }
  } else {
    extracted = raw;
  }

  if (extracted.length > 0 && extracted.charCodeAt(0) === 0xFEFF) {
    extracted = extracted.substring(1);
  }
  const unified: string = extracted.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  const lines: string[] = unified.split('\n');
  let start: number = 0;
  while (start < lines.length && lines[start].trim().length === 0) start++;
  let end: number = lines.length;
  while (end > start && lines[end - 1].trim().length === 0) end--;
  if (start >= end) {
    throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
  }

  const normalized: string = lines.slice(start, end).join('\r\n') + '\r\n';
  if (!normalized.startsWith('v=0\r\n')) {
    throw new CodexRealtimeError('invalid_answer_sdp', '实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。');
  }
  return normalized;
};

const UUID_36_PATTERN: RegExp = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
const RTC_CALL_ID_PATTERN: RegExp = /^rtc_[A-Za-z0-9_-]+$/;

export const isValidCodexCallId = (candidate: string): boolean => {
  if (candidate.length === 0 || candidate === '.' || candidate === '..') return false;
  if (candidate.startsWith('rtc_')) {
    return RTC_CALL_ID_PATTERN.test(candidate);
  }
  return candidate.length === 36 && UUID_36_PATTERN.test(candidate);
};

export const extractCallIdFromLocation = (rawLocation: string | null | undefined): string => {
  if (rawLocation === null || rawLocation === undefined) {
    throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
  }
  const trimmed: string = rawLocation.trim();
  if (trimmed.length === 0) {
    throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
  }

  let pathPortion: string = '';
  const schemeIdx: number = trimmed.indexOf('://');
  if (schemeIdx >= 0) {
    const afterScheme: string = trimmed.substring(schemeIdx + 3);
    const slashIdx: number = afterScheme.indexOf('/');
    if (slashIdx < 0) {
      throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
    }
    const pathAndRest: string = afterScheme.substring(slashIdx);
    const stopIdx: number = findQueryOrFragmentIndex(pathAndRest);
    pathPortion = stopIdx >= 0 ? pathAndRest.substring(0, stopIdx) : pathAndRest;
  } else {
    const stopIdx: number = findQueryOrFragmentIndex(trimmed);
    pathPortion = stopIdx >= 0 ? trimmed.substring(0, stopIdx) : trimmed;
  }

  const loweredPath: string = pathPortion.toLowerCase();
  if (pathPortion.indexOf('\\') >= 0
    || loweredPath.indexOf('%2e') >= 0
    || loweredPath.indexOf('%2f') >= 0
    || loweredPath.indexOf('%5c') >= 0) {
    throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
  }

  const rawParts: string[] = pathPortion.split('/');
  const decodedSegments: string[] = [];
  for (let i: number = 0; i < rawParts.length; i++) {
    const rawSeg: string = rawParts[i];
    if (rawSeg.length === 0) continue;
    if (rawSeg === '.' || rawSeg === '..') {
      throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
    }
    let decoded: string;
    try {
      decoded = decodeURIComponent(rawSeg);
    } catch (_e) {
      throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
    }
    if (decoded === '.' || decoded === '..' || decoded.indexOf('/') >= 0 || decoded.indexOf('\\') >= 0) {
      throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
    }
    decodedSegments.push(decoded);
  }

  if (decodedSegments.length === 0) {
    throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
  }

  for (let i: number = decodedSegments.length - 1; i >= 0; i--) {
    if (isValidCodexCallId(decodedSegments[i])) {
      return decodedSegments[i];
    }
  }
  throw new CodexRealtimeError('invalid_location_header', '实时语音建连响应缺少有效的通话标识（Location），请稍后重试。');
};

const findQueryOrFragmentIndex = (s: string): number => {
  const q: number = s.indexOf('?');
  const h: number = s.indexOf('#');
  if (q < 0) return h;
  if (h < 0) return q;
  return q < h ? q : h;
};

export const makeCodexRealtimeSidebandUrl = (callId: string): string => {
  const trimmed: string = callId.trim();
  if (!isValidCodexCallId(trimmed)) {
    throw new CodexRealtimeError('invalid_url', '无效的 call_id');
  }
  return `${CODEX_REALTIME_SIDEBAND_BASE_URL}/${encodeURIComponent(trimmed)}`;
};

export const buildCodexRealtimeSidebandRequest = (
  callId: string,
  credentials: CodexRealtimeCredentials,
  sessionId: string,
): CodexRealtimeSidebandRequestSpec => ({
  url: makeCodexRealtimeSidebandUrl(callId),
  headers: buildCodexRealtimeAuthHeaders(credentials, sessionId),
});

// ===== 7 Frameless Bidi Server Events =====

const asString = (v: Object | undefined | null): string | null =>
  typeof v === 'string' ? v as string : null;

const asRecord = (v: Object | undefined | null): Record<string, Object> | null =>
  v !== undefined && v !== null && typeof v === 'object' && !Array.isArray(v)
    ? v as Record<string, Object> : null;

const extractDelegationPrompt = (item: Record<string, Object>, fallbackRoot: Record<string, Object>): string => {
  const contentRaw = item['content'];
  if (Array.isArray(contentRaw)) {
    const parts: string[] = [];
    for (let i: number = 0; i < contentRaw.length; i++) {
      const partObj: Record<string, Object> | null = asRecord(contentRaw[i] as Object);
      const t: string | null = partObj !== null ? asString(partObj['text']) : null;
      if (t !== null && t.trim().length > 0) {
        parts.push(t.trim());
      }
    }
    if (parts.length > 0) return parts.join('\n');
  }
  const direct: string | null = asString(item['text']);
  if (direct !== null && direct.trim().length > 0) return direct.trim();
  const fallback: string | null = asString(fallbackRoot['text']);
  if (fallback !== null && fallback.trim().length > 0) return fallback.trim();
  return '';
};

export const parseCodexRealtimeServerEvent = (jsonText: string): CodexRealtimeServerEvent | null => {
  let root: Record<string, Object> | null = null;
  try {
    root = asRecord(JSON.parse(jsonText) as Object);
  } catch (_e) {
    return null;
  }
  if (root === null) return null;
  const eventType: string | null = asString(root['type']);
  if (eventType === null || eventType.length === 0) return null;

  if (eventType === 'session.started') {
    const session: Record<string, Object> | null = asRecord(root['session']);
    const sid: string | null = (session !== null ? asString(session['id']) : null) ?? asString(root['session_id']);
    return { type: 'session.started', sessionId: sid };
  }

  if (eventType === 'session.updated') {
    const session: Record<string, Object> | null = asRecord(root['session']);
    const sid: string | null = (session !== null ? asString(session['id']) : null) ?? asString(root['session_id']);
    return { type: 'session.updated', sessionId: sid };
  }

  if (eventType === 'input_transcript.added') {
    const item: Record<string, Object> | null = asRecord(root['item']);
    const itemId: string | null = (item !== null ? asString(item['id']) : null) ?? asString(root['item_id']);
    const text: string = (item !== null ? asString(item['text']) : null)
      ?? asString(root['text']) ?? asString(root['delta']) ?? '';
    return { type: 'input_transcript.added', itemId: itemId, text: text };
  }

  if (eventType === 'output_transcript.added') {
    const item: Record<string, Object> | null = asRecord(root['item']);
    const itemId: string | null = (item !== null ? asString(item['id']) : null) ?? asString(root['item_id']);
    const text: string = (item !== null ? asString(item['text']) : null)
      ?? asString(root['text']) ?? asString(root['delta']) ?? '';
    return { type: 'output_transcript.added', itemId: itemId, text: text };
  }

  if (eventType === 'turn.done') {
    const turn: Record<string, Object> | null = asRecord(root['turn']);
    const roleRaw: string = ((turn !== null ? asString(turn['role']) : null) ?? asString(root['role']) ?? '').toLowerCase();
    const role: CodexRealtimeTurnRole = roleRaw === 'user' ? 'user' : (roleRaw === 'assistant' ? 'assistant' : 'unknown');
    const transcript: string = (turn !== null ? asString(turn['transcript']) : null)
      ?? (turn !== null ? asString(turn['text']) : null)
      ?? asString(root['transcript']) ?? '';
    const itemId: string | null = (turn !== null ? asString(turn['id']) : null) ?? asString(root['item_id']);
    return { type: 'turn.done', role: role, transcript: transcript, itemId: itemId };
  }

  if (eventType === 'delegation.created') {
    const item: Record<string, Object> = asRecord(root['item']) ?? root;
    const itemType: string | null = asString(item['type']);
    const target: string = (asString(item['target']) ?? asString(root['target']) ?? '').toLowerCase();
    if ((itemType !== null && itemType.toLowerCase() !== 'delegation') || target !== 'client') {
      return { type: 'unknown', rawType: eventType };
    }
    const rawId: string | null = asString(item['id']) ?? asString(root['item_id']);
    const itemId: string = rawId !== null ? rawId.trim() : '';
    if (itemId.length === 0) {
      return { type: 'unknown', rawType: eventType };
    }
    const prompt: string = extractDelegationPrompt(item, root);
    return { type: 'delegation.created', itemId: itemId, target: target, prompt: prompt };
  }

  if (eventType === 'error') {
    const errObj: Record<string, Object> | null = asRecord(root['error']);
    const code: string | null = (errObj !== null ? asString(errObj['code']) : null) ?? asString(root['code']);
    const message: string = (errObj !== null ? asString(errObj['message']) : null)
      ?? asString(root['message']) ?? '实时语音服务出现错误';
    return { type: 'error', code: code, message: message };
  }

  return { type: 'unknown', rawType: eventType };
};

// ===== Outbound Frameless Bidi Builders =====

export const makeDelegationContextAppendPayloads = (
  delegationItemId: string,
  text: string,
  channelOrLimit?: CodexRealtimeContextAppendChannel | number,
  maxChunkBytes: number = CODEX_REALTIME_MAX_CONTEXT_CHUNK_BYTES,
): string[] => {
  const chunks: string[] = chunkUtf8Safe(text, typeof channelOrLimit === 'number' ? channelOrLimit : maxChunkBytes);
  const out: string[] = [];
  for (let i: number = 0; i < chunks.length; i++) {
    const partObj: Record<string, string> = {
      'type': 'input_text',
      'text': chunks[i],
    };
    const payload: Record<string, Object> = {
      'type': 'delegation.context.append',
      'delegation_item_id': delegationItemId,
      'content': [partObj],
    };
    if (typeof channelOrLimit === 'string') {
      payload['channel'] = channelOrLimit;
    }
    out.push(JSON.stringify(payload));
  }
  return out;
};

export const makeSessionContextAppendPayloads = (
  text: string,
  channelOrLimit?: CodexRealtimeContextAppendChannel | number,
  maxChunkBytes: number = CODEX_REALTIME_MAX_CONTEXT_CHUNK_BYTES,
): string[] => {
  const chunks: string[] = chunkUtf8Safe(text, typeof channelOrLimit === 'number' ? channelOrLimit : maxChunkBytes);
  const out: string[] = [];
  for (let i: number = 0; i < chunks.length; i++) {
    const partObj: Record<string, string> = {
      'type': 'input_text',
      'text': chunks[i],
    };
    const payload: Record<string, Object> = {
      'type': 'session.context.append',
      'content': [partObj],
    };
    if (typeof channelOrLimit === 'string') {
      payload['channel'] = channelOrLimit;
    }
    out.push(JSON.stringify(payload));
  }
  return out;
};

export const makeSessionClosePayload = (): string => '{"type":"session.close"}';

// ===== Server Error Localization =====

const CJK_CHAR_PATTERN: RegExp = /[\u4E00-\u9FFF]/;

export const localizeCodexRealtimeServerError = (
  code: string | null | undefined,
  rawMessage: string | null | undefined,
): string => {
  const normalizedCode: string = code !== null && code !== undefined ? code.trim().toLowerCase() : '';
  const raw: string = rawMessage !== null && rawMessage !== undefined ? rawMessage.trim() : '';
  const lowered: string = raw.toLowerCase();

  if (normalizedCode.indexOf('rate_limit') >= 0
    || lowered.indexOf('rate limit') >= 0
    || lowered.indexOf('too many requests') >= 0) {
    return '实时语音请求过于频繁，请稍后再试。';
  }
  if (normalizedCode.indexOf('quota') >= 0
    || lowered.indexOf('quota') >= 0
    || lowered.indexOf('insufficient credit') >= 0) {
    return '当前账号实时语音额度不足，请稍后重试或切回全能模式。';
  }
  if (normalizedCode.indexOf('auth') >= 0
    || lowered.indexOf('unauthorized') >= 0
    || lowered.indexOf('authentication') >= 0) {
    return 'ChatGPT 语音通道登录已失效，请前往设置重新登录。';
  }
  if (lowered.indexOf('session') >= 0
    && (lowered.indexOf('expired') >= 0 || lowered.indexOf('closed') >= 0 || lowered.indexOf('not found') >= 0)) {
    return '当前语音会话已失效，请挂断后重新拨打。';
  }
  if (lowered.indexOf('invalid value') >= 0
    || lowered.indexOf('supported values') >= 0
    || lowered.indexOf('unknown_parameter') >= 0
    || lowered.indexOf('missing required') >= 0
    || normalizedCode.indexOf('invalid_request') >= 0) {
    return '实时语音协议同步异常，请重新发起通话。';
  }
  if (lowered.indexOf('timeout') >= 0 || lowered.indexOf('timed out') >= 0) {
    return '实时语音响应超时，请稍后再试。';
  }
  if (raw.length > 0 && CJK_CHAR_PATTERN.test(raw) && lowered.indexOf('invalid value') < 0) {
    return raw.substring(0, 120);
  }
  return '实时语音服务暂时异常，请稍后再试。';
};

// ===== Prompt & Initial Context Builders =====

export interface BuildCodexRealtimeInstructionsOptions {
  userNickname?: string;
  coreMemories?: string[];
  memoryBudgetChars?: number;
  recentContextSummary?: string;
  isReconnect?: boolean;
  reconnectRecentTranscript?: string;
  macPaired?: boolean;
  cloudPaired?: boolean;
  rendererVersion?: PromptRendererVersion;
}

export const buildCodexRealtimeInstructions = (
  agentName: string,
  soulMarkdown: string = '',
  options?: BuildCodexRealtimeInstructionsOptions,
): string => {
  const name: string = agentName.trim().length > 0 ? agentName.trim() : 'Amber';
  const nickname: string = options?.userNickname !== undefined ? options.userNickname.trim() : '';
  const intro: string = nickname.length > 0
    ? `你是 ${name}，用户「${nickname}」的个人 AI 助手，正在通过实时全双工语音通话与对方交流。`
    : `你是 ${name}，用户的个人 AI 助手，正在通过实时全双工语音通话与用户交流。`;

  const hostHint: string = (options?.macPaired === true || options?.cloudPaired === true)
    ? '- 已支持跨端调度：用户口头说在 Mac / 云端 / 本机执行时，直接发起 client 委派并原样保留目标端要求，由主脑按本次委派路由。'
    : '- 用户要求转交 Mac 或云端处理时，仍发起 client 委派，由主脑检查配对状态并优雅提示或在本机兜底。';

  const sections: string[] = [
    intro,
    VOICE_CALL_SPOKEN_STYLE_PROMPT,
    VOICE_DEVICE_DELEGATION + '本通道用 client 委派实现该操作。',
    [
      '【双轨交付与主脑委派规则】',
      '- 日常闲聊、快速问答、追问澄清请直接自然口语回答。',
      '- 本通道不能直接发送资料，必须通过 client 委派主脑调用 send_to_chat。仅在主脑回传 visible=true 后才可说已发送，失败时如实说明。',
      '- 用户明确说“挂了吧”“拜拜”“先这样”或“结束通话”时，先简短自然道别，随后立即发起 client 委派，请 Amber 主脑调用 voice_call(action="end")。等待应用挂断，收到这次委派的结果后无需再播报。',
      '- 当用户需要查询联网信息、查看或记录个人记忆、操作日程/待办/工作区文件、调用工具，或把任务转交 Mac / 云端处理时，立即发起 client 委派（delegation），由 Amber 主脑执行真实工具。',
      hostHint,
      '- 视觉看图：当用户说“帮我看看这张图”“我拍给你看”或需要展示画面时，不要挂断电话，自然提醒对方直接点通话条上的选图或拍照按钮发过来，收到主脑视觉分析后再口播重点。',
      '- 委派执行期间可以正常边干边聊。用户明确取消任务、口头纠偏或追加要求时，发起 client 委派并转达原话。询问进度和普通闲聊直接口头回应，不要编造进度。',
      '- 收到【待口头确认】【待屏幕确认】或【待用户选择】侧通道提示时，立即用 1–2 句自然口语向用户确认；若提示高风险仅限屏幕确认，明确提醒用户在屏幕上点击。',
      '- 除结束通话外，收到主脑回传的结果后，立即用 1–2 句自然口语提炼重点播报；如果主脑提示权限未开启、需要屏幕确认或执行失败，必须第一时间据实告诉用户并提醒按文字记录中的步骤处理。',
    ].join('\n'),
  ];
  const soul: string = resolveVoiceSoulMarkdownReadOnly(
    soulMarkdown,
    options?.rendererVersion ?? DEFAULT_PROMPT_RENDERER_VERSION,
  );
  if (soul.length > 0) {
    sections.push(`【人设要点（精简）】\n${soul.substring(0, 600)}`);
  }
  const memories: string[] = options?.coreMemories ?? [];
  if (memories.length > 0) {
    const formattedMem: string = formatVoiceMemoriesForPrompt(memories, options?.memoryBudgetChars ?? VOICE_DEFAULT_MEMORY_BUDGET_CHARS);
    if (formattedMem.length > 0) {
      sections.push(`【用户核心记忆（仅供参考，自然融入勿生硬复读）】\n${formattedMem}`);
    }
  }
  const recentSummary: string = options?.recentContextSummary !== undefined
    ? options.recentContextSummary.trim() : '';
  if (recentSummary.length > 0) {
    sections.push(`【近期对话背景】\n${recentSummary.substring(0, 600)}`);
  }
  if (options?.isReconnect === true) {
    const digest: string = options.reconnectRecentTranscript !== undefined
      ? options.reconnectRecentTranscript.trim() : '';
    const reconnectLines: string[] = [
      '【无缝续聊提示】',
      '刚才信号短暂波动已自动静默重连，通话仍在继续。请不要重新打招呼、不要从头自我介绍，直接自然接着刚才的话题继续聊。',
    ];
    if (digest.length > 0) {
      reconnectLines.push(`断线前最近几句：\n${digest.substring(0, 500)}`);
    }
    sections.push(reconnectLines.join('\n'));
  }
  return sections.join('\n\n');
};

export const buildCodexRealtimeInitialItems = (
  messages: UIMessage[],
  maxMessages: number = 8,
  maxTotalChars: number = 2400,
): CodexRealtimeInitialItem[] => {
  const collected: CodexRealtimeInitialItem[] = [];
  let usedChars: number = 0;

  for (let i: number = messages.length - 1; i >= 0; i--) {
    if (collected.length >= maxMessages) break;
    const msg: UIMessage = messages[i];
    if (msg.role !== 'user' && msg.role !== 'assistant') continue;
    if (isVoiceCallSummaryMessage(msg)) continue;
    const role: 'user' | 'assistant' = msg.role === 'user' ? 'user' : 'assistant';
    const textParts: string[] = [];
    for (let j: number = 0; j < msg.parts.length; j++) {
      const part = msg.parts[j];
      if (part.type === 'text' && part.text.length > 0) {
        textParts.push(part.text);
      }
    }
    const cleaned: string = stripAssistantBubbleSplitMarkers(textParts.join('\n')).trim();
    if (cleaned.length === 0) continue;
    const clipped: string = cleaned.substring(0, 400);
    if (usedChars + clipped.length > maxTotalChars && collected.length > 0) break;
    usedChars += clipped.length;
    collected.push({ role: role, text: clipped });
  }

  collected.reverse();
  return collected;
};

// ===== Injectable Signaling & Sideband Client (Testable in Node + Production on HarmonyOS) =====

export interface CodexRealtimeHttpResponse {
  statusCode: number;
  body: string;
  headers: Record<string, string>;
}

export interface CodexRealtimeHttpTransport {
  send(request: CodexRealtimeCreateCallRequestSpec): Promise<CodexRealtimeHttpResponse>;
}

export interface CodexRealtimeWebSocketCallbacks {
  onMessage: (text: string) => void;
  onClose: (reason: string, code?: number) => void;
}

export interface CodexRealtimeWebSocketConnection {
  sendText(text: string): Promise<void>;
  close(): void;
}

export interface CodexRealtimeWebSocketConnector {
  connect(
    request: CodexRealtimeSidebandRequestSpec,
    callbacks: CodexRealtimeWebSocketCallbacks,
  ): Promise<CodexRealtimeWebSocketConnection>;
}

export interface CodexRealtimeCredentialProvider {
  resolveCredentials(forceRefresh: boolean): Promise<CodexRealtimeCredentials>;
}

export interface CodexRealtimeSignalingClientDeps {
  baseUrl?: string;
  credentialProvider: CodexRealtimeCredentialProvider;
  httpTransport: CodexRealtimeHttpTransport;
  webSocketConnector: CodexRealtimeWebSocketConnector;
  retryDelaysMs?: number[];
  sleep?: (ms: number) => Promise<void>;
}

const findHeaderCaseInsensitive = (headers: Record<string, string>, name: string): string | null => {
  const target: string = name.toLowerCase();
  const keys: string[] = Object.keys(headers);
  for (let i: number = 0; i < keys.length; i++) {
    if (keys[i].toLowerCase() === target) {
      return headers[keys[i]];
    }
  }
  return null;
};

const extractSafeHttpErrorSnippet = (body: string): string => {
  const trimmed: string = body.trim();
  if (trimmed.length === 0) return '';
  try {
    const parsed: Record<string, Object> | null = asRecord(JSON.parse(trimmed) as Object);
    if (parsed !== null) {
      const errObj: Record<string, Object> | null = asRecord(parsed['error']);
      const errMsg: string | null = errObj !== null ? asString(errObj['message']) : null;
      if (errMsg !== null && errMsg.length > 0) return errMsg.substring(0, 240);
      const detail: string | null = asString(parsed['detail']);
      if (detail !== null && detail.length > 0) return detail.substring(0, 240);
      const message: string | null = asString(parsed['message']);
      if (message !== null && message.length > 0) return message.substring(0, 240);
    }
  } catch (_e) {
    // Plain text fallback
  }
  return trimmed.substring(0, 240);
};

export class CodexRealtimeSignalingClient {
  private readonly baseUrl: string;
  private readonly credentialProvider: CodexRealtimeCredentialProvider;
  private readonly httpTransport: CodexRealtimeHttpTransport;
  private readonly webSocketConnector: CodexRealtimeWebSocketConnector;
  private readonly retryDelaysMs: number[];
  private readonly sleepFn: (ms: number) => Promise<void>;
  private activeSocket: CodexRealtimeWebSocketConnection | null = null;
  private socketEpoch: number = 0;
  private readonly preferredModels: Map<string, string> = new Map<string, string>();

  constructor(deps: CodexRealtimeSignalingClientDeps) {
    this.baseUrl = deps.baseUrl ?? CODEX_REALTIME_DEFAULT_BASE_URL;
    this.credentialProvider = deps.credentialProvider;
    this.httpTransport = deps.httpTransport;
    this.webSocketConnector = deps.webSocketConnector;
    this.retryDelaysMs = deps.retryDelaysMs ?? CODEX_REALTIME_SIDEBAND_404_RETRY_DELAYS_MS;
    this.sleepFn = deps.sleep ?? ((ms: number): Promise<void> =>
      new Promise<void>((resolve: () => void): void => { setTimeout(resolve, ms); }));
  }

  async createCall(
    offerSDP: string,
    instructions: string,
    initialItems: CodexRealtimeInitialItem[],
    sessionId: string,
  ): Promise<CodexRealtimeCallCreationResult> {
    let credentials: CodexRealtimeCredentials = await this.credentialProvider.resolveCredentials(false);
    const preferred = this.preferredModels.get(credentials.accountId || 'default') ?? CODEX_REALTIME_DEFAULT_MODEL;
    const models = [preferred, ...CODEX_REALTIME_MODEL_FALLBACK_CHAIN.filter((id: string) => id !== preferred)];
    let refreshed = false;
    let index = 0;
    let response: CodexRealtimeHttpResponse;
    while (true) {
      response = await this.executeCreateCall(
        offerSDP, instructions, initialItems, credentials, sessionId, models[index]);
      if (response.statusCode === 401 && !refreshed) {
        credentials = await this.credentialProvider.resolveCredentials(true);
        refreshed = true;
        continue;
      }
      if ((response.statusCode !== 400 && response.statusCode !== 404) || index + 1 >= models.length
        || !/model|invalid value|supported values|not found|not_found|unsupported|invalid_request/i.test(response.body)) {
        break;
      }
      index++;
    }

    if (response.statusCode < 200 || response.statusCode >= 300) {
      const snippet: string = extractSafeHttpErrorSnippet(response.body);
      if (response.statusCode === 401 || response.statusCode === 403) {
        throw new CodexRealtimeError(
          'http_failure',
          `ChatGPT / Codex 登录已失效或当前账号暂不支持极速语音（HTTP ${response.statusCode}），请在「设置 → 语音与朗读」重新登录或切回全能模式。`,
          response.statusCode,
        );
      }
      const msg: string = snippet.length > 0
        ? `实时语音建连失败（HTTP ${response.statusCode}）：${snippet}`
        : `实时语音建连失败（HTTP ${response.statusCode}）。`;
      throw new CodexRealtimeError('http_failure', msg, response.statusCode);
    }

    const answerSDP: string = decodeAnswerSDP(response.body);
    const locationHeader: string | null = findHeaderCaseInsensitive(response.headers, 'location');
    const callId: string = extractCallIdFromLocation(locationHeader);
    this.preferredModels.set(credentials.accountId || 'default', models[index]);

    return {
      model: models[index],
      callId: callId,
      answerSDP: answerSDP,
      sessionId: sessionId,
      credentials: credentials,
    };
  }

  private executeCreateCall(
    offerSDP: string,
    instructions: string,
    initialItems: CodexRealtimeInitialItem[],
    credentials: CodexRealtimeCredentials,
    sessionId: string,
    model: string,
  ): Promise<CodexRealtimeHttpResponse> {
    const req: CodexRealtimeCreateCallRequestSpec = buildCodexRealtimeCreateCallRequest({
      baseUrl: this.baseUrl,
      model: model,
      offerSDP: offerSDP,
      instructions: instructions,
      initialItems: initialItems,
      credentials: credentials,
      sessionId: sessionId,
    });
    return this.httpTransport.send(req);
  }

  async attachSideband(
    callId: string,
    sessionId: string,
    credentials: CodexRealtimeCredentials,
    onEvent: (event: CodexRealtimeServerEvent) => void,
    onDisconnect: (reason: string) => void,
  ): Promise<void> {
    this.disconnectSideband();
    const request: CodexRealtimeSidebandRequestSpec = buildCodexRealtimeSidebandRequest(
      callId, credentials, sessionId);

    const epoch: number = ++this.socketEpoch;
    const totalAttempts: number = this.retryDelaysMs.length + 1;
    let lastError: Error | null = null;

    for (let attempt: number = 0; attempt < totalAttempts; attempt++) {
      if (this.socketEpoch !== epoch) return;
      try {
        const socket: CodexRealtimeWebSocketConnection = await this.webSocketConnector.connect(request, {
          onMessage: (text: string): void => {
            if (this.socketEpoch !== epoch) return;
            const parsed: CodexRealtimeServerEvent | null = parseCodexRealtimeServerEvent(text);
            if (parsed !== null) onEvent(parsed);
          },
          onClose: (reason: string): void => {
            if (this.socketEpoch !== epoch) return;
            this.activeSocket = null;
            onDisconnect(reason.length > 0 ? `实时语音控制通道已断开：${reason}` : '实时语音控制通道已断开');
          },
        });
        if (this.socketEpoch !== epoch) {
          socket.close();
          return;
        }
        this.activeSocket = socket;
        return;
      } catch (err) {
        const errorObj: Error = err instanceof Error ? err : new Error(String(err));
        lastError = errorObj;
        if (err instanceof CodexRealtimeWebSocketConnectError && err.statusCode === 404
          && attempt < this.retryDelaysMs.length) {
          await this.sleepFn(this.retryDelaysMs[attempt]);
          continue;
        }
        if (err instanceof CodexRealtimeWebSocketConnectError) {
          const code: number | null = err.statusCode;
          const msg: string = code !== null
            ? (err.message.length > 0 ? `实时语音控制通道连接失败（HTTP ${code}）：${err.message}` : `实时语音控制通道连接失败（HTTP ${code}）。`)
            : (err.message.length > 0 ? `实时语音控制通道连接失败：${err.message}` : '实时语音控制通道连接失败，请检查网络后重试。');
          throw new CodexRealtimeError('sideband_connect_failed', msg, code);
        }
        throw new CodexRealtimeError(
          'sideband_connect_failed',
          `实时语音控制通道连接失败：${errorObj.message}`,
          null,
        );
      }
    }

    throw new CodexRealtimeError(
      'sideband_connect_failed',
      lastError !== null ? `实时语音控制通道连接失败：${lastError.message}` : 'Sideband 重试后仍无法连接',
      null,
    );
  }

  async sendDelegationContextAppend(
    delegationItemId: string,
    text: string,
    channel?: CodexRealtimeContextAppendChannel,
  ): Promise<void> {
    await this.sendContextFrames(makeDelegationContextAppendPayloads(delegationItemId, text, channel));
  }

  async sendSessionContextAppend(
    text: string,
    channel?: CodexRealtimeContextAppendChannel,
  ): Promise<void> {
    await this.sendContextFrames(makeSessionContextAppendPayloads(text, channel));
  }

  private async sendContextFrames(payloads: string[]): Promise<void> {
    const socket = this.activeSocket;
    if (socket === null) {
      throw new CodexRealtimeError('sideband_not_connected', '实时语音控制通道尚未连接。');
    }
    for (const payload of payloads) {
      if (socket !== this.activeSocket) {
        throw new CodexRealtimeError('sideband_not_connected', '原语音控制通道已关闭。');
      }
      await socket.sendText(payload);
    }
  }

  async closeGracefully(): Promise<void> {
    const socket: CodexRealtimeWebSocketConnection | null = this.activeSocket;
    this.socketEpoch++;
    this.activeSocket = null;
    if (socket !== null) {
      try {
        await socket.sendText(makeSessionClosePayload());
      } catch (_e) {
        // Ignore send failure during shutdown
      }
      socket.close();
    }
  }

  disconnectSideband(): void {
    this.socketEpoch++;
    const socket: CodexRealtimeWebSocketConnection | null = this.activeSocket;
    this.activeSocket = null;
    if (socket !== null) {
      socket.close();
    }
  }
}
