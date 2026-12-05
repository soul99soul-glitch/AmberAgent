package app.amber.feature.macgateway

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Locked Plan A Phase 1 wire contracts for real-time cross-device continuity,
 * byte-level aligned across Cloud / iOS / macOS / Android / HarmonyOS.
 */
object CrossDeviceContinuityContract {
    const val MODE_EXPLICIT_HANDOFF = "explicit_handoff"
    const val MODE_PASSIVE_CHECKPOINT = "passive_checkpoint"

    const val TASK_STATUS_IDLE = "idle"
    const val TASK_STATUS_RUNNING = "running"
    const val TASK_STATUS_WAITING_APPROVAL = "waiting_approval"

    const val MAX_HANDOFF_RECENT_MESSAGES = 10
    const val MAX_CHECKPOINT_RECENT_MESSAGES = 6
    const val MAX_WIRE_TITLE_CHARS = 160
    const val MAX_WIRE_SUMMARY_CHARS = 2_000
    const val MAX_WIRE_MESSAGE_CHARS = 1_000
    const val MAX_HANDOFF_BODY_BYTES = 128 * 1024
    const val MAX_WHAT_JUST_HAPPENED_CHARS = 600
    const val MAX_TOOL_SUMMARIES = 6
    const val MAX_ARTIFACT_REFS = 6
    const val MAX_WORKING_MEMORIES = 6
    const val MAX_OPEN_LOOPS = 5

    const val CHECKPOINT_TTL_MS = 30L * 60L * 1000L
    const val FRESH_CHECKPOINT_WINDOW_MS = 3L * 60L * 1000L

    const val DEFAULT_EVENTS_WAIT_SECONDS = 25
    const val MAX_EVENTS_WAIT_SECONDS = 25

    const val MAX_PROMPT_BLOCK_CHARS = 2_400
    const val MAX_COMPACT_PROMPT_BLOCK_CHARS = 800

    val ALLOWED_MODES: Set<String> = setOf(MODE_EXPLICIT_HANDOFF, MODE_PASSIVE_CHECKPOINT)
    val ALLOWED_TASK_STATUSES: Set<String> = setOf(
        TASK_STATUS_IDLE,
        TASK_STATUS_RUNNING,
        TASK_STATUS_WAITING_APPROVAL,
    )

    fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
        MODE_PASSIVE_CHECKPOINT -> MODE_PASSIVE_CHECKPOINT
        else -> MODE_EXPLICIT_HANDOFF
    }

    fun normalizeTaskStatus(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        TASK_STATUS_IDLE -> TASK_STATUS_IDLE
        TASK_STATUS_RUNNING -> TASK_STATUS_RUNNING
        TASK_STATUS_WAITING_APPROVAL -> TASK_STATUS_WAITING_APPROVAL
        else -> null
    }
}

object DeviceEventType {
    const val HANDOFF_CREATED = "handoff.created"
    const val HANDOFF_CHECKPOINT = "handoff.checkpoint"
    const val RELAY_CREATED = "relay.created"
    const val APPROVAL_PENDING = "approval.pending"
    const val APPROVAL_RESOLVED = "approval.resolved"
    const val PROACTIVE_WHISPER = "proactive.whisper"
}

// ---------------------------------------------------------------------------
// 1. Unified Device Real-time Events (`GET /v2/devices/self/events`)
// ---------------------------------------------------------------------------

@Serializable
data class DeviceEvent(
    val seq: Long = 0L,
    val type: String = "",
    val sourceDeviceId: String = "",
    val sourceDeviceName: String = "",
    val sourcePlatform: String = "",
    val targetDeviceId: String? = null,
    val targetPlatform: String? = null,
    val entityId: String? = null,
    val createdAtMs: Long = 0L,
    val payload: JsonObject? = null,
)

@Serializable
data class DeviceEventsResponse(
    val events: List<DeviceEvent> = emptyList(),
    val latestSeq: Long = 0L,
    val serverTimeMs: Long = 0L,
)

// ---------------------------------------------------------------------------
// 2. Structured Handoff Continuity Packet
// ---------------------------------------------------------------------------

@Serializable
data class HandoffToolSummary(
    val toolName: String,
    val status: String,
    val summary: String,
    val timestampMs: Long = 0L,
) {
    fun sanitized(): HandoffToolSummary = copy(
        toolName = toolName.trim().take(64).ifEmpty { "tool" },
        status = status.trim().lowercase().take(32).ifEmpty { "completed" },
        summary = summary.trim().take(200),
        timestampMs = timestampMs.coerceAtLeast(0L),
    )
}

@Serializable
data class HandoffArtifactRef(
    val id: String,
    val kind: String,
    val title: String,
    val relayId: String? = null,
    val mimeType: String? = null,
    val previewText: String? = null,
) {
    fun sanitized(): HandoffArtifactRef = copy(
        id = id.trim().take(128),
        kind = kind.trim().lowercase().take(32).ifEmpty { "file" },
        title = title.replace('\r', ' ').replace('\n', ' ').trim().take(160).ifEmpty { id.trim().take(128) },
        relayId = relayId?.trim()?.take(128)?.takeIf { it.isNotEmpty() },
        mimeType = mimeType?.trim()?.take(96)?.takeIf { it.isNotEmpty() },
        previewText = previewText?.trim()?.take(240)?.takeIf { it.isNotEmpty() },
    )
}

@Serializable
data class HandoffContinuityPacket(
    val mode: String = CrossDeviceContinuityContract.MODE_EXPLICIT_HANDOFF,
    val topicTitle: String? = null,
    val whatJustHappened: String = "",
    val toolSummaries: List<HandoffToolSummary> = emptyList(),
    val artifactRefs: List<HandoffArtifactRef> = emptyList(),
    val workingMemories: List<String> = emptyList(),
    val openLoops: List<String> = emptyList(),
    val memoryRev: Long? = null,
    val soulRev: Long? = null,
    val activeTaskStatus: String? = null,
    val activeTaskLabel: String? = null,
) {
    fun sanitized(): HandoffContinuityPacket = HandoffContinuityPacket(
        mode = CrossDeviceContinuityContract.normalizeMode(mode),
        topicTitle = topicTitle?.replace('\r', ' ')?.replace('\n', ' ')?.trim()
            ?.take(CrossDeviceContinuityContract.MAX_WIRE_TITLE_CHARS)
            ?.takeIf { it.isNotEmpty() },
        whatJustHappened = whatJustHappened.trim()
            .take(CrossDeviceContinuityContract.MAX_WHAT_JUST_HAPPENED_CHARS),
        toolSummaries = toolSummaries
            .take(CrossDeviceContinuityContract.MAX_TOOL_SUMMARIES)
            .filter { it.toolName.isNotBlank() || it.summary.isNotBlank() }
            .map { it.sanitized() },
        artifactRefs = artifactRefs
            .take(CrossDeviceContinuityContract.MAX_ARTIFACT_REFS)
            .filter { it.id.isNotBlank() || it.title.isNotBlank() }
            .map { ref -> ref.sanitized().let { if (it.id.isBlank()) it.copy(id = it.title.take(64)) else it } },
        workingMemories = workingMemories
            .map { it.trim().take(200) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(CrossDeviceContinuityContract.MAX_WORKING_MEMORIES),
        openLoops = openLoops
            .map { it.replace('\r', ' ').replace('\n', ' ').trim().take(200) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(CrossDeviceContinuityContract.MAX_OPEN_LOOPS),
        memoryRev = memoryRev?.takeIf { it >= 0L },
        soulRev = soulRev?.takeIf { it >= 0L },
        activeTaskStatus = CrossDeviceContinuityContract.normalizeTaskStatus(activeTaskStatus),
        activeTaskLabel = activeTaskLabel?.trim()?.take(120)?.takeIf { it.isNotEmpty() },
    )
}

// ---------------------------------------------------------------------------
// 3. Passive Active Session Checkpoint (`PUT /v2/devices/self/checkpoint`, `GET /v2/devices/checkpoints`)
// ---------------------------------------------------------------------------

@Serializable
data class DeviceSessionCheckpoint(
    val deviceId: String = "",
    val deviceName: String = "",
    val platform: String = CrossDeviceWave2Contract.PLATFORM_ANDROID,
    val conversationId: String? = null,
    val title: String? = null,
    val summary: String = "",
    val recentMessages: List<HandoffMessageSnippet> = emptyList(),
    val continuity: HandoffContinuityPacket? = null,
    val updatedAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
) {
    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs > 0L && nowMs >= expiresAtMs

    fun isFreshAt(
        nowMs: Long,
        freshWindowMs: Long = CrossDeviceContinuityContract.FRESH_CHECKPOINT_WINDOW_MS,
    ): Boolean = !isExpiredAt(nowMs) && updatedAtMs > 0L && (nowMs - updatedAtMs) in 0L..freshWindowMs

    fun sourceLabel(): String =
        deviceName.trim().takeIf { it.isNotEmpty() }
            ?: CrossDeviceWave2Contract.formatPlatformLabel(platform)

    fun sanitized(nowMs: Long = System.currentTimeMillis()): DeviceSessionCheckpoint {
        val resolvedUpdated = if (updatedAtMs > 0L) updatedAtMs else nowMs
        val resolvedExpires = if (expiresAtMs > resolvedUpdated) {
            expiresAtMs
        } else {
            resolvedUpdated + CrossDeviceContinuityContract.CHECKPOINT_TTL_MS
        }
        return copy(
            deviceId = deviceId.trim().take(128),
            deviceName = deviceName.trim().take(80),
            platform = platform.trim().lowercase().ifEmpty { CrossDeviceWave2Contract.PLATFORM_ANDROID },
            conversationId = conversationId?.trim()?.take(128)?.takeIf { it.isNotEmpty() },
            title = title?.trim()?.take(CrossDeviceContinuityContract.MAX_WIRE_TITLE_CHARS)?.takeIf { it.isNotEmpty() },
            summary = summary.trim().take(CrossDeviceContinuityContract.MAX_WIRE_SUMMARY_CHARS),
            recentMessages = recentMessages
                .mapNotNull { snippet ->
                    val text = snippet.text.trim().take(CrossDeviceContinuityContract.MAX_WIRE_MESSAGE_CHARS)
                    if (text.isEmpty()) null else HandoffMessageSnippet(
                        role = snippet.role.trim().lowercase().takeIf { it in setOf("assistant", "system") } ?: "user",
                        text = text,
                    )
                }
                .takeLast(CrossDeviceContinuityContract.MAX_CHECKPOINT_RECENT_MESSAGES),
            continuity = continuity?.copy(mode = CrossDeviceContinuityContract.MODE_PASSIVE_CHECKPOINT)?.sanitized(),
            updatedAtMs = resolvedUpdated,
            expiresAtMs = resolvedExpires,
        )
    }
}

@Serializable
internal data class DeviceSessionCheckpointPutRequest(
    val conversationId: String? = null,
    val title: String? = null,
    val summary: String = "",
    val recentMessages: List<HandoffMessageSnippet>? = null,
    val continuity: HandoffContinuityPacket? = null,
) {
    companion object {
        fun from(checkpoint: DeviceSessionCheckpoint): DeviceSessionCheckpointPutRequest {
            val clean = checkpoint.sanitized()
            return DeviceSessionCheckpointPutRequest(clean.conversationId, clean.title, clean.summary, clean.recentMessages, clean.continuity)
        }
    }
}

@Serializable
data class DeviceSessionCheckpointsResponse(
    val checkpoints: List<DeviceSessionCheckpoint> = emptyList(),
    val serverTimeMs: Long = 0L,
)

// ---------------------------------------------------------------------------
// 4. Proactive Whisper Event (from `proactive.whisper` device event)
// ---------------------------------------------------------------------------

data class ProactiveWhisperEvent(
    val id: String,
    val title: String,
    val body: String,
    val sourceLabel: String,
    val actionPrompt: String? = null,
    val createdAtMs: Long = 0L,
) {
    companion object {
        fun fromDeviceEvent(event: DeviceEvent): ProactiveWhisperEvent? {
            val payload = event.payload
            fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
                (payload?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            val title = str("title", "topic", "headline") ?: "Amber 有话想说"
            val body = str("body", "message", "markdownBody", "summary", "text", "whisper") ?: return null
            val actionPrompt = str("actionPrompt", "prompt", "suggestedReply")
            val id = event.entityId?.trim()?.takeIf { it.isNotEmpty() }
                ?: str("id", "signalId")
                ?: "whisper:${event.seq}:${event.createdAtMs}"
            val sourceLabel = str("sourceLabel") ?: event.sourceDeviceName.trim().takeIf { it.isNotEmpty() }
                ?: CrossDeviceWave2Contract.formatPlatformLabel(event.sourcePlatform)
            return ProactiveWhisperEvent(
                id = id,
                title = title.take(80),
                body = body.take(400),
                sourceLabel = sourceLabel,
                actionPrompt = actionPrompt?.take(300),
                createdAtMs = event.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
        }
    }
}
