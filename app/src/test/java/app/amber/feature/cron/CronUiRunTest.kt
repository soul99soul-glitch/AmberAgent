package app.amber.feature.cron

import android.app.Application
import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.*
import app.amber.core.ai.generative.*
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.settings.Settings
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.PermissionDecisionResolver
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronUiRunTest {
    private val task = AgentCronTask(
        "a", "简报", "查天气", "30 8 * * *", "UTC", Uuid.random().toString(), true, 1, 2,
        nextRunAtMs = 500, pixelHelperName = "独眼巨人",
    )
    private val first = """{"nodes":[{"id":"root","type":"Metric","label":"气温","bind":"/data/weather"}],"data":{"weather":"昨天零下三度"},"fallback":"**昨天**"}"""

    private suspend fun generate(run: CronUiRun, raw: String?, enabled: Boolean = true, preface: String? = null): UIMessage {
        val metadata = buildJsonObject { put("cron_task_id", run.task.id); put(CRON_RUN_KEY, run.workerId) }
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(task.prompt, metadata)))
        val conversation = Conversation(Uuid.parse(task.conversationId), AMBER_AGENT_ID, messageNodes = listOf(MessageNode.of(user)))
        val model = Model(abilities = listOf(ModelAbility.TOOL))
        val settings = Settings(agentRuntime = AgentRuntimeSetting(
            generativeUi = GenerativeUiSetting(enabled = enabled, enableSemanticGeneration = true),
        ))
        var requests = 0
        val engine = object : GenerationRoundEngine {
            override suspend fun generateRound(
                request: GenerationRoundRequest, onUpdateMessages: suspend (GenerationUpdate) -> Unit,
            ): GenerationRoundOutcome {
                assertEquals(1, ++requests)
                assertTrue(request.tools.none { it.name == "render_live_widget" })
                val tool = request.tools.singleOrNull { it.name == "render_native_ui" }
                val reply = if (raw == null) {
                    assertNull(tool)
                    UIMessage.assistant("**普通结论**")
                } else {
                    val schema = requireNotNull(tool).parameters() as InputSchema.Obj
                    assertEquals(run.template == null, "nodes" in schema.properties)
                    if (run.template != null) {
                        assertTrue(tool.description.contains("weather"))
                        assertFalse(tool.description.contains("气温"))
                        assertFalse(tool.description.contains("昨天"))
                    }
                    UIMessage(role = MessageRole.ASSISTANT, parts = buildList {
                        preface?.let { add(UIMessagePart.Text(it)) }
                        add(UIMessagePart.Tool("result", tool.name, raw))
                    })
                }
                onUpdateMessages(GenerationUpdate.full(request.messages + reply))
                return GenerationRoundOutcome(false)
            }
        }
        val kernel = DefaultRunKernel(
            context = RuntimeEnvironment.getApplication(),
            toolDispatcher = AgentToolDispatcher(Json, PermissionDecisionResolver()), roundEngine = engine,
        )
        val chunks = run.duringRun {
            assertNull(CronUiRun.find(metadata, "another"))
            kernel.run(GenerationRunSession(
                settings = settings.toGenerationSettings(model), model = model, conversation = conversation,
                messages = listOf(user), tools = listOf(GenUiCatalog.renderNativeUiToolDeclaration(),
                    GenUiCatalog.renderLiveWidgetToolDeclaration()), maxSteps = 4,
            )).toList()
        }
        assertNull(CronUiRun.find(metadata, run.task.conversationId))
        assertEquals(1, requests)
        return chunks.filterIsInstance<GenerationChunk.Messages>().last().messages.last()
    }

    private fun report(run: CronUiRun, reply: UIMessage) =
        Conversation(assistantId = AMBER_AGENT_ID, messageNodes = listOf(MessageNode.of(reply)))
            .cronReport(reply.id.toString(), run)!!

    @Test fun designFillProjectAndResetDoNotRebuildHistory() = runTest {
        val run = CronUiRun(task, "first")
        val old = generate(run, first)
        val result = report(run, old)
        assertEquals("**昨天**", result.body)
        val sealed = requireNotNull(result.surface)
        val styled = run.firstEdit(sealed)!!.applyIfCurrent(task)
        assertEquals(1, styled.uiTemplateRevision)
        assertFalse(styled.uiTemplate.toString().contains("昨天"))
        assertNull(CronUiRun(task.copy(nextRunAtMs = null), "once").firstEdit(sealed))

        val next = CronUiRun(styled, "second")
        val today = generate(next, """{"data":{"weather":"今天晴"},"fallback":"**今天晴**"}""")
        val todayReport = report(next, today)
        val surface = requireNotNull(todayReport.surface)
        assertEquals(sealed.nodes, surface.nodes)
        assertEquals(JsonPrimitive("今天晴"), surface.data["weather"])
        assertNull(next.firstEdit(surface))
        val part = next.projectionPart(formatProjectedProactiveMessage(task.title, todayReport.body!!), surface)
        val historical = CronUiContract.decode(GenUiAndroidRuntime.textSurfaceJson(part)!!)!!
        val id = deterministicLocalProactiveMessageId("cron:a:second").toString()
        assertEquals(id, historical.sourceMessageId)
        assertNull(historical.sourceToolCallId)
        assertEquals("【简报】\n\n**今天晴**", part.text)
        val reset = CronUiEdit.parse(buildJsonObject { put("reset_ui_template", true) })!!.applyTo(styled)
        assertNull(reset.uiTemplate)
        assertEquals(historical, CronUiContract.decode(GenUiAndroidRuntime.textSurfaceJson(part)!!))
    }

    @Test fun invalidStandaloneRenderSettlesOnceAndReplacesPrefaceEvenForSilentReplies() = runTest {
        val run = CronUiRun(task, "invalid")
        val invalid = first.replace("Metric", "Button")
        for (fallback in listOf("**完整结论**", "[WATCH_SILENT]")) {
            val reply = generate(run, invalid.replace("**昨天**", fallback), preface = "我看一下")
            assertEquals(fallback, reply.parts.filterIsInstance<UIMessagePart.Text>().single().text)
            val legacy = reply.copy(parts = listOf(UIMessagePart.Text("我看一下"), reply.getTools().single()))
            for (candidate in listOf(reply, legacy)) {
                val result = report(run, candidate)
                assertEquals(fallback, result.body)
                assertNull(result.surface)
                assertEquals(fallback != "[WATCH_SILENT]", shouldNotifyCronResult(true, result.body))
                if (fallback == "[WATCH_SILENT]") assertNull(result.summary)
            }
            val later = reply.copy(parts = reply.getTools() + UIMessagePart.Text("最终结论"))
            assertEquals("最终结论", report(run, later).body)
        }
        val silent = generate(run, invalid.replace("**昨天**", "稍等 [WATCH_SILENT] 未命中"), preface = "我看一下")
        assertEquals("[WATCH_SILENT]", report(run, silent).body)
        for (raw in listOf(invalid.replace("**昨天**", "  "), invalid.replace(""","fallback":"**昨天**"""", ""))) {
            val failure = runCatching { generate(run, raw, preface = "我看一下") }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(RuntimeEnvironment.getApplication().getString(app.amber.agent.R.string.cron_missing_report), failure?.message)
        }
    }

    @Test fun completeMarkdownSurvivesPlainValidAndDegradedReports() = runTest {
        val run = CronUiRun(task, "long")
        val body = "## 报告\n\n" + "正文".repeat(2400) + "\n\n**保留尾段**"
        val raw = first.replace(JsonPrimitive("**昨天**").toString(), JsonPrimitive(body).toString())
        val valid = report(run, generate(run, raw))
        assertNotNull(valid.surface)
        val invalid = report(run, generate(run, raw.replace("Metric", "Button"), preface = "稍等"))
        assertNull(invalid.surface)
        for (result in listOf(valid, invalid, report(run, UIMessage.assistant(body)))) {
            assertEquals(body, result.body)
            assertEquals(180, result.summary!!.length)
            val part = run.projectionPart(formatProjectedProactiveMessage(task.title, result.body!!), result.surface)
            assertEquals("【简报】\n\n$body", part.text)
        }
    }

    @Test fun oneOffHeadingsRemainVisibleButCannotBecomePermanentFields() = runTest {
        val run = CronUiRun(task, "headings")
        fun heading(key: String, value: String) = first.replace(
            """{"id":"root","type":"Metric"""",
            """{"id":"root","type":"Card","$key":"$value","children":["m"]},{"id":"m","type":"Metric"""",
        )
        val headings = listOf(heading("subtitle","今早有雨"), heading("title","今天 9 点开会"),
            heading("title","昨天零下三度"), first.replace("气温","昨日 3°C"), first.replace("气温","昨天零下三度"))
        for (input in headings) {
            val snapshot = requireNotNull(report(run, generate(run, input)).surface)
            assertNull(run.firstEdit(snapshot))
        }
        val fixed = report(run, generate(run, heading("title","天气概览"))).surface!!
        assertNotNull(run.firstEdit(fixed))
    }

    @Test fun backgroundReportCannotOverwriteItsOwnTemplate() = runTest {
        val editor = app.amber.ai.core.Tool(
            name = "cron_task_update", description = "update",
            execute = { listOf(UIMessagePart.Text("edited")) },
        )
        val run = CronUiRun(task, "scheduled")
        val scoped = CronUiRun.toolsForReport(listOf(editor), JsonPrimitive(task.id), run).single()
        val reset = buildJsonObject { put("task_id", task.id); put("reset_ui_template", true) }
        assertTrue((scoped.execute(reset).single() as UIMessagePart.Text).text.contains("error"))
        assertEquals("edited", (editor.execute(reset).single() as UIMessagePart.Text).text)
    }

    @Test fun invalidLayoutAndDisabledModesKeepReadableText() = runTest {
        val run = CronUiRun(task, "worker")
        val invalid = report(run, generate(run, first.replace("Metric","Button")))
        assertEquals("**昨天**", invalid.body)
        assertNull(invalid.surface)
        val disabled = CronUiRun(task.copy(uiTemplateDisabled = true), "disabled")
        assertEquals("**普通结论**", report(disabled, generate(disabled, null)).body)
        assertNull(report(run, generate(run, null, enabled = false)).surface)
        val silent = report(run, generate(run, first.replace("**昨天**","[WATCH_SILENT]")))
        assertNull(silent.surface)
        assertFalse(shouldNotifyCronResult(true, silent.body))
        assertFalse(isSilentProactiveReply("[WATCH_SILENT]"))
    }
}
