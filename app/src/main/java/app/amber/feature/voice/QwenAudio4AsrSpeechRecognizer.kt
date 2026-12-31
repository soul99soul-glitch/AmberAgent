package app.amber.feature.voice

import app.amber.feature.voice.QwenAudio4AsrProtocol.Event
import app.amber.feature.voice.QwenAudio4AsrProtocol.Failure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/** One socket per inference task. All mutable state belongs to the call's main scope. */
internal class QwenAudio4AsrSpeechRecognizer(
    private val wsUrl: String,
    private val apiKey: String,
    private val workspaceId: String,
    private val webSocketConnector: GeminiLiveWebSocketConnector,
    private val audioCapture: GeminiTranscribeAudioCapture,
    private val isPushToTalkMode: () -> Boolean,
    private val isHeadworn: () -> Boolean,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (CascadedTranscript) -> Unit,
    private val onAudioLevelChanged: (Float) -> Unit,
    private val onFallbackToSystemRequested: (String) -> Unit,
    private val onReadyChanged: (Boolean) -> Unit,
    private val onBargeInTriggered: () -> Unit,
    private val onPttCommitChanged: (Boolean) -> Unit,
    private val scope: CoroutineScope,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : CascadedSpeechRecognizer {
    override val handlesEndpointingInternally = true

    private class Task {
        val id = UUID.randomUUID().toString()
        var socket: GeminiLiveWebSocketSession? = null
        var ready = false
        var finishing = false
        var discard = false
        var timeout: Job? = null
        var connection: Job? = null
        var confirmed = ""
        var interim = ""
        var lastFinal: Event.Result? = null
        val text get() = GeminiTranscribeProtocol.joinTranscriptParts(confirmed, interim)
    }

    private var active: Task? = null
    private var started = false
    private var stopped = false
    private var paused = false
    private var speaking = false
    private var autoBargeIn = false
    private var speechStart: Long? = null
    private var endpointFloor = 0L
    private var endpoint: Job? = null
    private var backoff: Job? = null
    private var retries = 0
    private var interruptedText = ""
    private var releaseDeadline: Job? = null
    private val buffered = ByteRingBuffer(QwenAudio4AsrProtocol.PRE_ROLL_BYTES)
    private val bargeIn = ByteRingBuffer(GeminiTranscribeProtocol.BARGE_IN_PRE_ROLL_BYTES)
    private var committing = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) releaseDeadline?.cancel()
            onPttCommitChanged(value)
        }

    override fun startListening(initiallyPaused: Boolean) {
        if (started || stopped) return
        started = true
        paused = initiallyPaused
        audioCapture.onCapturedPcmFrame = { pcm, level -> scope.launch { capture(pcm, level) } }
        audioCapture.onCaptureFailure = { scope.launch { fallback(Failure.CAPTURE) } }
        try {
            audioCapture.start()
        } catch (_: Exception) {
            fallback(Failure.CAPTURE)
            return
        }
        if (paused) onReadyChanged(true) else connect()
    }

    override fun setEndpointSilenceFloor(ms: Long) {
        endpointFloor = ms.coerceAtLeast(0)
    }

    override fun pauseListening() {
        if (stopped) return
        paused = true
        discardUtterance()
    }

    override fun resumeListening() {
        if (stopped || committing) return
        paused = false
        connect()
    }

    override fun setAgentSpeaking(speaking: Boolean, allowAutoBargeIn: Boolean) {
        if (stopped) return
        val enteringPlayback = speaking && !this.speaking
        this.speaking = speaking
        autoBargeIn = speaking && allowAutoBargeIn
        if (enteringPlayback) discardUtterance()
        if (!autoBargeIn) {
            bargeIn.clear()
            speechStart = null
        }
        if (!speaking) connect()
    }

    override fun commitNow() {
        if (!started || stopped || paused || committing) return
        paused = true
        committing = true
        onAudioLevelChanged(0f)
        // A quick release can precede task-started. Flush captured speech before finish-task.
        val task = active
        if (task != null && task.ready && !task.discard) {
            finish(task)
            return
        }
        releaseDeadline = scope.launch {
            delay(FINISH_TIMEOUT_MS)
            val text = interruptedText
            discardUtterance()
            onReadyChanged(true)
            onFinalResult(CascadedTranscript(text, false))
        }
        connect()
    }

    override fun stopAndRelease() {
        if (stopped) return
        stopped = true
        audioCapture.onCapturedPcmFrame = null
        audioCapture.onCaptureFailure = null
        audioCapture.stop()
        discardUtterance()
    }

    private fun discardUtterance() {
        committing = false
        endpoint?.cancel()
        backoff?.cancel()
        backoff = null
        interruptedText = ""
        buffered.clear()
        bargeIn.clear()
        speechStart = null
        onAudioLevelChanged(0f)
        val task = active ?: return
        task.discard = true
        if (task.socket == null) close(task) else finish(task)
    }

    private fun capture(pcm: ByteArray, level: Float) {
        if (stopped || paused || pcm.isEmpty()) return
        if (speaking) {
            if (!autoBargeIn || (!isHeadworn() && !audioCapture.hasHardwareAec)) return
            bargeIn.offer(pcm)
            onAudioLevelChanged(level)
            if (level < 0.24f) {
                speechStart = null
                return
            }
            val now = nowMillis()
            val since = speechStart ?: (now - GeminiTranscribeProtocol.CHUNK_DURATION_MS).also { speechStart = it }
            if (now - since < (if (isHeadworn()) 160L else 180L)) return
            speaking = false
            speechStart = null
            val frames = bargeIn.drain()
            onBargeInTriggered()
            connect()
            frames.forEach(::sendOrBuffer)
            return
        }
        onAudioLevelChanged(level)
        val task = active
        if (level >= 0.18f && task != null && !task.finishing && task.text.isNotEmpty()) {
            scheduleEndpoint(task, final = false)
        }
        sendOrBuffer(pcm)
    }

    private fun sendOrBuffer(pcm: ByteArray) {
        val task = active
        if (task == null || !task.ready || task.finishing) {
            buffered.offer(pcm)
        } else if (task.socket?.sendBinary(pcm) != true) {
            buffered.offer(pcm)
            failed(task, Failure.NETWORK)
        }
    }

    private fun connect() {
        if (!started || stopped || speaking || (paused && !committing) || active != null || backoff != null) return
        val task = Task().apply { confirmed = interruptedText }
        active = task
        task.timeout = scope.launch {
            delay(GeminiTranscribeProtocol.SETUP_TIMEOUT_MS)
            failed(task, Failure.NETWORK)
        }
        task.connection = scope.launch {
            try {
                val socket = webSocketConnector.connect(
                    url = wsUrl,
                    headers = QwenAudio4AsrProtocol.headers(apiKey, workspaceId),
                    onTextMessage = { raw -> scope.launch { receive(task, raw) } },
                    onClosed = { code, reason -> scope.launch {
                        failed(task, QwenAudio4AsrProtocol.classify(code, QwenAudio4AsrProtocol.redact(reason, apiKey)))
                    } },
                    onFailure = { error -> scope.launch { failed(task, transportFailure(error)) } },
                )
                if (active !== task) {
                    socket.close()
                    return@launch
                }
                task.socket = socket
                if (!socket.sendText(QwenAudio4AsrProtocol.runTask(task.id))) failed(task, Failure.NETWORK)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(task, transportFailure(e))
            }
        }
    }

    private fun transportFailure(error: Throwable) = QwenAudio4AsrProtocol.classify(
        (error as? CodexRealtimeException.Disconnected)?.httpStatusCode,
        QwenAudio4AsrProtocol.redact(error.message.orEmpty(), apiKey),
    )

    private fun receive(task: Task, raw: String) {
        if (active !== task) return
        when (val event = QwenAudio4AsrProtocol.parse(raw, task.id, apiKey)) {
            Event.Started -> {
                if (task.ready || task.discard) return
                task.timeout?.cancel()
                task.ready = true
                buffered.drain().forEach(::sendOrBuffer)
                if (active !== task) return
                onReadyChanged(true)
                if (committing) {
                    releaseDeadline?.cancel()
                    finish(task)
                } else if (task.text.isNotEmpty()) {
                    scheduleEndpoint(task, final = false)
                }
            }
            is Event.Result -> {
                if (!task.ready || task.discard) return
                if (event.final) {
                    if (task.lastFinal == event) return
                    task.lastFinal = event
                    task.confirmed = GeminiTranscribeProtocol.joinTranscriptParts(task.confirmed, event.text)
                    task.interim = ""
                } else {
                    task.interim = event.text
                }
                if (!task.finishing) {
                    onPartialResult(task.text)
                    scheduleEndpoint(task, event.final)
                }
            }
            Event.Finished -> if (task.finishing) complete(task, acknowledged = true)
                else failed(task, Failure.NETWORK)
            is Event.Failed -> failed(task, event.failure)
            null -> Unit
        }
    }

    private fun scheduleEndpoint(task: Task, final: Boolean) {
        if (isPushToTalkMode() || task.finishing) return
        endpoint?.cancel()
        val silence = if (final) GeminiTranscribeProtocol.SERVER_FINAL_MERGE_WINDOW_MS
            else VoiceSemanticEndpointingPolicy.recommendedSilenceMs(task.text)
        endpoint = scope.launch {
            delay(maxOf(silence, endpointFloor))
            if (task === active && !paused && !speaking && !isPushToTalkMode()) finish(task)
        }
    }

    private fun finish(task: Task) {
        if (task.finishing) return
        task.finishing = true
        endpoint?.cancel()
        task.timeout?.cancel()
        task.timeout = scope.launch {
            delay(FINISH_TIMEOUT_MS)
            complete(task, acknowledged = false)
        }
        if (task.socket?.sendText(QwenAudio4AsrProtocol.finishTask(task.id)) != true) failed(task, Failure.NETWORK)
    }

    private fun complete(task: Task, acknowledged: Boolean) {
        if (active !== task) return
        close(task)
        if (!task.discard) {
            val ptt = committing
            committing = false
            if (acknowledged) retries = 0
            // A reconnect, interim text or timeout must never authorize a tool decision.
            val authoritative = acknowledged && interruptedText.isEmpty() &&
                task.interim.isEmpty() && task.confirmed.isNotEmpty()
            interruptedText = ""
            if (ptt || task.text.isNotEmpty()) onFinalResult(CascadedTranscript(task.text, authoritative))
        }
        connect()
    }

    private fun close(task: Task) {
        active = null
        task.timeout?.cancel()
        task.connection?.cancel()
        endpoint?.cancel()
        task.socket?.close()
    }

    private fun failed(task: Task, failure: Failure) {
        if (active !== task) return
        if (task.discard) return complete(task, acknowledged = false)
        if (retries >= failure.retries) {
            close(task)
            return fallback(failure)
        }
        retries++
        if (task.finishing) {
            complete(task, acknowledged = false)
            return
        }
        close(task)
        // A disconnect is not a user endpoint. Continue the same utterance after reconnect.
        interruptedText = task.text
        onReadyChanged(false)
        backoff = scope.launch {
            delay(1_000L * retries)
            backoff = null
            connect()
        }
    }

    private fun fallback(failure: Failure) {
        if (stopped) return
        stopAndRelease()
        onFallbackToSystemRequested(failure.notice)
    }

    private companion object {
        const val FINISH_TIMEOUT_MS = 1_600L
    }
}
