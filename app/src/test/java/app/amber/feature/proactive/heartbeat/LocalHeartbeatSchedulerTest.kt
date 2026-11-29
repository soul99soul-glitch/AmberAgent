package app.amber.feature.proactive.heartbeat

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalHeartbeatSchedulerTest {

    private class FakeAlarmOps(
        var failWithSecurityException: Boolean = false,
    ) : LocalHeartbeatAlarmOperations {
        val scheduledTriggers = mutableListOf<Long>()
        var cancelCount = 0

        override fun scheduleExact(triggerAtEpochMs: Long) {
            if (failWithSecurityException) {
                throw SecurityException("Exact alarm denied")
            }
            scheduledTriggers += triggerAtEpochMs
        }

        override fun cancel() {
            cancelCount++
        }
    }

    private class FakeWorkOps : LocalHeartbeatWorkOperations {
        val fallbackDelays = mutableListOf<Long>()
        var cancelFallbackCount = 0
        val immediateReasons = mutableListOf<String>()

        override fun scheduleDelayedFallback(delayMs: Long) {
            fallbackDelays += delayMs
        }

        override fun cancelFallback() {
            cancelFallbackCount++
        }

        override fun enqueueImmediateTick(reason: String) {
            immediateReasons += reason
        }
    }

    @Test
    fun `enabled heartbeat uses exact alarm when permitted and cancels fallback work`() = runTest {
        var now = 1_000_000L
        val store = LocalHeartbeatStore(
            InMemoryLocalHeartbeatStorage(
                LocalHeartbeatSnapshot(
                    config = LocalHeartbeatConfig(enabled = true, intervalMinutes = 60),
                ),
            ),
        )
        val alarms = FakeAlarmOps()
        val works = FakeWorkOps()
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = alarms,
            workOperations = works,
            exactAlarmAllowed = { true },
            nowProvider = { now },
        )

        val outcome = scheduler.syncSchedule()

        assertEquals(LocalHeartbeatScheduleMode.EXACT_ALARM, outcome.mode)
        assertEquals(now + 60 * 60_000L, outcome.nextTriggerAtEpochMs)
        assertEquals(listOf(now + 60 * 60_000L), alarms.scheduledTriggers)
        assertEquals(1, works.cancelFallbackCount)
        assertEquals(emptyList<Long>(), works.fallbackDelays)
        assertEquals(LocalHeartbeatScheduleMode.EXACT_ALARM, store.readSnapshot().state.scheduleMode)
    }

    @Test
    fun `missing exact alarm permission gracefully falls back to WorkManager without crashing`() = runTest {
        val now = 2_000_000L
        val store = LocalHeartbeatStore(
            InMemoryLocalHeartbeatStorage(
                LocalHeartbeatSnapshot(
                    config = LocalHeartbeatConfig(enabled = true, intervalMinutes = 30),
                ),
            ),
        )
        val alarms = FakeAlarmOps()
        val works = FakeWorkOps()
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = alarms,
            workOperations = works,
            exactAlarmAllowed = { false },
            nowProvider = { now },
        )

        val outcome = scheduler.syncSchedule()

        assertEquals(LocalHeartbeatScheduleMode.WORK_MANAGER_FALLBACK, outcome.mode)
        assertEquals(now + 30 * 60_000L, outcome.nextTriggerAtEpochMs)
        assertEquals(emptyList<Long>(), alarms.scheduledTriggers)
        assertEquals(1, alarms.cancelCount)
        assertEquals(listOf(30 * 60_000L), works.fallbackDelays)
        assertEquals(LocalHeartbeatScheduleMode.WORK_MANAGER_FALLBACK, store.readSnapshot().state.scheduleMode)
    }

    @Test
    fun `exact alarm SecurityException degrades gracefully to WorkManager fallback`() = runTest {
        val now = 3_000_000L
        val store = LocalHeartbeatStore(
            InMemoryLocalHeartbeatStorage(
                LocalHeartbeatSnapshot(
                    config = LocalHeartbeatConfig(enabled = true, intervalMinutes = 120),
                ),
            ),
        )
        val alarms = FakeAlarmOps(failWithSecurityException = true)
        val works = FakeWorkOps()
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = alarms,
            workOperations = works,
            exactAlarmAllowed = { true },
            nowProvider = { now },
        )

        val outcome = scheduler.syncSchedule()

        assertEquals(LocalHeartbeatScheduleMode.WORK_MANAGER_FALLBACK, outcome.mode)
        assertEquals(listOf(120 * 60_000L), works.fallbackDelays)
        assertEquals(LocalHeartbeatScheduleMode.WORK_MANAGER_FALLBACK, store.readSnapshot().state.scheduleMode)
    }

    @Test
    fun `reboot reschedule preserves future trigger and upgrades mode when exact permission changes`() = runTest {
        var now = 4_000_000L
        var exactAllowed = false
        val store = LocalHeartbeatStore(
            InMemoryLocalHeartbeatStorage(
                LocalHeartbeatSnapshot(
                    config = LocalHeartbeatConfig(enabled = true, intervalMinutes = 60),
                ),
            ),
        )
        val alarms = FakeAlarmOps()
        val works = FakeWorkOps()
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = alarms,
            workOperations = works,
            exactAlarmAllowed = { exactAllowed },
            nowProvider = { now },
        )

        val initial = scheduler.syncSchedule()
        assertEquals(LocalHeartbeatScheduleMode.WORK_MANAGER_FALLBACK, initial.mode)
        val savedTarget = initial.nextTriggerAtEpochMs!!

        // Simulate reboot + user granting exact alarm permission 10 minutes later
        now += 10 * 60_000L
        exactAllowed = true
        val restored = scheduler.reschedule()

        assertEquals(LocalHeartbeatScheduleMode.EXACT_ALARM, restored.mode)
        assertEquals(savedTarget, restored.nextTriggerAtEpochMs)
        assertEquals(listOf(savedTarget), alarms.scheduledTriggers)

        // Simulate reboot after the previous trigger timestamp has expired -> recomputes fresh future target
        now = savedTarget + 5_000L
        val recomputed = scheduler.reschedule()
        assertEquals(now + 60 * 60_000L, recomputed.nextTriggerAtEpochMs)
    }

    @Test
    fun `disabled heartbeat cancels alarm and fallback work`() = runTest {
        val store = LocalHeartbeatStore(
            InMemoryLocalHeartbeatStorage(
                LocalHeartbeatSnapshot(
                    config = LocalHeartbeatConfig(enabled = false, intervalMinutes = 60),
                ),
            ),
        )
        val alarms = FakeAlarmOps()
        val works = FakeWorkOps()
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = alarms,
            workOperations = works,
            exactAlarmAllowed = { true },
            nowProvider = { 5_000_000L },
        )

        val outcome = scheduler.syncSchedule()

        assertEquals(LocalHeartbeatScheduleMode.NONE, outcome.mode)
        assertNull(outcome.nextTriggerAtEpochMs)
        assertEquals(1, alarms.cancelCount)
        assertEquals(1, works.cancelFallbackCount)
        assertNull(store.readSnapshot().state.nextScheduledAtMs)
    }
}
