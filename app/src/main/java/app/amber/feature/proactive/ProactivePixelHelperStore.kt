package app.amber.feature.proactive

import android.content.Context
import app.amber.core.infra.AppScope
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.subagent.SubAgentPixelSpriteCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persists Dragon-Quest pixel helper bindings for cloud proactive cards, monitors,
 * and wakeups in private app storage (`noBackupFilesDir/proactive_pixel_helpers.json`),
 * keeping zero Room schema changes and ZERO synchronous disk I/O on the main thread
 * or inside Compose rendering.
 */
class ProactivePixelHelperStore private constructor(
    storageFileProvider: () -> File,
    appScope: AppScope?,
) {
    constructor(storageFile: File, appScope: AppScope? = null) : this({ storageFile }, appScope)

    constructor(
        context: Context,
        appScope: AppScope? = null,
    ) : this(
        storageFileProvider = { File(context.noBackupFilesDir, STORAGE_FILE_NAME) },
        appScope = appScope,
    )

    private val storageFile by lazy(storageFileProvider)
    private val json = Json { ignoreUnknownKeys = true }
    private val ioMutex = Mutex()
    private val _bindings = MutableStateFlow<Map<String, String>>(emptyMap())
    val bindings: StateFlow<Map<String, String>> = _bindings.asStateFlow()

    private var loadedFromDisk = false

    init {
        appScope?.launch(Dispatchers.IO) {
            loadFromDiskIfNeeded()
        }
    }

    /** Pure in-memory read safe for Compose composition. */
    fun helperNameOrFallback(bindingKey: String): String {
        val normalized = normalizeKey(bindingKey)
        if (normalized.isEmpty()) return SubAgentPixelSpriteCatalog.spriteName("proactive:default")
        val bound = _bindings.value[normalized]
        if (!bound.isNullOrBlank()) return bound
        return SubAgentPixelSpriteCatalog.spriteName("proactive:$normalized")
    }

    fun existingBinding(bindingKey: String): String? =
        _bindings.value[normalizeKey(bindingKey)]?.takeIf { it.isNotBlank() }

    /**
     * Asynchronously ensures a durable random DQ helper name is bound for [bindingKey].
     * Always executes disk reads/writes on [Dispatchers.IO].
     */
    suspend fun ensureBinding(bindingKey: String): String = withContext(Dispatchers.IO) {
        val normalized = normalizeKey(bindingKey)
        if (normalized.isEmpty()) return@withContext SubAgentPixelSpriteCatalog.spriteName("proactive:default")
        ioMutex.withLock {
            loadFromDiskLocked()
            val current = _bindings.value
            current[normalized]?.takeIf { it.isNotBlank() }?.let { return@withLock it }

            val activeValues = current.values.toSet()
            val assigned = SubAgentPixelSpriteCatalog.pickRandomNickname(excluding = activeValues)
            val updated = LinkedHashMap(current).apply {
                put(normalized, assigned)
                while (size > MAX_PERSISTED_BINDINGS) {
                    val oldest = keys.firstOrNull() ?: break
                    remove(oldest)
                }
            }
            if (!persistLocked(updated)) return@withLock helperNameOrFallback(normalized)
            _bindings.value = updated
            assigned
        }
    }

    private suspend fun loadFromDiskIfNeeded() {
        ioMutex.withLock { loadFromDiskLocked() }
    }

    private fun loadFromDiskLocked() {
        if (loadedFromDisk) return
        loadedFromDisk = true
        if (!storageFile.isFile) return
        val decoded = runCatching {
            json.decodeFromString<Map<String, String>>(storageFile.readText())
        }.getOrNull() ?: return
        if (decoded.isNotEmpty()) {
            val merged = LinkedHashMap(decoded)
            merged.putAll(_bindings.value)
            _bindings.value = merged
        }
    }

    private fun persistLocked(map: Map<String, String>): Boolean =
        runCatching {
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            try {
                tmp.writeText(json.encodeToString(map))
                tmp.renameTo(storageFile)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }.getOrDefault(false)

    companion object {
        private const val STORAGE_FILE_NAME = "proactive_pixel_helpers.json"
        private const val MAX_PERSISTED_BINDINGS = 256

        fun bindingKeyForCard(card: ProactiveCard): String {
            val topic = card.meta.topicKey.trim()
            if (topic.isNotEmpty()) return "topic:$topic"
            val category = card.meta.category.trim()
            val title = card.meta.title.trim()
            if (category.isNotEmpty() && title.isNotEmpty()) return "card:$category:$title"
            return "signal:${card.signalId.trim()}"
        }

        private fun normalizeKey(raw: String): String = raw.trim().lowercase()
    }
}
