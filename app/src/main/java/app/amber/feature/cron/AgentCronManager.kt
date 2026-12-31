package app.amber.feature.cron

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.amber.feature.reminder.ReminderScheduler
import app.amber.feature.subagent.SubAgentPixelSpriteCatalog
import app.amber.feature.task.AgentTaskSnapshot
import app.amber.feature.task.AgentTaskStatus
import app.amber.feature.task.AgentTaskStore
import app.amber.feature.task.toQueueState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private val Context.agentCronDataStore by preferencesDataStore(name = "agent_cron_tasks")

class AgentCronManager(
    private val context: Context,
    private val json: Json,
    private val agentTaskStore: AgentTaskStore,
    private val alarmOperations: CronAlarmOperations = AndroidCronAlarmOperations(context),
    private val exactAlarmAllowed: () -> Boolean = { ReminderScheduler.exactAlarmAllowed(context) },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val workManager = WorkManager.getInstance(context)
    private val mutationMutex = Mutex()
    private val executionMutexes = ConcurrentHashMap<String, Mutex>()

    val tasksFlow: Flow<List<AgentCronTask>> = context.agentCronDataStore.data
        .map { preferences ->
            decode(preferences[TASKS_KEY]).ifEmpty { decodeFromBackingFile() }
        }
        .distinctUntilChanged()

    suspend fun listTasks(): List<AgentCronTask> = tasksFlow.first()

    // WorkManager REPLACE cancels without awaiting the previous owner's cleanup.
    internal suspend fun <T> withTaskExecution(taskId: String, block: suspend () -> T): T =
        executionMutexes.computeIfAbsent(taskId) { Mutex() }.withLock { block() }

    suspend fun listTasksSnapshot(): List<AgentCronTask> = withContext(Dispatchers.IO) {
        val fileTasks = decodeFromBackingFile()
        if (fileTasks.isNotEmpty()) {
            fileTasks
        } else {
            tasksFlow.first()
        }
    }

    /**
     * Returns enabled local tasks whose next scheduled time is due at or before [nowMs]
     * and which are not already actively executing.
     */
    suspend fun listDueEnabledTasks(nowMs: Long = nowProvider()): List<AgentCronTask> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            listTasks().filter { task ->
                task.enabled &&
                    task.nextRunAtMs != null &&
                    task.nextRunAtMs <= nowMs &&
                    activeWork(task.id).none { it.ownsOccurrence() }
            }
        }
    }

    suspend fun createTask(
        title: String,
        prompt: String,
        cronExpression: String,
        timezoneId: String?,
        enabled: Boolean,
        targetBotId: String? = null,
        pixelHelperName: String? = null,
        uiEdit: CronUiEdit? = null,
    ): AgentCronTask = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val safePrompt = prompt.trim()
            require(safePrompt.isNotBlank()) { "Task prompt cannot be blank" }
            val safeTitle = title.trim().ifBlank { safePrompt.take(32) }
            val zone = resolveZone(timezoneId)
            val expression = CronExpression.parse(cronExpression)
            val now = nowProvider()
            val nextRunAt = if (enabled) expression.nextRunAfter(now, zone) else null
            if (enabled) {
                requireNotNull(nextRunAt) { "Schedule expression has no run time in the next 366 days" }
            }
            val cleanTargetBotId = targetBotId?.trim()?.takeIf { it.isNotEmpty() }
            val existingTasks = listTasks()
            val activeHelpers = existingTasks
                .filter { it.enabled }
                .mapNotNull { it.pixelHelperName?.trim()?.takeIf(String::isNotEmpty) }
                .toSet()
            val resolvedHelper = pixelHelperName?.trim()?.takeIf { it.isNotEmpty() }
                ?: SubAgentPixelSpriteCatalog.pickRandomNickname(excluding = activeHelpers)
            val task = AgentCronTask(
                id = Uuid.random().toString(),
                title = safeTitle.take(80),
                prompt = safePrompt,
                cronExpression = expression.raw,
                timezoneId = zone.id,
                conversationId = Uuid.random().toString(),
                enabled = enabled,
                createdAtMs = now,
                updatedAtMs = now,
                nextRunAtMs = nextRunAt,
                targetBotId = cleanTargetBotId,
                pixelHelperName = resolvedHelper,
            ).let { uiEdit?.applyTo(it) ?: it }
            replaceTasks { tasks -> tasks + task }
            schedule(task)
            agentTaskStore.register(task.toAgentTaskSnapshot())
            task
        }
    }

    /**
     * Asynchronously binds a durable DQ pixel helper name onto a legacy cron task
     * whose [AgentCronTask.pixelHelperName] is still null. Always executes on IO.
     */
    suspend fun ensurePixelHelperAssigned(taskId: String): String? = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            var assigned: String? = null
            replaceTasks { tasks ->
                val target = tasks.firstOrNull { it.id == taskId } ?: return@replaceTasks tasks
                val existing = target.pixelHelperName?.trim()?.takeIf { it.isNotEmpty() }
                if (existing != null) {
                    assigned = existing
                    return@replaceTasks tasks
                }
                val used = tasks.mapNotNull { it.pixelHelperName?.trim()?.takeIf(String::isNotEmpty) }.toSet()
                val chosen = SubAgentPixelSpriteCatalog.pickRandomNickname(excluding = used)
                assigned = chosen
                tasks.map { if (it.id == taskId) it.copy(pixelHelperName = chosen) else it }
            }
            assigned
        }
    }

    // A style edit never enters schedule(), even while this task owns a running Worker.
    private suspend fun updateStyleLocked(id: String, edit: CronUiEdit): AgentCronTask {
        var updated: AgentCronTask? = null
        replaceTasks { tasks ->
            tasks.map { task ->
                if (task.id != id) task else edit.applyTo(task).also { updated = it }
            }
        }
        return requireNotNull(updated) { "Scheduled task not found: $id" }
    }

    suspend fun updateTask(
        id: String,
        title: String? = null,
        prompt: String? = null,
        cronExpression: String? = null,
        timezoneId: String? = null,
        enabled: Boolean? = null,
        targetBotId: String? = null,
        clearTargetBot: Boolean = false,
        uiEdit: CronUiEdit? = null,
    ): AgentCronTask = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (uiEdit != null && title == null && prompt == null && cronExpression == null &&
                timezoneId == null && enabled == null && targetBotId == null && !clearTargetBot
            ) return@withLock updateStyleLocked(id, uiEdit)
            var updated: AgentCronTask? = null
            replaceTasks { tasks ->
                tasks.map { task ->
                    if (task.id != id) return@map task
                    val nextTitle = title?.trim()?.takeIf { it.isNotBlank() }?.take(80) ?: task.title
                    val nextPrompt = prompt?.trim()?.takeIf { it.isNotBlank() } ?: task.prompt
                    val nextCron = cronExpression?.trim()?.takeIf { it.isNotBlank() } ?: task.cronExpression
                    val nextZone = resolveZone(timezoneId ?: task.timezoneId)
                    val nextEnabled = enabled ?: task.enabled
                    val nextTargetBotId = when {
                        clearTargetBot -> null
                        targetBotId != null -> targetBotId.trim().takeIf { it.isNotEmpty() }
                        else -> task.targetBotId
                    }
                    val expression = CronExpression.parse(nextCron)
                    val now = nowProvider()
                    val nextRunAt = if (nextEnabled) expression.nextRunAfter(now, nextZone) else null
                    if (nextEnabled) {
                        requireNotNull(nextRunAt) { "Schedule expression has no run time in the next 366 days" }
                    }
                    task.withTargetBot(nextTargetBotId).copy(
                        lostTargetBot = task.lostTargetBot && !clearTargetBot && targetBotId == null,
                        title = nextTitle,
                        prompt = nextPrompt,
                        cronExpression = expression.raw,
                        timezoneId = nextZone.id,
                        enabled = nextEnabled,
                        updatedAtMs = now,
                        nextRunAtMs = nextRunAt,
                        lastError = null,
                        lastStatus = AgentCronTaskStatus.Idle,
                    ).let { uiEdit?.applyTo(it) ?: it }.also { updated = it }
                }
            }
            val task = requireNotNull(updated) { "Scheduled task not found: $id" }
            schedule(task)
            agentTaskStore.upsert(task.toAgentTaskSnapshot())
            task
        }
    }

    suspend fun deleteTask(id: String): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            var removed = false
            replaceTasks { tasks ->
                removed = tasks.any { it.id == id }
                tasks.filterNot { it.id == id }
            }
            alarmOperations.cancel(id)
            workManager.cancelUniqueWork(workName(id)).result.get()
            if (removed) agentTaskStore.remove(id)
            removed
        }
    }

    suspend fun runTaskNow(id: String): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val task = listTasks().firstOrNull { it.id == id } ?: return@withLock false
            val request = OneTimeWorkRequestBuilder<AgentCronWorker>()
                .setInputData(
                    workDataOf(
                        AgentCronWorker.KEY_TASK_ID to task.id,
                        AgentCronWorker.KEY_MANUAL_RUN to true,
                    )
                )
                .addTag(WORK_TAG)
                .addTag(MANUAL_WORK_TAG)
                .build()
            workManager.enqueueUniqueWork(workName(task.id), ExistingWorkPolicy.REPLACE, request).result.get()
            agentTaskStore.upsert(task.toAgentTaskSnapshot(status = AgentTaskStatus.QUEUED))
            true
        }
    }

    /**
     * Triggers an enabled task immediately when woken by an exact alarm or by the
     * local L1 heartbeat gate, deduplicating against already-running or manual runs.
     */
    suspend fun triggerDueTask(id: String): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val task = listTasks().firstOrNull { it.id == id } ?: return@withLock false
            if (!task.enabled) return@withLock false
            val now = nowProvider()
            val nextRunAt = task.nextRunAtMs ?: return@withLock false
            if (activeWork(id).any { it.ownsOccurrence() }) return@withLock false
            if (nextRunAt > now) {
                schedule(task, ExistingWorkPolicy.KEEP)
                return@withLock false
            }
            enqueueDueTask(task)
            true
        }
    }

    private suspend fun enqueueDueTask(task: AgentCronTask) {
        val request = OneTimeWorkRequestBuilder<AgentCronWorker>()
            .setInputData(workDataOf(AgentCronWorker.KEY_TASK_ID to task.id))
            .addTag(WORK_TAG)
            .addTag(DUE_DISPATCH_WORK_TAG)
            .build()
        workManager.enqueueUniqueWork(workName(task.id), ExistingWorkPolicy.REPLACE, request).result.get()
        agentTaskStore.upsert(task.toAgentTaskSnapshot(status = AgentTaskStatus.QUEUED))
    }

    suspend fun prepareTriggeredRun(
        id: String,
        workerId: UUID,
        manual: Boolean = false,
        botExists: (String) -> Boolean = { true },
    ): AgentCronTask? = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (!isCurrentWorker(id, workerId)) return@withLock null
            var prepared: AgentCronTask? = null
            replaceTasks { tasks ->
                tasks.map { task ->
                    if (task.id != id || (!manual && !task.enabled)) return@map task
                    val now = nowProvider()
                    val nextRunAt = if (task.enabled) {
                        runCatching {
                            CronExpression.parse(task.cronExpression).nextRunAfter(now, resolveZone(task.timezoneId))
                        }.getOrNull()
                    } else {
                        null
                    }
                    val liveBot = task.targetBotId?.takeIf(botExists)
                    task.withTargetBot(liveBot).copy(
                        lostTargetBot = task.lostTargetBot || (task.targetBotId != null && liveBot == null),
                        lastRunAtMs = now,
                        nextRunAtMs = nextRunAt,
                        lastStatus = AgentCronTaskStatus.Queued,
                        lastResultSummary = null,
                        lastError = null,
                        runCount = task.runCount + 1,
                        updatedAtMs = now,
                    ).also { prepared = it }
                }
            }
            // The next occurrence is enqueued by the worker on its way out (see
            // AgentCronWorker). Scheduling here — while the triggered run is already
            // executing under the same unique work name — would REPLACE-cancel it.
            prepared?.let { agentTaskStore.upsert(it.toAgentTaskSnapshot(status = AgentTaskStatus.QUEUED)) }
            prepared
        }
    }

    suspend fun scheduleNextRun(id: String, workerId: UUID) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (!isCurrentWorker(id, workerId)) return@withLock
            val now = nowProvider()
            var refreshed: AgentCronTask? = null
            replaceTasks { tasks ->
                tasks.map { task ->
                    if (task.id != id) return@map task
                    if (!task.enabled) {
                        refreshed = task.copy(nextRunAtMs = null)
                        return@map refreshed!!
                    }
                    val existingNext = task.nextRunAtMs
                    val guaranteedFutureNext = if (existingNext != null && existingNext > now) {
                        existingNext
                    } else {
                        runCatching {
                            CronExpression.parse(task.cronExpression).nextRunAfter(now, resolveZone(task.timezoneId))
                        }.getOrNull()
                    }
                    task.copy(
                        nextRunAtMs = guaranteedFutureNext,
                        updatedAtMs = now,
                    ).also { refreshed = it }
                }
            }
            refreshed?.let { task ->
                if (task.nextRunAtMs == null) {
                    // A paused task can still be running manually. Let its worker finish.
                    alarmOperations.cancel(task.id)
                } else {
                    schedule(task, ExistingWorkPolicy.APPEND_OR_REPLACE)
                }
            }
        }
    }

    suspend fun markRunStarted(id: String, workerId: UUID): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (!isCurrentWorker(id, workerId)) return@withLock false
            replaceTasks { tasks ->
                tasks.map { task ->
                    if (task.id == id) {
                        task.copy(
                            lastStatus = AgentCronTaskStatus.Running,
                            lastError = null,
                            updatedAtMs = nowProvider(),
                        )
                    } else {
                        task
                    }
                }
            }
            agentTaskStore.update(
                id,
                status = AgentTaskStatus.RUNNING,
                clearError = true,
                clearLastErrorCode = true,
            )
            true
        }
    }

    internal suspend fun ownsRun(id: String, workerId: UUID): Boolean =
        mutationMutex.withLock { isCurrentWorker(id, workerId) }

    suspend fun markRunCompleted(
        id: String,
        workerId: UUID,
        resultSummary: String? = null,
        firstTemplate: CronUiEdit? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (!isCurrentWorker(id, workerId)) return@withLock false
            val cleanSummary = resultSummary?.trim()?.take(240)?.takeIf { it.isNotBlank() }
            replaceTasks { tasks ->
                tasks.map { task ->
                    if (task.id == id) {
                        val styled = if (task.uiTemplate == null && !task.uiTemplateDisabled && firstTemplate != null) {
                            firstTemplate.applyIfCurrent(task)
                        } else task
                        styled.copy(
                            lastStatus = AgentCronTaskStatus.Succeeded,
                            lastError = null,
                            lastResultSummary = cleanSummary,
                            updatedAtMs = nowProvider(),
                        )
                    } else {
                        task
                    }
                }
            }
            agentTaskStore.update(
                id,
                status = AgentTaskStatus.COMPLETED,
                summary = cleanSummary ?: "Scheduled task completed.",
                clearError = true,
                clearLastErrorCode = true,
            )
            true
        }
    }

    suspend fun markRunFailed(id: String, workerId: UUID, message: String): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (!isCurrentWorker(id, workerId)) return@withLock false
            val trimmed = message.take(500)
            replaceTasks { tasks ->
                tasks.map { task ->
                    if (task.id == id) {
                        task.copy(
                            lastStatus = AgentCronTaskStatus.Failed,
                            lastError = trimmed,
                            updatedAtMs = nowProvider(),
                        )
                    } else {
                        task
                    }
                }
            }
            agentTaskStore.update(
                id,
                status = AgentTaskStatus.FAILED,
                error = trimmed,
                clearError = true,
                clearLastErrorCode = true,
            )
            true
        }
    }

    suspend fun rescheduleAll() = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val now = nowProvider()
            for (task in listTasks()) {
                val active = activeWork(task.id)
                if (!task.enabled) {
                    alarmOperations.cancel(task.id)
                    if (active.none { MANUAL_WORK_TAG in it.tags }) {
                        workManager.cancelUniqueWork(workName(task.id)).result.get()
                        agentTaskStore.upsert(task.toAgentTaskSnapshot())
                    }
                    continue
                }
                if (active.any { it.ownsOccurrence() }) continue

                val next = task.nextRunAtMs
                if (next != null && next <= now && active.isNotEmpty()) {
                    // A delayed request survived the cold start. Deliver this occurrence once.
                    enqueueDueTask(task)
                    continue
                }
                val refreshed = if (next != null && next > now) task else {
                    val future = runCatching {
                        CronExpression.parse(task.cronExpression).nextRunAfter(now, resolveZone(task.timezoneId))
                    }.getOrNull()
                    task.copy(nextRunAtMs = future, updatedAtMs = now).also { updated ->
                        replaceTasks { tasks -> tasks.map { if (it.id == updated.id) updated else it } }
                    }
                }
                schedule(refreshed, ExistingWorkPolicy.KEEP)
            }
        }
    }

    private suspend fun replaceTasks(transform: (List<AgentCronTask>) -> List<AgentCronTask>) {
        context.agentCronDataStore.edit { preferences ->
            val current = decode(preferences[TASKS_KEY]).ifEmpty { decodeFromBackingFile() }
            val next = transform(current).sortedBy { it.nextRunAtMs ?: Long.MAX_VALUE }
            preferences[TASKS_KEY] = json.encodeToString(AgentCronTaskStore.serializer(), AgentCronTaskStore(next))
        }
    }

    private fun schedule(
        task: AgentCronTask,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
    ) {
        if (!task.enabled || task.nextRunAtMs == null) {
            alarmOperations.cancel(task.id)
            workManager.cancelUniqueWork(workName(task.id)).result.get()
            return
        }
        val delayMs = (task.nextRunAtMs - nowProvider()).coerceAtLeast(0L)
        val request = OneTimeWorkRequestBuilder<AgentCronWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(AgentCronWorker.KEY_TASK_ID to task.id))
            .addTag(WORK_TAG)
            .build()
        workManager.enqueueUniqueWork(workName(task.id), policy, request).result.get()

        if (exactAlarmAllowed()) {
            alarmOperations.scheduleExact(task.id, task.nextRunAtMs)
        } else {
            alarmOperations.cancel(task.id)
        }
    }

    // A blocked successor means this worker already handed off its outcome.
    // WorkManager may restart the parent after process death before recording success.
    private suspend fun isCurrentWorker(taskId: String, workerId: UUID): Boolean =
        activeWork(taskId).singleOrNull()?.let { it.id == workerId && it.state == WorkInfo.State.RUNNING } == true

    private suspend fun activeWork(taskId: String): List<WorkInfo> =
        workManager.getWorkInfosForUniqueWorkFlow(workName(taskId)).first().filterNot { it.state.isFinished }

    private fun WorkInfo.ownsOccurrence(): Boolean =
        state == WorkInfo.State.RUNNING || MANUAL_WORK_TAG in tags || DUE_DISPATCH_WORK_TAG in tags

    private fun decode(raw: String?): List<AgentCronTask> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(AgentCronTaskStore.serializer(), raw).tasks
        }.recoverCatching {
            decodeLenient(raw)
        }.getOrDefault(emptyList())
    }

    private fun decodeLenient(raw: String): List<AgentCronTask> {
        val root = json.parseToJsonElement(raw).jsonObject
        val tasks = root["tasks"]?.jsonArray.orEmpty()
        return tasks.mapNotNull { element ->
            val obj = element.jsonObject
            AgentCronTask(
                id = obj.string("id") ?: return@mapNotNull null,
                title = obj.string("title") ?: "",
                prompt = obj.string("prompt") ?: "",
                cronExpression = obj.string("cronExpression") ?: return@mapNotNull null,
                timezoneId = obj.string("timezoneId") ?: ZoneId.systemDefault().id,
                conversationId = obj.string("conversationId") ?: Uuid.random().toString(),
                enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: false,
                createdAtMs = obj["createdAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                updatedAtMs = obj["updatedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                nextRunAtMs = obj["nextRunAtMs"]?.jsonPrimitive?.longOrNull,
                lastRunAtMs = obj["lastRunAtMs"]?.jsonPrimitive?.longOrNull,
                lastStatus = obj.string("lastStatus")?.let { rawStatus ->
                    AgentCronTaskStatus.entries.firstOrNull { it.name.equals(rawStatus, ignoreCase = true) }
                } ?: AgentCronTaskStatus.Idle,
                lastError = obj.string("lastError"),
                lastResultSummary = obj.string("lastResultSummary"),
                runCount = obj["runCount"]?.jsonPrimitive?.intOrNull ?: 0,
                targetBotId = obj.string("targetBotId")?.takeIf { it.isNotBlank() },
                pixelHelperName = obj.string("pixelHelperName"),
                uiTemplate = obj["uiTemplate"] as? JsonObject,
                uiTemplateRevision = (obj["uiTemplateRevision"] as? JsonPrimitive)?.intOrNull ?: 0,
                uiTemplateDisabled = (obj["uiTemplateDisabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
                lostTargetBot = obj["lostTargetBot"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }
    }

    private fun kotlinx.serialization.json.JsonObject.string(key: String): String? {
        return this[key]?.jsonPrimitive?.contentOrNull
    }

    private fun decodeFromBackingFile(): List<AgentCronTask> {
        val file = context.filesDir.resolve("datastore/agent_cron_tasks.preferences_pb")
        if (!file.exists()) return emptyList()
        val text = runCatching { file.readBytes().toString(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        val start = text.indexOf("{\"tasks\":[")
        if (start < 0) return emptyList()
        val jsonText = extractJsonObject(text, start) ?: return emptyList()
        return runCatching { decodeLenient(jsonText) }.getOrDefault(emptyList())
    }

    private fun extractJsonObject(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaping = false
        for (index in start until text.length) {
            val char = text[index]
            if (escaping) {
                escaping = false
                continue
            }
            when {
                char == '\\' && inString -> escaping = true
                char == '"' -> inString = !inString
                !inString && char == '{' -> depth++
                !inString && char == '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, index + 1)
                }
            }
        }
        return null
    }

    private fun resolveZone(timezoneId: String?): ZoneId =
        runCatching { ZoneId.of(timezoneId?.takeIf { it.isNotBlank() } ?: ZoneId.systemDefault().id) }
            .getOrDefault(ZoneId.systemDefault())

    private fun workName(id: String) = "amberagent_cron_$id"

    // The run transcript includes the assigned bot's borrowed conversation and past answers.
    private fun AgentCronTask.withTargetBot(botId: String?): AgentCronTask =
        if (botId == targetBotId) this else copy(targetBotId = botId, conversationId = Uuid.random().toString())

    private fun AgentCronTask.toAgentTaskSnapshot(status: AgentTaskStatus? = null) = AgentTaskSnapshot(
        taskId = id,
        type = "cron",
        title = title,
        sourceConversationId = conversationId,
        status = status ?: when {
            !enabled -> AgentTaskStatus.CANCELLED
            lastStatus == AgentCronTaskStatus.Failed -> AgentTaskStatus.FAILED
            lastStatus == AgentCronTaskStatus.Running -> AgentTaskStatus.RUNNING
            lastStatus == AgentCronTaskStatus.Succeeded -> AgentTaskStatus.COMPLETED
            lastStatus == AgentCronTaskStatus.Queued -> AgentTaskStatus.QUEUED
            else -> AgentTaskStatus.QUEUED
        },
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        sourceToolName = "cron_task_create",
        cancelCapability = false,
        summary = lastResultSummary?.takeIf { it.isNotBlank() }
            ?: "schedule=$cronExpression; timezone=$timezoneId; next_run_at_ms=${nextRunAtMs ?: "none"}",
        error = lastError,
    ).let { snapshot ->
        snapshot.copy(queueState = snapshot.status.toQueueState(snapshot.type))
    }

    companion object {
        private val TASKS_KEY = stringPreferencesKey("tasks_json")
        private const val WORK_TAG = "amberagent_cron"
        private const val MANUAL_WORK_TAG = "amberagent_cron_manual"
        private const val DUE_DISPATCH_WORK_TAG = "amberagent_cron_due_dispatch"
    }
}
