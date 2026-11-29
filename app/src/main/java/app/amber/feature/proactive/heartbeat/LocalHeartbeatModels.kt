package app.amber.feature.proactive.heartbeat

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class LocalHeartbeatConfig(
    val enabled: Boolean = false,
    val intervalMinutes: Int = DEFAULT_INTERVAL_MINUTES,
    val quietHoursEnabled: Boolean = true,
    val quietStartMinutes: Int = DEFAULT_QUIET_START_MINUTES,
    val quietEndMinutes: Int = DEFAULT_QUIET_END_MINUTES,
    val minBatteryPercent: Int = DEFAULT_MIN_BATTERY_PERCENT,
    val requireCharging: Boolean = false,
    val dailyBudget: Int = DEFAULT_DAILY_BUDGET,
    val periodicCheckInEnabled: Boolean = false,
    val periodicCheckInPrompt: String = "",
    val periodicCheckInIntervalMinutes: Int = DEFAULT_PERIODIC_CHECKIN_INTERVAL_MINUTES,
) {
    fun normalized(): LocalHeartbeatConfig = copy(
        intervalMinutes = intervalMinutes.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES),
        quietStartMinutes = quietStartMinutes.coerceIn(0, MINUTES_PER_DAY - 1),
        quietEndMinutes = quietEndMinutes.coerceIn(0, MINUTES_PER_DAY - 1),
        minBatteryPercent = minBatteryPercent.coerceIn(5, 80),
        dailyBudget = dailyBudget.coerceIn(MIN_DAILY_BUDGET, MAX_DAILY_BUDGET),
        periodicCheckInPrompt = periodicCheckInPrompt.trim().take(1_000),
        periodicCheckInIntervalMinutes = periodicCheckInIntervalMinutes.coerceIn(30, 1_440),
    )

    companion object {
        const val DEFAULT_INTERVAL_MINUTES = 60
        const val MIN_INTERVAL_MINUTES = 15
        const val MAX_INTERVAL_MINUTES = 720
        const val DEFAULT_QUIET_START_MINUTES = 23 * 60
        const val DEFAULT_QUIET_END_MINUTES = 8 * 60
        const val DEFAULT_MIN_BATTERY_PERCENT = 20
        const val DEFAULT_DAILY_BUDGET = 5
        const val MIN_DAILY_BUDGET = 1
        const val MAX_DAILY_BUDGET = 30
        const val DEFAULT_PERIODIC_CHECKIN_INTERVAL_MINUTES = 180
        const val MINUTES_PER_DAY = 24 * 60

        val INTERVAL_PRESETS_MINUTES = listOf(30, 60, 120)
    }
}

@Serializable
enum class LocalHeartbeatScheduleMode {
    NONE,
    EXACT_ALARM,
    WORK_MANAGER_FALLBACK,
}

@Serializable
enum class LocalHeartbeatDecisionCode {
    SILENT_NO_WORK,
    EXECUTED,
    SKIPPED_DISABLED,
    SKIPPED_QUIET_HOURS,
    SKIPPED_LOW_BATTERY,
    SKIPPED_NO_NETWORK,
    SKIPPED_DAILY_BUDGET,
    EXECUTION_FAILED,
}

@Serializable
data class LocalHeartbeatRuntimeState(
    val lastHeartbeatAtMs: Long? = null,
    val lastDecision: LocalHeartbeatDecisionCode? = null,
    val lastTriggeredAtMs: Long? = null,
    val lastPeriodicCheckInAtMs: Long? = null,
    val lastSummary: String? = null,
    val budgetDateIso: String = "",
    val budgetUsedToday: Int = 0,
    val nextScheduledAtMs: Long? = null,
    val scheduleMode: LocalHeartbeatScheduleMode = LocalHeartbeatScheduleMode.NONE,
    val heartbeatConversationId: String = Uuid.random().toString(),
) {
    fun effectiveBudgetUsedOn(dateIso: String): Int =
        if (budgetDateIso == dateIso) budgetUsedToday.coerceAtLeast(0) else 0
}

@Serializable
data class LocalHeartbeatSnapshot(
    val config: LocalHeartbeatConfig = LocalHeartbeatConfig(),
    val state: LocalHeartbeatRuntimeState = LocalHeartbeatRuntimeState(),
)

fun formatMinutesAsHHmm(minutes: Int): String {
    val clamped = minutes.coerceIn(0, LocalHeartbeatConfig.MINUTES_PER_DAY - 1)
    return "%02d:%02d".format(clamped / 60, clamped % 60)
}

fun parseHHmmToMinutes(raw: String): Int? {
    val match = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(raw.trim()) ?: return null
    val hour = match.groupValues[1].toIntOrNull() ?: return null
    val minute = match.groupValues[2].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour * 60 + minute
}

fun isWithinQuietHours(
    nowMinutes: Int,
    startMinutes: Int,
    endMinutes: Int,
): Boolean {
    if (startMinutes == endMinutes) return false
    return if (startMinutes < endMinutes) {
        nowMinutes in startMinutes until endMinutes
    } else {
        // Cross-midnight window, e.g. 23:00 -> 08:00
        nowMinutes >= startMinutes || nowMinutes < endMinutes
    }
}
