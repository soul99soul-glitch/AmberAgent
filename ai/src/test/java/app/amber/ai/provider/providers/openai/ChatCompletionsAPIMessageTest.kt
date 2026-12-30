package app.amber.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.CustomBody
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.OpenAIBrand
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.registry.ModelRegistry
import app.amber.ai.ui.MessageChunk
import app.amber.ai.ui.MessageStreamAccumulator
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageChoice
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.hasExplicitReasoningContentField
import app.amber.ai.util.KeyRoulette
import app.amber.ai.util.ImageEncodingException
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * Unit tests for ChatCompletionsAPI message building logic.
 * Tests the conversion from UIMessage list to OpenAI API format,
 * specifically focusing on multi-round reasoning/tool scenarios.
 */
class ChatCompletionsAPIMessageTest {

    private lateinit var api: ChatCompletionsAPI

    @Before
    fun setUp() {
        api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    }

    // Helper to invoke private buildMessages method via reflection
    private fun invokeBuildMessages(
        messages: List<UIMessage>,
        preserveHistoricalReasoningContent: Boolean = false,
        forceReasoningContentForToolCalls: Boolean = false,
    ): JsonArray {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType
        )
        method.isAccessible = true
        return method.invoke(
            api,
            messages,
            preserveHistoricalReasoningContent,
            forceReasoningContentForToolCalls,
        ) as JsonArray
    }

    private fun invokeParseMessage(message: JsonObject): UIMessage {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "parseMessage",
            JsonObject::class.java
        )
        method.isAccessible = true
        return method.invoke(api, message) as UIMessage
    }

    private fun invokeBuildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
    ): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        return method.invoke(api, messages, params, providerSetting, false) as JsonObject
    }

    @Test
    fun extraEffortRequiresCatalogSupportInChat() {
        for (level in listOf(ReasoningLevel.XHIGH, ReasoningLevel.MAX)) {
            for (advertised in listOf(false, true)) {
                val model = Model(modelId = "gpt-5.4", abilities = listOf(ModelAbility.REASONING),
                    supportedReasoningLevels = if (advertised) listOf(level) else emptyList())
                val body = invokeBuildChatCompletionRequest(listOf(UIMessage.user("hello")),
                    TextGenerationParams(model = model, reasoningLevel = level), ProviderSetting.OpenAI())
                assertEquals(if (advertised) level.effort else "high", body["reasoning_effort"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun `empty reasoning_content should round trip without visible placeholder text`() {
        val parsed = invokeParseMessage(
            buildJsonObject {
                put("role", "assistant")
                put("reasoning_content", "")
                put("content", "ok")
            }
        )

        val reasoning = parsed.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("", reasoning.reasoning)
        assertTrue(reasoning.hasExplicitReasoningContentField())

        val result = invokeBuildMessages(listOf(UIMessage.user("hello"), parsed))
        val assistant = result[1].jsonObject
        assertTrue(assistant.containsKey("reasoning_content"))
        assertEquals("", assistant["reasoning_content"]?.jsonPrimitive?.content)
        assertEquals("ok", assistant["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `stream payload normalization strips nested data prefix`() {
        val payloads = normalizeOpenAIStreamDataLines(
            """data:{"error":{"message":"unexpected end of data"}}"""
        )

        assertEquals(listOf("""{"error":{"message":"unexpected end of data"}}"""), payloads)
    }

    @Test
    fun `stream payload normalization keeps normal json payloads`() {
        val payloads = normalizeOpenAIStreamDataLines(
            """
            {"choices":[]}
            data:[DONE]
            """.trimIndent()
        )

        assertEquals(listOf("""{"choices":[]}"""), payloads)
    }

    @Test
    fun `stream payload normalization keeps multi-line single json payload intact`() {
        // SSE 允许服务端把一个 JSON payload 拆成多行 data:, OkHttp 用 \n 合并后
        // 不应再被按行拆碎
        val payloads = normalizeOpenAIStreamDataLines(
            "{\"id\":\"x\",\"choices\":[{\"delta\":\n{\"content\":\"hello\"},\"finish_reason\":null}]}"
        )

        assertEquals(1, payloads.size)
        val parsed = parseJsonObject(payloads.single())
        assertEquals("x", parsed["id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `stream payload normalization still splits independent json lines`() {
        val payloads = normalizeOpenAIStreamDataLines(
            """
            {"a":1}
            {"b":2}
            """.trimIndent()
        )

        assertEquals(listOf("""{"a":1}""", """{"b":2}"""), payloads)
    }

    @Test
    fun `forced reasoning content keeps deepseek thinking tool history valid`() {
        val messages = listOf(
            UIMessage.user("Use a tool"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("I will check that."),
                    createExecutedTool("call_1", "skills_list", "{}", "[]"),
                )
            )
        )

        val result = invokeBuildMessages(
            messages,
            forceReasoningContentForToolCalls = true,
        )

        val assistant = result[1].jsonObject
        assertEquals("assistant", assistant["role"]?.jsonPrimitive?.content)
        assertEquals("", assistant["reasoning_content"]?.jsonPrimitive?.content)
        assertTrue(assistant.containsKey("tool_calls"))
    }

    @Test
    fun `deepseek tool history only forces reasoning content for reasoning capable requests`() {
        val messages = listOf(
            UIMessage.user("Use a tool"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("I will check that."),
                    createExecutedTool("call_1", "skills_list", "{}", "[]"),
                )
            )
        )
        val provider = ProviderSetting.OpenAI(
            brand = OpenAIBrand.DEEPSEEK,
            baseUrl = "https://api.deepseek.com/v1",
        )
        val chatOnlyParams = TextGenerationParams(
            model = Model(
                modelId = "deepseek-chat",
                abilities = listOf(ModelAbility.TOOL),
            ),
            reasoningLevel = ReasoningLevel.AUTO,
        )

        val chatOnlyRequest = invokeBuildChatCompletionRequest(messages, chatOnlyParams, provider)
        val chatOnlyAssistant = chatOnlyRequest["messages"]!!.jsonArray[1].jsonObject
        assertFalse(chatOnlyAssistant.containsKey("reasoning_content"))

        val reasoningRequest = invokeBuildChatCompletionRequest(
            messages = messages,
            params = chatOnlyParams.copy(
                model = chatOnlyParams.model.copy(
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                )
            ),
            providerSetting = provider,
        )
        val reasoningAssistant = reasoningRequest["messages"]!!.jsonArray[1].jsonObject
        assertEquals("", reasoningAssistant["reasoning_content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `image encoding failure should fail instead of inserting empty text`() {
        try {
            invokeBuildMessages(
                listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Image("content://missing-image"))
                    )
                )
            )
            fail("Expected image encoding failure")
        } catch (error: InvocationTargetException) {
            assertTrue(error.cause is ImageEncodingException)
        }
    }

    @Test
    fun `multi-round reasoning and tool calls should be correctly ordered`() {
        // Scenario: Assistant message with multiple rounds of reasoning and tool calls
        // [Reasoning1, Text1, Tool1(executed), Reasoning2, Text2, Tool2(executed), Text3]
        val assistantMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "Let me think about this..."),
                UIMessagePart.Text("I'll search for information"),
                createExecutedTool("call_1", "search", """{"query": "test"}""", "Search result 1"),
                UIMessagePart.Reasoning(reasoning = "Now I need to calculate..."),
                UIMessagePart.Text("Let me calculate that"),
                createExecutedTool("call_2", "calculate", """{"expr": "1+1"}""", "2"),
                UIMessagePart.Text("The final answer is 2")
            )
        )

        val messages = listOf(
            UIMessage.user("What is 1+1?"),
            assistantMessage
        )

        val result = invokeBuildMessages(messages)

        // Result should contain:
        // 1. User message
        // 2. Assistant message with reasoning_content, content, and tool_calls for search
        // 3. Tool result for search
        // 4. Assistant message with reasoning_content, content, and tool_calls for calculate
        // 5. Tool result for calculate
        // 6. Assistant message with final text

        assertTrue("Should have at least 6 messages", result.size >= 6)

        // Verify user message
        val userMsg = result[0].jsonObject
        assertEquals("user", userMsg["role"]?.jsonPrimitive?.content)

        // Verify first assistant message (with first tool call)
        val assistant1 = result[1].jsonObject
        assertEquals("assistant", assistant1["role"]?.jsonPrimitive?.content)
        assertTrue("First assistant message should have tool_calls", assistant1.containsKey("tool_calls"))
        val toolCalls1 = assistant1["tool_calls"]?.jsonArray
        assertEquals(1, toolCalls1?.size)
        assertEquals("search", toolCalls1?.get(0)?.jsonObject?.get("function")?.jsonObject?.get("name")?.jsonPrimitive?.content)

        // Verify first tool result
        val toolResult1 = result[2].jsonObject
        assertEquals("tool", toolResult1["role"]?.jsonPrimitive?.content)
        assertEquals("call_1", toolResult1["tool_call_id"]?.jsonPrimitive?.content)

        // Verify second assistant message (with second tool call)
        val assistant2 = result[3].jsonObject
        assertEquals("assistant", assistant2["role"]?.jsonPrimitive?.content)
        assertTrue("Second assistant message should have tool_calls", assistant2.containsKey("tool_calls"))
        val toolCalls2 = assistant2["tool_calls"]?.jsonArray
        assertEquals(1, toolCalls2?.size)
        assertEquals("calculate", toolCalls2?.get(0)?.jsonObject?.get("function")?.jsonObject?.get("name")?.jsonPrimitive?.content)

        // Verify second tool result
        val toolResult2 = result[4].jsonObject
        assertEquals("tool", toolResult2["role"]?.jsonPrimitive?.content)
        assertEquals("call_2", toolResult2["tool_call_id"]?.jsonPrimitive?.content)

        // Verify final assistant message
        val assistant3 = result[5].jsonObject
        assertEquals("assistant", assistant3["role"]?.jsonPrimitive?.content)
        val content = assistant3["content"]
        assertTrue("Final assistant content should contain 'final answer'",
            content?.jsonPrimitive?.content?.contains("final answer") == true ||
            (content is JsonArray && content.any { it.jsonObject["text"]?.jsonPrimitive?.content?.contains("final answer") == true })
        )
    }

    @Test
    fun `parallel tool calls should be grouped together`() {
        // Scenario: Multiple tools called in parallel
        val assistantMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Let me search multiple sources"),
                createExecutedTool("call_1", "search_web", """{"query": "test1"}""", "Result 1"),
                createExecutedTool("call_2", "search_docs", """{"query": "test2"}""", "Result 2"),
                createExecutedTool("call_3", "search_wiki", """{"query": "test3"}""", "Result 3"),
                UIMessagePart.Text("Combined results show...")
            )
        )

        val messages = listOf(
            UIMessage.user("Search everything"),
            assistantMessage
        )

        val result = invokeBuildMessages(messages)

        // Verify parallel tools are in same assistant message
        var foundAssistantWithMultipleTools = false
        for (element in result) {
            val msg = element.jsonObject
            if (msg["role"]?.jsonPrimitive?.content == "assistant") {
                val toolCalls = msg["tool_calls"]?.jsonArray
                if (toolCalls != null && toolCalls.size == 3) {
                    foundAssistantWithMultipleTools = true
                    // Verify all three tool calls are present
                    val toolNames = toolCalls.map {
                        it.jsonObject["function"]?.jsonObject?.get("name")?.jsonPrimitive?.content
                    }
                    assertTrue(toolNames.contains("search_web"))
                    assertTrue(toolNames.contains("search_docs"))
                    assertTrue(toolNames.contains("search_wiki"))
                    break
                }
            }
        }
        assertTrue("Should have assistant message with 3 parallel tool calls", foundAssistantWithMultipleTools)

        // Verify 3 separate tool result messages
        val toolResults = result.filter {
            it.jsonObject["role"]?.jsonPrimitive?.content == "tool"
        }
        assertEquals(3, toolResults.size)
    }

    @Test
    fun `streamed parallel tool argument deltas should merge by tool call index`() {
        val accumulator = MessageStreamAccumulator(
            initialMessages = listOf(UIMessage.user("Use both tools"))
        )

        listOf(
            """
            {
              "role": "assistant",
              "tool_calls": [
                {"index": 0, "id": "call_a", "type": "function", "function": {"name": "tool_a", "arguments": ""}},
                {"index": 1, "id": "call_b", "type": "function", "function": {"name": "tool_b", "arguments": ""}}
              ]
            }
            """,
            """
            {
              "role": "assistant",
              "tool_calls": [
                {"index": 0, "function": {"arguments": "{\"a\""}},
                {"index": 1, "function": {"arguments": "{\"b\""}}
              ]
            }
            """,
            """
            {
              "role": "assistant",
              "tool_calls": [
                {"index": 0, "function": {"arguments": ":1}"}},
                {"index": 1, "function": {"arguments": ":2}"}}
              ]
            }
            """
        ).forEach { raw ->
            accumulator.append(streamChunk(invokeParseMessage(parseJsonObject(raw))))
        }

        val tools = accumulator.snapshot()
            .last()
            .getTools()
            .associateBy { it.toolCallId }

        assertEquals("""{"a":1}""", tools["call_a"]?.input)
        assertEquals("""{"b":2}""", tools["call_b"]?.input)
        assertEquals("tool_a", tools["call_a"]?.toolName)
        assertEquals("tool_b", tools["call_b"]?.toolName)
    }

    @Test
    fun `reasoning should only be included for messages after last user message`() {
        // First assistant message (before user's last message) - reasoning should NOT be included
        val assistant1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "Initial thinking"),
                UIMessagePart.Text("Initial response")
            )
        )

        // Second assistant message (after user's last message) - reasoning SHOULD be included
        val assistant2 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "Final thinking"),
                UIMessagePart.Text("Final response")
            )
        )

        val messages = listOf(
            UIMessage.user("First question"),
            assistant1,
            UIMessage.user("Second question"),
            assistant2
        )

        val result = invokeBuildMessages(messages)

        // Find assistant messages
        val assistantMessages = result.filter {
            it.jsonObject["role"]?.jsonPrimitive?.content == "assistant"
        }

        assertEquals(2, assistantMessages.size)

        // First assistant should NOT have reasoning_content
        val first = assistantMessages[0].jsonObject
        assertTrue("First assistant should not have reasoning_content",
            !first.containsKey("reasoning_content") ||
            first["reasoning_content"]?.jsonPrimitive?.content.isNullOrEmpty()
        )

        // Second assistant SHOULD have reasoning_content
        val second = assistantMessages[1].jsonObject
        assertTrue("Second assistant should have reasoning_content",
            second.containsKey("reasoning_content") &&
            second["reasoning_content"]?.jsonPrimitive?.content?.isNotEmpty() == true
        )
    }

    @Test
    fun `tool_call followed by tool result should maintain correct order`() {
        // Verify the pattern: assistant (with tool_calls) -> tool (result)
        val assistantMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Calling tool"),
                createExecutedTool("call_abc", "my_tool", """{"param": "value"}""", "Tool output")
            )
        )

        val messages = listOf(
            UIMessage.user("Use a tool"),
            assistantMessage
        )

        val result = invokeBuildMessages(messages)

        // Find the assistant message with tool_calls
        var assistantIndex = -1
        for (i in result.indices) {
            val msg = result[i].jsonObject
            if (msg["role"]?.jsonPrimitive?.content == "assistant" && msg.containsKey("tool_calls")) {
                assistantIndex = i
                break
            }
        }

        assertTrue("Should find assistant with tool_calls", assistantIndex >= 0)

        // The next message should be the tool result
        val nextMsg = result[assistantIndex + 1].jsonObject
        assertEquals("tool", nextMsg["role"]?.jsonPrimitive?.content)
        assertEquals("call_abc", nextMsg["tool_call_id"]?.jsonPrimitive?.content)
        assertEquals("my_tool", nextMsg["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun `complex multi-round conversation with interleaved reasoning and tools`() {
        // Complex scenario simulating agent conversation
        val messages = listOf(
            UIMessage.user("Plan and execute a task"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning(reasoning = "Step 1: Analyze the task"),
                    UIMessagePart.Text("First, I'll gather information"),
                    createExecutedTool("call_1", "gather_info", "{}", "Info gathered"),
                    UIMessagePart.Reasoning(reasoning = "Step 2: Process the information"),
                    UIMessagePart.Text("Now processing..."),
                    createExecutedTool("call_2", "process", "{}", "Processed"),
                    UIMessagePart.Reasoning(reasoning = "Step 3: Generate output"),
                    UIMessagePart.Text("Here is the result")
                )
            )
        )

        val result = invokeBuildMessages(messages)

        // Verify structure:
        // 1. user message
        // 2. assistant (reasoning + text + tool_calls)
        // 3. tool result
        // 4. assistant (reasoning + text + tool_calls)
        // 5. tool result
        // 6. assistant (reasoning + text)

        // Count message types
        val userCount = result.count { it.jsonObject["role"]?.jsonPrimitive?.content == "user" }
        val assistantCount = result.count { it.jsonObject["role"]?.jsonPrimitive?.content == "assistant" }
        val toolCount = result.count { it.jsonObject["role"]?.jsonPrimitive?.content == "tool" }

        assertEquals("Should have 1 user message", 1, userCount)
        assertEquals("Should have 2 tool results", 2, toolCount)
        assertTrue("Should have at least 3 assistant messages", assistantCount >= 3)

        // Verify order: each tool_calls should be immediately followed by tool result
        for (i in result.indices) {
            val msg = result[i].jsonObject
            if (msg["role"]?.jsonPrimitive?.content == "assistant" && msg.containsKey("tool_calls")) {
                assertTrue("Index should not be last", i < result.size - 1)
                val nextMsg = result[i + 1].jsonObject
                assertEquals("Tool result should follow tool_calls",
                    "tool", nextMsg["role"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun `assistant with only reasoning and empty text should be filtered out`() {
        val messages = listOf(
            UIMessage.user("Question 1"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning(reasoning = "thinking"),
                    UIMessagePart.Text("")
                )
            ),
            UIMessage.user("Question 2")
        )

        val result = invokeBuildMessages(messages)

        assertEquals(2, result.size)
        assertEquals("user", result[0].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("Question 1", result[0].jsonObject["content"]?.jsonPrimitive?.content)
        assertEquals("user", result[1].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("Question 2", result[1].jsonObject["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `latest assistant with reasoning and empty text should keep reasoning content`() {
        val messages = listOf(
            UIMessage.user("Question 1"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning(reasoning = "thinking"),
                    UIMessagePart.Text("")
                )
            )
        )

        val result = invokeBuildMessages(messages)

        assertEquals(2, result.size)
        assertEquals("user", result[0].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("assistant", result[1].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("thinking", result[1].jsonObject["reasoning_content"]?.jsonPrimitive?.content)
        assertEquals("", result[1].jsonObject["content"]?.jsonPrimitive?.content)
    }

    // ==================== Helper Functions ====================

    private fun parseJsonObject(raw: String): JsonObject =
        Json.parseToJsonElement(raw.trimIndent()).jsonObject

    private fun streamChunk(delta: UIMessage): MessageChunk = MessageChunk(
        id = "chunk",
        model = "test",
        choices = listOf(
            UIMessageChoice(
                index = 0,
                delta = delta,
                message = null,
                finishReason = null,
            )
        )
    )

    private fun createExecutedTool(
        callId: String,
        name: String,
        input: String,
        output: String
    ): UIMessagePart.Tool {
        return UIMessagePart.Tool(
            toolCallId = callId,
            toolName = name,
            input = input,
            output = listOf(UIMessagePart.Text(output))
        )
    }

    @Test fun mimo26EncodesVideoFromRegisteredModalities() {
        val url = "https://example.org/input.mp4"
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Video(url)))
        for (id in listOf("mimo-v2.6-pro", "mimo-v2.6-flash")) {
            val model = Model(modelId = id, inputModalities = ModelRegistry.MODEL_INPUT_MODALITIES.getData(id))
            val body = invokeBuildChatCompletionRequest(listOf(message), TextGenerationParams(model = model),
                ProviderSetting.OpenAI(baseUrl = "https://api.xiaomimimo.com/v1"))
            val part = body.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray.single().jsonObject
            assertEquals(id, "video_url", part.getValue("type").jsonPrimitive.content)
            assertEquals(id, url, part.getValue("video_url").jsonObject.getValue("url").jsonPrimitive.content)
        }
    }

    @Test fun flagshipThinkingFieldsMatchOpenAICompatibleEndpoints() {
        fun body(id: String, host: String, level: ReasoningLevel, enabled: Boolean = true) =
            invokeBuildChatCompletionRequest(listOf(UIMessage.user("hello")), TextGenerationParams(
                model = Model(modelId = id, abilities = if (enabled) listOf(ModelAbility.REASONING) else emptyList()),
                reasoningLevel = level), ProviderSetting.OpenAI(baseUrl = "https://$host/v1"))
        for ((id, host) in listOf("MiniMax-M4-Highspeed" to "api.minimax.io", "step-5-preview" to "api.stepfun.com",
            "gpt-6.3-astra" to "api.openai.com")) {
            for (level in ReasoningLevel.entries) {
                val request = body(id, host, level)
                val expected = when (level) {
                    ReasoningLevel.OFF -> "low"
                    ReasoningLevel.AUTO -> when {
                        id.startsWith("step") -> "high"
                        id.startsWith("gpt") -> "medium"
                        else -> "max"
                    }
                    else -> level.effort
                }
                assertEquals(id, expected, request.getValue("reasoning_effort").jsonPrimitive.content)
                assertFalse("thinking" in request)
            }
        }
        for (id in listOf("kimi-k3", "kimi-3.1-pro", "kimi-k3.1-pro", "glm-5-4")) {
            val request = body(id, if (id.startsWith("glm")) "open.bigmodel.cn" else "api.moonshot.cn", ReasoningLevel.XHIGH)
            assertEquals("max", request.getValue("reasoning_effort").jsonPrimitive.content)
            if (id.startsWith("glm")) assertEquals("enabled", request.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
            else assertFalse("thinking" in request)
        }
        for ((level, expected) in listOf(ReasoningLevel.OFF to "low", ReasoningLevel.AUTO to "max", ReasoningLevel.MEDIUM to "high")) {
            val request = body("glm-5-4", "open.bigmodel.cn", level)
            assertEquals("enabled", request.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals(expected, request.getValue("reasoning_effort").jsonPrimitive.content)
        }
        for (level in listOf(ReasoningLevel.OFF, ReasoningLevel.LOW, ReasoningLevel.HIGH, ReasoningLevel.XHIGH)) {
            val request = body("qwen-4-max", "dashscope.aliyuncs.com", level)
            assertEquals(JsonPrimitive(level.isEnabled), request["enable_thinking"])
            assertEquals(level.effort.takeIf { level.isEnabled }, request["reasoning_effort"]?.jsonPrimitive?.content)
            assertFalse("thinking_budget" in request)
        }
        assertEquals("none", body("gpt-6.1-terra", "api.openai.com", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
        assertFalse("reasoning_effort" in body("grok-4.7", "grok.com", ReasoningLevel.HIGH))
        assertFalse("reasoning_effort" in body("unknown-chat", "example.org", ReasoningLevel.HIGH, false))
    }

    @Test fun kimiFlashOnlySendsTopLevelLowHighOrMax() {
        for ((id, host) in listOf("k3.2-flash" to "api.moonshot.cn", "kimi-k3.2-flash" to "api.moonshot.cn",
            "kimi-3.2-flash" to "api.moonshot.ai", "moonshot/k3.2-flash" to "openrouter.ai")) {
            val provider = ProviderSetting.OpenAI(baseUrl = "https://$host/v1")
            val messages = listOf(UIMessage.user("hello"))
            for (level in ReasoningLevel.entries) {
                val expected = when (level) {
                    ReasoningLevel.LOW, ReasoningLevel.OFF -> "low"
                    ReasoningLevel.AUTO, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH -> "high"
                    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "max"
                }
                val params = TextGenerationParams(
                    model = Model(modelId = id, abilities = listOf(ModelAbility.REASONING)),
                    reasoningLevel = level,
                    customBody = listOf(CustomBody("reasoning_effort", JsonPrimitive("xhigh")),
                        CustomBody("thinking", buildJsonObject { put("type", "enabled") })),
                )
                for (body in listOf(invokeBuildChatCompletionRequest(messages, params, provider),
                    ResponseRequestEncoder.buildRequestBody(provider, messages, params, stream = true))) {
                    assertEquals("$id $level", expected, body.getValue("reasoning_effort").jsonPrimitive.content)
                    assertFalse("thinking" in body)
                    assertFalse("reasoning" in body)
                }
            }
        }
    }

    @Test fun retiredThinkingFieldsAreNotRestoredBySavedCustomBodies() {
        for ((id, field) in listOf("qwen4-max" to "thinking_budget", "kimi-k3.2-flash" to "thinking")) {
            val params = TextGenerationParams(
                model = Model(modelId = id, abilities = listOf(ModelAbility.REASONING)),
                reasoningLevel = ReasoningLevel.HIGH,
                customBody = listOf(CustomBody(field, JsonPrimitive(2048)), CustomBody("other", JsonPrimitive(42))),
            )
            val body = invokeBuildChatCompletionRequest(listOf(UIMessage.user("hello")), params, ProviderSetting.OpenAI())
            assertFalse(field in body)
            assertEquals(JsonPrimitive(42), body["other"])
        }
    }
}
