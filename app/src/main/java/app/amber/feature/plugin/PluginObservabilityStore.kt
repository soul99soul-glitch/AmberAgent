package app.amber.feature.plugin

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.round

/**
 * Bounded, privacy-sanitized in-memory observability store backing the read-only `host.*`
 * self-observability SDK (§3 cross-platform contract).
 *
 * Security & privacy invariants:
 * - NEVER stores or exposes raw tool arguments, raw tool outputs, API keys, credentials,
 *   URLs with secrets/query strings, or chat message text.
 * - Execution history ring capped at [MAX_EXECUTION_ENTRIES] (300).
 * - Whitelisted lifecycle event ring capped at [MAX_EVENT_ENTRIES] (150).
 * - `executionHistory({ scope: "current_task" })` is strictly scoped to the active `runId`
 *   (no cross-session reads).
 */
class PluginObservabilityStore(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val executions = ArrayDeque<ExecutionRecord>()
    private val events = ArrayDeque<LifecycleEventRecord>()
    private val runSequences = mutableMapOf<String, Int>()
    private var fallbackSequence = 0

    enum class CallStatus(val wire: String) {
        SUCCEEDED("succeeded"),
        FAILED("failed"),
        DENIED("denied"),
        CANCELLED("cancelled"),
        PENDING("pending"),
    }

    enum class VerificationStatus(val wire: String) {
        UNVERIFIED("unverified"),
        VERIFIED("verified"),
        VERIFICATION_FAILED("verification_failed"),
        NOT_APPLICABLE("not_applicable"),
    }

    private data class ExecutionRecord(
        val callId: String,
        val toolName: String,
        val runId: String?,
        val sequence: Int,
        var status: CallStatus,
        var durationMs: Long,
        var errorCode: String?,
        var verificationStatus: VerificationStatus,
        var verificationOf: String?,
        val timestampMs: Long,
        val mutatingTargetKeys: Set<String>,
    )

    private data class LifecycleEventRecord(
        val ts: Long,
        val kind: String,
        val target: String,
        val outcome: String,
        val code: String?,
    )

    fun recordToolCall(
        callId: String,
        toolName: String,
        runId: String?,
        status: CallStatus,
        durationMs: Long,
        errorCode: String? = null,
        parsedArgs: JsonElement? = null,
    ) {
        val safeCallId = callId.trim().ifEmpty { "call_${nowMs()}" }.take(128)
        val safeToolName = sanitizeIdentifier(toolName)
        val safeDuration = durationMs.coerceAtLeast(0L)
        val safeErrorCode = errorCode?.let(::sanitizeErrorCode)
        val ts = nowMs()
        val argsObj = parsedArgs as? JsonObject

        val mutatingTargets = extractMutatingTargetKeys(safeToolName, argsObj)
        val verifyingTargets = extractVerifyingTargetKeys(safeToolName, argsObj)
        val isReadOnly = isPureReadTool(safeToolName) && mutatingTargets.isEmpty()

        synchronized(lock) {
            val sequence = if (!runId.isNullOrBlank()) {
                val next = (runSequences[runId] ?: 0) + 1
                runSequences[runId] = next
                if (runSequences.size > MAX_TRACKED_RUNS) {
                    val activeRunIds = executions.mapNotNull { it.runId }.toSet() + runId
                    runSequences.keys.retainAll(activeRunIds)
                }
                next
            } else {
                ++fallbackSequence
            }

            // Deterministic verification linking strictly within the same runId.
            var verifiedTargetCallId: String? = null
            if (!runId.isNullOrBlank() && verifyingTargets.isNotEmpty()) {
                val target = executions.lastOrNull { prev ->
                    prev.runId == runId &&
                        prev.callId != safeCallId &&
                        prev.mutatingTargetKeys.isNotEmpty() &&
                        prev.mutatingTargetKeys.any { it in verifyingTargets }
                }
                if (target != null) {
                    verifiedTargetCallId = target.callId
                    when (status) {
                        CallStatus.SUCCEEDED -> target.verificationStatus = VerificationStatus.VERIFIED
                        CallStatus.FAILED -> target.verificationStatus = VerificationStatus.VERIFICATION_FAILED
                        else -> Unit
                    }
                }
            }

            val initialVerificationStatus = when {
                verifiedTargetCallId != null -> VerificationStatus.NOT_APPLICABLE
                isReadOnly -> VerificationStatus.NOT_APPLICABLE
                mutatingTargets.isNotEmpty() || isMutatingTool(safeToolName) -> VerificationStatus.UNVERIFIED
                else -> VerificationStatus.NOT_APPLICABLE
            }

            val record = ExecutionRecord(
                callId = safeCallId,
                toolName = safeToolName,
                runId = runId?.takeIf { it.isNotBlank() },
                sequence = sequence,
                status = status,
                durationMs = safeDuration,
                errorCode = safeErrorCode,
                verificationStatus = initialVerificationStatus,
                verificationOf = verifiedTargetCallId,
                timestampMs = ts,
                mutatingTargetKeys = mutatingTargets,
            )

            executions.addLast(record)
            while (executions.size > MAX_EXECUTION_ENTRIES) {
                executions.removeFirst()
            }
        }
    }

    fun recordEvent(
        kind: String,
        target: String,
        outcome: String,
        code: String? = null,
    ) {
        val normalizedKind = kind.trim().lowercase(Locale.ROOT)
        if (normalizedKind !in ALLOWED_EVENT_KINDS) return
        val record = LifecycleEventRecord(
            ts = nowMs(),
            kind = normalizedKind,
            target = sanitizeTarget(target),
            outcome = sanitizeIdentifier(outcome),
            code = code?.let(::sanitizeErrorCode),
        )
        synchronized(lock) {
            events.addLast(record)
            while (events.size > MAX_EVENT_ENTRIES) {
                events.removeFirst()
            }
        }
    }

    /**
     * `host.executionHistory(options?)`:
     * - `scope`: `"current_task"` (default; strictly scoped to [currentRunId], never cross-session).
     * - `limit`: default 100, clamped to `1..200`.
     * - Ordered by ascending `sequence` (latest `limit` entries), exact 8 v1 fields.
     */
    fun executionHistoryJson(
        currentRunId: String?,
        scope: String? = "current_task",
        limit: Int? = DEFAULT_HISTORY_LIMIT,
    ): String {
        val clampedLimit = (limit ?: DEFAULT_HISTORY_LIMIT).coerceIn(1, MAX_HISTORY_LIMIT)
        val normalizedScope = scope?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { "current_task" } ?: "current_task"
        if (normalizedScope != "current_task" || currentRunId.isNullOrBlank()) {
            return "[]"
        }
        val slice = synchronized(lock) {
            executions
                .filter { it.runId == currentRunId }
                .sortedBy { it.sequence }
                .takeLast(clampedLimit)
        }
        val array = buildJsonArray {
            slice.forEach { rec ->
                add(
                    buildJsonObject {
                        put("callId", rec.callId)
                        put("toolName", rec.toolName)
                        put("sequence", rec.sequence)
                        put("status", rec.status.wire)
                        put("durationMs", rec.durationMs)
                        put("errorCode", rec.errorCode?.let(::JsonPrimitive) ?: JsonNull)
                        put("verificationStatus", rec.verificationStatus.wire)
                        put("verificationOf", rec.verificationOf?.let(::JsonPrimitive) ?: JsonNull)
                    }
                )
            }
        }
        return array.toString()
    }

    /** `host.plugins()`: sanitized installed & unreadable plugin inventory. */
    fun pluginsJson(inventory: PluginInventory): String {
        val array = buildJsonArray {
            inventory.installed.sortedBy { it.pkg.manifest.id }.forEach { item ->
                add(
                    buildJsonObject {
                        put("id", item.pkg.manifest.id)
                        put("name", item.pkg.manifest.name)
                        put("version", item.pkg.manifest.version)
                        put("enabled", item.isEnabled)
                        put(
                            "tools",
                            buildJsonArray {
                                item.pkg.tools.forEach { t -> add(JsonPrimitive(t.qualifiedName)) }
                            },
                        )
                        put("packageHash", item.pkg.hash)
                        put("errorCode", JsonNull)
                    }
                )
            }
            inventory.unreadable.sortedBy { it.id }.forEach { broken ->
                add(
                    buildJsonObject {
                        put("id", broken.id)
                        put("name", broken.id)
                        put("version", "")
                        put("enabled", false)
                        put("tools", buildJsonArray {})
                        put("packageHash", "")
                        put("errorCode", JsonPrimitive("unreadable_plugin"))
                    }
                )
            }
        }
        return array.toString()
    }

    /** `host.metrics(options?)`: rolling bounded stats over `recent` (default) or `current_task`. */
    fun metricsJson(
        currentRunId: String?,
        scope: String? = "recent",
        sinceMs: Long? = null,
    ): String {
        val normalizedScope = when (scope?.trim()?.lowercase(Locale.ROOT)) {
            "current_task" -> "current_task"
            else -> "recent"
        }
        val filtered = synchronized(lock) {
            executions.filter { rec ->
                val matchesScope = when (normalizedScope) {
                    "current_task" -> !currentRunId.isNullOrBlank() && rec.runId == currentRunId
                    else -> true
                }
                val matchesSince = sinceMs == null || rec.timestampMs >= sinceMs
                matchesScope && matchesSince
            }
        }

        val total = filtered.size
        val succeeded = filtered.count { it.status == CallStatus.SUCCEEDED }
        val failed = filtered.count { it.status == CallStatus.FAILED }
        val denied = filtered.count { it.status == CallStatus.DENIED }
        val cancelled = filtered.count { it.status == CallStatus.CANCELLED }
        val durations = filtered.map { it.durationMs }.sorted()
        val avgDurationMs = if (total == 0) 0L else durations.sum() / total
        val p95DurationMs = percentile95(durations)

        val byToolArray = buildJsonArray {
            filtered.groupBy { it.toolName }.entries.sortedBy { it.key }.forEach { (toolName, recs) ->
                val count = recs.size
                val toolSucceeded = recs.count { it.status == CallStatus.SUCCEEDED }
                val toolFailed = recs.count { it.status == CallStatus.FAILED }
                val toolDurations = recs.map { it.durationMs }.sorted()
                val topError = recs.mapNotNull { it.errorCode }
                    .groupingBy { it }
                    .eachCount()
                    .entries
                    .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                    .firstOrNull()
                    ?.key
                add(
                    buildJsonObject {
                        put("toolName", toolName)
                        put("count", count)
                        put("succeeded", toolSucceeded)
                        put("failed", toolFailed)
                        put("failureRate", roundRate(toolFailed, count))
                        put("avgDurationMs", if (count == 0) 0L else toolDurations.sum() / count)
                        put("p95DurationMs", percentile95(toolDurations))
                        put("topErrorCode", topError?.let(::JsonPrimitive) ?: JsonNull)
                    }
                )
            }
        }

        return buildJsonObject {
            put("scope", normalizedScope)
            put("windowCount", total)
            put("totalCalls", total)
            put("succeeded", succeeded)
            put("failed", failed)
            put("denied", denied)
            put("cancelled", cancelled)
            put("successRate", roundRate(succeeded, total))
            put("failureRate", roundRate(failed, total))
            put("avgDurationMs", avgDurationMs)
            put("p95DurationMs", p95DurationMs)
            put("byTool", byToolArray)
        }.toString()
    }

    /** `host.events(options?)`: whitelisted lifecycle events (limit 1..150, default 50). */
    fun eventsJson(
        limit: Int? = DEFAULT_EVENTS_LIMIT,
        kind: String? = null,
        sinceMs: Long? = null,
    ): String {
        val clampedLimit = (limit ?: DEFAULT_EVENTS_LIMIT).coerceIn(1, MAX_EVENT_ENTRIES)
        val normalizedKind = kind?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { null }
        if (normalizedKind != null && normalizedKind !in ALLOWED_EVENT_KINDS) {
            return "[]"
        }
        val slice = synchronized(lock) {
            events.filter { rec ->
                (normalizedKind == null || rec.kind == normalizedKind) &&
                    (sinceMs == null || rec.ts >= sinceMs)
            }.takeLast(clampedLimit)
        }
        return buildJsonArray {
            slice.forEach { rec ->
                add(
                    buildJsonObject {
                        put("ts", rec.ts)
                        put("kind", rec.kind)
                        put("target", rec.target)
                        put("outcome", rec.outcome)
                        put("code", rec.code?.let(::JsonPrimitive) ?: JsonNull)
                    }
                )
            }
        }.toString()
    }

    private fun extractMutatingTargetKeys(toolName: String, args: JsonObject?): Set<String> {
        val keys = linkedSetOf<String>()
        when (toolName) {
            "file_write", "file_edit" -> {
                normalizeWorkspacePath(args?.stringArg("path"))?.let { path ->
                    keys += "ws:$path"
                    parentDirOf(path)?.let { keys += "wsdir:$it" }
                }
            }
            "file_move" -> {
                normalizeWorkspacePath(args?.stringArg("target_path") ?: args?.stringArg("to") ?: args?.stringArg("destination"))?.let { path ->
                    keys += "ws:$path"
                    parentDirOf(path)?.let { keys += "wsdir:$it" }
                }
                normalizeWorkspacePath(args?.stringArg("source_path") ?: args?.stringArg("from"))?.let { path ->
                    keys += "ws:$path"
                }
            }
            "plugin_import" -> {
                normalizeWorkspacePath(args?.stringArg("workspace_directory"))?.let { dir ->
                    keys += "plugindir:$dir"
                    val guessedId = dir.substringAfterLast('/')
                    if (PluginNames.isValidPluginId(guessedId)) keys += "plugin:$guessedId"
                }
                args?.stringArg("id")?.takeIf { PluginNames.isValidPluginId(it) }?.let { keys += "plugin:$it" }
                keys += "plugin_inventory"
            }
            "plugin_enable", "plugin_disable", "plugin_delete" -> {
                args?.stringArg("id")?.trim()?.takeIf { it.isNotEmpty() }?.let { keys += "plugin:$it" }
                keys += "plugin_inventory"
            }
            in UI_MUTATING_TOOLS -> {
                keys += "ui:screen"
            }
        }
        return keys
    }

    private fun extractVerifyingTargetKeys(toolName: String, args: JsonObject?): Set<String> {
        val keys = linkedSetOf<String>()
        when {
            toolName == "file_read" -> {
                normalizeWorkspacePath(args?.stringArg("path"))?.let { keys += "ws:$it" }
            }
            toolName == "file_list" || toolName == "file_search" -> {
                val p = normalizeWorkspacePath(args?.stringArg("path") ?: ".") ?: "."
                keys += "ws:$p"
                keys += "wsdir:$p"
            }
            toolName == "plugin_test" -> {
                normalizeWorkspacePath(args?.stringArg("workspace_directory"))?.let { dir ->
                    keys += "plugindir:$dir"
                    val guessedId = dir.substringAfterLast('/')
                    if (PluginNames.isValidPluginId(guessedId)) keys += "plugin:$guessedId"
                }
                args?.stringArg("plugin_id")?.trim()?.takeIf { it.isNotEmpty() }?.let { keys += "plugin:$it" }
                args?.stringArg("id")?.trim()?.takeIf { it.isNotEmpty() }?.let { keys += "plugin:$it" }
            }
            toolName == "plugins_list" -> {
                keys += "plugin_inventory"
            }
            PluginNames.isPluginToolName(toolName) -> {
                PluginNames.pluginIdFromToolName(toolName)?.let { keys += "plugin:$it" }
            }
            toolName in UI_VERIFYING_TOOLS -> {
                keys += "ui:screen"
            }
        }
        return keys
    }

    companion object {
        const val MAX_EXECUTION_ENTRIES = 300
        const val MAX_EVENT_ENTRIES = 150
        const val DEFAULT_HISTORY_LIMIT = 100
        const val MAX_HISTORY_LIMIT = 200
        const val DEFAULT_EVENTS_LIMIT = 50
        private const val MAX_TRACKED_RUNS = 64

        val ALLOWED_EVENT_KINDS: Set<String> = setOf(
            "approval",
            "plugin",
            "mcp",
            "cross_device",
            "lifecycle",
        )

        private val PURE_READ_TOOLS = setOf(
            "file_read", "file_list", "file_search",
            "tool_search", "tools_list", "tool_policy_explain",
            "plugins_list", "plugin_sdk", "plugin_validate",
            "agent_runtime_status", "permissions_status", "jev_status",
            "get_time_info", "skills_list", "mcp_list",
            "screen_read_ui", "screen_find_text", "screen_wait_for_text",
            "screen_status", "screen_apps", "screen_screenshot",
        )

        private val UI_MUTATING_TOOLS = setOf(
            "screen_click", "screen_long_click", "screen_swipe", "screen_input_text",
            "screen_tap_text", "screen_back", "screen_home", "screen_open_app",
            "screen_open_url", "screen_scroll_until", "screen_run_goal", "screen_run_flow",
        )

        private val UI_VERIFYING_TOOLS = setOf(
            "screen_read_ui", "screen_find_text", "screen_wait_for_text", "screen_screenshot",
        )

        private val MUTATING_EXACT_TOOLS = setOf(
            "file_write", "file_edit", "file_move", "external_file_write", "external_file_delete",
            "plugin_import", "plugin_enable", "plugin_disable", "plugin_delete",
            "recipe_import", "recipe_rollback", "recipe_delete",
            "skill_import", "skill_rollback",
        ) + UI_MUTATING_TOOLS

        private fun isPureReadTool(name: String): Boolean = name in PURE_READ_TOOLS

        private fun isMutatingTool(name: String): Boolean = name in MUTATING_EXACT_TOOLS ||
            name.contains("_write") || name.contains("_edit") || name.contains("_delete") || name.contains("_move")

        private fun JsonObject.stringArg(key: String): String? =
            (get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }

        private fun normalizeWorkspacePath(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val cleaned = raw.trim()
                .replace('\\', '/')
                .removePrefix("/workspace/")
                .removePrefix("workspace/")
                .removePrefix("/")
                .removeSuffix("/")
                .ifEmpty { "." }
            if (cleaned.contains("..")) return null
            return cleaned
        }

        private fun parentDirOf(normalizedPath: String): String? {
            if (normalizedPath == ".") return "."
            val idx = normalizedPath.lastIndexOf('/')
            return if (idx <= 0) "." else normalizedPath.substring(0, idx)
        }

        private fun sanitizeIdentifier(raw: String): String =
            raw.trim().replace(Regex("[^a-zA-Z0-9_.:/-]"), "_").take(80).ifEmpty { "unknown" }

        private fun sanitizeTarget(raw: String): String {
            // Strip query string / fragment / credentials if someone passed a URL-like target.
            val withoutQuery = raw.trim().substringBefore('?').substringBefore('#')
            val withoutCreds = if ("://" in withoutQuery) {
                val scheme = withoutQuery.substringBefore("://")
                val rest = withoutQuery.substringAfter("://")
                val hostPart = rest.substringAfter('@').substringBefore('/')
                "$scheme://$hostPart"
            } else {
                withoutQuery
            }
            return withoutCreds.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(80).ifEmpty { "unknown" }
        }

        private fun sanitizeErrorCode(raw: String): String =
            raw.trim().replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(64).ifEmpty { "error" }

        private fun roundRate(numerator: Int, denominator: Int): Double {
            if (denominator <= 0) return 0.0
            return round((numerator.toDouble() / denominator.toDouble()) * 10_000.0) / 10_000.0
        }

        private fun percentile95(sortedDurations: List<Long>): Long {
            if (sortedDurations.isEmpty()) return 0L
            val index = (ceil(sortedDurations.size * 0.95).toInt() - 1).coerceIn(0, sortedDurations.lastIndex)
            return sortedDurations[index]
        }
    }
}
