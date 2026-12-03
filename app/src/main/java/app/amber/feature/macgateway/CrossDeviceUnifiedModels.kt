package app.amber.feature.macgateway

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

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

    const val CARD_STATUS_PENDING = "pending"
    const val CARD_STATUS_RUNNING = "running"
    const val CARD_STATUS_DONE = "done"
    const val CARD_STATUS_FAILED = "failed"
    const val CARD_STATUS_EXPIRED = "expired"
}

/**
 * Tracks optional P0 cloud endpoints that may return HTTP 404 on older cloud daemons.
 * When false, UI hides the corresponding action buttons without surfacing errors.
 */
data class CrossDeviceFeatureAvailability(
    val deviceCallsSupported: Boolean = true,
    val screenPeekSupported: Boolean = true,
    val inboxSupported: Boolean = true,
    val handoffsSupported: Boolean = true,
    val relaySupported: Boolean = true,
    val approvalsSupported: Boolean = true,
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

@Serializable
data class DeviceCallError(
    val code: String = "error",
    val message: String = "",
)

@Serializable
data class DeviceCallStatusResponse(
    val callId: String = "",
    val status: String = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
    val result: JsonElement? = null,
    val error: DeviceCallError? = null,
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
)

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
