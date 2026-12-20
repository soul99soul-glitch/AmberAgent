package app.amber.feature.plugin

import app.amber.feature.cron.CronExpression
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class PluginQuietHours(val start: String = "", val end: String = "") {
    fun contains(at: Long, zone: ZoneId): Boolean {
        val time = Instant.ofEpochMilli(at).atZone(zone).toLocalTime().toString().take(5)
        return if (start > end) time >= start || time < end else time >= start && time < end
    }
}

@Serializable
data class PluginEvent(
    val id: String = "",
    val kind: String? = null,
    val event: String? = null,
    val entry: String? = null,
    val handler: String? = null,
    val input: JsonObject = JsonObject(emptyMap()),
    val enabled: Boolean = true,
    val intervalMinutes: Int? = null,
    val cron: String? = null,
    val quietHours: PluginQuietHours? = null,
    val cooldownMinutes: Int = 15,
    val timeoutMs: Int = if (event == null) 5000 else 3000,
    val missedPolicy: String = "coalesce",
    val subagent: PluginSubagentSpec? = null,
) {
    fun nextAfter(ms: Long, zone: ZoneId): Long? = when (kind) {
        "cron" -> CronExpression.parse(requireNotNull(cron)).nextRunAfter(ms, zone)
        "interval", "heartbeat" -> ms + (intervalMinutes ?: 30) * 60_000L
        else -> null
    }

    internal fun parameterIssues(path: String) = buildList {
        if (kind == "interval" && intervalMinutes == null ||
            intervalMinutes != null && (intervalMinutes < 5 || kind == "interval" && intervalMinutes > 10080)
        ) add("$path.intervalMinutes 必须 ≥ 5，interval 上限 10080")
        if (kind == "cron" || cron != null) {
            runCatching { CronExpression.parse(cron.orEmpty()) }
                .onFailure { add("$path.cron 需要合法的本地五段表达式：${it.message}") }
        }
        if (missedPolicy !in setOf("coalesce", "skip") || event != null && missedPolicy != "coalesce") {
            add("$path.missedPolicy 仅触发器支持 coalesce 或 skip")
        }
        subagent?.let { addAll(it.issues("$path.subagent")) }
        if (cooldownMinutes < 0) add("$path.cooldownMinutes 必须 ≥ 0")
        val max = if (event == null) 10000 else 5000
        if (timeoutMs !in 1..max) add("$path.timeoutMs 必须为 1..$max")
        quietHours?.let {
            if (!CLOCK.matches(it.start)) add("$path.quietHours.start 需要 HH:mm")
            if (!CLOCK.matches(it.end)) add("$path.quietHours.end 需要 HH:mm")
        }
    }

    // index.js supports synchronous named function declarations (including export function).
    internal fun script(manifest: PluginManifest, scripts: Map<String, String>): PluginToolHandler.JavaScript? {
        entry?.let {
            if (!PluginNames.isCanonicalPackagePath(it) || !it.endsWith(".js")) return null
            return PluginToolHandler.JavaScript(it, scripts[it]?.takeIf(String::isNotBlank) ?: return null, emptyList())
        }
        val name = handler ?: return null
        manifest.tools.find { it.name == name }?.let {
            val path = it.script?.trim() ?: return null
            return PluginToolHandler.JavaScript(path, scripts[path]?.takeIf(String::isNotBlank) ?: return null, it.hostTools)
        }
        val index = scripts["index.js"] ?: return null
        if (!IDENTIFIER.matches(name) || !Regex("""(?m)^\s*(?:export\s+)?function\s+$name\s*\(""").containsMatchIn(index)) return null
        val body = index.replace(Regex("""(?m)^\s*export\s+(?=function\s)"""), "")
        return PluginToolHandler.JavaScript("index.js", "$body\nreturn $name(input, context);", emptyList())
    }

    private companion object {
        val CLOCK = Regex("""(?:[01]\d|2[0-3]):[0-5]\d""")
        val IDENTIFIER = Regex("[a-zA-Z_][a-zA-Z0-9_]*")
    }
}

internal fun PluginManifest.eventIssues(scripts: Map<String, String>) = buildList {
    val seen = mutableSetOf<String>()
    for ((section, items) in listOf("triggers" to triggers, "hooks" to hooks)) {
        if (items.size > 5) add("plugin.json.$section 最多 5 项")
        items.forEachIndexed { i, item ->
            val path = "plugin.json.$section[$i]"
            if (!item.id.matches(Regex("[a-zA-Z0-9_-]+")) || !seen.add(item.id)) add("$path.id 无效或重复")
            if (section == "hooks") {
                if (item.event !in listOf("after_turn", "on_foreground", "conversation.archived", "voice_call.ended")) add("$path.event 不支持")
                if (item.kind != null) add("$path.kind 仅适用于 triggers")
            } else {
                if (item.kind !in listOf("interval", "cron", "heartbeat")) add("$path.kind 不支持")
                if (item.event != null) add("$path.event 仅适用于 hooks")
            }
            addAll(item.parameterIssues(path))
            if (item.script(this@eventIssues, scripts) == null) {
                add(if (item.entry != null) "$path.entry 需要包内有效 JS 文件" else "$path.handler 需要工具名或 index.js 具名函数，或提供 entry")
            }
        }
    }
}

@Serializable
data class PluginEventState(
    val enabled: Boolean? = null,
    val intervalMinutes: Int? = null,
    val cron: String? = null,
    val cooldownMinutes: Int? = null,
    val quietHours: PluginQuietHours? = null,
    val lastRunAtMs: Long? = null,
    val lastResult: String? = null,
    val lastWakeMode: String? = null,
    val reason: String? = null,
    val lastWakeAtMs: Long? = null,
    val lastDedupeKey: String? = null,
    val consecutiveFailures: Int = 0,
    val backoffUntilMs: Long? = null,
    val nextRunAtMs: Long? = null,
    val zoneId: String? = null,
    val missedPolicy: String? = null,
) {
    fun effective(spec: PluginEvent) = spec.copy(
        enabled = enabled ?: spec.enabled,
        missedPolicy = missedPolicy ?: spec.missedPolicy,
        intervalMinutes = intervalMinutes ?: spec.intervalMinutes,
        cron = cron ?: spec.cron,
        cooldownMinutes = cooldownMinutes ?: spec.cooldownMinutes,
        quietHours = quietHours ?: spec.quietHours,
    )

    fun reset() = copy(consecutiveFailures = 0, backoffUntilMs = null)

    fun scheduled(spec: PluginEvent, now: Long, zone: ZoneId = ZoneId.systemDefault()): PluginEventState {
        val item = effective(spec)
        val next = if (item.enabled) item.nextAfter(now, zone) else null
        return copy(nextRunAtMs = next?.coerceAtLeast(backoffUntilMs ?: 0L), zoneId = zone.id)
    }
}

internal data class PluginDue(val scheduledForMs: Long, val missedCount: Long, val next: Long?)

// Preserve the original cadence, including local-time cron across DST changes.
internal fun PluginEvent.due(scheduled: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): PluginDue {
    if (kind != "cron") {
        val period = (intervalMinutes ?: 30) * 60_000L
        val count = (now - scheduled) / period + 1
        return PluginDue(scheduled, count, scheduled + count * period)
    }
    val expression = CronExpression.parse(requireNotNull(cron))
    var count = 1L
    var next = expression.nextRunAfter(scheduled, zone)
    while (next != null && next <= now) {
        count++
        next = expression.nextRunAfter(next, zone)
    }
    return PluginDue(scheduled, count, next)
}

@Serializable
data class PluginSubagentSpec(
    val role: String? = null,
    val instructions: String = "",
    val allowedTools: List<String>? = null,
    val maxTurns: Int = 6,
) {
    internal fun issues(path: String) = buildList {
        if (instructions.isBlank()) add("$path.instructions 不能为空")
        if (maxTurns !in 1..10) add("$path.maxTurns 必须为 1..10")
        if (allowedTools.orEmpty().any { it !in setOf("plugin_self", "history_read") }) {
            add("$path.allowedTools 仅支持 plugin_self、history_read")
        }
    }

    internal fun authorized(history: Boolean): PluginSubagentSpec {
        val errors = issues("subagent")
        require(errors.isEmpty()) { errors.joinToString() }
        val supported = if (history) listOf("plugin_self", "history_read") else listOf("plugin_self")
        return copy(allowedTools = supported.filter { allowedTools == null || it in allowedTools })
    }
}
