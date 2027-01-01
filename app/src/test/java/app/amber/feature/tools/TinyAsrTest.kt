package app.amber.feature.tools

import android.media.AudioFormat
import app.amber.feature.voice.MediaAsrMode.ONLINE_FIRST
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class TinyAsrTest {
    private val request = VideoRequest("", null, true, 120, 180, null, "demo.m4a")

    @Test fun attachmentBelongsToTheCurrentUserMessageAndHasAnExactIdentifier() {
        val audio = UIMessagePart.Audio("file:///upload/id.m4a", "demo.m4a")
        val item = UIMessage(role = MessageRole.USER, parts = listOf(audio))
        assertEquals(audio.url, videoAttachmentPath(listOf(item), "demo.m4a"))
        assertEquals(audio.url, videoAttachmentPath(listOf(item), item.id.toString()))
        assertNull(videoAttachmentPath(listOf(item), ".m4a"))
        assertNull(videoAttachmentPath(listOf(item.copy(role = MessageRole.ASSISTANT)), "demo.m4a"))
        assertNull(videoAttachmentPath(listOf(item.copy(parts = listOf(audio, audio))), item.id.toString()))
    }

    @Test fun resamplingClipsBeforeDeliveryAndSplitsAtFiveMinutes() = runBlocking {
        val clips = mutableListOf<Pair<Int, Int>>()
        val sink: WindowConsumer = { start, pcm, count ->
            clips += start to (count - WAV_HEADER)
            assertEquals(500, ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort(WAV_HEADER).toInt())
        }
        val windows = PcmWindows(1, 302)
        val second = ByteBuffer.allocate(44_100 * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(44_100) { second.putShort(1000).putShort(0) }
        repeat(303) { t ->
            second.rewind()
            windows.push(second, t * 1_000_000L, 44_100, 2, AudioFormat.ENCODING_PCM_16BIT, sink)
        }
        windows.flush(sink)
        assertEquals(listOf(1 to 9_600_000, 301 to 32_000), clips)
    }

    @Test fun cloudFirstAndOfflineFallbackKeepAbsoluteTimesAndReportBudget() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/audio/transcriptions") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.ISO_8859_1)
            val ok = "RIFF" in body && "WAVEfmt " in body && "whisper-1" in body &&
                ex.requestHeaders.getFirst("Authorization") == "Bearer private-key"
            val response = """{"text":"云端材料"}""".encodeToByteArray()
            ex.sendResponseHeaders(if (ok) 200 else 400, response.size.toLong())
            ex.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val decode: suspend (WindowConsumer) -> Unit = { consume -> consume(120, ByteArray(64), 64) }
            val cloud = whisperAsr("$base/audio/transcriptions".toHttpUrl(), "private-key", "whisper-1")
            val remote = transcribeVideo(request, ONLINE_FIRST, { listOf(cloud) }, { error("unexpected local lookup") },
                { _, _, _ -> error("unexpected local ASR") }, decode)
            assertEquals("[02:00] 云端材料", remote.string("excerpt"))
            assertFalse(remote.toString().contains("private-key"))
            val offline = whisperAsr("$base/unavailable".toHttpUrl(), null, "whisper-1")
            for (service in listOf(offline, null)) {
                val local = transcribeVideo(request, ONLINE_FIRST, { listOfNotNull(service) }, { setOf("zh") }, { language, _, _ ->
                    assertEquals("zh", language)
                    listOf(AudioCue(1, "本地材料"), AudioCue(60, "越界"))
                }, decode)
                assertEquals("[02:01] 本地材料", local.string("excerpt"))
                assertEquals("local", local.string("source"))
                assertEquals("android_local", local.string("executor"))
                assertTrue(local.toString().encodeToByteArray().size <= 49152)
            }
            val missing = transcribeVideo(request, ONLINE_FIRST, { emptyList() }, { emptySet() }, { _, _, _ -> error("no model") }) { error("no decode") }
            assertEquals(JsonPrimitive(false), missing["ok"])
            assertTrue(missing.toString().contains("tinyasr download zh"))
        } finally {
            server.stop(0)
        }
    }

    @Test fun silentCloudWindowKeepsNextWindowOnlineButMalformedResponsesFail() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val responses = listOf("""{"text":""}""", """{"text":"第二段"}""", "{}", """{"text":42}""", """{"text":null}""").iterator()
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            val body = responses.next().encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val cloud = whisperAsr("http://127.0.0.1:${server.address.port}/".toHttpUrl(), null, "whisper-1")
            val report = transcribeVideo(request.copy(frames = false, start = null, end = null), ONLINE_FIRST, { listOf(cloud) },
                { error("unexpected local lookup") }, { _, _, _ -> error("unexpected local ASR") }) { consume ->
                consume(0, ByteArray(64), 64)
                consume(300, ByteArray(64), 64)
            }
            assertEquals("[05:00] 第二段", report.string("excerpt"))
            assertTrue(report.getValue("limitations").jsonArray.isEmpty())
            repeat(3) {
                val error = runCatching { cloud.transcribe(ByteArray(64), 64) }.exceptionOrNull()
                assertEquals("Invalid ASR text", error?.message)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun localWindowsReuseOnlyVerifiedLanguages() = runBlocking {
        for ((packs, expected) in listOf(setOf("zh") to "zh", setOf("en") to "en", setOf("zh", "en") to "auto")) {
            var checks = 0
            val languages = mutableListOf<String>()
            transcribeVideo(request.copy(start = null, end = null), ONLINE_FIRST, { emptyList() }, { checks++; packs }, { language, _, _ ->
                languages += language
                emptyList()
            }) { consume ->
                consume(0, ByteArray(64), 64)
                consume(300, ByteArray(64), 64)
            }
            assertEquals(1, checks)
            assertEquals(listOf(expected, expected), languages)
        }
    }

    @Test fun modelChecksAreOfflineAndOnlyExplicitInstallationResumesVerifiedBytes() = runBlocking {
        val raw = "compressed fixture".encodeToByteArray()
        val gzip = ByteArrayOutputStream().also { stream -> GZIPOutputStream(stream).use { it.write(raw) } }.toByteArray()
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            requests.add(range.orEmpty())
            val start = if (range == "bytes=3-") 3 else 0
            if (start > 0) ex.responseHeaders.add("Content-Range", "bytes 3-${gzip.lastIndex}/${gzip.size}")
            ex.sendResponseHeaders(if (start == 0) 200 else 206, (gzip.size - start).toLong())
            ex.responseBody.use { it.write(gzip, start, gzip.size - start) }
        }
        server.start()
        val dir = createTempDirectory("tiny-model").toFile()
        try {
            val catalog = listOf("http://127.0.0.1:${server.address.port}",
                "zh zh.tzf ${gzip.size} ${sha(gzip)} ${raw.size} ${sha(raw)}")
            val models = TinyAsrModels(dir, catalog)
            assertTrue(models.installed().isEmpty())
            assertTrue(requests.isEmpty())
            dir.resolve("zh.tzf.gz.part").writeBytes(gzip.copyOf(3))
            models.install("zh")
            assertEquals(listOf("bytes=3-"), requests.toList())
            assertEquals(setOf("zh"), models.installed())
            dir.resolve("zh.tzf").writeBytes(ByteArray(raw.size))
            assertTrue(models.installed().isEmpty())
            val bad = TinyAsrModels(dir, catalog.map { it.replace(sha(raw), sha(gzip)) })
            assertTrue(runCatching { bad.install("zh") }.isFailure)
            assertEquals(listOf("zh.tzf"), dir.list()!!.toList())
            assertArrayEquals(ByteArray(raw.size), dir.resolve("zh.tzf").readBytes())
        } finally {
            dir.deleteRecursively()
            server.stop(0)
        }
    }
}
