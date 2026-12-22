package app.amber.feature.voice

import android.app.Application
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration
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
    fun mediaOutputDoesNotProveCallInput() {
        assertEquals(null, routeForDevice(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals(null, routeForDevice(android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertEquals(VoiceAudioRoute.BLUETOOTH, routeForDevice(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(VoiceAudioRoute.BLUETOOTH, routeForDevice(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET))
    }

    @Test
    fun missingDefaultNeverPublishesListening() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        Settings.Secure.putString(app.contentResolver, "voice_recognition_service", null)
        val errors = mutableListOf<Boolean>()
        val service = AndroidSpeechRecognizerService(app, {}, {}, {}, { error("not ready") }) { _, fatal -> errors += fatal }
        service.startListening()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true), errors)
    }

    @Test
    fun waitsForReadyAndStopsAfterThreeClientErrors() {
        val main = shadowOf(Looper.getMainLooper())
        val serviceInfo = ServiceInfo().apply { packageName = "example.speech"; name = "example.speech.Engine" }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply { this.serviceInfo = serviceInfo })
        Settings.Secure.putString(app.contentResolver, "voice_recognition_service", "example.speech/.Engine")
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        val ready = mutableListOf<Boolean>()
        val errors = mutableListOf<Boolean>()
        val service = AndroidSpeechRecognizerService(app, {}, {}, {}, { ready += it }) { _, fatal -> errors += fatal }
        service.startListening()
        main.idle()
        assertTrue(ready.isEmpty())
        val first = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        first.triggerOnReadyForSpeech(Bundle())
        main.idle()
        assertEquals(listOf(true), ready)
        first.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        main.idleFor(Duration.ofMillis(300))
        assertTrue(errors.isEmpty())
        repeat(3) {
            shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).triggerOnError(SpeechRecognizer.ERROR_CLIENT)
            main.idleFor(Duration.ofMillis(850))
        }
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(listOf(false, false, true), errors)
        assertFalse(ready.last())
    }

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
