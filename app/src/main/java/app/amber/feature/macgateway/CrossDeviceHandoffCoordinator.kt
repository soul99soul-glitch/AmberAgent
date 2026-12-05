package app.amber.feature.macgateway

import android.content.Context
import android.net.Uri
import android.util.Log
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.toMessageNode
import app.amber.core.service.ChatService
import app.amber.core.service.ConversationStore
import app.amber.core.utils.ChatSendTransitionTracker
import app.amber.core.files.FilesManager
import app.amber.feature.tools.SafeMediaSourceResolver
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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
) {
    private val started = AtomicBoolean(false)
    private val ingestMutex = Mutex()
    private val activeConversationId = MutableStateFlow<Uuid?>(null)

    fun setActiveConversation(conversationId: Uuid) {
        activeConversationId.value = conversationId
    }

    fun resolveTargetConversationId(): Uuid =
        activeConversationId.value ?: Uuid.parse(mainSessionStore.localMainConversationId())

    fun start() {
        if (!started.compareAndSet(false, true)) return

        // Auto-ingest incoming explicit handoffs whenever the app is foregrounded, regardless of
        // whether the user is currently on the chat screen, settings, search, or returning from background.
        appScope.launch {
            combine(
                macGatewayRepository.foregroundState,
                macGatewayRepository.crossDeviceHandoffs,
            ) { foreground, handoffs -> foreground to handoffs }
                .collect { (foreground, handoffs) ->
                    if (!foreground || handoffs.isEmpty()) return@collect
                    handoffs.forEach { entry ->
                        if (entry.item.isExpiredAt(nowMs())) return@forEach
                        runCatching {
                            continueHandoffInConversation(resolveTargetConversationId(), entry)
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            Log.w(TAG, "Auto-ingest handoff failed for id=${entry.item.id}", error)
                        }
                    }
                }
        }

        // Auto-materialize incoming `kind="return_result"` handoffs as normal attributed assistant
        // messages in their originating conversation.
        appScope.launch {
            macGatewayRepository.incomingReturnResultHandoffs.collect { entries ->
                if (entries.isEmpty()) return@collect
                entries.forEach { entry ->
                    runCatching {
                        applyReturnResultHandoff(entry)
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        Log.w(TAG, "Failed to apply return_result handoff id=${entry.item.id}", error)
                    }
                }
            }
        }
    }

    /**
     * Continues an explicit incoming [entry] in-place inside [conversationId] without creating a
     * new conversation or copying source history bubbles.
     *
     * Ordering (Phase 2 §1.3 + Spec §1.1):
     * 1. Validate handoff & switch back to local dialogue if needed.
     * 2. Download referenced attachments (single attachment failure degrades cleanly without blocking).
     * 3. Persist the single-line source marker card, active continuity record, and origin pointer.
     * 4. Dismiss the cloud handoff item.
     * 5. Trigger one tool-free Agent opening reply (idempotent per continuityId).
     */
    suspend fun continueHandoffInConversation(
        conversationId: Uuid,
        entry: CrossDeviceHandoffEntry,
    ): Boolean = ingestMutex.withLock {
        val item = entry.item
        val continuityId = CrossDeviceContinuityRecord.handoffContinuityId(item.id)
        val existingRecord = CrossDeviceContinuityStore.activeRecord(context, conversationId.toString())
        if (existingRecord?.resolvedContinuityId() == continuityId) {
            macGatewayRepository.dismissHandoff(entry)
            return@withLock true
        }
        if (!macGatewayRepository.prepareHandoffContinuation(entry)) {
            return@withLock false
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
        conversationStore.ensureInitialized(conversationId)
        conversationStore.upsertCrossDeviceCard(conversationId, sourceCard)

        val record = CrossDeviceContinuityRecord.fromHandoff(
            item = item,
            localAttachments = localAttachments,
            nowMs = acceptedAt,
        )
        CrossDeviceContinuityStore.recordForConversation(
            context = context,
            conversationId = conversationId.toString(),
            record = record,
        )

        val sourceLabel = item.sourceLabel()
        if (item.sourceDeviceId.isNotBlank()) {
            HandoffOriginStore.record(
                context = context,
                conversationId = conversationId.toString(),
                pointer = HandoffOriginPointer(
                    sourceDeviceId = item.sourceDeviceId,
                    sourceDeviceName = sourceLabel,
                    sourceConversationId = item.sourceConversationId ?: item.conversationId,
                    createdAtMs = acceptedAt,
                    importedThroughMessageId = deterministicCardNodeId(sourceCard.cardId).toString(),
                ),
            )
        }

        macGatewayRepository.dismissHandoff(entry)
        chatServiceProvider().triggerHandoffAutoGreet(
            conversationId = conversationId,
            continuityId = continuityId,
            sourceDeviceName = sourceLabel,
        )
        true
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
        conversationStore.ensureInitialized(conversationId)
        conversationStore.upsertCrossDeviceCard(conversationId, sourceCard)

        CrossDeviceContinuityStore.recordForConversation(
            context = context,
            conversationId = conversationId.toString(),
            record = CrossDeviceContinuityRecord.fromCheckpoint(checkpoint, nowMs = acceptedAt),
        )

        val sourceLabel = checkpoint.sourceLabel()
        if (checkpoint.deviceId.isNotBlank()) {
            HandoffOriginStore.record(
                context = context,
                conversationId = conversationId.toString(),
                pointer = HandoffOriginPointer(
                    sourceDeviceId = checkpoint.deviceId,
                    sourceDeviceName = sourceLabel,
                    sourceConversationId = checkpoint.conversationId,
                    createdAtMs = acceptedAt,
                    importedThroughMessageId = deterministicCardNodeId(sourceCard.cardId).toString(),
                ),
            )
        }

        chatServiceProvider().triggerHandoffAutoGreet(
            conversationId = conversationId,
            continuityId = continuityId,
            sourceDeviceName = sourceLabel,
        )
        true
    }

    /**
     * Lands an incoming `kind="return_result"` handoff directly into its original conversation as
     * a normal attributed assistant message (Spec §5.2 & User Decision #3 — no result card wrapper,
     * no local LLM rewriting).
     */
    suspend fun applyReturnResultHandoff(entry: CrossDeviceHandoffEntry): Boolean = ingestMutex.withLock {
        val item = entry.item
        val sourceSlot = macGatewayRepository.slot(entry.slotRole)
        val destinationId = item.returnDestination(sourceSlot.state.value.connection?.deviceId) ?: return@withLock false
        if (!conversationStore.existsConversation(destinationId)) return@withLock false

        val localAttachments = downloadHandoffAttachmentsBestEffort(
            attachments = item.resolvedMessages().flatMap { it.attachments }.distinctBy { it.relayId },
            destination = destinationId,
            slot = sourceSlot,
            generation = entry.connectionGeneration,
        )
        val attachmentParts = localAttachments.mapNotNull(::toMessageAttachmentPart)
        val sourceLabel = item.sourceLabel()
        val body = buildReturnResultBody(item, sourceLabel)

        val messageId = Uuid.parse(
            UUID.nameUUIDFromBytes("handoff-return:${item.id}".toByteArray(Charsets.UTF_8)).toString(),
        )
        val parts = buildList {
            if (body.isNotBlank()) add(UIMessagePart.Text(body))
            addAll(attachmentParts)
        }.ifEmpty { listOf(UIMessagePart.Text("${sourceLabel}已返回处理结果")) }

        val node = UIMessage(
            id = messageId,
            role = MessageRole.ASSISTANT,
            parts = parts,
            annotations = listOf(UIMessageAnnotation.DialogueHostSource(sourceLabel)),
        ).toMessageNode()
        val inserted = conversationStore.appendCloudDialogueNode(
            conversationId = destinationId,
            node = node,
        )
        if (inserted) {
            ChatSendTransitionTracker.markLiveAssistantArrival(messageId.toString())
        }
        macGatewayRepository.dismissHandoff(entry)
        true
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
                Log.w(TAG, "Skipping handoff attachment relayId=${ref.relayId}", error)
            }
        }
        return downloaded
    }

    companion object {
        private const val TAG = "CrossDeviceHandoff"

        internal fun deterministicCardNodeId(cardId: String): Uuid =
            Uuid.parse(UUID.nameUUIDFromBytes("crossDeviceCard:$cardId".toByteArray(Charsets.UTF_8)).toString())

        internal fun buildReturnResultBody(item: ConversationHandoffItem, sourceLabel: String): String {
            val msgs = item.resolvedMessages()
            val tailText = msgs.mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
                .joinToString("\n\n")
                .trim()
            val summary = item.summary.trim()
            return when {
                tailText.isNotEmpty() -> tailText
                summary.isNotEmpty() -> summary
                else -> "${sourceLabel}已返回处理结果"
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
