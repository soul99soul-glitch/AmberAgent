package app.amber.feature.macgateway

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

internal const val COLLAB_FEATURE = "collab_delivery_v1"
internal const val COLLAB_HEADER = "X-Amber-Features"

@Serializable
data class CollabOrigin(
    val deviceId: String, val conversationId: String, val anchorMessageId: String? = null,
    val runId: String? = null, val originLedgerId: String? = null,
)

@Serializable
data class CollabAliases(
    val requestId: String? = null, val workItemId: String? = null, val callId: String? = null,
    val roundtripId: String? = null, val runId: String? = null, val handoffId: String? = null,
    val originLedgerId: String? = null,
) {
    // requestId may cover several work items. Only the one-to-one composer call owns that alias.
    internal fun keys() = listOfNotNull(
        roundtripId?.let { "roundtrip_id" to it }, callId?.let { "call_id" to it },
        workItemId?.let { "work_item_id" to it }, handoffId?.let { "handoff_id" to it },
        requestId?.takeIf { callId != null }?.let { "request_id" to it },
    )
}

/** Normalized only after the authenticated transport has supplied its local binding. */
@Serializable
internal data class CollabEnvelope(
    val taskId: String, val eventId: String, val origin: CollabOrigin, val executor: String,
    val aliases: CollabAliases = CollabAliases(), val realm: String = "cloud",
    val revision: Long = 0, val resultVersion: Int = 1, val owner: String = origin.deviceId,
    val scope: String = "collaboration", val messageKind: String = "execute",
    val deliveryMode: String = "raw", val deliveryId: String? = null,
    val claimEpoch: Long = 0, val leaseUntilMs: Long? = null, val claimRequestId: String? = null,
    val state: String? = null, val resultRef: String? = null, val answerRef: String? = null,
    val committedAtMs: Long? = null, val ackedAtMs: Long? = null, val requiredVersion: Int? = null,
    val result: JsonObject? = null,
    @kotlinx.serialization.Transient val summaryText: String? = null,
    @kotlinx.serialization.Transient val branch: CenterBranch? = null,
    @kotlinx.serialization.Transient val phase: String = "completed",
) {
    val supported get() = requiredVersion == null || requiredVersion == 1
    val committed get() = state in setOf("committed", "projected", "acked")
    fun valid(localRealm: String, device: String, peer: String, conversation: String) =
        realm == localRealm && scope == "collaboration" && owner == device && origin.deviceId == device &&
            origin.conversationId == conversation && executor == peer && device != peer &&
            listOf(device, peer, taskId, eventId, conversation).all { it.isNotBlank() } &&
            resultVersion >= 1 && revision >= 0 && claimEpoch >= 0 &&
            aliases.keys().all { it.second.isNotBlank() } && deliveryMode in setOf("raw", "summary", "silent")

    fun matches(start: CollabEnvelope) = valid(start.realm, start.owner, start.executor, start.origin.conversationId) &&
        taskId == start.taskId && origin == start.origin && deliveryMode == start.deliveryMode &&
        aliases.callId == start.aliases.callId && aliases.roundtripId == start.aliases.roundtripId

    fun attach(body: String): String = JsonObject(
        MacGatewayJson.parseToJsonElement(body).jsonObject + MacGatewayWireJson.encodeToJsonElement(this).jsonObject
    ).toString()
}

internal enum class DeliveryAction { CLAIM, RENEW, PREPARE, COMMIT, PROJECT, ACK, FAIL }

@Serializable
internal data class DeliveryCommand(
    val taskId: String, val resultVersion: Int, val deliveryId: String, val claimEpoch: Long,
    val claimRequestId: String? = null, val answerRef: String? = null, val realm: String = "cloud",
)

// Serialize submission and projection of the same task only. Re-read Room after waiting.
internal class CollabTaskGate {
    private class Slot(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val slots = mutableMapOf<String, Slot>()

    suspend fun <T> run(task: String?, block: suspend () -> T): T {
        if (task == null) return block()
        val slot = synchronized(slots) { slots.getOrPut(task) { Slot() }.also { it.users++ } }
        try {
            return slot.mutex.withLock { block() }
        } finally {
            synchronized(slots) { if (--slot.users == 0) slots.remove(task) }
        }
    }
}

internal fun String?.resultPhase(): String = when (this?.trim()?.lowercase()) {
    "cancelled", "canceled" -> "cancelled"
    "failed", "failure", "error" -> "failed"
    else -> "completed"
}

internal fun MacGatewayException.rejectionCode(): String? = when (this) {
    is MacGatewayException.NotFound -> code
    is MacGatewayException.Forbidden -> code
    is MacGatewayException.Conflict -> code.takeIf {
        it in setOf("delivery_disabled", "delivery_not_negotiated", "roundtrip_conflict")
    }
    is MacGatewayException.Server -> message?.takeIf { statusCode in setOf(400, 403, 404, 413) }
    else -> null
}

internal class UnsupportedDelivery(val first: Boolean = true) : IllegalStateException("暂不支持此协作协议版本，已保留记录。")

internal val MacGatewayConnection.collabRealm: String
    get() = if (role == GatewayEndpointRole.MAC) "gateway:$gatewayId" else "cloud"

internal class CollabSession(
    val ledger: CollabLedger, private val counts: CrossDeviceReceipts,
    private val preferences: CollabPreferences? = null,
    private val summarize: suspend (String) -> String? = { null },
) {
    val preference get() = preferences?.mode ?: "raw"

    suspend fun prepare(
        client: MacGatewayClient, connection: MacGatewayConnection, id: String, conversation: String,
        peer: String, anchor: String?, aliases: CollabAliases, request: String? = null,
        preference: String = this.preference,
        requireNegotiation: Boolean = false,
    ): CollabEnvelope? {
        val negotiated = connection.collabRealm == "cloud" && client.negotiateDelivery()
        val agreed = if (negotiated) client.deliveryMode(peer, preference) else "raw"
        // Older peers can still return the unmodified legacy payload. Silence is a local promise.
        val legacySilent = preference == "silent" && agreed != "silent"
        if (requireNegotiation && (!negotiated || legacySilent)) return null
        val mode = if (legacySilent) "silent" else agreed
        val start = CollabEnvelope(id, "execute:$id", CollabOrigin(connection.deviceId, conversation, anchor),
            peer, aliases, connection.collabRealm, deliveryMode = mode)
        val locked = ledger.register(start, negotiated && !legacySilent, request)
        return locked.takeIf { it.state == "waiting" }?.copy(state = null)
    }

    suspend fun committed(
        client: MacGatewayClient, device: String, start: CollabEnvelope, version: Int,
        retry: CenterEntry? = null,
    ): CollabEnvelope {
        check(start.owner == device && start.state == "waiting")
        val record = client.delivery(start.taskId, version)
        if (!record.matches(start) || record.resultVersion != version) throw MacGatewayException.InvalidResponse()
        if (!record.supported) {
            throw UnsupportedDelivery(ledger.unsupported(record))
        }
        if (record.deliveryId.isNullOrBlank()) throw MacGatewayException.InvalidResponse()
        if (record.deliveryMode == "summary") {
            if (!record.committed && (record.messageKind != "raw_result" || start.resultVersion != version))
                throw MacGatewayException.InvalidResponse()
            return ledger.commitSummary(client, record, counts, summarize, retry)
        }
        if (record.deliveryMode == "silent" && record.committed && record.messageKind in setOf("receipt", "raw_result")) {
            return record.withOriginal(client).copy(eventId = "receipt:${record.deliveryId}", messageKind = "receipt")
        }
        if (!record.committed || record.messageKind != "raw_result") {
            throw MacGatewayException.InvalidResponse()
        }
        return record
    }

    suspend fun confirm(client: MacGatewayClient, id: String, resume: Boolean = false) {
        val row = ledger.dao.delivery(id) ?: return
        if (row.state != "projected") return
        val command = DeliveryCommand(row.task_id, row.result_version, id, row.claim_epoch)
        try {
            val remote = if (resume) client.delivery(row.task_id, row.result_version) else null
            if (remote != null && (remote.deliveryId != id || remote.owner != row.owner_device_id ||
                    remote.claimEpoch != row.claim_epoch || !remote.committed)) throw MacGatewayException.InvalidResponse()
            val projected = if (remote == null || remote.state == "committed")
                client.transition(DeliveryAction.PROJECT, command) else remote
            check(projected.state in setOf("projected", "acked") && projected.owner == row.owner_device_id)
            val ack = if (projected.state == "acked") projected else client.transition(DeliveryAction.ACK, command)
            check(ack.state == "acked" && ack.owner == row.owner_device_id)
            ledger.acknowledge(id, ack.ackedAtMs ?: System.currentTimeMillis())
        } catch (e: MacGatewayException.Conflict) {
            counts.record(CrossDeviceReceipts.Event.STALE_CLAIM_REJECTED)
            throw e
        }
    }
}
