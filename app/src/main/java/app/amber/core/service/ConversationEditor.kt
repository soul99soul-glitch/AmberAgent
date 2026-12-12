package app.amber.core.service

import android.content.Context
import androidx.core.net.toUri
import app.amber.agent.R
import app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEmptyInputMessage
import app.amber.core.automation.localImageFile
import app.amber.core.automation.processCaptureFile
import app.amber.core.context.ConversationContextRepository
import app.amber.core.files.FilesManager
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.sync.core.SyncRestoreWriteEpoch
import app.amber.core.sync.core.SyncRestoreWriteGate
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/** User edits and forks, with conversation persistence delegated to its single owner. */
class ConversationEditor(
    private val context: Context,
    private val conversationStore: ConversationStore,
    private val contextRepository: ConversationContextRepository,
    private val userInputPreprocessor: UserInputPreprocessor,
    private val filesManager: FilesManager,
    private val restoreWriteGate: SyncRestoreWriteGate? = null,
) {
    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>,
    ): Boolean = withMessageEdit(conversationId) restore@{
        if (parts.isEmptyInputMessage()) return@restore false
        val processedParts = userInputPreprocessor.process(parts)
        val conflictReason = blockedReason(
            conversationStore.session(conversationId).isGenerating,
            context.getString(R.string.chat_page_edit_generating),
        )
        if (conflictReason != null) {
            conversationStore.addError(
                IllegalStateException(conflictReason),
                conversationId = conversationId,
                title = context.getString(R.string.error_title_operation),
            )
            return@restore false
        }
        val currentConversation = conversationStore.ensureFullConversationLoaded(conversationId)
        val updatedConversation = currentConversation.withEditedUserVariant(messageId, processedParts)
        if (updatedConversation === currentConversation) return@restore false
        contextRepository.invalidateCompacts(conversationId, "message_edited")
        conversationStore.saveMessageEdit(currentConversation, updatedConversation)
        true
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation = withCapturedRestoreWriteContext {
        val expectedRestoreEpoch = coroutineContext[SyncRestoreWriteEpoch]?.value
        val currentConversation = conversationStore.ensureFullConversationLoaded(conversationId)
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }.takeIf { it >= 0 } ?: throw NoSuchElementException("Message not found")

        val copiedFiles = mutableListOf<android.net.Uri>()
        val forkedId = Uuid.random()
        val forked = try {
            val sourceNodes = currentConversation.messageNodes.take(targetNodeIndex + 1)
            val targets = indexForkTargets(sourceNodes, conversationId.toString())
            val copiedNodes = sourceNodes.map { sourceNode ->
                sourceNode.copy(
                    id = Uuid.random(),
                    messages = sourceNode.messages.map { sourceMessage ->
                        sourceMessage.copy(
                            parts = sourceMessage.parts.map { part -> part.copyWithForkedFileUrl(copiedFiles) },
                            originRef = null,
                            originGatewayId = null,
                            hasProactiveSignal = false,
                            replyTo = sourceMessage.replyTo?.forFork(forkedId, targets),
                            reactions = emptyMap(),
                        )
                    },
                )
            }
            Conversation(
                id = forkedId,
                assistantId = currentConversation.assistantId,
                messageNodes = copiedNodes,
            ).also { check(conversationStore.saveConversation(it.id, it)) { "分支未保存" } }
        } catch (error: Exception) {
            withContext(NonCancellable) {
                // A cancelled save may already have committed. Only reclaim an
                // aborted fork whose files have no persisted conversation owner.
                if (!conversationStore.existsConversation(forkedId)) {
                    // appScope cleanup does not inherit the fork epoch. A restore may
                    // already have adopted this unfinished fork's copied files.
                    filesManager.deleteChatFiles(copiedFiles, expectedRestoreEpoch).join()
                }
            }
            throw error
        }
        contextRepository.copyValidCompactsToConversation(
            sourceConversationId = conversationId,
            targetConversation = forked,
            reason = "conversation_forked_compacts_copied",
        )
        forked
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        withMessageEdit(conversationId) restore@{
            val session = conversationStore.session(conversationId)
            // Minor-1: 生成中切换 user variant 与生成写竞争（saveConversation 可能
            // 覆盖流式写入的下游分支）。与 editMessage 的权威守卫一致：明确提示并
            // 拒绝，不打断当前生成，也不做任何写操作。
            val conflictReason = blockedReason(session.isGenerating, context.getString(R.string.chat_page_edit_generating))
            if (conflictReason != null) {
                conversationStore.addError(
                    IllegalStateException(conflictReason),
                    conversationId = conversationId,
                    title = context.getString(R.string.error_title_operation),
                )
                return@restore
            }

            val currentConversation = conversationStore.ensureFullConversationLoaded(conversationId)
            // P8-02: 切换 variant 后，下游可见分支同步切换（截断到被切换节点，
            // 与新 variant 上下文保持一致）。
            val updatedConversation = currentConversation.withSelectedVariant(nodeId, selectIndex)
            if (updatedConversation === currentConversation) return@restore

            contextRepository.invalidateCompacts(conversationId, "message_branch_changed")
            conversationStore.saveMessageEdit(currentConversation, updatedConversation)
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        withMessageEdit(conversationId) restore@{
            val currentConversation = conversationStore.ensureFullConversationLoaded(conversationId)
            val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)

            if (updatedConversation == null) {
                if (failIfMissing) {
                    throw NoSuchElementException("Message not found")
                }
                return@restore
            }

            contextRepository.invalidateCompacts(conversationId, "message_deleted")
            conversationStore.saveMessageEdit(currentConversation, updatedConversation)
            val retainedFiles = conversationStore.getConversationFlow(conversationId).value.files.toHashSet()
            withEditorWrite {
                filesManager.deleteChatImageFiles(
                    conversationId,
                    currentConversation.files.filterNot(retainedFiles::contains),
                )
            }
        }
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val nodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { message -> message.id == messageId }
        }.takeIf { it >= 0 } ?: return null
        val targetNode = conversation.messageNodes[nodeIndex]
        val deletedMessage = targetNode.messages.first { it.id == messageId }
        val localRef = MessageOriginRef(conversation.id.toString(), LOCAL_ORIGIN_LEDGER_ID, messageId.toString())
        val remainingMessages = targetNode.messages.filterNot { message -> message.id == messageId }
        val nextNodes = conversation.messageNodes.toMutableList()

        if (remainingMessages.isEmpty()) {
            nextNodes.removeAt(nodeIndex)
        } else {
            nextNodes[nodeIndex] = targetNode.copy(
                messages = remainingMessages,
                selectIndex = targetNode.selectIndex.coerceAtMost(remainingMessages.lastIndex),
            )
        }
        // The source and cached previews (including unselected variants) leave Room in one save.
        val redactedNodes = nextNodes.map { node ->
            val messages = node.messages.map redact@{ message ->
                val reply = message.replyTo ?: return@redact message
                val ref = reply.toOriginRef()
                val matchesCloud = ref == deletedMessage.originRef &&
                    (reply.targetGatewayId == null || deletedMessage.originGatewayId == null ||
                        reply.targetGatewayId == deletedMessage.originGatewayId)
                if (ref == localRef || matchesCloud) message.copy(replyTo = reply.asUnavailable()) else message
            }
            if (messages == node.messages) node else node.copy(messages = messages)
        }
        return conversation.copy(messageNodes = redactedNodes)
    }

    private fun indexForkTargets(
        nodes: List<MessageNode>,
        conversationId: String,
    ): Map<MessageOriginRef, List<UIMessage>> {
        val targets = mutableMapOf<MessageOriginRef, MutableList<UIMessage>>()
        for (node in nodes) {
            for (message in node.messages) {
                val localRef = MessageOriginRef(conversationId, LOCAL_ORIGIN_LEDGER_ID, message.id.toString())
                targets.getOrPut(localRef) { mutableListOf() }.add(message)
                val origin = message.originRef ?: continue
                if (origin.isValid() && !origin.isLocalLedger() && origin.conversationId == conversationId) {
                    targets.getOrPut(origin) { mutableListOf() }.add(message)
                }
            }
        }
        return targets
    }

    private fun MessageReplyTo.forFork(forkId: Uuid, targets: Map<MessageOriginRef, List<UIMessage>>): MessageReplyTo {
        val target = targets[toOriginRef()].orEmpty().singleOrNull {
            originLedgerId == LOCAL_ORIGIN_LEDGER_ID || it.originGatewayId == targetGatewayId
        }
        val available = !unavailable && target != null
        return copy(
            conversationId = forkId.toString(),
            originLedgerId = LOCAL_ORIGIN_LEDGER_ID,
            eventId = target?.id?.toString().orEmpty(),
            targetGatewayId = null,
            preview = if (available) preview else "",
            unavailable = !available,
        )
    }

    private suspend fun UIMessagePart.copyWithForkedFileUrl(copiedFiles: MutableList<android.net.Uri>): UIMessagePart {
        if (this is UIMessagePart.Tool) {
            val capture = processCaptureFile(toolName, output)
            return copy(output = output.map { part ->
                if (capture != null && part is UIMessagePart.Image && part.url.localImageFile() == capture) part
                else part.copyWithForkedFileUrl(copiedFiles)
            })
        }
        val sourceUrl = when (this) {
            is UIMessagePart.Image -> url
            is UIMessagePart.Document -> url
            is UIMessagePart.Video -> url
            is UIMessagePart.Audio -> url
            else -> return this
        }
        if (!sourceUrl.startsWith("file:")) return this
        val copiedUrl = filesManager.createChatFilesByContents(listOf(sourceUrl.toUri()))
            .firstOrNull()
            ?.toString()
            ?: error("Failed to copy attachment for fork: $sourceUrl")
        copiedFiles.add(copiedUrl.toUri())

        return when (this) {
            is UIMessagePart.Image -> copy(url = copiedUrl)
            is UIMessagePart.Document -> copy(url = copiedUrl)
            is UIMessagePart.Video -> copy(url = copiedUrl)
            is UIMessagePart.Audio -> copy(url = copiedUrl)
        }
    }

    // Compact invalidation and saving each take the restore gate. Serialize edits outside both.
    private suspend fun <T> withMessageEdit(id: Uuid, block: suspend () -> T): T =
        withCapturedRestoreWriteContext { conversationStore.session(id).messageEditMutex.withLock { block() } }

    private suspend fun <T> withCapturedRestoreWriteContext(block: suspend () -> T): T {
        val gate = restoreWriteGate ?: return block()
        val epoch = coroutineContext[SyncRestoreWriteEpoch]?.value ?: gate.currentEpoch()
        return withContext(SyncRestoreWriteEpoch(epoch)) { block() }
    }

    private suspend fun <T> withEditorWrite(block: suspend () -> T): T {
        val gate = restoreWriteGate
        return if (gate == null) block() else gate.withCurrentWriterOrCancel(block)
    }
}

/**
 * 生成中的冲突策略 —— 编辑消息（P8-01）与切换 user variant（Minor-1）共用：
 * 生成中拒绝（明确提示，不打断当前生成，不做任何写操作）。返回 null 表示允许，
 * 否则返回给用户的提示文案。ConversationEditor 的命令与 ChatVM 预检共用。
 */
internal fun blockedReason(isGenerating: Boolean, message: String): String? =
    if (isGenerating) message else null
