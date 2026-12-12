package app.amber.feature.ui.components.ai

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.MAX_CLOUD_RELAY_MEDIA_BYTES
import app.amber.ai.util.MAX_INLINE_MEDIA_BYTES
import app.amber.ai.util.MEDIA_METADATA_DURATION_SECONDS
import app.amber.ai.util.MEDIA_METADATA_FILE_NAME
import app.amber.ai.util.MEDIA_METADATA_FILE_SIZE_BYTES
import app.amber.ai.util.MEDIA_METADATA_THUMBNAIL_PATH
import app.amber.core.ai.transformers.DocumentAsPromptTransformer
import app.amber.core.ai.vision.ImageAttachmentValidator
import app.amber.agent.R
import app.amber.core.files.FilesManager
import app.amber.feature.ui.hooks.ChatInputAttachmentImport
import app.amber.feature.ui.hooks.ChatInputAttachmentKind
import app.amber.feature.ui.hooks.ChatInputState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.Locale
import kotlin.uuid.Uuid

private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "m4v", "webm", "mkv", "3gp", "3gpp", "mpeg", "mpg")
private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "wave", "m4a", "aac", "ogg", "oga", "opus", "flac", "weba")
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif", "bmp")

internal fun resolveAttachmentKindFromMimeOrName(
    mimeType: String?,
    displayName: String? = null,
    fallback: ChatInputAttachmentKind = ChatInputAttachmentKind.DOCUMENT,
): ChatInputAttachmentKind {
    val normalizedMime = mimeType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim().orEmpty()
    when {
        normalizedMime.startsWith("video/") -> return ChatInputAttachmentKind.VIDEO
        normalizedMime.startsWith("audio/") || normalizedMime == "application/ogg" -> return ChatInputAttachmentKind.AUDIO
        normalizedMime.startsWith("image/") -> return ChatInputAttachmentKind.IMAGE
    }
    val ext = displayName
        ?.substringAfterLast('/', displayName)
        ?.substringAfterLast('.', "")
        ?.takeIf { it.isNotBlank() && it != displayName }
        ?.lowercase(Locale.ROOT)
    return when (ext) {
        in VIDEO_EXTENSIONS -> ChatInputAttachmentKind.VIDEO
        in AUDIO_EXTENSIONS -> ChatInputAttachmentKind.AUDIO
        in IMAGE_EXTENSIONS -> ChatInputAttachmentKind.IMAGE
        else -> fallback
    }
}

internal fun resolveMediaMimeType(
    mimeType: String?,
    displayName: String?,
    kind: ChatInputAttachmentKind,
): String {
    val normalized = mimeType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim().orEmpty()
    when (kind) {
        ChatInputAttachmentKind.VIDEO -> if (normalized.startsWith("video/") && normalized != "video/*") return normalized
        ChatInputAttachmentKind.AUDIO -> if (normalized.startsWith("audio/") && normalized != "audio/*") return normalized
        ChatInputAttachmentKind.IMAGE -> if (normalized.startsWith("image/") && normalized != "image/*") return normalized
        ChatInputAttachmentKind.DOCUMENT -> if (normalized.isNotBlank()) return normalized
    }
    val ext = displayName
        ?.substringAfterLast('/', displayName)
        ?.substringAfterLast('.', "")
        ?.takeIf { it.isNotBlank() && it != displayName }
        ?.lowercase(Locale.ROOT)
    return when (kind) {
        ChatInputAttachmentKind.VIDEO -> when (ext) {
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "mpeg", "mpg" -> "video/mpeg"
            "3gp", "3gpp" -> "video/3gpp"
            else -> "video/mp4"
        }
        ChatInputAttachmentKind.AUDIO -> when (ext) {
            "wav", "wave" -> "audio/wav"
            "m4a" -> "audio/m4a"
            "aac" -> "audio/aac"
            "ogg", "oga", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "webm", "weba" -> "audio/webm"
            else -> "audio/mpeg"
        }
        ChatInputAttachmentKind.IMAGE -> if (normalized.isNotBlank()) normalized else "image/*"
        ChatInputAttachmentKind.DOCUMENT -> if (normalized.isNotBlank()) normalized else "application/octet-stream"
    }
}

private fun Uri.attachmentFallbackName(kind: ChatInputAttachmentKind): String = when (kind) {
    ChatInputAttachmentKind.IMAGE -> "image"
    ChatInputAttachmentKind.VIDEO -> "video"
    ChatInputAttachmentKind.AUDIO -> "audio"
    ChatInputAttachmentKind.DOCUMENT -> "file"
}

private fun attachmentMimeFallback(kind: ChatInputAttachmentKind): String = when (kind) {
    ChatInputAttachmentKind.IMAGE -> "image/*"
    ChatInputAttachmentKind.VIDEO -> "video/mp4"
    ChatInputAttachmentKind.AUDIO -> "audio/mpeg"
    ChatInputAttachmentKind.DOCUMENT -> "application/octet-stream"
}

private fun attachmentPart(
    uri: Uri,
    kind: ChatInputAttachmentKind,
    displayName: String,
    mimeType: String,
    metadata: JsonObject? = null,
): UIMessagePart = when (kind) {
    ChatInputAttachmentKind.IMAGE -> UIMessagePart.Image(uri.toString())
    ChatInputAttachmentKind.VIDEO -> UIMessagePart.Video(
        url = uri.toString(),
        mime = mimeType,
        metadata = metadata,
    )
    ChatInputAttachmentKind.AUDIO -> UIMessagePart.Audio(
        url = uri.toString(),
        fileName = displayName,
        mime = mimeType,
        metadata = metadata,
    )
    ChatInputAttachmentKind.DOCUMENT -> UIMessagePart.Document(
        url = uri.toString(),
        fileName = displayName,
        mime = mimeType,
    )
}

internal fun attachmentReadWarning(content: String, readFailureMessage: String): String? {
    val parserFailure = content.startsWith("[ERROR,") ||
        content.startsWith("Error parsing PDF file:", ignoreCase = true) ||
        content.startsWith("Error parsing DOCX file:", ignoreCase = true) ||
        content.startsWith("Error parsing document XML:", ignoreCase = true) ||
        content.startsWith("Error parsing PPTX file:", ignoreCase = true) ||
        content.startsWith("Error parsing EPUB file:", ignoreCase = true) ||
        content.startsWith("Unable to find document content in DOCX file") ||
        content.startsWith("No slides found in PPTX file") ||
        content.startsWith("No readable slides in PPTX file") ||
        content.startsWith("Unable to find OPF file in EPUB") ||
        content.startsWith("Unable to read OPF file in EPUB") ||
        content.startsWith("No readable content found in EPUB file")
    return readFailureMessage.takeIf { parserFailure }
}

private fun attachmentWasTruncated(content: String): Boolean =
    "[TRUNCATED:" in content

/** Owns one composer's attachment import transactions; accepted parts remain in ChatInputState. */
internal class ChatAttachmentImporter(
    private val state: ChatInputState,
    private val filesManager: FilesManager,
    private val context: Context,
    private val scope: CoroutineScope,
    private val attachmentReadFailureMessage: String,
    private val showError: (String) -> Unit,
    private val isCloudOrMacTarget: () -> Boolean = { false },
) {
    private fun mediaSizeLimitBytes(): Long =
        if (isCloudOrMacTarget()) MAX_CLOUD_RELAY_MEDIA_BYTES else MAX_INLINE_MEDIA_BYTES

    private fun mediaSizeLimitErrorMessage(sizeBytes: Long): String {
        val label = ImageAttachmentValidator.formatMegabytes(sizeBytes)
        return if (isCloudOrMacTarget()) {
            context.getString(R.string.media_attachment_error_cloud_limit, label)
        } else {
            context.getString(R.string.media_attachment_error_local_limit, label)
        }
    }

    private fun extractMediaMetadata(
        copiedFile: File,
        kind: ChatInputAttachmentKind,
        displayName: String,
        sizeBytes: Long?,
    ): JsonObject? {
        if (kind != ChatInputAttachmentKind.VIDEO && kind != ChatInputAttachmentKind.AUDIO) return null
        var durationSeconds: Double? = null
        var width: Int? = null
        var height: Int? = null
        var thumbnailUri: String? = null

        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(copiedFile.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.takeIf { it > 0L }
                    ?.let { durationSeconds = it / 1000.0 }
                if (kind == ChatInputAttachmentKind.VIDEO) {
                    width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                    height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                    val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (rotation == 90 || rotation == 270) {
                        val tmp = width
                        width = height
                        height = tmp
                    }
                    val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    if (frame != null) {
                        try {
                            val thumbDir = File(context.cacheDir, "video_thumbs").apply { mkdirs() }
                            val thumbFile = File(thumbDir, "${copiedFile.nameWithoutExtension}.jpg")
                            val scaled = scaleThumbnailIfNeeded(frame, maxEdge = 480)
                            try {
                                thumbFile.outputStream().use { out ->
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
                                }
                                thumbnailUri = thumbFile.toUri().toString()
                            } finally {
                                if (scaled !== frame) scaled.recycle()
                            }
                        } finally {
                            frame.recycle()
                        }
                    }
                }
            } finally {
                runCatching { retriever.release() }
            }
        }

        return buildJsonObject {
            if (displayName.isNotBlank()) put(MEDIA_METADATA_FILE_NAME, displayName)
            if (sizeBytes != null && sizeBytes > 0L) put(MEDIA_METADATA_FILE_SIZE_BYTES, sizeBytes)
            durationSeconds?.let { put(MEDIA_METADATA_DURATION_SECONDS, it) }
            thumbnailUri?.let { put(MEDIA_METADATA_THUMBNAIL_PATH, it) }
            width?.takeIf { it > 0 }?.let { put("app.amber.media.width", it) }
            height?.takeIf { it > 0 }?.let { put("app.amber.media.height", it) }
        }
    }

    private fun scaleThumbnailIfNeeded(source: Bitmap, maxEdge: Int): Bitmap {
        val w = source.width
        val h = source.height
        val longest = maxOf(w, h)
        if (longest <= maxEdge || w <= 0 || h <= 0) return source
        val scale = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            source,
            (w * scale).toInt().coerceAtLeast(1),
            (h * scale).toInt().coerceAtLeast(1),
            true,
        )
    }

    private suspend fun sourceSizeBytes(uri: Uri): Long? = withContext(Dispatchers.IO) {
        if (uri.scheme == "file") {
            return@withContext runCatching { uri.toFile() }
                .getOrNull()
                ?.takeIf { it.isFile }
                ?.length()
        }
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                    cursor.getLong(index)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    fun importAttachment(
        ownerConversationId: String,
        sourceUri: Uri,
        kind: ChatInputAttachmentKind,
        displayName: String? = null,
        mimeType: String? = null,
        existingImport: ChatInputAttachmentImport? = null,
        autoRouteKind: Boolean = false,
        onComplete: () -> Unit = {},
    ): Job {
        return scope.launch {
            var import: ChatInputAttachmentImport? = null
            var copiedUri: Uri? = null

            fun markFailed(message: String, sizeBytes: Long? = null): Boolean {
                val currentImport = import ?: return false
                return state.failAttachmentImport(
                    conversationId = ownerConversationId,
                    importId = currentImport.id,
                    errorMessage = message,
                    sizeBytes = sizeBytes,
                )
            }

            fun deleteCopiedFile() {
                copiedUri?.let { uri ->
                    // FilesManager deletion is app-scoped, so it remains
                    // valid even when the composable scope is cancelled.
                    filesManager.deleteChatFiles(listOf(uri))
                    copiedUri = null
                }
            }

            try {
                val rawName = displayName ?: withContext(Dispatchers.IO) {
                    filesManager.getFileNameFromUri(sourceUri)
                        ?: sourceUri.lastPathSegment
                }
                val rawMime = mimeType ?: withContext(Dispatchers.IO) {
                    filesManager.getFileMimeType(sourceUri)
                }
                val effectiveKind = if (autoRouteKind && existingImport == null) {
                    resolveAttachmentKindFromMimeOrName(rawMime, rawName, fallback = kind)
                } else {
                    existingImport?.kind ?: kind
                }
                val resolvedName = rawName?.takeIf { it.isNotBlank() } ?: sourceUri.attachmentFallbackName(effectiveKind)
                val resolvedMime = resolveMediaMimeType(rawMime, resolvedName, effectiveKind)
                val sourceSize = existingImport?.sizeBytes ?: sourceSizeBytes(sourceUri)

                // Pre-copy size gate via OpenableColumns.SIZE to prevent reading oversized media into memory/storage.
                if (effectiveKind == ChatInputAttachmentKind.VIDEO || effectiveKind == ChatInputAttachmentKind.AUDIO) {
                    val limitBytes = mediaSizeLimitBytes()
                    if (sourceSize != null && sourceSize > limitBytes) {
                        val errorMsg = mediaSizeLimitErrorMessage(sourceSize)
                        if (existingImport != null) {
                            import = existingImport
                            markFailed(errorMsg, sourceSize)
                        }
                        showError(errorMsg)
                        return@launch
                    }
                }

                import = existingImport ?: state.beginAttachmentImport(
                    conversationId = ownerConversationId,
                    sourceUri = sourceUri,
                    displayName = resolvedName,
                    mimeType = resolvedMime,
                    kind = effectiveKind,
                    sizeBytes = sourceSize,
                )
                if (import == null) return@launch

                // Record the URI before returning to the composer: cancellation can
                // interrupt that return before an outer assignment receives the copy.
                withContext(NonCancellable + Dispatchers.IO) {
                    copiedUri = filesManager.createChatFilesByContents(listOf(sourceUri)).firstOrNull()
                }
                currentCoroutineContext().ensureActive()

                if (copiedUri == null) {
                    val accepted = markFailed(
                        message = context.getString(R.string.parity_attachment_import_failed_detail),
                        sizeBytes = sourceSize,
                    )
                    if (accepted) {
                        showError(context.getString(R.string.parity_attachment_import_failed, resolvedName))
                    }
                    return@launch
                }

                val copiedFile = withContext(Dispatchers.IO) {
                    runCatching { copiedUri!!.toFile().takeIf { it.isFile } }.getOrNull()
                }
                val copiedSizeBytes = copiedFile?.length()

                if (effectiveKind == ChatInputAttachmentKind.VIDEO || effectiveKind == ChatInputAttachmentKind.AUDIO) {
                    val limitBytes = mediaSizeLimitBytes()
                    if (copiedSizeBytes != null && copiedSizeBytes > limitBytes) {
                        deleteCopiedFile()
                        state.removeAttachmentImport(import!!.id)
                        showError(mediaSizeLimitErrorMessage(copiedSizeBytes))
                        return@launch
                    }
                }

                val mediaMetadata = if (copiedFile != null) {
                    withContext(Dispatchers.IO) {
                        extractMediaMetadata(
                            copiedFile = copiedFile,
                            kind = effectiveKind,
                            displayName = import!!.displayName,
                            sizeBytes = copiedSizeBytes ?: sourceSize,
                        )
                    }
                } else {
                    null
                }
                currentCoroutineContext().ensureActive()

                val part = attachmentPart(
                    uri = copiedUri!!,
                    kind = effectiveKind,
                    displayName = import!!.displayName,
                    mimeType = import!!.mimeType,
                    metadata = mediaMetadata,
                )
                val documentReadReport = if (part is UIMessagePart.Document) {
                    try {
                        DocumentAsPromptTransformer.extractText(part)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        "[ERROR, ${error.message.orEmpty()}]"
                    }
                } else {
                    null
                }
                currentCoroutineContext().ensureActive()

                val applied = state.completeAttachmentImport(
                    conversationId = ownerConversationId,
                    importId = import!!.id,
                    part = part,
                    sizeBytes = copiedSizeBytes,
                    textWasTruncated = documentReadReport?.let(::attachmentWasTruncated) == true,
                    readWarning = documentReadReport?.let {
                        attachmentReadWarning(it, attachmentReadFailureMessage)
                    },
                )
                if (applied) {
                    // The state now owns this URI. A later cancellation must
                    // not delete a ready attachment that has already landed.
                    copiedUri = null
                    onComplete()
                } else {
                    // The import finished after the item was removed or its
                    // chat changed. Do not leak its private copy into the next chat.
                    deleteCopiedFile()
                }
            } catch (error: CancellationException) {
                deleteCopiedFile()
                val currentImport = import
                if (currentImport != null) {
                    withContext(NonCancellable) {
                        state.failAttachmentImport(
                            conversationId = ownerConversationId,
                            importId = currentImport.id,
                            errorMessage = context.getString(R.string.parity_attachment_import_failed_detail),
                        )
                    }
                }
                throw error
            } catch (error: Throwable) {
                deleteCopiedFile()
                val accepted = markFailed(
                    message = context.getString(R.string.parity_attachment_import_failed_detail),
                )
                if (accepted) {
                    showError(context.getString(
                        R.string.parity_attachment_import_failed,
                        import?.displayName ?: sourceUri.lastPathSegment ?: "file",
                    ))
                }
            }
        }
    }

    fun retryAttachmentImport(conversationId: String, import: ChatInputAttachmentImport) {
        val retried = state.retryAttachmentImport(conversationId, import.id) ?: return
        importAttachment(
            ownerConversationId = conversationId,
            sourceUri = Uri.parse(retried.sourceUri),
            kind = retried.kind,
            displayName = retried.displayName,
            mimeType = retried.mimeType,
            existingImport = retried,
        )
    }

    fun importPastedTextFile(ownerConversationId: String, text: String) {
        scope.launch {
            val import = state.beginAttachmentImport(
                conversationId = ownerConversationId,
                sourceUri = Uri.parse("amber-paste://${Uuid.random()}"),
                displayName = "pasted_text.txt",
                mimeType = "text/plain",
                kind = ChatInputAttachmentKind.DOCUMENT,
            ) ?: return@launch
            var document: UIMessagePart.Document? = null
            try {
                // A long paste is materialized as an app-owned upload. Keep it
                // behind the same import token so clear/switch invalidates the
                // completion before it can append a late document. Record its URI
                // inside the block so a cancelled return cannot hide it from cleanup.
                withContext(NonCancellable + Dispatchers.IO) {
                    document = filesManager.createChatTextFile(text)
                }
                currentCoroutineContext().ensureActive()
                val documentReadReport = try {
                    DocumentAsPromptTransformer.extractText(document!!)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    "[ERROR, ${error.message.orEmpty()}]"
                }
                currentCoroutineContext().ensureActive()
                val applied = state.completeAttachmentImport(
                    conversationId = ownerConversationId,
                    importId = import.id,
                    part = document!!,
                    sizeBytes = withContext(Dispatchers.IO) {
                        runCatching { document!!.url.toUri().toFile().takeIf { it.isFile }?.length() }.getOrNull()
                    },
                    textWasTruncated = attachmentWasTruncated(documentReadReport),
                    readWarning = attachmentReadWarning(
                        documentReadReport,
                        attachmentReadFailureMessage,
                    ),
                )
                if (applied) {
                    // The composer now owns the part and its discard path can
                    // release it if the user clears the unsent draft.
                    document = null
                } else {
                    filesManager.deleteChatFiles(listOf(document!!.url.toUri()))
                    document = null
                }
            } catch (error: CancellationException) {
                document?.let { filesManager.deleteChatFiles(listOf(it.url.toUri())) }
                state.removeAttachmentImport(import.id)
                throw error
            } catch (_: Throwable) {
                document?.let { filesManager.deleteChatFiles(listOf(it.url.toUri())) }
                state.removeAttachmentImport(import.id)
            }
        }
    }
}
