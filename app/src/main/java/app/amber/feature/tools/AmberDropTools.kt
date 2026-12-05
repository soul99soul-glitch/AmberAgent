package app.amber.feature.tools

import android.content.Context
import android.net.Uri
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.core.utils.readClipboardText
import app.amber.core.utils.writeClipboardText
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayItemCreateRequest
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.workspace.WorkspaceManager
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val TOOL_RELAY_SEND_TO_DEVICE = "relay_send_to_device"
const val TOOL_RELAY_LIST_INBOX = "relay_list_inbox"
const val TOOL_RELAY_RECEIVE_ITEM = "relay_receive_item"

/**
 * Local Agent tools for Amber Drop (`/v2/relay/items`):
 * - `relay_send_to_device`: send clipboard text, an image, or a file to Mac / iPhone / Harmony / another device.
 * - `relay_list_inbox`: inspect recent cross-device relay items and online paired devices.
 * - `relay_receive_item`: pull a relay item, copy clipboard text, or save/display received images & files
 *   via `MediaStoreExporter` and inline chat parts (same pipeline as `send_to_chat`).
 */
class AmberDropTools(
    private val context: Context,
    private val macGatewayRepository: MacGatewayRepository,
    private val workspaceManager: WorkspaceManager,
    private val filesManager: FilesManager,
    private val activityStore: AgentToolActivityStore,
) {
    private val resolver = SafeMediaSourceResolver(context, workspaceManager)
    private val exporter = MediaStoreExporter(context)

    fun getTools(conversationId: Uuid?): List<Tool> = listOf(
        createSendToDeviceTool(conversationId),
        createListInboxTool(),
        createReceiveItemTool(conversationId),
    )

    private fun requireCloudRelay(): MacGatewayRepository =
        macGatewayRepository.slot(GatewayEndpointRole.CLOUD).takeIf { it.state.value.connection != null }
            ?: error("跨设备快传需要连接 Amber 云端。")

    private fun createSendToDeviceTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_RELAY_SEND_TO_DEVICE,
        description = "Send clipboard text, an image, or a file from this Android device to another paired Amber device " +
            "(Mac, iPhone, Harmony, etc.) via Amber Drop (/v2/relay/items). " +
            "Supports sending current device clipboard text when kind='clipboard' and text is omitted, " +
            "or sending any allow-listed screenshot, gallery photo (content://), chat image, or /workspace file (<= 8 MB).",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("kind", relayEnumProp("Item kind: 'clipboard', 'image', or 'file'. Auto-inferred when omitted.", listOf("clipboard", "image", "file")))
                    put("text", relayStringProp("Plain text to send when kind='clipboard'. If omitted for clipboard, reads current device clipboard."))
                    put("path", relayStringProp("File/image path or MediaStore content:// URI to send (for image/file)."))
                    put("target_platform", relayStringProp("Optional target platform: 'macos', 'ios', 'harmony', or 'android' (aliases like 'mac'/'iphone' also work)."))
                    put("target_device_id", relayStringProp("Optional specific paired deviceId from relay_list_inbox."))
                    put("filename", relayStringProp("Optional filename override for sent image/file."))
                    put("ttl_seconds", relayIntProp("Optional retention TTL in seconds (default 900, max 3600)."))
                },
            )
        },
        // L2 outbound relay policy: Cautious and Standard-Auto still require approval,
        // while FULL_AUTONOMOUS auto-approves sends to the user's own paired devices in PermissionDecisionResolver.
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            trackRelayTool(TOOL_RELAY_SEND_TO_DEVICE, "发送到其他设备") {
                val slot = requireCloudRelay()
                val generation = slot.connectionGeneration.value
                val rawPath = input.optString("path")
                val rawText = input.optString("text", preserveWhitespace = true)
                val targetPlatformRaw = input.optString("target_platform") ?: input.optString("targetPlatform")
                val targetPlatform = targetPlatformRaw?.let { raw ->
                    RelayContract.normalizePlatformOrNull(raw)
                        ?: error("不支持的目标设备平台：$raw（支持 macos / ios / harmony / android）")
                }
                val targetDeviceId = input.optString("target_device_id") ?: input.optString("targetDeviceId")
                val ttlSeconds = (input.optInt("ttl_seconds") ?: input.optInt("ttlSeconds"))
                    ?.coerceIn(1, RelayContract.MAX_TTL_SECONDS)

                val request = if (rawPath != null) {
                    val resolved = resolver.resolve(rawPath, conversationId?.toString())
                    val filename = input.optString("filename") ?: resolved.displayName
                    val inferredKind = input.optString("kind")?.let(RelayContract::normalizeKind)
                        ?: if (resolved.isImage) RelayContract.KIND_IMAGE else RelayContract.KIND_FILE
                    val compress = resolved.isImage && (resolved.sizeBytes ?: 0L) > RelayContract.MAX_DECODED_BYTES
                    val rawBytes = if (compress) {
                        val bounded = resolved.readBytesCapped(32 * 1024 * 1024)
                        VirtualScreenRemoteBridge.encodeScaledJpeg(bounded, maxEdgePx = 2048, quality = 84)?.first
                            ?: error("图片过大且压缩后仍超过 8 MB 限制")
                    } else {
                        resolved.readBytesCapped(RelayContract.MAX_DECODED_BYTES)
                    }
                    require(rawBytes.size <= RelayContract.MAX_DECODED_BYTES) {
                        "文件超过 Amber Drop 8 MB 大小限制"
                    }
                    RelayItemCreateRequest(
                        kind = inferredKind,
                        targetDeviceId = targetDeviceId,
                        targetPlatform = targetPlatform,
                        mimeType = if (compress) "image/jpeg" else resolved.mimeType,
                        filename = if (compress) filename.substringBeforeLast('.') + ".jpg" else filename,
                        dataBase64 = Base64.getEncoder().encodeToString(rawBytes),
                        ttlSeconds = ttlSeconds,
                    )
                } else {
                    val textToSend = rawText ?: withContext(Dispatchers.Main.immediate) {
                        context.readClipboardText()
                    }
                    require(textToSend.isNotBlank()) {
                        "未提供发送内容，且本机剪贴板为空。"
                    }
                    RelayItemCreateRequest(
                        kind = RelayContract.KIND_CLIPBOARD,
                        targetDeviceId = targetDeviceId,
                        targetPlatform = targetPlatform,
                        mimeType = "text/plain",
                        text = textToSend,
                        ttlSeconds = ttlSeconds,
                    )
                }

                val created = slot.createRelayItem(request, generation)
                val summary = buildJsonObject {
                    put("status", "sent")
                    put("id", created.id)
                    put("kind", created.kind)
                    put("mime_type", created.mimeType)
                    created.filename?.let { put("filename", it) }
                    put("byte_size", created.byteSize)
                    created.targetPlatform?.let { put("target_platform", it) }
                    created.targetDeviceId?.let { put("target_device_id", it) }
                    put("expires_at_ms", created.expiresAtMs)
                }
                listOf(UIMessagePart.Text(summary.toString()))
            }
        },
    )

    private fun createListInboxTool(): Tool = Tool(
        name = TOOL_RELAY_LIST_INBOX,
        description = "List recent Amber Drop items sent to this device from Mac, iPhone, Harmony, or cloud, " +
            "along with online paired devices.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("since_ms", relayIntProp("Optional timestamp lower bound in epoch milliseconds."))
                    put("target_self", relayBoolProp("Filter to items addressed to this device/platform (default true)."))
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackRelayTool(TOOL_RELAY_LIST_INBOX, "查看跨端接力收件箱") {
                val slot = requireCloudRelay()
                val generation = slot.connectionGeneration.value
                val sinceMs = input.optLong("since_ms") ?: input.optLong("sinceMs")
                val targetSelf = input.optBool("target_self") ?: input.optBool("targetSelf") ?: true
                val inbox = slot.listRelayItems(sinceMs = sinceMs, targetSelf = targetSelf, expectedGeneration = generation)
                val devices = try {
                    slot.listPairedDeviceCapabilities(generation)
                } catch (_: MacGatewayException.NotFound) {
                    emptyList()
                }

                val summary = buildJsonObject {
                    put("status", "ok")
                    put("server_time_ms", inbox.serverTimeMs)
                    put("count", inbox.items.size)
                    put("items", buildJsonArray {
                        inbox.items.forEach { item ->
                            add(
                                buildJsonObject {
                                    put("id", item.id)
                                    put("kind", item.kind)
                                    put("source_device_id", item.sourceDeviceId)
                                    put("source_device_name", item.sourceDeviceName)
                                    put("source_platform", item.sourcePlatform)
                                    item.targetPlatform?.let { put("target_platform", it) }
                                    item.targetDeviceId?.let { put("target_device_id", it) }
                                    put("mime_type", item.mimeType)
                                    item.filename?.let { put("filename", it) }
                                    put("byte_size", item.byteSize)
                                    item.textPreview?.let { put("text_preview", it) }
                                    put("created_at_ms", item.createdAtMs)
                                    put("expires_at_ms", item.expiresAtMs)
                                },
                            )
                        }
                    })
                    if (devices.isNotEmpty()) {
                        put("paired_devices", buildJsonArray {
                            devices.forEach { d ->
                                add(
                                    buildJsonObject {
                                        put("device_id", d.deviceId)
                                        put("device_name", d.deviceName)
                                        put("platform", d.platform)
                                        put("live", d.live)
                                        put("tools", buildJsonArray { d.tools.forEach(::add) })
                                    },
                                )
                            }
                        })
                    }
                }
                listOf(UIMessagePart.Text(summary.toString()))
            }
        },
    )

    private fun createReceiveItemTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_RELAY_RECEIVE_ITEM,
        description = "Receive an Amber Drop item from another device. If 'id' is omitted, receives the latest inbox item. " +
            "Clipboard text can be copied directly to this Android clipboard; images and files can be shown inline in chat " +
            "and/or saved to the system Gallery or Downloads via MediaStoreExporter.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("id", relayStringProp("Relay item id from relay_list_inbox. Omit to receive the latest item."))
                    put("copy_to_clipboard", relayBoolProp("For clipboard/text items, copy into Android clipboard (default true)."))
                    put("send_to_chat", relayBoolProp("For image/file items, display inline in the current chat timeline (default true)."))
                    put("save_to_gallery", relayBoolProp("For image/video items, also save to Android Gallery (default false)."))
                    put("save_to_downloads", relayBoolProp("For any file/image, also export to Android Downloads (default false)."))
                    put("consume", relayBoolProp("Delete the item from the relay inbox after receiving (default false)."))
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackRelayTool(TOOL_RELAY_RECEIVE_ITEM, "接收跨端内容") {
                val slot = requireCloudRelay()
                val generation = slot.connectionGeneration.value
                val requestedId = input.optString("id")
                val targetId = requestedId ?: slot.listRelayItems(targetSelf = true, expectedGeneration = generation).items
                    .maxByOrNull { it.createdAtMs }
                    ?.id
                    ?: error("跨端接力收件箱里暂时没有待接收的内容。")

                val detail = slot.getRelayItem(targetId, generation)
                if (slot.isToolScreenRelay(detail.id, detail.kind, detail.mimeType, detail.filename, detail.textPreview)) {
                    return@trackRelayTool listOf(UIMessagePart.Text(buildJsonObject {
                        put("status", "internal_tool_screenshot")
                        put("message", "这是远程看屏工具的内部截图，请查看原看屏回执。")
                    }.toString()))
                }
                val copyToClipboard = input.optBool("copy_to_clipboard") ?: true
                val showInChat = input.optBool("send_to_chat") ?: true
                val saveToGallery = input.optBool("save_to_gallery") ?: false
                val saveToDownloads = input.optBool("save_to_downloads") ?: false
                val consume = input.optBool("consume") ?: false

                val outputParts = mutableListOf<UIMessagePart>()
                val resultJson = buildJsonObject {
                    put("status", "received")
                    put("id", detail.id)
                    put("kind", detail.kind)
                    put("source_device_name", detail.sourceDeviceName)
                    put("source_platform", detail.sourcePlatform)
                    put("mime_type", detail.mimeType)
                    detail.filename?.let { put("filename", it) }

                    if (detail.kind == RelayContract.KIND_CLIPBOARD && detail.dataBase64.isNullOrBlank()) {
                        val text = detail.text.orEmpty()
                        put("text", text.take(16_000))
                        if (text.length > 16_000) put("truncated", true)
                        if (copyToClipboard && text.isNotEmpty()) {
                            withContext(Dispatchers.Main.immediate) {
                                check(context.writeClipboardText(text)) { "写入剪贴板失败" }
                            }
                            put("copied_to_clipboard", true)
                        }
                    } else if (!detail.dataBase64.isNullOrBlank()) {
                        val bytes = withContext(Dispatchers.IO) {
                            RelayContract.decodeBase64Capped(detail.dataBase64)
                        }
                        val safeName = SafeMediaSourceResolver.ensureExtension(
                            SafeMediaSourceResolver.sanitizeDisplayName(
                                detail.filename?.takeIf { it.isNotBlank() } ?: "amber-drop-${detail.id.take(8)}",
                            ),
                            detail.mimeType,
                        )
                        val savedFile = withContext(Dispatchers.IO) {
                            val dir = if (conversationId != null) {
                                filesManager.getChatMediaDir(conversationId)
                            } else {
                                File(context.filesDir, "upload").apply { mkdirs() }
                            }
                            val dest = File(dir, "${UUID.randomUUID()}_$safeName")
                            val staged = File.createTempFile("relay-", ".tmp", dir)
                            try {
                                staged.writeBytes(bytes)
                                filesManager.publishChatMediaFile(staged, dest)
                                dest
                            } finally {
                                staged.delete()
                            }
                        }
                        val fileUri = Uri.fromFile(savedFile).toString()
                        put("local_path", savedFile.absolutePath)
                        put("byte_size", bytes.size)

                        if (showInChat) {
                            val meta = buildJsonObject {
                                put("source", TOOL_RELAY_RECEIVE_ITEM)
                                put("relay_id", detail.id)
                                put("source_device_name", detail.sourceDeviceName)
                                put("name", safeName)
                                put("mime_type", detail.mimeType)
                                put("size_bytes", bytes.size)
                            }
                            if (detail.mimeType.startsWith("image/", ignoreCase = true)) {
                                // Images are passed directly to multimodal models as Image parts (contract §3).
                                outputParts += UIMessagePart.Image(url = fileUri, metadata = meta)
                            } else {
                                // Non-image files land as a unified file CrossDeviceCard (never raw base64 in prompt).
                                outputParts += UIMessagePart.CrossDeviceCard(
                                    kind = app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_KIND_FILE,
                                    cardId = "file:${detail.id}",
                                    sourceDeviceId = detail.sourceDeviceId,
                                    sourceDeviceName = detail.sourceDeviceName.ifBlank {
                                        app.amber.feature.macgateway.CrossDeviceWave2Contract.formatPlatformLabel(detail.sourcePlatform)
                                    },
                                    title = safeName,
                                    status = app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_DONE,
                                    createdAt = detail.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                                    payload = buildJsonObject {
                                        put("name", safeName)
                                        put("mimeType", detail.mimeType)
                                        put("sizeBytes", bytes.size.toLong())
                                        put("relayId", detail.id)
                                        put("localPath", savedFile.absolutePath)
                                    },
                                    metadata = meta,
                                )
                            }
                            put("sent_to_chat", true)
                        }

                        if (saveToGallery && (detail.mimeType.startsWith("image/", true) || detail.mimeType.startsWith("video/", true))) {
                            val resolved = resolver.resolve(savedFile.absolutePath, conversationId?.toString())
                            val exported = exporter.export(resolved, MediaExportTarget.GALLERY, safeName, "Amber")
                            put("gallery_uri", exported.uri)
                            put("gallery_path", exported.relativePath)
                        }
                        if (saveToDownloads) {
                            val resolved = resolver.resolve(savedFile.absolutePath, conversationId?.toString())
                            val exported = exporter.export(resolved, MediaExportTarget.DOWNLOADS, safeName, "Amber")
                            put("downloads_uri", exported.uri)
                            put("downloads_path", exported.relativePath)
                        }
                    } else if (!detail.text.isNullOrBlank()) {
                        put("text", detail.text)
                    }

                    if (consume) {
                        val deleted = try {
                            slot.deleteRelayItem(detail.id, generation).deleted
                        } catch (_: MacGatewayException.NotFound) {
                            false
                        }
                        put("consumed", deleted)
                    }
                }

                outputParts += UIMessagePart.Text(resultJson.toString())
                outputParts
            }
        },
    )

    private suspend fun trackRelayTool(
        toolName: String,
        title: String,
        block: suspend () -> List<UIMessagePart>,
    ): List<UIMessagePart> {
        val toolCallId = activityStore.startTool(
            toolName = toolName,
            title = title,
            runtime = "Amber Drop",
            workspace = "/relay",
        )
        return try {
            val result = block()
            activityStore.complete(toolCallId)
            result
        } catch (cancelled: CancellationException) {
            activityStore.cancel(toolCallId)
            throw cancelled
        } catch (error: Exception) {
            activityStore.complete(toolCallId, exitCode = 1, output = "")
            throw error
        }
    }

    companion object {
        private fun JsonElement.optString(key: String, preserveWhitespace: Boolean = false): String? {
            val v = jsonObject[key]?.takeUnless { it == JsonNull } ?: return null
            require(v is JsonPrimitive && v.isString) { "'$key' must be a string." }
            return (if (preserveWhitespace) v.content else v.content.trim()).takeIf { it.isNotEmpty() }
        }

        private fun JsonElement.optInt(key: String): Int? =
            jsonObject[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.intOrNull

        private fun JsonElement.optLong(key: String): Long? =
            jsonObject[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.contentOrNull?.toLongOrNull()

        private fun JsonElement.optBool(key: String): Boolean? =
            jsonObject[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()

        private fun relayStringProp(description: String) = buildJsonObject {
            put("type", "string")
            put("description", description)
        }

        private fun relayIntProp(description: String) = buildJsonObject {
            put("type", "integer")
            put("description", description)
        }

        private fun relayBoolProp(description: String) = buildJsonObject {
            put("type", "boolean")
            put("description", description)
        }

        private fun relayEnumProp(description: String, values: List<String>) = buildJsonObject {
            put("type", "string")
            put("description", description)
            put("enum", buildJsonArray { values.forEach(::add) })
        }
    }
}
