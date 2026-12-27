package app.amber.feature.voice

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.amber.feature.ui.components.media.ChatMediaPlayback

/** Main-thread playback shared by the message bar, automatic readout and explicit replay. */
internal class VoiceClipPlayback(
    private val context: Context,
    val url: String,
    private val onEnd: (failed: Boolean) -> Unit,
) {
    companion object {
        var current by mutableStateOf<VoiceClipPlayback?>(null)
            private set
    }

    private var player: MediaPlayer? = null
    private var ready = false
    private val release: () -> Unit = { stop() }
    var playing by mutableStateOf(false)
        private set
    val progress: Float get() = player?.takeIf { playing }?.let {
        it.currentPosition.toFloat() / it.duration.coerceAtLeast(1)
    } ?: 0f

    fun play(): Boolean {
        if (!ChatMediaPlayback.claim(release)) return false
        current = this
        return runCatching {
            val next = MediaPlayer()
            player = next
            next.setOnPreparedListener {
                if (player === it) {
                    ready = true
                    toggle()
                }
            }
            next.setOnCompletionListener { if (player === it) stop() }
            next.setOnErrorListener { p, _, _ -> if (player === p) stop(true); true }
            next.setDataSource(context, Uri.parse(url))
            next.prepareAsync()
            true
        }.getOrElse { stop(true); false }
    }

    fun toggle() {
        val active = player ?: return
        if (!ready || VoiceCallRuntimeRegistry.hasActiveCall) return stop()
        runCatching {
            if (playing) {
                active.pause()
                ChatMediaPlayback.pause(release)
            } else {
                if (!ChatMediaPlayback.claim(release)) return
                active.start()
                context.getSharedPreferences("voice_listened", Context.MODE_PRIVATE).edit().putBoolean(url, true).apply()
            }
            playing = !playing
        }.onFailure { stop(true) }
    }

    fun stop(failed: Boolean = false) {
        if (current !== this) return
        ChatMediaPlayback.release(release)
        current = null
        playing = false
        player?.release()
        player = null
        onEnd(failed)
    }
}
