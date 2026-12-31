package app.amber.feature.voice

import app.amber.feature.voice.QwenAudio4AsrProtocol.Event
import app.amber.feature.voice.QwenAudio4AsrProtocol.Failure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class QwenAudio4AsrProtocolTest {
    private val wire = QwenAudio4AsrProtocol
    private val options = DashScopeVoiceOptions(workspaceId = "ws-1")
    private val path = "/api-ws/v1/inference"

    @Test fun sharedHostsRouteByWorkspaceIndependentlyOfRealtimeModel() {
        assertEquals("https://ws-1.cn-beijing.maas.aliyuncs.com$path", wire.target(options).toString())
        for (host in listOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com")) {
            val base = options.copy(baseUrl = "wss://$host/old?obsolete=true#fragment", region = "ap-southeast-1")
            assertEquals("https://ws-1.ap-southeast-1.maas.aliyuncs.com$path", wire.target(base).toString())
            assertEquals("https://$host$path", wire.target(base.copy(workspaceId = "")).toString())
        }
        assertEquals("https://dashscope.aliyuncs.com$path",
            wire.target(DashScopeVoiceOptions(model = DashScopeVoiceOptions.LIVE)).toString())
    }

    @Test fun dedicatedAndProxyOriginsRetainHostAndPortButDropOldPathsAndQueries() {
        for (origin in listOf("https://ws-2.cn-beijing.maas.aliyuncs.com", "http://proxy.test:8123", "https://proxy.test:8443")) {
            for (base in listOf(origin, origin.replaceFirst("http", "ws"))) {
                val target = wire.target(options.copy(baseUrl = "$base/compatible-mode/v1?a=b#old"))
                assertEquals("$origin$path", target.toString())
                assertEquals(origin.replaceFirst("http", "ws") + path, wire.socketUrl(target))
            }
        }
        assertEquals(mapOf("Authorization" to "Bearer token"), wire.headers("token", ""))
        assertEquals(mapOf("Authorization" to "Bearer token", "X-DashScope-WorkSpace" to "ws-1"),
            wire.headers("token", options.workspaceId))
    }

    @Test fun rejectsUnsafeOriginsAndWorkspaceLabels() {
        for (url in listOf("file:///x", "ftp://relay.test", "https://user@host", "ws://a:b@proxy.test",
            "https:///x", "https://host:99999", "https://host\n", "https://bad host", "://test")) {
            assertTrue(url, runCatching { wire.target(options.copy(baseUrl = url)) }.isFailure)
        }
        for (workspace in listOf("-id", "id-", "a.b", "汉字", "a".repeat(64), "a\rb")) {
            assertTrue(runCatching { wire.target(options.copy(workspaceId = workspace)) }.isFailure)
        }
        assertTrue(runCatching { wire.target(options.copy(region = "elsewhere")) }.isFailure)
        assertTrue(runCatching { wire.headers("key\nInjected", "") }.isFailure)
        assertTrue(runCatching { wire.headers("", "") }.isFailure)
        assertTrue(wire.target(options.copy(workspaceId = "a".repeat(63))).isHttps)
    }

    @Test fun runAndFinishUseExactTaskSchemaWithoutVocabulary() {
        val header = """"task_id":"id","streaming":"duplex""""
        assertEquals(Json.parseToJsonElement("""{
            "header":{"action":"run-task",$header},
            "payload":{"task_group":"audio","task":"asr","function":"recognition","model":"qwen-audio-4-asr-streaming",
            "parameters":{"format":"pcm","sample_rate":16000,"intermediate_result_enabled":true},"input":{}}
        }"""), Json.parseToJsonElement(wire.runTask("id")))
        assertEquals(Json.parseToJsonElement("""{"header":{"action":"finish-task",$header},"payload":{"input":{}}}"""),
            Json.parseToJsonElement(wire.finishTask("id")))
    }

    @Test fun heartbeatBlankInvalidAndOtherTaskEventsCannotChangeTranscript() {
        fun parse(output: String) = wire.parse("""{"header":{"action":"result-generated"},"payload":{"output":$output}}""", "id", "token")
        assertNull(parse("""{"sentence":{"heartbeat":true,"text":"ignored"},"text":"ignored"}"""))
        assertNull(parse("""{"sentence":{"text":"   "}}"""))
        assertNull(parse("""{"text":42}"""))
        assertEquals(Event.Result("hello", false, null), parse("""{"text":" hello "}"""))
        assertEquals(Event.Result("你好", true, "0"), parse("""{"sentence":{"text":"你好","sentence_end":true,"begin_time":0},"text":"old"}"""))
        assertNull(wire.parse("bad JSON", "id", "token"))
        assertNull(wire.parse("""{"header":{"task_id":"old","event":"task-started"}}""", "id", "token"))
    }

    @Test fun taskAndHttpErrorsExposeOnlyClassifiedNotices() {
        val key = "sk-test-only"
        assertEquals("Bearer •••• ••••", wire.redact("Bearer $key $key", key))
        for ((kind, codes) in mapOf(
            Failure.AUTH to listOf("401", "403", "InvalidApiKey", "Unauthorized"),
            Failure.UNSUPPORTED to listOf("400", "404", "WorkSpace.NotFound", "InvalidModel", "Unsupported"),
            Failure.BUSY to listOf("429", "Throttling", "RateLimit"),
            Failure.NETWORK to listOf("500", "503", "Timeout"),
        )) {
            for (code in codes) {
                val failed = wire.parse("""{"header":{"event":"task-failed","error_code":"$code","error_message":"Bearer $key"}}""", "id", key)
                assertEquals(Event.Failed(kind), failed)
                assertFalse(failed.toString().contains(key))
                assertFalse(kind.notice.contains(key))
                code.toIntOrNull()?.let { assertEquals(kind, wire.classify(it)) }
            }
        }
        assertEquals(Event.Failed(Failure.UNSUPPORTED), wire.parse(
            """{"header":{"action":"task-failed","error_message":"workspace unavailable"}}""", "id", key))
    }

    @Test fun settingRoundTripsAndLeavesSystemDefaultAndLegacyModeAlone() {
        val mode = VoiceAsrMode.QWEN_AUDIO_4_ASR
        assertEquals("Qwen-Audio-4-ASR", mode.title)
        assertEquals("百炼流式高精度识别（153 语种）", mode.detail)
        assertEquals(VoiceAsrMode.ON_DEVICE_PREFERRED, AndroidVoiceSettings().asrMode)
        assertEquals(mode, VoiceAsrMode.selectableModes.last())
        val encoded = Json.encodeToString(AndroidVoiceSettings(asrMode = mode))
        assertEquals("qwen_audio_4_asr", Json.parseToJsonElement(encoded).jsonObject.string("asrMode"))
        assertEquals(mode, Json.decodeFromString<AndroidVoiceSettings>(encoded).asrMode)
        assertEquals(VoiceAsrMode.CLOUD_OPENAI, Json.decodeFromString<AndroidVoiceSettings>("""{"asrMode":"cloud_openai"}""").asrMode)
    }

    @Test fun binaryAudioWaitsForStartAndFlushesOnlyBoundedTailInOrder() = runTest {
        val f = Fixture(this)
        val socket = f.start(ready = false)
        assertEquals("wss://ws-1.cn-beijing.maas.aliyuncs.com$path", f.url)
        assertEquals(wire.headers("token", "ws-1"), f.headers)
        val id = socket.id
        assertEquals(4, UUID.fromString(id).version())
        assertEquals(id.lowercase(), id)
        repeat(30) { f.audio(it, 3200) }
        runCurrent()
        assertEquals(listOf(wire.runTask(id)), socket.frames)
        socket.event("task-started")
        socket.event("task-started")
        f.audio(30, 3200)
        runCurrent()
        assertEquals((5..30).toList(), socket.binary.map { it.first().toInt() })
        assertTrue(socket.binary.all { it.size == 3200 })
        f.asr.stopAndRelease()
        assertEquals(wire.finishTask(id), socket.frames.last())
        assertFalse(socket.closed)
        socket.event("task-finished")
        runCurrent()
        assertTrue(socket.closed)
        assertEquals(1, f.sockets.size)
    }

    @Test fun earlyPttReleaseDrainsBeforeFinishAndCommitsFinalOnlyOnce() = runTest {
        val f = Fixture(this, ptt = true)
        val socket = f.start(ready = false)
        f.audio(7)
        runCurrent()
        f.asr.commitNow()
        f.asr.commitNow()
        socket.event("task-started")
        runCurrent()
        assertEquals(3, socket.frames.size)
        assertArrayEquals(byteArrayOf(7, 7), socket.frames[1] as ByteArray)
        assertEquals(wire.finishTask(socket.id), socket.frames.last())
        socket.result("第一句", true)
        socket.result("第一句", true)
        socket.result("第二句", true)
        socket.event("task-finished")
        socket.event("task-finished")
        runCurrent()
        assertEquals(listOf(CascadedTranscript("第一句第二句", true)), f.finals)
        assertEquals(listOf(true, false), f.pttChanges)
        assertEquals(1, f.sockets.size)
        f.asr.resumeListening()
        runCurrent()
        assertNotEquals(socket.id, f.sockets.last().id)
        f.asr.stopAndRelease()
    }

    @Test fun pttKeepsInterimSeparateAndCannotApproveOnUnconfirmedText() = runTest {
        val f = Fixture(this, ptt = true)
        val socket = f.start(ready = true)
        socket.result("first", true)
        socket.result("sec")
        socket.result("second")
        advanceTimeBy(3000)
        assertEquals(listOf("first", "first sec", "first second"), f.partials)
        assertTrue(f.finals.isEmpty())
        f.asr.commitNow()
        socket.event("task-finished")
        runCurrent()
        assertEquals(CascadedTranscript("first second", false), f.finals.single())
        assertNull(f.finals.single().decisionText)
        f.asr.stopAndRelease()
    }

    @Test fun pttReleaseDuringStalledHandshakeDoesNotLockTheNextTap() = runTest {
        val f = Fixture(this, ptt = true)
        val first = f.start(ready = false)
        f.audio(4)
        runCurrent()
        f.asr.commitNow()
        advanceTimeBy(1700)
        assertEquals(listOf(true, false), f.pttChanges)
        assertEquals(CascadedTranscript("", false), f.finals.single())
        first.event("task-started")
        first.event("task-finished")
        f.asr.resumeListening()
        runCurrent()
        val next = f.sockets.last()
        assertNotEquals(first.id, next.id)
        next.event("task-started")
        runCurrent()
        assertTrue(next.binary.isEmpty())
        f.asr.stopAndRelease()
    }

    @Test fun pttDisconnectDoesNotSubmitUntilReleaseOrLoseTheEarlierWords() = runTest {
        val f = Fixture(this, ptt = true)
        val first = f.start(ready = true)
        first.result("first")
        first.disconnect()
        advanceTimeBy(1001)
        assertTrue(f.finals.isEmpty())
        val next = f.sockets.last()
        next.event("task-started")
        next.result("second", true)
        runCurrent()
        assertEquals("first second", f.partials.last())
        f.asr.commitNow()
        next.event("task-finished")
        runCurrent()
        assertEquals(CascadedTranscript("first second", false), f.finals.single())
        f.asr.stopAndRelease()
    }

    @Test fun automaticEndpointHonorsFloorMergesSentencesAndBuffersNextTurn() = runTest {
        val f = Fixture(this)
        val socket = f.start(ready = true)
        f.asr.setEndpointSilenceFloor(1200)
        socket.result("你")
        socket.result("你好", true, 0)
        socket.result("你好", true, 0)
        socket.result("你好", true, 600)
        advanceTimeBy(1199)
        assertEquals(1, socket.frames.size)
        assertEquals(listOf("你", "你好", "你好你好"), f.partials)
        advanceTimeBy(2)
        assertEquals(wire.finishTask(socket.id), socket.frames.last())
        f.audio(8)
        socket.event("task-finished")
        runCurrent()
        val next = f.sockets.last()
        assertNotEquals(socket.id, next.id)
        next.event("task-started")
        socket.result("迟到", true)
        socket.event("task-finished")
        runCurrent()
        assertArrayEquals(byteArrayOf(8, 8), next.binary.single())
        assertEquals(listOf(CascadedTranscript("你好你好", true)), f.finals)
        next.result("再见", true)
        advanceTimeBy(1201)
        next.event("task-finished")
        runCurrent()
        assertEquals(listOf("你好你好", "再见"), f.finals.map { it.text })
        f.asr.stopAndRelease()
    }

    @Test fun silenceWaitsForSpeechAndTimeoutNeverApprovesOrDoubleCommits() = runTest {
        val f = Fixture(this)
        val socket = f.start(ready = true)
        socket.result("同意")
        advanceTimeBy(1000)
        f.audio(5, level = 0.5f)
        advanceTimeBy(1000)
        assertEquals(1, socket.frames.filterIsInstance<String>().size)
        advanceTimeBy(51)
        assertEquals(wire.finishTask(socket.id), socket.frames.last())
        advanceTimeBy(1600)
        runCurrent()
        assertTrue(socket.closed)
        socket.result("同意", true)
        socket.event("task-finished")
        runCurrent()
        assertEquals(listOf(CascadedTranscript("同意", false)), f.finals)
        assertEquals(2, f.sockets.size)
        f.asr.stopAndRelease()
    }

    @Test fun playbackRejectsEchoAndSustainedBargeInResendsPreRoll() = runTest {
        val f = Fixture(this)
        val socket = f.start(ready = true)
        f.asr.setAgentSpeaking(true, false)
        f.audio(1, level = 0.8f)
        socket.result("回声", true)
        socket.event("task-finished")
        runCurrent()
        assertTrue(socket.binary.isEmpty())
        assertTrue(f.partials.isEmpty())
        f.asr.setAgentSpeaking(true, true)
        f.aec = false
        repeat(4) { f.audio(2, level = 0.8f); advanceTimeBy(80) }
        assertEquals(1, f.sockets.size)
        f.aec = true
        repeat(4) { f.audio(3 + it, 2560, 0.8f); advanceTimeBy(80) }
        assertEquals(1, f.barges)
        val next = f.sockets.last()
        assertTrue(next.binary.isEmpty())
        next.event("task-started")
        runCurrent()
        assertEquals(listOf(3, 4, 5, 6), next.binary.map { it.first().toInt() })
        f.asr.stopAndRelease()
    }

    @Test fun pausedAndStoppedRecognizersDiscardLateResultsAndReleaseAfterDeadline() = runTest {
        val f = Fixture(this)
        val first = f.start(ready = true)
        first.result("忽略")
        runCurrent()
        f.asr.pauseListening()
        f.audio(1)
        first.event("task-finished")
        runCurrent()
        assertTrue(f.finals.isEmpty())
        assertTrue(first.binary.isEmpty())
        f.asr.resumeListening()
        runCurrent()
        val second = f.sockets.last()
        f.asr.stopAndRelease()
        second.event("task-started")
        second.result("迟到", true)
        advanceTimeBy(1601)
        assertTrue(second.closed)
        assertTrue(f.released)
        assertEquals(2, f.sockets.size)
        assertTrue(f.finals.isEmpty())
        assertTrue(f.notices.isEmpty())
    }

    @Test fun failedSetupRetriesOnlyTransientFailuresAndRequestsSystemExactlyOnce() = runTest {
        for ((status, kind) in listOf(401 to Failure.AUTH, 403 to Failure.AUTH, 404 to Failure.UNSUPPORTED,
            400 to Failure.UNSUPPORTED, 429 to Failure.BUSY, 502 to Failure.NETWORK)) {
            val f = Fixture(this, http = status)
            f.asr.startListening()
            advanceTimeBy(4000)
            assertEquals(kind.retries + 1, f.attempts)
            assertEquals(listOf(kind.notice), f.notices)
            assertTrue(f.released)
        }
    }

    @Test fun taskFailureAndDuplicateCloseDoNotRetryBadCredentials() = runTest {
        val f = Fixture(this)
        val socket = f.start(ready = true)
        socket.message("""{"header":{"event":"task-failed","error_code":"InvalidApiKey","error_message":"Bearer token"}}""")
        socket.disconnect()
        advanceTimeBy(5000)
        assertEquals(1, f.attempts)
        assertEquals(listOf(Failure.AUTH.notice), f.notices)
        assertTrue(f.released)
    }

    @Test fun networkDisconnectsAfterStartStillHaveABoundedRetryBudget() = runTest {
        val f = Fixture(this)
        f.start(ready = true).disconnect()
        f.audio(9)
        advanceTimeBy(1001)
        val next = f.sockets.last()
        next.event("task-started")
        runCurrent()
        assertEquals(9, next.binary.single().first().toInt())
        next.disconnect()
        advanceTimeBy(2001)
        f.sockets.last().event("task-started")
        f.sockets.last().disconnect()
        runCurrent()
        assertEquals(3, f.attempts)
        assertEquals(listOf(Failure.NETWORK.notice), f.notices)
    }

    @Test fun handshakeTimeoutAndCaptureFailureReleaseResources() = runTest {
        val f = Fixture(this)
        f.start(ready = false)
        advanceTimeBy(34000)
        assertTrue(f.sockets.all { it.closed })
        assertEquals(3, f.attempts)
        assertEquals(listOf(Failure.NETWORK.notice), f.notices)
        val broken = Fixture(this)
        broken.start(ready = false)
        broken.onCaptureFailure?.invoke()
        advanceTimeBy(2000)
        assertEquals(listOf(Failure.CAPTURE.notice), broken.notices)
        assertTrue(broken.released)
    }

    private class Socket(val message: (String) -> Unit, val disconnect: () -> Unit) : GeminiLiveWebSocketSession {
        val frames = mutableListOf<Any>()
        val binary get() = frames.filterIsInstance<ByteArray>()
        val id get() = Json.parseToJsonElement(frames.first() as String).jsonObject.getValue("header").jsonObject.string("task_id")!!
        var closed = false
        override fun sendText(text: String) = frames.add(text)
        override fun sendBinary(bytes: ByteArray) = frames.add(bytes)
        override fun close(code: Int, reason: String) { closed = true }
        fun event(name: String) = message("""{"header":{"event":"$name","task_id":"$id"}}""")
        fun result(text: String, final: Boolean = false, begin: Int = 0) = message("""
            {"header":{"event":"result-generated","task_id":"$id"},
             "payload":{"output":{"sentence":{"text":"$text","sentence_end":$final,"begin_time":$begin}}}}
        """)
    }

    private class Fixture(private val scope: TestScope, val ptt: Boolean = false, val http: Int? = null) :
        GeminiLiveWebSocketConnector, GeminiTranscribeAudioCapture {
        override var onCapturedPcmFrame: ((ByteArray, Float) -> Unit)? = null
        override var onCaptureFailure: (() -> Unit)? = null
        var aec = true
        override val hasHardwareAec get() = aec
        var released = false
        override fun start() = Unit
        override fun stop() { released = true }
        var attempts = 0
        var barges = 0
        var url = ""
        var headers = emptyMap<String, String>()
        val sockets = mutableListOf<Socket>()
        val notices = mutableListOf<String>()
        val pttChanges = mutableListOf<Boolean>()
        val partials = mutableListOf<String>()
        val finals = mutableListOf<CascadedTranscript>()
        val asr = QwenAudio4AsrSpeechRecognizer(
            wsUrl = QwenAudio4AsrProtocol.socketUrl(QwenAudio4AsrProtocol.target(DashScopeVoiceOptions(workspaceId = "ws-1"))),
            apiKey = "token", workspaceId = "ws-1",
            webSocketConnector = this, audioCapture = this, isPushToTalkMode = { ptt }, isHeadworn = { false },
            onPartialResult = partials::add, onFinalResult = finals::add, onAudioLevelChanged = {},
            onFallbackToSystemRequested = notices::add, onReadyChanged = {}, onBargeInTriggered = { barges++ },
            onPttCommitChanged = pttChanges::add, scope = scope, nowMillis = { scope.testScheduler.currentTime },
        )

        fun start(ready: Boolean): Socket {
            asr.startListening(initiallyPaused = ptt)
            if (ptt) asr.resumeListening()
            scope.runCurrent()
            return sockets.single().also {
                if (ready) {
                    it.event("task-started")
                    scope.runCurrent()
                }
            }
        }
        fun audio(value: Int, size: Int = 2, level: Float = 0f) {
            onCapturedPcmFrame?.invoke(ByteArray(size) { value.toByte() }, level)
        }

        override suspend fun connect(
            url: String, headers: Map<String, String>, onTextMessage: (String) -> Unit,
            onClosed: (Int, String) -> Unit, onFailure: (Throwable) -> Unit,
        ): GeminiLiveWebSocketSession {
            attempts++
            this.url = url
            this.headers = headers
            if (http != null) throw CodexRealtimeException.Disconnected("test", false, http)
            return Socket(onTextMessage) { onClosed(1006, "test") }.also { sockets.add(it) }
        }
    }
}
