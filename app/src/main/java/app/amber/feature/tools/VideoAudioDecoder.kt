package app.amber.feature.tools

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val PCM_RATE = 16_000
internal const val WINDOW_SECONDS = 300
internal const val WAV_HEADER = 44

// One reusable 5-minute buffer. The consumer must finish with it before returning.
internal class PcmWindows(private val start: Int, private val end: Int?) {
    val bytes = ByteArray(WAV_HEADER + PCM_RATE * WINDOW_SECONDS * 2)
    private var count = WAV_HEADER
    private var rate = 0
    private var weight = 0
    private var sum = 0.0
    private var offset = start

    suspend fun push(
        data: ByteBuffer, ptsUs: Long, formatRate: Int, channels: Int, encoding: Int,
        consume: suspend (Int, ByteArray, Int) -> Unit,
    ) {
        require(formatRate > 0 && channels > 0)
        if (rate != formatRate) {
            rate = formatRate
            weight = 0
            sum = 0.0
        }
        val width = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> error("Unsupported PCM")
        }
        data.order(ByteOrder.LITTLE_ENDIAN)
        val frames = data.remaining() / (channels * width)
        fun boundary(second: Int) = (((second * 1_000_000L - ptsUs).coerceAtLeast(0) * rate + 999_999) /
            1_000_000).coerceAtMost(frames.toLong()).toInt()
        val first = boundary(start)
        val last = end?.let(::boundary) ?: frames
        data.position(data.position() + first * channels * width)
        for (frame in first until last) {
            var mixed = 0.0
            repeat(channels) {
                mixed += when (encoding) {
                    AudioFormat.ENCODING_PCM_FLOAT -> data.float * 32768.0
                    AudioFormat.ENCODING_PCM_32BIT -> (data.int shr 16).toDouble()
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> { data.get(); data.short.toDouble() }
                    AudioFormat.ENCODING_PCM_8BIT -> ((data.get().toInt() and 255) - 128) * 256.0
                    else -> data.short.toDouble()
                }
            }
            // Integrate each source frame over its share of a 16 kHz sample, including fractional ratios.
            var left = PCM_RATE
            while (left > 0) {
                val n = minOf(left, rate - weight)
                sum += mixed * n
                left -= n
                weight += n
                if (weight == rate) {
                    val sample = (sum / rate / channels).toInt().coerceIn(-32768, 32767)
                    bytes[count++] = sample.toByte()
                    bytes[count++] = (sample shr 8).toByte()
                    sum = 0.0
                    weight = 0
                    if (count == bytes.size) flush(consume)
                }
            }
        }
    }

    suspend fun flush(consume: suspend (Int, ByteArray, Int) -> Unit) {
        if (count == WAV_HEADER) return
        consume(offset, bytes, count)
        count = WAV_HEADER
        offset += WINDOW_SECONDS
    }
}

internal suspend fun decodeVideoAudio(
    context: Context, source: ResolvedMediaSource, start: Int, end: Int?,
    consume: suspend (Int, ByteArray, Int) -> Unit,
) {
    val extractor = MediaExtractor()
    var staged: File? = null
    try {
        when {
            source.localFile != null -> {
                val file = checkNotNull(source.localFile)
                check(file.canonicalFile == file)
                val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
                try {
                    extractor.setDataSource(fd)
                } finally {
                    Os.close(fd)
                }
            }
            source.contentUri != null -> extractor.setDataSource(context, checkNotNull(source.contentUri), null)
            else -> {
                val temp = File.createTempFile("video", ".media", context.cacheDir)
                staged = temp
                temp.outputStream().use { source.copyTo(it, Long.MAX_VALUE) }
                FileInputStream(temp).use { extractor.setDataSource(it.fd) }
            }
        }
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: error("No audio track")
        extractor.selectTrack(track)
        if (start > 0) extractor.seekTo(start * 1_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val format = extractor.getTrackFormat(track)
        val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
        val windows = PcmWindows(start, end)
        val stop = end?.times(1_000_000L) ?: Long.MAX_VALUE
        suspend fun output(buffer: ByteBuffer, pts: Long, fmt: MediaFormat) {
            windows.push(buffer, pts, fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                else AudioFormat.ENCODING_PCM_16BIT, consume)
        }
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
            val buffer = ByteBuffer.allocateDirect(maxOf(65536, if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtMost(1024 * 1024) else 0))
            while (extractor.sampleTime in 0 until stop) {
                currentCoroutineContext().ensureActive()
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                buffer.position(0).limit(size)
                output(buffer, extractor.sampleTime, format)
                if (!extractor.advance()) break
            }
        } else {
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(10_000)
                        if (index >= 0) {
                            val pts = extractor.sampleTime
                            val size = if (pts < 0 || pts >= stop) -1 else
                                extractor.readSampleData(checkNotNull(codec.getInputBuffer(index)), 0)
                            inputDone = size < 0
                            codec.queueInputBuffer(index, 0, maxOf(size, 0), maxOf(pts, 0),
                                if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                            if (!inputDone) extractor.advance()
                        }
                    }
                    val index = codec.dequeueOutputBuffer(info, 10_000)
                    if (index < 0) continue
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            output(checkNotNull(codec.getOutputBuffer(index)), info.presentationTimeUs, codec.getOutputFormat(index))
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            } finally {
                codec.release()
            }
        }
        windows.flush(consume)
    } finally {
        extractor.release()
        staged?.delete()
    }
}
