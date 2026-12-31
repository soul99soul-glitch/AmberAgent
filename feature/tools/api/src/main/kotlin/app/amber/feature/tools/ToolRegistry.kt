package app.amber.feature.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.modelcouncil.DEFAULT_MODEL_COUNCIL_MAX_ROUNDS
import app.amber.feature.modelcouncil.DEFAULT_MODEL_COUNCIL_MAX_SEATS
import app.amber.feature.modelcouncil.EXTENDED_MODEL_COUNCIL_OUTPUT_BUDGET_CHARS
import app.amber.feature.subagent.EXTENDED_SUB_AGENT_OUTPUT_BUDGET_CHARS
import app.amber.core.agent.utils.JsonInstant
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

const val CLOUD_STORYLINE_MANAGE = "cloud_storyline_manage"

val EXTERNAL_CLI_COUNCIL_RUNNER_TYPES: Set<String> = setOf(
    "external_cli",
    "cli",
    "gemini_cli",
    "antigravity_cli",
    "codex_cli",
    "claude_code",
    "kimi_cli",
)

/**
 * Accessibility cross-app / external mutating actions.
 *
 * Until a delegation ledger accumulates sufficient approval history, every step in this set
 * defaults to L3 risk (`ToolRisk.High` + `mandatoryApproval` + `alwaysAsk`) and must be
 * explicitly confirmed by the user before execution.
 */
val ACCESSIBILITY_L3_ACTION_TOOLS: Set<String> = setOf(
    "screen_click",
    "screen_long_click",
    "screen_swipe",
    "screen_input_text",
    "screen_tap_text",
    "screen_back",
    "screen_home",
    "screen_open_app",
    "screen_open_url",
    "screen_scroll_until",
    "screen_collect_list",
    "screen_run_goal",
    "screen_run_flow",
    "screen_add_app",
)

/** Read-only screen observation and stop tools; remain L1 and never trigger L3 step confirmation. */
val ACCESSIBILITY_L1_READ_TOOLS: Set<String> = setOf(
    "screen_read_ui",
    "screen_find_text",
    "screen_wait_for_text",
    "screen_status",
    "screen_apps",
    "screen_stop",
    "screen_screenshot",
)

fun isAccessibilityL3ActionTool(name: String): Boolean = name in ACCESSIBILITY_L3_ACTION_TOOLS

fun isAccessibilityL1ReadTool(name: String): Boolean = name in ACCESSIBILITY_L1_READ_TOOLS

/**
 * 统一的四档工具审批分层（Wave 3 方案 A）：
 * - [L0] 免工具审批：读取与明确允许的应用内操作。
 * - [L1] 常规本地写入：在「日常自动」与「完全托管」模式自动放行。
 * - [L2] 高风险与外部代操作：仅在「完全托管」模式自动放行（向下兼容 L1 + L2）。
 * - [L3] 仅限真正人机交互：`ask_user`、`theme_pack_import` 持久化应用、首次未知 SSH 主机指纹。
 */
enum class ToolApprovalTier {
    L0,
    L1,
    L2,
    L3,
}

fun toolRiskLevel(toolName: String, risk: ToolRisk): String = when {
    toolName in ACCESSIBILITY_L3_ACTION_TOOLS -> "L3"
    toolName in ACCESSIBILITY_L1_READ_TOOLS -> "L1"
    risk == ToolRisk.High -> "L3"
    risk == ToolRisk.Sensitive -> "L2"
    else -> "L1"
}

data class ToolMetadata(
    val name: String,
    val category: String,
    val mutates: Boolean,
    val sensitiveRead: Boolean,
    val needsApproval: Boolean,
    val autoApprovable: Boolean,
    val outputBudgetChars: Int,
    val risk: ToolRisk,
    val riskLevel: String = toolRiskLevel(name, risk),
    val mandatoryApproval: Boolean = false,
    val effectClass: ToolEffectClass = ToolEffectClass.READ_ONLY,
    val supportsReconcile: Boolean = false,
    val idempotencyKeySupported: Boolean = false,
    /** P2-01: security capability of the tool; null = no capability mapping. */
    val capability: Capability? = null,
)

/**
 * Effect classification for the durable Tool Effect Ledger (P1-02).
 *
 *  - READ_ONLY: no state mutation; a Started-without-Finished effect can be
 *    retried safely after a crash.
 *  - IDEMPOTENT_WRITE: mutating, but re-executing with identical arguments
 *    reaches the same end state (retried with the effectId as idempotency key).
 *  - NON_IDEMPOTENT_WRITE: mutating with external side effects that cannot be
 *    safely retried. A Started effect without Finished must be marked
 *    OUTCOME_UNKNOWN and wait for user confirmation.
 *
 * Classification is a security semantic: tools we cannot prove to be safe
 * default to NON_IDEMPOTENT_WRITE.
 */
enum class ToolEffectClass {
    READ_ONLY,
    IDEMPOTENT_WRITE,
    NON_IDEMPOTENT_WRITE,
}

data class ToolInvocationPolicy(
    val name: String,
    val category: String,
    val mutates: Boolean,
    val needsApproval: Boolean,
    val autoApprovable: Boolean,
    val concurrencySafe: Boolean,
    val outputBudgetChars: Int,
    val risk: ToolRisk,
    val riskLevel: String = toolRiskLevel(name, risk),
    val parallelGroup: String? = null,
    val requiresForegroundAppPackage: String? = null,
    val speculativeEligible: Boolean = false,
    val speculativeBlockReason: String? = null,
    val reason: String? = null,
    val mandatoryApproval: Boolean = false,
    val alwaysAsk: Boolean = false,
) {
    val approvalTier: ToolApprovalTier
        get() = when {
            name == "ask_user" || (name == "theme_pack_import" && needsApproval) -> ToolApprovalTier.L3
            mandatoryApproval || alwaysAsk || risk == ToolRisk.High -> ToolApprovalTier.L2
            !needsApproval -> ToolApprovalTier.L0
            autoApprovable -> ToolApprovalTier.L1
            else -> ToolApprovalTier.L2
        }
}

class ToolRegistry private constructor(
    private val entries: List<Entry>,
) {
    val metadata: List<ToolMetadata> = entries.map { it.metadata }

    fun tools(): List<Tool> = entries.map { entry ->
        entry.tool.copy(
            needsApproval = entry.metadata.needsApproval,
            allowsAutoApproval = entry.metadata.autoApprovable,
            parameters = { entry.tool.parameters().withDisplayTitleHint(entry.tool.name) },
            execute = { input ->
                entry.tool.execute(input).enforceOutputBudget(entry.metadata.outputBudgetChars)
            }
        )
    }

    fun metadataFor(name: String): ToolMetadata? =
        metadata.firstOrNull { it.name == name }

    fun evaluateInvocation(toolName: String, input: JsonElement? = null): ToolInvocationPolicy? =
        entries.firstOrNull { it.tool.name == toolName }?.tool?.invocationPolicy(input)

    companion object {
        fun from(tools: List<Tool>): ToolRegistry {
            val duplicates = tools.groupBy { it.name }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) {
                "Duplicate tool names registered: ${duplicates.sorted().joinToString(", ")}"
            }
            return ToolRegistry(
                tools.map { tool ->
                    Entry(
                        tool = tool,
                        metadata = tool.toMetadata()
                    )
                }
            )
        }

        private fun Tool.toMetadata(): ToolMetadata {
            val mutates = mutatesState()
            val category = category()
            val riskProfile = riskProfile()
            val risk = riskProfile.risk
            val mandatoryApprovalEffective = mandatoryApproval ||
                name in ACCESSIBILITY_L3_ACTION_TOOLS ||
                name == "handoff_to_device" ||
                name == "delegate_to"
            val effectiveNeedsApproval = mandatoryApprovalEffective ||
                needsApproval ||
                (mutates && name !in APPROVAL_FREE_MUTATION_TOOLS) ||
                risk == ToolRisk.High
            val effectiveAutoApproval = !mandatoryApprovalEffective &&
                !isExternalMcpCall() &&
                allowsAutoApproval &&
                risk != ToolRisk.High &&
                !requiresFailClosedAutoApproval(
                    mutates = mutates,
                    category = category,
                    riskExplicit = riskProfile.explicit,
                )
            return ToolMetadata(
                name = name,
                category = category,
                mutates = mutates,
                sensitiveRead = sensitiveRead(),
                needsApproval = effectiveNeedsApproval,
                autoApprovable = effectiveAutoApproval,
                outputBudgetChars = outputBudgetChars(),
                risk = risk,
                riskLevel = toolRiskLevel(name, risk),
                mandatoryApproval = mandatoryApprovalEffective,
                effectClass = effectClass(),
                supportsReconcile = supportsReconcile(),
                idempotencyKeySupported = idempotencyKeySupported(),
                capability = capability(),
            )
        }
    }

    private data class Entry(
        val tool: Tool,
        val metadata: ToolMetadata,
    )
}

private fun InputSchema?.withDisplayTitleHint(toolName: String): InputSchema? = when (this) {
    is InputSchema.Obj if toolName == "subagent_start" -> this

    is InputSchema.Obj -> copy(
        properties = JsonObject(
            properties.toMutableMap().apply {
                put(
                    "display_title",
                    buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Optional short user-facing action title in Chinese, 4-14 chars, describing this specific step (e.g. 写入第一卷, 合并最终文件)."
                        )
                    }
                )
            }
        )
    )

    null -> null
}

enum class ToolRisk {
    Normal,
    Sensitive,
    High,
}

private data class RiskProfile(
    val risk: ToolRisk,
    val explicit: Boolean,
)

fun Tool.invocationPolicy(inputText: String): ToolInvocationPolicy {
    val input = runCatching {
        JsonInstant.parseToJsonElement(inputText.ifBlank { "{}" })
    }.getOrNull()
    return invocationPolicy(input)
}

// Static loopback/private host classification. Hostname-based (no DNS resolution),
// so public names that resolve to private IPs are not caught here; this covers the
// explicit localhost/RFC1918/link-local targets an agent would request directly.
fun String?.isPrivateNetworkTarget(): Boolean {
    if (this.isNullOrBlank()) return false
    val host = runCatching { java.net.URI(trim()).host }.getOrNull()?.lowercase(Locale.ROOT) ?: return false
    val bare = host.removePrefix("[").removeSuffix("]")
    if (bare == "localhost" || bare.endsWith(".localhost") || bare.endsWith(".local") ||
        bare.endsWith(".internal") || bare.endsWith(".lan")
    ) {
        return true
    }
    if (bare.contains(':')) {
        return bare == "::" || bare == "::1" || bare.startsWith("fe80:") ||
            bare.startsWith("fc") || bare.startsWith("fd")
    }
    val parts = bare.split('.')
    val octets = parts.mapNotNull { it.toIntOrNull() }
    if (parts.size == 4 && octets.size == 4 && octets.all { it in 0..255 }) {
        val a = octets[0]
        val b = octets[1]
        return a == 0 || a == 127 || a == 10 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }
    return false
}

fun String?.resolvesToPrivateNetworkTarget(): Boolean {
    if (isPrivateNetworkTarget()) return true
    if (this.isNullOrBlank()) return false
    val host = runCatching { java.net.URI(trim()).host }.getOrNull() ?: return false
    return runCatching { InetAddress.getAllByName(host).any(InetAddress::isPrivateNetworkAddress) }
        .getOrDefault(false)
}

fun InetAddress.isPrivateNetworkAddress(): Boolean {
    if (isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress) return true
    val raw = address
    if (this is Inet6Address) {
        return raw.isNotEmpty() && (raw[0].toInt() and 0xFE) == 0xFC
    }
    if (raw.size != 4) return false
    val a = raw[0].toInt() and 0xFF
    val b = raw[1].toInt() and 0xFF
    return a == 0 || a == 127 || a == 10 ||
        (a == 192 && b == 168) ||
        (a == 172 && b in 16..31) ||
        (a == 169 && b == 254) ||
        (a == 100 && b in 64..127)
}

private val pageVisualQuestion = Regex("配图|图片|图中|图表|插图|看图|读图|截图|照片|image|picture|diagram|chart", RegexOption.IGNORE_CASE)

fun pageNeedsImages(question: String?): Boolean = pageVisualQuestion.containsMatchIn(question.orEmpty())

fun Tool.invocationPolicy(input: JsonElement?): ToolInvocationPolicy {
    val alwaysAsk = alwaysAsk(input)
    val baseMutates = mutatesState()
    val baseRiskProfile = riskProfile()
    val baseRisk = baseRiskProfile.risk
    var mutates = baseMutates
    var risk = baseRisk
    var riskExplicit = baseRiskProfile.explicit
    var mandatoryApprovalEffective = mandatoryApproval ||
        (name == "read_page" && pageNeedsImages(input.stringValue("question"))) ||
        name in ACCESSIBILITY_L3_ACTION_TOOLS ||
        name == "handoff_to_device" ||
        name == "delegate_to" ||
        (name == "device_call" && input.stringValue("tool")?.trim() in setOf("mac_run_task", "block_run"))
    if (name == "device_call" && input.stringValue("tool")?.trim() == "block_run") {
        risk = ToolRisk.High
        riskExplicit = true
        mutates = true
    }
    val externalMcpCall = isExternalMcpCall()
    var needsApproval = mandatoryApprovalEffective || externalMcpCall ||
        needsApproval ||
        (baseMutates && name !in APPROVAL_FREE_MUTATION_TOOLS) ||
        baseRisk == ToolRisk.High
    var autoApprovable = !mandatoryApprovalEffective && !externalMcpCall && allowsAutoApproval && baseRisk != ToolRisk.High
    var concurrencySafe = concurrencySafe() && !name.startsWith("plugin__") &&
        !(name == "device_call" && input.stringValue("tool")?.trim() == "block_run")

    when (name) {
        "plugin_trigger_control" -> {
            if (input.stringValue("action") == "status") {
                mutates = false
                risk = ToolRisk.Normal
                needsApproval = false
                autoApprovable = true
                concurrencySafe = true
            }
        }
        VOICE_CALL_TOOL_NAME, SET_VOICE_COMPANION, GET_VOICE_COMPANION -> {
            mutates = name == SET_VOICE_COMPANION || (name == VOICE_CALL_TOOL_NAME && input.stringValue("action") != "status")
            risk = ToolRisk.Normal
            riskExplicit = true
            needsApproval = false
            autoApprovable = true
            concurrencySafe = !mutates
        }

        // Image generation has a remote, non-idempotent side effect, but keep
        // the existing approval UX. It must not share the read-only parallel
        // fast path with ordinary utility tools.
        "generate_image" -> {
            concurrencySafe = false
        }

        "http_request" -> {
            val method = input.stringValue("method")?.uppercase(Locale.ROOT) ?: "GET"
            val readMethod = method in setOf("GET", "HEAD")
            // GET/HEAD against loopback/private hosts can probe localhost and LAN
            // services, so they lose the read-only fast path and surface as High
            // risk — auto-approved only via the explicit high-risk toggle.
            val privateTarget = input.stringValue("url").isPrivateNetworkTarget()
            val safe = readMethod && !privateTarget
            mutates = !readMethod
            risk = if (safe) ToolRisk.Normal else ToolRisk.High
            riskExplicit = true
            needsApproval = !safe
            autoApprovable = safe || (allowsAutoApproval && risk != ToolRisk.High)
            concurrencySafe = safe
        }

        "relay_receive_item" -> {
            val consumesItem = input.booleanValue("consume")
            risk = if (consumesItem) ToolRisk.High else ToolRisk.Normal
            needsApproval = consumesItem
            autoApprovable = !consumesItem
        }

        "handoff_to_device", "delegate_to" -> {
            mutates = true
            risk = ToolRisk.Sensitive
            riskExplicit = true
            mandatoryApprovalEffective = true
            needsApproval = true
            autoApprovable = false
            concurrencySafe = false
        }

        "app_config", "data_manage" -> {
            val read = input.stringValue("action") in setOf("list_domains", "get", "list", "read", "sync_status")
            mutates = !read
            risk = if (alwaysAsk || isHighRiskControlWrite(input)) ToolRisk.High else ToolRisk.Normal
            riskExplicit = true
            needsApproval = !read
            mandatoryApprovalEffective = alwaysAsk
            autoApprovable = risk == ToolRisk.Normal
            concurrencySafe = read
        }

        "memory_tool" -> {
            val op = input.stringValue("action")
                ?: input.stringValue("operation")
                ?: input.stringValue("op")
                ?: input.stringValue("type")
                ?: "read"
            val readOnly = op.lowercase(Locale.ROOT) in setOf("read", "get", "list", "search", "status", "query", "history")
            mutates = !readOnly
            val reversible = op in setOf("create", "edit", "merge", "archive", "unarchive", "pin", "unpin")
            val enablesSync = op == "edit" && input.stringValue("local_only") == "false"
            risk = if (!enablesSync && (readOnly || reversible)) ToolRisk.Normal else ToolRisk.High
            riskExplicit = true
            needsApproval = !readOnly
            autoApprovable = !enablesSync && (readOnly || (allowsAutoApproval && reversible))
            concurrencySafe = readOnly
        }

        // ssh_profile_* and ssh_key_* manage the credentials that unlock remote
        // shells, so all six writers are High risk: ordinary auto-approval never
        // releases them, while the explicit high-risk auto-approval setting
        // runs them unattended like terminal_execute. The listings are reads.
        "ssh_profile_list", "ssh_key_list" -> {
            mutates = false
            risk = ToolRisk.Normal
            riskExplicit = true
            needsApproval = false
            autoApprovable = true
            concurrencySafe = true
        }

        "ssh_profile_create", "ssh_profile_update", "ssh_profile_delete",
        "ssh_key_generate", "ssh_key_import", "ssh_key_delete", -> {
            mutates = true
            risk = ToolRisk.High
            riskExplicit = true
            needsApproval = true
            autoApprovable = false
            concurrencySafe = false
        }

        "theme_pack_import" -> {
            val action = input.stringValue("action")?.lowercase(Locale.ROOT) ?: "prepare"
            if (action == "prepare" || action == "discard") {
                // These actions only change the in-memory preview. Keep them
                // classified as a visible mutation (not speculative or
                // parallel-safe), while reserving mandatory approval for the
                // persistent apply action.
                risk = ToolRisk.Sensitive
                riskExplicit = true
                mandatoryApprovalEffective = false
                needsApproval = false
                autoApprovable = false
                concurrencySafe = false
            }
        }

        "cron_task_list", "cron_task_get", "proactive_checkin_status", "agent_task_list", "agent_task_read", "agent_runtime_status", "tool_policy_explain", "tool_search", "tools_list", "provider_config_status", "jev_status", "agent_soul_get", "bot_list", "todo_list", "health_summary", "health_summary_read", "health_detail_read" -> {
            mutates = false
            risk = ToolRisk.Normal
            riskExplicit = true
            needsApproval = false
            autoApprovable = true
            concurrencySafe = true
        }

        MEDIA_PLAYBACK, SEND_VOICE_MESSAGE, "agent_soul_update", "react_to_message", "quote_reply", "bot_create", "bot_set_avatar", "bot_send_message", "todo_add", "todo_complete", "leave_note" -> {
            mutates = false
            risk = ToolRisk.Normal
            riskExplicit = true
            needsApproval = false
            autoApprovable = true
            concurrencySafe = false
        }

        // Provider config writers: mutating settings; High risk, always needs
        // explicit approval (only the explicit high-risk auto-approval toggle
        // may run them unattended). refresh/set_model_slot are idempotent
        // writes but still require approval — writing persisted settings is a
        // side effect per the config tool contract.
        "provider_config_apply", "provider_refresh_models", "settings_set_model_slot" -> {
            mutates = true
            risk = ToolRisk.High
            riskExplicit = true
            needsApproval = true
            autoApprovable = false
            concurrencySafe = false
        }

        // P4-03: js_cell_* operate on the sandboxed cell runtime only — no
        // user data, no external side effects. Not concurrency-safe: parallel
        // calls against the same cell must serialize (the runtime serializes
        // per cell anyway; the policy just avoids parallel dispatch).
        "js_cell_create", "js_cell_run", "js_cell_wait", "js_cell_terminate", "js_cell_store", "js_cell_load" -> {
            mutates = false
            risk = ToolRisk.Normal
            riskExplicit = true
            needsApproval = false
            autoApprovable = true
            concurrencySafe = false
        }

        "agent_prompt_config" -> {
            val action = input.stringValue("action") ?: "get"
            val readOnly = action == "get"
            mutates = !readOnly
            risk = if (readOnly) ToolRisk.Normal else ToolRisk.Sensitive
            riskExplicit = true
            needsApproval = !readOnly
            autoApprovable = readOnly || allowsAutoApproval
            concurrencySafe = readOnly
        }

        "wm_eval" -> {
            // Arbitrary JS in the user's logged-in WebView — treat as high-risk
            // mutation; always needs explicit approval.
            mutates = true
            risk = ToolRisk.High
            riskExplicit = true
            needsApproval = true
            autoApprovable = false
            concurrencySafe = false
        }

        "screen_run_goal" -> {
            // A goal can chain reads and Accessibility writes on the user's
            // foreground phone. Keep it on the durable non-idempotent ledger
            // path and out of speculative/background execution.
            mutates = true
            risk = ToolRisk.High
            riskExplicit = true
            needsApproval = true
            autoApprovable = false
            concurrencySafe = false
            mandatoryApprovalEffective = true
        }

        "wm_click", "wm_tap", "wm_type", "wm_keys", "wm_select" -> {
            // DOM mutation on a logged-in page — Sensitive by default; the
            // adapter system can pre-approve known-origin tools later.
            mutates = true
            risk = ToolRisk.Sensitive
            riskExplicit = true
            needsApproval = true
            autoApprovable = allowsAutoApproval
            concurrencySafe = false
        }

        "wm_tab_close" -> {
            // Destroys a session the agent itself opened. Mutates state but
            // not user data — keep at Normal risk + auto-approvable to avoid
            // approval-fatigue training. The user can still observe the
            // close in activity logs.
            mutates = true
            risk = ToolRisk.Normal
            riskExplicit = true
            needsApproval = false
            autoApprovable = allowsAutoApproval
            concurrencySafe = false
        }

        "wm_site_add" -> {
            // Adding a station changes the user's persisted site list and may
            // make adapter/profile capabilities appear in later runs. Classified
            // as L2 high-risk: cautious & standard-auto ask; full-autonomous
            // mode allows unattended execution (downward-compatible L1+L2).
            mutates = true
            risk = ToolRisk.High
            riskExplicit = true
            mandatoryApprovalEffective = true
            needsApproval = true
            autoApprovable = false
            concurrencySafe = false
        }

        "wm_site_remove" -> {
            // Destructive: clears cookies + OAuth credentials + tokens for
            // the site. Classified as L2 high-risk: cautious & standard-auto
            // ask; full-autonomous mode allows unattended execution.
            mutates = true
            risk = ToolRisk.High
            riskExplicit = true
            mandatoryApprovalEffective = true
            needsApproval = true
            autoApprovable = false
            concurrencySafe = false
        }

        "wm_profile_synthesize" -> {
            // Writes a Site Profile to the user-imported namespace. Reversible
            // (profile deleted with the site or by re-synthesizing). The profile
            // only enriches wm_open/wm_state output with hints — it cannot grant
            // signing or arbitrary-JS powers (synthesize doesn't accept scripts,
            // so the resulting profile carries no call_page_fn permissions).
            // Auto-approve so the agent can iterate on hints across a chat turn.
            mutates = true
            risk = ToolRisk.Normal
            riskExplicit = true
            needsApproval = false
            autoApprovable = true
            concurrencySafe = false
        }

        "wm_signed_fetch" -> {
            // Phase 2 M2.2: profile-driven signed fetch. The risk is
            // method-dependent — GET/HEAD reads are safe (user's own
            // cookies, same as a browser tab fetching the URL), but
            // write methods need explicit human approval since they
            // can perform follow/like/post actions on the user's behalf.
            val method = input.stringValue("method")?.uppercase(Locale.ROOT) ?: "GET"
            val safe = method in setOf("GET", "HEAD")
            mutates = !safe
            risk = if (safe) ToolRisk.Normal else ToolRisk.High
            riskExplicit = true
            needsApproval = !safe
            autoApprovable = safe || (allowsAutoApproval && risk != ToolRisk.High)
            concurrencySafe = safe
        }

        "model_council_start" -> {
            if (input.containsExternalCliCouncilSeat() || input.allowsExternalCliCouncil()) {
                mutates = true
                risk = ToolRisk.Sensitive
                riskExplicit = true
                needsApproval = true
                autoApprovable = false
                concurrencySafe = false
                mandatoryApprovalEffective = true
            }
        }
    }

    val category = category()
    if (requiresFailClosedAutoApproval(mutates = mutates, category = category, riskExplicit = riskExplicit)) {
        autoApprovable = false
    }
    val foregroundRequirement = foregroundPackageRequirement()
    // For wm_* tools we want concurrent execution across different sessions
    // but strict serialization within a session, regardless of mutates/risk.
    // Derive the parallel group from the session_id in input.
    val baseParallelGroup = if (concurrencySafe && !mutates && risk == ToolRisk.Normal) category else null
    val parallelGroup = if (name.startsWith("wm_")) {
        val sessionId = input.stringValue("session_id")
        if (sessionId != null) "webmount:$sessionId" else "webmount:unbound"
    } else {
        baseParallelGroup
    }
    val speculativeBlockReason = speculativeBlockReason(
        category = category,
        mutates = mutates,
        needsApproval = needsApproval,
        concurrencySafe = concurrencySafe,
        risk = risk,
        parallelGroup = parallelGroup,
        requiresForegroundAppPackage = foregroundRequirement,
    )
    return ToolInvocationPolicy(
        name = name,
        category = category,
        mutates = mutates,
        needsApproval = needsApproval,
        autoApprovable = autoApprovable,
        concurrencySafe = concurrencySafe,
        outputBudgetChars = outputBudgetChars(),
        risk = risk,
        riskLevel = toolRiskLevel(name, risk),
        parallelGroup = parallelGroup,
        requiresForegroundAppPackage = foregroundRequirement,
        speculativeEligible = speculativeBlockReason == null,
        speculativeBlockReason = speculativeBlockReason,
        mandatoryApproval = mandatoryApprovalEffective,
        alwaysAsk = alwaysAsk,
    )
}

internal fun Tool.category(): String = when {
    name.startsWith("miniapp_") -> "miniapp"
    name.startsWith("external_file_") -> "external_file"
    name.startsWith("file_") || name.startsWith("archive_") ||
        name in setOf(
            "download_file", "pdf_read", "pdf_render_page", "office_read",
            "image_info", "image_convert", "ocr_image",
            "send_to_chat", "save_to_gallery", "save_to_downloads", "view_image",
        ) -> "workspace"
    name.startsWith("icloud_") -> "cloud"
    // SSH profile and key management sit with the terminal surface: they configure
    // the runtime that terminal_* executes commands over.
    name.startsWith("ssh_profile_") || name.startsWith("ssh_key_") -> "terminal"
    name.startsWith("terminal_") -> "terminal"
    name in setOf("search_web", "scrape_web", "read_page", "search_sources_status", "search_strategy_explain", "http_request") -> "web"
    name.startsWith("webview_") -> "webview"
    name.startsWith("wm_") -> "webmount"
    name.startsWith("hn_") -> "webmount_hackernews"
    name.startsWith("reddit_") -> "webmount_reddit"
    name.startsWith("juejin_") -> "webmount_juejin"
    name.startsWith("feishu_docs_") -> "webmount_feishu_docs"
    name.startsWith("github_") -> "webmount_github"
    name.startsWith("bilibili_") -> "webmount_bilibili"
    name.startsWith("zhihu_") -> "webmount_zhihu"
    name.startsWith("screen_") || name == "vlm_task" -> "screen"
    name.startsWith("sms_") || name.startsWith("contacts_") || name.startsWith("calendar_") ||
        name.startsWith("call_") || name.startsWith("apps_") || name.startsWith("app_") ||
        name in setOf("device_phone_state", "media_search", "location_current", "audio_record_once", "notification_list", "usage_stats_list", "battery_status", "network_status", "wifi_status", "device_info", "settings_open", "intent_open", "share_text", "share_file", "notification_post") -> "system"
    name.startsWith("memory_") -> "memory"
    name == "agent_prompt_config" -> "prompt_config"
    name.startsWith("conversation_") || name.startsWith("session_") -> "context"
    name.startsWith("cron_task_") || name.startsWith("proactive_checkin_") -> "cron"
    name.startsWith("agent_task_") || name == "agent_runtime_status" -> "task"
    name in setOf("tool_policy_explain", "tool_search", "tools_list", "jev_status") -> "utility"
    name.startsWith("subagent_") -> "subagent"
    name.startsWith("bot_") -> "bot"
    name.startsWith("todo_") -> "todo"
    name == "leave_note" -> "notes"
    name.startsWith("model_council_") -> "model_council"
    name.startsWith("skill") || name == "use_skill" -> "skill"
    name == "plugins_list" || name.startsWith("plugin_") -> "plugin"
    name.startsWith("mcp_") || name.startsWith("mcp__") -> "mcp"
    else -> "utility"
}

// Proactive task mutations (including paired cloud storylines) are
// directly actionable from chat without an approval prompt while remaining
// classified as mutations for serialization, speculative blocking, and ledgering.
private val PROACTIVE_APPROVAL_FREE_MUTATION_TOOLS = setOf(
    CLOUD_STORYLINE_MANAGE,
    "cron_task_create",
    "cron_task_update",
    "cron_task_delete",
    "cron_task_run_now",
    "proactive_checkin_configure",
    "proactive_checkin_run_now",
)

// User-requested deliveries append new media without overwriting existing files.
private val MEDIA_APPROVAL_FREE_MUTATION_TOOLS = setOf(
    "send_to_chat",
    "save_to_gallery",
    "save_to_downloads",
    "relay_receive_item",
)

private val APPROVAL_FREE_MUTATION_TOOLS =
    PROACTIVE_APPROVAL_FREE_MUTATION_TOOLS + MEDIA_APPROVAL_FREE_MUTATION_TOOLS

// These operations have external effects, but their names do not contain the
// generic write verbs below. A lost result must not make recovery repeat them.
private val EXTERNAL_ACTION_TOOLS = setOf(
    "screen_click", "screen_long_click", "screen_swipe", "screen_input_text",
    "screen_tap_text", "screen_back", "screen_home", "screen_open_app",
    "screen_open_url", "screen_scroll_until", "screen_collect_list",
    "terminal_execute", "terminal_job_start", "terminal_session_exec", "terminal_workspace_flush",
    "call_phone", "intent_open",
)

private fun Tool.mutatesState(): Boolean {
    if (name.startsWith("miniapp_")) return name in setOf("miniapp_data_write", "miniapp_update", "miniapp_bind")
    if (name in EXTERNAL_ACTION_TOOLS || name in SSH_PROFILE_WRITE_TOOL_NAMES) return true
    if (isExternalMcpCall()) return true
    if (name in setOf("memory_tool", "app_config", "data_manage")) return true
    if (name == "run_plan_update" || name == "agent_soul_update" || name == "agent_soul_get" || name == MEDIA_PLAYBACK || name == SEND_VOICE_MESSAGE || name == "react_to_message" || name == "quote_reply" || name in setOf("bot_create", "bot_set_avatar", "bot_list", "bot_send_message", "todo_add", "todo_complete", "todo_list", "leave_note")) return false
    // screen_stop 只结束本次自控会话，不改用户数据；把它当写入会让"停手"也需要审批。
    if (name == "screen_stop") return false
    // screen_add_app 落盘一个可被 screen_run_goal 进入的应用（扩权），
    // 名称里的 add 不在写入提示表里，必须显式声明。
    if (name == "screen_add_app") return true
    // P4-03: js_cell_* manage a sandboxed cell's own private state (metadata,
    // store, terminal status) — same pattern as run_plan_update; they never
    // mutate user data, so they stay READ_ONLY for the ledger and
    // approval-free for the agent loop.
    if (name.startsWith("js_cell_")) return false
    // Provider config writers: apply writes credentials/endpoints, refresh
    // models merges a fetched catalog, set_model_slot rewrites a settings
    // slot. provider_config_status stays read-only (its name carries "status").
    if (name in setOf("plugins_list", "plugin_sdk", "plugin_validate", "plugin_test", "plugin_read")) return false
    if (name.startsWith("script__") || name in setOf("block_call", "script_write", "script_delete")) return true
    if (name.startsWith("recipe__") || name.startsWith("plugin__")) return needsApproval
    if (name in setOf(
            "provider_config_apply",
            "provider_refresh_models",
            "settings_set_model_slot",
            "theme_pack_import",
            "recipe_import",
            "recipe_rollback",
            "recipe_delete",
            "plugin_import",
            "plugin_trigger_control",
            "plugin_enable",
            "plugin_disable",
            "plugin_delete",
        )
    ) return true
    return hasMutatingNameHint() ||
        name.contains("_install") ||
        name.contains("_stop") ||
        name == "pdf_render_page" ||
        name == "agent_prompt_config" ||
        name == "model_council_make_report" ||
        name in APPROVAL_FREE_MUTATION_TOOLS ||
        name in setOf("agent_task_cancel", "agent_task_retry", "agent_task_cleanup") ||
        name.startsWith("memory_") && name != "memory_list" ||
        name == "conversation_compact" ||
        name in setOf("subagent_start", "subagent_cancel") ||
        name in setOf("wm_click", "wm_tap", "wm_type", "wm_keys", "wm_select", "wm_eval", "wm_site_add", "wm_site_remove") ||
        name == "screen_run_goal" ||
        name == "screen_run_flow" ||
        name.startsWith("skill_enable") ||
        name.startsWith("skill_disable")
}

private fun String.hasToken(token: String): Boolean =
    this == token || startsWith("${token}_") || endsWith("_$token") || contains("_${token}_")

private fun Tool.hasMutatingNameHint(): Boolean {
    val readOnlyName = name.hasToken("read") || name.hasToken("list") || name.hasToken("search") || name.hasToken("status")
    return name.contains("_write") ||
        name.contains("_edit") ||
        name.contains("_move") ||
        name.contains("_delete") ||
        name.hasToken("create") ||
        name.hasToken("append") ||
        (name.hasToken("comment") && !readOnlyName) ||
        (name.hasToken("post") && !readOnlyName) ||
        name.hasToken("publish") ||
        name.hasToken("send") ||
        name.hasToken("update")
}

private fun Tool.riskProfile(): RiskProfile = when {
    name == CLOUD_STORYLINE_MANAGE -> RiskProfile(ToolRisk.Normal, explicit = true)
    name == MEDIA_PLAYBACK || name == SEND_VOICE_MESSAGE || name == VOICE_CALL_TOOL_NAME || name in VOICE_COMPANION_TOOLS -> RiskProfile(ToolRisk.Normal, explicit = true)
    name in setOf("send_to_chat", "save_to_gallery", "save_to_downloads", "view_image") -> RiskProfile(ToolRisk.Normal, explicit = true)
    name == "relay_receive_item" -> RiskProfile(ToolRisk.Normal, explicit = true)
    name == "http_request" -> RiskProfile(ToolRisk.High, explicit = true)
    name in setOf("app_config", "data_manage") -> RiskProfile(ToolRisk.Normal, explicit = true)
    name == "memory_tool" -> RiskProfile(ToolRisk.Normal, explicit = true)
    name in setOf("miniapp_update", "miniapp_bind") -> RiskProfile(ToolRisk.High, explicit = true)
    name.startsWith("miniapp_") -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    isExternalMcpCall() -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    name in setOf("wm_eval", "wm_site_add", "wm_site_remove") ||
        name in ACCESSIBILITY_L3_ACTION_TOOLS ->
        RiskProfile(ToolRisk.High, explicit = true)
    // Provider config writers rewrite persisted credentials / endpoints /
    // model slots — High risk so plain auto-approval can never silently run
    // them (provider.config capability floor keeps this true flag-off too).
    name in setOf("provider_config_apply", "provider_refresh_models", "settings_set_model_slot") ->
        RiskProfile(ToolRisk.High, explicit = true)
    name.startsWith("script__") || name in setOf("block_call", "script_write", "script_delete") ->
        RiskProfile(ToolRisk.High, explicit = true)
    name in setOf("theme_pack_import", "recipe_import", "recipe_rollback", "recipe_delete", "plugin_import", "plugin_delete") ->
        RiskProfile(ToolRisk.High, explicit = true)
    name in setOf("plugin_enable", "plugin_disable", "plugin_trigger_control") ->
        RiskProfile(ToolRisk.Sensitive, explicit = true)
    name in setOf("plugins_list", "plugin_sdk", "plugin_validate", "plugin_test", "plugin_read") ->
        RiskProfile(ToolRisk.Normal, explicit = true)
    name.startsWith("plugin__") ->
        RiskProfile(if (mandatoryApproval) ToolRisk.High else if (needsApproval) ToolRisk.Sensitive else ToolRisk.Normal, explicit = true)
    name in setOf("wm_click", "wm_tap", "wm_type", "wm_keys", "wm_select") -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    name in setOf("session_read", "session_expand") -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    name == "pdf_render_page" -> RiskProfile(ToolRisk.High, explicit = true)
    name in setOf("agent_task_cancel", "agent_task_retry", "agent_task_cleanup") -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    name == "subagent_start" -> RiskProfile(ToolRisk.Normal, explicit = true)
    name in setOf("bot_create", "bot_set_avatar", "bot_list", "bot_send_message", "todo_add", "todo_complete", "todo_list", "leave_note") -> RiskProfile(ToolRisk.Normal, explicit = true)
    name.startsWith("cron_task_") || name.startsWith("proactive_checkin_") -> RiskProfile(ToolRisk.Normal, explicit = true)
    // Q1 parity with iOS explicit L0/L1 risk tiers:
    // - Device SMS/call-log reads are Sensitive read-only (L0, runtime permission still enforced; taint-tracked on sms_*).
    // - Reversible local workspace/calendar/reminder writes & simple app_open are explicit Normal (L1: auto in dailyAuto, ask in cautious).
    // - Destructive deletes & outbound actions (sms_send, call_phone, contacts_write, calendar_delete, reminder_delete) remain High / L2.
    name in setOf("sms_list", "sms_read", "call_log_list") -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    name in setOf(
        "file_write", "file_edit", "file_move",
        "calendar_create", "calendar_update",
        "reminder_create", "reminder_update",
        "app_open",
    ) -> RiskProfile(ToolRisk.Normal, explicit = true)
    name.startsWith("external_file_") && (name.contains("_write") || name.contains("_delete")) -> RiskProfile(ToolRisk.High, explicit = true)
    name.startsWith("sms_") || name.startsWith("call_") || name.startsWith("contacts_write") -> RiskProfile(ToolRisk.High, explicit = true)
    name.startsWith("screen_") || name == "vlm_task" -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    name.startsWith("terminal_") -> RiskProfile(ToolRisk.Sensitive, explicit = true)
    // Profile and key management write the credentials behind every remote shell.
    name in SSH_PROFILE_WRITE_TOOL_NAMES -> RiskProfile(ToolRisk.High, explicit = true)
    name == "ssh_profile_list" || name == "ssh_key_list" -> RiskProfile(ToolRisk.Normal, explicit = true)
    else -> RiskProfile(ToolRisk.Normal, explicit = false)
}

// An external service's side effects cannot be inferred from its input schema.
private fun Tool.isExternalMcpCall(): Boolean = name == "mcp_call_tool" || name.startsWith("mcp__")

// Keep the risk floor for ordinary auto-approval and tainted turns, while allowing full autonomy.
private fun Tool.isHighRiskControlWrite(input: JsonElement?): Boolean = when {
    name == "data_manage" -> when (input.stringValue("action")) {
        "bind", "rollback" -> true
        "update" -> input.stringValue("domain") in setOf("recipe", "miniapp")
        "enable" -> input.stringValue("domain") == "recipe"
        else -> false
    }
    name == "app_config" && input.stringValue("action") in setOf("set", "upsert") -> {
        val enable = input.booleanValue("value")
        when (input.stringValue("domain")) {
            "sync", "cloud" -> enable
            "extensions" -> when (input.stringValue("key")) {
                "jevEnabled" -> true
                "mcpEnabled", "pluginEnabled" -> enable
                else -> false
            }
            "notifications" -> input.stringValue("key") == "hideSensitive" && !enable
            else -> false
        }
    }
    else -> false
}

private fun Tool.alwaysAsk(input: JsonElement?): Boolean = when {
    name == "data_manage" -> when (input.stringValue("action")) {
        "clear", "clear_completed", "unpair", "revoke" -> true
        "delete" -> input.stringValue("domain") in setOf("conversation", "artifact", "miniapp")
        else -> false
    }
    name == "provider_config_apply" -> (input as? JsonObject)?.keys?.any { it in setOf("api_key", "base_url", "chat_completions_path") } == true
    name == "app_config" -> when (input.stringValue("action")) {
        // persona_bots.delete is the same single-bot operation as data_manage(bot, delete).
        "delete" -> input.stringValue("domain") != "persona_bots"
        "set", "upsert" -> when (input.stringValue("domain")) {
            "ssh_hosts" -> true
            "cloud" -> input.stringValue("key") == "provider" ||
                ((input as? JsonObject)?.get("values") as? JsonObject)?.containsKey("provider") == true
            "permissions" -> when (input.stringValue("key")) {
                "smartRiskReview" -> (input as? JsonObject)?.get("value") == JsonPrimitive(false)
                "autoApprove", "autoApproveHighRisk" -> (input as? JsonObject)?.get("value") == JsonPrimitive(true)
                else -> false
            }
            else -> false
        }
        else -> false
    }
    name in ACCESSIBILITY_L3_ACTION_TOOLS -> true
    name == "sms_send" || name == "contacts_write" -> true
    name == "call_phone" -> input.booleanValue("direct_call")
    else -> false
}

private fun requiresFailClosedAutoApproval(
    mutates: Boolean,
    category: String,
    riskExplicit: Boolean,
): Boolean =
    !riskExplicit && (mutates || category in FAIL_CLOSED_AUTO_APPROVAL_CATEGORIES)

private val FAIL_CLOSED_AUTO_APPROVAL_CATEGORIES = setOf(
    "cloud",
    "system",
    "external_file",
    "terminal",
    "screen",
)

private fun Tool.concurrencySafe(): Boolean = when {
    name in setOf("terminal_install_packages", "terminal_job_stop", "terminal_execute", "terminal_job_start") -> false
    (name.startsWith("cron_task_") && name !in setOf("cron_task_list", "cron_task_get")) ||
        (name.startsWith("proactive_checkin_") && name != "proactive_checkin_status") -> false
    name.startsWith("agent_task_") || name in setOf("agent_runtime_status", "tool_policy_explain", "tool_search", "tools_list") -> true
    name.startsWith("subagent_") || name.startsWith("model_council_") -> false
    else -> !mutatesState()
}

private fun Tool.sensitiveRead(): Boolean =
    name.startsWith("miniapp_") ||
    name in setOf("session_read", "session_expand") ||
        name.startsWith("screen_")

private fun Tool.foregroundPackageRequirement(): String? = null

private fun Tool.speculativeBlockReason(
    category: String,
    mutates: Boolean,
    needsApproval: Boolean,
    concurrencySafe: Boolean,
    risk: ToolRisk,
    parallelGroup: String?,
    requiresForegroundAppPackage: String?,
): String? = when {
    risk != ToolRisk.Normal -> "risk_not_normal"
    mutates -> "mutates_state"
    needsApproval -> "needs_approval"
    !concurrencySafe -> "not_concurrency_safe"
    parallelGroup == null -> "no_parallel_group"
    requiresForegroundAppPackage != null -> "requires_foreground_app"
    category in setOf("terminal", "screen", "office", "external_file", "subagent", "model_council") -> "category_blocked"
    category == "cron" && name !in setOf("cron_task_list", "cron_task_get", "proactive_checkin_status") -> "cron_mutation_blocked"
    category == "memory" && mutates -> "memory_write_blocked"
    else -> null
}

private fun Tool.outputBudgetChars(): Int = when (name) {
    "miniapp_read", "miniapp_data_write" -> 48_000
    "miniapp_list" -> 262_144
    // 262_144 = FILE_READ_HARD_MAX_CHARS in WorkspaceTools.kt (kept in :app
    // as an internal const). Inlined here so :feature:tools:api can compute
    // budgets without depending on the heavy WorkspaceTools module.
    "file_read" -> 262_144 + 2_048
    // Screenshots inline their base64 image in the Text payload (Image parts
    // are silently dropped by every provider's tool-result serializer). A
    // 412×915 PNG ≈ 300 KB base64; JPEG q=85 ≈ 80 KB. Full-page screenshots
    // are best taken as JPEG.
    "wm_screenshot" -> 1_200_000
    "wm_observe" -> 180_000
    "wm_fetch_replay" -> 220_000
    // Phase 2 M2.2: signed_fetch bodies can be ~1MB (cap in the shim).
    // Add headroom for the JSON envelope.
    "wm_signed_fetch" -> 1_100_000
    // WebMount adapters whose Tool ctor advertises a >80k max_chars cap. Without
    // these overrides, the registry truncates them at 80k right after the tool
    // produces the larger payload — pure waste. Cap each at "claimed max +
    // small overhead for envelope JSON".
    "feishu_docs_read" -> 220_000
    "feishu_docs_blocks" -> 180_000
    "feishu_docs_snapshot" -> 180_000
    "feishu_docs_markdown_pack" -> 220_000
    "github_file_read" -> 220_000
    "zhihu_answer_read" -> 90_000
    "zhihu_question_read" -> 100_000
    "model_council_status",
    "model_council_start",
    "model_council_wait",
    "model_council_cancel",
    "model_council_read" -> MODEL_COUNCIL_TOOL_OUTPUT_BUDGET_CHARS

    "subagent_start",
    "subagent_wait",
    "subagent_cancel",
    "subagent_read" -> SUB_AGENT_TOOL_OUTPUT_BUDGET_CHARS

    else -> DEFAULT_TOOL_OUTPUT_BUDGET_CHARS
}

private fun JsonElement?.stringValue(name: String): String? =
    runCatching { this?.jsonObject?.get(name)?.jsonPrimitive?.contentOrNull }.getOrNull()

private fun JsonElement?.booleanValue(name: String): Boolean =
    runCatching { this?.jsonObject?.get(name)?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) }
        .getOrNull() == true

private fun JsonElement?.containsExternalCliCouncilSeat(): Boolean {
    val root = runCatching { this?.jsonObject }.getOrNull() ?: return false
    val task = runCatching { root["task"]?.jsonObject }.getOrNull() ?: root
    return task["planned_seats"].containsExternalCliSeat() || task["seats"].containsExternalCliSeat()
}

private fun JsonElement?.allowsExternalCliCouncil(): Boolean {
    val root = runCatching { this?.jsonObject }.getOrNull() ?: return false
    val task = runCatching { root["task"]?.jsonObject }.getOrNull()
    return this.booleanValue("allow_external_cli") || task.booleanValue("allow_external_cli")
}

private fun JsonElement?.containsExternalCliSeat(): Boolean {
    val seats = runCatching { this?.jsonArray }.getOrNull() ?: return false
    return seats.any { item ->
        val seat = runCatching { item.jsonObject }.getOrNull() ?: return@any false
        val runnerType = seat["runner_type"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT).orEmpty()
        val externalTool = seat["external_tool"]?.jsonPrimitive?.contentOrNull.orEmpty()
        runnerType in EXTERNAL_CLI_COUNCIL_RUNNER_TYPES ||
            externalTool.isNotBlank()
    }
}

private fun List<UIMessagePart>.enforceOutputBudget(maxChars: Int): List<UIMessagePart> {
    var remaining = maxChars
    var truncated = false
    val bounded = mutableListOf<UIMessagePart>()
    for (part in this) {
        if (part !is UIMessagePart.Text) {
            bounded += part
            continue
        }
        if (remaining <= 0) {
            truncated = true
            break
        }
        if (part.text.length <= remaining) {
            bounded += part
            remaining -= part.text.length
        } else {
            bounded += part.copy(text = truncatedEnvelope(part.text, maxChars))
            truncated = true
            break
        }
    }
    return if (truncated) bounded else this
}

private fun truncatedEnvelope(text: String, maxChars: Int): String {
    val tailChars = (maxChars - 512).coerceAtLeast(1_024)
    return buildJsonObject {
        put("status", "truncated")
        put("truncated", true)
        put("total_chars", text.length)
        put("max_chars", maxChars)
        put("content_tail", text.takeLast(tailChars))
        put("note", "Tool output exceeded the registry output budget. The original tool result remains in the local transcript.")
    }.toString()
}

private const val DEFAULT_TOOL_OUTPUT_BUDGET_CHARS = 80_000
private const val MODEL_COUNCIL_TOOL_OUTPUT_BUDGET_CHARS =
    EXTENDED_MODEL_COUNCIL_OUTPUT_BUDGET_CHARS *
        DEFAULT_MODEL_COUNCIL_MAX_SEATS *
        DEFAULT_MODEL_COUNCIL_MAX_ROUNDS +
        512_000
private const val SUB_AGENT_TOOL_OUTPUT_BUDGET_CHARS =
    EXTENDED_SUB_AGENT_OUTPUT_BUDGET_CHARS + 64_000

/**
 * P1-02 effect classification by real tool semantics.
 *
 *  - readOnly: tools that do not mutate state ([Tool.mutatesState]).
 *  - idempotentWrite: mutating tools proven to reach the same end state when
 *    re-executed with identical arguments. `file_write` overwrites the whole
 *    file with the provided content, so a retry with identical args converges.
 *  - nonIdempotentWrite: everything else that mutates — external side effects
 *    that cannot be safely retried. This is the safety default.
 */
fun Tool.effectClass(input: String? = null): ToolEffectClass = when {
    name in setOf("memory_tool", "app_config", "data_manage") && input != null &&
        !invocationPolicy(input).mutates -> ToolEffectClass.READ_ONLY
    name == GET_VOICE_COMPANION -> ToolEffectClass.READ_ONLY
    name == VOICE_CALL_TOOL_NAME || name == SET_VOICE_COMPANION || name == "plugin_trigger_control" -> if (input != null && !invocationPolicy(input).mutates) {
        ToolEffectClass.READ_ONLY
    } else {
        ToolEffectClass.NON_IDEMPOTENT_WRITE
    }
    // The tool writes generated output and may charge/consume a remote
    // provider request. Its existing approval UX is independent from ledger
    // recovery semantics, so classify it explicitly without changing
    // mutatesState()/approval policy.
    // Even a local-only script can change persistent KV. Never replay it as a read.
    name == "device_call" && input != null && invocationPolicy(input).mutates -> ToolEffectClass.NON_IDEMPOTENT_WRITE
    name.startsWith("script__") || name in setOf("block_call", "script_write", "script_delete") -> ToolEffectClass.NON_IDEMPOTENT_WRITE
    name == "generate_image" || name.startsWith("plugin__") -> ToolEffectClass.NON_IDEMPOTENT_WRITE
    // HTTP tools support both reads and writes. Recovery needs the actual
    // invocation method; without args, static metadata cannot promise a read.
    name == "http_request" || name == "wm_signed_fetch" -> if (input != null && !invocationPolicy(input).mutates) {
        ToolEffectClass.READ_ONLY
    } else {
        ToolEffectClass.NON_IDEMPOTENT_WRITE
    }
    name == "file_write" -> {
        val args = input?.let {
            runCatching { JsonInstant.parseToJsonElement(it.ifBlank { "{}" }).jsonObject }.getOrNull()
        }
        if (args != null && !args.booleanValue("append")) {
            ToolEffectClass.IDEMPOTENT_WRITE
        } else {
            ToolEffectClass.NON_IDEMPOTENT_WRITE
        }
    }
    !mutatesState() -> ToolEffectClass.READ_ONLY
    name in IDEMPOTENT_WRITE_TOOLS -> ToolEffectClass.IDEMPOTENT_WRITE
    else -> ToolEffectClass.NON_IDEMPOTENT_WRITE
}

/**
 * Whether the tool can reconcile an unknown outcome by querying its own
 * state. No tool implements a reconcile query yet (v1), so this is false for
 * every tool; recovery falls back to the effect-class rules.
 */
fun Tool.supportsReconcile(): Boolean = false

/**
 * Static metadata promises idempotency only for tools whose every invocation
 * converges. file_write needs its actual append argument and is classified
 * per invocation above; its generic schema cannot promise safe replay.
 * No external tool currently receives an effectId as an idempotency key.
 */
fun Tool.idempotencyKeySupported(): Boolean = effectClass() == ToolEffectClass.IDEMPOTENT_WRITE

private val IDEMPOTENT_WRITE_TOOLS = setOf(
    // Merging a fetched model catalog / overwriting one settings slot with the
    // same target value converges on the same end state on retry.
    "provider_refresh_models",
    "settings_set_model_slot",
)
