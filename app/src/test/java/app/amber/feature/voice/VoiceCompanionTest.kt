package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.feature.tools.GET_VOICE_COMPANION
import app.amber.feature.tools.SET_VOICE_COMPANION
import app.amber.feature.tools.invocationPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class VoiceCompanionTest {
    private val pacing = VoiceCompanion()
    private fun set(args: String, now: Long = 0) =
        pacing.execute(SET_VOICE_COMPANION, Json.parseToJsonElement(args).jsonObject, now)

    @Test fun quietClockDefersForInteractionAndBusyPeriods() {
        assertNull(pacing.pulse(60_000, false))
        set("""{"enabled":true,"contextHint":"散步"}""")
        assertEquals(1800, pacing.remaining(0))
        assertNull(pacing.pulse(9_999, false))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(10_000, false))
        pacing.interact(18_000)
        assertNull(pacing.pulse(27_999, false))
        assertNull(pacing.pulse(28_000, true))
        assertNull(pacing.pulse(37_999, false))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(38_000, false))
    }

    @Test fun extensionAddsTimeAndExpiryWaitsForTheUser() {
        set("""{"enabled":true,"durationMinutes":3,"contextHint":"散步"}""")
        assertEquals(VoiceCompanion.Pulse.EXTEND, pacing.pulse(60_000, false))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(70_000, false))
        set("""{"enabled":true,"durationMinutes":2}""", 80_000)
        assertEquals(220, pacing.remaining(80_000))
        assertEquals("散步", pacing.topic)
        assertEquals(VoiceCompanion.Pulse.EXTEND, pacing.pulse(180_000, false))
        assertNull(pacing.pulse(300_000, true))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(301_000, false))
        assertNull(pacing.pulse(305_000, false))
        assertFalse(pacing.active)
    }

    @Test fun invalidDurationDoesNotMutateAndDisablingClearsTheTopic() {
        set("""{"enabled":true,"durationMinutes":0}""")
        assertFalse(pacing.active)
        set("""{"enabled":true,"contextHint":"散步"}""")
        val status = pacing.execute(GET_VOICE_COMPANION, null, 60_000)
        assertEquals("29", status["remaining_minutes"].toString())
        set("""{"enabled":false}""", 65_000)
        assertFalse(pacing.active)
        assertNull(pacing.topic)
        assertNull(pacing.pulse(120_000, false))
    }

    @Test fun companionToolEffectsAndCaptionsAreSeparate() {
        val tools = createCompanionTools { _, _ -> error("unexpected call") }
        assertFalse(tools.single { it.name == GET_VOICE_COMPANION }.invocationPolicy("{}").mutates)
        assertTrue(tools.single { it.name == SET_VOICE_COMPANION }.invocationPolicy("{}").mutates)
        val state = VoiceCallUiState(transcriptHistory = listOf(VoiceCaption(MessageRole.USER, "在吗")),
            liveAgentCaption = "在呀", activeStatusLine = "正在整理回复")
        assertEquals(listOf("在吗", "在呀"), state.captions.map { it.text })
        assertTrue(state.captions.last().live)
    }
}
