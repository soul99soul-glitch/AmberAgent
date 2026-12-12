package app.amber.feature.ui.components.ai

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Color
import app.amber.feature.ui.components.ds.AmberGlassRole
import app.amber.feature.ui.components.ds.amberGlass
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import app.amber.feature.ui.pages.chat.ChatReplyDraft
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.defaultReasoningLevelForModel
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.X
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.Files
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Music
import app.amber.agent.R
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.core.ai.vision.ImageAttachmentStrings
import app.amber.core.ai.vision.ImageAttachmentValidator
import app.amber.core.context.CompactLifecycleState
import app.amber.core.settings.Settings
import app.amber.core.settings.findProvider
import app.amber.core.settings.findModelById
import app.amber.core.files.FilesManager
import app.amber.core.model.Conversation
import app.amber.core.service.PendingUserMessageMode
import app.amber.feature.ui.components.ui.KeepScreenOn
import app.amber.feature.ui.components.ui.permission.PermissionCamera
import app.amber.feature.ui.components.ui.permission.PermissionManager
import app.amber.feature.ui.components.ui.permission.rememberPermissionState
import app.amber.feature.ui.components.webmount.WebMountTaskCard
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.hooks.ChatInputAttachmentImportStatus
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.feature.webmount.primitives.WebMountSessionMetadata
import app.amber.core.utils.ChatSendTransitionTracker
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

enum class ExpandState {
    Collapsed, Files,
}

/**
 * Pure toggle logic for the composer attach control (`+`→`×`/capsule): tapping a target toggles
 * it open, tapping the open one collapses it. Extracted for JVM testing (see ComposerLogicTest).
 */
fun nextExpandState(current: ExpandState, target: ExpandState): ExpandState =
    if (current == target) ExpandState.Collapsed else target

/**
 * The send button is active (fills accent / enabled) when there is draft text, and stays enabled
 * while streaming so it can show "stop". Pure + testable (see ComposerLogicTest) — the "draft 亮起".
 */
fun composerSendEnabled(isEmpty: Boolean, loading: Boolean): Boolean = loading || !isEmpty

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatInput(
    state: ChatInputState,
    submissionOwner: ChatInputSubmissionOwner,
    loading: Boolean,
    conversation: Conversation,
    contextCompacts: List<app.amber.core.context.ConversationCompact> = emptyList(),
    compactLifecycleState: CompactLifecycleState = CompactLifecycleState.idle(),
    settings: Settings,
    enableSearch: Boolean,
    onToggleSearch: (Boolean) -> Unit,
    sandboxActivity: SandboxActivityUiState? = null,
    suggestionFillPulseKey: Int = 0,
    onOpenSandbox: () -> Unit = {},
    onOpenVirtualDisplayLive: ((runId: String) -> Unit)? = null,
    onCancelSandbox: (() -> Unit)? = null,
    onPreviousSandbox: (() -> Unit)? = null,
    onNextSandbox: (() -> Unit)? = null,
    webMountSessions: List<WebMountSessionMetadata> = emptyList(),
    webMountActivity: String? = null,
    onDismissWebMount: () -> Unit = {},
    onOpenWebMountSession: (sessionId: String, reopen: Boolean) -> Unit = { _, _ -> },
    aboveComposerContent: @Composable () -> Unit = {},
    belowComposerContent: @Composable () -> Unit = {},
    modifier: Modifier = Modifier,
    currentChatModel: Model?,
    onOpenModelPicker: (() -> Unit)?,
    modelLabelOverride: String? = null,
    showLocalFocusTools: Boolean = true,
    placeholderOverride: String? = null,
    modelPickerOpen: Boolean,
    modelPickerTransitioning: Boolean = false,
    keyboardDismissRequested: Boolean = false,
    modeOverlayOpen: Boolean = false,
    inputFocused: Boolean,
    onInputFocusChanged: (Boolean) -> Unit,
    focusRequester: FocusRequester? = null,
    onSelectReasoningLevel: (Uuid, ReasoningLevel) -> Unit = { _, _ -> },
    onUpdateSettings: (Settings) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    onCancelClick: () -> Unit,
    onSendClick: suspend (PendingUserMessageMode, List<UIMessagePart>, Uuid?, ChatReplyDraft?) -> Boolean,
    onLongSendClick: suspend (PendingUserMessageMode, List<UIMessagePart>, Uuid?, ChatReplyDraft?) -> Boolean,
    onCompactContext: () -> Unit = {},
    onStartVoiceCall: (() -> Unit)? = null,
    isCloudOrMacTarget: Boolean = false,
    applyBottomNavigationInsets: Boolean = true,
) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val attachmentReadFailureMessage =
        stringResource(R.string.parity_attachment_read_failed_detail)
    val providerCatalog = koinInject<ProviderCatalog>()
    val coroutineScope = rememberCoroutineScope()
    val workspace = workspaceColors()
    val attachmentStrings = remember(context) { ImageAttachmentStrings.from(context) }
    val suggestionFillPulse = remember(conversation.id) { Animatable(0f) }

    LaunchedEffect(conversation.id, suggestionFillPulseKey) {
        if (suggestionFillPulseKey > 0) {
            suggestionFillPulse.snapTo(1f)
            suggestionFillPulse.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 220),
            )
        } else {
            suggestionFillPulse.snapTo(0f)
        }
    }

    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    var activeFocusPopover by remember(conversation.id) { mutableStateOf<ComposerFocusPopover?>(null) }
    var expand by remember { mutableStateOf(ExpandState.Collapsed) }
    var keepPlaceholderHiddenDuringAttachmentExit by remember { mutableStateOf(false) }
    var showUsageSheet by remember { mutableStateOf(false) }
    val contextTokenCache = remember(conversation.id) {
        app.amber.core.context.ContextFootprintEstimator.ConversationInputTokenCache()
    }

    val latestInputFocused by rememberUpdatedState(inputFocused)
    val latestActiveFocusPopover by rememberUpdatedState(activeFocusPopover)
    val latestModelPickerOpen by rememberUpdatedState(modelPickerOpen)
    val latestModelPickerTransitioning by rememberUpdatedState(modelPickerTransitioning)
    val latestShowUsageSheet by rememberUpdatedState(showUsageSheet)
    val latestIsCloudOrMacTarget by rememberUpdatedState(isCloudOrMacTarget)

    LaunchedEffect(modeOverlayOpen, modelPickerOpen, modelPickerTransitioning) {
        if (modeOverlayOpen || modelPickerOpen || modelPickerTransitioning) {
            activeFocusPopover = null
            expand = ExpandState.Collapsed
        }
    }
    // Observe IME height strictly inside a snapshotFlow collector instead of reading
    // WindowInsets.isImeVisible in composition so ChatInput (TextField + glass pill +
    // attachments) never recomposes on keyboard show/hide frame 0.
    LaunchedEffect(conversation.id, imeInsets, imeTargetInsets, density) {
        var sawImeOpen = false
        snapshotFlow {
            imeInsets.getBottom(density) to imeTargetInsets.getBottom(density)
        }.collect { (bottom, target) ->
            if (bottom > 0) {
                sawImeOpen = true
                if (!latestShowUsageSheet && expand != ExpandState.Collapsed) {
                    expand = ExpandState.Collapsed
                }
            } else if (sawImeOpen && target == 0) {
                sawImeOpen = false
                // Release TextField focus silently only after the native IME close animation
                // has completely settled at 0px so InputConnection teardown never stutters it.
                if (latestInputFocused &&
                    latestActiveFocusPopover == null &&
                    !latestModelPickerOpen &&
                    !latestModelPickerTransitioning &&
                    !latestShowUsageSheet
                ) {
                    focusManager.clearFocus()
                }
            }
        }
    }

    LaunchedEffect(expand) {
        if (expand == ExpandState.Files) {
            keepPlaceholderHiddenDuringAttachmentExit = true
        } else {
            delay(190)
            keepPlaceholderHiddenDuringAttachmentExit = false
        }
    }

    fun showUnresolvedAttachmentImport(): Boolean {
        val unresolved = state.attachmentImports.firstOrNull { it.status != ChatInputAttachmentImportStatus.READY }
            ?: return false
        val messageRes = if (unresolved.status == ChatInputAttachmentImportStatus.FAILED) {
            R.string.parity_attachment_import_failed_short
        } else {
            R.string.parity_attachment_importing
        }
        toaster.show(context.getString(messageRes), type = ToastType.Error)
        return true
    }

    fun prepareSend(onSubmit: suspend (List<UIMessagePart>, Uuid?, ChatReplyDraft?) -> Boolean) {
        ChatSendTransitionTracker.start(
            conversationId = conversation.id.toString(),
            preSendLatestMessageId = conversation.currentMessages.lastOrNull()?.id?.toString(),
        )
        // Capture the clicked draft before this callback returns, then allow validation to suspend.
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            submissionOwner.submit(
                conversationId = conversation.id.toString(),
                validate = { parts ->
                    val blockingIssue = withContext(Dispatchers.IO) {
                        ImageAttachmentValidator.firstBlockingIssueForSend(
                            parts = parts,
                            settings = settings,
                            providerCatalog = providerCatalog,
                            strings = attachmentStrings,
                            isCloudOrMacTarget = latestIsCloudOrMacTarget,
                        )
                    }
                    if (blockingIssue != null) {
                        toaster.show(blockingIssue.message, type = ToastType.Error)
                    }
                    blockingIssue == null
                },
                send = onSubmit,
            )
        }
    }

    fun sendMessage() {
        if (loading && state.isEmpty()) {
            onCancelClick()
        } else if (showUnresolvedAttachmentImport()) {
            return
        } else {
            prepareSend { parts, editingMessage, replyDraft ->
                onSendClick(PendingUserMessageMode.FOLLOWUP, parts, editingMessage, replyDraft)
            }
        }
    }

    fun sendMessageWithoutAnswer() {
        if (loading && state.isEmpty()) {
            onCancelClick()
        } else if (showUnresolvedAttachmentImport()) {
            return
        } else {
            val queueMode = if (loading) PendingUserMessageMode.STEER else PendingUserMessageMode.FOLLOWUP
            prepareSend { parts, editingMessage, replyDraft ->
                onLongSendClick(queueMode, parts, editingMessage, replyDraft)
            }
        }
    }

    fun dismissExpand() {
        expand = ExpandState.Collapsed
    }

    fun expandToggle(type: ExpandState) {
        if (nextExpandState(expand, type) == ExpandState.Collapsed) {
            dismissExpand()
        } else {
            expand = type
        }
    }

    val filesManager: FilesManager = koinInject()
    val scope = rememberCoroutineScope()
    val conversationId = conversation.id.toString()

    LaunchedEffect(conversationId) {
        state.bindToConversation(conversationId).takeIf { it.isNotEmpty() }?.let {
            filesManager.deleteChatFiles(it)
        }
    }

    val selectedChatModelId = settings.chatModelId
    val chatModel = remember(settings.providers, selectedChatModelId) {
        settings.providers.findModelById(selectedChatModelId)
    }
    val chatProvider = remember(settings.providers, chatModel) {
        chatModel?.findProvider(settings.providers)
    }

    val importer = remember(state, filesManager, context, scope, attachmentReadFailureMessage, toaster) {
        ChatAttachmentImporter(
            state = state,
            filesManager = filesManager,
            context = context,
            scope = scope,
            attachmentReadFailureMessage = attachmentReadFailureMessage,
            showError = { toaster.show(it, type = ToastType.Error) },
            isCloudOrMacTarget = { latestIsCloudOrMacTarget },
        )
    }
    val attachmentLaunchers = rememberChatAttachmentLaunchers(
        conversationId = conversationId,
        skipCropImage = settings.displaySetting.skipCropImage,
        importer = importer,
        onImported = ::dismissExpand,
    )

    if (showUsageSheet) {
        // Constructing the OAuth/usage clients eagerly loaded and instantiated
        // network helper classes on every chat entry even when the sheet was
        // never opened.
        val usage = rememberComposerUsageLoader()
        LaunchedEffect(showUsageSheet, chatProvider.providerRoutingKey()) {
            usage.refresh(chatProvider, chatModel)
        }
        ComposerUsageSheet(
            status = usage.status,
            loading = usage.loading,
            error = usage.error,
            onRefresh = {
                scope.launch {
                    usage.refresh(chatProvider, chatModel)
                }
            },
            onDismissRequest = { showUsageSheet = false },
        )
    }

    val tokens = LocalAmberTokens.current
    // When hosted inside ChatImeStageLayout, bottom nav+IME insets are applied in placement phase.
    Column(
        modifier = if (applyBottomNavigationInsets) {
            modifier.windowInsetsPadding(WindowInsets.navigationBars)
        } else {
            modifier
        },
    ) {
        aboveComposerContent()
        var lastRenderedSandboxActivity by remember { mutableStateOf<SandboxActivityUiState?>(null) }
        if (sandboxActivity != null) {
            lastRenderedSandboxActivity = sandboxActivity
        }
        // Keep floating decks (WebMount / docked virtual screen) above the opaque composer Surface
        // so the timeline cutoff always stays cleanly right above the input pill.
        if (webMountSessions.isNotEmpty() || sandboxActivity != null || lastRenderedSandboxActivity != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (webMountSessions.isNotEmpty()) {
                    WebMountTaskCard(
                        sessions = webMountSessions,
                        currentActivity = webMountActivity,
                        onDismiss = onDismissWebMount,
                        onOpenSession = onOpenWebMountSession,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                AnimatedVisibility(
                    visible = sandboxActivity != null,
                    enter = fadeIn(animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)) +
                        expandVertically(
                            animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                            expandFrom = Alignment.Bottom,
                        ),
                    exit = fadeOut(animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing)) +
                        shrinkVertically(
                            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                            shrinkTowards = Alignment.Bottom,
                        ),
                    modifier = Modifier.fillMaxWidth(),
                    label = "docked_virtual_display_peek_bar",
                ) {
                    val activity = sandboxActivity ?: lastRenderedSandboxActivity ?: return@AnimatedVisibility
                    SandboxPeekBar(
                        activity = activity,
                        onOpen = onOpenSandbox,
                        onCancel = onCancelSandbox?.takeIf { activity.canCancel },
                        onPrevious = onPreviousSandbox,
                        onNext = onNextSandbox,
                        virtualDisplayWindowMode = settings.agentRuntime.virtualDisplayWindowMode,
                        onOpenVirtualDisplayLive = onOpenVirtualDisplayLive,
                        modifier = Modifier.align(Alignment.Start),
                    )
                }
            }
        }
        Surface(
            color = tokens.bg,
        ) {
            Column(
                modifier = Modifier
                    // breathing room below the gesture/nav inset or keyboard top edge
                    .padding(bottom = 6.dp)
                    .padding(horizontal = 16.dp)
                    .padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val pulseFraction = suggestionFillPulse.value
                val chatTheme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
                val attachmentsExpanded = expand == ExpandState.Files
                val hideComposerPlaceholder = attachmentsExpanded || keepPlaceholderHiddenDuringAttachmentExit
                val pillBorder = lerp(
                    start = tokens.floatingOutline,
                    stop = chatTheme.accent.copy(alpha = 0.42f),
                    fraction = pulseFraction,
                )
                val duetFill = lerp(tokens.bg, tokens.surface, 0.72f)
                val composerRowHeight = 48.dp
                val sendButtonSize = 48.dp
                val duetPlaceholder = placeholderOverride ?: stringResource(R.string.personal_agent_composer_placeholder)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = composerRowHeight),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val pillShape = RoundedCornerShape(26.dp)
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = composerRowHeight)
                            .amberGlass(pillShape, AmberGlassRole.Control)
                            .then(
                                if (pulseFraction > 0f) {
                                    Modifier.border(BorderStroke(0.75.dp, pillBorder), pillShape)
                                } else {
                                    Modifier
                                },
                            )
                            .padding(
                                start = 6.dp,
                                end = 16.dp,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.animateContentSize(
                                animationSpec = tween(220, easing = FastOutSlowInEasing),
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ComposerAttachToggleButton(
                                expanded = attachmentsExpanded,
                                accentColor = chatTheme.accent,
                                inactiveTint = tokens.ink2,
                                onClick = { expandToggle(ExpandState.Files) },
                            )

                            AnimatedVisibility(
                                visible = attachmentsExpanded,
                                enter = fadeIn(animationSpec = tween(160)) + scaleIn(
                                    initialScale = 0.92f,
                                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                                ),
                                exit = fadeOut(animationSpec = tween(120)) + scaleOut(
                                    targetScale = 0.94f,
                                    animationSpec = tween(160, easing = FastOutSlowInEasing),
                                ),
                            ) {
                                InlineAttachmentActions(
                                    onTakePic = attachmentLaunchers.takePicture,
                                    onPickImage = attachmentLaunchers.pickImages,
                                    onPickAudio = attachmentLaunchers.pickAudio,
                                    onPickFile = attachmentLaunchers.pickFiles,
                                    modifier = Modifier.padding(end = 4.dp),
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 4.dp),
                        ) {
                            TextInputRow(
                                state = state,
                                onSendMessage = { sendMessage() },
                                onUsageClick = { showUsageSheet = true },
                                onCompactContext = onCompactContext,
                                onInputFocusChanged = onInputFocusChanged,
                                focusRequester = focusRequester,
                                modifier = Modifier.fillMaxWidth(),
                                minimalChrome = true,
                                hidePlaceholder = hideComposerPlaceholder,
                                placeholderOverride = duetPlaceholder,
                                onUpdateSettings = onUpdateSettings,
                                onImportAttachment = { uri, kind ->
                                    importer.importAttachment(
                                        ownerConversationId = conversationId,
                                        sourceUri = uri,
                                        kind = kind,
                                    )
                                },
                                onImportTextFile = { text ->
                                    importer.importPastedTextFile(
                                        ownerConversationId = conversationId,
                                        text = text,
                                    )
                                },
                            )
                        }

                        if (onStartVoiceCall != null && state.isEmptyState && !loading && !state.isEditing()) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable(onClick = onStartVoiceCall)
                                    .size(36.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Lucide.AudioLines,
                                    contentDescription = "发起语音通话",
                                    tint = chatTheme.accent,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }

                    ComposerSendButton(
                        state = state,
                        loading = loading,
                        duetFill = duetFill,
                        sendButtonSize = sendButtonSize,
                        onClick = {
                            dismissExpand()
                            sendMessage()
                        },
                        onLongClick = {
                            dismissExpand()
                            sendMessageWithoutAnswer()
                        },
                    )
                }

                if (state.messageContent.isNotEmpty() || state.attachmentImports.isNotEmpty()) {
                    MediaFileInputRow(
                        state = state,
                        isCloudOrMacTarget = isCloudOrMacTarget,
                        onRetryAttachment = { importer.retryAttachmentImport(conversationId, it) },
                    )
                }

                // Expanded content
                Box(
                    modifier = Modifier
                        .animateContentSize()
                        .fillMaxWidth()
                ) {
                    BackHandler(
                        enabled = expand != ExpandState.Collapsed,
                    ) {
                        dismissExpand()
                    }
                }

                ChatComposerBottomControls(
                    conversationId = conversation.id,
                    conversation = conversation,
                    contextCompacts = contextCompacts,
                    compactLifecycleState = compactLifecycleState,
                    settings = settings,
                    currentChatModel = currentChatModel,
                    modelLabelOverride = modelLabelOverride,
                    showLocalFocusTools = showLocalFocusTools,
                    onOpenModelPicker = onOpenModelPicker,
                    onSelectReasoningLevel = onSelectReasoningLevel,
                    onCompactContext = onCompactContext,
                    modeOverlayOpen = modeOverlayOpen,
                    inputFocused = inputFocused,
                    keyboardDismissRequested = keyboardDismissRequested,
                    modelPickerOpen = modelPickerOpen,
                    modelPickerTransitioning = modelPickerTransitioning,
                    showUsageSheet = showUsageSheet,
                    activeFocusPopover = activeFocusPopover,
                    onActiveFocusPopoverChange = { next ->
                        dismissExpand()
                        activeFocusPopover = next
                    },
                    onDismissExpand = ::dismissExpand,
                    tokenCache = contextTokenCache,
                    belowComposerContent = belowComposerContent,
                )
            }
        }
    }
}

@Composable
private fun ComposerAttachToggleButton(
    expanded: Boolean,
    accentColor: Color,
    inactiveTint: Color,
    onClick: () -> Unit,
) {
    val addRotation = animateFloatAsState(
        targetValue = if (expanded) 45f else 0f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "composerAttachmentToggleRotation",
    )
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .size(40.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Lucide.Plus,
            contentDescription = stringResource(R.string.more_options),
            tint = if (expanded) accentColor else inactiveTint,
            modifier = Modifier
                .size(19.dp)
                .graphicsLayer {
                    rotationZ = addRotation.value
                },
        )
    }
}

@Composable
private fun ComposerSendButton(
    state: ChatInputState,
    loading: Boolean,
    duetFill: Color,
    sendButtonSize: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val sendEmpty = state.isEmptyState
    if (loading && sendEmpty) {
        KeepScreenOn()
    }
    val sendStopState = loading && sendEmpty
    val hasUnresolvedAttachments = state.hasUnresolvedAttachmentImportsState
    val sendEnabled = sendStopState ||
        (!hasUnresolvedAttachments && composerSendEnabled(sendEmpty, loading))
    val sendIsActiveFill = sendEnabled && (!sendEmpty || loading)
    val sendFill by animateColorAsState(
        targetValue = if (!sendIsActiveFill) {
            duetFill
        } else {
            tokens.accent
        },
        label = "sendButtonFill",
    )
    val sendIconTint by animateColorAsState(
        targetValue = if (!sendIsActiveFill) tokens.ink3 else tokens.accentInk,
        label = "sendButtonIconTint",
    )
    val sendInteraction = remember { MutableInteractionSource() }
    val sendPressed by sendInteraction.collectIsPressedAsState()
    val sendScale = animateFloatAsState(
        targetValue = if (sendPressed) 0.975f else 1f,
        label = "sendButtonPress",
    )
    Box(
        modifier = Modifier
            .testTag("chat-composer-send")
            .combinedClickable(
                interactionSource = sendInteraction,
                indication = null,
                enabled = sendEnabled,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .minimumInteractiveComponentSize()
            .size(sendButtonSize),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .graphicsLayer {
                    scaleX = sendScale.value
                    scaleY = sendScale.value
                }
                .size(sendButtonSize)
                .amberGlass(
                    CircleShape,
                    AmberGlassRole.Control,
                    fill = if (sendIsActiveFill) sendFill else null,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (sendStopState) Lucide.X else Lucide.ArrowUp,
                contentDescription = stringResource(
                    if (sendStopState) R.string.stop else R.string.send,
                ),
                tint = sendIconTint,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/**
 * Isolated bottom controls switcher so observing IME closing state (`isImeVisible` /
 * `imeAnimationTarget`) only recomposes this 50dp row rather than the entire [ChatInput] tree.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatComposerBottomControls(
    conversationId: Uuid,
    conversation: Conversation,
    contextCompacts: List<app.amber.core.context.ConversationCompact>,
    compactLifecycleState: CompactLifecycleState,
    settings: Settings,
    currentChatModel: Model?,
    modelLabelOverride: String?,
    showLocalFocusTools: Boolean,
    onOpenModelPicker: (() -> Unit)?,
    onSelectReasoningLevel: (Uuid, ReasoningLevel) -> Unit,
    onCompactContext: () -> Unit,
    modeOverlayOpen: Boolean,
    inputFocused: Boolean,
    keyboardDismissRequested: Boolean,
    modelPickerOpen: Boolean,
    modelPickerTransitioning: Boolean,
    showUsageSheet: Boolean,
    activeFocusPopover: ComposerFocusPopover?,
    onActiveFocusPopoverChange: (ComposerFocusPopover?) -> Unit,
    onDismissExpand: () -> Unit,
    tokenCache: app.amber.core.context.ContextFootprintEstimator.ConversationInputTokenCache,
    belowComposerContent: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.isImeVisible
    val imeTargetVisible = WindowInsets.imeAnimationTarget.getBottom(density) > 0
    var sawImeTargetPositive by remember(conversationId) { mutableStateOf(false) }
    LaunchedEffect(imeTargetVisible) {
        if (imeTargetVisible) {
            sawImeTargetPositive = true
        }
    }
    val imeClosingForUi = keyboardDismissRequested ||
        (sawImeTargetPositive && imeVisible && !imeTargetVisible)
    val showComposerTools = !modeOverlayOpen && onOpenModelPicker != null &&
        (
            (inputFocused && !imeClosingForUi) ||
                modelPickerOpen ||
                modelPickerTransitioning ||
                showUsageSheet ||
                activeFocusPopover != null
        )
    AnimatedVisibility(visible = onOpenModelPicker != null || (!inputFocused && !imeVisible)) {
        AnimatedContent(
            targetState = showComposerTools,
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            contentAlignment = Alignment.BottomStart,
            transitionSpec = {
                (
                    fadeIn(tween(durationMillis = 150, easing = FastOutSlowInEasing)) togetherWith
                        fadeOut(tween(durationMillis = 105, easing = FastOutSlowInEasing))
                ).using(SizeTransform(clip = false) { _, _ -> snap() })
            },
            label = "Personal Agent bottom controls",
        ) { showTools ->
            if (showTools && onOpenModelPicker != null) {
                val resolvedReasoningLevel = remember(
                    currentChatModel?.id,
                    settings.reasoningLevel,
                    settings.rememberedReasoningLevelsByModelId,
                ) {
                    currentChatModel?.let { model ->
                        settings.rememberedReasoningLevelsByModelId[model.id.toString()]
                            ?: if (settings.reasoningLevel == ReasoningLevel.AUTO) {
                                settings.defaultReasoningLevelForModel(model)
                            } else {
                                settings.reasoningLevel
                            }
                    } ?: ReasoningLevel.OFF
                }
                val reasoningState = remember(currentChatModel, resolvedReasoningLevel) {
                    resolveComposerReasoningState(currentChatModel, resolvedReasoningLevel)
                }
                val contextSnapshot = rememberComposerContextSnapshot(
                    conversation = conversation,
                    contextCompacts = contextCompacts,
                    currentChatModel = currentChatModel,
                    tokenCache = tokenCache,
                )
                ComposerFocusToolsRow(
                    model = currentChatModel,
                    onOpenModelPicker = {
                        onDismissExpand()
                        onActiveFocusPopoverChange(null)
                        onOpenModelPicker()
                    },
                    reasoningState = reasoningState,
                    onSelectReasoningLevel = onSelectReasoningLevel,
                    contextSnapshot = contextSnapshot,
                    compactLifecycleState = compactLifecycleState,
                    onCompactContext = onCompactContext,
                    activePopover = activeFocusPopover,
                    onActivePopoverChange = onActiveFocusPopoverChange,
                    modelLabelOverride = modelLabelOverride,
                    showLocalFocusTools = showLocalFocusTools,
                )
            } else {
                belowComposerContent()
            }
        }
    }
}

@Composable
internal fun ChatComposerModelButton(
    model: Model?,
    labelOverride: String? = null,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val resolvedOverride = labelOverride?.trim()?.takeIf { it.isNotEmpty() }
    val modelLabel = resolvedOverride
        ?: model?.let { it.displayName.ifBlank { it.modelId } }?.takeIf { it.isNotBlank() }
    val contentColor = if (modelLabel == null || resolvedOverride == CLOUD_MODEL_UNCONFIGURED_LABEL) {
        tokens.accentLabel
    } else {
        tokens.ink2
    }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = androidx.compose.foundation.LocalIndication.current
    // Separate 44dp touch target from the 34dp visual pill so it shares the exact baseline height
    // and centerline with the thinking/context buttons, while still expanding cleanly at large text sizes.
    Box(
        modifier = Modifier
            .heightIn(min = ComposerFocusToolTouchHeight)
            .widthIn(max = 220.dp)
            .testTag("chat-composer-model-picker")
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = ComposerFocusToolVisualHeight)
                .testTag("chat-composer-model-picker-visual")
                .amberGlass(CircleShape, AmberGlassRole.Chip)
                .indication(interactionSource, indication)
                .padding(horizontal = 13.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = modelLabel ?: stringResource(R.string.chat_setup_choose_model),
                style = LocalAmberType.current.secondary.copy(fontWeight = FontWeight.SemiBold),
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun InlineAttachmentActions(
    onTakePic: () -> Unit,
    onPickImage: () -> Unit,
    onPickAudio: () -> Unit,
    onPickFile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cameraPermission = rememberPermissionState(PermissionCamera)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        PermissionManager(permissionState = cameraPermission) {
            InlineAttachmentIcon(
                icon = Lucide.Camera,
                contentDescription = stringResource(R.string.take_picture),
                onClick = {
                    if (cameraPermission.allRequiredPermissionsGranted) {
                        onTakePic()
                    } else {
                        cameraPermission.requestPermissions()
                    }
                },
            )
        }
        InlineAttachmentIcon(
            icon = Lucide.Image,
            contentDescription = stringResource(R.string.photo),
            onClick = onPickImage,
        )
        InlineAttachmentIcon(
            icon = Lucide.Music,
            contentDescription = stringResource(R.string.audio),
            onClick = onPickAudio,
        )
        InlineAttachmentIcon(
            icon = Lucide.Files,
            contentDescription = stringResource(R.string.upload_file),
            onClick = onPickFile,
        )
    }
}

@Composable
private fun InlineAttachmentIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val chatTheme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .minimumInteractiveComponentSize()
            .size(ComposerButtonSize),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = chatTheme.inkSoft,
            modifier = Modifier.size(23.dp),
        )
    }
}

private val ComposerButtonSize = 44.dp
