package app.amber.feature.ui.pages.chat

import app.amber.core.model.Conversation
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.toInstant
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.registry.ModelRegistry
import app.amber.core.context.ContextFootprintEstimator
import app.amber.core.context.ConversationCompact

/** Values for the model menu's context usage header; composed only while the menu is open. */
@Composable
private fun rememberContextUsage(
    conversationFlow: StateFlow<Conversation>,
    contextCompacts: List<ConversationCompact>,
    currentChatModel: Model?,
): ContextUsageSnapshot? {
    val conversation by conversationFlow.collectAsStateWithLifecycle()
    if (conversation.messageNodes.isEmpty()) return null
    val lastAssistant = remember(conversation.messageNodes) {
        conversation.messageNodes.asReversed()
            .asSequence()
            .mapNotNull { it.messages.getOrNull(it.selectIndex) }
            .firstOrNull { it.role == MessageRole.ASSISTANT }
    }
    val usage = lastAssistant?.usage
    val measuredPromptTokens = usage?.promptTokens?.takeIf { it > 0 }
    val cache = remember(conversation.id) { ContextFootprintEstimator.ConversationInputTokenCache() }
    val estimatedInputTokens by produceState(initialValue = 0, conversation, contextCompacts, measuredPromptTokens) {
        value = if (measuredPromptTokens != null) {
            0
        } else {
            withContext(Dispatchers.Default) {
                cache.estimateConversationInputTokens(conversation, contextCompacts)
            }
        }
    }
    val usedTokens = measuredPromptTokens ?: estimatedInputTokens
    // total: 优先使用持续维护的 registry，未知/自定义模型再退回 provider 配置。
    val contextWindowTokens = currentChatModel?.let { model ->
        ModelRegistry.MODEL_CONTEXT_WINDOW.getData(model.modelId) ?: model.contextWindowTokens
    }
    // 速度算的是端到端 (含网络/排队)：createdAt 是第一字符落地时刻, finishedAt 是最后字符。
    val elapsedMs = lastAssistant?.finishedAt?.let { finished ->
        val zone = kotlinx.datetime.TimeZone.currentSystemDefault()
        (finished.toInstant(zone).toEpochMilliseconds() -
            lastAssistant.createdAt.toInstant(zone).toEpochMilliseconds()).takeIf { it > 0 }
    }
    return ContextUsageSnapshot(
        usedK = ((usedTokens + 999) / 1000).coerceAtLeast(0),
        totalK = (((contextWindowTokens ?: 200_000) + 999) / 1000).coerceAtLeast(1),
        lastTurnTotalTokens = usage?.totalTokens,
        lastTurnCompletionTokens = usage?.completionTokens,
        lastTurnCachedTokens = usage?.cachedTokens,
        lastTurnPromptTokens = usage?.promptTokens,
        lastTurnElapsedMs = elapsedMs,
    )
}

@Composable
internal fun ChatModelMenuUsageHeader(
    conversationFlow: StateFlow<Conversation>,
    contextCompacts: List<ConversationCompact>,
    currentChatModel: Model?,
) {
    val usage = rememberContextUsage(conversationFlow, contextCompacts, currentChatModel) ?: return
    ContextUsageSummary(
        snapshot = usage,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
    )
}
