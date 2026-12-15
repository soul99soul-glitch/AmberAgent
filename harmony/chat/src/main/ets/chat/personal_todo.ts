// personal_todo — 个人待办、建议与回顾（Action Inbox & Recap）纯 ArkTS 域层
// 对齐 Android PersonalTodoStore.kt / TodoTools.kt / PersonalTasksPanel.kt 投影逻辑：
// - 原子先写盘再更新内存态，损坏文件由持久化端口保护拒绝覆盖
// - 常驻免审批工具：todo_add / todo_complete / todo_list（主对话与专职 Bot 可用，子代理隔离）
// - 统一投影：进行中与待办 / 为你发现 / 最近做过，零工程/调试字段泄露

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessagePart } from './message.ts';
import type { AgentTool } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import { newId } from './ids.ts';
import type { SpecialistBot } from './specialist_bot.ts';
import type { PersonalTodoLwwMergeResult } from './personal_todo_sync.ts';

export type PersonalTodoKind = 'todo' | 'suggested' | 'done';

export interface PersonalTodoItem {
  id: string;
  title: string;
  note: string;
  kind: PersonalTodoKind;
  completed: boolean;
  pinned: boolean;
  resultSummary: string;
  createdAtMs: number;
  updatedAtMs: number;
  completedAtMs: number | null;
  dueAtMs?: number | null;
  remindAtMs?: number | null;
  conversationId: string | null;
  sourceLabel: string | null;
}

export interface PersonalTodoState {
  items: PersonalTodoItem[];
  pinnedExternalIds: string[];
  completedExternalIds: string[];
  dismissedExternalIds: string[];
  deletedItemTimestamps?: Record<string, number>;
}

export interface PersonalTodoAddInput {
  title: string;
  note?: string;
  kind?: PersonalTodoKind;
  resultSummary?: string;
  pinned?: boolean;
  dueAtMs?: number | null;
  remindAtMs?: number | null;
  conversationId?: string | null;
  sourceLabel?: string | null;
}

export interface PersonalTodoCompleteQuery {
  id?: string | null;
  title?: string | null;
  completed?: boolean;
  resultSummary?: string | null;
}

export interface PersonalTodoPersistencePort {
  read(): Promise<string | null>;
  writeAtomic(raw: string): Promise<void>;
}

export interface PersonalTodoStoreOptions {
  persistence?: PersonalTodoPersistencePort | null;
  clock?: () => number;
  idGenerator?: () => string;
  onChange?: (state: PersonalTodoState) => void;
}

export const TODO_ADD_TOOL_NAME: string = 'todo_add';
export const TODO_COMPLETE_TOOL_NAME: string = 'todo_complete';
export const TODO_LIST_TOOL_NAME: string = 'todo_list';

export const PERSONAL_TODO_TOOL_NAMES: ReadonlyArray<string> = [
  TODO_ADD_TOOL_NAME,
  TODO_COMPLETE_TOOL_NAME,
  TODO_LIST_TOOL_NAME,
];

export const TODO_MAX_TITLE_LENGTH: number = 140;
export const TODO_MAX_NOTE_LENGTH: number = 600;
export const TODO_MAX_SUMMARY_LENGTH: number = 240;
export const TODO_MAX_SOURCE_LABEL_LENGTH: number = 48;
export const TODO_MAX_STORED_ITEMS: number = 300;
export const TODO_MAX_TRACKED_EXTERNAL_IDS: number = 500;
export const RECENT_DONE_COMPACT_LIMIT: number = 5;

export const cloudTodoExternalId = (workItemId: string): string => `cloud:${workItemId}`;
export const macTodoExternalId = (workItemId: string): string => `mac:${workItemId}`;
export const localTodoExternalId = (taskId: string): string => `local:${taskId}`;
export const subAgentTodoExternalId = (runId: string, startedAtMs: number): string =>
  `subagent:${runId}:${startedAtMs}`;

export const parsePersonalTodoKind = (raw: string | null | undefined): PersonalTodoKind | null => {
  const lower: string = typeof raw === 'string' ? raw.trim().toLowerCase() : '';
  if (lower === 'todo' || lower === 'task' || lower === 'active') return 'todo';
  if (lower === 'suggested' || lower === 'suggestion' || lower === 'idea' || lower === 'discovered') {
    return 'suggested';
  }
  if (lower === 'done' || lower === 'completed' || lower === 'recap') return 'done';
  return null;
};

export const isPersonalTodoDoneBucket = (item: PersonalTodoItem): boolean =>
  item.completed || item.kind === 'done';

export const sanitizeTodoSingleLine = (raw: string, maxLength: number): string => {
  const collapsed: string = raw.trim().replace(/\s+/g, ' ');
  if (collapsed.length <= maxLength) return collapsed;
  return `${collapsed.substring(0, Math.max(1, maxLength - 1)).trimEnd()}…`;
};

export const sanitizeTodoMultiLine = (raw: string, maxLength: number): string => {
  const trimmed: string = raw.trim();
  if (trimmed.length <= maxLength) return trimmed;
  return `${trimmed.substring(0, Math.max(1, maxLength - 1)).trimEnd()}…`;
};

const capDistinctIds = (values: string[]): string[] => {
  const seen: Set<string> = new Set<string>();
  const clean: string[] = [];
  for (const v of values) {
    const t: string = v.trim();
    if (t.length === 0 || seen.has(t)) continue;
    seen.add(t);
    clean.push(t);
  }
  if (clean.length <= TODO_MAX_TRACKED_EXTERNAL_IDS) return clean;
  return clean.slice(clean.length - TODO_MAX_TRACKED_EXTERNAL_IDS);
};

const normalizeOptionalEpochMs = (raw: number | null | undefined): number | null => {
  if (typeof raw !== 'number' || !Number.isFinite(raw) || raw <= 0) return null;
  return Math.floor(raw);
};

const cloneTodoItem = (item: PersonalTodoItem): PersonalTodoItem => ({
  id: item.id,
  title: item.title,
  note: item.note,
  kind: item.kind,
  completed: item.completed,
  pinned: item.pinned,
  resultSummary: item.resultSummary,
  createdAtMs: item.createdAtMs,
  updatedAtMs: item.updatedAtMs,
  completedAtMs: item.completedAtMs,
  dueAtMs: normalizeOptionalEpochMs(item.dueAtMs),
  remindAtMs: normalizeOptionalEpochMs(item.remindAtMs),
  conversationId: item.conversationId,
  sourceLabel: item.sourceLabel,
});

const cloneTombstones = (src?: Record<string, number>): Record<string, number> => {
  const out: Record<string, number> = {};
  if (src === undefined) return out;
  const keys: string[] = Object.keys(src);
  for (let i: number = 0; i < keys.length; i++) {
    const k: string = keys[i];
    const v: number = src[k];
    if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
      out[k] = Math.floor(v);
    }
  }
  return out;
};

const cloneTodoState = (state: PersonalTodoState): PersonalTodoState => ({
  items: state.items.map((item: PersonalTodoItem): PersonalTodoItem => cloneTodoItem(item)),
  pinnedExternalIds: state.pinnedExternalIds.slice(),
  completedExternalIds: state.completedExternalIds.slice(),
  dismissedExternalIds: state.dismissedExternalIds.slice(),
  deletedItemTimestamps: cloneTombstones(state.deletedItemTimestamps),
});

export const emptyPersonalTodoState = (): PersonalTodoState => ({
  items: [],
  pinnedExternalIds: [],
  completedExternalIds: [],
  dismissedExternalIds: [],
  deletedItemTimestamps: {},
});

const readStringField = (obj: JsonObject, key: string): string => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'string' ? v : '';
};

const readNullableStringField = (obj: JsonObject, key: string): string | null => {
  const v: JsonValue | undefined = obj[key];
  if (typeof v !== 'string') return null;
  const trimmed: string = v.trim();
  return trimmed.length > 0 ? trimmed : null;
};

const readBoolField = (obj: JsonObject, key: string, fallback: boolean = false): boolean => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'boolean' ? v : fallback;
};

const readNumField = (obj: JsonObject, key: string, fallback: number = 0): number => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.floor(v) : fallback;
};

const readNullableNumField = (obj: JsonObject, key: string): number | null => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.floor(v) : null;
};

const readStringArrayField = (obj: JsonObject, key: string): string[] => {
  const v: JsonValue | undefined = obj[key];
  if (!Array.isArray(v)) return [];
  const out: string[] = [];
  for (const el of v) {
    if (typeof el === 'string' && el.trim().length > 0) out.push(el.trim());
  }
  return out;
};

const todoItemToJson = (item: PersonalTodoItem): JsonObject => {
  const out: JsonObject = {
    id: item.id,
    title: item.title,
    note: item.note,
    kind: item.kind,
    completed: item.completed,
    pinned: item.pinned,
    resultSummary: item.resultSummary,
    createdAtMs: item.createdAtMs,
    updatedAtMs: item.updatedAtMs,
    completedAtMs: item.completedAtMs,
    conversationId: item.conversationId,
    sourceLabel: item.sourceLabel,
  };
  const dueAtMs: number | null = normalizeOptionalEpochMs(item.dueAtMs);
  if (dueAtMs !== null) out['dueAtMs'] = dueAtMs;
  const remindAtMs: number | null = normalizeOptionalEpochMs(item.remindAtMs);
  if (remindAtMs !== null) out['remindAtMs'] = remindAtMs;
  return out;
};

export const serializePersonalTodoEnvelope = (state: PersonalTodoState): string => {
  const tombs: JsonObject = {};
  const srcTombs: Record<string, number> = state.deletedItemTimestamps ?? {};
  const keys: string[] = Object.keys(srcTombs);
  for (let i: number = 0; i < keys.length; i++) {
    const k: string = keys[i];
    const v: number = srcTombs[k];
    if (typeof v === 'number' && Number.isFinite(v) && v > 0) tombs[k] = Math.floor(v);
  }
  const payload: JsonObject = {
    version: 1,
    items: state.items.map((item: PersonalTodoItem): JsonObject => todoItemToJson(item)),
    pinnedExternalIds: state.pinnedExternalIds,
    completedExternalIds: state.completedExternalIds,
    dismissedExternalIds: state.dismissedExternalIds,
    deletedItemTimestamps: tombs,
  };
  return JSON.stringify(payload);
};

export const parsePersonalTodoEnvelope = (raw: string | null): PersonalTodoState => {
  if (raw === null) return emptyPersonalTodoState();
  try {
    const parsed: JsonValue = JSON.parse(raw) as JsonValue;
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      throw new Error('invalid_root');
    }
    const root: JsonObject = parsed as JsonObject;
    const rawItems: JsonValue | undefined = root['items'];
    if (!Array.isArray(rawItems)) {
      throw new Error('invalid_items');
    }
    const seenIds: Set<string> = new Set<string>();
    const items: PersonalTodoItem[] = [];
    for (const el of rawItems) {
      if (typeof el !== 'object' || el === null || Array.isArray(el)) continue;
      const obj: JsonObject = el as JsonObject;
      const id: string = readStringField(obj, 'id').trim();
      const title: string = sanitizeTodoSingleLine(readStringField(obj, 'title'), TODO_MAX_TITLE_LENGTH);
      if (id.length === 0 || title.length === 0 || seenIds.has(id)) continue;
      seenIds.add(id);
      const kind: PersonalTodoKind = parsePersonalTodoKind(readStringField(obj, 'kind')) ?? 'todo';
      const completed: boolean = readBoolField(obj, 'completed', kind === 'done');
      items.push({
        id,
        title,
        note: sanitizeTodoMultiLine(readStringField(obj, 'note'), TODO_MAX_NOTE_LENGTH),
        kind,
        completed,
        pinned: readBoolField(obj, 'pinned', false),
        resultSummary: sanitizeTodoSingleLine(readStringField(obj, 'resultSummary'), TODO_MAX_SUMMARY_LENGTH),
        createdAtMs: Math.max(0, readNumField(obj, 'createdAtMs', 0)),
        updatedAtMs: Math.max(0, readNumField(obj, 'updatedAtMs', 0)),
        completedAtMs: readNullableNumField(obj, 'completedAtMs'),
        dueAtMs: normalizeOptionalEpochMs(readNullableNumField(obj, 'dueAtMs')),
        remindAtMs: normalizeOptionalEpochMs(readNullableNumField(obj, 'remindAtMs')),
        conversationId: readNullableStringField(obj, 'conversationId'),
        sourceLabel: readNullableStringField(obj, 'sourceLabel'),
      });
      if (items.length >= TODO_MAX_STORED_ITEMS) break;
    }
    const deletedItemTimestamps: Record<string, number> = {};
    const rawTombs: JsonValue | undefined = root['deletedItemTimestamps'];
    if (rawTombs !== null && rawTombs !== undefined && typeof rawTombs === 'object' && !Array.isArray(rawTombs)) {
      const tombObj: JsonObject = rawTombs as JsonObject;
      const tKeys: string[] = Object.keys(tombObj);
      for (let i: number = 0; i < tKeys.length; i++) {
        const tk: string = tKeys[i].trim();
        const tv: JsonValue | undefined = tombObj[tKeys[i]];
        if (tk.length > 0 && typeof tv === 'number' && Number.isFinite(tv) && tv > 0) {
          deletedItemTimestamps[tk] = Math.floor(tv);
        }
      }
    }
    return {
      items,
      pinnedExternalIds: capDistinctIds(readStringArrayField(root, 'pinnedExternalIds')),
      completedExternalIds: capDistinctIds(readStringArrayField(root, 'completedExternalIds')),
      dismissedExternalIds: capDistinctIds(readStringArrayField(root, 'dismissedExternalIds')),
      deletedItemTimestamps,
    };
  } catch {
    throw new Error('无法读取待办数据，已保留原文件');
  }
};

class TodoStoreMutex {
  private tail: Promise<void> = Promise.resolve();

  withLock<T>(block: () => Promise<T>): Promise<T> {
    const run: Promise<T> = this.tail.then(block);
    this.tail = run.then((): void => undefined, (): void => undefined);
    return run;
  }
}

export class PersonalTodoStore {
  private readonly persistence: PersonalTodoPersistencePort | null;
  private readonly clock: () => number;
  private readonly idGenerator: () => string;
  private readonly mutex: TodoStoreMutex = new TodoStoreMutex();
  private readonly listeners: Set<(state: PersonalTodoState) => void> = new Set();

  private stateValue: PersonalTodoState = emptyPersonalTodoState();
  private loaded: boolean = false;
  private loadPromise: Promise<PersonalTodoState> | null = null;

  constructor(options: PersonalTodoStoreOptions = {}) {
    this.persistence = options.persistence ?? null;
    this.clock = options.clock ?? ((): number => Date.now());
    this.idGenerator = options.idGenerator ?? ((): string => newId());
    if (options.onChange !== undefined) {
      this.listeners.add(options.onChange);
    }
  }

  subscribe(listener: (state: PersonalTodoState) => void): () => void {
    this.listeners.add(listener);
    return (): void => {
      this.listeners.delete(listener);
    };
  }

  private emit(): void {
    const snap: PersonalTodoState = this.snapshot();
    this.listeners.forEach((listener: (state: PersonalTodoState) => void): void => {
      try {
        listener(snap);
      } catch {
        // Isolate subscriber errors
      }
    });
  }

  async ensureLoaded(): Promise<PersonalTodoState> {
    if (this.loaded) return this.snapshot();
    if (this.loadPromise !== null) return this.loadPromise;
    this.loadPromise = this.mutex.withLock(async (): Promise<PersonalTodoState> => {
      if (this.loaded) return this.snapshot();
      if (this.persistence !== null) {
        const raw: string | null = await this.persistence.read();
        this.stateValue = parsePersonalTodoEnvelope(raw);
      }
      this.loaded = true;
      this.emit();
      return this.snapshot();
    }).finally((): void => {
      this.loadPromise = null;
    });
    return this.loadPromise;
  }

  snapshot(): PersonalTodoState {
    return cloneTodoState(this.stateValue);
  }

  list(): PersonalTodoItem[] {
    return this.stateValue.items.map((item: PersonalTodoItem): PersonalTodoItem => cloneTodoItem(item));
  }

  findById(id?: string | null): PersonalTodoItem | null {
    const clean: string = typeof id === 'string' ? id.trim() : '';
    if (clean.length === 0) return null;
    const found: PersonalTodoItem | undefined = this.stateValue.items.find(
      (item: PersonalTodoItem): boolean => item.id === clean,
    );
    return found !== undefined ? cloneTodoItem(found) : null;
  }

  async add(input: PersonalTodoAddInput): Promise<PersonalTodoItem> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoItem> => {
      const cleanTitle: string = sanitizeTodoSingleLine(input.title, TODO_MAX_TITLE_LENGTH);
      if (cleanTitle.length === 0) throw new Error('待办标题不能为空');
      const cleanNote: string = sanitizeTodoMultiLine(input.note ?? '', TODO_MAX_NOTE_LENGTH);
      const cleanSummary: string = sanitizeTodoSingleLine(input.resultSummary ?? '', TODO_MAX_SUMMARY_LENGTH);
      const cleanConvId: string | null = typeof input.conversationId === 'string' && input.conversationId.trim().length > 0
        ? input.conversationId.trim()
        : null;
      const cleanSource: string | null = typeof input.sourceLabel === 'string' && input.sourceLabel.trim().length > 0
        ? input.sourceLabel.trim().substring(0, TODO_MAX_SOURCE_LABEL_LENGTH)
        : null;
      const kind: PersonalTodoKind = input.kind ?? 'todo';
      const isDone: boolean = kind === 'done';
      const now: number = this.clock();
      const item: PersonalTodoItem = {
        id: this.idGenerator(),
        title: cleanTitle,
        note: cleanNote,
        kind,
        completed: isDone,
        pinned: input.pinned === true,
        resultSummary: cleanSummary,
        createdAtMs: now,
        updatedAtMs: now,
        completedAtMs: isDone ? now : null,
        dueAtMs: normalizeOptionalEpochMs(input.dueAtMs),
        remindAtMs: normalizeOptionalEpochMs(input.remindAtMs),
        conversationId: cleanConvId,
        sourceLabel: cleanSource,
      };
      const nextItems: PersonalTodoItem[] = [item].concat(this.stateValue.items).slice(0, TODO_MAX_STORED_ITEMS);
      await this.commitLocked({
        items: nextItems,
        pinnedExternalIds: this.stateValue.pinnedExternalIds,
        completedExternalIds: this.stateValue.completedExternalIds,
        dismissedExternalIds: this.stateValue.dismissedExternalIds,
      });
      return cloneTodoItem(item);
    });
  }

  async setCompleted(
    id: string,
    completed: boolean,
    resultSummary?: string | null,
  ): Promise<PersonalTodoItem | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoItem | null> => {
      return this.setCompletedLocked(id, completed, resultSummary);
    });
  }

  private async setCompletedLocked(
    id: string,
    completed: boolean,
    resultSummary?: string | null,
  ): Promise<PersonalTodoItem | null> {
    const idx: number = this.stateValue.items.findIndex((item: PersonalTodoItem): boolean => item.id === id);
    if (idx < 0) return null;
    const existing: PersonalTodoItem = this.stateValue.items[idx];
    const now: number = this.nextItemTimestamp(existing);
    const cleanedSummary: string = typeof resultSummary === 'string'
      ? sanitizeTodoSingleLine(resultSummary, TODO_MAX_SUMMARY_LENGTH)
      : '';
    const resolvedSummary: string = cleanedSummary.length > 0 ? cleanedSummary : existing.resultSummary;
    const resolvedKind: PersonalTodoKind = !completed && existing.kind === 'done' ? 'todo' : existing.kind;
    const updated: PersonalTodoItem = {
      id: existing.id,
      title: existing.title,
      note: existing.note,
      kind: resolvedKind,
      completed,
      pinned: existing.pinned,
      resultSummary: resolvedSummary,
      createdAtMs: existing.createdAtMs,
      updatedAtMs: now,
      completedAtMs: completed ? now : null,
      dueAtMs: normalizeOptionalEpochMs(existing.dueAtMs),
      remindAtMs: normalizeOptionalEpochMs(existing.remindAtMs),
      conversationId: existing.conversationId,
      sourceLabel: existing.sourceLabel,
    };
    const nextItems: PersonalTodoItem[] = this.stateValue.items.slice();
    nextItems[idx] = updated;
    await this.commitLocked({
      items: nextItems,
      pinnedExternalIds: this.stateValue.pinnedExternalIds,
      completedExternalIds: this.stateValue.completedExternalIds,
      dismissedExternalIds: this.stateValue.dismissedExternalIds,
    });
    return cloneTodoItem(updated);
  }

  async toggleCompleted(id: string): Promise<PersonalTodoItem | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoItem | null> => {
      const existing: PersonalTodoItem | undefined = this.stateValue.items.find(
        (item: PersonalTodoItem): boolean => item.id === id,
      );
      if (existing === undefined) return null;
      return this.setCompletedLocked(id, !isPersonalTodoDoneBucket(existing));
    });
  }

  async completeByQuery(query: PersonalTodoCompleteQuery): Promise<PersonalTodoItem | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoItem | null> => {
      const completed: boolean = query.completed !== false;
      const cleanId: string = typeof query.id === 'string' ? query.id.trim() : '';
      const cleanTitle: string = typeof query.title === 'string' ? query.title.trim() : '';
      const items: PersonalTodoItem[] = this.stateValue.items;
      let target: PersonalTodoItem | undefined = undefined;
      if (cleanId.length > 0) {
        target = items.find((item: PersonalTodoItem): boolean => item.id === cleanId);
      }
      if (target === undefined && cleanTitle.length > 0) {
        const lower: string = cleanTitle.toLowerCase();
        target = items.find((item: PersonalTodoItem): boolean =>
          item.title.toLowerCase() === lower && isPersonalTodoDoneBucket(item) !== completed)
          ?? items.find((item: PersonalTodoItem): boolean => item.title.toLowerCase() === lower)
          ?? items.find((item: PersonalTodoItem): boolean =>
            item.title.toLowerCase().includes(lower) && isPersonalTodoDoneBucket(item) !== completed)
          ?? items.find((item: PersonalTodoItem): boolean => item.title.toLowerCase().includes(lower));
      }
      if (target === undefined) return null;
      return this.setCompletedLocked(target.id, completed, query.resultSummary);
    });
  }

  async togglePinned(id: string): Promise<PersonalTodoItem | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoItem | null> => {
      const idx: number = this.stateValue.items.findIndex((item: PersonalTodoItem): boolean => item.id === id);
      if (idx < 0) return null;
      const existing: PersonalTodoItem = this.stateValue.items[idx];
      const updated: PersonalTodoItem = {
        id: existing.id,
        title: existing.title,
        note: existing.note,
        kind: existing.kind,
        completed: existing.completed,
        pinned: !existing.pinned,
        resultSummary: existing.resultSummary,
        createdAtMs: existing.createdAtMs,
        updatedAtMs: this.nextItemTimestamp(existing),
        completedAtMs: existing.completedAtMs,
        dueAtMs: normalizeOptionalEpochMs(existing.dueAtMs),
        remindAtMs: normalizeOptionalEpochMs(existing.remindAtMs),
        conversationId: existing.conversationId,
        sourceLabel: existing.sourceLabel,
      };
      const nextItems: PersonalTodoItem[] = this.stateValue.items.slice();
      nextItems[idx] = updated;
      await this.commitLocked({
        items: nextItems,
        pinnedExternalIds: this.stateValue.pinnedExternalIds,
        completedExternalIds: this.stateValue.completedExternalIds,
        dismissedExternalIds: this.stateValue.dismissedExternalIds,
      });
      return cloneTodoItem(updated);
    });
  }

  async adoptAndAttachConversation(
    id: string,
    conversationId: string,
    sourceLabel?: string | null,
  ): Promise<PersonalTodoItem | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoItem | null> => {
      const idx: number = this.stateValue.items.findIndex((item: PersonalTodoItem): boolean => item.id === id);
      if (idx < 0) return null;
      const cleanConvId: string = conversationId.trim();
      if (cleanConvId.length === 0) return null;
      const existing: PersonalTodoItem = this.stateValue.items[idx];
      const cleanSource: string | null = typeof sourceLabel === 'string' && sourceLabel.trim().length > 0
        ? sourceLabel.trim().substring(0, TODO_MAX_SOURCE_LABEL_LENGTH)
        : existing.sourceLabel;
      const updated: PersonalTodoItem = {
        id: existing.id,
        title: existing.title,
        note: existing.note,
        kind: 'todo',
        completed: false,
        pinned: existing.pinned,
        resultSummary: existing.resultSummary,
        createdAtMs: existing.createdAtMs,
        updatedAtMs: this.nextItemTimestamp(existing),
        completedAtMs: null,
        dueAtMs: normalizeOptionalEpochMs(existing.dueAtMs),
        remindAtMs: normalizeOptionalEpochMs(existing.remindAtMs),
        conversationId: cleanConvId,
        sourceLabel: cleanSource,
      };
      const nextItems: PersonalTodoItem[] = this.stateValue.items.slice();
      nextItems[idx] = updated;
      await this.commitLocked({
        items: nextItems,
        pinnedExternalIds: this.stateValue.pinnedExternalIds,
        completedExternalIds: this.stateValue.completedExternalIds,
        dismissedExternalIds: this.stateValue.dismissedExternalIds,
      });
      return cloneTodoItem(updated);
    });
  }

  async delete(id: string): Promise<PersonalTodoItem | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoItem | null> => {
      const existing: PersonalTodoItem | undefined = this.stateValue.items.find(
        (item: PersonalTodoItem): boolean => item.id === id,
      );
      if (existing === undefined) return null;
      const nextItems: PersonalTodoItem[] = this.stateValue.items.filter(
        (item: PersonalTodoItem): boolean => item.id !== id,
      );
      const nextTombs: Record<string, number> = cloneTombstones(this.stateValue.deletedItemTimestamps);
      nextTombs[id] = this.nextItemTimestamp(existing);
      await this.commitLocked({
        items: nextItems,
        pinnedExternalIds: this.stateValue.pinnedExternalIds,
        completedExternalIds: this.stateValue.completedExternalIds,
        dismissedExternalIds: this.stateValue.dismissedExternalIds,
        deletedItemTimestamps: nextTombs,
      });
      return cloneTodoItem(existing);
    });
  }

  async toggleExternalPinned(externalId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const key: string = externalId.trim();
      if (key.length === 0) return false;
      const exists: boolean = this.stateValue.pinnedExternalIds.indexOf(key) >= 0;
      const nextPinned: string[] = exists
        ? this.stateValue.pinnedExternalIds.filter((v: string): boolean => v !== key)
        : capDistinctIds(this.stateValue.pinnedExternalIds.concat([key]));
      await this.commitLocked({
        items: this.stateValue.items,
        pinnedExternalIds: nextPinned,
        completedExternalIds: this.stateValue.completedExternalIds,
        dismissedExternalIds: this.stateValue.dismissedExternalIds,
      });
      return !exists;
    });
  }

  async setExternalCompleted(externalId: string, completed: boolean): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      return this.setExternalCompletedLocked(externalId, completed);
    });
  }

  private async setExternalCompletedLocked(externalId: string, completed: boolean): Promise<boolean> {
    const key: string = externalId.trim();
    if (key.length === 0) return false;
    const exists: boolean = this.stateValue.completedExternalIds.indexOf(key) >= 0;
    if (completed === exists) return completed;
    const nextCompleted: string[] = completed
      ? capDistinctIds(this.stateValue.completedExternalIds.concat([key]))
      : this.stateValue.completedExternalIds.filter((v: string): boolean => v !== key);
    await this.commitLocked({
      items: this.stateValue.items,
      pinnedExternalIds: this.stateValue.pinnedExternalIds,
      completedExternalIds: nextCompleted,
      dismissedExternalIds: this.stateValue.dismissedExternalIds,
    });
    return completed;
  }

  async toggleExternalCompleted(externalId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const key: string = externalId.trim();
      if (key.length === 0) return false;
      const currentlyCompleted: boolean = this.stateValue.completedExternalIds.indexOf(key) >= 0;
      return this.setExternalCompletedLocked(key, !currentlyCompleted);
    });
  }

  async dismissExternal(externalId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const key: string = externalId.trim();
      if (key.length === 0) return false;
      if (this.stateValue.dismissedExternalIds.indexOf(key) >= 0) return false;
      await this.commitLocked({
        items: this.stateValue.items,
        pinnedExternalIds: this.stateValue.pinnedExternalIds.filter((v: string): boolean => v !== key),
        completedExternalIds: this.stateValue.completedExternalIds.filter((v: string): boolean => v !== key),
        dismissedExternalIds: capDistinctIds(this.stateValue.dismissedExternalIds.concat([key])),
      });
      return true;
    });
  }

  async clearCompleted(completedExternalIdsToDismiss: string[] = []): Promise<number> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<number> => {
      const remainingItems: PersonalTodoItem[] = this.stateValue.items.filter(
        (item: PersonalTodoItem): boolean => !isPersonalTodoDoneBucket(item),
      );
      const removedPersonal: number = this.stateValue.items.length - remainingItems.length;
      const dismissSet: Set<string> = new Set<string>(this.stateValue.completedExternalIds);
      for (const raw of completedExternalIdsToDismiss) {
        const clean: string = raw.trim();
        if (clean.length > 0) dismissSet.add(clean);
      }
      const existingDismissed: Set<string> = new Set<string>(this.stateValue.dismissedExternalIds);
      let newlyDismissed: number = 0;
      dismissSet.forEach((id: string): void => {
        if (!existingDismissed.has(id)) newlyDismissed++;
      });
      if (removedPersonal === 0 && newlyDismissed === 0 && this.stateValue.completedExternalIds.length === 0) {
        return 0;
      }
      const nextDismissed: string[] = capDistinctIds(
        this.stateValue.dismissedExternalIds.concat(Array.from(dismissSet)),
      );
      const nextPinned: string[] = this.stateValue.pinnedExternalIds.filter(
        (id: string): boolean => !dismissSet.has(id),
      );
      const nextTombs: Record<string, number> = cloneTombstones(this.stateValue.deletedItemTimestamps);
      for (const item of this.stateValue.items) {
        if (isPersonalTodoDoneBucket(item)) {
          nextTombs[item.id] = this.nextItemTimestamp(item);
        }
      }
      await this.commitLocked({
        items: remainingItems,
        pinnedExternalIds: nextPinned,
        completedExternalIds: [],
        dismissedExternalIds: nextDismissed,
        deletedItemTimestamps: nextTombs,
      });
      return removedPersonal + newlyDismissed;
    });
  }

  private nextItemTimestamp(item: PersonalTodoItem): number {
    return Math.max(this.clock(), Math.max(item.createdAtMs, item.updatedAtMs) + 1);
  }

  async applySyncedTodos(merge: (state: PersonalTodoState) => PersonalTodoLwwMergeResult): Promise<PersonalTodoState> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<PersonalTodoState> => {
      const resolved: PersonalTodoLwwMergeResult = merge(this.snapshot());
      if (resolved.localChanged) {
        await this.commitLocked({
          items: resolved.mergedItems,
          pinnedExternalIds: this.stateValue.pinnedExternalIds,
          completedExternalIds: this.stateValue.completedExternalIds,
          dismissedExternalIds: this.stateValue.dismissedExternalIds,
          deletedItemTimestamps: resolved.mergedTombstones,
        });
      }
      return this.snapshot();
    });
  }

  private async commitLocked(next: PersonalTodoState): Promise<void> {
    const normalized: PersonalTodoState = {
      items: next.items,
      pinnedExternalIds: next.pinnedExternalIds,
      completedExternalIds: next.completedExternalIds,
      dismissedExternalIds: next.dismissedExternalIds,
      deletedItemTimestamps: next.deletedItemTimestamps !== undefined
        ? cloneTombstones(next.deletedItemTimestamps)
        : cloneTombstones(this.stateValue.deletedItemTimestamps),
    };
    if (this.persistence !== null) {
      await this.persistence.writeAtomic(serializePersonalTodoEnvelope(normalized));
    }
    this.stateValue = normalized;
    this.emit();
  }
}

// ===== 常驻免审批工具：todo_add / todo_complete / todo_list =====

export interface PersonalTodoToolsDeps {
  todoStore: PersonalTodoStore;
  conversationId?: string | null;
  sourceLabelProvider?: () => string | null;
}

const textResult = (payload: JsonObject): UIMessagePart[] => [
  { type: 'text', text: JSON.stringify(payload), metadata: null },
];

const ISO8601_WITH_TZ_RE: RegExp = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/;

export const parseTodoIso8601EpochMs = (raw: JsonValue | undefined): number | null => {
  if (typeof raw === 'number' && Number.isFinite(raw) && raw > 0) {
    return Math.floor(raw);
  }
  if (typeof raw !== 'string') return null;
  const trimmed: string = raw.trim();
  if (trimmed.length === 0 || !ISO8601_WITH_TZ_RE.test(trimmed)) return null;
  const parsed: number = Date.parse(trimmed);
  return Number.isFinite(parsed) && parsed > 0 ? Math.floor(parsed) : null;
};

export const formatTodoIso8601EpochMs = (ms: number): string =>
  new Date(Math.floor(ms)).toISOString().replace(/\.\d{3}Z$/, 'Z');

const todoItemToToolJson = (item: PersonalTodoItem): JsonObject => {
  const isDone: boolean = isPersonalTodoDoneBucket(item);
  const out: JsonObject = {
    id: item.id,
    title: item.title,
    kind: isDone ? 'done' : item.kind,
    completed: isDone,
    pinned: item.pinned,
    created_at_ms: item.createdAtMs,
    updated_at_ms: item.updatedAtMs,
  };
  if (item.note.length > 0) out['note'] = item.note;
  if (item.resultSummary.length > 0) out['result_summary'] = item.resultSummary;
  if (item.completedAtMs !== null) out['completed_at_ms'] = item.completedAtMs;
  const dueAtMs: number | null = normalizeOptionalEpochMs(item.dueAtMs);
  if (dueAtMs !== null) {
    out['due_at_ms'] = dueAtMs;
    out['due_at'] = formatTodoIso8601EpochMs(dueAtMs);
  }
  const remindAtMs: number | null = normalizeOptionalEpochMs(item.remindAtMs);
  if (remindAtMs !== null) {
    out['remind_at_ms'] = remindAtMs;
    out['remind_at'] = formatTodoIso8601EpochMs(remindAtMs);
  }
  if (item.sourceLabel !== null && item.sourceLabel.length > 0) out['source_label'] = item.sourceLabel;
  return out;
};

const readInputObj = (input: JsonValue): JsonObject | null =>
  typeof input === 'object' && input !== null && !Array.isArray(input) ? (input as JsonObject) : null;

const readInputBool = (obj: JsonObject | null, key: string, fallback: boolean): boolean => {
  if (obj === null) return fallback;
  const v: JsonValue | undefined = obj[key];
  if (typeof v === 'boolean') return v;
  if (typeof v === 'string') {
    const lower: string = v.trim().toLowerCase();
    if (lower === 'true') return true;
    if (lower === 'false') return false;
  }
  return fallback;
};

export const createPersonalTodoTools = (deps: PersonalTodoToolsDeps): AgentTool[] => {
  const convId: string | null = typeof deps.conversationId === 'string' && deps.conversationId.trim().length > 0
    ? deps.conversationId.trim()
    : null;
  const sourceProvider: () => string | null = deps.sourceLabelProvider ?? ((): null => null);

  const todoAdd: AgentTool = makeAgentTool({
    name: TODO_ADD_TOOL_NAME,
    description: 'Record a clear, human-readable item in the user\'s Tasks inbox: a delegated/pending to-do (kind="todo"), an overlooked follow-up or proactive suggestion (kind="suggested"), or a newly completed substantial task for recap (kind="done" with result_summary).',
    parameters: (): ReturnType<typeof makeInputSchemaObj> => makeInputSchemaObj({
      title: {
        type: 'string',
        description: 'Concise, human-readable summary title (e.g. 核对 GTA VI 发售日并整理历代发售表). Never use raw placeholders like 生成回复 or UUIDs.',
      },
      note: {
        type: 'string',
        description: 'Optional short context, key details, or why this suggestion is worth doing.',
      },
      kind: {
        type: 'string',
        enum: ['todo', 'suggested', 'done'],
        description: 'Item bucket: "todo" (default, active task), "suggested" (overlooked follow-up or worthwhile next action), or "done" (substantial task just completed, filed into recent recap).',
      },
      result_summary: {
        type: 'string',
        description: 'Optional one-line outcome summary when kind="done" so the user can recall what was accomplished at a glance.',
      },
      pinned: {
        type: 'boolean',
        description: 'Optional. Pin urgent or high-priority items to the top. Defaults to false.',
      },
      due_at: {
        type: 'string',
        description: 'Optional ISO8601 deadline or event time with timezone (e.g. 2026-12-13T08:00:00+08:00).',
      },
      remind_at: {
        type: 'string',
        description: 'Optional ISO8601 proactive reminder time with timezone (e.g. 2026-12-12T21:30:00+08:00).',
      },
    }, ['title']),
    needsApproval: false,
    allowsAutoApproval: true,
    systemPrompt: (): string => [
      'Tasks inbox & recap (`todo_add` / `todo_complete` / `todo_list`):',
      '- Use distilled, natural human-readable titles (never raw placeholders or IDs).',
      '- Record with `todo_add(kind="todo")` when the user delegates a concrete task or asks to track/follow up on something; call `todo_complete(..., result_summary=...)` once finished.',
      '- Whenever the user mentions a concrete date, deadline, appointment, or preparation time (e.g. a medical exam requiring fasting the night before), ALWAYS pass structured ISO8601 `due_at` and/or `remind_at` so Amber can remind them on time.',
      '- When you finish a substantial multi-step task directly in chat, you may file a brief recap via `todo_add(kind="done", title=..., result_summary=...)`.',
      '- When you spot a genuinely overlooked follow-up or high-value next action from conversation or memory, surface it via `todo_add(kind="suggested", title=..., note=...)`.',
      '- Never record casual chit-chat or trivial greetings.',
    ].join('\n'),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject | null = readInputObj(input);
      const title: string = obj !== null ? readStringField(obj, 'title').trim() : '';
      if (title.length === 0) {
        return textResult({
          ok: false,
          error: 'invalid_arguments',
          message: '添加待办需要提供非空的清晰人话 title。',
        });
      }
      const note: string = obj !== null ? readStringField(obj, 'note').trim() : '';
      const rawKind: string = obj !== null ? readStringField(obj, 'kind').trim() : '';
      let kind: PersonalTodoKind = 'todo';
      if (rawKind.length > 0) {
        const parsed: PersonalTodoKind | null = parsePersonalTodoKind(rawKind);
        if (parsed === null) {
          return textResult({
            ok: false,
            error: 'invalid_kind',
            message: 'kind 仅支持 todo、suggested 或 done。',
          });
        }
        kind = parsed;
      }
      const resultSummary: string = obj !== null
        ? (readStringField(obj, 'result_summary').trim() || readStringField(obj, 'resultSummary').trim())
        : '';
      const pinned: boolean = readInputBool(obj, 'pinned', false);
      const rawDueAt: JsonValue | undefined = obj !== null
        ? (obj['due_at'] !== undefined ? obj['due_at'] : (obj['dueAt'] !== undefined ? obj['dueAt'] : obj['due_at_ms']))
        : undefined;
      let dueAtMs: number | null = null;
      if (rawDueAt !== undefined && rawDueAt !== null) {
        const parsedDue: number | null = parseTodoIso8601EpochMs(rawDueAt);
        if (parsedDue === null) {
          return textResult({
            ok: false,
            error: 'invalid_arguments',
            message: 'due_at 必须是带时区的 ISO8601 时间（例如 2026-12-13T08:00:00+08:00）。',
          });
        }
        dueAtMs = parsedDue;
      }
      const rawRemindAt: JsonValue | undefined = obj !== null
        ? (obj['remind_at'] !== undefined ? obj['remind_at'] : (obj['remindAt'] !== undefined ? obj['remindAt'] : obj['remind_at_ms']))
        : undefined;
      let remindAtMs: number | null = null;
      if (rawRemindAt !== undefined && rawRemindAt !== null) {
        const parsedRemind: number | null = parseTodoIso8601EpochMs(rawRemindAt);
        if (parsedRemind === null) {
          return textResult({
            ok: false,
            error: 'invalid_arguments',
            message: 'remind_at 必须是带时区的 ISO8601 时间（例如 2026-12-12T21:30:00+08:00）。',
          });
        }
        remindAtMs = parsedRemind;
      }
      try {
        const sourceRaw: string | null = sourceProvider();
        const created: PersonalTodoItem = await deps.todoStore.add({
          title,
          note,
          kind,
          resultSummary,
          pinned,
          dueAtMs,
          remindAtMs,
          conversationId: convId,
          sourceLabel: sourceRaw !== null && sourceRaw.trim().length > 0 ? sourceRaw.trim() : null,
        });
        return textResult({
          ok: true,
          status: isPersonalTodoDoneBucket(created) ? 'recorded_done' : 'added',
          todo: todoItemToToolJson(created),
        });
      } catch (err) {
        const msg: string = err instanceof Error ? err.message : '未能保存该待办事项。';
        return textResult({ ok: false, error: 'storage_error', message: msg });
      }
    },
  });

  const todoComplete: AgentTool = makeAgentTool({
    name: TODO_COMPLETE_TOOL_NAME,
    description: 'Mark an existing to-do item as completed (with an optional one-line result_summary for recap) or reopen it by setting completed=false.',
    parameters: (): ReturnType<typeof makeInputSchemaObj> => makeInputSchemaObj({
      id: { type: 'string', description: 'Exact todo id returned by todo_add or todo_list.' },
      title: { type: 'string', description: 'Todo title (exact or keyword match) when id is not handy.' },
      completed: { type: 'boolean', description: 'Defaults to true. Set false to reopen a completed item.' },
      result_summary: { type: 'string', description: 'Optional concise outcome summary shown in the recent recap.' },
    }, []),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject | null = readInputObj(input);
      const id: string = obj !== null ? readStringField(obj, 'id').trim() : '';
      const title: string = obj !== null ? readStringField(obj, 'title').trim() : '';
      if (id.length === 0 && title.length === 0) {
        return textResult({
          ok: false,
          error: 'invalid_arguments',
          message: '请提供待办的 id 或 title。',
        });
      }
      const completed: boolean = readInputBool(obj, 'completed', true);
      const resultSummary: string = obj !== null
        ? (readStringField(obj, 'result_summary').trim() || readStringField(obj, 'resultSummary').trim())
        : '';
      try {
        const updated: PersonalTodoItem | null = await deps.todoStore.completeByQuery({
          id: id.length > 0 ? id : null,
          title: title.length > 0 ? title : null,
          completed,
          resultSummary: resultSummary.length > 0 ? resultSummary : null,
        });
        if (updated === null) {
          return textResult({
            ok: false,
            error: 'not_found',
            message: '未找到匹配的待办事项，请先调用 todo_list 核对。',
          });
        }
        return textResult({
          ok: true,
          status: isPersonalTodoDoneBucket(updated) ? 'completed' : 'reopened',
          todo: todoItemToToolJson(updated),
        });
      } catch (err) {
        const msg: string = err instanceof Error ? err.message : '更新待办状态失败。';
        return textResult({ ok: false, error: 'storage_error', message: msg });
      }
    },
  });

  const todoList: AgentTool = makeAgentTool({
    name: TODO_LIST_TOOL_NAME,
    description: 'List items in the user\'s Tasks inbox (active to-dos, suggestions, and optionally recently completed recap items).',
    parameters: (): ReturnType<typeof makeInputSchemaObj> => makeInputSchemaObj({
      include_completed: {
        type: 'boolean',
        description: 'Optional. Include completed recap items. Defaults to false.',
      },
      kind: {
        type: 'string',
        description: 'Optional filter: "todo", "suggested", "done", or "all".',
      },
    }, []),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      await deps.todoStore.ensureLoaded();
      const obj: JsonObject | null = readInputObj(input);
      const includeCompleted: boolean = readInputBool(
        obj,
        'include_completed',
        readInputBool(obj, 'includeCompleted', false),
      );
      const kindRaw: string = obj !== null ? readStringField(obj, 'kind').trim().toLowerCase() : '';
      const kindFilter: PersonalTodoKind | null = kindRaw.length > 0 && kindRaw !== 'all'
        ? parsePersonalTodoKind(kindRaw)
        : null;
      const all: PersonalTodoItem[] = deps.todoStore.list();
      const filtered: PersonalTodoItem[] = all
        .filter((item: PersonalTodoItem): boolean => {
          const done: boolean = isPersonalTodoDoneBucket(item);
          if (kindFilter === 'todo') return !done && item.kind === 'todo';
          if (kindFilter === 'suggested') return !done && item.kind === 'suggested';
          if (kindFilter === 'done') return done;
          return includeCompleted || !done;
        })
        .sort((a: PersonalTodoItem, b: PersonalTodoItem): number => {
          if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
          return b.updatedAtMs - a.updatedAtMs;
        });

      let activeCount: number = 0;
      let suggestedCount: number = 0;
      let completedCount: number = 0;
      for (const item of all) {
        if (isPersonalTodoDoneBucket(item)) completedCount++;
        else if (item.kind === 'suggested') suggestedCount++;
        else activeCount++;
      }

      return textResult({
        ok: true,
        status: 'ok',
        active_todo_count: activeCount,
        suggested_count: suggestedCount,
        completed_count: completedCount,
        todos: filtered.map((item: PersonalTodoItem): JsonObject => todoItemToToolJson(item)),
      });
    },
  });

  return [todoAdd, todoComplete, todoList];
};

// ===== Action Inbox 投影与零调试噪音清洗 =====

export type TaskInboxEntryKind =
  | 'personal_todo'
  | 'personal_suggestion'
  | 'personal_done'
  | 'cloud_task'
  | 'mac_task'
  | 'local_task'
  | 'sub_agent_task';

export type TaskInboxStatusTone = 'neutral' | 'running' | 'attention' | 'failed' | 'done';

export interface ExternalTaskProjectionInput {
  externalId: string;
  kind: 'cloud_task' | 'mac_task' | 'local_task' | 'sub_agent_task';
  title: string;
  endpointLabel: string;
  conversationId: string;
  status: 'running' | 'blocked' | 'failed' | 'completed' | 'cancelled';
  progressText?: string;
  resultText?: string;
  updatedAtMs: number;
}

export interface TaskInboxEntry {
  id: string;
  rawId: string;
  isExternal: boolean;
  kind: TaskInboxEntryKind;
  title: string;
  subtitle: string | null;
  statusBadge: string | null;
  statusTone: TaskInboxStatusTone;
  sourceLabel: string | null;
  conversationId: string | null;
  pinned: boolean;
  completed: boolean;
  canToggleComplete: boolean;
  sortTimestampMs: number;
  dueAtMs?: number | null;
  remindAtMs?: number | null;
  todoItem: PersonalTodoItem | null;
}

export interface TaskInboxProjection {
  activeItems: TaskInboxEntry[];
  suggestedItems: TaskInboxEntry[];
  recentDoneItems: TaskInboxEntry[];
  badgeCount: number;
  attentionCount: number;
  completedExternalIdsInView: string[];
}

export interface BuildTaskInboxProjectionParams {
  todoState: PersonalTodoState;
  externalTasks: ExternalTaskProjectionInput[];
  mainConversationId?: string;
  specialistBots?: SpecialistBot[];
}

const UUID_FULL_RE: RegExp = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
const UUID_INLINE_RE: RegExp = /[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/;
const INTERNAL_ID_RE: RegExp = /^(?:work|task|run|conv|msg|subagent)[_:-][a-zA-Z0-9_-]{6,}$/i;
const PLACEHOLDER_TITLES: ReadonlyArray<string> = [
  '生成回复',
  'generate reply',
  'generating reply',
  'generation',
  'reply',
];
const RAW_DEBUG_NOISE_TOKENS: ReadonlyArray<string> = [
  'socket timeout',
  'timeout has expired',
  '[url=',
  'http://',
  'https://',
  'exception',
  'stacktrace',
  'generation ·',
  'terminal ·',
  'cleanup',
  '可取消:',
  '可取消：',
  'java.',
  'kotlin.',
  'kotlinx.',
  'error:',
  'at com.',
  'work:',
  '[received]',
  '[consumed]',
  '[queued]',
];

export const isPlaceholderTaskTitle = (raw: string | null | undefined): boolean => {
  const trimmed: string = typeof raw === 'string' ? raw.trim() : '';
  if (trimmed.length === 0) return true;
  if (PLACEHOLDER_TITLES.indexOf(trimmed.toLowerCase()) >= 0) return true;
  if (UUID_FULL_RE.test(trimmed)) return true;
  if (INTERNAL_ID_RE.test(trimmed)) return true;
  return false;
};

export const sanitizeExternalTaskDisplayText = (
  raw: string | null | undefined,
  maxLength: number = 96,
): string | null => {
  const collapsed: string = typeof raw === 'string' ? raw.trim().replace(/\s+/g, ' ') : '';
  if (collapsed.length === 0) return null;
  const lower: string = collapsed.toLowerCase();
  for (const token of RAW_DEBUG_NOISE_TOKENS) {
    if (lower.includes(token)) return null;
  }
  if (UUID_INLINE_RE.test(collapsed)) return null;
  if (INTERNAL_ID_RE.test(collapsed)) return null;
  if (collapsed.length <= maxLength) return collapsed;
  return `${collapsed.substring(0, Math.max(1, maxLength - 1)).trimEnd()}…`;
};

export const resolveReadableConversationSource = (
  conversationId: string | null | undefined,
  mainConversationId: string,
  specialistBots: SpecialistBot[],
  fallbackLabel?: string | null,
): string | null => {
  const cleanConvId: string = typeof conversationId === 'string' ? conversationId.trim() : '';
  if (cleanConvId.length > 0) {
    const bot: SpecialistBot | undefined = specialistBots.find(
      (b: SpecialistBot): boolean => b.conversationId === cleanConvId,
    );
    if (bot !== undefined) return bot.name;
    if (mainConversationId.trim().length > 0 && cleanConvId === mainConversationId.trim()) {
      return '主对话';
    }
  }
  const fb: string = typeof fallbackLabel === 'string' ? fallbackLabel.trim() : '';
  return fb.length > 0 && !isPlaceholderTaskTitle(fb) ? fb : null;
};

const compareInboxEntries = (a: TaskInboxEntry, b: TaskInboxEntry): number => {
  if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
  return b.sortTimestampMs - a.sortTimestampMs;
};

export const buildTaskInboxProjection = (params: BuildTaskInboxProjectionParams): TaskInboxProjection => {
  const todoState: PersonalTodoState = params.todoState;
  const mainConvId: string = (params.mainConversationId ?? '').trim();
  const bots: SpecialistBot[] = params.specialistBots ?? [];

  const pinnedExtSet: Set<string> = new Set<string>(todoState.pinnedExternalIds);
  const completedExtSet: Set<string> = new Set<string>(todoState.completedExternalIds);
  const dismissedExtSet: Set<string> = new Set<string>(todoState.dismissedExternalIds);

  const activeList: TaskInboxEntry[] = [];
  const suggestedList: TaskInboxEntry[] = [];
  const doneList: TaskInboxEntry[] = [];
  const completedExternalIds: string[] = [];
  let attentionCount: number = 0;

  // 1. Personal todos, proactive suggestions, and recorded recap items.
  for (const item of todoState.items) {
    if (isPlaceholderTaskTitle(item.title)) continue;
    const convId: string | null = item.conversationId !== null && item.conversationId.trim().length > 0
      ? item.conversationId.trim()
      : null;
    const resolvedSource: string | null = resolveReadableConversationSource(
      convId, mainConvId, bots, item.sourceLabel,
    );
    const itemDueAtMs: number | null = normalizeOptionalEpochMs(item.dueAtMs);
    const itemRemindAtMs: number | null = normalizeOptionalEpochMs(item.remindAtMs);
    if (isPersonalTodoDoneBucket(item)) {
      const summaryRaw: string = item.resultSummary.trim().length > 0 ? item.resultSummary.trim() : item.note.trim();
      doneList.push({
        id: `todo:${item.id}`,
        rawId: item.id,
        isExternal: false,
        kind: 'personal_done',
        title: item.title,
        subtitle: summaryRaw.length > 0 ? summaryRaw : null,
        statusBadge: null,
        statusTone: 'done',
        sourceLabel: resolvedSource,
        conversationId: convId,
        pinned: item.pinned,
        completed: true,
        canToggleComplete: true,
        sortTimestampMs: item.completedAtMs ?? item.updatedAtMs,
        dueAtMs: itemDueAtMs,
        remindAtMs: itemRemindAtMs,
        todoItem: item,
      });
    } else if (item.kind === 'suggested') {
      const noteClean: string = item.note.trim();
      suggestedList.push({
        id: `todo:${item.id}`,
        rawId: item.id,
        isExternal: false,
        kind: 'personal_suggestion',
        title: item.title,
        subtitle: noteClean.length > 0 ? noteClean : null,
        statusBadge: null,
        statusTone: 'neutral',
        sourceLabel: resolvedSource,
        conversationId: convId,
        pinned: item.pinned,
        completed: false,
        canToggleComplete: true,
        sortTimestampMs: item.updatedAtMs,
        dueAtMs: itemDueAtMs,
        remindAtMs: itemRemindAtMs,
        todoItem: item,
      });
    } else {
      const noteClean: string = item.note.trim();
      activeList.push({
        id: `todo:${item.id}`,
        rawId: item.id,
        isExternal: false,
        kind: 'personal_todo',
        title: item.title,
        subtitle: noteClean.length > 0 ? noteClean : null,
        statusBadge: null,
        statusTone: 'neutral',
        sourceLabel: resolvedSource,
        conversationId: convId,
        pinned: item.pinned,
        completed: false,
        canToggleComplete: true,
        sortTimestampMs: item.updatedAtMs,
        dueAtMs: itemDueAtMs,
        remindAtMs: itemRemindAtMs,
        todoItem: item,
      });
    }
  }

  // 2. External Cloud / Mac / Local / SubAgent tasks.
  const seenExternal: Set<string> = new Set<string>();
  for (const task of params.externalTasks) {
    const extId: string = task.externalId.trim();
    if (extId.length === 0 || seenExternal.has(extId)) continue;
    seenExternal.add(extId);
    if (dismissedExtSet.has(extId)) continue;
    if (isPlaceholderTaskTitle(task.title)) continue;
    if (task.status === 'cancelled') continue;

    const isNaturallyCompleted: boolean = task.status === 'completed';
    const isUserCompleted: boolean = completedExtSet.has(extId);
    const isCompleted: boolean = isNaturallyCompleted || isUserCompleted;
    const isPinned: boolean = pinnedExtSet.has(extId);
    const convId: string | null = task.conversationId.trim().length > 0 ? task.conversationId.trim() : null;
    const convLabel: string | null = resolveReadableConversationSource(convId, mainConvId, bots, null);
    const sourceLabel: string = task.kind === 'sub_agent_task'
      ? (convLabel !== null && convLabel !== '主对话' ? `${convLabel} · 子代理` : '子代理')
      : (convLabel !== null && convLabel !== '主对话' ? convLabel : task.endpointLabel);

    if (isCompleted) {
      completedExternalIds.push(extId);
      doneList.push({
        id: extId,
        rawId: extId,
        isExternal: true,
        kind: task.kind,
        title: task.title.trim(),
        subtitle: sanitizeExternalTaskDisplayText(task.resultText),
        statusBadge: null,
        statusTone: 'done',
        sourceLabel,
        conversationId: convId,
        pinned: isPinned,
        completed: true,
        canToggleComplete: !isNaturallyCompleted,
        sortTimestampMs: task.updatedAtMs,
        todoItem: null,
      });
    } else {
      let badge: string = '进行中';
      let tone: TaskInboxStatusTone = 'running';
      let subtitle: string = sanitizeExternalTaskDisplayText(task.progressText) ?? '正在处理中…';
      if (task.status === 'failed') {
        badge = '未能完成';
        tone = 'failed';
        subtitle = convId === null ? '未能完成 · 可左滑清理' : '未能完成 · 可点此查看或左滑清理';
        attentionCount++;
      } else if (task.status === 'blocked') {
        badge = '待确认';
        tone = 'attention';
        subtitle = convId === null ? '等你确认一下' : '等你确认一下 · 点此查看';
        attentionCount++;
      }
      activeList.push({
        id: extId,
        rawId: extId,
        isExternal: true,
        kind: task.kind,
        title: task.title.trim(),
        subtitle,
        statusBadge: badge,
        statusTone: tone,
        sourceLabel,
        conversationId: convId,
        pinned: isPinned,
        completed: false,
        canToggleComplete: true,
        sortTimestampMs: task.updatedAtMs,
        todoItem: null,
      });
    }
  }

  activeList.sort(compareInboxEntries);
  suggestedList.sort(compareInboxEntries);
  doneList.sort(compareInboxEntries);

  return {
    activeItems: activeList,
    suggestedItems: suggestedList,
    recentDoneItems: doneList,
    badgeCount: activeList.length,
    attentionCount,
    completedExternalIdsInView: completedExternalIds,
  };
};

export const computeTaskInboxBadgeCount = (params: BuildTaskInboxProjectionParams): number =>
  buildTaskInboxProjection(params).badgeCount;

export const formatRelativeTaskTime = (timestampMs: number, nowMs: number = Date.now()): string => {
  if (!Number.isFinite(timestampMs) || timestampMs <= 0) return '';
  const diff: number = Math.max(0, nowMs - timestampMs);
  if (diff < 60_000) return '刚刚';
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`;
  if (diff < 86_400_000) return `${Math.floor(diff / 3_600_000)} 小时前`;
  if (diff < 172_800_000) return '昨天';
  if (diff < 7 * 86_400_000) return `${Math.floor(diff / 86_400_000)} 天前`;
  const d: Date = new Date(timestampMs);
  return `${d.getMonth() + 1}/${d.getDate()}`;
};

const pad2 = (n: number): string => (n < 10 ? `0${n}` : `${n}`);

export const isTodoOverdue = (
  dueAtMs: number | null | undefined,
  completed: boolean,
  nowMs: number = Date.now(),
): boolean => {
  if (completed) return false;
  const due: number | null = normalizeOptionalEpochMs(dueAtMs);
  return due !== null && due < nowMs;
};

export const formatTodoDeadlineLabel = (
  dueAtMs: number | null | undefined,
  remindAtMs: number | null | undefined = null,
  completed: boolean = false,
  nowMs: number = Date.now(),
): string => {
  const due: number | null = normalizeOptionalEpochMs(dueAtMs);
  const remind: number | null = normalizeOptionalEpochMs(remindAtMs);
  const target: number | null = due ?? remind;
  if (target === null) return '';

  const d: Date = new Date(target);
  const nowDate: Date = new Date(nowMs);
  const startOfToday: number = new Date(nowDate.getFullYear(), nowDate.getMonth(), nowDate.getDate()).getTime();
  const startOfTargetDay: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const dayOffset: number = Math.round((startOfTargetDay - startOfToday) / 86_400_000);
  const hm: string = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  const datePart: string = dayOffset === 0
    ? '今天'
    : (dayOffset === 1
      ? '明天'
      : (dayOffset === -1 ? '昨天' : `${d.getMonth() + 1}/${d.getDate()}`));

  if (due !== null) {
    if (!completed && due < nowMs) {
      return `已逾期 · ${datePart} ${hm}`;
    }
    return `${datePart} ${hm} 截止`;
  }
  return `${datePart} ${hm} 提醒`;
};
