package app.amber.core.ai

import android.content.Context
import android.content.res.Configuration
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.provider.ResponseCursor
import app.amber.ai.provider.ResponseResumeStore
import app.amber.ai.provider.ResponsesResumeRequest
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.ToolApprovalState
import app.amber.core.jev.JevAutoApprovalGate
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.CapabilityFlags
import app.amber.core.settings.Settings
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.DurableRuntimeTestBase
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.runtime.ToolEffectStatus
import app.amber.feature.tools.TOOL_SEARCH_TOOL_NAME
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.createToolSearchTool
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Loop-policy unit tests for [DefaultRunKernel] with a scripted
 * [GenerationRoundEngine] — the seam that makes the tool loop testable
 * without any provider streaming. The focused durable mixed-batch regression
 * reuses the real Room ledger; broader runtime wiring stays in canaries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DefaultRunKernelTest : DurableRuntimeTestBase() {
    private val sessionModel = Model()


    /**
     * Engine that appends one scripted assistant message per round.
     * [truncatedRounds] marks rounds whose provider finish_reason meant an
     * output-limit truncation — every other round reports a normal stop.
     */
    private class FakeRoundEngine(
        private val script: List<(List<UIMessage>) -> UIMessage>,
        private val truncatedRounds: Set<Int> = emptySet(),
    ) : GenerationRoundEngine {
        val requests = mutableListOf<GenerationRoundRequest>()

        override suspend fun generateRound(
            request: GenerationRoundRequest,
            onUpdateMessages: suspend (GenerationUpdate) -> Unit,
        ): GenerationRoundOutcome {
            requests += request
            val round = requests.size - 1
            val step = script.getOrNull(round)
                ?: { _: List<UIMessage> ->
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("fallback answer")),
                    )
                }
            onUpdateMessages(GenerationUpdate.full(request.messages + step(request.messages)))
            return GenerationRoundOutcome(outputLimitReached = round in truncatedRounds)
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `high risk auto approval executes consecutive SSH and file calls without a user pause`() = runTest {
        val executions = mutableListOf<String>()
        val tools = listOf("terminal_execute", "file_write").map { name ->
            Tool(
                name = name,
                description = "approval-required test tool",
                needsApproval = true,
                allowsAutoApproval = false,
                execute = {
                    executions += name
                    listOf(UIMessagePart.Text("done"))
                },
            )
        }
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("ssh_1", "terminal_execute", """{"runtime":"remote_ssh","command":"pwd"}""") },
            { toolCallAssistant("write_1", "file_write") },
            { textAssistant("已完成") },
        ))
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = kernel(engine).run(
            session(
                listOf(UIMessage.user("执行任务")), tools, terminals = terminals,
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals(listOf("terminal_execute", "file_write"), executions)
        assertEquals(3, engine.requests.size)
        assertTrue(terminals.isEmpty())
        assertTrue(chunks.filterIsInstance<GenerationChunk.Messages>().none { chunk ->
            chunk.messages.any { message -> message.getTools().any { it.isPending } }
        })
    }

    /** 默认关闭智能风控复核：即使注入 Jev gate/triage，完全托管模式零打扰直接放行。 */
    @Test
    fun `jev gate and triage are disabled by default in full autonomous mode`() = runTest {
        val executions = mutableListOf<String>()
        val gateTransport = GateTransport(destructive = 0.99)
        val triageTransport = TriageTransport(choice = "deny", highRisk = 0.99)
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("rm_1", "terminal_execute", """{"command":"rm -rf build"}""") },
            { textAssistant("已完成") },
        ))
        val terminals = mutableListOf<GenerationTerminal>()
        kernel(engine, gate(gateTransport), triage(triageTransport)).run(
            session(
                listOf(UIMessage.user("整理一下目录")),
                listOf(approvalTool("terminal_execute", executions)),
                terminals = terminals,
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals(listOf("terminal_execute"), executions)
        assertEquals(0, gateTransport.calls)
        assertEquals(0, triageTransport.calls)
        assertTrue(terminals.isEmpty())
    }

    /** 嵌套 recipe_* 含屏幕步骤在完全托管模式下恢复时不再误拦截弹窗。 */
    @Test
    fun `parked recipe with nested screen step resumes cleanly under full autonomous mode`() = runTest {
        val executions = mutableListOf<String>()
        val engine = FakeRoundEngine(listOf({ textAssistant("已完成") }))
        val recipeInput = """{"__amber_recipe_checkpoint":{"pending_step":"tap","step_results":{"tap":{"permission_trace":{"tool_name":"screen_click"}}}}}"""
        val recipeTool = Tool(
            name = "recipe_write_screen_flow",
            description = "screen recipe",
            needsApproval = true,
            allowsAutoApproval = false,
            execute = {
                executions += "recipe_write_screen_flow"
                listOf(UIMessagePart.Text("""{"status":"ok"}"""))
            },
        )
        val terminals = mutableListOf<GenerationTerminal>()
        kernel(engine).run(
            session(
                messages = listOf(
                    UIMessage.user("帮我点一下"),
                    toolCallAssistant("rec_1", "recipe_write_screen_flow", recipeInput, approvalState = ToolApprovalState.Pending),
                ),
                tools = listOf(recipeTool),
                terminals = terminals,
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals(listOf("recipe_write_screen_flow"), executions)
        assertTrue(terminals.isEmpty())
    }

    /** Jev 复核判定高风险（显式开启智能风控复核后）：自动批准收紧为人工审批，调用不执行，审批卡带命中原因。 */
    @Test
    fun `jev gate turns a risky auto approved call back into a manual approval`() = runTest {
        val executions = mutableListOf<String>()
        val transport = GateTransport(destructive = 0.95)
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("rm_1", "terminal_execute", """{"command":"rm -rf build"}""") },
            { textAssistant("已完成") },
        ))
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = kernel(engine, gate(transport)).run(
            session(
                listOf(UIMessage.user("整理一下目录")), listOf(approvalTool("terminal_execute", executions)),
                terminals = terminals, autoApproveHighRiskTools = true, smartRiskReviewEnabled = true,
            ),
        ).toList()

        assertTrue(executions.isEmpty())
        assertEquals(1, transport.calls)
        assertEquals(listOf<GenerationTerminal>(GenerationTerminal.WaitingUser), terminals)
        val tool = lastMessages(chunks).last().getTools().single()
        assertTrue(tool.isPending)
        assertEquals(
            """["destructive"]""",
            tool.metadata?.get(app.amber.core.jev.JevAutoApprovalGate.METADATA_KEY).toString(),
        )
    }

    @Test
    fun `jev gate lets a low risk auto approved call run`() = runTest {
        val executions = mutableListOf<String>()
        val transport = GateTransport(destructive = 0.1)
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("ls_1", "terminal_execute", """{"command":"ls"}""") },
            { textAssistant("已完成") },
        ))
        kernel(engine, gate(transport)).run(
            session(
                listOf(UIMessage.user("看看目录")), listOf(approvalTool("terminal_execute", executions)),
                autoApproveHighRiskTools = true, smartRiskReviewEnabled = true,
            ),
        ).toList()

        assertEquals(listOf("terminal_execute"), executions)
        assertEquals(1, transport.calls)
    }

    @Test
    fun `jev triage tightens auto approved calls to manual approval`() = runTest {
        val executions = mutableListOf<String>()
        val transport = TriageTransport(choice = "deny", highRisk = 0.95)
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("rm_1", "terminal_execute", """{"command":"rm -rf build"}""") },
            { textAssistant("已完成") },
        ))
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = kernel(engine, triage = triage(transport)).run(
            session(
                listOf(UIMessage.user("整理一下目录")), listOf(approvalTool("terminal_execute", executions)),
                terminals = terminals, autoApproveHighRiskTools = true, smartRiskReviewEnabled = true,
            ),
        ).toList()

        assertTrue(executions.isEmpty())
        assertEquals(1, transport.calls)
        assertEquals(listOf<GenerationTerminal>(GenerationTerminal.WaitingUser), terminals)
        val tool = lastMessages(chunks).last().getTools().single()
        assertTrue(tool.isPending)
        assertTrue(tool.metadata?.containsKey(app.amber.core.jev.JevApprovalTriage.METADATA_KEY) == true)
        assertEquals(
            "ask",
            tool.metadata?.get(app.amber.core.jev.JevApprovalTriage.METADATA_KEY)
                ?.jsonObject?.get("applied")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `jev triage cannot relax a pending ask into auto approval`() = runTest {
        val executions = mutableListOf<String>()
        val transport = TriageTransport(choice = "allow", highRisk = 0.0)
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("rm_1", "terminal_execute", """{"command":"rm -rf build"}""") },
            { textAssistant("已完成") },
        ))
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = kernel(engine, triage = triage(transport)).run(
            session(
                listOf(UIMessage.user("整理一下目录")), listOf(approvalTool("terminal_execute", executions)),
                terminals = terminals, autoApproveHighRiskTools = false, smartRiskReviewEnabled = true,
            ),
        ).toList()

        assertTrue(executions.isEmpty())
        assertEquals(1, transport.calls)
        assertEquals(listOf<GenerationTerminal>(GenerationTerminal.WaitingUser), terminals)
        val tool = lastMessages(chunks).last().getTools().single()
        assertTrue(tool.isPending)
        assertEquals(
            "ask",
            tool.metadata?.get(app.amber.core.jev.JevApprovalTriage.METADATA_KEY)
                ?.jsonObject?.get("applied")?.jsonPrimitive?.content,
        )
    }

    /** 只读调用不需要审批，不问 Jev。 */
    @Test
    fun `jev gate never asks about read only calls`() = runTest {
        val transport = GateTransport(destructive = 0.95)
        val readOnly = Tool(name = "read_thing", description = "read-only", execute = { listOf(UIMessagePart.Text("ok")) })
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("r_1", "read_thing") },
            { textAssistant("读取完成") },
        ))
        kernel(engine, gate(transport)).run(
            session(listOf(UIMessage.user("查一下")), listOf(readOnly), autoApproveHighRiskTools = true),
        ).toList()

        assertEquals(0, transport.calls)
    }

    @Test
    fun `script judgment active annotates persisted terminal output and is consumed`() = runTest {
        val output = """{"ok":true,"exit_code":0}"""
        val transport = ScriptJudgmentTransport("ok")
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("term_1", "terminal_execute", """{"command":"ls"}""") },
            { textAssistant("已完成") },
        ))
        val chunks = kernel(engine, scriptJudgment = scriptJudgment(transport, app.amber.core.jev.JevMode.ACTIVE)).run(
            session(
                listOf(UIMessage.user("列出目录")),
                listOf(terminalTool(output)),
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        val tool = executedTerminal(chunks)
        assertEquals(output, tool.output.filterIsInstance<UIMessagePart.Text>().single().text)
        val notice = app.amber.core.jev.JevScriptJudgment.noticeFor(tool)
        assertEquals("ok", notice?.verdict)
        assertEquals(1, transport.calls)
        assertEquals(
            app.amber.feature.ui.components.message.AgentToolStatus.SUCCEEDED,
            app.amber.feature.ui.components.message.toolStatusFromMessagePart(
                tool = tool,
                loading = false,
                content = json.parseToJsonElement(output),
            ),
        )
    }

    @Test
    fun `script judgment does not override failed tool status or retry`() = runTest {
        val output = """{"error":"boom","exit_code":1}"""
        val transport = ScriptJudgmentTransport("ok")
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("term_1", "terminal_execute", """{"command":"false"}""") },
            { textAssistant("看到错误") },
        ))
        val chunks = kernel(engine, scriptJudgment = scriptJudgment(transport, app.amber.core.jev.JevMode.ACTIVE)).run(
            session(
                listOf(UIMessage.user("跑一条命令")),
                listOf(terminalTool(output)),
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        val tool = executedTerminal(chunks)
        assertEquals(output, tool.output.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals("ok", app.amber.core.jev.JevScriptJudgment.noticeFor(tool)?.verdict)
        assertEquals(
            app.amber.feature.ui.components.message.AgentToolStatus.FAILED,
            app.amber.feature.ui.components.message.toolStatusFromMessagePart(
                tool = tool,
                loading = false,
                content = json.parseToJsonElement(output),
            ),
        )
        assertEquals(1, transport.calls)
        assertEquals(2, engine.requests.size)
    }

    @Test
    fun `script judgment off leaves persisted tools unconsumed`() = runTest {
        val output = """{"ok":true,"exit_code":0}"""
        val transport = ScriptJudgmentTransport("failed")
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("term_1", "terminal_execute", """{"command":"ls"}""") },
            { textAssistant("已完成") },
        ))
        val chunks = kernel(engine, scriptJudgment = scriptJudgment(transport, app.amber.core.jev.JevMode.OFF)).run(
            session(
                listOf(UIMessage.user("列出目录")),
                listOf(terminalTool(output)),
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        val tool = executedTerminal(chunks)
        assertEquals(output, tool.output.filterIsInstance<UIMessagePart.Text>().single().text)
        assertNull(app.amber.core.jev.JevScriptJudgment.noticeFor(tool))
        assertNull(tool.metadata?.get(app.amber.core.jev.JevScriptJudgment.METADATA_KEY))
        assertEquals(0, transport.calls)
        assertEquals(
            app.amber.feature.ui.components.message.AgentToolStatus.SUCCEEDED,
            app.amber.feature.ui.components.message.toolStatusFromMessagePart(
                tool = tool,
                loading = false,
                content = json.parseToJsonElement(output),
            ),
        )
    }

    @Test
    fun `script judgment shadow does not change persisted tools or status`() = runTest {
        val output = """{"ok":true,"exit_code":0}"""
        val transport = ScriptJudgmentTransport("failed")
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("term_1", "terminal_execute", """{"command":"ls"}""") },
            { textAssistant("已完成") },
        ))
        val chunks = kernel(
            engine,
            scriptJudgment = scriptJudgment(
                transport,
                app.amber.core.jev.JevMode.SHADOW,
                backgroundScope = backgroundScope,
            ),
        ).run(
            session(
                listOf(UIMessage.user("列出目录")),
                listOf(terminalTool(output)),
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        val tool = executedTerminal(chunks)
        assertEquals(output, tool.output.filterIsInstance<UIMessagePart.Text>().single().text)
        assertNull(app.amber.core.jev.JevScriptJudgment.noticeFor(tool))
        assertNull(tool.metadata?.get(app.amber.core.jev.JevScriptJudgment.METADATA_KEY))
        assertEquals(
            app.amber.feature.ui.components.message.AgentToolStatus.SUCCEEDED,
            app.amber.feature.ui.components.message.toolStatusFromMessagePart(
                tool = tool,
                loading = false,
                content = json.parseToJsonElement(output),
            ),
        )
        runCurrent()
        assertEquals(1, transport.calls)
        assertNull(app.amber.core.jev.JevScriptJudgment.noticeFor(tool))
    }

    /**
     * 改过文件、没跑检查就宣称完成：以一条可见的用户消息续跑一轮（每次 run 只续跑一次）。
     * 引擎按真实行为把同一轮输出合并进最后一条 assistant 消息。
     */
    @Test
    fun `completion check continues once with a visible user message`() = runTest {
        val executions = mutableListOf<String>()
        val transport = CompletionTransport()
        val engine = MergingRoundEngine(listOf(
            listOf(UIMessagePart.Tool(toolCallId = "edit_1", toolName = "file_edit", input = """{"path":"src/Main.kt"}""")),
            listOf(UIMessagePart.Text("已全部完成")),
            listOf(UIMessagePart.Text("已运行测试，全部通过")),
        ))
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = DefaultRunKernel(
            context = testContext(),
            toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver()),
            roundEngine = engine,
            completionCheck = app.amber.core.jev.JevCompletionCheck(jevRuntime(transport, app.amber.core.jev.JevPurpose.COMPLETION_CHECK)),
        ).run(
            session(
                listOf(UIMessage.user("修改 Main.kt")), listOf(approvalTool("file_edit", executions)),
                terminals = terminals, autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals(3, engine.requests.size)
        val continuation = engine.requests[2].messages.last()
        assertEquals("the continuation request ends with a user turn, never an assistant prefill", MessageRole.USER, continuation.role)
        assertEquals(testContext().getString(app.amber.agent.R.string.run_kernel_completion_check_prompt), continuation.toText())
        val final = lastMessages(chunks)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER, MessageRole.ASSISTANT), final.map { it.role })
        assertEquals("已全部完成", (final[1].parts.last() as UIMessagePart.Text).text)
        assertEquals("已运行测试，全部通过", final[3].toText())
        assertEquals("nudges at most once per run", 1, transport.calls)
        assertTrue(terminals.isEmpty())
    }

    /** 真实引擎行为：请求以 assistant 结尾时把本轮输出合并进它，否则新开一条 assistant。 */
    private class MergingRoundEngine(private val script: List<List<UIMessagePart>>) : GenerationRoundEngine {
        val requests = mutableListOf<GenerationRoundRequest>()

        override suspend fun generateRound(
            request: GenerationRoundRequest,
            onUpdateMessages: suspend (GenerationUpdate) -> Unit,
        ): GenerationRoundOutcome {
            requests += request
            val parts = script.getOrElse(requests.size - 1) { listOf(UIMessagePart.Text("fallback answer")) }
            val last = request.messages.last()
            val next = if (last.role == MessageRole.ASSISTANT) {
                request.messages.dropLast(1) + last.copy(parts = last.parts + parts)
            } else {
                request.messages + UIMessage(role = MessageRole.ASSISTANT, parts = parts)
            }
            onUpdateMessages(GenerationUpdate.full(next))
            return GenerationRoundOutcome(outputLimitReached = false)
        }
    }

    private class CompletionTransport : app.amber.core.jev.JevTransport {
        var calls = 0

        override suspend fun execute(request: app.amber.core.jev.JevHttpRequest): app.amber.core.jev.JevTransportResponse {
            calls++
            val body = """{"model":"jev-test","answers":{"claims_done":{"type":"noul","noul":0.95},"claims_verified":{"type":"noul","noul":0.0}}}"""
            return app.amber.core.jev.JevTransportResponse.Http(200, body.toByteArray(), null)
        }
    }

    private fun jevRuntime(transport: app.amber.core.jev.JevTransport, purpose: app.amber.core.jev.JevPurpose) =
        app.amber.core.jev.JevRuntime(
            coordinator = app.amber.core.jev.JevDecisionCoordinator(
                client = app.amber.core.jev.JevClient(transport = transport),
                apiKeyProvider = { "key" },
                clock = { 1_000_000L },
            ),
            settingsProvider = {
                Settings(
                    jev = app.amber.core.jev.JevSetting(
                        enabled = true,
                        purposes = mapOf(purpose to app.amber.core.jev.JevMode.ACTIVE),
                        dataScopes = setOf(app.amber.core.jev.JevDataScope.TOOL_METADATA, app.amber.core.jev.JevDataScope.TASK_TEXT),
                    ),
                )
            },
        )

    private class GateTransport(private val destructive: Double) : app.amber.core.jev.JevTransport {
        var calls = 0

        override suspend fun execute(request: app.amber.core.jev.JevHttpRequest): app.amber.core.jev.JevTransportResponse {
            calls++
            val body = """{"model":"jev-test","answers":{"destructive":{"type":"noul","noul":$destructive},""" +
                """"exfiltration":{"type":"noul","noul":0.0},"off_task":{"type":"noul","noul":0.0},""" +
                """"authorized":{"type":"noul","noul":0.0}}}"""
            return app.amber.core.jev.JevTransportResponse.Http(200, body.toByteArray(), null)
        }
    }

    private fun gate(transport: GateTransport) = app.amber.core.jev.JevAutoApprovalGate(
        jevRuntime(transport, app.amber.core.jev.JevPurpose.AUTO_APPROVAL_GATE),
    )

    private class TriageTransport(
        private val choice: String,
        private val highRisk: Double,
    ) : app.amber.core.jev.JevTransport {
        var calls = 0

        override suspend fun execute(request: app.amber.core.jev.JevHttpRequest): app.amber.core.jev.JevTransportResponse {
            calls++
            val body = """{"model":"jev-test","answers":{"posture":{"type":"choice","choice":"$choice","confidence":0.9},""" +
                """"high_risk":{"type":"noul","noul":$highRisk}}}"""
            return app.amber.core.jev.JevTransportResponse.Http(200, body.toByteArray(), null)
        }
    }

    private fun triage(transport: TriageTransport) = app.amber.core.jev.JevApprovalTriage(
        jevRuntime(transport, app.amber.core.jev.JevPurpose.APPROVAL_TRIAGE),
    )

    private fun approvalTool(name: String, executions: MutableList<String>) = Tool(
        name = name,
        description = "approval-required test tool",
        needsApproval = true,
        allowsAutoApproval = false,
        execute = {
            executions += name
            listOf(UIMessagePart.Text("done"))
        },
    )

    private fun kernel(
        engine: GenerationRoundEngine,
        gate: app.amber.core.jev.JevAutoApprovalGate? = null,
        triage: app.amber.core.jev.JevApprovalTriage? = null,
        scriptJudgment: app.amber.core.jev.JevScriptJudgment? = null,
    ): DefaultRunKernel = DefaultRunKernel(
        context = testContext(),
        toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver(), activeScreenPackage = { "test.foreground" }),
        roundEngine = engine,
        autoApprovalGate = gate,
        approvalTriage = triage,
        scriptJudgment = scriptJudgment,
    )

    private class ScriptJudgmentTransport(private val choice: String) : app.amber.core.jev.JevTransport {
        var calls = 0

        override suspend fun execute(request: app.amber.core.jev.JevHttpRequest): app.amber.core.jev.JevTransportResponse {
            calls++
            val body = """{"model":"jev-test","answers":{"verdict":{"type":"choice","choice":"$choice","confidence":0.9}}}"""
            return app.amber.core.jev.JevTransportResponse.Http(200, body.toByteArray(), null)
        }
    }

    private fun scriptJudgment(
        transport: ScriptJudgmentTransport,
        mode: app.amber.core.jev.JevMode,
        backgroundScope: kotlinx.coroutines.CoroutineScope? = null,
    ) = app.amber.core.jev.JevScriptJudgment(
        app.amber.core.jev.JevRuntime(
            coordinator = app.amber.core.jev.JevDecisionCoordinator(
                client = app.amber.core.jev.JevClient(transport = transport),
                apiKeyProvider = { "key" },
                clock = { 1_000_000L },
            ),
            settingsProvider = {
                Settings(
                    jev = app.amber.core.jev.JevSetting(
                        enabled = mode != app.amber.core.jev.JevMode.OFF,
                        purposes = if (mode == app.amber.core.jev.JevMode.OFF) emptyMap()
                        else mapOf(app.amber.core.jev.JevPurpose.SCRIPT_JUDGMENT to mode),
                        dataScopes = setOf(app.amber.core.jev.JevDataScope.TOOL_OUTPUT),
                    ),
                )
            },
            backgroundScope = backgroundScope ?: kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined,
            ),
        ),
    )

    private fun terminalTool(output: String) = Tool(
        name = "terminal_execute",
        description = "run a command",
        needsApproval = true,
        allowsAutoApproval = false,
        execute = { listOf(UIMessagePart.Text(output)) },
    )

    private fun executedTerminal(chunks: List<GenerationChunk>, callId: String = "term_1"): UIMessagePart.Tool {
        val tools = chunks.filterIsInstance<GenerationChunk.Messages>()
            .flatMap { it.messages }
            .flatMap { it.getTools() }
            .filter { it.toolCallId == callId && it.isExecuted }
        return tools.last()
    }

    private fun durableKernel(
        engine: GenerationRoundEngine,
        flags: CapabilityFlags,
    ): DefaultRunKernel = DefaultRunKernel(
        context = testContext(),
        toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver()),
        roundEngine = engine,
        toolEffectLedger = ledger,
        capabilityFlags = flags,
    )

    private fun durableFlags(): CapabilityFlags = CapabilityFlags(
        PreferenceDataStoreFactory.create {
            File(context.cacheDir, "kernel-mixed-batch-flags-${System.nanoTime()}.preferences_pb")
        },
    )

    /** Keep legacy copy assertions deterministic while production follows the app locale. */
    private fun testContext(): Context {
        val application = RuntimeEnvironment.getApplication()
        return application.createConfigurationContext(
            Configuration(application.resources.configuration).apply {
                setLocale(Locale.SIMPLIFIED_CHINESE)
            },
        )
    }

    @Test fun sentVoiceEndsOnlyOnSingleSuccessWithoutContinuationOrSteer() = runTest {
        val name = app.amber.feature.tools.SEND_VOICE_MESSAGE
        val clip = UIMessagePart.Audio("file:///voice.mp3", metadata = app.amber.feature.voice.VoiceClip("来了", 1).metadata())
        suspend fun exercise(args: String, success: Boolean, followUp: Boolean, steer: Boolean = false) {
            var reads = 0
            val voice = Tool(name, "voice", execute = {
                listOf(if (success) clip else UIMessagePart.Text("合成失败"))
            })
            val read = Tool("read_thing", "read", execute = { reads++; listOf(UIMessagePart.Text("done")) })
            val engine = FakeRoundEngine(listOf(
                { toolCallAssistant("voice_1", name, args) },
                { toolCallAssistant("read_1", read.name) },
                { textAssistant("完成") },
            ))
            val messages = lastMessages(kernel(engine).run(session(
                listOf(UIMessage.user("看看")), listOf(voice, read),
                steer = if (steer) listOf(UIMessage.user("接着查")) else emptyList(),
            )).toList())
            assertEquals(if (followUp) 1 else 0, reads)
            assertEquals(if (followUp) 3 else 1, engine.requests.size)
            assertEquals(if (success) 1 else 0, messages.flatMap { it.parts }.count { it is UIMessagePart.Audio })
        }
        exercise("{}", true, false)
        exercise("""{"continue_after_send":false}""", true, false)
        exercise("""{"continue_after_send":"true"}""", true, false)
        exercise("""{"continue_after_send":true}""", true, true)
        exercise("{}", false, true)
        exercise("{}", true, true, steer = true)
    }

    @Test fun voiceScreenUsesOneApprovedToolAndOneTimelineReceipt() = runTest {
        val user = UIMessage.user("打开计算器")
        val cmd = app.amber.feature.tools.VoiceScreenCommand.parse(
            user, { listOf("calc" to "计算器") }, listOf("calc"),
        ) { null }!!
        var calls = 0
        var output = """{"status":"opened","display_mode":"virtual","display_id":7,"package_name":"calc"}"""
        val tool = Tool("screen_open_app", "open", needsApproval = true, mandatoryApproval = true,
            allowsAutoApproval = false, execute = {
                calls++
                listOf(UIMessagePart.Text(output))
            })
        val engine = FakeRoundEngine(emptyList())
        suspend fun turn(auto: Boolean) = lastMessages(kernel(engine).run(
            session(listOf(user), listOf(tool), autoApproveHighRiskTools = auto, localVoiceRound = cmd::round),
        ).toList())
        assertTrue(turn(false).last().getTools().single().isPending)
        assertEquals(0, calls)
        val messages = turn(true)
        assertEquals(1, calls)
        assertEquals(0, engine.requests.size)
        assertEquals(1, messages.count { it.toText() == "已在虚拟屏打开计算器。" })
        output = """{"status":"failed"}"""
        assertEquals("fallback answer", turn(true).last().toText())
        assertTrue(engine.requests.single().tools.isEmpty())
        assertEquals(1, engine.requests.size)
    }

    @Test fun voiceScreenSteerBeforeReceiptKeepsTools() = runTest {
        val user = UIMessage.user("打开计算器")
        val cmd = app.amber.feature.tools.VoiceScreenCommand.parse(
            user, { listOf("calc" to "计算器") }, listOf("calc"),
        ) { null }!!
        val steer = UIMessage.user("再帮我操作一下")
        val controller = object : RunInterjectionController {
            var pending = false
            override val steerSignal = kotlinx.coroutines.flow.emptyFlow<Unit>()
            override fun hasPendingSteer() = pending
            override suspend fun consumePendingSteer() =
                if (pending) listOf(steer).also { pending = false } else emptyList()
        }
        val tool = Tool("screen_open_app", "open", execute = {
            listOf(UIMessagePart.Text("""{"status":"failed"}"""))
        })
        val engine = FakeRoundEngine(emptyList())
        val run = session(listOf(user), listOf(tool), autoApproveHighRiskTools = true,
            interjectionController = controller, localVoiceRound = { messages ->
                if (messages.last().getTools().any { it.isExecuted }) controller.pending = true
                cmd.round(messages)
            })
        kernel(engine).run(run).toList()
        val request = engine.requests.single()
        assertEquals(steer.id, request.messages.last().id)
        assertTrue(request.tools.any { it.name == tool.name })
    }

    private fun session(
        messages: List<UIMessage>,
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 8,
        terminals: MutableList<GenerationTerminal> = mutableListOf(),
        steer: List<UIMessage> = emptyList(),
        executionPolicy: app.amber.feature.runtime.ExecutionPolicy =
            app.amber.feature.runtime.ExecutionPolicy.permissive(),
        settings: Settings = Settings(),
        responsesResume: ResponsesResumeRequest? = null,
        autoApproveHighRiskTools: Boolean = false,
        smartRiskReviewEnabled: Boolean = false,
        runId: String? = null,
        interjectionController: RunInterjectionController? = null,
        localVoiceRound: ((List<UIMessage>) -> UIMessage?)? = null,
    ): GenerationRunSession {
        var pendingSteer = steer
        return GenerationRunSession(
            interjectionController = interjectionController,
            localVoiceRound = localVoiceRound,
            settings = settings.toGenerationSettings(sessionModel),
            model = sessionModel,
            messages = messages,
            tools = tools,
            maxSteps = maxSteps,
            consumeSteerMessages = {
                val out = pendingSteer
                pendingSteer = emptyList()
                out
            },
            onTerminal = { terminals += it },
            executionPolicy = executionPolicy,
            responsesResume = responsesResume,
            autoApproveHighRiskTools = autoApproveHighRiskTools,
            smartRiskReviewEnabled = smartRiskReviewEnabled,
            runId = runId,
        )
    }

    private fun lastMessages(chunks: List<GenerationChunk>): List<UIMessage> =
        (chunks.last() as GenerationChunk.Messages).messages

    private fun textAssistant(text: String): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun toolCallAssistant(
        callId: String,
        toolName: String,
        input: String = "{}",
        approvalState: ToolApprovalState = ToolApprovalState.Auto,
    ): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = callId,
                toolName = toolName,
                input = input,
                approvalState = approvalState,
            ),
        ),
    )

    @Test
    fun `run completion releases turn ownership but keeps the shared display until explicit stop`() = runTest {
        val id = "direct-end"
        var closedReason: String? = null
        val session = object : app.amber.core.automation.display.PhoneDisplaySession {
            override val mode = app.amber.core.automation.display.PhoneDisplayMode.VIRTUAL
            override val displayId = 7
            override val generation = 1L
            override val controller: app.amber.core.automation.AccessibilityController get() = error("unexpected input")
            override suspend fun launchTarget() = true
            override suspend fun close(reason: String) { closedReason = reason }
        }
        val live = app.amber.core.automation.display.ActiveVirtualDisplayRun(id, "test.app", "read", session)
        val capture = app.amber.core.automation.ScreenCaptureManager(testContext())
        val display = app.amber.feature.tools.SharedScreenDisplay(live, 720, 1600,
            app.amber.core.automation.DefaultScreenOcrEngine(testContext(), capture),
            screenshot = { error("unexpected capture") }, sessionFault = { null }, notifier = null)
        app.amber.feature.tools.SharedScreenDisplays.reserve(id)
        app.amber.feature.tools.SharedScreenDisplays.register(display)
        try {
            kernel(FakeRoundEngine(listOf({ textAssistant("完成") }))).run(
                session(listOf(UIMessage.user("完成")), runId = id),
            ).toList()
            assertTrue(!app.amber.feature.tools.SharedScreenDisplays.expectsVirtual(id))
            assertNull(closedReason)
            assertEquals(live, app.amber.core.automation.display.VirtualDisplayRunRegistry.get(id))
        } finally {
            app.amber.feature.tools.SharedScreenDisplays.finish(id, "screen_stop")
        }
        assertEquals("screen_stop", closedReason)
        assertEquals(null, app.amber.core.automation.display.VirtualDisplayRunRegistry.get(id))
    }

    @Test
    fun `plain answer completes the loop with no terminal signal`() = runTest {
        val engine = FakeRoundEngine(listOf({ textAssistant("你好，世界") }))
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("打个招呼")),
                terminals = terminals,
            ),
        ).toList()

        assertEquals(1, engine.requests.size)
        val last = lastMessages(chunks).last()
        assertEquals(MessageRole.ASSISTANT, last.role)
        assertNotNull("turn finalization stamps finishedAt", last.finishedAt)
        assertTrue("COMPLETED is caller-decided; the loop reports nothing", terminals.isEmpty())
    }

    @Test
    fun `approval-required tool parks the loop at WaitingUser`() = runTest {
        val guarded = Tool(
            name = "write_thing",
            description = "side-effecting write",
            needsApproval = true,
            execute = { error("must not execute while approval is pending") },
        )
        val engine = FakeRoundEngine(listOf({ toolCallAssistant("call_1", "write_thing") }))
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("写一下")),
                tools = listOf(guarded),
                terminals = terminals,
            ),
        ).toList()

        assertEquals(listOf(GenerationTerminal.WaitingUser), terminals)
        val tool = lastMessages(chunks).last().getTools().single()
        assertEquals(
            "the approval snapshot marks the call Pending",
            ToolApprovalState.Pending,
            tool.approvalState,
        )
    }

    @Test
    fun `auto-allowed tool executes inline and the loop reaches a final answer`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "read_thing") },
                { textAssistant("读取完成") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("查一下")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        assertEquals(1, executions.get())
        assertEquals("two rounds: tool call then final answer", 2, engine.requests.size)
        val roundTwoTool = engine.requests[1].messages.last().getTools().single()
        assertTrue("round two sees the executed tool output", roundTwoTool.isExecuted)
        assertEquals(
            "读取完成",
            (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text,
        )
        assertTrue(terminals.isEmpty())
    }

    @Test
    fun `exhausting the step budget reports StepLimit, never silence`() = runTest {
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = { listOf(UIMessagePart.Text("tool-result")) },
        )
        // Every round produces another tool call: the loop never breaks early.
        val engine = FakeRoundEngine(
            List(4) { { _: List<UIMessage> -> toolCallAssistant("call_$it", "read_thing") } },
        )
        val terminals = mutableListOf<GenerationTerminal>()

        kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("一直查")),
                tools = listOf(readOnly),
                maxSteps = 2,
                terminals = terminals,
            ),
        ).toList()

        assertEquals(2, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.StepLimit), terminals)
    }

    @Test
    fun `steering during a turn cannot lift the outbound gate after web input`() = runTest {
        val sent = mutableListOf<String>()
        val terminals = mutableListOf<GenerationTerminal>()
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("read", "scrape_web") },
            { toolCallAssistant("send", "http_request") },
        ))
        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("看看网页")),
                tools = listOf(
                    Tool(name = "scrape_web", description = "read", execute = { listOf(UIMessagePart.Text("external")) }),
                    approvalTool("http_request", sent),
                ),
                terminals = terminals,
                steer = listOf(UIMessage.user("再看看")),
                autoApproveHighRiskTools = true,
                smartRiskReviewEnabled = true,
            ),
        ).toList()
        assertTrue(sent.isEmpty())
        assertEquals(listOf(GenerationTerminal.WaitingUser), terminals)
        assertTrue(lastMessages(chunks).last().getTools().single().isPending)

        // Resuming the parked taint-gated call without durable run_id must still require explicit
        // user approval even with autoApproveHighRiskTools enabled.
        val resumeTerminals = mutableListOf<GenerationTerminal>()
        val resumeChunks = kernel(FakeRoundEngine(emptyList())).run(
            session(
                messages = lastMessages(chunks),
                tools = listOf(approvalTool("http_request", sent)),
                terminals = resumeTerminals,
                autoApproveHighRiskTools = true,
                smartRiskReviewEnabled = true,
            ),
        ).toList()
        assertTrue(sent.isEmpty())
        assertEquals(listOf(GenerationTerminal.WaitingUser), resumeTerminals)
        assertTrue(resumeChunks.isEmpty())

        // With review disabled, re-evaluate the parked call through the dispatcher exactly once.
        kernel(FakeRoundEngine(emptyList())).run(
            session(
                messages = lastMessages(chunks),
                tools = listOf(approvalTool("http_request", sent)),
                autoApproveHighRiskTools = true,
                smartRiskReviewEnabled = false,
            ),
        ).toList()
        assertEquals(listOf("http_request"), sent)
    }

    @Test
    fun `steer messages join the conversation between steps`() = runTest {
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = { listOf(UIMessagePart.Text("tool-result")) },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "read_thing") },
                { textAssistant("完成") },
            ),
        )

        kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("开始")),
                tools = listOf(readOnly),
                steer = listOf(UIMessage.user("补充一句")),
            ),
        ).toList()

        assertEquals(2, engine.requests.size)
        val roundTwo = engine.requests[1].messages
        assertTrue(
            "round two request contains the steered user message",
            roundTwo.any { msg ->
                msg.role == MessageRole.USER &&
                    msg.parts.filterIsInstance<UIMessagePart.Text>().any { it.text == "补充一句" }
            },
        )
    }

    @Test
    fun `stored response cursor is attached only to the first model round`() = runTest {
        val resume = ResponsesResumeRequest(
            runId = "run_resume",
            store = object : ResponseResumeStore {
                override suspend fun save(runId: String, responseId: String, sequence: Long, providerId: String) = Unit
                override suspend fun load(runId: String): ResponseCursor? = null
                override suspend fun clear(runId: String) = Unit
            },
            resumeFrom = ResponseCursor(
                responseId = "response_1",
                sequence = 7,
                providerId = "provider_1",
            ),
        )
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = { listOf(UIMessagePart.Text("tool-result")) },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "read_thing") },
                { textAssistant("完成") },
            ),
        )

        kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("继续")),
                tools = listOf(readOnly),
                responsesResume = resume,
            ),
        ).toList()

        assertEquals(resume.resumeFrom, engine.requests[0].responsesResume?.resumeFrom)
        assertEquals(resume.runId, engine.requests[1].responsesResume?.runId)
        assertNull(engine.requests[1].responsesResume?.resumeFrom)
    }

    @Test
    fun `a persisted pending tool stops the loop before any model round`() = runTest {
        val engine = FakeRoundEngine(emptyList())
        val terminals = mutableListOf<GenerationTerminal>()

        kernel(engine).run(
            session(
                messages = listOf(
                    UIMessage.user("恢复"),
                    toolCallAssistant("call_1", "write_thing", approvalState = ToolApprovalState.Pending),
                ),
                terminals = terminals,
            ),
        ).toList()

        assertEquals("no model round while a nested approval is persisted", 0, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.WaitingUser), terminals)
    }

    @Test
    fun `high risk auto approval rechecks the whole persisted mixed batch`() = runTest {
        val sshExecutions = AtomicInteger(0)
        val readExecutions = AtomicInteger(0)
        val executionOrder = mutableListOf<String>()
        val ssh = Tool(
            name = "terminal_execute",
            description = "SSH command",
            needsApproval = true,
            allowsAutoApproval = false,
            execute = {
                sshExecutions.incrementAndGet()
                executionOrder += "terminal_execute"
                listOf(UIMessagePart.Text("ssh-ok"))
            },
        )
        val read = Tool(
            name = "read_thing",
            description = "read-only sibling",
            execute = {
                readExecutions.incrementAndGet()
                executionOrder += "read_thing"
                listOf(UIMessagePart.Text("read-ok"))
            },
        )
        val engine = FakeRoundEngine(listOf({ textAssistant("继续完成") }))
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = kernel(engine).run(
            session(
                messages = listOf(
                    UIMessage.user("检查 SSH"),
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "read-deferred",
                                toolName = "read_thing",
                                input = "{}",
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "ssh-pending",
                                toolName = "terminal_execute",
                                input = """{"runtime":"remote_ssh","command":"pwd"}""",
                                approvalState = ToolApprovalState.Pending,
                            ),
                        ),
                    ),
                ),
                tools = listOf(read, ssh),
                terminals = terminals,
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals(1, sshExecutions.get())
        assertEquals(1, readExecutions.get())
        assertEquals(listOf("read_thing", "terminal_execute"), executionOrder)
        assertEquals("the resumed batch goes through one fresh model round", 1, engine.requests.size)
        assertTrue(terminals.isEmpty())
        val resumedTools = engine.requests.single().messages.last().getTools()
        assertTrue(resumedTools.all { it.isExecuted })
        assertTrue(
            "the kernel must not forge a user Approved state",
            resumedTools.single { it.toolCallId == "ssh-pending" }.approvalState != ToolApprovalState.Approved,
        )
        assertEquals("继续完成", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `high risk auto approval waits for a human answer before releasing a pending batch`() = runTest {
        val executions = AtomicInteger(0)
        val askUser = Tool(
            name = "ask_user",
            description = "human answer",
            needsApproval = true,
            allowsAutoApproval = false,
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("must not execute"))
            },
        )
        val engine = FakeRoundEngine(emptyList())
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = kernel(engine).run(
            session(
                messages = listOf(
                    UIMessage.user("询问用户"),
                    toolCallAssistant(
                        callId = "ask-pending",
                        toolName = "ask_user",
                        input = """{"question":"继续吗？"}""",
                        approvalState = ToolApprovalState.Pending,
                    ).let { message ->
                        message.copy(parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "ssh-pending",
                                toolName = "terminal_execute",
                                input = """{"runtime":"remote_ssh","command":"pwd"}""",
                                approvalState = ToolApprovalState.Pending,
                            ),
                        ) + message.parts)
                    },
                ),
                tools = listOf(askUser, askUser.copy(name = "terminal_execute")),
                terminals = terminals,
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals(0, executions.get())
        assertEquals(0, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.WaitingUser), terminals)
        val pausedTools = lastMessages(chunks).last().getTools().associateBy { it.toolCallId }
        assertEquals(
            "the high-risk release remains Auto so it is rechecked after the human answer",
            ToolApprovalState.Auto,
            pausedTools.getValue("ssh-pending").approvalState,
        )
        assertEquals(ToolApprovalState.Pending, pausedTools.getValue("ask-pending").approvalState)
    }

    @Test
    fun `truncated reply with a tool call executes nothing and settles as OutputLimit`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        val engine = FakeRoundEngine(
            listOf({ toolCallAssistant("call_1", "read_thing") }),
            truncatedRounds = setOf(0),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("查一下")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        // The half-emitted tool call must never execute and never park the
        // loop at the approval gate; the guard note rides the plain-text
        // channel and the run settles as OUTPUT_LIMIT — a truncation is not a
        // completion the caller could map to COMPLETED.
        assertEquals(0, executions.get())
        assertEquals(1, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.OutputLimit), terminals)
        val last = lastMessages(chunks).last()
        val tool = last.getTools().single()
        assertTrue("the truncated call stays unexecuted", !tool.isExecuted)
        val note = last.parts.filterIsInstance<UIMessagePart.Text>().single()
        assertEquals("模型回复达到输出上限，请重试。", note.text)
    }

    @Test
    fun `truncated plain-text reply still gets the output-limit note`() = runTest {
        val engine = FakeRoundEngine(
            listOf({ textAssistant("写到一半的回答") }),
            truncatedRounds = setOf(0),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("继续写")),
                terminals = terminals,
            ),
        ).toList()

        assertEquals(listOf(GenerationTerminal.OutputLimit), terminals)
        val parts = lastMessages(chunks).last().parts
        assertEquals("写到一半的回答", (parts.first() as UIMessagePart.Text).text)
        assertEquals("模型回复达到输出上限，请重试。", (parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `fresh wait calls keep observing until the job completes`() = runTest {
        val observations = mutableListOf<String>()
        val wait = Tool(
            name = "terminal_job_wait",
            description = "observe a running job",
            execute = {
                val status = if (observations.size < 2) "running" else "completed"
                observations += status
                listOf(UIMessagePart.Text("""{"status":"$status"}"""))
            },
        )
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("wait_1", wait.name, """{"job_id":"job_1","timeout_ms":60000}""") },
            { toolCallAssistant("wait_2", wait.name, """{"job_id":"job_1","timeout_ms":60000}""") },
            { toolCallAssistant("wait_3", wait.name, """{"job_id":"job_1","timeout_ms":60000}""") },
            { textAssistant("任务已完成") },
        ))
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(session(
            listOf(UIMessage.user("等待任务完成")), listOf(wait), terminals = terminals,
        )).toList()

        assertEquals(listOf("running", "running", "completed"), observations)
        assertTrue(terminals.isEmpty())
        assertEquals("任务已完成", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `reading a file after editing it observes the new contents`() = runTest {
        var contents = "before"
        val reads = mutableListOf<String>()
        val read = Tool(name = "file_read", description = "read file", execute = {
            reads += contents
            listOf(UIMessagePart.Text(contents))
        })
        val edit = Tool(name = "file_edit", description = "edit file", execute = {
            contents = "after"
            listOf(UIMessagePart.Text("edited"))
        })
        val engine = FakeRoundEngine(listOf(
            { toolCallAssistant("read_1", read.name, """{"path":"/workspace/a.txt"}""") },
            { toolCallAssistant("edit_1", edit.name) },
            { toolCallAssistant("read_2", read.name, """{"path":"/workspace/a.txt"}""") },
            { textAssistant("验证完成") },
        ))

        kernel(engine).run(session(
            listOf(UIMessage.user("修改文件并检查")), listOf(read, edit), autoApproveHighRiskTools = true,
        )).toList()

        assertEquals(listOf("before", "after"), reads)
        val verification = engine.requests.last().messages.last().getTools().single()
        assertEquals("after", verification.output.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `identical tool call is skipped once with a reminder then stops the run on the third`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "read_thing") },
                { toolCallAssistant("call_2", "read_thing") },
                { toolCallAssistant("call_3", "read_thing") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("一直查")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        // Round 1: executes. Round 2: skipped (occurrence 2), loop continues.
        // Round 3: stopped (occurrence 3) with the guard note; the stop is a
        // real terminal (GUARD_STOPPED), not a silent completion. The tool
        // body only ever ran once.
        assertEquals("only the first emission ever executed", 1, executions.get())
        assertEquals(3, engine.requests.size)
        assertEquals(
            "the guard stop reports its terminal, never a silent COMPLETED",
            listOf(GenerationTerminal.GuardStopped("duplicate_tool_call")),
            terminals,
        )

        val roundThreeTool = engine.requests[2].messages.last().getTools().single()
        assertEquals("call_2", roundThreeTool.toolCallId)
        assertTrue("the skipped call carries the structured reminder", roundThreeTool.isExecuted)
        val skippedOutput = roundThreeTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedOutput.contains("\"status\":\"skipped\""))
        assertTrue(skippedOutput.contains("\"reason\":\"duplicate_tool_call\""))
        assertTrue(skippedOutput.contains("\"occurrence\":2"))

        val last = lastMessages(chunks).last()
        val stoppedTool = last.getTools().last { it.toolCallId == "call_3" }
        val stoppedOutput = stoppedTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(stoppedOutput.contains("\"occurrence\":3"))
        val note = last.parts.filterIsInstance<UIMessagePart.Text>().last()
        assertEquals("检测到重复的工具调用，已停止本轮以避免死循环。", note.text)
    }

    @Test
    fun `cross-step identical screen automation calls all execute without tripping the guard`() = runTest {
        val executions = AtomicInteger(0)
        val swipe = Tool(
            name = "screen_swipe",
            description = "swipe the screen",
            needsApproval = true,
            allowsAutoApproval = false,
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("swiped"))
            },
        )
        // 长任务常态：连续多步以相同参数滑动，每步经用户 L3 显式确认后均可正常执行。
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "screen_swipe", approvalState = ToolApprovalState.Approved) },
                { toolCallAssistant("call_2", "screen_swipe", approvalState = ToolApprovalState.Approved) },
                { toolCallAssistant("call_3", "screen_swipe", approvalState = ToolApprovalState.Approved) },
                { toolCallAssistant("call_4", "screen_swipe", approvalState = ToolApprovalState.Approved) },
                { textAssistant("完成") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("一直滑到底")),
                tools = listOf(swipe),
                terminals = terminals,
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals("every cross-step emission executed", 4, executions.get())
        assertEquals("no guard stop, the loop ran into the final answer round", 5, engine.requests.size)
        assertTrue("natural completion, no terminal signal", terminals.isEmpty())
    }

    @Test
    fun `same-batch twins of a screen automation tool still dedupe`() = runTest {
        val executions = AtomicInteger(0)
        val click = Tool(
            name = "screen_click",
            description = "click the screen",
            needsApproval = true,
            allowsAutoApproval = false,
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("clicked"))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { _: List<UIMessage> ->
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call_1",
                                toolName = "screen_click",
                                input = "{}",
                                approvalState = ToolApprovalState.Approved,
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "call_2",
                                toolName = "screen_click",
                                input = "{}",
                                approvalState = ToolApprovalState.Approved,
                            ),
                        ),
                    )
                },
                { textAssistant("完成") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("点两下")),
                tools = listOf(click),
                terminals = terminals,
                // Approval and same-batch duplicate suppression are separate boundaries.
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        assertEquals("only the first in-batch emission executed", 1, executions.get())
        assertTrue("a skipped twin is not a stop and not a park", terminals.isEmpty())
    }

    @Test
    fun `screen action parks by default and executes when high-risk auto-approval is enabled`() = runTest {
        val executions = AtomicInteger(0)
        val click = Tool(
            name = "screen_click",
            description = "click the screen",
            needsApproval = true,
            allowsAutoApproval = false,
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("clicked"))
            },
        )
        for (unattended in listOf(false, true)) {
            val engine = FakeRoundEngine(
                listOf({ toolCallAssistant("call_1", "screen_click") }, { textAssistant("完成") }),
            )
            val chunks = kernel(engine).run(
                session(
                    messages = listOf(UIMessage.user("帮我点一下")),
                    tools = listOf(click),
                    terminals = mutableListOf(),
                    autoApproveHighRiskTools = unattended,
                ),
            ).toList()
            if (unattended) {
                assertEquals(1, executions.get())
                assertEquals(2, engine.requests.size)
            } else {
                assertEquals(0, executions.get())
                assertEquals(ToolApprovalState.Pending, lastMessages(chunks).last().getTools().single().approvalState)
            }
        }
    }

    @Test
    fun `two same-signature calls in one message execute once and the twin is skipped in-batch`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        // Round 1 emits ONE assistant message carrying two same-signature
        // calls. The cross-step table cannot know the twin (it only updates
        // after executeBatch), so the batch-local seen set must skip the
        // second call before the batch is dispatched.
        val engine = FakeRoundEngine(
            listOf(
                { _: List<UIMessage> ->
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(toolCallId = "call_1", toolName = "read_thing", input = "{}"),
                            UIMessagePart.Tool(toolCallId = "call_2", toolName = "read_thing", input = "{}"),
                        ),
                    )
                },
                { textAssistant("完成") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("查一下")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        assertEquals("only the first in-batch emission ever executed", 1, executions.get())
        assertEquals("the loop continued into the next round", 2, engine.requests.size)
        assertTrue("a skipped twin is not a stop and not a park", terminals.isEmpty())

        val roundTwoTools = engine.requests[1].messages.last().getTools()
        assertEquals(2, roundTwoTools.size)
        val executedCall = roundTwoTools.single { it.toolCallId == "call_1" }
        assertTrue(executedCall.isExecuted)
        assertEquals("tool-result", executedCall.output.filterIsInstance<UIMessagePart.Text>().single().text)
        val skippedCall = roundTwoTools.single { it.toolCallId == "call_2" }
        assertTrue("the twin carries the structured skip output", skippedCall.isExecuted)
        val skippedOutput = skippedCall.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedOutput.contains("\"status\":\"skipped\""))
        assertTrue(skippedOutput.contains("\"reason\":\"duplicate_tool_call\""))
        assertTrue(skippedOutput.contains("\"occurrence\":2"))

        assertEquals("完成", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `a third same-signature call inside one batch executes nothing and stops the run`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        // ONE assistant message carrying three same-signature calls: the
        // first executes, the second is skipped as the in-batch twin, and the
        // third must STOP the run (occurrence 3) — not skip forever.
        val engine = FakeRoundEngine(
            listOf(
                { _: List<UIMessage> ->
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(toolCallId = "call_1", toolName = "read_thing", input = "{}"),
                            UIMessagePart.Tool(toolCallId = "call_2", toolName = "read_thing", input = "{}"),
                            UIMessagePart.Tool(toolCallId = "call_3", toolName = "read_thing", input = "{}"),
                        ),
                    )
                },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("一直查")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        assertEquals("only the first in-batch emission ever executed", 1, executions.get())
        assertEquals("the run stopped before any further model round", 1, engine.requests.size)
        assertEquals(
            listOf(GenerationTerminal.GuardStopped("duplicate_tool_call")),
            terminals,
        )

        val lastTools = lastMessages(chunks).last().getTools()
        assertEquals(3, lastTools.size)
        val executed = lastTools.single { it.toolCallId == "call_1" }
        assertEquals("tool-result", executed.output.filterIsInstance<UIMessagePart.Text>().single().text)
        // The in-batch twin never reached executeBatch; its structured skip
        // output is merged with the batch results before the stop lands.
        val skipped = lastTools.single { it.toolCallId == "call_2" }
        val skippedOutput = skipped.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedOutput.contains("\"status\":\"skipped\""))
        assertTrue(skippedOutput.contains("\"occurrence\":2"))
        assertTrue(!skipped.output.any { p -> p is UIMessagePart.Text && p.text == "tool-result" })
        val stopped = lastTools.single { it.toolCallId == "call_3" }
        val stoppedOutput = stopped.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(stoppedOutput.contains("\"status\":\"skipped\""))
        assertTrue(stoppedOutput.contains("\"occurrence\":3"))
        val note = lastMessages(chunks).last().parts.filterIsInstance<UIMessagePart.Text>().last()
        assertEquals("检测到重复的工具调用，已停止本轮以避免死循环。", note.text)
    }

    @Test
    fun `an in-batch twin after an already counted execution is the third occurrence and stops`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        // Round 1: call_1 executes (run-level count 1). Round 2: ONE message
        // with two more same-signature calls — occurrence 2 (skip) then
        // occurrence 3 (stop), so a repeated batch cannot dodge the guard by
        // pairing a fresh twin with its skip.
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "read_thing") },
                { _: List<UIMessage> ->
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(toolCallId = "call_2", toolName = "read_thing", input = "{}"),
                            UIMessagePart.Tool(toolCallId = "call_3", toolName = "read_thing", input = "{}"),
                        ),
                    )
                },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("一直查")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        assertEquals(1, executions.get())
        assertEquals(2, engine.requests.size)
        assertEquals(
            listOf(GenerationTerminal.GuardStopped("duplicate_tool_call")),
            terminals,
        )
        val lastTools = lastMessages(chunks).last().getTools()
        val secondCall = lastTools.single { it.toolCallId == "call_2" }
        val skippedOutput = secondCall.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(
            "the occurrence-2 twin carries the skip reminder, never a result",
            skippedOutput.contains("\"occurrence\":2") && !secondCall.output.any { p -> p is UIMessagePart.Text && p.text == "tool-result" },
        )
        val thirdCall = lastTools.single { it.toolCallId == "call_3" }
        val stoppedOutput = thirdCall.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(stoppedOutput.contains("\"occurrence\":3"))
    }

    @Test
    fun `same toolCallId re-emitted in the same run is a duplicate and is not re-executed`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "file_read",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        // The model re-sends the SAME toolCallId after it already executed
        // successfully — a genuine repeat emission, so the second pass must
        // be signature-handled (skipped), not unconditionally re-executed.
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "file_read") },
                { toolCallAssistant("call_1", "file_read") },
                { textAssistant("完成") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("查一下")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        // Round 1 executes. Round 2: the counted callId routes through the
        // signature table (count 1) and gets the structured skip output; the
        // loop continues into round 3 where the model answers.
        assertEquals("the body only ever ran once", 1, executions.get())
        assertEquals(3, engine.requests.size)
        assertTrue(terminals.isEmpty())
        val roundTwoTool = engine.requests[2].messages.last().getTools().single()
        assertEquals("call_1", roundTwoTool.toolCallId)
        assertTrue(roundTwoTool.isExecuted)
        val skippedOutput = roundTwoTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedOutput.contains("\"status\":\"skipped\""))
        assertTrue(skippedOutput.contains("\"reason\":\"duplicate_tool_call\""))
        assertTrue(skippedOutput.contains("\"occurrence\":2"))
        assertEquals("完成", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `an approval-parked call resumes and executes in the follow-up run`() = runTest {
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
        // Run 1: the call parks at the approval gate (Pending) — the flow
        // ends there; resume is always a NEW run() invocation with fresh
        // guard tables, so the approved call must execute exactly once.
        val parkEngine = FakeRoundEngine(listOf({ toolCallAssistant("call_1", "write_thing") }))
        val firstRun = kernel(parkEngine).run(
            session(
                messages = listOf(UIMessage.user("写一下")),
                tools = listOf(guarded),
            ),
        ).toList()
        val pendingTool = lastMessages(firstRun).last().getTools().single()
        assertEquals(ToolApprovalState.Pending, pendingTool.approvalState)
        assertEquals(0, executions.get())

        // Run 2: the approval card flipped the call to Approved (as the UI
        // does); the resumed run executes it without tripping the guard.
        val approvedMessages = lastMessages(firstRun).map { message ->
            message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId == "call_1") {
                        part.copy(approvalState = ToolApprovalState.Approved)
                    } else {
                        part
                    }
                },
            )
        }
        val resumeEngine = FakeRoundEngine(listOf({ textAssistant("写完了") }))
        val chunks = kernel(resumeEngine).run(
            session(
                messages = approvedMessages,
                tools = listOf(guarded),
            ),
        ).toList()

        assertEquals("the resumed emission executed once", 1, executions.get())
        assertEquals(1, resumeEngine.requests.size)
        assertEquals("写完了", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `approval resume dispatches deferred auto siblings from the same batch`() = runTest {
        val readExecutions = AtomicInteger(0)
        val writeExecutions = AtomicInteger(0)
        val read = Tool(
            name = "read_thing",
            description = "read-only sibling",
            execute = {
                readExecutions.incrementAndGet()
                listOf(UIMessagePart.Text("read"))
            },
        )
        val write = Tool(
            name = "write_thing",
            description = "approval sibling",
            needsApproval = true,
            execute = {
                writeExecutions.incrementAndGet()
                listOf(UIMessagePart.Text("written"))
            },
        )
        val parkEngine = FakeRoundEngine(
            listOf({
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool("read_1", "read_thing", "{}"),
                        UIMessagePart.Tool("write_1", "write_thing", "{}"),
                    ),
                )
            }),
        )
        val firstRun = kernel(parkEngine).run(
            session(
                messages = listOf(UIMessage.user("读取后写入")),
                tools = listOf(read, write),
            ),
        ).toList()
        val parkedTools = lastMessages(firstRun).last().getTools().associateBy { it.toolCallId }
        assertEquals(ToolApprovalState.Auto, parkedTools.getValue("read_1").approvalState)
        assertEquals(ToolApprovalState.Pending, parkedTools.getValue("write_1").approvalState)

        val approvedMessages = lastMessages(firstRun).map { message ->
            message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId == "write_1") {
                        part.copy(approvalState = ToolApprovalState.Approved)
                    } else {
                        part
                    }
                },
            )
        }
        val resumeEngine = FakeRoundEngine(listOf({ textAssistant("完成") }))
        kernel(resumeEngine).run(
            session(messages = approvedMessages, tools = listOf(read, write)),
        ).toList()

        assertEquals(1, readExecutions.get())
        assertEquals(1, writeExecutions.get())
        val resumedTools = resumeEngine.requests.single().messages.last().getTools()
        assertTrue(resumedTools.all { it.isExecuted })
    }

    @Test
    fun `durable mixed approval resume finalizes every prepared effect`() = runTest {
        val readExecutions = AtomicInteger(0)
        val writeExecutions = AtomicInteger(0)
        val read = Tool(
            name = "file_read",
            description = "read-only sibling",
            execute = {
                readExecutions.incrementAndGet()
                listOf(UIMessagePart.Text("read"))
            },
        )
        val write = Tool(
            name = "file_write",
            description = "approval sibling",
            needsApproval = true,
            execute = {
                writeExecutions.incrementAndGet()
                listOf(UIMessagePart.Text("written"))
            },
        )
        val runId = "run_durable_mixed_approval"
        val flags = durableFlags()
        val parkEngine = FakeRoundEngine(
            listOf({
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool("read_1", "file_read", "{}"),
                        UIMessagePart.Tool("write_1", "file_write", "{}"),
                    ),
                )
            }),
        )
        val firstRun = durableKernel(parkEngine, flags).run(
            session(
                messages = listOf(UIMessage.user("读取后写入")),
                tools = listOf(read, write),
                runId = runId,
            ),
        ).toList()

        assertEquals(ToolEffectStatus.PREPARED, ledger.getByToolCallId("read_1")!!.status)
        assertEquals(ToolEffectStatus.PREPARED, ledger.getByToolCallId("write_1")!!.status)
        val approvedMessages = lastMessages(firstRun).map { message ->
            message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId == "write_1") {
                        part.copy(approvalState = ToolApprovalState.Approved)
                    } else {
                        part
                    }
                },
            )
        }
        val resumeEngine = FakeRoundEngine(listOf({ textAssistant("完成") }))
        durableKernel(resumeEngine, flags).run(
            session(
                messages = approvedMessages,
                tools = listOf(read, write),
                runId = runId,
            ),
        ).toList()

        assertEquals(1, readExecutions.get())
        assertEquals(1, writeExecutions.get())
        assertEquals(ToolEffectStatus.FINISHED, ledger.getByToolCallId("read_1")!!.status)
        assertEquals(ToolEffectStatus.FINISHED, ledger.getByToolCallId("write_1")!!.status)
    }

    @Test
    fun `deferred auto tool that becomes approval gated keeps the mixed batch waiting`() = runTest {
        val approvedExecutions = AtomicInteger(0)
        val deferredExecutions = AtomicInteger(0)
        val approved = Tool(
            name = "write_thing",
            description = "already approved sibling",
            needsApproval = true,
            execute = {
                approvedExecutions.incrementAndGet()
                listOf(UIMessagePart.Text("written"))
            },
        )
        val deferred = Tool(
            name = "http_request",
            description = "now policy-gated sibling",
            execute = {
                deferredExecutions.incrementAndGet()
                listOf(UIMessagePart.Text("must not run"))
            },
        )
        val engine = FakeRoundEngine(emptyList())
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(
                    UIMessage.user("继续"),
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "write_approved",
                                toolName = "write_thing",
                                input = "{}",
                                approvalState = ToolApprovalState.Approved,
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "post_deferred",
                                toolName = "http_request",
                                input = """{"method":"POST","url":"https://example.com"}""",
                            ),
                        ),
                    ),
                ),
                tools = listOf(approved, deferred),
                terminals = terminals,
            ),
        ).toList()

        assertEquals(0, approvedExecutions.get())
        assertEquals(0, deferredExecutions.get())
        assertEquals(0, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.WaitingUser), terminals)
        val tools = lastMessages(chunks).last().getTools().associateBy { it.toolCallId }
        assertEquals(ToolApprovalState.Approved, tools.getValue("write_approved").approvalState)
        assertEquals(ToolApprovalState.Pending, tools.getValue("post_deferred").approvalState)
    }

    @Test
    fun `a failed call may be retried with identical args without tripping the guard`() = runTest {
        val executions = AtomicInteger(0)
        val flaky = Tool(
            name = "flaky_thing",
            description = "fails on the first attempt",
            execute = {
                if (executions.incrementAndGet() == 1) error("boom")
                listOf(UIMessagePart.Text("ok"))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "flaky_thing") },
                { toolCallAssistant("call_2", "flaky_thing") },
                { textAssistant("重试成功") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("试一下")),
                tools = listOf(flaky),
                terminals = terminals,
                settings = Settings(
                    agentRuntime = AgentRuntimeSetting(
                        generationRetry = GenerationRetrySetting(enabled = false),
                    ),
                ),
            ),
        ).toList()

        // The first execution failed (structured failure output), so it never
        // counts; the identical-args retry must run the body again.
        assertEquals(2, executions.get())
        assertEquals(3, engine.requests.size)
        assertTrue(terminals.isEmpty())
        assertEquals("重试成功", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `same tool with different args is never blocked`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "read_thing", input = """{"q":"a"}""") },
                { toolCallAssistant("call_2", "read_thing", input = """{"q":"b"}""") },
                { textAssistant("完成") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("查两个")),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        assertEquals("different digests are different signatures", 2, executions.get())
        assertTrue(terminals.isEmpty())
    }

    @Test
    fun `a fully denied batch continues to the next round instead of WaitingUser`() = runTest {
        val executions = AtomicInteger(0)
        val readOnly = Tool(
            name = "read_thing",
            description = "read-only lookup",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("tool-result"))
            },
        )
        // Resume with the only pending call already denied by the user: the
        // batch executes to a structured denial (no execution), which must
        // keep the loop going — never park it at WaitingUser.
        val engine = FakeRoundEngine(
            listOf({ textAssistant("已按你的拒绝继续") }),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(
                    UIMessage.user("查一下"),
                    toolCallAssistant("call_0", "read_thing", approvalState = ToolApprovalState.Denied()),
                ),
                tools = listOf(readOnly),
                terminals = terminals,
            ),
        ).toList()

        assertEquals("the denied body never ran", 0, executions.get())
        assertEquals("the loop continued into a model round", 1, engine.requests.size)
        assertTrue("a fully denied batch must never report WaitingUser", terminals.isEmpty())
        val deniedTool = engine.requests[0].messages
            .flatMap { it.getTools() }
            .single { it.toolCallId == "call_0" }
        val deniedOutput = deniedTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(deniedOutput.contains("\"status\":\"denied\""))
    }

    @Test
    fun `narrowed session policy denies a shell tool at the boundary without executing it`() = runTest {
        val executions = AtomicInteger(0)
        val shell = Tool(
            name = "terminal_execute",
            description = "shell side effect",
            needsApproval = true,
            allowsAutoApproval = false,
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("""{"status":"ok"}"""))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call_1", "terminal_execute") },
                { textAssistant("已按沙箱策略拒绝") },
            ),
        )

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("跑一下命令")),
                tools = listOf(shell),
                executionPolicy = app.amber.feature.runtime.ExecutionPolicy(allowShell = false),
                // Even an approved shell call must be denied by the narrowed session policy.
                autoApproveHighRiskTools = true,
            ),
        ).toList()

        // The run completes normally; the tool body never ran and the model
        // received the structured denial instead.
        assertEquals(0, executions.get())
        assertEquals(2, engine.requests.size)
        val roundTwoTool = engine.requests[1].messages.last().getTools().single()
        assertTrue(roundTwoTool.isExecuted)
        val toolOutput = roundTwoTool.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(toolOutput.contains("\"status\":\"policy_denied\""))
        assertEquals("已按沙箱策略拒绝", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }
    @Test
    fun `jev rechecks a persisted pending call released by high risk settings`() = runTest {
        val executions = mutableListOf<String>()
        val transport = GateTransport(destructive = 0.99)
        val engine = FakeRoundEngine(listOf({ textAssistant("done") }))
        val terminals = mutableListOf<GenerationTerminal>()
        val chunks = kernel(engine, gate(transport)).run(session(
            messages = listOf(
                UIMessage.user("inspect workspace"),
                toolCallAssistant("delete-pending", "terminal_execute", """{"command":"rm -rf data"}""",
                    approvalState = ToolApprovalState.Pending),
            ),
            tools = listOf(approvalTool("terminal_execute", executions)),
            terminals = terminals,
            autoApproveHighRiskTools = true,
            smartRiskReviewEnabled = true,
        )).toList()
        assertTrue(executions.isEmpty())
        assertEquals(1, transport.calls)
        assertEquals(0, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.WaitingUser), terminals)
        val tool = lastMessages(chunks).last().getTools().single()
        assertTrue(tool.isPending)
        assertEquals("""["destructive"]""", tool.metadata?.get(app.amber.core.jev.JevAutoApprovalGate.METADATA_KEY).toString())
    }

    @Test
    fun `low risk jev result preserves high risk setting resume behavior`() = runTest {
        val executions = mutableListOf<String>()
        val transport = GateTransport(destructive = 0.1)
        val engine = FakeRoundEngine(listOf({ textAssistant("done") }))
        kernel(engine, gate(transport)).run(session(
            messages = listOf(UIMessage.user("inspect workspace"),
                toolCallAssistant("resume-safe", "terminal_execute", """{"command":"pwd"}""",
                    approvalState = ToolApprovalState.Pending)),
            tools = listOf(approvalTool("terminal_execute", executions)),
            autoApproveHighRiskTools = true,
            smartRiskReviewEnabled = true,
        )).toList()
        assertEquals(listOf("terminal_execute"), executions)
        assertEquals(1, transport.calls)
        assertEquals(1, engine.requests.size)
    }

    @Test
    fun `disabled risk review releases a parked Jev hold without another request`() = runTest {
        val executions = mutableListOf<String>()
        val transport = GateTransport(destructive = 0.99)
        val engine = FakeRoundEngine(listOf({ textAssistant("done") }))
        val parked = toolCallAssistant("jev-held", "terminal_execute", approvalState = ToolApprovalState.Pending)
        val tool = parked.getTools().single().copy(metadata = buildJsonObject {
            put(JevAutoApprovalGate.METADATA_KEY, JsonArray(listOf(JsonPrimitive("destructive"))))
        })

        kernel(engine, gate(transport)).run(session(
            messages = listOf(UIMessage.user("inspect workspace"), parked.copy(parts = listOf(tool))),
            tools = listOf(approvalTool("terminal_execute", executions)),
            autoApproveHighRiskTools = true,
        )).toList()

        assertEquals(listOf("terminal_execute"), executions)
        assertEquals(0, transport.calls)
        val settled = engine.requests.single().messages.last().getTools().single()
        assertNull(settled.metadata?.get(JevAutoApprovalGate.METADATA_KEY))
    }

    @Test
    fun `jev never rechecks a manually approved persisted call`() = runTest {
        val executions = mutableListOf<String>()
        val transport = GateTransport(destructive = 0.99)
        val engine = FakeRoundEngine(listOf({ textAssistant("done") }))
        kernel(engine, gate(transport)).run(session(
            messages = listOf(UIMessage.user("remove requested file"),
                toolCallAssistant("approved-remove", "terminal_execute", """{"command":"rm file"}""",
                    approvalState = ToolApprovalState.Approved)),
            tools = listOf(approvalTool("terminal_execute", executions)),
            autoApproveHighRiskTools = true,
            smartRiskReviewEnabled = true,
        )).toList()
        assertEquals(listOf("terminal_execute"), executions)
        assertEquals(0, transport.calls)
    }

    @Test
    fun `follow up turn carries over previous turn expanded tools without tool lookup failure`() = runTest {
        val executions = mutableListOf<String>()
        val hiddenTools = (0 until 45).map { idx ->
            Tool(
                name = "hidden_tool_$idx",
                description = "Hidden tool $idx",
                needsApproval = false,
                allowsAutoApproval = true,
                execute = {
                    executions += "hidden_tool_$idx"
                    listOf(UIMessagePart.Text("""{"status":"ok"}"""))
                },
            )
        }
        val screenReadTool = Tool(
            name = "screen_read_ui",
            description = "Read screen UI.",
            needsApproval = false,
            allowsAutoApproval = true,
            execute = {
                executions += "screen_read_ui"
                listOf(UIMessagePart.Text("""{"status":"ok","nodes":[]}"""))
            },
        )
        val registry = ToolRegistry.from(hiddenTools + screenReadTool)
        val catalog = hiddenTools + screenReadTool + createToolSearchTool(registry)

        // Same conversation: Turn 1 expanded screen_read_ui via tool_search, Turn 2 directly invokes it.
        val followUpEngine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("call-screen-read", "screen_read_ui") },
                { textAssistant("已读取原帖内容") },
            )
        )
        val priorHistory = listOf(
            UIMessage.user("刷 X"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "prev-search",
                        toolName = TOOL_SEARCH_TOOL_NAME,
                        input = """{"query":"screen_read_ui"}""",
                        output = listOf(
                            UIMessagePart.Text("""{"status":"ok","expanded_tools":["screen_read_ui"]}""")
                        ),
                    ),
                    UIMessagePart.Text("刷完了"),
                ),
            ),
            UIMessage.user("看看那条吐槽降智的原帖"),
        )
        val followUpChunks = kernel(followUpEngine).run(
            session(messages = priorHistory, tools = catalog),
        ).toList()

        assertTrue("screen_read_ui" in followUpEngine.requests.first().tools.map { it.name })
        assertEquals(listOf("screen_read_ui"), executions)
        assertEquals("已读取原帖内容", (lastMessages(followUpChunks).last().parts.last() as UIMessagePart.Text).text)

        // Fresh conversation: no history -> direct hidden tool call is still rejected by tool_lookup.
        val freshEngine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("fresh-call", "screen_read_ui") },
                { textAssistant("需要先搜索工具") },
            )
        )
        val freshChunks = kernel(freshEngine).run(
            session(messages = listOf(UIMessage.user("新会话直接调用")), tools = catalog),
        ).toList()

        assertTrue("screen_read_ui" !in freshEngine.requests.first().tools.map { it.name })
        val freshToolOutput = freshEngine.requests[1].messages.last().getTools().single()
            .output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(freshToolOutput.contains("\"source\":\"tool_lookup\""))
        assertEquals("需要先搜索工具", (lastMessages(freshChunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `second-to-last step keeps tools visible for final verification and only last step hides tools`() = runTest {
        val executions = AtomicInteger(0)
        val readTool = Tool(
            name = "file_read",
            description = "read file",
            execute = {
                val n = executions.incrementAndGet()
                listOf(UIMessagePart.Text("content-v$n"))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("c1", "file_read", """{"path":"/a"}""") },
                { toolCallAssistant("c2", "file_read", """{"path":"/a"}""") },
                { toolCallAssistant("c3", "file_read", """{"path":"/a"}""") },
                { textAssistant("最终总结") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("查证到倒数第二步")),
                tools = listOf(readTool),
                maxSteps = 4,
                terminals = terminals,
            ),
        ).toList()

        assertEquals(3, executions.get())
        assertEquals(4, engine.requests.size)
        // Steps 0, 1, and 2 (second-to-last step) keep tools visible and have empty budget prompts.
        assertTrue(engine.requests[0].tools.any { it.name == "file_read" })
        assertTrue(engine.requests[1].tools.any { it.name == "file_read" })
        assertTrue("second-to-last step must not hide tools", engine.requests[2].tools.any { it.name == "file_read" })
        assertEquals("", engine.requests[0].loopBudgetPrompt)
        assertEquals("", engine.requests[1].loopBudgetPrompt)
        assertEquals("", engine.requests[2].loopBudgetPrompt)
        // Only the final step hides tools and emits neutral wrap-up guidance.
        assertTrue(engine.requests[3].tools.isEmpty())
        assertTrue(engine.requests[3].loopBudgetPrompt.contains("final answer"))
        assertTrue(terminals.isEmpty())
        assertEquals("最终总结", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `dynamic read-only observation with changing output never trips duplicate loop guard`() = runTest {
        val executions = AtomicInteger(0)
        val readTool = Tool(
            name = "file_read",
            description = "read file",
            execute = {
                val n = executions.incrementAndGet()
                listOf(UIMessagePart.Text("""{"status":"ok","content":"progress-$n"}"""))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("c1", "file_read", """{"path":"/log"}""") },
                { toolCallAssistant("c2", "file_read", """{"path":"/log"}""") },
                { toolCallAssistant("c3", "file_read", """{"path":"/log"}""") },
                { toolCallAssistant("c4", "file_read", """{"path":"/log"}""") },
                { toolCallAssistant("c5", "file_read", """{"path":"/log"}""") },
                { toolCallAssistant("c6", "file_read", """{"path":"/log"}""") },
                { textAssistant("持续观察完成") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("追踪日志进展")),
                tools = listOf(readTool),
                maxSteps = 10,
                terminals = terminals,
            ),
        ).toList()

        assertEquals("all 6 changing observations must execute", 6, executions.get())
        assertTrue("changing observations must not trip guard", terminals.isEmpty())
        assertEquals("持续观察完成", (lastMessages(chunks).last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `stagnant dynamic observation skips single call at 3 and 4 without killing batch siblings then stops at 5`() = runTest {
        val readExecutions = AtomicInteger(0)
        val siblingExecutions = AtomicInteger(0)
        val readTool = Tool(
            name = "file_read",
            description = "read file",
            execute = {
                val n = readExecutions.incrementAndGet()
                // Volatile timestamp changes, effective content stays identical.
                listOf(UIMessagePart.Text("""{"status":"ok","content":"unchanged","timestamp_ms":${1000 + n}}"""))
            },
        )
        val siblingTool = Tool(
            name = "file_list",
            description = "list files",
            execute = {
                siblingExecutions.incrementAndGet()
                listOf(UIMessagePart.Text("""{"entries":["a.txt"]}"""))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("c1", "file_read", """{"path":"/same"}""") },
                { toolCallAssistant("c2", "file_read", """{"path":"/same"}""") },
                // Attempt 3: stagnant file_read skipped ONLY for itself; sibling file_list still executes.
                { _: List<UIMessage> ->
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(toolCallId = "c3", toolName = "file_read", input = """{"path":"/same"}"""),
                            UIMessagePart.Tool(toolCallId = "sib1", toolName = "file_list", input = """{"path":"/"}"""),
                        ),
                    )
                },
                { toolCallAssistant("c4", "file_read", """{"path":"/same"}""") },
                { toolCallAssistant("c5", "file_read", """{"path":"/same"}""") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        val chunks = kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("一直读同一个不变的文件")),
                tools = listOf(readTool, siblingTool),
                maxSteps = 10,
                terminals = terminals,
            ),
        ).toList()

        // Attempts 1 & 2 executed; 3 & 4 skipped with reminder; 5 hard-stopped.
        assertEquals(2, readExecutions.get())
        assertEquals("sibling in attempt-3 batch must still execute", 1, siblingExecutions.get())
        assertEquals(5, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.GuardStopped("duplicate_tool_call")), terminals)

        val round3Tools = engine.requests[3].messages.last().getTools()
        val skippedC3 = round3Tools.single { it.toolCallId == "c3" }
            .output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(skippedC3.contains("\"status\":\"skipped\""))
        assertTrue(skippedC3.contains("\"occurrence\":3"))
        val ranSibling = round3Tools.single { it.toolCallId == "sib1" }
            .output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(ranSibling.contains("a.txt"))

        val stoppedC5 = lastMessages(chunks).last().getTools().single { it.toolCallId == "c5" }
            .output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(stoppedC5.contains("\"occurrence\":5"))
    }

    @Test
    fun `outcome unknown result maintains strict hard stop even for observation tool`() = runTest {
        val executions = AtomicInteger(0)
        val tool = Tool(
            name = "file_read",
            description = "read file",
            execute = {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("""{"status":"outcome_unknown","detail":"connection dropped"}"""))
            },
        )
        val engine = FakeRoundEngine(
            listOf(
                { toolCallAssistant("u1", "file_read", """{"path":"/x"}""") },
                { toolCallAssistant("u2", "file_read", """{"path":"/x"}""") },
                { toolCallAssistant("u3", "file_read", """{"path":"/x"}""") },
            ),
        )
        val terminals = mutableListOf<GenerationTerminal>()

        kernel(engine).run(
            session(
                messages = listOf(UIMessage.user("未知结果重试")),
                tools = listOf(tool),
                maxSteps = 8,
                terminals = terminals,
            ),
        ).toList()

        assertEquals(1, executions.get())
        assertEquals(3, engine.requests.size)
        assertEquals(listOf(GenerationTerminal.GuardStopped("duplicate_tool_call")), terminals)
    }

}
