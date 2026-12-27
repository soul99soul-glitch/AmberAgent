package app.amber.feature.miniapp

import android.content.Context
import app.amber.feature.plugin.safePluginText
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import app.amber.core.settings.MiniAppSetting
import app.amber.feature.bot.SpecialistBotStore
import app.amber.agent.R
import app.amber.agent.data.db.dao.MiniAppDAO
import app.amber.agent.data.db.dao.MiniAppAuditLogDAO
import app.amber.agent.data.db.dao.MiniAppGrantDAO
import app.amber.agent.data.db.dao.MiniAppSharedDataDAO
import app.amber.agent.data.db.dao.MiniAppVersionDAO
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.data.db.entity.MiniAppAuditLogEntity
import app.amber.agent.data.db.entity.MiniAppEntity
import app.amber.agent.data.db.entity.MiniAppGrantEntity
import app.amber.agent.data.db.entity.MiniAppSharedDataEntity
import app.amber.agent.data.db.entity.MiniAppVersionEntity
import app.amber.core.sync.core.SyncRestoreWriteGate
import java.security.MessageDigest
import kotlin.uuid.Uuid

class MiniAppRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val dao: MiniAppDAO,
    private val grantDao: MiniAppGrantDAO,
    private val versionDao: MiniAppVersionDAO,
    private val auditLogDao: MiniAppAuditLogDAO,
    private val sharedDataDao: MiniAppSharedDataDAO,
    private val json: Json,
    private val restoreWriteGate: SyncRestoreWriteGate? = null,
    private val bots: SpecialistBotStore? = null,
    private val setting: () -> MiniAppSetting = { MiniAppSetting() },
) {
    private val storage by lazy { MiniAppStorage(context) }

    fun observeAll(): Flow<List<MiniAppEntity>> = dao.observeAll()

    suspend fun getById(id: String): MiniAppEntity? = dao.getById(id)

    suspend fun saveGenerated(
        output: MiniAppGeneratedOutput,
        sourceConversationId: String? = null,
        createdFrom: String? = null,
        caller: MiniAppCaller = MiniAppCaller(),
        sourceMessageId: String? = null,
    ): MiniAppEntity = withDurableWrite {
        MiniAppHtmlValidator.validate(output.html)
        database.withTransaction {
            checkCaller(caller)
            val apps = dao.listAll()
            if (createdFrom != null) {
                val replay = apps.firstOrNull { privateValue(it.id, "createdFrom") == JsonPrimitive(createdFrom) }
                if (replay != null) {
                    if (access(replay.id, caller) == null) failMini("denied")
                    return@withTransaction replay
                }
            }
            rejectDuplicate(apps, output.title, caller)
            val now = System.currentTimeMillis()
            val htmlHash = sha256(output.html)
            val entity = MiniAppEntity(
                id = Uuid.random().toString(),
                title = output.title.trim(),
                description = output.description.trim(),
                htmlContent = output.html,
                sourceConversationId = sourceConversationId,
                sourceMessageId = sourceMessageId,
                iconEmoji = output.icon?.trim()?.ifBlank { null },
                category = output.category,
                permissionsJson = json.encodeToString(output.permissions),
                htmlHash = htmlHash,
                createdAt = now,
                updatedAt = now,
            )
            dao.upsert(entity)
            versionDao.upsert(
                MiniAppVersionEntity(
                    appId = entity.id,
                    versionNumber = entity.version,
                    htmlContent = entity.htmlContent,
                    htmlHash = htmlHash,
                    changeNote = "Initial version",
                    createdAt = now,
                )
            )
            createdFrom?.let { savePrivate(entity.id, "createdFrom", JsonPrimitive(it)) }
            caller.botId?.let { savePrivate(entity.id, "bots", buildJsonObject { put(it, "edit") }) }
            entity
        }
    }

    suspend fun saveRevision(
        appId: String,
        output: MiniAppGeneratedOutput,
        expectedBaseVersion: Int,
        caller: MiniAppCaller,
        sourceMessageId: String? = null,
        changeNote: String? = null,
    ): MiniAppEntity = withDurableWrite {
        MiniAppHtmlValidator.validate(output.html)
        val now = System.currentTimeMillis()
        database.withTransaction {
            val app = authorized(appId, caller, edit = true)
            if (app.version != expectedBaseVersion) failMini("conflict")
            if (titleKey(app.title) != titleKey(output.title)) {
                rejectDuplicate(dao.listAll(), output.title, caller)
            }
            val samePermissions = toCardRef(app).permissions.toSet() == output.permissions.toSet()
            if (samePermissions && app.title == output.title.trim() && app.description == output.description.trim() &&
                app.iconEmoji == output.icon?.trim()?.ifBlank { null } && app.category == output.category &&
                app.htmlContent == output.html
            ) return@withTransaction app
            val nextVersion = versionDao.maxVersionNumber(app.id) + 1
            val htmlHash = sha256(output.html)
            val updated = app.copy(
                title = output.title.trim(),
                description = output.description.trim(),
                htmlContent = output.html,
                sourceMessageId = sourceMessageId ?: app.sourceMessageId,
                iconEmoji = output.icon?.trim()?.ifBlank { null },
                category = output.category,
                permissionsJson = json.encodeToString(output.permissions),
                htmlHash = htmlHash,
                version = nextVersion,
                updatedAt = now,
            )
            dao.upsert(updated)
            versionDao.upsert(
                MiniAppVersionEntity(
                    appId = updated.id,
                    versionNumber = nextVersion,
                    htmlContent = updated.htmlContent,
                    htmlHash = htmlHash,
                    changeNote = changeNote?.trim()?.take(240) ?: "MiniApp revision",
                    createdAt = now,
                )
            )
            versionDao.pruneOldVersions(updated.id, MINI_APP_VERSION_KEEP_LIMIT)
            updated
        }
    }

    suspend fun upsert(entity: MiniAppEntity) = withDurableWrite {
        MiniAppHtmlValidator.validate(entity.htmlContent)
        database.withTransaction {
            dao.upsert(entity)
            versionDao.upsert(
                MiniAppVersionEntity(
                    appId = entity.id,
                    versionNumber = entity.version,
                    htmlContent = entity.htmlContent,
                    htmlHash = entity.htmlHash ?: sha256(entity.htmlContent),
                    changeNote = "Saved version",
                    createdAt = System.currentTimeMillis(),
                )
            )
            versionDao.pruneOldVersions(entity.id, MINI_APP_VERSION_KEEP_LIMIT)
        }
    }

    suspend fun delete(id: String, caller: MiniAppCaller? = null) = withDurableWrite {
        database.withTransaction {
            if (caller != null) authorized(id, caller, edit = true)
            dao.deleteById(id)
            grantDao.deleteForApp(id)
            versionDao.deleteForApp(id)
            auditLogDao.deleteForApp(id)
            sharedDataDao.deleteForApp(id)
            sharedDataDao.deleteForApp("__bot_access__:$id")
        }
    }

    fun observeVersions(appId: String): Flow<List<MiniAppVersionEntity>> = versionDao.observeForApp(appId)

    suspend fun getVersion(appId: String, versionNumber: Int): MiniAppVersionEntity? =
        versionDao.get(appId, versionNumber)

    suspend fun saveNewVersion(app: MiniAppEntity, htmlContent: String, changeNote: String? = null): MiniAppEntity =
        withDurableWrite {
            saveNewVersionInternal(app, htmlContent, changeNote)
        }

    private suspend fun saveNewVersionInternal(
        app: MiniAppEntity,
        htmlContent: String,
        changeNote: String?,
    ): MiniAppEntity {
        MiniAppHtmlValidator.validate(htmlContent)
        val now = System.currentTimeMillis()
        return database.withTransaction {
            val current = dao.getById(app.id)
                ?: throw MiniAppValidationException("MiniApp no longer exists")
            if (current.version != app.version) {
                throw MiniAppValidationException("MiniApp changed while the source editor was open")
            }
            val nextVersion = versionDao.maxVersionNumber(app.id) + 1
            val hash = sha256(htmlContent)
            val updated = current.copy(
                htmlContent = htmlContent,
                htmlHash = hash,
                version = nextVersion,
                updatedAt = now,
            )
            dao.upsert(updated)
            versionDao.upsert(
                MiniAppVersionEntity(
                    appId = app.id,
                    versionNumber = nextVersion,
                    htmlContent = htmlContent,
                    htmlHash = hash,
                    changeNote = changeNote,
                    createdAt = now,
                )
            )
            versionDao.pruneOldVersions(app.id, MINI_APP_VERSION_KEEP_LIMIT)
            updated
        }
    }

    suspend fun restoreVersion(
        appId: String,
        versionNumber: Int,
        expectedBaseVersion: Int? = null,
        caller: MiniAppCaller? = null,
    ): MiniAppEntity? = withDurableWrite {
        database.withTransaction {
            val app = if (caller == null) dao.getById(appId) ?: return@withTransaction null
                else authorized(appId, caller, edit = true)
            if (expectedBaseVersion != null && app.version != expectedBaseVersion) failMini("conflict")
            val version = versionDao.get(appId, versionNumber) ?: return@withTransaction null
            saveNewVersionInternal(app, version.htmlContent, "Restored from v$versionNumber")
        }
    }

    suspend fun setGrant(appId: String, permission: String, decision: MiniAppGrantDecision) = withDurableWrite {
        grantDao.upsert(
            MiniAppGrantEntity(
                appId = appId,
                permission = permission,
                decision = decision.name,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    suspend fun grants(appId: String): List<MiniAppGrantEntity> = grantDao.listForApp(appId)

    suspend fun grantDecision(appId: String, permission: String): MiniAppGrantDecision? {
        return grantDao.get(appId, permission)?.decision?.let {
            runCatching { MiniAppGrantDecision.valueOf(it) }.getOrNull()
        }
    }

    suspend fun markRun(id: String) = withDurableWrite { dao.markRun(id, System.currentTimeMillis()) }

    suspend fun setPinned(id: String, pinned: Boolean) =
        withDurableWrite { dao.setPinned(id, pinned, System.currentTimeMillis()) }

    internal suspend fun renameForTool(id: String, title: String, caller: MiniAppCaller) = withDurableWrite {
        database.withTransaction {
            val current = authorized(id, caller, edit = true)
            val clean = title.trim()
            require(clean.length in 1..40)
            rejectDuplicate(dao.listAll().filterNot { it.id == id }, clean, caller)
            dao.rename(id, clean, current.description, System.currentTimeMillis())
        }
    }

    suspend fun rename(id: String, title: String, description: String) = withDurableWrite {
        dao.rename(
            id = id,
            title = title.trim().take(40).ifBlank {
                context.getString(R.string.miniapp_untitled)
            },
            description = description.trim().take(120),
            updatedAt = System.currentTimeMillis(),
        )
    }

    suspend fun updateBoardSummary(id: String, summary: String) = withDurableWrite {
        dao.updateBoardSummary(id, summary.trim().take(500), System.currentTimeMillis())
    }

    fun observeAuditLogs(appId: String, limit: Int = 100): Flow<List<MiniAppAuditLogEntity>> =
        auditLogDao.observeForApp(appId, limit)

    suspend fun audit(
        appId: String,
        method: String,
        permission: MiniAppPermission,
        summary: String,
        payload: String,
    ) = withDurableWrite {
        auditLogDao.insert(
            MiniAppAuditLogEntity(
                id = Uuid.random().toString(),
                appId = appId,
                method = method,
                permission = permission.value,
                summary = summary.take(180),
                payloadHash = sha256(payload),
                createdAt = System.currentTimeMillis(),
            )
        )
    }

    // All page and agent operations share the Room transaction executor, including
    // legacy prefs commits. A prefs commit is not part of SQLite rollback.
    internal suspend fun request(
        caller: MiniAppCaller,
        name: String,
        args: JsonObject,
        legacy: Boolean = false,
        page: Boolean = false,
    ): JsonObject {
        val operation: suspend () -> JsonObject = {
            database.withTransaction {
                checkCaller(caller)
                if (name == "miniapp_list") {
                    val query = titleKey(args.miniString("query").orEmpty())
                    val id = args.miniString("appId")
                    val matches = dao.listAll().filter {
                        (id == null || it.id == id) && titleKey(it.title).contains(query)
                    }
                    return@withTransaction buildJsonObject { put("items", visible(matches, caller)) }
                }
                val id = args.required("appId")
                val view = args.miniString("view")
                val app = authorized(id, caller, edit = view == "source")
                when {
                    name == "miniapp_bind" -> {
                        if (!caller.canBind || caller.botId != null) failMini("denied")
                        val bot = args.required("botId")
                        if (bots?.findById(bot)?.id != bot) failMini("not_found")
                        val level = args.required("access")
                        val map = bindings(id).toMutableMap()
                        when (level) {
                            "none" -> map.remove(bot)
                            "data", "edit" -> map[bot] = JsonPrimitive(level)
                            else -> failMini("invalid_request")
                        }
                        savePrivate(id, "bots", JsonObject(map))
                        buildJsonObject {
                            put("ok", true)
                            put("appId", id)
                            put("botId", bot)
                            put("access", level)
                        }
                    }
                    name == "miniapp_read" && view == "source" -> buildJsonObject {
                        put("appId", id)
                        put("version", app.version)
                        put("htmlHash", app.htmlHash ?: sha256(app.htmlContent))
                        val (html, nextOffset) = segment(safePluginText(app.htmlContent), args.offset())
                        put("nextOffset", nextOffset)
                        put("output", buildJsonObject {
                            put("title", app.title)
                            put("description", app.description)
                            put("category", app.category)
                            put("icon", app.iconEmoji)
                            put("permissions", Json.encodeToJsonElement(toCardRef(app).permissions))
                            put("html", html)
                        })
                    }
                    else -> {
                        val declared = toCardRef(app).permissions.toSet()
                        val grants = grants(id).associate { it.permission to MiniAppGrantDecision.valueOf(it.decision) }
                        val sandbox = MiniAppSandbox(id, declared, settingProvider = setting, grantDecision = grants::get)
                        val stores = listOf(MiniAppPermission.SharedStore, MiniAppPermission.Storage).filter {
                            it.value in declared && sandbox.isGloballyEnabled(it) && grants[it.value] != MiniAppGrantDecision.DENY
                        }
                        MiniAppData(id, storage, sharedDataDao, ::sha256).run(
                            name, args, stores, legacy, page,
                        )
                    }
                }
            }
        }
        return if (name == "miniapp_bind" || name == "miniapp_data_write") withDurableWrite(operation) else operation()
    }

    internal suspend fun levelFor(id: String, caller: MiniAppCaller): String? {
        checkCaller(caller)
        if (dao.getById(id) == null) return null
        return access(id, caller)
    }

    internal suspend fun authorized(appId: String, caller: MiniAppCaller, edit: Boolean): MiniAppEntity {
        checkCaller(caller)
        val app = dao.getById(appId) ?: failMini("not_found")
        val level = access(appId, caller) ?: failMini("denied")
        if (edit && level != "edit") failMini("denied")
        return app
    }

    private fun checkCaller(caller: MiniAppCaller) {
        if (!setting().enabled || (caller.botId != null && bots?.findById(caller.botId) == null)) failMini("denied")
    }

    private suspend fun access(id: String, caller: MiniAppCaller): String? {
        val botId = caller.botId ?: return "edit"
        return bindings(id)[botId]?.jsonPrimitive?.content?.takeIf { it == "data" || it == "edit" }
    }

    private suspend fun bindings(id: String) = privateValue(id, "bots")?.jsonObject ?: JsonObject(emptyMap())

    private suspend fun privateValue(id: String, key: String) =
        sharedDataDao.get("__bot_access__:$id", key)?.let { Json.parseToJsonElement(it.value) }

    private suspend fun savePrivate(id: String, key: String, value: JsonElement) {
        sharedDataDao.upsert(MiniAppSharedDataEntity(
            "__bot_access__:$id", key, value.toString(), id, System.currentTimeMillis(),
        ))
    }

    private suspend fun visible(apps: List<MiniAppEntity>, caller: MiniAppCaller) = JsonArray(apps.mapNotNull { app ->
        val level = access(app.id, caller) ?: return@mapNotNull null
        buildJsonObject {
            put("appId", app.id)
            put("title", app.title)
            put("description", app.description)
            put("version", app.version)
            put("htmlHash", app.htmlHash ?: sha256(app.htmlContent))
            put("permissions", Json.encodeToJsonElement(toCardRef(app).permissions))
            put("access", level)
        }
    })

    private suspend fun rejectDuplicate(apps: List<MiniAppEntity>, title: String, caller: MiniAppCaller) {
        val matches = apps.filter { titleKey(it.title) == titleKey(title) }
        if (matches.isNotEmpty()) {
            val candidates = visible(matches, caller)
            throw MiniAppBridgeException("already_exists", "MiniApp already exists", candidates)
        }
    }

    private fun titleKey(title: String) = title.trim().replace(Regex("""[\s\p{Z}]+"""), " ")
        .map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")

    fun toCardRef(entity: MiniAppEntity): MiniAppCardRef {
        val permissions = runCatching {
            json.decodeFromString<List<String>>(entity.permissionsJson)
        }.getOrDefault(emptyList())
        return MiniAppCardRef(
            appId = entity.id,
            title = entity.title,
            description = entity.description,
            iconEmoji = entity.iconEmoji,
            category = entity.category,
            permissions = permissions,
            htmlHash = entity.htmlHash,
            version = entity.version,
        )
    }

    fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private suspend fun <T> withDurableWrite(block: suspend () -> T): T {
        val gate = restoreWriteGate
        return if (gate == null) block() else gate.withCurrentWriterOrCancel(block)
    }
}
