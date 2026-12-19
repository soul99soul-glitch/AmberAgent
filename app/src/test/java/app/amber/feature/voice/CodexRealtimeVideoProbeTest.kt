package app.amber.feature.voice

import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CodexRealtimeVideoProbeTest {
    @Test fun mediaDirectionAndCodecsAreScopedToVideo() {
        val audio = "v=0\r\nm=audio 9 RTP/AVP 111\r\na=sendonly\r\n"
        val offer = audio + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=recvonly\r\na=rtpmap:96 H264/90000\r\n"
        assertEquals(AnswerVideoStatus.MISSING, inspectAnswerSdpVideoStatus(audio).status)
        assertEquals(AnswerVideo(AnswerVideoStatus.ACCEPTED, 9, "recvonly", listOf("H264")),
            inspectAnswerSdpVideoStatus(offer + "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\na=inactive"))
        assertEquals(AnswerVideoStatus.REJECTED_PORT_ZERO,
            inspectAnswerSdpVideoStatus(offer.replace("video 9", "video 0")).status)
        for (direction in listOf("inactive", "sendonly")) {
            assertEquals(AnswerVideoStatus.INACTIVE, inspectAnswerSdpVideoStatus(offer.replace("recvonly", direction)).status)
        }
    }

    @Test fun evenScaleAndPaddedI420Planes() {
        assertEquals(302 to 540, probeSize(1080, 1920))
        assertEquals(540 to 302, probeSize(1920, 1080))
        assertEquals(320 to 240, probeSize(321, 241))
        val y = ByteBuffer.allocate(12)
        val u = ByteBuffer.allocate(4)
        val v = ByteBuffer.allocate(4)
        writeProbeI420(IntArray(8) { if (it % 4 < 2) 0xffff0000.toInt() else -1 }, 4, 2, y, 6, u, 4, v, 4)
        assertEquals(82, y[6].toInt())
        assertEquals(235, y[9].toInt() and 255)
        assertEquals(90, u[0].toInt())
        assertEquals(240, v[0].toInt() and 255)
        assertEquals(128, u[1].toInt() and 255)
        assertEquals(0, y[4].toInt())
    }

    @Test fun missingVideoAndPeerFailuresRetryOnceButCancellationPropagates() = runBlocking {
        for (cause in listOf(null, CodexRealtimeException.WebRtcFailure("peer"), IllegalStateException("egl"),
            kotlinx.coroutines.CancellationException(), java.io.IOException())) {
            val attempts = mutableListOf<Boolean>()
            val audioFailure = IllegalStateException("audio")
            val failure = runCatching {
                connectWithVideoFallback(true, { assertNull(it) }) { video ->
                    attempts += video
                    if (!video) throw audioFailure
                    if (cause != null) throw cause
                    videoAnswerStatus("v=0\r\nm=audio 9 RTP/AVP 111\r\n")
                }
            }.exceptionOrNull()
            if (cause is kotlinx.coroutines.CancellationException || cause is java.io.IOException) {
                assertSame(cause, failure)
                assertEquals(listOf(true), attempts)
            } else {
                assertSame(audioFailure, failure)
                assertEquals(listOf(true, false), attempts)
            }
        }
    }

    @Test fun rejectsVideoOnlyOnceThenRebuildsAudio() = runBlocking {
        for (code in listOf(400, 422, 403, 429, 500)) {
            val attempts = mutableListOf<Boolean>()
            val failure = runCatching {
                connectWithVideoFallback(true, { assertEquals(code, it) }) { video ->
                    attempts += video
                    if (video) throw CodexRealtimeException.HttpFailure(code, "")
                }
            }.exceptionOrNull()
            if (code in listOf(400, 422)) {
                assertNull(failure)
                assertEquals(listOf(true, false), attempts)
            } else {
                assertTrue(failure is CodexRealtimeException.HttpFailure)
                assertEquals(listOf(true), attempts)
            }
        }
    }

    @Test fun defaultIsAudioOnlyEvenOn400() = runBlocking {
        val attempts = mutableListOf<Boolean>()
        val failure = runCatching {
            connectWithVideoFallback(AndroidVoiceSettings().codexRealtimeVideoProbeEnabled, { fail() }) {
                attempts += it
                throw CodexRealtimeException.HttpFailure(400, "")
            }
        }.exceptionOrNull()
        assertEquals(listOf(false), attempts)
        assertTrue(failure is CodexRealtimeException.HttpFailure)
    }
}
