package app.amber.ai.util

import java.io.File
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FileEncoderGeneratedPreviewTest {
    @Test
    fun exactJpegBytesDeterminePreviewQualityAndFallback() {
        val file = File.createTempFile("generated-preview", ".png")
        fun cache(edge: Int, quality: Int, size: Int) {
            val key = FileEncoderCache.Key(file.absolutePath, file.lastModified(), file.length(), "image/jpeg", edge, quality)
            FileEncoderCache.put(key, Base64.getEncoder().encodeToString(ByteArray(size)) to "image/jpeg")
        }
        fun previewSize() = Base64.getDecoder().decode(file.generatedImagePreview().substringAfter(',')).size
        try {
            // Both lengths encode to 699,052 characters. Padding distinguishes them.
            cache(1024, 78, 524_288)
            cache(1024, 58, 123)
            cache(640, 72, 45)
            assertEquals(524_288, previewSize())
            cache(1024, 78, 524_289)
            assertEquals(123, previewSize())
            cache(1024, 58, 524_289)
            assertEquals(45, previewSize())
            cache(640, 72, 524_289)
            assertThrows(IllegalArgumentException::class.java) { file.generatedImagePreview() }
        } finally {
            FileEncoderCache.clearCache()
            file.delete()
        }
    }
}
