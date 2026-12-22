package app.amber.feature.voice

import androidx.compose.runtime.Immutable
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.voiceCallTranscriptCallId
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlin.uuid.Uuid

@Immutable
data class VoiceCallTranscriptLine(
    val messageId: Uuid,
    val role: MessageRole,
    val text: String,
    val createdAt: LocalDateTime,
)

internal fun countVoiceCallTurns(lines: List<VoiceCallTranscriptLine>): Int {
    if (lines.isEmpty()) return 0
    val userTurns = lines.count { it.role == MessageRole.USER }
    return if (userTurns > 0) userTurns else 1
}

internal fun buildVoiceCallPreviewLines(
    lines: List<VoiceCallTranscriptLine>,
    agentDisplayName: String = "Amber",
    maxLines: Int = 2,
    maxCharsPerLine: Int = 56,
): List<String> {
    if (lines.isEmpty() || maxLines <= 0) return emptyList()
    val agentLabel = agentDisplayName.trim().ifEmpty { "Amber" }
    return lines
        .asSequence()
        .mapNotNull { entry ->
            val singleLine = entry.text
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (singleLine.isEmpty()) return@mapNotNull null
            val speaker = if (entry.role == MessageRole.USER) "我" else agentLabel
            val prefix = "$speaker："
            val bodyBudget = (maxCharsPerLine - prefix.length).coerceAtLeast(12)
            val body = if (singleLine.length > bodyBudget) {
                singleLine.take(bodyBudget - 1).trimEnd() + "…"
            } else {
                singleLine
            }
            "$prefix$body"
        }
        .take(maxLines)
        .toList()
}

internal fun collectVoiceCallTranscriptLines(
    nodes: List<MessageNode>,
    callId: String,
): List<VoiceCallTranscriptLine> {
    if (callId.isBlank() || nodes.isEmpty()) return emptyList()
    val result = mutableListOf<VoiceCallTranscriptLine>()
    for (node in nodes) {
        val message = node.currentMessage
        if (message.voiceCallTranscriptCallId != callId) continue
        val text = message.parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
            .trim()
        if (text.isEmpty()) continue
        result += VoiceCallTranscriptLine(
            messageId = message.id,
            role = message.role,
            text = text,
            createdAt = message.createdAt,
        )
    }
    return result
}

/** Only the opened sheet reads the full conversation, leaving timeline paging intact. */
internal suspend fun loadVoiceCallTranscript(
    summary: UIMessageAnnotation.VoiceCallSummary,
    loadFullConversation: suspend () -> Conversation,
): List<VoiceCallTranscriptLine> = withContext(Dispatchers.Default) {
    if (summary.cascadedTranscript.isNotEmpty()) {
        summary.cascadedTranscript.map { VoiceCallTranscriptLine(it.messageId, it.role, it.text, it.createdAt) }
    } else {
        collectVoiceCallTranscriptLines(loadFullConversation().messageNodes, summary.callId)
    }
}

/**
 * Pure-Kotlin state machine for a single logical Codex Realtime voice call's spoken transcripts.
 * Keeps all deltas of a user speaking turn in one buffer (never split by item id), tags every
 * persisted spoken utterance with [UIMessageAnnotation.VoiceCallTranscript], preserves the same
 * [callId] across disconnect/reconnect, and produces the call's single [UIMessageAnnotation.VoiceCallSummary].
 */
internal class RealtimeVoiceCallTranscriptSession(
    val conversationId: Uuid,
    val callId: String = Uuid.random().toString(),
    accumulatedDurationSeconds: Int = 0,
) {
    var accumulatedDurationSeconds: Int = accumulatedDurationSeconds
        private set
    var isDelegationInFlight: Boolean = false
        private set

    private val userBuffer = StringBuilder()
    private val assistantBuffer = StringBuilder()
    private var activeUserMessageId: Uuid? = null
    private var pendingTranscriptAnchor: String? = null
    private var userTurnCompleted: Boolean = false

    val isUserBufferEmpty: Boolean
        get() = userBuffer.isEmpty()

    fun onUserTranscriptDelta(delta: String): String {
        if (delta.isEmpty()) return userBuffer.toString().takeLast(200)
        if (userBuffer.isEmpty()) {
            userTurnCompleted = false
            activeUserMessageId = null
        }
        userBuffer.append(delta)
        return userBuffer.toString().takeLast(200)
    }

    fun onUserTurnCompleted(
        transcript: String,
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
        updateTranscript: (messageId: Uuid, text: String) -> Unit,
    ): String {
        val text = transcript.trim().ifBlank { userBuffer.toString().trim() }
        userTurnCompleted = true
        val anchor = pendingTranscriptAnchor
        pendingTranscriptAnchor = null
        userBuffer.clear()
        val existingUserMsgId = activeUserMessageId
        activeUserMessageId = null
        if (text.isNotEmpty()) {
            if (existingUserMsgId != null) {
                updateTranscript(existingUserMsgId, text)
            } else {
                appendTranscript(MessageRole.USER, text, callId, anchor)
            }
        }
        return text
    }

    fun onAssistantTextDelta(delta: String): String {
        assistantBuffer.append(delta)
        return assistantBuffer.toString()
    }

    fun onAssistantTranscriptCompleted(transcript: String) {
        val trimmed = transcript.trim()
        if (trimmed.isNotEmpty()) {
            assistantBuffer.clear()
            assistantBuffer.append(trimmed)
        }
    }

    fun onAssistantTurnCompleted(
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
    ) {
        val finalText = assistantBuffer.toString().trim()
        assistantBuffer.clear()
        if (finalText.isNotEmpty()) appendTranscript(MessageRole.ASSISTANT, finalText, callId, null)
        if (!isDelegationInFlight) userTurnCompleted = false
    }

    fun onAssistantTurnFailed() {
        if (!isDelegationInFlight) assistantBuffer.clear()
    }

    fun onDelegationStarted(
        itemId: String,
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
    ) {
        if (!userTurnCompleted && pendingTranscriptAnchor == null) {
            pendingTranscriptAnchor = itemId
        }
        isDelegationInFlight = true
        val pendingUserText = userBuffer.toString().trim()
        if (activeUserMessageId == null && pendingUserText.isNotEmpty()) {
            activeUserMessageId = appendTranscript(MessageRole.USER, pendingUserText, callId, null)
        }
    }

    fun onDelegationFinished() {
        isDelegationInFlight = false
    }

    /**
     * Flushes any in-flight spoken utterance as at most one user entry and one assistant entry
     * before ending or reconnecting the transport so trailing words are neither dropped nor split.
     */
    fun flushPendingTranscripts(
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
        updateTranscript: (messageId: Uuid, text: String) -> Unit,
        preserveDelegationState: Boolean = false,
    ) {
        onUserTurnCompleted("", appendTranscript, updateTranscript)
        onAssistantTurnCompleted(appendTranscript)
        userTurnCompleted = false
        if (!preserveDelegationState) {
            isDelegationInFlight = false
        }
    }

    fun finishSegment(
        currentDurationSeconds: Int,
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
        updateTranscript: (messageId: Uuid, text: String) -> Unit,
        preserveDelegationState: Boolean = false,
    ) {
        flushPendingTranscripts(appendTranscript, updateTranscript, preserveDelegationState = preserveDelegationState)
        accumulatedDurationSeconds = maxOf(accumulatedDurationSeconds, currentDurationSeconds.coerceAtLeast(0))
    }

    fun buildSummaryAnnotation(
        totalDurationSeconds: Int,
        conversationNodes: List<MessageNode>,
        agentDisplayName: String,
        digestAvailable: Boolean? = null,
    ): UIMessageAnnotation.VoiceCallSummary? {
        val safeDuration = maxOf(accumulatedDurationSeconds, totalDurationSeconds.coerceAtLeast(0))
        val lines = collectVoiceCallTranscriptLines(conversationNodes, callId)
        if (digestAvailable == null && !VoiceCallPostCallExtractor.hasGenuineConversation(lines)) {
            return null
        }
        return UIMessageAnnotation.VoiceCallSummary(
            callId = callId,
            durationSeconds = safeDuration,
            digestStatus = digestAvailable?.let {
                VoiceCallPostCallSummarizer.initialStatus(lines, manual = false, available = it)
            },
            turnCount = countVoiceCallTurns(lines),
            previewLines = buildVoiceCallPreviewLines(lines, agentDisplayName = agentDisplayName),
        )
    }
}

/** Called before the first merge. History and independent deliveries keep their own identity. */
internal fun List<UIMessage>.bindSpokenReply(callId: String?, existing: Set<Uuid>): List<UIMessage> {
    if (callId == null) return this
    return map { message ->
        if (message.role != MessageRole.ASSISTANT || message.id in existing ||
            message.voiceCallTranscriptCallId != null || message.syncOrigin != null
        ) message else message.copy(annotations = message.annotations + UIMessageAnnotation.VoiceCallTranscript(callId))
    }
}
