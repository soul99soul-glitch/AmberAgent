package app.amber.feature.macgateway

import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
data class CrossDeviceTaskSnapshot(
    val callId: String? = null,
    val roundtripId: String? = null,
    val taskId: String? = null,
    val conversationId: String? = null,
    val originDeviceId: String? = null,
    val targetDeviceId: String? = null,
    val targetDeviceName: String? = null,
    val workItemId: String? = null,
    val status: String = "pending",
    val phase: String,
    val statusLine: String? = null,
    val startedAtMs: Long? = null,
    val updatedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val serverTimeMs: Long? = null,
    val durationMs: Long? = null,
    val revision: Long,
    val approvalId: String? = null,
    val steps: List<OrchestrationStepItem>? = null,
    val eventId: String? = null,
    val messageKind: String? = null,
    val scope: String? = null,
) {
    val id get() = callId ?: roundtripId
    val terminal get() = phase == "completed" || phase == "failed" || phase == "cancelled"
}

@Serializable
internal data class ActiveCrossDeviceTasks(
    val items: List<CrossDeviceTaskSnapshot>,
    val serverTimeMs: Long? = null,
)

private val technicalLabel = Regex(
    """(?i)[\r\n{}\[\]`$|;<>]|\w+_\w+|://|\b(?:bearer|password|token|api[- ]?key|query|sudo|curl|bash|zsh|sh|chmod|rm|ls|git|python3?|node|cat|grep|find|ssh|npm|cd)\b|(?:^|\s)(?:--?\w|[/~]|sk-)""",
)

private fun humanLabel(raw: String?): String? = raw?.trim()?.takeIf {
    it.isNotEmpty() && it.length <= 120 && !technicalLabel.containsMatchIn(it) &&
        CrossDeviceContinuityBuilder.redactCredentials(it) == it
}?.take(80)

data class CrossDeviceTask(
    val id: String,
    val conversationId: String,
    val targetDeviceId: String,
    val snapshot: CrossDeviceTaskSnapshot,
    val clockOffsetMs: Long,
    val decision: String? = null,
    val resumed: Boolean = false,
    // Local delivery ownership survives progress refreshes and expiry of the voice expectation.
    val rawDelivery: Boolean = false,
) {
    val signalId get() = "device-task:$id"
    val settled get() = snapshot.terminal && snapshot.status != "pending"
    val waiting get() = snapshot.phase == "waiting_approval" && decision == null
    private val deviceName get() = snapshot.targetDeviceName ?: "Mac"
    val line: String get() = when {
        snapshot.terminal && !settled -> "正在带回结果"
        decision == "approved" -> "已批准，等待 $deviceName 继续"
        decision == "denied" -> "已拒绝，等待 $deviceName 响应"
        decision != null -> "确认已结束，等待设备响应"
        resumed -> "$deviceName 正在继续处理"
        else -> snapshot.statusLine ?: when (snapshot.phase) {
            "queued" -> "等待接手"
            "waiting_approval" -> "正在等你确认"
            "completed" -> "已完成"
            "cancelled" -> "已取消"
            "failed" -> "任务未完成"
            else -> "正在处理任务"
        }
    }

    fun elapsedLabel(nowMs: Long): String {
        val start = snapshot.startedAtMs ?: return "等待接手"
        if (snapshot.phase == "queued") return "等待接手"
        val seconds = ((snapshot.finishedAtMs ?: (nowMs + clockOffsetMs)) - start).coerceAtLeast(0) / 1000
        val time = if (seconds >= 3600) {
            String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        } else String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
        return (if (waiting) "◷ " else "▸ ") + time
    }

    fun owns(item: PendingApprovalItem): Boolean =
        waiting && item.id.isNotBlank() && item.id == snapshot.approvalId && item.sourceDeviceId == targetDeviceId &&
            (item.originDeviceId == null || item.originDeviceId == snapshot.originDeviceId) &&
            (item.callId == null || item.callId == snapshot.callId) &&
            (item.roundtripId == null || item.roundtripId == snapshot.roundtripId) &&
            (item.originConversationId == null || conversationId.equals(item.originConversationId, true)) &&
            (item.workItemId == null || snapshot.workItemId == null || item.workItemId == snapshot.workItemId)

    fun approval(entries: List<CrossDeviceApprovalEntry>): CrossDeviceApprovalEntry? =
        entries.singleOrNull {
            it.slotRole == GatewayEndpointRole.CLOUD && it.item.kind == CrossDeviceWave2Contract.APPROVAL_KIND_TOOL &&
                owns(it.item)
        }

    fun decided(status: String): CrossDeviceTask = when (status) {
        "approved" -> copy(decision = "approved")
        "denied", "rejected" -> copy(decision = "denied")
        "expired", "cancelled", "already_resolved" -> copy(decision = status)
        else -> this
    }
}

internal fun Collection<CrossDeviceTask>.tasksForChat(conversationId: String): List<CrossDeviceTask> =
    filter { !it.settled && it.conversationId.equals(conversationId, true) }
        .sortedWith(compareByDescending<CrossDeviceTask> { it.waiting }.thenBy { it.id })

// Executor session IDs and legacy conversationId are not proof of origin. Linked tool approvals
// belong exclusively to the task panel. Keep ask_user on the existing answer-capable surface.
internal fun CrossDeviceApprovalEntry.belongsInChat(
    conversationId: String,
    localDeviceId: String?,
    tasks: Collection<CrossDeviceTask>,
): Boolean {
    if (slotRole != GatewayEndpointRole.CLOUD || localDeviceId.isNullOrBlank() ||
        item.sourceDeviceId.isNullOrBlank() || item.sourceDeviceId == localDeviceId ||
        item.originDeviceId != null && item.originDeviceId != localDeviceId
    ) return false
    val linked = tasks.firstOrNull { it.snapshot.approvalId == item.id }
    if (linked != null) return item.isAskUser && linked.owns(item) && linked.conversationId.equals(conversationId, true)
    return item.callId == null && item.roundtripId == null && item.originDeviceId == localDeviceId &&
        item.originConversationId.equals(conversationId, true)
}

internal fun CrossDeviceTaskSnapshot.mergeTask(
    prior: CrossDeviceTask?,
    localDeviceId: String,
    nowMs: Long,
): CrossDeviceTask? {
    val key = id?.takeIf { it.isNotBlank() } ?: return null
    if (taskId != null && taskId != key || originDeviceId != null && originDeviceId != localDeviceId) return null
    if (!terminal && phase !in setOf("queued", "running", "waiting_approval")) return null
    if (prior != null) {
        val old = prior.snapshot
        if (prior.id != key || prior.settled || old.callId != callId || old.originDeviceId != localDeviceId) return null
        if (old.roundtripId != null && roundtripId != null && old.roundtripId != roundtripId) return null
        if (revision < old.revision || old.terminal && !terminal) return null
        if (revision == old.revision && (phase != old.phase || approvalId != old.approvalId)) return null
    }
    val old = prior?.snapshot
    val owner = prior?.conversationId ?: conversationId?.takeIf { it.isNotBlank() } ?: return null
    val target = prior?.targetDeviceId ?: targetDeviceId?.takeIf { it.isNotBlank() } ?: return null
    if (conversationId != null && !owner.equals(conversationId, true) ||
        targetDeviceId != null && targetDeviceId != target || target == localDeviceId) return null
    val sample = serverTimeMs?.takeIf { it > (old?.serverTimeMs ?: 0) }
    val offset = sample?.minus(nowMs) ?: prior?.clockOffsetMs ?: 0L
    val start = startedAtMs ?: old?.startedAtMs
    val end = if (terminal) finishedAtMs ?: old?.finishedAtMs ?: start?.let { durationMs?.plus(it) }
        ?: updatedAtMs ?: (nowMs + offset) else null
    val next = copy(
        conversationId = owner, originDeviceId = localDeviceId, targetDeviceId = target,
        roundtripId = roundtripId ?: old?.roundtripId, workItemId = workItemId ?: old?.workItemId,
        targetDeviceName = humanLabel(targetDeviceName) ?: old?.targetDeviceName,
        startedAtMs = start, finishedAtMs = end, serverTimeMs = sample ?: old?.serverTimeMs,
        statusLine = humanLabel(statusLine),
        steps = steps?.distinctBy { it.stepId }?.mapIndexed { index, step ->
            step.copy(title = humanLabel(step.title) ?: "步骤 ${index + 1}")
        } ?: old?.steps,
    )
    return CrossDeviceTask(
        key, owner, target, next, offset,
        decision = prior?.decision?.takeIf { phase == "waiting_approval" && approvalId == old?.approvalId },
        resumed = phase == "running" && (old?.phase == "waiting_approval" ||
            prior?.resumed == true && revision == old?.revision),
    )
}
