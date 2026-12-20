package app.amber.feature.voice

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.amber.core.files.FilesManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.uuid.Uuid
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.feature.ui.components.ds.AmberGlassRole
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt
import app.amber.feature.ui.components.ds.amberGlass
import app.amber.feature.ui.theme.LocalAmberTokens
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.BookOpen
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Hand
import com.composables.icons.lucide.Headphones
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.MicOff
import com.composables.icons.lucide.Minimize2
import com.composables.icons.lucide.Phone
import com.composables.icons.lucide.PhoneOff
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Send
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.Volume2
import com.composables.icons.lucide.Wrench
import com.composables.icons.lucide.X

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
    onToggleSpeaker: () -> Unit,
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
        val caption = floatingCaption(uiState)
        AnimatedVisibility(
            visible = caption != null && uiState.phase != VoiceCallPhase.FAILED,
            enter = fadeIn(tween(180)) + slideInVertically { it / 2 },
            exit = fadeOut(tween(140)) + slideOutVertically { it / 2 },
        ) {
            if (caption != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .amberGlass(RoundedCornerShape(14.dp), AmberGlassRole.Control)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (caption.isNotice) {
                        Icon(
                            imageVector = Lucide.TriangleAlert,
                            contentDescription = null,
                            tint = tokens.accent,
                            modifier = Modifier.size(13.dp),
                        )
                    } else if (caption.isStatus &&
                        (uiState.phase == VoiceCallPhase.ACTING ||
                            uiState.phase == VoiceCallPhase.THINKING ||
                            uiState.phase == VoiceCallPhase.RECONNECTING)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 1.8.dp,
                            color = tokens.accent,
                        )
                    }
                    Text(
                        text = caption.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (caption.isStatus &&
                            (uiState.phase == VoiceCallPhase.ACTING || uiState.phase == VoiceCallPhase.RECONNECTING)
                        ) {
                            tokens.accent
                        } else {
                            tokens.ink2
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        val readingProgress = uiState.readingProgress
        AnimatedVisibility(
            visible = !readingProgress.isNullOrBlank() && uiState.phase != VoiceCallPhase.FAILED,
            enter = fadeIn(tween(160)) + slideInVertically { it / 2 },
            exit = fadeOut(tween(120)) + slideOutVertically { it / 2 },
        ) {
            if (!readingProgress.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .amberGlass(RoundedCornerShape(14.dp), AmberGlassRole.Control)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Lucide.BookOpen,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = readingProgress,
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (onStopReading != null) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onStopReading),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Lucide.X,
                                contentDescription = "停止朗读",
                                tint = tokens.ink3,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = photoMenuExpanded && hasVisualActions && uiState.phase.isActive,
            enter = fadeIn(tween(150)) + slideInVertically { it / 2 },
            exit = fadeOut(tween(120)) + slideOutVertically { it / 2 },
        ) {
            VoiceVisualShareStrip(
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
                onToggleSpeaker = onToggleSpeaker,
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
    onPickDocument: (() -> Unit)? = null,
    onCapturePhoto: (() -> Unit)?,
    onPickPhoto: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .amberGlass(RoundedCornerShape(16.dp), AmberGlassRole.Control)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "通话附件",
            style = MaterialTheme.typography.labelMedium,
            color = tokens.ink3,
            modifier = Modifier.weight(1f),
        )
        if (onPickDocument != null) {
            Surface(
                modifier = Modifier
                    .height(30.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onPickDocument),
                shape = CircleShape,
                color = tokens.accent.copy(alpha = 0.14f),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Lucide.FileText,
                        contentDescription = "选文档朗读",
                        tint = tokens.accent,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "朗读文档",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.accent,
                    )
                }
            }
        }
        if (onCapturePhoto != null) {
            Surface(
                modifier = Modifier
                    .height(30.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onCapturePhoto),
                shape = CircleShape,
                color = tokens.accent.copy(alpha = 0.14f),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Camera,
                        contentDescription = "拍一张",
                        tint = tokens.accent,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "拍一张",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.accent,
                    )
                }
            }
        }
        if (onPickPhoto != null) {
            Surface(
                modifier = Modifier
                    .height(30.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onPickPhoto),
                shape = CircleShape,
                color = tokens.surface.copy(alpha = 0.9f),
                border = BorderStroke(0.5.dp, tokens.floatingOutline),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Image,
                        contentDescription = "选图",
                        tint = tokens.ink2,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "选图",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = tokens.ink,
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveTalkBarRow(
    uiState: VoiceCallUiState,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>?,
    accentColor: Color,
    photoMenuExpanded: Boolean,
    showVisualButton: Boolean,
    showTextInputButton: Boolean = false,
    onTogglePhotoMenu: () -> Unit,
    onOpenTextInput: () -> Unit = {},
    onExpandOrb: () -> Unit,
    onInterrupt: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onTogglePushToTalk: () -> Unit,
    onEndCall: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val pillShape = RoundedCornerShape(29.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .amberGlass(pillShape, AmberGlassRole.Control)
            .padding(start = 6.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 48dp brand orb badge -> tap to expand immersive orb
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(accentColor.copy(alpha = 0.95f), accentColor.copy(alpha = 0.55f))
                    )
                )
                .clickable(onClick = onExpandOrb),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = phaseBrandIcon(uiState.phase, uiState.isMuted),
                contentDescription = "展开全屏声波球",
                tint = Color.White,
                modifier = Modifier.size(19.dp),
            )
        }

        // 5 reactive bars + phase title + timer + badge
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                VoiceTalkBarFiveBars(
                    phase = uiState.phase,
                    isMuted = uiState.isMuted,
                    fallbackInputLevel = uiState.inputLevel,
                    fallbackOutputLevel = uiState.outputLevel,
                    audioLevelsFlow = audioLevelsFlow,
                    tint = accentColor,
                )
                Text(
                    text = if (uiState.isMuted) "已静音" else uiState.phase.displayTitle,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = VoiceCallSummaryFormatter.formatDuration(uiState.durationSeconds),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = tokens.ink3,
                )
                Text(
                    text = "·",
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.ink3,
                )
                Text(
                    text = uiState.executionTargetLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = tokens.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Push-to-talk button in cascaded PTT mode
        if (!uiState.isRealtimeFullDuplex && uiState.interruptMode == VoiceCallInterruptMode.PUSH_TO_TALK) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (uiState.isPushToTalkActive) tokens.accent else tokens.accent.copy(alpha = 0.14f)
                    )
                    .clickable(enabled = !uiState.isPushToTalkCommitting, onClick = onTogglePushToTalk),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (uiState.isPushToTalkActive) Lucide.AudioLines else Lucide.Mic,
                    contentDescription = when {
                        uiState.isPushToTalkCommitting -> "正在提交语音"
                        uiState.isPushToTalkActive -> "说完发送"
                        else -> "点按说话"
                    },
                    tint = when {
                        uiState.isPushToTalkCommitting -> tokens.ink4
                        uiState.isPushToTalkActive -> Color.White
                        else -> tokens.accent
                    },
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        // Speaking state one-tap barge-in button
        AnimatedVisibility(
            visible = uiState.phase == VoiceCallPhase.SPEAKING,
            enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.75f),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.75f),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(tokens.accent.copy(alpha = 0.15f))
                    .clickable(onClick = onInterrupt),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Lucide.Hand,
                    contentDescription = "打断说话",
                    tint = tokens.accent,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        // Compact mid-call text input button
        if (showTextInputButton) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(tokens.surface.copy(alpha = 0.8f))
                    .clickable(onClick = onOpenTextInput),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Lucide.Send,
                    contentDescription = "通话中发文字",
                    tint = tokens.ink2,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        // Compact visual share button (capture / pick photo / pick reading document while staying on call)
        if (showVisualButton) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (photoMenuExpanded) tokens.accent.copy(alpha = 0.16f) else tokens.surface.copy(alpha = 0.8f)
                    )
                    .clickable(onClick = onTogglePhotoMenu),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Lucide.Camera,
                    contentDescription = "拍一张或选图",
                    tint = if (photoMenuExpanded) tokens.accent else tokens.ink2,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        // Audio route button
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(tokens.surface.copy(alpha = 0.8f))
                .clickable(onClick = onToggleSpeaker),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = when (uiState.audioRoute) {
                    VoiceAudioRoute.BLUETOOTH, VoiceAudioRoute.HEADPHONES -> Lucide.Headphones
                    VoiceAudioRoute.SPEAKER -> Lucide.Volume2
                    VoiceAudioRoute.RECEIVER -> Lucide.Phone
                },
                contentDescription = uiState.audioRoute.displayTitle,
                tint = if (uiState.audioRoute == VoiceAudioRoute.SPEAKER) tokens.accent else tokens.ink2,
                modifier = Modifier.size(16.dp),
            )
        }

        // Mute toggle
        val redAccent = Color(0xFFE5484D)
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(
                    if (uiState.isMuted) redAccent.copy(alpha = 0.15f) else tokens.surface.copy(alpha = 0.8f)
                )
                .clickable(onClick = onToggleMute),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (uiState.isMuted) Lucide.MicOff else Lucide.Mic,
                contentDescription = if (uiState.isMuted) "取消静音" else "静音",
                tint = if (uiState.isMuted) redAccent else tokens.ink2,
                modifier = Modifier.size(16.dp),
            )
        }

        // Prominent red End pill
        Surface(
            modifier = Modifier
                .height(36.dp)
                .clip(CircleShape)
                .clickable(onClick = onEndCall),
            shape = CircleShape,
            color = redAccent,
            contentColor = Color.White,
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "挂断",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                )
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

/**
 * Optional full-screen immersive breathing Amber Orb view toggleable from the TalkBar orb badge.
 */
@Composable
fun VoiceCallImmersiveOrbOverlay(
    uiState: VoiceCallUiState,
    onCollapseToBar: () -> Unit,
    onInterrupt: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onEndCall: () -> Unit,
    onCapturePhoto: (() -> Unit)? = null,
    onPickPhoto: (() -> Unit)? = null,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>? = null,
) {
    val tokens = LocalAmberTokens.current
    var photoMenuExpanded by remember(uiState.conversationId) { mutableStateOf(false) }
    val hasVisualActions = onCapturePhoto != null || onPickPhoto != null
    val accent = phaseAccentColor(uiState.phase, uiState.isMuted, tokens.accent, tokens.ink3)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.bg.copy(alpha = 0.96f))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = uiState.agentName.ifBlank { "Amber" },
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = tokens.ink,
                )
                Text(
                    text = "${VoiceCallSummaryFormatter.formatDuration(uiState.durationSeconds)} · ${uiState.executionTargetLabel}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = tokens.ink3,
                )
            }
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onCollapseToBar),
                shape = CircleShape,
                color = tokens.surface,
                border = BorderStroke(0.5.dp, tokens.floatingOutline),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Minimize2,
                        contentDescription = "回到聊天",
                        tint = tokens.ink2,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "回到聊天",
                        style = MaterialTheme.typography.labelMedium,
                        color = tokens.ink2,
                    )
                }
            }
        }

        // Center breathing orb + live caption
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            VoiceCallImmersiveOrbCircle(
                phase = uiState.phase,
                isMuted = uiState.isMuted,
                accent = accent,
                fallbackInputLevel = uiState.inputLevel,
                fallbackOutputLevel = uiState.outputLevel,
                audioLevelsFlow = audioLevelsFlow,
                onInterrupt = onInterrupt,
            )

            Text(
                text = if (uiState.isMuted) "已静音" else uiState.phase.displayTitle,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = tokens.ink,
            )

            val readingProgress = uiState.readingProgress
            if (!readingProgress.isNullOrBlank()) {
                Text(
                    text = readingProgress,
                    style = MaterialTheme.typography.labelMedium,
                    color = tokens.accent,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            val caption = floatingCaptionLine(uiState)
            if (!caption.isNullOrBlank()) {
                Text(
                    text = caption,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.ink2,
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        // Bottom controls
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AnimatedVisibility(
                visible = photoMenuExpanded && hasVisualActions,
                enter = fadeIn(tween(150)) + slideInVertically { it / 2 },
                exit = fadeOut(tween(120)) + slideOutVertically { it / 2 },
            ) {
                VoiceVisualShareStrip(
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasVisualActions) {
                    OrbActionCircle(
                        icon = Lucide.Camera,
                        label = "发图",
                        active = photoMenuExpanded,
                        onClick = { photoMenuExpanded = !photoMenuExpanded },
                    )
                }
                OrbActionCircle(
                    icon = when (uiState.audioRoute) {
                        VoiceAudioRoute.BLUETOOTH, VoiceAudioRoute.HEADPHONES -> Lucide.Headphones
                        VoiceAudioRoute.SPEAKER -> Lucide.Volume2
                        VoiceAudioRoute.RECEIVER -> Lucide.Phone
                    },
                    label = uiState.audioRoute.displayTitle,
                    active = uiState.audioRoute == VoiceAudioRoute.SPEAKER,
                    onClick = onToggleSpeaker,
                )
                OrbActionCircle(
                    icon = if (uiState.isMuted) Lucide.MicOff else Lucide.Mic,
                    label = if (uiState.isMuted) "取消静音" else "静音",
                    active = uiState.isMuted,
                    danger = uiState.isMuted,
                    onClick = onToggleMute,
                )
                OrbActionCircle(
                    icon = Lucide.PhoneOff,
                    label = "挂断",
                    active = true,
                    danger = true,
                    onClick = onEndCall,
                )
            }
        }
    }
}

@Composable
private fun OrbActionCircle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val red = Color(0xFFE5484D)
    val bg = when {
        danger && active -> red
        active -> tokens.accent.copy(alpha = 0.16f)
        else -> tokens.surface
    }
    val tint = when {
        danger && active -> Color.White
        active -> tokens.accent
        else -> tokens.ink2
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(bg)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(imageVector = icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            color = tokens.ink3,
        )
    }
}

@Composable
private fun VoiceCallImmersiveOrbCircle(
    phase: VoiceCallPhase,
    isMuted: Boolean,
    accent: Color,
    fallbackInputLevel: Float,
    fallbackOutputLevel: Float,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>?,
    onInterrupt: () -> Unit,
) {
    val infinite = rememberInfiniteTransition(label = "orbBreath")
    val breathState = infinite.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1_600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "orbBreathScale",
    )
    val liveLevelsState = audioLevelsFlow?.collectAsStateWithLifecycle()
    val orbBrush = remember(accent) {
        Brush.radialGradient(
            colors = listOf(
                accent.copy(alpha = 0.95f),
                accent.copy(alpha = 0.55f),
                accent.copy(alpha = 0.16f),
            ),
        )
    }

    Box(
        modifier = Modifier
            .size(164.dp)
            .graphicsLayer {
                val levels = liveLevelsState?.value
                val activeEnergy = when (phase) {
                    VoiceCallPhase.SPEAKING -> levels?.outputLevel ?: fallbackOutputLevel
                    VoiceCallPhase.HEARING, VoiceCallPhase.LISTENING -> levels?.inputLevel ?: fallbackInputLevel
                    else -> 0.18f
                }.coerceIn(0f, 1f)
                val orbScale = breathState.value + activeEnergy * 0.18f
                scaleX = orbScale
                scaleY = orbScale
            }
            .clip(CircleShape)
            .background(orbBrush)
            .clickable(enabled = phase == VoiceCallPhase.SPEAKING, onClick = onInterrupt),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = phaseBrandIcon(phase, isMuted),
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(44.dp),
        )
    }
}

private val FIVE_BAR_WEIGHTS = floatArrayOf(0.55f, 0.85f, 1.0f, 0.80f, 0.50f)

@Composable
private fun VoiceTalkBarFiveBars(
    phase: VoiceCallPhase,
    isMuted: Boolean,
    fallbackInputLevel: Float,
    fallbackOutputLevel: Float,
    audioLevelsFlow: StateFlow<VoiceAudioLevels>?,
    tint: Color,
) {
    val infinite = rememberInfiniteTransition(label = "fiveBars")
    val pulseState = infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "fiveBarsPulse",
    )
    val liveLevelsState = audioLevelsFlow?.collectAsStateWithLifecycle()
    val barsWidth = with(LocalDensity.current) {
        (5 * 2.5.dp.roundToPx() + 4 * 2.dp.roundToPx()).toDp()
    }
    Canvas(Modifier.width(barsWidth).height(16.dp)) {
        val pulse = pulseState.value
        val levels = liveLevelsState?.value
        val inputLevel = levels?.inputLevel ?: fallbackInputLevel
        val outputLevel = levels?.outputLevel ?: fallbackOutputLevel
        val level = when {
            isMuted -> 0.08f
            phase == VoiceCallPhase.SPEAKING -> outputLevel.coerceAtLeast(0.28f)
            phase == VoiceCallPhase.HEARING -> inputLevel.coerceAtLeast(0.32f)
            phase == VoiceCallPhase.LISTENING -> inputLevel.coerceAtLeast(0.14f)
            phase == VoiceCallPhase.THINKING || phase == VoiceCallPhase.ACTING -> 0.24f + pulse * 0.25f
            else -> 0.12f
        }
        val barWidthPx = 2.5.dp.roundToPx().toFloat()
        val gapPx = 2.dp.roundToPx().toFloat()
        val cornerRadius = CornerRadius(barWidthPx * 0.5f, barWidthPx * 0.5f)
        val centerY = size.height * 0.5f
        for (idx in FIVE_BAR_WEIGHTS.indices) {
            val weight = FIVE_BAR_WEIGHTS[idx]
            val phaseWave = if (idx % 2 == 0) pulse else (1f - pulse)
            val fraction = (level * weight * (0.72f + 0.28f * phaseWave)).coerceIn(0.2f, 1f)
            val barHeightPx = (4f + 12f * fraction).dp.roundToPx().toFloat()
            val left = idx * (barWidthPx + gapPx)
            drawRoundRect(
                color = tint,
                topLeft = Offset(left, (centerY - barHeightPx * 0.5f).roundToInt().toFloat()),
                size = Size(barWidthPx, barHeightPx),
                cornerRadius = cornerRadius,
            )
        }
    }
}

private data class FloatingCaption(
    val text: String,
    val isStatus: Boolean = false,
    val isNotice: Boolean = false,
)

private fun floatingCaption(uiState: VoiceCallUiState): FloatingCaption? {
    uiState.fallbackNotice?.takeIf { it.isNotBlank() }?.let {
        return FloatingCaption(text = it, isNotice = true)
    }
    uiState.activeStatusLine?.takeIf { it.isNotBlank() }?.let {
        return FloatingCaption(text = it, isStatus = true)
    }
    if (!uiState.showLiveTranscript) return null
    if (uiState.phase == VoiceCallPhase.SPEAKING && uiState.liveAgentCaption.isNotBlank()) {
        return FloatingCaption(text = uiState.liveAgentCaption)
    }
    if (uiState.liveUserTranscript.isNotBlank()) {
        return FloatingCaption(text = uiState.liveUserTranscript)
    }
    return null
}

private fun floatingCaptionLine(uiState: VoiceCallUiState): String? = floatingCaption(uiState)?.text

private fun phaseAccentColor(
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
