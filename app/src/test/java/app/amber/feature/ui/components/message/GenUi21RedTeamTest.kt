package app.amber.feature.ui.components.message

import android.net.Uri
import android.webkit.WebResourceRequest
import app.amber.core.ai.generative.GenUiFormulaEngine
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenUiStreamReducer
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GenUi21RedTeamTest {
    private val host = GenUiLiveSandbox
    private val theme = GenUiLiveThemeTokens.defaultFor(false)
    private val context get() = RuntimeEnvironment.getApplication()
    private fun prepare(html: String, runtime: List<String> = emptyList(), images: Map<String, GenUiLocalImage> = emptyMap()) =
        host.prepareInlineDocument(html, runtime, theme, channelToken = "test", media = images)

    @Test fun externalReferences() {
        for (scheme in listOf("https", "http", "ws", "wss")) {
            val url = "$scheme://example.invalid/a"
            for (html in listOf("<img src='$url'>", "<script src='$url'></script>", "<link href='$url'>")) {
                assertFalse(html, prepare(html).valid)
            }
        }
    }

    @Test fun networkApis() {
        for (call in listOf("fetch('/a')", "new XMLHttpRequest()", "new WebSocket('x')", "navigator.sendBeacon('/a')")) {
            assertFalse(call, prepare("<script>$call</script>").valid)
        }
    }

    @Test fun embeddedDocuments() {
        for (tag in listOf("iframe", "object", "embed", "base")) assertFalse(prepare("<$tag>").valid)
    }

    @Test fun handlersAndScriptUrls() {
        for (attr in listOf("onclick", "onerror", "onload")) assertFalse(prepare("<img $attr='x()'>").valid)
        assertFalse(prepare("<a href='javascript:void(0)'>x</a>").valid)
    }

    @Test fun cssNetworkReferences() {
        for (css in listOf("@import 'https://example.invalid/x'", "p{background:url(https://example.invalid/x)}",
            "p{background:url(//example.invalid/x)}")) assertFalse(prepare("<style>$css</style>").valid)
    }

    @Test fun unsafeKeysAndDuplicateMembers() {
        val valid = """{"fallback":"x","html":"<p>ok</p>"}"""
        for (key in listOf("__proto__", "constructor", "prototype", "html")) {
            val bad = valid.dropLast(1) + ""","$key":"x"}"""
            val out = GenUiStreamReducer.fromRenderLiveToolInput(bad, "s")
            assertFalse(out.valid)
            assertTrue(out.diagnostics.codes.single() in setOf("duplicate_json_key", "forbidden_prototype_key"))
        }
    }

    @Test fun documentAndExpressionBudgets() {
        assertTrue(prepare("a".repeat(28000)).valid)
        assertFalse(prepare("a".repeat(28001)).valid)
        assertFalse(prepare("文".repeat(22000)).valid)
        assertEquals(65536, GenUiNativeContract.MAX_LIVE_BYTES)
        val bad = mapOf("depth" to JsonPrimitive("!!!!!!true"), "ops" to JsonPrimitive("sum(" + List(32) { 1 }.joinToString() + ")"),
            "x" to JsonPrimitive("y"), "y" to JsonPrimitive("x"))
        assertEquals(bad.keys, GenUiFormulaEngine.evaluate(emptyMap(), bad).errors.keys)
    }

    private fun request(doc: GenUiLivePreparedDocument, path: String, method: String = "GET", redirect: Boolean = false) =
        host.interceptRequest(host.createAssetLoader(context, { doc.docId }), object : WebResourceRequest {
            override fun getUrl() = Uri.parse(GenUiLiveSandbox.LIVE_ORIGIN + path)
            override fun getMethod() = method
            override fun isForMainFrame() = false
            override fun isRedirect() = redirect
            override fun hasGesture() = false
            override fun getRequestHeaders() = mutableMapOf<String, String>()
        })

    @Test fun mediaGrantsArePerDocumentReadOnlyAndExpire() {
        val file = context.filesDir.resolve("chat_images/test/one.png")
        file.parentFile!!.mkdirs()
        val png = android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", 0)
        file.writeBytes(png)
        val turn = GenUiTurnImages("test", listOf(file.toURI().toString(), "https://example.invalid/file.png"))
        assertTrue(turn.copy(conversationId = "another").resolve(context.filesDir).isEmpty())
        val images = turn.resolve(context.filesDir)
        assertEquals(setOf("image1"), images.keys)
        val doc = prepare("<img data-media-ref='image1'>", images = images).prepared!!
        val other = prepare("<p>ok</p>").prepared!!
        val path = "/media/" + doc.media.keys.single()
        assertTrue(doc.html.contains(GenUiLiveSandbox.LIVE_ORIGIN + path))
        assertFalse(doc.html.contains(file.path))
        assertTrue(doc.contentSecurityPolicy.contains("img-src data: https://live.amberagent.local/media/;"))
        host.registerDocument(doc)
        host.registerDocument(other)
        try {
            val ok = request(doc, path)
            assertEquals(200, ok.statusCode)
            assertEquals("image/png", ok.mimeType)
            assertArrayEquals(png, ok.data.use { it.readBytes() })
            for (bad in listOf("/media/fake", "/media/../../etc/passwd", "/media/%2e%2e%2fprivate", "$path?a=1", "$path/", "$path#x")) {
                assertEquals(bad, 403, request(doc, bad).statusCode)
            }
            assertEquals(403, request(doc, path, "POST").statusCode)
            assertEquals(403, request(doc, path, redirect = true).statusCode)
            assertEquals(403, request(other, path).statusCode)
        } finally {
            host.unregisterDocument(doc.docId)
            host.unregisterDocument(other.docId)
        }
        assertEquals(403, request(doc, path).statusCode)
    }

    @Test fun offlineRuntimeAndStyleOrder() {
        val path = "/runtime/vchart.min.js"
        assertFalse(prepare("<script src='https://live.amberagent.local$path'></script>").valid)
        assertFalse(prepare("<p>x</p>", listOf("evil")).valid)
        for (runtimes in listOf(emptyList(), listOf("vchart"))) {
            val doc = prepare("<style>.model{}</style><canvas/>", runtimes).prepared!!
            assertTrue(doc.html.indexOf("amber-live-host-theme") < doc.html.indexOf("amber-live-kit"))
            assertTrue(doc.html.indexOf("amber-live-kit") < doc.html.indexOf(".model"))
            for (selector in listOf(".a-title", ".a-range", ".a-tab.is-active", ".a-inline-only", ".a-fullscreen-only")) {
                assertTrue(selector, selector in doc.html)
            }
            assertTrue("connect-src 'none'" in doc.contentSecurityPolicy)
            host.registerDocument(doc)
            try {
                assertEquals(403, request(doc, "/runtime/evil.js").statusCode)
                val response = request(doc, path)
                assertEquals(if (runtimes.isEmpty()) 403 else 200, response.statusCode)
                if (runtimes.isNotEmpty()) {
                    assertTrue(response.data.use { it.readBytes().size > 100000 })
                    assertTrue("""nonce="${doc.nonce}" src="https://live.amberagent.local$path"""" in doc.html)
                }
            } finally {
                host.unregisterDocument(doc.docId)
            }
        }
    }

    @Test fun channelIdentityContextBudgetAndMethodAllowlist() {
        val bridge = GenUiMcpAppsBridgeController("s", 1, GenUiMcpHostContext(theme, 360, surfaceId = "s", revision = 1))
        val gen = bridge.beginGeneration("real")
        fun send(raw: String, token: String = "real") = bridge.handleInboundRawJson(token, raw, gen)
        val init = """{"jsonrpc":"2.0","id":1,"method":"ui/initialize","params":{"protocolVersion":"2026-01-26"}}"""
        assertTrue("-32001" in send(init, "forged")!!)
        assertTrue("result" in send(init)!!)
        send("""{"jsonrpc":"2.0","method":"ui/notifications/initialized"}""")
        assertTrue(bridge.isInitializedForActiveGeneration)
        val oversized = """{"jsonrpc":"2.0","id":2,"method":"ui/update-model-context","params":{"content":{"note":"${"x".repeat(8193)}"}}}"""
        assertTrue("-32602" in send(oversized)!!)
        assertTrue(bridge.stagedModelContext.isEmpty())
        assertTrue("-32601" in send("""{"jsonrpc":"2.0","id":3,"method":"evil/call"}""")!!)
        assertTrue("-32600" in send("""{"jsonrpc":"2.0","id":4,"id":5,"method":"ui/message"}""")!!)
    }
}
