package app.amber.feature.macgateway

import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val MacGatewayWireJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * Locked cross-device Wave 1 wire constants for `DeviceToolMailbox` (`device-tool/1`).
 */
object DeviceToolContract {
    const val PROTOCOL_VERSION = "device-tool/1"
    const val PLATFORM_ANDROID = "android"
    const val MAX_LONG_POLL_SECONDS = 25
    const val MAX_RESULT_PAYLOAD_BYTES = 64 * 1024
    const val SAFE_RESULT_PAYLOAD_BYTES = 56 * 1024
    const val MAX_TOOL_SPECS_BYTES = 16 * 1024
    const val MAX_SCREEN_RECORD_BYTES = 8 * 1024 * 1024
    const val DEFAULT_SCREEN_RECORD_SECONDS = 10
    const val MIN_SCREEN_RECORD_SECONDS = 1
    const val MAX_SCREEN_RECORD_SECONDS = 30

    const val CONSENT_DEVICE_STATUS = "deviceStatus"
    const val CONSENT_CLIPBOARD = "clipboard"
    const val CONSENT_MEDIA_BRIDGE = "mediaBridge"
    const val CONSENT_VIRTUAL_SCREEN = "virtualScreen"
    const val CONSENT_SCREEN_SNAPSHOT = "screen.snapshot"
    const val CONSENT_SCREEN_RECORD = "screen.record"
    const val CONSENT_REMOTE_WAKE = "remoteWake"

    const val TOOL_DEVICE_STATUS = "device_status"
    const val TOOL_BLOCK_RUN = "block_run"
    const val TOOL_DEVICE_WAKE = "device_wake"
    const val TOOL_CLIPBOARD_READ = "device_clipboard_read"
    const val TOOL_CLIPBOARD_WRITE = "device_clipboard_write"
    const val TOOL_MEDIA_SEARCH = "device_media_search"
    const val TOOL_MEDIA_LATEST = "device_media_latest"
    const val TOOL_MEDIA_READ = "device_media_read"
    const val TOOL_VIRTUAL_SCREEN_SCREENSHOT = "android_virtual_screen_screenshot"
    const val TOOL_VIRTUAL_SCREEN_RUN = "android_virtual_screen_run"
    const val TOOL_SCREEN_SNAPSHOT = "screen.snapshot"
    const val TOOL_SCREEN_RECORD = "screen.record"

    const val STATUS_OK = "ok"
    const val STATUS_ERROR = "error"
    const val STATUS_DENIED = "denied"
    const val STATUS_UNSUPPORTED = "unsupported"
    const val STATUS_DEVICE_LOCKED = "device_locked"

    val ANDROID_TOOLS: List<String> = listOf(
        TOOL_DEVICE_STATUS,
        TOOL_DEVICE_WAKE,
        TOOL_BLOCK_RUN,
        TOOL_CLIPBOARD_READ,
        TOOL_CLIPBOARD_WRITE,
        TOOL_MEDIA_SEARCH,
        TOOL_MEDIA_LATEST,
        TOOL_MEDIA_READ,
        TOOL_VIRTUAL_SCREEN_SCREENSHOT,
        TOOL_VIRTUAL_SCREEN_RUN,
        TOOL_SCREEN_SNAPSHOT,
        TOOL_SCREEN_RECORD,
    )

    fun consentKeyForTool(tool: String): String? = when (tool.trim()) {
        TOOL_DEVICE_STATUS -> CONSENT_DEVICE_STATUS
        TOOL_DEVICE_WAKE -> CONSENT_REMOTE_WAKE
        TOOL_BLOCK_RUN -> TOOL_BLOCK_RUN
        TOOL_CLIPBOARD_READ, TOOL_CLIPBOARD_WRITE -> CONSENT_CLIPBOARD
        TOOL_MEDIA_SEARCH, TOOL_MEDIA_LATEST, TOOL_MEDIA_READ -> CONSENT_MEDIA_BRIDGE
        TOOL_VIRTUAL_SCREEN_SCREENSHOT, TOOL_VIRTUAL_SCREEN_RUN -> CONSENT_VIRTUAL_SCREEN
        TOOL_SCREEN_SNAPSHOT -> CONSENT_SCREEN_SNAPSHOT
        TOOL_SCREEN_RECORD -> CONSENT_SCREEN_RECORD
        else -> null
    }

    fun announcedToolsFor(consent: Map<String, Boolean>, mailboxEnabled: Boolean = true): List<String> {
        if (!mailboxEnabled) return emptyList()
        return ANDROID_TOOLS.filter { tool ->
            val key = consentKeyForTool(tool) ?: return@filter false
            consent[key] == true
        }
    }
}

/**
 * Locked cross-device Wave 1 wire constants for Amber Drop (`/v2/relay/items`).
 */
object RelayContract {
    const val MAX_HTTP_BODY_BYTES = 12 * 1024 * 1024
    const val MAX_DECODED_BYTES = 8 * 1024 * 1024
    const val INLINE_ATTACHMENT_FALLBACK_MAX_BYTES = 512 * 1024
    const val DEFAULT_TTL_SECONDS = 900
    const val MAX_TTL_SECONDS = 3600

    const val KIND_CLIPBOARD = "clipboard"
    const val KIND_IMAGE = "image"
    const val KIND_FILE = "file"

    const val KIND_VIDEO = "video"
    const val KIND_AUDIO = "audio"
    // The filename marks tool transport without adding fields to the Relay wire format.
    internal const val TOOL_SCREEN_FILENAME = "virtual-screen-amber-tool.jpg"
    private const val TOOL_SCREEN_TEXT_PREVIEW = "amber:tool-screen-capture"

    internal fun isToolScreenImage(
        kind: String,
        mimeType: String,
        filename: String?,
        textPreview: String? = null,
    ): Boolean =
        kind == KIND_IMAGE && mimeType.startsWith("image/", ignoreCase = true) &&
            (filename.equals(TOOL_SCREEN_FILENAME, ignoreCase = true) || textPreview == TOOL_SCREEN_TEXT_PREVIEW)

    val ALLOWED_KINDS: Set<String> = setOf(KIND_CLIPBOARD, KIND_IMAGE, KIND_FILE, KIND_VIDEO, KIND_AUDIO)
    val ALLOWED_PLATFORMS: Set<String> = setOf("ios", "macos", "android", "harmony")

    fun normalizeKind(raw: String): String {
        val kind = raw.trim().lowercase()
        require(kind in ALLOWED_KINDS) { "Unsupported relay kind: $raw" }
        return kind
    }

    fun normalizePlatformOrNull(raw: String?): String? {
        val trimmed = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when (trimmed) {
            "mac", "macos", "osx", "macbook", "imac" -> "macos"
            "iphone", "ipad", "ios" -> "ios"
            "android", "xiaomi", "phone" -> "android"
            "harmony", "harmonyos", "huawei", "pura" -> "harmony"
            else -> trimmed.takeIf { it in ALLOWED_PLATFORMS }
        }
    }

    fun validateResourceId(id: String): String {
        val trimmed = id.trim()
        require(
            trimmed.isNotEmpty() &&
                trimmed.length <= 128 &&
                trimmed != "." &&
                trimmed != ".." &&
                '/' !in trimmed &&
                '\\' !in trimmed &&
                '%' !in trimmed &&
                trimmed.none(Char::isISOControl),
        ) { "Invalid relay item id" }
        return trimmed
    }

    fun estimateBase64DecodedBytes(base64: String): Int {
        val clean = base64.trim()
        if (clean.isEmpty()) return 0
        val padding = when {
            clean.endsWith("==") -> 2
            clean.endsWith("=") -> 1
            else -> 0
        }
        return ((clean.length.toLong() * 3L) / 4L - padding).coerceAtLeast(0L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun decodeBase64Capped(base64: String, maxBytes: Int = MAX_DECODED_BYTES): ByteArray {
        val estimated = estimateBase64DecodedBytes(base64)
        require(estimated <= maxBytes) { "Relay payload exceeds $maxBytes byte limit" }
        val decoded = Base64.getDecoder().decode(base64.trim())
        require(decoded.size <= maxBytes) { "Relay payload exceeds $maxBytes byte limit" }
        return decoded
    }
}

@Serializable
data class DeviceToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class DeviceCapabilitiesRequest(
    val protocol: String = DeviceToolContract.PROTOCOL_VERSION,
    val appVersion: String = "",
    val platform: String = DeviceToolContract.PLATFORM_ANDROID,
    val deviceName: String? = null,
    val tools: List<String> = emptyList(),
    val consent: Map<String, Boolean> = emptyMap(),
    val toolSpecs: List<DeviceToolSpec>? = null,
    val lanAccel: LanAccelInfo? = null,
    val peerDirect: PeerDirectInfo? = null,
)

enum class DevicePresenceState(
    val sortRank: Int,
    val label: String,
) {
    ONLINE(sortRank = 0, label = "在线"),
    STANDBY_PUSH_REACHABLE(sortRank = 1, label = "待机 · 推送可达"),
    OFFLINE(sortRank = 2, label = "离线"),
}

@Serializable
data class DeviceCapabilitiesSnapshot(
    val deviceId: String = "",
    val deviceName: String = "",
    val platform: String = "",
    val protocol: String = DeviceToolContract.PROTOCOL_VERSION,
    val appVersion: String = "",
    val tools: List<String> = emptyList(),
    val consent: Map<String, Boolean> = emptyMap(),
    val toolSpecs: List<DeviceToolSpec> = emptyList(),
    val lanAccel: LanAccelInfo? = null,
    val peerDirect: PeerDirectInfo? = null,
    val live: Boolean = false,
    val updatedAtMs: Long = 0L,
    val pushReachable: Boolean = false,
    @Transient
    val peerDirectConnected: Boolean = false,
    val features: List<String> = emptyList(),
) {
    val presenceState: DevicePresenceState
        get() = when {
            live -> DevicePresenceState.ONLINE
            pushReachable -> DevicePresenceState.STANDBY_PUSH_REACHABLE
            else -> DevicePresenceState.OFFLINE
        }

    val isDirectlyOrCloudReachable: Boolean
        get() = live || peerDirectConnected

    val displayPresenceLabel: String
        get() = if (peerDirectConnected) "直连" else presenceState.label
}

data class DeviceCapabilitiesListResult(
    val devices: List<DeviceCapabilitiesSnapshot>,
    val peerDirectFullSync: Boolean,
    val membershipRevision: Long = 0L,
)

fun List<DeviceCapabilitiesSnapshot>.sortedByPresence(): List<DeviceCapabilitiesSnapshot> =
    sortedWith(
        compareBy<DeviceCapabilitiesSnapshot> { if (it.peerDirectConnected) -1 else it.presenceState.sortRank }
            .thenByDescending { it.updatedAtMs },
    )

@Serializable
data class DeviceCallPollItem(
    val callId: String,
    val tool: String,
    val args: JsonObject = JsonObject(emptyMap()),
    val deadlineAt: Long = 0L,
    val invocationId: String? = null,
    val requesterDeviceId: String? = null,
)

@Serializable
data class DeviceCallResultRequest(
    val status: String,
    val result: JsonElement = JsonObject(emptyMap()),
    val durationMs: Long? = null,
)

@Serializable
data class DeviceCallResultAck(
    val ok: Boolean = true,
    val replayed: Boolean = false,
    val status: String = "",
)

@Serializable
data class RelayItemCreateRequest(
    val kind: String,
    val targetDeviceId: String? = null,
    val targetPlatform: String? = null,
    val mimeType: String,
    val filename: String? = null,
    val text: String? = null,
    val dataBase64: String? = null,
    val ttlSeconds: Int? = null,
)

@Serializable
data class RelayItemMeta(
    val id: String,
    val kind: String,
    val sourceDeviceId: String = "",
    val sourceDeviceName: String = "",
    val sourcePlatform: String = "",
    val targetDeviceId: String? = null,
    val targetPlatform: String? = null,
    val mimeType: String = "application/octet-stream",
    val filename: String? = null,
    val byteSize: Long = 0L,
    val textPreview: String? = null,
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
) {
    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs > 0L && nowMs >= expiresAtMs
}

@Serializable
data class RelayItemListResponse(
    val items: List<RelayItemMeta> = emptyList(),
    val serverTimeMs: Long = 0L,
)

@Serializable
data class RelayItemDetail(
    val id: String,
    val kind: String,
    val sourceDeviceId: String = "",
    val sourceDeviceName: String = "",
    val sourcePlatform: String = "",
    val targetDeviceId: String? = null,
    val targetPlatform: String? = null,
    val mimeType: String = "application/octet-stream",
    val filename: String? = null,
    val byteSize: Long = 0L,
    val textPreview: String? = null,
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val text: String? = null,
    val dataBase64: String? = null,
)

@Serializable
data class RelayItemDeleteResponse(
    val deleted: Boolean = true,
    val id: String = "",
)

/**
 * Attachment wire descriptor for `attachments-v1` on `POST /v2/dialogue/messages`
 * and `POST /v2/work-items/{id}/inputs`.
 */
@Serializable
data class DialogueAttachmentWire(
    val relayId: String? = null,
    val mimeType: String,
    val filename: String? = null,
    val dataBase64: String? = null,
    val caption: String? = null,
) {
    fun toWireJson(): JsonObject = buildJsonObject {
        relayId?.takeIf { it.isNotBlank() }?.let { put("relayId", it) }
        put("mimeType", mimeType)
        filename?.takeIf { it.isNotBlank() }?.let { put("filename", it) }
        dataBase64?.takeIf { it.isNotBlank() }?.let { put("dataBase64", it) }
        caption?.takeIf { it.isNotBlank() }?.let { put("caption", it) }
    }
}
