package app.amber.core.ai.tools

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.sanitizeMessagesForModelRound
import app.amber.core.model.Conversation
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.model.MessageNode
import app.amber.core.service.tools.forParentWithSubAgents
import app.amber.core.service.tools.forSubAgentRun
import app.amber.core.utils.JsonInstant
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolProfileFilter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class QuoteReplyToolTest {
    private val older = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("旧回答")))
    private val history = listOf(older, UIMessage.user("甲"), UIMessage.user("乙"))
    private val conversation = Conversation(assistantId = Uuid.random(), messageNodes = history.map { MessageNode.of(it) })
    private var current = conversation
    private fun turn() = TurnQuotes(conversation.id, history) { current }

    @Test fun mainOnlyEvenWithSubAgents() {
        val tools = listOf(turn().tool, createMessageReactionTool { _, _ -> error("unexpected") })
        assertTrue(tools.all { ToolExposureState.isResidentTool(it.name, null) })
        assertEquals(tools, ToolProfileFilter.filter(tools, MainAgentToolProfile.MINIMAL).tools.forParentWithSubAgents())
        assertTrue(tools.forSubAgentRun(false).isEmpty())
        assertTrue(tools.forSubAgentRun(true).isEmpty())
    }

    @Test fun idsSurviveMergeButStayOutOfHistoryAndOtherTurns() = runBlocking {
        val quotes = turn()
        val merged = sanitizeMessagesForModelRound(quotes.project(history))
        assertEquals("[message_id=2] 甲\n\n[message_id=1] 乙", (merged.last().parts.single() as UIMessagePart.Text).text)
        assertEquals(history[1].id, quotes.target("2"))
        assertEquals("甲", (history[1].parts.single() as UIMessagePart.Text).text)
        val selection = buildJsonObject { put("message_id", "3") }
        quotes.tool.execute(selection)
        val reply = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("回应"))))
        assertNull(turn().attach(reply, emptySet()).single().replyTo)
        val attached = quotes.attach(reply, emptySet()).single()
        val bound = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(attached)).replyTo
        assertEquals("assistant", bound?.role)
        assertEquals(older.id.toString(), bound?.eventId)
        val nextReply = attached.copy(id = Uuid.random(), replyTo = null)
        assertNull(quotes.attach(listOf(nextReply), emptySet()).single().replyTo)
        quotes.project(history.drop(1))
        assertNull(quotes.target("3"))
        for (invalid in listOf(conversation.copy(id = Uuid.random()), conversation.copy(messageNodes = emptyList()))) {
            current = invalid
            val next = turn()
            next.project(history)
            next.tool.execute(selection)
            assertNull(next.attach(reply, emptySet()).single().replyTo)
        }
    }
}
