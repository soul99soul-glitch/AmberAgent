package app.amber.core.ai

internal const val ASSISTANT_BUBBLE_SPLIT_TAG = "<amber-split/>"

internal const val ASSISTANT_BUBBLE_SPLIT_PROMPT =
    "气泡分条节奏：\n" +
        "- 讲同一件事（包含说明、步骤、小标题、列表、代码块、总结等）时，保持在同一个气泡里完整说完，正常用空行分段即可，不要拆条。\n" +
        "- 只有像真人在聊天里那样自然换气、顺嘴换话题，或补一句碎碎念/关心时，才在两段之间单独另起一行写 $ASSISTANT_BUBBLE_SPLIT_TAG 拆成下一条气泡。\n" +
        "- 宁少勿碎：大多数回复 1 条说完即可，确实需要拆时一般 2 条（最多不超过 3 条）；不要在代码块或公式内部使用 $ASSISTANT_BUBBLE_SPLIT_TAG，也不要把小标题或分隔线单独拆成一个气泡。"

private val SplitTagRegex = Regex("""(?i)<amber-split\s*/?>""")
private val HeadingLineRegex = Regex("""^#{1,6}\s+\S""")
private val RuleLineRegex = Regex("""^(?:-{3,}|\*{3,}|_{3,})$""")
private const val SplitTagLower = "<amber-split/>"
private const val SplitTagAltLower = "<amber-split>"
private const val SplitTagPrefixLower = "<amber-split"
private const val IncompleteTailScanWindow = 16

private fun mightContainAssistantSplitTagOrTail(
    text: String,
    stripIncompleteStreamingTail: Boolean,
): Boolean {
    if (text.contains(SplitTagPrefixLower, ignoreCase = true)) return true
    if (!stripIncompleteStreamingTail) return false
    val tailStart = (text.length - IncompleteTailScanWindow).coerceAtLeast(0)
    return text.indexOf('<', startIndex = tailStart) >= 0
}

/**
 * Splits an assistant reply into multiple chat bubbles **only** at explicit `<amber-split/>`
 * markers emitted by the model outside fenced code blocks and `$$` display math blocks.
 *
 * Replies without `<amber-split/>` always remain a single unified bubble regardless of blank lines,
 * headings, lists, or horizontal rules — eliminating mid-stream shattering and post-stream snap-back.
 */
internal fun splitExplicitAssistantBubbles(
    text: String,
    stripIncompleteStreamingTail: Boolean = false,
): List<String> {
    if (text.isBlank()) return emptyList()
    if (!mightContainAssistantSplitTagOrTail(text, stripIncompleteStreamingTail) && !text.contains('\r')) {
        val trimmed = text.trim()
        return if (trimmed.isEmpty()) emptyList() else listOf(trimmed)
    }
    val rawSegments = scanExplicitSegments(text, stripIncompleteStreamingTail = stripIncompleteStreamingTail)
    if (rawSegments.isEmpty()) return emptyList()
    if (rawSegments.size == 1) return rawSegments

    val cleaned = ArrayList<String>(rawSegments.size)
    var pendingHeading: String? = null
    for (segment in rawSegments) {
        if (isStandaloneRuleSegment(segment)) continue
        if (isStandaloneHeadingSegment(segment)) {
            pendingHeading = if (pendingHeading == null) segment else "$pendingHeading\n\n$segment"
            continue
        }
        val merged = if (pendingHeading != null) {
            val combined = "$pendingHeading\n\n$segment"
            pendingHeading = null
            combined
        } else {
            segment
        }
        cleaned.add(merged)
    }
    if (pendingHeading != null) {
        if (cleaned.isNotEmpty()) {
            cleaned[cleaned.lastIndex] = "${cleaned.last()}\n\n$pendingHeading"
        } else {
            cleaned.add(pendingHeading)
        }
    }
    return cleaned
}

/**
 * Replaces explicit `<amber-split/>` markers outside code/math fences with clean paragraph breaks
 * (`\n\n`) for non-bubble views, clipboard copy, quote blocks, export, and notifications.
 */
internal fun stripAssistantBubbleSplitMarkers(
    text: String,
    stripIncompleteStreamingTail: Boolean = false,
): String {
    if (text.isEmpty()) return text
    if (!mightContainAssistantSplitTagOrTail(text, stripIncompleteStreamingTail)) return text
    val segments = scanExplicitSegments(
        text = text,
        stripIncompleteStreamingTail = stripIncompleteStreamingTail,
        preserveExactWhenNoTag = true,
    )
    return when (segments.size) {
        0 -> ""
        1 -> segments[0]
        else -> segments.joinToString("\n\n")
    }
}

/**
 * Returns true if [trimmedLine] is a standalone `<amber-split/>` marker line.
 */
internal fun isStandaloneAssistantBubbleSplitLine(trimmedLine: String): Boolean =
    SplitTagRegex.matches(trimmedLine)

private fun scanExplicitSegments(
    text: String,
    stripIncompleteStreamingTail: Boolean,
    preserveExactWhenNoTag: Boolean = false,
): List<String> {
    var sawTagOrTail = false
    val segments = ArrayList<String>()
    val current = StringBuilder()
    var fenceChar: Char? = null
    var fenceLen = 0
    var insideMath = false

    fun flushSegment() {
        val seg = current.toString().trim()
        if (seg.isNotEmpty()) segments.add(seg)
        current.setLength(0)
    }

    val lines = text.split('\n')
    for (i in lines.indices) {
        val isLastLine = i == lines.lastIndex
        val rawLine = lines[i].trimEnd('\r')
        val lineTrimmed = rawLine.trim()

        if (!insideMath && fenceChar == null) {
            val fc = lineTrimmed.firstOrNull()
            if (fc == '`' || fc == '~') {
                val run = lineTrimmed.takeWhile { it == fc }.length
                if (run >= 3) {
                    fenceChar = fc
                    fenceLen = run
                    appendLine(current, rawLine)
                    continue
                }
            }
            if (lineTrimmed.startsWith("$$")) {
                val singleLineMath = lineTrimmed.length >= 4 && lineTrimmed.endsWith("$$")
                if (!singleLineMath) insideMath = true
                appendLine(current, rawLine)
                continue
            }

            val lineToProcess = if (isLastLine && stripIncompleteStreamingTail) {
                val stripped = stripIncompleteTagTail(rawLine)
                if (stripped.length != rawLine.length) sawTagOrTail = true
                stripped
            } else {
                rawLine
            }

            if (SplitTagRegex.containsMatchIn(lineToProcess)) {
                sawTagOrTail = true
                val parts = SplitTagRegex.split(lineToProcess)
                parts.forEachIndexed { idx, part ->
                    if (idx > 0) flushSegment()
                    if (part.isNotBlank()) {
                        appendLine(current, part.trimEnd())
                    }
                }
                continue
            }

            appendLine(current, lineToProcess)
        } else if (fenceChar != null) {
            val fc = fenceChar
            if (lineTrimmed.length >= fenceLen && lineTrimmed.all { it == fc }) {
                fenceChar = null
                fenceLen = 0
            }
            appendLine(current, rawLine)
        } else {
            if (lineTrimmed.contains("$$")) {
                insideMath = false
            }
            appendLine(current, rawLine)
        }
    }

    if (preserveExactWhenNoTag && !sawTagOrTail) {
        return listOf(text)
    }
    flushSegment()
    return segments
}

private fun appendLine(target: StringBuilder, line: String) {
    if (target.isNotEmpty()) target.append('\n')
    target.append(line)
}

private fun stripIncompleteTagTail(line: String): String {
    val lt = line.lastIndexOf('<')
    if (lt < 0) return line
    val tail = line.substring(lt)
    val tailLower = tail.lowercase()
    val matchesPrefix =
        SplitTagLower.startsWith(tailLower) || SplitTagAltLower.startsWith(tailLower)
    if (!matchesPrefix) return line
    // Avoid stripping a lone trailing '<' mid-sentence (e.g. "x <"), only strip lone '<'
    // when it starts the line; once 2+ chars match ("<a", "<am", ...), always hide it.
    if (tail.length == 1 && line.substring(0, lt).isNotBlank()) return line
    return line.substring(0, lt).trimEnd()
}

private fun isStandaloneRuleSegment(segment: String): Boolean {
    val nonBlank = segment.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return nonBlank.isNotEmpty() && nonBlank.all { RuleLineRegex.matches(it) }
}

private fun isStandaloneHeadingSegment(segment: String): Boolean {
    val nonBlank = segment.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return nonBlank.isNotEmpty() && nonBlank.all { HeadingLineRegex.containsMatchIn(it) }
}
