package app.amber.core.ai.generative

import app.amber.feature.ui.components.message.committedSegmentedReplyPrefix
import app.amber.feature.ui.components.message.evaluateSegmentedReplyCommit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenUiWave1FenceClassifierTest {

    @Test
    fun streamingArtifactClassificationStopsAtClosedWidgetBeforeFollowingProse() {
        val partial = listOf("结论", "", "```show-widget", """{"renderer":"full_html"}""").joinToString("\n")
        val complete = "$partial\n```\n\n结尾只是提到 ppt-skill"
        assertFalse(GenerativeWidgetParser.hasClosedStreamingWidget(partial))
        assertTrue(GenerativeWidgetParser.hasClosedStreamingWidget(complete))
        assertEquals(StreamingFrontendArtifact.WEBPAGE, StreamingFrontendArtifact.classify(complete))
    }

    @Test
    fun parsesExactFiveWhitelistedTagsWithCommonMarkRules() {
        val cases = listOf(
            "```genui" to GenUiSegmentedFenceTag.GENUI,
            "   ```task-ui  \t" to GenUiSegmentedFenceTag.TASK_UI,
            "~~~~show-widget" to GenUiSegmentedFenceTag.SHOW_WIDGET,
            "  ```widget" to GenUiSegmentedFenceTag.WIDGET,
            "~~~generative-ui " to GenUiSegmentedFenceTag.GENERATIVE_UI,
        )
        for ((line, expectedTag) in cases) {
            val parsed = GenUiFenceClassifier.parseOpeningFence(line)
            assertNotNull("Expected opening fence for: $line", parsed)
            assertEquals(expectedTag, parsed!!.genUiTag)
        }

        // Indented 4+ spaces or leading tab must NOT match.
        assertNull(GenUiFenceClassifier.parseOpeningFence("    ```show-widget"))
        assertNull(GenUiFenceClassifier.parseOpeningFence("\t```show-widget"))
        // Backtick in backtick info string violates CommonMark.
        assertNull(GenUiFenceClassifier.parseOpeningFence("```show-widget`"))
        // Unknown / casing variants / extra tokens are not whitelisted tags.
        assertNull(GenUiFenceClassifier.parseOpeningFence("```SHOW-WIDGET")!!.genUiTag)
        assertNull(GenUiFenceClassifier.parseOpeningFence("```show-widget extra")!!.genUiTag)
        assertNull(GenUiFenceClassifier.parseOpeningFence("```json")!!.genUiTag)
        assertNull(GenUiFenceClassifier.parseOpeningFence("```html")!!.genUiTag)
    }

    @Test
    fun closingFenceRespectsMarkerAndMinLength() {
        assertTrue(GenUiFenceClassifier.isClosingFence("```", '`', 3))
        assertTrue(GenUiFenceClassifier.isClosingFence("   ````  \t", '`', 4))
        assertFalse(GenUiFenceClassifier.isClosingFence("```", '`', 4))
        assertFalse(GenUiFenceClassifier.isClosingFence("~~~", '`', 3))
        assertFalse(GenUiFenceClassifier.isClosingFence("    ```", '`', 3))
        assertFalse(GenUiFenceClassifier.isClosingFence("``` text", '`', 3))
    }

    @Test
    fun streamingProseShowWidgetProseAcrossArbitraryChunksPreviewsSvgAndProducesSingleCard() {
        val full = buildString {
            append("先看一眼流程图 🎨\r\n\r\n")
            append("```show-widget\r\n")
            append("""{"title":"流程","widget_code":"<svg width=\"100%\" viewBox=\"0 0 680 180\"><rect x=\"24\" y=\"24\" width=\"200\" height=\"80\"/><text x=\"48\" y=\"70\">核心节点</text></svg>"}""")
            append("\r\n```\r\n\r\n")
            append("上面就是核心步骤。")
        }

        for (chunkSize in listOf(1, 3, 7, 13)) {
            var committedLen = 0
            var sawPartialSvgPreview = false
            var pos = 0
            while (pos < full.length) {
                pos = (pos + chunkSize).coerceAtMost(full.length)
                val prefix = full.substring(0, pos)
                val visible = committedSegmentedReplyPrefix(
                    text = prefix,
                    isStreaming = true,
                    previouslyCommittedLength = committedLen,
                )
                assertTrue("Monotonic commit failed at chunkSize=$chunkSize", visible.length >= committedLen)
                committedLen = visible.length
                if (visible.isNotEmpty()) {
                    val segs = GenerativeWidgetParser.parse(visible, streaming = true)
                    val partialWidget = segs.filterIsInstance<GenerativeWidgetSegment.Widget>()
                        .firstOrNull { !it.complete && it.widgetCode.contains("<svg") }
                    if (partialWidget != null) {
                        sawPartialSvgPreview = true
                    }
                }
            }
            assertTrue("Expected unclosed SVG preview for chunkSize=$chunkSize", sawPartialSvgPreview)
            val finalVisible = committedSegmentedReplyPrefix(full, isStreaming = false, previouslyCommittedLength = committedLen)
            val finalSegments = GenerativeWidgetParser.parse(finalVisible, streaming = false)
            val widgets = finalSegments.filterIsInstance<GenerativeWidgetSegment.Widget>()
            assertEquals("Expected exactly 1 final card for chunkSize=$chunkSize", 1, widgets.size)
            assertTrue(widgets.single().complete)
            val texts = finalSegments.filterIsInstance<GenerativeWidgetSegment.Text>().map { it.content }
            assertEquals(listOf("先看一眼流程图 🎨", "上面就是核心步骤。"), texts)
        }
    }

    @Test
    fun ordinaryCodeFenceHasNoStreamingPreviewInSegmentedMode() {
        val codeStream = "示例如下：\n\n```kotlin\nval answer = 42\n"
        assertEquals("", committedSegmentedReplyPrefix(codeStream, isStreaming = true))
        val closedCode = "$codeStream```\n\n继续写"
        assertEquals("", committedSegmentedReplyPrefix(closedCode, isStreaming = true))
    }

    @Test
    fun genUiFenceIsIsolatedUntilClosedAndNeverLeaksJsonlToProse() {
        val intro = "我给你整理成交互卡片："
        val openAndBody = "$intro\n\n```genui\n{\"v\":2,\"op\":\"open\",\"mode\":\"native\",\"fallback\":\"摘要\"}\n{\"op\":\"patch\",\"ops\":[]}\n"
        val decision = evaluateSegmentedReplyCommit(openAndBody, isStreaming = true)
        assertTrue(decision.hasIsolatedGenUiFence)
        val visible = openAndBody.substring(0, decision.committedLength)
        assertEquals(intro, visible)
        assertFalse(visible.contains("\"op\":\"open\""))
        assertFalse(GenUiFenceClassifier.displayText(openAndBody, streaming = true).contains("\"op\":\"open\""))

        // Closing fence resumes trailing prose and hides raw JSONL in W1 displayText.
        val closed = "$openAndBody```\n\n后续说明"
        val closedDecision = evaluateSegmentedReplyCommit(closed, isStreaming = true)
        assertFalse(closedDecision.hasIsolatedGenUiFence)
        val displayClosed = GenUiFenceClassifier.displayText(closed, streaming = false)
        assertTrue(displayClosed.contains(intro))
        assertTrue(displayClosed.contains("界面暂不可用。"))
        assertTrue(displayClosed.contains("后续说明"))
        assertFalse(displayClosed.contains("\"op\":\"open\""))
    }

    @Test
    fun nestedAndContainerWrappedGenUiFencesNeverTrigger() {
        val cases = listOf(
            "````markdown\n```show-widget\n{\"title\":\"X\",\"widget_code\":\"<svg></svg>\"}\n```\n````",
            "> ```show-widget\n> {\"title\":\"X\",\"widget_code\":\"<svg></svg>\"}\n> ```",
            "- 列表项\n  ```show-widget\n  {\"title\":\"X\",\"widget_code\":\"<svg></svg>\"}\n  ```",
            "$$\n```show-widget\n{\"title\":\"X\",\"widget_code\":\"<svg></svg>\"}\n```\n$$",
            "<div>\n```show-widget\n{\"title\":\"X\",\"widget_code\":\"<svg></svg>\"}\n```\n</div>",
            "    ```show-widget\n    {\"title\":\"X\",\"widget_code\":\"<svg></svg>\"}\n    ```",
        )
        for (sample in cases) {
            assertEquals("Expected no passthrough for nested sample:\n$sample", "", committedSegmentedReplyPrefix(sample, isStreaming = true))
            assertFalse("Expected no widget fence detected for:\n$sample", GenerativeWidgetParser.containsWidgetFence(sample))
            assertNull("Expected no streaming artifact for:\n$sample", StreamingFrontendArtifact.classify(sample, hint = StreamingFrontendArtifact.PRESENTATION))
        }
    }

    @Test
    fun streamingFrontendArtifactRecognizesFiveDecksAndSlideIntent() {
        val streamingDecks = listOf(
            """{"title":"Launch","renderer":"full_html","spec":{"html":"<div id=\"deck\">""",
            """{"renderer":"full_html","spec":{"html":"<section class=\"slide intro\">""",
            """{"renderer":"full_html","spec":{"html":"<div class=\"slides\">""",
            """{"renderer":"full_html","spec":{"source":"ppt-skill","html":"<!DOCTYPE html>""",
            """{"renderer":"slides","spec":{"slides":[""",
        )
        for (deck in streamingDecks) {
            assertEquals(
                "Expected PRESENTATION for $deck",
                StreamingFrontendArtifact.PRESENTATION,
                StreamingFrontendArtifact.classify("```show-widget\n$deck"),
            )
        }
        val opening = "下面开始做。\n\n```show-widget\n" + """{"renderer": "full_html","spec":{"html":"<html>"""
        assertEquals(
            StreamingFrontendArtifact.PRESENTATION,
            StreamingFrontendArtifact.classify(opening, hint = StreamingFrontendArtifact.PRESENTATION),
        )
        assertNull(StreamingFrontendArtifact.classify("```show-widget\n", hint = StreamingFrontendArtifact.PRESENTATION))
        assertNull(
            StreamingFrontendArtifact.classify(
                "```show-widget\n{\"renderer\":\"chart\"",
                hint = StreamingFrontendArtifact.PRESENTATION,
            ),
        )
    }

    @Test
    fun streamingFrontendArtifactRecognizesWebpageAndMiniApp() {
        val webpage = "```show-widget\n" + """{"title":"Preview","renderer":"full_html","spec":{"html":"<main>"""
        assertEquals(StreamingFrontendArtifact.WEBPAGE, StreamingFrontendArtifact.classify(webpage))
        assertEquals(
            StreamingFrontendArtifact.WEBPAGE,
            StreamingFrontendArtifact.classify(webpage, hint = StreamingFrontendArtifact.MINI_APP),
        )
        val app = "```json\n" + """{"title":"Budget","description":"Calculate total","html":"<main>"""
        assertEquals(StreamingFrontendArtifact.MINI_APP, StreamingFrontendArtifact.classify(app))
        assertEquals(
            StreamingFrontendArtifact.MINI_APP,
            StreamingFrontendArtifact.classify("""{"title":"Budget"""", hint = StreamingFrontendArtifact.MINI_APP),
        )
        assertEquals(
            StreamingFrontendArtifact.MINI_APP,
            StreamingFrontendArtifact.classify("```html\n<!DOCTYPE html>", hint = StreamingFrontendArtifact.MINI_APP),
        )
        assertNull(StreamingFrontendArtifact.classify("我来写一个小应用。", hint = StreamingFrontendArtifact.MINI_APP))
    }

    @Test
    fun streamingFrontendArtifactLeavesOrdinaryHtmlInMarkdown() {
        assertNull(StreamingFrontendArtifact.classify("这样书写：\n\n```html\n<!DOCTYPE html>\n<html>\n```"))
        assertNull(StreamingFrontendArtifact.classify("每个文档都从 <html> 开始。"))
        val nestedWidgetExample = "````markdown\n```show-widget\n{\"renderer\":\"full_html\"}\n```\n````"
        assertNull(
            StreamingFrontendArtifact.classify(nestedWidgetExample, hint = StreamingFrontendArtifact.PRESENTATION),
        )
    }

    @Test
    fun legacyTaskUiAndStudyRemainCompatible() {
        val study = """
            先复习三个词：
            ```task-ui
            {"kind":"study","title":"词汇闪卡","components":[{"id":"fc1","kind":"flashcard","front":"Resilient","back":"有韧性的"},{"id":"q1","kind":"quiz_item","title":"含义？","options":[{"id":"a","label":"有韧性的","value":"A"},{"id":"b","label":"脆弱的","value":"B"}],"correct_option":"A"}]}
            ```
        """.trimIndent()
        val segments = GenerativeWidgetParser.parse(study, streaming = false)
        assertEquals(2, segments.size)
        assertTrue(segments[1] is GenerativeWidgetSegment.TaskUi)
        val doc = (segments[1] as GenerativeWidgetSegment.TaskUi).document
        assertEquals(TaskUiKind.STUDY, doc.kind)
        assertEquals(2, doc.components.size)
    }
}
