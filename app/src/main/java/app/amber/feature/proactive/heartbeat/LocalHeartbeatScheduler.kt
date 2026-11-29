package app.amber.feature.proactive.heartbeat

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import app.amber.feature.reminder.ReminderScheduler
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

interface LocalHeartbeatAlarmOperations {
    fun scheduleExact(triggerAtEpochMs: Long)
    fun cancel()
}

interface LocalHeartbeatWorkOperations {
    suspend fun scheduleDelayedFallback(delayMs: Long)
    suspend fun cancelFallback()
    suspend fun enqueueImmediateTick(reason: String)
}

class AndroidLocalHeartbeatAlarmOperations(
    private val context: Context,
) : LocalHeartbeatAlarmOperations {
    private val alarmManager: AlarmManager?
        get() = context.getSystemService(AlarmManager::class.java)

    override fun scheduleExact(triggerAtEpochMs: Long) {
        val manager = alarmManager ?: error("AlarmManager unavailable")
        manager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAtEpochMs,
            pendingIntent(),
        )
    }

    override fun cancel() {
        val manager = alarmManager ?: return
        runCatching {
            manager.cancel(pendingIntent())
        }.onFailure { error ->
            Log.w(TAG, "Failed to cancel local heartbeat exact alarm", error)
        }
    }

    private fun pendingIntent(): PendingIntent {
        val intent = Intent(context, LocalHeartbeatReceiver::class.java).apply {
            action = LocalHeartbeatReceiver.ACTION_HEARTBEAT_TICK
            data = Uri.parse("amberagent://proactive/local_heartbeat_tick")
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private companion object {
        const val TAG = "LocalHeartbeatAlarmOps"
        const val REQUEST_CODE = 0x4C484201
    }
}

class AndroidLocalHeartbeatWorkOperations(
    private val context: Context,
) : LocalHeartbeatWorkOperations {
    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    override suspend fun scheduleDelayedFallback(delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<LocalHeartbeatWorker>()
            .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(LocalHeartbeatWorker.KEY_TRIGGER_REASON to FALLBACK_TRIGGER_REASON))
            .addTag(WORK_TAG)
            .build()
        workManager.enqueueUniqueWork(FALLBACK_WORK_NAME, ExistingWorkPolicy.REPLACE, request).await()
    }

    override suspend fun cancelFallback() {
        workManager.cancelUniqueWork(FALLBACK_WORK_NAME).await()
    }

    override suspend fun enqueueImmediateTick(reason: String) {
        val request = OneTimeWorkRequestBuilder<LocalHeartbeatWorker>()
            .setInputData(workDataOf(LocalHeartbeatWorker.KEY_TRIGGER_REASON to reason))
            .addTag(WORK_TAG)
            .build()
        workManager.enqueueUniqueWork(IMMEDIATE_WORK_NAME, ExistingWorkPolicy.KEEP, request).await()
    }

    companion object {
        const val WORK_TAG = "amberagent_local_heartbeat"
        const val FALLBACK_TRIGGER_REASON = "workmanager_fallback"
        const val FALLBACK_WORK_NAME = "amberagent_local_heartbeat_fallback"
        const val IMMEDIATE_WORK_NAME = "amberagent_local_heartbeat_run"
    }
}

data class LocalHeartbeatScheduleOutcome(
    val mode: LocalHeartbeatScheduleMode,
    val nextTriggerAtEpochMs: Long?,
)

/**
 * Owner scheduler for Android L1 self-driven local heartbeat.
 *
 * A delayed WorkManager wakeup survives exact-alarm revocation. Both wakeups dispatch
 * the same unique execution so replacing a timer cannot stop an active check-in.
 */
class LocalHeartbeatScheduler(
    private val store: LocalHeartbeatStore,
    private val alarmOperations: LocalHeartbeatAlarmOperations,
    private val workOperations: LocalHeartbeatWorkOperations,
    private val exactAlarmAllowed: () -> Boolean,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()

    suspend fun syncSchedule(): LocalHeartbeatScheduleOutcome = mutex.withLock {
        scheduleLocked(restoreSavedTime = false)
    }

    suspend fun reschedule(): LocalHeartbeatScheduleOutcome = mutex.withLock {
        scheduleLocked(restoreSavedTime = true)
    }

    suspend fun scheduleNextAfterTick(): LocalHeartbeatScheduleOutcome = mutex.withLock {
        scheduleLocked(restoreSavedTime = false)
    }

    suspend fun cancelAll(): LocalHeartbeatScheduleOutcome = mutex.withLock {
        alarmOperations.cancel()
        workOperations.cancelFallback()
        store.updateSchedule(mode = LocalHeartbeatScheduleMode.NONE, nextScheduledAtMs = null)
        LocalHeartbeatScheduleOutcome(LocalHeartbeatScheduleMode.NONE, null)
    }

    suspend fun triggerNow(reason: String = "manual") {
        workOperations.enqueueImmediateTick(reason)
    }

    suspend fun dispatchScheduledTick(): Unit = mutex.withLock {
        val snapshot = store.readSnapshot()
        val next = snapshot.state.nextScheduledAtMs
        if (snapshot.config.enabled && (next == null || next <= nowProvider())) {
            workOperations.enqueueImmediateTick("scheduled")
        }
    }

    private suspend fun scheduleLocked(restoreSavedTime: Boolean): LocalHeartbeatScheduleOutcome {
        val snapshot = store.readSnapshot()
        val config = snapshot.config.normalized()
        if (!config.enabled) {
            alarmOperations.cancel()
            workOperations.cancelFallback()
            store.updateSchedule(mode = LocalHeartbeatScheduleMode.NONE, nextScheduledAtMs = null)
            return LocalHeartbeatScheduleOutcome(LocalHeartbeatScheduleMode.NONE, null)
        }

        val now = nowProvider()
        val intervalMs = config.intervalMinutes * 60_000L
        val existingNext = snapshot.state.nextScheduledAtMs
        val targetMs = if (restoreSavedTime && existingNext != null) {
            existingNext
        } else {
            now + intervalMs
        }
        val delayMs = (targetMs - now).coerceAtLeast(0L)

        workOperations.scheduleDelayedFallback(delayMs)
        val exactScheduled = exactAlarmAllowed() && runCatching {
            alarmOperations.scheduleExact(targetMs)
        }.isSuccess
        val mode = if (exactScheduled) {
            LocalHeartbeatScheduleMode.EXACT_ALARM
        } else {
            alarmOperations.cancel()
            LocalHeartbeatScheduleMode.WORK_MANAGER_FALLBACK
        }

        store.updateSchedule(mode = mode, nextScheduledAtMs = targetMs)
        return LocalHeartbeatScheduleOutcome(mode = mode, nextTriggerAtEpochMs = targetMs)
    }

    companion object {
        fun exactAlarmAllowed(context: Context): Boolean = ReminderScheduler.exactAlarmAllowed(context)
    }
}
