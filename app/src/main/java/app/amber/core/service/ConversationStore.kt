package app.amber.core.service

import android.util.Log
import app.amber.agent.BuildConfig
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.feature.macgateway.CollabEnvelope
import app.amber.feature.macgateway.CollabTarget
import app.amber.feature.voice.insertDelivery
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.IndexedMessageNode
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.sync.core.SyncRestoreWriteEpoch
import app.amber.core.sync.core.SyncRestoreWriteGate
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "ConversationStore"
private const val GENERATION_CHECKPOINT_INTERVAL_MS = 10_000L
private const val INITIAL_TIMELINE_NODE_COUNT = 80
private const val TIMELINE_PREFETCH_BATCH_SIZE = 40

/** Result of a local agent reaction update applied via [ConversationStore.applyLocalAgentReaction]. */
data class LocalMessageReactionResult(
    val applied: Boolean,
    val messageId: String?,
    val emoji: String?,
    val changed: Boolean,
)

enum class DialogueNodeAppendResult { Inserted, AlreadyPresent, Rejected, Silent }

/** Loaded conversation windows and the durable rules that keep them consistent. */
class ConversationStore(
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsAggregator,
    private val appScope: CoroutineScope,
    private val filesManager: FilesManager,
    private val pendingMessageQueue: PendingMessageQueue,
    private val errorStore: ChatErrorStore,
    private val restoreWriteGate: SyncRestoreWriteGate? = null,
    private val isMainConversation: (Uuid) -> Boolean = { false },
) : ConversationAccess {
    private data class PrewarmedTimelinePage(
        val conversationId: Uuid,
        val restoreEpoch: Long?,
        val offset: Int,
        val limit: Int,
        val nodes: List<MessageNode>,
    )

    private data class PersistedWindowSnapshot(
        val firstNodeIndex: Int,
        val nodes: List<MessageNode>,
        val ftsUnindexedNodeIds: Set<Uuid>,
    )

    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val _sessionsVersion = MutableStateFlow(0L)
    private val generationCheckpointAt = ConcurrentHashMap<Uuid, Long>()
    private val timelineLoadMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private val conversationInitMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private val persistMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private val persistedWindows = ConcurrentHashMap<Uuid, PersistedWindowSnapshot>()
    private val prewarmedPageRef = AtomicReference<PrewarmedTimelinePage?>(null)
    internal val incrementalPersistCount = AtomicInteger(0)
    internal val prewarmHandoffHitCount = AtomicInteger(0)
    private val deletedConversationIds = ConcurrentHashMap.newKeySet<Uuid>()
    private val deletedConversationRestoreEpochs = ConcurrentHashMap<Uuid, Long>()
    // A Personal Agent main ID can be reused. Room stores createAt to millisecond precision.
    // Keep its new creation time across window eviction to reject old checkpoint snapshots.
    private val reopenedMainStarts = ConcurrentHashMap<Uuid, Instant>()
    private val pendingMainCleanup = ConcurrentHashMap<Uuid, CompletableDeferred<Unit>>()

    private val restoreRegistration = restoreWriteGate?.addRestoreLifecycleListener(
        onStarted = {
            sessions.values.forEach { it.getJob()?.cancel() }
        },
        onFinished = { succeeded, dataCommitted ->
            if (succeeded || dataCommitted) {
                sessions.values.forEach { it.invalidateAfterRestore() }
                generationCheckpointAt.clear()
                persistedWindows.clear()
                invalidatePrewarmedOlderPage()
                deletedConversationIds.clear()
                deletedConversationRestoreEpochs.clear()
                reopenedMainStarts.clear()
                pendingMainCleanup.values.forEach { it.cancel() }
                pendingMainCleanup.clear()
            } else {
                deletedConversationRestoreEpochs.clear()
            }
        },
    )

    internal fun sessionOrNull(conversationId: Uuid): ConversationSession? = sessions[conversationId]
    internal fun loadedSessions(): List<ConversationSession> = sessions.values.toList()
    internal fun loadedSessionIds(): Set<Uuid> = sessions.keys.toSet()

    fun cleanup() {
        restoreRegistration?.close()
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
        timelineLoadMutexes.clear()
        conversationInitMutexes.clear()
        persistMutexes.clear()
        persistedWindows.clear()
        invalidatePrewarmedOlderPage()
    }

    override fun addError(error: Throwable, conversationId: Uuid?, title: String?) =
        errorStore.addError(error, conversationId, title)

    internal fun session(conversationId: Uuid): ConversationSession =
        sessions.computeIfAbsent(conversationId) { id ->
            val created = ConversationSession(
                id = id,
                initial = Conversation.ofId(id = id, assistantId = AMBER_AGENT_ID),
                pendingUserMessages = pendingMessageQueue.flow(id),
                scope = appScope,
                onIdle = ::removeSession,
            )
            _sessionsVersion.update { version -> version + 1 }
            Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            created
        }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (!sessions.remove(conversationId, session)) return

        timelineLoadMutexes.remove(conversationId)
        conversationInitMutexes.remove(conversationId)
        persistMutexes.remove(conversationId)
        persistedWindows.remove(conversationId)
        invalidatePrewarmedOlderPage(conversationId)
        pendingMessageQueue.forgetSession(conversationId)
        session.cleanup()
        _sessionsVersion.update { version -> version + 1 }
        Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
    }

    override fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return session(conversationId).state
    }

    override fun getConversationFlowOrNull(conversationId: Uuid): StateFlow<Conversation>? {
        return sessions[conversationId]?.state
    }

    fun getTimelineLoadStateFlow(conversationId: Uuid): StateFlow<ConversationTimelineLoadState> {
        return session(conversationId).timelineLoadState
    }

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        return session(conversationId).processingStatus
    }

    fun getLivingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        return session(conversationId).livingStatusText
    }

    fun getPendingUserMessagesFlow(conversationId: Uuid): StateFlow<List<PendingUserMessage>> {
        return session(conversationId).pendingUserMessages
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> =
        _sessionsVersion.flatMapLatest {
            val snapshot = sessions.values.toList()
            if (snapshot.isEmpty()) return@flatMapLatest flowOf(emptyMap())

            combine(
                snapshot.map { session ->
                    session.generationJob.map { job -> session.id to job }
                }
            ) { entries ->
                buildMap {
                    entries.forEach { (id, job) ->
                        if (job != null) put(id, job)
                    }
                }
            }
        }

    // ---- 初始化对话 ----

    suspend fun ensureInitialized(conversationId: Uuid) {
        val session = session(conversationId) // 确保 session 存在
        // 按 conversationId single-flight：新会话首发时 UI init 与发送路径可能并发进入，
        // 较晚返回的空状态会覆盖已写入的首条消息。
        val mutex = conversationInitMutexes.computeIfAbsent(conversationId) { Mutex() }
        mutex.withLock {
            if (session.timelineLoadState.value.initialized) {
                return@withLock
            }

            val window = conversationRepo.getConversationTailById(conversationId, INITIAL_TIMELINE_NODE_COUNT)
            if (window != null) {
                persistedWindows[conversationId] = PersistedWindowSnapshot(
                    firstNodeIndex = window.oldestLoadedIndex,
                    nodes = window.conversation.messageNodes,
                    // A previous process may have committed a checkpoint without indexing it.
                    ftsUnindexedNodeIds = window.conversation.messageNodes.mapTo(HashSet()) { it.id },
                )
                updateConversation(conversationId, window.conversation)
                session.setTimelineLoadState(
                    ConversationTimelineLoadState(
                        initialized = true,
                        totalNodeCount = window.totalNodeCount,
                        loadedNodeCount = window.conversation.messageNodes.size,
                        oldestLoadedIndex = window.oldestLoadedIndex,
                        isFullyLoaded = window.oldestLoadedIndex == 0,
                        prefetchingOlder = false,
                    )
                )
            } else {
                persistedWindows.remove(conversationId)
                // 新建对话, 并添加预设消息
                val currentSettings = settingsStore.settingsFlow.filterNot { it.init }.first()
                val fresh = Conversation.ofId(
                    id = conversationId,
                    assistantId = AMBER_AGENT_ID,
                    newConversation = true
                )
                val newConversation = (reopenedMainStarts[conversationId]?.let { fresh.copy(createAt = it) } ?: fresh)
                    .updateCurrentMessages(currentSettings.presetMessages)
                updateConversation(conversationId, newConversation)
                session.setTimelineLoadState(
                    ConversationTimelineLoadState(
                        initialized = true,
                        totalNodeCount = newConversation.messageNodes.size,
                        loadedNodeCount = newConversation.messageNodes.size,
                        oldestLoadedIndex = 0,
                        isFullyLoaded = true,
                        prefetchingOlder = false,
                    )
                )
            }
        }
    }

    internal suspend fun ensureFullConversationLoaded(conversationId: Uuid): Conversation {
        val session = session(conversationId)
        val loadState = session.timelineLoadState.value
        if (!loadState.initialized) {
            val fullConversation = conversationRepo.getConversationById(conversationId)
            if (fullConversation != null) {
                persistedWindows[conversationId] = PersistedWindowSnapshot(
                    firstNodeIndex = 0,
                    nodes = fullConversation.messageNodes,
                    ftsUnindexedNodeIds = fullConversation.messageNodes.mapTo(HashSet()) { it.id },
                )
                updateConversation(conversationId, fullConversation)
                session.setTimelineLoadState(
                    ConversationTimelineLoadState(
                        initialized = true,
                        totalNodeCount = fullConversation.messageNodes.size,
                        loadedNodeCount = fullConversation.messageNodes.size,
                        oldestLoadedIndex = 0,
                        isFullyLoaded = true,
                        prefetchingOlder = false,
                    )
                )
                return fullConversation
            }
            ensureInitialized(conversationId)
            return session.state.value
        }
        if (loadState.isFullyLoaded && loadState.oldestLoadedIndex == 0) {
            return session.state.value
        }

        while (!session.timelineLoadState.value.isFullyLoaded || session.timelineLoadState.value.oldestLoadedIndex > 0) {
            val loaded = loadOlderTimelineBatch(conversationId, TIMELINE_PREFETCH_BATCH_SIZE)
            if (!loaded) break
        }
        return session.state.value
    }

    suspend fun ensureConversationTimelineLoaded(conversationId: Uuid): Conversation {
        return ensureFullConversationLoaded(conversationId)
    }

    suspend fun loadOlderTimelinePage(conversationId: Uuid): Boolean {
        return loadOlderTimelineBatch(conversationId, TIMELINE_PREFETCH_BATCH_SIZE)
    }

    internal suspend fun readOlderTimelinePageForPrewarm(conversationId: Uuid): List<MessageNode> =
        withTimelineLock(conversationId) {
            val session = sessions[conversationId] ?: return@withTimelineLock emptyList()
            val loadState = session.timelineLoadState.value
            if (!loadState.initialized || loadState.isFullyLoaded || loadState.oldestLoadedIndex <= 0) {
                return@withTimelineLock emptyList()
            }
            val restoreEpoch = restoreWriteGate?.currentEpoch()
            val offset = (loadState.oldestLoadedIndex - TIMELINE_PREFETCH_BATCH_SIZE).coerceAtLeast(0)
            val limit = loadState.oldestLoadedIndex - offset
            val cached = prewarmedPageRef.get()
            if (cached != null &&
                cached.conversationId == conversationId &&
                cached.restoreEpoch == restoreEpoch &&
                cached.offset == offset &&
                cached.limit == limit
            ) {
                return@withTimelineLock cached.nodes
            }
            val nodes = conversationRepo.getConversationNodePage(
                conversationId = conversationId,
                offset = offset,
                limit = limit,
            )
            if (conversationId !in deletedConversationIds &&
                sessions[conversationId] === session &&
                session.timelineLoadState.value.oldestLoadedIndex == loadState.oldestLoadedIndex &&
                restoreWriteGate?.currentEpoch() == restoreEpoch
            ) {
                prewarmedPageRef.set(
                    PrewarmedTimelinePage(
                        conversationId = conversationId,
                        restoreEpoch = restoreEpoch,
                        offset = offset,
                        limit = limit,
                        nodes = nodes,
                    )
                )
            }
            nodes
        }

    private fun consumePrewarmedOlderPage(
        conversationId: Uuid,
        offset: Int,
        limit: Int,
    ): List<MessageNode>? {
        while (true) {
            val cached = prewarmedPageRef.get() ?: return null
            val matches = cached.conversationId == conversationId &&
                cached.restoreEpoch == restoreWriteGate?.currentEpoch() &&
                cached.offset == offset &&
                cached.limit == limit
            if (!matches && cached.conversationId != conversationId) return null
            if (prewarmedPageRef.compareAndSet(cached, null)) {
                if (matches) {
                    prewarmHandoffHitCount.incrementAndGet()
                    return cached.nodes
                }
                return null
            }
        }
    }

    private fun invalidatePrewarmedOlderPage(conversationId: Uuid? = null) {
        if (conversationId == null) {
            prewarmedPageRef.set(null)
            return
        }
        val cached = prewarmedPageRef.get() ?: return
        if (cached.conversationId == conversationId) {
            prewarmedPageRef.compareAndSet(cached, null)
        }
    }

    private suspend fun <T> withTimelineLock(conversationId: Uuid, block: suspend () -> T): T =
        timelineLoadMutexes.computeIfAbsent(conversationId) { Mutex() }.withLock { block() }

    private suspend fun loadOlderTimelineBatch(conversationId: Uuid, batchSize: Int): Boolean =
        withTimelineLock(conversationId) {
            val session = sessions[conversationId] ?: return@withTimelineLock false
            val loadState = session.timelineLoadState.value
            if (!loadState.initialized) {
                session.setTimelineLoadState(loadState.copy(prefetchingOlder = false))
                return@withTimelineLock false
            }
            if (loadState.oldestLoadedIndex <= 0) {
                session.setTimelineLoadState(loadState.copy(prefetchingOlder = false, isFullyLoaded = true))
                return@withTimelineLock false
            }

            val nextOffset = (loadState.oldestLoadedIndex - batchSize).coerceAtLeast(0)
            val nextLimit = loadState.oldestLoadedIndex - nextOffset
            session.setTimelineLoadState(loadState.copy(prefetchingOlder = true))

            val olderNodes = try {
                consumePrewarmedOlderPage(conversationId, nextOffset, nextLimit)
                    ?: conversationRepo.getConversationNodePage(
                        conversationId = conversationId,
                        offset = nextOffset,
                        limit = nextLimit,
                    )
            } catch (error: Throwable) {
                // A cancelled caller (e.g. a UI effect restarting) must not leave the flag set:
                // the timeline stops auto-loading older pages while prefetchingOlder is true.
                session.setTimelineLoadState(session.timelineLoadState.value.copy(prefetchingOlder = false))
                throw error
            }
            var mergedNodeCount = session.state.value.messageNodes.size
            session.state.update { latestConversation ->
                val existingNodeIds = latestConversation.messageNodes.mapTo(mutableSetOf()) { it.id }
                val mergedNodes = olderNodes.filterNot { it.id in existingNodeIds } + latestConversation.messageNodes
                mergedNodeCount = mergedNodes.size
                latestConversation.copy(messageNodes = mergedNodes)
            }
            persistedWindows.computeIfPresent(conversationId) { _, prev ->
                val existingIds = prev.nodes.mapTo(HashSet(prev.nodes.size)) { it.id }
                val prefixNodes = olderNodes.filterNot { it.id in existingIds }
                if (nextOffset <= prev.firstNodeIndex && nextOffset + prefixNodes.size == prev.firstNodeIndex) {
                    prev.copy(
                        firstNodeIndex = nextOffset,
                        nodes = prefixNodes + prev.nodes,
                        ftsUnindexedNodeIds = prev.ftsUnindexedNodeIds + prefixNodes.map { it.id },
                    )
                } else {
                    null
                }
            }

            val isFullyLoaded = nextOffset == 0 || olderNodes.isEmpty()
            session.setTimelineLoadState(
                loadState.copy(
                    initialized = true,
                    loadedNodeCount = mergedNodeCount,
                    oldestLoadedIndex = nextOffset,
                    isFullyLoaded = isFullyLoaded,
                    prefetchingOlder = false,
                )
            )
            !isFullyLoaded
        }

    internal suspend fun loadFullConversationForGeneration(conversationId: Uuid): Conversation {
        val windowConversation = getConversationFlow(conversationId).value
        val loadState = session(conversationId).timelineLoadState.value
        if (loadState.initialized && loadState.isFullyLoaded && loadState.oldestLoadedIndex == 0) {
            return windowConversation
        }
        val fullConversation = conversationRepo.getConversationById(conversationId) ?: return windowConversation
        return mergeConversationWindowIntoFull(
            fullConversation = fullConversation,
            windowConversation = windowConversation,
        )
    }

    internal fun replaceSessionWithFullConversation(
        conversationId: Uuid,
        conversation: Conversation,
    ) {
        val session = session(conversationId)
        updateConversation(conversationId, conversation, checkDeletedFiles = false)
        session.markFullyLoaded()
    }

    private fun ConversationSession.markFullyLoaded() {
        val count = state.value.messageNodes.size
        setTimelineLoadState(
            ConversationTimelineLoadState(
                initialized = true,
                totalNodeCount = count,
                loadedNodeCount = count,
                oldestLoadedIndex = 0,
                isFullyLoaded = true,
                prefetchingOlder = false,
            )
        )
    }

    internal var onChatMessagePersisted: ((Uuid, MessageNode) -> Unit)? = null

    internal suspend fun appendUserNode(conversationId: Uuid, userNode: MessageNode) {
        pendingMainCleanup[conversationId]?.let {
            it.await()
            ensureInitialized(conversationId)
        }
        updateConversationState(conversationId) { current ->
            current.copy(messageNodes = current.messageNodes + userNode)
        }
        val perfEnabled = BuildConfig.DEBUG && runCatching { Log.isLoggable("AmberChatPerf", Log.DEBUG) }.getOrDefault(false)
        val persistStartedAt = if (perfEnabled) System.nanoTime() else 0L
        // An in-flight full save can rebase this append before the queued write acquires its lock.
        persistCurrentWindow(conversationId)
        onChatMessagePersisted?.invoke(conversationId, userNode)
        if (perfEnabled) {
            Log.d("AmberChatPerf", "appendUserMessage.persist elapsedMs=${(System.nanoTime() - persistStartedAt) / 1_000_000.0}")
        }
    }

    suspend fun appendCloudDialogueNode(
        conversationId: Uuid,
        node: MessageNode,
        titleHint: String? = null,
    ): Boolean = appendDialogueNode(conversationId, node, titleHint) == DialogueNodeAppendResult.Inserted

    private val crossDeviceCardWriteMutex = Mutex()

    internal fun crossDeviceCardNodeId(cardId: String): Uuid =
        Uuid.parse(java.util.UUID.nameUUIDFromBytes("crossDeviceCard:$cardId".toByteArray(Charsets.UTF_8)).toString())

    internal suspend fun findDialogueNodeOwner(nodeId: Uuid): Uuid? =
        conversationRepo.getConversationIdOfNode(nodeId)?.let(Uuid::parseOrNull)

    internal suspend fun findCrossDeviceCard(cardId: String): Pair<Uuid, app.amber.ai.ui.UIMessagePart.CrossDeviceCard>? {
        val owner = conversationRepo.getConversationIdOfNode(crossDeviceCardNodeId(cardId)) ?: return null
        val conversationId = Uuid.parse(owner)
        return findCrossDeviceCard(conversationId, cardId)?.let { conversationId to it }
    }

    internal suspend fun findCrossDeviceCard(conversationId: Uuid, cardId: String): app.amber.ai.ui.UIMessagePart.CrossDeviceCard? {
        val nodeId = crossDeviceCardNodeId(cardId)
        ensureInitialized(conversationId)
        val node = session(conversationId).state.value.messageNodes.firstOrNull { it.id == nodeId }
            ?: conversationRepo.getConversationNodeIndex(conversationId, nodeId.toString())?.let { index ->
                conversationRepo.getConversationNodeRange(conversationId, index, index).singleOrNull()
            }
        return node?.currentMessage?.parts?.filterIsInstance<app.amber.ai.ui.UIMessagePart.CrossDeviceCard>()
            ?.firstOrNull { it.cardId == cardId }
    }

    /**
     * Persists a [app.amber.ai.ui.UIMessagePart.CrossDeviceCard] into [conversationId], deduplicating
     * by `card.cardId`. If a card with the same `cardId` already exists in the conversation, updates
     * its status/payload in place instead of appending a duplicate bubble.
     */
    suspend fun upsertCrossDeviceCard(
        conversationId: Uuid,
        card: app.amber.ai.ui.UIMessagePart.CrossDeviceCard,
        hostSource: String? = null,
    ): Boolean = crossDeviceCardWriteMutex.withLock {
        val mainStart = reopenedMainStarts[conversationId]
        if (conversationId in deletedConversationIds) return@withLock false
        ensureInitialized(conversationId)
        fun mergeCard(part: UIMessagePart): UIMessagePart {
            if (part !is UIMessagePart.CrossDeviceCard || part.cardId != card.cardId) return part
            if (card.status == "pending" && part.status in setOf("done", "failed", "cancelled", "expired")) return part
            // An inbox snapshot taken before the download must not replace the resolved attachment.
            if (card.kind == "file" && "localPath" in part.payload && "localPath" !in card.payload) return part
            return card.copy(createdAt = part.createdAt)
        }
        withConversationWrite {
            val window = session(conversationId)
            if (mainStart != reopenedMainStarts[conversationId] || !window.timelineLoadState.value.initialized) {
                return@withConversationWrite false
            }
            val current = window.state.value
            val existingNodeIndex = current.messageNodes.indexOfFirst { node ->
                node.messages.any { msg ->
                    msg.parts.any { it is app.amber.ai.ui.UIMessagePart.CrossDeviceCard && it.cardId == card.cardId }
                }
            }
            val updatedNode = if (existingNodeIndex >= 0) {
                var changed = false
                val node = current.messageNodes[existingNodeIndex]
                val patched = node.copy(messages = node.messages.map { msg ->
                    msg.copy(parts = msg.parts.map { part ->
                        if (part !is app.amber.ai.ui.UIMessagePart.CrossDeviceCard || part.cardId != card.cardId) {
                            part
                        } else {
                            mergeCard(part).also { if (part != it) changed = true }
                        }
                    })
                })
                if (!changed) return@withConversationWrite false
                patched
            } else {
                val deterministicId = crossDeviceCardNodeId(card.cardId)
                val owner = conversationRepo.getConversationIdOfNode(deterministicId)
                if (owner != null) {
                    if (owner == conversationId.toString() && (card.kind == "orchestration" || card.cardId.startsWith("mac-task:") || card.kind == "file")) {
                        return@withConversationWrite conversationRepo.updateStoredMessageMetadata(conversationId, deterministicId) { message ->
                            message.copy(parts = message.parts.map(::mergeCard))
                        }
                    }
                    return@withConversationWrite false
                }
                val annotations = hostSource?.trim()?.lowercase()
                    ?.takeIf { it == "cloud" || it == "mac" }
                    ?.let { listOf(app.amber.ai.ui.UIMessageAnnotation.DialogueHostSource(it)) }
                    .orEmpty()
                val message = app.amber.ai.ui.UIMessage(
                    id = deterministicId,
                    role = app.amber.ai.core.MessageRole.ASSISTANT,
                    parts = listOf(card),
                    annotations = annotations,
                )
                MessageNode(id = deterministicId, messages = listOf(message), selectIndex = 0)
            }
            fun applyCard(nodes: List<MessageNode>): List<MessageNode> =
                if (existingNodeIndex >= 0) nodes.map { if (it.id == updatedNode.id) updatedNode else it }
                else if (nodes.any { it.id == updatedNode.id }) nodes else nodes + updatedNode
            val updated = current.copy(messageNodes = applyCard(current.messageNodes), updateAt = Instant.now())
            val written = persistConversationWindowInternal(conversationId, updated, indexFts = true)
            if (!written || conversationId in deletedConversationIds || isSuperseded(updated)) {
                return@withConversationWrite false
            }
            updateConversationState(conversationId) { latest ->
                if (latest === current) updated else latest.copy(
                    messageNodes = applyCard(latest.messageNodes),
                    updateAt = maxOf(latest.updateAt, updated.updateAt),
                )
            }
            if (window.state.value !== updated) {
                persistConversationWindowInternal(conversationId, snapshot = null, indexFts = true)
            }
            true
        }
    }

    /**
     * Creates a brand-new local conversation seeded with handoff context (contract §0.4):
     * source badge, summary, recent messages (up to 30), and optional pending task.
     */
    suspend fun createHandoffConversation(
        conversationId: Uuid,
        title: String,
        sourceLabel: String,
        summary: String,
        messages: List<app.amber.feature.macgateway.HandoffMessageItem>,
        pendingTask: String? = null,
        attachments: Map<String, app.amber.ai.ui.UIMessagePart> = emptyMap(),
    ): Conversation {
        ensureInitialized(conversationId)
        val headerText = buildString {
            append("从 ").append(sourceLabel).append(" 接力")
            if (summary.isNotBlank()) {
                append("\n\n").append(summary.trim())
            }
            if (!pendingTask.isNullOrBlank()) {
                append("\n\n待继续：").append(pendingTask.trim())
            }
        }
        val seededNodes = buildList {
            add(
                MessageNode(
                    messages = listOf(
                        app.amber.ai.ui.UIMessage(
                            role = app.amber.ai.core.MessageRole.ASSISTANT,
                            parts = listOf(app.amber.ai.ui.UIMessagePart.Text(headerText)),
                        ),
                    ),
                    selectIndex = 0,
                ),
            )
            messages.takeLast(app.amber.feature.macgateway.CrossDeviceUnifiedContract.MAX_HANDOFF_MESSAGES)
                .forEach { item ->
                    val sourceRole = item.role.trim().lowercase()
                    val trimmed = item.text.trim()
                    val parts = buildList {
                        if (trimmed.isNotEmpty()) {
                            val text = if (sourceRole == "system") "[来源系统记录] $trimmed" else trimmed
                            add(app.amber.ai.ui.UIMessagePart.Text(text))
                        }
                        item.attachments.mapNotNullTo(this) { attachments[it.relayId] }
                    }
                    if (parts.isEmpty()) return@forEach
                    val role = if (sourceRole == "user") {
                        app.amber.ai.core.MessageRole.USER
                    } else {
                        app.amber.ai.core.MessageRole.ASSISTANT
                    }
                    add(
                        MessageNode(
                            messages = listOf(
                                app.amber.ai.ui.UIMessage(
                                    role = role,
                                parts = parts,
                                ),
                            ),
                            selectIndex = 0,
                        ),
                    )
                }
        }
        val resolvedTitle = title.trim().ifBlank { "从 $sourceLabel 接力" }.take(64)
        return withConversationWrite {
            val current = session(conversationId).state.value
            if (conversationRepo.existsConversationById(conversationId)) return@withConversationWrite current
            val updated = current.copy(
                title = resolvedTitle,
                messageNodes = current.messageNodes + seededNodes,
                updateAt = Instant.now(),
            )
            check(persistConversationWindowInternal(conversationId, updated, indexFts = true, titleOverride = resolvedTitle))
            updateConversationState(conversationId) { updated }
            updated
        }
    }

    internal val collab get() = conversationRepo.collab

    /** Serialize with window checkpoints. Publish to the session only after Room commits. */
    internal suspend fun projectDelivery(
        target: CollabTarget,
        event: CollabEnvelope,
        node: MessageNode,
        card: UIMessagePart.CrossDeviceCard? = null,
        isCurrent: () -> Boolean = { true },
    ): DialogueNodeAppendResult {
        val id = Uuid.parseOrNull(target.conversation) ?: return DialogueNodeAppendResult.Rejected
        val messageId = node.currentMessage.id
        val cardId = card?.let { crossDeviceCardNodeId(it.cardId) }
        val start = reopenedMainStarts[id]
        if (existsConversation(id)) ensureInitialized(id)
        fun patch(message: app.amber.ai.ui.UIMessage) = message.copy(parts = message.parts.map {
            if (card != null && it is UIMessagePart.CrossDeviceCard && it.cardId == card.cardId &&
                it.status in setOf("pending", "running"))
                card.copy(createdAt = it.createdAt) else it
        })
        fun merge(nodes: List<MessageNode>, insert: Boolean): List<MessageNode> {
            val patched = if (cardId == null) nodes else nodes.map {
                if (it.id == cardId) it.copy(messages = it.messages.map(::patch)) else it
            }
            return if (insert && patched.none { it.id == messageId }) patched + node.copy(id = messageId) else patched
        }
        return withConversationWrite {
            withTimelineLock(id) {
                persistMutexes.computeIfAbsent(id) { Mutex() }.withLock {
                    val window = sessionOrNull(id)
                    var changed = false
                    val outcome = collab.project(target, event, messageId.toString(), cardId?.toString(), repairCard = card != null) { insert ->
                        val current = checkNotNull(window).state.value
                        val load = window.timelineLoadState.value
                        check(load.initialized && start == reopenedMainStarts[id] && !isSuperseded(current))
                        if (cardId != null && current.messageNodes.none { it.id == cardId }) {
                            conversationRepo.updateStoredMessageMetadata(id, cardId, ::patch)
                            invalidatePrewarmedOlderPage()
                        }
                        val nodes = merge(current.messageNodes, insert)
                        val dirty = nodes.mapIndexedNotNull { index, entry ->
                            if (current.messageNodes.getOrNull(index) == entry) null
                            else IndexedMessageNode(load.oldestLoadedIndex + index, entry)
                        }
                        if (dirty.isNotEmpty()) {
                            val updated = current.copy(messageNodes = nodes, updateAt = Instant.now())
                            conversationRepo.upsertConversationDirtyNodes(
                                updated, dirty, ftsNodes = dirty.map { it.node },
                                ftsDeleteNodeIds = listOfNotNull(cardId?.toString()),
                            )
                            changed = true
                        }
                        check(isCurrent() && id !in deletedConversationIds && start == reopenedMainStarts[id])
                    }
                    if (changed) {
                        persistedWindows.remove(id)
                        updateConversationState(id) { latest ->
                            latest.copy(messageNodes = merge(latest.messageNodes, outcome == DialogueNodeAppendResult.Inserted),
                                updateAt = Instant.now())
                        }
                    }
                    outcome
                }
            }
        }
    }

    internal suspend fun appendDialogueNode(
        conversationId: Uuid,
        node: MessageNode,
        titleHint: String? = null,
        beforeAssistantIds: Set<Uuid> = emptySet(),
        isCurrent: () -> Boolean = { true },
    ): DialogueNodeAppendResult {
        val mainStart = reopenedMainStarts[conversationId]
        if (conversationId in deletedConversationIds) return DialogueNodeAppendResult.Rejected
        ensureInitialized(conversationId)
        return withConversationWrite {
            val window = session(conversationId)
            if (mainStart != reopenedMainStarts[conversationId] || !window.timelineLoadState.value.initialized) {
                return@withConversationWrite DialogueNodeAppendResult.Rejected
            }
            val current = window.state.value
            val messageId = node.currentMessage.id
            if (current.messageNodes.any { entry -> entry.messages.any { it.id == messageId } } ||
                (window.timelineLoadState.value.oldestLoadedIndex > 0 &&
                    conversationRepo.findNodeIdForMessage(conversationId, messageId.toString()) != null)
            ) {
                return@withConversationWrite DialogueNodeAppendResult.AlreadyPresent
            }
            val title = current.title.ifBlank {
                titleHint?.lineSequence()?.map(String::trim)?.firstOrNull { it.isNotEmpty() }?.take(48).orEmpty()
            }
            persistDialogueChange(current, title, isCurrent) { nodes ->
                if (nodes.any { it.id == node.id }) nodes else nodes.insertDelivery(node, beforeAssistantIds)
            }
        }
    }

    /** Merge a sorted peer page once, without reordering local turns or splitting an active tool exchange. */
    internal suspend fun insertSyncedHistory(
        conversationId: Uuid,
        incoming: List<MessageNode>,
        isCurrent: () -> Boolean,
    ): DialogueNodeAppendResult {
        val start = reopenedMainStarts[conversationId]
        if (conversationId in deletedConversationIds) return DialogueNodeAppendResult.Rejected
        ensureInitialized(conversationId)
        val window = session(conversationId)
        val earliest = incoming.first().currentMessage.createdAt
        while (window.timelineLoadState.value.oldestLoadedIndex > 0 &&
            window.state.value.messageNodes.firstOrNull()?.currentMessage?.createdAt?.let { earliest < it } == true
        ) {
            if (!isCurrent()) return DialogueNodeAppendResult.Rejected
            if (!loadOlderTimelineBatch(conversationId, TIMELINE_PREFETCH_BATCH_SIZE)) break
        }
        return withConversationWrite {
            withTimelineLock(conversationId) {
                if (start != reopenedMainStarts[conversationId] || !window.timelineLoadState.value.initialized) {
                    return@withTimelineLock DialogueNodeAppendResult.Rejected
                }
                val current = window.state.value
                persistDialogueChange(current, current.title, isCurrent) { nodes ->
                    nodes.mergeSyncedHistory(incoming, window.isGenerating)
                }
            }
        }
    }

    private fun List<MessageNode>.mergeSyncedHistory(incoming: List<MessageNode>, generating: Boolean): List<MessageNode> {
        val existing = mapTo(hashSetOf()) { it.id }
        val additions = incoming.filter { existing.add(it.id) }
        if (additions.isEmpty()) return this
        val pending = indexOfFirst { node -> node.currentMessage.getTools().any { it.isPending || !it.isExecuted } }
        val protectedStart = if (generating || pending >= 0) {
            val end = if (pending >= 0) pending else lastIndex
            (end downTo 0).firstOrNull { index ->
                val msg = this[index].currentMessage
                msg.role == MessageRole.USER && !msg.hasRemoteDialogueSource()
            } ?: end.coerceAtLeast(0)
        } else size
        val merged = ArrayList<MessageNode>(size + additions.size)
        var next = 0
        forEachIndexed { index, local ->
            while (next < additions.size && (index == protectedStart ||
                    additions[next].currentMessage.createdAt < local.currentMessage.createdAt)) {
                merged.add(additions[next++])
            }
            merged.add(local)
        }
        while (next < additions.size) merged.add(additions[next++])
        return merged
    }

    private suspend fun persistDialogueChange(
        current: Conversation,
        title: String,
        isCurrent: () -> Boolean,
        merge: (List<MessageNode>) -> List<MessageNode>,
    ): DialogueNodeAppendResult {
        val conversationId = current.id
        val nodes = merge(current.messageNodes)
        if (nodes === current.messageNodes) return DialogueNodeAppendResult.AlreadyPresent
        val updated = current.copy(title = title, messageNodes = nodes, updateAt = Instant.now())
        val written = persistConversationWindowInternal(conversationId, updated, indexFts = true, titleOverride = title, isCurrent = isCurrent)
        if (!written || conversationId in deletedConversationIds || isSuperseded(updated)) {
            return DialogueNodeAppendResult.Rejected
        }
        updateConversationState(conversationId) { latest ->
            if (latest === current) updated else latest.copy(
                title = latest.title.ifBlank { title },
                messageNodes = merge(latest.messageNodes),
                updateAt = maxOf(latest.updateAt, updated.updateAt),
            )
        }
        if (session(conversationId).state.value !== updated) {
            persistConversationWindowInternal(conversationId, snapshot = null, indexFts = true)
        }
        return DialogueNodeAppendResult.Inserted
    }

    /**
     * Binds a canonical [originRef] (and optional authoritative [replyTo] / folded [reactions])
     * onto an already-appended local optimistic message bubble identified strictly by [localMessageId].
     * Never guesses by text, timestamp, or list index.
     */
    suspend fun bindCloudMessageOrigin(
        conversationId: Uuid,
        localMessageId: Uuid,
        gatewayId: String?,
        originRef: app.amber.ai.ui.MessageOriginRef,
        replyTo: app.amber.ai.ui.MessageReplyTo? = null,
        foldedReactions: Map<String, app.amber.ai.ui.MessageReactionState> = emptyMap(),
    ): Boolean {
        val mainStart = reopenedMainStarts[conversationId]
        if (conversationId in deletedConversationIds) return false
        ensureInitialized(conversationId)
        return withConversationWrite {
            // Serialize an offscreen ACK with reading and merging its timeline page.
            withTimelineLock(conversationId) {
                val window = session(conversationId)
                if (mainStart != reopenedMainStarts[conversationId] || !window.timelineLoadState.value.initialized) {
                    return@withTimelineLock false
                }
                fun bind(message: app.amber.ai.ui.UIMessage): app.amber.ai.ui.UIMessage {
                    if (message.id != localMessageId ||
                        (message.originGatewayId != null && message.originGatewayId != gatewayId)
                    ) return message
                    val previous = message.replyTo
                    val resolvedReply = if (previous?.unavailable == true &&
                        (replyTo == null || previous.toOriginRef() == replyTo.toOriginRef())
                    ) previous else replyTo ?: previous
                    return message.copy(
                        originRef = originRef,
                        originGatewayId = gatewayId,
                        replyTo = resolvedReply,
                        reactions = mergeReactionMaps(message.reactions, foldedReactions),
                    )
                }

                val current = window.state.value
                val index = current.messageNodes.indexOfFirst { node -> node.messages.any { it.id == localMessageId } }
                if (index < 0) {
                    if (window.timelineLoadState.value.oldestLoadedIndex == 0) return@withTimelineLock false
                    val updatedOffscreen = conversationRepo.updateStoredMessageMetadata(conversationId, localMessageId, ::bind)
                    if (updatedOffscreen) invalidatePrewarmedOlderPage(conversationId)
                    return@withTimelineLock updatedOffscreen
                }
                val node = current.messageNodes[index]
                val messages = node.messages.map(::bind)
                if (messages == node.messages) return@withTimelineLock false
                val updatedNodes = current.messageNodes.toMutableList()
                updatedNodes[index] = node.copy(messages = messages)
                val updated = current.copy(messageNodes = updatedNodes, updateAt = Instant.now())
                val written = persistConversationWindowInternal(conversationId, updated, indexFts = false)
                if (!written || conversationId in deletedConversationIds || isSuperseded(updated)) return@withTimelineLock false
                updateConversationState(conversationId) { latest ->
                    if (latest === current) updated else latest.copy(
                        messageNodes = latest.messageNodes.map { entry ->
                            if (entry.id == node.id) entry.copy(messages = entry.messages.map(::bind)) else entry
                        },
                        updateAt = maxOf(latest.updateAt, updated.updateAt),
                    )
                }
                if (window.state.value !== updated) {
                    persistConversationWindowInternal(conversationId, snapshot = null, indexFts = true)
                }
                true
            }
        }
    }

    /**
     * Applies a reaction update/withdrawal to the message whose canonical [target] matches
     * `originRef` (exact `(conversationId, originLedgerId, eventId)` match — never cross-ledger).
     * Returns `true` when the target bubble was found in the loaded window and persisted.
     */
    suspend fun applyMessageReaction(
        gatewayId: String?,
        target: app.amber.ai.ui.MessageOriginRef,
        actor: String,
        emoji: String?,
        seq: Long,
        updatedAtMs: Long,
        sourceLedgerId: String = "",
    ): Boolean {
        val conversationId = runCatching { Uuid.parse(target.conversationId) }.getOrNull() ?: return false
        val mainStart = reopenedMainStarts[conversationId]
        if (conversationId in deletedConversationIds) return false
        ensureInitialized(conversationId)
        return withConversationWrite {
            val window = session(conversationId)
            if (mainStart != reopenedMainStarts[conversationId] || !window.timelineLoadState.value.initialized) {
                return@withConversationWrite false
            }
            val current = window.state.value
            var targetMatched = false
            var changed = false
            val updatedNodes = current.messageNodes.map { node ->
                var nodeChanged = false
                val updatedMessages = node.messages.map { msg ->
                    val matchesCanonical = msg.originGatewayId == gatewayId && msg.originRef == target
                    if (!matchesCanonical) {
                        msg
                    } else {
                        targetMatched = true
                        val existing = msg.reactions[actor]
                        val shouldApply = shouldApplyReactionUpdate(
                            existing = existing,
                            incomingSeq = seq,
                            incomingUpdatedAtMs = updatedAtMs,
                            incomingSourceLedgerId = sourceLedgerId,
                        )
                        if (!shouldApply) {
                            msg
                        } else {
                            val nextReactions = msg.reactions.toMutableMap()
                            if (emoji.isNullOrBlank()) {
                                nextReactions.remove(actor)
                            } else {
                                nextReactions[actor] = app.amber.ai.ui.MessageReactionState(
                                    emoji = emoji,
                                    seq = seq,
                                    updatedAtMs = updatedAtMs,
                                    sourceLedgerId = sourceLedgerId,
                                )
                            }
                            if (nextReactions == msg.reactions) {
                                msg
                            } else {
                                nodeChanged = true
                                changed = true
                                msg.copy(reactions = nextReactions.toMap())
                            }
                        }
                    }
                }
                if (nodeChanged) node.copy(messages = updatedMessages) else node
            }
            if (!changed) return@withConversationWrite targetMatched
            val updated = current.copy(messageNodes = updatedNodes, updateAt = Instant.now())
            val written = persistConversationWindowInternal(conversationId, updated, indexFts = false)
            if (!written || conversationId in deletedConversationIds || isSuperseded(updated)) return@withConversationWrite false
            updateConversation(conversationId, updated)
            true
        }
    }

    /**
     * Attaches or removes a local agent emoji reaction on a message in [conversationId].
     * When [targetMessageId] is null/blank, targets the latest [app.amber.ai.core.MessageRole.USER]
     * message in the loaded conversation window.
     */
    suspend fun applyLocalAgentReaction(
        conversationId: Uuid,
        targetMessageId: String? = null,
        emoji: String?,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): LocalMessageReactionResult {
        val normalizedEmoji = emoji?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedTargetId = targetMessageId?.trim()?.takeIf { it.isNotEmpty() }
        val mainStart = reopenedMainStarts[conversationId]
        if (conversationId in deletedConversationIds) {
            return LocalMessageReactionResult(applied = false, messageId = null, emoji = normalizedEmoji, changed = false)
        }
        ensureInitialized(conversationId)
        return withConversationWrite {
            val window = session(conversationId)
            if (mainStart != reopenedMainStarts[conversationId] || !window.timelineLoadState.value.initialized) {
                return@withConversationWrite LocalMessageReactionResult(
                    applied = false,
                    messageId = null,
                    emoji = normalizedEmoji,
                    changed = false,
                )
            }
            val current = window.state.value
            val targetNodeIndex = current.messageNodes.indexOfLast { node ->
                val message = node.currentMessage
                message.role == app.amber.ai.core.MessageRole.USER &&
                    (normalizedTargetId == null || message.id.toString() == normalizedTargetId ||
                        message.originRef?.eventId == normalizedTargetId)
            }
            if (targetNodeIndex < 0) {
                return@withConversationWrite LocalMessageReactionResult(
                    applied = false,
                    messageId = null,
                    emoji = normalizedEmoji,
                    changed = false,
                )
            }
            val targetNode = current.messageNodes[targetNodeIndex]
            val targetMessage = targetNode.currentMessage
            val actor = app.amber.ai.ui.MESSAGE_REACTION_ACTOR_AGENT
            val existing = targetMessage.reactions[actor]
            if (existing?.emoji == normalizedEmoji) {
                return@withConversationWrite LocalMessageReactionResult(
                    applied = true,
                    messageId = targetMessage.id.toString(),
                    emoji = normalizedEmoji,
                    changed = false,
                )
            }
            val nextReactions = targetMessage.reactions.toMutableMap()
            if (normalizedEmoji == null) {
                nextReactions.remove(actor)
            } else {
                nextReactions[actor] = app.amber.ai.ui.MessageReactionState(
                    emoji = normalizedEmoji,
                    seq = (existing?.seq ?: 0L) + 1L,
                    updatedAtMs = updatedAtMs,
                    sourceLedgerId = app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID,
                )
            }
            val updatedNodes = current.messageNodes.mapIndexed { idx, node ->
                if (idx != targetNodeIndex) {
                    node
                } else {
                    node.copy(
                        messages = node.messages.mapIndexed { msgIdx, msg ->
                            if (msgIdx == node.selectIndex) msg.copy(reactions = nextReactions.toMap()) else msg
                        },
                    )
                }
            }
            val updated = current.copy(messageNodes = updatedNodes, updateAt = Instant.now())
            val written = persistConversationWindowInternal(conversationId, updated, indexFts = false)
            if (!written || conversationId in deletedConversationIds || isSuperseded(updated)) {
                return@withConversationWrite LocalMessageReactionResult(
                    applied = false,
                    messageId = targetMessage.id.toString(),
                    emoji = normalizedEmoji,
                    changed = false,
                )
            }
            updateConversation(conversationId, updated)
            LocalMessageReactionResult(
                applied = true,
                messageId = targetMessage.id.toString(),
                emoji = normalizedEmoji,
                changed = true,
            )
        }
    }

    /**
     * Applies any persisted folded reactions whose targets are present in the loaded conversation window.
     */
    suspend fun reconcileFoldedReactions(
        conversationId: Uuid,
        foldedByCanonicalKey: Map<String, Map<String, app.amber.ai.ui.MessageReactionState>>,
        gatewayId: String?,
    ): Boolean {
        if (foldedByCanonicalKey.isEmpty() || conversationId in deletedConversationIds) return false
        ensureInitialized(conversationId)
        return withConversationWrite {
            val window = session(conversationId)
            if (!window.timelineLoadState.value.initialized) return@withConversationWrite false
            val current = window.state.value
            var changed = false
            val updatedNodes = current.messageNodes.map { node ->
                var nodeChanged = false
                val updatedMessages = node.messages.map { msg ->
                    if (msg.originGatewayId != gatewayId) return@map msg
                    val origin = msg.originRef ?: return@map msg
                    val folded = foldedByCanonicalKey[origin.canonicalKey()] ?: return@map msg
                    val merged = mergeReactionMaps(msg.reactions, folded)
                    if (merged == msg.reactions) {
                        msg
                    } else {
                        nodeChanged = true
                        changed = true
                        msg.copy(reactions = merged)
                    }
                }
                if (nodeChanged) node.copy(messages = updatedMessages) else node
            }
            if (!changed) return@withConversationWrite false
            val updated = current.copy(messageNodes = updatedNodes, updateAt = Instant.now())
            val written = persistConversationWindowInternal(conversationId, updated, indexFts = false)
            if (!written || conversationId in deletedConversationIds || isSuperseded(updated)) return@withConversationWrite false
            updateConversation(conversationId, updated)
            true
        }
    }

    private fun shouldApplyReactionUpdate(
        existing: app.amber.ai.ui.MessageReactionState?,
        incomingSeq: Long,
        incomingUpdatedAtMs: Long,
        incomingSourceLedgerId: String,
    ): Boolean {
        if (existing == null) return true
        val sameStream = existing.sourceLedgerId == incomingSourceLedgerId ||
            existing.sourceLedgerId.isBlank() ||
            incomingSourceLedgerId.isBlank()
        return if (sameStream) {
            incomingSeq >= existing.seq
        } else {
            // Never compare seq numbers across two independent ledgers.
            incomingUpdatedAtMs >= existing.updatedAtMs
        }
    }

    private fun mergeReactionMaps(
        current: Map<String, app.amber.ai.ui.MessageReactionState>,
        incoming: Map<String, app.amber.ai.ui.MessageReactionState>,
    ): Map<String, app.amber.ai.ui.MessageReactionState> {
        if (incoming.isEmpty()) return current
        val result = current.toMutableMap()
        incoming.forEach { (actor, state) ->
            if (shouldApplyReactionUpdate(
                    existing = result[actor],
                    incomingSeq = state.seq,
                    incomingUpdatedAtMs = state.updatedAtMs,
                    incomingSourceLedgerId = state.sourceLedgerId,
                )
            ) {
                if (state.emoji.isBlank()) {
                    result.remove(actor)
                } else {
                    result[actor] = state
                }
            }
        }
        return result.toMap()
    }

    internal suspend fun checkpointConversation(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false,
    ): Boolean {
        val now = System.currentTimeMillis()
        val last = generationCheckpointAt[conversationId] ?: 0L
        if (!force && now - last < GENERATION_CHECKPOINT_INTERVAL_MS) return false
        generationCheckpointAt[conversationId] = now
        val startedAt = if (BuildConfig.DEBUG) System.nanoTime() else 0L
        return runCatching {
            persistConversationWindow(
                conversationId = conversationId,
                conversation = conversation,
                indexFts = force,
            )
            if (BuildConfig.DEBUG) {
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000.0
                Log.d(
                    "AmberChatPerf",
                    "checkpointConversation force=$force nodes=${conversation.messageNodes.size} " +
                        "elapsedMs=${String.format(Locale.US, "%.2f", elapsedMs)}",
                )
            }
            true
        }.onFailure { error ->
            Log.w(TAG, "checkpointConversation failed for $conversationId", error)
        }.getOrDefault(false)
    }

    internal suspend fun persistConversationWindow(
        conversationId: Uuid,
        conversation: Conversation,
        indexFts: Boolean,
    ) {
        withConversationWrite {
            persistConversationWindowInternal(conversationId, conversation, indexFts)
        }
    }

    // Voice callbacks project changes synchronously. Read the window under the same write
    // lock as task checkpoints so a delayed transcript save cannot replay an older snapshot.
    internal suspend fun persistCurrentWindow(conversationId: Uuid) = withConversationWrite {
        persistConversationWindowInternal(conversationId, snapshot = null, indexFts = true)
    }

    private suspend fun persistConversationWindowInternal(
        conversationId: Uuid,
        snapshot: Conversation?,
        indexFts: Boolean,
        titleOverride: String? = null,
        isCurrent: () -> Boolean = { true },
    ): Boolean {
        val mutex = persistMutexes.computeIfAbsent(conversationId) { Mutex() }
        return mutex.withLock {
            if (!isCurrent()) return@withLock false
            val conversation = snapshot ?: sessionOrNull(conversationId)?.state?.value ?: return@withLock false
            if (conversationId in deletedConversationIds || isSuperseded(conversation)) return@withLock false
            val exists = conversationRepo.existsConversationById(conversation.id)
            if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
                return@withLock false
            }
            if (!exists) {
                val inserted = conversationRepo.insertConversation(conversation, isCurrent)
                if (inserted) {
                    persistedWindows[conversationId] = PersistedWindowSnapshot(
                        firstNodeIndex = 0,
                        nodes = conversation.messageNodes,
                        ftsUnindexedNodeIds = emptySet(),
                    )
                }
                return@withLock inserted
            }
            val loadState = session(conversationId).timelineLoadState.value
            if (!loadState.initialized) {
                return@withLock saveConversationInternalLocked(conversationId, conversation)
            }
            // A window checkpoint may have queued before a metadata command. It owns
            // message content; the current session owns the latest title and suggestions.
            val current = getConversationFlow(conversationId).value
            val checkpoint = conversation.copy(
                title = titleOverride ?: current.title,
                chatSuggestions = current.chatSuggestions,
                updateAt = maxOf(conversation.updateAt, current.updateAt),
            )
            val startIndex = loadState.oldestLoadedIndex.coerceAtLeast(0)
            val newNodes = checkpoint.messageNodes
            val prev = persistedWindows[conversationId]
            val canIncremental = prev != null &&
                prev.firstNodeIndex == startIndex &&
                newNodes.size >= prev.nodes.size &&
                prev.nodes.indices.all { i -> newNodes[i].id == prev.nodes[i].id }

            if (canIncremental) {
                val prevNodes = prev!!.nodes
                val dirtyNodes = ArrayList<IndexedMessageNode>(2)
                for (i in prevNodes.indices) {
                    val candidate = newNodes[i]
                    if (candidate != prevNodes[i]) {
                        dirtyNodes.add(IndexedMessageNode(startIndex + i, candidate))
                    }
                }
                for (i in prevNodes.size until newNodes.size) {
                    dirtyNodes.add(IndexedMessageNode(startIndex + i, newNodes[i]))
                }
                val dirtyIds = dirtyNodes.mapTo(HashSet(dirtyNodes.size)) { it.node.id }
                if (indexFts) {
                    val ftsCandidateIds = if (prev.ftsUnindexedNodeIds.isEmpty()) {
                        dirtyIds
                    } else {
                        HashSet<Uuid>(prev.ftsUnindexedNodeIds.size + dirtyIds.size).apply {
                            addAll(prev.ftsUnindexedNodeIds)
                            addAll(dirtyIds)
                        }
                    }
                    val ftsNodes = if (ftsCandidateIds.isEmpty()) {
                        emptyList()
                    } else {
                        newNodes.filter { it.id in ftsCandidateIds }
                    }
                    val existingPrevIds = if (ftsNodes.isEmpty()) {
                        emptySet()
                    } else {
                        prevNodes.mapTo(HashSet(prevNodes.size)) { it.id }
                    }
                    val ftsDeleteNodeIds = ftsNodes.asSequence()
                        .filter { it.id in existingPrevIds }
                        .map { it.id.toString() }
                        .toList()
                    conversationRepo.upsertConversationDirtyNodes(
                        conversation = checkpoint,
                        dirtyNodes = dirtyNodes,
                        ftsNodes = ftsNodes,
                        ftsDeleteNodeIds = ftsDeleteNodeIds,
                        isCurrent = isCurrent,
                    )
                    persistedWindows[conversationId] = PersistedWindowSnapshot(
                        firstNodeIndex = startIndex,
                        nodes = newNodes,
                        ftsUnindexedNodeIds = emptySet(),
                    )
                } else {
                    conversationRepo.upsertConversationDirtyNodes(
                        conversation = checkpoint,
                        dirtyNodes = dirtyNodes,
                    )
                    val nextUnindexed = if (dirtyIds.isEmpty()) {
                        prev.ftsUnindexedNodeIds
                    } else {
                        prev.ftsUnindexedNodeIds + dirtyIds
                    }
                    persistedWindows[conversationId] = PersistedWindowSnapshot(
                        firstNodeIndex = startIndex,
                        nodes = newNodes,
                        ftsUnindexedNodeIds = nextUnindexed,
                    )
                }
                incrementalPersistCount.incrementAndGet()
            } else {
                // A terminal projection can retract a standalone voice echo.
                // Only the current window owns its previously persisted tail.
                val removedTail = if (conversation.messageNodes === current.messageNodes &&
                    prev?.firstNodeIndex == startIndex &&
                    newNodes.size < prev.nodes.size
                ) {
                    val retained = newNodes.mapTo(hashSetOf()) { it.id }
                    prev.nodes.drop(newNodes.size).filterNot { it.id in retained }.map { it.id.toString() }
                } else emptyList()
                conversationRepo.upsertConversationWindow(
                    conversation = checkpoint,
                    removedTailNodeIds = removedTail,
                    firstNodeIndex = startIndex,
                    indexFts = indexFts,
                    isCurrent = isCurrent,
                )
                persistedWindows[conversationId] = PersistedWindowSnapshot(
                    firstNodeIndex = startIndex,
                    nodes = newNodes,
                    ftsUnindexedNodeIds = if (indexFts) {
                        emptySet()
                    } else {
                        newNodes.mapTo(HashSet(newNodes.size)) { it.id }
                    },
                )
            }
            true
        }
    }

    private suspend fun <T> withConversationWrite(block: suspend () -> T): T {
        val gate = restoreWriteGate
        return if (gate == null) {
            block()
        } else {
            gate.withCurrentWriterOrCancel(block)
        }
    }

    override fun updateConversation(
        conversationId: Uuid,
        conversation: Conversation,
        checkDeletedFiles: Boolean,
    ) {
        if (conversation.id != conversationId || isSuperseded(conversation)) return
        val session = session(conversationId)
        // This API only projects the conversation into the in-memory session.
        // Physical attachment cleanup belongs to saveConversationInternal,
        // where the suspend caller's restore epoch is available. Keeping the
        // old compatibility flag avoids breaking ConversationAccess callers,
        // while preventing a synchronous update from scheduling cleanup under
        // a newer epoch after an older generation resumes.
        session.state.value = conversation
        session.refreshTimelineNodeCount()
    }

    override fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        val session = session(conversationId)
        session.state.update { current ->
            update(current).takeIf { it.id == conversationId } ?: current
        }
        session.refreshTimelineNodeCount()
    }

    private fun checkFilesDelete(
        newConversation: Conversation,
        oldConversation: Conversation,
        expectedRestoreEpoch: Long? = null,
    ) {
        val retainedFiles = newConversation.files.toHashSet()
        val removedFiles = oldConversation.files.filterNot(retainedFiles::contains)
        if (removedFiles.isEmpty()) return

        filesManager.deleteChatFiles(removedFiles, expectedRestoreEpoch)
        Log.w(TAG, "checkFilesDelete: $removedFiles")
    }

    override suspend fun saveConversation(conversationId: Uuid, conversation: Conversation): Boolean =
        withConversationWrite { saveConversationInternal(conversationId, conversation) }

    suspend fun updateTitle(conversationId: Uuid, title: String) =
        updateMetadata(conversationId, title = title)

    suspend fun updateSuggestions(conversationId: Uuid, suggestions: List<String>) =
        updateMetadata(conversationId, suggestions = suggestions)

    private suspend fun updateMetadata(conversationId: Uuid, title: String? = null, suggestions: List<String>? = null) {
        withConversationWrite {
            if (conversationId in deletedConversationIds) return@withConversationWrite
            val updatedAt = Instant.now()
            conversationRepo.updateConversationMetadata(
                conversationId, title = title, chatSuggestions = suggestions, updateAt = updatedAt,
            )
            // Streaming can publish a newer tail while Room commits metadata.
            // Patch the latest projection instead of restoring a pre-write snapshot.
            updateConversationState(conversationId) { current ->
                current.copy(
                    title = title ?: current.title,
                    chatSuggestions = suggestions ?: current.chatSuggestions,
                    updateAt = maxOf(current.updateAt, updatedAt),
                )
            }
        }
    }

    internal suspend fun setPinnedStatus(conversationId: Uuid, pinned: Boolean) = withConversationWrite {
        conversationRepo.setPinStatus(conversationId, pinned)
        sessionOrNull(conversationId)?.state?.update { it.copy(isPinned = pinned) }
    }

    suspend fun togglePinnedStatus(conversationId: Uuid) {
        withConversationWrite {
            conversationRepo.togglePinStatus(conversationId)
        }
    }

    internal suspend fun saveMessageEdit(original: Conversation, edited: Conversation) {
        val saved = withConversationWrite { saveConversationInternal(original.id, edited, original) }
        check(saved) { "会话未保存" }
    }

    private suspend fun saveConversationInternal(
        conversationId: Uuid,
        conversation: Conversation,
        editBase: Conversation? = null,
    ): Boolean {
        val mutex = persistMutexes.computeIfAbsent(conversationId) { Mutex() }
        return mutex.withLock {
            saveConversationInternalLocked(conversationId, conversation, editBase)
        }
    }

    private suspend fun saveConversationInternalLocked(
        conversationId: Uuid,
        requested: Conversation,
        editBase: Conversation? = null,
    ): Boolean {
        if (conversationId in deletedConversationIds || isSuperseded(requested)) return false
        val session = session(conversationId)
        val previousConversation = session.state.value
        // An input can land while the editor invalidates compacts, before it gets the write lock.
        val conversation = if (editBase != null && previousConversation !== editBase) {
            mergeChangesDuringSave(editBase, requested, previousConversation)
        } else requested
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return false // 新会话且为空时不保存
        }

        val loadState = session.timelineLoadState.value
        val updatedConversation = if (exists && (!loadState.initialized || !loadState.isFullyLoaded || loadState.oldestLoadedIndex > 0)) {
            // Read unloaded history without publishing a different window on a failed save.
            val full = conversationRepo.getConversationById(conversationId) ?: return false
            mergeConversationWindowIntoFull(full, conversation)
        } else conversation
        val expectedRestoreEpoch = captureRestoreEpoch()
        if (!exists) {
            if (!conversationRepo.insertConversation(updatedConversation)) return false
        } else {
            conversationRepo.updateConversation(updatedConversation)
        }
        persistedWindows[conversationId] = PersistedWindowSnapshot(
            firstNodeIndex = 0,
            nodes = updatedConversation.messageNodes,
            ftsUnindexedNodeIds = emptySet(),
        )
        invalidatePrewarmedOlderPage(conversationId)
        if (conversationId in deletedConversationIds || isSuperseded(updatedConversation)) return false
        // Streaming and voice callbacks may have changed the projection while Room was writing.
        updateConversationState(conversationId) { latest ->
            if (latest === previousConversation) updatedConversation
            else mergeChangesDuringSave(previousConversation, updatedConversation, latest)
        }
        session.markFullyLoaded()
        checkFilesDelete(session.state.value, previousConversation, expectedRestoreEpoch)
        return true
    }

    private fun mergeChangesDuringSave(before: Conversation, saved: Conversation, latest: Conversation): Conversation {
        val original = before.messageNodes.associateBy { it.id }
        val changes = latest.messageNodes.filter { it != original[it.id] }.associateBy { it.id }
        val savedIds = saved.messageNodes.mapTo(HashSet()) { it.id }
        // A newer projection still contains the pre-save nodes. Never append a deleted node back.
        val nodes = saved.messageNodes.map { changes[it.id] ?: it } +
            changes.values.filter { it.id !in original && it.id !in savedIds }
        return saved.copy(
            messageNodes = nodes,
            title = if (latest.title != before.title) latest.title else saved.title,
            chatSuggestions = if (latest.chatSuggestions != before.chatSuggestions) latest.chatSuggestions else saved.chatSuggestions,
            autoApproveToolCalls = if (latest.autoApproveToolCalls != before.autoApproveToolCalls) latest.autoApproveToolCalls else saved.autoApproveToolCalls,
            isPinned = if (latest.isPinned != before.isPinned) latest.isPinned else saved.isPinned,
            updateAt = maxOf(latest.updateAt, saved.updateAt),
        )
    }

    private fun mergeConversationWindowIntoFull(
        fullConversation: Conversation,
        windowConversation: Conversation,
    ): Conversation {
        val windowNodesById = windowConversation.messageNodes.associateBy { it.id }
        val mergedNodes = fullConversation.messageNodes
            .map { node -> windowNodesById[node.id] ?: node }
            .toMutableList()
        val fullNodeIds = fullConversation.messageNodes.mapTo(mutableSetOf()) { it.id }
        windowConversation.messageNodes
            .filterNot { it.id in fullNodeIds }
            .forEach { mergedNodes.add(it) }

        return fullConversation.copy(
            assistantId = windowConversation.assistantId,
            title = windowConversation.title,
            chatSuggestions = windowConversation.chatSuggestions,
            isPinned = windowConversation.isPinned,
            autoApproveToolCalls = windowConversation.autoApproveToolCalls,
            updateAt = windowConversation.updateAt,
            messageNodes = mergedNodes,
        )
    }

    fun markConversationRestored(conversationId: Uuid) {
        if (reopenedMainStarts.remove(conversationId) != null) {
            sessions[conversationId]?.invalidateAfterRestore()
        }
        persistedWindows.remove(conversationId)
        invalidatePrewarmedOlderPage(conversationId)
        deletedConversationIds.remove(conversationId)
        deletedConversationRestoreEpochs.remove(conversationId)
        pendingMainCleanup.remove(conversationId)?.complete(Unit)
    }

    private fun isSuperseded(conversation: Conversation): Boolean =
        reopenedMainStarts[conversation.id]?.let { it.toEpochMilli() != conversation.createAt.toEpochMilli() } == true

    private suspend fun finishDeletion(conversation: Conversation, deferCleanup: Boolean) {
        val id = conversation.id
        persistedWindows.remove(id)
        invalidatePrewarmedOlderPage(id)
        if (isMainConversation(id)) {
            conversationInitMutexes.computeIfAbsent(id) { Mutex() }.withLock {
                val start = Instant.ofEpochMilli(maxOf(System.currentTimeMillis(), conversation.createAt.toEpochMilli() + 1))
                if (deferCleanup) pendingMainCleanup[id] = CompletableDeferred()
                reopenedMainStarts[id] = start
                sessions[id]?.invalidateAfterRestore()
                if (!deferCleanup) deletedConversationIds.remove(id)
            }
        }
        if (!deferCleanup) deletedConversationRestoreEpochs.remove(id)
    }

    suspend fun purgeDeletedConversation(conversation: Conversation) {
        val invocationEpoch = captureRestoreEpoch()
        // A successful/partial restore clears the tombstone. A late snackbar
        // callback must therefore be a no-op rather than treating its missing
        // epoch as a new user write and deleting restored attachments.
        if (conversation.id !in deletedConversationIds) return
        val expectedRestoreEpoch = deletedConversationRestoreEpochs[conversation.id] ?: invocationEpoch
        val pending = pendingMainCleanup[conversation.id]
        try {
            withRestoreEpoch(expectedRestoreEpoch) {
                conversationRepo.cleanupDeletedConversation(
                    conversation = conversation,
                    expectedRestoreEpoch = expectedRestoreEpoch,
                )
            }
        } catch (e: Throwable) {
            pending?.completeExceptionally(e)
            throw e
        }
        if (reopenedMainStarts.containsKey(conversation.id)) deletedConversationIds.remove(conversation.id)
        pendingMainCleanup.remove(conversation.id)?.complete(Unit)
        if (expectedRestoreEpoch == null) {
            deletedConversationRestoreEpochs.remove(conversation.id)
        } else {
            deletedConversationRestoreEpochs.remove(conversation.id, expectedRestoreEpoch)
        }
    }

    fun getGenerationJobStateFlow(conversationId: Uuid): StateFlow<Job?> = session(conversationId).generationJob
    fun addConversationReference(conversationId: Uuid): Int = session(conversationId).acquire()
    fun removeConversationReference(conversationId: Uuid): Int? = sessions[conversationId]?.release()

    internal fun clearCheckpoint(conversationId: Uuid) {
        generationCheckpointAt.remove(conversationId)
    }

    internal suspend fun persistFinalWindow(
        conversationId: Uuid,
        checkpointed: Boolean,
        checkpointConversation: Conversation,
        checkpointLoadState: ConversationTimelineLoadState,
    ): Conversation = withConversationWrite {
        val finalConversation = getConversationFlow(conversationId).value
        if (!checkpointed || finalConversation !== checkpointConversation ||
            session(conversationId).timelineLoadState.value != checkpointLoadState
        ) {
            persistConversationWindowInternal(conversationId, finalConversation, indexFts = true)
        }
        finalConversation
    }

    internal suspend fun conversationForGeneration(
        conversationId: Uuid,
        preserveActiveTurns: Boolean = false,
    ): Conversation {
        val perfEnabled = BuildConfig.DEBUG && runCatching { Log.isLoggable("AmberChatPerf", Log.DEBUG) }.getOrDefault(false)
        val startedAt = if (perfEnabled) System.nanoTime() else 0L
        val full = loadFullConversationForGeneration(conversationId)
        if (perfEnabled) {
            Log.d("AmberChatPerf", "conversationForGeneration.load nodes=${full.messageNodes.size} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000.0}")
        }
        if (preserveActiveTurns) {
            return full
        }
        val sanitized = sanitizeInvalidMessagesForGeneration(full)
        if (sanitized != full) {
            withConversationWrite {
                persistMutexes.computeIfAbsent(conversationId) { Mutex() }.withLock {
                    conversationRepo.updateConversation(sanitized)
                    persistedWindows[conversationId] = PersistedWindowSnapshot(
                        firstNodeIndex = 0,
                        nodes = sanitized.messageNodes,
                        ftsUnindexedNodeIds = emptySet(),
                    )
                    invalidatePrewarmedOlderPage(conversationId)
                    replaceSessionWithFullConversation(conversationId, sanitized)
                }
            }
        }
        return sanitized
    }

    internal fun markDeleted(conversationId: Uuid, expectedRestoreEpoch: Long?) {
        deletedConversationIds.add(conversationId)
        expectedRestoreEpoch?.let { deletedConversationRestoreEpochs[conversationId] = it }
    }

    internal suspend fun deletePersisted(conversation: Conversation, deferCleanup: Boolean, expectedRestoreEpoch: Long?) {
        withRestoreEpoch(expectedRestoreEpoch) {
            conversationRepo.deleteConversation(conversation, deferCleanup = deferCleanup)
        }
        finishDeletion(conversation, deferCleanup)
    }

    internal suspend fun rollbackDeletionIfPresent(conversationId: Uuid) {
        if (conversationRepo.existsConversationById(conversationId)) markConversationRestored(conversationId)
    }

    internal suspend fun canContinueHandoffIn(conversationId: Uuid): Boolean =
        conversationId !in deletedConversationIds &&
            (sessions[conversationId]?.timelineLoadState?.value?.initialized == true || existsConversation(conversationId))

    internal suspend fun existsConversation(conversationId: Uuid): Boolean =
        conversationRepo.existsConversationById(conversationId)

    internal suspend fun listConversations(): List<Conversation> = conversationRepo.getConversations().first()

    internal suspend fun deleteAllPersisted(conversations: List<Conversation>, expectedRestoreEpoch: Long?) {
        for (conversation in conversations) {
            deletePersisted(conversation, deferCleanup = false, expectedRestoreEpoch = expectedRestoreEpoch)
        }
    }

    private suspend fun captureRestoreEpoch(): Long? {
        val gate = restoreWriteGate ?: return null
        return coroutineContext[SyncRestoreWriteEpoch]?.value ?: gate.currentEpoch()
    }

    private suspend fun <T> withRestoreEpoch(expectedRestoreEpoch: Long?, block: suspend () -> T): T {
        val gate = restoreWriteGate ?: return block()
        val epoch = expectedRestoreEpoch ?: coroutineContext[SyncRestoreWriteEpoch]?.value ?: gate.currentEpoch()
        return withContext(SyncRestoreWriteEpoch(epoch)) { block() }
    }
}
