package app.amber.feature.ui.components.media

import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.formatMediaDurationLabel
import app.amber.ai.util.mediaDurationSeconds
import app.amber.ai.util.mediaThumbnailPath
import app.amber.ai.util.MEDIA_METADATA_FILE_NAME
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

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
    fun rawMeta(key: String) =
        (metadata?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    fun dimension(key: String) = value(key)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val width = dimension("width")
    val height = dimension("height")
    val ratio = if (width != null && height != null) (width / height).coerceIn(0.5, 2.0).toFloat() else DefaultVideoAspectRatio
    val durationLabel = mediaDurationSeconds()?.let(::formatMediaDurationLabel)
    return ChatVideo(
        url = url,
        title = value("title") ?: rawMeta(MEDIA_METADATA_FILE_NAME),
        posterUrl = mediaThumbnailPath(),
        sourceUrl = value("sourceURL")?.takeIf { webMediaUri(it) != null },
        aspectRatio = ratio,
        durationLabel = durationLabel,
    )
}

internal fun webMediaUri(url: String): URI? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    return uri.takeIf { !it.host.isNullOrEmpty() && (it.scheme.equals("http", true) || it.scheme.equals("https", true)) }
}
