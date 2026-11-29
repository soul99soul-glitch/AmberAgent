package app.amber.core.ai.generative

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerativeWidgetParserTest {
    @Test
    fun parsesWidgetBetweenMarkdownText() {
        val segments = GenerativeWidgetParser.parse(
            """
            Before
            ```show-widget
            {"title":"Flow","widget_code":"<svg viewBox=\"0 0 680 240\"></svg>"}
            ```
            After
            """.trimIndent(),
            streaming = false,
        )

        assertEquals(3, segments.size)
        assertEquals("Before", (segments[0] as GenerativeWidgetSegment.Text).content)
        val widget = segments[1] as GenerativeWidgetSegment.Widget
        assertEquals("Flow", widget.title)
        assertEquals("<svg viewBox=\"0 0 680 240\"></svg>", widget.widgetCode)
        assertTrue(widget.complete)
        assertEquals("After", (segments[2] as GenerativeWidgetSegment.Text).content)
    }

    @Test
    fun parsesAnimatedSvgWidgetVerbatim() {
        val svg = "<svg viewBox=\\\"0 0 680 200\\\"><style>.w{animation:s 2s linear infinite}@keyframes s{to{transform:rotate(360deg)}}</style><g class=\\\"w\\\"><circle cx=\\\"50\\\" cy=\\\"50\\\" r=\\\"20\\\"/><animateTransform attributeName=\\\"transform\\\" type=\\\"rotate\\\" from=\\\"0 50 50\\\" to=\\\"360 50 50\\\" dur=\\\"2s\\\" repeatCount=\\\"indefinite\\\"/></g></svg>"
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            {"title":"Spin","widget_code":"$svg"}
            ```
            """.trimIndent(),
            streaming = false,
        )

        val widget = segments.single() as GenerativeWidgetSegment.Widget
        assertTrue(widget.complete)
        assertTrue(widget.widgetCode.contains("<animateTransform"))
        assertTrue(widget.widgetCode.contains("@keyframes"))
    }

    @Test
    fun extractsPartialWidgetCodeWhileStreaming() {
        val segments = GenerativeWidgetParser.parse(
            """
            Intro
            ```show-widget
            {"title":"Draft","widget_code":"<svg><rect
            """.trimIndent(),
            streaming = true,
        )

        assertEquals(2, segments.size)
        val widget = segments[1] as GenerativeWidgetSegment.Widget
        assertEquals("Draft", widget.title)
        assertEquals("<svg><rect", widget.widgetCode)
        assertFalse(widget.complete)
    }

    @Test
    fun streamsFullHtmlProgressInsteadOfRawJson() {
        val segments = GenerativeWidgetParser.parse(
            """
            Intro
            ```show-widget
            {"title":"Deck","renderer":"full_html","spec":{"html":"<!DOCTYPE html><html><body><div id=\"deck\"><section
            """.trimIndent(),
            streaming = true,
        )

        assertEquals(2, segments.size)
        assertEquals("Intro", (segments[0] as GenerativeWidgetSegment.Text).content)
        assertTrue(segments[1] is GenerativeWidgetSegment.Widget || segments[1] is GenerativeWidgetSegment.Loading)
    }

    @Test
    fun streamsFullHtmlCoverWidgetInsteadOfRawJson() {
        val segments = GenerativeWidgetParser.parse(
            """
            Intro
            ```show-widget
            {"title":"Deck","renderer":"full_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>D
            """.trimIndent(),
            streaming = true,
        )

        assertEquals(2, segments.size)
        assertEquals("Intro", (segments[0] as GenerativeWidgetSegment.Text).content)
        val widget = segments[1] as GenerativeWidgetSegment.Widget
        assertEquals("Deck", widget.title)
        assertTrue(widget.widgetCode.contains("<svg"))
        assertFalse(widget.complete)
    }

    @Test
    fun hidesTruncatedFinalFullHtmlPayload() {
        val segments = GenerativeWidgetParser.parse(
            """
            Intro
            ```show-widget
            {"title":"Deck","renderer":"full_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>D</text></svg>","spec":{"html":"<!DOCTYPE html><html><body><div id=\"deck\"><section
            """.trimIndent(),
            streaming = false,
        )

        assertEquals(2, segments.size)
        assertEquals("Intro", (segments[0] as GenerativeWidgetSegment.Text).content)
        val failure = (segments[1] as GenerativeWidgetSegment.Text).content
        assertEquals(GenerativeWidgetCopy.DEFAULT.incompleteFullHtmlMessage, failure)
        assertFalse(failure.contains("widget_code"))
        assertFalse(failure.contains("<section"))
    }

    @Test
    fun hidesTruncatedLegacyDeckHtmlPayload() {
        val segments = GenerativeWidgetParser.parse(
            """
            Intro
            ```show-widget
            {"title":"Deck","renderer":"html","widget_code":"<!DOCTYPE html><html><body><div id=\"deck\"><section
            """.trimIndent(),
            streaming = false,
        )

        assertEquals(2, segments.size)
        assertEquals("Intro", (segments[0] as GenerativeWidgetSegment.Text).content)
        val failure = (segments[1] as GenerativeWidgetSegment.Text).content
        assertEquals(GenerativeWidgetCopy.DEFAULT.incompleteFullHtmlMessage, failure)
        assertFalse(failure.contains("widget_code"))
        assertFalse(failure.contains("<section"))
    }

    @Test
    fun parsesWidgetFenceAliases() {
        listOf("widget", "generative-ui").forEach { fence ->
            val segments = GenerativeWidgetParser.parse(
                """
                ```$fence
                {"title":"Alias","widget_code":"<svg viewBox=\"0 0 20 20\"><circle cx=\"10\" cy=\"10\" r=\"4\"/></svg>"}
                ```
                """.trimIndent(),
                streaming = false,
            )

            val widget = segments.single() as GenerativeWidgetSegment.Widget
            assertEquals("Alias", widget.title)
            assertTrue(widget.widgetCode.contains("<circle"))
        }
    }

    @Test
    fun malformedFinalWidgetFallsBackToText() {
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            not-json
            """.trimIndent(),
            streaming = false,
        )

        assertEquals(1, segments.size)
        assertTrue((segments.single() as GenerativeWidgetSegment.Text).content.contains("show-widget"))
    }

    @Test
    fun inlineShowWidgetTextDoesNotTriggerWidgetParsing() {
        val content = "这里解释一下 `show-widget` 协议本身，不应该显示生成中。"

        assertFalse(GenerativeWidgetParser.containsWidgetFence(content))
        val segments = GenerativeWidgetParser.parse(content, streaming = true)

        assertEquals(1, segments.size)
        assertEquals(content, (segments.single() as GenerativeWidgetSegment.Text).content)
    }

    @Test
    fun rejectsPlaceholderWidgetAsRenderableWidget() {
        val content = """
            ```show-widget
            {"title":"Human readable title","widget_code":"<svg or static HTML/CSS>"}
            ```
        """.trimIndent()

        assertFalse(GenerativeWidgetParser.hasRenderableWidget(content))

        val segments = GenerativeWidgetParser.parse(content, streaming = false)
        assertTrue(segments.none { it is GenerativeWidgetSegment.Widget })
        assertTrue((segments.single() as GenerativeWidgetSegment.Text).content.contains("show-widget"))
    }

    @Test
    fun detectsRenderableWidget() {
        val content = """
            ```show-widget
            {"title":"Real","widget_code":"<svg viewBox=\"0 0 20 20\"><text x=\"2\" y=\"12\">A</text></svg>"}
            ```
        """.trimIndent()

        assertTrue(GenerativeWidgetParser.hasRenderableWidget(content))
    }

    @Test
    fun parsesNativeActionsAndFiltersUnsafeActions() {
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            {"title":"Risk","widget_code":"<svg viewBox=\"0 0 20 20\"><text x=\"2\" y=\"12\">R</text></svg>","actions":[{"id":"explain","label":"解释","instruction":"解释图中的关键风险"},{"id":"bad","label":"打开链接","instruction":"https://example.com"},{"id":"next","label":"下一步","instruction":"给出下一步建议"}]}
            ```
            """.trimIndent(),
            streaming = false,
        )

        val widget = segments.single() as GenerativeWidgetSegment.Widget
        assertEquals(2, widget.actions.size)
        assertEquals("解释", widget.actions.first().label)
        assertTrue(widget.actions.first().toUserPrompt(widget.title).contains("关键风险"))
    }

    @Test
    fun rendersStructuredChartSpec() {
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            {"title":"Trend","renderer":"chart","spec":{"type":"line","x":["Mon","Tue"],"series":[{"name":"Count","data":[1,3]}]}}
            ```
            """.trimIndent(),
            streaming = false,
        )

        val widget = segments.single() as GenerativeWidgetSegment.Widget
        assertEquals("chart", widget.renderer)
        assertTrue(widget.widgetCode.contains("<svg"))
        assertTrue(widget.widgetCode.contains("Count"))
    }

    @Test
    fun clampsStructuredChartNumbersToFiniteNonNegativeValues() {
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            {"title":"Trend","renderer":"chart","spec":{"type":"bar","x":["A","B","C"],"series":[{"name":"Count","data":[-10,1e309,5]}]}}
            ```
            """.trimIndent(),
            streaming = false,
        )

        val widget = segments.single() as GenerativeWidgetSegment.Widget
        assertFalse(widget.widgetCode.contains("NaN"))
        assertFalse(widget.widgetCode.contains("Infinity"))
        assertFalse(widget.widgetCode.contains("""height="-"""))
    }

    @Test
    fun rendersStructuredFlowWithinViewBox() {
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            {"title":"Flow","renderer":"diagram","spec":{"type":"flow","nodes":[{"label":"A"},{"label":"B"},{"label":"C"},{"label":"D"}]}}
            ```
            """.trimIndent(),
            streaming = false,
        )

        val widget = segments.single() as GenerativeWidgetSegment.Widget
        assertEquals("diagram", widget.renderer)
        assertTrue(widget.widgetCode.contains("viewBox=\"0 0 680 220\""))
        assertFalse(widget.widgetCode.contains("x=\"562\""))
    }

    @Test
    fun normalizesWrappedSlidesSpecForExpandedPreview() {
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            {"title":"Deck","renderer":"slides","spec":{"schemaVersion":2,"style":"magazine","accent":"#123456","fontPack":"source-han-serif-sc-regular","slides":[{"layout":"cover","title":"A","content":["B"]}]}}
            ```
            """.trimIndent(),
            streaming = false,
        )

        val widget = segments.single() as GenerativeWidgetSegment.Widget
        assertEquals("slides", widget.renderer)
        assertEquals(
            """{"schemaVersion":2,"style":"magazine","accent":"#123456","fontPack":"source-han-serif-sc-regular","slides":[{"layout":"cover","title":"A","content":["B"]}]}""",
            widget.specJson,
        )
        assertTrue(widget.widgetCode.contains("A"))
    }

    @Test
    fun normalizesPagesWrappedSlidesSpecForExpandedPreview() {
        val segments = GenerativeWidgetParser.parse(
            """
            ```show-widget
            {"title":"Deck","renderer":"slides","spec":{"pages":[{"title":"Mobile","content":["Readable"]}]}}
            ```
            """.trimIndent(),
            streaming = false,
        )

        val widget = segments.single() as GenerativeWidgetSegment.Widget
        assertEquals("slides", widget.renderer)
        assertEquals("""{"schemaVersion":2,"style":"system","slides":[{"title":"Mobile","content":["Readable"]}]}""", widget.specJson)
        assertTrue(widget.widgetCode.contains("Mobile"))
    }

    @Test
    fun parsesFullHtmlRendererAndPreservesSpecHtml() {
        val html = """
            <!DOCTYPE html>
            <html><body><div id="deck"><section class="slide dark">A</section></div></body></html>
        """.trimIndent()
        val content = """
            ```show-widget
            {"title":"Live Deck","renderer":"full_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text x=\"2\" y=\"12\">G</text></svg>","spec":{"html":${jsonString(html)},"source":"guizang-ppt-skill","allowRemoteImages":true,"allowRemoteFonts":false}}
            ```
        """.trimIndent()

        val widget = GenerativeWidgetParser.parse(content, streaming = false).single() as GenerativeWidgetSegment.Widget

        assertEquals("full_html", widget.renderer)
        assertTrue(widget.specJson!!.contains("<section class=\\\"slide dark\\\">A</section>"))
        assertTrue(widget.specJson.contains("guizang-ppt-skill"))
        assertTrue(widget.widgetCode.contains("<svg"))
    }

    @Test
    fun recoversSocialCardSetAsFullHtmlDeck() {
        val html = """
            <!DOCTYPE html>
            <html><body><div id="card-set"><section class="poster xhs">Card</section></div></body></html>
        """.trimIndent()
        val content = """
            ```show-widget
            {"title":"Cards","renderer":"full_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>C</text></svg>","spec":{"html":${jsonString(html)},"source":"guizang-social-card-skill"}}
            ```
        """.trimIndent()

        val widget = GenerativeWidgetParser.parse(content, streaming = false).single() as GenerativeWidgetSegment.Widget
        val deck = GuizangHtmlDeckValidator.normalizeSpecJson(widget.specJson!!)!!
        val runtimeHtml = GuizangHtmlDeckValidator.prepareRuntimeHtml(deck.html)

        assertEquals("full_html", widget.renderer)
        assertTrue(runtimeHtml.contains("id=\"card-set\" data-guizang-deck"))
        assertTrue(runtimeHtml.contains("class=\"poster xhs slide social-card\""))
    }

    @Test
    fun fullHtmlQualityGateRejectsUnsafeSocialCardSet() {
        val requirement = GenerativeUiWidgetRequirement(
            required = true,
            expectSlides = true,
            expectFullHtmlDeck = true,
        )
        val html = """<!DOCTYPE html><html><body><div id="card-set"><section class="poster xhs"><iframe src="x"></iframe></section></div></body></html>"""
        val content = """
            ```show-widget
            {"title":"Unsafe","renderer":"full_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>C</text></svg>","spec":{"html":${jsonString(html)},"source":"guizang-social-card-skill"}}
            ```
        """.trimIndent()

        assertTrue(
            GenerativeWidgetParser.widgetQualityIssue(content, requirement)!!
                .contains("embedded frames are not allowed")
        )
    }

    @Test
    fun parsesLegacyGuizangRendererAsFullHtmlAlias() {
        val html = """<!DOCTYPE html><html><body><div id="deck"><section class="slide">A</section></div></body></html>"""
        val content = """
            ```show-widget
            {"title":"Live Deck","renderer":"guizang_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>G</text></svg>","spec":{"html":${jsonString(html)}}}
            ```
        """.trimIndent()

        val widget = GenerativeWidgetParser.parse(content, streaming = false).single() as GenerativeWidgetSegment.Widget

        assertEquals("full_html", widget.renderer)
        assertTrue(widget.specJson!!.contains("<div id=\\\"deck\\\">"))
    }

    @Test
    fun recoversDeckHtmlFromWrongRendererAndStandaloneJson() {
        val html = """<!DOCTYPE html><html><body><div class="slides"><section>Cover</section></div></body></html>"""
        val wrongRenderer = """
            ```show-widget
            {"title":"Wrong","renderer":"html","widget_code":${jsonString(html)}}
            ```
        """.trimIndent()
        val standaloneMiniAppLike = """
            {"title":"Deck","description":"x","category":"tool","permissions":[],"html":${jsonString(html)}}
        """.trimIndent()

        val widget = GenerativeWidgetParser.parse(wrongRenderer, streaming = false).single() as GenerativeWidgetSegment.Widget
        val standalone = GenerativeWidgetParser.parse(standaloneMiniAppLike, streaming = false).single() as GenerativeWidgetSegment.Widget

        assertEquals("full_html", widget.renderer)
        assertEquals("full_html", standalone.renderer)
        assertTrue(GenerativeWidgetParser.containsFullHtmlDeckPayload(standaloneMiniAppLike))
    }

    @Test
    fun doesNotTreatPlainHtmlAsFullHtmlDeck() {
        val plainHtml = """
            ```html
            <!DOCTYPE html><html><body><h1>Not a deck</h1></body></html>
            ```
        """.trimIndent()

        assertFalse(GenerativeWidgetParser.containsFullHtmlDeckPayload(plainHtml))
        val segment = GenerativeWidgetParser.parse(plainHtml, streaming = false).single()

        assertTrue(segment is GenerativeWidgetSegment.Text)
    }

    @Test
    fun nativeDocumentFencesPreserveHtmlAndProseWithoutACoverOrJsonEscaping() {
        val title = "本季度研发进展与用户反馈的一份很长的中文简报标题"
        val html = """
            <!DOCTYPE html>
            <html><head><title>$title &amp; 数据</title>
            <meta name="description" content="给读者的摘要"></head>
            <body><main><h1>不同的标题</h1><p>原样保留 "双引号" 和 `代码`</p></main></body></html>
        """.trimIndent()
        for (tag in listOf("html-page", "amber-html")) {
            val content = "前言\n```$tag\n$html\n```\n结语"
            assertTrue(GenerativeWidgetParser.containsWidgetFence(content))
            assertTrue(GenerativeWidgetParser.containsFullHtmlDeckPayload(content))
            val segments = GenerativeWidgetParser.parse(content, streaming = false)
            assertEquals(3, segments.size)
            assertEquals(GenerativeWidgetSegment.Text("前言"), segments.first())
            assertEquals(GenerativeWidgetSegment.Text("结语"), segments.last())
            val widget = segments[1] as GenerativeWidgetSegment.Widget
            assertEquals("full_html", widget.renderer)
            assertTrue(widget.complete)
            assertEquals("$title & 数据", widget.title)
            assertEquals("给读者的摘要", widget.description)
            assertEquals("", widget.widgetCode)
            assertEquals(html, GuizangHtmlDeckValidator.normalizeSpecJson(widget.specJson!!)!!.html)
        }
    }

    @Test
    fun validatesRequestedDocumentShapeByContentForPageAndDeck() {
        val page = "```html-page\n<article><h1><em>阅读</em>简报</h1><p>重点摘要</p></article>\n```"
        val deck = "```html-deck\r\n<div id='deck'><section class='slide'><h1>月报</h1></section></div>\r\n```"
        val pageRequirement = GenerativeUiWidgetRequirement(required = true, expectFullHtmlDeck = true)
        val deckRequirement = pageRequirement.copy(expectSlides = true)

        val widget = GenerativeWidgetParser.parse(page, streaming = false).single() as GenerativeWidgetSegment.Widget
        assertEquals("阅读简报", widget.title)
        assertEquals("重点摘要", widget.description)
        assertNull(GenerativeWidgetParser.widgetQualityIssue(page, pageRequirement))
        assertNull(GenerativeWidgetParser.widgetQualityIssue(deck, deckRequirement))
        assertTrue(GenerativeWidgetParser.widgetQualityIssue(deck, pageRequirement)?.contains("reading page") == true)
        assertTrue(GenerativeWidgetParser.widgetQualityIssue(page, deckRequirement)?.contains("at least one slide") == true)
    }

    @Test
    fun waitsForClosingDocumentFenceAndKeepsSurroundingProse() {
        val first = "```html-page\n<article><p>第一份</p></article>\n```\n"
        for (partial in listOf("```amber-html", "```amber-html\n<main>第二份</main>")) {
            val content = "前言\n" + first + "结论\n" + partial
            val streaming = GenerativeWidgetParser.parse(content, streaming = true)
            assertTrue(streaming[1] is GenerativeWidgetSegment.Widget)
            assertEquals(GenerativeWidgetSegment.Loading, streaming.last())
            val settled = GenerativeWidgetParser.parse(content, streaming = false)
            assertEquals(GenerativeWidgetSegment.Text(GenerativeWidgetCopy.DEFAULT.incompleteFullHtmlMessage), settled.last())
            assertEquals("前言\n结论\n", GenerativeWidgetParser.textOutsideWidgetFences(content))
            assertFalse(GenerativeWidgetParser.containsFullHtmlDeckPayload(partial))
        }
    }

    @Test
    fun rejectsUnsafeFencedPageWithoutLosingTheFollowingTextOrOfferingACard() {
        val content = "说明\n```html-page\n<main>摘要<iframe></iframe></main>\n```\n继续"
        val segments = GenerativeWidgetParser.parse(content, streaming = false)
        assertFalse(segments.any { it is GenerativeWidgetSegment.Widget })
        assertEquals(GenerativeWidgetSegment.Text("继续"), segments.last())
        assertFalse(segments.filterIsInstance<GenerativeWidgetSegment.Text>().any { "<iframe" in it.content })
        assertTrue(GenerativeWidgetParser.widgetQualityIssue(content,
            GenerativeUiWidgetRequirement(required = true, expectFullHtmlDeck = true))!!.contains("embedded frames"))
    }

    @Test
    fun preservesProtocolExamplesAndOrdinaryMiniAppPayloadsAsText() {
        val example = "````markdown\n```html-deck\n<section class='slide'>例子</section>\n```\n````"
        val miniApp = """{"title":"小游戏","permissions":[],"html":"<!DOCTYPE html><html><body><main>游戏</main></body></html>"}"""
        for (content in listOf(example, miniApp)) {
            assertFalse(GenerativeWidgetParser.containsWidgetFence(content))
            assertFalse(GenerativeWidgetParser.containsFullHtmlDeckPayload(content))
            assertEquals(listOf(GenerativeWidgetSegment.Text(content)), GenerativeWidgetParser.parse(content, streaming = false))
        }
    }

    @Test
    fun oldLocalPlaceholderIsHiddenOnReplayWhileGenuineDecksRemainOpenable() {
        val signature = "window.__pipeAdvance=function(){return false};window.__setLowPowerMode=function(){}"
        val html = """<div id="deck"><section class="slide"><div class="kicker">FULL HTML DECK</div></section></div><script>$signature</script>"""
        val legacy = "```show-widget\n" +
            """{"renderer":"full_html","widget_code":"<svg><text>fallback live deck preview</text></svg>","spec":{"html":${jsonString(html)},"source":"amberagent-fallback"}}""" +
            "\n```"
        val reply = "群里的两条需求都和版本进度有关。"
        assertEquals(listOf(GenerativeWidgetSegment.Text(reply)),
            GenerativeWidgetParser.parse("$reply\n$legacy", streaming = false))
        assertFalse(GenerativeWidgetParser.hasRenderableWidget(legacy))
        assertFalse(GenerativeWidgetParser.containsFullHtmlDeckPayload(legacy))
        assertTrue(GenerativeWidgetParser.widgetQualityIssue(legacy,
            GenerativeUiWidgetRequirement(required = true, expectSlides = true, expectFullHtmlDeck = true)) != null)
        assertTrue(GenerativeWidgetParser.hasRenderableWidget(legacy.replace("amberagent-fallback", "guizang-ppt-skill")))
        assertTrue(GenerativeWidgetParser.hasRenderableWidget(legacy.replace(signature, "")))
    }

    @Test
    fun qualityGateRequiresFullHtmlRendererAndValidSpecForDecks() {
        val requirement = GenerativeUiWidgetRequirement(
            required = true,
            expectSlides = true,
            expectFullHtmlDeck = true,
        )
        val htmlRenderer = """
            ```show-widget
            {"title":"Wrong","renderer":"html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>A</text></svg>"}
            ```
        """.trimIndent()

        assertTrue(
            GenerativeWidgetParser.widgetQualityIssue(htmlRenderer, requirement)!!
                .contains("expected renderer \"full_html\"")
        )

        val invalidDeck = """
            ```show-widget
            {"title":"Bad","renderer":"full_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>A</text></svg>","spec":{"html":"<!DOCTYPE html><html><body><main>No slides</main></body></html>"}}
            ```
        """.trimIndent()

        assertTrue(
            GenerativeWidgetParser.widgetQualityIssue(invalidDeck, requirement)!!
                .contains("expected at least one slide")
        )

        val validDeck = """
            ```show-widget
            {"title":"Live Deck","renderer":"full_html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>G</text></svg>","spec":{"html":"<!DOCTYPE html><html><body><div id=\"deck\"><section class=\"slide\">A</section></div></body></html>","source":"guizang-ppt-skill"}}
            ```
        """.trimIndent()

        assertNull(GenerativeWidgetParser.widgetQualityIssue(validDeck, requirement))
    }

    @Test
    fun qualityGateRequiresSlidesRendererForDecks() {
        val requirement = GenerativeUiWidgetRequirement(required = true, expectSlides = true)
        val htmlWidget = """
            ```show-widget
            {"title":"Wrong","renderer":"html","widget_code":"<svg viewBox=\"0 0 20 20\"><text>A</text></svg>"}
            ```
        """.trimIndent()

        assertTrue(
            GenerativeWidgetParser.widgetQualityIssue(htmlWidget, requirement)!!
                .contains("expected renderer \"slides\"")
        )

        val slidesWidget = """
            ```show-widget
            {"title":"Deck","renderer":"slides","spec":{"schemaVersion":2,"slides":[{"layout":"cover","title":"A","content":["B"]}]}}
            ```
        """.trimIndent()

        assertNull(GenerativeWidgetParser.widgetQualityIssue(slidesWidget, requirement))
    }

    private fun jsonString(value: String): String =
        "\"" + value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n") + "\""

    @Test
    fun validatesWrappedSlidesSpec() {
        val result = VChartSpecValidator.validateSlidesSpec("""{"slides":[{"title":"A","content":["B"]}]}""")

        assertTrue(result.valid)
        assertEquals("""[{"title":"A","content":["B"]}]""", VChartSpecValidator.normalizeSlidesSpecJson("""{"slides":[{"title":"A","content":["B"]}]}"""))
        assertEquals(
            """{"schemaVersion":2,"style":"system","slides":[{"title":"A","content":["B"]}]}""",
            VChartSpecValidator.normalizeSlidesDeckSpecJson("""{"slides":[{"title":"A","content":["B"]}]}"""),
        )
    }

    @Test
    fun validatesSlidesSpecV2LayoutAndFontPack() {
        val spec = """
            {"schemaVersion":2,"style":"swiss","accent":"#1F5EFF","fontPack":"source-han-sans-sc-regular","slides":[{"layout":"metrics","title":"A","metrics":[{"label":"速度","value":"2x"}]}]}
        """.trimIndent()

        assertTrue(VChartSpecValidator.validateSlidesSpec(spec).valid)
        assertTrue(VChartSpecValidator.normalizeSlidesDeckSpecJson(spec)!!.contains("source-han-sans-sc-regular"))
    }

    @Test
    fun rejectsUnsupportedSlidesLayout() {
        val result = VChartSpecValidator.validateSlidesSpec(
            """{"slides":[{"layout":"desktop-html","title":"A"}]}"""
        )

        assertFalse(result.valid)
    }

    @Test
    fun rejectsDangerousSlidesObjectKeys() {
        val result = VChartSpecValidator.validateSlidesSpec(
            """{"slides":[{"title":"A","__proto__":{"polluted":true}}]}"""
        )

        assertFalse(result.valid)
    }
}
