package app.amber.core.context

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.bot.BOT_RELAY_HOP_METADATA_KEY
import app.amber.feature.bot.CRON_SPECIALIST_BOT_ID_METADATA_KEY

/** Absent labels are legacy chat. A labelled delivery belongs to the dedicated result channel. */
internal fun MessageRole.isOrdinaryChatSource(scope: String?, messageKind: String?, deliveryId: String? = null): Boolean {
    if (deliveryId != null || scope != null && scope != "chat") return false
    return when (this) {
        MessageRole.USER -> messageKind == null || messageKind == "user_direct"
        MessageRole.ASSISTANT -> messageKind == null || messageKind == "final"
        else -> false
    }
}

internal fun UIMessage.isLocalChatSource(): Boolean =
    role.isOrdinaryChatSource(scope, messageKind) &&
        syncOrigin == null && originRef?.isLocalLedger() != false && originGatewayId == null &&
        annotations.all { it is UIMessageAnnotation.UrlCitation } &&
        (virtualScreenRunId == null || virtualScreenResult) &&
        parts.none { part ->
            part is UIMessagePart.CrossDeviceCard || part.metadata?.let {
                BOT_RELAY_HOP_METADATA_KEY in it || "cron_task_id" in it || CRON_SPECIALIST_BOT_ID_METADATA_KEY in it
            } == true
        }

/** Only the final reply after the last tool call can leave the local run. */
internal fun UIMessage.ordinaryChatParts(): List<UIMessagePart> {
    if (!isLocalChatSource()) return emptyList()
    if (role == MessageRole.USER) return if (getTools().isEmpty()) parts else emptyList()
    if (finishedAt == null || getTools().any { !it.isExecuted }) return emptyList()
    return parts.drop(parts.indexOfLast { it is UIMessagePart.Tool } + 1)
}
