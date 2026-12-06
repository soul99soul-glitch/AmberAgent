package app.amber.feature.ui.components.richtext

import android.app.Application
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.AnnotatedString
import app.amber.core.settings.Settings
import app.amber.feature.ui.components.richtext.tree.JvmMdNode
import app.amber.feature.ui.components.richtext.tree.MdNode
import app.amber.feature.ui.components.richtext.tree.MdNodeType
import app.amber.feature.ui.context.LocalSettings
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class StreamingCharRevealComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private fun parseFirstParagraph(markdown: String): MdNode {
        val root = JvmMdNode(
            MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(markdown),
            markdown,
            null,
        )
        return root.children.first { it.type == MdNodeType.Paragraph }
    }

    private fun renderedParagraphText(): AnnotatedString {
        val node = compose.onNodeWithTag("reveal-paragraph").fetchSemanticsNode()
        val own = node.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()
        if (own != null) return own
        return node.children.firstNotNullOf { child ->
            child.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()
        }
    }

    @Test
    fun paragraphSplitClearsLiveSuffixYetPromotedTailFinishesFadeAndStopsClock() {
        var content by mutableStateOf("就是屏幕锁着、")
        var liveSuffix by mutableStateOf("Amber 退在后台。\n\n## 能干啥")
        var liveSuffixSourceOffset by mutableIntStateOf(52)

        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val parsedNode = parseFirstParagraph(content)
                CompositionLocalProvider(
                    LocalSettings provides Settings(),
                    LocalContentColor provides Color.Black,
                ) {
                    MaterialTheme {
                        Paragraph(
                            node = parsedNode,
                            content = content,
                            modifier = Modifier.testTag("reveal-paragraph"),
                            liveSuffix = liveSuffix,
                            liveSuffixSourceOffset = liveSuffixSourceOffset,
                            revealNowSeedNanos = { compose.mainClock.currentTime * 1_000_000L },
                        )
                    }
                }
            }

            // Advance 2 frames: inline suffix "Amber 退在后台。" is mid-fade.
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            val midStream = renderedParagraphText()
            assertEquals("就是屏幕锁着、Amber 退在后台。", midStream.text)
            assertTrue(
                "expected mid-fade reveal spans while streaming, got ${midStream.spanStyles}",
                midStream.spanStyles.any { it.item.color.alpha < 1f },
            )

            // Paragraph split: parser promotes tail into this paragraph and clears liveSuffix
            // (EMPTY_STREAMING_LIVE_SUFFIX -> sourceOffset = 0) on the same frame.
            content = "就是屏幕锁着、Amber 退在后台。"
            liveSuffix = ""
            liveSuffixSourceOffset = 0
            compose.mainClock.advanceTimeByFrame()

            // Immediately after promotion, tail characters must continue their fade curve (not snap or wrong offset).
            val rightAfterSplit = renderedParagraphText()
            assertEquals("就是屏幕锁着、Amber 退在后台。", rightAfterSplit.text)
            assertTrue(
                "promoted tail should continue fading on split frame instead of snapping/missing offset",
                rightAfterSplit.spanStyles.any { it.start >= "就是屏幕锁着、".length && it.item.color.alpha < 1f },
            )

            // Advance enough frames for fade + stagger (200ms + 140ms) to finish completely.
            repeat(35) {
                compose.mainClock.advanceTimeByFrame()
            }
            val settled = renderedParagraphText()
            assertEquals("就是屏幕锁着、Amber 退在后台。", settled.text)
            assertTrue(
                "all promoted tail chars must reach alpha=1f with no residual translucent spans, got ${settled.spanStyles}",
                settled.spanStyles.none { it.item.color.alpha < 1f },
            )
            assertTrue("no reveal SpanStyle should remain after settling", settled.spanStyles.isEmpty())
        } finally {
            compose.mainClock.autoAdvance = true
        }
        // Re-enabling autoAdvance and calling waitForIdle() proves the reveal frame clock
        // exited cleanly with zero lingering withFrameNanos callbacks.
        compose.waitForIdle()
        assertTrue(renderedParagraphText().spanStyles.isEmpty())
    }

    @Test
    fun replyEndSameFramePromotionAndEmptySuffixCompletesFullFadeToOpaque() {
        var content by mutableStateOf("要不要俺现在先给它发条消息喊一声？")
        var liveSuffix by mutableStateOf("还是它就在那搁着，不用管")
        var liveSuffixSourceOffset by mutableIntStateOf(120)

        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val parsedNode = parseFirstParagraph(content)
                CompositionLocalProvider(
                    LocalSettings provides Settings(),
                    LocalContentColor provides Color.Black,
                ) {
                    MaterialTheme {
                        Paragraph(
                            node = parsedNode,
                            content = content,
                            modifier = Modifier.testTag("reveal-paragraph"),
                            liveSuffix = liveSuffix,
                            liveSuffixSourceOffset = liveSuffixSourceOffset,
                            revealNowSeedNanos = { compose.mainClock.currentTime * 1_000_000L },
                        )
                    }
                }
            }

            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            val midStream = renderedParagraphText()
            assertTrue(
                "expected mid-fade spans before reply end",
                midStream.spanStyles.any { it.item.color.alpha < 1f },
            )

            // Same-frame reply completion: final tail promoted AND liveSuffixSourceOffset drops 120 -> 0.
            content = "要不要俺现在先给它发条消息喊一声？还是它就在那搁着，不用管"
            liveSuffix = ""
            liveSuffixSourceOffset = 0
            compose.mainClock.advanceTimeByFrame()

            val afterEnd = renderedParagraphText()
            assertEquals("要不要俺现在先给它发条消息喊一声？还是它就在那搁着，不用管", afterEnd.text)
            val tailStart = "要不要俺现在先给它发条消息喊一声？".length
            val tailSpans = afterEnd.spanStyles.filter { it.start >= tailStart && it.item.color.alpha < 1f }
            assertTrue(
                "final promoted tail must match its prior source offset (120) and continue fading, got ${afterEnd.spanStyles}",
                tailSpans.isNotEmpty(),
            )
            // Alpha must monotonically increase across subsequent frames until 100% opaque.
            val firstCharAlphaAtEnd = tailSpans.first().item.color.alpha
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            val laterSpans = renderedParagraphText().spanStyles.filter { it.start >= tailStart }
            val laterAlpha = laterSpans.firstOrNull()?.item?.color?.alpha ?: 1f
            assertTrue(
                "promoted tail alpha must advance rather than freeze ($firstCharAlphaAtEnd -> $laterAlpha)",
                laterAlpha > firstCharAlphaAtEnd,
            )

            repeat(35) {
                compose.mainClock.advanceTimeByFrame()
            }
            val finalText = renderedParagraphText()
            assertEquals("要不要俺现在先给它发条消息喊一声？还是它就在那搁着，不用管", finalText.text)
            assertTrue(
                "final text must be 100% opaque with no translucent SpanStyles remaining, got ${finalText.spanStyles}",
                finalText.spanStyles.isEmpty(),
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
        // Confirms zero lingering frame callbacks after final reveal settles.
        compose.waitForIdle()
        assertTrue(renderedParagraphText().spanStyles.isEmpty())
    }
}
