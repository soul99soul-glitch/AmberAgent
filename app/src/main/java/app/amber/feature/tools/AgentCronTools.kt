package app.amber.feature.tools

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.feature.cron.AgentCronManager
import app.amber.feature.cron.AgentCronTask
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class AgentCronTools(
    private val manager: AgentCronManager,
) {
    fun getTools(): List<Tool> = listOf(
        listTool,
        createTool,
        updateTool,
        deleteTool,
        runNowTool,
    )

    private val listTool = Tool(
        name = "cron_task_list",
        description = "List all fixed-schedule proactive cron tasks on this Android device, including next/last run times and last_result_summary. Use cron_task_* for fixed-time schedules (e.g. every day at 08:30); use proactive_checkin_* for interval-based automatic check-in / L1 self-driven heartbeat.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = {
            textJson {
                put("status", "ok")
                put("tasks", buildJsonArray {
                    manager.listTasksSnapshot().forEach { task -> add(task.toJson()) }
                })
            }
        }
    )

    private val createTool = Tool(
        name = "cron_task_create",
        description = "Create a fixed-schedule proactive task on this Android device. When due, AmberAgent runs the prompt in the task's dedicated conversation. Supports 5-field cron expressions like '0 9 * * *', '*/30 * * * *', and '30 8 * * 1-5'. Use proactive_checkin_configure instead for interval-based automatic check-in / L1 self-driven heartbeat.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("title", stringProp("Short task name shown in Settings."))
                    put("prompt", stringProp("User instruction AmberAgent should run when the schedule fires."))
                    put("cron_expression", stringProp("Five-field cron expression: minute hour day-of-month month day-of-week."))
                    put("timezone", stringProp("IANA timezone id. Defaults to this device timezone."))
                    put("enabled", booleanProp("Whether to schedule immediately. Defaults to true."))
                },
                required = listOf("prompt", "cron_expression")
            )
        },
        execute = { input ->
            val task = manager.createTask(
                title = input.string("title").orEmpty(),
                prompt = input.requiredString("prompt"),
                cronExpression = input.requiredString("cron_expression"),
                timezoneId = input.string("timezone"),
                enabled = input.boolean("enabled") ?: true,
            )
            textJson {
                put("status", "created")
                put("task", task.toJson())
            }
        }
    )

    private val updateTool = Tool(
        name = "cron_task_update",
        description = "Update an existing fixed-schedule proactive cron task (title, prompt, cron_expression, timezone, or enabled). Omitted fields are preserved. Use proactive_checkin_configure instead to change interval-based automatic check-in settings.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task_id", stringProp("Cron task id from cron_task_list."))
                    put("title", stringProp("New task title."))
                    put("prompt", stringProp("New prompt to send when the task runs."))
                    put("cron_expression", stringProp("New five-field cron expression."))
                    put("timezone", stringProp("New IANA timezone id."))
                    put("enabled", booleanProp("Enable or pause the task."))
                },
                required = listOf("task_id")
            )
        },
        execute = { input ->
            val task = manager.updateTask(
                id = input.requiredString("task_id"),
                title = input.string("title"),
                prompt = input.string("prompt"),
                cronExpression = input.string("cron_expression"),
                timezoneId = input.string("timezone"),
                enabled = input.boolean("enabled"),
            )
            textJson {
                put("status", "updated")
                put("task", task.toJson())
            }
        }
    )

    private val deleteTool = Tool(
        name = "cron_task_delete",
        description = "Delete a fixed-schedule proactive cron task and cancel its scheduled work on this Android device.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task_id", stringProp("Cron task id from cron_task_list."))
                },
                required = listOf("task_id")
            )
        },
        execute = { input ->
            val taskId = input.requiredString("task_id")
            val removed = manager.deleteTask(taskId)
            textJson {
                put("status", if (removed) "deleted" else "not_found")
                put("task_id", taskId)
            }
        }
    )

    private val runNowTool = Tool(
        name = "cron_task_run_now",
        description = "Immediately trigger one run of an existing fixed-schedule proactive cron task in the background without waiting for its next scheduled time. Use proactive_checkin_run_now instead to trigger an automatic check-in / L1 self-driven heartbeat.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task_id", stringProp("Cron task id from cron_task_list."))
                },
                required = listOf("task_id")
            )
        },
        execute = { input ->
            val taskId = input.requiredString("task_id")
            val triggered = manager.runTaskNow(taskId)
            if (!triggered) {
                textJson {
                    put("status", "not_found")
                    put("task_id", taskId)
                }
            } else {
                val task = manager.listTasks().firstOrNull { it.id == taskId }
                    ?: manager.listTasksSnapshot().firstOrNull { it.id == taskId }
                textJson {
                    put("status", "triggered")
                    put("task_id", taskId)
                    task?.let { put("task", it.toJson()) }
                }
            }
        }
    )

    private fun AgentCronTask.toJson() = buildJsonObject {
        val zone = resolveTaskZone(timezoneId)
        put("id", id)
        put("title", title)
        put("prompt", prompt.take(2_000))
        put("cron_expression", cronExpression)
        put("timezone", timezoneId)
        put("conversation_id", conversationId)
        put("enabled", enabled)
        nextRunAtMs?.let {
            put("next_run_at_ms", it)
            put("next_run_local", formatLocalTime(it, zone))
        }
        lastRunAtMs?.let {
            put("last_run_at_ms", it)
            put("last_run_local", formatLocalTime(it, zone))
        }
        put("last_status", lastStatus.name.lowercase())
        lastResultSummary?.takeIf { it.isNotBlank() }?.let { put("last_result_summary", it) }
        lastError?.let { put("last_error", it) }
        put("run_count", runCount)
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
    }

    private fun resolveTaskZone(timezoneId: String): ZoneId =
        runCatching { ZoneId.of(timezoneId) }.getOrDefault(ZoneId.systemDefault())

    private fun formatLocalTime(epochMs: Long, zoneId: ZoneId): String =
        LOCAL_TIME_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(zoneId))

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun booleanProp(description: String) = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    private companion object {
        val LOCAL_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    }
}
