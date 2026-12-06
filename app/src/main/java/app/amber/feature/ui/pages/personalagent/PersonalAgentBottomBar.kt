package app.amber.feature.ui.pages.personalagent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import app.amber.feature.ui.components.ds.AmberGlassRole
import app.amber.feature.ui.components.ds.amberGlass
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.ui.theme.LocalAmberTokens
import kotlin.math.abs

enum class PersonalAgentModeTab {
    CHAT,
    TASKS,
    CENTER,
}

/**
 * Resolves the target tab when tapping a segment in the 3-tab mode switcher:
 * tapping the active Tasks/Center tab toggles back to Chat (aligned with iOS `AmberDuetBottomSwitcher`),
 * while tapping Chat always returns to Chat.
 */
internal fun nextModeTabOnTap(
    current: PersonalAgentModeTab,
    tapped: PersonalAgentModeTab,
): PersonalAgentModeTab = when {
    tapped == PersonalAgentModeTab.CHAT -> PersonalAgentModeTab.CHAT
    current == tapped -> PersonalAgentModeTab.CHAT
    else -> tapped
}

/**
 * Resolves the hovered tab during horizontal scrubbing along the 3-segment track.
 */
internal fun resolveScrubbedModeTab(
    x: Float,
    tabMidXs: Map<PersonalAgentModeTab, Pair<Float, Float>>,
): PersonalAgentModeTab? {
    if (tabMidXs.isEmpty()) return null
    tabMidXs.entries.firstOrNull { (_, range) -> x >= range.first && x <= range.second }?.let { return it.key }
    return tabMidXs.entries.minByOrNull { (_, range) ->
        val mid = (range.first + range.second) * 0.5f
        abs(mid - x)
    }?.key
}

/**
 * Iconic Amber Duet `3+1` bottom mode switcher bar:
 * - Left: 3-segment capsule track (`对话 | 任务 [badge] | 中心`) with distinct recessed track,
 *   raised active pill with theme-aware contrast, and horizontal scrub switching
 * - Right: `+1` host switcher capsule (`[icon] 本机 •` / `[icon] 云端 •`)
 */
@Composable
fun PersonalAgentBottomBar(
    selectedTab: PersonalAgentModeTab,
    activeTaskCount: Int,
    selectedRole: GatewayEndpointRole?,
    cloud: MacGatewayRepository.State,
    mac: MacGatewayRepository.State,
    onSelectChat: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenCenter: () -> Unit,
    onSelectHost: (GatewayEndpointRole?) -> Unit,
    onOpenGatewayPairing: () -> Unit,
    modifier: Modifier = Modifier,
    showModeTabs: Boolean = true,
    onScrubTab: ((PersonalAgentModeTab) -> Unit)? = null,
) {
    val tabBounds = remember { mutableStateMapOf<PersonalAgentModeTab, Pair<Float, Float>>() }
    val latestSelectedTab by rememberUpdatedState(selectedTab)
    val latestScrubHandler by rememberUpdatedState(onScrubTab)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag("personal-agent-bottom-bar")
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Left: 3-segment track well with tap + horizontal scrub (hidden when wide right split-pane hosts Tasks/Notes/Artifacts)
        AnimatedVisibility(
            visible = showModeTabs,
            enter = fadeIn(tween(durationMillis = 200, easing = FastOutSlowInEasing)) +
                expandHorizontally(
                    animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                    expandFrom = Alignment.Start,
                ),
            exit = fadeOut(tween(durationMillis = 150, easing = FastOutSlowInEasing)) +
                shrinkHorizontally(
                    animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                    shrinkTowards = Alignment.Start,
                ),
        ) {
            Row(
                modifier = Modifier
                    .height(34.dp)
                    .testTag("personal-agent-mode-tabs")
                    .amberGlass(CircleShape, AmberGlassRole.Well)
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures { change, _ ->
                            val target = resolveScrubbedModeTab(change.position.x, tabBounds) ?: return@detectHorizontalDragGestures
                            if (target != latestSelectedTab) {
                                val handler = latestScrubHandler
                                if (handler != null) {
                                    handler(target)
                                } else {
                                    when (target) {
                                        PersonalAgentModeTab.CHAT -> onSelectChat()
                                        PersonalAgentModeTab.TASKS -> onOpenTasks()
                                        PersonalAgentModeTab.CENTER -> onOpenCenter()
                                    }
                                }
                            }
                        }
                    }
                    .padding(3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ModeSegmentButton(
                    label = stringResource(R.string.personal_agent_tab_chat),
                    selected = selectedTab == PersonalAgentModeTab.CHAT,
                    badgeCount = 0,
                    onClick = onSelectChat,
                    modifier = Modifier
                        .testTag("personal-agent-tab-chat")
                        .onGloballyPositioned { coords ->
                            val rect = coords.boundsInParent()
                            tabBounds[PersonalAgentModeTab.CHAT] = rect.left to rect.right
                        },
                )
                ModeSegmentButton(
                    label = stringResource(R.string.personal_agent_tab_tasks),
                    selected = selectedTab == PersonalAgentModeTab.TASKS,
                    badgeCount = activeTaskCount,
                    onClick = onOpenTasks,
                    modifier = Modifier
                        .testTag("personal-agent-tab-tasks")
                        .onGloballyPositioned { coords ->
                            val rect = coords.boundsInParent()
                            tabBounds[PersonalAgentModeTab.TASKS] = rect.left to rect.right
                        },
                )
                ModeSegmentButton(
                    label = stringResource(R.string.personal_agent_tab_center),
                    selected = selectedTab == PersonalAgentModeTab.CENTER,
                    badgeCount = 0,
                    onClick = onOpenCenter,
                    modifier = Modifier
                        .testTag("personal-agent-tab-center")
                        .onGloballyPositioned { coords ->
                            val rect = coords.boundsInParent()
                            tabBounds[PersonalAgentModeTab.CENTER] = rect.left to rect.right
                        },
                )
            }
        }

        Spacer(Modifier.weight(1f))

        // Right: +1 host switcher pill
        PersonalAgentHostPill(
            selectedRole = selectedRole,
            cloud = cloud,
            mac = mac,
            onSelectHost = onSelectHost,
            onOpenGatewayPairing = onOpenGatewayPairing,
        )
    }
}

@Composable
private fun ModeSegmentButton(
    label: String,
    selected: Boolean,
    badgeCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    // The selected tab is a raised glass lens resting in the well (iOS `DuetActiveModeLensModifier`):
    // keep the Lens amberGlass static (Outline/Brush/dropShadow never rebuilt per frame) and drive
    // its fade purely on the GPU graphicsLayer alpha.
    val lensPresenceState = animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "modeTabLens",
    )
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .height(28.dp)
            .semantics { this.selected = selected }
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer { alpha = lensPresenceState.value }
                .amberGlass(CircleShape, AmberGlassRole.Lens),
        )
        Row(
            modifier = Modifier
                .height(28.dp)
                .clip(CircleShape)
                .indication(interactionSource, ripple(bounded = true))
                .padding(horizontal = if (badgeCount > 0) 11.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            ModeSegmentLabel(
                label = label,
                selected = selected,
            )
            if (badgeCount > 0) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 15.dp)
                        .widthIn(min = 15.dp)
                        .clip(CircleShape)
                        .background(tokens.accent)
                        .padding(horizontal = 4.5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                        color = tokens.accentInk,
                        fontSize = 9.5.sp,
                        lineHeight = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeSegmentLabel(
    label: String,
    selected: Boolean,
) {
    val tokens = LocalAmberTokens.current
    // Use `tokens.ink3` (muted) for unselected tabs rather than `tokens.ink2` because portable
    // theme palettes map `ink2 == ink`, which previously flattened selected vs unselected copy.
    val targetTextColor = if (selected) tokens.ink else tokens.ink3
    val animatedTextColor by animateColorAsState(
        targetValue = targetTextColor,
        animationSpec = tween(durationMillis = 160),
        label = "modeTabText",
    )
    Text(
        text = label,
        color = animatedTextColor,
        fontSize = 12.5.sp,
        lineHeight = 15.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        maxLines = 1,
    )
}
