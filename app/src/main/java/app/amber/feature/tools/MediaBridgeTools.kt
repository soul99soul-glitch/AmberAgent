package app.amber.feature.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.workspace.WorkspaceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.uuid.Uuid

const val TOOL_SEND_TO_CHAT = "send_to_chat"
const val TOOL_SAVE_TO_GALLERY = "save_to_gallery"
const val TOOL_SAVE_TO_DOWNLOADS = "save_to_downloads"
const val TOOL_VIEW_IMAGE = "view_image"

/**
 * Generalized media & file bridge tools connecting screenshots, workspace files,
 * generated assets, chat uploads, and system gallery URIs to the live chat
 * timeline, Android Gallery/Downloads, and multimodal vision inspection.
 */
class MediaBridgeTools(
    private val context: Context,
    private val workspaceManager: WorkspaceManager,
    private val filesManager: FilesManager,
    private val activityStore: AgentToolActivityStore,
) {
    private val resolver = SafeMediaSourceResolver(context, workspaceManager)
    private val exporter = MediaStoreExporter(context)

    fun getTools(conversationId: Uuid?): List<Tool> = listOf(
        conversationId?.let(::createSendToChatTool),
        createSaveToGalleryTool(conversationId),
        createSaveToDownloadsTool(conversationId),
        createViewImageTool(conversationId),
    ).filterNotNull()

    private fun createSendToChatTool(conversationId: Uuid): Tool = Tool(
        name = TOOL_SEND_TO_CHAT,
        description = "Send one or more images, videos, audio clips, or documents directly into the current chat timeline " +
            "so the user can view, preview, save, or share them inline (and find them later in the artifact shelf). " +
            "Accepts virtual/physical screen capture paths (e.g. from screen_screenshot), WebView screenshots, " +
            "/workspace relative paths, chat media/generated images, or MediaStore content:// URIs from media_search. " +
            "Temporary captures are automatically copied to persistent conversation storage so they never expire.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", mediaStringProp("Single file/image path or content:// URI to send to the chat timeline."))
                    put("paths", mediaStringArrayProp("List of 1-10 file/image paths or content:// URIs to send together as an inline gallery/file bundle."))
                    put("caption", mediaStringProp("Optional short caption displayed with the sent media/files."))
                    put("title", mediaStringProp("Optional title override for a single sent file or gallery."))
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackMediaTool(TOOL_SEND_TO_CHAT, "发送到对话流", input) {
                val createdFiles = mutableListOf<File>()
                try {
                    withContext(Dispatchers.IO) {
                        val requestedPaths = extractPaths(input, maxItems = MAX_SEND_ITEMS)
                        val caption = input.optionalString("caption")
                        val title = input.optionalString("title")
                        val sources = requestedPaths.map { resolver.resolve(it, conversationId.toString()) }
                            .distinctBy { it.localFile ?: it.contentUri ?: it.workspaceRelativePath }
                        sources.forEach { it.requireSizeWithin(MAX_CHAT_MEDIA_BYTES) }
                        val targetDir = filesManager.getChatMediaDir(conversationId)

                        val outputParts = mutableListOf<UIMessagePart>()
                        val itemJsonEntries = mutableListOf<kotlinx.serialization.json.JsonObject>()
                        var imageCount = 0
                        var fileCount = 0

                        sources.forEachIndexed { index, resolved ->
                            val persisted = persistToChatMediaDir(
                                resolved = resolved,
                                targetDir = targetDir,
                                overrideName = title.takeIf { sources.size == 1 },
                                createdFiles = createdFiles,
                            )
                            val fileUri = Uri.fromFile(persisted.file).toString()
                            val partMetadata = buildJsonObject {
                                put("source", TOOL_SEND_TO_CHAT)
                                put("source_kind", resolved.sourceKind.wireName)
                                put("name", persisted.displayName)
                                put("mime_type", persisted.mimeType)
                                put("size_bytes", persisted.sizeBytes)
                                if (persisted.width != null) put("width", persisted.width)
                                if (persisted.height != null) put("height", persisted.height)
                                if (index == 0 && !caption.isNullOrBlank()) put("caption", caption)
                                if (index == 0 && !title.isNullOrBlank()) put("title", title)
                            }
                            when {
                                persisted.mimeType.startsWith("image/", ignoreCase = true) -> {
                                    imageCount++
                                    outputParts.add(UIMessagePart.Image(url = fileUri, metadata = partMetadata))
                                }
                                persisted.mimeType.startsWith("video/", ignoreCase = true) -> {
                                    fileCount++
                                    outputParts.add(UIMessagePart.Video(url = fileUri, mime = persisted.mimeType, metadata = partMetadata))
                                }
                                persisted.mimeType.startsWith("audio/", ignoreCase = true) -> {
                                    fileCount++
                                    outputParts.add(
                                        UIMessagePart.Audio(
                                            url = fileUri,
                                            fileName = persisted.displayName,
                                            mime = persisted.mimeType,
                                            metadata = partMetadata,
                                        ),
                                    )
                                }
                                else -> {
                                    fileCount++
                                    outputParts.add(
                                        UIMessagePart.Document(
                                            url = fileUri,
                                            fileName = persisted.displayName,
                                            mime = persisted.mimeType,
                                            metadata = partMetadata,
                                        ),
                                    )
                                }
                            }
                            itemJsonEntries.add(
                                buildJsonObject {
                                    put("name", persisted.displayName)
                                    put("mime_type", persisted.mimeType)
                                    put("size_bytes", persisted.sizeBytes)
                                    put("source_kind", resolved.sourceKind.wireName)
                                    put("url", fileUri)
                                    put("local_path", persisted.file.absolutePath)
                                    if (persisted.width != null) put("width", persisted.width)
                                    if (persisted.height != null) put("height", persisted.height)
                                },
                            )
                        }

                        val summary = buildJsonObject {
                            put("status", "sent")
                            put("count", itemJsonEntries.size)
                            put("image_count", imageCount)
                            put("file_count", fileCount)
                            if (!caption.isNullOrBlank()) put("caption", caption)
                            if (!title.isNullOrBlank()) put("title", title)
                            put("items", buildJsonArray { itemJsonEntries.forEach(::add) })
                        }
                        outputParts.add(UIMessagePart.Text(summary.toString()))
                        outputParts
                    }
                } catch (error: Throwable) {
                    createdFiles.forEach { it.delete() }
                    throw error
                }
            }
        },
    )

    private fun createSaveToGalleryTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_SAVE_TO_GALLERY,
        description = "Save one or more images or videos to the Android system Gallery (Pictures/Amber or Movies/Amber) " +
            "using MediaStore. Accepts virtual/physical screen capture paths, chat images/media, WebView screenshots, " +
            "/workspace files, or MediaStore content:// URIs.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", mediaStringProp("Single image/video path or content:// URI to save to Gallery."))
                    put("paths", mediaStringArrayProp("Optional list of 1-10 image/video paths to save to Gallery."))
                    put("filename", mediaStringProp("Optional output filename (used when saving a single item)."))
                    put("album", mediaStringProp("Optional album subfolder under Pictures/ or Movies/. Defaults to 'Amber'."))
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackMediaTool(TOOL_SAVE_TO_GALLERY, "保存到相册", input, runtime = "MediaStore") {
                exportMedia(input, conversationId, MediaExportTarget.GALLERY, "gallery", "album")
            }
        },
    )

    private fun createSaveToDownloadsTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_SAVE_TO_DOWNLOADS,
        description = "Export one or more files (PDF, Office docs, archives, text, images, audio, video) to the " +
            "public Android Downloads directory (Downloads/Amber) using MediaStore. Accepts /workspace files, " +
            "screenshots, chat media/uploads, or content:// URIs.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", mediaStringProp("Single file path or content:// URI to export to Downloads."))
                    put("paths", mediaStringArrayProp("Optional list of 1-10 file paths to export to Downloads."))
                    put("filename", mediaStringProp("Optional output filename (used when exporting a single item)."))
                    put("subdir", mediaStringProp("Optional subfolder under Downloads/. Defaults to 'Amber'."))
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackMediaTool(TOOL_SAVE_TO_DOWNLOADS, "保存到下载目录", input, runtime = "MediaStore") {
                exportMedia(input, conversationId, MediaExportTarget.DOWNLOADS, "downloads", "subdir")
            }
        },
    )

    private suspend fun exportMedia(
        input: JsonElement,
        conversationId: Uuid?,
        target: MediaExportTarget,
        destination: String,
        subdirKey: String,
    ): List<UIMessagePart> {
        val paths = extractPaths(input, maxItems = MAX_EXPORT_ITEMS)
        val name = input.optionalString("filename").takeIf { paths.size == 1 }
        val subdir = input.optionalString(subdirKey)
        val results = mutableListOf<MediaExportResult>()
        val errors = mutableListOf<kotlinx.serialization.json.JsonObject>()
        for (path in paths) {
            try {
                val source = resolver.resolve(path, conversationId?.toString())
                results += exporter.export(source, target, name, subdir)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (paths.size == 1) throw error
                errors += buildJsonObject {
                    put("path", path)
                    put("error", error.message ?: error.javaClass.simpleName)
                }
            }
        }
        return buildExportSummary(destination, results, errors)
    }

    private fun createViewImageTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_VIEW_IMAGE,
        description = "Inspect one or more local/gallery/workspace/capture images visually so the multimodal model " +
            "can see their contents. Automatically downscales large photos safely. Ideal for inspecting photos found " +
            "by media_search, rendered PDF pages, workspace charts, or previously captured screenshots.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", mediaStringProp("Single image path or content://media/... URI to inspect."))
                    put("paths", mediaStringArrayProp("Optional list of 1-4 image paths or URIs to inspect together."))
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackMediaTool(TOOL_VIEW_IMAGE, "查看图片", input, runtime = "Vision inspect") {
                withContext(Dispatchers.IO) {
                    val requestedPaths = extractPaths(input, maxItems = MAX_VIEW_IMAGES)
                    val convIdStr = conversationId?.toString()
                    val cacheDir = File(context.cacheDir, VIEW_IMAGE_CACHE_DIR).apply { mkdirs() }
                    pruneViewCache(cacheDir)

                    val outputParts = mutableListOf<UIMessagePart>()
                    val items = mutableListOf<kotlinx.serialization.json.JsonObject>()

                    requestedPaths.forEach { rawPath ->
                        val resolved = resolver.resolve(rawPath, conversationId = convIdStr)
                        require(resolved.isImage) {
                            "view_image only supports images (got ${resolved.mimeType} for ${resolved.displayName})"
                        }
                        val prepared = prepareVisionInspectFile(resolved, cacheDir)
                        outputParts.add(
                            UIMessagePart.Image(
                                url = Uri.fromFile(prepared.file).toString(),
                                metadata = buildJsonObject {
                                    put("source", TOOL_VIEW_IMAGE)
                                    put("original_path", rawPath)
                                    put("name", resolved.displayName)
                                    put("width", prepared.scaledWidth)
                                    put("height", prepared.scaledHeight)
                                },
                            ),
                        )
                        items.add(
                            buildJsonObject {
                                put("path", rawPath)
                                put("name", resolved.displayName)
                                put("source_kind", resolved.sourceKind.wireName)
                                put("mime_type", resolved.mimeType)
                                put("original_width", prepared.originalWidth)
                                put("original_height", prepared.originalHeight)
                                put("inspected_width", prepared.scaledWidth)
                                put("inspected_height", prepared.scaledHeight)
                                put("inspected_size_bytes", prepared.file.length())
                            },
                        )
                    }

                    val summary = buildJsonObject {
                        put("status", "loaded")
                        put("count", items.size)
                        put("images", buildJsonArray { items.forEach(::add) })
                    }
                    outputParts.add(UIMessagePart.Text(summary.toString()))
                    outputParts
                }
            }
        },
    )

    private data class PersistedChatMedia(
        val file: File,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val width: Int? = null,
        val height: Int? = null,
    )

    private suspend fun persistToChatMediaDir(
        resolved: ResolvedMediaSource,
        targetDir: File,
        overrideName: String?,
        createdFiles: MutableList<File>,
    ): PersistedChatMedia {
        val rawDisplay = overrideName?.takeIf { it.isNotBlank() } ?: resolved.displayName
        val safeDisplay = SafeMediaSourceResolver.ensureExtension(
            SafeMediaSourceResolver.sanitizeDisplayName(rawDisplay),
            resolved.mimeType,
        )
        val existingLocal = resolved.localFile
        val destFile = if (existingLocal != null && existingLocal.parentFile == targetDir.canonicalFile) {
            require(existingLocal.length() <= MAX_CHAT_MEDIA_BYTES) {
                "File '$safeDisplay' exceeds the $MAX_CHAT_MEDIA_BYTES byte limit"
            }
            // Keep the filesDir prefix used by the backup codec even when it is a system alias.
            File(targetDir, existingLocal.name)
        } else {
            val candidate = File(targetDir, "${UUID.randomUUID()}_$safeDisplay")
            val temp = File.createTempFile("chat-media-", ".tmp", targetDir)
            try {
                FileOutputStream(temp).use { out ->
                    resolved.copyTo(out, MAX_CHAT_MEDIA_BYTES)
                }
                filesManager.publishChatMediaFile(temp, candidate)
                createdFiles += candidate
                candidate
            } finally {
                temp.delete()
            }
        }

        val mime = resolved.mimeType
        val dims = if (mime.startsWith("image/", ignoreCase = true)) {
            probeLocalImageDimensions(destFile)
        } else {
            null
        }
        return PersistedChatMedia(
            file = destFile,
            displayName = safeDisplay,
            mimeType = mime,
            sizeBytes = destFile.length(),
            width = dims?.first,
            height = dims?.second,
        )
    }

    private data class PreparedVisionImage(
        val file: File,
        val originalWidth: Int,
        val originalHeight: Int,
        val scaledWidth: Int,
        val scaledHeight: Int,
    )

    private suspend fun prepareVisionInspectFile(
        resolved: ResolvedMediaSource,
        cacheDir: File,
    ): PreparedVisionImage {
        val rawBytes = resolved.readBytesCapped(MAX_VIEW_SOURCE_BYTES)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) {
            "Unable to decode image: ${resolved.displayName}"
        }
        val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, MAX_VIEW_EDGE_PX)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: error("Unable to decode image: ${resolved.displayName}")

        val oriented = applyExifOrientation(decoded, rawBytes)
        if (oriented !== decoded) decoded.recycle()

        val scaled = scaleToMaxEdge(oriented, MAX_VIEW_EDGE_PX)
        if (scaled !== oriented) oriented.recycle()

        val outFile = File(cacheDir, "view-${UUID.randomUUID().toString().substring(0, 12)}.jpg")
        try {
            FileOutputStream(outFile).use { output ->
                check(scaled.compress(Bitmap.CompressFormat.JPEG, VIEW_JPEG_QUALITY, output)) {
                    "Failed to encode image for inspection"
                }
            }
            return PreparedVisionImage(
                file = outFile,
                originalWidth = bounds.outWidth,
                originalHeight = bounds.outHeight,
                scaledWidth = scaled.width,
                scaledHeight = scaled.height,
            )
        } catch (error: Throwable) {
            runCatching { outFile.delete() }
            throw error
        } finally {
            scaled.recycle()
        }
    }

    private fun buildExportSummary(
        destination: String,
        results: List<MediaExportResult>,
        errors: List<kotlinx.serialization.json.JsonObject>,
    ): List<UIMessagePart> {
        val payload = buildJsonObject {
            put("status", when {
                errors.isEmpty() -> "saved"
                results.isEmpty() -> "failed"
                else -> "partial"
            })
            put("destination", destination)
            put("count", results.size)
            if (errors.isNotEmpty()) put("errors", JsonArray(errors))
            results.singleOrNull()?.let { single ->
                put("uri", single.uri)
                put("display_name", single.displayName)
                put("relative_path", single.relativePath)
                put("mime_type", single.mimeType)
                put("size_bytes", single.sizeBytes)
                if (single.width != null) put("width", single.width)
                if (single.height != null) put("height", single.height)
            }
            put("items", buildJsonArray {
                results.forEach { item ->
                    add(
                        buildJsonObject {
                            put("uri", item.uri)
                            put("display_name", item.displayName)
                            put("relative_path", item.relativePath)
                            put("mime_type", item.mimeType)
                            put("size_bytes", item.sizeBytes)
                            if (item.width != null) put("width", item.width)
                            if (item.height != null) put("height", item.height)
                        },
                    )
                }
            })
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    private suspend fun trackMediaTool(
        toolName: String,
        title: String,
        input: JsonElement,
        runtime: String = "Media bridge",
        block: suspend () -> List<UIMessagePart>,
    ): List<UIMessagePart> {
        val toolCallId = activityStore.startTool(
            toolName = toolName,
            title = title,
            inputPreview = input.toString().take(1200),
            runtime = runtime,
            workspace = "/workspace",
        )
        return try {
            val result = block()
            val preview = result.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .take(1200)
            activityStore.complete(toolCallId, preview)
            result
        } catch (error: Throwable) {
            activityStore.fail(toolCallId, error)
            throw error
        }
    }

    companion object {
        private const val MAX_SEND_ITEMS = 10
        private const val MAX_EXPORT_ITEMS = 10
        private const val MAX_VIEW_IMAGES = 4
        private const val MAX_CHAT_MEDIA_BYTES = 64L * 1024 * 1024
        private const val MAX_VIEW_SOURCE_BYTES = 32 * 1024 * 1024
        private const val MAX_VIEW_EDGE_PX = 1568
        private const val VIEW_JPEG_QUALITY = 85
        private const val VIEW_IMAGE_CACHE_DIR = "view-image-cache"
        private const val MAX_VIEW_CACHE_FILES = 40

        internal fun extractPaths(input: JsonElement, maxItems: Int): List<String> {
            val obj = input.jsonObject
            val collected = linkedSetOf<String>()
            input.optionalString("path")?.let(collected::add)
            val paths = obj["paths"]?.takeUnless { it == JsonNull }
            require(paths == null || paths is JsonArray) { "'paths' must be an array of strings." }
            paths?.forEach { element ->
                require(element is JsonPrimitive && element.isString) { "'paths' must contain only strings." }
                element.content.trim().takeIf { it.isNotEmpty() }?.let(collected::add)
                require(collected.size <= maxItems) { "At most $maxItems items can be processed per call." }
            }
            require(collected.isNotEmpty()) { "Either 'path' or 'paths' must be provided and non-empty." }
            return collected.toList()
        }

        private fun JsonElement.optionalString(key: String): String? {
            val value = jsonObject[key]?.takeUnless { it == JsonNull } ?: return null
            require(value is JsonPrimitive && value.isString) { "'$key' must be a string." }
            return value.content.trim().takeIf { it.isNotEmpty() }
        }

        private fun mediaStringProp(description: String) = buildJsonObject {
            put("type", "string")
            put("description", description)
        }

        private fun mediaStringArrayProp(description: String) = buildJsonObject {
            put("type", "array")
            put("description", description)
            put("items", buildJsonObject { put("type", "string") })
        }

        private fun probeLocalImageDimensions(file: File): Pair<Int, Int>? =
            runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
            }.getOrNull()

        internal fun computeInSampleSize(width: Int, height: Int, maxEdge: Int): Int {
            require(maxEdge > 1)
            var sample = 1
            val longest = maxOf(width, height).coerceAtLeast(1)
            while ((longest - 1) / sample >= maxEdge) {
                sample *= 2
            }
            return sample
        }

        private fun scaleToMaxEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
            val longest = maxOf(bitmap.width, bitmap.height)
            if (longest <= maxEdge) return bitmap
            val scale = maxEdge.toFloat() / longest.toFloat()
            val targetW = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val targetH = (bitmap.height * scale).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        }

        private fun applyExifOrientation(bitmap: Bitmap, rawBytes: ByteArray): Bitmap {
            val exif = runCatching { ExifInterface(ByteArrayInputStream(rawBytes)) }.getOrNull() ?: return bitmap
            if (!exif.isFlipped && exif.rotationDegrees == 0) return bitmap
            val matrix = Matrix()
            if (exif.isFlipped) matrix.postScale(-1f, 1f)
            matrix.postRotate(exif.rotationDegrees.toFloat())
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }

        private fun pruneViewCache(dir: File) {
            val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return
            if (files.size > MAX_VIEW_CACHE_FILES) {
                files.drop(MAX_VIEW_CACHE_FILES).forEach { runCatching { it.delete() } }
            }
        }
    }
}
