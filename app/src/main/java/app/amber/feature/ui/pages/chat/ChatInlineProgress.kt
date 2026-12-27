package app.amber.feature.ui.pages.chat

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.core.service.LOCAL_REPLY_PROGRESS
import app.amber.core.service.VIRTUAL_SCREEN_EXECUTOR
import app.amber.core.service.deriveLocalTaskSingleLineProgress
import app.amber.core.service.sanitizeSingleLineStatusText
import app.amber.feature.macgateway.CloudDialogueUiState
import app.amber.feature.macgateway.CloudInputDisposition
import app.amber.feature.macgateway.CloudSubmissionKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

// A missing update means idle. An active turn can have no label between events.
internal data class InlineProgress(val text: String? = null, val writing: Boolean = false)

internal fun UIMessage.inlineAssistantProgress(): InlineProgress? {
    if (role != MessageRole.ASSISTANT || syncOrigin != null) return null
    // Only project the phase. The renderer alone decides which prose has committed.
    val progress = deriveLocalTaskSingleLineProgress(this) ?: return null
    return if (progress == LOCAL_REPLY_PROGRESS) InlineProgress(writing = true) else InlineProgress(progress)
}

internal fun CloudDialogueUiState.inlineTaskProgress(
    conversationId: String,
    remote: Boolean,
    segmented: Boolean,
): InlineProgress? {
    val tasks = activeTasksForConversation(conversationId)
    // The gateway publishes newest first, while local tasks are in creation order.
    val task = if (remote && segmented) tasks.firstOrNull()
        else tasks.lastOrNull { remote || it.executorKind != VIRTUAL_SCREEN_EXECUTOR }
    if (task == null) {
        // ack:* is nonterminal and may arrive before the first work item is registered.
        val awaitingReply = remote && segmented && submissions.any {
            it.conversationId == conversationId && it.kind == CloudSubmissionKind.MESSAGE &&
                it.state == CloudInputDisposition.RECEIVED && it.eventId != null &&
                it.workItemIds.isEmpty() && it.finalReplyRef == null && it.error == null &&
                !it.outcomeUnknown && it.voiceCallId == null && !it.backgroundContinuation
        }
        return if (awaitingReply) InlineProgress(writing = true) else null
    }
    val status = sanitizeSingleLineStatusText(task.progressText)
    if (!segmented) return status?.let { InlineProgress(it) }
    if (status == null || status == LOCAL_REPLY_PROGRESS || status.startsWith("{") || status.startsWith("[")) {
        return InlineProgress(writing = true)
    }
    return InlineProgress(status)
}

internal fun resolveInlineProgress(
    loading: Boolean,
    processing: String?,
    task: InlineProgress?,
    living: String?,
    assistant: InlineProgress?,
): InlineProgress? {
    if (!loading) return task
    sanitizeSingleLineStatusText(processing)?.let { return InlineProgress(it) }
    if (assistant?.text != null) return assistant
    return task ?: assistant ?: InlineProgress(sanitizeSingleLineStatusText(living))
}

internal suspend fun Flow<InlineProgress?>.collectPacedInlineProgress(
    fallback: () -> String,
    writingLines: () -> Array<String>,
    clockMs: () -> Long,
    minIntervalMs: Long,
    display: (String?) -> Unit,
) {
    var pacer = InlineStatusPacerState()
    var wasWriting = false
    // Token arrivals must neither postpone a transition nor restart the writing timer.
    distinctUntilChanged().collectLatest { progress ->
        val writing = progress?.writing == true
        val interruptWriting = wasWriting && progress?.text != null
        wasWriting = writing
        var index = 0
        do {
            val text = if (writing) writingLines()[index] else progress?.text
            pacer = pacer.reduceInput(
                active = progress != null,
                rawStatus = text,
                fallbackStatus = fallback(),
                nowMs = clockMs(),
                minIntervalMs = if (interruptWriting) 0L else minIntervalMs,
            )
            if (progress == null) return@collectLatest
            display(pacer.displayedText)
            while (pacer.pendingText != null) {
                delay(pacer.nextUpdateDelayMs(clockMs(), minIntervalMs) ?: break)
                pacer = pacer.reduceTimerElapsed(clockMs(), minIntervalMs)
                display(pacer.displayedText)
            }
            if (!writing) break
            delay(9_000L)
            index = (index + 1) % writingLines().size
        } while (true)
    }
}
