package app.amber.core.service

import android.content.Context
import android.util.Log
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.finishPendingTools
import app.amber.ai.ui.finishReasoning
import app.amber.ai.ui.isEmptyInputMessage
import app.amber.ai.ui.isEphemeralInterjectionMessage
import app.amber.ai.ui.isVirtualScreenHandoffTrigger
import app.amber.ai.ui.isVoiceDelegationTrigger
import app.amber.ai.ui.isVoiceCallTranscript
import app.amber.ai.ui.voiceCallTranscriptCallId
import app.amber.feature.voice.voiceChatMessageId
import app.amber.core.ai.stripAssistantBubbleSplitMarkers
import app.amber.core.automation.mainChatScreenProjection
import app.amber.core.automation.isVisibleMainChatMediaDelivery
import app.amber.core.agent.runtime.AgentEventStore
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.agent.runtime.AgentRunner
import app.amber.core.agent.runtime.AssistantId
import app.amber.core.agent.runtime.ConversationId
import app.amber.core.agent.runtime.MessageNodeId
import app.amber.core.agent.runtime.RunStatus
import app.amber.core.ai.RunExecutionPhase
import app.amber.core.ai.RunInterjectionController
import app.amber.core.ai.transformers.InputMessageTransformer
import app.amber.core.ai.transformers.TransformerContext
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.model.toMessageNode
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.utils.ChatSendTransitionTracker
import app.amber.core.utils.withSettledCredentialArgumentsRedacted
import app.amber.feature.chat.api.ChatTurnArtifact
import app.amber.feature.chat.api.ChatTurnDescriptor
import app.amber.feature.chat.api.ChatTurnInput
import app.amber.feature.chat.impl.InterruptedRunProjection
import app.amber.feature.macgateway.CloudDialogueSubmission
import app.amber.feature.macgateway.CloudDialogueUiState
import app.amber.feature.macgateway.CloudInputDisposition
import app.amber.feature.macgateway.CloudSubmissionKind
import app.amber.feature.macgateway.CloudTaskSession
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.runtime.PauseReason
import app.amber.feature.runtime.RunOwnershipRegistry
import app.amber.feature.runtime.RunTerminalState
import app.amber.feature.runtime.RunTerminalStore
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

internal const val VIRTUAL_SCREEN_EXECUTOR = "virtual_screen"
private const val TAG = "LocalAsyncTaskCoord"
const val DEFAULT_MAX_CONCURRENT_LOCAL_TASKS = 3
const val DEFAULT_MAX_RETAINED_TERMINAL_TASKS = 100

enum class LocalTaskStatus(val wireValue: String) {
    QUEUED("queued"),
    RUNNING("running"),
    PAUSED("paused"),
    COMPLETED("completed"),
    CANCELLED("cancelled"),
    FAILED("failed"),
    INTERRUPTED("interrupted"),
    ;

    val isActiveOrQueued: Boolean
        get() = this == QUEUED || this == RUNNING

    val isTerminal: Boolean
        get() = this == COMPLETED || this == CANCELLED || this == FAILED || this == INTERRUPTED
}

@Serializable
internal data class PersistedLocalTaskRecord(
    val taskId: String,
    val conversationId: String,
    val anchorUserNodeId: String,
    val title: String,
    val status: String,
    val runId: String? = null,
)

internal data class LocalTaskFollowup(
    val submissionId: String,
    val conversationId: Uuid,
    val taskId: String,
    val message: UIMessage,
    val text: String,
    val userNode: MessageNode? = null,
    val userNodePersisted: CompletableDeferred<Unit>? = null,
    @Volatile var state: CloudInputDisposition = CloudInputDisposition.RECEIVED,
)

internal data class BotTaskDispatch(
    val queued: Boolean,
    val completion: Deferred<ChatTurnArtifact?>,
)

data class VoiceDelegationResult(
    val text: String,
    val producedVisibleTimelineReply: Boolean,
    val blockedOrFailed: Boolean = false,
    val hasMediaDelivery: Boolean = false,
    val hasImageDelivery: Boolean = false,
    val awaitingApproval: Boolean = false,
)

class VoiceDelegationTaskHandle(
    val taskId: String,
    val anchorUserNodeId: Uuid,
    private val awaitBlock: suspend () -> VoiceDelegationResult,
    private val cancelBlock: suspend () -> Unit,
    private val steerBlock: (suspend (String) -> Boolean)? = null,
) {
    suspend fun awaitResult(): VoiceDelegationResult = awaitBlock()
    suspend fun cancel() = cancelBlock()
    suspend fun steer(instruction: String): Boolean = steerBlock?.invoke(instruction) ?: false
}

internal class ManagedLocalTask(
    val taskId: String,
    val conversationId: Uuid,
    val anchorUserNode: MessageNode,
    val title: String,
    val createdOrder: Long,
    val startedAtMs: Long = System.currentTimeMillis(),
    val userNodePersisted: Deferred<Unit> = CompletableDeferred(),
    val botCompletion: CompletableDeferred<ChatTurnArtifact?>? = null,
    val waitForUnmanagedTurn: Boolean = false,
    val isVirtualScreenHandoff: Boolean = false,
    val handoffSourceTaskId: String? = null,
    val isVoiceTask: Boolean = false,
) {
    val spokenCallId = if (isVoiceTask) anchorUserNode.currentMessage.voiceCallTranscriptCallId else null
    val voiceDelivery = if (isVoiceTask) app.amber.feature.voice.VoiceCallRuntimeRegistry.deliveryFor(conversationId) else null
    val anchorUserNodeId: Uuid = anchorUserNode.id
    val processingStatus: MutableStateFlow<String?> = MutableStateFlow(null)
    val livingStatus: LivingStatusSlot = LivingStatusSlot()
    @Volatile var settled: CompletableDeferred<Unit> = CompletableDeferred()
    val followups: CopyOnWriteArrayList<LocalTaskFollowup> = CopyOnWriteArrayList()
    val streamedMessageIds: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    val steerSignalFlow: MutableSharedFlow<Unit> = MutableSharedFlow(extraBufferCapacity = 16)

    @Volatile var runId: String? = null
    @Volatile var status: LocalTaskStatus = LocalTaskStatus.QUEUED
    @Volatile var phase: RunExecutionPhase = RunExecutionPhase.THINKING
    @Volatile var activeToolName: String? = null
    @Volatile var activeToolNaturalTitle: String? = null
    @Volatile var completedToolCount: Int = 0
    @Volatile var progressText: String? = null
    @Volatile var cancelledByUser: Boolean = false
    @Volatile var trustedScreenTools: Set<String> = emptySet()
    @Volatile var backgroundScreen = false
    val approvalMutex = Mutex()
    @Volatile var resumingPause = false
    @Volatile var executionJob: Job? = null
}

/**
 * Task-level asynchronous ReAct execution coordinator for local conversations.
 *
 * - Keeps the composer available while tasks run; each new normal message starts an
 *   independent task with its own anchor node (`anchorUserNodeId`) and `AgentRunId`.
 * - Followups are only routed to an active/queued task when explicitly selected by the
 *   user, and are consumed at that task's next reasoning boundary (`RECEIVED` -> `CONSUMED`).
 * - Stopping a task cancels only that task (`CANCELLED` for unconsumed followups), and its
 *   streamed/final messages stay anchored at its own timeline position.
 * - Enforces a bounded local concurrency cap (`maxConcurrentTasks`), queuing excess tasks
 *   with visible queued status until a slot opens.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalAsyncTaskCoordinator(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val settingsStore: SettingsAggregator,
    private val conversationStore: ConversationStore,
    private val userInputPreprocessor: UserInputPreprocessor,
    private val runPresenter: ChatRunPresenter,
    private val agentRunner: AgentRunner,
    private val agentEventStore: AgentEventStore? = null,
    private val runTerminalStore: RunTerminalStore? = null,
    private val runOwnershipRegistry: RunOwnershipRegistry? = null,
    val maxConcurrentTasks: Int = DEFAULT_MAX_CONCURRENT_LOCAL_TASKS,
    private val recoveryFileOverride: File? = null,
    private val liveInterjectionTriager: LiveInterjectionTriager = LiveInterjectionTriager(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val personaLivingStatusGenerator: PersonaLivingStatusGenerator = PersonaLivingStatusGenerator(),
    private val agentSoulStore: AgentSoulStore? = null,
    private val recoveryPersistDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val maxRetainedTerminalTasks: Int = DEFAULT_MAX_RETAINED_TERMINAL_TASKS,
) {
    private val slotLock = Any()
    private val recoveryPersistLock = Any()
    private var pendingRecoveryRecords: List<PersistedLocalTaskRecord>? = null
    private var hasPendingRecoveryWrite = false
    private var recoveryPersistJob: Job? = null
    private val tasksById = ConcurrentHashMap<String, ManagedLocalTask>()
    private val nodeIdToTaskId = ConcurrentHashMap<Uuid, String>()
    private val runIdToTaskId = ConcurrentHashMap<String, String>()
    private val runningTaskIds = LinkedHashSet<String>()
    private val pausedRelayOwners = mutableSetOf<String>()
    private val waitQueue = ArrayDeque<String>()
    private val submissionsById = ConcurrentHashMap<String, CloudDialogueSubmission>()
    private val submissionOrder = CopyOnWriteArrayList<String>()
    private val selectedFollowupByConversation = ConcurrentHashMap<String, String>()
    private val appendMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private val conversationMarkerJobs = ConcurrentHashMap<Uuid, kotlinx.coroutines.CompletableJob>()
    private val orderCounter = java.util.concurrent.atomic.AtomicLong(0L)

    private val _uiState = MutableStateFlow(CloudDialogueUiState())
    val uiState: StateFlow<CloudDialogueUiState> = _uiState.asStateFlow()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val recoveryFile: File
        get() = recoveryFileOverride ?: File(context.filesDir, "local_async_tasks_recovery.json")

    fun submitMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        messageId: Uuid = Uuid.random(),
        replyTo: app.amber.ai.ui.MessageReplyTo? = null,
    ): Boolean {
        if (content.isEmptyInputMessage()) return false

        val processed = userInputPreprocessor.process(content)
        val userMessage = UIMessage(
            id = messageId,
            role = MessageRole.USER,
            parts = processed,
            replyTo = replyTo,
        )
        val userNode = userMessage.toMessageNode()
        val userText = userMessage.toText().trim()
        val hasNonTextParts = processed.any { it !is UIMessagePart.Text }
        val title = userText
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(48)
            ?.ifBlank { "Task" }
            ?: "Task"

        // Always land the user bubble on the timeline immediately so the composer clears
        // without exposing any queued-message banner or queue-full rejection.
        val userNodePersisted = appendUserNodeImmediately(conversationId, userNode)

        if (!answer) {
            return true
        }

        val selectedTarget = resolvedFollowupTarget(conversationId)
        val primaryActiveTask = resolvePrimaryActiveTask(conversationId, selectedTarget?.workItemId)
        if (primaryActiveTask == null) {
            startManagedTask(
                conversationId = conversationId,
                userNode = userNode,
                title = title,
                userNodePersisted = userNodePersisted,
            )
            return true
        }

        val snapshot = primaryActiveTask.toRuntimeSnapshot(nowMs = clockMs())
        val fastDecision = liveInterjectionTriager.tryFastLocalDecision(
            userText = userText,
            snapshot = snapshot,
            selectedTargetTaskId = selectedTarget?.workItemId,
            hasNonTextParts = hasNonTextParts,
        )
        if (fastDecision != null) {
            selectedFollowupByConversation.remove(conversationId.toString())
            applyInterjectionDecision(
                conversationId = conversationId,
                userNode = userNode,
                title = title,
                userNodePersisted = userNodePersisted,
                primaryTask = primaryActiveTask,
                decision = fastDecision,
            )
            return true
        }

        // Fast-path auxiliary model classification (with strict timeout & local fallback) runs
        // asynchronously so composer submission never blocks the UI thread.
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val latestTask = findTask(primaryActiveTask.taskId)
                ?.takeIf { it.status.isActiveOrQueued && !it.backgroundScreen }
                ?: resolvePrimaryActiveTask(conversationId, selectedTargetTaskId = null)
            if (latestTask == null) {
                // Active task already finished before triage began — seamlessly answer as a fresh turn.
                startManagedTask(
                    conversationId = conversationId,
                    userNode = userNode,
                    title = title,
                    userNodePersisted = userNodePersisted,
                )
                return@launch
            }
            val latestSnapshot = latestTask.toRuntimeSnapshot(nowMs = clockMs())
            val decision = liveInterjectionTriager.classify(
                conversationId = conversationId,
                userText = userText,
                snapshot = latestSnapshot,
                selectedTargetTaskId = null,
                hasNonTextParts = hasNonTextParts,
            )
            applyInterjectionDecision(
                conversationId = conversationId,
                userNode = userNode,
                title = title,
                userNodePersisted = userNodePersisted,
                primaryTask = latestTask,
                decision = decision,
            )
        }
        return true
    }

    /**
     * Submits a hidden-trigger main-brain task for Codex Realtime voice delegation.
     *
     * Bypasses live-interjection triage and binds directly to the spawned [ManagedLocalTask]
     * so voice transcript bubbles appended by Realtime can never hijack or pollute the
     * main-brain outcome extraction (including tool failures, missing accessibility, or approvals).
     */
    fun submitVoiceDelegation(
        conversationId: Uuid,
        prompt: String,
        delegationItemId: String,
        onStatus: (String?) -> Unit = {},
    ): VoiceDelegationTaskHandle? {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return null

        val processed = userInputPreprocessor.process(listOf(UIMessagePart.Text(trimmed)))
        val userMessage = UIMessage(
            role = MessageRole.USER,
            parts = processed,
            annotations = listOf(UIMessageAnnotation.VoiceDelegation(delegationItemId = delegationItemId)),
        )
        val userNode = userMessage.toMessageNode()
        val title = trimmed
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(48)
            ?.ifBlank { "语音任务" }
            ?: "语音任务"

        val userNodePersisted = appendUserNodeImmediately(conversationId, userNode)
        val task = startManagedTask(
            conversationId = conversationId,
            userNode = userNode,
            title = title,
            userNodePersisted = userNodePersisted,
            isVoiceTask = true,
        )
        return voiceTaskHandle(task, onStatus)
    }

    /** Only microphone turns carry a call ID. Typed messages and attachments stay visible. */
    internal fun submitVoiceMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        title: String,
        callId: String? = null,
        onStatus: (String?) -> Unit,
    ): VoiceDelegationTaskHandle? {
        if (content.isEmptyInputMessage()) return null
        val userMessage = UIMessage(
            role = MessageRole.USER,
            parts = userInputPreprocessor.process(content),
            annotations = listOfNotNull(callId?.let { UIMessageAnnotation.VoiceCallTranscript(it) }),
        )
        val userNode = userMessage.toMessageNode()
        val userNodePersisted = appendUserNodeImmediately(conversationId, userNode)
        val task = startManagedTask(
            conversationId = conversationId,
            userNode = userNode,
            title = title,
            userNodePersisted = userNodePersisted,
            isVoiceTask = true,
        )
        return voiceTaskHandle(task, onStatus)
    }

    private fun voiceTaskHandle(task: ManagedLocalTask, onStatus: (String?) -> Unit): VoiceDelegationTaskHandle {
        val statusObserverJob = appScope.launch {
            var lastReported: String? = null
            while (!task.status.isTerminal) {
                if (task.status.isActiveOrQueued) {
                    val status = sanitizeSingleLineStatusText(task.processingStatus.value)
                        ?: sanitizeSingleLineStatusText(task.progressText)
                    if (status != lastReported) {
                        lastReported = status
                        onStatus(status)
                    }
                }
                delay(350L)
            }
        }
        return VoiceDelegationTaskHandle(
            taskId = task.taskId,
            anchorUserNodeId = task.anchorUserNodeId,
            awaitBlock = {
                try {
                    awaitVoiceTaskResult(task)
                } finally {
                    statusObserverJob.cancel()
                }
            },
            cancelBlock = {
                statusObserverJob.cancel()
                stopTask(task.conversationId, task.taskId)
            },
            steerBlock = { instruction ->
                submitFollowup(task.conversationId, task.taskId, listOf(UIMessagePart.Text(instruction)), voiceSteer = true)
            },
        )
    }

    private suspend fun awaitVoiceTaskResult(task: ManagedLocalTask): VoiceDelegationResult {
        while (true) {
            val settled = task.settled
            settled.await()
            // The approval can be persisted before the next activation replaces settled.
            val result = task.approvalMutex.withLock {
                if (settled !== task.settled) null else extractVoiceDelegationResult(task)
            } ?: continue
            if (!result.awaitingApproval) return result
            uiState.first { settled !== task.settled || task.status != LocalTaskStatus.PAUSED }
        }
    }

    private fun extractVoiceDelegationResult(task: ManagedLocalTask): VoiceDelegationResult {
        val conversation = conversationStore.getConversationFlow(task.conversationId).value
        val ownedAssistants = conversation.messageNodes
            .asSequence()
            .map { it.currentMessage }
            .filter { msg ->
                msg.role == MessageRole.ASSISTANT && msg.voiceCallTranscriptCallId == task.spokenCallId &&
                    (msg.id in task.streamedMessageIds || msg.virtualScreenRunId == task.taskId)
            }
            .toList()

        val lastAssistant = ownedAssistants.lastOrNull()
        val extractedProse = lastAssistant?.parts.orEmpty()
            .drop(lastAssistant?.parts.orEmpty().indexOfLast { it is UIMessagePart.Tool } + 1)
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
            .let { stripAssistantBubbleSplitMarkers(it).trim() }

        val pendingTools = ownedAssistants.flatMap { message -> message.getTools().filter { it.isPending } }

        val visibleResult = lastAssistant?.takeUnless { it.isVoiceCallTranscript }?.mainChatScreenProjection(showPending = true)
        val deliveredMedia = ownedAssistants.flatMap { message ->
            message.getTools().filter { it.isVisibleMainChatMediaDelivery() }
        }
        val sends = ownedAssistants.flatMap { it.getTools() }.filter {
            it.toolName == "send_to_chat" && !it.isVisibleMainChatMediaDelivery()
        }
        // A previous success cannot acknowledge the last send if that write failed.
        val sentId = sends.lastOrNull()?.voiceChatMessageId()
        val sentToChat = sentId != null && conversation.currentMessages.any {
            it.id == sentId && !it.isVoiceCallTranscript && it.mainChatScreenProjection(showPending = true) != null
        }
        val producedVisibleReply = if (sends.isNotEmpty()) sentToChat else {
            deliveredMedia.isNotEmpty() || (visibleResult != null && (
                (extractedProse.isNotEmpty() && visibleResult.parts.any { it is UIMessagePart.Text }) ||
                    visibleResult.getTools().any { it.isPending }
                ))
        }

        val toolSummaryFallback = if (extractedProse.isBlank() && lastAssistant != null) {
            lastAssistant.parts
                .filterIsInstance<UIMessagePart.Tool>()
                .lastOrNull { it.output.isNotEmpty() }
                ?.let { tool ->
                    if (tool.toolName == "send_to_chat") return@let if (sentToChat) "已发到对话。" else "未能发到对话。"
                    val outText = tool.output
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString(" ") { it.text }
                        .trim()
                        .take(360)
                    if (outText.isNotEmpty()) "工具 ${tool.toolName} 返回：$outText" else ""
                }
                .orEmpty()
        } else {
            ""
        }
        val sentParts = deliveredMedia.filter { it.toolName == "send_to_chat" }.flatMap { it.output }
        val imageCount = sentParts.count { it is UIMessagePart.Image }
        val fileCount = sentParts.count { it is UIMessagePart.Document || it is UIMessagePart.Video || it is UIMessagePart.Audio }
        val sentSummary = when {
            imageCount > 0 && fileCount > 0 -> "已将 $imageCount 张图片和 $fileCount 个文件发送到对话中。"
            imageCount > 0 -> "已将 $imageCount 张图片发送到对话中。"
            fileCount > 0 -> "已将 $fileCount 个文件发送到对话中。"
            else -> ""
        }

        val waitingForApproval = task.status == LocalTaskStatus.COMPLETED && pendingTools.isNotEmpty()
        return when (if (waitingForApproval) LocalTaskStatus.PAUSED else task.status) {
            LocalTaskStatus.PAUSED -> {
                val toolDesc = pendingTools.firstOrNull()?.let {
                    describeToolActivityNaturally(it.toolName, it.input, isPendingApproval = false)
                } ?: "需要确认的操作"
                VoiceDelegationResult(
                    text = "主脑执行「$toolDesc」时已暂停，需要用户在手机屏幕上点击确认才能继续。请简短提醒用户看一眼屏幕并确认。",
                    producedVisibleTimelineReply = producedVisibleReply,
                    blockedOrFailed = true,
                    awaitingApproval = task.status == LocalTaskStatus.PAUSED && pendingTools.isNotEmpty(),
                )
            }
            LocalTaskStatus.FAILED -> {
                val detail = extractedProse.ifBlank { toolSummaryFallback }
                val message = if (detail.isNotBlank()) {
                    "主脑执行受阻或失败：$detail"
                } else {
                    "主脑执行该任务失败，未能完成操作。请简短如实告诉用户，不要说仍在处理。"
                }
                VoiceDelegationResult(
                    text = message,
                    producedVisibleTimelineReply = producedVisibleReply,
                    blockedOrFailed = true,
                )
            }
            LocalTaskStatus.CANCELLED,
            LocalTaskStatus.INTERRUPTED -> {
                VoiceDelegationResult(
                    text = "该后台任务已取消或中断，并未继续执行。请简短如实告知用户。",
                    producedVisibleTimelineReply = producedVisibleReply,
                    blockedOrFailed = true,
                )
            }
            else -> {
                val body = extractedProse.ifBlank { sentSummary }.ifBlank { toolSummaryFallback }
                    .ifBlank { "主脑已完成执行，但没有返回额外文字。" }
                VoiceDelegationResult(
                    text = body,
                    producedVisibleTimelineReply = producedVisibleReply,
                    blockedOrFailed = false,
                    hasMediaDelivery = deliveredMedia.isNotEmpty(),
                    hasImageDelivery = deliveredMedia.any { tool -> tool.output.any { it is UIMessagePart.Image } },
                )
            }
        }
    }

    /** A relay owns a new user anchor and can never be classified as a steer for another run. */
    internal suspend fun submitBotMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
    ): BotTaskDispatch = withContext(Dispatchers.Main.immediate) {
        require(!content.isEmptyInputMessage()) { "Task message cannot be empty" }
        check(settingsStore.settingsFlow.first { !it.init }.getCurrentChatModel() != null) {
            context.getString(app.amber.agent.R.string.chat_page_select_model_first)
        }
        conversationStore.ensureInitialized(conversationId)
        val session = conversationStore.session(conversationId)
        val durableOwner = runTerminalStore?.activeForConversation(conversationId.toString())
        val previousAnchor = synchronized(slotLock) {
            waitQueue.asReversed().asSequence().map { tasksById.getValue(it) }.firstOrNull {
                it.conversationId == conversationId && it.waitForUnmanagedTurn && !it.userNodePersisted.isCompleted
            }?.userNodePersisted
        }
        val waitForUnmanaged = previousAnchor != null || hasUnmanagedWork(session) ||
            (durableOwner != null && findTask(durableOwner.runId) == null)
        val node = UIMessage(role = MessageRole.USER, parts = userInputPreprocessor.process(content)).toMessageNode()
        // Legacy approvals resume at the tail. Appending a queued relay there before the
        // current dispatch releases it would make that approval resume at the wrong node.
        val persisted = if (waitForUnmanaged) {
            appScope.async(start = CoroutineStart.UNDISPATCHED) {
                session.withRefSuspend {
                    previousAnchor?.join()
                    combine(
                        session.generationJob, session.pendingUserMessages, session.state,
                        runTerminalStore?.observeActivity() ?: flowOf(emptyList()),
                    ) { _, _, _, runs ->
                        !hasUnmanagedWork(session) && runs.none {
                            it.conversationId == conversationId.toString() &&
                                !it.state.isTerminal && findTask(it.runId) == null
                        }
                    }.first { it }
                    appendUserNodeImmediately(conversationId, node).await()
                }
            }
        } else {
            appendUserNodeImmediately(conversationId, node)
        }
        val completion = CompletableDeferred<ChatTurnArtifact?>()
        val task = startManagedTask(
            conversationId, node, node.currentMessage.toText().lineSequence().first().take(48),
            persisted, botCompletion = completion, waitForUnmanagedTurn = waitForUnmanaged,
        )
        if (waitForUnmanaged) {
            persisted.invokeOnCompletion {
                appScope.launch {
                    launchReadyQueuedTasks()
                    refreshConversationSessionJob(conversationId)
                }
            }
        }
        BotTaskDispatch(queued = task.status == LocalTaskStatus.QUEUED, completion = completion)
    }

    private fun hasUnmanagedWork(session: ConversationSession): Boolean {
        val job = session.getJob()
        if (job != null && !job.isCompleted && job !== conversationMarkerJobs[session.id]) return true
        if (session.pendingUserMessages.value.isNotEmpty()) return true
        val tail = session.state.value.lastLocalDialogueNode()?.currentMessage ?: return false
        if (tail.getTools().none { it.isPending || !it.isExecuted }) return false
        return tasksById.values.none {
            it.conversationId == session.id && tail.id in it.streamedMessageIds &&
                (it.botCompletion != null || it.backgroundScreen)
        }
    }

    private fun appendUserNodeImmediately(
        conversationId: Uuid,
        userNode: MessageNode,
    ): CompletableDeferred<Unit> {
        ChatSendTransitionTracker.markSentUserMessage(
            conversationId = conversationId.toString(),
            messageId = userNode.currentMessage.id.toString(),
        )
        val session = conversationStore.session(conversationId)
        if (session.timelineLoadState.value.initialized) {
            conversationStore.updateConversationState(conversationId) { current ->
                if (current.messageNodes.any { it.id == userNode.id }) {
                    current
                } else {
                    current.copy(
                        messageNodes = current.messageNodes + userNode,
                        updateAt = Instant.now(),
                    )
                }
            }
        }
        val persisted = CompletableDeferred<Unit>()
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                persistUserNode(conversationId, userNode)
                persisted.complete(Unit)
            } catch (t: Throwable) {
                persisted.completeExceptionally(t)
            }
        }
        return persisted
    }

    /** The existing per-anchor kernel job keeps its run id, approvals and final writeback. */
    internal fun backgroundVirtualScreen(runId: String) {
        val task = findTask(runId) ?: return
        synchronized(slotLock) {
            if (task.backgroundScreen || !task.status.isActiveOrQueued) return
            task.backgroundScreen = true
        }
        refreshConversationSessionJob(task.conversationId)
        publishUiState()
    }

    internal fun otherActiveTaskAnchors(conversationId: Uuid, excludingTaskId: String): Set<Uuid> =
        tasksById.values.asSequence()
            .filter { task ->
                task.conversationId == conversationId &&
                    task.taskId != excludingTaskId &&
                    !task.status.isTerminal
            }
            .mapTo(HashSet()) { it.anchorUserNodeId }

    internal fun activeBackgroundScreenSummaries(
        conversationId: Uuid,
        excludingRunId: String? = null,
    ): List<BackgroundScreenStatusSummary> {
        val nowMs = clockMs()
        return tasksById.values
            .asSequence()
            .filter { task ->
                task.conversationId == conversationId &&
                    task.backgroundScreen &&
                    !task.cancelledByUser &&
                    task.status in setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.QUEUED, LocalTaskStatus.PAUSED) &&
                    (excludingRunId == null || (task.taskId != excludingRunId && task.runId != excludingRunId))
            }
            .sortedBy { it.createdOrder }
            .map { task ->
                val waitingApproval = task.status == LocalTaskStatus.PAUSED ||
                    task.phase == RunExecutionPhase.WAITING_APPROVAL
                val progress = sanitizeSingleLineStatusText(task.progressText)
                    ?: task.activeToolNaturalTitle?.takeIf { it.isNotBlank() }
                    ?: task.activeToolName?.let { describeToolActivityNaturally(it) }
                    ?: if (waitingApproval) "等待用户确认操作" else "后台执行中"
                BackgroundScreenStatusSummary(
                    taskId = task.taskId,
                    title = task.title,
                    status = task.status,
                    progressText = progress,
                    completedToolCount = task.completedToolCount,
                    waitingApproval = waitingApproval,
                    elapsedSeconds = ((nowMs - task.startedAtMs).coerceAtLeast(0L)) / 1000L,
                )
            }
            .toList()
    }

    internal fun pendingApprovalOwner(conversationId: Uuid, toolCallId: String): ManagedLocalTask? {
        val message = conversationStore.sessionOrNull(conversationId)?.state?.value?.currentMessages
            ?.singleOrNull { msg -> msg.getTools().any { it.toolCallId == toolCallId && it.isPending } } ?: return null
        val task = tasksById.values.singleOrNull {
            it.conversationId == conversationId && message.id in it.streamedMessageIds &&
                (!it.cancelledByUser || it.isVoiceTask)
        } ?: return null
        val ownsApproval = synchronized(slotLock) {
            task.taskId in pausedRelayOwners || hasQueuedRelayLocked(conversationId)
        }
        if (task.botCompletion != null || task.isVoiceTask || task.backgroundScreen || ownsApproval) return task
        val entry = message.getTools().firstOrNull { it.toolName in setOf("screen_open_app", "screen_run_goal") }
            ?: return null
        val mode = (entry.inputAsJson() as? kotlinx.serialization.json.JsonObject)
            ?.get("display_mode") as? kotlinx.serialization.json.JsonPrimitive
        return task.takeIf { mode?.content == "virtual" || (mode?.content != "physical" &&
            app.amber.core.automation.display.isPhoneUseVirtualDisplayEnabled(context)) }
    }

    internal fun relayRecoveryOwners(conversationId: Uuid): List<ManagedLocalTask> = synchronized(slotLock) {
        tasksById.values.filter { task ->
            task.conversationId == conversationId && !task.cancelledByUser &&
                (task.status == LocalTaskStatus.RUNNING || task.status == LocalTaskStatus.PAUSED) &&
                (task.botCompletion != null || task.taskId in pausedRelayOwners || hasQueuedRelayLocked(conversationId))
        }
    }

    /** Resume the settled activation at its own anchor after the matching decision. */
    internal suspend fun applyManagedDecision(
        task: ManagedLocalTask,
        expectedState: RunTerminalState = RunTerminalState.WAITING_USER,
        apply: suspend () -> ApprovalDecisionResult,
    ): Boolean = task.approvalMutex.withLock {
        task.executionJob?.join()
        if (task.cancelledByUser || task.status !in setOf(LocalTaskStatus.PAUSED, LocalTaskStatus.COMPLETED)) return false
        val priorId = task.runId ?: return false
        agentRunner.awaitRunSettled(AgentRunId(priorId))
        val durable = runTerminalStore?.get(priorId)
        if (durable != null && durable.state != expectedState) return false
        if (expectedState == RunTerminalState.OUTCOME_UNKNOWN && durable == null) return false
        val decision = apply()
        if (decision.applied && decision.shouldResume) {
            // A non-durable approval ends its kernel activation. Keep the same display owner,
            // but allocate a fresh kernel id instead of reviving a terminal activation.
            val priorActivationEnded = durable == null && agentRunner.observe(AgentRunId(priorId)).value.status.isTerminal
            val next = if (priorActivationEnded) Uuid.random().toString() else priorId
            val start = synchronized(slotLock) {
                if (task.cancelledByUser) return false
                task.settled = CompletableDeferred()
                task.resumingPause = task.status == LocalTaskStatus.PAUSED && next == priorId
                task.runId = next
                pausedRelayOwners.remove(task.taskId)
                runIdToTaskId[next] = task.taskId
                admitTaskLocked(task)
            }
            publishUiState()
            persistRecoverySnapshot()
            if (start) launchTaskExecution(task) else refreshConversationSessionJob(task.conversationId)
        }
        decision.applied
    }

    private fun resolvePrimaryActiveTask(
        conversationId: Uuid,
        selectedTargetTaskId: String?,
    ): ManagedLocalTask? {
        if (selectedTargetTaskId != null) {
            findTask(selectedTargetTaskId)
                ?.takeIf { it.conversationId == conversationId && it.status.isActiveOrQueued }
                ?.let { return it }
        }
        val active = tasksById.values.filter {
            it.conversationId == conversationId && it.status.isActiveOrQueued && !it.backgroundScreen && it.botCompletion == null
        }
        return active.filter { it.status == LocalTaskStatus.RUNNING }.maxByOrNull { it.createdOrder }
            ?: active.maxByOrNull { it.createdOrder }
    }

    private fun ManagedLocalTask.toRuntimeSnapshot(nowMs: Long): ActiveTaskRuntimeSnapshot {
        val elapsedSec = ((nowMs - startedAtMs).coerceAtLeast(0L)) / 1_000L
        return ActiveTaskRuntimeSnapshot(
            taskId = taskId,
            title = title,
            phase = phase,
            activeToolName = activeToolName,
            completedToolCount = completedToolCount,
            elapsedSeconds = elapsedSec,
            progressText = progressText,
            isQueued = status == LocalTaskStatus.QUEUED,
        )
    }

    private fun applyInterjectionDecision(
        conversationId: Uuid,
        userNode: MessageNode,
        title: String,
        userNodePersisted: CompletableDeferred<Unit>,
        primaryTask: ManagedLocalTask,
        decision: LiveInterjectionDecision,
    ) {
        val targetTask = decision.targetTaskId?.let(::findTask)
            ?.takeIf { it.conversationId == conversationId }
            ?: primaryTask
        when (decision.intent) {
            LiveInterjectionIntent.STATUS_REPLY -> {
                appScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { userNodePersisted.await() }
                    annotateUserNodeAsInterjection(
                        conversationId = conversationId,
                        userNodeId = userNode.id,
                        kind = "status_question",
                        targetTaskId = targetTask.taskId,
                    )
                    val replyText = decision.reply?.trim().orEmpty()
                    if (replyText.isNotEmpty()) {
                        appendEphemeralAssistantReply(
                            conversationId = conversationId,
                            afterNodeId = userNode.id,
                            text = replyText,
                            kind = "status_reply",
                            targetTaskId = targetTask.taskId,
                        )
                    }
                }
            }

            LiveInterjectionIntent.STEER_ACTIVE -> {
                val ackText = decision.reply?.trim().orEmpty()
                if (ackText.isNotEmpty()) {
                    appScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { userNodePersisted.await() }
                        appendEphemeralAssistantReply(
                            conversationId = conversationId,
                            afterNodeId = userNode.id,
                            text = ackText,
                            kind = "steer_ack",
                            targetTaskId = targetTask.taskId,
                        )
                    }
                }
                deliverSteerToTask(
                    conversationId = conversationId,
                    targetTask = targetTask,
                    userNode = userNode,
                    title = title,
                    userNodePersisted = userNodePersisted,
                )
            }

            LiveInterjectionIntent.INDEPENDENT_NEW_TASK -> {
                startManagedTask(
                    conversationId = conversationId,
                    userNode = userNode,
                    title = title,
                    userNodePersisted = userNodePersisted,
                )
            }

            LiveInterjectionIntent.STOP -> {
                appScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { userNodePersisted.await() }
                    annotateUserNodeAsInterjection(
                        conversationId = conversationId,
                        userNodeId = userNode.id,
                        kind = "stop_command",
                        targetTaskId = targetTask.taskId,
                    )
                    if (decision.stopAll) {
                        stopAllForConversation(conversationId)
                    } else {
                        stopTask(conversationId, targetTask.taskId)
                    }
                    val replyText = decision.reply?.trim().orEmpty()
                    if (replyText.isNotEmpty()) {
                        appendEphemeralAssistantReply(
                            conversationId = conversationId,
                            afterNodeId = userNode.id,
                            text = replyText,
                            kind = "stop_ack",
                            targetTaskId = targetTask.taskId,
                        )
                    }
                }
            }
        }
    }

    private fun deliverSteerToTask(
        conversationId: Uuid,
        targetTask: ManagedLocalTask,
        userNode: MessageNode,
        title: String,
        userNodePersisted: CompletableDeferred<Unit>,
    ) {
        val attachedToActiveTask: Boolean
        synchronized(slotLock) {
            if (targetTask.status.isActiveOrQueued && !targetTask.cancelledByUser) {
                val followupMessage = userNode.currentMessage
                val text = followupMessage.toText().trim()
                val submissionId = Uuid.random().toString()
                val followup = LocalTaskFollowup(
                    submissionId = submissionId,
                    conversationId = conversationId,
                    taskId = targetTask.taskId,
                    message = followupMessage,
                    text = text,
                    userNode = userNode,
                    userNodePersisted = userNodePersisted,
                    state = CloudInputDisposition.RECEIVED,
                )
                targetTask.followups.add(followup)
                targetTask.streamedMessageIds.add(followupMessage.id)
                val submission = CloudDialogueSubmission(
                    requestId = submissionId,
                    eventId = submissionId,
                    topicId = conversationId.toString(),
                    conversationId = conversationId.toString(),
                    kind = CloudSubmissionKind.FOLLOWUP,
                    text = text,
                    targetWorkItemId = targetTask.taskId,
                    workItemIds = listOf(targetTask.taskId),
                    state = CloudInputDisposition.RECEIVED,
                )
                submissionsById[submissionId] = submission
                submissionOrder.add(0, submissionId)
                selectedFollowupByConversation.remove(conversationId.toString())
                attachedToActiveTask = true
            } else {
                attachedToActiveTask = false
            }
        }

        if (attachedToActiveTask) {
            publishUiState()
            targetTask.steerSignalFlow.tryEmit(Unit)
            val appendedText = userNode.currentMessage.toText().trim()
                .ifEmpty {
                    if (userNode.currentMessage.parts.any { it !is UIMessagePart.Text }) "发送了新附件" else ""
                }
            triggerAppendedLivingStatus(
                task = targetTask,
                latestUserMessage = appendedText,
                excludeMessageId = userNode.currentMessage.id,
            )
        } else {
            // Terminal-boundary handoff: target task already completed while triage was in flight.
            // Seamlessly launch a continuation turn anchored on the already-visible user node.
            startManagedTask(
                conversationId = conversationId,
                userNode = userNode,
                title = title,
                userNodePersisted = userNodePersisted,
            )
        }
    }

    private suspend fun annotateUserNodeAsInterjection(
        conversationId: Uuid,
        userNodeId: Uuid,
        kind: String,
        targetTaskId: String,
    ) {
        val mutex = appendMutexes.computeIfAbsent(conversationId) { Mutex() }
        mutex.withLock {
            conversationStore.ensureInitialized(conversationId)
            var updatedConversation: Conversation? = null
            conversationStore.updateConversationState(conversationId) { current ->
                val idx = current.messageNodes.indexOfFirst { it.id == userNodeId }
                if (idx < 0) return@updateConversationState current
                val node = current.messageNodes[idx]
                val msg = node.currentMessage
                val marker = UIMessageAnnotation.LiveInterjection(kind = kind, targetTaskId = targetTaskId)
                if (msg.annotations.any { it == marker }) return@updateConversationState current
                val updatedMsg = msg.copy(annotations = msg.annotations + marker)
                val updatedNode = node.copy(
                    messages = node.messages.map { if (it.id == msg.id) updatedMsg else it },
                )
                val nextNodes = current.messageNodes.toMutableList().apply { set(idx, updatedNode) }
                current.copy(messageNodes = nextNodes, updateAt = Instant.now()).also {
                    updatedConversation = it
                }
            }
            updatedConversation?.let {
                conversationStore.persistConversationWindow(conversationId, it, indexFts = false)
            }
        }
    }

    private suspend fun appendEphemeralAssistantReply(
        conversationId: Uuid,
        afterNodeId: Uuid,
        text: String,
        kind: String,
        targetTaskId: String,
    ) {
        val mutex = appendMutexes.computeIfAbsent(conversationId) { Mutex() }
        mutex.withLock {
            conversationStore.ensureInitialized(conversationId)
            val now = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
            val replyMessage = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(text)),
                annotations = listOf(
                    UIMessageAnnotation.LiveInterjection(kind = kind, targetTaskId = targetTaskId),
                ),
                finishedAt = now,
            )
            val replyNode = replyMessage.toMessageNode()
            var updatedConversation: Conversation? = null
            conversationStore.updateConversationState(conversationId) { current ->
                val anchorIdx = current.messageNodes.indexOfFirst { it.id == afterNodeId }
                val nextNodes = current.messageNodes.toMutableList().apply {
                    if (anchorIdx >= 0) {
                        add(anchorIdx + 1, replyNode)
                    } else {
                        add(replyNode)
                    }
                }
                current.copy(messageNodes = nextNodes, updateAt = Instant.now()).also {
                    updatedConversation = it
                }
            }
            updatedConversation?.let {
                conversationStore.persistConversationWindow(conversationId, it, indexFts = true)
            }
        }
    }

    private fun startManagedTask(
        conversationId: Uuid,
        userNode: MessageNode,
        title: String,
        userNodePersisted: Deferred<Unit>,
        isVirtualScreenHandoff: Boolean = false,
        handoffSourceTaskId: String? = null,
        botCompletion: CompletableDeferred<ChatTurnArtifact?>? = null,
        waitForUnmanagedTurn: Boolean = false,
        isVoiceTask: Boolean = false,
    ): ManagedLocalTask {
        val taskId = Uuid.random().toString()
        val task = ManagedLocalTask(
            taskId = taskId,
            conversationId = conversationId,
            anchorUserNode = userNode,
            title = title,
            createdOrder = orderCounter.incrementAndGet(),
            startedAtMs = clockMs(),
            userNodePersisted = userNodePersisted,
            botCompletion = botCompletion,
            waitForUnmanagedTurn = waitForUnmanagedTurn,
            isVirtualScreenHandoff = isVirtualScreenHandoff,
            handoffSourceTaskId = handoffSourceTaskId,
            isVoiceTask = isVoiceTask,
        )
        task.streamedMessageIds.add(userNode.currentMessage.id)
        task.runId = taskId
        tasksById[taskId] = task
        nodeIdToTaskId[userNode.id] = taskId
        runIdToTaskId[taskId] = taskId

        val startImmediately = synchronized(slotLock) { admitTaskLocked(task) }
        if (isVirtualScreenHandoff && task.status == LocalTaskStatus.RUNNING) {
            task.progressText = "正在整理后台结果"
        }

        persistRecoverySnapshot()
        publishUiState()

        if (startImmediately) {
            launchTaskExecution(task)
        } else {
            refreshConversationSessionJob(conversationId)
        }
        return task
    }

    private fun admitTaskLocked(task: ManagedLocalTask): Boolean {
        if (canStartTaskLocked(task)) {
            markRunningLocked(task)
            return true
        }
        waitQueue.addLast(task.taskId)
        task.status = LocalTaskStatus.QUEUED
        task.progressText = "等待空闲执行槽位…"
        return false
    }

    private fun hasQueuedRelayLocked(conversationId: Uuid): Boolean =
        waitQueue.any { id ->
            val queued = tasksById.getValue(id)
            queued.conversationId == conversationId && queued.botCompletion != null
        }

    private fun canStartTaskLocked(task: ManagedLocalTask): Boolean {
        if (runningTaskIds.size >= maxConcurrentTasks) return false
        if (task.waitForUnmanagedTurn && !task.userNodePersisted.isCompleted) return false
        // Keep regular independent chat turns concurrent. Relays wait for their target's
        // current owner (including an approval pause), without blocking another conversation.
        fun conflicts(other: ManagedLocalTask) =
            other !== task && other.conversationId == task.conversationId &&
                (task.botCompletion != null || other.botCompletion != null)
        return runningTaskIds.none { conflicts(tasksById.getValue(it)) } &&
            pausedRelayOwners.none { conflicts(tasksById.getValue(it)) } &&
            waitQueue.none { id ->
                val queued = tasksById.getValue(id)
                queued.createdOrder < task.createdOrder && conflicts(queued)
            }
    }

    private fun markRunningLocked(task: ManagedLocalTask) {
        runningTaskIds.add(task.taskId)
        task.status = LocalTaskStatus.RUNNING
        task.progressText = "正在思考…"
    }

    fun submitFollowup(
        conversationId: Uuid,
        targetTaskIdOrRunId: String,
        content: List<UIMessagePart>,
        voiceSteer: Boolean = false,
    ): Boolean {
        if (content.isEmptyInputMessage()) return false
        val task = findTask(targetTaskIdOrRunId)
            ?.takeIf { it.conversationId == conversationId && it.status.isActiveOrQueued }
            ?: return false

        val processed = userInputPreprocessor.process(content)
        val followupMessage = UIMessage(
            role = MessageRole.USER,
            parts = processed,
            annotations = when {
                !voiceSteer -> emptyList()
                task.spokenCallId != null -> listOf(UIMessageAnnotation.VoiceCallTranscript(task.spokenCallId))
                else -> listOf(UIMessageAnnotation.VoiceDelegation("steer_${Uuid.random()}"))
            },
        )
        val text = followupMessage.toText().trim()
        val submissionId = Uuid.random().toString()
        val followup = LocalTaskFollowup(
            submissionId = submissionId,
            conversationId = conversationId,
            taskId = task.taskId,
            message = followupMessage,
            text = text,
            state = CloudInputDisposition.RECEIVED,
        )
        val attached = synchronized(slotLock) {
            if (task.status.isActiveOrQueued && !task.cancelledByUser) {
                task.followups.add(followup)
                val submission = CloudDialogueSubmission(
                    requestId = submissionId,
                    eventId = submissionId,
                    topicId = conversationId.toString(),
                    conversationId = conversationId.toString(),
                    kind = CloudSubmissionKind.FOLLOWUP,
                    text = text,
                    targetWorkItemId = task.taskId,
                    workItemIds = listOf(task.taskId),
                    state = CloudInputDisposition.RECEIVED,
                )
                submissionsById[submissionId] = submission
                submissionOrder.add(0, submissionId)
                selectedFollowupByConversation.remove(conversationId.toString())
                true
            } else {
                false
            }
        }
        if (!attached) return false
        publishUiState()
        task.steerSignalFlow.tryEmit(Unit)
        val appendedText = text.ifEmpty {
            if (processed.any { it !is UIMessagePart.Text }) "发送了新附件" else ""
        }
        triggerAppendedLivingStatus(
            task = task,
            latestUserMessage = appendedText,
            excludeMessageId = followupMessage.id,
        )
        return true
    }

    fun selectFollowupTarget(conversationId: Uuid, taskId: String?) {
        val convKey = conversationId.toString()
        if (taskId == null) {
            selectedFollowupByConversation.remove(convKey)
        } else {
            selectedFollowupByConversation[convKey] = taskId
        }
        publishUiState(activeConversationId = convKey)
    }

    fun selectFollowupTarget(taskId: String?) {
        val currentConv = _uiState.value.activeConversationId
        if (taskId == null) {
            if (currentConv != null) {
                selectedFollowupByConversation.remove(currentConv)
            } else {
                selectedFollowupByConversation.clear()
            }
        } else {
            val task = findTask(taskId)
            val convKey = task?.conversationId?.toString() ?: currentConv
            if (convKey != null) {
                selectedFollowupByConversation[convKey] = task?.taskId ?: taskId
            }
        }
        publishUiState(activeConversationId = currentConv)
    }

    fun resolvedFollowupTarget(conversationId: Uuid): CloudTaskSession? {
        val convKey = conversationId.toString()
        val selectedId = selectedFollowupByConversation[convKey] ?: return null
        val task = findTask(selectedId)
        if (task == null || task.conversationId != conversationId || !task.status.isActiveOrQueued) {
            selectedFollowupByConversation.remove(convKey)
            return null
        }
        return task.toCloudTaskSession()
    }

    internal fun bindRunToAnchorNode(anchorNodeId: Uuid?, runId: String): ManagedLocalTask? {
        val taskId = anchorNodeId?.let { nodeIdToTaskId[it] } ?: runIdToTaskId[runId] ?: return null
        val task = tasksById[taskId] ?: return null
        task.runId = runId
        runIdToTaskId[runId] = taskId
        persistRecoverySnapshot()
        return task
    }

    internal fun findTaskForRun(runId: String?, anchorNodeId: Uuid? = null): ManagedLocalTask? {
        if (runId != null) {
            runIdToTaskId[runId]?.let { tasksById[it] }?.let { return it }
            tasksById[runId]?.let { return it }
        }
        if (anchorNodeId != null) {
            nodeIdToTaskId[anchorNodeId]?.let { tasksById[it] }?.let { return it }
        }
        return null
    }

    internal fun processingStatusForRun(runId: String, anchorNodeId: Uuid?): MutableStateFlow<String?>? =
        findTaskForRun(runId, anchorNodeId)?.processingStatus

    internal fun interjectionControllerForRun(
        runId: String?,
        anchorNodeId: Uuid? = null,
    ): RunInterjectionController? {
        val task = findTaskForRun(runId, anchorNodeId) ?: return null
        return object : RunInterjectionController {
            override fun hasPendingSteer(): Boolean =
                task.followups.any { it.state == CloudInputDisposition.RECEIVED }

            override val steerSignal: Flow<Unit> = task.steerSignalFlow.asSharedFlow()

            override suspend fun consumePendingSteer(): List<UIMessage> =
                consumeFollowupsForRun(runId ?: task.runId ?: task.taskId, anchorNodeId ?: task.anchorUserNodeId)

            override fun onPhaseChanged(
                phase: RunExecutionPhase,
                activeToolName: String?,
                completedToolCount: Int,
            ) {
                val previousToolName = task.activeToolName
                val previousLivingStatus = task.livingStatus.currentText?.takeIf { canDisplayLivingStatus(task) }
                task.phase = phase
                task.activeToolName = activeToolName
                if (phase != RunExecutionPhase.EXECUTING_TOOLS || activeToolName != previousToolName) {
                    task.activeToolNaturalTitle = null
                }
                task.completedToolCount = completedToolCount
                task.livingStatus.onPhaseChanged(phase)
                if (task.status == LocalTaskStatus.RUNNING) {
                    val derived = when (phase) {
                        RunExecutionPhase.EXECUTING_TOOLS ->
                            task.activeToolNaturalTitle?.takeIf { it.isNotBlank() }
                                ?: activeToolName?.let { describeToolActivityNaturally(it) }
                                ?: previousLivingStatus
                                ?: sanitizeSingleLineStatusText(task.progressText)
                                ?: "正在帮你处理中"
                        RunExecutionPhase.WAITING_APPROVAL -> "等你确认一下…"
                        RunExecutionPhase.THINKING ->
                            sanitizeSingleLineStatusText(task.processingStatus.value)
                                ?: task.livingStatus.currentText?.takeIf { canDisplayLivingStatus(task) }
                                ?: "正在思考…"
                    }
                    if (!derived.isNullOrBlank() && derived != task.progressText) {
                        task.progressText = derived
                        publishUiState()
                    }
                }
            }
        }
    }

    internal fun consumeFollowupsForRun(runId: String, anchorNodeId: Uuid? = null): List<UIMessage> {
        val task = findTaskForRun(runId, anchorNodeId) ?: return emptyList()
        val consumed = mutableListOf<UIMessage>()
        synchronized(slotLock) {
            for (followup in task.followups) {
                if (followup.state == CloudInputDisposition.RECEIVED) {
                    followup.state = CloudInputDisposition.CONSUMED
                    task.streamedMessageIds.add(followup.message.id)
                    submissionsById.computeIfPresent(followup.submissionId) { _, existing ->
                        existing.copy(state = CloudInputDisposition.CONSUMED)
                    }
                    consumed += followup.message
                }
            }
        }
        if (consumed.isNotEmpty()) {
            publishUiState()
        }
        return consumed
    }

    internal fun onStreamingMessages(
        runId: String,
        anchorNodeId: Uuid?,
        messages: List<UIMessage>,
    ) {
        val task = findTaskForRun(runId, anchorNodeId) ?: return
        val anchorIdx = messages.indexOfFirst { it.id == task.anchorUserNode.currentMessage.id }
        val ownedSlice = if (anchorIdx >= 0) messages.subList(anchorIdx, messages.size) else messages
        ownedSlice.forEach { task.streamedMessageIds.add(it.id) }

        val lastAssistant = ownedSlice.lastOrNull { it.role == MessageRole.ASSISTANT }
        if (lastAssistant != null) {
            val activeUnexecutedTool = lastAssistant.parts
                .filterIsInstance<UIMessagePart.Tool>()
                .lastOrNull { !it.isExecuted }
            if (activeUnexecutedTool != null) {
                task.activeToolName = activeUnexecutedTool.toolName
                task.activeToolNaturalTitle = if (activeUnexecutedTool.isPending) {
                    "等你确认一下…"
                } else {
                    describeToolActivityNaturally(
                        toolName = activeUnexecutedTool.toolName,
                        rawInputJson = activeUnexecutedTool.input,
                        isPendingApproval = false,
                    )
                }
            } else {
                task.activeToolNaturalTitle = null
            }
            task.livingStatus.onStreamingAssistantMessage(lastAssistant)
            if (task.processingStatus.value.isNullOrBlank()) {
                val singleLine = deriveSingleLineProgress(lastAssistant)
                val resolved = if (activeUnexecutedTool != null) {
                    singleLine
                } else {
                    task.livingStatus.currentText?.takeIf { canDisplayLivingStatus(task) } ?: singleLine
                }
                if (!resolved.isNullOrBlank() && resolved != task.progressText) {
                    task.progressText = resolved
                    publishUiState()
                }
            }
        }
    }

    fun updateTaskProgress(taskIdOrRunId: String, progressText: String) {
        val task = findTask(taskIdOrRunId) ?: return
        val singleLine = sanitizeSingleLineStatusText(progressText) ?: return
        task.progressText = singleLine.take(72)
        publishUiState()
    }

    private fun ManagedLocalTask.canStop(): Boolean =
        status.isActiveOrQueued || ((botCompletion != null || isVoiceTask) && status == LocalTaskStatus.PAUSED)

    internal fun isBusyForBotDispatch(conversationId: Uuid): Boolean =
        tasksById.values.any { it.conversationId == conversationId && it.canStop() }

    fun hasActiveOrQueuedTasks(conversationId: Uuid, excludingRunId: String? = null): Boolean {
        val excludedTaskId = excludingRunId?.let { runIdToTaskId[it] ?: it }
        return tasksById.values.any { task ->
            task.conversationId == conversationId &&
                task.status.isActiveOrQueued &&
                task.taskId != excludedTaskId &&
                task.runId != excludingRunId
        }
    }

    suspend fun stopTask(conversationId: Uuid, taskIdOrRunId: String? = null): Boolean = withContext(NonCancellable) {
        val target = if (taskIdOrRunId != null) {
            findTask(taskIdOrRunId)?.takeIf { it.conversationId == conversationId }
        } else {
            val selectedId = selectedFollowupByConversation[conversationId.toString()]
            val selectedTask = selectedId?.let(::findTask)
                ?.takeIf { it.conversationId == conversationId && it.canStop() }
            selectedTask?.takeUnless { it.backgroundScreen } ?: tasksById.values
                .filter { it.conversationId == conversationId && it.canStop() && !it.backgroundScreen }
                .maxByOrNull { it.createdOrder }
        } ?: return@withContext false

        stopSpecificTask(target)
        true
    }

    suspend fun stopAllForConversation(conversationId: Uuid) = withContext(NonCancellable) {
        val active = tasksById.values
            .filter { it.conversationId == conversationId && it.canStop() }
            .sortedByDescending { it.createdOrder }
        for (task in active) {
            stopSpecificTask(task)
        }
    }

    private suspend fun stopSpecificTask(task: ManagedLocalTask) {
        val wasQueuedOnly: Boolean
        synchronized(slotLock) {
            if (!task.status.isActiveOrQueued && task.status != LocalTaskStatus.PAUSED) return
            task.cancelledByUser = true
            task.livingStatus.clear()
            wasQueuedOnly = waitQueue.remove(task.taskId)
            pausedRelayOwners.remove(task.taskId)
            task.status = LocalTaskStatus.CANCELLED
            task.progressText = "已停止"
        }
        cancelUnconsumedFollowups(task)
        if (selectedFollowupByConversation[task.conversationId.toString()] == task.taskId) {
            selectedFollowupByConversation.remove(task.conversationId.toString())
        }
        if (task.status.isTerminal) {
            synchronized(slotLock) { pruneExcessTerminalTasksLocked(excludeTaskId = task.taskId) }
        }
        persistRecoverySnapshot()
        publishUiState()

        task.botCompletion?.complete(null)
        if (wasQueuedOnly) {
            if (task.waitForUnmanagedTurn) task.userNodePersisted.cancel()
            task.executionJob?.cancel()
            task.userNodePersisted.join()
            settleTaskMessagesInConversation(task, reason = "user_cancelled")
            finishConversationKeepAliveIfIdle(task.conversationId)
            refreshConversationSessionJob(task.conversationId)
            task.settled.complete(Unit)
            val pruned = synchronized(slotLock) { pruneExcessTerminalTasksLocked(excludeTaskId = task.taskId) }
            if (pruned) publishUiState()
            launchReadyQueuedTasks()
            return
        }

        val runId = task.runId
        if (runId != null) {
            runCatching {
                runOwnershipRegistry?.cancel(
                    runId = runId,
                    conversationId = task.conversationId.toString(),
                )
            }
            if (task.botCompletion != null || task.isVoiceTask) {
                runTerminalStore?.cancelWaitingUser(runId, task.conversationId.toString())
            }
            runCatching { agentRunner.cancel(AgentRunId(runId)) }
            runCatching { agentRunner.awaitRunSettled(AgentRunId(runId)) }
        }
        task.executionJob?.cancel()
        runCatching { task.executionJob?.join() }
        app.amber.feature.tools.SharedScreenDisplays.finish(task.taskId, "run_cancelled")
        task.runId?.takeIf { it != task.taskId }?.let { activeRunId ->
            app.amber.feature.tools.SharedScreenDisplays.finish(activeRunId, "run_cancelled")
        }
        settleTaskMessagesInConversation(task, reason = "user_cancelled")
        finishConversationKeepAliveIfIdle(task.conversationId)
        refreshConversationSessionJob(task.conversationId)
        task.settled.complete(Unit)

        val pruned = synchronized(slotLock) {
            runningTaskIds.remove(task.taskId)
            pruneExcessTerminalTasksLocked(excludeTaskId = task.taskId)
        }
        if (pruned) publishUiState()
        launchReadyQueuedTasks()
    }

    private fun launchTaskExecution(task: ManagedLocalTask) {
        val statusCollectorJob = appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var hadEngineStatus = false
            task.processingStatus.collect { statusText ->
                if (!statusText.isNullOrBlank() && task.status == LocalTaskStatus.RUNNING) {
                    hadEngineStatus = true
                    task.progressText = statusText.lineSequence().firstOrNull()?.trim()?.take(72)
                    publishUiState()
                } else if (statusText.isNullOrBlank() && hadEngineStatus && task.status == LocalTaskStatus.RUNNING) {
                    hadEngineStatus = false
                    if (task.phase == RunExecutionPhase.THINKING) {
                        val fallback = task.livingStatus.currentText?.takeIf { canDisplayLivingStatus(task) }
                            ?: "正在思考…"
                        if (fallback != task.progressText) {
                            task.progressText = fallback
                            publishUiState()
                        }
                    }
                }
            }
        }
        if (!task.isVirtualScreenHandoff) {
            triggerInitialLivingStatus(task)
        }
        val job = appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var terminalStatus = LocalTaskStatus.COMPLETED
            var completedArtifact: ChatTurnArtifact? = null
            conversationStore.addConversationReference(task.conversationId)
            try {
                task.userNodePersisted.await()
                if (task.cancelledByUser || task.status == LocalTaskStatus.CANCELLED) {
                    terminalStatus = LocalTaskStatus.CANCELLED
                    return@launch
                }
                val maxSteps = settingsStore.settingsFlow.value.agentRuntime.maxToolLoopSteps.coerceIn(
                    app.amber.core.settings.MIN_AGENT_TOOL_LOOP_STEPS,
                    app.amber.core.settings.MAX_AGENT_TOOL_LOOP_STEPS,
                )
                val input = ChatTurnInput(
                    conversationId = ConversationId(task.conversationId.toString()),
                    messageNodeId = MessageNodeId(task.anchorUserNodeId.toString()),
                    assistantId = AssistantId(AMBER_AGENT_ID.toString()),
                    userMessageText = task.anchorUserNode.currentMessage.toText(),
                    maxToolIterations = maxSteps,
                )
                val requested = AgentRunId(task.runId ?: task.taskId)
                val previousPause = if (task.resumingPause) agentRunner.observe(requested).value else null
                task.resumingPause = false
                val handle = agentRunner.launch(
                    ChatTurnDescriptor.ID,
                    input,
                    requestedRunId = requested,
                ).getOrThrow()
                bindRunToAnchorNode(task.anchorUserNodeId, handle.runId.value)
                val snapshots = agentRunner.observe(handle.runId)
                val endSnapshot = awaitChatRunDispatchEnd(snapshots, previousPause)
                if (endSnapshot.status.isTerminal) {
                    agentRunner.awaitRunSettled(handle.runId)
                }
                val artifact = (endSnapshot.artifact as? ChatTurnArtifact)?.takeIf {
                    endSnapshot.status == RunStatus.COMPLETED && it.producedInNode == input.messageNodeId &&
                        task.streamedMessageIds.any { ownedId -> ownedId.toString() == it.assistantMessageId }
                }
                val awaitingApproval = (task.botCompletion != null || task.isVoiceTask) &&
                    artifact != null &&
                    conversationStore.getConversationFlow(task.conversationId).value.currentMessages.any { message ->
                        message.id.toString() == artifact.assistantMessageId && message.getTools().any { it.isPending }
                    }
                completedArtifact = artifact
                terminalStatus = when {
                    task.cancelledByUser || endSnapshot.status == RunStatus.CANCELLED ->
                        LocalTaskStatus.CANCELLED
                    endSnapshot.status == RunStatus.INTERRUPTED ->
                        LocalTaskStatus.INTERRUPTED
                    endSnapshot.status == RunStatus.FAILED ->
                        LocalTaskStatus.FAILED
                    endSnapshot.status.isPause || awaitingApproval ->
                        LocalTaskStatus.PAUSED
                    else ->
                        LocalTaskStatus.COMPLETED
                }
            } catch (cancelled: CancellationException) {
                terminalStatus = LocalTaskStatus.CANCELLED
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Task ${task.taskId} failed", error)
                terminalStatus = LocalTaskStatus.FAILED
            } finally {
                withContext(NonCancellable) {
                    statusCollectorJob.cancel()
                    try {
                        onTaskExecutionFinished(task, terminalStatus, completedArtifact)
                    } finally {
                        conversationStore.removeConversationReference(task.conversationId)
                    }
                }
            }
        }
        task.executionJob = job
        refreshConversationSessionJob(task.conversationId)
    }

    private suspend fun onTaskExecutionFinished(
        task: ManagedLocalTask,
        finalStatus: LocalTaskStatus,
        completedArtifact: ChatTurnArtifact?,
    ) {
        task.livingStatus.clear()
        var unconsumedFollowupsAtTerminal: List<LocalTaskFollowup> = emptyList()
        synchronized(slotLock) {
            if (task.status != LocalTaskStatus.CANCELLED) {
                task.status = finalStatus
            }
            runningTaskIds.remove(task.taskId)
            if (task.status == LocalTaskStatus.PAUSED &&
                (task.botCompletion != null || hasQueuedRelayLocked(task.conversationId))
            ) {
                pausedRelayOwners.add(task.taskId)
            }
            // Terminal-boundary guard: if a live steer interjection arrived after the kernel's
            // last check but before this task transitioned to its terminal state, claim it
            // atomically here so we launch a seamless continuation instead of dropping it.
            if (!task.cancelledByUser &&
                task.status != LocalTaskStatus.CANCELLED &&
                task.status != LocalTaskStatus.PAUSED
            ) {
                val pending = task.followups.filter { it.state == CloudInputDisposition.RECEIVED }
                if (pending.isNotEmpty()) {
                    for (followup in pending) {
                        followup.state = CloudInputDisposition.CONSUMED
                        submissionsById.computeIfPresent(followup.submissionId) { _, existing ->
                            existing.copy(state = CloudInputDisposition.CONSUMED)
                        }
                    }
                    unconsumedFollowupsAtTerminal = pending
                }
            }
        }
        if (task.status == LocalTaskStatus.CANCELLED || task.status == LocalTaskStatus.FAILED || task.status == LocalTaskStatus.INTERRUPTED) {
            cancelUnconsumedFollowups(task)
        }
        if (selectedFollowupByConversation[task.conversationId.toString()] == task.taskId) {
            selectedFollowupByConversation.remove(task.conversationId.toString())
        }
        if (task.status.isTerminal) {
            if (task.status == LocalTaskStatus.CANCELLED) {
                val finishReason = "task_${task.status.name.lowercase()}"
                app.amber.feature.tools.SharedScreenDisplays.finish(task.taskId, finishReason)
                task.runId?.takeIf { it != task.taskId }?.let { activeRunId ->
                    app.amber.feature.tools.SharedScreenDisplays.finish(activeRunId, finishReason)
                }
            } else {
                // Keep virtual display alive past task completion until user stop, 5 min idle, or app exit.
                app.amber.feature.tools.SharedScreenDisplays.onTurnFinished(task.taskId)
                task.runId?.takeIf { it != task.taskId }?.let { activeRunId ->
                    app.amber.feature.tools.SharedScreenDisplays.onTurnFinished(activeRunId)
                }
            }
            synchronized(slotLock) { pruneExcessTerminalTasksLocked(excludeTaskId = task.taskId) }
        }
        persistRecoverySnapshot()
        publishUiState()
        finishConversationKeepAliveIfIdle(task.conversationId)
        refreshConversationSessionJob(task.conversationId)
        task.settled.complete(Unit)

        if (task.status != LocalTaskStatus.PAUSED) {
            task.botCompletion?.complete(completedArtifact.takeIf { task.status == LocalTaskStatus.COMPLETED })
        }
        launchReadyQueuedTasks()

        if (unconsumedFollowupsAtTerminal.isNotEmpty()) {
            launchContinuationForTerminalFollowups(
                conversationId = task.conversationId,
                followups = unconsumedFollowupsAtTerminal,
            )
            return
        }

        if (task.isVirtualScreenHandoff && task.handoffSourceTaskId != null) {
            restoreBuriedVirtualScreenResultIfHandoffEmpty(task, task.handoffSourceTaskId)
            return
        }

        if (task.backgroundScreen &&
            !task.cancelledByUser &&
            !task.isVirtualScreenHandoff &&
            (task.status == LocalTaskStatus.COMPLETED || task.status == LocalTaskStatus.FAILED)
        ) {
            maybeHandoffVirtualScreenResult(task)
        }
    }

    private suspend fun restoreBuriedVirtualScreenResultIfHandoffEmpty(
        handoffTask: ManagedLocalTask,
        sourceTaskId: String,
    ) {
        val conversation = conversationStore.getConversationFlow(handoffTask.conversationId).value
        val handoffProducedReply = handoffTask.status == LocalTaskStatus.COMPLETED &&
            conversation.currentMessages.any { msg ->
                msg.id in handoffTask.streamedMessageIds &&
                    msg.role == MessageRole.ASSISTANT &&
                    msg.toText().isNotBlank()
            }
        if (handoffProducedReply) return
        conversationStore.updateConversationState(handoffTask.conversationId) { current ->
            val targetId = current.messageNodes
                .lastOrNull { it.currentMessage.virtualScreenRunId == sourceTaskId && it.currentMessage.role == MessageRole.ASSISTANT }
                ?.currentMessage?.id ?: return@updateConversationState current
            current.copy(
                messageNodes = current.messageNodes.map { node ->
                    if (node.currentMessage.id != targetId) node
                    else node.copy(messages = node.messages.map {
                        if (it.id == targetId) it.copy(virtualScreenResult = true) else it
                    })
                },
            )
        }
    }

    private suspend fun maybeHandoffVirtualScreenResult(task: ManagedLocalTask) {
        val conversation = conversationStore.getConversationFlow(task.conversationId).value
        val nodes = conversation.messageNodes
        val anchorIdx = nodes.indexOfFirst { it.id == task.anchorUserNodeId }
        val hasInterleavedConversation = anchorIdx >= 0 && nodes.drop(anchorIdx + 1).any { node ->
            val msg = node.currentMessage
            msg.id !in task.streamedMessageIds &&
                msg.virtualScreenRunId != task.taskId &&
                !msg.isEphemeralInterjectionMessage &&
                !msg.isVirtualScreenHandoffTrigger &&
                !msg.isVoiceDelegationTrigger
        }
        val rawResultText = nodes
            .asReversed()
            .firstOrNull { node ->
                val msg = node.currentMessage
                msg.role == MessageRole.ASSISTANT &&
                    (msg.virtualScreenRunId == task.taskId || msg.id in task.streamedMessageIds)
            }
            ?.currentMessage
            ?.let { msg ->
                val afterTools = msg.parts.drop(msg.parts.indexOfLast { it is UIMessagePart.Tool } + 1)
                    .filterNot { it is UIMessagePart.Reasoning }
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                    .trim()
                afterTools.ifBlank { msg.toText().trim() }
            }
            .orEmpty()
        val failedWithoutReply = task.status == LocalTaskStatus.FAILED && rawResultText.isBlank()
        if (!hasInterleavedConversation && !failedWithoutReply) {
            return
        }

        // The voice task already owns both the visible receipt and its speech delivery.
        if (task.isVoiceTask && task.status == LocalTaskStatus.COMPLETED && rawResultText.isNotBlank()) {
            val callId = "voice_${task.anchorUserNode.currentMessage.id}"
            if (nodes.any { node ->
                    node.currentMessage.id in task.streamedMessageIds &&
                        node.currentMessage.getTools().any { it.toolCallId == callId }
                }) return
        }

        if (hasInterleavedConversation && task.status == LocalTaskStatus.COMPLETED) {
            // Suppress the buried anchor-position duplicate so the main agent's synthesized
            // report lands cleanly at the bottom in chronological order.
            conversationStore.updateConversationState(task.conversationId) { current ->
                var changed = false
                val updated = current.messageNodes.map { node ->
                    val msg = node.currentMessage
                    if (msg.virtualScreenRunId == task.taskId && msg.virtualScreenResult) {
                        changed = true
                        node.copy(messages = node.messages.map {
                            if (it.id == msg.id) it.copy(virtualScreenResult = false) else it
                        })
                    } else {
                        node
                    }
                }
                if (changed) current.copy(messageNodes = updated) else current
            }
        }

        val outcome = if (task.status == LocalTaskStatus.FAILED) "failed" else "completed"
        val boundedSummary = rawResultText.take(VIRTUAL_SCREEN_HANDOFF_SUMMARY_MAX_CHARS)
        val prompt = buildVirtualScreenHandoffPrompt(
            title = task.title,
            outcome = outcome,
            resultSummary = boundedSummary,
        )
        val handoffMessage = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(prompt)),
            annotations = listOf(
                UIMessageAnnotation.VirtualScreenHandoff(
                    sourceRunId = task.taskId,
                    title = task.title,
                    outcome = outcome,
                ),
            ),
        )
        val handoffNode = handoffMessage.toMessageNode()
        val handoffTitle = "汇报：${task.title}".take(48)

        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            awaitForegroundTasksSettled(task.conversationId)
            val persisted = appendUserNodeImmediately(task.conversationId, handoffNode)
            startManagedTask(
                conversationId = task.conversationId,
                userNode = handoffNode,
                title = handoffTitle,
                userNodePersisted = persisted,
                isVirtualScreenHandoff = true,
                handoffSourceTaskId = task.taskId,
            )
        }
    }

    private suspend fun awaitForegroundTasksSettled(conversationId: Uuid) {
        while (true) {
            val activeForeground = tasksById.values.filter { other ->
                other.conversationId == conversationId &&
                    !other.backgroundScreen &&
                    other.status.isActiveOrQueued &&
                    !other.cancelledByUser
            }
            if (activeForeground.isEmpty()) return
            activeForeground.forEach { other ->
                runCatching { other.settled.await() }
            }
        }
    }

    private fun launchContinuationForTerminalFollowups(
        conversationId: Uuid,
        followups: List<LocalTaskFollowup>,
    ) {
        val anchorFollowup = followups.last()
        val existingNode = anchorFollowup.userNode
        val anchorNode: MessageNode
        val persisted: CompletableDeferred<Unit>
        if (existingNode != null) {
            // Earlier followups in the same burst (if any) were already appended to the timeline
            // before anchorNode, so anchoring the continuation on anchorNode includes all of them
            // without duplicating any user bubble.
            anchorNode = existingNode
            persisted = anchorFollowup.userNodePersisted ?: CompletableDeferred(Unit)
        } else {
            val combinedMessage = if (followups.size == 1) {
                anchorFollowup.message
            } else {
                UIMessage(
                    id = anchorFollowup.message.id,
                    role = MessageRole.USER,
                    parts = followups.flatMap { it.message.parts },
                )
            }
            anchorNode = combinedMessage.toMessageNode()
            persisted = appendUserNodeImmediately(conversationId, anchorNode)
        }
        val title = anchorNode.currentMessage.toText()
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(48)
            ?.ifBlank { "Task" }
            ?: "Task"
        startManagedTask(
            conversationId = conversationId,
            userNode = anchorNode,
            title = title,
            userNodePersisted = persisted,
        )
    }

    private fun launchReadyQueuedTasks() {
        val ready = synchronized(slotLock) {
            val ready = mutableListOf<ManagedLocalTask>()
            val iterator = waitQueue.iterator()
            while (iterator.hasNext() && runningTaskIds.size < maxConcurrentTasks) {
                val task = tasksById.getValue(iterator.next())
                if (!canStartTaskLocked(task)) continue
                iterator.remove()
                markRunningLocked(task)
                ready += task
            }
            ready
        }
        if (ready.isNotEmpty()) {
            publishUiState()
            persistRecoverySnapshot()
            ready.forEach(::launchTaskExecution)
        }
    }

    private fun cancelUnconsumedFollowups(task: ManagedLocalTask) {
        for (followup in task.followups) {
            if (followup.state == CloudInputDisposition.RECEIVED) {
                followup.state = CloudInputDisposition.CANCELLED
                submissionsById.computeIfPresent(followup.submissionId) { _, existing ->
                    existing.copy(state = CloudInputDisposition.CANCELLED)
                }
            }
        }
    }

    private suspend fun settleTaskMessagesInConversation(
        task: ManagedLocalTask,
        reason: String,
    ) {
        val conversationId = task.conversationId
        val cancelledAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        var updatedConversation: Conversation? = null
        conversationStore.updateConversationState(conversationId) { current ->
            val anchorIdx = current.messageNodes.indexOfFirst { it.id == task.anchorUserNodeId }
            if (anchorIdx < 0) return@updateConversationState current

            val assistantIds = task.streamedMessageIds - task.anchorUserNode.currentMessage.id
            val hasAssistantNode = current.messageNodes.any { node ->
                node.currentMessage.role == MessageRole.ASSISTANT && node.currentMessage.id in assistantIds
            }
            val nextNodes = if (hasAssistantNode) {
                current.messageNodes.map { node ->
                    val msg = node.currentMessage
                    if (msg.role != MessageRole.ASSISTANT || msg.id !in assistantIds) {
                        node
                    } else {
                        val settled = msg
                            .finishPendingTools(::cancelToolByUser)
                            .finishReasoning()
                            .let { m ->
                                val annotations = if (m.annotations.any { it is UIMessageAnnotation.GenerationInterrupted }) {
                                    m.annotations
                                } else {
                                    m.annotations + UIMessageAnnotation.GenerationInterrupted(reason)
                                }
                                m.copy(
                                    annotations = annotations,
                                    finishedAt = m.finishedAt ?: cancelledAt,
                                )
                            }
                        node.copy(
                            messages = node.messages.map { if (it.id == msg.id) settled else it },
                        )
                    }
                }
            } else {
                val interruptedMsg = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = emptyList(),
                    annotations = listOf(UIMessageAnnotation.GenerationInterrupted(reason)),
                    finishedAt = cancelledAt,
                )
                current.messageNodes.toMutableList().apply {
                    add(anchorIdx + 1, MessageNode(messages = listOf(interruptedMsg)))
                }
            }
            current.copy(
                messageNodes = nextNodes,
                updateAt = Instant.now(),
            ).also { updatedConversation = it }
        }
        updatedConversation?.let {
            conversationStore.persistConversationWindow(conversationId, it, indexFts = true)
        }
    }

    /**
     * Cold-start recovery: any task that was `QUEUED` or `RUNNING` when the app process
     * was killed by the OS is marked `INTERRUPTED` and projected at its anchor position.
     */
    suspend fun recoverInterruptedTasks() = withContext(NonCancellable) {
        val records = withContext(recoveryPersistDispatcher) { readRecoverySnapshot() }
        if (records.isEmpty()) return@withContext
        for (record in records) {
            val conversationId = runCatching { Uuid.parse(record.conversationId) }.getOrNull() ?: continue
            val anchorNodeId = runCatching { Uuid.parse(record.anchorUserNodeId) }.getOrNull() ?: continue
            record.runId?.let { runId ->
                runCatching {
                    val existing = runTerminalStore?.get(runId)
                    if (existing != null && existing.state == RunTerminalState.RUNNING) {
                        runTerminalStore.finish(runId, RunTerminalState.INTERRUPTED, PauseReason.PROCESS_RESTART)
                    }
                }
                runCatching {
                    agentEventStore?.markInterrupted(AgentRunId(runId), reason = InterruptedRunProjection.DEFAULT_REASON)
                }
            }
            runCatching {
                conversationStore.ensureInitialized(conversationId)
                var projectedConversation: Conversation? = null
                conversationStore.updateConversationState(conversationId) { current ->
                    InterruptedRunProjection.projectAtAnchor(
                        conversation = current,
                        anchorNodeId = anchorNodeId,
                        reason = InterruptedRunProjection.DEFAULT_REASON,
                    ).also { projected ->
                        if (projected !== current) projectedConversation = projected
                    }
                }
                projectedConversation?.let {
                    conversationStore.persistConversationWindow(conversationId, it, indexFts = true)
                }
            }.onFailure { error ->
                Log.w(TAG, "recoverInterruptedTasks failed for ${record.taskId}", error)
            }
        }
        withContext(recoveryPersistDispatcher) {
            runCatching { if (recoveryFile.exists()) recoveryFile.delete() }
        }
    }

    private suspend fun persistUserNode(conversationId: Uuid, userNode: MessageNode) {
        val mutex = appendMutexes.computeIfAbsent(conversationId) { Mutex() }
        mutex.withLock {
            conversationStore.ensureInitialized(conversationId)
            val current = conversationStore.getConversationFlow(conversationId).value
            if (current.messageNodes.any { it.id == userNode.id }) {
                conversationStore.persistCurrentWindow(conversationId)
                conversationStore.onChatMessagePersisted?.invoke(conversationId, userNode)
            } else {
                conversationStore.appendUserNode(conversationId, userNode)
            }
        }
    }

    internal var onConversationIdle: ((Uuid) -> Unit)? = null

    private fun finishConversationKeepAliveIfIdle(conversationId: Uuid) {
        if (!hasActiveOrQueuedTasks(conversationId)) {
            runPresenter.stopGenerationKeepAlive(conversationId)
            onConversationIdle?.invoke(conversationId)
        }
    }

    @Synchronized
    private fun refreshConversationSessionJob(conversationId: Uuid) {
        val session = conversationStore.sessionOrNull(conversationId) ?: return
        val hasActive = tasksById.values.any {
            it.conversationId == conversationId && it.status.isActiveOrQueued && !it.backgroundScreen &&
                (!it.waitForUnmanagedTurn || it.userNodePersisted.isCompleted)
        }
        if (hasActive) {
            val marker = conversationMarkerJobs.compute(conversationId) { _, existing ->
                if (existing != null && existing.isActive) existing else kotlinx.coroutines.SupervisorJob()
            }!!
            if (session.getJob()?.isActive != true) {
                session.setJob(marker)
            }
        } else {
            val removed = conversationMarkerJobs.remove(conversationId)
            removed?.complete()
        }
    }

    internal suspend fun awaitTaskSettledByTitle(title: String) {
        val task = tasksById.values
            .filter { it.title == title }
            .maxByOrNull { it.createdOrder }
            ?: return
        task.settled.await()
    }

    private fun findTask(taskIdOrRunId: String): ManagedLocalTask? =
        tasksById[taskIdOrRunId] ?: runIdToTaskId[taskIdOrRunId]?.let { tasksById[it] }

    private fun ManagedLocalTask.toCloudTaskSession(): CloudTaskSession = CloudTaskSession(
        workItemId = taskId,
        topicId = conversationId.toString(),
        conversationId = conversationId.toString(),
        title = title,
        progressText = progressText,
        executorKind = if (backgroundScreen) VIRTUAL_SCREEN_EXECUTOR else null,
        active = status.isActiveOrQueued,
        outcome = status.wireValue,
    )

    private fun publishUiState(activeConversationId: String? = _uiState.value.activeConversationId) {
        val taskSessions = tasksById.values
            .sortedBy { it.createdOrder }
            .map { it.toCloudTaskSession() }
        val submissions = submissionOrder.mapNotNull { submissionsById[it] }
        val resolvedSelected = if (activeConversationId != null) {
            selectedFollowupByConversation[activeConversationId]
        } else {
            selectedFollowupByConversation.values.firstOrNull()
        }
        _uiState.value = CloudDialogueUiState(
            enabled = false,
            activeConversationId = activeConversationId,
            selectedFollowupWorkItemId = resolvedSelected,
            tasks = taskSessions,
            submissions = submissions,
        )
    }

    fun bindActiveConversation(conversationId: Uuid) {
        publishUiState(activeConversationId = conversationId.toString())
    }

    internal data class RetentionStats(
        val taskCount: Int,
        val nodeIndexCount: Int,
        val runIndexCount: Int,
        val submissionMapCount: Int,
        val submissionOrderCount: Int,
    )

    internal fun retentionStats(): RetentionStats = synchronized(slotLock) {
        RetentionStats(
            taskCount = tasksById.size,
            nodeIndexCount = nodeIdToTaskId.size,
            runIndexCount = runIdToTaskId.size,
            submissionMapCount = submissionsById.size,
            submissionOrderCount = submissionOrder.size,
        )
    }

    private fun pruneExcessTerminalTasksLocked(excludeTaskId: String? = null): Boolean {
        if (maxRetainedTerminalTasks < 0) return false
        val terminalTasks = tasksById.values.filter { task ->
            task.status.isTerminal &&
                task.taskId !in runningTaskIds &&
                task.taskId !in pausedRelayOwners
        }
        val excessCount = terminalTasks.size - maxRetainedTerminalTasks
        if (excessCount <= 0) return false
        val victims = terminalTasks
            .asSequence()
            .filter { it.taskId != excludeTaskId && it.settled.isCompleted }
            .sortedBy { it.createdOrder }
            .take(excessCount)
            .toList()
        if (victims.isEmpty()) return false
        val victimIds = HashSet<String>(victims.size)
        val victimSubmissionIds = HashSet<String>()
        for (victim in victims) {
            victimIds.add(victim.taskId)
            tasksById.remove(victim.taskId)
            nodeIdToTaskId.remove(victim.anchorUserNodeId, victim.taskId)
            victim.runId?.let { runIdToTaskId.remove(it, victim.taskId) }
            runIdToTaskId.remove(victim.taskId, victim.taskId)
            for (followup in victim.followups) {
                victimSubmissionIds.add(followup.submissionId)
                submissionsById.remove(followup.submissionId)
            }
        }
        runIdToTaskId.entries.removeIf { it.value in victimIds }
        selectedFollowupByConversation.entries.removeIf { it.value in victimIds }
        submissionsById.entries.removeIf { (subId, sub) ->
            if (sub.targetWorkItemId in victimIds) {
                victimSubmissionIds.add(subId)
                true
            } else {
                false
            }
        }
        if (victimSubmissionIds.isNotEmpty()) {
            submissionOrder.removeAll(victimSubmissionIds)
        }
        return true
    }

    internal suspend fun awaitRecoverySnapshotFlushed() {
        while (true) {
            val active = synchronized(recoveryPersistLock) { recoveryPersistJob } ?: return
            active.join()
            val hasMore = synchronized(recoveryPersistLock) {
                hasPendingRecoveryWrite || recoveryPersistJob?.isActive == true
            }
            if (!hasMore) return
        }
    }

    private fun persistRecoverySnapshot() {
        val activeRecords = tasksById.values
            .filter { it.status.isActiveOrQueued }
            .sortedBy { it.createdOrder }
            .map { task ->
                PersistedLocalTaskRecord(
                    taskId = task.taskId,
                    conversationId = task.conversationId.toString(),
                    anchorUserNodeId = task.anchorUserNodeId.toString(),
                    title = task.title,
                    status = task.status.wireValue,
                    runId = task.runId,
                )
            }
        synchronized(recoveryPersistLock) {
            pendingRecoveryRecords = activeRecords
            hasPendingRecoveryWrite = true
            if (recoveryPersistJob?.isActive == true) return
            recoveryPersistJob = appScope.launch(recoveryPersistDispatcher) {
                drainRecoverySnapshotQueue()
            }
        }
    }

    private fun drainRecoverySnapshotQueue() {
        while (true) {
            val records = synchronized(recoveryPersistLock) {
                if (!hasPendingRecoveryWrite) {
                    recoveryPersistJob = null
                    return
                }
                val snapshot = pendingRecoveryRecords.orEmpty()
                pendingRecoveryRecords = null
                hasPendingRecoveryWrite = false
                snapshot
            }
            try {
                writeRecoverySnapshotToDisk(records)
            } catch (cancelled: CancellationException) {
                synchronized(recoveryPersistLock) { recoveryPersistJob = null }
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "persistRecoverySnapshot failed", error)
            }
        }
    }

    private fun writeRecoverySnapshotToDisk(activeRecords: List<PersistedLocalTaskRecord>) {
        runCatching {
            if (activeRecords.isEmpty()) {
                if (recoveryFile.exists()) recoveryFile.delete()
            } else {
                recoveryFile.parentFile?.mkdirs()
                recoveryFile.writeText(
                    json.encodeToString(ListSerializer(PersistedLocalTaskRecord.serializer()), activeRecords),
                )
            }
        }
    }

    private fun readRecoverySnapshot(): List<PersistedLocalTaskRecord> = runCatching {
        if (!recoveryFile.exists()) return emptyList()
        json.decodeFromString(ListSerializer(PersistedLocalTaskRecord.serializer()), recoveryFile.readText())
    }.getOrDefault(emptyList())

    internal fun deriveSingleLineProgress(assistantMessage: UIMessage): String? =
        deriveLocalTaskSingleLineProgress(assistantMessage)

    private fun canDisplayLivingStatus(task: ManagedLocalTask): Boolean =
        task.status == LocalTaskStatus.RUNNING &&
            task.phase == RunExecutionPhase.THINKING &&
            task.processingStatus.value.isNullOrBlank() &&
            !task.cancelledByUser &&
            task.livingStatus.canDisplay()

    private fun canApplyLivingStatus(task: ManagedLocalTask): Boolean =
        task.status == LocalTaskStatus.RUNNING &&
            task.phase == RunExecutionPhase.THINKING &&
            task.processingStatus.value.isNullOrBlank() &&
            !task.cancelledByUser

    private fun triggerInitialLivingStatus(task: ManagedLocalTask) {
        if (!personaLivingStatusGenerator.isEnabled) return
        val latestText = task.anchorUserNode.currentMessage.toText().trim()
            .ifEmpty {
                if (task.anchorUserNode.currentMessage.parts.any { it !is UIMessagePart.Text }) "发送了新附件" else ""
            }
        if (latestText.isEmpty()) return
        val request = buildPersonaLivingStatusRequest(
            conversationId = task.conversationId,
            soulState = agentSoulStore?.state?.value,
            settings = settingsStore.settingsFlow.value,
            conversation = conversationStore.getConversationFlowOrNull(task.conversationId)?.value,
            latestUserMessage = latestText,
            isAppendedMidRun = false,
            excludeMessageId = task.anchorUserNode.currentMessage.id,
        )
        task.livingStatus.beginInitial(
            scope = appScope,
            generator = personaLivingStatusGenerator,
            request = request,
            canApply = { canApplyLivingStatus(task) },
            onApplied = { phrase ->
                if (canDisplayLivingStatus(task) && task.progressText != phrase) {
                    task.progressText = phrase
                    publishUiState()
                }
            },
        )
    }

    private fun triggerAppendedLivingStatus(
        task: ManagedLocalTask,
        latestUserMessage: String,
        excludeMessageId: Uuid? = null,
    ) {
        if (!personaLivingStatusGenerator.isEnabled || latestUserMessage.isBlank()) return
        val request = buildPersonaLivingStatusRequest(
            conversationId = task.conversationId,
            soulState = agentSoulStore?.state?.value,
            settings = settingsStore.settingsFlow.value,
            conversation = conversationStore.getConversationFlowOrNull(task.conversationId)?.value,
            latestUserMessage = latestUserMessage,
            isAppendedMidRun = true,
            excludeMessageId = excludeMessageId,
        )
        task.livingStatus.triggerAppended(
            scope = appScope,
            generator = personaLivingStatusGenerator,
            request = request,
            canApply = { canApplyLivingStatus(task) },
            onApplied = { phrase ->
                if (canDisplayLivingStatus(task) && task.progressText != phrase) {
                    task.progressText = phrase
                    publishUiState()
                }
            },
        )
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        val cancellation = UIMessagePart.Text(
            """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}""",
        )
        return tool.copy(
            output = listOf(cancellation),
            approvalState = ToolApprovalState.Denied("Generation cancelled by user"),
        ).withSettledCredentialArgumentsRedacted()
    }
}

internal const val LOCAL_REPLY_PROGRESS = "正在整理回复"

/**
 * Derives a concise single-line execution status for an active local assistant turn.
 *
 * Strictly reports status only (tool execution / approval / thinking / preparing reply) and
 * never leaks raw streaming assistant reply prose or chain-of-thought text into the status line.
 */
internal fun deriveLocalTaskSingleLineProgress(assistantMessage: UIMessage): String? {
    val unexecutedTool = assistantMessage.parts
        .filterIsInstance<UIMessagePart.Tool>()
        .lastOrNull { !it.isExecuted }
    if (unexecutedTool != null) {
        return describeToolActivityNaturally(
            toolName = unexecutedTool.toolName,
            rawInputJson = unexecutedTool.input,
            isPendingApproval = unexecutedTool.isPending,
        )
    }
    val activeReasoning = assistantMessage.parts
        .filterIsInstance<UIMessagePart.Reasoning>()
        .lastOrNull { it.finishedAt == null && it.reasoning.isNotBlank() }
    if (activeReasoning != null) {
        return "正在思考…"
    }
    val hasAssistantText = assistantMessage.parts
        .filterIsInstance<UIMessagePart.Text>()
        .any { it.text.isNotBlank() }
    if (hasAssistantText) {
        return LOCAL_REPLY_PROGRESS
    }
    return null
}

internal const val VIRTUAL_SCREEN_HANDOFF_SUMMARY_MAX_CHARS = 4_000

internal data class BackgroundScreenStatusSummary(
    val taskId: String,
    val title: String,
    val status: LocalTaskStatus,
    val progressText: String,
    val completedToolCount: Int,
    val waitingApproval: Boolean,
    val elapsedSeconds: Long,
)

internal fun formatBackgroundScreenStatusContext(
    summaries: List<BackgroundScreenStatusSummary>,
): String? {
    if (summaries.isEmpty()) return null
    val lines = summaries.take(8).map { summary ->
        val statusLabel = when {
            summary.waitingApproval -> "等待用户确认操作"
            summary.status == LocalTaskStatus.QUEUED -> "排队等待执行"
            else -> "运行中"
        }
        "- 任务「${summary.title.take(80)}」 (task ID: ${summary.taskId})：状态=$statusLabel，当前进度=${summary.progressText}，已完成 ${summary.completedToolCount} 步，已运行 ${summary.elapsedSeconds} 秒"
    }
    return buildString {
        appendLine("<background_virtual_screen_status>")
        appendLine("当前对话有后台虚拟屏任务正在进行。过程可在任务详情查阅，完成后会回报结果：")
        lines.forEach { appendLine(it) }
        appendLine("如果用户询问后台进展，请结合以上状态直接如实答复；如状态为等待用户确认操作，可提醒用户在对话中确认。不要编造未完成的细节。")
        append("</background_virtual_screen_status>")
    }
}

internal class BackgroundScreenStatusTransformer(
    private val summariesProvider: () -> List<BackgroundScreenStatusSummary>,
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val statusBlock = formatBackgroundScreenStatusContext(summariesProvider()) ?: return messages
        val targetIndex = messages.indexOfLast { it.role == MessageRole.USER }
        if (targetIndex < 0) return messages
        val target = messages[targetIndex]
        val updatedParts = buildList {
            add(UIMessagePart.Text("$statusBlock\n\n"))
            addAll(target.parts)
        }
        return messages.mapIndexed { idx, msg ->
            if (idx == targetIndex) target.copy(parts = updatedParts) else msg
        }
    }
}

internal fun buildVirtualScreenHandoffPrompt(
    title: String,
    outcome: String,
    resultSummary: String,
): String {
    val statusText = if (outcome == "failed") "执行失败" else "执行完成"
    val body = resultSummary.ifBlank {
        if (outcome == "failed") "（虚拟屏执行中途出错，未产出文字结果）" else "（虚拟屏已完成操作）"
    }
    return buildString {
        appendLine("【后台虚拟屏任务汇报】")
        appendLine("任务「$title」已$statusText。以下是后台虚拟屏的执行结果摘要：")
        appendLine(body)
        appendLine()
        append("请结合当前对话的最新上下文，用你一贯的口吻自然向用户汇报结果；如果用户在刚才的对话中交代了需要基于此结果继续处理的后续事项（如整理对比表、补充总结等），请直接顺手续办。不要提及内部标签、队列或系统汇报机制。")
    }
}
