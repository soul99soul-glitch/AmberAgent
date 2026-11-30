package app.amber.feature.ui.pages.chat

import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.TriangleAlert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import app.amber.ai.core.MessageRole
import app.amber.agent.R
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode

// 消息节点数量警告阈值
const val MESSAGE_NODE_WARNING_THRESHOLD = 768
const val LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD = 300_000

@Immutable
data class ConversationSizeInfo(
    val nodeCount: Int,
    val lastAssistantInputTokens: Int,
    val exceedNodeCountThreshold: Boolean,
    val exceedInputTokenThreshold: Boolean,
    val showWarning: Boolean
)

internal fun computeConversationSizeInfo(messageNodes: List<MessageNode>): ConversationSizeInfo {
    val nodeCount = messageNodes.size
    val lastAssistantInputTokens = messageNodes.asReversed()
        .asSequence()
        .map { it.currentMessage }
        .firstOrNull { it.role == MessageRole.ASSISTANT }
        ?.usage
        ?.promptTokens
        ?: 0
    val exceedNodeCountThreshold = nodeCount > MESSAGE_NODE_WARNING_THRESHOLD
    val exceedInputTokenThreshold = lastAssistantInputTokens > LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD
    return ConversationSizeInfo(
        nodeCount = nodeCount,
        lastAssistantInputTokens = lastAssistantInputTokens,
        exceedNodeCountThreshold = exceedNodeCountThreshold,
        exceedInputTokenThreshold = exceedInputTokenThreshold,
        showWarning = exceedNodeCountThreshold && exceedInputTokenThreshold
    )
}

@Composable
fun rememberConversationSizeInfo(conversation: Conversation): ConversationSizeInfo {
    val nodeCount = conversation.messageNodes.size
    val tailPromptTokens = conversation.messageNodes.lastOrNull()?.currentMessage?.usage?.promptTokens
    return remember(conversation.id, nodeCount, tailPromptTokens) {
        computeConversationSizeInfo(conversation.messageNodes)
    }
}

@Composable
fun ConversationSizeWarningDialog(
    sizeInfo: ConversationSizeInfo,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Lucide.TriangleAlert,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary
            )
        },
        title = {
            Text(text = stringResource(R.string.chat_size_dialog_title))
        },
        text = {
            Text(text = stringResource(R.string.chat_size_dialog_content, sizeInfo.nodeCount))
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.confirm))
            }
        }
    )
}
