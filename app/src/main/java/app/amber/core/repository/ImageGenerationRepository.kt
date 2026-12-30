package app.amber.core.repository

import app.amber.ai.provider.providers.OpenAIProvider
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import android.content.Context
import android.graphics.BitmapFactory
import app.amber.ai.provider.ImageReference
import app.amber.feature.miniapp.MiniAppUrlGuard
import app.amber.feature.miniapp.MiniAppHttpClient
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
    private val personaImage: suspend (Uuid) -> ByteArray? = { null },
) {
    private val urlGuard = MiniAppUrlGuard()
    private val remoteImages by lazy { MiniAppHttpClient(urlGuard) }
    private val mediaSources = SafeMediaSourceResolver(context, workspaceManager)

    /**
     * Generate images for the chat tool. Persists to the conversation's
     * private dir; does NOT touch the gallery DB.
     *
     * P6-02: pass [mode] = EDIT with a [sourceImageUrl] to request an edit of
     * an existing image (see [resolveReference] for the controlled-reference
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
        referenceImages: List<ImageReference> = emptyList(),
        resolution: String? = null,
    ): Result<List<GeneratedImageFile>> {
        val createdFiles = mutableListOf<File>()
        return runCatching {
            val invocation = invoke(modelId, prompt, aspectRatio, numOfImages, conversationId, mode,
                referenceImages.ifEmpty { sourceImageUrl?.let { listOf(ImageReference(it)) }.orEmpty() }, resolution)
            require(invocation.results.isNotEmpty()) { "Image generation returned no images" }
            val dir = filesManager.getChatImagesDir(conversationId)
            invocation.results.mapIndexed { index, item ->
                val timestamp = System.currentTimeMillis()
                val extension = SafeMediaSourceResolver.extensionForMime(item.mimeType) ?: "png"
                val filename = "${timestamp}_$index.$extension"
                val file = File(dir, filename)
                // Track only paths that did not exist before this invocation;
                // a failed write must never remove an older generated image.
                if (!file.exists()) createdFiles += file
                filesManager.createImageFileFromBase64(item.data, file.absolutePath)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                val actualSize = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    "${bounds.outWidth}x${bounds.outHeight}"
                } else invocation.requestSize
                GeneratedImageFile(
                    file = file,
                    relativePath = "chat_images/${conversationId}/${file.name}",
                    modelDisplayName = invocation.modelDisplayName,
                    mimeType = item.mimeType,
                    actualSize = actualSize,
                    resolution = invocation.resolution ?: actualSize,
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
        val model = settingsStore.settingsFlow.value.getCurrentImageGenerationModel() ?: return false
        return supportsEdit(model)
    }

    internal fun supportsEdit(model: app.amber.ai.provider.Model): Boolean {
        val provider = model.findProvider(settingsStore.settingsFlow.value.providers) ?: return false
        return providerCatalog.image(provider).supportsImageEdit(provider, model)
    }

    private suspend fun invoke(
        modelId: Uuid,
        prompt: String,
        aspectRatio: ImageAspectRatio,
        numOfImages: Int,
        conversationId: Uuid,
        mode: ImageGenerationMode,
        references: List<ImageReference>,
        resolution: String?,
    ): Invocation {
        require(prompt.isNotBlank()) { "Prompt must not be blank" }
        require(numOfImages in 1..4) { "numOfImages must be between 1 and 4 (got $numOfImages)" }
        val settings = settingsStore.settingsFlow.first()
        val model = settings.findModelById(modelId) ?: error("Image generation model not found (id=$modelId)")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found for model ${model.displayName}")
        val gateway = providerCatalog.image(provider)
        val bailian = provider is ProviderSetting.OpenAI && OpenAIProvider.usesBailianImageEdit(provider, model.modelId)
        val limit = when {
            bailian -> OpenAIProvider.bailianReferenceLimit(model.modelId)
            provider is ProviderSetting.Google -> 14
            else -> 16
        }
        val edit = mode == ImageGenerationMode.EDIT || references.isNotEmpty()
        if (edit) {
            require(gateway.supportsImageEdit(provider, model)) { "The current image generation model does not support editing images" }
            require(references.isNotEmpty()) { "mode=edit requires a source image URL" }
            require(references.size <= limit) { "${model.modelId} 最多支持 $limit 张参考图" }
        }
        val fixedPreset = provider is ProviderSetting.OpenAI && !bailian
        val params = ImageGenerationParams(
            model = model,
            prompt = promptConfigRepository.effectiveImagePrompt(prompt),
            numOfImages = numOfImages,
            aspectRatio = aspectRatio,
            resolution = when {
                fixedPreset -> null
                bailian && resolution == "4K" -> "2K"
                else -> resolution
            },
            mode = if (edit) ImageGenerationMode.EDIT else ImageGenerationMode.CREATE,
            customHeaders = model.customHeaders,
            customBody = model.customBodies,
        )
        val temporary = mutableListOf<File>()
        try {
            val sources = references.map { ref ->
                ref.copy(source = resolveReference(ref.source, conversationId, bailian, temporary))
            }
            val result = gateway.generateImage(provider, params.copy(
                referenceImages = sources, sourceImageUrl = sources.firstOrNull()?.source,
            ))
            val size = if (provider is ProviderSetting.OpenAI) OpenAIProvider.imageSizeString(params, bailian) else "auto"
            val actualResolution = if (fixedPreset) null else params.resolution ?: "auto"
            return Invocation(result.items, model.displayName, size, actualResolution)
        } finally {
            temporary.forEach { it.delete() }
        }
    }

    /** Keep content and workspace copies alive through the whole multi-image request. */
    private suspend fun resolveReference(
        raw: String,
        conversationId: Uuid,
        bailian: Boolean,
        temporary: MutableList<File>,
    ): String = withContext(Dispatchers.IO) {
        require(raw.isNotBlank() && !raw.startsWith("data:", true)) { "Use a reference URI, not base64" }
        val limit = if (bailian) OpenAIProvider.BAILIAN_EDIT_MAX_SOURCE_BYTES else OpenAIProvider.IMAGE_EDIT_MAX_SOURCE_BYTES
        suspend fun stage(mime: String, write: suspend (java.io.OutputStream) -> Unit): String {
            require(mime in setOf("image/png", "image/jpeg", "image/webp")) { "Unsupported source image format: $mime" }
            val ext = requireNotNull(SafeMediaSourceResolver.extensionForMime(mime))
            val file = File.createTempFile("image-edit-", ".$ext", context.cacheDir)
            temporary += file
            file.outputStream().use { write(it) }
            require(file.length() in 1..limit) { "Image is empty or too large" }
            return "file://$file"
        }
        val url = raw.toHttpUrlOrNull()
        if (url != null) {
            require(url.username.isBlank() && url.password.isBlank()) { "参考图地址不能包含登录凭据" }
            require(url.isHttps) { "远程参考图需要 HTTPS 地址" }
            if (bailian) {
                urlGuard.check(raw)
                return@withContext raw
            }
            val image = remoteImages.fetchImage(raw)
            return@withContext stage(image.contentType) { it.write(image.bytes) }
        }
        if (raw == "persona") {
            require(promptConfigRepository.readImageConfig().personaReference) { "请先在生图设置中启用角色头像参考" }
            val bytes = requireNotNull(personaImage(conversationId)) { "当前角色未配置头像" }
            val format = requireNotNull(app.amber.feature.prompts.detectAvatarMediaFormat(bytes)) { "无法识别角色头像格式" }
            return@withContext stage(format.mimeType) { it.write(bytes) }
        }
        val source = mediaSources.resolve(raw, conversationId.toString())
        require(source.mimeType in setOf("image/png", "image/jpeg", "image/webp")) {
            "Unsupported source image format: ${source.displayName} (png/jpg/jpeg/webp only)"
        }
        val size = source.sizeBytes
        require(size == null || size in 1..limit) { "Source image is empty or too large (max ${limit / (1024 * 1024)}MB)" }
        source.localFile?.takeIf { OpenAIProvider.sourceImageMimeType(it.name) == source.mimeType }?.let {
            return@withContext "file://${it.absolutePath}"
        }
        stage(source.mimeType) { source.copyTo(it, limit) }
    }

    private data class Invocation(
        val results: List<app.amber.ai.ui.ImageGenerationItem>,
        val modelDisplayName: String,
        val requestSize: String,
        val resolution: String?,
    )

}

/** Result handle for a single generated image written to disk. */
data class GeneratedImageFile(
    val file: File,
    /** Path relative to `filesDir`, e.g. `"images/1234_foo_0.png"`. */
    val relativePath: String,
    val modelDisplayName: String,
    val mimeType: String,
    val actualSize: String = "auto",
    val resolution: String = "auto",
) {
    val actualAspectRatio: String? get() {
        val width = actualSize.substringBefore('x').toIntOrNull() ?: return null
        val height = actualSize.substringAfter('x').toIntOrNull() ?: return null
        val divisor = width.toBigInteger().gcd(height.toBigInteger()).toInt()
        return "${width / divisor}:${height / divisor}"
    }
}
