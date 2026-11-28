package app.amber.core.model

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.core.net.toUri
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.InstantSerializer

import java.time.Instant
import kotlin.uuid.Uuid

@Immutable
@Serializable
data class Conversation(
    val id: Uuid = Uuid.random(),
    val assistantId: Uuid,
    val title: String = "",
    val messageNodes: List<MessageNode>,
    val chatSuggestions: List<String> = emptyList(),
    val isPinned: Boolean = false,
    val autoApproveToolCalls: Boolean = false,
    @Serializable(with = InstantSerializer::class)
    val createAt: Instant = Instant.now(),
    @Serializable(with = InstantSerializer::class)
    val updateAt: Instant = Instant.now(),
    @Transient
    val newConversation: Boolean = false,
    @Transient
    val lastMessagePreview: String = "",
    @Transient
    val messageCount: Int = 0,
) {
    val files: List<Uri>
        get() = messageNodes
            .flatMap { node -> node.messages.flatMap { it.parts } }
            .collectAllParts()
            .mapNotNull { it.fileUri() }

    /**
     *  当前选中的 message
     */
    val currentMessages
        get(): List<UIMessage> {
            return messageNodes.mapNotNull { node -> node.messages.getOrNull(node.selectIndex) }
        }

    fun getMessageNodeByMessageId(messageId: Uuid): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.any { it.id == messageId } }
    }

    fun updateCurrentMessages(messages: List<UIMessage>): Conversation {
        val oldNodes = this.messageNodes
        val nodeIndexByMessageId = HashMap<Uuid, Int>(oldNodes.size * 2)
        oldNodes.forEachIndexed { oldIdx, node ->
            node.messages.forEach { msg ->
                nodeIndexByMessageId.putIfAbsent(msg.id, oldIdx)
            }
        }

        // Phase 1: claim existing nodes by stable UIMessage.id first so messages
        // that shift earlier after a retracted draft reuse their own node cleanly
        // instead of colliding into a different-role node at the new index.
        val claimedOldIndices = HashSet<Int>(messages.size)
        val matchedOldIndexByPos = IntArray(messages.size) { -1 }
        messages.forEachIndexed { pos, message ->
            val oldIdx = nodeIndexByMessageId[message.id]
            if (oldIdx != null && claimedOldIndices.add(oldIdx)) {
                matchedOldIndexByPos[pos] = oldIdx
            }
        }

        val newNodes = ArrayList<MessageNode>(messages.size)
        var anyNodeChanged = false

        // Phase 2: build the aligned node list of exact size `messages.size`,
        // trimming any trailing old nodes that no longer exist.
        messages.forEachIndexed { index, message ->
            val matchedOldIdx = matchedOldIndexByPos[index]
            if (matchedOldIdx >= 0) {
                val matchedNode = oldNodes[matchedOldIdx]
                val existingIdx = matchedNode.messages.indexOfFirst { it.id == message.id }
                // Identity short-circuit: preserve the outer MessageNode reference
                // across 33ms streaming flushes when the selected UIMessage is the
                // exact same instance, so @Immutable Compose items skip recomposition.
                if (existingIdx >= 0 &&
                    matchedNode.messages[existingIdx] === message &&
                    matchedNode.selectIndex == existingIdx
                ) {
                    newNodes.add(matchedNode)
                    if (matchedOldIdx != index) {
                        anyNodeChanged = true
                    }
                    return@forEachIndexed
                }

                val newMessages = matchedNode.messages.toMutableList()
                val nextSelectIndex = if (existingIdx >= 0) {
                    newMessages[existingIdx] = message
                    existingIdx
                } else {
                    newMessages.add(message)
                    newMessages.lastIndex
                }
                newNodes.add(
                    matchedNode.copy(
                        messages = newMessages,
                        selectIndex = nextSelectIndex,
                    ),
                )
                anyNodeChanged = true
                return@forEachIndexed
            }

            // Brand-new message.id: only append as a variant when the original node
            // at this exact index was not claimed elsewhere AND has the same role.
            val candidateNode = oldNodes.getOrNull(index)
            if (candidateNode != null &&
                index !in claimedOldIndices &&
                candidateNode.messages.isNotEmpty() &&
                candidateNode.role == message.role
            ) {
                claimedOldIndices.add(index)
                val newMessages = candidateNode.messages + message
                newNodes.add(
                    candidateNode.copy(
                        messages = newMessages,
                        selectIndex = newMessages.lastIndex,
                    ),
                )
            } else {
                newNodes.add(message.toMessageNode())
            }
            anyNodeChanged = true
        }

        if (!anyNodeChanged && newNodes.size == oldNodes.size) {
            return this
        }
        return this.copy(
            messageNodes = newNodes,
        )
    }

    companion object {
        fun ofId(
            id: Uuid,
            assistantId: Uuid = AMBER_AGENT_ID,
            messages: List<MessageNode> = emptyList(),
            newConversation: Boolean = false
        ) = Conversation(
            id = id,
            assistantId = assistantId,
            messageNodes = messages,
            newConversation = newConversation,
        )
    }

    /**
     * P8-01: 编辑消息 —— 在包含 [messageId] 的节点追加一个新 variant 并选中它，
     * 随后截断下游节点。原 variant 保留在节点中（不被覆盖），切换回原 variant 后
     * 可见分支与既有分支切换语义一致（下游已截断）。
     *
     * 下游截断理由与 regenerateAtMessage 一致：旧下游回答对应旧提问，保留下游会
     * 形成从未发生的混合上下文，并随下次发送进入模型上下文。
     *
     * 未找到 [messageId] 时返回 `this`（引用相等，调用方可据此判定无变化）。
     */
    fun withEditedUserVariant(messageId: Uuid, newParts: List<UIMessagePart>): Conversation {
        var edited = false
        val updatedNodes = messageNodes.map { node ->
            if (!node.messages.any { it.id == messageId }) {
                return@map node
            }
            edited = true
            node.copy(
                messages = node.messages + UIMessage(
                    role = node.role,
                    parts = newParts,
                ),
                selectIndex = node.messages.size,
            )
        }
        if (!edited) return this

        val editedIndex = updatedNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
        val finalNodes = if (editedIndex >= 0 && editedIndex < updatedNodes.lastIndex) {
            updatedNodes.subList(0, editedIndex + 1)
        } else {
            updatedNodes
        }
        return copy(messageNodes = finalNodes)
    }

    /**
     * P8-02: 切换节点 variant —— 更新 [nodeId] 节点的 [selectIndex]，并截断下游，
     * 使后续可见分支与新选中的 variant 同步（既有 MessageNode 树分支切换逻辑）。
     *
     * 节点不存在抛 [NoSuchElementException]，索引越界抛 [IllegalArgumentException]；
     * 目标索引与当前一致时返回 `this`。
     */
    fun withSelectedVariant(nodeId: Uuid, selectIndex: Int): Conversation {
        val targetNode = messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NoSuchElementException("Message node not found")
        if (selectIndex !in targetNode.messages.indices) {
            throw IllegalArgumentException("Invalid selectIndex")
        }
        if (targetNode.selectIndex == selectIndex) {
            return this
        }

        val updatedNodes = messageNodes.map { node ->
            if (node.id == nodeId) {
                node.copy(selectIndex = selectIndex)
            } else {
                node
            }
        }

        val targetIndex = messageNodes.indexOfFirst { it.id == nodeId }
        val finalNodes = if (targetIndex >= 0 && targetIndex < updatedNodes.lastIndex) {
            updatedNodes.subList(0, targetIndex + 1)
        } else {
            updatedNodes
        }
        return copy(messageNodes = finalNodes)
    }
}

// @Immutable: all four constructor properties are val + stable types
// (Uuid, immutable List of @Immutable UIMessage, Int, Boolean). Lets
// Compose skip recomposition of ChatMessage Composables when the
// LazyColumn item passes an unchanged historical node by reference —
// during streaming, only the trailing assistant MessageNode gets a
// new instance; earlier nodes' references stay the same flush after
// flush, and @Immutable converts that into a real recomposition skip.
@Immutable
@Serializable
data class MessageNode(
    val id: Uuid = Uuid.random(),
    val messages: List<UIMessage>,
    val selectIndex: Int = 0,
    @Transient
    val isFavorite: Boolean = false,
) {
    val currentMessage get() = if (messages.isEmpty() || selectIndex !in messages.indices) {
        throw IllegalStateException("MessageNode has no valid current message: messages.size=${messages.size}, selectIndex=$selectIndex")
    } else {
        messages[selectIndex]
    }

    val role get() = messages.firstOrNull()?.role ?: MessageRole.USER

    companion object {
        fun of(message: UIMessage) = MessageNode(
            messages = listOf(message),
            selectIndex = 0
        )
    }
}

fun UIMessage.toMessageNode(): MessageNode {
    return MessageNode(
        messages = listOf(this),
        selectIndex = 0
    )
}

/**
 * 递归展开所有 parts，包括工具调用结果中的嵌套 parts。
 */
private fun List<UIMessagePart>.collectAllParts(): List<UIMessagePart> =
    this + filterIsInstance<UIMessagePart.Tool>().flatMap { it.output.collectAllParts() }

/**
 * 提取 part 中引用的本地文件 URI，新增文件类型时只需在此处添加。
 */
private fun UIMessagePart.fileUri(): Uri? = when (this) {
    is UIMessagePart.Image -> url.takeIf { it.startsWith("file://") }?.toUri()
    is UIMessagePart.Document -> url.takeIf { it.startsWith("file://") }?.toUri()
    is UIMessagePart.Video -> url.takeIf { it.startsWith("file://") }?.toUri()
    is UIMessagePart.Audio -> url.takeIf { it.startsWith("file://") }?.toUri()
    else -> null
}
