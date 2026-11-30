package app.amber.feature.ui.pages.chat

import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.Conversation
import app.amber.core.model.toMessageNode
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveEventMeta
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ChatTimelinePlanIncrementalTest {
    @Test
    fun changedProtectedNodesOrPostSendStateRebuildsThePrefix() {
        val nodes = listOf(
            UIMessage.user("user").toMessageNode(),
            UIMessage.assistant((0 until 12).joinToString("\n\n") {
                "## Section $it\n\n" + "Historical content ".repeat(6)
            }).toMessageNode(),
            UIMessage.assistant("tail").toMessageNode(),
        )
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val reuse = ChatTimelinePlanReuseCache()
        val virtualItems = ChatVirtualItemCache()
        val basePostSend = PostSendTimelineState(null, null, null, null, false)
        fun cached(postSend: PostSendTimelineState, protectedIds: Set<Uuid>) = reuse.build(
            conversation = conversation,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = false,
            pendingMessageCount = 0,
            postSendState = postSend,
            virtualItemCache = virtualItems,
            protectedStreamingNodeIds = protectedIds,
        )
        fun full(postSend: PostSendTimelineState, protectedIds: Set<Uuid>) = buildChatTimelinePlan(
            conversation = conversation,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = false,
            pendingMessageCount = 0,
            postSendState = postSend,
            virtualItemCache = virtualItems,
            protectedStreamingNodeIds = protectedIds,
        )

        val initial = cached(basePostSend, emptySet())
        val protectedIds = setOf(nodes[1].id)
        val protected = cached(basePostSend, protectedIds)
        assertEquals(full(basePostSend, protectedIds), protected)
        assertNotSame(
            initial.entries.first { it.messageIndex == 0 },
            protected.entries.first { it.messageIndex == 0 },
        )

        val changedPostSend = basePostSend.copy(waitingForAssistantContent = true)
        val changedPost = cached(changedPostSend, protectedIds)
        assertEquals(full(changedPostSend, protectedIds), changedPost)
        assertNotSame(
            protected.entries.first { it.messageIndex == 0 },
            changedPost.entries.first { it.messageIndex == 0 },
        )
    }

    @Test
    fun tailOnlyReuseMatchesFullPlanAndEqualLengthPrefixReplacementRebuilds() {
        val markdown = (0 until 12).joinToString("\n\n") { "## Section $it\n\nHistorical content" }
        val nodes = listOf(
            UIMessage.user("user").toMessageNode(),
            UIMessage.assistant(markdown).toMessageNode(),
            UIMessage.assistant("tail").toMessageNode(),
        )
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val reuse = ChatTimelinePlanReuseCache()
        val virtualItems = ChatVirtualItemCache()
        val postSend = PostSendTimelineState(null, null, null, null, false)
        fun cached(current: Conversation) = reuse.build(
            conversation = current,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = true,
            pendingMessageCount = 1,
            postSendState = postSend,
            virtualItemCache = virtualItems,
        )
        fun full(current: Conversation) = buildChatTimelinePlan(
            conversation = current,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = true,
            pendingMessageCount = 1,
            postSendState = postSend,
            virtualItemCache = virtualItems,
        )

        val initial = cached(conversation)
        val tailMessage = nodes.last().currentMessage
        val streamedTail = nodes.last().copy(messages = listOf(
            tailMessage.copy(parts = listOf(UIMessagePart.Text("tail streamed")))
        ))
        val streamed = conversation.copy(messageNodes = nodes.dropLast(1) + streamedTail)
        val incremental = cached(streamed)
        assertEquals(full(streamed), incremental)
        assertSame(
            initial.entries.first { it.messageIndex == 1 },
            incremental.entries.first { it.messageIndex == 1 },
        )

        val replacedPrefix = streamed.copy(messageNodes = listOf(nodes[0].copy()) + streamed.messageNodes.drop(1))
        val rebuilt = cached(replacedPrefix)
        assertEquals(full(replacedPrefix), rebuilt)
        assertNotSame(
            incremental.entries.first { it.messageIndex == 0 },
            rebuilt.entries.first { it.messageIndex == 0 },
        )

        val replacedTail = replacedPrefix.copy(
            messageNodes = replacedPrefix.messageNodes.dropLast(1) + UIMessage.assistant("new tail").toMessageNode(),
        )
        val replacedTailPlan = cached(replacedTail)
        assertEquals(full(replacedTail), replacedTailPlan)
        assertSame(
            rebuilt.entries.first { it.messageIndex == 0 },
            replacedTailPlan.entries.first { it.messageIndex == 0 },
        )
    }

    @Test
    fun proactiveCardsReuseHistoryPrefixDuringTailStreamingAndRebuildWhenCardsChange() {
        val tz = TimeZone.UTC
        val t0 = LocalDateTime(2026, 11, 30, 10, 0, 0)
        val t1 = LocalDateTime(2026, 11, 30, 10, 5, 0)
        val t2 = LocalDateTime(2026, 11, 30, 10, 10, 0)
        val ms0 = t0.toInstant(tz).toEpochMilliseconds()
        val ms1 = t1.toInstant(tz).toEpochMilliseconds()
        val ms2 = t2.toInstant(tz).toEpochMilliseconds()

        fun card(id: String, receivedAt: Long, seq: Long) = ProactiveCard(
            gatewayId = "gw",
            deviceId = "dev",
            eventId = "proactive:$id",
            signalId = id,
            seq = seq,
            text = "card $id",
            meta = ProactiveEventMeta(
                signalId = id,
                topicKey = "topic",
                category = "watchtower",
                title = "Card $id",
                actions = emptyList(),
            ),
            receivedAt = receivedAt,
        )

        val nodes = listOf(
            UIMessage.user("u0").copy(createdAt = t0).toMessageNode(),
            UIMessage.assistant((0 until 12).joinToString("\n\n") { "## Section $it\n\nBody" })
                .copy(createdAt = t1)
                .toMessageNode(),
            UIMessage.assistant("tail").copy(createdAt = t2).toMessageNode(),
        )
        val cards = listOf(
            card("after-tail", ms2 + 1_000, 4L),
            card("before-n0", ms0 - 1_000, 1L),
            card("between-n1-n2", ms1 + 1_000, 3L),
            card("between-n0-n1", ms0 + 1_000, 2L),
        )
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val reuse = ChatTimelinePlanReuseCache()
        val virtualItems = ChatVirtualItemCache()
        val postSend = PostSendTimelineState(null, null, null, null, false)

        fun cached(current: Conversation, currentCards: List<ProactiveCard>) = reuse.build(
            conversation = current,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = true,
            pendingMessageCount = 0,
            postSendState = postSend,
            virtualItemCache = virtualItems,
            proactiveCards = currentCards,
            timeZone = tz,
        )
        fun full(current: Conversation, currentCards: List<ProactiveCard>) = buildChatTimelinePlan(
            conversation = current,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = true,
            pendingMessageCount = 0,
            postSendState = postSend,
            virtualItemCache = virtualItems,
            proactiveCards = currentCards,
            timeZone = tz,
        )

        val initial = cached(conversation, cards)
        assertEquals(full(conversation, cards), initial)

        // Streaming tail update: prefix (including earlier proactive cards) must be reused verbatim.
        val tailMessage = nodes.last().currentMessage
        val streamedTail = nodes.last().copy(
            messages = listOf(tailMessage.copy(parts = listOf(UIMessagePart.Text("tail streamed chunk")))),
        )
        val streamed = conversation.copy(messageNodes = nodes.dropLast(1) + streamedTail)
        val incremental = cached(streamed, cards)
        assertEquals(full(streamed, cards), incremental)
        assertSame(
            initial.entries.first { it.messageIndex == 1 },
            incremental.entries.first { it.messageIndex == 1 },
        )
        assertSame(
            initial.entries.first { it is ChatTimelineEntry.ProactiveCard && it.card.signalId == "between-n0-n1" },
            incremental.entries.first { it is ChatTimelineEntry.ProactiveCard && it.card.signalId == "between-n0-n1" },
        )

        // Adding a new proactive card invalidates the prefix and rebuilds accurately.
        val updatedCards = cards + card("new-card", ms2 + 5_000, 5L)
        val rebuilt = cached(streamed, updatedCards)
        assertEquals(full(streamed, updatedCards), rebuilt)
        assertNotSame(
            incremental.entries.first { it.messageIndex == 0 },
            rebuilt.entries.first { it.messageIndex == 0 },
        )
    }
}
