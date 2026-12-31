package app.amber.feature.voice

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.VOICE_CALL_TOOL_NAME
import app.amber.feature.tools.VOICE_COMPANION_TOOLS
import app.amber.feature.tools.SET_VOICE_COMPANION
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal fun createVoiceCallTool(
    executeAction: suspend (action: String, immediate: Boolean) -> JsonObject,
) = Tool(
    name = VOICE_CALL_TOOL_NAME,
    description = """
        Control the Amber voice call in this conversation. Call start only when the user explicitly
        requests or agrees to a voice call. Start opens the call in the foreground or posts an invitation
        when Amber is in the background. Use status to inspect the call and microphone permission.
        When the user wants to hang up, call end. In standard voice mode, give a short natural goodbye in the reply.
        By default end waits for playback. Use immediate only if the user wants to disconnect at once.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putJsonObject("action") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add("start")
                        add("end")
                        add("status")
                    }
                }
                putJsonObject("reason") {
                    put("type", "string")
                    put("description", "Optional brief reason for the action.")
                }
                putJsonObject("immediate") {
                    put("type", "boolean")
                    put("default", false)
                    put("description", "For end only. Hang up without waiting for playback.")
                }
            },
            required = listOf("action"),
        )
    },
    execute = { input ->
        val args = input as? JsonObject
        val action = (args?.get("action") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val immediate = args?.get("immediate")
        val immediateValue = immediate as? JsonPrimitive
        val reason = args?.get("reason")
        val result = when {
            action !in setOf("start", "end", "status") -> voiceCallResult("invalid_action", ok = false)
            reason != null && (reason as? JsonPrimitive)?.isString != true ->
                voiceCallResult("invalid_reason", ok = false)
            immediate != null && (immediateValue == null || immediateValue.isString || immediateValue.booleanOrNull == null) ->
                voiceCallResult("invalid_immediate", ok = false)
            else -> executeAction(checkNotNull(action), immediateValue?.booleanOrNull == true)
        }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

internal fun companionDescription(name: String) = if (name == SET_VOICE_COMPANION)
    "用户想有人陪着聊或希望你主动带话题时开启陪聊。enabled=true 开启或续时，首次默认 30 分钟。已开启时仅调频或预约请省略 durationMinutes，不加时。传时长则累加，旧调用不传节奏仍续 30 分钟。false 关闭但不挂断。contextHint 可记下话题。以 supportsTimedPrompt 为准。"
else "查询通话中的陪聊状态、剩余分钟数、接话频率、单次预约、定时发声能力和话题。"

internal fun companionProperties(name: String, gemini: Boolean = false) = buildJsonObject {
    if (name == SET_VOICE_COMPANION) {
        putJsonObject("enabled") { put("type", if (gemini) "BOOLEAN" else "boolean") }
        putJsonObject("durationMinutes") {
            put("type", if (gemini) "INTEGER" else "integer")
            put("minimum", 1)
        }
        putJsonObject("intervalSeconds") {
            put("type", if (gemini) "INTEGER" else "integer")
            put("description", "按用户偏好与话题调整主动接话的空闲秒数，默认 10，5–3600，0 安静陪伴。单独调整会取消旧预约。")
        }
        putJsonObject("nextInSeconds") {
            put("type", if (gemini) "INTEGER" else "integer")
            put("minimum", 5)
            put("description", "单次预约，至少 5 秒后主动一次，之后恢复常态。超过陪聊截止需另行续时。")
        }
        putJsonObject("interval_seconds") {
            put("type", if (gemini) "INTEGER" else "integer")
            put("description", "intervalSeconds 的别名，二选一。")
        }
        putJsonObject("next_in_seconds") {
            put("type", if (gemini) "INTEGER" else "integer")
            put("description", "nextInSeconds 的别名，二选一。")
        }
        putJsonObject("contextHint") { put("type", if (gemini) "STRING" else "string") }
    }
}

internal fun createCompanionTools(executeAction: suspend (String, JsonObject?) -> JsonObject) =
    VOICE_COMPANION_TOOLS.map { name ->
        Tool(
            name = name,
            description = companionDescription(name),
            parameters = {
                InputSchema.Obj(
                    properties = companionProperties(name),
                    required = if (name == SET_VOICE_COMPANION) listOf("enabled") else emptyList(),
                )
            },
            execute = { args -> listOf(UIMessagePart.Text(executeAction(name, args as? JsonObject).toString())) },
        )
    }
