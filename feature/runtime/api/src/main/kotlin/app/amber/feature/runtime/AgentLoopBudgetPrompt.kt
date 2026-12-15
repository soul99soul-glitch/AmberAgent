package app.amber.feature.runtime

object AgentLoopBudgetPrompt {
    fun build(stepIndex: Int, maxSteps: Int): String {
        val stage = stage(stepIndex, maxSteps) ?: return ""
        return when (stage) {
            AgentLoopBudgetStage.FINAL ->
                "Final step in this run's step budget. Provide the final answer from the evidence gathered so far and explicitly note any unfinished items."
        }
    }

    fun shouldHideTools(stepIndex: Int, maxSteps: Int, hasResumableTools: Boolean): Boolean =
        !hasResumableTools && stage(stepIndex, maxSteps) == AgentLoopBudgetStage.FINAL

    fun stage(stepIndex: Int, maxSteps: Int): AgentLoopBudgetStage? {
        val remaining = remainingSteps(stepIndex, maxSteps)
        return if (remaining <= 1) AgentLoopBudgetStage.FINAL else null
    }

    private fun remainingSteps(stepIndex: Int, maxSteps: Int): Int =
        (maxSteps - stepIndex).coerceAtLeast(0)
}

enum class AgentLoopBudgetStage {
    FINAL,
}
