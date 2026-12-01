package app.amber.feature.voice

import androidx.compose.runtime.Immutable
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isVoiceCallSummary
import app.amber.ai.ui.isVoiceCallTranscript
import app.amber.ai.ui.voiceCallSummary
import app.amber.ai.ui.voiceCallTranscriptCallId
import app.amber.core.model.MessageNode
import kotlinx.datetime.LocalDateTime
import kotlin.uuid.Uuid

@Immutable
data class VoiceCallTranscriptLine(
    val messageId: Uuid,
    val role: MessageRole,
    val text: String,
    val createdAt: LocalDateTime,
)

@Immutable
data class VoiceCallCardPresentation(
    val callId: String,
    val durationSeconds: Int,
    val turnCount: Int,
    val previewLines: List<String>,
    val transcriptLines: List<VoiceCallTranscriptLine>,
)

data class VoiceCallTimelineProjection(
    val visibleNodes: List<MessageNode>,
    val cardsByCallId: Map<String, VoiceCallCardPresentation>,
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

/**
 * Projects persisted conversation nodes for the visible main chat timeline:
 * - Spoken voice-call transcript messages ([UIMessageAnnotation.VoiceCallTranscript]) are folded
 *   out of the flat bubble stream and grouped chronologically under their `callId`.
 * - Each [UIMessageAnnotation.VoiceCallSummary] node stays on the timeline as one upgraded call
 *   card carrying duration, turn count, up to 2 truncated original preview lines, and all full
 *   transcript lines for its detail sheet.
 * - Main-brain delegation replies and legacy un-annotated messages stay untouched as normal bubbles.
 */
internal fun projectVoiceCallTimeline(
    nodes: List<MessageNode>,
    agentDisplayName: String = "Amber",
): VoiceCallTimelineProjection {
    if (nodes.none { it.currentMessage.isVoiceCallTranscript || it.currentMessage.isVoiceCallSummary }) {
        return VoiceCallTimelineProjection(
            visibleNodes = nodes,
            cardsByCallId = emptyMap(),
        )
    }

    val transcriptsByCallId = LinkedHashMap<String, MutableList<VoiceCallTranscriptLine>>()
    val visibleNodes = ArrayList<MessageNode>(nodes.size)
    val summaries = mutableListOf<UIMessageAnnotation.VoiceCallSummary>()

    for (node in nodes) {
        val message = node.currentMessage
        val transcriptCallId = message.voiceCallTranscriptCallId
        if (transcriptCallId != null) {
            val text = message.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .trim()
            if (text.isNotEmpty()) {
                transcriptsByCallId.getOrPut(transcriptCallId) { mutableListOf() } += VoiceCallTranscriptLine(
                    messageId = message.id,
                    role = message.role,
                    text = text,
                    createdAt = message.createdAt,
                )
            }
            continue
        }
        visibleNodes += node
        message.voiceCallSummary?.let { summaries += it }
    }

    val cardsByCallId = LinkedHashMap<String, VoiceCallCardPresentation>(summaries.size)
    for (summary in summaries) {
        val lines = transcriptsByCallId[summary.callId].orEmpty()
        val resolvedTurns = maxOf(countVoiceCallTurns(lines), summary.turnCount)
        val resolvedPreview = if (lines.isNotEmpty()) {
            buildVoiceCallPreviewLines(lines, agentDisplayName = agentDisplayName)
        } else {
            summary.previewLines.take(2)
        }
        cardsByCallId[summary.callId] = VoiceCallCardPresentation(
            callId = summary.callId,
            durationSeconds = summary.durationSeconds,
            turnCount = resolvedTurns,
            previewLines = resolvedPreview,
            transcriptLines = lines,
        )
    }

    return VoiceCallTimelineProjection(
        visibleNodes = visibleNodes,
        cardsByCallId = cardsByCallId,
    )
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
    var hasPersistedTranscripts: Boolean = false
        private set
    var isDelegationInFlight: Boolean = false
        private set

    private val userBuffer = StringBuilder()
    private val assistantBuffer = StringBuilder()
    private var activeUserMessageId: Uuid? = null
    private var pendingTranscriptAnchor: String? = null
    private var userTurnCompleted: Boolean = false
    private var assistantTurnContainsAck: Boolean = false
    private var suppressNextDelegationVoiceBubble: Boolean = false

    val isUserBufferEmpty: Boolean
        get() = userBuffer.isEmpty()

    val transcriptAnnotation: UIMessageAnnotation.VoiceCallTranscript
        get() = UIMessageAnnotation.VoiceCallTranscript(callId = callId)

    fun onUserTranscriptDelta(delta: String): String {
        if (delta.isEmpty()) return userBuffer.toString().takeLast(200)
        if (userBuffer.isEmpty()) {
            userTurnCompleted = false
            activeUserMessageId = null
            if (!isDelegationInFlight && pendingTranscriptAnchor == null) {
                suppressNextDelegationVoiceBubble = false
            }
        }
        userBuffer.append(delta)
        return userBuffer.toString().takeLast(200)
    }

    fun onUserTurnCompleted(
        transcript: String,
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
        updateTranscript: (messageId: Uuid, text: String) -> Unit,
    ) {
        val text = transcript.trim().ifBlank { userBuffer.toString().trim() }
        userTurnCompleted = true
        val anchor = pendingTranscriptAnchor
        pendingTranscriptAnchor = null
        if (userBuffer.isEmpty() && !isDelegationInFlight && anchor == null) {
            suppressNextDelegationVoiceBubble = false
        }
        userBuffer.clear()
        val existingUserMsgId = activeUserMessageId
        activeUserMessageId = null
        if (text.isNotEmpty()) {
            if (existingUserMsgId != null) {
                updateTranscript(existingUserMsgId, text)
                hasPersistedTranscripts = true
            } else if (appendTranscript(MessageRole.USER, text, callId, anchor) != null) {
                hasPersistedTranscripts = true
            }
        }
    }

    fun onAssistantTextDelta(delta: String): String {
        if (isDelegationInFlight) assistantTurnContainsAck = true
        assistantBuffer.append(delta)
        return assistantBuffer.toString().takeLast(240)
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
        when {
            isDelegationInFlight || assistantTurnContainsAck -> {
                // Ack-filler spoken while Amber main brain is working: keep in live caption only.
            }
            suppressNextDelegationVoiceBubble && finalText.isNotEmpty() -> {
                // Main brain already wrote the authoritative reply bubble to the timeline.
                suppressNextDelegationVoiceBubble = false
            }
            finalText.isNotEmpty() -> {
                if (appendTranscript(MessageRole.ASSISTANT, finalText, callId, null) != null) {
                    hasPersistedTranscripts = true
                }
            }
        }
        if (!isDelegationInFlight && !assistantTurnContainsAck) {
            userTurnCompleted = false
        }
        assistantTurnContainsAck = false
    }

    fun onAssistantTurnFailed() {
        if (!isDelegationInFlight) {
            assistantBuffer.clear()
            assistantTurnContainsAck = false
            suppressNextDelegationVoiceBubble = false
        }
    }

    fun onDelegationStarted(
        itemId: String,
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
    ) {
        if (!userTurnCompleted && pendingTranscriptAnchor == null) {
            pendingTranscriptAnchor = itemId
        }
        if (assistantBuffer.isNotEmpty()) {
            assistantTurnContainsAck = true
        }
        isDelegationInFlight = true
        suppressNextDelegationVoiceBubble = false
        val pendingUserText = userBuffer.toString().trim()
        if (activeUserMessageId == null && pendingUserText.isNotEmpty()) {
            activeUserMessageId = appendTranscript(MessageRole.USER, pendingUserText, callId, null)
            if (activeUserMessageId != null) {
                hasPersistedTranscripts = true
            }
        }
    }

    fun onDelegationFinished(producedVisibleTimelineReply: Boolean) {
        isDelegationInFlight = false
        suppressNextDelegationVoiceBubble = producedVisibleTimelineReply
    }

    /**
     * Flushes any in-flight spoken utterance as at most one user entry and one assistant entry
     * before ending or reconnecting the transport so trailing words are neither dropped nor split.
     */
    fun flushPendingTranscripts(
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
        updateTranscript: (messageId: Uuid, text: String) -> Unit,
    ) {
        val pendingUser = userBuffer.toString().trim()
        val existingUserMsgId = activeUserMessageId
        val anchor = pendingTranscriptAnchor
        userBuffer.clear()
        activeUserMessageId = null
        pendingTranscriptAnchor = null
        userTurnCompleted = false

        if (pendingUser.isNotEmpty()) {
            if (existingUserMsgId != null) {
                updateTranscript(existingUserMsgId, pendingUser)
                hasPersistedTranscripts = true
            } else if (appendTranscript(MessageRole.USER, pendingUser, callId, anchor) != null) {
                hasPersistedTranscripts = true
            }
        }

        val pendingAssistant = assistantBuffer.toString().trim()
        val skipAssistant = isDelegationInFlight || assistantTurnContainsAck || suppressNextDelegationVoiceBubble
        assistantBuffer.clear()
        assistantTurnContainsAck = false
        suppressNextDelegationVoiceBubble = false
        isDelegationInFlight = false

        if (pendingAssistant.isNotEmpty() && !skipAssistant) {
            if (appendTranscript(MessageRole.ASSISTANT, pendingAssistant, callId, null) != null) {
                hasPersistedTranscripts = true
            }
        }
    }

    fun recordDisconnectForReconnect(
        currentDurationSeconds: Int,
        appendTranscript: (role: MessageRole, text: String, callId: String, beforeDelegation: String?) -> Uuid?,
        updateTranscript: (messageId: Uuid, text: String) -> Unit,
    ) {
        flushPendingTranscripts(appendTranscript, updateTranscript)
        accumulatedDurationSeconds = maxOf(accumulatedDurationSeconds, currentDurationSeconds.coerceAtLeast(0))
    }

    fun buildSummaryAnnotation(
        totalDurationSeconds: Int,
        conversationNodes: List<MessageNode>,
        agentDisplayName: String,
    ): UIMessageAnnotation.VoiceCallSummary? {
        val safeDuration = maxOf(accumulatedDurationSeconds, totalDurationSeconds.coerceAtLeast(0))
        val lines = collectVoiceCallTranscriptLines(conversationNodes, callId)
        if (safeDuration < 2 && lines.isEmpty() && !hasPersistedTranscripts) {
            return null
        }
        return UIMessageAnnotation.VoiceCallSummary(
            callId = callId,
            durationSeconds = safeDuration,
            turnCount = countVoiceCallTurns(lines),
            previewLines = buildVoiceCallPreviewLines(lines, agentDisplayName = agentDisplayName),
        )
    }
}
