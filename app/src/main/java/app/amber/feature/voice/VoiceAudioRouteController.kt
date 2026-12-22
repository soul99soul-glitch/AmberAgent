package app.amber.feature.voice

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioRecord
import android.media.AudioRouting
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
    private val app = context.applicationContext
    private var communicationListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var scoReceiver: BroadcastReceiver? = null
    private var scoConnected = false
    private var scoRequested = false
    private var recorder: AudioRecord? = null
    private val recordingListener = AudioRouting.OnRoutingChangedListener { device ->
        if (device === recorder && active) publishRoute()
    }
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
        registerDeviceCallback()
        applyPreferredRoute()
        publishRoute()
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

    fun bindRecorder(record: AudioRecord?) {
        recorder?.removeOnRoutingChangedListener(recordingListener)
        recorder = record
        record?.addOnRoutingChangedListener(recordingListener, mainHandler)
        if (active) publishRoute()
    }

    @Suppress("DEPRECATION")
    private fun communicationRoute(): VoiceAudioRoute {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.communicationDevice?.let { device ->
                routeForDevice(device.type)?.let { return it }
            }
        } else {
            if (scoConnected) return VoiceAudioRoute.BLUETOOTH
            if (audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    routeForDevice(it.type) == VoiceAudioRoute.HEADPHONES
                }) return VoiceAudioRoute.HEADPHONES
        }
        return if (audioManager.isSpeakerphoneOn) VoiceAudioRoute.SPEAKER else VoiceAudioRoute.RECEIVER
    }

    fun currentAudioRoute(): VoiceAudioRoute {
        val route = communicationRoute()
        val record = recorder ?: return route
        if (route != VoiceAudioRoute.BLUETOOTH) return route
        return if (record.routedDevice?.let { routeForDevice(it.type) } == VoiceAudioRoute.BLUETOOTH) route
        else VoiceAudioRoute.RECEIVER
    }

    private fun publishRoute() {
        val record = recorder
        if (record != null) {
            val input = if (communicationRoute() == VoiceAudioRoute.BLUETOOTH) {
                val output = if (Build.VERSION.SDK_INT >= 31) audioManager.communicationDevice else null
                val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
                    routeForDevice(it.type) == VoiceAudioRoute.BLUETOOTH
                }
                inputs.firstOrNull { it.type == output?.type && it.address == output.address }
                    ?: inputs.singleOrNull()
            } else null
            if (record.preferredDevice?.id != input?.id) record.setPreferredDevice(input)
        }
        onRouteChanged(currentAudioRoute())
    }

    fun release() {
        if (!active) return
        active = false
        hasAudioFocus = false
        bindRecorder(null)
        unregisterDeviceCallback()
        if (Build.VERSION.SDK_INT >= 31) {
            communicationListener?.let { audioManager.removeOnCommunicationDeviceChangedListener(it) }
            communicationListener = null
        }
        scoReceiver?.let { app.unregisterReceiver(it) }
        scoReceiver = null
        scoConnected = false
        scoRequested = false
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
                if (audioManager.communicationDevice?.id == target.id) return
                val accepted = runCatching { audioManager.setCommunicationDevice(target) }.getOrDefault(false)
                if (!accepted) publishRoute()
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
                    if (!scoRequested) {
                        audioManager.startBluetoothSco()
                        scoRequested = true
                    }
                }
                hasWired -> {
                    scoRequested = false
                    scoConnected = false
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = false
                }
                else -> {
                    scoRequested = false
                    scoConnected = false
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
        if (Build.VERSION.SDK_INT >= 31) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { if (active) publishRoute() }
            audioManager.addOnCommunicationDeviceChangedListener(app.mainExecutor, listener)
            communicationListener = listener
        } else {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (!active || scoReceiver !== this) return
                    val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                    scoConnected = state == AudioManager.SCO_AUDIO_STATE_CONNECTED
                    if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) scoRequested = false
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = scoConnected
                    publishRoute()
                }
            }
            scoReceiver = receiver
            app.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
        }
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (!active) return
                applyPreferredRoute()
                publishRoute()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (!active) return
                applyPreferredRoute()
                publishRoute()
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

internal fun routeForDevice(type: Int): VoiceAudioRoute? = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> VoiceAudioRoute.BLUETOOTH
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET -> VoiceAudioRoute.HEADPHONES
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> VoiceAudioRoute.SPEAKER
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> VoiceAudioRoute.RECEIVER
    else -> null
}
