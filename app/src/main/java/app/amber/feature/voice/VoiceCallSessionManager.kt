package app.amber.feature.voice

import android.content.Context
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexOAuthClient
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.stripAssistantBubbleSplitMarkers
import app.amber.core.model.toMessageNode
import app.amber.core.service.ChatService
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.prompts.AgentSoulStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import kotlin.uuid.Uuid

data class VoiceCallUiState(
    val conversationId: Uuid? = null,
    val phase: VoiceCallPhase = VoiceCallPhase.IDLE,
    val presentationMode: VoiceCallPresentationMode = VoiceCallPresentationMode.INLINE_TALK_BAR,
    val isMuted: Boolean = false,
    val audioRoute: VoiceAudioRoute = VoiceAudioRoute.SPEAKER,
    val interruptMode: VoiceCallInterruptMode = VoiceCallInterruptMode.AUTO,
    val callEngineMode: VoiceCallEngineMode = VoiceCallEngineMode.CASCADED,
    val isRealtimeFullDuplex: Boolean = false,
    val isPushToTalkActive: Boolean = false,
    val showLiveTranscript: Boolean = true,
    val agentName: String = "Amber",
    val executionTargetLabel: String = "全能",
    val durationSeconds: Int = 0,
    val inputLevel: Float = 0f,
    val outputLevel: Float = 0f,
    val liveUserTranscript: String = "",
    val liveAgentCaption: String = "",
    val activeStatusLine: String? = null,
    val fallbackNotice: String? = null,
    val errorMessage: String? = null,
    val requiresSettingsRedirect: Boolean = false,
)

/**
 * Cascaded [VoiceCallTransport] wired directly into Android's live [ChatService]
 * (and optional Cloud/Mac [MacGatewayRepository] target).
 */
class CascadedVoiceCallTransport(
    private val conversationId: Uuid,
    private val chatService: ChatService,
    private val macGatewayRepository: MacGatewayRepository,
    private val dialogueRole: GatewayEndpointRole?,
    private val dialogueGeneration: Long?,
    private val scope: CoroutineScope,
) : VoiceCallTransport {
    override val transportName: String = "cascaded-amber-agent"
    override val handlesFullDuplexAudio: Boolean = false

    private var callbacks: VoiceCallTransportCallbacks? = null
    private var observeJob: Job? = null
    private var statusJob: Job? = null
    private var trackedAssistantMessageId: Uuid? = null
    private var deliveredCharCount = 0
    private var baselineNodeCount = 0
    private var isTurnActive = false

    override fun attach(callbacks: VoiceCallTransportCallbacks) {
        this.callbacks = callbacks
    }

    override suspend fun submitUserUtterance(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        cancelCurrentTurn()
        isTurnActive = true
        trackedAssistantMessageId = null
        deliveredCharCount = 0

        val currentConv = chatService.getConversationFlow(conversationId).value
        baselineNodeCount = currentConv.messageNodes.size

        if (dialogueRole != null) {
            submitRemoteUtterance(trimmed, dialogueRole)
            return
        }

        val accepted = chatService.sendMessage(
            conversationId = conversationId,
            content = listOf(UIMessagePart.Text(trimmed)),
            answer = true,
        )
        if (!accepted) {
            isTurnActive = false
            callbacks?.onAssistantTurnFailed("当前对话暂时无法发送语音消息，请检查模型配置。")
            return
        }
        observeLocalTimeline()
    }

    override fun cancelCurrentTurn() {
        val wasActive = isTurnActive
        isTurnActive = false
        observeJob?.cancel()
        observeJob = null
        statusJob?.cancel()
        statusJob = null
        trackedAssistantMessageId = null
        deliveredCharCount = 0
        if (wasActive && dialogueRole == null) {
            scope.launch {
                runCatching { chatService.stopGeneration(conversationId) }
            }
        }
    }

    override fun stop() {
        cancelCurrentTurn()
        callbacks = null
    }

    private fun observeLocalTimeline() {
        val convFlow = chatService.getConversationFlow(conversationId)
        val jobFlow = chatService.getGenerationJobStateFlow(conversationId)
        val statusFlow = chatService.getProcessingStatusFlow(conversationId)
        val livingFlow = chatService.getLivingStatusFlow(conversationId)

        observeJob = scope.launch {
            var sawGenerationActive = jobFlow.value != null
            launch {
                convFlow.collect { conv ->
                    if (!isTurnActive) return@collect
                    val nodes = conv.messageNodes
                    val assistantMsg = if (trackedAssistantMessageId != null) {
                        nodes.lastOrNull { it.currentMessage.id == trackedAssistantMessageId }?.currentMessage
                    } else if (nodes.size > baselineNodeCount) {
                        nodes.drop(baselineNodeCount)
                            .lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }
                            ?.currentMessage
                    } else {
                        null
                    }
                    if (assistantMsg != null) {
                        if (trackedAssistantMessageId != assistantMsg.id) {
                            trackedAssistantMessageId = assistantMsg.id
                            deliveredCharCount = 0
                        }
                        val fullText = assistantMsg.parts
                            .filterIsInstance<UIMessagePart.Text>()
                            .joinToString("\n") { it.text }
                        if (fullText.length > deliveredCharCount) {
                            val delta = fullText.substring(deliveredCharCount)
                            deliveredCharCount = fullText.length
                            if (delta.isNotEmpty()) {
                                callbacks?.onAssistantTextDelta(delta)
                            }
                        }
                    }
                }
            }

            launch {
                jobFlow.collect { activeJob ->
                    if (!isTurnActive) return@collect
                    if (activeJob != null) {
                        sawGenerationActive = true
                    } else if (sawGenerationActive) {
                        isTurnActive = false
                        statusJob?.cancel()
                        statusJob = null
                        callbacks?.onStatusChanged(null, false)
                        callbacks?.onAssistantTurnCompleted()
                        observeJob?.cancel()
                    }
                }
            }
        }

        statusJob = scope.launch {
            while (isActive && isTurnActive) {
                val proc = statusFlow.value?.trim()?.takeIf { it.isNotEmpty() }
                val living = livingFlow.value?.trim()?.takeIf { it.isNotEmpty() }
                val status = proc ?: living
                val isActing = proc != null && (proc.contains("工具") || proc.contains("搜索") || proc.contains("执行"))
                callbacks?.onStatusChanged(status, isActing)
                delay(1_500L)
            }
        }
    }

    private suspend fun submitRemoteUtterance(text: String, role: GatewayEndpointRole) {
        val slot = macGatewayRepository.slot(role)
        val roleLabel = if (role == GatewayEndpointRole.MAC) "Mac" else "云端"
        callbacks?.onStatusChanged("正在转交 $roleLabel 处理…", true)
        try {
            slot.sendCloudMessage(
                conversationId = conversationId.toString(),
                text = "（语音通话）$text",
                expectedConnectionGeneration = dialogueGeneration,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            isTurnActive = false
            callbacks?.onStatusChanged(null, false)
            callbacks?.onAssistantTurnFailed(e.message ?: "转交 $roleLabel 失败")
            return
        }

        val convFlow = chatService.getConversationFlow(conversationId)
        observeJob = scope.launch {
            val deadline = System.currentTimeMillis() + 90_000L
            while (isActive && isTurnActive && System.currentTimeMillis() < deadline) {
                val nodes = convFlow.value.messageNodes
                if (nodes.size > baselineNodeCount) {
                    val reply = nodes.drop(baselineNodeCount)
                        .lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }
                        ?.currentMessage
                    if (reply != null) {
                        val fullText = reply.parts
                            .filterIsInstance<UIMessagePart.Text>()
                            .joinToString("\n") { it.text }
                            .let { stripAssistantBubbleSplitMarkers(it).trim() }
                        if (fullText.isNotEmpty()) {
                            isTurnActive = false
                            callbacks?.onStatusChanged(null, false)
                            callbacks?.onAssistantTextDelta(fullText)
                            callbacks?.onAssistantTurnCompleted()
                            return@launch
                        }
                    }
                }
                delay(600L)
            }
            if (isTurnActive) {
                isTurnActive = false
                callbacks?.onStatusChanged(null, false)
                callbacks?.onAssistantTurnFailed("远端回复超时，完整结果稍后会同步到聊天记录。")
            }
        }
    }
}

/**
 * Bridges Codex Realtime `delegation.created` back into Amber Android's live main brain
 * ([ChatService] / [MacGatewayRepository]) by reusing [CascadedVoiceCallTransport].
 */
class AmberMainBrainDelegationExecutor(
    conversationId: Uuid,
    chatService: ChatService,
    macGatewayRepository: MacGatewayRepository,
    dialogueRole: GatewayEndpointRole?,
    dialogueGeneration: Long?,
    scope: CoroutineScope,
) : CodexRealtimeDelegationExecutor {
    private val cascaded = CascadedVoiceCallTransport(
        conversationId = conversationId,
        chatService = chatService,
        macGatewayRepository = macGatewayRepository,
        dialogueRole = dialogueRole,
        dialogueGeneration = dialogueGeneration,
        scope = scope,
    )
    private var activeDeferred: CompletableDeferred<String>? = null
    private val accumulated = StringBuilder()

    override suspend fun executeDelegation(
        prompt: String,
        onStatus: (String?) -> Unit,
    ): String {
        cancelActiveDelegation()
        accumulated.clear()
        val deferred = CompletableDeferred<String>()
        activeDeferred = deferred

        cascaded.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = { delta -> accumulated.append(delta) },
                onAssistantTurnCompleted = {
                    val clean = stripAssistantBubbleSplitMarkers(accumulated.toString()).trim()
                    deferred.complete(clean.ifEmpty { "已完成处理。" })
                },
                onAssistantTurnFailed = { message ->
                    deferred.completeExceptionally(CodexRealtimeException.ServerError("delegation_failed", message))
                },
                onStatusChanged = { line, _ -> onStatus(line) },
            )
        )

        try {
            cascaded.submitUserUtterance(prompt)
            return deferred.await()
        } catch (e: CancellationException) {
            cascaded.cancelCurrentTurn()
            throw e
        } finally {
            if (activeDeferred === deferred) activeDeferred = null
        }
    }

    override fun cancelActiveDelegation() {
        cascaded.cancelCurrentTurn()
        activeDeferred?.cancel()
        activeDeferred = null
    }
}

/**
 * Process-scoped full-duplex voice call orchestrator supporting:
 * - Cascaded mode (Android SpeechRecognizer + Amber agent pipeline + streaming [AmberTtsPlayer])
 * - Scheme B (native Kotlin Codex Realtime v3 + WebRTC audio PeerConnection + main-brain delegation)
 */
class VoiceCallSessionManager(
    context: Context,
    private val okHttpClient: OkHttpClient,
    private val settingsStore: SettingsAggregator,
    private val voiceSettingsStore: VoiceSettingsStore,
    private val ttsPlayer: AmberTtsPlayer,
    private val chatService: ChatService,
    private val macGatewayRepository: MacGatewayRepository,
    private val agentSoulStore: AgentSoulStore,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(VoiceCallUiState())
    val uiState: StateFlow<VoiceCallUiState> = _uiState.asStateFlow()

    private var activeTransport: VoiceCallTransport? = null
    private var speechRecognizer: AndroidSpeechRecognizerService? = null
    private var cascadedRouteController: VoiceAudioRouteController? = null
    private var timerJob: Job? = null
    private var endpointJob: Job? = null
    private var interruptedBannerJob: Job? = null
    private var ttsStateMirrorJob: Job? = null
    private var activeConversationId: Uuid? = null
    private var lastStartParams: StartCallParams? = null
    private var speechStartTimestampMs: Long = 0L
    private val realtimeUserBuffer = StringBuilder()
    private val realtimeAssistantBuffer = StringBuilder()

    private data class StartCallParams(
        val conversationId: Uuid,
        val dialogueRole: GatewayEndpointRole?,
        val dialogueGeneration: Long?,
    )

    fun startCall(
        conversationId: Uuid,
        dialogueRole: GatewayEndpointRole? = null,
        dialogueGeneration: Long? = null,
    ) {
        if (_uiState.value.phase.isActive) return
        lastStartParams = StartCallParams(conversationId, dialogueRole, dialogueGeneration)
        val voiceSettings = voiceSettingsStore.current
        val soulState = agentSoulStore.state.value
        val agentName = soulState.displayName.trim().ifEmpty { "Amber" }

        val useCodexRealtime = voiceSettings.callEngineMode == VoiceCallEngineMode.CODEX_REALTIME
        val targetLabel = buildTargetLabel(useCodexRealtime, dialogueRole)

        cleanupResources()
        activeConversationId = conversationId
        VoiceCallRuntimeRegistry.activate(conversationId.toString())

        _uiState.value = VoiceCallUiState(
            conversationId = conversationId,
            phase = VoiceCallPhase.CONNECTING,
            presentationMode = VoiceCallPresentationMode.INLINE_TALK_BAR,
            isMuted = false,
            audioRoute = VoiceAudioRoute.SPEAKER,
            interruptMode = voiceSettings.callInterruptMode,
            callEngineMode = voiceSettings.callEngineMode,
            isRealtimeFullDuplex = useCodexRealtime,
            isPushToTalkActive = false,
            showLiveTranscript = voiceSettings.showLiveTranscriptInCall,
            agentName = agentName,
            executionTargetLabel = targetLabel,
        )

        if (useCodexRealtime) {
            startCodexRealtimeCall(conversationId, dialogueRole, dialogueGeneration, agentName, soulState.soulMarkdown)
        } else {
            startCascadedCall(conversationId, dialogueRole, dialogueGeneration)
        }
    }

    fun retryLastCall() {
        val params = lastStartParams ?: return
        startCall(params.conversationId, params.dialogueRole, params.dialogueGeneration)
    }

    fun failWithPermissionError(message: String, requiresSettings: Boolean) {
        cleanupResources()
        _uiState.update {
            it.copy(
                phase = VoiceCallPhase.FAILED,
                errorMessage = message,
                requiresSettingsRedirect = requiresSettings,
            )
        }
    }

    fun dismissFailedState() {
        if (_uiState.value.phase == VoiceCallPhase.FAILED) {
            _uiState.value = VoiceCallUiState()
        }
    }

    fun setPresentationMode(mode: VoiceCallPresentationMode) {
        _uiState.update { it.copy(presentationMode = mode) }
    }

    fun toggleMute() {
        val nextMuted = !_uiState.value.isMuted
        _uiState.update { it.copy(isMuted = nextMuted) }
        val transport = activeTransport
        if (transport?.handlesFullDuplexAudio == true) {
            transport.setInputMuted(nextMuted)
        } else {
            if (nextMuted) {
                speechRecognizer?.pauseListening()
            } else if (_uiState.value.phase.acceptsUserSpeech) {
                speechRecognizer?.resumeListening()
            }
        }
    }

    fun toggleSpeakerRoute() {
        val transport = activeTransport
        if (transport?.handlesFullDuplexAudio == true) {
            transport.toggleSpeakerRoute()
        } else {
            val route = cascadedRouteController?.toggleSpeakerRoute() ?: return
            _uiState.update { it.copy(audioRoute = route) }
        }
    }

    fun togglePushToTalk() {
        val state = _uiState.value
        if (state.isRealtimeFullDuplex || state.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) return
        if (state.isPushToTalkActive) {
            _uiState.update { it.copy(isPushToTalkActive = false) }
            speechRecognizer?.pauseListening()
            val pending = _uiState.value.liveUserTranscript.trim()
            if (pending.isNotEmpty()) {
                commitCascadedUserUtterance(pending)
            } else {
                _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING) }
            }
        } else {
            if (state.phase == VoiceCallPhase.SPEAKING) {
                interruptAndListen()
            }
            _uiState.update { it.copy(isPushToTalkActive = true, phase = VoiceCallPhase.LISTENING) }
            speechRecognizer?.resumeListening()
        }
    }

    fun interruptAndListen() {
        val state = _uiState.value
        if (!state.phase.isActive) return
        ttsPlayer.fadeOutAndStop(VoiceBargeInPolicy.INTERRUPT_FADE_OUT_MS)
        activeTransport?.cancelCurrentTurn()
        endpointJob?.cancel()
        endpointJob = null
        _uiState.update {
            it.copy(
                phase = VoiceCallPhase.INTERRUPTED,
                liveAgentCaption = "",
                activeStatusLine = null,
            )
        }
        interruptedBannerJob?.cancel()
        interruptedBannerJob = scope.launch {
            delay(VoiceBargeInPolicy.INTERRUPTED_BANNER_MS)
            if (_uiState.value.phase == VoiceCallPhase.INTERRUPTED) {
                _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING) }
            }
        }
        if (!state.isRealtimeFullDuplex && !state.isMuted) {
            speechRecognizer?.resumeListening()
        }
    }

    fun endCall() {
        val duration = _uiState.value.durationSeconds
        val convId = activeConversationId
        val wasRealtime = _uiState.value.isRealtimeFullDuplex
        cleanupResources()
        if (convId != null && duration >= 2 && wasRealtime) {
            scope.launch(Dispatchers.IO) {
                appendMessageToTimeline(
                    conversationId = convId,
                    role = MessageRole.ASSISTANT,
                    text = VoiceCallSummaryFormatter.timelineSummaryText(duration),
                )
            }
        }
        _uiState.value = VoiceCallUiState(phase = VoiceCallPhase.IDLE)
    }

    private fun startCascadedCall(
        conversationId: Uuid,
        dialogueRole: GatewayEndpointRole?,
        dialogueGeneration: Long?,
    ) {
        val routeCtrl = VoiceAudioRouteController(appContext) { route ->
            _uiState.update { it.copy(audioRoute = route) }
        }
        cascadedRouteController = routeCtrl
        routeCtrl.acquire(defaultSpeaker = true)

        val transport = CascadedVoiceCallTransport(
            conversationId = conversationId,
            chatService = chatService,
            macGatewayRepository = macGatewayRepository,
            dialogueRole = dialogueRole,
            dialogueGeneration = dialogueGeneration,
            scope = scope,
        )
        activeTransport = transport
        transport.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = { delta -> handleCascadedAssistantDelta(delta) },
                onAssistantTurnCompleted = { handleCascadedAssistantCompleted() },
                onAssistantTurnFailed = { message ->
                    ttsPlayer.stop()
                    _uiState.update {
                        it.copy(
                            phase = VoiceCallPhase.LISTENING,
                            activeStatusLine = null,
                            fallbackNotice = message,
                        )
                    }
                    if (!_uiState.value.isMuted) {
                        speechRecognizer?.resumeListening()
                    }
                },
                onStatusChanged = { line, isActing ->
                    _uiState.update { state ->
                        val nextPhase = when {
                            state.phase == VoiceCallPhase.SPEAKING -> state.phase
                            isActing -> VoiceCallPhase.ACTING
                            line != null && state.phase != VoiceCallPhase.LISTENING && state.phase != VoiceCallPhase.HEARING ->
                                VoiceCallPhase.THINKING
                            else -> state.phase
                        }
                        state.copy(phase = nextPhase, activeStatusLine = line)
                    }
                },
            )
        )

        ttsStateMirrorJob = scope.launch {
            ttsPlayer.state.collect { ttsState ->
                _uiState.update {
                    it.copy(
                        outputLevel = ttsState.outputLevel,
                        fallbackNotice = ttsState.fallbackNotice ?: it.fallbackNotice,
                    )
                }
            }
        }

        val asr = AndroidSpeechRecognizerService(
            context = appContext,
            onPartialResult = { partial -> handleCascadedPartialTranscript(partial) },
            onFinalResult = { finalText -> handleCascadedFinalTranscript(finalText) },
            onAudioLevelChanged = { level ->
                _uiState.update { it.copy(inputLevel = if (it.isMuted) 0f else level) }
                handleAutomaticBargeInAudioLevel(level)
            },
            onError = { message, fatal ->
                if (fatal) {
                    failWithPermissionError(message, requiresSettings = message.contains("权限"))
                } else {
                    _uiState.update { it.copy(fallbackNotice = message) }
                }
            },
        )
        speechRecognizer = asr

        _uiState.update {
            it.copy(
                phase = VoiceCallPhase.LISTENING,
                audioRoute = routeCtrl.currentAudioRoute(),
            )
        }
        startDurationTimer()
        if (_uiState.value.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) {
            asr.startListening()
        }
    }

    private fun startCodexRealtimeCall(
        conversationId: Uuid,
        dialogueRole: GatewayEndpointRole?,
        dialogueGeneration: Long?,
        agentName: String,
        soulMarkdown: String,
    ) {
        val authStore = OpenAICodexAuthStore(appContext)
        val oauthClient = OpenAICodexOAuthClient(okHttpClient, authStore)
        val credProvider = AndroidCodexRealtimeCredentialProvider(
            providersSupplier = { settingsStore.settingsFlow.value.providers },
            authStore = authStore,
            oauthClient = oauthClient,
        )
        val signalingClient = CodexRealtimeSignalingClient(
            credentialProvider = credProvider,
            httpTransport = OkHttpCodexRealtimeHttpTransport(okHttpClient),
            webSocketConnector = OkHttpCodexWebSocketConnector(okHttpClient),
        )
        val peerEngine = AndroidWebRtcPeerEngine(appContext)
        val delegationExecutor = AmberMainBrainDelegationExecutor(
            conversationId = conversationId,
            chatService = chatService,
            macGatewayRepository = macGatewayRepository,
            dialogueRole = dialogueRole,
            dialogueGeneration = dialogueGeneration,
            scope = scope,
        )
        val recentMessages = chatService.getConversationFlow(conversationId).value.currentMessages
        val instructions = CodexRealtimePromptBuilder.buildInstructions(agentName, soulMarkdown)
        val initialItems = CodexRealtimePromptBuilder.buildInitialItems(recentMessages)

        val transport = CodexRealtimeVoiceTransport(
            signalingClient = signalingClient,
            peerEngine = peerEngine,
            delegationExecutor = delegationExecutor,
            instructions = instructions,
            initialItems = initialItems,
            scope = scope,
        )
        activeTransport = transport
        realtimeUserBuffer.clear()
        realtimeAssistantBuffer.clear()

        transport.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = { delta ->
                    realtimeAssistantBuffer.append(delta)
                    _uiState.update {
                        it.copy(
                            phase = VoiceCallPhase.SPEAKING,
                            liveAgentCaption = realtimeAssistantBuffer.toString().takeLast(240),
                        )
                    }
                },
                onAssistantTurnCompleted = {
                    val finalText = realtimeAssistantBuffer.toString().trim()
                    realtimeAssistantBuffer.clear()
                    _uiState.update {
                        it.copy(
                            phase = VoiceCallPhase.LISTENING,
                            liveAgentCaption = "",
                        )
                    }
                    if (finalText.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            appendMessageToTimeline(conversationId, MessageRole.ASSISTANT, finalText)
                        }
                    }
                },
                onAssistantTurnFailed = { message ->
                    _uiState.update { it.copy(fallbackNotice = message) }
                },
                onStatusChanged = { line, isActing ->
                    _uiState.update {
                        it.copy(
                            activeStatusLine = line,
                            phase = if (isActing) VoiceCallPhase.ACTING else it.phase,
                        )
                    }
                },
                onUserTranscriptDelta = { delta ->
                    realtimeUserBuffer.append(delta)
                    _uiState.update {
                        it.copy(
                            phase = VoiceCallPhase.HEARING,
                            liveUserTranscript = realtimeUserBuffer.toString().takeLast(200),
                        )
                    }
                },
                onUserTurnCompleted = { transcript ->
                    val text = transcript.ifBlank { realtimeUserBuffer.toString().trim() }
                    realtimeUserBuffer.clear()
                    _uiState.update { it.copy(liveUserTranscript = "", phase = VoiceCallPhase.THINKING) }
                    if (text.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            appendMessageToTimeline(conversationId, MessageRole.USER, text)
                        }
                    }
                },
                onAssistantTranscriptCompleted = { transcript ->
                    if (transcript.isNotBlank() && realtimeAssistantBuffer.isEmpty()) {
                        realtimeAssistantBuffer.append(transcript)
                    }
                },
                onRealtimePhaseChanged = { nextPhase ->
                    _uiState.update { it.copy(phase = nextPhase) }
                },
                onAudioLevelsChanged = { inputLevel, outputLevel ->
                    _uiState.update {
                        val derivedPhase = when {
                            it.phase == VoiceCallPhase.ACTING || it.phase == VoiceCallPhase.CONNECTING -> it.phase
                            outputLevel > 0.14f -> VoiceCallPhase.SPEAKING
                            !it.isMuted && inputLevel > 0.18f -> VoiceCallPhase.HEARING
                            it.phase == VoiceCallPhase.SPEAKING && outputLevel < 0.04f -> VoiceCallPhase.LISTENING
                            else -> it.phase
                        }
                        it.copy(
                            phase = derivedPhase,
                            inputLevel = if (it.isMuted) 0f else inputLevel,
                            outputLevel = outputLevel,
                        )
                    }
                },
                onAudioRouteChanged = { route ->
                    _uiState.update { it.copy(audioRoute = route) }
                },
                onConnectionClosed = { reason ->
                    cleanupResources()
                    _uiState.update {
                        it.copy(
                            phase = VoiceCallPhase.FAILED,
                            errorMessage = reason,
                            requiresSettingsRedirect = false,
                        )
                    }
                },
            )
        )

        scope.launch {
            try {
                transport.start()
                if (activeTransport === transport) {
                    _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING, activeStatusLine = null) }
                    startDurationTimer()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (activeTransport === transport) {
                    cleanupResources()
                    _uiState.update {
                        it.copy(
                            phase = VoiceCallPhase.FAILED,
                            errorMessage = e.message ?: "ChatGPT 极速语音连接失败",
                            requiresSettingsRedirect = false,
                        )
                    }
                }
            }
        }
    }

    private fun handleCascadedPartialTranscript(partial: String) {
        val state = _uiState.value
        if (!state.phase.isActive || state.isMuted) return

        // While agent is speaking, differentiate explicit stop vs lightweight backchannel.
        if (state.phase == VoiceCallPhase.SPEAKING) {
            if (VoiceBargeInPolicy.isExplicitStopCommand(partial)) {
                interruptAndListen()
                return
            }
            if (VoiceBargeInPolicy.isLightweightBackchannel(partial)) {
                return
            }
            if (VoiceBargeInPolicy.shouldTriggerAutomaticBargeIn(state.interruptMode, state.audioRoute) &&
                partial.length >= 4
            ) {
                interruptAndListen()
            } else {
                return
            }
        }

        _uiState.update {
            it.copy(
                phase = VoiceCallPhase.HEARING,
                liveUserTranscript = partial,
            )
        }

        if (state.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) {
            endpointJob?.cancel()
            val waitMs = VoiceSemanticEndpointingPolicy.recommendedSilenceMs(partial)
            endpointJob = scope.launch {
                delay(waitMs)
                val latest = _uiState.value.liveUserTranscript.trim()
                if (latest.isNotEmpty() && _uiState.value.phase == VoiceCallPhase.HEARING) {
                    commitCascadedUserUtterance(latest)
                }
            }
        }
    }

    private fun handleCascadedFinalTranscript(finalText: String) {
        val state = _uiState.value
        if (!state.phase.isActive || state.isMuted) return
        val trimmed = finalText.trim()
        if (trimmed.isEmpty()) return

        if (VoiceBargeInPolicy.isExplicitStopCommand(trimmed)) {
            interruptAndListen()
            return
        }
        if (VoiceBargeInPolicy.isLightweightBackchannel(trimmed) &&
            (state.phase == VoiceCallPhase.SPEAKING || state.phase == VoiceCallPhase.THINKING || state.phase == VoiceCallPhase.ACTING)
        ) {
            return
        }
        if (state.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) {
            commitCascadedUserUtterance(trimmed)
        } else {
            _uiState.update { it.copy(liveUserTranscript = trimmed) }
        }
    }

    private fun handleAutomaticBargeInAudioLevel(level: Float) {
        val state = _uiState.value
        if (state.phase != VoiceCallPhase.SPEAKING || state.isMuted) {
            speechStartTimestampMs = 0L
            return
        }
        if (!VoiceBargeInPolicy.shouldTriggerAutomaticBargeIn(state.interruptMode, state.audioRoute)) {
            speechStartTimestampMs = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (level >= 0.45f) {
            if (speechStartTimestampMs == 0L) {
                speechStartTimestampMs = now
            } else if (now - speechStartTimestampMs >= VoiceBargeInPolicy.SUSTAINED_SPEECH_MS) {
                speechStartTimestampMs = 0L
                interruptAndListen()
            }
        } else {
            speechStartTimestampMs = 0L
        }
    }

    private fun commitCascadedUserUtterance(utterance: String) {
        endpointJob?.cancel()
        endpointJob = null
        val transport = activeTransport ?: return
        val providers = settingsStore.settingsFlow.value.providers
        val profile = voiceSettingsStore.activeTtsProfile()
        val apiKey = voiceSettingsStore.resolvedTtsApiKey(profile, providers)
        val baseUrl = voiceSettingsStore.resolvedTtsBaseUrl(profile, providers)

        _uiState.update {
            it.copy(
                phase = VoiceCallPhase.THINKING,
                liveUserTranscript = "",
                liveAgentCaption = "",
                fallbackNotice = null,
            )
        }

        ttsPlayer.beginStreamingSession(
            profile = profile,
            apiKey = apiKey,
            baseUrl = baseUrl,
            useCommunicationAudio = true,
            onDrained = {
                if (_uiState.value.phase == VoiceCallPhase.SPEAKING) {
                    _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING, liveAgentCaption = "") }
                    if (!_uiState.value.isMuted && _uiState.value.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) {
                        speechRecognizer?.resumeListening()
                    }
                }
            },
        )

        scope.launch {
            try {
                transport.submitUserUtterance(utterance)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ttsPlayer.stop()
                _uiState.update {
                    it.copy(
                        phase = VoiceCallPhase.LISTENING,
                        fallbackNotice = e.message ?: "发送语音消息失败",
                    )
                }
            }
        }
    }

    private fun handleCascadedAssistantDelta(delta: String) {
        val cleaned = stripAssistantBubbleSplitMarkers(delta, stripIncompleteStreamingTail = true)
        ttsPlayer.appendStreamingDelta(delta)
        _uiState.update { state ->
            val caption = (state.liveAgentCaption + cleaned).takeLast(240)
            state.copy(
                phase = VoiceCallPhase.SPEAKING,
                liveAgentCaption = caption,
                activeStatusLine = null,
            )
        }
    }

    private fun handleCascadedAssistantCompleted() {
        ttsPlayer.finishStreamingSession()
        if (!ttsPlayer.state.value.isSpeaking && _uiState.value.phase != VoiceCallPhase.LISTENING) {
            _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING, liveAgentCaption = "") }
        }
    }

    private fun startDurationTimer() {
        timerJob?.cancel()
        val startedAt = System.currentTimeMillis()
        timerJob = scope.launch {
            while (isActive && _uiState.value.phase.isActive) {
                val elapsed = ((System.currentTimeMillis() - startedAt) / 1000L).toInt().coerceAtLeast(0)
                _uiState.update { it.copy(durationSeconds = elapsed) }
                delay(1_000L)
            }
        }
    }

    private fun cleanupResources() {
        timerJob?.cancel()
        timerJob = null
        endpointJob?.cancel()
        endpointJob = null
        interruptedBannerJob?.cancel()
        interruptedBannerJob = null
        ttsStateMirrorJob?.cancel()
        ttsStateMirrorJob = null
        speechStartTimestampMs = 0L
        realtimeUserBuffer.clear()
        realtimeAssistantBuffer.clear()

        ttsPlayer.stop()
        speechRecognizer?.stopAndRelease()
        speechRecognizer = null
        activeTransport?.stop()
        activeTransport = null
        cascadedRouteController?.release()
        cascadedRouteController = null

        activeConversationId?.let { VoiceCallRuntimeRegistry.deactivate(it.toString()) }
        activeConversationId = null
    }

    private suspend fun appendMessageToTimeline(
        conversationId: Uuid,
        role: MessageRole,
        text: String,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val message = UIMessage(
            role = role,
            parts = listOf(UIMessagePart.Text(trimmed)),
        )
        runCatching {
            var updatedConversation: app.amber.core.model.Conversation? = null
            chatService.updateConversationState(conversationId) { conv ->
                conv.copy(messageNodes = conv.messageNodes + message.toMessageNode()).also {
                    updatedConversation = it
                }
            }
            updatedConversation?.let { chatService.saveConversation(conversationId, it) }
        }
    }

    private fun buildTargetLabel(
        useCodexRealtime: Boolean,
        dialogueRole: GatewayEndpointRole?,
    ): String = when {
        useCodexRealtime -> VoiceCallEngineMode.CODEX_REALTIME.shortBadge
        dialogueRole == GatewayEndpointRole.CLOUD -> "全能 · 云端"
        dialogueRole == GatewayEndpointRole.MAC -> "全能 · Mac"
        else -> VoiceCallEngineMode.CASCADED.shortBadge
    }
}
