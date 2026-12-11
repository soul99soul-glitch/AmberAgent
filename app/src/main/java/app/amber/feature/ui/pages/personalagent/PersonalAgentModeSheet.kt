package app.amber.feature.ui.pages.personalagent

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.amber.feature.ui.components.ds.AmberGlassRole
import app.amber.feature.ui.components.ds.amberGlass
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.core.service.LocalAsyncTaskCoordinator
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.ProactiveFeedbackAction
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.todo.PersonalTodoItem
import app.amber.feature.todo.PersonalTodoStore
import app.amber.feature.ui.components.ai.SubAgentDockState
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Settings
import com.composables.icons.lucide.X
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import kotlin.math.roundToInt

internal val ModeSheetEnterEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
internal val ModeSheetExitEasing = CubicBezierEasing(0.32f, 0f, 0.67f, 0f)
internal const val ModeSheetEnterSlideDurationMs = 280
internal const val ModeSheetEnterFadeDurationMs = 180
internal const val ModeSheetExitSlideDurationMs = 220
internal const val ModeSheetExitFadeDurationMs = 200
internal const val ModeSheetSlideFraction = 0.35f
internal const val ModeSheetTabSlideDurationMs = 210
internal const val ModeSheetTabSlideWidthFraction = 0.26f
internal val ModeSheetTabMaxSlideDistance = 108.dp
internal val ModeSheetHeaderSlideDistance = 20.dp

internal fun resolveModeSheetRenderedTab(
    activeTab: PersonalAgentModeTab,
    previousRenderedTab: PersonalAgentModeTab,
): PersonalAgentModeTab = if (activeTab != PersonalAgentModeTab.CHAT) {
    activeTab
} else {
    previousRenderedTab
}

/**
 * Horizontal slide direction for switching between sheet tabs:
 * - `+1` for `TASKS -> CENTER` (incoming slides in from right, outgoing slides out left)
 * - `-1` for `CENTER -> TASKS` (incoming slides in from left, outgoing slides out right)
 * - `0` for identical tabs or transitions involving `CHAT` (fade only)
 */
internal fun modeSheetTabSlideDirection(
    from: PersonalAgentModeTab,
    to: PersonalAgentModeTab,
): Int = when {
    from == PersonalAgentModeTab.TASKS && to == PersonalAgentModeTab.CENTER -> 1
    from == PersonalAgentModeTab.CENTER && to == PersonalAgentModeTab.TASKS -> -1
    else -> 0
}

/**
 * Large floating Tasks / Center overlay panel anchored above the live chat root,
 * aligned with iOS `ChatViewComposer` inline Duet panels:
 * - Leaves the chat top chrome and timeline visible beneath a dismissible scrim
 * - Supports downward drag-to-dismiss on the handle/header, scrim tap, close button, and system Back
 * - Keeps the bottom `对话 / 任务 / 中心` switcher stationary at `y = 0` so open/dismiss never ghosts
 */
@Composable
internal fun PersonalAgentModeSheetOverlay(
    activeTab: PersonalAgentModeTab,
    onSelectTab: (PersonalAgentModeTab) -> Unit,
    bottomBar: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    mainConversationId: String = "",
    onOpenConversation: (String) -> Unit = {},
    onDelegateSuggestion: (PersonalTodoItem) -> Unit = {},
    onOpenProactiveSettings: () -> Unit = {},
    onContinueNoteInChat: (NotesWallEntry) -> Unit = {},
    panelBodyContent: (@Composable (PersonalAgentModeTab) -> Unit)? = null,
) {
    val visible = activeTab != PersonalAgentModeTab.CHAT
    val tokens = LocalAmberTokens.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 84.dp.toPx() }
    var renderedTab by remember { mutableStateOf(PersonalAgentModeTab.TASKS) }
    val resolvedRenderedTab = resolveModeSheetRenderedTab(activeTab, renderedTab)
    if (resolvedRenderedTab != renderedTab) {
        renderedTab = resolvedRenderedTab
    }
    var dockedBottomBarHeightPx by remember { mutableIntStateOf(0) }

    BackHandler(enabled = visible) {
        onSelectTab(PersonalAgentModeTab.CHAT)
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Scrim over the underlying conversation; tapping exposed chat area dismisses back to Chat.
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(durationMillis = ModeSheetEnterFadeDurationMs)),
            exit = fadeOut(tween(durationMillis = ModeSheetExitFadeDurationMs)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (tokens.isDark) 0.48f else 0.22f))
                    .testTag("personal-agent-mode-sheet-scrim")
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSelectTab(PersonalAgentModeTab.CHAT) },
                    ),
            )
        }

        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(
                animationSpec = tween(durationMillis = ModeSheetEnterSlideDurationMs, easing = ModeSheetEnterEasing),
                initialOffsetY = { (it * ModeSheetSlideFraction).roundToInt() },
            ) + fadeIn(tween(durationMillis = ModeSheetEnterFadeDurationMs)),
            exit = slideOutVertically(
                animationSpec = tween(durationMillis = ModeSheetExitSlideDurationMs, easing = ModeSheetExitEasing),
                targetOffsetY = { (it * ModeSheetSlideFraction).roundToInt() },
            ) + fadeOut(tween(durationMillis = ModeSheetExitFadeDurationMs)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            // Scoped inside AnimatedVisibility so dragOffsetY is preserved across the entire
            // exit animation (no upward snap-back on release) and starts cleanly at 0f on reopen.
            val dragOffsetY = remember { Animatable(0f) }
            // Single scalar driving both header titles and body pages in lockstep on the GPU:
            // 0f = TASKS, 1f = CENTER.
            val slideProgress = remember {
                Animatable(if (renderedTab == PersonalAgentModeTab.CENTER) 1f else 0f)
            }
            var hasOpenedSheet by remember { mutableStateOf(false) }
            // Mount only the initial active tab on the first frame so the 280ms open slide avoids
            // double composition/measurement; lazily pre-mount the sibling tab once the open slide
            // settles (or immediately on first tab switch) and keep both resident thereafter.
            var mountedTasks by remember { mutableStateOf(renderedTab == PersonalAgentModeTab.TASKS) }
            var mountedCenter by remember { mutableStateOf(renderedTab == PersonalAgentModeTab.CENTER) }
            if (renderedTab == PersonalAgentModeTab.TASKS && !mountedTasks) {
                mountedTasks = true
            } else if (renderedTab == PersonalAgentModeTab.CENTER && !mountedCenter) {
                mountedCenter = true
            }
            val isTasksVisible by remember {
                derivedStateOf { slideProgress.value < 0.999f }
            }
            val isCenterVisible by remember {
                derivedStateOf { slideProgress.value > 0.001f }
            }

            LaunchedEffect(visible) {
                if (visible && dragOffsetY.value > 0f) {
                    dragOffsetY.animateTo(0f, tween(durationMillis = 200, easing = ModeSheetEnterEasing))
                }
            }
            LaunchedEffect(visible) {
                if (visible && (!mountedTasks || !mountedCenter)) {
                    delay(ModeSheetEnterSlideDurationMs.toLong())
                    mountedTasks = true
                    mountedCenter = true
                }
            }
            LaunchedEffect(visible, renderedTab) {
                if (!visible) {
                    hasOpenedSheet = false
                    return@LaunchedEffect
                }
                val target = if (renderedTab == PersonalAgentModeTab.CENTER) 1f else 0f
                if (!hasOpenedSheet) {
                    hasOpenedSheet = true
                    slideProgress.snapTo(target)
                } else {
                    slideProgress.animateTo(
                        targetValue = target,
                        animationSpec = tween(
                            durationMillis = ModeSheetTabSlideDurationMs,
                            easing = ModeSheetEnterEasing,
                        ),
                    )
                }
            }

            BoxWithConstraints(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter,
            ) {
                val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                // Reserve top clearance so the underlying chat top chrome stays visible.
                val topClearance = statusTop + PersonalAgentTopChromeHeight + 12.dp
                val maxPanelHeight = minOf(
                    (maxHeight - topClearance).coerceAtLeast(320.dp),
                    maxHeight * 0.80f,
                )
                val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

                val dragState = rememberDraggableState { delta ->
                    scope.launch {
                        val next = (dragOffsetY.value + delta).coerceAtLeast(0f)
                        dragOffsetY.snapTo(next)
                    }
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(maxPanelHeight)
                        .graphicsLayer { translationY = dragOffsetY.value }
                        .amberGlass(sheetShape, AmberGlassRole.Panel, fill = tokens.bg)
                        .testTag("personal-agent-mode-sheet"),
                    shape = sheetShape,
                    color = Color.Transparent,
                    contentColor = tokens.ink,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // Draggable handle + header
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .draggable(
                                    state = dragState,
                                    orientation = Orientation.Vertical,
                                    onDragStopped = { velocity ->
                                        if (dragOffsetY.value > dismissThresholdPx || velocity > 900f) {
                                            onSelectTab(PersonalAgentModeTab.CHAT)
                                        } else {
                                            scope.launch {
                                                dragOffsetY.animateTo(
                                                    0f,
                                                    tween(durationMillis = 180, easing = ModeSheetEnterEasing),
                                                )
                                            }
                                        }
                                    },
                                )
                                .padding(top = 10.dp, bottom = 8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterHorizontally)
                                    .width(36.dp)
                                    .height(4.dp)
                                    .clip(CircleShape)
                                    .background(tokens.ink3.copy(alpha = 0.36f)),
                            )
                            Spacer(Modifier.height(10.dp))
                            ModeSheetHeaderRow(
                                activeTab = renderedTab,
                                slideProgressProvider = { slideProgress.value },
                                isTasksVisible = isTasksVisible,
                                isCenterVisible = isCenterVisible,
                                onOpenProactiveSettings = {
                                    onSelectTab(PersonalAgentModeTab.CHAT)
                                    onOpenProactiveSettings()
                                },
                                onClose = { onSelectTab(PersonalAgentModeTab.CHAT) },
                            )
                        }

                        HorizontalDivider(thickness = 0.5.dp, color = tokens.line)

                        // Keep mounted TASKS and CENTER pages resident while the sheet is visible and
                        // animate purely on GPU graphicsLayer transforms (zero teardown/remeasure).
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .clipToBounds(),
                        ) {
                            if (mountedTasks) {
                                ModeSheetTabLayer(
                                    isActive = renderedTab == PersonalAgentModeTab.TASKS,
                                    isVisibleInSemantics = isTasksVisible,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .zIndex(if (renderedTab == PersonalAgentModeTab.TASKS) 1f else 0f)
                                        .graphicsLayer {
                                            val p = slideProgress.value.coerceIn(0f, 1f)
                                            val bodyTravelPx = minOf(
                                                size.width * ModeSheetTabSlideWidthFraction,
                                                ModeSheetTabMaxSlideDistance.toPx(),
                                            )
                                            translationX = -p * bodyTravelPx
                                            alpha = (1f - p).coerceIn(0f, 1f)
                                        },
                                ) {
                                    if (panelBodyContent != null) {
                                        panelBodyContent(PersonalAgentModeTab.TASKS)
                                    } else {
                                        PersonalAgentTasksPanelBody(
                                            mainConversationId = mainConversationId,
                                            onOpenConversation = { convId ->
                                                onSelectTab(PersonalAgentModeTab.CHAT)
                                                onOpenConversation(convId)
                                            },
                                            onDelegateSuggestion = { item ->
                                                onSelectTab(PersonalAgentModeTab.CHAT)
                                                onDelegateSuggestion(item)
                                            },
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .testTag("personal-agent-tasks-panel"),
                                        )
                                    }
                                }
                            }

                            if (mountedCenter) {
                                ModeSheetTabLayer(
                                    isActive = renderedTab == PersonalAgentModeTab.CENTER,
                                    isVisibleInSemantics = isCenterVisible,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .zIndex(if (renderedTab == PersonalAgentModeTab.CENTER) 1f else 0f)
                                        .graphicsLayer {
                                            val p = slideProgress.value.coerceIn(0f, 1f)
                                            val bodyTravelPx = minOf(
                                                size.width * ModeSheetTabSlideWidthFraction,
                                                ModeSheetTabMaxSlideDistance.toPx(),
                                            )
                                            translationX = (1f - p) * bodyTravelPx
                                            alpha = p.coerceIn(0f, 1f)
                                        },
                                ) {
                                    if (panelBodyContent != null) {
                                        panelBodyContent(PersonalAgentModeTab.CENTER)
                                    } else {
                                        PersonalAgentNotesWallPanelBody(
                                            mainConversationId = mainConversationId,
                                            onContinueInChat = { entry ->
                                                onSelectTab(PersonalAgentModeTab.CHAT)
                                                onContinueNoteInChat(entry)
                                            },
                                            onOpenProactiveSettings = {
                                                onSelectTab(PersonalAgentModeTab.CHAT)
                                                onOpenProactiveSettings()
                                            },
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .testTag("personal-agent-center-panel"),
                                        )
                                    }
                                }
                            }
                        }

                        // Reserve exact clearance behind the stationary bottom dock so scrollable
                        // panel items stay above the bar while the sheet surface extends cleanly down.
                        if (dockedBottomBarHeightPx > 0) {
                            Spacer(Modifier.height(with(density) { dockedBottomBarHeightPx.toDp() }))
                        } else {
                            Spacer(
                                Modifier
                                    .navigationBarsPadding()
                                    .height(50.dp),
                            )
                        }
                    }
                }
            }
        }

        // Stationary bottom dock anchored at y = 0 (outside the sliding panel) so the
        // bottom switcher stays rock-solid with zero vertical shift or ghosting on dismiss.
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(durationMillis = 120)),
            exit = fadeOut(tween(durationMillis = 160)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { dockedBottomBarHeightPx = it.height }
                    .background(tokens.bg)
                    .testTag("personal-agent-mode-sheet-bottom-dock"),
            ) {
                HorizontalDivider(thickness = 0.5.dp, color = tokens.line)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 8.dp),
                ) {
                    bottomBar()
                }
            }
        }
    }
}

@Composable
private fun ModeSheetTabLayer(
    isActive: Boolean,
    isVisibleInSemantics: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val layerModifier = modifier
        .then(
            if (isVisibleInSemantics) {
                Modifier
            } else {
                Modifier.clearAndSetSemantics {}
            },
        )
        .then(
            if (isActive) {
                Modifier
            } else {
                Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            },
        )
    Box(modifier = layerModifier) {
        content()
    }
}

@Composable
private fun ModeSheetHeaderRow(
    activeTab: PersonalAgentModeTab,
    slideProgressProvider: () -> Float,
    isTasksVisible: Boolean,
    isCenterVisible: Boolean,
    onOpenProactiveSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val closeA11y = stringResource(R.string.personal_agent_panel_close_a11y)
    val notesSettingsA11y = stringResource(R.string.personal_agent_notes_settings_a11y)
    val settingsEnabled = activeTab == PersonalAgentModeTab.CENTER

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .clipToBounds()
                .testTag("personal-agent-mode-sheet-header-title-slot"),
            contentAlignment = Alignment.CenterStart,
        ) {
            ModeSheetHeaderTitleLayer(
                title = stringResource(R.string.personal_agent_tab_tasks),
                subtitle = stringResource(R.string.personal_agent_tasks_subtitle),
                isVisibleInSemantics = isTasksVisible,
                testTagName = "personal-agent-mode-sheet-header-TASKS",
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        val p = slideProgressProvider().coerceIn(0f, 1f)
                        val travelPx = ModeSheetHeaderSlideDistance.toPx()
                        translationX = -p * travelPx
                        alpha = (1f - p).coerceIn(0f, 1f)
                    },
            )
            ModeSheetHeaderTitleLayer(
                title = stringResource(R.string.personal_agent_tab_center),
                subtitle = stringResource(R.string.personal_agent_center_subtitle),
                isVisibleInSemantics = isCenterVisible,
                testTagName = "personal-agent-mode-sheet-header-CENTER",
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        val p = slideProgressProvider().coerceIn(0f, 1f)
                        val travelPx = ModeSheetHeaderSlideDistance.toPx()
                        translationX = (1f - p) * travelPx
                        alpha = p.coerceIn(0f, 1f)
                    },
            )
        }

        // Fixed-width 40.dp slot prevents the header title from ever shifting width during tab switches.
        Box(
            modifier = Modifier
                .size(40.dp)
                .graphicsLayer {
                    val p = slideProgressProvider().coerceIn(0f, 1f)
                    alpha = p
                    val scale = 0.9f + 0.1f * p
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .then(
                    if (settingsEnabled) {
                        Modifier
                            .testTag("personal-agent-notes-settings")
                            .clickable(
                                enabled = true,
                                role = Role.Button,
                                onClick = onOpenProactiveSettings,
                            )
                            .semantics { contentDescription = notesSettingsA11y }
                    } else {
                        Modifier.clearAndSetSemantics {}
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.Settings,
                contentDescription = null,
                tint = tokens.ink2,
                modifier = Modifier.size(17.dp),
            )
        }

        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .testTag("personal-agent-mode-sheet-close")
                .clickable(role = Role.Button, onClick = onClose)
                .semantics { contentDescription = closeA11y },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.X,
                contentDescription = null,
                tint = tokens.ink3,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun ModeSheetHeaderTitleLayer(
    title: String,
    subtitle: String,
    isVisibleInSemantics: Boolean,
    testTagName: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    Column(
        modifier = modifier.then(
            if (isVisibleInSemantics) {
                Modifier.testTag(testTagName)
            } else {
                Modifier.clearAndSetSemantics {}
            },
        ),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = title,
            style = type.screenTitle.copy(fontSize = 18.sp, lineHeight = 24.sp),
            color = tokens.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = type.meta.copy(fontSize = 12.sp, lineHeight = 16.sp),
            color = tokens.ink3,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun PersonalAgentTasksPanelBody(
    mainConversationId: String,
    onOpenConversation: (String) -> Unit,
    onDelegateSuggestion: (PersonalTodoItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val todoStore: PersonalTodoStore = koinInject()
    val specialistBotStore: SpecialistBotStore = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val localAsyncTaskCoordinator: LocalAsyncTaskCoordinator = koinInject()
    val subAgentDockState: SubAgentDockState = koinInject()
    val macSlot = remember(macGatewayRepository) { macGatewayRepository.slot(GatewayEndpointRole.MAC) }

    val todoState by todoStore.state.collectAsStateWithLifecycle()
    val specialistBots by specialistBotStore.bots.collectAsStateWithLifecycle()
    val cloudDialogue by macGatewayRepository.cloudDialogueState.collectAsStateWithLifecycle()
    val macDialogue by macSlot.cloudDialogueState.collectAsStateWithLifecycle()
    val localAsync by localAsyncTaskCoordinator.uiState.collectAsStateWithLifecycle()
    val subAgentUi by subAgentDockState.uiState.collectAsStateWithLifecycle()

    val visibleSubAgents = remember(subAgentUi) {
        if (subAgentUi.enabled) subAgentUi.tasks else emptyList()
    }
    val projection = remember(
        todoState,
        cloudDialogue.tasks,
        macDialogue.tasks,
        localAsync.tasks,
        visibleSubAgents,
        mainConversationId,
        specialistBots,
    ) {
        buildTaskInboxProjection(
            todoState = todoState,
            cloudTasks = cloudDialogue.tasks,
            macTasks = macDialogue.tasks,
            localTasks = localAsync.tasks,
            subAgentTasks = visibleSubAgents,
            mainConversationId = mainConversationId,
            specialistBots = specialistBots,
        )
    }

    PersonalTasksInboxContent(
        projection = projection,
        onToggleComplete = { entry ->
            if (entry.isExternal) {
                todoStore.toggleExternalCompleted(entry.rawId)
            } else {
                todoStore.toggleCompleted(entry.rawId)
            }
        },
        onTogglePin = { entry ->
            if (entry.isExternal) {
                todoStore.toggleExternalPinned(entry.rawId)
            } else {
                todoStore.togglePinned(entry.rawId)
            }
        },
        onDelete = { entry ->
            if (entry.isExternal) {
                todoStore.dismissExternal(entry.rawId)
            } else {
                todoStore.delete(entry.rawId)
            }
        },
        onOpenConversation = onOpenConversation,
        onDelegateSuggestion = onDelegateSuggestion,
        onClearCompleted = {
            todoStore.clearCompleted(projection.completedExternalIdsInView)
        },
        modifier = modifier,
    )
}

@Composable
internal fun PersonalAgentNotesWallPanelBody(
    mainConversationId: String,
    onContinueInChat: (NotesWallEntry) -> Unit,
    onOpenProactiveSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val notesStore: AgentNotesStore = koinInject()
    val specialistBotStore: SpecialistBotStore = koinInject()
    val agentSoulStore: AgentSoulStore = koinInject()
    val avatarStore: AgentPersonaAvatarStore = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val proactiveRepository: CloudProactiveRepository = koinInject()
    val scope = rememberCoroutineScope()

    val notesState by notesStore.state.collectAsStateWithLifecycle()
    val specialistBots by specialistBotStore.bots.collectAsStateWithLifecycle()
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    val personaAvatar by avatarStore.avatar.collectAsStateWithLifecycle()
    val gatewayState by macGatewayRepository.state.collectAsStateWithLifecycle()

    val activeConnection = gatewayState.connection
    val cloudCardsFlow = remember(activeConnection?.gatewayId, activeConnection?.deviceId, proactiveRepository) {
        if (activeConnection != null) {
            proactiveRepository.cards(activeConnection.gatewayId, activeConnection.deviceId)
        } else {
            flowOf(emptyList())
        }
    }
    val cloudCards by cloudCardsFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    val nowMs = rememberMinuteAlignedNowMs()
    val projection = remember(
        notesState,
        cloudCards,
        mainConversationId,
        soulState.displayName,
        specialistBots,
        nowMs,
    ) {
        buildNotesWallProjection(
            notesState = notesState,
            cloudCards = cloudCards,
            mainConversationId = mainConversationId,
            mainPersonaName = soulState.displayName,
            specialistBots = specialistBots,
            nowMs = nowMs,
        )
    }

    PersonalNotesWallContent(
        projection = projection,
        personaAvatar = personaAvatar,
        nowMs = nowMs,
        onMarkRead = { entry ->
            if (entry.isCloudCard) {
                notesStore.markCloudCardRead(entry.rawId)
            } else {
                notesStore.markRead(entry.rawId)
            }
        },
        onTogglePin = { entry ->
            if (entry.isCloudCard) {
                notesStore.toggleCloudCardPinned(entry.rawId)
            } else {
                notesStore.togglePinned(entry.rawId)
            }
        },
        onArchive = { entry ->
            if (entry.isCloudCard) {
                notesStore.archiveCloudCard(entry.rawId)
                entry.cloudCard?.let { card ->
                    scope.launch {
                        runCatching {
                            proactiveRepository.sendFeedback(card, ProactiveFeedbackAction.DISMISS)
                        }
                    }
                }
            } else {
                notesStore.archive(entry.rawId)
            }
        },
        onContinueInChat = onContinueInChat,
        onOpenProactiveSettings = onOpenProactiveSettings,
        modifier = modifier,
    )
}
