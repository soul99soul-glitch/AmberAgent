package app.amber.feature.webmount.tools

import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class PageBlock(val text: String, val ref: String? = null, val heading: Boolean = false, val caption: Boolean = false)

@Serializable
internal data class PageMaterial(
    val title: String,
    val blocks: List<PageBlock>,
    val limitations: List<String>,
)

internal data class PageOwner(val deviceId: String, val conversationId: String, val sourceKey: String)

/** Only sanitized text and its own anchors survive the WebView lease. */
internal class PageReadingCache(
    private val now: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    private data class Entry(val owner: PageOwner, val created: Long, val bytes: ByteArray)
    private val entries = LinkedHashMap<String, Entry>(32, 0.75f, true)

    @Synchronized
    fun clear() = entries.clear()

    private fun expire() {
        val cutoff = now() - 30 * 60_000L
        entries.values.removeAll { it.created <= cutoff }
    }

    @Synchronized
    fun get(ref: String, owner: PageOwner): PageMaterial? {
        expire()
        val item = entries[ref]?.takeIf { it.owner == owner } ?: return null
        return Json.decodeFromString<PageMaterial>(item.bytes.decodeToString())
    }

    @Synchronized
    fun put(owner: PageOwner, material: PageMaterial): String? {
        expire()
        val bytes = Json.encodeToString(material).encodeToByteArray()
        val maxBytes = 16 * 1024 * 1024
        if (bytes.size > maxBytes) return null
        while (entries.size >= 32 || entries.values.sumOf { it.bytes.size } + bytes.size > maxBytes) {
            entries.remove(entries.keys.first())
        }
        val ref = UUID.randomUUID().toString()
        entries[ref] = Entry(owner, now(), bytes)
        return ref
    }
}
