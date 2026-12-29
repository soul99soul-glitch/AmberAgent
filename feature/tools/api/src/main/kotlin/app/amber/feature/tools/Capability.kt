package app.amber.feature.tools

import app.amber.ai.core.Tool

/**
 * P2-01 Capability model (docs/plans/2026-08-13-android-ios-capability-
 * parity-closure-plan.md §8 P2-01).
 *
 * A capability is the security domain a tool operates in. Tools are mapped to
 * capabilities in [capabilityForTool]; each capability declares a **risk
 * floor** — the minimum risk level its tools are evaluated at, so a low-level
 * global switch (plain "auto approve all tools") can never bypass a
 * high-risk capability (e.g. mcp.import). Per-capability policies
 * (disabled / ask / auto) are layered on top by the permission resolver.
 *
 * Domains below are the ones that actually exist in this repository — every
 * capability maps to real registered tools. `soul.update` currently maps the
 * agent prompt-config tool (the repo's persistent agent-config equivalent of
 * a SOUL file); P2-07 adds the SOUL.md-style update flow on top of it.
 */
enum class Capability(
    val id: String,
    /** Minimum risk level; tools of this capability are never treated lower. */
    val riskFloor: ToolRisk,
    /** Short user-facing group label (not localized, per repo convention). */
    val label: String,
) {
    FILESYSTEM_READ("filesystem.read", ToolRisk.Normal, "文件系统读取"),
    FILESYSTEM_WRITE("filesystem.write", ToolRisk.High, "文件系统写入"),
    WORKSPACE_DELETE("workspace.delete", ToolRisk.High, "Workspace 删除"),
    NETWORK_CONNECT("network.connect", ToolRisk.Sensitive, "网络连接"),
    MCP_IMPORT("mcp.import", ToolRisk.High, "MCP 导入"),
    MCP_TOOL("mcp.tool", ToolRisk.Sensitive, "MCP 工具调用"),
    SKILL_PROMOTE("skill.promote", ToolRisk.High, "Skill 晋级"),
    SOUL_UPDATE("soul.update", ToolRisk.High, "Agent 配置更新"),

    /**
     * P3-03: MiniApp "write and send" — a MiniApp can only trigger a real
     * send into a conversation when the user explicitly authorized it. The
     * risk floor is High so the plain (non-high-risk) auto-approve toggle
     * can never silently let a MiniApp send messages unattended.
     */
    MINIAPP_SEND("miniapp.send", ToolRisk.High, "MiniApp 写入并发送"),

    /**
     * P4-01: import / roll back / delete declarative recipes. High floor —
     * a recipe can orchestrate write primitives, so importing one must never
     * be auto-approved by the plain auto-approve toggle.
     */
    RECIPE_IMPORT("recipe.import", ToolRisk.High, "Recipe 导入"),

    /**
     * Provider 配置写入（apply / refresh_models / set_model_slot）。High floor —
     * 写凭据、端点、默认模型槽位属于高风险配置变更，普通 auto-approve 开关
     * 永远不能静默放行；只读的 provider_config_status 不映射到此 capability
     * （保持免审批）。
     */
    PROVIDER_CONFIG("provider.config", ToolRisk.High, "Provider 配置"),

    // ---- Device-permission families (P1-5) -------------------------------
    // Android runtime-permission domains, so the per-run
    // allowedSystemCapabilities dimension can also see the device tools.
    // Append-safe: persistence keys by [id] string (unknown ids are skipped on
    // decode) and the approval UI enumerates Capability.entries dynamically.
    // Read and send/write stay split per the existing READ/WRITE style; an
    // Android runtime permission prompt remains the outer enforcement — these
    // entries add a per-run allowlist on top, not a replacement.

    /** Device SMS reads (READ_SMS): sms_list, sms_read. */
    SMS_READ("sms.read", ToolRisk.Sensitive, "短信读取"),

    /** Device SMS send (SEND_SMS): sms_send. */
    SMS_SEND("sms.send", ToolRisk.High, "短信发送"),

    /** Device call log reads (READ_CALL_LOG): call_log_list. */
    CALL_LOG_READ("calllog.read", ToolRisk.Sensitive, "通话记录读取"),

    /** Device dialing (CALL_PHONE): call_phone. */
    CALL_PHONE("call.phone", ToolRisk.High, "电话拨打"),

    /** Device contacts reads (READ_CONTACTS): contacts_search. */
    CONTACTS_READ("contacts.read", ToolRisk.Sensitive, "通讯录读取"),

    /** Device contacts writes (WRITE_CONTACTS): contacts_write. */
    CONTACTS_WRITE("contacts.write", ToolRisk.High, "通讯录写入"),

    /** Device location fix (ACCESS_FINE_LOCATION): location_current. */
    LOCATION_CURRENT("location.current", ToolRisk.Sensitive, "位置获取"),

    // v1 不变量：floor 不得超过任何已映射工具在 ToolRegistry 的自身 risk
    // （floor 只许不抬，保证 capability_permissions flag ON 时审批侧零行为变化）。
    // 抬 floor 会让"有映射但无持久化授权记录"的工具被无条件提高 effectiveRisk，
    // 从而改变 flag-off 时的判定（ALLOW 变 ASK、run_trust 失效等）。
    // allowedSystemCapabilities 沙箱维度的语义不依赖 risk。

    /** Device microphone capture (RECORD_AUDIO): audio_record_once（自身 Normal）. */
    AUDIO_RECORD("audio.record", ToolRisk.Normal, "麦克风录音"),

    /** Device screen capture (MediaProjection): screen_screenshot（自身 Sensitive）. */
    SCREEN_CAPTURE("screen.capture", ToolRisk.Sensitive, "屏幕截图"),

    /**
     * AccessibilityService 驱动的屏幕观察与操控（UI 树读取 + 手势注入）：
     * screen_click/swipe/input_text/read_ui/find_text/tap_text/wait_for_text/
     * scroll_until/back/home（ToolRegistry 均已是 Sensitive）。
     */
    SCREEN_CONTROL("screen.control", ToolRisk.Sensitive, "屏幕操控"),

    /** Accessibility-backed multi-step phone automation; always a high-risk write. */
    SCREEN_AUTOMATION("screen.automation", ToolRisk.High, "屏幕自动化"),

    /** Device clipboard read/write: clipboard_tool（自身 Normal）. */
    CLIPBOARD_ACCESS("clipboard.access", ToolRisk.Normal, "剪贴板读写"),

    /** Save new items to the system Gallery or public Downloads. */
    MEDIA_EXPORT("media.export", ToolRisk.Normal, "保存媒体和文件"),

    /** Sandboxed / remote terminal execution (`terminal_*`, all Sensitive in ToolRegistry). */
    TERMINAL_EXEC("terminal.exec", ToolRisk.Sensitive, "终端与命令执行"),

    /** SSH profile and key inventory; registry policy marks mutations as high risk. */
    SSH_CONFIG("ssh.config", ToolRisk.Normal, "SSH 配置与密钥"),

    /** Device calendar read/write (`calendar_*`). */
    CALENDAR_ACCESS("calendar.access", ToolRisk.Normal, "日历读写"),

    /** Active notification read & posting (`notification_*`). */
    NOTIFICATION_ACCESS("notification.access", ToolRisk.Normal, "通知读写"),

    /** Health Connect summary reads (`health_summary`). */
    HEALTH_READ("health.read", ToolRisk.Normal, "健康数据读取"),

    /** Voice call control (`voice_call`). */
    VOICE_CALL("voice.call", ToolRisk.Normal, "语音通话"),

    /** Device info, usage stats, phone state, app inventory & intent launches. */
    DEVICE_SYSTEM("device.system", ToolRisk.Normal, "设备与应用状态"),

    /** App-managed personal data that can be synced between the user's devices. */
    PERSONAL_DATA("personal.data", ToolRisk.Normal, "待办与记忆"),
    ;

    companion object {
        fun byId(id: String): Capability? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Per-capability user policy (P2-01). The stored value is nullable — a
 * capability without an explicit policy keeps the risk-floor behavior only
 * (no group-level override).
 */
enum class CapabilityPolicy {
    /** All tools of the capability are denied, regardless of global switches. */
    DISABLED,

    /** Every tool of the capability requires explicit per-call approval. */
    ASK,

    /** Tools of the capability are auto-approved (subject to the risk floor). */
    AUTO,
}

/**
 * Static tool → capability mapping. One capability per tool; unmapped tools
 * keep the pre-P2-01 permission behavior entirely (flag-off compatibility).
 *
 * Groups follow the plan §P2-01 list (filesystem.read, filesystem.write,
 * network.connect, mcp.import, skill.promote, soul.update, workspace.delete)
 * plus mcp.tool for `mcp_call_tool` — a real, distinct MCP domain.
 *
 * WARNING — coverage is opt-in: a tool absent from this mapping returns null
 * and is invisible to the per-run ExecutionPolicy `allowedSystemCapabilities`
 * dimension (the dimension skips it) and to the capability permission groups.
 * Mapping a new tool here is the hard prerequisite for those boundaries to
 * reach it; see the known-bypasses and boundaries list in
 * feature/runtime/api's ExecutionPolicy.kt.
 */
fun capabilityForTool(name: String): Capability? = when (name) {
    // ---- filesystem.read: workspace / external / cloud / local media reads ----
    "file_list", "file_read", "file_search", "pdf_read", "office_read",
    "image_info", "ocr_image", "archive_list", "external_file_list", "external_file_read",
    "view_image", "send_to_chat", "media_search",
    "icloud_list", "icloud_stat", "icloud_read", "icloud_search", "icloud_status",
    -> Capability.FILESYSTEM_READ

    // ---- filesystem.write: file mutations (incl. downloads and cloud writes) ----
    "file_write", "file_edit", "file_move", "archive_create", "archive_extract",
    "image_convert", "external_file_write", "download_file", "pdf_render_page",
    "icloud_write",
    -> Capability.FILESYSTEM_WRITE

    "save_to_gallery", "save_to_downloads", "share_file", "share_text" -> Capability.MEDIA_EXPORT

    // ---- workspace.delete: destructive file removal ----
    "external_file_delete",
    -> Capability.WORKSPACE_DELETE

    // ---- network.connect: outbound network / logged-in web sessions / cross-device relay ----
    "http_request", "search_web", "scrape_web", "watch_video", "read_page",
    "webview_open", "webview_search_open", "webview_read", "webview_wait_for_load",
    "webview_find_text", "webview_links", "webview_open_link",
    "wm_open", "wm_get", "wm_state", "wm_observe", "wm_screenshot", "wm_visual_read",
    "wm_visual_snapshot", "wm_fetch_replay", "wm_wait", "wm_tab_list", "wm_tab_new",
    "wm_tab_close", "wm_back", "wm_forward", "wm_scroll", "wm_find", "wm_network_inspect",
    "wm_stations", "wm_recipe_candidates", "wm_signed_fetch", "wm_extract", "wm_site_add",
    "wm_site_remove", "wm_profile_synthesize", "wm_click", "wm_tap", "wm_type", "wm_keys",
    "wm_select", "wm_eval", "wm_run_goal",
    "relay_send_to_device", "relay_list_inbox", "relay_receive_item",
    -> Capability.NETWORK_CONNECT

    // ---- mcp.import: configure / import / test MCP server connections ----
    "mcp_import_from_skill", "mcp_test",
    -> Capability.MCP_IMPORT

    // ---- mcp.tool: invoke tools on an already-configured MCP server ----
    "mcp_call_tool", "mcp_list", "mcp_preview_import_from_skill" -> Capability.MCP_TOOL
    // ---- skill.promote: bring a skill into the installed library / replace or roll it back ----
    "skill_import", "skill_rollback",
    -> Capability.SKILL_PROMOTE

    // ---- soul.update: agent-driven changes to persistent agent config ----
    "agent_prompt_config", "agent_soul_update", "soul_import", "soul_rollback",
    -> Capability.SOUL_UPDATE

    // ---- recipe.import: import / roll back / delete declarative recipes (P4-01) & dynamic plugins ----
    "recipe_import", "recipe_rollback", "recipe_delete", "script_write", "script_delete",
    "plugin_import", "plugin_enable", "plugin_disable", "plugin_delete",
    -> Capability.RECIPE_IMPORT

    // ---- provider.config: agent-driven provider / model-slot writes (High floor).
    // provider_config_status is intentionally unmapped so the read-only inventory
    // stays approval-free. ----
    "provider_config_apply", "provider_refresh_models", "settings_set_model_slot",
    -> Capability.PROVIDER_CONFIG

    // ---- terminal.exec & ssh.config ----
    "terminal_execute", "terminal_install_packages", "terminal_job_read", "terminal_job_start",
    "terminal_job_stop", "terminal_job_wait", "terminal_session_exec", "terminal_session_read",
    "terminal_session_start", "terminal_session_stop", "terminal_ssh_profiles",
    "terminal_workspace_flush",
    -> Capability.TERMINAL_EXEC

    "ssh_profile_create", "ssh_profile_update", "ssh_profile_delete",
    "ssh_key_generate", "ssh_key_import", "ssh_key_delete", "ssh_profile_list", "ssh_key_list",
    -> Capability.SSH_CONFIG

    // ---- device-permission families ----
    "sms_list", "sms_read",
    -> Capability.SMS_READ
    "sms_send" -> Capability.SMS_SEND
    "call_log_list" -> Capability.CALL_LOG_READ
    "call_phone" -> Capability.CALL_PHONE
    "contacts_search" -> Capability.CONTACTS_READ
    "contacts_write" -> Capability.CONTACTS_WRITE
    "calendar_list", "calendar_create", "calendar_update", "calendar_delete" -> Capability.CALENDAR_ACCESS
    "notification_list", "notification_post" -> Capability.NOTIFICATION_ACCESS
    "health_summary", "health_summary_read", "health_detail_read" -> Capability.HEALTH_READ
    "location_current" -> Capability.LOCATION_CURRENT
    "audio_record_once" -> Capability.AUDIO_RECORD
    VOICE_CALL_TOOL_NAME, SET_VOICE_COMPANION, GET_VOICE_COMPANION -> Capability.VOICE_CALL
    "screen_screenshot" -> Capability.SCREEN_CAPTURE
    "screen_click", "screen_long_click", "screen_swipe", "screen_input_text",
    "screen_back", "screen_home", "screen_read_ui", "screen_find_text",
    "screen_tap_text", "screen_wait_for_text", "screen_scroll_until",
    "screen_open_app", "screen_open_url",
    -> Capability.SCREEN_CONTROL
    "screen_run_goal", "screen_run_flow" -> Capability.SCREEN_AUTOMATION
    // 授权落盘一个可被 screen_run_goal 进入的应用 = 扩大自控范围，
    // 与 screen_run_goal 同一 High 下限；查询/结束不扩权，归观察面。
    "screen_add_app" -> Capability.SCREEN_AUTOMATION
    "screen_status", "screen_apps", "screen_stop", "screen_remove_app", "screen_collect_list" ->
        Capability.SCREEN_CONTROL
    "clipboard_tool" -> Capability.CLIPBOARD_ACCESS
    "usage_stats_list", "device_phone_state", "apps_list", "apps_installed_list",
    "app_open", "app_info", "settings_open", "intent_open",
    "battery_status", "network_status", "wifi_status", "device_info",
    -> Capability.DEVICE_SYSTEM

    "todo_add", "todo_complete", "todo_list", "memory_tool", "memory_list", "memory_write", "memory_delete",
    -> Capability.PERSONAL_DATA

    // Expanded MCP and terminal entries keep their namespace at the permission
    // boundary so dynamically generated / newly added tools cannot slip outside governance.
    else -> when {
        name.startsWith("mcp__") -> Capability.MCP_TOOL
        name.startsWith("terminal_") -> Capability.TERMINAL_EXEC
        WEBMOUNT_ADAPTER_PREFIXES.any(name::startsWith) -> Capability.NETWORK_CONNECT
        else -> null
    }
}

private val WEBMOUNT_ADAPTER_PREFIXES = listOf("bilibili_", "feishu_docs_", "github_", "hn_", "juejin_", "reddit_", "zhihu_")

/** Capability of a tool definition (by stable tool name). */
fun Tool.capability(): Capability? = capabilityForTool(name)
