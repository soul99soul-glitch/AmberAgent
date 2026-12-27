package app.amber.feature.macgateway

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.agent.data.db.entity.MemoryEntity
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.memory.store.peerSource
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val MemorySyncWireJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
}

/** C-MEM-V1 transport record (`SyncMemory`). */
@Serializable
data class SyncMemoryDto(
    val uid: String,
    val rev: Long = 0L,
    val scope: String,
    val kind: String,
    val content: String,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val deleted: Boolean = false,
    val expiresAt: Long? = null,
    val confidence: Float = 1f,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val originDeviceId: String = "",
    val originDeviceName: String = "",
    val agentId: String = "global",
)

/** Response for `GET /v2/memory/changes?since=<rev>&limit=1..200`. */
@Serializable
data class MemoryChangesResponseDto(
    val items: List<SyncMemoryDto> = emptyList(),
    val nextRev: Long = 0L,
    val hasMore: Boolean = false,
    val resetRequired: Boolean = false,
)

/** Single operation in `POST /v2/memory/batch`. */
@Serializable
data class MemoryBatchOpDto(
    val opId: String,
    val uid: String,
    val baseRev: Long,
    val op: String,
    val record: SyncMemoryDto? = null,
)

/** Request body for `POST /v2/memory/batch` (max 50 ops, max 128 KiB UTF-8). */
@Serializable
data class MemoryBatchRequestDto(
    val ops: List<MemoryBatchOpDto>,
)

/** Per-operation outcome returned by `POST /v2/memory/batch`. */
@Serializable
data class MemoryBatchResultItemDto(
    val opId: String = "",
    val uid: String = "",
    val status: String = "",
    val rev: Long = 0L,
    val canonicalUid: String? = null,
    val current: SyncMemoryDto? = null,
    val reason: String? = null,
)

/** Response body for `POST /v2/memory/batch`. */
@Serializable
data class MemoryBatchResponseDto(
    val results: List<MemoryBatchResultItemDto> = emptyList(),
    val memoryRev: Long = 0L,
)

data class MemorySyncTarget(
    val gatewayId: String,
    val deviceId: String,
    val client: MacGatewayClient,
    val deviceName: String = "Android",
)

/**
 * Per-gateway persistent state for C-MEM-V1 memory sync (`memoryCursor`, opt-in sync switch,
 * and first-enable initialization watermark).
 */
interface MemorySyncStateStore {
    suspend fun cursorFor(gatewayId: String): Long
    suspend fun setCursor(gatewayId: String, cursor: Long)
    suspend fun isEnabledFor(gatewayId: String): Boolean
    suspend fun setEnabledFor(gatewayId: String, enabled: Boolean)
    suspend fun isInitializedFor(gatewayId: String): Boolean
    suspend fun setInitializedFor(gatewayId: String, initialized: Boolean)
    suspend fun lastSyncedGatewayId(): String?
    suspend fun setLastSyncedGatewayId(gatewayId: String)
}

class DataStoreMemorySyncStateStore(
    private val dataStore: DataStore<Preferences>,
) : MemorySyncStateStore {
    private fun cursorKey(gatewayId: String) = longPreferencesKey("memory_sync_cursor_$gatewayId")
    private fun enabledKey(gatewayId: String) = booleanPreferencesKey("cloudFullMemorySyncEnabled_$gatewayId")
    private fun initializedKey(gatewayId: String) = booleanPreferencesKey("full_memory_sync_initialized_$gatewayId")
    private val lastGatewayKey = stringPreferencesKey("memory_sync_last_gateway_id")

    override suspend fun cursorFor(gatewayId: String): Long =
        dataStore.data.first()[cursorKey(gatewayId)] ?: 0L

    override suspend fun setCursor(gatewayId: String, cursor: Long) {
        dataStore.edit { it[cursorKey(gatewayId)] = cursor.coerceAtLeast(0L) }
    }

    override suspend fun isEnabledFor(gatewayId: String): Boolean =
        dataStore.data.first()[enabledKey(gatewayId)] ?: false

    override suspend fun setEnabledFor(gatewayId: String, enabled: Boolean) {
        dataStore.edit { it[enabledKey(gatewayId)] = enabled }
    }

    override suspend fun isInitializedFor(gatewayId: String): Boolean =
        dataStore.data.first()[initializedKey(gatewayId)] ?: false

    override suspend fun setInitializedFor(gatewayId: String, initialized: Boolean) {
        dataStore.edit { it[initializedKey(gatewayId)] = initialized }
    }

    override suspend fun lastSyncedGatewayId(): String? =
        dataStore.data.first()[lastGatewayKey]

    override suspend fun setLastSyncedGatewayId(gatewayId: String) {
        dataStore.edit { it[lastGatewayKey] = gatewayId }
    }
}

class InMemoryMemorySyncStateStore : MemorySyncStateStore {
    private val cursors = mutableMapOf<String, Long>()
    private val enabledFlags = mutableMapOf<String, Boolean>()
    private val initializedFlags = mutableMapOf<String, Boolean>()
    private var lastGateway: String? = null

    override suspend fun cursorFor(gatewayId: String): Long = cursors[gatewayId] ?: 0L
    override suspend fun setCursor(gatewayId: String, cursor: Long) {
        cursors[gatewayId] = cursor.coerceAtLeast(0L)
    }
    override suspend fun isEnabledFor(gatewayId: String): Boolean = enabledFlags[gatewayId] ?: false
    override suspend fun setEnabledFor(gatewayId: String, enabled: Boolean) {
        enabledFlags[gatewayId] = enabled
    }
    override suspend fun isInitializedFor(gatewayId: String): Boolean = initializedFlags[gatewayId] ?: false
    override suspend fun setInitializedFor(gatewayId: String, initialized: Boolean) {
        initializedFlags[gatewayId] = initialized
    }
    override suspend fun lastSyncedGatewayId(): String? = lastGateway
    override suspend fun setLastSyncedGatewayId(gatewayId: String) {
        lastGateway = gatewayId
    }
}

/**
 * Coordinates `C-MEM-V1` bidirectional star synchronization between local Room [MemoryRepository]
 * and the paired cloud gateway (`/v2/memory/batch` + `/v2/memory/changes`).
 *
 * Guarantees:
 * - Single [Mutex] serializes all push/pull cycles.
 * - Push dirty local records in <=50-op / <=128 KiB batches first, then pull pages until `hasMore=false`.
 * - Enforces I2 (`fromSync` never sets `dirty`, never touches `MemoryEntity.revision`, never triggers listener).
 * - Enforces I6 (only global and specialist bot `core`/`long_term` in allowed kinds, never `short_term`/`topic`/`localOnly`/sensitive/Hub).
 * - Handles `duplicate`, `conflict`, `rejected`, `resetRequired`, first-enable UUID backfill, and 30-day tombstone purge.
 */
class MemoryCloudSyncCoordinator(
    private val repository: MemoryRepository,
    private val stateStore: MemorySyncStateStore,
    private val scope: CoroutineScope,
    private val targetProvider: suspend () -> MemorySyncTarget?,
    private val onAuthFailure: suspend (MacGatewayClient, MacGatewayException) -> Unit = { _, _ -> },
    private val debounceMs: Long = DEFAULT_LOCAL_DEBOUNCE_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val pullPageLimit: Int = DEFAULT_PULL_PAGE_LIMIT,
) {
    private val syncMutex = Mutex()
    private val debounceLock = Any()
    private var debouncedSyncJob: Job? = null

    init {
        repository.setLocalMutationListener {
            scheduleDebouncedSync(TRIGGER_LOCAL_MUTATION)
        }
    }

    fun resetConnectionSession() {
        synchronized(debounceLock) {
            debouncedSyncJob?.cancel()
            debouncedSyncJob = null
        }
    }

    fun scheduleDebouncedSync(trigger: String = TRIGGER_LOCAL_MUTATION) {
        synchronized(debounceLock) {
            debouncedSyncJob?.cancel()
            debouncedSyncJob = scope.launch {
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                // A later edit should debounce its own pass without cancelling an in-flight acknowledgement.
                scope.launch { syncMemory(trigger = trigger) }
            }
        }
    }

    suspend fun onRemoteMemoryRev(serverMemoryRev: Long, source: MacGatewayClient? = null) {
        if (serverMemoryRev <= 0L) return
        val target = targetProvider() ?: return
        if (source != null && source !== target.client) return
        if (!stateStore.isEnabledFor(target.gatewayId)) return
        val cursor = stateStore.cursorFor(target.gatewayId)
        val hasDirty = repository.hasDirtyMemories()
        if (serverMemoryRev > cursor || hasDirty) {
            syncMemory(trigger = TRIGGER_REVISION_HINT, hint = serverMemoryRev, source = source)
        }
    }

    suspend fun syncMemory(
        trigger: String = TRIGGER_MANUAL,
        hint: Long? = null,
        source: MacGatewayClient? = null,
    ): Boolean = syncMutex.withLock {
        val target = targetProvider() ?: return@withLock false
        val client = target.client
        val gatewayId = target.gatewayId
        if (source != null && source !== client) return@withLock false
        if (!stateStore.isEnabledFor(gatewayId)) return@withLock false

        // First-enable backfill (and gateway-switch hygiene).
        val previousGateway = stateStore.lastSyncedGatewayId()
        val switchedGateway = previousGateway != null && previousGateway != gatewayId
        if (switchedGateway || !stateStore.isInitializedFor(gatewayId)) {
            // Room has one syncedRev per row, including when returning to an already paired gateway.
            stateStore.setCursor(gatewayId, 0L)
            repository.backfillSyncEligibleRecordsForFirstSync(resetSyncedRev = switchedGateway)
            stateStore.setInitializedFor(gatewayId, true)
        }
        if (previousGateway != gatewayId) stateStore.setLastSyncedGatewayId(gatewayId)

        // Purge confirmed tombstones older than 30 days.
        repository.purgeConfirmedTombstones(cutoffMs = nowMs() - TOMBSTONE_RETENTION_MS)

        val currentCursor = stateStore.cursorFor(gatewayId)
        val hasDirty = repository.hasDirtyMemories()
        if (trigger == TRIGGER_REVISION_HINT && !hasDirty && hint != null && hint <= currentCursor) {
            return@withLock true
        }

        // Phase 1: Push dirty local mutations in bounded batches.
        if (!pushDirtyLocked(target, trigger)) {
            return@withLock false
        }

        // Phase 2: Pull incremental changes until hasMore == false (handling resetRequired).
        pullChangesLocked(target)
    }

    private suspend fun canSync(target: MemorySyncTarget): Boolean =
        targetProvider()?.client === target.client && stateStore.isEnabledFor(target.gatewayId)

    private data class PlannedPushOp(
        val entity: MemoryEntity,
        val op: MemoryBatchOpDto,
        val encodedBytes: Int,
    )

    private suspend fun pushDirtyLocked(
        target: MemorySyncTarget,
        trigger: String,
    ): Boolean {
        val dirtyEntities = repository.getDirtyMemories()
        var index = 0
        while (index < dirtyEntities.size) {
            if (!canSync(target)) return false
            val batch = mutableListOf<PlannedPushOp>()
            var bytes = BATCH_ENVELOPE_BYTES
            while (index < dirtyEntities.size && batch.size < MAX_BATCH_OPS) {
                // Privacy and deletion may change while an earlier HTTP batch is in flight.
                val entity = repository.ensureUidForSync(dirtyEntities[index])
                if (entity == null || !entity.dirty) {
                    index++
                    continue
                }
                val planned = planPush(entity, target)
                if (planned == null) {
                    repository.clearDirtyWithoutSync(entity)
                    index++
                    continue
                }
                val cost = planned.encodedBytes + if (batch.isEmpty()) 0 else 1
                if (bytes + cost > MAX_BATCH_BYTES) break
                batch += planned
                bytes += cost
                index++
            }
            if (batch.isEmpty()) continue

            val request = MemoryBatchRequestDto(ops = batch.map { it.op })
            if (!canSync(target)) return false
            val response = try {
                target.client.postMemoryBatch(request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: MacGatewayException.Unauthorized) {
                onAuthFailure(target.client, auth)
                return false
            } catch (forbidden: MacGatewayException.Forbidden) {
                onAuthFailure(target.client, forbidden)
                return false
            } catch (_: MacGatewayException.NotFound) {
                // Older gateway without /v2/memory/batch; degrade silently and preserve dirty.
                return false
            } catch (server: MacGatewayException.Server) {
                Log.w(TAG, "POST /v2/memory/batch failed with HTTP ${server.statusCode} on $trigger")
                return false
            } catch (_: Throwable) {
                // Transient/network error: preserve dirty for foreground/network-recovery retry.
                return false
            }

            if (targetProvider()?.client !== target.client) return false

            val results = response.results.associateBy { it.opId }
            for (item in batch) {
                val result = results[item.op.opId] ?: return false
                if (result.uid != item.op.uid || !applyPushResultItem(item.entity, result, trigger, target.deviceId)) return false
            }
        }
        return true
    }

    private fun planPush(entity: MemoryEntity, target: MemorySyncTarget): PlannedPushOp? {
        if (!MemoryRepository.isSyncEligibleForUpload(entity)) return null
        val uid = entity.uid?.takeIf { it.isNotBlank() } ?: return null
        // The cloud may have accepted an upsert even when its response was lost (baseRev still zero).
        val op = MemoryBatchOpDto(
            opId = UUID.randomUUID().toString(),
            uid = uid,
            baseRev = entity.syncedRev,
            op = if (entity.deleted) OP_DELETE else OP_UPSERT,
            record = if (entity.deleted) null else entity.toSyncMemoryDto(target),
        )
        val bytes = MemorySyncWireJson.encodeToString(MemoryBatchOpDto.serializer(), op)
            .toByteArray(Charsets.UTF_8).size
        if (bytes + BATCH_ENVELOPE_BYTES > MAX_BATCH_BYTES) {
            Log.w(TAG, "Memory #${entity.id} exceeds the 128 KiB batch limit")
            return null
        }
        return PlannedPushOp(entity, op, bytes)
    }

    private suspend fun applyPushResultItem(
        pushed: MemoryEntity,
        result: MemoryBatchResultItemDto,
        trigger: String,
        localId: String,
    ): Boolean {
        when (result.status) {
            STATUS_APPLIED, STATUS_UNCHANGED -> {
                val current = result.current
                if (current != null) {
                    applyRemote(current, localId, expectedPush = pushed, pushAccepted = true)
                } else {
                    repository.markPushResultApplied(pushed, result.rev, confirmedAtMs = nowMs())
                }
            }

            STATUS_DUPLICATE -> {
                val canonicalUid = result.canonicalUid?.takeIf { it.isNotBlank() } ?: return false
                val current = result.current
                if (current != null) {
                    // A canonical row predating the pull cursor must be applied with its UID remap.
                    if (current.uid != canonicalUid) return false
                    val differentPeer = current.originDeviceId.isNotBlank() &&
                        current.originDeviceId != (pushed.peerSource()?.originDeviceId ?: localId)
                    if (differentPeer || MemoryRepository.normalizeSyncAgentId(current.agentId) != repository.syncAgentId(pushed)) {
                        // An older gateway may deduplicate solely by text across devices.
                        repository.clearDirtyWithoutSync(pushed)
                        applyRemote(current, localId)
                    } else {
                        applyRemote(current, localId, duplicateOf = pushed)
                    }
                } else {
                    repository.markPushResultDuplicate(pushed, canonicalUid, result.rev)
                }
            }

            STATUS_CONFLICT -> {
                val current = result.current ?: return false
                applyRemote(current, localId, expectedPush = pushed)
            }

            STATUS_REJECTED -> {
                Log.w(TAG, "Memory #${pushed.id} rejected by cloud on $trigger (reason=${result.reason})")
                repository.clearDirtyWithoutSync(pushed, rejected = true)
            }

            else -> return false
        }
        return true
    }

    private suspend fun applyRemote(
        item: SyncMemoryDto,
        localId: String,
        expectedPush: MemoryEntity? = null,
        pushAccepted: Boolean = false,
        duplicateOf: MemoryEntity? = null,
    ) {
        val origin = item.originDeviceId
        val peer = origin.isNotBlank() && origin != localId
        repository.applyRemoteMemoryFromSync(
            agentId = item.agentId,
            originDeviceId = when {
                peer -> origin
                origin.isBlank() -> null
                else -> ""
            },
            originDeviceName = if (peer) syncDeviceLabel(item.originDeviceName) else null,
            uid = item.uid,
            rev = item.rev,
            scopeWire = item.scope,
            kindWire = item.kind,
            content = item.content,
            pinned = item.pinned,
            archived = item.archived,
            deleted = item.deleted,
            expiresAt = item.expiresAt,
            confidence = item.confidence,
            createdAtMs = item.createdAtMs,
            updatedAtMs = item.updatedAtMs,
            expectedPush = expectedPush,
            pushAccepted = pushAccepted,
            duplicateOf = duplicateOf,
            confirmedAtMs = nowMs(),
        )
    }

    private suspend fun pullChangesLocked(target: MemorySyncTarget): Boolean {
        var cursor = stateStore.cursorFor(target.gatewayId)
        var seenRemoteUids: MutableSet<String>? = null

        while (canSync(target)) {
            val page = try {
                target.client.getMemoryChanges(since = cursor, limit = pullPageLimit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: MacGatewayException.Unauthorized) {
                onAuthFailure(target.client, auth)
                return false
            } catch (forbidden: MacGatewayException.Forbidden) {
                onAuthFailure(target.client, forbidden)
                return false
            } catch (_: MacGatewayException.NotFound) {
                // Older gateway without /v2/memory/changes; degrade silently.
                return false
            } catch (error: Exception) {
                Log.w(TAG, "pullMemoryChanges failed: ${error::class.java.simpleName}")
                return false
            }

            if (!canSync(target)) return false
            if (page.resetRequired) {
                if (seenRemoteUids != null) return false
                // Keep the expired cursor durable until every page and the orphan requeue are committed.
                // After interruption the same cursor will request a fresh full snapshot.
                cursor = 0L
                seenRemoteUids = mutableSetOf()
                continue
            }
            if (page.hasMore && page.nextRev <= cursor) return false
            for (item in page.items) {
                seenRemoteUids?.add(item.uid)
                applyRemote(item, target.deviceId)
            }
            cursor = maxOf(cursor, page.nextRev)
            if (seenRemoteUids == null) {
                stateStore.setCursor(target.gatewayId, cursor)
                if (!page.hasMore) return true
            } else if (!page.hasMore) {
                val requeued = repository.markUnknownLocalMemoriesDirtyForReset(seenRemoteUids)
                stateStore.setCursor(target.gatewayId, cursor)
                return requeued == 0 || pushDirtyLocked(target, TRIGGER_RESET_RECOVER_PUSH)
            }
        }
        return false
    }

    private fun MemoryEntity.toSyncMemoryDto(target: MemorySyncTarget): SyncMemoryDto = SyncMemoryDto(
        uid = uid.orEmpty(),
        rev = syncedRev,
        scope = scope,
        kind = kind,
        content = content,
        pinned = pinned,
        archived = archived,
        deleted = deleted,
        expiresAt = expiresAt,
        confidence = confidence,
        createdAtMs = createdAt,
        updatedAtMs = updatedAt,
        originDeviceId = target.deviceId,
        originDeviceName = target.deviceName,
        agentId = repository.syncAgentId(this),
    )

    companion object {
        private const val TAG = "MemoryCloudSync"
        const val DEFAULT_LOCAL_DEBOUNCE_MS = 3_000L
        const val DEFAULT_PULL_PAGE_LIMIT = 200
        const val MAX_BATCH_OPS = 50
        const val MAX_BATCH_BYTES = 128 * 1024
        private const val BATCH_ENVELOPE_BYTES = 10 // {"ops":[]}
        const val TOMBSTONE_RETENTION_MS = 30L * 24L * 60L * 60L * 1_000L

        const val OP_UPSERT = "upsert"
        const val OP_DELETE = "delete"

        const val STATUS_APPLIED = "applied"
        const val STATUS_UNCHANGED = "unchanged"
        const val STATUS_DUPLICATE = "duplicate"
        const val STATUS_CONFLICT = "conflict"
        const val STATUS_REJECTED = "rejected"

        const val TRIGGER_COLD_START = "cold_start"
        const val TRIGGER_PAIRING = "pairing"
        const val TRIGGER_FOREGROUND = "foreground"
        const val TRIGGER_NETWORK_RECOVERED = "network_recovered"
        const val TRIGGER_REVISION_HINT = "revision_hint"
        const val TRIGGER_LOCAL_MUTATION = "local_mutation"
        const val TRIGGER_TOGGLE_ENABLED = "toggle_enabled"
        const val TRIGGER_MANUAL = "manual"
        const val TRIGGER_RESET_RECOVER_PUSH = "reset_recover_push"
    }
}
