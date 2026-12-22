package app.amber.core.service

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.ui.UIMessage
import app.amber.agent.R
import app.amber.core.settings.findProvider
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.resolveTaskChatModel
import app.amber.core.model.Conversation
import app.amber.core.sync.core.SyncRestoreWriteEpoch
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.core.utils.applyPlaceholders
import app.amber.core.utils.appLocaleDisplayName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

class AiAuxiliaryGenerator(
    private val context: Context,
    private val settingsStore: SettingsAggregator,
    private val providerCatalog: ProviderCatalog,
    private val conversationStore: ConversationStore,
    private val restoreWriteGate: SyncRestoreWriteGate? = null,
) {
    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false,
    ) {
        val expectedRestoreEpoch = captureRestoreEpoch()
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return

        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.resolveTaskChatModel(settings.titleModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return

            val providerHandler = providerCatalog.text(provider)
            val result = providerHandler.complete(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to context.appLocaleDisplayName(),
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText() },
                        ),
                    ),
                ),
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.OFF,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies,
                    sessionId = conversationId.toString(),
                ),
            )

            val title = result.choices[0].message?.toText()?.trim().orEmpty()
            withContext(expectedRestoreEpoch?.let(::SyncRestoreWriteEpoch) ?: EmptyCoroutineContext) {
                conversationStore.updateTitle(conversationId, title)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            it.printStackTrace()
            conversationStore.addError(it, conversationId, title = context.getString(R.string.error_title_generate_title))
        }
    }

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) {
        val expectedRestoreEpoch = captureRestoreEpoch()
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.resolveTaskChatModel(settings.suggestionModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return

            withRestoreWrite(expectedRestoreEpoch) {
                if (conversationStore.getConversationFlowOrNull(conversationId) != null) {
                    conversationStore.updateConversationState(conversationId) {
                        it.copy(chatSuggestions = emptyList())
                    }
                }
            }

            val providerHandler = providerCatalog.text(provider)
            val result = providerHandler.complete(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to context.appLocaleDisplayName(),
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText() },
                        ),
                    ),
                ),
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.OFF,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies,
                    sessionId = conversationId.toString(),
                ),
            )
            val suggestions = conversation.filteredSuggestions(result.choices.firstOrNull()?.message?.toText().orEmpty())

            withContext(expectedRestoreEpoch?.let(::SyncRestoreWriteEpoch) ?: EmptyCoroutineContext) {
                conversationStore.updateSuggestions(conversationId, suggestions)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            it.printStackTrace()
        }
    }

    private suspend fun captureRestoreEpoch(): Long? {
        val gate = restoreWriteGate ?: return null
        return currentCoroutineContext()[SyncRestoreWriteEpoch]?.value ?: gate.currentEpoch()
    }

    private suspend fun <T> withRestoreWrite(
        expectedRestoreEpoch: Long?,
        block: suspend () -> T,
    ): T {
        val gate = restoreWriteGate ?: return block()
        val epoch = expectedRestoreEpoch
            ?: currentCoroutineContext()[SyncRestoreWriteEpoch]?.value
            ?: gate.currentEpoch()
        return withContext(SyncRestoreWriteEpoch(epoch)) {
            gate.withCurrentWriterOrCancel(block)
        }
    }
}

private val suggestionMarker = Regex("""^(?:[-*+•·]\s+|\d{1,2}[.)、](?!\d)\s*|[（(]?[一二三四五六七八九十]{1,3}[）).、]\s*)""")
private val suggestionGreeting = Regex("""^(?:好的?|收到|明白了?)[，,。！!\s]+""")
private val suggestionRole = Regex("""^(assistant|助手)\s*[:：]""", RegexOption.IGNORE_CASE)
private val suggestionPunctuation = Regex("""[\p{P}\s\p{Z}]+""")
private fun suggestionKey(text: String) = text.lowercase().replace(suggestionPunctuation, "")

private val acknowledgements = setOf(
    "好", "好的", "继续", "继续吧", "谢谢", "收到", "收到了", "明白", "明白了", "知道了",
    "嗯", "嗯嗯", "我听着", "我在听", "我听着呢", "你继续说", "你继续说吧", "你说吧",
    "你说得对", "我听着你继续说吧", "那你说吧我听着", "ok", "okay", "yes", "goon", "gotit", "imlistening",
)
private val assistantPrefixes = listOf(
    "作为ai", "作为一个ai", "我来帮你", "我可以帮你", "我能帮你", "我帮你", "我来为你", "我可以为你",
    "要我帮你", "需要我帮你", "要不要我帮你", "你希望我帮你", "我这就帮你", "以下是",
    "asanai", "icanhelpyou", "letmehelpyou", "wouldyoulikemeto", "hereare",
)

internal fun Conversation.filteredSuggestions(raw: String): List<String> {
    if (raw.isBlank() || "[NO_SUGGESTION]" in raw || "```" in raw) return emptyList()
    val seen = mutableSetOf("nosuggestion", "null", "none")
    for (role in listOf(MessageRole.USER, MessageRole.ASSISTANT)) {
        val last = messageNodes.lastOrNull { it.currentMessage.role == role }?.currentMessage ?: continue
        seen.add(suggestionKey(last.toText()))
    }
    return raw.lineSequence().mapNotNull { line ->
        val text = line.trim().replaceFirst(suggestionMarker, "").trim(' ', '"', '“', '”', '「', '」', '‘', '’', '\'')
        if (text.length !in 1..160 || text.any { it.isISOControl() } || "<content>" in text ||
            text.startsWith("http://", true) || text.startsWith("https://", true)
        ) return@mapNotNull null
        // Only strip greetings for classification. “收到，先别发” is a meaningful instruction.
        val opening = text.replaceFirst(suggestionGreeting, "")
        val reply = suggestionKey(opening)
        if (reply.isEmpty() || reply in acknowledgements || suggestionRole.containsMatchIn(opening) ||
            assistantPrefixes.any(reply::startsWith) || !seen.add(suggestionKey(text))
        ) null else text
    }.take(4).toList()
}
