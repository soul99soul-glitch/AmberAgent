package app.amber.feature.cron

import app.amber.ai.ui.UIMessage
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class ProactiveRunSummaryTest {
    @Test
    fun `a later turn or selected variant cannot supply the scheduled run summary`() {
        val result = UIMessage.assistant("scheduled\n response")
        val alternative = UIMessage.assistant("different variant")
        val user = UIMessage.user("next question")
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode(messages = listOf(result, alternative), selectIndex = 1),
                MessageNode.of(user),
                MessageNode.of(UIMessage.assistant("later response")),
            ),
        )

        assertEquals("scheduled response", conversation.proactiveRunSummary(result.id.toString()))
        assertNull(conversation.proactiveRunSummary(user.id.toString()))
        assertNull(conversation.proactiveRunSummary("missing"))
    }
}
