package app.amber.feature.voice

import app.amber.ai.provider.GoogleAuthMode
import app.amber.ai.provider.ProviderSetting
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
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

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalEncodingApi::class)
class GeminiTranscribeProtocolTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    @Test
    fun `setup frame and endpoint resolver strictly match gemini-transcribe-live-1 v1beta contract`() {
        val officialUrl = GeminiTranscribeProtocol.buildWebSocketUrl(
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKey = "AIzaTestKey123",
        )
        assertEquals(
            officialUrl,
            GeminiTranscribeProtocol.buildWebSocketUrl(
                baseUrl = officialUrl.substringBefore('?').replace(".v1beta.", ".v1alpha."),
                apiKey = "AIzaTestKey123",
            ),
        )
        assertEquals(
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=AIzaTestKey123",
            officialUrl,
        )

        val proxyStripped = GeminiTranscribeProtocol.buildWebSocketUrl(
            baseUrl = "https://proxy.example.com/gemini/v1/models/",
            apiKey = "proxy-key",
        )
        assertEquals(
            "wss://proxy.example.com/gemini/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=proxy-key",
            proxyStripped,
        )

        val alphaStripped = GeminiTranscribeProtocol.buildWebSocketUrl(
            baseUrl = "http://127.0.0.1:8080/v1alpha",
            apiKey = "local-key",
        )
        assertEquals(
            "ws://127.0.0.1:8080/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=local-key",
            alphaStripped,
        )

        val setupWithVocab = json.parseToJsonElement(
            GeminiTranscribeProtocol.buildSetupFrame(
                customVocabulary = listOf("Amber", "赵匡胤"),
                resumptionHandle = "handle-xyz",
            ),
        ).jsonObject["setup"]!!.jsonObject

        assertEquals("models/gemini-transcribe-live-1", setupWithVocab["model"]!!.jsonPrimitive.content)
        val modalities = setupWithVocab["generationConfig"]!!.jsonObject["responseModalities"]!!.jsonArray
        assertEquals(listOf("TEXT"), modalities.map { it.jsonPrimitive.content })

        val transcription = setupWithVocab["inputAudioTranscription"]!!.jsonObject
        assertTrue(transcription["languageCodes"]!!.jsonArray.isEmpty())
        assertEquals(
            listOf("Amber", "赵匡胤"),
            transcription["customVocabulary"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertNull("Must keep default VERBATIM and never send mode=SMART", transcription["mode"])
        assertNull("wordTimestamp is invalid on Live API", transcription["wordTimestamp"])
        assertNull("diarization is invalid on Live API", transcription["diarization"])
        assertNull("sourceText is SMART-only", transcription["sourceText"])

        val aad = setupWithVocab["realtimeInputConfig"]!!.jsonObject["automaticActivityDetection"]!!.jsonObject
        assertFalse(aad["disabled"]!!.jsonPrimitive.boolean)
        assertEquals("handle-xyz", setupWithVocab["sessionResumption"]!!.jsonObject["handle"]!!.jsonPrimitive.content)

        // Empty vocabulary must omit customVocabulary key completely; empty handle emits {}.
        val setupWithoutVocab = json.parseToJsonElement(
            GeminiTranscribeProtocol.buildSetupFrame(customVocabulary = emptyList(), resumptionHandle = null),
        ).jsonObject["setup"]!!.jsonObject
        assertNull(setupWithoutVocab["inputAudioTranscription"]!!.jsonObject["customVocabulary"])
        assertTrue(setupWithoutVocab["sessionResumption"]!!.jsonObject.isEmpty())

        // Realtime audio frame never emits deprecated media/mediaChunks.
        val audioObj = json.parseToJsonElement(
            GeminiTranscribeProtocol.buildRealtimeAudioFrame(byteArrayOf(1, 2, 3, 4)),
        ).jsonObject["realtimeInput"]!!.jsonObject
        assertNull(audioObj["media"])
        assertNull(audioObj["mediaChunks"])
        assertEquals("audio/pcm;rate=16000", audioObj["audio"]!!.jsonObject["mimeType"]!!.jsonPrimitive.content)

        val endObj = json.parseToJsonElement(
            GeminiTranscribeProtocol.buildAudioStreamEndFrame(),
        ).jsonObject["realtimeInput"]!!.jsonObject
        assertTrue(endObj["audioStreamEnd"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `CustomVocabularyBuilder sanitizes secrets, URLs, phones, paths, dedupes, and enforces caps`() {
        val built = CustomVocabularyBuilder.build(
            agentDisplayName = "  赵匡胤  ",
            agentAliases = listOf("赵大哥", "amber", "X"), // "amber" dupes "Amber", "X" < 2 chars
            userNickname = "阿七",
            extraTerms = listOf(
                "sk-1234567890",
                "AIzaSyTestSecret",
                "ghp_secretToken",
                "gho_oauthToken",
                "xoxb-slack",
                "Bearer abcdef",
                "eyJhbGciOiJIUzI1NiJ9",
                "https://example.com",
                "http://localhost",
                "ftp://host",
                "user@example.com",
                "13800138000",
                "订单12345678",
                "{json}",
                "[arr]",
                "path/to/file",
                "C:\\Windows",
                "k=v",
                "line1\nline2",
                "a".repeat(41),
                "  Synara   Hub  ",
            ),
        )
        assertEquals(listOf("Amber", "赵匡胤", "赵大哥", "阿七", "Synara Hub"), built)

        // Default client cap = 100
        val manyTerms = (1..1200).map { "term_$it" }
        assertEquals(100, CustomVocabularyBuilder.sanitize(manyTerms).size)
        // Protocol encoder hard cap = 1,000
        val setup = json.parseToJsonElement(
            GeminiTranscribeProtocol.buildSetupFrame(customVocabulary = manyTerms),
        ).jsonObject["setup"]!!.jsonObject
        assertEquals(1_000, setup["inputAudioTranscription"]!!.jsonObject["customVocabulary"]!!.jsonArray.size)
    }

    @Test
    fun `server parser handles camelCase and snake_case events, goAway, resumption, and secret redaction`() {
        val camel = GeminiTranscribeProtocol.parseServerMessage(
            """
            {
              "setupComplete": {},
              "serverContent": {
                "interimInputTranscription": {"text": "你好"},
                "inputTranscription": {"text": "你好世界", "languageCode": "zh-CN"},
                "turnComplete": true,
                "generationComplete": true
              },
              "sessionResumptionUpdate": {"newHandle": "h-1", "resumable": true},
              "goAway": {"timeLeft": "45s"}
            }
            """.trimIndent(),
        )
        assertNotNull(camel)
        assertTrue(camel!!.setupComplete)
        assertEquals("你好", camel.serverContent?.interimInputTranscription)
        assertEquals("你好世界", camel.serverContent?.inputTranscription)
        assertEquals("zh-CN", camel.serverContent?.languageCode)
        assertTrue(camel.serverContent?.turnComplete == true)
        assertTrue(camel.serverContent?.generationComplete == true)
        assertEquals("h-1", camel.resumptionUpdate?.newHandle)
        assertTrue(camel.resumptionUpdate?.resumable == true)
        assertTrue(camel.goAwayReceived)
        assertEquals("45s", camel.goAwayTimeLeft)

        val snake = GeminiTranscribeProtocol.parseServerMessage(
            """
            {
              "setup_complete": {},
              "server_content": {
                "interim_input_transcription": {"text": "hel"},
                "input_transcription": {"text": "hello", "language_code": "en-US"},
                "turn_complete": true
              },
              "session_resumption_update": {"new_handle": "h-2", "resumable": false},
              "go_away": {"time_left": "20s"}
            }
            """.trimIndent(),
        )
        assertNotNull(snake)
        assertTrue(snake!!.setupComplete)
        assertEquals("hel", snake.serverContent?.interimInputTranscription)
        assertEquals("hello", snake.serverContent?.inputTranscription)
        assertEquals("en-US", snake.serverContent?.languageCode)
        assertTrue(snake.serverContent?.turnComplete == true)
        assertFalse(snake.resumptionUpdate?.resumable == true)
        assertTrue(snake.goAwayReceived)
        assertEquals("20s", snake.goAwayTimeLeft)

        // Secret redaction
        val redacted = GeminiTranscribeProtocol.redactSecrets(
            "Failed wss://host/ws?key=AIzaSuperSecret&foo=1 raw AIzaSuperSecret",
            apiKey = "AIzaSuperSecret",
        )
        assertFalse(redacted.contains("AIzaSuperSecret"))
        assertTrue(redacted.contains("[redacted]"))
    }

    @Test
    fun `Hybrid VAD commits exactly once on both server-final and client-silence paths without double trigger`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val connector = FakeTranscribeWebSocketConnector(autoSetup = true)
        val audio = FakeTranscribeAudioCapture()
        val partials = mutableListOf<String>()
        val decisions = mutableListOf<String>()
        val finals = mutableListOf<String>()

        val recognizer = GeminiTranscribeSpeechRecognizer(
            wsUrl = "wss://example.com/ws?key=k",
            apiKey = "k",
            customVocabulary = listOf("Amber"),
            webSocketConnector = connector,
            audioCapture = audio,
            isPushToTalkMode = { false },
            sessionRolloverMs = 0, // Rollover is exercised separately. Keep this virtual clock finite on failure.
            onPartialResult = { partials += it },
            onFinalResult = { result ->
                finals += result.text
                result.decisionText?.let { decisions += it }
            },
            onAudioLevelChanged = {},
            onFallbackToSystemRequested = {},
            scope = scope,
        )

        recognizer.startListening(initiallyPaused = false)
        scope.runCurrent()

        // Path 1: interim replaces (never appends), then server finalizes -> 550 ms merge window commits ONCE.
        connector.sockets[0].deliver("""{"serverContent":{"interimInputTranscription":{"text":"今天"}}}""")
        scope.runCurrent()
        connector.sockets[0].deliver("""{"serverContent":{"interimInputTranscription":{"text":"今天天气"}}}""")
        scope.runCurrent()
        assertEquals(listOf("今天", "今天天气"), partials)

        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"今天天气怎么样"}}}""")
        scope.runCurrent()
        assertTrue("Should wait 550 ms merge window before committing", finals.isEmpty())

        scope.advanceTimeBy(550L)
        scope.runCurrent()
        assertEquals(listOf("今天天气怎么样"), finals)

        // Path 2a: client 1050 ms silence triggers audioStreamEnd -> server final arrives within 600 ms -> single commit.
        connector.sockets[0].deliver("""{"serverContent":{"interimInputTranscription":{"text":"帮我定个闹钟"}}}""")
        scope.runCurrent()
        scope.advanceTimeBy(750L)
        audio.emitFrame(ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES), 0.5f)
        scope.runCurrent()
        scope.advanceTimeBy(50L)
        scope.runCurrent()
        assertFalse(connector.sockets[0].sent.any { it.contains("audioStreamEnd") })
        scope.advanceTimeBy(1000L)
        scope.runCurrent()
        assertTrue(connector.sockets[0].sent.any { it.contains("audioStreamEnd") })
        assertEquals(1, finals.size)

        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"帮我定个闹钟。"},"turnComplete":true}}""")
        scope.runCurrent()
        assertEquals(listOf("今天天气怎么样", "帮我定个闹钟。"), finals)

        // Advancing past 600 ms fallback must NOT trigger a second commit.
        scope.advanceTimeBy(700L)
        scope.runCurrent()
        assertEquals(2, finals.size)

        // Path 2b: client silence triggers audioStreamEnd -> 600 ms timeout commits interim once -> late server final ignored.
        connector.sockets[0].deliver("""{"serverContent":{"interimInputTranscription":{"text":"我想问一下"}}}""")
        scope.runCurrent()
        // Incomplete clause waits 1750 ms (not 1050 ms)
        scope.advanceTimeBy(900L)
        scope.runCurrent()
        assertEquals(2, finals.size)
        scope.advanceTimeBy(850L) // reaches 1750 ms -> sends audioStreamEnd
        scope.runCurrent()
        scope.advanceTimeBy(600L) // 600 ms fallback commits ONCE
        scope.runCurrent()
        assertEquals(3, finals.size)
        assertEquals("我想问一下", finals[2])
        assertEquals(listOf("今天天气怎么样", "帮我定个闹钟。"), decisions)

        // Thinking remains interruptible: there is no pause between fallback and this late final.
        val beforeLatePacket = partials.size
        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"我想问一下。"},"turnComplete":true}}""")
        scope.runCurrent()
        scope.advanceTimeBy(550L)
        scope.runCurrent()
        assertEquals(beforeLatePacket, partials.size)
        assertEquals(3, finals.size)

        // Both server merging and client fallback honor the new floor.
        recognizer.setEndpointSilenceFloor(2_400L)
        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"第一段"}}}""")
        scope.runCurrent()
        scope.advanceTimeBy(2_399L)
        scope.runCurrent()
        assertEquals(3, finals.size)
        scope.advanceTimeBy(1L)
        scope.runCurrent()
        assertEquals("第一段", finals.last())
        recognizer.setEndpointSilenceFloor(3_200L)
        connector.sockets[0].deliver("""{"serverContent":{"interimInputTranscription":{"text":"不会被覆盖"}}}""")
        connector.sockets[0].deliver("""{"serverContent":{"interimInputTranscription":{"text":" "}}}""")
        scope.runCurrent()
        scope.advanceTimeBy(3_799L)
        scope.runCurrent()
        assertEquals(4, finals.size)
        scope.advanceTimeBy(1L)
        scope.runCurrent()
        assertEquals("不会被覆盖", finals.last())
        recognizer.setEndpointSilenceFloor(0L)

        // Warm keep-alive: pauseListening does NOT close WS
        recognizer.pauseListening()
        scope.runCurrent()
        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"我想问一下"}}}""")
        scope.advanceTimeBy(550L)
        scope.runCurrent()
        assertEquals(5, finals.size)
        assertFalse(connector.sockets[0].closed)

        recognizer.stopAndRelease()
        scope.runCurrent()
        assertTrue(connector.sockets[0].closed)
        assertTrue(audio.stopped)
    }

    @Test
    fun `PTT mode accumulates multiple inputTranscription segments and commits once on commitNow`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val connector = FakeTranscribeWebSocketConnector(autoSetup = true)
        val audio = FakeTranscribeAudioCapture()
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        val committing = mutableListOf<Boolean>()

        val recognizer = GeminiTranscribeSpeechRecognizer(
            onPttCommitChanged = { committing += it },
            wsUrl = "wss://example.com/ws?key=k",
            apiKey = "k",
            customVocabulary = emptyList(),
            webSocketConnector = connector,
            audioCapture = audio,
            isPushToTalkMode = { true },
            onPartialResult = { partials += it },
            onFinalResult = { finals += it.text },
            onAudioLevelChanged = {},
            onFallbackToSystemRequested = {},
            scope = scope,
        )

        recognizer.startListening(initiallyPaused = true)
        scope.runCurrent()
        recognizer.resumeListening()
        scope.runCurrent()

        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"第一句"}}}""")
        scope.runCurrent()
        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"第二句"}}}""")
        scope.runCurrent()
        scope.advanceTimeBy(2_000L)
        scope.runCurrent()
        assertTrue("PTT must never commit before release", finals.isEmpty())
        assertEquals("第一句第二句", partials.last())

        // A rapid second press must not cancel or reset the utterance awaiting finalization.
        recognizer.commitNow()
        recognizer.resumeListening()
        scope.runCurrent()
        assertEquals(listOf(true), committing)
        assertTrue(connector.sockets[0].sent.any { it.contains("audioStreamEnd") })
        connector.sockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"第三句"},"turnComplete":true}}""")
        scope.runCurrent()
        assertEquals(listOf("第一句第二句第三句"), finals)
        assertEquals(listOf(true, false), committing)

        recognizer.resumeListening()
        scope.runCurrent()
        connector.sockets[0].deliver("""{"serverContent":{"interimInputTranscription":{"text":"下一段"}}}""")
        scope.runCurrent()
        recognizer.commitNow()
        recognizer.resumeListening()
        scope.advanceTimeBy(1_000L)
        scope.runCurrent()
        assertEquals(listOf("第一句第二句第三句", "下一段"), finals)
        assertFalse(committing.last())

        recognizer.resumeListening()
        recognizer.commitNow()
        scope.runCurrent()
        connector.sockets[0].deliver("""{"serverContent":{"turnComplete":true}}""")
        scope.runCurrent()
        assertEquals("", finals.last())
        assertFalse(committing.last())
        recognizer.resumeListening()
        recognizer.commitNow()
        scope.runCurrent()
        assertTrue(committing.last())

        recognizer.stopAndRelease()
        scope.runCurrent()
        assertFalse(committing.last())
    }

    @Test
    fun `PTT released during setup sends buffered speech before ending the stream`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val connector = FakeTranscribeWebSocketConnector(autoSetup = false)
        val audio = FakeTranscribeAudioCapture()
        val finals = mutableListOf<String>()
        val recognizer = GeminiTranscribeSpeechRecognizer(
            wsUrl = "wss://example.com/ws",
            apiKey = "k",
            customVocabulary = emptyList(),
            webSocketConnector = connector,
            audioCapture = audio,
            isPushToTalkMode = { true },
            onPartialResult = {},
            onFinalResult = { finals += it.text },
            onAudioLevelChanged = {},
            onFallbackToSystemRequested = { error(it) },
            scope = scope,
        )

        recognizer.startListening(initiallyPaused = true)
        scope.runCurrent()
        recognizer.resumeListening()
        scope.runCurrent()
        val pcm = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES) { 7 }
        audio.emitFrame(pcm, 0.5f)
        scope.runCurrent()
        recognizer.commitNow()
        scope.runCurrent()
        assertTrue(finals.isEmpty())

        val socket = connector.sockets.single()
        assertEquals(1, socket.sent.size)
        socket.deliver("""{"setupComplete":{}}""")
        scope.runCurrent()
        assertEquals(
            listOf(GeminiTranscribeProtocol.buildRealtimeAudioFrame(pcm), GeminiTranscribeProtocol.buildAudioStreamEndFrame()),
            socket.sent.drop(1),
        )
        socket.deliver("""{"serverContent":{"interimInputTranscription":{"text":"最后半句"}}}""")
        socket.deliver("""{"serverContent":{"inputTranscription":{}}}""")
        scope.runCurrent()
        assertTrue(finals.isEmpty())
        scope.advanceTimeBy(600L)
        scope.runCurrent()
        socket.deliver("""{"serverContent":{"inputTranscription":{"text":"迟到的定稿"}}}""")
        scope.runCurrent()
        assertEquals(listOf("最后半句"), finals)
        recognizer.stopAndRelease()
        scope.runCurrent()
    }

    @Test
    fun `TTS speaking gates PCM uplink and flushes 300ms pre-roll on sustained soft barge-in`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val connector = FakeTranscribeWebSocketConnector(autoSetup = true)
        val audio = FakeTranscribeAudioCapture(hasHardwareAec = true)
        var now = 1_000L
        var bargeInCount = 0

        lateinit var recognizer: GeminiTranscribeSpeechRecognizer
        recognizer = GeminiTranscribeSpeechRecognizer(
            wsUrl = "wss://example.com/ws?key=k",
            apiKey = "k",
            customVocabulary = emptyList(),
            webSocketConnector = connector,
            audioCapture = audio,
            isPushToTalkMode = { false },
            onPartialResult = {},
            onFinalResult = {},
            onAudioLevelChanged = {},
            onFallbackToSystemRequested = {},
            onBargeInTriggered = {
                bargeInCount++
                recognizer.setAgentSpeaking(speaking = false, allowAutoBargeIn = false)
            },
            scope = scope,
            nowMillis = { now },
        )

        recognizer.startListening(initiallyPaused = false)
        scope.runCurrent()
        val initialSentCount = connector.sockets[0].sent.size

        // 1. Disallowed auto-barge-in: zero PCM sent during speaking
        recognizer.setAgentSpeaking(speaking = true, allowAutoBargeIn = false)
        scope.runCurrent()
        audio.emitFrame(ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES) { 1 }, 0.8f)
        scope.runCurrent()
        assertEquals(initialSentCount, connector.sockets[0].sent.size)
        assertEquals(0, bargeInCount)

        // 2. Allowed auto-barge-in with hardware AEC: zero PCM sent until 180ms sustained speech,
        // then barge-in fires and flushes up to 300ms (9,600 B) pre-roll in FIFO order!
        recognizer.setAgentSpeaking(speaking = true, allowAutoBargeIn = true)
        scope.runCurrent()

        val chunk1 = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES) { 11 }
        val chunk2 = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES) { 22 }
        val chunk3 = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES) { 33 }
        val chunk4 = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES) { 44 }

        audio.emitFrame(chunk1, 0.1f) // t = 1000, trailing context before speech
        scope.runCurrent()
        now += 80L
        audio.emitFrame(chunk2, 0.28f) // t = 1080
        scope.runCurrent()
        now += 80L
        audio.emitFrame(chunk3, 0.28f) // t = 1160
        scope.runCurrent()

        // Two 80 ms speech frames are below the sustained threshold.
        assertEquals(0, bargeInCount)
        assertEquals(initialSentCount, connector.sockets[0].sent.size)

        now += 80L // Third speech frame brings the sustained input to 240 ms.
        audio.emitFrame(chunk4, 0.28f)
        scope.runCurrent()

        assertEquals(1, bargeInCount)
        val audioFrames = connector.sockets[0].sent.filter { it.contains("audio/pcm;rate=16000") }
        assertEquals(
            listOf(chunk1.copyOfRange(640, chunk1.size), chunk2, chunk3, chunk4)
                .map(GeminiTranscribeProtocol::buildRealtimeAudioFrame),
            audioFrames,
        )

        recognizer.stopAndRelease()
        scope.runCurrent()
    }

    @Test
    fun `goAway silent rollover uses resumption handle and falls back cleanly on handle failure, while 401 falls back to system ASR`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val connector = FakeTranscribeWebSocketConnector(autoSetup = true)
        val audio = FakeTranscribeAudioCapture()
        val fallbacks = mutableListOf<String>()

        val recognizer = GeminiTranscribeSpeechRecognizer(
            wsUrl = "wss://example.com/ws?key=secret-key",
            apiKey = "secret-key",
            customVocabulary = listOf("Amber"),
            webSocketConnector = connector,
            audioCapture = audio,
            isPushToTalkMode = { false },
            onPartialResult = {},
            onFinalResult = {},
            onAudioLevelChanged = {},
            onFallbackToSystemRequested = { fallbacks += it },
            scope = scope,
            nowMillis = { testScheduler.currentTime },
        )

        recognizer.startListening(initiallyPaused = false)
        scope.runCurrent()
        assertEquals(1, connector.sockets.size)

        // A goAway during local speech must wait for an idle gap, even before any transcript arrives.
        connector.autoSetup = false
        audio.emitFrame(ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES), 0.5f)
        connector.sockets[0].deliver("""{"sessionResumptionUpdate":{"newHandle":"resume-abc","resumable":true}}""")
        connector.sockets[0].deliver("""{"sessionResumptionUpdate":{"resumable":true}}""")
        connector.sockets[0].deliver("""{"goAway":{"timeLeft":"30s"}}""")
        scope.runCurrent()
        assertEquals(1, connector.sockets.size)
        scope.advanceTimeBy(550L)
        audio.emitFrame(ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES), 0f)
        scope.runCurrent()

        assertEquals(2, connector.sockets.size)
        assertTrue(connector.sockets[1].sent.first().contains("resume-abc"))
        assertTrue(connector.sockets[0].closed)
        assertTrue(fallbacks.isEmpty())

        val pcm = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES) { 7 }
        audio.emitFrame(pcm, 0.5f)
        connector.sockets[1].deliver("""{"error":{"code":400,"status":"INVALID_ARGUMENT"}}""")
        scope.runCurrent()
        assertTrue(connector.sockets[1].closed)
        val fresh = connector.sockets[2]
        assertFalse(fresh.sent.single().contains("resume-abc"))
        fresh.deliver("""{"setupComplete":{}}""")
        scope.runCurrent()
        assertEquals(GeminiTranscribeProtocol.buildRealtimeAudioFrame(pcm), fresh.sent.last())

        // Unrecoverable 401/1008 -> immediate fallback to system ASR with localized notice (no raw JSON/key)
        fresh.deliver("""{"error":{"code":401,"status":"UNAUTHENTICATED","message":"API key secret-key invalid"}}""")
        scope.runCurrent()

        assertEquals(listOf(GeminiTranscribeProtocol.NOTICE_AUTH_INVALID), fallbacks)
        assertTrue(fresh.closed)
        assertTrue(audio.stopped)
    }

    @Test
    fun `network disconnect retries 3 times with backoff before falling back to system ASR`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val connector = FakeTranscribeWebSocketConnector(autoSetup = true)
        val audio = FakeTranscribeAudioCapture()
        val fallbacks = mutableListOf<String>()

        val recognizer = GeminiTranscribeSpeechRecognizer(
            wsUrl = "wss://example.com/ws?key=k",
            apiKey = "k",
            customVocabulary = emptyList(),
            webSocketConnector = connector,
            audioCapture = audio,
            isPushToTalkMode = { false },
            onPartialResult = {},
            onFinalResult = {},
            onAudioLevelChanged = {},
            onFallbackToSystemRequested = { fallbacks += it },
            scope = scope,
        )

        recognizer.startListening(initiallyPaused = false)
        scope.runCurrent()
        assertEquals(1, connector.sockets.size)

        // All subsequent reconnect attempts fail with network error
        connector.failNextConnections = true
        connector.serverClosures[0](1006, "network dropped")
        scope.runCurrent()

        // 1.0s + 2.5s -> still retrying, no fallback yet
        scope.advanceTimeBy(3_500L)
        scope.runCurrent()
        assertTrue(fallbacks.isEmpty())

        // + 5.0s -> 3rd retry fails -> fallback with localized network notice
        scope.advanceTimeBy(5_000L)
        scope.runCurrent()
        assertEquals(listOf(GeminiTranscribeProtocol.NOTICE_NETWORK_UNSTABLE), fallbacks)
        assertEquals(4, connector.connectAttempts) // 1 initial + 3 retries
    }

    @Test
    fun `rate limit during recovery gets only one retry and stale closes are ignored`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val connector = FakeTranscribeWebSocketConnector()
        val audio = FakeTranscribeAudioCapture()
        val fallbacks = mutableListOf<String>()
        val recognizer = GeminiTranscribeSpeechRecognizer(
            wsUrl = "wss://example.com/ws",
            apiKey = "k",
            customVocabulary = emptyList(),
            webSocketConnector = connector,
            audioCapture = audio,
            isPushToTalkMode = { false },
            onPartialResult = {},
            onFinalResult = {},
            onAudioLevelChanged = {},
            onFallbackToSystemRequested = { fallbacks += it },
            scope = scope,
        )

        recognizer.startListening()
        scope.runCurrent()
        connector.failedUpgradeHttpCode = 429
        val oldClose = connector.serverClosures.single()
        oldClose(1006, "network dropped")
        oldClose(1008, "stale close from the same socket")
        scope.runCurrent()
        scope.advanceTimeBy(1_000L)
        scope.runCurrent()
        assertEquals(2, connector.connectAttempts)
        assertTrue(fallbacks.isEmpty())
        scope.advanceTimeBy(1_000L)
        scope.runCurrent()
        assertEquals(3, connector.connectAttempts)
        assertEquals(listOf(GeminiTranscribeProtocol.NOTICE_RATE_LIMITED), fallbacks)
        assertTrue(audio.stopped)
    }

    @Test
    fun `key priority prefers dedicated voice SecretStore slot over chat provider and asrMode deserialization is safe`() {
        val vertex = ProviderSetting.Google(name = "Vertex", apiKey = "v-key", vertexAI = true, enabled = true)
        val oauth = ProviderSetting.Google(name = "OAuth", apiKey = "o-key", authMode = GoogleAuthMode.GEMINI_CODE_ASSIST_OAUTH, enabled = true)
        val chatGemini = ProviderSetting.Google(
            name = "Google Gemini",
            apiKey = "AIzaChatProviderKey",
            baseUrl = "https://proxy.chat.example/v1beta",
            enabled = true,
        )

        // 1. Dedicated voice slot takes priority over chat provider
        val fromDedicated = GeminiLiveCredentialResolver.resolveVoiceCredential(
            dedicatedApiKey = "AIzaDedicatedVoiceKey",
            dedicatedBaseUrl = "https://voice.proxy.example/v1beta",
            providers = listOf(vertex, oauth, chatGemini),
        )
        assertNotNull(fromDedicated)
        assertTrue(fromDedicated!!.isDedicatedVoiceSlot)
        assertEquals("AIzaDedicatedVoiceKey", fromDedicated.apiKey)
        assertEquals("https://voice.proxy.example/v1beta", fromDedicated.baseUrl)
        assertEquals(
            GeminiLiveCredentialResolver.DEFAULT_BASE_URL,
            GeminiLiveCredentialResolver.resolveVoiceCredential(
                dedicatedApiKey = "voice-key",
                dedicatedBaseUrl = "",
                providers = listOf(chatGemini),
            )?.baseUrl,
        )

        // 2. Without dedicated slot, falls back to enabled non-Vertex API-key Google provider
        val fromChat = GeminiLiveCredentialResolver.resolveVoiceCredential(
            dedicatedApiKey = null,
            dedicatedBaseUrl = "",
            providers = listOf(vertex, oauth, chatGemini),
        )
        assertNotNull(fromChat)
        assertFalse(fromChat!!.isDedicatedVoiceSlot)
        assertEquals("AIzaChatProviderKey", fromChat.apiKey)
        assertEquals("Google Gemini", fromChat.sourceProviderName)

        // 3. No valid key anywhere -> null (triggers graceful fallback to system ASR)
        assertNull(
            GeminiLiveCredentialResolver.resolveVoiceCredential(
                dedicatedApiKey = "",
                dedicatedBaseUrl = "",
                providers = listOf(vertex, oauth),
            ),
        )

        // 4. VoiceAsrMode serialization & unknown value fallback
        val settings = AndroidVoiceSettings(asrMode = VoiceAsrMode.GEMINI_TRANSCRIBE_LIVE)
        val encoded = json.encodeToString(settings)
        assertTrue(encoded.contains("\"gemini_transcribe_live\""))
        assertEquals(
            VoiceAsrMode.GEMINI_TRANSCRIBE_LIVE,
            json.decodeFromString<AndroidVoiceSettings>(encoded).asrMode,
        )

        val unknownDecoded = json.decodeFromString<AndroidVoiceSettings>("""{"asrMode":"future_unknown_asr"}""")
        assertEquals(VoiceAsrMode.ON_DEVICE_PREFERRED, unknownDecoded.asrMode)
        assertEquals(
            listOf(VoiceAsrMode.ON_DEVICE_PREFERRED, VoiceAsrMode.GEMINI_TRANSCRIBE_LIVE, VoiceAsrMode.QWEN_AUDIO_4_ASR),
            VoiceAsrMode.selectableModes,
        )
    }

    @Test
    fun rejectedPcmResetsReadinessAndReconnects() = runTest {
        val connector = FakeTranscribeWebSocketConnector(autoSetup = false)
        val audio = FakeTranscribeAudioCapture()
        val ready = mutableListOf<Boolean>()
        val recognizer = GeminiTranscribeSpeechRecognizer(
            wsUrl = "wss://example.com", apiKey = "k", customVocabulary = emptyList(),
            webSocketConnector = connector, audioCapture = audio, isPushToTalkMode = { false },
            onPartialResult = {}, onFinalResult = {}, onAudioLevelChanged = {},
            onFallbackToSystemRequested = { error(it) }, onReadyChanged = { ready += it },
            scope = this, reconnectBackoffMs = listOf(100L),
        )
        recognizer.startListening()
        runCurrent()
        assertTrue(ready.isEmpty())
        val first = connector.sockets.single()
        first.deliver("""{"setupComplete":{}}""")
        runCurrent()
        assertEquals(listOf(true), ready)
        connector.autoSetup = true
        first.rejectSend = true
        audio.emitFrame(ByteArray(2560), 0.3f)
        runCurrent()
        assertTrue(first.closed)
        assertEquals(listOf(true, false), ready)
        advanceTimeBy(101)
        runCurrent()
        assertEquals(listOf(true, false, true), ready)
        recognizer.stopAndRelease()
        runCurrent()
    }

    private class FakeTranscribeAudioCapture(
        override val hasHardwareAec: Boolean = false,
    ) : GeminiTranscribeAudioCapture {
        override var onCapturedPcmFrame: ((ByteArray, Float) -> Unit)? = null
        override var onCaptureFailure: (() -> Unit)? = null
        var started = false
        var stopped = false

        override fun start() {
            started = true
        }

        override fun stop() {
            stopped = true
        }

        fun emitFrame(pcm: ByteArray, level: Float) {
            onCapturedPcmFrame?.invoke(pcm, level)
        }
    }

    private class FakeTranscribeSocket(
        private val onMessage: (String) -> Unit,
        private val autoSetup: Boolean,
    ) : GeminiLiveWebSocketSession {
        val sent = mutableListOf<String>()
        var closed = false
        var rejectSend = false

        override fun sendText(text: String): Boolean {
            if (rejectSend) return false
            sent += text
            if (autoSetup && sent.size == 1 && text.contains("\"setup\"")) {
                onMessage("""{"setupComplete":{}}""")
            }
            return true
        }

        override fun close(code: Int, reason: String) {
            closed = true
        }

        fun deliver(raw: String) = onMessage(raw)
    }

    private class FakeTranscribeWebSocketConnector(
        var autoSetup: Boolean = true,
    ) : GeminiLiveWebSocketConnector {
        val sockets = mutableListOf<FakeTranscribeSocket>()
        val serverClosures = mutableListOf<(Int, String) -> Unit>()
        var failNextConnections = false
        var failedUpgradeHttpCode: Int? = null
        var connectAttempts = 0

        override suspend fun connect(
            url: String,
            headers: Map<String, String>,
            onTextMessage: (String) -> Unit,
            onClosed: (code: Int, reason: String) -> Unit,
            onFailure: (Throwable) -> Unit,
        ): GeminiLiveWebSocketSession {
            connectAttempts += 1
            failedUpgradeHttpCode?.let { code ->
                throw CodexRealtimeException.Disconnected("upgrade failed", recoverable = true, httpStatusCode = code)
            }
            if (failNextConnections) {
                throw CodexRealtimeException.Disconnected("network unreachable", recoverable = true)
            }
            val socket = FakeTranscribeSocket(onTextMessage, autoSetup)
            sockets += socket
            serverClosures += onClosed
            return socket
        }
    }
}
