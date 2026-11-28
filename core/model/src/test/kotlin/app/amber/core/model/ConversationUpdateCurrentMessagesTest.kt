package app.amber.core.model

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ConversationUpdateCurrentMessagesTest {

    @Test
    fun `retracting draft before appended user followup shifts cleanly without false 2 of 2 branches`() {
        val u1 = UIMessage.user("还有什么肉可以吃")
        val a1Draft = UIMessage.assistant("未提交的草稿回复…")
        val u2 = UIMessage.user("在哪有记载？")
        val a2Final = UIMessage.assistant("《东京梦华录》里记了不少。")

        val u1Node = u1.toMessageNode()
        val a1Node = a1Draft.toMessageNode()
        val u2Node = u2.toMessageNode()
        val initial = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(u1Node, a1Node, u2Node),
        )

        // Steer replanning retracts A1 draft -> linear timeline becomes [U1, U2, A2]
        val updated = initial.updateCurrentMessages(listOf(u1, u2, a2Final))

        assertEquals(3, updated.messageNodes.size)
        assertEquals(listOf(u1.id, u2.id, a2Final.id), updated.currentMessages.map { it.id })
        assertEquals(
            listOf(MessageRole.USER, MessageRole.USER, MessageRole.ASSISTANT),
            updated.messageNodes.map { it.role },
        )

        // Zero false < 2/2 > branches on both U2 and A2
        assertEquals(listOf(1, 1, 1), updated.messageNodes.map { it.messages.size })
        assertEquals(listOf(0, 0, 0), updated.messageNodes.map { it.selectIndex })

        // U1 and U2 reuse their original nodes by reference (preserving stable node IDs)
        assertSame(u1Node, updated.messageNodes[0])
        assertSame(u2Node, updated.messageNodes[1])
        assertNotSame(u2Node, updated.messageNodes[2])
    }

    @Test
    fun `same position same role regeneration still appends second variant while different role creates fresh node`() {
        val u1 = UIMessage.user("讲个笑话")
        val a1 = UIMessage.assistant("版本一")
        val a2 = UIMessage.assistant("版本二")

        val u1Node = u1.toMessageNode()
        val a1Node = a1.toMessageNode()
        val initial = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(u1Node, a1Node),
        )

        // Same-position, same-role retry keeps both variants (< 2/2 >)
        val regenerated = initial.updateCurrentMessages(listOf(u1, a2))
        assertEquals(2, regenerated.messageNodes.size)
        assertSame(u1Node, regenerated.messageNodes[0])
        assertEquals(a1Node.id, regenerated.messageNodes[1].id)
        assertEquals(listOf(a1.id, a2.id), regenerated.messageNodes[1].messages.map { it.id })
        assertEquals(1, regenerated.messageNodes[1].selectIndex)

        // Same-position, different-role replacement must NOT merge into the assistant node
        val u2 = UIMessage.user("换个问题")
        val replacedWithDifferentRole = initial.updateCurrentMessages(listOf(u1, u2))
        assertEquals(2, replacedWithDifferentRole.messageNodes.size)
        assertEquals(MessageRole.USER, replacedWithDifferentRole.messageNodes[1].role)
        assertEquals(1, replacedWithDifferentRole.messageNodes[1].messages.size)
        assertEquals(u2.id, replacedWithDifferentRole.messageNodes[1].currentMessage.id)

        // Trailing nodes beyond messages.size are trimmed, and identical references short-circuit
        val trimmed = initial.updateCurrentMessages(listOf(u1))
        assertEquals(1, trimmed.messageNodes.size)
        assertSame(u1Node, trimmed.messageNodes[0])
        assertSame(trimmed, trimmed.updateCurrentMessages(listOf(u1)))
    }
}
