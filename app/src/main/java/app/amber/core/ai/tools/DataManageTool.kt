package app.amber.core.ai.tools

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.provider.ModelType
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.Settings
import app.amber.core.settings.enabledModel
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.isLegacySilentNote
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.todo.PersonalTodoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import kotlin.uuid.Uuid

internal fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun statusResult(status: String) = buildJsonObject { put("status", status) }

// Never expose exception strings from storage, provider or gateway transports to the model.
internal suspend fun controlResult(block: suspend () -> JsonObject): List<UIMessagePart> {
    val result = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalArgumentException) {
        statusResult("invalid_arguments")
    } catch (_: Exception) {
        statusResult("failed")
    }
    return listOf(UIMessagePart.Text(result.toString()))
}

internal fun SpecialistBot.profileJson() = buildJsonObject {
    put("id", id)
    put("name", name)
    put("tagline", tagline)
    put("modelId", modelId)
    put("pinned", pinned)
    put("archived", archived)
    put("hasCustomAvatar", avatarPath != null)
}

internal class DataManageTool(
    private val todos: PersonalTodoStore,
    private val notes: AgentNotesStore,
    private val bots: SpecialistBotStore,
    private val settings: () -> Settings,
    private val mainId: String,
    private val gateway: MacGatewayRepository? = null,
    private val proactive: CloudProactiveRepository? = null,
    private val delegates: List<Tool> = emptyList(),
    private val records: ManagedRecords? = null,
) {
    fun tool() = Tool(
        name = "data_manage",
        description = """
            Manage one explicit id. Use list with state active (default), archived or all.
            todo: list/update(title,note)/reopen/pin/unpin/archive/unarchive/delete.
            note: list/read/update(title,body)/mark_read/pin/unpin/archive/unarchive. source local (default) or cloud.
            Cloud card content is read-only. clear permanently clears ALL local notes and requires source=local and confirmation.
            bot: list/update(name,tagline,instructions,avatarEmoji)/rename(name)/set_model(modelId UUID or default)/pin/unpin/archive/unarchive/delete.
            todo clear_completed requires confirmation. conversation: list/rename(title)/pin/unpin/export/delete.
            artifact: list/read/rename(title)/export/delete. Export creates a local managed file.
            schedule (alias cron): get/read/update/enable/disable/run_now/delete by id. params carries cron_task_update fields except task_id.
            For style changes read first, then pass ui_template, reset_ui_template:true or ui_template_disabled plus optional expected ui_template_revision.
            recipe: read/update(params: manifest,preview_digest from recipe_preview)/enable/disable/rollback. id is recipe name.
            miniapp: list/read/rename(title)/export/delete/update/data_write/bind/rollback. Export saves redacted HTML. Pass original appId, normal miniapp tool arguments in params without appId.
            Rollback params require version and expectedBaseVersion. Never recreate on error.
            inbox: source cloud for proactive cards list/read/mark_read/archive, source handoff for list/read only. Cannot approve.
            storyline unmute by topicKey as id. device: list/rename(name)/sync_status/sync_now/unpair/revoke.
            Unpair and revoke affect the local device only and require its exact paired id and confirmation. Use todo_add, leave_note, bot_create for creation.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(buildJsonObject {
                put("params", buildJsonObject { put("type", "object") })
                for (key in listOf("domain", "action", "id", "appId", "state", "source", "name", "title", "note", "body",
                    "instructions", "avatarEmoji", "tagline", "modelId")) put(key, buildJsonObject { put("type", "string") })
            }, required = listOf("domain", "action"), additionalProperties = false)
        },
        execute = { input -> controlResult { app.amber.feature.plugin.redactPluginData(run(input.jsonObject)).jsonObject } },
    )

    internal suspend fun run(args: JsonObject): JsonObject {
        require(args.keys.all { it == "params" || args.field(it) != null })
        val params = args["params"]?.jsonObject ?: buildJsonObject {}
        val domain = args.field("domain")
        if ("params" in args && domain !in setOf("schedule", "cron", "recipe", "miniapp")) return statusResult("unsupported")
        val action = requireNotNull(args.field("action"))
        if ("appId" in args) require(domain == "miniapp" && "id" !in args)
        val id = (args.field("id") ?: args.field("appId"))?.trim().orEmpty()
        if (action !in setOf("list", "clear", "clear_completed", "sync_status", "sync_now")) require(id.isNotEmpty())
        val state = args.field("state") ?: "active"
        require(state in setOf("all", "active", "archived"))
        fun visible(archived: Boolean) = state == "all" || archived == (state == "archived")
        fun items(rows: List<JsonObject>) = buildJsonObject {
            put("status", "ok")
            put("items", JsonArray(rows))
        }
        val unsupported = statusResult("unsupported")
        val missing = statusResult("not_found")
        return when (domain) {
            "conversation" -> records?.conversation(action, id, args.field("title")) {
                it == mainId || bots.findByConversationId(it) != null
            } ?: unsupported
            "artifact" -> records?.artifact(action, id, args.field("title")) ?: unsupported
            "schedule", "cron" -> {
                require(args.keys.all { it in setOf("domain", "action", "id", "params") })
                delegates.manageSchedule(action, id, params)
            }
            "recipe" -> records?.recipe(action, id, params, delegates) ?: unsupported
            "miniapp" -> records?.miniApp(action, id, params, delegates, args.field("title")) ?: unsupported
            "storyline" -> {
                if (action != "unmute" || proactive == null) return unsupported
                val current = proactive.summary().restraint
                if (current.mutedTopics.none { it.topicKey == id }) return missing
                val updated = proactive.unmute(id)
                statusResult(if (updated.mutedTopics.none { it.topicKey == id }) "ok" else "failed")
            }
            "inbox" -> {
                if (args.field("source") == "cloud") {
                    if (action !in setOf("list", "read", "mark_read", "archive")) return unsupported
                    return run(JsonObject(args + ("domain" to JsonPrimitive("note"))))
                }
                if (args.field("source") !in setOf(null, "handoff") || action !in setOf("list", "read")) return unsupported
                val repo = gateway ?: return unsupported
                val entries = repo.crossDeviceHandoffs.value.filter { !it.item.isReturnResult && !it.item.isUnifiedRoundtrip }
                fun entry(row: app.amber.feature.macgateway.CrossDeviceHandoffEntry) = buildJsonObject {
                    put("id", row.key)
                    put("source", "handoff")
                    put("title", row.item.title?.let { app.amber.feature.plugin.safePluginText(it) })
                    if (action == "read") put("summary", app.amber.feature.plugin.safePluginText(row.item.summary))
                }
                if (action == "list") items(entries.map(::entry))
                else entries.singleOrNull { it.key == id }?.takeIf { repo.isCurrentHandoff(it) }?.let(::entry) ?: missing
            }
            "todo" -> {
                if (action == "clear_completed") {
                    require(args.keys == setOf("domain", "action"))
                    return buildJsonObject {
                        put("status", "cleared")
                        put("count", todos.clearCompleted())
                    }
                }
                val item = when (action) {
                    "list" -> return items(todos.list().filter { visible(it.archived) }.map {
                        buildJsonObject {
                            put("id", it.id)
                            put("title", it.title)
                            put("pinned", it.pinned)
                            put("completed", it.isDoneBucket)
                            put("archived", it.archived)
                        }
                    })
                    "update" -> {
                        require(args.field("title") != null || args.field("note") != null)
                        todos.update(id, args.field("title"), args.field("note"))
                    }
                    "reopen" -> todos.setCompleted(id, false)
                    "pin", "unpin" -> todos.update(id, pinned = action == "pin")
                    "archive", "unarchive" -> todos.update(id, archived = action == "archive")
                    "delete" -> todos.delete(id)
                    else -> return unsupported
                } ?: return missing
                buildJsonObject {
                    put("status", if (action == "delete") "deleted" else "ok")
                    put("id", item.id)
                    put("archived", item.archived)
                    put("completed", item.isDoneBucket)
                    put("pinned", item.pinned)
                }
            }
            "note" -> {
                val source = args.field("source") ?: "local"
                require(source == "local" || source == "cloud")
                val cloud = source == "cloud"
                if (action == "clear") {
                    require(args.field("source") == "local" && args.keys == setOf("domain", "action", "source"))
                    return buildJsonObject {
                        put("status", "cleared")
                        put("count", notes.clearLocal())
                    }
                }
                val cards = if (cloud) cloudCards() else emptyMap()
                fun rows(): List<JsonObject> {
                    val snapshot = notes.state.value
                    fun row(key: String, title: String, body: String, archived: Boolean, pinned: Boolean, read: Boolean) =
                        buildJsonObject {
                            put("source", source)
                            put("id", key)
                            put("title", title)
                            if (action == "read") put("body", body)
                            put("archived", archived)
                            put("read", read)
                            put("pinned", pinned)
                        }
                    return if (cloud) cards.map { (key, card) ->
                        row(key, card.title, card.body, key in snapshot.archivedCloudSignalIds,
                            key in snapshot.pinnedCloudSignalIds, card.read || key in snapshot.readCloudSignalIds)
                    } else snapshot.notes.map { row(it.id, it.title, it.body, it.archived, it.pinned, it.read) }
                }
                if (action == "list") return items(rows().filter { visible(it.getValue("archived").jsonPrimitive.boolean) })
                if (cloud) {
                    if (id !in cards) return missing
                    when (action) {
                        "read" -> Unit
                        "mark_read" -> notes.markCloudCardRead(id)
                        "pin", "unpin" -> notes.setCloudPinned(id, action == "pin")
                        "archive" -> notes.archiveCloudCard(id)
                        "unarchive" -> notes.restoreCloudCard(id)
                        else -> return unsupported
                    }
                } else {
                    if (notes.findById(id) == null) return missing
                    when (action) {
                        "read" -> Unit
                        "mark_read" -> notes.markRead(id)
                        "pin", "unpin" -> notes.update(id, pinned = action == "pin")
                        "archive" -> notes.archive(id)
                        "unarchive" -> notes.update(id, restore = true)
                        "update" -> {
                            require(args.field("title") != null || args.field("body") != null)
                            notes.update(id, args.field("title"), args.field("body"))
                        }
                        else -> return unsupported
                    }
                }
                rows().firstOrNull { it.field("id") == id } ?: missing
            }
            "bot" -> {
                val bot = when (action) {
                    "list" -> return items(bots.bots.value.filter { visible(it.archived) }.map { it.profileJson() })
                    "update" -> {
                        require(listOf("name", "avatarEmoji", "tagline", "instructions").any { args.field(it) != null })
                        bots.update(id, args.field("name"), args.field("avatarEmoji"), args.field("tagline"), args.field("instructions"))
                    }
                    "rename" -> bots.update(id, name = requireNotNull(args.field("name")))
                    "set_model" -> {
                        val model = requireNotNull(args.field("modelId"))
                        require(model == "default" || settings().enabledModel(Uuid.parse(model))?.type == ModelType.CHAT)
                        bots.update(id, modelId = if (model == "default") "" else model)
                    }
                    "pin", "unpin" -> bots.update(id, pinned = action == "pin")
                    "archive", "unarchive" -> bots.update(id, archived = action == "archive")
                    "delete" -> return statusResult(if (bots.delete(id) == null) "not_found" else "deleted")
                    else -> return unsupported
                } ?: return missing
                bot.profileJson()
            }
            "device" -> {
                val repo = gateway ?: return unsupported
                val pairing = repo.state.value
                if (pairing.connection == null) return statusResult("not_connected")
                if (action == "unpair" || action == "revoke") {
                    if (pairing.connection.deviceId != id) return unsupported
                    if (action == "unpair") return statusResult(if (repo.unpair(pairing.generation)) "unpaired" else "local_only")
                    val revoked = repo.updateDeviceToolConsent {
                        it.copy(enabled = false, deviceStatus = false, clipboard = false, mediaBridge = false,
                            virtualScreen = false, screenRecord = false, remoteWake = false, blocks = false)
                    }
                    return statusResult(if (!revoked.enabled) "revoked" else "failed")
                }
                if (action == "sync_status" || action == "sync_now") {
                    val result = if (action == "sync_now") repo.syncAllCrossDeviceData(pairing.generation)
                        else repo.crossDeviceSyncSummary.value
                    if (repo.state.value.generation != pairing.generation) return statusResult("conflict")
                    return buildJsonObject {
                        put("status", if (result.lastError == null) "ok" else "failed")
                        put("syncing", result.syncing)
                        put("lastSyncAtMs", result.lastSyncAtMs)
                        put("memoryEnabled", pairing.cloudFullMemorySyncEnabled)
                        put("memorySynced", result.memorySynced)
                        put("todoSynced", result.todoSynced)
                        put("soulSynced", result.soulSynced)
                        put("rulesSynced", result.rulesSynced)
                    }
                }
                val devices = when (action) {
                    "list" -> repo.listPairedDeviceCapabilities(pairing.generation)
                    "rename" -> {
                        val name = requireNotNull(args.field("name")?.trim()?.takeIf { it.isNotEmpty() })
                        repo.renameDevice(id, name, pairing.generation).filter { it.deviceId == id && it.deviceName == name }
                            .ifEmpty { return statusResult("unverified") }
                    }
                    else -> return unsupported
                }
                if (repo.state.value.generation != pairing.generation) return statusResult("conflict")
                items(devices.map {
                    buildJsonObject {
                        put("id", it.deviceId)
                        put("name", it.deviceName)
                        put("online", it.live)
                        put("self", it.deviceId == pairing.connection.deviceId)
                    }
                })
            }
            else -> unsupported
        }
    }

    private data class Card(val title: String, val body: String, val read: Boolean)

    private suspend fun cloudCards(): Map<String, Card> {
        val repo = gateway ?: return emptyMap()
        val connection = repo.state.value.connection ?: return emptyMap()
        val cards = proactive?.cards(connection.gatewayId, connection.deviceId)?.first().orEmpty()
        check(repo.state.value.connection == connection)
        return buildMap {
            for (note in repo.storylines.feed.value?.silentNotes.orEmpty()) {
                if (!note.isPrivate) put(note.signalId, Card(note.title, note.summary, true))
            }
            for (card in cards.sortedBy { it.receivedAt }) {
                if (!card.belongsTo(mainId, main = true) || card.privateReplyTo != null) continue
                if (card.feedbackState in setOf("dismiss", "mute_topic")) remove(card.signalId)
                else if (!card.meta.isLegacySilentNote) put(card.signalId, Card(card.meta.title, card.text, card.feedbackState != null))
            }
        }
    }
}
