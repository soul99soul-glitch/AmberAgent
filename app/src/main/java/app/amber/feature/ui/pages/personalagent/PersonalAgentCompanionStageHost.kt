package app.amber.feature.ui.pages.personalagent

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.prompts.PersonaAvatarRuntimeState
import app.amber.feature.prompts.rememberStabilizedPersonaAvatarState
import kotlinx.coroutines.flow.Flow
import app.amber.feature.ui.adaptive.ChatStageState
import app.amber.feature.ui.adaptive.PersonaStageTab
import app.amber.feature.ui.adaptive.StageArtifactSubKind
import app.amber.feature.ui.adaptive.StageContentKind
import app.amber.feature.ui.adaptive.StageMode
import app.amber.feature.ui.pages.chat.ShelfItem
import app.amber.feature.ui.pages.chat.ShelfItemKind
import app.amber.feature.ui.theme.JetBrainsMonoFamily
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.composables.icons.lucide.Bell
import com.composables.icons.lucide.ChevronLeft
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.Inbox
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Pin
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Settings
import com.composables.icons.lucide.X

/**
 * Real, non-fabricated persona status metadata shown in the Muse-style Persona Hero stage.
 */
@Immutable
internal data class PersonaStageHeroInfo(
    val displayName: String,
    val statusText: String,
    val isLiveReady: Boolean,
    val generating: Boolean,
    val activeSpecialistBot: SpecialistBot? = null,
    val runtimeState: PersonaAvatarRuntimeState =
        if (generating) PersonaAvatarRuntimeState.WORKING else PersonaAvatarRuntimeState.IDLE,
    val runtimeStateFlow: Flow<PersonaAvatarRuntimeState>? = null,
    val occluded: Boolean = false,
)

/**
 * Non-modal docked right split-pane sidebar for foldable / wide-screen Personal Agent
 * (Muse macOS style). Hosted directly as the trailing sibling inside a `Row` alongside
 * the `weight(1f)` conversation pane:
 * - Zero modal scrim: the left conversation and composer stay 100% interactive at all times.
 * - Smoothly slides/expands horizontally from the right edge (`260ms FastOutSlowIn`) while
 *   keeping its internal width fixed at [stageWidthDp] so typography and tabs never squish.
 * - Separated from the conversation pane by a restrained `1dp` vertical divider (`tokens.line`).
 */
@Composable
internal fun PersonalAgentInlineSplitPane(
    stageState: ChatStageState,
    stageMode: StageMode,
    stageWidthDp: Int,
    heroInfo: PersonaStageHeroInfo,
    activeTaskCount: Int,
    unreadNotesCount: Int,
    artifactCount: Int,
    recapNodeCount: Int,
    recapLoading: Boolean,
    selectedArtifact: ShelfItem?,
    onClose: () -> Unit,
    onTogglePin: () -> Unit,
    onOpenPersonaEditor: () -> Unit,
    onSelectPersonaTab: (PersonaStageTab) -> Unit,
    onBackToArtifactShelf: () -> Unit,
    onOpenProactiveSettings: () -> Unit,
    onRefreshRecap: () -> Unit,
    tasksBody: @Composable () -> Unit,
    notesBody: @Composable () -> Unit,
    artifactsShelfBody: @Composable () -> Unit,
    artifactDetailBody: @Composable (ShelfItem) -> Unit,
    recapBody: @Composable () -> Unit,
    runBody: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (stageMode != StageMode.INLINE) return

    val tokens = LocalAmberTokens.current
    val stageOpen = stageState.isOpen

    // Keep last non-null content during exit animation so panel does not blank out mid-slide.
    var renderedKind by remember { mutableStateOf(stageState.content ?: StageContentKind.PERSONA) }
    stageState.content?.let { renderedKind = it }

    val canGoBackToShelf = stageState.canNavigateBackToArtifactShelf && selectedArtifact != null
    BackHandler(enabled = stageOpen && canGoBackToShelf) {
        onBackToArtifactShelf()
    }

    AnimatedVisibility(
        visible = stageOpen,
        enter = expandHorizontally(
            animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
            expandFrom = Alignment.Start,
        ) + fadeIn(tween(durationMillis = 180, easing = FastOutSlowInEasing)),
        exit = shrinkHorizontally(
            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
            shrinkTowards = Alignment.Start,
        ) + fadeOut(tween(durationMillis = 150, easing = FastOutSlowInEasing)),
        modifier = modifier.fillMaxHeight(),
    ) {
        Row(
            modifier = Modifier
                .width(stageWidthDp.dp)
                .fillMaxHeight()
                .background(tokens.surface)
                .testTag("personal-agent-stage-inline"),
        ) {
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(tokens.line)
                    .testTag("personal-agent-stage-divider"),
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                StagePanelContent(
                    kind = renderedKind,
                    stageState = stageState,
                    stageMode = stageMode,
                    heroInfo = heroInfo,
                    activeTaskCount = activeTaskCount,
                    unreadNotesCount = unreadNotesCount,
                    artifactCount = artifactCount,
                    recapNodeCount = recapNodeCount,
                    recapLoading = recapLoading,
                    selectedArtifact = selectedArtifact,
                    onClose = onClose,
                    onTogglePin = onTogglePin,
                    onOpenPersonaEditor = onOpenPersonaEditor,
                    onSelectPersonaTab = onSelectPersonaTab,
                    onBackToArtifactShelf = onBackToArtifactShelf,
                    onOpenProactiveSettings = onOpenProactiveSettings,
                    onRefreshRecap = onRefreshRecap,
                    tasksBody = tasksBody,
                    notesBody = notesBody,
                    artifactsShelfBody = artifactsShelfBody,
                    artifactDetailBody = artifactDetailBody,
                    recapBody = recapBody,
                    runBody = runBody,
                )
            }
        }
    }
}

@Composable
internal fun PersonalAgentAmberSeamOverlay(
    visible: Boolean,
    onOpenFromSeam: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(durationMillis = 160, easing = FastOutSlowInEasing)),
        exit = fadeOut(tween(durationMillis = 120, easing = FastOutSlowInEasing)),
        modifier = modifier.fillMaxSize(),
    ) {
        AmberSeamIndicator(onOpenFromSeam = onOpenFromSeam)
    }
}

/**
 * Unified right-side companion stage host + Muse-style Persona stage + Amber Seam indicator.
 *
 * Follows unslop craft principles:
 * - [StageMode.INLINE] (`expanded >= 920dp`): `tokens.surface` background, quiet 1px left hairline
 *   (`tokens.line2`), zero heavy shadow, slides smoothly from the right edge (`280ms FastOutSlowIn`).
 * - [StageMode.OVERLAY] (`medium 600..919dp`): `tokens.ink` 8% light / 36% dark scrim + right-docked
 *   20dp rounded panel with subtle neutral shadow; tapping scrim or pressing Back closes.
 * - [StageContentKind.PERSONA]: Muse-style top-right pin/close + centered 92dp circular avatar hero
 *   with 28dp bottom-right pencil button + name + real status line + 3-segment pill bar (任务/动态/产物).
 * - Amber Seam: quiet 2x28dp solid accent line on the right edge (zero glow/pulse, 24x88dp hit target)
 *   when closed with unseen background updates.
 */
@Composable
internal fun PersonalAgentCompanionStageHost(
    stageState: ChatStageState,
    stageMode: StageMode,
    stageWidthDp: Int,
    heroInfo: PersonaStageHeroInfo,
    activeTaskCount: Int,
    unreadNotesCount: Int,
    artifactCount: Int,
    recapNodeCount: Int,
    recapLoading: Boolean,
    selectedArtifact: ShelfItem?,
    onClose: () -> Unit,
    onTogglePin: () -> Unit,
    onOpenFromSeam: () -> Unit,
    onOpenPersonaEditor: () -> Unit,
    onSelectPersonaTab: (PersonaStageTab) -> Unit,
    onBackToArtifactShelf: () -> Unit,
    onOpenProactiveSettings: () -> Unit,
    onRefreshRecap: () -> Unit,
    tasksBody: @Composable () -> Unit,
    notesBody: @Composable () -> Unit,
    artifactsShelfBody: @Composable () -> Unit,
    artifactDetailBody: @Composable (ShelfItem) -> Unit,
    recapBody: @Composable () -> Unit,
    runBody: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (stageMode == StageMode.SHEET) return

    val tokens = LocalAmberTokens.current
    val density = LocalDensity.current
    val stageOpen = stageState.isOpen

    // Keep last non-null content during exit animation so panel does not blank out mid-slide.
    var renderedKind by remember { mutableStateOf(stageState.content ?: StageContentKind.PERSONA) }
    stageState.content?.let { renderedKind = it }

    val canGoBackToShelf = stageState.canNavigateBackToArtifactShelf && selectedArtifact != null
    BackHandler(enabled = stageOpen && (stageMode == StageMode.OVERLAY || canGoBackToShelf)) {
        if (canGoBackToShelf) onBackToArtifactShelf() else onClose()
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 1. Medium overlay scrim
        if (stageMode == StageMode.OVERLAY) {
            AnimatedVisibility(
                visible = stageOpen,
                enter = fadeIn(tween(durationMillis = 220, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(durationMillis = 180, easing = FastOutSlowInEasing)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(tokens.ink.copy(alpha = if (tokens.isDark) 0.36f else 0.08f))
                        .testTag("personal-agent-stage-scrim")
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onClose,
                        ),
                )
            }
        }

        // 2. Right-docked companion stage (inline or overlay)
        AnimatedVisibility(
            visible = stageOpen,
            enter = slideInHorizontally(
                animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                initialOffsetX = { it },
            ) + fadeIn(tween(durationMillis = 180, easing = FastOutSlowInEasing)),
            exit = slideOutHorizontally(
                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                targetOffsetX = { it },
            ) + fadeOut(tween(durationMillis = 160, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.TopEnd),
        ) {
            if (stageMode == StageMode.INLINE) {
                Row(
                    modifier = Modifier
                        .width(stageWidthDp.dp)
                        .fillMaxHeight()
                        .background(tokens.surface)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .testTag("personal-agent-stage-inline"),
                ) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(tokens.line)
                            .testTag("personal-agent-stage-divider"),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        StagePanelContent(
                            kind = renderedKind,
                            stageState = stageState,
                            stageMode = stageMode,
                            heroInfo = heroInfo,
                            activeTaskCount = activeTaskCount,
                            unreadNotesCount = unreadNotesCount,
                            artifactCount = artifactCount,
                            recapNodeCount = recapNodeCount,
                            recapLoading = recapLoading,
                            selectedArtifact = selectedArtifact,
                            onClose = onClose,
                            onTogglePin = onTogglePin,
                            onOpenPersonaEditor = onOpenPersonaEditor,
                            onSelectPersonaTab = onSelectPersonaTab,
                            onBackToArtifactShelf = onBackToArtifactShelf,
                            onOpenProactiveSettings = onOpenProactiveSettings,
                            onRefreshRecap = onRefreshRecap,
                            tasksBody = tasksBody,
                            notesBody = notesBody,
                            artifactsShelfBody = artifactsShelfBody,
                            artifactDetailBody = artifactDetailBody,
                            recapBody = recapBody,
                            runBody = runBody,
                        )
                    }
                }
            } else {
                val overlayShape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp)
                Surface(
                    modifier = Modifier
                        .width(stageWidthDp.dp)
                        .fillMaxHeight()
                        .then(
                            if (tokens.isDark) {
                                Modifier
                            } else {
                                Modifier.shadow(
                                    elevation = 16.dp,
                                    shape = overlayShape,
                                    ambientColor = Color.Black.copy(alpha = 0.08f),
                                    spotColor = Color.Black.copy(alpha = 0.08f),
                                )
                            },
                        )
                        .clip(overlayShape)
                        .border(0.75.dp, tokens.line, overlayShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .testTag("personal-agent-stage-overlay"),
                    shape = overlayShape,
                    color = tokens.surface,
                    contentColor = tokens.ink,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    StagePanelContent(
                        kind = renderedKind,
                        stageState = stageState,
                        stageMode = stageMode,
                        heroInfo = heroInfo,
                        activeTaskCount = activeTaskCount,
                        unreadNotesCount = unreadNotesCount,
                        artifactCount = artifactCount,
                        recapNodeCount = recapNodeCount,
                        recapLoading = recapLoading,
                        selectedArtifact = selectedArtifact,
                        onClose = onClose,
                        onTogglePin = onTogglePin,
                        onOpenPersonaEditor = onOpenPersonaEditor,
                        onSelectPersonaTab = onSelectPersonaTab,
                        onBackToArtifactShelf = onBackToArtifactShelf,
                        onOpenProactiveSettings = onOpenProactiveSettings,
                        onRefreshRecap = onRefreshRecap,
                        tasksBody = tasksBody,
                        notesBody = notesBody,
                        artifactsShelfBody = artifactsShelfBody,
                        artifactDetailBody = artifactDetailBody,
                        recapBody = recapBody,
                        runBody = runBody,
                    )
                }
            }
        }

        // 3. Signature detail: Amber Seam (2x28dp solid accent bar at right edge, zero glow/pulse)
        AnimatedVisibility(
            visible = !stageOpen && stageState.unseenCount > 0,
            enter = fadeIn(tween(durationMillis = 160, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(durationMillis = 120, easing = FastOutSlowInEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            AmberSeamIndicator(onOpenFromSeam = onOpenFromSeam)
        }
    }
}

@Composable
private fun StagePanelContent(
    kind: StageContentKind,
    stageState: ChatStageState,
    stageMode: StageMode,
    heroInfo: PersonaStageHeroInfo,
    activeTaskCount: Int,
    unreadNotesCount: Int,
    artifactCount: Int,
    recapNodeCount: Int,
    recapLoading: Boolean,
    selectedArtifact: ShelfItem?,
    onClose: () -> Unit,
    onTogglePin: () -> Unit,
    onOpenPersonaEditor: () -> Unit,
    onSelectPersonaTab: (PersonaStageTab) -> Unit,
    onBackToArtifactShelf: () -> Unit,
    onOpenProactiveSettings: () -> Unit,
    onRefreshRecap: () -> Unit,
    tasksBody: @Composable () -> Unit,
    notesBody: @Composable () -> Unit,
    artifactsShelfBody: @Composable () -> Unit,
    artifactDetailBody: @Composable (ShelfItem) -> Unit,
    recapBody: @Composable () -> Unit,
    runBody: @Composable () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    if (kind == StageContentKind.PERSONA) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surface)
                .navigationBarsPadding(),
        ) {
            PersonaAvatarHero(
                heroInfo = heroInfo,
                stageMode = stageMode,
                pinned = stageState.pinnedOnExpanded,
                onTogglePin = onTogglePin,
                onClose = onClose,
                onOpenPersonaEditor = onOpenPersonaEditor,
            )
            PersonaSegmentedBar(
                selectedTab = stageState.personaTab,
                activeTaskCount = activeTaskCount,
                unreadNotesCount = unreadNotesCount,
                artifactCount = artifactCount,
                onSelectTab = onSelectPersonaTab,
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (stageState.personaTab) {
                    PersonaStageTab.TASKS -> tasksBody()
                    PersonaStageTab.NOTES -> notesBody()
                    PersonaStageTab.ARTIFACTS -> {
                        if (stageState.artifactSubKind == StageArtifactSubKind.DETAIL && selectedArtifact != null) {
                            Column(modifier = Modifier.fillMaxSize()) {
                                ArtifactSubDetailHeader(
                                    title = selectedArtifact.label.ifBlank { stringResource(R.string.chat_shelf) },
                                    onBack = onBackToArtifactShelf,
                                )
                                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                    artifactDetailBody(selectedArtifact)
                                }
                            }
                        } else {
                            artifactsShelfBody()
                        }
                    }
                }
            }
        }
    } else {
        val title = when (kind) {
            StageContentKind.TASKS -> stringResource(R.string.personal_agent_tab_tasks)
            StageContentKind.NOTES -> stringResource(R.string.personal_agent_tab_center)
            StageContentKind.RECAP -> "对话回顾"
            StageContentKind.ARTIFACTS -> {
                if (stageState.artifactSubKind == StageArtifactSubKind.DETAIL && selectedArtifact != null) {
                    selectedArtifact.label.ifBlank { stringResource(R.string.chat_shelf) }
                } else {
                    stringResource(R.string.chat_shelf)
                }
            }
            StageContentKind.RUN -> "执行沙盒"
            StageContentKind.PERSONA -> heroInfo.displayName
        }
        val secondaryMeta = when (kind) {
            StageContentKind.TASKS -> if (activeTaskCount > 0) "$activeTaskCount 进行中" else ""
            StageContentKind.NOTES -> if (unreadNotesCount > 0) "$unreadNotesCount 未读" else ""
            StageContentKind.ARTIFACTS -> {
                if (stageState.artifactSubKind == StageArtifactSubKind.SHELF && artifactCount > 0) {
                    artifactCount.toString()
                } else {
                    ""
                }
            }
            StageContentKind.RECAP -> if (recapNodeCount > 0) "$recapNodeCount 节点" else ""
            else -> ""
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surface)
                .navigationBarsPadding(),
        ) {
            StageHeader(
                title = title,
                secondaryMeta = secondaryMeta,
                kind = kind,
                canBackToShelf = stageState.canNavigateBackToArtifactShelf && selectedArtifact != null,
                stageMode = stageMode,
                pinned = stageState.pinnedOnExpanded,
                recapLoading = recapLoading,
                onBackToShelf = onBackToArtifactShelf,
                onOpenProactiveSettings = onOpenProactiveSettings,
                onRefreshRecap = onRefreshRecap,
                onTogglePin = onTogglePin,
                onClose = onClose,
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (kind) {
                    StageContentKind.TASKS -> tasksBody()
                    StageContentKind.NOTES -> notesBody()
                    StageContentKind.ARTIFACTS -> {
                        if (stageState.artifactSubKind == StageArtifactSubKind.DETAIL && selectedArtifact != null) {
                            artifactDetailBody(selectedArtifact)
                        } else {
                            artifactsShelfBody()
                        }
                    }
                    StageContentKind.RECAP -> recapBody()
                    StageContentKind.RUN -> runBody()
                    StageContentKind.PERSONA -> Unit
                }
            }
        }
    }
}

@Composable
private fun StageHeader(
    title: String,
    secondaryMeta: String,
    kind: StageContentKind,
    canBackToShelf: Boolean,
    stageMode: StageMode,
    pinned: Boolean,
    recapLoading: Boolean,
    onBackToShelf: () -> Unit,
    onOpenProactiveSettings: () -> Unit,
    onRefreshRecap: () -> Unit,
    onTogglePin: () -> Unit,
    onClose: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 4.dp, start = 14.dp, end = 12.dp)
                .height(48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (canBackToShelf) {
                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClick = onBackToShelf)
                        .padding(start = 4.dp, end = 8.dp)
                        .testTag("stage-artifact-back"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(
                        imageVector = Lucide.ChevronLeft,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "列表",
                        color = tokens.accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    color = tokens.ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (secondaryMeta.isNotEmpty()) {
                    Text(
                        text = secondaryMeta,
                        color = tokens.ink3,
                        fontSize = 12.sp,
                        fontFamily = JetBrainsMonoFamily,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            if (kind == StageContentKind.NOTES) {
                StageCircleIconButton(
                    icon = Lucide.Settings,
                    contentDescription = stringResource(R.string.personal_agent_notes_settings_a11y),
                    tint = tokens.ink2,
                    size = 30.dp,
                    onClick = onOpenProactiveSettings,
                )
            } else if (kind == StageContentKind.RECAP) {
                StageCircleIconButton(
                    icon = Lucide.RefreshCw,
                    contentDescription = "刷新回顾",
                    tint = if (recapLoading) tokens.ink3 else tokens.accent,
                    size = 30.dp,
                    enabled = !recapLoading,
                    onClick = onRefreshRecap,
                )
            }

            PinAndCloseControls(
                stageMode = stageMode,
                pinned = pinned,
                buttonSize = 30.dp,
                onTogglePin = onTogglePin,
                onClose = onClose,
            )
        }
        HorizontalDivider(thickness = 0.5.dp, color = tokens.line)
    }
}

@Composable
private fun PersonaAvatarHero(
    heroInfo: PersonaStageHeroInfo,
    stageMode: StageMode,
    pinned: Boolean,
    onTogglePin: () -> Unit,
    onClose: () -> Unit,
    onOpenPersonaEditor: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val editA11y = if (heroInfo.activeSpecialistBot != null) "编辑专职助手" else "编辑形象与人设"

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(top = 6.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp, bottom = 12.dp, start = 14.dp, end = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 84dp circular avatar hero + bottom-right 26dp edit pencil button inside 92x92 frame
            Box(
                modifier = Modifier
                    .size(92.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClick = onOpenPersonaEditor,
                    )
                    .semantics { contentDescription = editA11y }
                    .testTag("persona-stage-hero-avatar"),
                contentAlignment = Alignment.BottomEnd,
            ) {
                Box(
                    modifier = Modifier.size(92.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val bot = heroInfo.activeSpecialistBot
                    if (bot != null) {
                        Box(
                            modifier = Modifier
                                .size(84.dp)
                                .clip(CircleShape)
                                .background(tokens.bg)
                                .border(1.dp, tokens.line2, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = bot.avatarEmoji.ifBlank { SpecialistBotStore.DEFAULT_AVATAR_EMOJI },
                                fontSize = 36.sp,
                                maxLines = 1,
                            )
                        }
                    } else {
                        val rawHeroState = heroInfo.runtimeStateFlow
                            ?.collectAsStateWithLifecycle(initialValue = heroInfo.runtimeState)
                            ?.value
                            ?: heroInfo.runtimeState
                        val stabilizedHeroState = rememberStabilizedPersonaAvatarState(
                            rawState = rawHeroState,
                            resetKey = heroInfo.runtimeStateFlow ?: Unit,
                        )
                        AmberPersonaMedallion(
                            diameter = 84.dp,
                            generating = heroInfo.generating,
                            runtimeState = stabilizedHeroState,
                            occluded = heroInfo.occluded,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .padding(end = 2.dp, bottom = 2.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(tokens.surface)
                        .border(0.75.dp, tokens.floatingOutline, CircleShape)
                        .clickable(role = Role.Button, onClick = onOpenPersonaEditor)
                        .semantics { contentDescription = editA11y }
                        .testTag("persona-stage-edit-pencil"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Lucide.Pencil,
                        contentDescription = null,
                        tint = tokens.ink2,
                        modifier = Modifier.size(12.5.dp),
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Text(
                text = heroInfo.displayName.ifBlank { "Amber" },
                color = tokens.ink,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Spacer(Modifier.height(4.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                heroInfo.generating -> tokens.accent
                                heroInfo.isLiveReady -> tokens.signal
                                else -> tokens.ink3
                            },
                        ),
                )
                Text(
                    text = heroInfo.statusText,
                    color = tokens.ink2,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Top-right quiet pin & close controls aligned with the left top bar centerline
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 10.dp, end = 12.dp),
        ) {
            PinAndCloseControls(
                stageMode = stageMode,
                pinned = pinned,
                buttonSize = 30.dp,
                onTogglePin = onTogglePin,
                onClose = onClose,
            )
        }
    }
}

@Composable
private fun PersonaSegmentedBar(
    selectedTab: PersonaStageTab,
    activeTaskCount: Int,
    unreadNotesCount: Int,
    artifactCount: Int,
    onSelectTab: (PersonaStageTab) -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                .heightIn(min = 34.dp)
                .height(IntrinsicSize.Min)
                .clip(RoundedCornerShape(11.dp))
                .background(tokens.surface2)
                .border(0.75.dp, tokens.line, RoundedCornerShape(11.dp))
                .padding(3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            PersonaSegmentChip(
                tab = PersonaStageTab.TASKS,
                selected = selectedTab == PersonaStageTab.TASKS,
                icon = Lucide.CircleCheck,
                label = stringResource(R.string.personal_agent_tab_tasks),
                count = activeTaskCount,
                onClick = { onSelectTab(PersonaStageTab.TASKS) },
                modifier = Modifier.weight(1f),
            )
            PersonaSegmentChip(
                tab = PersonaStageTab.NOTES,
                selected = selectedTab == PersonaStageTab.NOTES,
                icon = Lucide.Bell,
                label = "动态",
                count = unreadNotesCount,
                onClick = { onSelectTab(PersonaStageTab.NOTES) },
                modifier = Modifier.weight(1f),
            )
            PersonaSegmentChip(
                tab = PersonaStageTab.ARTIFACTS,
                selected = selectedTab == PersonaStageTab.ARTIFACTS,
                icon = Lucide.Inbox,
                label = "产物",
                count = artifactCount,
                onClick = { onSelectTab(PersonaStageTab.ARTIFACTS) },
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(thickness = 0.5.dp, color = tokens.line)
    }
}

@Composable
private fun PersonaSegmentChip(
    tab: PersonaStageTab,
    selected: Boolean,
    icon: ImageVector,
    label: String,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val shape = RoundedCornerShape(8.dp) // nested radius: 11 - 3 = 8dp
    Row(
        modifier = modifier
            .fillMaxHeight()
            .heightIn(min = 28.dp)
            .clip(shape)
            .background(if (selected) tokens.surface else Color.Transparent)
            .then(
                if (selected) Modifier.border(0.75.dp, tokens.line, shape) else Modifier,
            )
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 3.dp, vertical = 4.dp)
            .testTag("persona-stage-tab-${tab.wireName}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) tokens.ink else tokens.ink2,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = label,
            color = if (selected) tokens.ink else tokens.ink2,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (count > 0) {
            Text(
                text = if (count > 99) "99+" else count.toString(),
                color = if (selected) tokens.accent else tokens.ink3,
                fontSize = 10.5.sp,
                fontFamily = JetBrainsMonoFamily,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun ArtifactSubDetailHeader(
    title: String,
    onBack: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .height(32.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onBack)
                .padding(start = 4.dp, end = 8.dp)
                .testTag("persona-artifact-back"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(
                imageVector = Lucide.ChevronLeft,
                contentDescription = null,
                tint = tokens.accent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "列表",
                color = tokens.accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        Text(
            text = title,
            color = tokens.ink,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun PinAndCloseControls(
    stageMode: StageMode,
    pinned: Boolean,
    buttonSize: Dp,
    onTogglePin: () -> Unit,
    onClose: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (stageMode == StageMode.INLINE) {
            Box(
                modifier = Modifier
                    .size(buttonSize)
                    .clip(CircleShape)
                    .background(if (pinned) tokens.accent.copy(alpha = 0.14f) else tokens.surface2)
                    .then(
                        if (pinned) {
                            Modifier.border(0.75.dp, tokens.accent.copy(alpha = 0.36f), CircleShape)
                        } else {
                            Modifier
                        },
                    )
                    .clickable(role = Role.Button, onClick = onTogglePin)
                    .semantics {
                        contentDescription = if (pinned) "取消固定右侧舞台" else "固定右侧舞台"
                    }
                    .testTag("stage-pin-button"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Lucide.Pin,
                    contentDescription = null,
                    tint = if (pinned) tokens.accent else tokens.ink2,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        StageCircleIconButton(
            icon = Lucide.X,
            contentDescription = "关闭右侧舞台",
            tint = tokens.ink2,
            size = buttonSize,
            onClick = onClose,
            modifier = Modifier.testTag("stage-close-button"),
        )
    }
}

@Composable
private fun StageCircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    size: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val tokens = LocalAmberTokens.current
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(tokens.surface2)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
    }
}

/**
 * Right-edge 2x28dp solid accent Amber Seam (unslop signature detail: no glow, no pulse).
 * Tap or swipe left to unfold the companion stage to [ChatStageState.unseenTarget].
 */
@Composable
private fun AmberSeamIndicator(
    onOpenFromSeam: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val density = LocalDensity.current
    val swipeThresholdPx = with(density) { 12.dp.toPx() }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val topOffset = (maxHeight * 0.40f - 44.dp).coerceAtLeast(96.dp)
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(y = topOffset)
                .width(24.dp)
                .height(88.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = onOpenFromSeam,
                )
                .pointerInput(onOpenFromSeam) {
                    var totalDx = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { totalDx = 0f },
                        onHorizontalDrag = { _, dragAmount -> totalDx += dragAmount },
                        onDragEnd = {
                            if (totalDx <= -swipeThresholdPx) {
                                onOpenFromSeam()
                            }
                        },
                    )
                }
                .semantics { contentDescription = "有新产物或任务更新，轻点或左滑展开右侧舞台" }
                .testTag("personal-agent-amber-seam"),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .height(28.dp)
                    .clip(RoundedCornerShape(topStart = 2.dp, bottomStart = 2.dp))
                    .background(tokens.accent),
            )
        }
    }
}

/**
 * Inline artifact detail view inside the right companion stage (with jump-to-message & image lightbox).
 */
@Composable
internal fun StageArtifactDetailContent(
    item: ShelfItem,
    onJumpToMessage: (ShelfItem) -> Unit,
    onOpenFullImage: (String) -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val context = LocalContext.current
    val kindLabel = when (item.kind) {
        ShelfItemKind.IMAGE -> stringResource(R.string.chat_shelf_kind_image)
        ShelfItemKind.VIDEO -> stringResource(R.string.chat_shelf_kind_video)
        ShelfItemKind.FILE -> stringResource(R.string.chat_shelf_kind_file)
        ShelfItemKind.MINI_APP -> stringResource(R.string.chat_shelf_kind_app)
        ShelfItemKind.HTML -> stringResource(R.string.chat_shelf_kind_html)
        ShelfItemKind.WEB -> stringResource(R.string.chat_shelf_kind_web)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (item.kind == ShelfItemKind.IMAGE && item.target.isNotBlank()) {
            val request = remember(item.target, context) {
                ImageRequest.Builder(context)
                    .data(item.target)
                    .crossfade(true)
                    .build()
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 360.dp)
                    .clickable { onOpenFullImage(item.target) },
                shape = RoundedCornerShape(14.dp),
                color = tokens.surface2,
                border = BorderStroke(0.75.dp, tokens.line),
                tonalElevation = 0.dp,
            ) {
                AsyncImage(
                    model = request,
                    contentDescription = item.label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = tokens.bg,
            border = BorderStroke(0.75.dp, tokens.line),
            tonalElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = kindLabel,
                    style = type.meta,
                    color = tokens.ink3,
                )
                Text(
                    text = item.label.ifBlank { kindLabel },
                    style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    color = tokens.ink,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (item.kind == ShelfItemKind.IMAGE && item.target.isNotBlank()) {
                Surface(
                    onClick = { onOpenFullImage(item.target) },
                    shape = RoundedCornerShape(10.dp),
                    color = tokens.surface2,
                    border = BorderStroke(0.75.dp, tokens.line),
                    tonalElevation = 0.dp,
                    modifier = Modifier.weight(1f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    ) {
                        Icon(
                            imageVector = Lucide.ExternalLink,
                            contentDescription = null,
                            tint = tokens.ink2,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "查看大图",
                            color = tokens.ink,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Surface(
                onClick = { onJumpToMessage(item) },
                shape = RoundedCornerShape(10.dp),
                color = tokens.accent.copy(alpha = 0.12f),
                border = BorderStroke(0.75.dp, tokens.accent.copy(alpha = 0.28f)),
                tonalElevation = 0.dp,
                modifier = Modifier.weight(1f),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "定位到对话",
                        color = tokens.accentLabel,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
