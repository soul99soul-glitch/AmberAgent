package app.amber.feature.voice

import android.app.Application
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VoiceAudioRouteControllerTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun denialDoesNotRouteOrStartLiveAudio() {
        val manager = app.getSystemService(AudioManager::class.java)!!
        val before = manager.mode
        val audio = shadowOf(manager)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val controller = VoiceAudioRouteController(app) { error("unexpected routing") }
        assertFalse(controller.acquire())
        assertFalse(controller.hasAudioFocus)
        assertEquals(before, manager.mode)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val failure = runCatching { AndroidGeminiLiveAudioEngine(app).start() }.exceptionOrNull()
        assertTrue(failure is CodexRealtimeException.Disconnected && !failure.recoverable)
    }

    @Test
    fun temporaryLossCanRecoverAndOldCallbacksCannotAffectANewCall() {
        val audio = shadowOf(app.getSystemService(AudioManager::class.java)!!)
        val controller = VoiceAudioRouteController(app)
        val changes = mutableListOf<Int>()
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        assertTrue(controller.acquire { changes += it })
        val listener = audio.lastAudioFocusRequest.listener
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(controller.hasAudioFocus)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(controller.hasAudioFocus)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(controller.hasAudioFocus)
        controller.release()
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(controller.hasAudioFocus)
        assertTrue(controller.acquire())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(controller.hasAudioFocus)
        assertEquals(listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_GAIN, AudioManager.AUDIOFOCUS_LOSS), changes)
        controller.release()
    }
}
