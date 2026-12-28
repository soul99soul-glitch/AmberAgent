package app.amber.feature.chat.impl

import app.amber.core.agent.runtime.Agent
import app.amber.core.agent.runtime.AgentDescriptor
import app.amber.core.agent.runtime.AgentHandler
import app.amber.feature.chat.api.ChatEventPayload
import app.amber.feature.chat.api.ChatTurnArtifact
import app.amber.feature.chat.api.ChatTurnDescriptor
import app.amber.feature.chat.api.ChatTurnInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.last
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.isEphemeralInterjectionMessage
import app.amber.core.ai.GenerationChunk
import app.amber.core.ai.GenerationRunSession
import app.amber.core.ai.toGenerationSettings
import app.amber.core.ai.GenerationTerminal
import app.amber.core.ai.RunKernel
import app.amber.core.utils.ChatSendTransitionTracker
import app.amber.core.utils.withUnapprovedCredentialsWithheld
import app.amber.core.service.ConversationAccess
import app.amber.core.context.isLocalChatSource
import app.amber.core.model.toMessageNode
import java.time.Instant
import kotlin.uuid.Uuid
import app.amber.core.settings.Settings
import app.amber.core.settings.findModelById
import app.amber.core.model.Conversation

class ChatTurnAgent(
    private val kernel: RunKernel,
    private val sessionResolver: ChatSessionResolver,
    private val conversationAccess: ConversationAccess,
) : Agent<ChatTurnInput, ChatTurnArtifact> {

    override val descriptor: AgentDescriptor = ChatTurnDescriptor.value

    override val handler = AgentHandler<ChatTurnInput, ChatTurnArtifact> { input, scope ->
        val runId = scope.runId.value

        var lastMessages: List<UIMessage> = emptyList()
        var failure: Throwable? = null
        var reportedRunStatus: app.amber.core.agent.runtime.RunStatus? = null
        var hooks: ChatRunHooks? = null
        val checkpointCoalescer = StreamCheckpointCoalescer(
            minIntervalMs = StreamCheckpointCoalescer.DEFAULT_MIN_INTERVAL_MS,
            charThreshold = StreamCheckpointCoalescer.DEFAULT_CHAR_THRESHOLD,
            minCharDeltaIntervalMs = StreamCheckpointCoalescer.DEFAULT_CHAR_DELTA_MIN_INTERVAL_MS,
        )
        var lastCheckpointToolStates: List<app.amber.feature.chat.api.ToolStateSnapshot> = emptyList()
        val conversationUuid = Uuid.parse(input.conversationId.value)
        val preExistingAssistantIds = conversationAccess
            .getConversationFlow(conversationUuid)
            .value
            .messageNodes
            .asSequence()
            .map { it.currentMessage }
            .filter { it.role == app.amber.ai.core.MessageRole.ASSISTANT }
            .mapTo(HashSet()) { it.id }
        val markedLiveAssistantIds = HashSet<Uuid>()

        try {
            val session = sessionResolver.resolve(input, runId, events = scope.events)
            hooks = session.hooks
            val internalTurn = session.crossDeviceRoundtrip || session.transientInternalUserPrompt != null ||
                session.messages.lastOrNull { it.role == app.amber.ai.core.MessageRole.USER }?.isLocalChatSource() == false

            if (input.transientInternalUserPrompt == null) {
                scope.events.commit(
                    ChatEventPayload.UserMessageAccepted(
                        messageNodeId = input.messageNodeId,
                        messageId = input.userMessageText.hashCode().toString(),
                    )
                )
            }

            // Durable path: arm the run (terminal store row + resume
            // bookkeeping) before the loop's first write-ahead ledger
            // prepare. Inside the try: a failing hook must still settle the
            // run via onRunFinished instead of leaking a RUNNING row.
            hooks?.onRunStarted?.invoke(runId)

            kernel.run(
                GenerationRunSession(
                    settings = session.settings.toGenerationSettings(session.model, session.specialistBotPrompt, voiceConversation = session.voiceConversation),
                    model = session.model,
                    messages = session.messages,
                    localVoiceRound = session.localVoiceRound,
                    backgroundContinuation = hooks?.backgroundContinuation?.takeIf { session.mayContinueInCloud },
                    inputTransformers = session.inputTransformers,
                    outputTransformers = session.outputTransformers,
                    memories = session.memories,
                    tools = session.tools,
                    maxSteps = session.maxSteps,
                    processingStatus = hooks?.processingStatus ?: MutableStateFlow(null),
                    autoApproveTools = session.autoApproveTools,
                    autoApproveHighRiskTools = session.autoApproveHighRiskTools,
                    smartRiskReviewEnabled = session.smartRiskReviewEnabled,
                    autoApprovedToolNames = hooks?.autoApprovedToolNames ?: session.autoApprovedToolNames,
                    invocationContext = session.invocationContext,
                    conversation = session.conversation,
                    // Step 6: the run's sandbox policy — enforced at the
                    // dispatcher boundary on every execution, independent of
                    // approval. v1 chat turns stay permissive; narrowing
                    // arrives via sub-agent payloads.
                    executionPolicy = session.executionPolicy,
                    consumeSteerMessages = hooks?.takeUnless { session.crossDeviceRoundtrip }?.consumeSteerMessages
                        ?: { emptyList() },
                    interjectionController = hooks?.takeUnless { session.crossDeviceRoundtrip }?.interjectionController,
                    // The durable path owns ledger and stored-response state.
                    // With it disabled, roundtrips carry the kernel outcome in their artifact.
                    runId = runId.takeIf { hooks?.durable == true },
                    screenRunId = hooks?.screenOwnerId ?: runId,
                    onTerminal = when {
                        hooks?.durable == true -> hooks.let { h -> { terminal -> h.onTerminal(runId, terminal) } }
                        session.crossDeviceRoundtrip -> { terminal ->
                            val state = app.amber.feature.runtime.terminalForFlowEnd(null, terminal).first
                            reportedRunStatus = app.amber.core.agent.runtime.RunStatus.valueOf(state.name)
                        }
                        else -> null
                    },
                    // Tool lifecycle events stay gated by the kernel's
                    // durable-path check; passing the writer unconditionally
                    // keeps the non-durable loop exactly as before.
                    toolLifecycleEvents = scope.events,
                    responsesResume = hooks?.takeIf { it.durable }?.responsesResumeFor?.invoke(runId),
                    transientInternalUserPrompt = session.transientInternalUserPrompt,
                    extraSystemPrompt = session.extraSystemPrompt,
                    projectQuoteIds = session.projectQuoteIds,
                    useConversationContinuity = !session.crossDeviceRoundtrip,
                ),
            ).collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        val (preparedMessages, effectiveRetractedIds) = hooks?.prepareStreamedChunk?.invoke(
                            chunk.messages,
                            preExistingAssistantIds,
                            chunk.retractedMessageIds,
                        ) ?: (chunk.messages to chunk.retractedMessageIds)
                        val quoted = session.attachQuote?.invoke(preparedMessages, preExistingAssistantIds) ?: preparedMessages
                        // Mark before the first checkpoint. Never relabel previous replies in the same conversation.
                        val effectiveMessages = if (!internalTurn) quoted else quoted.map { message ->
                            if (message.role == app.amber.ai.core.MessageRole.ASSISTANT && message.id !in preExistingAssistantIds)
                                message.copy(scope = "collaboration", messageKind = "raw_result")
                            else message
                        }
                        val screenRunId = hooks?.backgroundScreenId?.invoke()
                        val streamingTailId = effectiveMessages.lastOrNull()?.id?.takeIf { tailId ->
                            chunk.update.streamingTailMessageId != null &&
                                screenRunId == null && effectiveRetractedIds.isEmpty() &&
                                lastMessages.size == effectiveMessages.size &&
                                lastMessages.lastOrNull()?.id == tailId &&
                                (0 until effectiveMessages.lastIndex).all { lastMessages[it] === effectiveMessages[it] }
                        }
                        lastMessages = effectiveMessages
                        val arrivals = if (streamingTailId == null) effectiveMessages else effectiveMessages.takeLast(1)
                        arrivals.forEach { msg ->
                            if (msg.role == app.amber.ai.core.MessageRole.ASSISTANT &&
                                msg.id !in preExistingAssistantIds &&
                                markedLiveAssistantIds.add(msg.id)
                            ) {
                                ChatSendTransitionTracker.markLiveAssistantArrival(msg.id.toString())
                            }
                        }
                        val anchorNodeUuid = runCatching { Uuid.parse(input.messageNodeId.value) }.getOrNull()
                        conversationAccess.updateConversationState(conversationUuid) { current ->
                            mergeMessages(
                                conversation = current,
                                generatedMessages = effectiveMessages,
                                sourceStartIndex = input.messageRangeStart,
                                anchorNodeId = anchorNodeUuid,
                                retractedMessageIds = effectiveRetractedIds,
                                screenRunId = screenRunId,
                                streamingTailMessageId = streamingTailId,
                            )
                        }
                        hooks?.onStreamingMessages?.invoke(runId, effectiveMessages)

                        val lastMsg = lastMessages.lastOrNull()
                        if (lastMsg != null) {
                            scope.events.emit(
                                ChatEventPayload.AssistantTextDelta(
                                    messageId = lastMsg.id.toString(),
                                    delta = "",
                                )
                            )
                        }

                        // Durable, coalesced (1s / 512 chars) stream checkpoint
                        // so a process death mid-stream is recoverable.
                        val tail = lastMessages.lastOrNull {
                            it.role == app.amber.ai.core.MessageRole.ASSISTANT
                        }
                        if (tail != null) {
                            val charCount = tail.streamContentLength()
                            val nowMs = System.currentTimeMillis()
                            val messageId = tail.id.toString()
                            val hasToolParts = tail.parts.any { it is app.amber.ai.ui.UIMessagePart.Tool }
                            val currentToolStates = if (hasToolParts) tail.toolStateSnapshots() else emptyList()
                            val toolStatesChanged = currentToolStates != lastCheckpointToolStates
                            lateinit var partsHash: String
                            val due = checkpointCoalescer.offer(
                                nowMs = nowMs,
                                messageId = messageId,
                                charCount = charCount,
                                forceEmit = toolStatesChanged,
                            ) { tail.streamPartsHash().also { partsHash = it } }
                            if (due) {
                                lastCheckpointToolStates = currentToolStates
                                scope.events.commit(
                                    ChatEventPayload.StreamCheckpoint(
                                        conversationId = input.conversationId.value,
                                        messageId = messageId,
                                        partsHash = partsHash,
                                        toolStates = currentToolStates,
                                        charCount = charCount,
                                    )
                                )
                            }
                        }
                    }
                }
            }
            val screenId = hooks?.backgroundScreenId?.invoke()
            val result = lastMessages.lastOrNull()
            if (screenId != null && result?.role == app.amber.ai.core.MessageRole.ASSISTANT) {
                ChatSendTransitionTracker.markLiveAssistantArrival(result.id.toString())
                conversationAccess.updateConversationState(conversationUuid) { current ->
                    current.copy(messageNodes = current.messageNodes.map { node ->
                        val message = node.currentMessage
                        if (message.id != result.id || message.virtualScreenRunId != screenId) node
                        else node.copy(messages = node.messages.map {
                            if (it.id == result.id) it.copy(virtualScreenResult = true) else it
                        })
                    })
                }
            }
        } catch (e: Exception) {
            failure = e
            scope.events.commitError(e, recoverable = false)
            throw e
        } finally {
            // A successful flow cannot become COMPLETED when its durable
            // finalization failed. Preserve an earlier provider/cancel error
            // as the primary cause while retaining any cleanup failure.
            if (hooks != null) {
                try {
                    hooks.onRunFinished(runId, failure)
                } catch (cleanupFailure: Throwable) {
                    val originalFailure = failure
                    if (originalFailure == null) throw cleanupFailure
                    if (cleanupFailure !== originalFailure) originalFailure.addSuppressed(cleanupFailure)
                }
            }
        }

        val assistantMsg = lastMessages.lastOrNull()
        val msgId = assistantMsg?.id?.toString() ?: "unknown"

        scope.events.commit(
            ChatEventPayload.AssistantMessageFinalized(
                messageNodeId = input.messageNodeId,
                messageId = msgId,
                inputTokens = assistantMsg?.usage?.promptTokens ?: 0,
                outputTokens = assistantMsg?.usage?.completionTokens ?: 0,
                regenerateOf = input.regenerateOf,
            )
        )

        ChatTurnArtifact(
            assistantMessageId = msgId,
            producedInNode = input.messageNodeId,
            inputTokens = assistantMsg?.usage?.promptTokens ?: 0,
            outputTokens = assistantMsg?.usage?.completionTokens ?: 0,
            toolCallsCount = lastMessages.sumOf { msg -> msg.parts.count { it is app.amber.ai.ui.UIMessagePart.Tool } },
            reportedRunStatus = reportedRunStatus,
        )
    }
}

/**
 * Merge generated UIMessages into the conversation. Existing nodes are
 * updated by matching message id; new messages are appended as new nodes.
 * Mirrors ChatService.mergeGeneratedMessagesIntoWindow's no-startIndex branch.
 */
private fun mergeMessages(
    conversation: Conversation,
    generatedMessages: List<UIMessage>,
    sourceStartIndex: Int? = null,
    anchorNodeId: Uuid? = null,
    retractedMessageIds: Set<Uuid> = emptySet(),
    screenRunId: String? = null,
    streamingTailMessageId: Uuid? = null,
): Conversation {
    if (generatedMessages.isEmpty() && retractedMessageIds.isEmpty()) return conversation
    // For a stable streaming prefix, replace the existing tail node with a shallow list copy.
    if (streamingTailMessageId != null && retractedMessageIds.isEmpty()) {
        tryMergeStreamingTailInPlace(
            conversation = conversation,
            generatedMessages = generatedMessages,
            sourceStartIndex = sourceStartIndex,
            streamingTailMessageId = streamingTailMessageId,
        )?.let { return it }
    }
    // Storage boundary: a credential that is still awaiting approval must not
    // land in the conversation — that persisted copy is what the mid-approval
    // checkpoint writes and what a restart resumes from. The live in-memory
    // tail keeps the value so the approval card still works; only the stored
    // copy is stripped, and a withheld call reports
    // CREDENTIAL_WITHHELD_ON_RESUME if it is ever resumed from storage.
    return mergeMessagesIntoConversation(
        conversation = conversation,
        generatedMessages = generatedMessages.withUnapprovedCredentialsWithheld(),
        sourceStartIndex = sourceStartIndex,
        anchorNodeId = anchorNodeId,
        retractedMessageIds = retractedMessageIds,
        screenRunId = screenRunId,
    )
}

private fun tryMergeStreamingTailInPlace(
    conversation: Conversation,
    generatedMessages: List<UIMessage>,
    sourceStartIndex: Int?,
    streamingTailMessageId: Uuid,
): Conversation? {
    val tail = generatedMessages.lastOrNull()?.takeIf { it.id == streamingTailMessageId } ?: return null
    val tailGeneratedIndex = generatedMessages.lastIndex
    val nodes = conversation.messageNodes
    val targetNodeIndex = if (sourceStartIndex != null) {
        val idx = sourceStartIndex + tailGeneratedIndex
        if (idx in nodes.indices && nodes[idx].currentMessage.id == streamingTailMessageId) idx else -1
    } else {
        val lastIdx = nodes.lastIndex
        if (lastIdx >= 0 && nodes[lastIdx].currentMessage.id == streamingTailMessageId) lastIdx else -1
    }
    if (targetNodeIndex < 0) return null

    val existingNode = nodes[targetNodeIndex]
    val selected = existingNode.currentMessage
    val sanitizedTail = listOf(tail).withUnapprovedCredentialsWithheld().first()
    val replacement = if (sanitizedTail.reactions != selected.reactions) {
        sanitizedTail.copy(reactions = selected.reactions)
    } else {
        sanitizedTail
    }
    if (replacement === selected || replacement == selected) {
        return conversation
    }
    val updatedNodeMessages = existingNode.messages.toMutableList()
    updatedNodeMessages[existingNode.selectIndex] = replacement
    val updatedNodes = nodes.toMutableList()
    updatedNodes[targetNodeIndex] = existingNode.copy(messages = updatedNodeMessages)
    return conversation.copy(
        messageNodes = updatedNodes,
        updateAt = Instant.now(),
    )
}

private fun mergeMessagesIntoConversation(
    conversation: Conversation,
    generatedMessages: List<UIMessage>,
    sourceStartIndex: Int? = null,
    anchorNodeId: Uuid? = null,
    retractedMessageIds: Set<Uuid> = emptySet(),
    screenRunId: String? = null,
): Conversation {
    val baseConversation = if (retractedMessageIds.isEmpty()) {
        conversation
    } else {
        val filtered = conversation.messageNodes.filterNot { node ->
            node.currentMessage.id in retractedMessageIds
        }
        if (filtered.size == conversation.messageNodes.size) {
            conversation
        } else {
            conversation.copy(
                messageNodes = filtered,
                updateAt = Instant.now(),
            )
        }
    }
    if (generatedMessages.isEmpty()) return baseConversation
    if (sourceStartIndex != null) {
        val updatedNodes = baseConversation.messageNodes.toMutableList()
        var changed = baseConversation !== conversation
        generatedMessages.forEachIndexed { offset, message ->
            val nodeIndex = sourceStartIndex + offset
            val existingNode = updatedNodes.getOrNull(nodeIndex)
            if (existingNode == null) {
                updatedNodes.add(message.toMessageNode())
                changed = true
                return@forEachIndexed
            }

            val existingMessageIndex = existingNode.messages.indexOfFirst { it.id == message.id }
            val existingMessage = if (existingMessageIndex >= 0) existingNode.messages[existingMessageIndex] else null
            val mergedMessage = if (existingMessage != null && existingMessage.reactions != message.reactions) {
                message.copy(reactions = existingMessage.reactions)
            } else {
                message
            }
            if (
                existingMessageIndex >= 0 &&
                existingMessage === mergedMessage &&
                existingNode.selectIndex == existingMessageIndex
            ) {
                return@forEachIndexed
            }

            val nextMessages = existingNode.messages.toMutableList()
            val nextSelectIndex = if (existingMessageIndex >= 0) {
                nextMessages[existingMessageIndex] = mergedMessage
                existingMessageIndex
            } else {
                nextMessages.add(mergedMessage)
                nextMessages.lastIndex
            }
            val nextNode = existingNode.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
            if (nextNode != existingNode) {
                updatedNodes[nodeIndex] = nextNode
                changed = true
            }
        }
        return if (changed) {
            baseConversation.copy(
                messageNodes = updatedNodes,
                updateAt = Instant.now(),
            )
        } else {
            baseConversation
        }
    }

    val initialAnchorIndex = anchorNodeId?.let { id ->
        baseConversation.messageNodes.indexOfFirst { it.id == id }
    } ?: -1
    val anchorMsgId = if (initialAnchorIndex >= 0) {
        baseConversation.messageNodes[initialAnchorIndex].currentMessage.id
    } else {
        null
    }
    val anchorInGenerated = if (anchorMsgId != null) {
        generatedMessages.indexOfFirst { it.id == anchorMsgId }
    } else {
        -1
    }
    val owned = if (anchorInGenerated >= 0) {
        generatedMessages.subList(anchorInGenerated, generatedMessages.size)
    } else {
        generatedMessages
    }

    val ownedGeneratedMessages = if (screenRunId == null || anchorInGenerated < 0) owned else owned.map {
        if (it.role == app.amber.ai.core.MessageRole.ASSISTANT) it.copy(virtualScreenRunId = screenRunId) else it
    }
    val generatedById = ownedGeneratedMessages.associateBy { it.id }
    var changed = baseConversation !== conversation
    val updatedNodes = baseConversation.messageNodes.map { node ->
        val selected = node.currentMessage
        val rawReplacement = generatedById[selected.id] ?: return@map node
        val replacement = if (rawReplacement.reactions != selected.reactions) {
            rawReplacement.copy(reactions = selected.reactions)
        } else {
            rawReplacement
        }
        if (replacement === selected || replacement == selected) {
            node
        } else {
            changed = true
            node.copy(
                messages = node.messages.map { msg ->
                    if (msg.id == selected.id) replacement else msg
                },
            )
        }
    }
    val existingIds = updatedNodes.mapTo(mutableSetOf()) { it.currentMessage.id }
    val appendedNodes = ownedGeneratedMessages
        .filterNot { it.id in existingIds }
        .map { msg ->
            changed = true
            app.amber.core.model.MessageNode(messages = listOf(msg))
        }
    if (!changed) return baseConversation
    val anchorIndex = anchorNodeId?.let { id ->
        updatedNodes.indexOfFirst { it.id == id }
    } ?: -1
    val mergedNodes = if (anchorIndex >= 0 && appendedNodes.isNotEmpty()) {
        val taskOwnedIds = ownedGeneratedMessages.mapTo(hashSetOf()) { it.id }
        var insertAfterIndex = anchorIndex
        for (idx in (anchorIndex + 1) until updatedNodes.size) {
            val currentMsg = updatedNodes[idx].currentMessage
            if (currentMsg.id in taskOwnedIds) {
                insertAfterIndex = idx
            }
        }
        // If the task absorbed a live steer user message that was immediately followed
        // by an ephemeral steer acknowledgement bubble, place the replanned answer
        // directly after that acknowledgement so timeline chronology stays natural.
        while (insertAfterIndex + 1 < updatedNodes.size) {
            val nextMsg = updatedNodes[insertAfterIndex + 1].currentMessage
            val isSteerAck = nextMsg.isEphemeralInterjectionMessage &&
                nextMsg.annotations.any {
                    it is UIMessageAnnotation.LiveInterjection && it.kind == "steer_ack"
                }
            if (isSteerAck) {
                insertAfterIndex++
            } else {
                break
            }
        }
        updatedNodes.toMutableList().apply {
            addAll(insertAfterIndex + 1, appendedNodes)
        }
    } else {
        updatedNodes + appendedNodes
    }
    return baseConversation.copy(
        messageNodes = mergedNodes,
        updateAt = Instant.now(),
    )
}

interface ChatSessionResolver {
    /**
     * [events] is the run scope's event writer: the session's recipe context
     * uses it so nested recipe steps emit their tool lifecycle events into the
     * same run stream (Step 3). Null keeps nested steps ledger-only.
     */
    suspend fun resolve(
        input: ChatTurnInput,
        runId: String,
        events: app.amber.core.agent.runtime.AgentEventWriter? = null,
    ): ChatSession
}

/**
 * Durable-runtime hooks for a kernel-dispatched chat turn, wired by the
 * session resolver from ChatService's existing machinery. A null hooks
 * bundle keeps the bare loop (non-durable, no steer) — the same shape
 * SubAgent/DeepRead-style consumers use.
 *
 * All callbacks receive the kernel runId (= the runner-assigned id), so the
 * terminal store, the tool-effect ledger and the runtime event log all key
 * the same run.
 */
class ChatRunHooks(
    val backgroundContinuation: app.amber.core.ai.BackgroundContinuation? = null,
    /**
     * True when the durable runtime flags are on for this turn: the runId,
     * the in-loop terminal signal and the responses-resume gate are
     * forwarded into the generation loop, and the hooks perform durable
     * writes. False keeps the generation loop bare (legacy semantics) while
     * the lifecycle orchestration (notifications, keep-alive, generation
     * task, title/suggestion/memory) still runs.
     */
    val durable: Boolean = false,
    /** Live processing-status text for the UI while the run is active. */
    val processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    /** Tool names the user approved for the rest of this run ("don't ask again"). */
    val autoApprovedToolNames: Set<String> = emptySet(),
    /** Steer drain: queued mid-run user messages, consumed between steps. */
    val consumeSteerMessages: suspend () -> List<UIMessage> = { emptyList() },
    /** Live interjection controller for thinking preemption, tool-batch safe abort and phase reporting. */
    val interjectionController: app.amber.core.ai.RunInterjectionController? = null,
    /** Arm the run before the loop's first write-ahead ledger prepare. */
    val onRunStarted: suspend (runId: String) -> Unit = {},
    val screenOwnerId: String? = null,
    val backgroundScreenId: () -> String? = { null },
    /** In-loop terminal signal (approval pause / step limit) to persist. */
    val onTerminal: suspend (runId: String, terminal: GenerationTerminal) -> Unit = { _, _ -> },
    /** Optional per-chunk transform (e.g. R3 immediate-ack merge, retraction mapping, and cancellation). */
    val prepareStreamedChunk: (
        messages: List<UIMessage>,
        preExistingAssistantIds: Set<Uuid>,
        retractedMessageIds: Set<Uuid>,
    ) -> Pair<List<UIMessage>, Set<Uuid>> = { messages, _, retracted -> messages to retracted },
    /** Streaming message updates, forwarded to the live-status notification. */
    val onStreamingMessages: suspend (runId: String, messages: List<UIMessage>) -> Unit = { _, _ -> },
    /**
     * Settle the run after the generation flow ends — terminal-store finish,
     * ledger reconcile, subagent cascade cancel, plus the per-turn
     * orchestration (notifications, keep-alive, generation task, and the
     * success side-effects: title / suggestions / memory extraction).
     * Implementations must do their durable writes under NonCancellable: on
     * cancellation this runs inside the cancelled handler coroutine.
     */
    val onRunFinished: suspend (runId: String, cause: Throwable?) -> Unit = { _, _ -> },
    /** Server-side stored-response resume gate for this run, if enabled. */
    val responsesResumeFor: suspend (runId: String) -> app.amber.ai.provider.ResponsesResumeRequest? = { null },
)

data class ChatSession(
    val settings: Settings,
    val model: app.amber.ai.provider.Model,
    val messages: List<UIMessage>,
    val inputTransformers: List<app.amber.core.ai.transformers.InputMessageTransformer>,
    val outputTransformers: List<app.amber.core.ai.transformers.OutputMessageTransformer>,
    val memories: List<app.amber.core.model.AssistantMemory>?,
    val tools: List<app.amber.ai.core.Tool>,
    val maxSteps: Int,
    val autoApproveTools: Boolean,
    val autoApproveHighRiskTools: Boolean,
    val smartRiskReviewEnabled: Boolean = false,
    val autoApprovedToolNames: Set<String>,
    val invocationContext: app.amber.feature.runtime.ToolInvocationContext,
    val conversation: Conversation?,
    /** Step 6: the run's sandbox policy (permissive default — no new restriction). */
    val executionPolicy: app.amber.feature.runtime.ExecutionPolicy =
        app.amber.feature.runtime.ExecutionPolicy.permissive(),
    val hooks: ChatRunHooks? = null,
    val specialistBotPrompt: String? = null,
    val transientInternalUserPrompt: String? = null,
    val extraSystemPrompt: String? = null,
    val crossDeviceRoundtrip: Boolean = false,
    val projectQuoteIds: ((List<UIMessage>) -> List<UIMessage>)? = null,
    val attachQuote: ((List<UIMessage>, Set<Uuid>) -> List<UIMessage>)? = null,
    val localVoiceRound: ((List<UIMessage>) -> UIMessage?)? = null,
    val mayContinueInCloud: Boolean = false,
    val voiceConversation: Boolean = false,
)
