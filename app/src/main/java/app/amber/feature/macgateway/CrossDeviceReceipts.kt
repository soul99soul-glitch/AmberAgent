package app.amber.feature.macgateway

import kotlin.uuid.Uuid

internal data class DeviceReceipt(
    val conversationId: Uuid,
    val key: String,
    val source: String,
    val body: String,
    val failed: Boolean,
) {
    val summary: String get() = buildString {
        append(source.take(64))
        append(if (failed) "执行失败。" else "已返回结果。")
        append(body.take(680))
        if (body.length > 680) append("完整内容已在对话中。")
    }
}

internal class CrossDeviceReceipts(private val now: () -> Long) {
    private data class Request(val conversation: String, val target: String, val expires: Long)
    private val pending = mutableMapOf<String, Request>()
    var voice: (DeviceReceipt) -> Boolean = { false }
    var continueChat: (DeviceReceipt) -> Unit = {}

    @Synchronized
    fun expect(key: String, conversation: String, target: String) {
        val time = now()
        pending.entries.removeAll { it.value.expires <= time }
        pending[key] = Request(conversation, target, time + 30 * 60_000L)
    }

    @Synchronized
    private fun claim(receipt: DeviceReceipt, device: String): Boolean {
        val request = pending[receipt.key] ?: return false
        if (request.conversation != receipt.conversationId.toString() || request.target != device) return false
        pending.remove(receipt.key)
        return now() < request.expires
    }

    // Only called for a new durable insertion, including delayed writes.
    fun inserted(receipt: DeviceReceipt, device: String) {
        val expected = claim(receipt, device)
        if (!voice(receipt) && expected) continueChat(receipt)
    }
}
