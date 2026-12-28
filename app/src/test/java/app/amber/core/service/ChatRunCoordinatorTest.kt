package app.amber.core.service

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import app.amber.agent.data.db.fts.MessageFtsManager
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.ResponseCursor
import app.amber.ai.provider.ResponseResumeStore
import app.amber.ai.provider.providers.openai.StoredResponseApi
import app.amber.ai.provider.providers.openai.StoredResponseCancelResult
import app.amber.ai.provider.providers.openai.StoredResponseStatus
import app.amber.ai.ui.MessageChunk
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.core.agent.runtime.AgentDescriptorId
import app.amber.core.agent.runtime.AgentInput
import app.amber.core.agent.runtime.AgentRunHandle
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.agent.runtime.AgentRunRecord
import app.amber.core.agent.runtime.AgentEventStore
import app.amber.core.agent.runtime.RunTransitionResult
import app.amber.core.agent.runtime.InMemoryAgentEventStore
import app.amber.core.agent.runtime.AgentRunSnapshot
import app.amber.core.agent.runtime.AgentRunner
import app.amber.core.agent.runtime.RunStatus
import app.amber.core.ai.mcp.McpManager
import app.amber.core.automation.ScreenCaptureManager
import app.amber.core.context.ConversationContextEngine
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.settings.CapabilityFlags
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.utils.JsonInstant
import app.amber.feature.chat.api.ChatTurnArtifact
import app.amber.feature.chat.api.ChatTurnInput
import app.amber.feature.chat.impl.resolveMessagesAroundIncomingHandoffs
import app.amber.feature.macgateway.CrossDeviceReceipts
import app.amber.feature.macgateway.DeviceReceipt
import app.amber.feature.macgateway.CrossDeviceRoundtripReplyStore
import app.amber.feature.macgateway.PendingRoundtripReply
import app.amber.feature.macgateway.RoundtripReplyState
import app.amber.feature.bubble.AgentBubbleReducer
import app.amber.feature.bubble.AgentBubbleUiState
import app.amber.feature.bubble.AgentBubblePhase
import app.amber.feature.runtime.AgentLiveStatusNotifier
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.DurableRuntimeTestBase
import app.amber.feature.runtime.NotificationApprovalTokenRegistry
import app.amber.feature.runtime.PauseReason
import app.amber.feature.runtime.RunRecoveryService
import app.amber.feature.runtime.RunTerminalState
import app.amber.feature.runtime.StoredResponseGateway
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.runtime.StoredResponseStopCancel
import app.amber.feature.task.AgentTaskScheduler
import app.amber.feature.task.AgentTaskStore
import app.amber.review.ReflectionFixture
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatRunCoordinatorTest : DurableRuntimeTestBase() {
    @get:Rule val directory = TemporaryFolder()
    private val fixtures = mutableListOf<Fixture>()

    @Before
    fun setMainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun closeOwners() {
        fixtures.forEach { it.close() }
        CrossDeviceRoundtripReplyStore.resetForTest()
        Dispatchers.resetMain()
    }

    private enum class RelayRecovery { SETTINGS, BATCH_APPROVAL, UNKNOWN_EFFECT }

    @Test fun `approval settings resume the relay ahead of its queued successor`() =
        verifyRelayRecovery(RelayRecovery.SETTINGS)

    @Test fun `batch tool approval resumes the relay ahead of its queued successor`() =
        verifyRelayRecovery(RelayRecovery.BATCH_APPROVAL)

    @Test fun `effect reconciliation resumes the relay ahead of its queued successor`() =
        verifyRelayRecovery(RelayRecovery.UNKNOWN_EFFECT)

    private fun verifyRelayRecovery(path: RelayRecovery) = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture()
            val tasks = LocalAsyncTaskCoordinator(
                context, fixture.scope, fixture.settings, fixture.store, UserInputPreprocessor(fixture.settings),
                fixture.presenter, fixture.runner, runTerminalStore = runTerminalStore,
                recoveryFileOverride = java.io.File(directory.newFolder(), "recovery.json"),
            )
            fixture.coordinator.localScreenTasks = tasks
            val target = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(target))
            val relay = tasks.submitBotMessage(target, listOf(UIMessagePart.Text("relay")))
            fixture.runner.firstLaunched.await()
            val runId = fixture.runner.handles.single().runId
            val anchor = fixture.store.getConversationFlow(target).value.messageNodes.single()
            val pending = UIMessagePart.Tool(
                "relay-call", "subagent_start", "{}", approvalState = ToolApprovalState.Pending,
                metadata = buildJsonObject {
                    put("run_id", runId.value)
                    putJsonObject("permission_trace") {
                        putJsonObject("policy") { put("approval_tier", "l1") }
                    }
                },
            )
            val toolMessage = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending))
            fixture.store.appendUserNode(target, MessageNode.of(toolMessage))
            tasks.onStreamingMessages(runId.value, anchor.id, listOf(anchor.currentMessage, toolMessage))
            runTerminalStore.begin(runId.value, target.toString(), null)
            val parked = if (path == RelayRecovery.UNKNOWN_EFFECT) RunTerminalState.OUTCOME_UNKNOWN else RunTerminalState.WAITING_USER
            runTerminalStore.pause(runId.value, parked, null)
            fixture.runner.publish(0, RunStatus.valueOf(parked.name))
            fixture.runner.firstSettled.complete(Unit)
            tasks.awaitTaskSettledByTitle("relay")
            val successor = tasks.submitBotMessage(target, listOf(UIMessagePart.Text("queued")))
            assertTrue(successor.queued)

            when (path) {
                RelayRecovery.SETTINGS -> {
                    val settings = fixture.settings.settingsFlow as MutableStateFlow<Settings>
                    settings.value = settings.value.copy(agentRuntime = settings.value.agentRuntime.copy(autoApproveHighRiskToolCalls = true))
                    fixture.coordinator.resumePendingToolsWithCurrentApprovalSettings(target)
                }
                RelayRecovery.BATCH_APPROVAL -> fixture.coordinator.approvePendingAutoApprovableTools(target)
                RelayRecovery.UNKNOWN_EFFECT -> {
                    val effect = ledger.prepare(runId.value, 0, pending.toolCallId, pending.toolName, pending.input, ToolEffectClass.NON_IDEMPOTENT_WRITE)
                    ledger.markStarted(effect.effectId, "digest")
                    ledger.markOutcomeUnknown(effect.effectId, "interrupted")
                    fixture.coordinator.reconcileOutcomeUnknown(target, effect.effectId, retry = false)
                }
            }
            fixture.runner.secondLaunched.await()
            assertEquals(runId, fixture.runner.handles[1].runId)
            val resumedAnchor = fixture.runner.turns[1].messageNodeId
            assertEquals(anchor.id.toString(), resumedAnchor.value)
            val tool = fixture.store.getConversationFlow(target).value.currentMessages.single { it.id == toolMessage.id }.getTools().single()
            when (path) {
                RelayRecovery.SETTINGS -> assertTrue(tool.isPending)
                RelayRecovery.BATCH_APPROVAL -> assertEquals(ToolApprovalState.Approved, tool.approvalState)
                RelayRecovery.UNKNOWN_EFFECT -> assertTrue(tool.approvalState is ToolApprovalState.Denied)
            }
            val answer = UIMessage.assistant("finished")
            tasks.onStreamingMessages(runId.value, anchor.id, listOf(anchor.currentMessage, toolMessage, answer))
            runTerminalStore.finish(runId.value, RunTerminalState.COMPLETED)
            fixture.runner.publish(1, RunStatus.COMPLETED, ChatTurnArtifact(answer.id.toString(), resumedAnchor))
            assertEquals(answer.id.toString(), relay.completion.await()?.assistantMessageId)
            Unit
        }
    }

    @Test
    fun `plugin wake disables tools only for its own task turn`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture(durable = false)
            for ((index, disable) in listOf(true, false).withIndex()) {
                val run = fixture.coordinator.startTaskMessage(
                    Uuid.random(), listOf(UIMessagePart.Text("Check in")), disableTools = disable,
                )
                if (index == 0) fixture.runner.firstLaunched.await() else fixture.runner.secondLaunched.await()
                assertEquals(disable, fixture.runner.turns[index].disableTools)
                fixture.runner.publish(index, RunStatus.COMPLETED)
                fixture.runner.firstSettled.complete(Unit)
                assertEquals(RunStatus.COMPLETED, run.awaitTerminal().status)
            }
        }
    }

    @Test
    fun `cold task waits for persisted settings and explains a missing chat model before dispatch`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture(durable = false)
            val settings = fixture.settings.settingsFlow as MutableStateFlow<Settings>
            val configured = settings.value
            settings.value = Settings.dummy()
            val conversationId = Uuid.random()
            val content = listOf(UIMessagePart.Text("Check in"))
            val admission = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { fixture.coordinator.startTaskMessage(conversationId, content) }
            }
            assertFalse(admission.isCompleted)
            settings.value = configured.copy(providers = emptyList())
            assertEquals(
                context.getString(app.amber.agent.R.string.chat_page_select_model_first),
                admission.await().exceptionOrNull()?.message,
            )
            assertTrue(fixture.runner.handles.isEmpty())

            settings.value = configured
            val run = fixture.coordinator.startTaskMessage(conversationId, content)
            fixture.runner.firstLaunched.await()
            fixture.runner.publish(0, RunStatus.COMPLETED)
            fixture.runner.firstSettled.complete(Unit)
            assertEquals(RunStatus.COMPLETED, run.awaitTerminal().status)
        }
    }

    @Test
    fun receiptQueuedDuringApprovalDoesNotAddATurnAfterResume() = runBlocking {
        withTimeout(15_000) {
            val f = fixture(durable = false)
            val id = Uuid.random()
            f.repo.insertConversation(Conversation.ofId(id))
            f.coordinator.sendMessage(id, listOf(UIMessagePart.Text("first")))
            f.runner.firstLaunched.await()
            val conversation = f.store.ensureFullConversationLoaded(id)
            f.store.saveConversation(id, conversation.copy(messageNodes = conversation.messageNodes + pendingTool()))
            f.runner.firstSettled.complete(Unit)
            f.runner.publish(0, RunStatus.WAITING_USER)
            f.store.session(id).getJob()?.join()
            val receipts = CrossDeviceReceipts { 1L }
            for (key in listOf("rt-b", "rt-a")) {
                receipts.expect(key, id.toString(), "mac")
                val node = MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("同文结果"))))
                val raw = checkNotNull(receipts.prepareRaw(DeviceReceipt(id, key, "Mac", "同文结果", false), "mac"))
                val outcome = f.store.appendDialogueNode(id, node)
                assertEquals(DialogueNodeAppendResult.Inserted, outcome)
                receipts.committedRaw(raw, "mac", outcome)
                assertFalse(receipts.expects(key))
            }
            assertEquals(1, f.runner.turns.size)
            f.coordinator.handleToolApproval(id, "call", true)
            f.runner.secondLaunched.await()
            assertFalse(f.runner.turns[1].disableTools)
            f.runner.publish(1, RunStatus.COMPLETED)
            f.store.session(id).getJob()?.join()
            assertEquals(2, f.runner.turns.size)
            Unit
        }
    }

    @Test
    fun explicitFollowupAfterRawDeliveryStartsOnlyTheRequestedTurn() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture(durable = false)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("First")))
            fixture.runner.firstLaunched.await()
            val node = MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Mac 已完成"))))
            assertEquals(DialogueNodeAppendResult.Inserted, fixture.store.appendDialogueNode(id, node))
            fixture.runner.publish(0, RunStatus.COMPLETED)
            fixture.runner.firstSettlementEntered.await()
            assertEquals(1, fixture.runner.handles.size)
            fixture.runner.firstSettled.complete(Unit)
            fixture.store.session(id).getJob()?.join()
            assertEquals(1, fixture.runner.turns.size)
            assertTrue(fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("请再总结一次"))))
            fixture.runner.secondLaunched.await()
            val turn = fixture.runner.turns[1]
            assertFalse(turn.disableTools)
            assertTrue(turn.crossDeviceRoundtripId == null)
            assertTrue(turn.transientInternalUserPrompt == null)
            assertEquals("请再总结一次", turn.userMessageText)
            fixture.runner.publish(1, RunStatus.COMPLETED)
            fixture.store.session(id).getJob()?.join()
            Unit
        }
    }

    @Test
    fun `same drain cannot launch queued input before the first handler settles`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture(durable = false)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("First")))
            fixture.runner.firstLaunched.await()
            fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("Second")))
            val dispatch = fixture.store.session(id).getJob()!!

            fixture.runner.publish(0, RunStatus.COMPLETED)
            fixture.runner.firstSettlementEntered.await()

            assertEquals(1, fixture.runner.handles.size)
            assertTrue(fixture.store.session(id).isGenerating)
            assertEquals(1, fixture.queue.flow(id).value.size)
            fixture.runner.firstSettled.complete(Unit)
            fixture.runner.secondLaunched.await()
            assertEquals(2, fixture.runner.handles.size)
            assertTrue(fixture.queue.flow(id).value.isEmpty())
            assertEquals(listOf("First", "Second"), fixture.repo.getConversationById(id)!!.currentMessages.map { it.toText() })
            fixture.runner.publish(1, RunStatus.COMPLETED)
            dispatch.join()
        }
    }

    @Test
    fun `sending during cancelled handler cleanup waits before its next wire and still executes`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture(durable = false)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("First")))
            fixture.runner.firstLaunched.await()
            val oldDispatch = fixture.store.session(id).getJob()!!
            oldDispatch.cancel()
            fixture.runner.firstSettlementEntered.await()

            assertTrue(fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("Second"))))
            // Hold the first handler's cleanup, and observe the independent wire
            // boundary before releasing it. This timeout belongs only to the fixture.
            val launchedBeforeSettlement = withTimeoutOrNull(1_000) {
                fixture.runner.secondLaunched.await()
                true
            } == true
            assertFalse("A new input must wait for the cancelled handler to settle", launchedBeforeSettlement)
            fixture.runner.firstSettled.complete(Unit)
            oldDispatch.join()
            fixture.runner.secondLaunched.await()
            assertFalse(fixture.runner.secondWireBeforeFirstSettled)
            val resumed = fixture.store.session(id).getJob()!!
            fixture.runner.publish(1, RunStatus.COMPLETED)
            resumed.join()
            assertEquals(listOf("First", "Second"), fixture.repo.getConversationById(id)!!.currentMessages.map { it.toText() })
        }
    }

    @Test
    fun `server cancellation returning late cannot stop a successor dispatch`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture()
            val id = Uuid.random()
            val oldRun = AgentRunId("old-run")
            val successor = AgentRunId("successor-run")
            fixture.repo.insertConversation(Conversation.ofId(id).copy(messageNodes = listOf(pendingTool())))
            runTerminalStore.begin(oldRun.value, id.toString(), null)
            fixture.activeRuns.value = mapOf(id to oldRun)
            val oldJob = Job(fixture.scope.coroutineContext[Job])
            fixture.store.session(id).setJob(oldJob)
            val stop = launch { fixture.coordinator.stopGeneration(id, oldRun.value) }
            fixture.api.entered.await()

            val successorJob = Job(fixture.scope.coroutineContext[Job])
            fixture.store.session(id).setJob(successorJob)
            fixture.activeRuns.value = mapOf(id to successor)
            fixture.api.release.complete(StoredResponseCancelResult.CancelFailed)
            stop.join()

            assertTrue(successorJob.isActive)
            assertEquals(successor, fixture.activeRuns.value[id])
            assertTrue(fixture.runner.cancelled.isEmpty())
            assertTrue(fixture.repo.getConversationById(id)!!.currentMessages.last().getTools().single().isPending)
            assertFalse(fixture.stopCancel.consumeStopUnconfirmed(oldRun.value))
        }
    }

    @Test
    fun `unconfirmed server Stop of a persisted approval retains waiting external and cursor`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture()
            val id = Uuid.random()
            val runId = "paused-response-run"
            fixture.repo.insertConversation(Conversation.ofId(id).copy(messageNodes = listOf(pendingTool())))
            fixture.store.ensureInitialized(id)
            runTerminalStore.begin(runId, id.toString(), null)
            runTerminalStore.pause(runId, RunTerminalState.WAITING_USER, PauseReason.TOOL_APPROVAL)
            fixture.events.appendRun(AgentRunRecord(
                runId, null, "chat_turn", "1.0.0", id.toString(), null, null, null,
                RunStatus.CREATED, "digest", null, 1, System.currentTimeMillis(), null, null,
            ))
            fixture.events.transitionRun(AgentRunId(runId), emptySet(), RunStatus.RUNNING)
            fixture.events.transitionRun(AgentRunId(runId), emptySet(), RunStatus.WAITING_USER)
            fixture.api.release.complete(StoredResponseCancelResult.CancelFailed)

            fixture.coordinator.stopGeneration(id, runId)

            val persisted = runTerminalStore.get(runId)!!
            assertEquals(RunTerminalState.WAITING_EXTERNAL, persisted.state)
            assertEquals(RunStatus.WAITING_EXTERNAL, fixture.events.runs.getValue(runId).status)
            assertNotNull(fixture.resumeStore.load(runId))
            assertEquals(setOf(id), fixture.coordinator.activeConversationIds.value)
            assertFalse(fixture.coordinator.lastRunOutcomes.value.containsKey(id))
            val bubble = AgentBubbleReducer.reduce(
                previous = AgentBubbleUiState(), pickedConversationId = id.toString(), activity = null,
                messages = fixture.store.getConversationFlow(id).value.currentMessages, nowMillis = 0,
            )
            assertEquals(AgentBubblePhase.RUNNING, bubble.phase)
            assertFalse("the stopped approval must no longer offer approve/reply", bubble.waitingApproval)
            assertFalse("there is no handler left to consume an in-process Stop latch", fixture.stopCancel.consumeStopUnconfirmed(runId))

            fixture.coordinator.stopGeneration(id, runId)
            assertEquals(RunTerminalState.WAITING_EXTERNAL, runTerminalStore.get(runId)!!.state)
            assertEquals(RunStatus.WAITING_EXTERNAL, fixture.events.runs.getValue(runId).status)
            assertNotNull(fixture.resumeStore.load(runId))
            assertFalse("repeated Stop must not leave a latch without a handler", fixture.stopCancel.consumeStopUnconfirmed(runId))
        }
    }

    @Test
    fun `same run activation claimed before Stop event CAS keeps both owners running`() = runBlocking {
        withTimeout(15_000) {
            val claimEntered = CompletableDeferred<Unit>()
            val releaseClaim = CompletableDeferred<Unit>()
            val durableEvents = InMemoryAgentEventStore()
            val gatedEvents = object : AgentEventStore by durableEvents {
                override suspend fun transitionRun(
                    runId: AgentRunId, expected: Set<RunStatus>, to: RunStatus, reason: String?,
                ): RunTransitionResult {
                    if (to == RunStatus.RUNNING && RunStatus.WAITING_USER in expected) {
                        claimEntered.complete(Unit)
                        releaseClaim.await()
                    }
                    return durableEvents.transitionRun(runId, expected, to, reason)
                }
            }
            val fixture = fixture(events = durableEvents, eventOwner = gatedEvents)
            val id = Uuid.random()
            val runId = "same-run-resumed"
            fixture.repo.insertConversation(Conversation.ofId(id).copy(messageNodes = listOf(pendingTool())))
            fixture.store.ensureInitialized(id)
            runTerminalStore.begin(runId, id.toString(), null)
            runTerminalStore.pause(runId, RunTerminalState.WAITING_USER, PauseReason.TOOL_APPROVAL)
            durableEvents.appendRun(AgentRunRecord(
                runId, null, "chat_turn", "1.0.0", id.toString(), null, null, null,
                RunStatus.CREATED, "digest", null, 1, System.currentTimeMillis(), null, null,
            ))
            durableEvents.transitionRun(AgentRunId(runId), setOf(RunStatus.CREATED), RunStatus.RUNNING)
            durableEvents.transitionRun(AgentRunId(runId), setOf(RunStatus.RUNNING), RunStatus.WAITING_USER)
            fixture.api.release.complete(StoredResponseCancelResult.CancelFailed)
            val stop = launch { fixture.coordinator.stopGeneration(id, runId) }
            try {
                claimEntered.await()
                val resumedJob = Job(fixture.scope.coroutineContext[Job])
                fixture.store.session(id).setJob(resumedJob)
                fixture.activeRuns.value = mapOf(id to AgentRunId(runId))
                val claim = durableEvents.transitionRun(AgentRunId(runId), RunStatus.PAUSE_STATES, RunStatus.RUNNING)
                assertTrue("the fixture activation must win the real pause-only claim", claim is RunTransitionResult.Applied)
                runTerminalStore.begin(runId, id.toString(), null)
                releaseClaim.complete(Unit)
                stop.join()

                assertEquals(RunTerminalState.RUNNING, runTerminalStore.get(runId)!!.state)
                assertEquals(RunStatus.RUNNING, durableEvents.runs.getValue(runId).status)
                assertTrue(resumedJob.isActive)
                @Suppress("UNCHECKED_CAST")
                val paused = ChatRunCoordinator::class.java.getDeclaredField("pausedForUserConversations").let {
                    it.isAccessible = true
                    it.get(fixture.coordinator) as StateFlow<Set<Uuid>>
                }
                assertFalse(id in paused.value)
                assertFalse(fixture.coordinator.lastRunOutcomes.value.containsKey(id))
                assertNotNull(fixture.resumeStore.load(runId))
                assertTrue(fixture.repo.getConversationById(id)!!.currentMessages.last().getTools().single().isPending)
                assertTrue(fixture.store.getConversationFlow(id).value.currentMessages.last().getTools().single().isPending)
            } finally {
                releaseClaim.complete(Unit)
            }
        }
    }

    @Test
    fun `matching old Stop preserves input accepted while the cancelled handler settles`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture(durable = false)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("First")))
            fixture.runner.firstLaunched.await()
            val oldDispatch = fixture.store.session(id).getJob()!!
            oldDispatch.cancel()
            fixture.runner.firstSettlementEntered.await()
            assertTrue(fixture.coordinator.sendMessage(id, listOf(UIMessagePart.Text("Second"))))

            fixture.coordinator.stopGeneration(id, fixture.runner.handles.first().runId.value)
            fixture.runner.firstSettled.complete(Unit)
            oldDispatch.join()

            assertEquals(1, fixture.runner.handles.size)
            assertEquals(listOf("Second"), fixture.queue.flow(id).value.map { it.previewText() })
            val writer = PendingMessageQueue::class.java.getDeclaredField("pendingMessagePersistDispatcher").let {
                it.isAccessible = true
                it.get(fixture.queue) as CoroutineDispatcher
            }
            // Wait behind the real writer without manufacturing a persistence call.
            withContext(writer) { }
            assertEquals(fixture.queue.flow(id).value, fixture.pendingStore.load(id))
        }
    }

    @Test
    fun `registered generation task cancels only the run captured by its hook`() = runBlocking {
        withTimeout(15_000) {
            val fixture = fixture(durable = false)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            val hooksFactory = ReflectionFixture.allocate<ChatRunHooksFactory>()
            ReflectionFixture.set(hooksFactory, "context", context)
            ReflectionFixture.set(hooksFactory, "settingsStore", fixture.settings)
            ReflectionFixture.set(hooksFactory, "conversationStore", fixture.store)
            ReflectionFixture.set(hooksFactory, "approvalActions", fixture.approval)
            ReflectionFixture.set(hooksFactory, "runPresenter", fixture.presenter)
            val hooks = hooksFactory.create(id, fixture.coordinator::stopGeneration)
            hooks.onRunStarted("old-task-run")
            val successor = AgentRunId("successor-run")
            val successorJob = Job(fixture.scope.coroutineContext[Job])
            fixture.store.session(id).setJob(successorJob)
            fixture.activeRuns.value = mapOf(id to successor)

            fixture.scheduler.cancel("generation-$id")

            assertTrue(successorJob.isActive)
            assertEquals(successor, fixture.activeRuns.value[id])
            assertTrue(fixture.runner.cancelled.isEmpty())
        }
    }

    @Test
    fun `busy chat drains two anchored roundtrips and does not return truncated output`() = runBlocking {
        withTimeout(15_000) {
            CrossDeviceRoundtripReplyStore.resetForTest()
            val fixture = fixture(durable = false)
            val conversationId = Uuid.random()
            fixture.store.ensureInitialized(conversationId)
            assertTrue(fixture.coordinator.sendMessage(conversationId, listOf(UIMessagePart.Text("本机提问"))))
            fixture.runner.firstLaunched.await()
            val first = incomingNode("第一封来信")
            val second = incomingNode("第二封来信")
            for ((key, node) in listOf("rt-one" to first, "rt-two" to second)) {
                assertEquals(DialogueNodeAppendResult.Inserted, fixture.store.appendDialogueNode(conversationId, node))
                assertTrue(CrossDeviceRoundtripReplyStore.putIfAbsent(context, roundtripRecord(conversationId, key, node)))
                assertTrue(fixture.coordinator.triggerCrossDeviceRoundtripReply(conversationId, key))
            }
            fixture.runner.publish(0, RunStatus.COMPLETED)
            fixture.runner.firstSettled.complete(Unit)
            fixture.runner.secondLaunched.await()
            assertEquals(first.id.toString(), fixture.runner.turns[1].messageNodeId.value)
            assertEquals("rt-one", fixture.runner.turns[1].crossDeviceRoundtripId)
            assertEquals(ROUNDTRIP_EXCLUDED_TOOL_NAMES, fixture.runner.turns[1].excludedToolNames)
            assertFalse(fixture.runner.turns[1].disableTools)

            fixture.store.updateConversationState(conversationId) { conversation ->
                val nodes = conversation.messageNodes.toMutableList()
                val index = nodes.indexOfFirst { it.id == first.id }
                nodes.add(index + 1, MessageNode.of(UIMessage(role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("不应回传的半截回答")))))
                conversation.copy(messageNodes = nodes)
            }
            fixture.runner.publish(1, RunStatus.COMPLETED, ChatTurnArtifact(
                assistantMessageId = "partial", producedInNode = fixture.runner.turns[1].messageNodeId,
                reportedRunStatus = RunStatus.OUTPUT_LIMIT,
            ))
            val failed = CrossDeviceRoundtripReplyStore.records.first {
                it["rt-one"]?.state == RoundtripReplyState.PENDING_RETURN
            }.getValue("rt-one")
            assertTrue(failed.isFailureNotice)
            assertFalse(failed.replyText.orEmpty().contains("半截"))
            fixture.runner.thirdLaunched.await()
            assertEquals(second.id.toString(), fixture.runner.turns[2].messageNodeId.value)
            fixture.runner.publish(2, RunStatus.CANCELLED)
            val cancelled = CrossDeviceRoundtripReplyStore.records.first {
                it["rt-two"]?.state == RoundtripReplyState.PENDING_RETURN
            }.getValue("rt-two")
            assertEquals("failed", failed.phase)
            assertEquals("cancelled", cancelled.phase)
            assertTrue(cancelled.isFailureNotice)
            assertTrue(cancelled.replyText.orEmpty().contains("取消"))
        }
    }

    @Test
    fun `same conversation reply keeps its anchor when another message and a passive result arrive`() {
        val first = incomingNode("第一封")
        val reply = MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("第一封的答复"))))
        val result = MessageNode.of(UIMessage(role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("其他设备回传")),
            annotations = listOf(UIMessageAnnotation.DialogueHostSource("Mac"))))
        val second = incomingNode("第二封")
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(first, reply, result, second))
        assertEquals(listOf(first.currentMessage, reply.currentMessage),
            resolveMessagesAroundIncomingHandoffs(conversation, first.id, isRoundtrip = true))
        assertEquals("第一封的答复", extractRoundtripReplyOutput(conversation.messageNodes, first.id.toString()).text)
        assertEquals("", extractRoundtripReplyOutput(conversation.messageNodes, Uuid.random().toString()).text)
    }

    @Test
    fun `waiting roundtrip restores its approval and rejects remote execution after stop`() = runBlocking {
        withTimeout(15_000) {
            CrossDeviceRoundtripReplyStore.resetForTest()
            val fixture = fixture()
            val id = Uuid.random()
            val node = incomingNode("已接收")
            val record = roundtripRecord(id, "rt-wait", node)
            val runId = "paused-roundtrip"
            fixture.repo.insertConversation(Conversation.ofId(id).copy(messageNodes = listOf(node, pendingTool())))
            assertTrue(CrossDeviceRoundtripReplyStore.putIfAbsent(context, record))
            assertNotNull(CrossDeviceRoundtripReplyStore.tryBeginReplying(context, record.roundtripId, runId = runId))
            runTerminalStore.begin(runId, id.toString(), null)
            runTerminalStore.pause(runId, RunTerminalState.WAITING_USER, PauseReason.TOOL_APPROVAL)
            val reported = mutableListOf<String>()
            fixture.coordinator.onPendingApprovalsPaused = { conversation, run, tools, owner ->
                assertEquals(id, conversation)
                assertEquals(runId, run)
                assertEquals(record.roundtripId, owner?.roundtripId)
                reported += tools.single().toolCallId
            }
            fixture.coordinator.recoverCrossDeviceRoundtripReplies()
            assertEquals(listOf("call"), reported)
            assertTrue(runTerminalStore.cancelWaitingUser(runId, id.toString()))
            val applied = CompletableDeferred<Boolean>()
            fixture.coordinator.handleToolApproval(id, "call", true, fromRemoteCloud = true, onResult = { applied.complete(it) })
            assertFalse(applied.await())
            assertTrue(fixture.repo.getConversationById(id)!!.currentMessages.last().getTools().single().isPending)
            assertTrue(fixture.runner.turns.isEmpty())
        }
    }

    @Test
    fun `interrupted roundtrip recovery settles once without re-running the model`() = runBlocking {
        CrossDeviceRoundtripReplyStore.resetForTest()
        val fixture = fixture()
        val conversationId = Uuid.random()
        val node = incomingNode("已接收")
        val record = roundtripRecord(conversationId, "rt-crash", node)
        assertTrue(CrossDeviceRoundtripReplyStore.putIfAbsent(context, record))
        assertNotNull(CrossDeviceRoundtripReplyStore.tryBeginReplying(context, record.roundtripId, runId = "interrupted-run"))
        runTerminalStore.begin("interrupted-run", conversationId.toString(), null)
        runTerminalStore.finish("interrupted-run", RunTerminalState.INTERRUPTED)
        fixture.coordinator.recoverCrossDeviceRoundtripReplies()
        val recovered = CrossDeviceRoundtripReplyStore.get(context, record.roundtripId)
        assertEquals(RoundtripReplyState.PENDING_RETURN, recovered?.state)
        assertTrue(recovered?.isFailureNotice == true)
        assertEquals(null, CrossDeviceRoundtripReplyStore.markPendingReturn(context, record.roundtripId, "迟到的回调"))
        assertTrue(fixture.runner.turns.isEmpty())
    }

    private fun incomingNode(text: String) = MessageNode.of(UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        annotations = listOf(UIMessageAnnotation.DialogueHostSource("来自 iPhone")),
    ))

    private fun roundtripRecord(conversationId: Uuid, key: String, node: MessageNode) = PendingRoundtripReply(
        roundtripId = key,
        handoffId = key,
        conversationId = conversationId.toString(),
        anchorMessageId = node.id.toString(),
        sourceDeviceId = "iphone",
        sourceDeviceName = "iPhone",
        sourceConversationId = Uuid.random().toString(),
    )

    private fun pendingTool() = MessageNode.of(UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool("call", "file_write", "{}", approvalState = ToolApprovalState.Pending)),
    ))

    private fun fixture(
        durable: Boolean = true,
        events: InMemoryAgentEventStore = InMemoryAgentEventStore(),
        eventOwner: AgentEventStore = events,
    ): Fixture {
        val root = directory.newFolder()
        val fileContext = object : ContextWrapper(context) { override fun getFilesDir() = root }
        val scope = AppScope()
        val files = FilesManager(fileContext, FilesRepository(database.managedFileDao()), scope)
        val repo = ConversationRepository(
            database.conversationDao(), database.messageNodeDao(), database.messageStatsDao(), database.favoriteDao(),
            database, files, MessageFtsManager(database),
        )
        val model = Model(modelId = "test", abilities = listOf(ModelAbility.TOOL))
        val initialSettings = Settings(chatModelId = model.id, providers = listOf(ProviderSetting.OpenAI(models = listOf(model))))
        val settings = ReflectionFixture.allocate<SettingsAggregator>()
        ReflectionFixture.set(settings, "_settingsFlow", MutableStateFlow(initialSettings.copy(agentRuntime = initialSettings.agentRuntime.copy(
            enableLiveStatusNotification = false,
            keepGenerationAliveInBackground = false,
        ))))
        // Match production DI: queued creation times must be encoded even within their default millisecond.
        val pendingStore = PendingMessageStore(fileContext, JsonInstant)
        val queue = PendingMessageQueue(scope, pendingStore)
        val errors = ChatErrorStore()
        val store = ConversationStore(repo, settings, scope, files, queue, errors)
        val flags = if (durable) CapabilityFlags(object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }) else null
        val recovery = RunRecoveryService(ledger, runTerminalStore, repo, Json)
        val approval = ChatApprovalActions(context, Json, store, ledger, runTerminalStore, recovery, flags)
        val scheduler = AgentTaskScheduler(AgentTaskStore(fileContext, Json, loadDispatcher = Dispatchers.Unconfined))
        val presenter = ChatRunPresenter(fileContext, scope, AgentToolActivityStore(), AgentLiveStatusNotifier(context, NotificationApprovalTokenRegistry()), scheduler)
        val runner = QueueRunner()
        val resume = MemoryResumeStore()
        val api = PendingCancelApi()
        val gateway = object : StoredResponseGateway {
            override suspend fun resolve(runId: String) = StoredResponseGateway.StoredResponseSession(
                ResponseCursor("stored-response", 2, "provider"),
                ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1", useResponseApi = true), api,
            )
        }
        val stopCancel = StoredResponseStopCancel(gateway, resume)
        val coordinator = ChatRunCoordinator(
            context, scope, settings, store, queue, errors, presenter, approval,
            ReflectionFixture.allocate<ConversationContextEngine>(), ScreenCaptureManager(context), UserInputPreprocessor(settings),
            ReflectionFixture.allocate<ConversationEditor>(), ReflectionFixture.allocate<McpManager>(), agentRunner = runner, agentEventStore = eventOwner, capabilityFlags = flags,
            toolEffectLedger = ledger, runTerminalStore = runTerminalStore, runRecovery = recovery,
            responsesResumeStore = if (durable) resume else null,
            storedResponseGateway = if (durable) gateway else null,
            storedResponseStopCancel = stopCancel,
        )
        coordinator.admitRoundtrip = { _, action -> action() } // Isolate the runner from the paired gateway.
        @Suppress("UNCHECKED_CAST")
        val activeRuns = ChatRunCoordinator::class.java.getDeclaredField("activeKernelRuns").let {
            it.isAccessible = true
            it.get(coordinator) as MutableStateFlow<Map<Uuid, AgentRunId>>
        }
        return Fixture(coordinator, store, queue, repo, scope, runner, activeRuns, api, resume, stopCancel, scheduler, presenter, settings, approval, events, pendingStore).also(fixtures::add)
    }

    private class Fixture(
        val coordinator: ChatRunCoordinator, val store: ConversationStore, val queue: PendingMessageQueue,
        val repo: ConversationRepository, val scope: AppScope, val runner: QueueRunner,
        val activeRuns: MutableStateFlow<Map<Uuid, AgentRunId>>, val api: PendingCancelApi,
        val resumeStore: MemoryResumeStore, val stopCancel: StoredResponseStopCancel,
        val scheduler: AgentTaskScheduler, val presenter: ChatRunPresenter,
        val settings: SettingsAggregator, val approval: ChatApprovalActions, val events: InMemoryAgentEventStore, val pendingStore: PendingMessageStore,
    ) {
        fun close() {
            runner.firstSettled.complete(Unit)
            api.release.complete(StoredResponseCancelResult.CancelFailed)
            coordinator.cleanup()
            presenter.cleanup()
            store.cleanup()
            queue.cleanup()
            scope.cancel()
        }
    }

    private class MemoryResumeStore : ResponseResumeStore {
        private var cursor: ResponseCursor? = ResponseCursor("stored-response", 2, "provider")
        override suspend fun save(runId: String, responseId: String, sequence: Long, providerId: String) {
            cursor = ResponseCursor(responseId, sequence, providerId)
        }
        override suspend fun load(runId: String): ResponseCursor? = cursor
        override suspend fun clear(runId: String) { cursor = null }
    }

    private class PendingCancelApi : StoredResponseApi {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<StoredResponseCancelResult>()
        override suspend fun cancel(providerSetting: ProviderSetting.OpenAI, responseId: String): StoredResponseCancelResult {
            entered.complete(Unit)
            return release.await()
        }
        override suspend fun fetchStatus(providerSetting: ProviderSetting.OpenAI, responseId: String): StoredResponseStatus = error("unused")
        override suspend fun streamStored(providerSetting: ProviderSetting.OpenAI, responseId: String, cursor: ResponseCursor?, store: ResponseResumeStore, runId: String): Flow<MessageChunk> = emptyFlow()
    }

    private class QueueRunner : AgentRunner {
        private val descriptor = AgentDescriptorId("chat_turn")
        val handles = mutableListOf<AgentRunHandle>()
        val turns = mutableListOf<ChatTurnInput>()
        private val snapshots = mutableMapOf<AgentRunId, MutableStateFlow<AgentRunSnapshot>>()
        val firstLaunched = CompletableDeferred<Unit>()
        val secondLaunched = CompletableDeferred<Unit>()
        val thirdLaunched = CompletableDeferred<Unit>()
        val firstSettlementEntered = CompletableDeferred<Unit>()
        val firstSettled = CompletableDeferred<Unit>()
        val cancelled = mutableListOf<AgentRunId>()
        var secondWireBeforeFirstSettled = false
        override fun <I : AgentInput> launch(descriptorId: AgentDescriptorId, input: I, requestedRunId: AgentRunId?): Result<AgentRunHandle> {
            val handle = AgentRunHandle(requestedRunId ?: AgentRunId("queue-run-${handles.size}"), descriptor)
            handles += handle
            turns += input as ChatTurnInput
            snapshots[handle.runId] = MutableStateFlow(AgentRunSnapshot(handle.runId, null, descriptor, RunStatus.RUNNING, 1, null))
            when (handles.size) {
                1 -> firstLaunched.complete(Unit)
                2 -> {
                    secondWireBeforeFirstSettled = !firstSettled.isCompleted
                    secondLaunched.complete(Unit)
                }
                3 -> thirdLaunched.complete(Unit)
            }
            return Result.success(handle)
        }
        override fun observe(runId: AgentRunId): StateFlow<AgentRunSnapshot> = snapshots.getValue(runId)
        override fun cancel(runId: AgentRunId) { cancelled += runId }
        override suspend fun awaitRunSettled(runId: AgentRunId) {
            if (handles.firstOrNull()?.runId == runId) {
                firstSettlementEntered.complete(Unit)
                firstSettled.await()
            }
        }
        override suspend fun listUnfinishedRuns(): List<AgentRunSnapshot> = snapshots.values.map { it.value }.filterNot { it.status.isTerminal }
        fun publish(index: Int, status: RunStatus, artifact: ChatTurnArtifact? = null) {
            val flow = snapshots.getValue(handles[index].runId)
            flow.value = flow.value.copy(status = status, artifact = artifact)
        }
    }
}
