package app.amber.feature.cron

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.task.AgentTaskStore
import app.amber.feature.tools.AgentCronTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executor
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentCronSpecialistBotRoutingTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeCronAlarmOps : CronAlarmOperations {
        override fun scheduleExact(taskId: String, triggerAtEpochMs: Long) = Unit
        override fun cancel(taskId: String) = Unit
    }

    private lateinit var context: Context
    private lateinit var mainSessionStore: PersonalAgentMainSessionStore
    private lateinit var botStore: SpecialistBotStore
    private lateinit var manager: AgentCronManager
    private lateinit var tools: AgentCronTools
    private val createdTaskIds = mutableListOf<String>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val workerExecutor = Executor { }
        val taskExecutor = Executor { runnable ->
            Thread(runnable, "AgentCronBotRoutingTest").apply { isDaemon = true }.start()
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
        val prefs = context.getSharedPreferences("cron_bot_routing_${Uuid.random()}", Context.MODE_PRIVATE)
        mainSessionStore = PersonalAgentMainSessionStore.createForTesting(prefs)
        botStore = SpecialistBotStore(storageFile = null)
        manager = AgentCronManager(
            context = context,
            json = json,
            agentTaskStore = AgentTaskStore(context, json),
            alarmOperations = FakeCronAlarmOps(),
            exactAlarmAllowed = { false },
            nowProvider = { 1_796_000_000_000L },
        )
        tools = AgentCronTools(manager, botStore)
    }

    @After
    fun tearDown() {
        runBlocking {
            createdTaskIds.forEach { manager.deleteTask(it) }
        }
    }

    private fun parsePayload(parts: List<UIMessagePart>): JsonObject =
        json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject

    @Test
    fun `legacy cron task JSON without targetBotId deserializes cleanly with null targetBotId`() {
        val legacyJson = """
            {
              "tasks": [
                {
                  "id": "legacy-1",
                  "title": "旧任务",
                  "prompt": "汇总昨日待办",
                  "cronExpression": "0 9 * * *",
                  "timezoneId": "UTC",
                  "conversationId": "00000000-0000-0000-0000-000000000099",
                  "enabled": true,
                  "createdAtMs": 1000,
                  "updatedAtMs": 1000
                }
              ]
            }
        """.trimIndent()
        val decoded = json.decodeFromString(AgentCronTaskStore.serializer(), legacyJson)
        assertEquals(1, decoded.tasks.size)
        assertNull(decoded.tasks.single().targetBotId)
    }

    @Test
    fun `resolveCronRoutingTarget routes bound tasks to specialist bot and falls back to main when unbound or deleted`() {
        val mainId = mainSessionStore.localMainConversationId()
        val bot = botStore.create(name = "管钱助手", instructions = "管账", avatarEmoji = "💰")

        val unboundTarget = resolveCronRoutingTarget(
            targetBotId = null,
            findBot = botStore::findById,
            mainSessionStore = mainSessionStore,
        )!!
        assertEquals(mainId, unboundTarget.conversationId)
        assertNull(unboundTarget.specialistBot)

        val boundTarget = resolveCronRoutingTarget(
            targetBotId = bot.id,
            findBot = botStore::findById,
            mainSessionStore = mainSessionStore,
        )!!
        assertEquals(bot.conversationId, boundTarget.conversationId)
        assertEquals(bot.id, boundTarget.specialistBot?.id)

        // After bot deletion, routing safely falls back to main conversation.
        botStore.delete(bot.id)
        val fallbackTarget = resolveCronRoutingTarget(
            targetBotId = bot.id,
            findBot = botStore::findById,
            mainSessionStore = mainSessionStore,
        )!!
        assertEquals(mainId, fallbackTarget.conversationId)
        assertNull(fallbackTarget.specialistBot)
    }

    @Test
    fun archivedTargetKeepsItsTaskTranscriptAndDeliveryConversation() = runBlocking {
        val bot = botStore.create(name = "日程", instructions = "管日程")
        val task = manager.createTask("Report", "Summarize", "0 9 * * *", "UTC", true, bot.id)
        createdTaskIds += task.id
        botStore.update(bot.id, archived = true)
        val target = botStore.bots.value.single { it.id == task.targetBotId }
        val saved = manager.updateTask(task.id, title = "Edited", targetBotId = target.id)
        assertEquals(task.conversationId, saved.conversationId)
        val route = resolveCronRoutingTarget(saved.targetBotId, botStore::findById, mainSessionStore)
        assertEquals(bot.conversationId, route?.conversationId)
    }

    @Test
    fun `reassigning or losing a bot starts a fresh task transcript`(): Unit = runBlocking {
        val first = botStore.create(name = "First", instructions = "First role")
        val second = botStore.create(name = "Second", instructions = "Second role")
        val task = manager.createTask("Report", "Summarize", "0 9 * * *", "UTC", true, first.id)
        createdTaskIds += task.id
        assertEquals(task.conversationId, manager.updateTask(task.id, title = "New title").conversationId)
        val rebound = manager.updateTask(task.id, targetBotId = second.id)
        assertNotEquals(task.conversationId, rebound.conversationId)

        botStore.delete(second.id)
        val workManager = WorkManager.getInstance(context) as WorkManagerImpl
        val work = workManager.getWorkInfosForUniqueWork("amberagent_cron_${task.id}").get().single { !it.state.isFinished }
        withContext(Dispatchers.IO) {
            workManager.workDatabase.workSpecDao().setState(WorkInfo.State.RUNNING, work.id.toString())
        }
        val fallback = manager.prepareTriggeredRun(task.id, work.id, botExists = { botStore.findById(it) != null })!!
        assertNull(fallback.targetBotId)
        assertEquals(true, fallback.lostTargetBot)
        assertNotEquals(rebound.conversationId, fallback.conversationId)
        assertEquals(fallback, manager.listTasks().single { it.id == task.id })
    }

    @Test
    fun `cron_task_create and cron_task_update support target_bot_name binding and clearing back to main`(): Unit = runBlocking {
        val bot = botStore.create(name = "管钱助手", instructions = "管账", avatarEmoji = "💰")
        val byName = tools.getTools().associateBy { it.name }

        // Unknown bot returns error cleanly.
        val missingResp = parsePayload(
            byName.getValue("cron_task_create").execute(
                buildJsonObject {
                    put("title", "账单周报")
                    put("prompt", "整理本周消费")
                    put("cron_expression", "0 20 * * 0")
                    put("target_bot_name", "不存在的助手")
                },
            ),
        )
        assertEquals("error", missingResp["status"]!!.jsonPrimitive.content)

        // Create bound to specialist bot by name.
        val created = parsePayload(
            byName.getValue("cron_task_create").execute(
                buildJsonObject {
                    put("title", "账单周报")
                    put("prompt", "整理本周消费")
                    put("cron_expression", "0 20 * * 0")
                    put("target_bot_name", "管钱助手")
                },
            ),
        )
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        val taskJson = created["task"]!!.jsonObject
        val taskId = taskJson["id"]!!.jsonPrimitive.content
        createdTaskIds += taskId
        assertEquals(bot.id, taskJson["target_bot_id"]!!.jsonPrimitive.content)
        assertEquals("管钱助手", taskJson["target_bot_name"]!!.jsonPrimitive.content)

        // Update back to main clears targetBotId.
        val cleared = parsePayload(
            byName.getValue("cron_task_update").execute(
                buildJsonObject {
                    put("task_id", taskId)
                    put("target_bot_name", "main")
                },
            ),
        )
        assertEquals("updated", cleared["status"]!!.jsonPrimitive.content)
        assertNull(cleared["task"]!!.jsonObject["target_bot_id"]?.jsonPrimitive?.contentOrNull)
    }
}
