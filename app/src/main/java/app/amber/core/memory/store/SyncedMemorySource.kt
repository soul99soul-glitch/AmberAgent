package app.amber.core.memory.store

import app.amber.agent.data.db.entity.MemoryEntity
import app.amber.core.utils.JsonInstant
import kotlinx.serialization.Serializable

/** Local records keep the legacy JSON array. Peer records wrap it with attribution in the same column. */
@Serializable
internal data class SyncedMemorySource(
    val originDeviceId: String,
    val originDeviceName: String,
    val messageIds: List<String> = emptyList(),
)

internal fun String.syncedMemorySource(): SyncedMemorySource? =
    if (startsWith('{')) runCatching { JsonInstant.decodeFromString<SyncedMemorySource>(this) }.getOrNull() else null

internal fun MemoryEntity.peerSource() = sourceMessageIdsJson.syncedMemorySource()

internal fun sourceJson(ids: List<String>, deviceId: String?, deviceName: String?): String =
    if (deviceId.isNullOrBlank()) JsonInstant.encodeToString(ids)
    else JsonInstant.encodeToString(SyncedMemorySource(deviceId, deviceName.orEmpty(), ids))

// Preserve all UID/tombstone pairs. Collapse equivalent snapshots only in the same device and agent view.
internal fun List<MemoryEntity>.reconciledMemories(): List<MemoryEntity> {
    val seen = mutableSetOf<List<String>>()
    return filter { row ->
        val source = row.peerSource()
        source == null || seen.add(listOf(
            row.assistantId, row.scope, row.kind, source.originDeviceId,
            row.content.trim().lowercase().replace(whitespace, " "),
        ))
    }
}

private val whitespace = Regex("\\s+")
