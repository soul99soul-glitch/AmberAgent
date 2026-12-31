package app.amber.feature.voice

import app.amber.ai.provider.GoogleAuthMode
import app.amber.ai.provider.ProviderSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
import okhttp3.ResponseBody.Companion.toResponseBody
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
            "wss://example.com", "test", GeminiLiveModel.STANDARD, GeminiLiveVoice.PUCK,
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
    fun `protocol complies with gemini live 1 schema without deprecated media field`() {
        val standardSetup = json.parseToJsonElement(
            GeminiLiveProtocol.buildSetupFrame(
                model = GeminiLiveModel.STANDARD,
                voice = GeminiLiveVoice.KORE,
                instructions = "You are Amber.",
                resumptionHandle = null,
            ),
        ).jsonObject["setup"]!!.jsonObject

        assertEquals("models/gemini-live-1", standardSetup["model"]!!.jsonPrimitive.content)
        val genCfg = standardSetup["generationConfig"]!!.jsonObject
        assertEquals("MINIMAL", genCfg["thinkingConfig"]!!.jsonObject.string("thinkingLevel"))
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
                model = GeminiLiveModel.THINKING,
                voice = GeminiLiveVoice.ZEPHYR,
                instructions = "You are Amber.",
                resumptionHandle = "resume-handle-99",
            ),
        ).jsonObject["setup"]!!.jsonObject
        assertEquals(
            "MEDIUM",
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
            GeminiLiveProtocol.buildToolResponseFrame("c1", "delegate_to_main_brain", "ok", GeminiLiveModel.STANDARD),
        ).jsonObject["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray[0].jsonObject
        assertEquals("WHEN_IDLE", stdToolResp["scheduling"]!!.jsonPrimitive.content)

        val thinkToolResp = json.parseToJsonElement(
            GeminiLiveProtocol.buildToolResponseFrame("c2", "delegate_to_main_brain", "ok", GeminiLiveModel.THINKING),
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
                model = GeminiLiveModel.STANDARD,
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
            socket.deliver("""{"toolCall":{"functionCalls":[{"id":"tune","name":"set_voice_companion_mode","args":{"enabled":true,"intervalSeconds":0,"next_in_seconds":30}}]}}""")
            yield()
            assertTrue(socket.sent.last().contains("\"remaining_minutes\":30"))
            assertTrue(socket.sent.last().contains("\"quietMode\":true"))
            assertTrue(socket.sent.last().contains("\"nextInSeconds\":30"))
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
    fun `voice settings exposes all 9 gemini native voices and keeps backward compatibility`() {
        assertEquals(
            listOf("Fola", "Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Zephyr", "Orus"),
            GeminiLiveVoice.entries.map { it.wireId },
        )
        assertEquals(GeminiLiveVoice.FOLA, AndroidVoiceSettings().geminiLiveVoice)
        assertEquals(GeminiLiveModel.STANDARD, AndroidVoiceSettings().geminiLiveModel)
        val old = json.decodeFromString<AndroidVoiceSettings>(
            """{"geminiLiveModel":"gemini-3.8-live-extended-thinking","geminiLiveVoice":"Kore"}""",
        )
        assertEquals(GeminiLiveModel.THINKING, old.geminiLiveModel)
        assertEquals(GeminiLiveVoice.KORE, old.geminiLiveVoice)
        val settings = AndroidVoiceSettings(
            callEngineMode = VoiceCallEngineMode.GEMINI_LIVE,
            lastRealtimeEngineMode = VoiceCallEngineMode.GEMINI_LIVE,
            geminiLiveModel = GeminiLiveModel.THINKING,
            geminiLiveVoice = GeminiLiveVoice.AOEDE,
        )
        val roundTripped = json.decodeFromString<AndroidVoiceSettings>(json.encodeToString(settings))
        assertEquals(VoiceCallEngineMode.GEMINI_LIVE, roundTripped.callEngineMode)
        assertTrue(roundTripped.callEngineMode.isRealtime)
        assertEquals(GeminiLiveModel.THINKING, roundTripped.geminiLiveModel)
        assertEquals(GeminiLiveVoice.AOEDE, roundTripped.geminiLiveVoice)
    }

    @Test
    fun nativeLiveKeepsMicAndFastToolsOpenUntilTaskAndGoodbyeDrain() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val connector = FakeGeminiWebSocketConnector()
            val audio = FakeGeminiAudioEngine()
            val task = CompletableDeferred<String>()
            val prompts = mutableListOf<String>()
            val captions = mutableListOf<String>()
            var sent = 0
            var ended = false
            val transport = GeminiLiveVoiceTransport(
                "wss://test", "key", GeminiLiveModel.DEFAULT, GeminiLiveVoice.DEFAULT,
                connector, audio, object : CodexRealtimeDelegationExecutor {
                    override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String {
                        prompts.add(prompt)
                        return task.await()
                    }
                    override fun cancelActiveDelegation() = Unit
                }, "Amber", scope = work,
                dashScope = DashScopeVoiceOptions(model = DashScopeVoiceOptions.LIVE, workspaceId = "ws-a"),
                sendToChat = { _, active ->
                    if (active()) sent++
                    voiceChatReceipt("sent", kotlin.uuid.Uuid.random())
                },
                ending = { true },
            )
            transport.attach(VoiceCallTransportCallbacks(
                onAssistantTextDelta = {}, onAssistantTurnCompleted = {}, onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> }, onSessionEnded = { ended = true },
                onUserTurnCompleted = { error("Live has no authoritative input transcript") },
                onCaptionSaved = { _, text -> captions += text }, onAssistantTranscriptCompleted = { captions += it },
            ))
            transport.start()
            val socket = connector.sockets.single()
            assertEquals(mapOf("Authorization" to "Bearer key"), connector.headersSeen)
            assertTrue(audio.started)
            socket.deliver("""{"type":"session.input_transcript.delta","delta":"帮我查一下"}""")
            repeat(2) { socket.deliver("""{"type":"session.delegation.created","delegation_id":"d1","summary":"查天气"}""") }
            assertEquals(listOf("查天气"), prompts)
            assertEquals(listOf("帮我查一下"), captions)
            audio.onCapturedPcmFrame!!.invoke(byteArrayOf(1, 2), 0.4f)
            assertTrue(socket.sent.last().contains("session.input_audio.append"))
            socket.deliver("""{"type":"session.output_audio.delta","delta":"AQI="}""")
            assertEquals(1, audio.enqueuedChunks.size)
            val fast = """{"type":"session.event","event":{"type":"response.function_call_arguments.done","call_id":"c1","name":"send_to_chat","arguments":{"content":"资料"}}}"""
            repeat(2) { socket.deliver(fast) }
            assertEquals(1, sent)
            assertTrue(socket.sent.last().contains("function_call_output"))
            assertFalse(task.isCompleted)
            task.complete("晴")
            assertTrue(socket.sent.last().contains("session.commentary.append"))
            assertTrue(socket.sent.last().contains("d1"))
            assertFalse(socket.sent.any { it.contains("response.create") })
            audio.playbackFrames = VoicePlaybackFrames(1, 10)
            socket.deliver("""{"type":"session.output_transcript.delta","delta":"晚安"}""")
            connector.serverClosures.single()(1000, "")
            assertFalse(ended)
            assertFalse(audio.stopped)
            assertEquals("晚安", captions.last())
            audio.playbackFrames = VoicePlaybackFrames(10, 10)
            kotlinx.coroutines.withTimeout(2000) { while (!ended) kotlinx.coroutines.delay(20) }
            transport.stop()
            assertTrue(audio.stopped)
        } finally {
            work.cancel()
        }
    }

    @Test
    fun duplexCreatesUnstoredInteractionOnCustomOrigin() = runBlocking {
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https://proxy.test/prefix/v1beta/interactions", request.url.toString())
            assertEquals("POST", request.method)
            assertEquals("key", request.header("x-goog-api-key"))
            val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertEquals("false", json.parseToJsonElement(body).jsonObject.string("store"))
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body("""{"id":"interaction"}""".toResponseBody()).build()
        }.build()
        val connector = OkHttpGeminiLiveWebSocketConnector(client)
        val url = GeminiLiveEndpointResolver.callEndpoint("proxy.test/prefix/v1beta/interactions/live", true)
        val request = RealtimeVoiceWire(null, "Amber", true, true).interaction("Fola")
        assertEquals("interaction", connector.createInteraction(url, "key", request))
    }

    @Test
    fun duplexUsesInteractionAndRejectsTextButReturnsFunctionResults() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val connector = FakeGeminiWebSocketConnector()
            val audio = FakeGeminiAudioEngine()
            val url = GeminiLiveEndpointResolver.callEndpoint("proxy.test/gemini/v1beta", true)
            assertEquals("wss://proxy.test/gemini/v1beta/interactions/live", url)
            val transport = GeminiLiveVoiceTransport(
                url, "key", GeminiLiveModel.DUPLEX, GeminiLiveVoice.KORE, connector, audio,
                object : CodexRealtimeDelegationExecutor {
                    override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit) = "查到了"
                    override fun cancelActiveDelegation() = Unit
                }, "Amber", scope = work, customVoice = "voicekey_private",
                createInteraction = { endpoint, key, request ->
                    assertEquals(url, endpoint)
                    assertEquals("key", key)
                    assertTrue(request.contains("gemini-live-duplex-1"))
                    assertTrue(request.contains("Fola"))
                    assertFalse(request.contains("voicekey_private"))
                    "i-1"
                },
            )
            val finished = CompletableDeferred<Unit>()
            transport.attach(VoiceCallTransportCallbacks(
                onAssistantTextDelta = {}, onAssistantTurnCompleted = {}, onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> }, onSessionEnded = { finished.complete(Unit) },
                onConnectionClosed = { error("A completed interaction must not reconnect") },
            ))
            transport.start()
            val socket = connector.sockets.single()
            assertFalse(transport.acceptsText)
            assertTrue(socket.sent.single().contains("interaction.connect"))
            val resume = checkNotNull(transport.resumeToken())
            assertEquals("i-1", resume.forConnection(url, GeminiLiveModel.DUPLEX, "key"))
            assertNull(resume.forConnection(url, GeminiLiveModel.STANDARD, "key"))
            assertNull(resume.forConnection("wss://other", GeminiLiveModel.DUPLEX, "key"))
            assertNull(resume.forConnection(url, GeminiLiveModel.DUPLEX, "other"))
            assertTrue(runCatching { transport.injectContext("回执") }.isFailure)
            assertTrue(runCatching { transport.submitUserUtterance("文字") }.isFailure)
            assertEquals(1, socket.sent.size)
            audio.onCapturedPcmFrame!!.invoke(byteArrayOf(2, 3), 0.4f)
            assertTrue(socket.sent.last().contains("input.audio.append"))
            socket.deliver("""{"event_type":"function_call","call_id":"a","name":"delegate_to_main_brain","arguments":{"task":"查天气"}}""")
            assertTrue(socket.sent.last().contains("function_result"))
            assertTrue(socket.sent.last().contains("查到了"))
            assertFalse(socket.sent.any { it.contains("clientContent") || it.contains("realtimeInput") })
            audio.playbackFrames = VoicePlaybackFrames(0, 30)
            socket.deliver("""{"event_type":"interaction.completed"}""")
            connector.serverClosures.single()(1000, "")
            assertFalse(finished.isCompleted)
            assertFalse(audio.stopped)
            audio.playbackFrames = VoicePlaybackFrames(30, 30)
            kotlinx.coroutines.withTimeout(2000) { finished.await() }
            transport.stop()
        } finally {
            work.cancel()
        }
    }

    private fun testTransport(
        scope: CoroutineScope, connector: FakeGeminiWebSocketConnector, audio: FakeGeminiAudioEngine,
        dash: DashScopeVoiceOptions?, nowMs: () -> Long = { 0L },
    ) = GeminiLiveVoiceTransport(
        "wss://test", "key", if (dash == null) GeminiLiveModel.DUPLEX else GeminiLiveModel.DEFAULT,
        GeminiLiveVoice.DEFAULT, connector, audio, object : CodexRealtimeDelegationExecutor {
            override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit) = ""
            override fun cancelActiveDelegation() = Unit
        }, "Amber", scope = scope, dashScope = dash, createInteraction = { _, _, _ -> "i-test" }, nowMs = nowMs,
    )

    @Test
    fun dashScopeOnlyCompletedTranscriptCanApprove() = runTest {
        val pending = PendingVoiceInteraction.ToolApproval("id", "tool", "测试", false)
        for (completed in listOf(false, true)) {
            val connector = FakeGeminiWebSocketConnector().apply { sendSessionCreated = true }
            val transport = testTransport(backgroundScope, connector, FakeGeminiAudioEngine(), DashScopeVoiceOptions())
            var approvals = 0
            val saved = mutableListOf<String>()
            transport.attach(VoiceCallTransportCallbacks(
                onAssistantTextDelta = {}, onAssistantTurnCompleted = {}, onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> },
                onCaptionSaved = { _, text -> saved += text },
                onUserTurnCompleted = {
                    if (VoiceInteractiveDecisionMatcher.match(it, pending) is VoiceDecisionMatch.Approve) approvals++
                },
            ))
            transport.start()
            val socket = connector.sockets.single()
            socket.deliver("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"u","text":"可","stash":"以"}""")
            if (completed) repeat(2) {
                socket.deliver("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"可以"}""")
            }
            connector.serverClosures.single()(1006, "")
            testScheduler.runCurrent()
            assertTrue(socket.closed)
            assertEquals(if (completed) 1 else 0, approvals)
            assertEquals(if (completed) emptyList() else listOf("可以"), saved)
        }
    }

    @Test
    fun mutedDuplexAndLiveSendSilenceAndOnlyCloseOnHangup() = runTest {
        for (dash in listOf(null, DashScopeVoiceOptions(model = DashScopeVoiceOptions.LIVE, workspaceId = "w"))) {
            for (reconnect in listOf(false, true)) {
                val connector = FakeGeminiWebSocketConnector()
                val audio = FakeGeminiAudioEngine()
                val transport = testTransport(backgroundScope, connector, audio, dash) { testScheduler.currentTime }
                transport.start()
                val socket = connector.sockets.single()
                testScheduler.advanceTimeBy(150)
                audio.onCapturedPcmFrame!!.invoke(byteArrayOf(1, 2), 0.1f)
                testScheduler.advanceTimeBy(51)
                assertEquals(1, socket.sent.count { "audio.append" in it })
                testScheduler.advanceTimeBy(200)
                assertEquals(2, socket.sent.count { "audio.append" in it })
                transport.setInputMuted(true)
                testScheduler.advanceTimeBy(400)
                val frames = socket.sent.filter { it.contains("audio.append") }.drop(2)
                assertEquals(2, frames.size)
                val key = if (dash == null) "data" else "audio"
                for (frame in frames) {
                    val pcm = Base64.decode(json.parseToJsonElement(frame).jsonObject.string(key)!!)
                    assertTrue(pcm.contentEquals(ByteArray(6400)))
                }
                if (reconnect) {
                    connector.serverClosures.single()(1006, "")
                    testScheduler.runCurrent()
                }
                transport.stop()
                val close = if (dash == null) "interaction.complete" else "session.close"
                assertEquals(if (reconnect) 0 else 1, socket.sent.count { close in it })
                if (!reconnect && dash == null) assertEquals("""{"event_type":"interaction.complete"}""", socket.sent.last())
                assertTrue(socket.closed)
            }
        }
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
            if (autoSetup() && text.contains("session.update")) onMessage("""{"type":"session.updated"}""")
            if (autoSetup() && text.contains("interaction.connect")) onMessage("""{"event_type":"interaction.connected"}""")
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
        var sendSessionCreated = false
        var autoRespondSetup = true
        var headersSeen = emptyMap<String, String>()

        override suspend fun connect(
            url: String,
            headers: Map<String, String>,
            onTextMessage: (String) -> Unit,
            onClosed: (code: Int, reason: String) -> Unit,
            onFailure: (Throwable) -> Unit,
        ): GeminiLiveWebSocketSession {
            headersSeen = headers
            val socket = FakeGeminiSocket(onTextMessage) { autoRespondSetup }
            sockets += socket
            serverClosures += onClosed
            if (sendSessionCreated) onTextMessage("""{"type":"session.created"}""")
            return socket
        }
    }

    private class FakeGeminiAudioEngine : GeminiLiveAudioEngine {
        override var playbackFrames: VoicePlaybackFrames? = null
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
