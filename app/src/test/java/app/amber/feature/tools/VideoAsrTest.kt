package app.amber.feature.tools

import app.amber.feature.voice.MediaAsrMode
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class VideoAsrTest {
    private val request = VideoRequest("", null, false, 120, null, null, "test.wav")
    private val decode: suspend (WindowConsumer) -> Unit = { it(120, ByteArray(64), 64) }

    @Test fun orderDependsOnModeAndFailureButNeverUploadsInLocalOnly() = runBlocking {
        suspend fun checkOrder(mode: MediaAsrMode, winner: String?, expected: String, installed: Boolean = true) {
            val calls = mutableListOf<String>()
            fun trySource(name: String): List<AudioCue> {
                calls += name
                if (name != winner) error("unavailable")
                return listOf(AudioCue(3, "识别结果"))
            }
            val result = runCatching {
                transcribeVideo(request, mode, {
                    assertNotEquals(MediaAsrMode.LOCAL_ONLY, mode)
                    listOf("whisper", "dashscope", "gemini").map { name -> VideoAsr(name) { _, _ -> trySource(name) } }
                }, { if (installed) setOf("zh") else emptySet() }, { _, _, _ -> trySource("tinyasr") }, decode)
            }
            assertEquals(expected, calls.joinToString(","))
            if (winner == null) assertTrue(result.exceptionOrNull() is AsrUnavailable)
            else {
                val report = result.getOrThrow()
                assertEquals(winner, report.string("asr_source"))
                assertEquals("[02:03] 识别结果", report.string("excerpt"))
                assertEquals("""["asr"]""", report["evidence"].toString())
            }
        }
        checkOrder(MediaAsrMode.ONLINE_FIRST, "dashscope", "whisper,dashscope")
        checkOrder(MediaAsrMode.ONLINE_FIRST, "tinyasr", "whisper,dashscope,gemini,tinyasr")
        checkOrder(MediaAsrMode.LOCAL_FIRST, "tinyasr", "tinyasr")
        checkOrder(MediaAsrMode.LOCAL_FIRST, "gemini", "tinyasr,whisper,dashscope,gemini")
        checkOrder(MediaAsrMode.LOCAL_FIRST, "whisper", "whisper", installed = false)
        checkOrder(MediaAsrMode.LOCAL_ONLY, "tinyasr", "tinyasr")
        checkOrder(MediaAsrMode.LOCAL_ONLY, null, "tinyasr")
        checkOrder(MediaAsrMode.ONLINE_FIRST, null, "whisper,dashscope,gemini,tinyasr")
    }

    @Test fun missingLocalPackAndCancellationNeverUpload() = runBlocking {
        val report = transcribeVideo(request, MediaAsrMode.LOCAL_ONLY, { error("online lookup") }, { emptySet() },
            { _, _, _ -> error("no local pack") }) { error("no decoding") }
        assertTrue("在线转写" in report.toString() && "TinyASR" in report.toString())
        val result = runCatching {
            transcribeVideo(request, MediaAsrMode.LOCAL_FIRST, { error("online lookup") }, { setOf("zh") },
                { _, _, _ -> throw CancellationException() }, decode)
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test fun failedWindowSwitchesOnceAndKeepsBothSourcesAndAbsoluteOffsets() = runBlocking {
        var calls = 0
        val dash = VideoAsr("dashscope") { _, _ ->
            check(++calls == 1)
            listOf(AudioCue(1, "第一段"))
        }
        val gemini = VideoAsr("gemini") { _, _ -> listOf(AudioCue(2, "后续")) }
        val report = transcribeVideo(request, MediaAsrMode.LOCAL_FIRST, { listOf(dash, gemini) },
            { throw java.io.IOException() }, { _, _, _ -> error("unavailable") }) { consume ->
            for (offset in listOf(120, 420, 720)) consume(offset, ByteArray(64), 64)
        }
        assertEquals(2, calls)
        assertEquals("dashscope,gemini", report.string("asr_source"))
        assertEquals("[02:01] 第一段\n[07:02] 后续\n[12:02] 后续", report.string("excerpt"))
    }

    @Test fun timedTextExcludesStyleBytesAndRejectsTruncation() {
        val bytes = ByteBuffer.wrap(byteArrayOf(0, 3) + "字style".encodeToByteArray())
        assertEquals("字", subtitleText("text/3gpp", bytes))
        assertNull(subtitleText("text/3gpp", ByteBuffer.wrap(byteArrayOf(0, 3, 1))))
        assertEquals("字幕", subtitleText("application/x-subrip", ByteBuffer.wrap("字幕".encodeToByteArray())))
    }

    @Test fun inlineWavRequestsKeepRealLengthsOffsetsAndSecretsOutOfReports() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val chunks = mutableListOf<Int>()
        server.createContext("/") { ex ->
            val bytes = ex.requestBody.readBytes()
            val body = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val dash = ex.requestURI.path == "/dash"
            val response = if (dash) {
                val item = body.getValue("input").jsonObject.getValue("messages").jsonArray.single().jsonObject
                    .getValue("content").jsonArray.single().jsonObject
                val data = item.getValue("input_audio").jsonObject.string("data")!!
                val wav = Base64.getDecoder().decode(data.removePrefix("data:audio/wav;base64,"))
                chunks.add(wav.size)
                if (bytes.size < 10_000_000 && wav.decodeToString(0, 4) == "RIFF" &&
                    body.string("model") == "qwen-audio-4-asr" && item.string("type") == "input_audio" &&
                    ex.requestHeaders.getFirst("Authorization") == "Bearer test-dash" &&
                    ex.requestHeaders.getFirst("X-DashScope-WorkSpace") == "workspace")
                    """{"sentences":[{"begin_time":1200,"text":"百炼"}]}""" else "{}"
            } else {
                val part = body.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray.last().jsonObject
                val data = part.getValue("inlineData").jsonObject
                val text = if (ex.requestURI.path == "/echo") "test-gemini" else "转写"
                if (ex.requestHeaders.getFirst("x-goog-api-key") == "test-gemini" &&
                    data.string("mimeType") == "audio/wav" && data.string("data")!!.startsWith("UklGR"))
                    """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"$text"}]}}]}""" else "{}"
            }.encodeToByteArray()
            ex.sendResponseHeaders(200, response.size.toLong())
            ex.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val dash = dashScopeAsr("$base/dash".toHttpUrl(), "test-dash", "workspace")
            val pcm = ByteArray(WAV_HEADER + 152 * PCM_RATE * 2)
            val report = transcribeVideo(request, MediaAsrMode.ONLINE_FIRST, { listOf(dash) },
                { error("local lookup") }, { _, _, _ -> error("local") }) { it(120, pcm, pcm.size) }
            assertEquals(listOf(4800044, 64044), chunks)
            assertEquals("[02:01] 百炼\n[04:31] 百炼", report.string("excerpt"))
            assertFalse("test-dash" in report.toString())
            val gemini = geminiAsr("$base/gemini".toHttpUrl(), "test-gemini")
            assertEquals(listOf(AudioCue(0, "转写")), gemini.transcribe(pcm, 64))
            val echo = geminiAsr("$base/echo".toHttpUrl(), "test-gemini")
            assertTrue(runCatching { echo.transcribe(pcm, 64) }.isFailure)
        } finally {
            server.stop(0)
        }
    }
}
