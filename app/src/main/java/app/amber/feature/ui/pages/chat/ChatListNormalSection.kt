package app.amber.feature.ui.pages.chat

import app.amber.feature.ui.utils.ChatPerfCommandBridge
import app.amber.feature.ui.utils.ChatPerfTrace
import app.amber.feature.ui.utils.amberTraceMeasure
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import app.amber.ai.ui.UIMessage
import app.amber.agent.R
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ArrowDown
import app.amber.core.context.ActiveCompactBoundary
import app.amber.core.context.CompactLifecycleState
import app.amber.core.context.ConversationCompact
import app.amber.core.settings.Settings
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.service.ChatError
import app.amber.core.service.ConversationTimelineLoadState
import app.amber.core.service.PendingUserMessage
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.ui.components.message.resolveAgentPersonaDisplayName
import app.amber.feature.ui.components.message.resolveThemeTryOnCardTarget
import app.amber.feature.ui.components.ui.ErrorCardsDisplay
import app.amber.feature.ui.theme.ThemePackageManager
import android.os.Trace
import app.amber.agent.BuildConfig
import kotlin.math.roundToInt
import kotlin.uuid.Uuid
import org.koin.compose.koinInject

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatListNormal(
    innerPadding: PaddingValues,
    imeController: ChatImeInsetsController? = null,
    floatingTopContentPadding: androidx.compose.ui.unit.Dp = 0.dp,
    conversation: Conversation,
    timelineLoadState: ConversationTimelineLoadState,
    pendingUserMessages: List<PendingUserMessage>,
    contextCompacts: List<ConversationCompact>,
    activeCompactBoundary: ActiveCompactBoundary?,
    compactLifecycleState: CompactLifecycleState,
    isCompacting: Boolean,
    streamingSummary: String,
    state: LazyListState,
    loading: Boolean,
    inlineStatusActive: Boolean = loading,
    processingStatus: String? = null,
    processingStatusProvider: (() -> String?)? = null,
    settings: Settings,
    errors: List<ChatError>,
    globalErrors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onQuote: (String) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onCancelPendingMessage: (String) -> Unit = {},
    onOpenQueue: () -> Unit = {},
    onOpenWorkspaceFile: ((String) -> Unit)? = null,
    onGenerativeWidgetAction: (String) -> Unit = {},
    onMiniAppModify: (String) -> Boolean = { false },
    /** P3-02: 保存消息到 Workspace (由 flag 控制是否为 null). */
    onSaveToWorkspace: ((UIMessage) -> Unit)? = null,
    onLoadOlderTimeline: suspend () -> Unit = {},
    onEnsureTimelineLoaded: suspend () -> Conversation = { conversation },
    chatTimelinePlan: ChatTimelinePlan,
) {
    if (ChatPerfTrace.enabled) {
        val targetGeneration = ChatPerfTrace.targetGeneration()
        val targetLazyIndices = remember(chatTimelinePlan, conversation.messageNodes.size) {
            val messageIndex = conversation.messageNodes.lastIndex
            if (messageIndex < 0) {
                emptyList()
            } else {
                chatTimelinePlan.entries.mapIndexedNotNull { lazyIndex, entry ->
                    lazyIndex.takeIf { entry.messageIndex == messageIndex }
                }
            }
        }
        LaunchedEffect(state, conversation.id, targetLazyIndices, targetGeneration) {
            if (targetLazyIndices.isEmpty()) return@LaunchedEffect
            val targets = targetLazyIndices.toSet()
            snapshotFlow { state.layoutInfo }
                .distinctUntilChanged()
                .collect { info ->
                    // Any slice of the target message must really intersect the
                    // viewport; footer-only visibility still requires formatted
                    // body probes before a readable draw can be recorded.
                    val visible = info.visibleItemsInfo.any { item ->
                        item.index in targets &&
                            item.offset < info.viewportEndOffset &&
                            item.offset + item.size > info.viewportStartOffset
                    }
                    ChatPerfTrace.onTargetVisible(targetGeneration, visible)
                }
        }
    }
    if (ChatPerfTrace.enabled || BuildConfig.BUILD_TYPE == "perffixture") {
        LaunchedEffect(state) {
            snapshotFlow { state.isScrollInProgress }
                .collect { scrolling ->
                    if (scrolling) {
                        ChatPerfTrace.confirmInteraction("lazy-scroll")
                        ChatPerfCommandBridge.reportInteraction("swipe", "lazy-scroll")
                    }
                }
        }
    }
    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.beginSection("Amber ChatListNormal scaffold")
    val themePackageManager = koinInject<ThemePackageManager>()
    val agentSoulStore = koinInject<AgentSoulStore>()
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    val activeHostSource = LocalPersonalAgentStage.current?.dialogueRole?.let {
        when (it) {
            app.amber.feature.macgateway.GatewayEndpointRole.CLOUD -> "cloud"
            app.amber.feature.macgateway.GatewayEndpointRole.MAC -> "mac"
        }
    }
    val activeBotDisplayName = LocalPersonalAgentStage.current?.activeBotDisplayName
    val waitingAgentDisplayName = remember(activeBotDisplayName, soulState.isDefault, soulState.displayName, activeHostSource) {
        activeBotDisplayName?.takeIf { it.isNotBlank() }
            ?: resolveAgentPersonaDisplayName(soulState.isDefault, soulState.displayName, activeHostSource)
    }
    val activeThemeTryOn by themePackageManager.tryOn.collectAsState(initial = null)
    val themeTryOnCardTarget = if (activeThemeTryOn == null) {
        null
    } else {
        remember(
            conversation.messageNodes,
            activeThemeTryOn?.pkg?.id,
            activeThemeTryOn?.candidateDigest,
        ) {
            resolveThemeTryOnCardTarget(conversation.messageNodes, activeThemeTryOn)
        }
    }
    val genUiReceiptsCache = remember(conversation.id) { GenUiBranchReceiptsCache() }
    val genUiBranchReceiptsByIndex = genUiReceiptsCache.resolve(conversation.messageNodes)
    val latestMessageNodesState = rememberUpdatedState(conversation.messageNodes)
    val scope = rememberCoroutineScope()
    val pendingUserMessagesState = rememberUpdatedState(pendingUserMessages)
    val latestConversation by rememberUpdatedState(conversation)
    val compactInTimelineActive = isCompacting || compactLifecycleState.isActive
    val activeGeneration = loading || pendingUserMessages.isNotEmpty() || compactInTimelineActive
    val activeGenerationState = rememberUpdatedState(activeGeneration)
    val isRecentScrollState = remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val captureProgress = LocalScrollCaptureInProgress.current
    // "At the bottom" under reverseLayout means firstVisibleItemIndex == 0 with
    // only a hair of scroll offset — anything beyond this buffer means the user
    // has scrolled away from the tail and auto-follow must not yank them back.
    val bottomPinBufferPx = with(density) { 24.dp.toPx().roundToInt() }
    val sendTransitionSlidePx = with(density) { SendTransitionSlideDistance.roundToPx() }
    val latestMessage = conversation.messageNodes.lastOrNull()?.currentMessage
    val postSendState = chatTimelinePlan.postSendState
    val timelineLoading = chatTimelinePlan.timelineLoading
    val timelineBottomPadding = TimelineBottomSafetyPadding
    // When an empty assistant node has been inserted (assistantMessageIndex != null) while
    // waitingForAssistantContent is still true, PostSendWaitingAssistant is omitted from the
    // plan; hand off seamlessly to TimelineTail so the working indicator never disappears or jumps.
    // Also surface remote (Cloud/Mac) or local async task status when loading == false.
    val tailIndicatorLoading = resolveTimelineTailIndicatorLoading(
        timelineLoading = timelineLoading,
        loading = loading,
        waitingForAssistantContent = postSendState.waitingForAssistantContent,
        assistantMessageIndex = postSendState.assistantMessageIndex,
        inlineStatusActive = inlineStatusActive,
    )
    val tailPresentation = rememberTimelineTailPresentation(
        conversationId = conversation.id,
        latestMessageId = latestMessage?.id,
        timelineLoading = tailIndicatorLoading,
    )
    val sendStage = LocalChatSendStage.current
    ChatTimelineScrollEffects(
        conversation = conversation,
        pendingUserMessages = pendingUserMessages,
        activeGeneration = activeGeneration,
        timelineLoadState = timelineLoadState,
        chatTimelinePlan = chatTimelinePlan,
        chatRegexes = settings.regexes,
        state = state,
        innerPadding = innerPadding,
        settings = settings,
        onLoadOlderTimeline = onLoadOlderTimeline,
        onRecentScrollChanged = { isRecentScrollState.value = it },
        sendStage = sendStage,
    )

    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.beginSection("Amber chatlist compaction+selection")
    val selection = rememberTimelineSelectionState(conversation.id)
    val onShareThrough: (Int) -> Unit = remember(selection) {
        { index -> selection.shareThrough(latestConversation, index) }
    }
    val compaction = rememberTimelineCompactionPresentation(
        conversation, contextCompacts, compactLifecycleState, isCompacting, streamingSummary, state,
    )

    // 对话大小警告对话框
    val sizeInfo = rememberConversationSizeInfo(conversation)
    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.endSection()
    var showSizeWarningDialog by rememberSaveable(conversation.id) { mutableStateOf(true) }
    if (sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = { showSizeWarningDialog = false }
        )
    }

    // ChatPage owns the canvas; leave the timeline transparent so its texture
    // stays visible between opaque message/tool cards without changing their theme tokens.
    androidx.compose.runtime.CompositionLocalProvider(
        app.amber.feature.ui.context.LocalReasoningScrollAnchor provides
            app.amber.feature.ui.context.rememberReasoningScrollAnchor(state),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize(),
        ) {
            val sessionVisibility = remember(conversation.id) {
                MutableTransitionState(false).apply { targetState = true }
            }
            AnimatedVisibility(
                visibleState = sessionVisibility,
                modifier = Modifier.fillMaxSize(),
                enter = fadeIn(animationSpec = tween(140)) +
                    slideInVertically(
                        animationSpec = tween(140),
                        initialOffsetY = { -sendTransitionSlidePx },
                    ),
                exit = fadeOut(animationSpec = tween(80)),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Centred as padding rather than a narrower list, so the gutters still scroll.
                    val readingGutter = app.amber.feature.ui.adaptive.chatReadingGutter(
                        app.amber.feature.ui.adaptive.currentChatPaneWidth(),
                    )
                    // 可见窗口前后各预取若干条消息里的图片，滚入时直接命中内存缓存。
                    TimelineImagePrefetch(
                        listState = state,
                        plan = chatTimelinePlan,
                        messageNodes = conversation.messageNodes,
                        sessionId = conversation.id,
                    )
                    TimelineMarkdownPrefetch(
                        listState = state,
                        plan = chatTimelinePlan,
                        messageNodes = conversation.messageNodes,
                        regexes = settings.regexes,
                        sessionId = conversation.id,
                    )
                    val stagedMessageKey = sendStage?.stagedMessageKey
                    val stagedLazyTopIndex = if (stagedMessageKey == null) {
                        null
                    } else {
                        remember(
                            conversation.messageNodes,
                            chatTimelinePlan,
                            stagedMessageKey,
                        ) {
                            findStagedLazyTopIndex(
                                conversation = conversation,
                                timelinePlan = chatTimelinePlan,
                                stagedMessageKey = stagedMessageKey,
                            )
                        }
                    }
                    val keyboardController = LocalSoftwareKeyboardController.current
                    val imeInsets = WindowInsets.ime
                    val flingDecay = rememberSplineBasedDecay<Float>()
                    // 合并：1) 只收不弹（向下拖看历史时收起键盘，不因触底上滑把键盘带起来）；
                    // 2) 连续消耗 SendStage 剩余底部留白，扣完后平滑交还 LazyColumn 滚历史。
                    val timelineNestedScroll = remember(
                        sendStage,
                        keyboardController,
                        imeInsets,
                        density,
                        flingDecay,
                    ) {
                        createChatTimelineNestedScrollConnection(
                            sendStage = sendStage,
                            keyboardController = keyboardController,
                            imeBottomPx = { imeInsets.getBottom(density) },
                            flingDecay = flingDecay,
                        )
                    }
                    val effectiveTopPadding = TimelineTopPadding + floatingTopContentPadding
                    val timelineTopPaddingPx = with(density) { effectiveTopPadding.roundToPx() }
                    val timelineBaseBottomPaddingPx = with(density) { timelineBottomPadding.roundToPx() }
                    val bottomClearancePxProvider = remember(imeController) {
                        imeController?.let { controller -> controller::settledBottomClearancePx } ?: { 0 }
                    }
                    val timelineContentPadding = remember(
                        readingGutter,
                        effectiveTopPadding,
                        timelineBottomPadding,
                        density,
                        sendStage,
                        bottomClearancePxProvider,
                    ) {
                        SendStageContentPaddingValues(
                            start = TimelineHorizontalPadding + readingGutter,
                            top = effectiveTopPadding,
                            end = TimelineHorizontalPadding + readingGutter,
                            baseBottom = timelineBottomPadding,
                            density = density,
                            sendStage = sendStage,
                            bottomClearancePx = bottomClearancePxProvider,
                        )
                    }
                    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.beginSection("Amber chatlist lazy column")
                    // When hosted inside ChatImeStageLayout, LazyColumn keeps full-screen constraints
                    // and reads settled bottom clearance in contentPadding while its GPU layer tracks
                    // 120Hz IME frames; fallback path still defers Scaffold innerPadding to layout.
                    val verticalInnerPadding = remember(innerPadding) {
                        object : PaddingValues {
                            override fun calculateLeftPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = 0.dp
                            override fun calculateTopPadding() = innerPadding.calculateTopPadding()
                            override fun calculateRightPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = 0.dp
                            override fun calculateBottomPadding() = innerPadding.calculateBottomPadding()
                        }
                    }
                    LazyColumn(
                        state = state,
                        // 底部锚定列表：index 0 是视觉底部（最新内容），流式增长从锚定的
                        // start 边（屏幕底缘）原生向上展开，钉底跟随不需要任何滚动调用。
                        reverseLayout = true,
                        contentPadding = timelineContentPadding,
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                        modifier = Modifier
                            .testTag("chat-timeline-list")
                            .fillMaxSize()
                            .nestedScroll(timelineNestedScroll)
                            .then(
                                if (imeController != null) {
                                    Modifier.graphicsLayer {
                                        translationY = imeController.timelineTranslationYPx()
                                    }
                                } else {
                                    Modifier.padding(verticalInnerPadding)
                                },
                            )
                            .amberTraceMeasure("Amber Chat list measure")
                            .then(
                                if (ChatPerfTrace.enabled) {
                                    Modifier.onGloballyPositioned { coordinates ->
                                        if (coordinates.size.height > 0) {
                                            ChatPerfTrace.firstTimelineLayout()
                                        }
                                    }
                                } else {
                                    Modifier
                                },
                            )
                            .chatSendStageLayout(
                                listState = state,
                                sendStage = sendStage,
                                topPaddingPx = timelineTopPaddingPx,
                                baseBottomPaddingPx = timelineBaseBottomPaddingPx,
                                stagedLazyTopIndex = stagedLazyTopIndex,
                                bottomClearancePx = bottomClearancePxProvider,
                            ),
                    ) {
                        chatTimelineItems(
                            conversation = conversation,
                            chatTimelinePlan = chatTimelinePlan,
                            timelineLoadState = timelineLoadState,
                            pendingUserMessagesState = pendingUserMessagesState,
                            compactLifecycleState = compactLifecycleState,
                            compaction = compaction,
                            selection = selection,
                            state = state,
                            bottomPinBufferPx = bottomPinBufferPx,
                            drainAmortizeGrace = tailPresentation.drainAmortizeGrace,
                            tailIndicatorReserveVisible = tailPresentation.reserveVisible,
                            tailIndicatorDotVisible = tailPresentation.dotVisible,
                            processingStatus = processingStatus,
                            processingStatusProvider = processingStatusProvider,
                            agentDisplayName = waitingAgentDisplayName,
                            settings = settings,
                            themeTryOnCardTarget = themeTryOnCardTarget,
                            genUiBranchReceiptsByIndex = genUiBranchReceiptsByIndex,
                            latestMessageNodesState = latestMessageNodesState,
                            onRegenerate = onRegenerate,
                            onEdit = onEdit,
                            onQuote = onQuote,
                            onForkMessage = onForkMessage,
                            onDelete = onDelete,
                            onUpdateMessage = onUpdateMessage,
                            onToggleFavorite = onToggleFavorite,
                            onSaveToWorkspace = onSaveToWorkspace,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onOpenWorkspaceFile = onOpenWorkspaceFile,
                            onGenerativeWidgetAction = onGenerativeWidgetAction,
                            onMiniAppModify = onMiniAppModify,
                            onCancelPendingMessage = onCancelPendingMessage,
                            onOpenQueue = onOpenQueue,
                            onShareThrough = onShareThrough,
                        )
                    }
                    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.endSection()

                    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.beginSection("Amber chatlist overlays")
                    val bottomOverlayImeTranslate = if (imeController != null) {
                        Modifier.graphicsLayer {
                            translationY = -imeController.imeAboveNavPx()
                        }
                    } else {
                        Modifier
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(imeController?.restingInnerPadding ?: innerPadding),
                    ) {
                        if (compaction.showFloatingCompactMarker) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .then(bottomOverlayImeTranslate)
                                    .fillMaxWidth()
                                    .zIndex(4f)
                                    .padding(horizontal = TimelineHorizontalPadding, vertical = 8.dp),
                            ) {
                                ContextCompactInProgressMarker(
                                    streamingText = compaction.activeCompactStreamingSummary,
                                )
                            }
                        }

                        // P8-06/P8-07: 底部叠层——错误卡片（当前会话消息错误 + 全局 banner）
                        // 与「回到底部」按钮纵向排列互不遮挡；位于输入区（Scaffold bottomBar）
                        // 之上，不遮挡 Stop/输入区。
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .then(bottomOverlayImeTranslate)
                                .zIndex(5f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            // 错误消息卡片
                            ErrorCardsDisplay(
                                errors = errors,
                                globalErrors = globalErrors,
                                onDismissError = onDismissError,
                                onClearAllErrors = onClearAllErrors,
                            )
                            ChatBackToBottomHost(
                                state = state,
                                activeGenerationState = activeGenerationState,
                                bottomPinBufferPx = bottomPinBufferPx,
                                captureProgress = captureProgress,
                                scope = scope,
                                isRecentScrollState = isRecentScrollState,
                            )
                        }

                        ChatTimelineSelectionControls(
                            selection, conversation, timelineLoadState, scope, onEnsureTimelineLoaded,
                        )

                        // 消息快速跳转（隔离 isScrollInProgress 订阅，避免滚动起停重组整棵 ChatListNormal）
                        ChatMessageJumperHost(
                            isRecentScrollState = isRecentScrollState,
                            activeGenerationState = activeGenerationState,
                            showMessageJumperSetting = settings.displaySetting.showMessageJumper,
                            captureProgress = captureProgress,
                            onLeft = settings.displaySetting.messageJumperOnLeft,
                            scope = scope,
                            state = state,
                        )

                    }
                    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.endSection()
                }
            }
        }
    }
    if ((BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE)) Trace.endSection()
}

@Composable
private fun BoxScope.ChatMessageJumperHost(
    isRecentScrollState: State<Boolean>,
    activeGenerationState: State<Boolean>,
    showMessageJumperSetting: Boolean,
    captureProgress: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
    state: LazyListState,
) {
    val show by remember(
        isRecentScrollState,
        activeGenerationState,
        showMessageJumperSetting,
        captureProgress,
        state,
    ) {
        derivedStateOf {
            isRecentScrollState.value &&
                !state.isScrollInProgress &&
                !activeGenerationState.value &&
                showMessageJumperSetting &&
                !captureProgress
        }
    }
    MessageJumper(
        show = show,
        onLeft = onLeft,
        scope = scope,
        state = state,
    )
}

@Composable
private fun ChatBackToBottomHost(
    state: LazyListState,
    activeGenerationState: State<Boolean>,
    bottomPinBufferPx: Int,
    captureProgress: Boolean,
    scope: CoroutineScope,
    isRecentScrollState: androidx.compose.runtime.MutableState<Boolean>,
) {
    // P8-06: 隔离 firstVisibleItemIndex/ScrollOffset 订阅，避免跨越底部阈值时重组整棵 ChatListNormal。
    val visible by remember(state, activeGenerationState, bottomPinBufferPx, captureProgress) {
        derivedStateOf {
            !captureProgress &&
                activeGenerationState.value &&
                (
                    state.firstVisibleItemIndex != 0 ||
                        state.firstVisibleItemScrollOffset > bottomPinBufferPx
                    )
        }
    }
    BackToBottomButton(
        visible = visible,
        onClick = {
            scope.launch {
                state.animateScrollToItem(0)
                isRecentScrollState.value = false
            }
        },
    )
}

@Composable
private fun BackToBottomButton(
    visible: Boolean,
    onClick: () -> Unit,
) {
    val chatTheme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.padding(bottom = 12.dp),
        enter = fadeIn(animationSpec = tween(140)) +
        slideInVertically(animationSpec = tween(140), initialOffsetY = { it }),
        exit = fadeOut(animationSpec = tween(80)) +
        slideOutVertically(animationSpec = tween(80), targetOffsetY = { it }),
    ) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(50),
            color = chatTheme.surface,
            border = BorderStroke(width = 1.dp, color = chatTheme.surfaceEdge),
            shadowElevation = 8.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Lucide.ArrowDown,
                    contentDescription = null,
                    tint = chatTheme.inkSoft,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(R.string.chat_page_scroll_to_bottom),
                    style = MaterialTheme.typography.labelMedium,
                    color = chatTheme.ink,
                )
            }
        }
    }
}
