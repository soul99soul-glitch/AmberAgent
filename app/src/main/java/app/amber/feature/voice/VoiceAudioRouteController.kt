package app.amber.feature.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Manages Android [AudioManager] communication mode, audio focus, and speaker/earpiece/Bluetooth routing
 * during voice calls, restoring prior system audio state cleanly on release.
 */
class VoiceAudioRouteController(
    context: Context,
    private val onRouteChanged: (VoiceAudioRoute) -> Unit = {},
) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var hasAudioFocus = false
        private set
    private var active = false
    private var savedMode: Int = AudioManager.MODE_NORMAL
    private var savedSpeakerphoneOn: Boolean = false
    private var preferSpeaker: Boolean = true
    private var focusRequest: AudioFocusRequest? = null
    private var deviceCallback: AudioDeviceCallback? = null

    fun acquire(defaultSpeaker: Boolean = true, onFocusChanged: (Int) -> Unit = {}): Boolean {
        if (active) return hasAudioFocus
        if (!requestCommunicationAudioFocus(onFocusChanged)) return false
        hasAudioFocus = true
        active = true
        preferSpeaker = defaultSpeaker
        savedMode = audioManager.mode
        @Suppress("DEPRECATION")
        savedSpeakerphoneOn = audioManager.isSpeakerphoneOn

        runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
        applyPreferredRoute()
        registerDeviceCallback()
        onRouteChanged(currentAudioRoute())
        return true
    }

    fun toggleSpeakerRoute(): VoiceAudioRoute {
        val current = currentAudioRoute()
        if (current.isHeadworn) return current
        preferSpeaker = !preferSpeaker
        applyPreferredRoute()
        val updated = currentAudioRoute()
        onRouteChanged(updated)
        return updated
    }

    fun currentAudioRoute(): VoiceAudioRoute {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val activeDevice = audioManager.communicationDevice
            if (activeDevice != null) {
                when (activeDevice.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID -> return VoiceAudioRoute.BLUETOOTH
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> return VoiceAudioRoute.HEADPHONES
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> return VoiceAudioRoute.SPEAKER
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> return VoiceAudioRoute.RECEIVER
                }
            }
        }
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (outputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        ) {
            return VoiceAudioRoute.BLUETOOTH
        }
        if (outputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        ) {
            return VoiceAudioRoute.HEADPHONES
        }
        @Suppress("DEPRECATION")
        return if (audioManager.isSpeakerphoneOn || preferSpeaker) {
            VoiceAudioRoute.SPEAKER
        } else {
            VoiceAudioRoute.RECEIVER
        }
    }

    fun release() {
        if (!active) return
        active = false
        hasAudioFocus = false
        unregisterDeviceCallback()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = savedSpeakerphoneOn
            }
        }
        runCatching { audioManager.mode = savedMode }
        abandonCommunicationAudioFocus()
    }

    private fun applyPreferredRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.availableCommunicationDevices
            val headworn = devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val target = headworn ?: devices.firstOrNull {
                if (preferSpeaker) {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
            }
            if (target != null) {
                runCatching { audioManager.setCommunicationDevice(target) }
            }
            return
        }

        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasBluetooth = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val hasWired = outputs.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        @Suppress("DEPRECATION")
        runCatching {
            when {
                hasBluetooth -> {
                    audioManager.isSpeakerphoneOn = false
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                }
                hasWired -> {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = false
                }
                else -> {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = preferSpeaker
                }
            }
        }
    }

    private fun requestCommunicationAudioFocus(onFocusChanged: (Int) -> Unit): Boolean {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ change ->
                if (active && focusRequest === request) {
                    hasAudioFocus = change == AudioManager.AUDIOFOCUS_GAIN
                    onFocusChanged(change)
                }
            }, mainHandler)
            .build()
        val granted = runCatching { audioManager.requestAudioFocus(request) }.getOrNull() ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) focusRequest = request
        return granted
    }

    private fun abandonCommunicationAudioFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(request) }
    }

    private fun registerDeviceCallback() {
        if (deviceCallback != null) return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (!active) return
                applyPreferredRoute()
                onRouteChanged(currentAudioRoute())
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (!active) return
                applyPreferredRoute()
                onRouteChanged(currentAudioRoute())
            }
        }
        deviceCallback = callback
        runCatching { audioManager.registerAudioDeviceCallback(callback, mainHandler) }
    }

    private fun unregisterDeviceCallback() {
        val callback = deviceCallback ?: return
        deviceCallback = null
        runCatching { audioManager.unregisterAudioDeviceCallback(callback) }
    }
}
