package app.amber.core.ai.tools

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.MESSAGE_REACTION_WHITELIST
import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.LocalMessageReactionResult
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val REACT_TO_MESSAGE_TOOL_NAME = "react_to_message"

/**
 * Resident, approval-free local tool allowing the main conversation agent to attach or remove
 * a lightweight emoji reaction on a user message bubble (matching the cloud reaction whitelist).
 */
fun createMessageReactionTool(
    applyReaction: suspend (targetMessageId: String?, emoji: String?) -> LocalMessageReactionResult,
): Tool = Tool(
    name = REACT_TO_MESSAGE_TOOL_NAME,
    description = """
        Attach or remove a compact emoji reaction (tapback / 贴表情 / 给消息点心) on a user message bubble in this conversation.
        Allowed emojis: 👍, 🫶, 🎉, ❤️. Pass an empty string or omit `emoji` to remove your reaction.
        Omit `message_id` to react directly to the user's latest message.
        Use sparingly and naturally—only for genuine warmth, praise, celebration, or when the user asks; do not spam reactions on ordinary turns.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("emoji", buildJsonObject {
                    put("type", "string")
                    put("description", "Emoji reaction to set (👍, 🫶, 🎉, ❤️), or empty string to remove your current reaction.")
                })
                put("message_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional target message ID. Omit to react to the user's latest message in this conversation.")
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    execute = { input ->
        val obj = runCatching { input.jsonObject }.getOrNull()
        val rawEmoji = obj?.get("emoji")?.jsonPrimitive?.contentOrNull?.trim()
        val emoji = rawEmoji?.takeIf { it.isNotEmpty() }
        val targetMessageId = (
            obj?.get("message_id")?.jsonPrimitive?.contentOrNull
                ?: obj?.get("messageId")?.jsonPrimitive?.contentOrNull
            )?.trim()?.takeIf { it.isNotEmpty() }

        if (emoji != null && emoji !in MESSAGE_REACTION_WHITELIST) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "unsupported_emoji")
                put("emoji", emoji)
                put("allowed_emojis", buildJsonArray {
                    MESSAGE_REACTION_WHITELIST.forEach { add(it) }
                })
            }
            listOf(UIMessagePart.Text(payload.toString()))
        } else {
            val result = applyReaction(targetMessageId, emoji)
            val payload = buildJsonObject {
                put("ok", result.applied)
                if (!result.applied) {
                    put("error", "message_not_found")
                } else {
                    put("action", if (result.emoji != null) "set" else "removed")
                    result.emoji?.let { put("emoji", it) }
                    result.messageId?.let { put("message_id", it) }
                    put("changed", result.changed)
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    },
)
