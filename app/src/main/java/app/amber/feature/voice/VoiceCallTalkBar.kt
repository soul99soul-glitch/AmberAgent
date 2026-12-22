package app.amber.feature.voice

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.core.files.FilesManager
import app.amber.feature.ui.components.ds.AmberGlassRole
import app.amber.feature.ui.components.ds.amberGlass
import app.amber.feature.ui.components.message.UIGenerationMotion
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Hand
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Keyboard
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.MicOff
import com.composables.icons.lucide.Phone
import com.composables.icons.lucide.PhoneOff
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Send
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.Wrench
import com.composables.icons.lucide.X
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * In-place TalkBar replacing the chat composer input row while a voice call is active or failed,
 * keeping the live chat timeline visible above.
 */
@Composable
fun VoiceCallTalkBar(
    uiState: VoiceCallUiState,
    onExpandOrb: () -> Unit,
    onInterrupt: () -> Unit,
    onToggleMute: () -> Unit,
    onTogglePushToTalk: () -> Unit,
    onEndCall: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissFailed: () -> Unit,
    onCapturePhoto: (() -> Unit)? = null,
    onPickPhoto: (() -> Unit)? = null,
    onPickDocument: (() -> Unit)? = null,
    onSubmitCallText: ((String, VoiceCallTextAttachment?) -> Boolean)? = null,
    onStopReading: (() -> Unit)? = null,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val accentColor = phaseAccentColor(uiState.phase, uiState.isMuted, tokens.accent, tokens.ink3)
    var photoMenuExpanded by remember(uiState.conversationId) { mutableStateOf(false) }
    var isTypingMode by remember(uiState.conversationId) { mutableStateOf(false) }
    var draftText by remember(uiState.conversationId) { mutableStateOf("") }
    val hasVisualActions = onCapturePhoto != null || onPickPhoto != null || onPickDocument != null
    val canTypeInCall = onSubmitCallText != null && uiState.phase.isActive && !uiState.phase.isConnecting
    val animatedScale by animateFloatAsState(
        targetValue = if (uiState.phase == VoiceCallPhase.INTERRUPTED) 0.985f else 1f,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "talkBarScale",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = animatedScale
                scaleY = animatedScale
            },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        uiState.compactTranscript?.let { transcript ->
            Text(
                text = transcript,
                modifier = Modifier.fillMaxWidth().amberGlass(RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.ink2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val context = LocalContext.current
        LaunchedEffect(uiState.fallbackNotice) {
            if (uiState.presentationMode == VoiceCallPresentationMode.INLINE_TALK_BAR) {
                uiState.fallbackNotice?.takeIf { it.isNotBlank() }?.let {
                    android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }

        AnimatedVisibility(
            visible = photoMenuExpanded && hasVisualActions && uiState.phase.isActive,
            enter = fadeIn(tween(150)) + slideInVertically { it / 2 },
            exit = fadeOut(tween(120)) + slideOutVertically { it / 2 },
        ) {
            VoiceVisualShareStrip(
                onKeyboard = if (canTypeInCall && !isTypingMode) ({
                    photoMenuExpanded = false
                    isTypingMode = true
                }) else null,
                onStop = onStopReading?.takeIf { uiState.readingCount > 0 }?.let { stop ->
                    { photoMenuExpanded = false; stop() }
                },
                onPickDocument = onPickDocument?.let { cb ->
                    {
                        photoMenuExpanded = false
                        cb()
                    }
                },
                onCapturePhoto = onCapturePhoto?.let { cb ->
                    {
                        photoMenuExpanded = false
                        cb()
                    }
                },
                onPickPhoto = onPickPhoto?.let { cb ->
                    {
                        photoMenuExpanded = false
                        cb()
                    }
                },
            )
        }

        if (uiState.phase == VoiceCallPhase.FAILED) {
            FailedTalkBarRow(
                errorMessage = uiState.errorMessage ?: "语音通话未能接通",
                requiresSettingsRedirect = uiState.requiresSettingsRedirect,
                onOpenSettings = onOpenSettings,
                onRetry = onRetry,
                onDismiss = onDismissFailed,
            )
        } else if (isTypingMode && canTypeInCall) {
            VoiceCallTextInputRow(
                draft = draftText,
                onDraftChange = { draftText = it },
                showAttachments = hasVisualActions,
                onToggleAttachments = { photoMenuExpanded = !photoMenuExpanded },
                onBackToTalkBar = {
                    photoMenuExpanded = false
                    isTypingMode = false
                },
                onSend = {
                    val textToSend = draftText.trim()
                    if (textToSend.isNotEmpty() && onSubmitCallText(textToSend, null)) {
                        draftText = ""
                        photoMenuExpanded = false
                        isTypingMode = false
                    }
                },
            )
        } else {
            ActiveTalkBarRow(
                uiState = uiState,
                audioLevelsFlow = audioLevelsFlow,
                accentColor = accentColor,
                photoMenuExpanded = photoMenuExpanded,
                showVisualButton = hasVisualActions,
                showTextInputButton = canTypeInCall,
                onTogglePhotoMenu = { photoMenuExpanded = !photoMenuExpanded },
                onOpenTextInput = {
                    photoMenuExpanded = false
                    isTypingMode = true
                },
                onExpandOrb = onExpandOrb,
                onInterrupt = onInterrupt,
                onToggleMute = onToggleMute,
                onTogglePushToTalk = onTogglePushToTalk,
                onEndCall = onEndCall,
            )
        }
    }
}

@Composable
private fun VoiceCallTextInputRow(
    draft: String,
    onDraftChange: (String) -> Unit,
    showAttachments: Boolean,
    onToggleAttachments: () -> Unit,
    onBackToTalkBar: () -> Unit,
    onSend: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val pillShape = RoundedCornerShape(26.dp)
    val canSend = draft.isNotBlank()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .amberGlass(pillShape, AmberGlassRole.Control)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showAttachments) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(tokens.surface.copy(alpha = 0.85f))
                    .clickable(onClick = onToggleAttachments),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Lucide.Plus,
                    contentDescription = "添加附件或朗读文档",
                    tint = tokens.ink2,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (draft.isEmpty()) {
                Text(
                    text = "通话中发消息…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.ink3,
                )
            }
            BasicTextField(
                value = draft,
                onValueChange = onDraftChange,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = tokens.ink),
                cursorBrush = SolidColor(tokens.accent),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(tokens.surface.copy(alpha = 0.85f))
                .clickable(onClick = onBackToTalkBar),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.AudioLines,
                contentDescription = "返回通话栏",
                tint = tokens.ink2,
                modifier = Modifier.size(16.dp),
            )
        }
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(if (canSend) tokens.accent else tokens.surface.copy(alpha = 0.6f))
                .clickable(enabled = canSend, onClick = onSend),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.ArrowUp,
                contentDescription = "发送给语音助手",
                tint = if (canSend) Color.White else tokens.ink4,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun VoiceVisualShareStrip(
    onPickDocument: (() -> Unit)?,
    onCapturePhoto: (() -> Unit)?,
    onPickPhoto: (() -> Unit)?,
    onStop: (() -> Unit)?,
    onKeyboard: (() -> Unit)?,
) {
    val tokens = LocalAmberTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().amberGlass(RoundedCornerShape(16.dp)),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onStop != null) CompactAction(Lucide.X, "停止朗读", tokens.ink, action = onStop)
        if (onKeyboard != null) CompactAction(Lucide.Keyboard, "通话中发文字", tokens.ink, action = onKeyboard)
        if (onCapturePhoto != null) CompactAction(Lucide.Camera, "拍照", tokens.ink, action = onCapturePhoto)
        if (onPickPhoto != null) CompactAction(Lucide.Image, "相册", tokens.ink, action = onPickPhoto)
        if (onPickDocument != null) CompactAction(Lucide.FileText, "文件朗读", tokens.ink, action = onPickDocument)
    }
}

internal val VoiceCallUiState.compactTranscript: String?
    get() = liveUserTranscript.trim().takeIf { showLiveTranscript && phase.isActive && it.isNotEmpty() }

internal val VoiceCallUiState.usesPushToTalk: Boolean
    get() = !isRealtimeFullDuplex && interruptMode == VoiceCallInterruptMode.PUSH_TO_TALK

internal val VoiceCallUiState.pushToTalkLabel: String
    get() = when {
        isPushToTalkCommitting -> "正在提交语音"
        isPushToTalkActive -> "说完发送"
        else -> "点按说话"
    }

internal val VoiceCallUiState.callStatus: String
    get() = when {
        phase == VoiceCallPhase.RECONNECTING -> phase.displayTitle
        isMuted -> "已静音"
        usesPushToTalk && (phase.acceptsUserSpeech || isPushToTalkCommitting) -> pushToTalkLabel
        phase == VoiceCallPhase.LISTENING && isCompanionModeActive -> "正在陪聊"
        else -> phase.displayTitle
    }

@Composable
internal fun VoiceCallGlyph(state: VoiceCallUiState, size: Dp, description: String?) {
    val companion = state.isCompanionModeActive && !state.isMuted && !state.phase.isConnecting
    val rotation = if (companion && !reduceVoiceMotion()) {
        rememberInfiniteTransition(label = "companion").animateFloat(
            0f, 360f, infiniteRepeatable(tween(3600, easing = LinearEasing)), label = "cycle",
        )
    } else null
    Icon(
        if (companion) Lucide.RefreshCw else phaseBrandIcon(state.phase, state.isMuted),
        contentDescription = description,
        tint = Color.White,
        modifier = Modifier.size(size).graphicsLayer { rotationZ = rotation?.value ?: 0f },
    )
}

@Composable
internal fun reduceVoiceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) { UIGenerationMotion.isReduceMotionEnabled(context) }
}

@Composable
private fun CompactAction(
    icon: ImageVector,
    description: String,
    tint: Color,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).clickable(enabled = enabled, onClick = action),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(19.dp), tint = if (enabled) tint else tint.copy(alpha = 0.4f))
    }
}

// Budget the optional buttons only after reserving the orb, clock, mute, attachments and hangup.
internal data class TalkBarLayout(val width: Float, val fontScale: Float, val actions: Int) {
    private val available = width - 12 - 44 - 40 * (3 + actions) - 82 * fontScale.coerceIn(1f, 1.3f)
    val separateKeyboard = available >= 40
    val textHangup = available >= 64 && fontScale <= 1.2f
    val mergeAction = available < 0
}

@Composable
private fun ActiveTalkBarRow(
    uiState: VoiceCallUiState,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>?,
    accentColor: Color,
    photoMenuExpanded: Boolean,
    showVisualButton: Boolean,
    showTextInputButton: Boolean,
    onTogglePhotoMenu: () -> Unit,
    onOpenTextInput: () -> Unit,
    onExpandOrb: () -> Unit,
    onInterrupt: () -> Unit,
    onToggleMute: () -> Unit,
    onTogglePushToTalk: () -> Unit,
    onEndCall: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val interrupt = uiState.phase.canBeInterrupted
    val ptt = uiState.usesPushToTalk
    BoxWithConstraints(Modifier.fillMaxWidth().amberGlass(CircleShape)) {
        val scale = LocalDensity.current.fontScale
        val layout = TalkBarLayout(maxWidth.value, scale, listOf(interrupt, ptt).count { it })
        val keyboard = showTextInputButton && (layout.separateKeyboard || !showVisualButton)
        val mergeInterrupt = interrupt && layout.mergeAction
        val mergePtt = ptt && layout.mergeAction && !interrupt
        val canTalk = !uiState.isMuted && !uiState.isPushToTalkCommitting
        Row(
            Modifier.fillMaxWidth().padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(44.dp).clip(CircleShape)
                    .background(Brush.radialGradient(listOf(accentColor, accentColor.copy(alpha = 0.6f))))
                    .clickable(onClick = onExpandOrb),
                contentAlignment = Alignment.Center,
            ) { VoiceCallGlyph(uiState, 21.dp, "展开全屏通话") }

            Column(
                Modifier.weight(1f).then(when {
                    mergeInterrupt -> Modifier.clickable(onClickLabel = "打断", onClick = onInterrupt)
                    mergePtt -> Modifier.clickable(enabled = canTalk, onClickLabel = uiState.pushToTalkLabel, onClick = onTogglePushToTalk)
                    else -> Modifier
                }).padding(start = 6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!mergeInterrupt && !mergePtt && scale <= 1.3f) {
                        VoiceTalkBarFiveBars(uiState, audioLevelsFlow, accentColor)
                    }
                    Text(
                        if (mergeInterrupt) "打断" else uiState.callStatus,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = if (mergeInterrupt || mergePtt) tokens.accent else tokens.ink,
                        maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    VoiceCallSummaryFormatter.formatDuration(uiState.durationSeconds),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, letterSpacing = 0.sp),
                    color = tokens.ink3, maxLines = 1, softWrap = false,
                )
            }
            if (ptt && !mergePtt) {
                CompactAction(if (uiState.isPushToTalkActive) Lucide.Send else Lucide.AudioLines,
                    uiState.pushToTalkLabel, tokens.accent, canTalk, onTogglePushToTalk)
            }
            if (interrupt && !mergeInterrupt) CompactAction(Lucide.Hand, "打断", tokens.accent, action = onInterrupt)
            if (keyboard) CompactAction(Lucide.Keyboard, "通话中发文字", tokens.ink, action = onOpenTextInput)
            if (showVisualButton) {
                CompactAction(Lucide.Plus, "附件", if (photoMenuExpanded) tokens.accent else tokens.ink, action = onTogglePhotoMenu)
            }
            CompactAction(
                if (uiState.isMuted) Lucide.MicOff else Lucide.Mic,
                if (uiState.isMuted) "取消静音" else "静音",
                if (uiState.isMuted) Color(0xFFE5484D) else tokens.ink, action = onToggleMute,
            )
            Box(
                Modifier.size(if (layout.textHangup) 64.dp else 40.dp, 40.dp)
                    .clip(CircleShape).background(Color(0xFFE5484D)).clickable(onClick = onEndCall),
                contentAlignment = Alignment.Center,
            ) {
                if (layout.textHangup) {
                    Text("挂断", color = Color.White, maxLines = 1, softWrap = false,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold))
                } else {
                    Icon(Lucide.PhoneOff, "挂断", Modifier.size(18.dp), tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun FailedTalkBarRow(
    errorMessage: String,
    requiresSettingsRedirect: Boolean,
    onOpenSettings: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val redAccent = Color(0xFFE5484D)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .amberGlass(RoundedCornerShape(22.dp), AmberGlassRole.Control)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(redAccent.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.TriangleAlert,
                contentDescription = null,
                tint = redAccent,
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = tokens.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Surface(
            modifier = Modifier
                .height(30.dp)
                .clip(CircleShape)
                .clickable(onClick = if (requiresSettingsRedirect) onOpenSettings else onRetry),
            shape = CircleShape,
            color = tokens.accent,
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (requiresSettingsRedirect) "去设置" else "重试",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(tokens.surface.copy(alpha = 0.8f))
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.X,
                contentDescription = "关闭错误提示",
                tint = tokens.ink3,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/**
 * Fixed bottom-edge ambient glow anchored to the bottom of the screen during an active call.
 * Sits behind the floating TalkBar & bottom navigation glass pills without shifting with captions
 * or intercepting touches.
 */
@Composable
fun VoiceCallTimelineBottomGlow(
    phase: VoiceCallPhase,
    isMuted: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val targetAlpha = when {
        !phase.keepsCallSurfaceVisible -> 0f
        isMuted -> 0.08f
        phase == VoiceCallPhase.CONNECTING || phase == VoiceCallPhase.RECONNECTING -> 0.14f
        phase == VoiceCallPhase.LISTENING -> 0.16f
        phase == VoiceCallPhase.HEARING -> 0.26f
        phase == VoiceCallPhase.THINKING || phase == VoiceCallPhase.ACTING -> 0.22f
        phase == VoiceCallPhase.SPEAKING -> 0.30f
        phase == VoiceCallPhase.INTERRUPTED -> 0.24f
        phase == VoiceCallPhase.FAILED -> 0.18f
        else -> 0f
    }
    val glowIntensity by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = tween(320),
        label = "voiceBottomGlowAlpha",
    )
    val glowColor by animateColorAsState(
        targetValue = phaseAccentColor(phase, isMuted, tokens.accent, tokens.ink3),
        animationSpec = tween(320),
        label = "voiceBottomGlowColor",
    )
    if (glowIntensity > 0.005f) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(172.dp)
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.32f to tokens.bg.copy(alpha = 0.28f),
                        0.68f to tokens.bg.copy(alpha = 0.72f),
                        1.0f to tokens.bg.copy(alpha = 0.90f),
                    )
                )
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.26f to glowColor.copy(alpha = glowIntensity * 0.12f),
                        0.54f to glowColor.copy(alpha = glowIntensity * 0.40f),
                        0.80f to glowColor.copy(alpha = glowIntensity * 0.78f),
                        1.0f to glowColor.copy(alpha = glowIntensity),
                    )
                ),
        )
    }
}

private val FIVE_BAR_WEIGHTS = floatArrayOf(0.55f, 0.85f, 1.0f, 0.80f, 0.50f)

internal fun VoiceCallUiState.audioEnergy(levels: VoiceAudioLevels?): Float {
    val amplitude = when {
        isMuted -> 0f
        phase == VoiceCallPhase.SPEAKING || readingState == VoiceReadingState.READING -> levels?.outputLevel ?: outputLevel
        usesPushToTalk && !isPushToTalkActive -> 0f
        phase == VoiceCallPhase.HEARING || phase == VoiceCallPhase.LISTENING -> levels?.inputLevel ?: inputLevel
        else -> 0f
    }
    return kotlin.math.sqrt(amplitude.coerceIn(0f, 1f))
}

@Composable
private fun VoiceTalkBarFiveBars(
    state: VoiceCallUiState,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>?,
    tint: Color,
) {
    val levels = audioLevelsFlow?.collectAsStateWithLifecycle()
    Canvas(Modifier.width(20.dp).height(16.dp)) {
        val energy = state.audioEnergy(levels?.value)
        val bar = size.width / 8f
        for (idx in FIVE_BAR_WEIGHTS.indices) {
            val height = size.height * (0.22f + 0.78f * energy * FIVE_BAR_WEIGHTS[idx])
            drawRoundRect(
                color = tint,
                topLeft = Offset(idx * (size.width - bar) / 4, (size.height - height) / 2),
                size = Size(bar, height),
                cornerRadius = CornerRadius(bar / 2, bar / 2),
            )
        }
    }
}

internal fun phaseAccentColor(
    phase: VoiceCallPhase,
    isMuted: Boolean,
    accent: Color,
    muted: Color,
): Color {
    if (isMuted) return muted
    return when (phase) {
        VoiceCallPhase.HEARING -> Color(0xFF2FA866)
        VoiceCallPhase.INTERRUPTED, VoiceCallPhase.FAILED -> Color(0xFFE5484D)
        VoiceCallPhase.CONNECTING, VoiceCallPhase.RECONNECTING, VoiceCallPhase.IDLE, VoiceCallPhase.ENDED -> muted
        else -> accent
    }
}

private fun phaseBrandIcon(phase: VoiceCallPhase, isMuted: Boolean) = when {
    isMuted -> Lucide.MicOff
    phase == VoiceCallPhase.THINKING -> Lucide.Sparkles
    phase == VoiceCallPhase.ACTING -> Lucide.Wrench
    phase == VoiceCallPhase.INTERRUPTED -> Lucide.Hand
    phase == VoiceCallPhase.CONNECTING || phase == VoiceCallPhase.RECONNECTING || phase == VoiceCallPhase.FAILED || phase == VoiceCallPhase.IDLE || phase == VoiceCallPhase.ENDED -> Lucide.Phone
    else -> Lucide.AudioLines
}

data class VoiceCallVisualLaunchers(
    val capturePhoto: () -> Unit,
    val pickPhoto: () -> Unit,
    val pickDocument: () -> Unit = {},
)

/**
 * Lightweight camera & photo-picker launchers for sharing an image into an active voice call
 * without interrupting the call transport.
 */
@Composable
internal fun rememberVoiceCallVisualLaunchers(
    conversationId: Uuid,
    filesManager: FilesManager,
    callManager: VoiceCallSessionManager,
): VoiceCallVisualLaunchers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cameraFileName by rememberSaveable(conversationId) { mutableStateOf<String?>(null) }
    var cameraGeneration by rememberSaveable(conversationId) { mutableStateOf<Long?>(null) }
    var pickerGeneration by rememberSaveable(conversationId) { mutableStateOf<Long?>(null) }
    var documentGeneration by rememberSaveable(conversationId) { mutableStateOf<Long?>(null) }

    fun reportError(generation: Long, message: String) {
        if (callManager.visualShareGeneration(conversationId) == generation) {
            callManager.showTransientFallbackNotice(message)
        }
    }

    fun importAndSubmit(sourceUri: Uri, generation: Long, cleanupFile: File? = null) {
        scope.launch {
            try {
                if (callManager.visualShareGeneration(conversationId) != generation) return@launch
                val imported = filesManager.createChatFilesByContents(listOf(sourceUri)).firstOrNull()
                if (imported == null) {
                    reportError(generation, "图片导入失败，请重试")
                } else if (!callManager.submitVisualImage(conversationId, imported.toString(), generation)) {
                    filesManager.deleteChatFiles(listOf(imported))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reportError(generation, "图片导入失败，请重试")
            } finally {
                if (cleanupFile != null) withContext(NonCancellable + Dispatchers.IO) { cleanupFile.delete() }
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val file = cameraFileName?.let(context.cacheDir::resolve)
        val generation = cameraGeneration
        cameraFileName = null
        cameraGeneration = null
        if (success && file != null && generation != null && file.length() > 0L) {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            importAndSubmit(uri, generation, cleanupFile = file)
        } else if (file != null) {
            scope.launch(Dispatchers.IO) { file.delete() }
            if (success && generation != null) reportError(generation, "相机没有返回照片，请重试")
        }
    }
    fun launchCamera(generation: Long) {
        if (callManager.visualShareGeneration(conversationId) != generation) {
            cameraGeneration = null
            return
        }
        val file = context.cacheDir.resolve("voice_cam_${Uuid.random()}.jpg")
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            cameraFileName = file.name
            cameraLauncher.launch(uri)
        }.onFailure {
            cameraFileName = null
            cameraGeneration = null
            scope.launch(Dispatchers.IO) { file.delete() }
            reportError(generation, "无法启动相机")
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraGeneration?.let { generation ->
            if (granted) {
                launchCamera(generation)
            } else {
                cameraGeneration = null
                reportError(generation, "允许相机权限后即可在通话中拍照")
            }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val generation = pickerGeneration
        pickerGeneration = null
        if (uri != null && uri != Uri.EMPTY && generation != null) importAndSubmit(uri, generation)
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val generation = documentGeneration
        documentGeneration = null
        if (uri == null || uri == Uri.EMPTY || generation == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                if (callManager.visualShareGeneration(conversationId) != generation) return@launch
                val displayName = filesManager.getFileNameFromUri(uri).orEmpty()
                if (!VoiceReading.Source(displayName, "").isText) {
                    reportError(generation, "请选择 Markdown 或 TXT 文档")
                    return@launch
                }
                val mimeType = filesManager.getFileMimeType(uri) ?: "text/plain"
                val saved = filesManager.saveUploadFromUri(uri, displayName = displayName, mimeType = mimeType)
                val savedFile = filesManager.getFile(saved)
                val savedUri = Uri.fromFile(savedFile)
                if (callManager.visualShareGeneration(conversationId) != generation ||
                    saved.sizeBytes > VoiceReading.Source.MAX_READING_FILE_BYTES
                ) {
                    filesManager.deleteChatFiles(listOf(savedUri))
                    reportError(generation, "朗读文档不能超过 16 MiB")
                    return@launch
                }
                val attachment = VoiceCallTextAttachment(
                    fileName = saved.displayName,
                    mimeType = saved.mimeType,
                    fileUriString = savedUri.toString(),
                    localFilePath = savedFile.absolutePath,
                )
                if (!callManager.submitCallText(conversationId, "", attachment)) {
                    filesManager.deleteChatFiles(listOf(savedUri))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reportError(generation, "文档导入失败，请重试")
            }
        }
    }

    return VoiceCallVisualLaunchers(
        capturePhoto = capture@{
            val generation = callManager.visualShareGeneration(conversationId) ?: return@capture
            if (cameraGeneration != null) return@capture
            cameraGeneration = generation
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                launchCamera(generation)
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        },
        pickPhoto = pick@{
            val generation = callManager.visualShareGeneration(conversationId) ?: return@pick
            if (pickerGeneration != null) return@pick
            pickerGeneration = generation
            runCatching {
                photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }.onFailure {
                pickerGeneration = null
                reportError(generation, "无法打开系统相册")
            }
        },
        pickDocument = pickDoc@{
            val generation = callManager.visualShareGeneration(conversationId) ?: return@pickDoc
            if (documentGeneration != null) return@pickDoc
            documentGeneration = generation
            runCatching {
                documentPickerLauncher.launch(arrayOf("text/markdown", "text/plain", "text/*", "application/octet-stream"))
            }.onFailure {
                documentGeneration = null
                reportError(generation, "无法打开文档选择器")
            }
        },
    )
}
