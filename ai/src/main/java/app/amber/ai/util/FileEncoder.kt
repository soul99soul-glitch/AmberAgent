package app.amber.ai.util

import android.media.ExifInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import android.util.Base64OutputStream
import androidx.core.net.toUri
import app.amber.ai.ui.UIMessagePart
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

const val MAX_INLINE_MEDIA_BYTES: Long = 15L * 1024L * 1024L
const val MAX_CLOUD_RELAY_MEDIA_BYTES: Long = 8L * 1024L * 1024L

const val MEDIA_METADATA_FILE_NAME = "fileName"
const val MEDIA_METADATA_FILE_SIZE_BYTES = "fileSizeBytes"
const val MEDIA_METADATA_DURATION_SECONDS = "durationSeconds"
const val MEDIA_METADATA_THUMBNAIL_PATH = "thumbnailPath"

val OFFICIAL_OPENAI_AUDIO_FORMATS: Set<String> = setOf("wav", "mp3")

/** ISO BMFF ftyp brands for HEIC/HEIF containers (HEVC codec, Android 9+ / API 28). */
private val HEIF_BRANDS = setOf(
    "heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs",
    "mif1", "msf1",
)

/** ISO BMFF ftyp brands for AVIF containers (AV1 codec, Android 12+ / API 31). */
private val AVIF_BRANDS = setOf("avif", "avis")

data class EncodedImage(
    val base64: String,
    val mimeType: String
)

class ImageEncodingException(
    val imageUrl: String,
    cause: Throwable
) : IllegalArgumentException("Failed to encode image: ${cause.message}", cause)

class MediaEncodingException(
    val mediaUrl: String,
    cause: Throwable
) : IllegalArgumentException("Failed to encode media: ${cause.message}", cause)

/** Gemini inlineData needs bytes; unlike OpenAI it cannot accept a URL in its base64 field. */
internal suspend fun UIMessagePart.Image.resolveRemoteImage(client: Call.Factory): UIMessagePart.Image {
    if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) return this
    try {
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).awaitRemoteImage { response ->
                require(response.isSuccessful) { "Image download failed: HTTP ${response.code}" }
                val body = requireNotNull(response.body) { "Image download returned no body" }
                val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }
                require(mime in setOf("image/png", "image/jpeg", "image/webp", "image/gif")) {
                    "Unsupported remote image MIME type: $mime"
                }
                require(body.contentLength() <= MAX_REMOTE_IMAGE_BYTES) { "Remote image is too large" }
                val bytes = body.byteStream().use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        require(output.size() + read <= MAX_REMOTE_IMAGE_BYTES) { "Remote image is too large" }
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                }
                require(bytes.isNotEmpty()) { "Image download returned an empty body" }
                copy(url = "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(bytes))
            }
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw ImageEncodingException(url, error)
    }
}

/** The continuation owns this Call until the bounded body read finishes, not just its headers. */
private suspend fun Call.awaitRemoteImage(read: (Response) -> UIMessagePart.Image): UIMessagePart.Image =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                if (!continuation.isActive) {
                    response.close()
                    return
                }
                try {
                    val image = response.use(read)
                    if (continuation.isActive) continuation.resume(image)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }

            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        })
    }

private const val MAX_REMOTE_IMAGE_BYTES = 5 * 1024 * 1024

/**
 * Byte-weighted LRU cache for compressed base64 image payloads so multi-round
 * multimodal conversations avoid re-decoding and re-encoding the same local
 * images on every turn.
 */
object FileEncoderCache {
    private const val MAX_CACHE_BYTES = 12L * 1024L * 1024L
    private const val MAX_SINGLE_ENTRY_BYTES = MAX_CACHE_BYTES / 2L

    internal data class Key(
        val path: String,
        val lastModified: Long,
        val fileLength: Long,
        val mimeType: String,
        val maxDimension: Int,
        val quality: Int,
    )

    private class Entry(
        val value: Pair<String, String>,
        val bytes: Long,
    )

    private val lock = Any()
    private val map = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var totalBytes: Long = 0L

    internal fun get(key: Key): Pair<String, String>? = synchronized(lock) {
        map[key]?.value
    }

    internal fun put(key: Key, value: Pair<String, String>) {
        // UTF-16 String heap footprint (~2 bytes per char) + small fixed metadata overhead.
        val entryBytes = value.first.length.toLong() * 2L + 128L
        if (entryBytes > MAX_SINGLE_ENTRY_BYTES) return
        synchronized(lock) {
            map.remove(key)?.let { prev -> totalBytes -= prev.bytes }
            map[key] = Entry(value, entryBytes)
            totalBytes += entryBytes
            val iterator = map.entries.iterator()
            while (totalBytes > MAX_CACHE_BYTES && iterator.hasNext()) {
                val eldest = iterator.next()
                totalBytes -= eldest.value.bytes
                iterator.remove()
            }
        }
    }

    fun clearCache() {
        synchronized(lock) {
            map.clear()
            totalBytes = 0L
        }
    }

    fun trimMemory() = clearCache()
}

internal enum class ExifTransformType {
    NONE,
    FLIP_HORIZONTAL,
    ROTATE_180,
    FLIP_VERTICAL,
    TRANSPOSE,
    ROTATE_90,
    TRANSVERSE,
    ROTATE_270,
}

internal fun mapExifOrientationToTransform(orientation: Int): ExifTransformType = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransformType.FLIP_HORIZONTAL
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransformType.ROTATE_180
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransformType.FLIP_VERTICAL
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransformType.TRANSPOSE
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransformType.ROTATE_90
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransformType.TRANSVERSE
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransformType.ROTATE_270
    ExifInterface.ORIENTATION_NORMAL,
    ExifInterface.ORIENTATION_UNDEFINED
    -> ExifTransformType.NONE

    else -> ExifTransformType.NONE
}

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true): Result<EncodedImage> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val mimeType = file.guessMimeType().getOrThrow()
            // 统一进行压缩处理
            val (encoded, outputMimeType) = file.compressAndEncode(mimeType)
            EncodedImage(
                base64 = if (withPrefix) "data:$outputMimeType;base64,$encoded" else encoded,
                mimeType = outputMimeType
            )
        }

        this.url.startsWith("data:") -> {
            // 从 data URL 提取 mime type
            val mimeType = url.substringAfter("data:").substringBefore(";")
            EncodedImage(
                base64 = if (withPrefix) url else url.substringAfter("base64,"),
                mimeType = mimeType
            )
        }
        this.url.startsWith("http") -> {
            // HTTP URL 无法确定 mime type，默认使用 image/png
            EncodedImage(base64 = url, mimeType = "image/png")
        }
        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}.recoverCatching { error ->
    throw if (error is ImageEncodingException) error else ImageEncodingException(url, error)
}

fun localFileFromUrl(url: String): File? {
    if (!url.startsWith("file:", ignoreCase = true)) return null
    val uriPath = runCatching { URI(url).path }.getOrNull()?.takeIf { it.isNotBlank() }
    val rawPath = uriPath ?: url
        .removePrefix("file://")
        .removePrefix("file:")
        .substringBefore('?')
        .substringBefore('#')
    return rawPath.takeIf { it.isNotBlank() }?.let(::File)
}

fun isOfficialOpenAIHost(host: String): Boolean =
    host.trim().equals("api.openai.com", ignoreCase = true)

fun isOfficialOpenAIBaseUrl(baseUrl: String): Boolean {
    val host = runCatching { URI(baseUrl.trim()).host }.getOrNull().orEmpty()
    return isOfficialOpenAIHost(host)
}

fun resolveOpenAIAudioFormatOrNull(
    mime: String,
    fileName: String = "",
    url: String = "",
): String? {
    val normalizedMime = mime.lowercase(Locale.ROOT).substringBefore(';').trim()
    when (normalizedMime) {
        "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> return "wav"
        "audio/mpeg", "audio/mp3" -> return "mp3"
        "audio/mp4", "audio/m4a", "audio/x-m4a" -> return "m4a"
        "audio/aac", "audio/x-aac" -> return "aac"
        "audio/ogg", "application/ogg" -> return "ogg"
        "audio/flac", "audio/x-flac" -> return "flac"
        "audio/webm" -> return "webm"
    }
    val extCandidate = sequenceOf(fileName, url.substringBefore('?').substringBefore('#'))
        .map { it.substringAfterLast('/', it) }
        .mapNotNull { name ->
            val ext = name.substringAfterLast('.', "")
            ext.takeIf { it.isNotBlank() && ext != name }?.lowercase(Locale.ROOT)
        }
        .firstOrNull()
    return when (extCandidate) {
        "wav", "wave" -> "wav"
        "mp3" -> "mp3"
        "m4a" -> "m4a"
        "aac" -> "aac"
        "ogg", "oga", "opus" -> "ogg"
        "flac" -> "flac"
        "webm" -> "webm"
        else -> extCandidate
    }
}

fun UIMessagePart.Video.mediaDisplayName(): String {
    val fromMeta = (metadata?.get(MEDIA_METADATA_FILE_NAME) as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: (metadata?.get("app.amber.media.title") as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
    if (fromMeta != null) return fromMeta
    if (url.startsWith("data:", ignoreCase = true)) return "video"
    val fromUrl = localFileFromUrl(url)?.name
        ?: url.substringBefore('?').substringBefore('#').substringAfterLast('/').takeIf { it.isNotBlank() && !it.startsWith("data:") }
    return fromUrl ?: "video"
}

fun UIMessagePart.Audio.mediaDisplayName(): String {
    fileName.trim().takeIf { it.isNotEmpty() }?.let { return it }
    val fromMeta = (metadata?.get(MEDIA_METADATA_FILE_NAME) as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
    if (fromMeta != null) return fromMeta
    if (url.startsWith("data:", ignoreCase = true)) return "audio"
    val fromUrl = localFileFromUrl(url)?.name
        ?: url.substringBefore('?').substringBefore('#').substringAfterLast('/').takeIf { it.isNotBlank() && !it.startsWith("data:") }
    return fromUrl ?: "audio"
}

fun UIMessagePart.Video.mediaDurationSeconds(): Double? {
    val direct = (metadata?.get(MEDIA_METADATA_DURATION_SECONDS) as? JsonPrimitive)?.doubleOrNull
        ?: (metadata?.get(MEDIA_METADATA_DURATION_SECONDS) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    val legacy = (metadata?.get("app.amber.media.duration") as? JsonPrimitive)?.doubleOrNull
        ?: (metadata?.get("app.amber.media.duration") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    return (direct ?: legacy)?.takeIf { it.isFinite() && it > 0.0 }
}

fun UIMessagePart.Audio.mediaDurationSeconds(): Double? {
    val direct = (metadata?.get(MEDIA_METADATA_DURATION_SECONDS) as? JsonPrimitive)?.doubleOrNull
        ?: (metadata?.get(MEDIA_METADATA_DURATION_SECONDS) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    val legacy = (metadata?.get("app.amber.media.duration") as? JsonPrimitive)?.doubleOrNull
        ?: (metadata?.get("app.amber.media.duration") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    return (direct ?: legacy)?.takeIf { it.isFinite() && it > 0.0 }
}

fun UIMessagePart.Video.mediaFileSizeBytes(): Long? {
    val fromMeta = (metadata?.get(MEDIA_METADATA_FILE_SIZE_BYTES) as? JsonPrimitive)?.longOrNull
        ?: (metadata?.get(MEDIA_METADATA_FILE_SIZE_BYTES) as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
    if (fromMeta != null && fromMeta > 0L) return fromMeta
    return localFileFromUrl(url)?.takeIf { it.isFile }?.length()?.takeIf { it > 0L }
}

fun UIMessagePart.Audio.mediaFileSizeBytes(): Long? {
    val fromMeta = (metadata?.get(MEDIA_METADATA_FILE_SIZE_BYTES) as? JsonPrimitive)?.longOrNull
        ?: (metadata?.get(MEDIA_METADATA_FILE_SIZE_BYTES) as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
    if (fromMeta != null && fromMeta > 0L) return fromMeta
    return localFileFromUrl(url)?.takeIf { it.isFile }?.length()?.takeIf { it > 0L }
}

fun UIMessagePart.Video.mediaThumbnailPath(): String? =
    (metadata?.get(MEDIA_METADATA_THUMBNAIL_PATH) as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: (metadata?.get("app.amber.media.posterURL") as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }

fun formatMediaDurationLabel(seconds: Double): String {
    val totalSeconds = ceil(seconds).toLong().coerceAtLeast(0L)
    return if (totalSeconds >= 3600L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", totalSeconds / 3600L, (totalSeconds / 60L) % 60L, totalSeconds % 60L)
    } else {
        String.format(Locale.ROOT, "%d:%02d", totalSeconds / 60L, totalSeconds % 60L)
    }
}

fun UIMessagePart.Video.historicalMediaPlaceholder(): String =
    "[历史视频附件: ${mediaDisplayName()}]"

fun UIMessagePart.Audio.historicalMediaPlaceholder(): String =
    "[历史音频附件: ${mediaDisplayName()}]"

fun UIMessagePart.Video.earlierTurnMediaPlaceholder(): String {
    val name = mediaDisplayName()
    val duration = mediaDurationSeconds()?.let(::formatMediaDurationLabel)
    return if (duration != null) "[早期视频附件: $name, $duration]" else "[早期视频附件: $name]"
}

fun UIMessagePart.Audio.earlierTurnMediaPlaceholder(): String {
    val name = mediaDisplayName()
    val duration = mediaDurationSeconds()?.let(::formatMediaDurationLabel)
    return if (duration != null) "[早期音频附件: $name, $duration]" else "[早期音频附件: $name]"
}

fun UIMessagePart.Video.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    val normalizedMime = mime.takeIf { it.startsWith("video/", ignoreCase = true) } ?: "video/mp4"
    when {
        this.url.startsWith("file:", ignoreCase = true) -> {
            val file = localFileFromUrl(this.url)
                ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val fileLength = file.length()
            if (fileLength > MAX_INLINE_MEDIA_BYTES) {
                throw IllegalArgumentException(
                    "Media file exceeds 15 MB limit (${fileLength} bytes): ${this.url}"
                )
            }
            val encoded = file.encodeToBase64Streaming(maxBytes = MAX_INLINE_MEDIA_BYTES)
            if (withPrefix) "data:$normalizedMime;base64,$encoded" else encoded
        }

        this.url.startsWith("data:", ignoreCase = true) -> {
            val rawBase64 = this.url.substringAfter("base64,", "")
            require(rawBase64.isNotBlank()) { "Invalid data URL: ${this.url}" }
            val estimatedBytes = (rawBase64.length.toLong() * 3L) / 4L
            require(estimatedBytes <= MAX_INLINE_MEDIA_BYTES) {
                "Media data URL exceeds 15 MB limit ($estimatedBytes bytes)"
            }
            if (withPrefix) this.url else rawBase64
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}.recoverCatching { error ->
    throw if (error is MediaEncodingException) error else MediaEncodingException(url, error)
}

fun UIMessagePart.Audio.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    val normalizedMime = mime.takeIf { it.startsWith("audio/", ignoreCase = true) } ?: "audio/mpeg"
    when {
        this.url.startsWith("file:", ignoreCase = true) -> {
            val file = localFileFromUrl(this.url)
                ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val fileLength = file.length()
            if (fileLength > MAX_INLINE_MEDIA_BYTES) {
                throw IllegalArgumentException(
                    "Media file exceeds 15 MB limit (${fileLength} bytes): ${this.url}"
                )
            }
            val encoded = file.encodeToBase64Streaming(maxBytes = MAX_INLINE_MEDIA_BYTES)
            if (withPrefix) "data:$normalizedMime;base64,$encoded" else encoded
        }

        this.url.startsWith("data:", ignoreCase = true) -> {
            val rawBase64 = this.url.substringAfter("base64,", "")
            require(rawBase64.isNotBlank()) { "Invalid data URL: ${this.url}" }
            val estimatedBytes = (rawBase64.length.toLong() * 3L) / 4L
            require(estimatedBytes <= MAX_INLINE_MEDIA_BYTES) {
                "Media data URL exceeds 15 MB limit ($estimatedBytes bytes)"
            }
            if (withPrefix) this.url else rawBase64
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}.recoverCatching { error ->
    throw if (error is MediaEncodingException) error else MediaEncodingException(url, error)
}

/** Small request-only previews for inspecting generated images. Never forward animated originals. */
fun File.generatedImagePreview(): String {
    for ((edge, quality) in listOf(1024 to 78, 1024 to 58, 640 to 72)) {
        val (encoded, mime) = compressAndEncode("image/jpeg", maxDimension = edge, quality = quality)
        // NO_WRAP keeps padding. Recover the exact JPEG byte count, including on cache hits.
        val padding = when {
            encoded.endsWith("==") -> 2
            encoded.endsWith('=') -> 1
            else -> 0
        }
        val jpegBytes = encoded.length / 4 * 3 - padding
        if (jpegBytes in 1..524_288) return "data:$mime;base64,$encoded"
    }
    throw IllegalArgumentException("Generated preview too large")
}

private fun File.compressAndEncode(
    mimeType: String,
    maxDimension: Int = 2048,
    quality: Int = 85
): Pair<String, String> {
    val cacheKey = FileEncoderCache.Key(
        path = absolutePath,
        lastModified = lastModified(),
        fileLength = length(),
        mimeType = mimeType,
        maxDimension = maxDimension,
        quality = quality,
    )
    FileEncoderCache.get(cacheKey)?.let { return it }

    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") {
        val result = Pair(encodeToBase64Streaming(), mimeType)
        FileEncoderCache.put(cacheKey, result)
        return result
    }

    // 读取图片尺寸
    val options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeFile(absolutePath, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) {
        throw IllegalArgumentException("Failed to decode image dimensions: $absolutePath")
    }

    // 强制压缩处理
    options.inSampleSize = calculateInSampleSize(options, maxDimension, maxDimension)
    options.inJustDecodeBounds = false

    val bitmap = BitmapFactory.decodeFile(absolutePath, options)
        ?: throw IllegalArgumentException(
            when {
                mimeType == "image/heic" && android.os.Build.VERSION.SDK_INT < 28 ->
                    "Failed to decode image: HEIC format requires Android 9 or above"
                mimeType == "image/avif" && android.os.Build.VERSION.SDK_INT < 31 ->
                    "Failed to decode image: AVIF format requires Android 12 or above"
                else ->
                    "Failed to decode image: $absolutePath"
            }
        )
    val normalizedBitmap = normalizeByExif(bitmap)

    val result = try {
        val byteArrayOutputStream = ByteArrayOutputStream()
        // 强制使用 JPEG 格式，因为很多提供商不支持 webp
        Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
            normalizedBitmap.compress(Bitmap.CompressFormat.JPEG, quality, base64Stream)
        }
        Pair(byteArrayOutputStream.toString(Charsets.ISO_8859_1.name()), "image/jpeg")
    } finally {
        if (normalizedBitmap !== bitmap) {
            normalizedBitmap.recycle()
        }
        bitmap.recycle()
    }
    FileEncoderCache.put(cacheKey, result)
    return result
}

private fun File.normalizeByExif(bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        ExifInterface(absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val transform = mapExifOrientationToTransform(orientation)
    return applyExifTransform(bitmap, transform)
}

private fun applyExifTransform(bitmap: Bitmap, transform: ExifTransformType): Bitmap {
    if (transform == ExifTransformType.NONE) return bitmap

    val matrix = Matrix()
    when (transform) {
        ExifTransformType.NONE -> return bitmap
        ExifTransformType.FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifTransformType.ROTATE_180 -> matrix.setRotate(180f)
        ExifTransformType.FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifTransformType.TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_90 -> matrix.setRotate(90f)
        ExifTransformType.TRANSVERSE -> {
            matrix.setRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_270 -> matrix.setRotate(270f)
    }

    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrElse { bitmap }
}

private fun File.encodeToBase64Streaming(maxBytes: Long? = null): String {
    val fileLen = length()
    if (maxBytes != null && fileLen > maxBytes) {
        throw IllegalArgumentException("Media file exceeds $maxBytes byte limit ($fileLen bytes): $absolutePath")
    }
    val initialCapacity = ((fileLen.coerceAtMost(MAX_INLINE_MEDIA_BYTES) * 4L) / 3L + 64L)
        .coerceIn(256L, Int.MAX_VALUE.toLong())
        .toInt()
    val byteArrayOutputStream = ByteArrayOutputStream(initialCapacity)
    java.util.Base64.getEncoder().wrap(byteArrayOutputStream).use { base64Stream ->
        inputStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            var totalRead = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                totalRead += read
                if (maxBytes != null && totalRead > maxBytes) {
                    throw IllegalArgumentException(
                        "Media file exceeds $maxBytes byte limit (read $totalRead bytes): $absolutePath"
                    )
                }
                base64Stream.write(buffer, 0, read)
            }
        }
    }
    return byteArrayOutputStream.toString(Charsets.ISO_8859_1.name())
}

private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
    val height = options.outHeight
    val width = options.outWidth
    var inSampleSize = 1
    while ((height / inSampleSize) > reqHeight || (width / inSampleSize) > reqWidth) {
        inSampleSize *= 2
    }
    // Safety net: cap decoded pixel count at ~16 MP to prevent OOM on
    // ultra-high-res sensors (50 MP+) and panoramas.
    val maxPixels = 16_000_000L
    while ((width.toLong() / inSampleSize) * (height.toLong() / inSampleSize) > maxPixels) {
        inSampleSize *= 2
    }
    return inSampleSize
}

private fun File.guessMimeType(): Result<String> = runCatching {
    inputStream().use { input ->
        val bytes = ByteArray(16)
        val read = input.read(bytes)
        if (read < 12) error("File too short to determine MIME type")

        // 判断 HEIC/HEIF 格式：ISO BMFF ftyp box at offset 4.
        // Common brands: heic, heix, hevc, hevx, heim, heis, hevm, hevs,
        // mif1, msf1, avif, avis — all are HEIF-family containers that
        // Android 9+ (API 28) can decode via BitmapFactory.
        val ftypTag = bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII)
        if (ftypTag == "ftyp") {
            val brand = bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII)
            if (brand in HEIF_BRANDS) return@runCatching "image/heic"
            if (brand in AVIF_BRANDS) return@runCatching "image/avif"
        }

        // 判断 JPEG 格式：开头为 0xFF 0xD8
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            return@runCatching "image/jpeg"
        }

        // 判断 PNG 格式：开头为 89 50 4E 47 0D 0A 1A 0A
        if (bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        ) {
            return@runCatching "image/png"
        }

        // 判断WebP格式：开头为 "RIFF" + 4字节长度 + "WEBP"
        if (bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" && bytes.copyOfRange(8, 12)
                .toString(Charsets.US_ASCII) == "WEBP"
        ) {
            return@runCatching "image/webp"
        }

        // 判断 GIF 格式：开头为 "GIF89a" 或 "GIF87a"
        val header = bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII)
        if (header == "GIF89a" || header == "GIF87a") {
            return@runCatching "image/gif"
        }

        error(
            "Failed to guess MIME type: $header, ${
                bytes.joinToString(",") {
                    it.toUByte().toString()
                }
            }"
        )
    }
}
