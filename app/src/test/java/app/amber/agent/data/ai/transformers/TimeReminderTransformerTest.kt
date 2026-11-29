package app.amber.core.ai.transformers

import kotlinx.datetime.LocalDateTime
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeReminderTransformerTest {

    private fun userMessage(text: String, createdAt: LocalDateTime) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = createdAt,
    )

    private fun getMessageText(msg: UIMessage): String =
        msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    @Test
    fun `single message should not inject time reminder`() {
        val messages = listOf(userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)))
        val result = applyTimeReminder(messages)
        assertEquals(1, result.size)
    }

    @Test
    fun `gap less than 1 hour should not inject`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 10, 30, 0)), // 30 分钟
        )
        val result = applyTimeReminder(messages)
        assertEquals(2, result.size)
    }

    @Test
    fun `gap exactly 1 hour should not inject`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 11, 0, 0)), // 恰好 1 小时
        )
        val result = applyTimeReminder(messages)
        assertEquals(2, result.size)
    }

    @Test
    fun `gap more than 1 hour should inject time reminder before second message`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 12, 0, 0)), // 2 小时
        )
        val result = applyTimeReminder(messages)
        assertEquals(3, result.size)
        // 注入消息在原第二条之前
        val injected = getMessageText(result[1])
        assertTrue(injected.contains("<time_reminder>"))
        assertTrue(injected.contains("since last message"))
        assertEquals("World", getMessageText(result[2]))
    }

    @Test
    fun `injected message should contain day of week and gap in hours`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 12, 0, 0)), // 2 小时
        )
        val result = applyTimeReminder(messages)
        val injected = getMessageText(result[1])
        // 星期几和时间之间有逗号分隔
        assertTrue(injected.contains(","))
        assertTrue(injected.contains("2 h since last message"))
    }

    @Test
    fun `gap in days should format correctly`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 20, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 10, 0, 0)), // 2 天
        )
        val result = applyTimeReminder(messages)
        val injected = getMessageText(result[1])
        assertTrue(injected.contains("2 d since last message"))
    }

    @Test
    fun `multiple large gaps should inject multiple reminders`() {
        val messages = listOf(
            userMessage("Msg 1", LocalDateTime(2026, 2, 20, 10, 0, 0)),
            userMessage("Msg 2", LocalDateTime(2026, 2, 21, 10, 0, 0)), // 1 天
            userMessage("Msg 3", LocalDateTime(2026, 2, 22, 10, 0, 0)), // 1 天
        )
        val result = applyTimeReminder(messages)
        assertEquals(5, result.size) // 3 条原始 + 2 条注入
        assertTrue(getMessageText(result[0]) == "Msg 1")
        assertTrue(getMessageText(result[1]).contains("<time_reminder>"))
        assertTrue(getMessageText(result[2]) == "Msg 2")
        assertTrue(getMessageText(result[3]).contains("<time_reminder>"))
        assertTrue(getMessageText(result[4]) == "Msg 3")
    }

    @Test
    fun `empty messages should return empty`() {
        val result = applyTimeReminder(emptyList())
        assertEquals(0, result.size)
    }

    @Test
    fun `current time context prepends device timestamp on last user message without touching system prompt`() {
        val system = UIMessage.system("You are Amber")
        val firstUser = UIMessage.user("早安")
        val assistant = UIMessage.assistant("早")
        val latestUser = UIMessage.user("现在几点啦")
        val now = java.time.ZonedDateTime.of(2026, 11, 30, 0, 16, 42, 0, java.time.ZoneId.of("Asia/Shanghai"))

        val result = applyCurrentTimeContext(
            messages = listOf(system, firstUser, assistant, latestUser),
            now = now,
            locale = java.util.Locale.SIMPLIFIED_CHINESE,
        )

        assertEquals(4, result.size)
        assertEquals("You are Amber", getMessageText(result[0]))
        assertEquals("早安", getMessageText(result[1]))
        val injected = getMessageText(result[3])
        assertTrue(injected.contains("<current_time>2026-11-30 00:16:42 星期一 (Asia/Shanghai, UTC+08:00)</current_time>"))
        assertTrue(injected.endsWith("现在几点啦"))
        assertTrue(app.amber.feature.tools.ToolExposureState.isResidentTool("get_time_info", null))
    }
}
