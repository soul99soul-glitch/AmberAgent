package app.amber.feature.macgateway

import kotlin.math.roundToLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class DeviceEventsPollState {
    IDLE,
    POLLING,
    CONNECTED,
    UNSUPPORTED,
}

data class DeviceEventsPollStatus(
    val state: DeviceEventsPollState = DeviceEventsPollState.IDLE,
    val lastSeq: Long = 0L,
    val lastSuccessAtMs: Long? = null,
) {
    val isLive: Boolean get() = state == DeviceEventsPollState.CONNECTED
    val isUnsupported: Boolean get() = state == DeviceEventsPollState.UNSUPPORTED
}

interface DeviceEventsTransport {
    suspend fun pollDeviceEvents(
        sinceSeq: Long,
        waitSeconds: Int = CrossDeviceContinuityContract.DEFAULT_EVENTS_WAIT_SECONDS,
    ): DeviceEventsResponse
}

class MacGatewayClientDeviceEventsTransport(
    val client: MacGatewayClient,
) : DeviceEventsTransport {
    override suspend fun pollDeviceEvents(
        sinceSeq: Long,
        waitSeconds: Int,
    ): DeviceEventsResponse = client.pollDeviceEvents(
        sinceSeq = sinceSeq,
        waitSeconds = waitSeconds,
    )
}

/**
 * Foreground long-poll consumer for `GET /v2/devices/self/events?sinceSeq=...&wait=25`:
 * - Auto-connects while foregrounded and attached to a paired Cloud gateway.
 * - Immediately pauses (cancels in-flight HTTP call) on background.
 * - On foreground resume, immediately catches up (`wait=0` catch-up tick + invokes [onForegroundResume])
 *   and then continues steady `wait=25` long-polling.
 * - Exponential backoff (`1s -> 2s -> 4s -> 8s -> 15s` ±20% jitter) on transient failures.
 * - Silently degrades to `UNSUPPORTED` on HTTP 404/501 for older cloud daemons.
 */
class DeviceEventsLongPollCoordinator(
    private val scope: CoroutineScope,
    private val onEvent: suspend (DeviceEventsTransport, DeviceEvent) -> Unit,
    private val onForegroundResume: suspend (DeviceEventsTransport) -> Unit = {},
    private val onUnsupported: suspend (DeviceEventsTransport) -> Unit = {},
    private val onUnauthorized: suspend (DeviceEventsTransport) -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val waitSeconds: Int = CrossDeviceContinuityContract.DEFAULT_EVENTS_WAIT_SECONDS,
    private val backoffProvider: (Int) -> Long = { attempt -> backoffDelayMs(attempt) },
) {
    private val _status = MutableStateFlow(DeviceEventsPollStatus())
    val status: StateFlow<DeviceEventsPollStatus> = _status.asStateFlow()

    private val lock = Any()
    private var transport: DeviceEventsTransport? = null
    private var foreground: Boolean = false
    private var backgroundKeepOpen: Boolean = false
    private var generation: Long = 0L
    private var lastSeq: Long = 0L
    private var pollJob: Job? = null

    fun attach(nextTransport: DeviceEventsTransport, isForeground: Boolean) = synchronized(lock) {
        val changed = transport !== nextTransport
        transport = nextTransport
        foreground = isForeground
        if (changed) {
            generation++
            pollJob?.cancel()
            pollJob = null
            lastSeq = 0L
            _status.value = DeviceEventsPollStatus(
                state = DeviceEventsPollState.IDLE,
                lastSeq = 0L,
                lastSuccessAtMs = null,
            )
        }
        reconcileLocked(triggerCatchUp = changed && isForeground)
    }

    fun detach() = synchronized(lock) {
        generation++
        transport = null
        lastSeq = 0L
        pollJob?.cancel()
        pollJob = null
        _status.value = DeviceEventsPollStatus(
            state = DeviceEventsPollState.IDLE,
            lastSeq = 0L,
            lastSuccessAtMs = null,
        )
    }

    fun setForeground(isForeground: Boolean) = synchronized(lock) {
        if (foreground == isForeground) return@synchronized
        foreground = isForeground
        reconcileLocked(triggerCatchUp = isForeground)
    }

    /** Keeps device-event polling active in background while local approvals await remote decisions. */
    fun setBackgroundKeepOpen(keepOpen: Boolean) = synchronized(lock) {
        if (backgroundKeepOpen == keepOpen) return@synchronized
        backgroundKeepOpen = keepOpen
        reconcileLocked(triggerCatchUp = keepOpen)
    }

    private fun reconcileLocked(triggerCatchUp: Boolean) {
        val activeTransport = transport
        if (activeTransport == null || (!foreground && !backgroundKeepOpen)) {
            generation++
            pollJob?.cancel()
            pollJob = null
            if (_status.value.state != DeviceEventsPollState.UNSUPPORTED) {
                _status.value = _status.value.copy(state = DeviceEventsPollState.IDLE)
            }
            return
        }
        if (_status.value.state == DeviceEventsPollState.UNSUPPORTED) return
        if (pollJob?.isActive == true) return
        val expectedGen = ++generation
        pollJob = scope.launch {
            if (triggerCatchUp) {
                launch {
                    try {
                        if (isCurrent(expectedGen)) onForegroundResume(activeTransport)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // An unavailable checkpoint snapshot does not stop event delivery.
                    }
                }
            }
            runLoop(activeTransport, expectedGen, initialCatchUp = triggerCatchUp)
        }
    }

    private suspend fun runLoop(
        activeTransport: DeviceEventsTransport,
        expectedGen: Long,
        initialCatchUp: Boolean,
    ) {
        var attempt = 0
        var needCatchUp = initialCatchUp
        while (currentCoroutineContext().isActive && isCurrent(expectedGen)) {
            updateStatus(expectedGen) { current ->
                if (current.state == DeviceEventsPollState.CONNECTED) current
                else current.copy(state = DeviceEventsPollState.POLLING)
            }
            val cursor = synchronized(lock) { lastSeq }
            val effectiveWait = if (needCatchUp) 0 else waitSeconds.coerceIn(0, CrossDeviceContinuityContract.MAX_EVENTS_WAIT_SECONDS)
            try {
                val response = activeTransport.pollDeviceEvents(
                    sinceSeq = cursor,
                    waitSeconds = effectiveWait,
                )
                if (!isCurrent(expectedGen)) break
                if (response.latestSeq < cursor) {
                    // The daemon keeps its cursor in memory. Re-read from zero to recover
                    // events whose new sequence numbers are below our old cursor.
                    synchronized(lock) {
                        if (generation == expectedGen) {
                            lastSeq = 0L
                            _status.value = DeviceEventsPollStatus(state = DeviceEventsPollState.POLLING)
                        }
                    }
                    needCatchUp = true
                    continue
                }
                needCatchUp = false
                var deliveredSeq = cursor
                for (event in response.events.sortedBy { it.seq }) {
                    if (!isCurrent(expectedGen)) break
                    if (event.seq <= deliveredSeq) continue
                    onEvent(activeTransport, event)
                    deliveredSeq = event.seq
                    synchronized(lock) {
                        if (generation == expectedGen) lastSeq = deliveredSeq
                    }
                }
                val nextSeq = maxOf(deliveredSeq, response.latestSeq)
                attempt = 0
                synchronized(lock) {
                    if (generation == expectedGen) {
                        if (nextSeq > lastSeq) lastSeq = nextSeq
                        _status.value = DeviceEventsPollStatus(
                            state = DeviceEventsPollState.CONNECTED,
                            lastSeq = lastSeq,
                            lastSuccessAtMs = nowMs(),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MacGatewayException.Unauthorized) {
                if (isCurrent(expectedGen)) {
                    onUnauthorized(activeTransport)
                }
                return
            } catch (error: Exception) {
                val isUnsupported = error is MacGatewayException.NotFound ||
                    (error is MacGatewayException.Server && (error.statusCode == 404 || error.statusCode == 501))
                if (isUnsupported) {
                    updateStatus(expectedGen) { current ->
                        current.copy(state = DeviceEventsPollState.UNSUPPORTED)
                    }
                    if (isCurrent(expectedGen)) onUnsupported(activeTransport)
                    return
                }
                if (!isCurrent(expectedGen)) break
                updateStatus(expectedGen) { current ->
                    current.copy(state = DeviceEventsPollState.IDLE)
                }
                val waitMs = backoffProvider(attempt)
                attempt++
                delay(waitMs)
            }
        }
    }

    private fun isCurrent(expectedGen: Long): Boolean = synchronized(lock) {
        generation == expectedGen && (foreground || backgroundKeepOpen) && transport != null
    }

    private fun updateStatus(expectedGen: Long, transform: (DeviceEventsPollStatus) -> DeviceEventsPollStatus) {
        synchronized(lock) {
            if (generation == expectedGen) {
                _status.value = transform(_status.value)
            }
        }
    }

    companion object {
        val BACKOFF_STEPS_MS: LongArray = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

        fun backoffDelayMs(attempt: Int, jitterUnit: Double = Random.nextDouble(-1.0, 1.0)): Long {
            val base = BACKOFF_STEPS_MS[attempt.coerceIn(0, BACKOFF_STEPS_MS.lastIndex)]
            val factor = 1.0 + jitterUnit.coerceIn(-1.0, 1.0) * 0.20
            return (base * factor).roundToLong().coerceAtLeast(250L)
        }
    }
}
