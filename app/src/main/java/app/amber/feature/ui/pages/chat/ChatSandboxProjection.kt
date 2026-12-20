package app.amber.feature.ui.pages.chat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.model.Conversation
import app.amber.core.service.describeToolActivityNaturally
import app.amber.core.settings.AgentOperationPreviewMode
import app.amber.core.settings.VirtualDisplayWindowMode
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.feature.runtime.ToolActivityStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal data class ChatSandboxProjection(
    val timeline: List<SandboxActivityUiState>,
    val scopedLiveActivity: SandboxActivityUiState?,
    val virtualRunId: String? = null,
)

internal fun shouldDockVirtualDisplayInWideStage(
    isInlineSplitPane: Boolean,
    activeVirtualDisplayRun: ActiveVirtualDisplayRun?,
    virtualDisplayWindowMode: VirtualDisplayWindowMode,
    dockedVirtualDisplayRunIds: Set<String>,
    forceFloating: Boolean = false,
): Boolean {
    if (!isInlineSplitPane || forceFloating || activeVirtualDisplayRun == null) return false
    return virtualDisplayWindowMode == VirtualDisplayWindowMode.DOCKED ||
        activeVirtualDisplayRun.runId in dockedVirtualDisplayRunIds
}

internal fun shouldShowDockedVirtualDisplaySlot(
    activeVirtualDisplayRun: ActiveVirtualDisplayRun?,
    virtualDisplayWindowMode: VirtualDisplayWindowMode,
    dockedVirtualDisplayRunIds: Set<String>,
    dockedInWideStage: Boolean = false,
): Boolean {
    if (activeVirtualDisplayRun == null || dockedInWideStage) return false
    return virtualDisplayWindowMode == VirtualDisplayWindowMode.DOCKED ||
        activeVirtualDisplayRun.runId in dockedVirtualDisplayRunIds
}

@Suppress("UNUSED_PARAMETER")
internal fun resolveSandboxProjectionTimeline(
    rawSandboxTimeline: List<SandboxActivityUiState>,
    hasMessages: Boolean,
    previewMode: AgentOperationPreviewMode = AgentOperationPreviewMode.AUTO,
    virtualDisplayWindowMode: VirtualDisplayWindowMode,
    activeVirtualDisplayRun: ActiveVirtualDisplayRun?,
    dockedVirtualDisplayRunIds: Set<String>,
    conversationId: String,
    idleActivityProvider: () -> SandboxActivityUiState,
    dockedInWideStage: Boolean = false,
): List<SandboxActivityUiState> {
    if (!shouldShowDockedVirtualDisplaySlot(
            activeVirtualDisplayRun = activeVirtualDisplayRun,
            virtualDisplayWindowMode = virtualDisplayWindowMode,
            dockedVirtualDisplayRunIds = dockedVirtualDisplayRunIds,
            dockedInWideStage = dockedInWideStage,
        )
    ) {
        return emptyList()
    }
    val activeSteps = rawSandboxTimeline.filter { it.isActiveOperation() }
    if (activeSteps.isNotEmpty()) return activeSteps
    if (rawSandboxTimeline.isNotEmpty()) return rawSandboxTimeline
    val run = activeVirtualDisplayRun!!
    val goal = run.goal.trim()
    val naturalTitle = if (goal.isNotEmpty()) {
        if (goal.startsWith("正在")) goal else "正在$goal"
    } else {
        describeToolActivityNaturally("screen_run_goal")
    }
    return listOf(
        SandboxActivityUiState(
            toolCallId = "vd-live-${run.runId}",
            toolName = "screen_run_goal",
            title = naturalTitle,
            status = ToolActivityStatus.RUNNING,
            conversationId = conversationId,
            runtime = "virtual-display",
            canCancel = false,
            stepIndex = 1,
            stepTotal = 1,
        ),
    )
}

@Composable
internal fun rememberChatSandboxProjection(
    conversation: Conversation,
    conversationFlow: StateFlow<Conversation>,
    loading: Boolean,
    processingStatus: String?,
    previewMode: AgentOperationPreviewMode,
    virtualDisplayWindowMode: VirtualDisplayWindowMode = VirtualDisplayWindowMode.FLOATING,
    liveSandboxActivity: SandboxActivityUiState?,
    resourceContext: Context,
    localeTag: String,
    screenOwners: Map<String, String>,
    isInlineSplitPane: Boolean = false,
    forceFloating: Boolean = false,
    processingStatusFlow: StateFlow<String?>? = null,
): ChatSandboxProjection {
    val conversationIdText = conversation.id.toString()
    val latestSandboxLoading by rememberUpdatedState(loading)
    val latestSandboxProcessingStatus by rememberUpdatedState(processingStatus)
    val latestSandboxLocaleTag by rememberUpdatedState(localeTag)
    val activeVirtualDisplayRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val dockedVirtualDisplayRunIds by VirtualDisplayRunRegistry.dockedRunIds.collectAsStateWithLifecycle()
    val activeVirtualDisplayRun = activeVirtualDisplayRuns.values.lastOrNull { screenOwners[it.runId] == conversationIdText }
        ?: activeVirtualDisplayRuns.values.lastOrNull { it.runId !in screenOwners }
    val screenRunId = activeVirtualDisplayRun?.runId?.takeIf(screenOwners::containsKey)
    val messageSandboxActivities by produceState(
        initialValue = emptyList<SandboxActivityUiState>(),
        key1 = conversation.id,
        key2 = screenRunId,
        key3 = processingStatusFlow,
    ) {
        val statusFlow = processingStatusFlow ?: snapshotFlow { latestSandboxProcessingStatus }
        combine(
            conversationFlow.map { latestConversation ->
                SandboxToolsSnapshot(
                    conversationId = latestConversation.id.toString(),
                    tools = latestConversation.sandboxActivityTools(screenRunId),
                )
            }.distinctUntilChanged { previous, current ->
                previous.conversationId == current.conversationId &&
                    previous.tools.size == current.tools.size &&
                    previous.tools.indices.all { previous.tools[it] === current.tools[it] }
            }.flowOn(Dispatchers.Default),
            snapshotFlow { latestSandboxLoading to latestSandboxLocaleTag }.distinctUntilChanged(),
            statusFlow.distinctUntilChanged(),
        ) { tools, loadingAndLocale, statusText ->
            SandboxActivityInput(
                tools = tools,
                loading = loadingAndLocale.first,
                processingStatus = statusText,
                localeTag = loadingAndLocale.second,
            )
        }.collectLatest { input ->
            value = withContext(Dispatchers.Default) {
                input.tools.deriveSandboxActivities(
                    loading = input.loading || screenRunId != null,
                    processingStatus = input.processingStatus,
                    context = resourceContext,
                )
            }
        }
    }
    val scopedLiveSandboxActivity = liveSandboxActivity?.takeIf { live ->
        (screenRunId == null && live.conversationId == conversationIdText) ||
            messageSandboxActivities.any { it.toolCallId == live.toolCallId }
    }
    val rawSandboxTimeline = mergeSandboxTimeline(
        messageActivities = messageSandboxActivities,
        liveActivity = scopedLiveSandboxActivity,
    )
    val dockedInWideStage = shouldDockVirtualDisplayInWideStage(
        isInlineSplitPane = isInlineSplitPane,
        activeVirtualDisplayRun = activeVirtualDisplayRun,
        virtualDisplayWindowMode = virtualDisplayWindowMode,
        dockedVirtualDisplayRunIds = dockedVirtualDisplayRunIds,
        forceFloating = forceFloating,
    )
    val timeline = resolveSandboxProjectionTimeline(
        rawSandboxTimeline = rawSandboxTimeline,
        hasMessages = conversation.messageNodes.isNotEmpty(),
        previewMode = previewMode,
        virtualDisplayWindowMode = virtualDisplayWindowMode,
        activeVirtualDisplayRun = activeVirtualDisplayRun,
        dockedVirtualDisplayRunIds = dockedVirtualDisplayRunIds,
        conversationId = conversationIdText,
        idleActivityProvider = { conversation.idleSandboxActivity(resourceContext) },
        dockedInWideStage = dockedInWideStage,
    )
    val scopedTimeline = timeline.map { step ->
        if (activeVirtualDisplayRun == null) step else step.copy(
            virtualScreenRunId = activeVirtualDisplayRun.runId,
            canCancel = true,
        )
    }
    return ChatSandboxProjection(scopedTimeline, scopedLiveSandboxActivity, activeVirtualDisplayRun?.runId)
}
