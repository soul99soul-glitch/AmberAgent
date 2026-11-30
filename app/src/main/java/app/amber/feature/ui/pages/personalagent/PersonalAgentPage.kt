package app.amber.feature.ui.pages.personalagent

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Transition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.agent.Screen
import app.amber.core.service.ChatService
import app.amber.core.service.LocalAsyncTaskCoordinator
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.ProactiveDeepLinkInbox
import app.amber.feature.macgateway.ProactiveForegroundStageTracker
import app.amber.feature.ui.components.ai.SubAgentDockState
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.pages.chat.ChatPage
import app.amber.feature.ui.pages.chat.PersonalAgentStage
import app.amber.feature.ui.pages.phoneuse.VirtualDisplayMiniWindowOverlay
import app.amber.feature.ui.pages.proactive.LocalProactiveCardDetailOpener
import app.amber.feature.ui.pages.proactive.ProactiveDetailSheet
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Default Personal Agent home stage aligned with iOS & HarmonyOS Amber Duet.
 *
 * Reuses [ChatPage] in [PersonalAgentStage], resolves the stable main conversation ID via
 * [PersonalAgentMainSessionStore], and seamlessly switches between the main persona and
 * optional on-device [SpecialistBot] conversations.
 */
@Composable
fun PersonalAgentPage(
    chat: Screen.Chat? = null,
    enterTransition: Transition<EnterExitState>? = null,
) {
    val navController = LocalNavController.current
    val mainSessionStore: PersonalAgentMainSessionStore = koinInject()
    val specialistBotStore: SpecialistBotStore = koinInject()
    val chatService: ChatService = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val proactiveRepository: CloudProactiveRepository = koinInject()
    val proactiveDeepLinkInbox: ProactiveDeepLinkInbox = koinInject()
    val localAsyncTaskCoordinator: LocalAsyncTaskCoordinator = koinInject()
    val subAgentDockState: SubAgentDockState = koinInject()
    val macSlot = macGatewayRepository.slot(GatewayEndpointRole.MAC)
    val gatewayState by macGatewayRepository.state.collectAsStateWithLifecycle()
    val macState by macSlot.state.collectAsStateWithLifecycle()
    val dialogueRole by macGatewayRepository.selectedDialogueRole.collectAsStateWithLifecycle()
    val pendingDetail by proactiveDeepLinkInbox.pending.collectAsStateWithLifecycle()
    val specialistBots by specialistBotStore.bots.collectAsStateWithLifecycle()
    val activeConversationIds by chatService.activeConversationIds.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    if (!gatewayState.loaded || !macState.loaded) {
        Box(modifier = Modifier.fillMaxSize().amberCanvas())
        return
    }

    val activeConnection = gatewayState.connection
    val remoteConnection = when (dialogueRole) {
        GatewayEndpointRole.CLOUD -> activeConnection
        GatewayEndpointRole.MAC -> macState.connection
        null -> null
    }
    val mainId = remember(mainSessionStore) {
        mainSessionStore.localMainConversationId()
    }
    val mainUuid = remember(mainId) { Uuid.parse(mainId) }
    var stageConversationId by rememberSaveable(chat?.id) {
        mutableStateOf(chat?.id ?: mainId)
    }
    LaunchedEffect(chat?.id) {
        if (chat?.id != null) {
            stageConversationId = chat.id
        }
    }

    val activeSpecialistBot = remember(specialistBots, stageConversationId) {
        specialistBots.firstOrNull { it.conversationId == stageConversationId }
    }
    val resolvedId = stageConversationId
    val resolvedUuid = remember(resolvedId) { Uuid.parse(resolvedId) }
    val effectiveDialogueRole = if (activeSpecialistBot != null) null else dialogueRole

    // Track currently viewed conversation so background specialist bot replies increment unread
    // only when the user is not looking at that bot, and clear unread immediately on entry.
    LaunchedEffect(resolvedId) {
        specialistBotStore.markReadByConversationId(resolvedId)
    }
    LifecycleResumeEffect(resolvedId) {
        specialistBotStore.setActiveViewedConversation(resolvedId)
        onPauseOrDispose {
            specialistBotStore.clearActiveViewedConversation(resolvedId)
        }
    }

    val botSlots = remember(mainId, specialistBots) {
        listOf(mainId) + specialistBots.map { it.conversationId }
    }
    val activeBotSlotIndex = remember(botSlots, resolvedId) {
        botSlots.indexOf(resolvedId).coerceAtLeast(0)
    }
    val hasUnreadOtherBots = remember(specialistBots, resolvedId) {
        specialistBots.any { it.conversationId != resolvedId && it.unreadCount > 0 }
    }

    var botEditorOpen by remember { mutableStateOf(false) }
    var editingBot by remember { mutableStateOf<SpecialistBot?>(null) }

    val files = remember(chat?.files) { chat?.files.orEmpty().map { it.toUri() } }
    val nodeId = remember(chat?.nodeId) { chat?.nodeId?.let(Uuid::parse) }
    if (resolvedId == mainId && effectiveDialogueRole == GatewayEndpointRole.CLOUD && activeConnection != null) {
        LifecycleResumeEffect(activeConnection) {
            val owner = Any()
            ProactiveForegroundStageTracker.enter(owner, activeConnection)
            onPauseOrDispose { ProactiveForegroundStageTracker.leave(owner) }
        }
    }

    val proactiveBadgeCountFlow = remember(activeConnection?.gatewayId, activeConnection?.deviceId, proactiveRepository) {
        if (activeConnection != null) {
            proactiveRepository
                .cards(activeConnection.gatewayId, activeConnection.deviceId)
                .map { cards -> cards.count { it.feedbackState == null } }
                .distinctUntilChanged()
        } else {
            flowOf(0)
        }
    }
    val proactiveBadgeCount by proactiveBadgeCountFlow.collectAsStateWithLifecycle(initialValue = 0)

    val activeTaskCountFlow = remember(macGatewayRepository, localAsyncTaskCoordinator, subAgentDockState) {
        combine(
            macGatewayRepository.cloudDialogueState
                .map { state -> state.tasks.count { it.active } }
                .distinctUntilChanged(),
            macSlot.cloudDialogueState
                .map { state -> state.tasks.count { it.active } }
                .distinctUntilChanged(),
            localAsyncTaskCoordinator.uiState
                .map { state -> state.tasks.count { it.active } }
                .distinctUntilChanged(),
            subAgentDockState.uiState
                .map { state -> if (state.enabled) state.tasks.count { it.status.keepsDockVisible } else 0 }
                .distinctUntilChanged(),
        ) { cloudActiveCount, macActiveCount, localActiveCount, subAgentCount ->
            cloudActiveCount + macActiveCount + localActiveCount + subAgentCount
        }.distinctUntilChanged()
    }
    val activeTaskCount by activeTaskCountFlow.collectAsStateWithLifecycle(initialValue = 0)

    var activeTab by rememberSaveable { mutableStateOf(PersonalAgentModeTab.CHAT) }
    val selectHost: (GatewayEndpointRole?) -> Unit = { role ->
        activeTab = PersonalAgentModeTab.CHAT
        if (role != null && activeSpecialistBot != null) {
            stageConversationId = mainId
        }
        val target = role ?: dialogueRole
        if (target != null) {
            val slot = macGatewayRepository.slot(target)
            val generation = if (target == GatewayEndpointRole.CLOUD) gatewayState.generation else macState.generation
            scope.launch {
                slot.setCloudDialogueEnabled(role != null, generation)
            }
        }
    }
    val openGatewayPairing: () -> Unit = {
        activeTab = PersonalAgentModeTab.CHAT
        navController.navigate(Screen.SettingExperimentalMacGateway) {
            launchSingleTop = true
        }
    }
    val renderBottomBar: @Composable () -> Unit = {
        PersonalAgentBottomBar(
            selectedTab = activeTab,
            activeTaskCount = activeTaskCount,
            selectedRole = effectiveDialogueRole,
            cloud = gatewayState,
            mac = macState,
            onSelectChat = { activeTab = PersonalAgentModeTab.CHAT },
            onOpenTasks = { activeTab = nextModeTabOnTap(activeTab, PersonalAgentModeTab.TASKS) },
            onOpenCenter = { activeTab = nextModeTabOnTap(activeTab, PersonalAgentModeTab.CENTER) },
            onScrubTab = { target -> activeTab = target },
            onSelectHost = selectHost,
            onOpenGatewayPairing = openGatewayPairing,
        )
    }

    CompositionLocalProvider(
        LocalProactiveCardDetailOpener provides { signalId ->
            proactiveDeepLinkInbox.submit(signalId, activeConnection?.gatewayId, activeConnection?.deviceId, resolvedId)
        },
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            key(resolvedId) {
                ChatPage(
                    id = resolvedUuid,
                    text = if (resolvedId == chat?.id) chat.text else null,
                    files = if (resolvedId == chat?.id) files else emptyList(),
                    nodeId = if (resolvedId == chat?.id) nodeId else null,
                    messageId = if (resolvedId == chat?.id) chat.messageId else null,
                    toolCallId = if (resolvedId == chat?.id) chat.toolCallId else null,
                    enterTransition = enterTransition,
                    stage = PersonalAgentStage(
                        dialogueRole = effectiveDialogueRole,
                        dialogueGeneration = when (effectiveDialogueRole) {
                            GatewayEndpointRole.CLOUD -> gatewayState.generation
                            GatewayEndpointRole.MAC -> macState.generation
                            null -> null
                        },
                        isModeOverlayOpen = activeTab != PersonalAgentModeTab.CHAT,
                        activeBotDisplayName = activeSpecialistBot?.let { "${it.avatarEmoji} ${it.name}" },
                        topChrome = { headerState ->
                            val resolvedTopicLabel = if (activeSpecialistBot != null) {
                                activeSpecialistBot.name
                            } else {
                                headerState.title.ifBlank { headerState.soulDisplayName.ifBlank { "Amber" } }
                            }
                            PersonalAgentTopChrome(
                                topicLabel = resolvedTopicLabel,
                                generating = headerState.generating,
                                shelfOpen = headerState.shelfOpen,
                                shelfItemCount = headerState.shelfItemCount,
                                onOpenWorkspace = headerState.onOpenWorkspace,
                                onOpenAgentSoul = {
                                    if (activeSpecialistBot != null) {
                                        editingBot = activeSpecialistBot
                                        botEditorOpen = true
                                    } else {
                                        headerState.onOpenAgentSoul()
                                    }
                                },
                                onTopicClick = headerState.onTopicClick,
                                onStop = headerState.onStop,
                                onToggleShelf = headerState.onToggleShelf,
                                hasUnreadOtherBots = hasUnreadOtherBots,
                                activeSpecialistBot = activeSpecialistBot,
                                botSlotCount = botSlots.size,
                                activeBotSlotIndex = activeBotSlotIndex,
                                onSwipeBot = if (botSlots.size > 1) {
                                    { delta ->
                                        val nextIndex = (activeBotSlotIndex + delta + botSlots.size) % botSlots.size
                                        stageConversationId = botSlots[nextIndex]
                                    }
                                } else {
                                    null
                                },
                            )
                        },
                        bottomChrome = renderBottomBar,
                        workspaceSheet = { visible, hasMessages, soulDisplayName, onDismiss, onToggleShelf, onOpenAgentSoul ->
                            if (visible) {
                                PersonalAgentWorkspaceSheet(
                                    currentConversationId = resolvedUuid,
                                    mainConversationId = mainUuid,
                                    soulDisplayName = soulDisplayName,
                                    pairedGatewayName = remoteConnection?.name ?: activeConnection?.name ?: macState.connection?.name,
                                    hasMessages = hasMessages,
                                    proactiveBadgeCount = proactiveBadgeCount,
                                    specialistBots = specialistBots,
                                    runningConversationIds = activeConversationIds,
                                    onDismiss = onDismiss,
                                    onOpenSearch = {
                                        navController.navigate(Screen.MessageSearch) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenSettings = {
                                        navController.navigate(Screen.Setting) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenAgentSoul = onOpenAgentSoul,
                                    onSelectMainConversation = {
                                        stageConversationId = mainId
                                    },
                                    onSelectSpecialistBot = { bot ->
                                        stageConversationId = bot.conversationId
                                    },
                                    onCreateSpecialistBot = {
                                        editingBot = null
                                        botEditorOpen = true
                                    },
                                    onOpenPhoneAutomation = {
                                        navController.navigate(Screen.SettingPhoneUseDisplay) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenTasks = {
                                        activeTab = PersonalAgentModeTab.TASKS
                                    },
                                    onOpenProactiveCenter = {
                                        activeTab = PersonalAgentModeTab.CENTER
                                    },
                                    onOpenPairedGateway = openGatewayPairing,
                                    onToggleShelf = onToggleShelf,
                                )
                            }
                        },
                    ),
                )
            }

            PersonalAgentModeSheetOverlay(
                activeTab = activeTab,
                onSelectTab = { activeTab = it },
                onOpenTaskSettings = {
                    navController.navigate(Screen.SettingAgentRuntimeTasks) {
                        launchSingleTop = true
                    }
                },
                bottomBar = renderBottomBar,
            )

            val currentSettings = LocalSettings.current
            VirtualDisplayMiniWindowOverlay(
                onOpenLive = { runId ->
                    navController.navigate(Screen.PhoneUseLive(runId)) {
                        launchSingleTop = true
                    }
                },
                windowMode = currentSettings.agentRuntime.virtualDisplayWindowMode,
                dockToPreviewOnMinimize = true,
            )
        }

        if (botEditorOpen) {
            SpecialistBotEditorSheet(
                bot = editingBot,
                specialistBotStore = specialistBotStore,
                onDismiss = {
                    botEditorOpen = false
                    editingBot = null
                },
                onSaved = { saved ->
                    val wasCreate = editingBot == null
                    botEditorOpen = false
                    editingBot = null
                    if (wasCreate) {
                        stageConversationId = saved.conversationId
                    }
                },
                onDeleted = { deleted ->
                    botEditorOpen = false
                    editingBot = null
                    if (stageConversationId == deleted.conversationId) {
                        stageConversationId = mainId
                    }
                },
            )
        }

        pendingDetail?.let { request ->
            if (request.matches(activeConnection)) {
                key(activeConnection?.gatewayId, activeConnection?.deviceId, request) {
                    ProactiveDetailSheet(
                        request = request.copy(gatewayId = activeConnection?.gatewayId, deviceId = activeConnection?.deviceId),
                        conversationId = resolvedId.takeIf { it == mainId },
                        repository = proactiveRepository,
                        onDismiss = { proactiveDeepLinkInbox.consume(request) },
                    )
                }
            } else {
                LaunchedEffect(request) { proactiveDeepLinkInbox.consume(request) }
            }
        }
    }
}
