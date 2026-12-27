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
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.agent.R
import app.amber.agent.RouteActivity
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.RunStatus
import app.amber.core.repository.ConversationRepository
import app.amber.core.service.ChatService
import app.amber.core.service.ConversationStore
import app.amber.core.utils.appLocale
import app.amber.core.utils.sendNotification
import app.amber.feature.cron.AgentCronManager
import app.amber.feature.cron.isSilentProactiveReply
import app.amber.feature.cron.projectLocalProactiveResultToMain
import app.amber.feature.cron.readMainConversationRecentContext
import app.amber.feature.cron.readProactiveRunReplyText
import app.amber.feature.cron.readProactiveRunSummary
import app.amber.feature.notes.AgentNoteSourceKind
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.prompts.AgentSoulStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.time.ZoneId
import kotlin.uuid.Uuid

/** Foreground promotion is optional for these time-limited workers. Cancellation still stops the run. */
internal suspend fun tryProactiveForeground(promote: suspend () -> Unit, onDenied: (RuntimeException) -> Unit) {
    try {
        promote()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RuntimeException) {
        onDenied(error)
    }
}

class LocalHeartbeatWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    override suspend fun doWork(): Result {
        val scheduler = get<LocalHeartbeatScheduler>()
        if (inputData.getString(KEY_TRIGGER_REASON) == AndroidLocalHeartbeatWorkOperations.FALLBACK_TRIGGER_REASON) {
            return try {
                scheduler.dispatchScheduledTick()
                Result.success()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not enqueue scheduled heartbeat", error)
                Result.retry()
            }
        }

        val store = get<LocalHeartbeatStore>()
        val rescheduled: Boolean
        val result = try {
            runTick(store, get())
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Local heartbeat failed", error)
            store.recordTick(
                System.currentTimeMillis(), LocalHeartbeatDecisionCode.EXECUTION_FAILED,
                error.message ?: error.javaClass.simpleName,
            )
            Result.failure()
        } finally {
            rescheduled = withContext(NonCancellable) {
                runCatching { scheduler.scheduleNextAfterTick() }
                    .onFailure { Log.w(TAG, "Failed to reschedule next local heartbeat", it) }
                    .isSuccess
            }
        }
        return if (rescheduled) result else Result.retry()
    }

    private suspend fun runTick(store: LocalHeartbeatStore, cronManager: AgentCronManager) {
        val snapshot = store.readSnapshot()
        val now = System.currentTimeMillis()
        val (batteryPercent, isCharging) = readBatteryState(applicationContext)
        val input = LocalHeartbeatGateInput(
            config = snapshot.config,
            state = snapshot.state,
            nowEpochMs = now,
            zoneId = ZoneId.systemDefault(),
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            isNetworkAvailable = readNetworkAvailable(applicationContext),
            dueCronTaskIds = cronManager.listDueEnabledTasks(now).map { it.id },
        )
        val decision = LocalHeartbeatGate.evaluate(input)
        if (decision !is LocalHeartbeatGateDecision.Execute) {
            store.recordTick(now, decision.decisionCode)
            return
        }

        var dispatched = 0
        for (taskId in decision.dueCronTaskIds) {
            val reservation = store.reserveTrigger(
                input.copy(nowEpochMs = System.currentTimeMillis(), dueCronTaskIds = listOf(taskId)),
                periodicCheckIn = false,
            ) ?: break
            if (cronManager.triggerDueTask(taskId)) {
                dispatched++
            } else {
                store.releaseUndispatchedTrigger(reservation.state.budgetDateIso)
            }
        }

        val checkIn = if (decision.runPeriodicCheckIn) {
            store.reserveTrigger(input.copy(nowEpochMs = System.currentTimeMillis()), periodicCheckIn = true)
        } else null
        if (checkIn != null) {
            tryProactiveForeground(
                promote = { setForeground(createForegroundInfo()) },
                onDenied = { Log.w(TAG, "Continuing heartbeat without foreground promotion", it) },
            )
            val conversationId = Uuid.parse(checkIn.state.heartbeatConversationId)
            val repository = get<ConversationRepository>()
            val mainSessionStore = get<PersonalAgentMainSessionStore>()
            val mainRecentContext = readMainConversationRecentContext(
                repository = repository,
                mainSessionStore = mainSessionStore,
                excludeConversationId = conversationId,
            )
            val prompt = buildString {
                appendLine("This is an AmberAgent on-device L1 self-driven periodic check-in.")
                appendLine("Respond concisely in app locale ${applicationContext.appLocale().toLanguageTag().ifBlank { "zh-CN" }}.")
                appendLine("Only surface concrete, actionable updates; keep it brief. If there is nothing new or actionable, reply exactly HEARTBEAT_OK.")
                if (!mainRecentContext.isNullOrBlank()) {
                    appendLine()
                    appendLine("<recent_main_conversation_context readonly=\"true\">")
                    appendLine(mainRecentContext)
                    appendLine("</recent_main_conversation_context>")
                    appendLine("Use the recent main conversation context above only as background awareness.")
                }
                appendLine()
                append(checkIn.config.periodicCheckInPrompt)
            }
            val terminal = try {
                withTimeout(HEARTBEAT_GENERATION_TIMEOUT_MS) {
                    val trigger = UIMessagePart.Text(prompt, metadata = kotlinx.serialization.json.buildJsonObject {
                        put("heartbeat_id", kotlinx.serialization.json.JsonPrimitive(id.toString()))
                    })
                    get<ChatService>().startTaskMessage(conversationId, listOf(trigger)).awaitTerminal()
                }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException(applicationContext.getString(R.string.cron_notification_timeout_content), timeout)
            }
            check(terminal.status == RunStatus.COMPLETED) {
                terminal.error?.message ?: "Local heartbeat check-in ended ${terminal.status}"
            }
            val replyText = readProactiveRunReplyText(repository, conversationId, terminal)
            val summary = readProactiveRunSummary(repository, conversationId, terminal)
                ?: applicationContext.getString(R.string.local_heartbeat_notification_completed_content)
            store.recordTick(now, LocalHeartbeatDecisionCode.EXECUTED, summary)
            if (!isSilentProactiveReply(replyText)) {
                val projectedMainConversationId = projectLocalProactiveResultToMain(
                    conversationStore = get<ConversationStore>(),
                    mainSessionStore = mainSessionStore,
                    sourceConversationId = conversationId,
                    projectionKey = "heartbeat:$id",
                    taskTitle = null,
                    replyText = replyText ?: summary,
                )
                val targetConvId = projectedMainConversationId ?: conversationId.toString()
                runCatching {
                    val notesStore = getKoin().getOrNull<AgentNotesStore>() ?: return@runCatching
                    val body = (replyText ?: summary).trim()
                    if (body.isNotEmpty()) {
                        val mainName = getKoin().getOrNull<AgentSoulStore>()?.state?.value?.displayName?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: AgentSoulStore.DEFAULT_DISPLAY_NAME
                        notesStore.add(
                            id = "heartbeat:$id",
                            title = AgentNotesStore.deriveTitleFromBody(summary).ifEmpty { "主动发现" },
                            body = body,
                            authorName = mainName,
                            isMainPersona = true,
                            conversationId = targetConvId,
                            sourceKind = AgentNoteSourceKind.HEARTBEAT,
                        )
                    }
                }.onFailure { Log.w(TAG, "Unable to record heartbeat note", it) }
                try {
                    sendHeartbeatNotification(targetConvId, summary)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Unable to post heartbeat result", error)
                }
            }
        } else if (dispatched > 0) {
            val summary = applicationContext.getString(R.string.local_heartbeat_dispatched_due_tasks_summary, dispatched)
            store.recordTick(now, LocalHeartbeatDecisionCode.EXECUTED, summary)
        } else {
            // A racing cron wake or a settings change can remove all work after preflight.
            val latest = store.readSnapshot()
            val idle = LocalHeartbeatGate.evaluate(input.copy(
                config = latest.config, state = latest.state, dueCronTaskIds = emptyList(),
            ))
            val code = if (idle is LocalHeartbeatGateDecision.Execute) {
                LocalHeartbeatDecisionCode.SILENT_NO_WORK
            } else {
                idle.decisionCode
            }
            store.recordTick(now, code)
        }
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val notification = buildRunningNotification()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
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
