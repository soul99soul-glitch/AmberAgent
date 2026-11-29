package app.amber.feature.ui.components.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import app.amber.agent.R
import app.amber.ai.ui.UIMessagePart
import java.io.File

internal fun mediaPlaybackUri(context: Context, url: String): Uri {
    val uri = url.toUri().normalizeScheme()
    return when (uri.scheme) {
        "http", "https", "content" -> uri.also { require(!it.authority.isNullOrBlank()) }
        "file", null -> {
            val file = if (uri.scheme == "file") uri.toFile() else File(url)
            require(file.isAbsolute)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        else -> throw IllegalArgumentException("Unsupported media URI scheme")
    }
}

internal fun audioViewIntent(context: Context, part: UIMessagePart.Audio): Intent {
    val uri = mediaPlaybackUri(context, part.url)
    return Intent(Intent.ACTION_VIEW, uri).apply {
        if (uri.scheme == "content") {
            setDataAndType(uri, part.mime.ifBlank { "audio/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}

internal fun openChatAudio(context: Context, part: UIMessagePart.Audio) {
    try {
        context.startActivity(Intent.createChooser(audioViewIntent(context, part), null))
    } catch (_: Exception) {
        Toast.makeText(context, R.string.chat_audio_open_failed, Toast.LENGTH_SHORT).show()
    }
}
