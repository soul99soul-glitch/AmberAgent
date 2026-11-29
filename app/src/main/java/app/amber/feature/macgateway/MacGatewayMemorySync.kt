package app.amber.feature.macgateway

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.agent.data.db.entity.MemoryEntity
import app.amber.core.memory.safety.isSensitiveMemoryContent
import app.amber.core.memory.store.MemoryRepository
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
)

/**
 * Per-gateway persistent state for C-MEM-V1 memory sync (`memoryCursor`, default-on sync switch,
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
    private fun enabledKey(gatewayId: String) = booleanPreferencesKey("memory_sync_enabled_$gatewayId")
    private fun initializedKey(gatewayId: String) = booleanPreferencesKey("memory_sync_initialized_$gatewayId")
    private val lastGatewayKey = stringPreferencesKey("memory_sync_last_gateway_id")

    override suspend fun cursorFor(gatewayId: String): Long =
        dataStore.data.first()[cursorKey(gatewayId)] ?: 0L

    override suspend fun setCursor(gatewayId: String, cursor: Long) {
        dataStore.edit { it[cursorKey(gatewayId)] = cursor.coerceAtLeast(0L) }
    }

    override suspend fun isEnabledFor(gatewayId: String): Boolean =
        dataStore.data.first()[enabledKey(gatewayId)] ?: true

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
    override suspend fun isEnabledFor(gatewayId: String): Boolean = enabledFlags[gatewayId] ?: true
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
 * - Enforces I6 (only global `core`/`long_term` in allowed kinds, never `short_term`/`topic`/`localOnly`/sensitive/Hub).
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
                syncMemory(trigger = trigger)
            }
        }
    }

    suspend fun hasDirtyMemories(): Boolean = repository.hasDirtyMemories()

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
        if (!stateStore.isInitializedFor(gatewayId)) {
            val previousGateway = stateStore.lastSyncedGatewayId()
            val switchedGateway = previousGateway != null && previousGateway != gatewayId
            repository.backfillSyncEligibleRecordsForFirstSync(resetSyncedRev = switchedGateway)
            stateStore.setInitializedFor(gatewayId, true)
            stateStore.setLastSyncedGatewayId(gatewayId)
        } else if (stateStore.lastSyncedGatewayId() != gatewayId) {
            stateStore.setLastSyncedGatewayId(gatewayId)
        }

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
        val pullOutcome = pullChangesLocked(target, trigger)
        if (!pullOutcome.succeeded) {
            return@withLock false
        }

        // If resetRequired occurred, re-push any active local sync-eligible records unknown to cloud.
        val knownRemoteUids = pullOutcome.resetKnownRemoteUids
        if (knownRemoteUids != null) {
            val reMarked = repository.markUnknownLocalMemoriesDirtyForReset(knownRemoteUids)
            if (reMarked > 0) {
                return@withLock pushDirtyLocked(target, TRIGGER_RESET_RECOVER_PUSH)
            }
        }
        true
    }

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
        if (dirtyEntities.isEmpty()) return true

        val planned = mutableListOf<PlannedPushOp>()
        for (raw in dirtyEntities) {
            if (raw.localOnly) {
                repository.clearDirtyWithoutSync(raw.id)
                continue
            }
            if (!MemoryRepository.isSyncEligibleBucketAndClassification(raw.assistantId, raw.scope, raw.kind)) {
                repository.clearDirtyWithoutSync(raw.id)
                continue
            }
            if (!raw.deleted && isSensitiveMemoryContent(raw.content)) {
                Log.w(TAG, "Skipping sensitive memory #${raw.id} during cloud sync push ($trigger)")
                repository.clearDirtyWithoutSync(raw.id)
                continue
            }
            if (raw.deleted && (raw.uid.isNullOrBlank() || raw.syncedRev <= 0L)) {
                // Deleted locally before cloud ever saw it; no remote tombstone needed.
                repository.clearDirtyWithoutSync(raw.id)
                continue
            }
            val entity = repository.ensureUidForSync(raw)
            val uid = entity.uid ?: continue
            val opId = UUID.randomUUID().toString()
            val opDto = if (entity.deleted) {
                MemoryBatchOpDto(
                    opId = opId,
                    uid = uid,
                    baseRev = entity.syncedRev,
                    op = OP_DELETE,
                    record = null,
                )
            } else {
                MemoryBatchOpDto(
                    opId = opId,
                    uid = uid,
                    baseRev = entity.syncedRev,
                    op = OP_UPSERT,
                    record = entity.toSyncMemoryDto(originDeviceId = target.deviceId),
                )
            }
            val encodedBytes = MemorySyncWireJson
                .encodeToString(MemoryBatchOpDto.serializer(), opDto)
                .toByteArray(Charsets.UTF_8)
                .size
            if (BATCH_ENVELOPE_BYTES + encodedBytes > MAX_BATCH_BYTES) {
                Log.w(TAG, "Memory #${entity.id} exceeds 128 KiB batch limit ($encodedBytes bytes); clearing dirty")
                repository.clearDirtyWithoutSync(entity.id)
                continue
            }
            planned += PlannedPushOp(entity = entity, op = opDto, encodedBytes = encodedBytes)
        }

        if (planned.isEmpty()) return true

        val batches = chunkPushOps(planned)
        for (batch in batches) {
            val request = MemoryBatchRequestDto(ops = batch.map { it.op })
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

            val byOpId = batch.associateBy { it.op.opId }
            val byUid = batch.associateBy { it.op.uid }
            for (result in response.results) {
                val matched = byOpId[result.opId] ?: byUid[result.uid] ?: continue
                applyPushResultItem(matched.entity, result, trigger)
            }
        }
        return true
    }

    private fun chunkPushOps(items: List<PlannedPushOp>): List<List<PlannedPushOp>> {
        val batches = mutableListOf<List<PlannedPushOp>>()
        var current = mutableListOf<PlannedPushOp>()
        var currentBytes = BATCH_ENVELOPE_BYTES
        for (item in items) {
            val additionalBytes = if (current.isEmpty()) item.encodedBytes else item.encodedBytes + 1
            if (current.isNotEmpty() &&
                (current.size >= MAX_BATCH_OPS || currentBytes + additionalBytes > MAX_BATCH_BYTES)
            ) {
                batches += current
                current = mutableListOf()
                currentBytes = BATCH_ENVELOPE_BYTES
            }
            current += item
            currentBytes += if (current.size == 1) item.encodedBytes else item.encodedBytes + 1
        }
        if (current.isNotEmpty()) {
            batches += current
        }
        return batches
    }

    private suspend fun applyPushResultItem(
        pushed: MemoryEntity,
        result: MemoryBatchResultItemDto,
        trigger: String,
    ) {
        when (result.status) {
            STATUS_APPLIED, STATUS_UNCHANGED -> {
                repository.markPushResultApplied(pushed = pushed, newRev = result.rev)
            }

            STATUS_DUPLICATE -> {
                val canonicalUid = result.canonicalUid?.takeIf { it.isNotBlank() }
                    ?: result.uid.takeIf { it.isNotBlank() }
                    ?: pushed.uid
                    ?: return
                repository.markPushResultDuplicate(
                    pushed = pushed,
                    canonicalUid = canonicalUid,
                    newRev = result.rev,
                )
            }

            STATUS_CONFLICT -> {
                val current = result.current
                if (current != null) {
                    repository.applyRemoteMemoryFromSync(
                        uid = current.uid,
                        rev = maxOf(current.rev, result.rev),
                        scopeWire = current.scope,
                        kindWire = current.kind,
                        content = current.content,
                        pinned = current.pinned,
                        archived = current.archived,
                        deleted = current.deleted,
                        expiresAt = current.expiresAt,
                        confidence = current.confidence,
                        createdAtMs = current.createdAtMs,
                        updatedAtMs = current.updatedAtMs,
                        fallbackLocalId = pushed.id,
                    )
                } else {
                    repository.clearDirtyWithoutSync(pushed.id)
                }
            }

            STATUS_REJECTED -> {
                Log.w(
                    TAG,
                    "Memory uid=${pushed.uid} rejected by cloud on $trigger (reason=${result.reason}); clearing dirty",
                )
                repository.clearDirtyWithoutSync(pushed.id)
            }

            else -> {
                Log.w(TAG, "Unknown memory batch status '${result.status}' for uid=${pushed.uid}; preserving dirty")
            }
        }
    }

    private data class PullOutcome(
        val succeeded: Boolean,
        val resetKnownRemoteUids: Set<String>? = null,
    )

    private suspend fun pullChangesLocked(
        target: MemorySyncTarget,
        trigger: String,
    ): PullOutcome {
        var cursor = stateStore.cursorFor(target.gatewayId)
        var resetTriggered = false
        var seenRemoteUids: MutableSet<String>? = null
        var pages = 0

        while (pages < MAX_PULL_PAGES) {
            pages++
            val page = try {
                target.client.getMemoryChanges(since = cursor, limit = pullPageLimit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: MacGatewayException.Unauthorized) {
                onAuthFailure(target.client, auth)
                return PullOutcome(succeeded = false)
            } catch (forbidden: MacGatewayException.Forbidden) {
                onAuthFailure(target.client, forbidden)
                return PullOutcome(succeeded = false)
            } catch (_: MacGatewayException.NotFound) {
                // Older gateway without /v2/memory/changes; degrade silently.
                return PullOutcome(succeeded = false)
            } catch (_: Throwable) {
                return PullOutcome(succeeded = false)
            }

            if (targetProvider()?.client !== target.client) {
                return PullOutcome(succeeded = false)
            }

            if (page.resetRequired) {
                if (resetTriggered) {
                    Log.w(TAG, "Repeated resetRequired on /v2/memory/changes ($trigger); aborting pull loop")
                    return PullOutcome(succeeded = false)
                }
                resetTriggered = true
                cursor = 0L
                stateStore.setCursor(target.gatewayId, 0L)
                seenRemoteUids = mutableSetOf()
                continue
            }

            for (item in page.items) {
                seenRemoteUids?.add(item.uid)
                repository.applyRemoteMemoryFromSync(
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
                )
            }

            val previousCursor = cursor
            val nextCursor = maxOf(cursor, page.nextRev)
            if (nextCursor != cursor || resetTriggered) {
                cursor = nextCursor
                stateStore.setCursor(target.gatewayId, cursor)
            }

            if (!page.hasMore) {
                return PullOutcome(succeeded = true, resetKnownRemoteUids = seenRemoteUids)
            }
            if (page.items.isEmpty() && page.nextRev <= previousCursor) {
                // Defensive break against malformed server pagination.
                return PullOutcome(succeeded = true, resetKnownRemoteUids = seenRemoteUids)
            }
        }
        return PullOutcome(succeeded = true, resetKnownRemoteUids = seenRemoteUids)
    }

    private fun MemoryEntity.toSyncMemoryDto(originDeviceId: String): SyncMemoryDto = SyncMemoryDto(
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
        originDeviceId = originDeviceId,
    )

    companion object {
        private const val TAG = "MemoryCloudSync"
        const val DEFAULT_LOCAL_DEBOUNCE_MS = 3_000L
        const val DEFAULT_PULL_PAGE_LIMIT = 200
        const val MAX_BATCH_OPS = 50
        const val MAX_BATCH_BYTES = 128 * 1024
        private const val BATCH_ENVELOPE_BYTES = 12 // {"ops":[]} + margin
        private const val MAX_PULL_PAGES = 500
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
