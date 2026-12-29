package app.amber.feature.macgateway

import androidx.room.withTransaction
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.data.db.CollabAlias
import app.amber.agent.data.db.CollabProjection
import app.amber.agent.data.db.CollabReceipt
import app.amber.ai.ui.UIMessage
import app.amber.core.service.DialogueNodeAppendResult
import app.amber.core.utils.JsonInstant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.encodeToString

/** The authenticated slot supplies these values independently of the incoming envelope. */
internal data class CollabTarget(val realm: String, val device: String, val peer: String, val conversation: String)

internal class CollabLedger(internal val db: AppDatabase) {
    val dao = db.collabDao()

    private fun CollabEnvelope.receipt(status: String, now: Long, ref: String? = resultRef) = CollabReceipt(
        realm, eventId, taskId, resultVersion, revision, messageKind, scope, executor,
        origin.conversationId, origin.anchorMessageId, deliveryId, ref, status, null, now, now,
    )

    private suspend fun bind(event: CollabEnvelope, now: Long): Boolean {
        val additions = mutableListOf<CollabAlias>()
        for ((type, value) in event.aliases.keys()) {
            val old = dao.alias(event.realm, type, value)
            if (old == null) {
                additions += CollabAlias(event.realm, type, value, event.taskId, event.origin.deviceId,
                    event.origin.conversationId, event.origin.anchorMessageId, false, now, now)
            } else if (old.conflict_flag || old.task_id != event.taskId || old.origin_device_id != event.origin.deviceId ||
                old.target_conversation_id != event.origin.conversationId ||
                old.anchor_message_id != null && event.origin.anchorMessageId != null &&
                old.anchor_message_id != event.origin.anchorMessageId
            ) {
                if (!old.conflict_flag) dao.update(old.copy(conflict_flag = true, updated_at_ms = now))
                return false
            }
        }
        additions.forEach { dao.insert(it) }
        return true
    }

    // Keep the original request separate from the immutable routing envelope. A timeout must never start a second transport.
    suspend fun register(start: CollabEnvelope, negotiated: Boolean, request: String? = null): CollabEnvelope = db.withTransaction {
        val previous = dao.receipt(start.realm, start.eventId)
        if (previous != null) {
            val saved = decodeStart(previous)
            check(saved.matches(start.copy(deliveryMode = saved.deliveryMode)) && previous.status in setOf("processing", "received")) { "任务已提交或目标不匹配" }
            return@withTransaction saved
        }
        val now = System.currentTimeMillis()
        val locked = start.copy(state = if (negotiated) "waiting" else "legacy")
        if (!bind(start, now)) return@withTransaction null
        dao.insert(start.receipt(if (negotiated) "processing" else "received", now, MacGatewayWireJson.encodeToString(locked)))
        if (!request.isNullOrBlank()) dao.insert(start.copy(eventId = "request:${start.taskId}",
            messageKind = "control").receipt("completed", now, request))
        locked
    } ?: error("协作任务标识冲突")

    private fun decodeStart(row: CollabReceipt) = MacGatewayJson.decodeFromString<CollabEnvelope>(checkNotNull(row.payload_ref))
    suspend fun start(realm: String, task: String) = dao.receipt(realm, "execute:$task")
        ?.takeIf { it.message_kind == "execute" && it.payload_ref?.startsWith("{") == true }?.let(::decodeStart)
    suspend fun waiting(device: String) = dao.pending().map(::decodeStart).filter { it.owner == device }

    suspend fun waiting(device: String, task: String): CollabEnvelope? =
        dao.receipt("cloud", "execute:$task")?.takeIf { it.status == "processing" }
            ?.let(::decodeStart)?.takeIf { it.owner == device && it.state == "waiting" }

    suspend fun reject(start: CollabEnvelope, code: String) = db.withTransaction {
        val key = "execute:${start.taskId}"
        val row = dao.receipt(start.realm, key) ?: return@withTransaction
        if (row.message_kind == "execute" && row.payload_ref?.startsWith("{") == true &&
            row.status in setOf("processing", "received") && row.source_device_id == start.executor &&
            row.target_conversation_id == start.origin.conversationId && decodeStart(row).owner == start.owner
        ) dao.update(row.copy(status = "rejected", error_code = code, updated_at_ms = System.currentTimeMillis()))
    }

    suspend fun unsupported(event: CollabEnvelope): Boolean = db.withTransaction {
        val existing = dao.receipt(event.realm, event.eventId)
        if (existing == null) {
            dao.insert(event.receipt("rejected", System.currentTimeMillis(), MacGatewayWireJson.encodeToString(event))
                .copy(error_code = "unsupported_version"))
        }
        reject(event, "unsupported_version")
        existing == null || existing.status == "processing"
    }

    suspend fun settledPhase(realm: String, task: String): String? {
        val row = dao.latest(realm, task) ?: return null
        if (row.state !in setOf("projected", "acked")) return null
        return dao.resultError(realm, task, row.result_version) ?: "completed"
    }

    // A deleted destination cannot authorize a summary claim or a visible projection.
    suspend fun orphanUnclaimedSummary(event: CollabEnvelope) = db.withTransaction {
        val id = checkNotNull(event.deliveryId)
        val raw = checkNotNull(event.result)
        val start = checkNotNull(start(event.realm, event.taskId))
        check(event.matches(start) && event.deliveryMode == "summary" && start.state == "waiting" &&
            event.resultVersion == start.resultVersion && !event.committed)
        if (dao.latest(event.realm, event.taskId) != null) return@withTransaction
        val now = System.currentTimeMillis()
        val origin = event.origin
        val branch = CenterBranch(callId = event.aliases.callId, workItemId = event.aliases.workItemId, result = raw)
        dao.insert(CollabProjection(event.realm, event.taskId, event.resultVersion, id, event.owner,
            origin.deviceId, origin.originLedgerId, origin.conversationId, origin.anchorMessageId, "summary",
            event.claimEpoch, null, "orphaned", MacGatewayWireJson.encodeToString(branch),
            null, null, null, null, null, null, now, now))
        val execute = checkNotNull(dao.receipt(event.realm, start.eventId))
        dao.update(execute.copy(status = "orphaned", updated_at_ms = now))
    }

    // "received" reserves the Room identity before the pending preference is published. If
    // interrupted there, redelivery can finish the reservation instead of dismissing the task.
    suspend fun rememberIncoming(
        record: PendingRoundtripReply, realm: String, reserving: Boolean = false, backfill: Boolean = false,
    ): Boolean = db.withTransaction {
        if (record.sourceDeviceId.isBlank() || record.sourceConversationId.isBlank() ||
            record.roundtripId.isBlank() || record.pairingDeviceId.isBlank()) return@withTransaction false
        val anchor = CrossDeviceHandoffCoordinator.roundtripIncomingMessageId(record.roundtripId).toString()
        if (anchor != record.anchorMessageId || db.messageNodeDao().getConversationIdOfNode(anchor) != record.conversationId)
            return@withTransaction false
        val event = CollabEnvelope(record.roundtripId, record.executeEventId ?: "incoming:${record.roundtripId}",
            CollabOrigin(record.sourceDeviceId, record.sourceConversationId), record.pairingDeviceId,
            CollabAliases(roundtripId = record.roundtripId, handoffId = record.handoffId), realm,
            deliveryId = record.deliveryId)
        val now = if (backfill) record.updatedAtMs.takeIf { it > 0 } ?: record.createdAtMs else System.currentTimeMillis()
        val created = record.createdAtMs.takeIf { it > 0 } ?: now
        val old = dao.receipt(realm, event.eventId)
        if (old != null && (old.task_id != record.roundtripId || old.source_device_id != record.sourceDeviceId ||
            old.message_kind != "execute" || old.scope != "collaboration" || old.payload_ref != anchor ||
            old.target_conversation_id != record.sourceConversationId || old.delivery_id != record.deliveryId ||
            old.status !in setOf("received", "completed") || old.error_code != null ||
            reserving && old.status == "completed")) return@withTransaction false
        if (!record.isTerminal()) {
            val node = db.messageNodeDao().getNodesMentioningId(record.conversationId, "\"$anchor\"")
                .firstOrNull { it.id == anchor } ?: return@withTransaction false
            val message = JsonInstant.decodeFromString<List<UIMessage>>(node.messages).getOrNull(node.selectIndex)
            if (message?.id.toString() != anchor || message?.role != app.amber.ai.core.MessageRole.USER)
                return@withTransaction false
        }
        if (!bind(event, now)) return@withTransaction false
        if (old == null) {
            val status = if (reserving) "received" else "completed"
            dao.insert(event.receipt(status, now, anchor).copy(source_device_id = record.sourceDeviceId, created_at_ms = created))
        } else if (!reserving && old.status == "received") {
            dao.update(old.copy(status = "completed", updated_at_ms = now))
        }
        val view = dao.views(realm, record.pairingDeviceId).firstOrNull { it.task_id == record.roundtripId }
        if (view == null) dao.save(app.amber.agent.data.db.CollabViewState(
            realm, record.pairingDeviceId, record.roundtripId, !backfill, null, null, now))
        val key = "incoming-detail:${record.roundtripId}"
        val prior = dao.receipt(realm, key)
        if (prior == null || record.isTerminal() && prior.message_kind == "control" && prior.task_id == record.roundtripId) {
            val node = db.messageNodeDao().getNodesMentioningId(record.conversationId, "\"$anchor\"").firstOrNull()
            val request = node?.let { JsonInstant.decodeFromString<List<UIMessage>>(it.messages) }
                ?.firstOrNull { it.id.toString() == anchor }?.toText()
            val detail = CenterBranch(request = request?.let { kotlinx.serialization.json.JsonPrimitive(it) },
                terminalPhase = record.resultPhase.takeIf { record.isTerminal() && record.replyText == null },
                result = record.replyText?.let { kotlinx.serialization.json.buildJsonObject {
                    put("text", kotlinx.serialization.json.JsonPrimitive(it))
                } })
            val receipt = event.copy(eventId = key, messageKind = "control")
                .receipt("completed", now, MacGatewayWireJson.encodeToString(detail))
                .copy(source_device_id = record.sourceDeviceId, created_at_ms = created, error_code = record.resultPhase.takeUnless { it == "completed" })
            if (prior == null) dao.insert(receipt)
            else if (prior.payload_ref != receipt.payload_ref || prior.error_code != receipt.error_code) dao.update(receipt.copy(created_at_ms = prior.created_at_ms))
        }
        true
    }

    suspend fun reconcile(
        connection: MacGatewayConnection, history: List<PendingRoundtripReply>,
        composer: List<Pair<CollabEnvelope, String>>,
    ) {
        history.filter { it.pairingDeviceId == connection.deviceId && it.endpointRole == "cloud" }
            .chunked(32).forEach { batch ->
                db.withTransaction { batch.forEach { rememberIncoming(it, connection.collabRealm, backfill = true) } }
            }
        composer.chunked(32).forEach { batch ->
            db.withTransaction {
                for ((event, visible) in batch) {
                    val conversation = event.origin.conversationId
                    if (start(event.realm, event.taskId) != null) continue
                    val message = findRecordedMessage(conversation, visible) ?: continue
                    val created = message.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                    val first = dao.latest(event.realm, event.taskId) == null
                    val outcome = project(CollabTarget(connection.collabRealm, connection.deviceId, event.executor, conversation),
                        event.copy(committedAtMs = event.committedAtMs ?: created), visible, null) { check(!it) }
                    if (first && outcome == DialogueNodeAppendResult.AlreadyPresent &&
                        dao.latest(event.realm, event.taskId)?.visible_message_id == visible) {
                        val view = dao.views(event.realm, connection.deviceId).firstOrNull { it.task_id == event.taskId }
                        if (view != null) dao.save(view.copy(unread = false, updated_at_ms = created))
                    }
                }
            }
        }
    }

    suspend fun acceptProgress(task: CrossDeviceTask): Boolean = db.withTransaction {
        val snap = task.snapshot
        val registered = start("cloud", task.id)
        if (registered == null) return@withTransaction dao.latest("cloud", task.id) == null
        if (registered.owner != snap.originDeviceId || registered.origin.conversationId != task.conversationId ||
            registered.executor != task.targetDeviceId || dao.latest("cloud", task.id) != null) return@withTransaction false
        val last = dao.lastEvent("cloud", task.id, 1)
        if (last != null && last.message_kind == "progress" &&
            (last.revision > snap.revision || last.revision == snap.revision && last.payload_ref != snap.phase ||
                last.payload_ref in setOf("completed", "cancelled", "failed") && !snap.terminal)) return@withTransaction false
        val id = snap.eventId ?: "progress:${task.id}:${snap.revision}"
        val existing = dao.receipt("cloud", id)
        if (existing != null) return@withTransaction existing.task_id == task.id &&
            existing.message_kind == "progress" && existing.revision == snap.revision && existing.payload_ref == snap.phase
        val event = registered.copy(eventId = id, messageKind = "progress", revision = snap.revision,
            aliases = registered.aliases.copy(workItemId = snap.workItemId ?: registered.aliases.workItemId))
        val now = System.currentTimeMillis()
        if (!bind(event, now)) return@withTransaction false
        // SSE and detail may name the same revision differently. Allow the in-memory
        // projection to catch up without appending a second step to the Room timeline.
        if (last?.message_kind == "progress" && last.revision == snap.revision) return@withTransaction true
        dao.insert(event.receipt("completed", now, snap.phase))
        true
    }

    suspend fun attachmentFailure(event: CollabEnvelope) = db.withTransaction {
        val start = dao.receipt(event.realm, "execute:${event.taskId}") ?: return@withTransaction
        if (start.status != "completed") dao.update(start.copy(error_code = "missing_attachment"))
    }

    suspend fun recordedMessage(conversation: String, id: String): Boolean =
        findRecordedMessage(conversation, id) != null

    private suspend fun findRecordedMessage(conversation: String, id: String): UIMessage? =
        db.messageNodeDao().getNodesMentioningId(conversation, "\"$id\"").firstNotNullOfOrNull { node ->
            JsonInstant.decodeFromString<List<UIMessage>>(node.messages).firstOrNull { it.id.toString() == id }
        }

    /** The callback writes through the same Room database, and must not publish UI state or do IO. */
    suspend fun project(
        target: CollabTarget, event: CollabEnvelope, visibleId: String, cardId: String?,
        repairCard: Boolean = false,
        write: suspend (insert: Boolean) -> Unit,
    ): DialogueNodeAppendResult {
        val rejected = DialogueNodeAppendResult.Rejected
        val duplicate = DialogueNodeAppendResult.AlreadyPresent
        if (!event.valid(target.realm, target.device, target.peer, target.conversation)) return rejected
        if (!event.supported) {
            throw UnsupportedDelivery(unsupported(event))
        }
        if (event.messageKind !in setOf("raw_result", "final", "receipt") ||
            event.messageKind == "receipt" && event.deliveryMode != "silent" ||
            event.deliveryMode == "summary" && (event.messageKind != "final" || event.deliveryId == null ||
                event.claimEpoch <= 0 || event.summaryText.isNullOrBlank()) ||
            event.deliveryId != null && (!event.committed || event.deliveryId.isBlank() || event.deliveryId.startsWith("local:"))
        ) return rejected
        return db.withTransaction {
            val now = System.currentTimeMillis()
            val realm = target.realm
            val task = event.taskId
            val version = event.resultVersion
            val id = event.deliveryId ?: "local:${realm.length}:$realm:$task:$version"
            val saved = start(realm, task)
            if (saved != null && (saved.executor != target.peer || saved.owner != target.device ||
                saved.origin.conversationId != target.conversation || saved.deliveryMode != event.deliveryMode ||
                (saved.state == "waiting") != (event.deliveryId != null) ||
                saved.state == "waiting" && !event.matches(saved))
            ) return@withTransaction rejected
            if (event.deliveryMode == "summary") {
                val ref = event.answerRef ?: return@withTransaction rejected
                val proof = dao.receipt(realm, ref)
                if (saved == null || ref != "summary:$id" || proof?.payload_ref != event.summaryText ||
                    proof?.delivery_id != id || proof.task_id != task || proof.result_version != version ||
                    proof.source_device_id != event.owner) return@withTransaction rejected
            }
            val previous = dao.receipt(realm, event.eventId)
            if (previous != null && (previous.task_id != task || previous.result_version != version ||
                previous.source_device_id != target.peer || previous.target_conversation_id != target.conversation ||
                previous.message_kind != event.messageKind || previous.delivery_id != null && previous.delivery_id != id)
            ) return@withTransaction rejected
            val latest = dao.latest(realm, task)
            if (latest != null && (latest.target_conversation_id != target.conversation ||
                latest.owner_device_id != target.device || latest.origin_device_id != event.origin.deviceId ||
                latest.origin_ledger_id != event.origin.originLedgerId ||
                latest.anchor_message_id != null && event.origin.anchorMessageId != null &&
                latest.anchor_message_id != event.origin.anchorMessageId)
            ) return@withTransaction rejected
            val row = dao.projection(realm, task, version)
            if (row != null && (row.delivery_id != id || row.delivery_mode != event.deliveryMode ||
                row.claim_epoch > event.claimEpoch) || row == null && dao.delivery(id) != null
            ) return@withTransaction rejected
            val prior = dao.lastEvent(realm, task, version)
            if (prior != null && prior.source_device_id != target.peer) return@withTransaction rejected
            val owner = db.messageNodeDao().getConversationIdOfNode(visibleId)
            if (owner != null && owner != target.conversation) return@withTransaction rejected
            if (!bind(event, now)) return@withTransaction rejected
            // Replays may repair an existing card, never append or re-announce the answer.
            if (repairCard && cardId != null && row?.state in setOf("projected", "acked") && latest?.result_version == version &&
                db.conversationDao().existsById(target.conversation)) write(false)
            if (previous?.status in setOf("completed", "orphaned")) return@withTransaction duplicate
            val receipt = (previous ?: event.receipt("received", now)).copy(delivery_id = id, updated_at_ms = now)
            val missing = !db.conversationDao().existsById(target.conversation)
            val orphan = missing || latest?.state == "orphaned"
            val terminal = row?.state in setOf("projected", "acked", "orphaned")
            val stale = latest != null && latest.result_version > version
            val visible = event.deliveryMode != "silent"
            var inserted = false
            if (!terminal && !stale) {
                if (!orphan) {
                    inserted = visible && !recordedMessage(target.conversation, visibleId)
                    write(inserted)
                    check(!visible || recordedMessage(target.conversation, visibleId))
                }
                val rawRef = event.branch?.let { MacGatewayWireJson.encodeToString(it) }
                    ?: event.resultRef ?: "message:$visibleId".takeIf { !orphan && visible }
                val projected = CollabProjection(
                    realm, task, version, id, event.owner, event.origin.deviceId, event.origin.originLedgerId,
                    target.conversation, event.origin.anchorMessageId, event.deliveryMode, event.claimEpoch,
                    event.leaseUntilMs, if (orphan) "orphaned" else "projected", rawRef,
                    event.answerRef ?: "message:$visibleId".takeIf { !orphan && event.deliveryMode == "raw" },
                    visibleId.takeIf { visible && !orphan }, cardId.takeUnless { orphan }, event.committedAtMs ?: now,
                    now.takeUnless { orphan }, null, row?.created_at_ms ?: now, now,
                )
                if (row == null) dao.insert(projected) else dao.update(projected)
                val view = dao.views(realm, target.device).firstOrNull { it.task_id == task }
                dao.save(app.amber.agent.data.db.CollabViewState(realm, target.device, task, true,
                    view?.archived_at_ms, view?.last_viewed_at_ms, now))
            }
            val done = receipt.copy(
                error_code = event.phase.takeIf { !terminal && it in setOf("failed", "cancelled") },
                status = if (orphan) "orphaned" else "completed",
                payload_ref = receipt.payload_ref ?: "message:$visibleId".takeIf { inserted })
            if (previous == null) dao.insert(done) else dao.update(done)
            if (saved != null) dao.receipt(realm, saved.eventId)?.let {
                dao.update(it.copy(status = done.status, updated_at_ms = now, error_code = null))
            }
            when {
                inserted -> DialogueNodeAppendResult.Inserted
                !visible && !terminal && !stale && !orphan -> DialogueNodeAppendResult.Silent
                else -> duplicate
            }
        }
    }

    suspend fun acknowledge(id: String, time: Long) = db.withTransaction {
        val row = dao.delivery(id) ?: return@withTransaction
        if (row.state == "projected") dao.update(row.copy(state = "acked", acked_at_ms = time, updated_at_ms = time))
    }
}
