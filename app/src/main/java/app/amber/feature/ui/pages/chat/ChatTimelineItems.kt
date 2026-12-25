package app.amber.feature.ui.pages.chat

import app.amber.core.settings.ReplyDeliveryMode
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import app.amber.feature.ui.components.richtext.ImmediateStreamingPresentationHandover
import app.amber.feature.ui.components.richtext.LocalStreamingPresentationHandover
import app.amber.feature.ui.components.richtext.LocalStreamingTextVisualActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.core.context.CompactLifecycleState
import app.amber.core.settings.Settings
import app.amber.core.settings.findModelById
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.service.ConversationTimelineLoadState
import app.amber.core.service.PendingUserMessage
import app.amber.feature.ui.components.message.ChatMessage
import app.amber.feature.ui.components.message.ChatMessageVirtualItemContent
import app.amber.feature.ui.components.message.LocalGenUiMedia
import app.amber.feature.ui.components.message.GenUiTurnImages
import app.amber.feature.ui.components.message.ProcessScreenshotCard
import app.amber.feature.ui.components.message.groupMessageParts
import app.amber.feature.ui.components.message.hasVisibleChatMessageContent
import app.amber.feature.ui.components.ui.ListSelectableItem
import app.amber.feature.ui.utils.AmberTraceSection
import app.amber.feature.ui.utils.ChatPerfNodeProbes
import app.amber.core.utils.ChatSendTransitionTracker
import kotlin.uuid.Uuid
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.State
import app.amber.feature.ui.components.message.ThemeTryOnCardTarget
import app.amber.feature.ui.pages.proactive.TimelineProactiveCardItem

// iMessage-style send entrance: the just-sent user bubble springs up from the
// input bar's direction into its slot. The distance approximates the visual
// gap between the input field and where the bubble lands (above the bottom
// padding + tail reserve).
internal val SendEntranceSlideDistance = 84.dp
internal val PersonalAgentAssistantToUserSpacing = 20.dp
internal val PersonalAgentUserToAssistantSpacing = 16.dp

/**
 * Resolves the vertical spacing below a timeline message entry.
 *
 * In Personal Agent mode, speaker/turn transitions breathe slightly wider than
 * intra-turn spacing (Assistant -> next User = 20dp; User -> next Assistant or
 * post-send waiting indicator = 16dp). When a streaming segmented assistant node
 * has not yet committed any visible block, its outer spacing collapses to 0dp so
 * it cannot push the waiting indicator / persona header downward.
 */
internal fun resolveTimelineMessageBottomSpacing(
    currentRole: MessageRole,
    nextRole: MessageRole?,
    hasVisibleContent: Boolean = true,
): Dp {
    if (!hasVisibleContent) return 0.dp
    return when {
        currentRole == MessageRole.ASSISTANT && nextRole == MessageRole.USER ->
            PersonalAgentAssistantToUserSpacing
        currentRole == MessageRole.USER && (nextRole == MessageRole.ASSISTANT || nextRole == null) ->
            PersonalAgentUserToAssistantSpacing
        else -> TimelineItemSpacing
    }
}

internal fun ChatTimelineEntry.lazyItemKey(
    conversationId: Uuid,
    postSendState: PostSendTimelineState,
    pendingMessages: List<PendingUserMessage>,
    tailCompactItemKey: String,
): Any = when (this) {
    ChatTimelineEntry.HistoryLoading -> HistoryLoadingItemKey
    is ChatTimelineEntry.PostSendHiddenAssistant -> node.id
    is ChatTimelineEntry.Message -> node.id
    is ChatTimelineEntry.ProcessScreenshots -> "process-screenshots:${group.runKey}"
    is ChatTimelineEntry.VirtualMessage -> "${node.id}:${item.keySuffix}"
    ChatTimelineEntry.PostSendWaitingAssistant ->
        "post-send-waiting-${postSendState.sentUserMessageId ?: conversationId}"
    is ChatTimelineEntry.Pending -> "pending-${pendingMessages[pendingIndex].id}"
    ChatTimelineEntry.TailCompactMarkers -> tailCompactItemKey
    is ChatTimelineEntry.ProactiveCard -> "proactive:${card.eventId}"
    ChatTimelineEntry.TimelineTail -> TimelineTailKey
}

internal fun ChatTimelineEntry.lazyContentType(): String = when (this) {
    ChatTimelineEntry.HistoryLoading -> "history-loading"
    is ChatTimelineEntry.PostSendHiddenAssistant -> "post-send-hidden-assistant"
    is ChatTimelineEntry.Message -> "message-${node.currentMessage.role}"
    is ChatTimelineEntry.ProcessScreenshots -> "process-screenshots"
    is ChatTimelineEntry.VirtualMessage ->
        "message-${node.currentMessage.role}-virtual-${item.keySuffix.substringBefore('-')}"
    ChatTimelineEntry.PostSendWaitingAssistant -> "post-send-waiting-assistant"
    is ChatTimelineEntry.Pending -> "pending"
    ChatTimelineEntry.TailCompactMarkers -> "compact-timeline-tail"
    is ChatTimelineEntry.ProactiveCard -> "proactive_card"
    ChatTimelineEntry.TimelineTail -> "timeline-tail"
}

internal class GenUiBranchReceiptsCache {
    private var previousJoinedHistory: List<MessageNode>? = null
    private var previousNodes: List<MessageNode>? = null
    private var cachedByAssistantIndex: Map<Int, List<app.amber.core.ai.generative.GenUiEventReceipt>> = emptyMap()

    fun resolve(nodes: List<MessageNode>): Map<Int, List<app.amber.core.ai.generative.GenUiEventReceipt>> {
        if (nodes.size <= 1) {
            previousJoinedHistory = null
            previousNodes = nodes
            cachedByAssistantIndex = emptyMap()
            return emptyMap()
        }
        // Fast path during assistant streaming: rememberMainTimelineConversation constructs
        // JoinedTimelineList(visibleHistory, listOfNotNull(last)) where `tail` holds the shared
        // immutable history prefix and `history` holds the single streaming tail node.
        if (nodes is JoinedTimelineList<MessageNode>) {
            val tailSlice = nodes.history
            val tailHasUser = tailSlice.any { it.currentMessage.role == MessageRole.USER }
            if (!tailHasUser && nodes.tail === previousJoinedHistory) {
                return cachedByAssistantIndex
            }
            previousJoinedHistory = if (!tailHasUser) nodes.tail else null
        } else {
            previousJoinedHistory = null
        }
        val prior = previousNodes
        if (prior != null && prior.size == nodes.size) {
            var userNodesIdentical = true
            for (i in nodes.indices) {
                val curRole = nodes[i].currentMessage.role
                val prevRole = prior[i].currentMessage.role
                if (curRole == MessageRole.USER || prevRole == MessageRole.USER) {
                    if (nodes[i] !== prior[i]) {
                        userNodesIdentical = false
                        break
                    }
                }
            }
            if (userNodesIdentical) {
                previousNodes = nodes
                return cachedByAssistantIndex
            }
        }
        previousNodes = nodes
        // Single backward pass: collect receipts from later USER nodes in chronological order.
        val suffixReceiptsReversed = ArrayList<app.amber.core.ai.generative.GenUiEventReceipt>()
        var result: HashMap<Int, List<app.amber.core.ai.generative.GenUiEventReceipt>>? = null
        for (i in nodes.lastIndex downTo 0) {
            val msg = nodes[i].currentMessage
            if (msg.role == MessageRole.ASSISTANT) {
                if (suffixReceiptsReversed.isNotEmpty()) {
                    val map = result ?: HashMap<Int, List<app.amber.core.ai.generative.GenUiEventReceipt>>().also { result = it }
                    map[i] = suffixReceiptsReversed.asReversed().toList()
                }
            } else if (msg.role == MessageRole.USER) {
                val receipts = app.amber.core.ai.generative.GenUiAndroidRuntime.eventReceipts(msg)
                if (receipts.isNotEmpty()) {
                    for (rIdx in receipts.lastIndex downTo 0) {
                        suffixReceiptsReversed.add(receipts[rIdx])
                    }
                }
            }
        }
        val resolved = result ?: emptyMap()
        cachedByAssistantIndex = resolved
        return resolved
    }
}

internal fun LazyListScope.chatTimelineItems(
    conversation: Conversation,
    chatTimelinePlan: ChatTimelinePlan,
    timelineLoadState: ConversationTimelineLoadState,
    pendingUserMessagesState: State<List<PendingUserMessage>>,
    compactLifecycleState: CompactLifecycleState,
    compaction: TimelineCompactionPresentation,
    selection: TimelineSelectionState,
    state: LazyListState,
    bottomPinBufferPx: Int,
    drainAmortizeGrace: Boolean,
    tailIndicatorReserveVisible: Boolean,
    tailIndicatorDotVisible: Boolean,
    processingStatus: String?,
    processingStatusProvider: (() -> String?)? = null,
    agentDisplayName: String? = null,
    settings: Settings,
    themeTryOnCardTarget: ThemeTryOnCardTarget?,
    genUiBranchReceiptsByIndex: Map<Int, List<app.amber.core.ai.generative.GenUiEventReceipt>> = emptyMap(),
    latestMessageNodesState: State<List<MessageNode>>? = null,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onQuote: (String) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onToggleFavorite: ((MessageNode) -> Unit)?,
    onSaveToWorkspace: ((UIMessage) -> Unit)?,
    onToolApproval: ((String, Boolean, String) -> Unit)?,
    onToolAnswer: ((String, String) -> Unit)?,
    onOpenWorkspaceFile: ((String) -> Unit)?,
    onGenerativeWidgetAction: (String) -> Unit,
    onMiniAppModify: (String) -> Boolean,
    onCancelPendingMessage: (String) -> Unit,
    onOpenQueue: () -> Unit,
    onShareThrough: (Int) -> Unit,
) {
    val currentPendingUserMessages by pendingUserMessagesState
    val conversationUuid = conversation.id
    val conversationId = conversationUuid.toString()
    val lastMessageIndex = conversation.messageNodes.lastIndex
    val postSendState = chatTimelinePlan.postSendState
    val timelineLoading = chatTimelinePlan.timelineLoading
    val chatRegexes = settings.regexes
    val hasTailCompletedCompactMarkers =
        compaction.completedMarkersByTimelineEndIndex[compaction.tailTimelineEndIndex].orEmpty().isNotEmpty()
    val hasTailLifecycleCompletedCompactMarker =
        compaction.lifecycleCompletedTimelineEndIndex == compaction.tailTimelineEndIndex
    val hasTailActiveCompactMarker =
        compaction.activeCompactTimelineEndIndex == compaction.tailTimelineEndIndex
    val timelineEntries = chatTimelinePlan.entries
    items(
        count = timelineEntries.size,
        key = { planIndex ->
            timelineEntries[planIndex].lazyItemKey(
                conversationUuid, postSendState, currentPendingUserMessages, compaction.tailCompactItemKey,
            )
        },
        contentType = { planIndex -> timelineEntries[planIndex].lazyContentType() },
    ) { planIndex ->
        val entry = timelineEntries[planIndex]
        when (entry) {
            ChatTimelineEntry.HistoryLoading -> {
                TimelineHistoryLoadingIndicator(
                    prefetching = timelineLoadState.prefetchingOlder,
                    loadedNodeCount = timelineLoadState.loadedNodeCount,
                    totalNodeCount = timelineLoadState.totalNodeCount,
                    modifier = Modifier.padding(bottom = TimelineItemSpacing),
                )
            }

            is ChatTimelineEntry.PostSendHiddenAssistant -> {
                // Defensive zero-size placeholder: the plan counts
                // this entry, and under reversed emission every
                // older message would come after it — skipping the
                // item would misalign lazyItemMessageIndexes with
                // real lazy indexes. (Currently unreachable: the
                // hidden tail assistant is always protected as a
                // single item, see tailAssistantMessageIndexes.)
                Spacer(Modifier.fillMaxWidth())
            }

            is ChatTimelineEntry.Message -> {
                val index = entry.messageIndex
                val node = entry.node
                val isLastMessage = index == lastMessageIndex
                val isLoadingMessage = timelineLoading && isLastMessage
                val nextMessageRole = conversation.messageNodes.getOrNull(index + 1)?.currentMessage?.role
                val groupedParts = remember(node.currentMessage.parts, entry.processScreenshotPolicy) {
                    node.currentMessage.parts.groupMessageParts(entry.processScreenshotPolicy)
                }
                val isPendingEmptyAssistantShell = isLastMessage &&
                    node.currentMessage.role == MessageRole.ASSISTANT &&
                    postSendState.waitingForAssistantContent
                val effectiveVisibilityLoading = isLoadingMessage || isPendingEmptyAssistantShell
                val hasVisibleMessageContent = if (node.currentMessage.role == MessageRole.ASSISTANT &&
                    (effectiveVisibilityLoading ||
                        settings.displaySetting.replyDeliveryMode == ReplyDeliveryMode.SEGMENTED_BLOCKS)
                ) {
                    remember(
                        node.currentMessage.parts,
                        node.currentMessage.role,
                        effectiveVisibilityLoading,
                        settings.displaySetting.replyDeliveryMode,
                        chatRegexes,
                        entry.processScreenshotPolicy,
                        groupedParts,
                    ) {
                        node.currentMessage.parts.hasVisibleChatMessageContent(
                            role = node.currentMessage.role,
                            loading = effectiveVisibilityLoading,
                            replyDeliveryMode = settings.displaySetting.replyDeliveryMode,
                            regexes = chatRegexes,
                            processScreenshotPolicy = entry.processScreenshotPolicy,
                            precomputedGroupedParts = groupedParts,
                        )
                    }
                } else {
                    true
                }
                val itemBottomSpacing = resolveTimelineMessageBottomSpacing(
                    currentRole = node.currentMessage.role,
                    nextRole = nextMessageRole,
                    hasVisibleContent = hasVisibleMessageContent,
                )
                val isPreCompacted = compaction.visualCompactedTimelineEndIndex?.let { index <= it } == true
                // iMessage-style send entrance: the just-sent user
                // bubble springs up from the input bar's direction.
                // The claim is one-shot and windowed (see tracker),
                // and only the freshly landed tail can take it —
                // scroll-backs re-composing old user items never
                // re-animate.
                val playSendEntrance = node.currentMessage.role == MessageRole.USER &&
                    index >= lastMessageIndex - 1 &&
                    remember(node.id) {
                        ChatSendTransitionTracker.consumeSendEntrance(conversationId)
                    }
                // The timeline owns the streaming -> settled renderer handover:
                // it alone knows whether the reader is pinned or this message is
                // visible (see streamingSettleAllowed).
                val streamingHandover = if (node.currentMessage.role == MessageRole.ASSISTANT) {
                    remember(state, node.id, bottomPinBufferPx) {
                        TimelineStreamingHandover(state, node.id, bottomPinBufferPx)
                    }
                } else null
                // Also latched from loading: the frame where loading ends precedes both
                // drainAmortizeGrace and the block's awaiting report, and the final
                // coalesced chunk lands exactly then. Dropping the hold for that frame
                // recreates its node and loses the growth delta.
                val handoverReadingHold = rememberHandoverReadingHold(
                    isLoadingMessage || streamingHandover?.awaiting == true,
                )
                Column(
                    modifier = Modifier
                        .then(
                            // One stable hold node for the last message's whole
                            // lifetime. Coil decode and latex layout land after
                            // loading/awaiting/grace drop; tearing the node down
                            // then zeros lastHeight and the older reading token
                            // can leave composition (392288d7
                            // productionVisibleReply, 1/3 runs).
                            if (isLastMessage || handoverReadingHold) {
                                Modifier.streamingTailLayout(
                                    state, planIndex, bottomPinBufferPx,
                                    animate = isLoadingMessage,
                                    itemKey = node.id,
                                )
                            } else {
                                Modifier
                            }
                        )
                        .padding(bottom = itemBottomSpacing)
                ) {
                    TimelineCompactMarkers(
                        timelineEndIndex = index - 1,
                        completedMarkersByTimelineEndIndex = compaction.completedMarkersByTimelineEndIndex,
                        lifecycleCompletedTimelineEndIndex = compaction.lifecycleCompletedTimelineEndIndex,
                        compactLifecycleState = compactLifecycleState,
                        activeCompactTimelineEndIndex = compaction.activeCompactTimelineEndIndex,
                        activeCompactStreamingSummary = compaction.activeCompactStreamingSummary,
                        modifier = Modifier.padding(bottom = TimelineItemSpacing),
                    )
                    val onSelectChangeForNode: (Any) -> Unit = remember(selection, node.id) {
                        { selection.toggle(node.id) }
                    }
                    ListSelectableItem(
                        modifier = (if (isPreCompacted) Modifier.alpha(0.4f) else Modifier)
                            .then(sendEntranceModifier(play = playSendEntrance))
                            .timelineHighlight(node.id),
                        key = node.id,
                        onSelectChange = onSelectChangeForNode,
                        selectedKeys = selection.selectedItems,
                        enabled = selection.selecting,
                    ) {
                        val messageModel = remember(
                            node.currentMessage.modelId,
                            node.currentMessage.role,
                            isLoadingMessage,
                            settings.providers,
                            settings.chatModelId,
                        ) {
                            node.currentMessage.modelId?.let { settings.findModelById(it) }
                                ?: if (isLoadingMessage && node.currentMessage.role == MessageRole.ASSISTANT) {
                                    settings.getCurrentChatModel()
                                } else {
                                    null
                                }
                        }
                        val visualActivity = remember(node.id, chatTimelinePlan.visualActivityCache) {
                            { active: Boolean -> chatTimelinePlan.visualActivityCache?.noteVisualActivity(node.id, active); Unit }
                        }
                        val onRegenerateRow = remember(node, onRegenerate) { { onRegenerate(node.currentMessage) } }
                        val onEditRow = remember(node, onEdit) { { onEdit(node.currentMessage) } }
                        val onForkRow = remember(node, onForkMessage) { { onForkMessage(node.currentMessage) } }
                        val onDeleteRow = remember(node, onDelete) { { onDelete(node.currentMessage) } }
                        val onShareRow = remember(index, onShareThrough) { { onShareThrough(index) } }
                        val onToggleFavoriteRow = remember(node, onToggleFavorite) {
                            { onToggleFavorite?.invoke(node); Unit }
                        }
                        val streamingFrontendHint = if (isLastMessage && isLoadingMessage && node.currentMessage.role == MessageRole.ASSISTANT) {
                            val precedingUserMessage = run {
                                var found: UIMessage? = null
                                for (priorIdx in (index - 1) downTo 0) {
                                    val candidate = conversation.messageNodes[priorIdx].currentMessage
                                    if (candidate.role == MessageRole.USER) {
                                        found = candidate
                                        break
                                    }
                                }
                                found
                            }
                            if (precedingUserMessage != null) {
                                remember(
                                    precedingUserMessage,
                                    settings.agentRuntime.generativeUi,
                                    settings.agentRuntime.miniApp.enabled,
                                ) {
                                    app.amber.core.ai.generative.StreamingFrontendArtifact.inferHint(
                                        messages = listOf(precedingUserMessage),
                                        generativeUiSetting = settings.agentRuntime.generativeUi,
                                        miniAppEnabled = settings.agentRuntime.miniApp.enabled,
                                    )
                                }
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                        val genUiBranchReceipts = if (node.currentMessage.role == MessageRole.ASSISTANT) {
                            genUiBranchReceiptsByIndex[index] ?: emptyList()
                        } else {
                            emptyList()
                        }
                        val genUiMediaProvider = remember(conversationId, index, latestMessageNodesState) {
                            {
                                val nodesSnapshot = latestMessageNodesState?.value ?: conversation.messageNodes
                                GenUiTurnImages.current(conversationId, index) { nodesSnapshot[it].currentMessage }
                            }
                        }
                        CompositionLocalProvider(
                            LocalGenUiMedia provides genUiMediaProvider,
                            LocalStreamingTextVisualActivity provides visualActivity,
                            LocalStreamingPresentationHandover provides
                                (streamingHandover ?: ImmediateStreamingPresentationHandover),
                            app.amber.feature.ui.components.message.LocalStreamingFrontendHint provides streamingFrontendHint,
                            app.amber.feature.ui.components.message.LocalGenUiBranchReceipts provides genUiBranchReceipts,
                        ) {
                        AmberTraceSection("Amber item message-${node.currentMessage.role.name.lowercase()}") {
                        ChatPerfNodeProbes(node.id.toString()) {
                        ChatMessage(
                            node = node,
                            model = messageModel,
                            regexes = chatRegexes,
                            loading = isLoadingMessage,
                            timelineLoading = timelineLoading,
                            onRegenerate = onRegenerateRow,
                            onEdit = onEditRow,
                            onQuote = onQuote,
                            onFork = onForkRow,
                            onDelete = onDeleteRow,
                            onShare = onShareRow,
                            onUpdate = onUpdateMessage,
                            isFavorite = node.isFavorite,
                            onToggleFavorite = onToggleFavoriteRow,
                            onSaveToWorkspace = onSaveToWorkspace,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onOpenWorkspaceFile = onOpenWorkspaceFile,
                            themeTryOnCardTarget = themeTryOnCardTarget,
                            onGenerativeWidgetAction = onGenerativeWidgetAction,
                            onMiniAppModify = onMiniAppModify,
                            lastMessage = isLastMessage,
                            processScreenshotPolicy = entry.processScreenshotPolicy,
                            precomputedGroupedParts = groupedParts,
                            precomputedHasVisibleContent = if (node.currentMessage.role == MessageRole.ASSISTANT &&
                                (!isPendingEmptyAssistantShell || isLoadingMessage) &&
                                (isLoadingMessage || settings.displaySetting.replyDeliveryMode == ReplyDeliveryMode.SEGMENTED_BLOCKS)
                            ) {
                                hasVisibleMessageContent
                            } else {
                                null
                            },
                        )
                        }
                        }
                        }
                    }
                }
            }

            is ChatTimelineEntry.ProcessScreenshots -> {
                val index = entry.messageIndex
                val nextEntry = chatTimelinePlan.entries.getOrNull(planIndex - 1)
                val nextRole = when (nextEntry) {
                    is ChatTimelineEntry.Message -> nextEntry.node.currentMessage.role
                    is ChatTimelineEntry.VirtualMessage -> nextEntry.node.currentMessage.role
                    is ChatTimelineEntry.ProcessScreenshots -> MessageRole.ASSISTANT
                    else -> conversation.messageNodes.getOrNull(index + 1)?.currentMessage?.role
                }
                val itemBottomSpacing = resolveTimelineMessageBottomSpacing(
                    currentRole = MessageRole.ASSISTANT,
                    nextRole = nextRole,
                    hasVisibleContent = true,
                )
                val isPreCompacted = compaction.visualCompactedTimelineEndIndex?.let { index <= it } == true
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = itemBottomSpacing),
                ) {
                    TimelineCompactMarkers(
                        timelineEndIndex = index - 1,
                        completedMarkersByTimelineEndIndex = compaction.completedMarkersByTimelineEndIndex,
                        lifecycleCompletedTimelineEndIndex = compaction.lifecycleCompletedTimelineEndIndex,
                        compactLifecycleState = compactLifecycleState,
                        activeCompactTimelineEndIndex = compaction.activeCompactTimelineEndIndex,
                        activeCompactStreamingSummary = compaction.activeCompactStreamingSummary,
                        modifier = Modifier.padding(bottom = TimelineItemSpacing),
                    )
                    ProcessScreenshotCard(
                        group = entry.group,
                        modifier = if (isPreCompacted) Modifier.alpha(0.4f) else Modifier,
                    )
                }
            }

            is ChatTimelineEntry.VirtualMessage -> {
                val index = entry.messageIndex
                val node = entry.node
                val virtualItem = entry.item
                val isLastMessage = index == lastMessageIndex
                val isLoadingMessage = timelineLoading && isLastMessage
                // In reversed emission the entry at planIndex - 1 is the
                // slice visually BELOW this one — a slice's bottom
                // padding separates it from that lower slice (padding
                // stays in visual coordinates under reverseLayout).
                // The reading-first slice (virtualIndex == 0) is
                // emitted last and shows the compact markers /
                // selection checkbox at visual top.
                val nextMessageRole = conversation.messageNodes.getOrNull(index + 1)?.currentMessage?.role
                val sliceBelowEntry = chatTimelinePlan.entries.getOrNull(planIndex - 1)
                val sliceBelow = (sliceBelowEntry as? ChatTimelineEntry.VirtualMessage)
                    ?.takeIf { it.messageIndex == index }
                val bottomPadding = when {
                    sliceBelow == null -> resolveTimelineMessageBottomSpacing(
                        currentRole = node.currentMessage.role,
                        nextRole = nextMessageRole,
                        hasVisibleContent = true,
                    )
                    sliceBelow.item.isAdjacentMarkdownChild(virtualItem) -> 0.dp
                    else -> TimelineMessageInnerSpacing
                }
                Column(
                    modifier = (if (isLastMessage && sliceBelow == null) {
                        Modifier.streamingTailLayout(
                            state, planIndex, bottomPinBufferPx, animate = false,
                            itemKey = "${node.id}:${virtualItem.keySuffix}", virtualSlice = true,
                        )
                    } else Modifier).padding(bottom = bottomPadding),
                ) {
                    if (entry.virtualIndex == 0) {
                        TimelineCompactMarkers(
                            timelineEndIndex = index - 1,
                            completedMarkersByTimelineEndIndex = compaction.completedMarkersByTimelineEndIndex,
                            lifecycleCompletedTimelineEndIndex = compaction.lifecycleCompletedTimelineEndIndex,
                            compactLifecycleState = compactLifecycleState,
                            activeCompactTimelineEndIndex = compaction.activeCompactTimelineEndIndex,
                            activeCompactStreamingSummary = compaction.activeCompactStreamingSummary,
                            modifier = Modifier.padding(bottom = TimelineItemSpacing),
                        )
                    }
                    val onSelectChangeForVirtualNode: (Any) -> Unit = remember(selection, node.id) {
                        { selection.toggle(node.id) }
                    }
                    TimelineSelectableMessageItem(
                        modifier = (if (compaction.visualCompactedTimelineEndIndex?.let { index <= it } == true) {
                            Modifier.alpha(0.4f)
                        } else {
                            Modifier
                        }).timelineHighlight(node.id, slice = true),
                        key = node.id,
                        onSelectChange = onSelectChangeForVirtualNode,
                        selectedKeys = selection.selectedItems,
                        enabled = selection.selecting,
                        showCheckbox = entry.virtualIndex == 0,
                    ) {
                        val messageModel = remember(
                            node.currentMessage.modelId,
                            node.currentMessage.role,
                            isLoadingMessage,
                            settings.providers,
                            settings.chatModelId,
                        ) {
                            node.currentMessage.modelId?.let { settings.findModelById(it) }
                                ?: if (isLoadingMessage && node.currentMessage.role == MessageRole.ASSISTANT) {
                                    settings.getCurrentChatModel()
                                } else {
                                    null
                                }
                        }
                        val onRegenerateVirtualRow = remember(node, onRegenerate) { { onRegenerate(node.currentMessage) } }
                        val onEditVirtualRow = remember(node, onEdit) { { onEdit(node.currentMessage) } }
                        val onForkVirtualRow = remember(node, onForkMessage) { { onForkMessage(node.currentMessage) } }
                        val onDeleteVirtualRow = remember(node, onDelete) { { onDelete(node.currentMessage) } }
                        val onShareVirtualRow = remember(index, onShareThrough) { { onShareThrough(index) } }
                        val onToggleFavoriteVirtualRow = remember(node, onToggleFavorite) {
                            { onToggleFavorite?.invoke(node); Unit }
                        }
                        val virtualGenUiMediaProvider = remember(conversationId, index, latestMessageNodesState) {
                            {
                                val nodesSnapshot = latestMessageNodesState?.value ?: conversation.messageNodes
                                GenUiTurnImages.current(conversationId, index) { nodesSnapshot[it].currentMessage }
                            }
                        }
                        CompositionLocalProvider(LocalGenUiMedia provides virtualGenUiMediaProvider) {
                            ChatMessageVirtualItemContent(
                                node = node,
                                item = virtualItem,
                                model = messageModel,
                                regexes = chatRegexes,
                                loading = isLoadingMessage,
                                onRegenerate = onRegenerateVirtualRow,
                                onEdit = onEditVirtualRow,
                                onQuote = onQuote,
                                onFork = onForkVirtualRow,
                                onDelete = onDeleteVirtualRow,
                                onShare = onShareVirtualRow,
                                onUpdate = onUpdateMessage,
                                isFavorite = node.isFavorite,
                                onToggleFavorite = onToggleFavoriteVirtualRow,
                                onSaveToWorkspace = onSaveToWorkspace,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                onOpenWorkspaceFile = onOpenWorkspaceFile,
                                themeTryOnCardTarget = themeTryOnCardTarget,
                                onGenerativeWidgetAction = onGenerativeWidgetAction,
                                onMiniAppModify = onMiniAppModify,
                                lastMessage = isLastMessage,
                            )
                        }
                    }
                }
            }

            ChatTimelineEntry.PostSendWaitingAssistant -> {
                val waitingAgentHeader = resolveWaitingIndicatorAgentName(
                    showModelName = settings.displaySetting.showModelName,
                    hasRenderedAssistantHeader = false,
                    agentDisplayName = agentDisplayName,
                )
                PostSendWaitingIndicator(
                    visible = true,
                    processingStatus = processingStatus,
                    processingStatusProvider = processingStatusProvider,
                    agentDisplayName = waitingAgentHeader,
                    modifier = Modifier.padding(bottom = TimelineItemSpacing),
                )
            }

            is ChatTimelineEntry.Pending -> {
                // Queued message bubbles have been replaced by live interjections; keep zero-height
                // placeholder only so legacy plan-index unit tests remain index-aligned.
                Spacer(Modifier.fillMaxWidth())
            }

            ChatTimelineEntry.TailCompactMarkers -> {
                if (
                    hasTailCompletedCompactMarkers ||
                    hasTailLifecycleCompletedCompactMarker ||
                    hasTailActiveCompactMarker
                ) {
                    TimelineCompactMarkers(
                        timelineEndIndex = compaction.tailTimelineEndIndex,
                        completedMarkersByTimelineEndIndex = compaction.completedMarkersByTimelineEndIndex,
                        lifecycleCompletedTimelineEndIndex = compaction.lifecycleCompletedTimelineEndIndex,
                        compactLifecycleState = compactLifecycleState,
                        activeCompactTimelineEndIndex = compaction.activeCompactTimelineEndIndex,
                        activeCompactStreamingSummary = compaction.activeCompactStreamingSummary,
                        modifier = Modifier.padding(bottom = TimelineItemSpacing),
                    )
                } else {
                    // Zero-size placeholder: the plan always counts
                    // this entry, so skipping the item would shift
                    // lazyItemMessageIndexes against real lazy indexes.
                    Spacer(Modifier.fillMaxWidth())
                }
            }

            is ChatTimelineEntry.ProactiveCard -> {
                TimelineProactiveCardItem(
                    card = entry.card,
                    conversationId = conversationId,
                    modifier = Modifier.padding(bottom = TimelineItemSpacing),
                )
            }

            ChatTimelineEntry.TimelineTail -> {
                val lastMessage = conversation.messageNodes.lastOrNull()?.currentMessage
                val lastMessageHasResolvedModel = remember(
                    lastMessage?.modelId,
                    lastMessage?.role,
                    timelineLoading,
                    settings.providers,
                    settings.chatModelId,
                ) {
                    if (lastMessage == null) {
                        false
                    } else {
                        val resolved = lastMessage.modelId?.let { settings.findModelById(it) }
                            ?: if (timelineLoading && lastMessage.role == MessageRole.ASSISTANT) {
                                settings.getCurrentChatModel()
                            } else {
                                null
                            }
                        resolved != null
                    }
                }
                val lastNodeHasAssistantHeader = hasRenderedAssistantMessageHeader(
                    lastMessage = lastMessage,
                    hasResolvedModel = lastMessageHasResolvedModel,
                    showModelName = settings.displaySetting.showModelName,
                    loading = timelineLoading,
                    replyDeliveryMode = settings.displaySetting.replyDeliveryMode,
                    regexes = chatRegexes,
                )
                val tailAgentHeader = resolveWaitingIndicatorAgentName(
                    showModelName = settings.displaySetting.showModelName,
                    hasRenderedAssistantHeader = lastNodeHasAssistantHeader,
                    agentDisplayName = agentDisplayName,
                )
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (tailIndicatorReserveVisible) {
                        TimelineTailWorkingIndicator(
                            processingStatus = processingStatus,
                            processingStatusProvider = processingStatusProvider,
                            visible = tailIndicatorDotVisible,
                            agentDisplayName = tailAgentHeader,
                            modifier = Modifier.padding(bottom = TimelineItemSpacing),
                        )
                    }
                    Spacer(
                        Modifier
                            .fillMaxWidth()
                            .height(ScrollBottomSpacerHeight)
                    )
                }
            }
        }
    }
}

/**
 * iMessage-style send entrance for the just-sent user bubble: a spring slide
 * up from the input bar's direction with a slight bottom-right-anchored scale.
 * Pure graphicsLayer — the item's layout slot is final from frame one, the
 * bubble just travels into it, so the surrounding timeline never reflows.
 */
@Composable
private fun sendEntranceModifier(play: Boolean): Modifier {
    if (!play) return Modifier
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = 0.8f,
                stiffness = Spring.StiffnessMediumLow,
            ),
        )
    }
    val slidePx = with(LocalDensity.current) { SendEntranceSlideDistance.toPx() }
    return Modifier.graphicsLayer {
        val eased = progress.value
        translationY = slidePx * (1f - eased)
        alpha = (0.4f + 0.6f * eased).coerceIn(0f, 1f)
        val scale = (0.96f + 0.04f * eased).coerceAtMost(1.01f)
        scaleX = scale
        scaleY = scale
        transformOrigin = TransformOrigin(0.92f, 1f)
    }
}
