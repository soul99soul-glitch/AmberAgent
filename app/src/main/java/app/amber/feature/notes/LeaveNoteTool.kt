package app.amber.feature.notes

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import kotlin.uuid.Uuid
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val LEAVE_NOTE_TOOL_NAME = "leave_note"

data class NoteAuthorDescriptor(
    val botId: String? = null,
    val name: String = "Amber",
    val avatarEmoji: String? = null,
    val isMainPersona: Boolean = true,
)

/**
 * Resident, approval-free tool letting the main persona or a specialist bot post a warm,
 * human-readable sticky note onto the user's "动态" wall when they finish researching something,
 * uncover an overlooked detail, or have a worthwhile discovery.
 */
fun createLeaveNoteTool(
    notesStore: AgentNotesStore,
    conversationId: Uuid? = null,
    authorDescriptorProvider: () -> NoteAuthorDescriptor = { NoteAuthorDescriptor() },
): Tool = Tool(
    name = LEAVE_NOTE_TOOL_NAME,
    description = "Leave a warm, human-readable sticky note on the user's Notes wall (动态) when you finish a meaningful finding, spot an overlooked detail, or want to leave a concise briefing they can revisit later.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Short, natural human-readable headline for the note (e.g. 本周餐饮预算超支提醒, GTA VI 发售信息已核对).")
                })
                put("body", buildJsonObject {
                    put("type", "string")
                    put("description", "Concise, warm, plain-language note content with key takeaways. Avoid raw logs, JSON, or UUIDs.")
                })
            },
            required = listOf("title", "body"),
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    systemPrompt = { _, _ ->
        """
        Notes wall (`leave_note`):
        - When you uncover a useful discovery, finish researching something worth revisiting, or spot an overlooked item, you may call `leave_note(title, body)` to post a crisp human-readable note on the user's "动态" wall.
        - Keep the tone natural and concise; never post raw logs, internal IDs, or routine chit-chat.
        """.trimIndent()
    },
    execute = { input ->
        val obj = runCatching { input.jsonObject }.getOrNull()
        val title = obj?.get("title")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val body = obj?.get("body")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isEmpty() || body.isEmpty()) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "invalid_arguments")
                put("message", "留便签需要提供非空的 title 和 body。")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }
        val author = authorDescriptorProvider()
        val created = try {
            notesStore.add(
                title = title,
                body = body,
                authorBotId = author.botId,
                authorName = author.name,
                authorAvatarEmoji = author.avatarEmoji,
                isMainPersona = author.isMainPersona,
                conversationId = conversationId?.toString(),
                sourceKind = AgentNoteSourceKind.BOT_NOTE,
            )
        } catch (error: Exception) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "storage_error")
                put("message", error.message ?: "保存便签失败。")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val payload = buildJsonObject {
            put("ok", true)
            put("status", "posted")
            put("note", buildJsonObject {
                put("id", created.id)
                put("title", created.title)
                put("body", created.body)
                put("author_name", created.authorName)
                put("is_main_persona", created.isMainPersona)
                put("created_at_ms", created.createdAtMs)
            })
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
