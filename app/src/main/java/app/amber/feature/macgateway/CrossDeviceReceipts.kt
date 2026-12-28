package app.amber.feature.macgateway

import app.amber.core.service.DialogueNodeAppendResult
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal data class DeviceReceipt(
    val conversationId: Uuid,
    val key: String,
    val source: String,
    val body: String,
    val failed: Boolean,
    val requestAnchor: String? = null,
    val delivery: CollabEnvelope? = null,
    val phase: String = if (failed) "failed" else "completed",
) {
    val summary: String get() = buildString {
        append(source.take(64))
        append(if (failed) "执行失败。" else "已返回结果。")
        append(body.take(680))
        if (body.length > 680) append("完整内容已在对话中。")
    }
}

// A status envelope is not a human answer. Preserve prose that merely contains JSON.
internal fun String?.receiptProse(): String? {
    val text = this?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (text.startsWith('{') || text.startsWith('[')) {
        val value = runCatching { MacGatewayJson.parseToJsonElement(text) }.getOrNull()
        if (value is JsonObject || value is JsonArray) return null
    }
    return text
}

internal class CrossDeviceReceipts(private val now: () -> Long) {
    private data class Request(val conversation: String, val target: String, val anchor: String?, val expires: Long)
    private val pending = mutableMapOf<String, Request>()
    var voice: (DeviceReceipt) -> Boolean = { false }

    // Process-local event totals only. Raw delivery has no report_start producer.
    enum class Event {
        EXECUTE_START, REPORT_START, DELIVERY_COMMIT, FINAL_VISIBLE_INSERT, DUPLICATE_SUPPRESSED,
        STALE_CLAIM_REJECTED, SYNC_EXPORT, MEMORY_SOURCE, SPEAK,
    }
    private val counts = LongArray(Event.entries.size)
    @Synchronized fun record(event: Event) { counts[event.ordinal]++ }
    @Synchronized fun diagnostics() = Event.entries.associate { it.name.lowercase() to counts[it.ordinal] }

    @Synchronized
    fun expect(key: String, conversation: String, target: String, anchor: String? = null) {
        val time = now()
        pending.entries.removeAll { it.value.expires <= time }
        pending[key] = Request(conversation, target, anchor, time + 30 * 60_000L)
    }

    @Synchronized
    fun expects(key: String): Boolean = (pending[key]?.expires ?: Long.MIN_VALUE) > now()

    // Bind before enqueue. Old peers and deliveries after restart may have no local expectation.
    @Synchronized
    fun prepareRaw(receipt: DeviceReceipt, device: String): DeviceReceipt? {
        if (receipt.key.isBlank()) return null
        val request = pending[receipt.key]?.takeIf { it.expires > now() } ?: return receipt
        if (!request.conversation.equals(receipt.conversationId.toString(), true) || request.target != device) return null
        return receipt.copy(requestAnchor = request.anchor ?: receipt.requestAnchor)
    }

    fun committedRaw(receipt: DeviceReceipt, device: String, outcome: DialogueNodeAppendResult) {
        if (outcome == DialogueNodeAppendResult.Rejected) return
        synchronized(this) {
            val request = pending[receipt.key]
            if (request != null && request.conversation.equals(receipt.conversationId.toString(), true) &&
                request.target == device && (request.anchor == null || request.anchor == receipt.requestAnchor)
            ) pending.remove(receipt.key)
        }
        if (outcome == DialogueNodeAppendResult.AlreadyPresent) {
            record(Event.DUPLICATE_SUPPRESSED)
            return
        }
        record(Event.DELIVERY_COMMIT)
        if (outcome == DialogueNodeAppendResult.Silent) return
        record(Event.FINAL_VISIBLE_INSERT)
        if (voice(receipt)) record(Event.SPEAK)
    }
}
