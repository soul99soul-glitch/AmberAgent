package app.amber.feature.tools

import android.content.Context
import android.net.Uri
import android.os.Build
import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.display.VirtualDisplayLastFrameCache
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.files.FilesManager
import app.amber.core.jev.ScreenshotAttempt
import app.amber.core.model.Conversation
import app.amber.core.service.ConversationStore
import app.amber.feature.macgateway.ConversationHandoffCreateRequest
import app.amber.feature.macgateway.ConversationHandoffItem
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.DeviceCallCreateRequest
import app.amber.feature.macgateway.DeviceCallError
import app.amber.feature.macgateway.DeviceCallStatusResponse
import app.amber.feature.macgateway.DeviceCapabilitiesSnapshot
import app.amber.feature.macgateway.DeviceScreenPeekRequest
import app.amber.feature.macgateway.DeviceScreenPeekResponse
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.HandoffMessageItem
import app.amber.feature.macgateway.HandoffMessageSnippet
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayItemCreateRequest
import app.amber.feature.macgateway.RelayItemDetail
import app.amber.feature.macgateway.RelayItemMeta
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.workspace.WorkspaceManager
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

const val TOOL_DEVICE_LIST = "device_list"
const val TOOL_DEVICE_CALL = "device_call"
const val TOOL_DEVICE_SCREEN_SNAPSHOT = "device_screen_snapshot"
const val TOOL_DEVICE_SEND_FILE = "device_send_file"
const val TOOL_HANDOFF_TO_DEVICE = "handoff_to_device"
const val TOOL_DELEGATE_TO = "delegate_to"

/**
 * Narrow transport interface for [CrossDeviceTools] so JVM unit tests can exercise all 6 unified
 * tools and 404 degradation deterministically without booting Android or OkHttp.
 */
interface CrossDeviceToolGateway {
    suspend fun listDevices(): List<DeviceCapabilitiesSnapshot>
    suspend fun createDeviceCall(targetDeviceId: String, request: DeviceCallCreateRequest): DeviceCallStatusResponse
    suspend fun getDeviceCall(callId: String): DeviceCallStatusResponse
    suspend fun screenPeek(request: DeviceScreenPeekRequest): DeviceScreenPeekResponse
    suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta
    suspend fun getRelayItem(relayId: String): RelayItemDetail
    suspend fun createHandoff(request: ConversationHandoffCreateRequest): ConversationHandoffItem
    suspend fun delegateTask(target: GatewayEndpointRole, conversationId: String, task: String): DelegateOutcome
    fun localDeviceId(): String
    fun localDeviceName(): String
    fun localCapabilities(): List<String>

    data class DelegateOutcome(
        val status: String,
        val targetLabel: String,
        val summary: String,
        val detailText: String,
        val attachments: JsonArray = JsonArray(emptyList()),
        val hasTimelineResult: Boolean = false,
    )
}

internal class MacGatewayCrossDeviceToolGateway(
    private val repository: MacGatewayRepository,
    private val conversationStore: ConversationStore,
) : CrossDeviceToolGateway {
    private fun cloudSlot(): MacGatewayRepository = repository.slot(GatewayEndpointRole.CLOUD)

    private fun primarySlot(): MacGatewayRepository =
        cloudSlot().takeIf { it.state.value.connection != null }
            ?: error("跨设备接力、看屏和快传需要连接 Amber 云端。")

    override suspend fun listDevices(): List<DeviceCapabilitiesSnapshot> {
        val slot = cloudSlot().takeIf { it.state.value.connection != null } ?: return emptyList()
        val generation = slot.connectionGeneration.value
        val capDevices = try {
            slot.listPairedDeviceCapabilities(generation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            slot.deviceToolLoopState.value.pairedDevices
        }
        val presenceById = try {
            repository.slot(GatewayEndpointRole.CLOUD)
                .takeIf { it.state.value.connection != null }
                ?.refreshDeviceContextSnapshot()
                ?.devices
                ?.associateBy { it.deviceId.orEmpty() }
                .orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
        return capDevices.map { dev ->
            val presence = presenceById[dev.deviceId]
            if (presence != null) {
                dev.copy(
                    updatedAtMs = maxOf(dev.updatedAtMs, presence.lastActiveAtMs ?: 0L),
                )
            } else {
                dev
            }
        }
    }

    override suspend fun createDeviceCall(
        targetDeviceId: String,
        request: DeviceCallCreateRequest,
    ): DeviceCallStatusResponse {
        val slot = primarySlot()
        return slot.createDeviceCall(targetDeviceId, request, expectedGeneration = slot.connectionGeneration.value)
    }

    override suspend fun getDeviceCall(callId: String): DeviceCallStatusResponse {
        val slot = primarySlot()
        return slot.getDeviceCall(callId, expectedGeneration = slot.connectionGeneration.value)
    }

    override suspend fun screenPeek(request: DeviceScreenPeekRequest): DeviceScreenPeekResponse {
        val slot = primarySlot()
        return slot.screenPeek(request, expectedGeneration = slot.connectionGeneration.value)
    }

    override suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta {
        val slot = primarySlot()
        return slot.createRelayItem(request, expectedGeneration = slot.connectionGeneration.value)
    }

    override suspend fun getRelayItem(relayId: String): RelayItemDetail {
        val slot = primarySlot()
        return slot.getRelayItem(relayId, expectedGeneration = slot.connectionGeneration.value)
    }

    override suspend fun createHandoff(request: ConversationHandoffCreateRequest): ConversationHandoffItem {
        val slot = primarySlot()
        return slot.createHandoff(request, expectedGeneration = slot.connectionGeneration.value)
    }

    override suspend fun delegateTask(
        target: GatewayEndpointRole,
        conversationId: String,
        task: String,
    ): CrossDeviceToolGateway.DelegateOutcome {
        val slot = repository.slot(target)
        val conn = slot.state.value.connection
            ?: error("尚未连接${if (target == GatewayEndpointRole.MAC) " Mac" else " Amber 云端"}，请先在「设置 → Amber 多终端」中配对。")
        val targetLabel = if (target == GatewayEndpointRole.MAC) "Mac" else "云端"
        val generation = slot.connectionGeneration.value
        val requestId = UUID.randomUUID().toString()
        val submission = slot.sendCloudMessage(
            conversationId = conversationId,
            text = task,
            requestId = requestId,
            expectedConnectionGeneration = generation,
        )
        // Poll briefly for fast completion; longer tasks still settle into the unified timeline.
        val deadline = System.currentTimeMillis() + 22_000L
        var settledSummary: String? = null
        var settledDetail: String? = null
        var settledStatus = CrossDeviceUnifiedContract.CARD_STATUS_RUNNING
        var hasTimelineResult = false
        while (System.currentTimeMillis() < deadline) {
            delay(1_200L)
            try {
                slot.pollCloudDialogueOnce()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MacGatewayException) {
                // The gateway's normal poll loop continues tracking the submission.
            }
            val state = slot.cloudDialogueState.value
            val matchingSub = state.submissions.firstOrNull { it.requestId == submission.requestId }
            val taskIds = matchingSub?.workItemIds ?: submission.workItemIds
            val newTask = state.tasks.firstOrNull { it.workItemId in taskIds && it.conversationId == conversationId }
            if (newTask != null && !newTask.active) {
                val body = newTask.resultText?.trim().orEmpty()
                settledSummary = body.lineSequence().firstOrNull()?.take(240)
                    ?: "${targetLabel}已完成任务"
                settledDetail = body.ifBlank { "${targetLabel}已完成：${task.take(120)}" }
                settledStatus = if (newTask.outcome?.lowercase() in setOf("failed", "cancelled") || newTask.outcomeUnknown) {
                    CrossDeviceUnifiedContract.CARD_STATUS_FAILED
                } else {
                    CrossDeviceUnifiedContract.CARD_STATUS_DONE
                }
                hasTimelineResult = true
                break
            }
            val replyRef = matchingSub?.finalReplyRef
            if (replyRef != null) {
                val messages = conversationStore.getConversationFlowOrNull(Uuid.parse(conversationId))
                    ?.value?.currentMessages.orEmpty()
                val reply = messages.lastOrNull { it.originRef == replyRef }
                val body = reply?.parts?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text }.orEmpty()
                settledSummary = body.lineSequence().firstOrNull()?.take(240)?.takeIf { it.isNotBlank() }
                    ?: "${targetLabel}已回复"
                settledDetail = body.ifBlank { "${targetLabel}（${conn.name}）已处理并回复，结果已写入当前对话。" }
                settledStatus = CrossDeviceUnifiedContract.CARD_STATUS_DONE
                break
            }
        }
        return CrossDeviceToolGateway.DelegateOutcome(
            status = settledStatus,
            targetLabel = targetLabel,
            summary = settledSummary ?: "已交给${targetLabel}执行：${task.take(120)}",
            detailText = settledDetail ?: "任务已提交给${targetLabel}（${conn.name}），完成后结果会自动写回当前对话。",
            hasTimelineResult = hasTimelineResult,
        )
    }

    override fun localDeviceId(): String =
        repository.slot(GatewayEndpointRole.CLOUD).state.value.connection?.deviceId
            ?: repository.slot(GatewayEndpointRole.MAC).state.value.connection?.deviceId
            ?: "local-android"

    override fun localDeviceName(): String =
        Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"

    override fun localCapabilities(): List<String> =
        repository.deviceToolConsent.value.announcedTools()
}

/**
 * Six unified cross-device Agent tools frozen by Contract 2026-12-03 §3:
 * - `device_list`
 * - `device_call`
 * - `device_screen_snapshot`
 * - `device_send_file`
 * - `handoff_to_device`
 * - `delegate_to`
 */
class CrossDeviceTools(
    private val context: Context,
    private val gateway: CrossDeviceToolGateway,
    private val conversationStore: ConversationStore?,
    private val workspaceManager: WorkspaceManager?,
    private val filesManager: FilesManager?,
    private val screenAutomationTools: ScreenAutomationTools?,
    private val activityStore: AgentToolActivityStore,
    private val localVirtualScreenCaptureOverride: (suspend () -> LocalVirtualScreenShot?)? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        context: Context,
        macGatewayRepository: MacGatewayRepository,
        conversationStore: ConversationStore,
        workspaceManager: WorkspaceManager,
        filesManager: FilesManager,
        screenAutomationTools: ScreenAutomationTools,
        activityStore: AgentToolActivityStore,
    ) : this(
        context = context,
        gateway = MacGatewayCrossDeviceToolGateway(macGatewayRepository, conversationStore),
        conversationStore = conversationStore,
        workspaceManager = workspaceManager,
        filesManager = filesManager,
        screenAutomationTools = screenAutomationTools,
        activityStore = activityStore,
    )

    data class LocalVirtualScreenShot(
        val liveSessionId: String,
        val packageName: String,
        val imageRef: String,
        val width: Int,
        val height: Int,
    )

    private val resolver by lazy {
        workspaceManager?.let { SafeMediaSourceResolver(context, it) }
    }

    fun getTools(conversationId: Uuid?): List<Tool> = listOf(
        createDeviceListTool(),
        createDeviceCallTool(conversationId),
        createDeviceScreenSnapshotTool(conversationId),
        createDeviceSendFileTool(conversationId),
        createHandoffToDeviceTool(conversationId),
        createDelegateToTool(conversationId),
    )

    private fun createDeviceListTool(): Tool = Tool(
        name = TOOL_DEVICE_LIST,
        description = "List online paired Amber devices and their declared capabilities (including this Android device).",
        parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = {
            trackTool(TOOL_DEVICE_LIST, "查看在线设备") {
                val remoteDevices = try {
                    gateway.listDevices()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
                val localId = gateway.localDeviceId()
                val localName = gateway.localDeviceName()
                val localCaps = gateway.localCapabilities()
                val merged = buildList {
                    remoteDevices.forEach { d ->
                        add(
                            buildJsonObject {
                                put("deviceId", d.deviceId)
                                put("name", d.deviceName.ifBlank { CrossDeviceWave2Contract.formatPlatformLabel(d.platform) })
                                put("platform", d.platform.ifBlank { "unknown" })
                                put("online", d.live)
                                put("lastActiveAt", d.updatedAtMs)
                                put("capabilities", buildJsonArray { d.tools.forEach(::add) })
                            },
                        )
                    }
                    if (remoteDevices.none { it.deviceId == localId }) {
                        add(
                            buildJsonObject {
                                put("deviceId", localId)
                                put("name", localName)
                                put("platform", "android")
                                put("online", true)
                                put("lastActiveAt", nowMs())
                                put("capabilities", buildJsonArray { localCaps.forEach(::add) })
                            },
                        )
                    }
                }
                listOf(UIMessagePart.Text(JsonArray(merged).toString()))
            }
        },
    )

    private fun createDeviceCallTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_DEVICE_CALL,
        description = "Invoke a declared tool on another online paired device via Amber Cloud (contract §2.1 & §3).",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("deviceId", strProp("Target paired deviceId from device_list."))
                    put("tool", strProp("Tool name declared in target device capabilities."))
                    put("arguments", objProp("JSON object of tool arguments."))
                },
                required = listOf("deviceId", "tool"),
            )
        },
        needsApproval = true,
        allowsAutoApproval = true,
        execute = { input ->
            trackTool(TOOL_DEVICE_CALL, "调用其他设备") {
                val deviceId = input.reqString("deviceId")
                val tool = input.reqString("tool")
                val arguments = (input.jsonObject["arguments"] as? JsonObject) ?: JsonObject(emptyMap())
                val response = try {
                    var current = gateway.createDeviceCall(
                        targetDeviceId = deviceId,
                        request = DeviceCallCreateRequest(
                            tool = tool,
                            arguments = arguments,
                            waitSeconds = 20,
                            conversationId = conversationId?.toString(),
                        ),
                    )
                    for (attempt in 1..3) {
                        if (current.status != CrossDeviceUnifiedContract.CALL_STATUS_PENDING || current.callId.isBlank()) {
                            break
                        }
                        delay(1_500L)
                        current = gateway.getDeviceCall(current.callId)
                    }
                    current
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val unsupported = is404(error)
                    DeviceCallStatusResponse(
                        callId = "",
                        status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                        result = null,
                        error = DeviceCallError(
                            code = if (unsupported) "unsupported" else "call_failed",
                            message = if (unsupported) "当前云端版本暂不支持远程调用其他设备工具" else "无法联系目标设备，请稍后重试",
                        ),
                    )
                }
                val json = buildJsonObject {
                    put("callId", response.callId)
                    put("status", response.status)
                    put("result", response.result ?: JsonNull)
                    if (response.error != null) {
                        put(
                            "error",
                            buildJsonObject {
                                put("code", response.error.code)
                                put("message", response.error.message)
                            },
                        )
                    } else {
                        put("error", JsonNull)
                    }
                }
                listOf(UIMessagePart.Text(json.toString()))
            }
        },
    )

    private fun createDeviceScreenSnapshotTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_DEVICE_SCREEN_SNAPSHOT,
        description = "Capture a screen snapshot from another paired device (by deviceId) or from any active local Android virtual display when deviceId is empty, and insert a screen card into the conversation.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("deviceId", strProp("Optional target deviceId. Leave empty to capture this Android device's active virtual screen."))
                },
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            trackTool(TOOL_DEVICE_SCREEN_SNAPSHOT, "查看设备屏幕") {
                val deviceId = input.optString("deviceId")
                if (deviceId == null) {
                    captureLocalVirtualScreen(conversationId)
                } else {
                    captureRemoteDeviceScreen(deviceId, conversationId)
                }
            }
        },
    )

    private suspend fun captureLocalVirtualScreen(conversationId: Uuid?): List<UIMessagePart> {
        val overrideShot = localVirtualScreenCaptureOverride?.invoke()
        val shot = if (overrideShot != null) {
            overrideShot
        } else {
            // Read ANY active local virtual screen, NOT restricted to current runId (Brief ③).
            val activeRun = SharedScreenDisplays.firstActive()?.live
                ?: VirtualDisplayRunRegistry.firstActiveRun()
                ?: return listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("status", "unavailable")
                            put("message", "当前没有正在运行的本机虚拟屏，请先打开虚拟屏应用后再试。")
                        }.toString(),
                    ),
                )
            SharedScreenDisplays.touch(activeRun.runId)
            val attempt = screenAutomationTools?.captureVirtualFrame(activeRun.session)
                ?: return listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("status", "unavailable")
                            put("message", "虚拟屏画面暂不可读取。")
                        }.toString(),
                    ),
                )
            when (attempt) {
                is ScreenshotAttempt.Skipped -> return listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("status", "unavailable")
                            put("reason", attempt.reason)
                            put("message", "当前无法获取虚拟屏画面，可能正处于受保护页面。")
                        }.toString(),
                    ),
                )
                is ScreenshotAttempt.Attached -> {
                    val savedFile = saveBytesToChatMedia(
                        bytes = attempt.asset.data,
                        filename = "virtual-screen-${activeRun.runId.take(8)}.jpg",
                        mimeType = "image/jpeg",
                        conversationId = conversationId,
                    )
                    VirtualDisplayLastFrameCache.recordJpeg(
                        sessionId = activeRun.runId,
                        jpegBytes = attempt.asset.data,
                        filePath = savedFile.absolutePath,
                    )
                    SharedScreenDisplays.get(activeRun.runId)?.registerCardFile(savedFile)
                    LocalVirtualScreenShot(
                        liveSessionId = activeRun.runId,
                        packageName = activeRun.packageName,
                        imageRef = Uri.fromFile(savedFile).toString(),
                        width = attempt.asset.widthPx ?: 0,
                        height = attempt.asset.heightPx ?: 0,
                    )
                }
            }
        }

        val card = UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_SCREEN,
            cardId = "screen:local:${shot.liveSessionId}:${nowMs()}",
            sourceDeviceId = gateway.localDeviceId(),
            sourceDeviceName = gateway.localDeviceName(),
            title = "本机虚拟屏",
            status = CrossDeviceUnifiedContract.CARD_STATUS_RUNNING,
            createdAt = nowMs(),
            payload = buildJsonObject {
                put("liveSessionId", shot.liveSessionId)
                put("imageRef", shot.imageRef)
                if (shot.packageName.isNotBlank()) put("packageName", shot.packageName)
            },
        )
        val summaryJson = buildJsonObject {
            put("status", "ok")
            put("liveSessionId", shot.liveSessionId)
            put("imageRef", shot.imageRef)
            put("width", shot.width)
            put("height", shot.height)
        }
        return listOf(
            UIMessagePart.Image(url = shot.imageRef),
            card,
            UIMessagePart.Text(summaryJson.toString()),
        )
    }

    private suspend fun captureRemoteDeviceScreen(
        deviceId: String,
        conversationId: Uuid?,
    ): List<UIMessagePart> {
        val peek = try {
            gateway.screenPeek(
                DeviceScreenPeekRequest(
                    deviceId = deviceId,
                    maxEdgePx = 1280,
                    uploadToRelay = true,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val unsupported = is404(error)
            return listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "failed")
                        put("code", if (unsupported) "unsupported" else "screen_peek_failed")
                        put(
                            "message",
                            if (unsupported) "当前云端版本暂不支持远程看屏" else "暂时无法获取对方设备的屏幕画面",
                        )
                    }.toString(),
                ),
            )
        }
        if (peek.error != null) {
            return listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "failed")
                        put("code", peek.error.code)
                        put("message", peek.error.message.ifBlank { "获取屏幕画面失败" })
                    }.toString(),
                ),
            )
        }
        val (bytes, mimeType, filename) = when {
            !peek.relayId.isNullOrBlank() -> {
                val detail = gateway.getRelayItem(peek.relayId)
                val b64 = detail.dataBase64?.takeIf { it.isNotBlank() }
                    ?: error("远程屏幕图片数据为空")
                Triple(
                    RelayContract.decodeBase64Capped(b64),
                    detail.mimeType.ifBlank { "image/jpeg" },
                    detail.filename ?: "remote-screen.jpg",
                )
            }
            !peek.dataBase64.isNullOrBlank() -> Triple(
                RelayContract.decodeBase64Capped(peek.dataBase64),
                peek.mimeType ?: "image/jpeg",
                peek.filename ?: "remote-screen.jpg",
            )
            else -> return listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "failed")
                        put("message", "未收到屏幕画面数据")
                    }.toString(),
                ),
            )
        }
        val savedFile = saveBytesToChatMedia(bytes, filename, mimeType, conversationId)
        val imageRef = Uri.fromFile(savedFile).toString()
        val deviceLabel = peek.deviceName?.takeIf { it.isNotBlank() } ?: deviceId
        val card = UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_SCREEN,
            cardId = "screen:$deviceId:${nowMs()}",
            sourceDeviceId = deviceId,
            sourceDeviceName = deviceLabel,
            title = "${deviceLabel}的屏幕画面",
            status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
            createdAt = nowMs(),
            payload = buildJsonObject {
                put("imageRef", imageRef)
                put("deviceId", deviceId)
            },
        )
        val summaryJson = buildJsonObject {
            put("status", "ok")
            put("deviceId", deviceId)
            put("imageRef", imageRef)
            peek.width?.let { put("width", it) }
            peek.height?.let { put("height", it) }
        }
        return listOf(
            UIMessagePart.Image(url = imageRef),
            card,
            UIMessagePart.Text(summaryJson.toString()),
        )
    }

    private fun createDeviceSendFileTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_DEVICE_SEND_FILE,
        description = "Send a local file or conversation attachment to another paired device via Amber Drop, and insert a file card into the conversation.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("deviceId", strProp("Target paired deviceId from device_list."))
                    put("path", strProp("Local file path or MediaStore URI to send."))
                    put("attachmentId", strProp("Optional attachment identifier / filename from the current conversation."))
                },
                required = listOf("deviceId"),
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            trackTool(TOOL_DEVICE_SEND_FILE, "发送文件到其他设备") {
                val deviceId = input.reqString("deviceId")
                val pathArg = input.optString("path")
                val attachmentId = input.optString("attachmentId")
                val resolvedPath = pathArg
                    ?: resolveAttachmentPath(conversationId, attachmentId)
                    ?: error("请提供要发送的文件路径或会话附件。")
                val mediaResolver = resolver ?: error("文件解析服务暂不可用。")
                val resolved = mediaResolver.resolve(resolvedPath, conversationId?.toString())
                val rawBytes = resolved.readBytesCapped(RelayContract.MAX_DECODED_BYTES)
                require(rawBytes.size <= RelayContract.MAX_DECODED_BYTES) {
                    "文件超过 8 MB 传输上限"
                }
                val kind = if (resolved.isImage) RelayContract.KIND_IMAGE else RelayContract.KIND_FILE
                val created = gateway.createRelayItem(
                    RelayItemCreateRequest(
                        kind = kind,
                        targetDeviceId = deviceId,
                        mimeType = resolved.mimeType,
                        filename = resolved.displayName,
                        dataBase64 = Base64.getEncoder().encodeToString(rawBytes),
                    ),
                )
                val card = UIMessagePart.CrossDeviceCard(
                    kind = CrossDeviceUnifiedContract.CARD_KIND_FILE,
                    cardId = "file:${created.id}",
                    sourceDeviceId = gateway.localDeviceId(),
                    sourceDeviceName = gateway.localDeviceName(),
                    title = resolved.displayName,
                    status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
                    createdAt = nowMs(),
                    payload = buildJsonObject {
                        put("name", resolved.displayName)
                        put("mimeType", resolved.mimeType)
                        put("sizeBytes", rawBytes.size.toLong())
                        put("relayId", created.id)
                        put("localPath", resolvedPath)
                        put("targetDeviceId", deviceId)
                    },
                )
                listOf(
                    card,
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("relayId", created.id)
                            put("name", resolved.displayName)
                            put("sizeBytes", rawBytes.size)
                        }.toString(),
                    ),
                )
            }
        },
    )

    private fun createHandoffToDeviceTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_HANDOFF_TO_DEVICE,
        description = "Hand off the current conversation with full context (summary + recent messages + pending task) to another paired device.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("deviceId", strProp("Optional target deviceId. Omit to allow any paired device to pick up."))
                    put("pendingTask", strProp("Optional description of unfinished work to continue on the receiving device."))
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackTool(TOOL_HANDOFF_TO_DEVICE, "接力对话到其他设备") {
                val deviceId = input.optString("deviceId")
                val pendingTask = input.optString("pendingTask")
                val conversation = conversationId?.let { conversationStore?.getConversationFlowOrNull(it)?.value }
                val targetName = deviceId?.let { id -> gateway.listDevices().firstOrNull { it.deviceId == id }?.deviceName }
                sendHandoff(conversation, deviceId, targetName, pendingTask)
            }
        },
    )

    internal suspend fun sendHandoff(
        conversation: Conversation?,
        deviceId: String? = null,
        targetDeviceName: String? = null,
        pendingTask: String? = null,
        dialogueRole: GatewayEndpointRole? = null,
    ): List<UIMessagePart> {
        val mediaResolver = resolver
        val uploaded = mutableMapOf<String, app.amber.feature.macgateway.HandoffAttachmentRef>()
        val attachmentRefs = handoffSourceMessages(conversation).associate { message ->
            val paths = message.parts.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Image -> part.url
                    is UIMessagePart.Document -> part.url
                    is UIMessagePart.Video -> part.url
                    is UIMessagePart.Audio -> part.url
                    else -> null
                }
            }.distinct().take(10)
            message.id to if (mediaResolver == null) emptyList() else paths.map { path ->
                uploaded[path] ?: run {
                    val media = mediaResolver.resolve(path, conversation?.id?.toString())
                    val bytes = media.readBytesCapped(RelayContract.MAX_DECODED_BYTES)
                    val relay = gateway.createRelayItem(RelayItemCreateRequest(
                        kind = if (media.isImage) RelayContract.KIND_IMAGE else RelayContract.KIND_FILE,
                        targetDeviceId = deviceId,
                        mimeType = media.mimeType,
                        filename = media.displayName,
                        dataBase64 = Base64.getEncoder().encodeToString(bytes),
                        ttlSeconds = 15 * 60,
                    ))
                    app.amber.feature.macgateway.HandoffAttachmentRef(relay.id, relay.mimeType, media.displayName)
                        .also { uploaded[path] = it }
                }
            }
        }
        val request = buildUnifiedHandoffRequest(
            conversation = conversation,
            sourceDeviceName = gateway.localDeviceName(),
            targetDeviceId = deviceId,
            pendingTask = pendingTask,
            dialogueRole = dialogueRole,
            attachmentsByMessage = attachmentRefs,
        )
        val created = gateway.createHandoff(request)
        val targetName = targetDeviceName?.takeIf { it.isNotBlank() } ?: "其他设备"
        val messageCount = request.messages?.size ?: 0
        val card = UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_HANDOFF,
            cardId = "handoff:out:${created.id}",
            sourceDeviceId = gateway.localDeviceId(),
            sourceDeviceName = gateway.localDeviceName(),
            title = "已交给 $targetName",
            status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
            createdAt = nowMs(),
            payload = buildJsonObject {
                put("handoffId", created.id)
                put("direction", "out")
                put("summary", request.summary)
                put("messageCount", messageCount)
                put("targetDeviceName", targetName)
                pendingTask?.let { put("pendingTask", it) }
            },
        )
        return listOf(
            card,
            UIMessagePart.Text(
                buildJsonObject {
                    put("handoffId", created.id)
                    put("messageCount", messageCount)
                }.toString(),
            ),
        )
    }

    private fun createDelegateToTool(conversationId: Uuid?): Tool = Tool(
        name = TOOL_DELEGATE_TO,
        description = "Delegate a task to Mac or Amber Cloud and write the execution result card back into this local conversation.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("target", enumProp("Execution target: 'mac' or 'cloud'.", listOf("mac", "cloud")))
                    put("task", strProp("Clear task instruction to execute on Mac or Cloud."))
                },
                required = listOf("target", "task"),
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            trackTool(TOOL_DELEGATE_TO, "委派跨端执行") {
                val targetRaw = input.reqString("target").lowercase()
                val role = when (targetRaw) {
                    "mac" -> GatewayEndpointRole.MAC
                    "cloud" -> GatewayEndpointRole.CLOUD
                    else -> error("target 仅支持 'mac' 或 'cloud'")
                }
                val task = input.reqString("task")
                val convIdStr = conversationId?.toString() ?: Uuid.random().toString()
                val outcome = gateway.delegateTask(role, convIdStr, task)
                val card = UIMessagePart.CrossDeviceCard(
                    kind = CrossDeviceUnifiedContract.CARD_KIND_RESULT,
                    cardId = "result:$targetRaw:${nowMs()}",
                    sourceDeviceId = targetRaw,
                    sourceDeviceName = outcome.targetLabel,
                    title = "${outcome.targetLabel}执行结果",
                    status = outcome.status,
                    createdAt = nowMs(),
                    payload = buildJsonObject {
                        put("targetLabel", outcome.targetLabel)
                        put("summary", outcome.summary)
                        put("detailText", outcome.detailText)
                        put("attachments", outcome.attachments)
                    },
                )
                buildList {
                    if (!outcome.hasTimelineResult && outcome.status != CrossDeviceUnifiedContract.CARD_STATUS_RUNNING) {
                        add(card)
                    }
                    add(UIMessagePart.Text(buildJsonObject {
                        put("target", targetRaw)
                        put("status", outcome.status)
                        put("summary", outcome.summary)
                        put("detailText", outcome.detailText)
                        put("attachments", outcome.attachments)
                    }.toString()))
                }
            }
        },
    )

    private fun resolveAttachmentPath(conversationId: Uuid?, attachmentId: String?): String? {
        if (conversationId == null) return null
        val conv = conversationStore?.getConversationFlowOrNull(conversationId)?.value ?: return null
        val needle = attachmentId?.trim()?.takeIf { it.isNotEmpty() }
        val candidates = conv.messageNodes.asReversed().asSequence()
            .flatMap { it.currentMessage.parts.asReversed().asSequence() }
            .mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Document -> part.url to part.fileName
                    is UIMessagePart.Image -> part.url to part.url.substringAfterLast('/')
                    is UIMessagePart.Video -> part.url to part.url.substringAfterLast('/')
                    is UIMessagePart.Audio -> part.url to part.fileName
                    else -> null
                }
            }
        return if (needle == null) {
            candidates.firstOrNull()?.first
        } else {
            candidates.firstOrNull { (url, name) ->
                url == needle || name.equals(needle, ignoreCase = true) || url.endsWith(needle)
            }?.first
        }
    }

    private suspend fun saveBytesToChatMedia(
        bytes: ByteArray,
        filename: String,
        mimeType: String,
        conversationId: Uuid?,
    ): File = withContext(Dispatchers.IO) {
        val safeName = SafeMediaSourceResolver.ensureExtension(
            SafeMediaSourceResolver.sanitizeDisplayName(filename.ifBlank { "cross-device-media" }),
            mimeType,
        )
        val dir = if (conversationId != null && filesManager != null) {
            filesManager.getChatMediaDir(conversationId)
        } else {
            File(context.cacheDir, "cross_device_media").apply { mkdirs() }
        }
        val dest = File(dir, "${UUID.randomUUID()}_$safeName")
        val staged = File.createTempFile("xdev-", ".tmp", dir)
        try {
            staged.writeBytes(bytes)
            if (filesManager != null && conversationId != null) {
                filesManager.publishChatMediaFile(staged, dest)
            } else {
                staged.copyTo(dest, overwrite = true)
            }
            dest
        } finally {
            staged.delete()
        }
    }

    private suspend fun trackTool(
        toolName: String,
        title: String,
        block: suspend () -> List<UIMessagePart>,
    ): List<UIMessagePart> {
        val toolCallId = activityStore.startTool(
            toolName = toolName,
            title = title,
            runtime = "CrossDevice",
            workspace = "/cross-device",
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
        private fun handoffSourceMessages(conversation: Conversation?) = conversation?.messageNodes.orEmpty()
            .asSequence().map { it.currentMessage }
            .filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
            .toList().takeLast(CrossDeviceUnifiedContract.MAX_HANDOFF_MESSAGES)

        internal fun buildUnifiedHandoffRequest(
            conversation: Conversation?,
            sourceDeviceName: String,
            targetDeviceId: String? = null,
            pendingTask: String? = null,
            dialogueRole: GatewayEndpointRole? = null,
            workItemId: String? = null,
            attachmentsByMessage: Map<Uuid, List<app.amber.feature.macgateway.HandoffAttachmentRef>> = emptyMap(),
        ): ConversationHandoffCreateRequest {
            val messages = handoffSourceMessages(conversation)
                .mapNotNull { msg ->
                    val text = buildString {
                        msg.parts.forEach { part ->
                            when (part) {
                                is UIMessagePart.Text -> if (part.text.isNotBlank()) {
                                    if (isNotEmpty()) append('\n')
                                    append(part.text.trim())
                                }
                                is UIMessagePart.CrossDeviceCard -> {
                                    if (isNotEmpty()) append('\n')
                                    append(part.toModelContextSummary())
                                }
                                else -> Unit
                            }
                        }
                    }.trim().take(CrossDeviceUnifiedContract.MAX_HANDOFF_MESSAGE_CHARS)
                    val attachments = attachmentsByMessage[msg.id].orEmpty()
                    if (text.isEmpty() && attachments.isEmpty()) null else HandoffMessageItem(
                        role = if (msg.role == MessageRole.USER) "user" else "assistant",
                        text = text,
                        attachments = attachments,
                    )
                }

            val host = when (dialogueRole) {
                GatewayEndpointRole.CLOUD -> CrossDeviceWave2Contract.HANDOFF_HOST_CLOUD
                GatewayEndpointRole.MAC -> CrossDeviceWave2Contract.HANDOFF_HOST_MAC
                null -> CrossDeviceWave2Contract.HANDOFF_HOST_LOCAL
            }
            val title = conversation?.title?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(CrossDeviceWave2Contract.MAX_HANDOFF_TITLE_CHARS)
            val summary = buildString {
                if (!title.isNullOrBlank()) {
                    append(title)
                    append("：")
                }
                val recentTail = messages.takeLast(4).joinToString(" / ") { m ->
                    val who = if (m.role == "user") "用户" else "助手"
                    "$who: ${m.text.take(180)}"
                }
                if (recentTail.isNotBlank()) {
                    append(recentTail)
                } else {
                    append("继续当前的 Amber 对话")
                }
                if (!pendingTask.isNullOrBlank()) {
                    append("（待继续：").append(pendingTask.trim()).append("）")
                }
            }.take(CrossDeviceUnifiedContract.MAX_HANDOFF_SUMMARY_CHARS)

            return ConversationHandoffCreateRequest(
                conversationId = conversation?.id?.toString(),
                sourceConversationId = conversation?.id?.toString(),
                sourceDeviceName = sourceDeviceName.ifBlank { "Android" },
                workItemId = workItemId?.takeIf { it.isNotBlank() },
                host = host,
                title = title,
                summary = summary,
                messages = messages.takeIf { it.isNotEmpty() },
                recentMessages = messages
                    .takeLast(CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPETS)
                    .map {
                        HandoffMessageSnippet(
                            role = it.role,
                            text = it.text.take(CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPET_CHARS),
                        )
                    }
                    .takeIf { it.isNotEmpty() },
                pendingTask = pendingTask?.trim()?.takeIf { it.isNotEmpty() },
                targetDeviceId = targetDeviceId?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

        private fun is404(error: Throwable): Boolean =
            error is MacGatewayException.NotFound ||
                (error is MacGatewayException.Server && (error.statusCode == 404 || error.statusCode == 501))

        private fun JsonElement.optString(key: String): String? {
            val v = jsonObject[key]?.takeUnless { it == JsonNull } ?: return null
            require(v is JsonPrimitive && v.isString) { "'$key' must be a string." }
            return v.content.trim().takeIf { it.isNotEmpty() }
        }

        private fun JsonElement.reqString(key: String): String =
            optString(key) ?: error("缺少必填参数：$key")

        private fun strProp(description: String) = buildJsonObject {
            put("type", "string")
            put("description", description)
        }

        private fun objProp(description: String) = buildJsonObject {
            put("type", "object")
            put("description", description)
        }

        private fun enumProp(description: String, values: List<String>) = buildJsonObject {
            put("type", "string")
            put("description", description)
            put("enum", buildJsonArray { values.forEach(::add) })
        }
    }
}
