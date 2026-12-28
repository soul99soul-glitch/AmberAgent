package app.amber.feature.macgateway

import app.amber.feature.voice.voiceClip
import app.amber.agent.data.db.entity.ProactiveCardEntity
import app.amber.ai.ui.DEFAULT_CLOUD_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_AGENT
import app.amber.ai.ui.PROACTIVE_MESSAGE_REACTION_WHITELIST
import app.amber.core.ai.tools.isAgentEmoji
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_USER
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReactionState
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessagePart
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Contract rules from `cloud-dialogue-api.md`:
 * - `requestId`: `[A-Za-z0-9._:-]`, length `1..128`
 * - `text` (for `messages` / `inputs`): non-blank, length `1..24000`
 */
object CloudDialogueContract {
    const val VERSION_HEADER = "X-Amber-Dialogue-Version"
    const val VERSION = "1"
    const val FEATURES_HEADER = "X-Amber-Dialogue-Features"
    const val FEATURE_REPLY_REF_V1 = "reply-ref-v1"
    const val FEATURE_REACTION_V1 = "reaction-v1"
    const val FEATURE_ATTACHMENTS_V1 = "attachments-v1"
    val CLIENT_SUPPORTED_FEATURES: Set<String> = setOf(
        FEATURE_REPLY_REF_V1,
        FEATURE_REACTION_V1,
        FEATURE_ATTACHMENTS_V1,
    )
    const val CLIENT_SUPPORTED_FEATURES_HEADER =
        "$FEATURE_REPLY_REF_V1,$FEATURE_REACTION_V1,$FEATURE_ATTACHMENTS_V1"
    const val CONVERSATION_HEADER = "X-Amber-Conversation-Id"
    private val REQUEST_ID_REGEX = Regex("^[A-Za-z0-9._:-]{1,128}$")
    const val MAX_TEXT_LENGTH = 24_000
    const val MAX_CONVERSATION_ID_LENGTH = 128

    fun parseSupportedFeaturesHeader(headerValue: String?): Set<String> {
        if (headerValue.isNullOrBlank()) return emptySet()
        return headerValue
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it in CLIENT_SUPPORTED_FEATURES }
            .toSet()
    }

    fun isValidRequestId(requestId: String): Boolean = REQUEST_ID_REGEX.matches(requestId)

    fun isValidText(text: String): Boolean = text.isNotBlank() && text.length <= MAX_TEXT_LENGTH

    fun normalizeConversationId(conversationId: String?): String? =
        conversationId?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_CONVERSATION_ID_LENGTH }

    fun requireValidRequestId(requestId: String) {
        if (!isValidRequestId(requestId)) {
            throw MacGatewayException.Server("invalid_request")
        }
    }

    fun requireValidText(text: String) {
        if (!isValidText(text)) {
            throw MacGatewayException.Server("invalid_request")
        }
    }
}

/**
 * Receipt returned by `POST /v2/dialogue/messages`, `POST /v2/work-items/{id}/inputs`,
 * `POST /v2/work-items/{id}/stop`, and `GET /v2/dialogue/receipts/{requestId}`.
 */
@Serializable
data class CloudDialogueReceipt(
    val eventId: String,
    val requestId: String,
    val topicId: String,
    val workItemIds: List<String> = emptyList(),
    /** `"received"`, `"consumed"`, or `"cancelled"`. */
    val state: String,
    val replayed: Boolean = false,
    val soulRevision: Long? = null,
    val memoryRev: Long = 0L,
    val conversationId: String? = null,
    val causedByInputId: String? = null,
    val causedByRequestId: String? = null,
    val parentRunId: String? = null,
    val executorKind: String? = null,
    val executorId: String? = null,
    val epoch: Long? = null,
    val observedSeq: Long? = null,
    val ledgerId: String? = null,
    val originLedgerId: String? = null,
    val replyTo: CloudDialogueReplyToDto? = null,
    val outcomeUnknown: Boolean = false,
    val schemaVersion: Int? = null,
)

const val PROACTIVE_MESSAGE_KIND = "proactive_message"
const val MESSAGE_REACTION_KIND = "message_reaction"

@Serializable
data class CloudDialogueReplyToDto(
    val conversationId: String = "",
    val originLedgerId: String = "",
    val eventId: String = "",
    val role: String = "user",
    val preview: String = "",
    val unavailable: Boolean = false,
) {
    fun toMessageReplyToOrNull(): MessageReplyTo? {
        val conv = conversationId.trim()
        val ledger = originLedgerId.trim()
        val evt = eventId.trim()
        if (conv.isEmpty() || ledger.isEmpty() || evt.isEmpty()) return null
        return MessageReplyTo(
            conversationId = conv,
            originLedgerId = ledger,
            eventId = evt,
            role = role.trim().ifEmpty { "user" },
            preview = if (unavailable) "" else preview,
            unavailable = unavailable,
        )
    }
}

@Serializable
data class CloudDialogueReactionPayload(
    val target: MessageOriginRef? = null,
    val targetConversationId: String? = null,
    val targetOriginLedgerId: String? = null,
    val targetEventId: String? = null,
    val actor: String? = null,
    val emoji: String? = "",
    val updatedAtMs: Long? = null,
)

@Serializable
data class CloudDialogueReactionResult(
    val target: MessageOriginRef? = null,
    val conversationId: String? = null,
    val originLedgerId: String? = null,
    val eventId: String? = null,
    val actor: String = MESSAGE_REACTION_ACTOR_USER,
    val emoji: String?,
    val seq: Long,
    val updatedAtMs: Long = 0L,
    val replayed: Boolean = false,
    val unchanged: Boolean = false,
    val reactionEventId: String? = null,
)

@Serializable
data class FoldedReactionEntry(
    val target: MessageOriginRef,
    val actor: String,
    val emoji: String? = null,
    val seq: Long = 0L,
    val updatedAtMs: Long = 0L,
    val sourceLedgerId: String = "",
)

sealed interface CloudDialogueReactionOutcome {
    data class Applied(
        val target: MessageOriginRef,
        val emoji: String?,
        val seq: Long,
        val replayed: Boolean = false,
        val unchanged: Boolean = false,
    ) : CloudDialogueReactionOutcome

    data class ConflictConverged(
        val target: MessageOriginRef,
        val currentEmoji: String?,
        val currentSeq: Long,
    ) : CloudDialogueReactionOutcome
}

/**
 * Structured metadata attached to `proactive_message` dialogue events (frozen contract §3.5 / §4.2).
 * Only [signalId], [topicKey], [category], and [title] are required; all other fields have defaults.
 */
@Serializable
data class ProactiveEventMeta(
    val signalId: String,
    val topicKey: String,
    val category: String,
    val title: String,
    val urgency: String = "normal",
    val silent: Boolean = false,
    val sourceLabel: String = "",
    val actions: List<String> = listOf("act", "snooze", "mute"),
    val checkPrompt: String? = null,
    val wakeupId: String? = null,
    val originSignalId: String? = null,
    val expiresAtMs: Long? = null,
    val localVoice: UIMessagePart.Audio? = null,
    val hideVoiceBody: Boolean = false,
    val ownerConversationId: String? = null,
    val anchorMessageId: String? = null,
    val sourceKind: String? = null,
)

/**
 * Tolerates malformed or partially missing `proactive` JSON objects so a single bad proactive card
 * never fails decoding of the entire `/v2/dialogue/events` page.
 */
object LenientProactiveEventMetaSerializer : KSerializer<ProactiveEventMeta?> {
    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun serialize(encoder: Encoder, value: ProactiveEventMeta?) {
        if (encoder is JsonEncoder) {
            if (value == null) {
                encoder.encodeJsonElement(JsonNull)
            } else {
                encoder.encodeJsonElement(
                    encoder.json.encodeToJsonElement(ProactiveEventMeta.serializer(), value),
                )
            }
        } else if (value == null) {
            encoder.encodeString("")
        } else {
            ProactiveEventMeta.serializer().serialize(encoder, value)
        }
    }

    override fun deserialize(decoder: Decoder): ProactiveEventMeta? {
        if (decoder !is JsonDecoder) {
            return runCatching { ProactiveEventMeta.serializer().deserialize(decoder) }.getOrNull()
        }
        val element = decoder.decodeJsonElement()
        if (element is JsonNull || element !is JsonObject) return null
        return runCatching {
            decoder.json.decodeFromJsonElement(ProactiveEventMeta.serializer(), element)
                .copy(localVoice = null, hideVoiceBody = false)
        }.getOrNull()
    }
}

/**
 * Incremental timeline item returned by `GET /v2/dialogue/events?after={seq}&limit={limit}`.
 *
 * Unknown `kind` values are safely skipped while advancing the monotonic cursor so future
 * Contract v1 extensions never stall polling.
 */
@Serializable
data class CloudDialogueEvent(
    val seq: Long = 0L,
    val id: String,
    val kind: String,
    val role: String = "system",
    val text: String = "",
    val topicId: String = "",
    val workItemId: String? = null,
    val outcome: String? = null,
    val conversationId: String? = null,
    val causedByInputId: String? = null,
    val causedByRequestId: String? = null,
    val parentRunId: String? = null,
    val executorKind: String? = null,
    val executorId: String? = null,
    val epoch: Long? = null,
    val observedSeq: Long? = null,
    val ledgerId: String? = null,
    val originLedgerId: String? = null,
    val outcomeUnknown: Boolean = false,
    val schemaVersion: Int? = null,
    val riskLevel: String? = null,
    val targetDevice: String? = null,
    val targetSummary: String? = null,
    val diffPreview: String? = null,
    val requiresLocalApproval: Boolean? = null,
    val sourceRefs: List<String>? = null,
    val sourcePaths: List<String>? = null,
    @Serializable(with = LenientProactiveEventMetaSerializer::class)
    val proactive: ProactiveEventMeta? = null,
    val omitOriginSuffix: Boolean = false,
    val sourceKind: String? = null,
    val localDeviceId: String? = null,
    val localConversationId: String? = null,
    val localAnchorMessageId: String? = null,
    val replyTo: CloudDialogueReplyToDto? = null,
    val privateAudienceOnly: Boolean = false,
    val reaction: CloudDialogueReactionPayload? = null,
    val target: MessageOriginRef? = null,
    val targetConversationId: String? = null,
    val targetOriginLedgerId: String? = null,
    val targetEventId: String? = null,
    val actor: String? = null,
    val emoji: String? = "",
    val createdAtMs: Long? = null,
    val updatedAtMs: Long? = null,
    val attachments: List<DialogueAttachmentWire>? = null,
    val taskId: String? = null,
    val deliveryId: String? = null,
    val eventId: String? = null,
    val realm: String? = null,
    val owner: String? = null,
    val origin: CollabOrigin? = null,
    val executor: String? = null,
    val scope: String? = null,
    val messageKind: String? = null,
    val state: String? = null,
    val aliases: CollabAliases? = null,
    val revision: Long? = null,
    val resultVersion: Int? = null,
    val claimEpoch: Long? = null,
    val deliveryMode: String? = null,
    val requiredVersion: Int? = null,
    val voiceMessage: CloudVoiceMessage? = null,
) {
    internal fun resolvedLedgerId(default: String = DEFAULT_CLOUD_ORIGIN_LEDGER_ID): String =
        originLedgerId?.trim()?.takeIf { it.isNotEmpty() }
            ?: ledgerId?.trim()?.takeIf { it.isNotEmpty() }
            ?: default
}

@Serializable
data class CloudDialogueEventsPage(
    val items: List<CloudDialogueEvent> = emptyList(),
    val nextCursor: Long = 0L,
    /** Optional top-level monotonic revision for cross-platform Agent Soul (`C-SOUL-V1`). */
    val soulRevision: Long? = null,
    /** Optional top-level monotonic revision hint for cross-platform Memory Sync (`C-MEM-V1`). */
    val memoryRev: Long = 0L,
    val schemaVersion: Int? = null,
)

@Serializable
enum class CloudSubmissionKind {
    MESSAGE,
    FOLLOWUP,
    STOP,
}

/**
 * Distinct disposition states for submitted cloud inputs (`received`, `consumed`, `cancelled`).
 * Followups only become `CONSUMED` after the Worker's model request consumes them; if the task is
 * stopped first, unconsumed followups become `CANCELLED` and must never be shown as executed.
 */
@Serializable
enum class CloudInputDisposition(val wireValue: String) {
    RECEIVED("received"),
    CONSUMED("consumed"),
    CANCELLED("cancelled"),
    ;

    companion object {
        fun fromWire(value: String): CloudInputDisposition = when (value.trim().lowercase()) {
            "consumed" -> CONSUMED
            "cancelled" -> CANCELLED
            else -> RECEIVED
        }
    }
}

@Serializable
data class CloudDialogueSubmission(
    val requestId: String,
    val eventId: String? = null,
    val topicId: String? = null,
    val conversationId: String,
    val kind: CloudSubmissionKind,
    val text: String,
    val targetWorkItemId: String? = null,
    val workItemIds: List<String> = emptyList(),
    val state: CloudInputDisposition = CloudInputDisposition.RECEIVED,
    val replayed: Boolean = false,
    val localEchoed: Boolean = false,
    val receiptSyncedAfterConsumed: Boolean = false,
    val stopTooLate: Boolean = false,
    val statusNote: String? = null,
    val outcomeUnknown: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val error: String? = null,
    val localMessageId: String? = null,
    val originRef: MessageOriginRef? = null,
    val replyTo: MessageReplyTo? = null,
    val finalReplyRef: MessageOriginRef? = null,
    val voiceCallId: String? = null,
    val hasAttachments: Boolean = false,
    val backgroundContinuation: Boolean = false,
)

/**
 * Per-task session state for a background cloud workItem.
 *
 * `progressText` is updated in-place by `process_event` and `input_consumed` so UI renders a
 * single dynamic status line per task rather than accumulating per-tool cards.
 */
@Serializable
data class CloudTaskSession(
    val workItemId: String,
    val topicId: String,
    val conversationId: String,
    val title: String,
    val progressText: String? = null,
    val processEventCount: Int = 0,
    val active: Boolean = true,
    /** `"completed"`, `"blocked"`, `"failed"`, or `"cancelled"` when `active == false`. */
    val outcome: String? = null,
    val resultText: String? = null,
    val outcomeUnknown: Boolean = false,
    val outcomeUnknownAbandoned: Boolean = false,
    val retryRequestId: String? = null,
    val stopTooLateNotice: String? = null,
    val sourceRefs: List<String> = emptyList(),
    val sourcePaths: List<String> = emptyList(),
    val parentRunId: String? = null,
    val executorKind: String? = null,
    val executorId: String? = null,
    val epoch: Long? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

@Serializable
data class CloudDialoguePersistedState(
    val gatewayId: String = "",
    val deviceId: String = "",
    val cursor: Long = 0L,
    val seenEventIds: List<String> = emptyList(),
    val localEchoedEventIds: List<String> = emptyList(),
    val topicToConversation: Map<String, String> = emptyMap(),
    val tasks: List<CloudTaskSession> = emptyList(),
    val submissions: List<CloudDialogueSubmission> = emptyList(),
    val displayAnchorByMessageId: Map<String, MessageOriginRef> = emptyMap(),
    val foldedReactions: List<FoldedReactionEntry> = emptyList(),
    val privateCursors: Map<String, Long> = emptyMap(),
    val reactionCursors: Map<String, Long> = emptyMap(),
    val negotiatedFeatures: List<String>? = null,
    @kotlinx.serialization.Transient val connectionGeneration: Long? = null,
)

data class CloudDialogueUiState(
    val enabled: Boolean = false,
    val activeConversationId: String? = null,
    val cursor: Long = 0L,
    val selectedFollowupWorkItemId: String? = null,
    val tasks: List<CloudTaskSession> = emptyList(),
    val submissions: List<CloudDialogueSubmission> = emptyList(),
    val lastError: String? = null,
    val negotiatedFeatures: Set<String>? = null,
    val recentlyAnimatedReactionKeys: Set<String> = emptySet(),
) {
    val supportsReplyRef: Boolean
        get() = negotiatedFeatures?.contains(CloudDialogueContract.FEATURE_REPLY_REF_V1) == true

    val supportsReaction: Boolean
        get() = negotiatedFeatures?.contains(CloudDialogueContract.FEATURE_REACTION_V1) == true

    val supportsAttachments: Boolean
        get() = negotiatedFeatures?.contains(CloudDialogueContract.FEATURE_ATTACHMENTS_V1) == true
    fun tasksForConversation(conversationId: String): List<CloudTaskSession> =
        tasks.filter { it.conversationId == conversationId }

    fun activeTasksForConversation(conversationId: String): List<CloudTaskSession> =
        tasks.filter { it.conversationId == conversationId && it.active }

    internal fun hasPendingSubmissions(): Boolean =
        submissions.any { sub ->
            (sub.state == CloudInputDisposition.RECEIVED && (sub.backgroundContinuation || sub.eventId != null || sub.error == null)) ||
                (sub.eventId != null && sub.kind == CloudSubmissionKind.MESSAGE && !sub.receiptSyncedAfterConsumed)
        }

    fun submissionsForConversation(conversationId: String): List<CloudDialogueSubmission> =
        submissions.filter { it.conversationId == conversationId }

    fun outcomeUnknownTasksForConversation(conversationId: String): List<CloudTaskSession> =
        tasks.filter { it.conversationId == conversationId && it.outcomeUnknown && !it.outcomeUnknownAbandoned }

    fun resolvedFollowupTarget(conversationId: String): CloudTaskSession? {
        val targetId = selectedFollowupWorkItemId ?: return null
        return activeTasksForConversation(conversationId).firstOrNull { it.workItemId == targetId }
    }
}

/**
 * Coordinates Cloud Dialogue v1 requests (`messages`, `inputs`, `stop`, `receipts`, `events`),
 * monotonic `seq` cursor persistence, stable `event.id` deduplication, in-place `process_event`
 * single-line progress updates, and routing of `assistant_reply` / `task_result` to the timeline.
 */
class CloudDialogueCoordinator(
    private val clientProvider: suspend () -> MacGatewayClient?,
    private val timelineSink: CloudDialogueTimelineSink,
    private val persistState: suspend (CloudDialoguePersistedState) -> Unit,
    private val onUnauthorized: suspend (MacGatewayClient) -> Unit = {},
    private val onDialogueSupport: suspend (MacGatewayClient, Boolean) -> Unit = { _, _ -> },
    private val onDialogueFeatures: suspend (MacGatewayClient, Set<String>) -> Unit = { _, _ -> },
    private val onStateChanged: (CloudDialogueUiState) -> Unit = {},
    private val onSoulRevision: suspend (Long, MacGatewayClient) -> Unit = { _, _ -> },
    private val onMemoryRev: suspend (Long, MacGatewayClient) -> Unit = { _, _ -> },
    private val onStoryline: () -> Unit = {},
    private val defaultOriginLedgerId: String = DEFAULT_CLOUD_ORIGIN_LEDGER_ID,
    private val persistScope: CoroutineScope? = null,
    private val persistCoalesceWindowMs: Long = DEFAULT_PERSIST_COALESCE_WINDOW_MS,
    private val maxSettledTasks: Int = DEFAULT_MAX_SETTLED_TASKS,
    private val maxSettledSubmissions: Int = DEFAULT_MAX_SETTLED_SUBMISSIONS,
    private val maxTopicMappings: Int = DEFAULT_MAX_TOPIC_MAPPINGS,
    private val onProactiveCard: (suspend (ProactiveCardEntity) -> Unit)? = null,
    private val connectionGenerationProvider: (() -> Long)? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onDiagnostic: (String) -> Unit = { message ->
        runCatching { android.util.Log.w("CloudDialogue", message) }
    },
    private val voiceMessages: app.amber.feature.voice.VoiceMessageService? = null,
    private val loadAttachments: suspend (MacGatewayClient, String, String?, List<DialogueAttachmentWire>) -> List<UIMessagePart> =
        { _, _, _, _ -> emptyList() },
) {
    private data class PendingPersist(
        val sessionEpoch: Long,
        val revision: Long,
        val state: CloudDialoguePersistedState,
    )

    private data class PollGeneration(
        val sessionEpoch: Long,
        val externalGeneration: Long?,
        val gatewayId: String,
        val deviceId: String,
    )

    private sealed interface ApplyEventOutcome {
        data object Applied : ApplyEventOutcome
        data object AppliedProactive : ApplyEventOutcome
        data object SkippedMalformedProactive : ApplyEventOutcome
        data object StaleGeneration : ApplyEventOutcome
        data class ProactivePersistFailed(val error: Throwable) : ApplyEventOutcome
    }

    private data class PollPageResult(
        val pendingPersist: PendingPersist?,
        val immediatePersist: Boolean,
        val staleGeneration: Boolean,
        val proactivePersistFailure: Throwable?,
    )

    private val mutex = Mutex()
    private var richTimelineSink: RichCloudDialogueTimelineSink? = null
    private val persistWriteMutex = Mutex()
    private val coalesceLock = Any()
    private val sessionEpoch = AtomicLong(0L)
    private val latestPendingPersist = AtomicReference<PendingPersist?>(null)
    private var persistRevision: Long = 0L
    private var lastPersistedRevision: Long = 0L
    private var coalesceTimerPending: Boolean = false
    private var coalesceJob: Job? = null
    private val fallbackPersistScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
    private val effectivePersistScope: CoroutineScope
        get() = persistScope ?: fallbackPersistScope

    private var enabled: Boolean = false
    private var gatewayId: String = ""
    private var deviceId: String = ""
    private var activeConversationId: String? = null
    private var selectedFollowupWorkItemId: String? = null
    private var cursor: Long = 0L
    private val seenEventIds = LinkedHashSet<String>()
    private val localEchoedEventIds = LinkedHashSet<String>()
    private val topicToConversation = LinkedHashMap<String, String>()
    private val tasksById = LinkedHashMap<String, CloudTaskSession>()
    private val continuationPosts = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<PollGeneration, String>>()
    private val submissionsByRequestId = LinkedHashMap<String, CloudDialogueSubmission>()
    private val displayAnchorByMessageId = LinkedHashMap<String, MessageOriginRef>()
    private val foldedReactions = LinkedHashMap<String, FoldedReactionEntry>()
    private val privateCursors = mutableMapOf<String, Long>()
    private val reactionCursors = mutableMapOf<String, Long>()
    private var negotiatedFeatures: Set<String>? = null
    private val recentlyAnimatedReactionKeys = LinkedHashSet<String>()
    private var globalFeedCaughtUp = false
    private var lastError: String? = null
    private var lastMonotonicTimestampMs: Long = 0L

    private var restoredGeneration: Long? = null

    private fun capturePollGenerationLocked(): PollGeneration =
        PollGeneration(
            sessionEpoch = sessionEpoch.get(),
            externalGeneration = restoredGeneration,
            gatewayId = gatewayId,
            deviceId = deviceId,
        )

    private fun isGenerationCurrentFast(captured: PollGeneration): Boolean =
        sessionEpoch.get() == captured.sessionEpoch &&
            connectionGenerationProvider?.invoke() == captured.externalGeneration

    private fun isGenerationCurrentLocked(captured: PollGeneration): Boolean =
        isGenerationCurrentFast(captured) &&
            gatewayId == captured.gatewayId &&
            deviceId == captured.deviceId

    private fun captureSendGenerationLocked(expected: Long?): PollGeneration {
        val current = capturePollGenerationLocked()
        if (expected != null && current.externalGeneration != expected) throw MacGatewayException.Server("gateway_pairing_changed")
        return current
    }

    private fun requireCurrentSession(generation: PollGeneration) {
        if (!isGenerationCurrentFast(generation)) throw MacGatewayException.Server("gateway_pairing_changed")
    }

    private fun nextMonotonicTimestampLocked(): Long {
        val next = maxOf(nowMs(), lastMonotonicTimestampMs + 1L)
        lastMonotonicTimestampMs = next
        return next
    }

    suspend fun restore(
        enabled: Boolean,
        connection: MacGatewayConnection?,
        persisted: CloudDialoguePersistedState?,
        publishPairing: () -> Unit = {},
    ) = mutex.withLock {
        // Finish applying the old session's Room/timeline writes before publishing the new pairing.
        publishPairing()
        sessionEpoch.incrementAndGet()
        restoredGeneration = connectionGenerationProvider?.invoke()
        activeConversationId = null
        globalFeedCaughtUp = false
        latestPendingPersist.set(null)
        cancelCoalescedPersist()
        this.enabled = enabled
        richTimelineSink = connection?.let { (timelineSink as? RichCloudDialogueTimelineSink)?.scopedToGateway(it.gatewayId) }
        if (connection == null) {
            clearSessionLocked()
            publishLocked()
            return@withLock
        }
        this.gatewayId = connection.gatewayId
        this.deviceId = connection.deviceId
        if (persisted != null &&
            persisted.gatewayId == connection.gatewayId &&
            persisted.deviceId == connection.deviceId
        ) {
            cursor = persisted.cursor.coerceAtLeast(0L)
            seenEventIds.clear()
            seenEventIds.addAll(persisted.seenEventIds)
            localEchoedEventIds.clear()
            localEchoedEventIds.addAll(persisted.localEchoedEventIds)
            topicToConversation.clear()
            topicToConversation.putAll(persisted.topicToConversation)
            tasksById.clear()
            persisted.tasks.forEach { tasksById[it.workItemId] = it }
            submissionsByRequestId.clear()
            persisted.submissions.forEach { submissionsByRequestId[it.requestId] = it }
            displayAnchorByMessageId.clear()
            displayAnchorByMessageId.putAll(persisted.displayAnchorByMessageId)
            privateCursors.clear()
            privateCursors.putAll(persisted.privateCursors)
            reactionCursors.clear()
            reactionCursors.putAll(persisted.reactionCursors)
            foldedReactions.clear()
            persisted.foldedReactions.forEach { entry ->
                foldedReactions[foldedReactionKey(entry.target, entry.actor)] = entry
            }
            negotiatedFeatures = null
            recentlyAnimatedReactionKeys.clear()
        } else {
            clearSessionLocked()
            this.gatewayId = connection.gatewayId
            this.deviceId = connection.deviceId
        }
        publishLocked()
    }

    suspend fun setEnabled(value: Boolean) = mutex.withLock {
        enabled = value
        if (!value) {
            selectedFollowupWorkItemId = null
        }
        publishLocked()
    }

    suspend fun bindActiveConversation(conversationId: String) = mutex.withLock {
        activeConversationId = conversationId
        val selected = selectedFollowupWorkItemId
        if (selected != null && tasksById[selected]?.let { it.conversationId == conversationId && it.active } != true) {
            selectedFollowupWorkItemId = null
        }
        publishLocked()
    }

    suspend fun selectFollowupTarget(workItemId: String?, expectedConnectionGeneration: Long? = null) = mutex.withLock {
        if (expectedConnectionGeneration != null && restoredGeneration != expectedConnectionGeneration) return@withLock
        selectedFollowupWorkItemId = workItemId?.takeIf { id ->
            tasksById[id]?.active == true
        }
        publishLocked()
    }

    private suspend fun requireFeature(client: MacGatewayClient, feature: String, generation: PollGeneration) {
        if (client.negotiatedDialogueFeatures == null) {
            client.events(after = 0L, limit = 1)
        }
        requireCurrentSession(generation)
        val features = client.negotiatedDialogueFeatures.orEmpty()
        recordClientFeatures(client, features, generation)
        if (feature !in features) throw MacGatewayException.Server("dialogue_feature_unavailable")
    }

    suspend fun sendMessage(
        conversationId: String,
        text: String,
        requestId: String,
        expectedConnectionGeneration: Long? = null,
        replyTo: MessageReplyTo? = null,
        voiceDelegationItemId: String? = null,
        voiceCallId: String? = null,
        attachments: List<DialogueAttachmentWire> = emptyList(),
        localParts: List<UIMessagePart>? = null,
        continuationAllowed: (() -> Boolean)? = null,
        bindActiveConversation: Boolean = true,
        onLocalEcho: () -> Unit = {},
    ): CloudDialogueSubmission {
        if (replyTo != null) {
            val ref = replyTo.toOriginRef()
            require(ref.isValid() && !ref.isLocalLedger() && ref.conversationId == conversationId) {
                "replyTo must reference a canonical cloud message in the same conversation"
            }
        }
        val generation = mutex.withLock { captureSendGenerationLocked(expectedConnectionGeneration) }
        val client = clientProvider() ?: throw MacGatewayException.Unreachable()
        if (replyTo != null) requireFeature(client, CloudDialogueContract.FEATURE_REPLY_REF_V1, generation)
        if (attachments.isNotEmpty()) {
            try {
                client.requireDialogueAttachments(conversationId)
            } catch (auth: MacGatewayException.Unauthorized) {
                if (isGenerationCurrentFast(generation)) onUnauthorized(client)
                throw auth
            }
        }
        val now = System.currentTimeMillis()
        val (initialSubmission, initialPending) = mutex.withLock {
            requireCurrentSession(generation)
            val existing = submissionsByRequestId[requestId]
            if (continuationAllowed != null) {
                require(requestId.startsWith(CONTINUATION_PREFIX) && continuationAllowed())
                if (existing != null) {
                    require(existing.backgroundContinuation && existing.conversationId == conversationId && existing.text == text)
                    return existing
                }
            } else {
                require(existing?.backgroundContinuation != true)
                if (bindActiveConversation) activeConversationId = conversationId
            }
            val echoed = existing?.localEchoed == true || continuationAllowed != null
            val effectiveReplyTo = replyTo ?: existing?.replyTo
            if (effectiveReplyTo != null && (effectiveReplyTo.targetGatewayId != generation.gatewayId || effectiveReplyTo.unavailable)) {
                throw MacGatewayException.Server("reply_target_unavailable")
            }
            val sub = (existing ?: CloudDialogueSubmission(
                requestId = requestId,
                conversationId = conversationId,
                kind = CloudSubmissionKind.MESSAGE,
                backgroundContinuation = continuationAllowed != null,
                voiceCallId = voiceCallId,
                text = text,
                state = CloudInputDisposition.RECEIVED,
                createdAtMs = now,
                replyTo = effectiveReplyTo,
                hasAttachments = attachments.isNotEmpty(),
            )).copy(
                localEchoed = true,
                updatedAtMs = now,
                error = null,
                replyTo = effectiveReplyTo,
            )
            val localMsgId = if (!echoed) {
                richTimelineSink?.appendLocalUserMessageWithParts(
                    conversationId = conversationId,
                    text = text,
                    eventId = sub.eventId,
                    requestId = requestId,
                    voiceDelegationItemId = voiceDelegationItemId,
                    voiceCallId = sub.voiceCallId,
                    replyTo = effectiveReplyTo,
                    parts = localParts,
                ) ?: run {
                    timelineSink.appendLocalUserMessage(conversationId, text, sub.eventId, requestId)
                    requestId
                }
            } else {
                sub.localMessageId ?: requestId
            }
            val subWithLocalId = sub.copy(localMessageId = localMsgId)
            submissionsByRequestId[requestId] = subWithLocalId
            val pending = capturePersistLocked()
            publishLocked()
            subWithLocalId to pending
        }
        onLocalEcho()
        try {
            commitPersist(initialPending, immediate = true)
        } catch (failure: Exception) {
            if (continuationAllowed != null) mutex.withLock {
                if (isGenerationCurrentLocked(generation) && submissionsByRequestId[requestId] === initialSubmission) {
                    submissionsByRequestId.remove(requestId)
                    capturePersistLocked()
                    publishLocked()
                }
            }
            throw failure
        }

        var dispatchStarted = false
        return try {
            requireCurrentSession(generation)
            if (continuationAllowed != null && !continuationAllowed()) throw MacGatewayException.Forbidden("continuation_expired")
            if (initialSubmission.replyTo != null) requireFeature(client, CloudDialogueContract.FEATURE_REPLY_REF_V1, generation)
            if (continuationAllowed != null) continuationPosts.add(generation to requestId)
            dispatchStarted = true
            val receipt = client.messages(
                requestId = initialSubmission.requestId,
                text = initialSubmission.text,
                conversationId = conversationId,
                replyTo = initialSubmission.replyTo?.toOriginRef(),
                attachments = attachments,
            )
            client.negotiatedDialogueFeatures?.let { features ->
                recordClientFeatures(client, features, generation)
            }
            acceptMessageReceipt(initialSubmission, receipt, generation)
        } catch (error: Throwable) {
            if (continuationAllowed != null && dispatchStarted && error is Exception &&
                error !is CancellationException && !error.isDefiniteContinuationRejection()
            ) {
                // The staged key survives a lost response, even if writing the diagnostic fails.
                try {
                    handleRequestFailure(requestId, error, client, generation)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    onDiagnostic("Continuation receipt still pending")
                }
                return initialSubmission.copy(outcomeUnknown = true)
            }
            handleRequestFailure(requestId, error, client, generation)
            throw error
        } finally {
            if (continuationAllowed != null && dispatchStarted) continuationPosts.remove(generation to requestId)
        }
    }

    suspend fun sendFollowup(
        conversationId: String,
        workItemId: String,
        text: String,
        requestId: String,
        expectedConnectionGeneration: Long? = null,
        replyTo: MessageReplyTo? = null,
        voiceCallId: String? = null,
        attachments: List<DialogueAttachmentWire> = emptyList(),
        localParts: List<UIMessagePart>? = null,
        onLocalEcho: () -> Unit = {},
    ): CloudDialogueSubmission {
        if (replyTo != null) {
            val ref = replyTo.toOriginRef()
            require(ref.isValid() && !ref.isLocalLedger()) {
                "replyTo must reference a canonical cloud message"
            }
        }
        val generation = mutex.withLock { captureSendGenerationLocked(expectedConnectionGeneration) }
        val client = clientProvider() ?: throw MacGatewayException.Unreachable()
        if (replyTo != null) requireFeature(client, CloudDialogueContract.FEATURE_REPLY_REF_V1, generation)
        if (attachments.isNotEmpty()) {
            try {
                client.requireDialogueAttachments(conversationId)
            } catch (auth: MacGatewayException.Unauthorized) {
                if (isGenerationCurrentFast(generation)) onUnauthorized(client)
                throw auth
            }
        }
        val now = System.currentTimeMillis()
        val (initialSubmission, initialPending) = mutex.withLock {
            requireCurrentSession(generation)
            activeConversationId = conversationId
            val existing = submissionsByRequestId[requestId]
            val echoed = existing?.localEchoed == true
            val task = tasksById[workItemId]
            val targetConv = task?.conversationId ?: conversationId
            if (expectedConnectionGeneration != null && targetConv != conversationId) throw MacGatewayException.Conflict("task_conversation_changed")
            val effectiveReplyTo = replyTo ?: existing?.replyTo
            if (effectiveReplyTo != null && (effectiveReplyTo.targetGatewayId != generation.gatewayId || effectiveReplyTo.unavailable)) {
                throw MacGatewayException.Server("reply_target_unavailable")
            }
            if (effectiveReplyTo != null) {
                require(effectiveReplyTo.conversationId == targetConv) {
                    "replyTo must belong to target conversation"
                }
            }
            val sub = (existing ?: CloudDialogueSubmission(
                requestId = requestId,
                topicId = task?.topicId,
                conversationId = targetConv,
                kind = CloudSubmissionKind.FOLLOWUP,
                voiceCallId = voiceCallId,
                text = text,
                targetWorkItemId = workItemId,
                workItemIds = listOf(workItemId),
                state = CloudInputDisposition.RECEIVED,
                createdAtMs = now,
                replyTo = effectiveReplyTo,
                hasAttachments = attachments.isNotEmpty(),
            )).copy(
                localEchoed = true,
                updatedAtMs = now,
                error = null,
                replyTo = effectiveReplyTo,
            )
            val localMsgId = if (!echoed) {
                richTimelineSink?.appendLocalUserMessageWithParts(
                    conversationId = targetConv,
                    text = text,
                    eventId = sub.eventId,
                    requestId = requestId,
                    replyTo = effectiveReplyTo,
                    voiceCallId = sub.voiceCallId,
                    parts = localParts,
                ) ?: run {
                    timelineSink.appendLocalUserMessage(targetConv, text, sub.eventId, requestId)
                    requestId
                }
            } else {
                sub.localMessageId ?: requestId
            }
            val subWithLocalId = sub.copy(localMessageId = localMsgId)
            submissionsByRequestId[requestId] = subWithLocalId
            if (selectedFollowupWorkItemId == workItemId) {
                selectedFollowupWorkItemId = null
            }
            val pending = capturePersistLocked()
            publishLocked()
            subWithLocalId to pending
        }
        onLocalEcho()
        commitPersist(initialPending, immediate = true)

        return try {
            requireCurrentSession(generation)
            if (initialSubmission.replyTo != null) requireFeature(client, CloudDialogueContract.FEATURE_REPLY_REF_V1, generation)
            val receipt = client.inputs(
                workItemId = workItemId,
                requestId = initialSubmission.requestId,
                text = initialSubmission.text,
                conversationId = initialSubmission.conversationId,
                replyTo = initialSubmission.replyTo?.toOriginRef(),
                attachments = attachments,
            )
            client.negotiatedDialogueFeatures?.let { features ->
                recordClientFeatures(client, features, generation)
            }
            acceptMessageReceipt(initialSubmission, receipt, generation)
        } catch (error: Throwable) {
            handleRequestFailure(requestId, error, client, generation)
            throw error
        }
    }

    private suspend fun acceptMessageReceipt(
        submitted: CloudDialogueSubmission,
        receipt: CloudDialogueReceipt,
        generation: PollGeneration,
    ): CloudDialogueSubmission {
        val (updated, pending) = mutex.withLock {
            requireCurrentSession(generation)
            val current = submissionsByRequestId[submitted.requestId] ?: submitted
            if (receipt.requestId != current.requestId || receipt.eventId.isBlank() ||
                (receipt.conversationId != null && receipt.conversationId != current.conversationId) ||
                (current.eventId != null && current.eventId != receipt.eventId)
            ) throw MacGatewayException.InvalidResponse()
            val ref = MessageOriginRef(current.conversationId, resolvedReceiptLedgerId(receipt), receipt.eventId)
            val reply = receipt.replyTo?.toMessageReplyToOrNull()
                ?.takeIf { it.conversationId == ref.conversationId && !it.toOriginRef().isLocalLedger() }
                ?.copy(targetGatewayId = gatewayId) ?: current.replyTo
            val localId = current.localMessageId ?: current.requestId
            if (!current.backgroundContinuation) {
                richTimelineSink?.bindMessageOrigin(current.conversationId, localId, ref, reply, foldedReactionMapForTargetLocked(ref))
                displayAnchorByMessageId[localId] = ref
            }
            localEchoedEventIds.add(eventKey(ref.originLedgerId, receipt.eventId))
            topicToConversation[receipt.topicId] = ref.conversationId
            val next = current.withReceipt(receipt).copy(localMessageId = localId, originRef = ref, replyTo = reply)
            submissionsByRequestId[current.requestId] = next
            registerWorkItemsLocked(
                workItemIds = next.workItemIds,
                topicId = receipt.topicId,
                conversationId = ref.conversationId,
                titleHint = current.targetWorkItemId?.let { tasksById[it]?.title } ?: current.text,
                parentRunId = receipt.parentRunId,
                executorKind = receipt.executorKind,
                executorId = receipt.executorId,
                epoch = receipt.epoch,
                outcomeUnknown = receipt.outcomeUnknown,
            )
            lastError = null
            val snapshot = capturePersistLocked()
            publishLocked()
            next to snapshot
        }
        commitPersist(pending, immediate = true)
        return updated
    }

    /**
     * Sets or withdraws the authenticated user's reaction on a canonical cloud target via
     * `PUT /v2/dialogue/messages/{eventId}/reaction`. Handles replay, unchanged no-op, and 409
     * Conflict convergence to the server's authoritative state.
     */
    suspend fun setReaction(
        target: MessageOriginRef,
        emoji: String?,
        requestId: String,
        expectedConnectionGeneration: Long? = null,
    ): CloudDialogueReactionOutcome {
        require(target.isValid() && !target.isLocalLedger()) { "invalid cloud reaction target" }
        val (generation, baseSeq) = mutex.withLock {
            val gen = captureSendGenerationLocked(expectedConnectionGeneration)
            val existing = foldedReactions[foldedReactionKey(target, MESSAGE_REACTION_ACTOR_USER)]
            gen to (existing?.seq ?: 0L)
        }
        val client = clientProvider() ?: throw MacGatewayException.Unreachable()
        requireCurrentSession(generation)
        requireFeature(client, CloudDialogueContract.FEATURE_REACTION_V1, generation)
        var conflict = false
        val result = try {
            client.putReaction(target, requestId, baseSeq, emoji)
        } catch (error: MacGatewayException.Conflict) {
            conflict = true
            client.decodeReactionConflictCurrent(error) ?: throw error
        } catch (error: MacGatewayException.Unauthorized) {
            if (isGenerationCurrentFast(generation)) onUnauthorized(client)
            throw error
        }
        if (result.actor != MESSAGE_REACTION_ACTOR_USER || result.seq < 0 ||
            (result.emoji != null && result.emoji !in PROACTIVE_MESSAGE_REACTION_WHITELIST) ||
            (result.target != target) ||
            (result.conversationId != null && result.conversationId != target.conversationId) ||
            (result.originLedgerId != null && result.originLedgerId != target.originLedgerId) ||
            (result.eventId != null && result.eventId != target.eventId)
        ) throw MacGatewayException.InvalidResponse()
        val (state, pending) = mutex.withLock {
            requireCurrentSession(generation)
            val updatedAt = result.updatedAtMs.takeIf { it > 0L } ?: nowMs()
            val applied = upsertFoldedReactionLocked(
                target, result.actor, result.emoji, result.seq, updatedAt, target.originLedgerId, allowEqualSeq = true,
            )
            if (applied) {
                richTimelineSink?.applyMessageReaction(
                    target, result.actor, result.emoji, result.seq, updatedAt, target.originLedgerId,
                )
            }
            result.reactionEventId?.takeIf { it.isNotBlank() }?.let { seenEventIds.add(eventKey(target.originLedgerId, it)) }
            lastError = null
            val current = foldedReactions.getValue(foldedReactionKey(target, result.actor))
            val snapshot = capturePersistLocked()
            publishLocked()
            current to snapshot
        }
        commitPersist(pending, immediate = true)
        return if (conflict) CloudDialogueReactionOutcome.ConflictConverged(target, state.emoji, state.seq)
        else CloudDialogueReactionOutcome.Applied(target, state.emoji, state.seq, result.replayed, result.unchanged)
    }

    /**
     * Reconciles any persisted folded reactions into a loaded conversation window (for example
     * after opening a conversation or paginating older messages from Room).
     */
    suspend fun reconcileLoadedConversation(conversationId: String) = mutex.withLock {
        val grouped = LinkedHashMap<String, MutableMap<String, MessageReactionState>>()
        foldedReactions.values.forEach { entry ->
            if (entry.target.conversationId != conversationId) return@forEach
            val emoji = entry.emoji.orEmpty() // The Room merge removes the actor for a withdrawal.
            grouped.getOrPut(entry.target.canonicalKey()) { LinkedHashMap() }[entry.actor] =
                MessageReactionState(
                    emoji = emoji,
                    seq = entry.seq,
                    updatedAtMs = entry.updatedAtMs,
                    sourceLedgerId = entry.sourceLedgerId,
                )
        }
        if (grouped.isNotEmpty()) richTimelineSink?.reconcileFoldedReactions(conversationId, grouped)
        Unit
    }

    internal suspend fun persistedStateSnapshotForTest(): CloudDialoguePersistedState = mutex.withLock {
        CloudDialoguePersistedState(
            gatewayId = gatewayId,
            deviceId = deviceId,
            cursor = cursor,
            seenEventIds = seenEventIds.toList(),
            localEchoedEventIds = localEchoedEventIds.toList(),
            topicToConversation = topicToConversation.toMap(),
            tasks = tasksById.values.toList(),
            submissions = submissionsByRequestId.values.toList(),
            displayAnchorByMessageId = displayAnchorByMessageId.toMap(),
            foldedReactions = foldedReactions.values.toList(),
            privateCursors = privateCursors.toMap(),
            reactionCursors = reactionCursors.toMap(),
            negotiatedFeatures = negotiatedFeatures?.toList(),
            connectionGeneration = restoredGeneration,
        )
    }

    private suspend fun recordClientFeatures(
        client: MacGatewayClient,
        features: Set<String>,
        generation: PollGeneration,
    ) {
        if (!isGenerationCurrentFast(generation)) return
        val changed = mutex.withLock {
            if (!isGenerationCurrentLocked(generation)) return@withLock false
            if (negotiatedFeatures == features) return@withLock false
            negotiatedFeatures = features
            publishLocked()
            true
        }
        if (changed) {
            onDialogueFeatures(client, features)
        }
    }

    suspend fun stopWorkItem(
        workItemId: String,
        requestId: String,
        expectedConnectionGeneration: Long? = null,
    ): CloudDialogueSubmission {
        val generation = mutex.withLock { captureSendGenerationLocked(expectedConnectionGeneration) }
        val client = clientProvider() ?: throw MacGatewayException.Unreachable()
        val now = System.currentTimeMillis()
        val (initialSubmission, initialPending) = mutex.withLock {
            requireCurrentSession(generation)
            val task = tasksById[workItemId]
            if (expectedConnectionGeneration != null && task == null) {
                throw MacGatewayException.Conflict("gateway_task_changed")
            }
            val targetConv = task?.conversationId ?: activeConversationId.orEmpty()
            val existing = submissionsByRequestId[requestId]
            val sub = (existing ?: CloudDialogueSubmission(
                requestId = requestId,
                topicId = task?.topicId,
                conversationId = targetConv,
                kind = CloudSubmissionKind.STOP,
                text = "",
                targetWorkItemId = workItemId,
                workItemIds = listOf(workItemId),
                state = CloudInputDisposition.RECEIVED,
                createdAtMs = now,
            )).copy(
                localEchoed = true,
                updatedAtMs = now,
                error = null,
            )
            submissionsByRequestId[requestId] = sub
            if (selectedFollowupWorkItemId == workItemId) {
                selectedFollowupWorkItemId = null
            }
            val pending = capturePersistLocked()
            publishLocked()
            sub to pending
        }
        commitPersist(initialPending, immediate = true)

        return try {
            requireCurrentSession(generation)
            val receipt = client.stop(
                workItemId = workItemId,
                requestId = initialSubmission.requestId,
                conversationId = initialSubmission.conversationId.takeIf { it.isNotBlank() },
            )
            val (updated, receiptPending) = mutex.withLock {
                requireCurrentSession(generation)
                localEchoedEventIds.add(eventKey(resolvedReceiptLedgerId(receipt), receipt.eventId))
                val next = (submissionsByRequestId[requestId] ?: initialSubmission).withReceipt(receipt)
                submissionsByRequestId[requestId] = next
                lastError = null
                val pending = capturePersistLocked()
                publishLocked()
                next to pending
            }
            commitPersist(receiptPending, immediate = true)
            updated
        } catch (error: Throwable) {
            handleRequestFailure(requestId, error, client, generation)
            throw error
        }
    }

    // Only a task result settles the execution outcome. Input receipts acknowledge delivery.
    suspend fun recheckOutcomeUnknownTask(workItemId: String, expectedConnectionGeneration: Long? = null): Boolean {
        pollOnce(reportFailure = true, expectedConnectionGeneration = expectedConnectionGeneration)
        return mutex.withLock {
            captureSendGenerationLocked(expectedConnectionGeneration)
            tasksById[workItemId]?.outcomeUnknown != true
        }
    }

    suspend fun retryOutcomeUnknownTask(
        conversationId: String,
        workItemId: String,
        requestId: String,
        expectedConnectionGeneration: Long? = null,
    ): CloudDialogueSubmission {
        val (retryId, originalInput, retryPending) = mutex.withLock {
            captureSendGenerationLocked(expectedConnectionGeneration)
            val task = tasksById[workItemId]
            require(task != null && task.conversationId == conversationId &&
                task.outcomeUnknown && !task.outcomeUnknownAbandoned) { "任务已不再等待结果确认" }
            val messages = submissionsByRequestId.values.filter {
                it.conversationId == conversationId && it.kind == CloudSubmissionKind.MESSAGE
            }
            val original = messages.firstOrNull { workItemId in it.workItemIds }
                ?: messages.singleOrNull { it.topicId == task.topicId }
                ?: error("找不到原始任务指令，请在对话中重新发送")
            check(!original.hasAttachments) { "请从对话中重新发送原消息和附件" }
            // A lost HTTP response or a second tap must replay the same server request.
            var pending: PendingPersist? = null
            val id = task.retryRequestId ?: requestId.also {
                tasksById[workItemId] = task.copy(retryRequestId = it)
                pending = capturePersistLocked()
            }
            Triple(id, original, pending)
        }
        commitPersist(retryPending, immediate = true)
        val submission = sendMessage(
            conversationId = conversationId,
            text = originalInput.text,
            voiceCallId = originalInput.voiceCallId,
            replyTo = originalInput.replyTo,
            requestId = retryId,
            expectedConnectionGeneration = expectedConnectionGeneration,
        )
        val abandonPending = mutex.withLock {
            captureSendGenerationLocked(expectedConnectionGeneration)
            val task = tasksById[workItemId]
            if (task?.outcomeUnknown == true && task.retryRequestId == retryId) {
                abandonOutcomeUnknownTaskLocked(task)
            } else {
                null
            }
        }
        commitPersist(abandonPending, immediate = true)
        return submission
    }

    suspend fun abandonOutcomeUnknownTask(workItemId: String, expectedConnectionGeneration: Long? = null) {
        val pending = mutex.withLock {
            captureSendGenerationLocked(expectedConnectionGeneration)
            val existing = tasksById[workItemId] ?: return@withLock null
            if (existing.outcomeUnknown) abandonOutcomeUnknownTaskLocked(existing) else null
        }
        commitPersist(pending, immediate = true)
    }

    private fun abandonOutcomeUnknownTaskLocked(existing: CloudTaskSession): PendingPersist? {
        tasksById[existing.workItemId] = existing.copy(
            active = false,
            outcomeUnknown = false,
            outcomeUnknownAbandoned = true,
            outcome = existing.outcome ?: "abandoned",
            updatedAtMs = System.currentTimeMillis(),
        )
        val pending = capturePersistLocked()
        publishLocked()
        return pending
    }

    /**
     * Applies a single real-time `dialogue.event` pushed over `GET /v2/events/stream` (Phase 2 §2.2),
     * reusing the exact same deduplication, attachment download, and timeline sink pipeline as polling.
     */
    suspend fun applyStreamDialogueEvent(
        sourceClient: MacGatewayClient,
        event: CloudDialogueEvent,
    ) {
        val gen = mutex.withLock {
            if (clientProvider() !== sourceClient) return
            runCatching { captureSendGenerationLocked(null) }.getOrNull() ?: return
        }
        if (event.kind == "user_message") {
            val awaiting = mutex.withLock {
                submissionsByRequestId.values.filter {
                    it.backgroundContinuation && it.eventId == null && it.state == CloudInputDisposition.RECEIVED &&
                        (event.conversationId == null || event.conversationId == it.conversationId)
                }
            }
            for (sub in awaiting) {
                val receipt = try {
                    sourceClient.receipts(sub.requestId, sub.conversationId)
                } catch (_: MacGatewayException.NotFound) {
                    continue
                }
                acceptMessageReceipt(sub, receipt, gen)
            }
        }
        val attachments = loadPageAttachments(sourceClient, listOf(event), gen)
        val pendingPersist = mutex.withLock {
            if (!isGenerationCurrentLocked(gen) || clientProvider() !== sourceClient) return
            val key = eventKey(event.resolvedLedgerId(defaultOriginLedgerId), event.id)
            if (key in seenEventIds) {
                if (event.seq > cursor) cursor = event.seq
                return
            }
            val outcome = applyEventLocked(event, gen, attachments[key].orEmpty(), live = true)
            if (outcome == ApplyEventOutcome.Applied ||
                outcome == ApplyEventOutcome.AppliedProactive ||
                outcome == ApplyEventOutcome.SkippedMalformedProactive
            ) {
                seenEventIds.add(key)
                if (event.seq > cursor) cursor = event.seq
                val persist = capturePersistLocked()
                publishLocked()
                persist to (isDurableBarrierEvent(event) || outcome == ApplyEventOutcome.AppliedProactive)
            } else {
                null
            }
        }
        if (pendingPersist != null) {
            commitPersist(pendingPersist.first, immediate = pendingPersist.second)
        }
    }

    /**
     * Updates the single-line progress status for an active cloud/Mac task from SSE `dialogue.process`
     * without creating any persisted timeline message (Phase 2 §2.2).
     */
    suspend fun applyStreamProcessEvent(
        sourceClient: MacGatewayClient,
        payload: DialogueProcessEventPayload,
    ) {
        val workId = payload.workItemId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val statusText = payload.statusText.trim().takeIf { it.isNotEmpty() } ?: return
        mutex.withLock {
            if (clientProvider() !== sourceClient) return
            val gen = runCatching { captureSendGenerationLocked(null) }.getOrNull() ?: return
            if (!isGenerationCurrentLocked(gen)) return
            val existing = tasksById[workId]
            val convId = payload.conversationId?.trim()?.takeIf { it.isNotEmpty() }
                ?: existing?.conversationId.orEmpty()
            tasksById[workId] = (existing ?: CloudTaskSession(
                workItemId = workId,
                topicId = workId,
                conversationId = convId,
                title = titleForTopicLocked(workId, workId),
            )).copy(
                conversationId = convId,
                progressText = statusText,
                processEventCount = (existing?.processEventCount ?: 0) + 1,
                updatedAtMs = payload.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
            publishLocked()
        }
    }

    suspend fun pollOnce(reportFailure: Boolean = false, expectedConnectionGeneration: Long? = null) {
        val (currentCursor, boundConversationId, pollGen) = mutex.withLock {
            Triple(cursor, activeConversationId, captureSendGenerationLocked(expectedConnectionGeneration))
        }
        val client = clientProvider() ?: if (reportFailure) throw MacGatewayException.Unreachable() else return
        if (!isGenerationCurrentFast(pollGen)) return
        try {
            val page = try {
                client.events(after = currentCursor, limit = 100, conversationId = boundConversationId)
            } catch (missing: MacGatewayException.NotFound) {
                if (isGenerationCurrentFast(pollGen)) onDialogueSupport(client, false)
                throw missing
            }
            if (!isGenerationCurrentFast(pollGen)) return
            onDialogueSupport(client, true)
            client.negotiatedDialogueFeatures?.let { features ->
                recordClientFeatures(client, features, pollGen)
            }
            page.soulRevision?.let { rev ->
                if (isGenerationCurrentFast(pollGen)) runCatching { onSoulRevision(rev, client) }
            }
            if (page.memoryRev > 0L && isGenerationCurrentFast(pollGen)) {
                runCatching { onMemoryRev(page.memoryRev, client) }
            }
            // The daemon's user echo carries its event ID but no request ID. A page can arrive
            // before the POST response, including when that response was lost across a restart.
            val inputs = page.items.filter { it.kind == "user_message" || it.kind == "followup" }
            if (inputs.isNotEmpty()) {
                val unresolved = mutex.withLock {
                    if (!isGenerationCurrentLocked(pollGen)) return
                    submissionsByRequestId.values.filter { sub ->
                        sub.kind != CloudSubmissionKind.STOP && sub.eventId == null && sub.localEchoed &&
                            !(sub.backgroundContinuation && sub.state == CloudInputDisposition.CANCELLED) &&
                            inputs.any { it.conversationId.isNullOrBlank() || it.conversationId == sub.conversationId }
                    }
                }
                for (sub in unresolved) {
                    val receipt = try {
                        client.receipts(sub.requestId, sub.conversationId)
                    } catch (_: MacGatewayException.NotFound) {
                        continue
                    }
                    acceptMessageReceipt(sub, receipt, pollGen)
                }
            }
            val attachments = loadPageAttachments(client, page.items, pollGen)
            val pageResult = mutex.withLock {
                if (!isGenerationCurrentLocked(pollGen)) {
                    return@withLock PollPageResult(
                        pendingPersist = null,
                        immediatePersist = false,
                        staleGeneration = true,
                        proactivePersistFailure = null,
                    )
                }
                var dirty = false
                var durableBarrier = false
                var stale = false
                var proactiveFailure: Throwable? = null
                var lastAppliedSeq = cursor
                val sortedItems = page.items.sortedBy { it.seq }
                for (event in sortedItems) {
                    if (!isGenerationCurrentLocked(pollGen)) {
                        stale = true
                        break
                    }
                    val key = eventKey(event.resolvedLedgerId(defaultOriginLedgerId), event.id)
                    if (key in seenEventIds) {
                        if (event.seq > lastAppliedSeq) lastAppliedSeq = event.seq
                        continue
                    }
                    when (val outcome = applyEventLocked(event, pollGen, attachments[key].orEmpty(), live = globalFeedCaughtUp)) {
                        ApplyEventOutcome.Applied -> {
                            seenEventIds.add(key)
                            if (event.seq > lastAppliedSeq) lastAppliedSeq = event.seq
                            dirty = true
                            if (isDurableBarrierEvent(event)) {
                                durableBarrier = true
                            }
                        }

                        ApplyEventOutcome.AppliedProactive -> {
                            if (!isGenerationCurrentLocked(pollGen)) {
                                stale = true
                                break
                            }
                            seenEventIds.add(key)
                            if (event.seq > lastAppliedSeq) lastAppliedSeq = event.seq
                            dirty = true
                            durableBarrier = true
                        }

                        ApplyEventOutcome.SkippedMalformedProactive -> {
                            seenEventIds.add(key)
                            if (event.seq > lastAppliedSeq) lastAppliedSeq = event.seq
                            dirty = true
                        }

                        ApplyEventOutcome.StaleGeneration -> {
                            stale = true
                            break
                        }

                        is ApplyEventOutcome.ProactivePersistFailed -> {
                            proactiveFailure = outcome.error
                            lastError = outcome.error.message ?: outcome.error.javaClass.simpleName
                            break
                        }
                    }
                }
                if (stale || !isGenerationCurrentLocked(pollGen)) {
                    return@withLock PollPageResult(
                        pendingPersist = null,
                        immediatePersist = false,
                        staleGeneration = true,
                        proactivePersistFailure = null,
                    )
                }
                if (proactiveFailure == null) {
                    globalFeedCaughtUp = page.items.size < 100
                    val maxItemSeq = sortedItems.maxOfOrNull { it.seq } ?: 0L
                    val nextCursor = maxOf(page.nextCursor, maxItemSeq)
                    if (page.items.isNotEmpty() && nextCursor > cursor) {
                        cursor = nextCursor
                        dirty = true
                    }
                } else {
                    if (lastAppliedSeq > cursor) {
                        cursor = lastAppliedSeq
                        dirty = true
                    }
                    publishLocked()
                }
                if (dirty) {
                    val pending = capturePersistLocked()
                    publishLocked()
                    PollPageResult(
                        pendingPersist = pending,
                        immediatePersist = durableBarrier || proactiveFailure != null,
                        staleGeneration = false,
                        proactivePersistFailure = proactiveFailure,
                    )
                } else {
                    PollPageResult(
                        pendingPersist = null,
                        immediatePersist = false,
                        staleGeneration = false,
                        proactivePersistFailure = proactiveFailure,
                    )
                }
            }
            if (pageResult.staleGeneration) return
            commitPersist(pageResult.pendingPersist, immediate = pageResult.immediatePersist)
            pageResult.proactivePersistFailure?.let { failure ->
                if (reportFailure) throw failure
                return
            }

            if (!isGenerationCurrentFast(pollGen)) return
            if (boundConversationId != null && !client.negotiatedDialogueFeatures.isNullOrEmpty()) {
                pollScopedConversation(client, boundConversationId, pollGen)
            }
            val pendingReceiptRequests = mutex.withLock {
                if (!isGenerationCurrentLocked(pollGen)) return@withLock emptyList()
                submissionsByRequestId.values
                    .filter { sub ->
                        (sub.backgroundContinuation && sub.eventId == null && sub.state == CloudInputDisposition.RECEIVED) ||
                        sub.eventId != null && (
                            sub.state == CloudInputDisposition.RECEIVED ||
                                (sub.kind == CloudSubmissionKind.MESSAGE && !sub.receiptSyncedAfterConsumed)
                            )
                    }
                    .filterNot { it.backgroundContinuation && (pollGen to it.requestId) in continuationPosts }
            }
            var receiptsUpdated = false
            var receiptsDurable = false
            for (pending in pendingReceiptRequests) {
                if (!isGenerationCurrentFast(pollGen)) return
                val reqId = pending.requestId
                val subConversationId = pending.conversationId
                val receipt = try {
                    client.receipts(
                        requestId = reqId,
                        conversationId = subConversationId.takeIf { it.isNotBlank() } ?: boundConversationId,
                    )
                } catch (_: MacGatewayException.NotFound) {
                    mutex.withLock {
                        if (!isGenerationCurrentLocked(pollGen)) return
                        val existing = submissionsByRequestId[reqId] ?: return@withLock
                        if (existing === pending && existing.backgroundContinuation && existing.eventId == null &&
                            existing.error != null && existing.state == CloudInputDisposition.RECEIVED &&
                            (pollGen to reqId) !in continuationPosts
                        ) {
                            submissionsByRequestId[reqId] = existing.copy(
                                state = CloudInputDisposition.CANCELLED, updatedAtMs = System.currentTimeMillis(),
                            )
                            receiptsUpdated = true
                            receiptsDurable = true
                        }
                    }
                    continue
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                if (!isGenerationCurrentFast(pollGen)) return
                if (pending.eventId == null) {
                    acceptMessageReceipt(pending, receipt, pollGen)
                    continue
                }
                mutex.withLock {
                    if (!isGenerationCurrentLocked(pollGen)) return@withLock
                    val existing = submissionsByRequestId[reqId] ?: return@withLock
                    if (receipt.requestId != reqId || receipt.eventId.isBlank() ||
                        (receipt.conversationId != null && receipt.conversationId != existing.conversationId) ||
                        (existing.eventId != null && receipt.eventId != existing.eventId)) return@withLock
                    val next = existing.withReceipt(receipt)
                    if (next != existing) {
                        submissionsByRequestId[reqId] = next
                        receiptsUpdated = true
                        if (next.state != CloudInputDisposition.RECEIVED || next.outcomeUnknown) {
                            receiptsDurable = true
                        }
                    }
                    if (next.workItemIds.isNotEmpty()) {
                        val before = tasksById.toMap()
                        registerWorkItemsLocked(
                            workItemIds = next.workItemIds,
                            topicId = receipt.topicId,
                            conversationId = next.conversationId,
                            titleHint = existing.text,
                            parentRunId = receipt.parentRunId,
                            executorKind = receipt.executorKind,
                            executorId = receipt.executorId,
                            epoch = receipt.epoch,
                            outcomeUnknown = receipt.outcomeUnknown,
                        )
                        if (tasksById != before) {
                            receiptsUpdated = true
                            receiptsDurable = true
                        }
                    }
                }
            }
            if (receiptsUpdated && isGenerationCurrentFast(pollGen)) {
                val receiptsPending = mutex.withLock {
                    if (!isGenerationCurrentLocked(pollGen)) return@withLock null
                    val pending = capturePersistLocked()
                    publishLocked()
                    pending
                }
                commitPersist(receiptsPending, immediate = receiptsDurable)
            }
        } catch (error: MacGatewayException.Unauthorized) {
            if (isGenerationCurrentFast(pollGen)) {
                onUnauthorized(client)
                if (reportFailure) throw error
            }
        } catch (error: MacGatewayException) {
            if (isGenerationCurrentFast(pollGen)) {
                mutex.withLock {
                    if (isGenerationCurrentLocked(pollGen)) {
                        lastError = error.message
                        publishLocked()
                    }
                }
                if (reportFailure) throw error
            }
        }
    }

    // An old server could advance the private or global stream while filtering all reactions.
    // A single scoped request catches up both streams without replaying ordinary messages.
    private suspend fun pollScopedConversation(client: MacGatewayClient, conversationId: String, generation: PollGeneration) {
        val wantsReactions = client.supportsDialogueFeature(CloudDialogueContract.FEATURE_REACTION_V1)
        val (privateAfter, reactionAfter) = mutex.withLock {
            if (!isGenerationCurrentLocked(generation) || activeConversationId != conversationId) return
            (privateCursors[conversationId] ?: 0L) to (reactionCursors[conversationId] ?: 0L)
        }
        val after = if (wantsReactions) minOf(privateAfter, reactionAfter) else privateAfter
        val page = client.events(after, limit = 100, conversationId = conversationId, scoped = true)
        val includesReactions = wantsReactions && client.supportsDialogueFeature(CloudDialogueContract.FEATURE_REACTION_V1)
        val attachments = loadPageAttachments(
            client, page.items.filter { it.privateAudienceOnly && it.conversationId == conversationId && it.seq > privateAfter }, generation,
        )
        val pending = mutex.withLock {
            if (!isGenerationCurrentLocked(generation) || activeConversationId != conversationId ||
                (privateCursors[conversationId] ?: 0L) != privateAfter ||
                (reactionCursors[conversationId] ?: 0L) != reactionAfter
            ) return
            val next = page.nextCursor
            if (next <= after || (!includesReactions && next <= privateAfter)) return
            for (event in page.items.sortedBy { it.seq }) {
                if (event.conversationId != conversationId) continue
                val reaction = event.kind == MESSAGE_REACTION_KIND
                if (reaction) {
                    if (!includesReactions || event.seq <= reactionAfter) continue
                } else if (!event.privateAudienceOnly || event.seq <= privateAfter) continue
                val key = eventKey(event.resolvedLedgerId(defaultOriginLedgerId), event.id)
                if (key in seenEventIds) continue
                val applied = if (reaction) handleReactionEventLocked(event, animate = false) else applyEventLocked(event, generation, attachments[key].orEmpty())
                when (applied) {
                    ApplyEventOutcome.StaleGeneration -> return
                    is ApplyEventOutcome.ProactivePersistFailed -> throw applied.error
                    else -> seenEventIds.add(key)
                }
            }
            privateCursors[conversationId] = maxOf(privateAfter, next)
            if (includesReactions) reactionCursors[conversationId] = maxOf(reactionAfter, next)
            val snapshot = capturePersistLocked()
            publishLocked()
            snapshot
        }
        commitPersist(pending, immediate = true)
    }

    private suspend fun loadPageAttachments(
        client: MacGatewayClient,
        events: List<CloudDialogueEvent>,
        generation: PollGeneration,
    ): Map<String, List<UIMessagePart>> {
        val pending = mutex.withLock {
            if (!isGenerationCurrentLocked(generation)) return emptyMap()
            events.mapNotNull { event ->
                val key = eventKey(event.resolvedLedgerId(defaultOriginLedgerId), event.id)
                val isUserEvent = event.kind == "user_message" || event.kind == "followup"
                val isRemoteOutput = event.kind == "assistant_reply" || event.kind == "task_result"
                if (key in seenEventIds || key in localEchoedEventIds) return@mapNotNull null
                if (isUserEvent && causalSubmissionLocked(event) != null) return@mapNotNull null
                val voice = event.voicePayload()
                if (voice == null && (event.attachments.isNullOrEmpty() || !(isUserEvent || isRemoteOutput))) {
                    return@mapNotNull null
                }
                val proactive = if (event.kind == PROACTIVE_MESSAGE_KIND) {
                    event.scopedProactive(generation.deviceId) ?: return@mapNotNull null
                } else null
                val conversationId = proactive?.ownerConversationId ?: event.conversationId ?: when {
                    voice == null -> null
                    isRemoteOutput -> causalSubmissionLocked(event)?.conversationId
                        ?: resolveConversationIdLocked(event.topicId, event.workItemId)
                    !event.privateAudienceOnly -> java.util.UUID.nameUUIDFromBytes(
                        "proactive/${generation.gatewayId}".toByteArray()
                    ).toString()
                    else -> null
                }
                conversationId?.let { event to it }
            }
        }
        return pending.associate { (event, conversationId) ->
            requireCurrentSession(generation)
            val key = eventKey(event.resolvedLedgerId(defaultOriginLedgerId), event.id)
            val parts = if (runCatching { Uuid.parse(conversationId) }.isSuccess) {
                val wires = event.attachments.orEmpty()
                val loaded = when {
                    wires.isEmpty() -> emptyList()
                    event.voicePayload()?.audioAttachmentId != null -> app.amber.feature.voice.voiceOrNull {
                        loadAttachments(client, conversationId, generation.gatewayId, wires)
                    }.orEmpty()
                    else -> loadAttachments(client, conversationId, generation.gatewayId, wires)
                }
                event.projectVoice(loaded) { text, audio ->
                    voiceMessages?.receive(Uuid.parse(conversationId), "${generation.gatewayId}/$key", text, audio)
                }
            } else emptyList()
            key to parts
        }
    }

    private fun CloudDialogueSubmission.withReceipt(receipt: CloudDialogueReceipt): CloudDialogueSubmission {
        val receivedState = CloudInputDisposition.fromWire(receipt.state)
        val next = copy(
            eventId = receipt.eventId,
            topicId = receipt.topicId,
            conversationId = receipt.conversationId?.takeIf { it.isNotBlank() } ?: conversationId,
            workItemIds = receipt.workItemIds.ifEmpty { workItemIds },
            state = if (state == CloudInputDisposition.RECEIVED) receivedState else state,
            replayed = receipt.replayed,
            receiptSyncedAfterConsumed = receiptSyncedAfterConsumed || receivedState != CloudInputDisposition.RECEIVED,
            outcomeUnknown = outcomeUnknown || receipt.outcomeUnknown,
            error = null,
        )
        return if (next == this) this else next.copy(updatedAtMs = System.currentTimeMillis())
    }

    private suspend fun applyEventLocked(
        event: CloudDialogueEvent,
        pollGen: PollGeneration,
        attachments: List<UIMessagePart>,
        live: Boolean = false,
    ): ApplyEventOutcome {
        // Intercept proactive_message before any causal submission, conversation resolution,
        // topic mapping, timeline sink, receipt consumption, waiting state, or soul handling.
        if (event.kind == PROACTIVE_MESSAGE_KIND) {
            val outcome = handleProactiveEventLocked(event, pollGen, attachments)
            if (live && outcome == ApplyEventOutcome.AppliedProactive && event.voicePayload() != null) {
                voiceMessages?.readout?.announce(event.id, attachments)
            }
            return outcome
        }
        // Intercept message_reaction before any causal submission, task update, or memory handling:
        // reaction events never create chat bubbles, never trigger generation, and never enter memory.
        if (event.kind == MESSAGE_REACTION_KIND) {
            return handleReactionEventLocked(event, animate = globalFeedCaughtUp)
        }

        val submission = causalSubmissionLocked(event)
        val provenConversation = event.conversationId?.takeIf(String::isNotBlank)
            ?: submission?.conversationId ?: resolveConversationIdLocked(event.topicId, event.workItemId)
        val resolvedConvId = provenConversation ?: activeConversationId
        val resolvedLedger = event.resolvedLedgerId(defaultOriginLedgerId)
        val resolvedReplyTo = event.replyTo?.toMessageReplyToOrNull()
            ?.takeIf { it.conversationId == provenConversation && !it.toOriginRef().isLocalLedger() }
            ?.copy(targetGatewayId = gatewayId)
        val now = nextMonotonicTimestampLocked()

        when (event.kind) {
            "user_message", "followup" -> {
                if (submission != null) {
                    if (event.topicId.isNotBlank()) topicToConversation[event.topicId] = submission.conversationId
                    val originRef = MessageOriginRef(
                        conversationId = submission.conversationId,
                        originLedgerId = resolvedLedger,
                        eventId = event.id,
                    )
                    val localMsgId = submission.localMessageId ?: submission.requestId
                    if (!submission.backgroundContinuation) displayAnchorByMessageId[localMsgId] = originRef
                    val mergedReplyTo = resolvedReplyTo ?: submission.replyTo
                    submissionsByRequestId[submission.requestId] = submission.copy(
                        eventId = submission.eventId ?: event.id,
                        originRef = originRef,
                        replyTo = mergedReplyTo,
                        updatedAtMs = now,
                    )
                    if (!submission.backgroundContinuation) richTimelineSink?.bindMessageOrigin(
                        conversationId = submission.conversationId,
                        localMessageId = localMsgId,
                        originRef = originRef,
                        replyTo = mergedReplyTo,
                        foldedReactions = foldedReactionMapForTargetLocked(originRef),
                    )
                } else if (eventKey(resolvedLedger, event.id) !in localEchoedEventIds && resolvedConvId != null &&
                    (event.text.isNotBlank() || attachments.isNotEmpty())
                ) {
                    localEchoedEventIds.add(eventKey(resolvedLedger, event.id))
                    val originRef = provenConversation?.let { MessageOriginRef(it, resolvedLedger, event.id) }
                    richTimelineSink?.appendUserMessageWithParts(
                        conversationId = resolvedConvId,
                        text = event.text,
                        eventId = event.id,
                        originRef = originRef,
                        replyTo = resolvedReplyTo,
                        initialReactions = foldedReactionMapForTargetLocked(originRef),
                        parts = attachments.takeIf { it.isNotEmpty() }?.let {
                            listOfNotNull(event.text.takeIf(String::isNotBlank)?.let { text -> UIMessagePart.Text(text) }) + it
                        },
                    ) ?: timelineSink.appendUserMessage(resolvedConvId, event.text, event.id)
                }
            }

            "stop_requested" -> {
                val workId = event.workItemId ?: return ApplyEventOutcome.Applied
                val current = tasksById[workId]
                if (current != null && current.active) {
                    tasksById[workId] = current.copy(
                        progressText = event.text.ifBlank { current.progressText },
                        parentRunId = event.parentRunId ?: current.parentRunId,
                        executorKind = event.executorKind ?: current.executorKind,
                        executorId = event.executorId ?: current.executorId,
                        epoch = event.epoch ?: current.epoch,
                        updatedAtMs = now,
                    )
                }
            }

            "stop_too_late" -> {
                val notice = event.text.ifBlank { "任务已完成，停止请求到达过晚" }
                submission?.let { sub ->
                    submissionsByRequestId[sub.requestId] = sub.copy(
                        state = CloudInputDisposition.CANCELLED,
                        stopTooLate = true,
                        statusNote = notice,
                        receiptSyncedAfterConsumed = true,
                        updatedAtMs = now,
                    )
                }
                val workId = event.workItemId
                if (!workId.isNullOrBlank()) {
                    val existing = tasksById[workId]
                    if (existing != null) {
                        tasksById[workId] = existing.copy(
                            stopTooLateNotice = notice,
                            parentRunId = event.parentRunId ?: existing.parentRunId,
                            executorKind = event.executorKind ?: existing.executorKind,
                            executorId = event.executorId ?: existing.executorId,
                            epoch = event.epoch ?: existing.epoch,
                            updatedAtMs = now,
                        )
                    }
                }
            }

            "assistant_reply" -> {
                // The daemon also emits assistant_reply for an early acknowledgement.
                if (!event.id.startsWith("ack:")) {
                    submission?.let { sub ->
                        submissionsByRequestId[sub.requestId] = sub.copy(
                            state = if (sub.state == CloudInputDisposition.RECEIVED) CloudInputDisposition.CONSUMED else sub.state,
                            finalReplyRef = MessageOriginRef(sub.conversationId, resolvedLedger, event.id),
                            updatedAtMs = now,
                        )
                    }
                }
                val cloudRunId = event.parentRunId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: event.workItemId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: event.topicId.trim().takeIf { it.isNotEmpty() }
                val replyAttachments = if (cloudRunId != null && attachments.isNotEmpty()) {
                    attachments.map { part ->
                        if (part is UIMessagePart.Image) {
                            val mergedMeta = kotlinx.serialization.json.buildJsonObject {
                                part.metadata?.forEach { (k, v) -> put(k, v) }
                                if (part.metadata?.containsKey("run_id") != true) {
                                    put("run_id", kotlinx.serialization.json.JsonPrimitive(cloudRunId))
                                }
                            }
                            part.copy(metadata = mergedMeta)
                        } else {
                            part
                        }
                    }
                } else {
                    attachments
                }
                if (resolvedConvId != null && (event.voiceText(attachments).isNotBlank() || replyAttachments.isNotEmpty())) {
                    val originRef = provenConversation?.let { MessageOriginRef(it, resolvedLedger, event.id) }
                    richTimelineSink?.appendAssistantReplyWithParts(
                        conversationId = resolvedConvId,
                        text = event.voiceText(attachments),
                        eventId = event.id,
                        topicId = event.topicId,
                        originRef = originRef,
                        replyTo = resolvedReplyTo,
                        initialReactions = foldedReactionMapForTargetLocked(originRef),
                        attachmentParts = replyAttachments,
                        voiceCallId = submission?.voiceCallId,
                    ) ?: timelineSink.appendAssistantReply(
                        conversationId = resolvedConvId,
                        text = event.voiceText(emptyList()),
                        eventId = event.id,
                        topicId = event.topicId,
                    )
                    if (live && !event.id.startsWith("ack:") && submission?.voiceCallId == null) {
                        voiceMessages?.readout?.announce(event.id, replyAttachments + UIMessagePart.Text(event.voiceText(attachments)))
                    }
                }
            }

            "process_event" -> {
                // Contract: process_event only updates the single-line progress text in-place;
                // never emit per-tool cards or timeline messages.
                val workId = event.workItemId ?: event.topicId
                if (workId.isNotBlank()) {
                    val existing = tasksById[workId]
                    val convId = provenConversation ?: existing?.conversationId.orEmpty()
                    val title = existing?.title ?: titleForTopicLocked(event.topicId, workId)
                    tasksById[workId] = (existing ?: CloudTaskSession(
                        workItemId = workId,
                        topicId = event.topicId,
                        conversationId = convId,
                        title = title,
                    )).copy(
                        conversationId = convId,
                        progressText = event.text,
                        processEventCount = (existing?.processEventCount ?: 0) + 1,
                        parentRunId = event.parentRunId ?: existing?.parentRunId,
                        executorKind = event.executorKind ?: existing?.executorKind,
                        executorId = event.executorId ?: existing?.executorId,
                        epoch = event.epoch ?: existing?.epoch,
                        updatedAtMs = now,
                    )
                }
            }

            "input_consumed" -> {
                submission?.let { sub ->
                    submissionsByRequestId[sub.requestId] = sub.copy(
                        state = CloudInputDisposition.CONSUMED,
                        receiptSyncedAfterConsumed = true,
                        updatedAtMs = now,
                    )
                }
                val workId = event.workItemId
                if (!workId.isNullOrBlank()) {
                    val existing = tasksById[workId]
                    if (existing != null && existing.active) {
                        tasksById[workId] = existing.copy(
                            progressText = event.text.ifBlank { existing.progressText },
                            parentRunId = event.parentRunId ?: existing.parentRunId,
                            executorKind = event.executorKind ?: existing.executorKind,
                            executorId = event.executorId ?: existing.executorId,
                            epoch = event.epoch ?: existing.epoch,
                            updatedAtMs = now,
                        )
                    }
                }
            }

            "input_cancelled" -> {
                submission?.let { sub ->
                    submissionsByRequestId[sub.requestId] = sub.copy(
                        state = CloudInputDisposition.CANCELLED,
                        receiptSyncedAfterConsumed = true,
                        updatedAtMs = now,
                    )
                }
            }

            "task_result" -> {
                val workId = event.workItemId ?: event.topicId
                val existing = tasksById[workId]
                val convId = provenConversation ?: existing?.conversationId?.takeIf(String::isNotBlank)
                val title = existing?.title ?: titleForTopicLocked(event.topicId, workId)
                val outcome = event.outcome ?: if (event.outcomeUnknown) "outcome_unknown" else "completed"
                val mergedRefs = (existing?.sourceRefs.orEmpty() + event.sourceRefs.orEmpty())
                    .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val mergedPaths = (existing?.sourcePaths.orEmpty() + event.sourcePaths.orEmpty())
                    .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (workId.isNotBlank()) {
                    tasksById[workId] = (existing ?: CloudTaskSession(
                        workItemId = workId,
                        topicId = event.topicId,
                        conversationId = provenConversation ?: existing?.conversationId.orEmpty(),
                        title = title,
                    )).copy(
                        conversationId = provenConversation ?: existing?.conversationId.orEmpty(),
                        active = false,
                        outcome = outcome,
                        resultText = event.voiceText(emptyList()),
                        progressText = null,
                        outcomeUnknown = event.outcomeUnknown,
                        outcomeUnknownAbandoned = existing?.outcomeUnknownAbandoned ?: false,
                        sourceRefs = mergedRefs,
                        sourcePaths = mergedPaths,
                        parentRunId = event.parentRunId ?: existing?.parentRunId,
                        executorKind = event.executorKind ?: existing?.executorKind,
                        executorId = event.executorId ?: existing?.executorId,
                        epoch = event.epoch ?: existing?.epoch,
                        updatedAtMs = now,
                    )
                    if (selectedFollowupWorkItemId == workId) {
                        selectedFollowupWorkItemId = null
                    }
                    if (outcome == "cancelled") {
                        submissionsByRequestId.entries.toList().forEach { (reqId, sub) ->
                            if (sub.kind == CloudSubmissionKind.FOLLOWUP &&
                                sub.targetWorkItemId == workId &&
                                sub.state == CloudInputDisposition.RECEIVED
                            ) {
                                submissionsByRequestId[reqId] = sub.copy(
                                    state = CloudInputDisposition.CANCELLED,
                                    receiptSyncedAfterConsumed = true,
                                    updatedAtMs = now,
                                )
                            }
                        }
                    }
                }
                if (convId != null) {
                    val originRef = provenConversation?.let { MessageOriginRef(it, resolvedLedger, event.id) }
                    val taskAttachments = attachments
                    val storeSink = richTimelineSink as? ConversationStoreCloudDialogueSink
                    if (storeSink != null) {
                        val inserted = try {
                            storeSink.projectTaskResult(
                                deviceId, convId, workId, event, event.voiceText(attachments), originRef,
                                resolvedReplyTo, foldedReactionMapForTargetLocked(originRef), attachments,
                            ) { isGenerationCurrentFast(pollGen) }
                        } catch (error: UnsupportedDelivery) {
                            storeSink.reportUnsupported(convId, error)
                            return ApplyEventOutcome.Applied
                        }
                        if (!inserted) return ApplyEventOutcome.Applied
                    } else richTimelineSink?.appendTaskResultWithParts(
                        conversationId = convId,
                        workItemId = workId,
                        taskTitle = title,
                        outcome = outcome,
                        text = event.voiceText(attachments),
                        eventId = event.id,
                        topicId = event.topicId,
                        sourceRefs = mergedRefs,
                        sourcePaths = mergedPaths,
                        outcomeUnknown = event.outcomeUnknown,
                        originRef = originRef,
                        replyTo = resolvedReplyTo,
                        initialReactions = foldedReactionMapForTargetLocked(originRef),
                        attachmentParts = taskAttachments,
                    ) ?: timelineSink.appendTaskResult(
                        conversationId = convId,
                        workItemId = workId,
                        taskTitle = title,
                        outcome = outcome,
                        text = event.voiceText(emptyList()),
                        eventId = event.id,
                        topicId = event.topicId,
                        sourceRefs = mergedRefs,
                        sourcePaths = mergedPaths,
                        outcomeUnknown = event.outcomeUnknown,
                    )
                    if (event.shouldReadTaskVoice(live, inCall = submission?.voiceCallId != null)) {
                        voiceMessages?.readout?.announce(event.id, taskAttachments + UIMessagePart.Text(event.voiceText(attachments)))
                    }
                }
            }

            else -> {
                // Unknown Contract v1 event kinds (including future extensions) are safely skipped
                // so the seen-set and cursor still advance without stalling polling.
                return ApplyEventOutcome.Applied
            }
        }
        if (provenConversation != null && event.topicId.isNotBlank()) {
            topicToConversation[event.topicId] = provenConversation
        }
        return ApplyEventOutcome.Applied
    }

    private suspend fun handleProactiveEventLocked(
        event: CloudDialogueEvent,
        pollGen: PollGeneration,
        attachments: List<UIMessagePart>,
    ): ApplyEventOutcome {
        if (!isGenerationCurrentLocked(pollGen)) return ApplyEventOutcome.StaleGeneration
        val meta = event.scopedProactive(deviceId)
        if (meta == null ||
            !ProactiveContract.isValidSignalId(meta.signalId) ||
            meta.topicKey.isBlank() ||
            meta.category.isBlank() ||
            meta.title.isBlank()
        ) {
            onDiagnostic("Skipped malformed proactive_message event seq=${event.seq} id=${event.id}")
            return ApplyEventOutcome.SkippedMalformedProactive
        }
        if (gatewayId.isBlank() || deviceId.isBlank()) {
            onDiagnostic("Skipped proactive_message without active gateway session seq=${event.seq} id=${event.id}")
            return ApplyEventOutcome.SkippedMalformedProactive
        }
        // Scoped supplements belong in the original conversation. Private material must never
        // enter the shared proactive center or its notification path.
        val conversationId = event.conversationId?.takeIf { it.isNotBlank() }
        val reply = event.replyTo?.toMessageReplyToOrNull()?.takeIf {
            it.conversationId == conversationId && !it.toOriginRef().isLocalLedger()
        }?.copy(targetGatewayId = gatewayId)
        if (event.privateAudienceOnly || (reply != null && meta.sourceKind != "open_loop_storyline" && meta.anchorMessageId == null)) {
            if (conversationId == null || (event.text.isBlank() && event.voicePayload() == null) || (event.replyTo != null && reply == null)) {
                return ApplyEventOutcome.SkippedMalformedProactive
            }
            val ref = MessageOriginRef(conversationId, event.resolvedLedgerId(defaultOriginLedgerId), event.id)
            richTimelineSink?.appendAssistantReplyWithParts(conversationId, event.voiceText(attachments), event.id, event.topicId,
                attachmentParts = attachments,
                originRef = ref, replyTo = reply, initialReactions = foldedReactionMapForTargetLocked(ref), hasProactiveSignal = true)
                ?: timelineSink.appendAssistantReply(conversationId, event.voiceText(emptyList()), event.id, event.topicId)
            if (event.privateAudienceOnly) return ApplyEventOutcome.AppliedProactive
        }
        val localVoice = attachments.filterIsInstance<UIMessagePart.Audio>().firstOrNull { it.voiceClip() != null }
        val entity = ProactiveCardEntity(
            gatewayId = gatewayId,
            deviceId = deviceId,
            eventId = event.id.ifBlank { "proactive:${meta.signalId}" },
            signalId = meta.signalId,
            seq = event.seq,
            text = (if (localVoice == null) event.voiceText(emptyList()) else event.text)
                .take(ProactiveContract.MAX_CARD_TEXT_LENGTH),
            metaJson = MacGatewayJson.encodeToString(ProactiveEventMeta.serializer(), meta.copy(
                localVoice = localVoice,
                hideVoiceBody = localVoice != null && event.voiceText(attachments).isBlank(),
            )),
            receivedAt = event.createdAtMs?.takeIf { it > 0L } ?: nextMonotonicTimestampLocked(),
            notifiedAt = null,
            feedbackState = null,
        )
        if (!isGenerationCurrentLocked(pollGen)) return ApplyEventOutcome.StaleGeneration
        try {
            checkNotNull(onProactiveCard) { "Proactive card storage is unavailable" }(entity)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onDiagnostic("Failed to persist proactive_message seq=${event.seq}: ${error.javaClass.simpleName}")
            return ApplyEventOutcome.ProactivePersistFailed(error)
        }
        if (meta.sourceKind == "open_loop_storyline") onStoryline()
        return ApplyEventOutcome.AppliedProactive
    }

    private suspend fun handleReactionEventLocked(event: CloudDialogueEvent, animate: Boolean): ApplyEventOutcome {
        val payload = event.reaction
        val target = event.target ?: payload?.target ?: run {
            val convId = (payload?.targetConversationId ?: event.targetConversationId ?: event.conversationId)
                ?.trim().orEmpty()
            val ledgerId = (payload?.targetOriginLedgerId ?: event.targetOriginLedgerId ?: event.originLedgerId ?: event.ledgerId)
                ?.trim()?.ifEmpty { defaultOriginLedgerId }.orEmpty()
            val evtId = (payload?.targetEventId ?: event.targetEventId)?.trim().orEmpty()
            MessageOriginRef(convId, ledgerId, evtId)
        }
        if (!target.isValid() || target.isLocalLedger() || event.seq <= 0 ||
            (event.conversationId != null && target.conversationId != event.conversationId)
        ) {
            onDiagnostic("Skipped malformed message_reaction event seq=${event.seq} id=${event.id}")
            return ApplyEventOutcome.Applied
        }
        val actor = payload?.actor ?: event.actor
        val emoji = (if (payload != null) payload.emoji else event.emoji)?.takeIf { it.isNotEmpty() }
        val allowed = when (actor) {
            MESSAGE_REACTION_ACTOR_USER -> emoji == null || emoji in PROACTIVE_MESSAGE_REACTION_WHITELIST
            MESSAGE_REACTION_ACTOR_AGENT -> emoji == null || isAgentEmoji(emoji)
            else -> return ApplyEventOutcome.Applied
        }
        if (!allowed) return ApplyEventOutcome.Applied
        val updatedAtMs = (payload?.updatedAtMs ?: event.updatedAtMs)?.takeIf { it > 0L } ?: nextMonotonicTimestampLocked()
        val sourceLedgerId = event.resolvedLedgerId(defaultOriginLedgerId)
        if (sourceLedgerId != target.originLedgerId) return ApplyEventOutcome.Applied
        val applied = upsertFoldedReactionLocked(
            target = target,
            actor = actor,
            emoji = emoji,
            seq = event.seq,
            updatedAtMs = updatedAtMs,
            sourceLedgerId = sourceLedgerId,
            allowEqualSeq = false,
        )
        if (!applied) return ApplyEventOutcome.Applied

        val attached = richTimelineSink?.applyMessageReaction(
            target = target,
            actor = actor,
            emoji = emoji,
            seq = event.seq,
            updatedAtMs = updatedAtMs,
            sourceLedgerId = sourceLedgerId,
        ) == true
        if (animate && attached && emoji != null) {
            recentlyAnimatedReactionKeys.add("${target.canonicalKey()}|$actor|${event.seq}")
            while (recentlyAnimatedReactionKeys.size > MAX_ANIMATED_REACTION_KEYS) {
                val first = recentlyAnimatedReactionKeys.firstOrNull() ?: break
                recentlyAnimatedReactionKeys.remove(first)
            }
        }
        return ApplyEventOutcome.Applied
    }

    private fun eventKey(ledger: String, eventId: String): String =
        if (ledger == defaultOriginLedgerId) eventId else "$ledger\u0000$eventId"

    private fun resolvedReceiptLedgerId(receipt: CloudDialogueReceipt): String =
        receipt.originLedgerId?.trim()?.takeIf { it.isNotEmpty() }
            ?: receipt.ledgerId?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultOriginLedgerId

    private fun foldedReactionKey(target: MessageOriginRef, actor: String): String =
        "${target.canonicalKey()}|$actor"

    private fun foldedReactionMapForTargetLocked(target: MessageOriginRef?): Map<String, MessageReactionState> {
        if (target == null) return emptyMap()
        val out = LinkedHashMap<String, MessageReactionState>()
        listOf(MESSAGE_REACTION_ACTOR_USER, MESSAGE_REACTION_ACTOR_AGENT).forEach { actor ->
            val entry = foldedReactions[foldedReactionKey(target, actor)] ?: return@forEach
            val emoji = entry.emoji?.takeIf { it.isNotBlank() } ?: return@forEach
            out[actor] = MessageReactionState(
                emoji = emoji,
                seq = entry.seq,
                updatedAtMs = entry.updatedAtMs,
                sourceLedgerId = entry.sourceLedgerId,
            )
        }
        return out
    }

    private fun upsertFoldedReactionLocked(
        target: MessageOriginRef,
        actor: String,
        emoji: String?,
        seq: Long,
        updatedAtMs: Long,
        sourceLedgerId: String,
        allowEqualSeq: Boolean,
    ): Boolean {
        val key = foldedReactionKey(target, actor)
        val existing = foldedReactions[key]
        if (existing != null) {
            val sameStream = existing.sourceLedgerId == sourceLedgerId ||
                existing.sourceLedgerId.isBlank() ||
                sourceLedgerId.isBlank()
            val shouldAccept = if (sameStream) {
                if (allowEqualSeq) seq >= existing.seq else seq > existing.seq
            } else {
                // Mirror events across independent ledgers never compare seq numbers.
                updatedAtMs >= existing.updatedAtMs
            }
            if (!shouldAccept) return false
        }
        foldedReactions[key] = FoldedReactionEntry(
            target = target,
            actor = actor,
            emoji = emoji,
            seq = seq,
            updatedAtMs = updatedAtMs,
            sourceLedgerId = sourceLedgerId,
        )
        return true
    }

    private fun resolveConversationIdLocked(
        topicId: String,
        workItemId: String?,
    ): String? {
        if (topicId.isNotBlank()) {
            topicToConversation[topicId]?.let { return it }
            submissionsByRequestId.values.firstOrNull { it.topicId == topicId }?.conversationId?.let { return it }
        }
        if (!workItemId.isNullOrBlank()) {
            tasksById[workItemId]?.conversationId?.takeIf { it.isNotBlank() }?.let { return it }
            submissionsByRequestId.values.firstOrNull {
                it.targetWorkItemId == workItemId || workItemId in it.workItemIds
            }?.conversationId?.let { return it }
        }
        return null
    }

    private fun titleForTopicLocked(topicId: String, fallback: String): String {
        val messageText = submissionsByRequestId.values
            .firstOrNull { it.kind == CloudSubmissionKind.MESSAGE && it.topicId == topicId }
            ?.text
        return normalizedTitle(messageText, fallback)
    }

    private fun registerWorkItemsLocked(
        workItemIds: List<String>,
        topicId: String,
        conversationId: String,
        titleHint: String,
        parentRunId: String? = null,
        executorKind: String? = null,
        executorId: String? = null,
        epoch: Long? = null,
        outcomeUnknown: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        workItemIds.forEach { workId ->
            if (workId.isBlank()) return@forEach
            val existing = tasksById[workId]
            if (existing == null) {
                tasksById[workId] = CloudTaskSession(
                    workItemId = workId,
                    topicId = topicId,
                    conversationId = conversationId,
                    title = normalizedTitle(titleHint, workId),
                    active = !outcomeUnknown,
                    outcomeUnknown = outcomeUnknown,
                    parentRunId = parentRunId,
                    executorKind = executorKind,
                    executorId = executorId,
                    epoch = epoch,
                    updatedAtMs = now,
                )
            } else {
                tasksById[workId] = existing.copy(
                    conversationId = existing.conversationId.ifBlank { conversationId },
                    parentRunId = parentRunId ?: existing.parentRunId,
                    executorKind = executorKind ?: existing.executorKind,
                    executorId = executorId ?: existing.executorId,
                    epoch = epoch ?: existing.epoch,
                    outcomeUnknown = existing.outcomeUnknown || (existing.active && outcomeUnknown),
                    active = existing.active && !outcomeUnknown,
                )
            }
        }
    }

    /**
     * Resolves the submission caused by [event] using Contract v1 causal precedence:
     * 1. `causedByInputId` matching `submission.eventId`
     * 2. `causedByRequestId` matching `submission.requestId`
     * 3. Legacy prefix fallback on `event.id` (`consumed:<id>`, `cancelled:<id>`, `stop_too_late:<id>`, `reply:<id>:...`)
     */
    private fun causalSubmissionLocked(event: CloudDialogueEvent): CloudDialogueSubmission? {
        val inputId = event.causedByInputId?.takeIf(String::isNotBlank)
        fun sameOrigin(sub: CloudDialogueSubmission): Boolean =
            (event.conversationId.isNullOrBlank() || sub.conversationId == event.conversationId) &&
                (sub.originRef?.originLedgerId ?: defaultOriginLedgerId) == event.resolvedLedgerId(defaultOriginLedgerId)
        fun findInput(id: String) = submissionsByRequestId.values.firstOrNull { it.eventId == id && sameOrigin(it) }
        if (inputId != null) findInput(inputId)?.let { return it }

        // requestId is device-scoped on the server. A known, different input ID cannot belong
        // to this submission even if another paired device reused its request ID.
        event.causedByRequestId?.let(submissionsByRequestId::get)?.takeIf {
            (event.kind !in setOf("user_message", "followup") || it.eventId == event.id) &&
                (inputId == null || it.eventId == null || it.eventId == inputId) && sameOrigin(it)
        }?.let { return it }
        if (inputId != null || !event.causedByRequestId.isNullOrBlank()) return null

        fun afterPrefix(prefix: String) = event.id.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
        val legacyId = when (event.kind) {
            "user_message", "followup", "stop_requested" -> event.id
            "input_consumed" -> afterPrefix("consumed:")
            "input_cancelled" -> afterPrefix("cancelled:")
            "stop_too_late" -> afterPrefix("stop_too_late:")
            "assistant_reply" -> afterPrefix("reply:")?.substringBeforeLast(':')
            else -> null
        }
        return legacyId?.takeIf(String::isNotBlank)?.let(::findInput)
    }

    private suspend fun handleRequestFailure(
        requestId: String,
        error: Throwable,
        client: MacGatewayClient,
        generation: PollGeneration,
    ) {
        if (error is MacGatewayException.Unauthorized) {
            onUnauthorized(client)
            return
        }
        val pending = mutex.withLock {
            if (!isGenerationCurrentLocked(generation)) return
            val existing = submissionsByRequestId[requestId]
            if (existing?.eventId != null && (error is MacGatewayException.Unreachable || error is MacGatewayException.MutationUnconfirmed)) return
            if (existing != null) {
                val rejected = existing.backgroundContinuation && error.isDefiniteContinuationRejection()
                submissionsByRequestId[requestId] = existing.copy(
                    state = if (rejected) CloudInputDisposition.CANCELLED else existing.state,
                    error = error.message ?: error.javaClass.simpleName,
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
            lastError = error.message ?: error.javaClass.simpleName
            val snapshot = capturePersistLocked()
            publishLocked()
            snapshot
        }
        commitPersist(pending, immediate = true)
    }

    private fun isDurableBarrierEvent(event: CloudDialogueEvent): Boolean = when (event.kind) {
        "user_message",
        "followup",
        "stop_requested",
        "stop_too_late",
        "assistant_reply",
        "input_consumed",
        "input_cancelled",
        "task_result",
        PROACTIVE_MESSAGE_KIND,
        MESSAGE_REACTION_KIND,
        -> true
        else -> false
    }

    private fun trimBoundedSetsLocked() {
        while (seenEventIds.size > MAX_TRACKED_EVENT_IDS) {
            val first = seenEventIds.firstOrNull() ?: break
            seenEventIds.remove(first)
        }
        while (localEchoedEventIds.size > MAX_TRACKED_EVENT_IDS) {
            val first = localEchoedEventIds.firstOrNull() ?: break
            localEchoedEventIds.remove(first)
        }
        while (displayAnchorByMessageId.size > MAX_TRACKED_DISPLAY_ANCHORS) {
            val first = displayAnchorByMessageId.keys.firstOrNull() ?: break
            displayAnchorByMessageId.remove(first)
        }
        pruneSettledHistoryLocked()
    }

    /**
     * Prunes settled history beyond the replay window while strictly preserving every
     * unsettled, unconfirmed, or `outcomeUnknown` task/submission (and any submission or
     * topic mapping referenced by a protected task).
     */
    private fun pruneSettledHistoryLocked() {
        val protectedTaskIds = HashSet<String>()
        val protectedTaskTopics = HashSet<String>()
        tasksById.values.forEach { task ->
            val isProtected = task.active ||
                (task.outcomeUnknown && !task.outcomeUnknownAbandoned) ||
                task.workItemId == selectedFollowupWorkItemId
            if (isProtected) {
                protectedTaskIds.add(task.workItemId)
                if (task.topicId.isNotBlank()) {
                    protectedTaskTopics.add(task.topicId)
                }
            }
        }

        val protectedSubmissionIds = HashSet<String>()
        submissionsByRequestId.values.forEach { sub ->
            if (sub.backgroundContinuation && sub.eventId == null && sub.state == CloudInputDisposition.CANCELLED) return@forEach
            val isProtected = sub.state == CloudInputDisposition.RECEIVED ||
                !sub.receiptSyncedAfterConsumed ||
                sub.eventId == null ||
                sub.outcomeUnknown ||
                (sub.targetWorkItemId != null && sub.targetWorkItemId in protectedTaskIds) ||
                sub.workItemIds.any { it in protectedTaskIds } ||
                (!sub.topicId.isNullOrBlank() && sub.topicId in protectedTaskTopics)
            if (isProtected) {
                protectedSubmissionIds.add(sub.requestId)
                sub.targetWorkItemId?.takeIf { it.isNotBlank() }?.let(protectedTaskIds::add)
                sub.workItemIds.filter { it.isNotBlank() }.forEach(protectedTaskIds::add)
            }
        }

        if (maxSettledTasks >= 0) {
            val settledTasks = tasksById.values.filter { it.workItemId !in protectedTaskIds }
            val excessTasks = settledTasks.size - maxSettledTasks
            if (excessTasks > 0) {
                settledTasks
                    .sortedBy { it.updatedAtMs }
                    .take(excessTasks)
                    .forEach { tasksById.remove(it.workItemId) }
            }
        }

        if (maxSettledSubmissions >= 0) {
            val settledSubmissions = submissionsByRequestId.values.filter { it.requestId !in protectedSubmissionIds }
            val excessSubmissions = settledSubmissions.size - maxSettledSubmissions
            if (excessSubmissions > 0) {
                settledSubmissions
                    .sortedBy { it.updatedAtMs }
                    .take(excessSubmissions)
                    .forEach { submissionsByRequestId.remove(it.requestId) }
            }
        }

        if (maxTopicMappings >= 0 && topicToConversation.size > maxTopicMappings) {
            val referencedTopics = HashSet<String>()
            tasksById.values.forEach { if (it.topicId.isNotBlank()) referencedTopics.add(it.topicId) }
            submissionsByRequestId.values.forEach { sub ->
                sub.topicId?.takeIf { it.isNotBlank() }?.let(referencedTopics::add)
            }
            val removable = topicToConversation.keys.filter { it !in referencedTopics }
            var toRemove = topicToConversation.size - maxTopicMappings
            for (topic in removable) {
                if (toRemove <= 0) break
                topicToConversation.remove(topic)
                toRemove--
            }
        }
    }

    private fun clearSessionLocked() {
        gatewayId = ""
        deviceId = ""
        selectedFollowupWorkItemId = null
        cursor = 0L
        seenEventIds.clear()
        localEchoedEventIds.clear()
        topicToConversation.clear()
        tasksById.clear()
        submissionsByRequestId.clear()
        displayAnchorByMessageId.clear()
        privateCursors.clear()
        reactionCursors.clear()
        foldedReactions.clear()
        negotiatedFeatures = null
        recentlyAnimatedReactionKeys.clear()
        lastError = null
    }

    private fun capturePersistLocked(): PendingPersist? {
        trimBoundedSetsLocked()
        if (gatewayId.isBlank() || deviceId.isBlank()) return null
        val snapshot = CloudDialoguePersistedState(
            gatewayId = gatewayId,
            deviceId = deviceId,
            cursor = cursor,
            seenEventIds = seenEventIds.toList(),
            localEchoedEventIds = localEchoedEventIds.toList(),
            topicToConversation = topicToConversation.toMap(),
            tasks = tasksById.values.toList(),
            submissions = submissionsByRequestId.values.toList(),
            displayAnchorByMessageId = displayAnchorByMessageId.toMap(),
            foldedReactions = foldedReactions.values.toList(),
            privateCursors = privateCursors.toMap(),
            reactionCursors = reactionCursors.toMap(),
            negotiatedFeatures = negotiatedFeatures?.toList(),
            connectionGeneration = restoredGeneration,
        )
        val pending = PendingPersist(
            sessionEpoch = sessionEpoch.get(),
            revision = ++persistRevision,
            state = snapshot,
        )
        latestPendingPersist.set(pending)
        return pending
    }

    private suspend fun commitPersist(pending: PendingPersist?, immediate: Boolean) {
        if (pending == null) return
        if (immediate || persistCoalesceWindowMs <= 0L) {
            cancelCoalescedPersist()
            flushPendingPersist()
        } else {
            scheduleCoalescedPersist()
        }
    }

    private fun scheduleCoalescedPersist() {
        synchronized(coalesceLock) {
            if (coalesceTimerPending) return
            coalesceTimerPending = true
            coalesceJob = effectivePersistScope.launch {
                try {
                    delay(persistCoalesceWindowMs)
                } finally {
                    synchronized(coalesceLock) {
                        coalesceTimerPending = false
                    }
                }
                runCatching { flushPendingPersist() }
            }
        }
    }

    private fun cancelCoalescedPersist() {
        synchronized(coalesceLock) {
            coalesceTimerPending = false
            coalesceJob?.cancel()
            coalesceJob = null
        }
    }

    internal suspend fun flushPendingPersist() {
        persistWriteMutex.withLock {
            val candidate = latestPendingPersist.get() ?: return@withLock
            if (candidate.sessionEpoch != sessionEpoch.get()) return@withLock
            if (candidate.revision <= lastPersistedRevision) return@withLock
            persistState(candidate.state)
            lastPersistedRevision = candidate.revision
            latestPendingPersist.compareAndSet(candidate, null)
        }
    }

    private fun publishLocked() {
        onStateChanged(
            CloudDialogueUiState(
                enabled = enabled,
                activeConversationId = activeConversationId,
                cursor = cursor,
                selectedFollowupWorkItemId = selectedFollowupWorkItemId,
                tasks = tasksById.values.sortedByDescending { it.updatedAtMs },
                submissions = submissionsByRequestId.values.sortedByDescending { it.createdAtMs },
                lastError = lastError,
                negotiatedFeatures = negotiatedFeatures,
                recentlyAnimatedReactionKeys = recentlyAnimatedReactionKeys.toSet(),
            ),
        )
    }

    companion object {
        private const val MAX_TRACKED_EVENT_IDS = 1_000
        private const val MAX_TRACKED_DISPLAY_ANCHORS = 1_000
        private const val MAX_ANIMATED_REACTION_KEYS = 64
        private const val DEFAULT_PERSIST_COALESCE_WINDOW_MS = 300L
        private const val DEFAULT_MAX_SETTLED_TASKS = 100
        private const val DEFAULT_MAX_SETTLED_SUBMISSIONS = 200
        private const val DEFAULT_MAX_TOPIC_MAPPINGS = 200

        private fun normalizedTitle(raw: String?, fallback: String): String {
            val line = raw
                ?.lineSequence()
                ?.map { it.trim() }
                ?.firstOrNull { it.isNotEmpty() }
                ?.take(48)
            return if (!line.isNullOrBlank()) line else fallback
        }
    }
}
