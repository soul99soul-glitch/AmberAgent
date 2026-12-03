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
    private val fencedCodeRegex = Regex("```[\\s\\S]*?(?:```|\\z)")
    private val inlineCodeRegex = Regex("`([^`]+)`")
    private val markdownImageRegex = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val markdownLinkRegex = Regex("\\[([^\\]]+)]\\((https?://[^)]+)\\)")
    private val bareUrlRegex = Regex("https?://[^\\s<>，。！？；、）]+")
    private val headingPrefixRegex = Regex("(?m)^\\s{0,3}#{1,6}\\s+")
    private val blockquotePrefixRegex = Regex("(?m)^\\s*>+\\s?")
    private val listBulletRegex = Regex("(?m)^\\s*(?:[-*+•]|\\d+[.)、])\\s+")
    private val tableDividerRegex = Regex("(?m)^\\s*\\|?[\\s:-]+\\|[\\s|:-]*$")
    private val tableRowRegex = Regex("(?m)^\\s*\\|.+\\|\\s*$")
    private val emphasisRegex = Regex("(\\*\\*|__|~~|\\*)")
    private val sentenceSplitRegex = Regex("(?<=[。！？!?])\\s*|\\n+")

    fun formatForSpeech(
        rawText: String,
        hasMediaDelivery: Boolean = false,
        maxSentences: Int = 2,
        maxChars: Int = 120,
        hasImageDelivery: Boolean = hasMediaDelivery,
        hasTimelineReply: Boolean = true,
    ): VoiceDualTrackResult {
        val withoutMarkers = stripAssistantBubbleSplitMarkers(rawText).trim()
        val mediaCue = if (hasImageDelivery) "图和详情我发对话里了。" else "文件和详情我发对话里了。"
        if (withoutMarkers.isEmpty()) {
            return if (hasMediaDelivery) {
                VoiceDualTrackResult(
                    spokenText = mediaCue,
                    hasRichVisualContent = true,
                )
            } else {
                VoiceDualTrackResult(spokenText = "", hasRichVisualContent = false)
            }
        }

        val hasCodeBlock = fencedCodeRegex.containsMatchIn(withoutMarkers)
        val hasUrl = bareUrlRegex.containsMatchIn(withoutMarkers) || markdownLinkRegex.containsMatchIn(withoutMarkers)
        val hasMarkdownImage = markdownImageRegex.containsMatchIn(withoutMarkers)
        val hasTable = tableDividerRegex.containsMatchIn(withoutMarkers) || tableRowRegex.findAll(withoutMarkers).count() >= 2
        val listLineCount = listBulletRegex.findAll(withoutMarkers).count()
        val hasLongList = listLineCount >= 3
        val isLongStructured = withoutMarkers.length > maxChars + 60 &&
            (headingPrefixRegex.containsMatchIn(withoutMarkers) || listLineCount >= 2)

        val hasRichContent = hasMediaDelivery || hasCodeBlock || hasUrl || hasMarkdownImage ||
            hasTable || hasLongList || isLongStructured

        var cleaned = withoutMarkers
            .replace(fencedCodeRegex, " ")
            .replace(tableDividerRegex, " ")
            .replace(tableRowRegex, " ")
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
        if (spoken.isEmpty() && hasRichContent) {
            spoken = when {
                hasMediaDelivery -> mediaCue
                hasTimelineReply -> "详情我发对话里了。"
                else -> ""
            }
            return VoiceDualTrackResult(spokenText = spoken, hasRichVisualContent = true)
        }

        if (hasRichContent && (hasMediaDelivery || hasTimelineReply) && !alreadyMentionsChatDelivery(spoken)) {
            val cue = when {
                hasMediaDelivery -> mediaCue
                hasMarkdownImage -> "图和详情我发对话里了。"
                else -> "详情我发对话里了。"
            }
            spoken = if (spoken.endsWithPunctuation()) {
                "$spoken$cue"
            } else {
                "$spoken，$cue"
            }
        }

        return VoiceDualTrackResult(
            spokenText = spoken,
            hasRichVisualContent = hasRichContent,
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
