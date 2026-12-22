package app.amber.feature.voice

import app.amber.ai.provider.GoogleAuthMode
import app.amber.ai.provider.ProviderSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
class GeminiLiveVoiceTransportTest {

    @Test
    fun `capture skips zero and stops once on a live recorder error only`() = runBlocking {
        val reads = ArrayDeque(listOf(4, 0, -6, 8))
        val frames = mutableListOf<Int>()
        var errors = 0
        var active = true
        captureGeminiLivePcm({ active }, { reads.removeFirst() }, { frames += it.size }, { errors++ })
        assertEquals(listOf(4), frames)
        assertEquals(1, errors)
        assertEquals(8, reads.single())
        captureGeminiLivePcm({ active }, { active = false; -6 }, { error("stopped") }, { errors++ })
        assertEquals(1, errors)
    }

    @Test
    fun `capture failure closes the call and releases audio once`() = runBlocking {
        val audio = FakeGeminiAudioEngine()
        val connector = FakeGeminiWebSocketConnector().apply { autoRespondSetup = true }
        val transport = GeminiLiveVoiceTransport(
            "wss://example.com", "test", GeminiLiveModel.GEMINI_3_8_LIVE, GeminiLiveVoice.PUCK,
            connector, audio, object : CodexRealtimeDelegationExecutor {
                override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit) = ""
                override fun cancelActiveDelegation() = Unit
            }, "test", scope = this,
        )
        var errors = 0
        transport.attach(VoiceCallTransportCallbacks(
            onAssistantTextDelta = {}, onAssistantTurnCompleted = {}, onAssistantTurnFailed = {},
            onStatusChanged = { _, _ -> }, onConnectionClosed = { errors++ },
        ))
        transport.start()
        val fail = checkNotNull(audio.onAudioError)
        fail("capture failed")
        fail("capture failed")
        yield()
        assertEquals(1, errors)
        assertTrue(audio.stopped)
        assertTrue(connector.sockets.single().closed)
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `endpoint resolver supports official url and custom proxies`() {
        val official = GeminiLiveEndpointResolver.buildWebSocketUrl(
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKey = "AIzaTestKey123",
        )
        assertEquals(
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=AIzaTestKey123",
            official,
        )

        val customProxy = GeminiLiveEndpointResolver.buildWebSocketUrl(
            baseUrl = "https://proxy.example.com/gemini/v1beta/",
            apiKey = "proxy-key",
        )
        assertEquals(
            "wss://proxy.example.com/gemini/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=proxy-key",
            customProxy,
        )

        assertEquals(
            "wss://[::1]:9443/custom/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?route=live&key=new",
            GeminiLiveEndpointResolver.buildWebSocketUrl("wss://[::1]:9443/custom/v1alpha?route=live&key=old", "new"),
        )
        val localHttp = GeminiLiveEndpointResolver.buildWebSocketUrl(
            baseUrl = "http://127.0.0.1:8080/v1alpha",
            apiKey = "local-key",
        )
        assertEquals(
            "ws://127.0.0.1:8080/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key=local-key",
            localHttp,
        )
    }

    @Test
    fun `credential resolver reuses configured Google API key provider and skips vertex or oauth`() {
        val vertex = ProviderSetting.Google(name = "Vertex", apiKey = "bad-vertex", vertexAI = true, enabled = true)
        val oauth = ProviderSetting.Google(name = "OAuth", apiKey = "oauth-ignored", authMode = GoogleAuthMode.GEMINI_CODE_ASSIST_OAUTH, enabled = true)
        val proxy = ProviderSetting.Google(
            name = "My Gemini Proxy",
            apiKey = "AIzaFirstKey, AIzaSecondKey",
            baseUrl = "https://gemini-proxy.internal/v1beta",
            enabled = true,
        )

        val resolved = GeminiLiveCredentialResolver.resolve(listOf(vertex, oauth, proxy))
        assertNotNull(resolved)
        assertEquals("My Gemini Proxy", resolved!!.name)
        assertEquals("AIzaFirstKey", resolved.apiKey)
        assertEquals("https://gemini-proxy.internal/v1beta", resolved.baseUrl)
    }

    @Test
    fun `inline key edits update the shared Google provider and trim whitespace`() {
        val google = ProviderSetting.Google(name = "Gemini Proxy", baseUrl = "https://gemini.example/v1beta")
        val providers = listOf(google)
        assertEquals(google, GeminiLiveCredentialResolver.editableProvider(providers, null))

        val edited = GeminiLiveCredentialResolver.updateApiKey(providers, google, "  test-key\n", false)
        assertEquals(google.copy(apiKey = "test-key"), edited.single())
        assertEquals("test-key", GeminiLiveCredentialResolver.resolve(edited)?.apiKey)
        val cleared = GeminiLiveCredentialResolver.updateApiKey(edited, google, " ", false)
        assertNull(GeminiLiveCredentialResolver.resolve(cleared))
        assertEquals(providers, cleared)

        assertTrue(GeminiLiveCredentialResolver.updateApiKey(emptyList(), google, " ", true).isEmpty())
        assertTrue(GeminiLiveCredentialResolver.updateApiKey(emptyList(), google, "test-key", false).isEmpty())
        assertEquals(edited, GeminiLiveCredentialResolver.updateApiKey(emptyList(), google, "test-key", true))

        val vertex = google.copy(vertexAI = true)
        assertEquals(listOf(vertex), GeminiLiveCredentialResolver.updateApiKey(listOf(vertex), google, "test-key", true))
    }

    @Test
    fun `protocol complies with gemini 3 8 live schema without deprecated media field`() {
        val standardSetup = json.parseToJsonElement(
            GeminiLiveProtocol.buildSetupFrame(
                model = GeminiLiveModel.GEMINI_3_8_LIVE,
                voice = GeminiLiveVoice.KORE,
                instructions = "You are Amber.",
                resumptionHandle = null,
            ),
        ).jsonObject["setup"]!!.jsonObject

        assertEquals("models/gemini-3.8-live", standardSetup["model"]!!.jsonPrimitive.content)
        val genCfg = standardSetup["generationConfig"]!!.jsonObject
        assertNull("gemini-3.8-live must omit thinkingConfig", genCfg["thinkingConfig"])
        assertEquals(
            "Kore",
            genCfg["speechConfig"]!!.jsonObject["voiceConfig"]!!.jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!.jsonPrimitive.content,
        )
        val decl = standardSetup["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray[0].jsonObject
        assertEquals(1, standardSetup["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray.size)
        assertEquals("delegate_to_main_brain", decl["name"]!!.jsonPrimitive.content)
        assertEquals("NON_BLOCKING", decl["behavior"]!!.jsonPrimitive.content)
        assertNotNull(standardSetup["contextWindowCompression"])
        assertNotNull(standardSetup["sessionResumption"])

        val thinkingSetup = json.parseToJsonElement(
            GeminiLiveProtocol.buildSetupFrame(
                model = GeminiLiveModel.GEMINI_3_8_LIVE_EXTENDED_THINKING,
                voice = GeminiLiveVoice.ZEPHYR,
                instructions = "You are Amber.",
                resumptionHandle = "resume-handle-99",
            ),
        ).jsonObject["setup"]!!.jsonObject
        assertEquals(
            "low",
            thinkingSetup["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject["thinkingLevel"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "resume-handle-99",
            thinkingSetup["sessionResumption"]!!.jsonObject["handle"]!!.jsonPrimitive.content,
        )

        val audioFrame = json.parseToJsonElement(
            GeminiLiveProtocol.buildRealtimeAudioFrame(byteArrayOf(1, 2, 3, 4)),
        ).jsonObject["realtimeInput"]!!.jsonObject
        assertNull("Deprecated media field must never be sent", audioFrame["media"])
        assertNull("Deprecated mediaChunks field must never be sent", audioFrame["mediaChunks"])
        assertEquals("audio/pcm;rate=16000", audioFrame["audio"]!!.jsonObject["mimeType"]!!.jsonPrimitive.content)

        val stdToolResp = json.parseToJsonElement(
            GeminiLiveProtocol.buildToolResponseFrame("c1", "delegate_to_main_brain", "ok", GeminiLiveModel.GEMINI_3_8_LIVE),
        ).jsonObject["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray[0].jsonObject
        assertEquals("WHEN_IDLE", stdToolResp["scheduling"]!!.jsonPrimitive.content)

        val thinkToolResp = json.parseToJsonElement(
            GeminiLiveProtocol.buildToolResponseFrame("c2", "delegate_to_main_brain", "ok", GeminiLiveModel.GEMINI_3_8_LIVE_EXTENDED_THINKING),
        ).jsonObject["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray[0].jsonObject
        assertNull("Extended thinking rejects tool scheduling config", thinkToolResp["scheduling"])
    }

    @Test
    fun `transport handles audio streaming interruption approval guard async delegation and goAway silent resume`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val connector = FakeGeminiWebSocketConnector()
            val audio = FakeGeminiAudioEngine()
            var awaitingApproval = false
            val delegationGate = CompletableDeferred<CodexRealtimeDelegationOutcome>()
            val delegationPrompts = mutableListOf<String>()
            var sends = 0
            val pendingSend = CompletableDeferred<Unit>()

            val executor = object : CodexRealtimeDelegationExecutor {
                override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String = ""
                override suspend fun executeDelegationWithOutcome(
                    itemId: String,
                    prompt: String,
                    onStatus: (String?) -> Unit,
                ): CodexRealtimeDelegationOutcome {
                    delegationPrompts += prompt
                    return delegationGate.await()
                }
                override fun cancelActiveDelegation() = Unit
            }

            val transport = GeminiLiveVoiceTransport(
                wsUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=unit-test-secret",
                apiKey = "unit-test-secret",
                model = GeminiLiveModel.GEMINI_3_8_LIVE,
                voice = GeminiLiveVoice.PUCK,
                webSocketConnector = connector,
                audioEngine = audio,
                delegationExecutor = executor,
                instructions = "你是 Amber",
                initialItems = listOf(CodexRealtimeInitialItem(CodexRealtimeInitialItem.Role.USER, "前文")),
                scope = scope,
                isAwaitingApproval = { awaitingApproval },
                companionControl = VoiceCompanion().let { pacing -> { name, args -> pacing.execute(name, args, 0L) } },
                sendToChat = { args, active ->
                    val body = args?.get("content")?.jsonPrimitive?.content
                    if (body == "取消") pendingSend.await() else assertEquals("资料", body)
                    if (active()) sends++
                    voiceChatReceipt("sent", kotlin.uuid.Uuid.random())
                },
            )

            val userDeltas = mutableListOf<String>()
            val assistantDeltas = mutableListOf<String>()
            val disconnects = mutableListOf<String?>()
            transport.attach(
                VoiceCallTransportCallbacks(
                    onAssistantTextDelta = { assistantDeltas += it },
                    onAssistantTurnCompleted = {},
                    onAssistantTurnFailed = {},
                    onStatusChanged = { _, _ -> },
                    onUserTranscriptDelta = { userDeltas += it },
                    onConnectionClosed = { disconnects += it.message },
                ),
            )

            // Auto-complete setup when first socket sends setup frame
            connector.autoRespondSetup = true
            transport.start()
            assertEquals(1, connector.sockets.size)
            assertTrue(audio.started)
            assertTrue(connector.sockets[0].sent[0].contains("initialHistoryInClientContent"))
            assertTrue(connector.sockets[0].sent[1].contains("\"turnComplete\":true"))

            val socket = connector.sockets.first()
            val declarations = json.parseToJsonElement(socket.sent[0]).jsonObject["setup"]!!.jsonObject["tools"]!!
                .jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray
            assertTrue(declarations.any { it.jsonObject["name"]?.jsonPrimitive?.content == "get_voice_companion_status" })
            socket.deliver("""{"toolCall":{"functionCalls":[{"id":"enable","name":"set_voice_companion_mode","args":{"enabled":true}}]}}""")
            yield()
            assertTrue(socket.sent.last().contains("\"remaining_minutes\":30"))
            val send = declarations.single { it.jsonObject["name"]?.jsonPrimitive?.content == "send_to_chat" }.jsonObject
            assertEquals("content", send["parameters"]!!.jsonObject["required"]!!.jsonArray.single().jsonPrimitive.content)
            socket.deliver("""{"toolCall":{"functionCalls":[{"id":"direct","name":"send_to_chat","args":{"content":"资料"}}]}}""")
            yield()
            val response = json.parseToJsonElement(socket.sent.last()).jsonObject["toolResponse"]!!
                .jsonObject["functionResponses"]!!.jsonArray.single().jsonObject
            assertEquals("direct", response["id"]!!.jsonPrimitive.content)
            assertEquals("true", response["response"]!!.jsonObject["visible"]!!.jsonPrimitive.content)
            assertNull(response["scheduling"])
            socket.deliver("""{"toolCall":{"functionCalls":[{"id":"direct","name":"send_to_chat","args":{"content":"资料"}}]}}""")
            yield()
            assertEquals(1, sends)
            socket.deliver("""{"toolCall":{"functionCalls":[{"id":"pending","name":"send_to_chat","args":{"content":"取消"}}]}}""")
            yield()
            socket.deliver("""{"toolCallCancellation":{"ids":["pending"]}}""")
            yield()
            pendingSend.complete(Unit)
            yield()
            assertEquals(1, sends)
            assertTrue(socket.sent.none { it.contains("pending") })
            assertTrue(delegationPrompts.isEmpty())

            // 1. Capture mic frame -> sent via realtimeInput.audio
            audio.onCapturedPcmFrame?.invoke(byteArrayOf(10, 20, 30, 40), 0.3f)
            assertTrue(connector.sockets[0].sent.any { it.contains("\"realtimeInput\"") && it.contains("audio/pcm;rate=16000") })

            // 2. Receive 24kHz audio + transcriptions + interruption
            val b64Audio = Base64.encode(byteArrayOf(5, 6, 7, 8))
            connector.sockets[0].deliver(
                """
                {
                  "serverContent": {
                    "inputTranscription": {"text": "帮我查天气"},
                    "outputTranscription": {"text": "好的我帮你查"},
                    "modelTurn": {"parts": [{"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "$b64Audio"}}]}
                  }
                }
                """.trimIndent(),
            )
            yield()
            assertEquals(listOf("帮我查天气"), userDeltas)
            assertEquals(listOf("好的我帮你查"), assistantDeltas)
            assertEquals(1, audio.enqueuedChunks.size)

            connector.sockets[0].deliver("""{"serverContent":{"interrupted":true}}""")
            yield()
            assertEquals(1, audio.clearCount)

            // 3. Approval guard suppresses delegation during pending tool confirmation
            awaitingApproval = true
            connector.sockets[0].deliver(
                """{"toolCall":{"functionCalls":[{"id":"call_blocked","name":"delegate_to_main_brain","args":{"prompt":"帮我删除文件"}}]}}""",
            )
            yield()
            assertTrue(delegationPrompts.isEmpty())
            assertTrue(connector.sockets[0].sent.any { it.contains("call_blocked") && it.contains("需要用户确认") })

            // 4. Normal NON_BLOCKING delegation + sessionResumptionUpdate + goAway silent resume
            awaitingApproval = false
            connector.sockets[0].deliver("""{"sessionResumptionUpdate":{"newHandle":"handle-abc-123","resumable":true}}""")
            connector.sockets[0].deliver(
                """{"toolCall":{"functionCalls":[{"id":"call_weather","name":"delegate_to_main_brain","args":{"prompt":"查明天上海天气"}}]}}""",
            )
            yield()
            assertEquals(listOf("查明天上海天气"), delegationPrompts)
            assertEquals("handle-abc-123", transport.latestResumptionHandle)

            // goAway arrives while delegation is in flight -> silent socket swap with resumptionHandle!
            connector.autoRespondSetup = false
            connector.sockets[0].deliver("""{"goAway":{"timeLeft":"30s"}}""")
            yield()
            assertEquals(2, connector.sockets.size)
            assertTrue(connector.sockets[1].sent.first().contains("handle-abc-123"))
            assertEquals("Silent goAway resume must not drop the call", 0, disconnects.size)

            // Completion before setup must wait, and old socket callbacks must be ignored.
            delegationGate.complete(CodexRealtimeDelegationOutcome("上海明天晴，20度。", producedVisibleTimelineReply = true))
            yield()
            assertEquals(1, connector.sockets[1].sent.size)
            connector.sockets[0].deliver("""{"setupComplete":{}}""")
            yield()
            assertEquals(1, connector.sockets[1].sent.size)
            connector.sockets[1].deliver("""{"setupComplete":{}}""")
            yield()
            yield()
            assertEquals(1, connector.sockets[1].sent.count { it.contains("realtimeInput") && it.contains("上海明天晴") })

            connector.sockets[1].deliver("""{"sessionResumptionUpdate":{"resumable":false}}""")
            yield()
            assertNull(transport.latestResumptionHandle)
            connector.sockets[1].deliver("""{"sessionResumptionUpdate":{"newHandle":"new-resume","resumable":true}}""")
            connector.sockets[1].deliver("""{"goAway":{"timeLeft":"30s"}}""")
            yield()
            assertEquals(3, connector.sockets.size)
            connector.sockets[2].deliver("""{"setupComplete":{}}""")
            yield()
            connector.serverClosures[2](1008, "  Model access denied\nKey unit-test-secret")
            yield()
            assertEquals("Gemini Live 连接已关闭（1008）：Model access denied Key [隐藏]", disconnects.single())
            assertTrue(connector.sockets[2].closed)
            assertTrue(audio.stopped)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `voice settings exposes all 8 gemini native voices and keeps backward compatibility`() {
        assertEquals(
            listOf("Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Zephyr", "Orus"),
            GeminiLiveVoice.entries.map { it.wireId },
        )
        val settings = AndroidVoiceSettings(
            callEngineMode = VoiceCallEngineMode.GEMINI_LIVE,
            lastRealtimeEngineMode = VoiceCallEngineMode.GEMINI_LIVE,
            geminiLiveModel = GeminiLiveModel.GEMINI_3_8_LIVE_EXTENDED_THINKING,
            geminiLiveVoice = GeminiLiveVoice.AOEDE,
        )
        val roundTripped = json.decodeFromString<AndroidVoiceSettings>(json.encodeToString(settings))
        assertEquals(VoiceCallEngineMode.GEMINI_LIVE, roundTripped.callEngineMode)
        assertTrue(roundTripped.callEngineMode.isRealtime)
        assertEquals(GeminiLiveModel.GEMINI_3_8_LIVE_EXTENDED_THINKING, roundTripped.geminiLiveModel)
        assertEquals(GeminiLiveVoice.AOEDE, roundTripped.geminiLiveVoice)
    }

    private class FakeGeminiSocket(
        private val onMessage: (String) -> Unit,
        private val autoSetup: () -> Boolean,
    ) : GeminiLiveWebSocketSession {
        val sent = mutableListOf<String>()
        var closed = false

        override fun sendText(text: String): Boolean {
            if (closed) return false
            sent += text
            if (autoSetup() && text.contains("\"setup\"")) {
                onMessage("""{"setupComplete":{}}""")
            }
            return true
        }

        override fun close(code: Int, reason: String) {
            closed = true
        }

        fun deliver(jsonText: String) {
            onMessage(jsonText)
        }
    }

    private class FakeGeminiWebSocketConnector : GeminiLiveWebSocketConnector {
        val sockets = mutableListOf<FakeGeminiSocket>()
        val serverClosures = mutableListOf<(Int, String) -> Unit>()
        var autoRespondSetup = true

        override suspend fun connect(
            url: String,
            headers: Map<String, String>,
            onTextMessage: (String) -> Unit,
            onClosed: (code: Int, reason: String) -> Unit,
            onFailure: (Throwable) -> Unit,
        ): GeminiLiveWebSocketSession {
            val socket = FakeGeminiSocket(onTextMessage) { autoRespondSetup }
            sockets += socket
            serverClosures += onClosed
            return socket
        }
    }

    private class FakeGeminiAudioEngine : GeminiLiveAudioEngine {
        override var onAudioError: ((String) -> Unit)? = null
        override var onCapturedPcmFrame: ((pcmBytes: ByteArray, inputLevel: Float) -> Unit)? = null
        override var onOutputLevelChanged: ((outputLevel: Float) -> Unit)? = null
        override var onRouteChanged: ((VoiceAudioRoute) -> Unit)? = null

        var started = false
        var stopped = false
        var clearCount = 0
        val enqueuedChunks = mutableListOf<ByteArray>()

        override fun start() { started = true }
        override fun enqueueOutputPcm(pcm24kBytes: ByteArray) { enqueuedChunks += pcm24kBytes }
        override fun clearPlaybackQueue() { clearCount++ }
        override fun setInputMuted(muted: Boolean) = Unit
        override fun setRemoteVolume(value: Double) = Unit
        override fun toggleSpeakerRoute() = Unit
        override fun currentAudioRoute(): VoiceAudioRoute = VoiceAudioRoute.SPEAKER
        override fun stop() { stopped = true }
    }
}
