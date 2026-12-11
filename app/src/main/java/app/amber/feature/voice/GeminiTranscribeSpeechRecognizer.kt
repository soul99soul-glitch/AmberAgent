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
private const val BARGE_IN_LEVEL_THRESHOLD = 0.45f
private const val VOICE_ACTIVITY_LEVEL_THRESHOLD = 0.18f

/**
 * 16 kHz 16-bit mono PCM microphone capture seam for [GeminiTranscribeSpeechRecognizer].
 */
internal interface GeminiTranscribeAudioCapture {
    var onCapturedPcmFrame: ((pcmBytes: ByteArray, inputLevel: Float) -> Unit)?
    val hasHardwareAec: Boolean

    fun start()
    fun stop()
}

/**
 * Direct 16 kHz Mono PCM16 microphone capture reusing [AndroidGeminiLiveAudioEngine]'s proven
 * `VOICE_COMMUNICATION` + [AcousticEchoCanceler] + [NoiseSuppressor] pipeline in 80 ms (2,560 B) frames.
 */
internal class AndroidGeminiTranscribeAudioCapture : GeminiTranscribeAudioCapture {
    override var onCapturedPcmFrame: ((pcmBytes: ByteArray, inputLevel: Float) -> Unit)? = null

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

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        captureScope = scope
        scope.launch {
            val chunk = ByteArray(GeminiTranscribeProtocol.CHUNK_BYTES)
            var filled = 0
            while (isActive && running.get()) {
                val read = runCatching {
                    record.read(chunk, filled, chunk.size - filled)
                }.getOrDefault(-1)
                if (read <= 0) {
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
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { audioRecord?.stop() }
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
 * - Hybrid VAD zero-double-commit state machine (server-final 250 ms merge window vs client
 *   800/1400 ms silence -> `audioStreamEnd` + 600 ms fallback)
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
    private val onFinalResult: (String) -> Unit,
    private val onAudioLevelChanged: (Float) -> Unit,
    private val onFallbackToSystemRequested: (String) -> Unit,
    private val onBargeInTriggered: () -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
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
    private var connectedAtMs = 0L

    private var utteranceToken = 0L
    private var committedToken = -1L
    private var accumulatedFinal = ""
    private var currentInterim = ""
    private var awaitingServerFinal = false
    private var pendingPttCommit = false

    private val handshakePreRoll = ByteRingBuffer(GeminiTranscribeProtocol.PRE_ROLL_HANDSHAKE_MAX_BYTES)
    private val bargeInPreRoll = ByteRingBuffer(GeminiTranscribeProtocol.BARGE_IN_PRE_ROLL_BYTES)

    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var rolloverJob: Job? = null
    private var rolloverWatchJob: Job? = null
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
            try {
                audioCapture.start()
            } catch (e: Throwable) {
                Log.w(TRANSCRIBE_LOG_TAG, "Audio capture start failed: ${e.message}")
                triggerFallbackToSystem(GeminiTranscribeProtocol.NOTICE_NETWORK_UNSTABLE)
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
                hasStreamedAudioSinceEnd = false
                activeSocket?.sendText(GeminiTranscribeProtocol.buildAudioStreamEndFrame())
            }
            resetUtteranceState()
            maybePerformSilentRollover()
        }
    }

    override fun resumeListening() {
        scope.launch {
            if (stopped || !started || fallbackTriggered) return@launch
            val wasPaused = paused
            paused = false
            pendingPttCommit = false
            awaitingServerFinal = false
            if (wasPaused) {
                resetUtteranceState()
            }
            maybePerformSilentRollover()
        }
    }

    override fun commitNow() {
        scope.launch {
            if (stopped || !started || fallbackTriggered) return@launch
            paused = true
            onAudioLevelChanged(0f)
            silenceEndpointJob?.cancel()
            silenceEndpointJob = null
            serverFinalMergeJob?.cancel()
            serverFinalMergeJob = null

            val token = utteranceToken
            val hasOpenSocket = socketReady && activeSocket != null
            if (!hasOpenSocket) {
                pendingPttCommit = true
                commitUtterance(token, emitEmptyForPtt = true)
                return@launch
            }

            pendingPttCommit = true
            hasStreamedAudioSinceEnd = false
            activeSocket?.sendText(GeminiTranscribeProtocol.buildAudioStreamEndFrame())

            serverFinalFallbackJob?.cancel()
            serverFinalFallbackJob = scope.launch {
                delay(serverFinalFallbackTimeoutMs)
                if (!stopped && token == utteranceToken && committedToken != token && pendingPttCommit) {
                    commitUtterance(token, emitEmptyForPtt = true)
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
                bargeInSpeechStartMs = null
                if (!wasSpeaking) {
                    bargeInPreRoll.clear()
                    handshakePreRoll.clear()
                    resetUtteranceState()
                    if (hasStreamedAudioSinceEnd && socketReady) {
                        hasStreamedAudioSinceEnd = false
                        activeSocket?.sendText(GeminiTranscribeProtocol.buildAudioStreamEndFrame())
                    }
                }
                if (!canUseLocalBargeIn()) {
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
                    bargeInSpeechStartMs = now
                } else if (now - startMs >= VoiceBargeInPolicy.SUSTAINED_SPEECH_MS) {
                    bargeInSpeechStartMs = null
                    agentSpeaking = false
                    allowAutoBargeIn = false
                    onBargeInTriggered()
                    val preRollFrames = bargeInPreRoll.drain()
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
        // If user resumes speaking during the 250 ms post-final merge window, extend the utterance.
        if (serverFinalMergeJob?.isActive == true && inputLevel >= VOICE_ACTIVITY_LEVEL_THRESHOLD) {
            serverFinalMergeJob?.cancel()
            serverFinalMergeJob = null
        }
        sendOrBufferAudioChunk(pcmBytes)
    }

    private fun sendOrBufferAudioChunk(chunk: ByteArray) {
        if (stopped || fallbackTriggered) return
        val socket = activeSocket
        if (socketReady && !rolloverInProgress && socket != null) {
            socket.sendText(GeminiTranscribeProtocol.buildRealtimeAudioFrame(chunk))
            hasStreamedAudioSinceEnd = true
        } else {
            handshakePreRoll.offer(chunk)
        }
    }

    private fun flushHandshakePreRoll() {
        if (stopped || paused || agentSpeaking || !socketReady || rolloverInProgress) {
            handshakePreRoll.clear()
            return
        }
        val socket = activeSocket ?: return
        val frames = handshakePreRoll.drain()
        for (frame in frames) {
            socket.sendText(GeminiTranscribeProtocol.buildRealtimeAudioFrame(frame))
            hasStreamedAudioSinceEnd = true
        }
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

    private suspend fun openAndHandshakeSocket(resumptionHandle: String?): GeminiLiveWebSocketSession {
        val socketId = ++activeSocketId
        val ready = CompletableDeferred<Unit>()
        var openedSession: GeminiLiveWebSocketSession? = null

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
        openedSession = session

        if (stopped || socketId != activeSocketId) {
            session.close(1000, "superseded")
            throw CancellationException("Transcribe socket superseded")
        }

        val previousSocket = activeSocket
        activeSocket = session
        socketReady = false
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
            connectedAtMs = nowMillis()
            rolloverPending = false
            previousSocket?.close(1000, "rollover")
            scheduleRolloverWatcher(socketId)
            flushHandshakePreRoll()
            return session
        } catch (e: Throwable) {
            if (activeSocket === openedSession) {
                activeSocket = null
                socketReady = false
            }
            openedSession.close(1000, "handshake_failed")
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
        currentInterim.isNotEmpty() || accumulatedFinal.isNotEmpty() || awaitingServerFinal || pendingPttCommit

    private fun maybePerformSilentRollover() {
        if (stopped || fallbackTriggered || rolloverInProgress || !rolloverPending) return
        if (isCurrentlySpeaking()) return
        if (connectJob?.isActive == true || reconnectJob?.isActive == true) return

        rolloverInProgress = true
        rolloverJob?.cancel()
        rolloverJob = scope.launch {
            try {
                val handle = latestResumptionHandle
                val swapped = try {
                    openAndHandshakeSocket(resumptionHandle = handle)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (!handle.isNullOrBlank()) {
                        latestResumptionHandle = null
                        try {
                            openAndHandshakeSocket(resumptionHandle = null)
                            true
                        } catch (fallbackErr: CancellationException) {
                            throw fallbackErr
                        } catch (fallbackErr: Throwable) {
                            rolloverInProgress = false
                            handleConnectionFailure(fallbackErr)
                            false
                        }
                    } else {
                        rolloverInProgress = false
                        handleConnectionFailure(e)
                        false
                    }
                }
                if (swapped) {
                    rolloverInProgress = false
                    flushHandshakePreRoll()
                }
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
            latestResumptionHandle = handle.takeIf { update.resumable && it.isNotEmpty() }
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
        content.interimInputTranscription?.let { rawInterim ->
            if (!paused && !agentSpeaking && !awaitingServerFinal && !pendingPttCommit) {
                currentInterim = rawInterim.trim()
                serverFinalMergeJob?.cancel()
                serverFinalMergeJob = null
                val live = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim)
                if (live.isNotEmpty()) {
                    onPartialResult(live)
                    if (!isPushToTalkMode()) {
                        scheduleClientSilenceEndpoint(live)
                    }
                }
            }
        }

        // 2. Authoritative finalized segment in VERBATIM mode appends to accumulatedFinal.
        content.inputTranscription?.let { rawFinal ->
            val canConsumeFinal = !agentSpeaking && (!paused || awaitingServerFinal || pendingPttCommit)
            if (canConsumeFinal) {
                val trimmed = rawFinal.trim()
                if (trimmed.isNotEmpty()) {
                    accumulatedFinal = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, trimmed)
                    currentInterim = ""
                }
                val token = utteranceToken
                when {
                    pendingPttCommit -> {
                        if (accumulatedFinal.isNotEmpty()) {
                            commitUtterance(token, emitEmptyForPtt = false)
                        }
                    }
                    isPushToTalkMode() -> {
                        if (accumulatedFinal.isNotEmpty()) {
                            onPartialResult(accumulatedFinal)
                        }
                    }
                    awaitingServerFinal -> {
                        if (accumulatedFinal.isNotEmpty()) {
                            commitUtterance(token, emitEmptyForPtt = false)
                        }
                    }
                    else -> {
                        if (accumulatedFinal.isNotEmpty()) {
                            onPartialResult(accumulatedFinal)
                            silenceEndpointJob?.cancel()
                            silenceEndpointJob = null
                            scheduleServerFinalMergeWindow(token)
                        }
                    }
                }
            }
        }

        // 3. Turn/generation completion flushes any pending audioStreamEnd commit immediately.
        if (content.turnComplete || content.generationComplete) {
            val token = utteranceToken
            if (pendingPttCommit) {
                commitUtterance(token, emitEmptyForPtt = true)
            } else if (awaitingServerFinal && GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim).isNotEmpty()) {
                commitUtterance(token, emitEmptyForPtt = false)
            }
        }
    }

    private fun scheduleClientSilenceEndpoint(liveText: String) {
        val token = utteranceToken
        val waitMs = endpointSilenceMsProvider(liveText)
        silenceEndpointJob?.cancel()
        silenceEndpointJob = scope.launch {
            delay(waitMs)
            if (stopped || token != utteranceToken || committedToken == token) return@launch
            if (paused || agentSpeaking || isPushToTalkMode()) return@launch
            val currentText = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim)
            if (currentText.isEmpty()) return@launch

            awaitingServerFinal = true
            val socket = activeSocket
            if (socketReady && socket != null) {
                hasStreamedAudioSinceEnd = false
                socket.sendText(GeminiTranscribeProtocol.buildAudioStreamEndFrame())
                serverFinalFallbackJob?.cancel()
                serverFinalFallbackJob = scope.launch {
                    delay(serverFinalFallbackTimeoutMs)
                    if (!stopped && token == utteranceToken && committedToken != token && awaitingServerFinal) {
                        commitUtterance(token, emitEmptyForPtt = false)
                    }
                }
            } else {
                commitUtterance(token, emitEmptyForPtt = false)
            }
        }
    }

    private fun scheduleServerFinalMergeWindow(token: Long) {
        serverFinalMergeJob?.cancel()
        serverFinalMergeJob = scope.launch {
            delay(serverFinalMergeWindowMs)
            if (stopped || token != utteranceToken || committedToken == token) return@launch
            if (paused || agentSpeaking || isPushToTalkMode()) return@launch
            if (accumulatedFinal.isNotEmpty()) {
                commitUtterance(token, emitEmptyForPtt = false)
            }
        }
    }

    private fun commitUtterance(expectedToken: Long, emitEmptyForPtt: Boolean) {
        if (stopped || expectedToken != utteranceToken || committedToken == expectedToken) return
        committedToken = expectedToken
        val finalText = GeminiTranscribeProtocol.joinTranscriptParts(accumulatedFinal, currentInterim)
        resetUtteranceState()
        if (finalText.isNotEmpty() || emitEmptyForPtt) {
            onFinalResult(finalText)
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

    private fun handleConnectionFailure(error: Throwable) {
        if (stopped || fallbackTriggered) return
        val wrapped = wrapTransportFailure(error)
        val classification = GeminiTranscribeProtocol.classifyError(
            httpStatusCode = wrapped.httpStatusCode,
            wsCloseCode = wrapped.wsCloseCode,
            errorCode = wrapped.errorCode,
            errorStatus = wrapped.errorStatus,
            errorMessage = wrapped.detail,
        )
        Log.w(
            TRANSCRIBE_LOG_TAG,
            "Transcribe connection failure disposition=${classification.disposition} http=${wrapped.httpStatusCode} ws=${wrapped.wsCloseCode}",
        )

        socketReady = false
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

                val attemptedHandle = latestResumptionHandle
                val result = runCatching {
                    openAndHandshakeSocket(resumptionHandle = attemptedHandle)
                }
                if (result.isSuccess) {
                    reconnectJob = null
                    return@launch
                }

                val err = result.exceptionOrNull()!!
                if (err is CancellationException) throw err

                // If resumption handle handshake failed, immediately retry once with a clean session.
                if (!attemptedHandle.isNullOrBlank()) {
                    latestResumptionHandle = null
                    val cleanResult = runCatching { openAndHandshakeSocket(resumptionHandle = null) }
                    if (cleanResult.isSuccess) {
                        reconnectJob = null
                        return@launch
                    }
                    val cleanErr = cleanResult.exceptionOrNull()!!
                    if (cleanErr is CancellationException) throw cleanErr
                    val wrappedClean = wrapTransportFailure(cleanErr)
                    val classifiedClean = GeminiTranscribeProtocol.classifyError(
                        httpStatusCode = wrappedClean.httpStatusCode,
                        wsCloseCode = wrappedClean.wsCloseCode,
                        errorCode = wrappedClean.errorCode,
                        errorStatus = wrappedClean.errorStatus,
                        errorMessage = wrappedClean.detail,
                    )
                    if (classifiedClean.disposition == GeminiTranscribeErrorDisposition.FALLBACK_IMMEDIATELY) {
                        reconnectJob = null
                        triggerFallbackToSystem(classifiedClean.userNotice)
                        return@launch
                    }
                    notice = classifiedClean.userNotice
                } else {
                    val wrapped = wrapTransportFailure(err)
                    val classified = GeminiTranscribeProtocol.classifyError(
                        httpStatusCode = wrapped.httpStatusCode,
                        wsCloseCode = wrapped.wsCloseCode,
                        errorCode = wrapped.errorCode,
                        errorStatus = wrapped.errorStatus,
                        errorMessage = wrapped.detail,
                    )
                    if (classified.disposition == GeminiTranscribeErrorDisposition.FALLBACK_IMMEDIATELY) {
                        reconnectJob = null
                        triggerFallbackToSystem(classified.userNotice)
                        return@launch
                    }
                    notice = classified.userNotice
                }
            }
            reconnectJob = null
            triggerFallbackToSystem(notice)
        }
    }

    private fun triggerFallbackToSystem(notice: String) {
        if (stopped || fallbackTriggered) return
        fallbackTriggered = true
        stopped = true
        teardownInternal()
        onFallbackToSystemRequested(notice)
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

private class ByteRingBuffer(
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
            totalBytes -= chunks.removeFirst().size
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
