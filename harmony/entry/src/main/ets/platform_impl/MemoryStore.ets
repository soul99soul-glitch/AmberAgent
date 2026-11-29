import { Context } from '@kit.AbilityKit';
// MemoryStore — 记忆记录 JSON 文件存储(D-085b,读路径 + touch)
// Android 基准:MemoryRepository.kt(Room)→ 本文件以 JSON 文件持久化;
//   DAO 无 ORDER BY → 数组序即插入序;id 自增语义留待写路径切片(addMemory 等)。
//   查询/更新语义纯函数在 HAR(filterActiveMemoryRecords/touchMemoryRecords)。
import type {
  AssistantMemory, MemoryAddParams, MemoryCandidate, MemoryEvent, MemoryEventType,
  MemoryReadRepository, MemoryRecord, MemoryScope,
  MemoryToolDeps, MemoryToolWriteRequest, MemoryDerivedDocument, MemoryTopicApplyResult,
  MemoryTopicSuggestion, MemoryExtractionAction, MemoryExtractionApplyResult, MemoryProfile, MemoryProfilePassOutput, MemorySemanticMerge,
} from '@amber/chat-domain';

import {
  appendMemoryRecord, deleteMemoryRecord, tombstoneMemoryRecord, filterActiveMemoryRecords, memoriesOfAssistant,
  memoryRecordToAssistantMemory, touchMemoryRecords, updateMemoryRecordContent,
  applyMemoryExtractionActions, reinforceMemoryRecords, restoreMemoryRecord, isMemoryActive, makeMemoryEvent,
  applyMemoryTopicSuggestions, makeMemoryRecord, pruneMemoryTopics, memoryProfileSources, buildMemoryProfile,
  nearDuplicateCandidates, planConfirmedMemoryMerges, remapMemoryProfileItems, invalidateMemoryTopicsForSource,
  nextMemoryId, newId, isMemoryInSyncScope,
} from '@amber/chat-domain';
import { writeTextFileAtomic, readGuardedJson } from './AtomicJsonFile.ets';
import type { GuardedJsonRead } from './AtomicJsonFile.ets';
import { listMemoryDocuments, readMemoryDocument, syncMemoryDocuments } from './MemoryDocumentStore.ets';

import { refreshMemoryProfile, writeMemoryProfile } from './MemoryOptimizationStore.ets';
import type { MemoryOptimizationApplyResult } from './MemoryOptimizationStore.ets';

const MEMORY_FOLDER: string = 'memory';
const MEMORY_FILE: string = 'memory_records.json';
const CANDIDATES_FILE: string = 'memory_candidates.json';
const EVENTS_FILE: string = 'memory_events.json';

const memoryPath = (name: string): string => {
  const ctx: Context = AppStorage.get<Context>('abilityContext') as Context;
  return `${ctx.filesDir}/${MEMORY_FOLDER}/${name}`;
};

// 结构校验:仅接受 JSON 数组;解析失败/非数组 → null(触发隔离,不是空库)
const parseJsonArray = <T>(text: string): T[] | null => {
  try {
    const parsed = JSON.parse(text) as T[];
    return Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
};

// 只读路径:损坏/IO 错时降级为空(不写回,故不丢数据;召回/列表为空可恢复),
// 避免把「读失败」变成上层调用链的硬错误。写路径不走这里(见 requireArrayForWrite)。
const readJsonArray = async <T>(path: string): Promise<T[]> => {
  const outcome: GuardedJsonRead<T[]> =
    await readGuardedJson<T[]>(path, (t: string): T[] | null => parseJsonArray<T>(t));
  return outcome.status === 'ok' && outcome.value !== null ? outcome.value : [];
};

const writeJsonArray = async <T>(path: string, items: T[]): Promise<void> =>
  writeTextFileAtomic(path, JSON.stringify(items));

// 写基准三态:missing → 可作首次初始化(空数组);blocked/io_error → 拒绝写入。
// 仅返回错误文案,由调用方决定如何暴露(此处一律 throw,不静默用空快照覆盖)。
interface ArrayWriteBase<T> {
  error: string;
  items: T[] | null;
}

const loadArrayForWrite = async <T>(path: string): Promise<ArrayWriteBase<T>> => {
  const outcome: GuardedJsonRead<T[]> =
    await readGuardedJson<T[]>(path, (t: string): T[] | null => parseJsonArray<T>(t));
  if (outcome.status === 'ok') {
    const ok: ArrayWriteBase<T> = { error: '', items: outcome.value };
    return ok;
  }
  if (outcome.status === 'missing') {
    const firstInit: ArrayWriteBase<T> = { error: '', items: [] };
    return firstInit;
  }
  const reason: string = outcome.status === 'blocked'
    ? '存储文件损坏已被隔离,拒绝以空数据覆盖(需恢复或显式重置)'
    : '存储文件读取失败,拒绝覆盖';
  const bad: ArrayWriteBase<T> = { error: reason, items: null };
  return bad;
};

const requireArrayForWrite = async <T>(path: string): Promise<T[]> => {
  const read: ArrayWriteBase<T> = await loadArrayForWrite<T>(path);
  if (read.error !== '') throw new Error(read.error);
  return read.items !== null ? read.items : [];
};

const normalizeRecords = (records: MemoryRecord[]): MemoryRecord[] => records.map(
  (record: MemoryRecord): MemoryRecord => makeMemoryRecord(record));

// The ID high-water mark travels with the records in the same atomic file,
// including when every record has been deleted. Legacy arrays upgrade on write.
interface MemorySnapshot {
  records: MemoryRecord[];
  lastId: number;
}
const parseMemorySnapshot = (text: string): MemorySnapshot | null => {
  try {
    const parsed: MemorySnapshot | MemoryRecord[] = JSON.parse(text) as MemorySnapshot | MemoryRecord[];
    if (Array.isArray(parsed)) {
      const records: MemoryRecord[] = normalizeRecords(parsed);
      return { records, lastId: nextMemoryId(records) - 1 };
    }
    if (parsed === null || !Array.isArray(parsed.records)
      || !Number.isSafeInteger(parsed.lastId) || parsed.lastId < 0) return null;
    const records: MemoryRecord[] = normalizeRecords(parsed.records);
    return { records, lastId: Math.max(parsed.lastId, nextMemoryId(records) - 1) };
  } catch { return null; }
};
const readAll = async (): Promise<MemoryRecord[]> => {
  const outcome: GuardedJsonRead<MemorySnapshot> = await readGuardedJson(memoryPath(MEMORY_FILE), parseMemorySnapshot);
  return outcome.status === 'ok' && outcome.value !== null ? outcome.value.records : [];
};

const readSnapshotForWrite = async (): Promise<MemorySnapshot> => {
  const outcome: GuardedJsonRead<MemorySnapshot> = await readGuardedJson(memoryPath(MEMORY_FILE), parseMemorySnapshot);
  if (outcome.status === 'ok' && outcome.value !== null) return outcome.value;
  if (outcome.status === 'missing') return { records: [], lastId: 0 };
  throw new Error(outcome.status === 'blocked'
    ? '存储文件损坏已被隔离,拒绝以空数据覆盖(需恢复或显式重置)'
    : '存储文件读取失败,拒绝覆盖');
};
const readAllForWrite = async (): Promise<MemoryRecord[]> => (await readSnapshotForWrite()).records;

const allocateMemoryId = (snapshot: MemorySnapshot): number => {
  snapshot.lastId += 1;
  return snapshot.lastId;
};
const writeAll = (snapshot: MemorySnapshot, records: MemoryRecord[]): Promise<void> => {
  const next: MemorySnapshot = { records, lastId: snapshot.lastId };
  return writeTextFileAtomic(memoryPath(MEMORY_FILE), JSON.stringify(next));
};

const publishMemoryRevision = (): void => {
  AppStorage.setOrCreate<number>('memoryRevision', (AppStorage.get<number>('memoryRevision') ?? 0) + 1);
};

export class MemoryDocumentRefreshError extends Error {
  public readonly sourceSaved: boolean;
  public readonly documentError: string;
  public readonly topicResult: MemoryTopicApplyResult | null;
  constructor(message: string, topicResult: MemoryTopicApplyResult | null = null, sourceSaved: boolean = true) {
    super(sourceSaved ? `记忆源已保存，文档刷新失败：${message}` : `记忆文档刷新失败：${message}`);
    this.documentError = message; this.topicResult = topicResult; this.sourceSaved = sourceSaved;
  }
}

// The successful source commit is never rolled back after a derived file failure.
const saveRecords = async (snapshot: MemorySnapshot, records: MemoryRecord[],
  topicResult: MemoryTopicApplyResult | null = null): Promise<void> => {
  const next: MemoryRecord[] = pruneMemoryTopics(records, Date.now()).records;
  await writeAll(snapshot, next);
  publishMemoryRevision();
  try {
    const profile: MemoryProfile | null = await refreshMemoryProfile(next, Date.now());
    await syncMemoryDocuments(next, Date.now(), profile);
  }
  catch (error) {
    throw new MemoryDocumentRefreshError(error instanceof Error ? error.message : String(error), topicResult);
  }
};

const syncProjection = async (records: MemoryRecord[], now: number,
  topicResult: MemoryTopicApplyResult | null = null): Promise<void> => {
  try { await syncMemoryDocuments(records, now, await refreshMemoryProfile(records, now)); }
  catch (error) {
    throw new MemoryDocumentRefreshError(error instanceof Error ? error.message : String(error), topicResult, false);
  }
};

// 突变串行化(touch 与写路径互斥;泛型 — op 结果透传给调用方)
let writeQueue: Promise<void> = Promise.resolve();

const enqueueWrite = <T>(op: () => Promise<T>): Promise<T> => {
  const next: Promise<T> = writeQueue.then(op, op);
  writeQueue = next.then((): void => {}, (): void => {});
  return next;
};

// C-MEM-V1 本地变更监听（I2：仅本地写路径触发；fromSync 写库绝不触发，且不引入循环依赖）
const localMutationListeners: Array<() => void> = [];

export const registerMemoryLocalMutationListener = (listener: () => void): (() => void) => {
  if (localMutationListeners.indexOf(listener) < 0) {
    localMutationListeners.push(listener);
  }
  return (): void => {
    const idx: number = localMutationListeners.indexOf(listener);
    if (idx >= 0) localMutationListeners.splice(idx, 1);
  };
};

const notifyLocalMemoryMutation = (): void => {
  const snapshot: Array<() => void> = localMutationListeners.slice();
  for (const listener of snapshot) {
    try {
      listener();
    } catch (_e) {
      // 监听异常不阻断本地写盘
    }
  }
};

export interface MemorySyncStoreMutation<T> {
  records: MemoryRecord[];
  changed: boolean;
  result: T;
}

export interface MemorySyncStorePort {
  readAllIncludingTombstones: () => Promise<MemoryRecord[]>;
  mutateFromSync: <T>(
    mutator: (records: MemoryRecord[], allocateId: () => number) => MemorySyncStoreMutation<T>,
  ) => Promise<T>;
}

const readAllLive = async (): Promise<MemoryRecord[]> =>
  (await readAll()).filter((record: MemoryRecord): boolean => !(record.deleted ?? false));

const readAllLiveForWrite = async (): Promise<MemoryRecord[]> =>
  (await readAllForWrite()).filter((record: MemoryRecord): boolean => !(record.deleted ?? false));

// I2: fromSync 专用的静默写库通道，不置 dirty、不触发本地变更监听
const saveRecordsFromSync = async (snapshot: MemorySnapshot, records: MemoryRecord[]): Promise<void> => {
  const next: MemoryRecord[] = pruneMemoryTopics(records, Date.now()).records;
  await writeAll(snapshot, next);
  publishMemoryRevision();
  try {
    const profile: MemoryProfile | null = await refreshMemoryProfile(next, Date.now());
    await syncMemoryDocuments(next, Date.now(), profile);
  } catch (_e) {
    // 同步落盘的派生文档刷新失败不回滚、不阻断同步游标推进
  }
};

export const getMemorySyncStorePort = (): MemorySyncStorePort => ({
  readAllIncludingTombstones: readAll,
  mutateFromSync: <T>(
    mutator: (records: MemoryRecord[], allocateId: () => number) => MemorySyncStoreMutation<T>,
  ): Promise<T> => enqueueWrite(async (): Promise<T> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const out: MemorySyncStoreMutation<T> = mutator(snapshot.records, (): number => allocateMemoryId(snapshot));
    if (out.changed) {
      await saveRecordsFromSync(snapshot, out.records);
    }
    return out.result;
  }),
});

// MemoryReadRepository 实现(MemoryRepository.kt:69-72 getActiveRecords +
//   :149-153 touchMemories 空 ids no-op)
export const getMemoryReadRepository = (): MemoryReadRepository => ({
  getActiveRecords: async (scopes: MemoryScope[], now: number): Promise<MemoryRecord[]> => {
    const all: MemoryRecord[] = await readAll();
    return filterActiveMemoryRecords(pruneMemoryTopics(all, now).records, scopes, now);
  },
  reinforceMemories: (ids: number[], sourceId: string): Promise<void> => enqueueWrite(async (): Promise<void> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const all: MemoryRecord[] = snapshot.records;
    const next: MemoryRecord[] = reinforceMemoryRecords(all, ids, Date.now(), sourceId);
    if (next.some((row: MemoryRecord, index: number): boolean => row !== all[index])) await saveRecords(snapshot, next);
  }),
  touchMemories: (ids: number[]): Promise<void> => {
    if (ids.length === 0) return Promise.resolve(); // MemoryRepository.kt:150
    return enqueueWrite(async (): Promise<void> => {
      const snapshot: MemorySnapshot = await readSnapshotForWrite();
      await writeAll(snapshot, touchMemoryRecords(snapshot.records, ids, Date.now()));
    });
  },
});

// ===== D-085c:写路径(MemoryRepository.kt addMemory/updateContent/deleteMemory) =====

// All persistent insertion paths allocate from this snapshot inside the write queue.
const addMemory = (params: MemoryAddParams): Promise<MemoryRecord> =>
  enqueueWrite(async (): Promise<MemoryRecord> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const out = appendMemoryRecord(snapshot.records, params, Date.now(), allocateMemoryId(snapshot));
    await saveRecords(snapshot, out.records);
    notifyLocalMemoryMutation();
    return out.record;
  });

// updateContent(:84-89)— 未命中错误消息逐字,经 enqueueWrite 传播
const updateContent = (id: number, content: string): Promise<MemoryRecord> =>
  enqueueWrite(async (): Promise<MemoryRecord> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const out = updateMemoryRecordContent(snapshot.records, id, content, Date.now());
    await saveRecords(snapshot, out.records);
    notifyLocalMemoryMutation();
    return out.record;
  });

// C-MEM-V1: UI / 写路径硬删除改为墓碑（deleted=true, dirty=true），云端确认满 30 天后再本地物理清理
const deleteMemory = (id: number): Promise<void> =>
  enqueueWrite(async (): Promise<void> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const next: MemoryRecord[] = tombstoneMemoryRecord(snapshot.records, id, Date.now());
    if (next !== snapshot.records) {
      await saveRecords(snapshot, next);
      notifyLocalMemoryMutation();
    }
  });

const updatePinned = (id: number, pinned: boolean): Promise<MemoryRecord> =>
  enqueueWrite(async (): Promise<MemoryRecord> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const all: MemoryRecord[] = snapshot.records;
    const index: number = all.findIndex((r: MemoryRecord): boolean => r.id === id && !(r.deleted ?? false));
    if (index < 0) throw new Error(`Memory record #${id} not found`);
    const row: MemoryRecord = all[index];
    if (row.kind === 'topic') throw new Error('主题为自动生成的只读记忆');
    const changed: boolean = row.pinned !== pinned;
    const uid: string = (row.uid ?? '').trim().length > 0 ? (row.uid ?? '') : newId();
    const shouldDirty: boolean = changed && !(row.localOnly ?? false) && isMemoryInSyncScope(row);
    const updated: MemoryRecord = {
      id: row.id, content: row.content, scope: row.scope, kind: row.kind,
      assistantId: row.assistantId, sourceConversationId: row.sourceConversationId,
      sourceMessageIds: row.sourceMessageIds, supersedesIds: row.supersedesIds,
      expiresAt: row.expiresAt, confidence: row.confidence, pinned,
      archived: row.archived, createdAt: row.createdAt, updatedAt: Date.now(),
      lastUsedAt: row.lastUsedAt,
      topicTitle: row.topicTitle, memberIds: row.memberIds,
      evidence: row.evidence, invalidatedAt: row.invalidatedAt,
      reinforcementCount: row.reinforcementCount, lastReinforcedAt: row.lastReinforcedAt,
      lastReinforcementSource: row.lastReinforcementSource,
      uid, syncedRev: row.syncedRev ?? 0, dirty: row.dirty === true || shouldDirty,
      localOnly: row.localOnly === true, deleted: false, deletedSyncedAt: null, agentId: row.agentId,
    };
    const next: MemoryRecord[] = [...all];
    next[index] = updated;
    await saveRecords(snapshot, next);
    if (changed) notifyLocalMemoryMutation();
    return updated;
  });

const updateLocalOnly = (id: number, localOnly: boolean): Promise<MemoryRecord> =>
  enqueueWrite(async (): Promise<MemoryRecord> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const all: MemoryRecord[] = snapshot.records;
    const index: number = all.findIndex((r: MemoryRecord): boolean => r.id === id && !(r.deleted ?? false));
    if (index < 0) throw new Error(`Memory record #${id} not found`);
    const row: MemoryRecord = all[index];
    if (row.kind === 'topic') throw new Error('主题为自动生成的只读记忆');
    const wasLocalOnly: boolean = row.localOnly === true;
    if (wasLocalOnly === localOnly) return row;
    const uid: string = (row.uid ?? '').trim().length > 0 ? (row.uid ?? '') : newId();
    const shouldDirty: boolean = !localOnly && isMemoryInSyncScope(row);
    const updated: MemoryRecord = {
      id: row.id, content: row.content, scope: row.scope, kind: row.kind,
      assistantId: row.assistantId, sourceConversationId: row.sourceConversationId,
      sourceMessageIds: row.sourceMessageIds, supersedesIds: row.supersedesIds,
      expiresAt: row.expiresAt, confidence: row.confidence, pinned: row.pinned,
      archived: row.archived, createdAt: row.createdAt, updatedAt: Date.now(),
      lastUsedAt: row.lastUsedAt,
      topicTitle: row.topicTitle, memberIds: row.memberIds,
      evidence: row.evidence, invalidatedAt: row.invalidatedAt,
      reinforcementCount: row.reinforcementCount, lastReinforcedAt: row.lastReinforcedAt,
      lastReinforcementSource: row.lastReinforcementSource,
      uid, syncedRev: row.syncedRev ?? 0, dirty: localOnly ? false : (row.dirty === true || shouldDirty),
      localOnly, deleted: false, deletedSyncedAt: null, agentId: row.agentId,
    };
    const next: MemoryRecord[] = [...all];
    next[index] = updated;
    await saveRecords(snapshot, next);
    if (!localOnly && shouldDirty) notifyLocalMemoryMutation();
    return updated;
  });

// getMemoriesOfAssistant(DAO :16-17)— 桶精确匹配,插入序
const listMemoriesOfAssistant = async (assistantId: string): Promise<AssistantMemory[]> =>
  memoriesOfAssistant((await readAll()).filter((row: MemoryRecord): boolean => isMemoryActive(row, Date.now())), assistantId);

// memoryBucket(ChatService.kt:2400-2405)— else → long_term 桶(逐字)
const memoryBucket = (scope: string): string => {
  if (scope === 'core') return '__global__';
  if (scope === 'short_term') return '__short_term__';
  return '__long_term__';
};

// createMemoryTools 接线(ChatService.kt:2345-2397):
//   onList — core→getGlobalMemories()/short/long 桶,else → [](:2357-2362);
//   onCreation — source 非空白拼 '\nSource: '(:2365-2369)+ addMemory(
//     assistantId=memoryBucket(scope.wireName))(:2370-2379);
//   onUpdate → updateContent;onDelete → deleteMemory
export const getMemoryToolDeps = (todayText: string): MemoryToolDeps => ({
  todayText,
  onList: async (scope: string): Promise<AssistantMemory[]> => {
    if (scope !== 'core' && scope !== 'short_term' && scope !== 'long_term') return [];
    return listMemoriesOfAssistant(memoryBucket(scope));
  },
  onCreation: async (request: MemoryToolWriteRequest): Promise<AssistantMemory> => {
    const finalContent: string = request.source === null || request.source.trim().length === 0
      ? request.content
      : `${request.content}\nSource: ${request.source}`;
    const record: MemoryRecord = await addMemory({
      scope: request.scope,
      kind: request.kind,
      content: finalContent,
      assistantId: memoryBucket(request.scope),
      sourceConversationId: request.sourceConversationId,
      sourceMessageIds: request.sourceMessageIds,
      expiresAt: request.expiresAt,
      confidence: request.confidence,
    });
    return memoryRecordToAssistantMemory(record);
  },
  onUpdate: async (id: number, content: string): Promise<AssistantMemory> =>
    memoryRecordToAssistantMemory(await updateContent(id, content)),
  onDelete: (id: number): Promise<void> => deleteMemory(id),
});

// ===== D-085d:候选 + 遥测事件持久化 =====

// addCandidate/addCandidates(MemoryRepository.kt:166-172)— 追加(insertAll)
const addCandidate = (candidate: MemoryCandidate): Promise<void> =>
  enqueueWrite(async (): Promise<void> => {
    const all: MemoryCandidate[] =
      await requireArrayForWrite<MemoryCandidate>(memoryPath(CANDIDATES_FILE));
    await writeJsonArray<MemoryCandidate>(memoryPath(CANDIDATES_FILE), [...all, candidate]);
  });

const addCandidates = (candidates: MemoryCandidate[]): Promise<void> => {
  if (candidates.length === 0) return Promise.resolve(); // insertAll(空)= no-op
  return enqueueWrite(async (): Promise<void> => {
    const all: MemoryCandidate[] =
      await requireArrayForWrite<MemoryCandidate>(memoryPath(CANDIDATES_FILE));
    await writeJsonArray<MemoryCandidate>(memoryPath(CANDIDATES_FILE), [...all, ...candidates]);
  });
};

// addEvent(:203-205)— message take(2_000) 在 toEntity(:316),此处截断对齐
const addEvent = (event: MemoryEvent): Promise<void> =>
  enqueueWrite(async (): Promise<void> => {
    const all: MemoryEvent[] =
      await requireArrayForWrite<MemoryEvent>(memoryPath(EVENTS_FILE));
    const truncated: MemoryEvent = {
      id: event.id, type: event.type, conversationId: event.conversationId,
      memoryId: event.memoryId, candidateId: event.candidateId, modelId: event.modelId,
      message: event.message.slice(0, 2000), durationMs: event.durationMs,
      messageCount: event.messageCount, createdAt: event.createdAt,
    };
    await writeJsonArray<MemoryEvent>(memoryPath(EVENTS_FILE), [...all, truncated]);
  });

// Count and persist the reservation in the same queue turn. Provider work starts
// only after this returns, outside the queue, so other conversations can run.
const tryStartExtraction = (event: MemoryEvent, createdAfter: number, maxDailyRuns: number): Promise<boolean> =>
  enqueueWrite(async (): Promise<boolean> => {
    const all: MemoryEvent[] = await requireArrayForWrite<MemoryEvent>(memoryPath(EVENTS_FILE));
    const runsToday: number = all.filter((row: MemoryEvent): boolean =>
      row.type === 'extraction_started' && row.createdAt >= createdAfter).length;
    if (runsToday >= maxDailyRuns) return false;
    await writeJsonArray<MemoryEvent>(memoryPath(EVENTS_FILE), [...all, event]);
    return true;
  });

// getAllActiveRecords(MemoryRepository.kt:74-75)— archived=0 && (expires null||>now),插入序
const getAllActiveRecords = async (now: number): Promise<MemoryRecord[]> => {
  const all: MemoryRecord[] = await readAll();
  return all.filter((r: MemoryRecord): boolean =>
    r.kind !== 'topic' && isMemoryActive(r, now));
};

// runMemoryExtraction 的存储面 deps(模型解析/generateText/locale 由 ChatPage 供给)
const applyExtractionActions = (actions: MemoryExtractionAction[], now: number, beforeCommit?: () => Promise<void>): Promise<MemoryExtractionApplyResult> =>
  enqueueWrite(async (): Promise<MemoryExtractionApplyResult> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    if (beforeCommit !== undefined) await beforeCommit();
    const out: MemoryExtractionApplyResult = applyMemoryExtractionActions(snapshot.records, actions,
      Math.max(now, Date.now()), (): number => allocateMemoryId(snapshot));
    if (out.changed) {
      await saveRecords(snapshot, out.records);
      notifyLocalMemoryMutation();
    }
    return out;
  });

export interface MemoryExtractionStoreOps {
  applyActions: (actions: MemoryExtractionAction[], now: number, beforeCommit?: () => Promise<void>) => Promise<MemoryExtractionApplyResult>;
  addCandidates: (candidates: MemoryCandidate[]) => Promise<void>;
  addCandidate: (candidate: MemoryCandidate) => Promise<void>;
  addMemory: (params: MemoryAddParams) => Promise<MemoryRecord>;
  addEvent: (event: MemoryEvent) => Promise<void>;
  tryStartExtraction: (event: MemoryEvent, createdAfter: number, maxDailyRuns: number) => Promise<boolean>;
  getAllActiveRecords: (now: number) => Promise<MemoryRecord[]>;
}

export const getMemoryExtractionStoreOps = (): MemoryExtractionStoreOps => ({
  applyActions: applyExtractionActions,
  addCandidates,
  addCandidate,
  addMemory,
  addEvent,
  tryStartExtraction,
  getAllActiveRecords,
});

// getRecentEvents(MemoryEventDAO :15-16)— created_at DESC LIMIT :limit
const getRecentEvents = async (limit: number): Promise<MemoryEvent[]> => {
  const all: MemoryEvent[] = await readJsonArray<MemoryEvent>(memoryPath(EVENTS_FILE));
  const sorted: MemoryEvent[] = [...all].sort((a: MemoryEvent, b: MemoryEvent): number =>
    b.createdAt - a.createdAt);
  return sorted.slice(0, limit);
};

// ===== D-089:记忆库面(MemoryPage 三桶列表 + CRUD + 事件) =====

interface MemoryChangeEventFields {
  type: MemoryEventType;
  memoryId: number;
  message: string;
  createdAt: number;
}

const restoreMemory = (id: number): Promise<void> => enqueueWrite(async (): Promise<void> => {
  const snapshot: MemorySnapshot = await readSnapshotForWrite();
  const now: number = Date.now();
  const next: MemoryRecord[] = restoreMemoryRecord(snapshot.records, id, now);
  await saveRecords(snapshot, next);
  notifyLocalMemoryMutation();
  const events: MemoryEvent[] = await requireArrayForWrite<MemoryEvent>(memoryPath(EVENTS_FILE));
  const fields: MemoryChangeEventFields = {
    type: 'memory_restored', memoryId: id, message: '用户恢复记忆', createdAt: now,
  };
  await writeJsonArray<MemoryEvent>(memoryPath(EVENTS_FILE), [...events, makeMemoryEvent(fields)]);
});

export interface MemoryLibraryOps {
  getAllRecords: () => Promise<MemoryRecord[]>;
  restoreMemory: (id: number) => Promise<void>;
  // getMemoriesOfAssistant(DAO :16-17)— 桶精确匹配,插入序(含 archived,
  //   Android Flow 不过滤,UI 全量展示)
  listBucket: (bucket: string) => Promise<AssistantMemory[]>;
  // MemoryRepository.kt:102-133 addMemory / :84-89 updateContent / :145-147 deleteMemory
  addMemory: (params: MemoryAddParams) => Promise<MemoryRecord>;
  updateContent: (id: number, content: string) => Promise<MemoryRecord>;
  deleteMemory: (id: number) => Promise<void>;
  // MemoryEventDAO :15-16 — created_at DESC LIMIT :limit(VM getRecentEventsFlow(100))
  getRecentEvents: (limit: number) => Promise<MemoryEvent[]>;
  listBucketRecords: (bucket: string) => Promise<MemoryRecord[]>;
  updatePinned: (id: number, pinned: boolean) => Promise<MemoryRecord>;
  updateLocalOnly: (id: number, localOnly: boolean) => Promise<MemoryRecord>;
}

export const getMemoryLibraryOps = (): MemoryLibraryOps => ({
  getAllRecords: readAllLiveForWrite,
  restoreMemory,
  listBucket: listMemoriesOfAssistant,
  listBucketRecords: async (bucket: string): Promise<MemoryRecord[]> =>
    (await readAllLive()).filter((record: MemoryRecord): boolean => record.assistantId === bucket),
  addMemory,
  updateContent,
  deleteMemory,
  updatePinned,
  updateLocalOnly,
  getRecentEvents,
});

const applyMemoryOptimization = (baseline: MemoryRecord[], suggestions: MemoryTopicSuggestion[],
  pass: MemoryProfilePassOutput | null, now: number, beforeCommit?: () => Promise<void>): Promise<MemoryOptimizationApplyResult> =>
  enqueueWrite(async (): Promise<MemoryOptimizationApplyResult> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const live: MemoryRecord[] = snapshot.records;
    if (beforeCommit !== undefined) await beforeCommit();
    const commitNow: number = Math.max(now, Date.now());
    const scopes: MemoryScope[] = ['core', 'short_term', 'long_term'];
    const baselineSources: MemoryRecord[] = memoryProfileSources(baseline, scopes, commitNow);
    const liveSources: MemoryRecord[] = memoryProfileSources(live, scopes, commitNow);
    const profileSourcesUnchanged: boolean = baselineSources.length === liveSources.length && baselineSources.every((source: MemoryRecord): boolean =>
      liveSources.some((row: MemoryRecord): boolean => row.id === source.id && row.content === source.content
        && row.updatedAt === source.updatedAt && row.scope === source.scope && row.kind === source.kind));
    const merges: MemorySemanticMerge[] = pass === null ? [] : planConfirmedMemoryMerges(
      nearDuplicateCandidates(baseline, now), pass.duplicates, live, commitNow);
    let next: MemoryRecord[] = live;
    for (const merge of merges) {
      next = next.map((row: MemoryRecord): MemoryRecord => row.id === merge.winner.id ? merge.winner
        : row.id === merge.loser.id ? merge.loser : row);
      next = invalidateMemoryTopicsForSource(next, merge.loser.id, commitNow);
    }
    const topic: MemoryTopicApplyResult = applyMemoryTopicSuggestions(next, baseline, suggestions, commitNow,
      (): number => allocateMemoryId(snapshot));
    let profile: MemoryProfile | null = null;
    if (pass !== null && profileSourcesUnchanged) {
      profile = buildMemoryProfile(remapMemoryProfileItems(pass.profile, merges),
        memoryProfileSources(topic.records, scopes, commitNow), commitNow);
    }
    const out: MemoryOptimizationApplyResult = { records: topic.records, topicIds: topic.topicIds,
      changed: topic.changed || merges.length > 0, staleCount: topic.staleCount,
      rejectedReasons: topic.rejectedReasons, profileUpdated: profile !== null,
      mergedIds: merges.map((merge: MemorySemanticMerge): number => merge.loser.id) };
    if (out.changed) {
      await saveRecords(snapshot, out.records, out);
      if (merges.length > 0) notifyLocalMemoryMutation();
    }
    if (profile !== null) {
      await writeMemoryProfile(profile);
      publishMemoryRevision();
    }
    await syncProjection(out.records, commitNow, out);
    if (merges.length > 0) {
      const events: MemoryEvent[] = await requireArrayForWrite<MemoryEvent>(memoryPath(EVENTS_FILE));
      const additions: MemoryEvent[] = merges.map((merge: MemorySemanticMerge): MemoryEvent => {
        const fields: MemoryChangeEventFields = {
        type: 'memory_archived', memoryId: merge.loser.id, createdAt: commitNow,
        message: `模型确认完全同义，合并至 #${merge.winner.id}；原文保留，可恢复。`,
      };
        return makeMemoryEvent(fields);
      });
      await writeJsonArray<MemoryEvent>(memoryPath(EVENTS_FILE), events.concat(additions));
    }
    return out;
  });

export interface MemoryTopicStoreOps {
  snapshotProfile: () => Promise<MemoryProfile | null>;
  applyOptimization: (baseline: MemoryRecord[], suggestions: MemoryTopicSuggestion[], pass: MemoryProfilePassOutput | null,
    now: number, beforeCommit?: () => Promise<void>) => Promise<MemoryOptimizationApplyResult>;
  snapshotForTopics: () => Promise<MemoryRecord[]>;
  applyTopics: (baseline: MemoryRecord[], suggestions: MemoryTopicSuggestion[], now: number,
    beforeCommit?: () => Promise<void>) => Promise<MemoryTopicApplyResult>;
  deleteTopic: (id: number) => Promise<void>;
  syncDocuments: () => Promise<void>;
  listDocuments: () => Promise<MemoryDerivedDocument[]>;
  readDocument: (relativePath: string) => Promise<string | null>;
}

const refreshDocuments = async (): Promise<void> => {
  const snapshot: MemorySnapshot = await readSnapshotForWrite();
  const records: MemoryRecord[] = snapshot.records;
  const pruned = pruneMemoryTopics(records, Date.now());
  if (pruned.changed) await saveRecords(snapshot, pruned.records);
  else await syncProjection(records, Date.now());
};

export const getMemoryTopicStoreOps = (): MemoryTopicStoreOps => {
  const ops: MemoryTopicStoreOps = {
  snapshotProfile: (): Promise<MemoryProfile | null> => enqueueWrite(async (): Promise<MemoryProfile | null> =>
    refreshMemoryProfile(await readAllForWrite(), Date.now())),
  applyOptimization: applyMemoryOptimization,
  snapshotForTopics: (): Promise<MemoryRecord[]> => enqueueWrite(async (): Promise<MemoryRecord[]> => {
    const records: MemoryRecord[] = await readAllForWrite();
    return pruneMemoryTopics(records, Date.now()).records;
  }),
  applyTopics: (baseline: MemoryRecord[], suggestions: MemoryTopicSuggestion[], now: number,
    beforeCommit?: () => Promise<void>): Promise<MemoryTopicApplyResult> =>
    enqueueWrite(async (): Promise<MemoryTopicApplyResult> => {
      const snapshot: MemorySnapshot = await readSnapshotForWrite();
      if (beforeCommit !== undefined) await beforeCommit();
      const commitNow: number = Math.max(now, Date.now());
      const result: MemoryTopicApplyResult = applyMemoryTopicSuggestions(snapshot.records, baseline, suggestions, commitNow,
        (): number => allocateMemoryId(snapshot));
      if (result.changed) await saveRecords(snapshot, result.records, result);
      else await syncProjection(result.records, commitNow, result);
      return result;
    }),
  deleteTopic: (id: number): Promise<void> => enqueueWrite(async (): Promise<void> => {
    const snapshot: MemorySnapshot = await readSnapshotForWrite();
    const records: MemoryRecord[] = snapshot.records;
    const record: MemoryRecord | undefined = records.find((item: MemoryRecord): boolean => item.id === id);
    if (record === undefined) return;
    if (record.kind !== 'topic') throw new Error('该记忆不是主题');
    await saveRecords(snapshot, records.filter((item: MemoryRecord): boolean => item.id !== id));
  }),
  syncDocuments: (): Promise<void> => enqueueWrite(async (): Promise<void> => {
    await refreshDocuments();
    publishMemoryRevision();
  }),
  listDocuments: (): Promise<MemoryDerivedDocument[]> => enqueueWrite(async (): Promise<MemoryDerivedDocument[]> => {
    await refreshDocuments();
    return listMemoryDocuments();
  }),
  readDocument: (relativePath: string): Promise<string | null> => enqueueWrite(async (): Promise<string | null> => {
    await refreshDocuments();
    return readMemoryDocument(relativePath);
  }),
  };
  return ops;
};
