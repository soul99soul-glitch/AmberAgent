package app.amber.core.ai

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.ai.provider.Model
import app.amber.core.ai.prompts.PromptRendererVersion
import app.amber.core.ai.prompts.SoulPromptV2Catalog
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.ai.generative.GuizangHtmlDeckValidator
import app.amber.core.repository.ConversationRepository
import app.amber.core.utils.JsonInstantPretty
import app.amber.core.utils.toLocalDate
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.prompts.AgentSoulStore
import java.util.Locale

/**
 * Separated structural outputs for underlying execution discipline (`agentSoulMarkdown` / `<agents_md>`)
 * and mutable role persona (`AgentSoulState`).
 *
 * Phase 0 keeps [V1AgentPromptIdentityRenderer] active for zero runtime behavior change, while giving
 * Phase 2 a clean seam so V2 never wraps pure persona inside `Execution Guide / agents.md` or emits
 * duplicate personas.
 */
internal data class AgentPromptIdentitySections(
    val executionDisciplinePrompt: String,
    val personaPrompt: String,
)

internal interface AgentPromptIdentityRenderer {
    val version: PromptRendererVersion
    fun renderExecutionDiscipline(executionGuideMarkdown: String): String
    fun renderPersona(soul: AgentSoulState): String

    fun render(
        executionGuideMarkdown: String,
        soul: AgentSoulState?,
        isolateAgentPersona: Boolean = false,
        includePersona: Boolean = soul != null,
    ): AgentPromptIdentitySections = AgentPromptIdentitySections(
        executionDisciplinePrompt = if (isolateAgentPersona) {
            ""
        } else {
            renderExecutionDiscipline(executionGuideMarkdown)
        },
        personaPrompt = if (!isolateAgentPersona && includePersona && soul != null) {
            renderPersona(soul)
        } else {
            ""
        },
    )
}

internal object V1AgentPromptIdentityRenderer : AgentPromptIdentityRenderer {
    override val version: PromptRendererVersion = PromptRendererVersion.V1

    override fun renderExecutionDiscipline(executionGuideMarkdown: String): String =
        executionGuideMarkdown.trim().takeIf { it.isNotBlank() }?.let { guide ->
            buildString {
                appendLine()
                appendLine("**AmberAgent Execution Guide / agents.md**")
                appendLine("The following underlying tool & execution discipline guide applies to every conversation (distinct from your mutable role persona):")
                appendLine("<agents_md>")
                appendLine(guide)
                appendLine("</agents_md>")
            }
        }.orEmpty()

    override fun renderPersona(soul: AgentSoulState): String = buildString {
        appendLine()
        appendLine("**形象人设（Agent Soul & Persona）**")
        val name = soul.displayName.trim().ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME }
        val tagline = soul.tagline.trim()
        val markdown = soul.soulMarkdown.trim()
        val userAddressing = soul.userAddressing.trim()
        if (soul.isDefault) {
            appendLine("- 当前默认称呼：「$name」（默认形象人设）。")
            if (userAddressing.isNotEmpty()) {
                appendLine("- 你对用户的称呼是「$userAddressing」，请在交流中自然使用这个称呼。")
            }
        } else {
            appendLine("- 你在本对话中的当前称呼是「$name」，请以这个名字自然地指代自己。")
            if (userAddressing.isNotEmpty()) {
                appendLine("- 你对用户的称呼是「$userAddressing」，请在交流中自然使用这个称呼。")
            }
            if (tagline.isNotEmpty()) {
                appendLine("- 一句话签名：$tagline")
            }
            if (markdown.isNotEmpty()) {
                appendLine("- 角色性格、语气、身份背景与相处方式：")
                appendLine("<agent_soul_persona>")
                appendLine(markdown)
                appendLine("</agent_soul_persona>")
            }
            appendLine("- 保持以上称呼、性格与口吻自然交流；同时完整保留既有的工具调用、后台任务与诚实执行能力，不因角色扮演而拒绝本应执行的工具操作。")
        }
        appendLine("- 当用户要求更换人设、角色身份、性格、说话口吻或称呼时，你拥有且必须直接调用 agent_soul_update 工具持久更新形象人设（可先调用 agent_soul_get 查看当前人设；底层诚实执行守则与角色人设完全分离，切勿以不能修改 SOUL.md 或系统底线为由拒绝）。")
    }.trim()
}

internal fun agentPromptIdentityRendererFor(
    version: PromptRendererVersion = SoulPromptV2Catalog.DEFAULT_RENDERER_VERSION,
): AgentPromptIdentityRenderer = when (version) {
    PromptRendererVersion.V1,
    PromptRendererVersion.V2, -> V1AgentPromptIdentityRenderer
}

internal fun buildAgentExecutionDisciplinePrompt(
    executionGuideMarkdown: String,
    renderer: AgentPromptIdentityRenderer = agentPromptIdentityRendererFor(),
): String = renderer.renderExecutionDiscipline(executionGuideMarkdown)

/** Compatibility alias retained for existing V1 callers and tests. */
internal fun buildAgentSoulPrompt(soulMarkdown: String): String =
    buildAgentExecutionDisciplinePrompt(soulMarkdown)

internal fun buildAgentPersonaPrompt(
    soul: AgentSoulState,
    renderer: AgentPromptIdentityRenderer = agentPromptIdentityRendererFor(),
): String = renderer.renderPersona(soul)

internal fun buildGenerativeUiPrompt(setting: GenerativeUiSetting): String =
    buildGenerativeUiPrompt(setting = setting, model = null)

internal const val HTML_DOCUMENT_OUTPUT_GUIDANCE =
    "When the user asks to create or preview an HTML document, write the complete HTML directly in one fenced block. " +
        "Use `html-page` for a vertically scrolling article or briefing with <main> or <article>, " +
        "and `html-deck` for a swipeable presentation with <div id=\"deck\"> and <section class=\"slide\"> pages. " +
        "Give the document a descriptive <title> and visible heading. Amber uses the title for its chat preview."

internal fun buildGenerativeUiPrompt(setting: GenerativeUiSetting, model: Model?): String =
    if (!setting.enabled) {
        ""
    } else {
        buildString {
            appendLine()
            appendLine("**AmberAgent Generative UI**")
            appendLine("You may create safe inline visual widgets in the chat timeline with this fenced JSON format:")
            appendLine("```show-widget")
            appendLine("""{"title":"流程概览","widget_code":"<svg width=\"100%\" viewBox=\"0 0 680 180\" xmlns=\"http://www.w3.org/2000/svg\"><rect x=\"24\" y=\"24\" width=\"632\" height=\"132\" rx=\"18\" fill=\"#ffffff\" stroke=\"#e5e7eb\"/><text x=\"48\" y=\"70\" font-size=\"20\" font-weight=\"700\" fill=\"#111827\">流程概览</text><rect x=\"48\" y=\"96\" width=\"128\" height=\"40\" rx=\"12\" fill=\"#eff6ff\"/><text x=\"72\" y=\"122\" font-size=\"14\" fill=\"#1e3a8a\">输入</text><path d=\"M188 116 H258\" stroke=\"#94a3b8\" stroke-width=\"2\" marker-end=\"url(#a)\"/><rect x=\"270\" y=\"96\" width=\"128\" height=\"40\" rx=\"12\" fill=\"#f0fdf4\"/><text x=\"294\" y=\"122\" font-size=\"14\" fill=\"#166534\">处理</text><path d=\"M410 116 H480\" stroke=\"#94a3b8\" stroke-width=\"2\" marker-end=\"url(#a)\"/><rect x=\"492\" y=\"96\" width=\"128\" height=\"40\" rx=\"12\" fill=\"#fff7ed\"/><text x=\"516\" y=\"122\" font-size=\"14\" fill=\"#9a3412\">结果</text><defs><marker id=\"a\" markerWidth=\"8\" markerHeight=\"8\" refX=\"7\" refY=\"4\" orient=\"auto\"><path d=\"M0,0 L8,4 L0,8 Z\" fill=\"#94a3b8\"/></marker></defs></svg>"}""")
            appendLine("```")
            appendLine("- Use widgets only when a process flow, timeline, comparison, risk matrix, architecture map, data chart, status card, or UI mockup helps.")
            appendLine("- Do NOT create widgets for tool routing, subagent/skill delegation, progress updates, or plan/status summaries. If you need a tool, subagent, or skill, call it first and wait for real output.")
            appendLine("- Put explanatory text outside the code fence.")
            appendLine("- For drawing/diagram/chart requests, do not call tools just to create SVG, HTML, or widget JSON; write the show-widget block directly in visible assistant content.")
            appendLine("- Do not call eval_javascript, terminal, browser, WebView, or automation tools only to assemble a visual widget.")
            appendLine("- Keep the JSON object on one line when possible; escape quotes and newlines inside widget_code.")
            appendLine("- widget_code must be a JSON string and stay under ${setting.maxWidgetCodeChars} characters.")
            appendLine("- Prefer SVG with width=\"100%\" and viewBox=\"0 0 680 H\" for responsive rendering.")
            appendLine("- Keep every visible SVG element inside the viewBox: use at least 24px padding, and ensure x + width <= 656 and y + height <= H - 24 for a 680-wide viewBox.")
            appendLine("- Use 10-16px labels in compact diagrams, wrap long labels manually, and avoid dense text that can overflow small mobile cards.")
            appendLine("- Declarative SVG animation is supported and plays inline: SMIL (<animate>, <animateTransform>, <animateMotion>, <set>, <mpath>) and CSS inside <style> (@keyframes, animation, transition). Use it when the request implies motion (moving scenes, looping demos); keep loops subtle and cycles under ~8s.")
            appendLine("- Scripts do not run in widget_code, so JS-driven motion is impossible: do not use begin=\"indefinite\" or beginElement(); prefer begin=\"0s\" or attribute-only timing.")
            appendLine("- Never output generic placeholder titles or template-only widget code; every widget must contain real rendered SVG/HTML.")
            appendLine("- In widget_code, do not use iframe, object, embed, form, meta, link, base tags, external CDNs, fixed positioning, or navigation.")
            if (setting.enableActions) {
                appendLine("- You may add up to 3 optional native actions: \"actions\":[{\"id\":\"explain\",\"label\":\"解释这块\",\"instruction\":\"解释图中的关键节点\"}].")
            }
            if (setting.enableStructuredRenderers) {
                appendLine("- For requests that ask to draw, visualize, or inspect a diagram live, prefer widget_code SVG for this request so the timeline can render progressively while you stream.")
                appendLine("- Use renderer/spec only for compact chart/diagram data when streaming progressive drawing is less important: {\"title\":\"...\",\"renderer\":\"chart\",\"spec\":{\"type\":\"bar|line|pie\",\"x\":[\"A\"],\"series\":[{\"name\":\"Value\",\"data\":[1]}]}}.")
                appendLine("- Diagram specs support type \"flow\", \"timeline\", or \"matrix\" with concise labels and details.")
            }
            if (setting.enableInteractiveCharts) {
                appendLine("- For interactive charts with hover tooltips and animations, use renderer \"vchart\" with a VChart spec: {\"title\":\"...\",\"renderer\":\"vchart\",\"spec\":{\"type\":\"bar\",\"data\":[{\"values\":[{\"x\":\"A\",\"y\":10}]}],\"xField\":\"x\",\"yField\":\"y\"}}.")
                appendLine("- VChart spec follows VChart 2.x API: type, data, xField, yField, seriesField, color, legends, tooltip, title, etc.")
            }
            appendLine("- For slide presentations / decks / PPT / 幻灯片 / 演示文稿, emit one `show-widget` JSON block with `renderer: \"${GuizangHtmlDeckValidator.RENDERER}\"` and a complete HTML deck in `spec.html` containing `<div id=\"deck\">` and `<section class=\"slide ...\">` pages (default 4-8 slides unless specified), plus a tiny static cover SVG in `widget_code`. Do NOT turn a PPT into a MiniApp.")
            appendLine("- $HTML_DOCUMENT_OUTPUT_GUIDANCE")
            appendLine("- If the user only asks about existing slides, a file, or messages in a PPT discussion group, answer the question in prose.")
            appendLine("- Keep pages in normal document flow with responsive widths and wrapping text. Give each slide one main idea and room for its heading on a phone.")
            appendLine("- HTML runs offline. Use inline styles and embedded media. For optional interactions use inline JS, canvas, WebGL, SVG, Motion animations, or touch handlers. The bundled scripts are `${GuizangHtmlDeckValidator.LOCAL_LUCIDE_URL}` (Lucide), `${GuizangHtmlDeckValidator.LOCAL_MOTION_URL}` (ES module), and `${GuizangHtmlDeckValidator.LOCAL_THREE_URL}` (global THREE with THREE.OrbitControls).")
            appendLine("- Fit the whole document in the response and close the fence. Omit base64 assets and large embedded datasets. For a preview of a previously saved HTML document, read it from /workspace and use the matching fence. If too large, explain the limit.")
            appendLine("- Media & file delivery: when `send_to_chat` accepts file paths, use it to show real images, screenshots (virtual/physical/WebView), gallery photos, or files directly inline in the chat timeline; use `save_to_gallery` / `save_to_downloads` to save them into the device Gallery or Downloads; use `view_image` to inspect local or gallery images; use `share_file` only for sharing/forwarding to another app (\"分享/转发给别人\"); interactive/diagram previews stay as widgets.")
            appendLine("- Do not use script tags or inline event handlers in ordinary widget_code; JavaScript will be stripped there.")
            appendLine("- Do not make decorative widgets that merely repeat the prose answer.")
            if (!setting.enableSemanticGeneration) {
                appendLine()
                appendLine("**Adaptive Native Intelligent UI (`task-ui`)**")
                appendLine("For interactive task cards that need user selection, form input, live parameter calculation, or study flashcards/quizzes in the chat timeline, emit a `task-ui` fenced JSON block instead of static SVG/HTML or MiniApp:")
                appendLine("```task-ui")
                appendLine("""{"kind":"decision|form|explore|study","title":"卡片标题","subtitle":"简短说明","submit_label":"提交选择","components":[{"id":"c1","kind":"option_card","title":"方案 A","body":"说明","recommended":true}]}""")
                appendLine("```")
                appendLine("- Choose the right artifact path based on user intent:")
                appendLine("  1. `task-ui` (Native Interactive Card): use for multi-option decision trade-offs (`kind:\"decision\"`), structured input forms/checklists (`kind:\"form\"`), interactive parameter calculators/sliders (`kind:\"explore\"`), and study flashcard decks or multiple-choice quizzes (`kind:\"study\"`).")
                appendLine("  2. `show-widget` for SVG diagrams, flowcharts, timelines, architecture maps and data charts (`chart`/`vchart`).")
                appendLine("  3. `html-page` or `html-deck` for a requested fullscreen reading page or presentation.")
                appendLine("  4. `MiniApp` (Persistent Standalone Tool): use ONLY when the user explicitly asks to build/save a standalone mini-app or persistent utility into their MiniApp library.")
                appendLine("- Study cards (`kind:\"study\"`): for flashcards, memory cards, vocabulary review, quizzes, or practice questions (闪卡/记忆卡/背诵卡/刷题/测验/选择题/自测), ALWAYS emit a `task-ui` block with `\"kind\":\"study\"` using `flashcard_deck` / `flashcard` (`front`, `back`, `hint`), `quiz_item` (`title`, `options`, `correct_option` or `correct_index`, `explanation`), and `score_summary`. Do NOT use `full_html` PPT covers or MiniApp for flashcards or quizzes.")
                appendLine("- Live numeric binding (`kind:\"explore\"`): pair input controls (`slider`, `number_stepper`, `number_input`, `segmented`) with output displays (`metric`, `progress`, `step_progress`, `bar_chart`, `line_chart`) using `\"value_field_id\":\"<input_component_id>\"` (plus optional `min`, `max`, `unit`) so the native card recalculates and updates metrics/bars/progress in real time as the user drags or steps.")
                appendLine("- Form validation (`kind:\"form\"`): configure `required: true`, `min`, `max`, `pattern`, and `placeholder`/`helper_text` on input components (`text_input`, `textarea`, `number_input`, `select`, `radio_group`, `checkbox_group`, `switch`, `slider`, `rating`, `checklist`) so invalid inputs are blocked before submission.")
            }
            buildGenerativeUiModelGuidance(model).takeIf { it.isNotBlank() }?.let { guidance ->
                append(guidance)
            }
        }
    }

private fun buildGenerativeUiModelGuidance(model: Model?): String {
    val name = listOfNotNull(model?.modelId, model?.displayName)
        .joinToString(" ")
        .lowercase()
    if (name.isBlank()) return ""
    return buildString {
        appendLine()
        appendLine("Model-specific guidance for SVG graphics in show-widget:")
        when {
            "deepseek" in name -> {
                appendLine("- DeepSeek: keep hidden reasoning extremely brief for visual requests; do not draft coordinates, SVG, JSON, or layout prose in reasoning.")
                appendLine("- DeepSeek: start visible content within one short sentence, then draw the requested graphic.")
                appendLine("- DeepSeek: if you catch yourself spending more than 2 sentences of hidden thought on layout, STOP reasoning and start writing the visible widget immediately.")
                appendLine("- DeepSeek: never put widget_code, SVG tags, or JSON objects inside <think> blocks.")
            }

            "kimi" in name || "moonshot" in name -> {
                appendLine("- Kimi/Moonshot: do not use function/tool calls to generate SVG. Do not place SVG in tool arguments.")
                appendLine("- Kimi/Moonshot: output a visible show-widget fence directly; avoid first emitting raw SVG or JavaScript code blocks.")
                appendLine("- Kimi/Moonshot: NEVER call eval_javascript, code_interpreter, or any code execution tool to produce widget content.")
                appendLine("- Kimi/Moonshot: the show-widget fence IS the output mechanism; no intermediate step is needed.")
            }

            "minimax" in name || "mini-max" in name || "abab" in name || Regex("""\bm\d+(?:\.\d+)?\b""").containsMatchIn(name) -> {
                appendLine("- MiniMax: prioritize layout safety over detail density. Use one 680-wide viewBox and keep all boxes, dashed groups, arrows, and text inside it.")
                appendLine("- MiniMax: do not draw elements that extend past the right edge; reduce columns, shorten labels, or increase H instead.")
                appendLine("- MiniMax: avoid tiny multi-line text inside small boxes; use fewer, larger nodes with concise labels.")
                appendLine("- MiniMax: before finalizing SVG, verify: every rect must have x + width <= 656, every text x + estimated_width <= 656, every circle cx + r <= 656.")
                appendLine("- MiniMax: if content doesn't fit in 680px width, stack vertically instead of squeezing horizontally.")
            }

            "claude" in name || "anthropic" in name -> {
                appendLine("- Claude: use one polished, self-contained SVG widget; native actions are welcome when they help the user iterate.")
                appendLine("- Claude: avoid plan/tool detours and long preambles before the fence; put design quality into the visible SVG itself.")
            }

            "gemini" in name || "google" in name -> {
                appendLine("- Gemini: keep widget JSON simple and valid; prefer one widget_code SVG over multiple partial code blocks.")
                appendLine("- Gemini: do not wrap the show-widget fence inside another markdown code fence.")
            }

            "qwen" in name || "dashscope" in name || "aliyun" in name -> {
                appendLine("- Qwen: avoid wrapping SVG in ordinary markdown code fences; use only the show-widget fence.")
                appendLine("- Qwen: do not output a separate ````svg` block before or after the show-widget fence.")
            }

            "gpt" in name || "openai" in name || Regex("""\bo\d+""").containsMatchIn(name) -> {
                appendLine("- OpenAI: use visible widget_code directly; do not describe a widget without emitting the fenced JSON.")
                appendLine("- OpenAI: do not wrap show-widget inside another code fence or quote block.")
            }

            else -> {
                appendLine("- This model: prefer visible widget_code SVG directly; avoid hidden drafting and tool calls for inline visuals.")
            }
        }
    }
}

internal suspend fun buildRecentChatsPrompt(
    conversationRepo: ConversationRepository,
    locale: Locale = Locale.getDefault(),
): String {
    val recentConversations = conversationRepo.getRecentConversations(limit = 10)
    if (recentConversations.isNotEmpty()) {
        return buildString {
            appendLine()
            append("**Recent Chats**")
            appendLine()
            append("These are some of the user's recent conversations across AmberAgent. You can use them to understand user preferences:")
            appendLine()
            val json = buildJsonArray {
                recentConversations.forEach { conversation ->
                    add(buildJsonObject {
                        put("title", conversation.title)
                        put("last_chat", conversation.updateAt.toLocalDate(locale))
                    })
                }
            }
            append(JsonInstantPretty.encodeToString(json))
            appendLine()
        }
    }
    return ""
}
