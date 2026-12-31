package app.amber.feature.tools

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.feature.proactive.heartbeat.LocalHeartbeatConfig
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduler
import app.amber.feature.proactive.heartbeat.LocalHeartbeatSnapshot
import app.amber.feature.proactive.heartbeat.LocalHeartbeatStore
import app.amber.feature.proactive.heartbeat.formatMinutesAsHHmm
import app.amber.feature.proactive.heartbeat.parseHHmmToMinutes
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class LocalHeartbeatTools(
    private val store: LocalHeartbeatStore,
    private val scheduler: LocalHeartbeatScheduler,
    private val zoneIdProvider: () -> ZoneId = { ZoneId.systemDefault() },
) {
    fun getTools(): List<Tool> = listOf(
        statusTool,
        configureTool,
        runNowTool,
    )

    private val statusTool = Tool(
        name = "proactive_checkin_status",
        description = "Read the on-device automatic check-in / L1 self-driven heartbeat settings and runtime status (master switch, periodic check-in prompt, interval, quiet hours, daily budget, battery guard, next run time, and last summary). Use proactive_checkin_* for interval-based automatic check-ins; use cron_task_* for fixed-time schedules like 'every day at 09:00'.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = {
            val snapshot = store.readSnapshot()
            textJson {
                put("status", "ok")
                putSnapshotFields(snapshot)
            }
        },
    )

    private val configureTool = Tool(
        name = "proactive_checkin_configure",
        description = "Configure on-device automatic check-in / L1 self-driven heartbeat settings (interval-based periodic check-in with quiet hours, daily budget, and battery guard) and immediately reschedule on this Android device. Omitted fields preserve existing values. Passing a non-empty check_in_prompt automatically enables periodic check-in unless check_in_enabled=false; passing an empty string disables periodic check-in. Pass enabled=true to turn on the master switch when enabling from off. Use cron_task_* instead for fixed-time schedules like 'every day at 09:00'.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("enabled", booleanProp("Master switch to turn automatic check-in on or off."))
                    put(
                        "check_in_prompt",
                        stringProp("Periodic check-in instruction. Non-empty text automatically sets check_in_enabled=true (unless check_in_enabled=false is passed); empty string clears the prompt and disables periodic check-in."),
                    )
                    put(
                        "check_in_enabled",
                        booleanProp("Explicitly enable or disable periodic check-in. Enabling requires a non-empty check_in_prompt (either existing or provided in this call)."),
                    )
                    put(
                        "interval_minutes",
                        integerProp("Scheduler interval in minutes. Supported values: 30, 60, or 120."),
                    )
                    put("check_in_interval_minutes", integerProp("Minimum time between periodic greetings, 30–1440 minutes (default 180). Evaluated on scheduler ticks."))
                    put("quiet_hours_enabled", booleanProp("Enable or disable quiet hours (do not disturb window)."))
                    put("quiet_start", stringProp("Quiet hours start time in 24-hour HH:mm format (e.g. '23:00')."))
                    put("quiet_end", stringProp("Quiet hours end time in 24-hour HH:mm format (e.g. '08:00')."))
                    put("daily_budget", integerProp("Maximum proactive executions per day (1..20)."))
                    put(
                        "battery_guard_percent",
                        integerProp("Minimum battery percentage required when not charging (0..50; effective store minimum is 5)."),
                    )
                    put("require_charging", booleanProp("Whether automatic check-ins should only run while charging."))
                },
            )
        },
        execute = { input ->
            val obj = runCatching { input.jsonObject }.getOrElse { buildJsonObject {} }

            val enabled = obj.optionalBoolean("enabled") { return@Tool errorJson("invalid_enabled", it) }
            val checkInEnabledArg = obj.optionalBoolean("check_in_enabled") { return@Tool errorJson("invalid_check_in_enabled", it) }
            val hasPromptArg = obj.hasNonNull("check_in_prompt")
            val promptArg = if (hasPromptArg) {
                input.string("check_in_prompt") ?: return@Tool errorJson(
                    "invalid_check_in_prompt",
                    "check_in_prompt must be a string.",
                )
            } else {
                null
            }

            val intervalMinutes = obj.optionalInt("interval_minutes") { return@Tool errorJson("invalid_interval_minutes", it) }
            if (intervalMinutes != null && intervalMinutes !in LocalHeartbeatConfig.INTERVAL_PRESETS_MINUTES) {
                return@Tool textJson {
                    put("status", "error")
                    put("error", "invalid_interval_minutes")
                    put("message", "interval_minutes must be one of 30, 60, or 120.")
                    put(
                        "allowed_values",
                        buildJsonArray {
                            LocalHeartbeatConfig.INTERVAL_PRESETS_MINUTES.forEach(::add)
                        },
                    )
                }
            }

            val greetingMinutes = obj.optionalInt("check_in_interval_minutes") {
                return@Tool errorJson("invalid_check_in_interval_minutes", it)
            }
            if (greetingMinutes != null && greetingMinutes !in 30..1440) {
                return@Tool errorJson("invalid_check_in_interval_minutes", "check_in_interval_minutes must be 30..1440.")
            }

            val quietHoursEnabled = obj.optionalBoolean("quiet_hours_enabled") { return@Tool errorJson("invalid_quiet_hours_enabled", it) }
            val quietStartMinutes = if (obj.hasNonNull("quiet_start")) {
                val raw = input.string("quiet_start")
                    ?: return@Tool errorJson("invalid_quiet_start", "quiet_start must be a string in HH:mm format.")
                parseHHmmToMinutes(raw)
                    ?: return@Tool errorJson("invalid_quiet_start", "quiet_start must use 24-hour HH:mm format (e.g. '23:00').")
            } else {
                null
            }
            val quietEndMinutes = if (obj.hasNonNull("quiet_end")) {
                val raw = input.string("quiet_end")
                    ?: return@Tool errorJson("invalid_quiet_end", "quiet_end must be a string in HH:mm format.")
                parseHHmmToMinutes(raw)
                    ?: return@Tool errorJson("invalid_quiet_end", "quiet_end must use 24-hour HH:mm format (e.g. '08:00').")
            } else {
                null
            }

            val dailyBudget = obj.optionalInt("daily_budget") { return@Tool errorJson("invalid_daily_budget", it) }
            if (dailyBudget != null && dailyBudget !in DAILY_BUDGET_RANGE) {
                return@Tool errorJson(
                    "invalid_daily_budget",
                    "daily_budget must be between ${DAILY_BUDGET_RANGE.first} and ${DAILY_BUDGET_RANGE.last}.",
                )
            }

            val batteryGuardPercent = obj.optionalInt("battery_guard_percent") { return@Tool errorJson("invalid_battery_guard_percent", it) }
            if (batteryGuardPercent != null && batteryGuardPercent !in BATTERY_GUARD_RANGE) {
                return@Tool errorJson(
                    "invalid_battery_guard_percent",
                    "battery_guard_percent must be between ${BATTERY_GUARD_RANGE.first} and ${BATTERY_GUARD_RANGE.last}.",
                )
            }

            val requireCharging = obj.optionalBoolean("require_charging") { return@Tool errorJson("invalid_require_charging", it) }

            val currentConfig = store.readSnapshot().config
            val nextPrompt = if (hasPromptArg) promptArg.orEmpty().trim() else currentConfig.periodicCheckInPrompt
            val nextCheckInEnabled = when {
                hasPromptArg && nextPrompt.isBlank() -> {
                    if (checkInEnabledArg == true) {
                        return@Tool errorJson(
                            "missing_check_in_prompt",
                            "Cannot set check_in_enabled=true with an empty check_in_prompt.",
                        )
                    }
                    false
                }

                hasPromptArg && nextPrompt.isNotBlank() -> checkInEnabledArg ?: true

                checkInEnabledArg == true -> {
                    if (nextPrompt.isBlank()) {
                        return@Tool errorJson(
                            "missing_check_in_prompt",
                            "Cannot enable periodic check-in without a check_in_prompt. Provide check_in_prompt alongside check_in_enabled=true.",
                        )
                    }
                    true
                }

                checkInEnabledArg == false -> false

                else -> currentConfig.periodicCheckInEnabled
            }

            store.updateConfig { current ->
                current.copy(
                    enabled = enabled ?: current.enabled,
                    intervalMinutes = intervalMinutes ?: current.intervalMinutes,
                    quietHoursEnabled = quietHoursEnabled ?: current.quietHoursEnabled,
                    quietStartMinutes = quietStartMinutes ?: current.quietStartMinutes,
                    quietEndMinutes = quietEndMinutes ?: current.quietEndMinutes,
                    minBatteryPercent = batteryGuardPercent ?: current.minBatteryPercent,
                    requireCharging = requireCharging ?: current.requireCharging,
                    dailyBudget = dailyBudget ?: current.dailyBudget,
                    periodicCheckInIntervalMinutes = greetingMinutes ?: current.periodicCheckInIntervalMinutes,
                    periodicCheckInEnabled = nextCheckInEnabled,
                    periodicCheckInPrompt = nextPrompt,
                )
            }
            scheduler.syncSchedule()
            val updated = store.readSnapshot()
            textJson {
                put("status", "updated")
                putSnapshotFields(updated)
            }
        },
    )

    private val runNowTool = Tool(
        name = "proactive_checkin_run_now",
        description = "Immediately trigger one background automatic check-in / L1 self-driven heartbeat run on this Android device. Requires automatic check-in to be enabled with a non-empty check_in_prompt; returns a clear blocked status instead of silently running empty if disabled or unconfigured. Use cron_task_run_now to run a specific fixed-schedule cron task.",
        needsApproval = false,
        allowsAutoApproval = true,
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = {
            val snapshot = store.readSnapshot()
            if (!snapshot.config.enabled) {
                return@Tool textJson {
                    put("status", "blocked")
                    put("reason", "disabled")
                    put("message", "Automatic check-in is currently turned off. Call proactive_checkin_configure with enabled=true first.")
                    putSnapshotFields(snapshot)
                }
            }
            if (!snapshot.config.periodicCheckInEnabled || snapshot.config.periodicCheckInPrompt.isBlank()) {
                return@Tool textJson {
                    put("status", "blocked")
                    put("reason", "missing_check_in_prompt")
                    put("message", "No active check-in prompt is configured. Call proactive_checkin_configure with a non-empty check_in_prompt first.")
                    putSnapshotFields(snapshot)
                }
            }
            scheduler.triggerNow(MANUAL_TOOL_TRIGGER_REASON)
            textJson {
                put("status", "triggered")
                put("trigger_reason", MANUAL_TOOL_TRIGGER_REASON)
                putSnapshotFields(snapshot)
            }
        },
    )

    private fun JsonObjectBuilder.putSnapshotFields(snapshot: LocalHeartbeatSnapshot) {
        val zoneId = zoneIdProvider()
        val config = snapshot.config
        val state = snapshot.state
        val todayIso = LocalDate.now(zoneId).toString()

        put("enabled", config.enabled)
        put("check_in_enabled", config.periodicCheckInEnabled)
        put("check_in_prompt", config.periodicCheckInPrompt)
        put("interval_minutes", config.intervalMinutes)
        put("check_in_interval_minutes", config.periodicCheckInIntervalMinutes)
        put("quiet_hours_enabled", config.quietHoursEnabled)
        put("quiet_start", formatMinutesAsHHmm(config.quietStartMinutes))
        put("quiet_end", formatMinutesAsHHmm(config.quietEndMinutes))
        put("daily_budget", config.dailyBudget)
        put("used_today", state.effectiveBudgetUsedOn(todayIso))
        put("battery_guard_percent", config.minBatteryPercent)
        put("require_charging", config.requireCharging)
        put("schedule_mode", state.scheduleMode.name.lowercase())
        put("next_run_at_ms", state.nextScheduledAtMs)
        put("next_run_local", state.nextScheduledAtMs?.let { formatLocalTime(it, zoneId) })
        put("last_tick_at_ms", state.lastHeartbeatAtMs)
        put("last_decision", state.lastDecision?.name?.lowercase())
        put("last_summary", state.lastSummary)
        put("conversation_id", state.heartbeatConversationId)
    }

    private fun formatLocalTime(epochMs: Long, zoneId: ZoneId): String =
        LOCAL_TIME_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(zoneId))

    private fun JsonObject.hasNonNull(key: String): Boolean {
        val element = this[key] ?: return false
        return element !is JsonNull
    }

    private inline fun JsonObject.optionalBoolean(
        key: String,
        onError: (String) -> Nothing,
    ): Boolean? {
        if (!hasNonNull(key)) return null
        return (this as JsonElement).boolean(key)
            ?: onError("$key must be a boolean.")
    }

    private inline fun JsonObject.optionalInt(
        key: String,
        onError: (String) -> Nothing,
    ): Int? {
        if (!hasNonNull(key)) return null
        return (this as JsonElement).int(key)
            ?: onError("$key must be an integer.")
    }

    private fun errorJson(code: String, message: String) = textJson {
        put("status", "error")
        put("error", code)
        put("message", message)
    }

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun booleanProp(description: String) = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    private fun integerProp(description: String) = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    companion object {
        private val DAILY_BUDGET_RANGE = 1..20
        private val BATTERY_GUARD_RANGE = 0..50
        private const val MANUAL_TOOL_TRIGGER_REASON = "manual_tool"
        private val LOCAL_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    }
}
