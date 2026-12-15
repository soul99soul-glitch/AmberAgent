// agent_notes — 「动态」Markdown 便签墙（持久化存储 + leave_note 常驻工具 + Markdown 预览解析 + 统一投影）
// 对齐 Android AgentNotesStore.kt / LeaveNoteTool.kt / PersonalNotesWallPanel.kt：
// - 统一汇聚 leave_note、本机 Cron/Heartbeat 产出与云端主动提醒卡片（ProactiveCard）
// - 区分主化身与专职 Bot 署名与头像
// - 卡片预览解析/清洗 Markdown（严禁裸露 **摘要**:、###、[文本](链接) 等原始标记）

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessagePart } from './message.ts';
import type { AgentTool } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import { newId } from './ids.ts';
import { DEFAULT_AGENT_SOUL_NAME } from './agent_soul.ts';
import type { SpecialistBot } from './specialist_bot.ts';
import { DEFAULT_SPECIALIST_BOT_EMOJI } from './specialist_bot.ts';
import {
  NOTES_WALL_INSIGHT_RETENTION_MS,
  NOTES_WALL_MAX_GRID_NOTES,
  RECOGNIZED_PROACTIVE_SOURCE_LABELS,
  isInsightProactiveMeta,
  isNearDuplicateProactiveEvent,
  isProactiveCardExpired,
  isScheduleProactiveMeta,
  type ProactiveDedupCandidate,
  type ProactiveEventMetaLike,
} from './proactive_contract.ts';

export type AgentNoteSourceKind = 'cron' | 'heartbeat' | 'cloud_proactive' | 'bot_note';
export type AgentNoteCategory = 'insight' | 'followup' | 'reminder' | 'discovery';

export const parseAgentNoteCategory = (raw: string | null | undefined): AgentNoteCategory | null => {
  const lower: string = typeof raw === 'string' ? raw.trim().toLowerCase() : '';
  if (lower === 'insight') return 'insight';
  if (lower === 'followup') return 'followup';
  if (lower === 'reminder') return 'reminder';
  if (lower === 'discovery') return 'discovery';
  return null;
};

export const agentNoteCategoryBadge = (category: AgentNoteCategory): string => {
  if (category === 'insight') return '洞察留言';
  if (category === 'followup') return '主动跟进';
  if (category === 'reminder') return '关键提醒';
  return '新发现';
};

export type AgentNotesStoreErrorCode =
  | 'empty_content'
  | 'duplicate_note'
  | 'daily_quota_exceeded'
  | 'storage_error';

export class AgentNotesStoreError extends Error {
  readonly code: AgentNotesStoreErrorCode;
  readonly existingId: string | null;
  readonly reason: string | null;
  readonly limit: number | null;

  constructor(
    code: AgentNotesStoreErrorCode,
    message: string,
    existingId: string | null = null,
    reason: string | null = null,
    limit: number | null = null,
  ) {
    super(message);
    this.name = 'AgentNotesStoreError';
    this.code = code;
    this.existingId = existingId;
    this.reason = reason;
    this.limit = limit;
  }
}

export interface AgentNoteItem {
  id: string;
  authorBotId: string | null;
  authorName: string;
  authorAvatarEmoji: string | null;
  isMainPersona: boolean;
  title: string;
  body: string;
  createdAtMs: number;
  conversationId: string | null;
  pinned: boolean;
  read: boolean;
  archived: boolean;
  sourceKind: AgentNoteSourceKind;
  dedupKey?: string | null;
  category?: AgentNoteCategory | null;
  isUserRequested?: boolean;
}

export interface AgentNotesState {
  notes: AgentNoteItem[];
  pinnedCloudSignalIds: string[];
  readCloudSignalIds: string[];
  archivedCloudSignalIds: string[];
  archivedNoteIds?: string[];
}

export interface AgentNoteAddInput {
  title: string;
  body: string;
  authorName: string;
  authorBotId?: string | null;
  authorAvatarEmoji?: string | null;
  isMainPersona?: boolean;
  conversationId?: string | null;
  sourceKind?: AgentNoteSourceKind;
  pinned?: boolean;
  id?: string | null;
  dedupKey?: string | null;
  category?: AgentNoteCategory | null;
  isUserRequested?: boolean;
}

export interface AgentNotesPersistencePort {
  read(): Promise<string | null>;
  writeAtomic(raw: string): Promise<void>;
}

export interface AgentNotesStoreOptions {
  persistence?: AgentNotesPersistencePort | null;
  clock?: () => number;
  idGenerator?: () => string;
  onChange?: (state: AgentNotesState) => void;
}

export interface NoteAuthorDescriptor {
  botId: string | null;
  name: string;
  avatarEmoji: string | null;
  isMainPersona: boolean;
}

export interface CloudProactiveCardItem {
  signalId: string;
  eventId: string;
  title: string;
  text: string;
  receivedAtMs: number;
  conversationId: string | null;
  feedbackState: string | null;
  checkPrompt?: string | null;
  sourceLabel?: string | null;
  category?: string | null;
  topicKey?: string | null;
  expiresAtMs?: number | null;
  seq?: number | null;
}

export const LEAVE_NOTE_TOOL_NAME: string = 'leave_note';
export const NOTE_MAX_TITLE_LENGTH: number = 120;
export const NOTE_MAX_BODY_LENGTH: number = 4000;
export const NOTE_MAX_AUTHOR_LENGTH: number = 48;
export const NOTE_MAX_DEDUP_KEY_LENGTH: number = 128;
export const NOTE_MAX_STORED_NOTES: number = 240;
export const NOTE_MAX_TRACKED_CLOUD_IDS: number = 500;
export const NOTE_DEDUP_WINDOW_MS: number = NOTES_WALL_INSIGHT_RETENTION_MS;
export const NOTE_MAX_AUTO_NOTES_PER_DAY: number = 3;
export const NOTE_TITLE_SIMILARITY_THRESHOLD: number = 0.72;

const parseSourceKind = (raw: string): AgentNoteSourceKind => {
  const lower: string = raw.trim().toLowerCase();
  if (lower === 'cron') return 'cron';
  if (lower === 'heartbeat') return 'heartbeat';
  if (lower === 'cloud_proactive') return 'cloud_proactive';
  return 'bot_note';
};

export const sanitizeNoteSingleLine = (raw: string, maxLength: number): string => {
  const collapsed: string = raw.trim().replace(/\s+/g, ' ');
  if (collapsed.length <= maxLength) return collapsed;
  return `${collapsed.substring(0, Math.max(1, maxLength - 1)).trimEnd()}…`;
};

export const sanitizeNoteMultiLine = (raw: string, maxLength: number): string => {
  const trimmed: string = raw.replace(/^(?:[ \t]*(?:\r\n|\n|\r))+/, '').trimEnd();
  if (trimmed.length <= maxLength) return trimmed;
  return `${trimmed.substring(0, Math.max(1, maxLength - 1)).trimEnd()}…`;
};

export const deriveNoteTitleFromBody = (body: string): string => {
  const lines: string[] = body.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
  for (const line of lines) {
    const stripped: string = stripNoteMarkdownSyntax(sanitizeNoteBody(line));
    if (stripped.length > 0) {
      return sanitizeNoteSingleLine(stripped, 32);
    }
  }
  return '';
};

const capCloudIds = (values: string[]): string[] => {
  const seen: Set<string> = new Set<string>();
  const out: string[] = [];
  for (const v of values) {
    const clean: string = v.trim();
    if (clean.length === 0 || seen.has(clean)) continue;
    seen.add(clean);
    out.push(clean);
  }
  if (out.length <= NOTE_MAX_TRACKED_CLOUD_IDS) return out;
  return out.slice(out.length - NOTE_MAX_TRACKED_CLOUD_IDS);
};

const cloneNoteItem = (item: AgentNoteItem): AgentNoteItem => ({
  id: item.id,
  authorBotId: item.authorBotId,
  authorName: item.authorName,
  authorAvatarEmoji: item.authorAvatarEmoji,
  isMainPersona: item.isMainPersona,
  title: item.title,
  body: item.body,
  createdAtMs: item.createdAtMs,
  conversationId: item.conversationId,
  pinned: item.pinned,
  read: item.read,
  archived: item.archived,
  sourceKind: item.sourceKind,
  dedupKey: item.dedupKey ?? null,
  category: item.category ?? null,
  isUserRequested: item.isUserRequested === true,
});

export const emptyAgentNotesState = (): AgentNotesState => ({
  notes: [],
  pinnedCloudSignalIds: [],
  readCloudSignalIds: [],
  archivedCloudSignalIds: [],
  archivedNoteIds: [],
});

const cloneNotesState = (state: AgentNotesState): AgentNotesState => ({
  notes: state.notes.map((n: AgentNoteItem): AgentNoteItem => cloneNoteItem(n)),
  pinnedCloudSignalIds: state.pinnedCloudSignalIds.slice(),
  readCloudSignalIds: state.readCloudSignalIds.slice(),
  archivedCloudSignalIds: state.archivedCloudSignalIds.slice(),
  archivedNoteIds: (state.archivedNoteIds ?? []).slice(),
});

const readStr = (obj: JsonObject, key: string): string => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'string' ? v : '';
};

const readNullableStr = (obj: JsonObject, key: string): string | null => {
  const v: JsonValue | undefined = obj[key];
  if (typeof v !== 'string') return null;
  const trimmed: string = v.trim();
  return trimmed.length > 0 ? trimmed : null;
};

const readBool = (obj: JsonObject, key: string, fallback: boolean): boolean => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'boolean' ? v : fallback;
};

const readNum = (obj: JsonObject, key: string, fallback: number = 0): number => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.floor(v) : fallback;
};

const readStrArr = (obj: JsonObject, key: string): string[] => {
  const v: JsonValue | undefined = obj[key];
  if (!Array.isArray(v)) return [];
  const out: string[] = [];
  for (const el of v) {
    if (typeof el === 'string' && el.trim().length > 0) out.push(el.trim());
  }
  return out;
};

const noteItemToJson = (item: AgentNoteItem): JsonObject => {
  const out: JsonObject = {
    id: item.id,
    authorBotId: item.authorBotId,
    authorName: item.authorName,
    authorAvatarEmoji: item.authorAvatarEmoji,
    isMainPersona: item.isMainPersona,
    title: item.title,
    body: item.body,
    createdAtMs: item.createdAtMs,
    conversationId: item.conversationId,
    pinned: item.pinned,
    read: item.read,
    archived: item.archived,
    sourceKind: item.sourceKind,
  };
  if (typeof item.dedupKey === 'string' && item.dedupKey.trim().length > 0) {
    out['dedupKey'] = item.dedupKey.trim();
  }
  if (item.category !== null && item.category !== undefined) {
    out['category'] = item.category;
  }
  if (item.isUserRequested === true) {
    out['isUserRequested'] = true;
  }
  return out;
};

export const serializeAgentNotesEnvelope = (state: AgentNotesState): string => {
  const payload: JsonObject = {
    version: 1,
    notes: state.notes.map((n: AgentNoteItem): JsonObject => noteItemToJson(n)),
    pinnedCloudSignalIds: state.pinnedCloudSignalIds,
    readCloudSignalIds: state.readCloudSignalIds,
    archivedCloudSignalIds: state.archivedCloudSignalIds,
    archivedNoteIds: state.archivedNoteIds ?? [],
  };
  return JSON.stringify(payload);
};

export const parseAgentNotesEnvelope = (raw: string | null): AgentNotesState => {
  if (raw === null) return emptyAgentNotesState();
  try {
    const parsed: JsonValue = JSON.parse(raw) as JsonValue;
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      throw new Error('invalid_root');
    }
    const root: JsonObject = parsed as JsonObject;
    const rawNotes: JsonValue | undefined = root['notes'];
    if (!Array.isArray(rawNotes)) {
      throw new Error('invalid_notes');
    }
    const seenIds: Set<string> = new Set<string>();
    const notes: AgentNoteItem[] = [];
    for (const el of rawNotes) {
      if (typeof el !== 'object' || el === null || Array.isArray(el)) continue;
      const obj: JsonObject = el as JsonObject;
      const id: string = readStr(obj, 'id').trim();
      const body: string = sanitizeNoteMultiLine(readStr(obj, 'body'), NOTE_MAX_BODY_LENGTH);
      if (id.length === 0 || body.length === 0 || seenIds.has(id)) continue;
      seenIds.add(id);
      const titleRaw: string = sanitizeNoteTitle(readStr(obj, 'title'));
      const authorRaw: string = sanitizeNoteSingleLine(readStr(obj, 'authorName'), NOTE_MAX_AUTHOR_LENGTH);
      const dedupRaw: string | null = readNullableStr(obj, 'dedupKey');
      notes.push({
        id,
        authorBotId: readNullableStr(obj, 'authorBotId'),
        authorName: authorRaw.length > 0 ? authorRaw : DEFAULT_AGENT_SOUL_NAME,
        authorAvatarEmoji: readNullableStr(obj, 'authorAvatarEmoji'),
        isMainPersona: readBool(obj, 'isMainPersona', true),
        title: titleRaw.length > 0 ? titleRaw : deriveNoteTitleFromBody(body),
        body,
        createdAtMs: Math.max(0, readNum(obj, 'createdAtMs', 0)),
        conversationId: readNullableStr(obj, 'conversationId'),
        pinned: readBool(obj, 'pinned', false),
        read: readBool(obj, 'read', false),
        archived: readBool(obj, 'archived', false),
        sourceKind: parseSourceKind(readStr(obj, 'sourceKind')),
        dedupKey: dedupRaw !== null ? sanitizeNoteSingleLine(dedupRaw, NOTE_MAX_DEDUP_KEY_LENGTH) : null,
        category: parseAgentNoteCategory(readNullableStr(obj, 'category')),
        isUserRequested: readBool(obj, 'isUserRequested', false),
      });
      if (notes.length >= NOTE_MAX_STORED_NOTES) break;
    }
    return {
      notes,
      pinnedCloudSignalIds: capCloudIds(readStrArr(root, 'pinnedCloudSignalIds')),
      readCloudSignalIds: capCloudIds(readStrArr(root, 'readCloudSignalIds')),
      archivedCloudSignalIds: capCloudIds(readStrArr(root, 'archivedCloudSignalIds')),
      archivedNoteIds: capCloudIds(readStrArr(root, 'archivedNoteIds')),
    };
  } catch {
    throw new Error('无法读取动态便签数据，已保留原文件');
  }
};

// ===== 便签标题相似度与 72h 去重护栏（对齐 iOS AgentNotesStore.swift）=====

const BOILERPLATE_TITLE_PREFIXES: ReadonlyArray<string> = [
  '会前准备：', '会前准备:', '会议准备：', '会议准备:',
  '主动提醒：', '主动提醒:', '提醒：', '提醒:',
];

const isCjkCharCode = (code: number): boolean =>
  (code >= 0x4E00 && code <= 0x9FFF)
  || (code >= 0x3400 && code <= 0x4DBF)
  || (code >= 0x3040 && code <= 0x30FF)
  || (code >= 0xAC00 && code <= 0xD7AF);

const isAsciiAlphaNumCode = (code: number): boolean =>
  (code >= 0x30 && code <= 0x39)
  || (code >= 0x61 && code <= 0x7A)
  || (code >= 0x41 && code <= 0x5A);

export const normalizedNoteTitleForDedup = (raw: string): string => {
  let text: string = stripNoteMarkdownSyntax(raw).toLowerCase().trim();
  for (let i: number = 0; i < BOILERPLATE_TITLE_PREFIXES.length; i++) {
    const prefix: string = BOILERPLATE_TITLE_PREFIXES[i];
    if (text.startsWith(prefix)) {
      text = text.substring(prefix.length).trimStart();
      break;
    }
  }
  let out: string = '';
  for (let i: number = 0; i < text.length; i++) {
    const code: number = text.charCodeAt(i);
    if (isCjkCharCode(code) || isAsciiAlphaNumCode(code)) {
      out += text.charAt(i);
    }
  }
  return out;
};

const noteSimilarityTokens = (normalized: string): Set<string> => {
  const tokens: Set<string> = new Set<string>();
  let asciiBuf: string = '';
  let cjkBuf: string = '';

  const flushAscii = (): void => {
    if (asciiBuf.length >= 2) tokens.add(asciiBuf);
    asciiBuf = '';
  };
  const flushCjk = (): void => {
    if (cjkBuf.length === 1) {
      tokens.add(cjkBuf);
    } else if (cjkBuf.length >= 2) {
      for (let i: number = 0; i < cjkBuf.length - 1; i++) {
        tokens.add(cjkBuf.substring(i, i + 2));
      }
    }
    cjkBuf = '';
  };

  for (let i: number = 0; i < normalized.length; i++) {
    const code: number = normalized.charCodeAt(i);
    const ch: string = normalized.charAt(i);
    if (isCjkCharCode(code)) {
      flushAscii();
      cjkBuf += ch;
    } else if (isAsciiAlphaNumCode(code)) {
      flushCjk();
      asciiBuf += ch;
    } else {
      flushAscii();
      flushCjk();
    }
  }
  flushAscii();
  flushCjk();
  return tokens;
};

export const noteTitleSimilarity = (lhs: string, rhs: string): number => {
  const a: string = normalizedNoteTitleForDedup(lhs);
  const b: string = normalizedNoteTitleForDedup(rhs);
  if (a.length === 0 || b.length === 0) return 0;
  if (a === b) return 1.0;
  const shorterLen: number = Math.min(a.length, b.length);
  if (shorterLen >= 4 && (a.includes(b) || b.includes(a))) return 0.90;
  const tokensA: Set<string> = noteSimilarityTokens(a);
  const tokensB: Set<string> = noteSimilarityTokens(b);
  if (tokensA.size === 0 || tokensB.size === 0) return 0;
  let intersection: number = 0;
  tokensA.forEach((tok: string): void => {
    if (tokensB.has(tok)) intersection++;
  });
  return (2.0 * intersection) / (tokensA.size + tokensB.size);
};

export const isSimilarNoteTitle = (lhs: string, rhs: string): boolean =>
  noteTitleSimilarity(lhs, rhs) >= NOTE_TITLE_SIMILARITY_THRESHOLD;

const isWithinDedupWindow = (createdAtMs: number, nowMs: number, windowMs: number): boolean => {
  const delta: number = nowMs - createdAtMs;
  return delta >= 0 && delta < windowMs;
};

const isSameLocalCalendarDay = (aMs: number, bMs: number): boolean => {
  const da: Date = new Date(aMs);
  const db: Date = new Date(bMs);
  return da.getFullYear() === db.getFullYear()
    && da.getMonth() === db.getMonth()
    && da.getDate() === db.getDate();
};

class NotesStoreMutex {
  private tail: Promise<void> = Promise.resolve();

  withLock<T>(block: () => Promise<T>): Promise<T> {
    const run: Promise<T> = this.tail.then(block);
    this.tail = run.then((): void => undefined, (): void => undefined);
    return run;
  }
}

export class AgentNotesStore {
  private readonly persistence: AgentNotesPersistencePort | null;
  private readonly clock: () => number;
  private readonly idGenerator: () => string;
  private readonly mutex: NotesStoreMutex = new NotesStoreMutex();
  private readonly listeners: Set<(state: AgentNotesState) => void> = new Set();

  private stateValue: AgentNotesState = emptyAgentNotesState();
  private loaded: boolean = false;
  private loadPromise: Promise<AgentNotesState> | null = null;

  constructor(options: AgentNotesStoreOptions = {}) {
    this.persistence = options.persistence ?? null;
    this.clock = options.clock ?? ((): number => Date.now());
    this.idGenerator = options.idGenerator ?? ((): string => newId());
    if (options.onChange !== undefined) {
      this.listeners.add(options.onChange);
    }
  }

  subscribe(listener: (state: AgentNotesState) => void): () => void {
    this.listeners.add(listener);
    return (): void => {
      this.listeners.delete(listener);
    };
  }

  private emit(): void {
    const snap: AgentNotesState = this.snapshot();
    this.listeners.forEach((listener: (state: AgentNotesState) => void): void => {
      try {
        listener(snap);
      } catch {
        // Isolate subscriber errors
      }
    });
  }

  async ensureLoaded(): Promise<AgentNotesState> {
    if (this.loaded) return this.snapshot();
    if (this.loadPromise !== null) return this.loadPromise;
    this.loadPromise = this.mutex.withLock(async (): Promise<AgentNotesState> => {
      if (this.loaded) return this.snapshot();
      if (this.persistence !== null) {
        const raw: string | null = await this.persistence.read();
        this.stateValue = parseAgentNotesEnvelope(raw);
      }
      this.loaded = true;
      this.emit();
      return this.snapshot();
    }).finally((): void => {
      this.loadPromise = null;
    });
    return this.loadPromise;
  }

  snapshot(): AgentNotesState {
    return cloneNotesState(this.stateValue);
  }

  listActive(): AgentNoteItem[] {
    return this.stateValue.notes
      .filter((n: AgentNoteItem): boolean => !n.archived)
      .map((n: AgentNoteItem): AgentNoteItem => cloneNoteItem(n))
      .sort((a: AgentNoteItem, b: AgentNoteItem): number => {
        if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
        return b.createdAtMs - a.createdAtMs;
      });
  }

  unreadCount(): number {
    let count: number = 0;
    for (const n of this.stateValue.notes) {
      if (!n.archived && !n.read) count++;
    }
    return count;
  }

  findById(id?: string | null): AgentNoteItem | null {
    const clean: string = typeof id === 'string' ? id.trim() : '';
    if (clean.length === 0) return null;
    const found: AgentNoteItem | undefined = this.stateValue.notes.find(
      (n: AgentNoteItem): boolean => n.id === clean,
    );
    return found !== undefined ? cloneNoteItem(found) : null;
  }

  async add(input: AgentNoteAddInput): Promise<AgentNoteItem> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<AgentNoteItem> => {
      const cleanBody: string = sanitizeNoteMultiLine(input.body, NOTE_MAX_BODY_LENGTH);
      const rawTitle: string = sanitizeNoteTitle(input.title);
      const cleanTitle: string = rawTitle.length > 0 ? rawTitle : deriveNoteTitleFromBody(cleanBody);
      if (cleanTitle.length === 0 || cleanBody.length === 0) {
        throw new AgentNotesStoreError('empty_content', '便签标题与内容不能为空');
      }
      const explicitId: string | null = typeof input.id === 'string' && input.id.trim().length > 0
        ? input.id.trim()
        : null;
      if (explicitId !== null) {
        const existing: AgentNoteItem | undefined = this.stateValue.notes.find(
          (n: AgentNoteItem): boolean => n.id === explicitId,
        );
        if (existing !== undefined) return cloneNoteItem(existing);
      }
      const cleanAuthor: string = sanitizeNoteSingleLine(input.authorName, NOTE_MAX_AUTHOR_LENGTH) || DEFAULT_AGENT_SOUL_NAME;
      const emojiChars: string[] = typeof input.authorAvatarEmoji === 'string' && input.authorAvatarEmoji.trim().length > 0
        ? Array.from(input.authorAvatarEmoji.trim())
        : [];
      const cleanEmoji: string | null = emojiChars.length > 0 ? emojiChars.slice(0, 8).join('') : null;
      const cleanBotId: string | null = typeof input.authorBotId === 'string' && input.authorBotId.trim().length > 0
        ? input.authorBotId.trim()
        : null;
      const cleanConvId: string | null = typeof input.conversationId === 'string' && input.conversationId.trim().length > 0
        ? input.conversationId.trim()
        : null;
      const cleanDedupKey: string | null = typeof input.dedupKey === 'string' && input.dedupKey.trim().length > 0
        ? sanitizeNoteSingleLine(input.dedupKey, NOTE_MAX_DEDUP_KEY_LENGTH)
        : null;
      const category: AgentNoteCategory | null = input.category ?? null;
      const isUserRequested: boolean = input.isUserRequested === true;
      const sourceKind: AgentNoteSourceKind = input.sourceKind ?? 'bot_note';
      const now: number = this.clock();

      // Never resurrect an explicitly archived note ID on retry
      const archivedIds: string[] = this.stateValue.archivedNoteIds ?? [];
      if (explicitId !== null && archivedIds.indexOf(explicitId) >= 0) {
        return {
          id: explicitId,
          authorBotId: cleanBotId,
          authorName: cleanAuthor,
          authorAvatarEmoji: cleanEmoji,
          isMainPersona: input.isMainPersona !== false,
          title: cleanTitle,
          body: cleanBody,
          createdAtMs: now,
          conversationId: cleanConvId,
          pinned: false,
          read: true,
          archived: true,
          sourceKind,
          dedupKey: cleanDedupKey,
          category,
          isUserRequested,
        };
      }

      // Guardrail 1: Explicit dedupKey deduplication within 72h rolling window (including archived notes).
      if (cleanDedupKey !== null) {
        const dupByKey: AgentNoteItem | undefined = this.stateValue.notes.find(
          (note: AgentNoteItem): boolean =>
            note.dedupKey === cleanDedupKey
            && isWithinDedupWindow(note.createdAtMs, now, NOTE_DEDUP_WINDOW_MS),
        );
        if (dupByKey !== undefined) {
          throw new AgentNotesStoreError(
            'duplicate_note',
            '72 小时内已存在相同或高度相似的便签，已自动去重跳过',
            dupByKey.id,
            'dedup_key',
          );
        }
      }

      // Guardrail 2: Normalized title & event similarity deduplication within 72h for automated notes.
      if (!isUserRequested && explicitId === null) {
        const candidateDedup: ProactiveDedupCandidate = {
          title: cleanTitle,
          body: cleanBody,
          dedupKey: cleanDedupKey,
          category,
          isSchedule: category === 'reminder',
        };
        const dupBySimilarity: AgentNoteItem | undefined = this.stateValue.notes.find(
          (note: AgentNoteItem): boolean => {
            if (!isWithinDedupWindow(note.createdAtMs, now, NOTE_DEDUP_WINDOW_MS)) return false;
            if (isSimilarNoteTitle(cleanTitle, note.title)) return true;
            return isNearDuplicateProactiveEvent(
              {
                title: note.title,
                body: note.body,
                dedupKey: note.dedupKey ?? null,
                category: note.category ?? null,
                isSchedule: note.category === 'reminder',
              },
              candidateDedup,
            );
          },
        );
        if (dupBySimilarity !== undefined) {
          throw new AgentNotesStoreError(
            'duplicate_note',
            '72 小时内已存在相同或高度相似的便签，已自动去重跳过',
            dupBySimilarity.id,
            'similar_title',
          );
        }
      }

      // Guardrail 3: Daily auto-note quota (<= 3/day, user-requested & explicit-ID writes exempt).
      const countsTowardAutoQuota: boolean = explicitId === null
        && !isUserRequested
        && (sourceKind === 'bot_note' || sourceKind === 'heartbeat');
      if (countsTowardAutoQuota) {
        let autoCountToday: number = 0;
        for (const note of this.stateValue.notes) {
          if (note.isUserRequested !== true
            && (note.sourceKind === 'bot_note' || note.sourceKind === 'heartbeat')
            && isSameLocalCalendarDay(note.createdAtMs, now)) {
            autoCountToday++;
          }
        }
        if (autoCountToday >= NOTE_MAX_AUTO_NOTES_PER_DAY) {
          throw new AgentNotesStoreError(
            'daily_quota_exceeded',
            `今日自动留言已达上限（${NOTE_MAX_AUTO_NOTES_PER_DAY} 条/天），为避免打扰已跳过`,
            null,
            'daily_quota',
            NOTE_MAX_AUTO_NOTES_PER_DAY,
          );
        }
      }

      const item: AgentNoteItem = {
        id: explicitId ?? this.idGenerator(),
        authorBotId: cleanBotId,
        authorName: cleanAuthor,
        authorAvatarEmoji: cleanEmoji,
        isMainPersona: input.isMainPersona !== false,
        title: cleanTitle,
        body: cleanBody,
        createdAtMs: now,
        conversationId: cleanConvId,
        pinned: input.pinned === true,
        read: false,
        archived: false,
        sourceKind,
        dedupKey: cleanDedupKey,
        category,
        isUserRequested,
      };
      const nextNotes: AgentNoteItem[] = [item].concat(this.stateValue.notes).slice(0, NOTE_MAX_STORED_NOTES);
      await this.commitLocked({
        notes: nextNotes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
        archivedNoteIds: archivedIds,
      });
      return cloneNoteItem(item);
    });
  }

  async markRead(id: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const idx: number = this.stateValue.notes.findIndex((n: AgentNoteItem): boolean => n.id === id);
      if (idx < 0) return false;
      const existing: AgentNoteItem = this.stateValue.notes[idx];
      if (existing.read) return false;
      const nextNotes: AgentNoteItem[] = this.stateValue.notes.slice();
      const updated: AgentNoteItem = cloneNoteItem(existing);
      updated.read = true;
      nextNotes[idx] = updated;
      await this.commitLocked({
        notes: nextNotes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
      });
      return true;
    });
  }

  async togglePinned(id: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const idx: number = this.stateValue.notes.findIndex((n: AgentNoteItem): boolean => n.id === id);
      if (idx < 0) return false;
      const existing: AgentNoteItem = this.stateValue.notes[idx];
      if (existing.archived) return false;
      const nextPinned: boolean = !existing.pinned;
      const nextNotes: AgentNoteItem[] = this.stateValue.notes.slice();
      const updated: AgentNoteItem = cloneNoteItem(existing);
      updated.pinned = nextPinned;
      nextNotes[idx] = updated;
      await this.commitLocked({
        notes: nextNotes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
      });
      return nextPinned;
    });
  }

  async archive(id: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const idx: number = this.stateValue.notes.findIndex((n: AgentNoteItem): boolean => n.id === id);
      if (idx < 0) return false;
      const existing: AgentNoteItem = this.stateValue.notes[idx];
      if (existing.archived) return false;
      const nextNotes: AgentNoteItem[] = this.stateValue.notes.slice();
      const updated: AgentNoteItem = cloneNoteItem(existing);
      updated.archived = true;
      updated.read = true;
      updated.pinned = false;
      nextNotes[idx] = updated;
      const nextArchivedIds: string[] = capCloudIds((this.stateValue.archivedNoteIds ?? []).concat([id]));
      await this.commitLocked({
        notes: nextNotes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
        archivedNoteIds: nextArchivedIds,
      });
      return true;
    });
  }

  async deleteNote(id: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const idx: number = this.stateValue.notes.findIndex((n: AgentNoteItem): boolean => n.id === id);
      if (idx < 0) return false;
      const nextNotes: AgentNoteItem[] = this.stateValue.notes.filter(
        (n: AgentNoteItem): boolean => n.id !== id,
      );
      const nextArchivedIds: string[] = capCloudIds((this.stateValue.archivedNoteIds ?? []).concat([id]));
      await this.commitLocked({
        notes: nextNotes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
        archivedNoteIds: nextArchivedIds,
      });
      return true;
    });
  }

  async markCloudCardRead(signalId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const key: string = signalId.trim();
      if (key.length === 0) return false;
      if (this.stateValue.readCloudSignalIds.indexOf(key) >= 0) return false;
      await this.commitLocked({
        notes: this.stateValue.notes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: capCloudIds(this.stateValue.readCloudSignalIds.concat([key])),
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
      });
      return true;
    });
  }

  async toggleCloudCardPinned(signalId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const key: string = signalId.trim();
      if (key.length === 0) return false;
      if (this.stateValue.archivedCloudSignalIds.indexOf(key) >= 0) return false;
      const exists: boolean = this.stateValue.pinnedCloudSignalIds.indexOf(key) >= 0;
      const nextPinned: string[] = exists
        ? this.stateValue.pinnedCloudSignalIds.filter((v: string): boolean => v !== key)
        : capCloudIds(this.stateValue.pinnedCloudSignalIds.concat([key]));
      await this.commitLocked({
        notes: this.stateValue.notes,
        pinnedCloudSignalIds: nextPinned,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
      });
      return !exists;
    });
  }

  async archiveCloudCard(signalId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const key: string = signalId.trim();
      if (key.length === 0) return false;
      if (this.stateValue.archivedCloudSignalIds.indexOf(key) >= 0) return false;
      await this.commitLocked({
        notes: this.stateValue.notes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds.filter((v: string): boolean => v !== key),
        readCloudSignalIds: capCloudIds(this.stateValue.readCloudSignalIds.concat([key])),
        archivedCloudSignalIds: capCloudIds(this.stateValue.archivedCloudSignalIds.concat([key])),
      });
      return true;
    });
  }

  private async commitLocked(next: AgentNotesState): Promise<void> {
    const normalized: AgentNotesState = {
      notes: next.notes,
      pinnedCloudSignalIds: next.pinnedCloudSignalIds,
      readCloudSignalIds: next.readCloudSignalIds,
      archivedCloudSignalIds: next.archivedCloudSignalIds,
      archivedNoteIds: next.archivedNoteIds !== undefined
        ? next.archivedNoteIds
        : (this.stateValue.archivedNoteIds ?? []),
    };
    if (this.persistence !== null) {
      await this.persistence.writeAtomic(serializeAgentNotesEnvelope(normalized));
    }
    this.stateValue = normalized;
    this.emit();
  }
}

// ===== 常驻免审批工具：leave_note =====

export interface LeaveNoteToolDeps {
  notesStore: AgentNotesStore;
  conversationId?: string | null;
  authorDescriptorProvider?: () => NoteAuthorDescriptor;
}

const noteTextResult = (payload: JsonObject): UIMessagePart[] => [
  { type: 'text', text: JSON.stringify(payload), metadata: null },
];

export const createLeaveNoteTool = (deps: LeaveNoteToolDeps): AgentTool => {
  const convId: string | null = typeof deps.conversationId === 'string' && deps.conversationId.trim().length > 0
    ? deps.conversationId.trim()
    : null;
  const authorProvider: () => NoteAuthorDescriptor = deps.authorDescriptorProvider ?? ((): NoteAuthorDescriptor => ({
    botId: null,
    name: DEFAULT_AGENT_SOUL_NAME,
    avatarEmoji: null,
    isMainPersona: true,
  }));

  return makeAgentTool({
    name: LEAVE_NOTE_TOOL_NAME,
    description: 'Leave a concise, high-value, human-readable note on the user\'s Notes wall (动态) only when you have a genuine insight, meaningful discovery, or timely follow-up. Never use for repetitive routine meeting prep or template filler.',
    parameters: (): ReturnType<typeof makeInputSchemaObj> => makeInputSchemaObj({
      title: {
        type: 'string',
        description: 'Short, natural human-readable headline for the note (ideally <= 18 chars, e.g. 明晚体检前需禁食, 本周餐饮预算超支).',
      },
      body: {
        type: 'string',
        description: 'Concise, warm, plain-language or Markdown note content leading directly with the key insight or takeaway. Never use generic templates, raw logs, JSON, or UUIDs.',
      },
      dedup_key: {
        type: 'string',
        description: 'Optional stable deduplication key (e.g. event:<id>, todo:<id>, topic:<slug>) to prevent posting duplicate notes on the same topic within 72 hours.',
      },
      category: {
        type: 'string',
        enum: ['insight', 'followup', 'reminder', 'discovery'],
        description: 'Optional note category: insight (cross-source connection), followup (open-loop check-in), reminder (timely key prep/reminder), or discovery (meaningful new finding).',
      },
      user_requested: {
        type: 'boolean',
        description: 'Optional. Set true only when the user explicitly asked to leave this note right now; bypasses the daily automatic note cap. Defaults to false.',
      },
    }, ['title', 'body']),
    needsApproval: false,
    allowsAutoApproval: true,
    systemPrompt: (): string => [
      'Notes wall (`leave_note`):',
      '- Only post a note when there is genuine new information value: a cross-source insight (`category="insight"`), an important open-loop follow-up (`category="followup"`), a key timely reminder (`category="reminder"`), or a concrete new discovery (`category="discovery"`).',
      '- STRICTLY FORBIDDEN: repetitive meeting prep notes for routine/recurring meetings, zero-delta status broadcasts, or generic boilerplate/template phrasing.',
      '- When tracking a recurring topic, event, or todo, pass a stable `dedup_key` (e.g. `event:<id>`, `todo:<id>`, `topic:<slug>`) so the same subject is never spammed within 72 hours.',
      '- Prefer silence over low-value filler; keep the tone natural, warm, and concise (short headline, direct takeaway first, no raw logs or internal IDs).',
    ].join('\n'),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject | null = typeof input === 'object' && input !== null && !Array.isArray(input)
        ? (input as JsonObject)
        : null;
      const title: string = obj !== null ? readStr(obj, 'title').trim() : '';
      const body: string = obj !== null ? readStr(obj, 'body') : '';
      if (title.length === 0 || body.trim().length === 0) {
        return noteTextResult({
          ok: false,
          error: 'invalid_arguments',
          message: '留便签需要提供非空的 title 和 body。',
        });
      }
      const dedupKey: string | null = obj !== null
        ? (readNullableStr(obj, 'dedup_key') ?? readNullableStr(obj, 'dedupKey'))
        : null;
      const rawCategory: string = obj !== null ? readStr(obj, 'category').trim() : '';
      let category: AgentNoteCategory | null = null;
      if (rawCategory.length > 0) {
        const parsedCat: AgentNoteCategory | null = parseAgentNoteCategory(rawCategory);
        if (parsedCat === null) {
          return noteTextResult({
            ok: false,
            error: 'invalid_category',
            message: 'category 仅支持 insight、followup、reminder 或 discovery。',
          });
        }
        category = parsedCat;
      }
      let isUserRequested: boolean = false;
      if (obj !== null) {
        const rawReq: JsonValue | undefined = obj['user_requested'] !== undefined ? obj['user_requested'] : obj['userRequested'];
        if (typeof rawReq === 'boolean') isUserRequested = rawReq;
        else if (typeof rawReq === 'string') isUserRequested = rawReq.trim().toLowerCase() === 'true';
      }
      const author: NoteAuthorDescriptor = authorProvider();
      try {
        const created: AgentNoteItem = await deps.notesStore.add({
          title,
          body,
          authorBotId: author.botId,
          authorName: author.name,
          authorAvatarEmoji: author.avatarEmoji,
          isMainPersona: author.isMainPersona,
          conversationId: convId,
          sourceKind: 'bot_note',
          dedupKey,
          category,
          isUserRequested,
        });
        const notePayload: JsonObject = {
          id: created.id,
          title: created.title,
          body: created.body,
          author_name: created.authorName,
          is_main_persona: created.isMainPersona,
          created_at_ms: created.createdAtMs,
        };
        if (created.dedupKey !== null && created.dedupKey !== undefined && created.dedupKey.length > 0) {
          notePayload['dedup_key'] = created.dedupKey;
        }
        if (created.category !== null && created.category !== undefined) {
          notePayload['category'] = created.category;
        }
        return noteTextResult({
          ok: true,
          status: 'posted',
          note: notePayload,
        });
      } catch (err) {
        if (err instanceof AgentNotesStoreError) {
          if (err.code === 'duplicate_note') {
            return noteTextResult({
              ok: false,
              status: 'skipped_duplicate',
              error: 'duplicate_note',
              reason: err.reason ?? 'duplicate',
              existing_note_id: err.existingId ?? '',
              message: '72 小时内已有相同或高度相似的便签，已自动去重跳过。',
            });
          }
          if (err.code === 'daily_quota_exceeded') {
            return noteTextResult({
              ok: false,
              status: 'quota_exceeded',
              error: 'daily_quota_exceeded',
              limit: err.limit ?? NOTE_MAX_AUTO_NOTES_PER_DAY,
              message: `今日自动主动留言已达上限（${err.limit ?? NOTE_MAX_AUTO_NOTES_PER_DAY} 条/天），为避免打扰本次已跳过。`,
            });
          }
        }
        const msg: string = err instanceof Error ? err.message : '保存便签失败。';
        return noteTextResult({ ok: false, error: 'storage_error', message: msg });
      }
    },
  });
};

// ===== Markdown 预览解析与清洗（零裸露 **、###、`、[label](url)）=====

export type NotePreviewSpanKind = 'text' | 'bold' | 'italic' | 'bold_italic' | 'strike' | 'code';

export interface NotePreviewInlineSpan {
  kind: NotePreviewSpanKind;
  text: string;
}

export interface NotePreviewLine {
  spans: NotePreviewInlineSpan[];
}

const NOTE_UUID_INLINE_RE: RegExp = /[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/g;
const NOTE_FENCE_LINE_RE: RegExp = /^\s*(```|~~~).*$/;
const NOTE_HORIZONTAL_RULE_RE: RegExp = /^\s*([-*_])\s*(?:\1\s*){2,}$/;
const NOTE_HEADING_PREFIX_RE: RegExp = /^\s*#{1,6}\s+/;
const NOTE_HEADING_SUFFIX_RE: RegExp = /\s+#+\s*$/;
const NOTE_BLOCKQUOTE_PREFIX_RE: RegExp = /^\s*(?:>\s?)+/;
const NOTE_TASK_LIST_PREFIX_RE: RegExp = /^\s*[-*+]\s+\[([ xX])]\s+/;
const NOTE_BULLET_LIST_PREFIX_RE: RegExp = /^\s*[-*+]\s+/;
const NOTE_ESCAPABLE_CHARS: string = '\\*`_[]()~#>';

export const sanitizeNoteBody = (raw: string): string =>
  raw.replace(NOTE_UUID_INLINE_RE, '').replace(/[ \t]{2,}/g, ' ').trim();

const isWhitespaceChar = (ch: string): boolean => ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r';

const isWordChar = (ch: string): boolean => /[A-Za-z0-9]/.test(ch);

const isUnderscoreBoundaryStart = (text: string, index: number): boolean =>
  index === 0 || !isWordChar(text.charAt(index - 1));

const isUnderscoreBoundaryEnd = (text: string, endExclusive: number): boolean =>
  endExclusive >= text.length || !isWordChar(text.charAt(endExclusive));

const findClosingDelimiter = (
  text: string,
  delim: string,
  startIndex: number,
  checkUnderscoreBoundary: boolean,
): number => {
  let cursor: number = startIndex;
  while (cursor < text.length) {
    const candidate: number = text.indexOf(delim, cursor);
    if (candidate < 0) return -1;
    const precededByEscape: boolean = candidate > 0 && text.charAt(candidate - 1) === '\\';
    const precededBySpace: boolean = candidate > startIndex && isWhitespaceChar(text.charAt(candidate - 1));
    const boundaryOk: boolean = !checkUnderscoreBoundary || isUnderscoreBoundaryEnd(text, candidate + delim.length);
    if (!precededByEscape && !precededBySpace && boundaryOk) return candidate;
    cursor = candidate + 1;
  }
  return -1;
};

const findClosingSingleMarker = (
  text: string,
  marker: string,
  startIndex: number,
  checkUnderscoreBoundary: boolean,
): number => {
  let cursor: number = startIndex;
  while (cursor < text.length) {
    const candidate: number = text.indexOf(marker, cursor);
    if (candidate < 0) return -1;
    const isDouble: boolean = (candidate + 1 < text.length && text.charAt(candidate + 1) === marker)
      || (candidate > startIndex && text.charAt(candidate - 1) === marker);
    const precededByEscape: boolean = candidate > 0 && text.charAt(candidate - 1) === '\\';
    const precededBySpace: boolean = candidate > startIndex && isWhitespaceChar(text.charAt(candidate - 1));
    const boundaryOk: boolean = !checkUnderscoreBoundary || isUnderscoreBoundaryEnd(text, candidate + 1);
    if (!isDouble && !precededByEscape && !precededBySpace && boundaryOk) return candidate;
    cursor = candidate + 1;
  }
  return -1;
};

interface LinkBounds {
  closeBracket: number;
  closeParen: number;
}

const findMarkdownLinkBounds = (text: string, openBracketIndex: number): LinkBounds | null => {
  const len: number = text.length;
  let i: number = openBracketIndex + 1;
  let bracketDepth: number = 1;
  while (i < len && bracketDepth > 0) {
    const ch: string = text.charAt(i);
    if (ch === '\\') {
      i += 2;
    } else if (ch === '[') {
      bracketDepth++;
      i++;
    } else if (ch === ']') {
      bracketDepth--;
      if (bracketDepth === 0) break;
      i++;
    } else {
      i++;
    }
  }
  if (bracketDepth !== 0 || i + 1 >= len || text.charAt(i + 1) !== '(') return null;
  const closeBracket: number = i;
  let j: number = closeBracket + 2;
  let parenDepth: number = 1;
  while (j < len && parenDepth > 0) {
    const ch: string = text.charAt(j);
    if (ch === '\\') {
      j += 2;
    } else if (ch === '(') {
      parenDepth++;
      j++;
    } else if (ch === ')') {
      parenDepth--;
      if (parenDepth === 0) return { closeBracket, closeParen: j };
      j++;
    } else {
      j++;
    }
  }
  return null;
};

const combineSpanKind = (outer: NotePreviewSpanKind, inner: NotePreviewSpanKind): NotePreviewSpanKind => {
  if (outer === 'text') return inner;
  if (inner === 'text') return outer;
  if ((outer === 'bold' && inner === 'italic') || (outer === 'italic' && inner === 'bold')) {
    return 'bold_italic';
  }
  return inner;
};

const pushSpan = (out: NotePreviewInlineSpan[], kind: NotePreviewSpanKind, text: string): void => {
  if (text.length === 0) return;
  if (out.length > 0 && out[out.length - 1].kind === kind) {
    out[out.length - 1].text += text;
  } else {
    out.push({ kind, text });
  }
};

const parseInlineMarkdown = (
  text: string,
  inheritedKind: NotePreviewSpanKind,
  out: NotePreviewInlineSpan[],
): void => {
  const len: number = text.length;
  let i: number = 0;
  while (i < len) {
    const ch: string = text.charAt(i);
    // 1. Escaped punctuation
    if (ch === '\\' && i + 1 < len && NOTE_ESCAPABLE_CHARS.indexOf(text.charAt(i + 1)) >= 0) {
      pushSpan(out, inheritedKind, text.charAt(i + 1));
      i += 2;
      continue;
    }
    // 2. Inline code (`...` or ``...``)
    if (ch === '`') {
      let tickCount: number = 1;
      while (i + tickCount < len && text.charAt(i + tickCount) === '`') tickCount++;
      const closingDelim: string = '`'.repeat(tickCount);
      const close: number = text.indexOf(closingDelim, i + tickCount);
      if (close > i + tickCount) {
        pushSpan(out, 'code', text.substring(i + tickCount, close).trim());
        i = close + tickCount;
      } else {
        pushSpan(out, inheritedKind, closingDelim);
        i += tickCount;
      }
      continue;
    }
    // 3. Image ![alt](url) -> alt text
    if (ch === '!' && i + 1 < len && text.charAt(i + 1) === '[') {
      const bounds: LinkBounds | null = findMarkdownLinkBounds(text, i + 1);
      if (bounds !== null) {
        const alt: string = text.substring(i + 2, bounds.closeBracket).trim();
        if (alt.length > 0) pushSpan(out, inheritedKind, alt);
        i = bounds.closeParen + 1;
        continue;
      }
    }
    // 4. Link [label](url) -> styled label
    if (ch === '[') {
      const bounds: LinkBounds | null = findMarkdownLinkBounds(text, i);
      if (bounds !== null) {
        parseInlineMarkdown(text.substring(i + 1, bounds.closeBracket), inheritedKind, out);
        i = bounds.closeParen + 1;
        continue;
      }
    }
    // 5. Bold + italic (***...*** / ___...___)
    if ((text.startsWith('***', i) || (text.startsWith('___', i) && isUnderscoreBoundaryStart(text, i)))
      && i + 3 < len && !isWhitespaceChar(text.charAt(i + 3))) {
      const delim: string = text.substring(i, i + 3);
      const close: number = findClosingDelimiter(text, delim, i + 3, delim.charAt(0) === '_');
      if (close > i + 3) {
        parseInlineMarkdown(text.substring(i + 3, close), combineSpanKind(inheritedKind, 'bold_italic'), out);
        i = close + 3;
        continue;
      }
    }
    // 6. Bold (**...** / __...__)
    if ((text.startsWith('**', i) || (text.startsWith('__', i) && isUnderscoreBoundaryStart(text, i)))
      && i + 2 < len && !isWhitespaceChar(text.charAt(i + 2))) {
      const delim: string = text.substring(i, i + 2);
      const close: number = findClosingDelimiter(text, delim, i + 2, delim.charAt(0) === '_');
      if (close > i + 2) {
        parseInlineMarkdown(text.substring(i + 2, close), combineSpanKind(inheritedKind, 'bold'), out);
        i = close + 2;
        continue;
      }
    }
    // 7. Strikethrough (~~...~~)
    if (text.startsWith('~~', i) && i + 2 < len && !isWhitespaceChar(text.charAt(i + 2))) {
      const close: number = findClosingDelimiter(text, '~~', i + 2, false);
      if (close > i + 2) {
        parseInlineMarkdown(text.substring(i + 2, close), combineSpanKind(inheritedKind, 'strike'), out);
        i = close + 2;
        continue;
      }
    }
    // 8. Italic (*...* / _..._)
    if (((ch === '*' && i + 1 < len && text.charAt(i + 1) !== '*')
      || (ch === '_' && isUnderscoreBoundaryStart(text, i) && i + 1 < len && text.charAt(i + 1) !== '_'))
      && !isWhitespaceChar(text.charAt(i + 1))) {
      const close: number = findClosingSingleMarker(text, ch, i + 1, ch === '_');
      if (close > i + 1) {
        parseInlineMarkdown(text.substring(i + 1, close), combineSpanKind(inheritedKind, 'italic'), out);
        i = close + 1;
        continue;
      }
    }
    pushSpan(out, inheritedKind, ch);
    i++;
  }
};

export const parseNotePreviewMarkdown = (raw: string): NotePreviewLine[] => {
  if (raw.trim().length === 0) return [];
  const lines: string[] = raw.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
  const out: NotePreviewLine[] = [];
  let inCodeFence: boolean = false;
  for (const line of lines) {
    if (NOTE_FENCE_LINE_RE.test(line)) {
      inCodeFence = !inCodeFence;
      continue;
    }
    const trimmed: string = line.trim();
    if (trimmed.length === 0) continue;
    if (inCodeFence) {
      out.push({ spans: [{ kind: 'code', text: trimmed }] });
      continue;
    }
    if (NOTE_HORIZONTAL_RULE_RE.test(trimmed)) continue;

    let normalized: string = trimmed.replace(NOTE_BLOCKQUOTE_PREFIX_RE, '').trimStart();
    if (NOTE_HEADING_PREFIX_RE.test(normalized)) {
      normalized = normalized.replace(NOTE_HEADING_PREFIX_RE, '').replace(NOTE_HEADING_SUFFIX_RE, '').trim();
    } else {
      const taskMatch: RegExpExecArray | null = NOTE_TASK_LIST_PREFIX_RE.exec(normalized);
      if (taskMatch !== null) {
        const checked: boolean = taskMatch[1].toLowerCase() === 'x';
        normalized = `${checked ? '✓ ' : '○ '}${normalized.substring(taskMatch[0].length).trimStart()}`;
      } else if (NOTE_BULLET_LIST_PREFIX_RE.test(normalized)) {
        normalized = `• ${normalized.replace(NOTE_BULLET_LIST_PREFIX_RE, '').trimStart()}`;
      }
    }
    if (normalized.length === 0) continue;
    const spans: NotePreviewInlineSpan[] = [];
    parseInlineMarkdown(normalized, 'text', spans);
    if (spans.length > 0) {
      out.push({ spans });
    }
  }
  return out;
};

export const flattenNotePreviewSpans = (lines: NotePreviewLine[]): NotePreviewInlineSpan[] => {
  const flat: NotePreviewInlineSpan[] = [];
  for (let i: number = 0; i < lines.length; i++) {
    if (i > 0) pushSpan(flat, 'text', '\n');
    for (const s of lines[i].spans) {
      pushSpan(flat, s.kind, s.text);
    }
  }
  return flat;
};

export const stripNoteMarkdownSyntax = (raw: string): string => {
  const lines: NotePreviewLine[] = parseNotePreviewMarkdown(raw);
  const parts: string[] = [];
  for (const line of lines) {
    let text: string = '';
    for (const span of line.spans) text += span.text;
    if (text.trim().length > 0) parts.push(text.trim());
  }
  return parts.join(' ').replace(/\s{2,}/g, ' ').trim();
};

const sanitizeNoteTitle = (raw: string): string =>
  sanitizeNoteSingleLine(stripNoteMarkdownSyntax(sanitizeNoteBody(raw)), NOTE_MAX_TITLE_LENGTH);

// ===== 便签墙投影（焦点明信片 + 2 列错落便签墙）=====

export interface NotesWallEntry {
  id: string;
  rawId: string;
  isCloudCard: boolean;
  authorBotId: string | null;
  authorName: string;
  authorAvatarEmoji: string | null;
  isMainPersona: boolean;
  title: string;
  body: string;
  createdAtMs: number;
  conversationId: string | null;
  pinned: boolean;
  read: boolean;
  sourceKind: AgentNoteSourceKind;
  category: AgentNoteCategory | null;
  dedupKey: string | null;
  sourceBadgeLabel: string | null;
  cloudCard: CloudProactiveCardItem | null;
}

export interface NotesWallProjection {
  focusNote: NotesWallEntry | null;
  gridNotes: NotesWallEntry[];
  unreadCount: number;
}

export interface BuildNotesWallProjectionParams {
  notesState: AgentNotesState;
  cloudCards: CloudProactiveCardItem[];
  mainConversationId?: string;
  mainPersonaName?: string;
  specialistBots?: SpecialistBot[];
  nowMs?: number;
}

const cloudCardMeta = (card: CloudProactiveCardItem | null): ProactiveEventMetaLike | null => {
  if (card === null) return null;
  return {
    sourceLabel: card.sourceLabel ?? null,
    category: card.category ?? null,
    topicKey: card.topicKey ?? null,
    expiresAtMs: card.expiresAtMs ?? null,
  };
};

const resolveEntrySourceBadgeLabel = (
  sourceKind: AgentNoteSourceKind,
  category: AgentNoteCategory | null,
  card: CloudProactiveCardItem | null,
): string | null => {
  if (card !== null) {
    const rawLabel: string = typeof card.sourceLabel === 'string' ? card.sourceLabel.trim() : '';
    if (rawLabel.length > 0 && RECOGNIZED_PROACTIVE_SOURCE_LABELS.indexOf(rawLabel) >= 0) {
      return rawLabel;
    }
    const meta: ProactiveEventMetaLike | null = cloudCardMeta(card);
    if (isInsightProactiveMeta(meta)) return '洞察留言';
    if (isScheduleProactiveMeta(meta, card.title, card.text)) return '日程提醒';
  }
  if (category !== null) return agentNoteCategoryBadge(category);
  if (sourceKind === 'cron') return '定时巡检';
  if (sourceKind === 'heartbeat') return '主动关怀';
  if (sourceKind === 'cloud_proactive') return '主动发现';
  return null;
};

export const buildContinueNotePrompt = (entry: NotesWallEntry): string => {
  if (entry.cloudCard !== null && typeof entry.cloudCard.checkPrompt === 'string'
    && entry.cloudCard.checkPrompt.trim().length > 0) {
    return entry.cloudCard.checkPrompt.trim();
  }
  const cleanTitle: string = entry.title.trim();
  const cleanBody: string = stripNoteMarkdownSyntax(sanitizeNoteBody(entry.body))
    .replace(/\s+/g, ' ')
    .trim();
  const brief: string = cleanBody.length > 120 ? `${cleanBody.substring(0, 119)}…` : cleanBody;
  if (cleanTitle.length > 0 && brief.length > 0 && brief !== cleanTitle) {
    return `关于「${cleanTitle}」（${brief}），我想接着聊聊：`;
  }
  if (cleanTitle.length > 0) {
    return `关于「${cleanTitle}」，我想接着聊聊：`;
  }
  if (brief.length > 0) {
    return `关于这条动态「${brief}」，我想接着聊聊：`;
  }
  return '接着聊聊刚才这条动态：';
};

const isScheduleWallEntry = (entry: NotesWallEntry): boolean => {
  if (entry.cloudCard !== null) {
    return isScheduleProactiveMeta(cloudCardMeta(entry.cloudCard), entry.title, entry.body);
  }
  return entry.category === 'reminder' || isScheduleProactiveMeta(null, entry.title, entry.body);
};

const isCollapsibleDedupWallEntry = (entry: NotesWallEntry): boolean => {
  if (entry.isCloudCard) {
    const meta: ProactiveEventMetaLike | null = cloudCardMeta(entry.cloudCard);
    // Cloud cards without explicit meta default to collapsible insight/proactive cards
    if (meta === null || ((meta.sourceLabel ?? '').trim().length === 0 && (meta.category ?? '').trim().length === 0 && (meta.topicKey ?? '').trim().length === 0)) {
      return true;
    }
    return isInsightProactiveMeta(meta) || isScheduleProactiveMeta(meta, entry.title, entry.body);
  }
  return entry.sourceKind === 'bot_note' || entry.sourceKind === 'heartbeat' || entry.sourceKind === 'cron';
};

const toDedupCandidate = (entry: NotesWallEntry): ProactiveDedupCandidate => ({
  title: entry.title,
  body: stripNoteMarkdownSyntax(sanitizeNoteBody(entry.body)),
  topicKey: entry.cloudCard?.topicKey ?? null,
  dedupKey: entry.dedupKey,
  sourceLabel: entry.cloudCard?.sourceLabel ?? entry.sourceBadgeLabel,
  category: entry.cloudCard?.category ?? entry.category,
  isSchedule: isScheduleWallEntry(entry),
});

export const isNearDuplicateNotesWallEntry = (
  existing: NotesWallEntry,
  candidate: NotesWallEntry,
): boolean => isNearDuplicateProactiveEvent(toDedupCandidate(existing), toDedupCandidate(candidate));

const collapseNearDuplicateWallEntries = (sorted: NotesWallEntry[]): NotesWallEntry[] => {
  const kept: NotesWallEntry[] = [];
  for (let i: number = 0; i < sorted.length; i++) {
    const candidate: NotesWallEntry = sorted[i];
    if (candidate.pinned) {
      kept.push(candidate);
      continue;
    }
    if (!isCollapsibleDedupWallEntry(candidate)) {
      kept.push(candidate);
      continue;
    }
    const candidateIsSchedule: boolean = isScheduleWallEntry(candidate);
    let hasWinner: boolean = false;
    for (let j: number = 0; j < kept.length; j++) {
      const existing: NotesWallEntry = kept[j];
      const existingIsSchedule: boolean = isScheduleWallEntry(existing);
      const sameExactKey: boolean = (existing.dedupKey !== null && existing.dedupKey === candidate.dedupKey)
        || (existing.cloudCard?.topicKey !== undefined && existing.cloudCard?.topicKey !== null
          && existing.cloudCard.topicKey.trim().length > 0
          && existing.cloudCard.topicKey.trim().toLowerCase() === (candidate.cloudCard?.topicKey ?? '').trim().toLowerCase());
      if (!sameExactKey && candidateIsSchedule !== existingIsSchedule) {
        continue;
      }
      const withinWindow: boolean = existing.createdAtMs === 0
        || candidate.createdAtMs === 0
        || Math.abs(existing.createdAtMs - candidate.createdAtMs) < NOTES_WALL_INSIGHT_RETENTION_MS;
      if (withinWindow && isNearDuplicateNotesWallEntry(existing, candidate)) {
        hasWinner = true;
        break;
      }
    }
    if (!hasWinner) {
      kept.push(candidate);
    }
  }
  return kept;
};

export const findNotesWallEntryById = (
  projection: NotesWallProjection,
  id: string | null | undefined,
): NotesWallEntry | null => {
  const clean: string = typeof id === 'string' ? id.trim() : '';
  if (clean.length === 0) return null;
  if (projection.focusNote !== null && projection.focusNote.id === clean) {
    return projection.focusNote;
  }
  const found: NotesWallEntry | undefined = projection.gridNotes.find(
    (entry: NotesWallEntry): boolean => entry.id === clean,
  );
  return found ?? null;
};

export const buildNotesWallProjection = (params: BuildNotesWallProjectionParams): NotesWallProjection => {
  const notesState: AgentNotesState = params.notesState;
  const hasExplicitNow: boolean = typeof params.nowMs === 'number' && Number.isFinite(params.nowMs);
  const nowMs: number = hasExplicitNow ? Math.floor(params.nowMs as number) : Date.now();
  const mainConvId: string | null = typeof params.mainConversationId === 'string' && params.mainConversationId.trim().length > 0
    ? params.mainConversationId.trim()
    : null;
  const resolvedMainName: string = typeof params.mainPersonaName === 'string' && params.mainPersonaName.trim().length > 0
    ? params.mainPersonaName.trim()
    : DEFAULT_AGENT_SOUL_NAME;
  const bots: SpecialistBot[] = params.specialistBots ?? [];
  const botsById: Map<string, SpecialistBot> = new Map<string, SpecialistBot>();
  for (const bot of bots) botsById.set(bot.id, bot);

  const pinnedCloudSet: Set<string> = new Set<string>(notesState.pinnedCloudSignalIds);
  const readCloudSet: Set<string> = new Set<string>(notesState.readCloudSignalIds);
  const archivedCloudSet: Set<string> = new Set<string>(notesState.archivedCloudSignalIds);

  const allEntries: NotesWallEntry[] = [];

  // 1. Persisted on-device notes (Cron / Heartbeat / leave_note).
  for (const note of notesState.notes) {
    if (note.archived) continue;
    const titleCandidate: string = sanitizeNoteTitle(note.title);
    const cleanTitle: string = titleCandidate.length > 0
      ? titleCandidate
      : deriveNoteTitleFromBody(note.body);
    if (cleanTitle.length === 0 && note.body.trim().length === 0) continue;

    const liveBot: SpecialistBot | undefined = note.authorBotId !== null
      ? botsById.get(note.authorBotId)
      : undefined;
    const authorName: string = liveBot !== undefined
      ? liveBot.name
      : (note.isMainPersona ? resolvedMainName : (note.authorName.trim() || resolvedMainName));
    const authorEmoji: string | null = liveBot !== undefined
      ? liveBot.avatarEmoji
      : (!note.isMainPersona
        ? (note.authorAvatarEmoji !== null && note.authorAvatarEmoji.trim().length > 0
          ? note.authorAvatarEmoji.trim()
          : DEFAULT_SPECIALIST_BOT_EMOJI)
        : null);
    const convId: string | null = (note.conversationId !== null && note.conversationId.trim().length > 0)
      ? note.conversationId.trim()
      : (liveBot !== undefined ? liveBot.conversationId : mainConvId);
    const category: AgentNoteCategory | null = note.category ?? null;

    allEntries.push({
      id: `note:${note.id}`,
      rawId: note.id,
      isCloudCard: false,
      authorBotId: liveBot !== undefined ? liveBot.id : note.authorBotId,
      authorName,
      authorAvatarEmoji: authorEmoji,
      isMainPersona: note.isMainPersona && liveBot === undefined,
      title: cleanTitle,
      body: note.body,
      createdAtMs: note.createdAtMs,
      conversationId: convId,
      pinned: note.pinned,
      read: note.read,
      sourceKind: note.sourceKind,
      category,
      dedupKey: note.dedupKey ?? null,
      sourceBadgeLabel: resolveEntrySourceBadgeLabel(note.sourceKind, category, null),
      cloudCard: null,
    });
  }

  // 2. Cloud Proactive cards deduplicated by signalId (latest receivedAtMs / seq wins) & TTL filtered.
  const latestBySignalId: Map<string, CloudProactiveCardItem> = new Map<string, CloudProactiveCardItem>();
  for (const card of params.cloudCards) {
    const signalId: string = card.signalId.trim();
    if (signalId.length === 0) continue;
    const prev: CloudProactiveCardItem | undefined = latestBySignalId.get(signalId);
    const curSeq: number = card.seq ?? 0;
    const prevSeq: number = prev?.seq ?? 0;
    if (prev === undefined
      || card.receivedAtMs > prev.receivedAtMs
      || (card.receivedAtMs === prev.receivedAtMs && curSeq >= prevSeq)) {
      latestBySignalId.set(signalId, card);
    }
  }

  latestBySignalId.forEach((card: CloudProactiveCardItem, signalId: string): void => {
    const feedback: string = (card.feedbackState ?? '').trim().toLowerCase();
    if (feedback === 'dismiss' || feedback === 'mute_topic') return;
    if (archivedCloudSet.has(signalId)) return;

    const cleanBody: string = sanitizeNoteBody(card.text);
    const titleCandidate: string = sanitizeNoteTitle(card.title);
    const cleanTitle: string = titleCandidate.length > 0
      ? titleCandidate
      : (deriveNoteTitleFromBody(cleanBody) || '主动发现');

    const isRead: boolean = feedback.length > 0 || readCloudSet.has(signalId);
    const isPinned: boolean = pinnedCloudSet.has(signalId);
    const allowAgeExpiry: boolean = hasExplicitNow || card.receivedAtMs >= 1_000_000_000_000;
    if (!isPinned && isProactiveCardExpired(cloudCardMeta(card), cleanTitle, cleanBody, card.receivedAtMs, nowMs, allowAgeExpiry)) {
      return;
    }

    const convId: string | null = card.conversationId !== null && card.conversationId.trim().length > 0
      ? card.conversationId.trim()
      : mainConvId;
    const parsedCat: AgentNoteCategory | null = parseAgentNoteCategory(card.category);

    allEntries.push({
      id: `cloud:${signalId}`,
      rawId: signalId,
      isCloudCard: true,
      authorBotId: null,
      authorName: resolvedMainName,
      authorAvatarEmoji: null,
      isMainPersona: true,
      title: cleanTitle,
      body: card.text,
      createdAtMs: card.receivedAtMs,
      conversationId: convId,
      pinned: isPinned,
      read: isRead,
      sourceKind: 'cloud_proactive',
      category: parsedCat,
      dedupKey: typeof card.topicKey === 'string' && card.topicKey.trim().length > 0 ? card.topicKey.trim() : null,
      sourceBadgeLabel: resolveEntrySourceBadgeLabel('cloud_proactive', parsedCat, card),
      cloudCard: card,
    });
  });

  // Sort: pinned > unread > newest > highest seq > id (ensures pinned/unread/newest wins dedup)
  allEntries.sort((a: NotesWallEntry, b: NotesWallEntry): number => {
    if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
    if (a.read !== b.read) return a.read ? 1 : -1;
    if (a.createdAtMs !== b.createdAtMs) return b.createdAtMs - a.createdAtMs;
    const seqA: number = a.cloudCard?.seq ?? 0;
    const seqB: number = b.cloudCard?.seq ?? 0;
    if (seqA !== seqB) return seqB - seqA;
    return a.id < b.id ? -1 : (a.id > b.id ? 1 : 0);
  });

  const deduplicated: NotesWallEntry[] = collapseNearDuplicateWallEntries(allEntries);

  const focusIndex: number = deduplicated.findIndex((e: NotesWallEntry): boolean => e.pinned || !e.read);
  const focusNote: NotesWallEntry | null = focusIndex >= 0 ? deduplicated[focusIndex] : null;
  const remaining: NotesWallEntry[] = focusIndex >= 0
    ? deduplicated.filter((_e: NotesWallEntry, idx: number): boolean => idx !== focusIndex)
    : deduplicated;
  const gridNotes: NotesWallEntry[] = remaining.slice(0, NOTES_WALL_MAX_GRID_NOTES);

  let unreadCount: number = focusNote !== null && !focusNote.read ? 1 : 0;
  for (const entry of gridNotes) {
    if (!entry.read) unreadCount++;
  }

  return {
    focusNote,
    gridNotes,
    unreadCount,
  };
};
