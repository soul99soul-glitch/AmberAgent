package app.amber.ai.provider.magpie

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress

@Serializable
data class MagpieRoute(
    val isMagpieGateway: Boolean = true,
    val lanPrimaryURL: String = "",
    val lanBackupURL: String = "",
    val publicTunnelURL: String = "",
) {
    fun normalized(key: String): MagpieRoute {
        fun normalize(value: String) = if (value.isBlank()) "" else normalizeMagpieURL(value).also {
            require(key.isNotBlank() || it.host.isLoopback()) { "请填写 Gateway Key" }
        }.toString()
        return copy(
            lanPrimaryURL = normalize(lanPrimaryURL),
            lanBackupURL = normalize(lanBackupURL),
            publicTunnelURL = normalize(publicTunnelURL),
        ).also { require(it.baseUrl.isNotEmpty()) { "请至少填写一个地址" } }
    }

    val baseUrl get() = lanPrimaryURL.ifEmpty { lanBackupURL.ifEmpty { publicTunnelURL } }

    internal fun candidates(cellular: Boolean) = buildList {
        if (!cellular) {
            if (lanPrimaryURL.isNotEmpty()) add(Node(lanPrimaryURL, Line.PRIMARY))
            if (lanBackupURL.isNotEmpty()) add(Node(lanBackupURL, Line.BACKUP))
        }
        if (publicTunnelURL.isNotEmpty()) add(Node(publicTunnelURL, Line.TUNNEL))
    }.distinctBy { it.url }
}

enum class Line(val timeoutMs: Long) { PRIMARY(600), BACKUP(600), TUNNEL(2500) }
internal data class Node(val url: String, val line: Line)

private fun String.isLoopback() = this == "localhost" || this == "127.0.0.1" || this == "::1"

private val dnsLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

internal fun normalizeMagpieURL(input: String): HttpUrl {
    val raw = input.trim()
    val url = requireNotNull(raw.toHttpUrlOrNull()) { "地址格式不正确" }
    require(raw.startsWith("${url.scheme}://", ignoreCase = true) &&
        raw.none { it.isWhitespace() || it == '\\' } &&
        url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null
    ) { "请填写不含凭据和参数的网关地址" }
    val host = url.host
    val local = when {
        host.isLoopback() -> true
        ':' in host -> {
            // HttpUrl has already parsed this as a literal IPv6 address. Never resolve a DNS name.
            val ip = InetAddress.getByName(host)
            ip.isLinkLocalAddress || (ip.address[0].toInt() and 0xfe) == 0xfc
        }
        host.all { it.isDigit() || it == '.' } -> {
            val parts = host.split('.')
            require(parts.size == 4 && parts.all {
                it.toIntOrNull() in 0..255 && it.toInt().toString() == it
            }) { "IP 地址无效" }
            val (a, b) = parts.map(String::toInt)
            a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 ||
                a == 169 && b == 254 || a == 100 && b in 64..127
        }
        else -> {
            require(host.length <= 253 && host.removeSuffix(".").split('.').all(dnsLabel::matches)) {
                "主机名无效"
            }
            host.endsWith(".local") || host.endsWith(".lan")
        }
    }
    require(url.isHttps || local) { "公网地址请使用 HTTPS" }
    var path = url.encodedPath.trimEnd('/')
    while (path.endsWith("/v1")) path = path.dropLast(3).trimEnd('/')
    return url.newBuilder().encodedPath("$path/v1").build()
}
