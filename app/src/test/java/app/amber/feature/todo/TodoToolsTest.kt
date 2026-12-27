package app.amber.feature.todo

import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.tools.TOOL_SEARCH_TOOL_NAME
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.ToolRisk
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoToolsTest {
    @Test
    fun todoListMasksAllUserText() = runBlocking {
        val store = PersonalTodoStore()
        store.add("token=hidden", "Bearer hidden", resultSummary = "password=hidden")
        val tool = createPersonalTodoTools(store, conversationId = Uuid.random()).single { it.name == "todo_list" }
        val item = parsePayload(tool.execute(buildJsonObject {}))["todos"]!!.jsonArray.single().jsonObject
        for (field in listOf("title", "note", "result_summary")) {
            assertTrue(item.getValue(field).jsonPrimitive.content.contains("[redacted]"))
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun parsePayload(parts: List<UIMessagePart>): JsonObject =
        json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject

    @Test
    fun todoToolsAreResidentMinimalApprovalFreeNormalRiskWithNaturalPhrases() {
        val store = PersonalTodoStore(storageFile = null)
        val tools = createPersonalTodoTools(store, conversationId = Uuid.random())
        assertEquals(PERSONAL_TODO_TOOL_NAMES, tools.map { it.name }.toSet())

        val filtered = ToolProfileFilter.filter(tools, MainAgentToolProfile.MINIMAL)
        assertEquals(PERSONAL_TODO_TOOL_NAMES, filtered.tools.map { it.name }.toSet())

        val registry = ToolRegistry.from(tools)
        PERSONAL_TODO_TOOL_NAMES.forEach { name ->
            val meta = registry.metadataFor(name)!!
            assertFalse("$name mutates should be false", meta.mutates)
            assertFalse("$name needsApproval should be false", meta.needsApproval)
            assertTrue("$name autoApprovable should be true", meta.autoApprovable)
            assertEquals(ToolRisk.Normal, meta.risk)
        }

        val hiddenTools = (0 until 45).map { idx ->
            Tool(name = "hidden_$idx", description = "hidden $idx", execute = { listOf(UIMessagePart.Text("ok")) })
        }
        val searchTool = Tool(name = TOOL_SEARCH_TOOL_NAME, description = "search", execute = { emptyList() })
        val exposure = ToolExposureState.from(hiddenTools + tools + searchTool)
        assertTrue(exposure.enabled)
        val exposedNames = exposure.toolsForStep().map { it.name }.toSet()
        assertTrue(PERSONAL_TODO_TOOL_NAMES.all { it in exposedNames })

        assertEquals("正在记入待办", describeToolActivityNaturally(TODO_ADD_TOOL_NAME))
        assertEquals("正在更新待办状态", describeToolActivityNaturally(TODO_COMPLETE_TOOL_NAME))
        assertEquals("正在查看待办清单", describeToolActivityNaturally(TODO_LIST_TOOL_NAME))
    }

    @Test
    fun todoAddCompleteAndListCoverTodoSuggestedAndDoneBucketsWithResultSummary() = runBlocking {
        var now = 1_000L
        val store = PersonalTodoStore(storageFile = null, clock = { now })
        val convId = Uuid.random()
        val tools = createPersonalTodoTools(
            todoStore = store,
            conversationId = convId,
            sourceLabelProvider = { "主对话" },
        ).associateBy { it.name }

        // 1. Add regular todo
        val addTodo = parsePayload(
            tools.getValue(TODO_ADD_TOOL_NAME).execute(
                buildJsonObject {
                    put("title", "整理季度OKR复盘")
                    put("note", "周五下午前发出")
                },
            ),
        )
        assertTrue(addTodo["ok"]!!.jsonPrimitive.boolean)
        val todoId = addTodo["todo"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals("todo", addTodo["todo"]!!.jsonObject["kind"]!!.jsonPrimitive.content)

        // 2. Add suggested item for "为你发现"
        now = 2_000L
        val addSuggested = parsePayload(
            tools.getValue(TODO_ADD_TOOL_NAME).execute(
                buildJsonObject {
                    put("title", "补齐报销单发票附件")
                    put("note", "上周对话提到还缺打车电子发票")
                    put("kind", "suggested")
                },
            ),
        )
        assertTrue(addSuggested["ok"]!!.jsonPrimitive.boolean)
        assertEquals("suggested", addSuggested["todo"]!!.jsonObject["kind"]!!.jsonPrimitive.content)

        // 3. Add directly completed recap item for "最近做过"
        now = 3_000L
        val addDone = parsePayload(
            tools.getValue(TODO_ADD_TOOL_NAME).execute(
                buildJsonObject {
                    put("title", "对比三家云服务器价格")
                    put("kind", "done")
                    put("result_summary", "腾讯云轻量 4C8G 性价比最高，已整理对比表")
                },
            ),
        )
        assertTrue(addDone["ok"]!!.jsonPrimitive.boolean)
        assertEquals("recorded_done", addDone["status"]!!.jsonPrimitive.content)
        assertTrue(addDone["todo"]!!.jsonObject["completed"]!!.jsonPrimitive.boolean)

        // 4. List active items (excludes done by default)
        val listedActive = parsePayload(tools.getValue(TODO_LIST_TOOL_NAME).execute(buildJsonObject {}))
        assertEquals(1, listedActive["active_todo_count"]!!.jsonPrimitive.int)
        assertEquals(1, listedActive["suggested_count"]!!.jsonPrimitive.int)
        assertEquals(1, listedActive["completed_count"]!!.jsonPrimitive.int)
        assertEquals(2, listedActive["todos"]!!.jsonArray.size)

        // 5. Complete todo with result_summary
        now = 4_000L
        val completed = parsePayload(
            tools.getValue(TODO_COMPLETE_TOOL_NAME).execute(
                buildJsonObject {
                    put("id", todoId)
                    put("result_summary", "已完成三项核心指标复盘并归档")
                },
            ),
        )
        assertTrue(completed["ok"]!!.jsonPrimitive.boolean)
        assertEquals("completed", completed["status"]!!.jsonPrimitive.content)
        assertEquals(
            "已完成三项核心指标复盘并归档",
            completed["todo"]!!.jsonObject["result_summary"]!!.jsonPrimitive.content,
        )

        // 6. List with include_completed=true shows all 3 items
        val listedAll = parsePayload(
            tools.getValue(TODO_LIST_TOOL_NAME).execute(
                buildJsonObject { put("include_completed", true) },
            ),
        )
        assertEquals(0, listedAll["active_todo_count"]!!.jsonPrimitive.int)
        assertEquals(1, listedAll["suggested_count"]!!.jsonPrimitive.int)
        assertEquals(2, listedAll["completed_count"]!!.jsonPrimitive.int)
        assertEquals(3, listedAll["todos"]!!.jsonArray.size)
    }
}
