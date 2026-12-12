package app.amber.core.ai.vision

import android.content.Context
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.ImageEncodingException
import app.amber.ai.util.MAX_CLOUD_RELAY_MEDIA_BYTES
import app.amber.ai.util.MAX_INLINE_MEDIA_BYTES
import app.amber.ai.util.OFFICIAL_OPENAI_AUDIO_FORMATS
import app.amber.ai.util.encodeBase64
import app.amber.ai.util.isOfficialOpenAIBaseUrl
import app.amber.ai.util.localFileFromUrl
import app.amber.ai.util.mediaFileSizeBytes
import app.amber.ai.util.resolveOpenAIAudioFormatOrNull
import app.amber.agent.R
import app.amber.core.settings.Settings
import app.amber.core.settings.findModelById
import app.amber.core.settings.findProvider
import app.amber.core.settings.getCurrentChatModel
import java.util.Locale

private const val MAX_IMAGES_PER_MESSAGE = 4
internal const val MAX_MEDIA_ATTACHMENTS_PER_MESSAGE = 6

enum class ImageAttachmentStatusKind {
    CHECKING,
    READY,
    FALLBACK,
    BLOCKED,
}

data class ImageAttachmentStatus(
    val kind: ImageAttachmentStatusKind,
    val message: String,
) {
    val blocksSend: Boolean get() = kind == ImageAttachmentStatusKind.BLOCKED
}

/**
 * Text resolved at the UI/runtime boundary. Keeping the resolved values in a
 * small immutable object makes the validator deterministic in JVM tests while
 * allowing Chat and Council to use their app-localized Context.
 */
data class ImageAttachmentStrings(
    val checking: String,
    val ready: String,
    val fallback: String,
    val tooManyImages: (Int) -> String,
    val selectModel: String,
    val visionModelMissing: String,
    val visionModelUnsupported: String,
    val visionProviderMissing: String,
    val fileMissing: String,
    val sourceUnsupported: String,
    val heicRequiresAndroid9: String,
    val avifRequiresAndroid12: String,
    val decodeFailed: String,
    val mimeUnsupported: String,
    val unreadable: (String) -> String,
    val unknownError: String,
    val health: VisionModelHealthStrings,
    val videoReady: String = "The current model can read this video",
    val audioReady: String = "The current model can read this audio",
    val tooManyMedia: (Int) -> String = { count -> "At most $count media attachments can be sent at once" },
    val mediaModelMissingVideo: String = "The current model does not have video input enabled. Switch to a model that supports video, or enable Video in Edit Model.",
    val mediaModelMissingAudio: String = "The current model does not have audio input enabled. Switch to a model that supports audio, or enable Audio in Edit Model.",
    val protocolResponsesUnsupported: String = "OpenAI Responses API does not support native video/audio attachments yet. Turn off Responses mode (audio only) or switch to a Gemini model.",
    val protocolAnthropicUnsupported: String = "Claude protocol does not support native video/audio attachments yet. Switch to Gemini or another model that supports it.",
    val protocolOpenAIOfficialVideoUnsupported: String = "OpenAI official API does not support sending video files directly. Switch to Gemini or another model that supports video.",
    val protocolOpenAIOfficialAudioFormatUnsupported: String = "OpenAI official API audio only supports MP3 / WAV format. Convert the file or switch to a Gemini model.",
    val mediaFileMissingVideo: String = "Video file is missing or unavailable",
    val mediaFileMissingAudio: String = "Audio file is missing or unavailable",
    val mediaSourceUnsupported: String = "This media source is not supported",
    val mediaLocalLimitExceeded: (String) -> String = { sizeLabel -> "Local media attachment limit is 15 MB (current $sizeLabel)" },
    val mediaLocalTotalLimitExceeded: (String) -> String = { sizeLabel -> "Combined media attachments per message cannot exceed 15 MB (current $sizeLabel)" },
    val mediaCloudLimitExceeded: (String) -> String = { sizeLabel -> "Cloud/Mac mode single attachment limit is 8 MB (current $sizeLabel). Compress it or switch to a local model." },
) {
    companion object {
        fun english(): ImageAttachmentStrings = ImageAttachmentStrings(
            checking = "Checking image",
            ready = "The current model can read this image",
            fallback = "The vision model will read this image first",
            tooManyImages = { count -> "At most $count images can be sent at once" },
            selectModel = "Select a model first",
            visionModelMissing = "Configure a vision recognition model first",
            visionModelUnsupported = "The vision recognition model does not support image input",
            visionProviderMissing = "The vision recognition model's provider is unavailable",
            fileMissing = "The image file is missing or was deleted",
            sourceUnsupported = "This image source is not supported",
            heicRequiresAndroid9 = "HEIC images require Android 9 or later",
            avifRequiresAndroid12 = "AVIF images require Android 12 or later",
            decodeFailed = "The image format could not be decoded (unsupported format or corrupt file)",
            mimeUnsupported = "This image format is not supported (JPEG/PNG/WebP/GIF/HEIC/AVIF supported)",
            unreadable = { detail -> "The image cannot be read: $detail" },
            unknownError = "Unknown image error",
            health = VisionModelHealthStrings.english(),
        )

        fun from(context: Context): ImageAttachmentStrings = ImageAttachmentStrings(
            checking = context.getString(R.string.image_attachment_status_checking),
            ready = context.getString(R.string.image_attachment_status_ready),
            fallback = context.getString(R.string.image_attachment_status_fallback),
            tooManyImages = { count -> context.getString(R.string.image_attachment_error_too_many, count) },
            selectModel = context.getString(R.string.image_attachment_error_select_model),
            visionModelMissing = context.getString(R.string.image_attachment_error_vision_model_missing),
            visionModelUnsupported = context.getString(R.string.image_attachment_error_vision_model_unsupported),
            visionProviderMissing = context.getString(R.string.image_attachment_error_vision_provider_missing),
            fileMissing = context.getString(R.string.image_attachment_error_file_missing),
            sourceUnsupported = context.getString(R.string.image_attachment_error_source_unsupported),
            heicRequiresAndroid9 = context.getString(R.string.image_attachment_error_heic_requires_android_9),
            avifRequiresAndroid12 = context.getString(R.string.image_attachment_error_avif_requires_android_12),
            decodeFailed = context.getString(R.string.image_attachment_error_decode_failed),
            mimeUnsupported = context.getString(R.string.image_attachment_error_mime_unsupported),
            unreadable = { detail -> context.getString(R.string.image_attachment_error_unreadable, detail) },
            unknownError = context.getString(R.string.image_attachment_error_unknown),
            health = VisionModelHealthStrings.from(context),
            videoReady = context.getString(R.string.media_attachment_status_video_ready),
            audioReady = context.getString(R.string.media_attachment_status_audio_ready),
            tooManyMedia = { count -> context.getString(R.string.media_attachment_error_too_many, count) },
            mediaModelMissingVideo = context.getString(R.string.media_attachment_error_model_missing_video),
            mediaModelMissingAudio = context.getString(R.string.media_attachment_error_model_missing_audio),
            protocolResponsesUnsupported = context.getString(R.string.media_attachment_error_protocol_responses),
            protocolAnthropicUnsupported = context.getString(R.string.media_attachment_error_protocol_anthropic),
            protocolOpenAIOfficialVideoUnsupported = context.getString(R.string.media_attachment_error_protocol_openai_official_video),
            protocolOpenAIOfficialAudioFormatUnsupported = context.getString(R.string.media_attachment_error_protocol_openai_official_audio_format),
            mediaFileMissingVideo = context.getString(R.string.media_attachment_error_video_missing),
            mediaFileMissingAudio = context.getString(R.string.media_attachment_error_audio_missing),
            mediaSourceUnsupported = context.getString(R.string.media_attachment_error_source_unsupported),
            mediaLocalLimitExceeded = { sizeLabel -> context.getString(R.string.media_attachment_error_local_limit, sizeLabel) },
            mediaLocalTotalLimitExceeded = { sizeLabel -> context.getString(R.string.media_attachment_error_local_total_limit, sizeLabel) },
            mediaCloudLimitExceeded = { sizeLabel -> context.getString(R.string.media_attachment_error_cloud_limit, sizeLabel) },
        )
    }
}

object ImageAttachmentValidator {
    fun checking(strings: ImageAttachmentStrings = ImageAttachmentStrings.english()): ImageAttachmentStatus =
        ImageAttachmentStatus(ImageAttachmentStatusKind.CHECKING, strings.checking)

    fun formatMegabytes(bytes: Long): String =
        String.format(Locale.ROOT, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))

    fun inspectImage(
        image: UIMessagePart.Image,
        settings: Settings,
        strings: ImageAttachmentStrings = ImageAttachmentStrings.english(),
    ): ImageAttachmentStatus {
        image.encodeBase64(withPrefix = false).getOrElse { error ->
            return ImageAttachmentStatus(
                kind = ImageAttachmentStatusKind.BLOCKED,
                message = readableImageError(error, strings),
            )
        }

        val chatModel = settings.getCurrentChatModel()
        if (chatModel == null) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.selectModel)
        }
        if (Modality.IMAGE in chatModel.inputModalities) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.READY, strings.ready)
        }

        val visionModel = settings.findModelById(settings.ocrModelId)
            ?: return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.visionModelMissing)
        if (Modality.IMAGE !in visionModel.inputModalities) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.visionModelUnsupported)
        }
        if (visionModel.findProvider(settings.providers) == null) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.visionProviderMissing)
        }
        return ImageAttachmentStatus(ImageAttachmentStatusKind.FALLBACK, strings.fallback)
    }

    fun inspectVideo(
        video: UIMessagePart.Video,
        settings: Settings,
        isCloudOrMacTarget: Boolean = false,
        strings: ImageAttachmentStrings = ImageAttachmentStrings.english(),
    ): ImageAttachmentStatus {
        validateMediaSourceAndSize(
            url = video.url,
            metadataBytes = video.mediaFileSizeBytes(),
            isVideo = true,
            isCloudOrMacTarget = isCloudOrMacTarget,
            strings = strings,
        )?.let { return it }

        if (isCloudOrMacTarget) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.READY, strings.videoReady)
        }

        val chatModel = settings.getCurrentChatModel()
            ?: return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.selectModel)
        if (Modality.VIDEO !in chatModel.inputModalities) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.mediaModelMissingVideo)
        }
        val provider = resolveEffectiveProvider(chatModel, settings)
        protocolBlockingMessageForVideo(provider, strings)?.let { msg ->
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, msg)
        }
        return ImageAttachmentStatus(ImageAttachmentStatusKind.READY, strings.videoReady)
    }

    fun inspectAudio(
        audio: UIMessagePart.Audio,
        settings: Settings,
        isCloudOrMacTarget: Boolean = false,
        strings: ImageAttachmentStrings = ImageAttachmentStrings.english(),
    ): ImageAttachmentStatus {
        validateMediaSourceAndSize(
            url = audio.url,
            metadataBytes = audio.mediaFileSizeBytes(),
            isVideo = false,
            isCloudOrMacTarget = isCloudOrMacTarget,
            strings = strings,
        )?.let { return it }

        if (isCloudOrMacTarget) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.READY, strings.audioReady)
        }

        val chatModel = settings.getCurrentChatModel()
            ?: return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.selectModel)
        if (Modality.AUDIO !in chatModel.inputModalities) {
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.mediaModelMissingAudio)
        }
        val provider = resolveEffectiveProvider(chatModel, settings)
        protocolBlockingMessageForAudio(provider, audio, strings)?.let { msg ->
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, msg)
        }
        return ImageAttachmentStatus(ImageAttachmentStatusKind.READY, strings.audioReady)
    }

    fun firstBlockingIssue(
        parts: List<UIMessagePart>,
        settings: Settings,
        strings: ImageAttachmentStrings = ImageAttachmentStrings.english(),
        isCloudOrMacTarget: Boolean = false,
    ): ImageAttachmentStatus? {
        val images = parts.filterIsInstance<UIMessagePart.Image>()
        val videos = parts.filterIsInstance<UIMessagePart.Video>()
        val audios = parts.filterIsInstance<UIMessagePart.Audio>()
        val totalMediaCount = images.size + videos.size + audios.size

        if (!isCloudOrMacTarget && images.size > MAX_IMAGES_PER_MESSAGE) {
            return ImageAttachmentStatus(
                kind = ImageAttachmentStatusKind.BLOCKED,
                message = strings.tooManyImages(MAX_IMAGES_PER_MESSAGE),
            )
        }
        if (totalMediaCount > MAX_MEDIA_ATTACHMENTS_PER_MESSAGE) {
            return ImageAttachmentStatus(
                kind = ImageAttachmentStatusKind.BLOCKED,
                message = strings.tooManyMedia(MAX_MEDIA_ATTACHMENTS_PER_MESSAGE),
            )
        }

        if (isCloudOrMacTarget) {
            // Cloud/Mac relay validates each video/audio source + 8 MB relay cap.
            videos.asSequence()
                .map { inspectVideo(it, settings, isCloudOrMacTarget = true, strings = strings) }
                .firstOrNull { it.blocksSend }
                ?.let { return it }
            audios.asSequence()
                .map { inspectAudio(it, settings, isCloudOrMacTarget = true, strings = strings) }
                .firstOrNull { it.blocksSend }
                ?.let { return it }
            return null
        }

        // Strict AND conjunction: every present modality (Image, Video, Audio) must pass Layer A + Layer B + size.
        videos.asSequence()
            .map { inspectVideo(it, settings, isCloudOrMacTarget = false, strings = strings) }
            .firstOrNull { it.blocksSend }
            ?.let { return it }
        audios.asSequence()
            .map { inspectAudio(it, settings, isCloudOrMacTarget = false, strings = strings) }
            .firstOrNull { it.blocksSend }
            ?.let { return it }
        images.asSequence()
            .map { inspectImage(it, settings, strings) }
            .firstOrNull { it.blocksSend }
            ?.let { return it }

        if (videos.isNotEmpty() || audios.isNotEmpty()) {
            val totalBytes = videos.sumOf { resolvePartSizeBytes(it.url, it.mediaFileSizeBytes()) ?: 0L } +
                audios.sumOf { resolvePartSizeBytes(it.url, it.mediaFileSizeBytes()) ?: 0L } +
                images.sumOf { resolvePartSizeBytes(it.url, null) ?: 0L }
            if (totalBytes > MAX_INLINE_MEDIA_BYTES) {
                return ImageAttachmentStatus(
                    kind = ImageAttachmentStatusKind.BLOCKED,
                    message = strings.mediaLocalTotalLimitExceeded(formatMegabytes(totalBytes)),
                )
            }
        }
        return null
    }

    suspend fun firstBlockingIssueForSend(
        parts: List<UIMessagePart>,
        settings: Settings,
        providerCatalog: ProviderCatalog,
        strings: ImageAttachmentStrings = ImageAttachmentStrings.english(),
        isCloudOrMacTarget: Boolean = false,
    ): ImageAttachmentStatus? {
        firstBlockingIssue(parts, settings, strings, isCloudOrMacTarget)?.let { return it }
        if (isCloudOrMacTarget) return null

        val needsVisionFallback = parts.filterIsInstance<UIMessagePart.Image>()
            .map { inspectImage(it, settings, strings) }
            .any { it.kind == ImageAttachmentStatusKind.FALLBACK }
        if (!needsVisionFallback) return null

        val health = VisionModelHealthChecker.probe(settings, providerCatalog, strings.health)
        return if (health.isAvailable) {
            null
        } else {
            ImageAttachmentStatus(
                kind = ImageAttachmentStatusKind.BLOCKED,
                message = health.label,
            )
        }
    }

    internal fun supportsOutboundVideo(model: Model, provider: ProviderSetting?): Boolean {
        if (Modality.VIDEO !in model.inputModalities) return false
        return protocolBlockingMessageForVideo(provider, ImageAttachmentStrings.english()) == null
    }

    internal fun supportsOutboundAudio(model: Model, provider: ProviderSetting?, audio: UIMessagePart.Audio): Boolean {
        if (Modality.AUDIO !in model.inputModalities) return false
        return protocolBlockingMessageForAudio(provider, audio, ImageAttachmentStrings.english()) == null
    }

    private fun resolveEffectiveProvider(model: Model, settings: Settings): ProviderSetting? =
        model.providerOverwrite ?: model.findProvider(settings.providers)

    private fun protocolBlockingMessageForVideo(
        provider: ProviderSetting?,
        strings: ImageAttachmentStrings,
    ): String? = when (provider) {
        is ProviderSetting.Google -> null
        is ProviderSetting.Claude -> strings.protocolAnthropicUnsupported
        is ProviderSetting.OpenAI -> when {
            usesOpenAIResponsesApi(provider) -> strings.protocolResponsesUnsupported
            isOfficialOpenAIBaseUrl(provider.baseUrl) -> strings.protocolOpenAIOfficialVideoUnsupported
            else -> null
        }
        null -> null
    }

    private fun protocolBlockingMessageForAudio(
        provider: ProviderSetting?,
        audio: UIMessagePart.Audio,
        strings: ImageAttachmentStrings,
    ): String? = when (provider) {
        is ProviderSetting.Google -> null
        is ProviderSetting.Claude -> strings.protocolAnthropicUnsupported
        is ProviderSetting.OpenAI -> when {
            usesOpenAIResponsesApi(provider) -> strings.protocolResponsesUnsupported
            isOfficialOpenAIBaseUrl(provider.baseUrl) -> {
                val format = resolveOpenAIAudioFormatOrNull(audio.mime, audio.fileName, audio.url)
                if (format != null && format in OFFICIAL_OPENAI_AUDIO_FORMATS) {
                    null
                } else {
                    strings.protocolOpenAIOfficialAudioFormatUnsupported
                }
            }
            else -> null
        }
        null -> null
    }

    private fun usesOpenAIResponsesApi(provider: ProviderSetting.OpenAI): Boolean =
        provider.useResponseApi ||
            provider.authMode == OpenAIAuthMode.CODEX_OAUTH ||
            provider.authMode == OpenAIAuthMode.CHATGPT_SIWC

    private fun validateMediaSourceAndSize(
        url: String,
        metadataBytes: Long?,
        isVideo: Boolean,
        isCloudOrMacTarget: Boolean,
        strings: ImageAttachmentStrings,
    ): ImageAttachmentStatus? {
        val missingMessage = if (isVideo) strings.mediaFileMissingVideo else strings.mediaFileMissingAudio
        val sizeBytes: Long? = when {
            url.startsWith("file:", ignoreCase = true) -> {
                val file = localFileFromUrl(url)
                if (file == null || !file.exists() || !file.isFile) {
                    return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, missingMessage)
                }
                file.length()
            }
            url.startsWith("data:", ignoreCase = true) -> {
                val raw = url.substringAfter("base64,", "")
                if (raw.isBlank()) {
                    return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.mediaSourceUnsupported)
                }
                (raw.length.toLong() * 3L) / 4L
            }
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> {
                metadataBytes
            }
            else -> {
                return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, strings.mediaSourceUnsupported)
            }
        }

        val limit = if (isCloudOrMacTarget) MAX_CLOUD_RELAY_MEDIA_BYTES else MAX_INLINE_MEDIA_BYTES
        if (sizeBytes != null && sizeBytes > limit) {
            val message = if (isCloudOrMacTarget) {
                strings.mediaCloudLimitExceeded(formatMegabytes(sizeBytes))
            } else {
                strings.mediaLocalLimitExceeded(formatMegabytes(sizeBytes))
            }
            return ImageAttachmentStatus(ImageAttachmentStatusKind.BLOCKED, message)
        }
        return null
    }

    private fun resolvePartSizeBytes(url: String, metadataBytes: Long?): Long? {
        if (metadataBytes != null && metadataBytes > 0L) return metadataBytes
        return when {
            url.startsWith("file:", ignoreCase = true) -> localFileFromUrl(url)?.takeIf { it.isFile }?.length()
            url.startsWith("data:", ignoreCase = true) -> {
                val raw = url.substringAfter("base64,", "")
                if (raw.isBlank()) null else (raw.length.toLong() * 3L) / 4L
            }
            else -> null
        }
    }

    private fun readableImageError(error: Throwable, strings: ImageAttachmentStrings): String {
        val cause = if (error is ImageEncodingException) error.cause ?: error else error
        val message = cause.message.orEmpty()
        return when {
            "File does not exist" in message -> strings.fileMissing
            "Unsupported URL format" in message -> strings.sourceUnsupported
            "HEIC format requires Android 9" in message -> strings.heicRequiresAndroid9
            "AVIF format requires Android 12" in message -> strings.avifRequiresAndroid12
            "Failed to decode image" in message -> strings.decodeFailed
            "Failed to guess MIME type" in message -> strings.mimeUnsupported
            else -> strings.unreadable(message.ifBlank { cause::class.simpleName ?: strings.unknownError })
        }
    }
}
