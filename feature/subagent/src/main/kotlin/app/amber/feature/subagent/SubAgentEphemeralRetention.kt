package app.amber.feature.subagent

import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks lightweight `ephemeral` subagent runs and protects transcripts from
 * premature cleanup whenever the user is viewing them, the report is long,
 * a decision/followup is pending, or child descendants exist.
 */
object SubAgentEphemeralRetention {
    const val EPHEMERAL_INLINE_MAX_CHARS = 2_000

    private val ephemeralIds = ConcurrentHashMap.newKeySet<String>()
    private val visibleTranscriptCounts = ConcurrentHashMap<String, Int>()

    fun markEphemeral(runId: String) {
        val key = runId.trim().lowercase()
        if (key.isNotEmpty()) ephemeralIds.add(key)
    }

    fun isEphemeral(runId: String): Boolean {
        val key = runId.trim().lowercase()
        return key.isNotEmpty() && ephemeralIds.contains(key)
    }

    fun clearEphemeral(runId: String) {
        val key = runId.trim().lowercase()
        if (key.isNotEmpty()) ephemeralIds.remove(key)
    }

    fun setTranscriptVisible(runId: String, visible: Boolean) {
        val key = runId.trim().lowercase()
        if (key.isEmpty()) return
        visibleTranscriptCounts.compute(key) { _, current ->
            val count = (current ?: 0) + if (visible) 1 else -1
            if (count > 0) count else null
        }
    }

    fun isTranscriptVisible(runId: String): Boolean {
        val key = runId.trim().lowercase()
        return key.isNotEmpty() && (visibleTranscriptCounts[key] ?: 0) > 0
    }

    internal fun needsDecisionOrFollowup(displayText: String, result: SubAgentResult): Boolean {
        if (result.recommendedNextSteps.any {
                it.contains("决策") || it.contains("拍板") || it.contains("确认") ||
                    it.contains("跟进") || it.contains("decision", ignoreCase = true)
            }
        ) return true
        return sequenceOf(displayText, result.summary).any { report ->
            report.lineSequence().any { rawLine ->
                val line = rawLine.trimStart(' ', '\t', '#', '>', '*', '-', '`').lowercase()
                decisionMarkers.any { line.startsWith(it) }
            }
        }
    }

    private val decisionMarkers = listOf(
        "[待拍板]", "【待拍板】", "待拍板", "等待拍板", "需用户拍板", "请确认下一步",
        "需要你决定", "待跟进", "待用户确认", "[needs_decision]", "awaiting_decision",
    )

    /**
     * Evaluates whether a completed ephemeral run's temporary transcript artifact
     * can be safely cleaned up after its full report has been durably persisted.
     */
    fun canSafelyCleanUpAfterDelivery(
        runId: String,
        executionMode: SubAgentExecutionMode,
        status: SubAgentRunStatus,
        displayTextLength: Int,
        hasQueuedOrPendingFollowup: Boolean,
        hasChildDescendants: Boolean,
        requiresDecision: Boolean,
    ): Boolean {
        if (executionMode != SubAgentExecutionMode.EPHEMERAL) return false
        if (!isEphemeral(runId)) return false
        if (status != SubAgentRunStatus.COMPLETED) return false
        if (displayTextLength > EPHEMERAL_INLINE_MAX_CHARS) return false
        if (isTranscriptVisible(runId)) return false
        if (hasQueuedOrPendingFollowup) return false
        if (hasChildDescendants) return false
        if (requiresDecision) return false
        return true
    }

    fun resetForTesting() {
        ephemeralIds.clear()
        visibleTranscriptCounts.clear()
    }
}
