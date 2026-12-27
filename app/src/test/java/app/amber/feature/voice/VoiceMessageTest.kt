package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.prepareOutboundMediaMessages
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.service.tools.forParentWithSubAgents
import app.amber.core.service.tools.forSubAgentRun
import app.amber.feature.macgateway.*
import app.amber.feature.tools.SEND_VOICE_MESSAGE
import app.amber.feature.tools.ToolProfileFilter
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VoiceMessageTest {
    private val clip = VoiceClip("早点休息", 14, List(24) { .3f })
    private val audio = UIMessagePart.Audio("file:///missing.mp3", metadata = clip.metadata())
    private val event = Json.decodeFromString<CloudDialogueEvent>(
        """{"id":"event","kind":"assistant_reply","text":"早点休息","voiceMessage":{"version":"voice-msg-v1","transcript":"早点休息","estimatedDurationSeconds":12,"maxDurationSeconds":60,"pureVoice":true}}"""
    )

    @Test fun timeLimits() {
        assertTrue(fitsVoiceBudget("说".repeat(240), 1.0))
        assertFalse(fitsVoiceBudget("说".repeat(241), 1.0))
        assertFalse(fitsVoiceBudget("说".repeat(121), .5))
        assertTrue(fitsVoiceBudget("说".repeat(241), 1.5))
        assertTrue(fitsVoiceBudget("hello ".repeat(140), 1.0))
        assertFalse(fitsVoiceBudget("hello ".repeat(141), 1.0))
        assertNull(voiceSeconds(0))
        assertEquals(1, voiceSeconds(1))
        assertEquals(60, voiceSeconds(60000))
        assertNull(voiceSeconds(60001))
    }

    @Test fun mainOnly() {
        val tools = listOf(Tool(SEND_VOICE_MESSAGE, "voice") { listOf(audio) })
        assertEquals(tools, ToolProfileFilter.filter(tools, MainAgentToolProfile.MINIMAL).tools.forParentWithSubAgents())
        assertTrue(tools.forSubAgentRun(false).isEmpty())
        assertTrue(tools.forSubAgentRun(true).isEmpty())
    }

    @Test fun transcriptSurvivesSerializationAndMissingFile() {
        val part = Json.decodeFromString<UIMessagePart>(Json.encodeToString<UIMessagePart>(audio))
        assertEquals(clip, (part as UIMessagePart.Audio).voiceClip())
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part))
        val result = prepareOutboundMediaMessages(listOf(message, UIMessage.user("嗯")), Model(), null)
        assertEquals("[语音消息 14s] 早点休息", result.first().toText())
        val older = app.amber.core.context.TokenBudgetFitter.degradeEarlierTurnMedia(
            listOf(UIMessage.user("之前"), message, UIMessage.user("现在"))
        )
        assertEquals(result.first().toText(), older[1].toText())
    }

    @Test fun taskVoiceOnlyReadsLiveOutsideCalls() {
        val task = event.copy(kind = "task_result")
        assertTrue(task.shouldReadTaskVoice(live = true, inCall = false))
        assertFalse(task.shouldReadTaskVoice(live = false, inCall = false))
        assertFalse(task.shouldReadTaskVoice(live = true, inCall = true))
        assertFalse(task.copy(voiceMessage = null).shouldReadTaskVoice(live = true, inCall = false))
    }

    @Test fun cloudVoiceOrText() = runTest {
        val parts = event.projectVoice(emptyList()) { text, source ->
            assertNull(source)
            assertEquals(clip.text, text)
            audio
        }
        assertEquals(listOf(audio), parts)
        assertEquals("", event.voiceText(parts))
        assertEquals("晚安", event.copy(text = "晚安").voiceText(parts))
        val failed = event.projectVoice(emptyList()) { _, _ -> error("TTS failed") }
        assertEquals(clip.text, event.copy(text = "").voiceText(failed))
        assertEquals(clip.text, event.voiceText(failed))
    }

    @Test fun attachmentWins() = runTest {
        val attached = event.copy(attachments = listOf(DialogueAttachmentWire("id", "audio/mpeg")),
            voiceMessage = event.voiceMessage!!.copy(audioAttachmentId = "id"))
        val source = audio.copy(metadata = null)
        val parts = attached.projectVoice(listOf(source)) { _, file ->
            assertSame(source, file)
            audio
        }
        assertEquals(listOf(audio), parts)
    }
}
