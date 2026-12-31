package app.amber.feature.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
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
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val FOCUS_LOST = "通话音频被占用，请稍后重试"

data class CodexRealtimeAudioLevels(
    val inputLevel: Float = 0f,
    val outputLevel: Float = 0f,
    val playbackFrames: VoicePlaybackFrames? = null,
)

interface CodexRealtimePeerConnectionEngine {
    var onConnectionLost: ((String) -> Unit)?
    var onRouteChanged: ((VoiceAudioRoute) -> Unit)?

    suspend fun connect(
        direct: Boolean,
        exchangeOffer: suspend (offerSdp: String) -> String,
    )

    fun setInputMuted(muted: Boolean)
    fun setRemoteVolume(value: Double)
    fun toggleSpeakerRoute()
    fun currentAudioRoute(): VoiceAudioRoute
    suspend fun pollAudioLevels(): CodexRealtimeAudioLevels
    fun close()
}

data class CodexRealtimeDelegationOutcome(
    val text: String,
    val producedVisibleTimelineReply: Boolean = false,
)

interface CodexRealtimeDelegationExecutor {
    suspend fun executeDelegation(
        prompt: String,
        onStatus: (String?) -> Unit,
    ): String

    suspend fun executeDelegationWithOutcome(
        itemId: String,
        prompt: String,
        onStatus: (String?) -> Unit,
    ): CodexRealtimeDelegationOutcome = CodexRealtimeDelegationOutcome(
        text = executeDelegation(prompt, onStatus),
        producedVisibleTimelineReply = false,
    )

    suspend fun steerActiveDelegation(prompt: String): Boolean = false

    fun executeVoiceControl(action: String): String? = null

    suspend fun confirmActiveDelegationStop(): Boolean = true

    fun detachActiveDelegation() {}

    fun cancelActiveDelegation()
}

/**
 * Audio-only by default. The opt-in probe sends only virtual display frames.
 * Manages [AudioManager] via [VoiceAudioRouteController], supports direct-mode retry
 * ignoring VPN & loopback adapters, and releases native WebRTC resources cleanly on hang-up.
 */
class AndroidWebRtcPeerEngine(
    context: Context,
    private val connectTimeoutMs: Long = 12_000L,
    private val videoProbeEnabled: () -> Boolean = { false },
) : CodexRealtimePeerConnectionEngine {
    private val appContext = context.applicationContext
    private val routeController = VoiceAudioRouteController(appContext) { route ->
        onRouteChanged?.invoke(route)
    }

    override var onConnectionLost: ((String) -> Unit)? = null
    override var onRouteChanged: ((VoiceAudioRoute) -> Unit)? = null

    private var videoProbe: CodexRealtimeVideoProbe? = null
    private var audioOnly = false
    private var factory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var remoteAudioTrack: AudioTrack? = null
    private var peer: PeerConnection? = null

    private var inputMuted = false
    private var remoteVolume = 1.0
    private val opened = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val connectionState = AtomicReference(PeerConnection.PeerConnectionState.NEW)
    private val iceState = AtomicReference(PeerConnection.IceConnectionState.NEW)

    override suspend fun connect(
        direct: Boolean,
        exchangeOffer: suspend (offerSdp: String) -> String,
    ) {
        connectWithVideoFallback(videoProbeEnabled() && !audioOnly, onRejected = { code ->
            audioOnly = true
            Log.i(VIDEO_TAG, "videoFailure=${code ?: "webrtc"} fallbackToAudioOnly=true")
        }) { video ->
            connectOnce(direct, video, exchangeOffer)
        }
    }

    private suspend fun connectOnce(
        direct: Boolean,
        video: Boolean,
        exchangeOffer: suspend (String) -> String,
    ) {
        close()
        closing.set(false)
        opened.set(false)
        connectionState.set(PeerConnection.PeerConnectionState.NEW)
        iceState.set(PeerConnection.IceConnectionState.NEW)

        ensureWebRtcInitialized(appContext)

        try {
            val granted = routeController.acquire { change ->
                setInputMuted(inputMuted)
                setRemoteVolume(remoteVolume)
                if (change == AudioManager.AUDIOFOCUS_LOSS) onConnectionLost?.invoke(FOCUS_LOST)
            }
            if (!granted) throw CodexRealtimeException.Disconnected(FOCUS_LOST, recoverable = false)

            val adm = JavaAudioDeviceModule.builder(appContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .setUseLowLatency(true)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .createAudioDeviceModule()
            audioDeviceModule = adm

            val options = PeerConnectionFactory.Options().apply {
                if (direct) {
                    networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_VPN or
                        PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK
                }
            }
            val builder = PeerConnectionFactory.builder()
                .setOptions(options)
                .setAudioDeviceModule(adm)
            if (video) {
                videoProbe = CodexRealtimeVideoProbe(videoProbeEnabled)
                videoProbe?.configure(builder)
            }
            val pcFactory = builder.createPeerConnectionFactory()
            factory = pcFactory

            val iceServers = listOf(
                PeerConnection.IceServer.builder(
                    listOf(
                        "stun:stun.l.google.com:19302",
                        "stun:stun.cloudflare.com:3478",
                    )
                ).createIceServer()
            )
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val observer = object : PeerConnection.Observer {
                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                    connectionState.set(newState)
                    if (newState == PeerConnection.PeerConnectionState.FAILED) {
                        reportLoss("实时语音网络通道已中断")
                    }
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                    iceState.set(newState)
                    if (newState == PeerConnection.IceConnectionState.FAILED) {
                        reportLoss("实时语音媒体通道（ICE）失败")
                    }
                }

                override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {
                    val track = receiver.track() as? AudioTrack ?: return
                    remoteAudioTrack = track
                    runCatching {
                        track.setVolume(remoteVolume)
                        track.setEnabled(routeController.hasAudioFocus && remoteVolume > 0.0)
                    }
                }

                override fun onSignalingChange(newState: PeerConnection.SignalingState) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) = Unit
                override fun onIceCandidate(candidate: IceCandidate) = Unit
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
                override fun onAddStream(stream: MediaStream) = Unit
                override fun onRemoveStream(stream: MediaStream) = Unit
                override fun onDataChannel(channel: DataChannel) = Unit
                override fun onRenegotiationNeeded() = Unit
            }

            val pc = pcFactory.createPeerConnection(rtcConfig, observer)
                ?: throw CodexRealtimeException.WebRtcFailure("无法初始化 WebRTC 连接")
            peer = pc

            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            }
            val source = pcFactory.createAudioSource(audioConstraints)
            audioSource = source
            val micTrack = pcFactory.createAudioTrack("amber-mic", source)
            micTrack.setEnabled(routeController.hasAudioFocus && !inputMuted)
            localAudioTrack = micTrack
            pc.addTrack(micTrack, listOf("amber-voice"))
            videoProbe?.attach(pcFactory, pc)

            val offerConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            }
            val offer = createOffer(pc, offerConstraints)
            setLocalDescription(pc, offer)

            val answerSdp = exchangeOffer(offer.description)
            val videoStatus = if (video) videoAnswerStatus(answerSdp) else null
            setRemoteDescription(pc, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))

            val deadline = System.currentTimeMillis() + connectTimeoutMs
            while (true) {
                val conn = connectionState.get()
                val ice = iceState.get()
                if (conn == PeerConnection.PeerConnectionState.CONNECTED ||
                    ice == PeerConnection.IceConnectionState.CONNECTED ||
                    ice == PeerConnection.IceConnectionState.COMPLETED
                ) {
                    break
                }
                if (conn == PeerConnection.PeerConnectionState.FAILED ||
                    ice == PeerConnection.IceConnectionState.FAILED
                ) {
                    throw CodexRealtimeException.WebRtcFailure("媒体路径握手失败（ICE $ice）")
                }
                if (System.currentTimeMillis() > deadline) {
                    throw CodexRealtimeException.WebRtcFailure("媒体路径建立超时（ICE $ice）")
                }
                delay(30L)
            }

            if (videoStatus == AnswerVideoStatus.ACCEPTED) {
                videoProbe?.start()
            }
            opened.set(true)
            onRouteChanged?.invoke(routeController.currentAudioRoute())
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override fun setInputMuted(muted: Boolean) {
        inputMuted = muted
        runCatching { localAudioTrack?.setEnabled(routeController.hasAudioFocus && !muted) }
    }

    override fun setRemoteVolume(value: Double) {
        remoteVolume = value.coerceIn(0.0, 1.0)
        runCatching {
            remoteAudioTrack?.setVolume(remoteVolume)
            remoteAudioTrack?.setEnabled(routeController.hasAudioFocus && remoteVolume > 0.0)
        }
    }

    override fun toggleSpeakerRoute() {
        routeController.toggleSpeakerRoute()
    }

    override fun currentAudioRoute(): VoiceAudioRoute = routeController.currentAudioRoute()

    override suspend fun pollAudioLevels(): CodexRealtimeAudioLevels {
        if (!routeController.hasAudioFocus) return CodexRealtimeAudioLevels()
        val pc = peer ?: return CodexRealtimeAudioLevels()
        val deferred = CompletableDeferred<CodexRealtimeAudioLevels>()
        pc.getStats { report ->
            var inputLevel = 0f
            var outputLevel = 0f
            var playbackFrames: VoicePlaybackFrames? = null
            for (stat in report.statsMap.values) {
                val kind = stat.members["kind"] as? String
                if (kind != "audio") continue
                val level = (stat.members["audioLevel"] as? Number)?.toFloat() ?: 0f
                val scaled = (level * 2.5f).coerceIn(0f, 1f)
                when (stat.type) {
                    "media-source" -> if (scaled > inputLevel) inputLevel = scaled
                    "inbound-rtp" -> {
                        outputLevel = maxOf(outputLevel, scaled)
                        val played = (stat.members["jitterBufferEmittedCount"] as? Number)?.toLong()
                        val received = (stat.members["totalSamplesReceived"] as? Number)?.toLong()
                        if (played != null && received != null) {
                            // Concealment synthesizes lost samples locally. They are not queued audio.
                            val concealed = (stat.members["concealedSamples"] as? Number)?.toLong() ?: 0L
                            playbackFrames = VoicePlaybackFrames(played, received - concealed)
                        }
                    }
                }
            }
            deferred.complete(CodexRealtimeAudioLevels(inputLevel, outputLevel, playbackFrames))
        }
        return deferred.await()
    }

    override fun close() {
        closing.set(true)
        opened.set(false)
        val probe = videoProbe
        videoProbe = null
        runCatching { probe?.stop() }
        remoteAudioTrack = null
        runCatching { localAudioTrack?.setEnabled(false) }
        runCatching { localAudioTrack?.dispose() }
        localAudioTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        runCatching { peer?.close() }
        runCatching { peer?.dispose() }
        peer = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { probe?.releaseEgl() }
        runCatching { audioDeviceModule?.release() }
        audioDeviceModule = null
        routeController.release()
    }

    private fun reportLoss(reason: String) {
        if (!opened.get()) return
        if (closing.compareAndSet(false, true)) {
            onConnectionLost?.invoke(reason)
        }
    }

    private suspend fun createOffer(
        pc: PeerConnection,
        constraints: MediaConstraints,
    ): SessionDescription {
        val deferred = CompletableDeferred<SessionDescription>()
        pc.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    deferred.complete(sdp)
                }

                override fun onCreateFailure(error: String?) {
                    deferred.completeExceptionally(
                        CodexRealtimeException.WebRtcFailure("本地 SDP Offer 生成失败：${error ?: "未知错误"}")
                    )
                }

                override fun onSetSuccess() = Unit
                override fun onSetFailure(error: String?) = Unit
            },
            constraints,
        )
        return deferred.await()
    }

    private suspend fun setLocalDescription(pc: PeerConnection, sdp: SessionDescription) {
        val deferred = CompletableDeferred<Unit>()
        pc.setLocalDescription(
            object : SdpObserver {
                override fun onSetSuccess() {
                    deferred.complete(Unit)
                }

                override fun onSetFailure(error: String?) {
                    deferred.completeExceptionally(
                        CodexRealtimeException.WebRtcFailure("本地 SDP 应用失败：${error ?: "未知错误"}")
                    )
                }

                override fun onCreateSuccess(sdp: SessionDescription?) = Unit
                override fun onCreateFailure(error: String?) = Unit
            },
            sdp,
        )
        deferred.await()
    }

    private suspend fun setRemoteDescription(pc: PeerConnection, sdp: SessionDescription) {
        val deferred = CompletableDeferred<Unit>()
        pc.setRemoteDescription(
            object : SdpObserver {
                override fun onSetSuccess() {
                    deferred.complete(Unit)
                }

                override fun onSetFailure(error: String?) {
                    val preview = escapedSdpPreview(sdp.description)
                    deferred.completeExceptionally(
                        CodexRealtimeException.WebRtcFailure(
                            "远端 Answer SDP 应用失败：${error ?: "未知错误"}（SDP 预览：$preview）"
                        )
                    )
                }

                override fun onCreateSuccess(sdp: SessionDescription?) = Unit
                override fun onCreateFailure(error: String?) = Unit
            },
            sdp,
        )
        deferred.await()
    }

    companion object {
        private val webrtcInitialized = AtomicBoolean(false)

        private fun ensureWebRtcInitialized(context: Context) {
            if (webrtcInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .createInitializationOptions()
                )
            }
        }

        fun escapedSdpPreview(sdp: String, maxLength: Int = 60): String = sdp
            .take(maxLength.coerceAtLeast(0))
            .replace("\\", "\\\\")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\t", "\\t")
    }
}

/**
 * Holds an in-flight main-brain delegation across a recoverable Realtime disconnect/reconnect
 * so the background task is neither orphaned nor lost and its outcome is delivered once reconnected.
 */
class CodexRealtimeDelegationCarryOver internal constructor(
    val itemId: String,
    internal val executor: CodexRealtimeDelegationExecutor,
    internal val outcome: CompletableDeferred<Result<CodexRealtimeDelegationOutcome>>,
) {
    @Volatile
    internal var executionJob: Job? = null

    @Volatile
    internal var onStatusUpdate: ((String?) -> Unit)? = null

    @Volatile
    internal var lastStatus: String? = null

    fun cancel() {
        onStatusUpdate = null
        executor.cancelActiveDelegation()
        executionJob?.cancel()
    }

    fun detach() {
        onStatusUpdate = null
        executor.detachActiveDelegation()
        executionJob?.cancel()
    }
}

/**
 * Scheme B full-duplex [VoiceCallTransport] connecting directly to ChatGPT subscription
 * Codex Realtime v3 (`gpt-live-1.2-codex`) over WebRTC + Sideband WebSocket, with automatic
 * direct-mode retry ignoring VPN/loopback adapters and live Amber main-brain delegation.
 */
class CodexRealtimeVoiceTransport(
    private val signalingClient: CodexRealtimeSignalingClient,
    private val peerEngine: CodexRealtimePeerConnectionEngine,
    private val delegationExecutor: CodexRealtimeDelegationExecutor,
    private val instructions: String,
    private val initialItems: List<CodexRealtimeInitialItem> = emptyList(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val shouldSuppressDelegation: () -> Boolean = { false },
    private val isAwaitingApproval: () -> Boolean = { false },
    private val onProbeNotice: ((String) -> Unit)? = null,
) : RealtimeDelegationTransport {
    override val transportName: String = "codex-realtime-v3-webrtc"
    override val handlesFullDuplexAudio: Boolean = true

    private var callbacks: VoiceCallTransportCallbacks? = null
    private var isStopped = false
    private var started = false
    private var connectionFailure: CodexRealtimeException.Disconnected? = null
    private val handledDelegationIds = mutableSetOf<String>()
    private val finishedTurnKeys = mutableSetOf<String>()
    private var activeDelegation: CodexRealtimeDelegationCarryOver? = null
    private var delegationDeliveryJob: Job? = null
    private var delegationNeedsSessionContext = false
    private var audioLevelPollJob: Job? = null
    private var userTranscriptInProgress = false
    private var assistantTranscriptInProgress = false
    private var audioLevels = CodexRealtimeAudioLevels()
    override val playbackFrames get() = audioLevels.playbackFrames.takeUnless { playbackInterrupted }
    override val isAssistantOutputActive: Boolean
        get() = assistantTranscriptInProgress || audioLevels.outputLevel > 0.04f
    private val busySpeaking: Boolean
        get() = userTranscriptInProgress || isAssistantOutputActive || audioLevels.inputLevel > 0.18f
    private val milestoneThrottler = VoiceMilestoneThrottler()

    override fun attach(callbacks: VoiceCallTransportCallbacks) {
        this.callbacks = callbacks
    }

    override suspend fun start() {
        isStopped = false
        started = false
        connectionFailure = null
        handledDelegationIds.clear()
        finishedTurnKeys.clear()

        peerEngine.onRouteChanged = { route ->
            scope.launch { callbacks?.onAudioRouteChanged?.invoke(route) }
        }
        peerEngine.onConnectionLost = { reason ->
            scope.launch { handleUnexpectedDisconnect(reason, reason != FOCUS_LOST && VoiceCallReconnectPolicy.isRecoverable(reason)) }
        }

        try {
            connectAttempt(direct = false)
        } catch (e: CancellationException) {
            stop()
            throw e
        } catch (e: CodexRealtimeException) {
            if (e.shouldRetryDirectWebRtc && !isStopped) {
                callbacks?.onStatusChanged("正在切换直连通道重试…", false)
                signalingClient.disconnectSideband(sendCloseFrame = false)
                peerEngine.close()
                try {
                    connectAttempt(direct = true)
                } catch (retryError: Throwable) {
                    stop()
                    throw retryError
                }
            } else {
                stop()
                throw e
            }
        } catch (e: Throwable) {
            stop()
            throw e
        }

        started = true
        callbacks?.onStatusChanged(null, false)
        callbacks?.onAudioRouteChanged?.invoke(peerEngine.currentAudioRoute())
        startAudioLevelPolling()
    }

    override suspend fun submitUserUtterance(text: String) {
        val trimmed = text.trim()
        if (isStopped || trimmed.isEmpty()) return
        signalingClient.sendSessionContextAppend(trimmed)
    }

    override suspend fun injectContext(
        text: String,
        channel: CodexRealtimeContextAppendChannel?,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        check(!isStopped) { "Codex Realtime transport stopped" }
        signalingClient.sendSessionContextAppend(trimmed, channel = channel)
    }

    override fun setInputMuted(muted: Boolean) {
        peerEngine.setInputMuted(muted)
    }

    private var playbackInterrupted = false
    private var requestedVolume = 1.0

    override fun setRemoteVolume(value: Double) {
        requestedVolume = value
        if (!playbackInterrupted) peerEngine.setRemoteVolume(value)
    }

    override fun interruptPlayback() {
        playbackInterrupted = true
        peerEngine.setRemoteVolume(0.0)
    }

    private fun resumePlayback() {
        if (!playbackInterrupted) return
        playbackInterrupted = false
        peerEngine.setRemoteVolume(requestedVolume)
    }

    override fun toggleSpeakerRoute() {
        peerEngine.toggleSpeakerRoute()
    }

    override fun cancelCurrentTurn() {
        val cancelled = activeDelegation
        activeDelegation = null
        delegationDeliveryJob?.cancel()
        delegationDeliveryJob = null
        delegationNeedsSessionContext = false
        if (cancelled != null) {
            cancelled.cancel()
            callbacks?.onDelegationFinished?.invoke(cancelled.itemId, false)
        } else {
            delegationExecutor.cancelActiveDelegation()
        }
        callbacks?.onStatusChanged(null, false)
        if (!isStopped && cancelled != null) {
            callbacks?.onRealtimePhaseChanged?.invoke(VoiceCallPhase.LISTENING)
        }
    }

    /**
     * Hands ownership of any in-flight delegation out of this disconnected transport so a freshly
     * reconnected [CodexRealtimeVoiceTransport] can continue observing and delivering its result.
     */
    override fun takeDelegationForReconnect(): CodexRealtimeDelegationCarryOver? {
        val carried = activeDelegation ?: return null
        activeDelegation = null
        delegationDeliveryJob?.cancel()
        delegationDeliveryJob = null
        delegationNeedsSessionContext = false
        carried.onStatusUpdate = null
        return carried
    }

    /**
     * Adopts an in-flight or buffered delegation carried across a reconnect and delivers its
     * outcome via `session.context.append(channel = speakable)` once ready.
     */
    override fun adoptDelegationFromReconnect(carryOver: CodexRealtimeDelegationCarryOver) {
        if (isStopped) {
            carryOver.cancel()
            return
        }
        activeDelegation?.cancel()
        delegationDeliveryJob?.cancel()
        activeDelegation = carryOver
        handledDelegationIds.add(carryOver.itemId)
        delegationNeedsSessionContext = true
        milestoneThrottler.reset()
        bindDelegationStatusForwarding(carryOver)
        Log.i(TAG, "Adopted carried-over delegation itemId=${carryOver.itemId} completed=${carryOver.outcome.isCompleted}")
        callbacks?.onStatusChanged(carryOver.lastStatus ?: "正在由 Amber 主脑处理任务…", true)
        callbacks?.onRealtimePhaseChanged?.invoke(VoiceCallPhase.ACTING)
        startDelegationDelivery(carryOver)
    }

    override fun stop(cancelMainBrainTurn: Boolean) {
        if (isStopped) {
            // If suspended for reconnect and caller later aborts without adopting carry-over,
            // clean up the preserved delegation so local slots never leak.
            val leftover = activeDelegation
            activeDelegation = null
            delegationDeliveryJob?.cancel()
            delegationDeliveryJob = null
            delegationNeedsSessionContext = false
            if (leftover != null) {
                if (cancelMainBrainTurn) leftover.cancel() else leftover.detach()
            }
            return
        }
        isStopped = true
        audioLevelPollJob?.cancel()
        audioLevelPollJob = null
        if (cancelMainBrainTurn) cancelCurrentTurn()
        else {
            val existing = activeDelegation
            activeDelegation = null
            delegationDeliveryJob?.cancel()
            delegationDeliveryJob = null
            delegationNeedsSessionContext = false
            if (existing != null) existing.detach() else delegationExecutor.detachActiveDelegation()
        }
        teardownTransportChannels()
        callbacks = null
    }

    private fun suspendForReconnect() {
        if (isStopped) return
        isStopped = true
        audioLevelPollJob?.cancel()
        audioLevelPollJob = null
        delegationDeliveryJob?.cancel()
        delegationDeliveryJob = null
        activeDelegation?.onStatusUpdate = null
        teardownTransportChannels()
        callbacks = null
    }

    private fun teardownTransportChannels() {
        peerEngine.onConnectionLost = null
        peerEngine.onRouteChanged = null
        peerEngine.close()
        val client = signalingClient
        CoroutineScope(Dispatchers.IO).launch {
            client.closeGracefully()
        }
    }

    private suspend fun connectAttempt(direct: Boolean) {
        var createdCall: CodexRealtimeCallCreationResult? = null
        var accepted = false
        peerEngine.connect(direct = direct) { offerSdp ->
            val offeredVideo = onProbeNotice != null && offerSdp.lineSequence().any { it.startsWith("m=video ") }
            val result = signalingClient.createCall(
                offerSdp = offerSdp,
                instructions = instructions,
                initialItems = initialItems,
            )
            if (onProbeNotice != null) {
                val answer = inspectAnswerSdpVideoStatus(result.answerSdp)
                accepted = offeredVideo && answer.status == AnswerVideoStatus.ACCEPTED
                Log.i(VIDEO_TAG, "negotiatedModel=${result.model} offerHasVideo=$offeredVideo " +
                    "answerVideoStatus=${answer.status} port=${answer.port} direction=${answer.direction} " +
                    "codecs=${answer.codecs} fallbackToAudioOnly=${!accepted}")
            }
            createdCall = result
            result.answerSdp
        }
        connectionFailure?.let { throw it }
        if (isStopped) throw CancellationException()
        val call = createdCall ?: throw CodexRealtimeException.InvalidAnswerSdp()

        signalingClient.attachSideband(
            callId = call.callId,
            sessionId = call.sessionId,
            credentials = call.credentials,
            onEvent = { event ->
                scope.launch { handleServerEvent(event) }
            },
            onDisconnect = { reason ->
                scope.launch { handleUnexpectedDisconnect(reason, reason != FOCUS_LOST && VoiceCallReconnectPolicy.isRecoverable(reason)) }
            },
        )
        connectionFailure?.let { throw it }
        if (isStopped) {
            signalingClient.closeGracefully()
            throw CancellationException()
        }
        onProbeNotice?.let { notice ->
            val status = if (accepted) "已协商视频" else "未协商视频，已回退纯语音"
            notice("看屏探针：$status（${call.model}）")
        }
    }

    private fun handleServerEvent(event: CodexRealtimeServerEvent) {
        if (isStopped) return
        when (event) {
            is CodexRealtimeServerEvent.SessionStarted,
            is CodexRealtimeServerEvent.SessionUpdated -> {
                if (activeDelegation == null) {
                    callbacks?.onStatusChanged(null, false)
                    callbacks?.onRealtimePhaseChanged?.invoke(VoiceCallPhase.LISTENING)
                }
            }
            is CodexRealtimeServerEvent.InputTranscriptAdded -> {
                resumePlayback()
                if (event.text.isNotEmpty()) {
                    userTranscriptInProgress = true
                    callbacks?.onUserTranscriptDelta?.invoke(event.text)
                }
            }
            is CodexRealtimeServerEvent.OutputTranscriptAdded -> {
                if (playbackInterrupted) return
                if (event.text.isNotEmpty()) {
                    assistantTranscriptInProgress = true
                    callbacks?.onAssistantTextDelta?.invoke(event.text)
                }
            }
            is CodexRealtimeServerEvent.TurnDone -> {
                val dedupId = event.itemId?.trim()?.takeIf { it.isNotEmpty() }
                if (dedupId != null && !finishedTurnKeys.add("${event.role.name}:$dedupId")) {
                    return
                }
                val trimmed = event.transcript.trim()
                when (event.role) {
                    CodexRealtimeServerEvent.TurnRole.USER -> {
                        userTranscriptInProgress = false
                        callbacks?.onUserTurnCompleted?.invoke(trimmed)
                    }
                    CodexRealtimeServerEvent.TurnRole.ASSISTANT -> {
                        assistantTranscriptInProgress = false
                        callbacks?.onAssistantTranscriptCompleted?.invoke(trimmed)
                        callbacks?.onAssistantTurnCompleted?.invoke()
                        resumePlayback()
                        callbacks?.onRealtimeOutputFinished?.invoke()
                    }
                    CodexRealtimeServerEvent.TurnRole.UNKNOWN -> Unit
                }
            }
            CodexRealtimeServerEvent.ResponseDone -> {
                assistantTranscriptInProgress = false
                resumePlayback()
                callbacks?.onRealtimeOutputFinished?.invoke()
            }
            is CodexRealtimeServerEvent.DelegationCreated -> {
                if (event.target == "client") {
                    handleDelegationCreated(event.itemId, event.prompt)
                }
            }
            is CodexRealtimeServerEvent.Error -> {
                val localized = CodexRealtimeErrorLocalizer.localizeServerError(event.code, event.message)
                val normalizedCode = event.code?.trim()?.lowercase().orEmpty()
                val loweredMessage = event.message.trim().lowercase()
                val isUnrecoverableAccountError = normalizedCode.contains("auth") ||
                    !VoiceCallReconnectPolicy.isRecoverable("$normalizedCode $loweredMessage")
                if (isUnrecoverableAccountError) {
                    handleUnexpectedDisconnect(localized, recoverable = false)
                    return
                }
                val isSessionDropped = normalizedCode.contains("session_expired") ||
                    normalizedCode.contains("session_closed") ||
                    normalizedCode.contains("session_not_found") ||
                    (loweredMessage.contains("session") && (
                        loweredMessage.contains("expired") ||
                            loweredMessage.contains("closed") ||
                            loweredMessage.contains("not found")
                        ))
                if (isSessionDropped) {
                    handleUnexpectedDisconnect("语音会话已断开")
                    return
                }
                assistantTranscriptInProgress = false
                callbacks?.onAssistantTurnFailed?.invoke(localized)
            }
            is CodexRealtimeServerEvent.Unknown -> Unit
        }
    }

    private fun handleDelegationCreated(itemId: String, prompt: String) {
        val trimmedPrompt = prompt.trim()
        if (trimmedPrompt.isEmpty() || !handledDelegationIds.add(itemId)) return

        val command = trimmedPrompt.takeWhile { !it.isWhitespace() }
        val control = if (command in app.amber.feature.tools.VOICE_COMPANION_TOOLS) {
            command + " " + trimmedPrompt.drop(command.length).trimStart().ifEmpty { "{}" }
        } else CodexRealtimePromptBuilder.localVoiceControlAction(trimmedPrompt)
        if (control != null) {
            val result = delegationExecutor.executeVoiceControl(control)
            if (result != null) {
                if (control != "end") scope.launch { respondToDelegation(itemId, result) }
                return
            }
        }

        val awaiting = isAwaitingApproval()
        if (awaiting || shouldSuppressDelegation()) {
            Log.i(TAG, "Suppressed delegation itemId=$itemId awaitingApproval=$awaiting")
            val reply = if (awaiting) {
                "当前操作需要用户确认。客户端会负责提示和处理确认，请勿重复询问、执行或播报。"
            } else {
                "这句已由客户端处理，请勿重复执行或重复播报。"
            }
            scope.launch {
                respondToDelegation(itemId, reply, channel = CodexRealtimeContextAppendChannel.COMMENTARY)
            }
            return
        }

        val currentDelegation = activeDelegation
        if (currentDelegation == null || control != null) {
            launchPrimaryDelegation(itemId, trimmedPrompt)
            return
        }

        when (VoiceActiveDelegationRouter.classify(trimmedPrompt, hasActiveDelegation = true)) {
            ActiveDelegationIntent.CANCEL -> scope.launch {
                val stopped = runCatching { currentDelegation.executor.confirmActiveDelegationStop() }.getOrDefault(false)
                if (isStopped) return@launch
                if (stopped && activeDelegation === currentDelegation) {
                    cancelCurrentTurn()
                    respondToDelegation(itemId, "已提交停止后台任务的请求。")
                } else {
                    respondToDelegation(itemId, "这次未确认后台任务已停止，请以对话里的任务状态为准。")
                }
            }
            ActiveDelegationIntent.CHITCHAT -> scope.launch {
                respondToDelegation(itemId, "后台任务仍在继续处理，请自然陪用户继续聊，完成后我会自动同步结果。")
            }
            ActiveDelegationIntent.STEER -> scope.launch {
                if (isStopped) return@launch
                val steered = activeDelegation === currentDelegation &&
                    runCatching { currentDelegation.executor.steerActiveDelegation(trimmedPrompt) }.getOrDefault(false)
                if (isStopped) return@launch
                if (steered) {
                    if (activeDelegation === currentDelegation) {
                        callbacks?.onStatusChanged("已向在途任务同步新要求…", true)
                    }
                    respondToDelegation(itemId, "已将新的纠偏或补充要求同步给正在执行的后台任务，会保留前序上下文继续处理。")
                } else if (activeDelegation == null) {
                    launchPrimaryDelegation(itemId, trimmedPrompt)
                } else {
                    respondToDelegation(itemId, "当前任务暂时收不到追加要求，会继续运行。请稍后再补充。")
                }
            }
        }
    }

    private suspend fun respondToDelegation(
        itemId: String,
        text: String,
        channel: CodexRealtimeContextAppendChannel? = null,
    ) {
        if (isStopped) return
        try {
            signalingClient.sendDelegationContextAppend(itemId, text, channel = channel)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The sideband disconnect observer handles call recovery.
        }
    }

    private fun launchPrimaryDelegation(itemId: String, trimmedPrompt: String) {
        val previous = activeDelegation
        delegationDeliveryJob?.cancel()
        delegationDeliveryJob = null
        activeDelegation = null
        delegationNeedsSessionContext = false
        if (previous != null) {
            previous.cancel()
            callbacks?.onDelegationFinished?.invoke(previous.itemId, false)
        } else {
            delegationExecutor.cancelActiveDelegation()
        }
        milestoneThrottler.reset()

        Log.i(TAG, "Launching primary delegation itemId=$itemId")
        callbacks?.onDelegationStarted?.invoke(itemId)
        callbacks?.onStatusChanged("正在由 Amber 主脑处理任务…", true)
        callbacks?.onRealtimePhaseChanged?.invoke(VoiceCallPhase.ACTING)

        val carryOver = CodexRealtimeDelegationCarryOver(
            itemId = itemId,
            executor = delegationExecutor,
            outcome = CompletableDeferred(),
        )
        activeDelegation = carryOver
        bindDelegationStatusForwarding(carryOver)
        carryOver.executionJob = scope.launch {
            try {
                val outcome = delegationExecutor.executeDelegationWithOutcome(itemId, trimmedPrompt) { status ->
                    carryOver.lastStatus = status
                    carryOver.onStatusUpdate?.invoke(status)
                }
                carryOver.outcome.complete(Result.success(outcome))
            } catch (e: CancellationException) {
                if (isActive) {
                    carryOver.outcome.complete(Result.failure(e))
                } else {
                    carryOver.outcome.cancel(e)
                }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Delegation execution failed itemId=$itemId error=${e::class.simpleName}")
                carryOver.outcome.complete(Result.failure(e))
            }
        }
        startDelegationDelivery(carryOver)
    }

    private fun bindDelegationStatusForwarding(carryOver: CodexRealtimeDelegationCarryOver) {
        val itemId = carryOver.itemId
        carryOver.onStatusUpdate = { status ->
            if (!isStopped && activeDelegation === carryOver) {
                callbacks?.onStatusChanged(status ?: "正在由 Amber 主脑处理任务…", true)
                val milestone = milestoneThrottler.offer(
                    rawStatus = status,
                    isUserOrAssistantBusySpeaking = busySpeaking,
                )
                if (milestone != null) {
                    scope.launch milestone@{
                        if (isStopped || activeDelegation !== carryOver || busySpeaking) return@milestone
                        runCatching {
                            signalingClient.sendSessionContextAppend(
                                text = "【后台进展轻播报】$milestone（请用极简一句自然轻声同步进度，不要打断用户）",
                                channel = CodexRealtimeContextAppendChannel.COMMENTARY,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun startDelegationDelivery(carryOver: CodexRealtimeDelegationCarryOver) {
        delegationDeliveryJob?.cancel()
        delegationDeliveryJob = scope.launch {
            val result = carryOver.outcome.await()
            if (isStopped || activeDelegation !== carryOver) return@launch
            finishDelegation(carryOver, result)
        }
    }

    private suspend fun finishDelegation(
        carryOver: CodexRealtimeDelegationCarryOver,
        result: Result<CodexRealtimeDelegationOutcome>,
    ) {
        val itemId = carryOver.itemId
        val (text, visibleReply) = result.fold(
            onSuccess = { outcome ->
                outcome.text.trim().ifEmpty { "主脑已完成执行，但没有返回额外文本。" } to outcome.producedVisibleTimelineReply
            },
            onFailure = { error ->
                val reason = CodexRealtimeErrorLocalizer.localizeServerError(null, error.message)
                "后台任务未能完成：$reason" to false
            },
        )

        // OkHttp enqueues WebSocket sends. Keep enqueue and callback ordering on the
        // event dispatcher so incoming summary audio cannot overtake local completion.
        val delivered = try {
            if (delegationNeedsSessionContext) {
                signalingClient.sendSessionContextAppend(
                    text = "【重连前的后台任务结果，请简短告知用户】\n$text",
                    channel = CodexRealtimeContextAppendChannel.SPEAKABLE,
                )
            } else {
                signalingClient.sendDelegationContextAppend(itemId, text)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStopped || activeDelegation !== carryOver) return
            if (VoiceCallReconnectPolicy.isRecoverable(e)) {
                Log.w(TAG, "Recoverable send failure delivering delegation itemId=$itemId; triggering reconnect")
                handleUnexpectedDisconnect("实时语音控制通道已断开。", recoverable = true)
                return
            }
            callbacks?.onAssistantTurnFailed?.invoke(CodexRealtimeErrorLocalizer.localizeServerError(null, e.message))
            false
        }
        if (isStopped || activeDelegation !== carryOver) return
        Log.i(TAG, "Finished delegation itemId=$itemId delivered=$delivered viaSessionContext=$delegationNeedsSessionContext")
        carryOver.onStatusUpdate = null
        activeDelegation = null
        delegationDeliveryJob = null
        delegationNeedsSessionContext = false
        callbacks?.onDelegationFinished?.invoke(itemId, delivered && visibleReply)
        callbacks?.onStatusChanged(null, false)
        callbacks?.onRealtimePhaseChanged?.invoke(VoiceCallPhase.LISTENING)
    }

    private fun handleUnexpectedDisconnect(reason: String, recoverable: Boolean = VoiceCallReconnectPolicy.isRecoverable(reason)) {
        if (isStopped || connectionFailure != null) return
        val failure = CodexRealtimeException.Disconnected(reason, recoverable)
        connectionFailure = failure
        if (!started) return
        val cb = callbacks
        if (recoverable) {
            suspendForReconnect()
        } else {
            stop(cancelMainBrainTurn = true)
        }
        cb?.onConnectionClosed?.invoke(failure)
    }

    companion object {
        private const val TAG = "AmberVoiceTransport"
    }

    private fun startAudioLevelPolling() {
        audioLevelPollJob?.cancel()
        audioLevelPollJob = scope.launch {
            while (isActive && !isStopped) {
                val levels = runCatching { peerEngine.pollAudioLevels() }
                    .getOrDefault(CodexRealtimeAudioLevels())
                audioLevels = if (playbackInterrupted) levels.copy(outputLevel = 0f) else levels
                callbacks?.onAudioLevelsChanged?.invoke(audioLevels.inputLevel, audioLevels.outputLevel)
                delay(120L)
            }
        }
    }
}
