package app.amber.feature.ui.pages.personalagent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.prompts.PersonaAvatarRuntimeState
import app.amber.feature.ui.components.ds.AmberGlassRole
import app.amber.feature.ui.components.ds.amberGlass
import app.amber.feature.ui.pages.chat.ShelfItemKind
import app.amber.feature.ui.pages.chat.TopRightDynamicSlot
import app.amber.feature.ui.pages.chat.TopRightSlotPriority
import app.amber.feature.ui.pages.chat.TopRightSlotTone
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.AppWindow
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.Clipboard
import com.composables.icons.lucide.File
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.ImageUp
import com.composables.icons.lucide.Inbox
import com.composables.icons.lucide.Layers
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Menu
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RotateCcw
import com.composables.icons.lucide.Share
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.Video
import kotlin.math.abs
import kotlin.math.roundToInt

internal val PersonalAgentTopChromeHeight = 104.dp
internal val PersonalAgentTopChromeCompactHeight = 60.dp
internal val TopBarCircleButtonSize = 40.dp
private val UnreadDotRed = Color(0xFFE5484D)
private val DynamicSlotDangerRed = Color(0xFFE5484D)
private val DynamicSlotWarmOrange = Color(0xFFEA7C24)

internal fun personalAgentTopChromeHeight(
    compactHeader: Boolean,
    hideCenterPersonaAvatar: Boolean = false,
): Dp = if (compactHeader || hideCenterPersonaAvatar) {
    PersonalAgentTopChromeCompactHeight
} else {
    PersonalAgentTopChromeHeight
}

/**
 * Floating 3-piece Personal Agent top bar aligned with iOS & HarmonyOS Amber Duet:
 * - Soft vertical gradient fade from `bg` to transparent (zero hard divider line)
 * - Top-left 44dp circular raised Menu (`≡`) button opening the Workspace bottom sheet,
 *   with a restrained red dot when any non-current Specialist Bot has unread replies
 * - Centered 70dp Persona / Specialist Bot Medallion + overlapping bottom pill
 *   (supports horizontal swipe to cycle Main ⇄ Specialist Bots + subtle pagination dots when >=1 bot exists)
 * - Top-right 40dp dynamic button, with no reserved space when idle
 */
@Composable
fun PersonalAgentTopChrome(
    topicLabel: String,
    generating: Boolean,
    shelfOpen: Boolean,
    shelfItemCount: Int,
    onOpenWorkspace: () -> Unit,
    onOpenAgentSoul: () -> Unit,
    onTopicClick: () -> Unit,
    onStop: () -> Unit,
    onToggleShelf: () -> Unit,
    modifier: Modifier = Modifier,
    dynamicSlot: TopRightDynamicSlot = TopRightDynamicSlot.None,
    onDynamicSlotClick: (TopRightDynamicSlot.Active) -> Unit = {},
    onDynamicSlotDismiss: (TopRightDynamicSlot.Active) -> Unit = {},
    onExportConversation: (() -> Unit)? = null,
    onNewTopic: (() -> Unit)? = null,
    hasUnreadOtherBots: Boolean = false,
    activeSpecialistBot: SpecialistBot? = null,
    botSlotCount: Int = 1,
    activeBotSlotIndex: Int = 0,
    onSwipeBot: ((delta: Int) -> Unit)? = null,
    compactHeader: Boolean = false,
    hideCenterPersonaAvatar: Boolean = false,
    readingWidthDp: Int = 0,
    conversationOffsetXPx: () -> Float = { 0f },
    trailingEndInsetPx: () -> Float = { 0f },
    personaRuntimeState: PersonaAvatarRuntimeState =
        if (generating) PersonaAvatarRuntimeState.WORKING else PersonaAvatarRuntimeState.IDLE,
    medallionOccluded: Boolean = false,
) {
    val tokens = LocalAmberTokens.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val menuA11y = stringResource(R.string.personal_agent_top_menu_a11y)
    val personaA11y = if (activeSpecialistBot != null) {
        stringResource(R.string.specialist_bot_top_a11y)
    } else {
        stringResource(R.string.personal_agent_top_persona_a11y)
    }
    val showBotPagination = botSlotCount > 1
    val swipeThresholdPx = with(density) { 32.dp.toPx() }
    val isWideReadingColumn = readingWidthDp > 0
    val useCompactChromeMetrics = compactHeader || hideCenterPersonaAvatar
    val targetHeight = when {
        useCompactChromeMetrics -> PersonalAgentTopChromeCompactHeight - 8.dp
        showBotPagination -> PersonalAgentTopChromeHeight - 4.dp
        else -> PersonalAgentTopChromeHeight - 12.dp
    }
    val resolvedHeight by animateDpAsState(
        targetValue = targetHeight,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "personalAgentTopChromeHeight",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0.0f to tokens.bg.copy(alpha = 0.97f),
                    0.52f to tokens.bg.copy(alpha = 0.92f),
                    0.78f to tokens.bg.copy(alpha = 0.58f),
                    1.0f to Color.Transparent,
                ),
            )
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 16.dp, vertical = if (compactHeader) 4.dp else 6.dp)
            .height(resolvedHeight),
    ) {
        // Left: 40dp raised circular Menu button — ALWAYS visible and vertically stationary across sidebar toggles.
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(top = if (compactHeader) 4.dp else 6.dp),
        ) {
            FloatingTopCircleButton(
                onClick = onOpenWorkspace,
                contentDescription = menuA11y,
                modifier = Modifier.testTag("personal-agent-more"),
            ) {
                Icon(
                    imageVector = Lucide.Menu,
                    contentDescription = null,
                    tint = tokens.ink,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (hasUnreadOtherBots) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = (-1).dp, y = 1.dp)
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(UnreadDotRed)
                        .border(1.5.dp, tokens.bg, CircleShape)
                        .testTag("personal-agent-unread-dot"),
                )
            }
        }

        // Center: Persona or Specialist Bot Medallion + Topic pill
        // On wide screens, aligned to the fixed reading column and translated on GPU in lockstep.
        val centerSwipeModifier = if (showBotPagination && onSwipeBot != null) {
            Modifier.pointerInput(botSlotCount, activeBotSlotIndex, onSwipeBot) {
                var drag = Offset.Zero
                detectDragGestures(
                    onDragStart = { drag = Offset.Zero },
                    onDrag = { _, delta -> drag += delta },
                    onDragEnd = {
                        if (abs(drag.x) >= swipeThresholdPx && abs(drag.x) > abs(drag.y)) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSwipeBot(if (drag.x < 0f) 1 else -1)
                        }
                    },
                )
            }
        } else {
            Modifier
        }

        val centerContainerModifier = if (isWideReadingColumn) {
            Modifier
                .align(Alignment.TopStart)
                .width(readingWidthDp.dp)
                .graphicsLayer {
                    // Compensate for the parent's 16dp start padding so x aligns exactly with reading column.
                    translationX = conversationOffsetXPx() - 16.dp.toPx()
                }
                .wrapContentSize(Alignment.TopCenter)
                .then(centerSwipeModifier)
        } else {
            Modifier
                .align(Alignment.TopCenter)
                .then(centerSwipeModifier)
        }

        val medallionInteraction = remember { MutableInteractionSource() }
        val medallionPressed by medallionInteraction.collectIsPressedAsState()
        val medallionScaleState = animateFloatAsState(
            targetValue = if (medallionPressed) 0.94f else 1f,
            animationSpec = tween(durationMillis = 120, easing = FastOutSlowInEasing),
            label = "medallionPressScale",
        )

        AnimatedVisibility(
            visible = !hideCenterPersonaAvatar,
            enter = fadeIn(tween(durationMillis = 200, easing = FastOutSlowInEasing)) +
                scaleIn(
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    initialScale = 0.86f,
                ),
            exit = fadeOut(tween(durationMillis = 150, easing = FastOutSlowInEasing)) +
                scaleOut(
                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                    targetScale = 0.86f,
                ),
            modifier = centerContainerModifier,
        ) {
            if (compactHeader) {
                // Short wide screens (heightDp < 720): compact horizontal avatar + pill island.
                Column(
                    modifier = Modifier.padding(top = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .testTag("chat-header-agent-soul")
                                .graphicsLayer {
                                    val scale = medallionScaleState.value
                                    scaleX = scale
                                    scaleY = scale
                                }
                                .combinedClickable(
                                    interactionSource = medallionInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onOpenAgentSoul,
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onToggleShelf()
                                    },
                                )
                                .semantics { contentDescription = personaA11y },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (activeSpecialistBot != null) {
                                SpecialistBotTopMedallion(
                                    bot = activeSpecialistBot,
                                    diameter = 40.dp,
                                    generating = generating,
                                    interactionSource = medallionInteraction,
                                )
                            } else {
                                AmberPersonaMedallion(
                                    diameter = 40.dp,
                                    generating = generating,
                                    interactionSource = medallionInteraction,
                                    runtimeState = personaRuntimeState,
                                    occluded = medallionOccluded,
                                )
                            }
                        }

                        TopicCapsulePill(
                            label = topicLabel,
                            generating = generating,
                            onClick = onTopicClick,
                            onLongClick = if (generating) onStop else null,
                            modifier = Modifier.testTag("chat-header-topic"),
                        )
                    }

                    if (showBotPagination) {
                        Row(
                            modifier = Modifier.testTag("personal-agent-bot-dots"),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            repeat(botSlotCount) { index ->
                                val active = index == activeBotSlotIndex
                                Box(
                                    modifier = Modifier
                                        .size(if (active) 5.dp else 4.dp)
                                        .clip(CircleShape)
                                        .background(
                                            tokens.ink.copy(alpha = if (active) 0.52f else 0.18f),
                                        ),
                                )
                            }
                        }
                    }
                }
            } else {
                Box(
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .testTag("chat-header-agent-soul")
                            .graphicsLayer {
                                val scale = medallionScaleState.value
                                scaleX = scale
                                scaleY = scale
                            }
                            .combinedClickable(
                                interactionSource = medallionInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = onOpenAgentSoul,
                                onLongClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onToggleShelf()
                                },
                            )
                            .semantics { contentDescription = personaA11y },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (activeSpecialistBot != null) {
                            SpecialistBotTopMedallion(
                                bot = activeSpecialistBot,
                                diameter = 70.dp,
                                generating = generating,
                                interactionSource = medallionInteraction,
                            )
                        } else {
                            AmberPersonaMedallion(
                                diameter = 70.dp,
                                generating = generating,
                                interactionSource = medallionInteraction,
                                runtimeState = personaRuntimeState,
                                occluded = medallionOccluded,
                            )
                        }
                    }

                    TopicCapsulePill(
                        label = topicLabel,
                        generating = generating,
                        onClick = onTopicClick,
                        onLongClick = if (generating) onStop else null,
                        modifier = Modifier
                            .padding(top = 60.dp)
                            .testTag("chat-header-topic"),
                    )

                    if (showBotPagination) {
                        Row(
                            modifier = Modifier
                                .padding(top = 91.dp)
                                .testTag("personal-agent-bot-dots"),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            repeat(botSlotCount) { index ->
                                val active = index == activeBotSlotIndex
                                Box(
                                    modifier = Modifier
                                        .size(if (active) 5.dp else 4.dp)
                                        .clip(CircleShape)
                                        .background(
                                            tokens.ink.copy(alpha = if (active) 0.52f else 0.18f),
                                        ),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Right: Unified 40dp liquid glass dynamic slot (0dp completely empty when idle).
        val activeDynamicSlot = dynamicSlot as? TopRightDynamicSlot.Active
        var lastRenderedSlot by remember { mutableStateOf<TopRightDynamicSlot.Active?>(null) }
        SideEffect {
            if (activeDynamicSlot != null) lastRenderedSlot = activeDynamicSlot
        }
        var fallbackMenuExpanded by remember(activeDynamicSlot?.priority, activeDynamicSlot?.dismissKey) {
            mutableStateOf(false)
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = if (compactHeader) 4.dp else 6.dp)
                .graphicsLayer {
                    translationX = -trailingEndInsetPx()
                },
        ) {
            AnimatedVisibility(
                visible = activeDynamicSlot != null,
                enter = slideInHorizontally(
                    animationSpec = spring(
                        dampingRatio = 0.78f,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                    initialOffsetX = { -it * 2 },
                ) + scaleIn(
                    animationSpec = spring(
                        dampingRatio = 0.78f,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                    initialScale = 0.68f,
                ) + fadeIn(tween(durationMillis = 160)),
                exit = slideOutHorizontally(
                    animationSpec = spring(
                        dampingRatio = 0.9f,
                        stiffness = Spring.StiffnessMedium,
                    ),
                    targetOffsetX = { -it * 2 },
                ) + scaleOut(
                    animationSpec = spring(
                        dampingRatio = 0.9f,
                        stiffness = Spring.StiffnessMedium,
                    ),
                    targetScale = 0.68f,
                ) + fadeOut(tween(durationMillis = 140)),
            ) {
                val rendered = activeDynamicSlot ?: lastRenderedSlot
                if (rendered != null) {
                    TopRightDynamicGlassButton(
                        slot = rendered,
                        interactive = activeDynamicSlot != null,
                        onClick = { onDynamicSlotClick(rendered) },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            fallbackMenuExpanded = true
                        },
                        onSwipeUpDismiss = {
                            if (rendered.dismissible) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onDynamicSlotDismiss(rendered)
                            }
                        },
                    )
                }
            }

            DropdownMenu(
                expanded = fallbackMenuExpanded && activeDynamicSlot != null,
                onDismissRequest = { fallbackMenuExpanded = false },
                modifier = Modifier.testTag("personal-agent-dynamic-fallback-menu"),
            ) {
                DropdownMenuItem(
                    text = { Text("产物架") },
                    leadingIcon = {
                        Icon(
                            imageVector = Lucide.Inbox,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    onClick = {
                        fallbackMenuExpanded = false
                        onToggleShelf()
                    },
                )
                if (onExportConversation != null) {
                    DropdownMenuItem(
                        text = { Text("导出") },
                        leadingIcon = {
                            Icon(
                                imageVector = Lucide.Share,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        onClick = {
                            fallbackMenuExpanded = false
                            onExportConversation()
                        },
                    )
                }
                if (onNewTopic != null) {
                    DropdownMenuItem(
                        text = { Text("新话题") },
                        leadingIcon = {
                            Icon(
                                imageVector = Lucide.Plus,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        onClick = {
                            fallbackMenuExpanded = false
                            onNewTopic()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TopRightDynamicGlassButton(
    slot: TopRightDynamicSlot.Active,
    interactive: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onSwipeUpDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val density = LocalDensity.current
    val swipeUpThresholdPx = with(density) { 24.dp.toPx() }
    val latestSwipeDismiss by rememberUpdatedState(onSwipeUpDismiss)
    var dragOffsetY by remember(slot.dismissKey, slot.priority, interactive) { mutableStateOf(0f) }

    val tint = when (slot.tone) {
        TopRightSlotTone.ACCENT -> tokens.accent
        TopRightSlotTone.DANGER_RED -> DynamicSlotDangerRed
        TopRightSlotTone.WARNING_ORANGE -> DynamicSlotWarmOrange
        TopRightSlotTone.MONOCHROME -> tokens.ink
    }
    slot.deviceTask?.let { task ->
        app.amber.feature.ui.pages.chat.DeviceTaskTimerButton(task, tint, interactive, onClick, onLongClick)
        return
    }
    val icon: ImageVector = when (slot.priority) {
        TopRightSlotPriority.L1_DEVICE_TASK -> return
        TopRightSlotPriority.L1_APPROVAL -> Lucide.ShieldCheck
        TopRightSlotPriority.L1_EMERGENCY_STOP -> Lucide.Square
        TopRightSlotPriority.L1_RETRY -> Lucide.RotateCcw
        TopRightSlotPriority.L2_CONTINUITY -> Lucide.ArrowRightLeft
        TopRightSlotPriority.L2_RETURN_DEW -> if (slot.isScreenshotDew) Lucide.ImageUp else Lucide.Clipboard
        TopRightSlotPriority.L2_WHISPER -> Lucide.Sparkles
        TopRightSlotPriority.L3_OFFSCREEN_ARTIFACT -> when (slot.artifactKind) {
            ShelfItemKind.MINI_APP -> Lucide.AppWindow
            ShelfItemKind.HTML -> Lucide.Layers
            ShelfItemKind.IMAGE -> Lucide.Image
            ShelfItemKind.VIDEO -> Lucide.Video
            else -> Lucide.File
        }
    }

    // ONLY L1 Approval carries a restrained slow breathing ring.
    val breathingAlpha: State<Float>? = if (slot.showBreathingRing) {
        val transition = rememberInfiniteTransition(label = "l1ApprovalBreath")
        transition.animateFloat(
            initialValue = 0.16f,
            targetValue = 0.62f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "l1ApprovalBreathAlpha",
        )
    } else {
        null
    }

    // Optional thin 1.5dp accent progress arc when a remote device task is running.
    val remoteSweepAngle: State<Float>? = if (slot.showRemoteProgressRing && !slot.showBreathingRing) {
        val transition = rememberInfiniteTransition(label = "remoteProgressRing")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1500, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "remoteProgressRotation",
        )
    } else {
        null
    }

    val ringAccent = tokens.accent
    Box(
        modifier = Modifier
            .offset { IntOffset(0, dragOffsetY.roundToInt()) }
            .size(TopBarCircleButtonSize)
            .testTag("personal-agent-dynamic-slot")
            .amberGlass(CircleShape, AmberGlassRole.Control, highlighted = slot.showBreathingRing)
            .drawWithCache {
                val strokePx = 1.5.dp.toPx()
                val inset = strokePx * 0.5f
                val circleRadius = (size.minDimension - strokePx) * 0.5f
                val circleStroke = Stroke(width = strokePx)
                val arcStroke = Stroke(width = strokePx, cap = StrokeCap.Round)
                val arcTopLeft = Offset(inset, inset)
                val arcSize = Size(size.width - strokePx, size.height - strokePx)
                val arcColor = ringAccent.copy(alpha = 0.82f)
                onDrawWithContent {
                    drawContent()
                    if (breathingAlpha != null) {
                        drawCircle(
                            color = ringAccent.copy(alpha = breathingAlpha.value),
                            radius = circleRadius,
                            style = circleStroke,
                        )
                    } else if (remoteSweepAngle != null) {
                        drawArc(
                            color = arcColor,
                            startAngle = remoteSweepAngle.value - 90f,
                            sweepAngle = 110f,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = arcStroke,
                        )
                    }
                }
            }
            .then(
                if (slot.dismissible && interactive) {
                    Modifier.pointerInput(slot.dismissKey, slot.priority, swipeUpThresholdPx) {
                        detectVerticalDragGestures(
                            onVerticalDrag = { _, dragAmount ->
                                dragOffsetY = (dragOffsetY + dragAmount).coerceIn(-swipeUpThresholdPx * 1.4f, 0f)
                            },
                            onDragEnd = {
                                if (dragOffsetY <= -swipeUpThresholdPx) {
                                    dragOffsetY = 0f
                                    latestSwipeDismiss()
                                } else {
                                    dragOffsetY = 0f
                                }
                            },
                            onDragCancel = { dragOffsetY = 0f },
                        )
                    }
                } else {
                    Modifier
                },
            )
            .then(if (interactive) Modifier
                .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongClick)
                .semantics { this.contentDescription = slot.contentDescription }
            else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun SpecialistBotTopMedallion(
    bot: SpecialistBot,
    diameter: Dp,
    generating: Boolean,
    interactionSource: InteractionSource? = null,
) {
    val tokens = LocalAmberTokens.current
    val pulseAlphaState: State<Float>? = if (generating) {
        val transition = rememberInfiniteTransition(label = "botMedallionPulse")
        transition.animateFloat(
            initialValue = 0.28f,
            targetValue = 0.85f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "botMedallionRingAlpha",
        )
    } else {
        null
    }

    Box(
        modifier = Modifier
            .size(diameter)
            .amberGlass(CircleShape, AmberGlassRole.Control, highlighted = generating)
            .then(
                if (pulseAlphaState != null) {
                    val ringAccent = tokens.accent
                    Modifier.drawWithCache {
                        val strokePx = 2.dp.toPx()
                        val radius = (size.minDimension - strokePx) * 0.5f
                        val ringStroke = Stroke(width = strokePx)
                        onDrawWithContent {
                            drawContent()
                            drawCircle(
                                color = ringAccent.copy(alpha = pulseAlphaState.value),
                                radius = radius,
                                style = ringStroke,
                            )
                        }
                    }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        SpecialistBotAvatar(bot.avatarPath, bot.avatarEmoji, diameter, if (diameter <= 44.dp) 18.sp else 30.sp)
        if (interactionSource != null) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(CircleShape)
                    .indication(interactionSource, ripple(bounded = true)),
            )
        }
    }
}

@Composable
private fun FloatingTopCircleButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .size(TopBarCircleButtonSize)
            .amberGlass(CircleShape, AmberGlassRole.Control, highlighted = selected)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun TopicCapsulePill(
    label: String,
    generating: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val pulseState: State<Float>? = if (generating) {
        val transition = rememberInfiniteTransition(label = "topicPillPulse")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "topicPillDotAlpha",
        )
    } else {
        null
    }

    Box(
        modifier = modifier
            .heightIn(min = 26.dp)
            .widthIn(max = 184.dp)
            .amberGlass(CircleShape, AmberGlassRole.Chip)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (generating) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .graphicsLayer { alpha = pulseState?.value ?: 1f }
                        .clip(CircleShape)
                        .background(tokens.accent),
                )
            }
            Text(
                text = label,
                color = tokens.ink,
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
