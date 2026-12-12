package app.amber.feature.ui.pages.chat

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.analytics.FirebaseAnalytics
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import app.amber.ai.provider.Model
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEmptyInputMessage
import app.amber.agent.LAST_CONVERSATION_ID_PREF
import app.amber.agent.R
import app.amber.core.settings.defaultReasoningLevelForModel
import app.amber.core.settings.findModelById
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.context.ActiveCompactBoundary
import app.amber.core.context.CompactLifecycleState
import app.amber.core.context.ConversationCompact
import app.amber.core.context.ConversationContextRepository
import app.amber.core.files.FilesManager
import app.amber.core.model.Avatar
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.model.NodeFavoriteTarget
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FavoriteRepository
import app.amber.core.service.ChatError
import app.amber.core.service.ChatService
import app.amber.core.service.ChatStartSuggestionGenerator
import app.amber.core.service.ConversationTimelineLoadState
import app.amber.core.service.PendingUserMessage
import app.amber.core.service.PendingUserMessageMode
import app.amber.core.service.blockedReason
import app.amber.core.service.errorsForConversation
import app.amber.core.service.globalErrors
import app.amber.feature.runtime.OutcomeUnknownPrompt
import app.amber.feature.miniapp.ConversationDraftStore
import app.amber.feature.ui.hooks.writeStringPreference
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.feature.ui.components.message.prewarmChatMessageToolJson
import app.amber.feature.ui.utils.ChatPerfTrace
import kotlinx.coroutines.yield
import kotlin.uuid.Uuid

private const val TAG = "ChatVM"
private const val UI_STATE_STOP_TIMEOUT_MS = 5_000L

@OptIn(ExperimentalCoroutinesApi::class)
class ChatVM(
    id: String,
    private val context: Application,
    private val settingsStore: SettingsAggregator,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
    private val analytics: FirebaseAnalytics,
    private val filesManager: FilesManager,
    private val favoriteRepository: FavoriteRepository,
    private val contextRepository: ConversationContextRepository,
    private val conversationDraftStore: ConversationDraftStore,
    private val startSuggestionGenerator: ChatStartSuggestionGenerator,
) : ViewModel() {
    suspend fun generateStartSuggestions(settings: Settings, locale: java.util.Locale): List<String> =
        try {
            startSuggestionGenerator.generate(settings, locale)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Could not generate conversation starters", error)
            emptyList()
        }

    private val _conversationId: Uuid = Uuid.parse(id)
    val conversation: StateFlow<Conversation> = chatService.getConversationFlow(_conversationId)
    val timelineLoadState: StateFlow<ConversationTimelineLoadState> =
        chatService.getTimelineLoadStateFlow(_conversationId)
    private val _timelineMarkdownReady = MutableStateFlow(false)
    val timelineMarkdownReady: StateFlow<Boolean> = _timelineMarkdownReady.asStateFlow()

    /**
     * Completed by the UI after the first timeline frame has actually been
     * composed and laid out. Background prewarm waits for this instead of a
     * timer, so it cannot race the entry frame just because the route
     * animation happens to be shorter/longer than a fixed delay.
     */
    private val timelineFrameSignal = TimelineFrameSignal()

    fun onTimelineFirstFrameRendered() {
        // Main-thread draw callback. A generation (instead of a one-shot
        // Deferred) lets restore/re-entry wait for a NEW first draw.
        timelineFrameSignal.signal()
    }
    val contextCompacts: StateFlow<List<ConversationCompact>> =
        contextRepository.getCompactsFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), emptyList())
    val activeCompactBoundary: StateFlow<ActiveCompactBoundary?> =
        chatService.getActiveCompactBoundaryFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), null)
    val compactLifecycleState: StateFlow<CompactLifecycleState> =
        chatService.getCompactLifecycleStateFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), CompactLifecycleState.idle())
    var chatListInitialized by mutableStateOf(false) // 聊天列表是否已经滚动到底部

    // 聊天输入状态 - 保存在 ViewModel 中避免 TransactionTooLargeException
    val inputState = ChatInputState()
    internal var routeInputInitialized = false
    private val hostDraftComposer = HostDraftComposer(id, conversationDraftStore, inputState)

    // 异步任务 (从ChatService获取，响应式)
    val conversationJob: StateFlow<Job?> =
        chatService
            .getGenerationJobStateFlow(_conversationId)

    val processingStatus: StateFlow<String?> =
        chatService
            .getProcessingStatusFlow(_conversationId)

    val livingStatus: StateFlow<String?> =
        chatService
            .getLivingStatusFlow(_conversationId)

    val pendingUserMessages: StateFlow<List<PendingUserMessage>> =
        chatService
            .getPendingUserMessagesFlow(_conversationId)

    /**
     * Whether automatic context compaction is currently in progress for THIS
     * conversation. Drives the Codex-style "———正在压缩上下文———" timeline divider
     * while a compact summary is being generated.
     */
    val isCompacting: StateFlow<Boolean> =
        chatService
            .getIsCompactingFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), false)

    /**
     * Live-streaming summary text for the in-flight compaction. Empty string
     * when no compaction is running. ChatList renders the trailing portion
     * under the shimmer divider while the summary is being generated.
     */
    val streamingSummary: StateFlow<String> =
        chatService
            .getStreamingSummaryFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), "")

    val conversationJobs = chatService
        .getConversationJobs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), emptyMap())

    /**
     * Kernel-path run id for this conversation, or null when running on the
     * legacy path or no run is active. UI can subscribe to runner.observe(id)
     * via [kernelRunStatus] for run lifecycle (running/completed/failed/cancelled).
     */
    val activeKernelRunId: StateFlow<app.amber.core.agent.runtime.AgentRunId?> =
        chatService.getActiveKernelRunFlow(_conversationId, viewModelScope)

    /**
     * Latest snapshot from runner.observe(activeKernelRunId). Null status when
     * no kernel run is active. Surface only reacts when kernel path is in use.
     */
    val kernelRunStatus: StateFlow<app.amber.core.agent.runtime.RunStatus?> =
        activeKernelRunId
            .flatMapLatest { runId ->
                if (runId == null) {
                    kotlinx.coroutines.flow.flowOf(null)
                } else {
                    chatService.kernelRunner()?.observe(runId)?.map { it.status }
                        ?: kotlinx.coroutines.flow.flowOf(null)
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), null)

    init {
        // These flows belong to one session across navigation and configuration changes.
        chatService.addConversationReference(_conversationId)

        viewModelScope.launch {
            var hasInitialized = timelineLoadState.value.initialized
            timelineLoadState.map { it.initialized }.distinctUntilChanged().collectLatest { initialized ->
                _timelineMarkdownReady.value = false
                if (!initialized) {
                    if (hasInitialized) {
                        hasInitialized = false
                        // Restore invalidates the live session; reload this visible page.
                        viewModelScope.launch { chatService.initializeConversation(_conversationId) }
                    }
                    return@collectLatest
                }
                hasInitialized = true
                ChatPerfTrace.dataReady()
                val nodes = conversation.value.messageNodes
                val loadingLastMessage = conversationJob.value != null
                // Baseline taken before ChatList can mount for this initialized
                // cycle; the background pass waits for a NEW draw generation.
                val firstFrameBaseline = timelineFrameSignal.snapshot()
                // Only the bounded tail gates the first composition. Preparing the whole
                // loaded history here used to delay the first frame on long conversations
                // and still missed user/short bodies (which then parsed synchronously on
                // the main thread). Never let a prewarm failure trap the spinner either.
                var firstScreen: TimelinePrewarmSelection? = null
                val prepCookie = ChatPerfTrace.beginInitialPreparation()
                try {
                    firstScreen = prewarmFirstScreenTimelineNodes(nodes, loadingLastMessage)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Timeline Markdown prewarm failed; rendering will parse on demand", error)
                } finally {
                    ChatPerfTrace.endInitialPreparation(prepCookie)
                }
                currentCoroutineContext().ensureActive()
                if (timelineLoadState.value.initialized) {
                    _timelineMarkdownReady.value = true
                    ChatPerfTrace.initialPreparationReady()
                }
                // Everything above the initial viewport is warmed after the list has
                // mounted. This is background work only: it must not keep timelineReady
                // false, and collectLatest still cancels it on a new page/restore.
                try {
                    prewarmBackgroundTimelineNodes(
                        nodes = nodes,
                        loadingLastMessage = loadingLastMessage,
                        firstScreen = firstScreen,
                        firstFrameBaseline = firstFrameBaseline,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Timeline Markdown background prewarm stopped; rendering will parse on demand", error)
                }
            }
        }

        // 初始化对话
        viewModelScope.launch {
            chatService.initializeConversation(_conversationId)
            // P1-02: refresh OutcomeUnknown prompts (cold-start recovery may
            // have just marked effects after a process death).
            chatService.refreshOutcomeUnknown()
            // P3-03: restore a MiniApp-hosted composer draft (host.sendToConversation)
            // into the input box so the user can review it before sending.
            hostDraftComposer.refresh()
        }

        // 记住对话ID, 方便下次启动恢复
        context.writeStringPreference(LAST_CONVERSATION_ID_PREF, _conversationId.toString())
    }

    /** Called only while this conversation page enters composition. */
    fun onChatVisible() {
        viewModelScope.launch {
            chatService.initializeConversation(_conversationId)
            hostDraftComposer.refresh()
            val settings = settingsStore.settingsFlow.filterNot { it.init }.first()
            if (!settings.agentRuntime.autoApproveHighRiskToolCalls) return@launch
            // Reuse ChatService's per-conversation init mutex so a visible
            // page cannot resume against an initialization-era snapshot.
            chatService.resumePendingToolsWithCurrentApprovalSettings(_conversationId)
        }
    }

    // P1-02: OutcomeUnknown prompts for this conversation — a non-idempotent
    // tool effect whose outcome was lost needs "confirm retry / abandon".
    val outcomeUnknown: StateFlow<List<OutcomeUnknownPrompt>> =
        chatService.outcomeUnknownFlow
            .map { it[_conversationId.toString()].orEmpty() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), emptyList())

    fun reconcileOutcomeUnknown(effectId: String, retry: Boolean) {
        viewModelScope.launch {
            chatService.reconcileOutcomeUnknown(_conversationId, effectId, retry)
        }
    }

    override fun onCleared() {
        super.onCleared()
        chatService.removeConversationReference(_conversationId)
    }

    // 用户设置
    val settings: StateFlow<Settings> = settingsStore.settingsFlow

    // 网络搜索
    val enableWebSearch = settings.map {
        it.enableWebSearch
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), settings.value.enableWebSearch)

    // 当前模型
    val currentChatModel = settings.map { settings ->
        settings.getCurrentChatModel()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), settings.value.getCurrentChatModel())

    // 错误状态
    // P8-07: 错误按会话过滤——只暴露属于当前 conversationId 的生成错误；
    // 全局错误（conversationId == null，如全局 Provider 配置错误）单独暴露，
    // 由全局 banner 展示，不冒充当前会话消息错误。
    val errors: StateFlow<List<ChatError>> = chatService.errors
        .map { it.errorsForConversation(_conversationId) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), emptyList())

    val globalErrors: StateFlow<List<ChatError>> = chatService.errors
        .map { it.globalErrors() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(UI_STATE_STOP_TIMEOUT_MS), emptyList())

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun clearAllErrors() = chatService.clearAllErrors()

    // 生成完成
    val generationDoneFlow: SharedFlow<Uuid> = chatService.generationDoneFlow

    // MCP管理器
    val mcpManager = chatService.mcpManager

    // 更新设置
    fun updateSettings(newSettings: Settings) {
        viewModelScope.launch {
            val oldSettings = settings.value
            // 检查用户头像是否有变化，如果有则删除旧头像
            checkUserAvatarDelete(oldSettings, newSettings)
            settingsStore.update(newSettings)
        }
    }

    // 检查用户头像删除
    private fun checkUserAvatarDelete(oldSettings: Settings, newSettings: Settings) {
        val oldAvatar = oldSettings.displaySetting.userAvatar
        val newAvatar = newSettings.displaySetting.userAvatar

        if (oldAvatar is Avatar.Image && oldAvatar != newAvatar) {
            filesManager.deleteChatFiles(listOf(oldAvatar.url.toUri()))
        }
    }

    // 设置聊天模型
    fun setChatModel(model: Model) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                val currentModelId = settings.chatModelId
                val currentModel = settings.findModelById(currentModelId)
                val currentDefaultReasoningLevel = currentModel
                    ?.let { settings.defaultReasoningLevelForModel(it) }
                    ?: settings.defaultReasoningLevelForModel(model)
                val currentReasoningLevel = settings.rememberedReasoningLevelsByModelId[
                    currentModelId.toString()
                ] ?: if (settings.reasoningLevel == ReasoningLevel.AUTO) {
                    currentDefaultReasoningLevel
                } else {
                    settings.reasoningLevel
                }
                val rememberedReasoningLevels = settings.rememberedReasoningLevelsByModelId +
                    (currentModelId.toString() to currentReasoningLevel)
                val selectedReasoningLevel = rememberedReasoningLevels[model.id.toString()]
                    ?: settings.defaultReasoningLevelForModel(model)
                settings.copy(
                    chatModelId = model.id,
                    reasoningLevel = selectedReasoningLevel,
                    rememberedReasoningLevelsByModelId = rememberedReasoningLevels,
                )
            }
        }
    }

    fun setChatReasoningLevel(modelId: Uuid, level: ReasoningLevel) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                if (settings.chatModelId != modelId) return@update settings
                settings.copy(
                    reasoningLevel = level,
                    rememberedReasoningLevelsByModelId =
                        settings.rememberedReasoningLevelsByModelId + (modelId.toString() to level),
                )
            }
        }
    }

    /**
     * 处理消息发送
     *
     * @param content 消息内容
     * @param answer 是否触发消息生成，如果为false，则仅添加消息到消息列表中
     */
    fun handleMessageSend(
        content: List<UIMessagePart>,
        answer: Boolean = true,
        queueMode: PendingUserMessageMode = PendingUserMessageMode.FOLLOWUP,
        messageId: Uuid = Uuid.random(),
        replyTo: app.amber.ai.ui.MessageReplyTo? = null,
    ): Boolean {
        if (content.isEmptyInputMessage()) return false
        analytics.logEvent("ai_send_message", null)
        val accepted = chatService.sendMessage(_conversationId, content, answer, queueMode, messageId, replyTo)
        // P3-03: once anything is actually sent, a MiniApp-hosted composer
        // draft is consumed and must not come back on the next open.
        if (accepted) {
            hostDraftComposer.acceptedSendDraftId()?.let { draftId ->
                viewModelScope.launch { hostDraftComposer.consume(draftId) }
            }
        }
        return accepted
    }

    fun cancelPendingUserMessage(messageId: String) {
        chatService.cancelPendingUserMessage(_conversationId, messageId)
    }

    fun clearPendingUserMessages() {
        chatService.clearPendingUserMessages(_conversationId)
    }

    fun movePendingUserMessage(messageId: String, offset: Int) {
        chatService.movePendingUserMessage(_conversationId, messageId, offset)
    }

    /**
     * P8-01: 保存用户消息编辑。
     *
     * @param regenerate true 时保存后从新 user variant 生成新 assistant 分支（默认动作
     *   「保存并重新生成」）；false 仅保存（「仅保存」）。
     * @return 编辑已持久化后才允许输入框消费本次草稿。
     */
    suspend fun handleMessageEdit(
        parts: List<UIMessagePart>,
        messageId: Uuid,
        regenerate: Boolean = true,
    ): Boolean {
        if (parts.isEmptyInputMessage()) return false
        // 生成中编辑冲突预检（与 ChatService.editMessage 的权威守卫共用同一策略；
        // 这里同步返回 false，避免清空用户已编辑的内容）。
        val conflictReason = blockedReason(conversationJob.value != null, context.getString(R.string.chat_error_stop_before_edit))
        if (conflictReason != null) {
            chatService.addError(
                IllegalStateException(conflictReason),
                conversationId = _conversationId,
                title = context.getString(R.string.error_title_operation),
            )
            return false
        }
        analytics.logEvent("ai_edit_message", null)

        return try {
            chatService.editMessage(_conversationId, messageId, parts, regenerate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            chatService.addError(error, _conversationId, title = context.getString(R.string.error_title_operation))
            false
        }
    }

    fun handleCompressContext(additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int): Job {
        return viewModelScope.launch {
            chatService.compressConversation(
                _conversationId,
                conversation.value,
                additionalPrompt,
                targetTokens,
                keepRecentMessages
            ).onFailure {
                // P8-07: 压缩是当前会话操作，错误必须绑定会话，不能成为全局错误
                chatService.addError(it, _conversationId, title = context.getString(R.string.error_title_compress_conversation))
            }
        }
    }

    suspend fun forkMessage(message: UIMessage): Conversation {
        return chatService.forkConversationAtMessage(_conversationId, message.id)
    }

    private fun launchConversationEdit(edit: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                edit()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, _conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    fun deleteMessage(message: UIMessage) {
        val conversationId = _conversationId
        launchConversationEdit {
            chatService.deleteMessage(conversationId, message)
            inputState.removeQuoteToDeletedMessage(conversationId.toString(), message)
        }
    }

    fun showDeleteBlockedWhileGeneratingError() {
        chatService.addError(
            error = IllegalStateException(context.getString(R.string.chat_error_stop_before_delete)),
            conversationId = _conversationId,
            title = context.getString(R.string.error_title_operation)
        )
    }

    fun regenerateAtMessage(
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) {
        analytics.logEvent("ai_regenerate_at_message", null)
        chatService.regenerateAtMessage(_conversationId, message, regenerateAssistantMsg)
    }

    fun handleToolApproval(
        toolCallId: String,
        approved: Boolean,
        reason: String = ""
    ) {
        analytics.logEvent("ai_tool_approval", null)
        chatService.handleToolApproval(_conversationId, toolCallId, approved, reason)
    }

    fun handleToolAnswer(
        toolCallId: String,
        answer: String,
    ) {
        analytics.logEvent("ai_tool_answer", null)
        chatService.handleToolApproval(_conversationId, toolCallId, approved = true, answer = answer)
    }

    fun stopGeneration() {
        viewModelScope.launch {
            chatService.stopGeneration(_conversationId)
        }
    }

    /** P1-06: Stop 后显式恢复队列 —— 继续发送排队消息并开始生成。 */
    fun resumePendingQueue() {
        viewModelScope.launch {
            chatService.resumePendingQueue(_conversationId)
        }
    }

    /** Replace composer contents and release only the private copies the state relinquishes. */
    fun replaceInputContents(parts: List<UIMessagePart>) {
        val releasedFiles = inputState.setContents(parts)
        if (releasedFiles.isNotEmpty()) filesManager.deleteChatFiles(releasedFiles)
    }

    /** P1-06: 把队列中第一条消息移回输入框，供编辑后再发送。 */
    fun moveFirstPendingMessageToInput() {
        viewModelScope.launch {
            chatService.takePendingMessageForInput(_conversationId)?.let { parts ->
                replaceInputContents(parts)
            }
        }
    }

    fun saveConversationAsync() {
        launchConversationEdit {
            check(chatService.saveConversation(_conversationId, conversation.value)) { "会话未保存" }
        }
    }

    suspend fun ensureTimelineLoaded(): Conversation =
        chatService.ensureConversationTimelineLoaded(_conversationId)

    /** Resolve a durable Continue anchor without loading the entire timeline. */
    suspend fun findNodeIdForAnchor(messageId: String?, toolCallId: String?): Uuid? {
        val nodeId = messageId
            ?.takeIf { it.isNotBlank() }
            ?.let { conversationRepo.findNodeIdForMessage(_conversationId, it) }
            ?: toolCallId
                ?.takeIf { it.isNotBlank() }
                ?.let { conversationRepo.findNodeIdContainingToolCall(_conversationId, it) }
        return nodeId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    }

    /** Session recap shown from the header island. */
    val recapState: StateFlow<app.amber.core.recap.RecapState> = chatService.observeRecap(_conversationId)

    private var recapJob: Job? = null

    /**
     * Opens the recap: shows the stored one at once, then lets the generator compare it
     * with the full conversation and regenerate when it is missing or stale. [force]
     * regenerates even a fresh recap and runs after any request already in flight.
     */
    fun requestRecap(force: Boolean = false) {
        val previous = recapJob
        if (!force && previous?.isActive == true) return
        recapJob = viewModelScope.launch {
            if (force) previous?.join()
            chatService.loadRecap(_conversationId)
            chatService.generateRecap(_conversationId, force = force)
        }
    }

    /** Shelf source: the full current branch, without widening the paged timeline window. */
    suspend fun loadFullConversation(): Conversation = chatService.loadFullConversation(_conversationId)

    suspend fun loadOlderTimelinePage() {
        try {
            val nodes = chatService.readOlderTimelinePageForPrewarm(_conversationId)
            if (nodes.isNotEmpty()) {
                prewarmTimelineNodes(
                    nodes = nodes,
                    loadingLastMessage = false,
                    budget = TimelineBackgroundPrewarmBudget,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Older timeline Markdown prewarm failed; loading normally", error)
        }
        chatService.loadOlderTimelinePage(_conversationId)
    }

    /**
     * Warms the bounded newest-first tail that the reverse-layout list mounts
     * first. Runs entirely on Default; the caller flips
     * [timelineMarkdownReady] only after it returns.
     */
    private suspend fun prewarmFirstScreenTimelineNodes(
        nodes: List<MessageNode>,
        loadingLastMessage: Boolean,
    ): TimelinePrewarmSelection {
        val settings = settingsStore.settingsFlow.filterNot { it.init }.first()
        return withContext(Dispatchers.Default) {
            val selection = selectFirstScreenPrewarmTexts(
                messageNodes = nodes,
                regexes = settings.regexes,
                loadingLastMessage = loadingLastMessage,
                budget = TimelineFirstScreenPrewarmBudget,
            )
            ChatPerfTrace.recordPreparation(
                texts = selection.texts.size,
                chars = selection.texts.sumOf { it.length },
            )
            prewarmMarkdownTexts(selection.texts)
            // Tool cards parse their JSON lazily in composition; warm the same
            // bounded tail on Default so they do not join the main-thread burst.
            prewarmToolJsonForNodes(
                nodes = nodes,
                startIndex = nodes.lastIndex,
                maxNodes = TimelineFirstScreenPrewarmBudget.maxNodes,
                loadingLastMessage = loadingLastMessage,
            )
            selection
        }
    }

    /** Bounded warmup for a page that is about to be appended above the viewport. */
    private suspend fun prewarmTimelineNodes(
        nodes: List<MessageNode>,
        loadingLastMessage: Boolean,
        budget: TimelinePrewarmBudget,
    ) {
        val settings = settingsStore.settingsFlow.filterNot { it.init }.first()
        withContext(Dispatchers.Default) {
            val selection = selectFirstScreenPrewarmTexts(
                messageNodes = nodes,
                regexes = settings.regexes,
                loadingLastMessage = loadingLastMessage,
                budget = budget,
            )
            prewarmMarkdownTexts(selection.texts)
            prewarmToolJsonForNodes(
                nodes = nodes,
                startIndex = nodes.lastIndex,
                maxNodes = budget.maxNodes,
            )
        }
    }

    /** Prewarm tool-card JSON on Default, newest-first and bounded. */
    private suspend fun prewarmToolJsonForNodes(
        nodes: List<MessageNode>,
        startIndex: Int,
        maxNodes: Int,
        loadingLastMessage: Boolean = false,
    ) {
        var index = startIndex.coerceAtMost(nodes.lastIndex)
        var count = 0
        var toolInputs = 0
        var toolOutputCharsPrepared = 0L
        while (index >= 0 && count < maxNodes) {
            currentCoroutineContext().ensureActive()
            if (!(loadingLastMessage && index == nodes.lastIndex)) {
                if (ChatPerfTrace.enabled) {
                    val tools = nodes[index].currentMessage.parts.filterIsInstance<UIMessagePart.Tool>()
                    toolInputs += tools.size
                    toolOutputCharsPrepared += ChatPerfTrace.countToolOutputChars(tools)
                }
                nodes[index].prewarmChatMessageToolJson()
            }
            index--
            count++
            yield()
        }
        ChatPerfTrace.recordPreparation(
            nodes = count,
            toolInputs = toolInputs,
            toolOutputCharsPrepared = toolOutputCharsPrepared,
        )
    }

    /**
     * Continues upward through already-loaded history without gating the first
     * frame. It waits for a real draw callback from the mounted list.
     */
    private suspend fun prewarmBackgroundTimelineNodes(
        nodes: List<MessageNode>,
        loadingLastMessage: Boolean,
        firstScreen: TimelinePrewarmSelection?,
        firstFrameBaseline: Long,
    ) {
        if (nodes.isEmpty()) return
        val startIndex = firstScreen?.nextOlderNodeIndex ?: nodes.lastIndex
        if (startIndex < 0) return
        val settings = settingsStore.settingsFlow.filterNot { it.init }.first()
        val warmed = firstScreen?.texts?.toHashSet().orEmpty()
        withContext(Dispatchers.Default) {
            // Wait for a draw generation newer than this initialized cycle.
            // drawWithContent is a real draw-phase signal (not withFrameNanos),
            // and the baseline makes restore/re-entry wait for the NEW list.
            timelineFrameSignal.awaitAfter(firstFrameBaseline)
            val remaining = selectBackgroundPrewarmTexts(
                messageNodes = nodes,
                regexes = settings.regexes,
                loadingLastMessage = loadingLastMessage,
                alreadyWarmed = warmed,
                startIndex = startIndex,
                budget = TimelineBackgroundPrewarmBudget,
            )
            prewarmMarkdownTexts(remaining)
            prewarmToolJsonForNodes(
                nodes = nodes,
                startIndex = startIndex,
                maxNodes = TimelineBackgroundPrewarmBudget.maxNodes,
            )
        }
    }

    fun updateTitle(title: String) {
        viewModelScope.launch {
            chatService.updateConversationTitle(_conversationId, title)
        }
    }

    fun setConversationAutoApproveToolCalls(enabled: Boolean) {
        launchConversationEdit {
            val updatedConversation = conversation.value.copy(autoApproveToolCalls = enabled)
            check(chatService.saveConversation(_conversationId, updatedConversation)) { "会话未保存" }
            if (enabled) {
                chatService.approvePendingAutoApprovableTools(_conversationId)
            }
        }
    }

    fun deleteConversation(conversation: Conversation) {
        viewModelScope.launch {
            chatService.deleteConversation(conversation)
        }
    }

    fun updatePinnedStatus(conversation: Conversation) {
        viewModelScope.launch {
            chatService.togglePinnedStatus(conversation.id)
        }
    }

    fun generateTitle(conversation: Conversation, force: Boolean = false) {
        viewModelScope.launch {
            val conversationFull = conversationRepo.getConversationById(conversation.id) ?: return@launch
            // 以目标会话 id 落库：从会话列表对「其它」会话重新生成标题时，
            // 传当前会话 id 会把新标题写到当前会话上。
            chatService.generateTitle(conversation.id, conversationFull, force)
        }
    }

    fun generateSuggestion(conversation: Conversation) {
        viewModelScope.launch {
            chatService.generateSuggestion(_conversationId, conversation)
        }
    }

    fun updateConversation(newConversation: Conversation) {
        chatService.updateConversationState(_conversationId) {
            newConversation
        }
    }

    fun selectMessageNode(nodeId: Uuid, selectIndex: Int) {
        launchConversationEdit {
            chatService.selectMessageNode(_conversationId, nodeId, selectIndex)
        }
    }

    fun toggleMessageFavorite(node: MessageNode) {
        viewModelScope.launch {
            val currentlyFavorited = favoriteRepository.isNodeFavorited(_conversationId, node.id)
            if (currentlyFavorited) {
                favoriteRepository.removeNodeFavorite(_conversationId, node.id)
            } else {
                favoriteRepository.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = _conversationId,
                        conversationTitle = conversation.value.title,
                        nodeId = node.id,
                        node = node
                    )
                )
            }

            chatService.updateConversationState(_conversationId) { currentConversation ->
                currentConversation.copy(
                    messageNodes = currentConversation.messageNodes.map { existingNode ->
                        if (existingNode.id == node.id) {
                            existingNode.copy(isFavorite = !currentlyFavorited)
                        } else {
                            existingNode
                        }
                    }
                )
            }
        }
    }

}
