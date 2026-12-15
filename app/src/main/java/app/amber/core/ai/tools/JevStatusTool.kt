package app.amber.core.ai.tools

import android.content.Context
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.agent.R
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.jev.JevApiMode
import app.amber.core.jev.JevDataScope
import app.amber.core.jev.JevDecisionCoordinator
import app.amber.core.jev.JevLimits
import app.amber.core.jev.JevPurpose
import app.amber.core.jev.jevDefaultModelFor
import app.amber.core.jev.jevEndpointFor
import app.amber.core.jev.sanitizeJevHeaderValue
import app.amber.core.settings.Settings

/**
 * Factory for the `jev_status` agent tool — exposes the Jev quick-judgment
 * service configuration and runtime state to the model, the same way
 * `permissions_status` exposes permission capability state.
 *
 * Read-only and metadata-level only: never returns the API key, judged state
 * payloads, or question contents. Registered unconditionally (even when Jev is
 * disabled) so the model can discover that the capability exists and report
 * "configured but off" instead of being blind to it.
 */
fun createJevStatusTool(
    settingsProvider: () -> Settings,
    coordinator: JevDecisionCoordinator,
    displayContext: Context,
): Tool = Tool(
    name = "jev_status",
    description = "Report AmberAgent's Jev quick-judgment service status: master switch, API mode " +
        "(typesafe/vercel/perplexity/liquid/gemini_decisions) and resolved endpoint, per-purpose off/shadow/active modes, " +
        "allowed data scopes, API key presence, daily budget, cooldown/auth-pause state, and recent " +
        "decision metrics. Use to answer 'what is jev', explain which internal pipelines it affects, " +
        "or diagnose why it is not acting. Read-only; never returns the API key or judged content.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {})
    },
    execute = {
        val jev = settingsProvider().jev
        val daily = coordinator.dailyUsage()
        val metrics = coordinator.metrics.summary()
        val status = coordinator.statusSnapshot()
        val payload = buildJsonObject {
            put(
                "about",
                "Jev is AmberAgent's quick-judgment service: it scores/selects " +
                    "among finite candidates for internal pipelines; filtering, budgets, execution " +
                    "and permissions stay in app code. It can call the TypeSafe systemone " +
                    "endpoint natively (api_mode=typesafe), the Vercel AI Gateway " +
                    "decision-model endpoint (api_mode=vercel, model via ai-model-id header), " +
                    "Google Gemini Decisions API (api_mode=gemini_decisions, x-goog-api-key header), or " +
                    "the Perplexity / Liquid decision endpoints, which share the native systemone " +
                    "request shape and differ only in endpoint and model id. " +
                    "shadow = evaluates and " +
                    "records metrics but does not change behavior (still sends data externally); " +
                    "active = applies results; any failure or timeout falls back to the original " +
                    "code path.",
            )
            put("enabled", jev.enabled)
            put("api_mode", jev.apiMode.name.lowercase())
            put("endpoint", jevEndpointFor(jev.apiMode, jev.baseUrl))
            val effectiveModel = sanitizeJevHeaderValue(jev.modelFor(jev.apiMode)).takeIf { it.isNotEmpty() }
                ?: jevDefaultModelFor(jev.apiMode)
            put("model", effectiveModel)
            put("api_key_configured", jev.activeApiKeyMask != null)
            jev.activeApiKeyMask?.let { put("api_key_mask", it) }
            put(
                "settings_path",
                displayContext.getString(R.string.setting_page_model_and_services) +
                    " → " + displayContext.getString(R.string.setting_page_jev),
            )
            put(
                "purposes",
                buildJsonObject {
                    JevPurpose.entries.forEach { purpose ->
                        put(
                            purpose.name,
                            buildJsonObject {
                                put("mode", jev.modeFor(purpose).name.lowercase())
                                put("description", purpose.description())
                            },
                        )
                    }
                },
            )
            put(
                "data_scopes_allowed",
                buildJsonArray { JevDataScope.entries.filter { it in jev.dataScopes }.forEach { add(it.name) } },
            )
            put(
                "data_scopes_supported",
                buildJsonArray { JevDataScope.entries.forEach { add(it.name) } },
            )
            put(
                "daily_usage",
                buildJsonObject {
                    put("requests", daily.requests)
                    put("body_bytes", daily.bodyBytes)
                    put("limit_requests", JevLimits.DAILY_MAX_REQUESTS)
                    put("limit_body_bytes", JevLimits.DAILY_MAX_BODY_BYTES)
                },
            )
            put(
                "runtime",
                buildJsonObject {
                    put("auth_paused", status.authPaused)
                    put("cooldown_remaining_ms", status.cooldownRemainingMs)
                    coordinator.metrics.lastErrorReason()?.let { put("last_error_reason", it) }
                },
            )
            put(
                "recent_metrics",
                buildJsonObject {
                    put("total", metrics.total)
                    put("applied", metrics.applied)
                    put("shadow", metrics.shadow)
                    put("cache_hits", metrics.cacheHits)
                    put("fallbacks", metrics.fallbacks)
                    put("failures", metrics.failures)
                    metrics.lastOutcome?.let { put("last_outcome", it) }
                },
            )
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/** What the purpose touches, so the model can explain Jev's reach accurately. */
private fun JevPurpose.description(): String = when (this) {
    JevPurpose.TOOL_DISCOVERY -> "Semantic rerank of tool_search candidates (sends tool metadata + task text)."
    JevPurpose.MEMORY_RECALL -> "Semantic rerank of recalled memories before prompt injection."
    JevPurpose.CONTEXT_SELECTION -> "Relevance screening of long tool outputs in the prepared context."
    JevPurpose.MODEL_ROUTING -> "Task-fit ranking of council model-pool seats."
    JevPurpose.WEB_AUTOMATION -> "Bounded action decisions inside the wm_run_goal web loop."
    JevPurpose.PHONE_VERIFICATION -> "Done-check inside the screen_run_goal loop (sends screen content + task text; never clicks)."
    JevPurpose.PHONE_ACTIONS -> "Bounded next-action decisions inside the screen_run_goal accessibility loop (sends screen content + task text)."
    JevPurpose.TOOL_RESULT_RETENTION -> "Background keep/clear decision for older tool results before compaction clears them (sends tool output samples + conversation outline)."
    JevPurpose.AUTO_APPROVAL_GATE -> "Tightens risky automatic approvals to manual approval (sends redacted tool arguments + task text)."
    JevPurpose.APPROVAL_TRIAGE -> "Independent safety intersection on pending tool calls; only maintains or tightens permission, never replaces user approval."
    JevPurpose.COMPLETION_CHECK -> "Continues once when a final reply claims completion after file changes without a check."
    JevPurpose.SUBAGENT_INTENT -> "Catalog-role intent alignment at subagent spawn; does not grant tools or skip allowlists."
    JevPurpose.SCRIPT_JUDGMENT -> "Classifies existing terminal/script tool output; does not invent or execute commands."
}
