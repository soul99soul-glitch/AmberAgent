package app.amber.core.ai.tools

import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEphemeralInterjectionMessage
import app.amber.ai.ui.isVoiceCallSummary
import app.amber.core.model.Conversation
import app.amber.feature.ui.pages.chat.ChatReplyDraft
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

internal const val QUOTE_REPLY_TOOL_NAME = "quote_reply"

/** Owned by one resolved turn. Numbers stay stable across provider rounds and context trimming. */
internal class TurnQuotes(
    private val conversationId: Uuid,
    history: List<UIMessage>,
    private val current: () -> Conversation,
) {
    private val numbers = history.asReversed().asSequence().filter {
        (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT) &&
            !it.isEphemeralInterjectionMessage && !it.isVoiceCallSummary &&
            it.parts.any { part -> part is UIMessagePart.Text && part.text.isNotBlank() }
    }.take(24).mapIndexed { index, message -> message.id to (index + 1).toString() }.toMap()
    private var visible = emptyMap<String, Uuid>()
    private var pending: MessageReplyTo? = null
    private val bound = mutableMapOf<Uuid, MessageReplyTo>()

    @Synchronized
    fun project(messages: List<UIMessage>): List<UIMessage> {
        val targets = mutableMapOf<String, Uuid>()
        val result = messages.map { message ->
            val number = numbers[message.id] ?: return@map message
            val index = message.parts.indexOfFirst { it is UIMessagePart.Text && it.text.isNotBlank() }
            if (index < 0) return@map message
            targets[number] = message.id
            val part = message.parts[index] as UIMessagePart.Text
            message.copy(parts = message.parts.toMutableList().apply {
                this[index] = part.copy(text = "[message_id=$number] ${part.text}")
            })
        }
        visible = targets
        return result
    }

    @Synchronized
    fun target(number: String): Uuid? = visible[number]

    @Synchronized
    private fun select(number: String?): Boolean {
        val id = visible[number] ?: return false
        val conversation = current().takeIf { it.id == conversationId } ?: return false
        val message = conversation.currentMessages.lastOrNull { it.id == id } ?: return false
        if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return false
        pending = ChatReplyDraft.fromMessage(conversationId.toString(), message).replyTo
        return true
    }

    val tool = Tool(
        name = QUOTE_REPLY_TOOL_NAME,
        description = "用 [message_id=短号] 引用本会话一条用户或助手消息，随后正常回答。回到较早话题、多问并行或引用原话更清楚时才用，顺接上一句不用，不要每条都引。",
        parameters = {
            InputSchema.Obj(buildJsonObject {
                put("message_id", buildJsonObject { put("type", "string") })
            }, required = listOf("message_id"))
        },
        execute = { input ->
            val number = ((input as? JsonObject)?.get("message_id") as? JsonPrimitive)?.content
            val ok = select(number)
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", ok)
                if (!ok) put("error", "message_not_found")
            }.toString()))
        },
    )

    @Synchronized
    fun attach(messages: List<UIMessage>, existing: Set<Uuid>): List<UIMessage> {
        if (pending == null && bound.isEmpty()) return messages
        val tail = messages.lastOrNull()
        if (pending != null && tail != null && tail.role == MessageRole.ASSISTANT &&
            tail.id !in existing && tail.id !in bound && tail.replyTo == null &&
            !tail.isEphemeralInterjectionMessage && tail.parts.lastOrNull().let { it is UIMessagePart.Text && it.text.isNotBlank() }
        ) {
            bound[tail.id] = checkNotNull(pending)
            pending = null
        }
        return messages.map { message ->
            val reply = bound[message.id] ?: return@map message
            message.copy(replyTo = reply)
        }
    }
}
