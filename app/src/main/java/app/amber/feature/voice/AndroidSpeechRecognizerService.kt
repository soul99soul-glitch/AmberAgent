package app.amber.feature.voice

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.speech.RecognitionService
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Continuous Android SpeechRecognizer wrapper for cascaded full-duplex voice calls:
 * prefers on-device recognition on Android 13+ when available, reports partial transcripts
 * and normalized RMS input levels (`0..1`), and restarts cleanly between utterances.
 */
class AndroidSpeechRecognizerService(
    context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (CascadedTranscript) -> Unit,
    private val onAudioLevelChanged: (Float) -> Unit,
    private val onReadyChanged: (Boolean) -> Unit = {},
    private val onError: (String, Boolean) -> Unit,
) : CascadedSpeechRecognizer {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var paused = false
    private var lastPartialText = ""

    private var failures = 0
    private val readyTimeout = Runnable { failed("系统语音识别未响应") }

    companion object {
        @Suppress("DEPRECATION")
        internal fun isAvailable(context: Context): Boolean = runCatching {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) return@runCatching false
            if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                return@runCatching true
            }
            val name = Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
                ?.let(ComponentName::unflattenFromString) ?: return@runCatching false
            context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .any { it.serviceInfo.packageName == name.packageName && it.serviceInfo.name == name.className }
        }.getOrDefault(false)
    }

    private var endpointFloorMs = 0L

    override fun setEndpointSilenceFloor(ms: Long) {
        endpointFloorMs = ms.coerceAtLeast(0)
    }

    private val restartRecognition = Runnable { startRecognitionInternal() }

    override fun startListening(initiallyPaused: Boolean) {
        mainHandler.post {
            if (!isAvailable(appContext)) {
                onError("当前设备不支持系统语音识别服务。", true)
                return@post
            }
            failures = 0
            listening = true
            paused = initiallyPaused
            startRecognitionInternal()
        }
    }

    override fun pauseListening() {
        mainHandler.post {
            mainHandler.removeCallbacks(restartRecognition)
            paused = true
            lastPartialText = ""
            releaseRecognizer()
            onAudioLevelChanged(0f)
        }
    }

    override fun resumeListening() {
        mainHandler.post {
            if (!listening || !paused) return@post
            paused = false
            startRecognitionInternal()
        }
    }

    override fun stopAndRelease() {
        mainHandler.post {
            mainHandler.removeCallbacks(restartRecognition)
            listening = false
            paused = false
            lastPartialText = ""
            releaseRecognizer()
            onAudioLevelChanged(0f)
        }
    }

    private fun startRecognitionInternal() {
        if (!listening || paused) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, maxOf(endpointFloorMs, VoiceSemanticEndpointingPolicy.REGULAR_SILENCE_MS))
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, maxOf(endpointFloorMs, VoiceSemanticEndpointingPolicy.REGULAR_SILENCE_MS))
        }
        try {
            val instance = createRecognizer()
            recognizer = instance
            instance.setRecognitionListener(Listener(instance))
            mainHandler.postDelayed(readyTimeout, 8_000)
            instance.startListening(intent)
        } catch (_: Exception) {
            failed("启动系统语音识别失败")
        }
    }

    private fun releaseRecognizer() {
        mainHandler.removeCallbacks(readyTimeout)
        val old = recognizer ?: return
        recognizer = null
        runCatching { old.cancel() }
        runCatching { old.destroy() }
    }

    private fun failed(reason: String, fatal: Boolean = false) {
        releaseRecognizer()
        lastPartialText = ""
        onReadyChanged(false)
        if (fatal || ++failures >= 3) {
            paused = true
            onError("$reason，请检查系统语音服务后重试。", true)
        } else {
            onError("$reason，正在重试…", false)
            scheduleRestart(800L)
        }
    }

    private fun createRecognizer(): SpeechRecognizer {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
        ) {
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
        }
        return SpeechRecognizer.createSpeechRecognizer(appContext)
    }

    private fun scheduleRestart(delayMs: Long) {
        releaseRecognizer()
        mainHandler.removeCallbacks(restartRecognition)
        mainHandler.postDelayed(restartRecognition, delayMs)
    }

    private inner class Listener(val owner: SpeechRecognizer) : RecognitionListener {
        private var ready = false
        private val current get() = owner === recognizer && listening && !paused
        override fun onReadyForSpeech(params: Bundle?) {
            if (!current) return
            mainHandler.removeCallbacks(readyTimeout)
            if (!ready) onReadyChanged(true)
            ready = true
        }
        override fun onBeginningOfSpeech() = onReadyForSpeech(null)

        override fun onRmsChanged(rmsdB: Float) {
            if (!current) return
            // Map typical Android SpeechRecognizer RMS (-2..10 dB) into 0..1.
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            onAudioLevelChanged(normalized)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            if (!current) return
            mainHandler.removeCallbacks(readyTimeout)
            mainHandler.postDelayed(readyTimeout, 8_000)
            onAudioLevelChanged(0f)
        }

        override fun onError(error: Int) {
            if (!current) return
            onAudioLevelChanged(0f)
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (!ready) return failed("系统语音识别未就绪")
                    failures = 0
                    if (lastPartialText.isNotBlank()) {
                        val text = lastPartialText
                        lastPartialText = ""
                        onFinalResult(CascadedTranscript.system(null, text))
                    }
                    scheduleRestart(220L)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> failed("需要麦克风权限", fatal = true)
                else -> failed("系统语音识别中断（$error）")
            }
        }

        override fun onResults(results: Bundle?) {
            if (!current) return
            failures = 0
            onAudioLevelChanged(0f)
            val transcript = CascadedTranscript.system(
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull(),
                lastPartialText,
            )
            lastPartialText = ""
            if (transcript.text.isNotEmpty() && listening && !paused) {
                onFinalResult(transcript)
            }
            if (listening && !paused) {
                scheduleRestart(240L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!current) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                onReadyForSpeech(null)
                lastPartialText = text
                onPartialResult(text)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
