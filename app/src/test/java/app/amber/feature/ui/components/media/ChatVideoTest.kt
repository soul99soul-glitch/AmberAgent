package app.amber.feature.ui.components.media

import app.amber.ai.ui.UIMessagePart
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatVideoTest {
    @Test
    fun readsSharedMetadataAndFormatsDuration() {
        val video = UIMessagePart.Video("file:///clip.mov", metadata = buildJsonObject {
            put("app.amber.media.title", "海边")
            put("app.amber.media.posterURL", "https://cdn.example/cover.jpg")
            put("app.amber.media.sourceURL", "https://site.example/article")
            put("app.amber.media.width", "1080")
            put("app.amber.media.height", 1920)
            put("app.amber.media.duration", "3661.8")
        }).toChatVideo()
        assertEquals("海边", video.title)
        assertEquals("https://cdn.example/cover.jpg", video.posterUrl)
        assertEquals("https://site.example/article", video.sourceUrl)
        assertEquals(.5625f, video.aspectRatio)
        assertEquals("1:01:01", video.durationLabel)
    }

    @Test
    fun clampsValidDimensionsAndDefaultsInvalidOrMissingMetadata() {
        fun video(width: String, height: String) = UIMessagePart.Video("x", metadata = buildJsonObject {
            put("app.amber.media.width", width)
            put("app.amber.media.height", height)
            put("app.amber.media.duration", "NaN")
            put("app.amber.media.posterURL", JsonArray(emptyList()))
            put("app.amber.media.sourceURL", "javascript:bad")
        }).toChatVideo()
        assertEquals(2f, video("5", "1").aspectRatio)
        assertEquals(.5f, video("1", "5").aspectRatio)
        val invalid = video("Infinity", "-2")
        assertEquals(DefaultVideoAspectRatio, invalid.aspectRatio)
        assertNull(invalid.durationLabel)
        assertNull(invalid.sourceUrl)
        assertNull(invalid.posterUrl)
        assertEquals(ChatVideo("old"), UIMessagePart.Video("old").toChatVideo())
        val localPoster = "content://media/external/images/42"
        assertEquals(localPoster, UIMessagePart.Video("old", metadata = buildJsonObject {
            put("app.amber.media.posterURL", localPoster)
        }).toChatVideo().posterUrl)
    }
}
