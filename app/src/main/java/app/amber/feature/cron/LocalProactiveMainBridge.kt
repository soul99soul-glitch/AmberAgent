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
): String? {
    if (conversation == null || conversation.messageNodes.isEmpty()) return null
    val candidates = conversation.messageNodes.asSequence()
        .map { it.currentMessage }
        .filter { msg ->
            (msg.role == MessageRole.USER || msg.role == MessageRole.ASSISTANT) &&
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
): String? {
    val rawId = targetConversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val targetUuid = runCatching { Uuid.parse(rawId) }.getOrNull() ?: return null
    if (excludeConversationId != null && targetUuid == excludeConversationId) return null
    return try {
        val tail = repository.getConversationTailById(targetUuid, MAIN_CONTEXT_WINDOW_NODES)
        formatMainConversationRecentContext(tail?.conversation)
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
    return message.parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n\n") { it.text.trim() }
        .trim()
        .take(PROJECTED_REPLY_MAX_CHARS)
        .takeIf { it.isNotEmpty() }
}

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
    return isSilentProactiveReply(reply.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })
}

internal fun isSilentProactiveReply(text: String?): Boolean {
    val trimmed = text?.trim().orEmpty()
    if (trimmed.isEmpty()) return true
    val normalized = trimmed.trim('`', '"', '\'', '.', '。', '!', '！').lowercase()
    return normalized in SILENT_PROACTIVE_SENTINELS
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
): DialogueNodeAppendResult {
    if (isSilentProactiveReply(replyText)) return DialogueNodeAppendResult.Rejected
    val targetIdRaw = targetConversationId?.trim() ?: return DialogueNodeAppendResult.Rejected
    val targetUuid = runCatching { Uuid.parse(targetIdRaw) }.getOrNull() ?: return DialogueNodeAppendResult.Rejected
    if (targetUuid == sourceConversationId) return DialogueNodeAppendResult.AlreadyPresent

    val body = formatProjectedProactiveMessage(taskTitle, replyText!!.trim())
    val messageId = deterministicLocalProactiveMessageId(projectionKey)
    val node = UIMessage(
        id = messageId,
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(body)),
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
