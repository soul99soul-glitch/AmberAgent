package app.amber.feature.macgateway

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Local source pointer recorded when Android continues an incoming handoff (Phase 2 §1.3 #3 & #4).
 * Stored in lightweight app-private SharedPreferences (zero Room schema changes).
 */
@Serializable
data class HandoffOriginPointer(
    val sourceDeviceId: String,
    val sourceDeviceName: String,
    val sourceConversationId: String? = null,
    val createdAtMs: Long = 0L,
    val importedThroughMessageId: String? = null,
)

object HandoffOriginStore {
    private const val PREFS_NAME = "amber_handoff_origins"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 64

    private val lock = Any()
    private val mapSerializer = MapSerializer(String.serializer(), HandoffOriginPointer.serializer())
    private val _origins = MutableStateFlow<Map<String, HandoffOriginPointer>>(emptyMap())
    val origins: StateFlow<Map<String, HandoffOriginPointer>> = _origins.asStateFlow()

    @Volatile
    private var loadedFromPrefs = false

    fun load(context: Context): Map<String, HandoffOriginPointer> = synchronized(lock) {
        if (!loadedFromPrefs) {
            val raw = runCatching {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_ENTRIES, null)
            }.getOrNull()
            val decoded = raw?.let {
                runCatching { MacGatewayJson.decodeFromString(mapSerializer, it) }.getOrNull()
            }.orEmpty()
            _origins.value = decoded
            loadedFromPrefs = true
        }
        _origins.value
    }

    fun get(context: Context?, conversationId: String): HandoffOriginPointer? {
        if (context != null) load(context)
        return _origins.value[conversationId.trim()]
    }

    fun record(
        context: Context?,
        conversationId: String,
        pointer: HandoffOriginPointer,
    ): Boolean = synchronized(lock) {
        if (context != null) load(context)
        val key = conversationId.trim()
        if (key.isEmpty() || pointer.sourceDeviceId.isBlank()) return false
        val next = LinkedHashMap(_origins.value)
        next[key] = pointer
        while (next.size > MAX_ENTRIES) {
            val oldestKey = next.entries.minByOrNull { it.value.createdAtMs }?.key ?: break
            next.remove(oldestKey)
        }
        if (!persistLocked(context, next, durable = true)) return false
        _origins.value = next.toMap()
        true
    }

    fun clear(context: Context?, conversationId: String): Unit = synchronized(lock) {
        if (context != null) load(context)
        val key = conversationId.trim()
        if (key !in _origins.value) return
        val next = _origins.value - key
        _origins.value = next
        persistLocked(context, next)
    }

    internal fun resetForTest() = synchronized(lock) {
        _origins.value = emptyMap()
        loadedFromPrefs = true
    }

    private fun persistLocked(
        context: Context?,
        map: Map<String, HandoffOriginPointer>,
        durable: Boolean = false,
    ): Boolean {
        if (context == null) return true
        return runCatching {
            val encoded = MacGatewayWireJson.encodeToString(mapSerializer, map)
            val editor = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENTRIES, encoded)
            if (durable) editor.commit() else {
                editor.apply()
                true
            }
        }.getOrDefault(false)
    }
}
