package app.amber.core.automation.display

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.LinkedHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Bounded process-scoped cache of the last visible frame for each virtual display session
 * (`liveSessionId` / `runId`). Allows live `crossDeviceCard(kind="screen")` cards in chat
 * to seamlessly freeze on the last frame once the virtual display session ends.
 */
object VirtualDisplayLastFrameCache {
    private const val MAX_ENTRIES = 12

    data class FrozenFrame(
        val sessionId: String,
        val jpegBytes: ByteArray? = null,
        val filePath: String? = null,
        val capturedAtMs: Long = System.currentTimeMillis(),
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, FrozenFrame>(MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FrozenFrame>?): Boolean =
            size > MAX_ENTRIES
    }

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun recordBitmap(sessionId: String, bitmap: Bitmap) {
        val trimmed = sessionId.trim()
        if (trimmed.isEmpty()) return
        val bytes = runCatching {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) out.toByteArray() else null
        }.getOrNull() ?: return
        recordJpeg(trimmed, bytes)
    }

    fun recordJpeg(sessionId: String, jpegBytes: ByteArray, filePath: String? = null) {
        val trimmed = sessionId.trim()
        if (trimmed.isEmpty() || jpegBytes.isEmpty()) return
        synchronized(lock) {
            val existingPath = cache[trimmed]?.filePath
            cache[trimmed] = FrozenFrame(
                sessionId = trimmed,
                jpegBytes = jpegBytes,
                filePath = filePath ?: existingPath,
            )
        }
        _version.value = _version.value + 1L
    }

    fun recordFile(sessionId: String, filePath: String) {
        val trimmed = sessionId.trim()
        val path = filePath.trim()
        if (trimmed.isEmpty() || path.isEmpty()) return
        synchronized(lock) {
            val existingBytes = cache[trimmed]?.jpegBytes
            cache[trimmed] = FrozenFrame(
                sessionId = trimmed,
                jpegBytes = existingBytes,
                filePath = path,
            )
        }
        _version.value = _version.value + 1L
    }

    fun get(sessionId: String): FrozenFrame? {
        val trimmed = sessionId.trim()
        if (trimmed.isEmpty()) return null
        return synchronized(lock) { cache[trimmed] }
    }

    fun persistFinalFrame(sessionId: String, files: Set<File>) {
        if (files.isEmpty()) return
        val bytes = get(sessionId)?.jpegBytes ?: return
        files.filter { it.isFile }.forEach { file ->
            val output = AtomicFile(file)
            runCatching {
                val stream = output.startWrite()
                try {
                    stream.write(bytes)
                    output.finishWrite(stream)
                } catch (error: Exception) {
                    output.failWrite(stream)
                    throw error
                }
            }
        }
    }

    fun decodeImageBitmap(sessionId: String): ImageBitmap? {
        val frame = get(sessionId) ?: return null
        val bytes = frame.jpegBytes
        if (bytes != null && bytes.isNotEmpty()) {
            return runCatching {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
        val path = frame.filePath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        if (!file.exists()) return null
        return runCatching {
            BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
        }.getOrNull()
    }

    fun captureFromSource(sessionId: String, frameSource: VirtualDisplayFrameSource?) {
        val source = frameSource ?: return
        if (source.isClosed || source.latestStats.value?.unobservable == true) return
        val bitmap = runCatching { source.copyLatestBitmap() }.getOrNull() ?: return
        try {
            recordBitmap(sessionId, bitmap)
        } finally {
            runCatching { bitmap.recycle() }
        }
    }

    internal fun clearForTest() {
        synchronized(lock) { cache.clear() }
        _version.value = _version.value + 1L
    }
}
