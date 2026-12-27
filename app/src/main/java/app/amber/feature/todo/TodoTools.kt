package app.amber.feature.todo

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.feature.plugin.safePluginText
import app.amber.ai.ui.UIMessagePart
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

const val TODO_ADD_TOOL_NAME = "todo_add"
const val TODO_COMPLETE_TOOL_NAME = "todo_complete"
const val TODO_LIST_TOOL_NAME = "todo_list"

val PERSONAL_TODO_TOOL_NAMES: Set<String> = setOf(
    TODO_ADD_TOOL_NAME,
    TODO_COMPLETE_TOOL_NAME,
    TODO_LIST_TOOL_NAME,
)

/**
 * Resident, approval-free local tools (`todo_add`, `todo_complete`, `todo_list`) letting the agent
 * maintain the user's Tasks action inbox and recent recap with clean human-readable titles.
 */
fun createPersonalTodoTools(
    todoStore: PersonalTodoStore,
    conversationId: Uuid? = null,
    sourceLabelProvider: () -> String? = { null },
): List<Tool> = listOf(
    createTodoAddTool(
        todoStore = todoStore,
        conversationId = conversationId,
        sourceLabelProvider = sourceLabelProvider,
    ),
    createTodoCompleteTool(todoStore = todoStore),
    createTodoListTool(todoStore = todoStore),
)

private fun createTodoAddTool(
    todoStore: PersonalTodoStore,
    conversationId: Uuid?,
    sourceLabelProvider: () -> String?,
): Tool = Tool(
    name = TODO_ADD_TOOL_NAME,
    description = "Record a clear, human-readable item in the user's Tasks inbox: a delegated/pending to-do (kind=\"todo\"), an overlooked follow-up or proactive suggestion (kind=\"suggested\"), or a newly completed substantial task for recap (kind=\"done\" with result_summary).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Concise, human-readable summary title (e.g. 核对 GTA VI 发售日并整理历代发售表). Never use raw placeholders like 生成回复 or UUIDs.")
                })
                put("note", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional short context, key details, or why this suggestion is worth doing.")
                })
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("todo"))
                        add(kotlinx.serialization.json.JsonPrimitive("suggested"))
                        add(kotlinx.serialization.json.JsonPrimitive("done"))
                    })
                    put("description", "Item bucket: \"todo\" (default, active task), \"suggested\" (overlooked follow-up or worthwhile next action), or \"done\" (substantial task just completed, filed into recent recap).")
                })
                put("result_summary", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional one-line outcome summary when kind=\"done\" so the user can recall what was accomplished at a glance.")
                })
                put("pinned", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Optional. Pin urgent or high-priority items to the top. Defaults to false.")
                })
            },
            required = listOf("title"),
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    systemPrompt = { _, _ ->
        """
        Tasks inbox & recap (`todo_add` / `todo_complete` / `todo_list`):
        - Use distilled, natural human-readable titles (never raw placeholders or IDs).
        - Record with `todo_add(kind="todo")` when the user delegates a concrete task or asks to track/follow up on something; call `todo_complete(..., result_summary=...)` once finished.
        - When you finish a substantial multi-step task directly in chat, you may file a brief recap via `todo_add(kind="done", title=..., result_summary=...)`.
        - When you spot a genuinely overlooked follow-up or high-value next action from conversation or memory, surface it via `todo_add(kind="suggested", title=..., note=...)`.
        - Never record casual chit-chat or trivial greetings.
        """.trimIndent()
    },
    execute = { input ->
        val obj = runCatching { input.jsonObject }.getOrNull()
        val title = obj?.get("title")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isEmpty()) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "invalid_arguments")
                put("message", "添加待办需要提供非空的清晰人话 title。")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }
        val note = obj?.get("note")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawKind = obj?.get("kind")?.jsonPrimitive?.contentOrNull
        val kind = if (rawKind.isNullOrBlank()) {
            PersonalTodoKind.TODO
        } else {
            PersonalTodoKind.parse(rawKind) ?: run {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "invalid_kind")
                    put("message", "kind 仅支持 todo、suggested 或 done。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }
        }
        val resultSummary = (obj?.get("result_summary") ?: obj?.get("resultSummary"))
            ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val pinned = obj?.get("pinned")?.jsonPrimitive?.let {
            it.booleanOrNull ?: it.contentOrNull?.equals("true", ignoreCase = true)
        } ?: false

        val created = try {
            todoStore.add(
                title = title,
                note = note,
                kind = kind,
                resultSummary = resultSummary,
                pinned = pinned,
                conversationId = conversationId?.toString(),
                sourceLabel = sourceLabelProvider()?.trim()?.takeIf { it.isNotEmpty() },
            )
        } catch (error: Exception) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "storage_error")
                put("message", error.message ?: "未能保存该待办事项。")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val payload = buildJsonObject {
            put("ok", true)
            put("status", if (created.isDoneBucket) "recorded_done" else "added")
            put("todo", created.toToolJson())
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private fun createTodoCompleteTool(
    todoStore: PersonalTodoStore,
): Tool = Tool(
    name = TODO_COMPLETE_TOOL_NAME,
    description = "Mark an existing to-do item as completed (with an optional one-line result_summary for recap) or reopen it by setting completed=false.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact todo id returned by todo_add or todo_list.")
                })
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Todo title (exact or keyword match) when id is not handy.")
                })
                put("completed", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Defaults to true. Set false to reopen a completed item.")
                })
                put("result_summary", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional concise outcome summary shown in the recent recap.")
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    execute = { input ->
        val obj = runCatching { input.jsonObject }.getOrNull()
        val id = obj?.get("id")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val title = obj?.get("title")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (id == null && title == null) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "invalid_arguments")
                put("message", "请提供待办的 id 或 title。")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }
        val completed = obj?.get("completed")?.jsonPrimitive?.let {
            it.booleanOrNull ?: it.contentOrNull?.equals("true", ignoreCase = true)
        } ?: true
        val resultSummary = (obj?.get("result_summary") ?: obj?.get("resultSummary"))
            ?.jsonPrimitive?.contentOrNull?.trim()

        val updated = try {
            todoStore.completeByQuery(
                id = id,
                title = title,
                completed = completed,
                resultSummary = resultSummary,
            )
        } catch (error: Exception) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "storage_error")
                put("message", error.message ?: "更新待办状态失败。")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        if (updated == null) {
            val payload = buildJsonObject {
                put("ok", false)
                put("error", "not_found")
                put("message", "未找到匹配的待办事项，请先调用 todo_list 核对。")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val payload = buildJsonObject {
            put("ok", true)
            put("status", if (updated.isDoneBucket) "completed" else "reopened")
            put("todo", updated.toToolJson())
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private fun createTodoListTool(
    todoStore: PersonalTodoStore,
): Tool = Tool(
    name = TODO_LIST_TOOL_NAME,
    description = "List items in the user's Tasks inbox (active to-dos, suggestions, and optionally recently completed recap items).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("include_completed", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Optional. Include completed recap items. Defaults to false.")
                })
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional filter: \"todo\", \"suggested\", \"done\", or \"all\".")
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    execute = { input ->
        val obj = runCatching { input.jsonObject }.getOrNull()
        val includeCompleted = (obj?.get("include_completed") ?: obj?.get("includeCompleted"))
            ?.jsonPrimitive?.let {
                it.booleanOrNull ?: it.contentOrNull?.equals("true", ignoreCase = true)
            } ?: false
        val kindFilterRaw = obj?.get("kind")?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        val kindFilter = kindFilterRaw?.takeIf { it.isNotEmpty() && it != "all" }?.let(PersonalTodoKind::parse)

        val all = todoStore.list().filterNot { it.archived }
        val filtered = all
            .filter { item ->
                when (kindFilter) {
                    PersonalTodoKind.TODO -> !item.isDoneBucket && item.kind == PersonalTodoKind.TODO
                    PersonalTodoKind.SUGGESTED -> !item.isDoneBucket && item.kind == PersonalTodoKind.SUGGESTED
                    PersonalTodoKind.DONE -> item.isDoneBucket
                    null -> includeCompleted || !item.isDoneBucket
                }
            }
            .sortedWith(
                compareByDescending<PersonalTodoItem> { it.pinned }
                    .thenByDescending { it.updatedAtMs },
            )

        val payload = buildJsonObject {
            put("ok", true)
            put("status", "ok")
            put("active_todo_count", all.count { !it.isDoneBucket && it.kind == PersonalTodoKind.TODO })
            put("suggested_count", all.count { !it.isDoneBucket && it.kind == PersonalTodoKind.SUGGESTED })
            put("completed_count", all.count { it.isDoneBucket })
            put("todos", buildJsonArray {
                filtered.forEach { add(it.toToolJson()) }
            })
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private fun PersonalTodoItem.toToolJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("title", safePluginText(title))
    if (note.isNotEmpty()) put("note", safePluginText(note))
    put("kind", if (isDoneBucket) PersonalTodoKind.DONE.wireValue else kind.wireValue)
    put("completed", isDoneBucket)
    put("pinned", pinned)
    if (resultSummary.isNotEmpty()) put("result_summary", safePluginText(resultSummary))
    put("created_at_ms", createdAtMs)
    put("updated_at_ms", updatedAtMs)
    completedAtMs?.let { put("completed_at_ms", it) }
    sourceLabel?.let { put("source_label", safePluginText(it)) }
}
