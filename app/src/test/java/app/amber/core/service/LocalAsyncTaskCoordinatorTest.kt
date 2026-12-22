package app.amber.core.service

import app.amber.core.automation.mainChatScreenProjection
import app.amber.ai.ui.voiceCallTranscriptCallId
import app.amber.feature.voice.bindSpokenReply
import app.amber.feature.ui.pages.chat.mainTimelineNode
import android.content.ContextWrapper
import app.amber.agent.data.db.dao.ConversationCompactDAO
import app.amber.agent.data.db.dao.MessageNodeDAO
import app.amber.core.context.ConversationContextRepository
import app.amber.core.model.MessageNode
import app.amber.agent.data.db.fts.MessageFtsManager
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEphemeralInterjectionMessage
import app.amber.ai.ui.isVirtualScreenHandoffTrigger
import app.amber.core.agent.runtime.AgentDescriptorId
import app.amber.core.agent.runtime.AgentInput
import app.amber.core.agent.runtime.AgentRunHandle
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.agent.runtime.AgentRunSnapshot
import app.amber.core.agent.runtime.AgentRunner
import app.amber.core.agent.runtime.InMemoryAgentEventStore
import app.amber.core.agent.runtime.RunStatus
import app.amber.core.agent.runtime.adapter.LegacyRunScope
import app.amber.core.ai.GenerationChunk
import app.amber.core.ai.GenerationRunSession
import app.amber.core.ai.RunExecutionPhase
import app.amber.core.ai.RunKernel
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.Conversation
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.utils.JsonInstant
import app.amber.feature.bot.BOT_RELAY_HOP_METADATA_KEY
import app.amber.feature.bot.extractRelayHopFromMessages
import app.amber.feature.chat.api.ChatTurnInput
import app.amber.feature.chat.impl.ChatRunHooks
import app.amber.feature.chat.impl.ChatSession
import app.amber.feature.chat.impl.ChatSessionResolver
import app.amber.feature.chat.impl.ChatTurnAgent
import app.amber.feature.macgateway.CloudInputDisposition
import app.amber.feature.runtime.AgentLiveStatusNotifier
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.DurableRuntimeTestBase
import app.amber.feature.runtime.NotificationApprovalTokenRegistry
import app.amber.feature.runtime.RunOwnershipRegistry
import app.amber.feature.runtime.ToolInvocationContext
import app.amber.feature.task.AgentTaskScheduler
import app.amber.feature.task.AgentTaskStore
import app.amber.review.ReflectionFixture
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalAsyncTaskCoordinatorTest : DurableRuntimeTestBase() {
    @get:Rule val directory = TemporaryFolder()
    private val fixtures = mutableListOf<AsyncFixture>()

    @Before
    fun setMainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun closeFixtures() {
        fixtures.forEach { it.close() }
        Dispatchers.resetMain()
    }

    @Test
    fun `production sends before and during a delete stay durable without resurrecting its source`() = runBlocking {
        withTimeout(15_000) {
            val compactStarted = CompletableDeferred<Unit>()
            val resumeCompact = CompletableDeferred<Unit>()
            val writing = CompletableDeferred<Unit>()
            val finishWrite = CompletableDeferred<Unit>()
            val compacts = database.conversationCompactDao()
            val nodes = database.messageNodeDao()
            val fixture = createFixture(
                compactDao = object : ConversationCompactDAO by compacts {
                    override suspend fun deleteByConversation(conversationId: String) {
                        compactStarted.complete(Unit)
                        resumeCompact.await()
                        compacts.deleteByConversation(conversationId)
                    }
                },
                nodeDao = object : MessageNodeDAO by nodes {
                    override suspend fun deleteByConversation(conversationId: String) {
                        writing.complete(Unit)
                        finishWrite.await()
                        nodes.deleteByConversation(conversationId)
                    }
                },
            )
            val id = Uuid.random()
            val old = UIMessage.user("delete me")
            fixture.repo.insertConversation(Conversation.ofId(id).copy(messageNodes = listOf(MessageNode.of(old))))
            fixture.store.ensureInitialized(id)
            val deletion = async { fixture.editor.deleteMessage(id, old.id) }
            compactStarted.await()
            fun submit(text: String): List<Job> {
                val parent = fixture.scope.coroutineContext[Job]!!
                val before = parent.children.toSet()
                assertTrue(fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text(text)), answer = false))
                return parent.children.filterNot { it in before }.toList()
            }
            submit("before").forEach { it.join() }
            resumeCompact.complete(Unit)
            writing.await()
            val pending = submit("during")
            finishWrite.complete(Unit)
            deletion.await()
            pending.forEach { it.join() }
            val expected = listOf("before", "during").map { listOf(UIMessagePart.Text(it)) }
            assertEquals(expected, fixture.store.getConversationFlow(id).value.currentMessages.map { it.parts })
            assertEquals(expected, fixture.repo.getConversationById(id)!!.currentMessages.map { it.parts })
        }
    }

    @Test
    fun `relays queue behind same target and complete with their own anchored artifact`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 2)
            val target = Uuid.random()
            val other = Uuid.random()
            for (id in listOf(target, other)) {
                fixture.repo.insertConversation(Conversation.ofId(id))
                fixture.store.ensureInitialized(id)
            }
            val finish = CompletableDeferred<Unit>()
            fixture.runner.onTurn("current") { session ->
                finish.await()
                assertTrue(session.consumeSteerMessages().isEmpty())
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("original answer")))
            }
            val expected = UIMessage.assistant("relay answer")
            val parts = listOf(UIMessagePart.Text("进展如何", buildJsonObject { put(BOT_RELAY_HOP_METADATA_KEY, 2) }))
            fixture.runner.onTurn("进展如何") { session ->
                assertEquals(2, extractRelayHopFromMessages(session.messages))
                assertEquals("进展如何", session.messages.last().toText())
                emit(GenerationChunk.Messages(session.messages + expected))
            }

            fixture.coordinator.submitMessage(target, listOf(UIMessagePart.Text("current")))
            fixture.runner.awaitTurnStarted("current")
            val relay = fixture.coordinator.submitBotMessage(target, parts)
            assertTrue(relay.queued)
            val cancelled = fixture.coordinator.submitBotMessage(target, listOf(UIMessagePart.Text("cancel me")))
            val queued = fixture.coordinator.uiState.value.activeTasksForConversation(target.toString())
                .single { it.title == "cancel me" }
            assertTrue(fixture.coordinator.stopTask(target, queued.workItemId))
            assertNull(cancelled.completion.await())

            val parallel = fixture.coordinator.submitBotMessage(other, listOf(UIMessagePart.Text("elsewhere")))
            assertFalse(parallel.queued)
            assertNotNull(parallel.completion.await())
            assertFalse(relay.completion.isCompleted)
            finish.complete(Unit)

            val artifact = checkNotNull(relay.completion.await())
            val nodes = fixture.store.getConversationFlow(target).value.messageNodes
            assertEquals(nodes.single { it.currentMessage.toText() == "进展如何" }.id.toString(), artifact.producedInNode.value)
            assertEquals(expected.id.toString(), artifact.assistantMessageId)
        }
    }

    @Test
    fun `unmanaged dispatch keeps its tail until it releases the target`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture()
            val target = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(target))
            fixture.store.ensureInitialized(target)
            val external = Job()
            fixture.store.session(target).setJob(external)
            val relay = fixture.coordinator.submitBotMessage(target, listOf(UIMessagePart.Text("queued relay")))
            assertTrue(relay.queued)
            assertTrue(fixture.store.getConversationFlow(target).value.currentMessages.isEmpty())
            assertTrue(external.isActive)

            external.complete()
            val artifact = checkNotNull(relay.completion.await())
            val answer = fixture.store.getConversationFlow(target).value.currentMessages.last()
            assertEquals("Reply:queued relay", answer.toText())
            assertEquals(answer.id.toString(), artifact.assistantMessageId)
        }
    }

    @Test
    fun `approval resumes relay at original anchor and only delivers final artifact`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture()
            val target = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(target))
            fixture.store.ensureInitialized(target)
            // ask_user requires an answer. This case exercises an ordinary Approved decision.
            val pending = UIMessagePart.Tool("relay-approval", "web_search", """{"query":"test"}""",
                approvalState = ToolApprovalState.Pending)
            val finalAnswer = UIMessage.assistant("approved answer")
            var activations = 0
            fixture.runner.onTurn("ask for approval") { session ->
                if (++activations == 1) {
                    emit(GenerationChunk.Messages(session.messages + UIMessage(
                        role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("interim"), pending),
                    )))
                } else {
                    assertEquals(ToolApprovalState.Approved, session.messages.last().getTools().single().approvalState)
                    emit(GenerationChunk.Messages(session.messages + finalAnswer))
                }
            }
            val first = fixture.coordinator.submitBotMessage(target, listOf(UIMessagePart.Text("ask for approval")))
            fixture.runner.awaitTurnCompleted("ask for approval")
            assertFalse(first.completion.isCompleted)
            val second = fixture.coordinator.submitBotMessage(target, listOf(UIMessagePart.Text("next relay")))
            assertTrue(second.queued)
            val owner = checkNotNull(fixture.coordinator.pendingApprovalOwner(target, "relay-approval"))
            val approvals = ChatApprovalActions(context, JsonInstant, fixture.store)
            assertTrue(fixture.coordinator.applyManagedDecision(owner) {
                approvals.applyToolApprovalDecision(target, "relay-approval", true, "", null, screenTask = owner)
            })
            assertEquals(finalAnswer.id.toString(), first.completion.await()?.assistantMessageId)
            assertNotNull(second.completion.await())
            assertEquals(2, activations)
        }
    }

    @Test
    fun voiceStreamsStayHiddenFromFirstChunkButReachPlayback() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture()
            val id = Uuid.random()
            val written = UIMessage.assistant("显式交付")
            fixture.repo.insertConversation(Conversation.ofId(id).copy(messageNodes = listOf(MessageNode.of(written))))
            fixture.store.ensureInitialized(id)
            fixture.runner.onTurn("口语") { session ->
                val first = UIMessage.assistant("听")
                emit(GenerationChunk.Messages(session.messages + first))
                val nodes = fixture.store.getConversationFlow(id).value.messageNodes
                assertEquals(listOf(written.id), nodes.mapNotNull { it.mainTimelineNode()?.currentMessage?.id })
                emit(GenerationChunk.Messages(session.messages + first.copy(parts = listOf(UIMessagePart.Text("听见了")))))
            }
            val handle = fixture.coordinator.submitVoiceMessage(id, listOf(UIMessagePart.Text("口语")), "语音", "call-1") {}
            val result = checkNotNull(handle).awaitResult()
            assertEquals("听见了", result.text)
            assertFalse(result.producedVisibleTimelineReply)
            val messages = fixture.store.getConversationFlow(id).value.currentMessages
            assertEquals(listOf(null, "call-1", "call-1"), messages.map { it.voiceCallTranscriptCallId })
        }
    }

    @Test
    fun voiceDeliveryReportsLastFailedSendEvenAfterASuccess() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture()
            val target = Uuid.random()
            val visible = UIMessage.assistant("第一份资料")
            fixture.repo.insertConversation(Conversation.ofId(target).copy(messageNodes = listOf(MessageNode.of(visible))))
            fixture.store.ensureInitialized(target)
            fun send(id: String, receipt: String) = UIMessagePart.Tool(
                id, "send_to_chat", "{}", output = listOf(UIMessagePart.Text(receipt)),
            )
            fixture.runner.onTurn("send twice") { session ->
                val first = send("first", app.amber.feature.voice.voiceChatReceipt("sent", visible.id).toString())
                val second = send("second", app.amber.feature.voice.voiceChatReceipt("save_failed").toString())
                emit(GenerationChunk.Messages(session.messages + UIMessage(
                    role = MessageRole.ASSISTANT, parts = listOf(first, second),
                )))
            }
            val result = checkNotNull(fixture.coordinator.submitVoiceDelegation(target, "send twice", "two")).awaitResult()
            assertFalse(result.producedVisibleTimelineReply)
            assertEquals("未能发到对话。", result.text)
        }
    }

    @Test
    fun `paused voice delegation waiting for tool approval can be stopped by conversation stopTask and wakes awaitResult`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture()
            val target = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(target))
            fixture.store.ensureInitialized(target)
            val pending = UIMessagePart.Tool(
                toolCallId = "voice-approval-stop",
                toolName = "web_search",
                input = """{"query":"test"}""",
                approvalState = ToolApprovalState.Pending,
            )
            fixture.runner.onTurn("run voice tool") { session ->
                emit(
                    GenerationChunk.Messages(
                        session.messages + UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Text("准备执行"), pending),
                        )
                    )
                )
            }
            val handle = checkNotNull(
                fixture.coordinator.submitVoiceDelegation(
                    conversationId = target,
                    prompt = "run voice tool",
                    delegationItemId = "del_voice_pause",
                )
            )
            val awaitResult = kotlinx.coroutines.CompletableDeferred<VoiceDelegationResult>()
            val awaitJob = launch { awaitResult.complete(handle.awaitResult()) }
            fixture.runner.awaitTurnCompleted("run voice tool")
            fixture.coordinator.uiState.first {
                fixture.coordinator.pendingApprovalOwner(target, "voice-approval-stop")?.status == LocalTaskStatus.PAUSED
            }
            assertFalse(awaitResult.isCompleted)

            // Conversation-level stopTask (taskId = null) must stop a PAUSED voice task and release awaitResult
            assertTrue(fixture.coordinator.stopTask(target, null))
            val result = awaitResult.await()
            awaitJob.join()
            assertTrue(result.blockedOrFailed)
            assertFalse(result.awaitingApproval)
        }
    }

    @Test
    fun `paused voice delegation waits for resumed activation while approval is being persisted`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture()
            val target = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(target))
            fixture.store.ensureInitialized(target)
            val pending = UIMessagePart.Tool(
                toolCallId = "voice-approval-resume",
                toolName = "web_search",
                input = """{"query":"test"}""",
                approvalState = ToolApprovalState.Pending,
            )
            var activations = 0
            fixture.runner.onTurn("run voice tool") { session ->
                val message = if (++activations == 1) {
                    UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending))
                } else {
                    UIMessage.assistant("approved answer")
                }
                emit(GenerationChunk.Messages(session.messages + message))
            }
            val handle = checkNotNull(fixture.coordinator.submitVoiceDelegation(target, "run voice tool", "del_voice_resume"))
            fixture.runner.awaitTurnCompleted("run voice tool")
            val owner = checkNotNull(fixture.coordinator.pendingApprovalOwner(target, pending.toolCallId))
            val approvals = ChatApprovalActions(context, JsonInstant, fixture.store)
            lateinit var result: Deferred<VoiceDelegationResult>
            assertTrue(fixture.coordinator.applyManagedDecision(owner) {
                val decision = approvals.applyToolApprovalDecision(
                    target, pending.toolCallId, true, "", null, screenTask = owner,
                )
                assertTrue(decision.shouldResume)
                result = async(start = CoroutineStart.UNDISPATCHED) { handle.awaitResult() }
                assertFalse(result.isCompleted)
                decision
            })
            assertEquals("approved answer", result.await().text)
            assertEquals(2, activations)
        }
    }

    @Test
    fun `virtual worker exposes live status to main agent and hands off completion after interleaved chat`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 3)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.store.ensureInitialized(id)
            val ready = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var statusSeenByMainAgent: String? = null
            var handoffPromptSeen: String? = null
            fixture.runner.onTurn("翻笔记") { session ->
                val task = fixture.coordinator.uiState.value.activeTasksForConversation(id.toString()).single()
                fixture.coordinator.backgroundVirtualScreen(task.workItemId)
                val activity = UIMessage.assistant("查看下一页")
                emit(GenerationChunk.Messages(session.messages + activity))
                fixture.coordinator.updateTaskProgress(task.workItemId, "正在翻看第 3 页")
                ready.complete(Unit)
                finish.await()
                emit(GenerationChunk.Messages(session.messages + activity + UIMessage.assistant("整理好了：共找到 3 条要点")))
            }
            fixture.runner.onTurn("现在进展如何？") { session ->
                val summaries = fixture.coordinator.activeBackgroundScreenSummaries(id)
                statusSeenByMainAgent = formatBackgroundScreenStatusContext(summaries)
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("后台还在翻笔记，目前正在翻看第 3 页。")))
            }
            fixture.runner.onPredicateTurn("handoff") { userText, session ->
                if (!userText.contains("【后台虚拟屏任务汇报】")) return@onPredicateTurn false
                handoffPromptSeen = userText
                assertTrue(session.messages.any { it.toText().contains("后台还在翻笔记") })
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("翻笔记刚跑完，我把 3 条要点汇报给你了。")))
                true
            }

            assertTrue(fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text("翻笔记"))))
            ready.await()
            val background = fixture.coordinator.uiState.value.activeTasksForConversation(id.toString()).single()
            assertEquals(VIRTUAL_SCREEN_EXECUTOR, background.executorKind)
            assertNull(fixture.store.session(id).getJob())

            // Main agent stays unblocked and receives live background virtual-screen status summary.
            assertTrue(fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text("现在进展如何？"))))
            fixture.runner.awaitTurnCompleted("现在进展如何？")
            assertTrue(statusSeenByMainAgent.orEmpty().contains("<background_virtual_screen_status>"))
            assertTrue(statusSeenByMainAgent.orEmpty().contains("翻笔记"))
            assertTrue(statusSeenByMainAgent.orEmpty().contains("正在翻看第 3 页"))

            val live = fixture.store.getConversationFlow(id).value.currentMessages
            assertTrue(live.any { it.toText() == "后台还在翻笔记，目前正在翻看第 3 页。" })
            assertNull(live.single { it.toText() == "查看下一页" }.mainChatScreenProjection(true))

            // When the background virtual screen finishes after interleaved chat, it hands off cleanly
            // to the main agent at the bottom without duplicating the buried raw bubble.
            finish.complete(Unit)
            fixture.runner.awaitTurnCompleted("翻笔记")
            fixture.runner.awaitPredicateCompleted("handoff")
            fixture.coordinator.awaitTaskSettledByTitle("汇报：翻笔记")

            assertTrue(handoffPromptSeen.orEmpty().contains("整理好了：共找到 3 条要点"))
            val stored = fixture.store.getConversationFlow(id).value.currentMessages
            val visibleTimeline = stored.mapNotNull { it.mainChatScreenProjection(true)?.toText() }
            assertEquals(
                listOf("翻笔记", "现在进展如何？", "后台还在翻笔记，目前正在翻看第 3 页。", "翻笔记刚跑完，我把 3 条要点汇报给你了。"),
                visibleTimeline,
            )
            // Handoff trigger is hidden on UI timeline, and compacted on subsequent model turns.
            val handoffTrigger = stored.single { it.isVirtualScreenHandoffTrigger }
            assertNull(handoffTrigger.mainChatScreenProjection(showPending = true))
            assertEquals(
                "后台虚拟屏任务「翻笔记」已完成。",
                handoffTrigger.mainChatScreenProjection(showPending = false)?.toText(),
            )
        }
    }

    @Test
    fun `virtual worker without interleaved chat finishes in place without duplicate handoff`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 3)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.store.ensureInitialized(id)
            var handoffTriggered = false
            fixture.runner.onTurn("直接查完") { session ->
                val task = fixture.coordinator.uiState.value.activeTasksForConversation(id.toString()).single()
                fixture.coordinator.backgroundVirtualScreen(task.workItemId)
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("查完直接给你")))
            }
            fixture.runner.onPredicateTurn("unexpected-handoff") { userText, _ ->
                if (!userText.contains("【后台虚拟屏任务汇报】")) return@onPredicateTurn false
                handoffTriggered = true
                true
            }
            assertTrue(fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text("直接查完"))))
            fixture.runner.awaitTurnCompleted("直接查完")

            val stored = fixture.store.getConversationFlow(id).value.currentMessages
            assertFalse("Single-stream virtual screen completion must not spawn a duplicate handoff turn", handoffTriggered)
            assertTrue(stored.none { it.isVirtualScreenHandoffTrigger })
            assertEquals(
                listOf("直接查完", "查完直接给你"),
                stored.mapNotNull { it.mainChatScreenProjection(true)?.toText() },
            )
        }
    }

    @Test
    fun `virtual screen completion handoff waits for active foreground turn to settle`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 3)
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.store.ensureInitialized(id)
            val screenReady = CompletableDeferred<Unit>()
            val screenFinish = CompletableDeferred<Unit>()
            val foregroundStarted = CompletableDeferred<Unit>()
            val foregroundFinish = CompletableDeferred<Unit>()
            var handoffSawForegroundReply = false

            fixture.runner.onTurn("搜小红书") { session ->
                val task = fixture.coordinator.uiState.value.activeTasksForConversation(id.toString()).single()
                fixture.coordinator.backgroundVirtualScreen(task.workItemId)
                screenReady.complete(Unit)
                screenFinish.await()
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("小红书口碑：手感圆润")))
            }
            fixture.runner.onTurn("先搭对比表") { session ->
                foregroundStarted.complete(Unit)
                foregroundFinish.await()
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("对比表框架已搭好")))
            }
            fixture.runner.onPredicateTurn("table-handoff") { userText, session ->
                if (!userText.contains("【后台虚拟屏任务汇报】")) return@onPredicateTurn false
                handoffSawForegroundReply = session.messages.any { it.toText() == "对比表框架已搭好" }
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("已把小红书口碑填进对比表")))
                true
            }

            assertTrue(fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text("搜小红书"))))
            screenReady.await()
            assertTrue(fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text("先搭对比表"))))
            foregroundStarted.await()

            // Virtual screen finishes while the foreground turn is still in flight.
            screenFinish.complete(Unit)
            fixture.runner.awaitTurnCompleted("搜小红书")
            // Now let the foreground turn finish -> handoff runs after it and sees the table reply.
            foregroundFinish.complete(Unit)
            fixture.runner.awaitTurnCompleted("先搭对比表")
            fixture.runner.awaitPredicateCompleted("table-handoff")
            fixture.coordinator.awaitTaskSettledByTitle("汇报：搜小红书")

            assertTrue("Handoff must see the foreground reply before synthesizing", handoffSawForegroundReply)
            val visibleTimeline = fixture.store.getConversationFlow(id).value.currentMessages
                .mapNotNull { it.mainChatScreenProjection(true)?.toText() }
            assertEquals(
                listOf("搜小红书", "先搭对比表", "对比表框架已搭好", "已把小红书口碑填进对比表"),
                visibleTimeline,
            )
        }
    }

    @Test
    fun `virtual screen approval resumes only its owner after an intervening chat turn`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture()
            val id = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(id))
            fixture.store.ensureInitialized(id)
            val pending = UIMessagePart.Tool("open-screen", "screen_open_app",
                """{"display_mode":"virtual","package_name":"example.target"}""", approvalState = ToolApprovalState.Pending)
            var activations = 0
            fixture.runner.onTurn("打开虚拟屏") { session ->
                activations++
                if (activations == 1) {
                    emit(GenerationChunk.Messages(session.messages + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending))))
                } else {
                    assertEquals(ToolApprovalState.Approved, session.messages.last().getTools().single().approvalState)
                    assertTrue(session.messages.none { it.toText() == "另一件事" })
                    emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("已打开")))
                }
            }
            fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text("打开虚拟屏")))
            fixture.runner.awaitTurnCompleted("打开虚拟屏")
            fixture.coordinator.submitMessage(id, listOf(UIMessagePart.Text("另一件事")))
            fixture.runner.awaitTurnCompleted("另一件事")
            val task = checkNotNull(fixture.coordinator.pendingApprovalOwner(id, "open-screen"))
            val approvals = ChatApprovalActions(context, JsonInstant, fixture.store)
            assertTrue(fixture.coordinator.applyManagedDecision(task) {
                approvals.applyToolApprovalDecision(id, "open-screen", true, "", null, screenTask = task)
            })
            fixture.coordinator.awaitTaskSettledByTitle("打开虚拟屏")
            assertEquals(2, activations)
            assertEquals(1, fixture.store.getConversationFlow(id).value.currentMessages.count { it.toText() == "已打开" })
            assertNull(fixture.coordinator.pendingApprovalOwner(id, "open-screen"))
            assertTrue(approvals.trustedToolNames(id).isEmpty())
        }
    }

    @Test
    fun `same conversation task B starts and answers immediately while task A is still running`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 3)
            val convId = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(convId))
            fixture.store.ensureInitialized(convId)

            val taskARunGate = CompletableDeferred<Unit>()
            fixture.runner.onTurn("Question A") { session ->
                session.interjectionController?.onPhaseChanged(
                    phase = RunExecutionPhase.EXECUTING_TOOLS,
                    activeToolName = "web_search",
                    completedToolCount = 0,
                )
                val streamingAssistantA = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "tool-a-1",
                            toolName = "web_search",
                            input = """{"q":"A"}""",
                            approvalState = ToolApprovalState.Auto,
                        ),
                    ),
                )
                emit(
                    GenerationChunk.Messages(
                        session.messages + streamingAssistantA,
                    ),
                )
                taskARunGate.await()
                val steer = session.consumeSteerMessages()
                emit(
                    GenerationChunk.Messages(
                        session.messages + steer + streamingAssistantA.copy(
                            parts = listOf(UIMessagePart.Text("Answer A final")),
                        ),
                    ),
                )
            }
            fixture.runner.onTurn("Question B") { session ->
                emit(
                    GenerationChunk.Messages(
                        session.messages + UIMessage.assistant("Answer B immediate"),
                    ),
                )
            }

            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("Question A"))))
            fixture.runner.awaitTurnStarted("Question A")

            // While Task A is still running (blocked on taskARunGate), send Question B.
            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("Question B"))))
            fixture.runner.awaitTurnCompleted("Question B")

            // Task B has already answered while Task A is still active!
            val activeTasksMidFlight = fixture.coordinator.uiState.value.activeTasksForConversation(convId.toString())
            assertEquals(1, activeTasksMidFlight.size)
            assertEquals("Question A", activeTasksMidFlight.single().title)

            val midMessages = fixture.store.getConversationFlow(convId).value.currentMessages.map { it.toText() }
            assertTrue("Answer B must already be in conversation before A finishes", midMessages.contains("Answer B immediate"))

            // Now let Task A finish: its final answer lands at Task A's position (before Question B).
            taskARunGate.complete(Unit)
            fixture.runner.awaitTurnCompleted("Question A")

            val finalMessages = fixture.store.getConversationFlow(convId).value.currentMessages.map { it.toText() }
            assertEquals(
                listOf("Question A", "Answer A final", "Question B", "Answer B immediate"),
                finalMessages,
            )
        }
    }

    @Test
    fun `normal message starts new task while explicitly selected task consumes followup at next reasoning boundary`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 3)
            val convId = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(convId))
            fixture.store.ensureInitialized(convId)

            val step1Barrier = CompletableDeferred<Unit>()
            fixture.runner.onTurn("Task A") { session ->
                val step1Assistant = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("Step 1 thinking")),
                )
                emit(GenerationChunk.Messages(session.messages + step1Assistant))
                step1Barrier.await()
                // Next reasoning boundary drains Task A's followup queue
                val followups = session.consumeSteerMessages()
                val followupTexts = followups.joinToString(",") { it.toText() }
                val step2Assistant = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("Answer A with followup: $followupTexts")),
                )
                emit(GenerationChunk.Messages(session.messages + step1Assistant + followups + step2Assistant))
            }

            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("Task A"))))
            fixture.runner.awaitTurnStarted("Task A")
            val taskAId = fixture.coordinator.uiState.value
                .activeTasksForConversation(convId.toString())
                .single()
                .workItemId

            // Explicit selection of Task A routes the next submission as a followup to Task A
            fixture.coordinator.selectFollowupTarget(convId, taskAId)
            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("Extra constraint X"))))

            // Before reasoning boundary: disposition is RECEIVED, and no second task was created
            assertEquals(1, fixture.coordinator.uiState.value.activeTasksForConversation(convId.toString()).size)
            val receivedSub = fixture.coordinator.uiState.value.submissionsForConversation(convId.toString()).single()
            assertEquals(CloudInputDisposition.RECEIVED, receivedSub.state)
            assertEquals(taskAId, receivedSub.targetWorkItemId)

            // Release reasoning boundary -> Task A consumes the followup -> disposition becomes CONSUMED
            step1Barrier.complete(Unit)
            fixture.runner.awaitTurnCompleted("Task A")

            val consumedSub = fixture.coordinator.uiState.value.submissionsForConversation(convId.toString()).single()
            assertEquals(CloudInputDisposition.CONSUMED, consumedSub.state)

            val texts = fixture.store.getConversationFlow(convId).value.currentMessages.map { it.toText() }
            assertTrue(texts.contains("Extra constraint X"))
            assertTrue(texts.contains("Answer A with followup: Extra constraint X"))
        }
    }

    @Test
    fun `stopping task A only stops A cancels unconsumed followups and updates progress in place`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 3)
            val convId = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(convId))
            fixture.store.ensureInitialized(convId)

            val hangA = CompletableDeferred<Unit>()
            val hangB = CompletableDeferred<Unit>()
            val partialIdA = Uuid.random()

            fixture.runner.onTurn("Task A") { session ->
                session.interjectionController?.onPhaseChanged(
                    phase = RunExecutionPhase.EXECUTING_TOOLS,
                    activeToolName = "search_docs",
                    completedToolCount = 0,
                )
                emit(
                    GenerationChunk.Messages(
                        session.messages + UIMessage(
                            id = partialIdA,
                            role = MessageRole.ASSISTANT,
                            parts = listOf(
                                UIMessagePart.Text("Partial A"),
                                UIMessagePart.Tool(
                                    toolCallId = "call-a",
                                    toolName = "search_docs",
                                    input = "{}",
                                    approvalState = ToolApprovalState.Auto,
                                ),
                            ),
                        ),
                    ),
                )
                hangA.await()
            }
            fixture.runner.onTurn("Task B") { session ->
                hangB.await()
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("Completed B")))
            }

            fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("Task A")))
            fixture.runner.awaitTurnStarted("Task A")
            fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("Task B")))
            fixture.runner.awaitTurnStarted("Task B")

            val tasks = fixture.coordinator.uiState.value.activeTasksForConversation(convId.toString())
            assertEquals(2, tasks.size)
            val taskA = tasks.first { it.title == "Task A" }
            val taskB = tasks.first { it.title == "Task B" }

            // Verify single-line in-place progress update on Task A uses plain language (never "执行工具" or raw tool name)
            assertEquals("正在帮你查资料", taskA.progressText)
            assertFalse(taskA.progressText.orEmpty().contains("执行工具"))
            assertFalse(taskA.progressText.orEmpty().contains("search_docs"))
            fixture.coordinator.updateTaskProgress(taskA.workItemId, "读取文件：README.md\n第二行忽略")
            val updatedTaskA = fixture.coordinator.uiState.value
                .activeTasksForConversation(convId.toString())
                .first { it.workItemId == taskA.workItemId }
            assertEquals("读取文件：README.md", updatedTaskA.progressText)
            assertEquals(2, fixture.coordinator.uiState.value.activeTasksForConversation(convId.toString()).size)

            // Queue a followup to Task A, then stop Task A before it reaches a reasoning boundary
            fixture.coordinator.submitFollowup(convId, taskA.workItemId, listOf(UIMessagePart.Text("Never consumed")))
            assertEquals(
                CloudInputDisposition.RECEIVED,
                fixture.coordinator.uiState.value.submissionsForConversation(convId.toString()).single().state,
            )

            // Stop ONLY Task A
            assertTrue(fixture.coordinator.stopTask(convId, taskA.workItemId))

            // Unconsumed followup is marked CANCELLED, Task B is still active!
            assertEquals(
                CloudInputDisposition.CANCELLED,
                fixture.coordinator.uiState.value.submissionsForConversation(convId.toString()).single().state,
            )
            val remainingActive = fixture.coordinator.uiState.value.activeTasksForConversation(convId.toString())
            assertEquals(listOf(taskB.workItemId), remainingActive.map { it.workItemId })

            // Let Task B finish normally
            hangB.complete(Unit)
            fixture.runner.awaitTurnCompleted("Task B")

            val finalNodes = fixture.store.getConversationFlow(convId).value.messageNodes
            assertEquals(
                listOf("Task A", "Partial A", "Task B", "Completed B"),
                finalNodes.map { it.currentMessage.toText().trim() },
            )
            val settledMessageA = finalNodes[1].currentMessage
            assertTrue(settledMessageA.annotations.any { it is UIMessageAnnotation.GenerationInterrupted })
            assertTrue(settledMessageA.getTools().single().isExecuted)
        }
    }

    @Test
    fun `different conversations run concurrently without blocking and respect small concurrency cap`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 2)
            val conv1 = Uuid.random()
            val conv2 = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(conv1))
            fixture.repo.insertConversation(Conversation.ofId(conv2))
            fixture.store.ensureInitialized(conv1)
            fixture.store.ensureInitialized(conv2)

            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()

            fixture.runner.onTurn("Conv1 Task1") { session ->
                gate1.await()
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("Conv1 Reply1")))
            }
            fixture.runner.onTurn("Conv2 Task2") { session ->
                gate2.await()
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("Conv2 Reply2")))
            }
            fixture.runner.onTurn("新任务：Conv1 Task3 Queued") { session ->
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("Conv1 Reply3")))
            }

            // Submit Task 1 in conv1 and Task 2 in conv2 -> both run immediately (cap = 2)
            fixture.coordinator.submitMessage(conv1, listOf(UIMessagePart.Text("Conv1 Task1")))
            fixture.coordinator.submitMessage(conv2, listOf(UIMessagePart.Text("Conv2 Task2")))
            fixture.runner.awaitTurnStarted("Conv1 Task1")
            fixture.runner.awaitTurnStarted("Conv2 Task2")

            // Submit explicit new Task 3 in conv1 -> exceeds cap = 2, so it enters QUEUED state waiting for a slot
            fixture.coordinator.submitMessage(conv1, listOf(UIMessagePart.Text("新任务：Conv1 Task3 Queued")))
            val conv1TasksWhileFull = fixture.coordinator.uiState.value.activeTasksForConversation(conv1.toString())
            assertEquals(2, conv1TasksWhileFull.size)
            val queuedTask = conv1TasksWhileFull.first { it.title == "新任务：Conv1 Task3 Queued" }
            assertEquals("queued", queuedTask.outcome)
            assertTrue(queuedTask.progressText.orEmpty().contains("槽位"))

            // Finish Task 2 in conv2 -> frees a slot -> Task 3 in conv1 automatically dequeues and completes!
            gate2.complete(Unit)
            fixture.runner.awaitTurnCompleted("Conv2 Task2")
            fixture.runner.awaitTurnCompleted("新任务：Conv1 Task3 Queued")

            gate1.complete(Unit)
            fixture.runner.awaitTurnCompleted("Conv1 Task1")

            assertEquals(
                listOf("Conv2 Task2", "Conv2 Reply2"),
                fixture.store.getConversationFlow(conv2).value.currentMessages.map { it.toText() },
            )
            assertEquals(
                listOf("Conv1 Task1", "Conv1 Reply1", "新任务：Conv1 Task3 Queued", "Conv1 Reply3"),
                fixture.store.getConversationFlow(conv1).value.currentMessages.map { it.toText() },
            )
        }
    }

    @Test
    fun `cold start recovery marks unfinished and queued tasks interrupted at their anchor positions`() = runBlocking {
        withTimeout(15_000) {
            val recoveryFile = File(directory.newFolder(), "local_async_tasks_recovery.json")
            val fixture1 = createFixture(maxConcurrentTasks = 1, recoveryFile = recoveryFile)
            val convId = Uuid.random()
            fixture1.repo.insertConversation(Conversation.ofId(convId))
            fixture1.store.ensureInitialized(convId)

            val neverFinish = CompletableDeferred<Unit>()
            val firstChunkMerged = CompletableDeferred<Unit>()
            fixture1.runner.onTurn("Running before kill") { session ->
                emit(
                    GenerationChunk.Messages(
                        session.messages + UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Text("Half streamed before OS kill")),
                        ),
                    ),
                )
                firstChunkMerged.complete(Unit)
                neverFinish.await()
            }

            // Task 1 starts running; explicit new Task 2 queues behind it (maxConcurrentTasks = 1)
            fixture1.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("Running before kill")))
            fixture1.runner.awaitTurnStarted("Running before kill")
            firstChunkMerged.await()
            fixture1.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("新任务：Queued before kill")))
            fixture1.store.getConversationFlow(convId).first { conv ->
                conv.messageNodes.any { it.currentMessage.toText() == "新任务：Queued before kill" }
            }
            fixture1.coordinator.awaitRecoverySnapshotFlushed()

            assertTrue("Recovery snapshot file must exist while tasks are active/queued", recoveryFile.exists())

            // Simulate OS process death and app reopen with a fresh coordinator reading the recovery file
            val fixture2 = createFixture(
                maxConcurrentTasks = 2,
                recoveryFile = recoveryFile,
                sharedStore = fixture1.store,
                sharedRepo = fixture1.repo,
            )
            fixture2.coordinator.recoverInterruptedTasks()

            assertFalse("Recovery file should be cleaned up after recovery", recoveryFile.exists())
            val recoveredNodes = fixture2.store.getConversationFlow(convId).value.messageNodes
            assertEquals(4, recoveredNodes.size)
            assertEquals("Running before kill", recoveredNodes[0].currentMessage.toText())
            assertTrue(
                recoveredNodes[1].currentMessage.annotations.any { it is UIMessageAnnotation.GenerationInterrupted },
            )
            assertEquals("新任务：Queued before kill", recoveredNodes[2].currentMessage.toText())
            assertTrue(
                recoveredNodes[3].currentMessage.annotations.any { it is UIMessageAnnotation.GenerationInterrupted },
            )
            neverFinish.complete(Unit)
            fixture1.runner.awaitTurnCompleted("Running before kill")
        }
    }

    @Test
    fun `deriveLocalTaskSingleLineProgress uses natural human wording and never leaks tool names or robotic prefixes`() {
        val proseReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("宝宝，赵大哥首选大葱蘸甜面酱！热乎大饼抹一勺酱")),
        )
        assertEquals("正在整理回复", deriveLocalTaskSingleLineProgress(proseReply))

        val reasoningReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning(reasoning = "先回忆宋朝饮食习惯，再组织幽默回复", finishedAt = null)),
        )
        assertEquals("正在思考…", deriveLocalTaskSingleLineProgress(reasoningReply))

        val runningToolReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("已经开始查资料"),
                UIMessagePart.Tool(
                    toolCallId = "tool-1",
                    toolName = "web_search",
                    input = "{}",
                    approvalState = ToolApprovalState.Auto,
                ),
            ),
        )
        val runningToolStatus = deriveLocalTaskSingleLineProgress(runningToolReply).orEmpty()
        assertEquals("正在帮你查资料", runningToolStatus)
        assertFalse(runningToolStatus.contains("执行工具"))
        assertFalse(runningToolStatus.contains("web_search"))

        val virtualScreenWithIntent = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "tool-vd-1",
                    toolName = "screen_read_ui",
                    input = """{"display_title":"正在翻看消息"}""",
                    approvalState = ToolApprovalState.Auto,
                ),
            ),
        )
        assertEquals("正在翻看消息", deriveLocalTaskSingleLineProgress(virtualScreenWithIntent))

        val virtualScreenFallback = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "tool-vd-2",
                    toolName = "screen_swipe",
                    input = "{}",
                    approvalState = ToolApprovalState.Auto,
                ),
            ),
        )
        val swipeStatus = deriveLocalTaskSingleLineProgress(virtualScreenFallback).orEmpty()
        assertEquals("正在往下翻看看", swipeStatus)
        assertFalse(swipeStatus.contains("执行工具"))
        assertFalse(swipeStatus.contains("screen_swipe"))

        val pendingToolReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "tool-2",
                    toolName = "run_shell",
                    input = "{}",
                    approvalState = ToolApprovalState.Pending,
                ),
            ),
        )
        val pendingStatus = deriveLocalTaskSingleLineProgress(pendingToolReply).orEmpty()
        assertEquals("等你确认一下…", pendingStatus)
        assertFalse(pendingStatus.contains("等待工具审批"))
        assertFalse(pendingStatus.contains("run_shell"))

        // Last-mile guard strips upstream robotic prefixes too.
        assertEquals("正在看看页面内容", sanitizeSingleLineStatusText("执行工具：screen_read_ui"))
        assertEquals("等你确认一下…", sanitizeSingleLineStatusText("等待工具审批：screen_click"))
    }

    @Test
    fun `streaming assistant text keeps concise status without leaking body prose and preserves explicit processingStatus`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(maxConcurrentTasks = 3)
            val convId = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(convId))
            fixture.store.ensureInitialized(convId)

            val proseGate = CompletableDeferred<Unit>()
            val statusGate = CompletableDeferred<Unit>()
            val finishGate = CompletableDeferred<Unit>()

            fixture.runner.onTurn("大饼卷啥") { session ->
                emit(
                    GenerationChunk.Messages(
                        session.messages + UIMessage.assistant("宝宝，赵大哥首选大葱蘸甜面酱！热乎大饼抹一勺酱"),
                    ),
                )
                proseGate.complete(Unit)
                statusGate.await()
                session.processingStatus.value = "正在识别图片…"
                emit(
                    GenerationChunk.Messages(
                        session.messages + UIMessage.assistant("宝宝，赵大哥首选大葱蘸甜面酱！热乎大饼抹一勺酱，再夹两片酱牛肉"),
                    ),
                )
                finishGate.await()
            }

            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("大饼卷啥"))))
            proseGate.await()

            val activeTask = fixture.coordinator.uiState.value
                .activeTasksForConversation(convId.toString())
                .single()
            assertEquals("正在整理回复", activeTask.progressText)
            assertFalse(activeTask.progressText.orEmpty().contains("大葱"))

            statusGate.complete(Unit)
            val ocrStatus = fixture.coordinator.uiState.first { state ->
                state.activeTasksForConversation(convId.toString()).singleOrNull()?.progressText == "正在识别图片…"
            }.activeTasksForConversation(convId.toString()).single().progressText
            assertEquals("正在识别图片…", ocrStatus)

            finishGate.complete(Unit)
            fixture.runner.awaitTurnCompleted("大饼卷啥")
        }
    }

    @Test
    fun `tool-less mid-run followup steers silently without robotic ack bubble and refreshes living status`() = runBlocking {
        withTimeout(15_000) {
            val livingGenerator = PersonaLivingStatusGenerator(
                client = PersonaLivingStatusClient { _, prompt, _ ->
                    if (prompt.contains("用户刚刚追加：") && prompt.contains("快点哄我")) "在哄着呢" else "这就来啦"
                },
                appendDebounceMs = 20L,
            )
            val fixture = createFixture(
                maxConcurrentTasks = 3,
                livingStatusGenerator = livingGenerator,
            )
            val convId = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(convId))
            fixture.store.ensureInitialized(convId)

            val barrier = CompletableDeferred<Unit>()
            fixture.runner.onTurn("赵大哥赵大哥") { session ->
                barrier.await()
                val steers = session.consumeSteerMessages()
                emit(
                    GenerationChunk.Messages(
                        session.messages + steers + UIMessage.assistant("来啦来啦，这就好好哄你。"),
                    ),
                )
            }

            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("赵大哥赵大哥"))))
            fixture.runner.awaitTurnStarted("赵大哥赵大哥")
            fixture.coordinator.uiState.first { state ->
                state.activeTasksForConversation(convId.toString()).singleOrNull()?.progressText == "这就来啦"
            }

            // Send ordinary mid-run followup while no tool is executing -> must steer silently, no steer_ack/status_reply
            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("快点哄我"))))
            fixture.coordinator.uiState.first { state ->
                state.activeTasksForConversation(convId.toString()).singleOrNull()?.progressText == "在哄着呢"
            }
            assertEquals(1, fixture.coordinator.uiState.value.activeTasksForConversation(convId.toString()).size)

            val midMessages = fixture.store.getConversationFlow(convId).value.currentMessages
            assertTrue(
                "No robotic steer_ack or status_reply bubble may be inserted during pure chat",
                midMessages.none { it.isEphemeralInterjectionMessage },
            )

            barrier.complete(Unit)
            fixture.runner.awaitTurnCompleted("赵大哥赵大哥")

            val finalMessages = fixture.store.getConversationFlow(convId).value.currentMessages
            assertTrue(finalMessages.none { it.isEphemeralInterjectionMessage })
            assertEquals(
                listOf("赵大哥赵大哥", "快点哄我", "来啦来啦，这就好好哄你。"),
                finalMessages.map { it.toText() },
            )
        }
    }

    @Test
    fun `terminal task eviction trims oldest completed tasks and associated index and submission entries`() = runBlocking {
        withTimeout(15_000) {
            val fixture = createFixture(
                maxConcurrentTasks = 1,
                maxRetainedTerminalTasks = 3,
            )
            val convId = Uuid.random()
            fixture.repo.insertConversation(Conversation.ofId(convId))
            fixture.store.ensureInitialized(convId)

            val gate1 = CompletableDeferred<Unit>()
            fixture.runner.onTurn("EvictTask-1") { session ->
                gate1.await()
                val steer = session.consumeSteerMessages()
                emit(GenerationChunk.Messages(session.messages + steer + UIMessage.assistant("Done 1")))
            }
            assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text("EvictTask-1"))))
            fixture.runner.awaitTurnStarted("EvictTask-1")
            val task1Id = fixture.coordinator.uiState.value.activeTasksForConversation(convId.toString()).single().workItemId
            assertTrue(fixture.coordinator.submitFollowup(convId, task1Id, listOf(UIMessagePart.Text("Followup 1"))))
            gate1.complete(Unit)
            fixture.runner.awaitTurnCompleted("EvictTask-1")
            fixture.coordinator.awaitTaskSettledByTitle("EvictTask-1")

            for (i in 2..5) {
                val title = "EvictTask-$i"
                assertTrue(fixture.coordinator.submitMessage(convId, listOf(UIMessagePart.Text(title))))
                fixture.runner.awaitTurnCompleted(title)
                fixture.coordinator.awaitTaskSettledByTitle(title)
            }

            val stats = fixture.coordinator.retentionStats()
            assertEquals(3, stats.taskCount)
            assertEquals(3, stats.nodeIndexCount)
            assertEquals(3, stats.runIndexCount)
            assertEquals(0, stats.submissionMapCount)
            assertEquals(0, stats.submissionOrderCount)
            assertEquals(
                listOf("EvictTask-3", "EvictTask-4", "EvictTask-5"),
                fixture.coordinator.uiState.value.tasks.map { it.title },
            )
        }
    }

    private fun createFixture(
        maxConcurrentTasks: Int = 3,
        recoveryFile: File = File(directory.newFolder(), "recovery.json"),
        sharedStore: ConversationStore? = null,
        sharedRepo: ConversationRepository? = null,
        compactDao: ConversationCompactDAO = database.conversationCompactDao(),
        nodeDao: MessageNodeDAO = database.messageNodeDao(),
        livingStatusGenerator: PersonaLivingStatusGenerator = PersonaLivingStatusGenerator(),
        maxRetainedTerminalTasks: Int = DEFAULT_MAX_RETAINED_TERMINAL_TASKS,
    ): AsyncFixture {
        val root = directory.newFolder()
        val fileContext = object : ContextWrapper(context) { override fun getFilesDir() = root }
        val scope = AppScope()
        val files = FilesManager(fileContext, FilesRepository(database.managedFileDao()), scope)
        val repo = sharedRepo ?: ConversationRepository(
            database.conversationDao(),
            nodeDao,
            database.messageStatsDao(),
            database.favoriteDao(),
            database,
            files,
            MessageFtsManager(database),
        )
        val model = Model(modelId = "test-model", abilities = listOf(ModelAbility.TOOL))
        val initialSettings = Settings(
            chatModelId = model.id,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
        )
        val settings = ReflectionFixture.allocate<SettingsAggregator>()
        ReflectionFixture.set(
            settings,
            "_settingsFlow",
            MutableStateFlow(
                initialSettings.copy(
                    agentRuntime = initialSettings.agentRuntime.copy(
                        enableLiveStatusNotification = false,
                        keepGenerationAliveInBackground = false,
                    ),
                ),
            ),
        )
        val pendingStore = PendingMessageStore(fileContext, JsonInstant)
        val queue = PendingMessageQueue(scope, pendingStore)
        val errors = ChatErrorStore()
        val store = sharedStore ?: ConversationStore(repo, settings, scope, files, queue, errors)
        val scheduler = AgentTaskScheduler(AgentTaskStore(fileContext, Json, loadDispatcher = Dispatchers.Unconfined))
        val presenter = ChatRunPresenter(
            fileContext,
            scope,
            AgentToolActivityStore(),
            AgentLiveStatusNotifier(context, NotificationApprovalTokenRegistry()),
            scheduler,
        )
        val events = InMemoryAgentEventStore()
        val ownership = RunOwnershipRegistry()
        val runner = ScriptedTurnRunner(scope, store)
        val parallelTriager = LiveInterjectionTriager(
            auxiliaryClient = LiveInterjectionAuxiliaryClient { _, _, _ ->
                """{"intent":"independent_new_task","reply":""}"""
            },
        )
        val coordinator = LocalAsyncTaskCoordinator(
            context = fileContext,
            appScope = scope,
            settingsStore = settings,
            conversationStore = store,
            userInputPreprocessor = UserInputPreprocessor(settings),
            runPresenter = presenter,
            agentRunner = runner,
            agentEventStore = events,
            runTerminalStore = runTerminalStore,
            runOwnershipRegistry = ownership,
            maxConcurrentTasks = maxConcurrentTasks,
            recoveryFileOverride = recoveryFile,
            liveInterjectionTriager = parallelTriager,
            personaLivingStatusGenerator = livingStatusGenerator,
            maxRetainedTerminalTasks = maxRetainedTerminalTasks,
        )
        runner.coordinator = coordinator
        val editor = ConversationEditor(
            fileContext, store, ConversationContextRepository(compactDao, database.conversationContextEventDao(), repo),
            UserInputPreprocessor(settings), files,
        )
        return AsyncFixture(coordinator, store, repo, scope, runner, presenter, queue, editor).also(fixtures::add)
    }

    private class AsyncFixture(
        val coordinator: LocalAsyncTaskCoordinator,
        val store: ConversationStore,
        val repo: ConversationRepository,
        val scope: AppScope,
        val runner: ScriptedTurnRunner,
        val presenter: ChatRunPresenter,
        val queue: PendingMessageQueue,
        val editor: ConversationEditor,
    ) {
        fun close() {
            presenter.cleanup()
            queue.cleanup()
            scope.cancel()
        }
    }

    private class ScriptedTurnRunner(
        private val scope: AppScope,
        private val conversationStore: ConversationStore,
    ) : AgentRunner {
        lateinit var coordinator: LocalAsyncTaskCoordinator
        private val scripts = ConcurrentHashMap<String, suspend kotlinx.coroutines.flow.FlowCollector<GenerationChunk>.(GenerationRunSession) -> Unit>()
        private val predicateScripts = java.util.concurrent.CopyOnWriteArrayList<Pair<String, suspend kotlinx.coroutines.flow.FlowCollector<GenerationChunk>.(String, GenerationRunSession) -> Boolean>>()
        private val predicateCompletedSignals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val startedSignals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val completedSignals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val snapshots = ConcurrentHashMap<AgentRunId, MutableStateFlow<AgentRunSnapshot>>()
        private val jobs = ConcurrentHashMap<AgentRunId, Job>()

        fun onTurn(
            userText: String,
            block: suspend kotlinx.coroutines.flow.FlowCollector<GenerationChunk>.(GenerationRunSession) -> Unit,
        ) {
            scripts[userText] = block
            startedSignals.putIfAbsent(userText, CompletableDeferred())
            completedSignals.putIfAbsent(userText, CompletableDeferred())
        }

        fun onPredicateTurn(
            key: String,
            block: suspend kotlinx.coroutines.flow.FlowCollector<GenerationChunk>.(String, GenerationRunSession) -> Boolean,
        ) {
            predicateScripts.add(key to block)
            predicateCompletedSignals.putIfAbsent(key, CompletableDeferred())
        }

        suspend fun awaitPredicateCompleted(key: String) {
            predicateCompletedSignals.computeIfAbsent(key) { CompletableDeferred() }.await()
        }

        suspend fun awaitTurnStarted(userText: String) {
            startedSignals.computeIfAbsent(userText) { CompletableDeferred() }.await()
        }

        suspend fun awaitTurnCompleted(userText: String) {
            completedSignals.computeIfAbsent(userText) { CompletableDeferred() }.await()
            coordinator.awaitTaskSettledByTitle(userText)
        }

        override fun <I : AgentInput> launch(
            descriptorId: AgentDescriptorId,
            input: I,
            requestedRunId: AgentRunId?,
        ): Result<AgentRunHandle> {
            val turnInput = input as ChatTurnInput
            val runId = requestedRunId ?: AgentRunId(Uuid.random().toString())
            val handle = AgentRunHandle(runId, descriptorId)
            val snapshotFlow = MutableStateFlow(
                AgentRunSnapshot(
                    runId = runId,
                    parentRunId = null,
                    descriptorId = descriptorId,
                    status = RunStatus.RUNNING,
                    startedAt = 1L,
                    finishedAt = null,
                ),
            )
            snapshots[runId] = snapshotFlow

            var matchedPredicateKey: String? = null
            val kernel = object : RunKernel {
                override fun run(session: GenerationRunSession): Flow<GenerationChunk> = flow {
                    startedSignals.computeIfAbsent(turnInput.userMessageText) { CompletableDeferred() }.complete(Unit)
                    val script = scripts[turnInput.userMessageText]
                    if (script != null) {
                        script(session)
                    } else {
                        var handled = false
                        for ((key, predicateBlock) in predicateScripts) {
                            if (predicateBlock(turnInput.userMessageText, session)) {
                                matchedPredicateKey = key
                                handled = true
                                break
                            }
                        }
                        if (!handled) {
                            emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("Reply:${turnInput.userMessageText}")))
                        }
                    }
                }
            }

            val resolver = object : ChatSessionResolver {
                override suspend fun resolve(
                    input: ChatTurnInput,
                    runId: String,
                    events: app.amber.core.agent.runtime.AgentEventWriter?,
                ): ChatSession {
                    val convId = Uuid.parse(input.conversationId.value)
                    val anchorId = Uuid.parse(input.messageNodeId.value)
                    coordinator.bindRunToAnchorNode(anchorId, runId)
                    val conv = conversationStore.getConversationFlow(convId).value
                    val slicedMessages = app.amber.feature.chat.impl.resolveMessagesForAnchoredTask(conv, anchorId)
                    val hooks = ChatRunHooks(
                        durable = true,
                        backgroundScreenId = { coordinator.findTaskForRun(runId, anchorId)?.takeIf { it.backgroundScreen }?.taskId },
                        processingStatus = coordinator.processingStatusForRun(runId, anchorId) ?: MutableStateFlow(null),
                        consumeSteerMessages = { coordinator.consumeFollowupsForRun(runId, anchorId) },
                        interjectionController = coordinator.interjectionControllerForRun(runId, anchorId),
                        prepareStreamedChunk = { msgs, existing, retracted ->
                            msgs.bindSpokenReply(coordinator.findTaskForRun(runId, anchorId)?.spokenCallId, existing) to retracted
                        },
                        onStreamingMessages = { rId, msgs ->
                            coordinator.onStreamingMessages(rId, anchorId, msgs)
                        },
                        onRunFinished = { _, _ ->
                            conversationStore.persistConversationWindow(
                                convId,
                                conversationStore.getConversationFlow(convId).value,
                                indexFts = true,
                            )
                        },
                    )
                    return ChatSession(
                        settings = Settings(),
                        model = Model(modelId = "test-model"),
                        messages = slicedMessages,
                        inputTransformers = emptyList(),
                        outputTransformers = emptyList(),
                        memories = emptyList(),
                        tools = emptyList(),
                        maxSteps = 8,
                        autoApproveTools = true,
                        autoApproveHighRiskTools = true,
                        autoApprovedToolNames = emptySet(),
                        invocationContext = ToolInvocationContext.Normal,
                        conversation = conv,
                        hooks = hooks,
                    )
                }
            }

            val agent = ChatTurnAgent(kernel, resolver, conversationStore)
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val artifact = agent.handler.handle(turnInput, LegacyRunScope(runId = runId))
                    snapshotFlow.value = snapshotFlow.value.copy(status = RunStatus.COMPLETED, artifact = artifact)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    snapshotFlow.value = snapshotFlow.value.copy(status = RunStatus.CANCELLED)
                    throw cancelled
                } catch (e: Throwable) {
                    snapshotFlow.value = snapshotFlow.value.copy(status = RunStatus.FAILED)
                } finally {
                    completedSignals.computeIfAbsent(turnInput.userMessageText) { CompletableDeferred() }.complete(Unit)
                    matchedPredicateKey?.let { key ->
                        predicateCompletedSignals.computeIfAbsent(key) { CompletableDeferred() }.complete(Unit)
                    }
                }
            }
            jobs[runId] = job
            return Result.success(handle)
        }

        override fun observe(runId: AgentRunId): StateFlow<AgentRunSnapshot> = snapshots.getValue(runId)

        override fun cancel(runId: AgentRunId) {
            jobs[runId]?.cancel()
            snapshots[runId]?.let { flow ->
                flow.value = flow.value.copy(status = RunStatus.CANCELLED)
            }
        }

        override suspend fun awaitRunSettled(runId: AgentRunId) {
            jobs[runId]?.join()
        }

        override suspend fun listUnfinishedRuns(): List<AgentRunSnapshot> =
            snapshots.values.map { it.value }.filterNot { it.status.isTerminal }
    }
}
