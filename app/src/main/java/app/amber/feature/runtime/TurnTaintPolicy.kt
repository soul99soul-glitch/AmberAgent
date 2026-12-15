package app.amber.feature.runtime

import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.Capability
import app.amber.feature.tools.ToolInvocationPolicy
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.capability
import java.util.Locale

/**
 * Deterministic per-turn anti-exfiltration taint policy (Q2).
 *
 * If the current turn has ingested untrusted external content (web scrapes, external messages,
 * inbox/mail/notifications, external MCP tool outputs, or sandboxed `<untrusted_input>`),
 * any unapproved outbound or high-risk write sink MUST require explicit human approval,
 * overriding `dailyAuto`, `FULL_AUTONOMOUS`, in-run trust, and `CapabilityPolicy.AUTO`.
 */
object TurnTaintPolicy {

    const val SOURCE_TAINT_OUTBOUND_GATE = "taint_outbound_gate"
    const val REASON_TAINT_OUTBOUND_GATE =
        "本轮已读取不可信外部内容，为防止提示注入外泄，此外发或高危写入操作需要你手动确认。"

    private val UNTRUSTED_INGESTION_TOOLS = setOf(
        "scrape_web",
        "search_web",
        "http_request",
        "webview_open",
        "webview_search_open",
        "webview_read",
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

    private val UNTRUSTED_INGESTION_PREFIXES = listOf(
        "wm_",
        "mcp__",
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
        "http_request",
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
        "external_file_write",
        "external_file_delete",
        "icloud_write",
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
        if (UNTRUSTED_INGESTION_PREFIXES.any(normalized::startsWith)) return true
        return UNTRUSTED_INGESTION_KEYWORDS.any(normalized::contains)
    }

    /**
     * Scans only the active turn (from the last [MessageRole.USER] message onward) to decide
     * whether untrusted external content has entered the model's context in this turn.
     */
    fun isTurnTainted(messages: List<UIMessage>): Boolean {
        if (messages.isEmpty()) return false
        val turnStartIndex = messages.indexOfLast { it.role == MessageRole.USER }.coerceAtLeast(0)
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
        if (normalized in OUTBOUND_EXFIL_TOOLS) return true
        if (normalized.startsWith("mcp__")) return true
        if (policy.risk == ToolRisk.High) return true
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
}
