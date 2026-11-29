package app.amber.core.ai.generative

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuizangHtmlDeckValidatorTest {
    @Test
    fun acceptsGuizangStyleADeckShape() {
        val html = """
            <!DOCTYPE html>
            <html>
            <body>
              <canvas id="bg-dark" class="bg"></canvas>
              <div id="deck">
                <section class="slide dark" data-animate="hero">
                  <h1 data-anim="title">Hero</h1>
                </section>
              </div>
              <script src="https://unpkg.com/lucide@latest/dist/umd/lucide.min.js"></script>
              <script type="module">
                let motion = await import('./assets/motion.min.js');
                window.__pipeAdvance = function(){ return false; };
              </script>
            </body>
            </html>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
        assertTrue(GuizangHtmlDeckValidator.prepareRuntimeHtml(html).contains(GuizangHtmlDeckValidator.LOCAL_LUCIDE_URL))
    }

    @Test
    fun acceptsGuizangStyleBDeckShape() {
        val html = """
            <!DOCTYPE html>
            <html>
            <body>
              <canvas class="ascii-bg" aria-hidden="true"></canvas>
              <div id="deck">
                <section class="slide accent" data-animate="hero">
                  <div class="canvas-card">Swiss grid</div>
                </section>
              </div>
              <script src="https://unpkg.com/lucide@0.468.0/dist/umd/lucide.min.js"></script>
              <script type="module">
                try {
                  await import('https://cdn.jsdelivr.net/npm/motion@11.11.17/+esm');
                } catch(e) {}
                window.__setLowPowerMode = function(){};
              </script>
            </body>
            </html>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
    }

    @Test
    fun rejectsBlockedSchemesAndNativeBridgeWords() {
        listOf(
            """<img src="file:///sdcard/a.png">""",
            """<img src="content://media/a.png">""",
            """<a href="intent://scan">x</a>""",
            """<img src="android_asset://secret">""",
            """<script>window.addJavascriptInterface</script>""",
        ).forEach { bad ->
            val html = """<section class="slide">$bad</section>"""

            assertFalse("expected rejection for $bad", GuizangHtmlDeckValidator.validateHtml(html).valid)
        }
    }

    @Test
    fun rejectsOversizedHtmlAndUnknownRemoteScripts() {
        val large = """<section class="slide">""" + "x".repeat(GuizangHtmlDeckValidator.MAX_HTML_BYTES) + "</section>"
        assertFalse(GuizangHtmlDeckValidator.validateHtml(large).valid)

        val remoteScript = """
            <section class="slide">A</section>
            <script src="https://example.com/deck-runtime.js"></script>
        """.trimIndent()
        assertFalse(GuizangHtmlDeckValidator.validateHtml(remoteScript).valid)

        val unquotedRemoteScript = """
            <section class="slide">A</section>
            <script src=https://example.com/deck-runtime.js></script>
        """.trimIndent()
        assertFalse(GuizangHtmlDeckValidator.validateHtml(unquotedRemoteScript).valid)

        val suffixSpoofedRuntime = """
            <section class="slide">A</section>
            <script src="https://example.com/assets/lucide.min.js"></script>
        """.trimIndent()
        assertFalse(GuizangHtmlDeckValidator.validateHtml(suffixSpoofedRuntime).valid)
    }

    @Test
    fun rewritesMotionAndLucideRuntimeUrls() {
        val html = """
            <section class="slide">A</section>
            <script src="https://unpkg.com/lucide@latest/dist/umd/lucide.min.js"></script>
            <script src="https://cdn.jsdelivr.net/npm/lucide@0.468.0/dist/umd/lucide.min.js"></script>
            <script type="module">
              await import('./assets/motion.min.js');
              await import('https://cdn.jsdelivr.net/npm/motion@11.11.17/+esm');
            </script>
        """.trimIndent()

        val rewritten = GuizangHtmlDeckValidator.rewriteRuntimeUrls(html)
        assertTrue(rewritten.contains(GuizangHtmlDeckValidator.LOCAL_LUCIDE_URL))
        assertTrue(rewritten.contains(GuizangHtmlDeckValidator.LOCAL_MOTION_URL))
        assertEquals(
            GuizangHtmlDeckValidator.RuntimeAsset.MOTION,
            GuizangHtmlDeckValidator.runtimeAssetForUrl(GuizangHtmlDeckValidator.LOCAL_MOTION_URL),
        )
        assertEquals(
            GuizangHtmlDeckValidator.RuntimeAsset.LUCIDE,
            GuizangHtmlDeckValidator.runtimeAssetForUrl("https://unpkg.com/lucide@latest"),
        )

        val archiveHtml = GuizangHtmlDeckValidator.rewriteRuntimeUrlsForArchive(html)
        assertTrue(archiveHtml.contains("assets/motion.min.js"))
        assertTrue(archiveHtml.contains("assets/lucide.min.js"))
    }

    @Test
    fun servesBundledThreeAndRejectsCdnThree() {
        val html = """
            <div id="deck"><section class="slide"><canvas id="c"></canvas></section></div>
            <script src="https://amberagent.local/full-html/three.min.js"></script>
            <script>new THREE.OrbitControls(new THREE.PerspectiveCamera(), document.body)</script>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
        assertEquals(
            GuizangHtmlDeckValidator.RuntimeAsset.THREE,
            GuizangHtmlDeckValidator.runtimeAssetForUrl(GuizangHtmlDeckValidator.LOCAL_THREE_URL),
        )
        assertTrue(GuizangHtmlDeckValidator.rewriteRuntimeUrlsForArchive(html).contains("\"assets/three.min.js\""))

        val cdn = html.replace(
            GuizangHtmlDeckValidator.LOCAL_THREE_URL,
            "https://cdn.jsdelivr.net/npm/three@0.160.0/build/three.min.js",
        )
        assertFalse(GuizangHtmlDeckValidator.validateHtml(cdn).valid)
    }

    @Test
    fun normalizesCommonDeckShapeMistakesBeforeRuntime() {
        val orphanSlides = """
            <!DOCTYPE html>
            <html><body>
              <section class=slide data-animate="hero">One</section>
              <section class="slide dark">Two</section>
            </body></html>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(orphanSlides).valid)
        val normalized = GuizangHtmlDeckValidator.prepareRuntimeHtml(orphanSlides)
        assertTrue(normalized.contains("""<div id="deck">"""))
        assertEquals(2, Jsoup.parse(normalized).select("#deck > section.slide").size)

        val deckClass = """<main class="deck"><section class="slide">One</section></main>"""
        assertTrue(GuizangHtmlDeckValidator.prepareRuntimeHtml(deckClass).contains("id=\"deck\""))

        val revealStyle = """<div class="slides"><section>One</section><section>Two</section></div>"""
        assertTrue(GuizangHtmlDeckValidator.validateHtml(revealStyle).valid)
        val normalizedReveal = GuizangHtmlDeckValidator.prepareRuntimeHtml(revealStyle)
        assertTrue(normalizedReveal.contains("id=\"deck\""))
        assertTrue(normalizedReveal.contains("""<section class="slide">One</section>"""))
        assertTrue(normalizedReveal.contains("""<section class="slide">Two</section>"""))
    }

    @Test
    fun repairsDeckWithPlainSectionsIntoRuntimeVisibleSlides() {
        val html = """<div id="deck"><section>One</section><article class="dark">Two</article></div>"""

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
        val normalized = GuizangHtmlDeckValidator.prepareRuntimeHtml(html)

        assertTrue(normalized.contains("""<section class="slide">One</section>"""))
        assertTrue(normalized.contains("""<article class="dark slide">Two</article>"""))
    }

    @Test
    fun onlyRepairsDirectDeckChildrenAsSlides() {
        val html = """
            <div id="deck">
              <section>
                <section class="caption">Nested</section>
              </section>
            </div>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
        val normalized = GuizangHtmlDeckValidator.prepareRuntimeHtml(html)

        assertTrue(normalized.contains("""<section class="slide">"""))
        assertTrue(normalized.contains("""<section class="caption">Nested</section>"""))
        assertFalse(normalized.contains("class=\"caption slide\""))
    }

    @Test
    fun repairsSocialCardSetWithoutRenamingItsCssAnchor() {
        val html = """
            <div id="card-set">
              <section class="poster xhs">Card</section>
            </div>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
        val normalized = GuizangHtmlDeckValidator.prepareRuntimeHtml(html)

        assertTrue(Jsoup.parse(normalized).selectFirst("div#card-set[data-guizang-deck]") != null)
        assertTrue(normalized.contains("""<section class="poster xhs slide social-card">Card</section>"""))
    }

    @Test
    fun onlyRepairsDirectSocialCardChildrenAsSlides() {
        val html = """
            <div id="card-set">
              <section class="poster xhs">
                <article class="caption">Nested</article>
              </section>
            </div>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
        val normalized = GuizangHtmlDeckValidator.prepareRuntimeHtml(html)

        assertTrue(normalized.contains("""<section class="poster xhs slide social-card">"""))
        assertTrue(normalized.contains("""<article class="caption">Nested</article>"""))
        assertFalse(normalized.contains("class=\"caption slide social-card\""))
    }

    @Test
    fun wrapsMixedOrphanSlidesAndSocialCardsTogether() {
        val html = """
            <section class="slide">Intro</section>
            <section class="poster xhs">Card</section>
        """.trimIndent()

        assertTrue(GuizangHtmlDeckValidator.validateHtml(html).valid)
        val normalized = GuizangHtmlDeckValidator.prepareRuntimeHtml(html)

        assertTrue(normalized.contains("""<div id="deck">"""))
        assertTrue(normalized.contains("""<section class="slide">Intro</section>"""))
        assertTrue(normalized.contains("""<section class="poster xhs slide social-card">Card</section>"""))
    }

    @Test
    fun readablePagesUseNaturalFlowForSemanticFragmentsAndCompleteDocuments() {
        listOf(
            "<main><section>正文</section></main>",
            "<article><h1>项目进展</h1><p>第一次会议纪要</p></article>",
            "<section>简报</section>",
            "<!DOCTYPE html><html><body><div><h1>会议纪要</h1></div></body></html>",
        ).forEach { html ->
            val result = GuizangHtmlDeckValidator.validateHtml(html)
            assertTrue(result.reason, result.valid)
            assertEquals(GuizangHtmlDeckValidator.DocumentKind.PAGE, result.kind)
            val doc = Jsoup.parse(GuizangHtmlDeckValidator.prepareRuntimeHtml(html))
            assertTrue(doc.select("#deck, .slide").isEmpty())
            assertFalse(doc.selectFirst("#amber-mobile-base")!!.data().contains("scroll-snap-type"))
        }
        listOf("普通聊天文本", "<article></article>", "<!doctype html><title>只有标题</title>").forEach { empty ->
            assertFalse(GuizangHtmlDeckValidator.validateHtml(empty).valid)
        }
    }

    @Test
    fun deckAndPageShareOfflinePolicyAndViewportBeforeAuthoredStyles() {
        val head = """<head><meta name=viewport content="width=1024"><style>body { color: green; }</style></head>"""
        val article = "<article><p>正文</p></article>"
        val slides = """<div id="deck"><section class=slide>首页</section><section>结论</section></div>"""
        for (body in listOf(article, slides)) {
            val html = "<html>$head<body>$body</body></html>"
            for (prepared in listOf(
                GuizangHtmlDeckValidator.prepareRuntimeHtml(html),
                GuizangHtmlDeckValidator.rewriteRuntimeUrlsForArchive(html),
            )) {
                val doc = Jsoup.parse(prepared)
                val policy = doc.head().children().first()!!
                assertEquals("Content-Security-Policy", policy.attr("http-equiv"))
                assertTrue(policy.attr("content").contains("connect-src 'none'"))
                assertTrue(policy.attr("content").contains("img-src data:;"))
                val viewport = doc.head().select("meta[name=viewport]").single().attr("content")
                assertTrue(viewport.contains("width=device-width"))
                assertTrue(viewport.contains("viewport-fit=cover"))
                val styles = doc.head().select("style")
                assertTrue(styles.first()!!.data().contains("overflow-wrap: anywhere"))
                assertTrue(styles.first()!!.data().contains("safe-area-inset-top"))
                assertTrue(styles.last()!!.data().contains("body { color: green; }"))
                if (body == slides) {
                    assertEquals(GuizangHtmlDeckValidator.DocumentKind.SLIDES, GuizangHtmlDeckValidator.validateHtml(html).kind)
                    assertTrue(styles.first()!!.data().contains("scroll-snap-type: x"))
                    assertEquals(2, doc.select("#deck > .slide").size)
                }
            }
        }
    }

    @Test
    fun readingPagesHaveTheSameScriptAndNavigationRestrictionsAsDecks() {
        val prefix = "<article><h1>阅读简报</h1></article>"
        listOf(
            "<script src='https://example.org/runtime.js'></script>",
            "<iframe></iframe>",
            "<meta http-equiv='refresh' content='0'>",
            "<form action='/submit'></form>",
        ).forEach { blocked ->
            assertFalse(GuizangHtmlDeckValidator.validateHtml(prefix + blocked).valid)
        }
        assertTrue(GuizangHtmlDeckValidator.validateHtml(prefix +
            "<script src='${GuizangHtmlDeckValidator.LOCAL_LUCIDE_URL}'></script>").valid)
    }

    @Test
    fun keepsSecurityBlocksAfterRepairingDeckShape() {
        val unsafeFrame = """<div id="card-set"><section class="poster xhs"><iframe src="x"></iframe></section></div>"""
        val unsafeFetch = """<div id="deck"><section>One<script>fetch('/x')</script></section></div>"""
        val unsafeScript = """
            <div class="slides"><section>One</section></div>
            <script src="https://example.com/deck-runtime.js"></script>
        """.trimIndent()

        assertFalse(GuizangHtmlDeckValidator.validateHtml(unsafeFrame).valid)
        assertFalse(GuizangHtmlDeckValidator.validateHtml(unsafeFetch).valid)
        assertFalse(GuizangHtmlDeckValidator.validateHtml(unsafeScript).valid)
    }
}
