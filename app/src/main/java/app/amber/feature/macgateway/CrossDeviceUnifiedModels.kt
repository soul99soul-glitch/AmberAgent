package app.amber.feature.macgateway

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Frozen P0 cross-device unified wire models (contract 2026-12-03 §2 & §4).
 * Field names are locked across iOS, macOS, Android, Harmony, and Cloud.
 */
object CrossDeviceUnifiedContract {
    const val FOREGROUND_INBOX_POLL_INTERVAL_MS = 10_000L
    const val MAX_HANDOFF_SUMMARY_CHARS = 800
    const val MAX_HANDOFF_MESSAGES = 30
    const val MAX_HANDOFF_MESSAGE_CHARS = 2_000
    const val MAX_HANDOFF_BODY_BYTES = 256 * 1024
    const val MAX_DEVICE_CALL_WAIT_SECONDS = 25

    const val CALL_STATUS_COMPLETED = "completed"
    const val CALL_STATUS_PENDING = "pending"
    const val CALL_STATUS_FAILED = "failed"

    const val CARD_KIND_SCREEN = "screen"
    const val CARD_KIND_RESULT = "result"
    const val CARD_KIND_FILE = "file"
    const val CARD_KIND_APPROVAL = "approval"
    const val CARD_KIND_HANDOFF = "handoff"
    const val CARD_KIND_ORCHESTRATION = "orchestration"

    const val CARD_STATUS_PENDING = "pending"
    const val CARD_STATUS_RUNNING = "running"
    const val CARD_STATUS_DONE = "done"
    const val CARD_STATUS_FAILED = "failed"
    const val CARD_STATUS_EXPIRED = "expired"

    const val ORCH_STEP_PENDING = "pending"
    const val ORCH_STEP_RUNNING = "running"
    const val ORCH_STEP_WAITING_APPROVAL = "waiting_approval"
    const val ORCH_STEP_DONE = "done"
    const val ORCH_STEP_FAILED = "failed"
    const val ORCH_STEP_SKIPPED = "skipped"
}

/**
 * Tracks optional cloud endpoints that may return HTTP 404 on older cloud daemons.
 * When false, UI hides the corresponding action buttons or silently degrades without surfacing errors.
 */
data class CrossDeviceFeatureAvailability(
    val deviceCallsSupported: Boolean = true,
    val screenPeekSupported: Boolean = true,
    val inboxSupported: Boolean = true,
    val handoffsSupported: Boolean = true,
    val relaySupported: Boolean = true,
    val approvalsSupported: Boolean = true,
    val eventStreamSupported: Boolean = true,
    val lanTicketSupported: Boolean = true,
    val deviceEventsSupported: Boolean = true,
    val checkpointsSupported: Boolean = true,
)

// ---------------------------------------------------------------------------
// §2.1 Client-initiated device call (`POST /v2/devices/{targetDeviceId}/calls`)
// ---------------------------------------------------------------------------

@Serializable
data class DeviceCallCreateRequest(
    val tool: String,
    val arguments: JsonObject = JsonObject(emptyMap()),
    val waitSeconds: Int = 20,
    val conversationId: String? = null,
)

/**
 * Contract §1.3 single-redelivery request shape for `POST /v2/devices/{targetDeviceId}/calls`.
 * Deliberately omits top-level `tool` so older Cloud servers reject it cleanly instead of
 * silently dropping `invocationId`.
 */
@Serializable
data class DeviceCallRedeliveryRequest(
    val invocationId: String,
    val deadlineAt: Long,
    val peerRequest: DeviceCallCreateRequest,
)

@Serializable
data class DeviceCallError(
    val code: String = "error",
    val message: String = "",
)

internal const val VIDEO_WATCH_RPC = "video.watch"

// The default decoder also accepts quoted booleans. Only wire booleans control delivery.
private object OriginToolOnlySerializer : KSerializer<Boolean?> by Boolean.serializer().nullable {
    override fun deserialize(decoder: Decoder): Boolean? = when ((decoder as JsonDecoder).decodeJsonElement()) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> null
    }
}

@Serializable
data class DeviceCallStatusResponse(
    val callId: String = "",
    val status: String = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
    val result: JsonElement? = null,
    val error: DeviceCallError? = null,
    @kotlinx.serialization.Transient val progress: CrossDeviceTaskSnapshot? = null,
    val scope: String? = null,
    val messageKind: String? = null,
    @Serializable(with = OriginToolOnlySerializer::class) val originToolOnly: Boolean? = null,
    @kotlinx.serialization.Transient internal val rejectedBeforeQueue: Boolean = false,
)

// ---------------------------------------------------------------------------
// §2.2 Remote screen peek (`POST /v2/devices/screen-peek`)
// ---------------------------------------------------------------------------

@Serializable
data class DeviceScreenPeekRequest(
    val deviceId: String? = null,
    val maxEdgePx: Int? = null,
    val uploadToRelay: Boolean = true,
)

@Serializable
data class DeviceScreenPeekResponse(
    val status: String? = null,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val relayId: String? = null,
    val dataBase64: String? = null,
    val mimeType: String? = null,
    val filename: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val error: DeviceCallError? = null,
)

// ---------------------------------------------------------------------------
// §2.3 Conversation handoff v2 fields (`POST /v2/handoff`)
// ---------------------------------------------------------------------------

@Serializable
data class HandoffAttachmentRef(
    val relayId: String,
    val mimeType: String,
    val name: String? = null,
)

@Serializable
data class HandoffMessageItem(
    val role: String,
    val text: String,
    val attachments: List<HandoffAttachmentRef> = emptyList(),
)

// ---------------------------------------------------------------------------
// §2.4 Cross-device unified inbox (`GET /v2/cross-device/inbox?since=<epochMs>`)
// ---------------------------------------------------------------------------

@Serializable
data class CrossDeviceCallReceipt(
    val callId: String = "",
    val targetDeviceId: String? = null,
    val targetDeviceName: String? = null,
    val sourceDeviceId: String? = null,
    val sourceDeviceName: String? = null,
    val tool: String = "",
    val status: String = "",
    val summary: String? = null,
    val result: JsonElement? = null,
    val error: DeviceCallError? = null,
    val createdAtMs: Long = 0L,
    val scope: String? = null,
    val messageKind: String? = null,
    @Serializable(with = OriginToolOnlySerializer::class) val originToolOnly: Boolean? = null,
) {
    internal val toolOnly: Boolean get() = originToolOnly == true || tool == VIDEO_WATCH_RPC
    internal val isDeviceResult: Boolean
        get() = !toolOnly && (scope == null || scope == "collaboration") && (messageKind == null || messageKind == "raw_result")
}

/** Old tool results identify their private Relay image even when the upload was unmarked. */
internal fun CrossDeviceCallReceipt.screenRelayId(): String? {
    val payload = result as? JsonObject ?: return null
    val ref = when (tool.trim().lowercase()) {
        DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN, DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
        DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT, "screen_screenshot" ->
            (payload["screenshot"] as? JsonObject)?.get("relayId") ?: payload["relayId"]
        DeviceToolContract.TOOL_SCREEN_RECORD -> payload["posterRef"] ?: payload["posterRelayId"]
        else -> null
    }
    return (ref as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

@Serializable
data class CrossDeviceInboxResponse(
    val now: Long = 0L,
    val approvals: List<PendingApprovalItem> = emptyList(),
    val handoffs: List<ConversationHandoffItem> = emptyList(),
    val relayItems: List<RelayItemMeta> = emptyList(),
    val callReceipts: List<CrossDeviceCallReceipt> = emptyList(),
)

enum class CrossDeviceActivityKind {
    APPROVAL,
    HANDOFF,
    RELAY,
    CALL_RECEIPT,
}

data class CrossDeviceActivityItem(
    val id: String,
    val kind: CrossDeviceActivityKind,
    val title: String,
    val subtitle: String,
    val sourceLabel: String,
    val statusLabel: String,
    val createdAtMs: Long,
)

// ---------------------------------------------------------------------------
// Phase 2 §3.3 — Optional LAN direct data-plane acceleration
// ---------------------------------------------------------------------------

@Serializable
data class LanAccelInfo(
    val enabled: Boolean = false,
    val addresses: List<String> = emptyList(),
    val port: Int = 47823,
    val spkiFingerprint: String = "",
) {
    fun isUsable(): Boolean = enabled && addresses.isNotEmpty() && port in 1..65535 && spkiFingerprint.isNotBlank()
}

@Serializable
data class LanTicketRequest(
    val scope: String,
    val sizeBytes: Long? = null,
    val mimeType: String? = null,
    val filename: String? = null,
)

@Serializable
data class LanTicketResponse(
    val ticketId: String = "",
    val secret: String = "",
    val expiresAtMs: Long = 0L,
    val lanAccel: LanAccelInfo? = null,
)

object LanAccelScope {
    const val FILE_UPLOAD = "file_upload"
    const val FILE_DOWNLOAD = "file_download"
    const val SCREEN_PEEK = "screen_peek"
    const val MAX_LAN_FILE_BYTES = 512L * 1024L * 1024L
    const val CONNECT_TIMEOUT_MS = 1_500L
}

// ---------------------------------------------------------------------------
// Phase 2 §2.2 — Real-time SSE event stream (`GET /v2/events/stream`)
// ---------------------------------------------------------------------------

object CrossDeviceEventType {
    const val APPROVAL_CREATED = "approval.created"
    const val APPROVAL_RESOLVED = "approval.resolved"
    const val APPROVAL_STATUS_SYNCED = "approval.status_synced"
    const val HANDOFF_CREATED = "handoff.created"
    const val HANDOFF_DELETED = "handoff.deleted"
    const val RELAY_CREATED = "relay.created"
    const val RELAY_DELETED = "relay.deleted"
    const val DEVICE_CALL_PROGRESS = "device_call.progress"
    const val DEVICE_CALL_QUEUED = "device_call.queued"
    const val DEVICE_CALL_COMPLETED = "device_call.completed"
    const val LAN_TICKET_ISSUED = "lan_ticket.issued"
    const val DIALOGUE_EVENT = "dialogue.event"
    const val DIALOGUE_PROCESS = "dialogue.process"
    const val DEVICE_PRESENCE = "device.presence"
    const val DEVICE_REMOVED = "device.removed"
    const val SYNC_HINT = "sync.hint"
    const val ORCHESTRATION_STEP_UPDATED = "orchestration.step_updated"
    const val STREAM_RESET = "stream.reset"
}

@Serializable
data class CrossDeviceEventEnvelope(
    val eventSeq: Long = 0L,
    val eventId: String = "",
    val type: String = "",
    val occurredAtMs: Long = 0L,
    val conversationId: String? = null,
    val payload: JsonElement = JsonObject(emptyMap()),
)

@Serializable
data class ApprovalResolvedEventPayload(
    val id: String = "",
    val status: String = "",
    val actorDeviceId: String? = null,
    val ownerDeviceId: String? = null,
    val conversationId: String? = null,
    val toolCallId: String? = null,
    val statusOnly: Boolean = false,
    val localSync: Boolean = false,
    val origin: String? = null,
    val answer: String? = null,
    val reason: String? = null,
    val scope: String? = null,
    val messageKind: String? = null,
) {
    internal val isApprovalEvent: Boolean
        get() = (scope == null || scope == "collaboration") && (messageKind == null || messageKind == "approval")

    val isStatusOnlySync: Boolean
        get() = statusOnly ||
            localSync ||
            origin.equals("owner_local_sync", ignoreCase = true) ||
            origin.equals("status_only", ignoreCase = true)
}

@Serializable
data class ResourceIdEventPayload(
    val id: String = "",
)

@Serializable
data class DialogueProcessEventPayload(
    val conversationId: String? = null,
    val workItemId: String? = null,
    val host: String? = null,
    val statusText: String = "",
    val updatedAtMs: Long = 0L,
)

@Serializable
data class SyncHintEventPayload(
    val domain: String = "",
    val revision: Long = 0L,
)

@Serializable
data class StreamResetEventPayload(
    val reason: String = "",
    val latestEventSeq: Long = 0L,
)

// ---------------------------------------------------------------------------
// Phase 2 §4.2 — Multi-step cross-device orchestration card payload models
// ---------------------------------------------------------------------------

@Serializable
data class OrchestrationStepItem(
    val stepId: String,
    val title: String,
    val targetDeviceId: String = "",
    val targetDeviceName: String = "",
    val tool: String = "",
    val status: String = CrossDeviceUnifiedContract.ORCH_STEP_PENDING,
    val callId: String? = null,
    val outputSummary: String? = null,
    val relayId: String? = null,
)

@Serializable
data class OrchestrationFinalResult(
    val summary: String = "",
    val attachments: List<HandoffAttachmentRef> = emptyList(),
)
