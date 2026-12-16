// voice_call_record.ts — 语音通话记录元数据与时间线通话卡片投影（纯 ArkTS，零 SDK 依赖）
// 复用已有 UIMessagePartText.metadata 字段标记每条口语转写与通话总结卡所属 callId（不新建表）；
// 持久化消息仍留在会话中供主脑后续文字对话上下文完整读取，时间线层收拢为单张可展开通话卡片。

import type { JsonObject, JsonValue } from '../chat/json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartText } from '../chat/message.ts';
import { toText } from '../chat/message.ts';
import type { VoiceCallEngineMode } from './voice_settings.ts';
import { formatCallTimelineSummary } from './voice_call_state.ts';

export const VOICE_CALL_ID_METADATA_KEY: string = 'voice_call_id';
export const VOICE_CALL_KIND_METADATA_KEY: string = 'voice_call_kind';
export const VOICE_CALL_DURATION_SEC_METADATA_KEY: string = 'voice_call_duration_sec';
export const VOICE_CALL_ENGINE_MODE_METADATA_KEY: string = 'voice_call_engine_mode';
export const VOICE_CALL_STARTED_AT_METADATA_KEY: string = 'voice_call_started_at';
export const VOICE_CALL_ENDED_AT_METADATA_KEY: string = 'voice_call_ended_at';
export const VOICE_CALL_RECAP_BULLETS_METADATA_KEY: string = 'voice_call_recap_bullets';
export const VOICE_CALL_SAVED_TODOS_COUNT_METADATA_KEY: string = 'voice_call_saved_todos_count';
export const VOICE_CALL_SAVED_MEMORIES_COUNT_METADATA_KEY: string = 'voice_call_saved_memories_count';

export type VoiceCallMessageKind = 'transcript' | 'summary';

// A persisted in-flight request cannot continue after a process restart.
const minutesSession = Date.now();

interface VoiceMinutes {
  digestStatus?: 'idle' | 'generating' | 'ready' | 'failed';
  title?: string;
  overview?: string;
  keyPoints?: string[];
  actionItems?: string[];
}

export interface VoiceCallMessageMeta extends VoiceMinutes {
  callId: string;
  kind: VoiceCallMessageKind;
  durationSeconds: number;
  engineMode: VoiceCallEngineMode;
  startedAt: string;
  endedAt: string;
  recapBullets: string[];
  savedTodosCount: number;
  savedMemoriesCount: number;
}

export interface VoiceCallSummaryMetaInput extends VoiceMinutes {
  callId: string;
  durationSeconds: number;
  engineMode: VoiceCallEngineMode;
  startedAt: string;
  endedAt: string;
  recapBullets?: string[];
  savedTodosCount?: number;
  savedMemoriesCount?: number;
}

export interface VoiceCallTranscriptEntry {
  messageId: string;
  role: 'user' | 'assistant';
  text: string;
  createdAt: string;
}

export interface VoiceCallCardModel extends VoiceMinutes {
  callId: string;
  durationSeconds: number;
  engineMode: VoiceCallEngineMode;
  startedAt: string;
  endedAt: string;
  turnCount: number;
  previewLines: string[];
  recapBullets: string[];
  savedTodosCount: number;
  savedMemoriesCount: number;
  entries: VoiceCallTranscriptEntry[];
  signature: string;
}

export interface VoiceCallTimelineProjection {
  hiddenIndices: Set<number>;
  cardsByIndex: Map<number, VoiceCallCardModel>;
}

const cloneMetadata = (source: JsonObject | null): JsonObject => {
  const out: JsonObject = {};
  if (source === null) return out;
  const keys: string[] = Object.keys(source);
  for (let i: number = 0; i < keys.length; i++) {
    out[keys[i]] = source[keys[i]];
  }
  return out;
};

const readStringField = (meta: JsonObject, key: string): string => {
  const raw: JsonValue | undefined = meta[key];
  return typeof raw === 'string' ? raw.trim() : '';
};

const readNumberField = (meta: JsonObject, key: string): number => {
  const raw: JsonValue | undefined = meta[key];
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    return Math.max(0, Math.floor(raw));
  }
  return 0;
};

const readStringArrayField = (meta: JsonObject, key: string): string[] => {
  const raw: JsonValue | undefined = meta[key];
  if (Array.isArray(raw)) {
    const out: string[] = [];
    for (let i: number = 0; i < raw.length; i++) {
      const item: JsonValue = raw[i];
      if (typeof item === 'string' && item.trim().length > 0) {
        out.push(item.trim());
      }
    }
    return out;
  }
  if (typeof raw === 'string' && raw.trim().startsWith('[')) {
    try {
      const parsed = JSON.parse(raw) as JsonValue;
      if (Array.isArray(parsed)) {
        const out: string[] = [];
        for (let i: number = 0; i < parsed.length; i++) {
          const item: JsonValue = parsed[i];
          if (typeof item === 'string' && item.trim().length > 0) {
            out.push(item.trim());
          }
        }
        return out;
      }
    } catch (_e) {
      return [];
    }
  }
  return [];
};

const readEngineModeField = (meta: JsonObject): VoiceCallEngineMode => {
  const raw: string = readStringField(meta, VOICE_CALL_ENGINE_MODE_METADATA_KEY);
  if (raw === 'cascaded') return 'cascaded';
  if (raw === 'gemini_live') return 'gemini_live';
  return 'codex_realtime';
};

export const makeVoiceCallTranscriptMetadata = (
  callId: string,
  engineMode: VoiceCallEngineMode = 'codex_realtime',
): JsonObject => {
  const meta: JsonObject = {};
  meta[VOICE_CALL_ID_METADATA_KEY] = callId.trim();
  meta[VOICE_CALL_KIND_METADATA_KEY] = 'transcript';
  meta[VOICE_CALL_ENGINE_MODE_METADATA_KEY] = engineMode;
  return meta;
};

export const makeVoiceCallSummaryMetadata = (input: VoiceCallSummaryMetaInput): JsonObject => {
  const meta: JsonObject = {};
  meta[VOICE_CALL_ID_METADATA_KEY] = input.callId.trim();
  meta[VOICE_CALL_KIND_METADATA_KEY] = 'summary';
  meta[VOICE_CALL_DURATION_SEC_METADATA_KEY] = Math.max(0, Math.floor(input.durationSeconds));
  meta[VOICE_CALL_ENGINE_MODE_METADATA_KEY] = input.engineMode;
  if (input.startedAt.trim().length > 0) meta[VOICE_CALL_STARTED_AT_METADATA_KEY] = input.startedAt.trim();
  if (input.endedAt.trim().length > 0) meta[VOICE_CALL_ENDED_AT_METADATA_KEY] = input.endedAt.trim();
  if (input.digestStatus) meta['voice_call_digest_status'] = input.digestStatus;
  if (input.digestStatus === 'generating') meta['voice_call_digest_session'] = minutesSession;
  if (input.title) meta['voice_call_title'] = input.title;
  if (input.overview) meta['voice_call_overview'] = input.overview;
  if (input.actionItems?.length) meta['voice_call_action_items'] = input.actionItems;
  // Keep one canonical array so older clients can read new minutes.
  const points = (input.keyPoints ?? input.recapBullets ?? []).map((item: string) => item.trim()).filter((item: string) => item.length > 0);
  if (points.length) meta[VOICE_CALL_RECAP_BULLETS_METADATA_KEY] = points;
  if (input.savedTodosCount !== undefined && input.savedTodosCount > 0) {
    meta[VOICE_CALL_SAVED_TODOS_COUNT_METADATA_KEY] = Math.floor(input.savedTodosCount);
  }
  if (input.savedMemoriesCount !== undefined && input.savedMemoriesCount > 0) {
    meta[VOICE_CALL_SAVED_MEMORIES_COUNT_METADATA_KEY] = Math.floor(input.savedMemoriesCount);
  }
  return meta;
};

export const makeVoiceCallSummaryText = (durationSeconds: number): string =>
  formatCallTimelineSummary(durationSeconds);

export const tagVoiceCallTranscriptParts = (
  parts: UIMessagePart[],
  callId: string,
  engineMode: VoiceCallEngineMode = 'codex_realtime',
): UIMessagePart[] => {
  const trimmedId: string = callId.trim();
  if (trimmedId.length === 0) return parts;
  const nextParts: UIMessagePart[] = parts.slice();
  for (let i: number = 0; i < nextParts.length; i++) {
    const part: UIMessagePart = nextParts[i];
    if (part.type === 'text') {
      const textPart: UIMessagePartText = part as UIMessagePartText;
      const merged: JsonObject = cloneMetadata(textPart.metadata);
      merged[VOICE_CALL_ID_METADATA_KEY] = trimmedId;
      merged[VOICE_CALL_KIND_METADATA_KEY] = 'transcript';
      merged[VOICE_CALL_ENGINE_MODE_METADATA_KEY] = engineMode;
      nextParts[i] = { type: 'text', text: textPart.text, metadata: merged };
      return nextParts;
    }
  }
  const meta: JsonObject = makeVoiceCallTranscriptMetadata(trimmedId, engineMode);
  nextParts.unshift({ type: 'text', text: '', metadata: meta });
  return nextParts;
};

export const readVoiceCallMeta = (message: UIMessage): VoiceCallMessageMeta | null => {
  for (let i: number = 0; i < message.parts.length; i++) {
    const part: UIMessagePart = message.parts[i];
    if (part.type !== 'text' || part.metadata === null) continue;
    const callId: string = readStringField(part.metadata, VOICE_CALL_ID_METADATA_KEY);
    if (callId.length === 0) continue;
    const rawKind: string = readStringField(part.metadata, VOICE_CALL_KIND_METADATA_KEY);
    if (rawKind !== 'transcript' && rawKind !== 'summary') continue;
    let points = readStringArrayField(part.metadata, VOICE_CALL_RECAP_BULLETS_METADATA_KEY);
    for (const key of ['keyPoints', 'summaryPoints', 'bullets']) {
      if (points.length > 0 || rawKind !== 'summary') break;
      points = readStringArrayField(part.metadata, key);
    }
    const overview = readStringField(part.metadata, 'voice_call_overview');
    let status = readStringField(part.metadata, 'voice_call_digest_status');
    if (status === 'generating' && part.metadata['voice_call_digest_session'] !== minutesSession) {
      status = overview || points.length ? 'ready' : 'failed';
    }
    return {
      digestStatus: status === 'generating' || status === 'failed' || status === 'idle' || status === 'ready'
        ? status : (points.length ? 'ready' : 'idle'),
      title: readStringField(part.metadata, 'voice_call_title'),
      overview: overview,
      actionItems: readStringArrayField(part.metadata, 'voice_call_action_items'),
      keyPoints: points,
      callId: callId,
      kind: rawKind,
      durationSeconds: readNumberField(part.metadata, VOICE_CALL_DURATION_SEC_METADATA_KEY),
      engineMode: readEngineModeField(part.metadata),
      startedAt: readStringField(part.metadata, VOICE_CALL_STARTED_AT_METADATA_KEY),
      endedAt: readStringField(part.metadata, VOICE_CALL_ENDED_AT_METADATA_KEY),
      recapBullets: points,
      savedTodosCount: readNumberField(part.metadata, VOICE_CALL_SAVED_TODOS_COUNT_METADATA_KEY),
      savedMemoriesCount: readNumberField(part.metadata, VOICE_CALL_SAVED_MEMORIES_COUNT_METADATA_KEY),
    };
  }
  return null;
};

export const isVoiceCallTranscriptMessage = (message: UIMessage): boolean => {
  const meta: VoiceCallMessageMeta | null = readVoiceCallMeta(message);
  return meta !== null && meta.kind === 'transcript';
};

export const isVoiceCallSummaryMessage = (message: UIMessage): boolean => {
  const meta: VoiceCallMessageMeta | null = readVoiceCallMeta(message);
  return meta !== null && meta.kind === 'summary';
};

export const isVoiceCallMessage = (message: UIMessage): boolean =>
  readVoiceCallMeta(message) !== null;

export const isVoiceCallPureSpokenAssistantMessage = (message: UIMessage): boolean => {
  if (message.role !== 'assistant') return false;
  if (toText(message).trim().length === 0) return false;
  for (let i: number = 0; i < message.parts.length; i++) {
    const type: string = message.parts[i].type;
    if (type !== 'text' && type !== 'reasoning') return false;
  }
  return true;
};

export const computeVoiceCallTurnCount = (entries: VoiceCallTranscriptEntry[]): number => {
  let turns: number = 0;
  let hasUser: boolean = false;
  for (const entry of entries) {
    if (entry.role === 'user') {
      hasUser = true;
      turns++;
    } else if (!hasUser) {
      turns++;
    }
  }
  return turns;
};

const clipPreviewText = (raw: string, maxChars: number): string => {
  const singleLine: string = raw.replace(/[\r\n]+/g, ' ').replace(/\s+/g, ' ').trim();
  const chars: string[] = Array.from(singleLine);
  if (chars.length <= maxChars) return singleLine;
  return `${chars.slice(0, Math.max(1, maxChars - 1)).join('')}…`;
};

export const buildVoiceCallPreviewLines = (
  entries: VoiceCallTranscriptEntry[],
  agentDisplayName: string = 'Amber',
  maxLines: number = 2,
  maxCharsPerLine: number = 44,
): string[] => {
  const name: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';
  const lines: string[] = [];
  for (let i: number = 0; i < entries.length && lines.length < maxLines; i++) {
    const entry: VoiceCallTranscriptEntry = entries[i];
    const clean: string = entry.text.trim();
    if (clean.length === 0) continue;
    const speaker: string = entry.role === 'user' ? '我' : name;
    lines.push(clipPreviewText(`${speaker}：${clean}`, maxCharsPerLine));
  }
  return lines;
};

export const formatVoiceCallEntryTime = (iso: string): string => {
  if (iso.trim().length === 0) return '';
  const ms: number = Date.parse(iso);
  if (Number.isNaN(ms)) return '';
  const date: Date = new Date(ms);
  const hh: string = date.getHours() < 10 ? `0${date.getHours()}` : `${date.getHours()}`;
  const mm: string = date.getMinutes() < 10 ? `0${date.getMinutes()}` : `${date.getMinutes()}`;
  const ss: string = date.getSeconds() < 10 ? `0${date.getSeconds()}` : `${date.getSeconds()}`;
  return `${hh}:${mm}:${ss}`;
};

export const buildVoiceCallTranscriptEntriesForCall = (
  messages: UIMessage[],
  callId: string,
): VoiceCallTranscriptEntry[] => {
  const target: string = callId.trim();
  if (target.length === 0) return [];
  const entries: VoiceCallTranscriptEntry[] = [];
  for (let i: number = 0; i < messages.length; i++) {
    const msg: UIMessage = messages[i];
    if (msg.role !== 'user' && msg.role !== 'assistant') continue;
    const meta: VoiceCallMessageMeta | null = readVoiceCallMeta(msg);
    if (meta === null || meta.kind !== 'transcript' || meta.callId !== target) continue;
    const text: string = toText(msg).trim();
    if (text.length === 0) continue;
    entries.push({
      messageId: msg.id,
      role: msg.role === 'user' ? 'user' : 'assistant',
      text: text,
      createdAt: msg.createdAt,
    });
  }
  return entries;
};

interface VoiceCallBucket {
  callId: string;
  entries: VoiceCallTranscriptEntry[];
  summaryMeta: VoiceCallMessageMeta | null;
  summaryIndex: number;
  lastTranscriptIndex: number;
  fallbackEngineMode: VoiceCallEngineMode;
  firstCreatedAt: string;
  lastCreatedAt: string;
}

const estimateDurationFromTimestamps = (startIso: string, endIso: string): number => {
  const startMs: number = Date.parse(startIso);
  const endMs: number = Date.parse(endIso);
  if (Number.isNaN(startMs) || Number.isNaN(endMs) || endMs <= startMs) return 0;
  return Math.floor((endMs - startMs) / 1000);
};

export const projectVoiceCallTimeline = (
  messages: UIMessage[],
  activeCallId: string = '',
  agentDisplayName: string = 'Amber',
): VoiceCallTimelineProjection => {
  const hiddenIndices: Set<number> = new Set<number>();
  const cardsByIndex: Map<number, VoiceCallCardModel> = new Map<number, VoiceCallCardModel>();
  const buckets: Map<string, VoiceCallBucket> = new Map<string, VoiceCallBucket>();
  const order: string[] = [];

  for (let i: number = 0; i < messages.length; i++) {
    const msg: UIMessage = messages[i];
    const meta: VoiceCallMessageMeta | null = readVoiceCallMeta(msg);
    if (meta === null) continue;

    hiddenIndices.add(i);
    let bucket: VoiceCallBucket | undefined = buckets.get(meta.callId);
    if (bucket === undefined) {
      bucket = {
        callId: meta.callId,
        entries: [],
        summaryMeta: null,
        summaryIndex: -1,
        lastTranscriptIndex: -1,
        fallbackEngineMode: meta.engineMode,
        firstCreatedAt: msg.createdAt,
        lastCreatedAt: msg.createdAt,
      };
      buckets.set(meta.callId, bucket);
      order.push(meta.callId);
    }

    if (bucket.firstCreatedAt.length === 0 && msg.createdAt.length > 0) {
      bucket.firstCreatedAt = msg.createdAt;
    }
    if (msg.createdAt.length > 0) {
      bucket.lastCreatedAt = msg.createdAt;
    }

    if (meta.kind === 'summary') {
      bucket.summaryMeta = meta;
      bucket.summaryIndex = i;
    } else if (meta.kind === 'transcript' && (msg.role === 'user' || msg.role === 'assistant')) {
      bucket.lastTranscriptIndex = i;
      const text: string = toText(msg).trim();
      if (text.length > 0) {
        bucket.entries.push({
          messageId: msg.id,
          role: msg.role === 'user' ? 'user' : 'assistant',
          text: text,
          createdAt: msg.createdAt,
        });
      }
    }
  }

  const activeTrimmed: string = activeCallId.trim();
  for (let i: number = 0; i < order.length; i++) {
    const callId: string = order[i];
    if (activeTrimmed.length > 0 && callId === activeTrimmed) continue;
    const bucket: VoiceCallBucket | undefined = buckets.get(callId);
    if (bucket === undefined) continue;
    const anchorIndex: number = bucket.summaryIndex >= 0 ? bucket.summaryIndex : bucket.lastTranscriptIndex;
    if (anchorIndex < 0) continue;

    const summary: VoiceCallMessageMeta | null = bucket.summaryMeta;
    const startedAt: string = summary !== null && summary.startedAt.length > 0
      ? summary.startedAt : bucket.firstCreatedAt;
    const endedAt: string = summary !== null && summary.endedAt.length > 0
      ? summary.endedAt : bucket.lastCreatedAt;
    const durationSeconds: number = summary !== null
      ? summary.durationSeconds : estimateDurationFromTimestamps(startedAt, endedAt);
    const engineMode: VoiceCallEngineMode = summary !== null ? summary.engineMode : bucket.fallbackEngineMode;
    const turnCount: number = computeVoiceCallTurnCount(bucket.entries);
    const previewLines: string[] = buildVoiceCallPreviewLines(bucket.entries, agentDisplayName, 2);
    const recapBullets: string[] = summary !== null ? summary.recapBullets.slice() : [];
    const savedTodosCount: number = summary !== null ? summary.savedTodosCount : 0;
    const savedMemoriesCount: number = summary !== null ? summary.savedMemoriesCount : 0;
    const lastEntry: VoiceCallTranscriptEntry | null = bucket.entries.length > 0
      ? bucket.entries[bucket.entries.length - 1] : null;
    const digestStatus = summary?.digestStatus ?? 'idle';
    const title = digestStatus === 'ready' ? (summary?.title || '通话纪要') : '语音通话';
    const overview = summary?.overview ?? '';
    const actions = summary?.actionItems ?? [];
    const signature: string = digestStatus + '|' + title + '|' + overview + '|' + actions.join('\n') + '|' + `${callId}|${durationSeconds}|${engineMode}|${turnCount}|${bucket.entries.length}|` +
      `${lastEntry !== null ? `${lastEntry.messageId}:${lastEntry.text.length}` : ''}|${previewLines.join('\n')}|` +
      `${recapBullets.join('\n')}|${savedTodosCount}|${savedMemoriesCount}`;

    cardsByIndex.set(anchorIndex, {
      digestStatus: digestStatus,
      title: title,
      overview: overview,
      keyPoints: recapBullets,
      actionItems: actions,
      callId: callId,
      durationSeconds: durationSeconds,
      engineMode: engineMode,
      startedAt: startedAt,
      endedAt: endedAt,
      turnCount: turnCount,
      previewLines: previewLines,
      recapBullets: recapBullets,
      savedTodosCount: savedTodosCount,
      savedMemoriesCount: savedMemoriesCount,
      entries: bucket.entries,
      signature: signature,
    });
  }

  return {
    hiddenIndices: hiddenIndices,
    cardsByIndex: cardsByIndex,
  };
};
