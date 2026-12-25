package app.amber.feature.ui.components.message

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.voice.VoiceCallRuntimeRegistry
import app.amber.feature.ui.components.media.ChatMediaPlayback
import app.amber.feature.voice.VoiceClip
import com.composables.icons.lucide.Captions
import com.composables.icons.lucide.Lucide
import kotlin.random.Random
import kotlinx.coroutines.delay

@Composable
internal fun VoiceMessageBar(part: UIMessagePart.Audio, clip: VoiceClip) = key(part.url) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val prefs = remember { context.getSharedPreferences("voice_listened", Context.MODE_PRIVATE) }
    var heard by remember { mutableStateOf(prefs.getBoolean(part.url, part.metadata?.get("listened").toString() == "true")) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val action = if (expanded) "收起文字" else "转文字"
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var ready by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var failed by remember { mutableStateOf(false) }
    val stop = remember {
        object : () -> Unit {
            override fun invoke() {
                ChatMediaPlayback.release(this)
                val old = player
                player = null
                old?.release()
                ready = false
                playing = false
                progress = 0f
            }
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            stop()
        }
    }
    LaunchedEffect(player, playing, ready) {
        while (player != null && (playing || !ready)) {
            val current = player ?: break
            if (VoiceCallRuntimeRegistry.hasActiveCall) {
                stop()
                break
            }
            if (playing) progress = current.currentPosition.toFloat() / current.duration.coerceAtLeast(1)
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
            stop()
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
        if (!ChatMediaPlayback.claim(stop)) return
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(modifier = Modifier.weight(1f, fill = false), shape = MaterialTheme.shapes.large, color = ink.copy(alpha = .09f)) {
                Row(Modifier.width((178 + clip.seconds * 1.6f).dp)
                    .combinedClickable(onClick = ::toggle, onLongClickLabel = action, onLongClick = { menuOpen = true })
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
            IconButton(onClick = { expanded = !expanded }) {
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = ink.copy(alpha = if (expanded) .13f else .05f),
                ) {
                    Icon(
                        imageVector = Lucide.Captions,
                        contentDescription = action,
                        modifier = Modifier.padding(6.dp).size(18.dp),
                        tint = if (expanded) ink else LocalAmberTokens.current.ink2,
                    )
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(action) },
                    onClick = {
                        menuOpen = false
                        expanded = !expanded
                    },
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(220), expandFrom = Alignment.Top) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(180), shrinkTowards = Alignment.Top) + fadeOut(tween(140)),
        ) {
            Box(Modifier.padding(top = 6.dp)) {
                AssistantBubbleSegment(first = true, last = true) {
                    Text(clip.text, color = LocalAmberTokens.current.ink)
                }
            }
        }
        if (failed) Text("语音暂时无法播放", style = MaterialTheme.typography.labelSmall)
    }
}
