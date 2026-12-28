package app.amber.feature.chat.impl

import app.amber.core.context.PreparedContextEditor
import app.amber.core.utils.JsonInstant
import app.amber.feature.macgateway.chatUpload
import kotlinx.serialization.encodeToString
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.provider.ResponsesResumeRequest
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.agent.runtime.ConversationId
import app.amber.core.agent.runtime.MessageNodeId
import app.amber.core.agent.runtime.adapter.LegacyRunScope
import app.amber.core.ai.GenerationChunk
import app.amber.core.ai.GenerationTerminal
import app.amber.core.ai.GenerationRunSession
import app.amber.core.ai.RunKernel
import app.amber.core.ai.transformers.InputMessageTransformer
import app.amber.core.ai.transformers.OutputMessageTransformer
import app.amber.core.model.AssistantMemory
import app.amber.core.model.Conversation
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.MessageNode
import app.amber.core.service.ConversationAccess
import app.amber.core.ai.GenerationRetrySetting
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.ContextCompactionSetting
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.settings.Settings
import app.amber.core.settings.SpeculativeToolExecutionSetting
import app.amber.feature.chat.api.ChatTurnInput
import app.amber.feature.runtime.ToolInvocationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Pins the kernel-path wiring contract: everything the durable runtime needs
 * (runId, terminal persistence, steer, responses-resume, processing status,
 * trusted tool names) must reach the loop from the run scope + hooks, and a
 * hookless session must produce the bare non-durable loop.
 */
class ChatTurnAgentTest {
    @Test
    fun specialistChatCannotHandOffEvenWithDelegationTool() {
        val tools = listOf(Tool(name = "delegate_to", description = "delegate", execute = { emptyList() }))
        assertTrue(mayContinueInCloud(true, true, false, false, tools))
        assertTrue(!mayContinueInCloud(false, true, false, false, tools))
    }


    private class CapturedCall {
        var runId: String? = null
        var runIdPassed = false
        var onTerminalPresent = false
        var onTerminal: (suspend (GenerationTerminal) -> Unit)? = null
        var consumeSteer: (suspend () -> List<UIMessage>)? = null
        var responsesResume: ResponsesResumeRequest? = null
        var responsesResumePassed = false
        var processingStatus: MutableStateFlow<String?>? = null
        var autoApprovedToolNames: Set<String> = emptySet()
        var maxSteps: Int = -1
    }

    private class FakeKernel(
        private val captured: CapturedCall,
        private val replyText: String = "hello",
        private val failure: Throwable? = null,
        private val messageChunks: List<List<UIMessage>>? = null,
    ) : RunKernel {
        override fun run(session: GenerationRunSession): Flow<GenerationChunk> {
            captured.runId = session.runId
            captured.runIdPassed = session.runId != null
            captured.onTerminalPresent = session.onTerminal != null
            captured.onTerminal = session.onTerminal
            captured.consumeSteer = session.consumeSteerMessages
            captured.responsesResume = session.responsesResume
            captured.responsesResumePassed = true
            captured.processingStatus = session.processingStatus
            captured.autoApprovedToolNames = session.autoApprovedToolNames
            captured.maxSteps = session.maxSteps
            return flow {
                failure?.let { throw it }
                (messageChunks ?: listOf(
                    listOf(
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Text(replyText)),
                        ),
                    ),
                )).forEach { messages ->
                    emit(GenerationChunk.Messages(messages))
                }
            }
        }
    }

    private class FakeConversationAccess(private val conversation: Conversation) : ConversationAccess {
        val updates = mutableListOf<Conversation>()
        private val flow = MutableStateFlow(conversation)

        override fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> = flow
        override fun getConversationFlowOrNull(conversationId: Uuid): StateFlow<Conversation> = flow
        override fun updateConversation(
            conversationId: Uuid,
            conversation: Conversation,
            checkDeletedFiles: Boolean,
        ) {
            updates += conversation
            flow.value = conversation
        }

        override fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
            flow.update(update)
            updates += flow.value
        }

        override suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) = true
        override fun addError(error: Throwable, conversationId: Uuid?, title: String?) {}
    }

    private class RecordingHooks {
        val started = mutableListOf<String>()
        val terminals = mutableListOf<Pair<String, GenerationTerminal>>()
        val finishes = mutableListOf<Pair<String, Throwable?>>()
        val streaming = mutableListOf<Pair<String, List<UIMessage>>>()
        val statusFlow = MutableStateFlow<String?>(null)
        val steer = mutableListOf("keep going")
        var responsesResume: ResponsesResumeRequest? = null

        fun bundle(durable: Boolean = true): ChatRunHooks = ChatRunHooks(
            durable = durable,
            processingStatus = statusFlow,
            autoApprovedToolNames = setOf("search"),
            consumeSteerMessages = {
                steer.map {
                    UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(it)))
                }
            },
            onRunStarted = { runId -> started += runId },
            onTerminal = { runId, terminal -> terminals += runId to terminal },
            onStreamingMessages = { runId, messages -> streaming += runId to messages },
            onRunFinished = { runId, cause -> finishes += runId to cause },
            responsesResumeFor = { responsesResume },
        )
    }

    private fun settings() = Settings(
        providers = emptyList(),
        agentRuntime = AgentRuntimeSetting(
            agentSoulMarkdown = "",
            enableRecentChatsReference = false,
            enableCoreMemory = false,
            enableShortTermMemory = false,
            enableLongTermMemory = false,
            generativeUi = GenerativeUiSetting(enabled = false),
            contextCompaction = ContextCompactionSetting(enabled = false),
            speculativeToolExecution = SpeculativeToolExecutionSetting(enabled = false),
            generationRetry = GenerationRetrySetting(enabled = false),
        ),
    )

    private fun model() = Model(
        modelId = "contract-model",
        displayName = "Contract Model",
    )

    private fun conversation(id: Uuid) = Conversation(
        id = id,
        assistantId = AMBER_AGENT_ID,
        messageNodes = emptyList(),
    )

    private fun sessionOf(
        conversation: Conversation,
        hooks: ChatRunHooks?,
        maxSteps: Int = 7,
    ): ChatSession = ChatSession(
        settings = settings(),
        model = model(),
        messages = emptyList(),
        inputTransformers = emptyList(),
        outputTransformers = emptyList(),
        memories = null,
        tools = emptyList(),
        maxSteps = maxSteps,
        autoApproveTools = false,
        autoApproveHighRiskTools = false,
        autoApprovedToolNames = emptySet(),
        invocationContext = ToolInvocationContext.Normal,
        conversation = conversation,
        hooks = hooks,
    )

    private fun input(conversationId: Uuid) = ChatTurnInput(
        conversationId = ConversationId(conversationId.toString()),
        messageNodeId = MessageNodeId(Uuid.random().toString()),
        assistantId = app.amber.core.agent.runtime.AssistantId("default"),
        userMessageText = "hi",
        maxToolIterations = 7,
    )

    @Test
    fun `hooks are wired through to the generation call`() = runTest {
        val captured = CapturedCall()
        val hooks = RecordingHooks()
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, hooks.bundle())
            },
            conversationAccess = access,
        )
        val runId = AgentRunId("kernel-run-1")

        val artifact = agent.handler.handle(input(conversationId), LegacyRunScope(runId = runId))

        // The loop received the kernel runId and every durable hook.
        assertEquals(runId.value, captured.runId)
        assertTrue(captured.onTerminalPresent)
        assertSame(hooks.statusFlow, captured.processingStatus)
        assertEquals(setOf("search"), captured.autoApprovedToolNames)
        // Step budget comes from the resolved session (settings clamp), not
        // the turn input.
        assertEquals(7, captured.maxSteps)

        // Run lifecycle hooks fired in order with the same runId.
        assertEquals(listOf(runId.value), hooks.started)
        assertEquals(listOf(runId.value to null), hooks.finishes)

        // Streaming chunks are forwarded to the live-status hook.
        assertEquals(1, hooks.streaming.size)
        assertEquals(runId.value, hooks.streaming.single().first)

        // The terminal callback the loop got routes to the hook.
        captured.onTerminal!!.invoke(GenerationTerminal.WaitingUser)
        assertEquals(
            listOf(runId.value to GenerationTerminal.WaitingUser),
            hooks.terminals,
        )

        // Steer drain is the hook's, not an empty default.
        val steer = captured.consumeSteer!!.invoke()
        assertEquals("keep going", (steer.single().parts.single() as UIMessagePart.Text).text)

        assertNotNull(artifact)
        assertTrue(access.updates.isNotEmpty())
    }

    @Test
    fun `streaming hook observes the conversation after generated messages are merged`() = runTest {
        val captured = CapturedCall()
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val observed = mutableListOf<Conversation>()
        val hooks = ChatRunHooks(
            durable = true,
            onStreamingMessages = { _, _ ->
                observed += access.getConversationFlow(conversationId).value
            },
        )
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured, replyText = "最新回答"),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, hooks)
            },
            conversationAccess = access,
        )

        agent.handler.handle(input(conversationId), LegacyRunScope(runId = AgentRunId("kernel-run-stream")))

        val observedConversation = observed.single()
        assertEquals(1, observedConversation.messageNodes.size)
        assertEquals(
            "最新回答",
            (observedConversation.messageNodes.single().currentMessage.parts.single() as UIMessagePart.Text).text,
        )
    }

    @Test
    fun `responses resume request is resolved per runId`() = runTest {
        val captured = CapturedCall()
        val hooks = RecordingHooks()
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val bundle = hooks.bundle()
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, bundle)
            },
            conversationAccess = access,
        )

        agent.handler.handle(input(conversationId), LegacyRunScope(runId = AgentRunId("kernel-run-2")))

        // Gate returned null (no request configured) but the provider was invoked.
        assertNull(captured.responsesResume)
        assertTrue(captured.responsesResumePassed)
    }

    @Test
    fun `hookless session runs the bare non-durable loop`() = runTest {
        val captured = CapturedCall()
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, hooks = null)
            },
            conversationAccess = access,
        )

        agent.handler.handle(input(conversationId), LegacyRunScope(runId = AgentRunId("kernel-run-3")))

        assertNull(captured.runId)
        assertNull(captured.onTerminal)
        assertTrue(captured.consumeSteer!!.invoke().isEmpty())
        assertNull(captured.responsesResume)
    }

    @Test
    fun `non-durable hooks keep the loop bare but still receive lifecycle callbacks`() = runTest {
        val captured = CapturedCall()
        val hooks = RecordingHooks()
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, hooks.bundle(durable = false))
            },
            conversationAccess = access,
        )
        val runId = AgentRunId("kernel-run-4")

        agent.handler.handle(input(conversationId), LegacyRunScope(runId = runId))

        // Durable inputs are withheld from the generation loop when the
        // runtime flags are off (coordinator durablePath gate parity).
        assertNull(captured.runId)
        assertNull(captured.onTerminal)
        assertNull(captured.responsesResume)

        // Lifecycle orchestration still runs with the kernel runId.
        assertEquals(listOf(runId.value), hooks.started)
        assertEquals(listOf(runId.value to null), hooks.finishes)
        assertEquals(1, hooks.streaming.size)
    }

    @Test
    fun `generator failure reaches onRunFinished and propagates`() = runTest {
        val captured = CapturedCall()
        val hooks = RecordingHooks()
        val boom = IllegalStateException("provider exploded")
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured, failure = boom),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, hooks.bundle())
            },
            conversationAccess = access,
        )
        val runId = AgentRunId("kernel-run-fail")

        val thrown = runCatching {
            agent.handler.handle(input(conversationId), LegacyRunScope(runId = runId))
        }.exceptionOrNull()

        // The handler rethrows so the runner can mark the run FAILED, and the
        // settle hook received the same cause (terminal persistence parity).
        assertSame(boom, thrown)
        assertEquals(listOf(runId.value), hooks.started)
        assertEquals(listOf(runId.value to boom), hooks.finishes)
    }

    @Test
    fun `finish hook failure propagates after a successful generation`() = runTest {
        val captured = CapturedCall()
        val cleanupFailure = IllegalStateException("finish hook failed")
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val hooks = ChatRunHooks(
            durable = true,
            onRunFinished = { _, cause ->
                assertNull(cause)
                throw cleanupFailure
            },
        )
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, hooks)
            },
            conversationAccess = access,
        )

        val thrown = runCatching {
            agent.handler.handle(input(conversationId), LegacyRunScope(runId = AgentRunId("kernel-run-finish-fail")))
        }.exceptionOrNull()

        assertSame(cleanupFailure, thrown)
    }

    @Test
    fun `finish hook failure is suppressed when generation already failed`() = runTest {
        val captured = CapturedCall()
        val generationFailure = IllegalStateException("provider exploded")
        val cleanupFailure = IllegalStateException("finish hook failed")
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        val hooks = ChatRunHooks(
            durable = true,
            onRunFinished = { _, cause ->
                assertSame(generationFailure, cause)
                throw cleanupFailure
            },
        )
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured, failure = generationFailure),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, hooks)
            },
            conversationAccess = access,
        )

        val thrown = runCatching {
            agent.handler.handle(input(conversationId), LegacyRunScope(runId = AgentRunId("kernel-run-finish-after-fail")))
        }.exceptionOrNull()

        assertSame(generationFailure, thrown)
        assertTrue(generationFailure.getSuppressed().contains(cleanupFailure))
    }

    @Test
    fun `onRunStarted failure still settles the run via onRunFinished`() = runTest {
        val hooks = RecordingHooks()
        val boom = SecurityException("notification permission denied")
        val conversationId = Uuid.random()
        val conversation = conversation(conversationId)
        val access = FakeConversationAccess(conversation)
        // onRunStarted inside the try: a throwing start hook (e.g. a
        // notification SecurityException) must not leak a RUNNING run —
        // onRunFinished still runs with the failure.
        val bundle = ChatRunHooks(
            durable = true,
            onRunStarted = { throw boom },
            onRunFinished = { runId, cause -> hooks.finishes += runId to cause },
        )
        val captured = CapturedCall()
        val agent = ChatTurnAgent(
            kernel = FakeKernel(captured),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) =
                    sessionOf(conversation, bundle)
            },
            conversationAccess = access,
        )
        val runId = AgentRunId("kernel-run-start-fail")

        val thrown = runCatching {
            agent.handler.handle(input(conversationId), LegacyRunScope(runId = runId))
        }.exceptionOrNull()

        assertSame(boom, thrown)
        // The generation loop never ran, but the settle hook did.
        assertTrue(!captured.runIdPassed)
        assertEquals(listOf(runId.value to boom), hooks.finishes)
    }

    @Test
    fun `ranged generation updates the selected assistant variant in place`() = runTest {
        val conversationId = Uuid.random()
        val prefixUser = UIMessage.user("question")
        val prefixAssistant = UIMessage.assistant("prefix")
        val targetUser = UIMessage.user("regenerate question")
        val oldAssistant = UIMessage.assistant("old answer")
        val trailingUser = UIMessage.user("later question")
        val targetNode = MessageNode.of(oldAssistant)
        val conversation = Conversation(
            id = conversationId,
            assistantId = AMBER_AGENT_ID,
            messageNodes = listOf(
                MessageNode.of(prefixUser),
                MessageNode.of(prefixAssistant),
                MessageNode.of(targetUser),
                targetNode,
                MessageNode.of(trailingUser),
            ),
        )
        val regeneratedId = Uuid.random()
        val firstAssistantChunk = UIMessage(
            id = regeneratedId,
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("new answer")),
        )
        val secondAssistantChunk = firstAssistantChunk.copy(
            parts = listOf(UIMessagePart.Text("new answer, continued")),
        )
        val access = FakeConversationAccess(conversation)
        val agent = ChatTurnAgent(
            kernel = FakeKernel(
                captured = CapturedCall(),
                messageChunks = listOf(
                    listOf(prefixUser, prefixAssistant, targetUser, firstAssistantChunk),
                    listOf(prefixUser, prefixAssistant, targetUser, secondAssistantChunk),
                ),
            ),
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) = sessionOf(conversation, hooks = null)
            },
            conversationAccess = access,
        )

        agent.handler.handle(
            input(conversationId).copy(
                messageNodeId = MessageNodeId(targetNode.id.toString()),
                messageRangeStart = 0,
                messageRangeEndExclusive = 3,
            ),
            LegacyRunScope(runId = AgentRunId("ranged-regenerate")),
        )

        assertEquals(2, access.updates.size)
        val firstUpdateTarget = access.updates.first().messageNodes[3]
        val finalTarget = access.updates.last().messageNodes[3]
        assertEquals(5, access.updates.last().messageNodes.size)
        assertEquals(
            listOf(prefixUser.id, prefixAssistant.id, targetUser.id),
            access.updates.last().messageNodes.take(3).map { it.currentMessage.id },
        )
        assertEquals(2, firstUpdateTarget.messages.size)
        assertEquals(2, finalTarget.messages.size)
        assertEquals(oldAssistant.id, finalTarget.messages[0].id)
        assertEquals(regeneratedId, finalTarget.currentMessage.id)
        assertEquals("new answer, continued", finalTarget.currentMessage.parts
            .filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `local assistant arrival is marked once and mid-turn user reactions are preserved`() = runTest {
        val conversationId = Uuid.random()
        val userMsg = UIMessage.user("今天好开心")
        val userNode = MessageNode.of(userMsg)
        val conversation = Conversation(
            id = conversationId,
            assistantId = AMBER_AGENT_ID,
            messageNodes = listOf(userNode),
        )
        val assistantMsgId = Uuid.random()
        val firstAssistant = UIMessage(
            id = assistantMsgId,
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("太好了")),
        )
        val secondAssistant = firstAssistant.copy(
            parts = listOf(UIMessagePart.Text("太好了，替你开心！")),
        )
        val access = FakeConversationAccess(conversation)
        val quotes = app.amber.core.ai.tools.TurnQuotes(conversationId, conversation.currentMessages) {
            access.getConversationFlow(conversationId).value
        }
        val reaction = app.amber.ai.ui.MessageReactionState(
            emoji = "❤️",
            seq = 1L,
            updatedAtMs = 12345L,
            sourceLedgerId = app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID,
        )
        val agent = ChatTurnAgent(
            kernel = object : RunKernel {
                override fun run(session: GenerationRunSession) = kotlinx.coroutines.flow.flow {
                    session.projectQuoteIds!!(conversation.currentMessages)
                    quotes.tool.execute(kotlinx.serialization.json.Json.parseToJsonElement("""{"message_id":"1"}"""))
                    // Simulate react_to_message mutating the anchor user message mid-turn before the reply chunk.
                    access.updateConversationState(conversationId) { current ->
                        current.copy(
                            messageNodes = current.messageNodes.map { node ->
                                if (node.currentMessage.id != userMsg.id) node
                                else node.copy(
                                    messages = node.messages.map {
                                        if (it.id == userMsg.id) {
                                            it.copy(reactions = mapOf(app.amber.ai.ui.MESSAGE_REACTION_ACTOR_AGENT to reaction))
                                        } else it
                                    },
                                )
                            },
                        )
                    }
                    emit(GenerationChunk.Messages(listOf(userMsg, firstAssistant)))
                    emit(GenerationChunk.Messages(listOf(userMsg, secondAssistant)))
                }
            },
            sessionResolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ) = sessionOf(conversation, hooks = null).copy(projectQuoteIds = quotes::project, attachQuote = quotes::attach)
            },
            conversationAccess = access,
        )

        agent.handler.handle(
            input(conversationId).copy(messageNodeId = MessageNodeId(userNode.id.toString())),
            LegacyRunScope(runId = AgentRunId("live-arrival-and-reaction")),
        )

        assertTrue(
            app.amber.core.utils.ChatSendTransitionTracker.consumeLiveAssistantArrival(assistantMsgId.toString()),
        )
        org.junit.Assert.assertFalse(
            app.amber.core.utils.ChatSendTransitionTracker.consumeLiveAssistantArrival(assistantMsgId.toString()),
        )
        val reply = access.getConversationFlow(conversationId).value.currentMessages.last().replyTo
        assertEquals(userMsg.id.toString(), reply?.eventId)
        assertEquals("今天好开心", reply?.preview)
        assertEquals("user", reply?.role)
        val latestUser = access.getConversationFlow(conversationId).value.messageNodes
            .first { it.currentMessage.id == userMsg.id }
            .currentMessage
        assertEquals("❤️", latestUser.reactions[app.amber.ai.ui.MESSAGE_REACTION_ACTOR_AGENT]?.emoji)
    }

    @Test fun executorReplyRemainsIsolatedAfterSerialization() = runTest {
        val id = Uuid.random()
        val conversation = conversation(id)
        val access = FakeConversationAccess(conversation)
        val agent = ChatTurnAgent(FakeKernel(CapturedCall(), replyText = "同文"), object : ChatSessionResolver {
            override suspend fun resolve(input: ChatTurnInput, runId: String, events: app.amber.core.agent.runtime.AgentEventWriter?) =
                sessionOf(conversation, null).copy(crossDeviceRoundtrip = true)
        }, access)
        agent.handler.handle(input(id).copy(crossDeviceRoundtripId = "rt"), LegacyRunScope(runId = AgentRunId("executor")))
        val reply = access.getConversationFlow(id).value.currentMessages.single()
        val persisted = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(reply.copy(finishedAt = reply.createdAt)))
        assertEquals("同文", persisted.toText())
        assertEquals(null, persisted.chatUpload("primary", "Android"))
        assertEquals(emptyList<UIMessage>(), PreparedContextEditor.memorySources(listOf(persisted)))
    }
}
