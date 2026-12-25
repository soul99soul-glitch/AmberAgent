package app.amber.feature.chat.impl

import app.amber.feature.macgateway.DeviceCapabilitiesSnapshot
import app.amber.feature.tools.SEND_VOICE_MESSAGE
import app.amber.feature.tools.TOOL_DELEGATE_TO
import app.amber.feature.tools.TOOL_DEVICE_CALL
import app.amber.feature.tools.TOOL_DEVICE_LIST
import app.amber.feature.tools.TOOL_SEND_TO_DEVICE

/** A per-request hint. Neither remote names nor remote tool descriptions are instructions. */
internal fun chatTurnGuidance(
    tools: Set<String>,
    cloudOnline: Boolean,
    peers: List<DeviceCapabilitiesSnapshot>,
    facts: String?,
): String = buildList {
    add("像在持续交谈一样，先照顾用户眼前的事。若前面有没说完的事或值得追问的新进展，可以自然接着说；用户忙、已换话题或不想继续时就放下，不必每次都追问。")
    if (SEND_VOICE_MESSAGE in tools) {
        add("按用户偏好和场合选择文字或 send_voice_message。需要查阅、复制或不便听时用文字，适合听时可以发简短语音；已成功送达的内容不重复。")
    }
    if (cloudOnline && TOOL_DELEGATE_TO in tools) {
        add("公开的长时调研可交给云端 delegate_to(target=\"cloud\")，结果回原对话。先在本机做时可用 ifBackgroundExpires=true 预留公开目标，未实际交接前不要说已派发。")
    }
    if (TOOL_DEVICE_LIST in tools && TOOL_DEVICE_CALL in tools && peers.isNotEmpty()) {
        val platforms = peers.map { it.platform.lowercase() }
        if (platforms.any { it == "mac" || it == "macos" }) add("Mac 适合本地文件、代码和重型桌面任务。")
        add("手机适合随手记和手机操控。先用 device_list 核对在线设备及权限，device_call 只调用已声明的能力。")
        if (cloudOnline && peers.any { it.live } && TOOL_SEND_TO_DEVICE in tools) add("用 send_to_device 将任务交给在线的对方 Agent。")
    }
    if (TOOL_DEVICE_CALL in tools || TOOL_DELEGATE_TO in tools) {
        add("尊重用户指定的设备，只传获准的必要信息，私密本机数据不上云，遵守原有审批。")
    }
    facts?.let(::add)
}.joinToString("\n")
