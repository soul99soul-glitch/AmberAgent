package app.amber.core.ai.generative

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Validator and runtime URL normalizer for the full-featured HTML deck path.
 *
 * This deliberately does not share the normal widget sanitizer: rich HTML decks need their
 * original scripts, canvas, WebGL, and Motion One runtime to stay visually faithful. The
 * boundary here is instead a dedicated fullscreen WebView with no native JS bridge, a small
 * known runtime allowlist, and network filtering in the WebViewClient.
 */
object GuizangHtmlDeckValidator {
    const val RENDERER = "full_html"
    const val LEGACY_RENDERER = "guizang_html"
    const val MAX_HTML_BYTES = 1_500_000
    const val LOCAL_RUNTIME_BASE = "https://amberagent.local/full-html/"
    const val LEGACY_LOCAL_RUNTIME_BASE = "https://amberagent.local/guizang/"
    const val LOCAL_MOTION_URL = "${LOCAL_RUNTIME_BASE}motion.min.js"
    const val LOCAL_LUCIDE_URL = "${LOCAL_RUNTIME_BASE}lucide.min.js"
    const val LOCAL_THREE_URL = "${LOCAL_RUNTIME_BASE}three.min.js"
    const val LEGACY_LOCAL_MOTION_URL = "${LEGACY_LOCAL_RUNTIME_BASE}motion.min.js"
    const val LEGACY_LOCAL_LUCIDE_URL = "${LEGACY_LOCAL_RUNTIME_BASE}lucide.min.js"
    const val LEGACY_LOCAL_THREE_URL = "${LEGACY_LOCAL_RUNTIME_BASE}three.min.js"
    const val MOTION_ASSET_PATH = "generative-libs/guizang/motion.min.js"
    const val LUCIDE_ASSET_PATH = "generative-libs/guizang/lucide.min.js"
    /** three.js core + OrbitControls as one classic script exposing `window.THREE`; rebuild with scripts/build-three-bundle.sh. */
    const val THREE_ASSET_PATH = "generative-libs/guizang/three.min.js"

    private val json = Json { ignoreUnknownKeys = true }

    data class DeckSpec(
        val html: String,
        val source: String? = null,
    )

    enum class DocumentKind { SLIDES, PAGE }

    data class ValidationResult(
        val valid: Boolean,
        val reason: String? = null,
        val kind: DocumentKind? = null,
    )

    enum class RuntimeAsset(
        val assetPath: String,
        val mimeType: String,
    ) {
        MOTION(MOTION_ASSET_PATH, "application/javascript"),
        LUCIDE(LUCIDE_ASSET_PATH, "application/javascript"),
        THREE(THREE_ASSET_PATH, "application/javascript"),
    }

    fun isRenderer(renderer: String?): Boolean {
        val lower = renderer?.lowercase() ?: return false
        return lower == RENDERER || lower == LEGACY_RENDERER
    }

    private const val DECK = "div#deck, main#deck, div.deck, main.deck, .slides, [data-deck], [data-guizang-deck]"
    private const val SOCIAL_DECK = "#card-set, .card-set, .poster-set, .social-card-set"
    private const val SLIDE = "section.slide, article.slide, div.slide, section[data-slide], article[data-slide], div[data-slide]"
    private const val POSTER = ".poster, .xhs, .social-card"
    private const val ORPHAN_POSTER = "section:is($POSTER), article:is($POSTER)"
    private val blockedPatterns = listOf(
        BlockedPattern(Regex("""file://""", RegexOption.IGNORE_CASE), "file:// is not allowed"),
        BlockedPattern(Regex("""content://""", RegexOption.IGNORE_CASE), "content:// is not allowed"),
        BlockedPattern(Regex("""intent://""", RegexOption.IGNORE_CASE), "intent:// is not allowed"),
        BlockedPattern(Regex("""android_asset://""", RegexOption.IGNORE_CASE), "android_asset:// is not allowed"),
        BlockedPattern(Regex("""\baddJavascriptInterface\b""", RegexOption.IGNORE_CASE), "native bridge access is not allowed"),
        BlockedPattern(Regex("""\bAmberWidget\b""", RegexOption.IGNORE_CASE), "AmberWidget bridge access is not allowed"),
        BlockedPattern(Regex("""\bwindow\.open\s*\(""", RegexOption.IGNORE_CASE), "popups are not allowed"),
        BlockedPattern(Regex("""\btarget\s*=\s*(['"])_blank\1""", RegexOption.IGNORE_CASE), "new windows are not allowed"),
        BlockedPattern(Regex("""<a\b[^>]*\bdownload(?:\s|=|>)""", RegexOption.IGNORE_CASE), "downloads are not allowed"),
        BlockedPattern(Regex("""<iframe\b|<object\b|<embed\b""", RegexOption.IGNORE_CASE), "embedded frames are not allowed"),
        BlockedPattern(Regex("""<form\b|<input\b[^>]*\btype\s*=\s*(['"])file\1""", RegexOption.IGNORE_CASE), "form/file input is not allowed"),
        BlockedPattern(Regex("""\bfetch\s*\(""", RegexOption.IGNORE_CASE), "network fetch is not allowed"),
        BlockedPattern(Regex("""\bXMLHttpRequest\b""", RegexOption.IGNORE_CASE), "XMLHttpRequest is not allowed"),
        BlockedPattern(Regex("""\bWebSocket\s*\(""", RegexOption.IGNORE_CASE), "WebSocket is not allowed"),
        BlockedPattern(Regex("""\bEventSource\s*\(""", RegexOption.IGNORE_CASE), "EventSource is not allowed"),
        BlockedPattern(Regex("""\b(?:webkit)?RTCPeerConnection\b|\bsendBeacon\s*\(""", RegexOption.IGNORE_CASE), "outbound communication is not allowed"),
        BlockedPattern(Regex("""\bnavigator\.serviceWorker\b""", RegexOption.IGNORE_CASE), "service workers are not allowed"),
        BlockedPattern(Regex("""\bnavigator\.geolocation\b""", RegexOption.IGNORE_CASE), "geolocation is not allowed"),
        BlockedPattern(Regex("""\bgetUserMedia\s*\(""", RegexOption.IGNORE_CASE), "camera/microphone access is not allowed"),
        BlockedPattern(Regex("""\bNotification\.requestPermission\b""", RegexOption.IGNORE_CASE), "notifications are not allowed"),
        BlockedPattern(Regex("""\bmodulepreload\b""", RegexOption.IGNORE_CASE), "module preloads are not allowed"),
    )

    private val dynamicImportRegex = Regex(
        """\bimport\s*\(\s*(['"])(.*?)\1\s*\)""",
        RegexOption.IGNORE_CASE,
    )
    private val moduleFromRegex = Regex(
        """\bfrom\s*(['"])(.*?)\1""",
        RegexOption.IGNORE_CASE,
    )

    private data class BlockedPattern(
        val regex: Regex,
        val reason: String,
    )

    fun normalizeSpecJson(specJson: String): DeckSpec? {
        val obj = runCatching { json.parseToJsonElement(specJson) as? JsonObject }.getOrNull()
            ?: return null
        val html = obj.stringOrNull("html")
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return DeckSpec(
            html = html,
            source = obj.stringOrNull("source"),
        )
    }

    fun validateSpecJson(specJson: String): ValidationResult {
        val spec = normalizeSpecJson(specJson) ?: return ValidationResult(false, "expected spec.html")
        return validateDeck(spec)
    }

    fun validateDeck(spec: DeckSpec): ValidationResult = validateHtml(spec.html)

    fun validateHtml(html: String): ValidationResult {
        if (html.toByteArray(Charsets.UTF_8).size > MAX_HTML_BYTES) {
            return ValidationResult(false, "html too large: max ${MAX_HTML_BYTES / 1000}KB")
        }
        blockedPatterns.firstOrNull { it.regex.containsMatchIn(html) }?.let {
            return ValidationResult(false, it.reason)
        }
        val rewritten = rewriteRuntimeUrls(html)
        val doc = parseDocument(rewritten)
        val blockedElement = doc.selectFirst(
            "base, meta[http-equiv=refresh], iframe, frame, object, embed, form, link[rel~=\\b(dns-prefetch|preconnect)\\b]"
        )
        if (blockedElement != null) {
            return ValidationResult(false, "external navigation and embedded contexts are not allowed")
        }
        for (script in doc.select("script[src]")) {
            if (runtimeAssetForUrl(script.attr("src")) == null) {
                return ValidationResult(false, "external script is not an allowed full_html runtime asset")
            }
        }
        val imports = validateExternalScripts(rewritten)
        if (!imports.valid) return imports
        val kind = classifyDocument(doc) ?: return ValidationResult(false, "expected slides or readable HTML content")
        return ValidationResult(true, kind = kind)
    }

    fun prepareRuntimeHtml(html: String): String = prepareDocument(rewriteRuntimeUrls(html), archive = false)

    fun rewriteRuntimeUrls(html: String): String =
        rewriteRuntimeUrls(html, LOCAL_MOTION_URL, LOCAL_LUCIDE_URL, LOCAL_THREE_URL)

    fun rewriteRuntimeUrlsForArchive(html: String): String =
        prepareDocument(rewriteRuntimeUrls(html, "assets/motion.min.js", "assets/lucide.min.js", "assets/three.min.js"), archive = true)

    fun runtimeAssetForUrl(url: String): RuntimeAsset? {
        val normalized = rewriteRuntimeUrls(url.trim())
        if (isKnownMotionUrl(normalized)) return RuntimeAsset.MOTION
        if (isKnownLucideUrl(normalized)) return RuntimeAsset.LUCIDE
        if (isKnownThreeUrl(normalized)) return RuntimeAsset.THREE
        return null
    }

    private fun rewriteRuntimeUrls(
        html: String,
        motionUrl: String,
        lucideUrl: String,
        threeUrl: String,
    ): String =
        html
            .replace(
                Regex(
                    """https://unpkg\.com/lucide(?:@[^/"'`\s<>]+)?(?:/dist/umd/lucide(?:\.min)?\.js)?""",
                    RegexOption.IGNORE_CASE,
                ),
                lucideUrl,
            )
            .replace(
                Regex(
                    """https://cdn\.jsdelivr\.net/npm/lucide(?:@[^/"'`\s<>]+)?(?:/dist/umd/lucide(?:\.min)?\.js)?""",
                    RegexOption.IGNORE_CASE,
                ),
                lucideUrl,
            )
            .replace(
                Regex(
                    """https://cdn\.jsdelivr\.net/npm/motion(?:@[^/"'`\s<>]+)?/\+esm""",
                    RegexOption.IGNORE_CASE,
                ),
                motionUrl,
            )
            .replace(
                Regex(
                    """https://unpkg\.com/motion(?:@[^/"'`\s<>]+)?(?:/\+esm)?""",
                    RegexOption.IGNORE_CASE,
                ),
                motionUrl,
            )
            .replace(
                Regex("""(?<=['"])(?:\./)?assets/motion\.min\.js(?=['"])""", RegexOption.IGNORE_CASE),
                motionUrl,
            )
            .replace(
                Regex("""(?<=['"])(?:\./)?assets/lucide\.min\.js(?=['"])""", RegexOption.IGNORE_CASE),
                lucideUrl,
            )
            .replace(LOCAL_MOTION_URL, motionUrl, ignoreCase = true)
            .replace(LEGACY_LOCAL_MOTION_URL, motionUrl, ignoreCase = true)
            .replace(LOCAL_LUCIDE_URL, lucideUrl, ignoreCase = true)
            .replace(LEGACY_LOCAL_LUCIDE_URL, lucideUrl, ignoreCase = true)
            .replace(
                Regex("""(?<=['"])(?:\./)?assets/three\.min\.js(?=['"])""", RegexOption.IGNORE_CASE),
                threeUrl,
            )
            .replace(LOCAL_THREE_URL, threeUrl, ignoreCase = true)
            .replace(LEGACY_LOCAL_THREE_URL, threeUrl, ignoreCase = true)

    private fun parseDocument(html: String): Document {
        val doc = Jsoup.parse(html)
        doc.outputSettings().prettyPrint(false)
        val body = doc.body()
        // Keep existing presentation styles and scripting anchors, including the social-card templates.
        body.select(SOCIAL_DECK).forEach { container ->
            container.attr("data-guizang-deck", "")
            container.children().asSequence().filter { it.`is`("section, article, $POSTER, .wide, .square") }
                .forEach { it.addClass("slide").addClass("social-card") }
        }
        body.select(DECK).forEach { container ->
            if (!container.hasAttr("id")) container.attr("id", "deck")
            container.children().asSequence().filter { it.`is`("section, article") }.forEach { it.addClass("slide") }
        }
        val orphans = body.select("$SLIDE, $ORPHAN_POSTER").filterTo(mutableListOf()) { page ->
            page.parent()?.closest("$DECK, $SLIDE, $ORPHAN_POSTER") == null
        }
        if (orphans.isNotEmpty()) {
            val container = Element("div").attr("id", "deck")
            orphans.first().before(container)
            orphans.forEach { page ->
                if (page.`is`(POSTER)) page.addClass("slide").addClass("social-card")
                container.appendChild(page)
            }
        }
        return doc
    }

    private fun classifyDocument(doc: Document): DocumentKind? {
        val body = doc.body()
        if (body.selectFirst(SLIDE) != null) return DocumentKind.SLIDES
        if (body.selectFirst("main, article, section") == null && !doc.documentType()?.name().equals("html", ignoreCase = true)) return null
        return if (body.hasText() || body.selectFirst("img[src], svg, canvas, table") != null) DocumentKind.PAGE else null
    }

    private fun prepareDocument(html: String, archive: Boolean): String {
        val doc = parseDocument(html)
        val slides = classifyDocument(doc) == DocumentKind.SLIDES
        val head = doc.head()
        head.select("meta[name=viewport], meta#amber-offline-policy, style#amber-mobile-base").remove()
        val css = MOBILE_CSS + if (slides) SLIDES_CSS else READING_CSS
        head.prependElement("style").attr("id", "amber-mobile-base").appendChild(DataNode(css))
        head.prependElement("meta").attr("name", "viewport")
            .attr("content", "width=device-width, initial-scale=1, viewport-fit=cover")
        // The policy must precede authored scripts and resource hints. The WebView also denies all
        // non-bundled requests. ZIPs use relative asset URLs and retain this policy outside the app.
        val scripts = if (archive) "'self'" else "$LOCAL_MOTION_URL $LOCAL_LUCIDE_URL $LOCAL_THREE_URL"
        val fonts = if (archive) "data:" else "data: https://amberagent.local/builtin-fonts/"
        head.prependElement("meta").attr("id", "amber-offline-policy").attr("http-equiv", "Content-Security-Policy").attr(
            "content", "default-src 'none'; script-src 'unsafe-inline' $scripts; style-src 'unsafe-inline'; " +
                "img-src data:; font-src $fonts; media-src data:; connect-src 'none'; form-action 'none'; base-uri 'none'; worker-src 'none'"
        )
        return doc.outerHtml()
    }

    private val MOBILE_CSS = """
        :where(*, *::before, *::after) { box-sizing: border-box; }
        :where(html) { -webkit-text-size-adjust: 100%; overflow-x: clip; }
        :where(body) { margin: 0; overflow-wrap: anywhere; font-family: system-ui, sans-serif; background: #faf6ec; color: #30291f; }
        :where(img, svg, video) { max-width: 100%; height: auto; }
        :where(pre) { white-space: pre-wrap; }
    """.trimIndent()

    private val READING_CSS = """
        :where(body) {
            line-height: 1.75; font-size: clamp(1rem, 0.95rem + 0.6vw, 1.2rem);
            max-width: 76ch; margin-inline: auto;
            padding: max(1.5rem, env(safe-area-inset-top)) max(1.25rem, env(safe-area-inset-right))
                     max(2.5rem, env(safe-area-inset-bottom)) max(1.25rem, env(safe-area-inset-left));
        }
        :where(h1, h2, h3) { line-height: 1.28; text-wrap: balance; }
        :where(h1) { font-size: clamp(1.8rem, 6vw, 3rem); }
        :where(blockquote, .card) { margin-inline: 0; padding: .65em 1em; background: #f2ebdd; border-radius: .5em; }
        :where(blockquote) { border-inline-start: .2em solid #b18050; }
        :where(table) { display: block; max-width: 100%; overflow-x: auto; border-collapse: collapse; }
        :where(th, td) { text-align: start; vertical-align: top; padding: .45em .65em; border-bottom: 1px solid #d8cbb7; }
    """.trimIndent()

    private val SLIDES_CSS = """
        :where(body) { overflow-x: clip; }
        :where(#deck, .deck, .slides, [data-guizang-deck], [data-deck]) {
            display: flex; width: 100%; height: 100vh; height: 100dvh; overflow-x: auto; scroll-snap-type: x mandatory;
        }
        :where(.slide, [data-slide]) {
            flex: 0 0 100vw; min-width: 0; height: 100%; overflow-y: auto; scroll-snap-align: start;
            padding: max(1rem, env(safe-area-inset-top)) max(1rem, env(safe-area-inset-right))
                     max(4.5rem, env(safe-area-inset-bottom)) max(1rem, env(safe-area-inset-left));
        }
    """.trimIndent()

    private fun validateExternalScripts(html: String): ValidationResult {
        dynamicImportRegex.findAll(html).forEach { match ->
            val url = match.groupValues[2]
            if (looksLikeExternalScriptReference(url) && runtimeAssetForUrl(url) == null) {
                return ValidationResult(false, "dynamic import is not an allowed full_html runtime asset: ${url.take(80)}")
            }
        }
        moduleFromRegex.findAll(html).forEach { match ->
            val url = match.groupValues[2]
            if (looksLikeExternalScriptReference(url) && runtimeAssetForUrl(url) == null) {
                return ValidationResult(false, "module import is not an allowed full_html runtime asset: ${url.take(80)}")
            }
        }
        return ValidationResult(true)
    }

    private fun looksLikeExternalScriptReference(value: String): Boolean {
        val lower = value.lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.endsWith(".js") ||
            lower.endsWith(".mjs") ||
            lower.contains("/+esm")
    }

    private fun isKnownMotionUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower == LOCAL_MOTION_URL ||
            lower == LEGACY_LOCAL_MOTION_URL ||
            lower == "./assets/motion.min.js" ||
            lower == "assets/motion.min.js"
    }

    private fun isKnownLucideUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower == LOCAL_LUCIDE_URL ||
            lower == LEGACY_LOCAL_LUCIDE_URL ||
            lower == "./assets/lucide.min.js" ||
            lower == "assets/lucide.min.js"
    }

    private fun isKnownThreeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower == LOCAL_THREE_URL ||
            lower == LEGACY_LOCAL_THREE_URL ||
            lower == "./assets/three.min.js" ||
            lower == "assets/three.min.js"
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
