package app.amber.feature.cron

import android.util.Log
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.AgentRunSnapshot
import app.amber.core.model.Conversation
import app.amber.core.repository.ConversationRepository
import app.amber.feature.chat.api.ChatTurnArtifact
import kotlinx.coroutines.CancellationException
import kotlin.uuid.Uuid

internal suspend fun readProactiveRunSummary(
    repository: ConversationRepository,
    conversationId: Uuid,
    terminal: AgentRunSnapshot,
): String? {
    val messageId = (terminal.artifact as? ChatTurnArtifact)?.assistantMessageId ?: return null
    return try {
        repository.getConversationById(conversationId)?.proactiveRunSummary(messageId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("ProactiveRunSummary", "Unable to read the completed task response", error)
        null
    }
}

internal fun Conversation.proactiveRunSummary(messageId: String): String? {
    val message = messageNodes.asSequence()
        .flatMap { it.messages.asSequence() }
        .firstOrNull { it.id.toString() == messageId && it.role == MessageRole.ASSISTANT }
        ?: return null
    return message.parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString(" ") { it.text }
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(180)
        .takeIf { it.isNotEmpty() }
}
