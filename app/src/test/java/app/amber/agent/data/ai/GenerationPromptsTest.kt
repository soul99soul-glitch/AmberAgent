package app.amber.core.ai

import app.amber.ai.provider.Model
import app.amber.core.ai.generative.GuizangHtmlDeckValidator
import app.amber.core.ai.prompts.PromptRendererVersion
import app.amber.core.ai.prompts.SoulPromptV2Catalog
import app.amber.core.settings.DEFAULT_AGENT_SOUL_MARKDOWN
import app.amber.core.settings.GenerativeUiSetting
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.prompts.AgentSoulStore
import org.junit.Assert.assertEquals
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
        assertEquals(prompt, buildAgentExecutionDisciplinePrompt("# agents.md\n\nStay agentic."))
    }

    @Test
    fun promptIdentityRendererSeparatesExecutionDisciplineAndPersonaWhilePreservingV1Default() {
        assertEquals(PromptRendererVersion.V1, agentPromptIdentityRendererFor().version)

        val soul = AgentSoulState(
            displayName = "小琥珀",
            tagline = "克制直接",
            soulMarkdown = "短句直说。",
            isDefault = false,
        )
        val sections = V1AgentPromptIdentityRenderer.render(
            executionGuideMarkdown = "# Android tool guidance\nUse tools.",
            soul = soul,
        )
        assertEquals(buildAgentSoulPrompt("# Android tool guidance\nUse tools."), sections.executionDisciplinePrompt)
        assertEquals(buildAgentPersonaPrompt(soul), sections.personaPrompt)
        assertFalse(sections.executionDisciplinePrompt.contains("小琥珀"))
        assertFalse(sections.personaPrompt.contains("<agents_md>"))

        val isolated = V1AgentPromptIdentityRenderer.render(
            executionGuideMarkdown = "# Android tool guidance",
            soul = soul,
            isolateAgentPersona = true,
        )
        assertEquals("", isolated.executionDisciplinePrompt)
        assertEquals("", isolated.personaPrompt)

        val customRenderer = object : AgentPromptIdentityRenderer {
            override val version: PromptRendererVersion = PromptRendererVersion.V2
            override fun renderExecutionDiscipline(executionGuideMarkdown: String): String = ""
            override fun renderPersona(soul: AgentSoulState): String = "<agent-soul>${soul.soulMarkdown}</agent-soul>"
        }
        val v2Sections = customRenderer.render(
            executionGuideMarkdown = DEFAULT_AGENT_SOUL_MARKDOWN,
            soul = soul,
        )
        assertEquals("", v2Sections.executionDisciplinePrompt)
        assertEquals("<agent-soul>短句直说。</agent-soul>", v2Sections.personaPrompt)
        assertFalse(v2Sections.personaPrompt.contains("Execution Guide / agents.md"))
    }

    @Test
    fun agentSoulFactoryDefaultCheckIsPureReadOnlyAndDetectsSingleCharEdits() {
        var mutations = 0
        val store = AgentSoulStore(
            storageFile = null,
            onLocalMutation = { mutations += 1 },
        )
        assertTrue(AgentSoulStore.isFactoryDefaultPersona(store.state.value))

        val renderedV2 = SoulPromptV2Catalog.renderDefaultPersonaSoul(displayName = "Amber")
        assertTrue(
            AgentSoulStore.isFactoryDefaultPersona(
                AgentSoulState(soulMarkdown = " \r\n" + renderedV2.replace("\n", "\r\n") + " ")
            )
        )
        assertTrue(
            AgentSoulStore.isFactoryDefaultPersona(
                AgentSoulState(soulMarkdown = DEFAULT_AGENT_SOUL_MARKDOWN)
            )
        )
        assertFalse(
            AgentSoulStore.isFactoryDefaultPersona(
                AgentSoulState(soulMarkdown = renderedV2.trim() + "。")
            )
        )
        assertFalse(
            AgentSoulStore.isFactoryDefaultPersona(
                AgentSoulState(displayName = "小琥珀")
            )
        )

        val largeLegacyImport = "x".repeat(64_000)
        val largeState = AgentSoulState(soulMarkdown = largeLegacyImport, isDefault = false)
        assertFalse(AgentSoulStore.isFactoryDefaultPersona(largeState))
        assertEquals(64_000, largeState.soulMarkdown.length)
        assertEquals(0, mutations)
        assertEquals(0L, store.localRevision)
        assertFalse(store.pendingPush)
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
        assertTrue(prompt.contains("spec.html"))
        assertTrue(prompt.contains("full_html"))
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
    fun generativeUiPromptIncludesTaskUiProtocolWhenV2DisabledAndOmitsDualInjectionWhenV2Enabled() {
        val v2EnabledPrompt = buildGenerativeUiPrompt(GenerativeUiSetting(enableSemanticGeneration = true))
        assertFalse(v2EnabledPrompt.contains("```task-ui"))

        val legacyPrompt = buildGenerativeUiPrompt(GenerativeUiSetting(enableSemanticGeneration = false))
        assertTrue(legacyPrompt.contains("```task-ui"))
        assertTrue(legacyPrompt.contains("\"kind\":\"decision|form|explore|study\""))
        assertTrue(legacyPrompt.contains("flashcard_deck"))
        assertTrue(legacyPrompt.contains("quiz_item"))
        assertTrue(legacyPrompt.contains("score_summary"))
        assertTrue(legacyPrompt.contains("value_field_id"))
        assertTrue(legacyPrompt.contains("Do NOT use `full_html` PPT covers or MiniApp for flashcards or quizzes."))
    }
}
