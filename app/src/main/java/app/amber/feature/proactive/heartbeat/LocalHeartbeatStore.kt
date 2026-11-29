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

    /** Reserve a trigger before dispatch. A failed or interrupted model call is still an attempt. */
    internal suspend fun reserveTrigger(
        input: LocalHeartbeatGateInput,
        periodicCheckIn: Boolean,
    ): LocalHeartbeatSnapshot? {
        var admitted = false
        val snapshot = storage.edit { current ->
            val gate = LocalHeartbeatGate.evaluate(input.copy(config = current.config, state = current.state))
            if (gate !is LocalHeartbeatGateDecision.Execute ||
                (periodicCheckIn && !gate.runPeriodicCheckIn) ||
                (!periodicCheckIn && gate.dueCronTaskIds.isEmpty())
            ) return@edit current
            admitted = true
            current.copy(state = current.state.copy(
                budgetDateIso = gate.budgetDateIso,
                budgetUsedToday = gate.effectiveBudgetUsedToday + 1,
                lastPeriodicCheckInAtMs = if (periodicCheckIn) input.nowEpochMs else current.state.lastPeriodicCheckInAtMs,
            ))
        }
        return snapshot.takeIf { admitted }
    }

    /** A competing cron wake already owns this occurrence. No work was dispatched by this heartbeat. */
    internal suspend fun releaseUndispatchedTrigger(budgetDateIso: String) {
        storage.edit { current ->
            val state = current.state
            if (state.budgetDateIso != budgetDateIso) current
            else current.copy(state = state.copy(budgetUsedToday = (state.budgetUsedToday - 1).coerceAtLeast(0)))
        }
    }

    internal suspend fun recordTick(
        nowEpochMs: Long,
        decision: LocalHeartbeatDecisionCode,
        summary: String? = null,
    ) = storage.edit { current ->
        val triggered = decision == LocalHeartbeatDecisionCode.EXECUTED ||
            decision == LocalHeartbeatDecisionCode.EXECUTION_FAILED
        current.copy(state = current.state.copy(
            lastHeartbeatAtMs = nowEpochMs,
            lastDecision = decision,
            lastTriggeredAtMs = if (triggered) nowEpochMs else current.state.lastTriggeredAtMs,
            lastSummary = if (triggered) summary?.trim()?.take(240) else current.state.lastSummary,
        ))
    }
}
