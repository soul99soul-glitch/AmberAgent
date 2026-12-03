package app.amber.feature.macgateway

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.DEFAULT_CLOUD_ORIGIN_LEDGER_ID
import app.amber.ai.ui.DEFAULT_MAC_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReactionState
import app.amber.ai.ui.MessageReplyTo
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

internal val GatewayEndpointRole.defaultOriginLedgerId: String
    get() = when (this) {
        GatewayEndpointRole.CLOUD -> DEFAULT_CLOUD_ORIGIN_LEDGER_ID
        GatewayEndpointRole.MAC -> DEFAULT_MAC_ORIGIN_LEDGER_ID
    }

/**
 * Receiving sink for conversation timeline entries produced by Cloud Dialogue v1.
 *
 * Only `user_message` / `followup`, `assistant_reply`, and `task_result` enter the conversation
 * timeline; `process_event` and `message_reaction` never create new chat bubbles.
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

/**
 * Extended timeline sink supporting M3 canonical anchors (`originRef`), structured quote replies
 * (`replyTo`), and incremental/folded bubble reactions (`reactions`). Kept as a sub-interface so
 * legacy Kotlin interface delegates (`by CloudDialogueTimelineSink.NoOp`) never bypass overrides.
 */
interface RichCloudDialogueTimelineSink : CloudDialogueTimelineSink {
    fun scopedToGateway(gatewayId: String): RichCloudDialogueTimelineSink = this

    suspend fun appendUserMessageWithMeta(
        conversationId: String,
        text: String,
        eventId: String? = null,
        originRef: MessageOriginRef? = null,
        replyTo: MessageReplyTo? = null,
        initialReactions: Map<String, MessageReactionState> = emptyMap(),
    )

    suspend fun appendUserMessageWithParts(
        conversationId: String,
        text: String,
        eventId: String?,
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        initialReactions: Map<String, MessageReactionState>,
        parts: List<UIMessagePart>?,
    ) = appendUserMessageWithMeta(conversationId, text, eventId, originRef, replyTo, initialReactions)

    suspend fun appendLocalUserMessageWithMeta(
        conversationId: String,
        text: String,
        eventId: String?,
        requestId: String,
        originRef: MessageOriginRef? = null,
        replyTo: MessageReplyTo? = null,
        voiceDelegationItemId: String? = null,
    ): String

    suspend fun appendLocalUserMessageWithParts(
        conversationId: String,
        text: String,
        eventId: String?,
        requestId: String,
        originRef: MessageOriginRef? = null,
        replyTo: MessageReplyTo? = null,
        voiceDelegationItemId: String? = null,
        parts: List<UIMessagePart>? = null,
    ): String = appendLocalUserMessageWithMeta(
        conversationId = conversationId,
        text = text,
        eventId = eventId,
        requestId = requestId,
        originRef = originRef,
        replyTo = replyTo,
        voiceDelegationItemId = voiceDelegationItemId,
    )

    suspend fun appendAssistantReplyWithMeta(
        conversationId: String,
        text: String,
        eventId: String,
        topicId: String,
        originRef: MessageOriginRef? = null,
        replyTo: MessageReplyTo? = null,
        initialReactions: Map<String, MessageReactionState> = emptyMap(),
        hasProactiveSignal: Boolean = false,
    )

    suspend fun appendTaskResultWithMeta(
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
        originRef: MessageOriginRef? = null,
        replyTo: MessageReplyTo? = null,
        initialReactions: Map<String, MessageReactionState> = emptyMap(),
    )

    suspend fun bindMessageOrigin(
        conversationId: String,
        localMessageId: String,
        originRef: MessageOriginRef,
        replyTo: MessageReplyTo? = null,
        foldedReactions: Map<String, MessageReactionState> = emptyMap(),
    ): Boolean

    suspend fun applyMessageReaction(
        target: MessageOriginRef,
        actor: String,
        emoji: String?,
        seq: Long,
        updatedAtMs: Long,
        sourceLedgerId: String = "",
    ): Boolean

    suspend fun reconcileFoldedReactions(
        conversationId: String,
        foldedByCanonicalKey: Map<String, Map<String, MessageReactionState>>,
    ): Boolean
}

class ConversationStoreCloudDialogueSink(
    private val conversationStore: ConversationStore,
    private val hostRole: GatewayEndpointRole = GatewayEndpointRole.CLOUD,
    private val gatewayId: String? = null,
) : RichCloudDialogueTimelineSink {
    override fun scopedToHost(hostRole: GatewayEndpointRole): CloudDialogueTimelineSink =
        if (this.hostRole == hostRole) this else ConversationStoreCloudDialogueSink(conversationStore, hostRole)

    override fun scopedToGateway(gatewayId: String): RichCloudDialogueTimelineSink =
        ConversationStoreCloudDialogueSink(conversationStore, hostRole, gatewayId)

    private val hostSourceAnnotations: List<UIMessageAnnotation>
        get() = listOf(UIMessageAnnotation.DialogueHostSource(hostRole.dialogueSourceKey))

    private fun deterministicEventMessageId(
        kind: String,
        key: String?,
        originLedgerId: String? = null,
    ): Uuid {
        val eventId = key?.trim()?.takeIf { it.isNotEmpty() } ?: return Uuid.random()
        val ledger = originLedgerId ?: hostRole.defaultOriginLedgerId
        val seed = listOf(gatewayId.orEmpty(), hostRole.dialogueSourceKey, ledger, kind, eventId)
            .joinToString("\u0000")
        return Uuid.parse(UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString())
    }

    override suspend fun appendUserMessage(
        conversationId: String,
        text: String,
        eventId: String?,
    ) = appendUserMessageWithMeta(conversationId, text, eventId)

    override suspend fun appendUserMessageWithMeta(
        conversationId: String,
        text: String,
        eventId: String?,
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        initialReactions: Map<String, MessageReactionState>,
    ) = appendUserMessageWithParts(conversationId, text, eventId, originRef, replyTo, initialReactions, null)

    override suspend fun appendUserMessageWithParts(
        conversationId: String,
        text: String,
        eventId: String?,
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        initialReactions: Map<String, MessageReactionState>,
        parts: List<UIMessagePart>?,
    ) {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        val messageId = deterministicEventMessageId("user", eventId, originRef?.originLedgerId)
        appendUserNode(
            conversationId = uuid,
            text = text,
            messageId = messageId,
            originRef = originRef,
            replyTo = replyTo,
            initialReactions = initialReactions,
            parts = parts,
        )
    }

    override suspend fun appendLocalUserMessage(conversationId: String, text: String, eventId: String?, requestId: String) {
        appendLocalUserMessageWithMeta(conversationId, text, eventId, requestId)
    }

    override suspend fun appendLocalUserMessageWithMeta(
        conversationId: String,
        text: String,
        eventId: String?,
        requestId: String,
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        voiceDelegationItemId: String?,
    ): String = appendLocalUserMessageWithParts(
        conversationId = conversationId,
        text = text,
        eventId = eventId,
        requestId = requestId,
        originRef = originRef,
        replyTo = replyTo,
        voiceDelegationItemId = voiceDelegationItemId,
        parts = null,
    )

    override suspend fun appendLocalUserMessageWithParts(
        conversationId: String,
        text: String,
        eventId: String?,
        requestId: String,
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        voiceDelegationItemId: String?,
        parts: List<UIMessagePart>?,
    ): String {
        val messageId = runCatching { Uuid.parse(requestId) }.getOrElse {
            deterministicEventMessageId("local-user", requestId.ifBlank { eventId }, originRef?.originLedgerId)
        }
        ChatSendTransitionTracker.markSentUserMessage(conversationId, messageId.toString())
        check(
            appendUserNode(
                conversationId = Uuid.parse(conversationId),
                text = text,
                messageId = messageId,
                originRef = originRef,
                voiceDelegationItemId = voiceDelegationItemId,
                replyTo = replyTo,
                parts = parts,
            ),
        ) {
            "The conversation changed before the message could be saved."
        }
        return messageId.toString()
    }

    private suspend fun appendUserNode(
        conversationId: Uuid,
        text: String,
        messageId: Uuid,
        originRef: MessageOriginRef? = null,
        replyTo: MessageReplyTo? = null,
        initialReactions: Map<String, MessageReactionState> = emptyMap(),
        voiceDelegationItemId: String? = null,
        parts: List<UIMessagePart>? = null,
    ): Boolean {
        val effectiveParts = parts?.takeIf { it.isNotEmpty() } ?: listOf(UIMessagePart.Text(text))
        val node = UIMessage(
            id = messageId,
            role = MessageRole.USER,
            parts = effectiveParts,
            annotations = hostSourceAnnotations + listOfNotNull(voiceDelegationItemId?.let { UIMessageAnnotation.VoiceDelegation(it) }),
            originGatewayId = gatewayId,
            originRef = originRef,
            replyTo = replyTo,
            reactions = initialReactions,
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
    ) = appendAssistantReplyWithMeta(conversationId, text, eventId, topicId)

    override suspend fun appendAssistantReplyWithMeta(
        conversationId: String,
        text: String,
        eventId: String,
        topicId: String,
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        initialReactions: Map<String, MessageReactionState>,
        hasProactiveSignal: Boolean,
    ) {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        val messageId = deterministicEventMessageId("assistant", eventId, originRef?.originLedgerId)
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(text)),
            annotations = hostSourceAnnotations,
            originGatewayId = gatewayId,
            originRef = originRef,
            replyTo = replyTo,
            reactions = initialReactions,
            hasProactiveSignal = hasProactiveSignal,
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
    ) = appendTaskResultWithMeta(
        conversationId = conversationId,
        workItemId = workItemId,
        taskTitle = taskTitle,
        outcome = outcome,
        text = text,
        eventId = eventId,
        topicId = topicId,
        sourceRefs = sourceRefs,
        sourcePaths = sourcePaths,
        outcomeUnknown = outcomeUnknown,
    )

    override suspend fun appendTaskResultWithMeta(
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
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        initialReactions: Map<String, MessageReactionState>,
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
        val messageId = deterministicEventMessageId(
            kind = "task-result",
            key = eventId.ifBlank { "$workItemId:$topicId" },
            originLedgerId = originRef?.originLedgerId,
        )
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(formatted)),
            annotations = hostSourceAnnotations,
            originGatewayId = gatewayId,
            originRef = originRef,
            replyTo = replyTo,
            reactions = initialReactions,
        ).toMessageNode()
        if (conversationStore.appendCloudDialogueNode(conversationId = uuid, node = node)) {
            ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        }
    }

    override suspend fun bindMessageOrigin(
        conversationId: String,
        localMessageId: String,
        originRef: MessageOriginRef,
        replyTo: MessageReplyTo?,
        foldedReactions: Map<String, MessageReactionState>,
    ): Boolean {
        val convUuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return false
        val msgUuid = runCatching { Uuid.parse(localMessageId) }.getOrNull() ?: return false
        return conversationStore.bindCloudMessageOrigin(
            conversationId = convUuid,
            localMessageId = msgUuid,
            gatewayId = gatewayId,
            originRef = originRef,
            replyTo = replyTo,
            foldedReactions = foldedReactions,
        )
    }

    override suspend fun applyMessageReaction(
        target: MessageOriginRef,
        actor: String,
        emoji: String?,
        seq: Long,
        updatedAtMs: Long,
        sourceLedgerId: String,
    ): Boolean = conversationStore.applyMessageReaction(
        gatewayId = gatewayId,
        target = target,
        actor = actor,
        emoji = emoji,
        seq = seq,
        updatedAtMs = updatedAtMs,
        sourceLedgerId = sourceLedgerId,
    )

    override suspend fun reconcileFoldedReactions(
        conversationId: String,
        foldedByCanonicalKey: Map<String, Map<String, MessageReactionState>>,
    ): Boolean {
        val convUuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return false
        return conversationStore.reconcileFoldedReactions(convUuid, foldedByCanonicalKey, gatewayId)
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
