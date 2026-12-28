package app.amber.feature.macgateway

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import android.webkit.MimeTypeMap
import app.amber.agent.LAST_CONVERSATION_ID_PREF
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.toMessageNode
import app.amber.core.service.ChatService
import app.amber.core.service.ConversationPresentationRevealTracker
import app.amber.core.service.ConversationStore
import app.amber.core.service.DialogueNodeAppendResult
import app.amber.core.utils.ChatSendTransitionTracker
import app.amber.core.files.FilesManager
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.ui.hooks.readStringPreference
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Single app-wide coordinator for incoming cross-device handoffs, passive checkpoints, and
 * `return_result` write-backs (Spec 2026-12-05 §1, §2, §5.2, Acceptance Test #1).
 *
 * Runs at the application scope so incoming handoffs from paired devices (e.g. iPhone -> Xiaomi)
 * automatically enter the current conversation and trigger one natural Agent opening reply
 * regardless of whether the user is on the chat screen, on another screen, or resuming from
 * background.
 */
class CrossDeviceHandoffCoordinator(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val macGatewayRepository: MacGatewayRepository,
    private val conversationStore: ConversationStore,
    private val filesManager: FilesManager,
    private val mainSessionStore: PersonalAgentMainSessionStore,
    private val chatServiceProvider: () -> ChatService,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val returnRetryDelaysMs: List<Long> = DEFAULT_RETURN_RETRY_DELAYS_MS,
    private val localDeviceNameProvider: () -> String = { AndroidDeviceNameResolver.resolve(context) },
    private val triggerRoundtripReplyOverride: ((Uuid, String) -> Boolean)? = null,
    private val revealTracker: ConversationPresentationRevealTracker = ConversationPresentationRevealTracker(),
    private val postGenerationRevealGraceMs: Long = DEFAULT_POST_GENERATION_REVEAL_GRACE_MS,
) {
    private class DeferredReturnResult(
        val entry: CrossDeviceHandoffEntry,
        val raw: DeviceReceipt,
        val aliasEntries: LinkedHashMap<String, CrossDeviceHandoffEntry> = LinkedHashMap(),
    ) {
        fun merge(incoming: CrossDeviceHandoffEntry) {
            if (incoming.item.id != entry.item.id) aliasEntries[incoming.item.id] = incoming
        }

        fun allEntries(): List<CrossDeviceHandoffEntry> = buildList(1 + aliasEntries.size) {
            add(entry)
            addAll(aliasEntries.values)
        }
    }

    private val started = AtomicBoolean(false)
    private val timingGateObserverStarted = AtomicBoolean(false)
    private val ingestMutex = Mutex()
    private val activeConversationId = MutableStateFlow<Uuid?>(null)
    private val inFlightReturns = ConcurrentHashMap.newKeySet<String>()
    // Guarded by ingestMutex: per-conversation FIFO queue of deferred `return_result` handoffs.
    private val deferredReturnResults = HashMap<Uuid, LinkedHashMap<String, DeferredReturnResult>>()
    private val deferredConversationIds = ConcurrentHashMap.newKeySet<Uuid>()
    private val deferredFlushLock = Any()
    private val deferredGraceJobs = HashMap<Uuid, Job>()
    private val deferredFlushJobs = HashMap<Uuid, Job>()
    internal val approvalBridge = CrossDeviceDeviceApprovalBridge(
        appScope = appScope,
        transport = MacGatewayLocalApprovalTransport(macGatewayRepository),
        localDeviceNameProvider = localDeviceNameProvider,
        onApplyRemoteDecision = { conversationId, toolCallId, approved, reason, answer, matches, complete ->
            runCatching {
                chatServiceProvider().handleToolApproval(
                    conversationId = conversationId,
                    toolCallId = toolCallId,
                    approved = approved,
                    reason = reason,
                    answer = answer,
                    matchesPending = matches,
                    onResult = complete,
                    fromRemoteCloud = true,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                complete(false)
                Log.w(TAG, "Failed to apply remote approval decision (${error.javaClass.simpleName})")
            }
        },
    )

    internal fun isConversationBusyForReturnResult(conversationId: Uuid): Boolean =
        conversationStore.sessionOrNull(conversationId)?.isGenerating == true ||
            revealTracker.isRevealing(conversationId)

    internal suspend fun deferredReturnResultKeys(conversationId: Uuid): List<String> = ingestMutex.withLock {
        deferredReturnResults[conversationId]?.keys?.toList().orEmpty()
    }

    fun setActiveConversation(conversationId: Uuid) {
        activeConversationId.value = conversationId
    }

    private suspend fun resolveTargetConversationId(): Uuid {
        val current = activeConversationId.value
        if (current != null && conversationStore.canContinueHandoffIn(current)) return current
        val last = context.readStringPreference(LAST_CONVERSATION_ID_PREF)?.let(Uuid::parseOrNull)
        return last?.takeIf { conversationStore.existsConversation(it) }
            ?: Uuid.parse(mainSessionStore.localMainConversationId())
    }

    internal suspend fun ingestPushedHandoff(handoffId: String, generation: Long): Boolean {
        val handoff = macGatewayRepository.crossDeviceHandoffs.value.firstOrNull {
            it.item.id == handoffId && it.connectionGeneration == generation
        }
        if (handoff != null) {
            return continueHandoffInConversation(resolveTargetConversationId(), handoff)
        }
        val result = macGatewayRepository.incomingReturnResultHandoffs.value.firstOrNull {
            it.item.id == handoffId && it.connectionGeneration == generation
        }
        return result == null || applyReturnResultHandoff(result)
    }

    internal suspend fun conversationForHandoff(handoffId: String): Uuid? = ingestMutex.withLock {
        val roundtripOwner = withContext(Dispatchers.IO) {
            CrossDeviceRoundtripReplyStore.findByHandoffId(context, handoffId, nowMs())
        }?.conversationId?.let(Uuid::parseOrNull)
        roundtripOwner ?: conversationStore.findCrossDeviceCard("handoff:continued:$handoffId")?.first
    }

    internal suspend fun admitRoundtrip(
        record: PendingRoundtripReply, reserving: Boolean = false, action: () -> Boolean,
    ): Boolean = macGatewayRepository.withRoundtripPairing(record) { connection ->
        conversationStore.collab.rememberIncoming(record, connection.collabRealm, reserving) && action()
    }

    private fun bindChatServiceHandlers(service: ChatService) {
        service.bindRoundtripAdmission { record, action -> admitRoundtrip(record, action = action) }
        service.bindRoundtripExecutionCounter {
            macGatewayRepository.receipts.record(CrossDeviceReceipts.Event.EXECUTE_START)
        }
        service.bindCrossDeviceRoundtripReturnHandler(::launchDeliverReturnResult)
        service.bindCrossDeviceApprovalSyncHandlers(
            onPaused = { conversationId, runId, pendingTools, roundtrip ->
                if (roundtrip != null) {
                    approvalBridge.reportPendingApprovals(conversationId, runId, pendingTools, roundtrip)
                }
            },
            onLocalSettled = { conversationId, toolCallId, approved, answer, reason ->
                approvalBridge.notifyLocalDecision(conversationId, toolCallId, approved, answer, reason)
            },
            onCancelled = { conversationId ->
                approvalBridge.notifyConversationCancelled(conversationId)
            },
        )
    }

    private suspend fun bindAndTriggerRoundtripReply(conversationId: Uuid, roundtripId: String) {
        val record = CrossDeviceRoundtripReplyStore.get(context, roundtripId, nowMs()) ?: return
        if (record.conversationId != conversationId.toString() || record.state != RoundtripReplyState.PENDING_REPLY ||
            !admitRoundtrip(record) { true }) return
        triggerRoundtripReplyOverride?.let {
            it(conversationId, roundtripId)
            return
        }
        withContext(Dispatchers.Main.immediate) {
            if (!macGatewayRepository.foregroundState.value) return@withContext
            val service = chatServiceProvider()
            bindChatServiceHandlers(service)
            service.triggerCrossDeviceRoundtripReply(conversationId, roundtripId)
        }
    }

    private fun launchDeliverReturnResult(record: PendingRoundtripReply) {
        appScope.launch(Dispatchers.IO) {
            runCatching {
                deliverReturnResult(record)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Auto-return delivery failed (${error.javaClass.simpleName})")
            }
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        macGatewayRepository.slot(GatewayEndpointRole.CLOUD).recoverHandoff = ::applyReturnResultHandoff
        ensureTimingGateObserverStarted()
        if (triggerRoundtripReplyOverride == null) {
            runCatching {
                bindChatServiceHandlers(chatServiceProvider())
            }
        }

        appScope.launch {
            macGatewayRepository.slot(GatewayEndpointRole.CLOUD).state
                .map { it.connection?.deviceId }.distinctUntilChanged()
                .collect { approvalBridge.pairingChanged(it) }
        }

        // Apply remote approval decisions (e.g. from iPhone) back to paused local Android turns.
        appScope.launch {
            macGatewayRepository.resolvedApprovalEvents.collect { resolved ->
                runCatching {
                    approvalBridge.applyRemoteApprovalResolution(resolved)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Failed to process remote approval event (${error.javaClass.simpleName})")
                }
            }
        }

        // Auto-ingest incoming explicit handoffs whenever the app is foregrounded, regardless of
        // whether the user is currently on the chat screen, settings, search, or returning from background.
        appScope.launch {
            combine(
                macGatewayRepository.foregroundState,
                macGatewayRepository.crossDeviceHandoffs,
            ) { foreground, handoffs -> foreground to handoffs }
                .collect { (foreground, handoffs) ->
                    if (!foreground || handoffs.isEmpty()) return@collect
                    handoffs.asReversed().forEach { entry ->
                        if (!macGatewayRepository.foregroundState.value) return@collect
                        runCatching {
                            continueHandoffInConversation(resolveTargetConversationId(), entry)
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            Log.w(TAG, "Auto-ingest handoff failed (${error.javaClass.simpleName})")
                        }
                    }
                }
        }

        // Foreground recovery: resume persisted roundtrip replies (e.g. saved by FCM HandoffPushWorker
        // while backgrounded), retry any pending returns, and recover legacy auto-greet openings.
        appScope.launch {
            macGatewayRepository.foregroundState.collect { foreground ->
                if (!foreground) return@collect
                if (triggerRoundtripReplyOverride == null) {
                    macGatewayRepository.slot(GatewayEndpointRole.CLOUD).awaitReady()
                    chatServiceProvider().recoverCrossDeviceRoundtripReplies()
                }
                val now = nowMs()
                val pendingReplies = withContext(Dispatchers.IO) {
                    CrossDeviceRoundtripReplyStore.pendingReplies(context, now)
                }
                for (record in pendingReplies) {
                    val conversationId = Uuid.parseOrNull(record.conversationId)
                    if (conversationId != null && conversationStore.existsConversation(conversationId)) {
                        bindAndTriggerRoundtripReply(conversationId, record.roundtripId)
                    } else {
                        withContext(Dispatchers.IO) {
                            CrossDeviceRoundtripReplyStore.markFailed(context, record.roundtripId, nowMs = nowMs())
                        }
                    }
                }
                val pendingReturns = withContext(Dispatchers.IO) {
                    CrossDeviceRoundtripReplyStore.pendingReturns(context, now)
                }
                for (record in pendingReturns) {
                    launchDeliverReturnResult(record)
                }
                val records = withContext(Dispatchers.IO) { CrossDeviceContinuityStore.load(context) }
                for ((id, record) in records) {
                    if (record.autoGreeted || record.autoGreetAttempted || record.continuityId.isBlank()) continue
                    val conversationId = Uuid.parseOrNull(id) ?: continue
                    if (conversationStore.existsConversation(conversationId)) {
                        chatServiceProvider().triggerHandoffAutoGreet(
                            conversationId, record.resolvedContinuityId(), record.sourceLabel(),
                        )
                    }
                }
            }
        }

        // Also retry any unexpired pending returns and republish still-pending local approvals on Cloud reconnect.
        appScope.launch {
            val cloud = macGatewayRepository.slot(GatewayEndpointRole.CLOUD)
            // A cursor advance is not a reconnect. Reposting a pending item sends another push.
            cloud.eventStreamStatus.map { it.isConnected }.distinctUntilChanged().collect { connected ->
                if (!connected) return@collect
                approvalBridge.republishPendingApprovals()
                val pendingReturns = withContext(Dispatchers.IO) {
                    CrossDeviceRoundtripReplyStore.pendingReturns(context, nowMs())
                }
                for (record in pendingReturns) {
                    launchDeliverReturnResult(record)
                }
            }
        }

        // Auto-materialize incoming `kind="return_result"` handoffs as normal attributed assistant
        // messages in their originating conversation (oldest-first to preserve chronological FIFO).
        appScope.launch {
            macGatewayRepository.incomingReturnResultHandoffs.collect { entries ->
                if (entries.isEmpty()) return@collect
                entries.asReversed().forEach { entry ->
                    runCatching {
                        applyReturnResultHandoff(entry)
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        Log.w(TAG, "Failed to apply handoff result (${error.javaClass.simpleName})")
                    }
                }
            }
        }
    }

    private fun ensureTimingGateObserverStarted() {
        if (!timingGateObserverStarted.compareAndSet(false, true)) return
        appScope.launch {
            conversationStore.getConversationJobs().collect {
                if (deferredConversationIds.isEmpty()) return@collect
                for (conversationId in deferredConversationIds.toList()) {
                    if (!isConversationBusyForReturnResult(conversationId)) {
                        scheduleDeferredFlush(conversationId, waitPostGenerationGrace = true)
                    }
                }
            }
        }
        appScope.launch {
            revealTracker.revealingConversationIds.collect {
                if (deferredConversationIds.isEmpty()) return@collect
                for (conversationId in deferredConversationIds.toList()) {
                    if (!isConversationBusyForReturnResult(conversationId)) {
                        scheduleDeferredFlush(conversationId, waitPostGenerationGrace = false)
                    }
                }
            }
        }
        appScope.launch {
            revealTracker.mountedConversationIds.collect {
                if (deferredConversationIds.isEmpty()) return@collect
                for (conversationId in deferredConversationIds.toList()) {
                    if (!revealTracker.isMounted(conversationId) && !isConversationBusyForReturnResult(conversationId)) {
                        scheduleDeferredFlush(conversationId, waitPostGenerationGrace = false)
                    }
                }
            }
        }
    }

    private fun scheduleDeferredFlush(conversationId: Uuid, waitPostGenerationGrace: Boolean) {
        if (conversationId !in deferredConversationIds) return
        if (waitPostGenerationGrace && postGenerationRevealGraceMs > 0L && revealTracker.isMounted(conversationId)) {
            val jobToStart = synchronized(deferredFlushLock) {
                if (deferredFlushJobs[conversationId]?.isActive == true ||
                    deferredGraceJobs[conversationId]?.isActive == true
                ) {
                    return
                }
                val timerJob = appScope.launch(start = CoroutineStart.LAZY) {
                    val self = coroutineContext[Job]
                    try {
                        delay(postGenerationRevealGraceMs)
                    } finally {
                        synchronized(deferredFlushLock) {
                            if (deferredGraceJobs[conversationId] === self) {
                                deferredGraceJobs.remove(conversationId)
                            }
                        }
                    }
                    triggerImmediateDeferredFlush(conversationId)
                }
                deferredGraceJobs[conversationId] = timerJob
                timerJob
            }
            jobToStart.start()
            return
        }
        synchronized(deferredFlushLock) {
            deferredGraceJobs.remove(conversationId)?.cancel()
        }
        triggerImmediateDeferredFlush(conversationId)
    }

    private fun triggerImmediateDeferredFlush(conversationId: Uuid) {
        if (conversationId !in deferredConversationIds) return
        val jobToStart = synchronized(deferredFlushLock) {
            if (deferredFlushJobs[conversationId]?.isActive == true) return
            val flushJob = appScope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                var stoppedByRejection = true
                try {
                    stoppedByRejection = !flushDeferredReturnResults(conversationId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Deferred return_result flush failed (${error.javaClass.simpleName})")
                } finally {
                    synchronized(deferredFlushLock) {
                        if (deferredFlushJobs[conversationId] === self) {
                            deferredFlushJobs.remove(conversationId)
                        }
                    }
                    if (!stoppedByRejection &&
                        conversationId in deferredConversationIds &&
                        !isConversationBusyForReturnResult(conversationId)
                    ) {
                        triggerImmediateDeferredFlush(conversationId)
                    }
                }
            }
            deferredFlushJobs[conversationId] = flushJob
            flushJob
        }
        jobToStart.start()
    }

    private suspend fun flushDeferredReturnResults(conversationId: Uuid): Boolean {
        while (true) {
            var committed: DeferredReturnResult? = null
            val outcome = ingestMutex.withLock {
                if (isConversationBusyForReturnResult(conversationId)) return@withLock FlushStep.PAUSE
                val queue = deferredReturnResults[conversationId]
                val first = queue?.entries?.firstOrNull()
                if (queue == null || first == null) {
                    deferredReturnResults.remove(conversationId)
                    deferredConversationIds.remove(conversationId)
                    return@withLock FlushStep.DONE
                }
                val key = first.key
                val record = first.value
                when (applyDeferredReturnResultLocked(record)) {
                    ReturnWrite.REJECTED -> return@withLock FlushStep.REJECTED
                    ReturnWrite.COMMITTED -> committed = record
                    ReturnWrite.SKIP -> Unit // Missing media stays unacknowledged for a later redelivery.
                }
                queue.remove(key)
                if (queue.isEmpty()) {
                    deferredReturnResults.remove(conversationId)
                    deferredConversationIds.remove(conversationId)
                    FlushStep.DONE
                } else {
                    FlushStep.CONTINUE
                }
            }
            committed?.let { confirmReturn(it.entry, it.raw) }
            when (outcome) {
                FlushStep.CONTINUE -> continue
                FlushStep.DONE, FlushStep.PAUSE -> return true
                FlushStep.REJECTED -> return false
            }
        }
    }

    private enum class FlushStep { CONTINUE, DONE, PAUSE, REJECTED }

    /**
     * Continues an explicit incoming [entry] in-place inside [conversationId] without creating a
     * new conversation or copying source history bubbles.
     *
     * Ordering (Phase 2 §1.3 + Spec §1.1):
     * 1. Validate handoff & switch back to local dialogue if needed.
     * 2. Download referenced attachments (single attachment failure degrades cleanly without blocking).
     * 3. Persist the single-line source marker card, active continuity record, and origin pointer.
     * 4. Schedule one tool-free opening, then acknowledge the cloud item.
     */
    suspend fun continueHandoffInConversation(
        requestedConversationId: Uuid,
        entry: CrossDeviceHandoffEntry,
    ): Boolean = ingestMutex.withLock {
        val item = entry.item
        if (!item.canContinue) return@withLock false
        if (item.isUnifiedRoundtrip) {
            return@withLock ingestRoundtripHandoffLocked(requestedConversationId, entry)
        }
        val persistedCard = conversationStore.findCrossDeviceCard("handoff:continued:${item.id}")
        val conversationId = persistedCard?.first ?: requestedConversationId
        val continuityId = CrossDeviceContinuityRecord.handoffContinuityId(item.id)
        if (!macGatewayRepository.prepareHandoffContinuation(entry)) return@withLock false
        val existingRecord = CrossDeviceContinuityStore.activeRecord(context, conversationId.toString())
        if (persistedCard != null && existingRecord != null &&
            existingRecord.acceptedAtMs > persistedCard.second.createdAt
        ) {
            return@withLock macGatewayRepository.dismissHandoff(entry)
        }
        if (persistedCard != null && existingRecord?.resolvedContinuityId() == continuityId &&
            originMatches(conversationId, persistedCard.second.cardId, item.sourceDeviceId)
        ) {
            triggerOpeningInForeground(conversationId, continuityId, item.sourceLabel())
            return@withLock macGatewayRepository.dismissHandoff(entry)
        }

        val sourceSlot = macGatewayRepository.slot(entry.slotRole)
        val localAttachments = downloadHandoffAttachmentsBestEffort(
            attachments = item.resolvedMessages().flatMap { it.attachments }.distinctBy { it.relayId },
            destination = conversationId,
            slot = sourceSlot,
            generation = entry.connectionGeneration,
        )

        val acceptedAt = nowMs()
        val sourceCard = CrossDeviceInboxCardProjector.continuedHandoffSourceCard(
            entry = entry,
            localAttachments = localAttachments,
            nowMs = acceptedAt,
        )
        if (!persistContinuation(
                conversationId = conversationId,
                card = sourceCard,
                record = CrossDeviceContinuityRecord.fromHandoff(item, localAttachments, acceptedAt),
                sourceDeviceId = item.sourceDeviceId,
                sourceConversationId = item.sourceConversationId ?: item.conversationId,
            )
        ) return@withLock false

        triggerOpeningInForeground(conversationId, continuityId, item.sourceLabel())
        macGatewayRepository.dismissHandoff(entry)
    }

    /**
     * Unified bidirectional roundtrip ingest (Spec 2026-12-06 §4.2, §5.4):
     * 1. Deduplicate by `roundtripId` (fallback `item.id`).
     * 2. Download referenced attachments best-effort.
     * 3. Atomically persist the incoming user message (`roundtrip-in:<key>`) with lightweight
     *    `DialogueHostSource("来自 <sourceLabel>")` annotation and `PendingRoundtripReply(pending_reply)`.
     * 4. Persist-Before-Ack: call `dismissHandoff` ONLY after durable persistence succeeds.
     * 5. Trigger normal B-side reply in foreground (background FCM delivery stays persisted and
     *    auto-replies the moment the app resumes).
     */
    private suspend fun ingestRoundtripHandoffLocked(
        requestedConversationId: Uuid,
        entry: CrossDeviceHandoffEntry,
    ): Boolean {
        val item = entry.item
        val key = item.roundtripKey()
        val sourceSlot = macGatewayRepository.slot(entry.slotRole)
        val conn = sourceSlot.state.value.connection ?: return false
        if (!macGatewayRepository.isCurrentHandoff(entry) ||
            item.targetDeviceId != null && item.targetDeviceId != conn.deviceId ||
            item.sourceDeviceId.isBlank() || item.sourceDeviceId == conn.deviceId ||
            item.realm != null && item.realm != conn.collabRealm || item.taskId != null && item.taskId != key ||
            item.owner != null && item.owner != item.sourceDeviceId || item.executor != null && item.executor != conn.deviceId ||
            item.origin != null && (item.origin.deviceId != item.sourceDeviceId ||
                item.origin.conversationId != item.sourceConversationId)) return false
        if (CollabPreferences(context).expired(item.createdAtMs, nowMs()) &&
            conversationStore.collab.dao.alias(conn.collabRealm, "roundtrip_id", key) == null) {
            conversationStore.collab.rememberHistory(conn.deviceId, conn.collabRealm, item)
            return macGatewayRepository.dismissHandoff(entry)
        }
        if (item.requiredVersion != null && item.requiredVersion != 1) {
            val event = CollabEnvelope(key, item.eventId ?: "incoming:$key",
                item.origin ?: CollabOrigin(item.sourceDeviceId, item.sourceConversationId.orEmpty()),
                conn.deviceId, realm = conn.collabRealm, requiredVersion = item.requiredVersion,
                result = MacGatewayWireJson.encodeToJsonElement(ConversationHandoffItem.serializer(), item)
                    as kotlinx.serialization.json.JsonObject)
            if (conversationStore.collab.unsupported(event)) {
                conversationStore.addError(UnsupportedDelivery(), requestedConversationId, "协作消息")
            }
            return false
        }
        val now = nowMs()
        val existing = withContext(Dispatchers.IO) {
            CrossDeviceRoundtripReplyStore.get(context, key, now)
        }
        if (existing != null) {
            if (!existing.endpointRole.equals(entry.slotRole.name, true) ||
                existing.sourceDeviceId != item.sourceDeviceId ||
                existing.pairingDeviceId.isNotBlank() && existing.pairingDeviceId != conn.deviceId ||
                existing.sourceConversationId != (item.sourceConversationId ?: item.conversationId.orEmpty())) return false
            if (existing.sourceConversationId.isNotBlank() && existing.pairingDeviceId.isNotBlank() &&
                !conversationStore.collab.rememberIncoming(existing, conn.collabRealm)) return false
            val dismissed = macGatewayRepository.dismissHandoff(entry)
            when (existing.state) {
                RoundtripReplyState.PENDING_REPLY -> {
                    if (macGatewayRepository.foregroundState.value) {
                        Uuid.parseOrNull(existing.conversationId)?.let { convId ->
                            bindAndTriggerRoundtripReply(convId, existing.roundtripId)
                        }
                    }
                }
                RoundtripReplyState.PENDING_RETURN -> {
                    if (!existing.isExpiredAt(now)) {
                        launchDeliverReturnResult(existing)
                    }
                }
            }
            return dismissed
        }

        val known = conversationStore.collab.dao.alias(conn.collabRealm, "roundtrip_id", key)
        if (known != null && (known.conflict_flag || known.task_id != key || known.origin_device_id != item.sourceDeviceId ||
                known.target_conversation_id != (item.sourceConversationId ?: item.conversationId.orEmpty()))) return false
        val prior = conversationStore.collab.dao.receipt(conn.collabRealm, item.eventId ?: "incoming:$key")
        if (prior != null) {
            if (prior.source_device_id != item.sourceDeviceId || prior.task_id != key ||
                prior.target_conversation_id != (item.sourceConversationId ?: item.conversationId.orEmpty())) return false
            if (prior.status == "completed") return macGatewayRepository.dismissHandoff(entry)
        }
        val messageId = roundtripIncomingMessageId(key)
        val destination = conversationStore.findDialogueNodeOwner(messageId) ?: requestedConversationId
        val localAttachments = downloadHandoffAttachmentsBestEffort(
            attachments = item.resolvedMessages().flatMap { it.attachments }.distinctBy { it.relayId },
            destination = destination,
            slot = sourceSlot,
            generation = entry.connectionGeneration,
        )

        val acceptedAt = nowMs()
        val sourceLabel = item.sourceLabel()
        val incomingText = extractIncomingRoundtripMessageText(item)

        // Spec §4.4: only attach collapsible background context row & continuity record when
        // the sender explicitly passed includeContext=true (continuity != null).
        val continuityRecord = item.continuity?.let {
            CrossDeviceContinuityRecord.fromHandoff(item, localAttachments, acceptedAt).copy(
                autoGreeted = true,
                autoGreetAttempted = true,
            )
        }
        if (continuityRecord != null) {
            val sourceCard = CrossDeviceInboxCardProjector.continuedHandoffSourceCard(
                entry = entry,
                localAttachments = localAttachments,
                nowMs = acceptedAt,
            )
            conversationStore.upsertCrossDeviceCard(destination, sourceCard)
            withContext(Dispatchers.IO) {
                CrossDeviceContinuityStore.recordForConversation(
                    context = context,
                    conversationId = destination.toString(),
                    record = continuityRecord,
                )
            }
        }

        val attachmentParts = localAttachments.mapNotNull(::toMessageAttachmentPart)
        val parts = buildList {
            if (incomingText.isNotBlank()) add(UIMessagePart.Text(incomingText))
            addAll(attachmentParts)
        }.ifEmpty { listOf(UIMessagePart.Text("收到来自${sourceLabel}的消息")) }

        val userNode = UIMessage(
            id = messageId,
            role = MessageRole.USER,
            parts = parts,
            annotations = listOf(UIMessageAnnotation.DialogueHostSource("来自 $sourceLabel")),
        ).toMessageNode().copy(id = messageId)

        val appendOutcome = conversationStore.appendDialogueNode(
            conversationId = destination,
            node = userNode,
            titleHint = incomingText.take(48),
        )
        if (appendOutcome == DialogueNodeAppendResult.Rejected) {
            return false
        }

        val pendingRecord = PendingRoundtripReply(
            roundtripId = key,
            handoffId = item.id,
            deliveryId = item.deliveryId,
            executeEventId = item.eventId,
            conversationId = destination.toString(),
            anchorMessageId = userNode.id.toString(),
            continuityPrompt = continuityRecord?.let {
                CrossDeviceContinuityBuilder.formatSystemContextBlock(it, compact = false)
            },
            sourceDeviceId = item.sourceDeviceId,
            sourceDeviceName = sourceLabel,
            sourceConversationId = item.sourceConversationId ?: item.conversationId.orEmpty(),
            endpointRole = entry.slotRole.name.lowercase(),
            pairingDeviceId = conn.deviceId,
            state = RoundtripReplyState.PENDING_REPLY,
            createdAtMs = acceptedAt,
            expiresAtMs = item.expiresAtMs.takeIf { it > 0L }
                ?: (acceptedAt + CrossDeviceWave2Contract.HANDOFF_TTL_SECONDS * 1_000L),
            updatedAtMs = acceptedAt,
        )
        val stored = withContext(Dispatchers.IO) {
            admitRoundtrip(pendingRecord, reserving = true) {
                sourceSlot.connectionGeneration.value == entry.connectionGeneration &&
                    (CrossDeviceRoundtripReplyStore.putIfAbsent(context, pendingRecord, acceptedAt) ||
                        CrossDeviceRoundtripReplyStore.get(context, key, acceptedAt) == pendingRecord)
            }
        }
        if (!stored || !admitRoundtrip(pendingRecord) { true }) return false

        // Persist-Before-Ack (§4.2 step 4): acknowledge cloud only after both timeline message and
        // durable PendingRoundtripReply record are committed.
        val dismissed = macGatewayRepository.dismissHandoff(entry)
        if (macGatewayRepository.foregroundState.value) {
            bindAndTriggerRoundtripReply(destination, key)
        }
        return dismissed
    }

    /**
     * Uploads a persisted `PENDING_RETURN` reply back to the originating device via
     * `POST /v2/handoff(kind="return_result", autoReturn=false)` with exponential backoff retries.
     */
    internal suspend fun deliverReturnResult(record: PendingRoundtripReply): Boolean {
        val key = record.roundtripId
        if (!inFlightReturns.add(key)) return false
        try {
            val latest = withContext(Dispatchers.IO) {
                CrossDeviceRoundtripReplyStore.get(context, key, nowMs())
            } ?: return false
            if (latest.state != RoundtripReplyState.PENDING_RETURN) return false
            if (latest.sourceDeviceId.isBlank() || latest.sourceConversationId.isBlank()) {
                withContext(Dispatchers.IO) {
                    CrossDeviceRoundtripReplyStore.markFailed(context, key, nowMs = nowMs())
                }
                return false
            }

            val slotRole = GatewayEndpointRole.entries.firstOrNull {
                it.name.equals(latest.endpointRole, ignoreCase = true)
            } ?: GatewayEndpointRole.CLOUD
            val slot = macGatewayRepository.slot(slotRole)
            val generation = slot.connectionGeneration.value
            if (latest.pairingDeviceId.isNotBlank() && slot.state.value.connection?.deviceId != latest.pairingDeviceId) {
                return false
            }
            val uploadedAttachments = uploadReturnAttachmentsBestEffort(
                paths = latest.replyAttachmentPaths,
                targetDeviceId = latest.sourceDeviceId,
                slot = slot,
                generation = generation,
            )
            val request = buildReturnResultRequest(
                record = latest,
                sourceDeviceName = localDeviceNameProvider(),
                attachments = uploadedAttachments,
            )

            val maxAttempts = returnRetryDelaysMs.size + 1
            val firstAttempt = latest.returnAttempts.coerceAtMost(maxAttempts - 1)
            for (attempt in firstAttempt until maxAttempts) {
                try {
                    withContext(Dispatchers.IO) {
                        CrossDeviceRoundtripReplyStore.recordReturnAttempt(context, key, nowMs())
                    }
                    slot.createHandoff(request, expectedGeneration = generation)
                    withContext(Dispatchers.IO) {
                        if (latest.isFailureNotice) {
                            CrossDeviceRoundtripReplyStore.markFailed(context, key, nowMs = nowMs())
                        } else {
                            CrossDeviceRoundtripReplyStore.markReturned(context, key, nowMs = nowMs())
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val permanent = error is MacGatewayException.Unauthorized ||
                        error is MacGatewayException.NotFound ||
                        (error is MacGatewayException.Server && error.statusCode in 400..499 && error.statusCode != 429)
                    if (permanent) {
                        withContext(Dispatchers.IO) {
                            CrossDeviceRoundtripReplyStore.markFailed(context, key, nowMs = nowMs())
                        }
                        return false
                    }
                    if (attempt < returnRetryDelaysMs.size) {
                        delay(returnRetryDelaysMs[attempt])
                    }
                    continue
                }
                // A local detail update must never retry an already accepted network return.
                slot.state.value.connection?.takeIf { it.deviceId == latest.pairingDeviceId }?.let { connection ->
                    val state = if (latest.isFailureNotice) RoundtripReplyState.FAILED else RoundtripReplyState.RETURNED
                    conversationStore.collab.rememberIncoming(latest.copy(state = state), connection.collabRealm)
                }
                return true
            }
            if (latest.isExpiredAt(nowMs())) {
                withContext(Dispatchers.IO) {
                    CrossDeviceRoundtripReplyStore.markFailed(context, key, nowMs = nowMs())
                }
            }
            return false
        } finally {
            inFlightReturns.remove(key)
        }
    }

    private suspend fun uploadReturnAttachmentsBestEffort(
        paths: List<String>,
        targetDeviceId: String,
        slot: MacGatewayRepository,
        generation: Long,
    ): List<HandoffAttachmentRef> {
        if (paths.isEmpty()) return emptyList()
        val uploaded = mutableListOf<HandoffAttachmentRef>()
        for (raw in paths.distinct().take(4)) {
            try {
                val file = resolveReadableLocalFile(raw) ?: continue
                if (!file.isFile || file.length() <= 0L || file.length() > RelayContract.MAX_DECODED_BYTES) continue
                val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                if (bytes.size > RelayContract.MAX_DECODED_BYTES) continue
                val ext = file.extension.lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: guessMimeFromExtension(ext)
                val kind = if (mime.startsWith("image/", ignoreCase = true)) {
                    RelayContract.KIND_IMAGE
                } else {
                    RelayContract.KIND_FILE
                }
                val relay = slot.createRelayItem(
                    RelayItemCreateRequest(
                        kind = kind,
                        targetDeviceId = targetDeviceId,
                        mimeType = mime,
                        filename = file.name,
                        dataBase64 = Base64.getEncoder().encodeToString(bytes),
                        ttlSeconds = CrossDeviceWave2Contract.HANDOFF_TTL_SECONDS,
                    ),
                    expectedGeneration = generation,
                )
                uploaded += HandoffAttachmentRef(
                    relayId = relay.id,
                    mimeType = relay.mimeType.ifBlank { mime },
                    name = file.name,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Skipping return attachment upload (${error.javaClass.simpleName})")
            }
        }
        return uploaded
    }

    private fun resolveReadableLocalFile(raw: String): File? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("file://", ignoreCase = true) -> runCatching {
                Uri.parse(trimmed).path?.let(::File)
            }.getOrNull()
            trimmed.startsWith("/") -> File(trimmed)
            else -> null
        }
    }

    private fun triggerOpeningInForeground(conversationId: Uuid, continuityId: String, sourceLabel: String) {
        // A background delivery has already saved the record. The foreground collector opens it once.
        if (macGatewayRepository.foregroundState.value) {
            chatServiceProvider().triggerHandoffAutoGreet(conversationId, continuityId, sourceLabel)
        }
    }

    /**
     * Continues a passive [checkpoint] in-place inside [conversationId] without creating a new
     * conversation or copying source history bubbles.
     */
    suspend fun continueCheckpointInConversation(
        conversationId: Uuid,
        checkpoint: DeviceSessionCheckpoint,
    ): Boolean = ingestMutex.withLock {
        val continuityId = CrossDeviceContinuityRecord.checkpointContinuityId(checkpoint)
        val existingRecord = CrossDeviceContinuityStore.activeRecord(context, conversationId.toString())
        if (existingRecord?.resolvedContinuityId() == continuityId) {
            chatServiceProvider().triggerHandoffAutoGreet(conversationId, continuityId, checkpoint.sourceLabel())
            return@withLock true
        }
        if (!macGatewayRepository.prepareCheckpointContinuation(checkpoint)) {
            return@withLock false
        }

        val acceptedAt = nowMs()
        val sourceCard = CrossDeviceInboxCardProjector.continuedCheckpointSourceCard(
            checkpoint = checkpoint,
            nowMs = acceptedAt,
        )
        if (!persistContinuation(
                conversationId = conversationId,
                card = sourceCard,
                record = CrossDeviceContinuityRecord.fromCheckpoint(checkpoint, nowMs = acceptedAt),
                sourceDeviceId = checkpoint.deviceId,
                sourceConversationId = checkpoint.conversationId,
            )
        ) return@withLock false
        chatServiceProvider().triggerHandoffAutoGreet(conversationId, continuityId, checkpoint.sourceLabel())
        true
    }

    private fun originMatches(conversationId: Uuid, cardId: String, sourceDeviceId: String): Boolean =
        sourceDeviceId.isBlank() ||
            HandoffOriginStore.get(context, conversationId.toString())?.importedThroughMessageId ==
            conversationStore.crossDeviceCardNodeId(cardId).toString()

    private suspend fun persistContinuation(
        conversationId: Uuid,
        card: UIMessagePart.CrossDeviceCard,
        record: CrossDeviceContinuityRecord,
        sourceDeviceId: String,
        sourceConversationId: String?,
    ): Boolean {
        if (!conversationStore.upsertCrossDeviceCard(conversationId, card)) {
            val stored = conversationStore.findCrossDeviceCard(card.cardId) ?: return false
            if (stored.first != conversationId || stored.second.status != card.status ||
                !conversationStore.canContinueHandoffIn(conversationId)
            ) return false
        }

        return withContext(Dispatchers.IO) {
            val key = conversationId.toString()
            val hasOrigin = sourceDeviceId.isBlank() || HandoffOriginStore.record(
                context = context,
                conversationId = key,
                pointer = HandoffOriginPointer(
                    sourceDeviceId = sourceDeviceId,
                    sourceDeviceName = record.sourceLabel(),
                    sourceConversationId = sourceConversationId,
                    createdAtMs = record.acceptedAtMs,
                    importedThroughMessageId = conversationStore.crossDeviceCardNodeId(card.cardId).toString(),
                ),
            )
            hasOrigin && (
                CrossDeviceContinuityStore.activeRecord(context, key)?.resolvedContinuityId() == record.resolvedContinuityId() ||
                    CrossDeviceContinuityStore.recordForConversation(context, key, record)
                )
        }
    }

    /**
     * Lands an incoming `kind="return_result"` handoff directly into its original conversation as
     * a normal attributed assistant message (Spec §5.2 & User Decision #3 — no result card wrapper,
     * no local LLM rewriting).
     *
     * Timing Gate: if the destination conversation is currently running a local generation turn or
     * finishing a segmented/bubble/streaming reveal, defers persistence and cloud ACK into a
     * per-conversation in-memory FIFO queue (deduplicated by `roundtripId ?: handoffId`) and
     * flushes automatically once the conversation becomes idle.
     */
    internal suspend fun applyReturnResultHandoff(
        entry: CrossDeviceHandoffEntry, recovered: CollabEnvelope? = null,
    ): Boolean {
        val slot = macGatewayRepository.slot(entry.slotRole)
        // Recovery already holds this task's gate. All paths acquire it before ingestMutex.
        val task = entry.item.roundtripKey().takeIf { recovered == null }
        return slot.deliveryGate.run(task) {
            try {
                applyReturnLocked(entry, recovered)
            } catch (error: UnsupportedDelivery) {
                if (error.first) conversationStore.addError(error,
                    entry.item.targetConversationId?.let(Uuid::parseOrNull), "协作消息")
                false
            }
        }
    }

    private suspend fun applyReturnLocked(
        entry: CrossDeviceHandoffEntry, recovered: CollabEnvelope?,
    ): Boolean = ingestMutex.withLock {
        val item = entry.item
        val sourceSlot = macGatewayRepository.slot(entry.slotRole)
        val conn = sourceSlot.state.value.connection ?: return@withLock false
        if (entry.connectionGeneration != sourceSlot.connectionGeneration.value) return@withLock false
        val destinationId = item.returnDestination(conn.deviceId) ?: return@withLock false
        val taskId = item.roundtripKey()
        val task = sourceSlot.deviceTasks.value[taskId]
        if (task != null && (task.snapshot.roundtripId != taskId || task.targetDeviceId != item.sourceDeviceId ||
                !task.conversationId.equals(destinationId.toString(), true))) return@withLock false
        val saved = conversationStore.collab.start(conn.collabRealm, taskId)
        if (saved != null && conversationStore.collab.dao.receipt(saved.realm, saved.eventId)?.status in
            setOf("rejected", "orphaned")) return@withLock false
        val origin = saved?.origin ?: CollabOrigin(conn.deviceId, destinationId.toString())
        if (item.realm != null && item.realm != conn.collabRealm || item.taskId != null && item.taskId != taskId ||
            item.owner != null && item.owner != conn.deviceId || item.executor != null && item.executor != item.sourceDeviceId ||
            item.origin != null && item.origin != origin ||
            saved != null && (saved.origin.conversationId != destinationId.toString() || saved.executor != item.sourceDeviceId || saved.owner != conn.deviceId)
        ) return@withLock false
        if (saved == null && CollabPreferences(context).expired(item.createdAtMs, nowMs()) &&
            conversationStore.collab.dao.latest(conn.collabRealm, taskId) == null) {
            conversationStore.collab.rememberHistory(conn.deviceId, conn.collabRealm, item)
            return@withLock macGatewayRepository.dismissHandoff(entry)
        }
        val local = CollabEnvelope(taskId, item.eventId ?: "handoff_created:${item.id}", origin, item.sourceDeviceId,
            CollabAliases(roundtripId = item.roundtripId, handoffId = item.id, workItemId = item.workItemId),
            conn.collabRealm, revision = item.revision ?: 0, messageKind = "raw_result", requiredVersion = item.requiredVersion,
            deliveryMode = saved?.deliveryMode ?: "raw")
        if (!local.supported) {
            throw UnsupportedDelivery(conversationStore.collab.unsupported(local.copy(
                result = MacGatewayWireJson.encodeToJsonElement(ConversationHandoffItem.serializer(), item)
                    as kotlinx.serialization.json.JsonObject)))
        }
        val version = item.resultVersion ?: recovered?.resultVersion ?: 1
        if (version < 1) return@withLock false
        val authority = recovered ?: if (saved?.state == "waiting") {
            val client = sourceSlot.deliveryClient(entry.connectionGeneration)
            sourceSlot.collab?.committed(client, conn.deviceId, saved, version) ?: return@withLock false
        } else null
        if (authority == null && (item.deliveryId != null || version != 1 ||
                item.deliveryMode != null && item.deliveryMode != local.deliveryMode)) return@withLock false
        if (item.deliveryId != null && item.deliveryId != authority?.deliveryId) return@withLock false
        val sealed = authority?.result?.let { MacGatewayJson.decodeFromJsonElement(ConversationHandoffItem.serializer(), it) }
            ?: if (authority == null) item else return@withLock false
        if (sealed.returnDestination(conn.deviceId) != destinationId || sealed.roundtripKey() != taskId ||
            sealed.sourceDeviceId != item.sourceDeviceId) return@withLock false
        val raw = sealed.rawReturn(destinationId)?.let {
            sourceSlot.receipts.prepareRaw(it, item.sourceDeviceId)
        }?.copy(delivery = authority ?: local) ?: return@withLock false
        val key = if (version == 1) taskId else "revision:$version:$taskId"
        if (isConversationBusyForReturnResult(destinationId) || deferredReturnResults.containsKey(destinationId)) {
            ensureTimingGateObserverStarted()
            val queue = deferredReturnResults.getOrPut(destinationId) { LinkedHashMap() }
            val existing = queue[key]
            if (existing != null) {
                if (existing.entry.item.sourceDeviceId != item.sourceDeviceId) return@withLock false
                existing.merge(entry)
                sourceSlot.receipts.record(CrossDeviceReceipts.Event.DUPLICATE_SUPPRESSED)
            } else {
                queue[key] = DeferredReturnResult(entry, raw)
            }
            deferredConversationIds.add(destinationId)

            val activeJob = conversationStore.sessionOrNull(destinationId)?.getJob()?.takeIf { it.isActive }
            activeJob?.invokeOnCompletion {
                scheduleDeferredFlush(destinationId, waitPostGenerationGrace = true)
            }
            if (!isConversationBusyForReturnResult(destinationId)) {
                scheduleDeferredFlush(destinationId, waitPostGenerationGrace = false)
            }
            return@withLock true
        }

        if (persistReturnResultLocked(entry, raw, sourceSlot) != ReturnWrite.COMMITTED) return@withLock false
        confirmReturn(entry, raw)
        recovered != null || macGatewayRepository.dismissHandoff(entry)
    }

    private enum class ReturnWrite { COMMITTED, SKIP, REJECTED }

    private suspend fun confirmReturn(entry: CrossDeviceHandoffEntry, raw: DeviceReceipt) {
        val id = raw.delivery?.deliveryId ?: return
        macGatewayRepository.slot(entry.slotRole).confirmReturnDelivery(entry.connectionGeneration, id)
    }

    private suspend fun applyDeferredReturnResultLocked(
        record: DeferredReturnResult,
    ): ReturnWrite {
        val primary = record.entry
        val sourceSlot = macGatewayRepository.slot(primary.slotRole)
        if (primary.connectionGeneration != sourceSlot.connectionGeneration.value) return ReturnWrite.SKIP
        val persisted = persistReturnResultLocked(primary, record.raw, sourceSlot)
        if (persisted != ReturnWrite.COMMITTED) return persisted
        record.allEntries().forEach { entry ->
            if (entry.connectionGeneration == macGatewayRepository.slot(entry.slotRole).connectionGeneration.value) {
                macGatewayRepository.dismissHandoff(entry)
            }
        }
        return ReturnWrite.COMMITTED
    }

    private suspend fun persistReturnResultLocked(
        entry: CrossDeviceHandoffEntry,
        raw: DeviceReceipt,
        sourceSlot: MacGatewayRepository,
    ): ReturnWrite {
        val event = checkNotNull(raw.delivery)
        val connection = sourceSlot.state.value.connection ?: return ReturnWrite.SKIP
        val target = CollabTarget(connection.collabRealm, connection.deviceId, entry.item.sourceDeviceId,
            raw.conversationId.toString())
        val attachments = (event.result?.let { MacGatewayJson.decodeFromJsonElement(
            ConversationHandoffItem.serializer(), it) } ?: entry.item).resolvedMessages()
            .flatMap { it.attachments }.distinctBy { it.relayId }
        val existing = conversationStore.collab.dao.projection(event.realm, event.taskId, event.resultVersion)
        val needsBody = event.deliveryMode == "raw" && existing == null && conversationStore.existsConversation(raw.conversationId)
        val localAttachments = if (needsBody) downloadHandoffAttachmentsBestEffort(
            attachments, raw.conversationId, sourceSlot, entry.connectionGeneration,
        ) else emptyList()
        val media = localAttachments.mapNotNull(::toMessageAttachmentPart)
        if (needsBody && media.size != attachments.size) {
            conversationStore.collab.attachmentFailure(event)
            return ReturnWrite.SKIP
        }
        val parts = buildList {
            (event.summaryText ?: raw.body).takeIf { it.isNotBlank() }?.let { add(UIMessagePart.Text(it)) }
            addAll(media)
        }
        if (entry.connectionGeneration != sourceSlot.connectionGeneration.value) return ReturnWrite.SKIP
        val messageId = returnResultMessageId(if (event.resultVersion == 1) raw.key else "delivery:${event.deliveryId}")
        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = parts,
            annotations = listOf(UIMessageAnnotation.DialogueHostSource(raw.source)),
        ).toMessageNode()
        val result = event.copy(branch = CenterBranch(workItemId = event.aliases.workItemId,
            result = kotlinx.serialization.json.buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive(raw.body)) },
            attachmentRefs = attachments.map { it.relayId }), phase = raw.phase)
        val card = conversationStore.findCrossDeviceCard("collab:${event.realm}:${event.taskId}")
            ?.takeIf { it.first == raw.conversationId }?.second?.terminal(raw.phase)
        val outcome = conversationStore.projectDelivery(target, result, node, card) {
            entry.connectionGeneration == sourceSlot.connectionGeneration.value
        }
        if (outcome == DialogueNodeAppendResult.Rejected) return ReturnWrite.REJECTED
        if (outcome == DialogueNodeAppendResult.Inserted) {
            ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        }
        sourceSlot.receipts.committedRaw(raw.copy(body = event.summaryText ?: raw.body), entry.item.sourceDeviceId, outcome)
        sourceSlot.finishReturnResult(entry, raw.phase)
        return ReturnWrite.COMMITTED
    }

    private suspend fun downloadHandoffAttachmentsBestEffort(
        attachments: List<HandoffAttachmentRef>,
        destination: Uuid,
        slot: MacGatewayRepository,
        generation: Long,
    ): List<LocalContinuityAttachment> {
        if (attachments.isEmpty()) return emptyList()
        val downloaded = mutableListOf<LocalContinuityAttachment>()
        for (ref in attachments) {
            try {
                val detail = slot.getRelayItem(ref.relayId, expectedGeneration = generation)
                val b64 = detail.dataBase64?.takeIf { it.isNotBlank() } ?: continue
                val bytes = withContext(Dispatchers.IO) { RelayContract.decodeBase64Capped(b64) }
                val mime = detail.mimeType.ifBlank { ref.mimeType }.ifBlank { "application/octet-stream" }
                val safeName = SafeMediaSourceResolver.ensureExtension(
                    SafeMediaSourceResolver.sanitizeDisplayName(ref.name.orEmpty()),
                    mime,
                )
                val saved = withContext(Dispatchers.IO) {
                    val dir = filesManager.getChatMediaDir(destination)
                    val fileId = UUID.nameUUIDFromBytes(ref.relayId.toByteArray(Charsets.UTF_8))
                    val dest = File(dir, "${fileId}_$safeName")
                    if (dest.isFile) return@withContext dest
                    val staged = File.createTempFile("xdev-file-", ".tmp", dir)
                    try {
                        staged.writeBytes(bytes)
                        filesManager.publishChatMediaFile(staged, dest)
                        dest
                    } finally {
                        staged.delete()
                    }
                }
                downloaded += LocalContinuityAttachment(
                    name = safeName,
                    mimeType = mime,
                    localPath = Uri.fromFile(saved).toString(),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Spec §1.1 #2: single attachment failure must not block text handoff.
                Log.w(TAG, "Skipping handoff attachment (${error.javaClass.simpleName})")
            }
        }
        return downloaded
    }

    companion object {
        private const val TAG = "CrossDeviceHandoff"
        internal val DEFAULT_RETURN_RETRY_DELAYS_MS: List<Long> = listOf(2_000L, 6_000L, 15_000L)
        internal const val DEFAULT_POST_GENERATION_REVEAL_GRACE_MS: Long = 80L

        internal fun roundtripIncomingMessageId(roundtripKey: String): Uuid =
            Uuid.parse(UUID.nameUUIDFromBytes("roundtrip-in:$roundtripKey".toByteArray(Charsets.UTF_8)).toString())

        internal fun returnResultMessageId(returnKey: String): Uuid =
            Uuid.parse(UUID.nameUUIDFromBytes("handoff-return:$returnKey".toByteArray(Charsets.UTF_8)).toString())

        internal fun extractIncomingRoundtripMessageText(item: ConversationHandoffItem): String =
            item.resolvedMessages()
                .lastOrNull { it.role.equals("user", ignoreCase = true) && it.text.isNotBlank() }
                ?.text
                ?.trim()
                ?: item.pendingTask?.trim()?.takeIf { it.isNotEmpty() }
                ?: item.summary.trim()

        internal fun buildReturnResultRequest(
            record: PendingRoundtripReply,
            sourceDeviceName: String,
            attachments: List<HandoffAttachmentRef> = emptyList(),
        ): ConversationHandoffCreateRequest {
            val deviceName = sourceDeviceName.trim().ifEmpty { "Android" }
            val text = record.replyText?.trim().orEmpty()
            val chunkSize = CrossDeviceUnifiedContract.MAX_HANDOFF_MESSAGE_CHARS
            val chunks = if (text.isEmpty()) {
                if (attachments.isNotEmpty()) {
                    listOf(HandoffMessageItem(role = "assistant", text = "", attachments = attachments))
                } else {
                    listOf(HandoffMessageItem(role = "assistant", text = "${deviceName}已回复"))
                }
            } else {
                text.chunked(chunkSize).mapIndexed { index, chunk ->
                    HandoffMessageItem(
                        role = "assistant",
                        text = chunk,
                        attachments = if (index == 0) attachments else emptyList(),
                    )
                }
            }
            val summary = text.ifBlank { "${deviceName}已回复" }
                .take(CrossDeviceUnifiedContract.MAX_HANDOFF_SUMMARY_CHARS)
            return ConversationHandoffCreateRequest(
                kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                taskId = record.deliveryId?.let { record.roundtripId },
                deliveryId = record.deliveryId,
                eventId = record.deliveryId?.let { "return:$it" },
                messageKind = record.deliveryId?.let { "raw_result" },
                phase = record.deliveryId?.let { record.resultPhase },
                roundtripId = record.roundtripId,
                autoReturn = false,
                conversationId = record.conversationId,
                sourceConversationId = record.conversationId,
                targetConversationId = record.sourceConversationId,
                sourceDeviceName = deviceName,
                host = CrossDeviceWave2Contract.HANDOFF_HOST_LOCAL,
                title = "回复",
                summary = summary,
                messages = chunks,
                targetDeviceId = record.sourceDeviceId,
            )
        }

        private fun guessMimeFromExtension(ext: String): String = when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "txt", "md" -> "text/plain"
            else -> "application/octet-stream"
        }

        internal fun ConversationHandoffItem.rawReturn(destination: Uuid): DeviceReceipt? {
            // Legacy return_result has no status. Explicit progress must never reserve a result ID.
            val failed = when ((status ?: phase)?.trim()?.lowercase()) {
                null, "", "ok", "completed", "success" -> false
                "failed", "error", "cancelled" -> true
                else -> return null
            }
            val source = sourceLabel()
            val body = buildReturnResultBody(this, source)
            if (body.isBlank() && resolvedMessages().none { it.attachments.isNotEmpty() }) return null
            return DeviceReceipt(destination, roundtripKey(), source, body, failed, phase = (status ?: phase).resultPhase())
        }

        internal fun buildReturnResultBody(item: ConversationHandoffItem, sourceLabel: String): String {
            val text = item.resolvedMessages().mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
                .joinToString("\n\n").ifBlank { item.summary }.receiptProse()
            return text ?: when ((item.status ?: item.phase)?.trim()?.lowercase()) {
                "failed", "error" -> "${sourceLabel}未能完成操作"
                "cancelled" -> "${sourceLabel}已取消操作"
                else -> ""
            }
        }

        private fun toMessageAttachmentPart(att: LocalContinuityAttachment): UIMessagePart? {
            val uri = att.localPath.trim().takeIf { it.isNotEmpty() } ?: return null
            val mime = att.mimeType.ifBlank { "application/octet-stream" }
            val name = att.name.ifBlank { "附件" }
            return when {
                mime.startsWith("image/", ignoreCase = true) -> UIMessagePart.Image(url = uri)
                mime.startsWith("video/", ignoreCase = true) -> UIMessagePart.Video(url = uri, mime = mime)
                mime.startsWith("audio/", ignoreCase = true) -> UIMessagePart.Audio(url = uri, fileName = name, mime = mime)
                else -> UIMessagePart.Document(url = uri, fileName = name, mime = mime)
            }
        }
    }
}
