// MemorySync — 鸿蒙端 C-MEM-V1 记忆双向同步编排器
// 协议依据：edge-cloud-fusion-spec-final.md §3.2 / §3.5（I2/I4/I6）/ §5（P2b）/ §6
//
// 核心约束：
// - 互斥串行执行 syncMemory()：先推 dirty 批次（≤50 条、≤128 KiB）→ 再按 memoryCursor 循环拉取直到 hasMore=false
// - 防回环（I2）：fromSync 写库绝不置 dirty、绝不触发本地变更监听
// - 隐私与隔离（I6）：仅同步全局 core/long_term 且非 topic/localOnly/敏感词；同步开关默认开
// - resetRequired=true：游标归零全量拉取，云端未知的本地 uid 置 dirty 重推一遍
// - 触发时机：前台恢复、本地写入防抖 3s、memoryRev > memoryCursor 提示、网络恢复

import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  KeyValueStore,
  MemoryRecord,
  MemorySyncChangesResponse,
  MemorySyncBatchRequest,
  MemorySyncBatchResponse,
  MemorySyncPushBatch,
  MemoryLegacyMigrationResult,
  MemoryBatchApplyResult,
  MemoryRemoteApplyResult,
  MemoryResetMarkResult,
  MemoryTombstonePurgeResult,
} from '@amber/chat-domain';
import {
  MEMORY_SYNC_CHANGES_MAX_LIMIT,
  MEMORY_SYNC_LOCAL_WRITE_DEBOUNCE_MS,
  MEMORY_TOMBSTONE_RETENTION_MS,
  prepareLegacyRecordsForCloudSync,
  buildMemorySyncPushBatches,
  currentMemoryPushBatch,
  applyMemoryBatchPushResults,
  applyRemoteMemoryChanges,
  markUnknownUidsDirtyAfterReset,
  purgeExpiredConfirmedTombstones,
} from '@amber/chat-domain';
import { resolveChatKvStore } from './ChatKvStoreProvider.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  clearRevokedGatewayPairing,
  loadCloudPreferredGatewayConnection,
  sameApprovalPairing,
  type MacGatewayConnection,
} from './MacGatewayClient.ets';
import {
  getMemorySyncStorePort,
  registerMemoryLocalMutationListener,
  type MemorySyncStoreMutation,
  type MemorySyncStorePort,
} from './MemoryStore.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.MemorySync';

export const MEMORY_CLOUD_SYNC_ENABLED_KEY: string = 'memory_cloud_sync_enabled_v1';
export const MEMORY_SYNC_CURSOR_KEY_PREFIX: string = 'memory_sync_cursor_v1:';
export const MEMORY_SYNC_MIGRATED_KEY_PREFIX: string = 'memory_sync_migrated_v1:';
export const APP_STORAGE_MEMORY_SYNC_ENABLED: string = 'memoryCloudSyncEnabled';

export type MemorySyncTrigger =
  | 'foreground'
  | 'local_write'
  | 'rev_hint'
  | 'network_recovered'
  | 'dialogue_connected'
  | 'toggle_enabled'
  | 'manual';

export type MemorySyncRunStatus =
  | 'synced'
  | 'noop'
  | 'disabled'
  | 'unpaired'
  | 'unsupported'
  | 'revoked'
  | 'error';

export interface MemorySyncRunResult {
  status: MemorySyncRunStatus;
  cursor: number;
  pushedBatches: number;
  rejectedCount?: number;
  pulledPages: number;
  resetHandled: boolean;
  purgedTombstones: number;
  errorMessage?: string;
}

export interface MemoryGatewayClientLike {
  getMemoryChanges(since?: number, limit?: number): Promise<MemorySyncChangesResponse>;
  postMemoryBatch(req: MemorySyncBatchRequest): Promise<MemorySyncBatchResponse>;
}

export interface MemoryCloudSyncDeps {
  kvStore: KeyValueStore;
  store: MemorySyncStorePort;
  loadConnection: () => Promise<MacGatewayConnection | null>;
  createClient: (conn: MacGatewayConnection) => MemoryGatewayClientLike;
  onGatewayRevoked?: (conn: MacGatewayConnection, err: MacGatewayError) => Promise<void>;
  localWriteDebounceMs?: number;
  now?: () => number;
  generateUid?: () => string;
  generateOpId?: () => string;
  tombstoneRetentionMs?: number;
}

interface QueuedMemorySyncRequest {
  epoch: number;
  trigger: MemorySyncTrigger;
  hintRev?: number;
  explicitConn?: MacGatewayConnection | null;
}

interface PushLoopOutcome {
  ok: boolean;
  status: MemorySyncRunStatus;
  batchesSent: number;
  rejectedCount: number;
  errorMessage?: string;
}

interface PullLoopOutcome {
  ok: boolean;
  status: MemorySyncRunStatus;
  cursor: number;
  pagesPulled: number;
  resetHandled: boolean;
  needsRepush: boolean;
  errorMessage?: string;
}

const isAuthRevokedError = (err: MacGatewayError): boolean =>
  err.kind === 'unauthorized' || err.statusCode === 401
  || (err.statusCode === 403 && err.errorCode === 'device_revoked');

const isEndpointUnsupportedError = (err: MacGatewayError): boolean =>
  err.statusCode === 404 || err.statusCode === 405 || err.statusCode === 501;

const cursorKeyForGateway = (gatewayId: string): string => `${MEMORY_SYNC_CURSOR_KEY_PREFIX}${gatewayId}`;
const migratedKeyForGateway = (gatewayId: string): string => `${MEMORY_SYNC_MIGRATED_KEY_PREFIX}${gatewayId}`;

export const publishMemorySyncEnabledToAppStorage = (enabled: boolean): void => {
  try {
    AppStorage.setOrCreate<boolean>(APP_STORAGE_MEMORY_SYNC_ENABLED, enabled);
  } catch (_e) {
    // 非 UI 测试宿主忽略 AppStorage 未初始化
  }
};

export class MemoryCloudSynchronizer {
  private readonly deps: MemoryCloudSyncDeps;
  private readonly debounceMs: number;
  private readonly tombstoneRetentionMs: number;
  private syncRunning: boolean = false;
  private queuedRequest: QueuedMemorySyncRequest | null = null;
  private queuedResolvers: Array<(res: MemorySyncRunResult) => void> = [];
  private debounceTimer: number = -1;
  private pairingEpoch: number = 0;
  private interruptedStatus: 'unpaired' | 'disabled' = 'unpaired';

  constructor(deps: MemoryCloudSyncDeps) {
    this.deps = deps;
    const configuredDebounce: number | undefined = deps.localWriteDebounceMs;
    this.debounceMs = configuredDebounce !== undefined && Number.isFinite(configuredDebounce) && configuredDebounce >= 0
      ? Math.floor(configuredDebounce)
      : MEMORY_SYNC_LOCAL_WRITE_DEBOUNCE_MS;
    const configuredRetention: number | undefined = deps.tombstoneRetentionMs;
    this.tombstoneRetentionMs = configuredRetention !== undefined && Number.isFinite(configuredRetention) && configuredRetention > 0
      ? Math.floor(configuredRetention)
      : MEMORY_TOMBSTONE_RETENTION_MS;
  }

  private now(): number {
    return this.deps.now !== undefined ? this.deps.now() : Date.now();
  }

  private clearDebounceTimer(): void {
    if (this.debounceTimer !== -1) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = -1;
    }
  }

  async isEnabled(): Promise<boolean> {
    try {
      const raw: string | null = await this.deps.kvStore.get(MEMORY_CLOUD_SYNC_ENABLED_KEY);
      // §6 拍板：记忆云同步默认开启
      const enabled: boolean = raw !== 'false' && raw !== '0';
      publishMemorySyncEnabledToAppStorage(enabled);
      return enabled;
    } catch (_e) {
      return false;
    }
  }

  async setEnabled(enabled: boolean, explicitConn?: MacGatewayConnection | null): Promise<boolean> {
    await this.deps.kvStore.put(MEMORY_CLOUD_SYNC_ENABLED_KEY, enabled ? 'true' : 'false');
    publishMemorySyncEnabledToAppStorage(enabled);
    if (!enabled) {
      this.pairingEpoch += 1;
      this.interruptedStatus = 'disabled';
      this.clearDebounceTimer();
      return false;
    }
    this.syncMemory('toggle_enabled', undefined, explicitConn).catch((): void => {});
    return true;
  }

  async getCursor(gatewayId: string): Promise<number> {
    if (gatewayId.trim().length === 0) return 0;
    const raw: string | null = await this.deps.kvStore.get(cursorKeyForGateway(gatewayId));
    if (raw === null) return 0;
    const parsed: number = Number(raw);
    return Number.isFinite(parsed) && parsed >= 0 ? Math.floor(parsed) : 0;
  }

  async setCursor(gatewayId: string, rev: number): Promise<void> {
    if (gatewayId.trim().length === 0) return;
    const safeRev: number = Number.isFinite(rev) && rev >= 0 ? Math.floor(rev) : 0;
    await this.deps.kvStore.put(cursorKeyForGateway(gatewayId), String(safeRev));
  }

  scheduleLocalWriteSync(): void {
    this.clearDebounceTimer();
    if (this.debounceMs === 0) {
      this.syncMemory('local_write').catch((): void => {});
      return;
    }
    this.debounceTimer = setTimeout((): void => {
      this.debounceTimer = -1;
      this.syncMemory('local_write').catch((): void => {});
    }, this.debounceMs);
  }

  handleGatewayUnpaired(_previousGatewayId?: string): void {
    this.pairingEpoch += 1;
    this.interruptedStatus = 'unpaired';
    this.clearDebounceTimer();
  }

  private async resolveConnection(
    explicitConn?: MacGatewayConnection | null,
  ): Promise<MacGatewayConnection | null> {
    if (explicitConn === null) return null;
    try {
      const current: MacGatewayConnection | null = await this.deps.loadConnection();
      return explicitConn === undefined || sameApprovalPairing(current, explicitConn) ? current : null;
    } catch (_e) {
      return null;
    }
  }

  private async handleRevoked(conn: MacGatewayConnection, err: MacGatewayError, epoch: number): Promise<void> {
    if (await this.resolveConnection(conn) === null || epoch !== this.pairingEpoch) return;
    hilog.warn(DOMAIN, TAG, 'memory sync gateway auth revoked (%{public}d): %{public}s', err.statusCode, err.message);
    if (this.deps.onGatewayRevoked !== undefined) {
      try {
        await this.deps.onGatewayRevoked(conn, err);
      } catch (_e) {
        // 忽略清理异常
      }
    }
    this.handleGatewayUnpaired(conn.gatewayId);
  }

  /**
   * 串行同步入口 syncMemory(trigger, hintRev?, explicitConn?)
   * 互斥执行，并发调用合并排队。
   */
  async syncMemory(
    trigger: MemorySyncTrigger,
    hintRev?: number,
    explicitConn?: MacGatewayConnection | null,
  ): Promise<MemorySyncRunResult> {
    if (trigger !== 'local_write') {
      this.clearDebounceTimer();
    }
    const normalizedHint: number | undefined = typeof hintRev === 'number' && Number.isFinite(hintRev) && hintRev >= 0
      ? Math.floor(hintRev)
      : undefined;

    if (this.syncRunning) {
      const prevHint: number | undefined = this.queuedRequest?.hintRev;
      let mergedHint: number | undefined = normalizedHint;
      if (prevHint !== undefined && normalizedHint !== undefined) {
        mergedHint = Math.max(prevHint, normalizedHint);
      } else if (normalizedHint === undefined) {
        mergedHint = undefined;
      }
      const nextQueued: QueuedMemorySyncRequest = {
        epoch: this.pairingEpoch,
        trigger: trigger === 'rev_hint' && this.queuedRequest !== null && this.queuedRequest.trigger !== 'rev_hint'
          ? this.queuedRequest.trigger
          : trigger,
        hintRev: mergedHint,
        explicitConn: explicitConn !== undefined ? explicitConn : this.queuedRequest?.explicitConn,
      };
      this.queuedRequest = nextQueued;
      return await new Promise<MemorySyncRunResult>((resolve: (r: MemorySyncRunResult) => void): void => {
        this.queuedResolvers.push(resolve);
      });
    }

    this.syncRunning = true;
    const initial: QueuedMemorySyncRequest = {
      epoch: this.pairingEpoch,
      trigger,
      hintRev: normalizedHint,
      explicitConn,
    };
    return await this.drainSyncLoop(initial);
  }

  private async runRequest(req: QueuedMemorySyncRequest): Promise<MemorySyncRunResult> {
    if (req.epoch !== this.pairingEpoch) {
      return { status: this.interruptedStatus, cursor: 0, pushedBatches: 0, pulledPages: 0, resetHandled: false, purgedTombstones: 0 };
    }
    try {
      return await this.executeSyncOnce(req.trigger, req.hintRev, req.explicitConn);
    } catch (e) {
      return {
        status: 'error', cursor: 0, pushedBatches: 0, pulledPages: 0, resetHandled: false, purgedTombstones: 0,
        errorMessage: e instanceof Error ? e.message : String(e),
      };
    }
  }

  private async drainSyncLoop(initial: QueuedMemorySyncRequest): Promise<MemorySyncRunResult> {
    const firstResult: MemorySyncRunResult = await this.runRequest(initial);
    while (this.queuedRequest !== null) {
      const nextReq: QueuedMemorySyncRequest = this.queuedRequest;
      const resolvers: Array<(res: MemorySyncRunResult) => void> = this.queuedResolvers;
      this.queuedRequest = null;
      this.queuedResolvers = [];
      const nextResult: MemorySyncRunResult = await this.runRequest(nextReq);
      for (const resolve of resolvers) resolve(nextResult);
    }
    this.syncRunning = false;
    return firstResult;
  }

  private async ensureLegacyMigration(gatewayId: string): Promise<void> {
    const key: string = migratedKeyForGateway(gatewayId);
    const alreadyMigrated: boolean = (await this.deps.kvStore.get(key)) === 'true';
    if (alreadyMigrated) return;
    await this.deps.store.mutateFromSync<number>((records: MemoryRecord[]): MemorySyncStoreMutation<number> => {
      const migrated: MemoryLegacyMigrationResult = prepareLegacyRecordsForCloudSync(records, this.deps.generateUid);
      return {
        records: migrated.records,
        changed: migrated.changed,
        result: migrated.migratedCount,
      };
    });
    await this.deps.kvStore.put(key, 'true');
  }

  private async pushDirtyBatches(
    client: MemoryGatewayClientLike,
    conn: MacGatewayConnection,
    epoch: number,
  ): Promise<PushLoopOutcome> {
    let batchesSent: number = 0;
    let rejectedCount: number = 0;
    const records: MemoryRecord[] = await this.deps.store.readAllIncludingTombstones();
    const batches: MemorySyncPushBatch[] = buildMemorySyncPushBatches(
      records,
      conn.deviceId,
      this.deps.generateOpId,
      undefined,
      undefined,
      (id: number): void => { hilog.warn(DOMAIN, TAG, 'oversized memory #%{public}d left pending', id); },
    );
    for (const planned of batches) {
      // A previous HTTP round trip gave the user time to edit a pending row or make it private.
      const batch: MemorySyncPushBatch = batchesSent === 0 ? planned :
        currentMemoryPushBatch(planned, await this.deps.store.readAllIncludingTombstones());
      if (epoch !== this.pairingEpoch) {
        return { ok: false, status: this.interruptedStatus, batchesSent, rejectedCount };
      }
      if (batch.ops.length === 0) continue;
      try {
        const resp: MemorySyncBatchResponse = await client.postMemoryBatch({ ops: batch.ops });
        batchesSent += 1;
        if (epoch !== this.pairingEpoch) {
          return { ok: false, status: this.interruptedStatus, batchesSent, rejectedCount };
        }
        const applyRes: MemoryBatchApplyResult = await this.deps.store.mutateFromSync<MemoryBatchApplyResult>(
          (latest: MemoryRecord[]): MemorySyncStoreMutation<MemoryBatchApplyResult> => {
            const applied: MemoryBatchApplyResult = applyMemoryBatchPushResults(
              latest,
              batch,
              resp.results,
              this.now(),
            );
            return {
              records: applied.records,
              changed: applied.changed,
              result: applied,
            };
          },
        );
        if (applyRes.rejectedCount > 0) {
          rejectedCount += applyRes.rejectedCount;
          hilog.warn(DOMAIN, TAG, 'memory sync rejected %{public}d ops', applyRes.rejectedCount);
        }
      } catch (e) {
        if (e instanceof MacGatewayError) {
          if (isAuthRevokedError(e)) {
            await this.handleRevoked(conn, e, epoch);
            return { ok: false, status: 'revoked', batchesSent, rejectedCount, errorMessage: e.message };
          }
          if (isEndpointUnsupportedError(e)) {
            hilog.info(DOMAIN, TAG, 'memory sync batch endpoint unsupported (%{public}d)', e.statusCode);
            return { ok: false, status: 'unsupported', batchesSent, rejectedCount, errorMessage: e.message };
          }
        }
        // 网络/服务端错误：保留 dirty=true，中止本轮
        const msg: string = e instanceof Error ? e.message : String(e);
        hilog.warn(DOMAIN, TAG, 'memory sync push failed: %{public}s', msg);
        return { ok: false, status: 'error', batchesSent, rejectedCount, errorMessage: msg };
      }
    }
    return { ok: true, status: 'synced', batchesSent, rejectedCount };
  }

  private async pullFullAfterReset(
    client: MemoryGatewayClientLike,
    conn: MacGatewayConnection,
    epoch: number,
  ): Promise<PullLoopOutcome> {
    let cursor: number = 0;
    const seenCloudUids: Set<string> = new Set<string>();
    let pagesPulled: number = 0;

    while (true) {
      if (epoch !== this.pairingEpoch) {
        return { ok: false, status: this.interruptedStatus, cursor, pagesPulled, resetHandled: true, needsRepush: false };
      }
      const resp: MemorySyncChangesResponse = await client.getMemoryChanges(cursor, MEMORY_SYNC_CHANGES_MAX_LIMIT);
      pagesPulled += 1;
      if (epoch !== this.pairingEpoch) {
        return { ok: false, status: this.interruptedStatus, cursor, pagesPulled, resetHandled: true, needsRepush: false };
      }
      if (resp.resetRequired || (resp.hasMore && resp.nextRev <= cursor)) {
        throw new Error('记忆全量拉取游标失效');
      }
      for (const item of resp.items) {
        if (item.uid.length > 0) seenCloudUids.add(item.uid);
      }
      if (resp.items.length > 0) {
        await this.deps.store.mutateFromSync<MemoryRemoteApplyResult>(
          (latest: MemoryRecord[], allocateId: () => number): MemorySyncStoreMutation<MemoryRemoteApplyResult> => {
            const applied: MemoryRemoteApplyResult = applyRemoteMemoryChanges(latest, resp.items, allocateId, this.now());
            return { records: applied.records, changed: applied.changed, result: applied };
          },
        );
      }
      cursor = Math.max(cursor, resp.nextRev);
      if (!resp.hasMore) break;
    }

    const marked: MemoryResetMarkResult = await this.deps.store.mutateFromSync<MemoryResetMarkResult>(
      (latest: MemoryRecord[]): MemorySyncStoreMutation<MemoryResetMarkResult> => {
        const out: MemoryResetMarkResult = markUnknownUidsDirtyAfterReset(latest, seenCloudUids, this.deps.generateUid);
        return { records: out.records, changed: out.changed, result: out };
      },
    );

    // Until the complete inventory and dirty marks are durable, keep the old reset-triggering cursor.
    await this.setCursor(conn.gatewayId, cursor);
    return {
      ok: true,
      status: 'synced',
      cursor,
      pagesPulled,
      resetHandled: true,
      needsRepush: marked.markedCount > 0,
    };
  }

  private async pullChangesLoop(
    client: MemoryGatewayClientLike,
    conn: MacGatewayConnection,
    initialCursor: number,
    epoch: number,
  ): Promise<PullLoopOutcome> {
    let cursor: number = initialCursor;
    let pagesPulled: number = 0;
    try {
      while (true) {
        if (epoch !== this.pairingEpoch) {
          return { ok: false, status: this.interruptedStatus, cursor, pagesPulled, resetHandled: false, needsRepush: false };
        }
        const resp: MemorySyncChangesResponse = await client.getMemoryChanges(cursor, MEMORY_SYNC_CHANGES_MAX_LIMIT);
        pagesPulled += 1;
        if (epoch !== this.pairingEpoch) {
          return { ok: false, status: this.interruptedStatus, cursor, pagesPulled, resetHandled: false, needsRepush: false };
        }
        if (resp.resetRequired) {
          const resetRes: PullLoopOutcome = await this.pullFullAfterReset(client, conn, epoch);
          resetRes.pagesPulled += pagesPulled;
          return resetRes;
        }
        if (resp.hasMore && resp.nextRev <= cursor) throw new Error('记忆增量拉取游标未推进');
        if (resp.items.length > 0) {
          await this.deps.store.mutateFromSync<MemoryRemoteApplyResult>(
            (latest: MemoryRecord[], allocateId: () => number): MemorySyncStoreMutation<MemoryRemoteApplyResult> => {
              const applied: MemoryRemoteApplyResult = applyRemoteMemoryChanges(latest, resp.items, allocateId, this.now());
              return { records: applied.records, changed: applied.changed, result: applied };
            },
          );
        }
        const nextCursor: number = Math.max(cursor, resp.nextRev);
        if (nextCursor !== cursor) {
          cursor = nextCursor;
          await this.setCursor(conn.gatewayId, cursor);
        }
        if (!resp.hasMore) break;
      }
      return { ok: true, status: 'synced', cursor, pagesPulled, resetHandled: false, needsRepush: false };
    } catch (e) {
      if (e instanceof MacGatewayError) {
        if (isAuthRevokedError(e)) {
          await this.handleRevoked(conn, e, epoch);
          return {
            ok: false, status: 'revoked', cursor, pagesPulled, resetHandled: false, needsRepush: false,
            errorMessage: e.message,
          };
        }
        if (isEndpointUnsupportedError(e)) {
          hilog.info(DOMAIN, TAG, 'memory sync changes endpoint unsupported (%{public}d)', e.statusCode);
          return {
            ok: false, status: 'unsupported', cursor, pagesPulled, resetHandled: false, needsRepush: false,
            errorMessage: e.message,
          };
        }
      }
      const msg: string = e instanceof Error ? e.message : String(e);
      hilog.warn(DOMAIN, TAG, 'memory sync pull failed: %{public}s', msg);
      return {
        ok: false, status: 'error', cursor, pagesPulled, resetHandled: false, needsRepush: false,
        errorMessage: msg,
      };
    }
  }

  private async purgeConfirmedTombstones(): Promise<number> {
    const res: MemoryTombstonePurgeResult = await this.deps.store.mutateFromSync<MemoryTombstonePurgeResult>(
      (latest: MemoryRecord[]): MemorySyncStoreMutation<MemoryTombstonePurgeResult> => {
        const out: MemoryTombstonePurgeResult = purgeExpiredConfirmedTombstones(
          latest,
          this.now(),
          this.tombstoneRetentionMs,
        );
        return { records: out.records, changed: out.changed, result: out };
      },
    );
    return res.purgedCount;
  }

  private async executeSyncOnce(
    trigger: MemorySyncTrigger,
    hintRev?: number,
    explicitConn?: MacGatewayConnection | null,
  ): Promise<MemorySyncRunResult> {
    const epoch: number = this.pairingEpoch;
    const enabled: boolean = await this.isEnabled();
    if (!enabled) {
      return { status: 'disabled', cursor: 0, pushedBatches: 0, pulledPages: 0, resetHandled: false, purgedTombstones: 0 };
    }
    const conn: MacGatewayConnection | null = await this.resolveConnection(explicitConn);
    if (conn === null) {
      return { status: 'unpaired', cursor: 0, pushedBatches: 0, pulledPages: 0, resetHandled: false, purgedTombstones: 0 };
    }
    if (epoch !== this.pairingEpoch) {
      return { status: this.interruptedStatus, cursor: 0, pushedBatches: 0, pulledPages: 0, resetHandled: false, purgedTombstones: 0 };
    }
    await this.ensureLegacyMigration(conn.gatewayId);
    let cursor: number = await this.getCursor(conn.gatewayId);

    // rev_hint 快速短路：云端 memoryRev 未超过本地 cursor 且无待推 dirty 时 0 请求
    if (trigger === 'rev_hint' && hintRev !== undefined && hintRev <= cursor) {
      const currentRecords: MemoryRecord[] = await this.deps.store.readAllIncludingTombstones();
      const pendingBatches: MemorySyncPushBatch[] = buildMemorySyncPushBatches(
        currentRecords,
        conn.deviceId,
        this.deps.generateOpId,
      );
      if (pendingBatches.length === 0) {
        return { status: 'noop', cursor, pushedBatches: 0, pulledPages: 0, resetHandled: false, purgedTombstones: 0 };
      }
    }

    const client: MemoryGatewayClientLike = this.deps.createClient(conn);

    // 1. 先推 dirty 批次
    const pushRes: PushLoopOutcome = await this.pushDirtyBatches(client, conn, epoch);
    if (!pushRes.ok) {
      return {
        status: pushRes.status,
        cursor,
        pushedBatches: pushRes.batchesSent, rejectedCount: pushRes.rejectedCount,
        pulledPages: 0,
        resetHandled: false,
        purgedTombstones: 0,
        errorMessage: pushRes.errorMessage,
      };
    }

    // 2. 再按 memoryCursor 循环拉取直到 hasMore=false（含 resetRequired 全量拉取 + 未知本地 uid 重推）
    const pullRes: PullLoopOutcome = await this.pullChangesLoop(client, conn, cursor, epoch);
    cursor = pullRes.cursor;
    let totalPushed: number = pushRes.batchesSent;
    let rejectedCount: number = pushRes.rejectedCount;
    if (!pullRes.ok) {
      return {
        status: pullRes.status,
        cursor,
        pushedBatches: totalPushed, rejectedCount,
        pulledPages: pullRes.pagesPulled,
        resetHandled: pullRes.resetHandled,
        purgedTombstones: 0,
        errorMessage: pullRes.errorMessage,
      };
    }

    if (pullRes.needsRepush) {
      const repushRes: PushLoopOutcome = await this.pushDirtyBatches(client, conn, epoch);
      totalPushed += repushRes.batchesSent;
      rejectedCount += repushRes.rejectedCount;
      if (!repushRes.ok) {
        return {
          status: repushRes.status,
          cursor,
          pushedBatches: totalPushed, rejectedCount,
          pulledPages: pullRes.pagesPulled,
          resetHandled: pullRes.resetHandled,
          purgedTombstones: 0,
          errorMessage: repushRes.errorMessage,
        };
      }
    }

    // 3. 清理云端已确认满 30 天的本地墓碑
    const purgedTombstones: number = await this.purgeConfirmedTombstones();
    return {
      status: 'synced',
      cursor,
      pushedBatches: totalPushed, rejectedCount,
      pulledPages: pullRes.pagesPulled,
      resetHandled: pullRes.resetHandled,
      purgedTombstones,
    };
  }

  async observeRemoteMemoryRev(
    memoryRev: number | undefined,
    explicitConn?: MacGatewayConnection | null,
  ): Promise<MemorySyncRunResult | null> {
    if (typeof memoryRev !== 'number' || !Number.isFinite(memoryRev) || memoryRev <= 0) {
      return null;
    }
    return await this.syncMemory('rev_hint', Math.floor(memoryRev), explicitConn);
  }
}

let defaultSynchronizer: MemoryCloudSynchronizer | null = null;
let listenerRegistered: boolean = false;

export const getMemorySynchronizer = (): MemoryCloudSynchronizer => {
  if (defaultSynchronizer === null) {
    const kv: KeyValueStore = resolveChatKvStore();
    defaultSynchronizer = new MemoryCloudSynchronizer({
      kvStore: kv,
      store: getMemorySyncStorePort(),
      loadConnection: (): Promise<MacGatewayConnection | null> => loadCloudPreferredGatewayConnection(kv),
      createClient: (conn: MacGatewayConnection): MemoryGatewayClientLike => MacGatewayClient.of(conn),
      onGatewayRevoked: async (conn: MacGatewayConnection): Promise<void> => {
        await clearRevokedGatewayPairing(kv, conn);
      },
    });
  }
  if (!listenerRegistered) {
    listenerRegistered = true;
    registerMemoryLocalMutationListener((): void => {
      if (defaultSynchronizer !== null) {
        defaultSynchronizer.scheduleLocalWriteSync();
      }
    });
  }
  return defaultSynchronizer;
};

export const ensureMemorySyncInitialized = (): void => {
  const sync: MemoryCloudSynchronizer = getMemorySynchronizer();
  sync.isEnabled().catch((): void => {});
};

export const loadMemoryCloudSyncEnabled = (): Promise<boolean> =>
  getMemorySynchronizer().isEnabled();

export const setMemoryCloudSyncEnabled = (enabled: boolean): Promise<boolean> =>
  getMemorySynchronizer().setEnabled(enabled);

export const syncMemoryNow = (
  trigger: MemorySyncTrigger = 'manual',
  conn?: MacGatewayConnection | null,
): Promise<MemorySyncRunResult> => getMemorySynchronizer().syncMemory(trigger, undefined, conn);

export const syncMemoryOnForeground = (): void => {
  ensureMemorySyncInitialized();
  getMemorySynchronizer().syncMemory('foreground').catch((): void => {});
};

export const notifyMemorySyncNetworkRecovered = (conn?: MacGatewayConnection | null): void => {
  getMemorySynchronizer().syncMemory('network_recovered', undefined, conn).catch((): void => {});
};

export const observeGatewayMemoryRev = (
  memoryRev: number | undefined,
  conn?: MacGatewayConnection | null,
): void => {
  getMemorySynchronizer().observeRemoteMemoryRev(memoryRev, conn).catch((): void => {});
};

export const handleMemorySyncGatewayUnpaired = (previousGatewayId?: string): void => {
  getMemorySynchronizer().handleGatewayUnpaired(previousGatewayId);
};
