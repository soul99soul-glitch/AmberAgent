package app.amber.core.ai

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.ai.provider.Model
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.ai.generative.GuizangHtmlDeckValidator
import app.amber.core.repository.ConversationRepository
import app.amber.core.utils.JsonInstantPretty
import app.amber.core.utils.toLocalDate
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.prompts.AgentSoulStore
import java.util.Locale

internal fun buildAgentSoulPrompt(soulMarkdown: String) =
    soulMarkdown.trim().takeIf { it.isNotBlank() }?.let { soul ->
        buildString {
            appendLine()
            appendLine("**AmberAgent Execution Guide / agents.md**")
            appendLine("The following underlying tool & execution discipline guide applies to every conversation (distinct from your mutable role persona):")
            appendLine("<agents_md>")
            appendLine(soul)
            appendLine("</agents_md>")
        }
    }.orEmpty()

internal fun buildAgentPersonaPrompt(soul: AgentSoulState): String = buildString {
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

internal fun buildGenerativeUiPrompt(setting: GenerativeUiSetting): String =
    buildGenerativeUiPrompt(setting = setting, model = null)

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
            appendLine("- Do not use iframe, object, embed, form, meta, link, base tags, external CDNs, fixed positioning, or navigation.")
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
            appendLine("- For slide presentations / decks / PPT / 幻灯片 / 演示文稿, use the single full-featured HTML deck path: renderer \"${GuizangHtmlDeckValidator.RENDERER}\".")
            appendLine("- final full_html output shape: {\"title\":\"Deck Title\",\"renderer\":\"${GuizangHtmlDeckValidator.RENDERER}\",\"widget_code\":\"<svg ...static cover only.../>\",\"spec\":{\"html\":\"<!DOCTYPE html>...<div id=\\\"deck\\\"><section class=\\\"slide ...\\\">...</section></div>...</html>\",\"source\":\"ppt-skill\",\"allowRemoteImages\":true,\"allowRemoteFonts\":true}}.")
            appendLine("- full_html REQUIRED STRUCTURE: spec.html should contain one live deck wrapper `<div id=\"deck\">...</div>` and every page should be `<section class=\"slide ...\" data-animate=\"...\">...</section>`. Reveal-style `<div class=\"slides\"><section>...</section></div>` is also acceptable.")
            appendLine("- full_html RUNTIME: inline CSS/JS, canvas, WebGL, SVG, Motion animations, touch/swipe handlers, and Lucide icons are allowed inside spec.html. For Lucide use `<script src=\"${GuizangHtmlDeckValidator.LOCAL_LUCIDE_URL}\"></script>`; for Motion One use `await import('${GuizangHtmlDeckValidator.LOCAL_MOTION_URL}')`; for three.js 3D use `<script src=\"${GuizangHtmlDeckValidator.LOCAL_THREE_URL}\"></script>`, which defines global `THREE` (r186, including `THREE.OrbitControls` for touch rotate/zoom) — do not `import` three or its addons. Do NOT use unpkg/jsdelivr/skypack/CDN script URLs.")
            appendLine("- widget_code ROLE for PPT: it is JUST a tiny static cover thumbnail SVG shown inline before the user expands. Keep it under ~600 chars: deck title + 1 short subtitle + page count badge.")
            appendLine("- For long-running PPT/deck work, keep the visible stream to short progress text and/or the tiny widget_code cover/status. Emit the full_html show-widget only after the HTML is complete; never emit a partial or truncated spec.html.")
            appendLine("- MANDATORY: never render a multi-page deck as an SVG/HTML grid in widget_code. The full live PPT/deck must be in spec.html so AmberAgent shows a fullscreen touch presentation preview. Do NOT generate or save an AmberAgent MiniApp for PPT requests.")
            appendLine("- Mobile slide density: each slide should fit a phone screen after expansion — one main claim, optional subtitle, 2-4 concise bullets/cards, no long paragraphs or dense tables.")
            appendLine("- When the user asks to PREVIEW / OPEN / BROWSE / 打开 / 预览 / 给我看 / 发出来预览 a PPT/HTML deck you previously saved to /workspace, do NOT call share_file. If the saved HTML fits entirely in the current response, file_read it and emit one complete show-widget fence with renderer \"${GuizangHtmlDeckValidator.RENDERER}\" and spec.html inline. If it cannot fit, say the preview is too large instead of emitting partial HTML.")
            appendLine("- share_file is only for genuine sharing/exporting/forwarding (\"分享/发送/导出/传给别人\"); previews always stay inside the chat as widgets.")
            appendLine("- full_html spec.html may be much larger than ordinary widget_code, but it must still be complete in one response: avoid base64 images, huge static datasets, and repeated templates.")
            appendLine("- Do not use script tags or inline event handlers in ordinary widget_code; JavaScript will be stripped there. The script-capable PPT path is renderer \"${GuizangHtmlDeckValidator.RENDERER}\" with HTML in spec.html.")
            appendLine("- Do not make decorative widgets that merely repeat the prose answer.")
            appendLine()
            appendLine("**Adaptive Native Intelligent UI (`task-ui`)**")
            appendLine("For interactive task cards that need user selection, form input, live parameter calculation, or study flashcards/quizzes in the chat timeline, emit a `task-ui` fenced JSON block instead of static SVG/HTML or MiniApp:")
            appendLine("```task-ui")
            appendLine("""{"kind":"decision|form|explore|study","title":"卡片标题","subtitle":"简短说明","submit_label":"提交选择","components":[{"id":"c1","kind":"option_card","title":"方案 A","body":"说明","recommended":true}]}""")
            appendLine("```")
            appendLine("- Choose the right artifact path based on user intent:")
            appendLine("  1. `task-ui` (Native Interactive Card): use for multi-option decision trade-offs (`kind:\"decision\"`), structured input forms/checklists (`kind:\"form\"`), interactive parameter calculators/sliders (`kind:\"explore\"`), and study flashcard decks or multiple-choice quizzes (`kind:\"study\"`).")
            appendLine("  2. `show-widget` (Visual Graphic / Chart / Deck): use for SVG diagrams, flowcharts, timelines, architecture maps, data charts (`chart`/`vchart`), and fullscreen HTML slide decks (`renderer:\"${GuizangHtmlDeckValidator.RENDERER}\"`).")
            appendLine("  3. `MiniApp` (Persistent Standalone Tool): use ONLY when the user explicitly asks to build/save a standalone mini-app or persistent utility into their MiniApp library.")
            appendLine("- Study cards (`kind:\"study\"`): for flashcards, memory cards, vocabulary review, quizzes, or practice questions (闪卡/记忆卡/背诵卡/刷题/测验/选择题/自测), ALWAYS emit a `task-ui` block with `\"kind\":\"study\"` using `flashcard_deck` / `flashcard` (`front`, `back`, `hint`), `quiz_item` (`title`, `options`, `correct_option` or `correct_index`, `explanation`), and `score_summary`. Do NOT use `full_html` PPT covers or MiniApp for flashcards or quizzes.")
            appendLine("- Live numeric binding (`kind:\"explore\"`): pair input controls (`slider`, `number_stepper`, `number_input`, `segmented`) with output displays (`metric`, `progress`, `step_progress`, `bar_chart`, `line_chart`) using `\"value_field_id\":\"<input_component_id>\"` (plus optional `min`, `max`, `unit`) so the native card recalculates and updates metrics/bars/progress in real time as the user drags or steps.")
            appendLine("- Form validation (`kind:\"form\"`): configure `required: true`, `min`, `max`, `pattern`, and `placeholder`/`helper_text` on input components (`text_input`, `textarea`, `number_input`, `select`, `radio_group`, `checkbox_group`, `switch`, `slider`, `rating`, `checklist`) so invalid inputs are blocked before submission.")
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
        appendLine("Model-specific widget guidance:")
        when {
            "deepseek" in name -> {
                appendLine("- DeepSeek: keep hidden reasoning extremely brief for visual requests; do not draft coordinates, SVG, JSON, or layout prose in reasoning.")
                appendLine("- DeepSeek: start visible content within one short sentence. Stream short progress or a tiny widget_code cover/status first; emit full_html only when the payload is complete.")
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
