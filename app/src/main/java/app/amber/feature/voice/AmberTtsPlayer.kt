package app.amber.feature.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal class SystemSpeechResult(val id: String, private val started: () -> Unit = {}) : UtteranceProgressListener() {
    val done = CompletableDeferred<Boolean>()

    fun submitted(status: Int?) {
        if (status != TextToSpeech.SUCCESS) done.complete(false)
    }

    override fun onStart(utteranceId: String?) {
        if (utteranceId == id) started()
    }
    override fun onDone(utteranceId: String?) {
        if (utteranceId == id) done.complete(true)
    }

    @Deprecated("Deprecated in Java")
    override fun onError(utteranceId: String?) {
        if (utteranceId == id) done.complete(false)
    }

    override fun onError(utteranceId: String?, errorCode: Int) {
        if (utteranceId == id) done.complete(false)
    }

    override fun onStop(utteranceId: String?, interrupted: Boolean) {
        if (utteranceId == id) done.complete(false)
    }
}

data class VoiceSentence(val index: Int, val text: String)

data class TtsPlaybackState(
    val isSpeaking: Boolean = false,
    val activeMessageId: String? = null,
    val fallbackNotice: String? = null,
    val lastError: String? = null,
    val outputLevel: Float = 0f,
)

/**
 * Unified streaming TTS player for Android:
 * - Supports full-text read-aloud (`speak`) and incremental streaming (`beginStreaming` / `appendStreamingDelta` / `finishStreaming`)
 * - Prefetches up to 2 cloud-synthesized sentences concurrently (`PREFETCH_CONCURRENCY = 2`)
 * - Seamlessly falls back to Android system `TextToSpeech` whenever cloud TTS fails or lacks a key
 */
class AmberTtsPlayer(
    context: Context,
    private val cloudTtsClient: CloudTtsSynthesizer,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(TtsPlaybackState())
    val state: StateFlow<TtsPlaybackState> = _state.asStateFlow()

    /** High-frequency audio output meter isolated from [state] to avoid full-tree recompositions. */
    private val _outputLevel = MutableStateFlow(0f)
    val outputLevelFlow: StateFlow<Float> = _outputLevel.asStateFlow()

    private val sessionSeq = AtomicLong(0L)
    private val utteranceSeq = AtomicInteger(0)
    private val prefetchSemaphore = Semaphore(PREFETCH_CONCURRENCY)

    private var activeJob: Job? = null
    private var sentenceChannel: Channel<String>? = null
    private var streamingChunker = StreamingSentenceChunker()
    private var currentMediaPlayer: MediaPlayer? = null
    private var systemTts: TextToSpeech? = null
    private var systemTtsReady = false

    fun speak(
        text: String,
        profile: TtsEngineProfile,
        apiKey: String?,
        baseUrl: String,
        messageId: String? = null,
        useCommunicationAudio: Boolean = false,
        onPlaybackStarted: ((Long) -> Unit)? = null,
        onSentenceStarted: ((VoiceSentence) -> Unit)? = null,
        onFinished: ((Boolean) -> Unit)? = null,
    ) {
        val normalized = SpeechTextNormalizer.normalizeForSpeech(text)
        if (normalized.isBlank()) {
            stop()
            onFinished?.invoke(false)
            return
        }
        beginStreamingSession(
            profile = profile,
            apiKey = apiKey,
            baseUrl = baseUrl,
            messageId = messageId,
            useCommunicationAudio = useCommunicationAudio,
            onPlaybackStarted = onPlaybackStarted,
            onSentenceStarted = onSentenceStarted,
            onDrained = onFinished,
        )
        if (onSentenceStarted == null) {
            appendStreamingDelta(normalized)
        } else {
            // A streaming chunk can contain several short sentences. Give each call lyric its own start.
            for (line in voiceSentences(normalized)) sentenceChannel?.trySend(line)
        }
        finishStreamingSession()
    }

    fun beginStreamingSession(
        profile: TtsEngineProfile,
        apiKey: String?,
        baseUrl: String,
        messageId: String? = null,
        useCommunicationAudio: Boolean = false,
        onPlaybackStarted: ((Long) -> Unit)? = null,
        onSentenceStarted: ((VoiceSentence) -> Unit)? = null,
        onDrained: ((Boolean) -> Unit)? = null,
    ) {
        stopInternal(clearNotices = true)
        val mySession = sessionSeq.incrementAndGet()
        streamingChunker = StreamingSentenceChunker()
        val channel = Channel<String>(capacity = Channel.UNLIMITED)
        sentenceChannel = channel

        _state.value = TtsPlaybackState(
            isSpeaking = true,
            activeMessageId = messageId,
            fallbackNotice = null,
            lastError = null,
            outputLevel = 0f,
        )

        var lastStarted = -1
        fun notifyStart(index: Int, text: String) {
            if (onPlaybackStarted == null && onSentenceStarted == null) return
            val at = android.os.SystemClock.elapsedRealtime()
            mainHandler.post {
                // Cloud playback can fail after start and replay the same sentence via system TTS.
                if (sessionSeq.get() != mySession || index <= lastStarted) return@post
                val first = lastStarted < 0
                lastStarted = index
                if (first) onPlaybackStarted?.invoke(at)
                onSentenceStarted?.invoke(VoiceSentence(index, text))
            }
        }
        var playedAll = false
        activeJob = scope.launch {
            val useCloud = profile.provider != TtsProviderKind.SYSTEM && !apiKey.isNullOrBlank()
            if (profile.provider != TtsProviderKind.SYSTEM && apiKey.isNullOrBlank()) {
                _state.value = _state.value.copy(
                    fallbackNotice = "${profile.name.ifBlank { profile.provider.displayName }} 未配置 Key，已自动使用系统语音。",
                )
            }
            val audioQueue = Channel<Pair<String, Deferred<Result<CloudTtsAudioChunk>>>>(capacity = PREFETCH_CONCURRENCY)

            val producer = launch {
                try {
                    for (sentence in channel) {
                        if (sessionSeq.get() != mySession) break
                        if (useCloud) {
                            val deferred = async(Dispatchers.IO) {
                                prefetchSemaphore.withPermit {
                                    runCatching {
                                        cloudTtsClient.synthesize(
                                            text = sentence,
                                            profile = profile,
                                            apiKey = apiKey,
                                            resolvedBaseUrl = baseUrl,
                                        )
                                    }
                                }
                            }
                            audioQueue.send(sentence to deferred)
                        } else {
                            audioQueue.send(sentence to CompletableDeferred(Result.failure(UseSystemTtsSignal)))
                        }
                    }
                } finally {
                    audioQueue.close()
                }
            }

            var nextIndex = 0
            var failed = false
            try {
                for ((sentence, deferred) in audioQueue) {
                    if (sessionSeq.get() != mySession || !isActive) break
                    val result = deferred.await()
                    if (sessionSeq.get() != mySession || !isActive) break
                    val index = nextIndex++
                    val started = { notifyStart(index, sentence) }
                    val chunk = result.getOrNull()
                    if (chunk != null) {
                        val played = playAudioChunk(chunk, useCommunicationAudio, mySession, started)
                        if (!played && sessionSeq.get() == mySession) {
                            _state.value = _state.value.copy(
                                fallbackNotice = "云端音频播放异常，已无感降级到系统语音。",
                            )
                            if (!speakWithSystemTts(sentence, profile.clampedSpeed.toFloat(), mySession, useCommunicationAudio, started)) failed = true
                        }
                    } else {
                        val failure = result.exceptionOrNull()
                        if (failure != null && failure !is UseSystemTtsSignal && failure !is CancellationException) {
                            _state.value = _state.value.copy(
                                fallbackNotice = "${failure.message ?: "云端语音异常"}，已自动切换系统语音。",
                            )
                        }
                        if (!speakWithSystemTts(sentence, profile.clampedSpeed.toFloat(), mySession, useCommunicationAudio, started)) failed = true
                    }
                }
                playedAll = nextIndex > 0 && !failed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (sessionSeq.get() == mySession) {
                    _state.value = _state.value.copy(lastError = e.message ?: "语音播放失败")
                }
            } finally {
                producer.cancel()
                if (sessionSeq.get() == mySession) {
                    _state.value = _state.value.copy(
                        isSpeaking = false,
                        activeMessageId = null,
                        outputLevel = 0f,
                    )
                }
            }
        }.also { job ->
            if (onDrained != null) job.invokeOnCompletion { cause ->
                mainHandler.post { onDrained(cause == null && playedAll && sessionSeq.get() == mySession) }
            }
        }
    }

    fun appendStreamingDelta(delta: String): Boolean {
        val channel = sentenceChannel ?: return false
        val ready = streamingChunker.append(delta)
        for (sentence in ready) {
            channel.trySend(sentence)
        }
        return ready.isNotEmpty()
    }

    fun finishStreamingSession(): Boolean {
        val channel = sentenceChannel ?: return false
        val remaining = streamingChunker.finish()
        for (sentence in remaining) {
            channel.trySend(sentence)
        }
        channel.close()
        return remaining.isNotEmpty()
    }

    fun stop() {
        stopInternal(clearNotices = false)
    }

    fun fadeOutAndStop(durationMs: Long = 50L) {
        val fadingSession = sessionSeq.get()
        val player = currentMediaPlayer
        if (player != null && durationMs > 0L) {
            scope.launch {
                val steps = 4
                val stepMs = (durationMs / steps).coerceAtLeast(8L)
                for (i in steps downTo 1) {
                    val vol = i.toFloat() / steps.toFloat()
                    runCatching { player.setVolume(vol, vol) }
                    delay(stepMs)
                }
                mainHandler.post {
                    if (sessionSeq.get() == fadingSession) stopInternal(clearNotices = false)
                }
            }
        } else {
            stopInternal(clearNotices = false)
        }
    }

    private fun stopInternal(clearNotices: Boolean) {
        sessionSeq.incrementAndGet()
        sentenceChannel?.close()
        sentenceChannel = null
        activeJob?.cancel()
        activeJob = null

        val mp = currentMediaPlayer
        currentMediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
        val engine = systemTts
        val lastUtterance = utteranceSeq.get()
        if (Looper.myLooper() == Looper.getMainLooper()) runCatching { engine?.stop() }
        else mainHandler.post {
            if (utteranceSeq.get() == lastUtterance) runCatching { engine?.stop() }
        }
        _outputLevel.value = 0f
        _state.value = if (clearNotices) {
            TtsPlaybackState()
        } else {
            _state.value.copy(isSpeaking = false, activeMessageId = null, outputLevel = 0f)
        }
    }

    fun shutdown() {
        stopInternal(clearNotices = true)
        mainHandler.post {
            runCatching { systemTts?.shutdown() }
            systemTts = null
            systemTtsReady = false
        }
    }

    private suspend fun playAudioChunk(
        chunk: CloudTtsAudioChunk,
        useCommunicationAudio: Boolean,
        mySession: Long,
        started: () -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val tempFile = File.createTempFile("amber_tts_", ".${chunk.formatHint}", appContext.cacheDir)
        try {
            tempFile.writeBytes(chunk.bytes)
            val completion = CompletableDeferred<Boolean>()
            val player = MediaPlayer()
            currentMediaPlayer = player

            val usage = if (useCommunicationAudio) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(tempFile.absolutePath)
            player.setOnCompletionListener { completion.complete(true) }
            player.setOnErrorListener { _, _, _ ->
                completion.complete(false)
                true
            }
            player.prepare()
            if (sessionSeq.get() != mySession) {
                runCatching { player.release() }
                return@withContext false
            }
            player.start()
            started()

            val meterJob = if (useCommunicationAudio) measurePlayback(player.audioSessionId, mySession) else null
            try {
                withTimeoutOrNull(player.duration.coerceAtLeast(0).toLong() + 15_000L) { completion.await() } ?: false
            } finally {
                meterJob?.cancel()
                if (currentMediaPlayer === player) {
                    currentMediaPlayer = null
                }
                runCatching {
                    if (player.isPlaying) player.stop()
                    player.release()
                }
                if (sessionSeq.get() == mySession) _outputLevel.value = 0f
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    // Measure only the call's own playback session. Session 0 would capture the global mix.
    private fun measurePlayback(audioSession: Int, generation: Long) = scope.launch {
        if (audioSession <= 0) return@launch
        val meter = runCatching { Visualizer(audioSession) }.getOrNull() ?: return@launch
        try {
            if (meter.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS) != Visualizer.SUCCESS ||
                meter.setEnabled(true) != Visualizer.SUCCESS) return@launch
            val sample = Visualizer.MeasurementPeakRms()
            while (isActive && generation == sessionSeq.get()) {
                if (meter.getMeasurementPeakRms(sample) != Visualizer.SUCCESS) break
                _outputLevel.value = ((sample.mRms + 6000f) / 6000f).coerceIn(0f, 1f)
                delay(75L)
            }
        } catch (_: RuntimeException) {
            // Some devices do not support this effect on communication tracks.
        } finally {
            meter.release()
        }
    }

    private suspend fun speakWithSystemTts(
        text: String,
        rate: Float,
        mySession: Long,
        useCommunicationAudio: Boolean,
        started: () -> Unit,
    ): Boolean {
        val engine = ensureSystemTts()
        if (engine == null) _state.value = _state.value.copy(lastError = "系统语音引擎不可用")
        if (sessionSeq.get() != mySession) return false

        val utterance = SystemSpeechResult("amber-tts-${utteranceSeq.incrementAndGet()}", started)
        val done = utterance.done
        val audioSession = if (useCommunicationAudio) {
            appContext.getSystemService(AudioManager::class.java)?.generateAudioSessionId() ?: -1
        } else -1
        withContext(Dispatchers.Main) {
            if (engine == null || sessionSeq.get() != mySession) {
                utterance.submitted(null)
                return@withContext
            }
            engine.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(if (useCommunicationAudio) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            engine.setOnUtteranceProgressListener(utterance)
            engine.setSpeechRate(rate.coerceIn(0.5f, 2.0f))
            val locale = Locale.getDefault()
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = locale
            }
            val params = Bundle().apply {
                if (audioSession > 0) putInt(TextToSpeech.Engine.KEY_PARAM_SESSION_ID, audioSession)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            utterance.submitted(engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utterance.id))
        }

        val meterJob = if (audioSession > 0) measurePlayback(audioSession, mySession) else null
        return try {
            withTimeoutOrNull(12_000L + (text.length * 500L / rate.coerceAtLeast(0.5f)).toLong()) {
                done.await()
            } ?: withContext(Dispatchers.Main) {
                if (sessionSeq.get() == mySession) engine?.stop()
                false
            }
        } finally {
            meterJob?.cancel()
            if (sessionSeq.get() == mySession) _outputLevel.value = 0f
        }
    }

    private suspend fun ensureSystemTts(): TextToSpeech? = withContext(Dispatchers.Main) {
        if (systemTts != null && systemTtsReady) return@withContext systemTts
        val ready = CompletableDeferred<Int>()
        val engine = TextToSpeech(appContext) { status ->
            ready.complete(status)
        }
        val status = runCatching {
            withTimeout(SYSTEM_TTS_INIT_TIMEOUT_MS) { ready.await() }
        }.getOrDefault(TextToSpeech.ERROR)
        if (status == TextToSpeech.SUCCESS) {
            systemTts = engine
            systemTtsReady = true
            engine
        } else {
            runCatching { engine.shutdown() }
            null
        }
    }

    private object UseSystemTtsSignal : RuntimeException()

    companion object {
        const val PREFETCH_CONCURRENCY = 2
        private const val SYSTEM_TTS_INIT_TIMEOUT_MS = 8_000L
    }
}
