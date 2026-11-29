package app.amber.core.ai

import app.amber.ai.provider.Model
import app.amber.core.ai.generative.GuizangHtmlDeckValidator
import app.amber.core.settings.GenerativeUiSetting
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationPromptsTest {
    @Test
    fun soulPromptWrapsAgentsMarkdown() {
        val prompt = buildAgentSoulPrompt("# agents.md\n\nStay agentic.")

        assertTrue(prompt.contains("<agents_md>"))
        assertTrue(prompt.contains("Stay agentic."))
        assertTrue(prompt.contains("</agents_md>"))
    }

    @Test
    fun generativeUiPromptIsControlledBySetting() {
        assertTrue(buildGenerativeUiPrompt(GenerativeUiSetting(enabled = false)).isEmpty())

        val prompt = buildGenerativeUiPrompt(GenerativeUiSetting())

        assertTrue(prompt.contains("show-widget"))
        assertTrue(prompt.contains("widget_code"))
        assertTrue(prompt.contains("Do not use script tags"))
        assertTrue(prompt.contains("external CDNs, fixed positioning, or navigation."))
        assertFalse(prompt.contains("""title":"Human readable title"""))
        assertFalse(prompt.contains("<svg or static HTML/CSS>"))
        assertTrue(prompt.contains("actions"))
        assertTrue(prompt.contains("renderer/spec"))
        assertTrue(prompt.contains("Do not call eval_javascript"))
        assertTrue(prompt.contains("Do NOT create widgets for tool routing"))
        assertTrue(prompt.contains("Declarative SVG animation"))
        assertTrue(prompt.contains("animateTransform"))
        assertTrue(prompt.contains("begin=\"0s\""))
        assertFalse(prompt.contains("high-fidelity exception"))
        assertTrue(prompt.contains("`html-page`"))
        assertTrue(prompt.contains("<article>"))
        assertTrue(prompt.contains("`html-deck`"))
        assertTrue(prompt.contains("""<div id="deck">"""))
        assertTrue(prompt.contains("""<section class="slide">"""))
        assertTrue(prompt.contains(GuizangHtmlDeckValidator.LOCAL_LUCIDE_URL))
        assertTrue(prompt.contains(GuizangHtmlDeckValidator.LOCAL_MOTION_URL))
        assertTrue(prompt.contains(GuizangHtmlDeckValidator.LOCAL_THREE_URL))
        assertTrue(prompt.contains("canvas, WebGL, SVG, Motion animations"))
        assertTrue(prompt.contains("close the fence"))
        assertFalse(prompt.contains("spec.html"))
        assertFalse(prompt.contains("widget_code cover/status"))
    }

    @Test
    fun fullHtmlDeckPromptDoesNotDependOnStructuredOrChartSwitches() {
        val prompt = buildGenerativeUiPrompt(
            GenerativeUiSetting(
                enabled = true,
                enableStructuredRenderers = false,
                enableInteractiveCharts = false,
            )
        )

        assertTrue(prompt.contains("`html-page`"))
        assertTrue(prompt.contains("`html-deck`"))
        assertTrue(prompt.contains("""<div id="deck">"""))
        assertFalse(prompt.contains("renderer \"vchart\""))
        assertFalse(prompt.contains("renderer/spec only for compact chart"))
    }

    @Test
    fun generativeUiPromptAddsDeepSeekVisibleOutputGuidance() {
        val prompt = buildGenerativeUiPrompt(
            setting = GenerativeUiSetting(),
            model = Model(modelId = "deepseek-v4-pro", displayName = "DeepSeek V4 Pro"),
        )

        assertTrue(prompt.contains("DeepSeek"))
        assertTrue(prompt.contains("keep hidden reasoning extremely brief"))
        assertTrue(prompt.contains("start visible content"))
        assertFalse(prompt.contains("widget_code cover/status"))
    }

    @Test
    fun generativeUiPromptAddsKimiNoToolDrawingGuidance() {
        val prompt = buildGenerativeUiPrompt(
            setting = GenerativeUiSetting(),
            model = Model(modelId = "moonshotai/kimi-k2.6-20260420", displayName = "Kimi K2.6"),
        )

        assertTrue(prompt.contains("Kimi/Moonshot"))
        assertTrue(prompt.contains("do not use function/tool calls to generate SVG"))
        assertTrue(prompt.contains("Do not call eval_javascript"))
    }

    @Test
    fun generativeUiPromptAddsMiniMaxBoundsGuidance() {
        val prompt = buildGenerativeUiPrompt(
            setting = GenerativeUiSetting(),
            model = Model(modelId = "minimax-m2.7", displayName = "MiniMax M2.7"),
        )

        assertTrue(prompt.contains("MiniMax"))
        assertTrue(prompt.contains("keep all boxes, dashed groups, arrows, and text inside it"))
        assertTrue(prompt.contains("x + width <= 656"))
    }

    @Test
    fun generativeUiPromptKeepsClaudePolishAndActions() {
        val prompt = buildGenerativeUiPrompt(
            setting = GenerativeUiSetting(),
            model = Model(modelId = "claude-sonnet-4-6", displayName = "Claude Sonnet 4.6"),
        )

        assertTrue(prompt.contains("Claude"))
        assertTrue(prompt.contains("polished, self-contained SVG widget"))
        assertTrue(prompt.contains("native actions are welcome"))
        assertTrue(prompt.contains("avoid plan/tool detours"))
    }

    @Test
    fun generativeUiPromptIncludesTaskUiProtocolAndRoutingBoundaries() {
        val prompt = buildGenerativeUiPrompt(GenerativeUiSetting())

        assertTrue(prompt.contains("```task-ui"))
        assertTrue(prompt.contains("\"kind\":\"decision|form|explore|study\""))
        assertTrue(prompt.contains("flashcard_deck"))
        assertTrue(prompt.contains("quiz_item"))
        assertTrue(prompt.contains("score_summary"))
        assertTrue(prompt.contains("value_field_id"))
        assertTrue(prompt.contains("Do NOT use `full_html` PPT covers or MiniApp for flashcards or quizzes."))
    }
}
