package app.amber.core.service

import android.content.Context
import android.util.Log
import app.amber.agent.R
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.ai.tools.TOOL_THEME_PACK_IMPORT
import app.amber.core.jev.hasSmartRiskHold
import app.amber.core.settings.Capability
import app.amber.core.settings.CapabilityFlags
import app.amber.core.sync.core.SyncRestoreWriteEpoch
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.feature.runtime.ApprovalHistoryEntry
import app.amber.feature.runtime.CapabilityPermissionStore
import app.amber.feature.runtime.OutcomeUnknownPrompt
import app.amber.feature.runtime.RunRecoveryService
import app.amber.feature.runtime.RunTerminalState
import app.amber.feature.runtime.RunTerminalStore
import app.amber.feature.runtime.ToolEffectLedger
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.runtime.AgentLiveStatusNotifier
import app.amber.feature.runtime.SshApprovalTargetGuard
import app.amber.feature.runtime.pendingRecipeApprovalStep
import app.amber.feature.runtime.argsDigest
import app.amber.core.utils.withSettledCredentialArgumentsRedacted
import app.amber.feature.runtime.requiresIndividualScreenApproval
import app.amber.feature.tools.capabilityForTool
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val TAG = "ChatApprovalActions"
private const val ASK_USER_TOOL_NAME = "ask_user"

private val TOOL_APPROVAL_CONTINUATION_WORDS = setOf(
    "继续",
    "继续吧",
    "可以继续",
    "执行",
    "执行吧",
    "确认",
    "同意",
    "批准",
    "ok",
    "yes",
    "y",
    "continue",
    "goahead",
    "approve",
    "approved",
)

internal data class ApprovalDecisionResult(val shouldResume: Boolean, val applied: Boolean = true)

internal data class IdleToolBlockerDecision(
    val changed: Boolean,
    val shouldResume: Boolean,
    val blockingToolNames: List<String>,
    val awaitingIndividualApproval: Boolean = false,
) {
    companion object {
        val Unchanged = IdleToolBlockerDecision(false, false, emptyList())
    }
}

/** Persists user decisions; the run coordinator retains job and continuation ownership. */
class ChatApprovalActions(
    private val context: Context,
    private val json: Json,
    private val conversationStore: ConversationStore,
    private val toolEffectLedger: ToolEffectLedger? = null,
    private val runTerminalStore: RunTerminalStore? = null,
    private val runRecovery: RunRecoveryService? = null,
    private val capabilityFlags: CapabilityFlags? = null,
    private val capabilityPermissionStore: CapabilityPermissionStore? = null,
    private val restoreWriteGate: SyncRestoreWriteGate? = null,
) {
    private val trustedRunToolNames = ConcurrentHashMap<Uuid, Set<String>>()
    private val _outcomeUnknown = MutableStateFlow<Map<String, List<OutcomeUnknownPrompt>>>(emptyMap())
    val outcomeUnknownFlow: StateFlow<Map<String, List<OutcomeUnknownPrompt>>> = _outcomeUnknown.asStateFlow()

    fun trustedToolNames(conversationId: Uuid): Set<String> = trustedRunToolNames[conversationId].orEmpty()

    fun clearTrust(conversationId: Uuid) {
        trustedRunToolNames.remove(conversationId)
    }

    fun clearAllTrust() {
        trustedRunToolNames.clear()
    }

    private suspend fun useDurableRuntime(): Boolean = chatDurableRuntimeEnabled(
        capabilityFlags, toolEffectLedger, runTerminalStore, runRecovery,
    )

    internal suspend fun applyToolApprovalDecision(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String,
        answer: String?,
        screenTask: ManagedLocalTask? = null,
        matchesPending: (UIMessagePart.Tool) -> Boolean = { true },
    ): ApprovalDecisionResult {
        val conversation = conversationStore.ensureFullConversationLoaded(conversationId)
        // The predecessor can finish another decision while this request waits for its handoff.
        // Only a still-pending tool on the selected history can consume this user action.
        val pendingTool = conversation.currentMessages.asSequence()
            .filter { screenTask == null || it.id in screenTask.streamedMessageIds }
            .flatMap { it.getTools().asSequence() }
            .singleOrNull { it.toolCallId == toolCallId && it.isPending }
            ?: return ApprovalDecisionResult(shouldResume = false, applied = false)
        if (!matchesPending(pendingTool)) return ApprovalDecisionResult(shouldResume = false, applied = false)
        val approvedToolName = pendingTool.toolName
        if (approved && (!canApproveSensitiveTool(pendingTool) ||
                (approvedToolName == ASK_USER_TOOL_NAME && answer == null))
        ) {
            return ApprovalDecisionResult(shouldResume = false, applied = false)
        }
        val newApprovalState = when {
            answer != null -> ToolApprovalState.Answered(answer)
            approved -> ToolApprovalState.Approved
            else -> ToolApprovalState.Denied(reason)
        }
        // Update the tool approval state
        val resumeInput = if (approved && answer == null) recipeResumeInputForApproval(pendingTool) else pendingTool.input
        val settledTool = pendingTool.copy(input = resumeInput, approvalState = newApprovalState)
            .withSettledCredentialArgumentsRedacted()
        fun replaceTool(
            nodes: List<app.amber.core.model.MessageNode>,
            from: UIMessagePart.Tool,
            to: UIMessagePart.Tool,
        ) = nodes.map { node ->
            val selected = node.messages.getOrNull(node.selectIndex)
            if (selected == null || selected.parts.none { it === from }) return@map node
            val messages = node.messages.toMutableList()
            messages[node.selectIndex] = selected.copy(parts = selected.parts.map { if (it === from) to else it })
            node.copy(messages = messages)
        }
        val updatedNodes = if (screenTask == null) {
            replaceTool(conversation.messageNodes, pendingTool, settledTool).also { conversationStore.saveConversation(conversationId, conversation.copy(messageNodes = it)) }
        } else {
            conversationStore.updateConversationState(conversationId) { current -> current.copy(messageNodes = replaceTool(current.messageNodes, pendingTool, settledTool)) }
            val current = conversationStore.getConversationFlow(conversationId).value
            if (current.currentMessages.none { msg -> msg.parts.any { it === settledTool } }) {
                return ApprovalDecisionResult(shouldResume = false, applied = false)
            }
            if (!conversationStore.checkpointConversation(conversationId, current, force = true)) {
                conversationStore.updateConversationState(conversationId) { latest ->
                    latest.copy(messageNodes = replaceTool(latest.messageNodes, settledTool, pendingTool))
                }
                error("Could not persist screen tool approval")
            }
            current.messageNodes
        }
        if (approved && approvedToolName in screenSessionTrustTools()) {
            if (screenTask != null) screenTask.trustedScreenTools = screenSessionTrustTools()
            else trustedRunToolNames[conversationId] = screenSessionTrustTools()
        }
        recordCapabilityApproval(
            toolCallId, approvedToolName, resumeInput, approved, source = "user",
            bindScreenApproval = pendingTool.requiresIndividualScreenApproval(),
        )

        // Check if there are still pending tools
        val hasPendingTools = updatedNodes.any { node ->
            (screenTask == null || node.currentMessage.id in screenTask.streamedMessageIds) && node.currentMessage.getTools().any { it.isPending }
        }
        return ApprovalDecisionResult(shouldResume = !hasPendingTools)
    }

    internal suspend fun pendingRunForCurrentApprovalSettings(
        conversationId: Uuid,
        autoApproveHighRiskTools: Boolean,
        owner: ManagedLocalTask? = null,
        smartRiskReviewEnabled: Boolean = false,
    ): AgentRunId? {
        if (!autoApproveHighRiskTools) return null
        if (!useDurableRuntime()) return null
        val waitingRun = (if (owner == null) runTerminalStore?.activeForConversation(conversationId.toString())
            else owner.runId?.let { runTerminalStore?.get(it) })
            ?.takeIf { it.state == RunTerminalState.WAITING_USER }
            ?: return null
        val expectedRunId = app.amber.core.agent.runtime.AgentRunId(waitingRun.runId)
        if (!isExpectedWaitingUserRun(waitingRun, conversationId, expectedRunId)) return null
        val conversation = conversationStore.ensureFullConversationLoaded(conversationId)
        val pendingOwner = if (owner == null) conversation.lastLocalDialogueNode()?.currentMessage
            else conversation.currentMessages.lastOrNull { it.id in owner.streamedMessageIds }
        val pendingTools = pendingOwner?.getTools()?.filter { it.isPending }
            .orEmpty()
        // L3 true human-in-the-loop prompts (ask_user, theme_pack_import apply) remain manual.
        // Nested recipe screen steps follow unified L2 unattended policy when full-autonomous is enabled.
        if (
            pendingTools.isEmpty() ||
            pendingTools.any { tool ->
                tool.toolName == ASK_USER_TOOL_NAME ||
                    tool.toolName == TOOL_THEME_PACK_IMPORT ||
                    TurnTaintPolicy.requiresExplicitConfirmation(tool) ||
                    (smartRiskReviewEnabled && TurnTaintPolicy.requiresIndividualApproval(tool)) ||
                    (smartRiskReviewEnabled && hasSmartRiskHold(tool.metadata)) ||
                    (tool.metadata?.get("run_id") as? JsonPrimitive)?.contentOrNull != waitingRun.runId
            }
        ) return null
        return expectedRunId
    }

    internal suspend fun approvePendingAutoApprovableTools(
        conversationId: Uuid,
        owner: ManagedLocalTask? = null,
        smartRiskReviewEnabled: Boolean = false,
    ): ApprovalDecisionResult? {
        val conversation = conversationStore.ensureFullConversationLoaded(conversationId)
        var changed = false
        val approvedAll = mutableListOf<Triple<String, String, String>>() // toolCallId, toolName, input

        val updatedNodes = conversation.messageNodes.map { node ->
            if (owner != null && node.currentMessage.id !in owner.streamedMessageIds) return@map node
            val messages = node.messages.map message@{ message ->
                if (owner != null && message.id != node.currentMessage.id) return@message message
                val parts = message.parts.map { part ->
                    if (part !is UIMessagePart.Tool || !part.isPending ||
                        !part.canUseConversationAutoApproval() ||
                        (smartRiskReviewEnabled && hasSmartRiskHold(part.metadata))
                    ) {
                        part
                    } else {
                        changed = true
                        val resumeInput = recipeResumeInputForApproval(part)
                        approvedAll += Triple(part.toolCallId, part.toolName, resumeInput)
                        part.copy(input = resumeInput, approvalState = ToolApprovalState.Approved)
                    }
                }
                message.copy(parts = parts)
            }
            node.copy(messages = messages)
        }

        if (!changed) return null

        conversationStore.saveConversation(
            conversationId = conversationId,
            conversation = conversation.copy(messageNodes = updatedNodes)
        )
        approvedAll.forEach { (callId, toolName, input) ->
            recordCapabilityApproval(callId, toolName, input, approved = true, source = "approve_all")
        }

        val hasPendingTools = updatedNodes.any { node ->
            (owner == null || node.currentMessage.id in owner.streamedMessageIds) && node.currentMessage.getTools().any { it.isPending }
        }

        return ApprovalDecisionResult(shouldResume = !hasPendingTools)
    }

    private fun UIMessagePart.Tool.canUseConversationAutoApproval(): Boolean {
        if (toolName == ASK_USER_TOOL_NAME || toolName == TOOL_THEME_PACK_IMPORT || requiresIndividualScreenApproval()) {
            return false
        }
        if (pendingRecipeApprovalStep() != null && AgentLiveStatusNotifier.requiresInAppApprovalOnly(this)) return false
        val trace = metadata?.get("permission_trace") as? JsonObject ?: return false
        if (trace["source"] == JsonPrimitive("capability") || TurnTaintPolicy.requiresIndividualApproval(this)) return false
        val policy = trace["policy"] as? JsonObject ?: return false
        val tier = policy["approval_tier"]
        return if (tier != null) {
            tier == JsonPrimitive("l1")
        } else {
            // Pending calls saved before Wave 3 stored the same gate as separate fields.
            policy["auto_approvable"] == JsonPrimitive(true) && policy["risk"] != JsonPrimitive("high") &&
                policy["always_ask"] != JsonPrimitive(true) && policy["mandatory_approval"] != JsonPrimitive(true)
        }
    }

    internal suspend fun recordCapabilityApproval(
        toolCallId: String,
        toolName: String?,
        input: String,
        approved: Boolean,
        source: String,
        bindScreenApproval: Boolean = false,
    ) {
        if (toolName == null) return
        val store = capabilityPermissionStore ?: return
        if (!bindScreenApproval && capabilityFlags?.isEnabled(Capability.CapabilityPermissions) != true) return
        val effect = runCatching { toolEffectLedger?.getByToolCallId(toolCallId) }.getOrNull()
        val digest = if (bindScreenApproval) argsDigest(input) else effect?.argsDigest ?: argsDigest(input)
        val capability = capabilityForTool(toolName)
        val entry = if (approved) {
            ApprovalHistoryEntry.approved(
                capability = capability,
                toolName = toolName,
                runId = effect?.runId,
                toolCallId = toolCallId,
                effectId = effect?.effectId,
                argsDigest = digest,
                source = source,
            )
        } else {
            ApprovalHistoryEntry.denied(
                capability = capability,
                toolName = toolName,
                runId = effect?.runId,
                toolCallId = toolCallId,
                effectId = effect?.effectId,
                argsDigest = digest,
                source = source,
            )
        }
        runCatching { store.recordApproval(entry) }
    }

    suspend fun refreshOutcomeUnknown() {
        if (!useDurableRuntime()) {
            _outcomeUnknown.value = emptyMap()
            return
        }
        val prompts = mutableListOf<OutcomeUnknownPrompt>()
        runCatching {
            for (effect in toolEffectLedger!!.listOutcomeUnknown()) {
                val run = effect.runId?.let { runTerminalStore!!.get(it) } ?: continue
                prompts += OutcomeUnknownPrompt(
                    effectId = effect.effectId,
                    runId = run.runId,
                    conversationId = run.conversationId,
                    toolCallId = effect.toolCallId,
                    toolName = effect.toolName,
                    resultSummary = effect.resultSummary,
                )
            }
        }.onFailure { error ->
            Log.w(TAG, "refreshOutcomeUnknown failed", error)
        }
        _outcomeUnknown.value = prompts.groupBy { it.conversationId }
    }

    internal suspend fun reconcileOutcomeUnknown(
        conversationId: Uuid,
        effectId: String,
        retry: Boolean,
        owner: ManagedLocalTask? = null,
    ): Boolean =
        withCapturedRestoreWriteContext restore@{
            if (!useDurableRuntime()) return@restore false
            val effect = toolEffectLedger!!.get(effectId) ?: return@restore false
            val run = effect.runId?.let { runTerminalStore!!.get(it) } ?: return@restore false
            if (run.conversationId != conversationId.toString() || (owner != null && owner.runId != run.runId)) return@restore false

            val abandonedOutput = listOf(
                UIMessagePart.Text(
                    json.encodeToString(
                        buildJsonObject {
                            put("status", "abandoned")
                            put(
                                "error",
                                "Tool execution outcome was unknown after an interruption; the user chose to abandon this call."
                            )
                            put("effect_id", effectId)
                        }
                    )
                )
            )
            toolEffectLedger!!.reconcile(
                effectId = effectId,
                retry = retry,
                abandonOutput = if (retry) emptyList() else abandonedOutput,
            )

            // Reset the tool part in the conversation: retry → resumable
            // (Approved, no output); abandon → structured rejection the model
            // can read in the next round.
            val conversation = conversationStore.ensureFullConversationLoaded(conversationId)
            var changed = false
            val updatedNodes = conversation.messageNodes.map { node ->
                if (owner != null && node.currentMessage.id !in owner.streamedMessageIds) return@map node
                node.copy(
                    messages = node.messages.map message@{ message ->
                        if (owner != null && message.id != node.currentMessage.id) return@message message
                        message.copy(
                            parts = message.parts.map { part ->
                                if (part !is UIMessagePart.Tool || part.toolCallId != effect.toolCallId) {
                                    return@map part
                                }
                                changed = true
                                if (retry) {
                                    part.copy(
                                        approvalState = ToolApprovalState.Approved,
                                        output = emptyList(),
                                    )
                                } else {
                                    part.copy(
                                        output = abandonedOutput,
                                        approvalState = ToolApprovalState.Denied(
                                            "Tool execution outcome was unknown after an interruption; " +
                                                "the user chose to abandon this call."
                                        ),
                                    ).withSettledCredentialArgumentsRedacted()
                                }
                            }
                        )
                    }
                )
            }
            if (changed) {
                conversationStore.saveConversation(conversationId, conversation.copy(messageNodes = updatedNodes))
            }
            // P2-01: retry is an explicit user decision on this exact effect —
            // record it so the dispatcher's approval-digest check lets the same
            // args execute again (same runId + toolCallId + digest).
            if (retry) {
                recordCapabilityApproval(
                    toolCallId = effect.toolCallId,
                    toolName = effect.toolName,
                    input = "",
                    approved = true,
                    source = "outcome_retry",
                )
            }
            refreshOutcomeUnknown()
            // Resume the same conversation: retry re-executes the tool; abandon
            // lets the model see the structured rejection and continue.
            true
        }


    internal suspend fun resolveIdleToolBlockerBeforeDispatch(
        conversationId: Uuid,
        message: PendingUserMessage,
    ): IdleToolBlockerDecision {
        val currentConversation = conversationStore.getConversationFlow(conversationId).value
        val lastNode = currentConversation.lastLocalDialogueNode() ?: return IdleToolBlockerDecision.Unchanged
        val lastMessage = lastNode.currentMessage
        val blockingTools = lastMessage.getTools().filter { !it.isExecuted }
        if (blockingTools.isEmpty()) return IdleToolBlockerDecision.Unchanged

        val userAnswer = message.previewText(
            maxChars = 4_000,
            copy = PendingUserMessageDisplayCopy.from(context),
        )
        val explicitApproval = message.isToolApprovalContinuation()
        // A longer continuation can leave an individual prompt pending, but can never grant it.
        val continuation = explicitApproval || userAnswer.startsWith("继续") || userAnswer.startsWith("可以继续")
        if (continuation && blockingTools.any {
                it.isPending && (it.toolName == TOOL_THEME_PACK_IMPORT || it.requiresIndividualScreenApproval() ||
                    it.toolName.startsWith("script__") || it.toolName == "block_call" ||
                    (it.pendingRecipeApprovalStep() != null && AgentLiveStatusNotifier.requiresInAppApprovalOnly(it)) ||
                    TurnTaintPolicy.requiresIndividualApproval(it))
            }
        ) {
            return IdleToolBlockerDecision(
                changed = false, shouldResume = false, blockingToolNames = blockingTools.map { it.toolName },
                awaitingIndividualApproval = true,
            )
        }
        val hasAskUserAnswer = userAnswer.isNotBlank() &&
            blockingTools.any { it.isPending && it.toolName == ASK_USER_TOOL_NAME }
        val shouldResume = explicitApproval || hasAskUserAnswer

        var changed = false
        val approvedContinuations = mutableListOf<Triple<String, String, String>>() // toolCallId, toolName, input
        val updatedMessage = lastMessage.copy(
            parts = lastMessage.parts.map { part ->
                if (part is UIMessagePart.Tool && !part.isExecuted) {
                    when {
                        part.toolName == ASK_USER_TOOL_NAME && hasAskUserAnswer -> {
                            changed = true
                            part.copy(approvalState = ToolApprovalState.Answered(userAnswer))
                        }

                        explicitApproval && part.isPending && !canApproveSensitiveTool(part) -> part

                        explicitApproval && part.isPending -> {
                            changed = true
                            val resumeInput = recipeResumeInputForApproval(part)
                            approvedContinuations += Triple(part.toolCallId, part.toolName, resumeInput)
                            part.copy(input = resumeInput, approvalState = ToolApprovalState.Approved)
                        }

                        explicitApproval -> {
                            changed = true
                            skipStaleToolForContinuation(part)
                        }

                        hasAskUserAnswer -> {
                            part
                        }

                        else -> {
                            changed = true
                            cancelToolForNewUserMessage(part)
                        }
                    }
                } else {
                    part
                }
            }
        )
        if (!changed || updatedMessage == lastMessage) return IdleToolBlockerDecision.Unchanged

        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.map { node ->
                if (node.id != lastNode.id) node else node.copy(
                    messages = node.messages.map { message ->
                        if (message.id == lastMessage.id) updatedMessage else message
                    },
                )
            },
            updateAt = Instant.now(),
        )
        conversationStore.saveConversation(conversationId, updatedConversation)
        approvedContinuations.forEach { (callId, toolName, input) ->
            recordCapabilityApproval(callId, toolName, input, approved = true, source = "continuation")
        }
        return IdleToolBlockerDecision(
            changed = true,
            shouldResume = shouldResume,
            blockingToolNames = blockingTools.map { it.toolName },
        )
    }

    internal fun canApproveSensitiveTool(tool: UIMessagePart.Tool): Boolean {
        fun sensitive(name: String) = name.startsWith("ssh_") || SshApprovalTargetGuard.handles(name) ||
            name.startsWith("script__") || name == "block_call"
        val trace = tool.pendingRecipeApprovalStep()?.get("permission_trace") as? JsonObject
        val nestedName = (trace?.get("tool_name") as? JsonPrimitive)?.contentOrNull
        if (!sensitive(tool.toolName) && nestedName?.let(::sensitive) != true &&
            !AgentLiveStatusNotifier.requiresInAppApprovalOnly(tool)
        ) return true
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java) ?: return false
        return !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    }

    private fun PendingUserMessage.isToolApprovalContinuation(): Boolean {
        if (parts.any { it !is UIMessagePart.Text }) return false
        val raw = parts.joinToString(" ") { (it as UIMessagePart.Text).text }.trim().lowercase(Locale.ROOT)
        if (raw.isBlank() || raw.length > 80) return false
        val compact = raw.replace(Regex("""[\s\p{Punct}，。！？、；：「」『』（）【】《》]+"""), "")
        return compact in TOOL_APPROVAL_CONTINUATION_WORDS
    }

    private fun cancelToolForNewUserMessage(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"A new user message arrived before this pending tool was approved, so AmberAgent cancelled the stale tool state and continued the conversation."}"""
                )
            ),
            approvalState = ToolApprovalState.Denied("Cancelled because a new user message arrived before approval")
        ).withSettledCredentialArgumentsRedacted()
    }

    private fun skipStaleToolForContinuation(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            approvalState = ToolApprovalState.Denied("Skipped stale tool after user asked to continue")
        ).withSettledCredentialArgumentsRedacted()
    }

    /** Bind a nested recipe resume to the one checkpoint the user approved. */
    private fun recipeResumeInputForApproval(tool: UIMessagePart.Tool): String = runCatching {
        if (!tool.toolName.startsWith("recipe_")) return@runCatching tool.input
        val input = json.parseToJsonElement(tool.input).jsonObject
        if (!input.containsKey(app.amber.feature.recipe.RECIPE_CHECKPOINT_INPUT_KEY)) {
            return@runCatching tool.input
        }
        buildJsonObject {
            input.forEach { (key, value) -> put(key, value) }
            put(app.amber.feature.recipe.RECIPE_RESUME_APPROVED_INPUT_KEY, true)
        }.toString()
    }.getOrDefault(tool.input)

    private fun screenSessionTrustTools(): Set<String> = setOf(
        "screen_read_ui",
        "screen_click",
        "screen_long_click",
        "screen_swipe",
        "screen_input_text",
        "screen_back",
        "screen_home",
        "screen_open_app",
        "screen_screenshot",
    )

    private suspend fun captureRestoreEpoch(): Long? {
        val gate = restoreWriteGate ?: return null
        return coroutineContext[SyncRestoreWriteEpoch]?.value ?: gate.currentEpoch()
    }

    private suspend fun <T> withRestoreEpoch(
        expectedRestoreEpoch: Long?,
        block: suspend () -> T,
    ): T {
        if (restoreWriteGate == null) return block()
        val epoch = expectedRestoreEpoch
            ?: coroutineContext[SyncRestoreWriteEpoch]?.value
            ?: restoreWriteGate.currentEpoch()
        return withContext(SyncRestoreWriteEpoch(epoch)) { block() }
    }

    /** Capture the caller's epoch before a read/transform/write operation. */
    private suspend fun <T> withCapturedRestoreWriteContext(
        block: suspend () -> T,
    ): T = withRestoreEpoch(captureRestoreEpoch(), block)

}

internal suspend fun chatDurableRuntimeEnabled(
    capabilityFlags: CapabilityFlags?,
    toolEffectLedger: ToolEffectLedger?,
    runTerminalStore: RunTerminalStore?,
    runRecovery: RunRecoveryService?,
): Boolean = capabilityFlags != null &&
    toolEffectLedger != null &&
    runTerminalStore != null &&
    runRecovery != null &&
    capabilityFlags.isEnabled(Capability.DurableToolEffects) &&
    capabilityFlags.isEnabled(Capability.TypedRunTerminal)
