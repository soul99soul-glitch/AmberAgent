package app.amber.feature.ui.pages.personalagent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.CloudSilentNote
import app.amber.feature.macgateway.isLegacySilentNote
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveEventMeta
import app.amber.feature.notes.AgentNoteSourceKind
import app.amber.feature.notes.AgentNotesState
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.ui.components.richtext.MarkdownBlock
import app.amber.feature.ui.theme.AmberTokens
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageCircle
import com.composables.icons.lucide.NotebookPen
import com.composables.icons.lucide.Pin
import kotlin.math.abs
import kotlin.uuid.Uuid

@Immutable
internal data class NotesWallEntry(
    val id: String,
    val rawId: String,
    val isCloudCard: Boolean,
    val authorBotId: String? = null,
    val authorName: String,
    val authorAvatarEmoji: String? = null,
    val authorAvatarPath: String? = null,
    val isMainPersona: Boolean = true,
    val title: String,
    val body: String,
    val createdAtMs: Long = 0L,
    val conversationId: String? = null,
    val pinned: Boolean = false,
    val read: Boolean = false,
    val sourceKind: AgentNoteSourceKind = AgentNoteSourceKind.BOT_NOTE,
    val cloudCard: ProactiveCard? = null,
    val previewBody: AnnotatedString = AnnotatedString(""),
    val bodyDiffersFromTitle: Boolean = false,
)

@Immutable
internal data class NotesWallProjection(
    val focusNote: NotesWallEntry? = null,
    val gridNotes: List<NotesWallEntry> = emptyList(),
    val unreadCount: Int = 0,
) {
    val isEmpty: Boolean
        get() = focusNote == null && gridNotes.isEmpty()

    fun findById(id: String?): NotesWallEntry? {
        if (id == null) return null
        if (focusNote?.id == id) return focusNote
        return gridNotes.firstOrNull { it.id == id }
    }
}

private val NOTE_UUID_INLINE = Regex(
    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
)
private val NOTE_HORIZONTAL_SPACES = Regex("[ \\t]{2,}")
private val NOTE_MULTI_WHITESPACE = Regex("\\s{2,}")
private val NOTE_FENCE_LINE = Regex("^\\s*(```|~~~).*$")
private val NOTE_HORIZONTAL_RULE = Regex("^\\s*([-*_])\\s*(?:\\1\\s*){2,}$")
private val NOTE_HEADING_PREFIX = Regex("^\\s*#{1,6}\\s+")
private val NOTE_HEADING_SUFFIX = Regex("\\s+#+\\s*$")
private val NOTE_BLOCKQUOTE_PREFIX = Regex("^\\s*(?:>\\s?)+")
private val NOTE_TASK_LIST_PREFIX = Regex("^\\s*[-*+]\\s+\\[([ xX])]\\s+")
private val NOTE_BULLET_LIST_PREFIX = Regex("^\\s*[-*+]\\s+")
private const val NOTE_MARKDOWN_ESCAPABLE_CHARS = "\\*`_[]()~#>"

private fun sanitizeNoteBody(raw: String): String = raw
    .replace(NOTE_UUID_INLINE, "")
    .replace(NOTE_HORIZONTAL_SPACES, " ")
    .trim()

/**
 * Strips raw Markdown syntax into a clean single-line string for titles and equality checks.
 */
internal fun stripNoteMarkdownSyntax(raw: String): String = stripFormattedPreviewToSingleLine(
    formatNotePreviewMarkdown(raw).text,
)

private fun stripFormattedPreviewToSingleLine(formattedText: String): String = formattedText
    .replace('\n', ' ')
    .replace(NOTE_MULTI_WHITESPACE, " ")
    .trim()

private fun applyNotePreviewTheme(
    base: AnnotatedString,
    boldColor: Color,
    codeBackground: Color,
): AnnotatedString {
    if (base.spanStyles.isEmpty()) return base
    val themedSpans = base.spanStyles.map { range ->
        val item = range.item
        val nextColor = if (item.fontWeight == FontWeight.SemiBold && item.color == Color.Unspecified) {
            boldColor
        } else {
            item.color
        }
        val nextBg = if (item.fontFamily == FontFamily.Monospace && item.background == Color.Unspecified) {
            codeBackground
        } else {
            item.background
        }
        if (nextColor == item.color && nextBg == item.background) {
            range
        } else {
            range.copy(item = item.copy(color = nextColor, background = nextBg))
        }
    }
    return AnnotatedString(
        text = base.text,
        spanStyles = themedSpans,
        paragraphStyles = base.paragraphStyles,
    )
}

/**
 * Converts Markdown note content into a clean, compact [AnnotatedString] preview suitable for
 * postcard & staggered sticky-note cards (bold, italic, inline code, links, headings, lists)
 * without leaking raw `**`, `###`, `` ` ``, or `[label](url)` markers.
 */
internal fun formatNotePreviewMarkdown(
    raw: String,
    boldColor: Color = Color.Unspecified,
    codeBackground: Color = Color.Unspecified,
): AnnotatedString {
    if (raw.isBlank()) return AnnotatedString("")
    val boldStyle = SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor)
    val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
    val boldItalicStyle = SpanStyle(
        fontWeight = FontWeight.SemiBold,
        fontStyle = FontStyle.Italic,
        color = boldColor,
    )
    val strikeStyle = SpanStyle(textDecoration = TextDecoration.LineThrough)
    val codeStyle = SpanStyle(
        fontFamily = FontFamily.Monospace,
        background = codeBackground,
    )

    val cleanedLines = mutableListOf<Pair<String, Boolean>>() // (line, isCodeFenceContent)
    var inCodeFence = false
    raw.replace("\r\n", "\n").replace('\r', '\n').lineSequence().forEach { line ->
        if (NOTE_FENCE_LINE.matches(line)) {
            inCodeFence = !inCodeFence
            return@forEach
        }
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@forEach
        if (inCodeFence) {
            cleanedLines += trimmed to true
            return@forEach
        }
        if (NOTE_HORIZONTAL_RULE.matches(trimmed)) return@forEach

        var normalized = trimmed
        normalized = NOTE_BLOCKQUOTE_PREFIX.replace(normalized, "").trimStart()
        if (NOTE_HEADING_PREFIX.containsMatchIn(normalized)) {
            normalized = NOTE_HEADING_PREFIX.replace(normalized, "")
            normalized = NOTE_HEADING_SUFFIX.replace(normalized, "").trim()
        } else {
            val taskMatch = NOTE_TASK_LIST_PREFIX.find(normalized)
            if (taskMatch != null) {
                val checked = taskMatch.groupValues[1].equals("x", ignoreCase = true)
                val prefix = if (checked) "✓ " else "○ "
                normalized = prefix + normalized.substring(taskMatch.range.last + 1).trimStart()
            } else if (NOTE_BULLET_LIST_PREFIX.containsMatchIn(normalized)) {
                normalized = "• " + NOTE_BULLET_LIST_PREFIX.replace(normalized, "").trimStart()
            }
        }
        if (normalized.isNotEmpty()) {
            cleanedLines += normalized to false
        }
    }

    return buildAnnotatedString {
        cleanedLines.forEachIndexed { index, (line, isCode) ->
            if (index > 0) append('\n')
            if (isCode) {
                withStyle(codeStyle) { append(line) }
            } else {
                appendInlineNoteMarkdown(
                    text = line,
                    boldStyle = boldStyle,
                    italicStyle = italicStyle,
                    boldItalicStyle = boldItalicStyle,
                    strikeStyle = strikeStyle,
                    codeStyle = codeStyle,
                )
            }
        }
    }
}

private fun AnnotatedString.Builder.appendInlineNoteMarkdown(
    text: String,
    boldStyle: SpanStyle,
    italicStyle: SpanStyle,
    boldItalicStyle: SpanStyle,
    strikeStyle: SpanStyle,
    codeStyle: SpanStyle,
) {
    val len = text.length
    var i = 0
    while (i < len) {
        val ch = text[i]
        // 1. Escaped punctuation
        if (ch == '\\' && i + 1 < len && text[i + 1] in NOTE_MARKDOWN_ESCAPABLE_CHARS) {
            append(text[i + 1])
            i += 2
            continue
        }
        // 2. Inline code (`...` or ``...``)
        if (ch == '`') {
            var tickCount = 1
            while (i + tickCount < len && text[i + tickCount] == '`') tickCount++
            val closingDelim = "`".repeat(tickCount)
            val close = text.indexOf(closingDelim, startIndex = i + tickCount)
            if (close > i + tickCount) {
                withStyle(codeStyle) {
                    append(text.substring(i + tickCount, close).trim())
                }
                i = close + tickCount
            } else {
                append(closingDelim)
                i += tickCount
            }
            continue
        }
        // 3. Image ![alt](url) -> alt text
        if (ch == '!' && i + 1 < len && text[i + 1] == '[') {
            val bounds = findNoteMarkdownLinkBounds(text, i + 1)
            if (bounds != null) {
                val alt = text.substring(i + 2, bounds.first).trim()
                if (alt.isNotEmpty()) append(alt)
                i = bounds.second + 1
                continue
            }
        }
        // 4. Link [label](url) -> styled label
        if (ch == '[') {
            val bounds = findNoteMarkdownLinkBounds(text, i)
            if (bounds != null) {
                appendInlineNoteMarkdown(
                    text = text.substring(i + 1, bounds.first),
                    boldStyle = boldStyle,
                    italicStyle = italicStyle,
                    boldItalicStyle = boldItalicStyle,
                    strikeStyle = strikeStyle,
                    codeStyle = codeStyle,
                )
                i = bounds.second + 1
                continue
            }
        }
        // 5. Bold + italic (***...*** / ___...___)
        if ((text.startsWith("***", i) || (text.startsWith("___", i) && isNoteUnderscoreBoundaryStart(text, i))) &&
            i + 3 < len && !text[i + 3].isWhitespace()
        ) {
            val delim = text.substring(i, i + 3)
            val close = findNoteClosingDelimiter(text, delim, i + 3, checkUnderscoreBoundary = delim[0] == '_')
            if (close > i + 3) {
                withStyle(boldItalicStyle) {
                    appendInlineNoteMarkdown(
                        text = text.substring(i + 3, close),
                        boldStyle = boldStyle,
                        italicStyle = italicStyle,
                        boldItalicStyle = boldItalicStyle,
                        strikeStyle = strikeStyle,
                        codeStyle = codeStyle,
                    )
                }
                i = close + 3
                continue
            }
        }
        // 6. Bold (**...** / __...__)
        if ((text.startsWith("**", i) || (text.startsWith("__", i) && isNoteUnderscoreBoundaryStart(text, i))) &&
            i + 2 < len && !text[i + 2].isWhitespace()
        ) {
            val delim = text.substring(i, i + 2)
            val close = findNoteClosingDelimiter(text, delim, i + 2, checkUnderscoreBoundary = delim[0] == '_')
            if (close > i + 2) {
                withStyle(boldStyle) {
                    appendInlineNoteMarkdown(
                        text = text.substring(i + 2, close),
                        boldStyle = boldStyle,
                        italicStyle = italicStyle,
                        boldItalicStyle = boldItalicStyle,
                        strikeStyle = strikeStyle,
                        codeStyle = codeStyle,
                    )
                }
                i = close + 2
                continue
            }
        }
        // 7. Strikethrough (~~...~~)
        if (text.startsWith("~~", i) && i + 2 < len && !text[i + 2].isWhitespace()) {
            val close = findNoteClosingDelimiter(text, "~~", i + 2, checkUnderscoreBoundary = false)
            if (close > i + 2) {
                withStyle(strikeStyle) {
                    appendInlineNoteMarkdown(
                        text = text.substring(i + 2, close),
                        boldStyle = boldStyle,
                        italicStyle = italicStyle,
                        boldItalicStyle = boldItalicStyle,
                        strikeStyle = strikeStyle,
                        codeStyle = codeStyle,
                    )
                }
                i = close + 2
                continue
            }
        }
        // 8. Italic (*...* / _..._)
        if (((ch == '*' && i + 1 < len && text[i + 1] != '*') ||
                (ch == '_' && isNoteUnderscoreBoundaryStart(text, i) && i + 1 < len && text[i + 1] != '_')) &&
            !text[i + 1].isWhitespace()
        ) {
            val close = findNoteClosingSingleMarker(text, ch, i + 1, checkUnderscoreBoundary = ch == '_')
            if (close > i + 1) {
                withStyle(italicStyle) {
                    appendInlineNoteMarkdown(
                        text = text.substring(i + 1, close),
                        boldStyle = boldStyle,
                        italicStyle = italicStyle,
                        boldItalicStyle = boldItalicStyle,
                        strikeStyle = strikeStyle,
                        codeStyle = codeStyle,
                    )
                }
                i = close + 1
                continue
            }
        }
        append(ch)
        i++
    }
}

private fun isNoteUnderscoreBoundaryStart(text: String, index: Int): Boolean =
    index == 0 || !text[index - 1].isLetterOrDigit()

private fun isNoteUnderscoreBoundaryEnd(text: String, endExclusive: Int): Boolean =
    endExclusive >= text.length || !text[endExclusive].isLetterOrDigit()

private fun findNoteClosingDelimiter(
    text: String,
    delim: String,
    startIndex: Int,
    checkUnderscoreBoundary: Boolean,
): Int {
    var cursor = startIndex
    while (cursor < text.length) {
        val candidate = text.indexOf(delim, startIndex = cursor)
        if (candidate < 0) return -1
        val precededByEscape = candidate > 0 && text[candidate - 1] == '\\'
        val precededBySpace = candidate > startIndex && text[candidate - 1].isWhitespace()
        val boundaryOk = !checkUnderscoreBoundary || isNoteUnderscoreBoundaryEnd(text, candidate + delim.length)
        if (!precededByEscape && !precededBySpace && boundaryOk) {
            return candidate
        }
        cursor = candidate + 1
    }
    return -1
}

private fun findNoteClosingSingleMarker(
    text: String,
    marker: Char,
    startIndex: Int,
    checkUnderscoreBoundary: Boolean,
): Int {
    var cursor = startIndex
    while (cursor < text.length) {
        val candidate = text.indexOf(marker, startIndex = cursor)
        if (candidate < 0) return -1
        val isDouble = (candidate + 1 < text.length && text[candidate + 1] == marker) ||
            (candidate > startIndex && text[candidate - 1] == marker)
        val precededByEscape = candidate > 0 && text[candidate - 1] == '\\'
        val precededBySpace = candidate > startIndex && text[candidate - 1].isWhitespace()
        val boundaryOk = !checkUnderscoreBoundary || isNoteUnderscoreBoundaryEnd(text, candidate + 1)
        if (!isDouble && !precededByEscape && !precededBySpace && boundaryOk) {
            return candidate
        }
        cursor = candidate + 1
    }
    return -1
}

private fun findNoteMarkdownLinkBounds(text: String, openBracketIndex: Int): Pair<Int, Int>? {
    val len = text.length
    var i = openBracketIndex + 1
    var bracketDepth = 1
    while (i < len && bracketDepth > 0) {
        when (text[i]) {
            '\\' -> i += 2
            '[' -> {
                bracketDepth++
                i++
            }
            ']' -> {
                bracketDepth--
                if (bracketDepth == 0) break
                i++
            }
            else -> i++
        }
    }
    if (bracketDepth != 0 || i + 1 >= len || text[i + 1] != '(') return null
    val closeBracketIndex = i
    var j = closeBracketIndex + 2
    var parenDepth = 1
    while (j < len && parenDepth > 0) {
        when (text[j]) {
            '\\' -> j += 2
            '(' -> {
                parenDepth++
                j++
            }
            ')' -> {
                parenDepth--
                if (parenDepth == 0) return closeBracketIndex to j
                j++
            }
            else -> j++
        }
    }
    return null
}

private fun String?.validNoteConvId(): String? {
    val clean = this?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (runCatching { Uuid.parse(clean) }.isSuccess) clean else null
}

internal const val NOTES_WALL_INSIGHT_RETENTION_MS: Long = 72L * 3_600_000L
internal const val NOTES_WALL_PREP_CARD_TTL_MS: Long = 2L * 3_600_000L
internal const val NOTES_WALL_CLOUD_MAX_AGE_MS: Long = 7L * 86_400_000L
internal const val NOTES_WALL_MAX_GRID_NOTES: Int = 12

private val COUNTDOWN_MINUTES_REGEX = Regex("(?:约\\s*)?(\\d{1,3})\\s*分钟后(?:开始)?")
private val COUNTDOWN_TITLE_TAIL_REGEX = Regex("\\s*(?:\\d{1,3}\\s*分钟后开始|即将开始|马上开始).*$")
private val SCHEDULE_BODY_TIME_REGEX = Regex("将在\\s*\\d{1,2}:\\d{2}.*$")
private val DATE_MONTH_DAY_REGEX = Regex("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]")
private val DATE_DAY_ONLY_REGEX = Regex("(?<!\\d)(\\d{1,2})\\s*[日号]")
private val WEEKDAY_REGEX = Regex("(?:周|星期|礼拜)([一二三四五六日天])")
private val ASCII_WORD_REGEX = Regex("[a-z0-9]{2,}")
private val CJK_RUN_REGEX = Regex("[\\u4E00-\\u9FFF]{2,}")
private val NON_ALNUM_CJK_REGEX = Regex("[^\\u4E00-\\u9FFFa-zA-Z0-9]+")

private val INSIGHT_SOURCE_LABELS = setOf("洞察留言", "主动关怀")
private val INSIGHT_CATEGORIES = setOf(
    "PROACTIVE_INSIGHT",
    "INSIGHT_CHECKIN",
    "CARE_CHECKIN",
    "INSIGHT",
    "CARE",
)
private val SCHEDULE_SOURCE_LABELS = setOf("日程提醒", "日程冲突", "会前准备", "约定提醒")
private val SCHEDULE_CATEGORIES = setOf("CALENDAR", "SCHEDULE", "PREP", "COMMITMENT", "REMINDER")

private val CONVERSATIONAL_FILLERS: List<String> = listOf(
    "就剩两天了", "就剩一天了", "头天晚上", "可甭忘了", "可别忘了", "别耽误了",
    "今儿个", "今黑儿", "甭忘了", "别忘了", "别耽误", "有两样", "这几样",
    "宝宝", "恁那", "甭忘", "别忘", "还得", "这周", "本周", "今晚", "明晚",
    "今早", "明早", "两样", "几样", "记得", "提醒", "注意", "千万", "不要",
    "可别", "可甭", "一下", "一点", "咧", "啊", "呢", "吧", "呀", "嘛", "哈",
)

private val GENERIC_CJK_STOP_BIGRAMS: Set<String> = setOf(
    "今天", "明天", "昨天", "晚上", "下午", "上午", "早上", "凌晨", "时候", "时间",
    "东西", "事情", "情况", "方面", "下来", "起来", "出去", "回来", "还有", "还是",
    "就是", "这个", "那个", "这些", "那些", "可以", "已经", "应该", "容易", "比较",
    "可能", "目前", "现在", "最近", "准备", "安排", "开始", "结束", "分钟", "小时",
    "两场", "一遍", "再来", "连着", "怕是", "后半", "半夜", "往后", "见着", "摆出",
    "出来", "别漏", "揣上", "剩下", "两天", "一天", "有点", "一些", "一个", "一样",
    "消息", "动态", "留言", "发现", "提醒", "建议", "关注", "留意",
)

internal fun isInsightCloudMeta(meta: ProactiveEventMeta?): Boolean {
    if (meta == null) return false
    val label = meta.sourceLabel.trim()
    if (label in INSIGHT_SOURCE_LABELS) return true
    val category = meta.category.trim().uppercase()
    if (category in INSIGHT_CATEGORIES) return true
    val topic = meta.topicKey.trim().lowercase()
    return topic.startsWith("insight:") || topic.startsWith("care:")
}

internal fun isCountdownPrepCloudCard(
    card: ProactiveCard,
    cleanTitle: String,
    cleanBody: String,
): Boolean {
    val topic = card.meta.topicKey.trim().lowercase()
    if (topic.startsWith("prep:event:")) return true
    return COUNTDOWN_MINUTES_REGEX.containsMatchIn(cleanTitle) ||
        COUNTDOWN_MINUTES_REGEX.containsMatchIn(cleanBody)
}

private fun extractCountdownMinutes(title: String, body: String): Int? {
    val match = COUNTDOWN_MINUTES_REGEX.find(title) ?: COUNTDOWN_MINUTES_REGEX.find(body)
    return match?.groupValues?.getOrNull(1)?.toIntOrNull()
}

private fun isScheduleReminderEntry(entry: NotesWallEntry): Boolean {
    val card = entry.cloudCard ?: return false
    val topic = card.meta.topicKey.trim().lowercase()
    if (topic.startsWith("prep:event:") ||
        topic.startsWith("calendar:") ||
        topic.startsWith("schedule:") ||
        topic.startsWith("reminder:")
    ) {
        return true
    }
    if (card.meta.sourceLabel.trim() in SCHEDULE_SOURCE_LABELS) return true
    if (card.meta.category.trim().uppercase() in SCHEDULE_CATEGORIES) return true
    return COUNTDOWN_MINUTES_REGEX.containsMatchIn(entry.title) ||
        COUNTDOWN_MINUTES_REGEX.containsMatchIn(entry.body)
}

private fun isInsightLikeEntry(entry: NotesWallEntry): Boolean =
    isInsightCloudMeta(entry.cloudCard?.meta)

private fun isCloudCardExpired(
    card: ProactiveCard,
    cleanTitle: String,
    cleanBody: String,
    createdAtMs: Long,
    nowMs: Long,
): Boolean {
    if (nowMs <= 0L) return false
    val expiresAtMs = card.meta.expiresAtMs?.takeIf { it > 0L }
    if (isInsightCloudMeta(card.meta)) {
        val floorExpiry = if (createdAtMs > 0L) createdAtMs + NOTES_WALL_INSIGHT_RETENTION_MS else null
        val effectiveExpiry = when {
            expiresAtMs != null && floorExpiry != null -> maxOf(expiresAtMs, floorExpiry)
            expiresAtMs != null -> expiresAtMs
            else -> floorExpiry
        }
        if (effectiveExpiry != null && nowMs >= effectiveExpiry) return true
        return createdAtMs > 0L && nowMs > createdAtMs + NOTES_WALL_CLOUD_MAX_AGE_MS
    }

    if (isCountdownPrepCloudCard(card, cleanTitle, cleanBody)) {
        if (expiresAtMs != null && nowMs >= expiresAtMs) return true
        if (createdAtMs > 0L) {
            val countdownMin = extractCountdownMinutes(cleanTitle, cleanBody)
            val ttlMs = if (countdownMin != null) {
                ((countdownMin.coerceAtLeast(0) + 15L) * 60_000L)
                    .coerceIn(30L * 60_000L, NOTES_WALL_PREP_CARD_TTL_MS)
            } else {
                NOTES_WALL_PREP_CARD_TTL_MS
            }
            if (nowMs >= createdAtMs + ttlMs) return true
        }
        return createdAtMs > 0L && nowMs > createdAtMs + NOTES_WALL_CLOUD_MAX_AGE_MS
    }

    if (expiresAtMs != null && nowMs >= expiresAtMs) return true
    return createdAtMs > 0L && nowMs > createdAtMs + NOTES_WALL_CLOUD_MAX_AGE_MS
}

private fun stripConversationalFillers(raw: String): String {
    var text = raw
    for (filler in CONVERSATIONAL_FILLERS) {
        if (text.contains(filler)) {
            text = text.replace(filler, " ")
        }
    }
    return text
}

private fun extractDayAnchors(raw: String): Set<String> {
    val anchors = LinkedHashSet<String>()
    DATE_MONTH_DAY_REGEX.findAll(raw).forEach { match ->
        val month = match.groupValues[1].toIntOrNull()
        val day = match.groupValues[2].toIntOrNull()
        if (month != null && day != null && month in 1..12 && day in 1..31) {
            anchors.add("m:$month-$day")
            anchors.add("d:$day")
        }
    }
    DATE_DAY_ONLY_REGEX.findAll(raw).forEach { match ->
        val day = match.groupValues[1].toIntOrNull()
        if (day != null && day in 1..31) {
            anchors.add("d:$day")
        }
    }
    WEEKDAY_REGEX.findAll(raw).forEach { match ->
        val rawDay = match.groupValues[1]
        val normalized = if (rawDay == "天") "日" else rawDay
        anchors.add("w:$normalized")
    }
    return anchors
}

private fun stripDayAnchorWords(raw: String): String = raw
    .replace(DATE_MONTH_DAY_REGEX, " ")
    .replace(DATE_DAY_ONLY_REGEX, " ")
    .replace(WEEKDAY_REGEX, " ")

private fun normalizeCompactTitle(raw: String): String =
    NON_ALNUM_CJK_REGEX.replace(stripConversationalFillers(raw).lowercase(), "")

private fun normalizeScheduleTitleCore(raw: String): String {
    val noTail = COUNTDOWN_TITLE_TAIL_REGEX.replace(raw, "")
        .replace(SCHEDULE_BODY_TIME_REGEX, "")
    return NON_ALNUM_CJK_REGEX.replace(noTail.lowercase(), "")
}

private fun extractSalientTokens(raw: String, dropDayAnchors: Boolean = false): Set<String> {
    var cleaned = stripConversationalFillers(raw)
    if (dropDayAnchors) {
        cleaned = stripDayAnchorWords(cleaned)
    }
    val tokens = LinkedHashSet<String>()
    ASCII_WORD_REGEX.findAll(cleaned.lowercase()).forEach { match ->
        tokens.add(match.value)
    }
    CJK_RUN_REGEX.findAll(cleaned).forEach { match ->
        val run = match.value
        for (i in 0 until run.length - 1) {
            val bigram = run.substring(i, i + 2)
            if (bigram !in GENERIC_CJK_STOP_BIGRAMS) {
                tokens.add(bigram)
            }
        }
    }
    return tokens
}

private fun countNonOverlappingSharedTokens(
    sharedTokens: Set<String>,
    sourceText: String,
): Int {
    if (sharedTokens.isEmpty()) return 0
    val lower = sourceText.lowercase()
    val spans = mutableListOf<IntRange>()
    for (token in sharedTokens.sortedByDescending { it.length }) {
        var idx = lower.indexOf(token)
        while (idx >= 0) {
            val range = idx until (idx + token.length)
            if (spans.none { it.first <= range.last && range.first <= it.last }) {
                spans.add(range)
                break
            }
            idx = lower.indexOf(token, idx + 1)
        }
    }
    return spans.size
}

private fun commonPrefixLength(a: String, b: String): Int {
    val limit = minOf(a.length, b.length)
    var i = 0
    while (i < limit && a[i] == b[i]) i++
    return i
}

private fun diceCoefficient(a: Set<String>, b: Set<String>): Double {
    if (a.isEmpty() || b.isEmpty()) return 0.0
    val intersection = a.count { it in b }
    return (2.0 * intersection) / (a.size + b.size)
}

// These features belong to one projection. A candidate can be compared with several winners.
private class NoteMatch(val entry: NotesWallEntry) {
    val topic = entry.cloudCard?.meta?.topicKey?.trim()?.lowercase().orEmpty()
    val insight = isInsightLikeEntry(entry)
    val schedule by lazy(LazyThreadSafetyMode.NONE) { isScheduleReminderEntry(entry) }
    val scheduleTitle by lazy(LazyThreadSafetyMode.NONE) { normalizeScheduleTitleCore(entry.title) }
    val scheduleTokens by lazy(LazyThreadSafetyMode.NONE) { extractSalientTokens(scheduleTitle) }
    val normalizedTitle by lazy(LazyThreadSafetyMode.NONE) { normalizeCompactTitle(entry.title) }
    val titleTokens by lazy(LazyThreadSafetyMode.NONE) { extractSalientTokens(entry.title, dropDayAnchors = true) }
    val fullText by lazy(LazyThreadSafetyMode.NONE) { "${entry.title} ${entry.body}" }
    val fullTokens by lazy(LazyThreadSafetyMode.NONE) { extractSalientTokens(fullText, dropDayAnchors = true) }
    val anchors by lazy(LazyThreadSafetyMode.NONE) { extractDayAnchors(fullText) }
}

private fun isNearDuplicateNotesWallEntry(existing: NoteMatch, candidate: NoteMatch): Boolean {
    val existingTopic = existing.topic
    val candidateTopic = candidate.topic
    if (existingTopic.isNotEmpty() && existingTopic == candidateTopic) {
        return true
    }

    // Schedule / countdown meeting reminder core-title dedup (e.g. "VENICE项目口碑运营会" vs "VENICE项目口碑运营会KO").
    if (existing.schedule && candidate.schedule) {
        val coreA = existing.scheduleTitle
        val coreB = candidate.scheduleTitle
        if (coreA.isNotEmpty() && coreB.isNotEmpty()) {
            if (coreA == coreB) return true
            val shorter = minOf(coreA.length, coreB.length)
            if (shorter >= 5 && (coreA.contains(coreB) || coreB.contains(coreA))) return true
            val coreTokensA = existing.scheduleTokens
            val coreTokensB = candidate.scheduleTokens
            if (diceCoefficient(coreTokensA, coreTokensB) >= 0.70) return true
        }
    }

    val normTitleA = existing.normalizedTitle
    val normTitleB = candidate.normalizedTitle
    if (normTitleA.isNotEmpty() && normTitleB.isNotEmpty()) {
        if (normTitleA == normTitleB) return true
        val minLen = minOf(normTitleA.length, normTitleB.length)
        if (minLen >= 4 && (normTitleA.contains(normTitleB) || normTitleB.contains(normTitleA))) {
            return true
        }
    }

    val titleTokensA = existing.titleTokens
    val titleTokensB = candidate.titleTokens
    if (diceCoefficient(titleTokensA, titleTokensB) >= 0.55) {
        return true
    }

    val fullTextA = existing.fullText
    val fullTokensA = existing.fullTokens
    val fullTokensB = candidate.fullTokens
    if (fullTokensA.isEmpty() || fullTokensB.isEmpty()) return false

    val fullIntersection = fullTokensA.intersect(fullTokensB)
    val fullDice = (2.0 * fullIntersection.size) / (fullTokensA.size + fullTokensB.size)
    val minFullTokens = minOf(fullTokensA.size, fullTokensB.size)
    val fullOverlap = fullIntersection.size.toDouble() / minFullTokens
    val titlePrefix = commonPrefixLength(normTitleA, normTitleB)

    if (titlePrefix >= 4 && (fullDice >= 0.20 || fullOverlap >= 0.26)) return true
    if (fullDice >= 0.34) return true
    if (minFullTokens >= 8 && fullOverlap >= 0.42) return true

    val sharedTitleTokens = titleTokensA.intersect(titleTokensB)
    val sharedTitleNonOverlapping = countNonOverlappingSharedTokens(sharedTitleTokens, existing.entry.title)

    // Date / weekday anchors (e.g. "13号" / "周日") + shared salient topic entity.
    val anchorsA = existing.anchors
    val anchorsB = candidate.anchors
    val sharesDayAnchor = anchorsA.any { it in anchorsB }
    if (sharesDayAnchor) {
        if (sharedTitleTokens.isNotEmpty()) return true
        val titleMeetsBody = titleTokensA.any { it in fullTokensB } || titleTokensB.any { it in fullTokensA }
        if (titleMeetsBody && countNonOverlappingSharedTokens(fullIntersection, fullTextA) >= 2) {
            return true
        }
        if (fullDice >= 0.18 || fullOverlap >= 0.24) return true
    }

    // Without identical day anchor: two distinct shared title entities (e.g. "连轴" + "体检"),
    // or a shared title entity backed by additional shared body entities (e.g. "体检" + "彩排"/"犯困乏力").
    if (sharedTitleNonOverlapping >= 2) return true
    if (sharedTitleTokens.isNotEmpty() && countNonOverlappingSharedTokens(fullIntersection, fullTextA) >= 2) {
        return true
    }
    return false
}

private fun visibleWallEntries(
    sorted: List<NotesWallEntry>,
    nowMs: Long,
    formatPreview: (String) -> AnnotatedString,
): List<NotesWallEntry> {
    val kept = mutableListOf<NotesWallEntry>()
    val winners = mutableListOf<NoteMatch>()
    for (raw in sorted) {
        val body = sanitizeNoteBody(raw.body)
        val title = stripNoteMarkdownSyntax(sanitizeNoteBody(raw.title)).ifEmpty {
            if (raw.isCloudCard) "主动发现" else stripNoteMarkdownSyntax(body.lineSequence().firstOrNull().orEmpty())
        }
        if (title.isEmpty() && body.isEmpty()) continue
        val card = raw.cloudCard
        if (card != null && !raw.pinned && isCloudCardExpired(card, title, body, raw.createdAtMs, nowMs)) continue
        val entry = raw.copy(title = title, body = body)
        if (card != null) {
            val candidate = NoteMatch(entry)
            if (candidate.insight || candidate.schedule) {
                if (!entry.pinned && winners.any { existing ->
                        val sameBucket = if (candidate.insight) existing.insight else existing.schedule
                        val time = existing.entry.createdAtMs
                        existing.entry.conversationId == entry.conversationId && sameBucket && (time == 0L || entry.createdAtMs == 0L ||
                            abs(time - entry.createdAtMs) < NOTES_WALL_INSIGHT_RETENTION_MS) &&
                            isNearDuplicateNotesWallEntry(existing, candidate)
                    }
                ) continue
                winners.add(candidate)
            }
        }
        val preview = formatPreview(body)
        kept.add(entry.copy(
            previewBody = preview,
            bodyDiffersFromTitle = body.isNotBlank() && stripFormattedPreviewToSingleLine(preview.text) != title,
        ))
        // Sorted winners cannot be displaced by a later candidate.
        val first = kept.first()
        val capacity = NOTES_WALL_MAX_GRID_NOTES + if (first.pinned || !first.read) 1 else 0
        if (kept.size == capacity) break
    }
    return kept
}

/**
 * Projects persisted agent notes (Cron / Heartbeat / `leave_note`) and Cloud Proactive cards
 * into a unified, warm human-readable Notes wall:
 * - Expires stale insight (72h), countdown prep (2h / event start), and regular cloud cards (7d); pinned items exempt
 * - Collapses near-duplicate insight & schedule reminder cards (pinned > unread > newest wins)
 * - Promotes the top pinned or unread note to [NotesWallProjection.focusNote] (full-width postcard)
 * - Caps [NotesWallProjection.gridNotes] at [NOTES_WALL_MAX_GRID_NOTES] and keeps [NotesWallProjection.unreadCount] in sync
 */
internal fun buildNotesWallProjection(
    notesState: AgentNotesState,
    cloudCards: List<ProactiveCard>,
    mainConversationId: String = "",
    mainPersonaName: String = AgentSoulStore.DEFAULT_DISPLAY_NAME,
    specialistBots: List<SpecialistBot> = emptyList(),
    nowMs: Long = System.currentTimeMillis(),
    silentNotes: List<CloudSilentNote> = emptyList(),
    formatPreview: (String) -> AnnotatedString = { formatNotePreviewMarkdown(it) },
): NotesWallProjection {
    val resolvedMainName = mainPersonaName.trim().ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME }
    val botsById = specialistBots.associateBy { it.id }
    val allEntries = mutableListOf<NotesWallEntry>()

    // 1. Persisted on-device notes (Cron / Heartbeat / leave_note).
    notesState.notes.forEach { note ->
        if (note.archived) return@forEach
        val liveBot = note.authorBotId?.let(botsById::get)
        val authorName = when {
            liveBot != null -> liveBot.name
            note.isMainPersona -> resolvedMainName
            else -> note.authorName.trim().ifEmpty { resolvedMainName }
        }
        val authorEmoji = when {
            liveBot != null -> liveBot.avatarEmoji
            !note.isMainPersona -> note.authorAvatarEmoji?.takeIf { it.isNotBlank() }
                ?: SpecialistBotStore.DEFAULT_AVATAR_EMOJI
            else -> null
        }

        allEntries += NotesWallEntry(
            id = "note:${note.id}",
            rawId = note.id,
            isCloudCard = false,
            authorBotId = liveBot?.id ?: note.authorBotId,
            authorName = authorName,
            authorAvatarEmoji = authorEmoji,
            authorAvatarPath = liveBot?.avatarPath,
            isMainPersona = note.isMainPersona && liveBot == null,
            title = note.title,
            body = note.body,
            createdAtMs = note.createdAtMs,
            conversationId = note.conversationId.validNoteConvId() ?: liveBot?.conversationId ?: mainConversationId.validNoteConvId(),
            pinned = note.pinned,
            read = note.read,
            sourceKind = note.sourceKind,
        )
    }

    // 2. Cloud Proactive cards projected directly onto the wall (deduplicated by signalId, latest wins).
    val latestBySignalId = LinkedHashMap<String, ProactiveCard>()
    val seen = mutableSetOf<String>()
    cloudCards.forEach { card ->
        val sid = card.signalId.trim()
        if (sid.isEmpty()) return@forEach
        if (card.privateReplyTo == null && card.meta.isLegacySilentNote) {
            when (card.feedbackState?.trim()?.lowercase()) {
                "dismiss", "mute_topic" -> seen.add(sid)
            }
            return@forEach
        }
        val prev = latestBySignalId[sid]
        if (prev == null || card.receivedAt > prev.receivedAt || (card.receivedAt == prev.receivedAt && card.seq >= prev.seq)) {
            latestBySignalId[sid] = card
        }
    }

    latestBySignalId.values.forEach { card ->
        val feedback = card.feedbackState?.trim()?.lowercase()
        if (feedback == "dismiss" || feedback == "mute_topic") return@forEach
        if (card.signalId in notesState.archivedCloudSignalIds) return@forEach

        val owner = card.ownerConversationId ?: mainConversationId
        val bot = specialistBots.firstOrNull { it.conversationId == owner }
        if (owner != mainConversationId && bot == null) return@forEach
        val isRead = feedback != null || card.signalId in notesState.readCloudSignalIds
        val isPinned = card.signalId in notesState.pinnedCloudSignalIds
        allEntries += NotesWallEntry(
            id = "cloud:${card.signalId}",
            rawId = card.signalId,
            isCloudCard = true,
            authorBotId = bot?.id,
            authorName = bot?.name ?: resolvedMainName,
            authorAvatarEmoji = bot?.avatarEmoji,
            authorAvatarPath = bot?.avatarPath,
            isMainPersona = bot == null,
            title = card.meta.title,
            body = card.text,
            createdAtMs = card.receivedAt,
            conversationId = owner.validNoteConvId(),
            pinned = isPinned,
            read = isRead,
            sourceKind = AgentNoteSourceKind.CLOUD_PROACTIVE,
            cloudCard = card,
        )
    }

    // Public silent progress has no dialogue event or feedback target. A delivered card wins.
    seen.addAll(latestBySignalId.keys)
    silentNotes.sortedByDescending { it.recordedAtEpochMs }.forEach { note ->
        val id = note.signalId.trim()
        if (id.isEmpty() || note.isPrivate || id in notesState.archivedCloudSignalIds || !seen.add(id)) return@forEach
        allEntries += NotesWallEntry(
            id = "cloud:$id",
            rawId = id,
            isCloudCard = true,
            authorBotId = null,
            authorName = resolvedMainName,
            authorAvatarEmoji = null,
            isMainPersona = true,
            title = note.title,
            body = note.summary,
            createdAtMs = note.recordedAtEpochMs,
            conversationId = mainConversationId.validNoteConvId(),
            pinned = id in notesState.pinnedCloudSignalIds,
            read = true,
            sourceKind = AgentNoteSourceKind.CLOUD_PROACTIVE,
        )
    }

    val sorted = allEntries.sortedWith(
        compareByDescending<NotesWallEntry> { it.pinned }
            .thenByDescending { !it.read }
            .thenByDescending { it.createdAtMs }
            .thenByDescending { it.cloudCard?.seq ?: 0L }
            .thenBy { it.id },
    )
    val displayed = visibleWallEntries(sorted, nowMs, formatPreview)
    val focusNote = displayed.firstOrNull()?.takeIf { it.pinned || !it.read }
    val gridNotes = if (focusNote == null) displayed else displayed.drop(1)
    val displayedUnreadCount = displayed.count { !it.read }
    return NotesWallProjection(
        focusNote = focusNote,
        gridNotes = gridNotes,
        unreadCount = displayedUnreadCount,
    )
}

/**
 * Pure presentation composable for Tab 3 ("动态" sticky-note wall):
 * - Zero settings switches or configuration forms
 * - Full-width editorial focus postcard for the top pinned / unread note
 * - 2-column staggered warm paper sticky-note waterfall below
 * - Smooth ModalBottomSheet detail card with "接着聊", "置顶 / 取消置顶", and "知道了"
 */
@Immutable
private class NotesAvatarSnapshot(
    val bytes: ByteArray?,
    val pack: app.amber.feature.prompts.PersonaAvatarStatePack,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NotesAvatarSnapshot) return false
        return pack == other.pack &&
            (bytes === other.bytes || (bytes != null && other.bytes != null && bytes.contentEquals(other.bytes)))
    }

    override fun hashCode(): Int = 31 * (bytes?.contentHashCode() ?: 0) + pack.hashCode()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PersonalNotesWallContent(
    projection: NotesWallProjection,
    personaAvatar: ByteArray?,
    onMarkRead: (NotesWallEntry) -> Unit,
    onTogglePin: (NotesWallEntry) -> Unit,
    onArchive: (NotesWallEntry) -> Unit,
    onContinueInChat: (NotesWallEntry) -> Unit,
    onOpenProactiveSettings: () -> Unit,
    modifier: Modifier = Modifier,
    nowMs: Long = rememberMinuteAlignedNowMs(enabled = !projection.isEmpty),
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    var openedNote by remember { mutableStateOf<NotesWallEntry?>(null) }
    val avatarPack = savedPersonaAvatarPack()
    val avatarSnapshot = remember(personaAvatar, avatarPack) {
        NotesAvatarSnapshot(personaAvatar, avatarPack)
    }
    val latestOnMarkRead by rememberUpdatedState(onMarkRead)
    val openDetail: (NotesWallEntry) -> Unit = remember {
        { entry ->
            if (!entry.read) {
                latestOnMarkRead(entry)
            }
            openedNote = entry.copy(read = true)
        }
    }

    if (projection.isEmpty) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .testTag("personal-notes-empty"),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(tokens.accent.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Lucide.NotebookPen,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(21.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.personal_agent_notes_empty_title),
                    style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.personal_agent_notes_empty_desc),
                    style = type.meta.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = tokens.ink3,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Surface(
                    modifier = Modifier
                        .clip(CircleShape)
                        .testTag("notes-empty-open-settings")
                        .clickable(role = Role.Button, onClick = onOpenProactiveSettings),
                    shape = CircleShape,
                    color = tokens.accent.copy(alpha = if (tokens.isDark) 0.22f else 0.12f),
                    contentColor = tokens.accentLabel,
                    border = BorderStroke(0.5.dp, tokens.accent.copy(alpha = 0.25f)),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = stringResource(R.string.personal_agent_notes_empty_action),
                        style = type.meta.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        color = tokens.accentLabel,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                }
            }
        }
    } else {
        BoxWithConstraints(modifier = modifier.fillMaxSize()) {
            val isNarrowSidebar = maxWidth < 360.dp
            val gridColumns = if (isNarrowSidebar) 1 else 2
            val horizontalPadding = if (isNarrowSidebar) 12.dp else 16.dp
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Fixed(gridColumns),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("personal-notes-wall-grid"),
                contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalItemSpacing = 10.dp,
            ) {
                projection.focusNote?.let { focus ->
                    item(
                        key = "focus-${focus.id}",
                        contentType = "notes-focus-postcard",
                        span = StaggeredGridItemSpan.FullLine,
                    ) {
                        val onFocusClick = remember(focus, openDetail) { { openDetail(focus) } }
                        FocusPostcardNote(
                            entry = focus,
                            avatar = avatarSnapshot,
                            nowMs = nowMs,
                            onClick = onFocusClick,
                        )
                    }
                }

                items(
                    items = projection.gridNotes,
                    key = { it.id },
                    contentType = { "notes-sticky-card" },
                ) { note ->
                    val onNoteClick = remember(note, openDetail) { { openDetail(note) } }
                    StickyGridNoteCard(
                        entry = note,
                        avatar = avatarSnapshot,
                        nowMs = nowMs,
                        onClick = onNoteClick,
                    )
                }
            }
        }
    }

    // Marking a note read can move it below the visible cutoff while its sheet is open.
    val selectedNote = projection.findById(openedNote?.id) ?: openedNote
    if (selectedNote != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { openedNote = null },
            sheetState = sheetState,
            containerColor = tokens.bg,
            contentColor = tokens.ink,
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        ) {
            NoteDetailSheetBody(
                entry = selectedNote,
                avatar = avatarSnapshot,
                nowMs = nowMs,
                onContinueInChat = {
                    openedNote = null
                    onContinueInChat(selectedNote)
                },
                onTogglePin = {
                    openedNote = selectedNote.copy(pinned = !selectedNote.pinned)
                    onTogglePin(selectedNote)
                },
                onArchive = {
                    openedNote = null
                    onArchive(selectedNote)
                },
            )
        }
    }
}

@Composable
private fun FocusPostcardNote(
    entry: NotesWallEntry,
    avatar: NotesAvatarSnapshot,
    nowMs: Long,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val cardColor = if (tokens.isDark) {
        lerp(tokens.surface, tokens.accent, 0.08f)
    } else {
        lerp(tokens.raised, Color(0xFFF6ECDD), 0.55f)
    }
    val borderColor = tokens.accent.copy(alpha = if (tokens.isDark) 0.34f else 0.24f)
    val relTime = remember(entry.createdAtMs, nowMs) {
        formatRelativeTaskTime(entry.createdAtMs, nowMs)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .testTag("notes-focus-card")
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = cardColor,
        contentColor = tokens.ink,
        border = BorderStroke(0.75.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NoteAuthorAvatar(
                    isMainPersona = entry.isMainPersona,
                    emoji = entry.authorAvatarEmoji,
                    avatarPath = entry.authorAvatarPath,
                    avatar = avatar,
                    size = 34.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = entry.authorName,
                        style = type.body.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (relTime.isNotEmpty()) {
                        Text(
                            text = relTime,
                            style = type.meta.copy(fontSize = 11.5.sp),
                            color = tokens.ink4,
                            maxLines = 1,
                        )
                    }
                }
                if (entry.pinned) {
                    Icon(
                        imageVector = Lucide.Pin,
                        contentDescription = "已置顶",
                        tint = tokens.accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
                if (!entry.read) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(tokens.accent)
                            .testTag("notes-unread-dot-${entry.id}"),
                    )
                }
            }

            if (entry.title.isNotBlank()) {
                Text(
                    text = entry.title,
                    style = type.body.copy(fontSize = 15.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (entry.bodyDiffersFromTitle && entry.previewBody.text.isNotBlank()) {
                val previewBody = remember(entry.previewBody, tokens.ink, tokens.isDark) {
                    applyNotePreviewTheme(
                        base = entry.previewBody,
                        boldColor = tokens.ink,
                        codeBackground = tokens.ink.copy(alpha = if (tokens.isDark) 0.14f else 0.08f),
                    )
                }
                Text(
                    text = previewBody,
                    style = type.body.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = tokens.ink2,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StickyGridNoteCard(
    entry: NotesWallEntry,
    avatar: NotesAvatarSnapshot,
    nowMs: Long,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val cardColor = remember(entry.id, tokens) { stickyPaperFill(entry.id, tokens) }
    val borderColor = if (entry.pinned || !entry.read) {
        tokens.accent.copy(alpha = if (tokens.isDark) 0.30f else 0.22f)
    } else {
        tokens.line
    }
    val relTime = remember(entry.createdAtMs, nowMs) {
        formatRelativeTaskTime(entry.createdAtMs, nowMs)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .testTag("notes-grid-card-${entry.id}")
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = cardColor,
        contentColor = tokens.ink,
        border = BorderStroke(0.5.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                NoteAuthorAvatar(
                    isMainPersona = entry.isMainPersona,
                    emoji = entry.authorAvatarEmoji,
                    avatarPath = entry.authorAvatarPath,
                    avatar = avatar,
                    size = 22.dp,
                )
                Text(
                    text = entry.authorName,
                    style = type.meta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = tokens.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (entry.pinned) {
                    Icon(
                        imageVector = Lucide.Pin,
                        contentDescription = "已置顶",
                        tint = tokens.accent,
                        modifier = Modifier.size(11.dp),
                    )
                }
                if (!entry.read) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(tokens.accent),
                    )
                }
            }

            if (entry.title.isNotBlank()) {
                Text(
                    text = entry.title,
                    style = type.body.copy(fontSize = 13.5.sp, lineHeight = 18.5.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (entry.bodyDiffersFromTitle && entry.previewBody.text.isNotBlank()) {
                val previewBody = remember(entry.previewBody, tokens.ink, tokens.isDark) {
                    applyNotePreviewTheme(
                        base = entry.previewBody,
                        boldColor = tokens.ink,
                        codeBackground = tokens.ink.copy(alpha = if (tokens.isDark) 0.14f else 0.08f),
                    )
                }
                Text(
                    text = previewBody,
                    style = type.meta.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = tokens.ink2,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (relTime.isNotEmpty()) {
                Text(
                    text = relTime,
                    style = type.meta.copy(fontSize = 10.5.sp),
                    color = tokens.ink4,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun NoteDetailSheetBody(
    entry: NotesWallEntry,
    avatar: NotesAvatarSnapshot,
    nowMs: Long,
    onContinueInChat: () -> Unit,
    onTogglePin: () -> Unit,
    onArchive: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val relTime = remember(entry.createdAtMs, nowMs) {
        formatRelativeTaskTime(entry.createdAtMs, nowMs)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 20.dp)
            .testTag("note-detail-sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NoteAuthorAvatar(
                isMainPersona = entry.isMainPersona,
                emoji = entry.authorAvatarEmoji,
                avatarPath = entry.authorAvatarPath,
                avatar = avatar,
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entry.authorName,
                    style = type.body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (relTime.isNotEmpty()) {
                    Text(
                        text = relTime,
                        style = type.meta.copy(fontSize = 12.sp),
                        color = tokens.ink4,
                    )
                }
            }
            if (entry.pinned) {
                Icon(
                    imageVector = Lucide.Pin,
                    contentDescription = "已置顶",
                    tint = tokens.accent,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (entry.title.isNotBlank()) {
                Text(
                    text = entry.title,
                    style = type.screenTitle.copy(fontSize = 18.sp, lineHeight = 25.sp),
                    color = tokens.ink,
                )
            }
            if (entry.bodyDiffersFromTitle) {
                CompositionLocalProvider(LocalContentColor provides tokens.ink2) {
                    MarkdownBlock(
                        content = entry.body,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("note-detail-markdown-body"),
                        style = type.body.copy(
                            fontSize = 14.5.sp,
                            lineHeight = 22.sp,
                            color = tokens.ink2,
                        ),
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 1. Primary action: 接着聊
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .testTag("note-detail-continue-chat")
                    .clickable(role = Role.Button, onClick = onContinueInChat),
                shape = CircleShape,
                color = tokens.accent,
                contentColor = tokens.accentInk,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Lucide.MessageCircle,
                        contentDescription = null,
                        tint = tokens.accentInk,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.personal_agent_notes_continue_chat),
                        style = type.body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                        color = tokens.accentInk,
                        maxLines = 1,
                    )
                }
            }

            // 2. Pin / Unpin
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .testTag("note-detail-toggle-pin")
                    .clickable(role = Role.Button, onClick = onTogglePin),
                shape = CircleShape,
                color = tokens.surface,
                contentColor = tokens.ink2,
                border = BorderStroke(0.5.dp, tokens.line),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = stringResource(
                        if (entry.pinned) R.string.personal_agent_notes_unpin else R.string.personal_agent_notes_pin,
                    ),
                    style = type.meta.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = if (entry.pinned) tokens.accentLabel else tokens.ink2,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                )
            }

            // 3. Archive ("知道了")
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .testTag("note-detail-archive")
                    .clickable(role = Role.Button, onClick = onArchive),
                shape = CircleShape,
                color = tokens.surface,
                contentColor = tokens.ink3,
                border = BorderStroke(0.5.dp, tokens.line),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = stringResource(R.string.personal_agent_notes_got_it),
                    style = type.meta.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = tokens.ink3,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                )
            }
        }
    }
}

@Composable
private fun NoteAuthorAvatar(
    isMainPersona: Boolean,
    emoji: String?,
    avatarPath: String?,
    avatar: NotesAvatarSnapshot,
    size: Dp,
) {
    val tokens = LocalAmberTokens.current
    if (isMainPersona) {
        AmberPersonaMedallion(
            diameter = size,
            generating = false,
            avatar = avatar.bytes,
            avatarPack = avatar.pack,
            animated = false,
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(tokens.accent.copy(alpha = if (tokens.isDark) 0.22f else 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            SpecialistBotAvatar(avatarPath, emoji, size, (size.value * 0.52f).sp)
        }
    }
}

private fun stickyPaperFill(seedKey: String, tokens: AmberTokens): Color {
    val bucket = abs(seedKey.hashCode()) % 4
    return if (tokens.isDark) {
        when (bucket) {
            0 -> tokens.surface
            1 -> lerp(tokens.surface, tokens.raised, 0.45f)
            2 -> lerp(tokens.surface, tokens.accent, 0.06f)
            else -> lerp(tokens.surface, tokens.signal, 0.05f)
        }
    } else {
        when (bucket) {
            0 -> lerp(tokens.surface, Color(0xFFFFFAF0), 0.55f)
            1 -> lerp(tokens.surface, Color(0xFFF7F2E8), 0.65f)
            2 -> lerp(tokens.surface, Color(0xFFFBF1EA), 0.55f)
            else -> lerp(tokens.surface, Color(0xFFF2F4EC), 0.55f)
        }
    }
}
