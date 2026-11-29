package app.amber.feature.proactive.heartbeat

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

private val Context.localHeartbeatDataStore by preferencesDataStore(name = "amber_local_heartbeat")

interface LocalHeartbeatStorage {
    val snapshotFlow: Flow<LocalHeartbeatSnapshot>
    suspend fun read(): LocalHeartbeatSnapshot
    suspend fun edit(transform: (LocalHeartbeatSnapshot) -> LocalHeartbeatSnapshot): LocalHeartbeatSnapshot
}

class DataStoreLocalHeartbeatStorage(
    private val context: Context,
    private val json: Json,
) : LocalHeartbeatStorage {
    private val mutex = Mutex()

    override val snapshotFlow: Flow<LocalHeartbeatSnapshot> = context.localHeartbeatDataStore.data
        .map { prefs -> decode(prefs[SNAPSHOT_KEY]) }
        .distinctUntilChanged()

    override suspend fun read(): LocalHeartbeatSnapshot = snapshotFlow.first()

    override suspend fun edit(
        transform: (LocalHeartbeatSnapshot) -> LocalHeartbeatSnapshot,
    ): LocalHeartbeatSnapshot = mutex.withLock {
        var result = LocalHeartbeatSnapshot()
        context.localHeartbeatDataStore.edit { prefs ->
            val current = decode(prefs[SNAPSHOT_KEY])
            result = transform(current)
            prefs[SNAPSHOT_KEY] = json.encodeToString(LocalHeartbeatSnapshot.serializer(), result)
        }
        result
    }

    private fun decode(raw: String?): LocalHeartbeatSnapshot {
        if (raw.isNullOrBlank()) return LocalHeartbeatSnapshot()
        return runCatching {
            json.decodeFromString(LocalHeartbeatSnapshot.serializer(), raw)
        }.getOrDefault(LocalHeartbeatSnapshot())
    }

    private companion object {
        val SNAPSHOT_KEY = stringPreferencesKey("local_heartbeat_snapshot_json")
    }
}

class InMemoryLocalHeartbeatStorage(
    initial: LocalHeartbeatSnapshot = LocalHeartbeatSnapshot(),
) : LocalHeartbeatStorage {
    private val mutex = Mutex()
    private val flow = MutableStateFlow(initial)

    override val snapshotFlow: Flow<LocalHeartbeatSnapshot> = flow.asStateFlow()

    override suspend fun read(): LocalHeartbeatSnapshot = flow.value

    override suspend fun edit(
        transform: (LocalHeartbeatSnapshot) -> LocalHeartbeatSnapshot,
    ): LocalHeartbeatSnapshot = mutex.withLock {
        val next = transform(flow.value)
        flow.value = next
        next
    }
}

class LocalHeartbeatStore(
    private val storage: LocalHeartbeatStorage,
) {
    val snapshotFlow: Flow<LocalHeartbeatSnapshot> = storage.snapshotFlow

    suspend fun readSnapshot(): LocalHeartbeatSnapshot = storage.read()

    suspend fun updateConfig(
        transform: (LocalHeartbeatConfig) -> LocalHeartbeatConfig,
    ): LocalHeartbeatSnapshot = storage.edit { current ->
        current.copy(config = transform(current.config).normalized())
    }

    suspend fun updateSchedule(
        mode: LocalHeartbeatScheduleMode,
        nextScheduledAtMs: Long?,
    ): LocalHeartbeatSnapshot = storage.edit { current ->
        current.copy(
            state = current.state.copy(
                scheduleMode = mode,
                nextScheduledAtMs = nextScheduledAtMs,
            ),
        )
    }

    suspend fun recordSilentOrSkippedTick(
        nowEpochMs: Long,
        decision: LocalHeartbeatDecisionCode,
        budgetDateIso: String,
    ): LocalHeartbeatSnapshot = storage.edit { current ->
        val used = current.state.effectiveBudgetUsedOn(budgetDateIso)
        current.copy(
            state = current.state.copy(
                lastHeartbeatAtMs = nowEpochMs,
                lastDecision = decision,
                budgetDateIso = budgetDateIso,
                budgetUsedToday = used,
            ),
        )
    }

    suspend fun recordExecutionOutcome(
        nowEpochMs: Long,
        budgetDateIso: String,
        succeeded: Boolean,
        consumedBudgetDelta: Int,
        periodicCheckInRan: Boolean,
        summary: String?,
    ): LocalHeartbeatSnapshot = storage.edit { current ->
        val usedBefore = current.state.effectiveBudgetUsedOn(budgetDateIso)
        val usedAfter = (usedBefore + consumedBudgetDelta.coerceAtLeast(0))
        current.copy(
            state = current.state.copy(
                lastHeartbeatAtMs = nowEpochMs,
                lastTriggeredAtMs = nowEpochMs,
                lastDecision = if (succeeded) {
                    LocalHeartbeatDecisionCode.EXECUTED
                } else {
                    LocalHeartbeatDecisionCode.EXECUTION_FAILED
                },
                lastPeriodicCheckInAtMs = if (periodicCheckInRan) {
                    nowEpochMs
                } else {
                    current.state.lastPeriodicCheckInAtMs
                },
                lastSummary = summary?.trim()?.take(240)?.takeIf { it.isNotBlank() }
                    ?: current.state.lastSummary,
                budgetDateIso = budgetDateIso,
                budgetUsedToday = usedAfter,
            ),
        )
    }
}
