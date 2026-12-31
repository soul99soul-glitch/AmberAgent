package app.amber.feature.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class CodexRealtimeSignalingClientTest {

    private val testCreds = CodexRealtimeCredentials(
        accessToken = "tok-live-secret-123",
        accountId = "acct_987654321",
        slotKey = CODEX_VOICE_AUTH_SLOT_ID,
    )

    private val sampleOfferSdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"

    private fun client(
        cache: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
        account: String = testCreds.accountId,
        voice: CodexRealtimeVoice = CodexRealtimeVoice.DEFAULT,
        attempts: MutableList<Pair<String, String>>? = null,
        handler: (String) -> CodexRealtimeHttpResponse,
    ) = CodexRealtimeSignalingClient(
        preferredModels = cache,
        voice = voice,
        credentialProvider = FakeCredProvider(testCreds.copy(accountId = account)),
        httpTransport = FakeHttpTransport { request ->
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val session = Json.parseToJsonElement(buffer.readUtf8()).jsonObject.getValue("session").jsonObject
            val model = session.getValue("model").jsonPrimitive.content
            val output = session["audio"]?.jsonObject?.getValue("output")?.jsonObject
            attempts?.add(model to (output?.getValue("voice")?.jsonPrimitive?.content ?: "omitted"))
            handler(model)
        },
        webSocketConnector = object : CodexRealtimeWebSocketConnector {
            override suspend fun connect(request: Request) = error("unexpected sideband")
        },
    )

    @Test fun voiceIdsRoundTripAndOlderSettingsKeepTheirSelection() {
        val mandarin = listOf("wutong", "yulan")
        val american = listOf("breeze", "ember", "juniper", "cove", "sol", "spruce", "bubbie", "maple")
        val legacy = american + listOf("arbor", "vale")
        val api = listOf("bailin", "tanyang", "halo", "vesper", "pearl", "quartz", "ripple", "willow", "stone", "aabha")
        assertEquals(mandarin + legacy + api, CodexRealtimeVoice.entries.map { it.wireId })
        val json = Json { coerceInputValues = true }
        for (voice in CodexRealtimeVoice.entries) {
            assertEquals(voice.wireId !in legacy, voice.requiresLive12)
            val raw = """{"codexRealtimeVoice":"${voice.wireId}"}"""
            assertEquals(voice, json.decodeFromString<AndroidVoiceSettings>(raw).codexRealtimeVoice)
            assertEquals(JsonPrimitive(voice.wireId).toString(), json.encodeToString(voice))
        }
        for (raw in listOf("{}", """{"codexRealtimeVoice":"unknown","systemSpeechSpeed":1.5}""")) {
            val settings = json.decodeFromString<AndroidVoiceSettings>(raw)
            assertEquals(CodexRealtimeVoice.COVE, settings.codexRealtimeVoice)
            if (raw != "{}") assertEquals(1.5, settings.systemSpeechSpeed, 0.0)
        }
    }

    @Test fun onlyNewVoicesFallBackToCoveOnLive11() = runBlocking {
        for (voice in CodexRealtimeVoice.entries) {
            val attempts = mutableListOf<Pair<String, String>>()
            val result = client(voice = voice, attempts = attempts) { model ->
                if (model == "gpt-live-1.1-codex") {
                    CodexRealtimeHttpResponse(201, sampleOfferSdp.toByteArray(), "/v1/realtime/calls/rtc_ok")
                } else CodexRealtimeHttpResponse(400, "unknown model".toByteArray(), null)
            }.createCall(sampleOfferSdp, "test")
            assertEquals("gpt-live-1.1-codex", result.model)
            assertEquals(
                listOf(
                    "gpt-live-1.2-codex" to voice.wireId,
                    "gpt-live-1.2" to voice.wireId,
                    "gpt-live-1.1-codex" to if (voice.requiresLive12) "cove" else voice.wireId,
                ),
                attempts,
            )
        }
    }

    @Test fun newVoiceBypassesCached11AndSurvivesCodexRejection() = runBlocking {
        val cache = ConcurrentHashMap<String, String>()
        cache[testCreds.accountId] = "gpt-live-1.1-codex"
        val attempts = mutableListOf<Pair<String, String>>()
        val signaling = client(cache, voice = CodexRealtimeVoice.WUTONG, attempts = attempts) { model ->
            if (model == "gpt-live-1.2-codex") {
                CodexRealtimeHttpResponse(400, """{"error":{"param":"session.audio.output.voice"}}""".toByteArray(), null)
            } else CodexRealtimeHttpResponse(201, sampleOfferSdp.toByteArray(), "/v1/realtime/calls/rtc_ok")
        }
        val offer = sampleOfferSdp + "m=video 9 RTP/AVP 96\r\n"
        repeat(2) { assertEquals("gpt-live-1.2", signaling.createCall(offer, "test").model) }
        assertEquals(
            listOf("gpt-live-1.2-codex" to "wutong", "gpt-live-1.2" to "wutong", "gpt-live-1.2" to "wutong"),
            attempts,
        )
    }

    @Test fun explicitVoiceRejectionCanUseCoveOrTheNativeCodexBody() = runBlocking {
        for (fieldRejected in listOf(false, true)) {
            val attempts = mutableListOf<Pair<String, String>>()
            val signaling = client(voice = CodexRealtimeVoice.YULAN, attempts = attempts) {
                if (attempts.size < 3) {
                    val message = if (fieldRejected) "Unknown parameter: session.audio" else "Invalid voice: yulan"
                    CodexRealtimeHttpResponse(400, message.toByteArray(), null)
                } else CodexRealtimeHttpResponse(201, sampleOfferSdp.toByteArray(), "/v1/realtime/calls/rtc_ok")
            }
            signaling.createCall(sampleOfferSdp, "test")
            assertEquals(
                listOf("gpt-live-1.2-codex" to "yulan", "gpt-live-1.2" to "yulan",
                    "gpt-live-1.2" to if (fieldRejected) "omitted" else "cove"),
                attempts,
            )
        }
    }

    @Test fun unrelatedVoiceSessionErrorsDoNotRetryOrChangeTheVoice() = runBlocking {
        val attempts = mutableListOf<Pair<String, String>>()
        val signaling = client(voice = CodexRealtimeVoice.BUBBIE, attempts = attempts) {
            CodexRealtimeHttpResponse(400, "voice session expired".toByteArray(), null)
        }
        val failure = runCatching { signaling.createCall(sampleOfferSdp, "test") }.exceptionOrNull()
        assertTrue(failure is CodexRealtimeException.HttpFailure)
        assertEquals(listOf("gpt-live-1.2-codex" to "bubbie"), attempts)
    }

    @Test fun preferredModelSurvivesNewClientsOnlyForTheSameAccount() = runBlocking {
        val cache = ConcurrentHashMap<String, String>()
        val attempts = mutableListOf<String>()
        for (account in listOf("one", "one", "two", "one")) {
            client(cache, account) { model ->
                attempts += model
                if (attempts.size == 1) CodexRealtimeHttpResponse(400, "unknown model".toByteArray(), null)
                else CodexRealtimeHttpResponse(201, sampleOfferSdp.toByteArray(), "/v1/realtime/calls/rtc_ok")
            }.createCall(sampleOfferSdp, "test")
        }
        assertEquals(listOf("gpt-live-1.2-codex", "gpt-live-1.2", "gpt-live-1.2", "gpt-live-1.2-codex", "gpt-live-1.2"), attempts)
    }

    @Test fun videoRejectionsRetryAudioBeforeChangingModel() = runBlocking {
        val offer = sampleOfferSdp + "m=video 9 RTP/AVP 96\r\n"
        for (detail in listOf("unsupported VIDEO for model", "invalid SDP", "media not_found", "invalid_request")) {
            val attempts = mutableListOf<Pair<Boolean, String>>()
            connectWithVideoFallback(true, { assertEquals(400, it) }) { video ->
                client { model ->
                    attempts += video to model
                    if (video) CodexRealtimeHttpResponse(400, detail.toByteArray(), null)
                    else CodexRealtimeHttpResponse(201, sampleOfferSdp.toByteArray(), "/v1/realtime/calls/rtc_ok")
                }.createCall(if (video) offer else sampleOfferSdp, "test")
            }
            assertEquals(listOf(true to "gpt-live-1.2-codex", false to "gpt-live-1.2-codex"), attempts)
        }
        val result = client { model ->
            if (model.endsWith("-codex")) CodexRealtimeHttpResponse(400, "unsupported model".toByteArray(), null)
            else CodexRealtimeHttpResponse(201, offer.toByteArray(), "/v1/realtime/calls/rtc_ok")
        }.createCall(offer, "test")
        assertEquals("gpt-live-1.2", result.model)
    }

    @Test fun negotiatesAndCachesAcceptedModel() = runBlocking {
        val attempts = mutableListOf<String>()
        val client = client { model ->
            attempts += model
            if (attempts.size <= 2) CodexRealtimeHttpResponse(400, "Invalid VaLue: MODEL".toByteArray(), null)
            else CodexRealtimeHttpResponse(201, sampleOfferSdp.toByteArray(), "/v1/realtime/calls/rtc_ok")
        }
        repeat(2) { assertEquals("gpt-live-1.1-codex", client.createCall(sampleOfferSdp, "test").model) }
        assertEquals(listOf("gpt-live-1.2-codex", "gpt-live-1.2", "gpt-live-1.1-codex", "gpt-live-1.1-codex"), attempts)
    }

    @Test fun refreshRetriesSameModelAnd404CanNegotiate() = runBlocking {
        val attempts = mutableListOf<String>()
        val client = client { model ->
            attempts += model
            when (attempts.size) {
                1 -> CodexRealtimeHttpResponse(401, "model".toByteArray(), null)
                2 -> CodexRealtimeHttpResponse(404, "NOT_FOUND".toByteArray(), null)
                else -> CodexRealtimeHttpResponse(201, sampleOfferSdp.toByteArray(), "/v1/realtime/calls/rtc_ok")
            }
        }
        assertEquals("gpt-live-1.2", client.createCall(sampleOfferSdp, "test").model)
        assertEquals(listOf("gpt-live-1.2-codex", "gpt-live-1.2-codex", "gpt-live-1.2"), attempts)
    }

    @Test fun unrelatedFailuresNeverSwitchModels() = runBlocking {
        for (code in listOf(400, 404, 401, 403, 429, 500, 0)) {
            val attempts = mutableListOf<String>()
            val client = client { model ->
                attempts += model
                if (code == 0) throw java.io.IOException()
                val detail = if (code == 400 || code == 404) "bad SDP" else "model unsupported"
                CodexRealtimeHttpResponse(code, detail.toByteArray(), null)
            }
            val error = runCatching { client.createCall(sampleOfferSdp, "test") }.exceptionOrNull()
            if (code == 0) assertTrue(error is java.io.IOException)
            else assertEquals(code, (error as CodexRealtimeException.HttpFailure).statusCode)
            assertEquals(List(if (code == 401) 2 else 1) { "gpt-live-1.2-codex" }, attempts)
        }
    }

    @Test fun companionDelegationExplainsTimingWithoutRenewal() {
        val prompt = CodexRealtimePromptBuilder.buildInstructions("Amber")
        assertTrue(prompt.contains("""set_voice_companion_mode {"enabled":true,"intervalSeconds":30,"nextInSeconds":15}"""))
        assertTrue(prompt.contains("省略 durationMinutes"))
    }

    @Test
    fun farewellDelegatesHangupToTheLocalMainBrain() {
        val instructions = CodexRealtimePromptBuilder.buildInstructions("Amber")
        val endCommand = "voice_call(action=\"end\")"
        assertTrue(instructions.contains("先简短自然地道别"))
        assertTrue(instructions.contains("立即发起 client 委派，内容只写 $endCommand"))
        assertTrue(instructions.contains("不要声称已经挂断"))
        assertTrue(CodexRealtimePromptBuilder.localVoiceControlPrompt(endCommand)!!.contains("保持默认等待播放"))
        assertNull(CodexRealtimePromptBuilder.localVoiceControlPrompt("查询今天的天气"))
        assertEquals(
            CodexRealtimeServerEvent.ResponseDone,
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"response.done"}"""),
        )
    }

    @Test
    fun `Step 1 create call request has exact URL, mandatory headers, and Frameless Bidi body`() {
        val req = CodexRealtimeWireProtocol.makeCreateCallRequest(
            offerSdp = sampleOfferSdp,
            instructions = "Be concise",
            initialItems = emptyList(),
            credentials = testCreds,
            sessionId = "sess-abc-123",
        )

        assertEquals(
            "https://chatgpt.com/backend-api/codex/realtime/calls?intent=quicksilver&architecture=avas",
            req.url.toString(),
        )
        assertEquals("POST", req.method)
        assertEquals("Bearer tok-live-secret-123", req.header("Authorization"))
        assertEquals("acct_987654321", req.header("ChatGPT-Account-Id"))
        assertEquals("quicksilver=v2", req.header("OpenAI-Alpha"))
        assertEquals("codex_cli_rs", req.header("originator"))
        assertEquals("sess-abc-123", req.header("x-session-id"))
        assertEquals("sess-abc-123", req.header("session-id"))

        val bodyBuf = Buffer()
        req.body!!.writeTo(bodyBuf)
        val root = Json.parseToJsonElement(bodyBuf.readUtf8()).jsonObject
        assertEquals(sampleOfferSdp, root["sdp"]?.jsonPrimitive?.content)

        val session = root["session"]!!.jsonObject
        assertNull(session["speech_eagerness"])
        assertNull(session["voice"])
        assertNull(session["video"])
        assertEquals("gpt-live-1.2-codex", session["model"]?.jsonPrimitive?.content)
        assertEquals("Be concise", session["instructions"]?.jsonPrimitive?.content)
        assertNull("session.audio must be omitted", session["audio"])
        assertNull("initial_items must be omitted when empty", session["initial_items"])

        val delegation = session["delegation"]!!.jsonObject
        assertEquals("client", delegation["type"]?.jsonPrimitive?.content)
        assertEquals("true", delegation["ack_filler"]?.jsonPrimitive?.content)
    }

    @Test
    fun `Step 1 includes initial_items when non-empty and rejects blank ChatGPT-Account-Id`() {
        val req = CodexRealtimeWireProtocol.makeCreateCallRequest(
            offerSdp = sampleOfferSdp,
            instructions = "Hi",
            initialItems = listOf(
                CodexRealtimeInitialItem(CodexRealtimeInitialItem.Role.USER, "你好"),
                CodexRealtimeInitialItem(CodexRealtimeInitialItem.Role.ASSISTANT, "在呢"),
            ),
            credentials = testCreds,
            sessionId = "sess-1",
        )
        val buf = Buffer()
        req.body!!.writeTo(buf)
        val items = Json.parseToJsonElement(buf.readUtf8()).jsonObject["session"]!!.jsonObject["initial_items"]!!.jsonArray
        assertEquals(2, items.size)
        assertEquals("input_text", items[0].jsonObject["content"]!!.jsonArray[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("output_text", items[1].jsonObject["content"]!!.jsonArray[0].jsonObject["type"]!!.jsonPrimitive.content)

        try {
            CodexRealtimeWireProtocol.makeCreateCallRequest(
                offerSdp = sampleOfferSdp,
                instructions = "Hi",
                credentials = testCreds.copy(accountId = "   "),
                sessionId = "sess-2",
            )
            fail("Expected MissingAccountId when accountId is blank")
        } catch (_: CodexRealtimeException.MissingAccountId) {
            // Expected
        }
    }

    @Test
    fun `Step 2 sideband request has exact URL and all mandatory auth headers`() {
        val req = CodexRealtimeWireProtocol.makeSidebandRequest(
            callId = "rtc_abc123-XYZ",
            credentials = testCreds,
            sessionId = "sess-sideband",
        )
        assertEquals("https://api.openai.com/v1/live/rtc_abc123-XYZ", req.url.toString())
        assertEquals("Bearer tok-live-secret-123", req.header("Authorization"))
        assertEquals("acct_987654321", req.header("ChatGPT-Account-Id"))
        assertEquals("quicksilver=v2", req.header("OpenAI-Alpha"))
        assertEquals("codex_cli_rs", req.header("originator"))
        assertEquals("sess-sideband", req.header("x-session-id"))
        assertEquals("sess-sideband", req.header("session-id"))
    }

    @Test
    fun `decodeAnswerSdp unwraps raw SDP, JSON object variants, and JSON string with strict CRLF`() {
        val rawLf = "\uFEFF\n\nv=0\no=- 1 2 IN IP4 0.0.0.0\ns=-\n\n"
        assertEquals(
            "v=0\r\no=- 1 2 IN IP4 0.0.0.0\r\ns=-\r\n",
            CodexRealtimeWireProtocol.decodeAnswerSdp(rawLf.toByteArray()),
        )

        val jsonDirect = """{"sdp":"v=0\no=- 1 2 IN IP4 0.0.0.0\ns=-"}"""
        assertEquals(
            "v=0\r\no=- 1 2 IN IP4 0.0.0.0\r\ns=-\r\n",
            CodexRealtimeWireProtocol.decodeAnswerSdp(jsonDirect.toByteArray()),
        )

        val jsonAnswer = """{"answer":{"sdp":"v=0\r\ns=-"}}"""
        assertEquals(
            "v=0\r\ns=-\r\n",
            CodexRealtimeWireProtocol.decodeAnswerSdp(jsonAnswer.toByteArray()),
        )

        val jsonData = """{"data":{"sdp":"v=0\rs=-"}}"""
        assertEquals(
            "v=0\r\ns=-\r\n",
            CodexRealtimeWireProtocol.decodeAnswerSdp(jsonData.toByteArray()),
        )

        val jsonString = "\"v=0\\r\\no=- 1 2 IN IP4 0.0.0.0\\r\\n\""
        val decodedString = CodexRealtimeWireProtocol.decodeAnswerSdp(jsonString.toByteArray())
        assertTrue(decodedString.startsWith("v=0\r\n"))
        assertTrue(decodedString.endsWith("\r\n"))

        val invalidSamples = listOf("", "   ", "not-an-sdp", """{"sdp":"o=- 1 2"}""", """{"error":"bad"}""")
        for (bad in invalidSamples) {
            try {
                CodexRealtimeWireProtocol.decodeAnswerSdp(bad.toByteArray())
                fail("Expected InvalidAnswerSdp for: $bad")
            } catch (_: CodexRealtimeException.InvalidAnswerSdp) {
                // Expected
            }
        }
    }

    @Test
    fun `extractCallId accepts rtc_ and 36-char UUID and blocks path traversal`() {
        assertEquals(
            "rtc_call_9a8b7c-1",
            CodexRealtimeWireProtocol.extractCallId("https://chatgpt.com/v1/realtime/calls/rtc_call_9a8b7c-1?foo=bar"),
        )
        assertEquals(
            "550e8400-e29b-41d4-a716-446655440000",
            CodexRealtimeWireProtocol.extractCallId("/backend-api/codex/realtime/calls/550e8400-e29b-41d4-a716-446655440000"),
        )

        val malicious = listOf(
            null,
            "",
            "https://chatgpt.com/calls/../rtc_123",
            "https://chatgpt.com/calls/%2e%2e/rtc_123",
            "https://chatgpt.com/calls/a%2fb/rtc_123",
            "https://chatgpt.com/calls/..\\rtc_123",
            "https://chatgpt.com/calls/%5c/rtc_123",
            "https://chatgpt.com/calls/not-a-valid-id",
            "https://chatgpt.com/calls/rtc_",
        )
        for (bad in malicious) {
            try {
                CodexRealtimeWireProtocol.extractCallId(bad)
                fail("Expected InvalidLocationHeader for: $bad")
            } catch (_: CodexRealtimeException.InvalidLocationHeader) {
                // Expected
            }
        }
    }

    @Test
    fun `attachSideband retries HTTP 404 with 100ms 300ms 800ms backoff`() = runBlocking {
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        val fakeSocket = FakeWebSocketConnection()
        val client = CodexRealtimeSignalingClient(
            credentialProvider = FakeCredProvider(testCreds),
            httpTransport = FakeHttpTransport { error("unused") },
            webSocketConnector = object : CodexRealtimeWebSocketConnector {
                override suspend fun connect(request: Request): CodexRealtimeWebSocketConnection {
                    attempts += 1
                    if (attempts <= 3) {
                        throw CodexRealtimeWebSocketConnectException.HttpStatus(404, "Not Found")
                    }
                    return fakeSocket
                }
            },
            sleepFn = { ms -> sleeps.add(ms) },
        )

        client.attachSideband(
            callId = "rtc_retry_ok",
            sessionId = "sess-retry",
            credentials = testCreds,
            onEvent = {},
            onDisconnect = {},
        )

        assertEquals(4, attempts)
        assertEquals(listOf(100L, 300L, 800L), sleeps)
        client.closeGracefully()
        assertEquals(listOf("""{"type":"session.close"}"""), fakeSocket.sentMessages)
    }

    @Test
    fun `parseServerEvent parses all 7 Frameless Bidi event types`() {
        assertEquals(
            CodexRealtimeServerEvent.SessionStarted("s_1"),
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"session.started","session":{"id":"s_1"}}"""),
        )
        assertEquals(
            CodexRealtimeServerEvent.SessionUpdated("s_2"),
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"session.updated","session_id":"s_2"}"""),
        )
        assertEquals(
            CodexRealtimeServerEvent.InputTranscriptAdded("in_1", "你好"),
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"input_transcript.added","item":{"id":"in_1","text":"你好"}}"""),
        )
        assertEquals(
            CodexRealtimeServerEvent.OutputTranscriptAdded("out_1", "我在听"),
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"output_transcript.added","item_id":"out_1","delta":"我在听"}"""),
        )
        assertEquals(
            CodexRealtimeServerEvent.TurnDone(CodexRealtimeServerEvent.TurnRole.USER, "帮我查天气", "t_u"),
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"turn.done","turn":{"id":"t_u","role":"user","transcript":"帮我查天气"}}"""),
        )
        assertEquals(
            CodexRealtimeServerEvent.TurnDone(CodexRealtimeServerEvent.TurnRole.ASSISTANT, "北京今天晴", "t_a"),
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"turn.done","role":"assistant","transcript":"北京今天晴","item_id":"t_a"}"""),
        )
        assertEquals(
            CodexRealtimeServerEvent.DelegationCreated("del_1", "client", "查询明天北京天气"),
            CodexRealtimeWireProtocol.parseServerEvent(
                """{"type":"delegation.created","item":{"id":"del_1","type":"delegation","target":"client","content":[{"type":"input_text","text":"查询明天北京天气"}]}}"""
            ),
        )
        assertEquals(
            CodexRealtimeServerEvent.Error("rate_limit", "Too many requests"),
            CodexRealtimeWireProtocol.parseServerEvent("""{"type":"error","error":{"code":"rate_limit","message":"Too many requests"}}"""),
        )
        assertEquals(
            CodexRealtimeServerEvent.DelegationCreated("flat", "client", "查看日程"),
            CodexRealtimeWireProtocol.parseServerEvent(
                """{"type":"delegation.created","item_id":"flat","target":"client","text":"查看日程"}"""
            ),
        )
        // Non-client delegation target is ignored as Unknown
        assertEquals(
            CodexRealtimeServerEvent.Unknown("delegation.created"),
            CodexRealtimeWireProtocol.parseServerEvent(
                """{"type":"delegation.created","item":{"id":"del_2","type":"delegation","target":"server","text":"ignore"}}"""
            ),
        )
    }

    @Test
    fun `chunkUtf8 enforces 500-byte ceiling without splitting CJK or emoji boundaries`() {
        val mixed = buildString {
            repeat(120) { append("你好世界🌍👨‍👩‍👧‍👦") }
            append(" trailing ASCII text")
        }
        val chunks = CodexRealtimeTextChunker.chunkUtf8(mixed, maxBytes = 500)
        assertTrue(chunks.size > 2)
        for (chunk in chunks) {
            val bytes = chunk.toByteArray(Charsets.UTF_8)
            assertTrue("Chunk exceeded 500 bytes: ${bytes.size}", bytes.size <= 500)
            assertFalse("Chunk contained UTF-8 replacement char", chunk.contains('\uFFFD'))
        }
        assertEquals(mixed, chunks.joinToString(""))
    }

    @Test
    fun `CodexRealtimeVoiceTransport retries direct WebRTC and completes delegation loop`() = runBlocking {
        val fakeSocket = FakeWebSocketConnection()
        val connectDirectFlags = mutableListOf<Boolean>()
        val peerEngine = object : CodexRealtimePeerConnectionEngine {
            override var onConnectionLost: ((String) -> Unit)? = null
            override var onRouteChanged: ((VoiceAudioRoute) -> Unit)? = null
            var closed = false

            override suspend fun connect(direct: Boolean, exchangeOffer: suspend (String) -> String) {
                connectDirectFlags.add(direct)
                if (!direct) throw CodexRealtimeException.WebRtcFailure("VPN blocked ICE")
                val answer = exchangeOffer(sampleOfferSdp)
                assertTrue(answer.startsWith("v=0\r\n"))
            }

            override fun setInputMuted(muted: Boolean) = Unit
            override fun setRemoteVolume(value: Double) = Unit
            override fun toggleSpeakerRoute() = Unit
            override fun currentAudioRoute(): VoiceAudioRoute = VoiceAudioRoute.SPEAKER
            override suspend fun pollAudioLevels(): CodexRealtimeAudioLevels = CodexRealtimeAudioLevels()
            override fun close() {
                closed = true
            }
        }

        val signaling = CodexRealtimeSignalingClient(
            credentialProvider = FakeCredProvider(testCreds),
            httpTransport = FakeHttpTransport {
                CodexRealtimeHttpResponse(
                    statusCode = 201,
                    body = """{"sdp":"v=0\r\ns=answer\r\n"}""".toByteArray(),
                    locationHeader = "/v1/realtime/calls/rtc_direct_99",
                )
            },
            webSocketConnector = object : CodexRealtimeWebSocketConnector {
                override suspend fun connect(request: Request): CodexRealtimeWebSocketConnection = fakeSocket
            },
            sleepFn = {},
        )

        val delegationPromptSeen = CompletableDeferred<String>()
        val delegationExecutor = object : CodexRealtimeDelegationExecutor {
            override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String {
                onStatus("正在检索日程…")
                delegationPromptSeen.complete(prompt)
                return "明天上午10点有项目评审会。"
            }

            override suspend fun executeDelegationWithOutcome(
                itemId: String,
                prompt: String,
                onStatus: (String?) -> Unit,
            ): CodexRealtimeDelegationOutcome = CodexRealtimeDelegationOutcome(
                text = executeDelegation(prompt, onStatus),
                producedVisibleTimelineReply = true,
            )

            override fun cancelActiveDelegation() = Unit
        }

        val transport = CodexRealtimeVoiceTransport(
            signalingClient = signaling,
            peerEngine = peerEngine,
            delegationExecutor = delegationExecutor,
            instructions = "Test",
            scope = this,
        )
        val statuses = CopyOnWriteArrayList<String?>()
        val phases = CopyOnWriteArrayList<VoiceCallPhase>()
        val failedNotices = CopyOnWriteArrayList<String>()
        val delegationEvents = CopyOnWriteArrayList<String>()
        transport.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = {},
                onAssistantTurnCompleted = {},
                onAssistantTurnFailed = { failedNotices.add(it) },
                onStatusChanged = { line, _ -> statuses.add(line) },
                onRealtimePhaseChanged = { phases.add(it) },
                onDelegationStarted = { delegationEvents.add("start:$it") },
                onDelegationFinished = { id, visible -> delegationEvents.add("finish:$id:$visible") },
            )
        )

        transport.start()
        assertEquals(listOf(false, true), connectDirectFlags)

        fakeSocket.enqueueIncoming(
            """{"type":"delegation.created","item":{"id":"del_77","type":"delegation","target":"client","text":"查一下明天日程"}}"""
        )

        val prompt = withTimeout(2_000L) { delegationPromptSeen.await() }
        assertEquals("查一下明天日程", prompt)

        withTimeout(2_000L) {
            while (fakeSocket.sentMessages.none { it.contains("delegation.context.append") }) {
                delay(20L)
            }
        }
        val sentDelegation = fakeSocket.sentMessages.first { it.contains("delegation.context.append") }
        val sentObj = Json.parseToJsonElement(sentDelegation).jsonObject
        assertEquals("delegation.context.append", sentObj["type"]?.jsonPrimitive?.content)
        assertEquals("del_77", sentObj["delegation_item_id"]?.jsonPrimitive?.content)
        val contentArr = sentObj["content"]!!.jsonArray
        assertEquals(1, contentArr.size)
        assertEquals("input_text", contentArr[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("明天上午10点有项目评审会。", contentArr[0].jsonObject["text"]?.jsonPrimitive?.content)

        withTimeout(2_000L) {
            while (delegationEvents.none { it.startsWith("finish:del_77:") }) {
                delay(20L)
            }
        }
        assertEquals(listOf("start:del_77", "finish:del_77:true"), delegationEvents)
        assertEquals(VoiceCallPhase.LISTENING, phases.last())

        // A replayed item must not start a second tool run. The next error is our
        // barrier: sideband events are dispatched in socket order.
        fakeSocket.enqueueIncoming(
            """{"type":"delegation.created","item_id":"del_77","target":"client","text":"查一下明天日程"}"""
        )
        // Server protocol error is localized to Chinese before reaching TalkBar notice
        fakeSocket.enqueueIncoming(
            """{"type":"error","error":{"code":"invalid_request_error","message":"Invalid value: 'delegation.context_append'. Supported values are: 'session.update', 'output_audio.playback.play', 'session.context.append'."}}"""
        )
        withTimeout(2_000L) {
            while (failedNotices.isEmpty()) {
                delay(20L)
            }
        }
        assertEquals(listOf("start:del_77", "finish:del_77:true"), delegationEvents)
        assertFalse(failedNotices.first().contains("Invalid value"))
        assertTrue(failedNotices.first().contains("实时语音"))

        transport.stop()
        assertTrue(peerEngine.closed)
        val failure = runCatching {
            transport.injectContext("receipt", CodexRealtimeContextAppendChannel.SPEAKABLE)
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun `CodexRealtimeVoiceTransport merges input_transcript deltas across item ids and deduplicates turn_done`() = runBlocking {
        val fakeSocket = FakeWebSocketConnection()
        val peerEngine = object : CodexRealtimePeerConnectionEngine {
            override var onConnectionLost: ((String) -> Unit)? = null
            override var onRouteChanged: ((VoiceAudioRoute) -> Unit)? = null
            override suspend fun connect(direct: Boolean, exchangeOffer: suspend (String) -> String) {
                exchangeOffer(sampleOfferSdp)
            }
            override fun setInputMuted(muted: Boolean) = Unit
            override fun setRemoteVolume(value: Double) = Unit
            override fun toggleSpeakerRoute() = Unit
            override fun currentAudioRoute(): VoiceAudioRoute = VoiceAudioRoute.SPEAKER
            override suspend fun pollAudioLevels(): CodexRealtimeAudioLevels = CodexRealtimeAudioLevels()
            override fun close() = Unit
        }
        val signaling = CodexRealtimeSignalingClient(
            credentialProvider = FakeCredProvider(testCreds),
            httpTransport = FakeHttpTransport {
                CodexRealtimeHttpResponse(
                    statusCode = 201,
                    body = """{"sdp":"v=0\r\ns=answer\r\n"}""".toByteArray(),
                    locationHeader = "/v1/realtime/calls/rtc_transcript_1",
                )
            },
            webSocketConnector = object : CodexRealtimeWebSocketConnector {
                override suspend fun connect(request: Request): CodexRealtimeWebSocketConnection = fakeSocket
            },
            sleepFn = {},
        )
        val delegationExecutor = object : CodexRealtimeDelegationExecutor {
            override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String = ""
            override fun cancelActiveDelegation() = Unit
        }

        val transport = CodexRealtimeVoiceTransport(
            signalingClient = signaling,
            peerEngine = peerEngine,
            delegationExecutor = delegationExecutor,
            instructions = "Test",
            scope = this,
        )

        val userBuffer = StringBuilder()
        val persistedUserMessages = CopyOnWriteArrayList<String>()
        val assistantFinished = CompletableDeferred<Unit>()
        transport.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = {},
                onAssistantTurnCompleted = { assistantFinished.complete(Unit) },
                onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> },
                onUserTranscriptDelta = { delta -> userBuffer.append(delta) },
                onUserTurnCompleted = { transcript ->
                    val resolved = transcript.ifBlank { userBuffer.toString().trim() }
                    userBuffer.clear()
                    if (resolved.isNotEmpty()) persistedUserMessages.add(resolved)
                },
            )
        )

        transport.start()

        // Simulate Codex Realtime v3 sending 1-char input_transcript.added deltas with distinct/empty item ids
        val deltas = listOf("我", "到", "家", "了", "进", "屋", "了", "好", "再", "见")
        deltas.forEachIndexed { idx, ch ->
            val payload = if (idx % 2 == 0) {
                """{"type":"input_transcript.added","item":{"id":"in_$idx","text":"$ch"}}"""
            } else {
                """{"type":"input_transcript.added","delta":"$ch"}"""
            }
            fakeSocket.enqueueIncoming(payload)
        }
        // turn.done arrives with a different turn id than the delta item ids
        fakeSocket.enqueueIncoming("""{"type":"turn.done","turn":{"id":"turn_u1","role":"user","transcript":""}}""")
        // Duplicate turn.done with same turn id and full transcript must not persist a second user message
        fakeSocket.enqueueIncoming("""{"type":"turn.done","turn":{"id":"turn_u1","role":"user","transcript":"我到家了进屋了好再见"}}""")
        // A separate turn may repeat the exact same words, even without any deltas.
        fakeSocket.enqueueIncoming("""{"type":"turn.done","turn":{"id":"turn_u2","role":"user","transcript":"我到家了进屋了好再见"}}""")
        // Barrier event to guarantee all previous frames were processed
        fakeSocket.enqueueIncoming("""{"type":"turn.done","turn":{"id":"turn_a1","role":"assistant","transcript":"好的再见"}}""")

        withTimeout(2_000L) { assistantFinished.await() }
        assertEquals(listOf("我到家了进屋了好再见", "我到家了进屋了好再见"), persistedUserMessages)

        transport.stop()
    }

    @Test
    fun `outbound context append payloads match OpenAI Frameless Bidi schema`() {
        val delegationPayloads = CodexRealtimeWireProtocol.makeDelegationContextAppendPayloads(
            delegationItemId = "del_1",
            text = "无障碍服务尚未开启",
            channel = CodexRealtimeContextAppendChannel.SPEAKABLE,
        )
        assertEquals(1, delegationPayloads.size)
        val delJson = Json.parseToJsonElement(delegationPayloads.first()).jsonObject
        assertEquals("delegation.context.append", delJson["type"]?.jsonPrimitive?.content)
        assertEquals("del_1", delJson["delegation_item_id"]?.jsonPrimitive?.content)
        assertEquals("speakable", delJson["channel"]?.jsonPrimitive?.content)
        assertEquals("input_text", delJson["content"]!!.jsonArray[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("无障碍服务尚未开启", delJson["content"]!!.jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertNull("top-level text field must not be sent", delJson["text"])

        val sessionPayloads = CodexRealtimeWireProtocol.makeSessionContextAppendPayloads(
            text = "用户补充说明",
        )
        assertEquals(1, sessionPayloads.size)
        val sessJson = Json.parseToJsonElement(sessionPayloads.first()).jsonObject
        assertEquals("session.context.append", sessJson["type"]?.jsonPrimitive?.content)
        assertNull(sessJson["channel"])
        assertEquals("input_text", sessJson["content"]!!.jsonArray[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("用户补充说明", sessJson["content"]!!.jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `CodexRealtimeErrorLocalizer maps raw English server errors to friendly Chinese`() {
        val protocolErr = CodexRealtimeErrorLocalizer.localizeServerError(
            code = "invalid_request_error",
            rawMessage = "Invalid value: 'delegation.context_append'. Supported values are: 'session.update', 'output_audio.playback.play'",
        )
        assertFalse(protocolErr.contains("Invalid value"))
        assertTrue(protocolErr.contains("实时语音"))

        val rateLimitErr = CodexRealtimeErrorLocalizer.localizeServerError("rate_limit", "Too many requests")
        assertTrue(rateLimitErr.contains("频繁"))

        val chineseErr = CodexRealtimeErrorLocalizer.localizeServerError(null, "网络连接不稳定，请稍后再试")
        assertEquals("网络连接不稳定，请稍后再试", chineseErr)
    }

    private class FakeCredProvider(private val creds: CodexRealtimeCredentials) : CodexRealtimeCredentialProvider {
        override suspend fun resolveCredentials(forceRefresh: Boolean): CodexRealtimeCredentials = creds
    }

    private class FakeHttpTransport(
        private val handler: (Request) -> CodexRealtimeHttpResponse,
    ) : CodexRealtimeHttpTransport {
        override suspend fun send(request: Request): CodexRealtimeHttpResponse = handler(request)
    }

    private class FakeWebSocketConnection : CodexRealtimeWebSocketConnection {
        val sentMessages = CopyOnWriteArrayList<String>()
        private val incoming = Channel<String>(Channel.UNLIMITED)

        fun enqueueIncoming(text: String) {
            incoming.trySend(text)
        }

        override suspend fun sendText(text: String) {
            sentMessages.add(text)
        }

        override suspend fun receiveText(): String = incoming.receive()

        override fun close(code: Int) {
            incoming.close()
        }
    }
}
