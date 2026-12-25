package app.amber.feature.bubble

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.PhoneAutomationSessionState
import app.amber.core.automation.PhoneTakeoverPhase
import app.amber.feature.runtime.argsDigest
import app.amber.feature.runtime.requiresIndividualScreenApproval
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.feature.runtime.ToolActivityStatus
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 任务气泡的展示阶段：无 run / 运行中 / 结束后短暂停留。 */
enum class AgentBubblePhase { IDLE, RUNNING, FINISHED }

data class AgentBubbleUiState(
    val phase: AgentBubblePhase = AgentBubblePhase.IDLE,
    val conversationId: String? = null,
    /** 等待工具审批（或 ask_user 等待回复）。 */
    val waitingApproval: Boolean = false,
    /** 等待的是 ask_user 提问：气泡展示"去回复"而不是批准/拒绝。 */
    val waitingAskUser: Boolean = false,
    /** 需回到 App 内查看完整参数后审批（SSH 写工具 / 屏幕 L3 动作工具）：气泡隐藏直接“同意”。 */
    val requiresInAppApproval: Boolean = false,
    val approvalToolCallId: String? = null,
    val approvalArgsDigest: String? = null,
    val approvalToolTitle: String = "",
    /** 当前正在执行的步骤标题（仅运行中的工具），空串 = 无步骤信息。 */
    val stepTitle: String = "",
    /** screen_* 工具正在执行注入手势：气泡窗口需触摸穿透，避免吞掉注入手势。
     *  展示会话与执行手势的会话可能不同，穿透必须全局判定（任一活跃会话的直接手势注入工具在执行且未处于接管暂停态即穿透）。
     */
    val stepRunning: Boolean = false,
    /** 手机自动化人机接管阶段。 */
    val takeoverPhase: PhoneTakeoverPhase = PhoneTakeoverPhase.IDLE,
    val takeoverReason: String? = null,
    val interceptedSensitiveAction: String? = null,
    val canRequestTakeover: Boolean = false,
    val canRequestResume: Boolean = false,
    /** agent 最新文本回复的尾部预览。 */
    val replyPreview: String = "",
    val failed: Boolean = false,
    val finishedAtMillis: Long? = null,
) {
    val isActive: Boolean get() = phase != AgentBubblePhase.IDLE
}

/** 任务气泡的纯逻辑：会话取舍、状态归约、显隐与穿透判定。无 Android 依赖，可直接 JVM 测试。 */
object AgentBubbleReducer {

    /** 结束后气泡停留时长：展示最终回复，到期自动收起。 */
    const val FINISHED_LINGER_MS = 12_000L

    private const val PREVIEW_TAIL_CHARS = 400
    private const val SCREEN_TOOL_PREFIX = "screen_"
    private const val SCREEN_GOAL_TOOL = "screen_run_goal"
    private const val ASK_USER_TOOL = "ask_user"

    /**
     * 选中要展示的会话：优先保持上一次的（防多会话间闪烁），
     * 其次当前工具所属会话，最后取第一个活跃会话。无活跃返回 null。
     */
    fun pickConversation(
        activeIds: Set<String>,
        activityConversationId: String?,
        previous: AgentBubbleUiState,
    ): String? {
        if (activeIds.isEmpty()) return null
        previous.conversationId?.takeIf { it in activeIds }?.let { return it }
        activityConversationId?.takeIf { it in activeIds }?.let { return it }
        return activeIds.first()
    }

    /**
     * 归约气泡状态。[activity] 是全局沙箱活动快照（可能属于任一活跃会话）：
     * stepRunning（触摸穿透）按全局判定，stepTitle 只取被展示会话（[pickedConversationId]）——
     * 展示会话与执行手势的会话可能不同，穿透必须全局判定。
     */
    fun reduce(
        previous: AgentBubbleUiState,
        pickedConversationId: String?,
        activity: SandboxActivityUiState?,
        messages: List<UIMessage>?,
        finalText: String? = null,
        failed: Boolean = false,
        cancelled: Boolean = false,
        nowMillis: Long,
        takeoverSession: PhoneAutomationSessionState? = null,
        activeRunId: String? = null,
    ): AgentBubbleUiState {
        if (pickedConversationId == null) {
            when {
                // 用户主动停止：不打扰，直接收起
                previous.phase == AgentBubblePhase.RUNNING && cancelled -> return AgentBubbleUiState()
                previous.phase == AgentBubblePhase.RUNNING -> return previous.copy(
                    phase = AgentBubblePhase.FINISHED,
                    failed = failed,
                    finishedAtMillis = nowMillis,
                    waitingApproval = false,
                    waitingAskUser = false,
                    requiresInAppApproval = false,
                    approvalToolCallId = null,
                    stepRunning = false,
                    takeoverPhase = PhoneTakeoverPhase.IDLE,
                    takeoverReason = null,
                    interceptedSensitiveAction = null,
                    canRequestTakeover = false,
                    canRequestResume = false,
                    replyPreview = finalText?.takeLast(PREVIEW_TAIL_CHARS)
                        ?: previous.replyPreview,
                )

                previous.phase == AgentBubblePhase.FINISHED ->
                    if (previous.finishedAtMillis != null &&
                        nowMillis - previous.finishedAtMillis >= FINISHED_LINGER_MS
                    ) {
                        return AgentBubbleUiState()
                    } else {
                        return previous
                    }

                else -> return AgentBubbleUiState()
            }
        }

        // 运行中：每个 tick 从消息与工具活动重算完整状态
        val parts = messages
            ?.lastOrNull { it.role == MessageRole.ASSISTANT }
            ?.parts
            .orEmpty()
        val pendingTool = parts
            .filterIsInstance<UIMessagePart.Tool>()
            .lastOrNull { !it.isExecuted && it.approvalState is ToolApprovalState.Pending }
        val lastText = parts
            .filterIsInstance<UIMessagePart.Text>()
            .lastOrNull { it.text.isNotBlank() }
            ?.text

        val isScreenToolRunning = activity?.status == ToolActivityStatus.RUNNING &&
            activity.toolName.startsWith(SCREEN_TOOL_PREFIX)
        val expectedRunId = activeRunId?.takeIf { it.isNotBlank() }
            ?: parts.filterIsInstance<UIMessagePart.Tool>()
                .lastOrNull()
                ?.metadata
                ?.get("run_id")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.takeIf { it.isNotBlank() }
        val matchingTakeoverSession = takeoverSession?.takeIf { session ->
            session.isActive &&
                session.pauseReason != "process_restart" &&
                !session.runId.isNullOrBlank() &&
                (expectedRunId == null || session.runId == expectedRunId)
        }
        val effectiveTakeoverPhase = when {
            matchingTakeoverSession != null -> matchingTakeoverSession.phase
            isScreenToolRunning -> PhoneTakeoverPhase.AUTOMATED
            else -> PhoneTakeoverPhase.IDLE
        }
        val isPausedOrResuming = effectiveTakeoverPhase == PhoneTakeoverPhase.PAUSING ||
            effectiveTakeoverPhase == PhoneTakeoverPhase.PAUSED ||
            effectiveTakeoverPhase == PhoneTakeoverPhase.RESUMING
        // screen_run_goal 使用无障碍节点语义而非全屏手势坐标注入，且支持用户展开气泡随时点击“我来操作”；
        // 处于接管暂停态时更不能穿透，以便用户点击“继续自动操作”。
        val shouldPassthroughTouch = isScreenToolRunning &&
            activity?.toolName != SCREEN_GOAL_TOOL &&
            !isPausedOrResuming

        return AgentBubbleUiState(
            phase = AgentBubblePhase.RUNNING,
            conversationId = pickedConversationId,
            waitingApproval = pendingTool != null,
            waitingAskUser = pendingTool != null && pendingTool.toolName == ASK_USER_TOOL,
            requiresInAppApproval = pendingTool != null && requiresInAppApproval(pendingTool),
            approvalToolCallId = pendingTool?.toolCallId,
            approvalArgsDigest = pendingTool?.let { argsDigest(it.input) },
            approvalToolTitle = pendingTool?.toolName.orEmpty(),
            stepTitle = runningStepTitle(activity?.takeIf { it.conversationId == pickedConversationId }),
            stepRunning = shouldPassthroughTouch,
            takeoverPhase = effectiveTakeoverPhase,
            takeoverReason = matchingTakeoverSession?.pauseReason,
            interceptedSensitiveAction = matchingTakeoverSession?.interceptedSensitiveAction,
            canRequestTakeover = effectiveTakeoverPhase == PhoneTakeoverPhase.AUTOMATED && isScreenToolRunning,
            canRequestResume = effectiveTakeoverPhase == PhoneTakeoverPhase.PAUSED ||
                effectiveTakeoverPhase == PhoneTakeoverPhase.PAUSING,
            replyPreview = lastText?.takeLast(PREVIEW_TAIL_CHARS).orEmpty(),
        )
    }

    /**
     * SSH 写工具与无障碍屏幕 L3 动作工具必须在 App 内审批，禁止在悬浮气泡中直接批准。
     */
    fun requiresInAppApproval(tool: UIMessagePart.Tool): Boolean =
        tool.requiresIndividualScreenApproval() || requiresInAppApproval(tool.toolName) ||
            ((tool.toolName == "device_call" || tool.toolName.startsWith("recipe_")) &&
                app.amber.feature.runtime.AgentLiveStatusNotifier.requiresInAppApprovalOnly(tool))

    fun requiresInAppApproval(toolName: String?): Boolean =
        !toolName.isNullOrBlank() && (
            toolName.startsWith("script__") || toolName in setOf("block_call", "script_write", "script_delete") ||
                toolName in app.amber.feature.tools.SSH_PROFILE_WRITE_TOOL_NAMES ||
                toolName in app.amber.feature.tools.ACCESSIBILITY_L3_ACTION_TOOLS
            )

    fun isVisible(
        state: AgentBubbleUiState,
        enabled: Boolean,
        serviceAvailable: Boolean,
        foregroundIsAmber: Boolean,
    ): Boolean = enabled && serviceAvailable && !foregroundIsAmber && state.isActive

    fun isTouchPassthrough(state: AgentBubbleUiState): Boolean = state.stepRunning

    /** 最后一条 assistant 文本（流式中即当前增量全文的尾部）。 */
    fun lastAssistantText(messages: List<UIMessage>): String? = messages
        .lastOrNull { it.role == MessageRole.ASSISTANT }
        ?.parts
        ?.filterIsInstance<UIMessagePart.Text>()
        ?.lastOrNull { it.text.isNotBlank() }
        ?.text

    private fun runningStepTitle(activity: SandboxActivityUiState?): String =
        activity?.takeIf { it.status == ToolActivityStatus.RUNNING }?.title.orEmpty()
}
