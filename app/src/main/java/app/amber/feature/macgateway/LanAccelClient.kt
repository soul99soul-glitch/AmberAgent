package app.amber.feature.macgateway

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okio.buffer
import okio.sink

/**
 * Direct LAN data-plane client per Phase 2 Contract §3.3:
 * - Strictly data plane only: file upload/download (`PUT`/`GET /lan/v1/transfers/{ticketId}`)
 *   and screen frame peek (`GET /lan/v1/screen/{ticketId}?maxEdgePx=1280`).
 * - Pins the target device's self-signed SPKI SHA-256 fingerprint from `lanAccel.spkiFingerprint`.
 * - Enforces <= 1.5s connect timeout so non-LAN / firewalled paths fall back transparently.
 * - Streams file payloads directly to/from disk (never Base64 in memory).
 */
class LanAccelClient(
    private val scheme: String = "https",
    private val connectTimeoutMs: Long = LanAccelScope.CONNECT_TIMEOUT_MS,
) {
    private val connectBudgetMs = connectTimeoutMs.coerceIn(100L, LanAccelScope.CONNECT_TIMEOUT_MS)

    private fun buildClient(spkiFingerprint: String, readTimeoutSeconds: Long): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectBudgetMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)

        if (scheme == "https") {
            val trustManager = object : X509TrustManager {
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                    val spki = chain.firstOrNull()?.publicKey?.encoded
                        ?: throw CertificateException("Missing peer certificate")
                    val actual = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(spki))
                    if (actual != spkiFingerprint) {
                        throw CertificateException("LAN SPKI pin mismatch")
                    }
                }

                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
                    throw CertificateException("Client certificates are not used")

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), null)
            }
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
            builder.hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    /**
     * Streams [file] to `PUT /lan/v1/transfers/{ticketId}`. Returns `true` on HTTP 2xx, `false` on any failure.
     */
    suspend fun uploadFile(
        ticket: LanTicketResponse,
        file: File,
        mimeType: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val lan = ticket.lanAccel?.takeIf { it.isUsable() || (scheme == "http" && it.enabled && it.addresses.isNotEmpty()) }
            ?: return@withContext false
        if (ticket.ticketId.isBlank() || ticket.secret.isBlank() || !file.isFile) return@withContext false
        if (file.length() > LanAccelScope.MAX_LAN_FILE_BYTES) return@withContext false

        val http = buildClient(lan.spkiFingerprint, readTimeoutSeconds = 60L)
        val ticketHeader = "${ticket.ticketId}.${ticket.secret}"
        val mediaType = mimeType.ifBlank { "application/octet-stream" }.toMediaTypeOrNull()

        val started = TimeSource.Monotonic.markNow()
        for (addr in lan.addresses) {
            val remainingMs = connectBudgetMs - started.elapsedNow().inWholeMilliseconds
            if (remainingMs <= 0) break
            val url = runCatching {
                HttpUrl.Builder()
                    .scheme(scheme)
                    .host(addr)
                    .port(lan.port)
                    .addPathSegments("lan/v1/transfers")
                    .addPathSegment(ticket.ticketId)
                    .build()
            }.getOrNull() ?: continue
            val request = Request.Builder()
                .url(url)
                .header(HEADER_LAN_TICKET, ticketHeader)
                .put(file.asRequestBody(mediaType))
                .build()
            try {
                http.newBuilder().connectTimeout(remainingMs, TimeUnit.MILLISECONDS).build()
                    .newCall(request).execute().use { response ->
                    if (response.isSuccessful) return@withContext true
                    if (response.code == 401 || response.code == 410) return@withContext false
                }
            } catch (_: IOException) {
                // Try next advertised address; fast fallback if unreachable.
            }
        }
        false
    }

    /**
     * Streams `GET /lan/v1/transfers/{ticketId}` directly into [destFile].
     * Returns `true` on HTTP 2xx, `false` otherwise.
     */
    suspend fun downloadFile(
        ticket: LanTicketResponse,
        destFile: File,
        maxBytes: Long = LanAccelScope.MAX_LAN_FILE_BYTES,
    ): Boolean = withContext(Dispatchers.IO) {
        val lan = ticket.lanAccel?.takeIf { it.isUsable() || (scheme == "http" && it.enabled && it.addresses.isNotEmpty()) }
            ?: return@withContext false
        if (ticket.ticketId.isBlank() || ticket.secret.isBlank()) return@withContext false

        val http = buildClient(lan.spkiFingerprint, readTimeoutSeconds = 60L)
        val ticketHeader = "${ticket.ticketId}.${ticket.secret}"

        val started = TimeSource.Monotonic.markNow()
        for (addr in lan.addresses) {
            val remainingMs = connectBudgetMs - started.elapsedNow().inWholeMilliseconds
            if (remainingMs <= 0) break
            val url = runCatching {
                HttpUrl.Builder()
                    .scheme(scheme)
                    .host(addr)
                    .port(lan.port)
                    .addPathSegments("lan/v1/transfers")
                    .addPathSegment(ticket.ticketId)
                    .build()
            }.getOrNull() ?: continue
            val request = Request.Builder()
                .url(url)
                .header(HEADER_LAN_TICKET, ticketHeader)
                .get()
                .build()
            try {
                http.newBuilder().connectTimeout(remainingMs, TimeUnit.MILLISECONDS).build()
                    .newCall(request).execute().use { response ->
                    if (response.code == 401 || response.code == 410) return@withContext false
                    if (!response.isSuccessful) return@use
                    val body = response.body
                    val contentLen = body.contentLength()
                    if (contentLen > maxBytes) return@withContext false
                    destFile.parentFile?.mkdirs()
                    val tmp = File(destFile.parentFile, "${destFile.name}.lan.tmp")
                    try {
                        var totalRead = 0L
                        val source = body.source()
                        tmp.sink().buffer().use { out ->
                            val buf = okio.Buffer()
                            while (true) {
                                val read = source.read(buf, 8192L)
                                if (read == -1L) break
                                totalRead += read
                                if (totalRead > maxBytes) {
                                    throw IOException("LAN download exceeded limit")
                                }
                                out.write(buf, read)
                            }
                        }
                        if (destFile.exists()) destFile.delete()
                        if (!tmp.renameTo(destFile)) {
                            tmp.copyTo(destFile, overwrite = true)
                            tmp.delete()
                        }
                        return@withContext true
                    } catch (_: IOException) {
                        tmp.delete()
                    }
                }
            } catch (_: IOException) {
                // Fast fallback to next address or cloud.
            }
        }
        false
    }

    /**
     * Fetches a single JPEG screen frame via `GET /lan/v1/screen/{ticketId}?maxEdgePx=1280`.
     */
    suspend fun fetchScreenFrame(
        ticket: LanTicketResponse,
        maxEdgePx: Int = 1280,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val lan = ticket.lanAccel?.takeIf { it.isUsable() || (scheme == "http" && it.enabled && it.addresses.isNotEmpty()) }
            ?: return@withContext null
        if (ticket.ticketId.isBlank() || ticket.secret.isBlank()) return@withContext null

        val http = buildClient(lan.spkiFingerprint, readTimeoutSeconds = 6L)
        val ticketHeader = "${ticket.ticketId}.${ticket.secret}"
        val clampedEdge = maxEdgePx.coerceIn(256, 2048)

        val started = TimeSource.Monotonic.markNow()
        for (addr in lan.addresses) {
            val remainingMs = connectBudgetMs - started.elapsedNow().inWholeMilliseconds
            if (remainingMs <= 0) break
            val url = runCatching {
                HttpUrl.Builder()
                    .scheme(scheme)
                    .host(addr)
                    .port(lan.port)
                    .addPathSegments("lan/v1/screen")
                    .addPathSegment(ticket.ticketId)
                    .addQueryParameter("maxEdgePx", clampedEdge.toString())
                    .build()
            }.getOrNull() ?: continue
            val request = Request.Builder()
                .url(url)
                .header(HEADER_LAN_TICKET, ticketHeader)
                .get()
                .build()
            try {
                http.newBuilder().callTimeout(remainingMs, TimeUnit.MILLISECONDS).build()
                    .newCall(request).execute().use { response ->
                    if (response.code == 401 || response.code == 410) return@withContext null
                    if (!response.isSuccessful) return@use
                    val body = response.body
                    if (body.source().request(RelayContract.MAX_DECODED_BYTES.toLong() + 1L)) {
                        return@withContext null
                    }
                    val bytes = body.bytes()
                    if (bytes.isNotEmpty()) return@withContext bytes
                }
            } catch (_: IOException) {
                // Try next address.
            }
        }
        null
    }

    companion object {
        const val HEADER_LAN_TICKET = "X-Amber-Lan-Ticket"
        const val LARGE_FILE_LAN_REQUIRED_MESSAGE = "文件超过 8 MB，请在与 Mac 处于同一局域网时重试"
    }
}
