// personal_todo_sync.ts — #5 PersonalTodo 增量 LWW 同步引擎 + /v2/rules 规则卡片契约
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、零 SDK 依赖。

import type { PersonalTodoItem, PersonalTodoKind } from './personal_todo.ts';
import {
  TODO_MAX_NOTE_LENGTH,
  TODO_MAX_STORED_ITEMS,
  TODO_MAX_TITLE_LENGTH,
  isPersonalTodoDoneBucket,
  sanitizeTodoMultiLine,
  sanitizeTodoSingleLine,
} from './personal_todo.ts';

export type SyncTodoStatus = 'open' | 'done' | 'archived';

export interface SyncTodoItem {
  id: string;
  title: string;
  notes?: string;
  status: SyncTodoStatus;
  dueAtMs?: number;
  remindAtMs?: number;
  priority?: number;
  sourceDeviceId?: string;
  updatedAtMs: number;
  deletedAtMs?: number;
}

export interface TodoSyncListResponse {
  items: SyncTodoItem[];
  serverTimeMs: number;
}

export interface TodoSyncBatchRequest {
  items: SyncTodoItem[];
}

export interface TodoSyncBatchResponse {
  items: SyncTodoItem[];
  mergedCount: number;
  serverTimeMs: number;
}

export interface RawSyncTodoItem {
  id?: string;
  title?: string;
  notes?: string;
  status?: string;
  dueAtMs?: number;
  remindAtMs?: number;
  priority?: number;
  sourceDeviceId?: string;
  updatedAtMs?: number;
  deletedAtMs?: number;
}

export interface RawTodoSyncListResponse {
  items?: RawSyncTodoItem[];
  serverTimeMs?: number;
}

export interface RawTodoSyncBatchResponse {
  items?: RawSyncTodoItem[];
  mergedCount?: number;
  serverTimeMs?: number;
}

export interface PersonalTodoLwwMergeResult {
  mergedItems: PersonalTodoItem[];
  mergedTombstones: Record<string, number>;
  toPush: SyncTodoItem[];
  localChanged: boolean;
}

export type ProceduralRuleStatus = 'proposed' | 'active' | 'archived' | 'revoked';

export interface ProceduralRuleItem {
  id: string;
  title: string;
  instruction: string;
  scope: string;
  sourceEventId: string;
  status: ProceduralRuleStatus;
  hitCount: number;
  createdAt: number;
  updatedAt: number;
}

export interface ProceduralRuleListResponse {
  rules: ProceduralRuleItem[];
  activeCount: number;
  proposedCount: number;
}

export interface RawProceduralRuleItem {
  id?: string;
  title?: string;
  instruction?: string;
  scope?: string;
  sourceEventId?: string;
  status?: string;
  hitCount?: number;
  createdAt?: number;
  updatedAt?: number;
}

export interface RawProceduralRuleListResponse {
  rules?: RawProceduralRuleItem[];
  activeCount?: number;
  proposedCount?: number;
}

const normalizeTodoStatus = (raw: string | undefined): SyncTodoStatus => {
  const clean: string = typeof raw === 'string' ? raw.trim().toLowerCase() : '';
  if (clean === 'done' || clean === 'completed') return 'done';
  if (clean === 'archived') return 'archived';
  return 'open';
};

export const normalizeSyncTodoItem = (raw: RawSyncTodoItem | null | undefined): SyncTodoItem | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const id: string = typeof raw.id === 'string' ? raw.id.trim() : '';
  if (id.length === 0) return null;
  const deletedAtMs: number | undefined =
    typeof raw.deletedAtMs === 'number' && Number.isFinite(raw.deletedAtMs) && raw.deletedAtMs > 0
      ? Math.floor(raw.deletedAtMs)
      : undefined;
  const titleRaw: string = typeof raw.title === 'string' ? raw.title : '';
  const title: string = sanitizeTodoSingleLine(titleRaw, TODO_MAX_TITLE_LENGTH);
  if (title.length === 0 && deletedAtMs === undefined) return null;
  const updatedAtMs: number = typeof raw.updatedAtMs === 'number' && Number.isFinite(raw.updatedAtMs) && raw.updatedAtMs >= 0
    ? Math.floor(raw.updatedAtMs)
    : (deletedAtMs ?? 0);

  const item: SyncTodoItem = {
    id,
    title: title.length > 0 ? title : '已删除待办',
    status: normalizeTodoStatus(raw.status),
    updatedAtMs,
  };
  if (typeof raw.notes === 'string' && raw.notes.trim().length > 0) {
    item.notes = sanitizeTodoMultiLine(raw.notes, TODO_MAX_NOTE_LENGTH);
  }
  if (typeof raw.dueAtMs === 'number' && Number.isFinite(raw.dueAtMs) && raw.dueAtMs > 0) {
    item.dueAtMs = Math.floor(raw.dueAtMs);
  }
  if (typeof raw.remindAtMs === 'number' && Number.isFinite(raw.remindAtMs) && raw.remindAtMs > 0) {
    item.remindAtMs = Math.floor(raw.remindAtMs);
  }
  if (typeof raw.priority === 'number' && Number.isFinite(raw.priority)) {
    item.priority = Math.floor(raw.priority);
  }
  if (typeof raw.sourceDeviceId === 'string' && raw.sourceDeviceId.trim().length > 0) {
    item.sourceDeviceId = raw.sourceDeviceId.trim();
  }
  if (deletedAtMs !== undefined) {
    item.deletedAtMs = deletedAtMs;
  }
  return item;
};

export const normalizeTodoSyncListResponse = (
  raw: RawTodoSyncListResponse | null | undefined,
): TodoSyncListResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { items: [], serverTimeMs: 0 };
  }
  const items: SyncTodoItem[] = [];
  if (Array.isArray(raw.items)) {
    for (let i: number = 0; i < raw.items.length; i++) {
      const normalized: SyncTodoItem | null = normalizeSyncTodoItem(raw.items[i]);
      if (normalized !== null) items.push(normalized);
    }
  }
  const serverTimeMs: number = typeof raw.serverTimeMs === 'number' && Number.isFinite(raw.serverTimeMs) && raw.serverTimeMs >= 0
    ? Math.floor(raw.serverTimeMs)
    : 0;
  return { items, serverTimeMs };
};

export const normalizeTodoSyncBatchResponse = (
  raw: RawTodoSyncBatchResponse | null | undefined,
): TodoSyncBatchResponse => {
  const base: TodoSyncListResponse = normalizeTodoSyncListResponse(raw);
  const mergedCount: number = raw !== null && raw !== undefined
    && typeof raw.mergedCount === 'number' && Number.isFinite(raw.mergedCount) && raw.mergedCount >= 0
    ? Math.floor(raw.mergedCount)
    : base.items.length;
  return {
    items: base.items,
    mergedCount,
    serverTimeMs: base.serverTimeMs,
  };
};

export const personalTodoToSyncItem = (
  item: PersonalTodoItem,
  sourceDeviceId?: string,
  remote?: SyncTodoItem,
): SyncTodoItem => {
  const status: SyncTodoStatus = isPersonalTodoDoneBucket(item)
    ? (remote?.status === 'archived' ? 'archived' : 'done') : 'open';
  const out: SyncTodoItem = {
    id: item.id,
    title: sanitizeTodoSingleLine(item.title, TODO_MAX_TITLE_LENGTH),
    status,
    updatedAtMs: Math.max(item.updatedAtMs, item.createdAtMs),
  };
  if (item.note.trim().length > 0) {
    out.notes = sanitizeTodoMultiLine(item.note, TODO_MAX_NOTE_LENGTH);
  }
  if (item.pinned) {
    out.priority = Math.max(1, remote?.priority ?? 0);
  }
  if (typeof item.dueAtMs === 'number' && Number.isFinite(item.dueAtMs) && item.dueAtMs > 0) {
    out.dueAtMs = Math.floor(item.dueAtMs);
  } else if (remote?.dueAtMs !== undefined) {
    out.dueAtMs = remote.dueAtMs;
  }
  if (typeof item.remindAtMs === 'number' && Number.isFinite(item.remindAtMs) && item.remindAtMs > 0) {
    out.remindAtMs = Math.floor(item.remindAtMs);
  } else if (remote?.remindAtMs !== undefined) {
    out.remindAtMs = remote.remindAtMs;
  }
  if (sourceDeviceId !== undefined && sourceDeviceId.trim().length > 0) {
    out.sourceDeviceId = sourceDeviceId.trim();
  }
  return out;
};

export const syncTodoToPersonalTodo = (
  remote: SyncTodoItem,
  existing?: PersonalTodoItem,
): PersonalTodoItem => {
  const completed: boolean = remote.status === 'done' || remote.status === 'archived';
  let kind: PersonalTodoKind = completed ? 'done' : 'todo';
  if (!completed && existing !== undefined && existing.kind === 'suggested') {
    kind = 'suggested';
  }
  const updatedAtMs: number = remote.updatedAtMs;
  const createdAtMs: number = existing !== undefined && existing.createdAtMs > 0
    ? existing.createdAtMs
    : updatedAtMs;
  const completedAtMs: number | null = completed
    ? (existing?.completedAtMs ?? updatedAtMs)
    : null;
  const localModified: number = existing !== undefined ? Math.max(existing.updatedAtMs, existing.createdAtMs) : 0;
  const dueAtMs: number | null = remote.dueAtMs !== undefined
    ? remote.dueAtMs
    : (updatedAtMs === localModified ? (existing?.dueAtMs ?? null) : null);
  const remindAtMs: number | null = remote.remindAtMs !== undefined
    ? remote.remindAtMs
    : (existing?.remindAtMs ?? null);
  return {
    id: remote.id,
    title: sanitizeTodoSingleLine(remote.title, TODO_MAX_TITLE_LENGTH),
    note: sanitizeTodoMultiLine(remote.notes ?? '', TODO_MAX_NOTE_LENGTH),
    kind,
    completed,
    pinned: (remote.priority ?? 0) > 0,
    resultSummary: existing?.resultSummary ?? '',
    createdAtMs,
    updatedAtMs,
    completedAtMs,
    dueAtMs,
    remindAtMs,
    conversationId: existing?.conversationId ?? null,
    sourceLabel: existing?.sourceLabel ?? '跨端同步',
  };
};

const todoEquivalent = (a: PersonalTodoItem, b: PersonalTodoItem): boolean =>
  a.id === b.id
  && a.title === b.title
  && a.note === b.note
  && a.kind === b.kind
  && a.completed === b.completed
  && a.pinned === b.pinned
  && (a.dueAtMs ?? null) === (b.dueAtMs ?? null)
  && (a.remindAtMs ?? null) === (b.remindAtMs ?? null)
  && a.updatedAtMs === b.updatedAtMs;

const deletedTodoForSync = (
  id: string, title: string, timestamp: number, sourceDeviceId?: string,
): SyncTodoItem => ({
  id, title, status: 'archived', updatedAtMs: timestamp, deletedAtMs: timestamp, sourceDeviceId,
});

/**
 * 纯 LWW（Last-Write-Wins）待办双向合并引擎：
 * - 按 updatedAtMs（及 deletedAtMs 软删除时间戳）裁决新旧；
 * - 远端更新胜出 → 更新/软删本地；
 * - 本地更新胜出（或服务端快照中不存在）→ 纳入 toPush 批量上报。
 */
export const mergePersonalTodosLww = (
  localItems: PersonalTodoItem[],
  localTombstones: Record<string, number>,
  remoteItems: SyncTodoItem[],
  sourceDeviceId?: string,
): PersonalTodoLwwMergeResult => {
  const localById: Map<string, PersonalTodoItem> = new Map<string, PersonalTodoItem>();
  for (let i: number = 0; i < localItems.length; i++) {
    localById.set(localItems[i].id, localItems[i]);
  }
  const remoteById: Map<string, SyncTodoItem> = new Map<string, SyncTodoItem>();
  for (let i: number = 0; i < remoteItems.length; i++) {
    const r: SyncTodoItem = remoteItems[i];
    const prev: SyncTodoItem | undefined = remoteById.get(r.id);
    const timestamp: number = Math.max(r.updatedAtMs, r.deletedAtMs ?? 0);
    const previousTimestamp: number = prev === undefined ? -1 : Math.max(prev.updatedAtMs, prev.deletedAtMs ?? 0);
    if (timestamp > previousTimestamp || (timestamp === previousTimestamp && r.deletedAtMs !== undefined)) {
      remoteById.set(r.id, r);
    }
  }

  const allIds: Set<string> = new Set<string>();
  localById.forEach((_v: PersonalTodoItem, k: string): void => { allIds.add(k); });
  remoteById.forEach((_v: SyncTodoItem, k: string): void => { allIds.add(k); });
  const localTombKeys: string[] = Object.keys(localTombstones);
  for (let i: number = 0; i < localTombKeys.length; i++) {
    allIds.add(localTombKeys[i]);
  }

  const mergedItems: PersonalTodoItem[] = [];
  const mergedTombstones: Record<string, number> = {};
  const toPush: SyncTodoItem[] = [];
  let localChanged: boolean = false;

  const idList: string[] = Array.from(allIds);
  for (let i: number = 0; i < idList.length; i++) {
    const id: string = idList[i];
    const local: PersonalTodoItem | undefined = localById.get(id);
    const localDelTs: number = typeof localTombstones[id] === 'number' && Number.isFinite(localTombstones[id])
      ? Math.floor(localTombstones[id])
      : 0;
    const remote: SyncTodoItem | undefined = remoteById.get(id);
    const localUpdated: number = local !== undefined ? Math.max(local.updatedAtMs, local.createdAtMs) : 0;
    const localIsDeleted: boolean = local === undefined && localDelTs > 0;
    const localTs: number = localIsDeleted ? localDelTs : localUpdated;

    if (remote === undefined) {
      if (localIsDeleted) {
        mergedTombstones[id] = localDelTs;
        toPush.push(deletedTodoForSync(id, '已删除待办', localDelTs, sourceDeviceId));
      } else if (local !== undefined) {
        mergedItems.push(local);
        toPush.push(personalTodoToSyncItem(local, sourceDeviceId));
      }
      continue;
    }

    const remoteIsDeleted: boolean = remote.deletedAtMs !== undefined && remote.deletedAtMs > 0;
    const remoteTs: number = remoteIsDeleted
      ? Math.max(remote.updatedAtMs, remote.deletedAtMs ?? 0)
      : remote.updatedAtMs;

    if (remoteIsDeleted) {
      if (local !== undefined && localTs > remoteTs) {
        // 本地比远端软删更新，保留本地并回推
        mergedItems.push(local);
        toPush.push(personalTodoToSyncItem(local, sourceDeviceId, remote));
      } else {
        mergedTombstones[id] = Math.max(remoteTs, localDelTs);
        if (localDelTs > remoteTs) {
          toPush.push(deletedTodoForSync(id, remote.title, localDelTs, sourceDeviceId));
        }
        if (local !== undefined || localDelTs < mergedTombstones[id]) {
          localChanged = true;
        }
      }
      continue;
    }

    // 远端是活跃待办
    if (localIsDeleted) {
      if (localDelTs >= remoteTs) {
        mergedTombstones[id] = localDelTs;
        toPush.push(deletedTodoForSync(id, remote.title, localDelTs, sourceDeviceId));
      } else {
        // 远端更新于本地删除之后，恢复该条目
        const restored: PersonalTodoItem = syncTodoToPersonalTodo(remote);
        mergedItems.push(restored);
        localChanged = true;
      }
      continue;
    }

    if (local === undefined) {
      mergedItems.push(syncTodoToPersonalTodo(remote));
      localChanged = true;
      continue;
    }

    // The server keeps the committed active version on equal timestamps.
    if (remoteTs >= localTs) {
      const next: PersonalTodoItem = syncTodoToPersonalTodo(remote, local);
      mergedItems.push(next);
      if (!todoEquivalent(local, next)) localChanged = true;
    } else {
      mergedItems.push(local);
      toPush.push(personalTodoToSyncItem(local, sourceDeviceId, remote));
    }
  }

  mergedItems.sort((a: PersonalTodoItem, b: PersonalTodoItem): number => b.updatedAtMs - a.updatedAtMs);
  const cappedItems: PersonalTodoItem[] = mergedItems.slice(0, TODO_MAX_STORED_ITEMS);
  return {
    mergedItems: cappedItems,
    mergedTombstones,
    toPush,
    localChanged,
  };
};

// ── /v2/rules 规则卡片归一化与同步摘要 ──

const normalizeProceduralRuleStatus = (raw: string | undefined): ProceduralRuleStatus => {
  const clean: string = typeof raw === 'string' ? raw.trim().toLowerCase() : '';
  if (clean === 'active') return 'active';
  if (clean === 'archived') return 'archived';
  if (clean === 'revoked') return 'revoked';
  return 'proposed';
};

export const normalizeProceduralRuleItem = (raw: RawProceduralRuleItem | null | undefined): ProceduralRuleItem | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const id: string = typeof raw.id === 'string' ? raw.id.trim() : '';
  const instruction: string = typeof raw.instruction === 'string' ? raw.instruction.trim() : '';
  if (id.length === 0 || instruction.length === 0) return null;
  const title: string = typeof raw.title === 'string' && raw.title.trim().length > 0
    ? raw.title.trim()
    : (instruction.length > 28 ? `${instruction.substring(0, 28)}…` : instruction);
  return {
    id,
    title,
    instruction,
    scope: typeof raw.scope === 'string' && raw.scope.trim().length > 0 ? raw.scope.trim() : 'global',
    sourceEventId: typeof raw.sourceEventId === 'string' ? raw.sourceEventId.trim() : '',
    status: normalizeProceduralRuleStatus(raw.status),
    hitCount: typeof raw.hitCount === 'number' && Number.isFinite(raw.hitCount) && raw.hitCount >= 0
      ? Math.floor(raw.hitCount) : 0,
    createdAt: typeof raw.createdAt === 'number' && Number.isFinite(raw.createdAt) && raw.createdAt >= 0
      ? Math.floor(raw.createdAt) : 0,
    updatedAt: typeof raw.updatedAt === 'number' && Number.isFinite(raw.updatedAt) && raw.updatedAt >= 0
      ? Math.floor(raw.updatedAt) : 0,
  };
};

export const normalizeProceduralRuleListResponse = (
  raw: RawProceduralRuleListResponse | null | undefined,
): ProceduralRuleListResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { rules: [], activeCount: 0, proposedCount: 0 };
  }
  const rules: ProceduralRuleItem[] = [];
  if (Array.isArray(raw.rules)) {
    for (let i: number = 0; i < raw.rules.length; i++) {
      const rule: ProceduralRuleItem | null = normalizeProceduralRuleItem(raw.rules[i]);
      if (rule !== null) rules.push(rule);
    }
  }
  let computedActive: number = 0;
  let computedProposed: number = 0;
  for (let i: number = 0; i < rules.length; i++) {
    if (rules[i].status === 'active') computedActive += 1;
    else if (rules[i].status === 'proposed') computedProposed += 1;
  }
  const activeCount: number = typeof raw.activeCount === 'number' && Number.isFinite(raw.activeCount)
    ? Math.floor(raw.activeCount) : computedActive;
  const proposedCount: number = typeof raw.proposedCount === 'number' && Number.isFinite(raw.proposedCount)
    ? Math.floor(raw.proposedCount) : computedProposed;
  return { rules, activeCount, proposedCount };
};

export interface UnifiedSyncSummaryInput {
  todosOk: boolean;
  todosUnsupported?: boolean;
  todoCount: number;
  memoryOk: boolean;
  memoryRejectedCount?: number;
  rulesOk: boolean;
  rulesUnsupported?: boolean;
  activeRulesCount: number;
  soulOk: boolean;
  soulDisplayName: string;
}

export const formatUnifiedSyncHumanSummary = (input: UnifiedSyncSummaryInput): string => {
  const parts: string[] = [];
  if (input.todosOk) parts.push(`待办 ${input.todoCount} 项`);
  else if (input.todosUnsupported) parts.push('待办待服务端升级');
  else parts.push('待办未同步');
  if ((input.memoryRejectedCount ?? 0) > 0) parts.push(`有 ${input.memoryRejectedCount} 条记忆未同步`);
  else if (input.memoryOk) parts.push('记忆已同步');
  else parts.push('记忆未同步');
  if (input.rulesOk) parts.push(`云端规则 ${input.activeRulesCount} 条生效`);
  else if (input.rulesUnsupported) parts.push('规则暂未开放');
  else parts.push('规则未同步');
  if (input.soulOk) {
    const name: string = input.soulDisplayName.trim().length > 0 ? input.soulDisplayName.trim() : 'Amber';
    parts.push(`人设「${name}」`);
  } else parts.push('人设未同步');
  return parts.join(' · ');
};
