package app.amber.feature.macgateway

import kotlinx.serialization.Serializable

/**
 * Locked cross-device Wave 2 wire contracts (#3 Approvals, #4 DeviceContextSnapshot,
 * #5 Todo/Memory/Rules/Soul unified sync, #7 Conversation Handoff).
 */
object CrossDeviceWave2Contract {
    const val PLATFORM_ANDROID = "android"

    // #3 Approvals
    const val APPROVAL_KIND_TOOL = "tool_approval"
    const val APPROVAL_KIND_ASK_USER = "ask_user"
    const val DECISION_APPROVE = "approve"
    const val DECISION_DENY = "deny"
    const val DECISION_ANSWER = "answer"
    const val STATUS_APPROVED = "approved"
    const val STATUS_DENIED = "denied"
    const val STATUS_REJECTED = "rejected"
    const val STATUS_ANSWERED = "answered"
    const val STATUS_ALREADY_RESOLVED = "already_resolved"
    const val STATUS_PENDING = "pending"
    const val STATUS_WAITING = "waiting"
    const val STATUS_SUSPENDED = "suspended"
    const val STATUS_AWAITING_LOCAL_APPROVAL = "awaiting_local_approval"
    const val STATUS_LOCAL_APPROVAL_REQUIRED = "local_approval_required"
    const val STATUS_EXPIRED = "expired"

    // #4 DeviceContextSnapshot
    const val FOREGROUND_ACTIVE = "active"
    const val FOREGROUND_BACKGROUND = "background"
    const val FOREGROUND_LOCKED = "locked"
    const val NETWORK_WIFI = "wifi"
    const val NETWORK_CELLULAR = "cellular"
    const val NETWORK_ETHERNET = "ethernet"
    const val NETWORK_OFFLINE = "offline"
    const val MIN_CONTEXT_UPLOAD_INTERVAL_MS = 60_000L

    // #5 Todo Sync
    const val TODO_STATUS_OPEN = "open"
    const val TODO_STATUS_DONE = "done"
    const val TODO_STATUS_ARCHIVED = "archived"

    // #7 Conversation Handoff
    const val HANDOFF_HOST_CLOUD = "cloud"
    const val HANDOFF_HOST_MAC = "mac"
    const val HANDOFF_HOST_LOCAL = "local"
    const val HANDOFF_KIND_CONTINUE = "continue"
    const val HANDOFF_KIND_RETURN_RESULT = "return_result"
    const val HANDOFF_TTL_SECONDS = 900
    const val MAX_HANDOFF_SUMMARY_CHARS = 800
    const val MAX_HANDOFF_TITLE_CHARS = 120
    const val MAX_HANDOFF_SNIPPETS = 10
    const val MAX_HANDOFF_SNIPPET_CHARS = 400

    val ALLOWED_DECISIONS: Set<String> = setOf(DECISION_APPROVE, DECISION_DENY, DECISION_ANSWER)
    val ALLOWED_FOREGROUND_STATES: Set<String> = setOf(FOREGROUND_ACTIVE, FOREGROUND_BACKGROUND, FOREGROUND_LOCKED)
    val ALLOWED_NETWORK_TYPES: Set<String> = setOf(NETWORK_WIFI, NETWORK_CELLULAR, NETWORK_ETHERNET, NETWORK_OFFLINE)
    val ALLOWED_TODO_STATUSES: Set<String> = setOf(TODO_STATUS_OPEN, TODO_STATUS_DONE, TODO_STATUS_ARCHIVED)
    val ALLOWED_HANDOFF_HOSTS: Set<String> = setOf(HANDOFF_HOST_CLOUD, HANDOFF_HOST_MAC, HANDOFF_HOST_LOCAL)
    val ALLOWED_HANDOFF_KINDS: Set<String> = setOf(HANDOFF_KIND_CONTINUE, HANDOFF_KIND_RETURN_RESULT)

    fun sanitizeActiveSummary(raw: String?): String? = raw?.trim()?.takeIf {
        it in setOf("虚拟屏任务运行中", "正在使用 Amber", "设备已锁屏", "Amber 在后台待命")
    }

    fun normalizeNetworkType(raw: String?): String = when (raw?.trim()?.lowercase()) {
        NETWORK_WIFI -> NETWORK_WIFI
        NETWORK_CELLULAR, "mobile", "lte", "5g", "4g" -> NETWORK_CELLULAR
        NETWORK_ETHERNET -> NETWORK_ETHERNET
        else -> NETWORK_OFFLINE
    }

    fun normalizeForegroundState(raw: String?): String = when (raw?.trim()?.lowercase()) {
        FOREGROUND_ACTIVE -> FOREGROUND_ACTIVE
        FOREGROUND_LOCKED -> FOREGROUND_LOCKED
        else -> FOREGROUND_BACKGROUND
    }

    fun normalizeHandoffHost(raw: String?): String = when (raw?.trim()?.lowercase()) {
        HANDOFF_HOST_CLOUD -> HANDOFF_HOST_CLOUD
        HANDOFF_HOST_MAC -> HANDOFF_HOST_MAC
        else -> HANDOFF_HOST_LOCAL
    }

    fun normalizeHandoffKind(raw: String?): String = when (raw?.trim()?.lowercase()) {
        HANDOFF_KIND_RETURN_RESULT -> HANDOFF_KIND_RETURN_RESULT
        else -> HANDOFF_KIND_CONTINUE
    }

    fun formatPlatformLabel(platform: String?): String = when (platform?.trim()?.lowercase()) {
        "macos", "mac" -> "Mac"
        "ios" -> "iPhone"
        "android" -> "Android"
        "harmony", "harmonyos" -> "鸿蒙"
        "cloud" -> "云端"
        else -> platform?.trim()?.takeIf { it.isNotEmpty() } ?: "其他设备"
    }
}

// ---------------------------------------------------------------------------
// #3 Approve Anywhere (`/v2/approvals/pending` & `/v2/approvals/{id}/resolve`)
// ---------------------------------------------------------------------------

@Serializable
data class PendingApprovalItem(
    val id: String,
    val kind: String = CrossDeviceWave2Contract.APPROVAL_KIND_TOOL,
    val sessionId: String? = null,
    val workItemId: String? = null,
    val toolCallId: String = "",
    val toolName: String = "",
    val detail: String = "",
    val highRisk: Boolean = false,
    val riskLevel: String = "L3",
    val requiresLocalApproval: Boolean = false,
    val sourceDeviceId: String? = null,
    val sourcePlatform: String? = null,
    val question: String? = null,
    val options: List<String>? = null,
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long? = null,
    val callId: String? = null,
    val roundtripId: String? = null,
    val originDeviceId: String? = null,
    val originConversationId: String? = null,
    val runId: String? = null,
) {
    val isAskUser: Boolean
        get() = kind.equals(CrossDeviceWave2Contract.APPROVAL_KIND_ASK_USER, ignoreCase = true)

    /**
     * Marks operations flagged as high-risk / L3 / `requiresLocalApproval`.
     * Per Phase 2 D6 decision (2026-12-04): remote approval is permitted when the native app is in
     * foreground, unlocked, AND biometric verification succeeds; voice-only approval remains blocked.
     */
    val mustApproveLocally: Boolean
        get() = requiresLocalApproval || riskLevel.trim().uppercase() !in setOf("L1", "L2")

    /** Whether approving this request from mobile requires foreground + biometric confirmation (D6). */
    val requiresBiometricApproval: Boolean
        get() = highRisk || mustApproveLocally

    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs != null && expiresAtMs > 0L && nowMs >= expiresAtMs
}

@Serializable
data class PendingApprovalsResponse(
    val items: List<PendingApprovalItem> = emptyList(),
    val serverTimeMs: Long = 0L,
)

@Serializable
data class DeviceApprovalReportRequest(
    val id: String = "",
    val kind: String = CrossDeviceWave2Contract.APPROVAL_KIND_TOOL,
    val conversationId: String? = null,
    val workItemId: String? = null,
    val toolCallId: String = "",
    val toolName: String = "",
    val detail: String = "",
    val riskLevel: String = "L2",
    val highRisk: Boolean = false,
    val requiresLocalApproval: Boolean = false,
    val targetSummary: String? = null,
    val diffPreview: String? = null,
    val question: String? = null,
    val options: List<String>? = null,
)

@Serializable
data class DeviceApprovalReportResponse(
    val id: String = "",
    val status: String = "",
    val createdAtMs: Long = 0L,
)

@Serializable
data class ApprovalResolveRequest(
    val decision: String,
    val answer: String? = null,
    val reason: String? = null,
    val actorDeviceId: String? = null,
    val actorPlatform: String? = CrossDeviceWave2Contract.PLATFORM_ANDROID,
    val trustedForeground: Boolean? = null,
    val biometricVerified: Boolean? = null,
)

@Serializable
data class ApprovalResolveResponse(
    val resolved: Boolean,
    val id: String,
    val status: String,
) {
    val normalizedStatus: String
        get() = status.trim().lowercase()

    val isAwaitingOrSuspended: Boolean
        get() = normalizedStatus in setOf(
            CrossDeviceWave2Contract.STATUS_PENDING,
            CrossDeviceWave2Contract.STATUS_WAITING,
            CrossDeviceWave2Contract.STATUS_SUSPENDED,
            CrossDeviceWave2Contract.STATUS_AWAITING_LOCAL_APPROVAL,
            CrossDeviceWave2Contract.STATUS_LOCAL_APPROVAL_REQUIRED,
            "deferred",
            "remote_l3_suspended",
            "remote_l3_approval_suspended",
            "remote_approval_suspended",
        )

    val isDeniedOrRejected: Boolean
        get() = normalizedStatus in setOf(
            CrossDeviceWave2Contract.STATUS_DENIED,
            CrossDeviceWave2Contract.STATUS_REJECTED,
        )
}

data class CrossDeviceApprovalEntry(
    val slotRole: GatewayEndpointRole,
    val gatewayName: String,
    val item: PendingApprovalItem,
    val connectionGeneration: Long,
) {
    val key: String get() = "${slotRole.name}:$connectionGeneration:${item.id}"

    val sourceSummary: String get() = listOf(
        item.sourcePlatform?.trim().orEmpty().ifBlank { slotRole.name },
        item.sourceDeviceId?.trim().orEmpty().ifBlank { gatewayName },
    ).joinToString(" · ")

    val riskAndTool: String get() = "${item.riskLevel.ifBlank { "L3" }} · ${item.toolName.ifBlank { "未知操作" }}"
}

// ---------------------------------------------------------------------------
// #4 DeviceContextSnapshot (`/v2/device-context/snapshot`)
// ---------------------------------------------------------------------------

@Serializable
data class NotificationInsight(
    val id: String,
    val packageName: String,
    val postedAtMs: Long,
    val title: String,
    val text: String,
) {
    override fun toString() = "NotificationInsight(redacted)"
}

@Serializable
data class DeviceContextSnapshotUpload(
    val capturedAtEpochMs: Long,
    val platform: String = CrossDeviceWave2Contract.PLATFORM_ANDROID,
    val foregroundState: String = CrossDeviceWave2Contract.FOREGROUND_ACTIVE,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val networkType: String = CrossDeviceWave2Contract.NETWORK_OFFLINE,
    val lastActiveAtMs: Long? = null,
    val activeSummary: String? = null,
    val notificationBatch: List<NotificationInsight>? = null,
)

@Serializable
data class RemoteDevicePresenceSnapshot(
    val deviceId: String? = null,
    val deviceName: String? = null,
    val platform: String? = null,
    val foregroundState: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val networkType: String? = null,
    val lastActiveAtMs: Long? = null,
    val activeSummary: String? = null,
)

@Serializable
data class DeviceContextSnapshotResponse(
    val status: String? = null,
    val deviceId: String? = null,
    val platform: String? = null,
    val foregroundState: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val networkType: String? = null,
    val lastActiveAtMs: Long? = null,
    val activeSummary: String? = null,
    val capturedAtEpochMs: Long? = null,
    val ttlSeconds: Long? = null,
    val expiresAtEpochMs: Long? = null,
    val devices: List<RemoteDevicePresenceSnapshot> = emptyList(),
    val notificationBatchSupported: Boolean = false,
)

// ---------------------------------------------------------------------------
// #5 PersonalTodo Sync (`/v2/todos?since=<ms>` & `POST /v2/todos/batch`)
// ---------------------------------------------------------------------------

@Serializable
data class SyncTodoItem(
    val id: String,
    val title: String,
    val notes: String? = null,
    val status: String = CrossDeviceWave2Contract.TODO_STATUS_OPEN,
    val dueAtMs: Long? = null,
    val priority: Int? = null,
    val sourceDeviceId: String? = null,
    val updatedAtMs: Long = 0L,
    val deletedAtMs: Long? = null,
)

@Serializable
data class TodoSyncListResponse(
    val items: List<SyncTodoItem> = emptyList(),
    val serverTimeMs: Long = 0L,
)

@Serializable
data class TodoSyncBatchRequest(
    val items: List<SyncTodoItem>,
)

@Serializable
data class TodoSyncBatchResponse(
    val items: List<SyncTodoItem> = emptyList(),
    val mergedCount: Int = 0,
    val serverTimeMs: Long = 0L,
)

/**
 * Human-readable unified sync status surfaced in "Amber 多终端".
 */
data class CrossDeviceSyncSummary(
    val syncing: Boolean = false,
    val lastSyncAtMs: Long? = null,
    val soulSynced: Boolean? = null,
    val memorySynced: Boolean? = null,
    val todoSynced: Boolean? = null,
    val todoSupported: Boolean = true,
    val rulesSynced: Boolean? = null,
    val rulesSupported: Boolean = true,
    val rulesCount: Int? = null,
    val activeRulesCount: Int? = null,
    val lastError: String? = null,
)

// ---------------------------------------------------------------------------
// #7 Conversation Handoff (`/v2/handoff`, `/v2/handoff/latest`, `/v2/handoff/{id}`)
// ---------------------------------------------------------------------------

@Serializable
data class HandoffMessageSnippet(
    val role: String,
    val text: String,
)

@Serializable
data class ConversationHandoffCreateRequest(
    val kind: String? = null,
    val roundtripId: String? = null,
    val autoReturn: Boolean = false,
    val conversationId: String? = null,
    val sourceConversationId: String? = null,
    val targetConversationId: String? = null,
    val sourceDeviceName: String? = null,
    val workItemId: String? = null,
    val host: String = CrossDeviceWave2Contract.HANDOFF_HOST_LOCAL,
    val title: String? = null,
    val summary: String,
    val messages: List<HandoffMessageItem>? = null,
    val recentMessages: List<HandoffMessageSnippet>? = null,
    val pendingTask: String? = null,
    val targetDeviceId: String? = null,
    val targetPlatform: String? = null,
    val continuity: HandoffContinuityPacket? = null,
    val taskId: String? = null,
    val deliveryId: String? = null,
    val eventId: String? = null,
    val messageKind: String? = null,
    val phase: String? = null,
)

@Serializable
data class ConversationHandoffItem(
    val id: String,
    val kind: String = CrossDeviceWave2Contract.HANDOFF_KIND_CONTINUE,
    val roundtripId: String? = null,
    val autoReturn: Boolean = false,
    val conversationId: String? = null,
    val sourceConversationId: String? = null,
    val targetConversationId: String? = null,
    val workItemId: String? = null,
    val host: String = CrossDeviceWave2Contract.HANDOFF_HOST_LOCAL,
    val title: String? = null,
    val summary: String = "",
    val messages: List<HandoffMessageItem> = emptyList(),
    val recentMessages: List<HandoffMessageSnippet> = emptyList(),
    val pendingTask: String? = null,
    val continuity: HandoffContinuityPacket? = null,
    val sourceDeviceId: String = "",
    val sourceDeviceName: String = "",
    val sourcePlatform: String = "",
    val targetDeviceId: String? = null,
    val targetPlatform: String? = null,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val status: String? = null,
    val phase: String? = null,
    val realm: String? = null,
    val taskId: String? = null,
    val eventId: String? = null,
    val revision: Long? = null,
    val resultVersion: Int? = null,
    val origin: CollabOrigin? = null,
    val owner: String? = null,
    val executor: String? = null,
    val scope: String? = null,
    val messageKind: String? = null,
    val deliveryMode: String? = null,
    val deliveryId: String? = null,
    val claimEpoch: Long? = null,
    val leaseUntilMs: Long? = null,
    val claimRequestId: String? = null,
    val aliases: CollabAliases? = null,
    val requiredVersion: Int? = null,
) {
    fun returnDestination(localDeviceId: String?): kotlin.uuid.Uuid? {
        if (!canReturn || localDeviceId.isNullOrBlank() || targetDeviceId != localDeviceId) return null
        return targetConversationId?.let { runCatching { kotlin.uuid.Uuid.parse(it) }.getOrNull() }
    }

    val isReturnResult: Boolean
        get() = kind.equals(CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT, ignoreCase = true)

    internal val canContinue: Boolean
        get() = kind.equals(CrossDeviceWave2Contract.HANDOFF_KIND_CONTINUE, ignoreCase = true) &&
            if (autoReturn) {
                (scope == null || scope == "collaboration") && (messageKind == null || messageKind == "execute")
            } else {
                (scope == null || scope == "chat") && (messageKind == null || messageKind == "user_direct") &&
                    deliveryId == null && (requiredVersion == null || requiredVersion == 1)
            }

    internal val canReturn: Boolean
        get() = isReturnResult && (scope == null || scope == "collaboration") &&
            (messageKind == null || messageKind == "raw_result")

    val isUnifiedRoundtrip: Boolean
        get() = autoReturn && !isReturnResult

    fun roundtripKey(): String =
        roundtripId?.trim()?.takeIf { it.isNotEmpty() } ?: id

    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs > 0L && nowMs >= expiresAtMs

    fun sourceLabel(): String =
        sourceDeviceName.trim().takeIf { it.isNotEmpty() }
            ?: CrossDeviceWave2Contract.formatPlatformLabel(sourcePlatform)

    /** Returns contract `messages` if present, falling back to legacy `recentMessages`. */
    fun resolvedMessages(): List<HandoffMessageItem> =
        if (messages.isNotEmpty()) {
            messages
        } else {
            recentMessages.map { HandoffMessageItem(role = it.role, text = it.text) }
        }
}

@Serializable
data class ConversationHandoffListResponse(
    val items: List<ConversationHandoffItem> = emptyList(),
    val serverTimeMs: Long = 0L,
)

@Serializable
data class ConversationHandoffDeleteResponse(
    val deleted: Boolean = true,
    val id: String = "",
)

data class CrossDeviceHandoffEntry(
    val slotRole: GatewayEndpointRole,
    val gatewayName: String,
    val item: ConversationHandoffItem,
    val connectionGeneration: Long,
) {
    val key: String get() = "${slotRole.name}:$connectionGeneration:${item.id}"
}
