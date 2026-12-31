package app.amber.core.service

import app.amber.common.http.jsonObjectOrNull
import app.amber.core.automation.SensitiveScreenTextClassifier
import app.amber.core.utils.JsonInstant
import app.amber.core.utils.jsonPrimitiveOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull

private val RAW_TOOL_IDENTIFIER_REGEX = Regex("^[a-zA-Z0-9]+(?:_[a-zA-Z0-9]+)+$")
private val ROBOTIC_PREFIX_REGEX = Regex("^(?:执行工具|调用工具|等待工具审批|载入操控工具|工具调用)[:：\\s]*")
private val ENGINEERING_PHRASES = listOf(
    "读取当前 UI",
    "读取 UI 树",
    "读取UI树",
    "载入操控工具",
    "执行工具",
    "等待工具审批",
)

private fun formatCrossDeviceNaturalTarget(platform: String?): String? = when (platform?.trim()?.lowercase()) {
    "ios", "iphone" -> "iPhone"
    "ipad" -> "iPad"
    "mac", "macos", "osx", "darwin" -> "Mac"
    "harmony", "harmonyos", "ohos" -> "鸿蒙设备"
    "android" -> "Android 设备"
    "cloud" -> "云端"
    else -> null
}

private val DEVICE_ID_RAW_UUID_REGEX = Regex("^[0-9a-fA-F-]{16,}$")

private fun resolveCrossDeviceName(arguments: JsonElement?): String {
    val explicitName = (
        arguments.stringField("deviceName")
            ?: arguments.stringField("device_name")
            ?: arguments.stringField("targetDeviceName")
            ?: arguments.stringField("target_device_name")
        )?.trim()?.takeIf { it.isNotEmpty() && !DEVICE_ID_RAW_UUID_REGEX.matches(it) && !RAW_TOOL_IDENTIFIER_REGEX.matches(it) }
    if (explicitName != null) return explicitName.compactNaturalPreview(20)

    val fromPlatform = formatCrossDeviceNaturalTarget(
        arguments.stringField("target_platform")
            ?: arguments.stringField("targetPlatform")
            ?: arguments.stringField("platform")
            ?: arguments.stringField("target"),
    )
    if (fromPlatform != null) return fromPlatform

    val rawId = (arguments.stringField("deviceId") ?: arguments.stringField("device_id"))?.trim()?.lowercase()
    if (!rawId.isNullOrEmpty()) {
        when {
            rawId.contains("mac") -> return "Mac"
            rawId.contains("iphone") || rawId.contains("ios") -> return "iPhone"
            rawId.contains("ipad") -> return "iPad"
            rawId.contains("harmony") || rawId.contains("ohos") -> return "鸿蒙设备"
            rawId.contains("android") -> return "Android 设备"
        }
    }
    return "另一台设备"
}

private fun formatDeviceCallSubToolAction(subTool: String?): String? = when (subTool?.trim()?.lowercase()) {
    "mac_open_url", "open_url" -> "打开链接"
    "mac_open_file", "open_file", "file_open" -> "打开文件"
    "mac_run_task" -> "处理任务"
    "android_virtual_screen_run", "virtual_screen.run" -> "操作虚拟屏"
    "screen.snapshot", "virtual_screen.screenshot", "screen_screenshot", "android_virtual_screen_screenshot" -> "查看屏幕"
    "screen.record" -> "录制屏幕"
    "file_read", "file_list", "file_search", "mac_read_file" -> "查看文件"
    "file_write", "file_edit", "mac_write_file" -> "整理文件"
    "clipboard", "clipboard_read", "clipboard_get" -> "读取剪贴板"
    "clipboard_write", "clipboard_set" -> "写入剪贴板"
    "device_wake" -> "唤醒目标设备"
    "open_app", "mac_open_app" -> "打开应用"
    else -> null
}

private fun JsonElement?.stringField(key: String): String? =
    this?.jsonObjectOrNull?.get(key)?.jsonPrimitiveOrNull?.contentOrNull

private fun String.compactNaturalPreview(maxLength: Int = 24): String {
    val compact = trim().replace(Regex("\\s+"), " ")
    return if (compact.length > maxLength) compact.take(maxLength - 1) + "…" else compact
}

private fun isRoboticOrRawIdentifier(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    if (RAW_TOOL_IDENTIFIER_REGEX.matches(trimmed)) return true
    if (trimmed.startsWith("mcp__") || trimmed.startsWith("screen_") || trimmed.startsWith("terminal_")) return true
    if (ROBOTIC_PREFIX_REGEX.containsMatchIn(trimmed)) return true
    if (ENGINEERING_PHRASES.any { trimmed.contains(it, ignoreCase = true) }) return true
    return false
}

/**
 * Extracts a model-supplied natural human intent (`display_title` or `goal`) from tool arguments,
 * rejecting raw identifiers or engineering phrasing.
 */
internal fun extractExplicitNaturalToolIntent(
    toolName: String,
    arguments: JsonElement?,
): String? {
    if (toolName.startsWith("miniapp_") || toolName == app.amber.feature.tools.CLOUD_STORYLINE_MANAGE) return null
    val displayTitle = arguments.stringField("display_title")
        ?.let(SensitiveScreenTextClassifier::redactIfSensitive)
        ?.compactNaturalPreview(24)
        ?.takeIf { !isRoboticOrRawIdentifier(it) }
    if (displayTitle != null) return displayTitle

    val goal = arguments.stringField("goal")
        ?.let(SensitiveScreenTextClassifier::redactIfSensitive)
        ?.compactNaturalPreview(20)
        ?.takeIf { !isRoboticOrRawIdentifier(it) }
    if (goal != null) {
        return if (goal.startsWith("正在")) goal else "正在$goal"
    }

    if (toolName in setOf("search_web", "web_search", "search_docs", "webview_search_open", "icloud_search", "file_search")) {
        val query = arguments.stringField("query")
            ?.compactNaturalPreview(14)
            ?.takeIf { it.isNotBlank() && !RAW_TOOL_IDENTIFIER_REGEX.matches(it) }
        if (query != null) {
            return "正在查「$query」"
        }
    }

    return null
}

/**
 * Maps a tool call into everyday, human-friendly Chinese describing what the agent is currently
 * doing, never exposing raw tool names, "执行工具", or engineering jargon.
 */
internal fun describeToolActivityNaturally(
    toolName: String,
    arguments: JsonElement? = null,
    isPendingApproval: Boolean = false,
): String {
    if (isPendingApproval) return "等你确认一下…"

    extractExplicitNaturalToolIntent(toolName = toolName, arguments = arguments)?.let { return it }

    val normalized = toolName.trim().lowercase()
    return when (normalized) {
        app.amber.feature.tools.CLOUD_STORYLINE_MANAGE -> when (arguments.stringField("action")) {
            "watch" -> "在交给云端持续盯着"
            "stop" -> "在帮你停掉这条跟进"
            "mute" -> "在帮你静音这条跟进"
            else -> "在看云端跟进列表"
        }
        "ask_user" -> "等你回复一下…"
        "generate_image" -> "正在画图中"
        // Virtual screen / device viewing & interaction
        "screen_read_ui",
        "screen_screenshot",
        "screen_status",
        "screen_apps",
        "screen_list_apps",
        -> "正在看看页面内容"
        "screen_swipe",
        "screen_scroll_until",
        -> "正在往下翻看看"
        "screen_click",
        "screen_long_click",
        "screen_tap_text",
        -> "正在点开看看"
        "screen_input_text" -> "正在输入内容"
        "screen_open_app",
        "screen_add_app",
        -> "正在打开应用看看"
        "screen_open_url" -> "正在打开页面看看"
        "screen_find_text",
        "screen_wait_for_text",
        -> "正在页面里找找"
        "screen_back" -> "正在退回上一页"
        "screen_home" -> "正在回到桌面"
        "screen_stop" -> "正在收尾"
        "screen_run_goal",
        "vlm_task",
        -> "正在翻看屏幕内容"
        // Search & web browsing
        "search_web",
        "web_search",
        "search_docs",
        "webview_search_open",
        -> "正在帮你查资料"
        "scrape_web",
        "webview_open",
        "webview_wait_for_load",
        "webview_read",
        -> "正在浏览网页内容"
        // Tool catalog discovery (avoid engineering phrasing like "载入操控工具")
        "tool_search",
        "tools_list",
        "tool_policy_explain",
        -> "正在准备一下"
        // Files & cloud workspace
        "file_read",
        "file_list",
        "file_search",
        "icloud_read",
        "icloud_list",
        "icloud_search",
        "icloud_status",
        -> "正在翻看资料"
        "file_write",
        "file_edit",
        "file_move",
        "icloud_write",
        -> "正在整理文件"
        "share_file",
        "share_text",
        -> "正在准备分享内容"
        "send_to_chat" -> "正在发送内容到对话"
        "save_to_gallery" -> "正在保存到相册"
        "save_to_downloads" -> "正在保存到下载目录"
        "relay_send_to_device" -> {
            val target = formatCrossDeviceNaturalTarget(
                platform = arguments.stringField("target_platform") ?: arguments.stringField("targetPlatform"),
            )
            if (target != null) "正在发给 $target" else "正在发给其他设备"
        }
        "relay_list_inbox" -> "正在查看跨端收件箱"
        "relay_receive_item" -> "正在接收跨端内容"
        "device_list" -> "正在查看在线设备…"
        "device_wake" -> "正在唤醒目标设备…"
        "send_to_device" -> "正在发给 ${resolveCrossDeviceName(arguments)}…"
        "device_send_file" -> "正在把文件发给 ${resolveCrossDeviceName(arguments)}…"
        "device_screen_snapshot" -> {
            val hasExplicitTarget = !arguments.stringField("deviceId").isNullOrBlank() ||
                !arguments.stringField("device_id").isNullOrBlank() ||
                !arguments.stringField("deviceName").isNullOrBlank() ||
                !arguments.stringField("device_name").isNullOrBlank() ||
                !arguments.stringField("target_platform").isNullOrBlank() ||
                !arguments.stringField("targetPlatform").isNullOrBlank()
            if (hasExplicitTarget) {
                "正在看 ${resolveCrossDeviceName(arguments)} 的屏幕…"
            } else {
                "正在查看虚拟屏…"
            }
        }
        "device_screen_record" -> "正在录制 ${resolveCrossDeviceName(arguments)} 的屏幕…"
        "handoff_to_device" -> {
            val deviceName = resolveCrossDeviceName(arguments)
            if (arguments.stringField("kind")?.equals("return_result", ignoreCase = true) == true) {
                "正在把结果带回 $deviceName…"
            } else {
                "正在接力到 $deviceName…"
            }
        }
        "delegate_to" -> when (arguments.stringField("target")?.trim()?.lowercase()) {
            "mac" -> "交给 Mac 处理中…"
            "cloud" -> "交给云端处理中…"
            else -> "交给 ${resolveCrossDeviceName(arguments)} 处理中…"
        }
        "device_call" -> {
            val deviceName = resolveCrossDeviceName(arguments)
            val action = formatDeviceCallSubToolAction(arguments.stringField("tool"))
            if (action != null) {
                "在 $deviceName 上${action}…"
            } else {
                "正在 $deviceName 上执行操作…"
            }
        }
        "view_image" -> "正在看看这张图"
        "ocr_image" -> "正在识别图片里的文字"
        "image_info",
        "image_convert",
        -> "正在处理图片"
        "media_search" -> "正在翻翻相册"
        // Memory
        "memory_tool" -> when (arguments.stringField("action")?.lowercase()) {
            "create", "edit" -> "正在记下来"
            "archive", "unarchive", "pin", "unpin", "delete" -> "正在整理记忆"
            else -> "正在翻翻记忆"
        }
        // Proactive tasks (scheduled cron tasks & automatic check-in)
        "cron_task_list", "cron_task_get" -> "正在查看定时任务"
        "cron_task_create" -> "正在设置定时任务"
        "cron_task_update" -> "正在修改定时任务"
        "cron_task_delete" -> "正在删除定时任务"
        "cron_task_run_now" -> "正在运行定时任务"
        "proactive_checkin_status" -> "正在查看自动巡检"
        "proactive_checkin_configure" -> "正在调整自动巡检"
        "proactive_checkin_run_now" -> "正在触发自动巡检"
        // Utilities
        "clipboard_tool" -> "正在查看剪贴板"
        "get_time_info" -> "正在核对时间"
        "health_summary", "health_summary_read" -> "正在查看健康概览"
        "health_detail_read" -> "正在查看健康详情"
        "quote_reply" -> "正在回看前面的话"
        "react_to_message" -> "正在回应消息"
        "voice_call" -> when (arguments.stringField("action")) {
            "start" -> "正在发起语音通话"
            "end" -> "正在结束语音通话"
            else -> "正在查看通话状态"
        }
        "app_config" -> when (arguments.stringField("action")) {
            "list_domains", "get" -> "正在查看设置"
            else -> "正在调整设置"
        }
        "data_manage" -> when (arguments.stringField("domain")) {
            "note" -> "正在整理便签"
            "bot" -> "正在查看专职助手"
            "device" -> "正在核对设备信息"
            else -> "正在整理待办"
        }
        "todo_add" -> "正在记入待办"
        "todo_complete" -> "正在更新待办状态"
        "todo_list" -> "正在查看待办清单"
        "leave_note" -> "正在给你留便签"
        "miniapp_list" -> "正在找小应用"
        "miniapp_read" -> "正在核对小应用里的内容"
        "miniapp_data_write" -> "正在更新记录"
        "miniapp_update" -> "正在调整小应用"
        "miniapp_bind" -> "正在调整助手权限"
        "bot_create" -> "正在创建专职助手"
        "bot_set_avatar" -> "正在更新助手头像"
        "bot_list" -> "正在查看专职助手"
        "bot_send_message" -> {
            val target = arguments.stringField("target")?.trim()
            if (target.equals("main", ignoreCase = true) || target == "主对话" || target == "主化身") {
                "正在向主对话汇报"
            } else {
                "正在联系专职助手"
            }
        }
        "use_skill" -> "正在按流程处理"
        // Terminal / SSH
        "run_shell",
        "terminal_execute",
        "terminal_install_packages",
        "terminal_workspace_flush",
        "terminal_job_start",
        "terminal_job_read",
        "terminal_job_wait",
        "terminal_job_stop",
        "terminal_session_start",
        "terminal_session_exec",
        "terminal_session_read",
        "terminal_session_stop",
        -> "正在后台处理中"
        else -> when {
            normalized.startsWith("screen_") -> "正在翻看屏幕内容"
            normalized.startsWith("wm_") ||
                normalized.startsWith("hn_") ||
                normalized.startsWith("reddit_") ||
                normalized.startsWith("juejin_") ||
                normalized.startsWith("github_") ||
                normalized.startsWith("bilibili_") ||
                normalized.startsWith("zhihu_") ||
                normalized.startsWith("feishu_docs_") -> "正在浏览网页内容"
            normalized.startsWith("cron_task_") -> "正在处理定时任务"
            normalized.startsWith("proactive_checkin_") -> "正在处理自动巡检"
            normalized.startsWith("file_") || normalized.startsWith("icloud_") -> "正在翻看资料"
            normalized.startsWith("terminal_") || normalized.startsWith("ssh_") -> "正在后台处理中"
            else -> "正在帮你处理中"
        }
    }
}

internal fun describeToolActivityNaturally(
    toolName: String,
    rawInputJson: String?,
    isPendingApproval: Boolean = false,
): String {
    if (isPendingApproval) return "等你确认一下…"
    val parsed = rawInputJson?.takeIf { it.isNotBlank() }?.let { raw ->
        runCatching { JsonInstant.parseToJsonElement(raw) }.getOrNull()
    }
    return describeToolActivityNaturally(
        toolName = toolName,
        arguments = parsed,
        isPendingApproval = false,
    )
}

/**
 * Last-mile guard for single-line status text rendered in the chat UI: if an upstream or remote
 * status line still carries robotic prefixes like "执行工具：screen_read_ui" or
 * "等待工具审批：run_shell", translate it to natural everyday Chinese.
 */
internal fun sanitizeSingleLineStatusText(raw: String?): String? {
    val trimmed = raw?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() } ?: return null
    if (trimmed.startsWith("等待工具审批")) {
        return "等你确认一下…"
    }
    if (trimmed.startsWith("执行工具") || trimmed.startsWith("调用工具") || trimmed.startsWith("工具调用")) {
        val candidateTool = trimmed.replaceFirst(ROBOTIC_PREFIX_REGEX, "").trim()
        return if (candidateTool.isNotEmpty() && RAW_TOOL_IDENTIFIER_REGEX.matches(candidateTool)) {
            describeToolActivityNaturally(candidateTool)
        } else {
            "正在帮你处理中"
        }
    }
    if (RAW_TOOL_IDENTIFIER_REGEX.matches(trimmed)) {
        return describeToolActivityNaturally(trimmed)
    }
    return trimmed
}
