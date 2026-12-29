package app.amber.feature.runtime

import android.util.Log
import app.amber.feature.recipe.BlockPath
import app.amber.feature.recipe.DirectScriptApproval
import app.amber.feature.recipe.RecipeRegistry
import app.amber.feature.plugin.PluginInvocation
import app.amber.feature.plugin.PluginNames
import app.amber.feature.tools.Capability
import app.amber.feature.tools.CapabilityPolicy
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.AgentEventWriter
import app.amber.core.agent.runtime.ToolLifecycleEvent
import app.amber.feature.runtime.toAgentToolFailurePayload
import app.amber.core.ai.GenerationFailureClassifier
import app.amber.core.ai.GenerationRetrySetting
import app.amber.core.automation.AmberAccessibilityService
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.effectClass
import app.amber.feature.tools.invocationPolicy
import app.amber.feature.tools.isAccessibilityL3ActionTool

internal const val SCREEN_TARGET_PACKAGE = "accessibility_target_app"
internal const val SCREEN_TARGET_CONTROL_ID = "virtual_control_id"

/** Present only while dispatching an authorized screen_run_goal. Never taken from model input. */
internal object ApprovedScreenGoal : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    object Key : kotlin.coroutines.CoroutineContext.Key<ApprovedScreenGoal>
}

/** Carries the enclosing turn's taint across the recipe tool callback, outside model arguments. */
internal object TaintedRecipeTurn : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    object Key : kotlin.coroutines.CoroutineContext.Key<TaintedRecipeTurn>
}

private const val TAG = "AgentToolDispatcher"

/** Ledger/event errorCategory for sandbox denials (distinct from approval_denied). */
const val POLICY_DENIED_EFFECT_CATEGORY = "policy_denied"
/** Ledger/event errorCategory for tool calls skipped due to live interjection replan. */
const val REPLAN_REQUIRED_EFFECT_CATEGORY = "replan_required"

/** Metadata binding a pending composite resume to its original checkpoint. */
const val TOOL_RESUME_PROVENANCE_METADATA_KEY = "__amber_recipe_resume_provenance"
private const val RECIPE_CHECKPOINT_INPUT_KEY = "__amber_recipe_checkpoint"
private const val RECIPE_RESUME_APPROVED_INPUT_KEY = "__amber_recipe_resume_approved"
private const val RECIPE_INVOCATION_INPUT_KEY = "__amber_recipe_invocation"

/**
 * Ledger write-ahead context for one generation run (P1-02). Non-null only
 * when the durable runtime path is active; a run keeps the same context from
 * start to finish (the runId is never swapped mid-run).
 */
data class ToolLedgerContext(
    val runId: String,
    val turnId: Int,
    val ledger: ToolEffectLedger,
    val messagePersistenceCursor: String? = null,
    val userMessageId: String? = null,
    /**
     * Step 3 protocol event sink: every ledger transition below also emits a
     * [ToolLifecycleEvent] carrying the same effectId, so the run's event
     * stream and the write-ahead ledger describe the same execution. Null
     * keeps the run event-silent. Writers must be fail-safe (the production
     * writers are); an event failure must never break tool execution.
     */
    val events: AgentEventWriter? = null,
    /**
     * Kernel write-ahead effects already prepared in this turn keyed by `toolCallId`.
     * When a matching PREPARED effect is present for `(runId, toolName, argsDigest)`,
     * [AgentToolDispatcher] can skip preparing it again after checking the persisted state.
     */
    val preparedEffects: Map<String, ToolEffect> = emptyMap(),
) {
    suspend fun emitLifecycle(event: ToolLifecycleEvent) {
        events?.commit(event)
    }
}

/**
 * A composite tool reached a nested human-approval checkpoint before it
 * performed the requested operation. The dispatcher turns this into the
 * normal top-level pending tool state so the run coordinator can persist
 * WAITING_USER and resume the same call later.
 */
class ToolExecutionPause(
    val resumeInput: String,
    message: String,
    val resumeProvenance: String? = null,
) : RuntimeException(message)

class AgentToolDispatcher(
    private val json: Json,
    private val permissionDecisionResolver: PermissionDecisionResolver,
    private val hooks: List<ToolInvocationHook> = emptyList(),
    private val sshApprovalTargetGuard: SshApprovalTargetGuard? = null,
    private val observabilityStore: app.amber.feature.plugin.PluginObservabilityStore? = null,
    private val recipeRegistry: RecipeRegistry? = null,
    private val activeScreenPackage: suspend () -> String? = {
        AmberAccessibilityService.getActiveService()?.let { service ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { service.activePackageName() }
        }
    },
) {
    private fun targetsForegroundScreen(name: String): Boolean = isAccessibilityL3ActionTool(name) &&
        name !in setOf("screen_open_app", "screen_add_app", "screen_run_flow", "screen_run_goal", "screen_open_url", "screen_home")

    suspend fun captureApprovalTarget(tool: UIMessagePart.Tool, runId: String? = null): UIMessagePart.Tool {
        if (tool.toolName.startsWith("script__")) {
            val record = recipeRegistry?.installedSnapshot()?.singleOrNull {
                it.name == "script:" + tool.toolName.removePrefix("script__")
            } ?: return tool
            val target = DirectScriptApproval.target(tool, record.digest)
            return tool.copy(metadata = JsonObject(tool.metadata.orEmpty() + (DirectScriptApproval.KEY to JsonPrimitive(target))))
        }
        val sshCaptured = sshApprovalTargetGuard?.capture(tool) ?: tool
        if (!targetsForegroundScreen(sshCaptured.toolName)) return sshCaptured
        val display = app.amber.feature.tools.SharedScreenDisplays.get(runId)
        val activePackage = display?.live?.packageName ?: activeScreenPackage()
        val metadata = sshCaptured.metadata.orEmpty().toMutableMap()
        metadata.remove(SCREEN_TARGET_CONTROL_ID)
        if (display != null) metadata[SCREEN_TARGET_CONTROL_ID] = JsonPrimitive(display.live.controlId)
        // Only the service's observation can identify the foreground app for an implicit action.
        if (activePackage.isNullOrEmpty()) metadata.remove(SCREEN_TARGET_PACKAGE)
        else metadata[SCREEN_TARGET_PACKAGE] = JsonPrimitive(activePackage)
        return sshCaptured.copy(metadata = JsonObject(metadata))
    }

    fun resolveDecision(
        toolDef: Tool?,
        tool: UIMessagePart.Tool,
        autoApproveTools: Boolean,
        autoApproveHighRiskTools: Boolean = false,
        autoApprovedToolNames: Set<String> = emptySet(),
        invocationContext: ToolInvocationContext = ToolInvocationContext.Normal,
        capabilityPermissions: CapabilityPermissionState? = null,
        permissionContext: CapabilityPermissionContext? = null,
        turnTainted: Boolean = false,
        smartRiskReviewEnabled: Boolean = false,
    ): PermissionDecision = permissionDecisionResolver.resolve(
        toolDef = toolDef,
        tool = tool,
        autoApproveTools = autoApproveTools,
        autoApproveHighRiskTools = autoApproveHighRiskTools,
        accessibilityDelegationGranted = (tool.toolName == "screen_run_goal" || tool.toolName == "screen_open_app") &&
            ((tool.inputAsJson() as? JsonObject)?.get("package_name") as? JsonPrimitive)?.content in
                permissionContext?.approvedScreenPackages.orEmpty(),
        autoApprovedToolNames = autoApprovedToolNames,
        invocationContext = invocationContext,
        capabilityPermissions = capabilityPermissions,
        permissionContext = permissionContext,
        turnTainted = turnTainted,
        smartRiskReviewEnabled = smartRiskReviewEnabled,
    )

    suspend fun executeBatch(
        tools: List<UIMessagePart.Tool>,
        toolDefinitions: Map<String, Tool>,
        autoApproveTools: Boolean,
        autoApproveHighRiskTools: Boolean = false,
        autoApprovedToolNames: Set<String> = emptySet(),
        invocationContext: ToolInvocationContext = ToolInvocationContext.Normal,
        prefetchedTools: Map<String, UIMessagePart.Tool> = emptyMap(),
        retrySetting: GenerationRetrySetting = GenerationRetrySetting(enabled = false),
        ledgerContext: ToolLedgerContext? = null,
        capabilityPermissions: CapabilityPermissionState? = null,
        approvalHistoryFor: (UIMessagePart.Tool) -> CapabilityPermissionStore? = { null },
        permissionContext: CapabilityPermissionContext? = null,
        executionPolicy: ExecutionPolicy = ExecutionPolicy.permissive(),
        shouldAbortRemaining: () -> Boolean = { false },
        onToolStarted: ((toolName: String) -> Unit)? = null,
        onToolFinished: ((toolName: String) -> Unit)? = null,
        turnTainted: Boolean = false,
        smartRiskReviewEnabled: Boolean = false,
    ): List<UIMessagePart.Tool> {
        val reused = tools.mapNotNull { tool ->
            prefetchedTools[tool.toolCallId]?.takeIf { prefetched ->
                prefetched.toolName == tool.toolName && prefetched.input == tool.input && prefetched.output.isNotEmpty()
            }
        }
        val reusedIds = reused.mapTo(HashSet()) { it.toolCallId }
        val remaining = tools.filterNot { tool -> tool.toolCallId in reusedIds }
        if (remaining.isEmpty()) return reused
        val executed = if (
            remaining.size > 1 &&
            remaining.all { tool -> canRunInParallel(tool, toolDefinitions[tool.toolName]) }
        ) {
            coroutineScope {
                // parallelGroup is a scheduling eligibility label for ordinary
                // read tools, but only a WebMount session represents a shared
                // resource that needs serialization within this batch.
                val webMountGroups = remaining
                    .filter { it.toolName.startsWith("wm_") }
                    .associateWith { tool ->
                        checkNotNull(
                            toolDefinitions[tool.toolName]
                                ?.invocationPolicy(tool.input)
                                ?.parallelGroup,
                        ) { "Parallel tool is missing its group: ${tool.toolName}" }
                    }
                val groupLocks = webMountGroups.values
                    .distinct()
                    .associateWith { Mutex() }
                remaining.map { tool ->
                    async {
                        val executeTool: suspend () -> UIMessagePart.Tool? = {
                            if (shouldAbortRemaining()) {
                                skipToolForReplan(ledgerContext, tool)
                            } else {
                                onToolStarted?.invoke(tool.toolName)
                                try {
                                    execute(
                                        tool = tool,
                                        toolDef = toolDefinitions[tool.toolName],
                                        autoApproveTools = autoApproveTools,
                                        autoApproveHighRiskTools = autoApproveHighRiskTools,
                                        autoApprovedToolNames = autoApprovedToolNames,
                                        invocationContext = invocationContext,
                                        retrySetting = retrySetting,
                                        ledgerContext = ledgerContext,
                                        capabilityPermissions = capabilityPermissions,
                                        approvalHistory = approvalHistoryFor(tool),
                                        permissionContext = permissionContext,
                                        executionPolicy = executionPolicy,
                                        turnTainted = turnTainted,
                                        smartRiskReviewEnabled = smartRiskReviewEnabled,
                                    )
                                } finally {
                                    onToolFinished?.invoke(tool.toolName)
                                }
                            }
                        }
                        val group = webMountGroups[tool]
                        if (group == null) {
                            executeTool()
                        } else {
                            val lock = groupLocks.getValue(group)
                            lock.lock()
                            try {
                                executeTool()
                            } finally {
                                lock.unlock()
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        } else {
            val executed = ArrayList<UIMessagePart.Tool>()
            remaining.forEach { tool ->
                if (shouldAbortRemaining()) {
                    executed += skipToolForReplan(ledgerContext, tool)
                } else {
                    onToolStarted?.invoke(tool.toolName)
                    val result = try {
                        execute(
                            tool = tool,
                            toolDef = toolDefinitions[tool.toolName],
                            autoApproveTools = autoApproveTools,
                            autoApproveHighRiskTools = autoApproveHighRiskTools,
                            autoApprovedToolNames = autoApprovedToolNames,
                            invocationContext = invocationContext,
                            retrySetting = retrySetting,
                            ledgerContext = ledgerContext,
                            capabilityPermissions = capabilityPermissions,
                            approvalHistory = approvalHistoryFor(tool),
                            permissionContext = permissionContext,
                            executionPolicy = executionPolicy,
                            turnTainted = turnTainted,
                            smartRiskReviewEnabled = smartRiskReviewEnabled,
                        )
                    } finally {
                        onToolFinished?.invoke(tool.toolName)
                    }
                    result?.let { executed += it }
                }
            }
            executed
        }
        val reusedById = reused.associateBy { it.toolCallId }
        val executedById = executed.associateBy { it.toolCallId }
        return tools.mapNotNull { tool ->
            reusedById[tool.toolCallId] ?: executedById[tool.toolCallId]
        }
    }

    /**
     * Settles an unstarted tool call with a paired `not_sent / replan_required`
     * result when a live interjection redirects the active task mid-batch.
     * Any already-started atomic tool completes normally; only subsequent
     * unstarted calls are skipped so tool_call / tool_result pairing stays valid.
     */
    private suspend fun skipToolForReplan(
        ledgerContext: ToolLedgerContext?,
        tool: UIMessagePart.Tool,
    ): UIMessagePart.Tool {
        if (ledgerContext != null) {
            ledgerContext.ledger.getByToolCallId(tool.toolCallId)?.let { effect ->
                if (effect.status == ToolEffectStatus.PREPARED) {
                    ledgerContext.ledger.fail(effect.effectId, REPLAN_REQUIRED_EFFECT_CATEGORY)
                    ledgerContext.emitLifecycle(
                        ToolLifecycleEvent.Finished(
                            effectId = effect.effectId,
                            toolCallId = tool.toolCallId,
                            toolName = tool.toolName,
                            status = ToolLifecycleEvent.Finished.Status.DENIED,
                            errorCategory = REPLAN_REQUIRED_EFFECT_CATEGORY,
                        ),
                    )
                }
            }
        }
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    json.encodeToString(
                        buildJsonObject {
                            put("status", "not_sent")
                            put("reason", REPLAN_REQUIRED_EFFECT_CATEGORY)
                            put(
                                "message",
                                "Skipped before execution because the user sent a new instruction; replan with the latest user message.",
                            )
                        }
                    )
                )
            ),
        )
    }

    suspend fun execute(
        tool: UIMessagePart.Tool,
        toolDef: Tool?,
        autoApproveTools: Boolean = false,
        autoApproveHighRiskTools: Boolean = false,
        autoApprovedToolNames: Set<String> = emptySet(),
        invocationContext: ToolInvocationContext = ToolInvocationContext.Normal,
        retrySetting: GenerationRetrySetting = GenerationRetrySetting(enabled = false),
        ledgerContext: ToolLedgerContext? = null,
        capabilityPermissions: CapabilityPermissionState? = null,
        approvalHistory: CapabilityPermissionStore? = null,
        permissionContext: CapabilityPermissionContext? = null,
        executionPolicy: ExecutionPolicy = ExecutionPolicy.permissive(),
        turnTainted: Boolean = false,
        smartRiskReviewEnabled: Boolean = false,
    ): UIMessagePart.Tool? {
        val decision = resolveDecision(
            toolDef = toolDef,
            tool = tool,
            autoApproveTools = autoApproveTools,
            autoApproveHighRiskTools = autoApproveHighRiskTools,
            autoApprovedToolNames = autoApprovedToolNames,
            invocationContext = invocationContext,
            capabilityPermissions = capabilityPermissions,
            permissionContext = permissionContext,
            turnTainted = turnTainted,
            smartRiskReviewEnabled = smartRiskReviewEnabled,
        )
        val tracedTool = tool.withPermissionTrace(decision.trace.toJson())
        val obsRunId = ledgerContext?.runId ?: permissionContext?.sessionId
        return when (tool.approvalState) {
            is ToolApprovalState.Denied -> {
                recordDeniedEffect(ledgerContext, tool)
                observabilityStore?.recordToolCall(
                    callId = tool.toolCallId,
                    toolName = tool.toolName,
                    runId = obsRunId,
                    status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.DENIED,
                    durationMs = 0L,
                    errorCode = "user_denied",
                )
                observabilityStore?.recordEvent(
                    kind = "approval",
                    target = tool.toolName,
                    outcome = "denied",
                    code = "user_denied",
                )
                val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                tracedTool.copy(
                    output = listOf(
                        UIMessagePart.Text(
                            json.encodeToString(
                                buildJsonObject {
                                    put("status", "denied")
                                    put("message", "Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                    put("permission_trace", decision.trace.toJson())
                                }
                            )
                        )
                    )
                )
            }

            is ToolApprovalState.Answered -> {
                val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                ledgerContext?.let { ctx ->
                    ctx.ledger.getByToolCallId(tool.toolCallId)?.let { effect ->
                        ctx.ledger.finish(effect.effectId, listOf(UIMessagePart.Text(answer)))
                        // Answered settles the effect without an execution
                        // (PREPARED → FINISHED) — no Started event by design.
                        ctx.emitLifecycle(
                            ToolLifecycleEvent.Finished(
                                effectId = effect.effectId,
                                toolCallId = tool.toolCallId,
                                toolName = tool.toolName,
                                status = ToolLifecycleEvent.Finished.Status.FINISHED,
                            ),
                        )
                    }
                }
                tracedTool.copy(output = listOf(UIMessagePart.Text(answer)))
            }

            is ToolApprovalState.Pending -> null

            else -> if (decision.action == PermissionDecisionAction.ASK) {
                tracedTool.copy(approvalState = ToolApprovalState.Pending)
            } else if (decision.action == PermissionDecisionAction.DENY) {
                recordDeniedEffect(ledgerContext, tool)
                observabilityStore?.recordToolCall(
                    callId = tool.toolCallId,
                    toolName = tool.toolName,
                    runId = obsRunId,
                    status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.DENIED,
                    durationMs = 0L,
                    errorCode = "permission_denied",
                )
                observabilityStore?.recordEvent(
                    kind = "approval",
                    target = tool.toolName,
                    outcome = "denied",
                    code = "permission_denied",
                )
                tracedTool.copy(
                    output = listOf(
                        UIMessagePart.Text(
                            json.encodeToString(
                                buildJsonObject {
                                    put("status", "failed")
                                    put("message", decision.reason)
                                    put("recoverable", false)
                                    put("permission_trace", decision.trace.toJson())
                                }
                            )
                        )
                    )
                )
            } else if (targetsForegroundScreen(tool.toolName) && !isApprovedScreenTargetCurrent(tool, permissionContext?.sessionId)) {
                recordDeniedEffect(ledgerContext, tool, errorCategory = "approvedTargetChanged")
                tracedTool.copy(output = listOf(UIMessagePart.Text(
                    """{"status":"failed","code":"approvedTargetChanged","error":"Foreground app changed or could not be identified. Issue a fresh call.","recoverable":true}""",
                )))
            } else if (sshApprovalTargetGuard?.isCurrent(tool) == false) {
                recordDeniedEffect(ledgerContext, tool, errorCategory = "approvedTargetChanged")
                tracedTool.copy(output = listOf(UIMessagePart.Text(
                    """{"status":"failed","code":"approvedTargetChanged","error":"SSH route or runtime changed while awaiting approval. Issue a fresh call.","recoverable":true}""",
                )))
            } else executionPolicyDenied(
                tool = tracedTool,
                executionPolicy = executionPolicy,
                ledgerContext = ledgerContext,
                decision = decision,
                runId = obsRunId,
            ) ?: executeWithHooks(
                turnTainted = turnTainted,
                tool = tracedTool,
                toolDef = if (toolDef != null && (tool.toolName == "plugin_test" || tool.toolName == "plugin_trigger_control" || PluginNames.isPluginToolName(tool.toolName))) {
                    val network = Capability.NETWORK_CONNECT
                    val networkAllowed = tool.toolName != "plugin_test" &&
                        (tool.toolName == "plugin_trigger_control" ||
                            tool.approvalState == ToolApprovalState.Approved || autoApproveHighRiskTools) &&
                        executionPolicy.allowedSystemCapabilities?.contains(network) != false &&
                        capabilityPermissions?.policyFor(network, permissionContext)?.policy != CapabilityPolicy.DISABLED
                    val invocation = PluginInvocation(
                        runId = obsRunId,
                        dryRun = tool.toolName == "plugin_test",
                        allowedDomains = if (networkAllowed) executionPolicy.allowedDomains else emptyList(),
                    ) { call, primitive ->
                        execute(
                            tool = call,
                            toolDef = primitive,
                            autoApproveTools = autoApproveTools,
                            autoApproveHighRiskTools = autoApproveHighRiskTools,
                            autoApprovedToolNames = autoApprovedToolNames,
                            invocationContext = invocationContext,
                            ledgerContext = ledgerContext,
                            capabilityPermissions = capabilityPermissions,
                            approvalHistory = approvalHistory,
                            permissionContext = permissionContext,
                            executionPolicy = executionPolicy,
                            turnTainted = turnTainted,
                            smartRiskReviewEnabled = smartRiskReviewEnabled,
                        )
                    }
                    toolDef.copy(execute = { args -> withContext(invocation) { toolDef.execute(args) } })
                } else if (toolDef != null && tool.toolName == "watch_video") {
                    toolDef.copy(execute = { args ->
                        withContext(app.amber.feature.tools.VideoRunPolicy(executionPolicy)) { toolDef.execute(args) }
                    })
                } else toolDef,
                decision = decision,
                invocationContext = invocationContext,
                retrySetting = retrySetting,
                ledgerContext = ledgerContext,
                approvalHistory = approvalHistory,
                permissionContext = permissionContext,
            )
        }
    }

    /**
     * Step 6 — separate sandbox from approval: the per-run [ExecutionPolicy]
     * gate. Runs AFTER the approval chain and BEFORE any execution — even when
     * approval said ALLOW — and returns the structured policy denial, or null
     * when the call may proceed. A policy-denied tool never reaches
     * markStarted: the denial short-circuits with the SAME shape as a user
     * denial (ledger FAILED with no Started event + Finished(DENIED)), so the
     * model sees the structured `policy_denied` result instead of an exception.
     * With the default permissive policy the gate is a pure pass-through.
     */
    private suspend fun executionPolicyDenied(
        tool: UIMessagePart.Tool,
        executionPolicy: ExecutionPolicy,
        ledgerContext: ToolLedgerContext?,
        decision: PermissionDecision,
        runId: String?,
    ): UIMessagePart.Tool? {
        val reason = ExecutionPolicyGate.denialReason(
            toolName = tool.toolName,
            input = tool.input,
            policy = executionPolicy,
            json = json,
        ) ?: return null
        logInfo("execute: policy-denied ${tool.toolName} ${tool.toolCallId} (${reason.take(160)})")
        recordDeniedEffect(ledgerContext, tool, errorCategory = POLICY_DENIED_EFFECT_CATEGORY)
        observabilityStore?.recordToolCall(
            callId = tool.toolCallId,
            toolName = tool.toolName,
            runId = runId,
            status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.DENIED,
            durationMs = 0L,
            errorCode = POLICY_DENIED_EFFECT_CATEGORY,
        )
        observabilityStore?.recordEvent(
            kind = "approval",
            target = tool.toolName,
            outcome = "denied",
            code = POLICY_DENIED_EFFECT_CATEGORY,
        )
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    json.encodeToString(
                        buildJsonObject {
                            put("status", "policy_denied")
                            put("message", reason)
                            put("permission_trace", decision.trace.toJson())
                        }
                    )
                )
            ),
        )
    }

    private suspend fun isApprovedScreenTargetCurrent(tool: UIMessagePart.Tool, runId: String?): Boolean {
        val expected = (tool.metadata?.get(SCREEN_TARGET_PACKAGE) as? JsonPrimitive)?.contentOrNull ?: return false
        val display = app.amber.feature.tools.SharedScreenDisplays.get(runId)
        val controlId = (tool.metadata?.get(SCREEN_TARGET_CONTROL_ID) as? JsonPrimitive)?.content
        if (display != null || controlId != null) return display != null &&
            controlId == display.live.controlId && expected == display.live.packageName
        return expected == activeScreenPackage()
    }

    private suspend fun recordDeniedEffect(
        ledgerContext: ToolLedgerContext?,
        tool: UIMessagePart.Tool,
        errorCategory: String = "approval_denied",
    ) {
        if (ledgerContext == null) return
        ledgerContext.ledger.getByToolCallId(tool.toolCallId)?.let { effect ->
            if (effect.status != ToolEffectStatus.FAILED) {
                ledgerContext.ledger.fail(effect.effectId, errorCategory)
                ledgerContext.emitLifecycle(
                    ToolLifecycleEvent.Finished(
                        effectId = effect.effectId,
                        toolCallId = tool.toolCallId,
                        toolName = tool.toolName,
                        status = ToolLifecycleEvent.Finished.Status.DENIED,
                        errorCategory = errorCategory,
                    ),
                )
            }
        }
    }

    private suspend fun executeWithHooks(
        turnTainted: Boolean,
        tool: UIMessagePart.Tool,
        toolDef: Tool?,
        decision: PermissionDecision,
        invocationContext: ToolInvocationContext,
        retrySetting: GenerationRetrySetting,
        ledgerContext: ToolLedgerContext? = null,
        approvalHistory: CapabilityPermissionStore? = null,
        permissionContext: CapabilityPermissionContext? = null,
    ): UIMessagePart.Tool {
        var request = ToolInvocationRequest(
            tool = tool,
            toolDef = toolDef,
            parsedArgs = null,
            permissionDecision = decision,
            invocationContext = invocationContext,
            startedAtMs = System.currentTimeMillis(),
        )
        val obsRunId = ledgerContext?.runId ?: permissionContext?.sessionId
        if (tool.approvalState is ToolApprovalState.Approved) {
            observabilityStore?.recordEvent(
                kind = "approval",
                target = tool.toolName,
                outcome = "approved",
                code = null,
            )
        }
        return try {
            val args = json.parseToJsonElement(tool.input.ifBlank { "{}" }).withoutToolDisplayMetadata()
            request = request.copy(parsedArgs = args)
            validateCompositeResumeProvenance(tool, toolDef, args)
            runBeforeHooks(request)?.let { result ->
                recordObservabilityFromOutput(
                    tool = tool,
                    runId = obsRunId,
                    startedAtMs = request.startedAtMs,
                    output = result.output,
                    parsedArgs = args,
                )
                return tool.copy(output = result.output).withHookMetadata(result.metadata)
            }
            val resolved = toolDef ?: error("Tool ${tool.toolName} not found")
            val executionArgs = if (resolved.name.startsWith("recipe_") && args is JsonObject) {
                JsonObject(args.toMutableMap().apply {
                    put(RECIPE_INVOCATION_INPUT_KEY, JsonPrimitive(tool.toolCallId))
                })
            } else {
                SshApprovalTargetGuard.executionArgs(tool, args)
            }
            logInfo("execute: ${resolved.name} argKeys=${(args as? JsonObject)?.keys.orEmpty()}")
            val outboundAuthorized = tool.approvalState is ToolApprovalState.Approved ||
                (decision.action == PermissionDecisionAction.ALLOW &&
                    decision.source == "settings_unattended" &&
                    invocationContext == ToolInvocationContext.Normal)
            val outboundAuth = if (outboundAuthorized) {
                app.amber.feature.tools.buildCrossDeviceOutboundAuthorization(
                    toolName = resolved.name,
                    conversationId = permissionContext?.conversationId,
                    args = executionArgs,
                )?.copy(requestAnchor = ledgerContext?.userMessageId ?: obsRunId ?: tool.toolCallId)
            } else {
                null
            }
            val executeNested = suspend {
                executeResolvedToolWithRetry(
                    tool = tool,
                    toolDef = resolved,
                    retrySetting = retrySetting,
                    execute = {
                        when {
                            resolved.name == "read_page" && outboundAuthorized ->
                                withContext(app.amber.feature.webmount.tools.ApprovedPageVision) { resolved.execute(executionArgs) }
                            resolved.name == "screen_run_goal" && decision.action == PermissionDecisionAction.ALLOW ->
                                kotlinx.coroutines.withContext(ApprovedScreenGoal) { resolved.execute(executionArgs) }
                            turnTainted && (resolved.name.startsWith("recipe_") || resolved.name.startsWith("script__") || resolved.name == "block_call") ->
                                kotlinx.coroutines.withContext(TaintedRecipeTurn) { resolved.execute(executionArgs) }
                            resolved.name.startsWith("script__") && tool.approvalState == ToolApprovalState.Approved &&
                                invocationContext == ToolInvocationContext.Normal && currentCoroutineContext()[BlockPath] == null &&
                                currentCoroutineContext()[TaintedRecipeTurn.Key] == null ->
                                withContext(DirectScriptApproval(tool)) { resolved.execute(executionArgs) }
                            outboundAuth != null ->
                                kotlinx.coroutines.withContext(outboundAuth) { resolved.execute(executionArgs) }
                            else -> resolved.execute(executionArgs)
                        }
                    },
                )
            }
            val executed = if (resolved.ledgerManaged) {
                executeWithLedger(
                    tool = tool,
                    toolDef = resolved,
                    retrySetting = retrySetting,
                    ledgerContext = ledgerContext,
                    approvalHistory = approvalHistory,
                    execute = executeNested,
                )
            } else {
                if (tool.requiresIndividualScreenApproval()) {
                    staleApprovalResult(tool, ledgerContext?.runId, approvalHistory, effectId = null)?.let { return it }
                }
                // Recipe-like composite tools write their nested effects
                // through the same dispatcher. Keep the outer PREPARED
                // effect reusable while a nested approval is pending, and
                // finish it only after the composite returns normally.
                executeNested().also { result ->
                    ledgerContext?.let { ctx ->
                        ctx.ledger.getByToolCallId(tool.toolCallId)?.let { effect ->
                            ctx.ledger.finish(effect.effectId, result.output)
                            ctx.emitLifecycle(
                                ToolLifecycleEvent.Finished(
                                    effectId = effect.effectId,
                                    toolCallId = tool.toolCallId,
                                    toolName = tool.toolName,
                                    status = ToolLifecycleEvent.Finished.Status.FINISHED,
                                ),
                            )
                        }
                    }
                }
            }
            val hooked = runAfterHooks(request, ToolInvocationResult(output = executed.output))
            recordObservabilityFromOutput(
                tool = tool,
                runId = obsRunId,
                startedAtMs = request.startedAtMs,
                output = hooked.output,
                parsedArgs = request.parsedArgs,
            )
            executed.copy(output = hooked.output).withHookMetadata(hooked.metadata)
        } catch (error: Throwable) {
            if (error is CancellationException) {
                observabilityStore?.recordToolCall(
                    callId = tool.toolCallId,
                    toolName = tool.toolName,
                    runId = obsRunId,
                    status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.CANCELLED,
                    durationMs = (System.currentTimeMillis() - request.startedAtMs).coerceAtLeast(0L),
                    errorCode = "cancelled",
                    parsedArgs = request.parsedArgs,
                )
                throw error
            }
            if (error is ToolExecutionPause) {
                // No output means the top-level Tool remains unexecuted, so
                // the existing approval coordinator can resume it. The
                // checkpoint is carried in the input because Tool.execute
                // intentionally receives only JSON arguments.
                val pendingMetadata = error.resumeProvenance?.let { provenance ->
                    val existing = tool.metadata?.jsonObject?.toMutableMap() ?: mutableMapOf()
                    existing[TOOL_RESUME_PROVENANCE_METADATA_KEY] = JsonPrimitive(provenance)
                    JsonObject(existing)
                } ?: tool.metadata
                return tool.copy(
                    input = error.resumeInput,
                    output = emptyList(),
                    approvalState = ToolApprovalState.Pending,
                    metadata = pendingMetadata,
                )
            }
            if (toolDef?.ledgerManaged == false) {
                ledgerContext?.let { ctx ->
                    ctx.ledger.getByToolCallId(tool.toolCallId)?.let { effect ->
                        ctx.ledger.fail(effect.effectId, error.errorCategory())
                        ctx.emitLifecycle(
                            ToolLifecycleEvent.Finished(
                                effectId = effect.effectId,
                                toolCallId = tool.toolCallId,
                                toolName = tool.toolName,
                                status = ToolLifecycleEvent.Finished.Status.FAILED,
                                errorCategory = error.errorCategory(),
                            ),
                        )
                    }
                }
            }
            logError("execute failed for ${tool.toolName}", error)
            observabilityStore?.recordToolCall(
                callId = tool.toolCallId,
                toolName = tool.toolName,
                runId = obsRunId,
                status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.FAILED,
                durationMs = (System.currentTimeMillis() - request.startedAtMs).coerceAtLeast(0L),
                errorCode = error.errorCategory(),
                parsedArgs = request.parsedArgs,
            )
            val hooked = runErrorHooks(request, error)
            if (hooked != null) {
                tool.copy(output = hooked.output).withHookMetadata(hooked.metadata)
            } else {
                tool.copy(
                    output = listOf(
                        UIMessagePart.Text(
                            json.encodeToString(
                                buildJsonObject {
                                    error.toAgentToolFailurePayload().forEach { (key, value) -> put(key, value) }
                                    put("permission_trace", decision.trace.toJson())
                                }
                            )
                        )
                    )
                )
            }
        }
    }

    /**
     * P1-02 write-ahead protocol around a single tool execution:
     *
     *  PREPARED → (approval) → STARTED → execute → FINISHED / FAILED
     *
     * - [prepare] is idempotent per (runId, toolCallId), so a resumed approval
     *   round or a post-crash retry reuses the same effect.
     * - OUTCOME_UNKNOWN effects (non-idempotent tool whose outcome was lost)
     *   are never re-executed; the caller gets a structured outcome_unknown
     *   result until the user confirms retry (RECONCILED) or abandons.
     * - A cancellation leaves the effect STARTED: the outcome is unknown and
     *   the recovery rules classify it (readOnly/idempotent retry,
     *   nonIdempotent → OUTCOME_UNKNOWN).
     */
    private suspend fun executeWithLedger(
        tool: UIMessagePart.Tool,
        toolDef: Tool,
        retrySetting: GenerationRetrySetting,
        ledgerContext: ToolLedgerContext?,
        approvalHistory: CapabilityPermissionStore?,
        execute: suspend () -> UIMessagePart.Tool,
    ): UIMessagePart.Tool {
        // P2-01: a user-approved call may only execute when the approval still
        // matches the args about to be executed. If the model re-issued the
        // call with different parameters after the user approved (same
        // toolCallId), the approval is stale and the tool must not run —
        // 同一审批不能用于参数已经变化的调用. The guard also runs on the
        // non-durable path (ledgerContext == null), so a missing ledger must
        // never skip the digest check. Auto-approval paths (decision ALLOW)
        // re-resolve per call and never carry a stale binding.
        if (ledgerContext == null) {
            staleApprovalResult(tool, runId = null, approvalHistory, effectId = null)?.let { return it }
            return execute()
        }
        val ctx = ledgerContext
        // Block first: an existing OUTCOME_UNKNOWN / abandoned effect must not
        // be re-prepared (prepare() would mint a fresh PREPARED effect that
        // bypasses the block).
        val preExistingEffect = ctx.ledger.getByToolCallId(tool.toolCallId)
        preExistingEffect?.let { existing ->
            when (existing.status) {
                ToolEffectStatus.OUTCOME_UNKNOWN -> {
                    logInfo("execute: blocking ${tool.toolName} ${existing.effectId} (outcome unknown)")
                    return tool.copy(
                        output = listOf(
                            UIMessagePart.Text(
                                json.encodeToString(
                                    buildJsonObject {
                                        put("status", "outcome_unknown")
                                        put("error", "Tool execution outcome is unknown after an interruption; awaiting user confirmation.")
                                        put("effect_id", existing.effectId)
                                        put("recoverable", true)
                                    }
                                )
                            )
                        )
                    )
                }

                ToolEffectStatus.RECONCILED if existing.errorCategory == "abandoned" -> {
                    logInfo("execute: blocking ${tool.toolName} ${existing.effectId} (abandoned by user)")
                    return tool.copy(
                        output = listOf(
                            UIMessagePart.Text(
                                json.encodeToString(
                                    buildJsonObject {
                                        put("status", "abandoned")
                                        put("error", "The user chose to abandon this tool call after an unknown outcome.")
                                        put("effect_id", existing.effectId)
                                    }
                                )
                            )
                        )
                    )
                }

                else -> Unit
            }
        }
        val kernelPrepared = preExistingEffect?.takeIf { current ->
            current.effectId == ctx.preparedEffects[tool.toolCallId]?.effectId &&
                current.runId == ctx.runId &&
                current.status == ToolEffectStatus.PREPARED &&
                current.toolName == tool.toolName &&
                current.argsDigest == argsDigest(tool.input)
        }
        val effect = kernelPrepared ?: run {
            val prepared = ctx.ledger.prepare(
                runId = ctx.runId,
                turnId = ctx.turnId,
                toolCallId = tool.toolCallId,
                toolName = tool.toolName,
                input = tool.input,
                effectClass = toolDef.effectClass(tool.input),
                messagePersistenceCursor = ctx.messagePersistenceCursor,
            )
            if (preExistingEffect == null) {
                // No kernel write-ahead announced this effect (nested recipe
                // steps, direct dispatches): emit the Prepared the kernel would
                // have emitted, so every durable execution still leaves the full
                // lifecycle trail. Kernel-driven tools already have their Prepared
                // (the pre-existing PREPARED row proves it) — never double-emit.
                ctx.emitLifecycle(
                    ToolLifecycleEvent.Prepared(
                        effectId = prepared.effectId,
                        toolCallId = prepared.toolCallId,
                        toolName = prepared.toolName,
                        effectClass = prepared.effectClass.name,
                        argsDigest = prepared.argsDigest,
                    ),
                )
            }
            prepared
        }
        // P2-01: a user-approved call may only execute when the approval still
        // matches the args about to be executed. If the model re-issued the
        // call with different parameters after the user approved (same
        // toolCallId), the approval is stale and the tool must not run —
        // 同一审批不能用于参数已经变化的调用. Auto-approval paths (decision ALLOW)
        // re-resolve per call and never carry a stale binding.
        staleApprovalResult(tool, runId = ctx.runId, approvalHistory, effectId = effect.effectId)
            ?.let { return it }
        val boundApprovalDigest = approvalDigest(ctx.runId, tool.toolCallId, effect.argsDigest)
        ctx.ledger.markStarted(effect.effectId, boundApprovalDigest)
        ctx.emitLifecycle(
            ToolLifecycleEvent.Started(
                effectId = effect.effectId,
                toolCallId = tool.toolCallId,
                toolName = tool.toolName,
                approvalDigest = boundApprovalDigest,
            ),
        )
        return try {
            val executed = execute()
            ctx.ledger.finish(effect.effectId, executed.output)
            ctx.emitLifecycle(
                ToolLifecycleEvent.Finished(
                    effectId = effect.effectId,
                    toolCallId = tool.toolCallId,
                    toolName = tool.toolName,
                    status = ToolLifecycleEvent.Finished.Status.FINISHED,
                ),
            )
            executed
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val category = error.errorCategory()
            ctx.ledger.fail(effect.effectId, category)
            ctx.emitLifecycle(
                ToolLifecycleEvent.Finished(
                    effectId = effect.effectId,
                    toolCallId = tool.toolCallId,
                    toolName = tool.toolName,
                    status = ToolLifecycleEvent.Finished.Status.FAILED,
                    errorCategory = category,
                ),
            )
            throw error
        }
    }

    /**
     * P2-01 stale-approval guard shared by the durable and non-durable paths.
     * Returns a structured `approval_stale` result when the approval record
     * (bound to the digest the user approved) no longer matches the args about
     * to be executed, or null when the call may run. [runId] comes from the
     * call chain (null on the non-durable path, matching approvals recorded
     * without a ledger effect).
     */
    private suspend fun staleApprovalResult(
        tool: UIMessagePart.Tool,
        runId: String?,
        approvalHistory: CapabilityPermissionStore?,
        effectId: String?,
    ): UIMessagePart.Tool? {
        if (tool.approvalState !is ToolApprovalState.Approved || approvalHistory == null) return null
        val currentDigest = argsDigest(tool.input)
        val record = runCatching { approvalHistory.approvalFor(runId, tool.toolCallId) }.getOrNull()
        if (record?.toolName == tool.toolName && ApprovalGuard.isValid(record.argsDigest, currentDigest, record.decision)) return null
        logInfo("execute: blocking ${tool.toolName} ${tool.toolCallId} (stale approval)")
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    json.encodeToString(
                        buildJsonObject {
                            put("status", "approval_stale")
                            put(
                                "error",
                                "The approval no longer matches the current tool arguments; " +
                                    "the tool call was re-issued with different parameters."
                            )
                            if (effectId != null) put("effect_id", effectId)
                            put("recoverable", true)
                        }
                    )
                )
            )
        )
    }

    private suspend fun runBeforeHooks(request: ToolInvocationRequest): ToolInvocationResult? {
        hooks.forEach { hook ->
            val result = runHook("before", request.tool.toolName) {
                hook.before(request)
            }
            if (result != null) return result
        }
        return null
    }

    private suspend fun runAfterHooks(
        request: ToolInvocationRequest,
        initial: ToolInvocationResult,
    ): ToolInvocationResult {
        var result = initial
        hooks.forEach { hook ->
            result = runHook("after", request.tool.toolName) {
                hook.after(request, result)
            } ?: result
        }
        return result
    }

    private suspend fun runErrorHooks(
        request: ToolInvocationRequest,
        error: Throwable,
    ): ToolInvocationResult? {
        hooks.forEach { hook ->
            val result = runHook("onError", request.tool.toolName) {
                hook.onError(request, error)
            }
            if (result != null) return result
        }
        return null
    }

    private suspend fun <T> runHook(
        phase: String,
        toolName: String,
        block: suspend () -> T,
    ): T? = try {
        block()
    } catch (error: Throwable) {
        if (error is CancellationException) throw error
        logError("tool hook $phase failed for $toolName", error)
        null
    }

    private suspend fun executeResolvedToolWithRetry(
        tool: UIMessagePart.Tool,
        toolDef: Tool,
        retrySetting: GenerationRetrySetting,
        execute: suspend () -> List<UIMessagePart>,
    ): UIMessagePart.Tool {
        val retryable = canRetrySafely(tool, toolDef, retrySetting)
        var retryAttempt = 1
        while (true) {
            try {
                currentCoroutineContext().ensureActive()
                return tool.copy(output = execute())
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                currentCoroutineContext().ensureActive()
                val decision = GenerationFailureClassifier.decide(
                    error = error,
                    attempt = retryAttempt,
                    setting = retrySetting,
                )
                if (!retryable || !decision.retryable) throw error
                logInfo(
                    "execute: retry ${tool.toolName} $retryAttempt/${retrySetting.maxRetries} " +
                        "after ${decision.delayMs}ms (${decision.category})"
                )
                delay(decision.delayMs)
                retryAttempt++
            }
        }
    }

    private fun canRunInParallel(tool: UIMessagePart.Tool, toolDef: Tool?): Boolean {
        if (tool.approvalState !is ToolApprovalState.Auto) return false
        val policy = toolDef?.invocationPolicy(tool.input) ?: return false
        return policy.concurrencySafe &&
            !policy.mutates &&
            !policy.needsApproval &&
            policy.risk == ToolRisk.Normal &&
            policy.parallelGroup != null
    }

    private fun validateCompositeResumeProvenance(
        tool: UIMessagePart.Tool,
        toolDef: Tool?,
        args: JsonElement,
    ) {
        if (toolDef?.ledgerManaged != false) return
        val input = args as? JsonObject ?: return
        val checkpoint = input[RECIPE_CHECKPOINT_INPUT_KEY]?.jsonObject ?: return
        val approved = input[RECIPE_RESUME_APPROVED_INPUT_KEY]
            ?.jsonPrimitive
            ?.contentOrNull == "true"
        if (!approved) return
        val expected = tool.metadata
            ?.jsonObject
            ?.get(TOOL_RESUME_PROVENANCE_METADATA_KEY)
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: error("Composite resume provenance is missing")
        val actual = checkpoint["provenance_digest"]
            ?.jsonPrimitive
            ?.contentOrNull
        require(actual == expected) { "Composite resume checkpoint provenance changed" }
    }

    private fun canRetrySafely(
        tool: UIMessagePart.Tool,
        toolDef: Tool,
        retrySetting: GenerationRetrySetting,
    ): Boolean {
        if (!retrySetting.enabled) return false
        if (tool.approvalState !is ToolApprovalState.Auto) return false
        val policy = toolDef.invocationPolicy(tool.input)
        return policy.concurrencySafe &&
            !policy.mutates &&
            !policy.needsApproval &&
            policy.risk == ToolRisk.Normal
    }

    private fun UIMessagePart.Tool.withPermissionTrace(trace: JsonObject): UIMessagePart.Tool {
        val existing = metadata?.jsonObject?.toMutableMap() ?: mutableMapOf()
        existing["permission_trace"] = trace
        return copy(metadata = JsonObject(existing))
    }

    private fun UIMessagePart.Tool.withHookMetadata(hookMetadata: JsonObject): UIMessagePart.Tool {
        if (hookMetadata.isEmpty()) return this
        val existing = metadata?.jsonObject?.toMutableMap() ?: mutableMapOf()
        hookMetadata.forEach { (key, value) -> existing[key] = value }
        return copy(metadata = JsonObject(existing))
    }

    private fun recordObservabilityFromOutput(
        tool: UIMessagePart.Tool,
        runId: String?,
        startedAtMs: Long,
        output: List<UIMessagePart>,
        parsedArgs: JsonElement?,
    ) {
        val store = observabilityStore ?: return
        val durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
        var status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.SUCCEEDED
        var errorCode: String? = null
        var resolvedPluginId: String? = null
        val firstText = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text
        if (!firstText.isNullOrBlank()) {
            val payload = runCatching { json.parseToJsonElement(firstText) as? JsonObject }.getOrNull()
            if (payload != null) {
                val okFalse = (payload["ok"] as? JsonPrimitive)?.contentOrNull == "false"
                val rawStatus = (payload["status"] as? JsonPrimitive)?.contentOrNull?.lowercase()
                // Tool output may contain arbitrary user content, including in a field named "code".
                if (tool.toolName == "plugin_import" || tool.toolName == "plugin_validate") {
                    resolvedPluginId = (payload["id"] as? JsonPrimitive)?.contentOrNull
                }
                when {
                    rawStatus == "denied" || rawStatus == "policy_denied" -> {
                        status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.DENIED
                        errorCode = rawStatus
                    }
                    rawStatus == "cancelled" -> {
                        status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.CANCELLED
                        errorCode = "cancelled"
                    }
                    okFalse || rawStatus in setOf("failed", "error", "timeout", "timed_out", "test_failed", "approval_stale") -> {
                        status = app.amber.feature.plugin.PluginObservabilityStore.CallStatus.FAILED
                        errorCode = "tool_failed"
                    }
                }
            }
        }
        store.recordToolCall(
            callId = tool.toolCallId,
            toolName = tool.toolName,
            runId = runId,
            status = status,
            durationMs = durationMs,
            errorCode = errorCode,
            parsedArgs = parsedArgs,
            resolvedPluginId = resolvedPluginId,
        )
    }

    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logError(message: String, error: Throwable) {
        runCatching { Log.e(TAG, message, error) }
    }
}
