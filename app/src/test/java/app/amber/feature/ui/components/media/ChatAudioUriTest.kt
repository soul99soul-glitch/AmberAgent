package app.amber.feature.ui.components.media

import android.app.Application
import android.content.Intent
import android.net.Uri
import app.amber.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatAudioUriTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun remoteAudioKeepsItsUrlAndDoesNotGrantFileAccess() {
        for (scheme in listOf("http", "https")) {
            val url = "$scheme://cdn.example/a.mp3?signature=a%2Bb"
            val intent = audioViewIntent(context, UIMessagePart.Audio(url))
            assertEquals(url, mediaPlaybackUri(context, url).toString())
            assertEquals(url, intent.dataString)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Test
    fun localAudioSharesAContentUriAndAlreadyGrantedUrisArePreserved() {
        val file = File(context.cacheDir, "my voice.m4a")
        val intent = audioViewIntent(context, UIMessagePart.Audio(Uri.fromFile(file).toString(), mime = "audio/mp4"))
        assertEquals("content", intent.data?.scheme)
        assertEquals("${context.packageName}.fileprovider", intent.data?.authority)
        assertEquals("audio/mp4", intent.type)
        assertNotEquals(0, intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(intent.data, mediaPlaybackUri(context, file.absolutePath))
        val content = "content://media/external/audio/4"
        assertEquals(content, mediaPlaybackUri(context, content).toString())
    }

    @Test
    fun invalidAndUnsupportedUrisFailBeforeDispatch() {
        for (url in listOf("", "relative.wav", "https:///missing.mp3", "javascript:alert(1)")) {
            assertThrows(IllegalArgumentException::class.java) { audioViewIntent(context, UIMessagePart.Audio(url)) }
        }
    }
}
