package app.amber.feature.voice

import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isVoiceCallTranscript
import kotlinx.datetime.toLocalDateTime
import app.amber.core.model.MessageNode
import app.amber.core.model.toMessageNode
import app.amber.feature.tools.TOOL_SEND_TO_CHAT
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

internal const val VOICE_SEND_DESCRIPTION = "在语音通话期间，将查到的资料、链接、代码、表格、清单或任何需要用户在屏幕上查看/保存的完整内容真实发送到主对话流中，立即可见。只有收到 visible=true 的成功回执后才告知用户已发到对话里，失败时如实说明，不要口头念出裸网址或 Markdown 符号。"

internal fun voiceChatProperties(type: String) = buildJsonObject {
    fun field(description: String) = buildJsonObject {
        put("type", type)
        put("description", description)
    }
    put("content", field("要发到主对话流的完整内容（支持 Markdown、链接、代码、表格、清单等）。"))
    put("title", field("简短标题"))
}

internal fun voiceChatReceipt(status: String, id: Uuid? = null) = buildJsonObject {
    put("ok", id != null)
    put("visible", id != null)
    put("status", status)
    if (id != null) put("message_id", id.toString())
}

private fun JsonObject?.text(key: String) =
    (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

/** Captured by the task at submission, including when its tools are rebuilt after a pause. */
internal class VoiceChatDelivery(
    val conversationId: Uuid,
    private val append: suspend (MessageNode, Set<Uuid>, () -> Boolean) -> Boolean,
) {
    fun isCurrent() = VoiceCallRuntimeRegistry.deliveryFor(conversationId) === this

    suspend fun send(
        args: JsonObject?,
        ownedIds: Set<Uuid> = emptySet(),
        active: () -> Boolean = { true },
    ): JsonObject {
        fun current() = isCurrent() && active()
        if (!current()) return voiceChatReceipt("call_expired")
        val content = args.text("content").orEmpty()
        if (content.isBlank()) return voiceChatReceipt("invalid_content")
        val title = args.text("title")
        if (args?.containsKey("title") == true && title == null) return voiceChatReceipt("invalid_title")
        val body = if (title.isNullOrEmpty()) content else "**$title**\n\n$content"
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(body)))
        val inserted = try {
            append(message.toMessageNode(), ownedIds, ::current)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        return when {
            !current() -> voiceChatReceipt("call_expired")
            !inserted -> voiceChatReceipt("save_failed")
            else -> voiceChatReceipt("sent", message.id)
        }
    }

    fun tool(ownedIds: Set<Uuid>) = Tool(
        name = TOOL_SEND_TO_CHAT,
        description = VOICE_SEND_DESCRIPTION,
        parameters = { InputSchema.Obj(voiceChatProperties("string"), required = listOf("content")) },
        execute = { listOf(UIMessagePart.Text(send(it as? JsonObject, ownedIds).toString())) },
    )
}

internal fun UIMessagePart.Tool.voiceChatMessageId(): Uuid? {
    if (toolName != TOOL_SEND_TO_CHAT || !isExecuted) return null
    val raw = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text ?: return null
    return runCatching {
        val result = Json.parseToJsonElement(raw) as JsonObject
        if (result["visible"] != JsonPrimitive(true) || result["ok"] != JsonPrimitive(true)) return null
        Uuid.parse(result.text("message_id") ?: return null)
    }.getOrNull()
}

internal fun List<MessageNode>.insertDelivery(node: MessageNode, ownedIds: Set<Uuid>): List<MessageNode> {
    if (ownedIds.isEmpty()) return this + node
    val before = indexOfLast { it.currentMessage.role == MessageRole.ASSISTANT && it.currentMessage.id in ownedIds }
    return if (before < 0) this + node else toMutableList().apply { add(before, node) }
}

/** Only a persisted receipt in this assistant turn can suppress an exact replay. */
internal fun List<MessageNode>.finishVoiceDelivery(owned: Set<Uuid>): List<MessageNode> {
    val assistants = map { it.currentMessage }.filter { it.role == MessageRole.ASSISTANT && it.id in owned && !it.isVoiceCallTranscript }
    val last = assistants.lastOrNull() ?: return this
    val sent = assistants.flatMap { it.getTools() }.mapNotNull { tool ->
        val id = tool.voiceChatMessageId() ?: return@mapNotNull null
        val node = firstOrNull { it.currentMessage.id == id } ?: return@mapNotNull null
        val body = node.currentMessage.toText().trim()
        val content = (tool.inputAsJson() as? JsonObject).text("content")
        listOfNotNull(body, content)
    }.flatten()
    val cut = last.parts.indexOfLast { it is UIMessagePart.Tool } + 1
    val tail = last.parts.drop(cut)
    val echo = tail.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()
    val duplicate = echo.isNotEmpty() && echo in sent && tail.all { it is UIMessagePart.Text }
    val parts = if (duplicate) last.parts.take(cut) else last.parts
    val finished = last.copy(
        parts = parts,
        finishedAt = last.finishedAt ?: kotlin.time.Clock.System.now().toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()),
    )
    return mapNotNull { node ->
        when {
            node.currentMessage.id != last.id -> node
            duplicate && parts.isEmpty() && node.messages.size == 1 -> null
            else -> node.copy(messages = node.messages.map { if (it.id == last.id) finished else it })
        }
    }
}
