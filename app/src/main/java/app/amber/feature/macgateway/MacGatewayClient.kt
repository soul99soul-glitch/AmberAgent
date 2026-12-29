package app.amber.feature.macgateway

import app.amber.feature.prompts.AgentSoulPutRequest
import app.amber.feature.prompts.AgentSoulState
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import app.amber.ai.ui.PROACTIVE_MESSAGE_REACTION_WHITELIST
import app.amber.ai.ui.MessageOriginRef
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody

internal val MacGatewayJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

@Serializable
enum class GatewayEndpointRole {
    @SerialName("cloud") CLOUD,
    @SerialName("mac") MAC;

    companion object {
        internal fun inferLegacy(name: String, addresses: List<String>): GatewayEndpointRole {
            val label = name.trim().lowercase()
            if (listOf("cloud", "amberd", "云端", "服务器", "server", "vps", "linux").any { it in label }) return CLOUD
            if (listOf("macbook", "imac", "mac studio", "mac mini", "mac pro", "studio mac").any { it in label }) return MAC
            return if ("mac" in label && addresses.isNotEmpty() && addresses.all(::isLocalAddress)) MAC else CLOUD
        }

        private fun isLocalAddress(address: String): Boolean {
            val host = address.trim().lowercase()
            return host in setOf("localhost", "127.0.0.1", "::1") || host.endsWith(".local") ||
                listOf("192.168.", "10.", "100.").any(host::startsWith) ||
                (host.startsWith("172.") && host.split('.').getOrNull(1)?.toIntOrNull()?.let { it in 16..31 } == true)
        }
    }
}

/** Contents of the `amber-gateway pair` QR code (`amber://gateway/pair?p=<base64url JSON>`). */
@Serializable
data class MacGatewayPairingPayload(
    val v: Int,
    val id: String,
    val name: String,
    val addrs: List<String>,
    val port: Int,
    /** base64 SHA-256 of the gateway certificate's SubjectPublicKeyInfo. */
    val fp: String,
    val s: String,
    val role: GatewayEndpointRole? = null,
) {
    companion object {
        private const val MAX_LINK_LENGTH = 4096
        private val P_QUERY = Regex("[?&]p=([A-Za-z0-9_-]+)")

        /** Accepts the full link (scanned or pasted) or a bare `p` value. */
        fun parse(text: String): MacGatewayPairingPayload? {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_LINK_LENGTH) return null
            val encoded = P_QUERY.find(trimmed)?.groupValues?.get(1) ?: trimmed
            val bytes = runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull() ?: return null
            val payload = runCatching {
                MacGatewayJson.decodeFromString(serializer(), bytes.decodeToString())
            }.getOrNull() ?: return null
            val valid = payload.v == 1 && payload.addrs.isNotEmpty() && payload.port in 1..65535 &&
                payload.fp.isNotEmpty() && payload.s.isNotEmpty()
            return payload.takeIf { valid }
        }
    }
}

/** Non-secret part of a pairing; the device token is stored next to it in app-private storage. */
@Serializable
data class MacGatewayConnection(
    val gatewayId: String,
    val name: String,
    val addrs: List<String>,
    val port: Int,
    val fingerprint: String,
    val deviceId: String,
    val role: GatewayEndpointRole? = null,
)

internal fun MacGatewayConnection.isOtherDevice(id: String): Boolean =
    id.isNotBlank() && id.trim() != deviceId.trim()

/** `GET /v1/status`. Dates are seconds since 1970; absent optionals are omitted by the Mac. */
@Serializable
data class MacGatewayStatus(
    val gateway: Gateway,
    val device: Device,
    val serverTime: Double,
    val health: Health? = null,
    /** Synara web address for replying to / approving Synara-hosted tasks; opened in the browser. */
    val synaraURL: String? = null,
    /** Monotonic server revision for the unified Agent Soul (`C-SOUL-V1`). */
    val soulRevision: Long? = null,
    /** Monotonic server revision hint for cross-platform memory sync (`C-MEM-V1`). */
    val memoryRev: Long = 0L,
    val sessions: List<Session>,
) {
    @Serializable
    data class Gateway(val id: String, val name: String)

    @Serializable
    data class Device(val id: String, val name: String, val pushRegistered: Boolean)

    @Serializable
    data class Health(
        val sampledAt: Double,
        val diskFreeBytes: Long? = null,
        val batteryPercent: Int? = null,
        val onBattery: Boolean? = null,
        val memoryPressure: String? = null,
        val thermal: String? = null,
    )

    @Serializable
    data class PendingApproval(
        val toolCallId: String,
        val tool: String,
        val detail: String? = null,
        val highRisk: Boolean = false,
        val riskLevel: String? = null,
        val targetDevice: String? = null,
        val targetSummary: String? = null,
        val diffPreview: String? = null,
        val requiresLocalApproval: Boolean? = null,
    ) {
        val effectiveRequiresLocalApproval: Boolean
            get() = requiresLocalApproval == true ||
                highRisk ||
                riskLevel.equals("L3", ignoreCase = true)
    }

    @Serializable
    data class Session(
        val key: String,
        val agent: String,
        val subject: String,
        val origin: String,
        /** App hosting the session on the Mac, e.g. "Synara". */
        val host: String? = null,
        val state: String,
        val waitReason: String? = null,
        val abnormal: Boolean = false,
        val monitored: Boolean = false,
        val updatedAt: Double = 0.0,
        val summary: String? = null,
        val pendingApproval: PendingApproval? = null,
        val conversationId: String? = null,
    )
}

/**
 * Board ordering for the Mac Gateway task list.
 *
 * The Mac decides which sessions exist; the phone only decides what to show first, so this is
 * presentation only. It exists because `/v1/status` gives no guarantee about list order: without a
 * stable sort the 10 s refresh reshuffles rows under the user's finger and `take(limit)` can drop a
 * session that is actually waiting for a decision.
 *
 * Order: waiting-on-a-human first, then running, then stalled/abnormal, then finished; each bucket
 * most-recently-updated first, keyed by session key so identical timestamps cannot flip.
 */
object MacGatewaySessionOrdering {
    fun sort(sessions: List<MacGatewayStatus.Session>): List<MacGatewayStatus.Session> =
        sessions.sortedWith(
            compareBy<MacGatewayStatus.Session> { priority(it) }
                .thenByDescending { it.updatedAt }
                .thenBy { it.key },
        )

    /** Sorts, then trims to [limit]; a waiting session is never dropped in favour of a finished one. */
    fun visible(
        sessions: List<MacGatewayStatus.Session>,
        limit: Int,
    ): List<MacGatewayStatus.Session> = sort(sessions).take(limit.coerceAtLeast(0))

    internal fun priority(session: MacGatewayStatus.Session): Int = when {
        session.state == "waiting" -> 0
        session.state == "running" -> 1
        session.state == "stalled" || session.abnormal -> 2
        session.state == "completed" -> 4
        else -> 3
    }
}

sealed class MacGatewayException(message: String) : Exception(message) {
    class Unreachable : MacGatewayException("unreachable")

    /** The Mac answered with a different certificate than the one pinned at pairing. */
    class CertificateMismatch : MacGatewayException("certificate mismatch")
    class Unauthorized : MacGatewayException("unauthorized")
    class NotFound(val code: String) : MacGatewayException(code)
    class Conflict(val code: String, val rawBody: String? = null) : MacGatewayException(code)
    open class Server(
        message: String,
        val statusCode: Int? = null,
        val retryAfterMs: Long? = null,
    ) : MacGatewayException(message)
    class MutationUnconfirmed : Server("gateway_request_unconfirmed")
    class Forbidden(
        val code: String,
        val requiresLocalApproval: Boolean = false,
        val riskLevel: String? = null,
        val targetDevice: String? = null,
        val targetSummary: String? = null,
        val diffPreview: String? = null,
    ) : Server(code)
    class InvalidResponse : MacGatewayException("invalid response")
}

@Serializable
data class MacGatewayPairResponse(val deviceId: String, val token: String, val gatewayId: String, val gatewayName: String)

/**
 * One HTTPS client per gateway. Trust is the SPKI SHA-256 from the QR code, never the system store (the
 * certificate is self-signed); pinning the key rather than a hostname keeps working when the Mac's IP
 * changes. Candidate addresses are tried in order and the first that answers is remembered.
 */
class MacGatewayClient(
    private val addrs: List<String>,
    private val port: Int,
    private val fingerprint: String,
    private val token: String?,
    private val scheme: String = "https",
    private val endpointRole: GatewayEndpointRole? = null,
) {
    // Disable only new negotiations. Existing tasks retain their pinned read/ACK path.
    @Volatile internal var collabDeliveryEnabled = true
    @Volatile private var supportsDelivery: Boolean? = null
    private val readFeatures get() = if (endpointRole == GatewayEndpointRole.CLOUD && collabDeliveryEnabled)
        mapOf(COLLAB_HEADER to COLLAB_FEATURE) else emptyMap()

    @Volatile private var participantFeatures = emptyMap<String, List<String>>()

    // Scoped to this pairing. A stale capability response must not restore a revoked peer or its pin.
    private val pendingRemovals = mutableSetOf<String>()
    @Volatile private var membershipRevision = 0L
    private val membershipMutex = Mutex()

    // Serialize the final trust + list writes with removal, never the network round trip.
    internal suspend fun <T> withMembership(revision: Long? = null, block: suspend () -> T): T =
        membershipMutex.withLock {
            if (revision != null && revision != membershipRevision) throw MacGatewayException.Conflict("device_list_changed")
            block()
        }

    internal suspend fun invalidateMembership() = withMembership { membershipRevision++ }

    internal suspend fun applyPresence(id: String, update: () -> Unit) = withMembership {
        if (id !in pendingRemovals) update()
    }

    internal fun deliveryMode(peer: String, preference: String): String {
        val features = participantFeatures[peer].orEmpty()
        if (!collabDeliveryEnabled || supportsDelivery != true || COLLAB_FEATURE !in features) return "raw"
        return when {
            preference == "summary" && "summary" in features -> "summary"
            preference == "silent" && "collab_center_v1" in features -> "silent"
            else -> "raw"
        }
    }

    internal suspend fun centerPage(after: Long): CenterPage = sendAndDecode(
        method = "GET", segments = listOf("v2", "cross-device", "sync"),
        queryParameters = mapOf("streamKey" to "tasks", "after" to after.toString()),
        requireFixedPeer = true, headers = centerHeaders,
    )

    internal suspend fun commitCenterCursor(streamKey: String, cursor: Long) {
        val saved = sendAndDecode<CenterCursor>(
            method = "POST", segments = listOf("v2", "cross-device", "sync", "cursor"),
            body = mapOf("streamKey" to streamKey, "cursor" to cursor),
            requireFixedPeer = true, headers = centerHeaders, singleAttempt = true,
        )
        if (saved.streamKey != streamKey || saved.cursor < cursor) throw MacGatewayException.InvalidResponse()
    }

    internal suspend fun centerDetail(task: String): CenterEntry = sendAndDecode(
        method = "GET", segments = listOf("v2", "cross-device", "tasks", "detail"),
        queryParameters = mapOf("taskId" to task), requireFixedPeer = true, headers = centerHeaders,
    )

    internal suspend fun centerView(task: String, unread: Boolean?, archived: Boolean?): CenterEntry = sendAndDecode(
        method = "POST", segments = listOf("v2", "cross-device", "tasks", "view"),
        rawJsonBody = kotlinx.serialization.json.buildJsonObject {
            put("taskId", JsonPrimitive(task))
            unread?.let { put("unread", JsonPrimitive(it)) }
            archived?.let { put("archived", JsonPrimitive(it)) }
        }.toString(), requireFixedPeer = true, headers = centerHeaders, singleAttempt = true,
    )

    private val centerHeaders get() = mapOf(COLLAB_HEADER to "$COLLAB_FEATURE,summary,collab_center_v1")

    private val capabilityHeaders get() = if (readFeatures.isEmpty()) emptyMap() else centerHeaders

    internal suspend fun negotiateDelivery(): Boolean {
        if (readFeatures.isEmpty()) return false
        if (supportsDelivery == null) {
            try {
                listDeviceCapabilities()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: MacGatewayException) {
                return false
            }
        }
        return collabDeliveryEnabled && supportsDelivery == true
    }

    internal suspend fun delivery(task: String, version: Int = 1): CollabEnvelope =
        sendAndDecode(method = "GET", segments = listOf("v2", "cross-device", "delivery"),
            queryParameters = mapOf("taskId" to task, "resultVersion" to version.toString()),
            headers = mapOf(COLLAB_HEADER to COLLAB_FEATURE), requireFixedPeer = true)

    internal suspend fun transition(action: DeliveryAction, command: DeliveryCommand): CollabEnvelope {
        check(action != DeliveryAction.CLAIM || collabDeliveryEnabled)
        val response = sendAndDecode<CollabEnvelope>(
            method = "POST", segments = listOf("v2", "cross-device", "delivery", action.name.lowercase()),
            rawJsonBody = MacGatewayWireJson.encodeToString(DeliveryCommand.serializer(), command),
            headers = mapOf(COLLAB_HEADER to COLLAB_FEATURE), requireFixedPeer = true, singleAttempt = true,
        )
        if (response.taskId != command.taskId || response.deliveryId != command.deliveryId ||
            response.resultVersion != command.resultVersion || response.realm != command.realm ||
            response.claimEpoch != command.claimEpoch + (if (action == DeliveryAction.CLAIM) 1 else 0)
        ) throw MacGatewayException.InvalidResponse()
        return response
    }

    private class PinMismatchException : CertificateException("SPKI pin mismatch")

    private val trustManager = object : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            val spki = chain.firstOrNull()?.publicKey?.encoded ?: throw PinMismatchException()
            val actual = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(spki))
            if (actual != fingerprint) throw PinMismatchException()
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
            throw CertificateException("client certificates are not used")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val http = OkHttpClient.Builder()
        .sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }.socketFactory, trustManager)
        // Addresses are `.local` names and raw IPs that the certificate can't list; the key pin is the trust anchor.
        .hostnameVerifier { _, _ -> true }
        .connectTimeout(5, TimeUnit.SECONDS)
        // test-push waits on FCM inside the request and the Mac answers within 20 s; timing out earlier
        // would retry the next address and send the push twice.
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val fixedPeerHttp by lazy { http.newBuilder().followRedirects(false).build() }
    private val singleAttemptHttp by lazy { fixedPeerHttp.newBuilder().retryOnConnectionFailure(false).build() }
    private val longPollHttp by lazy {
        fixedPeerHttp.newBuilder()
            .readTimeout(35, TimeUnit.SECONDS)
            .build()
    }
    private val singleAttemptLongPollHttp by lazy {
        longPollHttp.newBuilder().retryOnConnectionFailure(false).build()
    }
    private val eventStreamHttp by lazy {
        fixedPeerHttp.newBuilder()
            .readTimeout(CrossDeviceEventStreamContract.READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    @Volatile
    private var preferredAddress: String? = null

    /**
     * Server-echoed intersection of `X-Amber-Dialogue-Features` observed on v2 dialogue
     * responses. `null` until the first dialogue response arrives; `emptySet()` when an older
     * server answers without echoing the feature header.
     */
    @Volatile
    var negotiatedDialogueFeatures: Set<String>? = null
        private set

    fun supportsDialogueFeature(feature: String): Boolean =
        negotiatedDialogueFeatures?.contains(feature) == true

    suspend fun pair(secret: String, deviceName: String): MacGatewayPairResponse =
        sendAndDecode(
            method = "POST",
            segments = listOf("v1", "pair"), headers = capabilityHeaders,
            body = mapOf("secret" to secret, "platform" to "android", "deviceName" to deviceName),
        )

    suspend fun status(): MacGatewayStatus =
        sendAndDecode(method = "GET", segments = listOf("v1", "status"), headers = capabilityHeaders)

    suspend fun setMonitored(taskKey: String, monitored: Boolean) {
        send("POST", listOf("v1", "tasks", taskKey, "monitor"), mapOf("monitored" to monitored))
    }

    suspend fun decide(
        sessionKey: String,
        toolCallId: String,
        allow: Boolean,
        highRisk: Boolean = false,
        requiresLocalApproval: Boolean = false,
        riskLevel: String? = null,
        targetDevice: String? = null,
        targetSummary: String? = null,
        diffPreview: String? = null,
        verifyForeground: (suspend () -> Boolean)? = null,
    ) {
        val localApprovalOnly = highRisk ||
            requiresLocalApproval ||
            riskLevel.equals("L3", ignoreCase = true)
        suspend fun submit(verified: Boolean = false) {
            val payload = buildMap<String, Any> {
                put("sessionKey", sessionKey)
                put("toolCallId", toolCallId)
                put("allow", allow)
                if (verified) {
                    put("trustedForeground", true)
                    put("biometricVerified", true)
                }
            }
            val headers = if (verified) {
                mapOf(
                    "X-Amber-Trusted-Foreground" to "true",
                    "X-Amber-Biometric-Verified" to "true",
                    "X-Amber-Surface" to "app",
                )
            } else {
                emptyMap()
            }
            send(
                "POST", listOf("v1", "amber", "decision"),
                payload,
                headers = headers,
            )
        }
        if (localApprovalOnly && allow) {
            throw MacGatewayException.Forbidden(
                code = "high-risk actions must be approved on Mac",
                requiresLocalApproval = true,
                riskLevel = riskLevel ?: if (highRisk) "L3" else null,
                targetDevice = targetDevice,
                targetSummary = targetSummary,
                diffPreview = diffPreview,
            )
        }
        try {
            submit(verified = false)
        } catch (denial: MacGatewayException.Forbidden) {
            if (!allow || denial.requiresLocalApproval || denial.riskLevel !in setOf("L1", "L2") ||
                verifyForeground == null || !verifyForeground()) throw denial
            submit(verified = true)
        }
    }

    suspend fun registerPushToken(
        pushToken: String,
        provider: String = "fcm",
        appId: String? = null,
    ) {
        val body = buildMap<String, Any> {
            put("token", pushToken)
            put("platform", "android")
            put("provider", provider)
            appId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("appId", it) }
        }
        send("POST", listOf("v1", "push-token"), body)
    }

    /** `DELETE /v1/push-token` — explicitly unregister this device's push token (Phase 2 §2.3). */
    suspend fun unregisterPushToken() {
        send("DELETE", listOf("v1", "push-token"))
    }

    suspend fun testPush() {
        send("POST", listOf("v1", "test-push"))
    }

    suspend fun macBoard(): List<MacBoardItem> =
        sendAndDecode<MacBoardResponse>(method = "GET", segments = listOf("v1", "amber", "board")).board

    suspend fun macSchedules(): List<MacGatewaySchedule> =
        sendAndDecode<MacSchedulesResponse>(method = "GET", segments = listOf("v1", "amber", "schedules")).schedules

    suspend fun createMacSchedule(draft: MacScheduleDraft) {
        send("POST", listOf("v1", "amber", "schedules"), draft.requestBody(), singleAttempt = true)
    }

    suspend fun setMacScheduleEnabled(id: String, enabled: Boolean) {
        send("POST", listOf("v1", "amber", "schedules", id, "enabled"), mapOf("enabled" to enabled), singleAttempt = true)
    }

    suspend fun runMacSchedule(id: String) {
        send("POST", listOf("v1", "amber", "schedules", id, "run"), singleAttempt = true)
    }

    suspend fun unpair() {
        send("POST", listOf("v1", "unpair"))
    }

    /** `POST /v2/dialogue/messages` — submit a new main-dialogue message to the paired cloud Router. */
    suspend fun messages(
        requestId: String,
        text: String,
        conversationId: String? = null,
        replyTo: MessageOriginRef? = null,
        attachments: List<DialogueAttachmentWire> = emptyList(),
    ): CloudDialogueReceipt {
        CloudDialogueContract.requireValidRequestId(requestId)
        CloudDialogueContract.requireValidText(text)
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(conversationId)
        if (attachments.isNotEmpty()) requireDialogueAttachments(normalizedConversationId)
        val payload = buildMap<String, Any> {
            put("requestId", requestId)
            put("text", text)
            normalizedConversationId?.let { put("conversationId", it) }
            replyTo?.let { ref ->
                require(ref.isValid() && !ref.isLocalLedger()) { "invalid cloud replyTo reference" }
                put("replyTo", ref.toReplyRefWireJson())
            }
            if (attachments.isNotEmpty()) {
                put("attachments", JsonArray(attachments.map(DialogueAttachmentWire::toWireJson)))
            }
        }
        val receipt = sendAndDecode<CloudDialogueReceipt>(
            method = "POST",
            segments = listOf("v2", "dialogue", "messages"),
            body = payload,
            headers = dialogueHeaders(normalizedConversationId),
            recordDialogueFeatures = true,
            requireFixedPeer = attachments.isNotEmpty() || requestId.startsWith(CONTINUATION_PREFIX),
        )
        if (attachments.isNotEmpty() && !supportsDialogueFeature(CloudDialogueContract.FEATURE_ATTACHMENTS_V1)) {
            throw MacGatewayException.Server("dialogue_attachments_unavailable")
        }
        return receipt
    }

    /** `POST /v2/work-items/{id}/inputs` — append a followup input to a specific non-terminal task. */
    suspend fun inputs(
        workItemId: String,
        requestId: String,
        text: String,
        conversationId: String? = null,
        replyTo: MessageOriginRef? = null,
        attachments: List<DialogueAttachmentWire> = emptyList(),
    ): CloudDialogueReceipt {
        require(workItemId.isNotBlank()) { "workItemId must not be blank" }
        CloudDialogueContract.requireValidRequestId(requestId)
        CloudDialogueContract.requireValidText(text)
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(conversationId)
        if (attachments.isNotEmpty()) requireDialogueAttachments(normalizedConversationId)
        val payload = buildMap<String, Any> {
            put("requestId", requestId)
            put("text", text)
            normalizedConversationId?.let { put("conversationId", it) }
            replyTo?.let { ref ->
                require(ref.isValid() && !ref.isLocalLedger()) { "invalid cloud replyTo reference" }
                put("replyTo", ref.toReplyRefWireJson())
            }
            if (attachments.isNotEmpty()) {
                put("attachments", JsonArray(attachments.map(DialogueAttachmentWire::toWireJson)))
            }
        }
        val receipt = sendAndDecode<CloudDialogueReceipt>(
            method = "POST",
            segments = listOf("v2", "work-items", workItemId, "inputs"),
            body = payload,
            headers = dialogueHeaders(normalizedConversationId),
            recordDialogueFeatures = true,
            requireFixedPeer = attachments.isNotEmpty(),
        )
        if (attachments.isNotEmpty() && !supportsDialogueFeature(CloudDialogueContract.FEATURE_ATTACHMENTS_V1)) {
            throw MacGatewayException.Server("dialogue_attachments_unavailable")
        }
        return receipt
    }

    suspend fun requireDialogueAttachments(conversationId: String?) {
        if (negotiatedDialogueFeatures == null) events(after = 0L, limit = 1, conversationId = conversationId)
        if (!supportsDialogueFeature(CloudDialogueContract.FEATURE_ATTACHMENTS_V1)) {
            throw MacGatewayException.Server("dialogue_attachments_unavailable")
        }
    }

    /** `POST /v2/work-items/{id}/stop` — physically stop and settle a running task. */
    suspend fun stop(
        workItemId: String,
        requestId: String,
        conversationId: String? = null,
    ): CloudDialogueReceipt {
        require(workItemId.isNotBlank()) { "workItemId must not be blank" }
        CloudDialogueContract.requireValidRequestId(requestId)
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(conversationId)
        val payload = buildMap<String, Any> {
            put("requestId", requestId)
            normalizedConversationId?.let { put("conversationId", it) }
        }
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "work-items", workItemId, "stop"),
            body = payload,
            headers = dialogueHeaders(normalizedConversationId),
            recordDialogueFeatures = true,
        )
    }

    /** `GET /v2/dialogue/receipts/{requestId}` — query receipt state (`received`/`consumed`/`cancelled`) and `workItemIds`. */
    suspend fun receipts(
        requestId: String,
        conversationId: String? = null,
    ): CloudDialogueReceipt {
        CloudDialogueContract.requireValidRequestId(requestId)
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(conversationId)
        return sendAndDecode(
            method = "GET",
            segments = listOf("v2", "dialogue", "receipts", requestId),
            headers = dialogueHeaders(normalizedConversationId),
        )
    }

    /** `GET /v2/dialogue/events?after={after}&limit={limit}` — poll incremental dialogue timeline events. */
    suspend fun events(
        after: Long = 0L,
        limit: Int = 100,
        conversationId: String? = null,
        scoped: Boolean = false,
    ): CloudDialogueEventsPage {
        require(after >= 0L) { "after cursor must be non-negative" }
        val clampedLimit = limit.coerceIn(1, 100)
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(conversationId)
        return sendAndDecode(
            method = "GET",
            segments = listOf("v2", "dialogue", "events"),
            queryParameters = buildMap {
                put("after", after.toString())
                put("limit", clampedLimit.toString())
                if (scoped) put("conversationId", requireNotNull(normalizedConversationId))
            },
            headers = dialogueHeaders(normalizedConversationId),
            recordDialogueFeatures = true,
        )
    }

    /**
     * `PUT /v2/dialogue/messages/{eventId}/reaction` — set or withdraw the authenticated user's
     * reaction on a canonical message anchor. Pass `emoji = null` to withdraw.
     */
    suspend fun putReaction(
        target: MessageOriginRef,
        requestId: String,
        baseSeq: Long,
        emoji: String?,
    ): CloudDialogueReactionResult {
        require(target.isValid() && !target.isLocalLedger()) { "invalid cloud reaction target" }
        val validEventId = target.eventId.trim()
        require(validEventId.length in 1..160 && validEventId != "." && validEventId != "..") { "invalid eventId" }
        CloudDialogueContract.requireValidRequestId(requestId)
        require(baseSeq >= 0L) { "baseSeq must be non-negative" }
        val normalizedEmoji = emoji
        if (normalizedEmoji != null) {
            require(normalizedEmoji in PROACTIVE_MESSAGE_REACTION_WHITELIST) {
                "emoji must be in allowed reaction whitelist"
            }
        }
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(target.conversationId)
            ?: throw MacGatewayException.Server("invalid_request")
        val payload = buildMap<String, Any> {
            put("conversationId", normalizedConversationId)
            put("originLedgerId", target.originLedgerId.trim())
            put("requestId", requestId)
            put("baseSeq", baseSeq)
            put("emoji", normalizedEmoji?.let(::JsonPrimitive) ?: JsonNull)
        }
        return sendAndDecode(
            method = "PUT",
            segments = listOf("v2", "dialogue", "messages", validEventId, "reaction"),
            body = payload,
            headers = dialogueHeaders(normalizedConversationId),
            recordDialogueFeatures = true,
        )
    }

    /** Decodes the authoritative current reaction state returned in a 409 Conflict body. */
    fun decodeReactionConflictCurrent(conflict: MacGatewayException.Conflict): CloudDialogueReactionResult? {
        val raw = conflict.rawBody?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val obj = MacGatewayJson.parseToJsonElement(raw).jsonObject
            if (obj["error"]?.jsonPrimitive?.content != "reaction_conflict") return null
            val candidate = obj["current"] ?: return null
            MacGatewayJson.decodeFromJsonElement(CloudDialogueReactionResult.serializer(), candidate)
        }.getOrNull()
    }

    private fun MessageOriginRef.toReplyRefWireJson(): JsonObject = buildJsonObject {
        put("conversationId", conversationId.trim())
        put("originLedgerId", originLedgerId.trim())
        put("eventId", eventId.trim())
    }

    private fun recordNegotiatedDialogueFeatures(headers: okhttp3.Headers) {
        val raw = headers[CloudDialogueContract.FEATURES_HEADER]
        negotiatedDialogueFeatures = CloudDialogueContract.parseSupportedFeaturesHeader(raw)
    }

    private fun dialogueHeaders(conversationId: String?): Map<String, String> = buildMap {
        put(CloudDialogueContract.VERSION_HEADER, CloudDialogueContract.VERSION)
        val features = CloudDialogueContract.CLIENT_SUPPORTED_FEATURES_HEADER
        if (supportsDelivery == true && readFeatures.isNotEmpty()) {
            put(COLLAB_HEADER, COLLAB_FEATURE)
            put(CloudDialogueContract.FEATURES_HEADER, "$features,$COLLAB_FEATURE")
        } else put(CloudDialogueContract.FEATURES_HEADER, features)
        conversationId?.let { put(CloudDialogueContract.CONVERSATION_HEADER, it) }
    }

    /** `GET /v2/soul` — fetch authoritative cross-platform Agent Soul state (`C-SOUL-V1.1`). */
    suspend fun getSoul(): AgentSoulState =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "soul"),
            requireFixedPeer = true,
        )

    /** `PUT /v2/soul` — update cross-platform Agent Soul state (`C-SOUL-V1.1`). */
    suspend fun putSoul(request: AgentSoulPutRequest): AgentSoulState =
        sendAndDecode(
            method = "PUT",
            segments = listOf("v2", "soul"),
            requireFixedPeer = true,
            body = buildMap<String, Any> {
                put("displayName", request.displayName)
                put("tagline", request.tagline)
                put("soulMarkdown", request.soulMarkdown)
                put("userAddressing", request.userAddressing)
                put("avatarPresetId", request.avatarPresetId)
                put("isDefault", request.isDefault)
                put("updatedAtMs", request.updatedAtMs)
                put("source", request.source)
                request.baseRevision?.let { put("baseRevision", it) }
            },
        )

    /** Decodes `{"error":"soul_revision_conflict","current":AgentSoulState}` from a 409 Conflict body. */
    fun decodeSoulConflictCurrent(conflict: MacGatewayException.Conflict): AgentSoulState? {
        val raw = conflict.rawBody?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val obj = MacGatewayJson.parseToJsonElement(raw).jsonObject
            val currentEl = obj["current"] ?: return null
            MacGatewayJson.decodeFromJsonElement(AgentSoulState.serializer(), currentEl)
        }.getOrNull()
    }

    internal suspend fun getSyncMessages(afterSeq: Long, limit: Int = 200): ChatSyncPage =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "sync", "messages"),
            requireFixedPeer = true,
            queryParameters = mapOf(
                "afterSeq" to afterSeq.coerceAtLeast(0).toString(),
                "limit" to limit.coerceIn(1, 200).toString(),
            ),
        )

    internal suspend fun postSyncMessages(batch: ChatSyncBatch): ChatSyncResponse {
        val body = batch.encode()
        require(batch.messages.size in 1..50 && body.toByteArray().size <= CHAT_BATCH_BYTES)
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "sync", "messages"),
            requireFixedPeer = true,
            rawJsonBodyProvider = { body },
        )
    }

    /** `GET /v2/memory/changes?since=<rev>&limit=1..200` — incremental memory pull (`C-MEM-V1`). */
    suspend fun getMemoryChanges(since: Long, limit: Int = 200): MemoryChangesResponseDto =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "memory", "changes"),
            requireFixedPeer = true,
            queryParameters = mapOf(
                "since" to since.coerceAtLeast(0L).toString(),
                "limit" to limit.coerceIn(1, 200).toString(),
            ),
        )

    /** `POST /v2/memory/batch` — state-idempotent memory batch push (`C-MEM-V1`). */
    suspend fun postMemoryBatch(request: MemoryBatchRequestDto): MemoryBatchResponseDto =
        sendAndDecode(
            method = "POST",
            segments = listOf("v2", "memory", "batch"),
            requireFixedPeer = true,
            rawJsonBodyProvider = { MemorySyncWireJson.encodeToString(MemoryBatchRequestDto.serializer(), request) },
        )

    internal suspend fun storylines(): StorylineFeed = sendAndDecode(
        method = "GET", segments = listOf("v2", "proactive", "storylines"), requireFixedPeer = true,
    )

    internal suspend fun createStoryline(request: StorylineRequest): CloudStoryline {
        val receipt = sendAndDecode<StorylineReceipt>(
            method = "POST", segments = listOf("v2", "proactive", "storylines"), requireFixedPeer = true,
            rawJsonBodyProvider = { MacGatewayJson.encodeToString(StorylineRequest.serializer(), request) },
        )
        return receipt.storyline.takeIf { it.id.isNotBlank() } ?: throw MacGatewayException.InvalidResponse()
    }

    internal suspend fun stopStoryline(id: String, delete: Boolean) {
        val path = listOf("v2", "proactive", "storylines", ProactiveContract.requireValidResourceId(id))
        val receipt = sendAndDecode<StopStorylineReceipt>(
            method = if (delete) "DELETE" else "POST",
            segments = if (delete) path else path + "mute", requireFixedPeer = true,
        )
        if (receipt.id != id || !(if (delete) receipt.deleted else receipt.muted)) throw MacGatewayException.InvalidResponse()
    }

    suspend fun proactiveSummary(): CloudProactiveSummary =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "proactive", "summary"),
        )

    /** `GET /v2/proactive/signals/{signalId}` — fetch a single proactive card event; returns `null` on 404. */
    suspend fun proactiveSignal(signalId: String, conversationId: String? = null): CloudDialogueEvent? {
        val validSignalId = ProactiveContract.requireValidSignalId(signalId)
        return try {
            sendAndDecode<ProactiveSignalResponseDto>(
                method = "GET",
                segments = listOf("v2", "proactive", "signals", validSignalId),
                queryParameters = conversationId?.let { mapOf("conversationId" to it) }.orEmpty(),
            ).event
        } catch (_: MacGatewayException.NotFound) {
            null
        }
    }

    /** `POST /v2/proactive/signals/{signalId}/feedback` — submit idempotent feedback for a proactive card. */
    suspend fun proactiveFeedback(
        signalId: String,
        action: String,
        snoozeMinutes: Int? = null,
        muteHours: Int? = null,
        conversationId: String? = null,
    ): ProactiveFeedbackResult {
        val validSignalId = ProactiveContract.requireValidSignalId(signalId)
        val validAction = ProactiveContract.requireValidFeedbackAction(action)
        val payload = buildMap<String, Any> {
            put("action", validAction)
            snoozeMinutes?.let { put("snoozeMinutes", it) }
            muteHours?.let { put("muteHours", it) }
        }
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "proactive", "signals", validSignalId, "feedback"),
            queryParameters = conversationId?.let { mapOf("conversationId" to it) }.orEmpty(),
            body = payload,
        )
    }

    /** `POST /v2/proactive/restraint/unmute` — unmute a previously muted proactive topic. */
    suspend fun proactiveUnmute(topicKey: String): CloudProactiveRestraintSnapshot {
        val trimmed = topicKey.trim()
        require(trimmed.isNotEmpty()) { "topicKey must not be blank" }
        return sendAndDecode<ProactiveRestraintEnvelopeDto>(
            method = "POST",
            segments = listOf("v2", "proactive", "restraint", "unmute"),
            body = mapOf("topicKey" to trimmed),
        ).restraint
    }

    /** `PATCH /v2/proactive/restraint` — partially update restraint, heartbeat, or auto-reaction settings (changed keys only). */
    suspend fun proactivePatchRestraint(patch: CloudProactiveRestraintPatch): CloudProactiveRestraintSnapshot {
        val payload = ProactiveHeartbeatConfig.buildRestraintPatchPayload(patch)
        val updated = sendAndDecode<ProactiveRestraintEnvelopeDto>(
            method = "PATCH",
            segments = listOf("v2", "proactive", "restraint"),
            body = payload,
        ).restraint
        if (!updated.confirmsHeartbeatPatch(patch)) throw MacGatewayException.MutationUnconfirmed()
        return updated
    }

    /** `PATCH /v2/proactive/monitors/{id}` — toggle enabled state of a Watchtower monitor. */
    suspend fun proactiveSetMonitorEnabled(id: String, enabled: Boolean): CloudProactiveMonitorRecord {
        val validId = ProactiveContract.requireValidResourceId(id, "monitorId")
        return sendAndDecode<ProactiveMonitorEnvelopeDto>(
            method = "PATCH",
            segments = listOf("v2", "proactive", "monitors", validId),
            body = mapOf("enabled" to enabled),
        ).monitor
    }

    /** `DELETE /v2/proactive/monitors/{id}` — delete a Watchtower monitor. */
    suspend fun proactiveDeleteMonitor(id: String) {
        val validId = ProactiveContract.requireValidResourceId(id, "monitorId")
        send(
            method = "DELETE",
            segments = listOf("v2", "proactive", "monitors", validId),
        )
    }

    /** `PATCH /v2/proactive/monitors/{id}` — update monitor deliveryMode (`immediate` | `digest`). */
    suspend fun proactiveSetMonitorDeliveryMode(id: String, mode: String): CloudProactiveMonitorRecord {
        val validId = ProactiveContract.requireValidResourceId(id, "monitorId")
        val normalizedMode = ProactiveContract.normalizeDeliveryMode(mode)
        return sendAndDecode<ProactiveMonitorEnvelopeDto>(
            method = "PATCH",
            segments = listOf("v2", "proactive", "monitors", validId),
            body = mapOf("deliveryMode" to normalizedMode),
        ).monitor
    }

    /**
     * `POST /v2/proactive/monitors` — create a GitHub Releases Atom monitor after strictly
     * validating both `owner` and `repo` segments.
     */
    suspend fun proactiveCreateGithubReleaseMonitor(
        owner: String,
        repo: String,
        deliveryMode: String = ProactiveContract.DELIVERY_MODE_IMMEDIATE,
    ): CloudProactiveMonitorRecord {
        val (title, url) = ProactiveContract.buildGithubReleaseAtomUrl(owner, repo)
        val normalizedMode = ProactiveContract.normalizeDeliveryMode(deliveryMode)
        return sendAndDecode<ProactiveMonitorEnvelopeDto>(
            method = "POST",
            segments = listOf("v2", "proactive", "monitors"),
            body = mapOf(
                "title" to title,
                "url" to url,
                "deliveryMode" to normalizedMode,
            ),
        ).monitor
    }

    /** `PATCH /v2/proactive/webhooks/{id}` — toggle enabled state of a personal inbound webhook. */
    suspend fun proactiveSetWebhookEnabled(id: String, enabled: Boolean): CloudProactiveWebhookRecord {
        val validId = ProactiveContract.requireValidResourceId(id, "webhookId")
        return sendAndDecode<ProactiveWebhookEnvelopeDto>(
            method = "PATCH",
            segments = listOf("v2", "proactive", "webhooks", validId),
            body = mapOf("enabled" to enabled),
        ).webhook
    }

    /** `DELETE /v2/proactive/webhooks/{id}` — delete a personal inbound webhook. */
    suspend fun proactiveDeleteWebhook(id: String) {
        val validId = ProactiveContract.requireValidResourceId(id, "webhookId")
        send(
            method = "DELETE",
            segments = listOf("v2", "proactive", "webhooks", validId),
        )
    }

    /** `DELETE /v2/proactive/wakeups/{id}` — cancel a pending self-wakeup reminder. */
    suspend fun proactiveCancelWakeup(id: String) {
        val validId = ProactiveContract.requireValidResourceId(id, "wakeupId")
        send(
            method = "DELETE",
            segments = listOf("v2", "proactive", "wakeups", validId),
        )
    }

    /** `PUT /v2/devices/self/capabilities` — announce Android device capabilities and consent map. */
    suspend fun putDeviceCapabilities(
        request: DeviceCapabilitiesRequest,
        deviceName: String? = request.deviceName,
    ): DeviceCapabilitiesSnapshot {
        val normalizedDeviceName = AndroidDeviceNameResolver.normalize(deviceName ?: request.deviceName)
        val payload = if (normalizedDeviceName != request.deviceName) {
            request.copy(deviceName = normalizedDeviceName)
        } else {
            request
        }
        return sendAndDecode(
            method = "PUT",
            segments = listOf("v2", "devices", "self", "capabilities"),
            headers = capabilityHeaders,
            requireFixedPeer = true,
            rawJsonBodyProvider = {
                MacGatewayWireJson.encodeToString(DeviceCapabilitiesRequest.serializer(), payload)
            },
        )
    }

    /** `GET /v2/devices/self/calls?wait=0..25` — long-poll inbound cloud-to-device tool calls. */
    suspend fun pollDeviceCalls(waitSeconds: Int = DeviceToolContract.MAX_LONG_POLL_SECONDS): List<DeviceCallPollItem> {
        val clamped = waitSeconds.coerceIn(0, DeviceToolContract.MAX_LONG_POLL_SECONDS)
        val body = send(
            method = "GET",
            segments = listOf("v2", "devices", "self", "calls"),
            queryParameters = mapOf("wait" to clamped.toString()),
            requireFixedPeer = true,
            longPoll = clamped > 0,
        )
        return runCatching {
            MacGatewayJson.decodeFromString(ListSerializer(DeviceCallPollItem.serializer()), body)
        }.getOrElse { throw MacGatewayException.InvalidResponse() }
    }

    /** `POST /v2/devices/self/calls/{callId}/result` — submit bounded result (<= 64 KB) for a polled call. */
    suspend fun submitDeviceCallResult(
        callId: String,
        request: DeviceCallResultRequest,
    ): DeviceCallResultAck {
        val validCallId = RelayContract.validateResourceId(callId)
        val encoded = MacGatewayWireJson.encodeToString(DeviceCallResultRequest.serializer(), request)
        require(encoded.toByteArray(Charsets.UTF_8).size <= DeviceToolContract.MAX_RESULT_PAYLOAD_BYTES) {
            "Device call result payload exceeds ${DeviceToolContract.MAX_RESULT_PAYLOAD_BYTES} bytes"
        }
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "devices", "self", "calls", validCallId, "result"),
            rawJsonBody = encoded,
            requireFixedPeer = true,
        )
    }

    /** `GET /v2/devices/capabilities` — read paired device capability snapshots for UI/Agent awareness. */
    suspend fun listDeviceCapabilities(): List<DeviceCapabilitiesSnapshot> =
        listDeviceCapabilitiesWithPeerDirect(peerDirectFull = false).devices

    /**
     * `GET /v2/devices/capabilities?peerDirect=1` — reads full paired member set for Peer Direct v1
     * trust synchronization and inspects the `X-Amber-Peer-Direct: 1` response marker (Contract §1.2).
     */
    suspend fun listDeviceCapabilitiesWithPeerDirect(
        peerDirectFull: Boolean = true,
    ): DeviceCapabilitiesListResult {
        val revision = membershipRevision
        val query = if (peerDirectFull) mapOf("peerDirect" to "1") else emptyMap()
        val (snapshots, headers) = sendWithHeaders(
            method = "GET",
            segments = listOf("v2", "devices", "capabilities"),
            headers = capabilityHeaders,
            queryParameters = query,
            requireFixedPeer = true,
        ) { payload ->
            val snapshots = runCatching {
                val parsed = MacGatewayJson.parseToJsonElement(payload.body)
                val array = when (parsed) {
                    is JsonArray -> parsed
                    is JsonObject -> parsed["devices"]?.jsonArray
                        ?: parsed["items"]?.jsonArray
                        ?: throw MacGatewayException.InvalidResponse()
                    else -> throw MacGatewayException.InvalidResponse()
                }
                MacGatewayJson.decodeFromJsonElement(ListSerializer(DeviceCapabilitiesSnapshot.serializer()), array)
            }.getOrElse { error ->
                if (error is MacGatewayException) throw error
                throw MacGatewayException.InvalidResponse()
            }
            snapshots to payload.headers
        }
        return withMembership(revision) {
            val devices = if (pendingRemovals.isEmpty()) snapshots else {
                pendingRemovals.retainAll(snapshots.map { it.deviceId }.toSet())
                snapshots.filterNot { it.deviceId in pendingRemovals }
            }
            val advertised = headers.values(COLLAB_HEADER).flatMap { it.split(',') }.map { it.trim() }
            participantFeatures = devices.associate { it.deviceId to it.features.filter(advertised::contains) }
            supportsDelivery = COLLAB_FEATURE in advertised
            val headerVal = headers[PeerDirectContract.HEADER_PEER_DIRECT]?.trim()
            DeviceCapabilitiesListResult(
                devices = devices,
                peerDirectFullSync = peerDirectFull && headerVal == "1",
                membershipRevision = revision,
            )
        }
    }

    /** `PATCH /v2/devices/{deviceId}` — rename a paired device on the cloud gateway. */
    suspend fun renameDevice(deviceId: String, name: String): String {
        val validDeviceId = RelayContract.validateResourceId(deviceId)
        val trimmed = AndroidDeviceNameResolver.normalize(name)
            ?: throw IllegalArgumentException("Device name must not be blank")
        val body = send(
            method = "PATCH",
            segments = listOf("v2", "devices", validDeviceId),
            body = mapOf("name" to trimmed),
            requireFixedPeer = true,
        )
        return runCatching {
            val obj = MacGatewayJson.parseToJsonElement(body).jsonObject
            val returned = obj["deviceName"]?.jsonPrimitive?.contentOrNull
                ?: obj["name"]?.jsonPrimitive?.contentOrNull
                ?: obj["device"]?.jsonObject?.get("deviceName")?.jsonPrimitive?.contentOrNull
                ?: obj["device"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
            AndroidDeviceNameResolver.normalize(returned) ?: trimmed
        }.getOrDefault(trimmed)
    }

    suspend fun removeDevice(deviceId: String) {
        val id = RelayContract.validateResourceId(deviceId)
        try {
            sendWithHeaders(
                method = "DELETE",
                segments = listOf("v2", "devices", id),
                requireFixedPeer = true,
                singleAttempt = true,
            ) { response ->
                val receipt = decode<JsonObject>(response.body)
                if (response.code != 200 || receipt["ok"] != JsonPrimitive(true) ||
                    receipt["removed"] != JsonPrimitive(true) || receipt["deviceId"] != JsonPrimitive(id)
                ) throw MacGatewayException.InvalidResponse()
            }
        } catch (missing: MacGatewayException.NotFound) {
            // Only an explicit device tombstone confirms removal on an older or mixed fleet.
            if (missing.code != "device_not_found") throw missing
        }
        withMembership {
            pendingRemovals += id
            membershipRevision++
        }
    }

    /** `POST /v2/relay/items` — upload an Amber Drop clipboard/image/file relay item (decoded <= 8 MB). */
    suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta = withContext(Dispatchers.IO) {
        val normalizedKind = RelayContract.normalizeKind(request.kind)
        val normalizedPlatform = request.targetPlatform?.let { raw ->
            RelayContract.normalizePlatformOrNull(raw)
                ?: throw IllegalArgumentException("Unsupported targetPlatform: $raw")
        }
        val normalizedTtl = request.ttlSeconds?.coerceIn(1, RelayContract.MAX_TTL_SECONDS)
        val hasText = request.text != null
        val hasData = !request.dataBase64.isNullOrBlank()
        require(if (normalizedKind == RelayContract.KIND_CLIPBOARD) hasText && !hasData else hasData && !hasText) {
            "Relay item must contain the payload for its kind"
        }
        request.dataBase64?.let { b64 ->
            require(RelayContract.estimateBase64DecodedBytes(b64) <= RelayContract.MAX_DECODED_BYTES) {
                "Relay item exceeds ${RelayContract.MAX_DECODED_BYTES} byte limit"
            }
        }
        request.text?.let { txt ->
            require(txt.toByteArray(Charsets.UTF_8).size <= RelayContract.MAX_DECODED_BYTES) {
                "Relay text exceeds ${RelayContract.MAX_DECODED_BYTES} byte limit"
            }
        }
        val sanitized = request.copy(
            kind = normalizedKind,
            targetPlatform = normalizedPlatform,
            ttlSeconds = normalizedTtl,
        )
        sendAndDecode(
            method = "POST",
            segments = listOf("v2", "relay", "items"),
            requireFixedPeer = true,
            singleAttempt = true,
            rawJsonBodyProvider = {
                MacGatewayWireJson.encodeToString(RelayItemCreateRequest.serializer(), sanitized).also {
                    require(it.toByteArray(Charsets.UTF_8).size <= RelayContract.MAX_HTTP_BODY_BYTES) {
                        "Relay request exceeds the gateway body limit"
                    }
                }
            },
        )
    }

    /** `GET /v2/relay/items?since=<ms>&targetSelf=true` — list Amber Drop inbox metadata. */
    suspend fun listRelayItems(
        sinceMs: Long? = null,
        targetSelf: Boolean = true,
    ): RelayItemListResponse =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "relay", "items"),
            queryParameters = buildMap {
                sinceMs?.takeIf { it > 0L }?.let { put("since", it.toString()) }
                put("targetSelf", targetSelf.toString())
            },
            requireFixedPeer = true,
        )

    /** `GET /v2/relay/items/{id}` — download full Amber Drop item payload (decoded <= 8 MB). */
    suspend fun getRelayItem(id: String): RelayItemDetail = withContext(Dispatchers.IO) {
        val validId = RelayContract.validateResourceId(id)
        val detail = sendAndDecode<RelayItemDetail>(
            method = "GET",
            segments = listOf("v2", "relay", "items", validId),
            requireFixedPeer = true,
            responseByteLimit = RelayContract.MAX_HTTP_BODY_BYTES,
        )
        val dataSize = detail.dataBase64?.let(RelayContract::estimateBase64DecodedBytes) ?: 0
        val textSize = detail.text?.toByteArray(Charsets.UTF_8)?.size ?: 0
        if (detail.id != validId || dataSize.toLong() + textSize > RelayContract.MAX_DECODED_BYTES) {
            throw MacGatewayException.InvalidResponse()
        }
        detail
    }

    /** `DELETE /v2/relay/items/{id}` — remove an Amber Drop item after delivery or dismissal. */
    suspend fun deleteRelayItem(id: String): RelayItemDeleteResponse {
        val validId = RelayContract.validateResourceId(id)
        return sendAndDecode(
            method = "DELETE",
            segments = listOf("v2", "relay", "items", validId),
            requireFixedPeer = true,
        )
    }

    // -----------------------------------------------------------------------
    // Cross-Device Wave 2 (#3 Approvals, #4 DeviceContextSnapshot, #5 Todos/Rules, #7 Handoff)
    // -----------------------------------------------------------------------

    /** `GET /v2/approvals/pending` — fetch unified cross-device pending approvals & ask_user prompts. */
    suspend fun getPendingApprovals(): PendingApprovalsResponse =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "approvals", "pending"),
            requireFixedPeer = true,
        )

    /** `POST /v2/devices/self/approvals` — report a local pending approval/ask_user to Cloud for cross-device visibility and remote resolution. */
    suspend fun reportDeviceApproval(
        request: DeviceApprovalReportRequest,
    ): DeviceApprovalReportResponse =
        sendAndDecode(
            method = "POST",
            segments = listOf("v2", "devices", "self", "approvals"),
            requireFixedPeer = true,
            rawJsonBodyProvider = {
                MacGatewayWireJson.encodeToString(DeviceApprovalReportRequest.serializer(), request)
            },
        )

    /** `POST /v2/approvals/{id}/resolve` — idempotently approve, deny, or answer a cross-device approval. */
    suspend fun resolvePendingApproval(
        id: String,
        request: ApprovalResolveRequest,
        trustedForeground: Boolean = false,
    ): ApprovalResolveResponse {
        val validId = id.trim()
        require(
            validId.length in 1..256 && validId !in setOf(".", "..") &&
                validId.none { it == '/' || it == '\\' || it == '%' || it.isISOControl() },
        ) { "Invalid approval id" }
        val decision = request.decision.trim().lowercase()
        require(decision in CrossDeviceWave2Contract.ALLOWED_DECISIONS) {
            "Unsupported approval decision: ${request.decision}"
        }
        if (decision == CrossDeviceWave2Contract.DECISION_ANSWER) {
            require(!request.answer.isNullOrBlank()) { "Approval answer must not be blank" }
        }
        val sanitized = request.copy(
            decision = decision,
            answer = request.answer?.trim()?.takeIf { it.isNotEmpty() },
            reason = request.reason?.trim()?.takeIf { it.isNotEmpty() },
            actorPlatform = request.actorPlatform ?: CrossDeviceWave2Contract.PLATFORM_ANDROID,
            trustedForeground = if (trustedForeground) true else request.trustedForeground,
            biometricVerified = if (trustedForeground) true else request.biometricVerified,
        )
        val response = sendAndDecode<ApprovalResolveResponse>(
            method = "POST",
            segments = listOf("v2", "approvals", validId, "resolve"),
            requireFixedPeer = true,
            headers = if (trustedForeground) {
                mapOf(
                    "X-Amber-Surface" to "app",
                    "X-Amber-Trusted-Foreground" to "true",
                    "X-Amber-Biometric-Verified" to "true",
                )
            } else {
                mapOf("X-Amber-Surface" to "app")
            },
            rawJsonBodyProvider = {
                MacGatewayWireJson.encodeToString(ApprovalResolveRequest.serializer(), sanitized)
            },
        )
        val expectedStatus = when (decision) {
            CrossDeviceWave2Contract.DECISION_APPROVE -> CrossDeviceWave2Contract.STATUS_APPROVED
            CrossDeviceWave2Contract.DECISION_DENY -> CrossDeviceWave2Contract.STATUS_DENIED
            else -> CrossDeviceWave2Contract.STATUS_ANSWERED
        }
        val status = response.normalizedStatus
        val validOutcome = response.isAwaitingOrSuspended || status == "failed" ||
            status == CrossDeviceWave2Contract.STATUS_EXPIRED ||
            (response.resolved && (response.isDeniedOrRejected || status == expectedStatus ||
                status == CrossDeviceWave2Contract.STATUS_ALREADY_RESOLVED))
        if (response.id != validId || !validOutcome) throw MacGatewayException.InvalidResponse()
        return response
    }

    /** `PUT /v2/device-context/snapshot` — upload privacy-safe live Android presence snapshot. */
    suspend fun putDeviceContextSnapshot(
        request: DeviceContextSnapshotUpload,
    ): DeviceContextSnapshotResponse {
        val sanitized = request.copy(
            platform = CrossDeviceWave2Contract.PLATFORM_ANDROID,
            foregroundState = CrossDeviceWave2Contract.normalizeForegroundState(request.foregroundState),
            batteryPercent = request.batteryPercent?.coerceIn(0, 100),
            networkType = CrossDeviceWave2Contract.normalizeNetworkType(request.networkType),
            activeSummary = CrossDeviceWave2Contract.sanitizeActiveSummary(request.activeSummary),
        )
        return sendAndDecode(
            method = "PUT",
            segments = listOf("v2", "device-context", "snapshot"),
            requireFixedPeer = true,
            singleAttempt = true,
            rawJsonBodyProvider = {
                MacGatewayWireJson.encodeToString(DeviceContextSnapshotUpload.serializer(), sanitized)
            },
        )
    }

    /** `GET /v2/device-context/snapshot` — fetch live device context snapshot metadata / peer presence. */
    suspend fun getDeviceContextSnapshot(): DeviceContextSnapshotResponse =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "device-context", "snapshot"),
            requireFixedPeer = true,
        )

    suspend fun deleteDeviceContextSnapshot() {
        send(
            method = "DELETE",
            segments = listOf("v2", "device-context", "snapshot"),
            requireFixedPeer = true,
        )
    }

    /** `GET /v2/todos?since=<ms>` — incremental PersonalTodo pull (LWW + soft-delete). */
    suspend fun getTodos(sinceMs: Long = 0L): TodoSyncListResponse =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "todos"),
            queryParameters = mapOf("since" to sinceMs.coerceAtLeast(0L).toString()),
            requireFixedPeer = true,
        )

    /** `POST /v2/todos/batch` — LWW batch merge for PersonalTodo items & tombstones. */
    suspend fun postTodosBatch(request: TodoSyncBatchRequest): TodoSyncBatchResponse =
        sendAndDecode(
            method = "POST",
            segments = listOf("v2", "todos", "batch"),
            requireFixedPeer = true,
            rawJsonBodyProvider = {
                MacGatewayWireJson.encodeToString(TodoSyncBatchRequest.serializer(), request)
            },
        )

    /** `GET /v2/rules` — fetch cloud rules snapshot for unified sync status & awareness. */
    internal suspend fun getRules(): CloudDetailRules =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "rules"),
            requireFixedPeer = true,
        )

    /** `POST /v2/handoff` — publish a conversation handoff to other paired devices (contract §2.3, max 128 KiB, TTL 900s). */
    suspend fun createHandoff(request: ConversationHandoffCreateRequest): ConversationHandoffItem =
        createHandoff(request, null)

    internal suspend fun createHandoff(request: ConversationHandoffCreateRequest, report: CollabEnvelope?): ConversationHandoffItem {
        val summary = request.summary.trim().take(CrossDeviceUnifiedContract.MAX_HANDOFF_SUMMARY_CHARS)
        require(summary.isNotEmpty()) { "Handoff summary must not be blank" }
        val normalizedPlatform = request.targetPlatform?.let { raw ->
            RelayContract.normalizePlatformOrNull(raw)
                ?: throw IllegalArgumentException("Unsupported targetPlatform: $raw")
        }
        val normalizedMessages = request.messages
            ?.takeLast(CrossDeviceUnifiedContract.MAX_HANDOFF_MESSAGES)
            ?.mapNotNull { item ->
                val text = item.text.trim().take(CrossDeviceUnifiedContract.MAX_HANDOFF_MESSAGE_CHARS)
                if (text.isEmpty() && item.attachments.isEmpty()) null else item.copy(
                    role = item.role.trim().lowercase().let { if (it == "assistant") "assistant" else "user" },
                    text = text,
                )
            }
            ?.takeIf { it.isNotEmpty() }
        val normalizedLegacySnippets = request.recentMessages
            ?.takeLast(CrossDeviceContinuityContract.MAX_HANDOFF_RECENT_MESSAGES)
            ?.mapNotNull { snippet ->
                val text = snippet.text.trim().take(CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPET_CHARS)
                if (text.isEmpty()) null else snippet.copy(
                    role = snippet.role.trim().lowercase().let { if (it == "assistant") "assistant" else "user" },
                    text = text,
                )
            }
            ?.takeIf { it.isNotEmpty() }
            ?: normalizedMessages?.takeUnless { request.autoReturn || request.roundtripId != null }
                ?.takeLast(CrossDeviceContinuityContract.MAX_HANDOFF_RECENT_MESSAGES)
                ?.map { HandoffMessageSnippet(role = it.role, text = it.text.take(CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPET_CHARS)) }
        val normalizedSourceConvId = (request.sourceConversationId ?: request.conversationId)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedTargetConvId = request.targetConversationId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedKind = request.kind?.let(CrossDeviceWave2Contract::normalizeHandoffKind)
        val normalizedRoundtripId = request.roundtripId
            ?.trim()
            ?.filterNot { it.isISOControl() }
            ?.take(128)
            ?.takeIf { it.isNotEmpty() }
        val normalizedAutoReturn = if (normalizedKind == CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT) {
            false
        } else {
            request.autoReturn
        }
        var sanitized = request.copy(
            kind = normalizedKind,
            roundtripId = normalizedRoundtripId,
            autoReturn = normalizedAutoReturn,
            conversationId = request.conversationId ?: normalizedSourceConvId,
            sourceConversationId = normalizedSourceConvId,
            targetConversationId = normalizedTargetConvId,
            sourceDeviceName = request.sourceDeviceName?.trim()?.take(80)?.takeIf { it.isNotEmpty() },
            host = CrossDeviceWave2Contract.normalizeHandoffHost(request.host),
            title = request.title?.trim()?.take(CrossDeviceWave2Contract.MAX_HANDOFF_TITLE_CHARS)
                ?.takeIf { it.isNotEmpty() },
            summary = summary,
            messages = normalizedMessages,
            recentMessages = normalizedLegacySnippets,
            pendingTask = request.pendingTask?.trim()?.take(if (normalizedAutoReturn) 1_000 else 800)
                ?.takeIf { it.isNotEmpty() },
            targetDeviceId = request.targetDeviceId?.trim()?.takeIf { it.isNotEmpty() },
            targetPlatform = normalizedPlatform,
            continuity = request.continuity?.sanitized(),
        )
        // Preserve the legacy transcript even when rich attachments make the request too large.
        fun encode(): String {
            val body = MacGatewayWireJson.encodeToString(ConversationHandoffCreateRequest.serializer(), sanitized)
            return report?.attach(body) ?: body
        }
        var encoded = encode()
        while (encoded.toByteArray(Charsets.UTF_8).size > CrossDeviceContinuityContract.MAX_HANDOFF_BODY_BYTES &&
            !sanitized.messages.isNullOrEmpty()
        ) {
            sanitized = sanitized.copy(messages = sanitized.messages.drop(1).takeIf { it.isNotEmpty() })
            encoded = encode()
        }
        require(encoded.toByteArray(Charsets.UTF_8).size <= CrossDeviceContinuityContract.MAX_HANDOFF_BODY_BYTES) {
            "Handoff payload is too large"
        }
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "handoff"),
            headers = if (report == null && sanitized.deliveryId == null) emptyMap()
                else if (report != null && report.deliveryMode != "raw") centerHeaders else mapOf(COLLAB_HEADER to COLLAB_FEATURE),
            requireFixedPeer = true,
            singleAttempt = true,
            rawJsonBody = encoded,
        )
    }

    /**
     * `GET /v2/devices/self/events?sinceSeq=<seq>&wait=<0..25>` — unified device-level long-poll event channel.
     */
    suspend fun pollDeviceEvents(
        sinceSeq: Long = 0L,
        waitSeconds: Int = CrossDeviceContinuityContract.DEFAULT_EVENTS_WAIT_SECONDS,
    ): DeviceEventsResponse {
        val clampedSeq = sinceSeq.coerceAtLeast(0L)
        val clampedWait = waitSeconds.coerceIn(0, CrossDeviceContinuityContract.MAX_EVENTS_WAIT_SECONDS)
        val body = send(
            method = "GET",
            segments = listOf("v2", "devices", "self", "events"),
            queryParameters = mapOf(
                "sinceSeq" to clampedSeq.toString(),
                "wait" to clampedWait.toString(),
            ),
            requireFixedPeer = true,
            longPoll = clampedWait > 0,
        )
        return decode(body)
    }

    /**
     * `PUT /v2/devices/self/checkpoint` — silently publish the active session's passive continuity snapshot (TTL 30m).
     */
    suspend fun putSessionCheckpoint(checkpoint: DeviceSessionCheckpoint): DeviceSessionCheckpoint {
        return sendAndDecode(
            method = "PUT",
            segments = listOf("v2", "devices", "self", "checkpoint"),
            rawJsonBody = MacGatewayWireJson.encodeToString(
                DeviceSessionCheckpointPutRequest.serializer(), DeviceSessionCheckpointPutRequest.from(checkpoint),
            ),
            requireFixedPeer = true,
            singleAttempt = true,
        )
    }

    /**
     * `GET /v2/devices/checkpoints` — fetch active session checkpoints from paired devices.
     */
    suspend fun getSessionCheckpoints(): DeviceSessionCheckpointsResponse =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "devices", "checkpoints"),
            requireFixedPeer = true,
        )

    /** `POST /v2/devices/{targetDeviceId}/calls` — client-initiated remote device tool call (contract §2.1). */
    suspend fun createDeviceCall(
        targetDeviceId: String,
        request: DeviceCallCreateRequest,
    ): DeviceCallStatusResponse = createDeviceCall(targetDeviceId, request, null)

    internal suspend fun createDeviceCall(
        targetDeviceId: String, request: DeviceCallCreateRequest, report: CollabEnvelope?,
    ): DeviceCallStatusResponse {
        val validTarget = RelayContract.validateResourceId(targetDeviceId)
        val validTool = request.tool.trim()
        require(validTool.isNotEmpty()) { "Device call tool must not be blank" }
        val clampedWait = request.waitSeconds.coerceIn(0, CrossDeviceUnifiedContract.MAX_DEVICE_CALL_WAIT_SECONDS)
        val sanitized = request.copy(
            tool = validTool,
            waitSeconds = clampedWait,
            conversationId = request.conversationId?.trim()?.takeIf { it.isNotEmpty() },
        )
        val body = send(
            method = "POST",
            segments = listOf("v2", "devices", validTarget, "calls"),
            rawJsonBody = MacGatewayWireJson.encodeToString(DeviceCallCreateRequest.serializer(), sanitized)
                .let { report?.attach(it) ?: it },
            headers = when {
                report == null -> emptyMap()
                report.deliveryMode != "raw" -> centerHeaders
                else -> mapOf(COLLAB_HEADER to COLLAB_FEATURE)
            },
            requireFixedPeer = true,
            singleAttempt = true,
            longPoll = clampedWait > 0,
        )
        return decodeDeviceCall(body)
    }

    /** `POST /v2/devices/{targetDeviceId}/calls` — single-attempt idempotent Peer Direct redelivery (Contract §1.3). */
    suspend fun redeliverDeviceCall(
        targetDeviceId: String,
        request: DeviceCallRedeliveryRequest,
    ): DeviceCallStatusResponse {
        val validTarget = RelayContract.validateResourceId(targetDeviceId)
        require(PeerDirectWire.isValidUuidV4(request.invocationId)) { "Invalid invocationId" }
        val validTool = request.peerRequest.tool.trim()
        require(validTool.isNotEmpty()) { "Device call tool must not be blank" }
        val clampedWait = request.peerRequest.waitSeconds.coerceIn(0, CrossDeviceUnifiedContract.MAX_DEVICE_CALL_WAIT_SECONDS)
        val sanitized = request.copy(
            peerRequest = request.peerRequest.copy(
                tool = validTool,
                waitSeconds = clampedWait,
                conversationId = request.peerRequest.conversationId?.trim()?.takeIf { it.isNotEmpty() },
            ),
        )
        val body = send(
            method = "POST",
            segments = listOf("v2", "devices", validTarget, "calls"),
            rawJsonBody = MacGatewayWireJson.encodeToString(DeviceCallRedeliveryRequest.serializer(), sanitized),
            requireFixedPeer = true,
            singleAttempt = true,
            longPoll = clampedWait > 0,
        )
        return decodeDeviceCall(body)
    }

    /** `GET /v2/devices/calls/{callId}` — poll status of a client-initiated device call (contract §2.1). */
    suspend fun getDeviceCall(callId: String): DeviceCallStatusResponse {
        val validCallId = RelayContract.validateResourceId(callId)
        return decodeDeviceCall(send(
            method = "GET",
            segments = listOf("v2", "devices", "calls", validCallId), headers = readFeatures,
            requireFixedPeer = true,
        ))
    }

    internal suspend fun cancelDeviceCall(callId: String): DeviceCallStatusResponse = decodeDeviceCall(send(
        method = "POST",
        segments = listOf("v2", "devices", "calls", RelayContract.validateResourceId(callId), "cancel"),
        requireFixedPeer = true, singleAttempt = true,
    ))

    private fun decodeDeviceCall(body: String): DeviceCallStatusResponse {
        val raw = decode<JsonObject>(body)
        val response = runCatching { MacGatewayJson.decodeFromJsonElement(DeviceCallStatusResponse.serializer(), raw) }
            .getOrElse { throw MacGatewayException.InvalidResponse() }
        // Older daemons only send status. Optional progress must never invalidate a result.
        val progress = if ("phase" in raw) runCatching {
            MacGatewayJson.decodeFromJsonElement(CrossDeviceTaskSnapshot.serializer(), raw)
        }.getOrNull() else null
        return response.copy(
            progress = progress,
            rejectedBeforeQueue = raw["callId"] == JsonPrimitive("") &&
                raw["status"] == JsonPrimitive(CrossDeviceUnifiedContract.CALL_STATUS_FAILED),
        )
    }

    internal suspend fun activeCrossDeviceTasks(): ActiveCrossDeviceTasks = sendAndDecode(
        method = "GET", segments = listOf("v2", "cross-device", "tasks", "active"), headers = readFeatures, requireFixedPeer = true,
    )

    internal suspend fun handoffStatus(roundtripId: String): CrossDeviceTaskSnapshot = sendAndDecode(
        method = "GET",
        segments = listOf("v2", "handoffs", RelayContract.validateResourceId(roundtripId), "status"), headers = readFeatures,
        requireFixedPeer = true,
    )

    /** `POST /v2/devices/screen-peek` — request a screen snapshot from any online device declaring `screen.snapshot` (contract §2.2). */
    suspend fun screenPeek(request: DeviceScreenPeekRequest): DeviceScreenPeekResponse {
        val sanitized = request.copy(
            deviceId = request.deviceId?.trim()?.takeIf { it.isNotEmpty() },
            maxEdgePx = request.maxEdgePx?.coerceIn(256, 2048),
        )
        val body = send(
            method = "POST",
            segments = listOf("v2", "devices", "screen-peek"),
            rawJsonBody = MacGatewayWireJson.encodeToString(DeviceScreenPeekRequest.serializer(), sanitized),
            requireFixedPeer = true,
            singleAttempt = true,
            longPoll = true,
        )
        return decode(body)
    }

    /** `POST /v2/devices/{targetDeviceId}/lan-ticket` — request a 60s LAN data-plane ticket (Phase 2 §3.3). */
    suspend fun requestLanTicket(
        targetDeviceId: String,
        request: LanTicketRequest,
    ): LanTicketResponse {
        val validTarget = RelayContract.validateResourceId(targetDeviceId)
        val validScope = request.scope.trim()
        require(validScope.isNotEmpty()) { "LAN ticket scope must not be blank" }
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "devices", validTarget, "lan-ticket"),
            rawJsonBodyProvider = {
                MacGatewayWireJson.encodeToString(LanTicketRequest.serializer(), request.copy(scope = validScope))
            },
            requireFixedPeer = true,
            singleAttempt = true,
        )
    }

    /**
     * `GET /v2/events/stream` — opens a SPKI-pinned SSE real-time event stream (Phase 2 §2.2).
     * Throws [MacGatewayException.NotFound] on 404 (older cloud daemon) so callers degrade to 10s polling.
     */
    suspend fun openEventStream(
        after: Long? = null,
        topics: List<String>? = null,
        deviceState: String = CrossDeviceWave2Contract.FOREGROUND_ACTIVE,
        onConnected: suspend () -> Unit = {},
        onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val ordered = preferredAddress?.let { preferred -> listOf(preferred) + addrs.filter { it != preferred } } ?: addrs
        var sawPinMismatch = false
        for (address in ordered) {
            currentCoroutineContext().ensureActive()
            val url = HttpUrl.Builder()
                .scheme(scheme)
                .host(address)
                .port(port)
                .addPathSegments("v2/events/stream")
                .apply {
                    after?.takeIf { it >= 0L }?.let { addQueryParameter("after", it.toString()) }
                    topics?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
                        ?.let { addQueryParameter("topics", it.joinToString(",")) }
                    addQueryParameter("deviceState", CrossDeviceWave2Contract.normalizeForegroundState(deviceState))
                }
                .build()
            val request = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "text/event-stream")
                .apply { readFeatures.forEach { (key, value) -> header(key, value) } }
                .header("Cache-Control", "no-cache")
                .apply {
                    token?.let { header("Authorization", "Bearer $it") }
                    after?.takeIf { it >= 0L }?.let { header("Last-Event-ID", it.toString()) }
                }
                .build()
            val call = eventStreamHttp.newCall(request)
            val streamed = coroutineScope {
                // The blocking read cannot finish its parent job on its own after cancellation.
                val cancelCall = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
                try {
                    val response = try {
                        call.awaitEventStreamResponse()
                    } catch (error: IOException) {
                        if (generateSequence<Throwable>(error) { it.cause }.any { it is PinMismatchException }) {
                            sawPinMismatch = true
                        }
                        return@coroutineScope false
                    }
                    preferredAddress = address
                    response.use { resp ->
                        val code = resp.code
                        if (code !in 200..299) {
                            val text = resp.body.string()
                            val errorJson = runCatching { MacGatewayJson.parseToJsonElement(text).jsonObject }.getOrNull()
                            val errorMessage = (errorJson?.get("error") as? JsonPrimitive)?.content
                            when (code) {
                                401 -> throw MacGatewayException.Unauthorized()
                                403 -> throw MacGatewayException.Forbidden(errorMessage ?: humanReadableHttpFallback(code))
                                404 -> throw MacGatewayException.NotFound(errorMessage ?: humanReadableHttpFallback(code))
                                else -> throw MacGatewayException.Server(errorMessage ?: humanReadableHttpFallback(code), statusCode = code)
                            }
                        }
                        if (resp.body.contentType()?.let { it.type == "text" && it.subtype == "event-stream" } != true) {
                            throw MacGatewayException.NotFound("event_stream_unavailable")
                        }
                        onConnected()
                        SseFrameParser.readStream(resp.body.charStream().buffered(), onEvent = { envelope ->
                            currentCoroutineContext().ensureActive()
                            onEvent(envelope)
                        })
                    }
                    true
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw error
                } finally {
                    cancelCall.cancel()
                }
            }
            if (!streamed) continue
            return@withContext
        }
        throw if (sawPinMismatch) MacGatewayException.CertificateMismatch() else MacGatewayException.Unreachable()
    }

    private suspend fun Call.awaitEventStreamResponse(): Response = suspendCancellableCoroutine { continuation ->
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, undelivered, _ -> undelivered.close() }
            }
        })
    }

    /** `GET /v2/health/summary` — fetch cross-device synced daily health summaries (Track H-2). */
    suspend fun getHealthSummary(
        days: Int? = null,
        startDate: String? = null,
        endDate: String? = null,
        deviceId: String? = null,
        includeWorkouts: Boolean = true,
    ): JsonObject {
        val raw = send(
            method = "GET",
            segments = listOf("v2", "health", "summary"),
            queryParameters = buildMap {
                days?.let { put("days", it.toString()) }
                startDate?.trim()?.takeIf { it.isNotEmpty() }?.let { put("startDate", it) }
                endDate?.trim()?.takeIf { it.isNotEmpty() }?.let { put("endDate", it) }
                deviceId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("deviceId", it) }
                put("includeWorkouts", includeWorkouts.toString())
            },
            requireFixedPeer = true,
        )
        return runCatching { MacGatewayJson.parseToJsonElement(raw).jsonObject }
            .getOrElse { throw MacGatewayException.InvalidResponse() }
    }

    /** `GET /v2/health/detail` — fetch cross-device synced domain-specific health details (Track H-2). */
    suspend fun getHealthDetail(
        domain: String,
        date: String? = null,
        startDate: String? = null,
        endDate: String? = null,
        workoutId: String? = null,
        deviceId: String? = null,
    ): JsonObject {
        val normalizedDomain = domain.trim()
        require(normalizedDomain.isNotEmpty()) { "domain must not be blank" }
        val raw = send(
            method = "GET",
            segments = listOf("v2", "health", "detail"),
            queryParameters = buildMap {
                put("domain", normalizedDomain)
                date?.trim()?.takeIf { it.isNotEmpty() }?.let { put("date", it) }
                startDate?.trim()?.takeIf { it.isNotEmpty() }?.let { put("startDate", it) }
                endDate?.trim()?.takeIf { it.isNotEmpty() }?.let { put("endDate", it) }
                workoutId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("workoutId", it) }
                deviceId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("deviceId", it) }
            },
            requireFixedPeer = true,
        )
        return runCatching { MacGatewayJson.parseToJsonElement(raw).jsonObject }
            .getOrElse { throw MacGatewayException.InvalidResponse() }
    }

    /** `GET /v2/cross-device/inbox?since=<epochMs>` — single-call cross-device inbox poll (contract §2.4). */
    suspend fun getCrossDeviceInbox(sinceMs: Long? = null): CrossDeviceInboxResponse =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "cross-device", "inbox"), headers = readFeatures,
            queryParameters = buildMap {
                sinceMs?.takeIf { it > 0L }?.let { put("since", it.toString()) }
            },
            requireFixedPeer = true,
        )

    /** `GET /v2/handoff/latest?since=<ms>` — poll incoming non-expired conversation handoffs. */
    suspend fun listLatestHandoffs(sinceMs: Long? = null): ConversationHandoffListResponse =
        sendAndDecode(
            method = "GET",
            segments = listOf("v2", "handoff", "latest"), headers = readFeatures,
            queryParameters = buildMap {
                sinceMs?.takeIf { it > 0L }?.let { put("since", it.toString()) }
            },
            requireFixedPeer = true,
        )

    /** `DELETE /v2/handoff/{id}` — consume or dismiss a conversation handoff item. */
    suspend fun deleteHandoff(id: String): ConversationHandoffDeleteResponse {
        val validId = RelayContract.validateResourceId(id)
        return sendAndDecode(
            method = "DELETE",
            segments = listOf("v2", "handoff", validId),
            requireFixedPeer = true,
        )
    }

    internal suspend fun requestCloudDetail(
        method: String,
        segments: List<String>,
        body: Map<String, Any>?,
    ): String {
        if (endpointRole != GatewayEndpointRole.CLOUD || token.isNullOrBlank()) {
            throw MacGatewayException.Forbidden("cloud_detail_requires_cloud_pairing")
        }
        val route = segments.take(2)
        val id = segments.getOrNull(2)
        val resourceId = id != null && id.isNotBlank() && id !in setOf(".", "..") && '/' !in id && '\\' !in id
        val allowed = when (method) {
            "GET" -> body == null && (
                segments == listOf("v2", "configuration") ||
                    segments == listOf("v2", "configuration", "import-key") ||
                    segments == listOf("v2", "rules") ||
                    segments == listOf("v2", "agents", "main", "activity") ||
                    segments == listOf("v1", "amber", "board") ||
                    (route == listOf("v2", "work-items") && resourceId && segments.size == 3)
                )
            "POST" -> when {
                segments == listOf("v2", "configuration") -> body?.keys == setOf("jwe")
                segments == listOf("v2", "work-items") -> body?.keys == setOf("requestId", "text", "title")
                !resourceId || body != null || segments.size != 4 -> false
                route == listOf("v2", "work-items") -> segments[3] == "cancel"
                route == listOf("v2", "rules") -> CloudRuleAction.entries.any { it.path == segments[3] }
                else -> false
            }
            else -> false
        }
        if (!allowed) throw MacGatewayException.Forbidden("cloud_detail_request_not_allowed")
        return send(method, segments, body, singleAttempt = method == "POST", requireFixedPeer = true)
    }

    private inline fun <reified T> decode(text: String): T =
        runCatching { MacGatewayJson.decodeFromString<T>(text) }.getOrElse { throw MacGatewayException.InvalidResponse() }

    private data class HttpResponsePayload(
        val code: Int,
        val body: String,
        val headers: okhttp3.Headers,
    )

    private suspend inline fun <reified T> sendAndDecode(
        method: String,
        segments: List<String>,
        body: Map<String, Any>? = null,
        rawJsonBody: String? = null,
        noinline rawJsonBodyProvider: (() -> String)? = null,
        queryParameters: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        singleAttempt: Boolean = false,
        requireFixedPeer: Boolean = false,
        recordDialogueFeatures: Boolean = false,
        responseByteLimit: Int? = null,
    ): T = sendWithHeaders(
        method = method,
        segments = segments,
        body = body,
        rawJsonBody = rawJsonBody,
        rawJsonBodyProvider = rawJsonBodyProvider,
        queryParameters = queryParameters,
        headers = headers,
        singleAttempt = singleAttempt,
        requireFixedPeer = requireFixedPeer,
        responseByteLimit = responseByteLimit,
    ) { response ->
        if (recordDialogueFeatures) {
            recordNegotiatedDialogueFeatures(response.headers)
        }
        decode<T>(response.body)
    }

    private suspend fun send(
        method: String,
        segments: List<String>,
        body: Map<String, Any>? = null,
        rawJsonBody: String? = null,
        queryParameters: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        singleAttempt: Boolean = false,
        requireFixedPeer: Boolean = false,
        longPoll: Boolean = false,
    ): String = sendWithHeaders(
        method = method,
        segments = segments,
        body = body,
        rawJsonBody = rawJsonBody,
        queryParameters = queryParameters,
        headers = headers,
        singleAttempt = singleAttempt,
        requireFixedPeer = requireFixedPeer,
        longPoll = longPoll,
    ) { it.body }

    private suspend fun <T> sendWithHeaders(
        method: String,
        segments: List<String>,
        body: Map<String, Any>? = null,
        rawJsonBody: String? = null,
        rawJsonBodyProvider: (() -> String)? = null,
        queryParameters: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        singleAttempt: Boolean = false,
        requireFixedPeer: Boolean = false,
        longPoll: Boolean = false,
        responseByteLimit: Int? = null,
        onSuccess: (HttpResponsePayload) -> T,
    ): T =
        withContext(Dispatchers.IO) {
            val resolvedRawJsonBody = rawJsonBody ?: rawJsonBodyProvider?.invoke()
            val requestBody = resolvedRawJsonBody?.toRequestBody("application/json".toMediaType())
                ?: body?.let { map ->
                    JsonObject(map.mapValues { (_, value) ->
                        when (value) {
                            is JsonElement -> value
                            is Boolean -> JsonPrimitive(value)
                            is Number -> JsonPrimitive(value)
                            else -> JsonPrimitive(value.toString())
                        }
                    }).toString().toRequestBody("application/json".toMediaType())
                }
            val ordered = preferredAddress?.let { preferred -> listOf(preferred) + addrs.filter { it != preferred } } ?: addrs
            var sawPinMismatch = false
            // A lost response may follow a successful mutation. Do not replay it at another address.
            val transport = when {
                singleAttempt && longPoll -> singleAttemptLongPollHttp
                singleAttempt -> singleAttemptHttp
                longPoll -> longPollHttp
                requireFixedPeer -> fixedPeerHttp
                else -> http
            }
            for (address in if (singleAttempt) ordered.take(1) else ordered) {
                currentCoroutineContext().ensureActive()
                val url = HttpUrl.Builder().scheme(scheme).host(address).port(port)
                    .apply {
                        segments.forEach { addPathSegment(it) }
                        queryParameters.forEach { (key, value) -> addQueryParameter(key, value) }
                    }
                    .build()
                val request = Request.Builder().url(url)
                    .method(
                        method,
                        requestBody ?: if (method == "POST" || method == "PUT" || method == "PATCH") {
                            ByteArray(0).toRequestBody()
                        } else {
                            null
                        },
                    )
                    .apply {
                        token?.let { header("Authorization", "Bearer $it") }
                        headers.forEach { (key, value) -> header(key, value) }
                    }
                    .build()
                val response = try {
                    transport.newCall(request).awaitPayload(responseByteLimit)
                } catch (error: IOException) {
                    if (generateSequence<Throwable>(error) { it.cause }.any { it is PinMismatchException }) sawPinMismatch = true
                    continue
                }
                val (code, text, _) = response
                preferredAddress = address
                // A rejected snapshot can echo the entire notification batch. Never propagate its body.
                if (code !in 200..299 && method == "PUT" && segments == listOf("v2", "device-context", "snapshot")) {
                    val retry = response.headers["Retry-After"]?.trim()?.toLongOrNull()
                        ?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.times(1000)
                        ?: response.headers.getDate("Retry-After")?.let { (it.time - System.currentTimeMillis()).coerceAtLeast(0) }
                    throw when (code) {
                        401 -> MacGatewayException.Unauthorized()
                        403 -> MacGatewayException.Forbidden("snapshot_forbidden")
                        404 -> MacGatewayException.NotFound("snapshot_not_found")
                        else -> MacGatewayException.Server("snapshot_http_$code", code, retry)
                    }
                }
                val errorJson = if (code !in 200..299) {
                    runCatching { MacGatewayJson.parseToJsonElement(text).jsonObject }.getOrNull()
                } else null
                val errorMessage = (errorJson?.get("error") as? JsonPrimitive)?.content
                when {
                    code in 200..299 -> return@withContext onSuccess(response)
                    code == 401 -> throw MacGatewayException.Unauthorized()
                    code == 403 -> throw MacGatewayException.Forbidden(
                        code = (errorJson?.get("code") as? JsonPrimitive)?.contentOrNull
                            ?.takeIf { segments.lastOrNull() == "resolve" || segments.lastOrNull() == "decision" }
                            ?: errorMessage ?: humanReadableHttpFallback(code),
                        requiresLocalApproval = errorJson?.get("requiresLocalApproval")?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                            ?: (errorMessage == "local_approval_required"),
                        riskLevel = errorJson?.get("riskLevel")?.jsonPrimitive?.content,
                        targetDevice = errorJson?.get("targetDevice")?.jsonPrimitive?.content,
                        targetSummary = errorJson?.get("targetSummary")?.jsonPrimitive?.content,
                        diffPreview = errorJson?.get("diffPreview")?.jsonPrimitive?.content,
                    )
                    code == 404 -> throw MacGatewayException.NotFound(errorMessage ?: humanReadableHttpFallback(code))
                    code == 409 -> throw MacGatewayException.Conflict(errorMessage ?: humanReadableHttpFallback(code), rawBody = text)
                    else -> throw MacGatewayException.Server(errorMessage ?: humanReadableHttpFallback(code), statusCode = code)
                }
            }
            throw when {
                sawPinMismatch -> MacGatewayException.CertificateMismatch()
                singleAttempt -> MacGatewayException.MutationUnconfirmed()
                else -> MacGatewayException.Unreachable()
            }
        }
    private suspend fun Call.awaitPayload(byteLimit: Int?): HttpResponsePayload =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val payload = try {
                        response.use {
                            val body = it.body
                            if (byteLimit != null && body.source().request(byteLimit.toLong() + 1)) {
                                throw MacGatewayException.InvalidResponse()
                            }
                            HttpResponsePayload(it.code, body.string(), it.headers)
                        }
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                        return
                    }
                    continuation.resume(payload)
                }
            })
        }

    companion object {
        internal fun humanReadableHttpFallback(code: Int): String = when (code) {
            403 -> "没有权限执行此操作"
            404 -> "请求的目标不存在或已过期"
            408 -> "请求超时，请稍后重试"
            409 -> "状态已被其他设备更新，请刷新后重试"
            429 -> "请求过于频繁，请稍后再试"
            in 500..599 -> "服务暂时不可用，请稍后重试"
            else -> "请求未能完成，请稍后重试"
        }
    }
}
