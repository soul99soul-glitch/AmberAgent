package app.amber.feature.ui.pages.personalagent

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Transition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.service.ChatService
import app.amber.core.service.LocalAsyncTaskCoordinator
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.visibleBots
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.todo.PersonalTodoItem
import app.amber.feature.todo.PersonalTodoStore
import app.amber.feature.macgateway.CenterEntry
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.center
import app.amber.feature.macgateway.collabRealm
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.ProactiveDeepLinkInbox
import app.amber.feature.macgateway.ProactiveFeedbackAction
import app.amber.feature.macgateway.ProactiveForegroundStageTracker
import app.amber.feature.modelcouncil.CouncilRoomOpResult
import app.amber.feature.ui.adaptive.ChatStageController
import app.amber.feature.ui.adaptive.ChatStageState
import app.amber.feature.ui.adaptive.FoldableViewportTracker
import app.amber.feature.ui.adaptive.PersonaStageTab
import app.amber.feature.ui.adaptive.StageContentKind
import app.amber.feature.ui.adaptive.StageMode
import app.amber.feature.ui.adaptive.WIDE_STAGE_PINNED_PREF_KEY
import app.amber.feature.ui.adaptive.isInlineSplitPaneLayout
import app.amber.feature.ui.adaptive.rememberWindowShellLayout
import app.amber.feature.ui.adaptive.shouldShowBottomModeTabs
import app.amber.feature.ui.pages.chat.shouldDockVirtualDisplayInWideStage
import app.amber.feature.ui.components.ai.SubAgentDockState
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.hooks.readStringPreference
import app.amber.feature.ui.hooks.writeStringPreference
import app.amber.feature.ui.pages.chat.ChatPage
import app.amber.feature.ui.pages.chat.PersonalAgentStage
import app.amber.feature.ui.pages.chat.PersonalAgentTopBarState
import app.amber.feature.ui.pages.chat.stageDialogueRole
import app.amber.feature.ui.pages.phoneuse.MiniWindowVoiceCallExtraBottomSafePadding
import app.amber.feature.ui.pages.phoneuse.VirtualDisplayMiniWindowOverlay
import app.amber.feature.ui.pages.proactive.LocalProactiveCardDetailOpener
import app.amber.feature.ui.pages.proactive.ProactiveDetailSheet
import app.amber.feature.ui.pages.sessionhome.HomeCouncilRoomCreator
import app.amber.feature.ui.theme.ThemePackageApplyResult
import app.amber.feature.ui.theme.ThemePackageManager
import app.amber.feature.voice.VoiceCallSessionManager
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import org.koin.compose.getKoin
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
    val koin = getKoin()
    val mainSessionStore: PersonalAgentMainSessionStore = koinInject()
    val specialistBotStore: SpecialistBotStore = koinInject()
    val personalTodoStore: PersonalTodoStore = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val proactiveRepository: CloudProactiveRepository = koinInject()
    val proactiveDeepLinkInbox: ProactiveDeepLinkInbox = koinInject()
    val localAsyncTaskCoordinator: LocalAsyncTaskCoordinator = koinInject()
    val subAgentDockState: SubAgentDockState = koinInject()
    val voiceCallManager: VoiceCallSessionManager = koinInject()
    val macSlot = remember(macGatewayRepository) { macGatewayRepository.slot(GatewayEndpointRole.MAC) }
    val gatewayState by macGatewayRepository.state.collectAsStateWithLifecycle()
    val macState by macSlot.state.collectAsStateWithLifecycle()
    val dialogueRole by macGatewayRepository.selectedDialogueRole.collectAsStateWithLifecycle()
    val pendingDetail by proactiveDeepLinkInbox.pending.collectAsStateWithLifecycle()
    val allBots by specialistBotStore.bots.collectAsStateWithLifecycle()
    val specialistBots = remember(allBots) { allBots.visibleBots() }
    val voiceCallActive by remember(voiceCallManager) {
        voiceCallManager.uiState.map { it.phase.isActive }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = voiceCallManager.uiState.value.phase.isActive)
    val scope = rememberCoroutineScope()

    val gatewayReady = gatewayState.loaded && macState.loaded
    val readyDialogueRole = when (dialogueRole) {
        GatewayEndpointRole.CLOUD -> if (gatewayState.loaded) GatewayEndpointRole.CLOUD else null
        GatewayEndpointRole.MAC -> if (macState.loaded) GatewayEndpointRole.MAC else null
        null -> null
    }
    val activeConnection = if (gatewayState.loaded) gatewayState.connection else null
    val remoteConnection = when (readyDialogueRole) {
        GatewayEndpointRole.CLOUD -> activeConnection
        GatewayEndpointRole.MAC -> if (macState.loaded) macState.connection else null
        null -> null
    }
    val mainId = remember(mainSessionStore) {
        mainSessionStore.localMainConversationId()
    }
    val mainUuid = remember(mainId) { Uuid.parse(mainId) }
    var stageConversationId by rememberSaveable(chat?.id) {
        mutableStateOf(chat?.id ?: mainId)
    }
    val activeSpecialistBot = remember(allBots, stageConversationId) {
        allBots.firstOrNull { it.conversationId == stageConversationId }
    }
    val resolvedId = stageConversationId
    val resolvedUuid = remember(resolvedId) { Uuid.parse(resolvedId) }
    val effectiveDialogueRole = stageDialogueRole(readyDialogueRole, activeSpecialistBot, resolvedId, mainId)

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

    // Share the same filtered, deduplicated wall across the drawer, wide stage and phone sheet.
    val notesStore: AgentNotesStore = koinInject()
    val soulStore: AgentSoulStore = koinInject()
    val notesState = notesStore.state.collectAsStateWithLifecycle().value
    val personaName = soulStore.state.collectAsStateWithLifecycle().value.displayName
    val lifecycleOwner = LocalLifecycleOwner.current
    val notesProjection = key(activeConnection?.gatewayId, activeConnection?.deviceId) {
        val cardsFlow = remember(proactiveRepository) {
            if (activeConnection != null) proactiveRepository.cards(activeConnection.gatewayId, activeConnection.deviceId)
            else flowOf(emptyList())
        }
        val cards = cardsFlow.collectAsStateWithLifecycle(initialValue = null).value
        val silentNotes = macGatewayRepository.storylines.feed.collectAsStateWithLifecycle().value
            ?.takeIf { activeConnection != null }?.silentNotes.orEmpty()
        val bots = allBots
        // Keep minute-aligned card expiry inside produceState so PersonalAgentPage does NOT
        // recompose every 60s when nothing expired (and runs zero timer loop when cards is empty).
        produceState<NotesWallProjection?>(null, notesState, cards, silentNotes, mainId, personaName, bots, lifecycleOwner) {
            if (cards == null) return@produceState
            val initial = withContext(Dispatchers.Default) {
                buildNotesWallProjection(notesState, cards, mainId, personaName, bots, alignToMinuteMs(System.currentTimeMillis()), silentNotes)
            }
            if (value != initial) value = initial
            if (cards.isEmpty()) return@produceState
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val now = System.currentTimeMillis()
                    val nextMinuteDelayMs = (60_000L - (now % 60_000L)).coerceAtLeast(1_000L)
                    delay(nextMinuteDelayMs)
                    val refreshed = withContext(Dispatchers.Default) {
                        buildNotesWallProjection(notesState, cards, mainId, personaName, bots, alignToMinuteMs(System.currentTimeMillis()), silentNotes)
                    }
                    if (value != refreshed) value = refreshed
                }
            }
        }
    }
    val proactiveBadgeCountState = rememberUpdatedState(notesProjection.value?.unreadCount)

    // One Room observer for both badges and the panel, even before the panel is mounted.
    val activityEntries = key(activeConnection, macState.connection) {
        val entries = remember(macGatewayRepository) {
            val ledger = macGatewayRepository.collab?.ledger
            val connections = listOfNotNull(activeConnection, macState.connection)
            if (ledger == null || connections.isEmpty()) flowOf(emptyList<CenterEntry>())
            else ledger.db.invalidationTracker.createFlow("collab_event_receipt", "collab_task_alias",
                "collab_delivery_projection", "collab_participant_view_state").map {
                connections.flatMap { ledger.center(it.collabRealm, it.deviceId) }.sortedByDescending { it.activityAtMs }
            }.flowOn(Dispatchers.Default)
        }
        entries.collectAsStateWithLifecycle(initialValue = emptyList())
    }
    val activeTaskCountFlow = remember(
        activityEntries,
        personalTodoStore,
        macGatewayRepository,
        macSlot,
        localAsyncTaskCoordinator,
        subAgentDockState,
    ) {
        val todoMaskFlow = personalTodoStore.state
            .map { TaskBadgeTodoMask(it.dismissedExternalIds, it.completedExternalIds) }
            .distinctUntilChanged()
        val cloudKeysFlow = macGatewayRepository.cloudDialogueState
            .map { state -> state.tasks.map { it.toTaskBadgeKey() } }
            .distinctUntilChanged()
        val macKeysFlow = macSlot.cloudDialogueState
            .map { state -> state.tasks.map { it.toTaskBadgeKey() } }
            .distinctUntilChanged()
        val localKeysFlow = localAsyncTaskCoordinator.uiState
            .map { state -> state.tasks.map { it.toTaskBadgeKey() } }
            .distinctUntilChanged()
        val subAgentKeysFlow = subAgentDockState.uiState
            .map { state ->
                if (state.enabled) state.tasks.map { it.toTaskBadgeKey() } else emptyList()
            }
            .distinctUntilChanged()

        val activity = snapshotFlow { activityEntries.value }
        combine(
            todoMaskFlow.combine(activity) { mask, rows -> mask to rows },
            cloudKeysFlow,
            macKeysFlow,
            localKeysFlow,
            subAgentKeysFlow,
        ) { (todoMask, rows), cloudKeys, macKeys, localKeys, subAgentKeys ->
            computeTaskInboxBadgeCountFromKeys(
                todoMask = todoMask,
                collaboration = rows,
                cloudTasks = cloudKeys,
                macTasks = macKeys,
                localTasks = localKeys,
                subAgentTasks = subAgentKeys,
            )
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }
    val activeTaskCountState = activeTaskCountFlow.collectAsStateWithLifecycle<Int?>(initialValue = null)

    val context = LocalContext.current
    val currentSettings = LocalSettings.current
    val shellLayout = rememberWindowShellLayout()
    val latestShellLayout = rememberUpdatedState(shellLayout)
    val isInlineSplitPane = isInlineSplitPaneLayout(shellLayout)
    DisposableEffect(isInlineSplitPane) {
        FoldableViewportTracker.isInlineSplitPane = isInlineSplitPane
        onDispose {
            FoldableViewportTracker.isInlineSplitPane = null
        }
    }
    val stageController = rememberSaveable(saver = ChatStageController.Saver) {
        ChatStageController(ChatStageState(lastStageMode = shellLayout.stageMode))
    }
    val stageState = stageController.state
    val isWideStage = shellLayout.stageMode != StageMode.SHEET

    val activeVirtualDisplayRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val dockedVirtualDisplayRunIds by VirtualDisplayRunRegistry.dockedRunIds.collectAsStateWithLifecycle()
    val wideDockedVirtualRun = remember(
        isInlineSplitPane,
        activeVirtualDisplayRuns,
        currentSettings.agentRuntime.virtualDisplayWindowMode,
        dockedVirtualDisplayRunIds,
        voiceCallActive,
    ) {
        val candidate = activeVirtualDisplayRuns.values.lastOrNull()
        candidate?.takeIf { run ->
            shouldDockVirtualDisplayInWideStage(
                isInlineSplitPane = isInlineSplitPane,
                activeVirtualDisplayRun = run,
                virtualDisplayWindowMode = currentSettings.agentRuntime.virtualDisplayWindowMode,
                dockedVirtualDisplayRunIds = dockedVirtualDisplayRunIds,
                forceFloating = voiceCallActive,
            )
        }
    }
    LaunchedEffect(wideDockedVirtualRun?.runId, shellLayout.stageMode) {
        val run = wideDockedVirtualRun
        if (run != null) {
            stageController.attachVirtualScreen(run.runId, shellLayout.stageMode)
        } else {
            stageController.detachVirtualScreen()
        }
    }

    var activeTab by rememberSaveable { mutableStateOf(PersonalAgentModeTab.CHAT) }
    val persistPinPreference: () -> Unit = {
        context.writeStringPreference(
            WIDE_STAGE_PINNED_PREF_KEY,
            stageController.state.serializePinPreference(),
        )
    }

    LaunchedEffect(context) {
        val rawPin = context.readStringPreference(WIDE_STAGE_PINNED_PREF_KEY)
        val opened = stageController.hydratePinned(rawPin, stageController.state.lastStageMode)
        if (opened) {
            val inlineSplit = isInlineSplitPaneLayout(latestShellLayout.value)
            if (inlineSplit) {
                val legacyTab = when (stageController.state.content) {
                    StageContentKind.TASKS -> PersonaStageTab.TASKS
                    StageContentKind.NOTES -> PersonaStageTab.NOTES
                    StageContentKind.ARTIFACTS -> PersonaStageTab.ARTIFACTS
                    else -> null
                }
                if (legacyTab != null) {
                    stageController.openPersona(
                        tab = legacyTab,
                        byUser = false,
                        stageMode = latestShellLayout.value.stageMode,
                    )
                }
            }
            when {
                stageController.state.content == StageContentKind.TASKS ||
                    (stageController.state.content == StageContentKind.PERSONA &&
                        stageController.state.personaTab == PersonaStageTab.TASKS) ->
                    activeTab = PersonalAgentModeTab.TASKS
                stageController.state.content == StageContentKind.NOTES ||
                    (stageController.state.content == StageContentKind.PERSONA &&
                        stageController.state.personaTab == PersonaStageTab.NOTES) ->
                    activeTab = PersonalAgentModeTab.CENTER
                else -> Unit
            }
        }
    }

    // Restrained background signal tracking: NEVER auto-open the stage; only light up the Amber Seam.
    var lastObservedTaskCount by remember { mutableStateOf<Int?>(null) }
    var lastObservedNotesCount by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(activeTaskCountState.value, shellLayout.stageMode, stageState.isOpen) {
        val count = activeTaskCountState.value ?: return@LaunchedEffect
        val prev = lastObservedTaskCount
        lastObservedTaskCount = count
        if (prev != null && count > prev && shellLayout.stageMode != StageMode.SHEET && !stageController.state.isOpen) {
            stageController.markUnseen(StageContentKind.TASKS, count - prev)
        }
    }
    LaunchedEffect(proactiveBadgeCountState.value, shellLayout.stageMode, stageState.isOpen) {
        val count = proactiveBadgeCountState.value ?: return@LaunchedEffect
        val prev = lastObservedNotesCount
        lastObservedNotesCount = count
        if (prev != null && count > prev && shellLayout.stageMode != StageMode.SHEET && !stageController.state.isOpen) {
            stageController.markUnseen(StageContentKind.NOTES, count - prev)
        }
    }

    fun applyBottomTabSelection(target: PersonalAgentModeTab) {
        if (!isWideStage) {
            activeTab = target
            return
        }
        val inlineSplit = isInlineSplitPaneLayout(shellLayout)
        when (target) {
            PersonalAgentModeTab.CHAT -> {
                activeTab = PersonalAgentModeTab.CHAT
                stageController.close()
            }
            PersonalAgentModeTab.TASKS -> {
                activeTab = PersonalAgentModeTab.TASKS
                if (inlineSplit) {
                    stageController.openPersona(PersonaStageTab.TASKS, byUser = true, stageMode = shellLayout.stageMode)
                } else {
                    stageController.open(StageContentKind.TASKS, byUser = true, stageMode = shellLayout.stageMode)
                }
                if (stageController.state.pinnedOnExpanded) persistPinPreference()
            }
            PersonalAgentModeTab.CENTER -> {
                activeTab = PersonalAgentModeTab.CENTER
                if (inlineSplit) {
                    stageController.openPersona(PersonaStageTab.NOTES, byUser = true, stageMode = shellLayout.stageMode)
                } else {
                    stageController.open(StageContentKind.NOTES, byUser = true, stageMode = shellLayout.stageMode)
                }
                if (stageController.state.pinnedOnExpanded) persistPinPreference()
            }
        }
    }

    val effectiveBottomTab = if (isWideStage) {
        when {
            stageState.content == StageContentKind.TASKS -> PersonalAgentModeTab.TASKS
            stageState.content == StageContentKind.NOTES -> PersonalAgentModeTab.CENTER
            stageState.content == StageContentKind.PERSONA && stageState.personaTab == PersonaStageTab.TASKS ->
                PersonalAgentModeTab.TASKS
            stageState.content == StageContentKind.PERSONA && stageState.personaTab == PersonaStageTab.NOTES ->
                PersonalAgentModeTab.CENTER
            else -> PersonalAgentModeTab.CHAT
        }
    } else {
        activeTab
    }
    val showBottomModeTabs = shouldShowBottomModeTabs(shellLayout, stageState)

    val selectHost: (GatewayEndpointRole?) -> Unit = { role ->
        if (gatewayReady) {
            if (!isWideStage) {
                activeTab = PersonalAgentModeTab.CHAT
            }
            if (role != null && resolvedId != mainId) {
                stageConversationId = mainId
            }
            val target = role ?: readyDialogueRole
            if (target != null) {
                val slot = macGatewayRepository.slot(target)
                val generation = if (target == GatewayEndpointRole.CLOUD) gatewayState.generation else macState.generation
                scope.launch {
                    slot.setCloudDialogueEnabled(role != null, generation)
                }
            }
        }
    }
    val openGatewayPairing: () -> Unit = {
        activeTab = PersonalAgentModeTab.CHAT
        if (isWideStage) stageController.closeDrawer()
        navController.navigate(Screen.SettingExperimentalMacGateway) {
            launchSingleTop = true
        }
    }

    val openConversationFromPanel: (String) -> Unit = { targetConvId ->
        if (runCatching { Uuid.parse(targetConvId) }.isSuccess) {
            stageConversationId = targetConvId
        }
    }
    val delegateSuggestionFromPanel: (PersonalTodoItem) -> Unit = { item ->
        stageConversationId = mainId
        personalTodoStore.adoptAndAttachConversation(
            id = item.id,
            conversationId = mainId,
            sourceLabel = "主对话",
        )
        val prompt = buildString {
            append("帮我处理一下：")
            append(item.title)
            if (item.note.isNotBlank()) {
                append("\n补充背景：")
                append(item.note)
            }
        }
        val targetSlot = readyDialogueRole?.let { macGatewayRepository.slot(it) }
        if (targetSlot != null && targetSlot.state.value.loaded && targetSlot.state.value.isCloudDialogueActive) {
            val generation = targetSlot.connectionGeneration.value
            scope.launch {
                runCatching {
                    targetSlot.sendCloudMessage(
                        conversationId = mainId,
                        text = prompt,
                        expectedConnectionGeneration = generation,
                    )
                }
            }
        } else {
            koin.get<ChatService>().sendMessage(
                conversationId = mainUuid,
                content = listOf(UIMessagePart.Text(prompt)),
            )
        }
    }
    val openProactiveSettingsFromPanel: () -> Unit = {
        navController.navigate(Screen.CloudProactiveCenter) {
            launchSingleTop = true
        }
    }
    val continueNoteInChatFromPanel: (NotesWallEntry) -> Unit = { entry ->
        val targetConvId = entry.conversationId
            ?.takeIf { runCatching { Uuid.parse(it) }.isSuccess }
            ?: mainId
        val targetUuid = Uuid.parse(targetConvId)
        stageConversationId = targetConvId
        val isSpecialistTarget = targetConvId != mainId
        val followUpPrompt = buildString {
            append("关于这条动态留言「")
            append(entry.title)
            append("」，我们接着聊聊。")
            val excerpt = entry.body.trim().take(240)
            if (excerpt.isNotEmpty() && excerpt != entry.title) {
                append("\n\n原留言摘录：")
                append(excerpt)
            }
        }
        val cloudCard = entry.cloudCard
        val targetSlot = if (!isSpecialistTarget) {
            readyDialogueRole?.let { macGatewayRepository.slot(it) }
        } else {
            null
        }
        if (readyDialogueRole != null && targetSlot != null &&
            targetSlot.state.value.loaded && targetSlot.state.value.isCloudDialogueActive
        ) {
            val generation = targetSlot.connectionGeneration.value
            scope.launch {
                runCatching {
                    proactiveRepository.continueInChat(cloudCard, targetConvId, readyDialogueRole) {
                        targetSlot.sendCloudMessage(
                            conversationId = targetConvId,
                            text = followUpPrompt,
                            expectedConnectionGeneration = generation,
                        )
                    }
                }
            }
        } else if (cloudCard?.privateReplyTo != null) {
            scope.launch { runCatching { proactiveRepository.act(cloudCard, targetConvId) } }
        } else {
            koin.get<ChatService>().sendMessage(
                conversationId = targetUuid,
                content = listOf(UIMessagePart.Text(followUpPrompt)),
            )
            if (cloudCard != null) {
                scope.launch {
                    runCatching {
                        proactiveRepository.sendFeedback(cloudCard, ProactiveFeedbackAction.REPLIED)
                    }
                }
            }
        }
    }

    val latestGatewayReady = rememberUpdatedState(gatewayReady)
    val latestGatewayState = rememberUpdatedState(gatewayState)
    val latestMacState = rememberUpdatedState(macState)
    val latestEffectiveDialogueRole = rememberUpdatedState(effectiveDialogueRole)
    val latestSelectHost = rememberUpdatedState(selectHost)
    val latestOpenGatewayPairing = rememberUpdatedState(openGatewayPairing)
    val latestActiveSpecialistBot = rememberUpdatedState(activeSpecialistBot)
    val latestHasUnreadOtherBots = rememberUpdatedState(hasUnreadOtherBots)
    val latestBotSlots = rememberUpdatedState(botSlots)
    val latestActiveBotSlotIndex = rememberUpdatedState(activeBotSlotIndex)
    val latestResolvedUuid = rememberUpdatedState(resolvedUuid)
    val latestDialogueRole = rememberUpdatedState(readyDialogueRole)
    val latestActiveConnection = rememberUpdatedState(activeConnection)
    val latestSpecialistBots = rememberUpdatedState(specialistBots)
    val latestEffectiveBottomTab = rememberUpdatedState(effectiveBottomTab)
    val latestShowBottomModeTabs = rememberUpdatedState(showBottomModeTabs)
    val latestApplyBottomTabSelection = rememberUpdatedState(::applyBottomTabSelection)
    val latestOpenConversationFromPanel = rememberUpdatedState(openConversationFromPanel)
    val latestDelegateSuggestionFromPanel = rememberUpdatedState(delegateSuggestionFromPanel)
    val latestOpenProactiveSettingsFromPanel = rememberUpdatedState(openProactiveSettingsFromPanel)
    val latestContinueNoteInChatFromPanel = rememberUpdatedState(continueNoteInChatFromPanel)

    val renderBottomBar: @Composable () -> Unit = remember(activeTaskCountState) {
        {
            PersonalAgentBottomBar(
                selectedTab = latestEffectiveBottomTab.value,
                activeTaskCount = activeTaskCountState.value ?: 0,
                selectedRole = latestEffectiveDialogueRole.value,
                cloud = latestGatewayState.value,
                mac = latestMacState.value,
                onSelectChat = { latestApplyBottomTabSelection.value(PersonalAgentModeTab.CHAT) },
                onOpenTasks = {
                    val next = nextModeTabOnTap(latestEffectiveBottomTab.value, PersonalAgentModeTab.TASKS)
                    latestApplyBottomTabSelection.value(next)
                },
                onOpenCenter = {
                    val next = nextModeTabOnTap(latestEffectiveBottomTab.value, PersonalAgentModeTab.CENTER)
                    latestApplyBottomTabSelection.value(next)
                },
                showModeTabs = latestShowBottomModeTabs.value,
                onScrubTab = { target -> latestApplyBottomTabSelection.value(target) },
                onSelectHost = { role -> latestSelectHost.value(role) },
                onOpenGatewayPairing = {
                    if (latestGatewayReady.value) {
                        latestOpenGatewayPairing.value()
                    }
                },
            )
        }
    }

    val topChrome: @Composable (PersonalAgentTopBarState) -> Unit = remember {
        { headerState ->
            val currentBot = latestActiveSpecialistBot.value
            val currentBotSlots = latestBotSlots.value
            val currentSlotIndex = latestActiveBotSlotIndex.value
            val resolvedTopicLabel = if (currentBot != null) {
                currentBot.name
            } else {
                headerState.title.ifBlank { headerState.soulDisplayName.ifBlank { "Amber" } }
            }
            PersonalAgentTopChrome(
                topicLabel = resolvedTopicLabel,
                generating = headerState.generating,
                shelfOpen = headerState.shelfOpen,
                shelfItemCount = headerState.shelfItemCount,
                onOpenWorkspace = headerState.onOpenWorkspace,
                onOpenAgentSoul = headerState.onOpenAgentSoul,
                onTopicClick = headerState.onTopicClick,
                onStop = headerState.onStop,
                onToggleShelf = headerState.onToggleShelf,
                dynamicSlot = headerState.dynamicSlot,
                onDynamicSlotClick = headerState.onDynamicSlotClick,
                onDynamicSlotDismiss = headerState.onDynamicSlotDismiss,
                onExportConversation = headerState.onExportConversation,
                onNewTopic = headerState.onNewTopic,
                hasUnreadOtherBots = latestHasUnreadOtherBots.value,
                activeSpecialistBot = currentBot,
                botSlotCount = currentBotSlots.size,
                activeBotSlotIndex = currentSlotIndex,
                onSwipeBot = if (currentBotSlots.size > 1) {
                    { delta ->
                        val nextIndex = (currentSlotIndex + delta + currentBotSlots.size) % currentBotSlots.size
                        stageConversationId = currentBotSlots[nextIndex]
                    }
                } else {
                    null
                },
                compactHeader = headerState.compactHeader,
                hideCenterPersonaAvatar = headerState.hideCenterPersonaAvatar,
                readingWidthDp = headerState.readingWidthDp,
                conversationOffsetXPx = headerState.conversationOffsetXPx,
                trailingEndInsetPx = headerState.trailingEndInsetPx,
                personaRuntimeState = headerState.personaRuntimeState,
                medallionOccluded = headerState.medallionOccluded,
            )
        }
    }

    val toaster = LocalToaster.current
    val workspaceSheet: @Composable (
        visible: Boolean,
        useSideDrawer: Boolean,
        hasMessages: Boolean,
        soulDisplayName: String,
        onDismiss: () -> Unit,
        onToggleShelf: () -> Unit,
        onOpenAgentSoul: () -> Unit,
        onHandoffConversation: (() -> Unit)?,
    ) -> Unit = remember(mainUuid, mainId, navController, proactiveBadgeCountState, activeTaskCountState, toaster, context) {
        { visible, useSideDrawer, hasMessages, soulDisplayName, onDismiss, onToggleShelf, onOpenAgentSoul, onHandoffConversation ->
            if (visible || useSideDrawer) {
                val activeConversationIds by koinInject<ChatService>().activeConversationIds.collectAsStateWithLifecycle()
                PersonalAgentWorkspaceSheet(
                    visible = visible,
                    useSideDrawer = useSideDrawer,
                    currentConversationId = latestResolvedUuid.value,
                    mainConversationId = mainUuid,
                    soulDisplayName = soulDisplayName,
                    pairedGatewayStatus = workspaceGatewayStatus(
                        latestDialogueRole.value, latestGatewayState.value, latestMacState.value,
                    ),
                    hasTaskAttention = (activeTaskCountState.value ?: 0) > 0,
                    hasMessages = hasMessages,
                    proactiveBadgeCount = proactiveBadgeCountState.value ?: 0,
                    specialistBots = latestSpecialistBots.value,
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
                        latestApplyBottomTabSelection.value(PersonalAgentModeTab.TASKS)
                    },
                    onOpenProactiveCenter = {
                        latestApplyBottomTabSelection.value(PersonalAgentModeTab.CENTER)
                    },
                    onOpenPairedGateway = { latestOpenGatewayPairing.value() },
                    onOpenCouncil = {
                        scope.launch {
                            try {
                                val objective = context.getString(R.string.council_room_default_objective)
                                when (val result = koin.get<HomeCouncilRoomCreator>().create(objective)) {
                                    is CouncilRoomOpResult.Ok -> navController.navigate(
                                        Screen.CouncilRoom(result.room.conversationId.toString()),
                                    )
                                    is CouncilRoomOpResult.Err ->
                                        toaster.show(result.message.ifBlank { result.code }, type = ToastType.Error)
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                toaster.show(error.message ?: context.getString(R.string.error_title_operation), type = ToastType.Error)
                            }
                        }
                    },
                    onOpenMiniApps = { navController.navigate(Screen.MiniAppList) { launchSingleTop = true } },
                    onOpenWebMount = { navController.navigate(Screen.SettingExperimentalWebMount) { launchSingleTop = true } },
                    onApplyTheme = { id ->
                        scope.launch {
                            val error = when (koin.get<ThemePackageManager>().applyBuiltinPack(id)) {
                                ThemePackageApplyResult.Applied, ThemePackageApplyResult.AlreadyApplied -> null
                                ThemePackageApplyResult.Reverted -> R.string.setting_theme_library_apply_reverted_error
                                else -> R.string.setting_theme_library_apply_error
                            }
                            if (error != null) toaster.show(context.getString(error), type = ToastType.Error)
                        }
                    },
                    onToggleShelf = onToggleShelf,
                    onHandoffConversation = onHandoffConversation,
                )
            }
        }
    }

    val tasksStageBody: @Composable () -> Unit = remember(mainId) {
        {
            PersonalAgentTasksPanelBody(
                mainConversationId = mainId,
                onOpenConversation = { convId ->
                    if (latestShellLayout.value.stageMode == StageMode.OVERLAY) {
                        stageController.close()
                    }
                    latestOpenConversationFromPanel.value(convId)
                },
                onDelegateSuggestion = { item ->
                    if (latestShellLayout.value.stageMode == StageMode.OVERLAY) {
                        stageController.close()
                    }
                    latestDelegateSuggestionFromPanel.value(item)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
    val notesStageBody: @Composable () -> Unit = remember(notesProjection) {
        {
            PersonalAgentNotesWallPanelBody(
                projection = notesProjection.value,
                onContinueInChat = { entry ->
                    if (latestShellLayout.value.stageMode == StageMode.OVERLAY) {
                        stageController.close()
                    }
                    latestContinueNoteInChatFromPanel.value(entry)
                },
                onOpenProactiveSettings = {
                    latestOpenProactiveSettingsFromPanel.value()
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    val personaStatusText = remember(
        activeSpecialistBot,
        effectiveDialogueRole,
        activeConnection?.name,
        macState.connection?.name,
    ) {
        when {
            activeSpecialistBot != null -> "专职助手 · 本机"
            effectiveDialogueRole == GatewayEndpointRole.CLOUD -> {
                activeConnection?.name?.takeIf { it.isNotBlank() }?.let { "云端 · $it" } ?: "云端"
            }
            effectiveDialogueRole == GatewayEndpointRole.MAC -> {
                macState.connection?.name?.takeIf { it.isNotBlank() }?.let { "Mac · $it" } ?: "Mac"
            }
            else -> "本机"
        }
    }
    val personaIsLiveReady = if (effectiveDialogueRole != null) remoteConnection != null else true

    val virtualScreenStageBody: (@Composable () -> Unit)? = remember(
        wideDockedVirtualRun,
        navController,
        localAsyncTaskCoordinator,
    ) {
        wideDockedVirtualRun?.let { run ->
            {
                val runAudioMuted = run.audioMuted?.collectAsStateWithLifecycle()?.value ?: false
                WideStageVirtualScreenBody(
                    activeRun = run,
                    audioMuted = runAudioMuted,
                    onToggleMute = { run.setAudioMuted(!runAudioMuted) },
                    onOpenLive = { runId ->
                        navController.navigate(Screen.PhoneUseLive(runId)) {
                            launchSingleTop = true
                        }
                    },
                    onStopRun = {
                        scope.launch {
                            run.emergencyStop()
                            val taskOwnerConvId = localAsyncTaskCoordinator.uiState.value.tasks
                                .firstOrNull { it.workItemId == run.runId }
                                ?.conversationId
                                ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                                ?: latestResolvedUuid.value
                            localAsyncTaskCoordinator.stopTask(taskOwnerConvId, run.runId)
                        }
                    },
                )
            }
        }
    }

    val dialogueGeneration = when (effectiveDialogueRole) {
        GatewayEndpointRole.CLOUD -> gatewayState.generation
        GatewayEndpointRole.MAC -> macState.generation
        null -> null
    }
    val isModeOverlayOpen = !isWideStage && activeTab != PersonalAgentModeTab.CHAT
    val stage = remember(
        effectiveDialogueRole,
        dialogueGeneration,
        isModeOverlayOpen,
        activeSpecialistBot,
        shellLayout,
        stageController,
        activeTab,
        activeTaskCountState.value,
        proactiveBadgeCountState.value,
        personaStatusText,
        personaIsLiveReady,
        topChrome,
        renderBottomBar,
        workspaceSheet,
        tasksStageBody,
        notesStageBody,
        wideDockedVirtualRun,
        virtualScreenStageBody,
    ) {
        PersonalAgentStage(
            mainConversationId = mainId,
            dialogueRole = effectiveDialogueRole,
            dialogueGeneration = dialogueGeneration,
            isModeOverlayOpen = isModeOverlayOpen,
            activeSpecialistBot = activeSpecialistBot,
            topChrome = topChrome,
            bottomChrome = renderBottomBar,
            workspaceSheet = workspaceSheet,
            shellLayout = shellLayout,
            stageController = stageController,
            activeBottomTab = activeTab,
            activeTaskCount = activeTaskCountState.value ?: 0,
            unreadNotesCount = proactiveBadgeCountState.value ?: 0,
            personaStatusText = personaStatusText,
            personaIsLiveReady = personaIsLiveReady,
            onSyncBottomTab = { tab -> activeTab = tab },
            onPersistPinPreference = persistPinPreference,
            onOpenSpecialistBotEditor = { bot ->
                editingBot = bot
                botEditorOpen = true
            },
            onOpenProactiveSettings = openProactiveSettingsFromPanel,
            tasksStageBody = tasksStageBody,
            notesStageBody = notesStageBody,
            showVirtualScreenTab = wideDockedVirtualRun != null,
            virtualScreenStageBody = virtualScreenStageBody,
        )
    }

    val latestResolvedId = rememberUpdatedState(resolvedId)
    val openProactiveCardDetail: (String) -> Unit = remember(proactiveDeepLinkInbox) {
        { signalId ->
            val conn = latestActiveConnection.value
            proactiveDeepLinkInbox.submit(signalId, conn?.gatewayId, conn?.deviceId, latestResolvedId.value)
        }
    }

    CompositionLocalProvider(
        LocalProactiveCardDetailOpener provides openProactiveCardDetail,
        LocalCollaborationEntries provides activityEntries,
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
                    stage = stage,
                )
            }

            PersonalAgentModeSheetOverlay(
                activeTab = if (isWideStage) PersonalAgentModeTab.CHAT else activeTab,
                onSelectTab = { activeTab = it },
                mainConversationId = mainId,
                onOpenConversation = openConversationFromPanel,
                onDelegateSuggestion = delegateSuggestionFromPanel,
                onOpenProactiveSettings = openProactiveSettingsFromPanel,
                onContinueNoteInChat = continueNoteInChatFromPanel,
                notesProjection = notesProjection.value,
                bottomBar = renderBottomBar,
            )

            VirtualDisplayMiniWindowOverlay(
                onOpenLive = { runId ->
                    navController.navigate(Screen.PhoneUseLive(runId)) {
                        launchSingleTop = true
                    }
                },
                windowMode = currentSettings.agentRuntime.virtualDisplayWindowMode,
                dockToPreviewOnMinimize = !voiceCallActive && !isInlineSplitPane,
                forceFloating = voiceCallActive,
                extraBottomSafePadding = if (voiceCallActive) MiniWindowVoiceCallExtraBottomSafePadding else 0.dp,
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

/** Prefer the conversation target, then the paired cloud or Mac slot. A saved pairing alone does not imply reachability. */
internal fun workspaceGatewayStatus(
    selected: GatewayEndpointRole?,
    cloud: MacGatewayRepository.State,
    mac: MacGatewayRepository.State,
): Int? {
    val hasCloud = cloud.loaded && !cloud.connection?.name.isNullOrBlank()
    val hasMac = mac.loaded && !mac.connection?.name.isNullOrBlank()
    if (!hasCloud && !hasMac) return null
    val useMac = hasMac && (selected == GatewayEndpointRole.MAC || !hasCloud)
    return when (if (useMac) mac.reachable else cloud.reachable) {
        true -> if (useMac) R.string.personal_agent_drawer_mac else R.string.personal_agent_drawer_cloud
        false -> R.string.personal_agent_drawer_offline
        null -> R.string.personal_agent_drawer_paired
    }
}
