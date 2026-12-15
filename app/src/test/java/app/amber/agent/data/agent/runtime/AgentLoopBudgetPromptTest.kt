package app.amber.feature.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopBudgetPromptTest {
    @Test
    fun largeBudgetOnlyEntersFinalStageOnLastStep() {
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 0, maxSteps = 256))
        // No premature WARN / TIGHT countdown prompts at 12 or 6 steps remaining.
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 244, maxSteps = 256))
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 250, maxSteps = 256))
        // Second-to-last step (remaining == 2) stays open for one final verification call.
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 254, maxSteps = 256))
        assertFalse(AgentLoopBudgetPrompt.shouldHideTools(stepIndex = 254, maxSteps = 256, hasResumableTools = false))
        assertEquals("", AgentLoopBudgetPrompt.build(stepIndex = 254, maxSteps = 256))
        // Only the final step enters FINAL.
        assertEquals(AgentLoopBudgetStage.FINAL, AgentLoopBudgetPrompt.stage(stepIndex = 255, maxSteps = 256))
    }

    @Test
    fun smallBudgetKeepsAllNonFinalTurnsToolCapable() {
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 0, maxSteps = 4))
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 1, maxSteps = 4))
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 2, maxSteps = 4))
        assertFalse(AgentLoopBudgetPrompt.shouldHideTools(stepIndex = 2, maxSteps = 4, hasResumableTools = false))
        assertEquals(AgentLoopBudgetStage.FINAL, AgentLoopBudgetPrompt.stage(stepIndex = 3, maxSteps = 4))
    }

    @Test
    fun twoStepRecoveryRunKeepsFirstTurnToolCapable() {
        assertEquals(null, AgentLoopBudgetPrompt.stage(stepIndex = 0, maxSteps = 2))
        assertEquals(AgentLoopBudgetStage.FINAL, AgentLoopBudgetPrompt.stage(stepIndex = 1, maxSteps = 2))
        assertFalse(AgentLoopBudgetPrompt.shouldHideTools(stepIndex = 0, maxSteps = 2, hasResumableTools = false))
        assertTrue(AgentLoopBudgetPrompt.shouldHideTools(stepIndex = 1, maxSteps = 2, hasResumableTools = false))
    }

    @Test
    fun finalStageHidesToolsOnlyOnLastStepUnlessResumingExistingTools() {
        assertFalse(AgentLoopBudgetPrompt.shouldHideTools(stepIndex = 254, maxSteps = 256, hasResumableTools = false))
        assertTrue(AgentLoopBudgetPrompt.shouldHideTools(stepIndex = 255, maxSteps = 256, hasResumableTools = false))
        assertFalse(AgentLoopBudgetPrompt.shouldHideTools(stepIndex = 255, maxSteps = 256, hasResumableTools = true))
    }

    @Test
    fun promptIsEmptyUntilFinalStepThenEmitsNeutralWrapUp() {
        assertEquals("", AgentLoopBudgetPrompt.build(stepIndex = 0, maxSteps = 256))
        assertEquals("", AgentLoopBudgetPrompt.build(stepIndex = 244, maxSteps = 256))
        assertEquals("", AgentLoopBudgetPrompt.build(stepIndex = 250, maxSteps = 256))
        assertEquals("", AgentLoopBudgetPrompt.build(stepIndex = 254, maxSteps = 256))
        assertTrue(AgentLoopBudgetPrompt.build(stepIndex = 255, maxSteps = 256).contains("final answer"))
    }
}
