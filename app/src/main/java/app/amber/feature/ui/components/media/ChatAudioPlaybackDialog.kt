package app.amber.feature.ui.components.media

import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.amber.agent.R
import app.amber.ai.ui.UIMessagePart
import kotlinx.coroutines.delay

@Composable
internal fun ChatAudioPlaybackDialog(part: UIMessagePart.Audio, title: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var ready by remember(part.url) { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember(part.url) { mutableStateOf(false) }
    var failed by remember(part.url) { mutableStateOf(false) }
    var progress by remember(part.url) { mutableFloatStateOf(0f) }

    DisposableEffect(part.url, lifecycle) {
        val player = MediaPlayer()
        var autoStart = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        player.setOnPreparedListener {
            ready = it
            if (autoStart) {
                it.start()
                playing = true
            }
        }
        player.setOnCompletionListener {
            playing = false
            progress = 1f
        }
        player.setOnErrorListener { _, _, _ ->
            ready = null
            playing = false
            failed = true
            true
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                autoStart = false
                if (playing) ready?.pause()
                playing = false
            }
        }
        lifecycle.addObserver(observer)
        try {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            player.setDataSource(context, mediaPlaybackUri(context, part.url))
            player.prepareAsync()
        } catch (_: Exception) {
            failed = true
        }
        onDispose {
            lifecycle.removeObserver(observer)
            player.setOnPreparedListener(null)
            player.setOnCompletionListener(null)
            player.setOnErrorListener(null)
            ready = null
            playing = false
            player.release()
        }
    }

    LaunchedEffect(ready, playing) {
        val player = ready ?: return@LaunchedEffect
        if (!playing) return@LaunchedEffect
        val duration = player.duration
        while (playing && ready === player) {
            if (duration > 0) progress = (player.currentPosition.toFloat() / duration).coerceIn(0f, 1f)
            delay(250)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            when {
                failed -> Text(stringResource(R.string.chat_audio_playback_failed))
                ready == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                else -> LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (failed) {
                TextButton(onClick = {
                    onDismiss()
                    openChatAudio(context, part)
                }) {
                    Text(stringResource(R.string.chat_video_open_external))
                }
            } else {
                TextButton(enabled = ready != null, onClick = {
                    val player = ready ?: return@TextButton
                    if (playing) player.pause() else player.start()
                    playing = !playing
                }) {
                    Text(stringResource(if (playing) R.string.chat_video_pause else R.string.chat_video_play))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.chat_page_close)) }
        },
    )
}
