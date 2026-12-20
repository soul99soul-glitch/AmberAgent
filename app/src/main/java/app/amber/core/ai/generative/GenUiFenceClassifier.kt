package app.amber.core.ai.generative

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.transformers.MiniAppPromptTransformer
import app.amber.core.settings.GenerativeUiSetting

/**
 * Whitelisted top-level Generative UI fence tags that bypass ordinary code-fence buffering
 * during segmented streaming (`SEGMENTED_BLOCKS`) across platforms.
 */
enum class GenUiSegmentedFenceTag(val tag: String) {
    GENUI("genui"),
    TASK_UI("task-ui"),
    SHOW_WIDGET("show-widget"),
    WIDGET("widget"),
    GENERATIVE_UI("generative-ui");

    val supportsInlineStreamingPreview: Boolean
        get() = true

    companion object {
        fun fromTag(raw: String): GenUiSegmentedFenceTag? = when (raw) {
            "genui" -> GENUI
            "task-ui" -> TASK_UI
            "show-widget" -> SHOW_WIDGET
            "widget" -> WIDGET
            "generative-ui" -> GENERATIVE_UI
            else -> null
        }
    }
}

/**
 * Shared strict CommonMark fence classifier for segmented streaming passthrough and parser routing.
 *
 * Guarantees:
 * - Only top-level completed opening fence lines (0..3 leading ASCII spaces, >=3 backticks or tildes,
 *   no backticks inside a backtick info string, exact whitelisted tag after horizontal-whitespace trim)
 *   match as GenUI fences.
 * - Ordinary code fences, nested fences inside outer fences, math blocks, indented code (4+ spaces or tab),
 *   list/blockquote nesting, HTML blocks, plain JSON/HTML, and inline code spans never match.
 * - Closing fences strictly respect the opening marker character and minimum run length.
 */
object GenUiFenceClassifier {
    data class OpeningFence(
        val marker: Char,
        val runLength: Int,
        val info: String,
        val genUiTag: GenUiSegmentedFenceTag?,
    )

    data class ActiveGenUiFence(
        val tag: GenUiSegmentedFenceTag,
        val marker: Char,
        val runLength: Int,
        val fenceStart: Int,
        val bodyStart: Int,
        val lastCompleteLineEnd: Int,
    ) {
        val streamsInlinePreview: Boolean get() = tag.supportsInlineStreamingPreview
        val streamsInMarkdown: Boolean
            // Native nodes travel separately from the prose prefix so JSONL never enters Markdown.
            get() = streamsInlinePreview && tag != GenUiSegmentedFenceTag.GENUI
    }

    data class FenceMatch(
        val lineStart: Int,
        val lineEnd: Int,
        val nextLineStart: Int,
        val opening: OpeningFence,
    )

    /**
     * Tracks Markdown containers whose contents must stay ordinary text.
     * Call outside fenced blocks so source lines inside a code example never mutate context.
     */
    class BlockContext {
        private var inMath = false
        private var htmlEnd: String? = null
        private var listIndent: Int? = null

        fun isTopLevel(line: CharSequence): Boolean {
            var indent = 0
            while (indent < line.length && line[indent] == ' ') indent++
            val body = line.subSequence(indent, line.length)
            val currentHtmlEnd = htmlEnd
            if (currentHtmlEnd != null) {
                if (body.toString().lowercase().contains(currentHtmlEnd)) {
                    htmlEnd = null
                }
                return false
            }
            val bodyStartsWithMath = body.length >= 2 && body[0] == '$' && body[1] == '$'
            if (inMath || bodyStartsWithMath) {
                if (bodyStartsWithMath) {
                    val trimmedBody = trimHorizontalWhitespace(body)
                    val isSingleLineMath = trimmedBody.length >= 4 && trimmedBody.endsWith("$$")
                    if (!isSingleLineMath) {
                        inMath = !inMath
                    }
                }
                return false
            }
            val currentListIndent = listIndent
            if (currentListIndent != null) {
                if (body.isEmpty() || indent >= currentListIndent) return false
                listIndent = null
            }
            if (indent >= 4 || body.isNotEmpty() && (body[0] == '\t' || body[0] == '>')) {
                return false
            }
            if (body.isNotEmpty() && body[0] == '<') {
                val lower = body.toString().lowercase()
                for ((start, end) in HTML_RAW_BLOCKS) {
                    if (lower.startsWith(start)) {
                        if (!lower.contains(end)) htmlEnd = end
                        return false
                    }
                }
                var nameEnd = 1
                while (nameEnd < lower.length && lower[nameEnd] in 'a'..'z') nameEnd++
                val tagName = lower.substring(1, nameEnd)
                if (tagName in HTML_CONTAINER_TAGS && !lower.contains("</$tagName>")) {
                    htmlEnd = "</$tagName>"
                    return false
                }
            }
            var digits = 0
            while (digits < body.length && body[digits] in '0'..'9') digits++
            val marker = body.getOrNull(digits)
            val markerLen = digits + 1
            val isUnordered = digits == 0 && (marker == '-' || marker == '+' || marker == '*')
            val isOrdered = digits in 1..9 && (marker == '.' || marker == ')')
            if ((isUnordered || isOrdered) && body.getOrNull(markerLen) == ' ') {
                listIndent = indent + markerLen + 1
            }
            return true
        }
    }

    /**
     * Keeps source offsets and persisted Markdown intact while hiding raw `genui` JSONL
     * fences from prose when no structured v2 surface has replaced them.
     */
    fun displayText(text: String, streaming: Boolean): String {
        if ("genui" !in text) return text
        val output = StringBuilder(text.length)
        var copyFrom = 0
        var start = 0
        var open: OpeningFence? = null
        val context = BlockContext()
        while (start < text.length) {
            val lineBreak = findLineBreak(text, start)
            val lineEnd = lineBreak.contentEnd
            val next = lineBreak.nextLineStart
            val hasNewline = lineBreak.hasNewline
            val line = text.subSequence(start, lineEnd)
            val active = open
            if (active != null) {
                if (isClosingFence(line, marker = active.marker, minLength = active.runLength) &&
                    (hasNewline || !streaming)
                ) {
                    open = null
                    if (active.genUiTag == GenUiSegmentedFenceTag.GENUI) {
                        if (!streaming) output.append("界面暂不可用。\n\n")
                        copyFrom = next
                    }
                }
            } else if (context.isTopLevel(line) && hasNewline) {
                val fence = parseOpeningFence(line)
                if (fence != null) {
                    open = fence
                    if (fence.genUiTag == GenUiSegmentedFenceTag.GENUI) {
                        output.append(text, copyFrom, start)
                        copyFrom = text.length
                    }
                }
            }
            start = next
        }
        if (open?.genUiTag == GenUiSegmentedFenceTag.GENUI && !streaming) {
            output.append("界面暂不可用。")
        }
        if (copyFrom < text.length) {
            output.append(text, copyFrom, text.length)
        }
        return output.toString()
    }

    fun mayStartFence(line: CharSequence): Boolean {
        val body = dropUpToThreeLeadingSpaces(line) ?: return false
        if (body.isEmpty()) return false
        val marker = body[0]
        if (marker != '`' && marker != '~') return false
        return body.all { it == marker } || parseOpeningFence(line) != null
    }

    fun parseOpeningFence(rawLine: CharSequence): OpeningFence? {
        val afterIndent = dropUpToThreeLeadingSpaces(rawLine) ?: return null
        if (afterIndent.isEmpty()) return null
        val marker = afterIndent[0]
        if (marker != '`' && marker != '~') return null
        var runLength = 0
        while (runLength < afterIndent.length && afterIndent[runLength] == marker) {
            runLength++
        }
        if (runLength < 3) return null
        val infoSlice = afterIndent.subSequence(runLength, afterIndent.length)
        // CommonMark: backtick fence info strings cannot contain backtick characters.
        if (marker == '`' && infoSlice.contains('`')) {
            return null
        }
        val info = trimHorizontalWhitespace(infoSlice)
        return OpeningFence(
            marker = marker,
            runLength = runLength,
            info = info,
            genUiTag = GenUiSegmentedFenceTag.fromTag(info),
        )
    }

    fun isClosingFence(
        rawLine: CharSequence,
        marker: Char,
        minLength: Int,
    ): Boolean {
        val afterIndent = dropUpToThreeLeadingSpaces(rawLine) ?: return false
        if (afterIndent.isEmpty() || afterIndent[0] != marker) return false
        var runLength = 0
        while (runLength < afterIndent.length && afterIndent[runLength] == marker) {
            runLength++
        }
        if (runLength < minLength) return false
        return trimHorizontalWhitespace(afterIndent.subSequence(runLength, afterIndent.length)).isEmpty()
    }

    /**
     * Returns true if an incomplete trailing line inside an open fence could still become
     * its closing fence once more characters or a newline arrive.
     */
    fun trailingLineMayBecomeClosingFence(
        rawLine: CharSequence,
        marker: Char,
    ): Boolean {
        val afterIndent = dropUpToThreeLeadingSpaces(rawLine) ?: return false
        val trimmedEnd = trimTrailingHorizontalWhitespace(afterIndent)
        if (trimmedEnd.isEmpty()) return true
        return trimmedEnd.all { it == marker }
    }

    fun findTopLevelOpeningFence(
        text: String,
        startIndex: Int = 0,
        streaming: Boolean = false,
        predicate: (OpeningFence) -> Boolean,
    ): FenceMatch? {
        val context = BlockContext()
        var ordinaryFence: OpeningFence? = null
        var lineStart = startIndex.coerceIn(0, text.length)
        while (lineStart < text.length) {
            val lineBreak = findLineBreak(text, lineStart)
            val line = text.subSequence(lineStart, lineBreak.contentEnd)
            val openOrdinary = ordinaryFence
            if (openOrdinary != null) {
                if (isClosingFence(line, marker = openOrdinary.marker, minLength = openOrdinary.runLength)) {
                    ordinaryFence = null
                }
            } else if (context.isTopLevel(line)) {
                val opening = parseOpeningFence(line)
                if (opening != null) {
                    if (predicate(opening)) {
                        if (lineBreak.hasNewline || streaming) {
                            return FenceMatch(
                                lineStart = lineStart,
                                lineEnd = lineBreak.contentEnd,
                                nextLineStart = lineBreak.nextLineStart,
                                opening = opening,
                            )
                        }
                    } else {
                        ordinaryFence = opening
                    }
                }
            }
            lineStart = lineBreak.nextLineStart
        }
        return null
    }

    fun findClosingFenceAfter(
        text: String,
        startIndex: Int,
        marker: Char,
        minLength: Int,
    ): IntRange? {
        var lineStart = startIndex.coerceIn(0, text.length)
        while (lineStart < text.length) {
            val lineBreak = findLineBreak(text, lineStart)
            val line = text.subSequence(lineStart, lineBreak.contentEnd)
            if (isClosingFence(line, marker = marker, minLength = minLength)) {
                return lineStart until lineBreak.nextLineStart
            }
            lineStart = lineBreak.nextLineStart
        }
        return null
    }

    fun skipTrailingClosingFence(
        text: String,
        startIndex: Int,
        marker: Char,
        minLength: Int,
    ): Int {
        var cursor = startIndex.coerceIn(0, text.length)
        while (cursor < text.length && (text[cursor] == ' ' || text[cursor] == '\t')) {
            cursor++
        }
        if (cursor >= text.length) return startIndex
        if (text[cursor] == '\r') {
            cursor++
            if (cursor < text.length && text[cursor] == '\n') cursor++
        } else if (text[cursor] == '\n') {
            cursor++
        } else {
            return startIndex
        }
        var lineStart = cursor
        while (lineStart < text.length) {
            val lineBreak = findLineBreak(text, lineStart)
            val line = text.subSequence(lineStart, lineBreak.contentEnd)
            if (isClosingFence(line, marker = marker, minLength = minLength)) {
                return lineBreak.nextLineStart
            }
            if (trimHorizontalWhitespace(line).isNotEmpty()) break
            lineStart = lineBreak.nextLineStart
        }
        return startIndex
    }

    fun trimHorizontalWhitespace(slice: CharSequence): String {
        var start = 0
        var end = slice.length
        while (start < end && (slice[start] == ' ' || slice[start] == '\t')) start++
        while (end > start && (slice[end - 1] == ' ' || slice[end - 1] == '\t')) end--
        return slice.subSequence(start, end).toString()
    }

    private fun trimTrailingHorizontalWhitespace(slice: CharSequence): CharSequence {
        var end = slice.length
        while (end > 0 && (slice[end - 1] == ' ' || slice[end - 1] == '\t')) end--
        return slice.subSequence(0, end)
    }

    private fun dropUpToThreeLeadingSpaces(line: CharSequence): CharSequence? {
        var idx = 0
        var spaces = 0
        while (idx < line.length) {
            when (line[idx]) {
                ' ' -> {
                    spaces++
                    if (spaces > 3) return null
                    idx++
                }
                '\t' -> return null
                else -> break
            }
        }
        return line.subSequence(idx, line.length)
    }

    internal data class LineBreak(
        val contentEnd: Int,
        val nextLineStart: Int,
        val hasNewline: Boolean,
        val endsWithLoneCarriageReturn: Boolean,
    )

    internal fun findLineBreak(text: String, start: Int): LineBreak {
        var i = start
        while (i < text.length && text[i] != '\n' && text[i] != '\r') {
            i++
        }
        if (i >= text.length) {
            return LineBreak(
                contentEnd = text.length,
                nextLineStart = text.length,
                hasNewline = false,
                endsWithLoneCarriageReturn = false,
            )
        }
        if (text[i] == '\r') {
            val next = i + 1
            return if (next >= text.length) {
                LineBreak(
                    contentEnd = i,
                    nextLineStart = text.length,
                    hasNewline = true,
                    endsWithLoneCarriageReturn = true,
                )
            } else if (text[next] == '\n') {
                LineBreak(
                    contentEnd = i,
                    nextLineStart = next + 1,
                    hasNewline = true,
                    endsWithLoneCarriageReturn = false,
                )
            } else {
                LineBreak(
                    contentEnd = i,
                    nextLineStart = next,
                    hasNewline = true,
                    endsWithLoneCarriageReturn = false,
                )
            }
        }
        return LineBreak(
            contentEnd = i,
            nextLineStart = i + 1,
            hasNewline = true,
            endsWithLoneCarriageReturn = false,
        )
    }

    private val HTML_RAW_BLOCKS = listOf(
        "<!--" to "-->",
        "<script" to "</script>",
        "<pre" to "</pre>",
        "<style" to "</style>",
        "<textarea" to "</textarea>",
    )

    private val HTML_CONTAINER_TAGS = setOf(
        "div", "table", "section", "article", "details", "figure",
        "ul", "ol", "li", "p", "html", "head", "body",
    )
}

/**
 * Unified streaming frontend artifact classifier aligned with iOS `IOSStreamingFrontendArtifact`.
 *
 * Scans at most the first 8,192 UTF-8 bytes of the streaming text:
 * 1. Top-level widget envelopes (`show-widget` / `widget` / `generative-ui`) are classified first:
 *    - `renderer: "slides"` -> [PRESENTATION]
 *    - other explicit renderers except `full_html` and legacy `guizang_html` -> `null`
 *    - deck markers (`<div id="deck"`, `<section class="slide`, `<div class="slides"`, `"ppt-skill"`) -> [PRESENTATION]
 *    - HTML renderer or `"spec"`+`"html"` clue before deck marker arrives -> [PRESENTATION] only when hint == [PRESENTATION], else [WEBPAGE]
 *    - bare opening fence waits (`null`); chart is never reclassified by intent
 * 2. Without a widget envelope, checks MiniApp candidates:
 *    - JSON object (bare or inside standalone `json` fence) with `"title"`, `"description"`, `"html"`, or with explicit [MINI_APP] hint
 *    - With explicit [MINI_APP] hint, HTML document opening (`<!doctype html` / `<html` / standalone `html` fence containing MiniApp markers)
 * 3. Ordinary HTML examples remain Markdown (`null`). Streaming classification never grants MiniApp persistence or execution rights.
 */
enum class StreamingFrontendArtifact {
    PRESENTATION,
    WEBPAGE,
    MINI_APP;

    fun title(generating: Boolean, showingCode: Boolean): String = when (this) {
        PRESENTATION -> when {
            showingCode && generating -> "正在生成 PPT 代码"
            showingCode -> "PPT 代码"
            generating -> "正在生成 PPT"
            else -> "PPT"
        }
        WEBPAGE -> when {
            showingCode && generating -> "正在生成网页代码"
            showingCode -> "网页代码"
            generating -> "正在生成交互网页"
            else -> "交互网页"
        }
        MINI_APP -> when {
            showingCode && generating -> "正在生成前端代码"
            showingCode -> "小应用代码"
            generating -> "正在生成小应用"
            else -> "小应用"
        }
    }

    companion object {
        private const val MAX_SCAN_UTF8_BYTES = 8_192

        fun classify(
            text: String,
            hint: StreamingFrontendArtifact? = null,
        ): StreamingFrontendArtifact? {
            if (text.isEmpty()) return null
            val prefix = utf8Prefix(text, MAX_SCAN_UTF8_BYTES)
            val widgetBody = GenerativeWidgetParser.streamingWidgetBody(prefix)
            if (widgetBody != null) {
                val body = widgetBody.lowercase()
                val renderer = extractRendererName(body)
                if (renderer == "slides") return PRESENTATION
                if (renderer != null && renderer != GuizangHtmlDeckValidator.RENDERER &&
                    renderer != GuizangHtmlDeckValidator.LEGACY_RENDERER
                ) {
                    return null
                }
                val html = body.replace("\\\"", "\"")
                val hasDeckMarker = html.contains("""<div id="deck"""") ||
                    html.contains("""<section class="slide""") ||
                    html.contains("""<div class="slides"""") ||
                    html.contains(""""ppt-skill"""")
                if (hasDeckMarker) return PRESENTATION
                if (renderer != null || (""""spec"""" in body && """"html"""" in body)) {
                    return if (hint == PRESENTATION) PRESENTATION else WEBPAGE
                }
                return null
            }

            val opening = prefix.trimStart()
            val firstNewline = opening.indexOfFirst { it == '\n' || it == '\r' }
            val firstLine = (if (firstNewline >= 0) opening.substring(0, firstNewline) else opening)
                .trimEnd()
                .lowercase()
            val afterFirstLine = if (firstNewline >= 0) {
                opening.substring(firstNewline).trimStart()
            } else {
                ""
            }
            val isJson = opening.startsWith("{") ||
                ((firstLine == "```json" || firstLine == "~~~json") && afterFirstLine.startsWith("{"))
            if (isJson && (hint == MINI_APP ||
                    (""""html"""" in opening && """"title"""" in opening && """"description"""" in opening))
            ) {
                return MINI_APP
            }
            if (hint == MINI_APP) {
                if (firstLine.startsWith("<!doctype html") ||
                    firstLine.startsWith("<html") ||
                    ((firstLine == "```html" || firstLine == "~~~html") && mightContainMiniAppHtml(afterFirstLine))
                ) {
                    return MINI_APP
                }
            }
            return null
        }

        fun inferHint(
            messages: List<UIMessage>,
            generativeUiSetting: GenerativeUiSetting,
            miniAppEnabled: Boolean,
        ): StreamingFrontendArtifact? {
            val lastUser = messages.lastOrNull { it.role == MessageRole.USER } ?: return null
            val lastUserText = lastUser.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .trim()
            if (lastUserText.isEmpty()) return null
            if (miniAppEnabled && MiniAppPromptTransformer.isExplicitMiniAppRequest(lastUserText)) {
                return MINI_APP
            }
            val requirement = GenerativeUiPlanner.widgetRequirement(generativeUiSetting, listOf(lastUser))
            return if (requirement.expectSlides) PRESENTATION else null
        }

        private fun extractRendererName(lowerBody: String): String? {
            val keyIndex = lowerBody.indexOf(""""renderer"""")
            if (keyIndex < 0) return null
            var i = keyIndex + """"renderer"""".length
            while (i < lowerBody.length && lowerBody[i].isWhitespace()) i++
            if (i >= lowerBody.length || lowerBody[i] != ':') return null
            i++
            while (i < lowerBody.length && lowerBody[i].isWhitespace()) i++
            if (i >= lowerBody.length || lowerBody[i] != '"') return null
            i++
            val end = lowerBody.indexOf('"', startIndex = i)
            if (end < 0) return null
            return lowerBody.substring(i, end)
        }

        private fun mightContainMiniAppHtml(body: String): Boolean {
            val lower = body.lowercase()
            return lower.startsWith("<!doctype html") ||
                lower.startsWith("<html") ||
                "<!doctype html" in lower ||
                "<html" in lower
        }

        internal fun utf8Prefix(text: String, maxBytes: Int): String {
            if (text.length * 3 <= maxBytes) return text
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                val stepChars: Int
                val stepBytes: Int
                if (Character.isHighSurrogate(ch) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                    stepChars = 2
                    stepBytes = 4
                } else if (ch.code <= 0x7F) {
                    stepChars = 1
                    stepBytes = 1
                } else if (ch.code <= 0x7FF) {
                    stepChars = 1
                    stepBytes = 2
                } else {
                    stepChars = 1
                    stepBytes = 3
                }
                if (bytes + stepBytes > maxBytes) break
                bytes += stepBytes
                i += stepChars
            }
            return if (i >= text.length) text else text.substring(0, i)
        }
    }
}
