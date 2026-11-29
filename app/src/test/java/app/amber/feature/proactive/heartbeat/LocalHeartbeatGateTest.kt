package app.amber.feature.proactive.heartbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun tickInput(now: Long, snapshot: LocalHeartbeatSnapshot) = LocalHeartbeatGateInput(
        config = snapshot.config,
        state = snapshot.state,
        nowEpochMs = now,
        zoneId = zone,
        batteryPercent = 85,
        isCharging = false,
        isNetworkAvailable = true,
        dueCronTaskIds = emptyList(),
    )

    @Test
    fun `overlapping wakes and a failed check-in spend one trigger and respect the interval`() = runTest {
        val config = baseConfig(periodicCheckInEnabled = true, periodicCheckInPrompt = "Check pending items")
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage(LocalHeartbeatSnapshot(config)))
        val now = epochAt(2026, 11, 29, 10, 0)
        val input = tickInput(now, store.readSnapshot())
        val claims = List(2) { async { store.reserveTrigger(input, periodicCheckIn = true) } }.awaitAll()
        assertEquals(1, claims.count { it != null })
        store.recordTick(now, LocalHeartbeatDecisionCode.EXECUTION_FAILED, "timeout")
        val state = store.readSnapshot().state
        assertEquals(1, state.budgetUsedToday)
        assertEquals(now, state.lastPeriodicCheckInAtMs)
        assertEquals("timeout", state.lastSummary)
        val next = input.copy(nowEpochMs = epochAt(2026, 11, 29, 11, 0), state = state)
        assertTrue(LocalHeartbeatGate.evaluate(next) is LocalHeartbeatGateDecision.SilentNoWork)
        assertNull(store.reserveTrigger(next, periodicCheckIn = true))
    }

    @Test
    fun `competing dispatches cannot overspend or overwrite the new day on completion`() = runTest {
        val config = baseConfig(dailyBudget = 1, quietHoursEnabled = false)
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage(LocalHeartbeatSnapshot(config)))
        val first = tickInput(epochAt(2026, 11, 29, 23, 59), store.readSnapshot()).copy(dueCronTaskIds = listOf("one"))
        val claim = requireNotNull(store.reserveTrigger(first, periodicCheckIn = false))
        assertNull(store.reserveTrigger(first, periodicCheckIn = false))
        store.releaseUndispatchedTrigger(claim.state.budgetDateIso)
        assertEquals(0, store.readSnapshot().state.budgetUsedToday)
        requireNotNull(store.reserveTrigger(first, periodicCheckIn = false))
        val second = first.copy(nowEpochMs = epochAt(2026, 11, 30, 0, 0))
        requireNotNull(store.reserveTrigger(second, periodicCheckIn = false))
        store.recordTick(first.nowEpochMs, LocalHeartbeatDecisionCode.EXECUTED, "Dispatched")
        store.releaseUndispatchedTrigger(claim.state.budgetDateIso)
        val state = store.readSnapshot().state
        assertEquals("2026-11-30", state.budgetDateIso)
        assertEquals(1, state.budgetUsedToday)
    }

    @Test
    fun `turning off the switch after preflight vetoes model admission`() = runTest {
        val config = baseConfig(periodicCheckInEnabled = true, periodicCheckInPrompt = "Check pending items")
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage(LocalHeartbeatSnapshot(config)))
        val input = tickInput(epochAt(2026, 11, 29, 10, 0), store.readSnapshot())
        assertTrue(LocalHeartbeatGate.evaluate(input) is LocalHeartbeatGateDecision.Execute)
        store.updateConfig { it.copy(enabled = false) }
        assertNull(store.reserveTrigger(input, periodicCheckIn = true))
        assertEquals(0, store.readSnapshot().state.budgetUsedToday)
    }

    @Test
    fun `foreground denial permits bounded work but cancellation propagates`() = runTest {
        val denied = SecurityException("background service denied")
        var observed: Throwable? = null
        tryProactiveForeground({ throw denied }, { observed = it })
        assertEquals(denied, observed)
        val cancelled = CancellationException("stopped by WorkManager")
        val thrown = runCatching { tryProactiveForeground({ throw cancelled }, { error("unexpected denial") }) }
        assertEquals(cancelled, thrown.exceptionOrNull())
    }
}
