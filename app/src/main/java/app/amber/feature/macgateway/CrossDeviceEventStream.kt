package app.amber.feature.macgateway

import java.io.BufferedReader
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.decodeFromJsonElement

enum class CrossDeviceStreamConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    UNSUPPORTED,
}

data class CrossDeviceStreamStatus(
    val state: CrossDeviceStreamConnectionState = CrossDeviceStreamConnectionState.DISCONNECTED,
    val lastEventSeq: Long = 0L,
    val disconnectedSinceMs: Long? = null,
) {
    val isConnected: Boolean get() = state == CrossDeviceStreamConnectionState.CONNECTED
    val isUnsupported: Boolean get() = state == CrossDeviceStreamConnectionState.UNSUPPORTED

    fun shouldFallbackPoll(nowMs: Long, graceMs: Long = CrossDeviceEventStreamContract.FALLBACK_POLL_GRACE_MS): Boolean {
        if (state == CrossDeviceStreamConnectionState.CONNECTED) return false
        if (state == CrossDeviceStreamConnectionState.UNSUPPORTED) return true
        val since = disconnectedSinceMs ?: return true
        return (nowMs - since) >= graceMs
    }
}

object CrossDeviceEventStreamContract {
    const val READ_TIMEOUT_MS = 45_000L
    const val FALLBACK_POLL_GRACE_MS = 5_000L
    val RECONNECT_BACKOFF_STEPS_MS: LongArray = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

    fun backoffDelayMs(attempt: Int, jitterUnit: Double = Random.nextDouble(-1.0, 1.0)): Long {
        val base = RECONNECT_BACKOFF_STEPS_MS[attempt.coerceIn(0, RECONNECT_BACKOFF_STEPS_MS.lastIndex)]
        val factor = 1.0 + jitterUnit.coerceIn(-1.0, 1.0) * 0.20
        return (base * factor).roundToLong().coerceAtLeast(250L)
    }
}

data class SseRawFrame(
    val id: String? = null,
    val event: String? = null,
    val data: String = "",
)

/**
 * Stateful line-by-line SSE parser following RFC 8895 / Contract §2.2:
 * - Ignores comment lines (`: ping ...`) while still advancing stream liveness.
 * - Accumulates multi-line `data:` fields separated by `\n`.
 * - Dispatches a complete [SseRawFrame] on blank line.
 */
class SseFrameParser {
    private var id: String? = null
    private var event: String? = null
    private val dataLines = mutableListOf<String>()

    fun feedLine(rawLine: String): SseRawFrame? {
        val line = rawLine.removeSuffix("\r")
        if (line.isEmpty()) {
            if (id == null && event == null && dataLines.isEmpty()) return null
            val frame = SseRawFrame(
                id = id,
                event = event,
                data = dataLines.joinToString("\n"),
            )
            reset()
            return frame
        }
        if (line.startsWith(":")) {
            // Comment / heartbeat (`: ping <ms>`): keeps the socket alive without emitting an event.
            return null
        }
        val colonIndex = line.indexOf(':')
        val field: String
        val value: String
        if (colonIndex < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colonIndex)
            val afterColon = line.substring(colonIndex + 1)
            value = if (afterColon.startsWith(" ")) afterColon.substring(1) else afterColon
        }
        when (field) {
            "id" -> if ('\u0000' !in value) id = value.trim()
            "event" -> event = value.trim()
            "data" -> dataLines.add(value)
            else -> Unit
        }
        return null
    }

    fun reset() {
        id = null
        event = null
        dataLines.clear()
    }

    companion object {
        fun decodeEnvelope(frame: SseRawFrame): CrossDeviceEventEnvelope? {
            if (frame.data.isBlank()) return null
            val parsed = runCatching {
                MacGatewayJson.decodeFromString(CrossDeviceEventEnvelope.serializer(), frame.data)
            }.getOrNull() ?: return null
            val seqFromId = frame.id?.toLongOrNull() ?: 0L
            val resolvedSeq = if (parsed.eventSeq > 0L) parsed.eventSeq else seqFromId
            val resolvedType = parsed.type.ifBlank { frame.event.orEmpty() }
            if (resolvedType.isBlank()) return null
            return parsed.copy(eventSeq = resolvedSeq, type = resolvedType)
        }

        suspend fun readStream(
            reader: BufferedReader,
            onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
            onHeartbeat: () -> Unit = {},
        ) {
            val parser = SseFrameParser()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith(":")) {
                    onHeartbeat()
                    continue
                }
                val frame = parser.feedLine(line) ?: continue
                val envelope = decodeEnvelope(frame) ?: continue
                onEvent(envelope)
            }
        }
    }
}

interface CrossDeviceEventStreamTransport {
    suspend fun streamEvents(
        afterSeq: Long?,
        deviceState: String,
        onConnected: suspend () -> Unit,
        onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
    )
}

class MacGatewayClientEventStreamTransport(
    val client: MacGatewayClient,
) : CrossDeviceEventStreamTransport {
    override suspend fun streamEvents(
        afterSeq: Long?,
        deviceState: String,
        onConnected: suspend () -> Unit,
        onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
    ) {
        client.openEventStream(
            after = afterSeq,
            deviceState = deviceState,
            onConnected = onConnected,
            onEvent = onEvent,
        )
    }
}

/**
 * Manages the foreground real-time SSE connection (`GET /v2/events/stream`) per Contract §2.2:
 * - Closes on background unless waiting for a paired device approval.
 * - Uses exponential backoff `1s -> 2s -> 4s -> 8s -> 15s` (±20% jitter).
 * - Silently degrades to `UNSUPPORTED` on HTTP 404/501 so callers fall back to 10s inbox polling.
 */
class CrossDeviceEventStreamCoordinator(
    private val scope: CoroutineScope,
    private val onEvent: suspend (CrossDeviceEventStreamTransport, CrossDeviceEventEnvelope) -> Unit,
    private val onConnected: suspend (CrossDeviceEventStreamTransport) -> Unit = {},
    private val onUnsupported: suspend (CrossDeviceEventStreamTransport) -> Unit = {},
    private val onUnauthorized: suspend (CrossDeviceEventStreamTransport) -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val backoffProvider: (Int) -> Long = { attempt -> CrossDeviceEventStreamContract.backoffDelayMs(attempt) },
) {
    private val _status = MutableStateFlow(CrossDeviceStreamStatus())
    val status: StateFlow<CrossDeviceStreamStatus> = _status.asStateFlow()

    private val lock = Any()
    private var transport: CrossDeviceEventStreamTransport? = null
    private var foreground: Boolean = false
    private var backgroundKeepOpen: Boolean = false
    private var generation: Long = 0L
    private var lastEventSeq: Long = 0L
    private var streamJob: Job? = null

    fun attach(nextTransport: CrossDeviceEventStreamTransport, isForeground: Boolean) = synchronized(lock) {
        val changed = transport !== nextTransport
        transport = nextTransport
        foreground = isForeground
        if (changed) {
            generation++
            streamJob?.cancel()
            streamJob = null
            lastEventSeq = 0L
            _status.value = CrossDeviceStreamStatus(
                state = CrossDeviceStreamConnectionState.DISCONNECTED,
                lastEventSeq = 0L,
                disconnectedSinceMs = nowMs(),
            )
        }
        reconcileLocked()
    }

    fun detach() = synchronized(lock) {
        generation++
        transport = null
        lastEventSeq = 0L
        streamJob?.cancel()
        streamJob = null
        _status.value = CrossDeviceStreamStatus(
            state = CrossDeviceStreamConnectionState.DISCONNECTED,
            lastEventSeq = 0L,
            disconnectedSinceMs = null,
        )
    }

    fun setForeground(isForeground: Boolean) = synchronized(lock) {
        if (foreground == isForeground) return@synchronized
        foreground = isForeground
        // deviceState is a connection parameter. A kept stream must not advertise stale foreground presence.
        if (backgroundKeepOpen && streamJob != null) {
            generation++
            streamJob?.cancel()
            streamJob = null
        }
        reconcileLocked()
    }

    /** Keeps SSE open in background while local pending approvals await remote Cloud decisions. */
    fun setBackgroundKeepOpen(keepOpen: Boolean) = synchronized(lock) {
        if (backgroundKeepOpen == keepOpen) return@synchronized
        backgroundKeepOpen = keepOpen
        reconcileLocked()
    }

    fun updateCursor(seq: Long) = synchronized(lock) {
        if (seq > lastEventSeq) {
            lastEventSeq = seq
            _status.value = _status.value.copy(lastEventSeq = seq)
        }
    }

    fun resetCursor(latestEventSeq: Long) = synchronized(lock) {
        lastEventSeq = latestEventSeq.coerceAtLeast(0L)
        _status.value = _status.value.copy(lastEventSeq = lastEventSeq)
    }

    private fun reconcileLocked() {
        val activeTransport = transport
        if (activeTransport == null || (!foreground && !backgroundKeepOpen)) {
            generation++
            streamJob?.cancel()
            streamJob = null
            if (_status.value.state != CrossDeviceStreamConnectionState.UNSUPPORTED) {
                _status.value = _status.value.copy(
                    state = CrossDeviceStreamConnectionState.DISCONNECTED,
                    disconnectedSinceMs = nowMs(),
                )
            }
            return
        }
        if (_status.value.state == CrossDeviceStreamConnectionState.UNSUPPORTED) return
        if (streamJob?.isActive == true) return
        val expectedGen = ++generation
        streamJob = scope.launch {
            runLoop(activeTransport, expectedGen)
        }
    }

    private suspend fun runLoop(
        activeTransport: CrossDeviceEventStreamTransport,
        expectedGen: Long,
    ) {
        var attempt = 0
        while (scope.isActive && isCurrent(expectedGen)) {
            updateStatus(expectedGen) { current ->
                current.copy(
                    state = CrossDeviceStreamConnectionState.CONNECTING,
                    disconnectedSinceMs = current.disconnectedSinceMs ?: nowMs(),
                )
            }
            val (cursor, deviceState) = synchronized(lock) {
                lastEventSeq to if (foreground) {
                    CrossDeviceWave2Contract.FOREGROUND_ACTIVE
                } else {
                    CrossDeviceWave2Contract.FOREGROUND_BACKGROUND
                }
            }
            try {
                activeTransport.streamEvents(
                    afterSeq = cursor,
                    deviceState = deviceState,
                    onConnected = {
                        if (!isCurrent(expectedGen)) return@streamEvents
                        attempt = 0
                        updateStatus(expectedGen) { current ->
                            current.copy(
                                state = CrossDeviceStreamConnectionState.CONNECTED,
                                disconnectedSinceMs = null,
                            )
                        }
                        onConnected(activeTransport)
                    },
                    onEvent = { envelope ->
                        if (!isCurrent(expectedGen)) return@streamEvents
                        if (envelope.type != CrossDeviceEventType.STREAM_RESET &&
                            envelope.eventSeq > 0L && envelope.eventSeq <= synchronized(lock) { lastEventSeq }
                        ) return@streamEvents
                        onEvent(activeTransport, envelope)
                        synchronized(lock) {
                            if (generation != expectedGen) return@synchronized
                            if (envelope.type == CrossDeviceEventType.STREAM_RESET) {
                                val reset = runCatching {
                                    MacGatewayJson.decodeFromJsonElement(StreamResetEventPayload.serializer(), envelope.payload)
                                }.getOrNull()
                                resetCursor(reset?.latestEventSeq ?: envelope.eventSeq)
                            } else {
                                updateCursor(envelope.eventSeq)
                            }
                        }
                    },
                )
                // Clean EOF from server -> reconnect with backoff.
                if (!isCurrent(expectedGen)) break
                updateStatus(expectedGen) { current ->
                    current.copy(
                        state = CrossDeviceStreamConnectionState.DISCONNECTED,
                        disconnectedSinceMs = current.disconnectedSinceMs ?: nowMs(),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MacGatewayException.Unauthorized) {
                if (isCurrent(expectedGen)) {
                    onUnauthorized(activeTransport)
                }
                return
            } catch (error: Exception) {
                val is404 = error is MacGatewayException.NotFound ||
                    (error is MacGatewayException.Server && (error.statusCode == 404 || error.statusCode == 501))
                if (is404) {
                    updateStatus(expectedGen) { current ->
                        current.copy(
                            state = CrossDeviceStreamConnectionState.UNSUPPORTED,
                            disconnectedSinceMs = current.disconnectedSinceMs ?: nowMs(),
                        )
                    }
                    onUnsupported(activeTransport)
                    return
                }
                if (!isCurrent(expectedGen)) break
                updateStatus(expectedGen) { current ->
                    current.copy(
                        state = CrossDeviceStreamConnectionState.DISCONNECTED,
                        disconnectedSinceMs = current.disconnectedSinceMs ?: nowMs(),
                    )
                }
            }
            val waitMs = backoffProvider(attempt)
            attempt++
            delay(waitMs)
        }
    }

    private fun isCurrent(expectedGen: Long): Boolean = synchronized(lock) {
        generation == expectedGen && (foreground || backgroundKeepOpen) && transport != null
    }

    private fun updateStatus(expectedGen: Long, transform: (CrossDeviceStreamStatus) -> CrossDeviceStreamStatus) {
        synchronized(lock) {
            if (generation == expectedGen) {
                _status.value = transform(_status.value)
            }
        }
    }
}
