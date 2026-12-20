package app.amber.feature.ui.components.message

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature
import app.amber.core.ai.generative.GenUiSurfaceSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import app.amber.core.ai.generative.GuizangHtmlDeckValidator
import java.io.ByteArrayInputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Unified Live theme CSS tokens synced without reloading the WebView.
 */
data class GenUiLiveThemeTokens(
    val isDark: Boolean,
    val bg: String,
    val fg: String,
    val surface: String,
    val sub: String,
    val muted: String,
    val primary: String,
    val primaryInk: String,
    val border: String,
    val borderStrong: String,
    val radiusSm: String = "8px",
    val radiusMd: String = "12px",
    val radiusLg: String = "16px",
    val fontSans: String = "system-ui, -apple-system, 'PingFang SC', 'Noto Sans SC', sans-serif",
    val fontMono: String = "ui-monospace, 'SFMono-Regular', Menlo, monospace",
    val fontSizeBody: String = "14px",
) {
    val colorScheme: String get() = if (isDark) "dark" else "light"

    val themeSignature: String
        get() = "$colorScheme|$bg|$fg|$surface|$sub|$muted|$primary|$primaryInk|$border"

    fun initialStyleBlock(): String = """
        <style id="amber-live-host-theme">
        :root, :root[data-theme="$colorScheme"] {
          color-scheme: $colorScheme;
          --bg: $bg;
          --fg: $fg;
          --surface: $surface;
          --sub: $sub;
          --muted: $muted;
          --primary: $primary;
          --primary-ink: $primaryInk;
          --border: $border;
          --border-strong: $borderStrong;
          --radius-sm: $radiusSm;
          --radius-md: $radiusMd;
          --radius-lg: $radiusLg;
          --font-sans: $fontSans;
          --font-mono: $fontMono;
          --font-size-body: $fontSizeBody;
          --amber-paper: $bg;
          --amber-ink: $fg;
          --amber-card: $surface;
          --amber-accent: $primary;
          --amber-accent-ink: $primaryInk;
          --amber-hairline: $border;
        }
        html, body {
          margin: 0;
          padding: 0;
          background: transparent;
          color: var(--fg);
          font-family: var(--font-sans);
          font-size: var(--font-size-body);
          -webkit-font-smoothing: antialiased;
          overflow-x: hidden;
        }
        body[data-amber-display-mode="inline"],
        body[data-amber-display-mode="inline"] input[type="range"],
        body[data-amber-display-mode="inline"] [data-amber-horizontal-drag] {
          touch-action: pan-y;
        }
        body[data-amber-display-mode="fullscreen"] {
          touch-action: none;
        }
        </style>
    """.trimIndent()

    fun tokenMap(): Map<String, String> = linkedMapOf(
        "theme" to colorScheme,
        "isDark" to if (isDark) "true" else "false",
        "--bg" to bg,
        "--fg" to fg,
        "--surface" to surface,
        "--sub" to sub,
        "--muted" to muted,
        "--primary" to primary,
        "--primary-ink" to primaryInk,
        "--border" to border,
        "--border-strong" to borderStrong,
        "--radius-sm" to radiusSm,
        "--radius-md" to radiusMd,
        "--radius-lg" to radiusLg,
        "--font-sans" to fontSans,
        "--font-mono" to fontMono,
        "--font-size-body" to fontSizeBody,
        "--amber-paper" to bg,
        "--amber-ink" to fg,
        "--amber-card" to surface,
        "--amber-accent" to primary,
        "--amber-accent-ink" to primaryInk,
        "--amber-hairline" to border,
    )

    companion object {
        fun defaultFor(isDark: Boolean): GenUiLiveThemeTokens = if (isDark) {
            GenUiLiveThemeTokens(
                isDark = true,
                bg = "#161512",
                fg = "#F0EDE6",
                surface = "#1E1C18",
                sub = "#1B1916",
                muted = "#9E998E",
                primary = "#DAA972",
                primaryInk = "#ECCB9E",
                border = "rgba(255,248,235,0.10)",
                borderStrong = "rgba(255,248,235,0.18)",
            )
        } else {
            GenUiLiveThemeTokens(
                isDark = false,
                bg = "#FAF8F3",
                fg = "#191815",
                surface = "#FFFFFF",
                sub = "#F3F0E8",
                muted = "#68645C",
                primary = "#A65E26",
                primaryInk = "#784012",
                border = "rgba(25,24,21,0.09)",
                borderStrong = "rgba(25,24,21,0.16)",
            )
        }
    }
}

data class GenUiLivePreparedDocument(
    val docId: String,
    val documentUrl: String,
    val html: String,
    val nonce: String,
    val contentSecurityPolicy: String,
    val responseHeaders: Map<String, String>,
    val declaredRuntimes: List<String>,
    val media: Map<String, GenUiLocalImage> = emptyMap(),
)

data class GenUiLiveValidationOutcome(
    val valid: Boolean,
    val reason: String? = null,
    val prepared: GenUiLivePreparedDocument? = null,
)

/**
 * Strict zero-network offline sandbox for GenUI 2.0 Live widgets on Android.
 *
 * Uses AndroidX `WebViewAssetLoader` scoped to an isolated host (`live.amberagent.local`) serving
 * ONLY the registered document, its declared runtimes and its granted local images,
 * with strict intersecting CSP response headers + per-document cryptographic nonce + `blockNetworkLoads = true`.
 */
object GenUiLiveSandbox {
    const val LIVE_DOMAIN: String = "live.amberagent.local"
    const val LIVE_ORIGIN: String = "https://$LIVE_DOMAIN"
    const val LIVE_RUNTIME_BASE: String = "$LIVE_ORIGIN/runtime/"
    const val LIVE_DOC_PREFIX: String = "/doc/"
    const val LIVE_RUNTIME_PREFIX: String = "/runtime/"
    const val LIVE_MEDIA_PREFIX = "/media/"
    private val mediaPath = Regex("/media/[a-zA-Z0-9_-]{22}")
    private val mediaAttribute = Regex("""\bdata-media-ref\s*=\s*(["'])(image[1-9][0-9]*)\1""")
    private val kitCss by lazy {
        requireNotNull(javaClass.getResourceAsStream("/amber-live-kit.css")).bufferedReader().use { it.readText() }
    }
    const val MAX_LIVE_BYTES: Int = 64 * 1024
    const val DEFAULT_MAX_LIVE_CHARS: Int = app.amber.core.ai.generative.GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS
    const val NONCE_LENGTH: Int = 22

    fun supportsMessageChannel(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

    private val secureRandom = SecureRandom()
    private val runtimeAssetPaths: Map<String, String> = mapOf(
        "vchart" to "generative-libs/vchart.min.js",
        "three" to GuizangHtmlDeckValidator.THREE_ASSET_PATH,
        "motion" to GuizangHtmlDeckValidator.MOTION_ASSET_PATH,
        "lucide" to GuizangHtmlDeckValidator.LUCIDE_ASSET_PATH,
    )

    private val activeDocuments = ConcurrentHashMap<String, GenUiLivePreparedDocument>()

    const val SCRIPT_SOURCE_POLICY: String = "script-src 'unsafe-inline' $LIVE_RUNTIME_BASE"

    fun contentSecurityPolicy(nonce: String): String =
        "default-src 'none'; script-src 'nonce-$nonce' $LIVE_RUNTIME_BASE; style-src 'unsafe-inline'; " +
            "img-src data: $LIVE_ORIGIN$LIVE_MEDIA_PREFIX; font-src data:; connect-src 'none'; frame-src 'none'; worker-src 'none'; " +
            "object-src 'none'; base-uri 'none'; form-action 'none'"

    fun responseHeaders(nonce: String): Map<String, String> = linkedMapOf(
        "Content-Type" to "text/html; charset=utf-8",
        "Content-Security-Policy" to "${contentSecurityPolicy(nonce)}; sandbox allow-scripts; webrtc 'block', $SCRIPT_SOURCE_POLICY",
        "X-DNS-Prefetch-Control" to "off",
        "Cache-Control" to "no-store",
    )

    fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun registerDocument(doc: GenUiLivePreparedDocument) {
        activeDocuments[doc.docId] = doc
    }

    fun unregisterDocument(docId: String) {
        activeDocuments.remove(docId)
    }

    fun runtimeAssetPath(name: String): String? = runtimeAssetPaths[name.lowercase()]

    fun runtimeFileNameToKey(fileName: String): String? = when (fileName.lowercase()) {
        "vchart.min.js" -> "vchart"
        "three.min.js" -> "three"
        "motion.min.js" -> "motion"
        "lucide.min.js" -> "lucide"
        else -> null
    }

    /**
     * Builds an AndroidX `WebViewAssetLoader` strictly locked to `live.amberagent.local`:
     * - `/doc/<docId>.html` -> exact active prepared document with CSP + `sandbox allow-scripts` + `X-DNS-Prefetch-Control: off`
     * - `/runtime/{three,motion,lucide,vchart}.min.js` -> bundled app assets only
     * - Anything else -> explicit HTTP 403 empty response (never falls back to network).
     */
    fun createAssetLoader(
        context: Context,
        allowedDocId: () -> String?,
        assetOpener: (String) -> ByteArray? = { assetPath ->
            runCatching { context.assets.open(assetPath).use { it.readBytes() } }.getOrNull()
        },
    ): WebViewAssetLoader = WebViewAssetLoader.Builder()
        .setDomain(LIVE_DOMAIN)
        .setHttpAllowed(false)
        .addPathHandler(LIVE_DOC_PREFIX) { path ->
            val clean = path.trimStart('/')
            val docId = clean.removeSuffix(".html")
            val activeId = allowedDocId()
            if (activeId == null || docId != activeId || !clean.endsWith(".html")) {
                return@addPathHandler forbiddenResponse("Document not authorized")
            }
            val doc = activeDocuments[docId] ?: return@addPathHandler forbiddenResponse("Document expired")
            WebResourceResponse(
                "text/html",
                "utf-8",
                200,
                "OK",
                doc.responseHeaders,
                ByteArrayInputStream(doc.html.toByteArray(Charsets.UTF_8)),
            )
        }
        .addPathHandler(LIVE_MEDIA_PREFIX) { token ->
            val image = allowedDocId()?.let(activeDocuments::get)?.media?.get(token)
                ?: return@addPathHandler forbiddenResponse("Media not authorized")
            val stream = runCatching {
                require(image.file.canonicalFile == image.file && image.file.isFile)
                image.file.inputStream()
            }.getOrNull() ?: return@addPathHandler forbiddenResponse("Media expired")
            WebResourceResponse(image.mime, null, 200, "OK", mapOf(
                "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store",
            ), stream)
        }
        .addPathHandler(LIVE_RUNTIME_PREFIX) { path ->
            val key = runtimeFileNameToKey(path.trimStart('/'))
                ?: return@addPathHandler forbiddenResponse("Runtime not allowed")
            val doc = allowedDocId()?.let(activeDocuments::get)
            if (doc == null || key !in doc.declaredRuntimes) {
                return@addPathHandler forbiddenResponse("Runtime not authorized for this document")
            }
            val assetPath = runtimeAssetPath(key) ?: return@addPathHandler forbiddenResponse("Runtime not mapped")
            val bytes = assetOpener(assetPath) ?: return@addPathHandler forbiddenResponse("Runtime missing")
            WebResourceResponse(
                "application/javascript",
                "utf-8",
                200,
                "OK",
                mapOf(
                    "Content-Type" to "application/javascript; charset=utf-8",
                    // The sandbox has an opaque origin, including for local ES module imports.
                    "Access-Control-Allow-Origin" to "null",
                    "X-Content-Type-Options" to "nosniff",
                    "Cache-Control" to "no-store",
                ),
                ByteArrayInputStream(bytes),
            )
        }
        .build()

    /**
     * Handles `WebViewClient.shouldInterceptRequest`. Any request outside `live.amberagent.local`
     * or unhandled by [assetLoader] returns an explicit 403 empty response (never `null`, ensuring
     * zero outbound network attempts even if a script attempts dynamic URL construction).
     */
    fun interceptRequest(
        assetLoader: WebViewAssetLoader,
        request: WebResourceRequest?,
    ): WebResourceResponse {
        val uri = request?.url ?: return forbiddenResponse("Missing request URL")
        if (request.isRedirect || request.method != "GET" || uri.encodedQuery != null || uri.fragment != null || !isControlledLiveUri(uri) ||
            (request.isForMainFrame && !uri.path.orEmpty().startsWith(LIVE_DOC_PREFIX)) ||
            (!request.isForMainFrame && !uri.encodedPath.orEmpty().startsWith(LIVE_RUNTIME_PREFIX) &&
                !mediaPath.matches(uri.encodedPath.orEmpty()))
        ) {
            return forbiddenResponse("External requests are blocked in offline Live sandbox")
        }
        return assetLoader.shouldInterceptRequest(uri)
            ?: forbiddenResponse("Resource not in offline Live allowlist")
    }

    fun isControlledLiveUri(uri: Uri?): Boolean {
        if (uri == null) return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.encodedAuthority == LIVE_DOMAIN
    }

    fun forbiddenResponse(reason: String = "Blocked"): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        mapOf("X-Amber-Blocked" to reason),
        ByteArrayInputStream(ByteArray(0)),
    )

    /**
     * Second-layer validation and offline document assembly matching `GenUILiveSandbox.swift`.
     */
    fun prepareInlineDocument(
        rawHtml: String,
        runtimes: List<String>,
        theme: GenUiLiveThemeTokens,
        displayMode: String = "inline",
        channelToken: String,
        maxChars: Int = DEFAULT_MAX_LIVE_CHARS,
        media: Map<String, GenUiLocalImage> = emptyMap(),
        assetAvailable: (String) -> Boolean = { true },
    ): GenUiLiveValidationOutcome {
        val trimmed = rawHtml.trim()
        if (trimmed.isEmpty()) {
            return GenUiLiveValidationOutcome(valid = false, reason = "empty live html")
        }
        val effectiveMaxChars = maxChars.coerceIn(1_000, MAX_LIVE_BYTES)
        if (trimmed.length > effectiveMaxChars) {
            return GenUiLiveValidationOutcome(
                valid = false,
                reason = "live html exceeds maxWidgetCodeChars ($effectiveMaxChars)",
            )
        }
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_LIVE_BYTES) {
            return GenUiLiveValidationOutcome(valid = false, reason = "live html exceeds 64 KiB cap")
        }

        if (runtimes.any { runtimeAssetPath(it.trim()) == null }) {
            return GenUiLiveValidationOutcome(valid = false, reason = "unsupported runtime")
        }
        val normalizedRuntimes = normalizeRuntimes(runtimes)
        val rewritten = rewriteAllowedLocalRuntimeUrls(trimmed)
        validateOfflineContent(rewritten, normalizedRuntimes, assetAvailable)?.let { reason ->
            return GenUiLiveValidationOutcome(valid = false, reason = reason)
        }

        val nonce = generateNonce()
        val csp = contentSecurityPolicy(nonce)
        val headers = responseHeaders(nonce)
        val docId = generateNonce()
        val docUrl = "$LIVE_ORIGIN$LIVE_DOC_PREFIX$docId.html"

        val granted = mutableMapOf<String, GenUiLocalImage>()
        val localized = mediaAttribute.replace(rewritten) { match ->
            val image = media[match.groupValues[2]] ?: return@replace ""
            val token = generateNonce()
            granted[token] = image
            """src="$LIVE_ORIGIN$LIVE_MEDIA_PREFIX$token" """
        }
        val noncedHtml = injectNonceIntoScripts(localized, nonce)
        val runtimeTags = buildMissingRuntimeScriptTags(noncedHtml, normalizedRuntimes, nonce)
        val cspMeta = """<meta http-equiv="Content-Security-Policy" content="${escapeAttr(csp)}">"""
        val scriptSourceMeta = """<meta http-equiv="Content-Security-Policy" content="${escapeAttr(SCRIPT_SOURCE_POLICY)}">"""
        val viewportMeta = """<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">"""
        val hardenScript = buildNetworkHardeningScript(nonce)
        val themeStyle = theme.initialStyleBlock()
        val pageBootstrap = GenUiMcpAppsBridgeScript.pageWorldBootstrapHtml(
            nonce = nonce,
            channelToken = channelToken,
            displayMode = displayMode,
        )

        val headInjection = buildString {
            appendLine(cspMeta)
            appendLine(scriptSourceMeta)
            appendLine(viewportMeta)
            appendLine(hardenScript)
            appendLine(themeStyle)
            appendLine("""<style id="amber-live-kit">$kitCss</style>""")
            appendLine(pageBootstrap)
            if (runtimeTags.isNotEmpty()) appendLine(runtimeTags)
        }.trimEnd()

        val assembled = assembleFullDocument(noncedHtml, headInjection)
        return GenUiLiveValidationOutcome(
            valid = true,
            prepared = GenUiLivePreparedDocument(
                docId = docId,
                documentUrl = docUrl,
                html = assembled,
                nonce = nonce,
                contentSecurityPolicy = csp,
                responseHeaders = headers,
                declaredRuntimes = normalizedRuntimes,
                media = granted,
            ),
        )
    }

    fun validateInlineSnapshot(snapshot: GenUiSurfaceSnapshot, assetAvailable: (String) -> Boolean): String? {
        val live = snapshot.live ?: return "missing live document"
        val html = (live["html"] as? JsonPrimitive)?.content ?: return "missing live HTML"
        val runtimes = (live["runtime"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        return validateOfflineContent(rewriteAllowedLocalRuntimeUrls(html), runtimes, assetAvailable)
    }

    private fun validateOfflineContent(
        rewrittenHtml: String,
        runtimes: List<String>,
        assetAvailable: (String) -> Boolean,
    ): String? {
        for (runtime in runtimes) {
            val path = runtimeAssetPath(runtime)
            if (path == null || !assetAvailable(path)) return "missing bundled offline runtime: $runtime"
        }
        for ((regex, reason) in BLOCKED_PATTERNS) {
            if (regex.containsMatchIn(rewrittenHtml)) return reason
        }
        if (RESIDUAL_REMOTE_URL_REGEX.containsMatchIn(rewrittenHtml)) {
            return "external network URL is not allowed in offline live widget"
        }
        for (name in runtimeAssetPaths.keys) {
            if ("$LIVE_RUNTIME_BASE$name.min.js" in rewrittenHtml && name !in runtimes) return "undeclared runtime: $name"
        }
        return validateScriptsAndImports(rewrittenHtml, assetAvailable)
    }

    private fun buildNetworkHardeningScript(nonce: String): String = """
        <script nonce="$nonce">
        (function() {
          'use strict';
          var disabled = { value: undefined, writable: false, configurable: false };
          function disableProp(target, name) {
            if (!target) return;
            try {
              for (var owner = Object.getPrototypeOf(target); owner; owner = Object.getPrototypeOf(owner)) {
                if (Object.getOwnPropertyDescriptor(owner, name)) {
                  try { Object.defineProperty(owner, name, disabled); } catch (_) {}
                }
              }
              Object.defineProperty(target, name, disabled);
            } catch (_) {}
          }
          ['RTCPeerConnection', 'webkitRTCPeerConnection', 'RTCDataChannel', 'EventSource', 'fetch', 'XMLHttpRequest', 'WebSocket'].forEach(function(n) {
            disableProp(window, n);
          });
          if (typeof navigator !== 'undefined') {
            disableProp(navigator, 'sendBeacon');
            disableProp(navigator, 'serviceWorker');
          }
        })();
        </script>
    """.trimIndent()

    private fun normalizeRuntimes(runtimes: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        for (raw in runtimes) {
            val clean = raw.trim().lowercase()
            if (clean in runtimeAssetPaths) seen.add(clean)
        }
        return seen.toList()
    }

    internal fun rewriteAllowedLocalRuntimeUrls(html: String): String {
        var out = html
        for (name in runtimeAssetPaths.keys) {
            val target = "$LIVE_RUNTIME_BASE$name.min.js"
            out = out
                .replace("amber-full-html://runtime/$name.min.js", target, ignoreCase = true)
                .replace("https://amberagent.local/full-html/$name.min.js", target, ignoreCase = true)
                .replace("https://amberagent.local/guizang/$name.min.js", target, ignoreCase = true)
        }
        return out
    }

    private fun validateScriptsAndImports(html: String, assetAvailable: (String) -> Boolean): String? {
        for (match in SCRIPT_SRC_REGEX.findAll(html)) {
            val url = (1..3).firstNotNullOfOrNull { idx -> match.groups[idx]?.value?.takeIf { it.isNotEmpty() } }.orEmpty()
            val runtimeKey = allowedRuntimeKeyForUrl(url)
                ?: return "external script src is not an allowed local runtime: ${url.take(64)}"
            val assetPath = runtimeAssetPath(runtimeKey)
            if (assetPath == null || !assetAvailable(assetPath)) {
                return "missing bundled offline runtime: $runtimeKey"
            }
        }
        for (regex in listOf(DYNAMIC_IMPORT_REGEX, MODULE_FROM_REGEX)) {
            for (match in regex.findAll(html)) {
                val specifier = match.groupValues[2]
                val runtimeKey = allowedRuntimeKeyForUrl(specifier)
                    ?: return "module import is not an allowed local runtime: ${specifier.take(64)}"
                val assetPath = runtimeAssetPath(runtimeKey)
                if (assetPath == null || !assetAvailable(assetPath)) {
                    return "missing bundled offline runtime: $runtimeKey"
                }
            }
        }
        return null
    }

    private fun allowedRuntimeKeyForUrl(url: String): String? {
        val trimmed = url.trim().lowercase()
        if (!trimmed.startsWith(LIVE_RUNTIME_BASE.lowercase())) return null
        val fileName = trimmed.removePrefix(LIVE_RUNTIME_BASE.lowercase())
        return runtimeFileNameToKey(fileName)
    }

    private fun injectNonceIntoScripts(html: String, nonce: String): String =
        SCRIPT_OPEN_TAG_REGEX.replace(html) { match ->
            var tag = match.value
            tag = NONCE_ATTR_REGEX.replace(tag, "")
            val closeIdx = tag.lastIndexOf('>')
            if (closeIdx < 0) tag else "${tag.substring(0, closeIdx)} nonce=\"$nonce\">"
        }

    private fun buildMissingRuntimeScriptTags(html: String, runtimes: List<String>, nonce: String): String =
        runtimes.mapNotNull { rt ->
            if (rt == "motion") return@mapNotNull null // Motion is ESM
            val url = "$LIVE_RUNTIME_BASE$rt.min.js"
            if (url in html) null else """<script nonce="$nonce" src="$url"></script>"""
        }.joinToString("\n")

    // Chromium creates the head for these leading tokens. This puts the host scripts before
    // widget markup even if the widget supplies its own HTML/head, comments or a fragment.
    private fun assembleFullDocument(html: String, headInjection: String): String =
        "<!DOCTYPE html>\n$headInjection\n$html"

    private fun escapeAttr(value: String): String =
        value.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private val RESIDUAL_REMOTE_URL_REGEX = Regex(
        """(?i)(?:https?|wss?|ftp)://(?!live\.amberagent\.local/runtime/(?:three|motion|lucide|vchart)\.min\.js\b)[^\s"'<>`)]+""",
    )
    private val SCRIPT_SRC_REGEX = Regex(
        """<script\b[^>]*\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val DYNAMIC_IMPORT_REGEX = Regex(
        """\bimport\s*\(\s*(['"])(.*?)\1\s*\)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val MODULE_FROM_REGEX = Regex(
        """\bfrom\s*(['"])(.*?)\1""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val SCRIPT_OPEN_TAG_REGEX = Regex(
        """<script(?=[\t\n\u000C\r />])(?:"[^"]*"|'[^']*'|[^'"<>])*>""",
        RegexOption.IGNORE_CASE,
    )
    private val NONCE_ATTR_REGEX = Regex(
        """\s+nonce\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val BLOCKED_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""file://""", RegexOption.IGNORE_CASE) to "file:// is forbidden in inline live widgets",
        Regex("""content://""", RegexOption.IGNORE_CASE) to "content:// is forbidden in inline live widgets",
        Regex("""intent://""", RegexOption.IGNORE_CASE) to "intent:// is forbidden in inline live widgets",
        Regex("""amber-full-html-resource://""", RegexOption.IGNORE_CASE) to "remote resource proxy is disabled in inline live widgets",
        Regex("""\baddJavascriptInterface\b""", RegexOption.IGNORE_CASE) to "native bridge access is forbidden",
        Regex("""\bAmberWidget\b""", RegexOption.IGNORE_CASE) to "legacy AmberWidget bridge is forbidden",
        Regex("""\bwindow\.open\s*\(""", RegexOption.IGNORE_CASE) to "popups are forbidden",
        Regex("""\btarget\s*=\s*(['"])_blank\1""", RegexOption.IGNORE_CASE) to "new windows are forbidden",
        Regex("""<a\b[^>]*\bdownload(?:\s|=|>)""", RegexOption.IGNORE_CASE) to "downloads are forbidden",
        Regex("""<iframe\b|<object\b|<embed\b|<base\b""", RegexOption.IGNORE_CASE) to "embedded frames and base tags are forbidden",
        Regex("""<form\b|<input\b[^>]*\btype\s*=\s*(['"])file\1""", RegexOption.IGNORE_CASE) to "forms and file inputs are forbidden",
        Regex("""<meta\b(?:"[^"]*"|'[^']*'|[^'"<>])*\bhttp-equiv\s*=""", RegexOption.IGNORE_CASE) to "model-supplied HTTP metadata is forbidden",
        Regex("""<link\b""", RegexOption.IGNORE_CASE) to "linked resources are forbidden",
        Regex("""\bfetch\s*\(""", RegexOption.IGNORE_CASE) to "network fetch is forbidden",
        Regex("""\bXMLHttpRequest\b""", RegexOption.IGNORE_CASE) to "XMLHttpRequest is forbidden",
        Regex("""\bWebSocket\s*\(""", RegexOption.IGNORE_CASE) to "WebSocket is forbidden",
        Regex("""\b(?:RTCPeerConnection|webkitRTCPeerConnection|RTCDataChannel)\b|\b(?:stuns?|turns?):""", RegexOption.IGNORE_CASE) to "WebRTC is forbidden",
        Regex("""\b(?:EventSource|sendBeacon)\b""", RegexOption.IGNORE_CASE) to "network event streams and beacons are forbidden",
        Regex("""\bnavigator\.serviceWorker\b""", RegexOption.IGNORE_CASE) to "service workers are forbidden",
        Regex("""\bnavigator\.geolocation\b""", RegexOption.IGNORE_CASE) to "geolocation is forbidden",
        Regex("""\bgetUserMedia\s*\(""", RegexOption.IGNORE_CASE) to "camera/microphone access is forbidden",
        Regex("""\bNotification\.requestPermission\b""", RegexOption.IGNORE_CASE) to "notifications are forbidden",
        Regex("""\bmodulepreload\b""", RegexOption.IGNORE_CASE) to "module preloads are forbidden",
        Regex("""\bjavascript\s*:""", RegexOption.IGNORE_CASE) to "javascript: URLs are forbidden",
        Regex("""<svg\b(?:(?!</svg\s*>)[\s\S])*?<script\b""", RegexOption.IGNORE_CASE) to "SVG scripts are forbidden",
        Regex("""<[a-zA-Z][^>]*\s+on[a-zA-Z]{2,24}\s*=""", RegexOption.IGNORE_CASE) to "inline HTML event attributes are forbidden under nonce CSP",
        Regex("""<(?:img|image|source|video|audio|track|link)\b[^>]*(?:src|href|srcset)\s*=\s*(['"]?)\s*(?:https?:|//|blob:)""", RegexOption.IGNORE_CASE) to "remote or blob media/stylesheets are forbidden in offline live widgets",
        Regex("""url\(\s*(['"]?)\s*(?:https?:|//|blob:|amber-full-html-resource:)""", RegexOption.IGNORE_CASE) to "remote CSS url() is forbidden in offline live widgets",
        Regex("""@import\b""", RegexOption.IGNORE_CASE) to "CSS @import is forbidden in offline live widgets",
    )
}

/**
 * Deterministic mobile inline height policy aligned with `GenUILiveHeightPolicy` (iOS/Android mobile cap 440dp).
 */
class GenUiLiveHeightPolicy(
    configuredMaxHeight: Float,
    platformCap: Float = MOBILE_INLINE_MAX_HEIGHT,
    initialHeight: Float? = null,
) {
    val maxInlineHeight: Float = min(max(configuredMaxHeight, MIN_HEIGHT), platformCap)
    var currentHeight: Float = run {
        val seed = initialHeight?.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_HEIGHT
        min(max(seed, MIN_HEIGHT), maxInlineHeight)
    }
        private set
    var exceedsInlineCap: Boolean = false
        private set

    private var widthBucket: Int = 0
    private val recentHeightsAtWidth = ArrayDeque<Float>()
    private var oscillationLockedHeight: Float? = null

    fun updateWidth(width: Float) {
        if (!width.isFinite() || width <= 0f) return
        val bucket = (width / 4f).roundToInt() * 4
        if (bucket != widthBucket) {
            widthBucket = bucket
            recentHeightsAtWidth.clear()
            oscillationLockedHeight = null
        }
    }

    fun applyReportedHeight(
        rawHeight: Float,
        reportedGeneration: Int,
        activeGeneration: Int,
    ): Float? {
        if (reportedGeneration != activeGeneration) return null
        if (!rawHeight.isFinite() || rawHeight <= 0f) return null

        if (rawHeight > maxInlineHeight + 1f) {
            exceedsInlineCap = true
        }
        val clamped = min(max(ceil(rawHeight), MIN_HEIGHT), maxInlineHeight)

        val locked = oscillationLockedHeight
        if (locked != null) {
            if (clamped > locked + MIN_DELTA_DP) {
                oscillationLockedHeight = clamped
                currentHeight = clamped
                return clamped
            }
            return null
        }

        if (abs(clamped - currentHeight) <= MIN_DELTA_DP) {
            return null
        }

        recentHeightsAtWidth.addLast(clamped)
        if (recentHeightsAtWidth.size > 6) recentHeightsAtWidth.removeFirst()
        if (recentHeightsAtWidth.size >= 4) {
            val tail = recentHeightsAtWidth.toList().takeLast(4)
            val reversedTwice = ((tail[1] - tail[0]) * (tail[2] - tail[1]) < 0f) &&
                ((tail[2] - tail[1]) * (tail[3] - tail[2]) < 0f)
            if (reversedTwice) {
                val maxLocked = tail.maxOrNull() ?: clamped
                oscillationLockedHeight = maxLocked
                exceedsInlineCap = true
                if (abs(maxLocked - currentHeight) > 0.5f) {
                    currentHeight = maxLocked
                    return maxLocked
                }
                return null
            }
        }

        currentHeight = clamped
        return clamped
    }

    companion object {
        const val MIN_HEIGHT: Float = 96f
        const val DEFAULT_HEIGHT: Float = 220f
        const val MOBILE_INLINE_MAX_HEIGHT: Float = 440f
        const val MIN_DELTA_DP: Float = 2f
    }
}
