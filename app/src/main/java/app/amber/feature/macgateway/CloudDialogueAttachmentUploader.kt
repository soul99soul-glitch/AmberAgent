package app.amber.feature.macgateway

import android.content.Context
import android.net.Uri
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.feature.tools.ResolvedMediaSource
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.tools.VirtualScreenRemoteBridge
import app.amber.feature.workspace.WorkspaceManager
import java.io.File
import java.io.IOException
import java.util.Base64
import java.security.MessageDigest
import java.util.UUID
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PreparedCloudDialoguePayload(
    val effectiveText: String,
    val attachments: List<DialogueAttachmentWire>,
    val localParts: List<UIMessagePart>,
)

/**
 * Prepares composer attachments (`UIMessagePart.Image`, `Document`, `Video`, `Audio`) for
 * `attachments-v1` cloud/Mac dialogue submission.
 *
 * Strategy:
 * 1. Resolve each local attachment through [SafeMediaSourceResolver] (allow-listed paths only).
 * 2. Prefer uploading bytes via `POST /v2/relay/items` to obtain a compact `relayId`.
 * 3. Gracefully fall back to inline `dataBase64` (<= 512 KB, auto-downscaling images if needed)
 *    when talking to an older gateway without `/v2/relay/items`.
 */
object CloudDialogueAttachmentUploader {
    internal const val MAX_ATTACHMENTS_PER_MESSAGE = 6
    private const val MAX_IMAGE_UPLOAD_EDGE_PX = 2048
    private const val FALLBACK_IMAGE_EDGE_PX = 1024

    fun hasMediaAttachments(parts: List<UIMessagePart>): Boolean =
        parts.any {
            it is UIMessagePart.Image ||
                it is UIMessagePart.Document ||
                it is UIMessagePart.Video ||
                it is UIMessagePart.Audio
        }

    fun extractRawText(parts: List<UIMessagePart>): String =
        parts.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
            .trim()

    fun synthesizeTextIfBlank(rawText: String, attachments: List<DialogueAttachmentWire>): String {
        val trimmed = rawText.trim()
        if (trimmed.isNotEmpty()) return trimmed
        if (attachments.isEmpty()) return ""
        val imageCount = attachments.count { it.mimeType.startsWith("image/", ignoreCase = true) }
        return when {
            imageCount == attachments.size -> if (imageCount == 1) "（发送了 1 张图片）" else "（发送了 $imageCount 张图片）"
            attachments.size == 1 -> {
                val name = attachments.single().filename?.takeIf { it.isNotBlank() } ?: "附件"
                "（发送了文件：$name）"
            }
            else -> "（发送了 ${attachments.size} 个附件）"
        }
    }

    suspend fun prepare(
        context: Context,
        conversationId: String,
        parts: List<UIMessagePart>,
        gateway: MacGatewayRepository,
        expectedGeneration: Long? = null,
        workspaceManager: WorkspaceManager? = null,
        targetDeviceId: String? = null,
    ): PreparedCloudDialoguePayload {
        if (targetDeviceId == null) gateway.requireCloudDialogueAttachments(conversationId, expectedGeneration)
        val resolver = SafeMediaSourceResolver(context, workspaceManager)
        return prepareWith(
            parts = parts,
            resolver = { url -> resolver.resolve(url, conversationId) },
            relayUploader = { request -> gateway.createRelayItem(request.copy(targetDeviceId = targetDeviceId), expectedGeneration) },
        )
    }

    internal suspend fun prepareWith(
        parts: List<UIMessagePart>,
        resolver: suspend (String) -> ResolvedMediaSource,
        relayUploader: suspend (RelayItemCreateRequest) -> RelayItemMeta,
        imageCompressor: (ByteArray, Int, Int) -> ByteArray? = { raw, maxEdge, quality ->
            VirtualScreenRemoteBridge.encodeScaledJpeg(raw, maxEdge, quality)?.first
        },
    ): PreparedCloudDialoguePayload = withContext(Dispatchers.IO) {
        val rawText = extractRawText(parts)
        val mediaParts = parts.filter {
            it is UIMessagePart.Image ||
                it is UIMessagePart.Document ||
                it is UIMessagePart.Video ||
                it is UIMessagePart.Audio
        }
        require(mediaParts.size <= MAX_ATTACHMENTS_PER_MESSAGE) { "一条消息最多发送 6 个附件" }
        if (rawText.isNotEmpty()) CloudDialogueContract.requireValidText(rawText)
        val wires = mutableListOf<DialogueAttachmentWire>()
        var relaySupported = true

        for (part in mediaParts) {
            val (url, explicitName, explicitMime) = when (part) {
                is UIMessagePart.Image -> Triple(part.url, null, null)
                is UIMessagePart.Document -> Triple(part.url, part.fileName, part.mime)
                is UIMessagePart.Video -> Triple(part.url, null, part.mime)
                is UIMessagePart.Audio -> Triple(part.url, part.fileName, part.mime)
                else -> continue
            }
            val resolved = resolver(url)
            val filename = explicitName?.takeIf { it.isNotBlank() } ?: resolved.displayName
            val initialMime = explicitMime?.takeIf { it.isNotBlank() } ?: resolved.mimeType
            val isImage = initialMime.startsWith("image/", ignoreCase = true) || resolved.isImage

            val compress = isImage && (resolved.sizeBytes ?: 0L) > RelayContract.MAX_DECODED_BYTES
            val uploadBytes = if (compress) {
                val bounded = resolved.readBytesCapped(32 * 1024 * 1024)
                imageCompressor(bounded, MAX_IMAGE_UPLOAD_EDGE_PX, 82)
                    ?.takeIf { it.size <= RelayContract.MAX_DECODED_BYTES }
                    ?: throw IllegalArgumentException("图片过大且压缩后仍超过 8 MB 限制")
            } else {
                resolved.readBytesCapped(RelayContract.MAX_DECODED_BYTES)
            }
            require(uploadBytes.isNotEmpty()) { "附件为空：$filename" }
            val uploadMime = if (compress) "image/jpeg" else initialMime
            val uploadName = if (compress) filename.substringBeforeLast('.') + ".jpg" else filename

            val wire = if (relaySupported) {
                try {
                    val meta = relayUploader(
                        RelayItemCreateRequest(
                            kind = if (isImage) RelayContract.KIND_IMAGE else RelayContract.KIND_FILE,
                            mimeType = uploadMime,
                            filename = uploadName,
                            dataBase64 = Base64.getEncoder().encodeToString(uploadBytes),
                            ttlSeconds = RelayContract.MAX_TTL_SECONDS,
                        ),
                    )
                    DialogueAttachmentWire(
                        relayId = RelayContract.validateResourceId(meta.id),
                        mimeType = uploadMime,
                        filename = uploadName,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (notFound: MacGatewayException.NotFound) {
                    relaySupported = false
                    buildInlineFallback(uploadBytes, uploadMime, uploadName, isImage, imageCompressor)
                } catch (server: MacGatewayException.Server) {
                    if (server.statusCode == 404 || server.statusCode == 501) {
                        relaySupported = false
                        buildInlineFallback(uploadBytes, uploadMime, uploadName, isImage, imageCompressor)
                    } else {
                        throw server
                    }
                }
            } else {
                buildInlineFallback(uploadBytes, uploadMime, uploadName, isImage, imageCompressor)
            }
            wires += wire
        }

        val effectiveText = synthesizeTextIfBlank(rawText, wires)
        PreparedCloudDialoguePayload(
            effectiveText = effectiveText,
            attachments = wires,
            localParts = parts,
        )
    }

    private fun buildInlineFallback(
        bytes: ByteArray,
        mimeType: String,
        filename: String,
        isImage: Boolean,
        imageCompressor: (ByteArray, Int, Int) -> ByteArray?,
    ): DialogueAttachmentWire {
        val (finalBytes, finalMime) = when {
            bytes.size <= RelayContract.INLINE_ATTACHMENT_FALLBACK_MAX_BYTES -> bytes to mimeType
            isImage -> {
                val compressed = imageCompressor(bytes, FALLBACK_IMAGE_EDGE_PX, 72)
                    ?.takeIf { it.size <= RelayContract.INLINE_ATTACHMENT_FALLBACK_MAX_BYTES }
                    ?: imageCompressor(bytes, 640, 60)
                        ?.takeIf { it.size <= RelayContract.INLINE_ATTACHMENT_FALLBACK_MAX_BYTES }
                    ?: throw IllegalArgumentException(
                        "Gateway does not support /v2/relay/items and '$filename' is too large for inline transfer",
                    )
                compressed to "image/jpeg"
            }
            else -> throw IllegalArgumentException(
                "Gateway does not support /v2/relay/items and '$filename' exceeds inline limit",
            )
        }
        return DialogueAttachmentWire(
            mimeType = finalMime,
            filename = if (finalBytes !== bytes) filename.substringBeforeLast('.') + ".jpg" else filename,
            dataBase64 = Base64.getEncoder().encodeToString(finalBytes),
        )
    }
}

internal suspend fun receiveCloudDialogueAttachments(
    client: MacGatewayClient,
    filesManager: FilesManager,
    conversationId: String,
    gatewayId: String?,
    attachments: List<DialogueAttachmentWire>,
    allowInline: Boolean = false,
): List<UIMessagePart> = withContext(Dispatchers.IO) {
    val conversation = Uuid.parse(conversationId)
    val dir = try {
        filesManager.getChatMediaDir(conversation)
    } catch (_: IllegalStateException) {
        throw MacGatewayException.Server("attachment_save_failed")
    }
    attachments.take(CloudDialogueAttachmentUploader.MAX_ATTACHMENTS_PER_MESSAGE).map { attachment ->
        val mime = attachment.mimeType
        val name = SafeMediaSourceResolver.ensureExtension(
            SafeMediaSourceResolver.sanitizeDisplayName(attachment.filename ?: "附件"),
            mime,
        )
        val relayId = attachment.relayId?.let { id ->
            try {
                RelayContract.validateResourceId(id)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val unavailable = UIMessagePart.Text("附件已无法下载：$name")
        val inline = attachment.dataBase64?.takeIf { allowInline && relayId == null }
        val reference = relayId ?: inline?.let {
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
        } ?: return@map unavailable
        val token = UUID.nameUUIDFromBytes("$gatewayId/$reference".toByteArray(Charsets.UTF_8))
        val destination = File(dir, "${token}_$name")
        if (!destination.isFile) {
            val encoded = if (relayId != null) {
                try {
                    client.getRelayItem(relayId).dataBase64
                } catch (_: MacGatewayException.NotFound) {
                    return@map unavailable
                } catch (_: MacGatewayException.InvalidResponse) {
                    return@map unavailable
                }
            } else inline
            val bytes = try {
                encoded?.let { RelayContract.decodeBase64Capped(it, if (relayId != null) RelayContract.MAX_DECODED_BYTES else 64 * 1024) }
            } catch (_: IllegalArgumentException) {
                null
            }
            if (bytes == null || bytes.isEmpty()) return@map unavailable
            try {
                val staged = File.createTempFile("relay-", ".tmp", dir)
                try {
                    staged.writeBytes(bytes)
                    filesManager.publishChatMediaFile(staged, destination)
                } finally {
                    staged.delete()
                }
            } catch (_: IOException) {
                throw MacGatewayException.Server("attachment_save_failed")
            }
        }
        val url = Uri.fromFile(destination).toString()
        when {
            mime.startsWith("image/", true) -> UIMessagePart.Image(
                url = url,
                metadata = kotlinx.serialization.json.buildJsonObject {
                    put("source", kotlinx.serialization.json.JsonPrimitive("cloud_dialogue_attachment"))
                    put("name", kotlinx.serialization.json.JsonPrimitive(name))
                    put("mime_type", kotlinx.serialization.json.JsonPrimitive(mime))
                    if (relayId != null) put("relay_id", kotlinx.serialization.json.JsonPrimitive(relayId))
                },
            )
            mime.startsWith("video/", true) -> UIMessagePart.Video(url = url, mime = mime)
            mime.startsWith("audio/", true) -> UIMessagePart.Audio(url = url, fileName = name, mime = mime)
            else -> UIMessagePart.Document(url = url, fileName = name, mime = mime)
        }
    }
}
