package app.amber.feature.ui.pages.chat

import app.amber.core.settings.ReplyDeliveryMode
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.flow.collect
import app.amber.agent.BuildConfig
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.core.model.AssistantRegex
import app.amber.core.utils.ChatSendTransitionTracker
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.ui.components.message.ChatMessageVirtualItem
import app.amber.feature.ui.components.message.MessageProcessScreenshotPolicy
import app.amber.feature.ui.components.message.ProcessScreenshotGroup
import app.amber.feature.ui.components.message.ProcessScreenshotTimelineProjection
import app.amber.feature.ui.components.message.buildProcessScreenshotTimelineProjection
import app.amber.feature.ui.utils.ChatPerfTrace
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.koin.core.context.GlobalContext
import java.util.Locale
import kotlin.uuid.Uuid

private const val CHAT_PERF_TAG = "AmberChatPerf"

@Composable
internal fun rememberChatTimelinePlan(
    conversation: Conversation,
    regexes: List<AssistantRegex>,
    showAssistantBubble: Boolean,
    loading: Boolean,
    activeGeneration: Boolean,
    hasHistoryLoadingItem: Boolean,
    pendingMessageCount: Int,
    listState: LazyListState? = null,
    replyDeliveryMode: ReplyDeliveryMode = ReplyDeliveryMode.LIVE_STREAMING,
): ChatTimelinePlan {
    val virtualItemCache = remember(conversation.id, replyDeliveryMode) {
        ChatVirtualItemCache(parseMissingMarkdownSynchronously = false, replyDeliveryMode = replyDeliveryMode)
    }
    LaunchedEffect(virtualItemCache) {
        snapshotFlow { virtualItemCache.preparationRequests }.collect {
            virtualItemCache.preparePendingMarkdown()
        }
    }
    val planReuseCache = remember(virtualItemCache) { ChatTimelinePlanReuseCache() }
    val postSendState = remember(conversation.id, conversation.messageNodes, activeGeneration) {
        buildPostSendTimelineState(conversation, activeGeneration)
    }
    val timelineLoading = loading && !postSendState.waitingForAssistantContent
    val lastNode = conversation.messageNodes.lastOrNull()
    if (timelineLoading && lastNode?.currentMessage?.role == MessageRole.ASSISTANT) {
        virtualItemCache.observeStreamingAssistant(lastNode.id)
    }
    val protectedStreamingNodeIds = virtualItemCache.protectedStreamingNodeIds()
    val loadingNodeId = lastNode?.id?.takeIf { timelineLoading }
    val updatedLoadingNodeId by rememberUpdatedState(loadingNodeId)
    LaunchedEffect(virtualItemCache, listState) {
        if (listState != null) snapshotFlow {
            val visibleItems = listState.layoutInfo.visibleItemsInfo
            val visibleIds = if (visibleItems.isEmpty()) {
                emptySet()
            } else {
                buildSet(visibleItems.size) {
                    for (item in visibleItems) {
                        val id = item.key as? Uuid
                        if (id != null) add(id)
                    }
                }
            }
            Triple(
                visibleIds,
                updatedLoadingNodeId,
                virtualItemCache.activeVisualNodeIds(),
            )
        }
            .distinctUntilChanged()
            .collect { (visibleIds, loadingId, _) ->
                if (visibleIds.isNotEmpty()) {
                    virtualItemCache.releaseCompletedOffscreen(visibleIds, loadingId)
                }
            }
    }
    val proactiveCards = rememberScopedProactiveCards(conversation.id.toString())
    return remember(
        conversation.messageNodes,
        regexes,
        showAssistantBubble,
        timelineLoading,
        hasHistoryLoadingItem,
        pendingMessageCount,
        postSendState,
        virtualItemCache,
        protectedStreamingNodeIds,
        virtualItemCache.preparedRevision,
        virtualItemCache.protectionRevision,
        proactiveCards,
    ) {
        measureChatTimelinePlan(
            messageCount = conversation.messageNodes.size,
            cache = virtualItemCache,
        ) {
            val plan = planReuseCache.build(
                conversation = conversation,
                assistant = regexes,
                showAssistantBubble = showAssistantBubble,
                timelineLoading = timelineLoading,
                hasHistoryLoadingItem = hasHistoryLoadingItem,
                pendingMessageCount = pendingMessageCount,
                postSendState = postSendState,
                virtualItemCache = virtualItemCache,
                protectedStreamingNodeIds = protectedStreamingNodeIds,
                proactiveCards = proactiveCards,
            )
            plan.copy(visualActivityCache = virtualItemCache)
        }
    }
}

/**
 * Pure scope check for cloud main-stage proactive card injection.
 * Returns the paired gateway ID only when [conversationId] matches the gateway's
 * persisted cloud main conversation ID.
 */
internal fun resolveCloudMainGatewayIdForProactiveCards(
    conversationId: String,
    pairedGatewayId: String?,
    peekCloudMainConversationId: (String) -> String?,
): String? {
    val gatewayId = pairedGatewayId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val cloudMainConversationId = peekCloudMainConversationId(gatewayId) ?: return null
    return gatewayId.takeIf { cloudMainConversationId == conversationId }
}

@Composable
private fun rememberScopedProactiveCards(conversationId: String): List<ProactiveCard> {
    val koin = remember { GlobalContext.getOrNull() } ?: return emptyList()
    val gatewayRepository = remember(koin) { koin.getOrNull<MacGatewayRepository>() } ?: return emptyList()
    val mainSessionStore = remember(koin) { koin.getOrNull<PersonalAgentMainSessionStore>() } ?: return emptyList()
    val proactiveRepository = remember(koin) { koin.getOrNull<CloudProactiveRepository>() } ?: return emptyList()

    val pairedConnectionFlow = remember(gatewayRepository) {
        gatewayRepository.state
            .map { it.connection }
            .distinctUntilChanged()
    }
    val pairedConnection by pairedConnectionFlow.collectAsStateWithLifecycle(
        initialValue = gatewayRepository.state.value.connection,
    )
    val pairedGatewayId = pairedConnection?.gatewayId
    val deviceId = pairedConnection?.deviceId
    val scopedGatewayId = remember(conversationId, pairedGatewayId, mainSessionStore) {
        val gatewayId = pairedGatewayId?.trim()?.takeIf { it.isNotEmpty() }
        if (gatewayId != null && conversationId == mainSessionStore.localMainConversationId()) {
            gatewayId
        } else {
            resolveCloudMainGatewayIdForProactiveCards(
                conversationId = conversationId,
                pairedGatewayId = pairedGatewayId,
                peekCloudMainConversationId = mainSessionStore::peekCloudMainConversationId,
            )
        }
    }
    val cardsFlow = remember(proactiveRepository, pairedGatewayId, deviceId, conversationId, scopedGatewayId) {
        if (pairedGatewayId != null && deviceId != null) {
            proactiveRepository.cards(pairedGatewayId, deviceId).map { cards ->
                cards.filter { it.belongsTo(conversationId, main = scopedGatewayId != null) }
            }
        } else {
            flowOf(emptyList())
        }
    }
    return key(pairedGatewayId, deviceId, conversationId) {
        val cards by cardsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        cards
    }
}

@Immutable
internal data class PostSendTimelineState(
    val sentUserMessageId: String?,
    val sentUserMessageIndex: Int?,
    val assistantMessageIndex: Int?,
    val hiddenAssistantMessageIndex: Int?,
    val waitingForAssistantContent: Boolean,
)

internal fun buildPostSendTimelineState(
    conversation: Conversation,
    activeGeneration: Boolean,
): PostSendTimelineState {
    val conversationId = conversation.id.toString()
    val latestMessage = conversation.messageNodes.lastOrNull()?.currentMessage
    val latestMessageId = latestMessage?.id?.toString()
    val latestIsPreSendTail = ChatSendTransitionTracker.isPreSendLatestMessage(
        conversationId = conversationId,
        messageId = latestMessageId,
    )
    val latestIsSentUserTail = latestMessage?.role == MessageRole.USER &&
        ChatSendTransitionTracker.isSentUserMessage(
            conversationId = conversationId,
            messageId = latestMessageId,
        )
    val tailWaitingForAssistant = activeGeneration && (latestIsPreSendTail || latestIsSentUserTail)
    val sentUserMessageId = ChatSendTransitionTracker.sentUserMessageId(conversationId)
    val sentUserMessageUuid = sentUserMessageId?.let { id ->
        // The old string comparison matched only the canonical spelling.
        runCatching { Uuid.parse(id) }.getOrNull()?.takeIf { it.toString() == id }
    }
    val sentUserMessageIndex = sentUserMessageUuid?.let { id ->
        conversation.messageNodes
            .indexOfLast { node -> node.currentMessage.id == id }
            .takeIf { it >= 0 }
    }
    val assistantMessageIndex = sentUserMessageIndex?.let { userIndex ->
        val assistantIndex = userIndex + 1
        val assistantNode = conversation.messageNodes.getOrNull(assistantIndex)
        assistantIndex.takeIf { assistantNode?.currentMessage?.role == MessageRole.ASSISTANT }
    }
    val assistantHasVisibleContent = assistantMessageIndex?.let { index ->
        conversation.messageNodes
            .getOrNull(index)
            ?.currentMessage
            ?.parts
            ?.hasVisibleTimelineContent() == true
    } == true
    val hiddenAssistantMessageIndex = assistantMessageIndex?.takeIf { index ->
        index == conversation.messageNodes.lastIndex && !assistantHasVisibleContent
    }
    val waitingForAssistantContent = activeGeneration &&
        sentUserMessageIndex != null &&
        !assistantHasVisibleContent &&
        (tailWaitingForAssistant || assistantMessageIndex != null)
    return PostSendTimelineState(
        sentUserMessageId = sentUserMessageId,
        sentUserMessageIndex = sentUserMessageIndex,
        assistantMessageIndex = assistantMessageIndex,
        hiddenAssistantMessageIndex = hiddenAssistantMessageIndex,
        waitingForAssistantContent = waitingForAssistantContent,
    )
}

@Immutable
internal data class ChatTimelinePlan(
    val entries: List<ChatTimelineEntry>,
    val lazyItemMessageIndexes: List<Int?>,
    private val lazyIndexByMessageIndex: Map<Int, Int>,
    val postSendState: PostSendTimelineState,
    val timelineLoading: Boolean,
    val visualActivityCache: ChatVirtualItemCache? = null,
) {
    fun messageIndexAt(lazyIndex: Int): Int? = lazyItemMessageIndexes.getOrNull(lazyIndex)

    /** Lazy index of a message's visual-bottom slice, for jump targets. */
    fun lazyIndexForMessage(messageIndex: Int): Int? = lazyIndexByMessageIndex[messageIndex]
}

@Immutable
internal sealed interface ChatTimelineEntry {
    val messageIndex: Int?

    @Immutable
    data object HistoryLoading : ChatTimelineEntry {
        override val messageIndex: Int? = null
    }

    @Immutable
    data class Message(
        override val messageIndex: Int,
        val node: MessageNode,
        val processScreenshotPolicy: MessageProcessScreenshotPolicy? = null,
    ) : ChatTimelineEntry

    @Immutable
    data class ProcessScreenshots(
        override val messageIndex: Int,
        val anchorNode: MessageNode,
        val group: ProcessScreenshotGroup,
    ) : ChatTimelineEntry

    @Immutable
    data class VirtualMessage(
        override val messageIndex: Int,
        val node: MessageNode,
        val item: ChatMessageVirtualItem,
        val virtualIndex: Int,
        val virtualCount: Int,
    ) : ChatTimelineEntry

    @Immutable
    data class PostSendHiddenAssistant(
        override val messageIndex: Int,
        val node: MessageNode,
    ) : ChatTimelineEntry

    @Immutable
    data object PostSendWaitingAssistant : ChatTimelineEntry {
        override val messageIndex: Int? = null
    }

    @Immutable
    data class Pending(val pendingIndex: Int) : ChatTimelineEntry {
        override val messageIndex: Int? = null
    }

    /**
     * Tail compact divider markers anchored at the newest message. Always
     * present in the plan so lazy indexes stay 1:1 with emitted items — the
     * section renders a zero-size placeholder when no markers apply. Reading
     * order places it directly below the newest message (between it and the
     * post-send waiting / pending entries).
     */
    @Immutable
    data object TailCompactMarkers : ChatTimelineEntry {
        override val messageIndex: Int? = null
    }

    @Immutable
    data class ProactiveCard(
        val card: app.amber.feature.macgateway.ProactiveCard,
    ) : ChatTimelineEntry {
        override val messageIndex: Int? = null
    }

    @Immutable
    data object TimelineTail : ChatTimelineEntry {
        override val messageIndex: Int? = null
    }
}

internal fun sortProactiveCardsForTimeline(proactiveCards: List<ProactiveCard>): List<ProactiveCard> {
    if (proactiveCards.isEmpty()) return emptyList()
    return proactiveCards.sortedWith(
        compareBy<ProactiveCard> { it.receivedAt }
            .thenBy { it.seq }
            .thenBy { it.eventId },
    )
}

internal fun buildChatTimelinePlan(
    conversation: Conversation,
    assistant: List<AssistantRegex>?,
    showAssistantBubble: Boolean,
    timelineLoading: Boolean,
    hasHistoryLoadingItem: Boolean,
    pendingMessageCount: Int,
    postSendState: PostSendTimelineState,
    virtualItemCache: ChatVirtualItemCache,
    protectedStreamingNodeIds: Set<Uuid> = emptySet(),
    reusedPrefix: ChatTimelinePrefix? = null,
    proactiveCards: List<ProactiveCard> = emptyList(),
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): ChatTimelinePlan {
    val regexes = assistant.orEmpty()
    // Built in reading order (oldest → newest, slices in reading order), then
    // reversed once at the end: the timeline LazyColumn uses reverseLayout, so
    // lazy index 0 must be the visual bottom (newest content). A flat reversal
    // flips both the inter-message order and the intra-message virtual slice
    // order in one step.
    val screenshotProjection = if (reusedPrefix == null) {
        buildProcessScreenshotTimelineProjection(conversation.messageNodes)
    } else {
        ProcessScreenshotTimelineProjection.Empty
    }
    val tailEntries = if (reusedPrefix == null) {
        val sortedCards = sortProactiveCardsForTimeline(proactiveCards)
        buildList {
            if (hasHistoryLoadingItem) add(ChatTimelineEntry.HistoryLoading)
            var nextCardIndex = 0
            conversation.messageNodes.forEachIndexed { index, node ->
                if (nextCardIndex < sortedCards.size) {
                    val nodeTimestampMs = node.currentMessage.createdAt.toInstant(timeZone).toEpochMilliseconds()
                    while (nextCardIndex < sortedCards.size && sortedCards[nextCardIndex].receivedAt < nodeTimestampMs) {
                        add(ChatTimelineEntry.ProactiveCard(sortedCards[nextCardIndex]))
                        nextCardIndex++
                    }
                }
                if (index in screenshotProjection.omittedMessageIndices) {
                    return@forEachIndexed
                }
                val standaloneGroups = screenshotProjection.standaloneGroupsByMessageIndex[index]
                if (standaloneGroups != null) {
                    standaloneGroups.forEach { group ->
                        add(
                            ChatTimelineEntry.ProcessScreenshots(
                                messageIndex = index,
                                anchorNode = node,
                                group = group,
                            ),
                        )
                    }
                    return@forEachIndexed
                }
                addTimelineMessageEntries(
                    index, node, conversation.messageNodes.lastIndex, regexes,
                    showAssistantBubble, timelineLoading, postSendState,
                    virtualItemCache, protectedStreamingNodeIds,
                    processScreenshotPolicy = screenshotProjection.messagePolicies[index],
                )
            }
            while (nextCardIndex < sortedCards.size) {
                add(ChatTimelineEntry.ProactiveCard(sortedCards[nextCardIndex]))
                nextCardIndex++
            }
            addTimelineTrailingEntries(postSendState, pendingMessageCount)
        }.reversed()
    } else {
        val tailCards = reusedPrefix.tailProactiveCards
        val suffixStart = reusedPrefix.suffixStartMessageIndex.coerceIn(0, conversation.messageNodes.lastIndex)
        buildList {
            var nextCardIndex = 0
            for (index in suffixStart..conversation.messageNodes.lastIndex) {
                val node = conversation.messageNodes[index]
                if (nextCardIndex < tailCards.size) {
                    val nodeTimestampMs = node.currentMessage.createdAt.toInstant(timeZone).toEpochMilliseconds()
                    while (nextCardIndex < tailCards.size && tailCards[nextCardIndex].receivedAt < nodeTimestampMs) {
                        add(ChatTimelineEntry.ProactiveCard(tailCards[nextCardIndex]))
                        nextCardIndex++
                    }
                }
                addTimelineMessageEntries(
                    index, node,
                    conversation.messageNodes.lastIndex, regexes, showAssistantBubble,
                    timelineLoading, postSendState, virtualItemCache, protectedStreamingNodeIds,
                )
            }
            while (nextCardIndex < tailCards.size) {
                add(ChatTimelineEntry.ProactiveCard(tailCards[nextCardIndex]))
                nextCardIndex++
            }
            addTimelineTrailingEntries(postSendState, pendingMessageCount)
        }.reversed()
    }
    val tailIndexes = tailEntries.map { entry -> entry.messageIndex }
    val entries = reusedPrefix?.let { JoinedTimelineList(tailEntries, it.entries) } ?: tailEntries
    val lazyItemMessageIndexes = reusedPrefix?.let { JoinedTimelineList(tailIndexes, it.messageIndexes) } ?: tailIndexes
    // First occurrence in reversed order = the message's reading-last slice
    // (visual bottom). scrollToItem under reverseLayout pins the target at the
    // viewport's bottom edge, so jumping there makes the message unfold upward
    // into view — visually equivalent to the old forward-layout jump to a
    // message's first item at the top edge.
    val tailLookup = buildMap {
        tailIndexes.forEachIndexed { lazyIndex, messageIndex ->
            if (messageIndex != null && !containsKey(messageIndex)) {
                put(messageIndex, lazyIndex)
            }
        }
        screenshotProjection.absorbedToAnchorMessageIndex.forEach { (absorbedIndex, anchorIndex) ->
            if (!containsKey(absorbedIndex)) {
                this[anchorIndex]?.let { put(absorbedIndex, it) }
            }
        }
    }
    return ChatTimelinePlan(
        entries = entries,
        lazyItemMessageIndexes = lazyItemMessageIndexes,
        lazyIndexByMessageIndex = reusedPrefix?.let {
            ShiftedTimelineLookup(tailLookup, it.lazyIndexes, tailEntries.size)
        } ?: tailLookup,
        postSendState = postSendState,
        timelineLoading = timelineLoading,
    )
}

/** Immutable history storage shared by all pure tail updates, without copy chains. */
@Immutable
internal data class ChatTimelinePrefix(
    val entries: List<ChatTimelineEntry>,
    val messageIndexes: List<Int?>,
    val lazyIndexes: Map<Int, Int>,
    val tailProactiveCards: List<ProactiveCard> = emptyList(),
    val suffixStartMessageIndex: Int = -1,
)

internal fun ChatTimelinePlan.historyPrefix(
    start: Int,
    sortedProactiveCards: List<ProactiveCard> = emptyList(),
    suffixStartMessageIndex: Int = -1,
): ChatTimelinePrefix {
    val prefixEntries = entries.subList(start, entries.size)
    val indexes = lazyItemMessageIndexes.subList(start, entries.size)
    val lookup = buildMap {
        indexes.forEachIndexed { index, message ->
            if (message != null && !containsKey(message)) put(message, index)
        }
    }
    val tailProactiveCards = if (sortedProactiveCards.isEmpty()) {
        emptyList()
    } else {
        val prefixCardCount = prefixEntries.count { it is ChatTimelineEntry.ProactiveCard }
        if (prefixCardCount >= sortedProactiveCards.size) {
            emptyList()
        } else {
            sortedProactiveCards.subList(prefixCardCount, sortedProactiveCards.size)
        }
    }
    val resolvedSuffixStart = if (suffixStartMessageIndex >= 0) {
        suffixStartMessageIndex
    } else {
        (indexes.firstNotNullOfOrNull { it } ?: -1) + 1
    }
    return ChatTimelinePrefix(prefixEntries, indexes, lookup, tailProactiveCards, resolvedSuffixStart)
}

internal class JoinedTimelineList<T>(
    internal val tail: List<T>, internal val history: List<T>,
) : AbstractList<T>(), java.util.RandomAccess {
    override val size: Int = tail.size + history.size
    override fun get(index: Int): T {
        if (index !in indices) throw IndexOutOfBoundsException("$index / $size")
        return if (index < tail.size) tail[index] else history[index - tail.size]
    }
}

private class ShiftedTimelineLookup(
    private val tail: Map<Int, Int>,
    private val history: Map<Int, Int>,
    private val shift: Int,
) : AbstractMap<Int, Int>() {
    override fun get(key: Int): Int? = tail[key] ?: history[key]?.plus(shift)
    override val entries: Set<Map.Entry<Int, Int>> by lazy {
        buildMap {
            history.forEach { (message, index) -> put(message, index + shift) }
            putAll(tail)
        }.entries
    }
}

private fun MutableList<ChatTimelineEntry>.addTimelineMessageEntries(
    index: Int,
    node: MessageNode,
    lastIndex: Int,
    regexes: List<AssistantRegex>,
    showAssistantBubble: Boolean,
    timelineLoading: Boolean,
    postSendState: PostSendTimelineState,
    virtualItemCache: ChatVirtualItemCache,
    protectedStreamingNodeIds: Set<Uuid>,
    processScreenshotPolicy: MessageProcessScreenshotPolicy? = null,
) {
    val keepAsSingleItem = node.id in protectedStreamingNodeIds ||
        (index == lastIndex && index == postSendState.hiddenAssistantMessageIndex)
    if (index == postSendState.hiddenAssistantMessageIndex && !keepAsSingleItem) {
        add(ChatTimelineEntry.PostSendHiddenAssistant(index, node))
        return
    }
    val isLastMessage = index == lastIndex
    val isLoadingMessage = timelineLoading && isLastMessage
    val virtualItems = virtualItemCache.getOrBuild(
        node = node,
        regexes = regexes,
        showAssistantBubble = showAssistantBubble,
        loading = isLoadingMessage,
        lastMessage = isLastMessage,
        forceSingleItem = keepAsSingleItem,
        processScreenshotPolicy = processScreenshotPolicy,
    )
    if (virtualItems == null) {
        add(ChatTimelineEntry.Message(index, node, processScreenshotPolicy = processScreenshotPolicy))
    } else {
        virtualItems.forEachIndexed { virtualIndex, virtualItem ->
            add(
                ChatTimelineEntry.VirtualMessage(
                    messageIndex = index,
                    node = node,
                    item = virtualItem,
                    virtualIndex = virtualIndex,
                    virtualCount = virtualItems.size,
                )
            )
        }
    }
}

private fun MutableList<ChatTimelineEntry>.addTimelineTrailingEntries(
    postSendState: PostSendTimelineState,
    pendingMessageCount: Int,
) {
    // Reading order: below the newest message and above waiting / pending entries.
    add(ChatTimelineEntry.TailCompactMarkers)
    if (postSendState.waitingForAssistantContent && postSendState.assistantMessageIndex == null) {
        add(ChatTimelineEntry.PostSendWaitingAssistant)
    }
    repeat(pendingMessageCount) { index -> add(ChatTimelineEntry.Pending(index)) }
    add(ChatTimelineEntry.TimelineTail)
}

private inline fun measureChatTimelinePlan(
    messageCount: Int,
    cache: ChatVirtualItemCache,
    block: () -> ChatTimelinePlan,
): ChatTimelinePlan {
    val startedAt = System.nanoTime()
    val plan = block()
    val elapsedNanos = System.nanoTime() - startedAt
    ChatPerfTrace.recordPlanBuild(elapsedNanos / 1_000_000.0)
    if (BuildConfig.DEBUG) {
        val elapsedMs = elapsedNanos / 1_000_000.0
        if (elapsedMs >= 1.0 || messageCount >= 200) {
            Log.d(
                CHAT_PERF_TAG,
                "timelinePlan messages=$messageCount items=${plan.entries.size} " +
                    "elapsedMs=${String.format(Locale.US, "%.2f", elapsedMs)} " +
                    "cacheHits=${cache.hits} cacheMisses=${cache.misses}",
            )
        }
    }
    return plan
}

internal fun List<UIMessagePart>.hasVisibleTimelineContent(): Boolean {
    return any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Image -> part.url.isNotBlank()
            is UIMessagePart.Document -> part.url.isNotBlank()
            is UIMessagePart.Video -> part.url.isNotBlank()
            is UIMessagePart.Audio -> part.url.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            is UIMessagePart.Tool -> true
            else -> false
        }
    }
}
