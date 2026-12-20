package app.amber.feature.plugin

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

class PluginFileStoreException(
    val code: String,
    override val message: String,
) : IllegalStateException(message)

@Serializable
private data class PluginStateEntry(
    val enabled: Boolean,
    val installedAtMs: Long,
    val updatedAtMs: Long,
    val events: Map<String, PluginEventState> = emptyMap(),
    val historyGrantHash: String? = null,
)

@Serializable
private data class PluginStateFile(
    val schema: String = PluginLimits.STATE_SCHEMA_VERSION,
    val plugins: Map<String, PluginStateEntry> = emptyMap(),
)

/**
 * Plugin-scoped persistent KV store (max 1 MiB per plugin, §1.3).
 *
 * - Disk-backed under `<baseDirectory>/plugins/.data/<pluginId>.json` for installed plugins.
 * - Ephemeral in-memory for `plugin_test` so candidate tests never pollute disk.
 */
class PluginKVStore private constructor(
    private val file: File?,
    private val pluginLiveDir: File?,
    private val lock: Any,
    private val isCurrent: (() -> Boolean)? = null,
) {
    private val memory = linkedMapOf<String, JsonElement>()

    fun get(key: String): String? = synchronized(lock) {
        if (key.isEmpty()) return null
        val map = runCatching { loadLocked() }.getOrNull() ?: return null
        val value = map[key] ?: return null
        canonicalJsonString(value)
    }

    /** Returns null on success or a human-readable error message on failure. */
    fun set(key: String, valueJson: String): String? {
        if (key.isEmpty()) return "key 不能为空。"
        val parsed = runCatching { PluginJsonCodec.parseToJsonElement(valueJson) }.getOrNull()
            ?: return "value 不是合法 JSON。"
        return synchronized(lock) {
            runCatching {
                val map = loadLocked().toMutableMap()
                map[key] = parsed
                saveLocked(map)
                null
            }.getOrElse { it.message ?: "写入插件存储失败。" }
        }
    }

    fun delete(key: String): Boolean = synchronized(lock) {
        if (key.isEmpty()) return false
        val map = runCatching { loadLocked().toMutableMap() }.getOrNull() ?: return false
        if (map.remove(key) == null) return false
        runCatching { saveLocked(map); true }.getOrDefault(false)
    }

    fun keys(): List<String> = synchronized(lock) {
        runCatching { loadLocked().keys.sorted() }.getOrDefault(emptyList())
    }

    private fun loadLocked(): Map<String, JsonElement> {
        val target = file ?: return memory
        // Same lock as package replacement: a stale event cannot overwrite the new snapshot.
        if (isCurrent?.invoke() == false) throw PluginFileStoreException("plugin_changed", "插件已停用或更新。")
        val live = pluginLiveDir
        if (live != null && (!live.exists() || Files.isSymbolicLink(live.toPath()))) {
            throw PluginFileStoreException("invalid_path", "插件目录不存在或不安全。")
        }
        val path = target.toPath()
        if (Files.isSymbolicLink(path.parent) || Files.isSymbolicLink(path.parent.parent) || Files.isSymbolicLink(path)) {
            throw PluginFileStoreException("invalid_path", "插件数据文件不能是符号链接。")
        }
        if (!target.exists()) return emptyMap()
        val parsed = PluginJsonCodec.parseToJsonElement(target.readText(Charsets.UTF_8)) as? JsonObject
            ?: throw PluginFileStoreException("invalid_kv", "插件 KV 数据已损坏。")
        return parsed
    }

    private fun saveLocked(map: Map<String, JsonElement>) {
        val encoded = canonicalJsonString(JsonObject(map)).toByteArray(Charsets.UTF_8)
        if (encoded.size > PluginLimits.MAX_KV_BYTES) {
            throw PluginFileStoreException(
                "quota_exceeded",
                "插件存储超过 ${PluginLimits.MAX_KV_BYTES} 字节上限。",
            )
        }
        val target = file
        if (target == null) {
            memory.clear()
            memory.putAll(map)
            return
        }
        val parent = target.parentFile ?: error("Missing KV parent directory")
        parent.mkdirs()
        val tmp = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeBytes(encoded)
            if (!tmp.renameTo(target)) throw PluginFileStoreException("io_error", "插件数据保存失败。")
        } finally {
            tmp.delete()
        }
    }

    companion object {
        fun forInstalledPlugin(baseDirectory: File, pluginId: String, isCurrent: (() -> Boolean)? = null): PluginKVStore {
            require(PluginNames.isValidPluginId(pluginId))
            val pluginsDir = File(baseDirectory, "plugins")
            return PluginKVStore(
                file = File(File(pluginsDir, ".data"), "$pluginId.json"),
                pluginLiveDir = File(pluginsDir, pluginId),
                lock = PluginFileStore.mutationLock,
                isCurrent = isCurrent,
            )
        }

        fun ephemeral(): PluginKVStore = PluginKVStore(
            file = null,
            pluginLiveDir = null,
            lock = Any(),
        )
    }
}

/**
 * Lightweight on-device plugin file store (`<baseDirectory>/plugins/`).
 *
 * Mirrors iOS `IOSPluginFileStore`: single-file `state.json`, per-plugin KV under `.data/<id>.json`,
 * clean ancestor-symlink resolution (e.g. `/var` <-> `/private/var`), and zero heavy quarantine
 * ceremony blocking normal install or invocation.
 */
class PluginFileStore(
    val baseDirectory: File,
) {
    private val changes = MutableStateFlow(0L)
    internal val revision = changes.asStateFlow()

    val pluginsDirectory: File get() = File(baseDirectory, "plugins")
    val stateFile: File get() = File(pluginsDirectory, "state.json")
    val dataDirectory: File get() = File(pluginsDirectory, ".data")

    fun kvStoreFor(pluginId: String): PluginKVStore = PluginKVStore.forInstalledPlugin(baseDirectory, pluginId)

    fun validateCandidate(files: Map<String, ByteArray>): PluginPackage = makePackage(files)

    fun decodeZipArchive(archiveBytes: ByteArray): Map<String, ByteArray> {
        val files = linkedMapOf<String, ByteArray>()
        var totalBytes = 0
        ZipInputStream(ByteArrayInputStream(archiveBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val rawName = entry.name.trim().removePrefix("./")
                if (!PluginNames.isCanonicalPackagePath(rawName) || !PluginNames.isAllowedPackagePath(rawName)) {
                    throw PluginFileStoreException("invalid_path", "归档包含非法或不受支持的路径：$rawName。")
                }
                if (files.size >= PluginLimits.MAX_FILES) {
                    throw PluginFileStoreException("file_budget_exceeded", "插件包超过最大文件数上限。")
                }
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var fileBytes = 0
                while (true) {
                    val read = zis.read(buf)
                    if (read <= 0) break
                    fileBytes += read
                    totalBytes += read
                    if (fileBytes > PluginLimits.MAX_FILE_BYTES || totalBytes > PluginLimits.MAX_PACKAGE_BYTES) {
                        throw PluginFileStoreException("file_budget_exceeded", "插件包超过单文件或总大小上限。")
                    }
                    out.write(buf, 0, read)
                }
                if (rawName in files) throw PluginFileStoreException("invalid_path", "归档包含重复文件：$rawName。")
                files[rawName] = out.toByteArray()
                zis.closeEntry()
            }
        }
        if (files.isEmpty()) {
            throw PluginFileStoreException("archive_invalid", "插件归档为空。")
        }
        return files
    }

    /**
     * Reads all package files from a directory on disk, resolving ancestor symlinks cleanly
     * (e.g. `/var` <-> `/private/var`) while rejecting symlinks inside the package itself.
     */
    fun readPackageFilesFromDirectory(directory: File): Map<String, ByteArray> {
        if (!directory.exists()) {
            throw PluginFileStoreException("missing", "插件目录不存在：${directory.path}")
        }
        if (Files.isSymbolicLink(directory.toPath())) {
            throw PluginFileStoreException("invalid_path", "插件根目录不能是符号链接：${directory.name}")
        }
        if (!directory.isDirectory) {
            throw PluginFileStoreException("missing", "路径不是目录：${directory.path}")
        }
        val canonicalRoot = directory.toPath().toRealPath()
        val files = linkedMapOf<String, ByteArray>()
        var totalBytes = 0

        fun walk(current: java.nio.file.Path) {
            Files.newDirectoryStream(current).use { stream ->
                val children = stream.toList().sortedBy { it.fileName.toString() }
                for (child in children) {
                    if (Files.isSymbolicLink(child)) {
                        throw PluginFileStoreException("invalid_path", "插件包内不允许符号链接：${child.fileName}")
                    }
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                        walk(child)
                    } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                        val realChild = child.toRealPath()
                        if (!realChild.startsWith(canonicalRoot)) {
                            throw PluginFileStoreException("invalid_path", "文件路径逃逸插件根目录：${child.fileName}")
                        }
                        val relPath = canonicalRoot.relativize(realChild).toString().replace('\\', '/')
                        if (!PluginNames.isCanonicalPackagePath(relPath) || !PluginNames.isAllowedPackagePath(relPath)) {
                            throw PluginFileStoreException("invalid_path", "插件路径不安全或不受支持：$relPath。")
                        }
                        if (files.size >= PluginLimits.MAX_FILES) {
                            throw PluginFileStoreException("file_budget_exceeded", "插件包超过最大文件数上限。")
                        }
                        if (Files.size(realChild) > PluginLimits.MAX_FILE_BYTES) {
                            throw PluginFileStoreException("file_budget_exceeded", "文件超过单文件大小上限：$relPath。")
                        }
                        val bytes = Files.readAllBytes(realChild)
                        totalBytes += bytes.size
                        if (bytes.size > PluginLimits.MAX_FILE_BYTES || totalBytes > PluginLimits.MAX_PACKAGE_BYTES) {
                            throw PluginFileStoreException("file_budget_exceeded", "插件包超过单文件或总大小上限。")
                        }
                        files[relPath] = bytes
                    }
                }
            }
        }

        walk(canonicalRoot)
        return files
    }

    fun applyPlugin(
        files: Map<String, ByteArray>,
        enable: Boolean = true,
        expectedBaseHash: String? = null,
        expectedCandidateHash: String? = null,
    ): PluginApplyReceipt = synchronized(mutationLock) {
        checkPluginsDirectory()
        val candidate = makePackage(files)
        val normExpectedCandidate = expectedCandidateHash?.trim()?.ifEmpty { null }
        if (normExpectedCandidate != null && candidate.hash != normExpectedCandidate) {
            throw PluginFileStoreException("candidate_changed", "候选插件已在预览后发生变化，请重新校验。")
        }
        val base = runCatching { readLivePlugin(candidate.manifest.id) }.getOrNull()
        val normExpectedBase = expectedBaseHash?.trim()?.ifEmpty { null }
        if (normExpectedBase != null && base?.hash != normExpectedBase) {
            throw PluginFileStoreException("base_changed", "现网插件已在预览后发生变化，请重新校验。")
        }

        val nowMs = System.currentTimeMillis()
        val state = loadStateFile()
        val existingEntry = state.plugins[candidate.manifest.id]
        val wasEnabled = existingEntry?.enabled ?: false
        val grant = candidate.hash.takeIf { candidate.manifest.capabilities.historyRead }
        val newGrant = grant != null && existingEntry?.historyGrantHash != grant
        val expanded = base == null || permissionsExpanded(base, candidate) || newGrant

        val events = candidate.manifest.events.associate { spec ->
            val previous = base?.manifest?.events?.find { it.id == spec.id }
            val saved = existingEntry?.events?.get(spec.id)?.takeIf {
                previous?.kind == spec.kind && previous?.event == spec.event
            } ?: PluginEventState()
            spec.id to saved.reset().scheduled(spec, nowMs)
        }
        val updated = state.copy(
            plugins = state.plugins + (candidate.manifest.id to PluginStateEntry(
                enabled = enable,
                installedAtMs = existingEntry?.installedAtMs ?: nowMs,
                updatedAtMs = maxOf(nowMs, (existingEntry?.updatedAtMs ?: 0L) + 1),
                events = events,
                historyGrantHash = grant,
            )),
        )
        if (base?.hash == candidate.hash) {
            val changed = wasEnabled != enable || existingEntry == null || existingEntry.events != events || newGrant
            if (changed || events.isNotEmpty()) saveStateFile(updated)
            return@synchronized PluginApplyReceipt(
                id = candidate.manifest.id,
                hash = candidate.hash,
                changed = changed,
                enabled = enable,
                permissionExpanded = newGrant,
            )
        }

        pluginsDirectory.mkdirs()
        val staging = File(pluginsDirectory, ".${candidate.manifest.id}-stage-${UUID.randomUUID()}")
        val live = pluginDirectory(candidate.manifest.id)
        val backup = File(pluginsDirectory, ".${candidate.manifest.id}-old-${UUID.randomUUID()}")
        try {
            writePackage(candidate, staging)
            if (Files.isSymbolicLink(live.toPath()) || (live.exists() && !live.renameTo(backup))) {
                throw PluginFileStoreException("io_error", "无法安全替换插件目录。")
            }
            try {
                if (!staging.renameTo(live)) throw PluginFileStoreException("io_error", "无法移动暂存插件目录。")
                saveStateFile(updated)
            } catch (failure: Exception) {
                if (!staging.exists()) live.renameTo(staging)
                if (backup.exists()) backup.renameTo(live)
                throw failure
            }
            if (backup.exists()) backup.deleteRecursively()
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }

        PluginApplyReceipt(
            id = candidate.manifest.id,
            hash = candidate.hash,
            changed = true,
            enabled = enable,
            permissionExpanded = expanded,
        )
    }

    fun readLivePlugin(id: String): PluginPackage = synchronized(mutationLock) {
        checkPluginsDirectory()
        if (!PluginNames.isValidPluginId(id)) {
            throw PluginFileStoreException("invalid_plugin_id", "插件 id 无效。")
        }
        val pkg = makePackage(readPackageFilesFromDirectory(pluginDirectory(id)))
        if (pkg.manifest.id != id) {
            throw PluginFileStoreException("invalid_manifest", "清单 id 与插件目录 $id 不一致。")
        }
        pkg
    }

    // A workspace candidate cannot borrow an installed plugin's grant by reusing its id.
    internal fun canReadHistory(pkg: PluginPackage): Boolean = synchronized(mutationLock) {
        if (!pkg.manifest.capabilities.historyRead) return false
        val id = pkg.manifest.id
        val entry = loadStateFile().plugins[id] ?: return false
        entry.enabled && entry.historyGrantHash == pkg.hash && readLivePlugin(id).hash == pkg.hash
    }

    fun requireEnabled(pkg: PluginPackage) = synchronized(mutationLock) {
        val id = pkg.manifest.id
        if (loadStateFile().plugins[id]?.enabled == false || readLivePlugin(id).hash != pkg.hash) {
            throw PluginFileStoreException("plugin_changed", "插件已停用或更新，请重新搜索工具。")
        }
    }

    fun listInventory(): PluginInventory = synchronized(mutationLock) {
        if (!pluginsDirectory.exists() || Files.isSymbolicLink(pluginsDirectory.toPath())) {
            return@synchronized PluginInventory(emptyList(), emptyList())
        }
        val state = runCatching { loadStateFile() }.getOrNull()
        val entries = pluginsDirectory.listFiles()?.sortedBy { it.name }.orEmpty()
        val installed = mutableListOf<InstalledPlugin>()
        val unreadable = mutableListOf<UnreadablePlugin>()

        for (entry in entries) {
            val name = entry.name
            if (name.startsWith(".") || name == "state.json") continue
            if (!entry.isDirectory && !Files.isSymbolicLink(entry.toPath())) continue
            if (!PluginNames.isValidPluginId(name)) {
                unreadable += UnreadablePlugin(id = name, reason = "插件 id 无效。")
                continue
            }
            runCatching { readLivePlugin(name) }
                .onSuccess { pkg ->
                    val record = state?.plugins?.get(name)
                    installed += InstalledPlugin(
                        pkg = pkg,
                        isEnabled = state != null && record?.enabled != false,
                        installedAtMs = record?.installedAtMs ?: 0L,
                        updatedAtMs = record?.updatedAtMs ?: 0L,
                        eventStates = record?.events.orEmpty(),
                        historyGranted = record?.enabled == true && record.historyGrantHash == pkg.hash &&
                            pkg.manifest.capabilities.historyRead,
                    )
                }
                .onFailure { err ->
                    unreadable += UnreadablePlugin(id = name, reason = err.message ?: "无法读取插件。")
                }
        }
        PluginInventory(installed = installed, unreadable = unreadable)
    }

    fun listInstalled(): List<InstalledPlugin> = listInventory().installed

    fun listEnabled(): List<InstalledPlugin> = listInstalled().filter { it.isEnabled }

    internal fun isCurrent(plugin: InstalledPlugin, id: String): Boolean = synchronized(mutationLock) {
        checkPluginsDirectory()
        val state = loadStateFile().plugins[plugin.pkg.manifest.id] ?: return false
        state.enabled && state.updatedAtMs == plugin.updatedAtMs && state.events[id] == plugin.eventStates[id]
    }

    // Ignore late JS results after replacement, disable, deletion or a concurrent control change.
    internal fun saveEvent(plugin: InstalledPlugin, id: String, value: PluginEventState): Boolean =
        synchronized(mutationLock) {
            checkPluginsDirectory()
            val key = plugin.pkg.manifest.id
            val file = loadStateFile()
            val current = file.plugins[key] ?: return false
            if (current.updatedAtMs != plugin.updatedAtMs || current.events[id] != plugin.eventStates[id]) return false
            val updated = current.copy(events = current.events + (id to value))
            saveStateFile(file.copy(plugins = file.plugins + (key to updated)))
            true
        }

    fun setHistoryGranted(id: String, granted: Boolean) = synchronized(mutationLock) {
        val live = readLivePlugin(id)
        val state = loadStateFile()
        val current = state.plugins[id] ?: throw PluginFileStoreException("missing", "插件状态不存在：$id。")
        val updated = current.copy(
            historyGrantHash = if (granted && live.manifest.capabilities.historyRead) live.hash else null,
            updatedAtMs = maxOf(System.currentTimeMillis(), current.updatedAtMs + 1),
        )
        saveStateFile(state.copy(plugins = state.plugins + (id to updated)))
    }

    fun setPluginEnabled(
        id: String,
        enabled: Boolean,
        expectedHash: String? = null,
    ): PluginLifecycleReceipt = synchronized(mutationLock) {
        if (!PluginNames.isValidPluginId(id)) {
            throw PluginFileStoreException("invalid_plugin_id", "插件 id 无效。")
        }
        val live = readLivePlugin(id)
        val normExpected = expectedHash?.trim()?.ifEmpty { null }
        if (normExpected != null && live.hash != normExpected) {
            throw PluginFileStoreException("base_changed", "插件已发生变化，请刷新后再操作。")
        }
        val state = loadStateFile()
        val existing = state.plugins[id]
        val wasEnabled = existing?.enabled ?: true
        val nowMs = System.currentTimeMillis()
        if (wasEnabled != enabled || existing == null) {
            val updated = state.copy(
                plugins = state.plugins + (
                    id to PluginStateEntry(
                        enabled = enabled,
                        installedAtMs = existing?.installedAtMs ?: nowMs,
                        updatedAtMs = maxOf(nowMs, (existing?.updatedAtMs ?: 0L) + 1),
                        historyGrantHash = existing?.historyGrantHash,
                        events = live.manifest.events.associate { spec ->
                            val saved = existing?.events?.get(spec.id) ?: PluginEventState()
                            spec.id to if (enabled) saved.reset().scheduled(spec, nowMs) else saved
                        },
                    )
                ),
            )
            saveStateFile(updated)
        }
        PluginLifecycleReceipt(id = id, hash = live.hash, changed = wasEnabled != enabled)
    }

    fun deletePlugin(
        id: String,
        expectedHash: String? = null,
    ): PluginLifecycleReceipt = synchronized(mutationLock) {
        checkPluginsDirectory()
        if (!PluginNames.isValidPluginId(id)) {
            throw PluginFileStoreException("invalid_plugin_id", "插件 id 无效。")
        }
        val liveDir = pluginDirectory(id)
        val state = loadStateFile()
        val existsOnDisk = liveDir.exists() || Files.isSymbolicLink(liveDir.toPath())
        val existsInState = id in state.plugins
        if (!existsOnDisk && !existsInState) {
            throw PluginFileStoreException("missing", "插件不存在：$id。")
        }
        val liveHash = runCatching { readLivePlugin(id).hash }.getOrDefault("")
        val normExpected = expectedHash?.trim()?.ifEmpty { null }
        if (normExpected != null && liveHash != normExpected) {
            throw PluginFileStoreException("base_changed", "插件已发生变化，请刷新后再删除。")
        }
        if (existsOnDisk) {
            if (Files.isSymbolicLink(liveDir.toPath())) {
                Files.delete(liveDir.toPath())
            } else if (!liveDir.deleteRecursively()) {
                throw PluginFileStoreException("io_error", "无法删除插件目录。")
            }
        }
        if (existsInState) {
            saveStateFile(state.copy(plugins = state.plugins - id))
        }
        if (!Files.isSymbolicLink(dataDirectory.toPath())) {
            File(dataDirectory, "$id.json").delete()
        }
        PluginLifecycleReceipt(id = id, hash = liveHash, changed = true)
    }

    private fun makePackage(rawFiles: Map<String, ByteArray>): PluginPackage {
        if (rawFiles.isEmpty() || rawFiles.size > PluginLimits.MAX_FILES) {
            throw PluginFileStoreException("file_budget_exceeded", "插件包为空或超过最大文件数上限。")
        }
        val files = linkedMapOf<String, ByteArray>()
        var totalBytes = 0
        for ((path, data) in rawFiles) {
            if (!PluginNames.isCanonicalPackagePath(path) || !PluginNames.isAllowedPackagePath(path)) {
                throw PluginFileStoreException("invalid_path", "插件路径不安全或不受支持：$path。")
            }
            if (data.size > PluginLimits.MAX_FILE_BYTES) {
                throw PluginFileStoreException("file_budget_exceeded", "文件超过单文件大小上限：$path。")
            }
            totalBytes += data.size
            if (totalBytes > PluginLimits.MAX_PACKAGE_BYTES) {
                throw PluginFileStoreException("file_budget_exceeded", "插件包超过总大小上限。")
            }
            files[path] = data
        }
        val manifestBytes = files["plugin.json"]
            ?: throw PluginFileStoreException("invalid_manifest", "缺少 plugin.json。")
        val manifest = runCatching { PluginManifest.decode(manifestBytes) }.getOrElse { err ->
            throw PluginFileStoreException("invalid_manifest", "plugin.json 解析失败：${err.message}")
        }
        if (!PluginNames.isValidPluginId(manifest.id)) {
            throw PluginFileStoreException("invalid_plugin_id", "插件 id「${manifest.id}」无效。")
        }
        // Canonicalize the original JSON so legacy extension fields survive a round trip.
        val original = PluginJsonCodec.parseToJsonElement(manifestBytes.toString(Charsets.UTF_8))
        val historyRead = ((original as? JsonObject)?.get("capabilities") as? JsonObject)?.get("historyRead")
        if (historyRead != null && historyRead != kotlinx.serialization.json.JsonPrimitive(true) &&
            historyRead != kotlinx.serialization.json.JsonPrimitive(false)) {
            throw PluginFileStoreException("invalid_manifest", "plugin.json.capabilities.historyRead 必须为布尔值")
        }
        files["plugin.json"] = canonicalJsonString(original).toByteArray(Charsets.UTF_8)

        val scripts = linkedMapOf<String, String>()
        for (path in files.keys.sorted()) {
            if (path.endsWith(".js")) {
                scripts[path] = files.getValue(path).toString(Charsets.UTF_8)
            }
        }

        val validation = PluginValidator.validate(manifest = manifest, scripts = scripts)
        if (!validation.isValid) {
            throw PluginFileStoreException("validation_failed", validation.issues.joinToString("；"))
        }

        val fileHashes = files.mapValues { (_, data) -> sha256Hex(data) }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(PluginLimits.PACKAGE_HASH_DOMAIN)
        for (path in files.keys.sorted()) {
            val data = files.getValue(path)
            val pathBytes = path.toByteArray(Charsets.UTF_8)
            digest.update(longBytes(pathBytes.size.toLong()))
            digest.update(pathBytes)
            digest.update(longBytes(data.size.toLong()))
            digest.update(data)
        }
        val packageHash = digest.digest().joinToString("") { "%02x".format(it) }
        return PluginPackage(
            manifest = manifest,
            tools = validation.tools,
            primitiveTools = validation.primitiveTools,
            hash = packageHash,
            fileHashes = fileHashes,
            files = files,
        )
    }

    private fun writePackage(pkg: PluginPackage, destination: File) {
        destination.mkdirs()
        for (path in pkg.files.keys.sorted()) {
            val target = File(destination, path)
            target.parentFile?.mkdirs()
            target.writeBytes(pkg.files.getValue(path))
        }
    }

    private fun loadStateFile(): PluginStateFile {
        if (Files.isSymbolicLink(stateFile.toPath())) {
            throw PluginFileStoreException("invalid_path", "state.json 不能是符号链接。")
        }
        if (!stateFile.exists()) return PluginStateFile()
        return PluginJsonCodec.decodeFromString(PluginStateFile.serializer(), stateFile.readText(Charsets.UTF_8))
    }

    private fun saveStateFile(state: PluginStateFile) {
        pluginsDirectory.mkdirs()
        val encoded = PluginJsonCodec.encodeToString(PluginStateFile.serializer(), state)
        val tmp = File(pluginsDirectory, ".state-${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(stateFile)) throw PluginFileStoreException("io_error", "插件状态保存失败。")
            changes.value++
        } finally {
            tmp.delete()
        }
    }

    private fun checkPluginsDirectory() {
        if (Files.isSymbolicLink(pluginsDirectory.toPath())) {
            throw PluginFileStoreException("invalid_path", "plugins 目录不能是符号链接。")
        }
    }

    private fun pluginDirectory(id: String): File = File(pluginsDirectory, id)

    companion object {
        internal val mutationLock = Any()

        private fun permissionsExpanded(old: PluginPackage, new: PluginPackage): Boolean {
            val oldCaps = old.manifest.capabilities
            val newCaps = new.manifest.capabilities
            return !old.primitiveTools.containsAll(new.primitiveTools) ||
                !oldCaps.workspaceReadPrefixes.toSet().containsAll(newCaps.workspaceReadPrefixes) ||
                !oldCaps.workspaceWritePrefixes.toSet().containsAll(newCaps.workspaceWritePrefixes) ||
                !oldCaps.networkDomains.toSet().containsAll(newCaps.networkDomains) ||
                !oldCaps.webMountActions.toSet().containsAll(newCaps.webMountActions) ||
                !oldCaps.localRuntimes.toSet().containsAll(newCaps.localRuntimes)
        }

        private fun sha256Hex(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

        private fun longBytes(value: Long): ByteArray =
            ByteBuffer.allocate(8).putLong(value).array()
    }
}
