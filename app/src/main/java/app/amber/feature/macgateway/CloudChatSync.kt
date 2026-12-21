package app.amber.feature.macgateway

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.SyncedMessageOrigin
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.context.ContextFactRedaction
import app.amber.core.model.MessageNode
import app.amber.core.repository.ConversationRepository
import app.amber.core.service.ConversationStore
import app.amber.core.service.DialogueNodeAppendResult
import app.amber.feature.bot.BOT_RELAY_HOP_METADATA_KEY
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.plugin.safePluginText
import java.util.UUID
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable

internal const val CHAT_BATCH_BYTES = 256 * 1024
private const val HISTORY_LIMIT = 200
private const val WEEK_MS = 7 * 86_400_000L

internal fun chatEnabledKey(gatewayId: String) = booleanPreferencesKey("cloudChatSyncEnabled_$gatewayId")

@Serializable
internal data class ChatSyncMessage(
    val clientMessageId: String,
    val conversationKey: String,
    val role: String,
    val text: String,
    @kotlinx.serialization.EncodeDefault
    val attachmentPlaceholders: List<String> = emptyList(),
    val createdAtMs: Long,
    val botId: String? = null,
    val originDeviceName: String = "",
    val toolSummary: String? = null,
    val seq: Long = 0,
    val originDeviceId: String = "",
    val originPlatform: String = "",
    val serverReceivedAtMs: Long = 0,
)

@Serializable
internal data class ChatSyncBatch(val messages: List<ChatSyncMessage>) {
    fun encode(): String = MacGatewayJson.encodeToString(serializer(), this)
}

@Serializable
internal data class ChatSyncPage(
    val items: List<ChatSyncMessage>,
    val nextSeq: Long,
    val latestSeq: Long,
    val hasMore: Boolean,
)

@Serializable
internal data class ChatSyncResponse(
    val accepted: Int,
    val deduplicated: Int,
    val latestSeq: Long,
    val results: List<ChatSyncResult>,
)

@Serializable
internal data class ChatSyncResult(
    val clientMessageId: String,
    val seq: Long = 0,
    val status: String,
    val reason: String? = null,
)

internal fun syncDeviceLabel(name: String, fallback: String = "其他设备"): String =
    name.ifBlank { fallback }.filter { it.isLetterOrDigit() || it in " _-.·()" }
        .trim().take(40).ifEmpty { "其他设备" }

private val inlineBase64 = Regex("""(?i);base64,[ \t]*[^\s<>"')]*""")
private val assignedPassword = Regex(
    """(?i)((?:\bpassword|\bpasswd|\bpassphrase|密码)["']?\s*[:=：]\s*)(?:"[^"\n]*"|'[^'\n]*'|[^\s,;，；]+)"""
)

private fun String.chatSyncText(): String {
    val plain = inlineBase64.replace(replace("\u0000", ""), "[附件已省略]")
    val masked = assignedPassword.replace(plain) { it.groupValues[1] + "******" }
    return ContextFactRedaction.redact(safePluginText(CrossDeviceContinuityBuilder.redactCredentials(masked)))
        .trim().take(32768).dropLastWhile { it.isHighSurrogate() }
}

internal fun UIMessage.chatUpload(key: String, deviceName: String): ChatSyncMessage? {
    if (syncOrigin != null || originRef?.isLocalLedger() == false || originGatewayId != null ||
        annotations.any { it !is UIMessageAnnotation.UrlCitation } ||
        parts.any { it.metadata?.containsKey(BOT_RELAY_HOP_METADATA_KEY) == true } ||
        (virtualScreenRunId != null && !virtualScreenResult)
    ) return null
    val wireRole = when (role) {
        MessageRole.USER -> "user"
        MessageRole.ASSISTANT -> if (finishedAt != null && getTools().none { !it.isExecuted }) "assistant" else return null
        else -> return null
    }
    val name = syncDeviceLabel(deviceName, "Android")
    val placeholders = parts.mapNotNull {
        val type = when (it) {
            is UIMessagePart.Image -> "图片"
            is UIMessagePart.Audio -> "语音"
            is UIMessagePart.Video -> "视频"
            is UIMessagePart.Document -> "文件"
            else -> return@mapNotNull null
        }
        "[$type · 仅存于 $name]".take(120)
    }.take(8)
    // Tool rounds may include interim narration. Only the final visible reply belongs in the transcript.
    val reply = if (role == MessageRole.ASSISTANT) parts.drop(parts.indexOfLast { it is UIMessagePart.Tool } + 1) else parts
    val body = reply.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.chatSyncText()
    if (body.isBlank() && placeholders.isEmpty()) return null
    return ChatSyncMessage(
        clientMessageId = id.toString(), conversationKey = key, role = wireRole,
        botId = key.takeIf { it.startsWith("bot:") }?.removePrefix("bot:"),
        text = body, attachmentPlaceholders = placeholders, originDeviceName = name,
        createdAtMs = createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
    )
}

internal fun ChatSyncMessage.remoteNode(localId: String): MessageNode? {
    if (originDeviceId.isBlank() || originDeviceId == localId || clientMessageId.isBlank() ||
        createdAtMs <= 0 || text.length > 32768 ||
        !(conversationKey == "primary" && botId.isNullOrBlank() ||
            conversationKey.startsWith("bot:") && conversationKey.length > 4 &&
            (botId == null || conversationKey == "bot:$botId"))
    ) return null
    val messageRole = when (role) {
        "user" -> MessageRole.USER
        "assistant" -> MessageRole.ASSISTANT
        else -> return null
    }
    val content = (listOfNotNull(text, toolSummary?.trim()?.take(240)) +
        attachmentPlaceholders.take(8).map { it.take(120) })
        .filter { it.isNotBlank() }.joinToString("\n")
    if (content.isBlank()) return null
    val seed = "chat.sync:${originDeviceId.length}:$originDeviceId$clientMessageId"
    val id = Uuid.parse(UUID.nameUUIDFromBytes(seed.toByteArray()).toString())
    val time = Instant.fromEpochMilliseconds(createdAtMs).toLocalDateTime(TimeZone.currentSystemDefault())
    val message = UIMessage(
        id = id, role = messageRole, parts = listOf(UIMessagePart.Text(content)),
        createdAt = time, finishedAt = time,
        syncOrigin = SyncedMessageOrigin(originDeviceId, syncDeviceLabel(originDeviceName, originPlatform), clientMessageId),
    )
    return MessageNode(id = id, messages = listOf(message))
}

internal fun List<ChatSyncMessage>.chatBatches(): List<ChatSyncBatch> {
    val batches = mutableListOf<ChatSyncBatch>()
    var buffer = mutableListOf<ChatSyncMessage>()
    val envelope = ChatSyncBatch(emptyList()).encode().length
    var size = envelope
    for (item in this) {
        val bytes = MacGatewayJson.encodeToString(ChatSyncMessage.serializer(), item).toByteArray().size
        require(bytes + envelope <= CHAT_BATCH_BYTES)
        if (buffer.size == 50 || size + 1 + bytes > CHAT_BATCH_BYTES) {
            batches += ChatSyncBatch(buffer)
            buffer = mutableListOf()
            size = envelope
        }
        if (buffer.isNotEmpty()) size++
        buffer += item
        size += bytes
    }
    if (buffer.isNotEmpty()) batches += ChatSyncBatch(buffer)
    return batches
}

class ChatSyncConversations(
    internal val store: ConversationStore,
    private val repository: ConversationRepository,
    private val main: PersonalAgentMainSessionStore,
    private val bots: SpecialistBotStore,
) {
    private val mutex = Mutex()

    private fun routes() = buildMap {
        put("primary", Uuid.parse(main.localMainConversationId()))
        for (bot in bots.bots.value) put("bot:${bot.id}", Uuid.parse(bot.conversationId))
    }

    // Only references go into preferences. A deleted or replaced variant must never be uploaded on retry.
    private fun queueKey(target: MemorySyncTarget) = stringSetPreferencesKey("chat_pending_${target.gatewayId}_${target.deviceId}")

    internal suspend fun enqueue(data: DataStore<Preferences>, target: MemorySyncTarget, id: Uuid, node: MessageNode) {
        if (id !in routes().values || node.currentMessage.syncOrigin != null) return
        val key = queueKey(target)
        data.edit { it[key] = it[key].orEmpty() + pendingRef(id, node) }
    }

    private fun pendingRef(id: Uuid, node: MessageNode) = "$id/${node.id}/${node.currentMessage.id}"

    private suspend fun backfill(
        routes: Map<String, Uuid>,
        name: String,
        since: Long,
        current: () -> Boolean,
    ): List<String> {
        val recent = mutableListOf<Pair<String, Long>>()
        for ((key, id) in routes) {
            var offset = repository.countConversationNodes(id)
            var count = 0
            while (offset > 0 && count < HISTORY_LIMIT && current()) {
                val size = minOf(offset, 50)
                offset -= size
                val page = repository.getConversationNodePage(id, offset, size)
                for (node in page.asReversed()) {
                    val message = node.currentMessage.chatUpload(key, name) ?: continue
                    if (message.createdAtMs < since) continue
                    recent += pendingRef(id, node) to message.createdAtMs
                    if (++count == HISTORY_LIMIT) break
                }
                if (page.all { it.currentMessage.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds() < since }) break
            }
        }
        return recent.sortedBy { it.second }.takeLast(HISTORY_LIMIT).map { it.first }
    }

    internal suspend fun sync(
        data: DataStore<Preferences>,
        target: MemorySyncTarget,
        now: Long,
        current: () -> Boolean,
    ) = mutex.withLock {
        if (!current()) return@withLock
        val client = target.client
        val routes = routes()
        val cursorKey = longPreferencesKey("chat_seq_${target.gatewayId}_${target.deviceId}")
        val pendingKey = queueKey(target)
        val state = data.data.first()
        val cursor = state[cursorKey]
        // Save only references before committing the first pull cursor. A crash or partial POST
        // must not discard offline messages or cause another full backfill.
        if (cursor == null) {
            val refs = backfill(routes, target.deviceName, now - WEEK_MS, current)
            if (!current()) return@withLock
            data.edit { it[pendingKey] = it[pendingKey].orEmpty() + refs }
        }
        // DataStore.edit can suspend across a disconnect or a switch-off.
        if (!current()) return@withLock
        // Pull before uploading so our backfill cannot displace the latest 200 peer messages.
        var initialPage = if (cursor == null) client.getSyncMessages(0, limit = 1) else null
        val snapshotEnd = initialPage?.latestSeq ?: 0L
        var after = cursor ?: (snapshotEnd - HISTORY_LIMIT).coerceAtLeast(0L)
        if (snapshotEnd > 1 || initialPage?.hasMore == true) initialPage = null
        while (current()) {
            val page = initialPage ?: client.getSyncMessages(after)
            initialPage = null
            if (!current()) return@withLock
            for ((key, items) in page.items.groupBy { it.conversationKey }) {
                val id = routes[key] ?: continue
                fun routeCurrent() = key == "primary" || bots.findById(key.removePrefix("bot:"))?.conversationId == id.toString()
                if (!routeCurrent()) continue
                val incoming = items.mapNotNull { item ->
                    if (!current()) return@withLock
                    if (item.seq <= after || (item.seq <= snapshotEnd && item.createdAtMs < now - WEEK_MS)) return@mapNotNull null
                    item.remoteNode(target.deviceId)?.takeIf { repository.getConversationIdOfNode(it.id) == null }
                }.distinctBy { it.id }.sortedBy { it.currentMessage.createdAt }
                if (incoming.isEmpty()) continue
                store.addConversationReference(id)
                try {
                    val result = store.insertSyncedHistory(id, incoming) { current() && routeCurrent() }
                    if (result == DialogueNodeAppendResult.Rejected) return@withLock
                } finally {
                    store.removeConversationReference(id)
                }
            }
            if (!current()) return@withLock
            check(page.nextSeq >= after && (!page.hasMore || page.nextSeq > after))
            after = page.nextSeq
            data.edit { it[cursorKey] = after }
            if (!page.hasMore) break
        }
        if (!current()) return@withLock
        pushPending(data, target, current)
    }

    private suspend fun pushPending(data: DataStore<Preferences>, target: MemorySyncTarget, current: () -> Boolean) {
        val pendingKey = queueKey(target)
        val pending = data.data.first()[pendingKey].orEmpty()
        if (pending.isEmpty()) return
        val active = routes().entries.associate { it.value to it.key }
        val messages = pending.mapNotNull { ref ->
            if (!current()) return
            val (conversation, nodeId, messageId) = ref.split('/')
            val id = Uuid.parse(conversation)
            val key = active[id] ?: return@mapNotNull null
            repository.selectedSyncMessage(id, nodeId)?.takeIf { it.id.toString() == messageId }
                ?.chatUpload(key, target.deviceName)
        }.distinctBy { it.clientMessageId }.sortedBy { it.createdAtMs }
        val ids = messages.mapTo(hashSetOf()) { it.clientMessageId }
        val stale = pending.filter { it.substringAfterLast('/') !in ids }.toSet()
        if (stale.isNotEmpty()) data.edit { it[pendingKey] = it[pendingKey].orEmpty() - stale }
        for (batch in messages.chatBatches()) {
            if (!current()) return
            val response = target.client.postSyncMessages(batch)
            val sent = batch.messages.mapTo(hashSetOf()) { it.clientMessageId }
            val settled = response.results.filter { result ->
                result.clientMessageId in sent && when (result.status) {
                    "accepted", "deduplicated", "duplicate" -> result.seq > 0
                    "rejected" -> true // Terminal per-item rejection, never retry it on every SSE wake.
                    else -> false
                }
            }.mapTo(hashSetOf()) { it.clientMessageId }
            val done = pending.filter { it.substringAfterLast('/') in settled }.toSet()
            if (done.isNotEmpty()) data.edit { it[pendingKey] = it[pendingKey].orEmpty() - done }
        }
    }
}
