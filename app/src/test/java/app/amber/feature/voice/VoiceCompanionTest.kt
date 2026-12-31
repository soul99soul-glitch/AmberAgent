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

    @Test fun checkInAndItsAudioTailDoNotMoveTheOriginalDeadline() {
        assertNull(pacing.pulse(900_000, false)) // Not connected yet.
        pacing.connected(900_000)
        assertNull(pacing.pulse(1_049_999, false))
        assertEquals(VoiceCompanion.Pulse.CHECK_IN, pacing.pulse(1_050_000, false))
        pacing.assistantFinished(1_057_000)
        pacing.connected(1_060_000) // Transport reconnected in the same call.
        assertNull(pacing.pulse(1_200_000, false))
        assertNull(pacing.pulse(1_439_999, false))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(1_440_000, false))
        assertNull(pacing.pulse(1_441_000, false))
    }

    @Test fun ordinaryBusyTimeAccumulatesAndGoodbyeTakesPrecedence() {
        pacing.connected(0)
        assertNull(pacing.pulse(150_000, true))
        assertNull(pacing.pulse(540_000, true))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(545_000, false))
    }

    @Test fun userInteractionReplyPlaybackAndCompanionChangesRestartSilence() {
        pacing.connected(0)
        assertEquals(VoiceCompanion.Pulse.CHECK_IN, pacing.pulse(150_000, false))
        pacing.interact(530_000)
        pacing.assistantFinished(550_000)
        assertNull(pacing.pulse(699_999, false))
        assertEquals(VoiceCompanion.Pulse.CHECK_IN, pacing.pulse(700_000, false))
        set("""{"enabled":true}""", 710_000)
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(1_250_000, false))
        set("""{"enabled":false}""", 1_260_000)
        assertNull(pacing.pulse(1_409_999, false))
        assertEquals(VoiceCompanion.Pulse.CHECK_IN, pacing.pulse(1_410_000, false))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(1_800_000, false))
    }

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

    @Test fun retuningPreservesDeadlineTopicAndOfferWhileRenewalPreservesBooking() {
        set("""{"enabled":true,"durationMinutes":3,"contextHint":"散步","intervalSeconds":60}""")
        assertEquals(VoiceCompanion.Pulse.EXTEND, pacing.pulse(60_000, false))
        set("""{"enabled":true,"interval_seconds":30}""", 61_000)
        assertEquals(119, pacing.remaining(61_000))
        assertEquals("散步", pacing.topic)
        assertNull(pacing.pulse(71_000, false))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(91_000, false))
        set("""{"enabled":true,"next_in_seconds":20}""", 92_000)
        set("""{"enabled":true,"duration_minutes":2}""", 100_000)
        assertEquals(200, pacing.remaining(100_000))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(112_000, false))
        val legacy = set("""{"enabled":true}""", 115_000)
        assertEquals(1985, pacing.remaining(115_000))
        assertEquals("30", legacy["intervalSeconds"].toString())
    }

    @Test fun toolBookingPausesRegularChatUntilTheBookedTime() {
        set("""{"enabled":true,"intervalSeconds":10,"nextInSeconds":120}""")
        assertBookingThenRegularChat(bookedAt = 0)
    }

    @Test fun silentReplyBookingPausesRegularChatUntilTheBookedTime() {
        set("""{"enabled":true,"intervalSeconds":10}""")
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(10_000, false))
        val reply = checkNotNull(parseCompanionReply("""{"say":null,"nextInSeconds":120}"""))
        assertNull(pacing.acceptReply(reply, pacing.pacingVersion, 11_000))
        assertBookingThenRegularChat(bookedAt = 11_000)
    }

    private fun assertBookingThenRegularChat(bookedAt: Long) {
        assertNull(pacing.pulse(bookedAt + 10_000, false))
        assertNull(pacing.pulse(bookedAt + 119_000, false))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(bookedAt + 120_000, false))
        assertNull(pacing.pulse(bookedAt + 120_000, false))
        assertNull(pacing.pulse(bookedAt + 129_999, false))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(bookedAt + 130_000, false))
    }

    @Test fun bookingAtExpiryStillAllowsTheExtensionOfferAndGoodbye() {
        set("""{"enabled":true,"durationMinutes":2,"intervalSeconds":10,"nextInSeconds":120}""")
        assertEquals(VoiceCompanion.Pulse.EXTEND, pacing.pulse(10_000, false))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(120_000, false))
    }

    @Test fun quietBookingUsesAbsoluteTimeAndResumesSilenceEvenAfterBusyOrReconnect() {
        val status = pacing.execute(SET_VOICE_COMPANION, Json.parseToJsonElement(
            """{"enabled":true,"intervalSeconds":0,"nextInSeconds":90,"durationMinutes":3}"""
        ).jsonObject, 0, wallNow = 1000)
        assertEquals("91000", status["nextDueAtMs"].toString())
        assertEquals("true", status["quietMode"].toString())
        assertNull(pacing.pulse(70_000, false))
        pacing.interact(89_000)
        pacing.connected(90_000)
        assertNull(pacing.pulse(90_000, true))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(91_000, false))
        assertNull(pacing.pulse(179_999, false))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(180_000, false))
        assertEquals(10, pacing.intervalSeconds)
    }

    @Test fun invalidTimingIsAtomicAndIntervalAloneClearsTheBooking() {
        val initial = set("""{"enabled":true,"intervalSeconds":5,"nextInSeconds":1801}""")
        assertEquals("true", initial["exceedsCompanionEnd"].toString())
        val version = pacing.pacingVersion
        for (field in listOf("intervalSeconds", "next_in_seconds")) {
            for (bad in listOf("-1", "4", "5.5", "\"6\"", "true", "null", "[]", if (field == "intervalSeconds") "3601" else "0")) {
                assertEquals("false", set("""{"enabled":true,"durationMinutes":4,"$field":$bad}""")["ok"].toString())
            }
        }
        assertEquals(version, pacing.pacingVersion)
        assertEquals(1800, pacing.remaining(0))
        assertEquals("1801", pacing.execute(GET_VOICE_COMPANION, null, 0)["nextInSeconds"].toString())
        assertEquals("null", set("""{"enabled":true,"intervalSeconds":0}""")["nextDueAtMs"].toString())
        assertNull(pacing.pulse(1_799_999, false))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(1_800_000, false))
    }

    @Test fun offerIsIndependentUpToTwoMinutesAndOtherwiseWaitsForRegularSilence() {
        set("""{"enabled":true,"durationMinutes":3,"intervalSeconds":120}""")
        pacing.interact(55_000)
        assertNull(pacing.pulse(64_999, false))
        assertEquals(VoiceCompanion.Pulse.EXTEND, pacing.pulse(65_000, false))
        set("""{"enabled":true,"durationMinutes":4,"intervalSeconds":300}""", 70_000)
        assertNull(pacing.pulse(369_999, false))
        assertEquals(VoiceCompanion.Pulse.EXTEND, pacing.pulse(370_000, false))
    }

    @Test fun unsupportedPromptsDoNotConsumeAnyEventsOrPreventTimeout() {
        pacing.connected(0)
        assertNull(pacing.pulse(150_000, false, false))
        assertEquals(VoiceCompanion.Pulse.CHECK_IN, pacing.pulse(151_000, false))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(540_000, false, false))
        val status = pacing.execute(SET_VOICE_COMPANION, Json.parseToJsonElement(
            """{"enabled":true,"durationMinutes":3,"nextInSeconds":5}"""
        ).jsonObject, 600_000, false)
        assertEquals("false", status["supportsTimedPrompt"].toString())
        assertTrue("timedPromptNote" in status)
        assertNull(pacing.pulse(605_000, false, false))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(606_000, false))
        assertNull(pacing.pulse(660_000, false, false))
        assertEquals(VoiceCompanion.Pulse.EXTEND, pacing.pulse(661_000, false))
        assertEquals(VoiceCompanion.Pulse.GOODBYE, pacing.pulse(780_000, false, false))
    }

    @Test fun structuredSpeechOnlyAppliesToTheCurrentTurnAndNeverSpeaksControls() {
        set("""{"enabled":true}""")
        assertEquals("你好", parseCompanionReply(" 你好 ")?.say)
        assertNull(parseCompanionReply("SILENT")?.say)
        for (raw in listOf("{bad", """{"say":12}""", """{"say":"错","intervalSeconds":4}""",
            """{"say":"错","nextInSeconds":0}""", """{"say":"错","durationMinutes":30}""", """{"intervalSeconds":10}""")) {
            assertNull(parseCompanionReply(raw))
        }
        val reply = checkNotNull(parseCompanionReply("```json\n" + """{"say":"喝水吧","intervalSeconds":60}""" + "\n```"))
        val version = pacing.pacingVersion
        pacing.interact(1_000)
        assertNull(pacing.acceptReply(reply, version, 2_000))
        assertEquals(10, pacing.intervalSeconds)
        assertEquals("喝水吧", pacing.acceptReply(reply, pacing.pacingVersion, 2_000))
        assertEquals(60, pacing.intervalSeconds)
        val old = pacing.pacingVersion
        set("""{"enabled":true,"intervalSeconds":0}""", 3_000)
        assertNull(pacing.acceptReply(reply, old, 4_000))
        val silent = checkNotNull(parseCompanionReply("""{"say":null,"next_in_seconds":5}"""))
        assertNull(pacing.acceptReply(silent, pacing.pacingVersion, 5_000))
        assertEquals(VoiceCompanion.Pulse.CHAT, pacing.pulse(10_000, false))
        assertNull(pacing.pulse(70_000, false))
        assertNull(pacing.acceptReply(reply, pacing.pacingVersion, 1_800_000))
    }
}
