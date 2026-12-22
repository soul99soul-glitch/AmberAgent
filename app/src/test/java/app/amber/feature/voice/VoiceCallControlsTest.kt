package app.amber.feature.voice

import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.service.tools.forParentWithSubAgents
import app.amber.core.service.tools.forSubAgentRun
import app.amber.core.settings.Settings
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.chat.impl.forVoiceBot
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolProfileFilter
import app.amber.review.ReflectionFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceCallControlsTest {
    @Test
    fun voiceCallStaysWithTheParentWhenSubAgentsAreEnabled() {
        val tools = listOf(createVoiceCallTool { action, _ -> voiceCallResult(action) })
        assertEquals(tools, tools.forParentWithSubAgents())
        assertTrue(tools.forSubAgentRun(inheritedFromVoiceTask = false).isEmpty())
        assertTrue(tools.forSubAgentRun(inheritedFromVoiceTask = true).isEmpty())
    }

    @Test
    fun specialistVoiceUsesItsOwnPersonaAndNoGlobalMemory() {
        val bots = SpecialistBotStore()
        val bot = bots.create("译员", "负责口译", tagline = "中英双语")
        val main = AgentSoulState(displayName = "主化身", userAddressing = "私人称呼", soulMarkdown = "主化身设定")
        val voice = bots.voicePersona(Uuid.parse(bot.conversationId), main)
        assertEquals(bot.name, voice.soul.displayName)
        assertEquals(bot.instructions, voice.soul.soulMarkdown)
        assertEquals(bot.tagline, voice.soul.tagline)
        assertEquals("", voice.soul.userAddressing)
        assertFalse(voice.allowsGlobalMemory)
        assertEquals(VoiceCallPersona(main, allowsGlobalMemory = true), bots.voicePersona(Uuid.random(), main))

        val settings = Settings()
        val runtime = settings.forVoiceBot(bot).agentRuntime
        assertFalse(runtime.enableCoreMemory || runtime.enableShortTermMemory || runtime.enableLongTermMemory)
        assertFalse(runtime.enableRecentChatsReference)
        assertEquals(settings, settings.forVoiceBot(null))
    }

    @Test
    fun foregroundStartRequiresPermissionAndCannotTakeOverAnotherConversation() = runTest {
        val call = Fixture(this)
        call.microphone = false
        assertEquals("permission_required", call.action("start"))
        call.microphone = true
        assertEquals("started", call.action("start"))
        assertEquals("already_active", call.action("start"))
        assertEquals("busy_in_other_conversation", call.action("start", Uuid.random()))
        assertEquals("busy_in_other_conversation", call.action("end", Uuid.random(), immediate = true))
        assertEquals(1, call.starts)
        assertEquals(0, call.ends)
        assertNull(call.invited)
    }

    @Test
    fun backgroundStartSendsInviteAndStatusReportsCallAndDeviceState() = runTest {
        val call = Fixture(this)
        call.foreground = false
        call.microphone = false
        call.mode = VoiceCallEngineMode.CODEX_REALTIME
        assertEquals("notification_sent", call.action("start"))
        assertEquals(call.id, call.invited)
        assertEquals(0, call.starts)
        val idle = call.controls.execute(call.id, 0, "status", false)
        assertEquals("false", idle.field("in_call"))
        assertEquals("false", idle.field("app_in_foreground"))
        assertEquals("false", idle.field("microphone_permission"))
        assertEquals("realtime", idle.field("mode"))

        call.start()
        val active = call.controls.execute(call.id, 0, "status", false)
        assertEquals("true", active.field("in_call"))
        assertEquals("listening", active.field("state"))
        assertEquals(call.id.toString(), active.field("conversation_id"))
    }

    @Test
    fun statusOnlyShowsTheOwningConversationEvenAfterFailure() = runTest {
        val call = Fixture(this)
        val other = Uuid.random()
        call.mode = VoiceCallEngineMode.CODEX_REALTIME
        call.start()
        call.mode = VoiceCallEngineMode.CASCADED

        for (phase in listOf(VoiceCallPhase.LISTENING, VoiceCallPhase.FAILED)) {
            call.ui = call.ui.copy(phase = phase)
            val hidden = call.controls.execute(other, call.controls.generation, "status", false)
            assertEquals("false", hidden.field("in_call"))
            assertEquals("standard", hidden.field("mode"))
            assertEquals("idle", hidden.field("state"))
            assertEquals(JsonNull, hidden["conversation_id"])

            val own = call.controls.execute(call.id, call.controls.generation, "status", false)
            assertEquals(phase.isActive.toString(), own.field("in_call"))
            assertEquals(if (phase.isActive) "realtime" else "standard", own.field("mode"))
            assertEquals(phase.name.lowercase(), own.field("state"))
            assertEquals(call.id.toString(), own.field("conversation_id"))
        }
    }

    @Test
    fun standardHangupWaitsForTtsAndHandlesSilentAndStalledTurns() = runTest {
        val call = Fixture(this)
        call.start()
        val turn = call.controls.beginCascadedTurn()
        call.controls.onCascadedText()
        assertEquals("ending_after_playback", call.action("end"))
        call.controls.onCascadedTurnCompleted()
        advanceTimeBy(1_000)
        assertEquals(0, call.ends)
        call.controls.onCascadedPlaybackDrained(turn)
        assertEquals(1, call.ends)

        call.start()
        call.controls.beginCascadedTurn()
        call.action("end")
        call.controls.onCascadedTurnCompleted()
        advanceTimeBy(799)
        assertEquals(1, call.ends)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, call.ends)

        call.start()
        call.controls.beginCascadedTurn()
        call.action("end")
        advanceTimeBy(9_000)
        runCurrent()
        assertEquals(3, call.ends)
    }

    @Test
    fun replyDuringTemporaryFocusLossFinishesWithoutSpeechAndResumesOnlyAutoListening() = runTest {
        for ((muted, mode, ready) in listOf(
            Triple(false, VoiceCallInterruptMode.AUTO, true),
            Triple(true, VoiceCallInterruptMode.AUTO, true),
            Triple(false, VoiceCallInterruptMode.PUSH_TO_TALK, true),
            Triple(false, VoiceCallInterruptMode.AUTO, false),
        )) {
            val call = Fixture(this)
            call.start()
            val state = MutableStateFlow(call.ui.copy(
                phase = VoiceCallPhase.THINKING, isMuted = muted, interruptMode = mode,
            ))
            var resumes = 0
            val recognizer = object : CascadedSpeechRecognizer {
                override fun startListening(initiallyPaused: Boolean) = Unit
                override fun pauseListening() = Unit
                override fun resumeListening() { resumes++ }
                override fun stopAndRelease() = Unit
            }
            val manager = ReflectionFixture.allocate<VoiceCallSessionManager>()
            ReflectionFixture.set(manager, "_uiState", state)
            ReflectionFixture.set(manager, "controls", call.controls)
            ReflectionFixture.set(manager, "cascadedPlaybackTurn", call.controls.beginCascadedTurn())
            ReflectionFixture.set(manager, "cascadedAssistantBuffer", StringBuilder("这里是回复"))
            ReflectionFixture.set(manager, "cascadedTranscriptLines", mutableListOf<VoiceCallTranscriptLine>())
            val patience = VoiceBargeInPatience().apply { confirm(0) }
            ReflectionFixture.set(manager, "patience", patience)
            ReflectionFixture.set(manager, "speechRecognizer", recognizer)
            ReflectionFixture.set(manager, "asrReady", ready)
            ReflectionFixture.set(manager, "activeTransport", ReflectionFixture.allocate<CascadedVoiceCallTransport>())
            ReflectionFixture.set(manager, "cascadedRouteController", ReflectionFixture.allocate<VoiceAudioRouteController>())
            VoiceCallSessionManager::class.java.getDeclaredMethod("handleCascadedAssistantCompleted").apply {
                isAccessible = true
            }.invoke(manager)
            assertEquals(if (ready) VoiceCallPhase.LISTENING else VoiceCallPhase.RECONNECTING, state.value.phase)
            assertEquals(0L, patience.floorMs)
            assertEquals(if (!muted && mode == VoiceCallInterruptMode.AUTO) 1 else 0, resumes)
        }
    }

    @Test
    fun backchannelFinalAfterPlaybackDoesNotStartAnotherUtterance() = runTest {
        val state = MutableStateFlow(VoiceCallUiState(phase = VoiceCallPhase.SPEAKING))
        val manager = ReflectionFixture.allocate<VoiceCallSessionManager>()
        ReflectionFixture.set(manager, "_uiState", state)
        ReflectionFixture.set(manager, "patience", VoiceBargeInPatience())
        ReflectionFixture.set(manager, "pacing", VoiceCompanion())
        ReflectionFixture.set(manager, "systemEndpoint", SystemSpeechEndpoint(this) { error("unexpected new turn") })
        val partial = VoiceCallSessionManager::class.java.getDeclaredMethod(
            "handleCascadedPartialTranscript", String::class.java, Boolean::class.javaObjectType,
        ).apply { isAccessible = true }
        partial.invoke(manager, "好的", null)
        state.value = state.value.copy(phase = VoiceCallPhase.LISTENING)
        partial.invoke(manager, "好的。", null)
        VoiceCallSessionManager::class.java.getDeclaredMethod("handleSystemSegment", CascadedTranscript::class.java).apply {
            isAccessible = true
        }.invoke(manager, CascadedTranscript("好的。", true))
        assertEquals(VoiceCallPhase.LISTENING, state.value.phase)
        assertEquals("", state.value.liveUserTranscript)
    }

    @Test
    fun systemNoMatchReleasesHearingWithoutApprovingThePendingTool() = runTest {
        val state = MutableStateFlow(VoiceCallUiState(phase = VoiceCallPhase.HEARING, liveUserTranscript = "好"))
        val manager = ReflectionFixture.allocate<VoiceCallSessionManager>()
        ReflectionFixture.set(manager, "_uiState", state)
        ReflectionFixture.set(manager, "systemEndpoint", SystemSpeechEndpoint(this) { error("stale timer") })
        ReflectionFixture.set(manager, "pendingToolAtSpeechStart", UIMessagePart.Tool("pending", "web_search", "{}"))
        VoiceCallSessionManager::class.java.getDeclaredMethod("handleSystemSegment", CascadedTranscript::class.java).apply {
            isAccessible = true
        }.invoke(manager, CascadedTranscript.system(null, "好"))
        assertEquals(VoiceCallPhase.LISTENING, state.value.phase)
        assertEquals("", state.value.liveUserTranscript)
    }

    @Test
    fun previousTaskCompletionDoesNotReplaceSpeechDuringBargeIn() = runTest {
        val call = Fixture(this)
        call.start()
        val hearing = call.ui.copy(phase = VoiceCallPhase.HEARING, liveUserTranscript = "还有一件事")
        val state = MutableStateFlow(hearing)
        val manager = ReflectionFixture.allocate<VoiceCallSessionManager>()
        ReflectionFixture.set(manager, "_uiState", state)
        ReflectionFixture.set(manager, "controls", call.controls)
        ReflectionFixture.set(manager, "cascadedPlaybackTurn", call.controls.beginCascadedTurn())
        ReflectionFixture.set(manager, "cascadedAssistantBuffer", StringBuilder("上一轮结果"))
        ReflectionFixture.set(manager, "activeTransport", ReflectionFixture.allocate<CascadedVoiceCallTransport>())
        VoiceCallSessionManager::class.java.getDeclaredMethod("handleCascadedAssistantCompleted").apply {
            isAccessible = true
        }.invoke(manager)
        assertEquals(hearing, state.value)
    }

    @Test
    fun realtimeHangupWaitsForAudioAndResetsItsBufferWhenPlaybackResumes() = runTest {
        val call = Fixture(this)
        call.mode = VoiceCallEngineMode.CODEX_REALTIME
        call.start()
        call.controls.onRealtimeAudioLevel(0.2f)
        call.action("end")
        call.controls.onRealtimeOutputFinished()
        advanceTimeBy(1_200)
        assertEquals(0, call.ends)
        call.controls.onRealtimeAudioLevel(0f)
        advanceTimeBy(800)
        call.controls.onRealtimeAudioLevel(0.2f)
        advanceTimeBy(300)
        assertEquals(0, call.ends)
        call.controls.onRealtimeAudioLevel(0f)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, call.ends)

        call.start()
        call.action("end")
        advanceTimeBy(4_800)
        runCurrent()
        assertEquals(2, call.ends)
    }

    @Test
    fun immediateHangupAndRedialInvalidateOldTimersAndPlaybackEvents() = runTest {
        val call = Fixture(this)
        assertEquals("not_in_call", call.action("end"))
        call.start()
        val oldGeneration = call.controls.generation
        val oldTurn = call.controls.beginCascadedTurn()
        call.action("end")
        assertEquals("ended", call.action("end", immediate = true))
        assertEquals(1, call.ends)
        call.start()
        call.controls.onCascadedPlaybackDrained(oldTurn)
        assertEquals("stale_call", call.controls.execute(call.id, oldGeneration, "end", true).field("result"))
        advanceTimeBy(10_000)
        assertEquals(1, call.ends)
        assertTrue(call.ui.phase.isActive)
    }

    @Test
    fun toolStaysResidentAndDefaultsToGracefulEnd() = runTest {
        var immediateReceived: Boolean? = null
        val tool = createVoiceCallTool { action, immediate ->
            immediateReceived = immediate
            voiceCallResult(action)
        }
        for (profile in MainAgentToolProfile.entries) {
            assertEquals(listOf(tool), ToolProfileFilter.filter(listOf(tool), profile).tools)
        }
        assertTrue(ToolExposureState.isResidentTool(tool.name, null))
        val args = Json.parseToJsonElement("""{"action":"end","reason":"道别"}""")
        val result = tool.execute(args).single() as UIMessagePart.Text
        assertEquals("end", Json.parseToJsonElement(result.text).jsonObject.field("result"))
        assertEquals(false, immediateReceived)
        val invalid = tool.execute(Json.parseToJsonElement("""{"action":"end","immediate":"true"}"""))
            .single() as UIMessagePart.Text
        assertFalse(Json.parseToJsonElement(invalid.text).jsonObject.field("ok").toBoolean())
    }

    private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content

    private inner class Fixture(scope: CoroutineScope) {
        val id = Uuid.random()
        var ui = VoiceCallUiState()
        var foreground = true
        var microphone = true
        var mode = VoiceCallEngineMode.CASCADED
        var invited: Uuid? = null
        var starts = 0
        var ends = 0
        val controls = VoiceCallControls(
            scope = scope,
            state = { ui },
            selectedMode = { mode },
            isForeground = { foreground },
            hasMicrophonePermission = { microphone },
            postInvite = {
                invited = it
                true
            },
            start = ::start,
            end = ::end,
        )

        fun start(conversationId: Uuid = id) {
            starts++
            controls.reset()
            ui = VoiceCallUiState(
                conversationId = conversationId,
                phase = VoiceCallPhase.LISTENING,
                callEngineMode = mode,
                isRealtimeFullDuplex = mode == VoiceCallEngineMode.CODEX_REALTIME,
            )
        }

        private fun end() {
            ends++
            controls.reset()
            ui = VoiceCallUiState()
        }

        fun action(action: String, conversationId: Uuid = id, immediate: Boolean = false): String =
            controls.execute(conversationId, controls.generation, action, immediate).field("result")
    }
}
