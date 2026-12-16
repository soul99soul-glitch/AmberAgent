package app.amber.feature.voice

import app.amber.core.ai.stripAssistantBubbleSplitMarkers
import java.net.URI

/**
 * Pure-domain speech text normalization shared by chat read-aloud and voice calls.
 * Strips `<amber-split/>`, Markdown syntax, fenced code blocks, Markdown tables,
 * long URLs, inline backticks, HTML tags, and emoji so TTS sounds natural.
 */
object SpeechTextNormalizer {
    const val CODE_BLOCK_SPOKEN_CUE = "代码片段我放在聊天记录里了。"
    const val TABLE_SPOKEN_CUE = "表格内容我放在聊天记录里了。"
    const val LINK_SPOKEN_CUE = "相关链接已放在记录里"

    private val imageRegex = Regex("""!\[([^\]]*)\]\([^)]+\)""")
    private val linkRegex = Regex("""\[([^\]]+)\]\((https?://[^)\s]+|[^)\s]+)\)""")
    private val rawUrlRegex = Regex("""https?://[^\s)\]>，。！？；：、]+""")
    private val htmlTagRegex = Regex("""</?[a-zA-Z][a-zA-Z0-9_-]*(?:\s[^>]*)?/?>""")
    private val headingPrefixRegex = Regex("""^\s{0,3}#{1,6}\s+""")
    private val blockquotePrefixRegex = Regex("""^\s*(?:>\s?)+""")
    private val unorderedListPrefixRegex = Regex("""^\s*[-*+]\s+""")
    private val orderedListPrefixRegex = Regex("""^\s*\d+[.)]\s+""")
    private val italicStarRegex = Regex("""(?<!\w)\*([^*\n]+)\*(?!\w)""")
    private val italicUnderscoreRegex = Regex("""(?<!\w)_([^_\n]+)_(?!\w)""")
    private val multiSpaceRegex = Regex("""[ \t]{2,}""")
    private val thinkBlockRegex = Regex("""<think\b[^>]*>[\s\S]*?</think>""", RegexOption.IGNORE_CASE)
    private val openThinkRegex = Regex("""<think\b""", RegexOption.IGNORE_CASE)

    internal fun stripClosedThinking(text: String): String = thinkBlockRegex.replace(text, " ")

    internal fun openThinkingStart(text: String): Int? = openThinkRegex.find(text)?.range?.first

    private val internalStatusLineRegex = Regex(
        """^\s*(?:[•·…]+\s*)?(?:正在思考(?:\s*[·•:：…].*|[….]+)?|思考了\s*\d+\s*秒(?:\s*[·•].*)?|正在整理回复[….…]*|正在调用\s+\S+.*|调用工具\s*[:：].*|执行工具\s*[:：].*|等待工具审批.*|正在由\s*Amber\s*主脑处理.*)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    fun normalizeForSpeech(raw: String): String {
        var text = stripAssistantBubbleSplitMarkers(raw, stripIncompleteStreamingTail = true)
        text = stripClosedThinking(text)
        openThinkingStart(text)?.let { text = text.take(it) }
        if (text.isBlank()) return ""

        // 1. Replace fenced code blocks (closed and unclosed trailing fences).
        text = replaceFencedCodeBlocks(text)

        // 2. Replace Markdown tables (2+ pipe rows including a separator row).
        text = replaceMarkdownTables(text)

        // 3. Markdown images: ![alt](url) -> keep short alt if useful, otherwise remove.
        text = imageRegex.replace(text) { match ->
            val alt = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (alt.isEmpty() || alt.length > 24) " " else " $alt "
        }

        // 4. Markdown links: [label](url) -> label.
        text = linkRegex.replace(text) { match ->
            match.groupValues.getOrNull(1).orEmpty()
        }

        // 5. Raw URLs -> short domain or natural spoken placeholder.
        text = rawUrlRegex.replace(text) { match ->
            val full = match.value
            if (full.length >= 28) {
                LINK_SPOKEN_CUE
            } else {
                val host = runCatching { URI(full).host }.getOrNull().orEmpty()
                if (host.isNotEmpty()) host.removePrefix("www.") else LINK_SPOKEN_CUE
            }
        }

        // 6. Strip inline code backticks while preserving inner identifier text.
        text = text.replace("`", "")

        // 7. Strip simple HTML tags.
        text = htmlTagRegex.replace(text, " ")

        // 8. Strip line-level Markdown syntax (headings, blockquotes, list markers, HRs)
        // and drop standalone internal thinking/tool-call status lines so TTS never reads them aloud.
        val lines = text.split("\r\n", "\n", "\r").map { line ->
            val trimmed = line.trim()
            if (isHorizontalRule(trimmed) || internalStatusLineRegex.matches(trimmed)) {
                ""
            } else {
                var current = line
                current = headingPrefixRegex.replace(current, "")
                current = blockquotePrefixRegex.replace(current, "")
                current = unorderedListPrefixRegex.replace(current, "")
                current = orderedListPrefixRegex.replace(current, "")
                current
            }
        }
        text = lines.joinToString("\n")

        // 9. Strip emphasis / strikethrough markers.
        text = text.replace("**", "").replace("__", "").replace("~~", "")
        text = italicStarRegex.replace(text) { it.groupValues[1] }
        text = italicUnderscoreRegex.replace(text) { it.groupValues[1] }

        // 10. Remove pictographic emoji while keeping digits, CJK, Latin, and punctuation.
        text = stripEmoji(text)

        // 11. Collapse repeated whitespace while preserving paragraph breaks.
        return collapseWhitespace(text).trim()
    }

    internal fun replaceFencedCodeBlocks(text: String, cue: String = CODE_BLOCK_SPOKEN_CUE): String {
        val lines = text.split("\r\n", "\n", "\r")
        val output = ArrayList<String>(lines.size)
        var inFence = false
        var activeFenceChar = '`'
        var activeFenceCount = 3

        for (line in lines) {
            val trimmed = line.trim()
            if (!inFence) {
                val fence = leadingFence(trimmed)
                if (fence != null) {
                    inFence = true
                    activeFenceChar = fence.first
                    activeFenceCount = fence.second
                    output.add(cue)
                } else {
                    output.add(line)
                }
            } else if (isClosingFence(trimmed, activeFenceChar, activeFenceCount)) {
                inFence = false
            }
        }
        return output.joinToString("\n")
    }

    private fun leadingFence(trimmed: String): Pair<Char, Int>? {
        val first = trimmed.firstOrNull() ?: return null
        if (first != '`' && first != '~') return null
        var count = 0
        while (count < trimmed.length && trimmed[count] == first) count++
        return if (count >= 3) first to count else null
    }

    private fun isClosingFence(trimmed: String, fenceChar: Char, minCount: Int): Boolean {
        var count = 0
        while (count < trimmed.length && trimmed[count] == fenceChar) count++
        if (count < minCount) return false
        return trimmed.substring(count).isBlank()
    }

    internal fun replaceMarkdownTables(text: String, cue: String = TABLE_SPOKEN_CUE): String {
        val lines = text.split("\r\n", "\n", "\r")
        val output = ArrayList<String>(lines.size)
        var index = 0
        while (index < lines.size) {
            if (index + 1 < lines.size &&
                isTableRow(lines[index]) &&
                isTableSeparatorRow(lines[index + 1])
            ) {
                output.add(cue)
                index += 2
                while (index < lines.size && isTableRow(lines[index])) {
                    index++
                }
            } else {
                output.add(lines[index])
                index++
            }
        }
        return output.joinToString("\n")
    }

    private fun isTableRow(line: String): Boolean {
        val trimmed = line.trim()
        if (!trimmed.contains('|')) return false
        val cells = trimmed.split('|').filter { it.isNotEmpty() }
        return cells.size >= 2
    }

    private fun isTableSeparatorRow(line: String): Boolean {
        val trimmed = line.trim()
        if (!trimmed.contains('-') || !trimmed.contains('|')) return false
        return trimmed.all { it == '|' || it == '-' || it == ':' || it == ' ' }
    }

    private fun isHorizontalRule(trimmed: String): Boolean {
        if (trimmed.length < 3) return false
        val stripped = trimmed.replace(" ", "")
        if (stripped.length < 3) return false
        val first = stripped[0]
        if (first != '-' && first != '*' && first != '_') return false
        return stripped.all { it == first }
    }

    private fun stripEmoji(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val skip = cp == 0xFE0F ||
                cp == 0x200D ||
                cp == 0x20E3 ||
                isEmojiCodePoint(cp)
            if (!skip) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString()
    }

    private fun isEmojiCodePoint(cp: Int): Boolean {
        if (cp < 0x80) return false
        return when (cp) {
            in 0x1F000..0x1FAFF,
            in 0x2600..0x27BF,
            in 0x2300..0x23FF,
            in 0x2B00..0x2BFF,
            in 0xFE00..0xFE0F,
            in 0xE0020..0xE007F -> true
            else -> Character.getType(cp) == Character.OTHER_SYMBOL.toInt() && cp >= 0x2190
        }
    }

    private fun collapseWhitespace(text: String): String {
        val lines = text.split("\r\n", "\n", "\r").map { line ->
            multiSpaceRegex.replace(line, " ").trim()
        }
        val merged = ArrayList<String>(lines.size)
        var lastWasEmpty = false
        for (line in lines) {
            if (line.isEmpty()) {
                if (!lastWasEmpty && merged.isNotEmpty()) {
                    merged.add("")
                }
                lastWasEmpty = true
            } else {
                merged.add(line)
                lastWasEmpty = false
            }
        }
        return merged.joinToString("\n")
    }
}

/**
 * Low-latency streaming sentence chunker for TTS (aligned with iOS StreamingSentenceChunker).
 *
 * - First chunk (fast-start): emits as soon as a sentence terminator appears with >= 6 chars,
 *   or at a clause boundary once buffered length > 18 chars.
 * - Subsequent chunks: emits on sentence boundaries targeting 20..60 chars.
 */
class StreamingSentenceChunker {
    private val rawBuffer = StringBuilder()
    private var hasEmittedFirstChunk = false
    private var insideFence = false
    private var emittedFenceCue = false

    fun reset() {
        rawBuffer.clear()
        hasEmittedFirstChunk = false
        insideFence = false
        emittedFenceCue = false
    }

    fun append(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        rawBuffer.append(delta)
        return drainReadyChunks()
    }

    fun finish(): List<String> {
        val emitted = drainReadyChunks().toMutableList()
        val cleaned = SpeechTextNormalizer.normalizeForSpeech(rawBuffer.toString())
        rawBuffer.clear()
        insideFence = false
        emittedFenceCue = false
        if (cleaned.isNotEmpty()) {
            hasEmittedFirstChunk = true
            emitted.add(cleaned)
        }
        return emitted
    }

    private fun drainReadyChunks(): List<String> {
        val chunks = mutableListOf<String>()
        // Never cut a sentence or emit a code cue inside a partial reasoning block.
        val stripped = SpeechTextNormalizer.stripClosedThinking(rawBuffer.toString())
        if (SpeechTextNormalizer.openThinkingStart(stripped) != null) return chunks
        var current = stripped

        // Guard against splitting inside an open Markdown code fence.
        val fenceCount = countCodeFenceLines(current)
        if (fenceCount % 2 == 1) {
            insideFence = true
            val fenceIdx = current.indexOf("```")
            if (fenceIdx >= 0) {
                val beforeFence = current.substring(0, fenceIdx)
                val normalizedBefore = SpeechTextNormalizer.normalizeForSpeech(beforeFence)
                if (normalizedBefore.isNotEmpty()) {
                    chunks.add(normalizedBefore)
                    hasEmittedFirstChunk = true
                }
                current = current.substring(fenceIdx)
                rawBuffer.clear()
                rawBuffer.append(current)
            }
            if (!emittedFenceCue) {
                emittedFenceCue = true
                chunks.add(SpeechTextNormalizer.CODE_BLOCK_SPOKEN_CUE)
                hasEmittedFirstChunk = true
            }
            return chunks
        } else if (insideFence) {
            val closeEnd = closingFenceEndIndex(current)
            if (closeEnd != null) {
                current = current.substring(closeEnd)
                rawBuffer.clear()
                rawBuffer.append(current)
                insideFence = false
                emittedFenceCue = false
            }
        }

        if (hasIncompleteSplitTagSuffix(current)) {
            return chunks
        }

        while (true) {
            val cutIndex = nextCutIndex(current) ?: break
            val candidate = current.substring(0, cutIndex)
            current = current.substring(cutIndex)
            val normalized = SpeechTextNormalizer.normalizeForSpeech(candidate)
            if (normalized.isNotEmpty()) {
                chunks.add(normalized)
                hasEmittedFirstChunk = true
            }
        }

        rawBuffer.clear()
        rawBuffer.append(current)
        return chunks
    }

    private fun nextCutIndex(buffer: String): Int? {
        if (buffer.isEmpty()) return null
        val normalizedLength = SpeechTextNormalizer.normalizeForSpeech(buffer).length
        if (normalizedLength == 0) return null

        if (!hasEmittedFirstChunk) {
            firstBoundaryIndex(buffer, SENTENCE_END_CHARS, FIRST_CHUNK_MIN_CHARS)?.let { return it }
            if (normalizedLength > FIRST_CHUNK_CLAUSE_THRESHOLD) {
                firstBoundaryIndex(buffer, CLAUSE_BOUNDARY_CHARS, FIRST_CHUNK_MIN_CHARS)?.let { return it }
                if (normalizedLength >= 42) {
                    return softWhitespaceOrCharCutIndex(buffer, 36)
                }
            }
            return null
        }

        firstBoundaryIndex(buffer, SENTENCE_END_CHARS, SUBSEQUENT_MIN_CHARS)?.let { return it }

        val paraIdx = buffer.indexOf("\n\n")
        if (paraIdx >= 0) {
            val end = paraIdx + 2
            if (SpeechTextNormalizer.normalizeForSpeech(buffer.substring(0, end)).length >= FIRST_CHUNK_MIN_CHARS) {
                return end
            }
        }

        if (normalizedLength > SUBSEQUENT_MAX_CHARS) {
            lastBoundaryIndex(
                buffer,
                CLAUSE_BOUNDARY_CHARS,
                SUBSEQUENT_MIN_CHARS,
                SUBSEQUENT_MAX_CHARS,
            )?.let { return it }
            return softWhitespaceOrCharCutIndex(buffer, SUBSEQUENT_MAX_CHARS)
        }

        return null
    }

    private fun firstBoundaryIndex(
        buffer: String,
        delimiters: Set<Char>,
        minNormalizedChars: Int,
    ): Int? {
        for (idx in buffer.indices) {
            val ch = buffer[idx]
            if (ch in delimiters && !isDecimalDot(buffer, idx)) {
                val end = idx + 1
                if (SpeechTextNormalizer.normalizeForSpeech(buffer.substring(0, end)).length >= minNormalizedChars) {
                    return end
                }
            }
        }
        return null
    }

    private fun lastBoundaryIndex(
        buffer: String,
        delimiters: Set<Char>,
        minNormalizedChars: Int,
        maxNormalizedChars: Int,
    ): Int? {
        var best: Int? = null
        for (idx in buffer.indices) {
            val ch = buffer[idx]
            if (ch in delimiters) {
                val end = idx + 1
                val len = SpeechTextNormalizer.normalizeForSpeech(buffer.substring(0, end)).length
                if (len in minNormalizedChars..maxNormalizedChars) {
                    best = end
                } else if (len > maxNormalizedChars) {
                    break
                }
            }
        }
        return best
    }

    private fun softWhitespaceOrCharCutIndex(buffer: String, maxChars: Int): Int? {
        var count = 0
        var lastSpace: Int? = null
        var idx = 0
        while (idx < buffer.length && count < maxChars) {
            val cp = buffer.codePointAt(idx)
            val step = Character.charCount(cp)
            if (Character.isWhitespace(cp)) {
                lastSpace = idx + step
            }
            idx += step
            count++
        }
        if (lastSpace != null && count >= 12) return lastSpace
        return if (idx < buffer.length) idx else null
    }

    private fun isDecimalDot(buffer: String, index: Int): Boolean {
        if (buffer[index] != '.') return false
        if (index <= 0 || index + 1 >= buffer.length) return false
        return buffer[index - 1].isDigit() && buffer[index + 1].isDigit()
    }

    private fun countCodeFenceLines(text: String): Int =
        text.split("\r\n", "\n", "\r").count { it.trim().startsWith("```") }

    private fun closingFenceEndIndex(text: String): Int? {
        val firstFence = text.indexOf("```")
        if (firstFence < 0) return null
        val afterFirstLine = text.indexOf('\n', firstFence + 3).takeIf { it >= 0 } ?: return null
        val secondFence = text.indexOf("```", afterFirstLine + 1)
        if (secondFence < 0) return null
        val endLine = text.indexOf('\n', secondFence + 3)
        return if (endLine >= 0) endLine + 1 else text.length
    }

    private fun hasIncompleteSplitTagSuffix(text: String): Boolean {
        val openIdx = text.lastIndexOf('<')
        if (openIdx < 0) return false
        val suffix = text.substring(openIdx)
        if (suffix.contains('>')) return false
        return "<amber-split/>".startsWith(suffix.lowercase()) || "<think>".startsWith(suffix.lowercase())
    }

    companion object {
        const val FIRST_CHUNK_MIN_CHARS = 6
        const val FIRST_CHUNK_CLAUSE_THRESHOLD = 18
        const val SUBSEQUENT_MIN_CHARS = 20
        const val SUBSEQUENT_MAX_CHARS = 60

        private val SENTENCE_END_CHARS = setOf('。', '！', '？', '!', '?', '\n')
        private val CLAUSE_BOUNDARY_CHARS = setOf('，', '、', '；', ',', ';', '：', ':')
    }
}
