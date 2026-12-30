package app.amber.core.ai.tools

import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.ImageGenerationRepository
import app.amber.core.settings.getCurrentImageGenerationModel
import app.amber.core.settings.prefs.SettingsAggregator
import kotlin.uuid.Uuid

/** Resolves image-tool availability and attachments for the owning conversation. */
class ImageGenerationLocalTools(
    private val settingsStore: SettingsAggregator,
    private val imageGenerationRepository: ImageGenerationRepository,
    private val conversationRepository: ConversationRepository,
    private val activeMessages: (Uuid) -> List<UIMessage>? = { null },
) {
    fun getTool(conversationId: Uuid?): Tool? {
        // Output files require a real conversation owner; debug catalogs have none.
        if (conversationId == null || settingsStore.settingsFlow.value.getCurrentImageGenerationModel() == null) {
            return null
        }
        return createImageGenTool(
            conversationId = conversationId,
            settingsStore = settingsStore,
            imageGenerationRepository = imageGenerationRepository,
            imageHistory = { id ->
                activeMessages(id)?.takeIf { it.isNotEmpty() }
                    ?: conversationRepository.getConversationById(id)?.currentMessages.orEmpty()
            },
        )
    }
}

internal fun List<UIMessage>.attachmentSources(): List<String> =
    asReversed().firstNotNullOfOrNull { message ->
        if (message.role != MessageRole.USER) return@firstNotNullOfOrNull null
        message.parts.filterIsInstance<UIMessagePart.Image>().map { it.url }.filter { it.isNotBlank() }
            .takeIf { it.isNotEmpty() }
    }.orEmpty()

internal fun List<UIMessage>.latestGeneratedSource(): String? =
    asReversed().asSequence().filter { it.role == MessageRole.ASSISTANT }
        .flatMap { it.getTools().asReversed() }
        .filter { it.toolName == "generate_image" && it.isExecuted }
        .firstNotNullOfOrNull { it.output.filterIsInstance<UIMessagePart.Image>().lastOrNull()?.url }
