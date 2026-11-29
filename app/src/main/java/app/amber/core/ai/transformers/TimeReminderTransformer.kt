package app.amber.core.ai.transformers

import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.utils.appLocale
import app.amber.core.utils.toLocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.time.toJavaInstant

private const val TIME_GAP_THRESHOLD_SECONDS = 3600L // 1 小时

/**
 * 时间提醒注入转换器
 *
 * 在时间间隔较大的消息之前自动注入 <time_reminder>，帮助 AI 了解对话的时间间隔
 */
object TimeReminderTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!ctx.settings.timeReminderEnabled) return messages
        return applyTimeReminder(messages, ctx.context.appLocale())
    }
}

internal fun applyTimeReminder(
    messages: List<UIMessage>,
    locale: Locale = Locale.getDefault(),
): List<UIMessage> {
    val result = mutableListOf<UIMessage>()
    val tz = TimeZone.currentSystemDefault()

    for (i in messages.indices) {
        val current = messages[i]
        if (i > 0) {
            val previous = messages[i - 1]
            val prevInstant = previous.createdAt.toInstant(tz)
            val currInstant = current.createdAt.toInstant(tz)
            val gapSeconds = (currInstant - prevInstant).inWholeSeconds

            if (gapSeconds > TIME_GAP_THRESHOLD_SECONDS) {
                result.add(buildTimeReminderMessage(gapSeconds, currInstant, locale))
            }
        }
        result.add(current)
    }

    return result
}

private fun buildTimeReminderMessage(gapSeconds: Long, instant: Instant, locale: Locale): UIMessage {
    val javaInstant = instant.toJavaInstant()
    val dayOfWeek = javaInstant.atZone(ZoneId.systemDefault()).dayOfWeek
        .getDisplayName(TextStyle.FULL, locale)
    val timeStr = javaInstant.toLocalDateTime(locale)
    val gapText = formatGap(gapSeconds)
    val content = "<time_reminder>Current time: $dayOfWeek, $timeStr ($gapText since last message)</time_reminder>"
    return UIMessage.user(content)
}

private fun formatGap(seconds: Long): String {
    return when {
        seconds < 3600 -> "${seconds / 60} min"
        seconds < 86400 -> "${seconds / 3600} h"
        else -> "${seconds / 86400} d"
    }
}

private val CURRENT_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

/**
 * 每轮向末尾用户消息瞬态附带当前本机时间（日期、时分秒、星期、时区），
 * 不落库且不修改 SYSTEM 提示词缓存前缀，避免模型问时间时误去联网搜索。
 */
object CurrentTimeTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!ctx.settings.injectCurrentTimePerTurn) return messages
        return applyCurrentTimeContext(
            messages = messages,
            now = ZonedDateTime.now(),
            locale = ctx.context.appLocale(),
        )
    }
}

internal fun applyCurrentTimeContext(
    messages: List<UIMessage>,
    now: ZonedDateTime = ZonedDateTime.now(),
    locale: Locale = Locale.getDefault(),
): List<UIMessage> {
    val targetIndex = messages.indexOfLast { it.role == MessageRole.USER }
    if (targetIndex < 0) return messages
    val weekday = now.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
    val formatted = now.withNano(0).format(CURRENT_TIME_FORMATTER)
    val zoneId = now.zone.id
    val offset = now.offset.id
    val timeTag = "<current_time>$formatted $weekday ($zoneId, UTC$offset)</current_time>\n\n"
    val target = messages[targetIndex]
    val updatedParts = buildList {
        add(UIMessagePart.Text(timeTag))
        addAll(target.parts)
    }
    return messages.mapIndexed { idx, msg ->
        if (idx == targetIndex) target.copy(parts = updatedParts) else msg
    }
}
