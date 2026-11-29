package app.amber.feature.macgateway

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.toMessageNode
import app.amber.core.service.ConversationStore
import app.amber.core.utils.ChatSendTransitionTracker
import java.util.UUID
import kotlin.uuid.Uuid

internal val GatewayEndpointRole.dialogueSourceKey: String
    get() = when (this) {
        GatewayEndpointRole.CLOUD -> "cloud"
        GatewayEndpointRole.MAC -> "mac"
    }

/**
 * Receiving sink for conversation timeline entries produced by Cloud Dialogue v1.
 *
 * Only `user_message` / `followup`, `assistant_reply`, and `task_result` enter the conversation
 * timeline; `process_event` never enters the timeline or creates per-tool cards.
 */
interface CloudDialogueTimelineSink {
    fun scopedToHost(hostRole: GatewayEndpointRole): CloudDialogueTimelineSink = this

    suspend fun appendUserMessage(
        conversationId: String,
        text: String,
        eventId: String? = null,
    )

    suspend fun appendLocalUserMessage(conversationId: String, text: String, eventId: String?, requestId: String) =
        appendUserMessage(conversationId, text, eventId)

    suspend fun appendAssistantReply(
        conversationId: String,
        text: String,
        eventId: String,
        topicId: String,
    )

    suspend fun appendTaskResult(
        conversationId: String,
        workItemId: String,
        taskTitle: String?,
        outcome: String?,
        text: String,
        eventId: String,
        topicId: String,
        sourceRefs: List<String> = emptyList(),
        sourcePaths: List<String> = emptyList(),
        outcomeUnknown: Boolean = false,
    )

    object NoOp : CloudDialogueTimelineSink {
        override suspend fun appendUserMessage(conversationId: String, text: String, eventId: String?) = Unit
        override suspend fun appendAssistantReply(conversationId: String, text: String, eventId: String, topicId: String) = Unit
        override suspend fun appendTaskResult(
            conversationId: String,
            workItemId: String,
            taskTitle: String?,
            outcome: String?,
            text: String,
            eventId: String,
            topicId: String,
            sourceRefs: List<String>,
            sourcePaths: List<String>,
            outcomeUnknown: Boolean,
        ) = Unit
    }
}

class ConversationStoreCloudDialogueSink(
    private val conversationStore: ConversationStore,
    private val hostRole: GatewayEndpointRole = GatewayEndpointRole.CLOUD,
) : CloudDialogueTimelineSink {
    override fun scopedToHost(hostRole: GatewayEndpointRole): CloudDialogueTimelineSink =
        if (this.hostRole == hostRole) this else ConversationStoreCloudDialogueSink(conversationStore, hostRole)

    private val hostSourceAnnotations: List<UIMessageAnnotation>
        get() = listOf(UIMessageAnnotation.DialogueHostSource(hostRole.dialogueSourceKey))

    private fun deterministicEventMessageId(kind: String, key: String?): Uuid {
        val trimmed = key?.trim().orEmpty()
        if (trimmed.isEmpty()) return Uuid.random()
        val parsed = runCatching { Uuid.parse(trimmed) }.getOrNull()
        if (parsed != null) return parsed
        val seed = "amber-remote-dialogue:${hostRole.dialogueSourceKey}:$kind:$trimmed"
        return Uuid.parse(UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString())
    }

    override suspend fun appendUserMessage(
        conversationId: String,
        text: String,
        eventId: String?,
    ) {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        appendUserNode(uuid, text, deterministicEventMessageId("user", eventId))
    }

    override suspend fun appendLocalUserMessage(conversationId: String, text: String, eventId: String?, requestId: String) {
        val messageId = runCatching { Uuid.parse(requestId) }.getOrElse {
            deterministicEventMessageId("local-user", requestId.ifBlank { eventId })
        }
        ChatSendTransitionTracker.markSentUserMessage(conversationId, messageId.toString())
        check(appendUserNode(Uuid.parse(conversationId), text, messageId)) {
            "The conversation changed before the message could be saved."
        }
    }

    private suspend fun appendUserNode(conversationId: Uuid, text: String, messageId: Uuid): Boolean {
        val node = UIMessage(
            id = messageId,
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(text)),
            annotations = hostSourceAnnotations,
        ).toMessageNode()
        return conversationStore.appendCloudDialogueNode(
            conversationId = conversationId,
            node = node,
            titleHint = text,
        )
    }

    override suspend fun appendAssistantReply(
        conversationId: String,
        text: String,
        eventId: String,
        topicId: String,
    ) {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        val messageId = deterministicEventMessageId("assistant", eventId)
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(text)),
            annotations = hostSourceAnnotations,
        ).toMessageNode()
        if (conversationStore.appendCloudDialogueNode(conversationId = uuid, node = node)) {
            ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        }
    }

    override suspend fun appendTaskResult(
        conversationId: String,
        workItemId: String,
        taskTitle: String?,
        outcome: String?,
        text: String,
        eventId: String,
        topicId: String,
        sourceRefs: List<String>,
        sourcePaths: List<String>,
        outcomeUnknown: Boolean,
    ) {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        val formatted = formatTaskResultMarkdown(
            workItemId = workItemId,
            taskTitle = taskTitle,
            outcome = outcome,
            text = text,
            sourceRefs = sourceRefs,
            sourcePaths = sourcePaths,
            outcomeUnknown = outcomeUnknown,
        )
        val messageId = deterministicEventMessageId("task-result", eventId.ifBlank { "$workItemId:$topicId" })
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(formatted)),
            annotations = hostSourceAnnotations,
        ).toMessageNode()
        if (conversationStore.appendCloudDialogueNode(conversationId = uuid, node = node)) {
            ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        }
    }

    companion object {
        fun formatTaskResultMarkdown(
            workItemId: String,
            taskTitle: String?,
            outcome: String?,
            text: String,
            sourceRefs: List<String> = emptyList(),
            sourcePaths: List<String> = emptyList(),
            outcomeUnknown: Boolean = false,
        ): String {
            val label = taskTitle?.takeIf { it.isNotBlank() && it != workItemId } ?: workItemId
            val normalizedOutcome = when {
                outcomeUnknown -> "outcome_unknown"
                !outcome.isNullOrBlank() -> outcome
                else -> "completed"
            }
            val body = text.trim()
            val sources = (sourceRefs + sourcePaths)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            return buildString {
                append("**[").append(label).append(" · ").append(normalizedOutcome).append("]**")
                if (outcomeUnknown) {
                    append("\n\n> 执行结果未知（outcomeUnknown），可在下方选择重查、重试或放弃。")
                }
                if (body.isNotEmpty()) {
                    append("\n\n").append(body)
                }
                if (sources.isNotEmpty()) {
                    append("\n\n来源：")
                    sources.forEach { source ->
                        append("\n- `").append(source).append("`")
                    }
                }
            }
        }
    }
}
