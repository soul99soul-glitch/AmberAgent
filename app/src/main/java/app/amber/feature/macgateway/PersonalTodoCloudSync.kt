package app.amber.feature.macgateway

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.feature.todo.PersonalTodoItem
import app.amber.feature.todo.PersonalTodoDeletion
import app.amber.feature.todo.PersonalTodoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
data class TodoRemoteMeta(
    val dueAtMs: Long? = null,
    val priority: String? = null,
    val sourceDeviceId: String? = null,
    val remoteStatus: String? = null,
)

@Serializable
data class TodoSyncTombstone(
    val id: String,
    val title: String = "",
    val deletedAtMs: Long,
    val dirty: Boolean = true,
)

@Serializable
data class TodoSyncSidecarState(
    val syncedUpdatedAtById: Map<String, Long> = emptyMap(),
    val tombstones: Map<String, TodoSyncTombstone> = emptyMap(),
    val remoteMetaById: Map<String, TodoRemoteMeta> = emptyMap(),
    val lastSyncAtMs: Long? = null,
)

interface TodoSyncStateStore {
    suspend fun load(gatewayId: String): TodoSyncSidecarState
    suspend fun save(gatewayId: String, state: TodoSyncSidecarState)
}

/**
 * Persists per-gateway PersonalTodo versions, legacy tombstones, and remote metadata
 * in existing `mac_gateway` Preferences DataStore — strictly zero Room DB schema changes.
 */
class DataStoreTodoSyncStateStore(
    private val dataStore: DataStore<Preferences>,
) : TodoSyncStateStore {
    private fun key(gatewayId: String) = stringPreferencesKey("todo_sync_sidecar_$gatewayId")

    override suspend fun load(gatewayId: String): TodoSyncSidecarState {
        val raw = dataStore.data.first()[key(gatewayId)] ?: return TodoSyncSidecarState()
        return runCatching {
            MacGatewayWireJson.decodeFromString(TodoSyncSidecarState.serializer(), raw)
        }.getOrDefault(TodoSyncSidecarState())
    }

    override suspend fun save(gatewayId: String, state: TodoSyncSidecarState) {
        val encoded = MacGatewayWireJson.encodeToString(TodoSyncSidecarState.serializer(), state)
        dataStore.edit { it[key(gatewayId)] = encoded }
    }
}

class InMemoryTodoSyncStateStore : TodoSyncStateStore {
    private val map = mutableMapOf<String, TodoSyncSidecarState>()
    override suspend fun load(gatewayId: String): TodoSyncSidecarState = map[gatewayId] ?: TodoSyncSidecarState()
    override suspend fun save(gatewayId: String, state: TodoSyncSidecarState) {
        map[gatewayId] = state
    }
}

data class TodoSyncTarget(
    val gatewayId: String,
    val deviceId: String,
    val transport: TodoSyncTransport,
)

interface TodoSyncTransport {
    suspend fun getTodos(sinceMs: Long): TodoSyncListResponse
    suspend fun postTodosBatch(request: TodoSyncBatchRequest): TodoSyncBatchResponse
}

data class MacGatewayClientTodoSyncTransport(
    val client: MacGatewayClient,
) : TodoSyncTransport {
    override suspend fun getTodos(sinceMs: Long): TodoSyncListResponse = client.getTodos(sinceMs)
    override suspend fun postTodosBatch(request: TodoSyncBatchRequest): TodoSyncBatchResponse =
        client.postTodosBatch(request)
}

data class TodoSyncOutcome(
    val synced: Boolean,
    val supported: Boolean = true,
    val pushedCount: Int = 0,
    val pulledCount: Int = 0,
    val serverTimeMs: Long? = null,
)

/** Synchronizes the local JSON-backed todo list with the paired cloud's LWW store. */
class PersonalTodoCloudSyncCoordinator(
    private val store: PersonalTodoStore,
    private val stateStore: TodoSyncStateStore,
    private val scope: CoroutineScope,
    private val targetProvider: suspend () -> TodoSyncTarget?,
    private val applyForTarget: suspend (TodoSyncTarget, () -> Unit) -> Boolean = { target, apply ->
        if (targetProvider() == target) {
            apply()
            true
        } else false
    },
    private val onAuthFailure: suspend (TodoSyncTransport, MacGatewayException) -> Unit = { _, _ -> },
    private val debounceMs: Long = DEFAULT_LOCAL_DEBOUNCE_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val syncMutex = Mutex()
    private val debounceLock = Any()
    private var debouncedJob: Job? = null

    init {
        store.setLocalMutationListener { scheduleDebouncedSync() }
    }

    fun resetConnectionSession() {
        synchronized(debounceLock) {
            debouncedJob?.cancel()
            debouncedJob = null
        }
    }

    private fun scheduleDebouncedSync() {
        synchronized(debounceLock) {
            debouncedJob?.cancel()
            debouncedJob = scope.launch {
                if (debounceMs > 0L) delay(debounceMs)
                synchronized(debounceLock) {
                    if (debouncedJob === coroutineContext[Job]) debouncedJob = null
                }
                syncTodos(TRIGGER_LOCAL_MUTATION)
            }
        }
    }

    suspend fun syncTodos(
        trigger: String = TRIGGER_MANUAL,
        source: TodoSyncTransport? = null,
    ): TodoSyncOutcome = syncMutex.withLock {
        val target = targetProvider() ?: return@withLock TodoSyncOutcome(synced = false)
        if (source != null && source != target.transport) return@withLock TodoSyncOutcome(synced = false)

        try {
            val loaded = stateStore.load(target.gatewayId)
            val local = store.state.value
            val toPush = local.items
                .filter { it.syncVersion() > (loaded.syncedUpdatedAtById[it.id] ?: -1L) }
                .map { it.toSyncTodoItem(target.deviceId, loaded.remoteMetaById[it.id]) }
                .toMutableList()

            // Keep unacknowledged deletions written by older versions of the sidecar.
            val legacyDeletions = loaded.tombstones.filterValues { it.dirty }.toMutableMap()
            val deletions = legacyDeletions.mapValues { (_, value) ->
                PersonalTodoDeletion(value.title, value.deletedAtMs)
            }.toMutableMap()
            local.pendingSyncDeletions.forEach { (id, deletion) ->
                if (deletion.deletedAtMs >= (deletions[id]?.deletedAtMs ?: -1L)) deletions[id] = deletion
            }
            val localItems = local.items.associateBy { it.id }
            for ((id, deletion) in deletions) {
                if ((localItems[id]?.syncVersion() ?: -1L) > deletion.deletedAtMs) continue
                toPush.removeAll { it.id == id }
                toPush += SyncTodoItem(
                    id = id,
                    title = deletion.title.ifBlank { "待办" },
                    status = CrossDeviceWave2Contract.TODO_STATUS_ARCHIVED,
                    sourceDeviceId = target.deviceId,
                    updatedAtMs = deletion.deletedAtMs,
                    deletedAtMs = deletion.deletedAtMs,
                )
            }

            var acknowledged = 0
            for (chunk in toPush.chunked(MAX_BATCH_SIZE)) {
                if (targetProvider() != target) return@withLock TodoSyncOutcome(synced = false)
                val winners = target.transport.postTodosBatch(TodoSyncBatchRequest(chunk)).items.associateBy { it.id }
                acknowledged += chunk.count { sent ->
                    val winner = winners[sent.id] ?: return@count false
                    winner.syncVersion() > sent.syncVersion() ||
                        (winner.syncVersion() == sent.syncVersion() &&
                            (sent.deletedAtMs == null || winner.deletedAtMs != null))
                }
            }

            // The daemon filters by client LWW timestamps. Its wall clock and the newest item
            // cannot serve as a cursor for another device whose clock is behind.
            val remote = target.transport.getTodos(sinceMs = 0L)
            val remoteVersions = remote.items.associate { it.id to it.syncVersion() }
            val syncedUpdatedAt = mutableMapOf<String, Long>()
            val remoteMeta = mutableMapOf<String, TodoRemoteMeta>()
            val applied = applyForTarget(target) {
                for (item in remote.items) {
                    if (item.deletedAtMs != null) {
                        store.applyRemoteDeleteFromSync(item.id, item.syncVersion())
                        if ((legacyDeletions[item.id]?.deletedAtMs ?: Long.MAX_VALUE) <= item.syncVersion()) {
                            legacyDeletions.remove(item.id)
                        }
                        continue
                    }
                    if ((legacyDeletions[item.id]?.deletedAtMs ?: -1L) >= item.updatedAtMs) continue
                    legacyDeletions.remove(item.id)
                    store.applyRemoteUpsertFromSync(
                        id = item.id,
                        title = item.title,
                        note = item.notes.orEmpty(),
                        completed = item.status == CrossDeviceWave2Contract.TODO_STATUS_DONE ||
                            item.status == CrossDeviceWave2Contract.TODO_STATUS_ARCHIVED,
                        updatedAtMs = item.updatedAtMs,
                        sourceLabel = item.sourceDeviceId?.takeIf { it.isNotBlank() }?.let { "跨端同步" },
                        remoteVersions = remoteVersions,
                    )
                    syncedUpdatedAt[item.id] = item.updatedAtMs
                    remoteMeta[item.id] = TodoRemoteMeta(
                        dueAtMs = item.dueAtMs,
                        priority = item.priority?.toString(),
                        sourceDeviceId = item.sourceDeviceId,
                        remoteStatus = item.status,
                    )
                }
            }
            if (!applied) return@withLock TodoSyncOutcome(synced = false)
            val synced = acknowledged == toPush.size && toPush.all { (remoteVersions[it.id] ?: -1L) >= it.syncVersion() }
            val liveIds = store.list().mapTo(HashSet()) { it.id }
            stateStore.save(
                target.gatewayId,
                TodoSyncSidecarState(
                    syncedUpdatedAtById = syncedUpdatedAt.filterKeys { it in liveIds },
                    tombstones = legacyDeletions,
                    remoteMetaById = remoteMeta.filterKeys { it in liveIds },
                    lastSyncAtMs = if (synced) nowMs() else loaded.lastSyncAtMs,
                ),
            )
            TodoSyncOutcome(
                synced = synced,
                pushedCount = acknowledged,
                pulledCount = remote.items.size,
                serverTimeMs = remote.serverTimeMs.takeIf { it > 0L },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            onAuthFailure(target.transport, auth)
            TodoSyncOutcome(synced = false)
        } catch (_: MacGatewayException.NotFound) {
            TodoSyncOutcome(synced = false, supported = false)
        } catch (server: MacGatewayException.Server) {
            val supported = server.statusCode !in setOf(404, 501)
            if (supported) Log.w(TAG, "Todo sync failed ($trigger): HTTP ${server.statusCode}")
            TodoSyncOutcome(synced = false, supported = supported)
        } catch (_: Exception) {
            TodoSyncOutcome(synced = false)
        }
    }

    private fun SyncTodoItem.syncVersion(): Long = maxOf(updatedAtMs, deletedAtMs ?: 0L)

    private fun PersonalTodoItem.syncVersion(): Long = maxOf(updatedAtMs, createdAtMs)

    private fun PersonalTodoItem.toSyncTodoItem(
        deviceId: String,
        meta: TodoRemoteMeta?,
    ): SyncTodoItem {
        val status = when {
            !isDoneBucket -> CrossDeviceWave2Contract.TODO_STATUS_OPEN
            meta?.remoteStatus == CrossDeviceWave2Contract.TODO_STATUS_ARCHIVED ->
                CrossDeviceWave2Contract.TODO_STATUS_ARCHIVED
            else -> CrossDeviceWave2Contract.TODO_STATUS_DONE
        }
        return SyncTodoItem(
            id = id,
            title = title,
            notes = note.takeIf { it.isNotBlank() },
            status = status,
            dueAtMs = meta?.dueAtMs,
            priority = meta?.priority?.toIntOrNull(),
            sourceDeviceId = meta?.sourceDeviceId ?: deviceId,
            updatedAtMs = syncVersion(),
        )
    }

    companion object {
        private const val TAG = "PersonalTodoCloudSync"
        const val DEFAULT_LOCAL_DEBOUNCE_MS = 1_500L
        const val MAX_BATCH_SIZE = 50

        const val TRIGGER_COLD_START = "cold_start"
        const val TRIGGER_PAIRING = "pairing"
        const val TRIGGER_FOREGROUND = "foreground"
        const val TRIGGER_NETWORK_RECOVERED = "network_recovered"
        const val TRIGGER_LOCAL_MUTATION = "local_mutation"
        const val TRIGGER_MANUAL = "manual"
    }
}
