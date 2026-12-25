package app.amber.feature.runtime

import app.amber.agent.feature.runtime.AgentNotificationActionReceiver
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.HttpException
import app.amber.agent.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import app.amber.agent.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import app.amber.agent.R
import app.amber.core.ai.mcp.McpToolNamespace
import app.amber.core.jev.JevAutoApprovalGate
import app.amber.core.utils.NotificationActionConfig
import app.amber.core.utils.NotificationConfig
import app.amber.core.utils.XiaomiSuperIslandConfig
import app.amber.core.utils.cancelNotification
import app.amber.core.utils.sendNotification
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.invocationPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

enum class AgentLiveStatusKind {
    IDLE,
    PLANNING,
    RUNNING_TOOL,
    WAITING_PERMISSION,
    WAITING_USER,
    WRITING,
    COMPLETED,
    FAILED,
}

/**
 * 一张实时卡片的全部文案。[publicTitle]/[publicContent] 是锁屏公开版本；
 * [chipText] 只显示简短状态，运行计时交给系统。
 */
data class AgentLiveStatus(
    val kind: AgentLiveStatusKind,
    val title: String,
    val content: String,
    val publicTitle: String,
    val publicContent: String,
    val chipText: String,
    val stepsDone: Int = 0,
    val replyChoices: List<String> = emptyList(),
)

/** 失败原因类别：给用户看的是原因，不是异常类名。 */
enum class LiveFailureReason { NETWORK, QUOTA, SERVICE, OTHER }

/** Native Android Live Updates. Lock screen and optional Xiaomi extras use only public copy. */
class AgentLiveStatusNotifier(
    private val context: Context,
    private val approvalTokens: NotificationApprovalTokenRegistry,
    private val portrait: () -> ByteArray? = { null },
    private val botEmoji: (Uuid) -> String? = { null },
) {
    private val sessions = ConcurrentHashMap<Uuid, Session>()
    private val icons = LiveStatusIcons(context)
    private val toolTitles = ToolActivityTitleLocalizer(context)

    fun notifyRunning(
        conversationId: Uuid,
        messages: List<UIMessage>,
        activity: SandboxActivityUiState?,
        hideSensitive: Boolean,
        launchIntent: () -> PendingIntent?,
        runId: String? = null,
    ) {
        val now = System.currentTimeMillis()
        val existingSession = sessions[conversationId]
        val fastFingerprint = computeStreamingTextFingerprint(messages, activity, hideSensitive)
        if (existingSession != null &&
            fastFingerprint != 0L &&
            existingSession.fastFingerprint == fastFingerprint &&
            existingSession.runId == runId &&
            now - existingSession.updatedAt < STEADY_REFRESH_INTERVAL_MS
        ) {
            return
        }

        val status = buildStatus(messages, activity, hideSensitive)
        if (status.kind == AgentLiveStatusKind.IDLE) return

        val session = existingSession ?: sessions.getOrPut(conversationId) { Session(startedAt = now) }
        val signature = "${status.kind}:${status.title}:${status.content}:${status.stepsDone}:${runId.orEmpty()}"
        if (session.signature == signature && now - session.updatedAt < STEADY_REFRESH_INTERVAL_MS) {
            session.fastFingerprint = fastFingerprint
            return
        }
        session.signature = signature
        session.fastFingerprint = fastFingerprint
        session.runId = runId
        session.updatedAt = now
        session.progress = status.progress()
        val waiting = status.kind.isWaiting()
        session.waitingSince = if (waiting) session.waitingSince ?: now else null

        val whenMillis = session.waitingSince ?: session.startedAt

        context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = notificationId(conversationId),
        ) {
            liveCard(conversationId, status, session.progress, launchIntent(), whenMillis)
            actions = buildActions(conversationId, runId, status, messages)
        }
    }

    /**
     * 任务完成：把同一张实时卡片切成绿色“完成”，一段时间后自动收起。
     * [alert] 为 true 时走完成渠道（响铃/横幅），用于应用在后台时替代旧的完成通知。
     */
    fun notifyCompleted(
        conversationId: Uuid,
        messages: List<UIMessage>,
        hideSensitive: Boolean,
        alert: Boolean,
        launchIntent: PendingIntent?,
    ) {
        sessions.remove(conversationId)
        approvalTokens.revokeForConversation(conversationId.toString())
        val parts = lastAssistantParts(messages)
        val stepsDone = parts.filterIsInstance<UIMessagePart.Tool>().count { it.isExecuted }
        val summary = parts.filterIsInstance<UIMessagePart.Text>()
            .joinToString(" ") { it.text }
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .compact(MAX_SUMMARY_CHARS)
        val status = AgentLiveStatus(
            kind = AgentLiveStatusKind.COMPLETED,
            title = if (stepsDone > 0) {
                context.getString(R.string.live_update_completed_title_steps, stepsDone)
            } else {
                context.getString(R.string.live_update_completed_title)
            },
            content = summary.takeIf { it.isNotBlank() && !hideSensitive }
                ?: context.getString(R.string.live_update_completed_content),
            publicTitle = context.getString(R.string.live_update_completed_title),
            publicContent = context.getString(R.string.live_update_completed_public),
            chipText = context.getString(R.string.live_update_chip_done),
            stepsDone = stepsDone,
        )
        context.sendNotification(
            channelId = if (alert) CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID else CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = notificationId(conversationId),
        ) {
            liveCard(conversationId, status, status.progress(), launchIntent, timeout = COMPLETED_TIMEOUT_MS)
            silent = !alert
            useDefaults = alert
            // 同一 ID 更新默认只提醒一次；完成要在后台真正响起来。
            onlyAlertOnce = !alert
            autoCancel = true
        }
    }

    fun notifyFailure(
        conversationId: Uuid,
        error: Throwable,
        launchIntent: PendingIntent?,
        runId: String? = null,
    ) {
        val session = sessions.remove(conversationId)
        // P8-10: a failed run must not be approvable from a stale notification.
        approvalTokens.revokeForConversation(conversationId.toString())
        val reason = liveFailureReason(error)
        val status = AgentLiveStatus(
            kind = AgentLiveStatusKind.FAILED,
            title = context.getString(reason.titleRes()),
            content = context.getString(R.string.live_update_failed_content),
            publicTitle = context.getString(reason.titleRes()),
            publicContent = context.getString(R.string.live_update_failed_content),
            chipText = context.getString(
                if (reason == LiveFailureReason.NETWORK) R.string.live_update_chip_offline
                else R.string.live_update_chip_failed,
            ),
        )
        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = notificationId(conversationId),
        ) {
            liveCard(
                conversationId, status, session?.progress ?: status.progress(), launchIntent,
                timeout = FAILURE_TIMEOUT_MS,
            )
            silent = false
            onlyAlertOnce = false
            useDefaults = true
            autoCancel = true
            actions = listOfNotNull(
                launchIntent?.let {
                    NotificationActionConfig(title = context.getString(R.string.live_update_action_details), intent = it)
                },
                retryAction(conversationId, runId),
            )
        }
    }

    fun cancel(conversationId: Uuid) {
        sessions.remove(conversationId)
        // P8-10: dismissing the notification invalidates its approval tokens.
        approvalTokens.revokeForConversation(conversationId.toString())
        context.cancelNotification(notificationId(conversationId))
    }

    // ---- 卡片 ----

    private fun NotificationConfig.liveCard(
        conversationId: Uuid,
        status: AgentLiveStatus,
        progress: Int,
        launchIntent: PendingIntent?,
        startedAt: Long? = null,
        timeout: Long? = null,
    ) {
        val tone = status.kind.tone()
        fun NotificationConfig.applyStyle() {
            smallIcon = R.drawable.amberagent_live_status_icon
            color = tone.color
            silent = true
            ongoing = true
            category = NotificationCompat.CATEGORY_PROGRESS
            style = NotificationCompat.ProgressStyle()
                .setStyledByProgress(true)
                .addProgressSegment(NotificationCompat.ProgressStyle.Segment(100).setColor(tone.color))
                .setProgress(progress)
                .also { track ->
                    if (tone != LiveTone.SUCCESS) track.setProgressTrackerIcon(icons.tracker(tone.color))
                }
            requestPromotedOngoing = true
            shortCriticalText = status.chipText
            whenMillis = startedAt
            usesChronometer = startedAt != null
        }

        applyStyle()
        title = status.title
        content = status.content
        largeIconBitmap = icons.quietCircle(tone.color, portrait(), botEmoji(conversationId))
        priority = NotificationCompat.PRIORITY_DEFAULT
        onlyAlertOnce = true
        contentIntent = launchIntent
        timeoutAfterMillis = timeout
        xiaomiSuperIsland = islandConfig(status, tone, progress, timeout)
        publicVersion = NotificationConfig().apply {
            applyStyle()
            title = status.publicTitle
            content = status.publicContent
            largeIconBitmap = icons.quietCircle(tone.color)
            visibility = NotificationCompat.VISIBILITY_PUBLIC
        }
    }

    private fun islandConfig(
        status: AgentLiveStatus,
        tone: LiveTone,
        progress: Int,
        timeoutMillis: Long?,
    ): XiaomiSuperIslandConfig {
        val accent = tone.hex
        val summary = status.chipText
        return XiaomiSuperIslandConfig(
            title = status.publicTitle,
            content = status.publicContent,
            chipText = summary,
            ticker = summary,
            iconRes = R.drawable.amberagent_live_status_icon,
            progressPercent = progress,
            progressText = summary,
            accentColor = accent,
            trackColor = "#33" + accent.removePrefix("#"),
            enableFloat = !status.kind.isRunning(),
            timeoutSeconds = timeoutMillis?.let { (it / 1000).toInt() } ?: when {
                status.kind.isWaiting() -> WAITING_ISLAND_TIMEOUT_SECONDS
                else -> RUNNING_ISLAND_TIMEOUT_SECONDS
            },
        )
    }

    // ---- 状态归纳 ----

    /**
     * Zero-allocation fast-path fingerprint for steady-state streaming PLANNING / WRITING phases.
     * Returns 0L whenever any tool is pending/running or a live sandbox activity is active,
     * forcing full [buildStatus] evaluation for all state transitions.
     */
    private fun computeStreamingTextFingerprint(
        messages: List<UIMessage>,
        activity: SandboxActivityUiState?,
        hideSensitive: Boolean,
    ): Long {
        if (activity != null &&
            activity.status != ToolActivityStatus.WAITING_FOR_PERMISSION &&
            activity.status != ToolActivityStatus.SUCCEEDED
        ) {
            return 0L
        }
        var assistantParts: List<UIMessagePart>? = null
        for (i in messages.lastIndex downTo 0) {
            if (messages[i].role == MessageRole.ASSISTANT) {
                assistantParts = messages[i].parts
                break
            }
        }
        val parts = assistantParts ?: return 0L
        var stepsDone = 0
        var lastTool: UIMessagePart.Tool? = null
        var lastReasoning: UIMessagePart.Reasoning? = null
        var hasText = false
        for (i in parts.indices) {
            when (val part = parts[i]) {
                is UIMessagePart.Tool -> {
                    if (part.approvalState is ToolApprovalState.Pending) return 0L
                    if (part.isExecuted) stepsDone++
                    lastTool = part
                }
                is UIMessagePart.Reasoning -> lastReasoning = part
                is UIMessagePart.Text -> hasText = true
                else -> Unit
            }
        }
        if (lastTool != null && !lastTool.isExecuted) return 0L
        val kindTag = if (!hasText || (lastReasoning != null && lastReasoning.finishedAt == null)) 1L else 2L
        return (kindTag shl 33) or ((if (hideSensitive) 1L else 0L) shl 32) or (stepsDone.toLong() and 0xFFFF_FFFFL)
    }

    private fun buildStatus(
        messages: List<UIMessage>,
        activity: SandboxActivityUiState?,
        hideSensitive: Boolean,
    ): AgentLiveStatus {
        val parts = lastAssistantParts(messages)
        val stepsDone = parts.filterIsInstance<UIMessagePart.Tool>().count { it.isExecuted }
        val progressText = if (stepsDone > 0) {
            context.getString(R.string.live_update_steps_done, stepsDone)
        } else {
            context.getString(R.string.live_update_first_step)
        }

        pendingToolForActions(messages)?.let { pending ->
            return if (pending.toolName == ASK_USER_TOOL) {
                askUserStatus(pending, hideSensitive, stepsDone)
            } else {
                approvalStatus(pending, hideSensitive, stepsDone)
            }
        }

        // 已成功结束的工具不再代表“当前在做什么”，交给下面按消息判断（多半在写回复）。
        activity?.takeIf {
            it.status != ToolActivityStatus.WAITING_FOR_PERMISSION && it.status != ToolActivityStatus.SUCCEEDED
        }?.let { active ->
            val stepFailed = active.status in STEP_FAILED_STATUSES
            return runningStatus(
                kind = AgentLiveStatusKind.RUNNING_TOOL,
                title = toolTitle(active, hideSensitive),
                content = if (stepFailed) context.getString(R.string.live_update_step_failed) else progressText,
                stepsDone = stepsDone,
            )
        }

        val lastTool = parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()
        if (lastTool != null && !lastTool.isExecuted) {
            return runningStatus(
                kind = AgentLiveStatusKind.RUNNING_TOOL,
                title = safeActivityTitle(lastTool.toolName),
                content = progressText,
                stepsDone = stepsDone,
            )
        }

        val lastReasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().lastOrNull()
        val lastText = parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()
        return if (lastText == null || (lastReasoning != null && lastReasoning.finishedAt == null)) {
            runningStatus(
                kind = AgentLiveStatusKind.PLANNING,
                title = context.getString(R.string.live_update_planning_title),
                content = if (stepsDone > 0) progressText else context.getString(R.string.live_update_planning_content),
                stepsDone = stepsDone,
            )
        } else {
            runningStatus(
                kind = AgentLiveStatusKind.WRITING,
                title = context.getString(R.string.live_update_writing_title),
                content = if (stepsDone > 0) progressText else context.getString(R.string.live_update_writing_content),
                stepsDone = stepsDone,
            )
        }
    }

    private fun runningStatus(
        kind: AgentLiveStatusKind,
        title: String,
        content: String,
        stepsDone: Int,
    ) = AgentLiveStatus(
        kind = kind,
        title = title,
        content = content,
        publicTitle = if (kind == AgentLiveStatusKind.RUNNING_TOOL) {
            context.getString(R.string.notification_live_status_island_execute_title)
        } else title,
        publicContent = content,
        chipText = context.getString(R.string.live_update_island_running),
        stepsDone = stepsDone,
    )

    private fun approvalStatus(tool: UIMessagePart.Tool, hideSensitive: Boolean, stepsDone: Int): AgentLiveStatus {
        val isTerminal = tool.toolName.isTerminalTool()
        val action = if (isTerminal) {
            context.getString(R.string.live_update_action_terminal)
        } else {
            context.getString(
                R.string.live_update_action_tool,
                McpToolNamespace.displayName(tool.toolName).safeToolTitle(),
            )
        }
        val command = tool.inputField("command")?.replace(WHITESPACE_REGEX, " ")?.trim()
        val content = when {
            hideSensitive && isTerminal -> context.getString(R.string.live_update_command_hidden)
            isTerminal && !command.isNullOrBlank() -> command.compact(MAX_COMMAND_CHARS)
            else -> context.getString(R.string.live_update_confirm_content)
        }
        return AgentLiveStatus(
            kind = AgentLiveStatusKind.WAITING_PERMISSION,
            title = context.getString(R.string.live_update_confirm_title, action),
            content = content,
            publicTitle = context.getString(R.string.live_update_confirm_public_title),
            publicContent = context.getString(R.string.live_update_confirm_public_content, action),
            chipText = context.getString(R.string.live_update_chip_waiting),
            stepsDone = stepsDone,
        )
    }

    private fun askUserStatus(tool: UIMessagePart.Tool, hideSensitive: Boolean, stepsDone: Int): AgentLiveStatus {
        val questions = runCatching {
            Json.parseToJsonElement(tool.input).jsonObject["questions"]?.jsonArray.orEmpty()
                .map { it.jsonObject }
        }.getOrDefault(emptyList())
        val first = questions.firstOrNull()
        val question = first?.stringField("question")?.replace(WHITESPACE_REGEX, " ")?.trim()
        // 只有一个问题时，把它的候选项做成快捷回复；多问题要进应用里逐个答。
        val choices = if (questions.size == 1) {
            runCatching { first?.get("options")?.jsonArray?.map { it.jsonPrimitive.content } }
                .getOrNull().orEmpty()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .take(MAX_REPLY_CHOICES)
        } else {
            emptyList()
        }
        return AgentLiveStatus(
            kind = AgentLiveStatusKind.WAITING_USER,
            title = question?.takeIf { it.isNotBlank() && !hideSensitive }?.compact(MAX_QUESTION_CHARS)
                ?: context.getString(R.string.live_update_reply_hidden_title),
            content = context.getString(R.string.live_update_reply_content),
            publicTitle = context.getString(R.string.live_update_reply_public_title),
            publicContent = context.getString(R.string.live_update_reply_public_content),
            chipText = context.getString(R.string.live_update_chip_reply),
            stepsDone = stepsDone,
            replyChoices = if (hideSensitive) emptyList() else choices,
        )
    }

    private fun safeActivityTitle(toolName: String): String {
        val fallback = context.getString(R.string.notification_live_status_island_execute_title)
        return toolTitles.resolve(toolName, fallback, "")
    }

    private fun toolTitle(activity: SandboxActivityUiState, hideSensitive: Boolean): String {
        if (hideSensitive) return safeActivityTitle(activity.toolName)
        if (activity.toolName == "webview_open") {
            extractDomain(activity.inputPreview)?.let {
                return context.getString(R.string.notification_live_status_webview, it)
            }
        }
        if (activity.toolName.isTerminalTool()) {
            return terminalTitle(activity.inputPreview)
        }
        if (activity.title.isBlank() || activity.title == activity.toolName) return safeActivityTitle(activity.toolName)
        return context.getString(
            R.string.notification_live_status_running_tool,
            activity.title.replace(WHITESPACE_REGEX, " ").compact(MAX_TOOL_TITLE_CHARS),
        )
    }

    private fun terminalTitle(command: String): String {
        val normalized = command.replace(WHITESPACE_REGEX, " ").trim()
        val installTargets = installTargets(normalized)
        if (installTargets != null) {
            return if (installTargets.isEmpty()) {
                context.getString(R.string.notification_live_status_terminal_install_generic)
            } else {
                context.getString(R.string.notification_live_status_terminal_install, installTargets.joinToString("、"))
            }
        }
        return if (normalized.isBlank()) {
            context.getString(R.string.notification_live_status_terminal_title)
        } else {
            context.getString(R.string.notification_live_status_terminal_command, normalized.compact())
        }
    }

    private fun installTargets(command: String): List<String>? {
        val match = INSTALL_COMMAND_REGEX.find(command) ?: return null
        val tokens = match.groupValues[1]
            .substringBefore("&&")
            .substringBefore(";")
            .substringBefore("|")
            .split(WHITESPACE_REGEX)
            .map { it.trim('"', '\'', ',', ' ') }
            .filter { token ->
                token.isNotBlank() &&
                    !token.startsWith("-") &&
                    !token.contains("=") &&
                    !token.startsWith("/") &&
                    !token.endsWith(".apk")
            }
        return tokens.take(MAX_INSTALL_TARGETS).let { visible ->
            if (tokens.size > visible.size) visible + "..." else visible
        }
    }

    private fun extractDomain(inputPreview: String): String? {
        val url = URL_REGEX.find(inputPreview)?.value ?: return null
        return url.removePrefix("https://")
            .removePrefix("http://")
            .substringBefore("/")
            .takeIf { it.isNotBlank() }
    }

    private fun lastAssistantParts(messages: List<UIMessage>): List<UIMessagePart> =
        messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.parts.orEmpty()

    private fun UIMessagePart.Tool.inputField(name: String): String? =
        runCatching { Json.parseToJsonElement(input).jsonObject.stringField(name) }.getOrNull()

    private fun JsonObject.stringField(name: String): String? =
        runCatching { get(name)?.jsonPrimitive?.content }.getOrNull()

    private fun String.safeToolTitle(): String =
        replace('_', ' ')
            .replace('-', ' ')
            .trim()
            .take(MAX_TOOL_TITLE_CHARS)

    private fun String.isTerminalTool(): Boolean = startsWith("terminal_")

    private fun String.compact(maxChars: Int = MAX_COMMAND_CHARS): String =
        if (length <= maxChars) this else take(maxChars - 1).trimEnd() + "…"

    private fun notificationId(conversationId: Uuid): Int =
        conversationId.hashCode() + LIVE_NOTIFICATION_OFFSET

    // ---- 按钮 ----

    /**
     * P8-11 L1 — notification actions. 运行中只有“停止”；待确认只留“拒绝 / 允许一次”
     * （停止先收起来，免得和拒绝点混）；ask_user 给 RemoteInput 回复 + 快捷答案。
     * Approve/deny/reply are protected by a one-time token bound to
     * runId + toolCallId + args digest (P8-10) — notification ID alone is
     * never enough to act.
     */
    private fun buildActions(
        conversationId: Uuid,
        runId: String?,
        status: AgentLiveStatus,
        messages: List<UIMessage>,
    ): List<NotificationActionConfig> {
        val pendingTool = pendingToolForActions(messages)
        return when {
            pendingTool == null -> if (status.kind.isRunning()) listOf(stopAction(conversationId, runId)) else emptyList()
            pendingTool.toolName == ASK_USER_TOOL -> listOf(replyAction(conversationId, runId, pendingTool, status.replyChoices))
            else -> approvalActions(conversationId, runId, pendingTool)
        }
    }

    private fun pendingToolForActions(messages: List<UIMessage>): UIMessagePart.Tool? =
        lastAssistantParts(messages).filterIsInstance<UIMessagePart.Tool>()
            .lastOrNull { it.approvalState is ToolApprovalState.Pending }

    internal fun approvalActions(
        conversationId: Uuid,
        runId: String?,
        tool: UIMessagePart.Tool,
    ): List<NotificationActionConfig> {
        val token = approvalTokens.issue(
            runId = runId,
            conversationId = conversationId.toString(),
            toolCallId = tool.toolCallId,
            argsDigest = argsDigest(tool.input),
        )
        val deny = decisionAction(
            action = AgentNotificationActionReceiver.ACTION_DENY_TOOL,
            requestOffset = DENY_ACTION_REQUEST_OFFSET,
            title = context.getString(R.string.notification_live_status_action_deny),
            conversationId = conversationId,
            runId = runId,
            toolCallId = tool.toolCallId,
            token = token,
        )
        if (requiresInAppApprovalOnly(tool)) {
            return listOf(deny)
        }
        return listOf(
            deny,
            decisionAction(
                action = AgentNotificationActionReceiver.ACTION_APPROVE_TOOL,
                requestOffset = APPROVE_ACTION_REQUEST_OFFSET,
                title = context.getString(R.string.live_update_action_allow_once),
                conversationId = conversationId,
                runId = runId,
                toolCallId = tool.toolCallId,
                token = token,
            ),
        )
    }

    private fun decisionAction(
        action: String,
        requestOffset: Int,
        title: String,
        conversationId: Uuid,
        runId: String?,
        toolCallId: String,
        token: String,
    ): NotificationActionConfig {
        val intent = Intent(context, AgentNotificationActionReceiver::class.java).apply {
            this.action = action
            putExtra(AgentNotificationActionReceiver.EXTRA_CONVERSATION_ID, conversationId.toString())
            putExtra(AgentNotificationActionReceiver.EXTRA_TOOL_CALL_ID, toolCallId)
            putExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN, token)
            // P1-05: the runId lets the receiver validate ownership before acting.
            if (runId != null) {
                putExtra(AgentNotificationActionReceiver.EXTRA_RUN_ID, runId)
            }
        }
        return NotificationActionConfig(
            title = title,
            intent = broadcast(intent, conversationId, requestOffset),
            authenticationRequired = true,
        )
    }

    private fun replyAction(
        conversationId: Uuid,
        runId: String?,
        tool: UIMessagePart.Tool,
        choices: List<String>,
    ): NotificationActionConfig {
        // P8-10: the reply is bound to the ask_user call the user saw — one-time
        // token, so an old notification cannot answer a resolved question.
        val token = approvalTokens.issue(
            runId = runId,
            conversationId = conversationId.toString(),
            toolCallId = tool.toolCallId,
            argsDigest = argsDigest(tool.input),
        )
        val intent = Intent(context, AgentNotificationActionReceiver::class.java).apply {
            action = AgentNotificationActionReceiver.ACTION_REPLY_ASK_USER
            putExtra(AgentNotificationActionReceiver.EXTRA_CONVERSATION_ID, conversationId.toString())
            putExtra(AgentNotificationActionReceiver.EXTRA_TOOL_CALL_ID, tool.toolCallId)
            putExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN, token)
            if (runId != null) {
                putExtra(AgentNotificationActionReceiver.EXTRA_RUN_ID, runId)
            }
        }
        val remoteInput = RemoteInput.Builder(AgentNotificationActionReceiver.EXTRA_REPLY_TEXT)
            .setLabel(context.getString(R.string.notification_live_status_reply_hint))
            .apply { if (choices.isNotEmpty()) setChoices(choices.toTypedArray()) }
            .build()
        return NotificationActionConfig(
            title = context.getString(R.string.notification_live_status_action_reply),
            intent = broadcast(intent, conversationId, REPLY_ACTION_REQUEST_OFFSET, mutable = true),
            remoteInput = remoteInput,
            // 快捷答案只用 ask_user 自带的候选项，不让系统再生成猜测性回复。
            allowGeneratedReplies = false,
        )
    }

    private fun stopAction(conversationId: Uuid, runId: String?): NotificationActionConfig {
        val intent = Intent(context, AgentNotificationActionReceiver::class.java).apply {
            action = AgentNotificationActionReceiver.ACTION_STOP_GENERATION
            putExtra(AgentNotificationActionReceiver.EXTRA_CONVERSATION_ID, conversationId.toString())
            // P1-05: the stop action carries the runId so the receiver can
            // cancel exactly the run this notification belongs to.
            if (runId != null) {
                putExtra(AgentNotificationActionReceiver.EXTRA_RUN_ID, runId)
            }
        }
        return NotificationActionConfig(
            title = context.getString(R.string.notification_live_status_action_stop),
            intent = broadcast(intent, conversationId, STOP_ACTION_REQUEST_OFFSET),
        )
    }

    private fun retryAction(conversationId: Uuid, runId: String?): NotificationActionConfig {
        val intent = Intent(context, AgentNotificationActionReceiver::class.java).apply {
            action = AgentNotificationActionReceiver.ACTION_RETRY_GENERATION
            putExtra(AgentNotificationActionReceiver.EXTRA_CONVERSATION_ID, conversationId.toString())
            if (runId != null) {
                putExtra(AgentNotificationActionReceiver.EXTRA_RUN_ID, runId)
            }
        }
        return NotificationActionConfig(
            title = context.getString(R.string.live_update_action_retry),
            intent = broadcast(intent, conversationId, RETRY_ACTION_REQUEST_OFFSET),
        )
    }

    private fun broadcast(
        intent: Intent,
        conversationId: Uuid,
        requestOffset: Int,
        mutable: Boolean = false,
    ): PendingIntent {
        // Extras do not participate in PendingIntent identity. An older action
        // must keep the run and approval token that the user originally saw.
        intent.data = Uri.Builder()
            .scheme("amberagent-notification")
            .authority(conversationId.toString())
            .appendPath(intent.getStringExtra(AgentNotificationActionReceiver.EXTRA_RUN_ID).orEmpty())
            .appendPath(intent.getStringExtra(AgentNotificationActionReceiver.EXTRA_TOOL_CALL_ID).orEmpty())
            .appendPath(intent.getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN).orEmpty())
            .build()
        return PendingIntent.getBroadcast(
            context,
            conversationId.hashCode() + requestOffset,
            intent,
            (if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE) or
                PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    // ---- 语义 ----

    private enum class LiveTone(val hex: String) {
        RUNNING("#D9934C"),
        ATTENTION("#C8643F"),
        SUCCESS("#5CA687"),
        FAILURE("#D65A54");

        val color = Color.parseColor(hex)
    }

    private class Session(val startedAt: Long) {
        var updatedAt: Long = 0
        var signature: String? = null
        var fastFingerprint: Long = 0L
        var runId: String? = null
        var progress: Int = 18
        var waitingSince: Long? = null
    }

    private fun AgentLiveStatusKind.tone(): LiveTone = when (this) {
        AgentLiveStatusKind.WAITING_PERMISSION, AgentLiveStatusKind.WAITING_USER -> LiveTone.ATTENTION
        AgentLiveStatusKind.COMPLETED -> LiveTone.SUCCESS
        AgentLiveStatusKind.FAILED -> LiveTone.FAILURE
        else -> LiveTone.RUNNING
    }

    private fun AgentLiveStatusKind.isWaiting(): Boolean =
        this == AgentLiveStatusKind.WAITING_PERMISSION || this == AgentLiveStatusKind.WAITING_USER

    private fun AgentLiveStatusKind.isRunning(): Boolean =
        this == AgentLiveStatusKind.PLANNING ||
            this == AgentLiveStatusKind.RUNNING_TOOL ||
            this == AgentLiveStatusKind.WRITING

    // Phase markers, not a time estimate. Only executed tools advance the working marker.
    private fun AgentLiveStatus.progress(): Int = when (kind) {
        AgentLiveStatusKind.IDLE -> 0
        AgentLiveStatusKind.PLANNING -> 18
        AgentLiveStatusKind.RUNNING_TOOL -> 58 + stepsDone.coerceAtMost(11) * 2
        AgentLiveStatusKind.WAITING_PERMISSION, AgentLiveStatusKind.WAITING_USER -> 52
        AgentLiveStatusKind.WRITING -> 84
        AgentLiveStatusKind.COMPLETED -> 100
        AgentLiveStatusKind.FAILED -> 36
    }

    private fun LiveFailureReason.titleRes(): Int = when (this) {
        LiveFailureReason.NETWORK -> R.string.live_update_failed_network
        LiveFailureReason.QUOTA -> R.string.live_update_failed_quota
        LiveFailureReason.SERVICE -> R.string.live_update_failed_service
        LiveFailureReason.OTHER -> R.string.live_update_failed_other
    }

    companion object {
        private const val LIVE_NOTIFICATION_OFFSET = 10_000
        private const val STOP_ACTION_REQUEST_OFFSET = 20_000
        private const val APPROVE_ACTION_REQUEST_OFFSET = 21_000
        private const val DENY_ACTION_REQUEST_OFFSET = 22_000
        private const val REPLY_ACTION_REQUEST_OFFSET = 23_000
        private const val RETRY_ACTION_REQUEST_OFFSET = 24_000
        private const val ASK_USER_TOOL = "ask_user"
        // Chronometer ticks natively in SystemUI; identical steady-state status signatures do not
        // need per-second NotificationManager IPC re-posts during long streaming turns.
        private const val STEADY_REFRESH_INTERVAL_MS = 30_000L
        private const val MAX_TOOL_TITLE_CHARS = 32
        private const val MAX_COMMAND_CHARS = 48
        private const val MAX_QUESTION_CHARS = 60
        private const val MAX_SUMMARY_CHARS = 80
        private const val MAX_INSTALL_TARGETS = 3
        private const val MAX_REPLY_CHOICES = 3
        private const val COMPLETED_TIMEOUT_MS = 2 * 60 * 1000L
        private const val FAILURE_TIMEOUT_MS = 10 * 60 * 1000L
        private const val RUNNING_ISLAND_TIMEOUT_SECONDS = 60 * 60
        private const val WAITING_ISLAND_TIMEOUT_SECONDS = 2 * 60 * 60
        private val STEP_FAILED_STATUSES = setOf(
            ToolActivityStatus.FAILED,
            ToolActivityStatus.TIMED_OUT,
            ToolActivityStatus.INTERRUPTED,
            ToolActivityStatus.CANCELLED,
        )
        private val URL_REGEX = Regex("https?://[^\\s\"'}]+")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val INSTALL_COMMAND_REGEX = Regex(
            "\\b(?:apk\\s+add|pip3?\\s+install|uv\\s+pip\\s+install|npm\\s+install|pnpm\\s+add|yarn\\s+add)\\b\\s+([^;&|]+)"
        )
        private val MANDATORY_IN_APP_APPROVAL_TOOLS = setOf(
            "screen_run_goal",
            "screen_run_flow",
            "screen_add_app",
            "mcp_server_manage",
            "recipe_import",
            "recipe_rollback",
            "recipe_delete",
            "wm_run_goal",
            "wm_fetch_replay",
            "wm_site_add",
            "wm_site_remove",
            "wm_eval",
            "wm_upload_file",
            "send_to_device",
            "handoff_to_device",
            "delegate_to",
        )

        /**
         * High-risk (`ToolRisk.High`) and `mandatoryApproval` / `alwaysAsk` tools must only be
         * approved inside the app where the full parameters and risk notice are visible; the
         * notification shade / lock screen may only deny them.
         */
        fun requiresInAppApprovalOnly(tool: UIMessagePart.Tool): Boolean {
            if (tool.requiresIndividualScreenApproval()) {
                return true
            }
            if (tool.metadata?.containsKey(JevAutoApprovalGate.METADATA_KEY) == true) {
                return true
            }
            if (TurnTaintPolicy.requiresIndividualApproval(tool)) return true
            val nested = tool.pendingRecipeApprovalStep()
            val inner = nested?.get("permission_trace") as? JsonObject
            val outer = tool.metadata?.get("permission_trace") as? JsonObject
            if (nested != null && inner == null || tool.toolName.startsWith("recipe__") && inner == null && outer == null) return true
            for (trace in listOfNotNull(inner, outer)) {
                val source = (trace["source"] as? JsonPrimitive)?.contentOrNull
                if (source == TurnTaintPolicy.SOURCE_TAINT_OUTBOUND_GATE || source == "cross_device_approval") return true
                val policy = trace["policy"] as? JsonObject ?: continue
                if ((policy["risk"] as? JsonPrimitive)?.contentOrNull.equals("high", ignoreCase = true) ||
                    (policy["mandatory_approval"] as? JsonPrimitive)?.booleanOrNull == true ||
                    (policy["always_ask"] as? JsonPrimitive)?.booleanOrNull == true
                ) return true
            }
            val nestedName = (inner?.get("tool_name") as? JsonPrimitive)?.contentOrNull
            if (nested != null && nestedName.isNullOrBlank()) return true
            if (nestedName != null && (SshApprovalTargetGuard.handles(nestedName) || nestedName.startsWith("ssh_") ||
                    requiresInApp(nestedName, "{}"))) return true
            return requiresInApp(tool.toolName, tool.input)
        }

        private fun requiresInApp(name: String, input: String): Boolean {
            val policy = Tool(
                name = name,
                description = "",
                mandatoryApproval = name in MANDATORY_IN_APP_APPROVAL_TOOLS || name == "theme_pack_import",
                execute = { emptyList() },
            ).invocationPolicy(input)
            return policy.risk == ToolRisk.High || policy.mandatoryApproval || policy.alwaysAsk
        }
    }
}

private val QUOTA_REGEX = Regex(
    "\\b429\\b|\\b402\\b|quota|rate.?limit|insufficient|billing|credit|余额|额度|限流",
    RegexOption.IGNORE_CASE,
)

/** 按异常链归类失败原因；只看类型和消息关键词，不把异常名给用户看。 */
internal fun liveFailureReason(error: Throwable): LiveFailureReason {
    val chain = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(8).toList()
    if (chain.any { QUOTA_REGEX.containsMatchIn(it.message.orEmpty()) }) return LiveFailureReason.QUOTA
    if (chain.any { it is IOException }) return LiveFailureReason.NETWORK
    if (chain.any { it is HttpException }) return LiveFailureReason.SERVICE
    return LiveFailureReason.OTHER
}
