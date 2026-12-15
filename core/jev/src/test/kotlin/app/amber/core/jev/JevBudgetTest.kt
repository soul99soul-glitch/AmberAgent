package app.amber.core.jev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JevBudgetTest {
    private fun store() = object : JevUsageStore {
        private val values = mutableMapOf<String, JevDailyUsage>()

        override fun load(dayKey: String): JevDailyUsage = values[dayKey] ?: JevDailyUsage()

        override fun store(dayKey: String, usage: JevDailyUsage) {
            values[dayKey] = usage
        }
    }

    @Test
    fun ordinaryBudgetDoesNotStarvePhonePurposes() {
        val budget = JevBudget(store(), clock = { 0L })

        repeat(JevLimits.PER_RUN_MAX_REQUESTS) {
            assertTrue(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.MEMORY_RECALL))
        }
        assertFalse(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.MEMORY_RECALL))
        assertTrue(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.PHONE_ACTIONS))

        assertEquals(JevLimits.PER_RUN_MAX_REQUESTS + 1, budget.runUsage("run-1").requests)
    }

    @Test
    fun screenAutomationHasItsOwnRequestAndStateCeilings() {
        val budget = JevBudget(store(), clock = { 0L })

        repeat(JevBudget.PHONE_MAX_REQUESTS) {
            assertTrue(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.PHONE_ACTIONS))
        }
        assertFalse(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.PHONE_ACTIONS))

        val stateBudget = JevBudget(store(), clock = { 0L })
        val requestBytes = 64 * 1024L
        repeat(JevBudget.PHONE_MAX_STATE_BYTES / requestBytes.toInt()) {
            assertTrue(stateBudget.consume("run-2", bodyBytes = requestBytes, purpose = JevPurpose.PHONE_VERIFICATION))
        }
        assertFalse(stateBudget.consume("run-2", bodyBytes = 1, purpose = JevPurpose.PHONE_ACTIONS))
    }

    @Test
    fun dailyBudgetIsSharedAcrossPurposes() {
        val budget = JevBudget(store(), clock = { 0L })

        assertTrue(
            budget.consume(
                runKey = null,
                requestCount = JevLimits.DAILY_MAX_REQUESTS,
                bodyBytes = 0,
                purpose = JevPurpose.PHONE_VERIFICATION,
            ),
        )
        assertFalse(budget.consume(null, bodyBytes = 1, purpose = JevPurpose.MEMORY_RECALL))
        assertEquals(JevLimits.DAILY_MAX_REQUESTS, budget.dailyUsage().requests)
    }

    @Test
    fun phoneVerificationAndActionsShareOneBucket() {
        val budget = JevBudget(store(), clock = { 0L })
        val half = JevBudget.PHONE_MAX_REQUESTS / 2
        repeat(half) {
            assertTrue(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.PHONE_VERIFICATION))
        }
        repeat(JevBudget.PHONE_MAX_REQUESTS - half) {
            assertTrue(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.PHONE_ACTIONS))
        }
        assertFalse(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.PHONE_VERIFICATION))
        assertFalse(budget.consume("run-1", bodyBytes = 1, purpose = JevPurpose.PHONE_ACTIONS))
    }

    @Test
    fun geminiDecisionsRelaxesPhoneStateBudgetWithoutRelaxingTypesafe() {
        val typesafeBudget = JevBudget(store(), clock = { 0L })
        assertTrue(typesafeBudget.consume("run-ts", bodyBytes = JevBudget.PHONE_MAX_STATE_BYTES.toLong(), purpose = JevPurpose.PHONE_ACTIONS, apiMode = JevApiMode.TYPESAFE))
        assertFalse(typesafeBudget.consume("run-ts", bodyBytes = 1, purpose = JevPurpose.PHONE_ACTIONS, apiMode = JevApiMode.TYPESAFE))

        val geminiBudget = JevBudget(store(), clock = { 0L })
        assertTrue(geminiBudget.consume("run-gem", bodyBytes = JevBudget.PHONE_MAX_STATE_BYTES.toLong(), purpose = JevPurpose.PHONE_ACTIONS, apiMode = JevApiMode.GEMINI_DECISIONS))
        assertTrue(geminiBudget.consume("run-gem", bodyBytes = 512 * 1024L, purpose = JevPurpose.PHONE_ACTIONS, apiMode = JevApiMode.GEMINI_DECISIONS))
    }
}
