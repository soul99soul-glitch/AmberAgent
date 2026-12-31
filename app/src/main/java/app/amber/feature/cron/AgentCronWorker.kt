package app.amber.feature.cron

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import app.amber.core.service.DialogueNodeAppendResult
import app.amber.core.utils.appLocale
import app.amber.core.utils.sendNotification
import app.amber.feature.bot.CRON_SPECIALIST_BOT_ID_METADATA_KEY
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.notes.AgentNoteSourceKind
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.proactive.heartbeat.tryProactiveForeground
import app.amber.feature.prompts.AgentSoulStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import kotlin.uuid.Uuid

internal fun cronForegroundNotificationId(taskId: String): Int = taskId.hashCode()
internal fun cronResultNotificationId(taskId: String): Int = taskId.hashCode() xor Int.MIN_VALUE

internal fun shouldNotifyCronResult(success: Boolean, reply: String?): Boolean =
    !success || reply.isNullOrBlank() || !isSilentCronReply(reply)

class AgentCronWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {
    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val manualRun = inputData.getBoolean(KEY_MANUAL_RUN, false)
        val manager = get<AgentCronManager>()
        return manager.withTaskExecution(taskId) { executeTask(taskId, manualRun, manager) }
    }

    private suspend fun executeTask(taskId: String, manualRun: Boolean, manager: AgentCronManager): Result {
        val specialistBotStore = get<SpecialistBotStore>()
        // An archived bot still owns its scheduled tasks. Only deletion loses the binding.
        val botsAtStart = specialistBotStore.bots.value.associateBy { it.id }
        val task = manager.prepareTriggeredRun(taskId, id, manualRun, botsAtStart::containsKey) ?: return Result.success()
        if (!manager.markRunStarted(taskId, id)) return Result.success()
        try {
            tryProactiveForeground(
                promote = { setForeground(createForegroundInfo(task)) },
                onDenied = { Log.w(TAG, "Continuing scheduled task without foreground promotion", it) },
            )
            val conversationId = Uuid.parse(task.conversationId)
            val run = CronUiRun(task, id.toString())
            val repository = get<ConversationRepository>()
            val mainSessionStore = get<PersonalAgentMainSessionStore>()
            val routingTarget = resolveCronRoutingTarget(
                targetBotId = task.targetBotId,
                findBot = botsAtStart::get,
                mainSessionStore = mainSessionStore,
            )
            val boundBot = routingTarget?.specialistBot
            val recentContext = readConversationRecentContext(
                repository = repository,
                targetConversationId = routingTarget?.conversationId,
                excludeConversationId = conversationId,
                excludeCronId = task.id,
            )
            val prompt = buildString {
                appendLine("This is an AmberAgent on-device scheduled proactive task trigger.")
                appendLine("Task name: ${task.title}")
                appendLine("Schedule: ${task.cronExpression} (${task.timezoneId})")
                if (manualRun) appendLine("Trigger mode: Run immediately by user request")
                appendLine("Respond in app locale ${applicationContext.appLocale().toLanguageTag().ifBlank { "en" }} and preserve stable protocol/schema field names.")
                if (!recentContext.isNullOrBlank()) {
                    appendLine()
                    val tag = if (boundBot != null) "recent_bot_conversation_context" else "recent_main_conversation_context"
                    appendLine("<$tag readonly=\"true\">")
                    appendLine(recentContext)
                    appendLine("</$tag>")
                    appendLine("Use the recent conversation context above only as background awareness if relevant to this scheduled task.")
                }
                appendLine()
                append(task.prompt)
            }
            val chatService = get<ChatService>()
            val assignment = buildJsonObject {
                put("cron_task_id", taskId)
                put(CRON_RUN_KEY, run.workerId)
                if (task.lostTargetBot) put("cron_lost_target_bot", true)
                boundBot?.let { put(CRON_SPECIALIST_BOT_ID_METADATA_KEY, it.id) }
            }
            val result = withTimeout(CRON_GENERATION_TIMEOUT_MS) {
                run.duringRun {
                    chatService.startTaskMessage(
                        conversationId = conversationId,
                        content = listOf(UIMessagePart.Text(prompt, metadata = assignment)),
                    ).awaitTerminal()
                }
            }
            if (result.status != RunStatus.COMPLETED) {
                throw IllegalStateException(
                    result.error?.message ?: "Scheduled task ended ${result.status}",
                    result.error,
                )
            }
            val report = readCronReport(repository, conversationId, result, run)
            val replyText = report?.body
            val summary = report?.summary
            // A replaced worker no longer owns this result or its visible side effects.
            if (!manager.ownsRun(taskId, id)) return Result.success()
            val projectionKey = run.projectionKey
            val deliveryTarget = resolveCronRoutingTarget(task.targetBotId, specialistBotStore::findById, mainSessionStore)
            val projection = projectLocalProactiveResultToConversation(
                conversationStore = get<ConversationStore>(),
                targetConversationId = deliveryTarget?.conversationId,
                sourceConversationId = conversationId,
                projectionKey = projectionKey,
                taskTitle = task.title,
                cron = run,
                surface = report?.surface,
                replyText = replyText ?: summary,
            )
            val firstTemplate = run.deliveredFirstEdit(projection, deliveryTarget?.conversationId, report, repository)
            currentCoroutineContext().ensureActive()
            // Recheck the worker and template revision together after the conversation write.
            if (!manager.markRunCompleted(taskId, id, resultSummary = summary, firstTemplate = firstTemplate)) return Result.success()
            if (deliveryTarget?.specialistBot != null && projection == DialogueNodeAppendResult.Inserted) {
                specialistBotStore.recordIncomingReply(
                    conversationId = deliveryTarget.conversationId,
                    preview = summary ?: replyText.orEmpty(),
                    messageId = deterministicLocalProactiveMessageId(projectionKey).toString(),
                )
            }
            val resolvedConversationId = deliveryTarget?.conversationId
                ?.takeUnless { projection == DialogueNodeAppendResult.Rejected } ?: task.conversationId
            val noteBody = (replyText ?: summary)?.trim().orEmpty()
            if (noteBody.isNotEmpty() && !isSilentCronReply(replyText)) {
                runCatching {
                    val notesStore = getKoin().getOrNull<AgentNotesStore>() ?: return@runCatching
                    val bot = deliveryTarget?.specialistBot
                    val mainName = getKoin().getOrNull<AgentSoulStore>()?.state?.value?.displayName?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: AgentSoulStore.DEFAULT_DISPLAY_NAME
                    notesStore.add(
                        id = projectionKey,
                        title = task.title,
                        body = noteBody,
                        authorBotId = bot?.id,
                        authorName = bot?.name ?: mainName,
                        authorAvatarEmoji = bot?.avatarEmoji,
                        isMainPersona = bot == null,
                        conversationId = resolvedConversationId,
                        sourceKind = AgentNoteSourceKind.CRON,
                    )
                }.onFailure { Log.w(TAG, "Unable to record cron note", it) }
            }
            sendCronNotification(
                task = task,
                success = true,
                summary = summary,
                reply = replyText ?: summary,
                targetConversationId = resolvedConversationId,
            )
        } catch (error: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            if (manager.markRunFailed(taskId, id, error.message ?: error::class.simpleName.orEmpty())) {
                sendCronNotification(task, success = false, error = error)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            if (manager.markRunFailed(taskId, id, error.message ?: error::class.simpleName.orEmpty())) {
                sendCronNotification(task, success = false, error = error)
            }
        } finally {
            if (!isStopped) {
                withContext(NonCancellable) {
                    manager.scheduleNextRun(taskId, id)
                }
            }
        }
        // Model failures are persisted on the task. Completing this WorkManager
        // dependency releases its next scheduled occurrence in either case.
        return Result.success()
    }

    private fun sendCronNotification(
        task: AgentCronTask,
        success: Boolean,
        summary: String? = null,
        reply: String? = null,
        error: Throwable? = null,
        targetConversationId: String = task.conversationId,
    ) {
        if (!shouldNotifyCronResult(success, reply)) return
        val title = if (success) {
            applicationContext.getString(R.string.cron_notification_completed_title, task.title)
        } else {
            applicationContext.getString(R.string.cron_notification_failed_title, task.title)
        }
        val content = if (success) {
            summary?.take(160)
                ?: applicationContext.getString(R.string.cron_notification_completed_content)
        } else {
            when (error) {
                is TimeoutCancellationException ->
                    applicationContext.getString(R.string.cron_notification_timeout_content)
                else -> (error?.message ?: error?.javaClass?.simpleName
                    ?: applicationContext.getString(R.string.cron_notification_unknown_error)).take(160)
            }
        }
        try {
            applicationContext.sendNotification(
                channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                notificationId = cronResultNotificationId(task.id),
            ) {
                this.title = title
                this.content = content
                smallIcon = R.drawable.amberagent_live_status_icon
                autoCancel = true
                useDefaults = success
                useBigTextStyle = true
                category = if (success) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_ERROR
                priority = if (success) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH
                contentIntent = buildConversationPendingIntent(targetConversationId)
            }
        } catch (notificationError: RuntimeException) {
            Log.w(TAG, "Unable to post scheduled task result", notificationError)
        }
    }

    private fun createForegroundInfo(task: AgentCronTask): ForegroundInfo {
        val notification = buildRunningNotification(task)
        val id = cronForegroundNotificationId(task.id)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            ForegroundInfo(id, notification)
        }
    }

    private fun buildRunningNotification(task: AgentCronTask): Notification =
        NotificationCompat.Builder(applicationContext, CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.amberagent_live_status_icon)
            .setContentTitle(applicationContext.getString(R.string.cron_notification_running_title, task.title))
            .setContentText(applicationContext.getString(R.string.cron_notification_running_content))
            .setContentIntent(buildConversationPendingIntent(task.conversationId))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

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
        private const val TAG = "AgentCronWorker"
        const val KEY_TASK_ID = "task_id"
        const val KEY_MANUAL_RUN = "manual_run"
        private const val CRON_GENERATION_TIMEOUT_MS = 9 * 60 * 1000L
    }
}
