package app.amber.feature.macgateway

import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.withChatSyncSource
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.service.extractRoundtripReplyOutput
import app.amber.core.service.lastLocalDialogueNode
import app.amber.feature.chat.impl.resolveMessagesAroundIncomingHandoffs
import app.amber.feature.chat.impl.resolveMessagesForAnchoredTask
import kotlin.uuid.Uuid
import app.amber.feature.ui.components.message.resolveAgentPersonaDisplayName
import org.junit.Assert.*
import org.junit.Test

class CloudChatSyncTest {
    @Test
    fun onlyCompletedTextAndLocalPlaceholdersLeaveDevice() {
        val draft = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Text("private interim"), UIMessagePart.Reasoning("private"),
            UIMessagePart.Tool("1", "read", "private", listOf(UIMessagePart.Text("private"))),
            UIMessagePart.Text("完成"), UIMessagePart.Image("data:private"),
            UIMessagePart.Audio("file://private"), UIMessagePart.Document("private", "private"),
        ))
        assertNull(draft.chatUpload("primary", "手机"))
        val final = draft.copy(finishedAt = draft.createdAt).chatUpload("bot:writer", "手机")!!
        assertEquals("writer", final.botId)
        assertEquals("完成", final.text)
        assertEquals(listOf("图片", "语音", "文件").map { "[$it · 仅存于 手机]" }, final.attachmentPlaceholders)
        val body = ChatSyncBatch(listOf(final)).encode()
        assertFalse(body.contains("private"))
        assertFalse(body.contains("originDeviceId"))
        assertNull(UIMessage.system("private").chatUpload("primary", "手机"))
        val clipped = UIMessage.user("文".repeat(32767) + "😀").chatUpload("primary", "手机")!!
        assertEquals(32767, clipped.text.length)
        assertTrue(ChatSyncBatch(listOf(clipped)).encode().contains("\"attachmentPlaceholders\":[]"))
        val large = List(55) { final.copy(text = if (it < 4) "文".repeat(32768) else "ok") }
        val batches = large.chatBatches()
        assertEquals(large, batches.flatMap { it.messages })
        assertTrue(batches.all { it.messages.size <= 50 && it.encode().toByteArray().size <= 256 * 1024 })
    }

    @Test
    fun credentialsAndInlineMediaAreRemovedBeforeClippingAndAttachmentCountsAreBounded() {
        val secrets = listOf("sk-proj-0123456789ABCDEFG", "ghp_0123456789abcdef0123456789", "AIza0123456789ABCDEFGHIJK",
            "xoxb-0123456789ABCDEFGHI", "Bearer abcdefghij-12345", "Bearer token42", "github_pat_private123", "password=abc12345", "验证码 745129")
        val raw = "可见\u0000内容 " + secrets.joinToString(" ") + " \"password\":\"quoted pass\" data:image/png;BASE64," +
            "ZXhhbXBsZQ==".repeat(3000) + " 后续正文"
        val message = UIMessage.user(raw)
        val upload = message.copy(parts = message.parts + List(10) { UIMessagePart.Image("file://local") })
            .chatUpload("primary", "小米")!!
        val json = ChatSyncBatch(listOf(upload)).encode()
        for (value in listOf("0123456789", "abcdefghij", "token42", "private123", "abc12345", "745129", "quoted pass", "ZXhh", ";base64,", "\\u0000")) {
            assertFalse(json.contains(value, ignoreCase = true))
        }
        assertTrue(upload.text.startsWith("可见内容"))
        assertTrue(upload.text.endsWith("后续正文"))
        assertEquals(8, upload.attachmentPlaceholders.size)
        assertTrue(upload.attachmentPlaceholders.all { it.length <= 120 })
        assertNull(UIMessage.user(" \u0000 ").chatUpload("primary", "Android"))

        val summaryOnly = ChatSyncMessage("s", "primary", "assistant", "", createdAtMs = 1,
            originDeviceId = "mac", toolSummary = "  " + "摘".repeat(300))
        assertEquals("摘".repeat(240), summaryOnly.remoteNode("here")!!.currentMessage.toText())
        val peer = summaryOnly.copy(attachmentPlaceholders = List(10) { "图".repeat(150) }, toolSummary = null)
        assertEquals(List(8) { "图".repeat(120) }, peer.remoteNode("here")!!.currentMessage.toText().lines())
    }

    @Test
    fun peerArrivingDuringGenerationIsHistoryOnlyForTheNextTurn() {
        val anchor = MessageNode.of(UIMessage.user("本机提问"))
        val incoming = ChatSyncMessage("m", "primary", "assistant", "他机回答", emptyList(), 1,
            originDeviceId = "peer")
        assertNull(incoming.copy(botId = "other").remoteNode("here"))
        assertNull(incoming.copy(conversationKey = "bot:a", botId = "b").remoteNode("here"))
        val peer = incoming.remoteNode("here")!!
        val current = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(anchor, peer))
        assertEquals(anchor, current.lastLocalDialogueNode())
        assertEquals(listOf(anchor.currentMessage), resolveMessagesForAnchoredTask(current, anchor.id))
        assertEquals(listOf(anchor.currentMessage), resolveMessagesAroundIncomingHandoffs(current, anchor.id, false))
        assertTrue(extractRoundtripReplyOutput(current.messageNodes, anchor.id.toString()).text.isEmpty())
        val peerUser = incoming.copy(role = "user", clientMessageId = "other").remoteNode("here")!!
        val local = MessageNode.of(UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("id", "read", "{}", listOf(UIMessagePart.Text("工具结果"))), UIMessagePart.Text("本轮回答")
        )))
        val mixed = current.copy(messageNodes = listOf(anchor, peerUser, peer, local))
        val own = listOf(anchor.currentMessage, local.currentMessage)
        assertEquals(own, resolveMessagesForAnchoredTask(mixed, anchor.id))
        assertEquals(own, resolveMessagesAroundIncomingHandoffs(mixed, anchor.id, false))
        val next = MessageNode.of(UIMessage.user("继续"))
        val followUp = current.copy(messageNodes = current.messageNodes + next)
        assertEquals(followUp.currentMessages, resolveMessagesForAnchoredTask(followUp, next.id))
    }

    @Test
    fun stablePeerIdentityWithAttributionOnlyInPromptAndHeader() {
        val item = ChatSyncMessage("m", "primary", "assistant", "你好", listOf("[图片]"), 1234,
            originDeviceId = "ios", originDeviceName = "iPhone")
        assertNull(item.remoteNode("ios"))
        val node = item.remoteNode("android")!!
        assertEquals(node.id, item.copy(seq = 15).remoteNode("android")!!.id)
        assertNotEquals(node.id, item.copy(originDeviceId = "mac").remoteNode("android")!!.id)
        val peer = node.currentMessage
        assertNull(peer.chatUpload("primary", "Android"))
        assertEquals("[来自 iPhone] 你好\n[图片]", peer.withChatSyncSource().toText())
        assertEquals("你好\n[图片]", peer.toText())
        assertEquals("赵匡胤 · iPhone", resolveAgentPersonaDisplayName(false, "赵匡胤", remoteDevice = peer.syncOrigin?.originDeviceName))
        assertEquals("赵匡胤", resolveAgentPersonaDisplayName(false, "赵匡胤"))
        assertFalse(MacGatewayRepository.State().cloudChatSyncEnabled)
        assertFalse(MacGatewayRepository.State().cloudFullMemorySyncEnabled)
    }
}
