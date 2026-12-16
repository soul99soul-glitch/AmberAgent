package app.amber.feature.macgateway

import app.amber.feature.ui.components.message.resolveAgentPersonaDisplayName
import app.amber.feature.voice.CodexRealtimePromptBuilder
import app.amber.feature.voice.GeminiLiveProtocol
import app.amber.feature.voice.VoiceCallPhase
import app.amber.feature.voice.VoiceCallUiState
import app.amber.feature.voice.acceptsReceipt
import app.amber.feature.voice.readyForReceipt
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossDeviceReceiptTest {
    private val id = Uuid.random()
    private val receipt = DeviceReceipt(id, "rt", "小米", "详情".repeat(500), true)

    @Test fun listeningBetweenAudioFramesOrBeforeFirstDeltaDoesNotReleaseNextReceipt() {
        val call = VoiceCallUiState(conversationId = id, phase = VoiceCallPhase.LISTENING)
        assertTrue(!call.readyForReceipt(outputPending = true))
        assertTrue(!call.copy(phase = VoiceCallPhase.ACTING).readyForReceipt(outputPending = false))
        assertTrue(call.readyForReceipt(outputPending = false))
    }

    @Test fun voiceConsumesOnlyItsOwnConversationAndBoundsFailure() {
        val router = CrossDeviceReceipts { 1L }
        router.expect("rt", id.toString(), "phone")
        val spoken = mutableListOf<String>()
        val call = VoiceCallUiState(conversationId = id, phase = VoiceCallPhase.SPEAKING)
        assertTrue(!call.copy(phase = VoiceCallPhase.ENDED).acceptsReceipt(receipt))
        router.voice = { call.acceptsReceipt(it) && spoken.add(it.summary) }
        router.continueChat = { error("already spoken") }
        router.inserted(receipt.copy(conversationId = Uuid.random()), "phone")
        router.inserted(receipt, "phone")
        router.voice = { false }
        router.inserted(receipt, "phone")
        assertTrue(spoken.single().startsWith("小米执行失败"))
        assertTrue(spoken.single().length < 800 && spoken.single().contains("完整内容"))
    }

    @Test fun onlyMatchedUnexpiredDeviceRequestsContinueOnce() {
        var now = 0L
        val router = CrossDeviceReceipts { now }
        val turns = mutableListOf<String>()
        router.continueChat = { turns.add(it.key) }
        router.expect("rt", id.toString(), "phone")
        router.inserted(receipt, "another")
        router.inserted(receipt.copy(conversationId = Uuid.random()), "phone")
        assertTrue(turns.isEmpty())
        repeat(2) { router.inserted(receipt, "phone") }
        router.expect("device-call:c", id.toString(), "mac")
        now += 3_600_000L
        router.inserted(receipt.copy(key = "device-call:c"), "mac")
        assertEquals(listOf("rt"), turns)
    }

    @Test fun adjacentBotHeadersPreserveEachSource() {
        assertEquals(listOf("助手·小米", "助手·Mac", "助手"), listOf("小米", "mac", null).map {
            resolveAgentPersonaDisplayName(true, "默认", it, "助手")
        })
    }

    @Test fun bothVoicePromptsDelegatePeerWorkAndAnnounceAsyncDelivery() {
        val codex = CodexRealtimePromptBuilder.buildInstructions("Amber")
        val gemini = GeminiLiveProtocol.buildInstructionsForGeminiLive(
            CodexRealtimePromptBuilder.buildInstructions("Amber", geminiLive = true),
        )
        for (prompt in listOf(codex, gemini)) {
            for (term in listOf("iPhone", "小米", "OPPO", "鸿蒙", "Mac", "在线设备", "自动推送", "get_current_location")) {
                assertTrue(term, prompt.contains(term))
            }
        }
        assertTrue(gemini.contains("delegate_to_main_brain"))
        assertTrue(codex.contains("client 委派"))
    }
}
