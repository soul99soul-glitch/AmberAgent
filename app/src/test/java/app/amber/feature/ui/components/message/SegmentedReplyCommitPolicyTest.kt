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
    fun singleBubbleWithoutSplit_holdsEntireProseDuringStreamingAndFlushesOnce() {
        val para = "这是一段完整的中文正文内容，包含多个自然段、标题、列表与结论，确保同一气泡在流式生成期间不会半途截断提交。"
        val longSingleBubble = buildString {
            append("### 核心分析\n\n")
            append((1..40).joinToString("\n\n") { "第${it}段：$para" })
            append("\n\n- 第一条结论\n\n- 第二条结论\n\n")
            append("```kotlin\nval result = 42\n```\n\n")
            append("$$\nE = mc^2\n$$\n\n")
            append("收尾总结。")
        }
        assertTrue("Expected >= 2000 chars, was ${longSingleBubble.length}", longSingleBubble.length >= 2000)

        // Blank lines, headings, lists, and closed code/math blocks must NOT trigger mid-bubble commits.
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = "$longSingleBubble\n\n", isStreaming = true),
        )

        val updates = simulateVisibleUpdates(longSingleBubble, chunkSize = 13)
        assertEquals(1, updates.size)
        assertEquals(longSingleBubble, updates.single())
    }

    @Test
    fun explicitBubbleSplit_commitsPrecedingBubbleCleanlyWithoutTagLeak() {
        val text = "第一条气泡内容。\n\n第一条第二段。\n<amber-split/>\n第二条气泡还在生成"
        val committed = committedSegmentedReplyPrefix(text = text, isStreaming = true)
        assertEquals("第一条气泡内容。\n\n第一条第二段。", committed)
        assertFalse(committed.contains("<amber-split"))

        // Blank lines surrounding `<amber-split/>` still trim cleanly to `lastNonBlankContentEnd`.
        val spaced = "第一条完整气泡\n\n<amber-split/>\n\n第二条还在写"
        assertEquals(
            "第一条完整气泡",
            committedSegmentedReplyPrefix(text = spaced, isStreaming = true),
        )

        // Leading or consecutive `<amber-split/>` never creates an empty bubble or extra update.
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = "<amber-split/>\n正文还在写", isStreaming = true),
        )
        assertEquals(
            "第一条",
            committedSegmentedReplyPrefix(
                text = "第一条\n<amber-split/>\n<amber-split/>\n第二条还在写",
                isStreaming = true,
            ),
        )
    }

    @Test
    fun multiBubbleStreaming_commitsOncePerCompletedBubbleAndFlushesFinalBubble() {
        val bubble1 = "第一条气泡：\n\n这是完整的一整条消息，中间有空行也不会提前拆出。"
        val bubble2 = "第二条气泡：\n\n```kotlin\nval x = 1\n```\n\n这里同样等气泡说完再出。"
        val bubble3 = "第三条收尾碎碎念。"
        val full = "$bubble1\n<amber-split/>\n$bubble2\n<amber-split/>\n$bubble3"

        val updates = simulateVisibleUpdates(full, chunkSize = 5)
        assertEquals(3, updates.size)
        assertEquals(listOf(bubble1), splitConversationalAssistantBubbles(updates[0]))
        assertEquals(listOf(bubble1, bubble2), splitConversationalAssistantBubbles(updates[1]))
        assertEquals(listOf(bubble1, bubble2, bubble3), splitConversationalAssistantBubbles(updates[2]))
    }

    @Test
    fun splitMarkerInsideCodeFenceOrMathBlock_isIgnoredDuringStreaming() {
        val insideBacktickFence = "示例代码如下：\n\n```xml\n<amber-split/>\n```\n\n后面还在继续写"
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = insideBacktickFence, isStreaming = true),
        )

        val insideTildeFence = "~~~xml\n<amber-split/>\n~~~\n后续还在写"
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = insideTildeFence, isStreaming = true),
        )

        val insideMathBlock = "$$\n<amber-split/>\n$$\n后续还在写"
        assertEquals(
            "",
            committedSegmentedReplyPrefix(text = insideMathBlock, isStreaming = true),
        )
    }

    @Test
    fun nonStreaming_flushesFullTextImmediatelyAndRespectsPreviouslyCommittedFloor() {
        val partial = "还没加换行的单段回复"
        assertEquals("", committedSegmentedReplyPrefix(text = partial, isStreaming = true))
        assertEquals(partial, committedSegmentedReplyPrefix(text = partial, isStreaming = false))

        // Monotonic floor when caller already committed an earlier prefix.
        assertEquals(
            "第一条气泡",
            committedSegmentedReplyPrefix(
                text = "第一条气泡\n第二条还在写",
                isStreaming = true,
                previouslyCommittedLength = "第一条气泡".length,
            ),
        )
    }

    @Test
    fun whitelistedShowWidgetFenceStreamsLiveWhileGenUiFenceStaysIsolated() {
        val widgetStream = "前文介绍\n\n```show-widget\n{\"title\":\"A\",\"widget_code\":\"<svg><rect"
        val widgetCommitted = committedSegmentedReplyPrefix(widgetStream, isStreaming = true)
        assertEquals(widgetStream, widgetCommitted)

        // Trailing potential closing fence holds back until non-fence characters or newline arrive.
        val maybeClosing = "```show-widget\n{\"title\":\"A\"}\n``"
        assertEquals(
            "```show-widget\n{\"title\":\"A\"}\n",
            committedSegmentedReplyPrefix(maybeClosing, isStreaming = true),
        )

        // genui fence commits preceding prose cleanly and isolates JSONL body until closing fence.
        val genUiStream = "先看结论。\n\n```genui\n{\"v\":2,\"op\":\"open\",\"mode\":\"native\",\"fallback\":\"摘要\"}\n"
        assertEquals("先看结论。", committedSegmentedReplyPrefix(genUiStream, isStreaming = true))
    }
}
