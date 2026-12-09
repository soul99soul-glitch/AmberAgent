package app.amber.feature.ui.components.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import app.amber.ai.ui.UIMessagePart
import app.amber.agent.R
import app.amber.common.http.jsonObjectOrNull
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.WandSparkles
import app.amber.feature.subagent.SubAgentDefinitions
import app.amber.feature.subagent.SubAgentEphemeralRetention
import app.amber.feature.subagent.SubAgentManager
import app.amber.feature.subagent.SubAgentPixelNaming
import app.amber.feature.subagent.SubAgentResolvedIdentity
import app.amber.feature.subagent.SubAgentRun
import app.amber.feature.subagent.SubAgentRunStatus
import app.amber.feature.subagent.cleanSubAgentReportText
import app.amber.feature.ui.components.ai.SubAgentHumanStatus
import app.amber.feature.ui.components.ai.SubAgentReturnBatchFormatter
import app.amber.feature.ui.components.richtext.MarkdownBlock
import app.amber.feature.ui.components.ui.SubAgentAvatar
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.subagent.AppSubAgentDisplayLocalizer
import app.amber.feature.ui.theme.LocalAmberTokens
import org.koin.compose.koinInject
import java.io.File

/**
 * Render a coalesced subagent task: one card replaces the multiple subagent_* tool calls
 * (start / wait / read / cancel / followup / send / interrupt) that share a
 * thread id.
 *
 * Status is derived from the latest lifecycle result and the manager's live
 * thread state; operation receipts remain visibly pending until a turn result
 * exists. While running, the card describes the currently active tool.
 */
@Composable
fun SubAgentTaskStepView(
    step: ThinkingStep.SubAgentTaskStep,
    loading: Boolean,
) {
    var showSheet by remember(step.runId) { mutableStateOf(false) }
    val context = LocalContext.current
    val localeTag = context.resources.configuration.locales.toLanguageTags()
    val displayLocalizer = remember(localeTag) { AppSubAgentDisplayLocalizer(context) }

    // coalesceSubAgentSteps rebuilds step.tools each render even when contents are identical,
    // so remember(step.tools) wouldn't actually memoize — drop the wrap; the parse is cheap.
    val cardState = deriveSubAgentCardState(step.tools)
    val parsedStatus = cardState.status

    // P4-02: after a restart the conversation may only contain subagent_start
    // (the parent never got to wait/read), so the tool-derived status would
    // stay RUNNING forever while the thread has actually finished. When the
    // persisted thread graph knows a terminal status, prefer it.
    val manager: SubAgentManager = koinInject()
    val observedRunFlow = remember(step.runId) { manager.runStateFlow(step.runId) }
    val observedRunState = observedRunFlow.collectAsStateWithLifecycle(initialValue = null)
    val observedRun = observedRunState.value
    val resolvedIdentity = resolveSubAgentStepIdentity(
        step = step,
        observedRun = observedRun,
        displayLocalizer = displayLocalizer,
    )
    val displayName = resolvedIdentity.displayName
    var persistedState by remember(step.runId) {
        mutableStateOf<app.amber.feature.subagent.ThreadGraphManager.ThreadGraphState?>(null)
    }
    LaunchedEffect(step.runId) {
        persistedState = manager.persistedState(step.runId)
            ?.takeIf { it.status.isTerminalForDisplay() }
    }
    val persistedStatus = persistedState?.status
    val persistedIsCurrentTurn = cardState.latestUpdatedAtMs?.let { latest ->
        persistedState?.updatedAtMs?.let { it >= latest }
    } == true
    val timelineStatus = if (parsedStatus == SubAgentRunStatus.RUNNING && observedRun != null) {
        observedRun.status
    } else {
        parsedStatus
    }
    val effectiveStatus = when {
        cardState.canUsePersistedStatus && persistedIsCurrentTurn &&
            timelineStatus == SubAgentRunStatus.RUNNING && persistedStatus != null -> persistedStatus
        else -> timelineStatus
    }
    val isRunning = cardState.isCurrentTurnActive(effectiveStatus)

    val statusVerb = if (isRunning && !cardState.isPendingReceipt) {
        val parts = manager.livePartsFlow(step.runId)
        val activeToolFlow = remember(parts) {
            parts?.map(SubAgentHumanStatus::latestRunningToolName)?.distinctUntilChanged()
        }
        val activeTool = activeToolFlow?.collectAsStateWithLifecycle(initialValue = null)?.value
        SubAgentHumanStatus.phrase(effectiveStatus, latestToolOrStep = activeTool, identity = step.runId)
    } else {
        cardState.localizedStatusVerb(effectiveStatus)
    }

    // Accepted/queued/delivered are operation receipts, not task completion.
    // Keep the existing capsule status vocabulary, but render these states as
    // pending so the check badge never claims that send_message completed the
    // subagent task.
    val capsuleStatus = if (cardState.isPendingReceipt) {
        AgentToolStatus.RUNNING
    } else {
        effectiveStatus.toAgentToolStatus()
    }

    AgentToolCallCapsule(
        title = "$displayName $statusVerb",
        toolName = "subagent_task",
        icon = Lucide.WandSparkles,
        kind = AgentToolKind.GENERIC,
        status = capsuleStatus,
        loading = loading && isRunning,
        onClick = { showSheet = true },
        approvalActions = null,
        leadingContent = {
            SubAgentAvatar(
                id = resolvedIdentity.avatarIdentity,
                name = displayName,
                avatarSize = 18.dp,
                status = effectiveStatus,
                showBadgeBackground = true,
            )
        },
    )

    if (showSheet) {
        // Sheet derives its own status — sheet may outlive the outer card's recomposition
        // (e.g. card scrolled offscreen in a LazyColumn while sheet is still open), so we
        // can't rely on parent-passed verb staying fresh.
        SubAgentRunSheet(
            step = step,
            displayName = displayName,
            avatarIdentity = resolvedIdentity.avatarIdentity,
            onDismiss = { showSheet = false },
        )
    }
}

internal const val PHASE_LABEL_INTERVAL_MS = 5_000L

/** P4-02: persisted statuses the UI may take from the thread graph after a restart. */
private fun SubAgentRunStatus.isTerminalForDisplay(): Boolean = when (this) {
    SubAgentRunStatus.COMPLETED,
    SubAgentRunStatus.FAILED,
    SubAgentRunStatus.CANCELLED,
    SubAgentRunStatus.TIMED_OUT,
    SubAgentRunStatus.INTERRUPTED,
    SubAgentRunStatus.APPROVAL_REQUIRED,
    -> true

    SubAgentRunStatus.RUNNING -> false
}

/** The operation represented by the latest subagent tool call in a task card. */
internal enum class SubAgentCardOperation {
    START,
    WAIT,
    READ,
    CANCEL,
    FOLLOWUP,
    SEND_MESSAGE,
    INTERRUPT,
}

/**
 * UI projection of the subagent tool timeline. [status] is the latest actual
 * run status; receipt fields describe a newer followup/message operation and
 * therefore must not be mistaken for a completed run.
 */
internal data class SubAgentCardState(
    val status: SubAgentRunStatus,
    val turn: Int,
    val latestOperation: SubAgentCardOperation?,
    val deliveryState: String?,
    val latestUpdatedAtMs: Long?,
    val requestPending: Boolean,
) {
    val isQueued: Boolean
        get() = latestOperation == SubAgentCardOperation.SEND_MESSAGE &&
            deliveryState == "queued"

    val isDelivered: Boolean
        get() = latestOperation == SubAgentCardOperation.SEND_MESSAGE &&
            deliveryState == "delivered"

    val isAccepted: Boolean
        get() = requestPending && latestOperation in setOf(
            SubAgentCardOperation.FOLLOWUP,
            SubAgentCardOperation.SEND_MESSAGE,
            SubAgentCardOperation.INTERRUPT,
        )

    /** Operation receipts use a pending visual state even when an older turn completed. */
    val isPendingReceipt: Boolean
        get() = isQueued || isAccepted || isDelivered

    /** A timestamp lets cold-start reads distinguish this turn from an older result. */
    val canUsePersistedStatus: Boolean
        get() = status == SubAgentRunStatus.RUNNING && latestUpdatedAtMs != null

    fun isCurrentTurnActive(effectiveStatus: SubAgentRunStatus): Boolean =
        !isQueued && (isAccepted || isDelivered || effectiveStatus == SubAgentRunStatus.RUNNING)

    fun statusVerb(effectiveStatus: SubAgentRunStatus): String {
        // English fallback for non-Compose callers; UI uses localizedStatusVerb().
        if (isQueued) return "Follow-up queued"
        if (isAccepted) {
            return if (latestOperation == SubAgentCardOperation.FOLLOWUP) {
                "Turn $turn accepted"
            } else {
                "Request accepted"
            }
        }
        if (isDelivered) return "Follow-up delivered"
        val prefix = if (turn > 1) "Turn $turn " else ""
        return prefix + when (effectiveStatus) {
            SubAgentRunStatus.RUNNING -> "Working"
            SubAgentRunStatus.COMPLETED -> "Completed"
            SubAgentRunStatus.FAILED -> "Failed"
            SubAgentRunStatus.CANCELLED -> "Cancelled"
            SubAgentRunStatus.TIMED_OUT -> "Timed out"
            SubAgentRunStatus.APPROVAL_REQUIRED -> "Waiting for approval"
            SubAgentRunStatus.INTERRUPTED -> "Interrupted"
        }
    }
}

@Composable
private fun SubAgentCardState.localizedStatusVerb(effectiveStatus: SubAgentRunStatus): String {
    if (isQueued) return stringResource(R.string.chat_message_subagent_status_followup_queued)
    if (isAccepted) {
        return if (latestOperation == SubAgentCardOperation.FOLLOWUP) {
            stringResource(R.string.chat_message_subagent_status_turn_accepted, turn)
        } else {
            stringResource(R.string.chat_message_subagent_status_request_accepted)
        }
    }
    if (isDelivered) return stringResource(R.string.chat_message_subagent_status_followup_delivered)
    val prefix = if (turn > 1) stringResource(R.string.chat_message_subagent_turn_prefix, turn) else ""
    val localizedStatus = when (effectiveStatus) {
        SubAgentRunStatus.RUNNING -> stringResource(R.string.chat_message_subagent_status_working)
        SubAgentRunStatus.COMPLETED -> stringResource(R.string.chat_message_subagent_status_completed)
        SubAgentRunStatus.FAILED -> stringResource(R.string.chat_message_subagent_status_failed)
        SubAgentRunStatus.CANCELLED -> stringResource(R.string.chat_message_subagent_status_cancelled)
        SubAgentRunStatus.TIMED_OUT -> stringResource(R.string.chat_message_subagent_status_timed_out)
        SubAgentRunStatus.APPROVAL_REQUIRED -> stringResource(R.string.chat_message_subagent_status_waiting_approval)
        SubAgentRunStatus.INTERRUPTED -> stringResource(R.string.chat_message_subagent_status_interrupted)
    }
    return prefix + localizedStatus
}

/**
 * Fold the operation receipts in chronological order. A queued send retains
 * the previous terminal status in [SubAgentCardState.status], while its card
 * remains pending until a later followup/result is recorded.
 */
internal fun deriveSubAgentCardState(tools: List<UIMessagePart.Tool>): SubAgentCardState {
    var status = SubAgentRunStatus.RUNNING
    var turn = 1
    var latestOperation: SubAgentCardOperation? = null
    var deliveryState: String? = null
    var latestUpdatedAtMs: Long? = null
    var requestPending = false

    tools.forEach { tool ->
        val operation = tool.toolName.toSubAgentCardOperation() ?: return@forEach
        val payload = tool.cachedSubAgentOutputJsonObject()
        val reportedStatus = payload
            ?.get("status")
            ?.let { it as? JsonPrimitive }
            ?.contentOrNull
            ?.let { raw ->
                SubAgentRunStatus.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            }

        latestOperation = operation
        deliveryState = null
        latestUpdatedAtMs = payload
            ?.get("updated_at_ms")
            ?.let { it as? JsonPrimitive }
            ?.longOrNull
        requestPending = false

        when (operation) {
            SubAgentCardOperation.FOLLOWUP -> {
                turn += 1
                if (reportedStatus != null) {
                    status = reportedStatus
                } else {
                    status = SubAgentRunStatus.RUNNING
                    requestPending = !tool.isExecuted
                }
            }

            SubAgentCardOperation.SEND_MESSAGE -> {
                deliveryState = payload
                    ?.get("delivery_state")
                    ?.let { it as? JsonPrimitive }
                    ?.contentOrNull
                    ?.lowercase()
                when {
                    deliveryState == "delivered" -> status = SubAgentRunStatus.RUNNING
                    reportedStatus != null -> status = reportedStatus
                    deliveryState == null -> requestPending = !tool.isExecuted
                }
            }

            SubAgentCardOperation.INTERRUPT -> {
                if (reportedStatus != null) {
                    status = reportedStatus
                } else {
                    requestPending = !tool.isExecuted
                }
            }

            SubAgentCardOperation.START,
            SubAgentCardOperation.WAIT,
            SubAgentCardOperation.READ,
            SubAgentCardOperation.CANCEL,
            -> {
                if (reportedStatus != null) status = reportedStatus
            }
        }
    }

    return SubAgentCardState(
        status = status,
        turn = turn,
        latestOperation = latestOperation,
        deliveryState = deliveryState,
        latestUpdatedAtMs = latestUpdatedAtMs,
        requestPending = requestPending,
    )
}

private fun String.toSubAgentCardOperation(): SubAgentCardOperation? = when (this) {
    "subagent_start" -> SubAgentCardOperation.START
    "subagent_wait" -> SubAgentCardOperation.WAIT
    "subagent_read" -> SubAgentCardOperation.READ
    "subagent_cancel" -> SubAgentCardOperation.CANCEL
    "subagent_followup" -> SubAgentCardOperation.FOLLOWUP
    "subagent_send_message" -> SubAgentCardOperation.SEND_MESSAGE
    "subagent_interrupt" -> SubAgentCardOperation.INTERRUPT
    else -> null
}

private fun extractLatestSubAgentName(tools: List<UIMessagePart.Tool>): String? {
    for (tool in tools.asReversed()) {
        val parsed = tool.cachedSubAgentOutputJsonObject() ?: continue
        val name = parsed.getStringContent("subagent_name")
        if (!name.isNullOrBlank()) return name
    }
    return null
}

private fun extractLatestSubAgentNickname(tools: List<UIMessagePart.Tool>): String? {
    for (tool in tools.asReversed()) {
        val parsed = tool.cachedSubAgentOutputJsonObject() ?: continue
        val nickname = parsed.getStringContent("nickname")
            ?: parsed.getStringContent("pixel_nickname")
        if (!nickname.isNullOrBlank()) return nickname
    }
    return null
}

internal fun resolveSubAgentStepIdentity(
    step: ThinkingStep.SubAgentTaskStep,
    observedRun: SubAgentRun?,
    displayLocalizer: AppSubAgentDisplayLocalizer,
): SubAgentResolvedIdentity {
    val arguments = MessageRenderCache.toolInputJson(step.anchor.input)
    val subagentId = arguments.getStringContent("subagent_id")
    val def = subagentId?.let { SubAgentDefinitions.find(it) }
    val localizedRoleName = def?.let(displayLocalizer::localize)?.name
    val customName = arguments.jsonObjectOrNull
        ?.payloadObject("custom_subagent")
        ?.getStringContent("name")
        ?.takeIf { it.isNotBlank() }
    val explicitNickname = observedRun?.definition?.nickname?.takeIf { it.isNotBlank() }
        ?: extractLatestSubAgentNickname(step.tools)
    val rawName = extractLatestSubAgentName(step.tools)
        ?: customName
        ?: localizedRoleName
        ?: subagentId
    return SubAgentPixelNaming.resolve(
        nickname = explicitNickname,
        roleName = customName ?: localizedRoleName ?: rawName,
        rawIdentifier = subagentId ?: rawName,
        fallbackIdentity = step.runId,
    )
}

private fun UIMessagePart.Tool.cachedSubAgentOutputJsonObject(): JsonObject? =
    MessageRenderCache.toolOutputJson(output) as? JsonObject

private fun SubAgentRunStatus.toAgentToolStatus(): AgentToolStatus = when (this) {
    SubAgentRunStatus.RUNNING -> AgentToolStatus.RUNNING
    SubAgentRunStatus.APPROVAL_REQUIRED -> AgentToolStatus.WAITING_FOR_PERMISSION
    SubAgentRunStatus.COMPLETED -> AgentToolStatus.SUCCEEDED
    SubAgentRunStatus.FAILED,
    SubAgentRunStatus.TIMED_OUT,
    SubAgentRunStatus.INTERRUPTED -> AgentToolStatus.FAILED
    SubAgentRunStatus.CANCELLED -> AgentToolStatus.CANCELLED
}

/**
 * Bottom sheet showing the subagent's full task spec and live streaming output. Subscribes to
 * [SubAgentManager.liveTextFlow] so the body updates token-by-token as the run progresses.
 *
 * Fallback: if the live flow is empty (e.g. app was killed and the conversation reopened later,
 * so the manager no longer holds a flow for this run), pull the final summary out of the latest
 * subagent_wait/read tool result. Best-effort — if neither has anything we just show "等待输出".
 */
@Composable
private fun SubAgentRunSheet(
    step: ThinkingStep.SubAgentTaskStep,
    displayName: String,
    avatarIdentity: String = step.runId,
    onDismiss: () -> Unit,
) {
    DisposableEffect(step.runId) {
        SubAgentEphemeralRetention.setTranscriptVisible(step.runId, visible = true)
        onDispose {
            SubAgentEphemeralRetention.setTranscriptVisible(step.runId, visible = false)
        }
    }
    val manager: SubAgentManager = koinInject()
    val context = LocalContext.current
    val workspace = workspaceColors()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val anchor = step.anchor
    val arguments = remember(anchor.input) { MessageRenderCache.toolInputJson(anchor.input) }
    val taskObjective = remember(arguments) {
        runCatching {
            arguments.jsonObject["task"]?.jsonObject?.get("objective")?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    // Re-derive status here (instead of receiving from parent) so the sheet stays correct even
    // when the outer card is offscreen and not recomposing.
    val cardState = deriveSubAgentCardState(step.tools)
    val parsedStatus = cardState.status
    val observedRunFlow = remember(step.runId) { manager.runStateFlow(step.runId) }
    val observedRunState = observedRunFlow.collectAsStateWithLifecycle(initialValue = null)
    val observedRun = observedRunState.value
    var persistedState by remember(step.runId) {
        mutableStateOf<app.amber.feature.subagent.ThreadGraphManager.ThreadGraphState?>(null)
    }
    LaunchedEffect(step.runId) {
        persistedState = manager.persistedState(step.runId)
            ?.takeIf { it.status.isTerminalForDisplay() }
    }
    val persistedStatus = persistedState?.status
    val persistedIsCurrentTurn = cardState.latestUpdatedAtMs?.let { latest ->
        persistedState?.updatedAtMs?.let { it >= latest }
    } == true
    val timelineStatus = if (parsedStatus == SubAgentRunStatus.RUNNING && observedRun != null) {
        observedRun.status
    } else {
        parsedStatus
    }
    val effectiveStatus = if (
        cardState.canUsePersistedStatus &&
        persistedIsCurrentTurn &&
        timelineStatus == SubAgentRunStatus.RUNNING &&
        persistedStatus != null
    ) {
        persistedStatus
    } else {
        timelineStatus
    }
    val isRunning = cardState.isCurrentTurnActive(effectiveStatus)
    val statusVerb = cardState.localizedStatusVerb(effectiveStatus)

    // Live flow may be null when the manager has no record of this run (process restart, eviction).
    // In that case create an empty fallback flow so collectAsState works.
    // The flow can be created after this sheet opens when a restored thread receives a followup;
    // key the lookup by the manager's generation timestamp so the sheet adopts that live stream.
    val liveFlow = remember(step.runId, observedRun?.updatedAtMs) {
        manager.liveTextFlow(step.runId) ?: MutableStateFlow("")
    }
    val livePartsFlow = remember(step.runId, observedRun?.updatedAtMs) {
        manager.livePartsFlow(step.runId) ?: MutableStateFlow<List<UIMessagePart>>(emptyList())
    }
    val liveText by liveFlow.collectAsStateWithLifecycle()
    val liveParts by livePartsFlow.collectAsStateWithLifecycle()
    val handleClickCitation = rememberClickCitationHandler(liveParts)
    val searchPresentation = rememberSearchPresentation(liveParts)
    val searchSources = searchPresentation.sources.takeIf { it.isNotEmpty }
    val snapshotRun = manager.snapshot(step.runId)
    val snapshotText = remember(snapshotRun?.displayText) {
        cleanSubAgentReportText(snapshotRun?.displayText.orEmpty())
    }
    val liveDisplayText = remember(liveText) { cleanSubAgentReportText(liveText) }
    var transcriptText by remember(step.runId) { mutableStateOf("") }
    // P4-02: child final answer from the persisted thread graph — shown after
    // a restart when neither the live flow nor the transcript is available.
    val finalText = remember(step.tools) { extractFinalSubAgentText(step.tools) }
    val persistedAnswer = persistedState
        ?.takeIf { persistedIsCurrentTurn || cardState.latestUpdatedAtMs == null }
        ?.let { it.finalAnswer.ifBlank { it.reportSummary } }.orEmpty()
    LaunchedEffect(step.runId, effectiveStatus, snapshotText.isBlank(), persistedAnswer.isBlank()) {
        val mayBeStaleRunningAfterRestart = isRunning && snapshotRun == null
        if ((!isRunning || mayBeStaleRunningAfterRestart) &&
            snapshotText.isBlank() &&
            transcriptText.isBlank() && persistedAnswer.isBlank()
        ) {
            transcriptText = cleanSubAgentReportText(extractSubAgentDisplayTextFromTranscript(
                tools = step.tools,
                runRoot = File(context.filesDir, "amberagent/subagents/runs"),
            ))
        }
    }
    val fullReport = snapshotText.ifBlank { persistedAnswer.ifBlank { transcriptText.ifBlank { finalText } } }
    val displayText = if (isRunning) liveDisplayText.ifBlank { fullReport } else fullReport.ifBlank { liveDisplayText }

    val scrollState = rememberScrollState()
    var followBottom by remember(step.runId) { mutableStateOf(true) }
    LaunchedEffect(scrollState, isRunning) {
        snapshotFlow { scrollState.value to scrollState.maxValue }
            .collect { (value, maxValue) ->
                if (isRunning && value >= (maxValue - 8).coerceAtLeast(0)) {
                    followBottom = true
                }
            }
    }
    // Auto-follow only while the run is active. Once it finishes the user can scroll up freely
    // without being yanked back to the bottom.
    //
    // Scroll spec mirrors ChatList.scrollToTimelineBottom (tween 80ms + LinearEasing).
    // Default spring on ScrollState.animateScrollTo holds isScrollInProgress true for
    // ~1s after the destination is reached, which gates off the next chunk's scroll
    // — same shape of bug as 1.8.9's main-chat scroll regression.
    LaunchedEffect(displayText, isRunning, followBottom) {
        if (isRunning && followBottom) {
            scrollState.animateScrollTo(
                value = scrollState.maxValue,
                animationSpec = tween(durationMillis = 80, easing = LinearEasing),
            )
        }
    }

    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .pointerInput(isRunning) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        if (isRunning) followBottom = false
                    }
                }
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                SubAgentAvatar(
                    id = avatarIdentity,
                    name = displayName,
                    avatarSize = 24.dp,
                    status = effectiveStatus,
                    showBadgeBackground = true,
                )
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = workspace.ink,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = statusVerb,
                    style = MaterialTheme.typography.labelMedium,
                    color = workspace.muted,
                )
            }

            taskObjective?.takeIf { it.isNotBlank() }?.let { objective ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = workspace.row,
                    border = BorderStroke(1.dp, workspace.hairline),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.chat_message_subagent_task_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = workspace.faint,
                        )
                        Text(
                            text = objective,
                            style = MaterialTheme.typography.bodySmall,
                            color = workspace.ink,
                        )
                    }
                }
            }

            HorizontalDivider(color = workspace.hairline)

            SearchImageGallery(
                images = searchPresentation.images,
                modifier = Modifier.fillMaxWidth(),
            )

            // Live / final text body — render as Markdown so headings, bold, lists, code,
            // hashtags-as-text etc. all show properly. Falls back to plain "waiting" text when
            // nothing has streamed in yet.
            if (displayText.isBlank()) {
                Text(
                    text = stringResource(R.string.chat_message_subagent_waiting_output),
                    style = MaterialTheme.typography.bodyMedium,
                    color = workspace.faint,
                    modifier = Modifier.padding(top = 8.dp),
                )
            } else {
                SelectionContainer {
                    CompositionLocalProvider(
                        LocalSearchSources provides searchSources,
                        LocalSearchImageUrls provides searchPresentation.imageUrls,
                    ) {
                        MarkdownBlock(
                            content = displayText,
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodyMedium.copy(color = workspace.ink),
                            streaming = isRunning,
                            onClickCitation = handleClickCitation,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Collapses `>= 2` consecutively returned subagent tasks into one lightweight
 * stacked pixel-avatar capsule matching the Personal Agent design language.
 * Tapping expands in place with selectable pixel helper chips and full report preview.
 */
@Composable
fun SubAgentReturnStackCapsule(
    steps: List<ThinkingStep.SubAgentTaskStep>,
    modifier: Modifier = Modifier,
) {
    if (steps.isEmpty()) return
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val context = LocalContext.current
    val localeTag = context.resources.configuration.locales.toLanguageTags()
    val displayLocalizer = remember(localeTag) { AppSubAgentDisplayLocalizer(context) }
    val manager = remember { org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<SubAgentManager>() }

    val entries = steps.map { step ->
        val snapshot = manager?.snapshot(step.runId)
        val identity = resolveSubAgentStepIdentity(step, snapshot, displayLocalizer)
        val cardState = deriveSubAgentCardState(step.tools)
        val finalText = extractFinalSubAgentText(step.tools)
            .ifBlank { cleanSubAgentReportText(snapshot?.displayText.orEmpty()) }
        ReturnedSubAgentEntry(
            step = step,
            identity = identity,
            status = cardState.status,
            displayText = finalText,
        )
    }

    var expanded by remember(steps.first().runId, steps.size) { mutableStateOf(false) }
    var selectedRunId by remember(steps.first().runId) { mutableStateOf(entries.first().step.runId) }
    var detailSheetEntry by remember { mutableStateOf<ReturnedSubAgentEntry?>(null) }
    val selectedEntry = entries.firstOrNull { it.step.runId == selectedRunId } ?: entries.first()

    val displayNames = entries.map { it.identity.displayName }
    val headlineText = if (expanded) {
        SubAgentReturnBatchFormatter.expandedTitle(displayNames)
    } else {
        SubAgentReturnBatchFormatter.headline(displayNames)
    }
    val stackedIdentities = SubAgentReturnBatchFormatter.stackedAvatarIdentities(
        entries.map { it.identity.avatarIdentity },
        limit = 4,
    )
    val overflowCount = (entries.size - stackedIdentities.size).coerceAtLeast(0)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("subagent-return-stack-capsule"),
        shape = RoundedCornerShape(if (expanded) 16.dp else 22.dp),
        color = workspace.paper,
        contentColor = workspace.ink,
        border = BorderStroke(1.dp, workspace.hairline.copy(alpha = 0.55f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Overlapping pixel avatar stack (up to 4 + overflow count)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val stackWidth = (22 + (stackedIdentities.size - 1).coerceAtLeast(0) * 15).dp
                    Box(
                        modifier = Modifier
                            .width(stackWidth)
                            .height(22.dp),
                    ) {
                        stackedIdentities.forEachIndexed { idx, avatarId ->
                            val matchingName = entries.getOrNull(idx)?.identity?.displayName.orEmpty()
                            Box(
                                modifier = Modifier
                                    .offset(x = (idx * 15).dp)
                                    .zIndex((stackedIdentities.size - idx).toFloat())
                                    .size(22.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .border(1.5.dp, workspace.paper, RoundedCornerShape(6.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                SubAgentAvatar(
                                    id = avatarId,
                                    name = matchingName,
                                    avatarSize = 20.dp,
                                    showBadgeBackground = true,
                                )
                            }
                        }
                    }
                    if (overflowCount > 0) {
                        Spacer(Modifier.width(4.dp))
                        Surface(
                            shape = CircleShape,
                            color = workspace.row,
                            border = BorderStroke(1.dp, workspace.paper),
                        ) {
                            Text(
                                text = "+$overflowCount",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = workspace.muted,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                Text(
                    text = headlineText,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.5.sp,
                    ),
                    color = workspace.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Icon(
                    imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                    contentDescription = null,
                    tint = workspace.muted,
                    modifier = Modifier.size(16.dp),
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(160)) + fadeOut(tween(120)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 11.dp, end = 11.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = workspace.hairline.copy(alpha = 0.5f))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        entries.forEach { entry ->
                            val isSelected = entry.step.runId == selectedEntry.step.runId
                            Surface(
                                onClick = { selectedRunId = entry.step.runId },
                                modifier = Modifier.semantics {
                                    role = Role.Tab
                                    selected = isSelected
                                },
                                shape = CircleShape,
                                color = if (isSelected) {
                                    tokens.accent.copy(alpha = 0.12f)
                                } else {
                                    workspace.row
                                },
                                border = BorderStroke(
                                    width = 0.8.dp,
                                    color = if (isSelected) {
                                        tokens.accent.copy(alpha = 0.35f)
                                    } else {
                                        workspace.hairline.copy(alpha = 0.65f)
                                    },
                                ),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    SubAgentAvatar(
                                        id = entry.identity.avatarIdentity,
                                        name = entry.identity.displayName,
                                        avatarSize = 18.dp,
                                        showBadgeBackground = true,
                                    )
                                    Text(
                                        text = entry.identity.displayName,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        color = if (isSelected) tokens.accent else workspace.ink,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    Crossfade(
                        targetState = selectedEntry.step.runId,
                        modifier = Modifier.fillMaxWidth().height(168.dp).clipToBounds()
                            .testTag("subagent-report-preview"),
                        animationSpec = tween(durationMillis = 170),
                        label = "subagent-report-tab",
                    ) { runId ->
                        val entry = entries.firstOrNull { it.step.runId == runId } ?: selectedEntry
                        SubAgentReturnReportPreview(entry)
                    }

                    if (manager != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(onClick = { detailSheetEntry = selectedEntry }) {
                                Text(
                                    text = "查看完整",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    detailSheetEntry?.let { entry ->
        SubAgentRunSheet(
            step = entry.step,
            displayName = entry.identity.displayName,
            avatarIdentity = entry.identity.avatarIdentity,
            onDismiss = { detailSheetEntry = null },
        )
    }
}

@Composable
private fun SubAgentReturnReportPreview(entry: ReturnedSubAgentEntry) {
    val workspace = workspaceColors()
    val body = entry.displayText.trim()
    var viewportHeight by remember { mutableIntStateOf(0) }
    var textHeight by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize().onSizeChanged { viewportHeight = it.height }) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .wrapContentHeight(align = Alignment.Top, unbounded = true)
                .onSizeChanged { textHeight = it.height },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (entry.status != SubAgentRunStatus.COMPLETED) {
                Text(
                    text = SubAgentHumanStatus.phrase(status = entry.status),
                    style = MaterialTheme.typography.labelSmall,
                    color = workspace.muted,
                    maxLines = 1,
                )
            }
            if (body.isBlank()) {
                Text("暂无结果", style = MaterialTheme.typography.bodySmall, color = workspace.muted)
            } else {
                SelectionContainer {
                    MarkdownBlock(
                        content = body.take(1_600),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall.copy(color = workspace.ink),
                        streaming = false,
                    )
                }
            }
        }
        if (viewportHeight > 0 && (textHeight > viewportHeight || body.length > 1_600)) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(28.dp)
                    .background(Brush.verticalGradient(listOf(workspace.paper.copy(alpha = 0f), workspace.paper))),
            )
        }
    }
}

private data class ReturnedSubAgentEntry(
    val step: ThinkingStep.SubAgentTaskStep,
    val identity: SubAgentResolvedIdentity,
    val status: SubAgentRunStatus,
    val displayText: String,
)
