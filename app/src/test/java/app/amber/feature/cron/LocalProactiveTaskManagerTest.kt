package app.amber.feature.cron

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import app.amber.feature.task.AgentTaskStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalProactiveTaskManagerTest {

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
    private lateinit var taskStore: AgentTaskStore
    private lateinit var alarmOps: FakeCronAlarmOps
    private lateinit var manager: AgentCronManager
    private var nowMs: Long = 1_795_939_200_000L // 2026-11-29T08:00:00Z
    private val createdIds = mutableListOf<String>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val workerExecutor = Executor { /* Keep work ENQUEUED for deterministic transitions. */ }
        val taskExecutor = Executor { runnable ->
            Thread(runnable, "LocalProactiveTaskManagerTest").apply { isDaemon = true }.start()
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
        taskStore = AgentTaskStore(context, Json)
        alarmOps = FakeCronAlarmOps()
        manager = AgentCronManager(
            context = context,
            json = Json,
            agentTaskStore = taskStore,
            alarmOperations = alarmOps,
            exactAlarmAllowed = { true },
            nowProvider = { nowMs },
        )
    }

    @After
    fun tearDown() {
        runBlocking {
            createdIds.forEach { manager.deleteTask(it) }
        }
    }

    @Test
    fun `create toggle pause resume and edit update schedule and exact alarms`() = runBlocking {
        val created = manager.createTask(
            title = "每日早间简报",
            prompt = "整理今日日程",
            cronExpression = CronSchedulePreset.DAILY_MORNING.cronExpression,
            timezoneId = "UTC",
            enabled = true,
        )
        createdIds += created.id

        assertNotNull(created.nextRunAtMs)
        assertEquals(created.nextRunAtMs, alarmOps.scheduled[created.id])
        assertEquals("每天 08:30", formatCronScheduleHumanReadable(created.cronExpression, chinese = true))

        val paused = manager.updateTask(created.id, enabled = false)
        assertFalse(paused.enabled)
        assertNull(paused.nextRunAtMs)
        assertNull(alarmOps.scheduled[created.id])
        assertTrue(created.id in alarmOps.cancelled)

        val resumed = manager.updateTask(
            id = created.id,
            title = "工作日晨报",
            cronExpression = CronSchedulePreset.WEEKDAY_MORNING.cronExpression,
            enabled = true,
        )
        assertTrue(resumed.enabled)
        assertEquals("工作日晨报", resumed.title)
        assertEquals("每工作日 09:00", formatCronScheduleHumanReadable(resumed.cronExpression, chinese = true))
        assertNotNull(resumed.nextRunAtMs)
        assertEquals(resumed.nextRunAtMs, alarmOps.scheduled[created.id])
    }

    @Test
    fun `single failed run still schedules guaranteed future next run`() = runBlocking {
        val task = manager.createTask(
            title = "每小时检查",
            prompt = "汇总提醒",
            cronExpression = CronSchedulePreset.HOURLY.cronExpression,
            timezoneId = "UTC",
            enabled = true,
        )
        createdIds += task.id

        val initialWork = activeWork(task.id)
        val workSpecs = (workManager as WorkManagerImpl).workDatabase.workSpecDao()
        withContext(Dispatchers.IO) {
            workSpecs.setState(WorkInfo.State.RUNNING, initialWork.id.toString())
        }

        val prepared = manager.prepareTriggeredRun(task.id, initialWork.id, manual = false)
        assertNotNull(prepared)
        assertTrue(manager.markRunStarted(task.id, initialWork.id))
        assertTrue(manager.markRunFailed(task.id, initialWork.id, "Temporary network timeout"))

        // Advance clock past the previously computed nextRunAtMs (simulating a long/delayed run).
        val staleNext = prepared!!.nextRunAtMs!!
        nowMs = staleNext + 10 * 60_000L

        manager.scheduleNextRun(task.id, initialWork.id)

        val chain = workManager.getWorkInfosForUniqueWork("amberagent_cron_${task.id}").get()
        assertEquals(WorkInfo.State.RUNNING, chain.single { it.id == initialWork.id }.state)
        val successor = chain.single { it.state == WorkInfo.State.BLOCKED }
        // A restart between enqueueing the successor and the parent's return
        // cannot rerun the model or append another occurrence.
        assertNull(manager.prepareTriggeredRun(task.id, initialWork.id))
        manager.scheduleNextRun(task.id, initialWork.id)
        val recoveredChain = workManager.getWorkInfosForUniqueWork("amberagent_cron_${task.id}").get()
        assertEquals(successor.id, recoveredChain.single { it.state == WorkInfo.State.BLOCKED }.id)

        val afterFailure = manager.listTasks().first { it.id == task.id }
        assertEquals(AgentCronTaskStatus.Failed, afterFailure.lastStatus)
        assertEquals("Temporary network timeout", afterFailure.lastError)
        assertNotNull(afterFailure.nextRunAtMs)
        assertTrue(
            "Next run must be strictly in the future after a failure",
            afterFailure.nextRunAtMs!! > nowMs,
        )
        assertEquals(afterFailure.nextRunAtMs, alarmOps.scheduled[task.id])
    }

    @Test
    fun `completed run persists result summary and rescheduleAll refreshes stale next run`() = runBlocking {
        val task = manager.createTask(
            title = "晚间复盘",
            prompt = "总结今天待办",
            cronExpression = CronSchedulePreset.DAILY_EVENING.cronExpression,
            timezoneId = "UTC",
            enabled = true,
        )
        createdIds += task.id

        val work = activeWork(task.id)
        val workSpecs = (workManager as WorkManagerImpl).workDatabase.workSpecDao()
        withContext(Dispatchers.IO) {
            workSpecs.setState(WorkInfo.State.RUNNING, work.id.toString())
        }
        assertNotNull(manager.prepareTriggeredRun(task.id, work.id))
        assertTrue(manager.markRunStarted(task.id, work.id))
        assertTrue(manager.markRunCompleted(task.id, work.id, resultSummary = "今日 3 项任务全部完成"))
        withContext(Dispatchers.IO) {
            workSpecs.setState(WorkInfo.State.SUCCEEDED, work.id.toString())
        }

        val completed = manager.listTasks().first { it.id == task.id }
        assertEquals(AgentCronTaskStatus.Succeeded, completed.lastStatus)
        assertEquals("今日 3 项任务全部完成", completed.lastResultSummary)

        // Advance past nextRunAtMs (e.g. phone was turned off) and simulate reboot rescheduleAll.
        nowMs = completed.nextRunAtMs!! + 2 * 60 * 60_000L
        manager.rescheduleAll()

        val refreshed = manager.listTasks().first { it.id == task.id }
        assertTrue(refreshed.nextRunAtMs!! > nowMs)
        assertEquals(refreshed.nextRunAtMs, alarmOps.scheduled[task.id])
    }

    @Test
    fun `cold start and simultaneous alarms claim an overdue occurrence once`() = runBlocking {
        val task = createHourlyTask()
        val original = activeWork(task.id)
        nowMs = task.nextRunAtMs!! - 1_000
        assertFalse(manager.triggerDueTask(task.id))
        assertEquals(original.id, activeWork(task.id).id)

        nowMs += 2_000
        assertEquals(listOf(task.id), manager.listDueEnabledTasks().map { it.id })
        manager.rescheduleAll()
        val claimed = activeWork(task.id)
        assertTrue(claimed.id != original.id)
        assertEquals(task.nextRunAtMs, manager.listTasks().first { it.id == task.id }.nextRunAtMs)
        assertFalse(manager.triggerDueTask(task.id))
        assertTrue(manager.listDueEnabledTasks().isEmpty())
        manager.rescheduleAll()
        assertEquals(claimed.id, activeWork(task.id).id)
    }

    @Test
    fun `second due trigger and reconciliation keep a queued run and unrelated work`() = runBlocking {
        val task = createHourlyTask()
        val other = manager.createTask("Daily", "Daily prompt", "0 0 * * *", "UTC", enabled = true)
        createdIds += other.id
        val otherWork = activeWork(other.id)
        nowMs = task.nextRunAtMs!!

        assertTrue(manager.triggerDueTask(task.id))
        val claimed = activeWork(task.id)
        assertFalse(manager.triggerDueTask(task.id))
        manager.rescheduleAll()

        assertEquals(claimed.id, activeWork(task.id).id)
        assertEquals(otherWork.id, activeWork(other.id).id)
    }

    @Test
    fun `due alarm and heartbeat preserve an accepted manual run`() = runBlocking {
        val task = createHourlyTask()
        nowMs = task.nextRunAtMs!!
        assertTrue(manager.runTaskNow(task.id))
        val manual = activeWork(task.id)
        assertTrue(manager.listDueEnabledTasks().isEmpty())
        assertFalse(manager.triggerDueTask(task.id))
        manager.rescheduleAll()
        assertEquals(manual.id, activeWork(task.id).id)
    }

    @Test
    fun `paused manual run hands off without cancelling its worker`() = runBlocking {
        val task = manager.createTask("Paused", "Manual prompt", "0 * * * *", "UTC", enabled = false)
        createdIds += task.id
        assertTrue(manager.runTaskNow(task.id))
        val manual = activeWork(task.id)
        withContext(Dispatchers.IO) {
            (workManager as WorkManagerImpl).workDatabase.workSpecDao()
                .setState(WorkInfo.State.RUNNING, manual.id.toString())
        }
        assertNotNull(manager.prepareTriggeredRun(task.id, manual.id, manual = true))
        assertTrue(manager.markRunCompleted(task.id, manual.id))
        manager.scheduleNextRun(task.id, manual.id)
        assertEquals(WorkInfo.State.RUNNING, activeWork(task.id).state)
        assertNull(alarmOps.scheduled[task.id])
    }

    private suspend fun createHourlyTask(): AgentCronTask =
        manager.createTask("Hourly", "Hourly prompt", "0 * * * *", "UTC", enabled = true)
            .also { createdIds += it.id }

    @Test
    fun `proactive task user-facing strings contain no stale Codex or raw Cron engineering copy`() {
        val moduleRoot = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
            .firstOrNull { File(it, "src/main/res/values-zh/strings.xml").exists() }
            ?: File("app")
        val zhStrings = File(moduleRoot, "src/main/res/values-zh/strings.xml").readText()
        val enStrings = File(moduleRoot, "src/main/res/values/strings.xml").readText()
        val zhProactive = File(moduleRoot, "src/main/res/values-zh/strings_proactive_ui.xml").readText()
        val enProactive = File(moduleRoot, "src/main/res/values/strings_proactive_ui.xml").readText()

        fun extract(xml: String, key: String): String {
            val regex = Regex("""<string name="$key">(.*?)</string>""")
            return regex.find(xml)?.groupValues?.get(1)
                ?: error("Missing string key '$key'")
        }

        val zhChecks = listOf(
            extract(zhStrings, "setting_page_cron_tasks"),
            extract(zhStrings, "setting_cron_tasks_page_title"),
            extract(zhStrings, "setting_cron_tasks_scope_desc"),
            extract(zhStrings, "setting_cron_tasks_empty_desc"),
            extract(zhStrings, "cron_notification_completed_title"),
            extract(zhProactive, "proactive_center_title"),
        )
        zhChecks.forEach { text ->
            assertFalse("Stale Codex wording found in: $text", text.contains("Codex", ignoreCase = true))
            assertFalse("Stale Cron wording found in: $text", text.contains("Cron", ignoreCase = true))
        }

        val enChecks = listOf(
            extract(enStrings, "setting_page_cron_tasks"),
            extract(enStrings, "setting_cron_tasks_page_title"),
            extract(enStrings, "setting_cron_tasks_scope_desc"),
            extract(enStrings, "setting_cron_tasks_empty_desc"),
            extract(enStrings, "cron_notification_completed_title"),
            extract(enProactive, "proactive_center_title"),
        )
        enChecks.forEach { text ->
            assertFalse("Stale Codex wording found in: $text", text.contains("Codex", ignoreCase = true))
            assertFalse("Stale Cron wording found in: $text", text.contains("Cron", ignoreCase = true))
        }
    }

    private fun activeWork(taskId: String): WorkInfo {
        return workManager.getWorkInfosForUniqueWork("amberagent_cron_$taskId").get()
            .single { it.state in ACTIVE_STATES }
    }

    private companion object {
        val ACTIVE_STATES = setOf(
            WorkInfo.State.ENQUEUED,
            WorkInfo.State.RUNNING,
            WorkInfo.State.BLOCKED,
        )
    }
}
