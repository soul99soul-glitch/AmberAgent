package app.amber.ai.provider

import app.amber.ai.core.ReasoningLevel
import app.amber.ai.core.Tool
import app.amber.ai.ui.ImageAspectRatio
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlin.uuid.Uuid

@Serializable
data class TextGenerationParams(
    val model: Model,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val tools: List<Tool> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    @Transient
    val responsesResume: ResponsesResumeRequest? = null,
    // Conversation owners supply their durable ID; standalone requests get an ID
    // once per params instance so copies and transport retries keep the same session.
    val sessionId: String = Uuid.random().toString(),
)

@Serializable
enum class ImageGenerationMode {
    CREATE,
    EDIT,
}

@Serializable
data class ImageGenerationParams(
    val model: Model,
    val prompt: String,
    val numOfImages: Int = 1,
    val aspectRatio: ImageAspectRatio = ImageAspectRatio.SQUARE,
    val customWidth: Int? = null,
    val customHeight: Int? = null,
    val mode: ImageGenerationMode = ImageGenerationMode.CREATE,
    val sourceImageUrl: String? = null,
    val referenceImages: List<ImageReference> = emptyList(),
    val resolution: String? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
) {
    val references: List<ImageReference> get() = referenceImages.ifEmpty {
        sourceImageUrl?.let { listOf(ImageReference(it)) }.orEmpty()
    }

    fun labelledPrompt(): String = buildString {
        references.forEachIndexed { i, ref ->
            if (ref.label.isNotBlank()) appendLine("[参考图${i + 1}: ${ref.label}]")
        }
        append(prompt)
    }
}

@Serializable
data class ImageReference(val source: String, val label: String = "")

@Serializable
data class CustomHeader(
    val name: String,
    val value: String,
)

@Serializable
data class CustomBody(
    val key: String,
    val value: JsonElement,
)
