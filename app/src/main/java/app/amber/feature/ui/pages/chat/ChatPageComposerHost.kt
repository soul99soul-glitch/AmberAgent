package app.amber.feature.ui.pages.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.core.content.ContextCompat
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.vision.ImageAttachmentStrings
import app.amber.core.ai.vision.ImageAttachmentValidator
import app.amber.core.context.CompactLifecycleState
import app.amber.core.context.ConversationCompact
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.core.files.FilesManager
import app.amber.core.model.Conversation
import app.amber.core.repository.ConversationRepository
import app.amber.core.settings.Settings
import app.amber.feature.macgateway.CloudDialogueSubmission
import app.amber.feature.macgateway.CloudDialogueUiState
import app.amber.feature.macgateway.CloudSubmissionKind
import app.amber.feature.macgateway.CloudTaskSession
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.runtime.OutcomeUnknownPrompt
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.feature.ui.components.ai.ChatInput
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.components.ai.CloudDialogueStatusDock
import app.amber.feature.ui.components.ai.SubAgentDockState
import app.amber.feature.ui.components.ai.SubAgentStatusDock
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.feature.webmount.primitives.WebMountSessionOwner
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Immutable conversation-scoped projection of cloud/local async task state consumed by the
 * composer dock. Isolates the composer from `cursor` ticks, unrelated conversation updates,
 * and gateway reachability refreshes (R6-4).
 */
@Immutable
internal data class ChatComposerCloudStateSlice(
    val conversationId: String,
    val cloudActive: Boolean,
    val selectedFollowupWorkItemId: String?,
    val activeTasks: List<CloudTaskSession>,
    val outcomeUnknownTasks: List<CloudTaskSession>,
    val recentInputs: List<CloudDialogueSubmission>,
) {
    fun toDockUiState(): CloudDialogueUiState = CloudDialogueUiState(
        enabled = cloudActive,
        activeConversationId = conversationId,
        cursor = 0L,
        selectedFollowupWorkItemId = selectedFollowupWorkItemId,
        tasks = (activeTasks + outcomeUnknownTasks).distinctBy { it.workItemId },
        submissions = recentInputs,
        lastError = null,
    )
}

internal fun usesRemoteAttachmentValidation(activeDialogueRole: GatewayEndpointRole?, inputState: ChatInputState) =
    activeDialogueRole != null && !inputState.isEditing()

internal fun resolveComposerPlaceholder(
    dialogueRole: GatewayEndpointRole?,
    hasFollowupTarget: Boolean,
    localPlaceholder: String,
): String = when (dialogueRole) {
    GatewayEndpointRole.CLOUD -> if (hasFollowupTarget) "补充给 云端任务..." else "发消息给 云端..."
    GatewayEndpointRole.MAC -> if (hasFollowupTarget) "补充给 Mac任务..." else "发消息给 Mac..."
    null -> localPlaceholder
}

internal fun projectChatComposerCloudState(
    conversationId: String,
    cloudActive: Boolean,
    cloudDialogueState: CloudDialogueUiState,
    localAsyncState: CloudDialogueUiState,
): ChatComposerCloudStateSlice {
    val source = if (cloudActive) cloudDialogueState else localAsyncState
    val activeTasks = source.activeTasksForConversation(conversationId)
    val outcomeUnknownTasks = source.outcomeUnknownTasksForConversation(conversationId)
    val recentInputs = source.submissionsForConversation(conversationId)
        .filter {
            it.kind == CloudSubmissionKind.FOLLOWUP ||
                it.stopTooLate ||
                (cloudActive && it.kind == CloudSubmissionKind.MESSAGE)
        }
        .take(3)
    val resolvedFollowupWorkItemId = source.resolvedFollowupTarget(conversationId)?.workItemId
    return ChatComposerCloudStateSlice(
        conversationId = conversationId,
        cloudActive = cloudActive,
        selectedFollowupWorkItemId = resolvedFollowupWorkItemId,
        activeTasks = activeTasks,
        outcomeUnknownTasks = outcomeUnknownTasks,
        recentInputs = recentInputs,
    )
}

internal fun observeChatComposerCloudStateSlice(
    conversationId: String,
    cloudActiveFlow: Flow<Boolean>,
    cloudDialogueStateFlow: Flow<CloudDialogueUiState>,
    localAsyncStateFlow: Flow<CloudDialogueUiState>,
): Flow<ChatComposerCloudStateSlice> = combine(
    cloudActiveFlow.distinctUntilChanged(),
    cloudDialogueStateFlow,
    localAsyncStateFlow,
) { cloudActive, cloudDialogueState, localAsyncState ->
    projectChatComposerCloudState(
        conversationId = conversationId,
        cloudActive = cloudActive,
        cloudDialogueState = cloudDialogueState,
        localAsyncState = localAsyncState,
    )
}.distinctUntilChanged()

@Composable
internal fun ChatPageComposerHost(
    inputState: ChatInputState,
    inputSubmissionOwner: ChatInputSubmissionOwner,
    conversationFlow: Flow<Conversation>,
    suggestionsPaused: Boolean,
    inputActions: ChatPageInputActions,
    loading: Boolean,
    setting: Settings,
    conversation: Conversation,
    voiceVisualLaunchers: app.amber.feature.voice.VoiceCallVisualLaunchers,
    contextCompacts: List<ConversationCompact>,
    compactLifecycleState: CompactLifecycleState,
    enableWebSearch: Boolean,
    configurationIssue: ChatConfigurationIssue?,
    outcomeUnknown: List<OutcomeUnknownPrompt>,
    onReconcileOutcomeUnknown: (effectId: String, retry: Boolean) -> Unit,
    sandboxActivity: SandboxActivityUiState?,
    scopedLiveSandboxActivity: SandboxActivityUiState?,
    onOpenSandbox: () -> Unit,
    onOpenVirtualDisplayLive: ((runId: String) -> Unit)? = null,
    onPreviousSandbox: (() -> Unit)?,
    onNextSandbox: (() -> Unit)?,
    onCancelSandbox: (() -> Unit)?,
    suggestionFillPulseKey: Int,
    startSuggestions: List<String> = emptyList(),
    onFillSuggestion: (String) -> Unit = {},
    onSendSuggestion: (String) -> Boolean = { false },
    onConfigureModel: () -> Unit,
    onOpenWebMountSession: (sessionId: String, reopen: Boolean) -> Unit,
    onStop: () -> Unit,
    currentChatModel: Model?,
    onOpenModelPicker: (() -> Unit)?,
    modelLabelOverride: String? = null,
    showLocalFocusTools: Boolean = true,
    modelPickerOpen: Boolean,
    modelPickerTransitioning: Boolean = false,
    keyboardDismissRequested: Boolean = false,
    modeOverlayOpen: Boolean = false,
    inputFocused: Boolean = false,
    onInputFocusChanged: (Boolean) -> Unit = {},
    composerFocusRequester: androidx.compose.ui.focus.FocusRequester? = null,
    onSelectReasoningLevel: (Uuid, ReasoningLevel) -> Unit = { _, _ -> },
    onUpdateSettings: (Settings) -> Unit,
    onCompactContext: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val filesManager: FilesManager = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val localAsyncTaskCoordinator: app.amber.core.service.LocalAsyncTaskCoordinator = koinInject()
    val webMountSessionOwner: WebMountSessionOwner = koinInject()
    val voiceCallManager: app.amber.feature.voice.VoiceCallSessionManager = koinInject()
    val voiceComposerSliceFlow = remember(voiceCallManager, conversation.id) {
        voiceCallManager.uiState
            .map { state ->
                state.showsChatTalkBar(conversation.id) to state.phase.isActive
            }
            .distinctUntilChanged()
    }
    val initialVoiceState = voiceCallManager.uiState.value
    val voiceComposerSlice by voiceComposerSliceFlow.collectAsStateWithLifecycle(
        initialValue = initialVoiceState.showsChatTalkBar(conversation.id) to initialVoiceState.phase.isActive,
    )
    val showVoiceTalkBar = voiceComposerSlice.first
    val isVoiceCallActive = voiceComposerSlice.second
    val webMountSessions by webMountSessionOwner.sessions.collectAsStateWithLifecycle()
    val conversationIdString = conversation.id.toString()
    val conversationWebMountSessions = remember(webMountSessions, conversationIdString) {
        webMountSessions.filter {
            it.conversationId == conversationIdString
        }
    }
    var dismissedWebMountSessionIds by rememberSaveable(conversation.id) {
        mutableStateOf(emptyList<String>())
    }
    val visibleWebMountSessions = remember(conversationWebMountSessions, dismissedWebMountSessionIds) {
        conversationWebMountSessions.filterNot {
            it.sessionId in dismissedWebMountSessionIds
        }
    }

    val stage = checkNotNull(LocalPersonalAgentStage.current)
    val localComposerPlaceholder = stringResource(R.string.personal_agent_composer_placeholder)
    val activeDialogueRole = stage.dialogueRole
    val isCloudOrMacTarget = usesRemoteAttachmentValidation(activeDialogueRole, inputState)
    val providerCatalog = koinInject<ProviderCatalog>()
    val attachmentStrings = remember(context) { ImageAttachmentStrings.from(context) }
    val toaster = LocalToaster.current
    suspend fun validateAttachments(parts: List<UIMessagePart>): Boolean {
        val issue = withContext(Dispatchers.IO) {
            ImageAttachmentValidator.firstBlockingIssueForSend(
                parts, setting, providerCatalog, attachmentStrings, isCloudOrMacTarget = isCloudOrMacTarget,
            )
        }
        if (issue != null) toaster.show(issue.message, type = ToastType.Error)
        return issue == null
    }
    fun confirmEdit(regenerate: Boolean) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            inputActions.confirmEdit(regenerate, ::validateAttachments)
        }
    }
    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            voiceCallManager.startCall(
                conversationId = conversation.id,
                dialogueRole = activeDialogueRole,
                dialogueGeneration = stage.dialogueGeneration,
            )
        } else {
            voiceCallManager.failWithPermissionError(
                message = "需要麦克风权限才能给 Agent 打电话，请在系统设置中开启麦克风。",
                requiresSettings = true,
            )
        }
    }
    val startVoiceCall: () -> Unit = {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            voiceCallManager.startCall(
                conversationId = conversation.id,
                dialogueRole = activeDialogueRole,
                dialogueGeneration = stage.dialogueGeneration,
            )
        } else {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val remoteFollowupTargetFlow = remember(macGatewayRepository, activeDialogueRole, conversation.id) {
        val convId = conversation.id.toString()
        if (activeDialogueRole != null) {
            macGatewayRepository.slot(activeDialogueRole).cloudDialogueState
                .map { it.resolvedFollowupTarget(convId) != null }
                .distinctUntilChanged()
        } else {
            kotlinx.coroutines.flow.flowOf(false)
        }
    }
    val hasRemoteFollowupTarget by remoteFollowupTargetFlow.collectAsStateWithLifecycle(initialValue = false)
    val remoteSupportsReplyRefFlow = remember(macGatewayRepository, activeDialogueRole) {
        if (activeDialogueRole != null) {
            macGatewayRepository.slot(activeDialogueRole).cloudDialogueState
                .map { it.supportsReplyRef }
                .distinctUntilChanged()
        } else {
            kotlinx.coroutines.flow.flowOf(false)
        }
    }
    val remoteSupportsReplyRef by remoteSupportsReplyRefFlow.collectAsStateWithLifecycle(
        initialValue = activeDialogueRole?.let { macGatewayRepository.slot(it).cloudDialogueState.value.supportsReplyRef } == true,
    )
    val composerPlaceholderOverride = remember(activeDialogueRole, hasRemoteFollowupTarget, localComposerPlaceholder) {
        resolveComposerPlaceholder(
            dialogueRole = activeDialogueRole,
            hasFollowupTarget = hasRemoteFollowupTarget,
            localPlaceholder = localComposerPlaceholder,
        )
    }
    val inputHasContent = inputState.hasContent
    val defaultReplySuggestion = stringResource(R.string.amber_redesign_suggestion_reply)
    val defaultConceptSuggestion = stringResource(R.string.amber_redesign_suggestion_concept)
    val visibleConfigurationIssue = configurationIssue?.takeIf {
        !loading && (inputState.isEditing() || !inputActions.canSendWithoutChatModel())
    }
    val visibleSandboxActivity = sandboxActivity?.takeUnless {
        isVoiceCallActive ||
        (it.toolName == "agent_idle") ||
            (it.runtime == "WebMount" && conversationWebMountSessions.isNotEmpty())
    }
    val suggestionsEligible = visibleConfigurationIssue == null &&
        visibleSandboxActivity == null &&
        !loading && !suggestionsPaused && !modelPickerOpen &&
        !inputHasContent && !inputState.isEditing()

    Column(
        Modifier
            .fillMaxWidth()
            .wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = app.amber.feature.ui.adaptive.ChatReadingWidth),
    ) {
        outcomeUnknown.forEach { prompt ->
            OutcomeUnknownCard(
                prompt = prompt,
                onRetry = { onReconcileOutcomeUnknown(prompt.effectId, true) },
                onAbandon = { onReconcileOutcomeUnknown(prompt.effectId, false) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        // P8-01: 编辑确认栏 ——「仅保存」与「保存并重新生成」（默认主按钮）。
        // 生成中两个动作禁用并提示，保存不打断当前生成。
        if (inputState.isEditing()) {
            UserMessageEditConfirmBar(
                generating = loading,
                cancelEnabled = !inputSubmissionOwner.isSubmittingEdit,
                onSaveOnly = { confirmEdit(regenerate = false) },
                onSaveAndRegenerate = { confirmEdit(regenerate = true) },
                onCancelEdit = {
                    if (inputSubmissionOwner.isSubmittingEdit) return@UserMessageEditConfirmBar
                    val discardedFiles = inputState.drainAttachmentFilesForDiscard()
                    inputState.clearInput()
                    if (discardedFiles.isNotEmpty()) {
                        scope.launch { filesManager.deleteChatFiles(discardedFiles) }
                    }
                },
            )
        }
        ChatComposerSuggestionSlot(
            conversationId = conversation.id,
            hasMessages = conversation.messageNodes.isNotEmpty(),
            conversationFlow = conversationFlow,
            suggestionsEligible = suggestionsEligible,
            inputFocused = inputFocused,
            keyboardDismissRequested = keyboardDismissRequested,
            startSuggestions = startSuggestions,
            defaultReplySuggestion = defaultReplySuggestion,
            defaultConceptSuggestion = defaultConceptSuggestion,
            onFillSuggestion = onFillSuggestion,
            onSendSuggestion = onSendSuggestion,
        )
        if (visibleConfigurationIssue != null &&
            (visibleConfigurationIssue != ChatConfigurationIssue.MissingModel || onOpenModelPicker == null)
        ) {
            ChatConfigurationHint(
                issue = visibleConfigurationIssue,
                onConfigure = onConfigureModel,
            )
        }
        inputState.replyDraft?.let { replyDraft ->
            val guard = evaluateReplySendGuard(
                draft = replyDraft,
                conversationId = conversation.id.toString(),
                isCloudHost = activeDialogueRole != null,
                cloudSupportsReplyRef = remoteSupportsReplyRef,
                gatewayId = activeDialogueRole?.let { macGatewayRepository.slot(it).state.value.connection?.gatewayId },
            )
            val warningText = when (guard) {
                ReplySendGuardResult.BLOCKED_LOCAL_QUOTE_ON_CLOUD ->
                    stringResource(R.string.chat_reply_cloud_local_blocked)
                ReplySendGuardResult.BLOCKED_CLOUD_SERVER_UNSUPPORTED ->
                    stringResource(R.string.chat_reply_cloud_unsupported)
                else -> null
            }
            app.amber.feature.ui.components.message.ChatReplyDraftBar(
                draft = replyDraft,
                warningText = warningText,
                onCancel = { inputState.replyDraft = null },
            )
        }
        if (showVoiceTalkBar) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (visibleSandboxActivity != null && !isVoiceCallActive) {
                    app.amber.feature.ui.components.ai.SandboxPeekBar(
                        activity = visibleSandboxActivity,
                        onOpen = onOpenSandbox,
                        onCancel = onCancelSandbox,
                        onPrevious = onPreviousSandbox,
                        onNext = onNextSandbox,
                        virtualDisplayWindowMode = setting.agentRuntime.virtualDisplayWindowMode,
                        onOpenVirtualDisplayLive = onOpenVirtualDisplayLive,
                    )
                }
                ChatComposerVoiceTalkBarHost(
                    voiceCallManager = voiceCallManager,
                    voiceVisualLaunchers = voiceVisualLaunchers,
                )
                stage.bottomChrome()
            }
        } else {
            ChatInput(
                submissionOwner = inputSubmissionOwner,
                validateAttachments = ::validateAttachments,
                belowComposerContent = stage.bottomChrome,
                aboveComposerContent = {
                    ChatComposerCloudStatusDockHost(
                        conversationId = conversation.id,
                        macGatewayRepository = macGatewayRepository,
                        localAsyncTaskCoordinator = localAsyncTaskCoordinator,
                    )
                },
                state = inputState,
                loading = loading,
                settings = setting,
                conversation = conversation,
                contextCompacts = contextCompacts,
                compactLifecycleState = compactLifecycleState,
                onCancelClick = onStop,
                enableSearch = enableWebSearch,
                onToggleSearch = {
                    onUpdateSettings(setting.copy(enableWebSearch = !enableWebSearch))
                },
                sandboxActivity = visibleSandboxActivity,
                onOpenSandbox = onOpenSandbox,
                onOpenVirtualDisplayLive = onOpenVirtualDisplayLive,
                onPreviousSandbox = onPreviousSandbox,
                onNextSandbox = onNextSandbox,
                onCancelSandbox = onCancelSandbox,
                webMountSessions = visibleWebMountSessions,
                webMountActivity = scopedLiveSandboxActivity
                    ?.takeIf { it.runtime == "WebMount" && it.isActiveOperation() }
                    ?.title,
                onDismissWebMount = {
                    dismissedWebMountSessionIds = conversationWebMountSessions.map { it.sessionId }
                },
                onOpenWebMountSession = onOpenWebMountSession,
                suggestionFillPulseKey = suggestionFillPulseKey,
                onSendClick = inputActions::send,
                onLongSendClick = inputActions::longSend,
                onCompactContext = onCompactContext,
                onStartVoiceCall = startVoiceCall,
                isCloudOrMacTarget = isCloudOrMacTarget,
                currentChatModel = currentChatModel,
                onOpenModelPicker = onOpenModelPicker,
                modelLabelOverride = modelLabelOverride,
                showLocalFocusTools = showLocalFocusTools,
                placeholderOverride = composerPlaceholderOverride,
                modelPickerOpen = modelPickerOpen,
                modelPickerTransitioning = modelPickerTransitioning,
                keyboardDismissRequested = keyboardDismissRequested,
                modeOverlayOpen = modeOverlayOpen,
                inputFocused = inputFocused,
                onInputFocusChanged = onInputFocusChanged,
                focusRequester = composerFocusRequester,
                onSelectReasoningLevel = onSelectReasoningLevel,
                onUpdateSettings = onUpdateSettings,
                onUpdateSearchService = { index ->
                    onUpdateSettings(
                        setting.copy(
                            searchServiceSelected = index
                        )
                    )
                },
                applyBottomNavigationInsets = false,
            )
        }
    }
}

internal fun app.amber.feature.voice.VoiceCallUiState.showsChatTalkBar(conversationId: Uuid): Boolean =
    phase.keepsCallSurfaceVisible && (this.conversationId == null || this.conversationId == conversationId)

@Composable
internal fun ChatSubAgentDockOverlay(conversationId: Uuid, onOpenConversation: (Uuid) -> Unit) {
    val dockState: SubAgentDockState = koinInject()
    val dockUi by dockState.uiState.collectAsStateWithLifecycle()
    val hasTasks = dockUi.enabled && dockUi.tasks.isNotEmpty()
    var hasShown by remember(conversationId) { mutableStateOf(false) }
    LaunchedEffect(hasTasks) {
        if (hasTasks) hasShown = true
    }
    // Keep the dock composed after its first appearance so it can animate out.
    if (!hasTasks && !hasShown) return

    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val conversationRepository: ConversationRepository = koinInject()
    SubAgentStatusDock(currentConversationId = conversationId, onOpenConversation = { sourceId ->
        if (sourceId != conversationId) {
            scope.launch {
                if (conversationRepository.existsConversationById(sourceId)) {
                    onOpenConversation(sourceId)
                } else {
                    toaster.show(context.getString(R.string.workspace_source_unavailable), type = ToastType.Error)
                }
            }
        }
    })
}

/**
 * Isolated suggestion strip so IME visibility updates only recompose this strip (never
 * [ChatPageComposerHost] or [ChatInput]), and suggestions expand during keyboard dismissal
 * rather than bouncing the timeline back up after the keyboard has already landed.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatComposerSuggestionSlot(
    conversationId: Uuid,
    hasMessages: Boolean,
    conversationFlow: Flow<Conversation>,
    suggestionsEligible: Boolean,
    inputFocused: Boolean,
    keyboardDismissRequested: Boolean,
    startSuggestions: List<String>,
    defaultReplySuggestion: String,
    defaultConceptSuggestion: String,
    onFillSuggestion: (String) -> Unit,
    onSendSuggestion: (String) -> Boolean,
) {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.isImeVisible
    val imeTargetVisible = WindowInsets.imeAnimationTarget.getBottom(density) > 0
    var sawImeTargetPositive by remember(conversationId) { mutableStateOf(false) }
    LaunchedEffect(imeTargetVisible) {
        if (imeTargetVisible) sawImeTargetPositive = true
    }
    val imeClosing = keyboardDismissRequested ||
        (sawImeTargetPositive && imeVisible && !imeTargetVisible)
    val hideForKeyboard = (inputFocused && !imeClosing) || (imeVisible && !imeClosing)
    val duetSuggestions = if (suggestionsEligible && !hideForKeyboard) {
        if (!hasMessages) {
            startSuggestions.ifEmpty {
                listOf(defaultReplySuggestion, defaultConceptSuggestion)
            }
        } else {
            val suggestionsFlow = remember(conversationFlow) {
                conversationFlow.map(Conversation::actionSuggestionTexts).distinctUntilChanged()
            }
            suggestionsFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        }
    } else {
        emptyList()
    }
    var lastNonEmptyDuetSuggestions by remember(conversationId) {
        mutableStateOf(duetSuggestions)
    }
    if (duetSuggestions.isNotEmpty()) {
        lastNonEmptyDuetSuggestions = duetSuggestions
    }
    val renderedDuetSuggestions = if (duetSuggestions.isNotEmpty()) {
        duetSuggestions
    } else {
        lastNonEmptyDuetSuggestions
    }
    AnimatedVisibility(
        visible = duetSuggestions.isNotEmpty(),
        enter = fadeIn(tween(durationMillis = 180, easing = FastOutSlowInEasing)) +
            expandVertically(
                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Bottom,
            ),
        exit = fadeOut(tween(durationMillis = 100, easing = FastOutSlowInEasing)) +
            shrinkVertically(
                animationSpec = tween(durationMillis = 115, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Bottom,
            ),
        label = "personal_agent_suggestion_strip",
    ) {
        if (renderedDuetSuggestions.isNotEmpty()) {
            PersonalAgentSuggestionStrip(
                suggestions = renderedDuetSuggestions,
                onClickSuggestion = onFillSuggestion,
                onLongClickSuggestion = { onSendSuggestion(it) },
            )
        }
    }
}

@Composable
private fun ChatComposerCloudStatusDockHost(
    conversationId: Uuid,
    macGatewayRepository: MacGatewayRepository,
    localAsyncTaskCoordinator: app.amber.core.service.LocalAsyncTaskCoordinator,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val conversationIdString = conversationId.toString()
    val stage = checkNotNull(LocalPersonalAgentStage.current)
    val dialogueRole = stage.dialogueRole
    val remoteGateway = dialogueRole?.let(macGatewayRepository::slot)
    val gateway = remoteGateway ?: macGatewayRepository
    val generation = stage.dialogueGeneration
    val cloudStateSliceFlow = remember(conversationIdString, gateway, dialogueRole, localAsyncTaskCoordinator) {
        observeChatComposerCloudStateSlice(
            conversationId = conversationIdString,
            cloudActiveFlow = flowOf(remoteGateway != null),
            cloudDialogueStateFlow = gateway.cloudDialogueState,
            localAsyncStateFlow = localAsyncTaskCoordinator.uiState,
        )
    }
    val initialCloudStateSlice = remember(conversationIdString, gateway, dialogueRole, generation, localAsyncTaskCoordinator) {
        projectChatComposerCloudState(
            conversationId = conversationIdString,
            cloudActive = remoteGateway != null,
            cloudDialogueState = gateway.cloudDialogueState.value,
            localAsyncState = localAsyncTaskCoordinator.uiState.value,
        )
    }
    key(dialogueRole, generation) {
        val cloudStateSlice by cloudStateSliceFlow.collectAsStateWithLifecycle(
            initialValue = initialCloudStateSlice,
        )
        val isCloudActive = cloudStateSlice.cloudActive
        // Personal Agent aligns with iOS & HarmonyOS: live task progress renders as a quiet
        // single-line inline status inside the timeline rather than a bulky card above the
        // composer. Only surface the dock here if an unverified cloud side-effect requires
        // explicit user recovery (outcomeUnknown).
        if (cloudStateSlice.outcomeUnknownTasks.isNotEmpty()) {
            val dockUiState = remember(cloudStateSlice) {
                cloudStateSlice.copy(
                    activeTasks = emptyList(),
                    recentInputs = emptyList(),
                    selectedFollowupWorkItemId = null,
                ).toDockUiState()
            }

            CloudDialogueStatusDock(
                conversationId = conversationIdString,
                cloudActive = isCloudActive,
                endpointRole = dialogueRole,
                uiState = dockUiState,
                onSelectFollowupTarget = { workItemId ->
                    if (isCloudActive) {
                        gateway.selectFollowupTarget(workItemId, generation)
                    } else {
                        localAsyncTaskCoordinator.selectFollowupTarget(conversationId, workItemId)
                    }
                },
                onStopTask = { workItemId ->
                    scope.launch {
                        runCatching {
                            if (isCloudActive) {
                                gateway.stopCloudWorkItem(workItemId, expectedConnectionGeneration = generation)
                            } else {
                                localAsyncTaskCoordinator.stopTask(conversationId, workItemId)
                            }
                        }.onFailure { error ->
                            toaster.show(error.message ?: "Stop failed", type = ToastType.Error)
                        }
                    }
                },
                onRecheckOutcomeUnknown = { workItemId ->
                    if (isCloudActive) {
                        scope.launch {
                            runCatching { gateway.recheckCloudOutcomeUnknown(workItemId, generation) }
                                .onSuccess { settled ->
                                    if (!settled) {
                                        toaster.show(
                                            context.getString(R.string.mac_gateway_cloud_outcome_unknown_hint),
                                        )
                                    }
                                }
                                .onFailure { error ->
                                    toaster.show(error.message ?: "Recheck failed", type = ToastType.Error)
                                }
                        }
                    }
                },
                onRetryOutcomeUnknown = { workItemId ->
                    if (isCloudActive) {
                        scope.launch {
                            runCatching {
                                gateway.retryCloudOutcomeUnknown(
                                    conversationId = conversationIdString,
                                    workItemId = workItemId,
                                    expectedConnectionGeneration = generation,
                                )
                            }.onFailure { error ->
                                toaster.show(error.message ?: "Retry failed", type = ToastType.Error)
                            }
                        }
                    }
                },
                onAbandonOutcomeUnknown = { workItemId ->
                    if (isCloudActive) {
                        scope.launch {
                            gateway.abandonCloudOutcomeUnknown(workItemId, generation)
                        }
                    }
                },
            )
        }
    }
}

internal val PersonalAgentSuggestionChipMinHeight = 28.dp
internal val PersonalAgentSuggestionChipHorizontalPadding = 12.dp
internal val PersonalAgentSuggestionChipVerticalPadding = 5.dp
internal val PersonalAgentSuggestionChipFontSize = 12.5.sp
internal val PersonalAgentSuggestionChipLineHeight = 16.sp

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PersonalAgentSuggestionStrip(
    suggestions: List<String>,
    onClickSuggestion: (String) -> Unit,
    onLongClickSuggestion: (String) -> Unit,
) {
    val tokens = app.amber.feature.ui.theme.LocalAmberTokens.current
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp, bottom = 5.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(
            items = suggestions,
            key = { it },
        ) { suggestion ->
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .combinedClickable(
                        onClick = { onClickSuggestion(suggestion) },
                        onLongClick = { onLongClickSuggestion(suggestion) },
                    ),
                shape = CircleShape,
                color = if (tokens.isDark) tokens.surface else tokens.raised,
                contentColor = tokens.ink2,
                border = BorderStroke(0.5.dp, tokens.floatingOutline),
                tonalElevation = 0.dp,
            ) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = PersonalAgentSuggestionChipMinHeight)
                        .padding(
                            horizontal = PersonalAgentSuggestionChipHorizontalPadding,
                            vertical = PersonalAgentSuggestionChipVerticalPadding,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = suggestion,
                        style = TextStyle(
                            color = tokens.ink2,
                            fontSize = PersonalAgentSuggestionChipFontSize,
                            lineHeight = PersonalAgentSuggestionChipLineHeight,
                            fontWeight = FontWeight.Normal,
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatComposerVoiceTalkBarHost(
    voiceCallManager: app.amber.feature.voice.VoiceCallSessionManager,
    voiceVisualLaunchers: app.amber.feature.voice.VoiceCallVisualLaunchers,
) {
    val context = LocalContext.current
    val voiceCallState by voiceCallManager.uiState.collectAsStateWithLifecycle()
    app.amber.feature.voice.VoiceCallTalkBar(
        uiState = voiceCallState,
        onExpandOrb = {
            voiceCallManager.setPresentationMode(
                app.amber.feature.voice.VoiceCallPresentationMode.IMMERSIVE_ORB,
            )
        },
        onInterrupt = voiceCallManager::interruptAndListen,
        onToggleMute = voiceCallManager::toggleMute,
        onToggleSpeaker = voiceCallManager::toggleSpeakerRoute,
        onTogglePushToTalk = voiceCallManager::togglePushToTalk,
        onEndCall = voiceCallManager::endCall,
        onRetry = voiceCallManager::retryLastCall,
        onOpenSettings = {
            val intent = Intent(
                AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        },
        onDismissFailed = voiceCallManager::dismissFailedState,
        onCapturePhoto = voiceVisualLaunchers.capturePhoto,
        onPickPhoto = voiceVisualLaunchers.pickPhoto,
        audioLevelsFlow = voiceCallManager.audioLevels,
    )
}
