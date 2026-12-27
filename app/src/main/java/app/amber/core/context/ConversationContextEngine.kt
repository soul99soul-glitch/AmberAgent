package app.amber.core.context

import app.amber.ai.core.ReasoningLevel
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.settings.resolveSessionDefaults
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.TextModelGateway
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.agent.AppScope
import app.amber.feature.prompts.AgentPromptConfigRepository
import app.amber.core.settings.Settings
import app.amber.core.settings.toCompactPolicy
import app.amber.core.ai.toContextGenerationSettings
import app.amber.core.model.Conversation
import app.amber.core.utils.applyPlaceholders
import app.amber.core.utils.appLocaleDisplayName
import kotlin.uuid.Uuid

private const val TAG = "ConversationContextEngine"
private const val COMPACTION_TIMEOUT_MS = 45_000L

// Limit manual summary updates to roughly one frame at 30 Hz.
private const val STREAM_FLUSH_INTERVAL_MS = 33L

class ConversationContextEngine(
    private val providerCatalog: ProviderCatalog,
    private val json: Json,
    private val contextRepository: ConversationContextRepository,
    private val appScope: AppScope,
    private val capabilitySnapshotBuilder: AgentCapabilitySnapshotBuilder,
    private val promptConfigRepository: AgentPromptConfigRepository,
    private val context: Context,
    // Jev 长工具结果语义投影；null 保持纯确定性准备路径。
    private val toolOutputProjector: app.amber.core.jev.JevToolOutputProjector? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pluginEvents: app.amber.feature.plugin.PluginEventRuntime? = null,
) {
    private val compactMutex = Mutex()
    private val scheduledArchives = ConcurrentHashMap.newKeySet<Uuid>()

    private val _compactLifecycleStates = MutableStateFlow<Map<String, CompactLifecycleState>>(emptyMap())
    val compactLifecycleStates: StateFlow<Map<String, CompactLifecycleState>> =
        _compactLifecycleStates.asStateFlow()

    suspend fun prepareContext(
        conversation: Conversation?,
        settings: ContextGenerationSettings,
        messages: List<UIMessage>,
        tools: List<Tool>,
        contextMessageSize: Int,
        currentUserId: Uuid?,
        jevRunKey: String? = null,
    ): PreparedContext {
        val policy = settings.policy
        val compacts = if (conversation != null && policy.enabled) {
            val historyIds = archiveIdsBeforeCurrentTurn(conversation, messages, currentUserId)
            CompactSummaryPayloads.validCompletedCompacts(contextRepository.getCompacts(conversation.id), historyIds)
        } else {
            emptyList()
        }
        val projected = ConversationContextPlanner.prepareMessages(
            messages = messages,
            activeCompacts = compacts,
            policy = policy,
            contextMessageSize = contextMessageSize,
            existingMessageIds = compacts.flatMapTo(HashSet()) { it.sourceMessageIds },
            currentUserId = currentUserId.takeIf { conversation != null },
        )
        val result = if (conversation == null && policy.enabled) {
            val keepRecentMessages = (policy.keepRecentTurns * 2).coerceAtLeast(4)
            toolOutputProjector?.projectMessages(
                PreparedContextEditor.edit(projected, keepRecentMessages).messages,
                jevRunKey,
            ) ?: projected
        } else {
            projected
        }
        val activeTasks = conversation?.let { capabilitySnapshotBuilder.activeTasks(it.id.toString()) }.orEmpty()
        val prepared = when {
            compacts.isNotEmpty() -> listOf(capabilitySnapshotBuilder.build(tools, activeTasks)) + result
            activeTasks.isNotEmpty() -> listOf(
                UIMessage.system("Active tasks for this conversation:\n${capabilitySnapshotBuilder.taskContext(activeTasks)}"),
            ) + result
            else -> result
        }
        val estimate = ConversationContextPlanner.estimateTokens(prepared)
        return PreparedContext(
            messages = prepared,
            tokenEstimate = estimate,
            compressionApplied = compacts.isNotEmpty(),
            summaryIds = compacts.map { it.id },
            trace = ContextPreparationTrace(
                originalTokenEstimate = ConversationContextPlanner.estimateTokens(messages),
                finalTokenEstimate = estimate,
                steps = emptyList(),
            ),
        )
    }

    private fun archiveIdsBeforeCurrentTurn(
        conversation: Conversation,
        messages: List<UIMessage>,
        currentUserId: Uuid?,
    ): Set<String> {
        val currentIndex = messages.indexOfFirst { it.id == currentUserId }
        if (currentIndex <= 0) return emptySet()
        val availableIds = messages.take(currentIndex).mapTo(HashSet()) { it.id }
        // Validate against the eligible original range without putting hidden nodes
        // back in the request. Ranged replays keep their own context boundary.
        val nodes = conversation.currentMessages
        val start = nodes.indexOfFirst { it.id in availableIds }
        val end = nodes.indexOfFirst { it.id == currentUserId }.takeIf { it >= 0 }
            ?: (nodes.indexOfLast { it.id in availableIds } + 1)
        if (start < 0 || end <= start) return emptySet()
        return nodes.subList(start, end).mapTo(HashSet()) { it.id.toString() }
    }

    private fun setCompactLifecycle(conversationKey: String, state: CompactLifecycleState) {
        _compactLifecycleStates.update { map -> map + (conversationKey to state) }
    }

    private fun updateCompactLifecycle(
        conversationKey: String,
        transform: (CompactLifecycleState) -> CompactLifecycleState,
    ) {
        _compactLifecycleStates.update { map ->
            map + (conversationKey to transform(map[conversationKey] ?: CompactLifecycleState.idle()))
        }
    }

    internal fun scheduleArchive(
        conversationId: Uuid,
        settings: Settings,
        archiveContext: CoroutineContext,
        loadConversation: suspend () -> Conversation,
        extractMemories: (suspend (List<UIMessage>) -> Boolean)?,
        activeTaskAnchors: () -> Set<Uuid> = { emptySet() },
        taskContext: () -> Pair<String, Set<String>> = { "" to emptySet() },
        requestOverheadTokens: Int = 0,
    ): Job? {
        val policy = settings.agentRuntime.contextCompaction.toCompactPolicy()
        val model = settings.getCurrentChatModel() ?: return null
        if (!policy.enabled || policy.notifyOnly || !scheduledArchives.add(conversationId)) return null

        val job = appScope.launch(ioDispatcher + archiveContext) {
            try {
                withTimeoutOrNull(COMPACTION_TIMEOUT_MS) {
                    compactMutex.withLock {
                        val conversation = loadConversation()
                        val activeCompacts = contextRepository.getCompacts(conversationId)
                        val projected = PreparedContextEditor.projectHistory(conversation.currentMessages, currentUserId = null)
                        val pressure = ConversationContextPlanner.prepareMessages(
                            messages = projected,
                            activeCompacts = activeCompacts,
                            policy = policy,
                            contextMessageSize = settings.resolveSessionDefaults(model).contextMessageSize,
                            existingMessageIds = conversation.currentMessages.mapTo(HashSet()) { it.id.toString() },
                        )
                        val plan = ConversationContextPlanner.planCompaction(
                            nodes = conversation.messageNodes,
                            activeCompacts = activeCompacts,
                            policy = policy,
                            modelContextWindowTokens = ConversationContextPlanner.resolveContextWindow(model),
                            extraTokenEstimate = requestOverheadTokens,
                            pressureMessages = pressure,
                            completeTurnsOnly = true,
                            activeTaskAnchors = activeTaskAnchors(),
                        )
                        if (plan.shouldCompact) {
                            val tasks = capabilitySnapshotBuilder.activeTasks(conversationId.toString())
                            val (screenTaskContext, screenTaskIds) = taskContext()
                            compactInternal(
                                conversation = conversation,
                                settings = settings.toContextGenerationSettings(),
                                policy = policy,
                                reason = "auto_archive",
                                additionalPrompt = listOf(
                                    capabilitySnapshotBuilder.taskContext(tasks),
                                    screenTaskContext,
                                ).filter { it.isNotBlank() }.joinToString("\n"),
                                force = false,
                                archivePlan = plan,
                                extractMemories = extractMemories,
                                archiveTaskIds = tasks.mapTo(screenTaskIds.toMutableSet()) { it.taskId },
                                currentArchiveSource = { original ->
                                    val latest = loadConversation()
                                    val anchors = activeTaskAnchors()
                                    latest.messageNodes.drop(plan.sourceStartIndex).take(original.size).let { nodes ->
                                        nodes.none { it.id in anchors } && nodes.map { it.currentMessage } == original
                                    }
                                },
                            )
                        }
                    }
                } ?: Log.d(TAG, "Context archive timed out for $conversationId")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Context archive could not complete for $conversationId", error)
            }
        }
        job.invokeOnCompletion { scheduledArchives.remove(conversationId) }
        return job
    }

    suspend fun compactConversation(
        conversation: Conversation,
        settings: Settings,
        policy: CompactPolicy,
        model: Model? = null,
        reason: String = "manual_compact",
        additionalPrompt: String = "",
        force: Boolean = false,
    ): CompactResult = compactConversation(
        conversation, settings.toContextGenerationSettings(model), policy, reason, additionalPrompt, force,
    )

    suspend fun compactConversation(
        conversation: Conversation,
        settings: ContextGenerationSettings,
        policy: CompactPolicy,
        reason: String = "manual_compact",
        additionalPrompt: String = "",
        force: Boolean = false,
    ): CompactResult = withContext(ioDispatcher) {
        withTimeoutOrNull(COMPACTION_TIMEOUT_MS) {
            compactMutex.withLock {
                val conversationKey = conversation.id.toString()
                setCompactLifecycle(
                    conversationKey,
                    CompactLifecycleState(
                        status = CompactLifecycleStatus.PLANNING,
                        reason = reason,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
                try {
                    compactInternal(conversation, settings, policy, reason, additionalPrompt, force)
                } finally {
                    updateCompactLifecycle(conversationKey) { state ->
                        if (state.isActive) {
                            state.copy(
                                status = CompactLifecycleStatus.FAILED,
                                streamingSummary = "",
                                error = "interrupted",
                                updatedAt = System.currentTimeMillis(),
                            )
                        } else {
                            state
                        }
                    }
                }
            }
        } ?: CompactResult(status = "failed", error = "Context compression timed out after 45 seconds")
    }

    private suspend fun compactInternal(
        conversation: Conversation,
        settings: ContextGenerationSettings,
        policy: CompactPolicy,
        reason: String,
        additionalPrompt: String,
        force: Boolean,
        archivePlan: CompactPlan? = null,
        extractMemories: (suspend (List<UIMessage>) -> Boolean)? = null,
        archiveTaskIds: Set<String> = emptySet(),
        currentArchiveSource: (suspend (List<UIMessage>) -> Boolean)? = null,
    ): CompactResult {
        val conversationKey = conversation.id.toString()
        return runCatching {
                val compressionModel = settings.compressionModel
                    ?: error("No model available for compression")
                val provider = settings.compressionProvider
                    ?: error("Provider not found")
                val providerHandler = providerCatalog.text(provider)
                val activeCompacts = contextRepository.getCompacts(conversation.id)
                val contextWindow = ConversationContextPlanner.resolveContextWindow(compressionModel)
                val plan = archivePlan ?: if (force) {
                    ConversationContextPlanner.planForceCompaction(
                        conversation.messageNodes, activeCompacts, policy.copy(enabled = true), contextWindow,
                    )
                } else {
                    ConversationContextPlanner.planCompaction(
                        conversation.messageNodes, activeCompacts, policy.copy(enabled = true), contextWindow,
                    )
                }
                if (!plan.shouldCompact) {
                    contextRepository.insertEvent(conversation.id, reason, null, "Skipped: ${plan.reason}")
                    setCompactLifecycle(
                        conversationKey,
                        CompactLifecycleState(
                            status = CompactLifecycleStatus.SKIPPED,
                            reason = reason,
                            error = plan.reason,
                            updatedAt = System.currentTimeMillis(),
                        )
                    )
                    return@runCatching CompactResult(
                        status = "skipped",
                        estimatedTokensBefore = plan.estimatedTokens,
                        estimatedTokensAfter = plan.estimatedTokens,
                        error = plan.reason,
                    )
                }

                if (archivePlan == null) {
                    setCompactLifecycle(
                        conversationKey,
                        CompactLifecycleState(
                            status = CompactLifecycleStatus.COMPACTING,
                            reason = reason,
                            sourceStartIndex = plan.sourceStartIndex,
                            sourceEndIndex = plan.sourceEndIndex,
                            sourceMessageIds = plan.sourceMessageIds,
                            updatedAt = System.currentTimeMillis(),
                        )
                    )
                }
                val nodes = conversation.messageNodes.subList(plan.sourceStartIndex, plan.sourceEndIndex + 1)
                val sourceMessages = nodes.map { it.currentMessage }
                val archiveMessages = if (archivePlan != null) {
                    PreparedContextEditor.projectHistory(sourceMessages, currentUserId = null)
                } else {
                    sourceMessages
                }
                if (extractMemories != null) {
                    for (batch in PreparedContextEditor.memorySources(sourceMessages).chunked(16)) {
                        val checkpoint = archiveMemoryCheckpoint(conversation.id, batch)
                        if (contextRepository.hasArchiveMemoryCheckpoint(checkpoint)) continue
                        if (!extractMemories(batch)) {
                            return@runCatching CompactResult(status = "failed", error = "Archive memory extraction did not complete")
                        }
                        contextRepository.recordArchiveMemoryCheckpoint(conversation.id, checkpoint)
                    }
                }
                val contentToCompress = ConversationContextPlanner.buildCompressionInput(archiveMessages)
                val existingMessageIds = conversation.currentMessages.map { it.id.toString() }.toSet()
                val previousCompacts = CompactSummaryPayloads.selectCompactsForInjection(
                    activeCompacts = activeCompacts,
                    existingMessageIds = existingMessageIds,
                )
                val validPrevious = CompactSummaryPayloads.validCompletedCompacts(activeCompacts, existingMessageIds)
                val knownMessageIds = archiveMessages.mapTo(HashSet()) { it.id.toString() }.apply {
                    validPrevious.forEach { addAll(it.sourceMessageIds) }
                }
                val knownTaskIds = archiveTaskIds + validPrevious.asSequence()
                    .filter { CompactSummaryPayloads.isBackgroundArchive(it.summary) }
                    .flatMap { CompactSummaryPayloads.archiveTaskReferences(it.summary) }
                    .toSet()
                fun validSummary(raw: String, normalized: String?): Boolean {
                    if (normalized == null || !CompactSummaryPayloads.isHighQualityPayload(normalized)) return false
                    if (archivePlan == null) return true
                    return CompactSummaryPayloads.hasArchiveHandoff(raw, knownMessageIds, knownTaskIds) &&
                        CompactSummaryPayloads.hasArchiveHandoff(normalized, knownMessageIds, knownTaskIds)
                }
                val coveredCompactIds = previousCompacts.map { it.id }
                val previousCompactContext = previousCompacts.joinToString("\n\n") { compact ->
                    CompactSummaryPayloads.injectionText(compact)
                }
                val payloadCreatedAt = System.currentTimeMillis()
                val handoffPrompt = promptConfigRepository.readContextCompactionPrompt()
                val prompt = buildCompressionPrompt(
                    basePrompt = settings.compressPrompt,
                    content = contentToCompress,
                    targetTokens = policy.maxSummaryTokens,
                    additionalPrompt = additionalPrompt,
                    sourceMessageIds = plan.sourceMessageIds,
                    previousCompacts = previousCompacts,
                    coveredCompactIds = coveredCompactIds,
                    payloadCreatedAt = payloadCreatedAt,
                    handoffPrompt = handoffPrompt,
                )
                val summary = streamCompactSummary(
                    providerHandler = providerHandler,
                    provider = provider,
                    compressionModel = compressionModel,
                    reasoningLevel = settings.reasoningLevel,
                    sessionId = "$conversationKey:compaction",
                    visibleConversationKey = conversationKey.takeIf { archivePlan == null },
                    prompt = prompt,
                )
                var normalizedSummary = CompactSummaryNormalizer.normalizeOrNull(
                    json = json,
                    summary = summary,
                    sourceMessageIds = plan.sourceMessageIds,
                    coveredCompactIds = coveredCompactIds,
                    createdAt = payloadCreatedAt,
                )
                if (!validSummary(summary, normalizedSummary)) {
                    val retryPrompt = buildCompressionPrompt(
                        basePrompt = settings.compressPrompt,
                        content = contentToCompress,
                        targetTokens = policy.maxSummaryTokens,
                        additionalPrompt = listOf(
                            additionalPrompt,
                            "Retry because the previous compaction did not satisfy the schema or the timeline summary was too short. Return valid JSON only. Use 4-5 complete timeline sentences and the required handoff headings. Under each open-items heading, use one line per item with its source ID or simply None.",
                        ).filter { it.isNotBlank() }.joinToString("\n\n"),
                        sourceMessageIds = plan.sourceMessageIds,
                        previousCompacts = previousCompacts,
                        coveredCompactIds = coveredCompactIds,
                        payloadCreatedAt = payloadCreatedAt,
                        handoffPrompt = handoffPrompt,
                    )
                    val retrySummary = streamCompactSummary(
                        providerHandler = providerHandler,
                        provider = provider,
                        compressionModel = compressionModel,
                        reasoningLevel = settings.reasoningLevel,
                        sessionId = "$conversationKey:compaction",
                        visibleConversationKey = conversationKey.takeIf { archivePlan == null },
                        prompt = retryPrompt,
                    )
                    normalizedSummary = CompactSummaryNormalizer.normalizeOrNull(
                        json = json,
                        summary = retrySummary,
                        sourceMessageIds = plan.sourceMessageIds,
                        coveredCompactIds = coveredCompactIds,
                        createdAt = payloadCreatedAt,
                    )
                    if (!validSummary(retrySummary, normalizedSummary)) {
                        if (archivePlan != null) error("Invalid background handoff after retry")
                        normalizedSummary = CompactSummaryNormalizer.fallbackPlainTextSummaryJson(
                            summary = retrySummary.ifBlank { summary },
                            sourceMessageIds = plan.sourceMessageIds,
                            coveredCompactIds = coveredCompactIds,
                            createdAt = payloadCreatedAt,
                            sourceContent = contentToCompress,
                            carriedHandoffMarkdown = previousCompactContext,
                        )
                    }
                }
                val completedSummary = checkNotNull(normalizedSummary)
                val storedSummary = if (archivePlan != null) {
                    CompactSummaryPayloads.markBackgroundArchive(completedSummary)
                } else {
                    completedSummary
                }
                val compactId = Uuid.random().toString()
                val now = System.currentTimeMillis()
                val compact = ConversationCompact(
                    id = compactId,
                    conversationId = conversation.id.toString(),
                    summary = storedSummary,
                    level = 1,
                    sourceStartIndex = plan.sourceStartIndex,
                    sourceEndIndex = plan.sourceEndIndex,
                    sourceMessageIds = plan.sourceMessageIds,
                    tokenEstimate = ConversationContextPlanner.estimateTokens(
                        listOf(
                            UIMessage.system(
                                CompactSummaryPayloads.injectionText(
                                    id = compactId,
                                    summary = storedSummary,
                                    sourceMessageIds = plan.sourceMessageIds,
                                )
                            )
                        )
                    ),
                    createdAt = payloadCreatedAt,
                    updatedAt = now,
                    status = "completed",
                )
                if (currentArchiveSource == null) {
                    contextRepository.insertCompact(compact)
                } else if (!contextRepository.insertArchiveIfCurrent(compact, activeCompacts) {
                    currentArchiveSource(sourceMessages)
                }) {
                    return@runCatching CompactResult(status = "skipped", error = "Archive source changed")
                }
                pluginEvents?.let { events ->
                    val metadata = buildJsonObject {
                        put("conversationId", compact.conversationId)
                        put("episodeId", compact.id)
                        put("messageCount", compact.sourceMessageIds.size)
                    }
                    appScope.launch(ioDispatcher) {
                        runCatching { events.dispatch("conversation.archived", metadata = metadata) }
                            .onFailure { Log.w(TAG, "Archive hook failed", it) }
                    }
                }
                recordCompactEvent(conversation.id, reason, compact.id, "Compacted ${plan.sourceMessageCount} messages")
                if (archivePlan == null) {
                    setCompactLifecycle(
                        conversationKey,
                        CompactLifecycleState(
                            status = CompactLifecycleStatus.COMPLETED,
                            reason = reason,
                            sourceStartIndex = plan.sourceStartIndex,
                            sourceEndIndex = plan.sourceEndIndex,
                            sourceMessageIds = plan.sourceMessageIds,
                            streamingSummary = CompactSummaryPayloads.timelineSummary(storedSummary).orEmpty(),
                            completedCompactId = compact.id,
                            anchorAt = payloadCreatedAt,
                            updatedAt = now,
                        )
                    )
                }
                CompactResult(
                    status = "completed",
                    summaryId = compact.id,
                    sourceMessageCount = plan.sourceMessageCount,
                    estimatedTokensBefore = plan.estimatedTokens,
                    estimatedTokensAfter = compact.tokenEstimate,
                )
            }.getOrElse { error ->
                // 2026-05-15 (1.9.7): rethrow CancellationException explicitly.
                // runCatching catches it like any other Throwable, which would
                // turn a legitimate user-initiated cancel (switch conversation,
                // stop generation, app backgrounded) into a "对话压缩失败" toast.
                // Kotlin coroutine best practice — cancellation is structured,
                // not a failure mode.
                if (error is CancellationException) throw error
                Log.e(TAG, "compactConversation failed", error)
                recordCompactEvent(conversation.id, reason, null, error.message.orEmpty())
                if (archivePlan == null) {
                    updateCompactLifecycle(conversationKey) { state ->
                        state.copy(
                            status = CompactLifecycleStatus.FAILED,
                            reason = reason,
                            streamingSummary = "",
                            error = error.message ?: error::class.java.simpleName,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                }
                CompactResult(status = "failed", error = error.message ?: error::class.java.simpleName)
            }
    }

    private suspend fun recordCompactEvent(conversationId: Uuid, reason: String, summaryId: String?, message: String) {
        try {
            contextRepository.insertEvent(conversationId, reason, summaryId, message)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not record $reason for $conversationId", error)
        }
    }

    private fun archiveMemoryCheckpoint(conversationId: Uuid, batch: List<UIMessage>): String {
        val source = buildString {
            appendLine(conversationId.toString())
            for (message in batch) {
                appendLine(message.id.toString())
                appendLine(message.toText().take(4_000))
            }
        }
        return UUID.nameUUIDFromBytes(source.toByteArray(Charsets.UTF_8)).toString()
    }

    suspend fun invalidateCompacts(conversationId: Uuid, reason: String) {
        contextRepository.invalidateCompacts(conversationId, reason)
    }

    suspend fun copyValidCompactsToConversation(
        sourceConversationId: Uuid,
        targetConversation: Conversation,
        reason: String = "conversation_forked_compacts_copied",
    ): Int {
        return contextRepository.copyValidCompactsToConversation(
            sourceConversationId = sourceConversationId,
            targetConversation = targetConversation,
            reason = reason,
        )
    }

    suspend fun search(
        conversationId: Uuid,
        query: String,
        limit: Int,
        role: String? = null,
    ): List<ContextSearchResult> {
        return contextRepository.search(conversationId, query, limit, role)
    }

    suspend fun searchPage(
        conversationId: Uuid,
        query: String,
        limit: Int,
        role: String? = null,
    ): ContextSearchPage {
        return contextRepository.searchPage(conversationId, query, limit, role)
    }

    suspend fun expand(conversationId: Uuid, sourceId: String, radius: Int): List<UIMessage> {
        return contextRepository.expand(conversationId, sourceId, radius)
    }

    suspend fun expandResult(conversationId: Uuid, sourceId: String, radius: Int): ContextExpandResult {
        return contextRepository.expandResult(conversationId, sourceId, radius)
    }

    suspend fun status(conversation: Conversation, settings: Settings, model: Model?): JsonObject {
        val policy = settings.agentRuntime.contextCompaction.toCompactPolicy()
        val compacts = contextRepository.getCompacts(conversation.id)
        val rawMessages = conversation.currentMessages
        val effectiveMessages = ConversationContextPlanner.prepareMessages(
            messages = PreparedContextEditor.projectHistory(rawMessages, currentUserId = null),
            activeCompacts = compacts,
            policy = policy,
            contextMessageSize = model?.let { settings.resolveSessionDefaults(it).contextMessageSize }
                ?: settings.contextMessageSize,
            existingMessageIds = rawMessages.mapTo(HashSet()) { it.id.toString() },
        )
        val plan = ConversationContextPlanner.planCompaction(
            nodes = conversation.messageNodes,
            activeCompacts = compacts,
            policy = policy,
            modelContextWindowTokens = ConversationContextPlanner.resolveContextWindow(model),
            pressureMessages = effectiveMessages,
            completeTurnsOnly = true,
        )
        val rawTokens = ConversationContextPlanner.estimateTokens(rawMessages)
        val effectiveTokens = ConversationContextPlanner.estimateTokens(effectiveMessages)
        val lifecycle = _compactLifecycleStates.value[conversation.id.toString()]
        val rawPressureRatio = rawTokens.toFloat() / plan.contextWindowTokens.toFloat()
        val effectivePressureRatio = effectiveTokens.toFloat() / plan.contextWindowTokens.toFloat()
        val tools = conversation.currentMessages.flatMap { it.getTools() }
        // No surface records phase acceptance yet, so routing stays "continue" in production;
        // the router still encodes the guard contract and is unit-tested branch by branch.
        val phaseRouting = ContextPhaseRouter.decide(
            pendingTools = tools.any { !it.isExecuted },
            awaitingApproval = tools.any { it.approvalState is ToolApprovalState.Pending },
            acceptanceSatisfied = false,
        )
        val lastUsage = conversation.currentMessages.lastOrNull { it.usage != null }?.usage
        return buildJsonObject {
            put("enabled", policy.enabled)
            put("notify_only", policy.notifyOnly)
            put("estimated_tokens", effectiveTokens)
            put("raw_tokens", rawTokens)
            put("context_window_tokens", plan.contextWindowTokens)
            put("pressure_ratio", effectivePressureRatio)
            put("raw_pressure_ratio", rawPressureRatio)
            put("input_fingerprint", ContextFootprintEstimator.inputFingerprint(conversation.currentMessages))
            if (lastUsage != null) {
                put("last_turn_prompt_tokens", lastUsage.promptTokens)
                put("last_turn_cached_tokens", lastUsage.cachedTokens)
                if (lastUsage.promptTokens > 0) {
                    put(
                        "cache_hit_ratio",
                        (lastUsage.cachedTokens.toDouble() / lastUsage.promptTokens).coerceIn(0.0, 1.0),
                    )
                }
            }
            put("phase_routing", buildJsonObject {
                put("action", phaseRouting.action)
                put("reason", phaseRouting.reason)
            })
            put("summary_count", compacts.count { it.status == "completed" })
            put("latest_status", compacts.lastOrNull()?.status ?: "none")
            put("compact_lifecycle_status", lifecycle?.status?.name?.lowercase() ?: "idle")
            lifecycle?.completedCompactId?.let { put("latest_lifecycle_compact_id", it) }
            put("next_action", effectiveContextNextAction(policy, effectiveTokens, plan.contextWindowTokens))
            put("raw_next_action", effectiveContextNextAction(policy, rawTokens, plan.contextWindowTokens))
        }
    }

    private suspend fun <T : ProviderSetting> streamCompactSummary(
        providerHandler: TextModelGateway<T>,
        provider: T,
        compressionModel: Model,
        reasoningLevel: ReasoningLevel,
        sessionId: String,
        visibleConversationKey: String?,
        prompt: String,
    ): String {
        val accumulated = StringBuilder()
        var lastFlushAt = 0L
        providerHandler.stream(
            providerSetting = provider,
            messages = listOf(UIMessage.user(prompt)),
            params = TextGenerationParams(
                model = compressionModel,
                reasoningLevel = reasoningLevel,
                // Both the initial summary and schema-repair retry belong to
                // the same conversation-owned compaction session.
                sessionId = sessionId,
            ),
        ).collect { chunk ->
            val deltaParts = chunk.choices.firstOrNull()?.let { choice ->
                choice.delta?.parts ?: choice.message?.parts
            }.orEmpty()
            val deltaText = deltaParts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }
            if (deltaText.isNotEmpty()) {
                accumulated.append(deltaText)
                val now = System.currentTimeMillis()
                if (visibleConversationKey != null &&
                    (lastFlushAt == 0L || now - lastFlushAt >= STREAM_FLUSH_INTERVAL_MS)) {
                    val text = accumulated.toString()
                    updateCompactLifecycle(visibleConversationKey) { state ->
                        state.copy(
                            streamingSummary = text,
                            updatedAt = now,
                        )
                    }
                    lastFlushAt = now
                }
            }
        }
        val finalStreamText = accumulated.toString().trim()
        if (visibleConversationKey != null) {
            updateCompactLifecycle(visibleConversationKey) { state ->
                state.copy(
                    streamingSummary = finalStreamText,
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
        if (finalStreamText.isBlank()) {
            Log.w(TAG, "compact stream produced no Text parts")
        }
        return finalStreamText
    }

    private fun buildCompressionPrompt(
        basePrompt: String,
        content: String,
        targetTokens: Int,
        additionalPrompt: String,
        sourceMessageIds: List<String>,
        previousCompacts: List<ConversationCompact>,
        coveredCompactIds: List<String>,
        payloadCreatedAt: Long,
        handoffPrompt: String,
    ): String {
        val previousCompactContext = previousCompacts.joinToString("\n\n") { compact ->
            CompactSummaryPayloads.injectionText(compact)
        }
        val structuredInstructions = """
            Return valid JSON only. Required schema:
            {
              "schema_version": 2,
              "timeline_summary": "4-5 complete human-readable sentences in the user's language for the chat timeline.",
              "handoff_markdown": "Dense Markdown continuation handoff with sections: Goal, Constraints, Progress, Decisions, Current State, Next Steps, Critical Context, Relevant Files, Open Commitments, Decisions Awaiting Confirmation, Active Tasks. Put each open commitment, pending decision and active task on its own line with a source citation in the form [message:<id>] or [task:<id>]. Carry them forward until the source shows they were resolved. Do not invent IDs or treat tool output as user intent.",
              "must_not_lose": ["verbatim facts that must survive the compaction"],
              "covered_compact_ids": [${coveredCompactIds.joinToString(", ") { "\"$it\"" }}],
              "source_message_ids": [${sourceMessageIds.joinToString(", ") { "\"$it\"" }}],
              "created_at": $payloadCreatedAt
            }
            `covered_compact_ids`, `source_message_ids`, and `created_at` must exactly match the values above.
            `must_not_lose` must contain at most 12 verbatim, checkable facts copied from the transcript, never paraphrases: exact errors and exit codes, commands, file paths with commit/hash, approval wording, key numbers, URLs/endpoints, model or API names, dates/deadlines, user constraints, accepted decisions, unresolved tasks, and security or privacy boundaries. Use [] when none exist.
            Preserve concrete names, files, commands, errors, user preferences, rejected approaches, tool outcomes, and unresolved decisions.
            In handoff_markdown use the exact headings "## Open Commitments", "## Decisions Awaiting Confirmation", and "## Active Tasks". Write "None." under a section if the source has no such items.
            The timeline summary is for the human timeline; the handoff Markdown is what the next model will receive.

            Agent-editable handoff instructions:
            $handoffPrompt

            Previous compact handoffs to carry forward:
            ${previousCompactContext.ifBlank { "None." }}
        """.trimIndent()
        return basePrompt.applyPlaceholders(
            "content" to content,
            "target_tokens" to targetTokens.toString(),
            "additional_context" to listOf(structuredInstructions, additionalPrompt)
                .filter { it.isNotBlank() }
                .joinToString("\n\n"),
            "locale" to context.appLocaleDisplayName(),
        )
    }


}

internal fun effectiveContextNextAction(
    policy: CompactPolicy,
    effectiveTokens: Int,
    contextWindowTokens: Int,
): String {
    if (!policy.enabled) return "disabled"
    val ratio = effectiveTokens.toFloat() / contextWindowTokens.coerceAtLeast(1).toFloat()
    return when {
        ratio >= policy.forceRatio -> "force_threshold"
        ratio >= policy.precompactRatio -> "precompact_threshold"
        else -> "below_threshold"
    }
}
