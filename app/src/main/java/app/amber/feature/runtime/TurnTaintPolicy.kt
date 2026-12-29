package app.amber.feature.runtime

import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.Capability
import app.amber.feature.tools.ToolInvocationPolicy
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.capability
import app.amber.feature.tools.isPrivateNetworkAddress
import app.amber.feature.tools.isPrivateNetworkTarget
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Deterministic per-turn anti-exfiltration taint policy (Q2).
 *
 * If the current turn has ingested untrusted external content (web scrapes, external messages,
 * inbox/mail/notifications, external MCP tool outputs, or sandboxed `<untrusted_input>`),
 * outbound and high-risk sinks require confirmation except in normal fully autonomous
 * turns with Smart Risk Review off. Keep tracking taint for speculation and nested calls.
 */
object TurnTaintPolicy {

    const val SOURCE_TAINT_OUTBOUND_GATE = "taint_outbound_gate"
    const val REASON_TAINT_OUTBOUND_GATE =
        "本轮已读取不可信外部内容，为防止提示注入外泄，此外发或高危写入操作需要你手动确认。"

    private val UNTRUSTED_INGESTION_TOOLS = setOf(
        "read_page",
        "watch_video",
        "scrape_web",
        "search_web",
        "http_request",
        "webview_open",
        "webview_search_open",
        "webview_read",
        "webview_wait_for_load",
        "webview_find_text",
        "webview_links",
        "webview_open_link",
        "sms_list",
        "sms_read",
        "notification_list",
        "relay_list_inbox",
        "relay_receive_item",
        "mcp_call_tool",
    )

    private val WEB_ADAPTER_PREFIXES = listOf(
        "bilibili_",
        "feishu_docs_",
        "github_",
        "hn_",
        "juejin_",
        "reddit_",
        "zhihu_",
    )

    private val UNTRUSTED_INGESTION_KEYWORDS = listOf(
        "mail",
        "email",
        "gmail",
        "inbox",
        "webhook",
        "rss",
        "feed",
    )

    private val OUTBOUND_EXFIL_TOOLS = setOf(
        "wm_run_goal",
        "wm_fetch_replay",
        "wm_signed_fetch",
        "download_file",
        "sms_send",
        "call_phone",
        "notification_post",
        "share_file",
        "share_text",
        "intent_open",
        "send_to_device",
        "device_send_file",
        "relay_send_to_device",
        "handoff_to_device",
        "delegate_to",
        "device_call",
        "mcp_call_tool",
        "wm_click",
        "wm_tap",
        "wm_type",
        "wm_keys",
        "wm_select",
        "wm_eval",
        "wm_site_add",
        "wm_site_remove",
        "terminal_execute",
        "terminal_job_start",
        "terminal_session_exec",
        "terminal_install_packages",
        "contacts_write",
        "calendar_create",
        "calendar_update",
        "calendar_delete",
        "file_write",
        "file_edit",
        "file_move",
        "reminder_delete",
        "external_file_write",
        "external_file_delete",
        "icloud_write",
    )

    private val WEB_URL_TOOLS = setOf("scrape_web", "read_page", "webview_open", "webview_open_link", "wm_open")

    private val SENSITIVE_HEADER_TOKENS = listOf(
        "auth",
        "token",
        "secret",
        "cookie",
        "apikey",
        "accesskey",
        "subscriptionkey",
        "password",
        "signature",
        "methodoverride",
        "httpmethod",
        "credential",
        "bearer",
        "session",
    )

    private val CREDENTIAL_QUERY_KEYS = setOf(
        "auth", "authorization", "key", "apikey", "accesskey", "token", "accesstoken", "refreshtoken",
        "authtoken", "idtoken", "password", "secret", "clientsecret", "session", "sessionid",
        "cookie", "signature", "sig", "xamzsignature", "xgoogsignature",
    )

    private val HIGH_RISK_WRITE_CAPABILITIES = setOf(
        Capability.SSH_CONFIG,
        Capability.PROVIDER_CONFIG,
        Capability.SOUL_UPDATE,
        Capability.MCP_IMPORT,
        Capability.SKILL_PROMOTE,
        Capability.RECIPE_IMPORT,
        Capability.WORKSPACE_DELETE,
        Capability.SCREEN_AUTOMATION,
        Capability.SMS_SEND,
        Capability.CALL_PHONE,
        Capability.CONTACTS_WRITE,
        Capability.MINIAPP_SEND,
    )

    private val OUTBOUND_VERB_TOKENS = setOf(
        "send",
        "post",
        "publish",
        "upload",
        "reply",
        "forward",
        "webhook",
    )

    /** Returns true if executing [toolName] ingests untrusted external content into the turn. */
    fun isUntrustedIngestionTool(toolName: String): Boolean {
        val normalized = toolName.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        if (normalized in UNTRUSTED_INGESTION_TOOLS) return true
        if (normalized.startsWith("wm_") || normalized.startsWith("mcp__")) return true
        if (WEB_ADAPTER_PREFIXES.any(normalized::startsWith)) return true
        return UNTRUSTED_INGESTION_KEYWORDS.any(normalized::contains)
    }

    fun requiresExplicitConfirmation(tool: UIMessagePart.Tool): Boolean =
        listOfNotNull(tool.metadata, tool.pendingRecipeApprovalStep()).any { metadata ->
            val trace = metadata["permission_trace"] as? JsonObject
            trace?.get("source") == JsonPrimitive("explicit_confirmation") ||
                (trace?.get("policy") as? JsonObject)?.get("always_ask") == JsonPrimitive(true)
        }

    fun requiresIndividualApproval(tool: UIMessagePart.Tool): Boolean {
        val trace = (tool.pendingRecipeApprovalStep()?.get("permission_trace")
            ?: tool.metadata?.get("permission_trace")) as? JsonObject
        return requiresExplicitConfirmation(tool) || trace?.get("source") == JsonPrimitive(SOURCE_TAINT_OUTBOUND_GATE)
    }

    /** On resume use the same run's first tool, even if a steer added another user message. */
    fun turnStartIndex(messages: List<UIMessage>, runId: String? = null): Int {
        val runKey = runId?.let { JsonPrimitive(it) }
        val firstRunTool = if (runKey == null) -1 else messages.indexOfFirst { message ->
            message.parts.any { it is UIMessagePart.Tool && it.metadata?.get("run_id") == runKey }
        }
        val beforeTools = if (firstRunTool < 0) messages else messages.subList(0, firstRunTool)
        return beforeTools.indexOfLast { it.role == MessageRole.USER }.coerceAtLeast(0)
    }

    fun isTurnTainted(messages: List<UIMessage>, turnStartIndex: Int = turnStartIndex(messages)): Boolean {
        for (i in turnStartIndex until messages.size) {
            val message = messages[i]
            for (part in message.parts) {
                when (part) {
                    is UIMessagePart.Text -> {
                        if (part.text.contains("<untrusted_input", ignoreCase = true)) {
                            return true
                        }
                    }
                    is UIMessagePart.Tool -> {
                        if (part.isExecuted && isUntrustedIngestionTool(part.toolName)) {
                            return true
                        }
                        if (part.output.any { out ->
                                out is UIMessagePart.Text && out.text.contains("<untrusted_input", ignoreCase = true)
                            }
                        ) {
                            return true
                        }
                    }
                    else -> Unit
                }
            }
        }
        return false
    }

    /**
     * Returns true if [toolDef]/[tool] is an outbound or high-risk write sink that must be gated
     * behind explicit human approval whenever the current turn is tainted.
     */
    fun isTaintGatedSink(
        toolDef: Tool,
        tool: UIMessagePart.Tool,
        policy: ToolInvocationPolicy,
    ): Boolean {
        val normalized = tool.toolName.trim().lowercase(Locale.ROOT)
        if (normalized == "http_request") {
            return isHttpRequestTaintSink(tool, policy)
        }
        if (normalized in OUTBOUND_EXFIL_TOOLS) return true
        if (normalized.startsWith("mcp__")) return true
        if (WEB_ADAPTER_PREFIXES.any(normalized::startsWith)) {
            return policy.mutates || policy.risk == ToolRisk.High
        }
        if (policy.risk == ToolRisk.High) return true
        if (normalized in WEB_URL_TOOLS) {
            val args = tool.inputAsJson() as? JsonObject
            val url = (args?.get("url") as? JsonPrimitive)?.contentOrNull
            // webview_open_link can also resolve an index locally at execution.
            if (!url.isNullOrBlank() && requiresWebUrlApproval(url)) return true
        }
        val cap = toolDef.capability()
        if (cap != null && cap in HIGH_RISK_WRITE_CAPABILITIES && (policy.mutates || policy.risk != ToolRisk.Normal)) {
            return true
        }
        if (policy.mutates) {
            val tokens = normalized.split('_')
            if (tokens.any { it in OUTBOUND_VERB_TOKENS }) return true
        }
        return false
    }

    private fun isHttpRequestTaintSink(
        tool: UIMessagePart.Tool,
        policy: ToolInvocationPolicy,
    ): Boolean {
        if (policy.mutates || policy.risk == ToolRisk.High) return true
        val args = tool.inputAsJson() as? JsonObject ?: return true
        val method = (args["method"] as? JsonPrimitive)?.contentOrNull
            ?.trim()
            ?.uppercase(Locale.ROOT)
            ?.ifEmpty { null }
            ?: "GET"
        if (method != "GET" && method != "HEAD") return true
        val body = args["body"]
        if (body != null && body !is JsonNull) {
            val emptyPrimitive = body is JsonPrimitive && body.contentOrNull.isNullOrBlank()
            if (!emptyPrimitive) return true
        }
        val headers = args["headers"]
        if (headers != null && headers !is JsonNull) {
            val headerObj = headers as? JsonObject ?: return true
            val hasSensitiveHeader = headerObj.entries.any { (key, value) ->
                if (value !is JsonPrimitive) return@any true
                val content = value.contentOrNull?.trim()
                if (content.isNullOrEmpty()) return@any false
                SENSITIVE_HEADER_TOKENS.any(normalizeKey(key)::contains) ||
                    content.startsWith("Bearer ", ignoreCase = true) ||
                    content.startsWith("Basic ", ignoreCase = true)
            }
            if (hasSensitiveHeader) return true
        }
        val url = (args["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (url.isEmpty()) return true
        val uri = runCatching { URI(url) }.getOrNull() ?: return true
        // The executor uses URI, so require an unambiguous authority there too.
        if (uri.host.isNullOrBlank() || !uri.userInfo.isNullOrEmpty()) return true
        return requiresWebUrlApproval(url)
    }

    private fun normalizeKey(key: String) = key.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

    internal fun requiresWebUrlApproval(url: String): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return true
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return true
        for (index in 0 until parsed.querySize) {
            if (normalizeKey(parsed.queryParameterName(index)) in CREDENTIAL_QUERY_KEYS &&
                !parsed.queryParameterValue(index).isNullOrBlank()
            ) return true
        }
        val host = parsed.host.trimEnd('.')
        // Only parse validated IPv6 literals here. Hostname DNS belongs to the executor.
        if (':' in host) {
            return runCatching { InetAddress.getByName(host).isPrivateNetworkAddress() }.getOrDefault(true)
        }
        if ('.' !in host || "https://$host".isPrivateNetworkTarget()) return true
        // Browsers can interpret abbreviated, octal or hex numbers as IPv4 addresses.
        val parts = host.split('.')
        return parts.all { it.all(Char::isDigit) || it.startsWith("0x") } &&
            (parts.size != 4 || parts.any { it.toIntOrNull()?.toString() != it })
    }
}
