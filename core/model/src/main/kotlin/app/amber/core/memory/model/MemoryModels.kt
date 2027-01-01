package app.amber.core.memory.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import app.amber.ai.core.ReasoningLevel
import kotlin.uuid.Uuid

// MemoryScope and MemoryKind moved to app.amber.core.model.MemoryEnums so
// :core:model can be physically extracted without pulling memory subsystem.
typealias MemoryScope = app.amber.core.model.MemoryScope
typealias MemoryKind = app.amber.core.model.MemoryKind

@Serializable
enum class MemoryCandidateStatus(val wireName: String) {
    @SerialName("pending")
    PENDING("pending"),

    @SerialName("accepted")
    ACCEPTED("accepted"),

    @SerialName("ignored")
    IGNORED("ignored"),

    @SerialName("filtered")
    FILTERED("filtered");

    companion object {
        fun fromWireName(value: String?): MemoryCandidateStatus =
            entries.firstOrNull { it.wireName == value } ?: PENDING
    }
}

@Serializable
enum class MemoryEventType(val wireName: String) {
    @SerialName("extraction_started")
    EXTRACTION_STARTED("extraction_started"),

    @SerialName("extraction_skipped")
    EXTRACTION_SKIPPED("extraction_skipped"),

    @SerialName("candidate_created")
    CANDIDATE_CREATED("candidate_created"),

    @SerialName("candidate_accepted")
    CANDIDATE_ACCEPTED("candidate_accepted"),

    @SerialName("candidate_ignored")
    CANDIDATE_IGNORED("candidate_ignored"),

    @SerialName("memory_created")
    MEMORY_CREATED("memory_created"),

    @SerialName("durable_memory_created")
    DURABLE_MEMORY_CREATED("durable_memory_created"),

    @SerialName("memory_updated")
    MEMORY_UPDATED("memory_updated"),

    @SerialName("memory_archived")
    MEMORY_ARCHIVED("memory_archived"),

    @SerialName("memory_expired")
    MEMORY_EXPIRED("memory_expired"),

    @SerialName("extraction_failed")
    EXTRACTION_FAILED("extraction_failed"),

    @SerialName("dream_planned")
    DREAM_PLANNED("dream_planned"),

    @SerialName("dream_applied")
    DREAM_APPLIED("dream_applied"),

    @SerialName("dream_failed")
    DREAM_FAILED("dream_failed");
}

@Serializable
data class MemoryRecord(
    val id: Int,
    val content: String,
    val scope: MemoryScope,
    val kind: MemoryKind,
    val assistantId: String,
    val sourceConversationId: String? = null,
    val sourceMessageIds: List<String> = emptyList(),
    val supersedesIds: List<Int> = emptyList(),
    val expiresAt: Long? = null,
    val confidence: Float = 1f,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val lastUsedAt: Long? = null,
    /** Topic display title; set only when kind == TOPIC. */
    val topicTitle: String? = null,
    /** Member memory ids grouped by this topic; set only when kind == TOPIC. */
    val memberIds: List<Int> = emptyList(),
    /** P2-06: compare-and-set revision; edit/delete bind to the approved revision. */
    val revision: Long = 1,
    /** P2-06: run that triggered this write (pollution auditing). */
    val sourceRunId: String? = null,
    /** P2-06: write path ("tool" | "auto_extraction" | ...). */
    val sourceTrigger: String? = null,
    /**
     * Reinforcement counter: incremented each time the record is surfaced by
     * recall or re-confirmed by extraction. Promotion to long_term requires
     * [useCount] >= 2 so a single accidental recall cannot immortalize a
     * short-term record.
     */
    val useCount: Int = 0,
    /** C-MEM-V1: globally stable UUID assigned for cloud memory sync. */
    val uid: String? = null,
    /** C-MEM-V1: last cloud-assigned monotonic revision (never reused for local CAS revision). */
    val syncedRev: Long = 0L,
    /** C-MEM-V1: true when local changes are pending push to cloud. */
    val dirty: Boolean = false,
    /** C-MEM-V1: keep on this device only and exclude from cloud sync. */
    val localOnly: Boolean = false,
    /** C-MEM-V1: soft-delete tombstone persisted until confirmed and purged. */
    val deleted: Boolean = false,
    val originDeviceId: String? = null,
    val originDeviceName: String? = null,
)

@Serializable
data class MemoryCandidate(
    val id: String = Uuid.random().toString(),
    val content: String,
    val scope: MemoryScope,
    val kind: MemoryKind,
    val sourceConversationId: String? = null,
    val sourceMessageIds: List<String> = emptyList(),
    val expiresAt: Long? = null,
    val confidence: Float = 0.5f,
    val reason: String = "",
    val sensitive: Boolean = false,
    val status: MemoryCandidateStatus = MemoryCandidateStatus.PENDING,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
)

@Serializable
data class MemoryEvent(
    val id: String = Uuid.random().toString(),
    val type: MemoryEventType,
    val conversationId: String? = null,
    val memoryId: Int? = null,
    val candidateId: String? = null,
    val modelId: String? = null,
    val message: String = "",
    val durationMs: Long? = null,
    val messageCount: Int? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class MemoryRecallSetting(
    val maxItems: Int = 12,
    val maxPromptChars: Int = 2_000,
    val debug: Boolean = false,
    val residentBudget: Int = ResidentMemoryBudget.DEFAULT,
    val residentBudgetLocked: Boolean = false,
) {
    val effectiveResidentBudget: Int
        get() = residentBudget.takeIf { it in ResidentMemoryBudget.range } ?: ResidentMemoryBudget.DEFAULT
}

object ResidentMemoryBudget {
    const val DEFAULT = 4_000
    val range = 2_000..12_000
    val presets = listOf(2_000, DEFAULT, 8_000)
}

@Serializable
data class MemoryWorkerSetting(
    val enabled: Boolean = true,
    val modelId: Uuid = Uuid.parse("b7055fb4-39f9-4042-a88a-0d80ed76cf08"),
    val followCompressModel: Boolean = true,
    val daydreamModelId: Uuid = Uuid.parse("b7055fb4-39f9-4042-a88a-0d80ed76cf08"),
    val daydreamFollowCompressModel: Boolean = true,
    val daydreamReasoningLevel: ReasoningLevel = ReasoningLevel.HIGH,
    val extractionEnabled: Boolean = true,
    val dreamMaintenanceEnabled: Boolean = true,
    val dreamModelEnabled: Boolean = false,
    // Deterministic maintenance output (exact-duplicate merges, expired
    // archives, low-value candidate ignores, conservative promotes) applies
    // without review; model-produced plans still require confirmation.
    val autoApplyMaintenance: Boolean = true,
    // Legacy alias from the old Daydream switch. Settings decode migrates this
    // into dreamModelEnabled and keeps this false on newly written settings.
    val dreamEnabled: Boolean = false,
    val runOnlyOnIdle: Boolean = true,
    val runOnlyOnCharging: Boolean = true,
    val maxDailyRuns: Int = 8,
    val dreamMaxDailyRuns: Int = 1,
    val timeoutMs: Long = 120_000L,
)
