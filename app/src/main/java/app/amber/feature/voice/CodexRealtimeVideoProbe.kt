package app.amber.feature.voice

import android.graphics.Bitmap
import android.util.Log
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplaySession
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

internal const val VIDEO_TAG = "AmberLiveVideoProbe"

internal enum class AnswerVideoStatus { ACCEPTED, REJECTED_PORT_ZERO, INACTIVE, MISSING }

internal data class AnswerVideo(
    val status: AnswerVideoStatus,
    val port: Int? = null,
    val direction: String? = null,
    val codecs: List<String> = emptyList(),
)

internal fun inspectAnswerSdpVideoStatus(answerSdp: String): AnswerVideo {
    val lines = answerSdp.lines().map { it.trim() }
    val start = lines.indexOfFirst { it.startsWith("m=video ") }
    if (start < 0) return AnswerVideo(AnswerVideoStatus.MISSING)
    val media = lines[start].split(Regex("\\s+"))
    val port = media.getOrNull(1)?.substringBefore('/')?.toIntOrNull()
    val section = lines.drop(start + 1).takeWhile { !it.startsWith("m=") }
    val directions = setOf("a=recvonly", "a=sendrecv", "a=sendonly", "a=inactive")
    val direction = (section.firstOrNull { it in directions }
        ?: lines.takeWhile { !it.startsWith("m=") }.firstOrNull { it in directions }
        ?: "a=sendrecv").removePrefix("a=")
    val mapping = Regex("a=rtpmap:(\\d+) +([A-Za-z0-9_-]{1,32})/.*")
    val codecs = section.mapNotNull { mapping.matchEntire(it)?.groupValues }
        .filter { it[1] in media.drop(3) }.map { it[2] }.distinct()
    val status = when {
        port == 0 -> AnswerVideoStatus.REJECTED_PORT_ZERO
        port == null || port !in 1..65535 || direction !in listOf("recvonly", "sendrecv") -> AnswerVideoStatus.INACTIVE
        else -> AnswerVideoStatus.ACCEPTED
    }
    return AnswerVideo(status, port, direction, codecs)
}

internal fun videoAnswerStatus(answerSdp: String): AnswerVideoStatus {
    val status = inspectAnswerSdpVideoStatus(answerSdp).status
    if (status == AnswerVideoStatus.MISSING) throw CodexRealtimeException.WebRtcFailure("应答缺少视频通道")
    return status
}

internal suspend fun connectWithVideoFallback(
    enabled: Boolean,
    onRejected: (Int?) -> Unit,
    attempt: suspend (Boolean) -> Unit,
) {
    try {
        attempt(enabled)
    } catch (failure: Exception) {
        if (!enabled || failure is CancellationException) throw failure
        val code = when (failure) {
            is CodexRealtimeException.HttpFailure -> failure.statusCode.takeIf { it == 400 || it == 422 } ?: throw failure
            is CodexRealtimeException.WebRtcFailure, is RuntimeException -> null
            else -> throw failure
        }
        onRejected(code)
        attempt(false)
    }
}

internal fun probeSize(width: Int, height: Int): Pair<Int, Int> {
    val longest = maxOf(width, height, 540)
    fun even(side: Int) = (side * 540 / longest).coerceAtLeast(2) and -2
    return even(width) to even(height)
}

// BT.601 limited range. Average each 2x2 block before subsampling chroma.
internal fun writeProbeI420(
    pixels: IntArray, width: Int, height: Int,
    y: ByteBuffer, strideY: Int, u: ByteBuffer, strideU: Int, v: ByteBuffer, strideV: Int,
) {
    for (row in 0 until height step 2) for (col in 0 until width step 2) {
        var red = 0
        var green = 0
        var blue = 0
        for (dy in 0..1) for (dx in 0..1) {
            val color = pixels[(row + dy) * width + col + dx]
            val r = color shr 16 and 255
            val g = color shr 8 and 255
            val b = color and 255
            red += r
            green += g
            blue += b
            y.put((row + dy) * strideY + col + dx, (((66*r + 129*g + 25*b + 128) shr 8) + 16).toByte())
        }
        u.put(row/2 * strideU + col/2, (((-38*red - 74*green + 112*blue + 512) shr 10) + 128).toByte())
        v.put(row/2 * strideV + col/2, (((112*red - 94*green - 18*blue + 512) shr 10) + 128).toByte())
    }
}

internal class CodexRealtimeVideoProbe(private val enabled: () -> Boolean) {
    private val egl = EglBase.create()
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var job: Job? = null
    private var sent = 0

    fun configure(builder: PeerConnectionFactory.Builder) {
        builder.setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, false, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
    }

    fun attach(factory: PeerConnectionFactory, peer: PeerConnection) {
        val video = factory.createVideoSource(true).also { source = it }
        val local = factory.createVideoTrack("amber-vscreen", video).also { track = it }
        val transceiver = peer.addTransceiver(local,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
        val codecs = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        if (codecs.any { it.name.equals("H264", true) }) {
            transceiver.setCodecPreferences(codecs.sortedByDescending { it.name.equals("H264", true) })
        }
    }

    @Synchronized fun start() {
        val observer = source?.capturerObserver ?: return
        observer.onCapturerStarted(true)
        job = CoroutineScope(Dispatchers.Default).launch {
            while (isActive && enabled()) {
                try {
                    sendLatest()
                } catch (_: RuntimeException) {
                    Log.i(VIDEO_TAG, "frameSkipped=true")
                }
                delay(1000)
            }
        }
    }

    private fun sendLatest() {
        val run = VirtualDisplayRunRegistry.activeRuns.value.values.singleOrNull {
            (it.session as? VirtualDisplaySession)?.isGenerationValid == true
        } ?: return
        val session = run.session as? VirtualDisplaySession ?: return
        val frames = session.frameSource
        fun visible() = enabled() && session.isGenerationValid && !frames.isClosed &&
            frames.latestStats.value?.unobservable == false && run.controlState.value == VirtualDisplayRunControlState.RUNNING &&
            VirtualDisplayRunRegistry.get(run.runId) === run && session.controller.observedTargetPackage() == session.packageName
        if (!visible()) return
        val bitmap = frames.copyLatestBitmap() ?: return
        try {
            val (w, h) = probeSize(bitmap.width, bitmap.height)
            val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
            val pixels = IntArray(w * h)
            try {
                scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
            val buffer = JavaI420Buffer.allocate(w, h)
            try {
                writeProbeI420(pixels, w, h, buffer.dataY, buffer.strideY, buffer.dataU, buffer.strideU,
                    buffer.dataV, buffer.strideV)
                if (!visible()) return
                synchronized(this) {
                    val observer = source?.capturerObserver ?: return
                    observer.onFrameCaptured(VideoFrame(buffer, 0, System.nanoTime()))
                    sent++
                    if (sent == 1 || sent % 30 == 0) Log.i(VIDEO_TAG, "framesSent=$sent")
                }
            } finally {
                buffer.release()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Synchronized fun stop() {
        job?.cancel()
        if (job != null) runCatching { source?.capturerObserver?.onCapturerStopped() }
        runCatching { track?.dispose() }
        track = null
        runCatching { source?.dispose() }
        source = null
        Log.i(VIDEO_TAG, "framesSent=$sent")
    }

    fun releaseEgl() = egl.release()
}
