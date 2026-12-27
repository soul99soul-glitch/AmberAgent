package app.amber.feature.plugin

import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class PluginTurn(val turnId: String, val toolCallCount: Int, val hadError: Boolean)

@Serializable
internal data class PluginWake(
    val wake: Boolean = false,
    val mode: String = "agent",
    val summary: String = "",
    val payload: JsonObject = JsonObject(emptyMap()),
    val urgency: String = "normal",
    val dedupeKey: String? = null,
    val subagent: PluginSubagentSpec? = null,
) {
    companion object {
        fun parse(value: JsonElement, historyGranted: Boolean = false, defaults: PluginSubagentSpec? = null): PluginWake {
            if (value !is JsonObject || value["wake"] != JsonPrimitive(true)) return PluginWake()
            val result = PluginJsonCodec.decodeFromJsonElement<PluginWake>(
                if (value["mode"] == JsonPrimitive("subagent")) value else JsonObject(value - "subagent")
            )
            require(result.mode in setOf("agent", "feed", "notify", "subagent")) { "Invalid wake.mode" }
            require(result.urgency in setOf("low", "normal", "high")) { "Invalid wake.urgency" }
            val child = if (result.mode == "subagent") {
                requireNotNull(result.subagent ?: defaults) { "wake.subagent is required" }.authorized(historyGranted)
            } else null
            val payload = redactPluginData(result.payload).jsonObject
            return result.copy(
                subagent = child,
                summary = safePluginText(result.summary).take(240),
                payload = if (payload.toString().toByteArray().size <= 4096) payload else JsonObject(emptyMap()),
                dedupeKey = result.dedupeKey?.takeIf(String::isNotBlank)?.let(::safePluginText),
            )
        }
    }

    fun suppression(spec: PluginEvent, state: PluginEventState, now: Long, proactive: Boolean): String? {
        if (!wake) return null
        if ((mode == "agent" || mode == "subagent") && spec.event == "after_turn" && proactive) return "suppressed_recursive"
        if (urgency != "high" && spec.quietHours?.contains(now, ZoneId.systemDefault()) == true) {
            return "suppressed_quiet_hours"
        }
        if (state.lastWakeAtMs != null && now - state.lastWakeAtMs < spec.cooldownMinutes * 60_000L) {
            return if (dedupeKey != null && state.lastDedupeKey == dedupeKey) "suppressed_dedupe" else "suppressed_cooldown"
        }
        return null
    }
}

private const val SECRET_FIELD = """api[_-]?key|token|secret|password|authorization|cookie|private[_-]?key|credential"""
private val secretName = Regex(SECRET_FIELD, RegexOption.IGNORE_CASE)
private val credential = Regex("""(?i)\bBearer\s+[\w.+=/-]+|\b(?:sk-|pk-|rk-|gh[pousr]_|github_pat_|AIza|xox[baprs]-)[\w-]+|-----BEGIN [^-]*PRIVATE KEY-----[\s\S]*?(?:-----END [^-]*PRIVATE KEY-----|\z)""")
private val assignment = Regex("""(?i)(\b[\w-]*(?:$SECRET_FIELD)[\w-]*["']?\s*[:=]\s*)(["'`])[^"'\r\n`]*\2""")

private val inlineValue = Regex("""(?i)(\b(?:$SECRET_FIELD)\s*[:=]\s*)(?!["'`])[^\s&"',;}]+""")
private val urlLogin = Regex("""(?i)(https?://)[^/\s@]+@""")

internal fun safePluginText(text: String): String {
    val masked = assignment.replace(text) { it.groupValues[1] + "\"[redacted]\"" }
    val stripped = urlLogin.replace(credential.replace(masked, "[redacted]")) { it.groupValues[1] + "[redacted]@" }
    return inlineValue.replace(stripped) { it.groupValues[1] + "[redacted]" }
}

internal fun redactPluginField(key: String, value: JsonElement): JsonElement =
    if (secretName.containsMatchIn(key)) JsonPrimitive("[redacted]") else redactPluginData(value)

internal fun redactPluginData(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.mapValues { (key, item) ->
        redactPluginField(key, item)
    })
    is JsonArray -> JsonArray(value.map(::redactPluginData))
    is JsonPrimitive -> if (value.isString) JsonPrimitive(safePluginText(value.content)) else value
}

class PluginEventRuntime internal constructor(
    val store: PluginFileStore,
    private val history: PluginObservabilityStore,
    private val engine: PluginJsEngine,
    private val http: PluginHttpFetcher,
    private val deliver: suspend (PluginPackage, PluginWake) -> Unit,
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val conversations: PluginHistory? = null,
) {
    private val running = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    fun nextDue(): Long? = store.listEnabled().flatMap { plugin ->
        plugin.pkg.manifest.triggers.mapNotNull { spec ->
            val state = plugin.eventStates[spec.id] ?: return@mapNotNull null
            if (spec.kind == "cron" && state.zoneId != ZoneId.systemDefault().id) {
                val updated = state.scheduled(spec, clock())
                store.saveEvent(plugin, spec.id, updated)
                updated.nextRunAtMs
            } else state.nextRunAtMs
        }
    }.minOrNull()

    internal suspend fun dispatch(
        event: String? = null, turn: PluginTurn? = null, proactive: Boolean = false, metadata: JsonObject? = null,
    ) {
        for (plugin in store.listEnabled()) {
            val conversation = (metadata?.get("conversationId") as? JsonPrimitive)?.contentOrNull
            if (conversation != null && conversation in plugin.pkg.manifest.capabilities.excludeConversationIds) continue
            for (spec in plugin.pkg.manifest.events) {
                if (spec.event != event) continue
                val state = plugin.eventStates[spec.id] ?: continue
                val now = clock()
                val due = if (event == null) {
                    val scheduled = state.nextRunAtMs?.takeIf { it <= now } ?: continue
                    val item = state.effective(spec)
                    val window = item.due(scheduled, now)
                    // Allow WorkManager jitter without carrying a missed occurrence into a later period.
                    val graceMs = if (item.kind == "cron") 5 * 60_000L else {
                        val periodMs = (item.intervalMinutes ?: 30) * 60_000L
                        minOf(5 * 60_000L, periodMs / 2)
                    }
                    if (item.missedPolicy == "skip" && (window.missedCount > 1 || now - scheduled >= graceMs)) {
                        store.saveEvent(plugin, spec.id, state.copy(nextRunAtMs = window.next))
                        continue
                    }
                    window
                } else null
                run(plugin, spec, turn, proactive, due, metadata)
            }
        }
    }

    internal suspend fun run(
        plugin: InstalledPlugin, spec: PluginEvent, turn: PluginTurn? = null, proactive: Boolean = false,
        due: PluginDue? = null, metadata: JsonObject? = null,
    ): String {
        val id = plugin.pkg.manifest.id
        val key = id to spec.id
        if (!running.add(key)) return "already_running"
        try {
            val now = clock()
            val state = plugin.eventStates.getValue(spec.id)
            val item = state.effective(spec)
            if (!plugin.isEnabled || !item.enabled) return "disabled"
            if (now < (state.backoffUntilMs ?: 0)) return "backoff"
            if (item.event == "on_foreground" && state.lastRunAtMs != null && now - state.lastRunAtMs < 60_000) {
                return "throttled"
            }
            // A foreground catch-up and WorkManager may hold the same pre-run snapshot.
            if (!store.isCurrent(plugin, spec.id)) return "stale"
            var failure = "script_failed"
            var result = state
            try {
                val output = evaluate(plugin.pkg, item, now, turn, live = plugin, metadata = metadata, due = due)
                if (output is PluginJsEvalOutcome.TimedOut) failure = "timeout"
                check(output is PluginJsEvalOutcome.Success)
                val wake = PluginWake.parse(PluginJsonCodec.parseToJsonElement(output.resultJson), plugin.historyGranted, item.subagent)
                val reason = wake.suppression(item, state, now, proactive)
                val accepted = wake.wake && reason == null
                val status = when {
                    accepted -> "woke"
                    reason != null -> "suppressed"
                    else -> "silent"
                }
                result = state.reset().copy(
                    lastRunAtMs = now, lastResult = status, reason = reason,
                    lastWakeMode = if (accepted) wake.mode else state.lastWakeMode,
                    lastWakeAtMs = if (accepted) now else state.lastWakeAtMs,
                    lastDedupeKey = if (accepted) wake.dedupeKey else state.lastDedupeKey,
                ).let { if (due != null) it.copy(nextRunAtMs = due.next) else it.scheduled(spec, now) }
                if (!store.saveEvent(plugin, spec.id, result)) return "stale"
                if (accepted) {
                    failure = "delivery_failed"
                    deliver(plugin.pkg, wake)
                }
                return status
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val failures = state.consecutiveFailures + 1
                val base = (item.intervalMinutes ?: 5).toLong() * 60_000L
                val until = if (failures < 3) null else now + (base shl (failures - 2).coerceAtMost(16)).coerceAtMost(86_400_000)
                val failed = result.copy(lastRunAtMs = now, lastResult = "failed", reason = failure,
                    lastWakeMode = state.lastWakeMode, lastWakeAtMs = state.lastWakeAtMs, lastDedupeKey = state.lastDedupeKey,
                    consecutiveFailures = failures, backoffUntilMs = until).scheduled(spec, now)
                store.saveEvent(plugin.copy(eventStates = plugin.eventStates + (spec.id to result)), spec.id, failed)
                return "failed"
            }
        } finally {
            running.remove(key)
        }
    }

    suspend fun dryRun(pkg: PluginPackage, spec: PluginEvent, mock: JsonObject?): JsonObject {
        val started = System.nanoTime()
        val now = (mock?.get("firedAtMs") as? JsonPrimitive)?.longOrNull ?: clock()
        val turn = (mock?.get("turn") as? JsonObject)?.let {
            PluginTurn(
                (it["turnId"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(128),
                (it["toolCallCount"] as? JsonPrimitive)?.intOrNull ?: 0,
                (it["hadError"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }
        val state = store.listInstalled().find { it.pkg.manifest.id == pkg.manifest.id }?.eventStates?.get(spec.id)
            ?: PluginEventState()
        val output = evaluate(pkg, spec, now, turn, live = null, metadata = mock)
        val success = output as? PluginJsEvalOutcome.Success
        val raw = success?.let { PluginJsonCodec.parseToJsonElement(it.resultJson) } ?: JsonNull
        val decision = runCatching { PluginWake.parse(raw, store.canReadHistory(pkg), spec.subagent) }
        val wake = decision.getOrDefault(PluginWake())
        val reason = when {
            !state.effective(spec).enabled -> "disabled"
            now < (state.backoffUntilMs ?: 0L) -> "backoff"
            else -> wake.suppression(state.effective(spec), state, now, mock?.get("proactive") == JsonPrimitive(true))
        }
        return buildJsonObject {
            put("ok", success != null && decision.isSuccess)
            put("dryRun", true)
            put("storage", "ephemeral")
            put("wakeDecision", PluginJsonCodec.encodeToJsonElement(wake))
            put("rawResult", redactPluginData(raw))
            put("logs", JsonArray(success?.logs.orEmpty().map { JsonPrimitive(safePluginText(it)) }))
            put("durationMs", (System.nanoTime() - started) / 1_000_000)
            put("wouldSuppressReason", reason?.let(::JsonPrimitive) ?: JsonNull)
            when (output) {
                is PluginJsEvalOutcome.Failure -> put("error", safePluginText(output.message))
                is PluginJsEvalOutcome.TimedOut -> put("error", "timeout")
                else -> decision.exceptionOrNull()?.let { put("error", "Invalid wake result") }
            }
        }
    }

    private suspend fun evaluate(
        pkg: PluginPackage, item: PluginEvent, now: Long, turn: PluginTurn?, live: InstalledPlugin?,
        metadata: JsonObject?, due: PluginDue? = null,
    ): PluginJsEvalOutcome {
        val dry = live == null
        val script = requireNotNull(item.script(pkg.manifest, pkg.files.filterKeys { it.endsWith(".js") }
            .mapValues { it.value.decodeToString() }))
        val caller = coroutineContext
        val deadline = System.currentTimeMillis() + item.timeoutMs
        val runId = turn?.turnId.takeUnless { dry }
        val bridge = PluginJsHostBridge(
            hostToolNames = script.hostTools,
            callHostTool = { _, _ ->
                if (!dry) history.recordEvent("plugin", pkg.manifest.id, "denied", "background_host_tool")
                """{"__error":"background_host_tool_denied"}"""
            },
            kvStore = if (live == null) PluginKVStore.ephemeral() else
                PluginKVStore.forInstalledPlugin(store.baseDirectory, pkg.manifest.id) { store.isCurrent(live, item.id) },
            httpFetch = { url, options ->
                if (live == null) """{"__error":"plugin_test: http.fetch disabled"}"""
                else if (!store.isCurrent(live, item.id)) """{"__error":"plugin_changed"}"""
                else http.fetchJson(url, options, pkg.manifest.capabilities.networkDomains, deadline, caller[PluginInvocation]?.allowedDomains)
            },
            catalogJson = { "[]" },
            pluginsJson = { history.pluginsJson(store.listInventory()) },
            executionHistoryJson = { scope, limit -> history.executionHistoryJson(runId, scope, limit) },
            metricsJson = { scope, since -> history.metricsJson(runId, scope, since) },
            eventsJson = history::eventsJson,
            isAborted = { !caller.isActive || System.currentTimeMillis() >= deadline },
            readHistory = conversations?.jsReader(pkg),
            eventContext = buildJsonObject {
                put("source", if (dry) "dry_run" else if (item.event != null) "hook" else "trigger")
                put("triggerId", if (item.event == null) JsonPrimitive(item.id) else JsonNull)
                put("hookEvent", item.event?.let(::JsonPrimitive) ?: JsonNull)
                put("firedAtMs", now)
                if (item.event == null) {
                    put("scheduledForMs", due?.scheduledForMs ?: (metadata?.get("scheduledForMs") as? JsonPrimitive)?.longOrNull ?: now)
                    put("missedCount", due?.missedCount ?: (metadata?.get("missedCount") as? JsonPrimitive)?.longOrNull?.coerceAtLeast(1) ?: 1)
                }
                val keys = when (item.event) {
                    "conversation.archived" -> listOf("conversationId", "episodeId", "messageCount")
                    "voice_call.ended" -> listOf("callId", "durationSec", "turnCount")
                    else -> emptyList()
                }
                for (key in keys) (metadata?.get(key) as? JsonPrimitive)?.let { put(key, it) }
                if (turn != null && item.event == "after_turn") put("turn", PluginJsonCodec.encodeToJsonElement(turn))
            },
        )
        return runInterruptible(Dispatchers.IO) {
            engine.evaluate(script.source, item.input.toString(), item.timeoutMs, PluginLimits.DEFAULT_MAX_OUTPUT_CHARS, bridge)
        }
    }
}
