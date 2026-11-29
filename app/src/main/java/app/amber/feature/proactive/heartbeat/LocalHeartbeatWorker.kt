package app.amber.feature.proactive.heartbeat

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import app.amber.agent.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import app.amber.agent.R
import app.amber.agent.RouteActivity
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.RunStatus
import app.amber.core.repository.ConversationRepository
import app.amber.core.service.ChatService
import app.amber.core.utils.appLocale
import app.amber.core.utils.sendNotification
import app.amber.feature.cron.AgentCronManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.time.ZoneId
import kotlin.uuid.Uuid

class LocalHeartbeatWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    override suspend fun doWork(): Result {
        val store = get<LocalHeartbeatStore>()
        val scheduler = get<LocalHeartbeatScheduler>()
        val cronManager = get<AgentCronManager>()
        val now = System.currentTimeMillis()
        val zoneId = ZoneId.systemDefault()

        return try {
            val snapshot = store.readSnapshot()
            val (batteryPercent, isCharging) = readBatteryState(applicationContext)
            val isNetworkAvailable = readNetworkAvailable(applicationContext)
            val dueTasks = cronManager.listDueEnabledTasks(now)

            val decision = LocalHeartbeatGate.evaluate(
                LocalHeartbeatGateInput(
                    config = snapshot.config,
                    state = snapshot.state,
                    nowEpochMs = now,
                    zoneId = zoneId,
                    batteryPercent = batteryPercent,
                    isCharging = isCharging,
                    isNetworkAvailable = isNetworkAvailable,
                    dueCronTaskIds = dueTasks.map { it.id },
                    hasPendingLocalCondition = false,
                ),
            )

            when (decision) {
                is LocalHeartbeatGateDecision.Skip -> {
                    store.recordSilentOrSkippedTick(
                        nowEpochMs = now,
                        decision = decision.decisionCode,
                        budgetDateIso = decision.budgetDateIso,
                    )
                    Result.success()
                }

                is LocalHeartbeatGateDecision.SilentNoWork -> {
                    // Zero-token fast exit: do not promote to foreground, do not touch any model.
                    store.recordSilentOrSkippedTick(
                        nowEpochMs = now,
                        decision = decision.decisionCode,
                        budgetDateIso = decision.budgetDateIso,
                    )
                    Result.success()
                }

                is LocalHeartbeatGateDecision.Execute -> {
                    executeTriggeredHeartbeat(
                        snapshot = snapshot,
                        decision = decision,
                        store = store,
                        cronManager = cronManager,
                        now = now,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.w(TAG, "LocalHeartbeatWorker failed", error)
            Result.success()
        } finally {
            withContext(NonCancellable) {
                runCatching { scheduler.scheduleNextAfterTick() }
                    .onFailure { Log.w(TAG, "Failed to reschedule next local heartbeat", it) }
            }
        }
    }

    private suspend fun executeTriggeredHeartbeat(
        snapshot: LocalHeartbeatSnapshot,
        decision: LocalHeartbeatGateDecision.Execute,
        store: LocalHeartbeatStore,
        cronManager: AgentCronManager,
        now: Long,
    ): Result {
        // Only enter foreground service after the zero-token gate confirms real work is due.
        runCatching { setForeground(createForegroundInfo()) }
            .onFailure { Log.w(TAG, "Unable to promote LocalHeartbeatWorker to foreground", it) }

        var remainingBudget = decision.remainingBudgetToday
        var consumedBudget = 0
        var dispatchedTaskCount = 0

        for (taskId in decision.dueCronTaskIds) {
            if (remainingBudget <= 0) break
            if (cronManager.triggerDueTask(taskId)) {
                dispatchedTaskCount++
                consumedBudget++
                remainingBudget--
            }
        }

        var checkInRan = false
        var checkInSummary: String? = null
        var executionFailed = false

        if (decision.runPeriodicCheckIn && remainingBudget > 0) {
            val conversationId = runCatching { Uuid.parse(snapshot.state.heartbeatConversationId) }
                .getOrElse { Uuid.random() }
            try {
                val prompt = buildString {
                    appendLine("This is an AmberAgent on-device L1 self-driven periodic check-in.")
                    appendLine("Respond concisely in app locale ${applicationContext.appLocale().toLanguageTag().ifBlank { "zh-CN" }}.")
                    appendLine("Only surface concrete, actionable updates; keep it brief.")
                    appendLine()
                    append(snapshot.config.periodicCheckInPrompt)
                }
                val chatService = get<ChatService>()
                val terminal = withTimeout(HEARTBEAT_GENERATION_TIMEOUT_MS) {
                    chatService.startTaskMessage(
                        conversationId = conversationId,
                        content = listOf(UIMessagePart.Text(prompt)),
                    ).awaitTerminal()
                }
                if (terminal.status != RunStatus.COMPLETED) {
                    throw IllegalStateException(
                        terminal.error?.message ?: "Local heartbeat check-in ended ${terminal.status}",
                        terminal.error,
                    )
                }
                checkInRan = true
                consumedBudget++
                checkInSummary = extractLatestAssistantSummary(conversationId)
                sendHeartbeatNotification(
                    conversationId = conversationId.toString(),
                    summary = checkInSummary,
                )
            } catch (cancelled: CancellationException) {
                if (cancelled is TimeoutCancellationException) {
                    executionFailed = true
                    checkInSummary = applicationContext.getString(R.string.cron_notification_timeout_content)
                } else {
                    throw cancelled
                }
            } catch (error: Throwable) {
                executionFailed = true
                checkInSummary = (error.message ?: error.javaClass.simpleName).take(180)
            }
        }

        val summaryText = when {
            !checkInSummary.isNullOrBlank() -> checkInSummary
            dispatchedTaskCount > 0 -> applicationContext.getString(
                R.string.local_heartbeat_dispatched_due_tasks_summary,
                dispatchedTaskCount,
            )
            else -> null
        }

        store.recordExecutionOutcome(
            nowEpochMs = now,
            budgetDateIso = decision.budgetDateIso,
            succeeded = !executionFailed,
            consumedBudgetDelta = consumedBudget,
            periodicCheckInRan = checkInRan,
            summary = summaryText,
        )
        return Result.success()
    }

    private suspend fun extractLatestAssistantSummary(conversationId: Uuid): String? {
        return runCatching {
            val repo = get<ConversationRepository>()
            val conversation = repo.getConversationById(conversationId) ?: return null
            val lastAssistant = conversation.currentMessages
                .lastOrNull { it.role == MessageRole.ASSISTANT }
                ?: return null
            lastAssistant.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(180)
                .takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val notification = buildRunningNotification()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                HEARTBEAT_FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            ForegroundInfo(HEARTBEAT_FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    private fun buildRunningNotification(): Notification =
        NotificationCompat.Builder(applicationContext, CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.amberagent_live_status_icon)
            .setContentTitle(applicationContext.getString(R.string.local_heartbeat_notification_running_title))
            .setContentText(applicationContext.getString(R.string.local_heartbeat_notification_running_content))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun sendHeartbeatNotification(
        conversationId: String,
        summary: String?,
    ) {
        val title = applicationContext.getString(R.string.local_heartbeat_notification_completed_title)
        val content = summary?.take(160)
            ?: applicationContext.getString(R.string.local_heartbeat_notification_completed_content)
        applicationContext.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = HEARTBEAT_RESULT_NOTIFICATION_ID,
        ) {
            this.title = title
            this.content = content
            smallIcon = R.drawable.amberagent_live_status_icon
            autoCancel = true
            useDefaults = true
            useBigTextStyle = true
            category = NotificationCompat.CATEGORY_STATUS
            priority = NotificationCompat.PRIORITY_DEFAULT
            contentIntent = buildConversationPendingIntent(conversationId)
        }
    }

    private fun buildConversationPendingIntent(conversationId: String): PendingIntent {
        val intent = Intent(applicationContext, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId)
        }
        return PendingIntent.getActivity(
            applicationContext,
            conversationId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        private const val TAG = "LocalHeartbeatWorker"
        const val KEY_TRIGGER_REASON = "trigger_reason"
        private const val HEARTBEAT_GENERATION_TIMEOUT_MS = 5 * 60 * 1000L
        private const val HEARTBEAT_FOREGROUND_NOTIFICATION_ID = 0x4C484210
        private const val HEARTBEAT_RESULT_NOTIFICATION_ID = 0x4C484211

        internal fun readBatteryState(context: Context): Pair<Int, Boolean> {
            val intent = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull() ?: return 100 to false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (level >= 0 && scale > 0) {
                ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
            } else {
                100
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            return percent to isCharging
        }

        internal fun readNetworkAvailable(context: Context): Boolean {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }
}
