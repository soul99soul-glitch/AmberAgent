package app.amber.feature.proactive.heartbeat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.amber.feature.cron.AgentCronManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * Receives exact-alarm wakeup broadcasts for the local L1 self-driven heartbeat
 * and hands execution off to [LocalHeartbeatWorker] via WorkManager.
 */
class LocalHeartbeatReceiver : BroadcastReceiver(), KoinComponent {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_HEARTBEAT_TICK) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                get<LocalHeartbeatScheduler>().triggerNow(reason = "exact_alarm")
            } catch (error: Throwable) {
                Log.w(TAG, "Failed to dispatch local heartbeat tick", error)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "LocalHeartbeatReceiver"
        const val ACTION_HEARTBEAT_TICK = "app.amber.action.LOCAL_HEARTBEAT_TICK"
    }
}

/**
 * Restores both local scheduled tasks and local L1 self-driven heartbeat after device reboot,
 * app update, clock/timezone changes, or exact-alarm permission changes.
 */
class ProactiveSystemRescheduleReceiver : BroadcastReceiver(), KoinComponent {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in RESCHEDULE_ACTIONS) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { get<AgentCronManager>().rescheduleAll() }
                    .onFailure { Log.w(TAG, "rescheduleAll cron tasks failed on ${intent.action}", it) }
                runCatching { get<LocalHeartbeatScheduler>().reschedule() }
                    .onFailure { Log.w(TAG, "reschedule local heartbeat failed on ${intent.action}", it) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "ProactiveReschedule"
        private const val ACTION_EXACT_ALARM_PERMISSION_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"

        val RESCHEDULE_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            ACTION_EXACT_ALARM_PERMISSION_CHANGED,
        )
    }
}
