package app.amber.feature.macgateway

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CloudDeviceToolConnectionState {
    STOPPED,
    CONNECTING,
    LIVE,
    OFFLINE,
    UNSUPPORTED,
    REVOKED,
}

data class CloudDeviceToolLoopState(
    val connectionState: CloudDeviceToolConnectionState = CloudDeviceToolConnectionState.STOPPED,
    val handledCallsCount: Int = 0,
    val lastPollAtMs: Long? = null,
    val lastError: String? = null,
    val pairedDevices: List<DeviceCapabilitiesSnapshot> = emptyList(),
)

/**
 * Narrow transport seam for `DeviceToolMailbox` + `/v2/relay/items` so [CloudDeviceToolLoop]
 * can be unit-tested cleanly against fakes or local HTTP servers.
 */
interface CloudDeviceToolTransport {
    suspend fun putDeviceCapabilities(request: DeviceCapabilitiesRequest): DeviceCapabilitiesSnapshot
    suspend fun pollDeviceCalls(waitSeconds: Int): List<DeviceCallPollItem>
    suspend fun submitDeviceCallResult(callId: String, request: DeviceCallResultRequest): DeviceCallResultAck
    suspend fun listDeviceCapabilities(): List<DeviceCapabilitiesSnapshot>
    suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta
}

class MacGatewayClientDeviceToolTransport(
    val client: MacGatewayClient,
) : CloudDeviceToolTransport {
    override suspend fun putDeviceCapabilities(request: DeviceCapabilitiesRequest): DeviceCapabilitiesSnapshot =
        client.putDeviceCapabilities(request)

    override suspend fun pollDeviceCalls(waitSeconds: Int): List<DeviceCallPollItem> =
        client.pollDeviceCalls(waitSeconds)

    override suspend fun submitDeviceCallResult(
        callId: String,
        request: DeviceCallResultRequest,
    ): DeviceCallResultAck = client.submitDeviceCallResult(callId, request)

    override suspend fun listDeviceCapabilities(): List<DeviceCapabilitiesSnapshot> =
        client.listDeviceCapabilities()

    override suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta =
        client.createRelayItem(request)
}

/**
 * Lightweight long-poll daemon for `DeviceToolMailbox` (`device-tool/1`).
 *
 * - Announces `PUT /v2/devices/self/capabilities` on startup, reconnect, foreground activation, and consent change.
 * - Single-flight long-polls `GET /v2/devices/self/calls?wait=25` with bounded exponential backoff.
 * - Executes calls via [AndroidDeviceToolExecutor] (offloading `android_virtual_screen_run` to a single
 *   isolated background slot so fast calls never stall behind UI automation) and posts results to
 *   `POST /v2/devices/self/calls/{callId}/result`.
 */
class CloudDeviceToolLoop(
    private val scope: CoroutineScope,
    private val executor: AndroidDeviceToolExecutor,
    private val consentStore: DeviceToolConsentStore,
    private val appVersion: String,
    private val pollWaitSeconds: Int = DeviceToolContract.MAX_LONG_POLL_SECONDS,
    private val initialBackoffMs: Long = 2_000L,
    private val maxBackoffMs: Long = 30_000L,
    private val unsupportedRetryDelayMs: Long = 300_000L,
    private val onUnauthorized: suspend (CloudDeviceToolTransport) -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val _state = MutableStateFlow(CloudDeviceToolLoopState())
    val state: StateFlow<CloudDeviceToolLoopState> = _state.asStateFlow()

    private val lock = Any()
    private val sessionMutex = Mutex()
    private val generation = AtomicLong(0L)
    private val needsAnnouncement = AtomicBoolean(true)
    private val seenCallIds = LinkedHashSet<String>()

    @Volatile
    private var transport: CloudDeviceToolTransport? = null
    private var loopJob: Job? = null
    private val eventStreamLive = MutableStateFlow(false)
    private var streamBackgroundJob: Job? = null
    private val streamDispatchLock = Any()

    fun attach(nextTransport: CloudDeviceToolTransport) = synchronized(lock) {
        if (transport === nextTransport) return@synchronized
        seenCallIds.clear()
        transport = nextTransport
        eventStreamLive.value = false
        _state.value = CloudDeviceToolLoopState()
        restartLocked(nextTransport)
    }

    fun detach() = synchronized(lock) {
        generation.incrementAndGet()
        transport = null
        eventStreamLive.value = false
        loopJob?.cancel()
        loopJob = null
        synchronized(streamDispatchLock) {
            streamBackgroundJob?.cancel()
            streamBackgroundJob = null
        }
        seenCallIds.clear()
        _state.value = CloudDeviceToolLoopState()
    }

    /**
     * Coordinates with Phase 2 §2.2 SSE: while `GET /v2/events/stream` is connected, skip redundant
     * `GET /v2/devices/self/calls?wait=25` long-polling and accept calls via [onQueuedCallFromStream].
     * When SSE drops or returns 404, long-polling resumes automatically.
     */
    fun setEventStreamLive(live: Boolean) {
        val changed = eventStreamLive.value != live
        eventStreamLive.value = live
        if (changed && live) {
            synchronized(lock) {
                needsAnnouncement.set(true)
            }
        }
    }

    /** Dispatches an inbound `device_call.queued` frame delivered over SSE `GET /v2/events/stream`. */
    fun onQueuedCallFromStream(call: DeviceCallPollItem) {
        val (activeTransport, expectedGen) = synchronized(lock) {
            val t = transport ?: return
            if (!consentStore.state.value.enabled) return
            t to generation.get()
        }
        if (!rememberCall(expectedGen, call.callId)) return
        val toolName = call.tool.trim()
        val isLongVirtualOp = toolName == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN ||
            toolName == DeviceToolContract.TOOL_SCREEN_RECORD
        if (isLongVirtualOp) {
            synchronized(streamDispatchLock) {
                if (streamBackgroundJob?.isActive == true) {
                    scope.launch {
                        submitCallResult(activeTransport, expectedGen, call, executor.virtualScreenBusy(call))
                    }
                    return
                }
                streamBackgroundJob = scope.launch {
                    try {
                        handleCall(activeTransport, expectedGen, call)
                    } catch (_: MacGatewayException.Unauthorized) {
                        handleUnauthorized(activeTransport, expectedGen)
                    }
                }
            }
        } else {
            scope.launch {
                try {
                    handleCall(activeTransport, expectedGen, call)
                } catch (_: MacGatewayException.Unauthorized) {
                    handleUnauthorized(activeTransport, expectedGen)
                }
            }
        }
    }

    fun onConsentChanged() = synchronized(lock) {
        transport?.let(::restartLocked)
        Unit
    }

    fun onForeground() = synchronized(lock) {
        val current = transport ?: return@synchronized
        if (!eventStreamLive.value && loopJob?.isActive == true &&
            _state.value.connectionState in setOf(CloudDeviceToolConnectionState.CONNECTING, CloudDeviceToolConnectionState.LIVE)
        ) {
            needsAnnouncement.set(true)
        } else {
            restartLocked(current)
        }
    }

    private fun restartLocked(activeTransport: CloudDeviceToolTransport) {
        val gen = generation.incrementAndGet()
        loopJob?.cancel()
        val enabled = consentStore.state.value.enabled
        needsAnnouncement.set(true)
        _state.update {
            it.copy(
                connectionState = if (enabled) CloudDeviceToolConnectionState.CONNECTING else CloudDeviceToolConnectionState.STOPPED,
                lastError = null,
            )
        }
        loopJob = scope.launch {
            sessionMutex.withLock {
                if (generation.get() != gen) return@withLock
                try {
                    if (enabled) {
                        runLoop(activeTransport, gen)
                    } else {
                        activeTransport.putDeviceCapabilities(executor.buildCapabilitiesRequest(appVersion))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: MacGatewayException.Unauthorized) {
                    handleUnauthorized(activeTransport, gen)
                } catch (_: MacGatewayException) {
                    // Older gateways and temporary network errors must not start a disabled mailbox.
                } finally {
                    withContext(NonCancellable) { executor.closeRemoteVirtualScreen() }
                }
            }
        }
    }

    fun updatePairedDevices(client: MacGatewayClient, devices: List<DeviceCapabilitiesSnapshot>) = synchronized(lock) {
        if ((transport as? MacGatewayClientDeviceToolTransport)?.client === client) {
            _state.update { it.copy(pairedDevices = devices) }
        }
    }

    private suspend fun runLoop(
        activeTransport: CloudDeviceToolTransport,
        expectedGen: Long,
    ) = coroutineScope {
        var virtualRun: Job? = null
        val minimumBackoff = initialBackoffMs.coerceAtLeast(100L)
        var backoffMs = minimumBackoff
        while (isActive && generation.get() == expectedGen) {
            try {
                if (needsAnnouncement.getAndSet(false)) {
                    activeTransport.putDeviceCapabilities(executor.buildCapabilitiesRequest(appVersion))
                    // Capability listing was added after device-tool/1. Its absence doesn't disable polling.
                    try {
                        val devices = activeTransport.listDeviceCapabilities()
                        updateState(expectedGen) { it.copy(pairedDevices = devices) }
                    } catch (error: MacGatewayException) {
                        if (error is MacGatewayException.Unauthorized) throw error
                    }
                }
                if (generation.get() != expectedGen) break
                if (eventStreamLive.value) {
                    backoffMs = minimumBackoff
                    updateState(expectedGen) {
                        it.copy(connectionState = CloudDeviceToolConnectionState.LIVE, lastPollAtMs = nowMs(), lastError = null)
                    }
                    // Wait until SSE disconnects or a new announcement is needed; no redundant long-poll.
                    eventStreamLive.first { !it || needsAnnouncement.get() || generation.get() != expectedGen }
                    continue
                }
                val pollStarted = nowMs()
                val calls = activeTransport.pollDeviceCalls(pollWaitSeconds)
                if (generation.get() != expectedGen) break

                backoffMs = minimumBackoff
                updateState(expectedGen) {
                    it.copy(connectionState = CloudDeviceToolConnectionState.LIVE, lastPollAtMs = nowMs(), lastError = null)
                }

                for (call in calls) {
                    if (generation.get() != expectedGen) break
                    if (!rememberCall(expectedGen, call.callId)) continue
                    val toolName = call.tool.trim()
                    if (toolName == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN ||
                        toolName == DeviceToolContract.TOOL_SCREEN_RECORD
                    ) {
                        if (virtualRun?.isActive == true) {
                            submitCallResult(activeTransport, expectedGen, call, executor.virtualScreenBusy(call))
                        } else {
                            virtualRun = launch {
                                try {
                                    handleCall(activeTransport, expectedGen, call)
                                } catch (_: MacGatewayException.Unauthorized) {
                                    handleUnauthorized(activeTransport, expectedGen)
                                }
                            }
                        }
                    } else {
                        handleCall(activeTransport, expectedGen, call)
                    }
                }
                if (calls.isEmpty() && nowMs() - pollStarted < 250L) delay(250L)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: MacGatewayException.Unauthorized) {
                throw auth
            } catch (_: MacGatewayException.NotFound) {
                needsAnnouncement.set(true)
                updateState(expectedGen) {
                    it.copy(connectionState = CloudDeviceToolConnectionState.UNSUPPORTED, lastError = null)
                }
                delay(unsupportedRetryDelayMs.coerceAtLeast(1_000L))
            } catch (error: Exception) {
                needsAnnouncement.set(true)
                updateState(expectedGen) {
                    it.copy(connectionState = CloudDeviceToolConnectionState.OFFLINE, lastError = error.javaClass.simpleName)
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(maxBackoffMs.coerceAtLeast(backoffMs))
            }
        }
    }

    private fun rememberCall(expectedGen: Long, callId: String): Boolean = synchronized(lock) {
        if (generation.get() != expectedGen || !seenCallIds.add(callId)) return@synchronized false
        if (seenCallIds.size > 256) seenCallIds.remove(seenCallIds.first())
        true
    }

    private fun updateState(expectedGen: Long, transform: (CloudDeviceToolLoopState) -> CloudDeviceToolLoopState) =
        synchronized(lock) {
            if (generation.get() == expectedGen) _state.update(transform)
        }

    private suspend fun handleCall(
        activeTransport: CloudDeviceToolTransport,
        expectedGen: Long,
        call: DeviceCallPollItem,
    ) {
        val result = executor.execute(
            item = call,
            relayUploader = { request -> activeTransport.createRelayItem(request) },
        )
        updateState(expectedGen) { it.copy(handledCallsCount = it.handledCallsCount + 1) }
        submitCallResult(activeTransport, expectedGen, call, result)
    }

    private suspend fun submitCallResult(
        activeTransport: CloudDeviceToolTransport,
        expectedGen: Long,
        call: DeviceCallPollItem,
        result: DeviceCallResultRequest,
    ) {
        if (generation.get() != expectedGen) return
        try {
            activeTransport.submitDeviceCallResult(call.callId, executor.recheckConsent(call, result))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            throw auth
        } catch (error: MacGatewayException) {
            val retryable = error is MacGatewayException.Unreachable ||
                (error is MacGatewayException.Server && (error.statusCode ?: 0) >= 500)
            if (retryable && generation.get() == expectedGen &&
                (call.deadlineAt <= 0L || nowMs() < call.deadlineAt)
            ) {
                try {
                    activeTransport.submitDeviceCallResult(call.callId, executor.recheckConsent(call, result))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (retryError: MacGatewayException) {
                    if (retryError is MacGatewayException.Unauthorized) throw retryError
                }
            }
        }
    }

    private suspend fun handleUnauthorized(activeTransport: CloudDeviceToolTransport, expectedGen: Long) {
        val matched = synchronized(lock) {
            if (generation.get() != expectedGen) return@synchronized false
            generation.incrementAndGet()
            transport = null
            loopJob?.cancel()
            loopJob = null
            seenCallIds.clear()
            _state.value = CloudDeviceToolLoopState(connectionState = CloudDeviceToolConnectionState.REVOKED)
            true
        }
        if (matched) withContext(NonCancellable) { onUnauthorized(activeTransport) }
    }
}
