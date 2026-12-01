package app.amber.feature.voice

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.VOICE_CALL_TOOL_NAME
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
