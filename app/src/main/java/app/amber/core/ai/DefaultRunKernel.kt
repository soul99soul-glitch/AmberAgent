package app.amber.core.ai

import app.amber.feature.voice.voiceClip
import app.amber.feature.cron.CronUiRun
import app.amber.feature.cron.cronAssignment
import app.amber.feature.cron.cronFallback
import app.amber.feature.cron.isSilentCronReply
import app.amber.core.ai.generative.CronUiContract
import app.amber.core.ai.generative.GenUiAndroidRuntime
import app.amber.core.ai.generative.GenUiToolExecutionResult
import app.amber.ai.core.MessageRole
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.ToolApprovalState
import app.amber.core.ai.transformers.onGenerationFinish
import app.amber.core.ai.transformers.transforms
import app.amber.core.ai.transformers.visualTransforms
import app.amber.core.ai.transformers.visualTransformsStreamingTail
import app.amber.feature.runtime.requiresIndividualScreenApproval
import app.amber.feature.runtime.AgentLoopBudgetPrompt
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.CapabilityPermissionContext
import app.amber.feature.runtime.CapabilityPermissionStore
import app.amber.feature.runtime.SpeculativeToolRunner
import app.amber.feature.runtime.ToolEffect
import app.amber.feature.runtime.ToolEffectLedger
import app.amber.feature.runtime.ToolEffectProtocolMismatchException
import app.amber.feature.runtime.ToolEffectStatus
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.runtime.ToolLedgerContext
import app.amber.feature.tools.CapabilityPolicy
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.capability
import app.amber.feature.tools.effectClass
import app.amber.core.utils.withSettledCredentialsRedacted
import app.amber.core.settings.Capability
import app.amber.core.settings.CapabilityFlags
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.agent.BuildConfig
import app.amber.agent.R
import app.amber.ai.provider.ModelAbility
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenerativeUiPlanner
import app.amber.core.ai.transformers.MiniAppPromptTransformer
import app.amber.feature.ui.components.message.GenUiLiveSandbox
import java.util.Locale
import kotlin.time.Clock

private const val TAG = "RunKernel"

private const val PERF_TAG = "AmberChatPerf"

// Guard notes appended to the assistant turn when a kernel guard stops the
// loop. Both ride the plain-text channel; the run settles terminal
// (OUTPUT_LIMIT / GUARD_STOPPED via [GenerationTerminal]) — never COMPLETED —
// and the localized note persists with the messages.
/** Wire reason carried by [GenerationTerminal.GuardStopped]. */
private const val DUPLICATE_TOOL_CALL_GUARD_REASON = "duplicate_tool_call"
private const val MAX_PREEMPTED_THINKING_ROUNDS = 8

private class RoundPreemptedBySteerException : CancellationException("Model round preempted by live steer interjection")

/** Fixed copy snapshot for kernel-owned text persisted in [UIMessagePart.Text]. */
private data class RunKernelMessages(
    val outputLimitNotice: String,
    val duplicateToolCallNotice: String,
    val duplicateSameBatchMessage: String,
    val duplicateExistingMessage: String,
    val protocolMismatchMessage: String,
    val completionCheckPrompt: String,
) {
    companion object {

        fun from(context: Context): RunKernelMessages = RunKernelMessages(
            outputLimitNotice = context.getString(R.string.run_kernel_output_limit_notice),
            duplicateToolCallNotice = context.getString(R.string.run_kernel_duplicate_tool_call_notice),
            duplicateSameBatchMessage = context.getString(R.string.run_kernel_duplicate_same_batch_message),
            duplicateExistingMessage = context.getString(R.string.run_kernel_duplicate_existing_message),
            protocolMismatchMessage = context.getString(R.string.run_kernel_protocol_mismatch_message),
            completionCheckPrompt = context.getString(R.string.run_kernel_completion_check_prompt),
        )
    }
}

/**
 * The runtime-owned tool loop: step budget, tool exposure, write-ahead
 * ledger, approval gating, dispatch, steer drain and terminal production —
 * the loop mechanics that used to be embedded in the consumer-facing
 * `Generator` facade (ChatRunCoordinator).
 *
 * One model round per step is delegated to the [GenerationRoundEngine] SPI;
 * everything around the round is loop policy owned here, so every consumer
 * (chat turn, subagent, DeepRead, Novel) shares identical loop semantics.
 */
class DefaultRunKernel(
    private val context: Context,
    private val toolDispatcher: AgentToolDispatcher,
    private val roundEngine: GenerationRoundEngine,
    private val toolEffectLedger: ToolEffectLedger? = null,
    private val capabilityFlags: CapabilityFlags? = null,
    private val capabilityPermissionStore: CapabilityPermissionStore? = null,
    // Jev 自动批准复核：只把自动批准收紧为人工审批，从不放行。
    private val autoApprovalGate: app.amber.core.jev.JevAutoApprovalGate? = null,
    // Jev 审批分诊：独立安全交集，只收紧不放松。
    private val approvalTriage: app.amber.core.jev.JevApprovalTriage? = null,
    // Jev 完成声明校验：改过文件却未检查就宣称完成时，续跑一轮（每次 run 至多一次）。
    private val completionCheck: app.amber.core.jev.JevCompletionCheck? = null,
    // Jev 脚本判断：只评估既有脚本/工具输出。
    private val scriptJudgment: app.amber.core.jev.JevScriptJudgment? = null,
    private val activityStore: AgentToolActivityStore? = null,
) : RunKernel {
    private fun liveDocumentIssue(snapshot: app.amber.core.ai.generative.GenUiSurfaceSnapshot): String? =
        GenUiLiveSandbox.validateInlineSnapshot(snapshot) { assetPath ->
            runCatching { context.assets.open(assetPath).close() }.isSuccess
        }

    private suspend fun executeRenderTools(
        calls: List<UIMessagePart.Tool>,
        available: Set<String>,
        currentAssistantId: String,
        setting: app.amber.core.settings.GenerativeUiSetting,
        genUiArbiter: app.amber.core.ai.generative.GenUiTurnArbiter,
        preparedEffects: Map<String, ToolEffect>,
        runId: String?,
        scheduled: Boolean,
        cron: CronUiRun?,
    ): List<UIMessagePart.Tool> = calls.map { renderTool ->
        val arguments = if (!scheduled) renderTool.input else runCatching {
            require(cron != null && renderTool.toolName == GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME)
            CronUiContract.arguments(renderTool.input, cron.template)
        }.getOrNull()
        val result = when {
            arguments == null -> GenUiToolExecutionResult.Failure("Invalid scheduled card. Use Markdown.")
            renderTool.toolName !in available ->
                GenUiToolExecutionResult.Failure(
                    "disabled: This render tool is unavailable for the current turn.",
                )
            renderTool.toolName == GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME ->
                GenUiAndroidRuntime.executeRenderNativeUiTool(
                    arguments = arguments,
                    toolCallId = renderTool.toolCallId,
                    sourceMessageId = currentAssistantId,
                    setting = setting,
                    arbiter = genUiArbiter,
                    scheduled = scheduled,
                )
            renderTool.toolName == GenUiNativeContract.RENDER_LIVE_WIDGET_TOOL_NAME ->
                GenUiAndroidRuntime.executeRenderLiveWidgetTool(
                    arguments = arguments,
                    toolCallId = renderTool.toolCallId,
                    sourceMessageId = currentAssistantId,
                    setting = setting,
                    arbiter = genUiArbiter,
                    liveExecutionAllowed = GenUiLiveSandbox.supportsMessageChannel(),
                    liveDocumentIssue = ::liveDocumentIssue,
                )
            else -> GenUiToolExecutionResult.Failure(
                "unknown_render_tool: Unsupported render tool ${renderTool.toolName}",
            )
        }
        val settledParts = when (result) {
            is GenUiToolExecutionResult.Success -> result.output
            is GenUiToolExecutionResult.Failure -> result.toToolOutputParts()
        }
        if (runId != null) {
            val effect = (preparedEffects[renderTool.toolCallId]
                ?: toolEffectLedger!!.getByToolCallId(renderTool.toolCallId)?.takeIf { it.runId == runId })
                ?.takeIf { it.status == ToolEffectStatus.PREPARED }
            if (effect != null) {
                runCatching {
                    when (result) {
                        is GenUiToolExecutionResult.Success -> {
                            toolEffectLedger!!.markStarted(effect.effectId, "auto")
                            toolEffectLedger.finish(
                                effectId = effect.effectId,
                                output = result.output,
                            )
                        }
                        is GenUiToolExecutionResult.Failure -> {
                            toolEffectLedger!!.fail(
                                effectId = effect.effectId,
                                errorCategory = "genui_validation_failed",
                                output = settledParts,
                            )
                        }
                    }
                }.onFailure { err ->
                    Log.w(TAG, "render tool ledger transition failed for ${effect.effectId}", err)
                }
            }
        }
        renderTool.copy(output = settledParts)
    }

    override fun run(session: GenerationRunSession): Flow<GenerationChunk> = flow {
        var parked = false
        try {
        coroutineScope {
        val settings = session.settings
        val model = session.model
        val inputTransformers = session.inputTransformers
        val outputTransformers = session.outputTransformers
        val memories = session.memories
        val maxSteps = session.maxSteps
        val processingStatus = session.processingStatus
        val autoApproveTools = session.autoApproveTools
        val autoApproveHighRiskTools = session.autoApproveHighRiskTools
        val autoApprovedToolNames = session.autoApprovedToolNames
        val invocationContext = session.invocationContext
        val conversation = session.conversation
        val consumeSteerMessages = session.consumeSteerMessages
        val interjectionController = session.interjectionController
        val hasPendingSteer: () -> Boolean = { interjectionController?.hasPendingSteer() == true }
        val drainSteer: suspend () -> List<UIMessage> = {
            interjectionController?.consumePendingSteer() ?: consumeSteerMessages()
        }
        var completedToolsCount = 0
        var preemptedThinkingRounds = 0
        val runId = session.runId
        app.amber.feature.tools.SharedScreenDisplays.restoreIntent(session.screenRunId, session.messages)
        val onTerminal = session.onTerminal
        val responsesResume = session.responsesResume
        val runKernelMessages = RunKernelMessages.from(context)
        // Step 6: the run's sandbox policy — read once, like every other
        // session field; the dispatcher enforces it on every execution.
        val executionPolicy = session.executionPolicy

        // Durable runtime path (P1-02 + P1-03): fixed for the whole run —
        // the flags are read once here, never mid-run.
        val durablePath = runId != null &&
            onTerminal != null &&
            toolEffectLedger != null &&
            capabilityFlags != null &&
            capabilityFlags.isEnabled(Capability.DurableToolEffects) &&
            capabilityFlags.isEnabled(Capability.TypedRunTerminal)

        // P2-01 capability permissions: fixed for the whole run. Non-null only
        // when the capability_permissions flag is on; null keeps the pre-P2-01
        // global normal/high-risk switch behavior untouched.
        val capabilityState = if (capabilityFlags?.isEnabled(Capability.CapabilityPermissions) == true &&
            capabilityPermissionStore != null
        ) {
            capabilityPermissionStore.state()
        } else {
            null
        }
        // These IDs come from the actual generation inputs. Workspace has no
        // identity in this call chain yet, so it intentionally remains unset;
        // no placeholder ID is allowed to make a scoped policy match.
        val permissionContext = CapabilityPermissionContext(
            assistantId = AMBER_AGENT_ID.toString(),
            conversationId = conversation?.id?.toString(),
            sessionId = runId,
        )

        var messages: List<UIMessage> = session.messages
        val baselineMessageIds = messages.mapTo(HashSet()) { it.id }
        val trigger = messages.lastOrNull { it.role == MessageRole.USER }
        val firstTurnUserId = trigger?.id
        val assignment = trigger?.cronAssignment()
        val scheduled = assignment != null
        val cron = CronUiRun.find(assignment, conversation?.id?.toString())?.takeIf {
            it.enabled && settings.generativeUi.enabled && settings.generativeUi.enableSemanticGeneration &&
                ModelAbility.TOOL in model.abilities
        }
        val genUiArbiter = app.amber.core.ai.generative.GenUiTurnArbiter(
            owner = app.amber.core.ai.generative.GenUiTurnOwnerKey(
                conversationId = conversation?.id?.toString().orEmpty(),
                branchNodeId = conversation?.id?.toString().orEmpty(),
                triggeringUserMessageId = firstTurnUserId?.toString().orEmpty(),
            ),
        ).also { arbiter ->
            app.amber.core.ai.generative.GenUiAndroidRuntime.seedArbiterFromTurn(
                arbiter = arbiter,
                messages = messages,
                triggeringUserMessageId = firstTurnUserId,
            )
            if (!scheduled && app.amber.core.ai.generative.GenerativeUiPlanner.widgetRequirement(settings.generativeUi, messages).required) {
                arbiter.reserve(
                    kind = app.amber.core.ai.generative.GenUiSurfaceSourceKind.REQUIRED_DELIVERY,
                    sourceId = "required_delivery",
                    candidateSurfaceId = "required_delivery",
                )
            }
        }
        fun mayOfferGenUi(currentMessages: List<UIMessage>): Boolean {
            if (scheduled) return cron != null
            val latestUserText = currentMessages.lastOrNull { it.role == MessageRole.USER }?.toText().orEmpty()
            return GenerativeUiPlanner.shouldOfferAutonomousNativeUi(
                setting = settings.generativeUi,
                messages = currentMessages,
                hasCompetingPrimarySurface = settings.transformers.miniAppEnabled &&
                    MiniAppPromptTransformer.isExplicitMiniAppRequest(latestUserText),
            )
        }
        fun currentPermissions() = permissionContext.copy(
            approvedScreenPackages = approvedScreenPackagesForTurn(runId, messages),
        )
        // Steers and host completion prompts append USER messages within the same run.
        val turnStartIndex = TurnTaintPolicy.turnStartIndex(messages, runId)
        fun isCurrentTurnTainted() = TurnTaintPolicy.isTurnTainted(messages, turnStartIndex)
        val continuation = session.backgroundContinuation?.takeIf {
            durablePath && responsesResume == null && session.localVoiceRound == null &&
                invocationContext == app.amber.feature.runtime.ToolInvocationContext.Normal &&
                executionPolicy == app.amber.feature.runtime.ExecutionPolicy.permissive()
        }
        val delegate = session.tools.firstOrNull { it.name == app.amber.feature.tools.TOOL_DELEGATE_TO }
        var attemptedTransfer = -1
        suspend fun tryTransfer(snapshot: List<UIMessage>): Boolean {
            if (continuation == null || delegate == null || attemptedTransfer == completedToolsCount || !continuation.atRisk() ||
                hasPendingSteer()) return false
            attemptedTransfer = completedToolsCount
            return try {
                continuation.transfer(snapshot) { text ->
                    val args = buildJsonObject { put("target", "cloud"); put("task", text) }
                    val call = UIMessagePart.Tool("background-transfer", delegate.name, args.toString())
                    val decision = toolDispatcher.resolveDecision(
                        delegate, call, autoApproveTools, autoApproveHighRiskTools, autoApprovedToolNames,
                        invocationContext, capabilityState, currentPermissions(),
                        turnTainted = isCurrentTurnTainted(), smartRiskReviewEnabled = session.smartRiskReviewEnabled,
                    )
                    autoApproveHighRiskTools && !session.smartRiskReviewEnabled &&
                        decision.action == app.amber.feature.runtime.PermissionDecisionAction.ALLOW &&
                        decision.source == "settings_unattended"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Cloud continuation unavailable: ${error.javaClass.simpleName}")
                false
            }
        }
        val approvalPlanner = ApprovalBatchPlanner(
            autoApproveHighRiskTools = autoApproveHighRiskTools,
            invocationContext = invocationContext,
            runId = runId,
            autoApprovalGate = autoApprovalGate,
            approvalTriage = approvalTriage,
            smartRiskReviewEnabled = session.smartRiskReviewEnabled,
            captureTarget = { toolDispatcher.captureApprovalTarget(it, runId) },
            resolveDecision = { toolDef, tool ->
                toolDispatcher.resolveDecision(
                    toolDef = toolDef,
                    tool = tool,
                    autoApproveTools = autoApproveTools,
                    autoApproveHighRiskTools = autoApproveHighRiskTools,
                    autoApprovedToolNames = autoApprovedToolNames,
                    invocationContext = invocationContext,
                    capabilityPermissions = capabilityState,
                    permissionContext = currentPermissions(),
                    turnTainted = isCurrentTurnTainted(),
                    smartRiskReviewEnabled = session.smartRiskReviewEnabled,
                )
            },
        )

        val runTools = if (assignment == null) session.tools else
            CronUiRun.toolsForReport(session.tools, assignment["cron_task_id"], cron)
        val toolExposure = ToolExposureState.from(runTools).apply {
            if (cron != null) exposeToolNames(listOf(GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME))
            restoreFromHistory(
                messages = messages,
                isToolAllowed = { tool ->
                    val capability = capabilityState?.let { tool.capability() }
                    capability == null ||
                        capabilityState.policyFor(capability, permissionContext)?.policy != CapabilityPolicy.DISABLED
                },
            )
        }
        // A setting change can resume a run that was already parked at the
        // approval gate. Keep the original Pending set separate from tools
        // emitted by the current provider round: only this persisted assistant
        // turn (and its deferred Auto siblings after a decision) may be
        // re-evaluated here, and only once at the beginning of this kernel
        // invocation. A composite tool that pauses again later must return to
        // WaitingUser instead of being retried in a loop.
        val initialPendingToolCallIds = messages.lastOrNull()
            ?.getTools()
            ?.filter { it.isPending && !it.isExecuted }
            ?.mapTo(mutableSetOf()) { it.toolCallId }
            .orEmpty()
        var terminal: GenerationTerminal? = null
        var brokeEarly = false
        var completionNudged = false

        // Duplicate-tool-call guard memory (aligned with the iOS ToolLoopGuard):
        // signature (toolName + argsDigest) → number of counted executions
        // this run, plus the toolCallIds already counted. On the durable path
        // the same runId can re-enter run() many times (approval round, crash
        // resume), so the tables are seeded from the write-ahead ledger —
        // FINISHED, non-failure effects of THIS runId are executions that
        // already happened, by the same standard the in-run counting below
        // applies.
        val toolCallHistory = ToolCallHistory(
            duplicateSameBatchMessage = runKernelMessages.duplicateSameBatchMessage,
            duplicateExistingMessage = runKernelMessages.duplicateExistingMessage,
        )
        if (durablePath) {
            toolCallHistory.seed(toolEffectLedger!!.listByRun(runId!!))
        }

        var stepIndex = 0
        while (stepIndex < maxSteps) {
            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            // Recipe import/rollback/delete may update the catalog while the
            // same generation is still looping. Refresh only at a model-round
            // boundary; the currently executing recipe keeps its definition
            // snapshot, while the next request sees the registry update.
            toolExposure.refreshDynamicTools()
            val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()
            // Composite tools (notably Recipe) can reach a nested approval
            // while their outer call is already executing. Persisted pending
            // state must stop the loop before another model request, just as
            // a model-produced approval does.
            val waitingTools = messages.lastOrNull()?.getTools()
                ?.filter { it.isPending }
                .orEmpty()
            // An Auto call can be deliberately deferred with a sibling that
            // needs approval: a batch stays intact until the user decides the
            // approval card. Only remember Auto calls when this same persisted
            // assistant turn already carries a pending or decided sibling.
            // A pure Auto turn may be a truncated provider emission, and must
            // never be promoted into execution by a later kernel invocation.
            val deferredAutoTools = if (pendingTools.isNotEmpty() || waitingTools.isNotEmpty()) {
                messages.lastOrNull()?.getTools()
                    ?.filter {
                        !it.isExecuted && it.approvalState == ToolApprovalState.Auto
                    }
                    .orEmpty()
            } else {
                emptyList()
            }
            // Keep definitions for already-persisted calls visible to this
            // step even when the lazy tool catalog has not exposed them yet.
            // They are needed only for the local approval re-check below; no
            // provider request is made until all waiting tools are settled.
            toolExposure.exposeToolNames((pendingTools + waitingTools + deferredAutoTools).map { it.toolName })
            val localRoundMessages = messages
            val localReply = session.localVoiceRound?.invoke(messages)
            val localCall = localReply?.getTools()?.singleOrNull()
            if (localCall != null) toolExposure.exposeToolNames(listOf(localCall.toolName))
            val exposedTools = toolExposure.toolsForStep()
            val toolDefinitionsForPending = exposedTools.associateBy { it.name }
            val resumeApproval = approvalPlanner.planResume(
                stepIndex = stepIndex,
                initialPendingToolCallIds = initialPendingToolCallIds,
                pendingTools = pendingTools,
                waitingTools = waitingTools,
                deferredAutoTools = deferredAutoTools,
                toolDefinitions = toolDefinitionsForPending,
                recentUserTexts = messages.filter { it.role == MessageRole.USER }.takeLast(3).map { it.toText() },
            )
            if (resumeApproval.approvalUpdates.isNotEmpty()) {
                val decisionsByCallId = resumeApproval.approvalUpdates.associateBy { it.toolCallId }
                val assistantTurn = messages.last()
                val approvalSnapshot = assistantTurn.copy(
                    parts = assistantTurn.parts.map { part ->
                        if (part is UIMessagePart.Tool) decisionsByCallId[part.toolCallId] ?: part else part
                    },
                )
                messages = messages.dropLast(1) + approvalSnapshot
                emit(GenerationChunk.Messages(messages))
                terminal = GenerationTerminal.WaitingUser
                brokeEarly = true
                break
            }
            val autoToolsReadyForDispatch = resumeApproval.readyTools
            val hasResumableTools = pendingTools.isNotEmpty() || autoToolsReadyForDispatch.isNotEmpty()
            val loopBudgetPrompt = AgentLoopBudgetPrompt.build(stepIndex = stepIndex, maxSteps = maxSteps)
            val shouldHideToolsForBudget = AgentLoopBudgetPrompt.shouldHideTools(
                stepIndex = stepIndex,
                maxSteps = maxSteps,
                hasResumableTools = hasResumableTools,
            )
            val genUiEligible = mayOfferGenUi(messages)
            // An uncertain local action may need prose, never a second dispatch on another display.
            val summarizeOnly = session.localVoiceRound != null && localReply == null && !hasPendingSteer() &&
                messages.lastOrNull()?.getTools()?.singleOrNull()?.let {
                    it.isExecuted && it.toolCallId == "voice_$firstTurnUserId"
                } == true
            val toolsInternal = if (shouldHideToolsForBudget || summarizeOnly) {
                emptyList()
            } else {
                exposedTools.filter { tool ->
                    when (tool.name) {
                        GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME -> genUiEligible
                        GenUiNativeContract.RENDER_LIVE_WIDGET_TOOL_NAME ->
                            genUiEligible && GenUiLiveSandbox.supportsMessageChannel()
                        else -> true
                    }
                }
            }
            // Speculative execution is disabled on the durable path: a
            // speculative run bypasses the write-ahead ledger (no prepare —
            // the transaction protocol requires execution to happen after
            // prepare) and starts before the truncation guard can judge the
            // reply (the guard requires execution to happen after its
            // verdict, so half-emitted truncated calls stay unexecuted).
            val speculativeRunner = if (!durablePath &&
                settings.speculativeToolExecution.enabled &&
                settings.streamOutput
            ) {
                SpeculativeToolRunner(
                    scope = this,
                    dispatcher = toolDispatcher,
                    maxConcurrentTools = settings.speculativeToolExecution.maxConcurrentTools,
                    invocationContext = invocationContext,
                    capabilityPermissions = capabilityState,
                    permissionContext = currentPermissions(),
                    executionPolicy = executionPolicy,
                )
            } else {
                null
            }

            val toolsToProcess: List<UIMessagePart.Tool>

            // Durable-path batch bookkeeping, populated only by the fresh-batch
            // branch below: the prepared write-ahead effects keyed by
            // toolCallId (approval metadata + guard-reject terminalization),
            // and the calls whose prepare() hit a protocol mismatch
            // (fail-closed — answered with a structured error, never executed).
            var preparedEffects: Map<String, ToolEffect> = emptyMap()
            var protocolFailures: List<UIMessagePart.Tool> = emptyList()

            // A newly enabled high-risk setting may release a Pending call
            // from the session snapshot. Deferred Auto siblings join the same
            // rechecked batch; any newly Pending tool above keeps the entire
            // batch at the human-input gate.
            if (autoToolsReadyForDispatch.isNotEmpty() &&
                (waitingTools.isEmpty() || resumeApproval.canReleaseWaitingToolsWithHighRisk)
            ) {
                Log.i(TAG, "rechecking ${autoToolsReadyForDispatch.size} persisted tool approvals")
                val dispatchableTools = (pendingTools + autoToolsReadyForDispatch)
                    .associateBy { it.toolCallId }
                toolsToProcess = messages.lastOrNull()?.getTools()
                    ?.mapNotNull { tool -> dispatchableTools[tool.toolCallId] }
                    .orEmpty()
            } else if (waitingTools.isNotEmpty()) {
                interjectionController?.onPhaseChanged(
                    phase = RunExecutionPhase.WAITING_APPROVAL,
                    activeToolName = waitingTools.firstOrNull()?.toolName,
                    completedToolCount = completedToolsCount,
                )
                terminal = GenerationTerminal.WaitingUser
                brokeEarly = true
                break
            // Skip generation if we have approved/denied tool calls to handle
            } else if (pendingTools.isEmpty()) {
                if (hasPendingSteer()) {
                    val preRoundSteer = drainSteer()
                    if (preRoundSteer.isNotEmpty()) {
                        messages = appendUniqueMessages(messages, preRoundSteer)
                        emit(GenerationChunk.Messages(messages))
                    }
                }
                interjectionController?.onPhaseChanged(
                    phase = RunExecutionPhase.THINKING,
                    activeToolName = null,
                    completedToolCount = completedToolsCount,
                )
                val preRoundMessages = messages
                if (stepIndex > 0 && tryTransfer(preRoundMessages)) {
                    brokeEarly = true
                    break
                }
                val allowsGenUiFence = !scheduled && ModelAbility.TOOL !in model.abilities && toolsInternal.isEmpty() &&
                    mayOfferGenUi(preRoundMessages)
                val preRoundMessageIds = preRoundMessages.mapTo(hashSetOf()) { it.id }
                var streamingVisualBaselineReady = false
                val roundRequest = GenerationRoundRequest(
                    settings = settings,
                    messages = messages,
                    transformers = inputTransformers,
                    model = model,
                    tools = toolsInternal,
                    memories = memories ?: emptyList(),
                    stream = settings.streamOutput,
                    processingStatus = processingStatus,
                    conversation = conversation,
                    // Check after draining steers, before any speculative request is dispatched.
                    speculativeRunner = speculativeRunner?.takeUnless { isCurrentTurnTainted() },
                    loopBudgetPrompt = loopBudgetPrompt,
                    // A stored Responses response can resume only the first
                    // model round; later rounds must start fresh requests.
                    responsesResume = responsesResume?.let {
                        if (stepIndex == 0) it else it.copy(resumeFrom = null)
                    },
                    // Step 5: thread the durable stream so each model round
                    // leaves a RequestSnapshot at the provider boundary —
                    // gated on the same durablePath that gates the tool
                    // lifecycle below.
                    runId = runId,
                    stepIndex = stepIndex,
                    events = session.toolLifecycleEvents,
                    durablePath = durablePath,
                    firstTurnUserId = firstTurnUserId,
                    budgetOwnerId = session.screenRunId ?: runId,
                    transientInternalUserPrompt = session.transientInternalUserPrompt?.takeIf { stepIndex == 0 },
                    extraSystemPrompt = session.extraSystemPrompt,
                    projectQuoteIds = session.projectQuoteIds,
                    useConversationContinuity = session.useConversationContinuity,
                )
                val nativePreview = if (!scheduled && genUiArbiter.checkpoint().winnerKind == null) {
                    app.amber.core.ai.generative.GenUiStreamingPreview(
                        fences = allowsGenUiFence,
                        tools = toolsInternal.any { it.name == GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME },
                    )
                } else null
                val transformRoundUpdate: suspend (GenerationUpdate) -> GenerationChunk.Messages = { update ->
                    messages = update.messages.transforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        settings = settings.transformers
                    )
                    val startedAt = if (BuildConfig.DEBUG) System.nanoTime() else 0L
                    val visualMessages = if (update.isStreamingTail && streamingVisualBaselineReady) {
                        messages.visualTransformsStreamingTail(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            settings = settings.transformers
                        )
                    } else {
                        streamingVisualBaselineReady = true
                        messages.visualTransforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            settings = settings.transformers
                        )
                    }
                    if (BuildConfig.DEBUG) {
                        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000.0
                        Log.d(
                            PERF_TAG,
                            "streamFlush kind=${if (update.isStreamingTail) "tail" else "full"} " +
                                "messages=${visualMessages.size} elapsedMs=${String.format(Locale.US, "%.2f", elapsedMs)}",
                        )
                    }
                    val projected = nativePreview?.project(visualMessages) ?: visualMessages
                    GenerationChunk.Messages(
                        messages = projected,
                        update = update.withMessages(projected),
                    )
                }
                // A local proposal replaces model selection only. Approval, ledger, cancellation,
                // tool dispatch and the normal assistant timeline still belong to this kernel.
                val useLocal = localReply != null && preRoundMessages === localRoundMessages &&
                    !hasPendingSteer() && (localCall == null ||
                    (stepIndex == 0 && toolsInternal.any { it.name == localCall.toolName }))
                val roundOutcome = if (useLocal) {
                    emit(transformRoundUpdate(GenerationUpdate.full(messages + checkNotNull(localReply))))
                    GenerationRoundOutcome(outputLimitReached = false)
                } else if (interjectionController == null && (continuation == null || stepIndex == 0)) {
                    roundEngine.generateRound(roundRequest) { update ->
                        emit(transformRoundUpdate(update))
                    }
                } else {
                    try {
                        coroutineScope {
                            val preempted = CompletableDeferred<Unit>()
                            val chunkChannel = Channel<GenerationChunk?>(Channel.RENDEZVOUS)
                            val roundJob = async {
                                try {
                                    roundEngine.generateRound(roundRequest) { update ->
                                        chunkChannel.send(transformRoundUpdate(update))
                                    }
                                } finally {
                                    chunkChannel.close()
                                }
                            }
                            val watcherJob = launch(start = CoroutineStart.UNDISPATCHED) {
                                if (interjectionController == null) return@launch
                                if (interjectionController.hasPendingSteer()) {
                                    preempted.complete(Unit)
                                    roundJob.cancel(RoundPreemptedBySteerException())
                                    return@launch
                                }
                                interjectionController.steerSignal.collect {
                                    if (interjectionController.hasPendingSteer()) {
                                        preempted.complete(Unit)
                                        roundJob.cancel(RoundPreemptedBySteerException())
                                        return@collect
                                    }
                                }
                            }
                            // Wake the same loop owner if a provider is waiting for its first token.
                            val backgroundWatcher = continuation?.takeIf { stepIndex > 0 }?.let { owner ->
                                launch {
                                    owner.atRiskFlow.collect { atRisk ->
                                        if (atRisk) try {
                                            chunkChannel.send(null)
                                        } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
                                            // The provider finished before the wake-up was consumed.
                                            return@collect
                                        }
                                    }
                                }
                            }
                            try {
                                // Emit strictly from the flow's own coroutine so SafeCollector's
                                // context invariant is preserved while roundJob can be preempted.
                                for (chunk in chunkChannel) {
                                    // The provider can still yield while Android withdraws background protection.
                                    // Stop this round before another batch can run or the draft can be finalized.
                                    val snapshot = (chunk as? GenerationChunk.Messages)?.messages ?: messages
                                    if (stepIndex > 0 && tryTransfer(snapshot)) {
                                        watcherJob.cancel()
                                        roundJob.cancel()
                                        roundJob.join()
                                        val drafts = snapshot.map { it.id }.filterNot { it in preRoundMessageIds }.toSet()
                                        messages = preRoundMessages
                                        emit(GenerationChunk.Messages(preRoundMessages, retractedMessageIds = drafts))
                                        return@coroutineScope null
                                    }
                                    if (chunk != null) emit(chunk)
                                }
                                val outcome = roundJob.await()
                                watcherJob.cancel()
                                outcome
                            } catch (cancelled: CancellationException) {
                                watcherJob.cancel()
                                chunkChannel.close()
                                if (preempted.isCompleted ||
                                    cancelled is RoundPreemptedBySteerException ||
                                    cancelled.cause is RoundPreemptedBySteerException
                                ) {
                                    throw RoundPreemptedBySteerException()
                                }
                                throw cancelled
                            } finally {
                                backgroundWatcher?.cancel()
                            }
                        }
                    } catch (_: RoundPreemptedBySteerException) {
                        val retractedIds = messages
                            .asSequence()
                            .map { it.id }
                            .filterNot { it in preRoundMessageIds }
                            .toSet()
                        messages = preRoundMessages
                        val steerMessages = drainSteer()
                        if (steerMessages.isNotEmpty()) {
                            messages = appendUniqueMessages(messages, steerMessages)
                        }
                        emit(
                            GenerationChunk.Messages(
                                messages = messages,
                                retractedMessageIds = retractedIds,
                            )
                        )
                        preemptedThinkingRounds++
                        if (preemptedThinkingRounds > MAX_PREEMPTED_THINKING_ROUNDS) {
                            stepIndex++
                        }
                        continue
                    }
                }
                if (roundOutcome == null) {
                    brokeEarly = true
                    break
                }
                val finalizedTurn = messages.visualTransforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    settings = settings.transformers
                ).onGenerationFinish(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    settings = settings.transformers
                )
                val completedAssistant = finalizedTurn.last().copy(
                    finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                )
                messages = finalizedTurn.dropLast(1) + completedAssistant
                emit(GenerationChunk.Messages(messages))

                // Truncation guard (aligned with the iOS reachedOutputLimit
                // semantics): a reply cut off by the output limit may carry
                // half-emitted tool calls whose JSON never completed —
                // executing them would act on truncated args. Stop before any
                // tool bookkeeping: no prepare, no approval gate, the calls
                // stay unexecuted. The guard note rides the plain-text channel
                // and the run settles as OUTPUT_LIMIT — a truncation is not a
                // completion.
                if (roundOutcome.outputLimitReached) {
                    val truncatedAssistant = messages.last().copy(
                        parts = messages.last().parts + UIMessagePart.Text(runKernelMessages.outputLimitNotice),
                    )
                    messages = messages.dropLast(1) + truncatedAssistant
                    emit(GenerationChunk.Messages(messages))
                    Log.i(TAG, "output limit reached; skipping the tool batch and finishing the run")
                    terminal = GenerationTerminal.OutputLimit
                    brokeEarly = true
                    break
                }

                val awaitingExecution = completedAssistant.getTools().filterNot { it.isExecuted }
                if (awaitingExecution.isEmpty()) {
                    if (messages.lastOrNull()?.parts?.any { it is UIMessagePart.Text && "genui" in it.text } == true) {
                        val finalizedGenUi = app.amber.core.ai.generative.GenUiAndroidRuntime.finalizeAssistantGenUiFences(
                            messages = messages,
                            baselineMessageIds = baselineMessageIds,
                            succeeded = true,
                            setting = settings.generativeUi,
                            allowsNativeFence = allowsGenUiFence,
                            allowLiveMode = allowsGenUiFence && settings.generativeUi.enableLiveWidgets &&
                                GenUiLiveSandbox.supportsMessageChannel(),
                            liveDocumentIssue = ::liveDocumentIssue,
                        )
                        if (finalizedGenUi != messages) {
                            messages = finalizedGenUi
                            emit(GenerationChunk.Messages(messages))
                        }
                    }
                    // 下一步仍能调用工具（非 FINAL 预算阶段）时才续跑，否则续跑也无法运行检查。
                    if (!useLocal && completionCheck != null &&
                        !completionNudged &&
                        stepIndex < maxSteps - 1 &&
                        app.amber.feature.runtime.AgentLoopBudgetPrompt.stage(stepIndex + 1, maxSteps) !=
                        app.amber.feature.runtime.AgentLoopBudgetStage.FINAL &&
                        completionCheck.shouldContinue(messages, runId, ::toolOutputIsFailure)
                    ) {
                        completionNudged = true
                        // 以一条可见的用户消息续跑：请求以 user 收尾（不构成 assistant 预填），
                        // 续跑输出新开一条 assistant 消息；与 steer 并入同一路径。
                        messages = appendUniqueMessages(
                            messages + UIMessage.user(runKernelMessages.completionCheckPrompt),
                            drainSteer(),
                        )
                        emit(GenerationChunk.Messages(messages))
                        stepIndex++
                        continue
                    }
                    if (stepIndex < maxSteps - 1) {
                        val steerAtTurnEnd = drainSteer()
                        if (steerAtTurnEnd.isNotEmpty()) {
                            messages = appendUniqueMessages(messages, steerAtTurnEnd)
                            emit(GenerationChunk.Messages(messages))
                            stepIndex++
                            continue
                        }
                    }
                    brokeEarly = true
                    break
                }

                // P1-02 write-ahead: validate + digest + persist PREPARED before
                // approval is shown. Idempotent per (runId, toolCallId) — a
                // resumed approval round reuses the same effect. A prepare that
                // hits a protocol mismatch (the callId is already bound to a
                // different tool or args) fails closed: the call is collected
                // into [protocolFailures] with a structured error instead of
                // executing against the old binding.
                if (durablePath) {
                    val messageId = messages.lastOrNull()?.id?.toString()
                    val effects = LinkedHashMap<String, ToolEffect>()
                    val failures = mutableListOf<UIMessagePart.Tool>()
                    for (tool in awaitingExecution) {
                        val toolDef = toolsInternal.find { it.name == tool.toolName }
                        try {
                            val effect = toolEffectLedger.prepare(
                                runId = runId,
                                turnId = stepIndex,
                                toolCallId = tool.toolCallId,
                                toolName = tool.toolName,
                                input = tool.input,
                                effectClass = toolDef?.effectClass(tool.input) ?: ToolEffectClass.NON_IDEMPOTENT_WRITE,
                                messagePersistenceCursor = messageId,
                            )
                            effects[tool.toolCallId] = effect
                        } catch (e: ToolEffectProtocolMismatchException) {
                            Log.w(
                                TAG,
                                "tool effect protocol mismatch for ${tool.toolCallId}; failing the call closed",
                                e,
                            )
                            failures += tool.copy(
                                output = listOf(UIMessagePart.Text(protocolMismatchOutput(runKernelMessages))),
                            )
                        }
                    }
                    preparedEffects = effects
                    protocolFailures = failures
                }
                // Step 3: the tool lifecycle enters the protocol event stream
                // here, aligned with the ledger by effectId. Prepared fires
                // before approval is shown; Started/Finished come from the
                // dispatcher around execution. Durable path only — without a
                // ledger there is no effectId to align with.
                if (durablePath) {
                    preparedEffects.values.forEach { effect ->
                        session.toolLifecycleEvents?.commit(
                            app.amber.core.agent.runtime.ToolLifecycleEvent.Prepared(
                                effectId = effect.effectId,
                                toolCallId = effect.toolCallId,
                                toolName = effect.toolName,
                                effectClass = effect.effectClass.name,
                                argsDigest = effect.argsDigest,
                            ),
                        )
                    }
                }

                // Protocol-mismatched calls are settled immediately: their
                // structured error output joins the assistant turn now, so it
                // is in the conversation whichever way the batch ends (an
                // approval park must not swallow it). They are also carried in
                // [protocolFailures] into the batch results below, which keeps
                // the loop alive for a follow-up model round.
                if (protocolFailures.isNotEmpty()) {
                    val failedByCallId = protocolFailures.associateBy(UIMessagePart.Tool::toolCallId)
                    val settledAssistant = messages.last().copy(
                        parts = messages.last().parts.map { part ->
                            if (part is UIMessagePart.Tool) failedByCallId[part.toolCallId] ?: part else part
                        },
                    )
                    messages = messages.dropLast(1) + settledAssistant
                    emit(GenerationChunk.Messages(messages))
                }

                // Check for tools that need approval. Protocol-mismatched
                // calls are already settled (structured error, merged with the
                // batch results below) — they never reach the approval gate.
                val mismatchedCallIds = protocolFailures.map(UIMessagePart.Tool::toolCallId).toSet()
                val freshApproval = approvalPlanner.planFresh(
                    tools = awaitingExecution.filterNot { it.toolCallId in mismatchedCallIds },
                    toolDefinitions = toolsInternal,
                    preparedEffectIds = preparedEffects.mapValues { it.value.effectId },
                    recentUserTexts = messages.filter { it.role == MessageRole.USER }.takeLast(3).map { it.toText() },
                )
                val updatedTools = freshApproval.updatedTools

                if (updatedTools != awaitingExecution) {
                    val decisionsByCallId = updatedTools.associateBy(UIMessagePart.Tool::toolCallId)
                    val assistantTurn = messages.last()
                    val approvalSnapshot = assistantTurn.copy(
                        parts = assistantTurn.parts.map { part ->
                            if (part is UIMessagePart.Tool) decisionsByCallId[part.toolCallId] ?: part else part
                        },
                    )
                    messages = messages.dropLast(1) + approvalSnapshot
                    emit(GenerationChunk.Messages(messages))
                }

                if (freshApproval.hasPendingApproval) {
                    Log.i(TAG, "run paused for tool approval")
                    interjectionController?.onPhaseChanged(
                        phase = RunExecutionPhase.WAITING_APPROVAL,
                        activeToolName = updatedTools.firstOrNull { it.isPending }?.toolName,
                        completedToolCount = completedToolsCount,
                    )
                    terminal = GenerationTerminal.WaitingUser
                    brokeEarly = true
                    break
                }

                toolsToProcess = updatedTools
            } else {
                Log.i(TAG, "run resuming ${pendingTools.size} decided tool calls")
                toolsToProcess = pendingTools
            }

            // Guard duplicate actions before execution, while allowing fresh
            // observation calls to see changes made since a previous step.
            val classification = toolCallHistory.classify(toolsToProcess)
            val stoppingTool = classification.stopping
            // Durable path: terminalize the write-ahead effects of the calls
            // the guard rejects. Skipped/stopped calls never reach the
            // dispatcher, so their PREPARED rows would otherwise never see
            // another transition (retention only sweeps terminal rows;
            // recovery deliberately leaves PREPARED alone for approval
            // parks). FAILED is terminal, retention-collectible, and never
            // counted by the FINISHED-only guard rebuild.
            if (durablePath) {
                failGuardRejectedEffects(
                    ledger = toolEffectLedger!!,
                    runId = runId!!,
                    preparedEffects = preparedEffects,
                    tools = classification.skipped,
                    errorCategory = "duplicate_skipped",
                )
                if (stoppingTool != null) {
                    failGuardRejectedEffects(
                        ledger = toolEffectLedger,
                        runId = runId,
                        preparedEffects = preparedEffects,
                        tools = listOf(stoppingTool),
                        errorCategory = "duplicate_stopped",
                    )
                }
            }
            // NOTE: the guard stop itself (guard note + GuardStopped terminal)
            // lands AFTER the batch below has settled, so the first occurrence
            // of the stopping signature executes and its result persists.

            // Handle tools (execute approved tools, handle denied tools).
            // Protocol-mismatched calls ride the same result channel as
            // guard-skipped ones: pre-settled outputs merged into the
            // assistant turn below, failure-class so the guard never counts
            // them, and the loop continues so the model can react. The batch
            // dispatches EVEN when the guard found a stopping call — the
            // first occurrence of the stopping signature is a legitimate
            // call ("本批首个执行"); the stop lands after its result settled.
            val toolDefinitionsForBatch = if (autoToolsReadyForDispatch.isNotEmpty()) {
                // Budget hiding applies to provider exposure only. The
                // already-persisted call still needs its current definition
                // for this local resume execution.
                toolDefinitionsForPending
            } else {
                toolsInternal.associateBy { it.name }
            }
            val (renderToExecute, businessToExecute) = classification.toExecute.partition {
                app.amber.core.ai.generative.GenUiNativeContract.isRenderToolName(it.toolName)
            }
            genUiArbiter.beginToolBatch(businessToExecute.size)
            val businessExecutedRaw = if (businessToExecute.isEmpty()) {
                emptyList()
            } else {
                toolDispatcher.executeBatch(
                    tools = businessToExecute,
                    toolDefinitions = toolDefinitionsForBatch,
                    autoApproveTools = autoApproveTools,
                    autoApproveHighRiskTools = autoApproveHighRiskTools,
                    autoApprovedToolNames = autoApprovedToolNames,
                    invocationContext = invocationContext,
                    prefetchedTools = speculativeRunner?.reusableResults(toolsToProcess).orEmpty(),
                    retrySetting = settings.generationRetry,
                    ledgerContext = if (durablePath) {
                        ToolLedgerContext(
                            runId = runId!!,
                            turnId = stepIndex,
                            ledger = toolEffectLedger!!,
                            messagePersistenceCursor = messages.lastOrNull()?.id?.toString(),
                            userMessageId = messages.lastOrNull { it.role == MessageRole.USER }?.id?.toString(),
                            events = session.toolLifecycleEvents,
                            preparedEffects = preparedEffects,
                        )
                    } else {
                        null
                    },
                    capabilityPermissions = capabilityState,
                    approvalHistoryFor = { tool ->
                        capabilityPermissionStore.takeIf { capabilityState != null || tool.requiresIndividualScreenApproval() }
                    },
                    permissionContext = currentPermissions(),
                    executionPolicy = executionPolicy,
                    shouldAbortRemaining = hasPendingSteer,
                    onToolStarted = { toolName ->
                        activityStore?.recordToolExecutionStarted(conversation?.id?.toString(), toolName)
                        interjectionController?.onPhaseChanged(
                            phase = RunExecutionPhase.EXECUTING_TOOLS,
                            activeToolName = toolName,
                            completedToolCount = completedToolsCount,
                        )
                    },
                    onToolFinished = { toolName ->
                        activityStore?.recordToolExecutionFinished(conversation?.id?.toString(), toolName)
                        completedToolsCount++
                        interjectionController?.onPhaseChanged(
                            phase = RunExecutionPhase.EXECUTING_TOOLS,
                            activeToolName = null,
                            completedToolCount = completedToolsCount,
                        )
                    },
                    turnTainted = isCurrentTurnTainted(),
                    smartRiskReviewEnabled = session.smartRiskReviewEnabled,
                )
            }
            val currentAssistantId = messages.lastOrNull()?.id?.toString().orEmpty()
            val currentUserPrompt = messages.lastOrNull { it.role == MessageRole.USER }?.toText().orEmpty()
            val businessExecuted = businessExecutedRaw.map { settledTool ->
                genUiArbiter.markBusinessToolSettled()
                if (!scheduled && !toolOutputIsFailure(settledTool.output)) {
                    app.amber.core.ai.generative.GenUiAndroidRuntime.attachDirectBoundSurfaceIfEligible(
                        tool = settledTool,
                        userPrompt = currentUserPrompt,
                        sourceMessageId = currentAssistantId,
                        setting = settings.generativeUi,
                        arbiter = genUiArbiter,
                    )
                } else {
                    settledTool
                }
            }
            val renderExecuted = executeRenderTools(
                renderToExecute, toolDefinitionsForBatch.keys, currentAssistantId, settings.generativeUi,
                genUiArbiter, preparedEffects, runId.takeIf { durablePath }, scheduled,
                cron?.takeIf { toolsToProcess.size == 1 },
            )
            // A standalone scheduled report is the conclusion. Keep a readable fallback even
            // if the supplied layout is invalid, without asking the model for a repair round.
            val cronRender = renderExecuted.singleOrNull()?.takeIf {
                scheduled && toolsToProcess.size == 1 && it.toolName == GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME
            }
            val cronFallback = cronRender?.cronFallback()
            val settledByCallId = (businessExecuted + renderExecuted).associateBy(UIMessagePart.Tool::toolCallId)
            val orderedExecuted = classification.toExecute.mapNotNull { settledByCallId[it.toolCallId] }
            val rawExecutedTools = protocolFailures + classification.skipped + orderedExecuted
            val executedTools = scriptJudgment?.annotate(rawExecutedTools, runId) ?: rawExecutedTools

            if (executedTools.isNotEmpty()) {
                toolExposure.observeExecutedTools(executedTools)

                toolCallHistory.recordSettled(executedTools)

                val resultsByCallId = executedTools.associateBy(UIMessagePart.Tool::toolCallId)
                val currentAssistant = messages.last()
                val mergedAssistant = currentAssistant.copy(
                    parts = currentAssistant.parts.flatMap { part ->
                        val settled = (part as? UIMessagePart.Tool)?.let { resultsByCallId[it.toolCallId] }
                        val clip = settled?.sentVoice()
                        if (clip == null) listOf(settled ?: part)
                        else listOf(settled.copy(output = listOf(UIMessagePart.Text("语音已发送"))), clip)
                    },
                )
                messages = messages.dropLast(1) + if (cronRender != null && cronFallback != null &&
                    (isSilentCronReply(cronFallback) || GenUiAndroidRuntime.toolSurfaceJson(cronRender) == null)
                ) {
                    // A transition phrase is not the report. In particular it must never prefix a silent sentinel.
                    mergedAssistant.copy(parts = mergedAssistant.parts.filterNot { it is UIMessagePart.Text } +
                        UIMessagePart.Text(cronFallback))
                } else mergedAssistant
                // Write-only credentials must not survive in the transcript:
                // the call is now settled, so mask its credential arguments
                // before this turn is projected, checkpointed, exported or
                // summarised. Pending calls keep their args for approval
                // resume and are masked by the UI instead.
                val credentialSettled = messages.withSettledCredentialsRedacted()
                if (credentialSettled !== messages) messages = credentialSettled
                val visibleToolResults = messages.transforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    settings = settings.transformers,
                )
                emit(GenerationChunk.Messages(visibleToolResults))
            }

            // The guard stop, settled after the batch: the loop ends with the
            // guard note and its own terminal — never a silent completion.
            if (stoppingTool != null) {
                val currentAssistant = messages.last()
                val stoppedAssistant = currentAssistant.copy(
                    parts = currentAssistant.parts.map { part ->
                        if (part is UIMessagePart.Tool && part.toolCallId == stoppingTool.toolCallId) {
                            stoppingTool
                        } else {
                            part
                        }
                    } + UIMessagePart.Text(runKernelMessages.duplicateToolCallNotice),
                )
                messages = messages.dropLast(1) + stoppedAssistant
                emit(GenerationChunk.Messages(messages))
                Log.i(TAG, "duplicate tool call stopped the run (${stoppingTool.toolName} ${stoppingTool.toolCallId})")
                terminal = GenerationTerminal.GuardStopped(DUPLICATE_TOOL_CALL_GUARD_REASON)
                brokeEarly = true
                break
            }

            if (executedTools.isEmpty()) {
                // 当前不可达：带审批的批次已在上面 hasPendingApproval 处 break；
                // 恢复路径只含可恢复（可立即执行）的工具；被拒工具也会带上
                // denied 输出计入 executedTools。它与历史 bug 逐字同形——若
                // 未来移除先行守卫使本分支复活，必须按无进展回合收尾
                // （terminal 保持 null、brokeEarly），而不是误标 WaitingUser
                // 把不进展的循环伪装成等待用户。
                brokeEarly = true
                break
            }

            if (cronRender != null) {
                checkNotNull(cronFallback) { context.getString(R.string.cron_missing_report) }
                brokeEarly = true
                break
            }
            val steerMessages = drainSteer()
            if (steerMessages.isNotEmpty()) {
                messages = appendUniqueMessages(messages, steerMessages)
                emit(GenerationChunk.Messages(messages))
            } else if (executedTools.singleOrNull()?.endsTurnWithVoice() == true) {
                brokeEarly = true
                break
            }
            stepIndex++
        }

        // The loop ran out of step budget without breaking: the model still
        // had work in flight — STEP_LIMIT, never COMPLETED.
        if (!brokeEarly && terminal == null) {
            terminal = GenerationTerminal.StepLimit
        }
        if (terminal != null) {
            runCatching { onTerminal?.invoke(terminal) }
                .onFailure { error -> Log.w(TAG, "onTerminal failed", error) }
        }

        parked = terminal == GenerationTerminal.WaitingUser
        }
        } finally {
            // Contract 2026-12-03 §4: decouple virtual display lifecycle from a single Agent reply.
            // Keep the virtual display alive until explicit user stop, 5 min idle timeout, or app exit.
            if (!parked) app.amber.feature.tools.SharedScreenDisplays.onTurnFinished(session.screenRunId)
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Structured output attached to a call whose write-ahead prepare hit a
     * ledger protocol mismatch (the toolCallId is already bound to a
     * different tool or args). "error" is failure-class: the call is never
     * executed and never counted by the duplicate guard.
     */
    private fun protocolMismatchOutput(runKernelMessages: RunKernelMessages): String = buildJsonObject {
        put("status", "error")
        put("reason", "tool_effect_protocol_mismatch")
        put(
            "message",
            runKernelMessages.protocolMismatchMessage,
        )
    }.toString()

    /**
     * Terminalizes the write-ahead effects of guard-rejected calls (skipped
     * and stopped duplicates, durable path only). Those calls never reach the
     * dispatcher, so without this their PREPARED rows would never transition
     * again: retention only sweeps terminal rows and recovery deliberately
     * leaves PREPARED alone ("re-enters approval/execution" — true for
     * approval parks, which break BEFORE classification, not for guard
     * rejects). Only PREPARED rows are failed — a FINISHED row that prepare
     * reused (the finished re-emission shape) stays untouched — and FAILED is
     * never counted by the FINISHED-only guard rebuild, so a failed skip does
     * not escalate future repeats. The resume path has no preparedEffects
     * entry (its prepare happened in a previous run() invocation), so the
     * lookup falls back to the ledger row bound to this runId.
     */
    private suspend fun failGuardRejectedEffects(
        ledger: ToolEffectLedger,
        runId: String,
        preparedEffects: Map<String, ToolEffect>,
        tools: List<UIMessagePart.Tool>,
        errorCategory: String,
    ) {
        for (tool in tools) {
            val effect = (preparedEffects[tool.toolCallId]
                ?: ledger.getByToolCallId(tool.toolCallId)?.takeIf { it.runId == runId })
                ?.takeIf { it.status == ToolEffectStatus.PREPARED }
                ?: continue
            runCatching { ledger.fail(effect.effectId, errorCategory) }
                .onFailure { error ->
                    Log.w(TAG, "guard-reject effect terminalization failed for ${effect.effectId}", error)
                }
        }
    }

    private fun appendUniqueMessages(
        current: List<UIMessage>,
        additions: List<UIMessage>,
    ): List<UIMessage> {
        if (additions.isEmpty()) return current
        val existingIds = current.mapTo(hashSetOf()) { it.id }
        val fresh = additions.filterNot { it.id in existingIds }
        return if (fresh.isEmpty()) current else current + fresh
    }
}

private fun UIMessagePart.Tool.endsTurnWithVoice() =
    sentVoice() != null && (inputAsJson() as? JsonObject)?.get("continue_after_send") != JsonPrimitive(true)

private fun UIMessagePart.Tool.sentVoice(): UIMessagePart.Audio? =
    (output.singleOrNull() as? UIMessagePart.Audio)?.takeIf {
        toolName == app.amber.feature.tools.SEND_VOICE_MESSAGE && it.voiceClip() != null
    }
