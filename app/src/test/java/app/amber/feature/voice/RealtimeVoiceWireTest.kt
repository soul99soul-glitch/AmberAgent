package app.amber.feature.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class RealtimeVoiceWireTest {
    private val options = DashScopeVoiceOptions(model = DashScopeVoiceOptions.LIVE, workspaceId = "ws-01")
    private fun wire(dash: DashScopeVoiceOptions?) = RealtimeVoiceWire(dash, "历史与人设", true, true)
    private fun session(wire: RealtimeVoiceWire) = Json.parseToJsonElement(wire.session()).jsonObject.getValue("session").jsonObject

    @Test fun duplexAndDashScopeExposeTimingButOnlyDashScopeAcceptsPrompts() {
        val duplex = wire(null)
        assertFalse(duplex.acceptsText)
        assertTrue(wire(options).acceptsText)
        for (setup in listOf(Json.parseToJsonElement(duplex.interaction("test")).jsonObject, session(wire(options)))) {
            val tool = setup.getValue("tools").jsonArray.single { it.jsonObject.string("name") == "set_voice_companion_mode" }
            val properties = tool.jsonObject.getValue("parameters").jsonObject.getValue("properties").jsonObject
            for (key in listOf("intervalSeconds", "nextInSeconds")) {
                assertEquals("integer", properties.getValue(key).jsonObject.string("type"))
            }
        }
    }

    @Test
    fun liveRoutesByWorkspaceAndLeavesCustomVoicesIntact() {
        assertEquals("wss://ws-01.cn-beijing.maas.aliyuncs.com/api-ws/v1/live?model=qwen-audio-3.1-live", options.socketUrl())
        assertEquals(9, options.voices.size)
        assertEquals("yunshu", options.effectiveVoice)
        val live = wire(options.copy(voice = "my_private_voice"))
        val setup = session(live)
        assertEquals("my_private_voice", setup.string("voice"))
        assertEquals("qwen-audio-4.0-realtime-preview", setup.string("model"))
        assertEquals("duplex", setup.getValue("turn_detection").jsonObject.string("type"))
        assertEquals("client", setup.getValue("delegation").jsonObject.string("type"))
        val names = setup.getValue("tools").jsonArray.map { it.jsonObject.string("name") }
        assertTrue("send_to_chat" in names)
        assertFalse(GeminiLiveProtocol.DELEGATION_TOOL_NAME in names)
        assertTrue(live.parse("""{"type":"session.updated"}""", false).single().setupComplete)
        assertTrue(live.progress("d", "处理中").contains("session.thinking.append"))
        assertTrue(live.result("d", GeminiLiveProtocol.DELEGATION_TOOL_NAME, "取消", false).contains("error"))
    }

    @Test
    fun endpointDefaultsAndValidation() {
        assertTrue(runCatching { options.copy(workspaceId = "").socketUrl() }.isFailure)
        assertTrue(runCatching { options.copy(workspaceId = "ws@host").socketUrl() }.isFailure)
        val proxy = options.copy(workspaceId = "", baseUrl = "proxy.test:8443/relay/api-ws/v1/live")
        assertEquals("wss://proxy.test:8443/relay/api-ws/v1/live?model=qwen-audio-3.1-live", proxy.socketUrl())
        assertFalse(DashScopeVoiceOptions.official("dashscope.aliyuncs.com.example"))
        assertTrue(DashScopeVoiceOptions.official("ws-01.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"))
        for (value in listOf("proxy.test?key=oops", "https://user:key@proxy.test", "host/path?api_key=bad")) {
            assertTrue(runCatching { options.copy(baseUrl = value).socketUrl() }.isFailure)
            assertTrue(runCatching { GeminiLiveEndpointResolver.callEndpoint(value, false) }.isFailure)
        }
        val settings = AndroidVoiceSettings().withRealtimeOption("dashScopeBaseUrl", "proxy.test")
            .withRealtimeOption("dashScopeBaseUrl", "")
        assertEquals("wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen-audio-3.1-realtime-flash", settings.dashScopeVoice.socketUrl())
        assertFalse(GeminiLiveEndpointResolver.callEndpoint("", false).contains("?"))
    }

    @Test
    fun realtimeWaitsForCreationAndOnlyRetriesRejectedSemanticVadOnce() {
        val audio = wire(DashScopeVoiceOptions())
        assertTrue(audio.parse("""{"type":"session.created"}""", false).single().updateSession)
        val setup = session(audio)
        assertEquals("smart_turn_v2", setup.getValue("turn_detection").jsonObject.string("type"))
        assertTrue(setup.getValue("tools").jsonArray.first().jsonObject.containsKey("function"))
        val error = """{"type":"error","error":{"message":"unsupported smart_turn"}}"""
        assertTrue(audio.parse(error, false).single().updateSession)
        assertEquals("server_vad", session(audio).getValue("turn_detection").jsonObject.string("type"))
        assertNotNull(audio.parse(error, false).single().errorMessage)
        val omni = session(wire(DashScopeVoiceOptions(model = DashScopeVoiceOptions.OMNI)))
        assertEquals("semantic_vad", omni.getValue("turn_detection").jsonObject.string("type"))
        val format = omni.getValue("audio").jsonObject
        assertEquals("Tina", format.getValue("output").jsonObject.string("voice"))
        assertEquals("16000", format.getValue("input").jsonObject.getValue("format").jsonObject.string("sample_rate"))
        assertEquals("qwen3-asr-flash-realtime", omni.getValue("input_audio_transcription").jsonObject.string("model"))
    }

    @Test
    fun overlappingItemIdsStayIndependentAndFinalReplacesStash() {
        val rt = wire(DashScopeVoiceOptions())
        fun caption(body: String) = rt.parse(body, true).single().caption!!
        caption("""{"type":"response.audio_transcript.delta","item_id":"a","delta":"一"}""")
        caption("""{"type":"response.audio_transcript.delta","item_id":"b","delta":"二"}""")
        caption("""{"type":"conversation.item.input_audio_transcription.text","item_id":"a","text":"前","stash":"错"}""")
        assertEquals("二", caption("""{"type":"response.audio_transcript.done","item_id":"b"}""").text)
        assertEquals("前对", caption("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"a","transcript":"前对"}""").text)
        assertEquals("一", caption("""{"type":"response.audio_transcript.done","item_id":"a"}""").text)
        assertTrue(rt.parse("""{"type":"response.audio_transcript.done","item_id":"a","transcript":"一"}""", true).isEmpty())
        assertTrue(rt.pending().isEmpty())
    }

    @Test
    fun dashScopeDoneOrEmptyCompletedCannotPromoteStash() {
        val rt = wire(DashScopeVoiceOptions())
        val prefix = "conversation.item.input_audio_transcription"
        rt.parse("""{"type":"$prefix.delta","item_id":"u","stash":"可以"}""", true)
        assertTrue(rt.parse("""{"type":"$prefix.done","item_id":"u","transcript":"可以"}""", true).isEmpty())
        assertTrue(rt.parse("""{"type":"$prefix.completed","item_id":"u","transcript":""}""", true).isEmpty())
        assertTrue(rt.pending().isEmpty())
    }

    @Test
    fun duplexBatchInterimNeverLeaksIntoFinal() {
        val duplex = wire(null)
        val events = duplex.parse("""{"events":[
          {"event_type":"interaction.connected"},
          {"event_type":"output.transcript.start","transcript_id":"u","source":"user"},
          {"event_type":"output.transcript.delta","transcript_id":"u","text":"旧","transcription_type":"interim"},
          {"event_type":"output.transcript.delta","transcript_id":"m","source":"model","text":"是"},
          {"event_type":"output.transcript.delta","transcript_id":"u","text":"新"},
          {"event_type":"output.transcript.stop","transcript_id":"m"},
          {"event_type":"output.transcript.stop","transcript_id":"u"}]}""", false)
        assertEquals(listOf("是","新"), events.mapNotNull { it.caption }.filter { it.final }.map { it.text })
        assertTrue(duplex.pending().isEmpty())
        assertEquals("Fola", GeminiLiveModel.DUPLEX.voiceName(GeminiLiveVoice.KORE, "voice_custom"))
        assertEquals("Puck", GeminiLiveModel.DUPLEX.voiceName(GeminiLiveVoice.PUCK, ""))
        val setup = GeminiLiveProtocol.buildSetupFrame(GeminiLiveModel.THINKING, GeminiLiveVoice.KORE, "", customVoice = "voice_custom")
        assertTrue(setup.contains("\"voice\":\"voice_custom\""))
        assertTrue(setup.contains("models/gemini-live-1"))
    }
}
