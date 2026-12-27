package app.amber.feature.ui.components.message

import android.content.Context
import app.amber.feature.voice.VoiceClipPlayback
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
    val active = VoiceClipPlayback.current?.takeIf { it.url == part.url }
    var manual by remember { mutableStateOf<VoiceClipPlayback?>(null) }
    val playing = active?.playing == true
    var progress by remember { mutableFloatStateOf(0f) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) manual?.stop() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            manual?.stop()
        }
    }
    LaunchedEffect(active, playing) {
        if (active == null) progress = 0f
        if (playing) heard = true
        while (active?.playing == true) {
            progress = active.progress
            delay(100)
        }
    }
    fun toggle() {
        if (VoiceCallRuntimeRegistry.hasActiveCall) {
            expanded = true
            return
        }
        if (active != null) return active.toggle()
        failed = false
        manual = VoiceClipPlayback(context.applicationContext, part.url) {
            failed = it
            if (it) expanded = true
        }.also { it.play() }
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
