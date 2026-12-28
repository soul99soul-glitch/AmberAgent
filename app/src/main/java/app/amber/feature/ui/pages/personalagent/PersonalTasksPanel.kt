package app.amber.feature.ui.pages.personalagent

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.amber.agent.R
import app.amber.core.service.sanitizeSingleLineStatusText
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.macgateway.CenterEntry
import app.amber.feature.macgateway.CloudTaskSession
import app.amber.feature.todo.PersonalTodoItem
import app.amber.feature.todo.PersonalTodoKind
import app.amber.feature.todo.PersonalTodoState
import app.amber.feature.todo.PersonalTodoStore
import app.amber.feature.ui.components.ai.SubAgentDockStatus
import app.amber.feature.ui.components.ai.SubAgentDockTask
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Lightbulb
import com.composables.icons.lucide.ListChecks
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pin
import com.composables.icons.lucide.Trash2
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val RECENT_DONE_COMPACT_LIMIT = 5

private val COLLAPSE_WHITESPACE_PATTERN = Regex("\\s+")
private val RUNNING_TASK_OUTCOMES = setOf("queued", "running", "paused")
private val FAILED_TASK_OUTCOMES = setOf("failed", "interrupted")
private val UUID_PATTERN = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
)
private val UUID_INLINE_PATTERN = Regex(
    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
)
private val INTERNAL_ID_PATTERN = Regex(
    "^(?:work|task|run|conv|msg|subagent)[_:-][a-zA-Z0-9_-]{6,}$",
    RegexOption.IGNORE_CASE,
)
private val PLACEHOLDER_TITLES = setOf(
    "生成回复",
    "generate reply",
    "generating reply",
    "generation",
    "reply",
)
private val RAW_DEBUG_NOISE_TOKENS = listOf(
    "socket timeout",
    "timeout has expired",
    "[url=",
    "http://",
    "https://",
    "exception",
    "stacktrace",
    "generation ·",
    "terminal ·",
    "cleanup",
    "可取消:",
    "可取消：",
    "java.",
    "kotlin.",
    "kotlinx.",
)

internal enum class TaskInboxEntryKind {
    PERSONAL_TODO,
    PERSONAL_SUGGESTION,
    PERSONAL_DONE,
    CLOUD_TASK,
    MAC_TASK,
    LOCAL_TASK,
    SUB_AGENT_TASK,
}

internal enum class TaskInboxStatusTone {
    NEUTRAL,
    RUNNING,
    ATTENTION,
    FAILED,
    DONE,
}

@Immutable
internal data class TaskInboxEntry(
    val id: String,
    val rawId: String,
    val kind: TaskInboxEntryKind,
    val title: String,
    val subtitle: String? = null,
    val statusBadge: String? = null,
    val statusTone: TaskInboxStatusTone = TaskInboxStatusTone.NEUTRAL,
    val sourceLabel: String? = null,
    val conversationId: String? = null,
    val pinned: Boolean = false,
    val completed: Boolean = false,
    val canToggleComplete: Boolean = true,
    val sortTimestampMs: Long = 0L,
    val todoItem: PersonalTodoItem? = null,
) {
    val isExternal: Boolean
        get() = kind == TaskInboxEntryKind.CLOUD_TASK ||
            kind == TaskInboxEntryKind.MAC_TASK ||
            kind == TaskInboxEntryKind.LOCAL_TASK ||
            kind == TaskInboxEntryKind.SUB_AGENT_TASK
}

@Immutable
internal data class TaskInboxProjection(
    val activeItems: List<TaskInboxEntry> = emptyList(),
    val suggestedItems: List<TaskInboxEntry> = emptyList(),
    val recentDoneItems: List<TaskInboxEntry> = emptyList(),
    val badgeCount: Int = 0,
    val completedExternalIdsInView: Set<String> = emptySet(),
) {
    val isEmpty: Boolean
        get() = activeItems.isEmpty() && suggestedItems.isEmpty() && recentDoneItems.isEmpty()
}

internal fun isPlaceholderTaskTitle(raw: String?): Boolean {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return true
    if (trimmed.lowercase() in PLACEHOLDER_TITLES) return true
    if (UUID_PATTERN.matches(trimmed)) return true
    if (INTERNAL_ID_PATTERN.matches(trimmed)) return true
    return false
}

internal fun sanitizeExternalDisplayText(raw: String?, maxLength: Int = 96): String? {
    val collapsed = raw?.trim()?.replace(COLLAPSE_WHITESPACE_PATTERN, " ")?.takeIf { it.isNotEmpty() } ?: return null
    val lower = collapsed.lowercase()
    if (RAW_DEBUG_NOISE_TOKENS.any { lower.contains(it) }) return null
    if (UUID_INLINE_PATTERN.containsMatchIn(collapsed)) return null
    val sanitizedStatus = sanitizeSingleLineStatusText(collapsed) ?: return null
    return if (sanitizedStatus.length <= maxLength) {
        sanitizedStatus
    } else {
        sanitizedStatus.take(maxLength - 1).trimEnd() + "…"
    }
}

internal fun resolveReadableConversationSource(
    conversationId: String?,
    mainConversationId: String,
    specialistBots: List<SpecialistBot>,
    fallbackLabel: String? = null,
): String? {
    val cleanConvId = conversationId?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanConvId != null) {
        specialistBots.firstOrNull { it.conversationId == cleanConvId }?.let { return it.name }
        if (mainConversationId.isNotBlank() && cleanConvId == mainConversationId) {
            return "主对话"
        }
    }
    return fallbackLabel?.trim()?.takeIf { it.isNotEmpty() && !isPlaceholderTaskTitle(it) }
}

private fun String?.validConversationIdOrNull(): String? {
    val clean = this?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (runCatching { Uuid.parse(clean) }.isSuccess) clean else null
}

/**
 * Shared projection powering both the Tasks panel (3-section inbox + recap) and the bottom bar
 * Tasks badge count so swiping left to dismiss or checking off residual failed tasks immediately
 * updates the badge and persists across restarts.
 */
internal fun buildTaskInboxProjection(
    todoState: PersonalTodoState,
    cloudTasks: List<CloudTaskSession>,
    macTasks: List<CloudTaskSession>,
    localTasks: List<CloudTaskSession>,
    subAgentTasks: List<SubAgentDockTask>,
    mainConversationId: String = "",
    specialistBots: List<SpecialistBot> = emptyList(),
): TaskInboxProjection {
    val activeList = mutableListOf<TaskInboxEntry>()
    val suggestedList = mutableListOf<TaskInboxEntry>()
    val doneList = mutableListOf<TaskInboxEntry>()
    val completedExternalIds = LinkedHashSet<String>()
    var badgeCount = 0

    // 1. Personal todos, proactive suggestions, and recorded recap items.
    todoState.items.forEach { item ->
        if (item.archived) return@forEach
        if (isPlaceholderTaskTitle(item.title)) return@forEach
        val validConvId = item.conversationId.validConversationIdOrNull()
        val resolvedSource = resolveReadableConversationSource(
            conversationId = validConvId,
            mainConversationId = mainConversationId,
            specialistBots = specialistBots,
            fallbackLabel = item.sourceLabel,
        )
        when {
            item.isDoneBucket -> {
                val summary = item.resultSummary.ifBlank { item.note }.trim().takeIf { it.isNotEmpty() }
                doneList += TaskInboxEntry(
                    id = "todo:${item.id}",
                    rawId = item.id,
                    kind = TaskInboxEntryKind.PERSONAL_DONE,
                    title = item.title,
                    subtitle = summary,
                    statusTone = TaskInboxStatusTone.DONE,
                    sourceLabel = resolvedSource,
                    conversationId = validConvId,
                    pinned = item.pinned,
                    completed = true,
                    canToggleComplete = true,
                    sortTimestampMs = item.completedAtMs ?: item.updatedAtMs,
                    todoItem = item,
                )
            }
            item.kind == PersonalTodoKind.SUGGESTED -> {
                suggestedList += TaskInboxEntry(
                    id = "todo:${item.id}",
                    rawId = item.id,
                    kind = TaskInboxEntryKind.PERSONAL_SUGGESTION,
                    title = item.title,
                    subtitle = item.note.trim().takeIf { it.isNotEmpty() },
                    statusTone = TaskInboxStatusTone.NEUTRAL,
                    sourceLabel = resolvedSource,
                    conversationId = validConvId,
                    pinned = item.pinned,
                    completed = false,
                    canToggleComplete = true,
                    sortTimestampMs = item.updatedAtMs,
                    todoItem = item,
                )
            }
            else -> {
                activeList += TaskInboxEntry(
                    id = "todo:${item.id}",
                    rawId = item.id,
                    kind = TaskInboxEntryKind.PERSONAL_TODO,
                    title = item.title,
                    subtitle = item.note.trim().takeIf { it.isNotEmpty() },
                    statusTone = TaskInboxStatusTone.NEUTRAL,
                    sourceLabel = resolvedSource,
                    conversationId = validConvId,
                    pinned = item.pinned,
                    completed = false,
                    canToggleComplete = true,
                    sortTimestampMs = item.updatedAtMs,
                    todoItem = item,
                )
            }
        }
    }

    // 2. External Cloud / Mac / Local Async delegated tasks.
    fun ingestSessionTasks(
        tasks: List<CloudTaskSession>,
        entryKind: TaskInboxEntryKind,
        endpointLabel: String,
        externalIdFor: (CloudTaskSession) -> String,
    ) {
        tasks.forEach { task ->
            val extId = externalIdFor(task)
            if (extId in todoState.dismissedExternalIds) return@forEach
            if (isPlaceholderTaskTitle(task.title)) return@forEach

            val outcomeLower = task.outcome?.trim()?.lowercase()
            if (!task.active && outcomeLower == "cancelled") return@forEach

            val isRunning = task.active || outcomeLower in RUNNING_TASK_OUTCOMES
            val isBlocked = !isRunning && outcomeLower == "blocked"
            val isFailed = !isRunning && (
                outcomeLower in FAILED_TASK_OUTCOMES ||
                    (task.outcomeUnknown && !task.outcomeUnknownAbandoned)
                )
            val isNaturallyCompleted = !isRunning && !isBlocked && !isFailed
            val isUserCompleted = extId in todoState.completedExternalIds
            val isCompleted = isNaturallyCompleted || isUserCompleted
            val isPinned = extId in todoState.pinnedExternalIds

            val validConvId = task.conversationId.validConversationIdOrNull()
            val convLabel = resolveReadableConversationSource(
                conversationId = validConvId,
                mainConversationId = mainConversationId,
                specialistBots = specialistBots,
                fallbackLabel = null,
            )
            val sourceLabel = when {
                convLabel != null && convLabel != "主对话" -> convLabel
                else -> endpointLabel
            }

            if (isCompleted) {
                completedExternalIds += extId
                val cleanResult = sanitizeExternalDisplayText(task.resultText)
                doneList += TaskInboxEntry(
                    id = extId,
                    rawId = extId,
                    kind = entryKind,
                    title = task.title.trim(),
                    subtitle = cleanResult,
                    statusTone = TaskInboxStatusTone.DONE,
                    sourceLabel = sourceLabel,
                    conversationId = validConvId,
                    pinned = isPinned,
                    completed = true,
                    canToggleComplete = !isNaturallyCompleted,
                    sortTimestampMs = task.updatedAtMs,
                )
            } else {
                badgeCount++
                val (badge, tone, subtitle) = when {
                    isFailed -> Triple(
                        "未能完成",
                        TaskInboxStatusTone.FAILED,
                        "未能完成 · 可点此查看或左滑清理",
                    )
                    isBlocked -> Triple(
                        "待确认",
                        TaskInboxStatusTone.ATTENTION,
                        "等你确认一下 · 点此查看",
                    )
                    else -> Triple(
                        "进行中",
                        TaskInboxStatusTone.RUNNING,
                        sanitizeExternalDisplayText(task.progressText) ?: "正在处理中…",
                    )
                }
                activeList += TaskInboxEntry(
                    id = extId,
                    rawId = extId,
                    kind = entryKind,
                    title = task.title.trim(),
                    subtitle = subtitle,
                    statusBadge = badge,
                    statusTone = tone,
                    sourceLabel = sourceLabel,
                    conversationId = validConvId,
                    pinned = isPinned,
                    completed = false,
                    canToggleComplete = true,
                    sortTimestampMs = task.updatedAtMs,
                )
            }
        }
    }

    ingestSessionTasks(cloudTasks, TaskInboxEntryKind.CLOUD_TASK, "云端") {
        PersonalTodoStore.cloudExternalId(it.workItemId)
    }
    ingestSessionTasks(macTasks, TaskInboxEntryKind.MAC_TASK, "Mac") {
        PersonalTodoStore.macExternalId(it.workItemId)
    }
    ingestSessionTasks(localTasks, TaskInboxEntryKind.LOCAL_TASK, "本机") {
        PersonalTodoStore.localExternalId(it.workItemId)
    }

    // 3. Sub-agent tasks.
    subAgentTasks.forEach { task ->
        val extId = PersonalTodoStore.subAgentExternalId(task.key.taskId, task.key.createdAtMs)
        if (extId in todoState.dismissedExternalIds) return@forEach
        if (isPlaceholderTaskTitle(task.title)) return@forEach
        if (task.status == SubAgentDockStatus.CANCELLED) return@forEach

        val isRunning = task.status.keepsDockVisible
        val isBlocked = task.status == SubAgentDockStatus.APPROVAL_REQUIRED
        val isFailed = task.status == SubAgentDockStatus.FAILED ||
            task.status == SubAgentDockStatus.TIMED_OUT ||
            task.status == SubAgentDockStatus.INTERRUPTED
        val isNaturallyCompleted = task.status == SubAgentDockStatus.COMPLETED
        val isCompleted = isNaturallyCompleted || extId in todoState.completedExternalIds
        val isPinned = extId in todoState.pinnedExternalIds
        val validConvId = task.sourceConversationId?.toString()
        val convLabel = resolveReadableConversationSource(
            conversationId = validConvId,
            mainConversationId = mainConversationId,
            specialistBots = specialistBots,
            fallbackLabel = null,
        )
        val sourceLabel = if (convLabel != null && convLabel != "主对话") "$convLabel · 子代理" else "子代理"
        val ts = task.finishedAtMs ?: task.startedAtMs

        if (isCompleted) {
            completedExternalIds += extId
            doneList += TaskInboxEntry(
                id = extId,
                rawId = extId,
                kind = TaskInboxEntryKind.SUB_AGENT_TASK,
                title = task.title.trim(),
                subtitle = null,
                statusTone = TaskInboxStatusTone.DONE,
                sourceLabel = sourceLabel,
                conversationId = validConvId,
                pinned = isPinned,
                completed = true,
                canToggleComplete = !isNaturallyCompleted,
                sortTimestampMs = ts,
            )
        } else {
            badgeCount++
            val (badge, tone, subtitle) = when {
                isFailed -> Triple(
                    "未能完成",
                    TaskInboxStatusTone.FAILED,
                    "未能完成 · 可点此查看或左滑清理",
                )
                isBlocked -> Triple(
                    "待确认",
                    TaskInboxStatusTone.ATTENTION,
                    "等你确认一下 · 点此查看",
                )
                else -> Triple(
                    "进行中",
                    TaskInboxStatusTone.RUNNING,
                    "正在处理中…",
                )
            }
            activeList += TaskInboxEntry(
                id = extId,
                rawId = extId,
                kind = TaskInboxEntryKind.SUB_AGENT_TASK,
                title = task.title.trim(),
                subtitle = subtitle,
                statusBadge = badge,
                statusTone = tone,
                sourceLabel = sourceLabel,
                conversationId = validConvId,
                pinned = isPinned,
                completed = false,
                canToggleComplete = true,
                sortTimestampMs = ts,
            )
        }
    }

    val comparator = compareByDescending<TaskInboxEntry> { it.pinned }
        .thenByDescending { it.sortTimestampMs }

    return TaskInboxProjection(
        activeItems = activeList.sortedWith(comparator),
        suggestedItems = suggestedList.sortedWith(comparator),
        recentDoneItems = doneList.sortedWith(comparator),
        badgeCount = badgeCount,
        completedExternalIdsInView = completedExternalIds,
    )
}

internal data class TaskBadgeTodoMask(
    val dismissedExternalIds: Set<String>,
    val completedExternalIds: Set<String>,
)

internal data class TaskBadgeSessionKey(
    val workItemId: String,
    val title: String,
    val active: Boolean,
    val outcome: String?,
    val outcomeUnknown: Boolean,
    val outcomeUnknownAbandoned: Boolean,
)

internal data class TaskBadgeSubAgentKey(
    val taskId: String,
    val createdAtMs: Long,
    val title: String,
    val status: SubAgentDockStatus,
)

internal fun CloudTaskSession.toTaskBadgeKey(): TaskBadgeSessionKey = TaskBadgeSessionKey(
    workItemId = workItemId,
    title = title,
    active = active,
    outcome = outcome,
    outcomeUnknown = outcomeUnknown,
    outcomeUnknownAbandoned = outcomeUnknownAbandoned,
)

internal fun SubAgentDockTask.toTaskBadgeKey(): TaskBadgeSubAgentKey = TaskBadgeSubAgentKey(
    taskId = key.taskId,
    createdAtMs = key.createdAtMs,
    title = title,
    status = status,
)

private fun isExternalSessionTaskCountedInBadge(
    extId: String,
    title: String,
    active: Boolean,
    outcome: String?,
    outcomeUnknown: Boolean,
    outcomeUnknownAbandoned: Boolean,
    dismissedExternalIds: Set<String>,
    completedExternalIds: Set<String>,
): Boolean {
    if (extId in dismissedExternalIds) return false
    if (extId in completedExternalIds) return false
    if (isPlaceholderTaskTitle(title)) return false
    val outcomeLower = outcome?.trim()?.lowercase()
    if (!active && outcomeLower == "cancelled") return false
    val isRunning = active || outcomeLower in RUNNING_TASK_OUTCOMES
    val isBlocked = !isRunning && outcomeLower == "blocked"
    val isFailed = !isRunning && (
        outcomeLower in FAILED_TASK_OUTCOMES ||
            (outcomeUnknown && !outcomeUnknownAbandoned)
        )
    return isRunning || isBlocked || isFailed
}

private fun isSubAgentTaskCountedInBadge(
    extId: String,
    title: String,
    status: SubAgentDockStatus,
    dismissedExternalIds: Set<String>,
    completedExternalIds: Set<String>,
): Boolean {
    if (status == SubAgentDockStatus.CANCELLED || status == SubAgentDockStatus.COMPLETED) return false
    if (extId in dismissedExternalIds) return false
    if (extId in completedExternalIds) return false
    if (isPlaceholderTaskTitle(title)) return false
    return true
}

internal fun computeTaskInboxBadgeCountFromKeys(
    todoMask: TaskBadgeTodoMask,
    cloudTasks: List<TaskBadgeSessionKey>,
    macTasks: List<TaskBadgeSessionKey>,
    localTasks: List<TaskBadgeSessionKey>,
    subAgentTasks: List<TaskBadgeSubAgentKey>,
    collaboration: List<CenterEntry> = emptyList(),
): Int {
    val dismissed = todoMask.dismissedExternalIds
    val completed = todoMask.completedExternalIds
    var badgeCount = 0
    val countedCloud = mutableSetOf<String>()
    val countedMac = mutableSetOf<String>()
    for (task in cloudTasks) {
        if (isExternalSessionTaskCountedInBadge(
                extId = PersonalTodoStore.cloudExternalId(task.workItemId),
                title = task.title,
                active = task.active,
                outcome = task.outcome,
                outcomeUnknown = task.outcomeUnknown,
                outcomeUnknownAbandoned = task.outcomeUnknownAbandoned,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            countedCloud.add(task.workItemId)
            badgeCount++
        }
    }
    for (task in macTasks) {
        if (isExternalSessionTaskCountedInBadge(
                extId = PersonalTodoStore.macExternalId(task.workItemId),
                title = task.title,
                active = task.active,
                outcome = task.outcome,
                outcomeUnknown = task.outcomeUnknown,
                outcomeUnknownAbandoned = task.outcomeUnknownAbandoned,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            countedMac.add(task.workItemId)
            badgeCount++
        }
    }
    for (task in localTasks) {
        if (isExternalSessionTaskCountedInBadge(
                extId = PersonalTodoStore.localExternalId(task.workItemId),
                title = task.title,
                active = task.active,
                outcome = task.outcome,
                outcomeUnknown = task.outcomeUnknown,
                outcomeUnknownAbandoned = task.outcomeUnknownAbandoned,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            badgeCount++
        }
    }
    for (task in subAgentTasks) {
        if (isSubAgentTaskCountedInBadge(
                extId = PersonalTodoStore.subAgentExternalId(task.taskId, task.createdAtMs),
                title = task.title,
                status = task.status,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            badgeCount++
        }
    }
    for (entry in collaboration) {
        val counted = if (entry.realm == "cloud") countedCloud else countedMac
        if (entry.needsAttention && entry.taskId !in counted && entry.branches.none { it.workItemId in counted }) {
            badgeCount++
        }
    }
    return badgeCount
}

/**
 * Lightweight pure-counting fast path for the Tasks badge that skips [TaskInboxEntry] allocation,
 * text sanitization, UUID parsing, and 3x sorting while staying 100% consistent with
 * [buildTaskInboxProjection].
 */
internal fun computeTaskInboxBadgeCount(
    todoState: PersonalTodoState,
    cloudTasks: List<CloudTaskSession>,
    macTasks: List<CloudTaskSession>,
    localTasks: List<CloudTaskSession>,
    subAgentTasks: List<SubAgentDockTask>,
): Int {
    val dismissed = todoState.dismissedExternalIds
    val completed = todoState.completedExternalIds
    var badgeCount = 0
    for (task in cloudTasks) {
        if (isExternalSessionTaskCountedInBadge(
                extId = PersonalTodoStore.cloudExternalId(task.workItemId),
                title = task.title,
                active = task.active,
                outcome = task.outcome,
                outcomeUnknown = task.outcomeUnknown,
                outcomeUnknownAbandoned = task.outcomeUnknownAbandoned,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            badgeCount++
        }
    }
    for (task in macTasks) {
        if (isExternalSessionTaskCountedInBadge(
                extId = PersonalTodoStore.macExternalId(task.workItemId),
                title = task.title,
                active = task.active,
                outcome = task.outcome,
                outcomeUnknown = task.outcomeUnknown,
                outcomeUnknownAbandoned = task.outcomeUnknownAbandoned,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            badgeCount++
        }
    }
    for (task in localTasks) {
        if (isExternalSessionTaskCountedInBadge(
                extId = PersonalTodoStore.localExternalId(task.workItemId),
                title = task.title,
                active = task.active,
                outcome = task.outcome,
                outcomeUnknown = task.outcomeUnknown,
                outcomeUnknownAbandoned = task.outcomeUnknownAbandoned,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            badgeCount++
        }
    }
    for (task in subAgentTasks) {
        if (isSubAgentTaskCountedInBadge(
                extId = PersonalTodoStore.subAgentExternalId(task.key.taskId, task.key.createdAtMs),
                title = task.title,
                status = task.status,
                dismissedExternalIds = dismissed,
                completedExternalIds = completed,
            )
        ) {
            badgeCount++
        }
    }
    return badgeCount
}

internal fun alignToMinuteMs(timestampMs: Long): Long = (timestampMs / 60_000L) * 60_000L

@Composable
internal fun rememberMinuteAlignedNowMs(enabled: Boolean = true): Long {
    val lifecycleOwner = LocalLifecycleOwner.current
    var minuteEpochMs by remember { mutableLongStateOf(alignToMinuteMs(System.currentTimeMillis())) }
    if (enabled) {
        LaunchedEffect(lifecycleOwner) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val now = System.currentTimeMillis()
                    val aligned = alignToMinuteMs(now)
                    if (aligned != minuteEpochMs) {
                        minuteEpochMs = aligned
                    }
                    val nextMinuteDelayMs = (60_000L - (now % 60_000L)).coerceAtLeast(1_000L)
                    delay(nextMinuteDelayMs)
                }
            }
        }
    }
    return minuteEpochMs
}

internal fun formatRelativeTaskTime(
    timestampMs: Long,
    nowMs: Long = System.currentTimeMillis(),
): String {
    if (timestampMs <= 0L) return ""
    val diff = (nowMs - timestampMs).coerceAtLeast(0L)
    return when {
        diff < 60_000L -> "刚刚"
        diff < 3_600_000L -> "${diff / 60_000L} 分钟前"
        diff < 86_400_000L -> "${diff / 3_600_000L} 小时前"
        diff < 172_800_000L -> "昨天"
        diff < 7 * 86_400_000L -> "${diff / 86_400_000L} 天前"
        else -> {
            val zdt = Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault())
            "${zdt.monthValue}/${zdt.dayOfMonth}"
        }
    }
}

/**
 * Pure presentation composable for the redesigned Tasks tab ("行动收件箱 + 回顾视图"):
 * 1. 进行中与待办 (active external runs + active to-dos)
 * 2. 为你发现 (Agent-discovered missed follow-ups & ideas with 1-tap "交给 Amber")
 * 3. 最近做过 (compact recent recap with 1-line outcome summary, relative time, expand & clear)
 *
 * Empty sections hide automatically. No manual top quick-add input bar.
 */
@Composable
internal fun PersonalTasksInboxContent(
    projection: TaskInboxProjection,
    onToggleComplete: (TaskInboxEntry) -> Unit,
    onTogglePin: (TaskInboxEntry) -> Unit,
    onDelete: (TaskInboxEntry) -> Unit,
    onOpenConversation: (String) -> Unit,
    onDelegateSuggestion: (PersonalTodoItem) -> Unit,
    onClearCompleted: () -> Unit,
    modifier: Modifier = Modifier,
    nowMs: Long = rememberMinuteAlignedNowMs(enabled = !projection.isEmpty),
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    var doneExpanded by rememberSaveable { mutableStateOf(false) }

    if (projection.isEmpty) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .testTag("personal-tasks-empty"),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(tokens.accent.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Lucide.ListChecks,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.personal_agent_tasks_empty_title),
                    style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.personal_agent_tasks_empty_desc),
                    style = type.meta.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = tokens.ink3,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.personal_agent_tasks_gesture_hint),
                    style = type.meta.copy(fontSize = 11.5.sp),
                    color = tokens.ink4,
                    textAlign = TextAlign.Center,
                )
            }
        }
        return
    }

    val visibleDoneItems = if (doneExpanded || projection.recentDoneItems.size <= RECENT_DONE_COMPACT_LIMIT) {
        projection.recentDoneItems
    } else {
        projection.recentDoneItems.take(RECENT_DONE_COMPACT_LIMIT)
    }
    val hiddenDoneCount = (projection.recentDoneItems.size - visibleDoneItems.size).coerceAtLeast(0)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val horizontalPadding = if (maxWidth < 360.dp) 12.dp else 16.dp
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        if (projection.activeItems.isNotEmpty()) {
            item(key = "section-active", contentType = "tasks-header") {
                TasksSectionHeader(
                    title = stringResource(R.string.personal_agent_tasks_active_section),
                    count = projection.activeItems.size,
                    modifier = Modifier.testTag("tasks-section-active"),
                )
            }
            items(
                items = projection.activeItems,
                key = { it.id },
                contentType = { "tasks-active-row" },
            ) { entry ->
                val toggleComplete = remember(entry, onToggleComplete) { { onToggleComplete(entry) } }
                val togglePin = remember(entry, onTogglePin) { { onTogglePin(entry) } }
                val deleteEntry = remember(entry, onDelete) { { onDelete(entry) } }
                val openConv = remember(entry.conversationId, onOpenConversation) {
                    entry.conversationId?.let { convId -> { onOpenConversation(convId) } }
                }
                SwipeableTaskEntryCard(
                    entry = entry,
                    nowMs = nowMs,
                    isSuggestion = false,
                    onToggleComplete = toggleComplete,
                    onTogglePin = togglePin,
                    onDelete = deleteEntry,
                    onOpenConversation = openConv,
                    onDelegateSuggestion = null,
                )
            }
        }

        if (projection.suggestedItems.isNotEmpty()) {
            item(key = "section-suggested", contentType = "tasks-header") {
                TasksSectionHeader(
                    title = stringResource(R.string.personal_agent_tasks_suggested_section),
                    count = projection.suggestedItems.size,
                    leadingDiscoveryIcon = true,
                    topPadding = if (projection.activeItems.isNotEmpty()) 10.dp else 2.dp,
                    modifier = Modifier.testTag("tasks-section-suggested"),
                )
            }
            items(
                items = projection.suggestedItems,
                key = { it.id },
                contentType = { "tasks-suggestion-row" },
            ) { entry ->
                val toggleComplete = remember(entry, onToggleComplete) { { onToggleComplete(entry) } }
                val togglePin = remember(entry, onTogglePin) { { onTogglePin(entry) } }
                val deleteEntry = remember(entry, onDelete) { { onDelete(entry) } }
                val openConv = remember(entry.conversationId, onOpenConversation) {
                    entry.conversationId?.let { convId -> { onOpenConversation(convId) } }
                }
                val delegate = remember(entry.todoItem, onDelegateSuggestion) {
                    entry.todoItem?.let { item -> { onDelegateSuggestion(item) } }
                }
                SwipeableTaskEntryCard(
                    entry = entry,
                    nowMs = nowMs,
                    isSuggestion = true,
                    onToggleComplete = toggleComplete,
                    onTogglePin = togglePin,
                    onDelete = deleteEntry,
                    onOpenConversation = openConv,
                    onDelegateSuggestion = delegate,
                )
            }
        }

        if (projection.recentDoneItems.isNotEmpty()) {
            item(key = "section-recap", contentType = "tasks-header") {
                TasksSectionHeader(
                    title = stringResource(R.string.personal_agent_tasks_recap_section),
                    count = projection.recentDoneItems.size,
                    topPadding = if (projection.activeItems.isNotEmpty() || projection.suggestedItems.isNotEmpty()) 10.dp else 2.dp,
                    trailingActionLabel = stringResource(R.string.personal_agent_tasks_clear_completed),
                    trailingActionTag = "tasks-clear-completed",
                    onTrailingAction = onClearCompleted,
                    modifier = Modifier.testTag("tasks-section-recap"),
                )
            }
            items(
                items = visibleDoneItems,
                key = { it.id },
                contentType = { "tasks-done-row" },
            ) { entry ->
                val toggleComplete = remember(entry, onToggleComplete) { { onToggleComplete(entry) } }
                val togglePin = remember(entry, onTogglePin) { { onTogglePin(entry) } }
                val deleteEntry = remember(entry, onDelete) { { onDelete(entry) } }
                val openConv = remember(entry.conversationId, onOpenConversation) {
                    entry.conversationId?.let { convId -> { onOpenConversation(convId) } }
                }
                SwipeableTaskEntryCard(
                    entry = entry,
                    nowMs = nowMs,
                    isSuggestion = false,
                    onToggleComplete = toggleComplete,
                    onTogglePin = togglePin,
                    onDelete = deleteEntry,
                    onOpenConversation = openConv,
                    onDelegateSuggestion = null,
                )
            }
            if (projection.recentDoneItems.size > RECENT_DONE_COMPACT_LIMIT) {
                item(key = "section-recap-toggle", contentType = "tasks-toggle") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .testTag("tasks-toggle-more-done")
                            .clickable(role = Role.Button) { doneExpanded = !doneExpanded }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (doneExpanded) {
                                stringResource(R.string.personal_agent_tasks_collapse_more)
                            } else {
                                stringResource(R.string.personal_agent_tasks_expand_more, hiddenDoneCount)
                            },
                            style = type.meta.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            color = tokens.ink3,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = if (doneExpanded) Lucide.ChevronUp else Lucide.ChevronDown,
                            contentDescription = null,
                            tint = tokens.ink3,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun TasksSectionHeader(
    title: String,
    count: Int,
    modifier: Modifier = Modifier,
    leadingDiscoveryIcon: Boolean = false,
    topPadding: androidx.compose.ui.unit.Dp = 2.dp,
    trailingActionLabel: String? = null,
    trailingActionTag: String? = null,
    onTrailingAction: (() -> Unit)? = null,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = topPadding, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (leadingDiscoveryIcon) {
                Icon(
                    imageVector = Lucide.Lightbulb,
                    contentDescription = null,
                    tint = tokens.accent,
                    modifier = Modifier.size(13.dp),
                )
            }
            Text(
                text = "$title · $count",
                style = type.meta.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                color = tokens.ink3,
            )
        }
        if (trailingActionLabel != null && onTrailingAction != null) {
            Text(
                text = trailingActionLabel,
                style = type.meta.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                color = tokens.ink3,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .let { base -> if (trailingActionTag != null) base.testTag(trailingActionTag) else base }
                    .clickable(role = Role.Button, onClick = onTrailingAction)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun SwipeableTaskEntryCard(
    entry: TaskInboxEntry,
    nowMs: Long,
    isSuggestion: Boolean,
    onToggleComplete: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
    onOpenConversation: (() -> Unit)?,
    onDelegateSuggestion: (() -> Unit)?,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val triggerThresholdPx = with(density) { 68.dp.toPx() }
    val maxDragPx = with(density) { 124.dp.toPx() }
    val offsetX = remember(entry.id) { Animatable(0f) }
    var crossedHapticThreshold by remember(entry.id) { mutableStateOf(false) }

    val shape = RoundedCornerShape(15.dp)
    val amberSwipeBg = if (tokens.isDark) Color(0xFF9E6A1C) else Color(0xFFD98A2B)
    val redSwipeBg = if (tokens.isDark) Color(0xFF9F352D) else Color(0xFFC94A3F)
    val softRedInk = if (tokens.isDark) Color(0xFFE9786E) else Color(0xFFB54137)
    val attentionInk = if (tokens.isDark) Color(0xFFE5A94C) else Color(0xFFB26A14)

    val dragState = rememberDraggableState { delta ->
        scope.launch {
            val next = (offsetX.value + delta).coerceIn(-maxDragPx, maxDragPx)
            offsetX.snapTo(next)
            val crossedNow = abs(next) >= triggerThresholdPx
            if (crossedNow && !crossedHapticThreshold) {
                crossedHapticThreshold = true
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            } else if (!crossedNow && crossedHapticThreshold) {
                crossedHapticThreshold = false
            }
        }
    }

    val showSwipeReveal by remember(entry.id) {
        derivedStateOf { abs(offsetX.value) > 1f }
    }
    val swipingRight by remember(entry.id) {
        derivedStateOf { offsetX.value > 0f }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape),
    ) {
        // Swipe reveal layer (amber pin on right-swipe, soft red delete on left-swipe).
        if (showSwipeReveal) {
            Row(
                modifier = Modifier
                    .matchParentSize()
                    .background(if (swipingRight) amberSwipeBg else redSwipeBg)
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (swipingRight) Arrangement.Start else Arrangement.End,
            ) {
                if (swipingRight) {
                    Icon(
                        imageVector = Lucide.Pin,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(
                            if (entry.pinned) R.string.personal_agent_tasks_swipe_unpin else R.string.personal_agent_tasks_swipe_pin,
                        ),
                        style = type.meta.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.personal_agent_tasks_swipe_delete),
                        style = type.meta.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = Lucide.Trash2,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        val borderColor = when {
            isSuggestion -> tokens.accent.copy(alpha = if (tokens.isDark) 0.34f else 0.24f)
            entry.pinned -> tokens.accent.copy(alpha = if (tokens.isDark) 0.32f else 0.22f)
            entry.statusTone == TaskInboxStatusTone.FAILED -> softRedInk.copy(alpha = 0.24f)
            else -> tokens.line
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = offsetX.value }
                .testTag("todo-row-${entry.id}")
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStopped = { velocity ->
                        val snappedOffset = offsetX.value
                        crossedHapticThreshold = false
                        when {
                            snappedOffset >= triggerThresholdPx || (snappedOffset > 20f && velocity > 700f) -> {
                                onTogglePin()
                                scope.launch {
                                    offsetX.animateTo(
                                        0f,
                                        spring(stiffness = Spring.StiffnessMediumLow),
                                    )
                                }
                            }
                            snappedOffset <= -triggerThresholdPx || (snappedOffset < -20f && velocity < -700f) -> {
                                onDelete()
                                scope.launch {
                                    offsetX.animateTo(
                                        0f,
                                        spring(stiffness = Spring.StiffnessMediumLow),
                                    )
                                }
                            }
                            else -> {
                                scope.launch {
                                    offsetX.animateTo(
                                        0f,
                                        spring(stiffness = Spring.StiffnessMediumLow),
                                    )
                                }
                            }
                        }
                    },
                )
                .let { base ->
                    if (onOpenConversation != null) {
                        base.clickable(role = Role.Button, onClick = onOpenConversation)
                    } else {
                        base
                    }
                },
            shape = shape,
            color = tokens.surface,
            contentColor = tokens.ink,
            border = BorderStroke(0.5.dp, borderColor),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Left circular checkbox ○ / ✓
                TaskCheckboxCircle(
                    checked = entry.completed,
                    enabled = entry.canToggleComplete,
                    tone = entry.statusTone,
                    failedTint = softRedInk,
                    attentionTint = attentionInk,
                    onClick = onToggleComplete,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .testTag("todo-check-${entry.id}"),
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (entry.pinned) {
                            Icon(
                                imageVector = Lucide.Pin,
                                contentDescription = "已置顶",
                                tint = tokens.accent,
                                modifier = Modifier
                                    .size(12.dp)
                                    .testTag("todo-pin-badge-${entry.id}"),
                            )
                        }
                        Text(
                            text = entry.title,
                            style = type.body.copy(
                                fontSize = 14.sp,
                                lineHeight = 19.sp,
                                fontWeight = if (entry.completed) FontWeight.Normal else FontWeight.Medium,
                            ),
                            color = if (entry.completed) tokens.ink2 else tokens.ink,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }

                    entry.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                        Text(
                            text = sub,
                            style = type.meta.copy(fontSize = 12.sp, lineHeight = 16.5.sp),
                            color = when (entry.statusTone) {
                                TaskInboxStatusTone.FAILED -> softRedInk
                                TaskInboxStatusTone.ATTENTION -> attentionInk
                                else -> tokens.ink3
                            },
                            maxLines = if (entry.completed) 1 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    val relTime = remember(entry.sortTimestampMs, nowMs) {
                        formatRelativeTaskTime(entry.sortTimestampMs, nowMs)
                    }
                    val hasMeta = !entry.sourceLabel.isNullOrBlank() ||
                        relTime.isNotEmpty() ||
                        !entry.statusBadge.isNullOrBlank()
                    if (hasMeta) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            entry.statusBadge?.let { badge ->
                                val badgeColor = when (entry.statusTone) {
                                    TaskInboxStatusTone.RUNNING -> tokens.accent
                                    TaskInboxStatusTone.ATTENTION -> attentionInk
                                    TaskInboxStatusTone.FAILED -> softRedInk
                                    else -> tokens.ink3
                                }
                                Text(
                                    text = badge,
                                    style = type.meta.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                    color = badgeColor,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(badgeColor.copy(alpha = 0.12f))
                                        .padding(horizontal = 6.dp, vertical = 1.5.dp),
                                )
                            }
                            val metaPieces = buildList {
                                entry.sourceLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
                                if (relTime.isNotEmpty()) add(relTime)
                            }
                            if (metaPieces.isNotEmpty()) {
                                Text(
                                    text = metaPieces.joinToString(" · "),
                                    style = type.meta.copy(fontSize = 11.5.sp),
                                    color = tokens.ink4,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                // Lightweight "交给 Amber" action pill for "为你发现" suggestions.
                if (isSuggestion && onDelegateSuggestion != null) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.CenterVertically)
                            .clip(CircleShape)
                            .testTag("todo-delegate-${entry.id}")
                            .clickable(role = Role.Button, onClick = onDelegateSuggestion),
                        shape = CircleShape,
                        color = tokens.accent.copy(alpha = if (tokens.isDark) 0.22f else 0.12f),
                        contentColor = tokens.accentLabel,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Text(
                            text = stringResource(R.string.personal_agent_tasks_delegate_action),
                            style = type.meta.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = tokens.accentLabel,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskCheckboxCircle(
    checked: Boolean,
    enabled: Boolean,
    tone: TaskInboxStatusTone,
    failedTint: Color,
    attentionTint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val borderColor = when {
        checked -> tokens.accent.copy(alpha = 0.85f)
        tone == TaskInboxStatusTone.FAILED -> failedTint.copy(alpha = 0.72f)
        tone == TaskInboxStatusTone.ATTENTION -> attentionTint.copy(alpha = 0.8f)
        tone == TaskInboxStatusTone.RUNNING -> tokens.accent.copy(alpha = 0.8f)
        else -> tokens.ink3.copy(alpha = 0.55f)
    }
    val fillColor = if (checked) {
        tokens.accent.copy(alpha = if (enabled) 0.90f else 0.55f)
    } else {
        Color.Transparent
    }
    Box(
        modifier = modifier
            .size(26.dp)
            .clip(CircleShape)
            .semantics { contentDescription = if (checked) "已完成" else "标记完成" }
            .let { base ->
                if (enabled) base.clickable(role = Role.Checkbox, onClick = onClick) else base
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(19.dp)
                .clip(CircleShape)
                .background(fillColor)
                .border(width = 1.5.dp, color = borderColor, shape = CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    imageVector = Lucide.Check,
                    contentDescription = null,
                    tint = tokens.accentInk,
                    modifier = Modifier.size(11.dp),
                )
            }
        }
    }
}
