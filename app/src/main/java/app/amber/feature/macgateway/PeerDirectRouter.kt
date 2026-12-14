package app.amber.feature.macgateway

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

enum class PeerDirectCandidateSource {
    HOTSPOT_GATEWAY,
    NSD_MDNS,
    LAST_VERIFIED,
}

data class PeerDirectCandidate(
    val host: String,
    val port: Int = PeerDirectContract.PORT,
    val source: PeerDirectCandidateSource,
    val network: Network? = null,
)

data class PeerDirectConnectedPeer(
    val deviceId: String,
    val name: String,
    val platform: String,
    val features: List<String>,
    val tools: List<String>,
    val consent: Map<String, Boolean>,
    val toolSpecs: List<DeviceToolSpec>,
    val connectedAtMs: Long,
)

data class PeerDirectRoutedCallResult(
    val invocationId: String,
    val response: DeviceCallStatusResponse,
    val viaDirect: Boolean,
    val directTransferId: String? = null,
    val directScreenshotFile: File? = null,
    val redeliveredToCloud: Boolean = false,
)

sealed interface PeerDirectFileRouteResult {
    data class DeliveredDirect(val transferId: String, val sizeBytes: Long, val sha256: String) : PeerDirectFileRouteResult
    data class FallbackToCloudAllowed(val reason: String) : PeerDirectFileRouteResult
    data class CommitUnconfirmed(val transferId: String) : PeerDirectFileRouteResult
    data class FailedTerminal(val code: String, val message: String) : PeerDirectFileRouteResult
}

data class ExecutedToolWithArtifact(
    val result: DeviceCallResultRequest,
    val screenshotBytes: ByteArray? = null,
    val screenshotFilename: String = "virtual-screen.jpg",
    val runId: String? = null,
)

/**
 * Network & candidate filtering helpers for Hotspot Gateway reverse-dial and LAN discovery (Contract §3).
 */
object PeerDirectNetworkCandidates {
    fun isAllowedLocalUnicastAddress(
        address: InetAddress,
        localSelfAddresses: Set<InetAddress> = emptySet(),
    ): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress) return false
        if (address in localSelfAddresses) return false
        return when (address) {
            is Inet4Address -> {
                val b = address.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                val b3 = b[3].toInt() and 0xFF
                // Reject broadcast 255.255.255.255 and 0.x.x.x
                if (b0 == 0 || (b0 == 255 && b1 == 255 && (b[2].toInt() and 0xFF) == 255 && b3 == 255)) return false
                // RFC 1918 private (10/8, 172.16/12, 192.168/16) or link-local 169.254/16
                address.isSiteLocalAddress || address.isLinkLocalAddress
            }
            is Inet6Address -> {
                val b0 = address.address[0].toInt() and 0xFF
                val isUla = (b0 and 0xFE) == 0xFC // fc00::/7
                address.isLinkLocalAddress || isUla
            }
            else -> false
        }
    }

    /**
     * Converts Android `DhcpInfo.gateway` (little-endian 32-bit int) into an [Inet4Address].
     */
    fun ipv4FromLittleEndianInt(gatewayInt: Int): InetAddress? {
        if (gatewayInt == 0) return null
        val bytes = byteArrayOf(
            (gatewayInt and 0xFF).toByte(),
            ((gatewayInt ushr 8) and 0xFF).toByte(),
            ((gatewayInt ushr 16) and 0xFF).toByte(),
            ((gatewayInt ushr 24) and 0xFF).toByte(),
        )
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    /**
     * Extracts on-link gateway candidates from Android Wi-Fi [LinkProperties.getRoutes],
     * falling back to [legacyDhcpGatewayInt] on older APIs when no IPv4 default route gateway is listed.
     */
    fun extractGatewayCandidates(
        linkProperties: LinkProperties?,
        network: Network?,
        localSelfAddresses: Set<InetAddress>,
        legacyDhcpGatewayInt: Int? = null,
        port: Int = PeerDirectContract.PORT,
    ): List<PeerDirectCandidate> {
        val result = mutableListOf<PeerDirectCandidate>()
        val seenHosts = HashSet<String>()

        fun addIfAllowed(addr: InetAddress?) {
            if (addr == null) return
            if (!isAllowedLocalUnicastAddress(addr, localSelfAddresses)) return
            val host = addr.hostAddress?.takeIf { it.isNotBlank() } ?: return
            if (seenHosts.add(host)) {
                result += PeerDirectCandidate(
                    host = host,
                    port = port,
                    source = PeerDirectCandidateSource.HOTSPOT_GATEWAY,
                    network = network,
                )
            }
        }

        if (linkProperties != null) {
            for (route in linkProperties.routes) {
                if (route.isDefaultRoute && route.hasGateway()) {
                    addIfAllowed(route.gateway)
                }
            }
        }

        if (result.none { ':' !in it.host } && legacyDhcpGatewayInt != null) {
            addIfAllowed(ipv4FromLittleEndianInt(legacyDhcpGatewayInt))
        }
        return result
    }

    fun enumerateLocalInterfaceAddresses(): Set<InetAddress> = runCatching {
        val out = HashSet<InetAddress>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching out
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                out.add(addrs.nextElement())
            }
        }
        out
    }.getOrDefault(emptySet())
}

// =============================================================================
// §5.2 Execution-Side Unique Deduplication Arbiter & Shared Rate Limiter
// =============================================================================

/**
 * Single authoritative execution arbiter for ALL inbound device tool calls on Android
 * (Peer Direct, Cloud SSE, Cloud long-poll) enforcing Contract §5.2:
 *
 * - Key `K = (domainKey, requesterDeviceId, localDeviceId, invocationId)`.
 * - Persists `RUNNING` atomically BEFORE invoking the executor; transitions surviving `RUNNING`
 *   entries to `UNKNOWN` on process restart (zero re-execution across crash).
 * - Deduplicates concurrent/duplicate arrivals of `K` BEFORE rate-limiting and virtual-screen
 *   busy checks so direct+cloud races execute side effects strictly once.
 * - Shares cached screenshot bytes across channels (binary direct transfer vs targeted cloud relay)
 *   without ever re-running tap/screenshot.
 */
class PeerDirectInvocationArbiter(
    private val storageFile: File? = null,
    private val artifactCacheDir: File? = null,
    private val consentProvider: () -> DeviceToolConsentState,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onRemoteRunAuthorized: (domainKey: String, requesterDeviceId: String, invocationId: String, runId: String) -> Unit = { _, _, _, _ -> },
    private val remoteStopValidator: ((domainKey: String, requesterDeviceId: String, runId: String?) -> String?)? = null,
    private val persistFailureInjector: (() -> Boolean)? = null,
) {
    @Serializable
    enum class EntryState {
        RUNNING,
        TERMINAL,
        UNKNOWN,
    }

    @Serializable
    private data class PersistedEntry(
        val key: String,
        val state: EntryState,
        val requestHash: String,
        val tool: String,
        val requesterDeviceId: String,
        val deadlineAt: Long,
        val resultStatus: String? = null,
        val resultPayload: JsonElement? = null,
        val durationMs: Long = 0L,
        val cachedScreenshotPath: String? = null,
        val cachedScreenshotFilename: String? = null,
        val runId: String? = null,
    )

    @Serializable
    private data class PersistedLedger(
        val entries: Map<String, PersistedEntry> = emptyMap(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, PersistedEntry>()
    private val inFlightByKey = HashMap<String, CompletableDeferred<ExecutedToolWithArtifact>>()
    private val virtualScreenMutex = Mutex()
    @Volatile private var activeVirtualKey: String? = null

    // Shared per-(requester, local) rate limiter: concurrency 2, normal 6/60s, interactive 30/60s
    private val rateLock = Any()
    private val activeCountByPair = HashMap<String, Int>()
    private val normalTimestampsByPair = HashMap<String, ArrayDeque<Long>>()
    private val interactiveTimestampsByPair = HashMap<String, ArrayDeque<Long>>()

    init {
        loadAndRecoverRunningAsUnknown()
    }

    data class InboundExecutionRequest(
        val domainKey: String,
        val localDeviceId: String,
        val requesterDeviceId: String?,
        val invocationId: String?,
        val callId: String,
        val tool: String,
        val rawArgs: JsonObject,
        val deadlineAt: Long,
        val viaDirect: Boolean,
    )

    /**
     * Normalizes inbound arguments consistently across Direct and Cloud channels (§4.2):
     * - `screen.snapshot`: forces `targetDeviceId = requesterDeviceId` (cannot target third party).
     * - `android_virtual_screen_screenshot`: forces `uploadToRelay = false`.
     */
    fun normalizeInboundArgs(
        tool: String,
        args: JsonObject,
        requesterDeviceId: String?,
    ): JsonObject {
        val trimmedTool = tool.trim()
        return when (trimmedTool) {
            DeviceToolContract.TOOL_SCREEN_SNAPSHOT -> {
                if (requesterDeviceId.isNullOrBlank()) args else {
                    JsonObject(args + ("targetDeviceId" to JsonPrimitive(requesterDeviceId)))
                }
            }
            DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT -> {
                JsonObject(args + ("uploadToRelay" to JsonPrimitive(false)))
            }
            else -> args
        }
    }

    suspend fun executeOrJoin(
        request: InboundExecutionRequest,
        onAccepted: suspend () -> Unit = {},
        executorBlock: suspend (normalizedItem: DeviceCallPollItem) -> ExecutedToolWithArtifact,
    ): ExecutedToolWithArtifact {
        val tool = request.tool.trim()
        val now = nowMs()

        // 1. Calls carrying invocationId MUST have an authenticated requesterDeviceId (§5.2)
        if (request.invocationId != null && request.requesterDeviceId.isNullOrBlank()) {
            return ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_ERROR,
                    result = buildJsonObject { put("error", "missing_requester_identity") },
                    durationMs = 0L,
                ),
            )
        }

        // 2. Enforce static direct/redelivery tool allowlist intersection (§4.2)
        if (request.viaDirect && tool !in PeerDirectContract.DIRECT_ANDROID_TOOLS) {
            return ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_UNSUPPORTED,
                    result = buildJsonObject { put("error", "tool_not_allowed_direct") },
                    durationMs = 0L,
                ),
            )
        }

        // 3. Enforce consent before claiming
        val consentKey = DeviceToolContract.consentKeyForTool(tool)
            ?: return ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_UNSUPPORTED,
                    result = buildJsonObject { put("error", "unsupported_tool") },
                    durationMs = 0L,
                ),
            )
        if (!consentProvider().isAllowed(consentKey)) {
            return ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_DENIED,
                    result = buildJsonObject { put("error", "consent_denied") },
                    durationMs = 0L,
                ),
            )
        }

        // 3b. Enforce targeted remote stop ownership for android_virtual_screen_run(action=stop) (§6)
        if (tool == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN &&
            ((request.rawArgs["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() == "stop") &&
            request.requesterDeviceId != null
        ) {
            val requestedRunId = ((request.rawArgs["runId"] ?: request.rawArgs["run_id"]) as? JsonPrimitive)
                ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            if (request.viaDirect && requestedRunId == null) {
                return ExecutedToolWithArtifact(
                    DeviceCallResultRequest(
                        status = DeviceToolContract.STATUS_DENIED,
                        result = buildJsonObject { put("error", "run_id_required") },
                        durationMs = 0L,
                    ),
                )
            }
            val stopDeny = remoteStopValidator?.invoke(request.domainKey, request.requesterDeviceId, requestedRunId)
            if (stopDeny != null) {
                return ExecutedToolWithArtifact(
                    DeviceCallResultRequest(
                        status = DeviceToolContract.STATUS_DENIED,
                        result = buildJsonObject { put("error", stopDeny) },
                        durationMs = 0L,
                    ),
                )
            }
        }

        // 4. Validate deadlineAt (§5.2)
        if (request.deadlineAt > 0L) {
            if (now >= request.deadlineAt) {
                return ExecutedToolWithArtifact(
                    DeviceCallResultRequest(
                        status = DeviceToolContract.STATUS_ERROR,
                        result = buildJsonObject { put("error", "call_expired") },
                        durationMs = 0L,
                    ),
                )
            }
            val maxAllowedWindow = PeerDirectContract.defaultDeadlineWindowMs(tool) + DEADLINE_SKEW_TOLERANCE_MS
            if (request.invocationId != null && request.deadlineAt - now > maxAllowedWindow) {
                return ExecutedToolWithArtifact(
                    DeviceCallResultRequest(
                        status = DeviceToolContract.STATUS_ERROR,
                        result = buildJsonObject { put("error", "invalid_deadline") },
                        durationMs = 0L,
                    ),
                )
            }
        }

        val normalizedArgs = normalizeInboundArgs(tool, request.rawArgs, request.requesterDeviceId)
        val effectiveDeadline = if (request.deadlineAt > 0L) {
            request.deadlineAt
        } else {
            now + PeerDirectContract.defaultDeadlineWindowMs(tool)
        }

        // Legacy call without invocationId -> no cross-channel K ledger, still shares rate limits & virtual mutex
        val invocationId = request.invocationId
        val requesterId = request.requesterDeviceId
        if (invocationId == null || requesterId == null) {
            return executeLegacyWithRateLimit(
                requesterId = requesterId ?: "cloud-legacy",
                localDeviceId = request.localDeviceId,
                item = DeviceCallPollItem(
                    callId = request.callId,
                    tool = tool,
                    args = normalizedArgs,
                    deadlineAt = effectiveDeadline,
                ),
                onAccepted = onAccepted,
                executorBlock = executorBlock,
            )
        }

        val key = "${request.domainKey}|$requesterId|${request.localDeviceId}|$invocationId"
        val reqHash = canonicalRequestHash(tool, normalizedArgs, effectiveDeadline)

        // 5. Atomic claim or join in serialized transaction
        var claimedDeferred: CompletableDeferred<ExecutedToolWithArtifact>? = null
        var joinDeferred: CompletableDeferred<ExecutedToolWithArtifact>? = null
        var immediateReplay: ExecutedToolWithArtifact? = null

        mutex.withLock {
            pruneExpiredLocked(now)
            val existing = entries[key]
            if (existing != null) {
                if (existing.requestHash != reqHash) {
                    return ExecutedToolWithArtifact(
                        DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_ERROR,
                            result = buildJsonObject { put("error", "invocation_conflict") },
                            durationMs = 0L,
                        ),
                    )
                }
                when (existing.state) {
                    EntryState.UNKNOWN -> {
                        return ExecutedToolWithArtifact(
                            DeviceCallResultRequest(
                                status = DeviceToolContract.STATUS_ERROR,
                                result = buildJsonObject { put("error", "invocation_unknown") },
                                durationMs = 0L,
                            ),
                        )
                    }
                    EntryState.TERMINAL -> {
                        immediateReplay = reconstructTerminal(existing, consentKey)
                    }
                    EntryState.RUNNING -> {
                        val existingInFlight = inFlightByKey[key]
                        if (existingInFlight != null) {
                            joinDeferred = existingInFlight
                        } else {
                            // Running entry with no in-flight deferred => unknown
                            entries[key] = existing.copy(state = EntryState.UNKNOWN)
                            persistLocked()
                            return ExecutedToolWithArtifact(
                                DeviceCallResultRequest(
                                    status = DeviceToolContract.STATUS_ERROR,
                                    result = buildJsonObject { put("error", "invocation_unknown") },
                                    durationMs = 0L,
                                ),
                            )
                        }
                    }
                }
            } else {
                // First claim: check rate limit & virtual screen busy BEFORE persisting RUNNING
                val rateError = tryAcquireRateLimit(requesterId, request.localDeviceId, tool, normalizedArgs, now)
                if (rateError != null) {
                    return ExecutedToolWithArtifact(
                        DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_ERROR,
                            result = buildJsonObject { put("error", rateError) },
                            durationMs = 0L,
                        ),
                    )
                }
                val isVirtualOp = isVirtualScreenOperation(tool)
                if (isVirtualOp && !virtualScreenMutex.tryLock()) {
                    releaseConcurrencySlot(requesterId, request.localDeviceId)
                    return ExecutedToolWithArtifact(
                        DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_ERROR,
                            result = buildJsonObject { put("reason", "device_busy") },
                            durationMs = 0L,
                        ),
                    )
                }
                if (isVirtualOp) activeVirtualKey = key

                // Persist RUNNING atomically BEFORE invoking executor (if write fails, do NOT execute!)
                val runningEntry = PersistedEntry(
                    key = key,
                    state = EntryState.RUNNING,
                    requestHash = reqHash,
                    tool = tool,
                    requesterDeviceId = requesterId,
                    deadlineAt = effectiveDeadline,
                )
                entries[key] = runningEntry
                val persisted = persistLocked()
                if (!persisted) {
                    entries.remove(key)
                    if (isVirtualOp) {
                        activeVirtualKey = null
                        virtualScreenMutex.unlock()
                    }
                    releaseConcurrencySlot(requesterId, request.localDeviceId)
                    return ExecutedToolWithArtifact(
                        DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_ERROR,
                            result = buildJsonObject { put("error", "ledger_persist_failed") },
                            durationMs = 0L,
                        ),
                    )
                }
                val def = CompletableDeferred<ExecutedToolWithArtifact>()
                inFlightByKey[key] = def
                claimedDeferred = def
            }
        }

        // Case A: Replay terminal result after re-checking current consent
        immediateReplay?.let { replayed ->
            onAccepted()
            return replayed
        }

        // Case B: Join existing RUNNING execution (never re-executes, never double-charges rate limit)
        joinDeferred?.let { inflight ->
            onAccepted()
            val outcome = inflight.await()
            return recheckConsentForOutcome(outcome, consentKey)
        }

        // Case C: We are the sole claimer — execute once, persist TERMINAL, then wake all waiters!
        val ownDeferred = requireNotNull(claimedDeferred)
        val isVirtualOp = isVirtualScreenOperation(tool)
        onAccepted()

        val executed: ExecutedToolWithArtifact = try {
            val pollItem = DeviceCallPollItem(
                callId = invocationId,
                tool = tool,
                args = normalizedArgs,
                deadlineAt = effectiveDeadline,
                invocationId = invocationId,
                requesterDeviceId = requesterId,
            )
            executorBlock(pollItem)
        } catch (cancelled: CancellationException) {
            // If the execution itself is cancelled (process shutdown/unpair), mark UNKNOWN so it won't re-run.
            val unknown = ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_ERROR,
                    result = buildJsonObject { put("error", "invocation_unknown") },
                    durationMs = 0L,
                ),
            )
            mutex.withLock {
                entries[key]?.let { entries[key] = it.copy(state = EntryState.UNKNOWN) }
                inFlightByKey.remove(key)
                persistLocked()
            }
            ownDeferred.complete(unknown)
            if (isVirtualOp) {
                activeVirtualKey = null
                virtualScreenMutex.unlock()
            }
            releaseConcurrencySlot(requesterId, request.localDeviceId)
            throw cancelled
        } catch (_: Throwable) {
            ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_ERROR,
                    result = buildJsonObject { put("error", "tool_execution_failed") },
                    durationMs = 0L,
                ),
            )
        } finally {
            if (isVirtualOp && activeVirtualKey == key) {
                activeVirtualKey = null
                if (virtualScreenMutex.isLocked) runCatching { virtualScreenMutex.unlock() }
            }
            releaseConcurrencySlot(requesterId, request.localDeviceId)
        }

        // Record remote virtual screen ownership if a runId was produced/operated on successfully
        if (tool == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN &&
            executed.result.status == DeviceToolContract.STATUS_OK &&
            !executed.runId.isNullOrBlank()
        ) {
            onRemoteRunAuthorized(request.domainKey, requesterId, invocationId, executed.runId)
        }

        val cachedScreenshotPath = executed.screenshotBytes?.let { bytes ->
            saveCachedScreenshot(invocationId, bytes)
        }

        mutex.withLock {
            val prev = entries[key]
            if (prev != null) {
                entries[key] = prev.copy(
                    state = EntryState.TERMINAL,
                    resultStatus = executed.result.status,
                    resultPayload = executed.result.result,
                    durationMs = executed.result.durationMs ?: 0L,
                    cachedScreenshotPath = cachedScreenshotPath,
                    cachedScreenshotFilename = executed.screenshotFilename,
                    runId = executed.runId,
                )
                persistLocked()
            }
            inFlightByKey.remove(key)
        }
        ownDeferred.complete(executed)
        return recheckConsentForOutcome(executed, consentKey)
    }

    /** True while an active virtual screen tool is executing on any channel. */
    fun hasActiveVirtualScreenOperation(): Boolean = activeVirtualKey != null || virtualScreenMutex.isLocked

    private suspend fun executeLegacyWithRateLimit(
        requesterId: String,
        localDeviceId: String,
        item: DeviceCallPollItem,
        onAccepted: suspend () -> Unit,
        executorBlock: suspend (DeviceCallPollItem) -> ExecutedToolWithArtifact,
    ): ExecutedToolWithArtifact {
        val now = nowMs()
        val rateError = tryAcquireRateLimit(requesterId, localDeviceId, item.tool, item.args, now)
        if (rateError != null) {
            return ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_ERROR,
                    result = buildJsonObject { put("error", rateError) },
                    durationMs = 0L,
                ),
            )
        }
        val isVirtualOp = isVirtualScreenOperation(item.tool)
        if (isVirtualOp && !virtualScreenMutex.tryLock()) {
            releaseConcurrencySlot(requesterId, localDeviceId)
            return ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_ERROR,
                    result = buildJsonObject { put("reason", "device_busy") },
                    durationMs = 0L,
                ),
            )
        }
        onAccepted()
        return try {
            executorBlock(item)
        } finally {
            if (isVirtualOp && virtualScreenMutex.isLocked) runCatching { virtualScreenMutex.unlock() }
            releaseConcurrencySlot(requesterId, localDeviceId)
        }
    }

    private fun reconstructTerminal(entry: PersistedEntry, consentKey: String): ExecutedToolWithArtifact {
        if (!consentProvider().isAllowed(consentKey)) {
            return ExecutedToolWithArtifact(
                DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_DENIED,
                    result = buildJsonObject { put("error", "consent_denied") },
                    durationMs = 0L,
                ),
            )
        }
        val bytes = entry.cachedScreenshotPath?.let { path ->
            runCatching { File(path).takeIf { it.isFile }?.readBytes() }.getOrNull()
        }
        return ExecutedToolWithArtifact(
            result = DeviceCallResultRequest(
                status = entry.resultStatus ?: DeviceToolContract.STATUS_ERROR,
                result = entry.resultPayload ?: JsonObject(emptyMap()),
                durationMs = entry.durationMs,
            ),
            screenshotBytes = bytes,
            screenshotFilename = entry.cachedScreenshotFilename ?: "virtual-screen.jpg",
            runId = entry.runId,
        )
    }

    private fun recheckConsentForOutcome(
        outcome: ExecutedToolWithArtifact,
        consentKey: String,
    ): ExecutedToolWithArtifact {
        if (consentProvider().isAllowed(consentKey)) return outcome
        return ExecutedToolWithArtifact(
            DeviceCallResultRequest(
                status = DeviceToolContract.STATUS_DENIED,
                result = buildJsonObject { put("error", "consent_denied") },
                durationMs = outcome.result.durationMs,
            ),
        )
    }

    private fun isVirtualScreenOperation(tool: String): Boolean =
        tool == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN || tool == DeviceToolContract.TOOL_SCREEN_RECORD

    private fun isInteractiveVirtualAction(tool: String, args: JsonObject): Boolean {
        if (tool != DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN) return false
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
        return action in setOf("tap", "swipe", "type", "key", "open", "status", "stop")
    }

    private fun tryAcquireRateLimit(
        requesterId: String,
        localDeviceId: String,
        tool: String,
        args: JsonObject,
        now: Long,
    ): String? = synchronized(rateLock) {
        val pairKey = "$requesterId|$localDeviceId"
        val active = activeCountByPair[pairKey] ?: 0
        if (active >= MAX_CONCURRENT_PER_PAIR) return@synchronized "rate_limited_concurrency"

        val interactive = isInteractiveVirtualAction(tool, args)
        val bucket = if (interactive) {
            interactiveTimestampsByPair.getOrPut(pairKey) { ArrayDeque() }
        } else {
            normalTimestampsByPair.getOrPut(pairKey) { ArrayDeque() }
        }
        val cap = if (interactive) MAX_INTERACTIVE_PER_MINUTE else MAX_NORMAL_PER_MINUTE
        while (bucket.isNotEmpty() && now - bucket.first() >= 60_000L) {
            bucket.removeFirst()
        }
        if (bucket.size >= cap) return@synchronized "rate_limited"
        bucket.addLast(now)
        activeCountByPair[pairKey] = active + 1
        null
    }

    private fun releaseConcurrencySlot(requesterId: String, localDeviceId: String) = synchronized(rateLock) {
        val pairKey = "$requesterId|$localDeviceId"
        val cur = (activeCountByPair[pairKey] ?: 0) - 1
        if (cur <= 0) activeCountByPair.remove(pairKey) else activeCountByPair[pairKey] = cur
    }

    private fun saveCachedScreenshot(invocationId: String, bytes: ByteArray): String? {
        val dir = artifactCacheDir ?: return null
        return runCatching {
            dir.mkdirs()
            val file = File(dir, "shot-$invocationId.jpg")
            val tmp = File(dir, "shot-$invocationId.jpg.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
            file.absolutePath
        }.getOrNull()
    }

    private fun pruneExpiredLocked(now: Long) {
        val it = entries.entries.iterator()
        var changed = false
        while (it.hasNext()) {
            val e = it.next().value
            // Never evict RUNNING entries!
            if (e.state == EntryState.RUNNING) continue
            if (now >= e.deadlineAt + PeerDirectContract.DEDUP_RETENTION_AFTER_DEADLINE_MS) {
                e.cachedScreenshotPath?.let { path -> runCatching { File(path).delete() } }
                it.remove()
                changed = true
            }
        }
        if (changed) persistLocked()
    }

    private fun loadAndRecoverRunningAsUnknown() {
        val file = storageFile ?: return
        if (!file.isFile) return
        val loaded = runCatching {
            json.decodeFromString<PersistedLedger>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        var dirty = false
        for ((k, entry) in loaded.entries) {
            if (entry.state == EntryState.RUNNING) {
                // Process restarted while RUNNING -> mark UNKNOWN, NEVER re-execute!
                entries[k] = entry.copy(state = EntryState.UNKNOWN)
                dirty = true
            } else {
                entries[k] = entry
            }
        }
        if (dirty) persistLocked()
    }

    private fun persistLocked(): Boolean {
        if (persistFailureInjector?.invoke() == true) return false
        val file = storageFile ?: return true
        return runCatching {
            file.parentFile?.mkdirs()
            val text = json.encodeToString(PersistedLedger(entries))
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val MAX_CONCURRENT_PER_PAIR = 2
        private const val MAX_NORMAL_PER_MINUTE = 6
        private const val MAX_INTERACTIVE_PER_MINUTE = 30
        private const val DEADLINE_SKEW_TOLERANCE_MS = 15_000L

        fun canonicalRequestHash(tool: String, args: JsonObject, deadlineAt: Long): String {
            val canonical = buildString {
                append(tool.trim())
                append('|')
                append(deadlineAt)
                append('|')
                append(canonicalizeJson(args))
            }
            return PeerDirectCrypto.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
        }

        private fun canonicalizeJson(elem: JsonElement): String = when (elem) {
            is JsonObject -> elem.entries
                .sortedBy { it.key }
                .joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
                    "${JsonPrimitive(k)}:${canonicalizeJson(v)}"
                }
            is JsonArray -> elem.joinToString(prefix = "[", postfix = "]", separator = ",") { canonicalizeJson(it) }
            else -> elem.toString()
        }

        /**
         * Maps executor result `{status, result, durationMs}` to `DeviceCallStatusResponse` matching
         * Cloud `DeviceToolMailbox.toClientCallResponseLocked` (Contract §4.2).
         */
        fun toClientCallResponse(
            callId: String,
            result: DeviceCallResultRequest,
        ): DeviceCallStatusResponse = when (result.status.trim().lowercase()) {
            DeviceToolContract.STATUS_OK -> DeviceCallStatusResponse(
                callId = callId,
                status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED,
                result = result.result,
                error = null,
            )
            DeviceToolContract.STATUS_DENIED -> DeviceCallStatusResponse(
                callId = callId,
                status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                result = null,
                error = DeviceCallError(
                    code = "device_denied",
                    message = extractSanitizedErrorMessage(result.result, "目标设备拒绝了这项请求"),
                ),
            )
            DeviceToolContract.STATUS_UNSUPPORTED -> DeviceCallStatusResponse(
                callId = callId,
                status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                result = null,
                error = DeviceCallError(
                    code = "device_unsupported",
                    message = extractSanitizedErrorMessage(result.result, "目标设备暂不支持这项功能"),
                ),
            )
            DeviceToolContract.STATUS_DEVICE_LOCKED -> DeviceCallStatusResponse(
                callId = callId,
                status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                result = null,
                error = DeviceCallError(
                    code = "device_locked",
                    message = extractSanitizedErrorMessage(result.result, "目标设备当前处于锁屏状态"),
                ),
            )
            else -> {
                val obj = result.result as? JsonObject
                val code = ((obj?.get("error") ?: obj?.get("reason")) as? JsonPrimitive)
                    ?.contentOrNull?.trim()?.take(64)?.ifEmpty { null }
                    ?: "device_error"
                val message = extractSanitizedErrorMessage(result.result, "设备执行失败")
                DeviceCallStatusResponse(
                    callId = callId,
                    status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                    result = null,
                    error = DeviceCallError(code = code, message = message),
                )
            }
        }

        private fun extractSanitizedErrorMessage(element: JsonElement, fallback: String): String {
            val obj = element as? JsonObject ?: return fallback
            val candidate = ((obj["message"] ?: obj["hint"] ?: obj["reason"] ?: obj["error"]) as? JsonPrimitive)
                ?.contentOrNull?.trim()
            return candidate?.take(240)?.ifEmpty { null } ?: fallback
        }
    }
}

// =============================================================================
// §3 & §5.1 PeerDirectRouter: Discovery, Listener, Dialer, Sessions & Routing
// =============================================================================

interface PeerDirectDialer {
    suspend fun dial(
        candidate: PeerDirectCandidate,
        domain: PeerDirectDomainKey,
        identity: PeerDirectIdentityMaterial,
        trustStore: PeerDirectTrustStore,
        timeoutMs: Int,
    ): PeerDirectTransport
}

class SocketPeerDirectDialer(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : PeerDirectDialer {
    override suspend fun dial(
        candidate: PeerDirectCandidate,
        domain: PeerDirectDomainKey,
        identity: PeerDirectIdentityMaterial,
        trustStore: PeerDirectTrustStore,
        timeoutMs: Int,
    ): PeerDirectTransport {
        val sslContext = PeerDirectTlsFactory.createMutualTls13Context(
            identity = identity,
            domain = domain,
            trustStore = trustStore,
            nowMs = nowMs,
        )
        return SocketPeerDirectWebSocketTransport.dialTls13(
            host = candidate.host,
            port = candidate.port,
            sslContext = sslContext,
            network = candidate.network,
            connectTimeoutMs = timeoutMs,
        )
    }
}

/**
 * Coordinates Android Peer Direct v1 discovery, incoming listener, session lifecycle,
 * single-owner outbound routing with 1,200 ms budget + single Cloud redelivery,
 * inbound deduplicated RPC execution, file/screenshot transfer, and live screen streaming.
 */
class PeerDirectRouter(
    private val scope: CoroutineScope,
    private val identityProvider: PeerDirectIdentityProvider,
    val trustStore: PeerDirectTrustStore,
    val transferManager: PeerDirectTransferManager,
    val invocationArbiter: PeerDirectInvocationArbiter,
    val screenPublisher: PeerScreenPublisher,
    private val consentProvider: () -> DeviceToolConsentState,
    private val localDeviceNameProvider: () -> String,
    private val virtualScreenCapableProvider: () -> Boolean,
    private val localNetworkPermissionGrantedProvider: () -> Boolean,
    private val inboundToolExecutor: suspend (DeviceCallPollItem) -> ExecutedToolWithArtifact,
    private val dialer: PeerDirectDialer = SocketPeerDirectDialer(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val randomProvider: () -> Double = { Math.random() },
    private val listenPort: Int = PeerDirectContract.PORT,
) {
    private val nonceCache = PeerDirectNonceCache(nowMs = nowMs)
    private val stateMutex = Mutex()

    @Volatile private var activeDomain: PeerDirectDomainKey? = null
    @Volatile private var activeIdentity: PeerDirectIdentityMaterial? = null
    @Volatile private var activeGeneration: Long = 0L
    @Volatile private var isForeground: Boolean = false
    @Volatile private var serviceActive: Boolean = false

    private val networkGeneration = AtomicLong(0L)
    private val consecutiveDialFailures = AtomicInteger(0)

    private val sessionsByPeer = ConcurrentHashMap<String, PeerDirectSession>()
    private val lastVerifiedHostByPeer = ConcurrentHashMap<String, String>()
    private val discoveredCandidates = ConcurrentHashMap<String, PeerDirectCandidate>()

    private val _connectedPeers = MutableStateFlow<Map<String, PeerDirectConnectedPeer>>(emptyMap())
    val connectedPeers: StateFlow<Map<String, PeerDirectConnectedPeer>> = _connectedPeers.asStateFlow()

    private val _connectedPeerIds = MutableStateFlow<Set<String>>(emptySet())
    val connectedPeerIds: StateFlow<Set<String>> = _connectedPeerIds.asStateFlow()

    // Pending outbound RPC waiters keyed by invocationId
    private class OutboundRpcWaiter(
        val invocationId: String,
        val targetDeviceId: String,
        val acceptedDeferred: CompletableDeferred<Unit> = CompletableDeferred(),
        val terminalDeferred: CompletableDeferred<Pair<DeviceCallStatusResponse, String?>> = CompletableDeferred(),
        @Volatile var sessionId: String? = null,
    )

    private val outboundRpcWaiters = ConcurrentHashMap<String, OutboundRpcWaiter>()
    private val peerReadyWaiters = ConcurrentHashMap<String, MutableList<CompletableDeferred<PeerDirectSession>>>()

    private var serverSocket: SSLServerSocket? = null
    private var acceptJob: Job? = null
    private var dialLoopJob: Job? = null
    private var coalesceJob: Job? = null

    private val sessionCallbacks = object : PeerDirectSessionCallbacks {
        override suspend fun onReady(session: PeerDirectSession) {
            handleSessionReady(session)
        }

        override suspend fun onClosed(session: PeerDirectSession, reason: String) {
            handleSessionClosed(session, reason)
        }

        override suspend fun onRpcRequest(session: PeerDirectSession, frame: PeerDirectWire.RpcRequest) {
            scope.launch(Dispatchers.Default) {
                handleInboundRpcRequest(session, frame)
            }
        }

        override suspend fun onRpcProgress(session: PeerDirectSession, frame: PeerDirectWire.RpcProgress) {
            outboundRpcWaiters[frame.invocationId]?.let { waiter ->
                if (waiter.sessionId == session.sessionId && !waiter.acceptedDeferred.isCompleted) {
                    waiter.acceptedDeferred.complete(Unit)
                }
            }
        }

        override suspend fun onRpcResponse(session: PeerDirectSession, frame: PeerDirectWire.RpcResponse) {
            val waiter = outboundRpcWaiters[frame.invocationId] ?: return
            if (waiter.sessionId != session.sessionId) return
            if (!waiter.acceptedDeferred.isCompleted) waiter.acceptedDeferred.complete(Unit)
            if (frame.response.status != CrossDeviceUnifiedContract.CALL_STATUS_PENDING) {
                if (!waiter.terminalDeferred.isCompleted) {
                    waiter.terminalDeferred.complete(frame.response to frame.transferId)
                }
            }
        }

        override suspend fun onScreenSubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenSubscribe) {
            screenPublisher.onSubscribe(session, frame)
        }

        override suspend fun onScreenAck(session: PeerDirectSession, frame: PeerDirectWire.ScreenAck) {
            screenPublisher.onAck(session, frame)
        }

        override suspend fun onScreenUnsubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenUnsubscribe) {
            screenPublisher.onUnsubscribe(session, frame)
        }

        override suspend fun onTransferInit(session: PeerDirectSession, frame: PeerDirectWire.TransferInit) {
            transferManager.onTransferInit(session, frame)
        }

        override suspend fun onTransferAck(session: PeerDirectSession, frame: PeerDirectWire.TransferAck) {
            transferManager.onTransferAck(session, frame)
        }

        override suspend fun onTransferCommit(session: PeerDirectSession, frame: PeerDirectWire.TransferCommit) {
            transferManager.onTransferCommit(session, frame)
        }

        override suspend fun onTransferCancel(session: PeerDirectSession, frame: PeerDirectWire.TransferCancel) {
            transferManager.onTransferCancel(session, frame)
        }

        override suspend fun onBinaryFrame(session: PeerDirectSession, frame: PeerDirectWire.BinaryFrame) {
            when (frame.kind) {
                PeerDirectWire.BINARY_KIND_TRANSFER_CHUNK -> transferManager.onTransferChunk(session, frame)
                PeerDirectWire.BINARY_KIND_SCREEN_FRAME -> Unit // Android is the screen publisher in v1
            }
        }

        override fun hasPendingRpc(session: PeerDirectSession): Boolean =
            outboundRpcWaiters.values.any { it.sessionId == session.sessionId && !it.terminalDeferred.isCompleted }
    }

    /** Returns local `peerDirect` capability descriptor (`{"v":1,"spkiSha256":"..."}`) for PUT capabilities. */
    fun currentLocalPeerDirectInfo(domain: PeerDirectDomainKey? = activeDomain): PeerDirectInfo? {
        val targetDomain = domain ?: return null
        val id = if (targetDomain == activeDomain && activeIdentity != null) {
            activeIdentity!!
        } else {
            runCatching { identityProvider.getOrCreateIdentity(targetDomain) }.getOrNull() ?: return null
        }
        return PeerDirectInfo(v = PeerDirectContract.VERSION, spkiSha256 = id.spkiSha256)
    }

    /** Binds router to a verified Cloud pairing domain & connection generation. */
    suspend fun bindDomain(domain: PeerDirectDomainKey, generation: Long) {
        val switching = stateMutex.withLock {
            val prev = activeDomain
            val changed = prev != null && prev != domain
            activeDomain = domain
            activeGeneration = generation
            activeIdentity = runCatching { identityProvider.getOrCreateIdentity(domain) }.getOrNull()
            changed
        }
        if (switching) {
            closeAllSessions("domain_switched")
            nonceCache.clearAll()
            discoveredCandidates.clear()
            lastVerifiedHostByPeer.clear()
        }
        reconcileListenerAndDial()
    }

    /** Unbinds domain, closes all direct connections, and clears domain trust on unpair/401. */
    suspend fun unbindDomainAndClearTrust(domain: PeerDirectDomainKey? = null) {
        val target = stateMutex.withLock {
            val d = domain ?: activeDomain
            if (domain == null || domain == activeDomain) {
                activeDomain = null
                activeIdentity = null
                activeGeneration = 0L
            }
            d
        }
        stopListener()
        closeAllSessions("unpaired")
        nonceCache.clearAll()
        discoveredCandidates.clear()
        lastVerifiedHostByPeer.clear()
        if (target != null) {
            trustStore.clearDomain(target)
        }
    }

    /** Applies a verified `X-Amber-Peer-Direct: 1` full sync response from Cloud for [generation]. */
    suspend fun applyVerifiedFullSync(
        domain: PeerDirectDomainKey,
        generation: Long,
        snapshots: List<DeviceCapabilitiesSnapshot>,
    ): PeerDirectTrustStore.SyncResult {
        val identity = stateMutex.withLock {
            if (activeDomain != domain || activeGeneration != generation) {
                return PeerDirectTrustStore.SyncResult(accepted = false, rejectionReason = "stale_generation")
            }
            activeIdentity ?: identityProvider.getOrCreateIdentity(domain).also { activeIdentity = it }
        }
        val result = trustStore.replaceFromFullSync(domain, identity.spkiSha256, snapshots)
        if (result.accepted && result.removedPeerIds.isNotEmpty()) {
            for (removedPeer in result.removedPeerIds) {
                sessionsByPeer.remove(removedPeer)?.close(1000, "peer_removed_from_pairing")
                lastVerifiedHostByPeer.remove(removedPeer)
                nonceCache.clearPeer(removedPeer)
            }
            publishConnectedPeers()
        }
        if (result.accepted) {
            reconcileListenerAndDial()
        }
        return result
    }

    suspend fun setLifecycle(foreground: Boolean, foregroundServiceActive: Boolean) {
        val prevActive = isActiveWindow()
        isForeground = foreground
        serviceActive = foregroundServiceActive
        val nowActive = isActiveWindow()
        if (nowActive && !prevActive) {
            consecutiveDialFailures.set(0)
            reconcileListenerAndDial()
        } else if (!nowActive && prevActive) {
            stopListener()
            closeAllSessions("lifecycle_inactive")
        }
    }

    suspend fun onConsentChanged() {
        val consent = consentProvider()
        if (!consent.enabled || !consent.virtualScreen) {
            screenPublisher.onConsentRevokedOrLocked("denied")
        }
        // Refresh active sessions when consent decreases so peers immediately observe reduced capabilities.
        if (!consent.enabled) {
            closeAllSessions("consent_disabled")
            stopListener()
        } else {
            reconcileListenerAndDial()
        }
    }

    fun isPeerConnected(deviceId: String): Boolean =
        sessionsByPeer[deviceId]?.state?.value == PeerDirectSessionState.READY

    fun isExpectingScreenshot(peerDeviceId: String, invocationId: String): Boolean =
        outboundRpcWaiters[invocationId]?.targetDeviceId == peerDeviceId

    /**
     * Merges Cloud device snapshots with trusted/direct-connected peers so offline/hotspot peers
     * appear with accurate direct state without fabricating Cloud `live = true` (Contract §1 & §6).
     */
    fun projectDevices(
        cloudSnapshots: List<DeviceCapabilitiesSnapshot>,
    ): List<DeviceCapabilitiesSnapshot> {
        val domain = activeDomain ?: return cloudSnapshots
        val directMap = _connectedPeers.value
        val trustedById = trustStore.peersFor(domain).associateBy { it.deviceId }
        val byId = LinkedHashMap<String, DeviceCapabilitiesSnapshot>()

        for (snap in cloudSnapshots) {
            if (snap.deviceId.isBlank()) continue
            val direct = directMap[snap.deviceId]
            val merged = if (direct != null) {
                snap.copy(
                    deviceName = snap.deviceName.ifBlank { direct.name },
                    platform = snap.platform.ifBlank { direct.platform },
                    tools = direct.tools.ifEmpty { snap.tools },
                    consent = direct.consent.ifEmpty { snap.consent },
                    toolSpecs = direct.toolSpecs.ifEmpty { snap.toolSpecs },
                    peerDirectConnected = true,
                )
            } else {
                snap.copy(peerDirectConnected = false)
            }
            byId[snap.deviceId] = merged
        }

        // Include offline-cached trusted peers that are currently connected via Peer Direct (or paired offline)
        for ((peerId, trusted) in trustedById) {
            if (peerId in byId) continue
            val direct = directMap[peerId]
            byId[peerId] = DeviceCapabilitiesSnapshot(
                deviceId = peerId,
                deviceName = trusted.name.ifBlank { direct?.name.orEmpty() },
                platform = trusted.platform.ifBlank { direct?.platform.orEmpty() },
                protocol = DeviceToolContract.PROTOCOL_VERSION,
                appVersion = "",
                tools = direct?.tools ?: trusted.tools,
                consent = direct?.consent ?: trusted.consent,
                toolSpecs = direct?.toolSpecs ?: trusted.toolSpecs,
                peerDirect = PeerDirectInfo(PeerDirectContract.VERSION, trusted.spkiSha256),
                live = false, // NEVER fabricate Cloud live!
                updatedAtMs = maxOf(trusted.updatedAtMs, direct?.connectedAtMs ?: 0L),
                pushReachable = false,
                peerDirectConnected = direct != null,
            )
        }
        return byId.values.toList().sortedByPresence()
    }

    /**
     * Updates discovered network candidates (hotspot gateway / NSD mDNS) with 300 ms coalescing.
     * Changing network generation immediately invalidates stale sessions & triggers fresh short dials.
     */
    fun updateCandidates(
        candidates: List<PeerDirectCandidate>,
        networkChanged: Boolean = false,
        coalesceMs: Long = PeerDirectContract.NETWORK_COALESCE_MS,
    ) {
        if (networkChanged) {
            networkGeneration.incrementAndGet()
            discoveredCandidates.clear()
            consecutiveDialFailures.set(0)
            scope.launch { closeAllSessions("network_changed") }
        }
        candidates.forEach { c ->
            discoveredCandidates["${c.host}:${c.port}"] = c
        }
        coalesceJob?.cancel()
        coalesceJob = scope.launch(Dispatchers.Default) {
            if (coalesceMs > 0L) delay(coalesceMs)
            triggerDialAttemptNow()
        }
    }

    /** Direct entry for tests & production triggers to immediately run bounded dial attempts. */
    fun triggerDialAttemptNow() {
        val domain = activeDomain ?: return
        val identity = activeIdentity ?: return
        if (!localNetworkPermissionGrantedProvider()) return
        val trustedPeers = trustStore.peersFor(domain)
        if (trustedPeers.isEmpty()) return
        if (trustedPeers.all { isPeerConnected(it.deviceId) }) return

        val gen = networkGeneration.get()
        dialLoopJob?.cancel()
        dialLoopJob = scope.launch(Dispatchers.IO) {
            runBoundedDialCandidates(domain, identity, gen)
        }
    }

    /**
     * Accepts an already-established transport (used by both the real TLS 1.3 server listener
     * and offline loopback unit tests).
     */
    suspend fun attachTransport(
        transport: PeerDirectTransport,
        handshakeTimeoutMs: Long = PeerDirectContract.HANDSHAKE_TIMEOUT_MS,
    ): PeerDirectSession {
        val domain = activeDomain ?: throw IllegalStateException("No active PeerDirect domain")
        val identity = activeIdentity ?: identityProvider.getOrCreateIdentity(domain).also { activeIdentity = it }
        val session = PeerDirectSession(
            domain = domain,
            identity = identity,
            trustStore = trustStore,
            nonceCache = nonceCache,
            transport = transport,
            localHelloProvider = { buildLocalHelloConfig(domain) },
            callbacks = sessionCallbacks,
            scope = scope,
            monoMs = monoMs,
            nowMs = nowMs,
        )
        session.startAndAwaitReady(handshakeTimeoutMs)
        return session
    }

    /**
     * Single-owner transparent RPC router (Contract §5.1):
     * - Assigns `I` (UUIDv4) and `D` once.
     * - Allocates at most `1,200 ms` monotonic budget across dial+TLS+hello+first ack/response.
     * - Confirmed zero-send falls back to [cloudInitialCall] (normal Cloud POST).
     * - Post-write timeout/disconnect triggers at most ONE [cloudRedeliveryCall] with `(I, D, R)`.
     * - Never masks explicit denials/locks/business failures and never generates a new `I` on ambiguity.
     */
    suspend fun routeDeviceCall(
        targetDeviceId: String,
        request: DeviceCallCreateRequest,
        cloudInitialCall: (suspend (DeviceCallCreateRequest) -> DeviceCallStatusResponse)? = null,
        cloudRedeliveryCall: (suspend (DeviceCallRedeliveryRequest) -> DeviceCallStatusResponse)? = null,
    ): PeerDirectRoutedCallResult {
        val invocationId = PeerDirectWire.generateUuidV4()
        val now = nowMs()
        val deadlineAt = now + PeerDirectContract.defaultDeadlineWindowMs(request.tool)
        val normalizedRequest = request.copy(
            tool = request.tool.trim(),
            waitSeconds = request.waitSeconds.coerceIn(0, CrossDeviceUnifiedContract.MAX_DEVICE_CALL_WAIT_SECONDS),
        )

        val domain = activeDomain
        val trustedPeer = domain?.let { trustStore.findByDeviceId(it, targetDeviceId) }
        val eligibleForDirect = domain != null &&
            localNetworkPermissionGrantedProvider() &&
            trustedPeer != null &&
            normalizedRequest.tool in PeerDirectContract.directToolsForPlatform(trustedPeer.platform)

        if (!eligibleForDirect) {
            val cloudResp = cloudInitialCall?.invoke(normalizedRequest)
                ?: DeviceCallStatusResponse(
                    callId = "",
                    status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                    result = null,
                    error = DeviceCallError("peer_unreachable", "当前无法联系目标设备"),
                )
            return PeerDirectRoutedCallResult(
                invocationId = invocationId,
                response = cloudResp,
                viaDirect = false,
            )
        }

        val routeStartMono = monoMs()
        val session = awaitOrDialReadySession(
            targetDeviceId = targetDeviceId,
            budgetRemainingMs = { PeerDirectContract.ROUTE_CONNECT_BUDGET_MS - (monoMs() - routeStartMono) },
        )

        // Confirmed ZERO bytes sent over direct link -> safe to use original Cloud call!
        if (session == null || session.state.value != PeerDirectSessionState.READY) {
            val cloudResp = cloudInitialCall?.invoke(normalizedRequest)
                ?: DeviceCallStatusResponse(
                    callId = "",
                    status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                    result = null,
                    error = DeviceCallError("peer_unreachable", "直连未建立且云端不可用"),
                )
            return PeerDirectRoutedCallResult(
                invocationId = invocationId,
                response = cloudResp,
                viaDirect = false,
            )
        }

        // Register waiter BEFORE writing to socket
        val waiter = OutboundRpcWaiter(
            invocationId = invocationId,
            targetDeviceId = targetDeviceId,
            sessionId = session.sessionId,
        )
        outboundRpcWaiters[invocationId] = waiter

        var handedToSocket = false
        try {
            handedToSocket = true
            session.sendControlFrame(
                PeerDirectWire.RpcRequest(
                    invocationId = invocationId,
                    deadlineAt = deadlineAt,
                    request = normalizedRequest,
                ),
            )
        } catch (cancelled: CancellationException) {
            outboundRpcWaiters.remove(invocationId, waiter)
            throw cancelled
        } catch (_: Exception) {
            // Once write started, treat as potentially delivered!
        }

        // Wait up to remaining 1,200 ms monotonic budget for accepted/progress or terminal response
        val remainingAckBudget = (PeerDirectContract.ROUTE_CONNECT_BUDGET_MS - (monoMs() - routeStartMono)).coerceAtLeast(1L)
        val firstSignal = try {
            withTimeoutOrNull(remainingAckBudget) {
                select<String> {
                    waiter.terminalDeferred.onAwait { "terminal" }
                    waiter.acceptedDeferred.onAwait { "accepted" }
                }
            }
        } catch (cancelled: CancellationException) {
            outboundRpcWaiters.remove(invocationId, waiter)
            throw cancelled
        } catch (_: Exception) {
            // Session dropped after socket write -> proceed to single Cloud redelivery if still within D.
            null
        }

        if (firstSignal == "terminal") {
            val (resp, transferId) = waiter.terminalDeferred.await()
            outboundRpcWaiters.remove(invocationId, waiter)
            return materializeDirectResult(invocationId, resp, transferId)
        }

        if (firstSignal == "accepted") {
            if (normalizedRequest.waitSeconds == 0) {
                return PeerDirectRoutedCallResult(
                    invocationId = invocationId,
                    response = DeviceCallStatusResponse(
                        callId = invocationId,
                        status = CrossDeviceUnifiedContract.CALL_STATUS_PENDING,
                        result = null,
                        error = null,
                    ),
                    viaDirect = true,
                )
            }
            // Accepted and link healthy -> wait up to tool deadline D (NOT 1.2s!)
            val waitBudget = (deadlineAt - nowMs()).coerceAtLeast(1L)
            val directOutcome = try {
                withTimeoutOrNull(waitBudget) {
                    waiter.terminalDeferred.await()
                }
            } catch (_: Exception) {
                null // Session dropped mid-flight after accepted -> single Cloud redelivery if still within D
            }
            if (directOutcome != null) {
                outboundRpcWaiters.remove(invocationId, waiter)
                return materializeDirectResult(invocationId, directOutcome.first, directOutcome.second)
            }
        }

        // Direct link timed out before accepted (1.2s) OR dropped mid-flight after write ->
        // Single Cloud redelivery with exact same (I, D, R) if still within D!
        val nowAfterDirect = nowMs()
        if (handedToSocket && nowAfterDirect < deadlineAt && cloudRedeliveryCall != null) {
            val redeliveryReq = DeviceCallRedeliveryRequest(
                invocationId = invocationId,
                deadlineAt = deadlineAt,
                peerRequest = normalizedRequest,
            )
            return coroutineScope {
                val cloudJob = async {
                    runCatching { cloudRedeliveryCall(redeliveryReq) }
                }
                val result = if (!waiter.terminalDeferred.isCompleted && session.state.value == PeerDirectSessionState.READY) {
                    select<PeerDirectRoutedCallResult> {
                        waiter.terminalDeferred.onAwait { (resp, tid) ->
                            cloudJob.cancel()
                            materializeDirectResult(invocationId, resp, tid)
                        }
                        cloudJob.onAwait { cloudRes ->
                            cloudRes.fold(
                                onSuccess = { resp ->
                                    PeerDirectRoutedCallResult(
                                        invocationId = invocationId,
                                        response = resp,
                                        viaDirect = false,
                                        redeliveredToCloud = true,
                                    )
                                },
                                onFailure = {
                                    // Cloud failed or rejected redelivery (e.g. older server 400/404):
                                    // Check if direct delivered meanwhile; otherwise preserve I as unknown.
                                    if (waiter.terminalDeferred.isCompleted && !waiter.terminalDeferred.isCancelled) {
                                        val (dResp, tid) = waiter.terminalDeferred.getCompleted()
                                        materializeDirectResult(invocationId, dResp, tid)
                                    } else {
                                        unknownOutcome(invocationId)
                                    }
                                },
                            )
                        }
                    }
                } else {
                    cloudJob.await().fold(
                        onSuccess = { resp ->
                            PeerDirectRoutedCallResult(
                                invocationId = invocationId,
                                response = resp,
                                viaDirect = false,
                                redeliveredToCloud = true,
                            )
                        },
                        onFailure = { unknownOutcome(invocationId) },
                    )
                }
                outboundRpcWaiters.remove(invocationId, waiter)
                result
            }
        }

        outboundRpcWaiters.remove(invocationId, waiter)
        return unknownOutcome(invocationId)
    }

    /**
     * Routes an outbound file transfer via Peer Direct BEFORE requiring Cloud or 8 MiB caps (§1, §4.4, §5.1).
     */
    suspend fun routeFileTransfer(
        targetDeviceId: String,
        filename: String,
        mimeType: String,
        sizeBytes: Long,
        streamProvider: () -> InputStream,
        transferId: String = PeerDirectWire.generateUuidV4(),
    ): PeerDirectFileRouteResult {
        val domain = activeDomain
        val trusted = domain?.let { trustStore.findByDeviceId(it, targetDeviceId) }
        if (domain == null || trusted == null || !localNetworkPermissionGrantedProvider()) {
            return PeerDirectFileRouteResult.FallbackToCloudAllowed("direct_not_eligible")
        }
        val routeStart = monoMs()
        val session = awaitOrDialReadySession(
            targetDeviceId = targetDeviceId,
            budgetRemainingMs = { PeerDirectContract.ROUTE_CONNECT_BUDGET_MS - (monoMs() - routeStart) },
        ) ?: return PeerDirectFileRouteResult.FallbackToCloudAllowed("direct_not_connected")

        val initBudget = (PeerDirectContract.ROUTE_CONNECT_BUDGET_MS - (monoMs() - routeStart))
            .coerceIn(150L, PeerDirectContract.ROUTE_CONNECT_BUDGET_MS)
        return when (
            val outcome = transferManager.sendStream(
                session = session,
                kind = "file",
                filename = filename,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                streamProvider = streamProvider,
                transferId = transferId,
                invocationId = null,
                initReadyTimeoutMs = initBudget,
            )
        ) {
            is PeerDirectTransferManager.OutboundOutcome.Committed ->
                PeerDirectFileRouteResult.DeliveredDirect(outcome.transferId, outcome.sizeBytes, outcome.sha256)
            is PeerDirectTransferManager.OutboundOutcome.CommitAckUnconfirmed ->
                PeerDirectFileRouteResult.CommitUnconfirmed(outcome.transferId)
            is PeerDirectTransferManager.OutboundOutcome.FailedBeforeCommit -> {
                if (outcome.retryableFallback) {
                    PeerDirectFileRouteResult.FallbackToCloudAllowed(outcome.code)
                } else {
                    PeerDirectFileRouteResult.FailedTerminal(
                        code = outcome.code,
                        message = when (outcome.code) {
                            "denied" -> "对方设备未允许接收该文件"
                            "no_space" -> "对方设备存储空间不足"
                            "checksum" -> "文件校验失败，请重试"
                            else -> "直连文件发送失败（${outcome.code}）"
                        },
                    )
                }
            }
        }
    }

    /**
     * Unified inbound Cloud device tool execution path routed through [invocationArbiter] (§5.2).
     */
    suspend fun executeCloudInboundCall(
        call: DeviceCallPollItem,
        domain: PeerDirectDomainKey,
        relayUploader: suspend (RelayItemCreateRequest) -> RelayItemMeta,
    ): DeviceCallResultRequest {
        val executed = invocationArbiter.executeOrJoin(
            request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                domainKey = domain.storageKey,
                localDeviceId = domain.localDeviceId,
                requesterDeviceId = call.requesterDeviceId,
                invocationId = call.invocationId,
                callId = call.callId,
                tool = call.tool,
                rawArgs = call.args,
                deadlineAt = call.deadlineAt,
                viaDirect = false,
            ),
            executorBlock = { normalized ->
                inboundToolExecutor(normalized)
            },
        )
        // Adapt cached screenshot bytes for Cloud channel via targeted relay upload if needed (never re-runs tap!).
        return adaptResultForCloudChannel(call, executed, relayUploader)
    }

    // -------------------------------------------------------------------------
    // Internal Inbound RPC Handling
    // -------------------------------------------------------------------------

    private suspend fun handleInboundRpcRequest(
        session: PeerDirectSession,
        frame: PeerDirectWire.RpcRequest,
    ) {
        val domain = session.domain
        val requesterId = session.peerDeviceId
        val invocationId = frame.invocationId

        val executed = invocationArbiter.executeOrJoin(
            request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                domainKey = domain.storageKey,
                localDeviceId = domain.localDeviceId,
                requesterDeviceId = requesterId,
                invocationId = invocationId,
                callId = invocationId,
                tool = frame.request.tool,
                rawArgs = frame.request.arguments,
                deadlineAt = frame.deadlineAt,
                viaDirect = true,
            ),
            onAccepted = {
                runCatching {
                    session.sendControlFrame(PeerDirectWire.RpcProgress(invocationId, "accepted"))
                }
                if (frame.request.waitSeconds == 0) {
                    runCatching {
                        session.sendControlFrame(
                            PeerDirectWire.RpcResponse(
                                invocationId = invocationId,
                                response = DeviceCallStatusResponse(
                                    callId = invocationId,
                                    status = CrossDeviceUnifiedContract.CALL_STATUS_PENDING,
                                    result = null,
                                    error = null,
                                ),
                            ),
                        )
                    }
                }
            },
            executorBlock = { normalized ->
                inboundToolExecutor(normalized)
            },
        )

        // Emit running progress with runId when available (so iOS can subscribe immediately)
        if (!executed.runId.isNullOrBlank() && frame.request.tool == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN) {
            runCatching {
                session.sendControlFrame(PeerDirectWire.RpcProgress(invocationId, "running", runId = executed.runId))
            }
        }

        // §4.2: Deliver screenshot binary BEFORE sending completed rpc.response with transferId!
        var deliveredTransferId: String? = null
        var screenshotDeliveryFailed = false
        val screenshotBytes = executed.screenshotBytes
        if (screenshotBytes != null &&
            screenshotBytes.isNotEmpty() &&
            executed.result.status == DeviceToolContract.STATUS_OK &&
            session.state.value == PeerDirectSessionState.READY
        ) {
            val transferOutcome = transferManager.sendScreenshotBytes(
                session = session,
                jpegBytes = screenshotBytes,
                invocationId = invocationId,
                filename = executed.screenshotFilename,
            )
            when (transferOutcome) {
                is PeerDirectTransferManager.OutboundOutcome.Committed -> deliveredTransferId = transferOutcome.transferId
                else -> screenshotDeliveryFailed = true
            }
        }

        // Strip large inline Base64 when delivered as binary transfer (or mark unavailable if binary failed)
        val cleanedPayload = sanitizeDirectResponsePayload(
            payload = executed.result.result,
            deliveredAsBinary = deliveredTransferId != null,
            screenshotDeliveryFailed = screenshotDeliveryFailed,
        )
        val wireResponse = PeerDirectInvocationArbiter.toClientCallResponse(
            callId = invocationId,
            result = executed.result.copy(result = cleanedPayload),
        )
        runCatching {
            session.sendControlFrame(
                PeerDirectWire.RpcResponse(
                    invocationId = invocationId,
                    response = wireResponse,
                    transferId = deliveredTransferId,
                ),
            )
        }
    }

    private suspend fun adaptResultForCloudChannel(
        call: DeviceCallPollItem,
        executed: ExecutedToolWithArtifact,
        relayUploader: suspend (RelayItemCreateRequest) -> RelayItemMeta,
    ): DeviceCallResultRequest {
        val bytes = executed.screenshotBytes ?: return executed.result
        if (executed.result.status != DeviceToolContract.STATUS_OK) return executed.result
        val obj = executed.result.result as? JsonObject ?: return executed.result
        val nestedShot = obj["screenshot"] as? JsonObject
        val alreadyHasRelay = ((nestedShot?.get("relayId") ?: obj["relayId"]) as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
        if (alreadyHasRelay || bytes.size > RelayContract.MAX_DECODED_BYTES) return executed.result

        // Only attach a requester-bound relay when requesterDeviceId is authenticated
        val recipient = call.requesterDeviceId?.takeIf { it.isNotBlank() }
            ?: (call.args["targetDeviceId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return executed.result

        val uploaded = runCatching {
            relayUploader(
                RelayItemCreateRequest(
                    kind = RelayContract.KIND_IMAGE,
                    targetDeviceId = recipient,
                    mimeType = "image/jpeg",
                    filename = RelayContract.TOOL_SCREEN_FILENAME,
                    dataBase64 = java.util.Base64.getEncoder().encodeToString(bytes),
                ),
            )
        }.getOrNull() ?: return executed.result

        val patched = if (nestedShot != null) {
            val updatedShot = JsonObject(
                nestedShot - "dataBase64" - "thumbnailBase64" + mapOf(
                    "available" to JsonPrimitive(true),
                    "relayId" to JsonPrimitive(uploaded.id),
                    "relayExpiresAtMs" to JsonPrimitive(uploaded.expiresAtMs),
                ),
            )
            JsonObject(obj + ("screenshot" to updatedShot))
        } else {
            JsonObject(
                obj - "dataBase64" - "thumbnailBase64" + mapOf(
                    "available" to JsonPrimitive(true),
                    "relayId" to JsonPrimitive(uploaded.id),
                    "relayExpiresAtMs" to JsonPrimitive(uploaded.expiresAtMs),
                ),
            )
        }
        return executed.result.copy(result = patched)
    }

    private fun sanitizeDirectResponsePayload(
        payload: JsonElement,
        deliveredAsBinary: Boolean,
        screenshotDeliveryFailed: Boolean,
    ): JsonElement {
        val obj = payload as? JsonObject ?: return payload
        if (!deliveredAsBinary && !screenshotDeliveryFailed) return payload
        val nested = obj["screenshot"] as? JsonObject
        return if (nested != null) {
            val cleanNested = buildJsonObject {
                nested.forEach { (k, v) ->
                    if (k !in setOf("dataBase64", "thumbnailBase64", "relayId")) put(k, v)
                }
                if (deliveredAsBinary) {
                    put("available", true)
                } else if (screenshotDeliveryFailed) {
                    put("available", false)
                    put("reason", "screenshot_transfer_failed")
                }
            }
            JsonObject(obj + ("screenshot" to cleanNested))
        } else {
            buildJsonObject {
                obj.forEach { (k, v) ->
                    if (k !in setOf("dataBase64", "thumbnailBase64", "relayId")) put(k, v)
                }
                if (deliveredAsBinary) {
                    put("available", true)
                } else if (screenshotDeliveryFailed) {
                    put("available", false)
                    put("reason", "screenshot_transfer_failed")
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Session Registry, Tie-Breaking, Listener & Dialer
    // -------------------------------------------------------------------------

    private suspend fun handleSessionReady(candidate: PeerDirectSession) {
        val peerId = candidate.peerDeviceId
        var toClose: PeerDirectSession? = null
        var winner: PeerDirectSession = candidate

        stateMutex.withLock {
            val existing = sessionsByPeer[peerId]
            if (existing != null && existing !== candidate && existing.state.value == PeerDirectSessionState.READY) {
                if (PeerDirectSession.shouldPreferCandidate(existing, candidate)) {
                    // Migrate waiters before closing superseded session (§3)
                    migrateWaiters(fromSessionId = existing.sessionId, toSessionId = candidate.sessionId)
                    sessionsByPeer[peerId] = candidate
                    toClose = existing
                    winner = candidate
                } else {
                    migrateWaiters(fromSessionId = candidate.sessionId, toSessionId = existing.sessionId)
                    toClose = candidate
                    winner = existing
                }
            } else {
                sessionsByPeer[peerId] = candidate
                winner = candidate
            }
        }

        if (winner === candidate) {
            consecutiveDialFailures.set(0)
            publishConnectedPeers()
            notifyPeerReadyWaiters(peerId, candidate)
        }
        toClose?.close(1000, "duplicate_session_replaced")
    }

    private suspend fun handleSessionClosed(session: PeerDirectSession, reason: String) {
        val peerId = session.peerDeviceId
        stateMutex.withLock {
            if (peerId.isNotEmpty() && sessionsByPeer[peerId] === session) {
                sessionsByPeer.remove(peerId)
            }
        }
        transferManager.onSessionClosed(session.sessionId)
        screenPublisher.onSessionClosed(session.sessionId)
        // Wake pending RPC waiters bound to this session so they can immediately trigger single Cloud redelivery
        outboundRpcWaiters.values.forEach { waiter ->
            if (waiter.sessionId == session.sessionId) {
                val err = java.io.IOException("PeerDirectSession closed: $reason")
                if (!waiter.acceptedDeferred.isCompleted) waiter.acceptedDeferred.completeExceptionally(err)
                if (!waiter.terminalDeferred.isCompleted) waiter.terminalDeferred.completeExceptionally(err)
            }
        }
        publishConnectedPeers()
    }

    private fun migrateWaiters(fromSessionId: String, toSessionId: String) {
        outboundRpcWaiters.values.forEach { waiter ->
            if (waiter.sessionId == fromSessionId) {
                waiter.sessionId = toSessionId
            }
        }
    }

    private fun publishConnectedPeers() {
        val domain = activeDomain
        val map = LinkedHashMap<String, PeerDirectConnectedPeer>()
        sessionsByPeer.forEach { (peerId, session) ->
            if (session.state.value != PeerDirectSessionState.READY) return@forEach
            val hello = session.peerHello ?: return@forEach
            val trusted = domain?.let { trustStore.findByDeviceId(it, peerId) }
            val specs = hello.toolSpecs?.mapNotNull { obj ->
                runCatching { MacGatewayWireJson.decodeFromJsonElement(DeviceToolSpec.serializer(), obj) }.getOrNull()
            } ?: trusted?.toolSpecs.orEmpty()
            map[peerId] = PeerDirectConnectedPeer(
                deviceId = peerId,
                name = trusted?.name?.ifBlank { hello.name } ?: hello.name,
                platform = hello.platform,
                features = hello.features,
                tools = hello.tools,
                consent = hello.consent,
                toolSpecs = specs,
                connectedAtMs = nowMs(),
            )
        }
        _connectedPeers.value = map
        _connectedPeerIds.value = map.keys
    }

    private fun buildLocalHelloConfig(domain: PeerDirectDomainKey): PeerDirectLocalHelloConfig {
        val consent = consentProvider()
        val announced = consent.announcedTools().filter { it in PeerDirectContract.DIRECT_ANDROID_TOOLS }
        val features = buildList {
            add("rpc")
            add("transfer")
            if (virtualScreenCapableProvider()) add("screen")
        }
        val toolSpecsJson = AndroidDeviceToolExecutor.buildToolSpecsFor(announced).map { spec ->
            MacGatewayWireJson.encodeToJsonElement(DeviceToolSpec.serializer(), spec) as JsonObject
        }.takeIf { it.isNotEmpty() }
        return PeerDirectLocalHelloConfig(
            localDeviceId = domain.localDeviceId,
            localName = localDeviceNameProvider().ifBlank { "Android" },
            platform = DeviceToolContract.PLATFORM_ANDROID,
            features = features,
            tools = announced,
            consent = consent.toConsentMap(),
            toolSpecs = toolSpecsJson,
        )
    }

    private suspend fun awaitOrDialReadySession(
        targetDeviceId: String,
        budgetRemainingMs: () -> Long,
    ): PeerDirectSession? {
        sessionsByPeer[targetDeviceId]?.takeIf { it.state.value == PeerDirectSessionState.READY }?.let { return it }
        val rem = budgetRemainingMs()
        if (rem <= 20L) return null

        val waiter = CompletableDeferred<PeerDirectSession>()
        val list = peerReadyWaiters.computeIfAbsent(targetDeviceId) { java.util.Collections.synchronizedList(mutableListOf()) }
        list.add(waiter)
        // Re-check after registering waiter
        sessionsByPeer[targetDeviceId]?.takeIf { it.state.value == PeerDirectSessionState.READY }?.let {
            list.remove(waiter)
            return it
        }

        // Kick off immediate short dial
        consecutiveDialFailures.set(0)
        triggerDialAttemptNow()

        return try {
            withTimeoutOrNull(budgetRemainingMs().coerceAtLeast(1L)) {
                waiter.await()
            }
        } finally {
            list.remove(waiter)
        }
    }

    private fun notifyPeerReadyWaiters(peerId: String, session: PeerDirectSession) {
        val list = peerReadyWaiters[peerId] ?: return
        val snapshot = synchronized(list) { list.toList().also { list.clear() } }
        snapshot.forEach { it.complete(session) }
    }

    private suspend fun runBoundedDialCandidates(
        domain: PeerDirectDomainKey,
        identity: PeerDirectIdentityMaterial,
        expectedNetGen: Long,
    ) {
        val candidates = selectTopTwoCandidates()
        if (candidates.isEmpty()) return
        if (networkGeneration.get() != expectedNetGen) return

        // Max 2 concurrent short dials per network generation (§3)
        val anySucceeded = AtomicBoolean(false)
        coroutineScope {
            val jobs = candidates.map { candidate ->
                launch(Dispatchers.IO) {
                    if (networkGeneration.get() != expectedNetGen) return@launch
                    val transport = runCatching {
                        dialer.dial(
                            candidate = candidate,
                            domain = domain,
                            identity = identity,
                            trustStore = trustStore,
                            timeoutMs = PeerDirectContract.HANDSHAKE_TIMEOUT_MS.toInt(),
                        )
                    }.getOrNull() ?: return@launch

                    if (networkGeneration.get() != expectedNetGen) {
                        runCatching { transport.close(1000, "stale_network") }
                        return@launch
                    }
                    runCatching {
                        val session = attachTransport(transport, PeerDirectContract.HANDSHAKE_TIMEOUT_MS)
                        lastVerifiedHostByPeer[session.peerDeviceId] = candidate.host
                        anySucceeded.set(true)
                    }.onFailure {
                        runCatching { transport.close(PeerDirectWire.WS_CLOSE_PROTOCOL_ERROR, "handshake_failed") }
                    }
                }
            }
            jobs.forEach { it.join() }
        }

        if (!anySucceeded.get() && networkGeneration.get() == expectedNetGen && isActiveWindow()) {
            val failures = consecutiveDialFailures.incrementAndGet()
            if (failures <= MAX_BACKOFF_ATTEMPTS) {
                val backoffMs = computeBackoffMs(failures, randomProvider())
                delay(backoffMs)
                if (networkGeneration.get() == expectedNetGen && isActiveWindow()) {
                    val trusted = trustStore.peersFor(domain)
                    if (trusted.any { !isPeerConnected(it.deviceId) }) {
                        runBoundedDialCandidates(domain, identity, expectedNetGen)
                    }
                }
            }
        }
    }

    private fun selectTopTwoCandidates(): List<PeerDirectCandidate> {
        val all = discoveredCandidates.values.toList()
        val gateway = all.firstOrNull { it.source == PeerDirectCandidateSource.HOTSPOT_GATEWAY }
        val discovered = all.firstOrNull { it.source != PeerDirectCandidateSource.HOTSPOT_GATEWAY }
            ?: lastVerifiedHostByPeer.values.firstOrNull()?.let { host ->
                PeerDirectCandidate(host = host, port = listenPort, source = PeerDirectCandidateSource.LAST_VERIFIED)
            }
        return listOfNotNull(gateway, discovered).distinctBy { "${it.host}:${it.port}" }.take(2)
    }

    private fun isActiveWindow(): Boolean = isForeground || serviceActive

    private suspend fun reconcileListenerAndDial() {
        val domain = activeDomain
        val identity = activeIdentity
        val allowed = domain != null &&
            identity != null &&
            localNetworkPermissionGrantedProvider() &&
            trustStore.peersFor(domain).isNotEmpty() &&
            isActiveWindow()
        if (allowed && domain != null && identity != null) {
            startListenerIfNeeded(domain, identity)
            triggerDialAttemptNow()
        } else {
            stopListener()
        }
    }

    private suspend fun startListenerIfNeeded(
        domain: PeerDirectDomainKey,
        identity: PeerDirectIdentityMaterial,
    ) = stateMutex.withLock {
        if (serverSocket != null && acceptJob?.isActive == true) return@withLock
        val sslContext = PeerDirectTlsFactory.createMutualTls13Context(
            identity = identity,
            domain = domain,
            trustStore = trustStore,
            nowMs = nowMs,
        )
        val server = runCatching {
            SocketPeerDirectWebSocketTransport.createServerSocket(sslContext, listenPort)
        }.getOrNull() ?: return@withLock
        serverSocket = server
        acceptJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !server.isClosed) {
                    val raw = try {
                        server.accept() as SSLSocket
                    } catch (_: Exception) {
                        break
                    }
                    launch(Dispatchers.IO) {
                        runCatching {
                            val transport = SocketPeerDirectWebSocketTransport.acceptTls13(
                                sslSocket = raw,
                                handshakeTimeoutMs = PeerDirectContract.HANDSHAKE_TIMEOUT_MS.toInt(),
                            )
                            attachTransport(transport, PeerDirectContract.HANDSHAKE_TIMEOUT_MS)
                        }.onFailure {
                            runCatching { raw.close() }
                        }
                    }
                }
            } finally {
                runCatching { server.close() }
            }
        }
    }

    private suspend fun stopListener() = stateMutex.withLock {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun closeAllSessions(reason: String) {
        dialLoopJob?.cancel()
        dialLoopJob = null
        val snapshot = stateMutex.withLock {
            val all = sessionsByPeer.values.toList()
            sessionsByPeer.clear()
            all
        }
        snapshot.forEach { it.close(1000, reason) }
        publishConnectedPeers()
    }

    private fun materializeDirectResult(
        invocationId: String,
        response: DeviceCallStatusResponse,
        transferId: String?,
    ): PeerDirectRoutedCallResult {
        val committedShot = transferId?.let { transferManager.consumeCommittedScreenshot(invocationId, it) }
        return PeerDirectRoutedCallResult(
            invocationId = invocationId,
            response = response,
            viaDirect = true,
            directTransferId = transferId,
            directScreenshotFile = committedShot?.localFile,
        )
    }

    private fun unknownOutcome(invocationId: String): PeerDirectRoutedCallResult =
        PeerDirectRoutedCallResult(
            invocationId = invocationId,
            response = DeviceCallStatusResponse(
                callId = invocationId,
                status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                result = null,
                error = DeviceCallError(
                    code = "invocation_unknown",
                    message = "暂时无法确认结果",
                ),
            ),
            viaDirect = false,
        )

    companion object {
        private val BACKOFF_BASE_SECONDS = longArrayOf(1L, 2L, 4L, 8L, 16L, 30L)
        const val MAX_BACKOFF_ATTEMPTS = 6

        fun computeBackoffMs(attemptIndex1Based: Int, random01: Double): Long {
            val idx = (attemptIndex1Based - 1).coerceIn(0, BACKOFF_BASE_SECONDS.lastIndex)
            val baseMs = BACKOFF_BASE_SECONDS[idx] * 1_000L
            val jitterFactor = 0.8 + (random01.coerceIn(0.0, 1.0) * 0.4) // ±20%
            return (baseMs.toDouble() * jitterFactor).toLong().coerceAtLeast(200L)
        }

        fun hasLocalNetworkPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 37) return true
            return ContextCompat.checkSelfPermission(
                context,
                "android.permission.ACCESS_LOCAL_NETWORK",
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}

/**
 * Android platform monitor bridging `ConnectivityManager` (Wi-Fi / hotspot default gateway
 * without requiring `NET_CAPABILITY_VALIDATED`) and `NsdManager` (`_amber-peer._tcp`, TXT `v=1`
 * with random instance name) into [PeerDirectRouter] (Contract §3).
 */
class AndroidPeerDirectPlatformMonitor(
    private val context: Context,
    private val router: PeerDirectRouter,
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = context.getSystemService(WifiManager::class.java)
    private val nsdManager = context.getSystemService(NsdManager::class.java)
    private val started = AtomicBoolean(false)

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun start() {
        if (!PeerDirectRouter.hasLocalNetworkPermission(context)) return
        if (!started.compareAndSet(false, true)) return
        registerWifiNetworkCallback()
        startNsdPublishAndBrowse()
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        networkCallback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        discoveryListener?.let { l -> runCatching { nsdManager?.stopServiceDiscovery(l) } }
        discoveryListener = null
        registrationListener?.let { l -> runCatching { nsdManager?.unregisterService(l) } }
        registrationListener = null
    }

    private fun registerWifiNetworkCallback() {
        val manager = cm ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val lp = runCatching { manager.getLinkProperties(network) }.getOrNull()
                pushWifiGateways(network, lp, networkChanged = true)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                pushWifiGateways(network, linkProperties, networkChanged = false)
            }

            override fun onLost(network: Network) {
                router.updateCandidates(emptyList(), networkChanged = true)
            }
        }
        networkCallback = cb
        runCatching { manager.registerNetworkCallback(request, cb) }
    }

    @Suppress("DEPRECATION")
    private fun pushWifiGateways(network: Network, lp: LinkProperties?, networkChanged: Boolean) {
        val selfAddrs = PeerDirectNetworkCandidates.enumerateLocalInterfaceAddresses()
        val legacyDhcp = runCatching { wifiManager?.dhcpInfo?.gateway }.getOrNull()
        val candidates = PeerDirectNetworkCandidates.extractGatewayCandidates(
            linkProperties = lp,
            network = network,
            localSelfAddresses = selfAddrs,
            legacyDhcpGatewayInt = legacyDhcp,
        )
        router.updateCandidates(candidates, networkChanged = networkChanged)
    }

    private fun startNsdPublishAndBrowse() {
        val nsd = nsdManager ?: return
        val randomBytes = ByteArray(4).also(SecureRandom()::nextBytes)
        val instanceName = "ap-" + randomBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val regInfo = NsdServiceInfo().apply {
            serviceName = instanceName
            serviceType = PeerDirectContract.NSD_SERVICE_TYPE
            port = PeerDirectContract.PORT
            setAttribute("v", "1")
        }
        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = regListener
        runCatching { nsd.registerService(regInfo, NsdManager.PROTOCOL_DNS_SD, regListener) }

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName == instanceName) return
                runCatching {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val host = info.host ?: return
                                val selfAddrs = PeerDirectNetworkCandidates.enumerateLocalInterfaceAddresses()
                                if (!PeerDirectNetworkCandidates.isAllowedLocalUnicastAddress(host, selfAddrs)) return
                                val hostStr = host.hostAddress ?: return
                                router.updateCandidates(
                                    listOf(
                                        PeerDirectCandidate(
                                            host = hostStr,
                                            port = info.port.takeIf { it in 1..65535 } ?: PeerDirectContract.PORT,
                                            source = PeerDirectCandidateSource.NSD_MDNS,
                                        ),
                                    ),
                                    networkChanged = false,
                                )
                            }
                        },
                    )
                }
            }
        }
        discoveryListener = discListener
        runCatching { nsd.discoverServices(PeerDirectContract.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener) }
    }
}
