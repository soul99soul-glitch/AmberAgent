package app.amber.feature.proactive.heartbeat

import java.time.Instant
import java.time.ZoneId

enum class LocalHeartbeatSkipReason {
    DISABLED,
    QUIET_HOURS,
    LOW_BATTERY,
    NO_NETWORK,
    DAILY_BUDGET_EXHAUSTED,
}

data class LocalHeartbeatGateInput(
    val config: LocalHeartbeatConfig,
    val state: LocalHeartbeatRuntimeState,
    val nowEpochMs: Long,
    val zoneId: ZoneId,
    val batteryPercent: Int,
    val isCharging: Boolean,
    val isNetworkAvailable: Boolean,
    val dueCronTaskIds: List<String>,
    val hasPendingLocalCondition: Boolean = false,
)

sealed interface LocalHeartbeatGateDecision {
    val budgetDateIso: String
    val decisionCode: LocalHeartbeatDecisionCode

    data class Skip(
        val reason: LocalHeartbeatSkipReason,
        override val budgetDateIso: String,
    ) : LocalHeartbeatGateDecision {
        override val decisionCode: LocalHeartbeatDecisionCode = when (reason) {
            LocalHeartbeatSkipReason.DISABLED -> LocalHeartbeatDecisionCode.SKIPPED_DISABLED
            LocalHeartbeatSkipReason.QUIET_HOURS -> LocalHeartbeatDecisionCode.SKIPPED_QUIET_HOURS
            LocalHeartbeatSkipReason.LOW_BATTERY -> LocalHeartbeatDecisionCode.SKIPPED_LOW_BATTERY
            LocalHeartbeatSkipReason.NO_NETWORK -> LocalHeartbeatDecisionCode.SKIPPED_NO_NETWORK
            LocalHeartbeatSkipReason.DAILY_BUDGET_EXHAUSTED -> LocalHeartbeatDecisionCode.SKIPPED_DAILY_BUDGET
        }
    }

    data class SilentNoWork(
        override val budgetDateIso: String,
    ) : LocalHeartbeatGateDecision {
        override val decisionCode: LocalHeartbeatDecisionCode = LocalHeartbeatDecisionCode.SILENT_NO_WORK
    }

    data class Execute(
        val dueCronTaskIds: List<String>,
        val runPeriodicCheckIn: Boolean,
        val hasPendingLocalCondition: Boolean,
        val effectiveBudgetUsedToday: Int,
        val remainingBudgetToday: Int,
        override val budgetDateIso: String,
    ) : LocalHeartbeatGateDecision {
        override val decisionCode: LocalHeartbeatDecisionCode = LocalHeartbeatDecisionCode.EXECUTED
    }
}

/**
 * Pure zero-token preflight gate for Android L1 self-driven local heartbeat.
 *
 * All six checks execute purely on-device with zero LLM cost. If no due task,
 * due periodic check-in, or local pending condition exists, returns [LocalHeartbeatGateDecision.SilentNoWork]
 * so the worker exits silently without waking any model or foreground service.
 */
object LocalHeartbeatGate {
    fun evaluate(input: LocalHeartbeatGateInput): LocalHeartbeatGateDecision {
        val config = input.config.normalized()
        val zonedNow = Instant.ofEpochMilli(input.nowEpochMs).atZone(input.zoneId)
        val todayIso = zonedNow.toLocalDate().toString()

        // 1. Master switch must be enabled.
        if (!config.enabled) {
            return LocalHeartbeatGateDecision.Skip(
                reason = LocalHeartbeatSkipReason.DISABLED,
                budgetDateIso = todayIso,
            )
        }

        // 2. Quiet hours gate (defaults to 23:00 - 08:00).
        val nowMinutes = zonedNow.hour * 60 + zonedNow.minute
        if (config.quietHoursEnabled &&
            isWithinQuietHours(nowMinutes, config.quietStartMinutes, config.quietEndMinutes)
        ) {
            return LocalHeartbeatGateDecision.Skip(
                reason = LocalHeartbeatSkipReason.QUIET_HOURS,
                budgetDateIso = todayIso,
            )
        }

        // 3. Battery & charging protection gate.
        val batteryTooLow = !input.isCharging && input.batteryPercent < config.minBatteryPercent
        val chargingRequiredAndMissing = config.requireCharging && !input.isCharging
        if (batteryTooLow || chargingRequiredAndMissing) {
            return LocalHeartbeatGateDecision.Skip(
                reason = LocalHeartbeatSkipReason.LOW_BATTERY,
                budgetDateIso = todayIso,
            )
        }

        // 4. Network availability gate.
        if (!input.isNetworkAvailable) {
            return LocalHeartbeatGateDecision.Skip(
                reason = LocalHeartbeatSkipReason.NO_NETWORK,
                budgetDateIso = todayIso,
            )
        }

        // 5. Daily proactive budget gate (automatically resets on local day boundary).
        val usedToday = input.state.effectiveBudgetUsedOn(todayIso)
        if (usedToday >= config.dailyBudget) {
            return LocalHeartbeatGateDecision.Skip(
                reason = LocalHeartbeatSkipReason.DAILY_BUDGET_EXHAUSTED,
                budgetDateIso = todayIso,
            )
        }

        // 6. Zero-token work presence gate: never invoke an LLM when there is nothing due.
        val periodicCheckInDue = isPeriodicCheckInDue(
            config = config,
            state = input.state,
            nowEpochMs = input.nowEpochMs,
        )
        if (input.dueCronTaskIds.isEmpty() && !periodicCheckInDue && !input.hasPendingLocalCondition) {
            return LocalHeartbeatGateDecision.SilentNoWork(budgetDateIso = todayIso)
        }

        val remaining = (config.dailyBudget - usedToday).coerceAtLeast(0)
        return LocalHeartbeatGateDecision.Execute(
            dueCronTaskIds = input.dueCronTaskIds.distinct(),
            runPeriodicCheckIn = periodicCheckInDue,
            hasPendingLocalCondition = input.hasPendingLocalCondition,
            effectiveBudgetUsedToday = usedToday,
            remainingBudgetToday = remaining,
            budgetDateIso = todayIso,
        )
    }

    internal fun isPeriodicCheckInDue(
        config: LocalHeartbeatConfig,
        state: LocalHeartbeatRuntimeState,
        nowEpochMs: Long,
    ): Boolean {
        if (!config.periodicCheckInEnabled || config.periodicCheckInPrompt.isBlank()) {
            return false
        }
        val lastRunAt = state.lastPeriodicCheckInAtMs ?: return true
        val intervalMs = config.periodicCheckInIntervalMinutes * 60_000L
        return nowEpochMs - lastRunAt >= intervalMs
    }
}
