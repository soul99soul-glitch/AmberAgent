package app.amber.feature.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

private const val TRANSCRIBE_LOG_TAG = "AmberGeminiTranscribe"
private const val BARGE_IN_LEVEL_THRESHOLD = 0.24f
private const val VOICE_ACTIVITY_LEVEL_THRESHOLD = 0.18f

/**
 * 16 kHz 16-bit mono PCM microphone capture seam for [GeminiTranscribeSpeechRecognizer].
 */
internal interface GeminiTranscribeAudioCapture {
    var onCapturedPcmFrame: ((pcmBytes: ByteArray, inputLevel: Float) -> Unit)?
    var onCaptureFailure: (() -> Unit)?
    val hasHardwareAec: Boolean

    fun start()
    fun stop()
}

/**
 * Direct 16 kHz Mono PCM16 microphone capture reusing [AndroidGeminiLiveAudioEngine]'s proven
 * `VOICE_COMMUNICATION` + [AcousticEchoCanceler] + [NoiseSuppressor] pipeline in 80 ms (2,560 B) frames.
 */
internal class AndroidGeminiTranscribeAudioCapture(private val routes: VoiceAudioRouteController? = null) : GeminiTranscribeAudioCapture {
    @Volatile
    override var onCapturedPcmFrame: ((pcmBytes: ByteArray, inputLevel: Float) -> Unit)? = null
    @Volatile
    override var onCaptureFailure: (() -> Unit)? = null

    @Volatile
    override var hasHardwareAec: Boolean = false
        private set

    private val running = AtomicBoolean(false)
    private var captureScope: CoroutineScope? = null
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    @Synchronized
    override fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            startCaptureInternal()
        } catch (e: Throwable) {
            stop()
            throw e
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureInternal() {
        val minRecBuf = AudioRecord.getMinBufferSize(
            GeminiTranscribeProtocol.INPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(GeminiTranscribeProtocol.CHUNK_BYTES * 2)

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            GeminiTranscribeProtocol.INPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minRecBuf * 2,
        )
        audioRecord = record
        check(record.state == AudioRecord.STATE_INITIALIZED) { "Gemini 语音识别麦克风初始化失败" }

        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(record.audioSessionId) }.getOrNull()
            runCatching { aec?.enabled = true }
            hasHardwareAec = runCatching { aec?.enabled == true }.getOrDefault(false)
        } else {
            hasHardwareAec = false
        }

        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(record.audioSessionId) }.getOrNull()
            runCatching { ns?.enabled = true }
        }

        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Gemini 语音识别麦克风启动失败" }

        routes?.bindRecorder(record)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        captureScope = scope
        scope.launch {
            val chunk = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES)
            var filled = 0
            while (isActive && running.get()) {
                val read = runCatching {
                    record.read(chunk, filled, chunk.size - filled)
                }.getOrDefault(-1)
                if (read < 0) {
                    if (isActive && running.get()) onCaptureFailure?.invoke()
                    break
                }
                if (read == 0) {
                    delay(20L)
                    continue
                }
                filled += read
                if (filled >= chunk.size) {
                    val frameCopy = chunk.copyOf(filled)
                    filled = 0
                    val level = computePcm16RmsLevel(frameCopy)
                    if (running.get()) {
                        onCapturedPcmFrame?.invoke(frameCopy, level)
                    }
                }
            }
        }
    }

    @Synchronized
    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        hasHardwareAec = false
        captureScope?.coroutineContext?.get(Job)?.cancel()
        captureScope = null
        routes?.bindRecorder(null)
        runCatching { audioRecord?.stop() }
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { audioRecord?.release() }
        audioRecord = null
    }
}

/**
 * Streaming ASR engine backed by `gemini-transcribe-live-1` over Gemini Live WebSocket.
 *
 * Implements the frozen contract:
 * - Warm cross-turn WebSocket keep-alive (pauses PCM uplink between turns without closing WS)
 * - 1.5 s (48 KB) handshake pre-roll buffer & 300 ms (9.6 KB) TTS barge-in pre-roll buffer
 * - Hybrid VAD zero-double-commit state machine (server-final 550 ms merge window vs client
 *   1050/1750 ms silence -> `audioStreamEnd` + 600 ms fallback)
 * - PTT multi-segment accumulation until release (`commitNow()`)
 * - 9m20s / `goAway` silent connection rollover with `sessionResumption` handle fallback
 * - Exponential backoff reconnect (`1.0s -> 2.5s -> 5.0s`) and automatic fallback to system ASR
 */
internal class GeminiTranscribeSpeechRecognizer(
    private val wsUrl: String,
    private val apiKey: String,
    private val customVocabulary: List<String>,
    private val webSocketConnector: GeminiLiveWebSocketConnector,
    private val audioCapture: GeminiTranscribeAudioCapture,
    private val isPushToTalkMode: () -> Boolean,
    private val isHeadworn: () -> Boolean = { false },
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (CascadedTranscript) -> Unit,
    private val onAudioLevelChanged: (Float) -> Unit,
    private val onFallbackToSystemRequested: (String) -> Unit,
    private val onReadyChanged: (Boolean) -> Unit = {},
    private val onBargeInTriggered: () -> Unit = {},
    private val onPttCommitChanged: (Boolean) -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val reconnectBackoffMs: List<Long> = GeminiTranscribeProtocol.RECONNECT_BACKOFF_MS,
    private val setupTimeoutMs: Long = GeminiTranscribeProtocol.SETUP_TIMEOUT_MS,
    private val serverFinalMergeWindowMs: Long = GeminiTranscribeProtocol.SERVER_FINAL_MERGE_WINDOW_MS,
    private val serverFinalFallbackTimeoutMs: Long = GeminiTranscribeProtocol.SERVER_FINAL_FALLBACK_TIMEOUT_MS,
    private val sessionRolloverMs: Long = GeminiTranscribeProtocol.SESSION_ROLLOVER_MS,
    private val endpointSilenceMsProvider: (String) -> Long = { VoiceSemanticEndpointingPolicy.recommendedSilenceMs(it) },
) : CascadedSpeechRecognizer {

    override val handlesEndpointingInternally: Boolean = true

    @Volatile
    private var stopped = false

    private var started = false
    private var paused = false
    private var agentSpeaking = false
    private var allowAutoBargeIn = false
    private var bargeInSpeechStartMs: Long? = null

    private var activeSocket: GeminiLiveWebSocketSession? = null
    private var activeSocketId = 0L
    private var socketReady = false
    private var hasConnectedOnce = false
    private var rateLimitRetriedInCall = false
    private var hasStreamedAudioSinceEnd = false
    private var fallbackTriggered = false

    internal var latestResumptionHandle: String? = null
        private set
    private var rolloverPending = false
    private var rolloverInProgress = false
    private var lastVoiceActivityMs: Long? = null

    private var utteranceToken = 0L
    private var committedToken = -1L
    private var accumulatedFinal = ""
    private var currentInterim = ""
    private var awaitingServerFinal = false
    private var discardLateFinal = false
    private var pendingPttCommit = false
        set(value) {
            if (field == value) return
            field = value
            onPttCommitChanged(value)
        }

    private val handshakePreRoll = ByteRingBuffer(GeminiTranscribeProtocol.PRE_ROLL_HANDSHAKE_MAX_BYTES)
    private val bargeInPreRoll = ByteRingBuffer(GeminiTranscribeProtocol.BARGE_IN_PRE_ROLL_BYTES)

    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var rolloverJob: Job? = null
    private var rolloverWatchJob: Job? = null
    private var endpointFloorMs = 0L

    override fun setEndpointSilenceFloor(ms: Long) {
        endpointFloorMs = ms.coerceAtLeast(0)
    }

    private var silenceEndpointJob: Job? = null
    private var serverFinalMergeJob: Job? = null
    private var serverFinalFallbackJob: Job? = null

    override fun startListening(initiallyPaused: Boolean) {
        scope.launch {
            if (stopped || started) return@launch
            started = true
            paused = initiallyPaused
            audioCapture.onCapturedPcmFrame = { pcmBytes, inputLevel ->
                if (!stopped) {
                    scope.launch { handleCapturedPcmFrame(pcmBytes, inputLevel) }
                }
            }
            audioCapture.onCaptureFailure = {
                scope.launch { triggerFallbackToSystem(GeminiTranscribeProtocol.NOTICE_CAPTURE_FAILED) }
            }
            try {
                audioCapture.start()
            } catch (e: Throwable) {
                Log.w(TRANSCRIBE_LOG_TAG, "Audio capture start failed: ${e.message}")
                triggerFallbackToSystem(GeminiTranscribeProtocol.NOTICE_CAPTURE_FAILED)
                return@launch
            }
            connectInitial()
        }
    }

    override fun pauseListening() {
        scope.launch {
            if (stopped || !started) return@launch
            paused = true
            bargeInSpeechStartMs = null
            bargeInPreRoll.clear()
            handshakePreRoll.clear()
            onAudioLevelChanged(0f)
            if (hasStreamedAudioSinceEnd && socketReady) {
                finishAudioStream()
            }
            resetUtteranceState()
            maybePerformSilentRollover()
        }
    }

    override fun resumeListening() {
        scope.launch {
            if (stopped || !started || fallbackTriggered || pendingPttCommit) return@launch
            val wasPaused = paused
            paused = false
            awaitingServerFinal = false
            if (wasPaused) {
                resetUtteranceState()
            }
            maybePerformSilentRollover()
        }
    }

    override fun commitNow() {
        scope.launch {
            if (stopped || !started || fallbackTriggered || pendingPttCommit) return@launch
            paused = true
            onAudioLevelChanged(0f)
            silenceEndpointJob?.cancel()
            silenceEndpointJob = null
            serverFinalMergeJob?.cancel()
            serverFinalMergeJob = null

            val token = utteranceToken
            pendingPttCommit = true
            if (socketReady) finishAudioStream()

            serverFinalFallbackJob?.cancel()
            serverFinalFallbackJob = scope.launch {
                delay(serverFinalFallbackTimeoutMs)
                if (!stopped && token == utteranceToken && committedToken != token && pendingPttCommit) {
                    commitUtterance(token, emitEmptyForPtt = true, fallback = true)
                }
            }
        }
    }

    override fun setAgentSpeaking(speaking: Boolean, allowAutoBargeIn: Boolean) {
        scope.launch {
            if (stopped || !started) return@launch
            val wasSpeaking = agentSpeaking
            agentSpeaking = speaking
            this@GeminiTranscribeSpeechRecognizer.allowAutoBargeIn = speaking && allowAutoBargeIn
            if (speaking) {
                if (!wasSpeaking) {
                    bargeInSpeechStartMs = null
                    bargeInPreRoll.clear()
                    handshakePreRoll.clear()
                    resetUtteranceState()
                    if (hasStreamedAudioSinceEnd && socketReady) {
                        finishAudioStream()
                    }
                }
                if (!canUseLocalBargeIn()) {
                    bargeInSpeechStartMs = null
                    bargeInPreRoll.clear()
                    onAudioLevelChanged(0f)
                }
                maybePerformSilentRollover()
            } else {
                bargeInSpeechStartMs = null
                bargeInPreRoll.clear()
            }
        }
    }

    override fun stopAndRelease() {
        stopped = true
        scope.launch {
            teardownInternal()
        }
    }

    private fun teardownInternal() {
        started = false
        pendingPttCommit = false
        paused = true
        agentSpeaking = false
        allowAutoBargeIn = false
        bargeInSpeechStartMs = null
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        rolloverJob?.cancel()
        rolloverJob = null
        rolloverWatchJob?.cancel()
        rolloverWatchJob = null
        cancelUtteranceTimers()
        handshakePreRoll.clear()
        bargeInPreRoll.clear()
        audioCapture.onCapturedPcmFrame = null
        audioCapture.onCaptureFailure = null
        runCatching { audioCapture.stop() }
        val socket = activeSocket
        activeSocket = null
        socketReady = false
        activeSocketId += 1L
        socket?.close(1000, "hangup")
        onAudioLevelChanged(0f)
    }

    private fun canUseLocalBargeIn(): Boolean =
        allowAutoBargeIn && (isHeadworn() || audioCapture.hasHardwareAec)

    private fun handleCapturedPcmFrame(pcmBytes: ByteArray, inputLevel: Float) {
        if (stopped || !started || fallbackTriggered || pcmBytes.isEmpty()) return

        if (agentSpeaking) {
            if (!canUseLocalBargeIn() || paused) {
                bargeInSpeechStartMs = null
                bargeInPreRoll.clear()
                onAudioLevelChanged(0f)
                return
            }
            // Keep TTS audio completely off the wire; buffer only a rolling 300 ms local pre-roll.
            bargeInPreRoll.offer(pcmBytes)
            onAudioLevelChanged(inputLevel)
            val now = nowMillis()
            if (inputLevel >= BARGE_IN_LEVEL_THRESHOLD) {
                val startMs = bargeInSpeechStartMs
                if (startMs == null) {
                    bargeInSpeechStartMs = now - GeminiTranscribeProtocol.CHUNK_DURATION_MS
                } else if (now - startMs >= (if (isHeadworn()) 160L else 180L)) {
                    bargeInSpeechStartMs = null
                    agentSpeaking = false
                    allowAutoBargeIn = false
                    val preRollFrames = bargeInPreRoll.drain()
                    discardLateFinal = false
                    onBargeInTriggered()
                    for (frame in preRollFrames) {
                        sendOrBufferAudioChunk(frame)
                    }
                }
            } else {
                bargeInSpeechStartMs = null
            }
            return
        }

        if (paused) {
            onAudioLevelChanged(0f)
            return
        }

        onAudioLevelChanged(inputLevel)
        if (awaitingServerFinal) return
        if (inputLevel >= VOICE_ACTIVITY_LEVEL_THRESHOLD) {
            discardLateFinal = false
            lastVoiceActivityMs = nowMillis()
            val live = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim)
            if (live.isNotEmpty() && !isPushToTalkMode()) {
                serverFinalMergeJob?.cancel()
                serverFinalMergeJob = null
                scheduleClientSilenceEndpoint(live)
            }
        }
        maybePerformSilentRollover()
        sendOrBufferAudioChunk(pcmBytes)
    }

    private fun finishAudioStream() {
        hasStreamedAudioSinceEnd = false
        if (activeSocket?.sendText(GeminiTranscribeProtocol.buildAudioStreamEndFrame()) == false) {
            handleConnectionFailure(IllegalStateException("Audio stream disconnected"))
        }
    }

    private fun sendOrBufferAudioChunk(chunk: ByteArray) {
        if (stopped || fallbackTriggered) return
        val socket = activeSocket
        if (socketReady && !rolloverInProgress && socket != null) {
            if (!socket.sendText(GeminiTranscribeProtocol.buildRealtimeAudioFrame(chunk))) {
                handshakePreRoll.offer(chunk)
                handleConnectionFailure(IllegalStateException("Audio stream disconnected"))
                return
            }
            hasStreamedAudioSinceEnd = true
        } else {
            handshakePreRoll.offer(chunk)
        }
    }

    private fun flushHandshakePreRoll() {
        if (stopped || (paused && !pendingPttCommit) || agentSpeaking) {
            handshakePreRoll.clear()
            return
        }
        val socket = activeSocket ?: return
        val frames = handshakePreRoll.drain()
        for (frame in frames) {
            if (!socket.sendText(GeminiTranscribeProtocol.buildRealtimeAudioFrame(frame))) {
                throw GeminiTranscribeTransportException(detail = "Audio stream disconnected")
            }
            hasStreamedAudioSinceEnd = true
        }
        if (pendingPttCommit) finishAudioStream()
    }

    private fun connectInitial() {
        connectJob?.cancel()
        connectJob = scope.launch {
            try {
                openAndHandshakeSocket(resumptionHandle = latestResumptionHandle)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                connectJob = null
                handleConnectionFailure(e)
            }
        }
    }

    private suspend fun openAndHandshakeSocket(resumptionHandle: String?) {
        val socketId = ++activeSocketId
        val previousSocket = activeSocket
        activeSocket = null
        socketReady = false
        hasStreamedAudioSinceEnd = false
        previousSocket?.close(1000, "rollover")
        val ready = CompletableDeferred<Unit>()

        val session = webSocketConnector.connect(
            url = wsUrl,
            headers = mapOf("x-goog-api-key" to apiKey),
            onTextMessage = { raw ->
                scope.launch {
                    handleServerMessage(raw, socketId, ready)
                }
            },
            onClosed = { code, reason ->
                scope.launch {
                    if (stopped || socketId != activeSocketId) return@launch
                    val failure = GeminiTranscribeTransportException(
                        wsCloseCode = code,
                        detail = GeminiTranscribeProtocol.redactSecrets(reason, apiKey),
                    )
                    if (!ready.completeExceptionally(failure)) {
                        handleConnectionFailure(failure)
                    }
                }
            },
            onFailure = { error ->
                scope.launch {
                    if (stopped || socketId != activeSocketId) return@launch
                    val failure = wrapTransportFailure(error)
                    if (!ready.completeExceptionally(failure)) {
                        handleConnectionFailure(failure)
                    }
                }
            },
        )
        if (stopped || socketId != activeSocketId) {
            session.close(1000, "superseded")
            throw CancellationException("Transcribe socket superseded")
        }

        activeSocket = session
        try {
            val setupJson = GeminiTranscribeProtocol.buildSetupFrame(
                customVocabulary = customVocabulary,
                resumptionHandle = resumptionHandle,
            )
            if (!session.sendText(setupJson)) {
                throw GeminiTranscribeTransportException(detail = "Failed to send setup frame")
            }
            val completed = withTimeoutOrNull(setupTimeoutMs) {
                ready.await()
                true
            }
            if (completed != true) {
                throw GeminiTranscribeTransportException(detail = "Setup handshake timed out")
            }
            if (stopped || socketId != activeSocketId) {
                session.close(1000, "superseded")
                throw CancellationException("Transcribe socket superseded")
            }
            socketReady = true
            hasConnectedOnce = true
            rolloverPending = false
            scheduleRolloverWatcher(socketId)
            flushHandshakePreRoll()
            onReadyChanged(true)
        } catch (e: Throwable) {
            if (activeSocket === session) {
                activeSocketId += 1L
                activeSocket = null
                socketReady = false
            }
            session.close(1000, "handshake_failed")
            throw e
        }
    }

    private fun scheduleRolloverWatcher(socketId: Long) {
        rolloverWatchJob?.cancel()
        if (sessionRolloverMs <= 0L) return
        rolloverWatchJob = scope.launch {
            delay(sessionRolloverMs)
            if (!stopped && socketId == activeSocketId && socketReady) {
                rolloverPending = true
                maybePerformSilentRollover()
            }
        }
    }

    private fun isCurrentlySpeaking(): Boolean =
        currentInterim.isNotEmpty() || accumulatedFinal.isNotEmpty() || awaitingServerFinal || pendingPttCommit ||
            (!paused && (isPushToTalkMode() || lastVoiceActivityMs?.let {
                nowMillis() - it < serverFinalMergeWindowMs
            } == true))

    private fun maybePerformSilentRollover() {
        if (stopped || fallbackTriggered || rolloverInProgress || !rolloverPending) return
        if (isCurrentlySpeaking()) return
        if (connectJob?.isActive == true || reconnectJob?.isActive == true) return

        rolloverInProgress = true
        rolloverJob?.cancel()
        rolloverJob = scope.launch {
            try {
                openWithResumption()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                handleConnectionFailure(e)
            } finally {
                rolloverInProgress = false
            }
        }
    }

    private fun handleServerMessage(
        rawJson: String,
        socketId: Long,
        ready: CompletableDeferred<Unit>,
    ) {
        if (stopped || socketId != activeSocketId) return
        val message = GeminiTranscribeProtocol.parseServerMessage(rawJson) ?: return

        if (message.errorCode != null || message.errorStatus != null || message.errorMessage != null) {
            val failure = GeminiTranscribeTransportException(
                errorCode = message.errorCode,
                errorStatus = message.errorStatus,
                detail = GeminiTranscribeProtocol.redactSecrets(message.errorMessage.orEmpty(), apiKey),
            )
            if (!ready.completeExceptionally(failure)) {
                handleConnectionFailure(failure)
            }
            return
        }

        if (message.setupComplete) {
            ready.complete(Unit)
        }
        if (!ready.isCompleted) return

        message.resumptionUpdate?.let { update ->
            val handle = update.newHandle?.trim().orEmpty()
            if (!update.resumable) latestResumptionHandle = null
            else if (handle.isNotEmpty()) latestResumptionHandle = handle
        }

        if (message.goAwayReceived) {
            rolloverPending = true
        }

        message.serverContent?.let { content ->
            handleServerContent(content)
        }

        if (rolloverPending && !isCurrentlySpeaking()) {
            maybePerformSilentRollover()
        }
    }

    private fun handleServerContent(content: GeminiTranscribeServerContent) {
        if (stopped || fallbackTriggered) return

        // 1. Interim speculative transcript replaces currentInterim (never appends).
        content.interimInputTranscription?.takeIf { it.isNotBlank() }?.let { rawInterim ->
            if (!agentSpeaking && ((!paused && !awaitingServerFinal) || pendingPttCommit)) {
                discardLateFinal = false
                currentInterim = rawInterim.trim()
                serverFinalMergeJob?.cancel()
                serverFinalMergeJob = null
                val live = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim)
                if (live.isNotEmpty()) {
                    onPartialResult(live)
                    if (!isPushToTalkMode() && !pendingPttCommit) {
                        scheduleClientSilenceEndpoint(live)
                    }
                }
            }
        }

        // 2. Authoritative finalized segment in VERBATIM mode appends to accumulatedFinal.
        content.inputTranscription?.let { rawFinal ->
            val canConsumeFinal = !agentSpeaking && (!paused || awaitingServerFinal || pendingPttCommit) &&
                (!discardLateFinal || pendingPttCommit)
            val trimmed = rawFinal.trim()
            if (canConsumeFinal && trimmed.isNotEmpty()) {
                accumulatedFinal = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, trimmed)
                currentInterim = ""
                val token = utteranceToken
                when {
                    pendingPttCommit || awaitingServerFinal -> commitUtterance(token, emitEmptyForPtt = false)
                    isPushToTalkMode() -> onPartialResult(accumulatedFinal)
                    else -> {
                        onPartialResult(accumulatedFinal)
                        silenceEndpointJob?.cancel()
                        silenceEndpointJob = null
                        scheduleServerFinalMergeWindow(token)
                    }
                }
            }
        }

        // 3. Turn/generation completion flushes any pending audioStreamEnd commit immediately.
        if (content.turnComplete || content.generationComplete) {
            discardLateFinal = false
            val token = utteranceToken
            if (pendingPttCommit) {
                commitUtterance(token, emitEmptyForPtt = true)
            } else if (awaitingServerFinal && accumulatedFinal.isNotEmpty()) {
                commitUtterance(token, emitEmptyForPtt = false)
            }
        }
    }

    private fun scheduleClientSilenceEndpoint(liveText: String) {
        val token = utteranceToken
        val waitMs = maxOf(endpointSilenceMsProvider(liveText), endpointFloorMs)
        silenceEndpointJob?.cancel()
        silenceEndpointJob = scope.launch {
            delay(waitMs)
            silenceEndpointJob = null
            if (stopped || token != utteranceToken || committedToken == token) return@launch
            if (paused || agentSpeaking || isPushToTalkMode()) return@launch
            val currentText = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim)
            if (currentText.isEmpty()) return@launch

            awaitingServerFinal = true
            val socket = activeSocket
            if (socketReady && socket != null) {
                finishAudioStream()
                serverFinalFallbackJob?.cancel()
                serverFinalFallbackJob = scope.launch {
                    delay(serverFinalFallbackTimeoutMs)
                    if (!stopped && token == utteranceToken && committedToken != token && awaitingServerFinal) {
                        commitUtterance(token, emitEmptyForPtt = false, fallback = true)
                    }
                }
            } else {
                commitUtterance(token, emitEmptyForPtt = false, fallback = true)
            }
        }
    }

    private fun scheduleServerFinalMergeWindow(token: Long) {
        serverFinalMergeJob?.cancel()
        serverFinalMergeJob = scope.launch {
            delay(maxOf(serverFinalMergeWindowMs, endpointFloorMs))
            serverFinalMergeJob = null
            if (stopped || token != utteranceToken || committedToken == token) return@launch
            if (paused || agentSpeaking || isPushToTalkMode()) return@launch
            if (accumulatedFinal.isNotEmpty()) {
                commitUtterance(token, emitEmptyForPtt = false)
            }
        }
    }

    private fun commitUtterance(expectedToken: Long, emitEmptyForPtt: Boolean, fallback: Boolean = false) {
        if (stopped || expectedToken != utteranceToken || committedToken == expectedToken) return
        committedToken = expectedToken
        val finalText = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim)
        val isFinal = !fallback && currentInterim.isBlank() && accumulatedFinal.isNotBlank()
        // ASR stays open during thinking. Until new speech or the server boundary,
        // a final following our timeout still belongs to the committed utterance.
        discardLateFinal = fallback && awaitingServerFinal
        if (pendingPttCommit) handshakePreRoll.clear()
        resetUtteranceState()
        if (finalText.isNotEmpty() || emitEmptyForPtt) {
            onFinalResult(CascadedTranscript(finalText, isFinal))
        }
        if (rolloverPending) {
            maybePerformSilentRollover()
        }
    }

    private fun resetUtteranceState() {
        utteranceToken += 1L
        accumulatedFinal = ""
        currentInterim = ""
        awaitingServerFinal = false
        pendingPttCommit = false
        lastVoiceActivityMs = null
        cancelUtteranceTimers()
    }

    private fun cancelUtteranceTimers() {
        silenceEndpointJob?.cancel()
        silenceEndpointJob = null
        serverFinalMergeJob?.cancel()
        serverFinalMergeJob = null
        serverFinalFallbackJob?.cancel()
        serverFinalFallbackJob = null
    }

    private fun classifyTransportFailure(error: Throwable): GeminiTranscribeErrorClassification {
        val wrapped = wrapTransportFailure(error)
        return GeminiTranscribeProtocol.classifyError(
            httpStatusCode = wrapped.httpStatusCode,
            wsCloseCode = wrapped.wsCloseCode,
            errorCode = wrapped.errorCode,
            errorStatus = wrapped.errorStatus,
            errorMessage = wrapped.detail,
        )
    }

    private fun handleConnectionFailure(error: Throwable) {
        if (stopped || fallbackTriggered) return
        onReadyChanged(false)
        val wrapped = wrapTransportFailure(error)
        val classification = classifyTransportFailure(wrapped)
        Log.w(
            TRANSCRIBE_LOG_TAG,
            "Transcribe connection failure disposition=${classification.disposition} http=${wrapped.httpStatusCode} ws=${wrapped.wsCloseCode}",
        )

        socketReady = false
        activeSocketId += 1L
        activeSocket?.close(1000, "reconnect")
        activeSocket = null

        when (classification.disposition) {
            GeminiTranscribeErrorDisposition.FALLBACK_IMMEDIATELY -> {
                triggerFallbackToSystem(classification.userNotice)
            }
            GeminiTranscribeErrorDisposition.RETRY_ONCE_THEN_FALLBACK -> {
                if (!hasConnectedOnce || rateLimitRetriedInCall) {
                    triggerFallbackToSystem(classification.userNotice)
                } else {
                    rateLimitRetriedInCall = true
                    startBackoffReconnect(
                        delays = listOf(reconnectBackoffMs.firstOrNull() ?: 1_000L),
                        finalFallbackNotice = classification.userNotice,
                    )
                }
            }
            GeminiTranscribeErrorDisposition.RECONNECT_WITH_BACKOFF -> {
                if (reconnectBackoffMs.isEmpty()) {
                    triggerFallbackToSystem(classification.userNotice)
                } else {
                    startBackoffReconnect(
                        delays = reconnectBackoffMs,
                        finalFallbackNotice = classification.userNotice,
                    )
                }
            }
        }
    }

    private fun startBackoffReconnect(
        delays: List<Long>,
        finalFallbackNotice: String,
    ) {
        if (stopped || fallbackTriggered) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            var notice = finalFallbackNotice
            for (waitMs in delays) {
                delay(waitMs)
                if (stopped || fallbackTriggered) return@launch

                try {
                    openWithResumption()
                    reconnectJob = null
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Throwable) {
                    val classified = classifyTransportFailure(error)
                    if (classified.disposition != GeminiTranscribeErrorDisposition.RECONNECT_WITH_BACKOFF) {
                        reconnectJob = null
                        handleConnectionFailure(error)
                        return@launch
                    }
                    if (!rateLimitRetriedInCall) notice = classified.userNotice
                }
            }
            reconnectJob = null
            triggerFallbackToSystem(notice)
        }
    }

    private fun triggerFallbackToSystem(notice: String) {
        if (stopped || fallbackTriggered) return
        fallbackTriggered = true
        // The owner checks that a system recognizer can actually take over before releasing capture.
        try {
            onFallbackToSystemRequested(notice)
        } finally {
            if (!stopped) stopAndRelease()
        }
    }

    private suspend fun openWithResumption() {
        val handle = latestResumptionHandle
        try {
            openAndHandshakeSocket(handle)
        } catch (e: GeminiTranscribeTransportException) {
            // Upgrade failures occur before the server sees the handle and bypass this retry.
            val notice = classifyTransportFailure(e).userNotice
            if (handle == null || notice == GeminiTranscribeProtocol.NOTICE_AUTH_INVALID ||
                notice == GeminiTranscribeProtocol.NOTICE_RATE_LIMITED
            ) throw e
            latestResumptionHandle = null
            openAndHandshakeSocket(resumptionHandle = null)
        }
    }

    private fun wrapTransportFailure(error: Throwable): GeminiTranscribeTransportException = when (error) {
        is GeminiTranscribeTransportException -> error
        is CodexRealtimeException.Disconnected -> GeminiTranscribeTransportException(
            httpStatusCode = error.httpStatusCode,
            detail = GeminiTranscribeProtocol.redactSecrets(error.message.orEmpty(), apiKey),
        )
        else -> GeminiTranscribeTransportException(
            detail = GeminiTranscribeProtocol.redactSecrets(error.message.orEmpty(), apiKey),
        )
    }
}

private class GeminiTranscribeTransportException(
    val httpStatusCode: Int? = null,
    val wsCloseCode: Int? = null,
    val errorCode: String? = null,
    val errorStatus: String? = null,
    val detail: String = "",
) : Exception(detail.ifBlank { "Gemini Transcribe transport error" })

internal class ByteRingBuffer(
    private val maxBytes: Int,
) {
    private val chunks = ArrayDeque<ByteArray>()
    private var totalBytes = 0

    fun offer(chunk: ByteArray) {
        if (chunk.isEmpty() || maxBytes <= 0) return
        if (chunk.size >= maxBytes) {
            chunks.clear()
            val tail = chunk.copyOfRange(chunk.size - maxBytes, chunk.size)
            chunks.addLast(tail)
            totalBytes = tail.size
            return
        }
        chunks.addLast(chunk)
        totalBytes += chunk.size
        while (totalBytes > maxBytes && chunks.isNotEmpty()) {
            val first = chunks.removeFirst()
            val excess = totalBytes - maxBytes
            if (first.size > excess) {
                chunks.addFirst(first.copyOfRange(excess, first.size))
                totalBytes -= excess
            } else {
                totalBytes -= first.size
            }
        }
    }

    fun drain(): List<ByteArray> {
        if (chunks.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(chunks.size)
        while (chunks.isNotEmpty()) {
            out.add(chunks.removeFirst())
        }
        totalBytes = 0
        return out
    }

    fun clear() {
        chunks.clear()
        totalBytes = 0
    }
}
