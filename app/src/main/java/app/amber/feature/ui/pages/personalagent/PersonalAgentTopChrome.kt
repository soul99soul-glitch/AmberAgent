package app.amber.feature.ui.pages.personalagent

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.ui.components.ds.AmberGlassRole
import app.amber.feature.ui.components.ds.amberGlass
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.Inbox
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Menu
import kotlin.math.abs

internal val PersonalAgentTopChromeHeight = 104.dp
internal val PersonalAgentTopChromeCompactHeight = 60.dp
private val UnreadDotRed = Color(0xFFE5484D)

internal fun personalAgentTopChromeHeight(compactHeader: Boolean): Dp =
    if (compactHeader) PersonalAgentTopChromeCompactHeight else PersonalAgentTopChromeHeight

/**
 * Floating 3-piece Personal Agent top bar aligned with iOS & HarmonyOS Amber Duet:
 * - Soft vertical gradient fade from `bg` to transparent (zero hard divider line)
 * - Top-left 44dp circular raised Menu (`≡`) button opening the Workspace bottom sheet,
 *   with a restrained red dot when any non-current Specialist Bot has unread replies
 * - Centered 70dp Persona / Specialist Bot Medallion + overlapping bottom pill
 *   (supports horizontal swipe to cycle Main ⇄ Specialist Bots + subtle pagination dots when >=1 bot exists)
 * - Top-right 44dp circular raised Artifact Shelf button with optional artifact count badge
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
    hasUnreadOtherBots: Boolean = false,
    activeSpecialistBot: SpecialistBot? = null,
    botSlotCount: Int = 1,
    activeBotSlotIndex: Int = 0,
    onSwipeBot: ((delta: Int) -> Unit)? = null,
    compactHeader: Boolean = false,
    readingWidthDp: Int = 0,
    conversationOffsetXPx: () -> Float = { 0f },
    trailingEndInsetPx: () -> Float = { 0f },
) {
    val tokens = LocalAmberTokens.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val menuA11y = stringResource(R.string.personal_agent_top_menu_a11y)
    val shelfA11y = stringResource(R.string.personal_agent_top_shelf_a11y)
    val personaA11y = if (activeSpecialistBot != null) {
        stringResource(R.string.specialist_bot_top_a11y)
    } else {
        stringResource(R.string.personal_agent_top_persona_a11y)
    }
    val showBotPagination = botSlotCount > 1
    val swipeThresholdPx = with(density) { 32.dp.toPx() }
    val isWideReadingColumn = readingWidthDp > 0
    val resolvedHeight = when {
        compactHeader -> PersonalAgentTopChromeCompactHeight - 8.dp
        showBotPagination -> PersonalAgentTopChromeHeight - 4.dp
        else -> PersonalAgentTopChromeHeight - 12.dp
    }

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
        // Left: 44dp raised circular Menu button — ALWAYS visible at all widths.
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
                    modifier = Modifier.size(19.dp),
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

        if (compactHeader) {
            // Short wide screens (heightDp < 720): compact horizontal avatar + pill island.
            Column(
                modifier = centerContainerModifier.padding(top = 4.dp),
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
                            )
                            .semantics { contentDescription = personaA11y },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (activeSpecialistBot != null) {
                            SpecialistBotTopMedallion(
                                emoji = activeSpecialistBot.avatarEmoji,
                                diameter = 40.dp,
                                generating = generating,
                                interactionSource = medallionInteraction,
                            )
                        } else {
                            AmberPersonaMedallion(
                                diameter = 40.dp,
                                generating = generating,
                                interactionSource = medallionInteraction,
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
                modifier = centerContainerModifier,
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
                        )
                        .semantics { contentDescription = personaA11y },
                    contentAlignment = Alignment.Center,
                ) {
                    if (activeSpecialistBot != null) {
                        SpecialistBotTopMedallion(
                            emoji = activeSpecialistBot.avatarEmoji,
                            diameter = 70.dp,
                            generating = generating,
                            interactionSource = medallionInteraction,
                        )
                    } else {
                        AmberPersonaMedallion(
                            diameter = 70.dp,
                            generating = generating,
                            interactionSource = medallionInteraction,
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

        // Right: 44dp raised circular Artifact Shelf button (shifts left cleanly when inline stage opens)
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = if (compactHeader) 4.dp else 6.dp)
                .graphicsLayer {
                    translationX = -trailingEndInsetPx()
                },
        ) {
            FloatingTopCircleButton(
                onClick = onToggleShelf,
                contentDescription = shelfA11y,
                selected = shelfOpen,
                modifier = Modifier.testTag("personal-agent-artifact-shelf"),
            ) {
                Icon(
                    imageVector = Lucide.Inbox,
                    contentDescription = null,
                    tint = if (shelfOpen) tokens.accent else tokens.ink,
                    modifier = Modifier.size(19.dp),
                )
            }

            if (shelfItemCount > 0) {
                val badgeText = if (shelfItemCount > 99) "99+" else shelfItemCount.toString()
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 3.dp, y = (-3).dp)
                        .heightIn(min = 18.dp)
                        .widthIn(min = 18.dp)
                        .clip(CircleShape)
                        .background(tokens.accent)
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badgeText,
                        color = tokens.accentInk,
                        fontSize = 10.sp,
                        lineHeight = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun SpecialistBotTopMedallion(
    emoji: String,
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
                    Modifier.drawWithContent {
                        drawContent()
                        val strokePx = 2.dp.toPx()
                        drawCircle(
                            color = ringAccent.copy(alpha = pulseAlphaState.value),
                            radius = (size.minDimension - strokePx) * 0.5f,
                            style = Stroke(width = strokePx),
                        )
                    }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = emoji.ifBlank { app.amber.feature.bot.SpecialistBotStore.DEFAULT_AVATAR_EMOJI },
            fontSize = if (diameter <= 44.dp) 18.sp else 30.sp,
            maxLines = 1,
        )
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
            .size(44.dp)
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
