package app.amber.feature.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentedReplyCommitPolicyTest {

    private fun simulateVisibleUpdates(fullText: String, chunkSize: Int = 7): List<String> {
        val updates = mutableListOf<String>()
        var committedLen = 0
        var lastVisible = ""
        var pos = 0
        while (pos < fullText.length) {
            pos = (pos + chunkSize).coerceAtMost(fullText.length)
            val prefix = fullText.substring(0, pos)
            val visible = committedSegmentedReplyPrefix(
                text = prefix,
                isStreaming = true,
                previouslyCommittedLength = committedLen,
            )
            assertTrue(
                "Committed prefix must be monotonic (${visible.length} < $committedLen)",
                visible.length >= committedLen,
            )
            committedLen = visible.length
            if (visible.isNotEmpty() && visible != lastVisible) {
                updates.add(visible)
                lastVisible = visible
            }
        }
        val finalVisible = committedSegmentedReplyPrefix(
            text = fullText,
            isStreaming = false,
            previouslyCommittedLength = committedLen,
        )
        assertEquals(fullText, finalVisible)
        if (finalVisible.isNotEmpty() && finalVisible != lastVisible) {
            updates.add(finalVisible)
        }
        return updates
    }

    @Test
    fun shortReplyWithMultipleBlankLines_makesZeroStreamingCommitsAndFlushesOnce() {
        val shortReply = """
            好的，我明白了。

            这里有两点：

            第一，先看下状态。

            第二，确认后再推进。
        """.trimIndent()

        // While streaming, even with multiple blank lines, total trimmed length < 160 -> 0 commits.
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = "$shortReply\n\n", isStreaming = true),
        )

        val updates = simulateVisibleUpdates(shortReply, chunkSize = 3)
        assertEquals(1, updates.size)
        assertEquals(shortReply, updates.single())
    }

    @Test
    fun mediumReplies_landNaturallyInOneToThreeTotalUpdates() {
        val para = "这是一段内容扎实、信息完整的中文回复段落，用来验证中等长度回复在分段呈现模式下的自然提交节奏，不会碎成逐行蹦出。"
        // ~400 chars (7 paragraphs of ~55 chars)
        val medium400 = (1..7).joinToString("\n\n") { "第${it}段：$para" }
        assertTrue(medium400.length in 300..500)
        val updates400 = simulateVisibleUpdates(medium400, chunkSize = 5)
        assertTrue(
            "Expected 400-char reply to land in 1..3 updates, got ${updates400.size}",
            updates400.size in 1..3,
        )

        // ~780 chars (13 paragraphs of ~58 chars)
        val medium780 = (1..13).joinToString("\n\n") { "第${it}段：$para" }
        assertTrue(medium780.length in 700..850)
        val updates780 = simulateVisibleUpdates(medium780, chunkSize = 5)
        assertTrue(
            "Expected 780-char reply to land in 1..3 updates, got ${updates780.size}",
            updates780.size in 1..3,
        )
    }

    @Test
    fun veryLongReply2500Chars_strictlyCapsTotalUpdatesAtFive() {
        val para = "这是一段用于长回复压测的正文内容，模拟模型连续输出多个自然段、技术说明与结论分析，确保单气泡流式更新次数严格封顶。"
        val longReply = (1..45).joinToString("\n\n") { idx ->
            "段落 $idx：$para"
        }
        assertTrue("Expected >= 2500 chars, was ${longReply.length}", longReply.length >= 2500)

        val updates = simulateVisibleUpdates(longReply, chunkSize = 9)
        assertEquals("Expected 4 streaming commits + 1 final flush = 5 total updates", 5, updates.size)
        assertTrue(updates.size <= 5)
    }

    @Test
    fun hangingOpeners_headingsRulesAndShortColonLeadInsNeverCommitOrphanedAtBlankLine() {
        val intro140 = "a".repeat(140)

        // 1. Heading after 140-char intro pushes cumulative length >= 160, but blank line right after
        // heading must NOT commit an orphaned heading.
        val withHeading = "$intro140\n\n### 核心实施步骤与详细说明方案\n\n"
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = withHeading, isStreaming = true),
        )
        // Once the body paragraph completes after the heading, heading + body commit together.
        val headingAndBody = "${withHeading}这里是紧跟在标题后面的完整正文内容。\n\n下一段还在写"
        assertEquals(
            "$intro140\n\n### 核心实施步骤与详细说明方案\n\n这里是紧跟在标题后面的完整正文内容。",
            committedSegmentedReplyPrefix(text = headingAndBody, isStreaming = true),
        )

        // 2. Horizontal rule (--- / *** / ___) never commits orphaned at blank line.
        for (rule in listOf("---", "***", "___")) {
            // Intro (158 chars) + rule (3 chars) = 161 >= 160, still must NOT commit at blank line after rule.
            val combined = "${"c".repeat(158)}\n$rule\n\n"
            assertEquals(
                "Rule $rule must stay attached to following block",
                "",
                committedSegmentedReplyPrefix(text = combined, isStreaming = true),
            )
            // Once a body paragraph follows the rule, the whole block commits cleanly.
            val withBody = "${combined}分隔线后面的正文内容。\n\n后续还在生成"
            assertEquals(
                "${"c".repeat(158)}\n$rule\n\n分隔线后面的正文内容。",
                committedSegmentedReplyPrefix(text = withBody, isStreaming = true),
            )
        }

        // 3. Short colon lead-ins (`:`, `：`, `:**`, `：**`, length <= 60) never commit orphaned.
        for (leadIn in listOf("具体步骤如下：", "Key steps:", "**核心原因：**", "**Details:**")) {
            val withLeadIn = "${"d".repeat(155)}\n$leadIn\n\n"
            assertEquals(
                "Short lead-in '$leadIn' must not commit at blank line",
                "",
                committedSegmentedReplyPrefix(text = withLeadIn, isStreaming = true),
            )
        }

        // 4. Long line (> 60 chars) ending with colon is NOT treated as a short lead-in and commits normally.
        val longColonParagraph = "这是一段超过六十个字符的完整说明文字，哪怕它最后恰好以中文冒号结尾也不应该被当作短引导行而无限期挂起，" +
            "这里补充足够多的背景细节和上下文说明来确保整段文字本身就能稳稳达到首次提交阈值一百六十个字以上，".repeat(2) +
            "这样在空行到来时就会按正常段落提交："
        assertTrue(longColonParagraph.length >= 160)
        assertEquals(
            longColonParagraph,
            committedSegmentedReplyPrefix(text = "$longColonParagraph\n\n后续还在生成", isStreaming = true),
        )
    }

    @Test
    fun looseList_staysGroupedAcrossBlankLinesAndCommitsWholeGroupOnNonListLine() {
        val item1 = "- 第一条要点：" + "甲".repeat(85)
        val item2 = "- 第二条要点：" + "乙".repeat(85)
        val continuation = "  这是第二条的缩进续行补充说明。"
        val item3 = "- 第三条要点：" + "丙".repeat(40)

        // After item1 + blank line + item2 + blank line (already > 180 chars): still NOT committed mid-list.
        val midLooseList = "$item1\n\n$item2\n\n"
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = midLooseList, isStreaming = true),
        )

        // Indented continuation after blank line merges into the list and keeps it uncommitted.
        val withContinuation = "$midLooseList$continuation\n\n"
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = withContinuation, isStreaming = true),
        )

        // Third list item after blank line also merges without splitting.
        val withThirdItem = "$withContinuation$item3\n\n"
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = withThirdItem, isStreaming = true),
        )

        // Once a non-list line finishes, the entire loose list commits as one unit while the new line stays uncommitted.
        val withTrailingSummary = "${withThirdItem}以上三点就是完整排查结论。\n后续还在生成"
        assertEquals(
            "$item1\n\n$item2\n\n$continuation\n\n$item3",
            committedSegmentedReplyPrefix(text = withTrailingSummary, isStreaming = true),
        )

        // Ordered loose lists (`1. ` and `2) `) follow the same whole-group rule.
        val orderedList = "1. ${"一".repeat(90)}\n\n2) ${"二".repeat(90)}\n\n"
        assertEquals("", committedSegmentedReplyPrefix(text = orderedList, isStreaming = true))
        assertEquals(
            orderedList.trimEnd(),
            committedSegmentedReplyPrefix(text = "${orderedList}总结收尾。\n", isStreaming = true),
        )
    }

    @Test
    fun fencedCodeAndDisplayMathBlocks_neverSplitMidBlockAndRespectThresholds() {
        // Large open code block (> 200 chars) with internal blank lines never commits while open.
        val openCode = "```kotlin\n${"val line = 1234567890\n".repeat(6)}\n${"val more = 9876543210\n".repeat(6)}"
        assertEquals("", committedSegmentedReplyPrefix(text = openCode, isStreaming = true))

        // Closing the large code block commits immediately.
        val closedCode = "${openCode}```\n后续说明还在生成"
        assertEquals(
            "${openCode}```",
            committedSegmentedReplyPrefix(text = closedCode, isStreaming = true),
        )

        // Tilde fence (`~~~`) behaves identically.
        val closedTilde = "~~~python\n${"x = 12345678901234567890\n".repeat(8)}\n~~~\n后续"
        assertEquals(
            closedTilde.substringBefore("\n后续"),
            committedSegmentedReplyPrefix(text = closedTilde, isStreaming = true),
        )

        // Short code block (< 160 chars) does NOT trigger a fragmented commit on close alone.
        val tinyCode = "```kotlin\nval a = 1\n\nval b = 2\n```\n"
        assertEquals("", committedSegmentedReplyPrefix(text = tinyCode, isStreaming = true))

        // Large display math block (`$$`) never splits mid-block and commits on closing `$$`.
        val openMath = "$$\n${"a_i + b_i = c_i + d_i\n".repeat(5)}\n${"x_i + y_i = z_i + w_i\n".repeat(5)}"
        assertEquals("", committedSegmentedReplyPrefix(text = openMath, isStreaming = true))
        val closedMath = "${openMath}$$\n推导完毕"
        assertEquals(
            "${openMath}$$",
            committedSegmentedReplyPrefix(text = closedMath, isStreaming = true),
        )
    }

    @Test
    fun explicitBubbleSplit_commitsPreviousBubbleAndResetsPerBubbleCounter() {
        val para = "这是一段用于验证多气泡独立计数的完整正文内容，确保每个气泡都能按照自己的递增阈值独立推进并各自封顶五次。"
        val bubble1 = (1..40).joinToString("\n\n") { "气泡一第${it}段：$para" }
        val bubble2 = (1..40).joinToString("\n\n") { "气泡二第${it}段：$para" }
        val full = "$bubble1\n<amber-split/>\n$bubble2"

        val bubble1Updates = mutableSetOf<String>()
        val bubble2Updates = mutableSetOf<String>()
        var committedLen = 0
        var pos = 0
        while (pos < full.length) {
            pos = (pos + 23).coerceAtMost(full.length)
            val visible = committedSegmentedReplyPrefix(
                text = full.substring(0, pos),
                isStreaming = true,
                previouslyCommittedLength = committedLen,
            )
            committedLen = visible.length
            val bubbles = splitConversationalAssistantBubbles(visible)
            if (bubbles.isNotEmpty()) bubble1Updates.add(bubbles[0])
            if (bubbles.size >= 2) bubble2Updates.add(bubbles[1])
        }
        val finalBubbles = splitConversationalAssistantBubbles(
            committedSegmentedReplyPrefix(text = full, isStreaming = false, previouslyCommittedLength = committedLen),
        )
        assertEquals(2, finalBubbles.size)
        bubble1Updates.add(finalBubbles[0])
        bubble2Updates.add(finalBubbles[1])

        assertEquals("Bubble 1 must cap at <= 5 updates (4 streaming + 1 split flush)", 5, bubble1Updates.size)
        assertEquals("Bubble 2 must independently get its own 5-update budget", 5, bubble2Updates.size)

        // Short bubble 1 commits cleanly upon `<amber-split/>` without leaking the tag.
        assertEquals(
            "好呀，我先帮你看一眼！",
            committedSegmentedReplyPrefix(
                text = "好呀，我先帮你看一眼！\n<amber-split/>\n第二条还在写",
                isStreaming = true,
            ),
        )
        // Leading `<amber-split/>` with nothing before it must NOT commit an empty bubble.
        assertEquals(
            "",
            committedSegmentedReplyPrefix(
                text = "<amber-split/>\n正文还在写",
                isStreaming = true,
            ),
        )
        assertFalse(
            committedSegmentedReplyPrefix(
                text = "好呀\n<amber-split/>\n第二条",
                isStreaming = true,
            ).contains("<amber-split"),
        )
    }
}
