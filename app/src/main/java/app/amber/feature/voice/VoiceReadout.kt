package app.amber.feature.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.amber.ai.ui.UIMessagePart
import app.amber.core.infra.AppScope
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.ui.components.media.ChatMediaPlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal enum class Readout { SILENT, NOTICE, VOICE, TEXT }

internal fun privateMediaOutput(type: Int): Boolean = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET -> true
    else -> false
}

internal fun AndroidVoiceSettings.readout(headphones: Boolean, screenOn: Boolean, voice: Boolean): Readout = when {
    !autoReadout || (!voice && screenOn && !headphones) -> Readout.SILENT
    speakerPrivacy && !headphones -> Readout.NOTICE
    voice -> Readout.VOICE
    else -> Readout.TEXT
}

internal fun automaticSpeech(text: String): String {
    val clean = SpeechTextNormalizer.normalizeForSpeech(text)
    if (clean.length <= 6_000) return clean
    val ending = "详细内容已发到聊天里。"
    val prefix = clean.take(6_000 - ending.length - 1)
    val end = prefix.indexOfLast { it in "。！？.!?；;\n" }
    return (if (end >= prefix.length - 200) prefix.take(end + 1) else prefix.dropLastWhile { it.isHighSurrogate() } + "。") + ending
}

class VoiceReadout(
    private val context: Context,
    private val scope: AppScope,
    private val voice: VoiceSettingsStore,
    private val settings: SettingsAggregator,
    private val tts: AmberTtsPlayer,
) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var clip: VoiceClipPlayback? = null
    private var speakingId: String? = null
    private val stopSpeech: () -> Unit = { stop() }

    init {
        scope.launch(Dispatchers.Main.immediate) {
            voice.settings.map { it.autoReadout to it.speakerPrivacy }.distinctUntilChanged().drop(1).collect { stop() }
        }
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = stop()
        }, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun headphones(): Boolean {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        if (Build.VERSION.SDK_INT >= 33) {
            val routes = audio.getAudioDevicesForAttributes(attributes)
            return routes.isNotEmpty() && routes.all { privateMediaOutput(it.type) }
        }
        if (audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { privateMediaOutput(it.type) }) return false
        // Before API 33 a connected headset need not be the selected media output.
        // Query an active silent track before allowing private content onto that route.
        return runCatching {
            val silence = ByteArray(4096)
            val track = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(silence.size).build()
            try {
                if (track.write(silence, 0, silence.size) != silence.size) return@runCatching false
                track.play()
                track.routedDevice?.let { privateMediaOutput(it.type) } == true
            } finally {
                track.release()
            }
        }.getOrDefault(false)
    }

    private fun stop() {
        clip?.stop()
        clip = null
        if (speakingId != null && speakingId == tts.state.value.activeMessageId) tts.stop()
        speakingId = null
        ChatMediaPlayback.release(stopSpeech)
    }

    internal fun announce(id: String, parts: List<UIMessagePart>) {
        val audioPart = parts.filterIsInstance<UIMessagePart.Audio>().lastOrNull { it.voiceClip() != null }
        val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        if (audioPart == null && text.isBlank()) return
        scope.launch(Dispatchers.Main.immediate) {
            if (VoiceCallRuntimeRegistry.hasActiveCall) return@launch
            val policy = voice.current.readout(headphones(), power.isInteractive, audioPart != null)
            val preferVoice = policy == Readout.VOICE
            if (!(preferVoice && clip != null) && !ChatMediaPlayback.allowsReadout(stopSpeech, preferVoice)) return@launch
            val state = tts.state.value
            if (state.isSpeaking && !(preferVoice && speakingId != null && speakingId == state.activeMessageId)) return@launch
            when (policy) {
                Readout.SILENT -> return@launch
                Readout.VOICE -> {
                    val part = checkNotNull(audioPart)
                    stop()
                    lateinit var playback: VoiceClipPlayback
                    playback = VoiceClipPlayback(context, part.url) { failed ->
                        if (clip !== playback) return@VoiceClipPlayback
                        clip = null
                        if (failed && voice.current.readout(headphones(), power.isInteractive, true) == Readout.VOICE) {
                            speak(id, automaticSpeech(part.voiceClip()?.text.orEmpty()))
                        }
                    }
                    clip = playback
                    if (!playback.play() && clip === playback) clip = null
                }
                Readout.NOTICE -> speak(id, "有新回复，方便时看一下。")
                Readout.TEXT -> speak(id, automaticSpeech(text))
            }
        }
    }

    private fun speak(id: String, text: String) {
        if (text.isBlank() || !ChatMediaPlayback.claim(stopSpeech)) return
        val providers = settings.settingsFlow.value.providers
        val profile = voice.activeTtsProfile()
        speakingId = id
        tts.speak(text, profile, voice.resolvedTtsApiKey(profile, providers),
            voice.resolvedTtsBaseUrl(profile, providers), messageId = id,
            onFinished = { if (speakingId == id) stop() })
    }
}
