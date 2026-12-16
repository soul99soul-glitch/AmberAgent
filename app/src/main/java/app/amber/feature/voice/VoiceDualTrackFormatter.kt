package app.amber.feature.voice

import app.amber.core.ai.stripAssistantBubbleSplitMarkers

data class VoiceDualTrackResult(
    val spokenText: String,
    val hasRichVisualContent: Boolean,
)

/**
 * Dual-track delivery formatter:
 * Keeps rich markdown, tables, links, code blocks, and images intact in the chat timeline /
 * artifact shelf while distilling a crisp 1–2 sentence natural spoken takeaway for voice playback.
 */
object VoiceDualTrackFormatter {
    private val inlineCodeRegex = Regex("`([^`]+)`")
    private val markdownImageRegex = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val markdownLinkRegex = Regex("""\[([^\]]+)]\([^)]+\)""")
    private val bareUrlRegex = Regex("""(?i)(?:https?://|www\.)[^\s<>，。！？；、）]+""")
    private val headingPrefixRegex = Regex("""(?m)^ {0,3}#{1,6}[ \t]+""")
    private val blockquotePrefixRegex = Regex("(?m)^\\s*>+\\s?")
    private val listBulletRegex = Regex("(?m)^\\s*(?:[-*+•]|\\d+[.)、])\\s+")
    private val emphasisRegex = Regex("(\\*\\*|__|(?<!~)~~(?!~)|\\*)")
    private val sentenceSplitRegex = Regex("(?<=[。！？!?])\\s*|\\n+")

    fun formatForSpeech(
        rawText: String,
        hasMediaDelivery: Boolean = false,
        maxSentences: Int = 2,
        maxChars: Int = 120,
        hasImageDelivery: Boolean = hasMediaDelivery,
        hasTimelineReply: Boolean = false,
        speakFullProse: Boolean = true,
    ): VoiceDualTrackResult {
        val withoutMarkers = stripAssistantBubbleSplitMarkers(rawText).trim().replace("\r\n", "\n").replace('\r', '\n')
        val mediaCue = if (hasImageDelivery) "图片已发送。" else "文件已发送。"
        if (withoutMarkers.isEmpty()) {
            return if (hasMediaDelivery) {
                VoiceDualTrackResult(
                    spokenText = if (hasTimelineReply) mediaCue else "",
                    hasRichVisualContent = true,
                )
            } else {
                VoiceDualTrackResult(spokenText = "", hasRichVisualContent = false)
            }
        }

        val prose = SpeechTextNormalizer.replaceFencedCodeBlocks(withoutMarkers, cue = " ")
        val hasCodeBlock = prose != withoutMarkers
        val withoutTables = SpeechTextNormalizer.replaceMarkdownTables(prose, cue = " ")
        val hasUrl = bareUrlRegex.containsMatchIn(withoutMarkers) || markdownLinkRegex.containsMatchIn(withoutMarkers)
        val hasMarkdownImage = markdownImageRegex.containsMatchIn(withoutMarkers)
        val listLineCount = listBulletRegex.findAll(withoutMarkers).count()
        val hasLongList = listLineCount >= 3
        val hasRichContent = hasCodeBlock || hasUrl || hasMarkdownImage ||
            withoutTables != prose || hasLongList || headingPrefixRegex.containsMatchIn(withoutMarkers)

        val cleaned = withoutTables
            .replace(markdownImageRegex, " ")
            .replace(markdownLinkRegex, "$1")
            .replace(bareUrlRegex, " ")
            .replace(inlineCodeRegex, "$1")
            .replace(headingPrefixRegex, "")
            .replace(blockquotePrefixRegex, "")
            .replace(listBulletRegex, "")
            .replace(emphasisRegex, "")
            .replace(Regex("[ \\t\\r]+"), " ")
            .replace(Regex("\\n{2,}"), "\n")
            .trim()

        if (!hasRichContent && speakFullProse) {
            return VoiceDualTrackResult(cleaned, hasMediaDelivery)
        }

        val sentences = sentenceSplitRegex
            .split(cleaned)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.all { ch -> ch == '-' || ch == '=' || ch == '|' || ch == '—' } }

        val picked = StringBuilder()
        var count = 0
        for (sentence in sentences) {
            if (count >= maxSentences.coerceAtLeast(1)) break
            val candidate = if (picked.isEmpty()) sentence else "${picked}${if (picked.endsWithPunctuation()) "" else "，"}$sentence"
            if (candidate.length > maxChars && picked.isNotEmpty()) {
                break
            }
            picked.clear()
            picked.append(candidate.take(maxChars))
            count++
        }

        var spoken = picked.toString().trim()
        if (spoken.isEmpty()) {
            spoken = cleaned.replace('\n', ' ').trim().take(maxChars)
        }
        if (hasRichContent && hasTimelineReply && !alreadyMentionsChatDelivery(spoken)) {
            val cue = when {
                hasCodeBlock -> "完整代码我发在对话里了。"
                hasUrl -> "具体链接和详情我发在对话里了。"
                else -> "完整内容我发在对话里了。"
            }
            spoken = if (spoken.isEmpty() || spoken.endsWithPunctuation()) {
                "$spoken$cue"
            } else {
                "$spoken，$cue"
            }
        }

        return VoiceDualTrackResult(
            spokenText = spoken,
            hasRichVisualContent = hasRichContent || hasMediaDelivery,
        )
    }

    private fun alreadyMentionsChatDelivery(text: String): Boolean =
        text.contains("对话里") ||
            text.contains("聊天里") ||
            text.contains("文字记录") ||
            text.contains("发给你了") ||
            text.contains("发到对话") ||
            text.contains("发送到对话")

    private fun CharSequence.endsWithPunctuation(): Boolean {
        val last = lastOrNull() ?: return false
        return last in setOf('。', '！', '？', '!', '?', '；', ';')
    }
}
