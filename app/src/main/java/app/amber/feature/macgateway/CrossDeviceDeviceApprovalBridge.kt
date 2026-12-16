package app.amber.feature.macgateway

import android.util.Log
import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.describeToolActivityNaturally
import app.amber.core.utils.redactCredentialArguments
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.tools.isAccessibilityL3ActionTool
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
    suspend fun reportLocalDeviceApproval(request: DeviceApprovalReportRequest): DeviceApprovalReportResponse?
    suspend fun syncLocalDeviceApprovalResolved(
        id: String,
        decision: String,
        answer: String? = null,
        reason: String? = null,
    ): Boolean
    fun setPendingLocalApprovalsActive(active: Boolean)
}

class MacGatewayLocalApprovalTransport(
    private val repository: MacGatewayRepository,
) : CrossDeviceLocalApprovalTransport {
    override fun localCloudDeviceId(): String? = repository.localCloudDeviceId()

    override suspend fun reportLocalDeviceApproval(
        request: DeviceApprovalReportRequest,
    ): DeviceApprovalReportResponse? = repository.reportLocalDeviceApproval(request)

    override suspend fun syncLocalDeviceApprovalResolved(
        id: String,
        decision: String,
        answer: String?,
        reason: String?,
    ): Boolean = repository.syncLocalDeviceApprovalResolved(
        id = id,
        decision = decision,
        answer = answer,
        reason = reason,
    )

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
    ) -> Unit,
) {
    private data class TrackedApproval(
        val id: String,
        val conversationId: Uuid,
        val toolCallId: String,
        val toolName: String,
        val isAskUser: Boolean,
        val riskLevel: String,
        val highRisk: Boolean,
        val request: DeviceApprovalReportRequest,
        val uploadJob: Job,
    )

    private val lock = Any()
    private val trackedById = LinkedHashMap<String, TrackedApproval>()
    private val idByConvCall = LinkedHashMap<Pair<Uuid, String>, String>()

    internal fun trackedApprovalIds(): Set<String> = synchronized(lock) { trackedById.keys.toSet() }

    /**
     * Reports all pending tools for a paused Android turn to Cloud.
     * Idempotent per `(conversationId, toolCallId)`.
     */
    fun reportPendingApprovals(
        conversationId: Uuid,
        runId: String?,
        pendingTools: List<UIMessagePart.Tool>,
        roundtrip: PendingRoundtripReply? = null,
    ) {
        if (pendingTools.isEmpty()) return
        val pending = pendingTools.filter { it.isPending }
        if (pending.isEmpty()) return

        val keyPrefix = roundtrip?.roundtripId?.takeIf { it.isNotBlank() }
            ?: runId?.takeIf { it.isNotBlank() }
            ?: conversationId.toString()
        val deviceName = localDeviceNameProvider().trim().ifEmpty { "Android" }

        for (tool in pending) {
            val request = buildReportRequest(
                keyPrefix = keyPrefix,
                localConversationId = conversationId,
                runId = runId,
                tool = tool,
                roundtrip = roundtrip,
                localDeviceName = deviceName,
            )
            val convCallKey = conversationId to tool.toolCallId
            var newlyTracked = false
            synchronized(lock) {
                if (convCallKey in idByConvCall || request.id in trackedById) {
                    return@synchronized
                }
                val uploadJob = appScope.launch(Dispatchers.IO) {
                    runCatching {
                        transport.reportLocalDeviceApproval(request)
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        Log.w(TAG, "Failed to report local approval to Cloud (${error.javaClass.simpleName})")
                    }
                }
                trackedById[request.id] = TrackedApproval(
                    id = request.id,
                    conversationId = conversationId,
                    toolCallId = tool.toolCallId,
                    toolName = tool.toolName,
                    isAskUser = request.kind == CrossDeviceWave2Contract.APPROVAL_KIND_ASK_USER,
                    riskLevel = request.riskLevel,
                    highRisk = request.highRisk,
                    request = request,
                    uploadJob = uploadJob,
                )
                idByConvCall[convCallKey] = request.id
                newlyTracked = true
            }
            if (newlyTracked) {
                transport.setPendingLocalApprovalsActive(true)
            }
        }
    }

    /** Re-reports any still-pending local approvals after Cloud reconnects (idempotent on server). */
    fun republishPendingApprovals() {
        val pendingRequests = synchronized(lock) { trackedById.values.map { it.request } }
        if (pendingRequests.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            for (req in pendingRequests) {
                runCatching { transport.reportLocalDeviceApproval(req) }
                    .onFailure { error -> if (error is CancellationException) throw error }
            }
        }
    }

    /** Mirrors a local Android decision to Cloud so paired devices clear their pending card. */
    fun notifyLocalDecision(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        answer: String? = null,
        reason: String = "",
    ) {
        val removed = synchronized(lock) {
            val id = idByConvCall.remove(conversationId to toolCallId) ?: return@synchronized null
            val entry = trackedById.remove(id) ?: return@synchronized null
            entry to trackedById.isNotEmpty()
        } ?: return
        val (tracked, stillHasPending) = removed
        transport.setPendingLocalApprovalsActive(stillHasPending)
        val decision = when {
            !approved -> CrossDeviceWave2Contract.DECISION_DENY
            tracked.isAskUser || !answer.isNullOrBlank() -> CrossDeviceWave2Contract.DECISION_ANSWER
            else -> CrossDeviceWave2Contract.DECISION_APPROVE
        }
        val cleanReason = reason.trim().takeIf { it.isNotEmpty() }
        val cleanAnswer = answer?.trim()?.takeIf { it.isNotEmpty() }
        appScope.launch(Dispatchers.IO) {
            runCatching { tracked.uploadJob.join() }
            runCatching {
                transport.syncLocalDeviceApprovalResolved(
                    id = tracked.id,
                    decision = decision,
                    answer = if (approved) cleanAnswer else null,
                    reason = if (!approved) cleanReason else null,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Failed to sync local approval resolution (${error.javaClass.simpleName})")
            }
        }
    }

    /** Clears all pending reported approvals for a cancelled/stopped conversation on Cloud. */
    fun notifyConversationCancelled(conversationId: Uuid) {
        val removed = synchronized(lock) {
            val matching = trackedById.values.filter { it.conversationId == conversationId }
            for (entry in matching) {
                trackedById.remove(entry.id)
                idByConvCall.remove(entry.conversationId to entry.toolCallId)
            }
            matching to trackedById.isNotEmpty()
        }
        val (entries, stillHasPending) = removed
        if (entries.isEmpty()) return
        transport.setPendingLocalApprovalsActive(stillHasPending)
        appScope.launch(Dispatchers.IO) {
            for (tracked in entries) {
                runCatching { tracked.uploadJob.join() }
                runCatching {
                    transport.syncLocalDeviceApprovalResolved(
                        id = tracked.id,
                        decision = CrossDeviceWave2Contract.DECISION_DENY,
                        answer = null,
                        reason = "任务已取消",
                    )
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                }
            }
        }
    }

    /**
     * Applies a Cloud `approval.resolved` event to a paused Android tool approval.
     *
     * Security invariants (H-03 parity with macOS `DesktopCloudMacBridge`):
     * - Status-only sync echoes (`statusOnly` / `localSync` / `owner_local_sync`) never trigger execution.
     * - Self-echoes (`actorDeviceId == selfDeviceId`) never trigger execution.
     * - Approving a high-risk (L3) action requires a verifiable independent remote actor device ID.
     */
    fun applyRemoteApprovalResolution(payload: ApprovalResolvedEventPayload): Boolean {
        if (payload.isStatusOnlySync) return false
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
        val selfId = transport.localCloudDeviceId()?.trim()?.takeIf { it.isNotEmpty() }
        val isSelfEcho = actorId != null && selfId != null && actorId.equals(selfId, ignoreCase = true)
        if (isSelfEcho) return false

        val tracked = synchronized(lock) { trackedById[approvalId] } ?: return false

        val resolvedAnswer = if (normalizedStatus == CrossDeviceWave2Contract.STATUS_ANSWERED) {
            payload.answer?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        if (allow && tracked.isAskUser && resolvedAnswer == null) return false
        if (allow && !tracked.isAskUser && normalizedStatus == CrossDeviceWave2Contract.STATUS_ANSWERED && resolvedAnswer == null) {
            return false
        }

        if (allow && tracked.highRisk) {
            val verifiedIndependentRemote = actorId != null && selfId != null && !actorId.equals(selfId, ignoreCase = true)
            if (!verifiedIndependentRemote) return false
        }

        val stillHasPending = synchronized(lock) {
            val current = trackedById.remove(approvalId) ?: return false
            idByConvCall.remove(current.conversationId to current.toolCallId)
            trackedById.isNotEmpty()
        }
        transport.setPendingLocalApprovalsActive(stillHasPending)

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

            val trace = tool.metadata?.get("permission_trace") as? JsonObject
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
                    isAccessibilityL3ActionTool(tool.toolName)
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
                id = canonicalApprovalId(keyPrefix, tool.toolCallId),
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
