package app.amber.feature.ui.pages.chat

import androidx.compose.runtime.Immutable
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_USER
import app.amber.ai.ui.MESSAGE_REACTION_WHITELIST
import app.amber.ai.ui.PROACTIVE_MESSAGE_REACTION_WHITELIST
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.core.context.quotePreview
import app.amber.core.model.MessageNode
import kotlin.uuid.Uuid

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
            val preview = message.quotePreview()
            val roleWire = when (message.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                MessageRole.SYSTEM -> "system"
                MessageRole.TOOL -> "assistant"
            }
            val cloudRef = message.originRef?.takeIf {
                it.isValid() && !it.isLocalLedger() && it.conversationId == conversationId &&
                    !message.originGatewayId.isNullOrBlank()
            }
            return if (cloudRef != null) {
                ChatReplyDraft(
                    replyTo = MessageReplyTo(
                        conversationId = cloudRef.conversationId,
                        originLedgerId = cloudRef.originLedgerId,
                        eventId = cloudRef.eventId,
                        targetGatewayId = message.originGatewayId,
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
    gatewayId: String?,
): ReplySendGuardResult {
    if (draft == null) return ReplySendGuardResult.ALLOWED
    if (draft.replyTo.conversationId != conversationId) {
        return ReplySendGuardResult.BLOCKED_CONVERSATION_MISMATCH
    }
    if (!isCloudHost) return ReplySendGuardResult.ALLOWED
    if (!cloudSupportsReplyRef) return ReplySendGuardResult.BLOCKED_CLOUD_SERVER_UNSUPPORTED
    if (!draft.isCloudAnchored || draft.replyTo.toOriginRef().isLocalLedger() ||
        gatewayId.isNullOrBlank() || gatewayId != draft.replyTo.targetGatewayId
    ) {
        return ReplySendGuardResult.BLOCKED_LOCAL_QUOTE_ON_CLOUD
    }
    return ReplySendGuardResult.ALLOWED
}

private fun UIMessage.hasCloudAnchor(conversationId: String, gatewayId: String?): Boolean {
    val ref = originRef ?: return false
    return ref.isValid() && !ref.isLocalLedger() && ref.conversationId == conversationId &&
        !gatewayId.isNullOrBlank() && originGatewayId == gatewayId
}

fun canOfferQuoteReply(
    message: UIMessage,
    isCloudHost: Boolean,
    cloudSupportsReplyRef: Boolean,
    conversationId: String,
    gatewayId: String?,
): Boolean {
    if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return false
    return !isCloudHost || (cloudSupportsReplyRef && message.hasCloudAnchor(conversationId, gatewayId))
}

internal fun UIMessage.bubbleReactionChoices(): List<String> = when (role) {
    MessageRole.USER -> listOfNotNull(reactions[MESSAGE_REACTION_ACTOR_USER]?.emoji)
    MessageRole.ASSISTANT -> if (hasProactiveSignal) PROACTIVE_MESSAGE_REACTION_WHITELIST else MESSAGE_REACTION_WHITELIST
    else -> emptyList()
}

fun canOfferBubbleReaction(
    message: UIMessage,
    isCloudHost: Boolean,
    cloudSupportsReaction: Boolean,
    conversationId: String,
    gatewayId: String?,
): Boolean {
    return isCloudHost && cloudSupportsReaction &&
        message.bubbleReactionChoices().isNotEmpty() &&
        message.hasCloudAnchor(conversationId, gatewayId)
}

/**
 * Locates a loaded [MessageNode] matching [replyTo] strictly by canonical anchor
 * `(conversationId, originLedgerId, eventId)` (or local stable `UIMessage.id` for `local` ledger).
 * Never guesses by text, timestamp, or list index.
 */
fun findLoadedReplyTargetNode(
    nodes: List<MessageNode>,
    replyTo: MessageReplyTo,
    conversationId: String,
): MessageNode? {
    if (replyTo.unavailable || replyTo.conversationId != conversationId) return null
    val targetRef: MessageOriginRef = replyTo.toOriginRef()
    if (!targetRef.isValid()) return null
    return nodes.singleOrNull { node ->
        val visible = node.messages.getOrNull(node.selectIndex) ?: return@singleOrNull false
        if (targetRef.isLocalLedger()) visible.id.toString() == targetRef.eventId
        else visible.originRef == targetRef && visible.originGatewayId == replyTo.targetGatewayId
    }
}
