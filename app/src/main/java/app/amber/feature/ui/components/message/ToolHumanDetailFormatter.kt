package app.amber.feature.ui.components.message

import app.amber.ai.ui.UIMessagePart
import app.amber.common.http.jsonObjectOrNull
import app.amber.core.service.describeToolActivityNaturally
import app.amber.core.utils.JsonInstant
import app.amber.core.utils.jsonPrimitiveOrNull
import app.amber.core.utils.maskSensitiveJson
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.DeviceToolContract
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.tools.TOOL_DELEGATE_TO
import app.amber.feature.tools.TOOL_DEVICE_CALL
import app.amber.feature.tools.TOOL_DEVICE_LIST
import app.amber.feature.tools.TOOL_DEVICE_SCREEN_RECORD
import app.amber.feature.tools.TOOL_DEVICE_SCREEN_SNAPSHOT
import app.amber.feature.tools.TOOL_DEVICE_SEND_FILE
import app.amber.feature.tools.TOOL_HANDOFF_TO_DEVICE
import app.amber.feature.tools.TOOL_SEND_TO_DEVICE
import app.amber.feature.tools.TOOL_RELAY_LIST_INBOX
import app.amber.feature.tools.TOOL_RELAY_RECEIVE_ITEM
import app.amber.feature.tools.TOOL_RELAY_SEND_TO_DEVICE
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

internal data class ToolHumanDetailField(
    val label: String,
    val value: String,
)

internal data class ToolHumanDetailSummary(
    val title: String,
    val statusText: String?,
    val fields: List<ToolHumanDetailField>,
    val contentLabel: String? = null,
    val contentBody: String? = null,
    val resultSummary: String? = null,
    val isError: Boolean = false,
)

private val RAW_IDENTIFIER_PATTERN = Regex("^[a-zA-Z0-9]+(?:_[a-zA-Z0-9]+)+$")
private val UUID_LIKE_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

private fun JsonElement?.strArg(vararg keys: String): String? {
    val obj = this?.jsonObjectOrNull ?: return null
    for (key in keys) {
        val v = obj[key]?.jsonPrimitiveOrNull?.contentOrNull?.trim()
        if (!v.isNullOrEmpty()) return v
    }
    return null
}

private fun JsonElement?.rawStrArg(vararg keys: String): String? {
    val obj = this?.jsonObjectOrNull ?: return null
    for (key in keys) {
        val v = obj[key]?.jsonPrimitiveOrNull?.contentOrNull
        if (!v.isNullOrBlank()) return v.trim()
    }
    return null
}

private fun JsonElement?.intArg(vararg keys: String): Int? {
    val obj = this?.jsonObjectOrNull ?: return null
    for (key in keys) {
        val v = obj[key]?.jsonPrimitiveOrNull?.intOrNull
        if (v != null) return v
    }
    return null
}

private fun JsonElement?.longArg(vararg keys: String): Long? {
    val obj = this?.jsonObjectOrNull ?: return null
    for (key in keys) {
        val v = obj[key]?.jsonPrimitiveOrNull?.longOrNull
        if (v != null) return v
    }
    return null
}

private fun String.compactPreview(maxLength: Int): String {
    val compact = trim().replace(Regex("\\s+"), " ")
    return if (compact.length > maxLength) compact.take(maxLength - 1) + "…" else compact
}

internal fun formatCrossDeviceTargetLabel(
    platform: String?,
    deviceId: String? = null,
    fallback: String = "其他设备",
): String {
    val rawPlatform = platform?.trim()?.lowercase(Locale.ROOT)
    if (!rawPlatform.isNullOrEmpty()) {
        when (rawPlatform) {
            "ipad" -> return "iPad"
            "iphone", "ios" -> return "iPhone"
            "mac", "macos", "osx", "darwin" -> return "Mac"
            "harmony", "harmonyos", "ohos" -> return "鸿蒙设备"
            "android" -> return "Android 设备"
            "cloud" -> return "Amber 云端"
            else -> {
                RelayContract.normalizePlatformOrNull(rawPlatform)?.let { normalized ->
                    return when (normalized) {
                        "ios" -> "iPhone"
                        "macos" -> "Mac"
                        "harmony" -> "鸿蒙设备"
                        "android" -> "Android 设备"
                        else -> fallback
                    }
                }
            }
        }
    }
    val rawId = deviceId?.trim()?.takeIf { it.isNotEmpty() }
    if (rawId != null) {
        if (UUID_LIKE_PATTERN.matches(rawId) || rawId.length > 28) {
            return "已配对设备"
        }
        val lower = rawId.lowercase(Locale.ROOT)
        return when {
            lower == "mac" -> "Mac"
            lower == "cloud" -> "Amber 云端"
            lower == "ios" || lower == "iphone" -> "iPhone"
            else -> rawId
        }
    }
    return fallback
}

internal fun formatRelayTtlHuman(ttlSeconds: Int?): String {
    val seconds = (ttlSeconds ?: RelayContract.DEFAULT_TTL_SECONDS)
        .coerceIn(1, RelayContract.MAX_TTL_SECONDS)
    return when {
        seconds >= 3600 && seconds % 3600 == 0 -> "${seconds / 3600} 小时内有效"
        seconds > 3600 -> {
            val hours = seconds / 3600
            val minutes = (seconds % 3600) / 60
            if (minutes > 0) "$hours 小时 $minutes 分钟内有效" else "$hours 小时内有效"
        }
        seconds >= 60 && seconds % 60 == 0 -> "${seconds / 60} 分钟内有效"
        seconds >= 60 -> "${seconds / 60} 分钟内有效"
        else -> "$seconds 秒内有效"
    }
}

private fun formatFileSizeHuman(bytes: Long?): String? {
    if (bytes == null || bytes < 0L) return null
    return when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}

private fun remoteDeviceCallActionLabel(remoteTool: String?): String = when (remoteTool?.trim()?.lowercase(Locale.ROOT)) {
    "block_run" -> "命名积木"
    "mac_run_task" -> "执行任务"
    DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
    DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
    "screen_screenshot",
    -> "查看屏幕画面"
    DeviceToolContract.TOOL_SCREEN_RECORD -> "录制屏幕画面"
    DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN -> "操作虚拟屏"
    DeviceToolContract.TOOL_DEVICE_WAKE -> "唤醒并解锁设备"
    else -> "协助处理"
}

internal fun formatCrossDeviceToolTitle(toolName: String, arguments: JsonElement?): String? = when (toolName) {
    TOOL_RELAY_SEND_TO_DEVICE -> {
        val target = formatCrossDeviceTargetLabel(
            platform = arguments.strArg("target_platform", "targetPlatform"),
            deviceId = arguments.strArg("target_device_id", "targetDeviceId"),
        )
        val kind = arguments.strArg("kind")?.lowercase(Locale.ROOT)
        val hasPath = arguments.strArg("path") != null
        when {
            kind == RelayContract.KIND_IMAGE -> "发图片给 $target"
            kind == RelayContract.KIND_FILE || hasPath -> "发文件给 $target"
            else -> "发给 $target"
        }
    }
    TOOL_RELAY_LIST_INBOX -> "查看跨端收件箱"
    TOOL_RELAY_RECEIVE_ITEM -> "接收其他设备发来的内容"
    TOOL_DEVICE_LIST -> "查看在线设备"
    TOOL_SEND_TO_DEVICE -> {
        val target = formatCrossDeviceTargetLabel(
            platform = null,
            deviceId = arguments.strArg("deviceId"),
            fallback = "已配对设备",
        )
        "发消息给 $target"
    }
    TOOL_DEVICE_SEND_FILE -> {
        val target = formatCrossDeviceTargetLabel(platform = null, deviceId = arguments.strArg("deviceId"))
        "发文件给 $target"
    }
    TOOL_DEVICE_SCREEN_SNAPSHOT -> {
        val deviceId = arguments.strArg("deviceId")
        if (deviceId == null) "查看本机虚拟屏" else "查看 ${formatCrossDeviceTargetLabel(null, deviceId)} 屏幕"
    }
    TOOL_DEVICE_SCREEN_RECORD -> {
        val deviceId = arguments.strArg("deviceId")
        if (deviceId == null) "录制本机虚拟屏" else "录制 ${formatCrossDeviceTargetLabel(null, deviceId)} 屏幕"
    }
    TOOL_DEVICE_CALL -> {
        val target = formatCrossDeviceTargetLabel(platform = null, deviceId = arguments.strArg("deviceId"))
        val remoteTool = arguments.strArg("tool")
        val action = remoteDeviceCallActionLabel(remoteTool)
        when (remoteTool?.lowercase(Locale.ROOT)) {
            "block_run" -> "在 $target 上运行命名积木"
            "mac_run_task" -> "交给 $target 处理"
            DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
            DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
            "screen_screenshot",
            -> "查看 $target 屏幕"
            DeviceToolContract.TOOL_SCREEN_RECORD -> "录制 $target 屏幕"
            DeviceToolContract.TOOL_DEVICE_WAKE -> "唤醒 $target"
            else -> "$target · $action"
        }
    }
    TOOL_HANDOFF_TO_DEVICE -> {
        val kind = CrossDeviceWave2Contract.normalizeHandoffKind(arguments.strArg("kind"))
        if (kind == CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT) {
            "将结果带回原设备"
        } else {
            val target = formatCrossDeviceTargetLabel(platform = null, deviceId = arguments.strArg("deviceId"))
            "接力对话到 $target"
        }
    }
    TOOL_DELEGATE_TO -> {
        val target = formatCrossDeviceTargetLabel(platform = arguments.strArg("target"))
        "交给 $target 处理"
    }
    else -> null
}

/**
 * Concise, human-friendly one-line/two-line summary for approval cards.
 * Never exposes tool identifiers or raw JSON.
 */
internal fun formatApprovalCardSummary(
    toolName: String,
    arguments: JsonElement?,
): String? = when (toolName) {
    TOOL_SEND_TO_DEVICE -> {
        val target = formatCrossDeviceTargetLabel(
            platform = null,
            deviceId = arguments.strArg("deviceId"),
            fallback = "已配对设备",
        )
        val message = arguments.rawStrArg("message")?.compactPreview(48)
        val withContext = arguments?.jsonObjectOrNull?.get("includeContext")
            ?.let { (it as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) } == true
        val suffix = if (withContext) "（附带当前对话背景）" else ""
        if (message != null) "发消息给 $target：$message$suffix" else "发消息给 $target$suffix"
    }
    TOOL_RELAY_SEND_TO_DEVICE -> {
        val target = formatCrossDeviceTargetLabel(
            platform = arguments.strArg("target_platform", "targetPlatform"),
            deviceId = arguments.strArg("target_device_id", "targetDeviceId"),
        )
        val ttlLabel = formatRelayTtlHuman(arguments.intArg("ttl_seconds", "ttlSeconds"))
        val text = arguments.rawStrArg("text")
        val path = arguments.strArg("path")
        val fileName = arguments.strArg("filename") ?: path?.substringAfterLast('/')
        val kind = arguments.strArg("kind")?.lowercase(Locale.ROOT)
        when {
            !text.isNullOrBlank() -> "发给 $target：${text.compactPreview(48)}（$ttlLabel）"
            !fileName.isNullOrBlank() && kind == RelayContract.KIND_IMAGE -> "发图片给 $target：${fileName.compactPreview(32)}（$ttlLabel）"
            !fileName.isNullOrBlank() -> "发文件给 $target：${fileName.compactPreview(32)}（$ttlLabel）"
            else -> "发给 $target：当前剪贴板内容（$ttlLabel）"
        }
    }
    TOOL_DEVICE_SEND_FILE -> {
        val target = formatCrossDeviceTargetLabel(platform = null, deviceId = arguments.strArg("deviceId"))
        val fileName = arguments.strArg("path")?.substringAfterLast('/')
            ?: arguments.strArg("attachmentId")
            ?: "选中文件"
        "发文件给 $target：${fileName.compactPreview(36)}"
    }
    TOOL_HANDOFF_TO_DEVICE -> {
        val kind = CrossDeviceWave2Contract.normalizeHandoffKind(arguments.strArg("kind"))
        val pendingTask = arguments.strArg("pendingTask")?.compactPreview(40)
        if (kind == CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT) {
            if (pendingTask != null) "把处理结果带回原对话：$pendingTask" else "把最近完成的答复与产出文件带回原对话"
        } else {
            val target = formatCrossDeviceTargetLabel(
                platform = null,
                deviceId = arguments.strArg("deviceId"),
                fallback = "当前在线的已配对设备",
            )
            val base = "将当前对话（最近消息与附件）接力到 $target"
            if (pendingTask != null) "$base：$pendingTask" else base
        }
    }
    TOOL_DELEGATE_TO -> {
        val target = formatCrossDeviceTargetLabel(platform = arguments.strArg("target"))
        val task = arguments.rawStrArg("task")?.compactPreview(48)
        if (task != null) "交给 $target 处理：$task（仅发送本次任务）" else "交给 $target 处理本次任务"
    }
    TOOL_DEVICE_CALL -> {
        val target = formatCrossDeviceTargetLabel(platform = null, deviceId = arguments.strArg("deviceId"))
        val remoteTool = arguments.strArg("tool")
        val nestedArgs = arguments?.jsonObjectOrNull?.get("arguments")?.jsonObjectOrNull
        val task = nestedArgs.rawStrArg("task")?.compactPreview(48)
        when (remoteTool?.lowercase(Locale.ROOT)) {
            "block_run" -> "将本次输入交给 $target 的命名积木"
            "mac_run_task" -> if (task != null) "让 $target 执行：$task" else "让 $target 执行本次任务"
            DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
            DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
            "screen_screenshot",
            -> "查看 $target 的屏幕画面"
            DeviceToolContract.TOOL_SCREEN_RECORD -> "录制 $target 的屏幕画面"
            DeviceToolContract.TOOL_DEVICE_WAKE -> "唤醒并解锁 $target"
            else -> "让 $target 协助处理"
        }
    }
    TOOL_DEVICE_SCREEN_SNAPSHOT -> {
        val deviceId = arguments.strArg("deviceId")
        if (deviceId == null) "查看本机虚拟屏的当前画面" else "查看 ${formatCrossDeviceTargetLabel(null, deviceId)} 的当前屏幕画面"
    }
    TOOL_DEVICE_SCREEN_RECORD -> {
        val deviceId = arguments.strArg("deviceId")
        val seconds = arguments.intArg("seconds") ?: DeviceToolContract.DEFAULT_SCREEN_RECORD_SECONDS
        if (deviceId == null) "录制本机虚拟屏画面（约 $seconds 秒）"
        else "录制 ${formatCrossDeviceTargetLabel(null, deviceId)} 的屏幕画面（约 $seconds 秒）"
    }
    else -> null
}

/**
 * Formats a tool call (before or after execution) into a plain-language summary for normal users.
 * Never exposes raw tool identifiers or raw JSON strings.
 */
internal fun formatToolDetailSummary(
    toolName: String,
    displayTitle: String?,
    arguments: JsonElement?,
    content: JsonElement?,
    output: List<UIMessagePart>,
    status: AgentToolStatus?,
): ToolHumanDetailSummary {
    val cleanTitle = displayTitle
        ?.trim()
        ?.takeIf {
            it.isNotEmpty() &&
                !RAW_IDENTIFIER_PATTERN.matches(it) &&
                !it.startsWith("调用工具") &&
                !it.startsWith("执行工具") &&
                !it.contains(toolName)
        }
        ?: formatCrossDeviceToolTitle(toolName, arguments)
        ?: describeToolActivityNaturally(toolName, arguments)

    val statusText = when (status) {
        AgentToolStatus.WAITING_FOR_PERMISSION -> "等待确认"
        AgentToolStatus.RUNNING -> "正在处理"
        AgentToolStatus.SUCCEEDED -> if (toolName == TOOL_SEND_TO_DEVICE || toolName == TOOL_RELAY_SEND_TO_DEVICE || toolName == TOOL_DEVICE_SEND_FILE) "已发送" else "已完成"
        AgentToolStatus.FAILED -> "执行失败"
        AgentToolStatus.TIMED_OUT -> "已超时"
        AgentToolStatus.INTERRUPTED -> "已暂停"
        AgentToolStatus.CANCELLED -> "已取消"
        AgentToolStatus.UNKNOWN -> "待确认结果"
        null -> null
    }

    val isError = status in setOf(
        AgentToolStatus.FAILED,
        AgentToolStatus.TIMED_OUT,
        AgentToolStatus.CANCELLED,
    )

    val resultSummary = extractHumanResultSummary(
        toolName = toolName,
        arguments = arguments,
        content = content,
        output = output,
        status = status,
    )

    return when (toolName) {
        TOOL_SEND_TO_DEVICE -> {
            val target = formatCrossDeviceTargetLabel(
                platform = null,
                deviceId = arguments.strArg("deviceId"),
                fallback = "已配对设备",
            )
            val message = arguments.rawStrArg("message")
            val withContext = arguments?.jsonObjectOrNull?.get("includeContext")
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) } == true
            val fields = listOf(
                ToolHumanDetailField("目标设备", target),
                ToolHumanDetailField("发送范围", if (withContext) "本次消息与当前对话背景" else "仅发送本次消息"),
            )
            ToolHumanDetailSummary(
                title = cleanTitle,
                statusText = statusText,
                fields = fields,
                contentLabel = if (message != null) "消息内容" else null,
                contentBody = message,
                resultSummary = resultSummary,
                isError = isError,
            )
        }

        TOOL_RELAY_SEND_TO_DEVICE -> {
            val target = formatCrossDeviceTargetLabel(
                platform = arguments.strArg("target_platform", "targetPlatform"),
                deviceId = arguments.strArg("target_device_id", "targetDeviceId"),
            )
            val ttlLabel = formatRelayTtlHuman(arguments.intArg("ttl_seconds", "ttlSeconds"))
            val text = arguments.rawStrArg("text")
            val path = arguments.strArg("path")
            val fileName = arguments.strArg("filename") ?: path?.substringAfterLast('/')
            val kind = arguments.strArg("kind")?.lowercase(Locale.ROOT)
            val typeLabel = when {
                kind == RelayContract.KIND_IMAGE -> "图片"
                kind == RelayContract.KIND_FILE || path != null -> "文件"
                text != null -> "文本消息"
                else -> "剪贴板内容"
            }
            val fields = buildList {
                add(ToolHumanDetailField("目标设备", target))
                add(ToolHumanDetailField("发送类型", typeLabel))
                if (!fileName.isNullOrBlank()) {
                    add(ToolHumanDetailField("文件名称", fileName))
                }
                add(ToolHumanDetailField("有效期", ttlLabel))
                formatFileSizeHuman(content.longArg("byte_size"))?.let {
                    add(ToolHumanDetailField("大小", it))
                }
            }
            ToolHumanDetailSummary(
                title = cleanTitle,
                statusText = statusText,
                fields = fields,
                contentLabel = if (text != null) "发送内容" else null,
                contentBody = text ?: if (path == null) "当前设备剪贴板里的文字" else null,
                resultSummary = resultSummary,
                isError = isError,
            )
        }

        TOOL_DEVICE_SEND_FILE -> {
            val target = formatCrossDeviceTargetLabel(platform = null, deviceId = arguments.strArg("deviceId"))
            val fileName = content.strArg("name")
                ?: arguments.strArg("path")?.substringAfterLast('/')
                ?: arguments.strArg("attachmentId")
                ?: "文件"
            val fields = buildList {
                add(ToolHumanDetailField("目标设备", target))
                add(ToolHumanDetailField("文件名称", fileName))
                formatFileSizeHuman(content.longArg("sizeBytes"))?.let {
                    add(ToolHumanDetailField("文件大小", it))
                }
            }
            ToolHumanDetailSummary(
                title = cleanTitle,
                statusText = statusText,
                fields = fields,
                resultSummary = resultSummary,
                isError = isError,
            )
        }

        TOOL_HANDOFF_TO_DEVICE -> {
            val kind = CrossDeviceWave2Contract.normalizeHandoffKind(arguments.strArg("kind"))
            val isReturn = kind == CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT
            val target = if (isReturn) "原发起设备与原对话" else formatCrossDeviceTargetLabel(
                platform = null,
                deviceId = arguments.strArg("deviceId"),
                fallback = "已配对设备",
            )
            val scopeText = if (isReturn) {
                "仅带回最近完成的答复与产出文件"
            } else {
                "当前对话的最近消息与附件"
            }
            val pendingTask = arguments.rawStrArg("pendingTask")
            val fields = buildList {
                add(ToolHumanDetailField("目标设备", target))
                add(ToolHumanDetailField("同步范围", scopeText))
                content.intArg("messageCount")?.takeIf { it > 0 }?.let {
                    add(ToolHumanDetailField("同步消息数", "$it 条"))
                }
            }
            ToolHumanDetailSummary(
                title = cleanTitle,
                statusText = statusText,
                fields = fields,
                contentLabel = if (pendingTask != null) "附带说明" else null,
                contentBody = pendingTask,
                resultSummary = resultSummary,
                isError = isError,
            )
        }

        TOOL_DELEGATE_TO -> {
            val target = formatCrossDeviceTargetLabel(platform = arguments.strArg("target"))
            val task = arguments.rawStrArg("task")
            val fields = listOf(
                ToolHumanDetailField("执行位置", target),
                ToolHumanDetailField("发送范围", "仅发送本次任务内容"),
            )
            ToolHumanDetailSummary(
                title = cleanTitle,
                statusText = statusText,
                fields = fields,
                contentLabel = if (task != null) "任务内容" else null,
                contentBody = task,
                resultSummary = resultSummary,
                isError = isError,
            )
        }

        TOOL_DEVICE_CALL -> {
            val target = formatCrossDeviceTargetLabel(platform = null, deviceId = arguments.strArg("deviceId"))
            val remoteTool = arguments.strArg("tool")
            val nestedArgs = arguments?.jsonObjectOrNull?.get("arguments")?.jsonObjectOrNull
            val task = nestedArgs.rawStrArg("task", "text", "prompt")
            val fields = listOf(
                ToolHumanDetailField("目标设备", target),
                ToolHumanDetailField("操作内容", remoteDeviceCallActionLabel(remoteTool)),
            )
            ToolHumanDetailSummary(
                title = cleanTitle,
                statusText = statusText,
                fields = fields,
                contentLabel = if (task != null) "详细说明" else null,
                contentBody = task,
                resultSummary = resultSummary,
                isError = isError,
            )
        }

        TOOL_DEVICE_SCREEN_SNAPSHOT,
        TOOL_DEVICE_SCREEN_RECORD,
        -> {
            val deviceId = arguments.strArg("deviceId")
            val target = if (deviceId == null) "本机虚拟屏" else formatCrossDeviceTargetLabel(null, deviceId)
            val fields = buildList {
                add(ToolHumanDetailField("目标设备", target))
                if (toolName == TOOL_DEVICE_SCREEN_RECORD) {
                    val seconds = arguments.intArg("seconds") ?: DeviceToolContract.DEFAULT_SCREEN_RECORD_SECONDS
                    add(ToolHumanDetailField("录制时长", "$seconds 秒"))
                }
            }
            ToolHumanDetailSummary(
                title = cleanTitle,
                statusText = statusText,
                fields = fields,
                resultSummary = resultSummary,
                isError = isError,
            )
        }

        else -> buildGenericHumanDetail(
            title = cleanTitle,
            statusText = statusText,
            arguments = arguments,
            resultSummary = resultSummary,
            isError = isError,
        )
    }
}

private val SKIPPED_GENERIC_ARG_KEYS = setOf(
    "display_title",
    "displayTitle",
    "__recipe_checkpoint",
    "__recipe_invocation_id",
    "grant_id",
    "run_id",
    "tool_call_id",
    "orchestrationId",
    "stepId",
)

private val GENERIC_FIELD_LABELS = mapOf(
    "目标应用" to "目标应用",
    "动作类型" to "动作类型",
    "操作摘要" to "操作摘要",
    "query" to "查询内容",
    "url" to "网页地址",
    "path" to "文件位置",
    "from" to "原位置",
    "to" to "目标位置",
    "filename" to "文件名称",
    "name" to "名称",
    "title" to "标题",
    "goal" to "目标",
    "command" to "执行命令",
    "target" to "目标",
    "action" to "操作",
    "summary" to "摘要",
    "note" to "备注",
    "reason" to "原因",
)

private fun buildGenericHumanDetail(
    title: String,
    statusText: String?,
    arguments: JsonElement?,
    resultSummary: String?,
    isError: Boolean,
): ToolHumanDetailSummary {
    val masked = arguments?.let { maskSensitiveJson(it) } as? JsonObject
    val fields = mutableListOf<ToolHumanDetailField>()
    var contentBody: String? = null
    var contentLabel: String? = null

    masked?.forEach { (key, value) ->
        if (key in SKIPPED_GENERIC_ARG_KEYS) return@forEach
        val primitive = value as? JsonPrimitive ?: return@forEach
        val text = primitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
        if (key in setOf("text", "content", "body", "task", "message") && contentBody == null) {
            contentLabel = if (key == "task") "任务内容" else "内容"
            contentBody = text
            return@forEach
        }
        val label = GENERIC_FIELD_LABELS[key] ?: return@forEach
        fields += ToolHumanDetailField(label, text.compactPreview(120))
    }

    return ToolHumanDetailSummary(
        title = title,
        statusText = statusText,
        fields = fields,
        contentLabel = contentLabel,
        contentBody = contentBody,
        resultSummary = resultSummary,
        isError = isError,
    )
}

private fun extractHumanResultSummary(
    toolName: String,
    arguments: JsonElement?,
    content: JsonElement?,
    output: List<UIMessagePart>,
    status: AgentToolStatus?,
): String? {
    if (status == AgentToolStatus.WAITING_FOR_PERMISSION) {
        return "等待你确认后继续"
    }
    if (status == AgentToolStatus.RUNNING && content == null && output.isEmpty()) {
        return "正在处理中…"
    }

    val obj = content?.jsonObjectOrNull ?: output
        .filterIsInstance<UIMessagePart.Text>()
        .firstNotNullOfOrNull { part ->
            runCatching { JsonInstant.parseToJsonElement(part.text).jsonObjectOrNull }.getOrNull()
        }

    val errorObj = obj?.get("error")?.jsonObjectOrNull
    val errorMsg = errorObj.strArg("message")
        ?: obj.strArg("error")?.takeUnless { RAW_IDENTIFIER_PATTERN.matches(it) }
    val rawMessage = obj.strArg("message")
    val detailText = obj.strArg("detailText", "summary", "answer")

    if (status == AgentToolStatus.CANCELLED) {
        val reason = rawMessage?.substringAfter("Reason:", missingDelimiterValue = "")?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("No reason provided", ignoreCase = true) }
        return if (reason != null) "已取消（$reason）" else "已取消本次操作"
    }

    if (status == AgentToolStatus.FAILED || status == AgentToolStatus.TIMED_OUT) {
        val reason = errorMsg
            ?: rawMessage?.takeUnless { it.startsWith("{") || it.startsWith("[") }
            ?: if (status == AgentToolStatus.TIMED_OUT) "操作超时，对方未及时响应" else "未能完成这次操作"
        return reason
    }

    if (obj != null) {
        when (toolName) {
            TOOL_SEND_TO_DEVICE -> {
                if (obj.strArg("roundtripId") != null || obj.strArg("handoffId") != null) {
                    val target = obj.strArg("targetDeviceName")
                        ?: formatCrossDeviceTargetLabel(null, arguments.strArg("deviceId"), fallback = "对方设备")
                    return "已发给 $target，等待对方回复后自动带回"
                }
            }
            TOOL_RELAY_SEND_TO_DEVICE -> {
                if (obj.strArg("status") == "sent") {
                    val target = formatCrossDeviceTargetLabel(
                        platform = obj.strArg("target_platform") ?: arguments.strArg("target_platform", "targetPlatform"),
                        deviceId = obj.strArg("target_device_id") ?: arguments.strArg("target_device_id", "targetDeviceId"),
                    )
                    return "已成功发送到 $target"
                }
            }
            TOOL_DEVICE_SEND_FILE -> {
                val fileName = obj.strArg("name")
                if (!fileName.isNullOrBlank()) {
                    return "文件「$fileName」已发出"
                }
            }
            TOOL_HANDOFF_TO_DEVICE -> {
                val count = obj.intArg("messageCount")
                if (obj.strArg("handoffId") != null) {
                    return if (count != null && count > 0) "已接力到目标设备（同步 $count 条消息）" else "已接力到目标设备"
                }
            }
            TOOL_RELAY_LIST_INBOX -> {
                val count = obj.intArg("count")
                if (count != null) {
                    return if (count == 0) "收件箱里暂时没有新内容" else "共查到 $count 条跨端内容"
                }
            }
        }
        if (!detailText.isNullOrBlank()) return detailText
        if (!rawMessage.isNullOrBlank() && !rawMessage.startsWith("{") && !rawMessage.startsWith("[")) {
            return rawMessage
        }
        val nestedResult = obj["result"]?.jsonObjectOrNull
        nestedResult.strArg("summary", "text", "message")?.let { return it }
    }

    val plainText = output
        .filterIsInstance<UIMessagePart.Text>()
        .map { it.text.trim() }
        .firstOrNull { text ->
            text.isNotEmpty() && !text.startsWith("{") && !text.startsWith("[")
        }
    if (!plainText.isNullOrBlank()) {
        return plainText.compactPreview(200)
    }

    return when (status) {
        AgentToolStatus.SUCCEEDED -> "已完成"
        AgentToolStatus.INTERRUPTED -> "操作已暂停"
        AgentToolStatus.UNKNOWN -> "已发出请求，等待确认结果"
        else -> null
    }
}
