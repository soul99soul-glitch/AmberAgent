package app.amber.feature.macgateway

import app.amber.feature.prompts.AgentSoulPutRequest
import app.amber.feature.prompts.AgentSoulState
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import app.amber.ai.ui.PROACTIVE_MESSAGE_REACTION_WHITELIST
import app.amber.ai.ui.MessageOriginRef
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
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
    open class Server(message: String, val statusCode: Int? = null) : MacGatewayException(message)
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
            segments = listOf("v1", "pair"),
            body = mapOf("secret" to secret, "platform" to "android", "deviceName" to deviceName),
        )

    suspend fun status(): MacGatewayStatus =
        sendAndDecode(method = "GET", segments = listOf("v1", "status"))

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
        suspend fun submit(headers: Map<String, String> = emptyMap()) {
            send(
                "POST", listOf("v1", "amber", "decision"),
                mapOf("sessionKey" to sessionKey, "toolCallId" to toolCallId, "allow" to allow),
                headers = headers,
            )
        }
        try {
            submit()
        } catch (denial: MacGatewayException.Forbidden) {
            if (!allow || denial.requiresLocalApproval || denial.riskLevel !in setOf("L1", "L2") ||
                verifyForeground == null || !verifyForeground()) throw denial
            submit(mapOf(
                "X-Amber-Trusted-Foreground" to "true",
                "X-Amber-Biometric-Verified" to "true",
                "X-Amber-Surface" to "app",
            ))
        }
    }

    suspend fun registerPushToken(pushToken: String) {
        send("POST", listOf("v1", "push-token"), mapOf("token" to pushToken, "platform" to "android"))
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
    ): CloudDialogueReceipt {
        CloudDialogueContract.requireValidRequestId(requestId)
        CloudDialogueContract.requireValidText(text)
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(conversationId)
        val payload = buildMap<String, Any> {
            put("requestId", requestId)
            put("text", text)
            normalizedConversationId?.let { put("conversationId", it) }
            replyTo?.let { ref ->
                require(ref.isValid() && !ref.isLocalLedger()) { "invalid cloud replyTo reference" }
                put("replyTo", ref.toReplyRefWireJson())
            }
        }
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "dialogue", "messages"),
            body = payload,
            headers = dialogueHeaders(normalizedConversationId),
            recordDialogueFeatures = true,
        )
    }

    /** `POST /v2/work-items/{id}/inputs` — append a followup input to a specific non-terminal task. */
    suspend fun inputs(
        workItemId: String,
        requestId: String,
        text: String,
        conversationId: String? = null,
        replyTo: MessageOriginRef? = null,
    ): CloudDialogueReceipt {
        require(workItemId.isNotBlank()) { "workItemId must not be blank" }
        CloudDialogueContract.requireValidRequestId(requestId)
        CloudDialogueContract.requireValidText(text)
        val normalizedConversationId = CloudDialogueContract.normalizeConversationId(conversationId)
        val payload = buildMap<String, Any> {
            put("requestId", requestId)
            put("text", text)
            normalizedConversationId?.let { put("conversationId", it) }
            replyTo?.let { ref ->
                require(ref.isValid() && !ref.isLocalLedger()) { "invalid cloud replyTo reference" }
                put("replyTo", ref.toReplyRefWireJson())
            }
        }
        return sendAndDecode(
            method = "POST",
            segments = listOf("v2", "work-items", workItemId, "inputs"),
            body = payload,
            headers = dialogueHeaders(normalizedConversationId),
            recordDialogueFeatures = true,
        )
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
        put(CloudDialogueContract.FEATURES_HEADER, CloudDialogueContract.CLIENT_SUPPORTED_FEATURES_HEADER)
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

    /** `GET /v2/proactive/summary` — fetch monitors, webhooks, restraint, recent runs, and pending wakeups. */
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
    ): String = sendWithHeaders(
        method = method,
        segments = segments,
        body = body,
        rawJsonBody = rawJsonBody,
        queryParameters = queryParameters,
        headers = headers,
        singleAttempt = singleAttempt,
        requireFixedPeer = requireFixedPeer,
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
                singleAttempt -> singleAttemptHttp
                requireFixedPeer -> fixedPeerHttp
                else -> http
            }
            for (address in if (singleAttempt) ordered.take(1) else ordered) {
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
                val (code, text, responseHeaders) = try {
                    transport.newCall(request).execute().use { Triple(it.code, it.body.string(), it.headers) }
                } catch (error: IOException) {
                    if (generateSequence<Throwable>(error) { it.cause }.any { it is PinMismatchException }) sawPinMismatch = true
                    continue
                }
                preferredAddress = address
                val errorJson = if (code !in 200..299) {
                    runCatching { MacGatewayJson.parseToJsonElement(text).jsonObject }.getOrNull()
                } else null
                val errorMessage = errorJson?.get("error")?.jsonPrimitive?.content
                when {
                    code in 200..299 -> return@withContext onSuccess(HttpResponsePayload(text, responseHeaders))
                    code == 401 -> throw MacGatewayException.Unauthorized()
                    code == 403 -> throw MacGatewayException.Forbidden(
                        code = errorMessage ?: "HTTP 403",
                        requiresLocalApproval = errorJson?.get("requiresLocalApproval")?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                            ?: (errorMessage == "local_approval_required"),
                        riskLevel = errorJson?.get("riskLevel")?.jsonPrimitive?.content,
                        targetDevice = errorJson?.get("targetDevice")?.jsonPrimitive?.content,
                        targetSummary = errorJson?.get("targetSummary")?.jsonPrimitive?.content,
                        diffPreview = errorJson?.get("diffPreview")?.jsonPrimitive?.content,
                    )
                    code == 404 -> throw MacGatewayException.NotFound(errorMessage ?: "HTTP 404")
                    code == 409 -> throw MacGatewayException.Conflict(errorMessage ?: "HTTP 409", rawBody = text)
                    else -> throw MacGatewayException.Server(errorMessage ?: "HTTP $code", statusCode = code)
                }
            }
            throw when {
                sawPinMismatch -> MacGatewayException.CertificateMismatch()
                singleAttempt -> MacGatewayException.MutationUnconfirmed()
                else -> MacGatewayException.Unreachable()
            }
        }
}
