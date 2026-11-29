package app.amber.feature.ui.components.media

import app.amber.ai.ui.UIMessagePart
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.util.Locale

internal const val DefaultVideoAspectRatio = 16f / 9f

internal data class ChatVideo(
    val url: String,
    val title: String? = null,
    val posterUrl: String? = null,
    val sourceUrl: String? = null,
    val aspectRatio: Float = DefaultVideoAspectRatio,
    val durationLabel: String? = null,
)

internal fun UIMessagePart.Video.toChatVideo(): ChatVideo {
    fun value(key: String) =
        (metadata?.get("app.amber.media.$key") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    fun dimension(key: String) = value(key)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val width = dimension("width")
    val height = dimension("height")
    val ratio = if (width != null && height != null) (width / height).coerceIn(0.5, 2.0).toFloat() else DefaultVideoAspectRatio
    val seconds = value("duration")?.toDoubleOrNull()?.takeIf { it >= 0 && it < Long.MAX_VALUE.toDouble() }?.toLong()
    return ChatVideo(
        url = url,
        title = value("title"),
        posterUrl = value("posterURL"),
        sourceUrl = value("sourceURL")?.takeIf { webMediaUri(it) != null },
        aspectRatio = ratio,
        durationLabel = seconds?.let {
            if (it >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", it / 3600, it / 60 % 60, it % 60)
            else String.format(Locale.ROOT, "%d:%02d", it / 60, it % 60)
        },
    )
}

internal fun webMediaUri(url: String): URI? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    return uri.takeIf { !it.host.isNullOrEmpty() && (it.scheme.equals("http", true) || it.scheme.equals("https", true)) }
}
