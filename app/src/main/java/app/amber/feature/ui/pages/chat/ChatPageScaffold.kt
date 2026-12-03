package app.amber.feature.ui.pages.chat

import app.amber.feature.ui.utils.AmberTraceSection
import app.amber.feature.ui.utils.ChatPerfCommandBridge
import app.amber.feature.ui.utils.ChatPerfTrace
import app.amber.feature.ui.utils.amberTraceMeasure
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.ModelType
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.macgateway.CloudDialogueAttachmentUploader
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.PreparedCloudDialoguePayload
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.ui.components.ai.AgentSoulSheet
import app.amber.feature.ui.components.ai.ModelMenuReasoningFooter
import app.amber.feature.ui.components.ai.ModelPickerSheet
import app.amber.feature.ui.components.ai.pickerModelsByProvider
import app.amber.feature.ui.components.ai.reasoningLevelsForModel
import app.amber.core.settings.Settings
import app.amber.core.settings.findProvider
import app.amber.core.settings.defaultReasoningLevelForModel
import app.amber.core.context.ActiveCompactBoundary
import app.amber.core.context.CompactLifecycleState
import app.amber.core.context.ConversationCompact
import app.amber.core.model.Conversation
import app.amber.core.service.ChatError
import app.amber.core.service.PendingUserMessage
import app.amber.core.service.PendingUserMessageMode
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.components.ai.SandboxActivitySheet
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.components.ui.ImagePreviewDialog
import app.amber.agent.R
import app.amber.core.service.VIRTUAL_SCREEN_EXECUTOR
import app.amber.agent.Screen
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.context.Navigator
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.feature.ui.pages.setting.describe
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
    val ttsPlaybackState by ttsPlayer.state.collectAsStateWithLifecycle()
    val voiceCallState by voiceCallManager.uiState.collectAsStateWithLifecycle()
    val voiceVisualLaunchers = app.amber.feature.voice.rememberVoiceCallVisualLaunchers(
        conversationId = conversation.id,
        filesManager = koinInject(),
        callManager = voiceCallManager,
    )
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    var agentSoulSheetOpen by rememberSaveable { mutableStateOf(false) }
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
    val activeTaskProgressFlow = remember(conversationIdString, remoteGateway, localAsyncTaskCoordinator) {
        val sourceFlow = remoteGateway?.cloudDialogueState ?: localAsyncTaskCoordinator.uiState
        sourceFlow
            .map { state ->
                state.activeTasksForConversation(conversationIdString)
                    .lastOrNull { remoteGateway != null || it.executorKind != VIRTUAL_SCREEN_EXECUTOR }
                    ?.progressText
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
            .distinctUntilChanged()
    }
    val activeTaskProgressText by activeTaskProgressFlow.collectAsStateWithLifecycle(initialValue = null)
    val remoteDialogueUiFlow = remember(remoteGateway) {
        remoteGateway?.cloudDialogueState ?: kotlinx.coroutines.flow.flowOf(null)
    }
    val remoteDialogueUiState by remoteDialogueUiFlow.collectAsStateWithLifecycle(
        initialValue = remoteGateway?.cloudDialogueState?.value,
    )
    val remoteSupportsReplyRef = remoteDialogueUiState?.supportsReplyRef == true
    val remoteSupportsReaction = remoteDialogueUiState?.supportsReaction == true
    val animatedReactionKeys = remoteDialogueUiState?.recentlyAnimatedReactionKeys.orEmpty()
    val livingStatus by vm.livingStatus.collectAsStateWithLifecycle()
    val effectiveProcessingStatus = app.amber.core.service.sanitizeSingleLineStatusText(
        processingStatus?.trim()?.takeIf { it.isNotEmpty() }
            ?: activeTaskProgressText
            ?: if (!isCloudDialogueActive) livingStatus?.trim()?.takeIf { it.isNotEmpty() } else null,
    )
    val fallbackProcessingStatus = stringResource(R.string.chat_inline_status_preparing_reply)
    val pacedProcessingStatus = rememberPacedInlineStatus(
        active = loadingJob != null || effectiveProcessingStatus != null,
        rawStatus = effectiveProcessingStatus,
        fallbackStatus = fallbackProcessingStatus,
        resetKey = conversation.id to composerGeneration,
    )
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
    )
    val sandboxTimeline = sandboxProjection.timeline
    val scopedLiveSandboxActivity = sandboxProjection.scopedLiveActivity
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
    val inputActions = ChatPageInputActions(
        input = inputState,
        submission = inputSubmissionOwner,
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
            if (dialogueRole != stageDialogueRole(macGatewayRepository.selectedDialogueRole.value, stage.activeSpecialistBot)) {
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
                    !remoteGateway.state.value.isCloudDialogueActive ||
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
                    accepted = inputActions.send(PendingUserMessageMode.FOLLOWUP, parts, null)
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
    val crossDeviceApprovals by macGatewayRepository.crossDeviceApprovals.collectAsStateWithLifecycle()
    val crossDeviceHandoffs by macGatewayRepository.crossDeviceHandoffs.collectAsStateWithLifecycle()
    var wave2OverlayBusy by remember { mutableStateOf(false) }
    val isCloudHostSelected = dialogueRole == app.amber.feature.macgateway.GatewayEndpointRole.CLOUD
    val isMacHostSelected = dialogueRole == app.amber.feature.macgateway.GatewayEndpointRole.MAC
    val effectiveModelDialogueRole = dialogueRole.takeUnless { inputState.isEditing() }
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
        inputState.isEditing() -> true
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
    var recapOpen by remember(conversation.id) { mutableStateOf(false) }
    var shelfOpen by remember(conversation.id) { mutableStateOf(false) }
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
    val activityLifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(activityCenter, conversation.id, activityLifecycleOwner) {
        activityCenter.consumeWhileResumed(
            activityLifecycleOwner.lifecycle,
            conversation.id.toString(),
        )
    }
    // Contract 2026-12-03 §0.2 & §2.4: poll /v2/cross-device/inbox immediately on foreground
    // and every 10 seconds while the chat page is visible; materialize approvals, handoffs,
    // and relay files into the conversation timeline as persisted crossDeviceCards.
    LaunchedEffect(macGatewayRepository, conversationStore, conversation.id, activityLifecycleOwner) {
        activityLifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                runCatching {
                    macGatewayRepository.pollAllCrossDeviceInboxes()
                    app.amber.feature.macgateway.CrossDeviceInboxCardProjector.materializeIntoConversation(
                        conversationStore = conversationStore,
                        conversationId = conversation.id,
                        approvals = macGatewayRepository.crossDeviceApprovals.value,
                        handoffs = macGatewayRepository.crossDeviceHandoffs.value,
                        relayItems = macGatewayRepository.incomingRelayItems.value,
                    )
                }
                delay(app.amber.feature.macgateway.CrossDeviceUnifiedContract.FOREGROUND_INBOX_POLL_INTERVAL_MS)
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
    val floatingTopInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() +
        app.amber.feature.ui.pages.personalagent.PersonalAgentTopChromeHeight
    val personalAgentStartSuggestions = if (conversation.messageNodes.isEmpty()) {
        rememberChatStartSuggestions(vm, setting).value
    } else {
        emptyList()
    }
    fun closeHeaderPanels() {
        recapOpen = false
        shelfOpen = false
    }
    fun toggleShelf() {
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
        if (recapOpen) {
            recapOpen = false
        } else {
            closeHeaderPanels()
            recapOpen = true
            vm.requestRecap()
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
        ttsPlaybackState.activeMessageId,
        setting.providers,
    ) {
        app.amber.feature.ui.components.message.ChatMessageInteractionCallbacks(
            canReply = { msg ->
                !inputState.isEditing() && canOfferQuoteReply(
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
            speakingMessageId = ttsPlaybackState.activeMessageId,
            onToggleReadAloud = { msg ->
                val msgId = msg.id.toString()
                if (ttsPlaybackState.isSpeaking && ttsPlaybackState.activeMessageId == msgId) {
                    ttsPlayer.stop()
                } else {
                    val rawText = msg.parts
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                    val profile = voiceSettingsStore.activeTtsProfile()
                    val apiKey = voiceSettingsStore.resolvedTtsApiKey(profile, setting.providers)
                    val baseUrl = voiceSettingsStore.resolvedTtsBaseUrl(profile, setting.providers)
                    ttsPlayer.speak(
                        text = rawText,
                        profile = profile,
                        apiKey = apiKey,
                        baseUrl = baseUrl,
                        messageId = msgId,
                    )
                }
            },
        )
    }
    val crossDeviceCardActions = remember(
        conversation.id,
        macGatewayRepository,
        conversationStore,
        filesManager,
        activity,
    ) {
        suspend fun resolveOrDownloadFile(card: UIMessagePart.CrossDeviceCard): Triple<java.io.File, String, String>? {
            val localPath = (card.payload["localPath"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
            val name = (card.payload["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() } ?: card.title.ifBlank { "file" }
            val mimeType = (card.payload["mimeType"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "application/octet-stream"
            if (localPath != null) {
                val rawPath = if (localPath.startsWith("file://")) {
                    android.net.Uri.parse(localPath).path ?: localPath
                } else localPath
                val existing = java.io.File(rawPath)
                if (existing.exists()) return Triple(existing, name, mimeType)
            }
            val relayId = (card.payload["relayId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
            val slot = macGatewayRepository.preferredRelaySlot() ?: return null
            val detail = slot.getRelayItem(relayId, expectedGeneration = slot.connectionGeneration.value)
            val b64 = detail.dataBase64?.takeIf { it.isNotBlank() } ?: return null
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                app.amber.feature.macgateway.RelayContract.decodeBase64Capped(b64)
            }
            val safeName = app.amber.feature.tools.SafeMediaSourceResolver.ensureExtension(
                app.amber.feature.tools.SafeMediaSourceResolver.sanitizeDisplayName(name),
                detail.mimeType.ifBlank { mimeType },
            )
            val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val dir = filesManager.getChatMediaDir(conversation.id)
                val dest = java.io.File(dir, "${java.util.UUID.randomUUID()}_$safeName")
                val staged = java.io.File.createTempFile("xdev-file-", ".tmp", dir)
                try {
                    staged.writeBytes(bytes)
                    filesManager.publishChatMediaFile(staged, dest)
                    dest
                } finally {
                    staged.delete()
                }
            }
            return Triple(saved, safeName, detail.mimeType.ifBlank { mimeType })
        }

        app.amber.feature.ui.components.message.CrossDeviceCardActions(
            onScreenRefresh = { card ->
                val deviceId = (card.payload["deviceId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val prompt = if (deviceId != null) {
                    "再帮我看一次 ${card.sourceDeviceName.ifBlank { deviceId }} 的屏幕画面"
                } else {
                    "再帮我看一次本机虚拟屏画面"
                }
                vm.handleMessageSend(listOf(UIMessagePart.Text(prompt)))
            },
            onOpenFile = { card ->
                cloudScope.launch {
                    try {
                        val resolved = resolveOrDownloadFile(card)
                        if (resolved == null) {
                            toaster.show("文件已过期或暂时无法下载", type = ToastType.Error)
                        } else {
                            app.amber.feature.ui.components.message.openLocalFileUri(
                                context,
                                resolved.first.absolutePath,
                                resolved.third,
                            )
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        toaster.show("打开文件失败，请稍后重试", type = ToastType.Error)
                    }
                }
            },
            onSendFileToAgent = { card ->
                cloudScope.launch {
                    try {
                        val resolved = resolveOrDownloadFile(card)
                        if (resolved == null) {
                            toaster.show("文件已过期或暂时无法下载", type = ToastType.Error)
                            return@launch
                        }
                        val (file, fileName, mime) = resolved
                        val fileUri = android.net.Uri.fromFile(file).toString()
                        val attachmentPart: UIMessagePart = when {
                            mime.startsWith("image/", ignoreCase = true) -> UIMessagePart.Image(url = fileUri)
                            mime.startsWith("video/", ignoreCase = true) -> UIMessagePart.Video(url = fileUri, mime = mime)
                            mime.startsWith("audio/", ignoreCase = true) -> UIMessagePart.Audio(url = fileUri, fileName = fileName, mime = mime)
                            else -> UIMessagePart.Document(url = fileUri, fileName = fileName, mime = mime)
                        }
                        vm.handleMessageSend(
                            listOf(
                                attachmentPart,
                                UIMessagePart.Text("请帮我处理这个文件：$fileName"),
                            ),
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        toaster.show("文件准备失败，请稍后重试", type = ToastType.Error)
                    }
                }
            },
            onResolveApproval = { card, decision, answer ->
                val requestId = (card.payload["requestId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@CrossDeviceCardActions
                val entry = macGatewayRepository.crossDeviceApprovals.value.firstOrNull { it.item.id == requestId }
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
                                { host.verifyGatewayApproval(entry.item.riskLevel, entry.item.toolName) }
                            },
                        )
                        val nextStatus = when (response.status) {
                            CrossDeviceWave2Contract.STATUS_APPROVED,
                            CrossDeviceWave2Contract.STATUS_ANSWERED,
                            CrossDeviceWave2Contract.STATUS_ALREADY_RESOLVED,
                            -> app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_DONE
                            else -> app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_FAILED
                        }
                        conversationStore.upsertCrossDeviceCard(conversation.id, card.copy(status = nextStatus))
                        val msg = when (response.status) {
                            CrossDeviceWave2Contract.STATUS_APPROVED -> "已批准操作"
                            CrossDeviceWave2Contract.STATUS_ANSWERED -> "已提交你的回答"
                            CrossDeviceWave2Contract.STATUS_ALREADY_RESOLVED -> "这项确认已在其他设备处理"
                            else -> "已拒绝该操作"
                        }
                        toaster.show(msg)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        toaster.show(error.describe(context), type = ToastType.Error)
                    }
                }
            },
            onContinueHandoff = { card ->
                val handoffId = (card.payload["handoffId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@CrossDeviceCardActions
                cloudScope.launch {
                    try {
                        val entry = macGatewayRepository.crossDeviceHandoffs.value.firstOrNull { it.item.id == handoffId }
                        val item = entry?.item
                        if (entry != null) {
                            macGatewayRepository.acceptHandoff(entry)
                        }
                        val sourceLabel = item?.sourceLabel()
                            ?: card.sourceDeviceName.ifBlank { "其他设备" }
                        val summary = item?.summary
                            ?: (card.payload["summary"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                        val title = item?.title?.takeIf { it.isNotBlank() }
                            ?: (card.payload["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                            ?: "从 $sourceLabel 接力"
                        val pendingTask = item?.pendingTask
                            ?: (card.payload["pendingTask"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                        val messages = item?.resolvedMessages() ?: (card.payload["messages"] as? kotlinx.serialization.json.JsonArray)
                            .orEmpty()
                            .mapNotNull { el ->
                                val obj = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                                val r = (obj["role"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "user"
                                val t = (obj["text"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                                if (t.isBlank()) null else app.amber.feature.macgateway.HandoffMessageItem(role = r, text = t)
                            }
                        conversationStore.upsertCrossDeviceCard(
                            conversation.id,
                            card.copy(status = app.amber.feature.macgateway.CrossDeviceUnifiedContract.CARD_STATUS_DONE),
                        )
                        val newConvId = kotlin.uuid.Uuid.random()
                        conversationStore.createHandoffConversation(
                            conversationId = newConvId,
                            title = title,
                            sourceLabel = sourceLabel,
                            summary = summary,
                            messages = messages,
                            pendingTask = pendingTask,
                        )
                        navController.navigate(Screen.Chat(id = newConvId.toString())) {
                            launchSingleTop = true
                        }
                        toaster.show("已进入从 $sourceLabel 接力的新会话")
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        toaster.show("接续对话失败，请稍后重试", type = ToastType.Error)
                    }
                }
            },
        )
    }

    CompositionLocalProvider(
        LocalTimelineHighlight provides timelineHighlight,
        LocalChatSendStage provides sendStage,
        app.amber.feature.ui.components.message.LocalChatMessageInteraction provides messageInteraction,
        app.amber.feature.ui.components.message.LocalCrossDeviceCardActions provides crossDeviceCardActions,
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
            val voiceCallActiveOnConversation = voiceCallState.phase.keepsCallSurfaceVisible &&
                (voiceCallState.conversationId == null || voiceCallState.conversationId == conversation.id)
            val composerBackdropColor = if (voiceCallActiveOnConversation) {
                Color.Transparent
            } else {
                app.amber.feature.ui.theme.LocalAmberTokens.current.bg
            }
            ChatImeStageLayout(
                imeController = imeController,
                backdropColor = composerBackdropColor,
                modifier = Modifier
                    .fillMaxSize()
                    .amberTraceMeasure("Amber ChatPage measure"),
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
                            onOpenConversation = { sourceId -> navController.navigate(Screen.Chat(id = sourceId.toString())) },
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
                            activeCallId = voiceCallState.realtimeCallId.takeIf { voiceCallState.phase.isActive },
                            agentDisplayName = soulState.displayName,
                            inputState = inputState,
                            inputActions = inputActions,
                            loading = loadingJob != null,
                            processingStatus = pacedProcessingStatus,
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
                            timelineHighlight = timelineHighlight,
                        )
                        if (voiceCallActiveOnConversation) {
                            app.amber.feature.voice.VoiceCallTimelineBottomGlow(
                                phase = voiceCallState.phase,
                                isMuted = voiceCallState.isMuted,
                                modifier = Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    }
                },
                topOverlay = {
                    Box(modifier = Modifier.fillMaxSize()) {
                        PersonalAgentTopChromeOverlay(
                            stage = stage,
                            conversationFlow = vm.conversation,
                            generativeUiSetting = setting.agentRuntime.generativeUi,
                            generating = loadingJob != null,
                            soulDisplayName = soulState.displayName,
                            shelfOpen = shelfOpen,
                            onOpenWorkspace = {
                                closeHeaderPanels()
                                workspaceSheetOpen = true
                            },
                            onOpenAgentSoul = {
                                closeHeaderPanels()
                                agentSoulSheetOpen = true
                            },
                            onTopicClick = {
                                when {
                                    loadingJob != null -> jumpToLive()
                                    recapEligible -> toggleRecap()
                                    else -> toaster.show(context.getString(R.string.chat_island_recap_hint))
                                }
                            },
                            onStop = ::stopGeneration,
                            onToggleShelf = ::toggleShelf,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )

                        val materializedCardIds = remember(conversation.messageNodes) {
                            conversation.messageNodes.asSequence()
                                .flatMap { it.currentMessage.parts.asSequence() }
                                .filterIsInstance<UIMessagePart.CrossDeviceCard>()
                                .map { it.cardId }
                                .toSet()
                        }
                        val unmaterializedApproval = crossDeviceApprovals.firstOrNull { entry ->
                            "approval:${entry.slotRole.name}:${entry.item.id}" !in materializedCardIds
                        }
                        val unmaterializedHandoff = crossDeviceHandoffs.firstOrNull { entry ->
                            "handoff:in:${entry.item.id}" !in materializedCardIds
                        }
                        CrossDeviceWave2ChatOverlay(
                            visible = !recapOpen && !shelfOpen && !modeOverlayOpen,
                            approval = unmaterializedApproval,
                            handoff = unmaterializedHandoff,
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
                                                { host.verifyGatewayApproval(entry.item.riskLevel, entry.item.toolName) }
                                            },
                                        )
                                        val msg = when (response.status) {
                                            CrossDeviceWave2Contract.STATUS_APPROVED -> "已批准跨端操作"
                                            CrossDeviceWave2Contract.STATUS_ANSWERED -> "已提交你的回答"
                                            CrossDeviceWave2Contract.STATUS_ALREADY_RESOLVED -> "这项确认已在其他设备处理"
                                            else -> "已拒绝该操作"
                                        }
                                        toaster.show(msg)
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        toaster.show(error.describe(context), type = ToastType.Error)
                                    } finally {
                                        wave2OverlayBusy = false
                                    }
                                }
                            },
                            onContinueHandoff = { entry ->
                                if (wave2OverlayBusy) return@CrossDeviceWave2ChatOverlay
                                wave2OverlayBusy = true
                                cloudScope.launch {
                                    try {
                                        if (!macGatewayRepository.acceptHandoff(entry)) {
                                            toaster.show("接力已失效或对话主机未连接", type = ToastType.Error)
                                            return@launch
                                        }
                                        val newConvId = kotlin.uuid.Uuid.random()
                                        val item = entry.item
                                        conversationStore.createHandoffConversation(
                                            conversationId = newConvId,
                                            title = item.title?.takeIf { it.isNotBlank() } ?: "从 ${item.sourceLabel()} 接力",
                                            sourceLabel = item.sourceLabel(),
                                            summary = item.summary,
                                            messages = item.resolvedMessages(),
                                            pendingTask = item.pendingTask,
                                        )
                                        navController.navigate(Screen.Chat(id = newConvId.toString())) { launchSingleTop = true }
                                        toaster.show("已进入从 ${item.sourceLabel()} 接力的新会话")
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        toaster.show("接续对话失败，请重试", type = ToastType.Error)
                                    } finally {
                                        wave2OverlayBusy = false
                                    }
                                }
                            },
                            onDismissHandoff = { entry ->
                                if (wave2OverlayBusy) return@CrossDeviceWave2ChatOverlay
                                wave2OverlayBusy = true
                                cloudScope.launch {
                                    try {
                                        macGatewayRepository.dismissHandoff(entry)
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        toaster.show("关闭接力失败，请重试", type = ToastType.Error)
                                    } finally {
                                        wave2OverlayBusy = false
                                    }
                                }
                            },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = floatingTopInset),
                        )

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

                        shelfImagePreview?.let { url ->
                            ImagePreviewDialog(images = listOf(url)) { shelfImagePreview = null }
                        }
                    }
                },
            )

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
                val providers = setting.providers.filter { it.enabled }
                val availableModels = remember(providers) {
                    providers.pickerModelsByProvider(ModelType.CHAT, preferredInputModality = null)
                }
                val hasModels = availableModels.values.any { it.isNotEmpty() }
                val reasoningModel = currentChatModel?.takeIf { ModelAbility.REASONING in it.abilities }
                val reasoningLevels = reasoningModel?.let(::reasoningLevelsForModel).orEmpty()
                // Freeze footer presence for this open session so picking a reasoning model does
                // not suddenly insert a footer mid-dismiss and jerk the sheet height.
                val showReasoningFooter = remember {
                    reasoningModel != null && reasoningLevels.isNotEmpty()
                }
                ModelPickerSheet(
                    modelId = setting.chatModelId.takeIf { currentChatModel != null },
                    providers = providers,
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
                    header = {
                        if (!hasModels) {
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
                        } else if (conversation.messageNodes.isNotEmpty()) {
                            ChatModelMenuUsageHeader(vm.conversation, contextCompacts, currentChatModel)
                        }
                    },
                    footer = if (showReasoningFooter && reasoningModel != null && reasoningLevels.isNotEmpty()) {
                        {
                            ModelMenuReasoningFooter(
                                currentLevel = setting.rememberedReasoningLevelsByModelId[reasoningModel.id.toString()]
                                    ?: if (setting.reasoningLevel == ReasoningLevel.AUTO) {
                                        setting.defaultReasoningLevelForModel(reasoningModel)
                                    } else {
                                        setting.reasoningLevel
                                    },
                                levels = reasoningLevels,
                                onChange = { level -> vm.setChatReasoningLevel(reasoningModel.id, level) },
                            )
                        }
                    } else null,
                )
            }

            if (sandboxOverlayOpen && sandboxActivity != null) {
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

            stage.workspaceSheet(
                workspaceSheetOpen,
                conversation.messageNodes.isNotEmpty(),
                soulState.displayName,
                { workspaceSheetOpen = false },
                {
                    workspaceSheetOpen = false
                    recapOpen = false
                    shelfOpen = true
                },
                {
                    workspaceSheetOpen = false
                    closeHeaderPanels()
                    agentSoulSheetOpen = true
                },
                if (macGatewayRepository.preferredHandoffSlot(dialogueRole) != null) {
                    {
                        workspaceSheetOpen = false
                        val handoffSlot = macGatewayRepository.preferredHandoffSlot(dialogueRole)
                        if (handoffSlot == null) {
                            toaster.show("请先在「Amber 多终端」中配对设备", type = ToastType.Error)
                        } else {
                            val generation = composerGeneration ?: handoffSlot.connectionGeneration.value
                            cloudScope.launch {
                                try {
                                    val req = buildConversationHandoffRequest(
                                        conversation = vm.conversation.value,
                                        dialogueRole = dialogueRole,
                                    )
                                    handoffSlot.createHandoff(req, expectedGeneration = generation)
                                    toaster.show("已发往其他设备，可在 Mac 或其他端一键继续")
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (_: MacGatewayException.NotFound) {
                                    toaster.show("当前连接的服务端暂未开启对话接力", type = ToastType.Error)
                                } catch (_: Exception) {
                                    toaster.show("发起对话接力失败，请稍后重试", type = ToastType.Error)
                                }
                            }
                        }
                    }
                } else null,
            )

            if (voiceCallState.phase.isActive &&
                voiceCallState.presentationMode == app.amber.feature.voice.VoiceCallPresentationMode.IMMERSIVE_ORB &&
                (voiceCallState.conversationId == null || voiceCallState.conversationId == conversation.id)
            ) {
                app.amber.feature.voice.VoiceCallImmersiveOrbOverlay(
                    uiState = voiceCallState,
                    onCollapseToBar = {
                        voiceCallManager.setPresentationMode(
                            app.amber.feature.voice.VoiceCallPresentationMode.INLINE_TALK_BAR
                        )
                    },
                    onInterrupt = voiceCallManager::interruptAndListen,
                    onToggleMute = voiceCallManager::toggleMute,
                    onToggleSpeaker = voiceCallManager::toggleSpeakerRoute,
                    onEndCall = voiceCallManager::endCall,
                    onCapturePhoto = voiceVisualLaunchers.capturePhoto,
                    onPickPhoto = voiceVisualLaunchers.pickPhoto,
                )
            }
        }
    }  // end CompositionLocalProvider(LocalTimelineHighlight)
}

@Composable
private fun PersonalAgentTopChromeOverlay(
    stage: PersonalAgentStage,
    conversationFlow: kotlinx.coroutines.flow.StateFlow<Conversation>,
    generativeUiSetting: app.amber.core.settings.GenerativeUiSetting,
    generating: Boolean,
    soulDisplayName: String,
    shelfOpen: Boolean,
    onOpenWorkspace: () -> Unit,
    onOpenAgentSoul: () -> Unit,
    onTopicClick: () -> Unit,
    onStop: () -> Unit,
    onToggleShelf: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val titleFlow = remember(conversationFlow) {
        conversationFlow.map { it.title }.distinctUntilChanged()
    }
    val title by titleFlow.collectAsStateWithLifecycle(initialValue = conversationFlow.value.title)
    val nodeCountFlow = remember(conversationFlow) {
        conversationFlow.map { it.id to it.messageNodes.size }.distinctUntilChanged()
    }
    val nodeCountKey by nodeCountFlow.collectAsStateWithLifecycle(
        initialValue = conversationFlow.value.let { it.id to it.messageNodes.size },
    )
    val captures = koinInject<app.amber.core.automation.ScreenProcessCaptures>()
    val revision by captures.savedRevision.collectAsStateWithLifecycle()
    val shelfItemCount by produceState(
        initialValue = 0,
        nodeCountKey,
        revision,
        generating,
        generativeUiSetting,
    ) {
        val snapshot = conversationFlow.value
        value = if (snapshot.messageNodes.isEmpty()) {
            0
        } else {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                snapshot.collectShelfItems(generativeUiSetting, captures.savedImages()).size
            }
        }
    }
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
            ),
        )
    }
}
