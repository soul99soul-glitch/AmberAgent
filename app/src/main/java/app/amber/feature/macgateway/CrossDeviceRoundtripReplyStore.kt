package app.amber.feature.macgateway

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Lifecycle states of a B-side cross-device unified chat roundtrip (Spec 2026-12-06 §4.2).
 */
object RoundtripReplyState {
    const val PENDING_REPLY = "pending_reply"
    const val REPLYING = "replying"
    const val PENDING_RETURN = "pending_return"
    const val RETURNED = "returned"
    const val FAILED = "failed"

    fun isTerminal(state: String): Boolean = state == RETURNED || state == FAILED
}

/**
 * Persistent B-side tracking record keyed by `roundtripId` (fallback `handoffId`).
 * Stored in lightweight app-private SharedPreferences (zero Room schema changes) to enforce
 * Persist-Before-Ack, single-reply idempotency, approval-pause continuity, and return retries.
 */
@Serializable
data class PendingRoundtripReply(
    val roundtripId: String,
    val handoffId: String,
    val conversationId: String,
    val anchorMessageId: String,
    val sourceDeviceId: String,
    val sourceDeviceName: String,
    val sourceConversationId: String,
    val endpointRole: String = "cloud",
    val pairingDeviceId: String = "",
    val state: String = RoundtripReplyState.PENDING_REPLY,
    val replyText: String? = null,
    val replyAttachmentPaths: List<String> = emptyList(),
    val returnAttempts: Int = 0,
    val isFailureNotice: Boolean = false,
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val runId: String? = null,
    val continuityPrompt: String? = null,
    val deliveryId: String? = null,
    val executeEventId: String? = null,
    val phase: String? = null,
) {
    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs > 0L && nowMs >= expiresAtMs

    fun isTerminal(): Boolean = RoundtripReplyState.isTerminal(state)
    val resultPhase get() = phase ?: if (isFailureNotice) "failed" else "completed"
}

/**
 * Durable KV store for [PendingRoundtripReply] records (Spec 2026-12-06 §4.2).
 *
 * Keeps terminal (`returned` / `failed`) entries for 24 hours for cross-channel deduplication
 * (SSE / FCM / foreground polling) and prunes expired terminal entries automatically.
 */
object CrossDeviceRoundtripReplyStore {
    private const val PREFS_NAME = "amber_cross_device_roundtrips"
    private const val KEY_ENTRIES = "entries"
    const val TERMINAL_RETENTION_MS = 24L * 60L * 60L * 1000L

    private val lock = Any()
    private val mapSerializer = MapSerializer(String.serializer(), PendingRoundtripReply.serializer())
    private val _records = MutableStateFlow<Map<String, PendingRoundtripReply>>(emptyMap())
    val records: StateFlow<Map<String, PendingRoundtripReply>> = _records.asStateFlow()

    @Volatile
    private var loadedFromPrefs = false

    // Migration must not start the normal TTL pruning / return retry lifecycle.
    internal fun historical(context: Context): List<PendingRoundtripReply> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching { MacGatewayJson.decodeFromString(mapSerializer, raw).values.toList() }.getOrDefault(emptyList())
    }

    fun load(context: Context?, nowMs: Long = System.currentTimeMillis()): Map<String, PendingRoundtripReply> =
        synchronized(lock) {
            ensureLoadedLocked(context, nowMs)
            _records.value
        }

    fun get(context: Context?, roundtripId: String, nowMs: Long = System.currentTimeMillis()): PendingRoundtripReply? =
        synchronized(lock) {
            ensureLoadedLocked(context, nowMs)
            _records.value[roundtripId.trim()]
        }

    fun findByHandoffId(
        context: Context?,
        handoffId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingRoundtripReply? = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val needle = handoffId.trim()
        if (needle.isEmpty()) return@synchronized null
        _records.value.values.firstOrNull { it.handoffId == needle || it.roundtripId == needle }
    }

    fun findActiveReplyingForConversation(
        context: Context?,
        conversationId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingRoundtripReply? = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val convKey = conversationId.trim()
        if (convKey.isEmpty()) return@synchronized null
        _records.value.values
            .filter { it.conversationId == convKey && it.state == RoundtripReplyState.REPLYING }
            .minByOrNull { it.createdAtMs }
    }

    fun pendingReplies(
        context: Context?,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PendingRoundtripReply> = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        _records.value.values
            .filter { it.state == RoundtripReplyState.PENDING_REPLY }
            .sortedBy { it.createdAtMs }
    }

    fun pendingReturns(
        context: Context?,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PendingRoundtripReply> = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        _records.value.values
            .filter { it.state == RoundtripReplyState.PENDING_RETURN && !it.isExpiredAt(nowMs) }
            .sortedBy { it.createdAtMs }
    }

    /**
     * Atomically inserts [record] if its [PendingRoundtripReply.roundtripId] does not exist yet.
     * Commits synchronously to disk (`durable = true`) so callers can uphold Persist-Before-Ack.
     */
    fun putIfAbsent(
        context: Context?,
        record: PendingRoundtripReply,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val key = record.roundtripId.trim()
        if (key.isEmpty()) return@synchronized false
        if (key in _records.value) return@synchronized false
        val next = LinkedHashMap(_records.value)
        next[key] = record.copy(
            roundtripId = key,
            updatedAtMs = record.updatedAtMs.takeIf { it > 0L } ?: nowMs,
        )
        pruneLocked(next, nowMs)
        if (!persistLocked(context, next, durable = true)) return@synchronized false
        _records.value = next.toMap()
        true
    }

    /**
     * Atomically transitions `pending_reply -> replying` and persists durably so a restart or
     * concurrent event cannot launch a duplicate LLM turn for the same `roundtripId`.
     */
    fun tryBeginReplying(
        context: Context?,
        roundtripId: String,
        nowMs: Long = System.currentTimeMillis(),
        runId: String? = null,
        expected: PendingRoundtripReply? = null,
    ): PendingRoundtripReply? = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val key = roundtripId.trim()
        val current = _records.value[key] ?: return@synchronized null
        if (current.state != RoundtripReplyState.PENDING_REPLY || expected != null && current != expected)
            return@synchronized null
        val updated = current.copy(
            state = RoundtripReplyState.REPLYING,
            runId = runId,
            updatedAtMs = nowMs,
        )
        val next = LinkedHashMap(_records.value)
        next[key] = updated
        if (!persistLocked(context, next, durable = true)) return@synchronized null
        _records.value = next.toMap()
        updated
    }

    /**
     * Transitions an active roundtrip (`replying` or `pending_reply`) into `pending_return` with
     * the final visible reply text and non-process attachment paths persisted durably.
     */
    fun markPendingReturn(
        context: Context?,
        roundtripId: String,
        replyText: String,
        replyAttachmentPaths: List<String> = emptyList(),
        isFailureNotice: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        phase: String = if (isFailureNotice) "failed" else "completed",
    ): PendingRoundtripReply? = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val key = roundtripId.trim()
        val current = _records.value[key] ?: return@synchronized null
        if (current.state != RoundtripReplyState.REPLYING && current.state != RoundtripReplyState.PENDING_REPLY) {
            return@synchronized null
        }
        val updated = current.copy(
            state = RoundtripReplyState.PENDING_RETURN,
            replyText = replyText,
            replyAttachmentPaths = replyAttachmentPaths,
            isFailureNotice = isFailureNotice,
            phase = phase,
            updatedAtMs = nowMs,
        )
        val next = LinkedHashMap(_records.value)
        next[key] = updated
        if (!persistLocked(context, next, durable = true)) return@synchronized null
        _records.value = next.toMap()
        updated
    }

    fun recordReturnAttempt(
        context: Context?,
        roundtripId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingRoundtripReply? = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val key = roundtripId.trim()
        val current = _records.value[key] ?: return@synchronized null
        if (current.state != RoundtripReplyState.PENDING_RETURN) return@synchronized null
        val updated = current.copy(
            returnAttempts = current.returnAttempts + 1,
            updatedAtMs = nowMs,
        )
        val next = LinkedHashMap(_records.value)
        next[key] = updated
        persistLocked(context, next, durable = false)
        _records.value = next.toMap()
        updated
    }

    fun markReturned(
        context: Context?,
        roundtripId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val key = roundtripId.trim()
        val current = _records.value[key] ?: return@synchronized false
        if (current.state != RoundtripReplyState.PENDING_RETURN) return@synchronized false
        val next = LinkedHashMap(_records.value)
        next[key] = current.copy(
            state = RoundtripReplyState.RETURNED,
            updatedAtMs = nowMs,
        )
        pruneLocked(next, nowMs)
        if (!persistLocked(context, next, durable = true)) return@synchronized false
        _records.value = next.toMap()
        true
    }

    fun markFailed(
        context: Context?,
        roundtripId: String,
        replyText: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        ensureLoadedLocked(context, nowMs)
        val key = roundtripId.trim()
        val current = _records.value[key] ?: return@synchronized false
        if (current.isTerminal()) return@synchronized current.state == RoundtripReplyState.FAILED
        val next = LinkedHashMap(_records.value)
        next[key] = current.copy(
            state = RoundtripReplyState.FAILED,
            replyText = replyText ?: current.replyText,
            updatedAtMs = nowMs,
        )
        pruneLocked(next, nowMs)
        if (!persistLocked(context, next, durable = true)) return@synchronized false
        _records.value = next.toMap()
        true
    }

    internal fun retirePending(context: Context, role: GatewayEndpointRole, pairing: String) = synchronized(lock) {
        val now = System.currentTimeMillis()
        ensureLoadedLocked(context, now)
        val next = _records.value.mapValues { (_, record) ->
            if (record.state == RoundtripReplyState.PENDING_REPLY && record.pairingDeviceId == pairing &&
                record.endpointRole.equals(role.name, ignoreCase = true)
            ) record.copy(state = RoundtripReplyState.FAILED, updatedAtMs = now) else record
        }
        if (next != _records.value && persistLocked(context, next, durable = true)) _records.value = next
    }

    internal fun resetForTest() = synchronized(lock) {
        _records.value = emptyMap()
        loadedFromPrefs = true
    }

    private fun ensureLoadedLocked(context: Context?, nowMs: Long) {
        if (!loadedFromPrefs && context != null) {
            val raw = runCatching {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_ENTRIES, null)
            }.getOrNull()
            val decoded = raw?.let {
                runCatching { MacGatewayJson.decodeFromString(mapSerializer, it) }.getOrNull()
            }.orEmpty()
            val mutable = LinkedHashMap(decoded)
            val changed = pruneLocked(mutable, nowMs)
            _records.value = mutable.toMap()
            loadedFromPrefs = true
            if (changed) {
                persistLocked(context, mutable, durable = false)
            }
        }
    }

    private fun pruneLocked(map: LinkedHashMap<String, PendingRoundtripReply>, nowMs: Long): Boolean {
        var changed = false
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val stamp = entry.updatedAtMs.takeIf { it > 0L } ?: entry.createdAtMs
            if (entry.isTerminal() && stamp > 0L && nowMs - stamp > TERMINAL_RETENTION_MS) {
                iterator.remove()
                changed = true
            }
        }
        return changed
    }

    private fun persistLocked(
        context: Context?,
        map: Map<String, PendingRoundtripReply>,
        durable: Boolean,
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
