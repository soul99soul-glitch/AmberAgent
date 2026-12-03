package app.amber.core.automation.display

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import app.amber.feature.macgateway.DeviceToolContract
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class VirtualScreenRecordingProfile(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val durationSeconds: Int,
    val maxBytes: Long,
)

data class VirtualScreenRecordingOutput(
    val videoFile: File,
    val posterJpegBytes: ByteArray?,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
)

/**
 * Records an active Android virtual display's [VirtualDisplayFrameSource] into a bounded H.264 MP4
 * file (Phase 2 Addendum F-lite: H.264 MP4, 1..30 seconds, hard cap <= 8 MiB).
 */
object VirtualDisplayScreenRecorder {
    const val MAX_VIDEO_BYTES: Long = DeviceToolContract.MAX_SCREEN_RECORD_BYTES.toLong()
    private const val MP4_CONTAINER_HEADROOM_BYTES: Long = 256L * 1024L
    private const val MAX_EDGE_PX = 720
    private const val DEFAULT_FPS = 10
    private const val MIN_BITRATE_BPS = 350_000
    private const val MAX_BITRATE_BPS = 2_200_000

    /**
     * Pure budget calculation choosing 16-aligned dimensions and H.264 bitrate so the encoded clip
     * stays safely below [maxBytes] (8 MiB).
     */
    fun computeProfile(
        sourceWidth: Int,
        sourceHeight: Int,
        requestedSeconds: Int,
        maxBytes: Long = MAX_VIDEO_BYTES,
    ): VirtualScreenRecordingProfile {
        val clampedSeconds = requestedSeconds.coerceIn(
            DeviceToolContract.MIN_SCREEN_RECORD_SECONDS,
            DeviceToolContract.MAX_SCREEN_RECORD_SECONDS,
        )
        val safeW = sourceWidth.coerceAtLeast(160)
        val safeH = sourceHeight.coerceAtLeast(160)
        val longest = maxOf(safeW, safeH)
        val scale = if (longest > MAX_EDGE_PX) MAX_EDGE_PX.toFloat() / longest.toFloat() else 1f
        val targetW = align16((safeW * scale).toInt().coerceAtLeast(160))
        val targetH = align16((safeH * scale).toInt().coerceAtLeast(160))

        val usableBytes = (maxBytes - MP4_CONTAINER_HEADROOM_BYTES).coerceAtLeast(256L * 1024L)
        // Reserve 15% safety margin for VBR spikes & container overhead.
        val budgetedBps = ((usableBytes * 8.0 * 0.85) / clampedSeconds.toDouble()).toInt()
        val bitrate = budgetedBps.coerceIn(MIN_BITRATE_BPS, MAX_BITRATE_BPS)
        return VirtualScreenRecordingProfile(
            width = targetW,
            height = targetH,
            fps = DEFAULT_FPS,
            bitrateBps = bitrate,
            durationSeconds = clampedSeconds,
            maxBytes = maxBytes,
        )
    }

    private fun align16(value: Int): Int {
        val aligned = (value / 16) * 16
        return aligned.coerceAtLeast(160)
    }

    suspend fun record(
        frameSource: VirtualDisplayFrameSource,
        outputFile: File,
        requestedSeconds: Int = DeviceToolContract.DEFAULT_SCREEN_RECORD_SECONDS,
        maxBytes: Long = MAX_VIDEO_BYTES,
        isStillActive: () -> Boolean = { !frameSource.isClosed },
    ): VirtualScreenRecordingOutput = withContext(Dispatchers.IO) {
        val profile = computeProfile(
            sourceWidth = frameSource.width,
            sourceHeight = frameSource.height,
            requestedSeconds = requestedSeconds,
            maxBytes = maxBytes,
        )
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, profile.width, profile.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var inputSurface: android.view.Surface? = null
        var posterBytes: ByteArray? = null
        val bufferInfo = MediaCodec.BufferInfo()
        val startMs = SystemClock.elapsedRealtime()
        val targetDurationMs = profile.durationSeconds * 1_000L
        val frameIntervalMs = (1_000L / profile.fps).coerceAtLeast(50L)
        val byteBudget = (profile.maxBytes - MP4_CONTAINER_HEADROOM_BYTES).coerceAtLeast(256L * 1024L)
        var writtenBytes = 0L
        var byteBudgetReached = false
        var framesRendered = 0
        var firstFrameUs: Long? = null
        var durationMs = 0L

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            suspend fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) codec.signalEndOfInputStream()
                val drainDeadlineMs = SystemClock.elapsedRealtime() + 2_000L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            check(SystemClock.elapsedRealtime() < drainDeadlineMs) { "virtual_screen_record_finalize_timeout" }
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = muxer!!.addTrack(codec.outputFormat)
                                muxer!!.start()
                                muxerStarted = true
                            }
                        }
                        outIndex >= 0 -> {
                            val encoded = codec.getOutputBuffer(outIndex)
                            if (encoded != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted && trackIndex >= 0
                            ) {
                                val firstUs = firstFrameUs ?: bufferInfo.presentationTimeUs.also { firstFrameUs = it }
                                val presentationUs = (bufferInfo.presentationTimeUs - firstUs).coerceAtLeast(0L)
                                if (writtenBytes + bufferInfo.size > byteBudget) byteBudgetReached = true
                                if (presentationUs < targetDurationMs * 1_000L && !byteBudgetReached) {
                                    bufferInfo.presentationTimeUs = presentationUs
                                    encoded.position(bufferInfo.offset)
                                    encoded.limit(bufferInfo.offset + bufferInfo.size)
                                    muxer!!.writeSampleData(trackIndex, encoded, bufferInfo)
                                    writtenBytes += bufferInfo.size
                                    durationMs = (presentationUs / 1_000L + frameIntervalMs).coerceAtMost(targetDurationMs)
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                }
            }

            val destRect = Rect(0, 0, profile.width, profile.height)
            var lastBitmap: Bitmap? = null
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val elapsedMs = SystemClock.elapsedRealtime() - startMs
                    if (elapsedMs >= targetDurationMs) break
                    if (!isStillActive()) break
                    if (byteBudgetReached || writtenBytes >= byteBudget) break

                    val fresh = frameSource.copyLatestBitmap()
                    val frame = if (fresh != null) {
                        lastBitmap?.recycle()
                        lastBitmap = fresh
                        fresh
                    } else {
                        lastBitmap
                    }
                    if (frame != null) {
                        if (posterBytes == null) {
                            posterBytes = encodePosterJpeg(frame)
                        }
                        val surface = inputSurface!!
                        val canvas = surface.lockHardwareCanvas()
                        try {
                            canvas.drawBitmap(frame, null, destRect, null)
                        } finally {
                            surface.unlockCanvasAndPost(canvas)
                        }
                        framesRendered++
                    }
                    drainEncoder(endOfStream = false)
                    delay(frameIntervalMs)
                }
            } finally {
                lastBitmap?.recycle()
            }

            if (framesRendered == 0) {
                throw IllegalStateException("virtual_screen_no_frames")
            }
            drainEncoder(endOfStream = true)
            check(durationMs > 0L) { "virtual_screen_record_empty" }
            muxerStarted = false
            muxer.stop()
        } catch (error: Throwable) {
            runCatching { outputFile.delete() }
            throw error
        } finally {
            runCatching { inputSurface?.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching {
                if (muxerStarted) muxer?.stop()
            }
            runCatching { muxer?.release() }
        }

        val finalSize = outputFile.length()
        if (finalSize <= 0L) {
            outputFile.delete()
            throw IllegalStateException("virtual_screen_record_empty")
        }
        if (finalSize > profile.maxBytes) {
            outputFile.delete()
            throw IllegalStateException("virtual_screen_record_exceeds_limit")
        }
        VirtualScreenRecordingOutput(
            videoFile = outputFile,
            posterJpegBytes = posterBytes,
            durationMs = durationMs,
            sizeBytes = finalSize,
            width = profile.width,
            height = profile.height,
        )
    }

    private fun encodePosterJpeg(bitmap: Bitmap): ByteArray? = runCatching {
        val maxEdge = 720
        val longest = maxOf(bitmap.width, bitmap.height)
        val target = if (longest > maxEdge) {
            val scale = maxEdge.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        try {
            val out = ByteArrayOutputStream()
            if (target.compress(Bitmap.CompressFormat.JPEG, 78, out)) out.toByteArray() else null
        } finally {
            if (target !== bitmap) target.recycle()
        }
    }.getOrNull()
}
