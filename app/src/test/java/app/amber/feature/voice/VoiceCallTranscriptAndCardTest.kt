package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.MessageChunk
import app.amber.ai.ui.MessageStreamAccumulator
import app.amber.ai.ui.UIMessageChoice
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isVoiceCallSummary
import app.amber.ai.ui.isVoiceCallTranscript
import app.amber.ai.ui.voiceCallSummary
import app.amber.ai.ui.voiceCallTranscriptCallId
import app.amber.core.ai.sanitizeMessagesForModelRound
import app.amber.feature.ui.pages.chat.mainTimelineNode
import kotlinx.coroutines.runBlocking
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.model.toMessageNode
import app.amber.feature.chat.impl.resolveMessagesForAnchoredTask
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class VoiceCallTranscriptAndCardTest {

    @Test
    fun `final checkpoint exposes idle generating or failed without waiting for the model`() {
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(Uuid.random())
        fun checkpoint(available: Boolean) = session.buildSummaryAnnotation(5, store.nodes, "Amber", available)!!
        assertEquals("idle", checkpoint(true).digestStatus)
        session.onUserTurnCompleted("你好", store::appendTranscript, store::updateTranscript)
        assertEquals("idle", checkpoint(true).digestStatus)
        session.onUserTurnCompleted("请帮我安排周五去杭州的高铁行程", store::appendTranscript, store::updateTranscript)
        assertEquals("generating", checkpoint(true).digestStatus)
        assertEquals("failed", checkpoint(false).digestStatus)
        assertTrue(checkpoint(false).keyPoints.isEmpty())
        assertEquals(2, checkpoint(false).turnCount)
    }

    @Test
    fun `same speaking turn deltas merge into a single persisted user transcript message`() {
        val convId = Uuid.random()
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(conversationId = convId, callId = "call-deltas-1")

        // Incremental 1-char deltas in the same speaking turn
        val chunks = listOf("我", "到", "家", "了", "进", "屋", "了", "好", "再", "见")
        var lastLive = ""
        chunks.forEach { chunk ->
            lastLive = session.onUserTranscriptDelta(chunk)
        }
        assertEquals("我到家了进屋了好再见", lastLive)

        // turn.done arrives with empty transcript -> falls back to single merged buffer
        session.onUserTurnCompleted(
            transcript = "",
            appendTranscript = store::appendTranscript,
            updateTranscript = store::updateTranscript,
        )

        val userTranscripts = store.nodes
            .map { it.currentMessage }
            .filter { it.role == MessageRole.USER && it.isVoiceCallTranscript }
        assertEquals(1, userTranscripts.size)
        assertEquals("我到家了进屋了好再见", userTranscripts.single().toText())
        assertEquals("call-deltas-1", userTranscripts.single().voiceCallTranscriptCallId)
    }

    @Test
    fun `delegation provisional flush and hangup flush never split a user turn into fragments`() {
        val convId = Uuid.random()
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(conversationId = convId, callId = "call-flush-1")

        // Turn 1: partial speech flushed on delegation start, completed on turn.done -> updates same 1 message
        session.onUserTranscriptDelta("帮我查")
        session.onDelegationStarted("del_1", store::appendTranscript)
        session.onUserTranscriptDelta("一下明天天气")
        session.onUserTurnCompleted(
            transcript = "",
            appendTranscript = store::appendTranscript,
            updateTranscript = store::updateTranscript,
        )

        // Turn 2: user speaks final words and hangs up before turn.done -> flushed as 1 single message
        session.onUserTranscriptDelta("好")
        session.onUserTranscriptDelta("再")
        session.onUserTranscriptDelta("见")
        session.onAssistantTextDelta("路上小心")
        session.flushPendingTranscripts(store::appendTranscript, store::updateTranscript)
        session.flushPendingTranscripts(store::appendTranscript, store::updateTranscript)
        assertEquals(
            listOf("路上小心"),
            store.nodes.map { it.currentMessage }.filter { it.role == MessageRole.ASSISTANT }.map { it.toText() },
        )

        val userTexts = store.nodes
            .map { it.currentMessage }
            .filter { it.role == MessageRole.USER }
            .map { it.toText() }
        assertEquals(listOf("帮我查一下明天天气", "好再见"), userTexts)
    }

    @Test
    fun `N turns fold into one upgraded call card while preserving delegated reply bubble and full detail`() {
        val convId = Uuid.random()
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(conversationId = convId, callId = "call-n-turns")

        // Turn 1: casual voice back-and-forth (long first utterance to verify preview truncation)
        val longTurn1User = "我刚到家了，外面风特别大，今天在公司加班到好晚才赶地铁回来，浑身都冻僵了，顺便帮我记一下明天上午九点半要交季度方案评审材料"
        session.onUserTranscriptDelta(longTurn1User)
        session.onUserTurnCompleted("", store::appendTranscript, store::updateTranscript)
        session.onAssistantTextDelta("辛苦啦，先喝口热水暖暖身子，明早九点交方案我记住了。")
        session.onAssistantTurnCompleted(store::appendTranscript)

        // Turn 2: user triggers Main Brain delegation -> formal reply must stay as normal bubble
        session.onUserTranscriptDelta("帮我查一下明天北京的天气")
        session.onDelegationStarted("del_weather", store::appendTranscript)
        // Hidden delegation trigger + formal main-brain reply bubble
        store.appendRaw(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("查询明天北京天气")),
                annotations = listOf(UIMessageAnnotation.VoiceDelegation("del_weather")),
                createdAt = LocalDateTime(2026, 12, 1, 21, 15, 10),
            )
        )
        // The spoken acknowledgement belongs in the transcript.
        session.onAssistantTextDelta("好嘞，我帮你查一下")
        session.onAssistantTurnCompleted(store::appendTranscript)
        // Formal Main Brain reply bubble (NOT tagged as VoiceCallTranscript)
        store.appendRaw(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("北京明天多云转晴，气温 2°C ~ 11°C，偏北风 3 级，无需带伞。")),
                createdAt = LocalDateTime(2026, 12, 1, 21, 15, 14),
            )
        )
        session.onUserTurnCompleted("", store::appendTranscript, store::updateTranscript)
        session.onDelegationFinished()
        // The spoken recap and the formal written reply have separate owners.
        session.onAssistantTextDelta("查到了，北京明天多云转晴，不用带伞。")
        session.onAssistantTurnCompleted(store::appendTranscript)

        // Turn 3: closing voice back-and-forth
        session.onUserTranscriptDelta("太好了，晚安拜拜")
        session.onUserTurnCompleted("", store::appendTranscript, store::updateTranscript)
        session.onAssistantTextDelta("晚安，好好休息！")
        session.onAssistantTurnCompleted(store::appendTranscript)

        // While call is still active, timeline shows NO flat spoken transcript bubbles — only the formal delegated reply
        val activeVisible = store.nodes.mapNotNull { it.mainTimelineNode()?.currentMessage }
        assertEquals(1, activeVisible.size)
        assertEquals("北京明天多云转晴，气温 2°C ~ 11°C，偏北风 3 级，无需带伞。", activeVisible.single().toText())

        // Call ends -> emit 1 summary card
        val summary = session.buildSummaryAnnotation(
            totalDurationSeconds = 95,
            conversationNodes = store.nodes,
            agentDisplayName = "Amber",
        )
        assertNotNull(summary)
        store.appendRaw(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(VoiceCallSummaryFormatter.timelineSummaryText(95))),
                annotations = listOf(summary!!),
                createdAt = LocalDateTime(2026, 12, 1, 21, 16, 35),
            )
        )

        val finalVisible = store.nodes.mapNotNull { it.mainTimelineNode()?.currentMessage }

        // Main timeline has exactly 2 items: formal delegation reply bubble + 1 call card
        assertEquals(2, finalVisible.size)
        assertFalse(finalVisible[0].isVoiceCallSummary)
        assertEquals("北京明天多云转晴，气温 2°C ~ 11°C，偏北风 3 级，无需带伞。", finalVisible[0].toText())
        assertTrue(finalVisible[1].isVoiceCallSummary)

        val card = finalVisible.last().voiceCallSummary!!
        assertEquals("call-n-turns", card.callId)
        assertEquals(95, card.durationSeconds)
        assertEquals(3, card.turnCount)
        assertEquals(2, card.previewLines.size)
        assertTrue(card.previewLines[0].startsWith("我："))
        assertTrue(card.previewLines[0].endsWith("…"))
        assertTrue(card.previewLines[1].startsWith("Amber："))

        // Detail sheet contains ALL spoken turns chronologically with full untruncated original text
        val lines = collectVoiceCallTranscriptLines(store.nodes, card.callId)
        assertEquals(7, lines.size)
        assertEquals(
            listOf(
                MessageRole.USER to longTurn1User,
                MessageRole.ASSISTANT to "辛苦啦，先喝口热水暖暖身子，明早九点交方案我记住了。",
                MessageRole.USER to "帮我查一下明天北京的天气",
                MessageRole.ASSISTANT to "好嘞，我帮你查一下",
                MessageRole.ASSISTANT to "查到了，北京明天多云转晴，不用带伞。",
                MessageRole.USER to "太好了，晚安拜拜",
                MessageRole.ASSISTANT to "晚安，好好休息！",
            ),
            lines.map { it.role to it.text },
        )
    }

    @Test
    fun `spoken acknowledgement after delegation anchor cannot absorb the formal streaming reply`() {
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(Uuid.random())
        store.appendTranscript(MessageRole.USER, "帮我查天气", session.callId, null)
        val trigger = UIMessage.user("查天气").copy(annotations = listOf(UIMessageAnnotation.VoiceDelegation("del")))
        store.appendRaw(trigger)
        val anchorId = store.nodes.last().id
        store.appendTranscript(MessageRole.ASSISTANT, "我来查", session.callId, null)
        val conversation = Conversation(id = session.conversationId, assistantId = Uuid.random(), messageNodes = store.nodes)
        val input = resolveMessagesForAnchoredTask(conversation, anchorId)
        val stream = MessageStreamAccumulator(input)
        stream.append(MessageChunk(
            id = "chunk", model = "test",
            choices = listOf(UIMessageChoice(0, UIMessage.assistant("明天晴"), null, null)),
        ))
        val reply = stream.snapshot().last()
        assertFalse(reply.isVoiceCallTranscript)
        assertEquals("明天晴", reply.toText())
        assertEquals(listOf("帮我查天气", "查天气"), input.map { it.toText() })
    }

    @Test
    fun `partially loaded call uses its original preview and loads every line on open`() = runBlocking {
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(Uuid.random())
        listOf("开头", "第二句", "最后一句").forEach { text ->
            session.onUserTurnCompleted(text, store::appendTranscript, store::updateTranscript)
        }
        val summary = session.buildSummaryAnnotation(8, store.nodes, "Amber")!!
        store.appendRaw(UIMessage(role = MessageRole.ASSISTANT, annotations = listOf(summary), parts = emptyList()))
        val card = store.nodes.takeLast(2).mapNotNull { it.mainTimelineNode() }.single().currentMessage.voiceCallSummary!!
        assertEquals(listOf("我：开头", "我：第二句"), card.previewLines)
        val lines = loadVoiceCallTranscript(card) {
            Conversation(id = session.conversationId, assistantId = Uuid.random(), messageNodes = store.nodes)
        }
        assertEquals(listOf("开头", "第二句", "最后一句"), lines.map { it.text })
    }

    @Test
    fun `disconnect and reconnect share the same call card and feed prior transcripts into initial_items`() {
        val convId = Uuid.random()
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(conversationId = convId, callId = "call-reconnect-1")

        // Pre-disconnect: 1 completed turn + 1 in-flight user utterance
        session.onUserTranscriptDelta("第一句")
        session.onUserTurnCompleted("", store::appendTranscript, store::updateTranscript)
        session.onAssistantTextDelta("收到第一句")
        session.onAssistantTurnCompleted(store::appendTranscript)
        session.onUserTranscriptDelta("断线前说了一半")

        // Connection drops at 30s
        session.finishSegment(
            currentDurationSeconds = 30,
            appendTranscript = store::appendTranscript,
            updateTranscript = store::updateTranscript,
        )

        val disconnected = Conversation(id = convId, assistantId = Uuid.random(), messageNodes = store.nodes)
            .withVoiceCallSummary(session.buildSummaryAnnotation(30, store.nodes, "Amber")!!)
        val checkpoint = disconnected.messageNodes.last()
        store.nodes += checkpoint
        assertEquals(30, checkpoint.currentMessage.voiceCallSummary?.durationSeconds)
        assertTrue(store.nodes.mapNotNull { it.mainTimelineNode(session.callId) }.isEmpty())

        // Reconnect builds initial_items from recent persisted messages (must include transcripts!)
        val otherCall = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("别的通话")),
            annotations = listOf(UIMessageAnnotation.VoiceCallTranscript("other-call")),
        )
        val initialItems = CodexRealtimePromptBuilder.buildInitialItems(
            store.nodes.map { it.currentMessage } + otherCall, callId = session.callId,
        )
        assertEquals(
            listOf("第一句", "收到第一句", "断线前说了一半"),
            initialItems.map { it.text },
        )

        // Post-reconnect on the SAME session: 1 more exchange
        session.onUserTranscriptDelta("重连后继续说")
        session.onUserTurnCompleted("", store::appendTranscript, store::updateTranscript)
        session.onAssistantTextDelta("重连成功，我在听")
        session.onAssistantTurnCompleted(store::appendTranscript)

        val summary = session.buildSummaryAnnotation(
            totalDurationSeconds = 75,
            conversationNodes = store.nodes,
            agentDisplayName = "Amber",
        )!!
        val ended = disconnected.copy(messageNodes = store.nodes).withVoiceCallSummary(summary)
        val visible = ended.messageNodes.mapNotNull { it.mainTimelineNode() }
        assertEquals(checkpoint.id, visible.single().id)
        assertEquals(ended.messageNodes.last().id, visible.single().id)
        val card = visible.single().currentMessage.voiceCallSummary!!
        assertEquals(75, card.durationSeconds)
        assertEquals(3, card.turnCount)
        assertEquals(
            listOf("第一句", "收到第一句", "断线前说了一半", "重连后继续说", "重连成功，我在听"),
            collectVoiceCallTranscriptLines(ended.messageNodes, card.callId).map { it.text },
        )
    }

    @Test
    fun `main brain subsequent text conversation context still reads folded voice transcripts`() {
        val convId = Uuid.random()
        val store = FakeTimelineStore()
        val session = RealtimeVoiceCallTranscriptSession(conversationId = convId, callId = "call-context-1")

        session.onUserTranscriptDelta("我明天下午三点要和产品团队开评审会")
        session.onUserTurnCompleted("", store::appendTranscript, store::updateTranscript)
        session.onAssistantTextDelta("好的，记住你明天下午三点有产品评审会。")
        session.onAssistantTurnCompleted(store::appendTranscript)

        val summary = session.buildSummaryAnnotation(
            totalDurationSeconds = 22,
            conversationNodes = store.nodes,
            agentDisplayName = "Amber",
        )!!
        store.appendRaw(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(VoiceCallSummaryFormatter.timelineSummaryText(22))),
                annotations = listOf(summary),
            )
        )

        // Follow-up text message from the user after hanging up
        val followUpNode = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("帮我列一份明天那个会的准备清单")),
        ).toMessageNode()
        store.nodes += followUpNode

        val conversation = Conversation(
            id = convId,
            assistantId = Uuid.random(),
            messageNodes = store.nodes.toList(),
        )
        val anchoredContext = resolveMessagesForAnchoredTask(conversation, followUpNode.id)
        val modelMessages = sanitizeMessagesForModelRound(anchoredContext)

        assertEquals(3, modelMessages.size)
        assertEquals(MessageRole.USER, modelMessages[0].role)
        assertEquals("我明天下午三点要和产品团队开评审会", modelMessages[0].toText())
        assertEquals(MessageRole.ASSISTANT, modelMessages[1].role)
        assertEquals("好的，记住你明天下午三点有产品评审会。", modelMessages[1].toText())
        assertEquals(MessageRole.USER, modelMessages[2].role)
        assertEquals("帮我列一份明天那个会的准备清单", modelMessages[2].toText())
        assertTrue(modelMessages.none { it.isVoiceCallSummary })
    }

    @Test
    fun `legacy fragmented bubbles are not migrated and annotations serialize cleanly`() {
        val legacyNodes = listOf("我", "到", "家").map { ch ->
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(ch))).toMessageNode()
        }
        val visible = legacyNodes.mapNotNull { it.mainTimelineNode() }
        assertEquals(legacyNodes, visible)
        assertTrue(visible.none { it.currentMessage.isVoiceCallSummary })

        val transcriptMsg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("我到家了")),
            annotations = listOf(UIMessageAnnotation.VoiceCallTranscript(callId = "call-ser-1")),
        )
        val summaryMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("📞 语音通话 · 00:42")),
            annotations = listOf(
                UIMessageAnnotation.VoiceCallSummary(
                    callId = "call-ser-1",
                    durationSeconds = 42,
                    turnCount = 2,
                    previewLines = listOf("我：我到家了", "Amber：欢迎回家"),
                )
            ),
        )

        val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val decodedTranscript = codec.decodeFromString<UIMessage>(codec.encodeToString(transcriptMsg))
        assertEquals("call-ser-1", decodedTranscript.voiceCallTranscriptCallId)

        val legacyCodec = Json { ignoreUnknownKeys = true }
        val decodedSummary = codec.decodeFromString<UIMessage>(legacyCodec.encodeToString(summaryMsg))
        assertEquals(42, decodedSummary.voiceCallSummary?.durationSeconds)
        assertEquals(2, decodedSummary.voiceCallSummary?.turnCount)
        assertEquals(listOf("我：我到家了", "Amber：欢迎回家"), decodedSummary.voiceCallSummary?.previewLines)
    }

    private class FakeTimelineStore {
        val nodes = mutableListOf<MessageNode>()
        private var secondCounter = 0

        fun appendRaw(message: UIMessage): Uuid {
            nodes += message.toMessageNode()
            return message.id
        }

        fun appendTranscript(
            role: MessageRole,
            text: String,
            callId: String,
            beforeDelegation: String?,
        ): Uuid? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            val message = UIMessage(
                role = role,
                parts = listOf(UIMessagePart.Text(trimmed)),
                annotations = listOf(UIMessageAnnotation.VoiceCallTranscript(callId)),
                createdAt = LocalDateTime(2026, 12, 1, 21, 15, (secondCounter++).coerceAtMost(59)),
            )
            val node = message.toMessageNode()
            val index = beforeDelegation?.let { id ->
                nodes.indexOfLast { entry ->
                    entry.currentMessage.annotations.any {
                        it is UIMessageAnnotation.VoiceDelegation && it.delegationItemId == id
                    }
                }
            } ?: -1
            if (index < 0) nodes += node else nodes.add(index, node)
            return message.id
        }

        fun updateTranscript(messageId: Uuid, text: String) {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return
            val idx = nodes.indexOfLast { it.currentMessage.id == messageId }
            if (idx < 0) return
            val node = nodes[idx]
            nodes[idx] = node.copy(
                messages = node.messages.map { msg ->
                    if (msg.id == messageId) msg.copy(parts = listOf(UIMessagePart.Text(trimmed))) else msg
                }
            )
        }
    }
}
