package app.amber.feature.ui.pages.chat

import app.amber.feature.chat.impl.forChatBot
import app.amber.feature.ui.components.media.ChatMediaPlayback
import app.amber.feature.ui.utils.AmberTraceSection
import app.amber.feature.ui.utils.ChatPerfCommandBridge
import app.amber.feature.ui.utils.ChatPerfTrace
import app.amber.feature.ui.utils.amberTraceMeasure
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import java.util.concurrent.atomic.AtomicLong
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.fragment.app.FragmentActivity
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import app.amber.core.recap.RECAP_MIN_USER_MESSAGES
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelType
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.macgateway.CloudDialogueAttachmentUploader
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.belongsInChat
import app.amber.feature.macgateway.tasksForChat
import app.amber.feature.macgateway.CrossDeviceInboxCardProjector
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.PreparedCloudDialoguePayload
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.prompts.PersonaAvatarRuntimeState
import app.amber.feature.prompts.rememberStabilizedPersonaAvatarState
import app.amber.feature.prompts.resolvePersonaAvatarRuntimeState
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.ToolActivityStatus
import app.amber.feature.ui.components.ai.AgentSoulSheet
import app.amber.feature.ui.components.ai.ModelPickerSheet
import app.amber.core.settings.Settings
import app.amber.core.settings.findProvider
import app.amber.core.context.ActiveCompactBoundary
import app.amber.core.context.CompactLifecycleState
import app.amber.core.context.ConversationCompact
import app.amber.core.model.Conversation
import app.amber.core.service.ChatError
import app.amber.core.service.PendingUserMessage
import app.amber.core.service.PendingUserMessageMode
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.components.ai.SandboxActivitySheet
import app.amber.feature.ui.components.ai.operationPreviewUrl
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.components.ui.ImagePreviewDialog
import app.amber.agent.R
import app.amber.core.service.VIRTUAL_SCREEN_EXECUTOR
import app.amber.agent.Screen
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.context.Navigator
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.feature.ui.pages.setting.describe
import app.amber.feature.ui.pages.setting.toApprovalFeedback
import app.amber.feature.ui.pages.setting.verifyGatewayApproval
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatPageScaffold(
    timelineReady: Boolean,
    timelinePrepared: Boolean,
    inputState: ChatInputState,
    inputSubmissionOwner: ChatInputSubmissionOwner,
    loadingJob: Job?,
    processingStatus: String? = null,
    setting: Settings,
    conversation: Conversation,
    timelineLoadState: app.amber.core.service.ConversationTimelineLoadState,
    contextCompacts: List<ConversationCompact>,
    activeCompactBoundary: ActiveCompactBoundary?,
    compactLifecycleState: CompactLifecycleState,
    isCompacting: Boolean,
    streamingSummary: String,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    resolvedNodeId: Uuid?,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    configurationIssue: ChatConfigurationIssue?,
    errors: List<ChatError>,
    globalErrors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onPreviewWorkspaceFile: (String) -> Unit,
    outcomeUnknown: List<app.amber.feature.runtime.OutcomeUnknownPrompt> = emptyList(),
    onReconcileOutcomeUnknown: (effectId: String, retry: Boolean) -> Unit = { _, _ -> },
    /** P3-02: 保存消息到 Workspace 的入口 (由 workspace_artifacts_v2 flag 控制非 null). */
    onSaveToWorkspace: ((UIMessage) -> Unit)? = null,
) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val activity = LocalActivity.current as? FragmentActivity
    val resourceContext = context
    val localeTag = resourceContext.resources.configuration.locales.toLanguageTags()
    var previewMode by rememberSaveable { mutableStateOf(false) }
    var sandboxOverlayOpen by rememberSaveable { mutableStateOf(false) }
    var suggestionFillPulseKey by remember(conversation.id) { mutableIntStateOf(0) }
    var selectedSandboxIndex by rememberSaveable(conversation.id) { mutableStateOf<Int?>(null) }
    val activityStore: AgentToolActivityStore = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val agentSoulStore: AgentSoulStore = koinInject()
    val voiceSettingsStore: app.amber.feature.voice.VoiceSettingsStore = koinInject()
    val ttsPlayer: app.amber.feature.voice.AmberTtsPlayer = koinInject()
    val voiceCallManager: app.amber.feature.voice.VoiceCallSessionManager = koinInject()
    val ttsActiveMessageId by remember(ttsPlayer) {
        ttsPlayer.state.map { it.activeMessageId }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = ttsPlayer.state.value.activeMessageId)
    val voiceCallSlice by remember(voiceCallManager, conversation.id) {
        voiceCallManager.uiState
            .map { state ->
                ChatScaffoldVoiceSlice(
                    phase = state.phase,
                    presentationMode = state.presentationMode,
                    conversationId = state.conversationId,
                    realtimeCallId = state.realtimeCallId,
                    isMuted = state.isMuted,
                    showsChatTalkBar = state.showsChatTalkBar(conversation.id),
                )
            }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = voiceCallManager.uiState.value.let { state ->
            ChatScaffoldVoiceSlice(
                phase = state.phase,
                presentationMode = state.presentationMode,
                conversationId = state.conversationId,
                realtimeCallId = state.realtimeCallId,
                isMuted = state.isMuted,
                showsChatTalkBar = state.showsChatTalkBar(conversation.id),
            )
        },
    )
    val voiceVisualLaunchers = app.amber.feature.voice.rememberVoiceCallVisualLaunchers(
        conversationId = conversation.id,
        filesManager = koinInject(),
        callManager = voiceCallManager,
    )
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    var agentSoulSheetOpen by rememberSaveable { mutableStateOf(false) }
    var messageEditDraft by remember(conversation.id) { mutableStateOf<ChatMessageEditDraft?>(null) }
    val localAsyncTaskCoordinator: app.amber.core.service.LocalAsyncTaskCoordinator = koinInject()
    val stage = checkNotNull(LocalPersonalAgentStage.current)
    val dialogueRole = stage.dialogueRole
    val remoteGateway = dialogueRole?.let(macGatewayRepository::slot)
    val activeGatewayId = remoteGateway?.state?.value?.connection?.gatewayId
    val isCloudDialogueActive = remoteGateway != null
    val composerGeneration = stage.dialogueGeneration
    val cloudScope = rememberCoroutineScope()
    val conversationIdString = conversation.id.toString()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val sendStage = remember(conversationIdString) { ChatSendStageState() }
    val sendRevisionCounter = remember(conversationIdString) { AtomicLong(0L) }
    DisposableEffect(sendStage) {
        onDispose { sendStage.reset() }
    }
    LaunchedEffect(conversationIdString, remoteGateway, composerGeneration) {
        sendStage.reset()
        if (remoteGateway != null) {
            remoteGateway.bindActiveConversation(conversationIdString, composerGeneration)
        } else {
            localAsyncTaskCoordinator.bindActiveConversation(conversation.id)
        }
    }
    LaunchedEffect(remoteGateway, composerGeneration, conversationIdString, timelineLoadState.initialized, timelineLoadState.oldestLoadedIndex) {
        if (remoteGateway != null && timelineLoadState.initialized) {
            remoteGateway.reconcileFoldedReactions(conversationIdString)
        }
    }
    val segmented = setting.displaySetting.replyDeliveryMode == app.amber.core.settings.ReplyDeliveryMode.SEGMENTED_BLOCKS
    val activeTaskProgressFlow = remember(conversationIdString, remoteGateway, localAsyncTaskCoordinator, segmented) {
        val sourceFlow = remoteGateway?.cloudDialogueState ?: localAsyncTaskCoordinator.uiState
        sourceFlow.map { state ->
            state.inlineTaskProgress(conversationIdString, remote = remoteGateway != null, segmented = segmented)
        }.distinctUntilChanged()
    }
    val assistantProgressFlow = remember(vm.conversation, loadingJob, segmented, isCloudDialogueActive) {
        if (loadingJob != null && segmented && !isCloudDialogueActive) {
            vm.conversation.map { current ->
                current.messageNodes.lastOrNull()?.currentMessage?.inlineAssistantProgress()
            }.distinctUntilChanged()
        } else {
            kotlinx.coroutines.flow.flowOf(null)
        }
    }
    val hasActiveTaskProgressFlow = remember(activeTaskProgressFlow) {
        activeTaskProgressFlow.map { it != null }.distinctUntilChanged()
    }
    val hasActiveTaskProgress by hasActiveTaskProgressFlow.collectAsStateWithLifecycle(initialValue = false)
    val remoteDialogueUiFlow = remember(remoteGateway) {
        remoteGateway?.cloudDialogueState ?: kotlinx.coroutines.flow.flowOf(null)
    }
    val remoteDialogueUiState by remoteDialogueUiFlow.collectAsStateWithLifecycle(
        initialValue = remoteGateway?.cloudDialogueState?.value,
    )
    val remoteSupportsReplyRef = remoteDialogueUiState?.supportsReplyRef == true
    val remoteSupportsReaction = remoteDialogueUiState?.supportsReaction == true
    val animatedReactionKeys = remoteDialogueUiState?.recentlyAnimatedReactionKeys.orEmpty()
    val fallbackProcessingStatus = stringResource(R.string.chat_inline_status_preparing_reply)
    val inlineStatusActive = loadingJob != null || hasActiveTaskProgress
    val pacedProcessingStatusState = rememberPacedInlineStatusState(
        loading = loadingJob != null,
        processingStatusFlow = vm.processingStatus,
        livingStatusFlow = vm.livingStatus,
        activeTaskProgressFlow = activeTaskProgressFlow,
        assistantProgressFlow = assistantProgressFlow,
        isCloudDialogueActive = isCloudDialogueActive,
        fallbackStatus = fallbackProcessingStatus,
        resetKey = conversation.id to composerGeneration,
    )
    val pacedProcessingStatusProvider = remember(pacedProcessingStatusState) {
        { pacedProcessingStatusState.value }
    }
    val liveSandboxActivity by activityStore.sandboxActivity.collectAsStateWithLifecycle()
    val localScreenRuns by remember(localAsyncTaskCoordinator) {
        localAsyncTaskCoordinator.uiState.map { state ->
            state.tasks.filter { it.executorKind == VIRTUAL_SCREEN_EXECUTOR }
                .associate { it.workItemId to it.conversationId }
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val sandboxProjection = rememberChatSandboxProjection(
        conversation = conversation,
        conversationFlow = vm.conversation,
        loading = loadingJob != null,
        processingStatus = processingStatus,
        previewMode = setting.agentRuntime.operationPreviewMode,
        virtualDisplayWindowMode = setting.agentRuntime.virtualDisplayWindowMode,
        liveSandboxActivity = liveSandboxActivity,
        resourceContext = resourceContext,
        localeTag = localeTag,
        screenOwners = localScreenRuns,
        isInlineSplitPane = app.amber.feature.ui.adaptive.isInlineSplitPaneLayout(stage.shellLayout),
        forceFloating = voiceCallSlice.phase.isActive,
        processingStatusFlow = vm.processingStatus,
    )
    val sandboxTimeline = sandboxProjection.timeline
    val scopedLiveSandboxActivity = sandboxProjection.scopedLiveActivity
    val activeConversationPendingApprovalFlow = remember(vm.conversation, conversation.id) {
        val conversationId = conversation.id
        vm.conversation
            .map { conv ->
                if (conv.id != conversationId) return@map false
                conv.messageNodes.lastOrNull()?.currentMessage?.parts.orEmpty()
                    .any { it is UIMessagePart.Tool && !it.isExecuted && it.isPending }
            }
            .distinctUntilChanged()
    }
    val activeExecutingToolsFlow = remember(activityStore, conversationIdString) {
        activityStore.activeExecutingToolsFlow(conversationIdString)
    }
    val latestSandboxIndex = sandboxTimeline.lastIndex
    val currentSandboxIndex = selectedSandboxIndex
        ?.takeIf { latestSandboxIndex >= 0 }
        ?.coerceIn(0, latestSandboxIndex)
        ?: latestSandboxIndex
    val sandboxActivity = sandboxTimeline.getOrNull(currentSandboxIndex)
    val canCancelSandbox = sandboxActivity?.canCancel == true && (sandboxProjection.virtualRunId != null || loadingJob != null)
    val canPreviewPrevious = currentSandboxIndex > 0
    val canPreviewNext = currentSandboxIndex >= 0 && currentSandboxIndex < latestSandboxIndex
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    var keyboardDismissRequested by remember(conversation.id) { mutableStateOf(false) }
    fun requestDismissKeyboard() {
        if (imeInsets.getBottom(density) > 0) {
            // Hide via native WindowInsetsController first; clearFocus() runs silently
            // once !imeVisible so Android/HyperOS native IME close spring never stutters.
            keyboardDismissRequested = true
            keyboardController?.hide()
        } else {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
    fun stopGeneration() {
        requestDismissKeyboard()
        vm.stopGeneration()
    }
    val inputActions = remember(inputState, inputSubmissionOwner) {
        ChatPageInputActions(
            input = inputState,
            submission = inputSubmissionOwner,
            configurationIssue = configurationIssue,
            generating = loadingJob != null,
            cloudDialogueMode = isCloudDialogueActive,
            conversationId = conversationIdString,
            sendStage = sendStage,
            showError = {},
            sendMessage = { _, _, _, _, _ -> null },
            editMessage = vm::handleMessageEdit,
        )
    }
    inputActions.update(
        configurationIssue = configurationIssue,
        generating = loadingJob != null,
        cloudDialogueMode = isCloudDialogueActive,
        conversationId = conversationIdString,
        sendStage = sendStage,
        isFollowupTargetActive = {
            if (remoteGateway != null) {
                remoteGateway.cloudDialogueState.value.resolvedFollowupTarget(conversationIdString) != null
            } else {
                vm.pendingUserMessages.value.isNotEmpty() ||
                    localAsyncTaskCoordinator.resolvedFollowupTarget(conversation.id) != null ||
                    localAsyncTaskCoordinator.uiState.value.activeTasksForConversation(conversationIdString)
                        .any { it.executorKind != VIRTUAL_SCREEN_EXECUTOR }
            }
        },
        nextSendRevision = { sendRevisionCounter.incrementAndGet() },
        hideKeyboard = ::requestDismissKeyboard,
        showError = { messageRes ->
            toaster.show(context.getString(messageRes), type = ToastType.Error)
        },
        sendMessage = send@{ parts, answer, queueMode, messageId, activeReplyDraft ->
            if (dialogueRole != stageDialogueRole(macGatewayRepository.selectedDialogueRole.value, stage.activeSpecialistBot,
                    conversationIdString, stage.mainConversationId)) {
                return@send null
            }
            val guardResult = evaluateReplySendGuard(
                draft = activeReplyDraft,
                conversationId = conversationIdString,
                isCloudHost = remoteGateway != null,
                cloudSupportsReplyRef = remoteSupportsReplyRef,
                gatewayId = remoteGateway?.state?.value?.connection?.gatewayId,
            )
            when (guardResult) {
                ReplySendGuardResult.BLOCKED_LOCAL_QUOTE_ON_CLOUD -> {
                    toaster.show(context.getString(app.amber.agent.R.string.chat_reply_cloud_local_blocked), type = ToastType.Error)
                    return@send null
                }
                ReplySendGuardResult.BLOCKED_CLOUD_SERVER_UNSUPPORTED -> {
                    toaster.show(context.getString(app.amber.agent.R.string.chat_reply_cloud_unsupported), type = ToastType.Error)
                    return@send null
                }
                ReplySendGuardResult.BLOCKED_CONVERSATION_MISMATCH -> return@send null
                ReplySendGuardResult.ALLOWED -> Unit
            }
            val replyToPayload = activeReplyDraft?.replyTo
            if (remoteGateway != null) {
                val rawText = CloudDialogueAttachmentUploader.extractRawText(parts)
                val hasAttachments = CloudDialogueAttachmentUploader.hasMediaAttachments(parts)
                if ((rawText.isEmpty() && !hasAttachments) ||
                    composerGeneration != remoteGateway.connectionGeneration.value
                ) {
                    null
                } else {
                    val followupTarget = remoteGateway.cloudDialogueState.value
                        .resolvedFollowupTarget(conversationIdString)
                    val admitted = CompletableDeferred<Boolean>()
                    cloudScope.launch {
                        try {
                            if (dialogueRole != macGatewayRepository.selectedDialogueRole.value) return@launch
                            if (dialogueRole == GatewayEndpointRole.MAC) {
                                val cloud = macGatewayRepository.slot(GatewayEndpointRole.CLOUD)
                                val cloudGeneration = cloud.connectionGeneration.value
                                if (cloud.state.value.connection != null && !macGatewayRepository.shouldPreferCloudForMac()) {
                                    try {
                                        cloud.listPairedDeviceCapabilities(cloudGeneration)
                                    } catch (_: MacGatewayException) {
                                        // The existing Mac pairing can still accept the message.
                                    }
                                }
                                if (dialogueRole != macGatewayRepository.selectedDialogueRole.value) return@launch
                                val mac = macGatewayRepository.onlineCloudMacDevice(requireTaskConsent = true)
                                if (mac != null && macGatewayRepository.shouldPreferCloudForMac()) {
                                    cloud.sendComposerMacTask(
                                        mac, conversationIdString, parts, messageId.toString(), replyToPayload, cloudGeneration,
                                    )
                                    admitted.complete(true)
                                    return@launch
                                }
                            }
                            if (!remoteGateway.state.value.isCloudDialogueActive) return@launch
                            val prepared = if (hasAttachments) {
                                CloudDialogueAttachmentUploader.prepare(
                                    context = context,
                                    conversationId = conversationIdString,
                                    parts = parts,
                                    gateway = remoteGateway,
                                    expectedGeneration = composerGeneration,
                                )
                            } else {
                                PreparedCloudDialoguePayload(
                                    effectiveText = rawText,
                                    attachments = emptyList(),
                                    localParts = parts,
                                )
                            }
                            if (dialogueRole != macGatewayRepository.selectedDialogueRole.value) return@launch
                            if (followupTarget != null) {
                                remoteGateway.sendCloudFollowup(
                                    conversationId = conversationIdString,
                                    workItemId = followupTarget.workItemId,
                                    text = prepared.effectiveText,
                                    requestId = messageId.toString(),
                                    replyTo = replyToPayload,
                                    expectedConnectionGeneration = composerGeneration,
                                    attachments = prepared.attachments,
                                    localParts = prepared.localParts.takeIf { hasAttachments },
                                    onLocalEcho = { admitted.complete(true) },
                                )
                            } else {
                                remoteGateway.sendCloudMessage(
                                    conversationId = conversationIdString,
                                    text = prepared.effectiveText,
                                    requestId = messageId.toString(),
                                    replyTo = replyToPayload,
                                    expectedConnectionGeneration = composerGeneration,
                                    attachments = prepared.attachments,
                                    localParts = prepared.localParts.takeIf { hasAttachments },
                                    onLocalEcho = { admitted.complete(true) },
                                )
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            val fallback = context.getString(app.amber.agent.R.string.error_title_send_message)
                            val message = when {
                                !hasAttachments -> fallback
                                error is MacGatewayException.Server && error.message == "dialogue_attachments_unavailable" ->
                                    "当前对话主机还不支持附件"
                                error is IllegalArgumentException -> error.message ?: fallback
                                else -> "附件发送失败，请重试"
                            }
                            toaster.show(message, type = ToastType.Error)
                        }
                    }.invokeOnCompletion { admitted.complete(false) }
                    admitted
                }
            } else if (vm.handleMessageSend(parts, answer, queueMode, messageId, replyTo = replyToPayload)) {
                CompletableDeferred(true)
            } else {
                null
            }
        },
        editMessage = vm::handleMessageEdit,
    )

    if (ChatPerfTrace.enabled || app.amber.agent.BuildConfig.BUILD_TYPE == "perffixture") {
        DisposableEffect(inputActions, conversation.id, focusManager) {
            ChatPerfCommandBridge.sendText = { text ->
                val parts = listOf(app.amber.ai.ui.UIMessagePart.Text(text))
                var accepted: Boolean? = null
                cloudScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    accepted = inputActions.send(PendingUserMessageMode.FOLLOWUP, parts)
                }
                accepted ?: true
            }
            ChatPerfCommandBridge.stopGeneration = {
                vm.stopGeneration()
                true
            }
            ChatPerfCommandBridge.snapshot = {
                "conversation=${conversation.id} nodes=${conversation.messageNodes.size}" +
                    " loading=${loadingJob != null}"
            }
            ChatPerfCommandBridge.clearFocus = {
                focusManager.clearFocus(force = true)
                true
            }
            onDispose {
                ChatPerfCommandBridge.sendText = null
                ChatPerfCommandBridge.stopGeneration = null
                ChatPerfCommandBridge.snapshot = null
                ChatPerfCommandBridge.clearFocus = null
            }
        }
    }

    LaunchedEffect(sandboxTimeline.size, sandboxTimeline.lastOrNull()?.toolCallId) {
        if (sandboxActivity == null) {
            sandboxOverlayOpen = false
        }
        if (latestSandboxIndex < 0 && selectedSandboxIndex != null) {
            selectedSandboxIndex = null
        }
    }

    val cloudSlot = remember(macGatewayRepository) {
        macGatewayRepository.slot(app.amber.feature.macgateway.GatewayEndpointRole.CLOUD)
    }
    val cloudGatewayState by cloudSlot.state.collectAsStateWithLifecycle()
    val cloudConfigState by cloudSlot.cloudConfigurationState.collectAsStateWithLifecycle()
    val crossDeviceFeatures by cloudSlot.crossDeviceFeatures.collectAsStateWithLifecycle()
    val allApprovals by macGatewayRepository.crossDeviceApprovals.collectAsStateWithLifecycle()
    val deviceTasks by cloudSlot.deviceTasks.collectAsStateWithLifecycle()
    val chatTasks = remember(deviceTasks, conversationIdString) { deviceTasks.values.tasksForChat(conversationIdString) }
    val crossDeviceApprovals = remember(allApprovals, deviceTasks, conversationIdString, cloudGatewayState.generation) {
        allApprovals.filter {
            it.belongsInChat(conversationIdString, cloudGatewayState.connection?.deviceId, deviceTasks.values)
        }
    }
    var taskPanelOpen by remember(conversation.id, cloudGatewayState.generation) { mutableStateOf(false) }
    var selectedTaskId by remember(conversation.id, cloudGatewayState.generation) { mutableStateOf<String?>(null) }
    val activeTask = chatTasks.firstOrNull { it.id == selectedTaskId } ?: chatTasks.firstOrNull()
    LaunchedEffect(activeTask?.id) {
        if (activeTask == null) taskPanelOpen = false
        if (activeTask?.id != selectedTaskId) selectedTaskId = null
    }
    val crossDeviceHandoffs by macGatewayRepository.crossDeviceHandoffs.collectAsStateWithLifecycle()
    val incomingRelayItems by macGatewayRepository.incomingRelayItems.collectAsStateWithLifecycle()
    val remoteCheckpoints by macGatewayRepository.remoteCheckpoints.collectAsStateWithLifecycle()
    var continuityNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(crossDeviceHandoffs, incomingRelayItems, remoteCheckpoints, crossDeviceApprovals) {
        val expirations = buildList {
            crossDeviceHandoffs.forEach { add(it.item.expiresAtMs) }
            incomingRelayItems.forEach { if (it.expiresAtMs > 0L) add(it.expiresAtMs) }
            remoteCheckpoints.forEach {
                add(it.updatedAtMs + app.amber.feature.macgateway.CrossDeviceContinuityContract.FRESH_CHECKPOINT_WINDOW_MS + 1L)
                if (it.expiresAtMs > 0L) add(it.expiresAtMs)
            }
            crossDeviceApprovals.forEach { it.item.expiresAtMs?.let(::add) }
        }.distinct().sorted()
        continuityNowMs = System.currentTimeMillis()
        for (expiry in expirations) {
            val remaining = expiry - System.currentTimeMillis()
            if (remaining > 0L) delay(remaining)
            continuityNowMs = System.currentTimeMillis()
        }
    }
    val latestWhisper by macGatewayRepository.latestWhisper.collectAsStateWithLifecycle()
    val activeVirtualDisplayRuns by app.amber.core.automation.display.VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    LaunchedEffect(context) {
        app.amber.feature.macgateway.HandoffOriginStore.load(context)
        app.amber.feature.macgateway.CrossDeviceContinuityStore.load(context)
    }
    var handoffDevicePickerChoices by remember(conversation.id) {
        mutableStateOf<List<app.amber.feature.macgateway.DeviceCapabilitiesSnapshot>?>(null)
    }
    var wave2OverlayBusy by remember { mutableStateOf(false) }
    var dismissedTopRightKeys by remember(conversation.id) { mutableStateOf<Set<String>>(emptySet()) }
    var continuityPreviewCandidate by remember(conversation.id, cloudGatewayState.generation) { mutableStateOf<ContinuityCandidate?>(null) }
    var whisperPanelCandidate by remember(conversation.id) { mutableStateOf<WhisperCandidate?>(null) }
    var quickExportOpen by remember(conversation.id) { mutableStateOf(false) }
    var returnDew by remember(conversation.id) { mutableStateOf<ReturnDewPayload?>(null) }
    var lastSeenClipboardHash by remember { mutableStateOf<Int?>(null) }
    var lastSeenScreenshotUri by remember { mutableStateOf<String?>(null) }
    var returnDewTextBaseline by remember(conversation.id) { mutableStateOf("") }
    var userTypedSinceDew by remember(conversation.id) { mutableStateOf(false) }
    var recentVoiceCallDurationSec by remember(conversation.id) { mutableStateOf<Int?>(null) }
    LaunchedEffect(voiceCallManager, conversation.id) {
        var wasVoiceCallActive = false
        var peakVoiceCallDurationSec = 0
        voiceCallManager.uiState
            .map { it.phase.isActive to it.durationSeconds }
            .distinctUntilChanged()
            .collect { (isActive, durationSeconds) ->
                if (isActive) {
                    wasVoiceCallActive = true
                    peakVoiceCallDurationSec = maxOf(peakVoiceCallDurationSec, durationSeconds)
                } else if (wasVoiceCallActive) {
                    wasVoiceCallActive = false
                    if (peakVoiceCallDurationSec > ChatTopRightDynamicSlotResolver.VOICE_CALL_SUMMARY_MIN_SEC) {
                        recentVoiceCallDurationSec = peakVoiceCallDurationSec
                    }
                    peakVoiceCallDurationSec = 0
                }
            }
    }
    val isCloudHostSelected = dialogueRole == app.amber.feature.macgateway.GatewayEndpointRole.CLOUD
    val isMacHostSelected = dialogueRole == app.amber.feature.macgateway.GatewayEndpointRole.MAC
    val effectiveModelDialogueRole = dialogueRole
    LaunchedEffect(
        isCloudHostSelected,
        cloudGatewayState.connection?.gatewayId,
        cloudGatewayState.generation,
    ) {
        val conn = cloudGatewayState.connection
        if (isCloudHostSelected && conn != null) {
            val current = cloudSlot.cloudConfigurationState.value
            if (!current.loading && (current.gatewayId != conn.gatewayId || current.configuration == null)) {
                cloudSlot.refreshCloudConfiguration()
            }
        }
    }
    val canChooseChatModel = when {
        dialogueRole == null -> true
        isCloudHostSelected -> cloudGatewayState.connection != null
        isMacHostSelected -> true
        else -> false
    }
    val composerModelLabelOverride = remember(effectiveModelDialogueRole, cloudConfigState) {
        app.amber.feature.ui.components.ai.resolveComposerModelButtonLabel(
            dialogueRole = effectiveModelDialogueRole,
            cloudConfigState = cloudConfigState,
        )
    }
    val showLocalFocusTools = effectiveModelDialogueRole == null
    val composerFocusRequester = remember(conversation.id) { FocusRequester() }
    var composerInputFocused by remember(conversation.id) { mutableStateOf(false) }
    var modelPickerOpen by remember(conversation.id, dialogueRole, canChooseChatModel) { mutableStateOf(false) }
    var modelPickerOpening by remember(conversation.id, dialogueRole, canChooseChatModel) { mutableStateOf(false) }
    var restoreKeyboardAfterModelPicker by remember(conversation.id, dialogueRole, canChooseChatModel) { mutableStateOf(false) }
    var modelSelectedDuringPicker by remember(conversation.id, dialogueRole, canChooseChatModel) { mutableStateOf(false) }
    var pendingRestoreKeyboard by remember(conversation.id, dialogueRole, canChooseChatModel) { mutableStateOf(false) }
    val windowInfo = LocalWindowInfo.current
    // NEVER read WindowInsets.isImeVisible or imeInsets.getBottom(density) in composition here:
    // ChatPageScaffold stays at 0 recompositions across IME show/hide transitions.
    val latestWindowFocused = rememberUpdatedState(windowInfo.isWindowFocused)
    val latestComposerInputFocused = rememberUpdatedState(composerInputFocused)
    val imeController = rememberChatImeInsetsController(
        listState = chatListState,
        sendStage = sendStage,
    )
    // Header island: recap panel, shelf panel, and timeline jumps they trigger.
    var recapOpen by rememberSaveable(conversation.id) { mutableStateOf(false) }
    var shelfOpen by rememberSaveable(conversation.id) { mutableStateOf(false) }
    // 产物架里点图片：直接看大图，而不是先跳到那条消息再找图。
    var shelfImagePreview by remember(conversation.id) { mutableStateOf<String?>(null) }
    var renameOpen by remember { mutableStateOf(false) }
    var jumpTarget by remember(conversation.id) { mutableStateOf<TimelineJumpTarget?>(null) }
    var jumpToLiveKey by remember(conversation.id) { mutableIntStateOf(0) }
    val timelineHighlight = remember(conversation.id) { TimelineHighlightState() }
    // Node count changes on every new message; roles never change in place, so counting
    // user nodes only when the count moves keeps this off the per-chunk streaming path.
    val recapEligibleFlow = remember(vm) {
        combine(
            vm.conversation
                .map { it.messageNodes }
                .distinctUntilChanged { old, new -> old.size == new.size }
                .map { nodes ->
                    nodes.count { node -> node.messages.getOrNull(node.selectIndex)?.role == MessageRole.USER }
                }
                .flowOn(Dispatchers.Default),
            vm.timelineLoadState,
            vm.recapState,
        ) { userCount, load, recap ->
            userCount >= RECAP_MIN_USER_MESSAGES ||
                (load.initialized && !load.isFullyLoaded && !recap.ineligible)
        }.distinctUntilChanged()
    }
    val recapEligible by recapEligibleFlow.collectAsStateWithLifecycle(initialValue = false)
    val activityCenter: app.amber.feature.runtime.ConversationActivityCenter = koinInject()
    val conversationStore: app.amber.core.service.ConversationStore = koinInject()
    val filesManager: app.amber.core.files.FilesManager = koinInject()
    val crossDeviceTools: app.amber.feature.tools.CrossDeviceTools = koinInject()
    val handoffCoordinator: app.amber.feature.macgateway.CrossDeviceHandoffCoordinator = koinInject()
    val presentationRevealTracker: app.amber.core.service.ConversationPresentationRevealTracker = koinInject()
    LaunchedEffect(conversation.id) {
        handoffCoordinator.setActiveConversation(conversation.id)
    }
    val activityLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(activityLifecycleOwner, presentationRevealTracker, conversation.id) {
        var mountLease: app.amber.core.service.ConversationPresentationRevealTracker.Lease? =
            if (activityLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                presentationRevealTracker.acquireMount(conversation.id)
            } else {
                null
            }
        val mountObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> {
                    if (mountLease == null) {
                        mountLease = presentationRevealTracker.acquireMount(conversation.id)
                    }
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    mountLease?.release()
                    mountLease = null
                    presentationRevealTracker.clearReveals(conversation.id)
                }
                else -> Unit
            }
        }
        activityLifecycleOwner.lifecycle.addObserver(mountObserver)
        onDispose {
            activityLifecycleOwner.lifecycle.removeObserver(mountObserver)
            mountLease?.release()
            mountLease = null
            presentationRevealTracker.clearReveals(conversation.id)
        }
    }
    // L2 15-20s Return Dew: detect fresh screenshot or high-intent clipboard text/URL on foreground return.
    DisposableEffect(activityLifecycleOwner, context, conversation.id) {
        var wasBackgrounded = false
        var captureJob: kotlinx.coroutines.Job? = null
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    wasBackgrounded = true
                    captureJob?.cancel()
                }
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
                    if (wasBackgrounded) {
                        wasBackgrounded = false
                        captureJob = cloudScope.launch {
                            val currentText = inputState.textContent.text.toString()
                            val captured = ReturnDewDetector.captureOnForegroundResume(
                                context = context,
                                lastSeenClipboardHash = lastSeenClipboardHash,
                                lastSeenScreenshotUri = lastSeenScreenshotUri,
                                currentComposerText = currentText,
                            )
                            if (captured != null && inputState.textContent.text.toString() == currentText) {
                                when (captured) {
                                    is ReturnDewPayload.ClipboardText -> lastSeenClipboardHash = captured.text.hashCode()
                                    is ReturnDewPayload.RecentScreenshot -> lastSeenScreenshotUri = captured.uri.toString()
                                }
                                returnDewTextBaseline = currentText
                                userTypedSinceDew = false
                                returnDew = captured
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        activityLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            captureJob?.cancel()
            activityLifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    LaunchedEffect(returnDew?.key) {
        val activeDew = returnDew ?: return@LaunchedEffect
        delay(ChatTopRightDynamicSlotResolver.RETURN_DEW_TTL_MS)
        if (returnDew?.key == activeDew.key) {
            returnDew = null
        }
    }
    LaunchedEffect(returnDew?.key, inputState) {
        if (returnDew == null) return@LaunchedEffect
        snapshotFlow { inputState.textContent.text.toString() }.collect { current ->
            if (current != returnDewTextBaseline) {
                userTypedSinceDew = true
                returnDew = null
            }
        }
    }
    LaunchedEffect(activityCenter, conversation.id, activityLifecycleOwner) {
        activityCenter.consumeWhileResumed(
            activityLifecycleOwner.lifecycle,
            conversation.id.toString(),
        )
    }
    // Phase 2 §2.2: when foreground SSE (`GET /v2/events/stream`) is connected, stop 10s inbox
    // polling; poll immediately on foreground resume and fall back to 10s polling only when SSE
    // returns 404 or stays disconnected > 5s.
    LaunchedEffect(macGatewayRepository, conversationStore, conversation.id, activityLifecycleOwner) {
        activityLifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            var firstTick = true
            while (true) {
                if (firstTick || macGatewayRepository.shouldFallbackInboxPoll()) {
                    try {
                        macGatewayRepository.pollAllCrossDeviceInboxes(fallbackOnly = !firstTick)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("CrossDeviceInbox", "Could not refresh the chat inbox", error)
                    }
                    firstTick = false
                }
                delay(app.amber.feature.macgateway.CrossDeviceUnifiedContract.FOREGROUND_INBOX_POLL_INTERVAL_MS)
            }
        }
    }
    // Auto-save and the visible card can request the same relay before either has published its file.
    val relayDownloads = remember(conversation.id) { mutableMapOf<String, Mutex>() }
    suspend fun downloadCrossDeviceFile(
        relayId: String,
        name: String,
        mimeType: String,
        destination: kotlin.uuid.Uuid,
        generation: Long = cloudSlot.connectionGeneration.value,
    ): Triple<java.io.File, String, String>? {
        suspend fun load() = withContext(Dispatchers.IO) {
            val fileId = java.util.UUID.nameUUIDFromBytes(relayId.toByteArray(Charsets.UTF_8))
            val initialSafeName = SafeMediaSourceResolver.ensureExtension(
                SafeMediaSourceResolver.sanitizeDisplayName(name), mimeType,
            )
            val dir = filesManager.getChatMediaDir(destination)
            val cached = java.io.File(dir, "${fileId}_$initialSafeName").takeIf { it.isFile }
                ?: dir.listFiles()?.firstOrNull { it.isFile && it.name.startsWith("${fileId}_") }
            if (cached != null) {
                val cachedName = cached.name.removePrefix("${fileId}_")
                return@withContext Triple(cached, cachedName, CrossDeviceInboxCardProjector.relayMimeType(mimeType, cachedName))
            }
            val direct = if (relayId.startsWith("peer-direct:")) {
                if (cloudSlot.state.value.connection == null) throw MacGatewayException.Unreachable()
                cloudSlot.peerDirectInboxFile(relayId, generation) ?: return@withContext null
            } else null
            val detail = if (direct == null) cloudSlot.getRelayItem(relayId, expectedGeneration = generation) else null
            val resolvedName = detail?.filename?.takeIf { it.isNotBlank() } ?: name
            val resolvedMime = CrossDeviceInboxCardProjector.relayMimeType(
                detail?.mimeType?.takeUnless { it.isBlank() || it.equals("application/octet-stream", true) } ?: mimeType,
                resolvedName,
                detail?.kind,
            )
            val safeName = SafeMediaSourceResolver.ensureExtension(
                SafeMediaSourceResolver.sanitizeDisplayName(resolvedName), resolvedMime,
            )
            val dest = java.io.File(dir, "${fileId}_$safeName")
            val staged = java.io.File.createTempFile("xdev-file-", ".tmp", dir)
            try {
                if (direct != null) {
                    direct.copyTo(staged, overwrite = true)
                } else {
                    val b64 = detail?.dataBase64?.takeIf { it.isNotBlank() } ?: return@withContext null
                    staged.writeBytes(app.amber.feature.macgateway.RelayContract.decodeBase64Capped(b64))
                }
                try {
                    filesManager.publishChatMediaFile(staged, dest)
                } catch (duplicate: java.nio.file.FileAlreadyExistsException) {
                    // A concurrent handoff can publish the identical relay in this directory.
                    if (!dest.isFile) throw duplicate
                }
                Triple(dest, safeName, resolvedMime)
            } finally {
                staged.delete()
            }
        }
        val lock = relayDownloads.getOrPut(relayId) { Mutex() }
        return try {
            lock.withLock { load() }
        } finally {
            if (!lock.isLocked) relayDownloads.remove(relayId, lock)
        }
    }

    // Reactively materialize approvals and relay files pushed via SSE or fallback poll.
    // Pending incoming handoffs auto-continue into the active conversation via CrossDeviceHandoffCoordinator.
    LaunchedEffect(crossDeviceApprovals, incomingRelayItems, conversation.id) {
        if (crossDeviceApprovals.isEmpty() && incomingRelayItems.isEmpty()) {
            return@LaunchedEffect
        }
        runCatching {
            CrossDeviceInboxCardProjector.materializeIntoConversation(
                conversationStore = conversationStore,
                conversationId = conversation.id,
                approvals = crossDeviceApprovals,
                handoffs = emptyList(),
                relayItems = incomingRelayItems,
                persistImageRelay = { item ->
                    try {
                        val downloaded = downloadCrossDeviceFile(
                            relayId = item.id,
                            name = item.filename.orEmpty().ifBlank { "image.jpg" },
                            mimeType = CrossDeviceInboxCardProjector.relayMimeType(item.mimeType, item.filename, item.kind),
                            destination = conversation.id,
                        )
                        if (downloaded == null) {
                            app.amber.feature.macgateway.RelayFilePersistResult.Expired
                        } else {
                            val (file, resolvedName, resolvedMime) = downloaded
                            app.amber.feature.macgateway.RelayFilePersistResult.Ready(
                                app.amber.feature.macgateway.PersistedRelayFile(
                                    localUri = android.net.Uri.fromFile(file).toString(),
                                    name = resolvedName,
                                    mimeType = resolvedMime,
                                    sizeBytes = withContext(Dispatchers.IO) { file.length() },
                                ),
                            )
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (isCrossDeviceRelayExpiredError(error)) {
                            app.amber.feature.macgateway.RelayFilePersistResult.Expired
                        } else {
                            app.amber.feature.macgateway.RelayFilePersistResult.TransientFailure
                        }
                    }
                },
            )
        }
    }
    // Phase 2 §2.2: update materialized approval card status when resolved remotely via SSE.
    LaunchedEffect(macGatewayRepository, conversationStore, conversation.id) {
        macGatewayRepository.resolvedApprovalEvents.collect { resolved ->
            val currentCards = conversationStore.getConversationFlowOrNull(conversation.id)
                ?.value?.messageNodes.orEmpty()
                .flatMap { it.currentMessage.parts }
                .filterIsInstance<UIMessagePart.CrossDeviceCard>()
                .filter { card ->
                    card.kind == app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_KIND_APPROVAL &&
                        (card.payload["requestId"] as? kotlinx.serialization.json.JsonPrimitive)?.content == resolved.id
                }
            val nextStatus = when (resolved.status.lowercase()) {
                CrossDeviceWave2Contract.STATUS_APPROVED,
                CrossDeviceWave2Contract.STATUS_ANSWERED,
                CrossDeviceWave2Contract.STATUS_ALREADY_RESOLVED,
                -> app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_DONE
                "expired" -> app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED
                else -> app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_FAILED
            }
            currentCards.forEach { card ->
                runCatching { conversationStore.upsertCrossDeviceCard(conversation.id, card.copy(status = nextStatus)) }
            }
        }
    }
    LaunchedEffect(resolvedNodeId, jumpTarget, jumpToLiveKey) {
        if (resolvedNodeId != null || jumpTarget != null || jumpToLiveKey > 0) {
            sendStage.reset()
        }
    }
    LaunchedEffect(jumpToLiveKey) {
        if (jumpToLiveKey > 0) {
            previewMode = false
            // reverseLayout: lazy index 0 is the visual bottom (newest content).
            chatListState.animateScrollToItem(0)
        }
    }
    var workspaceSheetOpen by rememberSaveable { mutableStateOf(false) }
    val shellLayout = stage.shellLayout
    val stageController = stage.stageController
    val stageState = stageController?.state ?: app.amber.feature.ui.adaptive.ChatStageState()
    val isWideStage = stageController != null && shellLayout.stageMode != app.amber.feature.ui.adaptive.StageMode.SHEET
    val isInlineSplitPane = isWideStage && app.amber.feature.ui.adaptive.isInlineSplitPaneLayout(shellLayout)
    val isInlineStageOpen = isInlineSplitPane && stageState.isOpen
    val hideTopBarPersonaAvatar = app.amber.feature.ui.adaptive.shouldHideTopBarPersonaAvatar(shellLayout, stageState)
    val targetConversationOffsetXDp = app.amber.feature.ui.adaptive.conversationOffsetX(shellLayout, isInlineStageOpen)
    val effectiveReadingWidthDp = app.amber.feature.ui.adaptive.effectiveReadingWidthDp(shellLayout, isInlineStageOpen)
    val animatedOffsetXPxState = animateFloatAsState(
        targetValue = if (isInlineSplitPane) 0f else with(density) { targetConversationOffsetXDp.dp.toPx() },
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "foldableConvOffsetX",
    )
    val animatedTrailingEndInsetPxState = animateFloatAsState(
        targetValue = if (!isInlineSplitPane && isInlineStageOpen) with(density) { shellLayout.stageWidthDp.dp.toPx() } else 0f,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "foldableTopTrailingInset",
    )
    val foldableShellContext = remember(
        shellLayout,
        isInlineStageOpen,
        targetConversationOffsetXDp,
        effectiveReadingWidthDp,
    ) {
        app.amber.feature.ui.adaptive.FoldableShellContext(
            layout = shellLayout,
            inlineStageOpen = isInlineStageOpen,
            conversationOffsetXDp = targetConversationOffsetXDp,
            effectiveReadingWidthDp = effectiveReadingWidthDp,
        )
    }
    var selectedStageArtifact by rememberSaveable(conversation.id, stateSaver = stageArtifactSaver) {
        mutableStateOf<ShelfItem?>(null)
    }

    val shelfCaptures = koinInject<app.amber.core.automation.ScreenProcessCaptures>()
    val shelfSavedRevision by shelfCaptures.savedRevision.collectAsStateWithLifecycle()
    val shelfNodeCountFlow = remember(vm.conversation) {
        vm.conversation.map { it.id to it.messageNodes.size }.distinctUntilChanged()
    }
    val shelfNodeCountKey by shelfNodeCountFlow.collectAsStateWithLifecycle(
        initialValue = vm.conversation.value.let { it.id to it.messageNodes.size },
    )
    val observedShelfItems by produceState<List<ShelfItem>?>(
        initialValue = null,
        shelfNodeCountKey,
        shelfSavedRevision,
        loadingJob != null,
        setting.agentRuntime.generativeUi,
    ) {
        val snapshot = vm.conversation.value
        value = if (snapshot.messageNodes.isEmpty()) {
            emptyList()
        } else {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                snapshot.collectShelfItems(setting.agentRuntime.generativeUi, shelfCaptures.savedImages())
            }
        }
    }
    val observedShelfCount = observedShelfItems?.size
    val shelfItemCount = observedShelfCount ?: 0
    val offscreenHighValueArtifact by remember(observedShelfItems, conversation.messageNodes.size) {
        androidx.compose.runtime.derivedStateOf {
            val items = observedShelfItems.orEmpty()
            val visibleKeys = chatListState.layoutInfo.visibleItemsInfo
                .map { it.key.toString() }
                .toSet()
            ChatTopRightDynamicSlotResolver.findOffscreenHighValueArtifact(
                shelfItems = items,
                visibleKeyStrings = visibleKeys,
                hasMessages = conversation.messageNodes.isNotEmpty(),
            )
        }
    }
    var lastObservedShelfCount by remember(conversation.id) { mutableStateOf<Int?>(null) }
    LaunchedEffect(observedShelfCount, isWideStage, stageState.isOpen, conversation.id) {
        val count = observedShelfCount ?: return@LaunchedEffect
        val prev = lastObservedShelfCount
        lastObservedShelfCount = count
        if (prev != null && count > prev && isWideStage && !stageController!!.state.isOpen) {
            stageController.markUnseen(
                app.amber.feature.ui.adaptive.StageContentKind.ARTIFACTS,
                count - prev,
            )
        }
    }

    // Reconcile fold/unfold transitions across SHEET <-> OVERLAY <-> INLINE
    LaunchedEffect(shellLayout.stageMode, stageController) {
        val controller = stageController ?: return@LaunchedEffect
        val prevMode = controller.state.lastStageMode
        if (prevMode == shellLayout.stageMode) return@LaunchedEffect

        val currentBottom = when (stage.activeBottomTab) {
            app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CHAT ->
                app.amber.feature.ui.adaptive.StageBottomTab.CHAT
            app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.TASKS ->
                app.amber.feature.ui.adaptive.StageBottomTab.TASKS
            app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CENTER ->
                app.amber.feature.ui.adaptive.StageBottomTab.CENTER
        }
        val result = controller.reconcileTransition(
            nextMode = shellLayout.stageMode,
            snapshot = app.amber.feature.ui.adaptive.StageMigrationSnapshot(
                bottomTab = currentBottom,
                shelfOpen = shelfOpen,
                recapOpen = recapOpen,
                sandboxOpen = sandboxOverlayOpen,
                workspaceOpen = workspaceSheetOpen,
            ),
        )
        workspaceSheetOpen = result.keepWorkspaceOpen
        if (result.clearPinOnlyOverlays) {
            shelfOpen = false
            recapOpen = false
            sandboxOverlayOpen = false
            selectedStageArtifact = null
            stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CHAT)
        } else {
            result.nextBottomTab?.let { target ->
                val mapped = when (target) {
                    app.amber.feature.ui.adaptive.StageBottomTab.CHAT ->
                        app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CHAT
                    app.amber.feature.ui.adaptive.StageBottomTab.TASKS ->
                        app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.TASKS
                    app.amber.feature.ui.adaptive.StageBottomTab.CENTER ->
                        app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CENTER
                }
                stage.onSyncBottomTab(mapped)
            }
            if (shellLayout.stageMode == app.amber.feature.ui.adaptive.StageMode.SHEET) {
                shelfOpen = result.keepShelfOpen
                recapOpen = result.keepRecapOpen
                sandboxOverlayOpen = result.keepSandboxOpen
                selectedStageArtifact = null
            } else {
                shelfOpen = false
                recapOpen = false
                sandboxOverlayOpen = false
            }
        }
    }

    val floatingTopInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() +
        app.amber.feature.ui.pages.personalagent.personalAgentTopChromeHeight(
            compactHeader = shellLayout.compactHeader,
            hideCenterPersonaAvatar = hideTopBarPersonaAvatar,
        )
    val personalAgentStartSuggestions = if (conversation.messageNodes.isEmpty()) {
        rememberChatStartSuggestions(vm, setting).value
    } else {
        emptyList()
    }
    fun closeHeaderPanels() {
        taskPanelOpen = false
        selectedTaskId = null
        recapOpen = false
        shelfOpen = false
    }
    fun toggleShelf() {
        if (isInlineSplitPane) {
            requestDismissKeyboard()
            val controller = stageController ?: return
            val showingPersonaArtifacts = controller.state.content == app.amber.feature.ui.adaptive.StageContentKind.PERSONA &&
                controller.state.personaTab == app.amber.feature.ui.adaptive.PersonaStageTab.ARTIFACTS
            if (showingPersonaArtifacts || controller.state.content == app.amber.feature.ui.adaptive.StageContentKind.ARTIFACTS) {
                selectedStageArtifact = null
                controller.close()
                stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CHAT)
            } else {
                selectedStageArtifact = null
                controller.openPersona(
                    tab = app.amber.feature.ui.adaptive.PersonaStageTab.ARTIFACTS,
                    byUser = true,
                    stageMode = shellLayout.stageMode,
                )
                if (controller.state.pinnedOnExpanded) stage.onPersistPinPreference()
            }
            return
        }
        if (isWideStage) {
            requestDismissKeyboard()
            val controller = stageController!!
            if (controller.state.content == app.amber.feature.ui.adaptive.StageContentKind.ARTIFACTS) {
                selectedStageArtifact = null
                controller.close()
            } else {
                selectedStageArtifact = null
                controller.openArtifact(
                    subKind = app.amber.feature.ui.adaptive.StageArtifactSubKind.SHELF,
                    byUser = true,
                    stageMode = shellLayout.stageMode,
                )
                if (controller.state.pinnedOnExpanded) stage.onPersistPinPreference()
            }
            return
        }
        if (shelfOpen) {
            shelfOpen = false
        } else {
            recapOpen = false
            requestDismissKeyboard()
            shelfOpen = true
        }
    }
    val modeOverlayOpen = stage.isModeOverlayOpen
    LaunchedEffect(modeOverlayOpen) {
        if (modeOverlayOpen) {
            closeHeaderPanels()
            keyboardDismissRequested = false
            modelPickerOpening = false
            restoreKeyboardAfterModelPicker = false
            modelSelectedDuringPicker = false
            pendingRestoreKeyboard = false
            modelPickerOpen = false
            requestDismissKeyboard()
        }
    }
    LaunchedEffect(keyboardDismissRequested) {
        if (!keyboardDismissRequested) return@LaunchedEffect
        var sawTargetZero = false
        snapshotFlow {
            imeInsets.getBottom(density) to imeTargetInsets.getBottom(density)
        }.first { (bottom, target) ->
            if (target == 0) sawTargetZero = true
            if (sawTargetZero && target > 0) {
                // User tapped back into the already-focused composer mid-dismiss; abort focus clear.
                keyboardDismissRequested = false
                return@first true
            }
            bottom == 0
        }
        if (keyboardDismissRequested) {
            focusManager.clearFocus(force = true)
            keyboardDismissRequested = false
        }
    }
    LaunchedEffect(modelPickerOpening) {
        if (!modelPickerOpening) return@LaunchedEffect
        // Let the native soft keyboard close uninterrupted before clearing focus and raising the
        // bottom sheet so the two windows never fight or stutter.
        snapshotFlow { imeInsets.getBottom(density) }.first { it == 0 }
        focusManager.clearFocus(force = true)
        if (modelPickerOpening) {
            modelPickerOpening = false
            modelPickerOpen = true
        }
    }
    LaunchedEffect(pendingRestoreKeyboard, modelPickerOpen) {
        if (!pendingRestoreKeyboard || modelPickerOpen) return@LaunchedEffect
        // Wait for the ModalBottomSheet dialog window to detach so InputMethodManager accepts
        // the show request on the first try.
        withTimeoutOrNull(260L) {
            snapshotFlow { latestWindowFocused.value }.first { it }
        }
        delay(36L)
        try {
            keyboardDismissRequested = false
            composerFocusRequester.requestFocus()
            keyboardController?.show()
        } finally {
            pendingRestoreKeyboard = false
        }
    }
    fun openModelPicker() {
        if (effectiveModelDialogueRole == app.amber.feature.macgateway.GatewayEndpointRole.MAC) {
            toaster.show("Mac 端模型由 Mac 端配置管理")
            return
        }
        if (modelPickerOpen || modelPickerOpening) return
        if (effectiveModelDialogueRole == app.amber.feature.macgateway.GatewayEndpointRole.CLOUD) {
            val conn = cloudGatewayState.connection
            val current = cloudSlot.cloudConfigurationState.value
            if (conn != null && !current.loading && (current.configuration == null || current.error != null)) {
                cloudScope.launch { cloudSlot.refreshCloudConfiguration(force = true) }
            }
        }
        closeHeaderPanels()
        val wasKeyboardActive = composerInputFocused || imeInsets.getBottom(density) > 0
        restoreKeyboardAfterModelPicker = wasKeyboardActive
        modelSelectedDuringPicker = false
        pendingRestoreKeyboard = false
        keyboardDismissRequested = false
        if (wasKeyboardActive && imeInsets.getBottom(density) > 0) {
            // Hide keyboard first via WindowInsetsController WITHOUT tearing down InputConnection
            // via clearFocus(), preserving the native 120Hz close animation.
            modelPickerOpening = true
            keyboardController?.hide()
        } else {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            modelPickerOpen = true
        }
    }
    fun toggleRecap() {
        if (isWideStage) {
            requestDismissKeyboard()
            val controller = stageController!!
            if (controller.state.content == app.amber.feature.ui.adaptive.StageContentKind.RECAP) {
                controller.close()
            } else {
                vm.requestRecap()
                controller.open(
                    app.amber.feature.ui.adaptive.StageContentKind.RECAP,
                    byUser = true,
                    stageMode = shellLayout.stageMode,
                )
            }
            return
        }
        if (recapOpen) {
            recapOpen = false
        } else {
            closeHeaderPanels()
            recapOpen = true
            vm.requestRecap()
        }
    }
    fun openPersonaEntry() {
        if (isWideStage) {
            requestDismissKeyboard()
            val controller = stageController!!
            if (controller.state.content == app.amber.feature.ui.adaptive.StageContentKind.PERSONA) {
                controller.close()
                stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CHAT)
            } else {
                controller.openPersona(byUser = true, stageMode = shellLayout.stageMode)
                if (controller.state.pinnedOnExpanded) stage.onPersistPinPreference()
            }
            return
        }
        closeHeaderPanels()
        val bot = stage.activeSpecialistBot
        if (bot != null) {
            stage.onOpenSpecialistBotEditor(bot)
        } else {
            agentSoulSheetOpen = true
        }
    }
    fun openPersonaEditorDirect() {
        val bot = stage.activeSpecialistBot
        if (bot != null) {
            stage.onOpenSpecialistBotEditor(bot)
        } else {
            agentSoulSheetOpen = true
        }
    }
    fun openWorkspaceEntry() {
        closeHeaderPanels()
        if (isWideStage) {
            requestDismissKeyboard()
            stageController!!.openDrawer(shellLayout.stageMode)
        } else {
            workspaceSheetOpen = true
        }
    }
    fun jumpToLive() {
        closeHeaderPanels()
        jumpToLiveKey += 1
    }
    val messageInteraction = remember(
        conversationIdString,
        conversation.messageNodes,
        remoteGateway,
        composerGeneration,
        activeGatewayId,
        remoteSupportsReplyRef,
        remoteSupportsReaction,
        animatedReactionKeys,
        ttsActiveMessageId,
        setting.providers,
    ) {
        app.amber.feature.ui.components.message.ChatMessageInteractionCallbacks(
            canReply = { msg ->
                canOfferQuoteReply(
                    message = msg,
                    isCloudHost = remoteGateway != null,
                    cloudSupportsReplyRef = remoteSupportsReplyRef,
                    conversationId = conversationIdString,
                    gatewayId = activeGatewayId,
                )
            },
            canReact = { msg ->
                canOfferBubbleReaction(
                    message = msg,
                    isCloudHost = remoteGateway != null,
                    cloudSupportsReaction = remoteSupportsReaction,
                    conversationId = conversationIdString,
                    gatewayId = activeGatewayId,
                )
            },
            onReplyToMessage = { msg, nodeId ->
                inputState.replyDraft = ChatReplyDraft.fromMessage(
                    conversationId = conversationIdString,
                    message = msg,
                    nodeId = nodeId,
                )
                runCatching { composerFocusRequester.requestFocus() }
            },
            onToggleReaction = { msg, emoji ->
                val gateway = remoteGateway
                val origin = msg.originRef
                if (gateway != null && origin != null && emoji in msg.bubbleReactionChoices() && canOfferBubbleReaction(
                        msg, true, gateway.cloudDialogueState.value.supportsReaction,
                        conversationIdString, gateway.state.value.connection?.gatewayId,
                    )) {
                    val currentEmoji = msg.reactions[app.amber.ai.ui.MESSAGE_REACTION_ACTOR_USER]?.emoji
                    val nextEmoji = if (currentEmoji == emoji) null else emoji
                    cloudScope.launch {
                        try {
                            gateway.setCloudMessageReaction(
                                target = origin,
                                emoji = nextEmoji,
                                expectedConnectionGeneration = composerGeneration,
                            )
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            toaster.show(context.getString(app.amber.agent.R.string.chat_reaction_failed), type = ToastType.Error)
                        }
                    }
                }
            },
            onTapReplyReference = { replyTo ->
                val targetNode = findLoadedReplyTargetNode(conversation.messageNodes, replyTo, conversationIdString)
                if (targetNode != null) {
                    jumpTarget = TimelineJumpTarget(targetNode.id, targetNode.currentMessage.id.toString())
                    true
                } else {
                    false
                }
            },
            animatedReactionKeys = animatedReactionKeys,
            speakingMessageId = ttsActiveMessageId,
            onToggleReadAloud = { msg ->
                val msgId = msg.id.toString()
                val currentTts = ttsPlayer.state.value
                if (currentTts.isSpeaking && currentTts.activeMessageId == msgId) {
                    ChatMediaPlayback.stopActive()
                } else {
                    val rawText = msg.parts
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                    val profile = voiceSettingsStore.activeTtsProfile()
                    val apiKey = voiceSettingsStore.resolvedTtsApiKey(profile, setting.providers)
                    val baseUrl = voiceSettingsStore.resolvedTtsBaseUrl(profile, setting.providers)
                    val stop: () -> Unit = { ttsPlayer.stop() }
                    if (ChatMediaPlayback.claim(stop)) ttsPlayer.speak(
                        text = rawText,
                        profile = profile,
                        apiKey = apiKey,
                        baseUrl = baseUrl,
                        messageId = msgId,
                        onFinished = { ChatMediaPlayback.release(stop) },
                    )
                }
            },
        )
    }

    suspend fun continueHandoff(
        entry: app.amber.feature.macgateway.CrossDeviceHandoffEntry,
        card: UIMessagePart.CrossDeviceCard? = null,
    ) {
        val continued = handoffCoordinator.continueHandoffInConversation(conversation.id, entry)
        if (!continued) {
            toaster.show("这条接力已失效，请让来源设备重新发送", type = ToastType.Error)
            return
        }
        if (card != null) {
            conversationStore.upsertCrossDeviceCard(
                conversation.id,
                card.copy(status = app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_DONE),
            )
        }
        dismissedTopRightKeys = dismissedTopRightKeys + "handoff:${entry.item.id}"
    }

    suspend fun continueCheckpoint(checkpoint: app.amber.feature.macgateway.DeviceSessionCheckpoint) {
        val continued = handoffCoordinator.continueCheckpointInConversation(conversation.id, checkpoint)
        if (!continued) {
            toaster.show("这条远端会话快照已更新或过期", type = ToastType.Error)
            return
        }
        dismissedTopRightKeys = dismissedTopRightKeys + "checkpoint:${checkpoint.deviceId}:${checkpoint.updatedAtMs}"
    }

    val crossDeviceCardActions = remember(
        conversation.id,
        macGatewayRepository,
        conversationStore,
        filesManager,
        activity,
        inputState,
        composerFocusRequester,
        keyboardController,
    ) {
        suspend fun resolveOrDownloadFile(card: UIMessagePart.CrossDeviceCard): ResolvedCrossDeviceFile {
            val localPath = (card.payload["localPath"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
            val name = (card.payload["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() } ?: card.title.ifBlank { "file" }
            val mimeType = (card.payload["mimeType"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "application/octet-stream"
            val isImage = CrossDeviceInboxCardProjector.isImageFile(mimeType, name)
            if (localPath != null) {
                val rawPath = if (localPath.startsWith("file://")) {
                    android.net.Uri.parse(localPath).path ?: localPath
                } else localPath
                val existing = java.io.File(rawPath)
                if (withContext(Dispatchers.IO) { existing.isFile }) {
                    return ResolvedCrossDeviceFile.Ready(existing, name, mimeType)
                }
            }
            val relayId = (card.payload["relayId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return ResolvedCrossDeviceFile.Failed(if (isImage) "图片不存在或已被清理" else "文件不存在或已被清理")
            return try {
                val downloaded = downloadCrossDeviceFile(relayId, name, mimeType, conversation.id)
                if (downloaded == null) {
                    conversationStore.upsertCrossDeviceCard(
                        conversation.id,
                        CrossDeviceInboxCardProjector.markExpired(card),
                    )
                    ResolvedCrossDeviceFile.Expired(isImage)
                } else {
                    val (file, resolvedName, resolvedMime) = downloaded
                    val localUri = android.net.Uri.fromFile(file).toString()
                    conversationStore.upsertCrossDeviceCard(
                        conversation.id,
                        CrossDeviceInboxCardProjector.withLocalFile(
                            card = card,
                            localUri = localUri,
                            name = resolvedName,
                            mimeType = resolvedMime,
                            sizeBytes = withContext(Dispatchers.IO) { file.length() },
                        ),
                    )
                    ResolvedCrossDeviceFile.Ready(file, resolvedName, resolvedMime)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCrossDeviceRelayExpiredError(error)) {
                    conversationStore.upsertCrossDeviceCard(
                        conversation.id,
                        CrossDeviceInboxCardProjector.markExpired(card),
                    )
                    ResolvedCrossDeviceFile.Expired(isImage)
                } else {
                    ResolvedCrossDeviceFile.Failed(if (isImage) "图片下载失败，请稍后重试" else "文件下载失败，请稍后重试")
                }
            }
        }

        app.amber.feature.ui.components.message.CrossDeviceCardActions(
            onScreenRefresh = { card ->
                val deviceId = (card.payload["deviceId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() }
                if (deviceId != null) {
                    val prompt = "刷新 ${card.sourceDeviceName.ifBlank { deviceId }} 的屏幕画面"
                    vm.handleMessageSend(listOf(UIMessagePart.Text(prompt)))
                }
            },
            onResolveFile = { card ->
                when (val resolved = resolveOrDownloadFile(card)) {
                    is ResolvedCrossDeviceFile.Ready ->
                        app.amber.feature.ui.components.message.CrossDeviceFileResolveResult.Ready(
                            android.net.Uri.fromFile(resolved.file).toString(),
                        )
                    is ResolvedCrossDeviceFile.Expired ->
                        app.amber.feature.ui.components.message.CrossDeviceFileResolveResult.Expired
                    is ResolvedCrossDeviceFile.Failed ->
                        app.amber.feature.ui.components.message.CrossDeviceFileResolveResult.Failed(resolved.message)
                }
            },
            onPreviewImage = { localUri ->
                shelfImagePreview = localUri
            },
            onFileError = { message ->
                toaster.show(message, type = ToastType.Error)
            },
            onOpenFile = { card ->
                cloudScope.launch {
                    when (val resolved = resolveOrDownloadFile(card)) {
                        is ResolvedCrossDeviceFile.Expired -> {
                            toaster.show(
                                if (resolved.isImage) "图片已过期，请让来源设备重新发送" else "文件已过期，请让来源设备重新发送",
                                type = ToastType.Error,
                            )
                        }
                        is ResolvedCrossDeviceFile.Failed -> {
                            toaster.show(resolved.message, type = ToastType.Error)
                        }
                        is ResolvedCrossDeviceFile.Ready -> {
                            if (CrossDeviceInboxCardProjector.isImageFile(resolved.mimeType, resolved.fileName)) {
                                shelfImagePreview = android.net.Uri.fromFile(resolved.file).toString()
                            } else {
                                val openResult = app.amber.feature.ui.components.message.openLocalFileUri(
                                    context,
                                    resolved.file.absolutePath,
                                    resolved.mimeType,
                                )
                                if (openResult is app.amber.feature.ui.components.message.LocalFileOpenResult.Failed) {
                                    toaster.show(openResult.message, type = ToastType.Error)
                                }
                            }
                        }
                    }
                }
            },
            onQuoteFileToComposer = { card ->
                cloudScope.launch {
                    when (val resolved = resolveOrDownloadFile(card)) {
                        is ResolvedCrossDeviceFile.Expired -> {
                            toaster.show(
                                if (resolved.isImage) "图片已过期，请让来源设备重新发送" else "文件已过期，请让来源设备重新发送",
                                type = ToastType.Error,
                            )
                        }
                        is ResolvedCrossDeviceFile.Failed -> {
                            toaster.show(resolved.message, type = ToastType.Error)
                        }
                        is ResolvedCrossDeviceFile.Ready -> {
                            if (!inputState.isCurrentConversation(conversationIdString)) return@launch
                            inputState.attachLocalFile(
                                fileUri = android.net.Uri.fromFile(resolved.file),
                                fileName = resolved.fileName,
                                mimeType = resolved.mimeType,
                            )
                            runCatching { composerFocusRequester.requestFocus() }
                            keyboardController?.show()
                        }
                    }
                }
            },
            onResolveApproval = { card, decision, answer ->
                val requestId = (card.payload["requestId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@CrossDeviceCardActions
                val entry = macGatewayRepository.crossDeviceApprovals.value.firstOrNull {
                    it.item.id == requestId && card.cardId == "approval:${it.slotRole.name}:${it.item.id}" &&
                        it.belongsInChat(conversationIdString, cloudSlot.state.value.connection?.deviceId, cloudSlot.deviceTasks.value.values)
                }
                if (entry == null) {
                    cloudScope.launch {
                        conversationStore.upsertCrossDeviceCard(
                            conversation.id,
                            card.copy(status = app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED),
                        )
                    }
                    toaster.show("这项确认已处理或已过期")
                    return@CrossDeviceCardActions
                }
                cloudScope.launch {
                    try {
                        val response = macGatewayRepository.resolveCrossDeviceApproval(
                            entry = entry,
                            decision = decision,
                            answer = answer,
                            reason = if (decision == CrossDeviceWave2Contract.DECISION_DENY) "用户在手机上拒绝" else null,
                            verifyForeground = activity?.let { host ->
                                { host.verifyGatewayApproval(entry) }
                            },
                        )
                        val fb = response.toApprovalFeedback()
                        if (fb.cardStatus != card.status) {
                            conversationStore.upsertCrossDeviceCard(conversation.id, card.copy(status = fb.cardStatus))
                        }
                        toaster.show(
                            fb.message,
                            type = if (fb.isError) ToastType.Error else ToastType.Info,
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val fb = error.toApprovalFeedback(context)
                        if (fb.cardStatus != card.status) {
                            conversationStore.upsertCrossDeviceCard(conversation.id, card.copy(status = fb.cardStatus))
                        }
                        toaster.show(
                            fb.message,
                            type = if (fb.isError) ToastType.Error else ToastType.Info,
                        )
                    }
                }
            },
            onContinueHandoff = { card ->
                val handoffId = (card.payload["handoffId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@CrossDeviceCardActions
                if (wave2OverlayBusy) return@CrossDeviceCardActions
                wave2OverlayBusy = true
                cloudScope.launch {
                    try {
                        val entry = macGatewayRepository.crossDeviceHandoffs.value.firstOrNull { it.item.id == handoffId }
                        if (entry == null) {
                            toaster.show("这条接力已失效，请让来源设备重新发送", type = ToastType.Error)
                            return@launch
                        }
                        continueHandoff(entry, card)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        toaster.show("接续对话失败，请稍后重试", type = ToastType.Error)
                    } finally {
                        wave2OverlayBusy = false
                    }
                }
            },
            onReturnHandoffResult = { card ->
                if (wave2OverlayBusy) return@CrossDeviceCardActions
                wave2OverlayBusy = true
                cloudScope.launch {
                    try {
                        val source = vm.conversation.value
                        val origin = app.amber.feature.macgateway.HandoffOriginStore.get(context, source.id.toString())
                        val targetDeviceId = origin?.sourceDeviceId?.takeIf { it.isNotBlank() }
                            ?: (card.payload["sourceDeviceId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                            ?: card.sourceDeviceId.trim()
                        val targetConversationId = origin?.sourceConversationId?.takeIf { it.isNotBlank() }
                            ?: (card.payload["sourceConversationId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                        val targetName = origin?.sourceDeviceName?.takeIf { it.isNotBlank() }
                            ?: card.sourceDeviceName.ifBlank { "原设备" }
                        if (targetDeviceId.isEmpty() || targetConversationId.isNullOrBlank()) {
                            toaster.show("找不到这次接力的原设备和原会话。")
                            return@launch
                        }
                        val result = crossDeviceTools.sendHandoff(
                            conversation = source,
                            deviceId = targetDeviceId,
                            targetDeviceName = targetName,
                            dialogueRole = dialogueRole,
                            kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                            targetConversationId = targetConversationId,
                            authorization = app.amber.feature.tools.CrossDeviceOutboundAuthorization.forUserHandoff(
                                conversationId = source.id.toString(),
                                targetDeviceId = targetDeviceId,
                                kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                                targetConversationId = targetConversationId,
                            ),
                        )
                        val sent = result.filterIsInstance<UIMessagePart.Text>()
                            .any { it.text.contains("\"handoffId\"") }
                        if (!sent) {
                            val notice = result.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text
                                ?.takeIf { it.isNotBlank() && !it.trimStart().startsWith("{") }
                                ?: "当前没有可带回的助手结果，或接力来源已失效。"
                            toaster.show(notice)
                            return@launch
                        }
                        app.amber.feature.macgateway.HandoffOriginStore.clear(context, source.id.toString())
                        toaster.show("已将结果带回 $targetName")
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        toaster.show("带回结果失败，请稍后重试", type = ToastType.Error)
                    } finally {
                        wave2OverlayBusy = false
                    }
                }
            },
            onResolveVideo = { card ->
                val rawVideoRef = (card.payload["videoRef"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val relayId = (card.payload["relayId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: rawVideoRef?.takeUnless { it.startsWith("file://") || it.startsWith("content://") || it.startsWith("/") }
                if (relayId == null) {
                    null
                } else {
                    try {
                        val resolved = downloadCrossDeviceFile(
                            relayId = relayId,
                            name = "${card.title.ifBlank { "screen-record" }}.mp4",
                            mimeType = "video/mp4",
                            destination = conversation.id,
                        )
                        resolved?.first?.let { file ->
                            val localUri = android.net.Uri.fromFile(file).toString()
                            val updatedPayload = kotlinx.serialization.json.buildJsonObject {
                                card.payload.forEach { (k, v) -> put(k, v) }
                                put("videoRef", kotlinx.serialization.json.JsonPrimitive(localUri))
                            }
                            conversationStore.upsertCrossDeviceCard(conversation.id, card.copy(payload = updatedPayload))
                            localUri
                        }
                    } catch (_: Exception) {
                        toaster.show("视频已过期或暂时无法下载", type = ToastType.Error)
                        null
                    }
                }
            },
        )
    }

    val presentationRevealHost = remember(conversation.id, presentationRevealTracker) {
        app.amber.feature.ui.components.richtext.ConversationPresentationRevealHost(
            conversationId = conversation.id,
            tracker = presentationRevealTracker,
        )
    }

    CompositionLocalProvider(
        LocalTimelineHighlight provides timelineHighlight,
        LocalChatSendStage provides sendStage,
        app.amber.feature.ui.adaptive.LocalFoldableShellContext provides foldableShellContext,
        app.amber.feature.ui.components.message.LocalChatMessageInteraction provides messageInteraction,
        app.amber.feature.ui.components.message.LocalCrossDeviceCardActions provides crossDeviceCardActions,
        app.amber.feature.ui.components.richtext.LocalConversationPresentationReveal provides presentationRevealHost,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .amberCanvas(),
        ) {
            val innerPadding = imeController.liveInnerPadding
            val panelOverlayPadding = remember(floatingTopInset, innerPadding) {
                object : PaddingValues {
                    override fun calculateLeftPadding(layoutDirection: LayoutDirection) =
                        innerPadding.calculateStartPadding(layoutDirection)
                    override fun calculateTopPadding() =
                        floatingTopInset
                    override fun calculateRightPadding(layoutDirection: LayoutDirection) =
                        innerPadding.calculateEndPadding(layoutDirection)
                    override fun calculateBottomPadding() = innerPadding.calculateBottomPadding()
                }
            }
            val voiceCallActiveOnConversation = voiceCallSlice.phase.keepsCallSurfaceVisible &&
                (voiceCallSlice.conversationId == null || voiceCallSlice.conversationId == conversation.id)
            val pendingLocalApprovalNode = remember(conversation.messageNodes) {
                conversation.messageNodes.lastOrNull { node ->
                    node.currentMessage.getTools().any { it.isPending }
                }
            }
            val activeVirtualRun = sandboxProjection.virtualRunId?.let(activeVirtualDisplayRuns::get)
            val virtualRunState = activeVirtualRun?.controlState?.collectAsStateWithLifecycle()?.value
            val hasActiveVirtualScreen = virtualRunState == app.amber.core.automation.display.VirtualDisplayRunControlState.RUNNING ||
                virtualRunState == app.amber.core.automation.display.VirtualDisplayRunControlState.PAUSED
            val hasActiveRemoteControl = loadingJob?.isActive == true &&
                conversation.messageNodes.lastOrNull()?.currentMessage?.getTools().orEmpty().any { tool ->
                    !tool.isExecuted && !tool.isPending &&
                        (tool.toolName == app.amber.feature.tools.TOOL_DEVICE_CALL ||
                            tool.toolName == app.amber.feature.tools.TOOL_DELEGATE_TO)
                }
            val retryError = remember(errors) {
                errors.lastOrNull { app.amber.core.ai.GenerationFailureClassifier.classify(it.error).retryable }
            }
            val topRightApproval = crossDeviceApprovals.firstOrNull {
                !it.item.isExpiredAt(continuityNowMs)
            }
            val topRightDynamicSlot = remember(
                activeTask,
                topRightApproval,
                pendingLocalApprovalNode?.id,
                hasActiveVirtualScreen,
                hasActiveRemoteControl,
                retryError?.id,
                loadingJob,
                continuityNowMs,
                crossDeviceHandoffs,
                incomingRelayItems,
                remoteCheckpoints,
                returnDew,
                userTypedSinceDew,
                latestWhisper,
                recentVoiceCallDurationSec,
                offscreenHighValueArtifact,
                dismissedTopRightKeys,
            ) {
                ChatTopRightDynamicSlotResolver.resolve(
                    TopRightSlotInputs(
                        deviceTask = activeTask,
                        hasPendingCrossDeviceApproval = topRightApproval != null,
                        primaryCrossDeviceApproval = topRightApproval,
                        hasPendingLocalApproval = pendingLocalApprovalNode != null,
                        hasActiveVirtualScreenOrControl = hasActiveVirtualScreen,
                        hasActiveRemoteControl = hasActiveRemoteControl,
                        hasRecoverableFailure = retryError != null,
                        recoverableFailureId = retryError?.id?.toString(),
                        isGenerating = loadingJob != null,
                        incomingHandoffs = crossDeviceHandoffs,
                        incomingRelays = incomingRelayItems,
                        remoteCheckpoints = remoteCheckpoints,
                        remoteTaskRunning = hasActiveRemoteControl,
                        returnDew = returnDew,
                        userStartedTypingSinceDew = userTypedSinceDew,
                        proactiveWhisper = latestWhisper,
                        recentVoiceCallDurationSec = recentVoiceCallDurationSec,
                        offscreenHighValueArtifact = offscreenHighValueArtifact,
                        dismissedKeys = dismissedTopRightKeys,
                        nowMs = maxOf(continuityNowMs, System.currentTimeMillis()),
                    ),
                )
            }
            fun handleDynamicSlotDismiss(active: TopRightDynamicSlot.Active) {
                active.dismissKey?.let { key ->
                    dismissedTopRightKeys = dismissedTopRightKeys + key
                }
                when (active.priority) {
                    TopRightSlotPriority.L2_RETURN_DEW -> returnDew = null
                    TopRightSlotPriority.L2_WHISPER -> {
                        whisperPanelCandidate = null
                        val pushedId = active.whisper?.key?.takeIf { it.startsWith("whisper:proactive:") }
                            ?.removePrefix("whisper:proactive:")
                        if (pushedId != null) macGatewayRepository.dismissLatestWhisper(pushedId)
                        if (active.whisper?.isVoiceCallSummary == true) {
                            recentVoiceCallDurationSec = null
                        }
                    }
                    TopRightSlotPriority.L2_CONTINUITY -> continuityPreviewCandidate = null
                    else -> Unit
                }
            }
            fun handleDynamicSlotClick(active: TopRightDynamicSlot.Active) {
                val wasOpen = taskPanelOpen
                closeHeaderPanels()
                when (active.priority) {
                    TopRightSlotPriority.L1_DEVICE_TASK -> {
                        continuityPreviewCandidate = null
                        whisperPanelCandidate = null
                        taskPanelOpen = !wasOpen
                    }
                    TopRightSlotPriority.L1_APPROVAL -> {
                        val approvalNode = active.approvalEntry?.let { approval ->
                            val cardId = "approval:${approval.slotRole.name}:${approval.item.id}"
                            conversation.messageNodes.lastOrNull { node ->
                                node.currentMessage.parts.filterIsInstance<UIMessagePart.CrossDeviceCard>()
                                    .any { it.cardId == cardId }
                            }
                        } ?: pendingLocalApprovalNode
                        if (approvalNode == null) jumpToLive()
                        else jumpTarget = TimelineJumpTarget(approvalNode.id, approvalNode.currentMessage.id.toString())
                    }
                    TopRightSlotPriority.L1_EMERGENCY_STOP -> {
                        val run = activeVirtualRun?.takeIf { hasActiveVirtualScreen }
                        if (run != null) {
                            cloudScope.launch {
                                if (app.amber.core.automation.display.VirtualDisplayRunRegistry.get(run.runId) !== run) return@launch
                                try {
                                    run.emergencyStop()
                                } finally {
                                    localAsyncTaskCoordinator.stopTask(conversation.id, run.runId)
                                }
                            }
                        } else if (hasActiveRemoteControl) stopGeneration()
                    }
                    TopRightSlotPriority.L1_RETRY -> {
                        if (loadingJob?.isActive == true) return
                        val targetMsg = conversation.messageNodes.asReversed().firstNotNullOfOrNull { node ->
                            node.currentMessage.takeIf { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
                        } ?: return
                        val failure = retryError?.takeIf { active.dismissKey == "l1:retry:${it.id}" } ?: return
                        vm.dismissError(failure.id)
                        vm.regenerateAtMessage(targetMsg)
                    }
                    TopRightSlotPriority.L2_CONTINUITY -> {
                        val cand = active.continuity ?: return
                        whisperPanelCandidate = null
                        continuityPreviewCandidate =
                            if (continuityPreviewCandidate?.key == cand.key) null else cand
                    }
                    TopRightSlotPriority.L2_RETURN_DEW -> {
                        val dew = active.returnDew ?: return
                        when (dew) {
                            is ReturnDewPayload.ClipboardText -> {
                                val existing = inputState.textContent.text.toString()
                                if (existing.isBlank()) {
                                    inputState.setMessageText(dew.text)
                                } else {
                                    inputState.appendText("\n${dew.text}")
                                }
                                suggestionFillPulseKey += 1
                            }
                            is ReturnDewPayload.RecentScreenshot -> {
                                inputState.addImages(listOf(dew.uri))
                            }
                        }
                        returnDew = null
                        active.dismissKey?.let { dismissedTopRightKeys = dismissedTopRightKeys + it }
                    }
                    TopRightSlotPriority.L2_WHISPER -> {
                        val w = active.whisper ?: return
                        continuityPreviewCandidate = null
                        whisperPanelCandidate = if (whisperPanelCandidate?.key == w.key) null else w
                    }
                    TopRightSlotPriority.L3_OFFSCREEN_ARTIFACT -> {
                        val art = active.offscreenArtifact ?: return
                        if (art.kind == ShelfItemKind.IMAGE && art.target.isNotBlank()) {
                            shelfImagePreview = art.target
                        } else {
                            jumpTarget = TimelineJumpTarget(art.nodeId, art.messageId)
                        }
                    }
                }
            }
            val onExportFallback: () -> Unit = {
                closeHeaderPanels()
                quickExportOpen = true
            }
            val onNewTopicFallback: () -> Unit = {
                closeHeaderPanels()
                navController.navigate(Screen.Chat(id = kotlin.uuid.Uuid.random().toString())) {
                    launchSingleTop = true
                }
            }
            val composerBackdropColor = if (voiceCallActiveOnConversation) {
                Color.Transparent
            } else {
                app.amber.feature.ui.theme.LocalAmberTokens.current.bg
            }
            val conversationStageModifier = if (isWideStage) {
                Modifier
                    .width(shellLayout.readingWidthDp.dp)
                    .fillMaxHeight()
                    .graphicsLayer { translationX = animatedOffsetXPxState.value }
                    .amberTraceMeasure("Amber ChatPage measure")
            } else {
                Modifier
                    .fillMaxSize()
                    .amberTraceMeasure("Amber ChatPage measure")
            }
            val liveSandboxTool = scopedLiveSandboxActivity?.takeIf {
                it.status == ToolActivityStatus.RUNNING || it.status == ToolActivityStatus.WAITING_FOR_PERMISSION
            }
            val externalAvatarSignalsFlow = remember(conversation.id) {
                kotlinx.coroutines.flow.MutableStateFlow(
                    PersonaAvatarExternalSignals(
                        generating = loadingJob != null,
                        sandboxToolName = liveSandboxTool?.toolName,
                        sandboxToolStatus = liveSandboxTool?.status,
                        isHandoffActive = wave2OverlayBusy || handoffDevicePickerChoices != null,
                        needsInput = outcomeUnknown.isNotEmpty() || crossDeviceApprovals.isNotEmpty() || chatTasks.any { it.waiting },
                    ),
                )
            }
            val latestExternalAvatarSignals = PersonaAvatarExternalSignals(
                generating = loadingJob != null,
                sandboxToolName = liveSandboxTool?.toolName,
                sandboxToolStatus = liveSandboxTool?.status,
                isHandoffActive = wave2OverlayBusy || handoffDevicePickerChoices != null,
                needsInput = outcomeUnknown.isNotEmpty() || crossDeviceApprovals.isNotEmpty() || chatTasks.any { it.waiting },
            )
            SideEffect {
                if (externalAvatarSignalsFlow.value != latestExternalAvatarSignals) {
                    externalAvatarSignalsFlow.value = latestExternalAvatarSignals
                }
            }
            val personaRawRuntimeStateFlow = remember(
                conversation.id,
                activeConversationPendingApprovalFlow,
                activeExecutingToolsFlow,
                externalAvatarSignalsFlow,
            ) {
                combine(
                    externalAvatarSignalsFlow,
                    activeConversationPendingApprovalFlow,
                    activeExecutingToolsFlow,
                ) { signals, hasPendingApproval, executingTools ->
                    val activeNames = buildList(executingTools.size + 1) {
                        if (signals.sandboxToolStatus == ToolActivityStatus.RUNNING) {
                            signals.sandboxToolName?.let(::add)
                        }
                        addAll(executingTools)
                    }
                    val effectiveToolStatus = when {
                        signals.sandboxToolStatus == ToolActivityStatus.WAITING_FOR_PERMISSION ||
                            hasPendingApproval -> ToolActivityStatus.WAITING_FOR_PERMISSION
                        activeNames.isNotEmpty() -> ToolActivityStatus.RUNNING
                        else -> null
                    }
                    resolvePersonaAvatarRuntimeState(
                        generating = signals.generating,
                        activeToolStatus = effectiveToolStatus,
                        isHandoffActive = signals.isHandoffActive,
                        needsInput = signals.needsInput || hasPendingApproval,
                        activeToolNames = activeNames,
                    )
                }.distinctUntilChanged()
            }
            val livePersonaRuntimeState = resolvePersonaAvatarRuntimeState(
                generating = latestExternalAvatarSignals.generating,
                activeToolName = latestExternalAvatarSignals.sandboxToolName,
                activeToolStatus = latestExternalAvatarSignals.sandboxToolStatus,
                isHandoffActive = latestExternalAvatarSignals.isHandoffActive,
                needsInput = latestExternalAvatarSignals.needsInput,
            )
            val stageHeroOccluded = modeOverlayOpen ||
                workspaceSheetOpen ||
                stageState.drawerOpen ||
                agentSoulSheetOpen ||
                messageEditDraft != null ||
                modelPickerOpen ||
                shelfOpen ||
                recapOpen ||
                sandboxOverlayOpen ||
                quickExportOpen ||
                continuityPreviewCandidate != null ||
                taskPanelOpen ||
                whisperPanelCandidate != null ||
                (voiceCallSlice.phase.isActive &&
                    voiceCallSlice.presentationMode == app.amber.feature.voice.VoiceCallPresentationMode.IMMERSIVE_ORB)
            val topMedallionOccluded = stageHeroOccluded ||
                (isWideStage && shellLayout.stageMode == app.amber.feature.ui.adaptive.StageMode.OVERLAY && stageState.isOpen)

            val renderConversationStage: @Composable (Modifier) -> Unit = { stageModifier ->
                ChatImeStageLayout(
                    imeController = imeController,
                    backdropColor = composerBackdropColor,
                    modifier = stageModifier,
                    bottomOverlay = {
                        if (!voiceCallSlice.showsChatTalkBar) {
                            ChatSubAgentDockOverlay(conversation.id) { sourceId ->
                                navController.navigate(Screen.Chat(id = sourceId.toString()))
                            }
                        }
                    },
                composer = {
                    AmberTraceSection("Amber ChatComposer compose") {
                        ChatPageComposerHost(
                            inputState = inputState,
                            inputSubmissionOwner = inputSubmissionOwner,
                            conversationFlow = vm.conversation,
                            suggestionsPaused = isCompacting || compactLifecycleState.isActive,
                            inputActions = inputActions,
                            loading = loadingJob != null,
                            setting = setting,
                            conversation = conversation,
                            voiceVisualLaunchers = voiceVisualLaunchers,
                            contextCompacts = contextCompacts,
                            compactLifecycleState = compactLifecycleState,
                            enableWebSearch = enableWebSearch,
                            configurationIssue = configurationIssue,
                            outcomeUnknown = outcomeUnknown,
                            onReconcileOutcomeUnknown = onReconcileOutcomeUnknown,
                            sandboxActivity = sandboxActivity,
                            scopedLiveSandboxActivity = scopedLiveSandboxActivity,
                            onOpenSandbox = {
                                val runId = sandboxProjection.virtualRunId
                                if (runId != null) {
                                    navController.navigate(Screen.PhoneUseLive(runId)) {
                                        launchSingleTop = true
                                    }
                                } else if (sandboxActivity != null) {
                                    if (isWideStage) {
                                        stageController?.openRun(
                                            subKind = app.amber.feature.ui.adaptive.StageRunSubKind.SANDBOX,
                                            byUser = true,
                                            stageMode = shellLayout.stageMode,
                                        )
                                    } else {
                                        sandboxOverlayOpen = true
                                    }
                                }
                            },
                            onOpenVirtualDisplayLive = { runId ->
                                navController.navigate(Screen.PhoneUseLive(runId)) {
                                    launchSingleTop = true
                                }
                            },
                            onPreviousSandbox = if (canPreviewPrevious) {
                                { selectedSandboxIndex = currentSandboxIndex - 1 }
                            } else null,
                            onNextSandbox = if (canPreviewNext) {
                                {
                                    val next = currentSandboxIndex + 1
                                    selectedSandboxIndex = if (next >= latestSandboxIndex) null else next
                                }
                            } else null,
                            onCancelSandbox = if (!canCancelSandbox) null else {
                                {
                                    val run = sandboxProjection.virtualRunId
                                    if (run == null) stopGeneration() else cloudScope.launch {
                                        try {
                                            app.amber.core.automation.display.VirtualDisplayRunRegistry.get(run)?.emergencyStop()
                                        } finally {
                                            localAsyncTaskCoordinator.stopTask(conversation.id, run)
                                        }
                                    }
                                }
                            },
                            suggestionFillPulseKey = suggestionFillPulseKey,
                            startSuggestions = personalAgentStartSuggestions,
                            onFillSuggestion = { suggestion ->
                                inputState.setMessageText(suggestion)
                                suggestionFillPulseKey += 1
                            },
                            onSendSuggestion = { suggestion ->
                                inputActions.sendSuggestion(suggestion)
                            },
                            onConfigureModel = {
                                val owner = currentChatModel?.findProvider(setting.providers, checkOverwrite = false)
                                navController.navigate(owner?.let { Screen.SettingProviderDetail(it.id.toString()) } ?: Screen.SettingProvider)
                            },
                            onOpenWebMountSession = { sessionId, reopen ->
                                navController.navigate(Screen.WebMountSession(sessionId = sessionId, reopen = reopen))
                            },
                            onStop = ::stopGeneration,
                            currentChatModel = currentChatModel,
                            onOpenModelPicker = if (canChooseChatModel) ::openModelPicker else null,
                            modelLabelOverride = composerModelLabelOverride,
                            showLocalFocusTools = showLocalFocusTools,
                            modelPickerOpen = modelPickerOpen,
                            modelPickerTransitioning = modelPickerOpening || pendingRestoreKeyboard,
                            keyboardDismissRequested = keyboardDismissRequested,
                            modeOverlayOpen = modeOverlayOpen,
                            inputFocused = composerInputFocused,
                            onInputFocusChanged = { focused ->
                                composerInputFocused = focused
                                if (focused) keyboardDismissRequested = false
                            },
                            composerFocusRequester = composerFocusRequester,
                            onSelectReasoningLevel = vm::setChatReasoningLevel,
                            onUpdateSettings = vm::updateSettings,
                            onCompactContext = {
                                vm.handleCompressContext(
                                    additionalPrompt = "",
                                    targetTokens = setting.agentRuntime.contextCompaction.maxSummaryTokens,
                                    keepRecentMessages = (setting.agentRuntime.contextCompaction.keepRecentTurns * 2)
                                        .coerceAtLeast(16),
                                )
                            },
                        )
                    }
                },
                timeline = {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(conversation.id) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(
                                        requireUnconsumed = false,
                                        pass = PointerEventPass.Final,
                                    )
                                    val up = waitForUpOrCancellation(pass = PointerEventPass.Final)
                                    if (up != null && !down.isConsumed && !up.isConsumed &&
                                        (up.position - down.position).getDistance() <= viewConfiguration.touchSlop &&
                                        (latestComposerInputFocused.value || imeInsets.getBottom(density) > 0)
                                    ) {
                                        requestDismissKeyboard()
                                    }
                                }
                            },
                    ) {
                        ChatPageTimelineHost(
                            timelineReady = timelineReady,
                            timelinePrepared = timelinePrepared,
                            conversationId = conversation.id,
                            hasMessages = conversation.messageNodes.isNotEmpty(),
                            activeCallId = voiceCallSlice.realtimeCallId.takeIf { voiceCallSlice.phase.isActive },
                            agentDisplayName = soulState.displayName,
                            inputState = inputState,
                            inputActions = inputActions,
                            loading = loadingJob != null,
                            inlineStatusActive = inlineStatusActive,
                            processingStatus = null,
                            processingStatusProvider = pacedProcessingStatusProvider,
                            setting = setting,
                            timelineLoadState = timelineLoadState,
                            contextCompacts = contextCompacts,
                            activeCompactBoundary = activeCompactBoundary,
                            compactLifecycleState = compactLifecycleState,
                            isCompacting = isCompacting,
                            streamingSummary = streamingSummary,
                            navController = navController,
                            vm = vm,
                            chatListState = chatListState,
                            resolvedNodeId = resolvedNodeId,
                            configurationIssue = configurationIssue,
                            errors = errors,
                            globalErrors = globalErrors,
                            onDismissError = onDismissError,
                            onClearAllErrors = onClearAllErrors,
                            onPreviewWorkspaceFile = onPreviewWorkspaceFile,
                            onSaveToWorkspace = onSaveToWorkspace,
                            innerPadding = innerPadding,
                            imeController = imeController,
                            floatingTopContentPadding = floatingTopInset,
                            previewMode = previewMode,
                            onExitPreview = { previewMode = false },
                            jumpTarget = jumpTarget,
                            onJumpTargetConsumed = { jumpTarget = null },
                            onEditMessage = { msg ->
                                if (composerInputFocused) {
                                    focusManager.clearFocus(force = false)
                                }
                                messageEditDraft = ChatMessageEditDraft.fromMessage(conversationIdString, msg)
                            },
                            timelineHighlight = timelineHighlight,
                        )
                        if (voiceCallActiveOnConversation) {
                            app.amber.feature.voice.VoiceCallTimelineBottomGlow(
                                phase = voiceCallSlice.phase,
                                isMuted = voiceCallSlice.isMuted,
                                modifier = Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    }
                },
                topOverlay = {
                    Box(modifier = Modifier.fillMaxSize()) {
                        if (!isWideStage) {
                            PersonalAgentTopChromeOverlay(
                                stage = stage,
                                conversationFlow = vm.conversation,
                                generating = loadingJob != null,
                                soulDisplayName = soulState.displayName,
                                shelfOpen = shelfOpen,
                                shelfItemCount = shelfItemCount,
                                onOpenWorkspace = ::openWorkspaceEntry,
                                onOpenAgentSoul = ::openPersonaEntry,
                                onTopicClick = {
                                    when {
                                        loadingJob != null -> jumpToLive()
                                        recapEligible -> toggleRecap()
                                        else -> toaster.show(context.getString(R.string.chat_island_recap_hint))
                                    }
                                },
                                onStop = ::stopGeneration,
                                onToggleShelf = ::toggleShelf,
                                dynamicSlot = topRightDynamicSlot,
                                onDynamicSlotClick = ::handleDynamicSlotClick,
                                onDynamicSlotDismiss = ::handleDynamicSlotDismiss,
                                onExportConversation = onExportFallback,
                                onNewTopic = onNewTopicFallback,
                                personaRuntimeState = livePersonaRuntimeState,
                                personaRuntimeStateFlow = personaRawRuntimeStateFlow,
                                medallionOccluded = topMedallionOccluded,
                                modifier = Modifier.align(Alignment.TopCenter),
                            )
                        }

                        val unmaterializedApproval = if (crossDeviceApprovals.isEmpty()) {
                            null
                        } else {
                            val materializedCardIds = remember(conversation.messageNodes) {
                                conversation.messageNodes.asSequence()
                                    .flatMap { it.currentMessage.parts.asSequence() }
                                    .filterIsInstance<UIMessagePart.CrossDeviceCard>()
                                    .map { it.cardId }
                                    .toSet()
                            }
                            crossDeviceApprovals.firstOrNull { entry ->
                                "approval:${entry.slotRole.name}:${entry.item.id}" !in materializedCardIds
                            }
                        }
                        CrossDeviceWave2ChatOverlay(
                            visible = !recapOpen && !shelfOpen && !modeOverlayOpen && continuityPreviewCandidate == null && whisperPanelCandidate == null && !taskPanelOpen,
                            approval = unmaterializedApproval,
                            busy = wave2OverlayBusy,
                            onResolveApproval = { entry, decision, answer ->
                                if (wave2OverlayBusy) return@CrossDeviceWave2ChatOverlay
                                wave2OverlayBusy = true
                                cloudScope.launch {
                                    try {
                                        val response = macGatewayRepository.resolveCrossDeviceApproval(
                                            entry = entry,
                                            decision = decision,
                                            answer = answer,
                                            reason = if (decision == CrossDeviceWave2Contract.DECISION_DENY) "用户在手机上拒绝" else null,
                                            verifyForeground = activity?.let { host ->
                                                { host.verifyGatewayApproval(entry) }
                                            },
                                        )
                                        val fb = response.toApprovalFeedback()
                                        toaster.show(
                                            fb.message,
                                            type = if (fb.isError) ToastType.Error else ToastType.Info,
                                        )
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        val fb = error.toApprovalFeedback(context)
                                        toaster.show(
                                            fb.message,
                                            type = if (fb.isError) ToastType.Error else ToastType.Info,
                                        )
                                    } finally {
                                        wave2OverlayBusy = false
                                    }
                                }
                            },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .padding(top = floatingTopInset),
                        )

                        ChatTopPanel(
                            visible = taskPanelOpen && activeTask != null && !hasActiveVirtualScreen &&
                                !recapOpen && !shelfOpen && !modeOverlayOpen,
                            onDismiss = ::closeHeaderPanels,
                            transformOriginX = 0.92f,
                            modifier = Modifier.padding(panelOverlayPadding),
                        ) {
                            if (activeTask != null) {
                                DeviceTaskPanel(
                                    task = activeTask,
                                    tasks = chatTasks,
                                    approval = activeTask.approval(allApprovals),
                                    onResolve = { entry, decision ->
                                        cloudSlot.resolveCrossDeviceApproval(
                                            entry = entry, decision = decision, task = activeTask,
                                            verifyForeground = {
                                                activity?.verifyGatewayApproval(entry) == true
                                            },
                                        )
                                    },
                                    onSelect = { selectedTaskId = it },
                                    onClose = ::closeHeaderPanels,
                                )
                            }
                        }

                        // Lightweight L2 Continuity Preview Card
                        val previewCandidate = continuityPreviewCandidate
                        ChatTopPanel(
                            visible = previewCandidate != null && !recapOpen && !shelfOpen && !modeOverlayOpen,
                            onDismiss = { continuityPreviewCandidate = null },
                            transformOriginX = 0.92f,
                            modifier = Modifier.padding(panelOverlayPadding),
                        ) {
                            if (previewCandidate != null) {
                                ContinuityPreviewPanelContent(
                                    candidate = previewCandidate,
                                    busy = wave2OverlayBusy,
                                    canPeekScreen = cloudGatewayState.connection != null && crossDeviceFeatures.screenPeekSupported,
                                    onContinue = {
                                        if (wave2OverlayBusy) return@ContinuityPreviewPanelContent
                                        wave2OverlayBusy = true
                                        continuityPreviewCandidate = null
                                        cloudScope.launch {
                                            try {
                                                when (previewCandidate) {
                                                    is ContinuityCandidate.Handoff -> continueHandoff(previewCandidate.entry)
                                                    is ContinuityCandidate.Checkpoint -> continueCheckpoint(previewCandidate.checkpoint)
                                                    is ContinuityCandidate.Relay -> {
                                                        val relay = previewCandidate.item
                                                        if (relay.kind == app.amber.feature.macgateway.RelayContract.KIND_CLIPBOARD) {
                                                            val text = cloudSlot.getRelayItem(
                                                                relay.id, expectedGeneration = cloudGatewayState.generation,
                                                            ).text?.takeIf { it.isNotBlank() } ?: error("empty_relay_text")
                                                            val prefix = if (inputState.textContent.text.isNotEmpty()) "\n" else ""
                                                            inputState.appendText(prefix + text)
                                                        } else {
                                                            val (file, _, mime) = downloadCrossDeviceFile(
                                                                relayId = relay.id,
                                                                name = relay.filename.orEmpty().ifBlank { "cross-device-file" },
                                                                mimeType = relay.mimeType,
                                                                destination = conversation.id,
                                                                generation = cloudGatewayState.generation,
                                                            ) ?: error("empty_relay_file")
                                                            if (CrossDeviceInboxCardProjector.isImageFile(mime, file.name)) {
                                                                shelfImagePreview = android.net.Uri.fromFile(file).toString()
                                                            } else {
                                                                val openResult = app.amber.feature.ui.components.message.openLocalFileUri(
                                                                    context, file.absolutePath, mime,
                                                                )
                                                                if (openResult is app.amber.feature.ui.components.message.LocalFileOpenResult.Failed) {
                                                                    toaster.show(openResult.message, type = ToastType.Error)
                                                                }
                                                            }
                                                        }
                                                        dismissedTopRightKeys = dismissedTopRightKeys + previewCandidate.key
                                                    }
                                                }
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                toaster.show("接续失败，请重试", type = ToastType.Error)
                                            } finally {
                                                wave2OverlayBusy = false
                                            }
                                        }
                                    },
                                    onPeekScreen = {
                                        if (wave2OverlayBusy) return@ContinuityPreviewPanelContent
                                        wave2OverlayBusy = true
                                        continuityPreviewCandidate = null
                                        cloudScope.launch {
                                            try {
                                                val peek = cloudSlot.screenPeek(
                                                    app.amber.feature.macgateway.DeviceScreenPeekRequest(
                                                        deviceId = previewCandidate.sourceDeviceId,
                                                        maxEdgePx = 1280,
                                                        uploadToRelay = true,
                                                    ),
                                                )
                                                val relayId = peek.relayId?.takeIf { it.isNotBlank() }
                                                if (relayId != null) {
                                                    val dl = downloadCrossDeviceFile(
                                                        relayId = relayId,
                                                        name = peek.filename ?: "remote-screen.jpg",
                                                        mimeType = peek.mimeType ?: "image/jpeg",
                                                        destination = conversation.id,
                                                    )
                                                    if (dl != null) {
                                                        shelfImagePreview = android.net.Uri.fromFile(dl.first).toString()
                                                    }
                                                } else {
                                                    toaster.show(peek.error?.message?.ifBlank { "暂无法获取对方屏幕" } ?: "暂无法获取对方屏幕")
                                                }
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                toaster.show("看屏失败，请稍后重试", type = ToastType.Error)
                                            } finally {
                                                wave2OverlayBusy = false
                                            }
                                        }
                                    },
                                    onDismiss = {
                                        continuityPreviewCandidate = null
                                        dismissedTopRightKeys = dismissedTopRightKeys + previewCandidate.key
                                    },
                                )
                            }
                        }

                        // Lightweight L2 Amber Whisper Floating Card
                        val activeWhisper = whisperPanelCandidate
                        ChatTopPanel(
                            visible = activeWhisper != null && !recapOpen && !shelfOpen && !modeOverlayOpen,
                            onDismiss = { whisperPanelCandidate = null },
                            transformOriginX = 0.92f,
                            modifier = Modifier.padding(panelOverlayPadding),
                        ) {
                            if (activeWhisper != null) {
                                WhisperFloatingPanelContent(
                                    whisper = activeWhisper,
                                    onAction = {
                                        whisperPanelCandidate = null
                                        dismissedTopRightKeys = dismissedTopRightKeys + activeWhisper.key
                                        latestWhisper?.let { macGatewayRepository.dismissLatestWhisper(it.id) }
                                        if (activeWhisper.isVoiceCallSummary) recentVoiceCallDurationSec = null
                                        val existing = inputState.textContent.text.toString()
                                        if (existing.isBlank()) {
                                            inputState.setMessageText(activeWhisper.actionPrompt)
                                        } else {
                                            inputState.appendText("\n${activeWhisper.actionPrompt}")
                                        }
                                        suggestionFillPulseKey += 1
                                    },
                                    onDismiss = {
                                        whisperPanelCandidate = null
                                        dismissedTopRightKeys = dismissedTopRightKeys + activeWhisper.key
                                        latestWhisper?.let { macGatewayRepository.dismissLatestWhisper(it.id) }
                                        if (activeWhisper.isVoiceCallSummary) recentVoiceCallDurationSec = null
                                    },
                                )
                            }
                        }

                        ChatExportSheet(
                            visible = quickExportOpen,
                            onDismissRequest = { quickExportOpen = false },
                            conversation = conversation,
                            selectedMessages = conversation.currentMessages,
                        )

                        if (!isWideStage) {
                            ChatRecapPanelHost(
                                conversationFlow = vm.conversation,
                                recapStateFlow = vm.recapState,
                                timelineLoadState = vm.timelineLoadState,
                                onRefresh = { vm.requestRecap(force = true) },
                                visible = recapOpen,
                                onDismiss = { recapOpen = false },
                                onRename = { renameOpen = true },
                                onJump = { target ->
                                    recapOpen = false
                                    jumpTarget = target
                                },
                                onUseNextStep = { step ->
                                    recapOpen = false
                                    val current = inputState.textContent.text.toString()
                                    if (current.isBlank()) {
                                        inputState.setMessageText(step)
                                    } else {
                                        inputState.appendText("\n$step")
                                    }
                                    suggestionFillPulseKey += 1
                                },
                                modifier = Modifier.padding(panelOverlayPadding),
                            )
                            ChatShelfPanelHost(
                                conversationFlow = vm.conversation,
                                settingsFlow = vm.settings,
                                loadFullConversation = vm::loadFullConversation,
                                visible = shelfOpen,
                                onDismiss = { shelfOpen = false },
                                onOpenRun = { run ->
                                    shelfOpen = false
                                    navController.navigate(Screen.PhoneUseLive(run)) { launchSingleTop = true }
                                },
                                onOpen = { item ->
                                    shelfOpen = false
                                    if (item.kind == ShelfItemKind.IMAGE && item.target.isNotBlank()) {
                                        shelfImagePreview = item.target
                                    } else {
                                        jumpTarget = TimelineJumpTarget(item.nodeId, item.messageId)
                                    }
                                },
                                modifier = Modifier.padding(panelOverlayPadding),
                            )
                        }

                        shelfImagePreview?.let { url ->
                            ImagePreviewDialog(images = listOf(url)) { shelfImagePreview = null }
                        }
                    }
                },
            )
            }

            val wideShelfHighlighted = isWideStage && (
                stageState.content == app.amber.feature.ui.adaptive.StageContentKind.ARTIFACTS ||
                    (stageState.content == app.amber.feature.ui.adaptive.StageContentKind.PERSONA &&
                        stageState.personaTab == app.amber.feature.ui.adaptive.PersonaStageTab.ARTIFACTS)
                )
            val recapStateSnapshot = if (isWideStage) {
                vm.recapState.collectAsStateWithLifecycle().value
            } else {
                null
            }
            val wideHeroInfo = if (isWideStage) {
                val resolvedHeroDisplayName = stage.activeSpecialistBot?.name?.takeIf { it.isNotBlank() }
                    ?: soulState.displayName.ifBlank { "Amber" }
                val resolvedHeroStatus = if (loadingJob != null) {
                    pacedProcessingStatusState.value?.takeIf { it.isNotBlank() } ?: "正在思考"
                } else {
                    stage.personaStatusText
                }
                app.amber.feature.ui.pages.personalagent.PersonaStageHeroInfo(
                    displayName = resolvedHeroDisplayName,
                    statusText = resolvedHeroStatus,
                    isLiveReady = stage.personaIsLiveReady,
                    generating = loadingJob != null,
                    activeSpecialistBot = stage.activeSpecialistBot,
                    runtimeState = livePersonaRuntimeState,
                    runtimeStateFlow = personaRawRuntimeStateFlow,
                    occluded = stageHeroOccluded,
                )
            } else {
                null
            }
            val onCloseWideStage: () -> Unit = {
                selectedStageArtifact = null
                stageController?.close()
                stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CHAT)
            }
            val onToggleWideStagePin: () -> Unit = {
                val controller = stageController
                if (controller != null) {
                    val pinned = controller.togglePinnedOnExpanded()
                    stage.onPersistPinPreference()
                    val msg = if (pinned) {
                        if (controller.state.content == app.amber.feature.ui.adaptive.StageContentKind.PERSONA) {
                            "已固定人设伴生舞台"
                        } else {
                            "已固定右侧舞台"
                        }
                    } else {
                        "已取消固定右侧舞台"
                    }
                    toaster.show(msg)
                }
            }
            val onSelectWidePersonaTab: (app.amber.feature.ui.adaptive.PersonaStageTab) -> Unit = { tab ->
                val controller = stageController
                if (controller != null) {
                    selectedStageArtifact = null
                    controller.selectPersonaTab(tab)
                    if (controller.state.pinnedOnExpanded) stage.onPersistPinPreference()
                }
            }
            val onBackToWideArtifactShelf: () -> Unit = {
                selectedStageArtifact = null
                stageController?.backToArtifactShelf()
            }
            val wideArtifactsShelfBody: @Composable () -> Unit = {
                ChatStageShelfBody(
                    conversationFlow = vm.conversation,
                    settingsFlow = vm.settings,
                    loadFullConversation = vm::loadFullConversation,
                    onOpenRun = { run ->
                        navController.navigate(Screen.PhoneUseLive(run)) { launchSingleTop = true }
                    },
                    onOpen = { item ->
                        selectedStageArtifact = item
                        stageController?.openArtifact(
                            subKind = app.amber.feature.ui.adaptive.StageArtifactSubKind.DETAIL,
                            byUser = true,
                            stageMode = shellLayout.stageMode,
                        )
                    },
                )
            }
            val wideArtifactDetailBody: @Composable (ShelfItem) -> Unit = { item ->
                app.amber.feature.ui.pages.personalagent.StageArtifactDetailContent(
                    item = item,
                    onJumpToMessage = { targetItem ->
                        if (shellLayout.stageMode == app.amber.feature.ui.adaptive.StageMode.OVERLAY) {
                            selectedStageArtifact = null
                            stageController?.close()
                        }
                        jumpTarget = TimelineJumpTarget(targetItem.nodeId, targetItem.messageId)
                    },
                    onOpenFullImage = { url -> shelfImagePreview = url },
                )
            }
            val wideRecapBody: @Composable () -> Unit = {
                ChatStageRecapBody(
                    conversationFlow = vm.conversation,
                    recapStateFlow = vm.recapState,
                    timelineLoadState = vm.timelineLoadState,
                    onRefresh = { vm.requestRecap(force = true) },
                    onRename = { renameOpen = true },
                    onJump = { target ->
                        if (shellLayout.stageMode == app.amber.feature.ui.adaptive.StageMode.OVERLAY) {
                            stageController?.close()
                        }
                        jumpTarget = target
                    },
                    onUseNextStep = { step ->
                        val current = inputState.textContent.text.toString()
                        if (current.isBlank()) {
                            inputState.setMessageText(step)
                        } else {
                            inputState.appendText("\n$step")
                        }
                        suggestionFillPulseKey += 1
                    },
                )
            }
            val wideRunBody: @Composable () -> Unit = {
                val activeSandbox = sandboxActivity
                if (activeSandbox != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val previewUrl = activeSandbox.operationPreviewUrl()
                        app.amber.feature.ui.components.ai.SandboxSheetHeader(
                            activity = activeSandbox,
                            isWebPreview = previewUrl != null,
                            onCancel = if (canCancelSandbox) { { vm.stopGeneration() } } else null,
                            onPrevious = if (canPreviewPrevious) {
                                { selectedSandboxIndex = currentSandboxIndex - 1 }
                            } else null,
                            onNext = if (canPreviewNext) {
                                {
                                    val next = currentSandboxIndex + 1
                                    selectedSandboxIndex = if (next >= latestSandboxIndex) null else next
                                }
                            } else null,
                        )
                        if (previewUrl != null) {
                            app.amber.feature.ui.components.ai.SandboxWebActivityContent(
                                activity = activeSandbox,
                                url = previewUrl,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                            )
                        } else {
                            app.amber.feature.ui.components.ai.SandboxToolActivityContent(
                                activity = activeSandbox,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        Text(
                            text = "暂无正在运行的沙盒步骤",
                            color = app.amber.feature.ui.theme.LocalAmberTokens.current.ink3,
                        )
                    }
                }
            }

            // Always keep `renderConversationStage` in the same positional slot inside this Row so
            // fold/unfold transitions across 600dp never tear down ChatImeStageLayout or lose composer state.
            Row(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .then(
                            if (isInlineSplitPane) {
                                Modifier.testTag("personal-agent-split-left-pane")
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    val activeStageModifier = if (isInlineSplitPane) {
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxHeight()
                            .fillMaxWidth()
                            .widthIn(max = shellLayout.readingWidthDp.dp)
                            .amberTraceMeasure("Amber ChatPage measure")
                    } else {
                        conversationStageModifier
                    }
                    renderConversationStage(activeStageModifier)

                    if (isInlineSplitPane) {
                        PersonalAgentTopChromeOverlay(
                            stage = stage,
                            conversationFlow = vm.conversation,
                            generating = loadingJob != null,
                            soulDisplayName = soulState.displayName,
                            shelfOpen = wideShelfHighlighted,
                            shelfItemCount = shelfItemCount,
                            onOpenWorkspace = ::openWorkspaceEntry,
                            onOpenAgentSoul = ::openPersonaEntry,
                            onTopicClick = {
                                when {
                                    loadingJob != null -> jumpToLive()
                                    recapEligible -> toggleRecap()
                                    else -> toaster.show(context.getString(R.string.chat_island_recap_hint))
                                }
                            },
                            onStop = ::stopGeneration,
                            onToggleShelf = ::toggleShelf,
                            dynamicSlot = topRightDynamicSlot,
                            onDynamicSlotClick = ::handleDynamicSlotClick,
                            onDynamicSlotDismiss = ::handleDynamicSlotDismiss,
                            onExportConversation = onExportFallback,
                            onNewTopic = onNewTopicFallback,
                            compactHeader = shellLayout.compactHeader,
                            hideCenterPersonaAvatar = hideTopBarPersonaAvatar,
                            readingWidthDp = 0,
                            conversationOffsetXPx = { 0f },
                            trailingEndInsetPx = { 0f },
                            personaRuntimeState = livePersonaRuntimeState,
                            personaRuntimeStateFlow = personaRawRuntimeStateFlow,
                            medallionOccluded = topMedallionOccluded,
                            modifier = Modifier.align(Alignment.TopStart),
                        )
                        app.amber.feature.ui.pages.personalagent.PersonalAgentAmberSeamOverlay(
                            visible = !stageState.isOpen && stageState.unseenCount > 0,
                            onOpenFromSeam = {
                                val controller = stageController ?: return@PersonalAgentAmberSeamOverlay
                                selectedStageArtifact = null
                                val personaTabForSeam = when (controller.state.unseenTarget) {
                                    app.amber.feature.ui.adaptive.StageContentKind.TASKS ->
                                        app.amber.feature.ui.adaptive.PersonaStageTab.TASKS
                                    app.amber.feature.ui.adaptive.StageContentKind.NOTES ->
                                        app.amber.feature.ui.adaptive.PersonaStageTab.NOTES
                                    app.amber.feature.ui.adaptive.StageContentKind.ARTIFACTS ->
                                        app.amber.feature.ui.adaptive.PersonaStageTab.ARTIFACTS
                                    else -> null
                                }
                                if (personaTabForSeam != null) {
                                    controller.openPersona(
                                        tab = personaTabForSeam,
                                        byUser = true,
                                        stageMode = shellLayout.stageMode,
                                    )
                                } else {
                                    controller.openFromSeam(shellLayout.stageMode)
                                }
                                when (personaTabForSeam) {
                                    app.amber.feature.ui.adaptive.PersonaStageTab.TASKS ->
                                        stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.TASKS)
                                    app.amber.feature.ui.adaptive.PersonaStageTab.NOTES ->
                                        stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CENTER)
                                    else -> Unit
                                }
                            },
                            modifier = Modifier.align(Alignment.TopEnd),
                        )
                    }
                }

                if (isInlineSplitPane && wideHeroInfo != null) {
                    app.amber.feature.ui.pages.personalagent.PersonalAgentInlineSplitPane(
                        stageState = stageState,
                        stageMode = shellLayout.stageMode,
                        stageWidthDp = shellLayout.stageWidthDp,
                        heroInfo = wideHeroInfo,
                        activeTaskCount = stage.activeTaskCount,
                        unreadNotesCount = stage.unreadNotesCount,
                        artifactCount = shelfItemCount,
                        recapNodeCount = recapStateSnapshot?.recap?.nodes?.size ?: 0,
                        recapLoading = recapStateSnapshot?.generating ?: false,
                        selectedArtifact = selectedStageArtifact,
                        onClose = onCloseWideStage,
                        onTogglePin = onToggleWideStagePin,
                        onOpenPersonaEditor = ::openPersonaEditorDirect,
                        onSelectPersonaTab = onSelectWidePersonaTab,
                        onBackToArtifactShelf = onBackToWideArtifactShelf,
                        onOpenProactiveSettings = { stage.onOpenProactiveSettings() },
                        onRefreshRecap = { vm.requestRecap(force = true) },
                        tasksBody = { stage.tasksStageBody?.invoke() },
                        notesBody = { stage.notesStageBody?.invoke() },
                        artifactsShelfBody = wideArtifactsShelfBody,
                        artifactDetailBody = wideArtifactDetailBody,
                        recapBody = wideRecapBody,
                        runBody = wideRunBody,
                        showVirtualScreenTab = stage.showVirtualScreenTab,
                        virtualScreenBody = stage.virtualScreenStageBody,
                    )
                }
            }

            if (isWideStage && !isInlineSplitPane && wideHeroInfo != null) {
                PersonalAgentTopChromeOverlay(
                    stage = stage,
                    conversationFlow = vm.conversation,
                    generating = loadingJob != null,
                    soulDisplayName = soulState.displayName,
                    shelfOpen = wideShelfHighlighted,
                    shelfItemCount = shelfItemCount,
                    onOpenWorkspace = ::openWorkspaceEntry,
                    onOpenAgentSoul = ::openPersonaEntry,
                    onTopicClick = {
                        when {
                            loadingJob != null -> jumpToLive()
                            recapEligible -> toggleRecap()
                            else -> toaster.show(context.getString(R.string.chat_island_recap_hint))
                        }
                    },
                    onStop = ::stopGeneration,
                    onToggleShelf = ::toggleShelf,
                    dynamicSlot = topRightDynamicSlot,
                    onDynamicSlotClick = ::handleDynamicSlotClick,
                    onDynamicSlotDismiss = ::handleDynamicSlotDismiss,
                    onExportConversation = onExportFallback,
                    onNewTopic = onNewTopicFallback,
                    compactHeader = shellLayout.compactHeader,
                    readingWidthDp = shellLayout.readingWidthDp,
                    conversationOffsetXPx = { animatedOffsetXPxState.value },
                    trailingEndInsetPx = { animatedTrailingEndInsetPxState.value },
                    personaRuntimeState = livePersonaRuntimeState,
                    personaRuntimeStateFlow = personaRawRuntimeStateFlow,
                    medallionOccluded = topMedallionOccluded,
                    modifier = Modifier.align(Alignment.TopStart),
                )

                app.amber.feature.ui.pages.personalagent.PersonalAgentCompanionStageHost(
                    stageState = stageState,
                    stageMode = shellLayout.stageMode,
                    stageWidthDp = shellLayout.stageWidthDp,
                    heroInfo = wideHeroInfo,
                    activeTaskCount = stage.activeTaskCount,
                    unreadNotesCount = stage.unreadNotesCount,
                    artifactCount = shelfItemCount,
                    recapNodeCount = recapStateSnapshot?.recap?.nodes?.size ?: 0,
                    recapLoading = recapStateSnapshot?.generating ?: false,
                    selectedArtifact = selectedStageArtifact,
                    onClose = onCloseWideStage,
                    onTogglePin = onToggleWideStagePin,
                    onOpenFromSeam = {
                        selectedStageArtifact = null
                        stageController!!.openFromSeam(shellLayout.stageMode)
                        when (stageController.state.content) {
                            app.amber.feature.ui.adaptive.StageContentKind.TASKS ->
                                stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.TASKS)
                            app.amber.feature.ui.adaptive.StageContentKind.NOTES ->
                                stage.onSyncBottomTab(app.amber.feature.ui.pages.personalagent.PersonalAgentModeTab.CENTER)
                            else -> Unit
                        }
                    },
                    onOpenPersonaEditor = ::openPersonaEditorDirect,
                    onSelectPersonaTab = onSelectWidePersonaTab,
                    onBackToArtifactShelf = onBackToWideArtifactShelf,
                    onOpenProactiveSettings = {
                        if (shellLayout.stageMode == app.amber.feature.ui.adaptive.StageMode.OVERLAY) {
                            stageController!!.close()
                        }
                        stage.onOpenProactiveSettings()
                    },
                    onRefreshRecap = { vm.requestRecap(force = true) },
                    tasksBody = { stage.tasksStageBody?.invoke() },
                    notesBody = { stage.notesStageBody?.invoke() },
                    artifactsShelfBody = wideArtifactsShelfBody,
                    artifactDetailBody = wideArtifactDetailBody,
                    recapBody = wideRecapBody,
                    runBody = wideRunBody,
                    showVirtualScreenTab = stage.showVirtualScreenTab,
                    virtualScreenBody = stage.virtualScreenStageBody,
                )
            }

            if (modelPickerOpen && effectiveModelDialogueRole == app.amber.feature.macgateway.GatewayEndpointRole.CLOUD) {
                app.amber.feature.ui.components.ai.CloudModelPickerSheet(
                    cloudConfigState = cloudConfigState,
                    providers = setting.providers,
                    onRefresh = {
                        cloudScope.launch { cloudSlot.refreshCloudConfiguration(force = true) }
                    },
                    onApply = { provider, modelId, baseUrl, apiKey ->
                        cloudSlot.updateCloudModelConfiguration(
                            provider = provider,
                            modelId = modelId,
                            baseUrl = baseUrl,
                            apiKey = apiKey,
                        )
                    },
                    onDismiss = {
                        val shouldReopenKeyboard = restoreKeyboardAfterModelPicker && modelSelectedDuringPicker
                        restoreKeyboardAfterModelPicker = false
                        modelSelectedDuringPicker = false
                        modelPickerOpen = false
                        if (shouldReopenKeyboard) {
                            pendingRestoreKeyboard = true
                        }
                    },
                    onAppliedSuccess = { updated ->
                        modelSelectedDuringPicker = true
                        val label = app.amber.feature.ui.components.ai.formatCloudActiveModelLabel(updated.model)
                        toaster.show(label?.let { "云端模型已切换为 $it" } ?: "云端模型已更新")
                        val shouldReopenKeyboard = restoreKeyboardAfterModelPicker
                        restoreKeyboardAfterModelPicker = false
                        modelSelectedDuringPicker = false
                        modelPickerOpen = false
                        if (shouldReopenKeyboard) {
                            pendingRestoreKeyboard = true
                        }
                    },
                )
            } else if (modelPickerOpen) {
                ModelPickerSheet(
                    modelId = currentChatModel?.id,
                    providers = setting.providers,
                    type = ModelType.CHAT,
                    allowPartialExpansion = true,
                    onSelect = { model ->
                        modelSelectedDuringPicker = true
                        vm.setChatModel(model)
                    },
                    onDismiss = {
                        val shouldReopenKeyboard = restoreKeyboardAfterModelPicker && modelSelectedDuringPicker
                        restoreKeyboardAfterModelPicker = false
                        modelSelectedDuringPicker = false
                        modelPickerOpen = false
                        if (shouldReopenKeyboard) {
                            pendingRestoreKeyboard = true
                        }
                    },
                    emptyHeader = {
                        TextButton(
                            onClick = {
                                restoreKeyboardAfterModelPicker = false
                                modelSelectedDuringPicker = false
                                modelPickerOpen = false
                                navController.navigate(Screen.SettingProvider)
                            },
                            modifier = Modifier.padding(horizontal = 16.dp),
                        ) {
                            Text(stringResource(R.string.chat_setup_configure))
                        }
                    },
                )
            }

            if (!isWideStage && sandboxOverlayOpen && sandboxActivity != null) {
                SandboxActivitySheet(
                    activity = sandboxActivity,
                    onDismiss = { sandboxOverlayOpen = false },
                    onCancel = if (canCancelSandbox) {
                        { vm.stopGeneration() }
                    } else {
                        null
                    },
                    onPrevious = if (canPreviewPrevious) {
                        { selectedSandboxIndex = currentSandboxIndex - 1 }
                    } else {
                        null
                    },
                    onNext = if (canPreviewNext) {
                        {
                            val next = currentSandboxIndex + 1
                            selectedSandboxIndex = if (next >= latestSandboxIndex) null else next
                        }
                    } else {
                        null
                    },
                )
            }

            if (renameOpen) {
                ChatTitleRenameDialog(
                    title = vm.conversation.value.title,
                    onDismiss = { renameOpen = false },
                    onConfirm = {
                        renameOpen = false
                        vm.updateTitle(it)
                    },
                )
            }

            if (agentSoulSheetOpen) {
                AgentSoulSheet(onDismiss = { agentSoulSheetOpen = false })
            }

            messageEditDraft?.let { editDraft ->
                val providerCatalog = koinInject<app.amber.ai.provider.ProviderCatalog>()
                val attachmentStrings = remember(context) {
                    app.amber.core.ai.vision.ImageAttachmentStrings.from(context)
                }
                ChatMessageEditSheet(
                    draft = editDraft,
                    generating = loadingJob != null,
                    submitting = inputActions.isSubmittingMessageEdit,
                    onSubmit = { editedText, regenerate ->
                        inputActions.submitMessageEdit(
                            draft = editDraft,
                            editedText = editedText,
                            regenerate = regenerate,
                            validateLocalAttachments = { parts ->
                                withContext(Dispatchers.IO) {
                                    app.amber.core.ai.vision.ImageAttachmentValidator.firstBlockingIssueForSend(
                                        parts = parts,
                                        settings = setting.forChatBot(stage.activeSpecialistBot),
                                        providerCatalog = providerCatalog,
                                        strings = attachmentStrings,
                                        isCloudOrMacTarget = false,
                                    )?.message
                                }
                            },
                            resolveMessage = context::getString,
                        )
                    },
                    onDismiss = {
                        if (messageEditDraft?.messageId == editDraft.messageId &&
                            messageEditDraft?.conversationId == editDraft.conversationId
                        ) {
                            messageEditDraft = null
                        }
                    },
                )
            }

            stage.workspaceSheet(
                if (isWideStage) stageState.drawerOpen else workspaceSheetOpen,
                isWideStage,
                conversation.messageNodes.isNotEmpty(),
                soulState.displayName,
                {
                    if (isWideStage) {
                        stageController!!.closeDrawer()
                    } else {
                        workspaceSheetOpen = false
                    }
                },
                {
                    if (isInlineSplitPane) {
                        val controller = stageController ?: return@workspaceSheet
                        controller.closeDrawer()
                        selectedStageArtifact = null
                        controller.openPersona(
                            tab = app.amber.feature.ui.adaptive.PersonaStageTab.ARTIFACTS,
                            byUser = true,
                            stageMode = shellLayout.stageMode,
                        )
                        if (controller.state.pinnedOnExpanded) stage.onPersistPinPreference()
                    } else if (isWideStage) {
                        stageController!!.closeDrawer()
                        selectedStageArtifact = null
                        stageController.openArtifact(
                            subKind = app.amber.feature.ui.adaptive.StageArtifactSubKind.SHELF,
                            byUser = true,
                            stageMode = shellLayout.stageMode,
                        )
                        if (stageController.state.pinnedOnExpanded) stage.onPersistPinPreference()
                    } else {
                        workspaceSheetOpen = false
                        recapOpen = false
                        shelfOpen = true
                    }
                },
                {
                    if (isWideStage) {
                        stageController!!.closeDrawer()
                    } else {
                        workspaceSheetOpen = false
                    }
                    closeHeaderPanels()
                    openPersonaEditorDirect()
                },
                if (cloudGatewayState.connection != null && crossDeviceFeatures.handoffsSupported) {
                    {
                        if (isWideStage) {
                            stageController!!.closeDrawer()
                        } else {
                            workspaceSheetOpen = false
                        }
                        cloudScope.launch {
                            try {
                                val selfId = cloudGatewayState.connection?.deviceId
                                val peers = runCatching {
                                    cloudSlot.listPairedDeviceCapabilities(cloudGatewayState.generation)
                                }.getOrDefault(cloudSlot.deviceToolLoopState.value.pairedDevices)
                                    .filter { it.live && it.deviceId != selfId }
                                if (conversation.id != vm.conversation.value.id) return@launch
                                if (peers.isEmpty()) {
                                    toaster.show("当前没有可接力的在线设备")
                                    return@launch
                                }
                                if (peers.size > 1) {
                                    handoffDevicePickerChoices = peers
                                    return@launch
                                }
                                val singleTarget = peers.single()
                                val source = conversation
                                crossDeviceTools.sendHandoff(
                                    conversation = source,
                                    deviceId = singleTarget.deviceId,
                                    targetDeviceName = singleTarget.deviceName,
                                    dialogueRole = dialogueRole,
                                    authorization = app.amber.feature.tools.CrossDeviceOutboundAuthorization.forUserHandoff(
                                        conversationId = source.id.toString(),
                                        targetDeviceId = singleTarget.deviceId,
                                    ),
                                )
                                val label = singleTarget.deviceName.ifBlank { "其他设备" }
                                toaster.show("已发往$label，可在对方设备继续")
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: MacGatewayException.NotFound) {
                                // The repository hides the action when the endpoint is unavailable.
                            } catch (_: Exception) {
                                toaster.show("发起对话接力失败，请稍后重试", type = ToastType.Error)
                            }
                        }
                    }
                } else null,
            )

            val pickerChoices = handoffDevicePickerChoices
            if (pickerChoices != null) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { handoffDevicePickerChoices = null },
                    title = { Text("选择接力目标设备") },
                    text = {
                        androidx.compose.foundation.layout.Column {
                            pickerChoices.forEach { dev ->
                                val label = dev.deviceName.ifBlank {
                                    CrossDeviceWave2Contract.formatPlatformLabel(dev.platform)
                                }
                                TextButton(onClick = {
                                    handoffDevicePickerChoices = null
                                    cloudScope.launch {
                                        try {
                                            val source = conversation
                                            crossDeviceTools.sendHandoff(
                                                conversation = source,
                                                deviceId = dev.deviceId,
                                                targetDeviceName = label,
                                                dialogueRole = dialogueRole,
                                                authorization = app.amber.feature.tools.CrossDeviceOutboundAuthorization.forUserHandoff(
                                                    conversationId = source.id.toString(),
                                                    targetDeviceId = dev.deviceId,
                                                ),
                                            )
                                            toaster.show("已发往$label，可在对方设备继续")
                                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            toaster.show("发起对话接力失败，请稍后重试", type = ToastType.Error)
                                        }
                                    }
                                }) {
                                    Text(label, maxLines = 1)
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { handoffDevicePickerChoices = null }) { Text("取消") }
                    },
                )
            }

            if (voiceCallSlice.phase.isActive &&
                voiceCallSlice.presentationMode == app.amber.feature.voice.VoiceCallPresentationMode.IMMERSIVE_ORB &&
                (voiceCallSlice.conversationId == null || voiceCallSlice.conversationId == conversation.id)
            ) {
                ChatScaffoldVoiceOrbHost(
                    voiceCallManager = voiceCallManager,
                    voiceVisualLaunchers = voiceVisualLaunchers,
                )
            }
        }
    }  // end CompositionLocalProvider(LocalTimelineHighlight)
}

@Composable
private fun PersonalAgentTopChromeOverlay(
    stage: PersonalAgentStage,
    conversationFlow: kotlinx.coroutines.flow.StateFlow<Conversation>,
    generating: Boolean,
    soulDisplayName: String,
    shelfOpen: Boolean,
    shelfItemCount: Int,
    onOpenWorkspace: () -> Unit,
    onOpenAgentSoul: () -> Unit,
    onTopicClick: () -> Unit,
    onStop: () -> Unit,
    onToggleShelf: () -> Unit,
    dynamicSlot: TopRightDynamicSlot = TopRightDynamicSlot.None,
    onDynamicSlotClick: (TopRightDynamicSlot.Active) -> Unit = {},
    onDynamicSlotDismiss: (TopRightDynamicSlot.Active) -> Unit = {},
    onExportConversation: (() -> Unit)? = null,
    onNewTopic: (() -> Unit)? = null,
    compactHeader: Boolean = false,
    hideCenterPersonaAvatar: Boolean = false,
    readingWidthDp: Int = 0,
    conversationOffsetXPx: () -> Float = { 0f },
    trailingEndInsetPx: () -> Float = { 0f },
    personaRuntimeState: PersonaAvatarRuntimeState =
        if (generating) PersonaAvatarRuntimeState.WORKING
        else PersonaAvatarRuntimeState.IDLE,
    personaRuntimeStateFlow: kotlinx.coroutines.flow.Flow<PersonaAvatarRuntimeState>? = null,
    medallionOccluded: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val titleFlow = remember(conversationFlow) {
        conversationFlow.map { it.title }.distinctUntilChanged()
    }
    val title by titleFlow.collectAsStateWithLifecycle(initialValue = conversationFlow.value.title)
    val rawPersonaRuntimeState = personaRuntimeStateFlow
        ?.collectAsStateWithLifecycle(initialValue = personaRuntimeState)
        ?.value
        ?: personaRuntimeState
    val stabilizedPersonaRuntimeState = rememberStabilizedPersonaAvatarState(
        rawState = rawPersonaRuntimeState,
        resetKey = personaRuntimeStateFlow ?: conversationFlow,
    )
    Box(modifier = modifier) {
        stage.topChrome(
            PersonalAgentTopBarState(
                title = title,
                generating = generating,
                soulDisplayName = soulDisplayName,
                shelfOpen = shelfOpen,
                shelfItemCount = shelfItemCount,
                onOpenWorkspace = onOpenWorkspace,
                onOpenAgentSoul = onOpenAgentSoul,
                onTopicClick = onTopicClick,
                onStop = onStop,
                onToggleShelf = onToggleShelf,
                dynamicSlot = dynamicSlot,
                onDynamicSlotClick = onDynamicSlotClick,
                onDynamicSlotDismiss = onDynamicSlotDismiss,
                onExportConversation = onExportConversation,
                onNewTopic = onNewTopic,
                compactHeader = compactHeader,
                hideCenterPersonaAvatar = hideCenterPersonaAvatar,
                readingWidthDp = readingWidthDp,
                conversationOffsetXPx = conversationOffsetXPx,
                trailingEndInsetPx = trailingEndInsetPx,
                personaRuntimeState = stabilizedPersonaRuntimeState,
                medallionOccluded = medallionOccluded,
            ),
        )
    }
}

private data class PersonaAvatarExternalSignals(
    val generating: Boolean,
    val sandboxToolName: String?,
    val sandboxToolStatus: ToolActivityStatus?,
    val isHandoffActive: Boolean,
    val needsInput: Boolean,
)

private data class ChatScaffoldVoiceSlice(
    val phase: app.amber.feature.voice.VoiceCallPhase = app.amber.feature.voice.VoiceCallPhase.IDLE,
    val presentationMode: app.amber.feature.voice.VoiceCallPresentationMode = app.amber.feature.voice.VoiceCallPresentationMode.INLINE_TALK_BAR,
    val conversationId: Uuid? = null,
    val realtimeCallId: String? = null,
    val isMuted: Boolean = false,
    val showsChatTalkBar: Boolean = false,
)

@Composable
private fun ChatScaffoldVoiceOrbHost(
    voiceCallManager: app.amber.feature.voice.VoiceCallSessionManager,
    voiceVisualLaunchers: app.amber.feature.voice.VoiceCallVisualLaunchers,
) {
    val voiceCallState by voiceCallManager.uiState.collectAsStateWithLifecycle()
    app.amber.feature.voice.VoiceCallImmersiveOrbOverlay(
        uiState = voiceCallState,
        onCollapseToBar = {
            voiceCallManager.setPresentationMode(
                app.amber.feature.voice.VoiceCallPresentationMode.INLINE_TALK_BAR,
            )
        },
        onInterrupt = voiceCallManager::interruptAndListen,
        onToggleMute = voiceCallManager::toggleMute,
        onToggleSpeaker = voiceCallManager::toggleSpeakerRoute,
        onEndCall = voiceCallManager::endCall,
        onToggleTranscript = voiceCallManager::toggleLiveTranscript,
        onTogglePushToTalk = voiceCallManager::togglePushToTalk,
        onInterruptMode = voiceCallManager::updateInterruptMode,
        onReadingCommand = { voiceCallManager.applyReadingCommand(it) },
        onReadingSpeed = voiceCallManager::setReadingSpeed,
        onReadingJump = { voiceCallManager.jumpToReadingChunk(it) },
        attachments = voiceVisualLaunchers,
        audioLevelsFlow = voiceCallManager.audioLevels,
    )
}

private sealed interface ResolvedCrossDeviceFile {
    data class Ready(
        val file: java.io.File,
        val fileName: String,
        val mimeType: String,
    ) : ResolvedCrossDeviceFile

    data class Expired(val isImage: Boolean) : ResolvedCrossDeviceFile
    data class Failed(val message: String) : ResolvedCrossDeviceFile
}

internal fun isCrossDeviceRelayExpiredError(error: Throwable): Boolean =
    error is app.amber.feature.macgateway.MacGatewayException.NotFound ||
        (error is app.amber.feature.macgateway.MacGatewayException.Server && error.statusCode in setOf(404, 410))
