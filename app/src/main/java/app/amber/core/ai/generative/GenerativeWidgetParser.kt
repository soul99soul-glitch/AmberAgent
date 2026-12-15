package app.amber.core.ai.generative

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jsoup.Jsoup

sealed interface GenerativeWidgetSegment {
    data class Text(val content: String) : GenerativeWidgetSegment

    data class Widget(
        val title: String?,
        val widgetCode: String,
        val complete: Boolean,
        val renderer: String = "html",
        val actions: List<GenerativeWidgetAction> = emptyList(),
        val specJson: String? = null,
        val description: String? = null,
    ) : GenerativeWidgetSegment

    data class TaskUi(
        val document: IntelligentUiDocument,
        val complete: Boolean = true,
    ) : GenerativeWidgetSegment

    data class TaskUiStreaming(
        val preview: IntelligentUiStreamingPreview,
    ) : GenerativeWidgetSegment

    data object Loading : GenerativeWidgetSegment
}

data class GenerativeWidgetAction(
    val id: String,
    val label: String,
    val instruction: String,
    private val promptCopy: GenerativeWidgetCopy = GenerativeWidgetCopy.DEFAULT,
) {
    fun toUserPrompt(widgetTitle: String?): String = promptCopy.actionPrompt(widgetTitle, instruction)
}

object GenerativeWidgetParser {
    private val documentTags = setOf("html-page", "html-deck", "amber-html")
    private val taskTags = setOf("task-ui", "task_ui", "intelligent-ui", "intelligent_ui", "adaptive-ui")
    private val streamingWidgetEnvelopeTags = setOf("show-widget", "widget", "generative-ui")
    private val widgetTags = streamingWidgetEnvelopeTags + taskTags + documentTags
    private val renderableTagRegex = Regex(
        """<\s*(?:svg|div|section|article|table|ul|ol|p|figure|main|aside|header|footer)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val placeholderPhrases = listOf(
        "human readable title",
        "<svg or static",
        "svg or static html",
        "static html/css",
        "<svg 或",
        "placeholder",
        "replace me",
        "todo",
    )
    private val json = Json { ignoreUnknownKeys = true }
    private fun GenUiFenceClassifier.OpeningFence.normalizedTag(): String =
        info.takeWhile { !it.isWhitespace() }.lowercase()

    private fun closingFenceAfter(content: String, opening: GenUiFenceClassifier.FenceMatch): IntRange? =
        GenUiFenceClassifier.findClosingFenceAfter(
            text = content,
            startIndex = opening.nextLineStart,
            marker = opening.opening.marker,
            minLength = opening.opening.runLength,
        )

    /**
     * Zero-allocation regex-free pre-filter: returns false immediately for ordinary markdown/plain
     * text that has no triple-backtick/tilde fence and does not begin with `{` or `<`.
     */
    internal fun mightContainWidgetOrStandalonePayload(content: String): Boolean {
        if (content.contains("```") || content.contains("~~~")) return true
        for (i in content.indices) {
            val ch = content[i]
            if (!ch.isWhitespace()) {
                return ch == '{' || ch == '<'
            }
        }
        return false
    }

    /**
     * Returns the raw body slice after the first top-level `show-widget` / `widget` / `generative-ui`
     * opening fence in [prefix], aligned with iOS `IOSGenerativeWidgetParser.streamingWidgetBody(in:)`.
     */
    fun streamingWidgetBody(prefix: String): String? {
        val marker = streamingWidgetOpening(prefix) ?: return null
        val end = closingFenceAfter(prefix, marker)?.first ?: prefix.length
        return prefix.substring(marker.nextLineStart, end)
    }

    fun hasClosedStreamingWidget(text: String): Boolean {
        val marker = streamingWidgetOpening(text) ?: return false
        return closingFenceAfter(text, marker) != null
    }

    private fun streamingWidgetOpening(prefix: String): GenUiFenceClassifier.FenceMatch? {
        if ("widget" !in prefix && "generative-ui" !in prefix) return null
        return GenUiFenceClassifier.findTopLevelOpeningFence(
            text = prefix,
            startIndex = 0,
            streaming = true,
        ) { opening ->
            opening.genUiTag in setOf(
                GenUiSegmentedFenceTag.SHOW_WIDGET,
                GenUiSegmentedFenceTag.WIDGET,
                GenUiSegmentedFenceTag.GENERATIVE_UI,
            )
        }
    }

    private fun nextWidgetFence(
        content: String,
        start: Int,
        streaming: Boolean = false,
    ): GenUiFenceClassifier.FenceMatch? {
        if (content.indexOf("```", startIndex = start) < 0 && content.indexOf("~~~", startIndex = start) < 0) {
            return null
        }
        return GenUiFenceClassifier.findTopLevelOpeningFence(
            text = content,
            startIndex = start,
            streaming = true,
        ) { opening ->
            opening.normalizedTag() in widgetTags
        }
    }

    private fun looksLikeTaskUiJsonFragment(fragment: String): Boolean {
        val sample = fragment.take(2_048)
        return Regex(""""(?:renderer|kind|task_type|taskType)"\s*:\s*"(?:task-ui|task_ui|intelligent-ui|decision|form|explore|study)"""").containsMatchIn(sample) ||
            "\"flashcards\"" in sample ||
            "\"quiz\"" in sample
    }

    fun containsWidgetFence(content: String): Boolean =
        (content.contains("```") || content.contains("~~~")) && nextWidgetFence(content, 0, streaming = true) != null

    fun textOutsideWidgetFences(content: String): String = buildString {
        var cursor = 0
        while (cursor < content.length) {
            val opening = nextWidgetFence(content, cursor, streaming = true) ?: break
            append(content, cursor, opening.lineStart)
            cursor = closingFenceAfter(content, opening)?.last?.plus(1) ?: content.length
        }
        append(content, cursor, content.length)
    }

    fun containsFullHtmlDeckPayload(
        content: String,
        copy: GenerativeWidgetCopy = GenerativeWidgetCopy.DEFAULT,
    ): Boolean {
        if (!mightContainWidgetOrStandalonePayload(content)) return false
        return if (containsWidgetFence(content)) {
            parse(content, streaming = false, copy = copy).any {
                it is GenerativeWidgetSegment.Widget && it.renderer == GuizangHtmlDeckValidator.RENDERER
            }
        } else parseStandaloneFullHtmlWidget(content, copy) != null
    }

    fun hasRenderableWidget(
        content: String,
        copy: GenerativeWidgetCopy = GenerativeWidgetCopy.DEFAULT,
    ): Boolean {
        if (!mightContainWidgetOrStandalonePayload(content)) return false
        return parse(content, streaming = false, copy = copy)
            .any { it is GenerativeWidgetSegment.Widget || it is GenerativeWidgetSegment.TaskUi }
    }

    fun widgetQualityIssue(
        content: String,
        requirement: GenerativeUiWidgetRequirement,
        copy: GenerativeWidgetCopy = GenerativeWidgetCopy.DEFAULT,
    ): String? {
        if (!requirement.required) return null
        var documentIssue: String? = null
        val parsedSegments = parseSegments(content, streaming = false, copy = copy) { documentIssue = it }
        if (requirement.expectTaskUi) {
            if (parsedSegments.any { it is GenerativeWidgetSegment.TaskUi }) return null
            val widgets = parsedSegments.filterIsInstance<GenerativeWidgetSegment.Widget>()
            return if (widgets.isNotEmpty()) {
                "expected task-ui interactive card, got show-widget renderer \"${widgets.last().renderer}\""
            } else {
                "missing required task-ui"
            }
        }
        if (!requirement.expectSlides && !requirement.expectFullHtmlDeck &&
            parsedSegments.any { it is GenerativeWidgetSegment.TaskUi }
        ) {
            return null
        }
        val widgets = parsedSegments.filterIsInstance<GenerativeWidgetSegment.Widget>()
        if (widgets.isEmpty()) {
            return documentIssue ?: if (requirement.expectFullHtmlDeck) "missing HTML document" else "missing required show-widget"
        }
        val issues = widgets.mapNotNull { widgetQualityIssue(it, requirement) }
        if (issues.size < widgets.size) return null
        return issues.lastOrNull() ?: "missing required show-widget"
    }

    fun split(
        content: String,
        isStreaming: Boolean = false,
        copy: GenerativeWidgetCopy = GenerativeWidgetCopy.DEFAULT,
    ): List<GenerativeWidgetSegment> = parse(content = content, streaming = isStreaming, copy = copy)

    fun parse(
        content: String,
        streaming: Boolean,
        copy: GenerativeWidgetCopy = GenerativeWidgetCopy.DEFAULT,
    ): List<GenerativeWidgetSegment> = parseSegments(content, streaming, copy)

    private fun parseSegments(
        content: String,
        streaming: Boolean,
        copy: GenerativeWidgetCopy,
        onDocumentIssue: (String) -> Unit = {},
    ): List<GenerativeWidgetSegment> {
        if (!mightContainWidgetOrStandalonePayload(content)) {
            return listOf(GenerativeWidgetSegment.Text(content))
        }
        val segments = mutableListOf<GenerativeWidgetSegment>()
        var cursor = 0
        var foundWidgetMarker = false

        while (cursor < content.length) {
            val marker = nextWidgetFence(content, cursor, streaming = streaming) ?: break
            foundWidgetMarker = true
            val tag = marker.opening.normalizedTag()
            val isTaskUiFence = tag in taskTags
            appendTextSegment(segments, content.substring(cursor, marker.lineStart))

            val afterMarker = marker.nextLineStart
            if (tag in documentTags) {
                val end = closingFenceAfter(content, marker)
                if (end == null) {
                    if (streaming) segments += GenerativeWidgetSegment.Loading
                    else {
                        onDocumentIssue("incomplete HTML document fence")
                        appendTextSegment(segments, copy.incompleteFullHtmlMessage)
                    }
                    return segments
                }
                val html = content.substring(afterMarker, end.first).trim()
                val validation = GuizangHtmlDeckValidator.validateHtml(html)
                if (validation.valid) {
                    segments += buildFullHtmlWidget(html, copy, fenceTag = tag)
                } else {
                    onDocumentIssue(validation.reason ?: "invalid HTML document")
                    appendTextSegment(segments, copy.incompleteFullHtmlMessage)
                }
                cursor = end.last + 1
                continue
            }
            val jsonStart = content.indexOf('{', afterMarker)
            if (jsonStart == -1 || jsonStart > afterMarker + 80) {
                if (streaming) {
                    segments += if (isTaskUiFence) {
                        GenerativeWidgetSegment.TaskUiStreaming(
                            IntelligentUiStreamingPreview(kind = null, title = null, subtitle = null),
                        )
                    } else {
                        GenerativeWidgetSegment.Loading
                    }
                    return segments
                }
                val widgetFragment = content.substring(marker.lineStart)
                if (!appendIncompleteFullHtmlMessage(segments, widgetFragment, copy)) {
                    appendTextSegment(segments, widgetFragment)
                }
                return segments
            }

            val jsonEnd = findJsonEnd(content, jsonStart)
            if (jsonEnd >= 0) {
                val jsonText = content.substring(jsonStart, jsonEnd + 1)
                if (isRetiredLocalDeck(jsonText)) {
                    cursor = skipTrailingFence(content, jsonEnd + 1, marker.opening)
                    continue
                }
                if (isTaskUiFence) {
                    val taskDoc = IntelligentUiParser.parseDocument(jsonText, copy)
                    if (taskDoc != null) {
                        segments += GenerativeWidgetSegment.TaskUi(document = taskDoc, complete = true)
                        cursor = skipTrailingFence(content, jsonEnd + 1, marker.opening)
                        continue
                    }
                }
                var rejectedDocument = false
                val widget = parseWidgetJson(jsonText, copy) { issue ->
                    rejectedDocument = true
                    onDocumentIssue(issue)
                }
                if (rejectedDocument) {
                    appendTextSegment(segments, copy.incompleteFullHtmlMessage)
                    cursor = skipTrailingFence(content, jsonEnd + 1, marker.opening)
                    continue
                }
                if (widget != null) {
                    segments += widget.copy(complete = true)
                    cursor = skipTrailingFence(content, jsonEnd + 1, marker.opening)
                } else {
                    val fallbackEnd = skipTrailingFence(content, jsonEnd + 1, marker.opening)
                    val widgetFragment = content.substring(marker.lineStart, fallbackEnd)
                    val fallbackTaskDoc = if (!looksLikeFullHtmlWidgetFragment(widgetFragment)) {
                        IntelligentUiParser.parseDocument(jsonText, copy)
                    } else {
                        null
                    }
                    if (fallbackTaskDoc != null) {
                        segments += GenerativeWidgetSegment.TaskUi(document = fallbackTaskDoc, complete = true)
                        cursor = fallbackEnd
                        continue
                    }
                    if (streaming && looksLikeFullHtmlWidgetFragment(widgetFragment)) {
                        segments += GenerativeWidgetSegment.Loading
                        return segments
                    }
                    if (!appendIncompleteFullHtmlMessage(segments, widgetFragment, copy)) {
                        appendTextSegment(segments, widgetFragment)
                    }
                    cursor = fallbackEnd
                }
                continue
            }

            if (streaming) {
                val partialJson = content.substring(jsonStart)
                if (isTaskUiFence || looksLikeTaskUiJsonFragment(partialJson)) {
                    segments += GenerativeWidgetSegment.TaskUiStreaming(
                        IntelligentUiParser.parseStreamingPreview(partialJson),
                    )
                    return segments
                }
                val partial = parsePartialWidget(partialJson, copy)
                if (partial != null) {
                    segments += partial
                } else {
                    segments += GenerativeWidgetSegment.Loading
                }
                return segments
            }

            val widgetFragment = content.substring(marker.lineStart)
            if (!appendIncompleteFullHtmlMessage(segments, widgetFragment, copy)) {
                appendTextSegment(segments, widgetFragment)
            }
            return segments
        }

        val trailing = content.substring(cursor)
        appendTextSegment(segments, trailing)
        if (foundWidgetMarker) return segments
        parseStandaloneFullHtmlWidget(content, copy)?.let { return listOf(it) }
        return listOf(GenerativeWidgetSegment.Text(content))
    }

    private fun appendIncompleteFullHtmlMessage(
        segments: MutableList<GenerativeWidgetSegment>,
        widgetFragment: String,
        copy: GenerativeWidgetCopy,
    ): Boolean {
        if (!looksLikeFullHtmlWidgetFragment(widgetFragment)) return false
        appendTextSegment(segments, copy.incompleteFullHtmlMessage)
        return true
    }

    private fun looksLikeFullHtmlWidgetFragment(widgetFragment: String): Boolean {
        val lower = widgetFragment.take(4_096).lowercase()
        val namesFullHtmlRenderer = "\"renderer\"" in lower &&
            ("\"${GuizangHtmlDeckValidator.RENDERER}\"" in lower || "\"guizang_html\"" in lower)
        val carriesDeckHtml = "\"spec\"" in lower && "\"html\"" in lower
        val carriesLegacyDeckHtml = "\"widget_code\"" in lower && looksLikeDeckHtmlFragment(lower)
        return namesFullHtmlRenderer || carriesDeckHtml || carriesLegacyDeckHtml
    }

    private fun looksLikeDeckHtmlFragment(lower: String): Boolean {
        return "<!doctype html" in lower ||
            "<html" in lower ||
            "<div id=\\\"deck\\\"" in lower ||
            "<div id='deck'" in lower ||
            "class=\\\"slides\\\"" in lower ||
            "class='slides'" in lower ||
            "class=\\\"deck\\\"" in lower ||
            "class='deck'" in lower
    }

    private fun appendTextSegment(segments: MutableList<GenerativeWidgetSegment>, content: String) {
        if (content.isNotBlank()) {
            segments += GenerativeWidgetSegment.Text(content.trim())
        }
    }

    // Older clients persisted an automatically fabricated deck after the assistant's real reply.
    // Match its provenance and exact template signature so legitimate saved slides remain readable.
    private fun isRetiredLocalDeck(jsonText: String): Boolean {
        if ("amberagent-fallback" !in jsonText) return false
        val widget = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return false
        val spec = widget.jsonObjectOrNull("spec") ?: return false
        return GuizangHtmlDeckValidator.isRenderer(widget.stringOrNull("renderer")) &&
            spec.stringOrNull("source") == "amberagent-fallback" &&
            spec.stringOrNull("html")?.contains(
                "window.__pipeAdvance=function(){return false};window.__setLowPowerMode=function(){}"
            ) == true
    }

    private fun parseWidgetJson(
        jsonText: String,
        copy: GenerativeWidgetCopy,
        onDocumentIssue: (String) -> Unit = {},
    ): GenerativeWidgetSegment.Widget? {
        val parsed = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull()
        val renderer = normalizeRenderer(parsed?.stringOrNull("renderer"))
        recoverFullHtmlWidget(parsed, jsonText, copy)?.let { return it }
        if (renderer == GuizangHtmlDeckValidator.RENDERER) {
            // A cover must never make a rejected document appear openable.
            val reason = GuizangHtmlDeckValidator.validateSpecJson(parsed?.get("spec").toString()).reason
            onDocumentIssue(reason ?: "invalid HTML document")
            return null
        }
        // If renderer field is present but unrecognized (e.g. model emits "svg" / "structure" /
        // "flowchart"), fall back to rendering widget_code as plain html instead of rejecting the
        // whole widget. The sanitizer still strips unsafe content; rejecting outright leaves the
        // user staring at raw JSON in a code block.
        val specElement = if (parsed == null) {
            null
        } else if (renderer == "slides" && parsed["spec"] == null && (parsed["slides"] != null || parsed["pages"] != null)) {
            parsed
        } else {
            parsed["spec"] ?: if (renderer == "slides") parsed["slides"] ?: parsed["pages"] else null
        }
        val renderedCode = GenerativeWidgetRenderer.render(renderer, specElement, copy)
        val rawWidgetCode = parsed?.stringOrNull("widget_code")
            ?: extractJsonStringValue(jsonText, "widget_code", allowUnclosed = false)
        val title = parsed?.stringOrNull("title")
            ?: extractJsonStringValue(jsonText, "title", allowUnclosed = false)
        val specJson = if (renderer == "slides") {
            specElement?.let { VChartSpecValidator.normalizeSlidesDeckSpecJson(it.toString()) }
        } else specElement?.toString()
        val code = when (renderer) {
            "html", null -> rawWidgetCode
            else -> renderedCode ?: rawWidgetCode
        }
        val renderableCode = code?.takeIf { isRenderableWidgetCode(it, complete = true) } ?: return null
        return GenerativeWidgetSegment.Widget(
            title = normalizeWidgetTitle(title),
            widgetCode = renderableCode,
            complete = true,
            renderer = renderer ?: "html",
            actions = parseActions(parsed, copy),
            specJson = specJson,
        )
    }

    private fun parsePartialWidget(
        jsonText: String,
        copy: GenerativeWidgetCopy,
    ): GenerativeWidgetSegment.Widget? {
        // If widget_code is present (SVG/HTML widgets), use it for streaming preview
        val code = extractJsonStringValue(jsonText, "widget_code", allowUnclosed = true)
            ?.takeIf { it.isNotBlank() }
        if (code != null) {
            if (!isRenderableWidgetCode(code, complete = false)) return null
            return GenerativeWidgetSegment.Widget(
                title = normalizeWidgetTitle(extractJsonStringValue(jsonText, "title", allowUnclosed = true)),
                widgetCode = code,
                complete = false,
            )
        }
        // For renderer-based widgets (slides, vchart) that have no widget_code during streaming,
        // generate a placeholder card so the user sees progress instead of a generic loading spinner.
        val renderer = extractJsonStringValue(jsonText, "renderer", allowUnclosed = true)
            ?.let(::normalizeRenderer)
            ?.takeIf { it in setOf("vchart", "slides", GuizangHtmlDeckValidator.RENDERER) }
        if (renderer != null) {
            val title = normalizeWidgetTitle(extractJsonStringValue(jsonText, "title", allowUnclosed = true))
            // For slides, try to extract completed slide objects from the partial JSON array
            // so the user sees a progressively updating preview during streaming.
            if (renderer == "slides") {
                val partialSlides = extractPartialSlides(jsonText)
                if (partialSlides.isNotEmpty()) {
                    val count = partialSlides.size
                    val countLabel = copy.slidesCount(count)
                    val slidePreview = buildString {
                        appendLine("<svg width=\"100%\" viewBox=\"0 0 680 ${80 + count * 30}\" xmlns=\"http://www.w3.org/2000/svg\">")
                        appendLine("<rect width=\"100%\" height=\"100%\" fill=\"#f0fdf4\" rx=\"10\" stroke=\"#bbf7d0\"/>")
                        appendLine(
                            "<text x=\"340\" y=\"36\" text-anchor=\"middle\" font-size=\"15\" fill=\"#166534\">${escapeXml(copy.slidesGenerated(countLabel))}</text>"
                        )
                        partialSlides.take(5).forEachIndexed { i, slide ->
                            val slideTitle = (slide as? kotlinx.serialization.json.JsonObject)
                                ?.get("title")
                                ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                                ?: copy.slideNumber(i + 1)
                            val escaped = escapeXml(slideTitle)
                            appendLine("<text x=\"48\" y=\"${72 + i * 24}\" font-size=\"13\" fill=\"#065f46\">${i+1}. $escaped</text>")
                        }
                        if (count > 5) {
                            appendLine(
                                "<text x=\"340\" y=\"${72 + 5 * 24 + 12}\" text-anchor=\"middle\" font-size=\"12\" fill=\"#86efac\">${escapeXml(copy.moreSlides(count - 5))}</text>"
                            )
                        }
                        appendLine("</svg>")
                    }
                    return GenerativeWidgetSegment.Widget(
                        title = title,
                        widgetCode = slidePreview,
                        complete = false,
                        renderer = renderer,
                    )
                }
            }
            val label = when (renderer) {
                "slides", GuizangHtmlDeckValidator.RENDERER -> copy.presentationLabel
                else -> copy.chartLabel
            }
            val titleText = title ?: copy.generating
            val placeholder = """<svg width="100%" viewBox="0 0 680 100" xmlns="http://www.w3.org/2000/svg"><rect width="100%" height="100%" fill="#f0f9ff" rx="10" stroke="#bae6fd"/><text x="340" y="42" text-anchor="middle" font-size="15" fill="#0369a1">${escapeXml(copy.rendererGenerating(label))}</text><text x="340" y="68" text-anchor="middle" font-size="13" fill="#7dd3fc">${escapeXml(titleText)}</text></svg>"""
            return GenerativeWidgetSegment.Widget(
                title = title,
                widgetCode = placeholder,
                complete = false,
                renderer = renderer,
            )
        }
        return null
    }

    private fun normalizeRenderer(rendererRaw: String?): String? {
        val lower = rendererRaw?.lowercase() ?: return null
        return when {
            GuizangHtmlDeckValidator.isRenderer(lower) -> GuizangHtmlDeckValidator.RENDERER
            lower in setOf("html", "chart", "diagram", "vchart", "slides") -> lower
            else -> null
        }
    }

    private fun parseStandaloneFullHtmlWidget(
        content: String,
        copy: GenerativeWidgetCopy,
    ): GenerativeWidgetSegment.Widget? {
        if (!mightContainWidgetOrStandalonePayload(content)) return null
        val body = content.trim().singleFenceBodyOrSelf()
        if (body.isBlank()) return null
        if (body.startsWith("{")) {
            val jsonEnd = findJsonEnd(body, 0)
            if (jsonEnd >= 0) {
                parseWidgetJson(body.substring(0, jsonEnd + 1), copy)?.let { widget ->
                    if (widget.renderer == GuizangHtmlDeckValidator.RENDERER) return widget
                }
            }
            return null
        }
        if (!body.startsWith('<') || !looksLikeStandaloneHtml(body)) return null
        // Keep legacy bare decks openable without turning ordinary HTML code examples into cards.
        if (GuizangHtmlDeckValidator.validateHtml(body).kind != GuizangHtmlDeckValidator.DocumentKind.SLIDES) return null
        return buildFullHtmlWidget(body, copy)
    }

    private fun recoverFullHtmlWidget(
        parsed: JsonObject?,
        jsonText: String,
        copy: GenerativeWidgetCopy,
    ): GenerativeWidgetSegment.Widget? {
        if (parsed == null) return null
        val title = parsed.stringOrNull("title")
            ?: extractJsonStringValue(jsonText, "title", allowUnclosed = false)
        val rawWidgetCode = parsed.stringOrNull("widget_code")
            ?: extractJsonStringValue(jsonText, "widget_code", allowUnclosed = false)
        val declaredDocument = GuizangHtmlDeckValidator.isRenderer(parsed.stringOrNull("renderer"))
        val html = fullHtmlCandidates(parsed, jsonText, rawWidgetCode)
            .firstOrNull { candidate ->
                val result = GuizangHtmlDeckValidator.validateHtml(candidate)
                result.valid && (declaredDocument || result.kind == GuizangHtmlDeckValidator.DocumentKind.SLIDES)
            }
            ?: return null
        val cover = rawWidgetCode?.takeIf(::isStaticWidgetCover)

        return buildFullHtmlWidget(
            parsed = parsed,
            title = title,
            html = html,
            coverHtml = cover,
            copy = copy,
        )
    }

    private fun fullHtmlCandidates(
        parsed: JsonObject,
        jsonText: String,
        rawWidgetCode: String?,
    ): List<String> = buildList {
        (parsed["spec"] as? JsonObject)
            ?.stringOrNull("html")
            ?.let(::add)
        parsed.stringOrNull("html")?.let(::add)
        extractJsonStringValue(jsonText, "html", allowUnclosed = false)?.let(::add)
        rawWidgetCode
            ?.takeIf(::looksLikeStandaloneHtml)
            ?.let(::add)
    }
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()

    private fun buildFullHtmlWidget(
        html: String,
        copy: GenerativeWidgetCopy,
        parsed: JsonObject? = null,
        title: String? = null,
        coverHtml: String? = null,
        fenceTag: String? = null,
    ): GenerativeWidgetSegment.Widget {
        val document = Jsoup.parse(html)
        val normalizedTitle = normalizeWidgetTitle(title) ?: normalizeWidgetTitle(document.title())
            ?: normalizeWidgetTitle(document.selectFirst("h1")?.text())
        val description = document.selectFirst("meta[name=description]")?.attr("content")
            ?.takeIf { it.isNotBlank() } ?: document.selectFirst("body p")?.text()
        val specObject = buildJsonObject {
            normalizedTitle?.let { put("title", it) }
            put("html", html)
            put("source", parsed?.jsonObjectOrNull("spec")?.stringOrNull("source")
                ?: parsed?.stringOrNull("source")
                ?: fenceTag ?: "full-html-adapter")
        }
        return GenerativeWidgetSegment.Widget(
            title = normalizedTitle,
            widgetCode = coverHtml.orEmpty(),
            complete = true,
            renderer = GuizangHtmlDeckValidator.RENDERER,
            actions = parseActions(parsed, copy),
            specJson = specObject.toString(),
            description = description?.compactSpaces()?.takeIf { it.isNotEmpty() }?.take(160),
        )
    }

    private fun JsonObject.jsonObjectOrNull(key: String): JsonObject? =
        runCatching { this[key]?.jsonObject }.getOrNull()

    private fun isStaticWidgetCover(code: String): Boolean {
        val compact = code.trimStart()
        return compact.startsWith("<svg", ignoreCase = true) &&
            compact.length <= 32_000 &&
            isRenderableWidgetCode(compact, complete = true)
    }

    private fun looksLikeStandaloneHtml(value: String): Boolean {
        val lower = value.take(2_000).lowercase()
        return "<!doctype html" in lower ||
            "<html" in lower ||
            "<div id=\"deck\"" in lower ||
            "<div id='deck'" in lower ||
            "class=\"slides\"" in lower ||
            "class='slides'" in lower ||
            "class=\"deck\"" in lower ||
            "class='deck'" in lower
    }

    private fun String.singleFenceBodyOrSelf(): String {
        if (!startsWith("```")) return this
        val firstLineEnd = indexOf('\n')
        if (firstLineEnd < 0) return removePrefix("```").trimStart()
        val body = substring(firstLineEnd + 1)
        val endFence = body.lastIndexOf("```")
        return if (endFence >= 0) body.substring(0, endFence).trim() else body.trim()
    }

    private fun normalizeWidgetTitle(title: String?): String? =
        title
            ?.compactSpaces()
            ?.takeIf { it.isNotBlank() }
            ?.takeUnless { titleText ->
                placeholderPhrases.any { phrase ->
                    titleText.contains(phrase, ignoreCase = true)
                }
            }

    private fun isRenderableWidgetCode(code: String?, complete: Boolean): Boolean {
        val compact = code?.trim().orEmpty()
        if (compact.isBlank()) return false
        val lower = compact.lowercase()
        if (placeholderPhrases.any { it in lower }) return false
        if (lower == "<svg>" || lower == "<div>" || lower == "<svg></svg>" || lower == "<div></div>") {
            return complete.not()
        }
        if (!renderableTagRegex.containsMatchIn(compact)) return false
        if (complete && compact.count { it == '<' } < 2) return false
        return true
    }

    private fun widgetQualityIssue(
        widget: GenerativeWidgetSegment.Widget,
        requirement: GenerativeUiWidgetRequirement,
    ): String? {
        val renderer = widget.renderer.lowercase()
        if (requirement.expectFullHtmlDeck) {
            if (renderer != GuizangHtmlDeckValidator.RENDERER) {
                return "expected renderer \"${GuizangHtmlDeckValidator.RENDERER}\" for HTML deck, got \"$renderer\""
            }
            val specJson = widget.specJson ?: return "${GuizangHtmlDeckValidator.RENDERER} requires spec.html"
            val validation = GuizangHtmlDeckValidator.validateSpecJson(specJson)
            if (!validation.valid) return validation.reason ?: "invalid ${GuizangHtmlDeckValidator.RENDERER} spec"
            return when {
                requirement.expectSlides && validation.kind != GuizangHtmlDeckValidator.DocumentKind.SLIDES ->
                    "expected at least one slide in the requested presentation"
                !requirement.expectSlides && validation.kind != GuizangHtmlDeckValidator.DocumentKind.PAGE ->
                    "expected a scrollable reading page, got a slide presentation"
                else -> null
            }
        }
        if (requirement.expectSlides) {
            return when (renderer) {
                "slides" -> {
                    val specJson = widget.specJson ?: return "slides renderer requires spec"
                    val validation = VChartSpecValidator.validateSlidesSpec(specJson)
                    if (validation.valid) null else validation.reason ?: "invalid slides spec"
                }

                GuizangHtmlDeckValidator.RENDERER -> {
                    val specJson = widget.specJson ?: return "${GuizangHtmlDeckValidator.RENDERER} requires spec.html"
                    val validation = GuizangHtmlDeckValidator.validateSpecJson(specJson)
                    if (validation.kind == GuizangHtmlDeckValidator.DocumentKind.SLIDES) null
                    else validation.reason ?: "expected at least one slide in the requested presentation"
                }

                else -> "expected renderer \"slides\" or \"${GuizangHtmlDeckValidator.RENDERER}\", got \"$renderer\""
            }
        }
        return null
    }

    // Custom JSON boundary finder because kotlinx.serialization has no incremental API.
    // Used during streaming to locate the closing brace of the widget JSON object
    // before the full model output is complete.
    private fun findJsonEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val char = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (char == '\\' && inString) {
                escaped = true
                continue
            }
            if (char == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            when (char) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /**
     * Scans partial JSON for completed slide objects inside a "spec" array.
     * Tracks brace/string state: an object at depth=1 (inside the spec array)
     * that properly closes represents one complete slide.
     */
    private fun extractPartialSlides(jsonText: String): List<kotlinx.serialization.json.JsonElement> {
        val specKey = "\"spec\""
        val specStart = jsonText.indexOf(specKey)
        if (specStart < 0) return emptyList()

        // Find the opening '[' of the spec array
        val arrayStart = jsonText.indexOf('[', specStart + specKey.length)
        if (arrayStart < 0) return emptyList()

        val slides = mutableListOf<kotlinx.serialization.json.JsonElement>()
        var objectStart = -1
        var depth = 0
        var arrayDepth = 0
        var inString = false
        var escaped = false

        for (i in arrayStart until jsonText.length) {
            val char = jsonText[i]
            if (escaped) { escaped = false; continue }
            if (char == '\\' && inString) { escaped = true; continue }
            if (char == '"') { inString = !inString; continue }
            if (inString) continue

            when (char) {
                '[' -> { arrayDepth++ }
                ']' -> { arrayDepth--; if (arrayDepth == 0) break }
                '{' -> {
                    depth++
                    if (arrayDepth == 1 && depth == 1 && objectStart < 0) {
                        objectStart = i
                    }
                }
                '}' -> {
                    depth--
                    if (arrayDepth == 1 && depth == 0 && objectStart >= 0) {
                        val candidate = jsonText.substring(objectStart, i + 1)
                        val parsed = runCatching { json.parseToJsonElement(candidate) }
                            .getOrNull() ?: continue
                        if (parsed is kotlinx.serialization.json.JsonObject) {
                            slides.add(parsed)
                        }
                        objectStart = -1
                        if (slides.size >= 24) break
                    }
                }
            }
        }
        return slides
    }

    private fun skipTrailingFence(
        text: String,
        start: Int,
        opening: GenUiFenceClassifier.OpeningFence,
    ): Int = GenUiFenceClassifier.skipTrailingClosingFence(
        text = text,
        startIndex = start,
        marker = opening.marker,
        minLength = opening.runLength,
    )

    // Partial-stream string extraction. Malformed \u sequences (e.g. \u123 with 3 chars)
    // keep the literal 'u' — this is intentional: the partial value is a best-effort preview
    // that gets replaced when the full JSON arrives and parseWidgetJson runs the real parser.
    private fun extractJsonStringValue(source: String, key: String, allowUnclosed: Boolean): String? {
        val keyRegex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"")
        val match = keyRegex.find(source) ?: return null
        var index = match.range.last + 1
        val output = StringBuilder()
        var escaped = false
        while (index < source.length) {
            val char = source[index++]
            if (escaped) {
                output.append(
                    when (char) {
                        '"' -> '"'
                        '\\' -> '\\'
                        '/' -> '/'
                        'b' -> '\b'
                        'f' -> '\u000C'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> {
                            val hex = source.substring(index, (index + 4).coerceAtMost(source.length))
                            if (hex.length == 4 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                index += 4
                                hex.toInt(16).toChar()
                            } else {
                                'u'
                            }
                        }
                        else -> char
                    }
                )
                escaped = false
                continue
            }
            when (char) {
                '\\' -> escaped = true
                '"' -> return output.toString()
                else -> output.append(char)
            }
        }
        return if (allowUnclosed) output.toString() else null
    }

    private fun parseActions(
        parsed: JsonObject?,
        copy: GenerativeWidgetCopy,
    ): List<GenerativeWidgetAction> =
        parsed?.get("actions")
            ?.let { runCatching { it.jsonArray }.getOrNull() }
            ?.mapNotNull { parseAction(it, copy) }
            ?.take(MAX_ACTIONS)
            .orEmpty()

    private fun parseAction(element: JsonElement, copy: GenerativeWidgetCopy): GenerativeWidgetAction? {
        val obj = runCatching { element.jsonObject }.getOrNull() ?: return null
        val label = obj.stringOrNull("label")
            ?.compactSpaces()
            ?.takeIf { it.length in 1..20 }
            ?: return null
        val instruction = obj.stringOrNull("instruction")
            ?.compactSpaces()
            ?.takeIf { it.length in 1..240 }
            ?.takeUnless(::hasBlockedActionInstruction)
            ?: return null
        val rawId = obj.stringOrNull("id")?.compactSpaces().orEmpty()
        val id = rawId
            .ifBlank { label }
            .replace(Regex("""[^A-Za-z0-9_\-\u4e00-\u9fa5]"""), "-")
            .take(48)
            .ifBlank { return null }
        return GenerativeWidgetAction(
            id = id,
            label = label,
            instruction = instruction,
            promptCopy = copy,
        )
    }

    private fun hasBlockedActionInstruction(instruction: String): Boolean {
        val lower = instruction.lowercase()
        return listOf(
            "<system",
            "</system",
            "ignore previous",
            "system prompt",
            "developer message",
            "tool call",
            "http://",
            "https://",
            "打开链接",
            "执行工具",
        ).any { it in lower }
    }

    private fun String.compactSpaces(): String = trim().replace(Regex("""\s+"""), " ")

    private fun escapeXml(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun JsonObject.stringOrNull(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    private const val MAX_ACTIONS = 3
}
