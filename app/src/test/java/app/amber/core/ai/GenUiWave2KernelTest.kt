package app.amber.core.ai

import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.generative.GenUiAndroidRuntime
import app.amber.core.ai.generative.GenUiCatalog
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenUiSurfaceSnapshot
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.settings.Settings
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.PermissionDecisionResolver
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GenUiWave2KernelTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }

    private class ScriptedRoundEngine(
        private val rounds: List<(List<UIMessage>) -> UIMessage>,
    ) : GenerationRoundEngine {
        var callCount = 0
        override suspend fun generateRound(
            request: GenerationRoundRequest,
            onUpdateMessages: suspend (GenerationUpdate) -> Unit,
        ): GenerationRoundOutcome {
            val idx = callCount++
            val reply = rounds.getOrNull(idx)?.invoke(request.messages)
                ?: UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("完成")))
            onUpdateMessages(GenerationUpdate.full(request.messages + reply))
            return GenerationRoundOutcome(outputLimitReached = false)
        }
    }

    private val validBudgetArgs = """
        {"fallback":"两晚住宿加交通餐饮共 1820 元","nodes":[{"id":"root","type":"Card","children":["room","sum","go"]},{"id":"room","type":"Slider","label":"每晚","bind":"/data/room","min":240,"max":760,"step":20},{"id":"sum","type":"Metric","label":"合计","bind":"/computed/total","unit":"元"},{"id":"go","type":"ActionBar","action":"submit","label":"确认","fields":["room"]}],"data":{"room":420},"computed":{"total":{"fn":"add","args":[980,{"fn":"mul","args":[2,{"ref":"/data/room"}]}]}}}
    """.trimIndent()

    @Test
    fun failedRenderNativeUiReleasesLockReturnsRealErrorAndRecoversInSameTurnThenBlocksSecondCard() = runTest {
        val brokenArgs = validBudgetArgs.replace("\"/computed/total\"", "\"/data/missing\"")
        val engine = ScriptedRoundEngine(
            rounds = listOf(
                // Step 0: invalid binding -> fails and feeds real diagnostic back to model
                {
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call_bad",
                                toolName = GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME,
                                input = brokenArgs,
                            ),
                        ),
                    )
                },
                // Step 1: model fixes binding in same turn -> succeeds
                {
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call_good",
                                toolName = GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME,
                                input = validBudgetArgs,
                            ),
                        ),
                    )
                },
                // Step 2: model attempts a distinct second card -> already_handled
                {
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call_second",
                                toolName = GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME,
                                input = validBudgetArgs.replace("两晚住宿加交通餐饮共 1820 元", "第二张对比卡"),
                            ),
                        ),
                    )
                },
                { UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("已准备好预算卡。"))) },
            ),
        )
        val kernel = DefaultRunKernel(
            context = context,
            toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver()),
            roundEngine = engine,
        )
        val sessionModel = Model()
        val chunks = kernel.run(
            GenerationRunSession(
                settings = Settings(
                    agentRuntime = AgentRuntimeSetting(
                        generativeUi = GenerativeUiSetting(enabled = true, enableSemanticGeneration = true),
                    ),
                ).toGenerationSettings(sessionModel),
                model = sessionModel,
                messages = listOf(UIMessage.user("帮我规划一下两晚出行预算并让我调每晚价格")),
                tools = listOf(GenUiCatalog.renderNativeUiToolDeclaration()),
                maxSteps = 6,
            ),
        ).toList()

        val previews = chunks.filterIsInstance<GenerationChunk.Messages>()
            .mapNotNull { it.messages.lastOrNull()?.nativePreviewJson?.let(GenUiSurfaceSnapshot::fromJsonString) }
        assertTrue(previews.any { it.surfaceId == "native_call_good" })
        assertFalse(previews.any { it.surfaceId == "native_call_second" })
        val finalMessages = (chunks.last() as GenerationChunk.Messages).messages
        assertNull(finalMessages.last().nativePreviewJson)
        val allTools = finalMessages.flatMap { it.getTools() }
        val badTool = allTools.first { it.toolCallId == "call_bad" }
        val goodTool = allTools.first { it.toolCallId == "call_good" }
        val secondTool = allTools.first { it.toolCallId == "call_second" }

        assertNull("Failed call must not attach surface metadata", GenUiAndroidRuntime.toolSurfaceJson(badTool))
        assertTrue(toolOutputIsFailure(badTool.output))
        val badText = (badTool.output.first() as UIMessagePart.Text).text
        assertTrue(badText.contains("missing_bound_reference"))
        assertTrue(badText.contains("nodes.sum.bind"))

        val goodSurfaceJson = GenUiAndroidRuntime.toolSurfaceJson(goodTool)
        assertNotNull("Recovered call must attach surface metadata", goodSurfaceJson)
        assertEquals("native_call_good", GenUiSurfaceSnapshot.fromJsonString(goodSurfaceJson!!)!!.surfaceId)

        assertNull("Second call must not attach a second surface", GenUiAndroidRuntime.toolSurfaceJson(secondTool))
        assertTrue((secondTool.output.first() as UIMessagePart.Text).text.contains("already_handled"))
    }

    @Test
    fun todoListAndRenderNativeUiInSameBatchKeepsOnlyDirectBoundCardAndPreservesOriginalText() = runTest {
        val todoTool = Tool(
            name = "todo_list",
            description = "list todos",
            needsApproval = false,
            allowsAutoApproval = true,
            execute = {
                listOf(
                    UIMessagePart.Text(
                        """{"ok":true,"todos":[{"id":"t1","title":"提交报销","completed":false},{"id":"t2","title":"预约体检","completed":true}]}""",
                    ),
                )
            },
        )
        val engine = ScriptedRoundEngine(
            rounds = listOf(
                {
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call_todo",
                                toolName = "todo_list",
                                input = "{}",
                            ),
                            UIMessagePart.Tool(
                                toolCallId = "call_render",
                                toolName = GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME,
                                input = validBudgetArgs,
                            ),
                        ),
                    )
                },
                { UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("已列出待办。"))) },
            ),
        )
        val kernel = DefaultRunKernel(
            context = context,
            toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver()),
            roundEngine = engine,
        )
        val sessionModel = Model()
        val chunks = kernel.run(
            GenerationRunSession(
                settings = Settings(
                    agentRuntime = AgentRuntimeSetting(
                        generativeUi = GenerativeUiSetting(
                            enabled = true,
                            enableSemanticGeneration = true,
                            enableToolDirectBinding = true,
                        ),
                    ),
                ).toGenerationSettings(sessionModel),
                model = sessionModel,
                messages = listOf(UIMessage.user("帮我看下待办清单并让我勾选处理")),
                tools = listOf(todoTool, GenUiCatalog.renderNativeUiToolDeclaration()),
                maxSteps = 4,
            ),
        ).toList()

        val finalMessages = (chunks.last() as GenerationChunk.Messages).messages
        val tools = finalMessages.flatMap { it.getTools() }
        val settledTodo = tools.first { it.toolCallId == "call_todo" }
        val settledRender = tools.first { it.toolCallId == "call_render" }

        // Direct binding won (priority 3 > 2) and preserved original JSON text.
        val boundSurfaceJson = GenUiAndroidRuntime.toolSurfaceJson(settledTodo)
        assertNotNull(boundSurfaceJson)
        assertEquals("bind_call_todo", GenUiSurfaceSnapshot.fromJsonString(boundSurfaceJson!!)!!.surfaceId)
        assertTrue((settledTodo.output.first() as UIMessagePart.Text).text.contains("提交报销"))

        // Competing render_native_ui received already_handled and attached NO second surface.
        assertNull(GenUiAndroidRuntime.toolSurfaceJson(settledRender))
        assertTrue((settledRender.output.first() as UIMessagePart.Text).text.contains("already_handled"))
    }

    @Test
    fun toollessGenUiFenceFinalizesIntoOrderedProseAndValidatedSurfacePart() = runTest {
        val fencedReply = """
            先给你两晚预算方案：

            ```genui
            {"v":2,"op":"open","mode":"native","fallback":"两晚预算 1820 元"}
            {"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Card","title":"预算","children":["room","sum"]}},{"op":"add","path":"/nodes/room","value":{"type":"Slider","label":"每晚","bind":"/data/room","min":240,"max":760}},{"op":"add","path":"/nodes/sum","value":{"type":"Metric","label":"合计","bind":"/computed/total","unit":"元"}},{"op":"add","path":"/data/room","value":420},{"op":"add","path":"/computed/total","value":{"fn":"add","args":[980,{"fn":"mul","args":[2,{"ref":"/data/room"}]}]}}]}
            {"op":"seal"}
            ```

            可以拖动调整。
        """.trimIndent()
        val engine = ScriptedRoundEngine(
            rounds = listOf { UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(fencedReply))) },
        )
        val kernel = DefaultRunKernel(
            context = context,
            toolDispatcher = AgentToolDispatcher(json, PermissionDecisionResolver()),
            roundEngine = engine,
        )
        val sessionModel = Model()
        val chunks = kernel.run(
            GenerationRunSession(
                settings = Settings(
                    agentRuntime = AgentRuntimeSetting(
                        generativeUi = GenerativeUiSetting(enabled = true, enableSemanticGeneration = true),
                    ),
                ).toGenerationSettings(sessionModel),
                model = sessionModel,
                messages = listOf(UIMessage.user("帮我做个两晚预算方案")),
                tools = emptyList(),
                maxSteps = 2,
            ),
        ).toList()

        val assistant = (chunks.last() as GenerationChunk.Messages).messages.last()
        val preview = chunks.filterIsInstance<GenerationChunk.Messages>()
            .firstNotNullOf { it.messages.lastOrNull()?.nativePreviewJson }
        val textParts = assistant.parts.filterIsInstance<UIMessagePart.Text>()
        assertEquals(3, textParts.size)
        assertEquals("先给你两晚预算方案：", textParts[0].text)
        assertEquals("两晚预算 1820 元", textParts[1].text)
        assertNotNull(GenUiAndroidRuntime.textSurfaceJson(textParts[1]))
        assertEquals(GenUiSurfaceSnapshot.fromJsonString(preview)?.surfaceId,
            GenUiSurfaceSnapshot.fromJsonString(GenUiAndroidRuntime.textSurfaceJson(textParts[1])!!)?.surfaceId)
        assertEquals("可以拖动调整。", textParts[2].text)
    }
}
