package app.amber.feature.cron

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class LocalProactiveMainBridgeTest {

    @Test
    fun formatMainConversationRecentContextSkipsEphemeralAndVirtualScreenIntermediateAndBoundsOutput() {
        val conv = Conversation(
            id = Uuid.random(),
            assistantId = AMBER_AGENT_ID,
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("前天聊的旧事")),
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("中间隐藏虚拟屏步骤")),
                        virtualScreenRunId = "vs-1",
                        virtualScreenResult = false,
                    ),
                ),
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("临时插话回执")),
                        annotations = listOf(UIMessageAnnotation.LiveInterjection(kind = "steer_ack")),
                    ),
                ),
                MessageNode.of(UIMessage.user("明天早上提醒我整理董思伽的表格")),
                MessageNode.of(UIMessage.assistant("没问题，明天一早提醒你。")),
            ),
        )

        val formatted = formatMainConversationRecentContext(conv, maxMessages = 3)!!
        assertFalse(formatted.contains("中间隐藏虚拟屏步骤"))
        assertFalse(formatted.contains("临时插话回执"))
        assertTrue(formatted.contains("[用户] 明天早上提醒我整理董思伽的表格"))
        assertTrue(formatted.contains("[助手] 没问题，明天一早提醒你。"))
        assertTrue(formatted.indexOf("明天早上提醒") < formatted.indexOf("没问题"))
    }

    @Test
    fun silentTaskReadoutMatchesOnlyScheduledOrHeartbeatTurns() {
        val ordinary = UIMessage.user("状态")
        fun reply(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))
        for (key in listOf("cron_task_id", "heartbeat_id")) {
            val metadata = kotlinx.serialization.json.buildJsonObject { put(key, kotlinx.serialization.json.JsonPrimitive("task")) }
            val trigger = ordinary.copy(parts = listOf(UIMessagePart.Text("检查", metadata = metadata)))
            assertTrue(isSilentTaskReadout(trigger, reply("HEARTBEAT_OK")))
            assertTrue(isSilentTaskReadout(trigger, reply("无变化。")))
            assertFalse(isSilentTaskReadout(trigger, reply("明天开会")))
        }
        assertFalse(isSilentTaskReadout(ordinary, reply("无变化。")))
    }

    @Test
    fun silentProactiveSentinelsAreDetectedCleanly() {
        assertTrue(isSilentProactiveReply(null))
        assertTrue(isSilentProactiveReply("   "))
        assertTrue(isSilentProactiveReply("HEARTBEAT_OK"))
        assertTrue(isSilentProactiveReply("heartbeat_ok."))
        assertTrue(isSilentProactiveReply("无变化。"))
        assertFalse(isSilentProactiveReply("今日有 2 场重要会议需要提前准备。"))
    }

    @Test
    fun projectedMessageFormatsTitleOnceAndGeneratesStableDeterministicIds() {
        assertEquals(
            "【每日简报】\n\n早安，今天天气晴。",
            formatProjectedProactiveMessage("每日简报", "早安，今天天气晴。"),
        )
        assertEquals(
            "【每日简报】\n\n已经带标题了。",
            formatProjectedProactiveMessage("每日简报", "【每日简报】\n\n已经带标题了。"),
        )
        assertEquals(
            "纯巡检内容",
            formatProjectedProactiveMessage(null, "纯巡检内容"),
        )

        val idA = deterministicLocalProactiveMessageId("cron:task-1:run-1")
        val idA2 = deterministicLocalProactiveMessageId("cron:task-1:run-1")
        val idB = deterministicLocalProactiveMessageId("cron:task-1:run-2")
        assertEquals(idA, idA2)
        assertNotEquals(idA, idB)
    }

    @Test
    fun sameTaskResultsDoNotFeedBackThroughRecentContextWhileHeartbeatKeepsItsContext() {
        val metadata = kotlinx.serialization.json.buildJsonObject {
            put(CRON_CARD_KEY, kotlinx.serialization.json.buildJsonObject {
                put("taskId", kotlinx.serialization.json.JsonPrimitive("one"))
            })
        }
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("昨天的报告", metadata)))
        val conversation = Conversation(assistantId = AMBER_AGENT_ID, messageNodes = listOf(MessageNode.of(message)))
        assertNull(formatMainConversationRecentContext(conversation, excludeCronId = "one"))
        assertEquals("[助手] 昨天的报告", formatMainConversationRecentContext(conversation))
        assertEquals("[助手] 昨天的报告", formatMainConversationRecentContext(conversation, excludeCronId = "two"))
    }

    @Test
    fun legacyCronOriginsExcludeOnlyThisTaskFromItsRecentContext() {
        val id = Uuid.random()
        fun delivered(task: String) = MessageNode.of(UIMessage.assistant(task).copy(
            originRef = MessageOriginRef(id.toString(), LOCAL_ORIGIN_LEDGER_ID, "local-proactive:cron:$task:run"),
        ))
        val conversation = Conversation(id, AMBER_AGENT_ID, messageNodes = listOf(delivered("one"), delivered("one-more")))
        assertEquals("[助手] one-more", formatMainConversationRecentContext(conversation, excludeCronId = "one"))
        assertEquals("[助手] one\n[助手] one-more", formatMainConversationRecentContext(conversation))
    }

    @Test
    fun proactiveRunReplyTextPreservesParagraphs() {
        val msg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("第一段。\n\n第二段。")),
        )
        val conv = Conversation(
            id = Uuid.random(),
            assistantId = AMBER_AGENT_ID,
            messageNodes = listOf(MessageNode.of(msg)),
        )
        assertEquals("第一段。\n\n第二段。", conv.proactiveRunReplyText(msg.id.toString()))
        assertNull(conv.proactiveRunReplyText(Uuid.random().toString()))
    }
}
