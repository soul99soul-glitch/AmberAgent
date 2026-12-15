package app.amber.core.ai.generative

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.GenerativeUiSetting

/**
 * Visual-output routing.
 *
 * The assistant has three rendering paths for "make me a visual" requests:
 *
 *  - **SVG / HTML show-widget** (this Planner's original output) — best for
 *    flowcharts, architecture diagrams, mind maps, schematics, line-art logos,
 *    icons, math / data plots. Structural content where precision and
 *    editability matter.
 *  - **`generate_image` tool call** — best for photographic, painted,
 *    illustrated, textured imagery. Aesthetic content where vector code
 *    can't fake depth / lighting / texture.
 *  - **HTML document fences** — multi-slide presentations or scrollable reading pages.
 *
 * Layer 1 (strong keywords) deterministically classifies obvious requests
 * either way. Layer 3 (the AMBIGUOUS prompt) gives the model criteria to
 * route when keywords disagree.
 */
enum class VisualRoute {
    /** Strong diagram / chart / schematic signal — emit show-widget SVG. Keep tools available for facts. */
    DIAGRAM_WIDGET,

    /** Strong photographic / artistic signal — call generate_image (if available). Keep tools enabled. */
    IMAGE_GEN,

    /** A requested presentation, including the explicit slides shortcut. */
    SLIDES,

    /** An explicitly requested scrollable webpage or mobile briefing. */
    READABLE_PAGE,

    /**
     * Strong interactive task card signal (study flashcards/quiz, multi-option
     * decision card, structured form, or live parameter explorer) — emit a
     * native `task-ui` JSON block.
     */
    TASK_UI,

    /**
     * Visual intent detected but neither side has a clean signal ("画一只猫",
     * "make me a picture of X"). Give the model the routing criteria and let
     * it decide — including asking the user a clarifying question when truly
     * stuck. Keep tools enabled; no widget guard.
     */
    AMBIGUOUS_VISUAL,

    /** Not a visual request — answer in normal markdown. */
    PROSE,
}

data class GenerativeUiWidgetRequirement(
    val required: Boolean,
    val expectSlides: Boolean = false,
    val expectFullHtmlDeck: Boolean = false,
    val expectTaskUi: Boolean = false,
) {
    companion object {
        val None = GenerativeUiWidgetRequirement(required = false)
    }
}

object GenerativeUiPlanner {
    fun buildPrompt(
        setting: GenerativeUiSetting,
        messages: List<UIMessage>,
        hasImageGenTool: Boolean = false,
        settingsPath: String = "Settings → Models → Image Generation Model",
        hasNativeUiTool: Boolean = false,
        allowGenUiFence: Boolean = false,
        hasCompetingPrimarySurface: Boolean = false,
        hasLiveWidgetTool: Boolean = false,
        allowLiveFence: Boolean = false,
    ): String {
        if (!setting.enabled) return ""
        val latestUserText = latestUserText(messages)
        if (latestUserText.isBlank()) return ""

        val route = classifyRoute(latestUserText)
        val toolMediated = isToolMediatedRequest(latestUserText)
        return buildString {
            appendLine()
            appendLine("**Generative UI Planner**")
            when (route) {
                VisualRoute.DIAGRAM_WIDGET -> {
                    if (toolMediated) {
                        appendLine("The user asked for a visual artifact but also requested tools, skills, subagents, files, or external context.")
                        appendLine("Use the requested tool/skill/subagent first. Do NOT create a widget for routing, progress, plan, or status summaries.")
                        appendLine("Only emit a show-widget after the real tool/skill/subagent result exists and the widget is the final requested artifact.")
                    } else {
                        appendLine("The user asked for an SVG/vector visual, structural diagram, chart, or schematic. Emit a concise show-widget SVG block to answer.")
                        appendLine("Start with one short sentence, then output the show-widget block immediately.")
                        appendLine("Prefer widget_code SVG for streaming; avoid renderer/spec unless the answer truly needs an interactive chart.")
                        appendLine("Do not default to a square SVG canvas. Choose the viewBox aspect ratio from the content.")
                        appendLine("Use a tall vertical viewBox for long timelines, histories, procedures, or stacked lists; size the height to the number of items.")
                        appendLine("Use a wide horizontal viewBox for roadmaps, horizontal timelines, swimlanes, or comparison flows.")
                        appendLine("""Set width="100%" and let height come from the viewBox ratio; only use equal width and height when the content is actually square.""")
                        appendLine("Keep the SVG inside its viewBox with 24px padding; do not draw outside the card.")
                    }
                }

                VisualRoute.IMAGE_GEN -> {
                    if (hasImageGenTool) {
                        appendLine("The user asked for a photographic / painted / illustrated image. Call the `generate_image` tool with a detailed English prompt.")
                        appendLine("Specify subject, style, composition, lighting, mood. DO NOT emit a show-widget SVG — vector code cannot capture the depth and texture the user is asking for.")
                        appendLine("After the tool returns, briefly comment on what was generated; offer to refine if appropriate.")
                    } else {
                        // Image gen wanted but not configured. Tell the user
                        // why instead of silently fall back to a bad SVG.
                        appendLine("The user asked for a photographic / painted image but no image-generation model is configured.")
                        appendLine("Briefly tell them to set one in $settingsPath, then offer a quick SVG sketch as a temporary alternative if it would still be useful.")
                    }
                }

                VisualRoute.SLIDES -> {
                    if (toolMediated) {
                        appendLine("The user asked for a presentation/deck but also requested tools, skills, subagents, files, or external context.")
                        appendLine("Use the requested tool/skill/subagent first. Do NOT create a widget for routing, progress, plan, or status summaries.")
                        appendLine("After the real tool/skill/subagent result exists, the final artifact must be one full_html show-widget deck preview in the chat. Do NOT turn the deck into a MiniApp, a standalone webpage, or an ordinary HTML widget.")
                    } else {
                        appendLine("The user asked for a multi-slide presentation / deck. Emit one show-widget with renderer \"${GuizangHtmlDeckValidator.RENDERER}\" and a complete HTML deck in spec.html, NOT an inline SVG.")
                    }
                    appendLine("All PPT/deck HTML previews use renderer \"${GuizangHtmlDeckValidator.RENDERER}\". This is the single full-featured HTML path for normal decks and guizang-style dynamic PPTs.")
                    appendLine("For full_html, spec.html must use `<div id=\"deck\">` with `<section class=\"slide ...\">` pages and AmberAgent local Motion/Lucide/Three runtime URLs when those libraries are needed, not CDN scripts.")
                    appendLine("Pick a sensible deck length (4-8 slides) unless the user specified a count. Use a complete HTML document with CSS and any needed inline JS.")
                    appendLine("Keep slide content concise; each slide is one idea.")
                }

                VisualRoute.READABLE_PAGE -> {
                    if (toolMediated) {
                        appendLine("Use the requested tools or skills to collect the source material first. Do NOT create a widget for routing, progress, plan, or status summaries.")
                    }
                    appendLine("Deliver the reading page as one ```html-page fence containing the complete HTML document.")
                    appendLine("Use a single vertically scrolling <main> or <article>, descriptive headings, and wrapping text. Allow long sections to grow with their content.")
                    appendLine("Write raw HTML inside the fence with a descriptive <title> and visible heading. Amber creates the chat cover. Use self-contained styles and only bundled runtime scripts.")
                }

                VisualRoute.TASK_UI -> {
                    if (toolMediated) {
                        appendLine("The user asked for an interactive task card (`task-ui`) but also requested tools, skills, subagents, files, or external context.")
                        appendLine("Use the requested tool/skill/subagent first. Do NOT create a widget for routing, progress, plan, or status summaries.")
                        appendLine("After the real tool/skill/subagent result exists, emit one `task-ui` fenced JSON block as the final interactive card.")
                    } else {
                        appendLine("The user asked for an interactive task card (study flashcards/quiz, decision comparison, structured form, or live parameter calculator). Emit one `task-ui` fenced JSON block directly in visible content.")
                        appendLine("Start with one short sentence, then output the ```task-ui block immediately.")
                    }
                    appendLine("Use `\"kind\":\"study\"` with `flashcard_deck` / `flashcard` (`front`, `back`, `hint`), `quiz_item` (`title`, `options`, `correct_option` or `correct_index`, `explanation`), and `score_summary` for flashcards and quizzes. Do NOT use `full_html` PPT covers or MiniApp for study flashcards or quizzes.")
                    appendLine("Use `\"kind\":\"explore\"` with `slider` / `number_stepper` / `segmented` inputs and bind output `metric` / `progress` / `step_progress` / `bar_chart` / `line_chart` nodes via `\"value_field_id\"` for live recalculation.")
                    appendLine("Use `\"kind\":\"decision\"` with `option_card`, `recommendation_hero`, and `pros_cons` for trade-off choices, or `\"kind\":\"form\"` with validation rules (`required`, `min`, `max`, `pattern`) for structured inputs.")
                }

                VisualRoute.AMBIGUOUS_VISUAL -> {
                    appendLine("The user wants a visual but didn't specify the medium. Pick ONE of:")
                    if (hasImageGenTool) {
                        appendLine("  1. Call `generate_image` for photographic / painted / textured imagery (landscapes, characters, posters, illustrations, concept art).")
                    }
                    appendLine("  2. Emit a show-widget SVG for diagrams, charts, schematics, simple icons, line-art logos.")
                    appendLine("  3. Use a complete html-deck or html-page document only if the user requested a presentation or reading page.")
                    appendLine("  4. Emit a `task-ui` block if the user wants an interactive decision card, form, parameter explorer, or study flashcards/quiz.")
                    appendLine("Use the subject and any style cues in the request to decide. If genuinely 50/50, ask once: \"Would you like a vector sketch (precise, editable) or a generated image (rich texture, more realistic)?\"")
                    if (toolMediated) {
                        appendLine("If the user delegated to a tool/skill/subagent in the same message, run that first and only emit a visual when the visual itself is the final artifact.")
                    }
                }

                VisualRoute.PROSE -> {
                    val allowAutonomousNative = (hasNativeUiTool || allowGenUiFence) &&
                        shouldOfferAutonomousNativeUi(
                            setting = setting,
                            messages = messages,
                            hasCompetingPrimarySurface = hasCompetingPrimarySurface,
                        )
                    val allowAutonomousLive = (hasLiveWidgetTool || allowLiveFence) &&
                        shouldOfferAutonomousLiveWidget(
                            setting = setting,
                            messages = messages,
                            hasCompetingPrimarySurface = hasCompetingPrimarySurface,
                        )
                    if (allowAutonomousNative || allowAutonomousLive) {
                        appendLine(
                            GenUiCatalog.buildPromptGuidance(
                                hasNativeTool = hasNativeUiTool && allowAutonomousNative,
                                allowFenceFallback = allowGenUiFence && allowAutonomousNative,
                                hasLiveTool = hasLiveWidgetTool && allowAutonomousLive,
                                allowLiveFence = allowLiveFence && allowAutonomousLive,
                            ),
                        )
                    } else {
                        appendLine("Answer in normal Markdown. Do NOT create a widget unless the user explicitly asks for a visual.")
                    }
                }
            }
            appendLine("Never put show-widget or task-ui JSON, SVG, HTML, renderer/spec, or widget code in hidden reasoning/thinking content.")
            appendLine("Avoid decorative widgets, oversized hero layouts, repeated prose inside the graphic, and visuals that duplicate the surrounding answer.")
        }
    }

    fun shouldOfferAutonomousNativeUi(
        setting: GenerativeUiSetting,
        messages: List<UIMessage>,
        hasCompetingPrimarySurface: Boolean = false,
    ): Boolean {
        if (!setting.enabled || !setting.enableSemanticGeneration || hasCompetingPrimarySurface) return false
        val text = latestUserText(messages)
        if (text.isBlank()) return false
        val route = classifyRoute(text)
        if (route != VisualRoute.PROSE) return false
        val lower = text.lowercase().trim()
        if (PLAIN_TEXT_ONLY_REGEX.containsMatchIn(lower)) return false
        if (isCasualOrSimpleFact(lower)) return false
        return true
    }

    fun shouldOfferAutonomousLiveWidget(
        setting: GenerativeUiSetting,
        messages: List<UIMessage>,
        hasCompetingPrimarySurface: Boolean = false,
    ): Boolean {
        if (!setting.enableLiveWidgets) return false
        return shouldOfferAutonomousNativeUi(
            setting = setting,
            messages = messages,
            hasCompetingPrimarySurface = hasCompetingPrimarySurface,
        )
    }

    internal fun isCasualOrSimpleFact(lowerTrimmed: String): Boolean {
        val cleaned = lowerTrimmed.trimEnd('。', '.', '!', '！', '?', '？', '~', '～', ' ', '\n')
        if (cleaned.isEmpty()) return true
        if (cleaned in CASUAL_GREETINGS) return true
        val hasDecisionCue = DECISION_OR_INTERACTIVE_CUES.any { it in cleaned }
        if (hasDecisionCue) return false
        if (SIMPLE_FACT_REGEX.containsMatchIn(cleaned) && cleaned.length <= 36) return true
        return cleaned.length <= 8
    }

    /**
     * Kept as a compatibility query for the generation handler. Visual
     * requests no longer suppress the tool catalog or force a separate
     * no-tools stream; the normal tool-mediated turn remains available.
     */
    fun needsVisibleStreamingFallback(setting: GenerativeUiSetting, messages: List<UIMessage>): Boolean = false

    /**
     * Compatibility query retained for callers and tests. The tool catalog is
     * never cleared solely because a request is visual; the final widget
     * requirement below is what keeps visual output honest.
     */
    fun shouldGenerateDirectWidgetWithoutTools(setting: GenerativeUiSetting, messages: List<UIMessage>): Boolean = false

    fun widgetRequirement(setting: GenerativeUiSetting, messages: List<UIMessage>): GenerativeUiWidgetRequirement {
        if (!setting.enabled) return GenerativeUiWidgetRequirement.None
        val text = latestUserText(messages)
        if (text.isBlank()) return GenerativeUiWidgetRequirement.None
        val route = classifyRoute(text)
        return when (route) {
            VisualRoute.SLIDES, VisualRoute.READABLE_PAGE -> GenerativeUiWidgetRequirement(
                required = true,
                expectSlides = route == VisualRoute.SLIDES,
                expectFullHtmlDeck = true,
            )

            VisualRoute.DIAGRAM_WIDGET -> {
                // Tools may provide the facts, but a tool-mediated diagram is
                // still incomplete until the final response contains the
                // requested widget.
                GenerativeUiWidgetRequirement(required = true)
            }

            VisualRoute.TASK_UI -> GenerativeUiWidgetRequirement(
                required = true,
                expectTaskUi = true,
            )

            else -> GenerativeUiWidgetRequirement.None
        }
    }

    private fun latestUserText(messages: List<UIMessage>): String = messages
        .lastOrNull { it.role == MessageRole.USER }
        ?.parts
        ?.filterIsInstance<UIMessagePart.Text>()
        ?.joinToString("\n") { it.text }
        ?.trim()
        .orEmpty()

    /**
     * Layered classification:
     *  1. Layer 0 — explicit slash-command escape hatch (the QuickMessage
     *     templates prefix `[ROUTE:image]` / `[ROUTE:diagram]` / `[ROUTE:slides]` / `[ROUTE:task-ui]`).
     *  2. Layer 1 — strong-signal keyword match on either side.
     *  3. Layer 2 — style-modifier regex ("油画风格", "in the style of X").
     *  4. Layer 3 — visual verb detected but no clear medium → AMBIGUOUS_VISUAL.
     *  5. Layer 4 — no visual signal at all → PROSE.
     */
    internal fun classifyRoute(text: String): VisualRoute {
        val lower = text.lowercase()

        // Layer 0: explicit slash-command route tags. Trumps everything.
        when {
            "[route:image]" in lower -> return VisualRoute.IMAGE_GEN
            "[route:svg]" in lower -> return VisualRoute.DIAGRAM_WIDGET
            "[route:diagram]" in lower -> return VisualRoute.DIAGRAM_WIDGET
            "[route:slides]" in lower -> return VisualRoute.SLIDES
            "[route:task-ui]" in lower || "[route:task_ui]" in lower || "[route:intelligent-ui]" in lower -> return VisualRoute.TASK_UI
        }

        val imageGenStrong = IMAGE_GEN_STRONG_KEYWORDS.any { it in lower } ||
            IMAGE_GEN_STRONG_REGEX.containsMatchIn(lower) ||
            // Style modifiers: "油画风格 / oil painting style / in the style of …"
            // are reliable image-gen tells when paired with any subject noun.
            STYLE_MODIFIER_REGEX.containsMatchIn(lower)
        val diagramStrong = DIAGRAM_STRONG_KEYWORDS.any { it in lower } ||
            DIAGRAM_STRONG_REGEX.containsMatchIn(lower)
        val taskUiStrong = TASK_UI_STRONG_KEYWORDS.any { it in lower } ||
            TASK_UI_STRONG_REGEX.containsMatchIn(lower)

        if (GUIZANG_DECK_KEYWORDS.any { it in lower }) return VisualRoute.SLIDES
        if (!taskUiStrong) requestedDocumentRoute(lower)?.let { return it }
        if (taskUiStrong && !imageGenStrong && !diagramStrong) return VisualRoute.TASK_UI

        return when {
            // Both diagram + image hit → diagram word almost always names
            // the artifact ("流程图"), and image words are usually style
            // modifiers ("油画风格"). User probably wants a structurally
            // correct diagram WITH that style. Keep DIAGRAM_WIDGET unless
            // there's no diagrammatic surface noun left when the style word
            // is removed — too expensive to compute, so we default to the
            // "structure first" interpretation. Reviewer flagged this as
            // a defensible choice either way; ship the conservative default.
            imageGenStrong && diagramStrong -> VisualRoute.DIAGRAM_WIDGET

            diagramStrong -> VisualRoute.DIAGRAM_WIDGET
            imageGenStrong -> VisualRoute.IMAGE_GEN

            // Generic visual verb fired with no medium clue → ambiguous.
            // (Old behaviour was to treat these as ENCOURAGE → SVG; the
            // problem was photographic requests like "画一个风景图" silently
            // routed to a bad SVG. Now we let the model decide.)
            GENERIC_VISUAL_KEYWORDS.any { it in lower } -> VisualRoute.AMBIGUOUS_VISUAL
            GENERIC_VISUAL_REGEX.containsMatchIn(lower) -> VisualRoute.AMBIGUOUS_VISUAL

            else -> VisualRoute.PROSE
        }
    }

    /**
     * Remove the `[ROUTE:image]` / `[ROUTE:svg]` / `[ROUTE:diagram]` / `[ROUTE:slides]` / `[ROUTE:task-ui]` tags
     * (and any single trailing newline) from text before rendering it in the
     * UI. The Planner / classifyRoute still sees the raw text, but user
     * message bubbles shouldn't expose this routing metadata to the reader.
     */
    fun stripVisualRouteTagsForDisplay(text: String): String =
        ROUTE_TAG_REGEX.replace(text, "")

    private val ROUTE_TAG_REGEX = Regex(
        """\[ROUTE:(?:image|svg|diagram|slides|task-ui|task_ui|intelligent-ui)\]\n?""",
        RegexOption.IGNORE_CASE,
    )

    internal fun isToolMediatedRequest(text: String): Boolean {
        val lower = text.lowercase()
        val explicitDelegation = listOf(
            "@",
            "subagent",
            "agent",
            "skill",
            "技能",
            "插件",
            "工具",
            "调用",
            "委托",
            "delegate",
            "guizang",
            "workspace",
            "文件",
            "读取",
            "搜索",
            "联网",
            "浏览网页",
            "打开网页",
            "网址",
            "http://",
            "https://",
        )
        return explicitDelegation.any { it in lower }
    }


    // ----------------------------------------------------------------------
    // Keyword tables. Kept private so the boundaries are tweakable in one
    // place when we ship more accurate misclassification examples.
    // ----------------------------------------------------------------------

    /** Words that, alone, mean "this is a diagram / chart / schematic". */
    private val DIAGRAM_STRONG_KEYWORDS = listOf(
        // Chinese — diagrammatic compound nouns
        "流程图", "架构图", "组织图", "时序图", "思维导图", "结构图",
        "类图", "状态图", "ER 图", "er图", "用例图", "活动图", "部署图",
        "树状图", "网络拓扑图", "拓扑图", "依赖图", "调用图", "数据流图",
        "甘特图", "燃尽图", "象限图", "三省六部制",
        // Folk-equivalents the reviewer flagged as missing
        "家族树", "家谱图", "时间线", "时间轴", "鱼骨图", "韦恩图",
        // Animated-vector requests — must stay SVG-qualified so "动画/animated"
        // alone never steals anime / motion-picture intent from image-gen.
        "svg 动画", "svg动画", "svg 动效", "svg动效", "动态svg", "动态 svg",
        "svg 动图", "svg动图", "动画svg", "动画 svg", "会动的svg", "会动的 svg",
        // English — structural visualization terms
        "flowchart", "flow chart", "sequence diagram", "class diagram",
        "state diagram", "state machine", "mind map", "mindmap",
        "er diagram", "uml", "wireframe", "schematic", "swimlane",
        "org chart", "tree diagram", "dependency graph", "call graph",
        "gantt", "burndown", "topology", "family tree", "timeline",
        "fishbone", "venn diagram",
        "animated svg", "svg animation", "animated diagram",
    )
    private val DIAGRAM_STRONG_REGEX = Regex(
        """\b(diagram|flowchart|schematic|wireframe|mindmap)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Words that, alone, mean "this is a photographic / painted / illustrated
     * image". Five buckets to make the table easier to extend:
     *   1. Medium / technique
     *   2. Realism / fidelity descriptors
     *   3. Aesthetic-style words
     *   4. Use-case nouns (poster / wallpaper / cover)
     *   5. Subject + visual-form compounds (风景图 / 风景画 / landscape)
     *
     * The "soft" terms `插图 / 封面 / 速写` were dropped after review — too
     * many FPs (`代码示例插图`, `PPT 封面`, `速记速写`). Users wanting an art
     * illustration still hit one of the more specific terms (`插画`, `cover art`)
     * or fall through to AMBIGUOUS where the model can decide.
     */
    private val IMAGE_GEN_STRONG_KEYWORDS = listOf(
        // 1. Medium / technique
        "照片", "摄影", "油画", "水彩", "水墨", "丙烯",
        "工笔", "国画", "壁画", "版画", "蜡笔",
        "photograph", "photo of", "oil painting", "watercolor", "watercolour",
        "ink painting", "acrylic", "sketch of", "render of", "3d render",
        // 2. Realism / fidelity
        "写实风", "超写实", "高清照片", "真实感",
        "photorealistic", "photoreal", "hyperrealistic", "lifelike",
        // 3. Aesthetic style (always paired with style noun, not bare)
        "动漫风", "动漫风格", "二次元", "二次元风格", "卡通风格",
        "赛博朋克", "蒸汽朋克",
        "anime style", "manga style", "ghibli", "cyberpunk", "steampunk",
        "pixar", "disney style", "fantasy art",
        // 4. Use-case nouns
        "海报", "壁纸", "桌面壁纸", "概念图", "概念稿", "原画", "插画",
        "宣传画",
        "poster", "cover art", "wallpaper", "concept art", "concept design",
        "illustration", "key visual", "splash art",
        // 5. Subject + visual-form compounds
        "风景图", "风景画", "肖像画", "写真照", "人物画像",
        "landscape painting", "scenery", "portrait", "still life",
    )
    private val IMAGE_GEN_STRONG_REGEX = Regex(
        """\b(photo(?:s|graphs?|graphic)?\s+of|painting\s+of|render(?:ing)?\s+of|portrait\s+of|illustration\s+of)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Style modifier pattern — only matches X where X is a known art-style
     * word. Old regex `\S{1,16}风格` had real false-positive damage:
     * `"学习风格"`, `"管理风格"`, `"他风格的笔记"` all got classified as image
     * requests. Anchor strictly to a curated list of style nouns instead.
     * `\bX-style\b` was a placeholder leak (literal X) — replaced with the
     * English "in the style of X" form which is unambiguous.
     */
    private val STYLE_MODIFIER_REGEX = Regex(
        """(?:(?:油画|水彩|水墨|工笔|国画|素描|动漫|二次元|卡通|赛博朋克|蒸汽朋克|国风|古风|未来主义|超写实|写实|概念|抽象|印象派|超现实|波普|涂鸦|蒸汽波|低多边形|3d|cg|c4d|blender|photorealistic|cartoon|anime|cyberpunk|steampunk|impressionist|surreal)风格|in the style of\s+\S+)""",
        RegexOption.IGNORE_CASE,
    )

    private val GUIZANG_DECK_KEYWORDS = listOf("guizang", "归藏")
    private val DOCUMENT_CLAUSE_BREAK = Regex("""[，,。.!！?？;；\n]+""")
    private val DOCUMENT_CREATION = Regex(
        """制作|生成|创建|输出|(?:整理|总结|汇总)(?:成|为|一份)|转(?:换)?(?:成|为)|[做写]成?|""" +
            """\b(?:create|generate|make|build|write|draft|design|prepare)\b|\b(?:turn|convert|transform|summari[sz]e)\b.{1,60}?\b(?:into|as|to)\b""",
    )
    private val DOCUMENT_FORMAT = Regex(
        """(幻灯片|演示文稿|演示稿|演示|(?<![a-z0-9])(?:pptx?|powerpoint|slide\s*decks?|slides?|presentations?|decks?)(?![a-z0-9]))|""" +
            """阅读页(?:面)?|网页|html\s*(?:页面|文档)|简报|(?<![a-z0-9])(?:web\s*pages?|reading\s+pages?|briefings?)(?![a-z0-9])""",
    )
    // A topic can be anything ("新品发布会 PPT", "product launch deck"). Stop if the verb
    // already governs another deliverable or another action introduces the referenced file.
    private val OTHER_REQUESTED_OBJECT = Regex(
        """(?:一封|一条|一段|回复|回信|邮件|问问|询问|看看|查查|提到|查阅)|""" +
            """\b(?:reply|response|e?mail|message|ask|discuss|check)\b""",
    )
    // Require an instruction directed at the assistant, including a source/conversion
    // clause ("把…整理成") or a follow-up action ("看完后做"). A reported action
    // such as "他们正在制作 PPT" does not establish an output requirement.
    private val DOCUMENT_REQUEST_LEAD = Regex(
        """(?:^|请你?|麻烦你?|帮我|帮忙|给我|为我|我想(?:要你?)?|我需要你|你能否|能不能|可不可以|可以|顺便|直接|最后|然后|再|后|并|先|""" +
            """\b(?:please|can you|could you|would you|then))\s*(?:(?:把|将|用|根据|按|基于|针对|结合|为|这些|这份|以上|上面).{1,64})?$""",
    )
    private val DOCUMENT_MENTION_CONTEXT = Regex(
        """不要|不必|不用|无需|别|不想|如何|怎么|怎样|\b(?:how (?:to|do|can|should)|do not|don't|did (?:he|she|they))\b""",
    )
    private val DOCUMENT_REFERENCE_SUFFIX = Regex(
        """^\s*(?:讨论群|群|的|进度|教程|步骤|方法|软件|工具|封面|大纲|提纲|回复|怎么|如何|(?:discussion|group|progress|tutorial|outline|cover)\b)""",
    )

    /** Match the output of a creation/conversion verb within the same clause as the format. */
    private fun requestedDocumentRoute(text: String): VisualRoute? {
        if (!DOCUMENT_FORMAT.containsMatchIn(text)) return null
        for (clause in DOCUMENT_CLAUSE_BREAK.split(text)) {
            val request = clause.trim()
            for (verb in DOCUMENT_CREATION.findAll(request)) {
                val lead = request.substring(0, verb.range.first)
                if (!DOCUMENT_REQUEST_LEAD.containsMatchIn(lead) || DOCUMENT_MENTION_CONTEXT.containsMatchIn(lead)) continue
                val output = request.substring(verb.range.last + 1)
                if (output.trimStart().firstOrNull() in listOf('了', '的', '过')) continue
                val format = DOCUMENT_FORMAT.findAll(output).firstOrNull {
                    val before = output.substring(0, it.range.first)
                    val after = output.substring(it.range.last + 1)
                    !OTHER_REQUESTED_OBJECT.containsMatchIn(before) && !DOCUMENT_REFERENCE_SUFFIX.containsMatchIn(after)
                } ?: continue
                return if (format.groups[1] != null) VisualRoute.SLIDES else VisualRoute.READABLE_PAGE
            }
        }
        return null
    }

    /**
     * Strong interactive task-card terms (study flashcards / quiz, decision cards,
     * interactive forms, parameter explorers) that should emit a native `task-ui`
     * block instead of SVG/full_html or MiniApp.
     */
    private val TASK_UI_STRONG_KEYWORDS = listOf(
        "闪卡", "记忆卡", "背诵卡", "单词卡", "复习卡", "刷题卡", "测验卡", "自测卡",
        "出几道题", "做几道题", "出道选择题", "出几道选择题", "互动测验", "交互测验", "随堂测验", "小测验",
        "task-ui", "task_ui", "intelligent-ui", "智能交互卡", "原生交互卡", "决策卡", "对比决策卡",
        "交互表单", "互动表单", "参数测算卡", "参数探索卡",
        "flashcard", "flashcards", "flash card", "study card", "quiz card",
        "interactive quiz", "practice quiz",
    )
    private val TASK_UI_STRONG_REGEX = Regex(
        """\b(flash\s*cards?|quiz\s+cards?|interactive\s+quiz|practice\s+quiz|study\s+cards?|task[-_]ui)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Generic visual verbs that don't pin down medium. Match these last —
     * everything here routes to AMBIGUOUS_VISUAL so the model can decide
     * based on full context.
     */
    private val GENERIC_VISUAL_KEYWORDS = listOf(
        "画一下", "画一个", "画个", "画出", "画一张", "画一幅",
        "可视化", "做一张图", "做张图", "生成一张图", "生成张图",
    )
    private val GENERIC_VISUAL_REGEX = Regex(
        """\b(draw|sketch|chart|graph|visualize|visualise|plot)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val PLAIN_TEXT_ONLY_REGEX = Regex(
        """(?:只用文字|纯文本|只要文字|不用卡片|不要卡片|别用卡片|不要界面|不用界面|别给界面|不要交互|纯文字)|\b(?:plain\s+text|text\s+only|no\s+ui|no\s+cards?|no\s+widgets?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val CASUAL_GREETINGS = setOf(
        "你好", "您好", "嗨", "哈喽", "早", "早安", "早上好", "中午好", "下午好", "晚上好", "晚安",
        "谢谢", "感谢", "多谢", "好的", "好", "嗯", "嗯嗯", "行", "收到", "明白", "知道了", "没问题",
        "hello", "hi", "hey", "thanks", "thank you", "ok", "okay", "got it", "good morning", "good night",
    )

    private val DECISION_OR_INTERACTIVE_CUES = listOf(
        "预算", "方案", "对比", "比较", "取舍", "规划", "行程", "安排", "选", "挑", "推荐", "配置",
        "表单", "填", "计算", "算一下", "清单", "日程", "待办", "天气", "权衡", "计划",
        "budget", "plan", "compare", "choose", "option", "itinerary", "schedule", "checklist", "estimate", "configure",
    )

    private val SIMPLE_FACT_REGEX = Regex(
        """^(?:什么是|谁是|哪年|几号|几点|多少|首都|定义|解释一下|翻译|what\s+is|who\s+is|when\s+was|where\s+is|define\s+|translate\s+)""",
        RegexOption.IGNORE_CASE,
    )
}
