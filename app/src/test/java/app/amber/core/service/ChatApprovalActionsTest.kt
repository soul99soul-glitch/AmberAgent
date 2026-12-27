package app.amber.core.service

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import app.amber.agent.data.db.fts.MessageFtsManager
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.settings.CapabilityFlags
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.sync.core.SyncRestoreWriteEpoch
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.core.sync.core.SyncRestoreWriteRejectedException
import app.amber.feature.runtime.DurableRuntimeTestBase
import app.amber.feature.runtime.PauseReason
import app.amber.feature.runtime.RunRecoveryService
import app.amber.feature.runtime.RunTerminalState
import app.amber.review.ReflectionFixture
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatApprovalActionsTest : DurableRuntimeTestBase() {
    @get:Rule val directory = TemporaryFolder()
    private val fixtures = mutableListOf<Fixture>()

    @Before
    fun setMainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun closeOwners() {
        fixtures.forEach { it.close() }
        Dispatchers.resetMain()
    }

    @Test
    fun `approval durably updates full history and returns pause while another tool waits`() = runBlocking {
        val fixture = fixture()
        val approved = tool("call_screen", "screen_click")
        val waiting = tool("call_question", "ask_user")
        val earlier = List(100) { MessageNode.of(UIMessage.user("Earlier $it")) }
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = earlier + assistantTools(approved, waiting),
        )
        fixture.repo.insertConversation(conversation)
        fixture.store.ensureInitialized(conversation.id)
        assertEquals(80, fixture.store.getConversationFlow(conversation.id).value.messageNodes.size)

        val result = fixture.actions.applyToolApprovalDecision(
            conversation.id, approved.toolCallId, approved = true, reason = "", answer = null,
        )

        assertFalse(result.shouldResume)
        val persisted = fixture.repo.getConversationById(conversation.id)!!
        assertEquals(earlier, persisted.messageNodes.dropLast(1))
        assertEquals(ToolApprovalState.Approved, persisted.currentMessages.last().getTools().first().approvalState)
        assertTrue(persisted.currentMessages.last().getTools().last().isPending)
        assertEquals(
            app.amber.feature.runtime.argsDigest(approved.input),
            fixture.approvals.approvalFor(null, approved.toolCallId)?.argsDigest,
        )
        assertTrue("approval creates trust only for the owning conversation", "screen_click" in fixture.actions.trustedToolNames(conversation.id))
        assertTrue(fixture.actions.trustedToolNames(Uuid.random()).isEmpty())
        assertNull("persisting approval must not launch a run", fixture.store.session(conversation.id).getJob())

        val answered = fixture.actions.applyToolApprovalDecision(
            conversation.id, waiting.toolCallId, approved = false, reason = "", answer = "Use the first option",
        )
        assertTrue(answered.shouldResume)
        assertEquals(
            ToolApprovalState.Answered("Use the first option"),
            fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools().last().approvalState,
        )
        fixture.actions.clearTrust(conversation.id)
        assertTrue(fixture.actions.trustedToolNames(conversation.id).isEmpty())
    }

    @Test
    fun `SSH pending credentials never reach Room and locked device can only deny key writes`() = runBlocking {
        val fixture = fixture()
        val secret = "pending-private-material"
        val imported = tool("import", "ssh_key_import").copy(input = """{"name":"k","private_key":"$secret","passphrase":"passphrase-secret"}""")
        val saved = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(imported)))
        fixture.repo.insertConversation(saved)
        val restored = fixture.repo.getConversationById(saved.id)!!.currentMessages.last().getTools().single()
        assertFalse(restored.input.contains(secret))
        assertFalse(restored.input.contains("passphrase-secret"))
        assertTrue(restored.approvalState is ToolApprovalState.Denied)

        val waiting = tool("key-write", "ssh_key_generate")
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(waiting)))
        fixture.repo.insertConversation(conversation)
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(keyguard)
        shadow.setKeyguardLocked(true)
        try {
            assertFalse(fixture.actions.applyToolApprovalDecision(conversation.id, waiting.toolCallId, true, "", null).applied)
            assertTrue(fixture.actions.applyToolApprovalDecision(conversation.id, waiting.toolCallId, false, "deny", null).applied)
        } finally { shadow.setKeyguardLocked(false) }
    }

    @Test
    fun nestedRecipeCannotApproveSensitiveStepsFromLockScreenOrBubble() = runBlocking {
        val fixture = fixture()
        val keyguard = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))
        val cases = listOf(
            Triple("http_request", "high", "mandatory"),
            Triple("share_text", "normal", "taint_outbound_gate"),
            Triple("device_call", "normal", "cross_device_approval"),
            Triple("terminal_execute", "normal", "manual"),
            Triple("terminal_job_start", "normal", "manual"),
            Triple("ssh_key_generate", "normal", "manual"),
        )
        val pending = cases.mapIndexed { i, (leaf, risk, source) ->
            val checkpoint = buildJsonObject {
                put("pending_step", "inner")
                putJsonObject("step_results") {
                    putJsonObject("inner") {
                        putJsonObject("permission_trace") {
                            put("source", source)
                            put("tool_name", leaf)
                            putJsonObject("policy") { put("risk", risk) }
                        }
                    }
                }
            }
            tool("nested-$i", "recipe__read").copy(
                input = buildJsonObject { put(app.amber.feature.recipe.RECIPE_CHECKPOINT_INPUT_KEY, checkpoint) }.toString(),
                metadata = buildJsonObject {
                    putJsonObject("permission_trace") {
                        putJsonObject("policy") { put("risk", "normal"); put("approval_tier", "l1") }
                    }
                },
            )
        } + listOf(tool("shell", "script__local"), tool("block", "block_call"), tool("unknown", "recipe__missing"))
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(*pending.toTypedArray())))
        fixture.repo.insertConversation(conversation)
        keyguard.setKeyguardLocked(true)
        try {
            for (call in pending) {
                assertTrue(call.toolCallId, app.amber.feature.runtime.AgentLiveStatusNotifier.requiresInAppApprovalOnly(call))
                assertTrue(call.toolCallId, app.amber.feature.bubble.AgentBubbleReducer.requiresInAppApproval(call))
                assertFalse(call.toolCallId, fixture.actions.canApproveSensitiveTool(call))
            }
            assertNull(fixture.actions.approvePendingAutoApprovableTools(conversation.id))
            assertFalse(fixture.actions.applyToolApprovalDecision(conversation.id, "nested-3", true, "", null).applied)
            assertTrue(fixture.actions.applyToolApprovalDecision(conversation.id, "nested-3", false, "deny", null).applied)
        } finally { keyguard.setKeyguardLocked(false) }
        assertTrue(fixture.actions.canApproveSensitiveTool(pending.first()))
    }

    @Test
    fun `approval revalidates the selected pending tool at persistence`() = runBlocking {
        val fixture = fixture()
        val tool = tool("reissued", "screen_click")
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(tool)))
        fixture.repo.insertConversation(conversation)

        val stale = fixture.actions.applyToolApprovalDecision(conversation.id, tool.toolCallId, true, "", null) {
            it.toolName == "web_fetch"
        }
        assertFalse(stale.applied)
        assertTrue(fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools().single().isPending)
    }

    @Test
    fun `a decision already applied cannot resume again or be overwritten by a stale approval`() = runBlocking {
        val fixture = fixture()
        val waiting = tool("once", "file_write")
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(waiting)))
        fixture.repo.insertConversation(conversation)

        assertTrue(fixture.actions.applyToolApprovalDecision(
            conversation.id, waiting.toolCallId, approved = true, reason = "", answer = null,
        ).shouldResume)
        val duplicate = fixture.actions.applyToolApprovalDecision(
            conversation.id, waiting.toolCallId, approved = true, reason = "", answer = null,
        )
        assertFalse(duplicate.applied)
        assertFalse(duplicate.shouldResume)
        val stale = fixture.actions.applyToolApprovalDecision(
            conversation.id, waiting.toolCallId, approved = false, reason = "stale", answer = null,
        )
        assertFalse(stale.applied)
        assertFalse(stale.shouldResume)
        assertEquals(
            ToolApprovalState.Approved,
            fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools().single().approvalState,
        )
    }

    @Test
    fun `batch approval keeps human and Jev decisions pending`() = runBlocking {
        val fixture = fixture()
        val ordinary = tool("ordinary", "subagent_start").copy(metadata = buildJsonObject {
            putJsonObject("permission_trace") {
                putJsonObject("policy") { put("approval_tier", "l1") }
            }
        })
        val ask = tool("ask", "ask_user")
        val jev = tool("jev", "terminal_execute").copy(metadata = buildJsonObject {
            put(app.amber.core.jev.JevAutoApprovalGate.METADATA_KEY, true)
        })
        val triage = tool("triage", "terminal_execute").copy(metadata = buildJsonObject {
            put(app.amber.core.jev.JevApprovalTriage.METADATA_KEY, true)
        })
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(ordinary, ask, jev, triage, tool("screen", "screen_click"))))
        fixture.repo.insertConversation(conversation)

        val decision = fixture.actions.approvePendingAutoApprovableTools(conversation.id, smartRiskReviewEnabled = true)!!

        assertFalse(decision.shouldResume)
        val persisted = fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools()
        assertEquals(ToolApprovalState.Approved, persisted[0].approvalState)
        assertTrue(persisted[1].isPending)
        assertTrue(persisted[2].isPending)
        assertTrue(persisted[3].isPending)
        assertTrue(persisted[4].isPending)
        val continuation = fixture.actions.resolveIdleToolBlockerBeforeDispatch(
            conversation.id, PendingUserMessage("next", listOf(UIMessagePart.Text("继续"))),
        )
        assertTrue(continuation.awaitingIndividualApproval)
        assertFalse(continuation.shouldResume)
        assertTrue(fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools()[4].isPending)
        assertNull(fixture.actions.approvePendingAutoApprovableTools(conversation.id))
        assertNull(fixture.store.session(conversation.id).getJob())
    }

    @Test
    fun `settings resume requires the matching live run and leaves tools unmodified`() = runBlocking {
        val fixture = fixture()
        val runId = "approval-run"
        val waiting = tool("waiting", "terminal_execute").copy(metadata = buildJsonObject { put("run_id", runId) })
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(waiting)))
        fixture.repo.insertConversation(conversation)
        runTerminalStore.begin(runId, conversation.id.toString(), null)
        runTerminalStore.pause(runId, RunTerminalState.WAITING_USER, PauseReason.TOOL_APPROVAL)

        assertNull(fixture.actions.pendingRunForCurrentApprovalSettings(conversation.id, false))
        assertEquals(AgentRunId(runId), fixture.actions.pendingRunForCurrentApprovalSettings(conversation.id, true))
        assertTrue(fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools().single().isPending)
        assertNull(fixture.store.session(conversation.id).getJob())

        val foreign = waiting.copy(metadata = buildJsonObject { put("run_id", "other-run") })
        fixture.store.saveConversation(conversation.id, conversation.copy(messageNodes = listOf(assistantTools(foreign))))
        assertNull(fixture.actions.pendingRunForCurrentApprovalSettings(conversation.id, true))

        fixture.store.saveConversation(conversation.id, conversation)
        runTerminalStore.cancelWaitingUser(runId, conversation.id.toString())
        assertNull(fixture.actions.pendingRunForCurrentApprovalSettings(conversation.id, true))
    }

    @Test
    fun `conversation auto approval leaves theme apply and high risk site changes pending`() = runBlocking {
        val fixture = fixture()
        val theme = tool("theme", "theme_pack_import").copy(input = """{"action":"apply"}""")
        val remove = tool("remove", "wm_site_remove").copy(metadata = buildJsonObject {
            putJsonObject("permission_trace") {
                putJsonObject("policy") { put("approval_tier", "l2") }
            }
        })
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(theme, remove)))
        fixture.repo.insertConversation(conversation)

        assertNull(fixture.actions.approvePendingAutoApprovableTools(conversation.id))
        assertTrue(fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools().all { it.isPending })
    }

    @Test
    fun `taint approval can be rechecked in full autonomy but generic continuation cannot approve it`() = runBlocking {
        val fixture = fixture()
        val runId = "tainted-run"
        val pending = tool("outbound", "share_text").copy(metadata = buildJsonObject {
            put("run_id", runId)
            putJsonObject("permission_trace") {
                put("source", "taint_outbound_gate")
                putJsonObject("policy") { put("approval_tier", "l1") }
            }
        })
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(pending)))
        fixture.repo.insertConversation(conversation)
        runTerminalStore.begin(runId, conversation.id.toString(), null)
        runTerminalStore.pause(runId, RunTerminalState.WAITING_USER, PauseReason.TOOL_APPROVAL)
        assertNull(fixture.actions.pendingRunForCurrentApprovalSettings(conversation.id, true, smartRiskReviewEnabled = true))
        assertEquals(runId, fixture.actions.pendingRunForCurrentApprovalSettings(conversation.id, true)?.value)
        assertNull(fixture.actions.approvePendingAutoApprovableTools(conversation.id))
        val continuation = fixture.actions.resolveIdleToolBlockerBeforeDispatch(
            conversation.id, PendingUserMessage("next", listOf(UIMessagePart.Text("继续看网页"))),
        )
        assertTrue(continuation.awaitingIndividualApproval)
        assertTrue(fixture.actions.applyToolApprovalDecision(conversation.id, "outbound", true, "", null).shouldResume)
    }

    @Test
    fun `pre restore approval is rejected before overwriting restored tool state`() = runBlocking {
        val fixture = fixture()
        val waiting = tool("waiting", "file_write")
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(waiting)))
        fixture.repo.insertConversation(conversation)
        fixture.store.ensureInitialized(conversation.id)
        val oldEpoch = fixture.gate.currentEpoch()
        fixture.gate.withRestore {
            fixture.repo.updateConversation(conversation.copy(title = "Restored"))
            fixture.gate.markDataCommitted()
        }

        val failure = runCatching {
            withContext(SyncRestoreWriteEpoch(oldEpoch)) {
                fixture.actions.applyToolApprovalDecision(conversation.id, waiting.toolCallId, true, "", null)
            }
        }.exceptionOrNull()

        assertTrue(failure is SyncRestoreWriteRejectedException)
        val persisted = fixture.repo.getConversationById(conversation.id)!!
        assertEquals("Restored", persisted.title)
        assertTrue(persisted.currentMessages.last().getTools().single().isPending)
        assertNull(fixture.store.session(conversation.id).getJob())
    }

    @Test
    fun explicitApprovalCannotBeResumedByTextAutonomyOrLockedVoice() = runBlocking {
        val fixture = fixture()
        val keyguard = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))
        for (source in listOf("explicit_confirmation", "legacy")) {
            val pending = tool(source, "app_config").copy(metadata = buildJsonObject {
                put("run_id", source)
                putJsonObject("permission_trace") {
                    put("source", source)
                    putJsonObject("policy") { put("always_ask", source == "legacy"); put("approval_tier", "l1") }
                }
            })
            val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(assistantTools(pending)))
            fixture.repo.insertConversation(conversation)
            runTerminalStore.begin(source, conversation.id.toString(), null)
            runTerminalStore.pause(source, RunTerminalState.WAITING_USER, PauseReason.TOOL_APPROVAL)
            assertNull(fixture.actions.pendingRunForCurrentApprovalSettings(conversation.id, true))
            fixture.store.ensureInitialized(conversation.id)
            assertNull(fixture.actions.approvePendingAutoApprovableTools(conversation.id))
            for (text in listOf("继续", "可以继续", "继续说，不要批准")) {
                val decision = fixture.actions.resolveIdleToolBlockerBeforeDispatch(
                    conversation.id, PendingUserMessage("next", listOf(UIMessagePart.Text(text))),
                )
                assertTrue(decision.awaitingIndividualApproval)
            }
            keyguard.setKeyguardLocked(true)
            try {
                assertFalse(fixture.actions.applyToolApprovalDecision(conversation.id, source, true, "", null).applied)
            } finally { keyguard.setKeyguardLocked(false) }
            assertTrue(fixture.actions.applyToolApprovalDecision(conversation.id, source, true, "", null).applied)
        }
    }

    @Test
    fun continuationPrefixDoesNotApproveAnOrdinaryAction() = runBlocking {
        val fixture = fixture()
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(assistantTools(tool("write", "file_write"))),
        )
        fixture.repo.insertConversation(conversation)
        fixture.store.ensureInitialized(conversation.id)
        val decision = fixture.actions.resolveIdleToolBlockerBeforeDispatch(
            conversation.id, PendingUserMessage("next", listOf(UIMessagePart.Text("继续解释，先不要写入"))),
        )
        assertFalse(decision.shouldResume)
        assertFalse(fixture.repo.getConversationById(conversation.id)!!.currentMessages.last().getTools().single()
            .approvalState == ToolApprovalState.Approved)
    }

    private fun tool(callId: String, name: String) = UIMessagePart.Tool(
        toolCallId = callId, toolName = name, input = "{}", approvalState = ToolApprovalState.Pending,
    )

    private fun assistantTools(vararg tools: UIMessagePart.Tool): MessageNode = MessageNode.of(
        UIMessage(role = MessageRole.ASSISTANT, parts = tools.toList()),
    )

    private fun fixture(): Fixture {
        val root = directory.newFolder()
        val fileContext = object : ContextWrapper(context) { override fun getFilesDir() = root }
        val scope = AppScope()
        val gate = SyncRestoreWriteGate()
        val files = FilesManager(fileContext, FilesRepository(database.managedFileDao()), scope, gate)
        val repo = ConversationRepository(
            database.conversationDao(), database.messageNodeDao(), database.messageStatsDao(), database.favoriteDao(),
            database, files, MessageFtsManager(database), gate,
        )
        val settings = ReflectionFixture.allocate<SettingsAggregator>()
        ReflectionFixture.set(settings, "_settingsFlow", MutableStateFlow(Settings()))
        val queue = PendingMessageQueue(scope, PendingMessageStore(fileContext, Json), gate)
        val store = ConversationStore(repo, settings, scope, files, queue, ChatErrorStore(), gate)
        val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val flags = CapabilityFlags(preferences)
        val approvals = app.amber.feature.runtime.CapabilityPermissionStore(preferences)
        val recovery = RunRecoveryService(ledger, runTerminalStore, repo, Json)
        val actions = ChatApprovalActions(
            context, Json, store, ledger, runTerminalStore, recovery, flags, approvals, restoreWriteGate = gate,
        )
        return Fixture(actions, repo, store, queue, gate, scope, approvals).also(fixtures::add)
    }

    private class Fixture(
        val actions: ChatApprovalActions,
        val repo: ConversationRepository,
        val store: ConversationStore,
        val queue: PendingMessageQueue,
        val gate: SyncRestoreWriteGate,
        val scope: AppScope,
        val approvals: app.amber.feature.runtime.CapabilityPermissionStore,
    ) {
        fun close() {
            store.cleanup()
            queue.cleanup()
            scope.cancel()
        }
    }
}
