package app.amber.feature.macgateway

import android.net.Network
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/**
 * Abstract full-duplex message transport underneath [PeerDirectSession].
 * Production uses [SocketPeerDirectWebSocketTransport] (RFC 6455 over mTLS 1.3);
 * JVM unit tests can use either real localhost TLS 1.3 sockets or in-memory channels.
 */
interface PeerDirectTransport {
    val isClient: Boolean
    val peerCertificate: X509Certificate
    suspend fun sendText(utf8: ByteArray)
    suspend fun sendBinary(bytes: ByteArray)
    suspend fun receive(): RawMessage?
    suspend fun close(code: Int = 1000, reason: String = "")

    sealed interface RawMessage {
        data class Text(val bytes: ByteArray) : RawMessage
        data class Binary(val bytes: ByteArray) : RawMessage
    }
}

/**
 * Minimal, strict RFC 6455 WebSocket transport over mutual-TLS 1.3 [SSLSocket].
 * - Zero proxy, zero redirect, zero permessage-deflate compression, zero cleartext fallback.
 * - Caps reassembled message size BEFORE allocating memory (close 1009 on overflow).
 * - Enforces RFC 6455 masking rules and RSV=0 (close 1002 on protocol violation).
 */
class SocketPeerDirectWebSocketTransport private constructor(
    private val socket: SSLSocket,
    override val isClient: Boolean,
    override val peerCertificate: X509Certificate,
    private val input: BufferedInputStream,
    private val output: BufferedOutputStream,
) : PeerDirectTransport {

    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private val rng = SecureRandom()

    override suspend fun sendText(utf8: ByteArray) = withContext(Dispatchers.IO) {
        if (utf8.size > PeerDirectWire.MAX_TEXT_FRAME_BYTES) {
            throw PeerDirectWire.WireException(
                PeerDirectWire.WireErrorKind.MESSAGE_TOO_BIG,
                "Outbound text frame too large",
            )
        }
        writeFrame(OPCODE_TEXT, utf8)
    }

    override suspend fun sendBinary(bytes: ByteArray) = withContext(Dispatchers.IO) {
        if (bytes.size > MAX_BINARY_FRAME_BYTES) {
            throw PeerDirectWire.WireException(
                PeerDirectWire.WireErrorKind.MESSAGE_TOO_BIG,
                "Outbound binary frame too large",
            )
        }
        writeFrame(OPCODE_BINARY, bytes)
    }

    override suspend fun receive(): PeerDirectTransport.RawMessage? = withContext(Dispatchers.IO) {
        var activeOpcode = -1
        val assembled = ByteArrayOutputStream()
        var currentMaxBytes = 0

        while (!closed.get()) {
            val b0 = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                return@withContext null
            }
            if (b0 == -1) return@withContext null
            val b1 = readByteOrEof()

            val fin = (b0 and 0x80) != 0
            val rsv = b0 and 0x70
            if (rsv != 0) {
                closeBlocking(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "rsv_bits_forbidden")
                throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Non-zero RSV bits")
            }
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            // RFC 6455 §5.1: server must receive masked frames from client; client must receive unmasked from server.
            val expectedMasked = !isClient
            if (masked != expectedMasked) {
                closeBlocking(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "mask_mismatch")
                throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "WebSocket mask violation")
            }

            val payloadLen = readPayloadLength(b1 and 0x7F)
            val maskKey = if (masked) readFully(4) else null

            val isControl = (opcode and 0x08) != 0
            if (isControl) {
                if (!fin || payloadLen > 125L) {
                    closeBlocking(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "invalid_control_frame")
                    throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Invalid control frame")
                }
                val ctrlPayload = readFully(payloadLen.toInt())
                if (maskKey != null) unmaskInPlace(ctrlPayload, maskKey)
                when (opcode) {
                    OPCODE_CLOSE -> {
                        closeBlocking(1000, "")
                        return@withContext null
                    }
                    OPCODE_PING -> {
                        runCatching { writeFrame(OPCODE_PONG, ctrlPayload) }
                    }
                    OPCODE_PONG -> Unit
                    else -> {
                        closeBlocking(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "unknown_control_opcode")
                        throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Unknown control opcode")
                    }
                }
                continue
            }

            when (opcode) {
                OPCODE_TEXT, OPCODE_BINARY -> {
                    if (activeOpcode != -1) {
                        closeBlocking(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "interleaved_data_frame")
                        throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Interleaved data frame")
                    }
                    activeOpcode = opcode
                    currentMaxBytes = if (opcode == OPCODE_TEXT) PeerDirectWire.MAX_TEXT_FRAME_BYTES else MAX_BINARY_FRAME_BYTES
                    assembled.reset()
                }
                OPCODE_CONTINUATION -> {
                    if (activeOpcode == -1) {
                        closeBlocking(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "unexpected_continuation")
                        throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Unexpected continuation")
                    }
                }
                else -> {
                    closeBlocking(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "unknown_data_opcode")
                    throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Unknown data opcode")
                }
            }

            // Enforce size limit BEFORE allocating payload buffer!
            if (payloadLen < 0L || payloadLen > currentMaxBytes.toLong() ||
                assembled.size().toLong() + payloadLen > currentMaxBytes.toLong()
            ) {
                closeBlocking(PeerDirectWire.WS_CLOSE_MESSAGE_TOO_BIG, "message_too_big")
                throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.MESSAGE_TOO_BIG, "WebSocket frame exceeds limit")
            }

            val chunk = readFully(payloadLen.toInt())
            if (maskKey != null) unmaskInPlace(chunk, maskKey)
            assembled.write(chunk)

            if (fin) {
                val full = assembled.toByteArray()
                val msgOpcode = activeOpcode
                activeOpcode = -1
                assembled.reset()
                return@withContext if (msgOpcode == OPCODE_TEXT) {
                    PeerDirectTransport.RawMessage.Text(full)
                } else {
                    PeerDirectTransport.RawMessage.Binary(full)
                }
            }
        }
        null
    }

    override suspend fun close(code: Int, reason: String) = withContext(Dispatchers.IO) {
        closeBlocking(code, reason)
    }

    private fun closeBlocking(code: Int, reason: String) {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            val reasonBytes = reason.toByteArray(Charsets.UTF_8).take(100).toByteArray()
            val payload = ByteArray(2 + reasonBytes.size)
            payload[0] = ((code ushr 8) and 0xFF).toByte()
            payload[1] = (code and 0xFF).toByte()
            System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
            writeFrame(OPCODE_CLOSE, payload)
        }
        runCatching { socket.close() }
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            if (closed.get() && opcode != OPCODE_CLOSE) throw IOException("WebSocket closed")
            output.write(0x80 or (opcode and 0x0F))
            val maskBit = if (isClient) 0x80 else 0x00
            val len = payload.size
            when {
                len <= 125 -> output.write(maskBit or len)
                len <= 65535 -> {
                    output.write(maskBit or 126)
                    output.write((len ushr 8) and 0xFF)
                    output.write(len and 0xFF)
                }
                else -> {
                    output.write(maskBit or 127)
                    val lenLong = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        output.write(((lenLong ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            if (isClient) {
                val mask = ByteArray(4).also(rng::nextBytes)
                output.write(mask)
                val masked = ByteArray(len)
                for (i in 0 until len) {
                    masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
                output.write(masked)
            } else {
                output.write(payload)
            }
            output.flush()
        }
    }

    private fun readByteOrEof(): Int {
        val v = input.read()
        if (v == -1) throw EOFException("Unexpected EOF in WebSocket frame")
        return v
    }

    private fun readPayloadLength(len7: Int): Long = when (len7) {
        in 0..125 -> len7.toLong()
        126 -> {
            val b0 = readByteOrEof()
            val b1 = readByteOrEof()
            ((b0 shl 8) or b1).toLong()
        }
        127 -> {
            var acc = 0L
            for (i in 0 until 8) {
                acc = (acc shl 8) or readByteOrEof().toLong()
            }
            if (acc < 0L) throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Invalid 64-bit length")
            acc
        }
        else -> throw PeerDirectWire.WireException(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR, "Invalid length")
    }

    private fun readFully(length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) throw EOFException("Unexpected EOF while reading WebSocket payload")
            read += n
        }
        return buf
    }

    private fun unmaskInPlace(data: ByteArray, mask: ByteArray) {
        for (i in data.indices) {
            data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
    }

    companion object {
        private const val OPCODE_CONTINUATION = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_BINARY_FRAME_BYTES =
            PeerDirectWire.BINARY_HEADER_BYTES + PeerDirectWire.MAX_SCREEN_FRAME_PAYLOAD_BYTES
        private const val MAX_HTTP_HEADER_BYTES = 8192

        suspend fun dialTls13(
            host: String,
            port: Int,
            sslContext: SSLContext,
            network: Network? = null,
            connectTimeoutMs: Int = PeerDirectContract.HANDSHAKE_TIMEOUT_MS.toInt(),
        ): SocketPeerDirectWebSocketTransport = withContext(Dispatchers.IO) {
            val timeout = connectTimeoutMs.coerceAtLeast(100)
            val rawSocket: Socket = network?.socketFactory?.createSocket() ?: Socket()
            try {
                rawSocket.tcpNoDelay = true
                rawSocket.connect(InetSocketAddress(host, port), timeout)
                val sslSocket = sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
                sslSocket.tcpNoDelay = true
                sslSocket.enabledProtocols = arrayOf("TLSv1.3")
                sslSocket.useClientMode = true
                sslSocket.soTimeout = timeout
                sslSocket.startHandshake()
                val peerCert = sslSocket.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: throw IOException("Missing peer TLS certificate")
                val input = BufferedInputStream(sslSocket.inputStream, 65536)
                val output = BufferedOutputStream(sslSocket.outputStream, 65536)
                performClientUpgrade(host, port, input, output)
                sslSocket.soTimeout = 0
                SocketPeerDirectWebSocketTransport(
                    socket = sslSocket,
                    isClient = true,
                    peerCertificate = peerCert,
                    input = input,
                    output = output,
                )
            } catch (error: Throwable) {
                runCatching { rawSocket.close() }
                throw error
            }
        }

        suspend fun acceptTls13(
            sslSocket: SSLSocket,
            handshakeTimeoutMs: Int = PeerDirectContract.HANDSHAKE_TIMEOUT_MS.toInt(),
        ): SocketPeerDirectWebSocketTransport = withContext(Dispatchers.IO) {
            try {
                sslSocket.tcpNoDelay = true
                sslSocket.enabledProtocols = arrayOf("TLSv1.3")
                sslSocket.useClientMode = false
                sslSocket.needClientAuth = true
                sslSocket.soTimeout = handshakeTimeoutMs.coerceAtLeast(100)
                sslSocket.startHandshake()
                val peerCert = sslSocket.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: throw IOException("Missing client TLS certificate")
                val input = BufferedInputStream(sslSocket.inputStream, 65536)
                val output = BufferedOutputStream(sslSocket.outputStream, 65536)
                performServerUpgrade(input, output)
                sslSocket.soTimeout = 0
                SocketPeerDirectWebSocketTransport(
                    socket = sslSocket,
                    isClient = false,
                    peerCertificate = peerCert,
                    input = input,
                    output = output,
                )
            } catch (error: Throwable) {
                runCatching { sslSocket.close() }
                throw error
            }
        }

        fun createServerSocket(
            sslContext: SSLContext,
            port: Int = PeerDirectContract.PORT,
        ): SSLServerSocket {
            val server = sslContext.serverSocketFactory.createServerSocket(port, 16) as SSLServerSocket
            server.reuseAddress = true
            server.enabledProtocols = arrayOf("TLSv1.3")
            server.needClientAuth = true
            return server
        }

        private fun performClientUpgrade(
            host: String,
            port: Int,
            input: InputStream,
            output: OutputStream,
        ) {
            val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
            val wsKey = Base64.getEncoder().encodeToString(nonce)
            val cleanHost = host.substringBefore('%')
            val hostHeader = if (':' in cleanHost && !cleanHost.startsWith('[')) "[$cleanHost]:$port" else "$cleanHost:$port"
            val req = buildString {
                append("GET / HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("\r\n")
            }
            output.write(req.toByteArray(Charsets.US_ASCII))
            output.flush()

            val headerBlock = readHttpHeaderBlock(input)
            val lines = headerBlock.split("\r\n")
            val statusLine = lines.firstOrNull().orEmpty()
            if (!statusLine.startsWith("HTTP/1.1 101")) {
                throw IOException("WebSocket upgrade rejected: $statusLine")
            }
            val headers = parseHeaders(lines.drop(1))
            if (!headers["upgrade"].equals("websocket", ignoreCase = true)) {
                throw IOException("Missing Upgrade: websocket header")
            }
            if (!headers["sec-websocket-extensions"].isNullOrBlank()) {
                throw IOException("WebSocket compression/extensions are forbidden")
            }
            val expectedAccept = computeWebSocketAccept(wsKey)
            if (headers["sec-websocket-accept"] != expectedAccept) {
                throw IOException("Invalid Sec-WebSocket-Accept")
            }
        }

        private fun performServerUpgrade(
            input: InputStream,
            output: OutputStream,
        ) {
            val headerBlock = readHttpHeaderBlock(input)
            val lines = headerBlock.split("\r\n")
            val reqLine = lines.firstOrNull().orEmpty().split(' ')
            if (reqLine.size < 3 || reqLine[0] != "GET" || reqLine[1] != "/" || !reqLine[2].startsWith("HTTP/1.1")) {
                output.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                throw IOException("Invalid WebSocket request line")
            }
            val headers = parseHeaders(lines.drop(1))
            val wsKey = headers["sec-websocket-key"]?.trim()
            val version = headers["sec-websocket-version"]?.trim()
            if (wsKey.isNullOrEmpty() || version != "13" ||
                !headers["upgrade"].equals("websocket", ignoreCase = true)
            ) {
                output.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                throw IOException("Invalid WebSocket upgrade headers")
            }
            val accept = computeWebSocketAccept(wsKey)
            val resp = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: ").append(accept).append("\r\n")
                append("\r\n")
            }
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        private fun readHttpHeaderBlock(input: InputStream): String {
            val out = ByteArrayOutputStream()
            var matchState = 0
            while (out.size() < MAX_HTTP_HEADER_BYTES) {
                val b = input.read()
                if (b == -1) throw EOFException("EOF during WebSocket HTTP upgrade")
                out.write(b)
                matchState = when {
                    matchState == 0 && b == '\r'.code -> 1
                    matchState == 1 && b == '\n'.code -> 2
                    matchState == 2 && b == '\r'.code -> 3
                    matchState == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matchState == 4) {
                    return String(out.toByteArray(), Charsets.US_ASCII).removeSuffix("\r\n\r\n")
                }
            }
            throw IOException("WebSocket upgrade headers exceeded $MAX_HTTP_HEADER_BYTES bytes")
        }

        private fun parseHeaders(lines: List<String>): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            for (line in lines) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                map[key] = value
            }
            return map
        }

        private fun computeWebSocketAccept(wsKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((wsKey + WS_GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }
    }
}

enum class PeerDirectSessionState {
    HANDSHAKING,
    READY,
    CLOSED,
}

data class PeerDirectLocalHelloConfig(
    val localDeviceId: String,
    val localName: String,
    val platform: String = DeviceToolContract.PLATFORM_ANDROID,
    val features: List<String>,
    val tools: List<String>,
    val consent: Map<String, Boolean>,
    val toolSpecs: List<JsonObject>? = null,
)

interface PeerDirectSessionCallbacks {
    suspend fun onReady(session: PeerDirectSession) {}
    suspend fun onClosed(session: PeerDirectSession, reason: String) {}
    suspend fun onRpcRequest(session: PeerDirectSession, frame: PeerDirectWire.RpcRequest) {}
    suspend fun onRpcProgress(session: PeerDirectSession, frame: PeerDirectWire.RpcProgress) {}
    suspend fun onRpcResponse(session: PeerDirectSession, frame: PeerDirectWire.RpcResponse) {}
    suspend fun onScreenSubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenSubscribe) {}
    suspend fun onScreenAck(session: PeerDirectSession, frame: PeerDirectWire.ScreenAck) {}
    suspend fun onScreenUnsubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenUnsubscribe) {}
    suspend fun onTransferInit(session: PeerDirectSession, frame: PeerDirectWire.TransferInit) {}
    suspend fun onTransferAck(session: PeerDirectSession, frame: PeerDirectWire.TransferAck) {}
    suspend fun onTransferCommit(session: PeerDirectSession, frame: PeerDirectWire.TransferCommit) {}
    suspend fun onTransferCancel(session: PeerDirectSession, frame: PeerDirectWire.TransferCancel) {}
    suspend fun onBinaryFrame(session: PeerDirectSession, frame: PeerDirectWire.BinaryFrame) {}
    fun hasPendingRpc(session: PeerDirectSession): Boolean = false
}

/**
 * Authenticated, full-duplex Peer Direct v1 WebSocket session (Contract §2, §3, §4.2, §4.4).
 *
 * - Executes mutual `hello` + `hello_ack` signature verification pinned to the TLS leaf cert.
 * - Strictly refuses any business frame before `READY` (`localAckSent && peerAckVerified`).
 * - Priority-serialized single-in-flight writer: control frames > alternating transfer chunk / latest screen frame.
 * - Adaptive liveness probes: 15s/5s idle, 500ms/1,200ms while RPC is pending.
 */
class PeerDirectSession(
    val sessionId: String = PeerDirectWire.generateUuidV4(),
    val domain: PeerDirectDomainKey,
    val identity: PeerDirectIdentityMaterial,
    private val trustStore: PeerDirectTrustStore,
    private val nonceCache: PeerDirectNonceCache,
    private val transport: PeerDirectTransport,
    private val localHelloProvider: (targetPeerId: String) -> PeerDirectLocalHelloConfig,
    private val callbacks: PeerDirectSessionCallbacks,
    private val scope: CoroutineScope,
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val nonceGenerator: () -> String = { PeerDirectCrypto.generateNonceBase64() },
) {
    private val _state = MutableStateFlow(PeerDirectSessionState.HANDSHAKING)
    val state: StateFlow<PeerDirectSessionState> = _state.asStateFlow()

    val isDialer: Boolean get() = transport.isClient

    @Volatile
    var peerDeviceId: String = ""
        private set

    @Volatile
    var peerHello: PeerDirectWire.Hello? = null
        private set

    @Volatile
    var dialerDeviceId: String = ""
        private set

    @Volatile
    var dialerNonceRaw: ByteArray = ByteArray(0)
        private set

    @Volatile
    var lastRttMs: Long? = null
        private set

    private val readyDeferred = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)
    private val pingSeqCounter = AtomicLong(0L)

    // Liveness tracking (monotonic clock)
    private val lastValidInboundMonoMs = AtomicLong(monoMs())
    private val lastOutboundMonoMs = AtomicLong(monoMs())
    private val pingMutex = Mutex()
    private var outstandingPingSeq: Long? = null
    private var outstandingPingSentAtMonoMs: Long = 0L

    // Fair single-in-flight writer queues: control > transfer chunk / conflated latest screen frame
    private val controlQueue = ConcurrentLinkedQueue<OutboundItem>()
    private val transferQueue = ConcurrentLinkedQueue<OutboundItem>()
    private val latestScreenFrame = AtomicReference<OutboundItem?>(null)
    private val writerSignal = Channel<Unit>(Channel.CONFLATED)
    private var lastDataWasTransfer = false

    private var readerJob: Job? = null
    private var writerJob: Job? = null
    private var heartbeatJob: Job? = null

    private sealed interface OutboundItem {
        val completion: CompletableDeferred<Unit>
        data class Text(val bytes: ByteArray, override val completion: CompletableDeferred<Unit>) : OutboundItem
        data class Binary(val bytes: ByteArray, override val completion: CompletableDeferred<Unit>) : OutboundItem
    }

    /**
     * Runs the cryptographic `hello` / `hello_ack` handshake bound to [handshakeTimeoutMs].
     * Transitions to [PeerDirectSessionState.READY] only after both our `hello_ack` is sent
     * and the peer's `hello_ack` signature & nonce pass verification.
     */
    suspend fun startAndAwaitReady(
        handshakeTimeoutMs: Long = PeerDirectContract.HANDSHAKE_TIMEOUT_MS,
    ) {
        try {
            val peerCert = transport.peerCertificate
            PeerDirectCrypto.validateSelfSignedP256LeafCert(peerCert, nowMs())
            val peerPin = PeerDirectCrypto.spkiSha256(peerCert.publicKey)
            val trustedPeer = trustStore.findByPin(domain, peerPin)
                ?: throw SecurityException("Unknown peer SPKI pin")
            if (trustedPeer.deviceId == domain.localDeviceId) {
                throw SecurityException("Peer certificate matches local deviceId")
            }
            peerDeviceId = trustedPeer.deviceId

            val localConfig = localHelloProvider(trustedPeer.deviceId)
            val localNonce = nonceGenerator()
            val localNonceRaw = PeerDirectCrypto.decodeNonceStrict(localNonce)
                ?: throw IllegalStateException("Generated invalid nonce")

            val localHello = PeerDirectWire.Hello(
                v = PeerDirectContract.VERSION,
                from = localConfig.localDeviceId,
                to = trustedPeer.deviceId,
                nonce = localNonce,
                platform = localConfig.platform,
                name = localConfig.localName,
                features = localConfig.features,
                tools = localConfig.tools,
                consent = localConfig.consent,
                toolSpecs = localConfig.toolSpecs,
            )
            val localHelloRaw = PeerDirectWire.encodeTextFrame(localHello)

            writerJob = scope.launch(Dispatchers.IO) { writerLoop() }
            readerJob = scope.launch(Dispatchers.IO) {
                runSessionReaderLoop(
                    expectedPeerId = trustedPeer.deviceId,
                    expectedPlatform = trustedPeer.platform.trim().lowercase(),
                    peerCert = peerCert,
                    localNonce = localNonce,
                    localNonceRaw = localNonceRaw,
                    localHelloRaw = localHelloRaw,
                )
            }

            withTimeout(handshakeTimeoutMs.coerceAtLeast(1L)) {
                enqueueControlText(localHelloRaw)
                readyDeferred.await()
            }
        } catch (error: Throwable) {
            close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "handshake_failed")
            throw error
        }

        heartbeatJob = scope.launch(Dispatchers.Default) { heartbeatLoop() }
        callbacks.onReady(this)
    }

    suspend fun sendControlFrame(frame: PeerDirectWire.Frame) {
        if (_state.value != PeerDirectSessionState.READY) {
            throw IOException("Session not READY")
        }
        val raw = PeerDirectWire.encodeTextFrame(frame)
        enqueueControlText(raw)
    }

    suspend fun sendTransferChunk(frame: PeerDirectWire.BinaryFrame) {
        if (_state.value != PeerDirectSessionState.READY) {
            throw IOException("Session not READY")
        }
        val raw = PeerDirectWire.encodeBinaryFrame(frame)
        val done = CompletableDeferred<Unit>()
        transferQueue.add(OutboundItem.Binary(raw, done))
        writerSignal.trySend(Unit)
        if (closed.get()) failQueuedItems(IOException("PeerDirectSession closed"))
        done.await()
    }

    /**
     * Enqueues a live screen frame in the single latest-frame slot (overwrites any unsent older frame).
     */
    suspend fun sendScreenFrame(frame: PeerDirectWire.BinaryFrame) {
        if (_state.value != PeerDirectSessionState.READY) {
            throw IOException("Session not READY")
        }
        val raw = PeerDirectWire.encodeBinaryFrame(frame)
        val done = CompletableDeferred<Unit>()
        val prev = latestScreenFrame.getAndSet(OutboundItem.Binary(raw, done))
        prev?.completion?.complete(Unit)
        writerSignal.trySend(Unit)
        if (closed.get()) failQueuedItems(IOException("PeerDirectSession closed"))
        done.await()
    }

    suspend fun close(code: Int = 1000, reason: String = "closed") {
        if (!closed.compareAndSet(false, true)) return
        _state.value = PeerDirectSessionState.CLOSED
        val err = IOException("PeerDirectSession closed: $reason")
        if (!readyDeferred.isCompleted) readyDeferred.completeExceptionally(err)
        failQueuedItems(err)
        heartbeatJob?.cancel()
        writerJob?.cancel()
        readerJob?.cancel()
        writerSignal.close()
        // This may be the reader or writer cancelling itself. Cleanup must still wake RPC and transfer waiters.
        withContext(NonCancellable) {
            runCatching { transport.close(code, reason) }
            callbacks.onClosed(this@PeerDirectSession, reason)
        }
    }

    private suspend fun enqueueControlText(rawUtf8: ByteArray) {
        if (closed.get()) throw IOException("Session closed")
        val done = CompletableDeferred<Unit>()
        controlQueue.add(OutboundItem.Text(rawUtf8, done))
        writerSignal.trySend(Unit)
        if (closed.get()) failQueuedItems(IOException("PeerDirectSession closed"))
        done.await()
    }

    private suspend fun writerLoop() {
        try {
            while (!closed.get()) {
                val next = pollNextOutbound()
                if (next == null) {
                    val sig = writerSignal.receiveCatching()
                    if (sig.isClosed) break
                    continue
                }
                try {
                    when (next) {
                        is OutboundItem.Text -> transport.sendText(next.bytes)
                        is OutboundItem.Binary -> transport.sendBinary(next.bytes)
                    }
                    lastOutboundMonoMs.set(monoMs())
                    next.completion.complete(Unit)
                } catch (error: Throwable) {
                    next.completion.completeExceptionally(error)
                    close(1006, "write_error")
                    break
                }
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        }
    }

    private fun pollNextOutbound(): OutboundItem? {
        // Priority 1: control frames always go first.
        controlQueue.poll()?.let { return it }
        // Priority 2: yield fairly between transfer chunks and the latest screen frame.
        return if (lastDataWasTransfer) {
            val screen = latestScreenFrame.getAndSet(null)
            if (screen != null) {
                lastDataWasTransfer = false
                screen
            } else {
                transferQueue.poll()?.also { lastDataWasTransfer = true }
            }
        } else {
            val chunk = transferQueue.poll()
            if (chunk != null) {
                lastDataWasTransfer = true
                chunk
            } else {
                latestScreenFrame.getAndSet(null)?.also { lastDataWasTransfer = false }
            }
        }
    }

    private fun failQueuedItems(error: Throwable) {
        while (true) {
            controlQueue.poll()?.completion?.completeExceptionally(error) ?: break
        }
        while (true) {
            transferQueue.poll()?.completion?.completeExceptionally(error) ?: break
        }
        latestScreenFrame.getAndSet(null)?.completion?.completeExceptionally(error)
    }

    private suspend fun runSessionReaderLoop(
        expectedPeerId: String,
        expectedPlatform: String,
        peerCert: X509Certificate,
        localNonce: String,
        localNonceRaw: ByteArray,
        localHelloRaw: ByteArray,
    ) {
        var receivedPeerHello: PeerDirectWire.Hello? = null
        var receivedPeerHelloRaw: ByteArray? = null
        var localAckSent = false
        var peerAckVerified = false

        try {
            while (!closed.get()) {
                val rawMsg = transport.receive() ?: break
                lastValidInboundMonoMs.set(monoMs())

                when (rawMsg) {
                    is PeerDirectTransport.RawMessage.Binary -> {
                        if (_state.value != PeerDirectSessionState.READY) {
                            close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "binary_before_ready")
                            return
                        }
                        val bin = PeerDirectWire.decodeBinaryFrame(rawMsg.bytes)
                        callbacks.onBinaryFrame(this, bin)
                    }
                    is PeerDirectTransport.RawMessage.Text -> {
                        val frame = PeerDirectWire.decodeTextFrame(rawMsg.bytes)
                        if (_state.value != PeerDirectSessionState.READY) {
                            when (frame) {
                                is PeerDirectWire.Hello -> {
                                    if (receivedPeerHello != null) {
                                        close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "duplicate_hello")
                                        return
                                    }
                                    if (frame.v != PeerDirectContract.VERSION ||
                                        frame.from != expectedPeerId ||
                                        frame.platform != expectedPlatform ||
                                        frame.to != domain.localDeviceId ||
                                        frame.from == frame.to
                                    ) {
                                        close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "hello_identity_mismatch")
                                        return
                                    }
                                    val peerNonceRaw = PeerDirectCrypto.decodeNonceStrict(frame.nonce)
                                    if (peerNonceRaw == null || !nonceCache.checkAndConsume(expectedPeerId, frame.nonce)) {
                                        close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "nonce_replay_or_invalid")
                                        return
                                    }
                                    val peerRaw = frame.rawUtf8 ?: rawMsg.bytes
                                    receivedPeerHello = frame
                                    receivedPeerHelloRaw = peerRaw
                                    peerHello = frame
                                    if (isDialer) {
                                        dialerDeviceId = domain.localDeviceId
                                        dialerNonceRaw = localNonceRaw
                                    } else {
                                        dialerDeviceId = expectedPeerId
                                        dialerNonceRaw = peerNonceRaw
                                    }

                                    // Sign: amber-peer/1 || 0x00 || SHA256(ourHelloRaw) || SHA256(peerHelloRaw)
                                    val sig = PeerDirectCrypto.signHandshake(
                                        privateKey = identity.privateKey,
                                        signerHelloRawUtf8 = localHelloRaw,
                                        peerHelloRawUtf8 = peerRaw,
                                    )
                                    val ackRaw = PeerDirectWire.encodeTextFrame(
                                        PeerDirectWire.HelloAck(nonce = frame.nonce, sig = sig),
                                    )
                                    enqueueControlText(ackRaw)
                                    localAckSent = true
                                    if (peerAckVerified) {
                                        _state.value = PeerDirectSessionState.READY
                                        readyDeferred.complete(Unit)
                                    }
                                }
                                is PeerDirectWire.HelloAck -> {
                                    val peerRaw = receivedPeerHelloRaw
                                    if (peerRaw == null || peerAckVerified) {
                                        close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "unexpected_hello_ack")
                                        return
                                    }
                                    if (frame.nonce != localNonce) {
                                        close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "hello_ack_nonce_mismatch")
                                        return
                                    }
                                    // Peer signed: amber-peer/1 || 0x00 || SHA256(peerHelloRaw) || SHA256(localHelloRaw)
                                    val ok = PeerDirectCrypto.verifyHandshake(
                                        peerPublicKey = peerCert.publicKey,
                                        signerHelloRawUtf8 = peerRaw,
                                        peerHelloRawUtf8 = localHelloRaw,
                                        signatureBase64 = frame.sig,
                                    )
                                    if (!ok) {
                                        close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "hello_ack_signature_invalid")
                                        return
                                    }
                                    peerAckVerified = true
                                    if (localAckSent) {
                                        _state.value = PeerDirectSessionState.READY
                                        readyDeferred.complete(Unit)
                                    }
                                }
                                else -> {
                                    close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "business_frame_before_ready")
                                    return
                                }
                            }
                        } else {
                            dispatchReadyTextFrame(frame)
                        }
                    }
                }
            }
        } catch (wire: PeerDirectWire.WireException) {
            close(wire.kind.wsCloseCode, wire.message ?: "wire_error")
        } catch (_: CancellationException) {
            // Normal cancel
        } catch (error: Throwable) {
            close(1006, error.javaClass.simpleName)
        } finally {
            if (!closed.get()) {
                close(1000, "eof")
            }
        }
    }

    private suspend fun dispatchReadyTextFrame(frame: PeerDirectWire.Frame) {
        when (frame) {
            is PeerDirectWire.Hello, is PeerDirectWire.HelloAck -> {
                close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "duplicate_handshake_frame")
            }
            is PeerDirectWire.Ping -> {
                val raw = PeerDirectWire.encodeTextFrame(PeerDirectWire.Pong(frame.seq))
                enqueueControlText(raw)
            }
            is PeerDirectWire.Pong -> {
                pingMutex.withLock {
                    if (outstandingPingSeq == frame.seq) {
                        lastRttMs = (monoMs() - outstandingPingSentAtMonoMs).coerceAtLeast(0L)
                        outstandingPingSeq = null
                    }
                }
            }
            is PeerDirectWire.RpcRequest -> callbacks.onRpcRequest(this, frame)
            is PeerDirectWire.RpcProgress -> callbacks.onRpcProgress(this, frame)
            is PeerDirectWire.RpcResponse -> callbacks.onRpcResponse(this, frame)
            is PeerDirectWire.ScreenSubscribe -> callbacks.onScreenSubscribe(this, frame)
            is PeerDirectWire.ScreenAck -> callbacks.onScreenAck(this, frame)
            is PeerDirectWire.ScreenUnsubscribe -> callbacks.onScreenUnsubscribe(this, frame)
            is PeerDirectWire.TransferInit -> callbacks.onTransferInit(this, frame)
            is PeerDirectWire.TransferAck -> callbacks.onTransferAck(this, frame)
            is PeerDirectWire.TransferCommit -> callbacks.onTransferCommit(this, frame)
            is PeerDirectWire.TransferCancel -> callbacks.onTransferCancel(this, frame)
        }
    }

    private suspend fun heartbeatLoop() {
        try {
            while (scope.isActive && !closed.get() && _state.value == PeerDirectSessionState.READY) {
                val activeRpc = callbacks.hasPendingRpc(this)
                val pollStepMs = if (activeRpc) 150L else 1_000L
                delay(pollStepMs)
                if (closed.get() || _state.value != PeerDirectSessionState.READY) break

                val now = monoMs()
                val lastIn = lastValidInboundMonoMs.get()
                val lastTraffic = maxOf(lastIn, lastOutboundMonoMs.get())
                val probeInterval = if (activeRpc) {
                    PeerDirectContract.ACTIVE_RPC_PROBE_INTERVAL_MS
                } else {
                    PeerDirectContract.IDLE_PING_INTERVAL_MS
                }
                val probeTimeout = if (activeRpc) {
                    PeerDirectContract.ACTIVE_RPC_PROBE_TIMEOUT_MS
                } else {
                    PeerDirectContract.IDLE_PING_TIMEOUT_MS
                }

                var shouldCloseReason: String? = null
                var pingToSend: Long? = null
                pingMutex.withLock {
                    val inflight = outstandingPingSeq
                    if (inflight != null) {
                        val silenceSinceProbe = now - maxOf(outstandingPingSentAtMonoMs, lastIn)
                        if (lastIn >= outstandingPingSentAtMonoMs) {
                            // Valid inbound arrived after probe; link is alive.
                            outstandingPingSeq = null
                        } else if (now - outstandingPingSentAtMonoMs >= probeTimeout && silenceSinceProbe >= probeTimeout) {
                            shouldCloseReason = if (activeRpc) "active_rpc_probe_timeout" else "idle_ping_timeout"
                        }
                    } else {
                        val quietDuration = if (activeRpc) now - lastIn else now - lastTraffic
                        if (quietDuration >= probeInterval) {
                            val nextSeq = pingSeqCounter.incrementAndGet()
                            if (nextSeq >= 4_294_967_290L) {
                                shouldCloseReason = "ping_seq_overflow"
                            } else {
                                outstandingPingSeq = nextSeq
                                outstandingPingSentAtMonoMs = now
                                pingToSend = nextSeq
                            }
                        }
                    }
                }
                val closeReason = shouldCloseReason
                if (closeReason != null) {
                    close(1001, closeReason)
                    break
                }
                pingToSend?.let { seq ->
                    runCatching {
                        enqueueControlText(PeerDirectWire.encodeTextFrame(PeerDirectWire.Ping(seq)))
                    }.onFailure {
                        close(1006, "ping_send_failed")
                    }
                }
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        }
    }

    companion object {
        /**
         * Contract §3 deterministic tie-breaker when two READY sessions to the same peer coexist.
         * Returns `true` if [candidate] should replace [existing].
         */
        fun shouldPreferCandidate(existing: PeerDirectSession, candidate: PeerDirectSession): Boolean {
            val idCmp = compareUnsignedBytes(
                candidate.dialerDeviceId.toByteArray(Charsets.UTF_8),
                existing.dialerDeviceId.toByteArray(Charsets.UTF_8),
            )
            if (idCmp != 0) return idCmp < 0
            val nonceCmp = compareUnsignedBytes(candidate.dialerNonceRaw, existing.dialerNonceRaw)
            return nonceCmp < 0
        }

        private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
            val minLen = minOf(a.size, b.size)
            for (i in 0 until minLen) {
                val ai = a[i].toInt() and 0xFF
                val bi = b[i].toInt() and 0xFF
                if (ai != bi) return ai.compareTo(bi)
            }
            return a.size.compareTo(b.size)
        }
    }
}
