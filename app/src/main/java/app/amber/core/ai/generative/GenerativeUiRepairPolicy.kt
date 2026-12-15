package app.amber.core.ai.generative

import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Widget acceptance, visible-output repair prompts and local artifact templates. */
internal object GenerativeUiRepairPolicy {
    fun List<UIMessage>.visibleWidgetIssue(
        requirement: GenerativeUiWidgetRequirement,
        copy: GenerativeWidgetCopy,
    ): String? {
        if (!requirement.required) return null
        val content = lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
            ?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString("\n") { it.text }
            .orEmpty()
        return GenerativeWidgetParser.widgetQualityIssue(content, requirement, copy = copy)
    }

    fun List<UIMessage>.hasMeaningfulVisibleAssistantText(): Boolean =
        lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.any { GenerativeWidgetParser.textOutsideWidgetFences(it.text).isNotBlank() } == true

    /** Keep the actual answer and tool history when the requested document could not be produced. */
    fun List<UIMessage>.withDocumentProseOrNotice(model: Model, notice: String): List<UIMessage> {
        val last = lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
            ?: return this + UIMessage.assistant(notice).copy(modelId = model.id)
        val parts = last.parts.mapNotNull { part ->
            if (part !is UIMessagePart.Text) return@mapNotNull part
            val prose = GenerativeWidgetParser.textOutsideWidgetFences(part.text)
            when {
                prose == part.text -> part
                prose.isBlank() -> null
                else -> part.copy(text = prose.trimEnd())
            }
        }
        val visible = if (parts.filterIsInstance<UIMessagePart.Text>().any { it.text.isNotBlank() }) {
            parts
        } else {
            parts + UIMessagePart.Text(notice)
        }
        return dropLast(1) + last.copy(parts = visible)
    }

    fun List<UIMessage>.withGenerativeUiVisibleFallbackPrompt(
        requirement: GenerativeUiWidgetRequirement,
        previousIssue: String?,
    ): List<UIMessage> {
        val instruction = UIMessage.system(prompt = buildGenerativeUiRetryPrompt(requirement, previousIssue))
        val first = firstOrNull()
        return if (first?.role == MessageRole.SYSTEM) {
            listOf(first, instruction) + drop(1)
        } else {
            listOf(instruction) + this
        }
    }

    private fun buildGenerativeUiRetryPrompt(
        requirement: GenerativeUiWidgetRequirement,
        previousIssue: String?,
    ): String {
        val issue = previousIssue?.takeIf { it.isNotBlank() } ?: "missing required show-widget"
        if (requirement.expectTaskUi) {
            return """
                **Visible Task UI Repair**
                The previous output did not produce a valid interactive task card: $issue
                Reply in visible content immediately with one valid fenced `task-ui` JSON block (`kind`: `"decision"`, `"form"`, `"explore"`, or `"study"`).
                Use this exact form:
                ```task-ui
                {"kind":"study","title":"互动练习","subtitle":"翻转闪卡或完成小测验","components":[{"id":"fc_1","kind":"flashcard","front":"核心概念","back":"简明解释","hint":"提示"},{"id":"q_1","kind":"quiz_item","title":"测验题目","options":[{"id":"a","label":"选项 A","value":"A"},{"id":"b","label":"选项 B","value":"B"}],"correct_option":"A","explanation":"解析说明"},{"id":"score_1","kind":"score_summary"}]}
                ```
                Replace the content with the actual requested flashcards, quiz, decision options, form inputs, or parameter explorer.
                Do not put `task-ui` JSON inside hidden reasoning, and do not use `full_html` PPT covers or MiniApp for flashcards/quizzes.
            """.trimIndent()
        }
        if (requirement.expectFullHtmlDeck && requirement.expectSlides) {
            return """
                **Visible Full HTML Deck Repair**
                The previous output did not produce a valid full_html deck: $issue
                Reply in visible content immediately with exactly one fenced `show-widget` JSON block, but do not begin the block until the full JSON can be completed in this response. Do not output a MiniApp, standalone webpage, generic HTML app, Markdown-only answer, or hidden-only reasoning.
                `renderer` must be `${GuizangHtmlDeckValidator.RENDERER}`; `widget_code` is only a static SVG cover; `spec.html` is the full live deck HTML.
                `spec.html` must contain `<div id="deck">` and one or more `<section class="slide ...">` pages.
                Scripts may only use ${GuizangHtmlDeckValidator.LOCAL_MOTION_URL}, ${GuizangHtmlDeckValidator.LOCAL_LUCIDE_URL}, and ${GuizangHtmlDeckValidator.LOCAL_THREE_URL}. Do not use CDN script URLs.
                Preserve the requested content and style; keep the JSON valid, complete, and compact enough to fit. Never emit partial spec.html.
            """.trimIndent()
        }
        if (requirement.expectSlides) {
            return """
                **Visible Slide Deck Repair**
                The previous output did not produce a valid deck card: $issue
                Reply in visible content immediately with exactly one fenced `show-widget` JSON block. Use renderer `${GuizangHtmlDeckValidator.RENDERER}` and put a complete mobile-readable HTML deck in `spec.html` with `<div id="deck">` and `<section class="slide ...">` pages.
                Do not output a MiniApp, standalone webpage, Markdown-only answer, hidden-only reasoning, or partial spec.html.
            """.trimIndent()
        }
        if (requirement.expectFullHtmlDeck) {
            return """
                上一次回复未生成所需的完整文档（$issue）。请根据已有材料补全。
                使用 html-page 围栏，正文为用 <main> 或 <article> 排版、可竖向滚动的手机阅读页。
                在可见回复中直接写入完整 HTML，设置有意义的 title 和首个标题，并闭合围栏。
                只使用内嵌素材或 Amber 自带的离线资源。如果材料不足，请在正文中如实说明。
            """.trimIndent()
        }
        return """
            **Visible Generative UI Retry**
            The previous stream did not produce a visible widget: $issue
            Reply in visible content immediately.
            First output one valid fenced widget block with widget_code, then at most one short sentence.
            Use this exact form:
            ```show-widget
            {"title":"可视化草图","widget_code":"<svg width=\"100%\" viewBox=\"0 0 680 260\" xmlns=\"http://www.w3.org/2000/svg\"><rect x=\"24\" y=\"24\" width=\"632\" height=\"212\" rx=\"18\" fill=\"#ffffff\" stroke=\"#e5e7eb\"/><text x=\"48\" y=\"64\" font-size=\"20\" font-weight=\"700\" fill=\"#111827\">可视化结果</text><rect x=\"48\" y=\"96\" width=\"160\" height=\"74\" rx=\"14\" fill=\"#eff6ff\" stroke=\"#bfdbfe\"/><text x=\"72\" y=\"140\" font-size=\"15\" fill=\"#1e3a8a\">起点</text><path d=\"M220 133 H300\" stroke=\"#94a3b8\" stroke-width=\"3\" marker-end=\"url(#arrow)\"/><rect x=\"312\" y=\"96\" width=\"160\" height=\"74\" rx=\"14\" fill=\"#f0fdf4\" stroke=\"#bbf7d0\"/><text x=\"336\" y=\"140\" font-size=\"15\" fill=\"#166534\">过程</text><path d=\"M484 133 H552\" stroke=\"#94a3b8\" stroke-width=\"3\" marker-end=\"url(#arrow)\"/><circle cx=\"600\" cy=\"133\" r=\"36\" fill=\"#fff7ed\" stroke=\"#fed7aa\"/><text x=\"582\" y=\"140\" font-size=\"15\" fill=\"#9a3412\">结果</text><defs><marker id=\"arrow\" markerWidth=\"8\" markerHeight=\"8\" refX=\"7\" refY=\"4\" orient=\"auto\"><path d=\"M0,0 L8,4 L0,8 Z\" fill=\"#94a3b8\"/></marker></defs></svg>"}
            ```
            Replace the labels with the actual answer content.
            Keep the SVG small, declarative, and self-contained (SMIL/CSS animation only when the request asked for motion).
            Do not use renderer/spec in this retry because the timeline needs widget_code for streaming partial render.
            Do not put widget JSON, SVG, HTML, or renderer/spec inside hidden reasoning.
            Do not output Markdown-only prose for this retry.
        """.trimIndent()
    }

    fun List<UIMessage>.withLocalGenerativeUiFallbackWidget(
        baseMessages: List<UIMessage>,
        model: Model,
        requirement: GenerativeUiWidgetRequirement = GenerativeUiWidgetRequirement.None,
    ): List<UIMessage> {
        val labels = fallbackWidgetLabels(baseMessages)
        val fallbackText = when {
            requirement.expectTaskUi -> buildLocalTaskUiFallbackWidget(labels)
            else -> buildLocalGenerativeUiFallbackWidget(labels)
        }
        val lastAssistantIndex = indexOfLast { it.role == MessageRole.ASSISTANT }
        if (lastAssistantIndex < 0) {
            return this + UIMessage(
                role = MessageRole.ASSISTANT,
                modelId = model.id,
                parts = listOf(UIMessagePart.Text(fallbackText)),
            )
        }
        return mapIndexed { index, message ->
            if (index == lastAssistantIndex) {
                message.copy(parts = message.parts + UIMessagePart.Text("\n\n$fallbackText"))
            } else {
                message
            }
        }
    }

    private fun List<UIMessage>.fallbackWidgetLabels(baseMessages: List<UIMessage>): List<String> {
        val assistantLines = lastOrNull { it.role == MessageRole.ASSISTANT }
            ?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString("\n") { it.text }
            ?.lineSequence()
            ?.mapNotNull(::cleanFallbackWidgetLine)
            ?.distinct()
            ?.take(4)
            ?.toList()
            .orEmpty()
        if (assistantLines.isNotEmpty()) return assistantLines

        val userHint = baseMessages.lastOrNull { it.role == MessageRole.USER }
            ?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString(" ") { GenerativeUiPlanner.stripVisualRouteTagsForDisplay(it.text) }
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            ?.take(26)
            ?.takeIf { it.isNotBlank() }
        return listOfNotNull("需求", userHint, "结构化", "结论").take(4)
    }

    private fun cleanFallbackWidgetLine(line: String): String? {
        val compact = line
            .trim()
            .removePrefix("-")
            .removePrefix("*")
            .removePrefix("•")
            .removePrefix("·")
            .replace(Regex("""^\d+[.)、]\s*"""), "")
            .replace(Regex("""[#*_`><]+"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (compact.length < 2) return null
        if (compact.startsWith("```") || compact.startsWith("{") || compact.startsWith("[")) return null
        if (
            compact.contains("widget_code") ||
            compact.contains("renderer") ||
            compact.contains("\"components\"") ||
            compact.contains("\"kind\"")
        ) {
            return null
        }
        if (GenerativeWidgetParser.containsWidgetFence(compact)) return null
        return compact.take(30)
    }

    private fun buildLocalGenerativeUiFallbackWidget(labels: List<String>): String {
        val nodes = buildJsonArray {
            labels.take(4).forEach { label ->
                add(buildJsonObject { put("label", label) })
            }
        }
        val widget = buildJsonObject {
            put("title", "可视化摘要")
            put("renderer", "diagram")
            put(
                "spec",
                buildJsonObject {
                    put("type", "flow")
                    put("nodes", nodes)
                }
            )
        }
        return """
        ```show-widget
        $widget
        ```
        """.trimIndent()
    }

    private fun buildLocalTaskUiFallbackWidget(labels: List<String>): String {
        val safeLabels = labels.ifEmpty { listOf("核心概念", "关键要点", "重点总结") }.take(4)
        val title = safeLabels.first().take(24).ifBlank { "互动卡片" }
        val components = buildJsonArray {
            safeLabels.forEachIndexed { index, label ->
                add(
                    buildJsonObject {
                        put("id", "opt_${index + 1}")
                        put("kind", "option_card")
                        put("title", label)
                        put("body", "点击选择该项并继续互动")
                        if (index == 0) {
                            put("recommended", true)
                        }
                    }
                )
            }
        }
        val doc = buildJsonObject {
            put("kind", "decision")
            put("title", title)
            put("subtitle", "请选择一项继续深入探讨")
            put("submit_label", "确认选择")
            put("components", components)
        }
        return """
        ```task-ui
        $doc
        ```
        """.trimIndent()
    }
}
