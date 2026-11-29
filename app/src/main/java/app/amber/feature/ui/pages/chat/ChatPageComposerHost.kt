package app.amber.feature.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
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
import app.amber.core.context.CompactLifecycleState
import app.amber.core.context.ConversationCompact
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
    contextCompacts: List<ConversationCompact>,
    compactLifecycleState: CompactLifecycleState,
    timelineScrolling: Boolean,
    enableWebSearch: Boolean,
    configurationIssue: ChatConfigurationIssue?,
    outcomeUnknown: List<OutcomeUnknownPrompt>,
    onReconcileOutcomeUnknown: (effectId: String, retry: Boolean) -> Unit,
    sandboxActivity: SandboxActivityUiState?,
    scopedLiveSandboxActivity: SandboxActivityUiState?,
    onOpenSandbox: () -> Unit,
    onPreviousSandbox: (() -> Unit)?,
    onNextSandbox: (() -> Unit)?,
    onCancelSandbox: (() -> Unit)?,
    suggestionFillPulseKey: Int,
    startSuggestions: List<String> = emptyList(),
    onFillSuggestion: (String) -> Unit = {},
    onSendSuggestion: (String) -> Boolean = { false },
    onConfigureModel: () -> Unit,
    onOpenConversation: (Uuid) -> Unit,
    onOpenWebMountSession: (sessionId: String, reopen: Boolean) -> Unit,
    onStop: () -> Unit,
    currentChatModel: Model?,
    onOpenModelPicker: (() -> Unit)?,
    modelPickerOpen: Boolean,
    modelPickerTransitioning: Boolean = false,
    keyboardDismissRequested: Boolean = false,
    onRequestDismissKeyboard: () -> Unit = {},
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
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    val conversationRepository: ConversationRepository = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val localAsyncTaskCoordinator: app.amber.core.service.LocalAsyncTaskCoordinator = koinInject()
    val webMountSessionOwner: WebMountSessionOwner = koinInject()
    val webMountSessions by webMountSessionOwner.sessions.collectAsStateWithLifecycle()
    val conversationWebMountSessions = webMountSessions.filter {
        it.conversationId == conversation.id.toString()
    }
    var dismissedWebMountSessionIds by rememberSaveable(conversation.id) {
        mutableStateOf(emptyList<String>())
    }
    val visibleWebMountSessions = conversationWebMountSessions.filterNot {
        it.sessionId in dismissedWebMountSessionIds
    }

    // Most history entries have no subagent dock. Keep the (class-heavy) dock
    // out of the first composition until it has ever had a task; once shown it
    // stays composed so its own exit animation is unchanged.
    val subAgentDockState: SubAgentDockState = koinInject()
    val subAgentDockUi by subAgentDockState.uiState.collectAsStateWithLifecycle()
    val subAgentDockHasTasks = subAgentDockUi.enabled && subAgentDockUi.tasks.isNotEmpty()
    var subAgentDockEverShown by remember(conversation.id) { mutableStateOf(false) }
    LaunchedEffect(subAgentDockHasTasks) {
        if (subAgentDockHasTasks) subAgentDockEverShown = true
    }

    val stage = LocalChatStageMode.current
    val isPersonalAgentStage = stage is ChatStageMode.PersonalAgent
    val imeVisible = WindowInsets.isImeVisible
    val inputHasContent = inputState.textContent.text.isNotEmpty() ||
        inputState.messageContent.isNotEmpty() || inputState.attachmentImports.isNotEmpty()
    val defaultReplySuggestion = stringResource(R.string.amber_redesign_suggestion_reply)
    val defaultConceptSuggestion = stringResource(R.string.amber_redesign_suggestion_concept)
    val visibleConfigurationIssue = configurationIssue?.takeIf {
        !loading && (inputState.isEditing() || !inputActions.canSendWithoutChatModel())
    }
    val duetSuggestions = if (isPersonalAgentStage && visibleConfigurationIssue == null &&
        !loading && !suggestionsPaused && !inputFocused && !imeVisible && !modelPickerOpen &&
        !inputHasContent && !inputState.isEditing()
    ) {
        if (conversation.messageNodes.isEmpty()) {
            startSuggestions.ifEmpty {
                listOf(defaultReplySuggestion, defaultConceptSuggestion)
            }
        } else {
            // The input snapshot omits chatSuggestions and same-ID streaming edits.
            val suggestionsFlow = remember(conversationFlow) {
                conversationFlow.map(Conversation::actionSuggestionTexts).distinctUntilChanged()
            }
            suggestionsFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        }
    } else {
        emptyList()
    }

    val imeInsets = WindowInsets.ime
    val navInsets = WindowInsets.navigationBars
    // Same reading column as the timeline on tablets; phones are narrower than it.
    // Translate the composer stack on the GPU layer so 120Hz IME show/hide frames stay locked
    // 1:1 to Android/HyperOS's native spring without triggering Scaffold SubcomposeLayout re-measures.
    Column(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val imeBottom = imeInsets.getBottom(this)
                val navBottom = navInsets.getBottom(this)
                translationY = -(imeBottom - navBottom).coerceAtLeast(0).toFloat()
            }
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
                onSaveOnly = { inputActions.confirmEdit(regenerate = false) },
                onSaveAndRegenerate = { inputActions.confirmEdit(regenerate = true) },
                onCancelEdit = {
                    val discardedFiles = inputState.drainAttachmentFilesForDiscard()
                    inputState.clearInput()
                    if (discardedFiles.isNotEmpty()) {
                        scope.launch { filesManager.deleteChatFiles(discardedFiles) }
                    }
                },
            )
        }
        var lastNonEmptyDuetSuggestions by remember(conversation.id) {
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
            visible = isPersonalAgentStage && duetSuggestions.isNotEmpty(),
            enter = fadeIn(tween(durationMillis = 240, easing = FastOutSlowInEasing)) +
                expandVertically(
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    expandFrom = Alignment.Bottom,
                ),
            exit = fadeOut(tween(durationMillis = 140, easing = FastOutSlowInEasing)) +
                shrinkVertically(
                    animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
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
        if (visibleConfigurationIssue != null &&
            (visibleConfigurationIssue != ChatConfigurationIssue.MissingModel || onOpenModelPicker == null)
        ) {
            ChatConfigurationHint(
                issue = visibleConfigurationIssue,
                compactPill = isPersonalAgentStage,
                onConfigure = onConfigureModel,
            )
        }
        ChatInput(
            submissionOwner = inputSubmissionOwner,
            duetStyle = isPersonalAgentStage,
            belowComposerContent = {
                if (stage is ChatStageMode.PersonalAgent) {
                    stage.bottomChrome()
                }
            },
            aboveComposerContent = {
                ChatComposerCloudStatusDockHost(
                    conversationId = conversation.id,
                    macGatewayRepository = macGatewayRepository,
                    localAsyncTaskCoordinator = localAsyncTaskCoordinator,
                )
                if (subAgentDockEverShown || subAgentDockHasTasks) {
                    SubAgentStatusDock(
                        currentConversationId = conversation.id,
                        onOpenConversation = { sourceId ->
                            if (sourceId != conversation.id) {
                                scope.launch {
                                    if (conversationRepository.existsConversationById(sourceId)) {
                                        onOpenConversation(sourceId)
                                    } else {
                                        toaster.show(context.getString(R.string.workspace_source_unavailable), type = ToastType.Error)
                                    }
                                }
                            }
                        },
                    )
                }
            },
            state = inputState,
            loading = loading,
            settings = setting,
            conversation = conversation,
            contextCompacts = contextCompacts,
            compactLifecycleState = compactLifecycleState,
            timelineScrolling = timelineScrolling,
            onCancelClick = onStop,
            enableSearch = enableWebSearch,
            onToggleSearch = {
                onUpdateSettings(setting.copy(enableWebSearch = !enableWebSearch))
            },
            sandboxActivity = sandboxActivity?.takeUnless {
                (isPersonalAgentStage && it.toolName == "agent_idle") ||
                    (it.runtime == "WebMount" && conversationWebMountSessions.isNotEmpty())
            },
            onOpenSandbox = onOpenSandbox,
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
            currentChatModel = currentChatModel,
            onOpenModelPicker = onOpenModelPicker,
            modelPickerOpen = modelPickerOpen,
            modelPickerTransitioning = modelPickerTransitioning,
            keyboardDismissRequested = keyboardDismissRequested,
            onRequestDismissKeyboard = onRequestDismissKeyboard,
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
        )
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
    val selectedRole by macGatewayRepository.selectedDialogueRole.collectAsStateWithLifecycle()
    val personalAgentStage = LocalChatStageMode.current as? ChatStageMode.PersonalAgent
    val dialogueRole = if (personalAgentStage != null) personalAgentStage.dialogueRole else selectedRole
    val remoteGateway = dialogueRole?.let(macGatewayRepository::slot)
    val gateway = remoteGateway ?: macGatewayRepository
    val currentGeneration by gateway.connectionGeneration.collectAsStateWithLifecycle()
    val generation = personalAgentStage?.dialogueGeneration ?: currentGeneration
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
        if (personalAgentStage == null || cloudStateSlice.outcomeUnknownTasks.isNotEmpty()) {
            val dockUiState = remember(cloudStateSlice, personalAgentStage != null) {
                if (personalAgentStage != null) {
                    cloudStateSlice.copy(
                        activeTasks = emptyList(),
                        recentInputs = emptyList(),
                        selectedFollowupWorkItemId = null,
                    ).toDockUiState()
                } else {
                    cloudStateSlice.toDockUiState()
                }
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
