package app.amber.feature.cron

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.generative.CronUiContract
import app.amber.core.ai.generative.GenUiAndroidRuntime
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenUiSurfaceSnapshot
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

internal const val CRON_RUN_KEY = "cron_worker_id"
internal const val CRON_CARD_KEY = "amber.cron.card"

/** The kernel is dispatched on a different coroutine. Keep the frozen layout out of persisted prompts. */
internal class CronUiRun(val task: AgentCronTask, val workerId: String) {
    val projectionKey = "cron:${task.id}:$workerId"
    val template = task.uiTemplate
    val enabled = !task.uiTemplateDisabled && template?.let { layout ->
        runCatching { CronUiContract.template(layout) }.isSuccess
    } != false

    suspend fun <T> duringRun(block: suspend () -> T): T {
        check(active.putIfAbsent(workerId, this) == null)
        return try { block() } finally { active.remove(workerId, this) }
    }

    private fun declaration(tool: Tool): Tool {
        val props = buildJsonObject {
            if (template == null) put("nodes", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "object") })
                put("maxItems", 64)
            })
            put("data", buildJsonObject { put("type", "object") })
            put("fallback", buildJsonObject { put("type", "string") })
        }
        val guidance = if (template == null) {
            "Design a reusable flat nodes array with root id, children ids, Stack/Grid/Card/Text/Metric/Timeline/Callout/BadgeRow. " +
                "Put ALL run values (including headings) in data via Text with bind=/data/key. " +
                "Only short fixed section names in title/label, no subtitle or static text. Timeline items: title,start_at,end_at."
        } else {
            "Supply only data and fallback. Fields: ${template["fields"]}"
        }
        return tool.copy(
            description = "Optional final scheduled report. $guidance",
            parameters = { InputSchema.Obj(props, required = props.keys.toList(), additionalProperties = false) },
            systemPrompt = { _, _ ->
                "When a card helps, finish with render_native_ui alone after gathering facts. " +
                    "Include complete Markdown in fallback without the task title. For silent runs use the original sentinel alone. " +
                    "Otherwise reply in Markdown. Never edit the schedule to deliver a report."
            },
        )
    }

    fun firstEdit(surface: GenUiSurfaceSnapshot): CronUiEdit? {
        if (!enabled || task.nextRunAtMs == null || template != null) return null
        val layout = buildJsonObject { put("nodes", CronUiContract.fromSurface(surface)) }
        val reusable = runCatching { CronUiContract.template(layout, JsonObject(surface.data)) }.getOrNull() ?: return null
        return CronUiEdit.first(reusable, task.uiTemplateRevision)
    }

    companion object {
        private val active = ConcurrentHashMap<String, CronUiRun>()

        fun toolsForReport(tools: List<Tool>, taskId: JsonElement?, run: CronUiRun?): List<Tool> =
            tools.mapNotNull { tool ->
                when (tool.name) {
                    GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME -> run?.declaration(tool)
                    GenUiNativeContract.RENDER_LIVE_WIDGET_TOOL_NAME -> null
                    // A background fill must not fetch or replace its own layout using the editing tools.
                    "cron_task_get", "cron_task_update" -> tool.copy(execute = { input ->
                        val args = input.jsonObject
                        if (args["task_id"] == taskId &&
                            (tool.name == "cron_task_get" || args.keys.any { it in CronUiEdit.keys })
                        ) {
                            listOf(UIMessagePart.Text("""{"status":"error","error":"Use render_native_ui to fill this schedule."}"""))
                        } else tool.execute(input)
                    })
                    else -> tool
                }
            }

        fun find(metadata: JsonObject?, conversationId: String?): CronUiRun? {
            val id = (metadata?.get(CRON_RUN_KEY) as? JsonPrimitive)?.content ?: return null
            return active[id]?.takeIf {
                it.task.conversationId == conversationId && metadata["cron_task_id"] == JsonPrimitive(it.task.id)
            }
        }
    }
}

internal fun UIMessage.cronAssignment(): JsonObject? =
    parts.firstNotNullOfOrNull { part -> part.metadata?.takeIf { "cron_task_id" in it } }

internal fun UIMessagePart.Tool.cronFallback(): String? {
    if (toolName != GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME) return null
    return runCatching {
        val value = Json.parseToJsonElement(input).jsonObject["fallback"] as? JsonPrimitive
        val text = value?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        if (text?.contains("[WATCH_SILENT]", ignoreCase = true) == true) "[WATCH_SILENT]" else text
    }.getOrNull()
}

internal fun UIMessage.cronSurface(): GenUiSurfaceSnapshot? {
    val tool = getTools().singleOrNull {
        it.isExecuted && it.toolName == GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME &&
            GenUiAndroidRuntime.toolSurfaceJson(it) != null
    } ?: return null
    val raw = GenUiAndroidRuntime.toolSurfaceJson(tool) ?: return null
    return CronUiContract.decode(raw)?.takeIf { it.sourceMessageId == id.toString() && it.sourceToolCallId == tool.toolCallId }
}
