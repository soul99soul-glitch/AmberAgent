package app.amber.feature.ui.pages.personalagent

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
internal const val ModeSheetTabEnterSlideDurationMs = 250
internal const val ModeSheetTabEnterFadeDurationMs = 180
internal const val ModeSheetTabExitSlideDurationMs = 210
internal const val ModeSheetTabExitFadeDurationMs = 160
internal const val ModeSheetTabSlideFraction = 0.40f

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
            LaunchedEffect(visible) {
                if (visible && dragOffsetY.value > 0f) {
                    dragOffsetY.animateTo(0f, tween(durationMillis = 200, easing = ModeSheetEnterEasing))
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
                        .offset { IntOffset(0, dragOffsetY.value.roundToInt()) }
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
                                onOpenProactiveSettings = {
                                    onSelectTab(PersonalAgentModeTab.CHAT)
                                    onOpenProactiveSettings()
                                },
                                onClose = { onSelectTab(PersonalAgentModeTab.CHAT) },
                            )
                        }

                        HorizontalDivider(thickness = 0.5.dp, color = tokens.line)

                        // Panel content switched smoothly without nesting a second Scaffold or route;
                        // targetState tracks latched renderedTab so dismissing never flashes blank.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .clipToBounds(),
                        ) {
                            AnimatedContent(
                                targetState = renderedTab,
                                modifier = Modifier.fillMaxSize(),
                                transitionSpec = {
                                    val direction = modeSheetTabSlideDirection(initialState, targetState)
                                    val transform = if (direction != 0) {
                                        (
                                            slideInHorizontally(
                                                animationSpec = tween(
                                                    durationMillis = ModeSheetTabEnterSlideDurationMs,
                                                    easing = ModeSheetEnterEasing,
                                                ),
                                                initialOffsetX = { (it * ModeSheetTabSlideFraction * direction).roundToInt() },
                                            ) + fadeIn(tween(durationMillis = ModeSheetTabEnterFadeDurationMs))
                                            ) togetherWith (
                                            slideOutHorizontally(
                                                animationSpec = tween(
                                                    durationMillis = ModeSheetTabExitSlideDurationMs,
                                                    easing = ModeSheetExitEasing,
                                                ),
                                                targetOffsetX = { (-it * ModeSheetTabSlideFraction * direction).roundToInt() },
                                            ) + fadeOut(tween(durationMillis = ModeSheetTabExitFadeDurationMs))
                                            )
                                    } else {
                                        fadeIn(tween(durationMillis = ModeSheetTabEnterFadeDurationMs)) togetherWith
                                            fadeOut(tween(durationMillis = ModeSheetTabExitFadeDurationMs))
                                    }
                                    transform.using(SizeTransform(clip = true))
                                },
                                label = "personalAgentModeSheetBody",
                            ) { tab ->
                                if (panelBodyContent != null) {
                                    panelBodyContent(tab)
                                } else {
                                    when (tab) {
                                        PersonalAgentModeTab.TASKS -> {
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
                                        PersonalAgentModeTab.CENTER -> {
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
                                        PersonalAgentModeTab.CHAT -> Unit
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
private fun ModeSheetHeaderRow(
    activeTab: PersonalAgentModeTab,
    onOpenProactiveSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val headerSlideOffsetPx = with(LocalDensity.current) { 12.dp.roundToPx() }
    val closeA11y = stringResource(R.string.personal_agent_panel_close_a11y)
    val notesSettingsA11y = stringResource(R.string.personal_agent_notes_settings_a11y)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AnimatedContent(
            targetState = activeTab,
            modifier = Modifier
                .weight(1f)
                .clipToBounds(),
            transitionSpec = {
                val direction = modeSheetTabSlideDirection(initialState, targetState)
                val transform = if (direction != 0) {
                    (
                        slideInHorizontally(
                            animationSpec = tween(durationMillis = 200, easing = ModeSheetEnterEasing),
                            initialOffsetX = { headerSlideOffsetPx * direction },
                        ) + fadeIn(tween(durationMillis = 160))
                        ) togetherWith (
                        slideOutHorizontally(
                            animationSpec = tween(durationMillis = 160, easing = ModeSheetExitEasing),
                            targetOffsetX = { -headerSlideOffsetPx * direction },
                        ) + fadeOut(tween(durationMillis = 120))
                        )
                } else {
                    fadeIn(tween(durationMillis = 140)) togetherWith fadeOut(tween(durationMillis = 120))
                }
                transform.using(SizeTransform(clip = false))
            },
            label = "personalAgentModeSheetHeaderTitle",
        ) { tab ->
            val titleRes = if (tab == PersonalAgentModeTab.CENTER) {
                R.string.personal_agent_tab_center
            } else {
                R.string.personal_agent_tab_tasks
            }
            val subtitleRes = if (tab == PersonalAgentModeTab.CENTER) {
                R.string.personal_agent_center_subtitle
            } else {
                R.string.personal_agent_tasks_subtitle
            }
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(titleRes),
                    style = type.screenTitle.copy(fontSize = 18.sp, lineHeight = 24.sp),
                    color = tokens.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(subtitleRes),
                    style = type.meta.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = tokens.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        AnimatedVisibility(
            visible = activeTab == PersonalAgentModeTab.CENTER,
            enter = fadeIn(tween(durationMillis = 180)) + scaleIn(
                initialScale = 0.88f,
                animationSpec = tween(durationMillis = 180, easing = ModeSheetEnterEasing),
            ),
            exit = fadeOut(tween(durationMillis = 130)) + scaleOut(
                targetScale = 0.88f,
                animationSpec = tween(durationMillis = 130, easing = ModeSheetExitEasing),
            ),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .testTag("personal-agent-notes-settings")
                    .clickable(role = Role.Button, onClick = onOpenProactiveSettings)
                    .semantics { contentDescription = notesSettingsA11y },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Lucide.Settings,
                    contentDescription = null,
                    tint = tokens.ink2,
                    modifier = Modifier.size(17.dp),
                )
            }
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
private fun PersonalAgentTasksPanelBody(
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
private fun PersonalAgentNotesWallPanelBody(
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

    val projection = remember(
        notesState,
        cloudCards,
        mainConversationId,
        soulState.displayName,
        specialistBots,
    ) {
        buildNotesWallProjection(
            notesState = notesState,
            cloudCards = cloudCards,
            mainConversationId = mainConversationId,
            mainPersonaName = soulState.displayName,
            specialistBots = specialistBots,
        )
    }

    PersonalNotesWallContent(
        projection = projection,
        personaAvatar = personaAvatar,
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
