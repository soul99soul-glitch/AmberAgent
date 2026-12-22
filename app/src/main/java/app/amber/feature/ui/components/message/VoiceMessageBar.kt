package app.amber.feature.ui.components.message

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.voice.VoiceCallRuntimeRegistry
import app.amber.feature.voice.VoiceClip
import kotlinx.coroutines.delay
import kotlin.random.Random

private var stopCurrentVoice: (() -> Unit)? = null

@Composable
internal fun VoiceMessageBar(part: UIMessagePart.Audio, clip: VoiceClip) = key(part.url) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val prefs = remember { context.getSharedPreferences("voice_listened", Context.MODE_PRIVATE) }
    var heard by remember { mutableStateOf(prefs.getBoolean(part.url, part.metadata?.get("listened").toString() == "true")) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var ready by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var failed by remember { mutableStateOf(false) }
    fun stop() {
        player?.release()
        player = null
        ready = false
        playing = false
        progress = 0f
    }
    val release = remember { { stop() } }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (stopCurrentVoice === release) stopCurrentVoice = null
            stop()
        }
    }
    LaunchedEffect(playing) {
        while (playing) {
            val current = player ?: break
            if (VoiceCallRuntimeRegistry.hasActiveCall) {
                stop()
                break
            }
            progress = current.currentPosition.toFloat() / current.duration.coerceAtLeast(1)
            delay(100)
        }
    }
    fun fail() {
        stop()
        failed = true
        expanded = true
    }
    fun start(current: MediaPlayer) {
        if (current !== player) return
        if (VoiceCallRuntimeRegistry.hasActiveCall) return stop()
        runCatching {
            current.start()
            playing = true
            if (!heard) prefs.edit().putBoolean(part.url, true).apply()
            heard = true
        }.onFailure { fail() }
    }
    fun toggle() {
        if (VoiceCallRuntimeRegistry.hasActiveCall) {
            expanded = true
            return
        }
        val current = player
        if (current != null) {
            if (playing) {
                current.pause()
                playing = false
            } else if (ready) start(current) else stop()
            return
        }
        stopCurrentVoice?.invoke()
        stopCurrentVoice = release
        failed = false
        runCatching {
            val next = MediaPlayer()
            player = next
            next.setOnPreparedListener { if (player === it) { ready = true; start(it) } }
            next.setOnCompletionListener { if (player === it) stop() }
            next.setOnErrorListener { p, _, _ -> if (player === p) fail(); true }
            next.setDataSource(context, Uri.parse(part.url))
            next.prepareAsync()
        }.onFailure { fail() }
    }
    val bars = remember(clip) {
        clip.waveform.ifEmpty {
            val random = Random(part.url.hashCode())
            List(28) { .15f + random.nextFloat() * .85f }
        }
    }
    val ink = MaterialTheme.colorScheme.primary
    Column {
        Surface(shape = MaterialTheme.shapes.large, color = ink.copy(alpha = .09f)) {
            Row(Modifier.width((178 + clip.seconds * 1.6f).dp)
                .combinedClickable(onClick = ::toggle, onLongClick = { expanded = !expanded })
                .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (playing) "Ⅱ" else "▶", color = ink,
                    modifier = Modifier.semantics { contentDescription = if (playing) "暂停语音" else "播放语音" })
                Canvas(Modifier.weight(1f).height(24.dp)) {
                    val step = size.width / bars.size
                    bars.forEachIndexed { i, amplitude ->
                        val x = (i + .5f) * step
                        val h = amplitude * center.y
                        drawLine(if (x <= progress * size.width) ink else ink.copy(alpha = .45f),
                            Offset(x, center.y - h), Offset(x, center.y + h), step * .55f, StrokeCap.Round)
                    }
                }
                Text("${clip.seconds}\"", style = MaterialTheme.typography.labelLarge, color = ink)
                if (!heard) Canvas(Modifier.size(6.dp)) { drawCircle(Color(0xffe34d48)) }
            }
        }
        Text(if (expanded) "收起" else "转文字", Modifier.clickable { expanded = !expanded }.padding(6.dp),
            style = MaterialTheme.typography.labelMedium, color = ink)
        if (failed) Text("语音暂时无法播放", style = MaterialTheme.typography.labelSmall)
        if (expanded) Text(clip.text)
    }
}
