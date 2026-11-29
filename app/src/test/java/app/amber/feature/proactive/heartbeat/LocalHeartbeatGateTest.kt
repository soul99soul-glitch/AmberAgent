package app.amber.feature.proactive.heartbeat

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class LocalHeartbeatGateTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun epochAt(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun baseConfig(
        enabled: Boolean = true,
        quietHoursEnabled: Boolean = true,
        quietStartMinutes: Int = 23 * 60,
        quietEndMinutes: Int = 8 * 60,
        minBatteryPercent: Int = 20,
        requireCharging: Boolean = false,
        dailyBudget: Int = 5,
        periodicCheckInEnabled: Boolean = false,
        periodicCheckInPrompt: String = "",
        periodicCheckInIntervalMinutes: Int = 180,
    ) = LocalHeartbeatConfig(
        enabled = enabled,
        quietHoursEnabled = quietHoursEnabled,
        quietStartMinutes = quietStartMinutes,
        quietEndMinutes = quietEndMinutes,
        minBatteryPercent = minBatteryPercent,
        requireCharging = requireCharging,
        dailyBudget = dailyBudget,
        periodicCheckInEnabled = periodicCheckInEnabled,
        periodicCheckInPrompt = periodicCheckInPrompt,
        periodicCheckInIntervalMinutes = periodicCheckInIntervalMinutes,
    )

    @Test
    fun `disabled master switch skips immediately`() {
        val decision = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(enabled = false),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 10, 0),
                zoneId = zone,
                batteryPercent = 80,
                isCharging = true,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertTrue(decision is LocalHeartbeatGateDecision.Skip)
        assertEquals(LocalHeartbeatSkipReason.DISABLED, (decision as LocalHeartbeatGateDecision.Skip).reason)
    }

    @Test
    fun `quiet hours cross-midnight skips 23_30 and 07_59 but allows 08_00 and 22_59`() {
        val lateNight = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 23, 30),
                zoneId = zone,
                batteryPercent = 90,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertEquals(
            LocalHeartbeatSkipReason.QUIET_HOURS,
            (lateNight as LocalHeartbeatGateDecision.Skip).reason,
        )

        val earlyMorning = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 7, 59),
                zoneId = zone,
                batteryPercent = 90,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertEquals(
            LocalHeartbeatSkipReason.QUIET_HOURS,
            (earlyMorning as LocalHeartbeatGateDecision.Skip).reason,
        )

        val morningBoundary = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 8, 0),
                zoneId = zone,
                batteryPercent = 90,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertTrue(morningBoundary is LocalHeartbeatGateDecision.Execute)

        val beforeQuiet = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 22, 59),
                zoneId = zone,
                batteryPercent = 90,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertTrue(beforeQuiet is LocalHeartbeatGateDecision.Execute)
    }

    @Test
    fun `low battery skips when unplugged but executes when charging`() {
        val lowBatteryUnplugged = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(minBatteryPercent = 20),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 14, 0),
                zoneId = zone,
                batteryPercent = 19,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertEquals(
            LocalHeartbeatSkipReason.LOW_BATTERY,
            (lowBatteryUnplugged as LocalHeartbeatGateDecision.Skip).reason,
        )

        val lowBatteryCharging = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(minBatteryPercent = 20),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 14, 0),
                zoneId = zone,
                batteryPercent = 15,
                isCharging = true,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertTrue(lowBatteryCharging is LocalHeartbeatGateDecision.Execute)

        val requireChargingUnplugged = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(requireCharging = true),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 14, 0),
                zoneId = zone,
                batteryPercent = 95,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertEquals(
            LocalHeartbeatSkipReason.LOW_BATTERY,
            (requireChargingUnplugged as LocalHeartbeatGateDecision.Skip).reason,
        )
    }

    @Test
    fun `offline device skips before touching budget or model`() {
        val decision = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 14, 0),
                zoneId = zone,
                batteryPercent = 80,
                isCharging = false,
                isNetworkAvailable = false,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertEquals(
            LocalHeartbeatSkipReason.NO_NETWORK,
            (decision as LocalHeartbeatGateDecision.Skip).reason,
        )
    }

    @Test
    fun `no due tasks and no check-in exits silently with zero token cost`() {
        val decision = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(periodicCheckInEnabled = false),
                state = LocalHeartbeatRuntimeState(),
                nowEpochMs = epochAt(2026, 11, 29, 14, 0),
                zoneId = zone,
                batteryPercent = 80,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = emptyList(),
                hasPendingLocalCondition = false,
            ),
        )
        assertTrue(decision is LocalHeartbeatGateDecision.SilentNoWork)
        assertEquals(LocalHeartbeatDecisionCode.SILENT_NO_WORK, decision.decisionCode)
    }

    @Test
    fun `daily budget blocks same day when exhausted and resets across midnight`() {
        val sameDayExhausted = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(dailyBudget = 5),
                state = LocalHeartbeatRuntimeState(
                    budgetDateIso = "2026-11-29",
                    budgetUsedToday = 5,
                ),
                nowEpochMs = epochAt(2026, 11, 29, 16, 0),
                zoneId = zone,
                batteryPercent = 80,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertEquals(
            LocalHeartbeatSkipReason.DAILY_BUDGET_EXHAUSTED,
            (sameDayExhausted as LocalHeartbeatGateDecision.Skip).reason,
        )

        val nextDayReset = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = baseConfig(dailyBudget = 5),
                state = LocalHeartbeatRuntimeState(
                    budgetDateIso = "2026-11-29",
                    budgetUsedToday = 5,
                ),
                nowEpochMs = epochAt(2026, 11, 30, 9, 0),
                zoneId = zone,
                batteryPercent = 80,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = listOf("task-1"),
            ),
        )
        assertTrue(nextDayReset is LocalHeartbeatGateDecision.Execute)
        val exec = nextDayReset as LocalHeartbeatGateDecision.Execute
        assertEquals("2026-11-30", exec.budgetDateIso)
        assertEquals(0, exec.effectiveBudgetUsedToday)
        assertEquals(5, exec.remainingBudgetToday)
    }

    @Test
    fun `periodic check-in respects interval and store tracks budget deduction and cross-day reset`() = runTest {
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage())
        val t1 = epochAt(2026, 11, 29, 10, 0)
        val config = baseConfig(
            periodicCheckInEnabled = true,
            periodicCheckInPrompt = "Check pending items",
            periodicCheckInIntervalMinutes = 180,
        )

        val firstDecision = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = config,
                state = store.readSnapshot().state,
                nowEpochMs = t1,
                zoneId = zone,
                batteryPercent = 85,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = emptyList(),
            ),
        )
        assertTrue(firstDecision is LocalHeartbeatGateDecision.Execute)
        assertTrue((firstDecision as LocalHeartbeatGateDecision.Execute).runPeriodicCheckIn)

        store.recordExecutionOutcome(
            nowEpochMs = t1,
            budgetDateIso = "2026-11-29",
            succeeded = true,
            consumedBudgetDelta = 1,
            periodicCheckInRan = true,
            summary = "Checked ok",
        )
        assertEquals(1, store.readSnapshot().state.budgetUsedToday)

        // 1 hour later: periodic check-in is not due yet -> zero-token silent exit
        val oneHourLater = epochAt(2026, 11, 29, 11, 0)
        val midDecision = LocalHeartbeatGate.evaluate(
            LocalHeartbeatGateInput(
                config = config,
                state = store.readSnapshot().state,
                nowEpochMs = oneHourLater,
                zoneId = zone,
                batteryPercent = 85,
                isCharging = false,
                isNetworkAvailable = true,
                dueCronTaskIds = emptyList(),
            ),
        )
        assertTrue(midDecision is LocalHeartbeatGateDecision.SilentNoWork)

        // Next day: recording a new execution resets the counter from 0 -> 1
        val nextDay = epochAt(2026, 11, 30, 10, 0)
        store.recordExecutionOutcome(
            nowEpochMs = nextDay,
            budgetDateIso = "2026-11-30",
            succeeded = true,
            consumedBudgetDelta = 1,
            periodicCheckInRan = true,
            summary = "Day 2",
        )
        val afterReset = store.readSnapshot().state
        assertEquals("2026-11-30", afterReset.budgetDateIso)
        assertEquals(1, afterReset.budgetUsedToday)
        assertFalse(afterReset.lastSummary.isNullOrBlank())
    }
}
