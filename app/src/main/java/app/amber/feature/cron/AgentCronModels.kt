package app.amber.feature.cron

import app.amber.feature.subagent.SubAgentPixelSpriteCatalog
import app.amber.core.ai.generative.CronUiContract
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

@Serializable
data class AgentCronTask(
    val id: String,
    val title: String,
    val prompt: String,
    val cronExpression: String,
    val timezoneId: String,
    val conversationId: String,
    val enabled: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val nextRunAtMs: Long? = null,
    val lastRunAtMs: Long? = null,
    val lastStatus: AgentCronTaskStatus = AgentCronTaskStatus.Idle,
    val lastError: String? = null,
    val lastResultSummary: String? = null,
    val runCount: Int = 0,
    val targetBotId: String? = null,
    /** Persistent Dragon-Quest pixel helper assigned to this scheduled proactive task. */
    val pixelHelperName: String? = null,
    /** Automatic fallback changes delivery, never the MiniApp authority of the task. */
    val lostTargetBot: Boolean = false,
    val uiTemplate: JsonObject? = null,
    val uiTemplateRevision: Int = 0,
    val uiTemplateDisabled: Boolean = false,
) {
    fun resolvedPixelHelperName(): String =
        pixelHelperName?.trim()?.takeIf { it.isNotEmpty() }
            ?: SubAgentPixelSpriteCatalog.spriteName("cron:$id")
}

class CronUiEdit private constructor(
    private val replacement: JsonObject?,
    private val disabled: Boolean?,
    private val expectedRevision: Int?,
) {
    internal fun applyIfCurrent(task: AgentCronTask): AgentCronTask =
        if (replacement != null && expectedRevision == task.uiTemplateRevision) applyTo(task) else task

    internal fun applyTo(task: AgentCronTask): AgentCronTask {
        require(expectedRevision == null || expectedRevision == task.uiTemplateRevision) { "Template revision conflict" }
        return task.copy(
            uiTemplate = if (disabled != null) task.uiTemplate else replacement,
            uiTemplateDisabled = disabled ?: false,
            uiTemplateRevision = task.uiTemplateRevision + 1,
        )
    }

    companion object {
        internal fun first(layout: JsonObject, revision: Int) = CronUiEdit(layout, null, revision)

        internal val keys = setOf("ui_template", "reset_ui_template", "ui_template_disabled")
        internal fun parse(args: JsonObject, create: Boolean = false): CronUiEdit? {
            val edits = args.keys.intersect(keys)
            if (edits.isEmpty()) {
                require("ui_template_revision" !in args) { "Revision requires a template edit" }
                return null
            }
            require(edits.size == 1) { "Replace, reset and disable are mutually exclusive" }
            val expected = args["ui_template_revision"]?.let {
                require(!create && it is JsonPrimitive && !it.isString)
                requireNotNull(it.content.toIntOrNull()?.takeIf { revision -> revision >= 0 })
            }
            val template = args["ui_template"]?.let {
                require(it is JsonObject) { "ui_template must be an object" }
                try {
                    CronUiContract.template(it)
                } catch (e: IllegalStateException) {
                    throw IllegalArgumentException("Invalid template field type", e)
                }
            }
            args["reset_ui_template"]?.let { require(!create && it == JsonPrimitive(true)) { "reset_ui_template must be true" } }
            val disabled = args["ui_template_disabled"]?.let {
                require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "Expected boolean preference" }
                it.booleanOrNull
            }
            if (create && disabled == false) return null
            return CronUiEdit(template, disabled, expected)
        }
    }
}

@Serializable
enum class AgentCronTaskStatus {
    Idle,
    Queued,
    Running,
    Succeeded,
    Failed,
}

@Serializable
data class AgentCronTaskStore(
    val tasks: List<AgentCronTask> = emptyList(),
)

/**
 * Common human-friendly schedule presets so end users can create and edit local
 * proactive tasks without hand-writing cron syntax.
 */
enum class CronSchedulePreset(
    val cronExpression: String,
) {
    DAILY_MORNING("30 8 * * *"),
    WEEKDAY_MORNING("0 9 * * 1-5"),
    HOURLY("0 * * * *"),
    DAILY_EVENING("0 21 * * *"),
    CUSTOM("");

    companion object {
        fun fromExpression(expression: String): CronSchedulePreset {
            val normalized = expression.trim().replace(Regex("\\s+"), " ")
            return entries.firstOrNull { it != CUSTOM && it.cronExpression == normalized } ?: CUSTOM
        }
    }
}

/**
 * Returns a concise human-readable description for common 5-field cron schedules,
 * falling back to the raw expression for advanced patterns.
 */
fun formatCronScheduleHumanReadable(
    expression: String,
    chinese: Boolean,
): String {
    val normalized = expression.trim().replace(Regex("\\s+"), " ")
    val parts = normalized.split(" ")
    if (parts.size != 5) return normalized
    val (min, hour, dom, month, dow) = parts

    if (hour == "*" && dom == "*" && month == "*" && dow == "*") {
        if (min == "0") return if (chinese) "每小时整点" else "Every hour"
        if (min.startsWith("*/")) {
            val step = min.removePrefix("*/").toIntOrNull()
            if (step != null && step > 0) {
                return if (chinese) "每 $step 分钟" else "Every $step minutes"
            }
        }
    }

    val minuteInt = min.toIntOrNull()
    val hourInt = hour.toIntOrNull()
    if (minuteInt != null && hourInt != null && dom == "*" && month == "*") {
        val hhmm = "%02d:%02d".format(hourInt, minuteInt)
        return when (dow) {
            "*" -> if (chinese) "每天 $hhmm" else "Daily at $hhmm"
            "1-5" -> if (chinese) "每工作日 $hhmm" else "Weekdays at $hhmm"
            "6,0", "0,6", "6-7" -> if (chinese) "每周末 $hhmm" else "Weekends at $hhmm"
            else -> normalized
        }
    }

    if (min == "0" && hour.startsWith("*/") && dom == "*" && month == "*" && dow == "*") {
        val step = hour.removePrefix("*/").toIntOrNull()
        if (step != null && step > 0) {
            return if (chinese) "每 $step 小时" else "Every $step hours"
        }
    }

    return normalized
}
