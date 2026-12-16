package app.amber.feature.voice

import app.amber.ai.core.InputSchema
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.toMessageNode
import app.amber.core.service.tools.forSubAgentRun
import app.amber.core.settings.AMBER_AGENT_TOOL_PROFILE
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.ui.components.message.sendToChatTitle
import app.amber.feature.ui.components.message.toolStatusFromMessagePart
import app.amber.feature.ui.pages.chat.mainTimelineNode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceDeliveryContractTest {
    @Test
    fun mainBrainKeepsTheResidentVoiceToolWhenSubagentsAreEnabled() {
        val tool = VoiceChatDelivery(Uuid.random()) { _, _, _ -> false }.tool(emptySet())
        val tools = ToolProfileFilter.filter(listOf(tool), AMBER_AGENT_TOOL_PROFILE).tools
        assertEquals(listOf(tool), tools.forSubAgentRun(inheritedFromVoiceTask = false))
        assertTrue(ToolExposureState.isResidentTool(tool.name, null))
        assertTrue(tools.forSubAgentRun(inheritedFromVoiceTask = true).isEmpty())
    }

    @Test
    fun liveAndCodexOnlyAdvertiseTheirOwnDelegationChannel() {
        val codex = CodexRealtimePromptBuilder.buildInstructions("Amber")
        assertTrue(codex.contains("必须发起 client 委派"))
        assertFalse(codex.contains("可直接调用 send_to_chat"))
        for (direct in listOf(false, true)) {
            val live = CodexRealtimePromptBuilder.buildInstructions("Amber", geminiLive = true, supportsSendToChat = direct)
            assertTrue(live.contains(GeminiLiveProtocol.DELEGATION_TOOL_NAME))
            assertFalse(live.contains("client 委派"))
            assertEquals(direct, live.contains("可直接调用 send_to_chat"))
            assertTrue(live.contains("visible=true"))
        }
    }

    @Test
    fun proseAndBriefHaveDifferentBudgets() {
        val prose = "好呀~~~" + "这是没有链接或清单的完整回答。".repeat(20) + "最后一点。"
        val result = VoiceDualTrackFormatter.formatForSpeech(prose, hasTimelineReply = true)
        assertFalse(result.hasRichVisualContent)
        assertEquals(prose, result.spokenText)
        val brief = VoiceDualTrackFormatter.formatForSpeech(prose, hasTimelineReply = true, speakFullProse = false)
        assertTrue(brief.spokenText.length <= 120)
        assertFalse(brief.spokenText.contains("对话里"))
        assertFalse(VoiceDualTrackFormatter.formatForSpeech("- 一\n- 二\n$prose").hasRichVisualContent)
    }

    @Test
    fun onlyActualStructureAndVisibleRepliesGetACue() {
        for (block in listOf("~~~kt\nprivate\n~~~", "www.example.org", "[资料](relative)", "# 标题",
            "A | B\n---|---\n1|2", "1. 甲\n2. 乙\n3. 丙")) {
            val raw = "结论。\n$block"
            val shown = VoiceDualTrackFormatter.formatForSpeech(raw, hasTimelineReply = true)
            assertTrue(block, shown.hasRichVisualContent)
            assertTrue(block, shown.spokenText.endsWith("我发在对话里了。"))
            assertFalse(shown.spokenText.contains("private"))
            val hidden = VoiceDualTrackFormatter.formatForSpeech(raw, hasMediaDelivery = true, hasTimelineReply = false)
            assertFalse(hidden.spokenText.contains("对话里"))
        }
        assertEquals("我发给你了。", VoiceDualTrackFormatter.formatForSpeech(
            "我发给你了。\nwww.example.com", hasTimelineReply = true,
        ).spokenText)
    }

    @Test
    fun firstPlaybackAndConfirmedInterruptionsOwnTheWindow() {
        assertEquals(1050L, VoiceSemanticEndpointingPolicy.recommendedSilenceMs("完成了。"))
        assertEquals(1750L, VoiceSemanticEndpointingPolicy.recommendedSilenceMs("然后"))
        assertEquals(550L, GeminiTranscribeProtocol.SERVER_FINAL_MERGE_WINDOW_MS)
        val patience = VoiceBargeInPatience()
        patience.playbackStarted(12_000)
        patience.detect(13_000)
        assertEquals(2400L, patience.floorMs)
        patience.discard()
        assertEquals(0L, patience.floorMs)
        patience.detect(17_000)
        patience.confirm(18_000)
        assertEquals(2400L, patience.floorMs)
        patience.confirm(23_000) // still thinking, no playback
        assertEquals(3200L, patience.floorMs)
        patience.playbackStarted(25_000)
        patience.playbackStarted(28_000)
        patience.confirm(30_001)
        assertEquals(0L, patience.floorMs)
        patience.detect(31_000)
        patience.reset()
        assertFalse(patience.detected)
        assertEquals(0L, patience.floorMs)
    }

    @Test
    fun muteKeepsThePlayingWindowButReplacementStartsAtItsOwnFirstAudio() {
        val patience = VoiceBargeInPatience()
        patience.playbackStarted(1000)
        patience.reset(keepPlaybackStart = true)
        patience.confirm(6001)
        assertEquals(0L, patience.floorMs)
        patience.playbackStarted(7000)
        patience.beginPlayback()
        patience.playbackStarted(15000)
        patience.confirm(20000)
        assertEquals(2400L, patience.floorMs)
    }

    @Test
    fun systemFinalSurvivesRestartAndCancelDropsTheWholeUtterance() = runTest {
        val results = mutableListOf<CascadedTranscript>()
        val endpoint = SystemSpeechEndpoint(this) { results += it }
        endpoint.update("先说", true, 2400)
        advanceTimeBy(1500)
        assertEquals("先说第二段", endpoint.update("第二段", null, 2400))
        endpoint.update("第二段", true, 2400)
        advanceTimeBy(2399)
        assertTrue(results.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals("先说第二段", results.single().decisionText)
        endpoint.update("取消这一段", true, 3200)
        endpoint.cancel()
        advanceTimeBy(3500)
        assertEquals(1, results.size)
        endpoint.update("下一段", null, 0)
        advanceTimeBy(1050)
        runCurrent()
        assertNull(results.last().decisionText)
        assertEquals("下一段", results.last().text)
    }

    @Test
    fun callOwnershipAndEpochAreCheckedAcrossSuspension() = runTest {
        val id = Uuid.random()
        val gate = CompletableDeferred<Unit>()
        var writes = 0
        val delivery = VoiceChatDelivery(id) { _, _, current ->
            gate.await()
            if (current()) writes++
            current()
        }
        val args = Json.parseToJsonElement("""{"content":"资料"}""").jsonObject
        VoiceCallRuntimeRegistry.activate(id.toString())
        try {
            assertNull(VoiceCallRuntimeRegistry.deliveryFor(id))
            VoiceCallRuntimeRegistry.bind(delivery)
            assertNull(VoiceCallRuntimeRegistry.deliveryFor(Uuid.random()))
            val tool = delivery.tool(emptySet())
            assertEquals(listOf("content"), (tool.parameters() as InputSchema.Obj).required)
            assertEquals("invalid_content", delivery.send(null)["status"]!!.jsonPrimitive.content)
            val response = async { tool.execute(args) }
            runCurrent()
            assertFalse(response.isCompleted)
            VoiceCallRuntimeRegistry.deactivate(id.toString())
            VoiceCallRuntimeRegistry.activate(id.toString())
            VoiceCallRuntimeRegistry.bind(VoiceChatDelivery(id) { _, _, _ -> true })
            gate.complete(Unit)
            assertTrue((response.await().single() as UIMessagePart.Text).text.contains("call_expired"))
            assertEquals(0, writes)
        } finally {
            VoiceCallRuntimeRegistry.deactivate(id.toString())
        }
    }

    @Test
    fun terminalRefreshDeduplicatesOnlyReceiptedEchoAndNeverExposesArguments() {
        val body = UIMessage.assistant("完整资料")
        val tool = UIMessagePart.Tool("call", "send_to_chat", """{"content":"完整资料"}""")
        val sent = tool.copy(output = listOf(UIMessagePart.Text(voiceChatReceipt("sent", body.id).toString())))
        val failed = tool.copy(output = listOf(UIMessagePart.Text(voiceChatReceipt("save_failed").toString())))
        fun label(step: UIMessagePart.Tool) = sendToChatTitle(toolStatusFromMessagePart(step, false, null))
        assertEquals("正在发送内容到对话", label(tool))
        assertEquals("已发到对话", label(sent))
        assertEquals("未能发到对话", label(failed))
        val answer = UIMessage.assistant("").copy(parts = listOf(sent, UIMessagePart.Text("完整资料")))
        val owned = setOf(answer.id)
        val nodes = listOf(answer.toMessageNode()).insertDelivery(body.toMessageNode(), owned)
        val result = nodes.finishVoiceDelivery(owned)
        assertEquals(body.id, result.first().mainTimelineNode()!!.currentMessage.id)
        assertEquals(listOf(sent), result.last().currentMessage.parts)
        assertNotNull(result.last().currentMessage.finishedAt)
        val confirmation = answer.copy(parts = listOf(sent, UIMessagePart.Text("确认收到。")))
        val visible = listOf(body.toMessageNode(), confirmation.toMessageNode()).finishVoiceDelivery(owned)
        assertEquals("确认收到。", visible.last().mainTimelineNode()!!.currentMessage.toText().trim())
        assertSame(body, body.visibleVoiceReply(body.toText()))
        assertNull(body.visibleVoiceReply("不同任务"))
        assertNull(body.copy(annotations = listOf(UIMessageAnnotation.VoiceCallTranscript("hidden"))).visibleVoiceReply(body.toText()))
    }
}
