package app.amber.feature.bubble

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.collectAsState
import app.amber.agent.AppScope
import app.amber.agent.RouteActivity
import app.amber.core.automation.AmberAccessibilityService
import app.amber.core.automation.PhoneAutomationTakeoverController
import app.amber.core.service.ChatService
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.argsDigest
import app.amber.feature.ui.theme.AmberAgentTheme
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 任务气泡驱动器：agent 任务（含 GUI 操控）运行期间，在系统悬浮气泡里展示
 * 当前步骤、回复预览与内联审批。活跃任务期间每秒刷新状态，空闲时挂起等待新 run；
 * 仅主线程操作窗口。
 * 与 Live 伴随气泡共用 [BubbleWindow] 并互斥——任务气泡亮着时 Live 让位。
 */
class AgentTaskBubbleController(
    private val context: Context,
    private val chatService: ChatService,
    private val activityStore: AgentToolActivityStore,
    private val settingsStore: SettingsAggregator,
    private val appScope: AppScope,
    private val takeoverController: PhoneAutomationTakeoverController? = null,
    private val approvalDispatcher: (Uuid, String, Boolean, AgentBubbleUiState) -> Unit = { uuid, toolCallId, approved, shown ->
        chatService.handleToolApproval(uuid, toolCallId, approved, matchesPending = { pending ->
            pending.toolName == shown.approvalToolTitle && argsDigest(pending.input) == shown.approvalArgsDigest &&
                (!approved || !AgentBubbleReducer.requiresInAppApproval(pending))
        })
    },
) {
    private val window = BubbleWindow()
    private var loopJob: Job? = null
    private var takeoverObserverJob: Job? = null

    private val _visible = MutableStateFlow(false)

    /** 当前任务气泡是否在屏上；LiveModeManager 用它做互斥让位。 */
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    private val _uiState = MutableStateFlow(AgentBubbleUiState())
    val uiState: StateFlow<AgentBubbleUiState> = _uiState.asStateFlow()

    fun start() {
        if (loopJob != null) return
        loopJob = appScope.launch(Dispatchers.Main.immediate) {
            while (isActive) {
                tick()
                waitForNextTick()
            }
        }
        takeoverObserverJob?.cancel()
        takeoverObserverJob = takeoverController?.let { controller ->
            appScope.launch(Dispatchers.Main.immediate) {
                controller.state.collectLatest {
                    if (_visible.value || _uiState.value.isActive) {
                        tick()
                    }
                }
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        takeoverObserverJob?.cancel()
        takeoverObserverJob = null
        window.hide()
        _visible.value = false
    }

    private fun tick() {
        val settings = settingsStore.settingsFlow.value
        val enabled = settings.agentRuntime.agentTaskBubbleEnabled
        val service = AmberAccessibilityService.getActiveService()
        val prev = _uiState.value
        val foregroundIsAmber = if (RouteActivity.isResumed) {
            true
        } else if (enabled && service != null) {
            service.activePackageName() == context.packageName
        } else {
            false
        }
        // Fast path: when bubble is disabled, accessibility is disconnected, or user is already
        // viewing Amber in the foreground, skip per-second currentMessages copy & reducer work
        // while hidden and idle.
        if ((!enabled || service == null || foregroundIsAmber) && !window.isShowing && !prev.isActive) {
            if (takeoverController?.state?.value?.isActive == true &&
                chatService.activeConversationIds.value.isEmpty() &&
                activityStore.sandboxActivity.value == null
            ) {
                takeoverController.finishSession()
            }
            return
        }
        val activeIds = chatService.activeConversationIds.value.map { it.toString() }.toSet()
        val activity = activityStore.sandboxActivity.value
        val now = System.currentTimeMillis()

        val picked = AgentBubbleReducer.pickConversation(activeIds, activity?.conversationId, prev)
        var messages: List<app.amber.ai.ui.UIMessage>? = null
        var failed = false
        var cancelled = false
        if (picked != null) {
            parseUuid(picked)?.let { uuid ->
                messages = chatService.getConversationFlow(uuid).value.currentMessages
            }
        } else if (prev.phase == AgentBubblePhase.RUNNING) {
            // 过渡 tick：run 刚结束，按内核终态定成败，并补读最终回复全文
            prev.conversationId?.let { id ->
                parseUuid(id)?.let { uuid ->
                    val conversation = chatService.getConversationFlow(uuid).value
                    messages = conversation.currentMessages
                    when (chatService.lastRunOutcomes.value[uuid]) {
                        app.amber.core.agent.runtime.RunStatus.CANCELLED -> cancelled = true
                        app.amber.core.agent.runtime.RunStatus.COMPLETED, null -> failed = false
                        else -> failed = true
                    }
                }
            }
        }

        if (picked == null && takeoverController?.state?.value?.isActive == true) {
            takeoverController.finishSession()
        }
        val finalText = if (picked == null && prev.phase == AgentBubblePhase.RUNNING) {
            messages?.let { AgentBubbleReducer.lastAssistantText(it) }
        } else {
            null
        }
        val next = AgentBubbleReducer.reduce(
            previous = prev,
            pickedConversationId = picked,
            activity = activity,
            messages = messages,
            finalText = finalText,
            failed = failed,
            cancelled = cancelled,
            nowMillis = now,
            takeoverSession = takeoverController?.state?.value,
        )
        _uiState.value = next
        syncWindow(next, enabled, service, foregroundIsAmber)
    }

    /**
     * 活跃任务或结束停留期间继续刷新回复预览、前台应用门控和停留计时；
     * 只有 IDLE 且隐藏时挂起等待新的活跃 run。
     */
    private suspend fun waitForNextTick() {
        val activeRuns = chatService.activeConversationIds
        val state = _uiState.value
        if (activeRuns.value.isNotEmpty() || _visible.value || state.isActive) {
            delay(TICK_MS)
            return
        }

        activeRuns.first { it.isNotEmpty() }
    }

    private fun syncWindow(
        state: AgentBubbleUiState,
        enabled: Boolean,
        service: AmberAccessibilityService?,
        foregroundIsAmber: Boolean,
    ) {
        val show = AgentBubbleReducer.isVisible(state, enabled, service != null, foregroundIsAmber)
        if (!show) {
            if (window.isShowing) window.hide()
            _visible.value = false
            return
        }
        val host = service ?: return
        window.show(host) {
            AmberAgentTheme {
                val shown = uiState.collectAsState().value
                AgentTaskBubbleContent(
                    state = shown,
                    onApprove = { decideApproval(approved = true, state = shown) },
                    onDeny = { decideApproval(approved = false, state = shown) },
                    onStop = ::stopTask,
                    onOpenConversation = { openConversation(shown.conversationId) },
                    onDrag = window::moveBy,
                    onDragEnd = window::snapToEdge,
                    onSizeChanged = window::requestReclamp,
                    onRequestTakeover = ::requestTakeover,
                    onRequestResume = ::requestResume,
                    onRequestEndTakeover = { takeoverController?.finishSession() },
                )
            }
        }
        window.setTouchPassthrough(AgentBubbleReducer.isTouchPassthrough(state))
        _visible.value = true
    }

    private fun requestTakeover() {
        val controller = takeoverController ?: return
        if (!controller.state.value.isActive) {
            val activity = activityStore.sandboxActivity.value
            controller.startSession(
                runId = activity?.toolCallId?.ifBlank { "manual_takeover" } ?: "manual_takeover",
                packageName = AmberAccessibilityService.getActiveService()?.activePackageName().orEmpty(),
                goal = activity?.title.orEmpty(),
                maxSteps = 1,
            )
        }
        controller.requestUserTakeover(reason = "user_requested")
        tick()
    }

    private fun requestResume() {
        takeoverController?.requestResume()
        tick()
    }

    internal fun setUiStateForTest(state: AgentBubbleUiState) {
        _uiState.value = state
    }

    internal fun decideApproval(approved: Boolean, state: AgentBubbleUiState = _uiState.value) {
        val requiresInApp = state.requiresInAppApproval || AgentBubbleReducer.requiresInAppApproval(state.approvalToolTitle)
        if (approved && requiresInApp) {
            openConversation(state.conversationId)
            return
        }
        val uuid = state.conversationId?.let(::parseUuid) ?: return
        val toolCallId = state.approvalToolCallId ?: return
        approvalDispatcher(uuid, toolCallId, approved, state)
    }

    private fun stopTask() {
        val uuid = _uiState.value.conversationId?.let(::parseUuid) ?: return
        appScope.launch { chatService.stopGeneration(uuid) }
    }

    private fun openConversation(conversationId: String?) {
        if (conversationId == null) return
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId)
            putExtra("focus", "conversation")
        }
        runCatching { context.startActivity(intent) }
    }

    private fun parseUuid(raw: String): Uuid? = runCatching { Uuid.parse(raw) }.getOrNull()

    companion object {
        private const val TICK_MS = 1_000L
    }
}
