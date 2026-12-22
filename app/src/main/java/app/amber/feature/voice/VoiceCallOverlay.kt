package app.amber.feature.voice

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.feature.ui.components.ds.amberGlass
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.*
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun VoiceCallImmersiveOrbOverlay(
    uiState: VoiceCallUiState,
    onCollapseToBar: () -> Unit,
    onInterrupt: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onToggleTranscript: () -> Unit,
    onTogglePushToTalk: () -> Unit,
    onInterruptMode: (VoiceCallInterruptMode) -> Unit,
    onReadingCommand: (VoiceReadingCommand) -> Unit,
    onReadingSpeed: (Double) -> Unit,
    onReadingJump: (Int) -> Unit,
    onEndCall: () -> Unit,
    attachments: VoiceCallVisualLaunchers,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>,
) {
    val tokens = LocalAmberTokens.current
    val accent = phaseAccentColor(uiState.phase, uiState.isMuted, tokens.accent, tokens.ink3)
    val levels = audioLevelsFlow.collectAsStateWithLifecycle()
    val reduceMotion = reduceVoiceMotion()
    val canTalk = uiState.usesPushToTalk && !uiState.isMuted && !uiState.isPushToTalkCommitting
    BackHandler(onBack = onCollapseToBar)
    Box(
        Modifier.fillMaxSize().zIndex(1f)
            .background(tokens.bg.copy(alpha = 1f))
            .background(Brush.radialGradient(listOf(tokens.accent.copy(alpha = 0.12f), Color.Transparent), Offset.Zero))
    ) {
        // A sibling behind the controls catches blank space and insets without consuming lyric drags.
        Box(Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().changes.forEach { it.consume() }
            }
        })
        VoiceBottomGlow(uiState, levels, reduceMotion, Modifier.align(Alignment.BottomCenter))
        Column(
            Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            VoiceHeader(uiState, onCollapseToBar, onInterrupt, onInterruptMode)
            val showStatus = !uiState.usesPushToTalk || uiState.isMuted || !uiState.phase.acceptsUserSpeech
            val status: (@Composable () -> Unit)? = if (showStatus && uiState.readingState == VoiceReadingState.IDLE) {
                { VoiceStatus(uiState, accent, onInterrupt) }
            } else null
            val lyrics = if (uiState.showLiveTranscript) {
                remember(uiState.transcriptHistory, uiState.liveAgentCaption, uiState.liveUserTranscript,
                    uiState.isRealtimeFullDuplex, uiState.phase, uiState.playingSentence,
                    uiState.readingChunks, uiState.readingIndex) { uiState.lyricLines() }
            } else null
            if (lyrics != null && lyrics.lines.isNotEmpty()) {
                val reading = uiState.readingChunks.isNotEmpty()
                key(uiState.readingTitle, reading) {
                    VoiceLyrics(
                        lines = lyrics.lines,
                        focus = lyrics.focus,
                        onJump = if (reading) onReadingJump else null,
                        status = status,
                    )
                }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.size(164.dp).aspectRatio(1f)
                            .graphicsLayer {
                                val factor = if (reduceMotion) 1f else 1f + uiState.audioEnergy(levels.value) * 0.14f
                                scaleX = factor
                                scaleY = factor
                            }
                            .clip(CircleShape)
                            .background(Brush.radialGradient(listOf(accent, accent.copy(alpha = 0.6f), accent.copy(alpha = 0.12f))))
                            .then(when {
                                uiState.phase.canBeInterrupted -> Modifier.clickable(onClickLabel = "打断", onClick = onInterrupt)
                                canTalk -> Modifier.clickable(onClickLabel = uiState.pushToTalkLabel, onClick = onTogglePushToTalk)
                                else -> Modifier
                            }),
                        contentAlignment = Alignment.Center,
                    ) { VoiceCallGlyph(uiState, 44.dp, null) }
                }
                if (status != null) Box(Modifier.padding(bottom = 12.dp)) { status() }
            }
            val notice = uiState.errorMessage ?: uiState.fallbackNotice ?: uiState.activeStatusLine
            if (!notice.isNullOrBlank()) {
                Text(notice, Modifier.padding(bottom = 10.dp), color = tokens.ink2, maxLines = 2,
                    textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
            if (uiState.usesPushToTalk) {
                Row(
                    Modifier.padding(bottom = 12.dp).heightIn(min = 48.dp).clip(CircleShape)
                        .background(if (canTalk) tokens.accent else tokens.surface2)
                        .clickable(enabled = canTalk, onClick = onTogglePushToTalk).padding(horizontal = 22.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val tint = if (canTalk) tokens.accentInk else tokens.ink3
                    Icon(if (uiState.isPushToTalkActive) Lucide.Send else Lucide.Mic, null, Modifier.size(18.dp), tint)
                    Text(uiState.pushToTalkLabel, color = tint, maxLines = 1)
                }
            }
            if (uiState.readingCount > 0) {
                VoiceReadingPlayer(uiState, onReadingCommand, onReadingSpeed, onReadingJump)
            }
            VoiceDock(uiState, attachments, onToggleMute, onToggleSpeaker, onToggleTranscript, onEndCall)
        }
    }
}

@Composable
private fun VoiceStatus(uiState: VoiceCallUiState, accent: Color, onInterrupt: () -> Unit) {
    val tokens = LocalAmberTokens.current
    Row(
        Modifier.clip(CircleShape).background(tokens.ink.copy(alpha = 0.055f))
            .clickable(enabled = uiState.phase.canBeInterrupted, onClickLabel = "打断", onClick = onInterrupt)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(6.dp).background(accent, CircleShape))
        Text(uiState.callStatus, color = tokens.ink2, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun VoiceHeader(
    state: VoiceCallUiState,
    collapse: () -> Unit,
    interrupt: () -> Unit,
    onMode: (VoiceCallInterruptMode) -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val currentCollapse by rememberUpdatedState(collapse)
    Row(
        Modifier.fillMaxWidth().pointerInput(Unit) {
            var distance = 0f
            detectVerticalDragGestures(
                onDragStart = { distance = 0f },
                onVerticalDrag = { _, delta -> distance += delta },
                onDragEnd = { if (distance > 90.dp.toPx()) currentCollapse() },
            )
        }.statusBarsPadding().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp).amberGlass(CircleShape).clickable(onClick = collapse), Alignment.Center) {
            Icon(Lucide.ChevronDown, "收起回到聊天", Modifier.size(22.dp), tokens.ink)
        }
        Column(Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(state.agentName.ifBlank { "Amber" }, Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    color = tokens.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(state.executionTargetLabel,
                    Modifier.widthIn(max = 84.dp).background(tokens.accent.copy(alpha = 0.12f), CircleShape)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall, color = tokens.accentLabel,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(VoiceCallSummaryFormatter.formatDuration(state.durationSeconds),
                style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                color = tokens.ink3, maxLines = 1, softWrap = false)
        }
        Box(Modifier.size(48.dp), Alignment.Center) {
            if (state.phase.canBeInterrupted) {
                Box(Modifier.fillMaxSize().amberGlass(CircleShape).clickable(onClick = interrupt), Alignment.Center) {
                    Icon(Lucide.Hand, "打断", Modifier.size(20.dp), tokens.ink)
                }
            } else if (!state.isRealtimeFullDuplex) {
                var open by remember { mutableStateOf(false) }
                Box(Modifier.fillMaxSize().amberGlass(CircleShape).clickable(enabled = state.canChangeInterruptMode) {
                    open = true
                }, Alignment.Center) {
                    Icon(Lucide.SlidersHorizontal, "切换通话打断模式", Modifier.size(20.dp),
                        if (state.canChangeInterruptMode) tokens.ink else tokens.ink4)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    VoiceCallInterruptMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(mode.title) },
                            trailingIcon = { if (mode == state.interruptMode) Icon(Lucide.Check, null) },
                            onClick = { open = false; onMode(mode) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceBottomGlow(state: VoiceCallUiState, levels: State<VoiceAudioLevels>, reduceMotion: Boolean, modifier: Modifier) {
    val gold = if (LocalAmberTokens.current.isDark) Color(0xFFFFDEA1) else Color(0xFFF5B04C)
    Canvas(modifier.fillMaxWidth().height(320.dp)) {
        val energy = if (reduceMotion) 0f else state.audioEnergy(levels.value)
        val speech = if (state.phase == VoiceCallPhase.SPEAKING || state.readingState == VoiceReadingState.READING) energy else 0f
        val mic = energy - speech
        val strength = speech + mic * 0.7f
        scale(1f + strength * 0.2f, 0.35f + strength * 0.65f, Offset(size.width / 2, size.height)) {
            fun layer(color: Color, x: Float, alpha: Float, radius: Float) {
                if (alpha <= 0f) return
                drawRect(Brush.radialGradient(
                    listOf(color.copy(alpha = alpha), color.copy(alpha = 0f)),
                    Offset(size.width * x, size.height), size.height * radius,
                ))
            }
            layer(Color(0xFFFF912B), 0.3f, 0.06f + speech * 0.37f, 0.92f)
            layer(Color(0xFFED361A), 0.76f, speech * 0.44f, 0.78f)
            layer(gold, 0.5f, mic * 0.36f, 0.94f)
        }
    }
}

@Composable
private fun VoiceDock(
    state: VoiceCallUiState,
    attachments: VoiceCallVisualLaunchers,
    mute: () -> Unit,
    speaker: () -> Unit,
    transcript: () -> Unit,
    end: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val red = Color(0xFFE83038)
    val neutral = tokens.ink.copy(alpha = 0.8f)
    val active = if (tokens.isDark) lerp(tokens.accent, Color.White, 0.38f) else tokens.accent
    val danger = if (tokens.isDark) lerp(red, Color.White, 0.38f) else red
    Row(
        Modifier.padding(top = 6.dp, bottom = 12.dp).widthIn(max = 492.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).amberGlass(CircleShape).padding(horizontal = 4.dp)) {
            DockAction(
                if (state.isMuted) Lucide.MicOff else Lucide.Mic,
                if (state.isMuted) "已静音" else "静音",
                if (state.isMuted) danger else neutral, mute,
                if (state.isMuted) "取消静音" else "静音",
            )
            var open by remember { mutableStateOf(false) }
            DockAction(Lucide.Plus, "附件", neutral, { open = true }) {
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("拍照") }, leadingIcon = { Icon(Lucide.Camera, null) },
                        onClick = { open = false; attachments.capturePhoto() })
                    DropdownMenuItem(text = { Text("相册") }, leadingIcon = { Icon(Lucide.Image, null) },
                        onClick = { open = false; attachments.pickPhoto() })
                    DropdownMenuItem(text = { Text("文件") }, leadingIcon = { Icon(Lucide.FileText, null) },
                        onClick = { open = false; attachments.pickDocument() })
                }
            }
            DockAction(
                when (state.audioRoute) {
                    VoiceAudioRoute.HEADPHONES, VoiceAudioRoute.BLUETOOTH -> Lucide.Headphones
                    VoiceAudioRoute.SPEAKER -> Lucide.Volume2
                    VoiceAudioRoute.RECEIVER -> Lucide.Phone
                },
                if (state.audioRoute.isHeadworn) "耳机" else state.audioRoute.displayTitle,
                if (state.audioRoute == VoiceAudioRoute.SPEAKER) active else neutral,
                speaker, state.audioRoute.displayTitle,
            )
            DockAction(Lucide.Captions, "字幕", if (state.showLiveTranscript) active else neutral,
                transcript, if (state.showLiveTranscript) "隐藏字幕" else "显示字幕")
        }
        Box(Modifier.size(64.dp).clip(CircleShape).background(red).clickable(onClick = end), Alignment.Center) {
            Icon(Lucide.PhoneOff, "挂断", Modifier.size(24.dp), Color.White)
        }
    }
}

@Composable
private fun RowScope.DockAction(
    icon: ImageVector,
    label: String,
    color: Color,
    onClick: () -> Unit,
    description: String = label,
    menu: @Composable () -> Unit = {},
) {
    Column(
        Modifier.weight(1f).heightIn(min = 64.dp).clickable(onClickLabel = description, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, null, Modifier.size(21.dp), color)
        Text(label, fontSize = 10.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium,
            color = color, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        menu()
    }
}

@Composable
private fun VoiceReadingPlayer(
    state: VoiceCallUiState,
    command: (VoiceReadingCommand) -> Unit,
    speed: (Double) -> Unit,
    jump: (Int) -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val playing = state.readingState == VoiceReadingState.READING
    val completed = state.readingState == VoiceReadingState.COMPLETED
    val status = if (playing) "朗读中" else if (completed) "已读完" else "已暂停"
    Row(
        Modifier.padding(bottom = 4.dp).widthIn(max = 492.dp).fillMaxWidth().amberGlass(CircleShape)
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(state.readingTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall, color = tokens.ink)
            Text("${state.readingIndex + 1}/${state.readingCount} · $status", maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = tokens.ink3)
        }
        Box(Modifier.size(44.dp).clip(CircleShape).clickable {
            when {
                completed -> jump(0)
                playing -> command(VoiceReadingCommand.PAUSE)
                else -> command(VoiceReadingCommand.RESUME)
            }
        }, Alignment.Center) {
            Icon(if (playing) Lucide.Pause else if (completed) Lucide.RotateCcw else Lucide.Play,
                if (playing) "暂停朗读" else if (completed) "重新朗读" else "继续朗读",
                Modifier.size(20.dp), tokens.ink)
        }
        if (!state.isRealtimeFullDuplex) {
            var open by remember { mutableStateOf(false) }
            Box(Modifier.size(58.dp, 44.dp).clip(CircleShape).clickable(onClickLabel = "播放速度") { open = true }, Alignment.Center) {
                Text("${state.readingSpeed}×", color = tokens.ink2, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    listOf(0.8, 1.0, 1.25, 1.5, 1.75, 2.0).forEach { rate ->
                        DropdownMenuItem(text = { Text("$rate×") }, onClick = { open = false; speed(rate) })
                    }
                }
            }
        }
        Box(Modifier.size(44.dp).clip(CircleShape).clickable { command(VoiceReadingCommand.STOP) }, Alignment.Center) {
            Icon(Lucide.X, "停止朗读", Modifier.size(18.dp), tokens.ink2)
        }
    }
}
