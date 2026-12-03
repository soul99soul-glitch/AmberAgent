package app.amber.core.repository

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import app.amber.ai.provider.ImageGenerationMode
import app.amber.ai.provider.ImageGenerationParams
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.ImageAspectRatio
import app.amber.feature.prompts.AgentPromptConfigRepository
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.findModelById
import app.amber.core.settings.findProvider
import app.amber.core.settings.getCurrentImageGenerationModel
import app.amber.core.files.FilesManager
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.workspace.WorkspaceManager
import java.io.File
import kotlin.uuid.Uuid

/** Chat-owned image generation entry point. */
class ImageGenerationRepository(
    private val settingsStore: SettingsAggregator,
    private val providerCatalog: ProviderCatalog,
    private val filesManager: FilesManager,
    private val promptConfigRepository: AgentPromptConfigRepository,
    private val context: Context,
    workspaceManager: WorkspaceManager,
) {
    private val mediaSources = SafeMediaSourceResolver(context, workspaceManager)

    /**
     * Generate images for the chat tool. Persists to the conversation's
     * private dir; does NOT touch the gallery DB.
     *
     * P6-02: pass [mode] = EDIT with a [sourceImageUrl] to request an edit of
     * an existing image (see [withEditSource] for the controlled-reference
     * gate). The default CREATE path is unchanged.
     */
    suspend fun generateForConversation(
        modelId: Uuid,
        prompt: String,
        aspectRatio: ImageAspectRatio,
        numOfImages: Int,
        conversationId: Uuid,
        mode: ImageGenerationMode = ImageGenerationMode.CREATE,
        sourceImageUrl: String? = null,
    ): Result<List<GeneratedImageFile>> {
        val createdFiles = mutableListOf<File>()
        return runCatching {
            val invocation = invoke(modelId, prompt, aspectRatio, numOfImages, conversationId, mode, sourceImageUrl)
            require(invocation.results.isNotEmpty()) { "Image generation returned no images" }
            val dir = filesManager.getChatImagesDir(conversationId)
            invocation.results.mapIndexed { index, item ->
                val timestamp = System.currentTimeMillis()
                val filename = "${timestamp}_$index.png"
                val file = File(dir, filename)
                // Track only paths that did not exist before this invocation;
                // a failed write must never remove an older generated image.
                if (!file.exists()) createdFiles += file
                filesManager.createImageFileFromBase64(item.data, file.absolutePath)
                GeneratedImageFile(
                    file = file,
                    relativePath = "chat_images/${conversationId}/${file.name}",
                    modelDisplayName = invocation.modelDisplayName,
                    mimeType = item.mimeType,
                )
            }
        }.onFailure {
            // Keep the original provider/decode/write exception. Cleanup is
            // best-effort and limited to files newly created by this call.
            createdFiles.forEach { file -> runCatching { file.delete() } }
        }
    }

    /**
     * P6-02: whether the current image-generation model's provider declares
     * image-edit support. Drives the tool schema (edit params only exposed to
     * the model when true) and the carousel entry gate. Reads the same
     * model resolution the tool uses at execute time.
     */
    fun currentModelSupportsImageEdit(): Boolean {
        val settings = settingsStore.settingsFlow.value
        val model = settings.getCurrentImageGenerationModel() ?: return false
        val provider = model.findProvider(settings.providers) ?: return false
        return providerCatalog.image(provider).supportsImageEdit(provider)
    }

    private suspend fun invoke(
        modelId: Uuid,
        prompt: String,
        aspectRatio: ImageAspectRatio,
        numOfImages: Int,
        conversationId: Uuid? = null,
        mode: ImageGenerationMode = ImageGenerationMode.CREATE,
        sourceImageUrl: String? = null,
        customWidth: Int? = null,
        customHeight: Int? = null,
    ): Invocation {
        require(prompt.isNotBlank()) { "Prompt must not be blank" }
        require(numOfImages in 1..4) { "numOfImages must be between 1 and 4 (got $numOfImages)" }
        if (mode == ImageGenerationMode.EDIT) {
            requireNotNull(conversationId) { "mode=edit requires a conversation scope" }
        }

        val settings = settingsStore.settingsFlow.first()
        val model = settings.findModelById(modelId)
            ?: error("Image generation model not found (id=$modelId)")
        val provider = model.findProvider(settings.providers)
            ?: error("Provider not found for model ${model.displayName}")

        val effectivePrompt = promptConfigRepository.effectiveImagePrompt(prompt)

        val params = ImageGenerationParams(
            model = model,
            prompt = effectivePrompt,
            numOfImages = numOfImages,
            aspectRatio = aspectRatio,
            customWidth = customWidth,
            customHeight = customHeight,
            mode = mode,
            customHeaders = model.customHeaders,
            customBody = model.customBodies,
        )

        Log.i(TAG, "generateImage model=${model.displayName} n=$numOfImages aspect=$aspectRatio mode=$mode")
        val gateway = providerCatalog.image(provider)
        val result = if (mode == ImageGenerationMode.EDIT) {
            withEditSource(provider, sourceImageUrl, checkNotNull(conversationId)) { source ->
                gateway.generateImage(provider, params.copy(sourceImageUrl = "file://${source.absolutePath}"))
            }
        } else {
            gateway.generateImage(provider, params)
        }
        return Invocation(
            results = result.items,
            modelDisplayName = model.displayName,
        )
    }

    /** Validate tool input before upload. The provider requires a local file with a supported extension. */
    private suspend fun <T> withEditSource(
        provider: ProviderSetting,
        sourceImageUrl: String?,
        conversationId: Uuid,
        block: suspend (File) -> T,
    ): T {
        if (!providerCatalog.image(provider).supportsImageEdit(provider)) {
            error("The current image generation model does not support editing images")
        }
        require(!sourceImageUrl.isNullOrBlank()) { "mode=edit requires a source image URL" }
        val source = mediaSources.resolve(sourceImageUrl, conversationId.toString())
        require(source.mimeType in setOf("image/png", "image/jpeg", "image/webp")) {
            "Unsupported source image format: ${source.displayName} (png/jpg/jpeg/webp only)"
        }
        val size = source.sizeBytes
        require(size == null || size <= IMAGE_EDIT_MAX_SOURCE_BYTES) {
            "Source image is too large " +
                "(max ${IMAGE_EDIT_MAX_SOURCE_BYTES / (1024 * 1024)}MB)"
        }
        source.localFile?.takeIf { sourceImageMimeType(it.name) == source.mimeType }?.let { return block(it) }

        val extension = requireNotNull(SafeMediaSourceResolver.extensionForMime(source.mimeType))
        val temp = File.createTempFile("image-edit-", ".$extension", context.cacheDir)
        try {
            withContext(Dispatchers.IO) {
                temp.outputStream().use { source.copyTo(it, IMAGE_EDIT_MAX_SOURCE_BYTES) }
            }
            return block(temp)
        } finally {
            temp.delete()
        }
    }

    private data class Invocation(
        val results: List<app.amber.ai.ui.ImageGenerationItem>,
        val modelDisplayName: String,
    )

    companion object {
        private const val TAG = "ImageGenerationRepository"
        private const val IMAGE_EDIT_MAX_SOURCE_BYTES = 5L * 1024L * 1024L

        private fun sourceImageMimeType(fileName: String): String? = when (fileName.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> null
        }
    }
}

/** Result handle for a single generated image written to disk. */
data class GeneratedImageFile(
    val file: File,
    /** Path relative to `filesDir`, e.g. `"images/1234_foo_0.png"`. */
    val relativePath: String,
    val modelDisplayName: String,
    val mimeType: String,
)
