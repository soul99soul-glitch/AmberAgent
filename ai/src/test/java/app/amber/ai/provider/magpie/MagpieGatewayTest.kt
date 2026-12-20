package app.amber.ai.provider.magpie

import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.providers.ClaudeProvider
import app.amber.ai.provider.providers.GoogleProvider
import app.amber.ai.provider.providers.OpenAIProvider
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.ui.UIMessage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class MagpieGatewayTest {
    private val route = MagpieRoute(
        lanPrimaryURL = "http://a.lan:3425",
        lanBackupURL = "http://b.local/v1",
        publicTunnelURL = "https://t.example/v1",
    )
    private val provider = ProviderSetting.OpenAI(apiKey = "test")
    private val messages = listOf(UIMessage.user("hello"))
    private val params = TextGenerationParams(model = Model(modelId = "group/demo"))
    private val calls = mutableListOf<String>()
    private var cellular = false
    private var time = 0L
    private var streaming = false
    private val catalog = """{"data":[{"id":"group/demo"}]}"""
    private val chat = """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""

    private fun gateway(handler: (Request) -> Response): MagpieGateway {
        val client = OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            calls += request.method + " " + request.url.host
            check(request.header("Authorization") == "Bearer test")
            handler(request)
        }.build()
        return MagpieGateway(client, { route }, { cellular }, { time })
    }

    private fun Request.reply(code: Int = 200, body: String = if (method == "GET") catalog else if (streaming) "data: [DONE]\n\n" else chat): Response {
        val mime = if (method == "POST" && streaming) "text/event-stream" else "application/json"
        return Response.Builder().request(this).protocol(Protocol.HTTP_1_1).message("test").code(code)
            .body(body.toResponseBody(mime.toMediaType())).build()
    }

    private suspend fun send(gateway: MagpieGateway) {
        val text = checkNotNull(gateway.forProvider(provider))
        if (streaming) text.stream(provider, messages, params).toList() else text.complete(provider, messages, params)
    }

    @Test fun addresses() {
        for (host in listOf("localhost", "127.0.0.1", "[::1]", "10.0.0.1", "172.31.1.1", "192.168.1.1",
            "100.64.0.1", "100.127.255.255", "169.254.5.5", "[fd00::3]", "[fe80::2]", "a.local", "a.lan")) {
            val base = "http://$host:3425"
            assertEquals("$base/v1", normalizeMagpieURL(" $base/v1/v1/ ").toString())
        }
        for (url in listOf("http://public.example", "http://100.128.0.1", "http://100.63.0.1", "http://172.32.0.1",
            "http://127.0.0.2", "http://10.0.0.300", "http://[2001:db8::2]", "https://user@host",
            "http://a.lan.example", "ftp://a.local", "https://bad..name", "https://host?secret=x")) {
            assertTrue(url, runCatching { normalizeMagpieURL(url) }.isFailure)
        }
        assertEquals("https://example.org/api/v1", normalizeMagpieURL("https://example.org/api").toString())
        assertTrue(runCatching { route.normalized("") }.isFailure)
        assertTrue(runCatching { MagpieRoute().normalized("key") }.isFailure)
        assertEquals("http://localhost/v1", MagpieRoute(lanBackupURL = "http://localhost").normalized("").baseUrl)
        assertEquals(2, route.copy(lanBackupURL = "http://a.lan:3425/v1").normalized("test").candidates(false).size)
    }

    @Test fun cellularCacheExpiryCooldownAndInvalidation() = runBlocking {
        val gateway = gateway {
            if (it.url.host == "a.lan" && time == 0L) throw SocketTimeoutException()
            it.reply()
        }
        send(gateway)
        assertEquals(listOf("GET a.lan", "GET b.local", "POST b.local"), calls)
        calls.clear()
        time = 29_999
        send(gateway)
        assertEquals(listOf("POST b.local"), calls)
        time++
        send(gateway)
        assertEquals(listOf("GET a.lan", "POST a.lan"), calls.takeLast(2))
        cellular = true
        send(gateway)
        assertEquals(listOf("GET t.example", "POST t.example"), calls.takeLast(2))
        cellular = false
        gateway.invalidate()
        send(gateway)
        assertEquals(listOf("GET a.lan", "POST a.lan"), calls.takeLast(2))
    }

    @Test fun immediateRetryAfterOnlyCellularTunnelFailed() = runBlocking {
        cellular = true
        val gateway = gateway { if (calls.size == 2) it.reply(502) else it.reply() }
        assertTrue(runCatching { send(gateway) }.isFailure)
        assertEquals(listOf("GET t.example", "POST t.example"), calls)
        send(gateway)
        send(gateway)
        assertEquals(listOf("GET t.example", "POST t.example", "POST t.example"), calls.drop(2))
    }

    @Test fun explicitFetchRechecksPrimaryDespiteStickyBackupAndCooldown() = runBlocking {
        val gateway = gateway { if (calls.size == 1) it.reply(503) else it.reply() }
        send(gateway)
        assertEquals(listOf("GET a.lan", "GET b.local", "POST b.local"), calls)
        assertEquals(Line.PRIMARY, gateway.fetch(provider, route).line)
        send(gateway)
        assertEquals(listOf("GET a.lan", "POST a.lan"), calls.drop(3))
    }

    @Test fun beforeBodyRetriesExactlyOncePerNode() = runBlocking {
        for (stream in listOf(false, true)) {
            streaming = stream
            calls.clear()
            val gateway = gateway {
                when {
                    it.method == "GET" -> it.reply()
                    it.url.host == "a.lan" -> it.reply(502)
                    it.url.host == "b.local" -> it.reply(body = "")
                    else -> it.reply()
                }
            }
            send(gateway)
            assertEquals(listOf("GET a.lan", "POST a.lan", "GET b.local", "POST b.local", "GET t.example", "POST t.example"), calls)
            gateway.invalidate()
            send(gateway)
            assertEquals("GET a.lan", calls[6])
        }
    }

    @Test fun businessErrorsAndPartialBodiesNeverReplay() = runBlocking {
        for (stream in listOf(false, true)) {
            streaming = stream
            for (status in listOf(200, 400, 401, 403, 429)) {
                calls.clear()
                val gateway = gateway { if (it.method == "GET") it.reply() else it.reply(status, "{") }
                assertTrue(runCatching { send(gateway) }.isFailure)
                assertEquals(listOf("GET a.lan", "POST a.lan"), calls)
            }
        }
    }

    @Test fun modelGetUsesSameFailoverAndStopsAtAuthErrors() = runBlocking {
        val gateway = gateway {
            when (it.url.host) {
                "a.lan" -> it.reply(503)
                "b.local" -> it.reply(504)
                else -> it.reply()
            }
        }
        assertEquals(Line.TUNNEL, gateway.fetch(provider, route).line)
        assertEquals(listOf("GET a.lan", "GET b.local", "GET t.example"), calls)
        for (code in listOf(401, 429)) {
            calls.clear()
            assertTrue(runCatching { gateway { it.reply(code) }.fetch(provider, route) }.isFailure)
            assertEquals(listOf("GET a.lan"), calls)
        }
    }

    @Test fun catalogRoutesOnlyConfiguredProviderAndStopsOnMidBodyTimeout() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            calls += request.method + " " + request.url.host
            if (request.method == "GET") return@addInterceptor request.reply()
            if (request.url.host == "a.lan") throw SocketTimeoutException()
            val partial = object : ForwardingSource(Buffer().writeUtf8("{")) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val count = super.read(sink, byteCount)
                    if (count == -1L) throw SocketTimeoutException()
                    return count
                }
            }
            request.reply().newBuilder().body(partial.buffer().asResponseBody()).build()
        }.build()
        val magpie = MagpieGateway(client, { if (it == provider.id) route else null }, { false })
        val ordinary = OpenAIProvider(client)
        val providers = ProviderCatalog(ordinary, GoogleProvider(client), ClaudeProvider(client), magpie = magpie)
        assertTrue(providers.text(ProviderSetting.OpenAI()) === ordinary)
        val gateway = providers.text(provider)
        assertTrue(gateway.isMagpie)
        assertEquals("group/demo", providers.listModels(provider).single().modelId)
        assertTrue(runCatching { gateway.complete(provider, messages, params) }.exceptionOrNull() is SocketTimeoutException)
        assertEquals(listOf("GET a.lan", "POST a.lan", "GET b.local", "POST b.local"), calls)
    }

    @Test fun modelMetadataAndStableOrder() {
        val models = parseMagpieModels("""{"data":[{"id":"z"},{"id":"auto/z"},{"id":"a"},
            {"id":"group/z","display_name":"Demo","magpie_label":"Alt","context_length":8192,
            "modalities":{"input":["image","video"]},"tool_call":true,"reasoning":true,"reasoning_levels":["high","xhigh","max"]},
            {"id":"group/a","magpie_label":"Fallback","context_window":4096,"supported_reasoning_levels":["auto","low"]}]}""")
        assertEquals(listOf("group/z", "group/a", "auto/z", "z", "a"), models.map { it.modelId })
        assertEquals("Demo", models.first().displayName)
        assertEquals(8192, models.first().contextWindowTokens)
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE, Modality.VIDEO), models.first().inputModalities)
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), models.first().abilities)
        assertEquals(listOf(ReasoningLevel.HIGH, ReasoningLevel.XHIGH, ReasoningLevel.MAX), models.first().supportedReasoningLevels)
        assertEquals("Fallback", models[1].displayName)
        assertEquals(4096, models[1].contextWindowTokens)
        assertEquals(listOf(ReasoningLevel.AUTO, ReasoningLevel.LOW), models[1].supportedReasoningLevels)
    }
}
