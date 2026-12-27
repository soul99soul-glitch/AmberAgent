package app.amber.core.ai.tools

import app.amber.agent.data.workspace.ArtifactRepository
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.core.repository.ConversationRepository
import app.amber.core.service.ChatService
import app.amber.feature.miniapp.MiniAppBridgeException
import app.amber.feature.miniapp.MiniAppCaller
import app.amber.feature.miniapp.MiniAppRepository
import app.amber.feature.plugin.redactPluginData
import app.amber.feature.plugin.safePluginText
import app.amber.feature.recipe.RECIPE_NAME_REGEX
import app.amber.feature.recipe.RecipeManifestParser
import app.amber.feature.recipe.RecipeRegistry
import app.amber.feature.ui.pages.chat.buildMarkdownExport
import kotlinx.serialization.json.*
import kotlin.uuid.Uuid

/** Only dispatch to a fixed operation on the current run's filtered tool surface. */
internal suspend fun List<Tool>.runManaged(name: String, args: JsonObject): JsonObject {
    val tool = singleOrNull { it.name == name } ?: return statusResult("unsupported")
    val output = tool.execute(args).single() as UIMessagePart.Text
    return redactPluginData(Json.parseToJsonElement(output.text)).jsonObject
}

internal suspend fun List<Tool>.manageSchedule(action: String, id: String, params: JsonObject): JsonObject {
    val op = when (action) {
        "update", "enable", "disable" -> "update"
        "run_now", "delete" -> action
        else -> return statusResult("unsupported")
    }
    if (action == "update") {
        if (params.isEmpty() || params.keys.any { it !in setOf("title", "prompt", "cron_expression", "timezone",
                "enabled", "target_bot_id", "target_bot_name") }) return statusResult("unsupported")
        require(params.all { (k, v) -> if (k == "enabled") v == JsonPrimitive(true) || v == JsonPrimitive(false)
            else v is JsonPrimitive && v.isString && v.content.isNotBlank() })
    } else require(params.isEmpty())
    return runManaged("cron_task_$op", buildJsonObject {
        put("task_id", id)
        params.forEach { (k, v) -> put(k, v) }
        if (action == "enable" || action == "disable") put("enabled", action == "enable")
    })
}

internal class ManagedRecords(
    private val conversations: ConversationRepository,
    private val chat: () -> ChatService,
    private val artifacts: ArtifactRepository,
    private val files: FilesManager,
    private val recipes: RecipeRegistry,
    private val apps: MiniAppRepository,
) {
    private val unsupported get() = statusResult("unsupported")
    private val missing get() = statusResult("not_found")

    private suspend fun export(content: String, name: String, mime: String = "text/markdown"): JsonObject {
        val saved = files.saveUploadText(content, name, mime)
        return buildJsonObject {
            put("status", "exported")
            put("fileId", saved.id)
            put("path", saved.relativePath)
            put("bytes", saved.sizeBytes)
        }
    }

    suspend fun conversation(action: String, id: String, title: String?, protected: (String) -> Boolean): JsonObject {
        if (action == "list") return buildJsonObject {
            put("items", buildJsonArray {
                conversations.recentConversationMetadata(100).forEach {
                    add(buildJsonObject {
                        put("id", it.id.toString())
                        put("title", safePluginText(it.title))
                        put("pinned", it.isPinned)
                    })
                }
            })
        }
        if (action !in setOf("rename", "pin", "unpin", "export", "delete")) return unsupported
        val uuid = Uuid.parse(id)
        val row = conversations.getConversationMetadata(uuid) ?: return missing
        when (action) {
            "rename" -> chat().updateConversationTitle(uuid, requireNotNull(title?.trim()?.takeIf { it.isNotEmpty() }))
            "pin", "unpin" -> chat().setPinnedStatus(uuid, action == "pin")
            "export" -> {
                val whole = conversations.getConversationById(uuid) ?: return missing
                return export(buildMarkdownExport(whole, whole.currentMessages), "conversation-$uuid.md")
            }
            "delete" -> {
                if (protected(uuid.toString())) return statusResult("protected")
                chat().deleteConversation(row)
                return statusResult(if (conversations.existsConversationById(uuid)) "failed" else "deleted")
            }
        }
        val after = conversations.getConversationMetadata(uuid) ?: return missing
        val matched = if (action == "rename") after.title == title?.trim() else after.isPinned == (action == "pin")
        return buildJsonObject {
            put("status", if (matched) "ok" else "conflict")
            put("title", safePluginText(after.title))
            put("pinned", after.isPinned)
        }
    }

    suspend fun artifact(action: String, id: String, title: String?): JsonObject {
        if (action == "list") return buildJsonObject {
            put("items", buildJsonArray {
                artifacts.list().take(100).forEach { item -> add(buildJsonObject {
                    put("id", item.artifactId)
                    put("title", safePluginText(item.title))
                    put("type", item.type)
                }) }
            })
        }
        val item = artifacts.get(id) ?: return missing
        return when (action) {
            "rename" -> statusResult(if (artifacts.rename(id, requireNotNull(title))) "ok" else "not_found")
            "delete" -> statusResult(if (artifacts.delete(id)) "deleted" else "not_found")
            "read", "export" -> {
                val content = artifacts.readContent(item) ?: return statusResult("unavailable")
                if (action == "export") return export(content, "artifact-${Uuid.random()}.md")
                val clean = safePluginText(content)
                buildJsonObject {
                    put("content", clean.take(12000))
                    put("truncated", clean.length > 12000)
                }
            }
            else -> unsupported
        }
    }

    suspend fun recipe(action: String, id: String, params: JsonObject, tools: List<Tool>): JsonObject {
        if (tools.none { it.name == "recipe_preview" } || !RECIPE_NAME_REGEX.matches(id)) return unsupported
        val record = recipes.get(id) ?: return missing
        return when (action) {
            "read" -> buildJsonObject {
                put("manifest", redactPluginData(Json.parseToJsonElement(record.manifestJson)))
                put("digest", record.digest)
                put("enabled", record.enabled)
                put("canRollback", record.previous != null)
            }
            "enable", "disable" -> statusResult(if (recipes.setEnabled(id, record.digest, action == "enable")) "ok" else "conflict")
            "rollback" -> tools.runManaged("recipe_rollback", buildJsonObject { put("name", id) })
            "update" -> {
                require(params.keys == setOf("manifest", "preview_digest"))
                val text = requireNotNull(params.field("manifest"))
                require(RecipeManifestParser.parse(text).name == id && !text.contains("[redacted]"))
                tools.runManaged("recipe_import", params)
            }
            else -> unsupported
        }
    }

    suspend fun miniApp(action: String, id: String, params: JsonObject, tools: List<Tool>, title: String?): JsonObject {
        if (action in setOf("rename", "export", "delete")) {
            val requiredTool = if (action == "export") "miniapp_read" else "miniapp_update"
            if (tools.none { it.name == requiredTool }) return unsupported
            require(params.isEmpty())
            val caller = MiniAppCaller()
            return try {
                when (action) {
                    "rename" -> {
                        apps.renameForTool(id, requireNotNull(title), caller)
                        statusResult("ok")
                    }
                    "delete" -> {
                        apps.delete(id, caller)
                        statusResult("deleted")
                    }
                    else -> {
                        val app = apps.authorized(id, caller, edit = true)
                        export(safePluginText(app.htmlContent), "miniapp-${Uuid.random()}.html", "text/html")
                    }
                }
            } catch (e: MiniAppBridgeException) {
                statusResult(e.code)
            }
        }
        if (action !in setOf("list", "read", "update", "data_write", "bind", "rollback")) return unsupported
        require("appId" !in params)
        if (action == "rollback") {
            if (tools.none { it.name == "miniapp_update" }) return unsupported
            val version = requireNotNull(params["version"]?.jsonPrimitive?.intOrNull)
            val base = requireNotNull(params["expectedBaseVersion"]?.jsonPrimitive?.intOrNull)
            val restored = try {
                apps.restoreVersion(id, version, base, MiniAppCaller()) ?: return missing
            } catch (e: MiniAppBridgeException) {
                return statusResult(e.code)
            }
            return buildJsonObject {
                put("status", "ok")
                put("appId", restored.id)
                put("version", restored.version)
            }
        }
        val args = if (id.isEmpty()) params else JsonObject(params + ("appId" to JsonPrimitive(id)))
        return tools.runManaged("miniapp_$action", args)
    }
}
