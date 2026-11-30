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

export type AgentNoteSourceKind = 'cron' | 'heartbeat' | 'cloud_proactive' | 'bot_note';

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
}

export interface AgentNotesState {
  notes: AgentNoteItem[];
  pinnedCloudSignalIds: string[];
  readCloudSignalIds: string[];
  archivedCloudSignalIds: string[];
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
}

export const LEAVE_NOTE_TOOL_NAME: string = 'leave_note';
export const NOTE_MAX_TITLE_LENGTH: number = 120;
export const NOTE_MAX_BODY_LENGTH: number = 4000;
export const NOTE_MAX_AUTHOR_LENGTH: number = 48;
export const NOTE_MAX_STORED_NOTES: number = 240;
export const NOTE_MAX_TRACKED_CLOUD_IDS: number = 500;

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
  const trimmed: string = raw.trim();
  if (trimmed.length <= maxLength) return trimmed;
  return `${trimmed.substring(0, Math.max(1, maxLength - 1)).trimEnd()}…`;
};

export const deriveNoteTitleFromBody = (body: string): string => {
  const lines: string[] = body.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
  for (const line of lines) {
    const stripped: string = line.trim().replace(/^[#\-*>•\s]+/, '').trim();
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
});

export const emptyAgentNotesState = (): AgentNotesState => ({
  notes: [],
  pinnedCloudSignalIds: [],
  readCloudSignalIds: [],
  archivedCloudSignalIds: [],
});

const cloneNotesState = (state: AgentNotesState): AgentNotesState => ({
  notes: state.notes.map((n: AgentNoteItem): AgentNoteItem => cloneNoteItem(n)),
  pinnedCloudSignalIds: state.pinnedCloudSignalIds.slice(),
  readCloudSignalIds: state.readCloudSignalIds.slice(),
  archivedCloudSignalIds: state.archivedCloudSignalIds.slice(),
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

const noteItemToJson = (item: AgentNoteItem): JsonObject => ({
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
});

export const serializeAgentNotesEnvelope = (state: AgentNotesState): string => {
  const payload: JsonObject = {
    version: 1,
    notes: state.notes.map((n: AgentNoteItem): JsonObject => noteItemToJson(n)),
    pinnedCloudSignalIds: state.pinnedCloudSignalIds,
    readCloudSignalIds: state.readCloudSignalIds,
    archivedCloudSignalIds: state.archivedCloudSignalIds,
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
      const titleRaw: string = sanitizeNoteSingleLine(readStr(obj, 'title'), NOTE_MAX_TITLE_LENGTH);
      const authorRaw: string = sanitizeNoteSingleLine(readStr(obj, 'authorName'), NOTE_MAX_AUTHOR_LENGTH);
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
      });
      if (notes.length >= NOTE_MAX_STORED_NOTES) break;
    }
    return {
      notes,
      pinnedCloudSignalIds: capCloudIds(readStrArr(root, 'pinnedCloudSignalIds')),
      readCloudSignalIds: capCloudIds(readStrArr(root, 'readCloudSignalIds')),
      archivedCloudSignalIds: capCloudIds(readStrArr(root, 'archivedCloudSignalIds')),
    };
  } catch {
    throw new Error('无法读取动态便签数据，已保留原文件');
  }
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
      const rawTitle: string = sanitizeNoteSingleLine(input.title, NOTE_MAX_TITLE_LENGTH);
      const cleanTitle: string = rawTitle.length > 0 ? rawTitle : deriveNoteTitleFromBody(cleanBody);
      if (cleanTitle.length === 0 || cleanBody.length === 0) {
        throw new Error('便签标题与内容不能为空');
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

      const item: AgentNoteItem = {
        id: explicitId ?? this.idGenerator(),
        authorBotId: cleanBotId,
        authorName: cleanAuthor,
        authorAvatarEmoji: cleanEmoji,
        isMainPersona: input.isMainPersona !== false,
        title: cleanTitle,
        body: cleanBody,
        createdAtMs: this.clock(),
        conversationId: cleanConvId,
        pinned: input.pinned === true,
        read: false,
        archived: false,
        sourceKind: input.sourceKind ?? 'bot_note',
      };
      const nextNotes: AgentNoteItem[] = [item].concat(this.stateValue.notes).slice(0, NOTE_MAX_STORED_NOTES);
      await this.commitLocked({
        notes: nextNotes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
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
      await this.commitLocked({
        notes: nextNotes,
        pinnedCloudSignalIds: this.stateValue.pinnedCloudSignalIds,
        readCloudSignalIds: this.stateValue.readCloudSignalIds,
        archivedCloudSignalIds: this.stateValue.archivedCloudSignalIds,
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
    if (this.persistence !== null) {
      await this.persistence.writeAtomic(serializeAgentNotesEnvelope(next));
    }
    this.stateValue = next;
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
    description: 'Leave a warm, human-readable sticky note on the user\'s Notes wall (动态) when you finish a meaningful finding, spot an overlooked detail, or want to leave a concise briefing they can revisit later.',
    parameters: (): ReturnType<typeof makeInputSchemaObj> => makeInputSchemaObj({
      title: {
        type: 'string',
        description: 'Short, natural human-readable headline for the note (e.g. 本周餐饮预算超支提醒, GTA VI 发售信息已核对).',
      },
      body: {
        type: 'string',
        description: 'Concise, warm, plain-language note content with key takeaways. Avoid raw logs, JSON, or UUIDs.',
      },
    }, ['title', 'body']),
    needsApproval: false,
    allowsAutoApproval: true,
    systemPrompt: (): string => [
      'Notes wall (`leave_note`):',
      '- When you uncover a useful discovery, finish researching something worth revisiting, or spot an overlooked item, you may call `leave_note(title, body)` to post a crisp human-readable note on the user\'s "动态" wall.',
      '- Keep the tone natural and concise; never post raw logs, internal IDs, or routine chit-chat.',
    ].join('\n'),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject | null = typeof input === 'object' && input !== null && !Array.isArray(input)
        ? (input as JsonObject)
        : null;
      const title: string = obj !== null ? readStr(obj, 'title').trim() : '';
      const body: string = obj !== null ? readStr(obj, 'body').trim() : '';
      if (title.length === 0 || body.length === 0) {
        return noteTextResult({
          ok: false,
          error: 'invalid_arguments',
          message: '留便签需要提供非空的 title 和 body。',
        });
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
        });
        return noteTextResult({
          ok: true,
          status: 'posted',
          note: {
            id: created.id,
            title: created.title,
            body: created.body,
            author_name: created.authorName,
            is_main_persona: created.isMainPersona,
            created_at_ms: created.createdAtMs,
          },
        });
      } catch (err) {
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
}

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
    const cleanBody: string = sanitizeNoteBody(note.body);
    const firstBodyLine: string = cleanBody.split('\n')[0] ?? '';
    const titleCandidate: string = stripNoteMarkdownSyntax(sanitizeNoteBody(note.title));
    const cleanTitle: string = titleCandidate.length > 0
      ? titleCandidate
      : stripNoteMarkdownSyntax(firstBodyLine);
    if (cleanTitle.length === 0 && cleanBody.length === 0) continue;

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

    allEntries.push({
      id: `note:${note.id}`,
      rawId: note.id,
      isCloudCard: false,
      authorBotId: liveBot !== undefined ? liveBot.id : note.authorBotId,
      authorName,
      authorAvatarEmoji: authorEmoji,
      isMainPersona: note.isMainPersona && liveBot === undefined,
      title: cleanTitle,
      body: cleanBody,
      createdAtMs: note.createdAtMs,
      conversationId: convId,
      pinned: note.pinned,
      read: note.read,
      sourceKind: note.sourceKind,
      cloudCard: null,
    });
  }

  // 2. Cloud Proactive cards projected directly onto the wall.
  for (const card of params.cloudCards) {
    const signalId: string = card.signalId.trim();
    if (signalId.length === 0) continue;
    const feedback: string = (card.feedbackState ?? '').trim().toLowerCase();
    if (feedback === 'dismiss' || feedback === 'mute_topic') continue;
    if (archivedCloudSet.has(signalId)) continue;

    const cleanBody: string = sanitizeNoteBody(card.text);
    const titleCandidate: string = stripNoteMarkdownSyntax(sanitizeNoteBody(card.title));
    const cleanTitle: string = titleCandidate.length > 0 ? titleCandidate : '主动发现';
    if (cleanTitle.length === 0 && cleanBody.length === 0) continue;

    const isRead: boolean = feedback.length > 0 || readCloudSet.has(signalId);
    const isPinned: boolean = pinnedCloudSet.has(signalId);
    const convId: string | null = card.conversationId !== null && card.conversationId.trim().length > 0
      ? card.conversationId.trim()
      : mainConvId;

    allEntries.push({
      id: `cloud:${signalId}`,
      rawId: signalId,
      isCloudCard: true,
      authorBotId: null,
      authorName: resolvedMainName,
      authorAvatarEmoji: null,
      isMainPersona: true,
      title: cleanTitle,
      body: cleanBody,
      createdAtMs: card.receivedAtMs,
      conversationId: convId,
      pinned: isPinned,
      read: isRead,
      sourceKind: 'cloud_proactive',
      cloudCard: card,
    });
  }

  allEntries.sort((a: NotesWallEntry, b: NotesWallEntry): number => {
    if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
    return b.createdAtMs - a.createdAtMs;
  });

  const focusIndex: number = allEntries.findIndex((e: NotesWallEntry): boolean => e.pinned || !e.read);
  const focusNote: NotesWallEntry | null = focusIndex >= 0 ? allEntries[focusIndex] : null;
  const gridNotes: NotesWallEntry[] = focusIndex >= 0
    ? allEntries.filter((_e: NotesWallEntry, idx: number): boolean => idx !== focusIndex)
    : allEntries;

  let unreadCount: number = 0;
  for (const entry of allEntries) {
    if (!entry.read) unreadCount++;
  }

  return {
    focusNote,
    gridNotes,
    unreadCount,
  };
};
