package app.amber.feature.ui.pages.chat

import androidx.compose.runtime.Immutable
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MessageNode
import kotlin.uuid.Uuid

internal const val MAX_REPLY_PREVIEW_CHARS = 80

/**
 * Structured quote-reply draft held by [app.amber.feature.ui.hooks.ChatInputState].
 *
 * Local offline messages carry [isCloudAnchored] = false with [LOCAL_ORIGIN_LEDGER_ID].
 * Switching to cloud dialogue must NOT upload original text as a fallback — [evaluateReplySendGuard]
 * preserves the draft and requires the user to explicitly cancel the quote before sending.
 */
@Immutable
data class ChatReplyDraft(
    val replyTo: MessageReplyTo,
    val isCloudAnchored: Boolean,
    val targetNodeId: Uuid? = null,
) {
    companion object {
        fun fromMessage(
            conversationId: String,
            message: UIMessage,
            nodeId: Uuid? = null,
        ): ChatReplyDraft {
            val preview = sanitizeReplyPreview(message)
            val roleWire = when (message.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                MessageRole.SYSTEM -> "system"
                MessageRole.TOOL -> "assistant"
            }
            val cloudRef = message.originRef?.takeIf { it.isValid() && !it.isLocalLedger() }
            return if (cloudRef != null) {
                ChatReplyDraft(
                    replyTo = MessageReplyTo(
                        conversationId = cloudRef.conversationId,
                        originLedgerId = cloudRef.originLedgerId,
                        eventId = cloudRef.eventId,
                        role = roleWire,
                        preview = preview,
                        unavailable = false,
                    ),
                    isCloudAnchored = true,
                    targetNodeId = nodeId,
                )
            } else {
                ChatReplyDraft(
                    replyTo = MessageReplyTo(
                        conversationId = conversationId,
                        originLedgerId = LOCAL_ORIGIN_LEDGER_ID,
                        eventId = message.id.toString(),
                        role = roleWire,
                        preview = preview,
                        unavailable = false,
                    ),
                    isCloudAnchored = false,
                    targetNodeId = nodeId,
                )
            }
        }

        fun sanitizeReplyPreview(message: UIMessage, maxChars: Int = MAX_REPLY_PREVIEW_CHARS): String {
            val raw = message.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString(" ") { it.text }
                .replace(Regex("\\s+"), " ")
                .trim()
            if (raw.isEmpty()) return ""
            return if (raw.length <= maxChars) raw else raw.take(maxChars - 1).trimEnd() + "…"
        }
    }
}

enum class ReplySendGuardResult {
    ALLOWED,
    BLOCKED_LOCAL_QUOTE_ON_CLOUD,
    BLOCKED_CLOUD_SERVER_UNSUPPORTED,
    BLOCKED_CONVERSATION_MISMATCH,
}

/**
 * Pure send-time guard enforcing consensus §5.1:
 * - Local offline chat allows quoting any message in the current conversation.
 * - Cloud/Mac chat allows quoting ONLY when the server negotiated `reply-ref-v1` AND the
 *   target has a canonical cloud anchor in the same conversation. Unmirrored local quotes are
 *   never silently dropped or uploaded as plaintext — the draft stays intact until cancelled.
 */
fun evaluateReplySendGuard(
    draft: ChatReplyDraft?,
    conversationId: String,
    isCloudHost: Boolean,
    cloudSupportsReplyRef: Boolean,
): ReplySendGuardResult {
    if (draft == null) return ReplySendGuardResult.ALLOWED
    if (draft.replyTo.conversationId != conversationId) {
        return ReplySendGuardResult.BLOCKED_CONVERSATION_MISMATCH
    }
    if (!isCloudHost) return ReplySendGuardResult.ALLOWED
    if (!cloudSupportsReplyRef) return ReplySendGuardResult.BLOCKED_CLOUD_SERVER_UNSUPPORTED
    if (!draft.isCloudAnchored || draft.replyTo.toOriginRef().isLocalLedger()) {
        return ReplySendGuardResult.BLOCKED_LOCAL_QUOTE_ON_CLOUD
    }
    return ReplySendGuardResult.ALLOWED
}

/** Whether the quote-reply menu action should be shown for [message] on the active host. */
fun canOfferQuoteReply(
    message: UIMessage,
    isCloudHost: Boolean,
    cloudSupportsReplyRef: Boolean,
): Boolean {
    if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return false
    if (!isCloudHost) return true
    if (!cloudSupportsReplyRef) return false
    val origin = message.originRef ?: return false
    return origin.isValid() && !origin.isLocalLedger()
}

/** Whether the emoji reaction picker should be shown for [message] on the active host. */
fun canOfferBubbleReaction(
    message: UIMessage,
    isCloudHost: Boolean,
    cloudSupportsReaction: Boolean,
): Boolean {
    if (!isCloudHost || !cloudSupportsReaction) return false
    if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return false
    val origin = message.originRef ?: return false
    return origin.isValid() && !origin.isLocalLedger()
}

/**
 * Locates a loaded [MessageNode] matching [replyTo] strictly by canonical anchor
 * `(conversationId, originLedgerId, eventId)` (or local stable `UIMessage.id` for `local` ledger).
 * Never guesses by text, timestamp, or list index.
 */
fun findLoadedReplyTargetNode(
    nodes: List<MessageNode>,
    replyTo: MessageReplyTo,
): MessageNode? {
    if (replyTo.unavailable) return null
    val targetRef: MessageOriginRef = replyTo.toOriginRef()
    if (!targetRef.isValid()) return null
    nodes.firstOrNull { node ->
        node.messages.any { msg -> msg.originRef == targetRef }
    }?.let { return it }

    if (targetRef.isLocalLedger()) {
        return nodes.firstOrNull { node ->
            node.messages.any { msg ->
                (msg.originRef == null || msg.originRef?.isLocalLedger() == true) &&
                    msg.id.toString() == targetRef.eventId
            }
        }
    }
    return null
}
