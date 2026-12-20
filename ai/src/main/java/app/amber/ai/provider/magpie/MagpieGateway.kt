package app.amber.ai.provider.magpie

import app.amber.ai.provider.Model
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.provider.TextModelGateway
import app.amber.ai.provider.providers.openai.ChatCompletionsAPI
import app.amber.ai.provider.providers.openai.withCancellableCall
import app.amber.ai.ui.UIMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private const val TTL_MS = 30_000L

data class MagpieCatalog(val line: Line, val models: List<Model>)

class MagpieGateway(
    client: OkHttpClient,
    private val routeFor: (Uuid) -> MagpieRoute?,
    private val cellularOnly: () -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val http = client.newBuilder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp otherwise replays a 503 with Retry-After: 0 on the same node.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }.build()

    private class State(val route: MagpieRoute) {
        var sticky: String? = null
        var expires = 0L
        val cooldown = mutableMapOf<String, Long>()
    }

    private val states = mutableMapOf<Uuid, State>()

    // Detaching existing states also fences late responses from the previous network.
    fun invalidate() = synchronized(states) { states.clear() }

    internal fun forProvider(provider: ProviderSetting.OpenAI): MagpieTextGateway? {
        if (provider.authMode != OpenAIAuthMode.API_KEY) return null
        val route = routeFor(provider.id)?.takeIf { it.isMagpieGateway } ?: return null
        return MagpieTextGateway(this, route)
    }

    suspend fun fetch(provider: ProviderSetting.OpenAI, route: MagpieRoute): MagpieCatalog =
        withContext(Dispatchers.IO) {
            execute(provider, route, fetchModels = true) { node, models ->
                MagpieCatalog(node.line, checkNotNull(models))
            }
        }

    internal suspend fun <T> execute(
        provider: ProviderSetting.OpenAI,
        route: MagpieRoute,
        fetchModels: Boolean = false,
        send: suspend (Node, List<Model>?) -> T,
    ): T {
        val key = provider.apiKey.trim()
        val config = route.normalized(key)
        val state = synchronized(states) {
            // A catalog refresh probes from primary and supersedes any in-flight old state.
            states[provider.id]?.takeIf { !fetchModels && it.route == config }
                ?: State(config).also { states[provider.id] = it }
        }
        val candidates = config.candidates(cellularOnly())
        check(candidates.isNotEmpty()) { "蜂窝网络需要公网隧道地址" }
        val (sticky, attempts) = synchronized(state) {
            val time = now()
            val preferred = state.sticky?.takeIf { time < state.expires }
            val ordered = candidates.sortedBy { it.url != preferred }
            val active = ordered.filterNot { (state.cooldown[it.url] ?: Long.MIN_VALUE) > time }
            preferred to active.ifEmpty { ordered }
        }
        var last: IOException? = null
        for (node in attempts) {
            currentCoroutineContext().ensureActive()
            try {
                var models: List<Model>? = null
                if (fetchModels || node.url != sticky) {
                    models = requestModels(node, key, fetchModels)
                    synchronized(state) {
                        state.cooldown.remove(node.url)
                        state.sticky = node.url
                        state.expires = now() + TTL_MS
                    }
                }
                return send(node, models)
            } catch (error: BeforeBodyFailure) {
                currentCoroutineContext().ensureActive()
                synchronized(state) {
                    if (state.sticky == node.url) state.sticky = null
                    state.cooldown[node.url] = now() + TTL_MS
                }
                last = error
            }
        }
        throw last ?: IOException("网关暂不可用，请稍后再试")
    }

    private suspend fun requestModels(node: Node, key: String, fetch: Boolean): List<Model>? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url("${node.url}/models")
                .apply { if (key.isNotEmpty()) header("Authorization", "Bearer $key") }
                .build()
            val call = http.newCall(request)
            call.timeout().timeout(node.line.timeoutMs, TimeUnit.MILLISECONDS)
            withCancellableCall {
                val response = try {
                    awaitResponse(call)
                } catch (e: IOException) {
                    throw e.beforeBody()
                }
                response.use {
                    if (it.code != 200) throw statusFailure(it.code)
                    if (!fetch) return@withCancellableCall null
                    it.requireFirstByte()
                    parseMagpieModels(it.body.string())
                }
            }
        }

    internal fun chat(key: String): ChatCompletionsAPI {
        val interceptor = Interceptor { chain ->
            val request = chain.request().newBuilder()
                .removeHeader("api-key").removeHeader("Authorization")
                .apply { if (key.isNotEmpty()) header("Authorization", "Bearer $key") }
                .build()
            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                throw e.beforeBody()
            }
            try {
                if (response.code in retryStatuses) throw statusFailure(response.code)
                if (response.isSuccessful) response.requireFirstByte()
                response
            } catch (e: IOException) {
                response.close()
                throw e
            }
        }
        val builder = http.newBuilder()
        builder.interceptors().add(0, interceptor)
        return ChatCompletionsAPI(builder.build())
    }
}

val TextModelGateway<*>.isMagpie: Boolean get() = this is MagpieTextGateway

internal class MagpieTextGateway(
    private val gateway: MagpieGateway,
    private val route: MagpieRoute,
) : TextModelGateway<ProviderSetting.OpenAI> {
    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) =
        gateway.fetch(providerSetting, route).models

    override suspend fun complete(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ) = gateway.execute(providerSetting, route) { node, _ ->
        gateway.chat(providerSetting.apiKey.trim()).generateText(providerSetting.copy(baseUrl = node.url), messages, params)
    }

    override suspend fun stream(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ) = flow {
        gateway.execute(providerSetting, route) { node, _ ->
            gateway.chat(providerSetting.apiKey.trim())
                .streamText(providerSetting.copy(baseUrl = node.url), messages, params)
                .collect { emit(it) }
        }
    }
}

// Only this private exception can advance the route. After the non-consuming read,
// the normal JSON/SSE consumer owns the body and its errors never get reclassified.
private class BeforeBodyFailure(message: String?, cause: Throwable? = null) : IOException(message, cause)
private val retryStatuses = setOf(502, 503, 504)
private fun statusFailure(code: Int) =
    if (code in retryStatuses) BeforeBodyFailure("HTTP $code") else IOException("HTTP $code")

private fun IOException.beforeBody(): IOException = when (this) {
    is SocketException, is UnknownHostException, is InterruptedIOException, is EOFException ->
        BeforeBodyFailure(message, this)
    is ProtocolException -> if (message?.contains("unexpected end of stream") == true) BeforeBodyFailure(message, this) else this
    else -> if (cause is EOFException) BeforeBodyFailure(message, this) else this
}

private fun Response.requireFirstByte() {
    try {
        if (!body.source().request(1)) throw EOFException("网关未返回内容")
    } catch (e: IOException) {
        throw e.beforeBody()
    }
}
