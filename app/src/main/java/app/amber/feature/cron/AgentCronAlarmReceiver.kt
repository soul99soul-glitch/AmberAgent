package app.amber.feature.cron

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/** Platform-neutral exact alarm adapter for local scheduled tasks, enabling deterministic JVM tests. */
interface CronAlarmOperations {
    fun scheduleExact(taskId: String, triggerAtEpochMs: Long)
    fun cancel(taskId: String)
}

class AndroidCronAlarmOperations(
    private val context: Context,
) : CronAlarmOperations {
    private val alarmManager: AlarmManager?
        get() = context.getSystemService(AlarmManager::class.java)

    override fun scheduleExact(taskId: String, triggerAtEpochMs: Long) {
        val manager = alarmManager ?: return
        runCatching {
            manager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtEpochMs,
                pendingIntent(taskId),
            )
        }.onFailure { error ->
            Log.w(TAG, "Exact alarm schedule failed for task=$taskId; falling back to WorkManager", error)
        }
    }

    override fun cancel(taskId: String) {
        val manager = alarmManager ?: return
        runCatching {
            manager.cancel(pendingIntent(taskId))
        }.onFailure { error ->
            Log.w(TAG, "Exact alarm cancel failed for task=$taskId", error)
        }
    }

    private fun pendingIntent(taskId: String): PendingIntent {
        val intent = Intent(context, AgentCronAlarmReceiver::class.java).apply {
            action = AgentCronAlarmReceiver.ACTION_FIRE
            putExtra(AgentCronAlarmReceiver.EXTRA_TASK_ID, taskId)
            data = Uri.parse("amberagent://cron/fire/$taskId")
        }
        return PendingIntent.getBroadcast(
            context,
            taskId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private companion object {
        private const val TAG = "CronAlarmOps"
    }
}

/**
 * Exact-alarm wakeup receiver for local scheduled tasks. Delegates immediately to
 * [AgentCronManager.triggerDueTask], which deduplicates through WorkManager unique work.
 */
class AgentCronAlarmReceiver : BroadcastReceiver(), KoinComponent {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_FIRE) return
        val taskId = intent.getStringExtra(EXTRA_TASK_ID)?.takeIf { it.isNotBlank() } ?: return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                get<AgentCronManager>().triggerDueTask(taskId)
            } catch (error: Throwable) {
                Log.w(TAG, "Failed to dispatch exact-alarm cron task=$taskId", error)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AgentCronAlarmReceiver"
        const val ACTION_FIRE = "app.amber.action.LOCAL_CRON_FIRE"
        const val EXTRA_TASK_ID = "task_id"
    }
}
