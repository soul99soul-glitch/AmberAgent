package app.amber.feature.voice

import android.content.Context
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
    private val onError: (String, Boolean) -> Unit,
) : CascadedSpeechRecognizer {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var paused = false
    private var lastPartialText = ""

    private var endpointFloorMs = 0L

    override fun setEndpointSilenceFloor(ms: Long) {
        endpointFloorMs = ms.coerceAtLeast(0)
    }

    private val restartRecognition = Runnable { startRecognitionInternal() }

    override fun startListening(initiallyPaused: Boolean) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                onError("当前设备不支持系统语音识别服务。", true)
                return@post
            }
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
            runCatching { recognizer?.cancel() }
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
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            onAudioLevelChanged(0f)
        }
    }

    private fun startRecognitionInternal() {
        if (!listening || paused) return
        if (recognizer == null) {
            recognizer = createRecognizer().apply {
                setRecognitionListener(listener)
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, maxOf(endpointFloorMs, VoiceSemanticEndpointingPolicy.REGULAR_SILENCE_MS))
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, maxOf(endpointFloorMs, VoiceSemanticEndpointingPolicy.REGULAR_SILENCE_MS))
        }
        runCatching { recognizer?.startListening(intent) }
            .onFailure { err ->
                onError("启动语音识别失败：${err.message ?: "未知错误"}", false)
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

    private fun scheduleRestart(delayMs: Long = 260L) {
        mainHandler.removeCallbacks(restartRecognition)
        mainHandler.postDelayed(restartRecognition, delayMs)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) {
            if (!listening || paused) return
            // Map typical Android SpeechRecognizer RMS (-2..10 dB) into 0..1.
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            onAudioLevelChanged(normalized)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            onAudioLevelChanged(0f)
        }

        override fun onError(error: Int) {
            onAudioLevelChanged(0f)
            if (!listening || paused) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (lastPartialText.isNotBlank()) {
                        val text = lastPartialText
                        lastPartialText = ""
                        onFinalResult(CascadedTranscript.system(null, text))
                    }
                    scheduleRestart(220L)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleRestart(400L)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    onError("需要麦克风权限才能继续语音通话。", true)
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                    lastPartialText = ""
                    onError("语音识别网络连接中断，正在自动重连…", false)
                    scheduleRestart(1_200L)
                }
                else -> scheduleRestart(500L)
            }
        }

        override fun onResults(results: Bundle?) {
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
            if (!listening || paused) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                lastPartialText = text
                onPartialResult(text)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
