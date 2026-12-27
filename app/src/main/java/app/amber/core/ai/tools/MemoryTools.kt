package app.amber.core.ai.tools

import app.amber.core.memory.store.MemoryToolChange
import app.amber.core.memory.store.MemoryToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.MemoryCasDeleteResult
import app.amber.core.memory.store.MemoryCasUpdateResult
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.memory.store.MemoryStaleException
import app.amber.core.model.AssistantMemory
import app.amber.core.utils.toLocalString
import app.amber.feature.runtime.ApprovalHistoryEntry
import app.amber.feature.runtime.CasAudit
import app.amber.feature.runtime.ContentDigest
import java.time.LocalDate
import java.util.Locale

data class MemoryToolWriteRequest(
    val scope: MemoryScope,
    val kind: MemoryKind,
    val content: String,
    val source: String? = null,
    val sourceConversationId: String? = null,
    val sourceMessageIds: List<String> = emptyList(),
    val expiresAt: Long? = null,
    val confidence: Float = 1f,
    val localOnly: Boolean = false,
    /** P2-06: run that triggered this write (pollution provenance). */
    val sourceRunId: String? = null,
    /** P2-06: write path trigger label ("tool"). */
    val sourceTrigger: String? = null,
)

internal const val DEFAULT_MEMORY_LIST_LIMIT = 50
internal const val MAX_MEMORY_LIST_LIMIT = 100
internal const val MEMORY_LIST_SUMMARY_MAX_CHARS = 1_000

/**
 * P2-06 memory write CAS (docs/plans/2026-08-13-android-ios-capability-
 * parity-closure-plan.md §P2-06).
 *
 * - memory records carry a monotonic [AssistantMemory.revision]; memory_list
 *   exposes it and the model passes it back on edit/delete, so the approval
 *   (bound to the args digest) is also bound to the exact revision the user
 *   saw.
 * - apply re-reads the record: a revision mismatch rejects the stale approval
 *   with a structured `conflict` result — the diff is re-generated, never
 *   auto-overwritten.
 * - successful writes record an audit entry (old/new content digests and the
 *   triggering runId — hashes only, never the content itself) in the P2-01
 *   approval history via [onAudit].
 *
 * @param onUpdateCas CAS edit; only called with a concrete revision — a
 *   missing revision is rejected at the tool layer (revision_required) and
 *   never resolved to the latest at apply time.
 * @param onDeleteCas CAS delete with the same semantics.
 */
fun buildMemoryTools(
    json: Json,
    onList: suspend (String) -> List<AssistantMemory>,
    onCreation: suspend (MemoryToolWriteRequest) -> AssistantMemory,
    onUpdateCas: suspend (id: Int, content: String, expectedRevision: Long?) -> MemoryCasUpdateResult,
    onDeleteCas: suspend (id: Int, expectedRevision: Long?) -> MemoryCasDeleteResult,
    onAudit: suspend (ApprovalHistoryEntry) -> Unit = {},
    runIdProvider: () -> String? = { null },
    locale: Locale = Locale.getDefault(),
    onArchived: suspend () -> List<AssistantMemory> = { emptyList() },
    onHistory: (suspend (Int) -> List<app.amber.core.memory.model.MemoryEvent>?)? = null,
    onMerge: (suspend (List<Pair<Int, Long?>>, String, Boolean) -> List<MemoryToolResult>)? = null,
    onChange: (suspend (MemoryToolChange) -> MemoryToolResult)? = null,
): List<Tool> = listOf(
    Tool(
        name = "memory_list",
        description = "List AmberAgent memory entries by type: core, short_term, long_term, or all. Each entry includes its revision — pass the revision back on edit/delete so the write is bound to the version you saw.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("type", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                add("core")
                                add("short_term")
                                add("long_term")
                                add("all")
                            }
                        )
                        put("description", "Memory type to list. Defaults to all.")
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", MAX_MEMORY_LIST_LIMIT)
                        put("default", DEFAULT_MEMORY_LIST_LIMIT)
                        put("description", "Maximum records to return. Defaults to $DEFAULT_MEMORY_LIST_LIMIT.")
                    })
                }
            )
        },
        execute = { input ->
            val type = input.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: "all"
            require(type in setOf("core", "short_term", "long_term", "all")) {
                "type must be core, short_term, long_term, or all"
            }
            val limit = input.jsonObject["limit"]?.jsonPrimitive?.intOrNull
                ?.coerceIn(1, MAX_MEMORY_LIST_LIMIT)
                ?: DEFAULT_MEMORY_LIST_LIMIT
            val entries = if (type == "all") {
                listOf("core", "short_term", "long_term").flatMap { scope -> onList(scope).map { scope to it } }
            } else {
                onList(type).map { type to it }
            }
            val visibleEntries = entries.take(limit)
            val payload = buildJsonObject {
                put("type", type)
                put("count", visibleEntries.size)
                put("total_count", entries.size)
                put("limit", limit)
                put("truncated", entries.size > visibleEntries.size)
                put("memories", buildJsonArray {
                    visibleEntries.forEach { (scope, memory) ->
                        add(memory.toJson(scope))
                    }
                })
            }
            listOf(UIMessagePart.Text(app.amber.feature.plugin.redactPluginData(payload).toString()))
        }
    ),
    Tool(
        name = "memory_write",
        description = "Create a new AmberAgent memory entry. Core and long-term memory should be stable and important; short-term memory is for current project/task continuity.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("type", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                add("core")
                                add("short_term")
                                add("long_term")
                            }
                        )
                        put("description", "Memory type. Defaults to long_term.")
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "Memory content.")
                    })
                    put("source", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional source note.")
                    })
                    put("kind", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                // Topics are dream-synthesized; not tool-writable.
                                MemoryKind.entries
                                    .filter { it != MemoryKind.TOPIC }
                                    .forEach { add(it.wireName) }
                            }
                        )
                        put("description", "Structured memory kind. Defaults to note.")
                    })
                    put("expiresAt", buildJsonObject {
                        put("type", "integer")
                        put("description", "Optional expiration time in epoch milliseconds.")
                    })
                },
                required = listOf("content")
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        execute = { input ->
            val type = input.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: "long_term"
            require(type in setOf("core", "short_term", "long_term")) {
                "type must be core, short_term, or long_term"
            }
            val content = input.jsonObject["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
            val source = input.jsonObject["source"]?.jsonPrimitive?.contentOrNull
            // Topics are dream-synthesized only; tool writes can't author them.
            val kind = input.jsonObject["kind"]?.jsonPrimitive?.contentOrNull
                ?.let(MemoryKind::fromWireName)
                ?.takeIf { it != MemoryKind.TOPIC }
                ?: MemoryKind.NOTE
            val expiresAt = input.jsonObject["expiresAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val created = onCreation(
                MemoryToolWriteRequest(
                    scope = MemoryScope.fromWireName(type),
                    kind = kind,
                    content = content,
                    source = source,
                    expiresAt = expiresAt,
                    sourceRunId = runIdProvider(),
                    sourceTrigger = MemoryRepository.TRIGGER_TOOL,
                )
            )
            auditMemoryCreate(onAudit, runIdProvider, created)
            listOf(
                UIMessagePart.Text(
                    json.encodeToJsonElement(AssistantMemory.serializer(), created).toString()
                )
            )
        }
    ),
    Tool(
        name = "memory_delete",
        description = "Delete an AmberAgent memory entry by id. This is high risk and always requires explicit approval. Pass the revision from memory_list so the delete is bound to the version you saw.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("id", buildJsonObject {
                        put("type", "integer")
                        put("description", "Memory id to delete.")
                    })
                    put("revision", buildJsonObject {
                        put("type", "integer")
                        put("description", "Required revision from memory_list: the delete is bound to the version you saw. A missing revision is rejected (revision_required); if the record changed since you listed it, the delete is rejected with a conflict.")
                    })
                },
                required = listOf("id")
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        execute = { input ->
            val id = input.jsonObject["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
            val revision = input.jsonObject["revision"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val payload: JsonElement = if (revision == null) {
                missingRevisionPayload(id)
            } else {
                try {
                    val result = onDeleteCas(id, revision)
                    auditCasWrite(onAudit, runIdProvider, "memory_delete", id, result.oldDigest, null)
                    buildJsonObject {
                        put("success", true)
                        put("id", result.memoryId)
                        put("deleted", true)
                    }
                } catch (e: MemoryStaleException) {
                    conflictPayload(id, e)
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    ),
    Tool(
        name = "memory_tool",
        description = """
            The memory tool stores layered information across AmberAgent conversations.
            Use list/search (query, state active/archived/all, scope, limit, offset), create, edit, archive/unarchive, pin/unpin or delete.
            Archive preserves the original record. For archive/unarchive/pin/unpin use id or 1-50 items [{id,revision?}], optionally dry_run.
            Edit may patch scope, kind, content, pinned, local_only, confidence and expiresAt (epoch ms or null to clear).
            merge: items with 2-50 distinct IDs and optional revisions. First is primary, remaining records are archived atomically. Supply merged content. Use history(id) for recent event metadata.
            Use `scope` for create:
            - `core`: durable identity, behavior rules, or explicit facts the user wants injected everywhere.
            - `short_term`: concise summaries of the active project or recent conversations.
            - `long_term`: stable preferences, recurring interests, plans, and factual context.
            Use `kind` for create: `user`, `feedback`, `project`, `reference`, `routine`, or `note`.
            - No relevant record: `create` + `content`
            - Existing relevant record: `edit` + `id` + `content` + `revision` (from memory_list)
            - Outdated/irrelevant record: `archive` + `id` + `revision` (from memory_list)
            Always pass the `revision` returned by memory_list on edit/delete: the write is rejected with a conflict if the record changed in the meantime (re-run memory_list to get the fresh revision).
            Memories will automatically appear in later conversations when the corresponding memory module is enabled.
            Do not store sensitive information (e.g., ethnicity, religion, sexual orientation, political views, sex life, criminal records).
            You may store: preferred name, preferences, plans, work-related notes, chat style preferences, first chat time, etc.
            Do not show memory content directly in the conversation unless the user explicitly asks.
            Today is ${LocalDate.now().toLocalString(true, locale)}.
            Similar memories should be merged; prefer updating existing records.

            Examples:
            {"action":"create","scope":"long_term","content":"User prefers brief replies and is more active on weekends."}
            {"action":"create","scope":"short_term","content":"Current thread is about building AmberAgent Android agent features."}
            {"action":"edit","id":12,"revision":3,"content":"User's preferred name updated to “A-Xing”, prefers Chinese replies."}
            {"action":"delete","id":7,"revision":1}
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                for (op in listOf("list", "search", "merge", "history", "read", "status", "archive", "unarchive", "pin", "unpin")) add(op)
                                add("create")
                                add("edit")
                                add("delete")
                            }
                        )
                        put("description", "Memory operation")
                    })
                    for (field in listOf("query", "state")) put(field, buildJsonObject { put("type", "string") })
                    for (field in listOf("limit", "offset")) put(field, buildJsonObject { put("type", "integer") })
                    for (field in listOf("pinned", "dry_run", "local_only")) put(field, buildJsonObject { put("type", "boolean") })
                    put("items", buildJsonObject {
                        put("type", "array")
                        put("minItems", 1)
                        put("maxItems", 50)
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                for (field in listOf("id", "revision")) put(field, buildJsonObject { put("type", "integer") })
                            })
                            put("required", buildJsonArray { add("id") })
                        })
                    })
                    put("id", buildJsonObject {
                        put("type", "integer")
                        put("description", "The id of the memory record (required for edit/delete)")
                    })
                    put("revision", buildJsonObject {
                        put("type", "integer")
                        put("description", "The revision of the memory record from memory_list (required for edit/delete; a mismatch rejects the write with a conflict)")
                    })
                    put("scope", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                add("core")
                                add("short_term")
                                add("long_term")
                                add("all")
                            }
                        )
                        put("description", "The memory scope for create. Defaults to long_term.")
                    })
                    put("kind", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                // Topics are dream-synthesized; not tool-writable.
                                MemoryKind.entries
                                    .filter { it != MemoryKind.TOPIC }
                                    .forEach { add(it.wireName) }
                            }
                        )
                        put("description", "The memory kind for create. Defaults to note.")
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "The content of the memory record (required for create)")
                    })
                    put("sourceConversationId", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional source conversation id.")
                    })
                    put("sourceMessageIds", buildJsonObject {
                        put("type", "array")
                        put("description", "Optional source message ids.")
                        put("items", buildJsonObject {
                            put("type", "string")
                        })
                    })
                    put("expiresAt", buildJsonObject {
                        put("type", buildJsonArray { add("integer"); add("null") })
                        put("description", "Optional expiration time in epoch milliseconds.")
                    })
                    put("confidence", buildJsonObject {
                        put("type", "number")
                        put("description", "Confidence from 0 to 1. Defaults to 1.")
                    })
                },
                required = listOf("action")
            )
        },
        execute = {
            val params = it.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
            val dryRun = params["dry_run"]?.let { requireNotNull(it.jsonPrimitive.booleanOrNull) } ?: false
            require(!dryRun || action !in setOf("create", "delete"))
            require("items" !in params || action in setOf("merge", "archive", "unarchive", "pin", "unpin"))
            val localOnly = params["local_only"]?.let { requireNotNull(it.jsonPrimitive.booleanOrNull) }
            if ("tags" in params || (localOnly != null && action !in setOf("create", "edit"))) {
                return@Tool listOf(UIMessagePart.Text(statusResult("unsupported").toString()))
            }
            val payload: JsonElement = when (action) {
                "history" -> {
                    val id = requireNotNull(params["id"]?.jsonPrimitive?.intOrNull)
                    val events = onHistory?.invoke(id)
                    if (events == null) statusResult("not_found") else buildJsonObject {
                        put("id", id)
                        put("events", buildJsonArray {
                            events.forEach { event -> add(buildJsonObject {
                                put("type", event.type.wireName)
                                put("createdAt", event.createdAt)
                            }) }
                        })
                    }
                }
                "merge" -> {
                    val targets = memoryTargets(params)
                    val content = requireNotNull(params["content"]?.jsonPrimitive?.contentOrNull)
                    require(targets.size >= 2 && content.isNotBlank())
                    val results = requireNotNull(onMerge)(targets, content, dryRun)
                    results.forEachIndexed { index, result ->
                        if (result.status == "updated") auditCasWrite(onAudit, runIdProvider, "memory_merge",
                            targets[index].first, result.oldDigest, ContentDigest.sha256(requireNotNull(result.memory).content))
                    }
                    buildJsonObject {
                        put("results", buildJsonArray {
                            results.forEachIndexed { index, result -> add(result.receipt(targets[index].first)) }
                        })
                    }
                }
                "read", "status" -> {
                    val id = requireNotNull(params["id"]?.jsonPrimitive?.intOrNull)
                    val row = listOf("core", "short_term", "long_term").firstNotNullOfOrNull { scope ->
                        onList(scope).find { it.id == id }
                    } ?: onArchived().find { it.id == id }
                    if (row == null) statusResult("not_found") else buildJsonObject {
                        row.toJson(row.scope.wireName).forEach { (key, value) -> if (key != "content" && key != "content_truncated") put(key, value) }
                        if (action == "read") put("content", row.content)
                    }
                }
                "list", "search" -> {
                    val scope = params["scope"]?.jsonPrimitive?.content ?: "all"
                    val scopes = listOf("core", "short_term", "long_term")
                    require(scope == "all" || scope in scopes)
                    val state = params["state"]?.jsonPrimitive?.content ?: "active"
                    require(state in setOf("active", "archived", "all"))
                    val query = params["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    require(action != "search" || query.isNotEmpty())
                    val limit = params["limit"]?.jsonPrimitive?.intOrNull?.coerceIn(1, MAX_MEMORY_LIST_LIMIT) ?: DEFAULT_MEMORY_LIST_LIMIT
                    val offset = params["offset"]?.jsonPrimitive?.intOrNull ?: 0
                    val entries = buildList {
                        if (state != "archived") for (key in scopes) if (scope == "all" || scope == key) addAll(onList(key))
                        if (state != "active") addAll(onArchived().filter { scope == "all" || it.scope.wireName == scope })
                    }.filter { it.content.contains(query, ignoreCase = true) }.distinctBy { it.id }
                    val page = entries.drop(offset).take(limit)
                    buildJsonObject {
                        put("total_count", entries.size)
                        put("count", page.size)
                        put("truncated", offset + page.size < entries.size)
                        put("memories", buildJsonArray { page.forEach { add(it.toJson(it.scope.wireName)) } })
                    }
                }
                "archive", "unarchive", "pin", "unpin" -> {
                    val apply = requireNotNull(onChange)
                    val targets = memoryTargets(params)
                    val results = targets.map { (id, revision) ->
                        val change = MemoryToolChange(
                            id, revision,
                            archived = (action == "archive").takeIf { action == "archive" || action == "unarchive" },
                            pinned = (action == "pin").takeIf { action == "pin" || action == "unpin" },
                            dryRun = dryRun,
                        )
                        val result = try {
                            apply(change)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: MemoryStaleException) {
                            MemoryToolResult("conflict", sync = "conflict")
                        } catch (_: Exception) {
                            MemoryToolResult("failed")
                        }
                        if (result.status == "updated") {
                            auditCasWrite(onAudit, runIdProvider, "memory_$action", id, result.oldDigest, result.oldDigest)
                        }
                        result.receipt(id)
                    }
                    buildJsonObject { put("results", kotlinx.serialization.json.JsonArray(results)) }
                }
                "create" -> {
                    val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
                    val scope = params["scope"]?.jsonPrimitive?.contentOrNull ?: "long_term"
                    require(scope in setOf("core", "short_term", "long_term")) {
                        "scope must be one of [core, short_term, long_term]"
                    }
                    // Topics are dream-synthesized only; tool writes can't author them.
                    val kind = params["kind"]?.jsonPrimitive?.contentOrNull
                        ?.let(MemoryKind::fromWireName)
                        ?.takeIf { it != MemoryKind.TOPIC }
                        ?: MemoryKind.NOTE
                    val sourceConversationId = params["sourceConversationId"]?.jsonPrimitive?.contentOrNull
                    val sourceMessageIds = params["sourceMessageIds"]?.jsonArray
                        ?.mapNotNull { item -> item.jsonPrimitive.contentOrNull }
                        .orEmpty()
                    val expiresAt = params["expiresAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    val confidence = params["confidence"]?.jsonPrimitive?.floatOrNull ?: 1f
                    val created = onCreation(
                        MemoryToolWriteRequest(
                            scope = MemoryScope.fromWireName(scope),
                            kind = kind,
                            content = content,
                            sourceConversationId = sourceConversationId,
                            sourceMessageIds = sourceMessageIds,
                            expiresAt = expiresAt,
                            confidence = confidence,
                            localOnly = localOnly ?: false,
                            sourceRunId = runIdProvider(),
                            sourceTrigger = MemoryRepository.TRIGGER_TOOL,
                        )
                    )
                    auditMemoryCreate(onAudit, runIdProvider, created)
                    json.encodeToJsonElement(AssistantMemory.serializer(), created)
                }

                "edit" -> {
                    val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                    val content = params["content"]?.jsonPrimitive?.contentOrNull
                    val revision = params["revision"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    if (revision == null) {
                        missingRevisionPayload(id)
                    } else if (onChange != null) {
                        val scope = params["scope"]?.jsonPrimitive?.content?.let {
                            require(it in setOf("core", "short_term", "long_term"))
                            MemoryScope.fromWireName(it)
                        }
                        val confidence = params["confidence"]?.let { requireNotNull(it.jsonPrimitive.floatOrNull).also { v -> require(v in 0f..1f) } }
                        val kind = params["kind"]?.let { field ->
                            requireNotNull(MemoryKind.entries.find { it != MemoryKind.TOPIC && it.wireName == field.jsonPrimitive.content })
                        }
                        val pinned = params["pinned"]?.let { requireNotNull(it.jsonPrimitive.booleanOrNull) }
                        val expiry = params["expiresAt"]?.takeUnless { it == JsonNull }?.let { requireNotNull(it.jsonPrimitive.longOrNull) }
                        require(content == null || content.isNotBlank())
                        require(content != null || scope != null || kind != null || localOnly != null || confidence != null || pinned != null || "expiresAt" in params)
                        val result = onChange(MemoryToolChange(id, revision, scope = scope, pinned = pinned, content = content, kind = kind, localOnly = localOnly,
                            confidence = confidence, expiresAt = expiry, clearExpiry = params["expiresAt"] == JsonNull, dryRun = dryRun))
                        if (result.status == "updated") auditCasWrite(onAudit, runIdProvider, "memory_edit", id,
                            result.oldDigest, ContentDigest.sha256(requireNotNull(result.memory).content))
                        buildJsonObject {
                            if (result.status == "conflict") {
                                put("memory_id", id)
                                put("expected_revision", revision)
                                put("actual_revision", result.memory?.revision)
                            } else {
                                result.memory?.let { json.encodeToJsonElement(AssistantMemory.serializer(), it).jsonObject.forEach { (k, v) -> put(k, v) } }
                            }
                            result.receipt(id).forEach { (k, v) -> put(k, v) }
                        }
                    } else {
                        require(!dryRun && content != null)
                        try {
                            val result = onUpdateCas(id, content, revision)
                            auditCasWrite(onAudit, runIdProvider, "memory_edit", id, result.oldDigest, result.newDigest)
                            json.encodeToJsonElement(AssistantMemory.serializer(), result.memory)
                        } catch (e: MemoryStaleException) {
                            conflictPayload(id, e)
                        }
                    }
                }

                "delete" -> {
                    val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                    val revision = params["revision"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    if (revision == null) {
                        missingRevisionPayload(id)
                    } else {
                        try {
                            val result = onDeleteCas(id, revision)
                            auditCasWrite(onAudit, runIdProvider, "memory_delete", id, result.oldDigest, null)
                            buildJsonObject {
                                put("success", true)
                                put("id", result.memoryId)
                                put("deleted", true)
                            }
                        } catch (e: MemoryStaleException) {
                            conflictPayload(id, e)
                        }
                    }
                }

                else -> statusResult("unsupported")
            }
            listOf(UIMessagePart.Text(app.amber.feature.plugin.redactPluginData(payload).toString()))
        }
    )
)

/**
 * P2-06 audit: records old/new content digests and the triggering runId in
 * the approval history — hashes only, never the memory content itself.
 */
private suspend fun auditMemoryCreate(
    onAudit: suspend (ApprovalHistoryEntry) -> Unit,
    runIdProvider: () -> String?,
    memory: AssistantMemory,
) = auditCasWrite(
    onAudit = onAudit,
    runIdProvider = runIdProvider,
    toolName = "memory_create",
    memoryId = memory.id,
    oldDigest = null,
    newDigest = ContentDigest.sha256(memory.content),
)

private suspend fun auditCasWrite(
    onAudit: suspend (ApprovalHistoryEntry) -> Unit,
    runIdProvider: () -> String?,
    toolName: String,
    memoryId: Int,
    oldDigest: String?,
    newDigest: String?,
) {
    runCatching {
        onAudit(
            CasAudit.outcome(
                capability = null,
                toolName = toolName,
                sessionId = "memory-$memoryId-${System.currentTimeMillis()}",
                runId = runIdProvider(),
                digest = ContentDigest.bind(oldDigest.orEmpty(), newDigest.orEmpty()),
                source = "tool",
                outcome = "applied",
                oldDigest = oldDigest,
                newDigest = newDigest,
            )
        )
    }
}

/** Structured conflict result — the stale approval must not overwrite. */
private fun conflictPayload(id: Int, e: MemoryStaleException) = buildJsonObject {
    put("status", "conflict")
    put("memory_id", id)
    put("expected_revision", e.expectedRevision)
    put("actual_revision", e.actualRevision)
    put(
        "message",
        "The memory record changed (revision ${e.expectedRevision} -> ${e.actualRevision}) after the approval; " +
            "the write was NOT applied. Re-run memory_list and retry with the current revision — the diff is regenerated, never auto-overwritten."
    )
}

/**
 * Structured rejection when edit/delete omit the revision — the write must be
 * bound to the exact version the user saw, so a missing revision never falls
 * back to the latest one (that would silently defeat the CAS).
 */
private fun missingRevisionPayload(id: Int) = buildJsonObject {
    put("status", "revision_required")
    put("memory_id", id)
    put(
        "message",
        "The revision is required for memory edit/delete so the write is bound to the version you saw. " +
            "Run memory_list and pass back the revision of this record."
    )
}

private fun AssistantMemory.toJson(scope: String) = buildJsonObject {
    val safe = app.amber.feature.plugin.safePluginText(content)
    val summary = safe.take(MEMORY_LIST_SUMMARY_MAX_CHARS)
    put("id", id)
    put("type", this@toJson.scope.wireName.ifBlank { scope })
    put("scope", this@toJson.scope.wireName)
    put("kind", kind.wireName)
    put("content", summary)
    originDeviceName?.let { put("originDeviceName", it) }
    put("content_truncated", safe.length > summary.length)
    expiresAt?.let { put("expiresAt", it) }
    put("confidence", confidence)
    put("pinned", pinned)
    put("local_only", localOnly)
    put("archived", archived)
    put("revision", revision)
    topicTitle?.let { put("topic_title", it) }
    if (memberIds.isNotEmpty()) put("member_ids", buildJsonArray { memberIds.forEach { add(it) } })
    sourceRunId?.let { put("source_run_id", it) }
    sourceTrigger?.let { put("source_trigger", it) }
}

internal fun memoryTargets(params: JsonObject): List<Pair<Int, Long?>> {
    require(("id" in params) xor ("items" in params))
    require("items" !in params || "revision" !in params)
    val items = params["items"]?.jsonArray ?: listOf(params)
    require(items.size in 1..50)
    return items.map {
        val obj = it.jsonObject
        val id = requireNotNull(obj["id"]?.jsonPrimitive?.intOrNull)
        val revision = obj["revision"]?.let { rev -> requireNotNull(rev.jsonPrimitive.longOrNull) }
        require(id > 0 && (revision == null || revision >= 0))
        id to revision
    }.also { require(it.distinctBy { target -> target.first }.size == it.size) }
}

private fun MemoryToolResult.receipt(id: Int) = buildJsonObject {
    put("id", id)
    put("status", status)
    put("archived", memory?.archived)
    put("revision", memory?.revision)
    put("sync", sync)
}
