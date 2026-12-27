package app.amber.feature.ui.components.media

import android.os.Handler
import android.os.Looper
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaMetadataRetriever
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.amber.agent.R
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.formatMediaDurationLabel
import app.amber.ai.util.mediaDisplayName
import app.amber.ai.util.mediaDurationSeconds
import app.amber.feature.ui.pages.chat.LocalChatTheme
import app.amber.feature.voice.VoiceCallRuntimeRegistry
import coil3.compose.AsyncImage
import com.composables.icons.lucide.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private class LocalAudioTags(val title: String?, val artist: String?, val cover: ByteArray?)

/** Main-thread playback ownership includes players still preparing. */
internal object ChatMediaPlayback {
    @Volatile private var owner: (() -> Unit)? = null

    private var paused = false
    val busy get() = owner != null && !paused

    fun pause(stop: () -> Unit) {
        if (owner === stop) paused = true
    }

    fun allowsReadout(autoSpeech: () -> Unit, preferVoice: Boolean): Boolean =
        !busy || (preferVoice && owner === autoSpeech)

    fun stopActive() {
        val current = owner ?: return
        val stop = Runnable {
            if (owner === current) {
                owner = null
                current()
            }
        }
        val main = Looper.getMainLooper()
        if (Looper.myLooper() == main) stop.run() else Handler(main).post(stop)
    }

    fun claim(stop: () -> Unit): Boolean {
        if (VoiceCallRuntimeRegistry.hasActiveCall) {
            stopActive()
            return false
        }
        if (owner !== stop) owner?.invoke()
        owner = stop
        paused = false
        // A call can activate on a worker while the previous owner is being released.
        if (VoiceCallRuntimeRegistry.hasActiveCall) {
            stopActive()
            return false
        }
        return true
    }

    fun release(stop: () -> Unit) {
        if (owner === stop) owner = null
    }
}

@Composable
internal fun ChatAudioPlaybackDialog(part: UIMessagePart.Audio, title: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { ChatAudioCard(part, title, autoStart = true) },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.chat_page_close)) }
        },
    )
}

@Composable
internal fun ChatAudioCard(part: UIMessagePart.Audio, title: String = part.mediaDisplayName(), autoStart: Boolean = false) = key(part.url) {
    val context = LocalContext.current
    val theme = LocalChatTheme.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun meta(key: String) = (part.metadata?.get("app.amber.media.$key") as? JsonPrimitive)
        ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val poster = listOfNotNull(meta("coverURL"), meta("posterURL"), meta("artworkURL"))
        .firstOrNull { webMediaUri(it)?.let { uri -> uri.rawUserInfo == null } == true }
    // Avoid a second download of remote audio just to read its tags.
    val local by produceState<LocalAudioTags?>(null, part.url) {
        if (part.url.startsWith("file:") || part.url.startsWith("/") || part.url.startsWith("content:")) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, mediaPlaybackUri(context, part.url))
                        LocalAudioTags(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                            retriever.embeddedPicture?.takeIf { it.size <= 4 * 1024 * 1024 },
                        )
                    } finally { retriever.release() }
                }.getOrNull()
            }
        }
    }
    val cover = poster ?: local?.cover
    val artist = meta("artist") ?: meta("author") ?: local?.artist
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var ready by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var duration by remember { mutableIntStateOf(((part.mediaDurationSeconds() ?: 0.0) * 1000).toInt()) }
    var position by remember { mutableIntStateOf(0) }
    var seek by remember { mutableStateOf<Float?>(null) }
    var pendingSeek by remember { mutableStateOf<Int?>(null) }
    val stop = remember {
        object : () -> Unit {
            override fun invoke() {
                ChatMediaPlayback.release(this)
                val old = player
                player = null
                old?.release()
                ready = false
                playing = false
                position = 0
                seek = null
                pendingSeek = null
            }
        }
    }
    fun fail() {
        stop()
        failed = true
    }
    // Coalesce rapid drags. Until the player acknowledges the last target, the slider owns position.
    fun seekTo(target: Int) {
        position = target.coerceIn(0, duration)
        val current = player ?: return
        if (!ready || pendingSeek != null) return
        pendingSeek = position
        runCatching { current.seekTo(position) }.onFailure { fail() }
    }
    fun finishSeek() {
        val submitted = pendingSeek ?: return
        pendingSeek = null
        if (submitted != position) seekTo(position)
    }
    fun start(current: MediaPlayer) {
        if (current !== player) return
        if (VoiceCallRuntimeRegistry.hasActiveCall || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return stop()
        runCatching {
            if (position >= duration && duration > 0 && pendingSeek == null) seekTo(0)
            if (current !== player) return
            current.start()
            playing = true
        }.onFailure { fail() }
    }
    fun toggle() {
        val current = player
        if (current != null && playing) {
            if (VoiceCallRuntimeRegistry.hasActiveCall) stop()
            else runCatching { current.pause(); playing = false }.onFailure { fail() }
            return
        }
        if (!ChatMediaPlayback.claim(stop)) return
        if (current != null) {
            if (ready) start(current) else stop()
            return
        }
        failed = false
        runCatching {
            val next = MediaPlayer()
            player = next
            next.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            next.setOnPreparedListener {
                if (it === player) {
                    ready = true
                    it.duration.takeIf { ms -> ms > 0 }?.let { ms -> duration = ms }
                    if (position > 0) seekTo(position)
                    start(it)
                }
            }
            next.setOnSeekCompleteListener {
                if (it === player) finishSeek()
            }
            next.setOnCompletionListener {
                if (it === player && pendingSeek == null) { playing = false; position = duration }
            }
            next.setOnErrorListener { p, _, _ -> if (p === player) fail(); true }
            next.setDataSource(context, mediaPlaybackUri(context, part.url))
            next.prepareAsync()
        }.onFailure { fail() }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        lifecycle.addObserver(observer)
        if (autoStart) toggle()
        onDispose {
            lifecycle.removeObserver(observer)
            stop()
        }
    }
    LaunchedEffect(player, pendingSeek) {
        val submitted = pendingSeek ?: return@LaunchedEffect
        delay(1_500)
        if (pendingSeek == submitted) finishSeek()
    }
    LaunchedEffect(player, playing, ready) {
        while (player != null && (playing || !ready)) {
            if (VoiceCallRuntimeRegistry.hasActiveCall) { stop(); break }
            if (playing && pendingSeek == null && seek == null) {
                position = runCatching { player?.currentPosition ?: position }.getOrDefault(position).coerceAtLeast(0)
            }
            delay(150)
        }
    }
    Surface(Modifier.widthIn(max = 360.dp).fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = theme.surfaceEdge) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(theme.accentSoft), contentAlignment = Alignment.Center) {
                    Icon(Lucide.Music, null, tint = theme.accent)
                    if (cover != null) AsyncImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
                Column(Modifier.weight(1f)) {
                    Text(meta("title") ?: local?.title ?: title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall, color = theme.ink)
                    if (artist != null) Text(artist, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = theme.inkSoft)
                }
                IconButton(onClick = ::toggle) {
                    if (player != null && !ready) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    else Icon(if (playing) Lucide.Pause else Lucide.Play,
                        stringResource(if (playing) R.string.chat_video_pause else R.string.chat_video_play), tint = theme.accent)
                }
            }
            if (failed) {
                Text(stringResource(R.string.chat_audio_playback_failed), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { openChatAudio(context, part) }) { Text(stringResource(R.string.chat_video_open_external)) }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(formatMediaDurationLabel((seek ?: position.toFloat()) / 1000.0), style = MaterialTheme.typography.labelSmall)
                    Slider(value = (seek ?: position.toFloat()).coerceIn(0f, duration.coerceAtLeast(1).toFloat()),
                        onValueChange = { seek = it }, enabled = duration > 0,
                        valueRange = 0f..duration.coerceAtLeast(1).toFloat(), modifier = Modifier.weight(1f),
                        onValueChangeFinished = {
                            seek?.toInt()?.let(::seekTo)
                            seek = null
                        })
                    Text(if (duration > 0) formatMediaDurationLabel(duration / 1000.0) else "–:––", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
