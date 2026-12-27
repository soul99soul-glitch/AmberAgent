package app.amber.feature.tools

import app.amber.core.ai.tools.manageSchedule
import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.cron.AgentCronManager
import app.amber.feature.cron.CronAlarmOperations
import app.amber.feature.proactive.heartbeat.InMemoryLocalHeartbeatStorage
import app.amber.feature.proactive.heartbeat.LocalHeartbeatAlarmOperations
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduler
import app.amber.feature.proactive.heartbeat.LocalHeartbeatStore
import app.amber.feature.proactive.heartbeat.LocalHeartbeatWorkOperations
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.task.AgentTaskStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentCronToolsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class FakeCronAlarmOps : CronAlarmOperations {
        val scheduled = mutableMapOf<String, Long>()
        val cancelled = mutableListOf<String>()

        override fun scheduleExact(taskId: String, triggerAtEpochMs: Long) {
            scheduled[taskId] = triggerAtEpochMs
        }

        override fun cancel(taskId: String) {
            scheduled.remove(taskId)
            cancelled += taskId
        }
    }

    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var manager: AgentCronManager
    private lateinit var tools: AgentCronTools
    private var nowMs: Long = 1_795_939_200_000L // 2026-11-29T08:00:00Z
    private val createdIds = mutableListOf<String>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val workerExecutor = Executor { /* Keep work ENQUEUED for deterministic tests. */ }
        val taskExecutor = Executor { runnable ->
            Thread(runnable, "AgentCronToolsTest").apply { isDaemon = true }.start()
        }
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(
                context,
                Configuration.Builder()
                    .setExecutor(workerExecutor)
                    .setTaskExecutor(taskExecutor)
                    .build(),
            )
        }
        workManager = WorkManager.getInstance(context)
        manager = AgentCronManager(
            context = context,
            json = json,
            agentTaskStore = AgentTaskStore(context, json),
            alarmOperations = FakeCronAlarmOps(),
            exactAlarmAllowed = { true },
            nowProvider = { nowMs },
        )
        tools = AgentCronTools(manager)
    }

    @After
    fun tearDown() {
        runBlocking {
            createdIds.forEach { manager.deleteTask(it) }
        }
    }

    private fun parsePayload(parts: List<UIMessagePart>): JsonObject {
        val text = (parts.single() as UIMessagePart.Text).text
        return json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun scheduleDelegatesToExistingManager() = runBlocking {
        val task = manager.createTask("Title", "Prompt", "30 8 * * *", "UTC", false)
        createdIds += task.id
        val delegates = tools.getTools()
        delegates.manageSchedule("enable", task.id, buildJsonObject {})
        assertTrue(manager.listTasks().single { it.id == task.id }.enabled)
        delegates.manageSchedule("disable", task.id, buildJsonObject {})
        assertFalse(manager.listTasks().single { it.id == task.id }.enabled)
        delegates.manageSchedule("update", task.id, buildJsonObject { put("title", "Changed") })
        assertEquals("Changed", manager.listTasks().single { it.id == task.id }.title)
        delegates.manageSchedule("delete", task.id, buildJsonObject {})
        assertTrue(manager.listTasks().none { it.id == task.id })
    }

    @Test
    fun `all five cron task tools are approval-free both directly and via ToolRegistry`() {
        val rawTools = tools.getTools()
        assertEquals(
            setOf("cron_task_list", "cron_task_create", "cron_task_update", "cron_task_delete", "cron_task_run_now"),
            rawTools.map { it.name }.toSet(),
        )
        rawTools.forEach { tool ->
            assertFalse("${tool.name} should not require approval", tool.needsApproval)
            assertTrue("${tool.name} should allow auto approval", tool.allowsAutoApproval)
        }

        val registry = ToolRegistry.from(rawTools)
        val resolver = PermissionDecisionResolver()
        registry.tools().forEach { registered ->
            assertFalse("Registry ${registered.name} should not require approval", registered.needsApproval)
            assertEquals("cron", registry.metadataFor(registered.name)?.category)
            val decision = resolver.resolve(
                toolDef = registered,
                tool = UIMessagePart.Tool(
                    toolCallId = "call-${registered.name}",
                    toolName = registered.name,
                    input = "{}",
                ),
                autoApproveTools = false,
                autoApproveHighRiskTools = false,
            )
            assertEquals("${registered.name} should ALLOW without approval dialog", PermissionDecisionAction.ALLOW, decision.action)
        }
    }

    @Test
    fun `create list update run_now delete flow includes last_result_summary and local timestamps`(): Unit = runBlocking {
        val byName = tools.getTools().associateBy { it.name }

        val created = parsePayload(
            byName.getValue("cron_task_create").execute(
                buildJsonObject {
                    put("title", "早间简报")
                    put("prompt", "整理今日待办")
                    put("cron_expression", "30 8 * * *")
                    put("timezone", "UTC")
                },
            ),
        )
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        val createdTask = created["task"]!!.jsonObject
        val taskId = createdTask["id"]!!.jsonPrimitive.content
        createdIds += taskId
        assertEquals("2026-11-29 08:30", createdTask["next_run_local"]!!.jsonPrimitive.content)

        // Simulate a completed run so last_result_summary and last_run_local populate.
        val work = workManager.getWorkInfosForUniqueWork("amberagent_cron_$taskId").get()
            .first { !it.state.isFinished }
        val workSpecs = (workManager as WorkManagerImpl).workDatabase.workSpecDao()
        withContext(Dispatchers.IO) {
            workSpecs.setState(WorkInfo.State.RUNNING, work.id.toString())
        }
        assertNotNull(manager.prepareTriggeredRun(taskId, work.id))
        assertTrue(manager.markRunStarted(taskId, work.id))
        assertTrue(manager.markRunCompleted(taskId, work.id, resultSummary = "今日 3 项重点待办已汇总"))
        withContext(Dispatchers.IO) {
            workSpecs.setState(WorkInfo.State.SUCCEEDED, work.id.toString())
        }

        val listed = parsePayload(byName.getValue("cron_task_list").execute(buildJsonObject {}))
        val listedTask = listed["tasks"]!!.jsonArray
            .map { it.jsonObject }
            .first { it["id"]!!.jsonPrimitive.content == taskId }
        assertEquals("今日 3 项重点待办已汇总", listedTask["last_result_summary"]!!.jsonPrimitive.content)
        assertEquals("2026-11-29 08:00", listedTask["last_run_local"]!!.jsonPrimitive.content)
        assertNotNull(listedTask["next_run_local"]!!.jsonPrimitive.contentOrNull)

        // run_now succeeds for existing task and returns not_found for missing id.
        val missingRun = parsePayload(
            byName.getValue("cron_task_run_now").execute(buildJsonObject { put("task_id", "missing-id") }),
        )
        assertEquals("not_found", missingRun["status"]!!.jsonPrimitive.content)

        val triggeredRun = parsePayload(
            byName.getValue("cron_task_run_now").execute(buildJsonObject { put("task_id", taskId) }),
        )
        assertEquals("triggered", triggeredRun["status"]!!.jsonPrimitive.content)
        assertEquals(taskId, triggeredRun["task_id"]!!.jsonPrimitive.content)
        assertEquals("早间简报", triggeredRun["task"]!!.jsonObject["title"]!!.jsonPrimitive.content)

        val updated = parsePayload(
            byName.getValue("cron_task_update").execute(
                buildJsonObject {
                    put("task_id", taskId)
                    put("enabled", false)
                },
            ),
        )
        assertEquals("updated", updated["status"]!!.jsonPrimitive.content)
        assertEquals(false, updated["task"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)

        val deleted = parsePayload(
            byName.getValue("cron_task_delete").execute(buildJsonObject { put("task_id", taskId) }),
        )
        assertEquals("deleted", deleted["status"]!!.jsonPrimitive.content)
        createdIds.remove(taskId)
        Unit
    }

    @Test
    fun `tool_search discovers cron and proactive check-in tools from Chinese and English queries`() {
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage())
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = object : LocalHeartbeatAlarmOperations {
                override fun scheduleExact(triggerAtEpochMs: Long) = Unit
                override fun cancel() = Unit
            },
            workOperations = object : LocalHeartbeatWorkOperations {
                override suspend fun scheduleDelayedFallback(delayMs: Long) = Unit
                override suspend fun cancelFallback() = Unit
                override suspend fun enqueueImmediateTick(reason: String) = Unit
            },
            exactAlarmAllowed = { false },
        )
        val heartbeatTools = LocalHeartbeatTools(store, scheduler)
        val registry = ToolRegistry.from(tools.getTools() + heartbeatTools.getTools())
        val searchIndex = ToolSearchIndex(registry)

        fun expanded(query: String, category: String? = null, limit: Int = 8): List<String> =
            searchIndex.searchPayload(query, category, limit)["expanded_tools"]!!.jsonArray
                .mapNotNull { it.jsonPrimitive.contentOrNull }

        val proactiveHits = expanded("主动任务")
        assertTrue("Expected cron_task_create in $proactiveHits", "cron_task_create" in proactiveHits)
        assertTrue("Expected proactive_checkin_configure in $proactiveHits", "proactive_checkin_configure" in proactiveHits)

        val autoCheckInHits = expanded("打开自动巡检")
        assertEquals("proactive_checkin_configure", autoCheckInHits.first())

        val heartbeatHits = expanded("自驱心跳")
        assertTrue(heartbeatHits.any { it.startsWith("proactive_checkin_") })

        val scheduleHits = expanded("定时任务")
        assertTrue("cron_task_create" in scheduleHits)
        assertTrue("cron_task_run_now" in scheduleHits)

        val cronCategoryHits = expanded("proactive", category = "cron")
        assertEquals(8, cronCategoryHits.size)
    }

    @Test
    fun `natural activity phrases cover cron task tools without raw names`() {
        assertEquals("正在查看定时任务", describeToolActivityNaturally("cron_task_list"))
        assertEquals("正在设置定时任务", describeToolActivityNaturally("cron_task_create"))
        assertEquals("正在修改定时任务", describeToolActivityNaturally("cron_task_update"))
        assertEquals("正在删除定时任务", describeToolActivityNaturally("cron_task_delete"))
        assertEquals("正在运行定时任务", describeToolActivityNaturally("cron_task_run_now"))
    }
}
