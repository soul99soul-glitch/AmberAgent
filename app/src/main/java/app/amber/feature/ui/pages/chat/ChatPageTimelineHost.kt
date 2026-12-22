package app.amber.feature.ui.pages.chat

import androidx.compose.foundation.layout.PaddingValues
import app.amber.core.automation.mainChatScreenProjection
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isVoiceCallTranscript
import app.amber.core.automation.isVisibleMainChatMediaDelivery
import app.amber.ai.ui.voiceCallSummary
import app.amber.core.model.MessageNode
import app.amber.core.service.ChatError
import app.amber.feature.ui.context.Navigator
import app.amber.core.context.ActiveCompactBoundary
import app.amber.core.context.ConversationCompact
import app.amber.core.service.ConversationTimelineLoadState
import app.amber.feature.ui.hooks.ChatInputState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.amber.agent.R
import app.amber.core.utils.navigateToChatPage
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.utils.ChatPerfTargetKind
import app.amber.feature.ui.utils.ChatPerfTrace
import com.dokar.sonner.ToastType
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.core.settings.Settings
import app.amber.core.context.CompactLifecycleState
import app.amber.core.model.Conversation
import app.amber.core.service.PendingUserMessage
import org.koin.compose.koinInject
import app.amber.feature.voice.LocalActiveVoiceDigests
import app.amber.feature.voice.LocalRetryVoiceDigest
import app.amber.feature.voice.VoiceCallSessionManager
import app.amber.feature.voice.LocalOpenVoiceCallDetail
import app.amber.feature.voice.VoiceCallTranscriptLine
import app.amber.feature.voice.VoiceCallTranscriptSheet
import app.amber.feature.voice.loadVoiceCallTranscript
import kotlinx.coroutines.CancellationException
import kotlin.uuid.Uuid

internal fun MessageNode.mainTimelineNode(activeCallId: String? = null): MessageNode? {
    val selected = currentMessage
    if (activeCallId != null && selected.voiceCallSummary?.callId == activeCallId) return null
    val visible = if (selected.isVoiceCallTranscript) {
        val deliveries = selected.parts.filter {
            when (it) {
                is UIMessagePart.Tool -> it.isVisibleMainChatMediaDelivery() || it.isPending
                is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Document, is UIMessagePart.Video -> true
                else -> false
            }
        }
        if (deliveries.isEmpty()) return null
        selected.copy(parts = deliveries)
    } else selected.mainChatScreenProjection(showPending = true) ?: return null
    return if (visible === selected) this else copy(messages = messages.map { if (it.id == visible.id) visible else it })
}

internal class MainTimelineHistoryProjectionCache {
    private var previousNodes: List<MessageNode>? = null
    private var previousActiveCallId: String? = null
    private var projectedHistory: List<MessageNode> = emptyList()
    private var hadFilteredHistoryNode: Boolean = false
    var fullRebuilds: Int = 0
        private set

    fun projectHistory(nodes: List<MessageNode>, activeCallId: String?): List<MessageNode> {
        val historyCount = nodes.lastIndex.coerceAtLeast(0)
        if (historyCount == 0) {
            previousNodes = nodes
            previousActiveCallId = activeCallId
            projectedHistory = emptyList()
            hadFilteredHistoryNode = false
            return emptyList()
        }
        val prior = previousNodes
        if (prior != null && previousActiveCallId == activeCallId) {
            val priorHistoryCount = prior.lastIndex.coerceAtLeast(0)
            if (priorHistoryCount == historyCount) {
                var firstChanged = -1
                for (index in 0 until historyCount) {
                    if (nodes[index] !== prior[index]) {
                        firstChanged = index
                        break
                    }
                }
                if (firstChanged == -1) {
                    previousNodes = nodes
                    return projectedHistory
                }
                if (!hadFilteredHistoryNode && projectedHistory.size == historyCount) {
                    val updated = ArrayList<MessageNode>(historyCount)
                    for (index in 0 until firstChanged) {
                        updated.add(projectedHistory[index])
                    }
                    var filtered = false
                    for (index in firstChanged until historyCount) {
                        val projected = nodes[index].mainTimelineNode(activeCallId)
                        if (projected != null) {
                            updated.add(projected)
                        } else {
                            filtered = true
                        }
                    }
                    previousNodes = nodes
                    projectedHistory = updated
                    hadFilteredHistoryNode = filtered
                    return updated
                }
            }
        }
        fullRebuilds++
        val rebuilt = ArrayList<MessageNode>(historyCount)
        var filtered = false
        for (index in 0 until historyCount) {
            val projected = nodes[index].mainTimelineNode(activeCallId)
            if (projected != null) {
                rebuilt.add(projected)
            } else {
                filtered = true
            }
        }
        previousNodes = nodes
        previousActiveCallId = activeCallId
        projectedHistory = rebuilt
        hadFilteredHistoryNode = filtered
        return rebuilt
    }
}

@Composable
internal fun rememberMainTimelineConversation(
    stored: Conversation,
    activeCallId: String?,
    cache: MainTimelineHistoryProjectionCache = remember(stored.id) { MainTimelineHistoryProjectionCache() },
): Conversation {
    val nodes = stored.messageNodes
    val visibleHistory = cache.projectHistory(nodes, activeCallId)
    return remember(stored, visibleHistory, activeCallId) {
        val last = nodes.lastOrNull()?.mainTimelineNode(activeCallId)
        stored.copy(messageNodes = JoinedTimelineList(visibleHistory, listOfNotNull(last)))
    }
}

@Composable
internal fun ChatPageTimelineContent(
    timelineReady: Boolean,
    timelinePrepared: Boolean,
    vm: ChatVM,
    resolvedNodeId: Uuid?,
    state: LazyListState,
    timelineLoadState: ConversationTimelineLoadState,
    compactLifecycleState: CompactLifecycleState,
    isCompacting: Boolean,
    loading: Boolean,
    settings: Settings,
    activeCallId: String?,
    content: @Composable (Conversation, ChatTimelinePlan) -> Unit,
) {
    val stored by vm.conversation.collectAsStateWithLifecycle()
    // Streaming replaces the tail (or concurrent tool node). Reuse the projected history
    // by reference identity instead of running deep List.equals across every historical node.
    val conversation = rememberMainTimelineConversation(stored = stored, activeCallId = activeCallId)
    // Initialization publishes the conversation and its load state separately. While the
    // spinner is visible, or the route is still sliding in, do not parse and plan history
    // that cannot be displayed yet.
    val timelineConversation = if (timelinePrepared && timelineReady) {
        conversation
    } else {
        remember(conversation.id) { conversation.copy(messageNodes = emptyList()) }
    }
    val compactInTimelineActive = isCompacting || compactLifecycleState.isActive
    val activeGeneration = loading || compactInTimelineActive
    val chatTimelinePlan = rememberChatTimelinePlan(
        conversation = timelineConversation,
        regexes = settings.regexes,
        showAssistantBubble = settings.displaySetting.showAssistantBubble,
        replyDeliveryMode = settings.displaySetting.replyDeliveryMode,
        loading = loading,
        activeGeneration = activeGeneration,
        hasHistoryLoadingItem = !timelineLoadState.isFullyLoaded,
        pendingMessageCount = 0,
        listState = state,
    )

    LaunchedEffect(resolvedNodeId, conversation.messageNodes.size, timelineLoadState.initialized, timelineLoadState.isFullyLoaded, timelinePrepared, timelineReady) {
        if (resolvedNodeId != null && !vm.chatListInitialized) {
            // A deep-link target may live on a history page that has not been loaded yet.
            val index = conversation.messageNodes.indexOfFirst { it.id == resolvedNodeId }
            if (index >= 0) {
                if (!timelinePrepared || !timelineReady) return@LaunchedEffect
                val listIndex = chatTimelinePlan.lazyIndexForMessage(index)
                if (listIndex != null) {
                    state.scrollToItem(listIndex)
                    vm.chatListInitialized = true
                } else if (timelineLoadState.initialized && timelineLoadState.isFullyLoaded) {
                    vm.chatListInitialized = true
                }
            } else if (!timelineLoadState.isFullyLoaded) {
                vm.ensureTimelineLoaded()
            } else if (timelineLoadState.initialized) {
                vm.chatListInitialized = true
            }
        }
    }

    content(conversation, chatTimelinePlan)
}


@Composable
internal fun ChatPageTimelineHost(
    timelineReady: Boolean,
    timelinePrepared: Boolean,
    conversationId: Uuid,
    hasMessages: Boolean,
    activeCallId: String?,
    agentDisplayName: String,
    inputState: ChatInputState,
    inputActions: ChatPageInputActions,
    loading: Boolean,
    inlineStatusActive: Boolean = loading,
    processingStatus: String?,
    processingStatusProvider: (() -> String?)? = null,
    setting: Settings,
    timelineLoadState: ConversationTimelineLoadState,
    contextCompacts: List<ConversationCompact>,
    activeCompactBoundary: ActiveCompactBoundary?,
    compactLifecycleState: CompactLifecycleState,
    isCompacting: Boolean,
    streamingSummary: String,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    resolvedNodeId: Uuid?,
    configurationIssue: ChatConfigurationIssue?,
    errors: List<ChatError>,
    globalErrors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onPreviewWorkspaceFile: (String) -> Unit,
    onSaveToWorkspace: ((UIMessage) -> Unit)?,
    innerPadding: PaddingValues,
    imeController: ChatImeInsetsController? = null,
    floatingTopContentPadding: androidx.compose.ui.unit.Dp = 0.dp,
    previewMode: Boolean,
    onExitPreview: () -> Unit,
    jumpTarget: TimelineJumpTarget?,
    onJumpTargetConsumed: () -> Unit,
    onEditMessage: (UIMessage) -> Unit,
    timelineHighlight: TimelineHighlightState,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resourceContext = context
    val toaster = LocalToaster.current
    // History fades in once it can compose; a page shown without an enter slide
    // (returning from another screen) starts fully visible.
    val timelineVisible = timelineReady && timelinePrepared
    val readinessTick = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    if (ChatPerfTrace.enabled) {
        DisposableEffect(Unit) {
            ChatPerfTrace.readinessInvalidation = { readinessTick.intValue++ }
            onDispose { ChatPerfTrace.readinessInvalidation = null }
        }
    }
    val timelineFade = remember(conversationId) { Animatable(if (timelineVisible) 1f else 0f) }
    LaunchedEffect(timelineVisible) {
        if (timelineVisible) timelineFade.animateTo(1f, tween(durationMillis = 180))
        else timelineFade.snapTo(0f)
    }

    ChatPageTimelineContent(
        timelineReady = timelineReady,
        timelinePrepared = timelinePrepared,
        vm = vm,
        resolvedNodeId = resolvedNodeId,
        state = chatListState,
        timelineLoadState = timelineLoadState,
        compactLifecycleState = compactLifecycleState,
        isCompacting = isCompacting,
        loading = loading,
        settings = setting,
        activeCallId = activeCallId,
    ) { timelineConversation, chatTimelinePlan ->
        var selectedCall by remember(conversationId) { mutableStateOf<UIMessageAnnotation.VoiceCallSummary?>(null) }
        val targetNode = timelineConversation.messageNodes.lastOrNull()
        SideEffect {
            if (timelineReady && timelinePrepared) {
                ChatPerfTrace.beginTarget(
                    kind = if (targetNode == null) {
                        ChatPerfTargetKind.EMPTY_HERO
                    } else {
                        ChatPerfTargetKind.MESSAGE
                    },
                    nodeId = targetNode?.id,
                )
            }
        }
        val latestJumpConversation by rememberUpdatedState(timelineConversation)
        val latestJumpPlan by rememberUpdatedState(chatTimelinePlan)
        LaunchedEffect(jumpTarget) {
            val target = jumpTarget ?: return@LaunchedEffect
            try {
                fun messageIndex() = latestJumpConversation.messageNodes.indexOfFirst { it.id == target.nodeId }
                if (messageIndex() < 0) {
                    // The node may sit on an older page. Keyed on the target only, so page
                    // merges cannot cancel the load half-way.
                    val full = vm.ensureTimelineLoaded()
                    if (full.messageNodes.none { it.id == target.nodeId }) return@LaunchedEffect
                }
                val bottomIndex = withTimeoutOrNull(2_000) {
                    snapshotFlow {
                        messageIndex().takeIf { it >= 0 }?.let(latestJumpPlan::lazyIndexForMessage)
                    }.filterNotNull().first()
                } ?: return@LaunchedEffect
                val node = latestJumpConversation.messageNodes.first { it.id == target.nodeId }
                // The variant may have been switched since the recap was generated.
                if (target.messageId != null &&
                    node.messages.getOrNull(node.selectIndex)?.id?.toString() != target.messageId
                ) {
                    return@LaunchedEffect
                }
                onExitPreview()
                val topIndex = latestJumpPlan.lazyItemMessageIndexes.lastIndexOf(messageIndex())
                    .takeIf { it >= bottomIndex } ?: bottomIndex
                chatListState.revealMessage(bottomIndex, topIndex)
                scope.launch { timelineHighlight.flash(target.nodeId) }
            } finally {
                onJumpTargetConsumed()
            }
        }
        // V3: timeline 未初始化时 (conversation 刚切换), 用 spinner 完全覆盖整个 chat 区域,
        //   不渲染 ChatList / hero 这些底层内容. 加载完 (initialized=true) 才显示真实内容,
        //   避免"空白态闪一下再切到历史对话"的副作用.
        if (!timelineReady && timelinePrepared) {
            // The enter slide stays light: history composes after it lands.
            Box(Modifier.fillMaxSize())
        } else if (!timelinePrepared) {
            val chatTheme = LocalChatTheme.current
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(chatTheme.bg),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.CircularProgressIndicator(
                    color = chatTheme.accent,
                    trackColor = chatTheme.accent.copy(alpha = 0.16f),
                    strokeWidth = 2.4.dp,
                    modifier = Modifier.size(28.dp),
                )
            }
        } else {
            // A draw callback, not withFrameNanos: the background prewarm is only
            // released after this layer has actually been drawn for the first
            // time. reset per mount so restore/re-entry waits for its own draw.
            val firstDraw = remember(conversationId) { booleanArrayOf(false) }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        // Draw-scope state read: late parse/image/viewport
                        // readiness invalidates a fresh draw of ready content.
                        readinessTick.intValue
                        drawContent()
                        if (ChatPerfTrace.enabled) {
                            ChatPerfTrace.onTargetDraw(timelineFade.value)
                        }
                        if (!firstDraw[0]) {
                            firstDraw[0] = true
                            vm.onTimelineFirstFrameRendered()
                        }
                    }
            ) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = timelineFade.value }) {
                val latestConfigurationIssue by rememberUpdatedState(configurationIssue)
                val latestLoading by rememberUpdatedState(loading)
                val latestChatTimelinePlan by rememberUpdatedState(chatTimelinePlan)
                val latestOnExitPreview by rememberUpdatedState(onExitPreview)
                val latestOnPreviewWorkspaceFile by rememberUpdatedState(onPreviewWorkspaceFile)
                val onOpenVoiceCallDetailStable: (UIMessageAnnotation.VoiceCallSummary) -> Unit = remember {
                    { selectedCall = it }
                }
                val onRegenerateStable: (UIMessage) -> Unit = remember(vm, toaster, context) {
                    { msg ->
                        val issue = latestConfigurationIssue
                        if (issue != null) {
                            toaster.show(context.getString(issue.messageRes), type = ToastType.Error)
                        } else {
                            vm.regenerateAtMessage(msg)
                        }
                    }
                }
                val latestOnEditMessage by rememberUpdatedState(onEditMessage)
                val onEditStable: (UIMessage) -> Unit = remember {
                    { msg -> latestOnEditMessage(msg) }
                }
                val onQuoteStable: (String) -> Unit = remember(inputState) {
                    { quote ->
                        if (quote.isNotEmpty()) {
                            val current = inputState.textContent.text.toString()
                            if (current.isBlank()) {
                                inputState.setMessageText(quote)
                            } else {
                                inputState.appendText("\n\n$quote")
                            }
                        }
                    }
                }
                val onForkMessageStable: (UIMessage) -> Unit = remember(scope, vm, navController, toaster, resourceContext) {
                    { msg ->
                        scope.launch {
                            try {
                                val fork = vm.forkMessage(message = msg)
                                navigateToChatPage(navController, chatId = fork.id)
                            } catch (error: kotlinx.coroutines.CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                toaster.show(
                                    error.message ?: resourceContext.getString(R.string.error_title_operation),
                                    type = ToastType.Error,
                                )
                            }
                        }
                    }
                }
                val onDeleteStable: (UIMessage) -> Unit = remember(vm) {
                    { msg ->
                        if (latestLoading) {
                            vm.showDeleteBlockedWhileGeneratingError()
                        } else {
                            vm.deleteMessage(msg)
                        }
                    }
                }
                val onUpdateMessageStable: (MessageNode) -> Unit = remember(vm) {
                    { newNode -> vm.selectMessageNode(newNode.id, newNode.selectIndex) }
                }
                val onJumpToMessageStable: (Int) -> Unit = remember(scope, chatListState) {
                    { index ->
                        latestOnExitPreview()
                        scope.launch {
                            val listIndex = latestChatTimelinePlan.lazyIndexForMessage(index)
                                ?: return@launch
                            chatListState.animateScrollToItem(listIndex)
                        }
                    }
                }
                val onToolApprovalStable: (String, Boolean, String) -> Unit = remember(vm) {
                    { toolCallId, approved, reason ->
                        vm.handleToolApproval(toolCallId, approved, reason)
                    }
                }
                val onToolAnswerStable: (String, String) -> Unit = remember(vm) {
                    { toolCallId, answer ->
                        vm.handleToolAnswer(toolCallId, answer)
                    }
                }
                val onOpenWorkspaceFileStable: (String) -> Unit = remember {
                    { path -> latestOnPreviewWorkspaceFile(path) }
                }
                val onToggleFavoriteStable: (MessageNode) -> Unit = remember(vm) {
                    { node -> vm.toggleMessageFavorite(node) }
                }
                val onGenerativeWidgetActionStable: (String) -> Unit = remember(inputActions) {
                    { instruction -> inputActions.sendWidgetAction(instruction) }
                }
                val onGenUiEventSubmitStable: (String, String) -> Boolean = remember(inputActions) {
                    { summaryText, eventJson -> inputActions.sendGenUiEvent(summaryText, eventJson) }
                }
                val onMiniAppModifyStable: (String) -> Boolean = remember(inputActions) {
                    inputActions::sendSuggestion
                }
                val onLoadOlderTimelineStable: suspend () -> Unit = remember(vm) {
                    { vm.loadOlderTimelinePage() }
                }
                val onEnsureTimelineLoadedStable: suspend () -> Conversation = remember(vm) {
                    { vm.ensureTimelineLoaded() }
                }
                val manager = koinInject<VoiceCallSessionManager>()
                val activeDigests by manager.activeDigests.collectAsStateWithLifecycle()
                val retryDigest: (UIMessageAnnotation.VoiceCallSummary) -> Unit = remember(manager, conversationId, agentDisplayName) {
                    { manager.retryDigest(conversationId, it, agentDisplayName) }
                }
                CompositionLocalProvider(
                    LocalActiveVoiceDigests provides activeDigests,
                    LocalRetryVoiceDigest provides retryDigest,
                    LocalOpenVoiceCallDetail provides onOpenVoiceCallDetailStable,
                    app.amber.feature.ui.components.message.LocalGenUiEventSubmitter provides onGenUiEventSubmitStable,
                ) {
                ChatList(
                    innerPadding = innerPadding,
                    imeController = imeController,
                    floatingTopContentPadding = floatingTopContentPadding,
                    conversation = timelineConversation,
                    timelineLoadState = timelineLoadState,
                    contextCompacts = contextCompacts,
                    activeCompactBoundary = activeCompactBoundary,
                    compactLifecycleState = compactLifecycleState,
                    isCompacting = isCompacting,
                    streamingSummary = streamingSummary,
                    state = chatListState,
                    loading = loading,
                    inlineStatusActive = inlineStatusActive,
                    processingStatus = processingStatus,
                    processingStatusProvider = processingStatusProvider,
                    previewMode = previewMode,
                    settings = setting,
                    errors = errors,
                    globalErrors = globalErrors,
                    onDismissError = onDismissError,
                    onClearAllErrors = onClearAllErrors,
                    onRegenerate = onRegenerateStable,
                    onEdit = onEditStable,
                    onQuote = onQuoteStable,
                    onForkMessage = onForkMessageStable,
                    onDelete = onDeleteStable,
                    onUpdateMessage = onUpdateMessageStable,
                    onJumpToMessage = onJumpToMessageStable,
                    onToolApproval = onToolApprovalStable,
                    onToolAnswer = onToolAnswerStable,
                    onOpenWorkspaceFile = onOpenWorkspaceFileStable,
                    onSaveToWorkspace = onSaveToWorkspace,
                    onToggleFavorite = onToggleFavoriteStable,
                    onGenerativeWidgetAction = onGenerativeWidgetActionStable,
                    onMiniAppModify = onMiniAppModifyStable,
                    onLoadOlderTimeline = onLoadOlderTimelineStable,
                    onEnsureTimelineLoaded = onEnsureTimelineLoadedStable,
                    chatTimelinePlan = chatTimelinePlan,
                )
                }
                selectedCall?.let { selected ->
                    val summary = timelineConversation.currentMessages.asReversed()
                        .firstNotNullOfOrNull { it.voiceCallSummary?.takeIf { summary -> summary.callId == selected.callId } }
                        ?: selected
                    var lines by remember(conversationId, summary.callId) { mutableStateOf<List<VoiceCallTranscriptLine>?>(null) }
                    LaunchedEffect(conversationId, summary.callId) {
                        try {
                            lines = loadVoiceCallTranscript(summary, vm::loadFullConversation)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            selectedCall = null
                            toaster.show("无法读取通话记录", type = ToastType.Error)
                        }
                    }
                    VoiceCallTranscriptSheet(
                        summary = summary,
                        transcriptLines = lines,
                        activeDigests = activeDigests,
                        onRetry = { retryDigest(summary) },
                        agentDisplayName = agentDisplayName,
                        onDismiss = { selectedCall = null },
                    )
                }
                if (!hasMessages) {
                    SideEffect { ChatPerfTrace.onEmptyHeroComposed() }
                    if (loading) {
                        val chatTheme = LocalChatTheme.current
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding),
                            contentAlignment = Alignment.Center,
                        ) {
                            androidx.compose.material3.CircularProgressIndicator(
                                color = chatTheme.accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                }
            }  // end timeline fade Box
            }  // end first-draw Box
        }  // end if (!initialized) else branch (ChatList + hero)
    }
}
