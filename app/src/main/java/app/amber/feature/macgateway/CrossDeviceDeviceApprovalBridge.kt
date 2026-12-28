package app.amber.feature.macgateway

import android.util.Log
import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.describeToolActivityNaturally
import app.amber.core.utils.redactCredentialArguments
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.runtime.AgentLiveStatusNotifier
import app.amber.feature.runtime.argsDigest
import app.amber.feature.runtime.pendingRecipeApprovalStep
import app.amber.feature.ui.components.message.formatApprovalCardSummary
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Narrow transport seam for Android -> Cloud pending approval reporting and local decision sync
 * (`POST /v2/devices/self/approvals` and `POST /v2/approvals/{id}/resolve`), mirroring macOS
 * `DesktopCloudMacBridge` so unit tests can exercise the full remote-approval loop without OkHttp.
 */
interface CrossDeviceLocalApprovalTransport {
    fun localCloudDeviceId(): String?
    suspend fun reportLocalDeviceApproval(request: DeviceApprovalReportRequest, ownerId: String): DeviceApprovalReportResponse?
    suspend fun syncLocalDeviceApprovalResolved(id: String, receipt: ApprovalResolveRequest): Boolean
    fun setPendingLocalApprovalsActive(active: Boolean)
}

class MacGatewayLocalApprovalTransport(
    private val repository: MacGatewayRepository,
) : CrossDeviceLocalApprovalTransport {
    override fun localCloudDeviceId(): String? = repository.localApprovalOwnerId()

    override suspend fun reportLocalDeviceApproval(request: DeviceApprovalReportRequest, ownerId: String) =
        repository.reportLocalDeviceApproval(request, ownerId)

    override suspend fun syncLocalDeviceApprovalResolved(id: String, receipt: ApprovalResolveRequest) =
        repository.syncLocalDeviceApprovalResolved(id, receipt)

    override fun setPendingLocalApprovalsActive(active: Boolean) {
        repository.setPendingLocalApprovalsActive(active)
    }
}

/**
 * Bridges Android-local pending tool approvals / `ask_user` prompts with Cloud `/v2/approvals`:
 * - When an Android run pauses at `WAITING_USER`, reports each pending tool approval to
 *   `POST /v2/devices/self/approvals` so paired devices (e.g. iPhone) immediately see it and can act.
 * - Keeps Cloud SSE/DeviceEvents open in background while awaiting a remote decision.
 * - Mirrors local Android decisions / cancellations to `POST /v2/approvals/{id}/resolve` so
 *   iPhone immediately clears its pending approval card.
 * - Applies verified remote `approval.resolved` events from paired devices back into
 *   [ChatRunCoordinator] to resume or abort the paused Android run and return results.
 */
class CrossDeviceDeviceApprovalBridge(
    private val appScope: CoroutineScope,
    private val transport: CrossDeviceLocalApprovalTransport,
    private val localDeviceNameProvider: () -> String = { "Android" },
    private val onApplyRemoteDecision: (
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String,
        answer: String?,
        matchesPending: (UIMessagePart.Tool) -> Boolean,
        onResult: (Boolean) -> Unit,
    ) -> Unit,
) {
    private class TrackedApproval(
        val conversationId: Uuid,
        val toolCallId: String,
        val digest: String,
        val owner: String,
        val request: DeviceApprovalReportRequest,
    ) {
        val id get() = request.id
        val isAskUser get() = request.kind == CrossDeviceWave2Contract.APPROVAL_KIND_ASK_USER
        var upload: Job? = null
        var reported = false
        var applying = false
    }

    private val lock = Any()
    private val trackedById = LinkedHashMap<String, TrackedApproval>()
    private val unsynced = mutableMapOf<String, ApprovalResolveRequest>()

    internal fun trackedApprovalIds(): Set<String> = synchronized(lock) { trackedById.keys.toSet() }

    fun reportPendingApprovals(
        conversationId: Uuid,
        runId: String?,
        pendingTools: List<UIMessagePart.Tool>,
        roundtrip: PendingRoundtripReply? = null,
    ) {
        val owner = transport.localCloudDeviceId() ?: return
        if (roundtrip != null && (roundtrip.conversationId != conversationId.toString() ||
                !roundtrip.endpointRole.equals("cloud", ignoreCase = true) ||
                (roundtrip.pairingDeviceId.isNotBlank() && roundtrip.pairingDeviceId != owner))
        ) return
        val keyPrefix = roundtrip?.roundtripId?.takeIf { it.isNotBlank() }
            ?: runId?.takeIf { it.isNotBlank() } ?: conversationId.toString()
        val deviceName = localDeviceNameProvider().trim().ifEmpty { "Android" }
        for (tool in pendingTools.filter { it.isPending }) {
            val request = buildReportRequest(keyPrefix, conversationId, runId, tool, roundtrip, deviceName)
            synchronized(lock) {
                if (request.id in trackedById) return@synchronized
                val entry = TrackedApproval(conversationId, tool.toolCallId, argsDigest(tool.input), owner, request)
                trackedById[request.id] = entry
                uploadLocked(entry)
                if (trackedById.size == 1) transport.setPendingLocalApprovalsActive(true)
            }
        }
    }

    private fun uploadLocked(entry: TrackedApproval) {
        if (entry.reported || entry.upload?.isActive == true) return
        entry.upload = appScope.launch(Dispatchers.IO) {
            val response = try {
                transport.reportLocalDeviceApproval(entry.request, entry.owner)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Cloud approval report failed (${error.javaClass.simpleName})")
                null
            }
            synchronized(lock) {
                entry.reported = response?.id == entry.id
                entry.upload = null
                if (transport.localCloudDeviceId() != entry.owner) removeLocked(entry)
            }
        }
    }

    /** A successful report is durable. Reposting it would send another push to every peer. */
    fun republishPendingApprovals() = synchronized(lock) {
        trackedById.values.forEach(::uploadLocked)
        val retry = unsynced.toMap()
        unsynced.clear()
        retry.forEach { (id, receipt) -> syncReceipt(id, receipt) }
    }

    fun pairingChanged(owner: String?) = synchronized(lock) {
        unsynced.values.removeAll { it.actorDeviceId != owner }
        if (trackedById.values.removeAll { it.owner != owner }) {
            transport.setPendingLocalApprovalsActive(trackedById.isNotEmpty())
        }
    }

    private fun removeLocked(entry: TrackedApproval) {
        if (trackedById.remove(entry.id, entry) && trackedById.isEmpty()) {
            transport.setPendingLocalApprovalsActive(false)
        }
    }

    fun notifyLocalDecision(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        answer: String? = null,
        reason: String = "",
    ) = synchronized(lock) {
        val entry = trackedById.values.firstOrNull {
            it.conversationId == conversationId && it.toolCallId == toolCallId
        } ?: return@synchronized
        removeLocked(entry)
        val decision = when {
            !approved -> CrossDeviceWave2Contract.DECISION_DENY
            entry.isAskUser -> CrossDeviceWave2Contract.DECISION_ANSWER
            else -> CrossDeviceWave2Contract.DECISION_APPROVE
        }
        val receipt = ApprovalResolveRequest(
            decision = decision,
            actorDeviceId = entry.owner,
            answer = answer?.trim()?.takeIf { approved && entry.isAskUser && it.isNotEmpty() },
            reason = reason.trim().takeIf { !approved && it.isNotEmpty() },
        )
        syncReceipt(entry.id, receipt, entry.upload)
    }

    private fun syncReceipt(id: String, receipt: ApprovalResolveRequest, upload: Job? = null) {
        appScope.launch(Dispatchers.IO) {
            upload?.join()
            if (transport.localCloudDeviceId() != receipt.actorDeviceId) return@launch
            val synced = try {
                transport.syncLocalDeviceApprovalResolved(id, receipt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Cloud approval sync failed (${error.javaClass.simpleName})")
                false
            }
            if (!synced) synchronized(lock) {
                if (transport.localCloudDeviceId() == receipt.actorDeviceId) unsynced[id] = receipt
            }
        }
    }

    fun notifyConversationCancelled(conversationId: Uuid) = synchronized(lock) {
        for (entry in trackedById.values.filter { it.conversationId == conversationId }) {
            notifyLocalDecision(conversationId, entry.toolCallId, approved = false, reason = "任务已取消")
        }
    }

    /**
     * Applies a Cloud `approval.resolved` event to a paused Android tool approval.
     *
     * Security invariants (H-03 parity with macOS `DesktopCloudMacBridge` & live Cloud Track F-1):
     * - Status-only sync echoes (`statusOnly` / `localSync` / `owner_local_sync`) never trigger execution.
     * - Self-echoes (`actorDeviceId == selfDeviceId`) never trigger execution.
     * - Remote grants (including L3 approvals verified by Cloud after paired foreground biometric auth)
     *   require a non-null independent `actorDeviceId != selfDeviceId` and exact binding to the tracked
     *   `approvalId`, `ownerDeviceId`, `toolCallId`, `conversationId`, and live pending tool digest.
     */
    fun applyRemoteApprovalResolution(payload: ApprovalResolvedEventPayload): Boolean {
        if (!payload.isApprovalEvent || payload.isStatusOnlySync) return false
        val approvalId = payload.id.trim()
        if (approvalId.isEmpty()) return false

        val normalizedStatus = payload.status.trim().lowercase()
        val allow = when (normalizedStatus) {
            CrossDeviceWave2Contract.STATUS_APPROVED,
            CrossDeviceWave2Contract.STATUS_ANSWERED,
            -> true
            CrossDeviceWave2Contract.STATUS_DENIED,
            CrossDeviceWave2Contract.STATUS_REJECTED,
            CrossDeviceWave2Contract.STATUS_EXPIRED,
            -> false
            else -> return false
        }

        val actorId = payload.actorDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        val selfId = transport.localCloudDeviceId() ?: return false
        if (actorId.equals(selfId, ignoreCase = true) || (allow && actorId == null)) return false
        if (payload.ownerDeviceId != null && !payload.ownerDeviceId.equals(selfId, ignoreCase = true)) return false
        val answered = normalizedStatus == CrossDeviceWave2Contract.STATUS_ANSWERED
        val resolvedAnswer = if (answered) payload.answer?.trim()?.takeIf { it.isNotEmpty() } ?: return false else null
        val tracked = synchronized(lock) {
            val entry = trackedById[approvalId] ?: return false
            val request = entry.request
            if (entry.applying || entry.owner != selfId) return false
            if (payload.toolCallId != null && payload.toolCallId != request.toolCallId) return false
            if (payload.conversationId != null && payload.conversationId != request.conversationId) return false
            if (allow && entry.isAskUser != answered) return false
            entry.applying = true
            entry
        }

        val reason = when {
            allow -> ""
            !payload.reason.isNullOrBlank() -> payload.reason.trim()
            normalizedStatus == CrossDeviceWave2Contract.STATUS_EXPIRED -> "审批已过期"
            else -> "已在其他设备拒绝"
        }
        onApplyRemoteDecision(
            tracked.conversationId,
            tracked.toolCallId,
            allow,
            reason,
            resolvedAnswer,
            { current ->
                current.isPending && current.toolCallId == tracked.toolCallId && current.toolName == tracked.request.toolName &&
                    argsDigest(current.input) == tracked.digest &&
                    transport.localCloudDeviceId() == tracked.owner &&
                    synchronized(lock) { trackedById[approvalId] === tracked }
            },
            { applied ->
                synchronized(lock) {
                    if (applied) removeLocked(tracked) else tracked.applying = false
                }
            },
        )
        return true
    }

    companion object {
        private const val TAG = "CrossDeviceApprovalSync"
        private const val ASK_USER_TOOL_NAME = "ask_user"

        fun canonicalApprovalId(ownerKey: String, toolCallId: String): String {
            val safePrefix = ownerKey.trim().lowercase()
                .replace(Regex("[^a-z0-9._-]"), "")
                .take(48)
                .ifEmpty { "local" }
            val safeCall = toolCallId.trim()
                .replace(Regex("[^a-zA-Z0-9._-]"), "")
                .take(96)
                .ifEmpty { "call" }
            return "android_${safePrefix}_${safeCall}"
        }

        internal fun buildReportRequest(
            keyPrefix: String,
            localConversationId: Uuid,
            runId: String?,
            tool: UIMessagePart.Tool,
            roundtrip: PendingRoundtripReply?,
            localDeviceName: String,
        ): DeviceApprovalReportRequest {
            val isAskUser = tool.toolName == ASK_USER_TOOL_NAME
            val kind = if (isAskUser) {
                CrossDeviceWave2Contract.APPROVAL_KIND_ASK_USER
            } else {
                CrossDeviceWave2Contract.APPROVAL_KIND_TOOL
            }
            val redactedArgs = redactCredentialArguments(tool.toolName, tool.inputAsJson())
            val parsedAsk = if (isAskUser) parseAskUserPayload(redactedArgs as? JsonObject) else null

            val nested = tool.pendingRecipeApprovalStep()
            val trace = (nested?.get("permission_trace") ?: tool.metadata?.get("permission_trace")) as? JsonObject
            val traceSource = (trace?.get("source") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val policyObj = trace?.get("policy") as? JsonObject
            val policyRiskLevel = (policyObj?.get("risk_level") as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
            val policyRisk = (policyObj?.get("risk") as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            val policyTier = (policyObj?.get("approval_tier") as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()

            val isL3 = !isAskUser && (
                policyRiskLevel == "L3" ||
                    policyRisk == "high" ||
                    traceSource == TurnTaintPolicy.SOURCE_TAINT_OUTBOUND_GATE ||
                    traceSource == "accessibility_l3_guard" ||
                    AgentLiveStatusNotifier.requiresInAppApprovalOnly(tool)
                )
            val riskLevel = when {
                isAskUser -> "L1"
                isL3 -> "L3"
                policyRiskLevel == "L1" && policyTier == "l1" -> "L1"
                else -> "L2"
            }
            val highRisk = riskLevel == "L3"
            val requiresLocalApproval = highRisk

            val rawSummary = when {
                isAskUser -> parsedAsk?.question
                else -> formatApprovalCardSummary(tool.toolName, redactedArgs)
                    ?: describeToolActivityNaturally(tool.toolName, redactedArgs)
            }?.trim()?.takeIf { it.isNotEmpty() } ?: tool.toolName
            val detail = CrossDeviceContinuityBuilder.redactCredentials(rawSummary).take(600)

            val targetSummary = buildString {
                append(localDeviceName.trim().ifEmpty { "Android" })
                val origin = roundtrip?.sourceDeviceName?.trim()?.takeIf { it.isNotEmpty() }
                if (origin != null) {
                    append(" · 来自 ")
                    append(origin)
                }
            }.take(240)

            val cloudConversationId = roundtrip?.sourceConversationId?.trim()?.takeIf { it.isNotEmpty() }
                ?: localConversationId.toString()
            val workItemId = roundtrip?.roundtripId?.trim()?.takeIf { it.isNotEmpty() }
                ?: runId?.trim()?.takeIf { it.isNotEmpty() }

            return DeviceApprovalReportRequest(
                // Nested checkpoints reuse the outer toolCallId across different approval steps.
                id = canonicalApprovalId(keyPrefix, tool.toolCallId) +
                    if (nested != null) "_${argsDigest(tool.input).take(16)}" else "",
                kind = kind,
                conversationId = cloudConversationId,
                workItemId = workItemId,
                toolCallId = tool.toolCallId.take(128),
                toolName = tool.toolName.take(128),
                detail = detail,
                riskLevel = riskLevel,
                highRisk = highRisk,
                requiresLocalApproval = requiresLocalApproval,
                targetSummary = targetSummary,
                question = parsedAsk?.question,
                options = parsedAsk?.options,
            )
        }

        private data class ParsedAskUser(
            val question: String,
            val options: List<String>?,
        )

        private fun parseAskUserPayload(args: JsonObject?): ParsedAskUser? {
            if (args == null) return null
            val rawQuestion = (args["question"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
            val question = CrossDeviceContinuityBuilder.redactCredentials(rawQuestion).take(600)
            val options = (args["options"] as? JsonArray)
                ?.mapNotNull { el ->
                    val raw = when (el) {
                        is JsonPrimitive -> el.contentOrNull
                        is JsonObject -> (el["label"] as? JsonPrimitive)?.contentOrNull
                            ?: (el["text"] as? JsonPrimitive)?.contentOrNull
                        else -> null
                    }?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    CrossDeviceContinuityBuilder.redactCredentials(raw).take(120)
                }
                ?.distinct()
                ?.take(8)
                ?.takeIf { it.isNotEmpty() }
            return ParsedAskUser(question = question, options = options)
        }
    }
}
