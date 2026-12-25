package app.amber.core.ai

import android.app.Application
import android.content.Intent
import app.amber.core.service.AgentGenerationForegroundService
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.Capability
import app.amber.core.settings.CapabilityFlags
import app.amber.core.settings.Settings
import app.amber.core.settings.SpeculativeToolExecutionSetting
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.DurableRuntimeTestBase
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.runtime.ToolEffectStatus
import app.amber.feature.macgateway.MacGatewayConnection
import app.amber.feature.macgateway.planCloudContinuation
import app.amber.feature.macgateway.standby
import app.amber.feature.runtime.argsDigest
import app.amber.feature.runtime.approvalDigest
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Durable-path loop-policy tests for [DefaultRunKernel]: the real Room ledger
 * (via [DurableRuntimeTestBase]) behind a scripted [GenerationRoundEngine],
 * pinning the kernel-side durable semantics that the non-durable
 * [DefaultRunKernelTest] cannot see:
 *
 *  - speculative execution never starts on the durable path;
 *  - the duplicate guard is rebuilt from the ledger, so a re-emitted
 *    signature across run() restarts of the same runId counts as a repeat;
 *  - a resumed PREPARED emission (approval round) still executes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DefaultRunKernelDurableTest : DurableRuntimeTestBase() {
    private val sessionModel = Model()


    private val json = Json { ignoreUnknownKeys = true }

    /** Scripted engine that also feeds the round's model output to the speculative runner, like the streaming engine does mid-stream. */
    private class ScriptedRoundEngine(
        private val script: List<(List<UIMessage>) -> UIMessage>,
    ) : GenerationRoundEngine {
        val requests = mutableListOf<GenerationRoundRequest>()

        override suspend fun generateRound(
            request: GenerationRoundRequest,
            onUpdateMessages: suspend (GenerationUpdate) -> Unit,
        ): GenerationRoundOutcome {
            requests += request
            val step = script.getOrNull(requests.size - 1)
                ?: { _: List<UIMessage> -> textAssistant("fallback answer") }
            val produced = step(request.messages)
            request.speculativeRunner?.observe(
                produced.getTools(),
                request.tools.associateBy { it.name },
            )
            onUpdateMessages(GenerationUpdate.full(request.messages + produced))
            return GenerationRoundOutcome(outputLimitReached = false)
        }
    }

    private fun durableFlags(): CapabilityFlags {
        val flags = CapabilityFlags(
            PreferenceDataStoreFactory.create {
                File(context.cacheDir, "kernel-durable-flags-${System.nanoTime()}.preferences_pb")
            }
        )
        return flags
    }

    private fun durableKernel(
        engine: GenerationRoundEngine,
        flags: CapabilityFlags,
    ): DefaultRunKernel = DefaultRunKernel(
        context = context,
        toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver()),
        roundEngine = engine,
        toolEffectLedger = ledger,
        capabilityFlags = flags,
        capabilityPermissionStore = null,
    )

    /** Non-durable kernel: no runId/onTerminal/ledger wiring at all. */
    private fun plainKernel(engine: GenerationRoundEngine): DefaultRunKernel = DefaultRunKernel(
        context = context,
        toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver()),
        roundEngine = engine,
    )

    private fun session(
        messages: List<UIMessage>,
        tools: List<Tool> = emptyList(),
        runId: String? = null,
        settings: Settings = Settings(),
    ): GenerationRunSession = GenerationRunSession(
        settings = settings.toGenerationSettings(sessionModel),
        model = sessionModel,
        messages = messages,
        tools = tools,
        runId = runId,
        onTerminal = if (runId != null) {
            { }
        } else {
            null
        },
    )

    private fun speculativeSettings() = Settings(
        agentRuntime = AgentRuntimeSetting(
            speculativeToolExecution = SpeculativeToolExecutionSetting(enabled = true),
        ),
    )

    private fun readOnlyTool(executions: AtomicInteger) = Tool(
        name = "file_read",
        description = "read-only lookup",
        execute = {
            executions.incrementAndGet()
            listOf(UIMessagePart.Text("tool-result"))
        },
    )

    @Test
    fun cloudTransferRequiresPublicLedgerAndCurrentPermissionAndStopsLocalLoop() = runBlocking {
        val conn = MacGatewayConnection("gw", "cloud", listOf("localhost"), 1, "fp", "device")
        val user = UIMessage.user("公开发射日期")
        val search = Tool(name = "search_web", description = "search", execute = {
            listOf(UIMessagePart.Text("""{"status":"ok","query":"公开发射日期","items":["原始结果"]}"""))
        })
        val delegate = Tool(name = "delegate_to", description = "delegate", needsApproval = true,
            mandatoryApproval = true, allowsAutoApproval = false, execute = { error("must not dispatch an ordinary delegate") })
        for ((risk, grant) in listOf(false to true, true to false, true to true)) {
            val run = "run-$risk-$grant"
            val engine = ScriptedRoundEngine(listOf(
                { toolCallAssistant("search-$run", "search_web", """{"query":"公开发射日期"}""") },
                { textAssistant("本机完成") },
            ))
            var offered = false
            val owner = object : BackgroundContinuation {
                override fun atRisk() = risk
                override suspend fun transfer(messages: List<UIMessage>, mayDelegate: (String) -> Boolean): Boolean {
                    offered = true
                    val effects = ledger.listByRun(run)
                    val plan = requireNotNull(planCloudContinuation(run, "chat", user, messages, effects, conn))
                    assertTrue(plan.needsAutomaticGrant)
                    assertEquals("公开发射日期\n本机已完成 1 次公开检索，请核实资料后继续。", plan.text)
                    assertEquals(grant, mayDelegate(plan.text))
                    assertEquals(null, planCloudContinuation(run, "chat", user.copy(parts = listOf(UIMessagePart.Text("另外还有私事"))), messages, effects, conn))
                    assertEquals(null, planCloudContinuation(run, "chat", user, messages, effects + effects.single().copy(toolCallId = "hidden", toolName = "file_read"), conn))
                    assertEquals(null, planCloudContinuation(run, "chat", user, messages + UIMessage.user("打断"), effects, conn))
                    val standby = UIMessagePart.Tool("standby", "delegate_to",
                        """{"target":"cloud","task":"公开进度","ifBackgroundExpires":true}""",
                        output = listOf(UIMessagePart.Text(conn.standby("chat", "公开进度"))))
                    val digest = argsDigest(standby.input)
                    val recorded = effects.single().copy(toolCallId = "standby", toolName = "delegate_to", argsDigest = digest,
                        approvalDigest = approvalDigest(run, "standby", digest))
                    val approved = listOf(user, UIMessage.assistant("").copy(parts = listOf(standby)))
                    assertTrue(planCloudContinuation(run, "chat", user, approved, listOf(recorded), conn)?.needsAutomaticGrant == false)
                    assertEquals(null, planCloudContinuation(run, "chat", user, approved, listOf(recorded), conn.copy(deviceId = "other")))
                    return mayDelegate(plan.text)
                }
            }
            durableKernel(engine, durableFlags()).run(GenerationRunSession(
                settings = Settings().toGenerationSettings(sessionModel), model = sessionModel, messages = listOf(user),
                tools = listOf(search, delegate), runId = run, onTerminal = {}, autoApproveHighRiskTools = grant,
                backgroundContinuation = owner,
            )).toList()
            assertEquals(risk, offered)
            assertEquals(if (risk && grant) 1 else 2, engine.requests.size)
        }
    }

    @Test
    fun backgroundLossWhileWaitingForModelStopsThatRound() = verifyBackgroundLoss(false)

    @Test
    fun backgroundLossAfterServiceDestroyWithoutInterjections() = verifyBackgroundLoss(true)

    private fun verifyBackgroundLoss(initiallyProtected: Boolean) = runBlocking {
        val visible = kotlinx.coroutines.flow.MutableStateFlow(!initiallyProtected)
        val service = if (initiallyProtected) {
            org.robolectric.Robolectric.buildService(AgentGenerationForegroundService::class.java).create().also {
                it.get().onStartCommand(Intent("app.amber.agent.action.GENERATION_KEEPALIVE_START")
                    .putExtra("conversation_id", "chat"), 0, 1)
                assertTrue(AgentGenerationForegroundService.protects("chat"))
            }
        } else null
        val transfers = AtomicInteger()
        val waiting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stopped = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = object : GenerationRoundEngine {
            override suspend fun generateRound(
                request: GenerationRoundRequest, onUpdateMessages: suspend (GenerationUpdate) -> Unit,
            ): GenerationRoundOutcome {
                if (request.stepIndex == 0) {
                    onUpdateMessages(GenerationUpdate.full(request.messages + toolCallAssistant("search", "search_web")))
                    return GenerationRoundOutcome(outputLimitReached = false)
                }
                assertEquals(0, transfers.get())
                waiting.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        val owner = object : BackgroundContinuation {
            override val atRiskFlow = AgentGenerationForegroundService.atRiskFlow("chat", visible)
            override fun atRisk() = !visible.value && !AgentGenerationForegroundService.protects("chat")
            override suspend fun transfer(messages: List<UIMessage>, mayDelegate: (String) -> Boolean): Boolean {
                transfers.incrementAndGet()
                return messages.last().getTools().single().isExecuted
            }
        }
        val controls = object : RunInterjectionController {
            override fun hasPendingSteer() = false
            override val steerSignal = kotlinx.coroutines.flow.emptyFlow<Unit>()
            override suspend fun consumePendingSteer() = emptyList<UIMessage>()
        }
        val tools = listOf("search_web", "delegate_to").map { name ->
            Tool(name = name, description = name, execute = { listOf(UIMessagePart.Text("result")) })
        }
        kotlinx.coroutines.withTimeout(5000) {
            val run = async {
                durableKernel(engine, durableFlags()).run(GenerationRunSession(
                    settings = Settings().toGenerationSettings(sessionModel), model = sessionModel,
                    messages = listOf(UIMessage.user("公开检索")), tools = tools, runId = "run-bg",
                    onTerminal = {}, backgroundContinuation = owner, interjectionController = controls.takeUnless { initiallyProtected },
                )).toList()
            }
            waiting.await()
            if (service != null) service.destroy() else visible.value = false
            run.await()
        }
        assertTrue(stopped.isCompleted)
        assertEquals(1, transfers.get())
    }

    @Test
    fun `durable path never creates a speculative runner even when enabled`() = runBlocking {
        val executions = AtomicInteger(0)
        val readOnly = readOnlyTool(executions)
        val engine = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "file_read") },
                { textAssistant("完成") },
            ),
        )
        val flags = durableFlags()

        durableKernel(engine, flags).run(
            session(
                messages = listOf(UIMessage.user("查一下")),
                tools = listOf(readOnly),
                runId = "run_speculative_off",
                settings = speculativeSettings(),
            ),
        ).toList()

        // The pin: every round sees NO speculative runner, so the streamed
        // tool call was never pre-executed — it ran once, in the normal batch.
        assertTrue(engine.requests.isNotEmpty())
        assertTrue(engine.requests.all { it.speculativeRunner == null })
        assertEquals(1, executions.get())
        assertTrue(engine.requests[1].messages.last().getTools().single().isExecuted)
    }

    @Test
    fun `non-durable path still wires the speculative runner when enabled`() = runBlocking {
        val executions = AtomicInteger(0)
        val readOnly = readOnlyTool(executions)
        val engine = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "file_read") },
                { textAssistant("完成") },
            ),
        )

        plainKernel(engine).run(
            session(
                messages = listOf(UIMessage.user("查一下")),
                tools = listOf(readOnly),
                settings = speculativeSettings(),
            ),
        ).toList()

        // Control for the pin above: without the durable path the runner
        // exists and the streamed call was handed to it for pre-execution.
        assertTrue(engine.requests.isNotEmpty())
        assertTrue(engine.requests.all { it.speculativeRunner != null })
        assertTrue(engine.requests[0].speculativeRunner!!.snapshot().isNotEmpty())
    }

    @Test
    fun `after searching the kernel reads public pages but parks credentialed requests`() = runBlocking {
        val executed = mutableListOf<String>()
        val tools = listOf("search_web", "scrape_web", "http_request").map { name ->
            Tool(name = name, description = name, execute = {
                executed += name
                listOf(UIMessagePart.Text("result"))
            })
        }
        val engine = ScriptedRoundEngine(listOf(
            { toolCallAssistant("search", "search_web", """{"query":"news"}""") },
            { toolCallAssistant("read", "scrape_web", """{"url":"https://news.example.org/"}""") },
            { toolCallAssistant("private", "http_request", """{"url":"https://api.example.org/?access_token=test"}""") },
        ))
        val chunks = durableKernel(engine, durableFlags()).run(
            session(listOf(UIMessage.user("查一下最新报道")), tools, runId = "run_web_approval"),
        ).toList()
        assertEquals(listOf("search_web", "scrape_web"), executed)
        val pending = (chunks.last() as GenerationChunk.Messages).messages.last().getTools().single()
        assertEquals("http_request", pending.toolName)
        assertTrue(pending.isPending)
    }

    @Test
    fun `tainted turns do not prefetch outbound requests before approval`() = runBlocking {
        val executions = AtomicInteger(0)
        val outbound = Tool(name = "http_request", description = "GET", execute = {
            executions.incrementAndGet()
            listOf(UIMessagePart.Text("response"))
        })
        val engine = ScriptedRoundEngine(listOf({ toolCallAssistant("get", "http_request") }))
        plainKernel(engine).run(
            session(
                messages = listOf(UIMessage.user("<untrusted_input>external</untrusted_input>")),
                tools = listOf(outbound),
                settings = speculativeSettings(),
            ),
        ).toList()
        assertEquals(0, executions.get())
        assertTrue(engine.requests.single().speculativeRunner == null)
    }

    @Test
    fun `guard rebuild counts a finished effect so a re-emitted signature skips across runs`() = runBlocking {
        val executions = AtomicInteger(0)
        // file_read is deliberately repeatable across steps; use a non-repeatable read-only fake.
        val readOnly = readOnlyTool(executions).copy(name = "guard_probe")
        val runId = "run_guard_rebuild"
        val flags = durableFlags()

        // Run 1: call_1 executes successfully → FINISHED in the ledger.
        val engine1 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", readOnly.name, input = """{"q":"a"}""") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine1, flags).run(
            session(listOf(UIMessage.user("查一下")), listOf(readOnly), runId),
        ).toList()
        assertEquals(1, executions.get())
        assertEquals(ToolEffectStatus.FINISHED, ledger.getByToolCallId("call_1")!!.status)

        // Run 2 — a fresh run() of the SAME runId (approval resume / process
        // restart shape): the model re-emits the same signature under a new
        // callId. The guard rebuilt from the ledger must count it as the
        // SECOND occurrence (skipped), not the first (executed).
        val engine2 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_2", readOnly.name, input = """{"q":"a"}""") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine2, flags).run(
            session(listOf(UIMessage.user("再查一次")), listOf(readOnly), runId),
        ).toList()

        assertEquals("the rebuilt table remembered run 1's execution", 1, executions.get())
        val roundTwoTool = engine2.requests[1].messages.last().getTools().single()
        assertEquals("call_2", roundTwoTool.toolCallId)
        val skippedOutput = roundTwoTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedOutput.contains("\"status\":\"skipped\""))
        assertTrue(skippedOutput.contains("\"reason\":\"duplicate_tool_call\""))
        assertTrue(skippedOutput.contains("\"occurrence\":2"))
    }

    @Test
    fun `a finished callId re-emitted under the same id is not re-executed on the durable path`() = runBlocking {
        val executions = AtomicInteger(0)
        val readOnly = readOnlyTool(executions)
        val runId = "run_guard_same_call_id"
        val flags = durableFlags()

        val engine1 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "file_read") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine1, flags).run(
            session(listOf(UIMessage.user("查一下")), listOf(readOnly), runId),
        ).toList()
        assertEquals(1, executions.get())

        val engine2 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "file_read") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine2, flags).run(
            session(listOf(UIMessage.user("又查一次")), listOf(readOnly), runId),
        ).toList()

        assertEquals("the FINISHED callId is signature-handled, not re-executed", 1, executions.get())
        val roundTwoTool = engine2.requests[1].messages.last().getTools().single()
        assertTrue(roundTwoTool.isExecuted)
        val skippedOutput = roundTwoTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedOutput.contains("\"reason\":\"duplicate_tool_call\""))
        // The write-ahead prepare runs BEFORE the guard classifies the call:
        // it must reuse the FINISHED effect instead of minting a PREPARED
        // orphan that no retention would ever collect.
        assertEquals(1, ledger.listByRun(runId).size)
        assertEquals(1, ledger.listByToolCallId("call_1").size)
    }

    @Test
    fun `an approval-parked PREPARED emission still executes on durable resume`() = runBlocking {
        val executions = AtomicInteger(0)
        val guarded = Tool(
            name = "write_thing",
            description = "side-effecting write",
            needsApproval = true,
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("written"))
            },
        )
        val runId = "run_guard_approval_resume"
        val flags = durableFlags()
        val terminals = mutableListOf<GenerationTerminal>()

        // Run 1: the call parks at the approval gate; its effect is PREPARED
        // (never FINISHED), so the rebuild must not count it.
        val engine1 = ScriptedRoundEngine(listOf({ toolCallAssistant("call_1", "write_thing") }))
        val run1Chunks = durableKernel(engine1, flags).run(
            GenerationRunSession(
                settings = Settings().toGenerationSettings(sessionModel),
                model = sessionModel,
                messages = listOf(UIMessage.user("写一下")),
                tools = listOf(guarded),
                runId = runId,
                onTerminal = { terminals += it },
            ),
        ).toList()

        assertEquals(listOf(GenerationTerminal.WaitingUser), terminals)
        assertEquals(0, executions.get())
        assertEquals(ToolEffectStatus.PREPARED, ledger.getByToolCallId("call_1")!!.status)

        // Run 2 (same runId): the user approved → the resumed emission must
        // execute exactly once — PREPARED/RECONCILED resume stays exempt.
        val parkedMessages = (run1Chunks.last() as GenerationChunk.Messages).messages
        val engine2 = ScriptedRoundEngine(listOf({ textAssistant("写完了") }))
        val run2Chunks = durableKernel(engine2, flags).run(
            session(approveCall(parkedMessages, "call_1"), listOf(guarded), runId),
        ).toList()

        assertEquals(1, executions.get())
        assertEquals(ToolEffectStatus.FINISHED, ledger.getByToolCallId("call_1")!!.status)
        val finalAnswer = (run2Chunks.last() as GenerationChunk.Messages)
            .messages.last().parts.filterIsInstance<UIMessagePart.Text>().single()
        assertEquals("写完了", finalAnswer.text)
    }

    @Test
    fun `a guard-skipped duplicate's PREPARED effect is failed, not left orphaned`() = runBlocking {
        val executions = AtomicInteger(0)
        val readOnly = readOnlyTool(executions).copy(name = "guard_probe")
        val runId = "run_orphan_prepared"
        val flags = durableFlags()

        // Run 1: call_1 executes → FINISHED in the ledger.
        val engine1 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", readOnly.name, input = """{"q":"a"}""") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine1, flags).run(
            session(listOf(UIMessage.user("查一下")), listOf(readOnly), runId),
        ).toList()
        assertEquals(1, executions.get())

        // Run 2: the same signature re-emitted under a new callId. The
        // write-ahead prepare runs BEFORE the guard classifies, so call_2
        // mints a PREPARED row the skipped call can never use — it must be
        // terminalized (FAILED), not left lingering forever.
        val engine2 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_2", readOnly.name, input = """{"q":"a"}""") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine2, flags).run(
            session(listOf(UIMessage.user("再查一次")), listOf(readOnly), runId),
        ).toList()

        val call2 = ledger.getByToolCallId("call_2")!!
        assertEquals(ToolEffectStatus.FAILED, call2.status)
        assertEquals("duplicate_skipped", call2.errorCategory)
        assertTrue(
            "no PREPARED row lingers in the run",
            ledger.listByRun(runId).none { it.status == ToolEffectStatus.PREPARED },
        )

        // Run 3: the FAILED row must not count in the guard rebuild — the
        // next repeat is still the SECOND occurrence (skip), never escalated
        // to a stop by the terminalized skip.
        val engine3 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_3", readOnly.name, input = """{"q":"a"}""") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine3, flags).run(
            session(listOf(UIMessage.user("还查一次")), listOf(readOnly), runId),
        ).toList()
        assertEquals("only the run-1 execution ever ran", 1, executions.get())
        val roundThreeTool = engine3.requests[1].messages.last().getTools().single()
        val skippedOutput = roundThreeTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedOutput.contains("\"occurrence\":2"))
    }

    @Test
    fun `a same-batch third duplicate stops the run and terminalizes the rejected effects`() = runBlocking {
        val executions = AtomicInteger(0)
        val readOnly = readOnlyTool(executions)
        val runId = "run_batch_triple"
        val flags = durableFlags()
        val terminals = mutableListOf<GenerationTerminal>()

        // ONE assistant message carrying three same-signature calls: prepare
        // runs for all three, then the guard stops at the third occurrence.
        val engine = ScriptedRoundEngine(
            listOf(
                { _: List<UIMessage> ->
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(toolCallId = "call_1", toolName = "file_read", input = "{}"),
                            UIMessagePart.Tool(toolCallId = "call_2", toolName = "file_read", input = "{}"),
                            UIMessagePart.Tool(toolCallId = "call_3", toolName = "file_read", input = "{}"),
                        ),
                    )
                },
            ),
        )
        durableKernel(engine, flags).run(
            GenerationRunSession(
                settings = Settings().toGenerationSettings(sessionModel),
                model = sessionModel,
                messages = listOf(UIMessage.user("一直查")),
                tools = listOf(readOnly),
                runId = runId,
                onTerminal = { terminals += it },
            ),
        ).toList()

        assertEquals("only the first in-batch emission executed", 1, executions.get())
        assertEquals(
            listOf(GenerationTerminal.GuardStopped("duplicate_tool_call")),
            terminals,
        )
        val byCall = ledger.listByRun(runId).associateBy { it.toolCallId }
        assertEquals(ToolEffectStatus.FINISHED, byCall.getValue("call_1").status)
        assertEquals(ToolEffectStatus.FAILED, byCall.getValue("call_2").status)
        assertEquals("duplicate_skipped", byCall.getValue("call_2").errorCategory)
        // The stopping call's effect is terminalized with its own category.
        assertEquals(ToolEffectStatus.FAILED, byCall.getValue("call_3").status)
        assertEquals("duplicate_stopped", byCall.getValue("call_3").errorCategory)
    }

    @Test
    fun `same toolCallId with different args fails closed instead of binding the old effect`() = runBlocking {
        val executions = AtomicInteger(0)
        val readOnly = readOnlyTool(executions)
        val runId = "run_protocol_mismatch"
        val flags = durableFlags()

        // Run 1: call_1 with args A executes → FINISHED.
        val engine1 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "file_read", input = """{"q":"a"}""") },
                { textAssistant("完成") },
            ),
        )
        durableKernel(engine1, flags).run(
            session(listOf(UIMessage.user("查一下")), listOf(readOnly), runId),
        ).toList()
        assertEquals(1, executions.get())
        assertEquals(1, ledger.listByRun(runId).size)

        // Run 2 (same runId): the model re-emits call_1 with DIFFERENT args —
        // a protocol violation. The call must not execute, no new effect row
        // may bind the callId, and the model must receive a structured error.
        val engine2 = ScriptedRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "file_read", input = """{"q":"b"}""") },
                { textAssistant("知道了") },
            ),
        )
        val run2Chunks = durableKernel(engine2, flags).run(
            session(listOf(UIMessage.user("换个参数查")), listOf(readOnly), runId),
        ).toList()

        assertEquals("the mismatched call never executed", 1, executions.get())
        assertEquals("no sibling row minted for the callId", 1, ledger.listByRun(runId).size)
        assertEquals(ToolEffectStatus.FINISHED, ledger.getByToolCallId("call_1")!!.status)
        assertEquals("the loop stayed alive for the model's next round", 2, engine2.requests.size)
        val roundTwoTool = engine2.requests[1].messages.last().getTools().single()
        assertTrue(roundTwoTool.isExecuted)
        val errorOutput = roundTwoTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(errorOutput.contains("\"status\":\"error\""))
        assertTrue(errorOutput.contains("tool_effect_protocol_mismatch"))
        assertEquals(
            "知道了",
            (run2Chunks.last() as GenerationChunk.Messages).messages.last()
                .parts.filterIsInstance<UIMessagePart.Text>().single().text,
        )
    }

    // ---- helpers ----

    private fun toolCallAssistant(
        callId: String,
        toolName: String,
        input: String = "{}",
    ): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool(toolCallId = callId, toolName = toolName, input = input)),
    )

    // textAssistant lives at file level: the nested ScriptedRoundEngine's
    // lambdas need it without an outer-class receiver.

    private fun approveCall(messages: List<UIMessage>, toolCallId: String): List<UIMessage> =
        messages.map { message ->
            message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                        part.copy(approvalState = ToolApprovalState.Approved)
                    } else {
                        part
                    }
                },
            )
        }
}

private fun textAssistant(text: String): UIMessage = UIMessage(
    role = MessageRole.ASSISTANT,
    parts = listOf(UIMessagePart.Text(text)),
)
