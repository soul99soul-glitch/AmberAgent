package app.amber.feature.cron

import android.util.Log
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEphemeralInterjectionMessage
import app.amber.ai.ui.isVoiceCallSummary
import app.amber.core.agent.runtime.AgentRunSnapshot
import app.amber.core.ai.generative.GenUiAndroidRuntime
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenUiSurfaceSnapshot
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.core.model.Conversation
import app.amber.core.model.toMessageNode
import app.amber.core.repository.ConversationRepository
import app.amber.core.service.ConversationStore
import app.amber.core.service.DialogueNodeAppendResult
import app.amber.core.utils.ChatSendTransitionTracker
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.chat.api.ChatTurnArtifact
import kotlinx.coroutines.CancellationException
import java.util.UUID
import kotlin.uuid.Uuid

private const val TAG = "LocalProactiveBridge"
private const val MAIN_CONTEXT_WINDOW_NODES = 16
private const val MAIN_CONTEXT_MAX_MESSAGES = 8
private const val MAIN_CONTEXT_MAX_PER_MESSAGE_CHARS = 280
private const val MAIN_CONTEXT_MAX_TOTAL_CHARS = 2_000
private const val PROJECTED_REPLY_MAX_CHARS = 4_000

private val SILENT_PROACTIVE_SENTINELS = setOf(
    "heartbeat_ok",
    "no_reply",
    "无需汇报",
    "暂无变化",
    "无变化",
)

/**
 * Extracts a bounded, read-only slice of the user's recent main-chat conversation turns so
 * isolated on-device proactive tasks (scheduled cron / periodic check-in) stay aware of recent
 * commitments and context without polluting the main chat history during background execution.
 */
internal fun formatMainConversationRecentContext(
    conversation: Conversation?,
    maxMessages: Int = MAIN_CONTEXT_MAX_MESSAGES,
    maxPerMessageChars: Int = MAIN_CONTEXT_MAX_PER_MESSAGE_CHARS,
    maxTotalChars: Int = MAIN_CONTEXT_MAX_TOTAL_CHARS,
    excludeCronId: String? = null,
): String? {
    if (conversation == null || conversation.messageNodes.isEmpty()) return null
    val candidates = conversation.messageNodes.asSequence()
        .map { it.currentMessage }
        .filter { msg ->
            (msg.role == MessageRole.USER || msg.role == MessageRole.ASSISTANT) &&
                (excludeCronId == null ||
                    (msg.originRef?.eventId?.startsWith("local-proactive:cron:$excludeCronId:") != true &&
                        msg.parts.none {
                            (it.metadata?.get(CRON_CARD_KEY) as? JsonObject)?.get("taskId") == JsonPrimitive(excludeCronId)
                        })) &&
                !msg.isEphemeralInterjectionMessage &&
                !msg.isVoiceCallSummary &&
                (msg.virtualScreenRunId == null || msg.virtualScreenResult)
        }
        .mapNotNull { msg ->
            val body = msg.parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text.trim() }
                .trim()
                .replace(Regex("\n{3,}"), "\n\n")
            if (body.isEmpty()) return@mapNotNull null
            val roleLabel = if (msg.role == MessageRole.USER) "用户" else "助手"
            val clipped = if (body.length > maxPerMessageChars) {
                body.take(maxPerMessageChars).trimEnd() + "…"
            } else {
                body
            }
            "[$roleLabel] $clipped"
        }
        .toList()
        .takeLast(maxMessages.coerceAtLeast(1))

    if (candidates.isEmpty()) return null

    // Keep newest lines within total character budget.
    val selectedReversed = ArrayList<String>(candidates.size)
    var totalChars = 0
    for (line in candidates.asReversed()) {
        val added = line.length + if (selectedReversed.isEmpty()) 0 else 1
        if (selectedReversed.isNotEmpty() && totalChars + added > maxTotalChars) break
        selectedReversed.add(line)
        totalChars += added
    }
    if (selectedReversed.isEmpty()) return null
    return selectedReversed.asReversed().joinToString("\n")
}

internal data class CronRoutingTarget(
    val conversationId: String,
    val specialistBot: SpecialistBot?,
)

internal fun resolveCronRoutingTarget(
    targetBotId: String?,
    findBot: (String) -> SpecialistBot?,
    mainSessionStore: PersonalAgentMainSessionStore,
): CronRoutingTarget? {
    val boundBot = targetBotId?.trim()?.takeIf { it.isNotEmpty() }?.let(findBot)
    if (boundBot != null) {
        return CronRoutingTarget(conversationId = boundBot.conversationId, specialistBot = boundBot)
    }
    val mainId = runCatching { mainSessionStore.localMainConversationId() }.getOrNull() ?: return null
    return CronRoutingTarget(conversationId = mainId, specialistBot = null)
}

internal suspend fun readConversationRecentContext(
    repository: ConversationRepository,
    targetConversationId: String?,
    excludeConversationId: Uuid? = null,
    excludeCronId: String? = null,
): String? {
    val rawId = targetConversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val targetUuid = runCatching { Uuid.parse(rawId) }.getOrNull() ?: return null
    if (excludeConversationId != null && targetUuid == excludeConversationId) return null
    return try {
        val tail = repository.getConversationTailById(targetUuid, MAIN_CONTEXT_WINDOW_NODES)
        formatMainConversationRecentContext(tail?.conversation, excludeCronId = excludeCronId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Unable to read recent target conversation context", error)
        null
    }
}

internal suspend fun readMainConversationRecentContext(
    repository: ConversationRepository,
    mainSessionStore: PersonalAgentMainSessionStore,
    excludeConversationId: Uuid? = null,
): String? {
    val mainIdRaw = runCatching { mainSessionStore.localMainConversationId() }.getOrNull() ?: return null
    return readConversationRecentContext(
        repository = repository,
        targetConversationId = mainIdRaw,
        excludeConversationId = excludeConversationId,
    )
}

internal fun Conversation.proactiveRunReplyText(messageId: String): String? {
    val message = messageNodes.asSequence()
        .flatMap { it.messages.asSequence() }
        .firstOrNull { it.id.toString() == messageId && it.role == MessageRole.ASSISTANT }
        ?: return null
    return message.replyMarkdown()?.take(PROJECTED_REPLY_MAX_CHARS)
}

private fun UIMessage.replyMarkdown(): String? =
    parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n\n") { it.text.trim() }
        .trim()
        .takeIf { it.isNotEmpty() }

internal suspend fun readProactiveRunReplyText(
    repository: ConversationRepository,
    conversationId: Uuid,
    terminal: AgentRunSnapshot,
): String? {
    val messageId = (terminal.artifact as? ChatTurnArtifact)?.assistantMessageId ?: return null
    return try {
        repository.getConversationById(conversationId)?.proactiveRunReplyText(messageId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Unable to read completed proactive reply text", error)
        null
    }
}

internal fun isSilentTaskReadout(trigger: UIMessage?, reply: UIMessage): Boolean {
    if (trigger?.parts?.any { part ->
            part.metadata?.let { "cron_task_id" in it || "heartbeat_id" in it } == true
        } != true) return false
    val text = reply.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    return if (trigger.cronAssignment() != null) isSilentCronReply(text) else isSilentProactiveReply(text)
}

internal fun isSilentProactiveReply(text: String?): Boolean {
    val trimmed = text?.trim().orEmpty()
    if (trimmed.isEmpty()) return true
    val normalized = trimmed.trim('`', '"', '\'', '.', '。', '!', '！').lowercase()
    return normalized in SILENT_PROACTIVE_SENTINELS
}

internal fun isSilentCronReply(text: String?): Boolean =
    isSilentProactiveReply(text) || text?.trimStart()?.startsWith("[WATCH_SILENT]", ignoreCase = true) == true

internal data class CronReport(val body: String?, val summary: String?, val surface: GenUiSurfaceSnapshot?)

internal fun Conversation.cronReport(messageId: String, run: CronUiRun): CronReport? {
    val message = messageNodes.asSequence().flatMap { it.messages.asSequence() }
        .firstOrNull { it.id.toString() == messageId && it.role == MessageRole.ASSISTANT } ?: return null
    val text = message.replyMarkdown()
    val sealed = message.getTools().firstNotNullOfOrNull { tool ->
        if (tool.toolName != GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME) return@firstNotNullOfOrNull null
        tool.output.filterIsInstance<UIMessagePart.Text>().firstOrNull { GenUiAndroidRuntime.textSurfaceJson(it) != null }
    }
    // A later Markdown answer supersedes a failed render in an earlier mixed tool batch.
    val last = message.parts.lastOrNull { it is UIMessagePart.Tool || it is UIMessagePart.Text && it.text.isNotBlank() }
    val fallback = sealed?.text?.takeIf { it.isNotBlank() }
        ?: (last as? UIMessagePart.Tool)?.takeIf { it.isExecuted }?.cronFallback()
    if ((text != null && isSilentCronReply(text)) || (fallback != null && isSilentCronReply(fallback))) {
        val silent = text?.takeIf(::isSilentCronReply) ?: fallback
        return CronReport(silent, null, null)
    }
    val body = (fallback ?: text)?.trim()
    val summary = body?.replace(Regex("\\s+"), " ")?.take(180)
    return CronReport(body, summary, if (run.enabled) message.cronSurface() else null)
}

internal suspend fun readCronReport(
    repository: ConversationRepository, conversationId: Uuid, terminal: AgentRunSnapshot, run: CronUiRun,
): CronReport? {
    val messageId = (terminal.artifact as? ChatTurnArtifact)?.assistantMessageId ?: return null
    return try {
        repository.getConversationById(conversationId)?.cronReport(messageId, run)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Unable to read completed scheduled report", error)
        null
    }
}

internal fun CronUiRun.projectionPart(body: String, surface: GenUiSurfaceSnapshot?): UIMessagePart.Text {
    val messageId = deterministicLocalProactiveMessageId(projectionKey).toString()
    val metadata = buildJsonObject {
        put(CRON_CARD_KEY, buildJsonObject {
            put("taskId", task.id)
            put("title", task.title)
            put("helper", task.resolvedPixelHelperName())
            put("conversationId", task.conversationId)
            if (template != null && surface != null) put("templateRevision", task.uiTemplateRevision)
        })
        surface?.copy(sourceMessageId = messageId, surfaceId = "cron_$messageId", sourceToolCallId = null)
            ?.toJsonString()?.takeIf { it.encodeToByteArray().size <= GenUiNativeContract.MAX_NATIVE_BYTES }
            ?.let { put(GenUiNativeContract.SURFACE_METADATA_KEY, it) }
    }
    return UIMessagePart.Text(body, metadata)
}

/** A duplicate ID alone does not prove that this run delivered this snapshot. */
internal suspend fun CronUiRun.deliveredFirstEdit(
    result: DialogueNodeAppendResult,
    targetId: String?,
    report: CronReport?,
    repository: ConversationRepository,
): CronUiEdit? {
    if (result != DialogueNodeAppendResult.Inserted && result != DialogueNodeAppendResult.AlreadyPresent) return null
    val target = targetId?.let(Uuid::parseOrNull) ?: return null
    val surface = report?.surface ?: return null
    val body = report.body?.takeUnless(::isSilentCronReply) ?: return null
    if (template != null || task.nextRunAtMs == null || target.toString() == task.conversationId) return null
    val expected = projectionPart(formatProjectedProactiveMessage(task.title, body), surface)
    if (GenUiAndroidRuntime.textSurfaceJson(expected) == null) return null
    if (result == DialogueNodeAppendResult.AlreadyPresent) {
        val id = deterministicLocalProactiveMessageId(projectionKey)
        val saved = repository.selectedMessageById(target, id) ?: return null
        val origin = MessageOriginRef(target.toString(), LOCAL_ORIGIN_LEDGER_ID, "local-proactive:$projectionKey")
        if (saved.role != MessageRole.ASSISTANT || saved.originRef != origin || saved.parts.singleOrNull() != expected) return null
    }
    return firstEdit(surface)
}

internal fun formatProjectedProactiveMessage(
    taskTitle: String?,
    replyText: String,
): String {
    val cleanReply = replyText.trim()
    val cleanTitle = taskTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return cleanReply
    if (cleanReply.startsWith("【$cleanTitle】") || cleanReply.startsWith("**$cleanTitle**")) {
        return cleanReply
    }
    return "【$cleanTitle】\n\n$cleanReply"
}

internal fun deterministicLocalProactiveMessageId(projectionKey: String): Uuid {
    val jvmUuid = UUID.nameUUIDFromBytes("amber:local-proactive:$projectionKey".toByteArray(Charsets.UTF_8))
    return Uuid.parse(jvmUuid.toString())
}

internal suspend fun projectLocalProactiveResultToConversation(
    conversationStore: ConversationStore,
    targetConversationId: String?,
    sourceConversationId: Uuid,
    projectionKey: String,
    taskTitle: String?,
    replyText: String?,
    cron: CronUiRun? = null,
    surface: GenUiSurfaceSnapshot? = null,
): DialogueNodeAppendResult {
    if (cron != null && isSilentCronReply(replyText)) return DialogueNodeAppendResult.Rejected
    if (isSilentProactiveReply(replyText)) return DialogueNodeAppendResult.Rejected
    val targetIdRaw = targetConversationId?.trim() ?: return DialogueNodeAppendResult.Rejected
    val targetUuid = runCatching { Uuid.parse(targetIdRaw) }.getOrNull() ?: return DialogueNodeAppendResult.Rejected
    if (targetUuid == sourceConversationId) {
        return if (cron == null) DialogueNodeAppendResult.AlreadyPresent else DialogueNodeAppendResult.Rejected
    }

    val body = formatProjectedProactiveMessage(taskTitle, replyText!!.trim())
    val messageId = deterministicLocalProactiveMessageId(projectionKey)
    val node = UIMessage(
        id = messageId,
        role = MessageRole.ASSISTANT,
        parts = listOf(cron?.projectionPart(body, surface) ?: UIMessagePart.Text(body)),
        originRef = MessageOriginRef(
            conversationId = targetIdRaw,
            originLedgerId = LOCAL_ORIGIN_LEDGER_ID,
            eventId = "local-proactive:$projectionKey",
        ),
        hasProactiveSignal = true,
    ).toMessageNode()

    return try {
        val result = conversationStore.appendDialogueNode(
            conversationId = targetUuid,
            node = node,
            titleHint = taskTitle,
        )
        if (result == DialogueNodeAppendResult.Inserted) {
            ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        }
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Unable to project proactive result into target conversation", error)
        DialogueNodeAppendResult.Rejected
    }
}

/**
 * Projects a completed on-device proactive run's final user-facing reply into the unified local
 * main conversation so the user sees it seamlessly in-stream and can follow up without losing
 * context. Deduplicated deterministically by [projectionKey].
 */
internal suspend fun projectLocalProactiveResultToMain(
    conversationStore: ConversationStore,
    mainSessionStore: PersonalAgentMainSessionStore,
    sourceConversationId: Uuid,
    projectionKey: String,
    taskTitle: String?,
    replyText: String?,
): String? {
    val mainIdRaw = runCatching { mainSessionStore.localMainConversationId() }.getOrNull() ?: return null
    val result = projectLocalProactiveResultToConversation(
        conversationStore = conversationStore,
        targetConversationId = mainIdRaw,
        sourceConversationId = sourceConversationId,
        projectionKey = projectionKey,
        taskTitle = taskTitle,
        replyText = replyText,
    )
    return mainIdRaw.takeUnless { result == DialogueNodeAppendResult.Rejected }
}
