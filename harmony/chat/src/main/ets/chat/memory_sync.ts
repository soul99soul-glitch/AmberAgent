// memory_sync — C-MEM-V1 记忆双向同步纯协议模型与算法
// 协议依据：edge-cloud-fusion-spec-final.md §3.2 / §3.5（I2/I4/I6）/ §5（P2b）/ §6
//
// 职责：
// - 同步范围与敏感内容过滤（I6 + isSensitiveMemoryContent）
// - 首次启用老数据无损迁移（补 UUID + 置 dirty）
// - 批量推送构造（≤50 条、≤128 KiB UTF-8）
// - 推送结果应用（applied / unchanged / duplicate / conflict / rejected）
// - 远端增量拉取应用（fromSync，绝不置 dirty，不截断 content）
// - resetRequired 未知本地 uid 标记重推
// - 云端已确认满 30 天墓碑本地物理清理

import { DEFAULT_ASSISTANT_ID } from './conversation.ts';
import { newId } from './ids.ts';
import type { MemoryKind, MemoryRecord, MemoryScope } from './memory_models.ts';
import { makeMemoryRecord, memoryKindFromWireName, memoryScopeFromWireName } from './memory_models.ts';
import { isSensitiveMemoryContent } from './memory_prompt_builder.ts';
import {
  MEMORY_BUCKET_GLOBAL,
  MEMORY_BUCKET_LONG_TERM,
  memoryBucketForScope,
} from './memory_write.ts';

export const GLOBAL_MEMORY_AGENT_ID: string = 'global';
export const MEMORY_SYNC_BATCH_MAX_OPS: number = 50;
export const MEMORY_SYNC_BATCH_MAX_BYTES: number = 128 * 1024;
export const MEMORY_SYNC_CHANGES_MAX_LIMIT: number = 200;
export const MEMORY_TOMBSTONE_RETENTION_MS: number = 30 * 24 * 60 * 60 * 1000;
export const MEMORY_SYNC_LOCAL_WRITE_DEBOUNCE_MS: number = 3000;

export interface SyncMemory {
  uid: string;
  rev: number;
  scope: MemoryScope;
  kind: MemoryKind;
  content: string;
  pinned: boolean;
  archived: boolean;
  deleted: boolean;
  expiresAt: number | null;
  confidence: number;
  createdAtMs: number;
  updatedAtMs: number;
  originDeviceId: string;
}

export interface MemorySyncChangesResponse {
  items: SyncMemory[];
  nextRev: number;
  hasMore: boolean;
  resetRequired: boolean;
}

export type MemorySyncBatchOpType = 'upsert' | 'delete';

export interface MemorySyncBatchOp {
  opId: string;
  uid: string;
  baseRev: number;
  op: MemorySyncBatchOpType;
  record?: SyncMemory;
}

export interface MemorySyncBatchRequest {
  ops: MemorySyncBatchOp[];
}

export type MemorySyncOpStatus = 'applied' | 'unchanged' | 'duplicate' | 'conflict' | 'rejected';

export interface MemorySyncBatchResultItem {
  opId: string;
  uid: string;
  status: MemorySyncOpStatus;
  rev: number;
  canonicalUid?: string;
  current?: SyncMemory;
  reason?: string;
}

export interface MemorySyncBatchResponse {
  results: MemorySyncBatchResultItem[];
  memoryRev: number;
}

export interface MemorySyncOpSnapshot {
  opId: string;
  localId: number;
  uid: string;
  submitted: MemoryRecord;
}

export interface MemorySyncPushBatch {
  ops: MemorySyncBatchOp[];
  byteLength: number;
  snapshots: MemorySyncOpSnapshot[];
}

export interface MemoryLegacyMigrationResult {
  records: MemoryRecord[];
  changed: boolean;
  migratedCount: number;
}

export interface MemoryBatchApplyResult {
  records: MemoryRecord[];
  changed: boolean;
  appliedCount: number;
  unchangedCount: number;
  duplicateCount: number;
  conflictCount: number;
  rejectedCount: number;
  rejectedReasons: string[];
}

export interface MemoryRemoteApplyResult {
  records: MemoryRecord[];
  changed: boolean;
  insertedCount: number;
  updatedCount: number;
  deletedCount: number;
}

export interface MemoryResetMarkResult {
  records: MemoryRecord[];
  changed: boolean;
  markedCount: number;
}

export interface MemoryTombstonePurgeResult {
  records: MemoryRecord[];
  changed: boolean;
  purgedCount: number;
}

export const utf8ByteLength = (text: string): number => {
  let bytes: number = 0;
  for (let i: number = 0; i < text.length; i++) {
    const code: number = text.charCodeAt(i);
    if (code < 0x80) {
      bytes += 1;
    } else if (code < 0x800) {
      bytes += 2;
    } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const next: number = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        bytes += 4;
        i += 1;
      } else {
        bytes += 3;
      }
    } else {
      bytes += 3;
    }
  }
  return bytes;
};

export const isSyncableMemoryScope = (scope: string): boolean =>
  scope === 'core' || scope === 'long_term';

export const isSyncableMemoryKind = (kind: string): boolean =>
  kind === 'user' || kind === 'feedback' || kind === 'project'
  || kind === 'reference' || kind === 'routine' || kind === 'note';

export const isGlobalMemoryRecord = (record: MemoryRecord): boolean => {
  const agentId: string = typeof record.agentId === 'string' ? record.agentId.trim() : '';
  if (agentId.length > 0 && agentId !== GLOBAL_MEMORY_AGENT_ID) return false;
  const bucket: string = typeof record.assistantId === 'string' ? record.assistantId.trim() : '';
  return bucket.length === 0
    || bucket === GLOBAL_MEMORY_AGENT_ID
    || bucket === MEMORY_BUCKET_GLOBAL
    || bucket === MEMORY_BUCKET_LONG_TERM
    || bucket === DEFAULT_ASSISTANT_ID;
};

export const isMemoryInSyncScope = (record: MemoryRecord): boolean =>
  isGlobalMemoryRecord(record)
  && isSyncableMemoryScope(record.scope)
  && isSyncableMemoryKind(record.kind);

export const isMemoryEligibleForCloudPush = (record: MemoryRecord): boolean => {
  if (!isMemoryInSyncScope(record)) return false;
  if (record.localOnly === true) return false;
  if (record.deleted === true) {
    // 已上云的记录删除必须推墓碑（delete op 不附带正文）；未上云且敏感的直接跳过
    if ((record.syncedRev ?? 0) > 0) return true;
    return !isSensitiveMemoryContent(record.content);
  }
  if (record.content.trim().length === 0) return false;
  return !isSensitiveMemoryContent(record.content);
};

export const prepareLegacyRecordsForCloudSync = (
  records: MemoryRecord[],
  generateUid: () => string = newId,
): MemoryLegacyMigrationResult => {
  let changed: boolean = false;
  let migratedCount: number = 0;
  const next: MemoryRecord[] = records.map((record: MemoryRecord): MemoryRecord => {
    if (!isMemoryEligibleForCloudPush(record)) return record;
    const hasUid: boolean = typeof record.uid === 'string' && record.uid.trim().length > 0;
    if (hasUid) return record;
    changed = true;
    migratedCount += 1;
    return makeMemoryRecord({
      ...record,
      uid: generateUid(),
      dirty: true,
    });
  });
  return { records: changed ? next : records, changed, migratedCount };
};

export const toSyncMemoryPayload = (record: MemoryRecord, originDeviceId: string): SyncMemory => ({
  uid: (record.uid ?? '').trim(),
  rev: Math.max(0, Math.floor(record.syncedRev ?? 0)),
  scope: record.scope,
  kind: record.kind,
  content: record.content,
  pinned: record.pinned === true,
  archived: record.archived === true,
  deleted: record.deleted === true,
  expiresAt: record.expiresAt ?? null,
  confidence: Number.isFinite(record.confidence) ? Math.min(1, Math.max(0, record.confidence)) : 1,
  createdAtMs: Math.max(0, Math.floor(record.createdAt)),
  updatedAtMs: Math.max(0, Math.floor(record.updatedAt)),
  originDeviceId,
});

export const normalizeSyncMemory = (raw: SyncMemory | null | undefined): SyncMemory | null => {
  if (raw === null || raw === undefined) return null;
  const uid: string = typeof raw.uid === 'string' ? raw.uid.trim() : '';
  if (uid.length === 0) return null;
  const scopeRaw: string = typeof raw.scope === 'string' ? raw.scope : '';
  const kindRaw: string = typeof raw.kind === 'string' ? raw.kind : '';
  if (!isSyncableMemoryScope(scopeRaw) || !isSyncableMemoryKind(kindRaw)) return null;
  const scope: MemoryScope = memoryScopeFromWireName(scopeRaw);
  const kind: MemoryKind = memoryKindFromWireName(kindRaw);
  const rev: number = typeof raw.rev === 'number' && Number.isFinite(raw.rev) && raw.rev >= 0
    ? Math.floor(raw.rev) : 0;
  const confidence: number = typeof raw.confidence === 'number' && Number.isFinite(raw.confidence)
    ? Math.min(1, Math.max(0, raw.confidence)) : 1;
  const createdAtMs: number = typeof raw.createdAtMs === 'number' && Number.isFinite(raw.createdAtMs)
    ? Math.max(0, Math.floor(raw.createdAtMs)) : 0;
  const updatedAtMs: number = typeof raw.updatedAtMs === 'number' && Number.isFinite(raw.updatedAtMs)
    ? Math.max(0, Math.floor(raw.updatedAtMs)) : createdAtMs;
  const expiresAt: number | null = typeof raw.expiresAt === 'number' && Number.isFinite(raw.expiresAt)
    ? raw.expiresAt : null;
  return {
    uid,
    rev,
    scope,
    kind,
    content: typeof raw.content === 'string' ? raw.content : '',
    pinned: raw.pinned === true,
    archived: raw.archived === true,
    deleted: raw.deleted === true,
    expiresAt,
    confidence,
    createdAtMs,
    updatedAtMs,
    originDeviceId: typeof raw.originDeviceId === 'string' ? raw.originDeviceId : '',
  };
};

export const buildMemorySyncPushBatches = (
  records: MemoryRecord[],
  originDeviceId: string,
  generateOpId: () => string = newId,
  maxOps: number = MEMORY_SYNC_BATCH_MAX_OPS,
  maxBytes: number = MEMORY_SYNC_BATCH_MAX_BYTES,
  onOversized?: (localId: number) => void,
): MemorySyncPushBatch[] => {
  const safeMaxOps: number = Math.max(1, Math.min(MEMORY_SYNC_BATCH_MAX_OPS, Math.floor(maxOps)));
  const safeMaxBytes: number = Math.max(1, Math.min(MEMORY_SYNC_BATCH_MAX_BYTES, Math.floor(maxBytes)));
  const batches: MemorySyncPushBatch[] = [];
  let currentOps: MemorySyncBatchOp[] = [];
  let currentSnapshots: MemorySyncOpSnapshot[] = [];
  const envelopeBytes: number = utf8ByteLength(JSON.stringify({ ops: [] }));
  let currentBytes: number = envelopeBytes;

  const flush = (): void => {
    if (currentOps.length === 0) return;
    batches.push({
      ops: currentOps,
      byteLength: currentBytes,
      snapshots: currentSnapshots,
    });
    currentOps = [];
    currentSnapshots = [];
    currentBytes = envelopeBytes;
  };

  for (const record of records) {
    if (record.dirty !== true) continue;
    if (!isMemoryEligibleForCloudPush(record)) continue;
    const uid: string = (record.uid ?? '').trim();
    if (uid.length === 0) continue;
    const opId: string = generateOpId();
    const isDelete: boolean = record.deleted === true;
    const op: MemorySyncBatchOp = isDelete
      ? { opId, uid, baseRev: Math.max(0, Math.floor(record.syncedRev ?? 0)), op: 'delete' }
      : {
          opId,
          uid,
          baseRev: Math.max(0, Math.floor(record.syncedRev ?? 0)),
          op: 'upsert',
          record: toSyncMemoryPayload(record, originDeviceId),
        };
    const opBytes: number = utf8ByteLength(JSON.stringify(op));
    if (envelopeBytes + opBytes > safeMaxBytes) {
      if (onOversized !== undefined) onOversized(record.id);
      continue;
    }
    const snap: MemorySyncOpSnapshot = { opId, localId: record.id, uid, submitted: record };
    if (currentOps.length > 0 && currentBytes + 1 + opBytes > safeMaxBytes) flush();
    currentBytes += (currentOps.length === 0 ? 0 : 1) + opBytes;
    currentOps.push(op);
    currentSnapshots.push(snap);
    if (currentOps.length >= safeMaxOps) {
      flush();
    }
  }
  flush();
  return batches;
};

// Local-only fields such as lastUsedAt may change independently of the wire operation.
const matchesSubmission = (latest: MemoryRecord, sent: MemoryRecord): boolean =>
  latest.uid === sent.uid && latest.syncedRev === sent.syncedRev
  && latest.scope === sent.scope && latest.kind === sent.kind && latest.content === sent.content
  && latest.pinned === sent.pinned && latest.archived === sent.archived && latest.deleted === sent.deleted
  && latest.expiresAt === sent.expiresAt && latest.confidence === sent.confidence
  && latest.updatedAt === sent.updatedAt && latest.createdAt === sent.createdAt;

export const currentMemoryPushBatch = (batch: MemorySyncPushBatch, latest: MemoryRecord[]): MemorySyncPushBatch => {
  const rows = new Map<number, MemoryRecord>();
  for (const row of latest) rows.set(row.id, row);
  const ops: MemorySyncBatchOp[] = [];
  const snapshots: MemorySyncOpSnapshot[] = [];
  for (let i = 0; i < batch.ops.length; i++) {
    const snap: MemorySyncOpSnapshot = batch.snapshots[i];
    const row: MemoryRecord | undefined = rows.get(snap.localId);
    if (row?.dirty === true && isMemoryEligibleForCloudPush(row) && matchesSubmission(row, snap.submitted)) {
      ops.push(batch.ops[i]);
      snapshots.push(snap);
    }
  }
  return { ops, snapshots, byteLength: utf8ByteLength(JSON.stringify({ ops })) };
};

const mergeRemoteFieldsIntoLocal = (
  existing: MemoryRecord,
  remote: SyncMemory,
  now: number,
): MemoryRecord => {
  const isDeleted: boolean = remote.deleted === true;
  return makeMemoryRecord({
    ...existing,
    uid: remote.uid,
    syncedRev: Math.max(existing.syncedRev ?? 0, remote.rev),
    dirty: false,
    deleted: isDeleted,
    deletedSyncedAt: isDeleted ? (existing.deletedSyncedAt ?? now) : null,
    scope: remote.scope,
    kind: remote.kind,
    assistantId: memoryBucketForScope(remote.scope),
    // I4: 应用远端内容时一律不截断
    content: remote.content,
    pinned: remote.pinned,
    archived: remote.archived,
    invalidatedAt: remote.archived ? existing.invalidatedAt : null,
    expiresAt: remote.expiresAt,
    confidence: remote.confidence,
    createdAt: remote.createdAtMs > 0 ? remote.createdAtMs : existing.createdAt,
    updatedAt: remote.updatedAtMs > 0 ? remote.updatedAtMs : existing.updatedAt,
  });
};

export const applyMemoryBatchPushResults = (
  records: MemoryRecord[],
  batch: MemorySyncPushBatch,
  results: MemorySyncBatchResultItem[],
  now: number = Date.now(),
): MemoryBatchApplyResult => {
  const snapshotByOpId: Map<string, MemorySyncOpSnapshot> = new Map<string, MemorySyncOpSnapshot>();
  for (const snap of batch.snapshots) {
    snapshotByOpId.set(snap.opId, snap);
  }

  let next: MemoryRecord[] = [...records];
  let changed: boolean = false;
  let appliedCount: number = 0;
  let unchangedCount: number = 0;
  let duplicateCount: number = 0;
  let conflictCount: number = 0;
  let rejectedCount: number = 0;
  const rejectedReasons: string[] = [];

  for (const res of results) {
    const snap: MemorySyncOpSnapshot | undefined = snapshotByOpId.get(res.opId);
    if (snap === undefined || res.uid !== snap.uid) continue;
    const targetIndex: number = next.findIndex((r: MemoryRecord): boolean =>
      r.id === snap.localId && r.uid === snap.uid);
    if (targetIndex < 0) continue;
    const existing: MemoryRecord = next[targetIndex];
    if (!isMemoryEligibleForCloudPush(existing)) continue;
    const safeRev: number = typeof res.rev === 'number' && Number.isFinite(res.rev) && res.rev >= 0
      ? Math.floor(res.rev) : (existing.syncedRev ?? 0);
    const mutatedDuringFlight: boolean = !matchesSubmission(existing, snap.submitted);
    const remoteCurrent: SyncMemory | null = normalizeSyncMemory(res.current);

    if (res.status === 'applied' || res.status === 'unchanged') {
      if (res.status === 'applied') appliedCount += 1;
      else unchangedCount += 1;
      const updated: MemoryRecord = makeMemoryRecord({
        ...existing,
        syncedRev: Math.max(existing.syncedRev ?? 0, safeRev),
        dirty: mutatedDuringFlight,
        deletedSyncedAt: existing.deleted === true && !mutatedDuringFlight
          ? (existing.deletedSyncedAt ?? now)
          : existing.deletedSyncedAt,
      });
      next[targetIndex] = !mutatedDuringFlight && remoteCurrent !== null
        ? mergeRemoteFieldsIntoLocal(updated, remoteCurrent, now) : updated;
      changed = true;
      continue;
    }

    if (res.status === 'duplicate') {
      duplicateCount += 1;
      const canonicalUid: string = typeof res.canonicalUid === 'string' && res.canonicalUid.trim().length > 0
        ? res.canonicalUid.trim()
        : (res.uid.trim().length > 0 ? res.uid.trim() : (existing.uid ?? ''));
      const canonicalIdx: number = next.findIndex((r: MemoryRecord, idx: number): boolean =>
        idx !== targetIndex && (r.uid ?? '') === canonicalUid);
      if (mutatedDuringFlight) {
        // A distinct local canonical row may have edits of its own. Keep both local edits for reconciliation.
        if (canonicalIdx < 0) {
          next[targetIndex] = makeMemoryRecord({ ...existing, uid: canonicalUid, syncedRev: safeRev, dirty: true });
          changed = true;
        }
        continue;
      }
      if (canonicalIdx >= 0) {
        const canonicalExisting: MemoryRecord = next[canonicalIdx];
        if (canonicalExisting.dirty !== true && isMemoryEligibleForCloudPush(canonicalExisting)) {
          next[canonicalIdx] = remoteCurrent !== null
            ? mergeRemoteFieldsIntoLocal(canonicalExisting, remoteCurrent, now)
            : makeMemoryRecord({
              ...canonicalExisting,
              uid: canonicalUid,
              syncedRev: Math.max(canonicalExisting.syncedRev ?? 0, safeRev),
              dirty: false,
              pinned: canonicalExisting.pinned || existing.pinned,
              confidence: Math.max(canonicalExisting.confidence, existing.confidence),
            });
        }
        next.splice(targetIndex, 1);
      } else {
        const updatedBase: MemoryRecord = remoteCurrent !== null
          ? mergeRemoteFieldsIntoLocal(existing, { ...remoteCurrent, uid: canonicalUid }, now)
          : makeMemoryRecord({
              ...existing,
              uid: canonicalUid,
              syncedRev: Math.max(existing.syncedRev ?? 0, safeRev),
              dirty: false,
            });
        next[targetIndex] = updatedBase;
      }
      changed = true;
      continue;
    }

    if (res.status === 'conflict') {
      conflictCount += 1;
      if (mutatedDuringFlight) continue;
      if (remoteCurrent !== null) {
        next[targetIndex] = mergeRemoteFieldsIntoLocal(existing, remoteCurrent, now);
      } else {
        next[targetIndex] = makeMemoryRecord({
          ...existing,
          syncedRev: Math.max(existing.syncedRev ?? 0, safeRev),
          dirty: false,
        });
      }
      changed = true;
      continue;
    }

    if (res.status === 'rejected') {
      rejectedCount += 1;
      if (mutatedDuringFlight) continue;
      rejectedReasons.push(`${res.uid}:${res.reason ?? 'rejected'}`);
      next[targetIndex] = makeMemoryRecord({
        ...existing,
        dirty: false,
      });
      changed = true;
    }
  }

  return {
    records: changed ? next : records,
    changed,
    appliedCount,
    unchangedCount,
    duplicateCount,
    conflictCount,
    rejectedCount,
    rejectedReasons,
  };
};

// I2: fromSync 写库绝不置 dirty
export const applyRemoteMemoryChanges = (
  records: MemoryRecord[],
  items: SyncMemory[],
  allocateId: () => number,
  now: number = Date.now(),
): MemoryRemoteApplyResult => {
  const next: MemoryRecord[] = [...records];
  let changed: boolean = false;
  let insertedCount: number = 0;
  let updatedCount: number = 0;
  let deletedCount: number = 0;

  for (const rawItem of items) {
    const item: SyncMemory | null = normalizeSyncMemory(rawItem);
    if (item === null) continue;
    const index: number = next.findIndex((r: MemoryRecord): boolean => (r.uid ?? '') === item.uid);
    if (index >= 0) {
      const existing: MemoryRecord = next[index];
      // 保护本机专属记忆不被远端覆盖
      if (existing.localOnly === true || !isMemoryInSyncScope(existing)
        || existing.dirty === true || item.rev <= (existing.syncedRev ?? 0)) continue;
      const merged: MemoryRecord = mergeRemoteFieldsIntoLocal(existing, item, now);
      next[index] = merged;
      changed = true;
      if (item.deleted) deletedCount += 1;
      else updatedCount += 1;
      continue;
    }
    if (item.deleted) {
      // 本地不存在该 uid 时，忽略云端墓碑
      continue;
    }
    const created: MemoryRecord = makeMemoryRecord({
      id: allocateId(),
      uid: item.uid,
      syncedRev: item.rev,
      dirty: false,
      localOnly: false,
      deleted: false,
      deletedSyncedAt: null,
      scope: item.scope,
      kind: item.kind,
      assistantId: memoryBucketForScope(item.scope),
      content: item.content,
      pinned: item.pinned,
      archived: item.archived,
      expiresAt: item.expiresAt,
      confidence: item.confidence,
      createdAt: item.createdAtMs > 0 ? item.createdAtMs : now,
      updatedAt: item.updatedAtMs > 0 ? item.updatedAtMs : now,
    });
    next.push(created);
    changed = true;
    insertedCount += 1;
  }

  return {
    records: changed ? next : records,
    changed,
    insertedCount,
    updatedCount,
    deletedCount,
  };
};

export const markUnknownUidsDirtyAfterReset = (
  records: MemoryRecord[],
  seenCloudUids: Set<string>,
  generateUid: () => string = newId,
): MemoryResetMarkResult => {
  let changed: boolean = false;
  let markedCount: number = 0;
  const next: MemoryRecord[] = records.map((record: MemoryRecord): MemoryRecord => {
    if (record.deleted === true) return record;
    if (!isMemoryEligibleForCloudPush(record)) return record;
    const uid: string = (record.uid ?? '').trim();
    if (uid.length > 0 && seenCloudUids.has(uid)) return record;
    changed = true;
    markedCount += 1;
    // 保留 syncedRev，云端凭 baseRev 识别已清理的墓碑。
    return makeMemoryRecord({
      ...record,
      uid: uid.length > 0 ? uid : generateUid(),
      dirty: true,
    });
  });
  return { records: changed ? next : records, changed, markedCount };
};

export const purgeExpiredConfirmedTombstones = (
  records: MemoryRecord[],
  now: number,
  retentionMs: number = MEMORY_TOMBSTONE_RETENTION_MS,
): MemoryTombstonePurgeResult => {
  let purgedCount: number = 0;
  const next: MemoryRecord[] = records.filter((record: MemoryRecord): boolean => {
    if (record.deleted !== true) return true;
    if (record.dirty === true) return true;
    const confirmedAt = record.deletedSyncedAt;
    if (typeof confirmedAt === 'number' && confirmedAt > 0 && now - confirmedAt >= retentionMs) {
      purgedCount += 1;
      return false;
    }
    return true;
  });
  return { records: purgedCount > 0 ? next : records, changed: purgedCount > 0, purgedCount };
};
