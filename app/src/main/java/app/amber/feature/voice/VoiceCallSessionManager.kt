package app.amber.feature.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexOAuthClient
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.dialogueHostSource
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.core.ai.stripAssistantBubbleSplitMarkers
import app.amber.core.model.Conversation
import app.amber.core.model.toMessageNode
import app.amber.core.service.ChatService
import app.amber.core.service.VoiceDelegationTaskHandle
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.macgateway.dialogueSourceKey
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val voiceDelegationItemId: String? = null,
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

    override fun cancelCurrentTurn() = detachTurn(cancelMainBrainTurn = true)

    private fun detachTurn(cancelMainBrainTurn: Boolean) {
        val wasActive = isTurnActive
        isTurnActive = false
        observeJob?.cancel()
        observeJob = null
        statusJob?.cancel()
        statusJob = null
        trackedAssistantMessageId = null
        deliveredCharCount = 0
        if (wasActive && dialogueRole == null && cancelMainBrainTurn) {
            scope.launch {
                runCatching { chatService.stopGeneration(conversationId) }
            }
        }
    }

    override fun stop(cancelMainBrainTurn: Boolean) {
        detachTurn(cancelMainBrainTurn)
        callbacks = null
    }

    private fun observeLocalTimeline() {
        val convFlow = chatService.getConversationFlow(conversationId)
        val jobFlow = chatService.getGenerationJobStateFlow(conversationId)
        val statusFlow = chatService.getProcessingStatusFlow(conversationId)
        val livingFlow = chatService.getLivingStatusFlow(conversationId)

        fun deliverAssistantDelta(conversation: Conversation) {
            val nodes = conversation.messageNodes
            val assistantMsg = if (trackedAssistantMessageId != null) {
                nodes.lastOrNull { it.currentMessage.id == trackedAssistantMessageId }?.currentMessage
            } else if (nodes.size > baselineNodeCount) {
                nodes.drop(baselineNodeCount)
                    .lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }
                    ?.currentMessage
            } else {
                null
            }
            assistantMsg ?: return
            if (trackedAssistantMessageId != assistantMsg.id) {
                trackedAssistantMessageId = assistantMsg.id
                deliveredCharCount = 0
            }
            val fullText = assistantMsg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            if (fullText.length > deliveredCharCount) {
                val delta = fullText.substring(deliveredCharCount)
                deliveredCharCount = fullText.length
                callbacks?.onAssistantTextDelta(delta)
            }
        }

        observeJob = scope.launch {
            var sawGenerationActive = jobFlow.value != null
            launch {
                convFlow.collect { conv ->
                    if (isTurnActive) deliverAssistantDelta(conv)
                }
            }

            launch {
                jobFlow.collect { activeJob ->
                    if (!isTurnActive) return@collect
                    if (activeJob != null) {
                        sawGenerationActive = true
                    } else if (sawGenerationActive) {
                        isTurnActive = false
                        // The job and timeline flows can deliver their final updates in either order.
                        deliverAssistantDelta(convFlow.value)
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
        val submission = try {
            slot.sendCloudMessage(
                conversationId = conversationId.toString(),
                text = "（语音通话）$text",
                voiceDelegationItemId = voiceDelegationItemId,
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
                val dialogue = slot.cloudDialogueState.value
                val receipt = dialogue.submissions.firstOrNull { it.requestId == submission.requestId } ?: submission
                val tasks = dialogue.tasks.filter {
                    it.conversationId == submission.conversationId && it.workItemId in receipt.workItemIds
                }
                val completedTasks = tasks.isNotEmpty() && tasks.size == receipt.workItemIds.size && tasks.none { it.active }
                val text = if (completedTasks) {
                    tasks.joinToString("\n") { task ->
                        val result = task.resultText.orEmpty().trim()
                        when {
                            task.outcomeUnknown -> "执行结果尚未确认。$result"
                            task.outcome != "completed" -> "远端任务未完成。$result"
                            else -> result.ifBlank { "远端任务已完成。" }
                        }
                    }
                } else {
                    receipt.finalReplyRef?.let { ref ->
                        convFlow.value.currentMessages.lastOrNull {
                            it.role == MessageRole.ASSISTANT && it.originRef == ref &&
                                it.dialogueHostSource == role.dialogueSourceKey
                        }?.toText()
                    }
                }
                if (!text.isNullOrBlank()) {
                    isTurnActive = false
                    callbacks?.onStatusChanged(null, false)
                    callbacks?.onAssistantTextDelta(stripAssistantBubbleSplitMarkers(text))
                    callbacks?.onAssistantTurnCompleted()
                    return@launch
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
 * Bridges Codex Realtime `delegation.created` back into Amber Android's live main brain.
 *
 * For local conversations with [app.amber.core.service.LocalAsyncTaskCoordinator], submits a
 * hidden-trigger delegation task bound directly to the spawned local task so voice bubbles never
 * hijack outcome extraction and no duplicate synthetic user bubble appears on the timeline.
 * Falls back to [CascadedVoiceCallTransport] for Mac / Cloud dialogue hosts.
 */
class AmberMainBrainDelegationExecutor(
    private val conversationId: Uuid,
    private val chatService: ChatService,
    private val macGatewayRepository: MacGatewayRepository,
    private val dialogueRole: GatewayEndpointRole?,
    private val dialogueGeneration: Long?,
    private val scope: CoroutineScope,
) : CodexRealtimeDelegationExecutor {
    private var activeLocalHandle: VoiceDelegationTaskHandle? = null
    private var activeCascaded: CascadedVoiceCallTransport? = null

    override suspend fun executeDelegation(
        prompt: String,
        onStatus: (String?) -> Unit,
    ): String = executeDelegationWithOutcome("delegation", prompt, onStatus).text

    override suspend fun executeDelegationWithOutcome(
        itemId: String,
        prompt: String,
        onStatus: (String?) -> Unit,
    ): CodexRealtimeDelegationOutcome {
        cancelActiveDelegation()

        val deviceControlPrompt = CodexRealtimePromptBuilder.localVoiceControlPrompt(prompt)
        if (dialogueRole == null || deviceControlPrompt != null) {
            val localHandle = chatService.submitVoiceDelegation(
                conversationId = conversationId,
                prompt = deviceControlPrompt ?: prompt,
                delegationItemId = itemId,
                onStatus = { status ->
                    scope.launch { onStatus(status) }
                },
            )
            if (localHandle != null) {
                activeLocalHandle = localHandle
                return try {
                    val result = localHandle.awaitResult()
                    CodexRealtimeDelegationOutcome(
                        text = result.text,
                        producedVisibleTimelineReply = result.producedVisibleTimelineReply,
                    )
                } catch (e: CancellationException) {
                    if (activeLocalHandle === localHandle) localHandle.cancel()
                    throw e
                } finally {
                    if (activeLocalHandle === localHandle) activeLocalHandle = null
                }
            }
            if (deviceControlPrompt != null) {
                return CodexRealtimeDelegationOutcome(
                    text = "本机通话控制暂时无法执行。",
                    producedVisibleTimelineReply = false,
                )
            }
        }

        val cascaded = CascadedVoiceCallTransport(
            conversationId, chatService, macGatewayRepository, dialogueRole, dialogueGeneration,
            scope, voiceDelegationItemId = itemId,
        )
        activeCascaded = cascaded
        val accumulated = StringBuilder()
        val deferred = CompletableDeferred<String>()

        cascaded.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = { delta -> accumulated.append(delta) },
                onAssistantTurnCompleted = {
                    val clean = stripAssistantBubbleSplitMarkers(accumulated.toString()).trim()
                    deferred.complete(clean)
                },
                onAssistantTurnFailed = { message ->
                    deferred.completeExceptionally(CodexRealtimeException.ServerError("delegation_failed", message))
                },
                onStatusChanged = { line, _ -> onStatus(line) },
            )
        )

        return try {
            cascaded.submitUserUtterance(prompt)
            val text = deferred.await()
            CodexRealtimeDelegationOutcome(
                text = text,
                producedVisibleTimelineReply = text.isNotBlank(),
            )
        } catch (e: CancellationException) {
            cascaded.cancelCurrentTurn()
            throw e
        } finally {
            if (activeCascaded === cascaded) activeCascaded = null
        }
    }

    override fun cancelActiveDelegation() {
        val local = activeLocalHandle
        activeLocalHandle = null
        if (local != null) {
            scope.launch { runCatching { local.cancel() } }
        }
        activeCascaded?.stop()
        activeCascaded = null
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
    private val keepAliveController: VoiceCallKeepAliveController = AndroidVoiceCallKeepAliveController(context.applicationContext),
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(VoiceCallUiState())
    val uiState: StateFlow<VoiceCallUiState> = _uiState.asStateFlow()
    private val keepAliveSync = VoiceCallKeepAliveStateSync(keepAliveController)
    private val controls = VoiceCallControls(
        scope = scope,
        state = { _uiState.value },
        selectedMode = { voiceSettingsStore.current.callEngineMode },
        isForeground = { VoiceCallInvitation.isForeground(appContext) },
        hasMicrophonePermission = ::hasMicrophonePermission,
        postInvite = { VoiceCallInvitation.post(appContext, it) },
        start = { startCall(it) },
        end = { endCall(cancelMainBrainTurn = false) },
    )

    private data class KeepAliveKey(
        val conversationId: Uuid?,
        val phase: VoiceCallPhase,
        val isMuted: Boolean,
        val agentName: String,
        val executionTargetLabel: String,
    )

    init {
        scope.launch {
            _uiState
                .map { state ->
                    KeepAliveKey(
                        conversationId = state.conversationId,
                        phase = state.phase,
                        isMuted = state.isMuted,
                        agentName = state.agentName,
                        executionTargetLabel = state.executionTargetLabel,
                    )
                }
                .distinctUntilChanged()
                .collect {
                    syncCallNotification()
                }
        }
    }

    private var activeTransport: VoiceCallTransport? = null
    private var speechRecognizer: AndroidSpeechRecognizerService? = null
    private var cascadedRouteController: VoiceAudioRouteController? = null
    private var connectJob: Job? = null
    private var timerJob: Job? = null
    private var endpointJob: Job? = null
    private var interruptedBannerJob: Job? = null
    private var fallbackNoticeJob: Job? = null
    private var ttsStateMirrorJob: Job? = null
    private var activeConversationId: Uuid? = null
    private var lastStartParams: StartCallParams? = null
    private var speechStartTimestampMs: Long = 0L
    private var activeRealtimeSession: RealtimeVoiceCallTranscriptSession? = null
    private var recoverableRealtimeSession: RealtimeVoiceCallTranscriptSession? = null

    private data class StartCallParams(
        val conversationId: Uuid,
        val dialogueRole: GatewayEndpointRole?,
        val dialogueGeneration: Long?,
    )

    internal fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    internal fun toolForConversation(conversationId: Uuid): Tool {
        val runGeneration = controls.generation
        return createVoiceCallTool { action, immediate ->
            withContext(Dispatchers.Main.immediate) {
                controls.execute(conversationId, runGeneration, action, immediate)
            }
        }
    }

    fun startCall(
        conversationId: Uuid,
        dialogueRole: GatewayEndpointRole? = null,
        dialogueGeneration: Long? = null,
    ) {
        if (_uiState.value.phase.isActive) return
        lastStartParams = StartCallParams(conversationId, dialogueRole, dialogueGeneration)
        if (!hasMicrophonePermission()) {
            _uiState.value = VoiceCallUiState(conversationId = conversationId)
            failWithPermissionError("需要麦克风权限才能开始语音通话，请在设置中开启麦克风。", true)
            return
        }
        val voiceSettings = voiceSettingsStore.current
        val soulState = agentSoulStore.state.value
        val agentName = soulState.displayName.trim().ifEmpty { "Amber" }

        val useCodexRealtime = voiceSettings.callEngineMode == VoiceCallEngineMode.CODEX_REALTIME
        val targetLabel = buildTargetLabel(useCodexRealtime, dialogueRole)
        val resumableSession = recoverableRealtimeSession?.takeIf {
            useCodexRealtime &&
                _uiState.value.phase == VoiceCallPhase.FAILED &&
                it.conversationId == conversationId
        }
        if (resumableSession != null) {
            recoverableRealtimeSession = null
        } else {
            finalizeRecoverableRealtimeSessionIfNeeded(agentName)
        }

        cleanupResources()
        activeConversationId = conversationId
        chatService.addConversationReference(conversationId)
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
            durationSeconds = resumableSession?.accumulatedDurationSeconds ?: 0,
        )
        // Start foreground service synchronously while Activity is guaranteed foreground so
        // locking the screen immediately after starting a call keeps mic/audio/network alive.
        syncCallNotification()
        if (!_uiState.value.phase.isActive) return

        if (useCodexRealtime) {
            startCodexRealtimeCall(
                conversationId = conversationId,
                dialogueRole = dialogueRole,
                dialogueGeneration = dialogueGeneration,
                agentName = agentName,
                soulMarkdown = soulState.soulMarkdown,
                resumedSession = resumableSession,
            )
        } else {
            startCascadedCall(conversationId, dialogueRole, dialogueGeneration)
        }
    }

    private fun syncCallNotification() {
        if (!keepAliveSync.onUiStateChanged(_uiState.value)) {
            failWithPermissionError("系统未允许启动语音通话服务，请回到应用后重试。", false)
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
            finalizeRecoverableRealtimeSessionIfNeeded(_uiState.value.agentName)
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
            } else if (_uiState.value.phase.acceptsUserSpeech &&
                (_uiState.value.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK || _uiState.value.isPushToTalkActive)
            ) {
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
        if (state.isMuted || state.isRealtimeFullDuplex || state.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) return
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
        if (!state.isRealtimeFullDuplex && !state.isMuted && state.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) {
            speechRecognizer?.resumeListening()
        }
    }

    fun endCall() = endCall(cancelMainBrainTurn = true)

    private fun endCall(cancelMainBrainTurn: Boolean) {
        val state = _uiState.value
        if (state.phase == VoiceCallPhase.FAILED) {
            finalizeRecoverableRealtimeSessionIfNeeded(state.agentName)
            _uiState.value = VoiceCallUiState(phase = VoiceCallPhase.IDLE)
            return
        }
        val duration = state.durationSeconds
        val realtimeSession = activeRealtimeSession
        if (realtimeSession != null && state.isRealtimeFullDuplex) {
            realtimeSession.flushPendingTranscripts(
                appendTranscript = { role, text, callId, beforeDelegation ->
                    appendMessageToTimelineSync(
                        conversationId = realtimeSession.conversationId,
                        role = role,
                        text = text,
                        beforeDelegation = beforeDelegation,
                        annotations = listOf(UIMessageAnnotation.VoiceCallTranscript(callId)),
                    )
                },
                updateTranscript = { msgId, text ->
                    updateExistingTimelineMessageSync(realtimeSession.conversationId, msgId, text)
                },
            )
            appendOrUpdateCallSummarySync(realtimeSession, duration, state.agentName)
            recoverableRealtimeSession = null
        }
        cleanupResources(cancelMainBrainTurn)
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
                onAssistantTextDelta = { delta ->
                    if (activeTransport === transport) handleCascadedAssistantDelta(delta)
                },
                onAssistantTurnCompleted = {
                    if (activeTransport === transport) handleCascadedAssistantCompleted()
                },
                onAssistantTurnFailed = { message ->
                    ttsPlayer.stop()
                    _uiState.update {
                        it.copy(
                            phase = VoiceCallPhase.LISTENING,
                            activeStatusLine = null,
                        )
                    }
                    showTransientFallbackNotice(message)
                    if (!_uiState.value.isMuted && _uiState.value.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) {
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
            var lastNotice: String? = null
            ttsPlayer.state.collect { ttsState ->
                _uiState.update { it.copy(outputLevel = ttsState.outputLevel) }
                val notice = ttsState.fallbackNotice
                if (notice != null && lastNotice != notice) showTransientFallbackNotice(notice)
                lastNotice = notice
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
                    showTransientFallbackNotice(message)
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
        asr.startListening(initiallyPaused = _uiState.value.interruptMode == VoiceCallInterruptMode.PUSH_TO_TALK)
    }

    private fun startCodexRealtimeCall(
        conversationId: Uuid,
        dialogueRole: GatewayEndpointRole?,
        dialogueGeneration: Long?,
        agentName: String,
        soulMarkdown: String,
        resumedSession: RealtimeVoiceCallTranscriptSession? = null,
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
        val realtimeSession = resumedSession ?: RealtimeVoiceCallTranscriptSession(conversationId = conversationId)
        activeTransport = transport
        activeRealtimeSession = realtimeSession

        val appendTranscript: (MessageRole, String, String, String?) -> Uuid? = { role, text, callId, beforeDelegation ->
            appendMessageToTimelineSync(
                conversationId = conversationId,
                role = role,
                text = text,
                beforeDelegation = beforeDelegation,
                annotations = listOf(UIMessageAnnotation.VoiceCallTranscript(callId)),
            )
        }
        val updateTranscript: (Uuid, String) -> Unit = { messageId, text ->
            updateExistingTimelineMessageSync(conversationId, messageId, text)
        }

        transport.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = { delta ->
                    controls.onRealtimeOutputStarted()
                    clearFallbackNotice()
                    val caption = realtimeSession.onAssistantTextDelta(delta)
                    _uiState.update {
                        it.copy(
                            phase = if (realtimeSession.isDelegationInFlight) it.phase else VoiceCallPhase.SPEAKING,
                            liveAgentCaption = caption,
                        )
                    }
                },
                onAssistantTurnCompleted = {
                    val delegationInFlight = realtimeSession.isDelegationInFlight
                    _uiState.update {
                        it.copy(
                            phase = if (delegationInFlight) VoiceCallPhase.ACTING else VoiceCallPhase.LISTENING,
                            liveAgentCaption = "",
                        )
                    }
                    realtimeSession.onAssistantTurnCompleted(appendTranscript)
                },
                onRealtimeOutputFinished = {
                    if (activeTransport === transport) controls.onRealtimeOutputFinished()
                },
                onAssistantTurnFailed = { message ->
                    realtimeSession.onAssistantTurnFailed()
                    if (!realtimeSession.isDelegationInFlight) {
                        _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING, activeStatusLine = null, liveAgentCaption = "") }
                    }
                    showTransientFallbackNotice(message)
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
                    if (realtimeSession.isUserBufferEmpty) controls.onRealtimeOutputStarted()
                    clearFallbackNotice()
                    val liveText = realtimeSession.onUserTranscriptDelta(delta)
                    _uiState.update {
                        it.copy(
                            phase = if (realtimeSession.isDelegationInFlight) VoiceCallPhase.ACTING else VoiceCallPhase.HEARING,
                            liveUserTranscript = liveText,
                        )
                    }
                },
                onUserTurnCompleted = { transcript ->
                    clearFallbackNotice()
                    _uiState.update {
                        it.copy(
                            liveUserTranscript = "",
                            phase = if (realtimeSession.isDelegationInFlight) VoiceCallPhase.ACTING else VoiceCallPhase.THINKING,
                        )
                    }
                    realtimeSession.onUserTurnCompleted(transcript, appendTranscript, updateTranscript)
                },
                onAssistantTranscriptCompleted = { transcript ->
                    realtimeSession.onAssistantTranscriptCompleted(transcript)
                },
                onDelegationStarted = { itemId ->
                    clearFallbackNotice()
                    // Flush pending spoken user transcript synchronously BEFORE main brain appends
                    // its hidden delegation node so context order stays strictly user -> main brain.
                    realtimeSession.onDelegationStarted(itemId, appendTranscript)
                },
                onDelegationFinished = { _, producedVisibleTimelineReply ->
                    realtimeSession.onDelegationFinished(producedVisibleTimelineReply)
                },
                onRealtimePhaseChanged = { nextPhase ->
                    _uiState.update { it.copy(phase = nextPhase) }
                },
                onAudioLevelsChanged = { inputLevel, outputLevel ->
                    if (activeTransport === transport) controls.onRealtimeAudioLevel(outputLevel)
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
                    realtimeSession.recordDisconnectForReconnect(
                        currentDurationSeconds = _uiState.value.durationSeconds,
                        appendTranscript = appendTranscript,
                        updateTranscript = updateTranscript,
                    )
                    recoverableRealtimeSession = realtimeSession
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

        connectJob = scope.launch {
            try {
                transport.start()
                if (activeTransport === transport) {
                    _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING, activeStatusLine = null) }
                    startDurationTimer(baseDurationSeconds = realtimeSession.accumulatedDurationSeconds)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (activeTransport === transport) {
                    if (realtimeSession.hasPersistedTranscripts || realtimeSession.accumulatedDurationSeconds >= 2) {
                        recoverableRealtimeSession = realtimeSession
                    }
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

        val turn = controls.beginCascadedTurn()
        ttsPlayer.beginStreamingSession(
            profile = profile,
            apiKey = apiKey,
            baseUrl = baseUrl,
            useCommunicationAudio = true,
            onDrained = {
                if (activeTransport === transport && _uiState.value.phase == VoiceCallPhase.SPEAKING) {
                    _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING, liveAgentCaption = "") }
                    if (!_uiState.value.isMuted && _uiState.value.interruptMode != VoiceCallInterruptMode.PUSH_TO_TALK) {
                        speechRecognizer?.resumeListening()
                    }
                }
                controls.onCascadedPlaybackDrained(turn)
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
                    )
                }
                showTransientFallbackNotice(e.message ?: "发送语音消息失败")
            }
        }
    }

    private fun handleCascadedAssistantDelta(delta: String) {
        val cleaned = stripAssistantBubbleSplitMarkers(delta, stripIncompleteStreamingTail = true)
        if (ttsPlayer.appendStreamingDelta(delta)) controls.onCascadedText()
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
        if (ttsPlayer.finishStreamingSession()) controls.onCascadedText()
        controls.onCascadedTurnCompleted()
        if (!ttsPlayer.state.value.isSpeaking && _uiState.value.phase != VoiceCallPhase.LISTENING) {
            _uiState.update { it.copy(phase = VoiceCallPhase.LISTENING, liveAgentCaption = "") }
        }
    }

    private fun startDurationTimer(baseDurationSeconds: Int = 0) {
        timerJob?.cancel()
        val base = baseDurationSeconds.coerceAtLeast(0)
        val startedAt = System.currentTimeMillis()
        timerJob = scope.launch {
            while (isActive && _uiState.value.phase.isActive) {
                val elapsed = base + ((System.currentTimeMillis() - startedAt) / 1000L).toInt().coerceAtLeast(0)
                _uiState.update { it.copy(durationSeconds = elapsed) }
                delay(1_000L)
            }
        }
    }

    private fun cleanupResources(cancelMainBrainTurn: Boolean = true) {
        controls.reset()
        connectJob?.cancel()
        connectJob = null
        timerJob?.cancel()
        timerJob = null
        endpointJob?.cancel()
        endpointJob = null
        interruptedBannerJob?.cancel()
        interruptedBannerJob = null
        fallbackNoticeJob?.cancel()
        fallbackNoticeJob = null
        ttsStateMirrorJob?.cancel()
        ttsStateMirrorJob = null
        speechStartTimestampMs = 0L
        activeRealtimeSession = null

        ttsPlayer.stop()
        speechRecognizer?.stopAndRelease()
        speechRecognizer = null
        activeTransport?.stop(cancelMainBrainTurn)
        activeTransport = null
        cascadedRouteController?.release()
        cascadedRouteController = null

        activeConversationId?.let {
            VoiceCallRuntimeRegistry.deactivate(it.toString())
            chatService.removeConversationReference(it)
        }
        activeConversationId = null
        keepAliveSync.stopIfNeeded()
    }

    private fun finalizeRecoverableRealtimeSessionIfNeeded(agentName: String) {
        val session = recoverableRealtimeSession ?: return
        recoverableRealtimeSession = null
        appendOrUpdateCallSummarySync(session, session.accumulatedDurationSeconds, agentName)
    }

    private fun appendOrUpdateCallSummarySync(
        session: RealtimeVoiceCallTranscriptSession,
        totalDurationSeconds: Int,
        agentName: String,
    ) {
        val currentNodes = chatService.getConversationFlow(session.conversationId).value.messageNodes
        val summary = session.buildSummaryAnnotation(
            totalDurationSeconds = totalDurationSeconds,
            conversationNodes = currentNodes,
            agentDisplayName = agentName,
        ) ?: return
        val summaryText = VoiceCallSummaryFormatter.timelineSummaryText(summary.durationSeconds)
        chatService.updateConversationState(session.conversationId) { conv ->
            val existingIdx = conv.messageNodes.indexOfLast { node ->
                node.currentMessage.annotations.any {
                    it is UIMessageAnnotation.VoiceCallSummary && it.callId == summary.callId
                }
            }
            if (existingIdx >= 0) {
                val existingNode = conv.messageNodes[existingIdx]
                val targetId = existingNode.currentMessage.id
                val updatedNode = existingNode.copy(
                    messages = existingNode.messages.map { msg ->
                        if (msg.id == targetId) {
                            msg.copy(
                                parts = listOf(UIMessagePart.Text(summaryText)),
                                annotations = msg.annotations.filterNot { it is UIMessageAnnotation.VoiceCallSummary } + summary,
                            )
                        } else {
                            msg
                        }
                    }
                )
                conv.copy(
                    messageNodes = conv.messageNodes.toMutableList().apply { set(existingIdx, updatedNode) }
                )
            } else {
                val message = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(summaryText)),
                    annotations = listOf(summary),
                )
                conv.copy(messageNodes = conv.messageNodes + message.toMessageNode())
            }
        }
        persistVoiceTimeline(session.conversationId)
    }

    internal fun showTransientFallbackNotice(message: String, durationMs: Long = 4_500L) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        fallbackNoticeJob?.cancel()
        _uiState.update { it.copy(fallbackNotice = trimmed) }
        fallbackNoticeJob = scope.launch {
            delay(durationMs)
            _uiState.update { state ->
                if (state.fallbackNotice == trimmed) state.copy(fallbackNotice = null) else state
            }
        }
    }

    private fun clearFallbackNotice() {
        if (_uiState.value.fallbackNotice == null && fallbackNoticeJob == null) return
        fallbackNoticeJob?.cancel()
        fallbackNoticeJob = null
        _uiState.update { it.copy(fallbackNotice = null) }
    }

    private fun appendMessageToTimelineSync(
        conversationId: Uuid,
        role: MessageRole,
        text: String,
        beforeDelegation: String? = null,
        annotations: List<UIMessageAnnotation> = emptyList(),
    ): Uuid? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val message = UIMessage(
            role = role,
            parts = listOf(UIMessagePart.Text(trimmed)),
            annotations = annotations,
        )
        val node = message.toMessageNode()
        chatService.updateConversationState(conversationId) { conv ->
            val index = beforeDelegation?.let { id ->
                conv.messageNodes.indexOfLast { entry ->
                    entry.currentMessage.annotations.any { it is UIMessageAnnotation.VoiceDelegation && it.delegationItemId == id }
                }
            } ?: -1
            val nodes = if (index < 0) conv.messageNodes + node
                else conv.messageNodes.toMutableList().apply { add(index, node) }
            conv.copy(messageNodes = nodes)
        }
        persistVoiceTimeline(conversationId)
        return message.id
    }

    private fun updateExistingTimelineMessageSync(
        conversationId: Uuid,
        messageId: Uuid,
        text: String,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        chatService.updateConversationState(conversationId) { conv ->
            val idx = conv.messageNodes.indexOfLast { it.currentMessage.id == messageId }
            if (idx < 0) return@updateConversationState conv
            val node = conv.messageNodes[idx]
            val updated = node.copy(messages = node.messages.map { msg ->
                if (msg.id == messageId) msg.copy(parts = listOf(UIMessagePart.Text(trimmed))) else msg
            })
            conv.copy(messageNodes = conv.messageNodes.toMutableList().apply { set(idx, updated) })
        }
        persistVoiceTimeline(conversationId)
    }

    private fun persistVoiceTimeline(conversationId: Uuid) {
        scope.launch(Dispatchers.IO) {
            try {
                chatService.persistCurrentWindow(conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chatService.addError(e, conversationId, "语音记录保存失败")
            }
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
