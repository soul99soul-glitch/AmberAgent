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
import app.amber.core.service.DialogueNodeAppendResult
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

    suspend fun upsertCrossDeviceCard(conversationId: String, card: UIMessagePart.CrossDeviceCard) = Unit
    suspend fun findCrossDeviceCard(cardId: String): Pair<String, UIMessagePart.CrossDeviceCard>? = null
    fun isConversationGenerating(conversationId: String): Boolean = false
    suspend fun awaitConversationIdle(conversationId: String) = Unit
    suspend fun appendRemoteAssistantReply(
        conversationId: String,
        deterministicKey: String,
        sourceLabel: String,
        text: String,
        attachmentParts: List<UIMessagePart> = emptyList(),
    ): DialogueNodeAppendResult = DialogueNodeAppendResult.Rejected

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
        voiceCallId: String? = null,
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

    suspend fun appendAssistantReplyWithParts(
        conversationId: String,
        text: String,
        eventId: String,
        topicId: String,
        originRef: MessageOriginRef? = null,
        replyTo: MessageReplyTo? = null,
        initialReactions: Map<String, MessageReactionState> = emptyMap(),
        hasProactiveSignal: Boolean = false,
        attachmentParts: List<UIMessagePart> = emptyList(),
        voiceCallId: String? = null,
    ) = appendAssistantReplyWithMeta(
        conversationId = conversationId,
        text = text,
        eventId = eventId,
        topicId = topicId,
        originRef = originRef,
        replyTo = replyTo,
        initialReactions = initialReactions,
        hasProactiveSignal = hasProactiveSignal,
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

    suspend fun appendTaskResultWithParts(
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
        attachmentParts: List<UIMessagePart> = emptyList(),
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
        originRef = originRef,
        replyTo = replyTo,
        initialReactions = initialReactions,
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
    internal val ledger get() = conversationStore.collab

    internal fun reportUnsupported(conversation: String, error: UnsupportedDelivery) {
        if (error.first) conversationStore.addError(error, Uuid.parseOrNull(conversation), "协作消息")
    }

    override fun scopedToHost(hostRole: GatewayEndpointRole): CloudDialogueTimelineSink =
        if (this.hostRole == hostRole) this else ConversationStoreCloudDialogueSink(conversationStore, hostRole)

    override fun scopedToGateway(gatewayId: String): RichCloudDialogueTimelineSink =
        ConversationStoreCloudDialogueSink(conversationStore, hostRole, gatewayId)

    override suspend fun upsertCrossDeviceCard(conversationId: String, card: UIMessagePart.CrossDeviceCard) {
        val localId = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        if (conversationStore.existsConversation(localId)) {
            conversationStore.upsertCrossDeviceCard(localId, card, hostSource = hostRole.dialogueSourceKey)
        }
    }

    override suspend fun findCrossDeviceCard(cardId: String): Pair<String, UIMessagePart.CrossDeviceCard>? =
        conversationStore.findCrossDeviceCard(cardId)?.let { (id, card) -> id.toString() to card }

    override fun isConversationGenerating(conversationId: String): Boolean {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return false
        return conversationStore.sessionOrNull(uuid)?.isGenerating == true
    }

    override suspend fun awaitConversationIdle(conversationId: String) {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        while (true) {
            val job = conversationStore.sessionOrNull(uuid)?.getJob()?.takeIf { it.isActive } ?: break
            job.join()
        }
    }

    override suspend fun appendRemoteAssistantReply(
        conversationId: String,
        deterministicKey: String,
        sourceLabel: String,
        text: String,
        attachmentParts: List<UIMessagePart>,
    ): DialogueNodeAppendResult = appendDelivery(conversationId, deterministicKey, sourceLabel, text, attachmentParts)

    internal suspend fun appendDelivery(
        conversationId: String, deterministicKey: String, sourceLabel: String, text: String,
        attachmentParts: List<UIMessagePart>, target: CollabTarget? = null, event: CollabEnvelope? = null,
        card: UIMessagePart.CrossDeviceCard? = null, isCurrent: () -> Boolean = { true },
    ): DialogueNodeAppendResult {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return DialogueNodeAppendResult.Rejected
        if (target == null && !conversationStore.existsConversation(uuid)) return DialogueNodeAppendResult.Rejected
        val body = text.trim()
        val parts = buildList {
            if (body.isNotEmpty()) add(UIMessagePart.Text(body))
            addAll(attachmentParts)
        }
        if (parts.isEmpty() && event?.deliveryMode != "silent") return DialogueNodeAppendResult.Rejected
        val messageId = deterministicEventMessageId("remote-assistant", deterministicKey)
        val normalizedSource = sourceLabel.trim().ifEmpty { hostRole.dialogueSourceKey }
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = parts,
            annotations = listOf(UIMessageAnnotation.DialogueHostSource(normalizedSource)),
            originGatewayId = gatewayId,
        ).toMessageNode()
        val outcome = if (target != null && event != null)
            conversationStore.projectDelivery(target, event, node, card, isCurrent)
        else conversationStore.appendDialogueNode(conversationId = uuid, node = node)
        if (outcome == DialogueNodeAppendResult.Inserted) {
            ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        }
        return outcome
    }

    private val hostSourceAnnotations: List<UIMessageAnnotation>
        get() = listOf(UIMessageAnnotation.DialogueHostSource(hostRole.dialogueSourceKey))

    internal fun deterministicEventMessageId(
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
        voiceCallId: String?,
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
                voiceCallId = voiceCallId,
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
        voiceCallId: String? = null,
        parts: List<UIMessagePart>? = null,
    ): Boolean {
        val effectiveParts = parts?.takeIf { it.isNotEmpty() } ?: listOf(UIMessagePart.Text(text))
        val node = UIMessage(
            id = messageId,
            role = MessageRole.USER,
            parts = effectiveParts,
            annotations = hostSourceAnnotations + listOfNotNull(
                voiceDelegationItemId?.let { UIMessageAnnotation.VoiceDelegation(it) },
                voiceCallId?.let { UIMessageAnnotation.VoiceCallTranscript(it) },
            ),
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
    ) = appendAssistantReplyWithParts(
        conversationId = conversationId,
        text = text,
        eventId = eventId,
        topicId = topicId,
        originRef = originRef,
        replyTo = replyTo,
        initialReactions = initialReactions,
        hasProactiveSignal = hasProactiveSignal,
        attachmentParts = emptyList(),
    )

    override suspend fun appendAssistantReplyWithParts(
        conversationId: String,
        text: String,
        eventId: String,
        topicId: String,
        originRef: MessageOriginRef?,
        replyTo: MessageReplyTo?,
        initialReactions: Map<String, MessageReactionState>,
        hasProactiveSignal: Boolean,
        attachmentParts: List<UIMessagePart>,
        voiceCallId: String?,
    ) {
        val uuid = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: return
        val messageId = deterministicEventMessageId("assistant", eventId, originRef?.originLedgerId)
        val parts = buildList {
            if (text.isNotBlank()) add(UIMessagePart.Text(text))
            addAll(attachmentParts)
        }.ifEmpty { listOf(UIMessagePart.Text(text)) }
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = parts,
            annotations = hostSourceAnnotations + listOfNotNull(voiceCallId?.let { UIMessageAnnotation.VoiceCallTranscript(it) }),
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
    ) = appendTaskResultWithParts(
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
        originRef = originRef,
        replyTo = replyTo,
        initialReactions = initialReactions,
        attachmentParts = emptyList(),
    )

    override suspend fun appendTaskResultWithParts(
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
        attachmentParts: List<UIMessagePart>,
    ) {
        writeTaskResult(conversationId, workItemId, text, eventId, topicId, outcomeUnknown, originRef,
            replyTo, initialReactions, attachmentParts)
    }

    internal suspend fun projectTaskResult(
        device: String, conversation: String, work: String, wire: CloudDialogueEvent, text: String,
        ref: MessageOriginRef?, reply: MessageReplyTo?, reactions: Map<String, MessageReactionState>,
        attachments: List<UIMessagePart>, current: () -> Boolean,
    ): Boolean {
        val realm = if (hostRole == GatewayEndpointRole.CLOUD) "cloud" else "gateway:$gatewayId"
        val peer = hostRole.dialogueSourceKey
        val alias = ledger.dao.alias(realm, "work_item_id", work)
        // A delegated branch cannot also publish through the native dialogue feed.
        if (alias != null && (alias.conflict_flag || alias.task_id != work)) return false
        val origin = wire.origin ?: CollabOrigin(device, conversation, wire.causedByInputId,
            originLedgerId = ref?.originLedgerId)
        if (work.isBlank() || wire.taskId != null && wire.taskId != work ||
            wire.aliases?.workItemId?.let { it != work } == true ||
            origin.originLedgerId != null && origin.originLedgerId != ref?.originLedgerId) return false
        val event = CollabEnvelope(work, wire.eventId ?: wire.id, origin, wire.executor ?: peer,
            CollabAliases(workItemId = work), wire.realm ?: realm, wire.revision ?: 0, wire.resultVersion ?: 1,
            wire.owner ?: device, wire.scope ?: "collaboration", wire.messageKind ?: "raw_result",
            wire.deliveryMode ?: "raw", wire.deliveryId, wire.claimEpoch ?: 0, state = wire.state,
            resultRef = "dialogue:${wire.id}", requiredVersion = wire.requiredVersion, phase = wire.outcome.resultPhase(),
            branch = CenterBranch(workItemId = work, result = kotlinx.serialization.json.buildJsonObject {
                put("text", kotlinx.serialization.json.JsonPrimitive(text))
            }, attachmentRefs = wire.attachments.orEmpty().mapNotNull { it.relayId ?: it.filename }))
        val target = CollabTarget(realm, device, peer, conversation)
        return writeTaskResult(conversation, work, text, wire.id, wire.topicId, wire.outcomeUnknown,
            ref, reply, reactions, attachments, target, event, current)
    }

    private suspend fun writeTaskResult(
        conversationId: String, workItemId: String, text: String, eventId: String, topicId: String,
        outcomeUnknown: Boolean, originRef: MessageOriginRef?, replyTo: MessageReplyTo?,
        initialReactions: Map<String, MessageReactionState>, attachmentParts: List<UIMessagePart>,
        target: CollabTarget? = null, event: CollabEnvelope? = null, current: () -> Boolean = { true },
    ): Boolean {
        val uuid = Uuid.parseOrNull(conversationId) ?: return false
        val detail = text.trim().ifBlank {
            if (outcomeUnknown) "暂时无法确认执行结果，可在任务页查看。"
            else "对方设备没有返回更多详情。"
        }
        val messageId = deterministicEventMessageId(
            kind = "task-result",
            key = eventId.ifBlank { "$workItemId:$topicId" },
            originLedgerId = originRef?.originLedgerId,
        )
        // Spec §5.2 & user decision #3: remote results written in human prose land directly as
        // a normal attributed assistant message (e.g. "Amber·Mac" / "Amber·云端") with attachments,
        // without wrapping in a heavy result card.
        val parts = buildList {
            add(UIMessagePart.Text(detail))
            addAll(attachmentParts)
        }
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = parts,
            annotations = hostSourceAnnotations,
            originGatewayId = gatewayId,
            originRef = originRef,
            replyTo = replyTo,
            reactions = initialReactions,
        ).toMessageNode()
        val inserted = if (target != null && event != null) {
            conversationStore.projectDelivery(target, event, node, isCurrent = current) == DialogueNodeAppendResult.Inserted
        } else conversationStore.appendCloudDialogueNode(conversationId = uuid, node = node)
        if (inserted) ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        return inserted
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

internal fun crossDeviceAttachmentPayload(attachmentParts: List<UIMessagePart>) =
    kotlinx.serialization.json.buildJsonArray {
        attachmentParts.forEach { part ->
            when (part) {
                is UIMessagePart.Image -> add(
                    kotlinx.serialization.json.buildJsonObject {
                        put("mimeType", kotlinx.serialization.json.JsonPrimitive("image/jpeg"))
                        put("localPath", kotlinx.serialization.json.JsonPrimitive(part.url))
                        put("name", kotlinx.serialization.json.JsonPrimitive("image.jpg"))
                    },
                )
                is UIMessagePart.Document -> add(
                    kotlinx.serialization.json.buildJsonObject {
                        put("mimeType", kotlinx.serialization.json.JsonPrimitive(part.mime))
                        put("localPath", kotlinx.serialization.json.JsonPrimitive(part.url))
                        put("name", kotlinx.serialization.json.JsonPrimitive(part.fileName))
                    },
                )
                is UIMessagePart.Video -> add(
                    kotlinx.serialization.json.buildJsonObject {
                        put("mimeType", kotlinx.serialization.json.JsonPrimitive(part.mime))
                        put("localPath", kotlinx.serialization.json.JsonPrimitive(part.url))
                        put("name", kotlinx.serialization.json.JsonPrimitive("video.mp4"))
                    },
                )
                is UIMessagePart.Audio -> add(
                    kotlinx.serialization.json.buildJsonObject {
                        put("mimeType", kotlinx.serialization.json.JsonPrimitive(part.mime))
                        put("localPath", kotlinx.serialization.json.JsonPrimitive(part.url))
                        put("name", kotlinx.serialization.json.JsonPrimitive(part.fileName.ifBlank { "audio.m4a" }))
                    },
                )
                else -> Unit
            }
        }
    }
