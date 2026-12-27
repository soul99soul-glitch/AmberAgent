package app.amber.feature.runtime

import android.content.Context
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.ToolInvocationPolicy
import app.amber.feature.tools.ToolApprovalTier
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.capability
import app.amber.feature.tools.invocationPolicy
import app.amber.feature.tools.Capability
import app.amber.feature.tools.CapabilityPolicy
import app.amber.feature.tools.isAccessibilityL3ActionTool
import app.amber.core.ai.tools.TOOL_THEME_PACK_IMPORT
import app.amber.core.localization.PermissionDisplayLocalizer
import app.amber.core.utils.JsonInstant
import app.amber.agent.R
import java.util.UUID

enum class PermissionDecisionAction {
    ALLOW,
    ASK,
    DENY,
}

/** A parked recipe carries the nested tool's permission trace in its persisted checkpoint. */
internal fun UIMessagePart.Tool.pendingRecipeApprovalStep(): JsonObject? {
    if (!toolName.startsWith("recipe_")) return null
    val checkpoint = (inputAsJson() as? JsonObject)
        ?.get(app.amber.feature.recipe.RECIPE_CHECKPOINT_INPUT_KEY) as? JsonObject ?: return null
    val pending = (checkpoint["pending_step"] as? JsonPrimitive)?.content ?: return null
    return (checkpoint["step_results"] as? JsonObject)?.get(pending) as? JsonObject
}

internal fun UIMessagePart.Tool.requiresIndividualScreenApproval(): Boolean {
    if (isAccessibilityL3ActionTool(toolName)) return true
    val step = pendingRecipeApprovalStep() ?: return false
    val name = ((step["permission_trace"] as? JsonObject)?.get("tool_name") as? JsonPrimitive)?.content
    return name != null && isAccessibilityL3ActionTool(name)
}

data class PermissionDecision(
    val action: PermissionDecisionAction,
    val reason: String,
    val source: String,
    val trace: PermissionDecisionTrace,
)

data class PermissionDecisionTrace(
    val traceId: String = UUID.randomUUID().toString(),
    val toolName: String,
    val invocationContext: ToolInvocationContext,
    val policy: ToolInvocationPolicy?,
    val autoApproveTools: Boolean,
    val autoApproveHighRiskTools: Boolean,
    val autoApprovedByRun: Boolean,
    val approvalState: String,
    val action: PermissionDecisionAction,
    val source: String,
    val reason: String,
    val capabilityPolicyScope: CapabilityPermissionScope? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("trace_id", traceId)
        put("tool_name", toolName)
        put("invocation_context", invocationContext.name.lowercase())
        put("approval_state", approvalState)
        put("action", action.name.lowercase())
        put("source", source)
        put("reason", reason)
        capabilityPolicyScope?.let { put("capability_policy_scope", it.name.lowercase()) }
        put("auto_approve_tools", autoApproveTools)
        put("auto_approve_high_risk_tools", autoApproveHighRiskTools)
        put("auto_approved_by_run", autoApprovedByRun)
        policy?.let { policy ->
            put("policy", buildJsonObject {
                put("category", policy.category)
                put("risk", policy.risk.name.lowercase())
                put("risk_level", policy.riskLevel)
                put("approval_tier", policy.approvalTier.name.lowercase())
                put("mutates", policy.mutates)
                put("needs_approval", policy.needsApproval)
                put("auto_approvable", policy.autoApprovable)
                put("concurrency_safe", policy.concurrencySafe)
                policy.parallelGroup?.let { put("parallel_group", it) }
                policy.requiresForegroundAppPackage?.let { put("requires_foreground_app_package", it) }
                put("speculative_eligible", policy.speculativeEligible)
                policy.speculativeBlockReason?.let { put("speculative_block_reason", it) }
                put("output_budget_chars", policy.outputBudgetChars)
                put("mandatory_approval", policy.mandatoryApproval)
                put("always_ask", policy.alwaysAsk)
                policy.reason?.let { put("reason", it) }
            })
        }
    }
}

/**
 * Resolved at the runtime boundary. Action/source/enum values remain stable
 * machine fields; only human-facing decision reasons are localized.
 */
data class PermissionDecisionStrings(
    val toolNotFound: (String) -> String,
    val userAlreadyDecided: String,
    val themePackForeground: String,
    val themePackPreview: String,
    val askUser: String,
    val capabilityPolicyBlocked: (String) -> String,
    val bothAutoApproval: String,
    val alwaysAsk: String,
    val mandatoryBypassed: String,
    val mandatoryApproval: String,
    val historianPreapproved: String,
    val subagentBypassed: String,
    val subagentCannotSilent: String,
    val readOnly: String,
    val highRisk: String,
    val runTrust: String,
    val highRiskAuto: String,
    val globalAuto: String,
    val requiresApproval: String,
    val capabilityDisabled: (String, String) -> String,
    val capabilityAsk: (String, String) -> String,
    val capabilityAutoMandatory: (String, String) -> String,
    val capabilityAutoHighRisk: (String, String) -> String,
    val scope: (CapabilityPermissionScope) -> String,
) {
    companion object {
        fun english(): PermissionDecisionStrings = PermissionDecisionStrings(
            toolNotFound = { toolName ->
                "Tool not found or not exposed. If this tool came from tools_list, " +
                    "call tool_search with query=\"$toolName\" first, then retry."
            },
            userAlreadyDecided = "User already decided.",
            themePackForeground = "Theme package import must be explicitly confirmed in the foreground.",
            themePackPreview = "Theme preview is a reversible in-memory change and is not persisted.",
            askUser = "ask_user always needs a human answer.",
            capabilityPolicyBlocked = { capability -> "Capability $capability policy blocked this invocation." },
            bothAutoApproval = "High-risk auto-approval allows unattended tool execution.",
            alwaysAsk = "Tool always requires explicit human approval.",
            mandatoryBypassed = "Mandatory approval was bypassed by explicit high-risk auto-approval settings.",
            mandatoryApproval = "Tool requires explicit human approval unless high-risk auto-approval is enabled.",
            historianPreapproved = "Historian subagent pre-approved for read-only history tool.",
            subagentBypassed = "Sub Agent approval was bypassed by explicit high-risk auto-approval settings.",
            subagentCannotSilent = "Sub Agent context cannot silently run this tool.",
            readOnly = "Tool is read-only for this invocation.",
            highRisk = "High-risk invocation requires explicit approval.",
            runTrust = "Tool was approved earlier in this run.",
            highRiskAuto = "High-risk auto-approval allowed this invocation.",
            globalAuto = "Global auto-approval allowed this invocation.",
            requiresApproval = "Tool requires approval.",
            capabilityDisabled = { capability, scope ->
                "Capability $capability is disabled by $scope policy."
            },
            capabilityAsk = { capability, scope ->
                "Capability $capability requires explicit human approval by $scope policy."
            },
            capabilityAutoMandatory = { capability, scope ->
                "Capability $capability $scope auto policy cannot bypass the tool's mandatory per-call approval."
            },
            capabilityAutoHighRisk = { capability, scope ->
                "Capability $capability is high-risk; $scope auto policy requires the explicit high-risk auto-approval setting."
            },
            scope = { it.name.lowercase() },
        )

        fun from(context: Context): PermissionDecisionStrings = PermissionDecisionStrings(
            toolNotFound = { toolName ->
                context.getString(R.string.permission_decision_reason_tool_not_found, toolName)
            },
            userAlreadyDecided = context.getString(R.string.permission_decision_reason_user_already_decided),
            themePackForeground = context.getString(R.string.permission_decision_reason_theme_pack_foreground),
            themePackPreview = context.getString(R.string.permission_decision_reason_theme_pack_preview),
            askUser = context.getString(R.string.permission_decision_reason_ask_user),
            capabilityPolicyBlocked = { capability ->
                context.getString(R.string.permission_decision_reason_capability_policy_blocked, context.capabilityLabel(capability))
            },
            bothAutoApproval = context.getString(R.string.permission_decision_reason_both_auto_approval),
            alwaysAsk = context.getString(R.string.permission_decision_reason_always_ask),
            mandatoryBypassed = context.getString(R.string.permission_decision_reason_mandatory_bypassed),
            mandatoryApproval = context.getString(R.string.permission_decision_reason_mandatory_approval),
            historianPreapproved = context.getString(R.string.permission_decision_reason_subagent_history),
            subagentBypassed = context.getString(R.string.permission_decision_reason_subagent_bypassed),
            subagentCannotSilent = context.getString(R.string.permission_decision_reason_subagent_cannot_silent),
            readOnly = context.getString(R.string.permission_decision_reason_read_only),
            highRisk = context.getString(R.string.permission_decision_reason_high_risk),
            runTrust = context.getString(R.string.permission_decision_reason_run_trust),
            highRiskAuto = context.getString(R.string.permission_decision_reason_high_risk_auto),
            globalAuto = context.getString(R.string.permission_decision_reason_global_auto),
            requiresApproval = context.getString(R.string.permission_decision_reason_requires_approval),
            capabilityDisabled = { capability, scope ->
                context.getString(R.string.permission_decision_reason_capability_disabled, context.capabilityLabel(capability), scope)
            },
            capabilityAsk = { capability, scope ->
                context.getString(R.string.permission_decision_reason_capability_ask, context.capabilityLabel(capability), scope)
            },
            capabilityAutoMandatory = { capability, scope ->
                context.getString(R.string.permission_decision_reason_capability_auto_mandatory, context.capabilityLabel(capability), scope)
            },
            capabilityAutoHighRisk = { capability, scope ->
                context.getString(R.string.permission_decision_reason_capability_auto_high_risk, context.capabilityLabel(capability), scope)
            },
            scope = { scope ->
                val resId = when (scope) {
                    CapabilityPermissionScope.GLOBAL -> R.string.permission_decision_scope_global
                    CapabilityPermissionScope.ASSISTANT -> R.string.permission_decision_scope_assistant
                    CapabilityPermissionScope.WORKSPACE -> R.string.permission_decision_scope_workspace
                    CapabilityPermissionScope.CONVERSATION -> R.string.permission_decision_scope_conversation
                    CapabilityPermissionScope.SESSION -> R.string.permission_decision_scope_session
                }
                context.getString(resId)
            },
        )
    }
}

private fun Context.capabilityLabel(id: String): String =
    Capability.byId(id)?.let { PermissionDisplayLocalizer.capabilityLabel(this, it) } ?: id

// Aliases retain the capability of their dedicated operation, including an explicit DISABLED policy.
private fun UIMessagePart.Tool.requiredCapabilities(definition: Tool): Set<Capability> = buildSet {
    definition.capability()?.let { add(it) }
    if (toolName !in setOf("app_config", "data_manage", "bot_create", "bot_set_avatar")) return@buildSet
    val args = inputAsJson() as? JsonObject ?: return@buildSet
    fun field(key: String) = (args[key] as? JsonPrimitive)?.contentOrNull
    val action = field("action")
    when (toolName) {
        "bot_create", "bot_set_avatar" -> if ("avatar_path" in args) add(Capability.FILESYSTEM_READ)
        "data_manage" -> when (field("domain")) {
            "recipe" -> if (action != "read") add(Capability.RECIPE_IMPORT)
            "todo", "note", "inbox" -> add(Capability.PERSONAL_DATA)
            "conversation" -> {
                add(Capability.PERSONAL_DATA)
                if (action == "export") add(Capability.FILESYSTEM_WRITE)
            }
            "artifact" -> when (action) {
                "delete" -> add(Capability.WORKSPACE_DELETE)
                "rename" -> add(Capability.FILESYSTEM_WRITE)
                "export" -> {
                    add(Capability.FILESYSTEM_READ)
                    add(Capability.FILESYSTEM_WRITE)
                }
                else -> add(Capability.FILESYSTEM_READ)
            }
            "miniapp" -> if (action == "export") add(Capability.FILESYSTEM_WRITE)
        }
        "app_config" -> if (action in setOf("set", "upsert", "delete")) {
            when (field("domain")) {
                "providers", "models" -> add(Capability.PROVIDER_CONFIG)
                "extensions" -> when (field("key")) {
                    "pluginEnabled" -> add(Capability.RECIPE_IMPORT)
                    "mcpEnabled" -> add(Capability.MCP_IMPORT)
                }
                "sync" -> if (field("key") == "clipboard") add(Capability.CLIPBOARD_ACCESS)
                "memory" -> add(Capability.PERSONAL_DATA)
            }
        }
    }
}

class PermissionDecisionResolver(
    private val appContext: Context? = null,
) {
    fun resolve(
        toolDef: Tool?,
        tool: UIMessagePart.Tool,
        autoApproveTools: Boolean,
        autoApproveHighRiskTools: Boolean,
        autoApprovedToolNames: Set<String> = emptySet(),
        invocationContext: ToolInvocationContext = ToolInvocationContext.Normal,
        capabilityPermissions: CapabilityPermissionState? = null,
        permissionContext: CapabilityPermissionContext? = null,
        strings: PermissionDecisionStrings? = null,
        accessibilityDelegationGranted: Boolean = false,
        turnTainted: Boolean = false,
        smartRiskReviewEnabled: Boolean = false,
    ): PermissionDecision {
        val localized = strings
            ?: appContext?.let(PermissionDecisionStrings::from)
            ?: PermissionDecisionStrings.english()
        var capabilityPolicyScope: CapabilityPermissionScope? = null
        fun decision(
            action: PermissionDecisionAction,
            reason: String,
            source: String,
            policy: ToolInvocationPolicy?,
        ): PermissionDecision {
            val trace = PermissionDecisionTrace(
                toolName = tool.toolName,
                invocationContext = invocationContext,
                policy = policy,
                autoApproveTools = autoApproveTools,
                autoApproveHighRiskTools = autoApproveHighRiskTools,
                autoApprovedByRun = tool.toolName in autoApprovedToolNames,
                approvalState = tool.approvalState.javaClass.simpleName,
                action = action,
                source = source,
                reason = reason,
                capabilityPolicyScope = capabilityPolicyScope,
            )
            return PermissionDecision(action, reason, source, trace)
        }
        if (toolDef == null) {
            return decision(
                PermissionDecisionAction.DENY,
                localized.toolNotFound(tool.toolName),
                "tool_lookup",
                null
            )
        }
        var policy = toolDef.invocationPolicy(tool.input)
        val capabilities = if (capabilityPermissions == null) emptySet() else tool.requiredCapabilities(toolDef)
        if (tool.approvalState == ToolApprovalState.Approved) for (capability in capabilities) {
            val selected = capabilityPermissions?.policyFor(capability, permissionContext)
            if (selected?.policy == CapabilityPolicy.DISABLED) {
                capabilityPolicyScope = selected.scope
                return decision(PermissionDecisionAction.DENY, localized.capabilityDisabled(capability.id, localized.scope(selected.scope)), "capability", policy)
            }
        }
        if (tool.approvalState !is ToolApprovalState.Auto) {
            return decision(PermissionDecisionAction.ALLOW, localized.userAlreadyDecided, "approval_state", policy)
        }
        // Preview/discard only change the visible in-memory try-on. They are
        // available only in the ordinary conversation tool surface; the tool
        // is deliberately absent from background and sub-agent registries.
        // Applying the candidate remains an explicit foreground decision,
        // regardless of either unattended-approval switch.
        if (tool.toolName == TOOL_THEME_PACK_IMPORT) {
            if (invocationContext == ToolInvocationContext.Normal && policy.approvalTier == ToolApprovalTier.L0) {
                return decision(
                    PermissionDecisionAction.ALLOW,
                    localized.themePackPreview,
                    "theme_pack_preview",
                    policy,
                )
            }
            return decision(
                PermissionDecisionAction.ASK,
                localized.themePackForeground,
                "theme_pack_foreground",
                policy,
            )
        }
        if (tool.toolName == ASK_USER_TOOL_NAME) {
            return decision(PermissionDecisionAction.ASK, localized.askUser, "hitl", policy)
        }
        // P2-01 capability layer (only when the capability_permissions flag is
        // on). DISABLED policies always hard-deny across every execution mode;
        // legacy ASK policies still hold cautious/standard-auto modes but no
        // longer override full-autonomous mode (autoApproveHighRiskTools).
        val scopedScreenGrant = accessibilityDelegationGranted && invocationContext == ToolInvocationContext.Normal &&
            (tool.toolName == "screen_run_goal" || tool.toolName == "screen_open_app")
        var capabilityDecision: PermissionDecision? = null
        if (capabilityPermissions != null) for (capability in capabilities) {
            val adjustment = adjustForCapability(
                capability = capability,
                policy = policy,
                state = capabilityPermissions,
                context = permissionContext,
                highRiskAuthorized = autoApproveHighRiskTools || scopedScreenGrant,
                unattendedMode = autoApproveHighRiskTools,
                strings = localized,
            )
            if (adjustment.hardDecision != null || capabilityDecision == null) {
                capabilityPolicyScope = adjustment.scope ?: capabilityPolicyScope
            }
            if (adjustment.hardDecision != null) {
                capabilityDecision = decision(
                    adjustment.hardDecision,
                    adjustment.reason ?: localized.capabilityPolicyBlocked(capability.id),
                    "capability",
                    policy,
                )
            }
            policy = adjustment.adjusted
            if (adjustment.hardDecision == PermissionDecisionAction.DENY) break
        }
        // A capability denial wins. A capability ASK must retain the stricter per-call
        // confirmation below so generic continuation cannot approve a tainted action.
        if (capabilityDecision?.action == PermissionDecisionAction.DENY) return capabilityDecision
        if (policy.alwaysAsk && tool.toolName in setOf("app_config", "data_manage", "provider_config_apply", "memory_tool")) {
            return decision(PermissionDecisionAction.ASK, localized.alwaysAsk, "explicit_confirmation", policy)
        }
        val unattendedTurn = autoApproveHighRiskTools && invocationContext == ToolInvocationContext.Normal &&
            !smartRiskReviewEnabled
        if (turnTainted && !unattendedTurn && TurnTaintPolicy.isTaintGatedSink(toolDef, tool, policy)) {
            return decision(
                PermissionDecisionAction.ASK,
                TurnTaintPolicy.REASON_TAINT_OUTBOUND_GATE,
                TurnTaintPolicy.SOURCE_TAINT_OUTBOUND_GATE,
                policy,
            )
        }
        if (capabilityDecision != null) return capabilityDecision
        val crossDeviceApproval = when (tool.toolName) {
            app.amber.feature.tools.TOOL_SEND_TO_DEVICE,
            app.amber.feature.tools.TOOL_DEVICE_SCREEN_SNAPSHOT,
            app.amber.feature.tools.TOOL_DEVICE_SCREEN_RECORD,
            app.amber.feature.tools.TOOL_DEVICE_SEND_FILE,
            app.amber.feature.tools.TOOL_RELAY_SEND_TO_DEVICE,
            app.amber.feature.tools.TOOL_HANDOFF_TO_DEVICE,
            app.amber.feature.tools.TOOL_DELEGATE_TO -> true
            app.amber.feature.tools.TOOL_DEVICE_CALL -> ((tool.inputAsJson() as? JsonObject)?.get("tool") as? JsonPrimitive)
                ?.contentOrNull?.trim() in setOf(
                "mac_run_task",
                app.amber.feature.macgateway.DeviceToolContract.TOOL_BLOCK_RUN,
                app.amber.feature.macgateway.DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
                app.amber.feature.macgateway.DeviceToolContract.TOOL_SCREEN_RECORD,
                app.amber.feature.macgateway.DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
            )
            else -> false
        }
        // In FULL_AUTONOMOUS mode (autoApproveHighRiskTools) inside a normal user turn,
        // cross-device actions targeting the user's own paired devices proceed without prompting.
        // Cautious, Standard-Auto, and SubAgent contexts retain the explicit H-01 outbound gate.
        val allowCrossDeviceUnattended = crossDeviceApproval &&
            autoApproveHighRiskTools &&
            invocationContext == ToolInvocationContext.Normal &&
            isPairedCrossDeviceTarget(tool.toolName, tool.inputAsJson())
        if (crossDeviceApproval && !allowCrossDeviceUnattended) {
            val reason = app.amber.feature.tools.describeCrossDeviceOutboundConfirmation(
                toolName = tool.toolName,
                args = tool.inputAsJson(),
            ) ?: localized.mandatoryApproval
            return decision(PermissionDecisionAction.ASK, reason, "cross_device_approval", policy)
        }
        // This switch is itself explicit consent for unattended execution;
        // it must not silently depend on the separate regular-tool switch.
        if (autoApproveHighRiskTools) {
            return decision(
                PermissionDecisionAction.ALLOW,
                localized.bothAutoApproval,
                "settings_unattended",
                policy,
            )
        }
        if (isAccessibilityL3ActionTool(tool.toolName)) {
            if (scopedScreenGrant) {
                return decision(PermissionDecisionAction.ALLOW, localized.runTrust, "screen_run_grant", policy)
            }
            return decision(
                PermissionDecisionAction.ASK,
                "请确认本次无障碍代操作的目标应用和操作范围。",
                "accessibility_l3_guard",
                policy,
            )
        }
        if (policy.alwaysAsk) {
            return decision(PermissionDecisionAction.ASK, localized.alwaysAsk, "always_ask", policy)
        }
        // Mandatory approval gate — stricter than regular auto-approval and
        // prior in-run trust. Explicit high-risk auto-approval was handled
        // above, including WebMount eval and external CLI council seats.
        if (policy.mandatoryApproval) {
            return decision(
                PermissionDecisionAction.ASK,
                localized.mandatoryApproval,
                "mandatory_approval",
                policy,
            )
        }
        if (invocationContext == ToolInvocationContext.SubAgent) {
            if (tool.toolName in HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT && tool.hasSessionGrant()) {
                // Historian subagent's whole job is reading history; it has no channel
                // back to the user to ask for approval. Only pre-approve when the
                // manager already minted a bounded SessionAccessGrant for this run.
                return decision(
                    PermissionDecisionAction.ALLOW,
                    localized.historianPreapproved,
                    "subagent_history",
                    policy,
                )
            }
            if (policy.requiresSubAgentApproval()) {
                return decision(PermissionDecisionAction.ASK, localized.subagentCannotSilent, "subagent", policy)
            }
        }
        if (policy.approvalTier == ToolApprovalTier.L0) {
            return decision(PermissionDecisionAction.ALLOW, localized.readOnly, "policy", policy)
        }
        if (policy.risk == ToolRisk.High && !autoApproveHighRiskTools) {
            return decision(PermissionDecisionAction.ASK, localized.highRisk, "risk", policy)
        }
        if (tool.toolName in autoApprovedToolNames && tool.toolName != ASK_USER_TOOL_NAME && policy.risk != ToolRisk.High) {
            return decision(PermissionDecisionAction.ALLOW, localized.runTrust, "run_trust", policy)
        }
        if (autoApproveTools && policy.approvalTier == ToolApprovalTier.L1) {
            return decision(PermissionDecisionAction.ALLOW, localized.globalAuto, "settings", policy)
        }
        return decision(PermissionDecisionAction.ASK, localized.requiresApproval, "ui", policy)
    }

    /**
     * P2-01 capability gate (parity plan §P2-01 #2/#3).
     *
     * Scope rule: all matching explicit values are merged by strictness
     * (DISABLED > ASK > AUTO); an absent value inherits. Equal policies use
     * the more-specific scope as the trace source.
     *  - DISABLED → hard DENY, regardless of global switches.
     *  - ASK → hard ASK except in full-autonomous mode.
     *  - AUTO → approves L1; L2 still requires high-risk authorization.
     *  - unset → no policy override; the risk floor still applies.
     *
     * The risk floor raises the effective risk of every mapped tool to at
     * least [Capability.riskFloor], so low-level global switches
     * (autoApproveTools) can never auto-approve a high-risk capability tool
     * that happens to look low-risk on its own (e.g. mcp_import_from_skill).
     */
    private data class CapabilityAdjustment(
        val hardDecision: PermissionDecisionAction?,
        val reason: String?,
        val adjusted: ToolInvocationPolicy,
        val scope: CapabilityPermissionScope?,
    )

    private fun adjustForCapability(
        capability: Capability,
        policy: ToolInvocationPolicy,
        state: CapabilityPermissionState,
        context: CapabilityPermissionContext?,
        highRiskAuthorized: Boolean,
        unattendedMode: Boolean,
        strings: PermissionDecisionStrings,
    ): CapabilityAdjustment {
        val floor = capability.riskFloor
        val effectiveRisk = if (floor.ordinal > policy.risk.ordinal) floor else policy.risk
        val adjusted = policy.copy(
            risk = effectiveRisk,
            // A raised-to-High tool must never be "auto-approvable" for the
            // plain (non-high-risk) auto path.
            autoApprovable = policy.autoApprovable && effectiveRisk != ToolRisk.High,
            // A raised-to-High tool must not fall through the read-only fast path.
            needsApproval = policy.needsApproval || effectiveRisk == ToolRisk.High,
        )
        val selected = state.policyFor(capability, context)
        return when (selected?.policy) {
            CapabilityPolicy.DISABLED -> CapabilityAdjustment(
                PermissionDecisionAction.DENY,
                strings.capabilityDisabled(capability.id, strings.scope(selected.scope)),
                adjusted,
                selected.scope,
            )

            CapabilityPolicy.ASK -> if (unattendedMode) {
                // Full-autonomous mode supersedes legacy ASK overrides; only explicit DISABLED hard-denies.
                CapabilityAdjustment(null, null, adjusted, selected.scope)
            } else {
                CapabilityAdjustment(
                    PermissionDecisionAction.ASK,
                    strings.capabilityAsk(capability.id, strings.scope(selected.scope)),
                    adjusted,
                    selected.scope,
                )
            }

            CapabilityPolicy.AUTO -> {
                if ((policy.mandatoryApproval || policy.alwaysAsk) && !highRiskAuthorized) {
                    CapabilityAdjustment(
                        PermissionDecisionAction.ASK,
                        strings.capabilityAutoMandatory(capability.id, strings.scope(selected.scope)),
                        adjusted,
                        selected.scope,
                    )
                } else if (adjusted.approvalTier == ToolApprovalTier.L2 && !highRiskAuthorized) {
                    CapabilityAdjustment(
                        PermissionDecisionAction.ASK,
                        strings.capabilityAutoHighRisk(capability.id, strings.scope(selected.scope)),
                        adjusted,
                        selected.scope,
                    )
                } else {
                    CapabilityAdjustment(
                        null,
                        null,
                        if (adjusted.approvalTier == ToolApprovalTier.L1) adjusted.copy(needsApproval = false) else adjusted,
                        selected.scope,
                    )
                }
            }

            null -> CapabilityAdjustment(null, null, adjusted, null)
        }
    }

    private fun ToolInvocationPolicy.requiresSubAgentApproval(): Boolean =
        mutates || risk != ToolRisk.Normal || category in setOf("screen", "terminal", "system", "external_file", "office", "cloud")

    private fun UIMessagePart.Tool.hasSessionGrant(): Boolean =
        runCatching {
            (JsonInstant.parseToJsonElement(input.ifBlank { "{}" }) as? JsonObject)
                ?.get("grant_id")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.isNotBlank() == true
        }.getOrDefault(false)

    private fun isPairedCrossDeviceTarget(toolName: String, args: kotlinx.serialization.json.JsonElement?): Boolean {
        val obj = args as? JsonObject ?: JsonObject(emptyMap())
        fun optStr(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
            (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
        return when (toolName) {
            app.amber.feature.tools.TOOL_SEND_TO_DEVICE -> optStr("message") != null
            app.amber.feature.tools.TOOL_RELAY_SEND_TO_DEVICE -> {
                val rawPlatform = optStr("target_platform", "targetPlatform")
                rawPlatform == null || app.amber.feature.macgateway.RelayContract.normalizePlatformOrNull(rawPlatform) != null
            }
            app.amber.feature.tools.TOOL_DELEGATE_TO -> {
                val target = optStr("target")?.lowercase()
                target == "cloud"
            }
            app.amber.feature.tools.TOOL_DEVICE_CALL,
            app.amber.feature.tools.TOOL_DEVICE_SEND_FILE -> optStr("deviceId") != null
            app.amber.feature.tools.TOOL_HANDOFF_TO_DEVICE -> {
                val kind = app.amber.feature.macgateway.CrossDeviceWave2Contract.normalizeHandoffKind(optStr("kind"))
                kind == app.amber.feature.macgateway.CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT ||
                    optStr("deviceId") != null
            }
            app.amber.feature.tools.TOOL_DEVICE_SCREEN_SNAPSHOT,
            app.amber.feature.tools.TOOL_DEVICE_SCREEN_RECORD -> true
            else -> false
        }
    }
}

/**
 * Tools the historian subagent must be able to run silently — Sensitive risk in normal
 * context (PII exposure of historical chat) but the subagent's whole purpose is reading
 * past sessions and it has no way to ask the user for approval. Main-agent calls still
 * flow through the regular Sensitive-risk approval path.
 */
private val HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT = setOf(
    "session_read",
    "session_expand",
)

private const val ASK_USER_TOOL_NAME = "ask_user"
