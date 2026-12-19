package app.amber.feature.tools

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isVoiceCallTranscript
import app.amber.core.ai.toolOutputIsFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Only the persisted anchor of a local voice task can propose a call. Never consume ASR events. */
internal class VoiceScreenCommand private constructor(
    private val anchor: UIMessage,
    val tool: String,
    private val args: JsonObject,
    private val label: String = "",
    val owner: String? = null,
) {
    fun round(messages: List<UIMessage>): UIMessage? {
        val index = messages.indexOfLast { it.id == anchor.id }
        if (index < 0 || messages[index].parts != anchor.parts) return null
        if (index == messages.lastIndex) {
            return UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Tool("voice_${anchor.id}", tool, args.toString()),
            ))
        }
        // Only the single settled call of this exact task can replace a summary round.
        if (index + 1 != messages.lastIndex || messages.last().role != MessageRole.ASSISTANT) return null
        val call = messages.last().parts.singleOrNull() as? UIMessagePart.Tool ?: return null
        if (call.toolCallId != "voice_${anchor.id}" || call.toolName != tool || call.inputAsJson() != args ||
            call.approvalState !in listOf(ToolApprovalState.Auto, ToolApprovalState.Approved) ||
            toolOutputIsFailure(call.output)
        ) return null
        val text = (call.output.singleOrNull() as? UIMessagePart.Text)?.text ?: return null
        val result = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        if ("error" in result || "reason" in result || result["success"] == JsonPrimitive(false)) return null
        val reply = when {
            tool == "screen_open_app" && result["status"] == JsonPrimitive("opened") &&
                result["display_mode"] == JsonPrimitive("virtual") && result["package_name"] == args["package_name"] &&
                ((result["display_id"] as? JsonPrimitive)?.intOrNull ?: 0) > 0 ->
                "已在虚拟屏打开$label。"
            tool == "screen_back" && "status" !in result && result["success"] == JsonPrimitive(true) &&
                result["display_id"] == args["display_id"] && result["generation"] == args["generation"] ->
                when {
                    result["atRoot"] == JsonPrimitive(true) -> "虚拟屏已在应用首页。"
                    result["page_changed"] == JsonPrimitive(true) -> "虚拟屏已执行返回，页面已变化。"
                    else -> return null
                }
            else -> return null
        }
        return UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(reply)))
    }

    companion object {
        private val open = Regex("""(?:打开|启动) *([\p{L}\p{N}]{1,16})""")
        private val excluded = Regex(
            "别|不要|不用|取消|算了|还是|可能|也许|要不|吗|嘛|呢|吧|么|然后|再|并且|发消息|发送|转账|支付|付款|删除|下单|购买|授权|密码|验证码|云端|电脑|主屏|mac|iphone|ipad|windows|pay|delete|send",
            RegexOption.IGNORE_CASE,
        )

        fun parse(
            anchor: UIMessage,
            apps: () -> List<Pair<String, String>>,
            allowed: List<String>,
            active: () -> VirtualTarget?,
        ): VoiceScreenCommand? {
            if (anchor.role != MessageRole.USER || anchor.isVoiceCallTranscript) return null
            val text = (anchor.parts.singleOrNull() as? UIMessagePart.Text)?.text?.trim()?.removeSuffix("。") ?: return null
            if (text == "返回") {
                val target = active() ?: return null
                if (target.pkg !in allowed || target.display <= 0 || target.generation <= 0) return null
                return VoiceScreenCommand(anchor, "screen_back",
                    buildJsonObject {
                        put("display_mode", "virtual")
                        put("display_id", target.display)
                        put("generation", target.generation)
                    }, owner = target.owner)
            }
            val name = open.matchEntire(text)?.groupValues?.get(1) ?: return null
            if (excluded.containsMatchIn(name)) return null
            val (pkg, label) = apps().singleOrNull { it.second.equals(name, ignoreCase = true) } ?: return null
            if (pkg !in allowed) return null
            return VoiceScreenCommand(anchor, "screen_open_app", buildJsonObject {
                put("package_name", pkg)
                put("display_mode", "virtual")
            }, label)
        }
    }
}

internal data class VirtualTarget(val owner: String, val pkg: String, val display: Int, val generation: Long)
