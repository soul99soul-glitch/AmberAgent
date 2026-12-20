package app.amber.feature.plugin

import app.amber.feature.tools.isPrivateNetworkAddress
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

data class PluginHttpResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
    val redirectLocation: String? = null,
)

fun interface PluginHttpTransport {
    fun execute(
        url: HttpUrl,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        timeoutMs: Long,
    ): PluginHttpResponse
}

/**
 * Domain-whitelisted HTTPS fetcher for JS plugin `http.fetch(url, options?)` (§1.3).
 *
 * Security invariants:
 * - HTTPS only (initial URL AND every redirect target).
 * - Host must match `capabilities.networkDomains` (exact or subdomain) on initial URL AND every redirect hop.
 * - DNS resolves only to public IPs on every hop (blocks loopback / RFC1918 / link-local SSRF).
 * - Response body hard-capped at 512 KiB ([PluginLimits.MAX_HTTP_RESPONSE_BYTES]).
 * - Request body hard-capped at 256 KiB ([PluginLimits.MAX_FILE_BYTES]).
 */
class PluginHttpFetcher(
    private val okHttpClient: OkHttpClient? = null,
    private val transport: PluginHttpTransport? = null,
    private val resolveHost: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
) {
    fun fetchJson(
        rawUrl: String,
        optionsJson: String,
        allowedDomains: List<String>,
        deadlineMs: Long,
        runDomains: List<String>? = null,
    ): String {
        val normalizedDomains = allowedDomains
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }

        var currentUrl = parseAndAuthorizeUrl(rawUrl, normalizedDomains)
            ?: return errorJson(validateUrlFailureReason(rawUrl, normalizedDomains))

        val options = runCatching { PluginJsonCodec.parseToJsonElement(optionsJson) as? JsonObject }
            .getOrNull() ?: JsonObject(emptyMap())

        val method = ((options["method"] as? JsonPrimitive)?.contentOrNull ?: "GET")
            .trim()
            .uppercase(Locale.ROOT)
        if (method !in ALLOWED_METHODS) {
            return errorJson("http.fetch 不支持的 HTTP method：$method")
        }

        val remainingMs = deadlineMs - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            return errorJson("http.fetch 已超过脚本总超时。")
        }
        val requestedTimeoutMs = (options["timeoutMs"] as? JsonPrimitive)?.doubleOrNull?.toLong()
            ?: DEFAULT_REQUEST_TIMEOUT_MS
        val requestDeadline = System.currentTimeMillis() + requestedTimeoutMs.coerceIn(1L, remainingMs)

        val headers = linkedMapOf<String, String>()
        (options["headers"] as? JsonObject)?.forEach { (key, value) ->
            val name = key.trim()
            if (name.isEmpty()) return@forEach
            if (name.equals("host", ignoreCase = true) || name.startsWith(":")) {
                return errorJson("http.fetch 不允许覆盖目标主机。")
            }
            val headerVal = when (value) {
                is JsonPrimitive -> value.content
                else -> value.toString()
            }
            headers[name] = headerVal
        }

        val bodyElement = options["body"]
        val bodyBytes: ByteArray? = if (bodyElement != null && bodyElement !is JsonNull) {
            val bytes = when {
                bodyElement is JsonPrimitive && bodyElement.isString -> bodyElement.content.toByteArray(Charsets.UTF_8)
                else -> {
                    if (headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                        headers["Content-Type"] = "application/json; charset=utf-8"
                    }
                    bodyElement.toString().toByteArray(Charsets.UTF_8)
                }
            }
            if (bytes.size > PluginLimits.MAX_FILE_BYTES) {
                return errorJson("http.fetch 请求体超过 ${PluginLimits.MAX_FILE_BYTES} 字节上限。")
            }
            bytes
        } else {
            null
        }

        var currentMethod = method
        var currentBody = bodyBytes

        return try {
            var response: PluginHttpResponse? = null
            for (hop in 0..MAX_REDIRECTS) {
                if (runDomains != null && !isHostAllowed(currentUrl.host, runDomains)) {
                    return errorJson("http.fetch 目标域名不在当前任务允许的范围内。")
                }
                val effectiveTransport = transport ?: buildOkHttpTransport(currentUrl.host)
                val hopRemaining = minOf(requestDeadline, deadlineMs) - System.currentTimeMillis()
                if (hopRemaining <= 0L) {
                    return errorJson("http.fetch 已超时。")
                }
                val hopResponse = effectiveTransport.execute(
                    url = currentUrl,
                    method = currentMethod,
                    headers = headers,
                    body = currentBody,
                    timeoutMs = hopRemaining,
                )
                if (hopResponse.statusCode in REDIRECT_STATUS_CODES && !hopResponse.redirectLocation.isNullOrBlank()) {
                    if (hop == MAX_REDIRECTS) {
                        return errorJson("http.fetch 重定向次数过多。")
                    }
                    val nextUrl = currentUrl.resolve(hopResponse.redirectLocation)
                        ?: return errorJson("http.fetch 重定向目标 URL 无效。")
                    if (!isUrlAuthorized(nextUrl, normalizedDomains)) {
                        return errorJson("http.fetch 重定向被拒绝：目标 ${nextUrl.scheme}://${nextUrl.host} 不符合 HTTPS 与域名白名单。")
                    }
                    if (nextUrl.host != currentUrl.host || nextUrl.port != currentUrl.port) {
                        // Custom API key headers are just as sensitive as Authorization.
                        headers.keys.removeAll { it.lowercase(Locale.ROOT) !in SAFE_REDIRECT_HEADERS }
                    }
                    if (hopResponse.statusCode == 303 ||
                        ((hopResponse.statusCode == 301 || hopResponse.statusCode == 302) && currentMethod == "POST")
                    ) {
                        currentMethod = "GET"
                        currentBody = null
                    }
                    currentUrl = nextUrl
                    continue
                }
                response = hopResponse
                break
            }

            val finalResp = response ?: return errorJson("http.fetch 未收到响应。")
            if (finalResp.body.size > PluginLimits.MAX_HTTP_RESPONSE_BYTES) {
                return errorJson("http.fetch 响应超过 ${PluginLimits.MAX_HTTP_RESPONSE_BYTES} 字节上限。")
            }
            val text = finalResp.body.toString(Charsets.UTF_8)
            val parsedJson: JsonElement = if (finalResp.body.isNotEmpty()) {
                runCatching { PluginJsonCodec.parseToJsonElement(text) }.getOrDefault(JsonNull)
            } else {
                JsonNull
            }
            buildJsonObject {
                put("ok", finalResp.statusCode in 200..299)
                put("status", finalResp.statusCode)
                put(
                    "headers",
                    buildJsonObject {
                        finalResp.headers.entries.sortedBy { it.key.lowercase(Locale.ROOT) }.forEach { (k, v) ->
                            put(k.lowercase(Locale.ROOT), v)
                        }
                    },
                )
                put("text", text)
                put("json", parsedJson)
            }.toString()
        } catch (err: Throwable) {
            errorJson("http.fetch 失败：${err.message ?: err::class.simpleName}")
        }
    }

    private fun buildOkHttpTransport(host: String): PluginHttpTransport {
        // Resolve once per hop, including literal IPs. Connect only to these checked addresses.
        val addresses = resolveHost(host)
        if (addresses.isEmpty() || addresses.any { it.isPrivateNetworkAddress() || it.isMulticastAddress }) {
            throw UnknownHostException("拒绝访问非公网地址：$host")
        }
        val pinnedDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != host) throw UnknownHostException(hostname)
                return addresses
            }
        }
        return PluginHttpTransport { url, method, headers, body, timeoutMs ->
            val client = (okHttpClient ?: OkHttpClient()).newBuilder()
                .proxy(Proxy.NO_PROXY)
                .dns(pinnedDns)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()

            val reqBuilder = Request.Builder().url(url)
            val headerBuilder = Headers.Builder()
            headers.forEach { (k, v) -> headerBuilder.add(k, v) }
            reqBuilder.headers(headerBuilder.build())

            val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            val requestBody = when {
                body != null -> body.toRequestBody(contentType?.toMediaTypeOrNull())
                method in METHODS_REQUIRING_BODY -> ByteArray(0).toRequestBody(contentType?.toMediaTypeOrNull())
                else -> null
            }
            reqBuilder.method(method, requestBody)

            client.newCall(reqBuilder.build()).execute().use { resp ->
                val respHeaders = linkedMapOf<String, String>()
                for (i in 0 until resp.headers.size) {
                    respHeaders[resp.headers.name(i).lowercase(Locale.ROOT)] = resp.headers.value(i)
                }
                val location = resp.header("Location")
                val bytes = readBoundedBytes(resp.body.byteStream(), PluginLimits.MAX_HTTP_RESPONSE_BYTES)
                PluginHttpResponse(
                    statusCode = resp.code,
                    headers = respHeaders,
                    body = bytes,
                    redirectLocation = location,
                )
            }
        }
    }

    private fun readBoundedBytes(stream: java.io.InputStream?, maxBytes: Int): ByteArray {
        if (stream == null) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalStateException("响应超过 $maxBytes 字节上限。")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        private const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000L
        private const val MAX_REDIRECTS = 5
        private val SAFE_REDIRECT_HEADERS = setOf("accept", "accept-language", "content-type", "user-agent")
        private val ALLOWED_METHODS = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")
        private val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH")
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        fun isHostAllowed(host: String, normalizedDomains: List<String>): Boolean {
            val lower = host.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) return false
            return normalizedDomains.any { domain ->
                lower == domain || lower.endsWith(".$domain")
            }
        }

        private fun isUrlAuthorized(url: HttpUrl, normalizedDomains: List<String>): Boolean =
            url.isHttps && url.username.isEmpty() && url.password.isEmpty() && isHostAllowed(url.host, normalizedDomains)

        private fun parseAndAuthorizeUrl(rawUrl: String, normalizedDomains: List<String>): HttpUrl? {
            val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return null
            return parsed.takeIf { isUrlAuthorized(it, normalizedDomains) }
        }

        private fun validateUrlFailureReason(rawUrl: String, normalizedDomains: List<String>): String {
            val parsed = rawUrl.trim().toHttpUrlOrNull()
                ?: return "http.fetch 仅支持合法的 HTTPS URL。"
            if (!parsed.scheme.equals("https", ignoreCase = true)) {
                return "http.fetch 仅支持 HTTPS，拒绝协议 ${parsed.scheme}。"
            }
            return "http.fetch 被拒绝：域名 ${parsed.host} 未在 capabilities.networkDomains 中声明。"
        }

        private fun errorJson(message: String): String = buildJsonObject {
            put("__error", message)
        }.toString()
    }
}
