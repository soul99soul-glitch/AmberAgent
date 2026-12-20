package app.amber.feature.subagent

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.agent.runtime.AgentRunSnapshot
import app.amber.core.agent.runtime.AgentRunner
import app.amber.core.agent.runtime.RunStatus
import app.amber.core.ai.GenerationTerminal
import app.amber.core.settings.Capability
import app.amber.core.settings.CapabilityFlags
import app.amber.core.settings.Settings
import app.amber.feature.history.SessionAccessGrantStore
import app.amber.feature.runtime.ExecutionPolicy
import app.amber.core.infra.AppScope
import app.amber.feature.task.AgentTaskStatus
import app.amber.feature.task.AgentTaskStore
import app.amber.feature.task.running
import app.amber.core.settings.prefs.SettingsAggregator
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

class MiniAppDelegation(val owner: String, val resolve: suspend (String) -> List<Tool>)

class SubAgentManager(
    context: Context,
    appScope: AppScope,
    private val settingsStore: SettingsAggregator,
    private val json: Json,
    private val agentTaskStore: AgentTaskStore,
    private val sessionAccessGrantStore: SessionAccessGrantStore,
    /**
     * Kernel entry: every generation turn runs as an [AgentRunner] run
     * (descriptor [SubAgentTurnDescriptor]). The manager owns the durable
     * THREAD lifecycle (ThreadGraphStore); the runner owns the per-turn RUN
     * lifecycle (run row + CAS + artifact). Runtime objects reach the turn
     * handler through [turnPayloads], keyed by the per-turn run id.
     */
    private val agentRunner: AgentRunner,
    turnPayloads: SubAgentTurnPayloads,
    // P4-02: persistent thread graph (thread_graph_v2 flag). Null/flag-off
    // keeps the exact legacy in-memory behavior — no store writes, no reads.
    private val threadGraphStore: ThreadGraphStore? = null,
    private val capabilityFlags: CapabilityFlags? = null,
    private val intentAlignment: SubAgentIntentAlignment? = null,
) {
    private val turnLauncher = SubAgentTurnLauncher(agentRunner, turnPayloads, appScope)
    private val runDir = File(context.filesDir, "amberagent/subagents/runs").also { it.mkdirs() }
    private val runs = ConcurrentHashMap<String, RuntimeRun>()
    private val admissionLock = Any()
    /** Followups reserve a global slot before their durable mailbox record is enqueued. */
    private val pendingAdmissions = mutableMapOf<String, SubAgentDefinition>()
    /** Serialize lifecycle operations that can otherwise resurrect a thread. */
    private val threadOperationLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Per-run streaming text flows. The runner writes the assistant's evolving response here as
     * generation chunks arrive; UI subscribes via [liveTextFlow]. Entries are kept after the run
     * finishes so a freshly-opened sheet can display the final text; cleaned up via [LIVE_TEXT_CAP].
     */
    private val liveTextFlows = ConcurrentHashMap<String, MutableStateFlow<String>>()
    private val livePartsFlows = ConcurrentHashMap<String, MutableStateFlow<List<UIMessagePart>>>()
    /** Per-thread lifecycle stream used by task cards after a followup starts. */
    private val runStateFlows = ConcurrentHashMap<String, MutableStateFlow<SubAgentRun?>>()

    private val threadGraphManager: ThreadGraphManager by lazy {
        ThreadGraphManager(requireNotNull(threadGraphStore), json)
    }

    /** P4-02 gate: persistence, new tools and cascade are all flag-gated. */
    private suspend fun threadGraphEnabled(): Boolean =
        threadGraphStore != null &&
            capabilityFlags?.isEnabled(Capability.ThreadGraphV2) == true

    private suspend fun captureThreadGraphWriteContext(): CoroutineContext =
        threadGraphStore?.captureWriteContext() ?: EmptyCoroutineContext

    private fun threadOperationLock(threadId: String): Mutex =
        threadOperationLocks.getOrPut(threadId) { Mutex() }

    /** Caller must hold [admissionLock]. */
    private fun admissionErrorLocked(
        setting: SubAgentRuntimeSetting,
        definition: SubAgentDefinition,
    ): Pair<String, String>? {
        val runLimit = setting.maxConcurrentRuns.coerceAtLeast(1)
        val running = runs.values.count { it.snapshot.status.running } + pendingAdmissions.size
        if (running >= runLimit) {
            return "too_many_subagents" to "Subagent concurrency limit reached."
        }
        val dynamicRunning = runs.values.count {
            it.snapshot.status.running && it.snapshot.definition.dynamic
        } + pendingAdmissions.values.count { it.dynamic }
        if (definition.dynamic && dynamicRunning >= runLimit) {
            return "too_many_dynamic_subagents" to "Dynamic subagent per-turn limit reached."
        }
        return null
    }

    private fun reserveFollowupAdmission(
        threadId: String,
        setting: SubAgentRuntimeSetting,
        definition: SubAgentDefinition,
    ): Pair<String, String>? = synchronized(admissionLock) {
        val error = admissionErrorLocked(setting, definition)
        if (error != null) return@synchronized error
        pendingAdmissions[threadId] = definition
        null
    }

    private fun releaseFollowupAdmission(threadId: String) {
        synchronized(admissionLock) {
            pendingAdmissions.remove(threadId)
        }
    }

    suspend fun start(
        parentConversationId: Uuid,
        input: JsonObject,
        parentTools: List<Tool>,
        parentRunId: String? = null,
        parentToolsForRun: ((String) -> List<Tool>)? = null,
        onRunFinished: ((String, String, Boolean) -> Unit)? = null,
        /**
         * P1-7: the parent run's sandbox policy at subagent_start time. Null
         * (producer cannot know it) keeps the permissive v1 default.
         */
        parentPolicy: ExecutionPolicy? = null,
        miniApps: MiniAppDelegation? = null,
    ): JsonObject = withContext(Dispatchers.IO) {
        val settings = settingsStore.settingsFlow.value
        val subAgentSetting = settings.agentRuntime.subAgent
        if (!subAgentSetting.enabled) {
            return@withContext errorPayload("subagent_disabled", "Subagent experimental mode is disabled.")
        }

        val parsedTask = runCatching { SubAgentValidator.parseTask(input) }
            .getOrElse { return@withContext errorPayload("invalid_task", it.message ?: it.toString()) }
        val appTools = if (parsedTask.miniAppId.isBlank()) emptyList()
            else miniApps?.resolve?.invoke(parsedTask.miniAppId).orEmpty()
        if (parsedTask.miniAppId.isNotBlank() && appTools.isEmpty()) {
            return@withContext errorPayload("denied", "MiniApp access denied")
        }
        val task = parsedTask.copy(miniAppOwner = if (appTools.isEmpty()) "" else miniApps!!.owner)
        val parentToolNames = (parentTools + appTools).map { it.name }.toSet()
        val definition = runCatching {
            SubAgentValidator.resolveDefinition(input, subAgentSetting, parentToolNames).definition
        }.getOrElse {
            return@withContext errorPayload("invalid_subagent", it.message ?: it.toString())
        }
        val executionMode = runCatching {
            SubAgentValidator.parseExecutionMode(input, definition)
        }.getOrElse {
            return@withContext errorPayload("invalid_execution_mode", it.message ?: it.toString())
        }
        val effectiveDefinition = if (definition.dynamic) {
            runCatching {
                SubAgentValidator.validateToolAllowlist(definition.toolAllowlist, parentToolNames)
            }.getOrElse {
                return@withContext errorPayload("invalid_tools", it.message ?: it.toString())
            }
            definition
        } else {
            definition.copy(
                toolAllowlist = definition.toolAllowlist
                    .filter { it in parentToolNames }
                    .toSet()
            )
        }
        if (!effectiveDefinition.dynamic && effectiveDefinition.toolAllowlist.isEmpty()) {
            return@withContext errorPayload(
                "no_allowed_tools",
                "No allowed tools are currently available for subagent ${definition.id}."
            )
        }
        val historyGrant = if (effectiveDefinition.isHistoryReader() && task.sourceSessionIds.isNotEmpty()) {
            sessionAccessGrantStore.create(
                sessionIds = task.sourceSessionIds,
                maxChars = effectiveDefinition.outputBudgetChars * 4,
                purpose = task.objective,
                sourceConversationId = parentConversationId.toString(),
            )
        } else {
            task.sessionGrantId.takeIf { it.isNotBlank() }?.let { sessionAccessGrantStore.get(it) }
        }
        val effectiveTask = if (historyGrant != null && task.sessionGrantId.isBlank()) {
            task.copy(sessionGrantId = historyGrant.grantId)
        } else {
            task
        }
        val alignment = intentAlignment?.assess(
            definition = effectiveDefinition,
            task = effectiveTask,
            runKey = parentRunId,
        ) ?: SubAgentIntentAlignment.Result.NotJudged
        if (alignment.judged && !alignment.aligned) {
            return@withContext errorPayload(
                "intent_misaligned",
                alignment.reason ?: "Task objective is outside the selected subagent role.",
                extra = buildJsonObject {
                    put("intent_aligned", false)
                    put("subagent_id", effectiveDefinition.id)
                },
            )
        }

        val now = Instant.now().toEpochMilli()
        val runId = Uuid.random().toString()
        // A followup keeps the public thread/run id, but every generation gets
        // its own opaque host-owned WebMount scope. It must never be reused by
        // a later turn or exposed through the model payload.
        val webMountScopeId = Uuid.random().toString()
        val scopedParentTools = parentToolsForRun?.invoke(webMountScopeId) ?: parentTools
        val allowedTools = (scopedParentTools + appTools)
            .filterNot { it.name.startsWith("subagent_") || it.isMainPersonaTool() }
            .filter { it.name in effectiveDefinition.toolAllowlist }
            .map { tool ->
                if (tool.name in HISTORY_FULL_READ_TOOLS && historyGrant != null) {
                    tool.copy(needsApproval = false, allowsAutoApproval = true)
                } else {
                    tool
                }
            }

        val transcript = File(runDir, "$runId.jsonl")
        val draftRun = SubAgentRun(
            runId = runId,
            parentConversationId = parentConversationId,
            definition = effectiveDefinition,
            task = effectiveTask,
            status = SubAgentRunStatus.RUNNING,
            transcriptPath = transcript.absolutePath,
            startedAtMs = now,
            executionMode = executionMode,
        )
        val threadGraph = threadGraphEnabled()
        // Capture once before the write-ahead node and before the model job
        // starts. The same opaque context follows every terminal callback;
        // it must never be reacquired after a restore.
        val threadGraphWriteContext = if (threadGraph) {
            requireNotNull(threadGraphStore).captureWriteContext()
        } else {
            EmptyCoroutineContext
        }
        val runtimeRun = RuntimeRun(
            snapshot = draftRun,
            writeContext = threadGraphWriteContext,
            webMountScopeId = webMountScopeId,
            onRunFinished = onRunFinished,
        )
        val threadStart = if (threadGraph) {
            try {
                withContext(threadGraphWriteContext) {
                    threadGraphManager.prepareStart(
                        parentRunId = parentRunId,
                        fallbackRootRunId = parentConversationId.toString(),
                    )
                }
            } catch (error: ThreadGraphManager.ThreadGraphDepthLimitException) {
                return@withContext errorPayload("thread_depth_limit", error.message ?: "Thread depth limit reached.")
            } catch (error: IllegalArgumentException) {
                return@withContext errorPayload("invalid_parent_thread", error.message ?: "Invalid parent thread.")
            }
        } else {
            null
        }
        val admissionError = synchronized(admissionLock) {
            admissionErrorLocked(subAgentSetting, effectiveDefinition) ?: run {
                val nickname = assignDqNicknameLocked(
                    parentConversationId,
                    effectiveDefinition,
                    (input["nickname"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull,
                )
                runtimeRun.snapshot = draftRun.copy(definition = effectiveDefinition.copy(nickname = nickname))
                runs[runId] = runtimeRun
                null
            }
        }
        if (admissionError != null) {
            return@withContext errorPayload(admissionError.first, admissionError.second)
        }
        // Initial publication, write-ahead and turn launch share the same owner as cancel /
        // interrupt / followup. A visible startup cannot be settled before its turn is registered.
        threadOperationLock(runId).withLock {
            val run = runtimeRun.snapshot
            if (executionMode == SubAgentExecutionMode.EPHEMERAL) {
                SubAgentEphemeralRetention.markEphemeral(runId)
            }
            try {
                runStateFlows[runId] = MutableStateFlow(run)

                // The dock can bind immediately when register publishes the task.
                val liveText = MutableStateFlow("")
                val liveParts = MutableStateFlow<List<UIMessagePart>>(emptyList())
                liveTextFlows[runId] = liveText
                livePartsFlows[runId] = liveParts
                capLiveTextFlows()
                agentTaskStore.register(run.toAgentTaskSnapshot(), cancel = {
                    cancel(runId)
                    true
                })
                appendEvent(runtimeRun, "started", runToPayload(run))

                if (threadGraph) {
                    val startContext = requireNotNull(threadStart)
                    withContext(threadGraphWriteContext) {
                        threadGraphManager.startNode(
                            run = run,
                            rootRunId = startContext.rootRunId,
                            parentThreadId = startContext.parentThreadId,
                        )
                    }
                }

                if (!launchTurn(
                        runtimeRun = runtimeRun,
                        settings = settings,
                        tools = scopedSubAgentTools(allowedTools),
                        liveText = liveText,
                        liveParts = liveParts,
                        threadGraph = threadGraph,
                        previousAnswer = "",
                        parentConversationId = parentConversationId,
                        parentRunId = parentRunId,
                        followup = false,
                        parentPolicy = parentPolicy,
                        pauseForDecision = SubAgentValidator.pausesForDecision(input),
                    )
                ) {
                    finishLocked(
                        runtimeRun,
                        SubAgentResult(
                            status = SubAgentRunStatus.FAILED,
                            error = "Sub-agent turn agent is not registered in the kernel.",
                        ),
                    )
                    return@withLock errorPayload("launch_failed", "Sub-agent turn could not be launched.")
                }

                startPayload(run, alignment)
            } catch (error: Exception) {
                // No observation job owns a failed startup. Release its admission through the
                // normal terminal path, retaining the captured restore epoch and original error.
                withContext(NonCancellable) {
                    runCatching {
                        finishLocked(
                            runtimeRun,
                            SubAgentResult(
                                status = if (error is CancellationException) {
                                    SubAgentRunStatus.CANCELLED
                                } else {
                                    SubAgentRunStatus.FAILED
                                },
                                error = error.message.orEmpty(),
                            ),
                        )
                    }.onFailure(error::addSuppressed)
                }
                throw error
            }
        }
    }

    suspend fun read(runId: String): JsonObject = withContext(Dispatchers.IO) {
        val live = runs[runId]?.snapshot
        if (live != null) return@withContext runToPayload(live)
        // P4-02: no live run — fall back to the persisted thread graph
        // (cold start / eviction). A persisted RUNNING node is a
        // process-death victim and is reconciled to INTERRUPTED here.
        if (threadGraphEnabled()) {
            withContext(captureThreadGraphWriteContext()) {
                threadGraphManager.restorePayload(runId)
            }?.let { return@withContext it }
        }
        readMissingRun(runId)
    }

    suspend fun wait(runId: String, waitTimeoutMs: Long): JsonObject = withContext(Dispatchers.IO) {
        val current = runs[runId]?.snapshot
        if (current == null) {
            // P4-02: the thread is not live (restart/eviction). Waiting for
            // a dead process is pointless — reconcile and return its state.
            if (threadGraphEnabled()) {
                withContext(captureThreadGraphWriteContext()) {
                    threadGraphManager.restorePayload(runId)
                }?.let { return@withContext it }
            }
            return@withContext readMissingRun(runId)
        }
        if (!current.status.running) return@withContext runToPayload(current)

        // AgentTaskStore already publishes terminal transitions through a
        // StateFlow. Observe that event instead of polling the in-memory run.
        val timeoutMs = waitTimeoutMs.coerceIn(0, 60_000L)
        if (timeoutMs > 0L) {
            withTimeoutOrNull(timeoutMs) {
                agentTaskStore.tasksFlow.first { tasks ->
                    val taskStopped = tasks.firstOrNull { it.taskId == runId }?.status?.running == false
                    val runPausedOrStopped = runs[runId]?.snapshot?.status?.running == false
                    taskStopped || runPausedOrStopped
                }
            }
        }
        read(runId)
    }

    suspend fun cancel(runId: String): JsonObject = withContext(Dispatchers.IO) {
        threadOperationLock(runId).withLock {
            val runtimeRun = runs[runId]
            if (runtimeRun != null) {
                runtimeRun.pendingTerminal = SubAgentRunStatus.CANCELLED
                runtimeRun.turnRunId?.let(agentRunner::cancel)
                runtimeRun.job?.cancel()
                finishLocked(
                    runtimeRun,
                    SubAgentResult(
                        status = SubAgentRunStatus.CANCELLED,
                        summary = "Subagent run was cancelled.",
                    )
                )
                runToPayload(runtimeRun.snapshot)
            } else {
                // P4-02: cancel a persisted thread with no live run (cold-start
                // cancellation — a stale RUNNING/INTERRUPTED node becomes
                // CANCELLED with a terminal result).
                if (threadGraphEnabled()) {
                    val writeContext = captureThreadGraphWriteContext()
                    withContext(writeContext) {
                        threadGraphManager.cancelPersisted(runId)
                    }?.let {
                        syncCancelledTaskSnapshot(runId)
                        return@withLock it
                    }
                }
                readMissingRun(runId)
            }
        }
    }

    /**
     * P4-02 — followup_task: continue an idle (non-running) thread with a new
     * task. The followup is enqueued (queued), delivered when the new
     * generation starts, and marked persisted when its result lands. The child
     * reuses the same threadId (thread graph identity) and is seeded with its
     * previous final answer so the continuation is not context-blind.
     */
    suspend fun followup(
        parentConversationId: Uuid,
        threadId: String,
        input: JsonObject,
        parentTools: List<Tool>,
        parentRunId: String? = null,
        parentToolsForRun: ((String) -> List<Tool>)? = null,
        onRunFinished: ((String, String, Boolean) -> Unit)? = null,
        /** P1-7: same contract as [start] — the calling run's sandbox policy. */
        parentPolicy: ExecutionPolicy? = null,
        miniApps: MiniAppDelegation? = null,
    ): JsonObject = withContext(Dispatchers.IO) {
        threadOperationLock(threadId).withLock {
            if (!threadGraphEnabled()) {
                return@withLock errorPayload("thread_graph_disabled", "Thread graph is not enabled.")
            }
            val threadGraphWriteContext = captureThreadGraphWriteContext()
            val settings = settingsStore.settingsFlow.value
            val subAgentSetting = settings.agentRuntime.subAgent
            if (!subAgentSetting.enabled) {
                return@withLock errorPayload("subagent_disabled", "Subagent experimental mode is disabled.")
            }
            val live = runs[threadId]?.snapshot
            var node = withContext(threadGraphWriteContext) {
                threadGraphManager.getState(threadId)
            }
            if (live == null && node == null) {
                return@withLock errorPayload("not_found", "Unknown thread_id: $threadId")
            }
            if (live == null && node != null) {
                // A cold-start followup can arrive before the parent has issued
                // read/wait. Reconcile the persisted owner here so a message
                // claimed by the dead generation returns to QUEUED before the
                // new generation drains it.
                withContext(threadGraphWriteContext) {
                    threadGraphManager.restorePayload(threadId)
                    node = threadGraphManager.getState(threadId)
                }
            }
            if (live?.status == SubAgentRunStatus.RUNNING || node?.status == SubAgentRunStatus.RUNNING) {
                return@withLock errorPayload("thread_running", "Thread $threadId is still running; followup is only allowed on an idle thread.")
            }
            if (
                live?.status == SubAgentRunStatus.APPROVAL_REQUIRED ||
                    node?.status == SubAgentRunStatus.APPROVAL_REQUIRED
            ) {
                return@withLock errorPayload(
                    "thread_approval_required",
                    "Thread $threadId is waiting for approval and cannot be continued with a followup.",
                )
            }
            if (live?.status == SubAgentRunStatus.CANCELLED || node?.status == SubAgentRunStatus.CANCELLED) {
                return@withLock errorPayload("thread_cancelled", "Thread $threadId was cancelled and cannot be continued.")
            }
            val restored = withContext(threadGraphWriteContext) {
                restoreThreadForFollowup(threadId, live, node)
            } ?: return@withLock errorPayload(
                "not_found",
                "Unknown thread_id: $threadId",
            )
            val followupTask = runCatching { SubAgentValidator.parseTask(input) }
                .getOrElse { return@withLock errorPayload("invalid_task", it.message ?: it.toString()) }
            // Merge the original task context so the continuation stays within the
            // thread's boundaries; the followup objective drives the new turn.
            val appTools = if (followupTask.miniAppId.isBlank()) emptyList() else {
                if (miniApps == null || restored.task.miniAppOwner != miniApps.owner ||
                    restored.task.miniAppId != followupTask.miniAppId
                ) return@withLock errorPayload("denied", "MiniApp scope mismatch")
                miniApps.resolve(followupTask.miniAppId).ifEmpty {
                    return@withLock errorPayload("denied", "MiniApp access denied")
                }
            }
            val mergedTask = followupTask.copy(
                miniAppOwner = if (appTools.isEmpty()) "" else restored.task.miniAppOwner,
                context = buildString {
                    append(restored.task.context)
                    if (restored.task.context.isNotBlank() && followupTask.context.isNotBlank()) append("\n")
                    append(followupTask.context)
                },
            )
            val admissionError = reserveFollowupAdmission(
                threadId = threadId,
                setting = subAgentSetting,
                definition = restored.definition,
            )
            if (admissionError != null) {
                return@withLock errorPayload(admissionError.first, admissionError.second)
            }
            try {
                val webMountScopeId = Uuid.random().toString()
                val scopedParentTools = parentToolsForRun?.invoke(webMountScopeId) ?: parentTools
                withContext(threadGraphWriteContext) {
                    threadGraphManager.enqueueFollowup(threadId, mergedTask)
                }
                SubAgentEphemeralRetention.clearEphemeral(threadId)
                launchFollowupGeneration(
                    parentConversationId = parentConversationId,
                    threadId = threadId,
                    definition = restored.definition,
                    task = mergedTask,
                    parentTools = scopedParentTools + appTools,
                    parentRunId = parentRunId,
                    previousAnswer = restored.previousAnswer,
                    writeContext = threadGraphWriteContext,
                    webMountScopeId = webMountScopeId,
                    onRunFinished = onRunFinished,
                    parentPolicy = parentPolicy,
                )
                withContext(threadGraphWriteContext) { read(threadId) }
            } catch (error: Throwable) {
                releaseFollowupAdmission(threadId)
                throw error
            }
        }
    }

    /**
     * P4-02 — send_message: deliver a message to a thread. A live thread
     * receives it through its mailbox immediately (delivered); a thread that
     * is not running keeps it queued — it is delivered when the thread next
     * runs (followup) and persisted once that turn's result lands. A message
     * is never dropped between dequeue and result persistence.
    */
    suspend fun sendMessage(threadId: String, message: String): JsonObject = withContext(Dispatchers.IO) {
        threadOperationLock(threadId).withLock {
            if (!threadGraphEnabled()) {
                return@withLock errorPayload("thread_graph_disabled", "Thread graph is not enabled.")
            }
            if (message.isBlank()) {
                return@withLock errorPayload("invalid_message", "message must not be blank.")
            }
            val threadGraphWriteContext = captureThreadGraphWriteContext()
            val node = withContext(threadGraphWriteContext) {
                threadGraphManager.getState(threadId)
            }
            if (node == null) {
                return@withLock errorPayload("not_found", "Unknown thread_id: $threadId")
            }
            if (node.status == SubAgentRunStatus.CANCELLED) {
                return@withLock errorPayload("thread_cancelled", "Thread $threadId was cancelled.")
            }
            val safeMessage = message.take(MAX_SEND_MESSAGE_CHARS)
            val record = withContext(threadGraphWriteContext) {
                threadGraphManager.enqueueMessage(threadId, safeMessage)
            }
            SubAgentEphemeralRetention.clearEphemeral(threadId)
            val runtimeRun = runs[threadId]
            val delivered = runtimeRun?.snapshot?.status == SubAgentRunStatus.RUNNING &&
                runtimeRun.mailbox.trySend(record).isSuccess
            if (delivered) {
                withContext(threadGraphWriteContext) {
                    threadGraphManager.markDelivered(record.messageId)
                }
            }
            val updatedAtMs = withContext(threadGraphWriteContext) {
                threadGraphManager.getState(threadId)?.updatedAtMs
            }
            buildJsonObject {
                put("status", "ok")
                put("thread_id", threadId)
                put("message_id", record.messageId)
                put("delivery_state", if (delivered) ThreadDeliveryState.DELIVERED.name.lowercase() else ThreadDeliveryState.QUEUED.name.lowercase())
                put("digest", record.payloadDigest)
                updatedAtMs?.let { put("updated_at_ms", it) }
            }
        }
    }

    /**
     * P4-02 — interrupt: stop the thread's current turn but keep the thread.
     * The thread becomes INTERRUPTED (resumable via followup_task); it is
     * never deleted and never marked CANCELLED/COMPLETED.
     */
    suspend fun interrupt(threadId: String): JsonObject = withContext(Dispatchers.IO) {
        threadOperationLock(threadId).withLock {
            if (!threadGraphEnabled()) {
                return@withLock errorPayload("thread_graph_disabled", "Thread graph is not enabled.")
            }
            val runtimeRun = runs[threadId]
            if (runtimeRun != null) {
                val live = runtimeRun.snapshot
                if (live.status != SubAgentRunStatus.RUNNING) {
                    return@withLock errorPayload("thread_not_running", "Thread $threadId is not running.")
                }
                runtimeRun.pendingTerminal = SubAgentRunStatus.INTERRUPTED
                runtimeRun.turnRunId?.let(agentRunner::cancel)
                runtimeRun.job?.cancel()
                // Preserve the thread: status INTERRUPTED + a result carrying the
                // text produced so far; the node stays (followup can continue it).
                // The terminal snapshot is written back under the run lock (same
                // path as finish()) so same-process followup/read/persistedState
                // never observe a stale RUNNING after an interrupt.
                val partialText = liveTextFlows[threadId]?.value.orEmpty().ifBlank { live.displayText }
                val result = SubAgentResult(
                    status = SubAgentRunStatus.INTERRUPTED,
                    summary = "Subagent turn was interrupted.",
                )
                val next = writeTerminalSnapshot(runtimeRun, SubAgentRunStatus.INTERRUPTED, result, partialText)
                    ?: return@withLock errorPayload("thread_not_running", "Thread $threadId is not running.")
                withContext(runtimeRun.writeContext) {
                    // Interrupt is a terminal generation outcome too: use the
                    // same durable result, task snapshot, finished event and
                    // WebMount cleanup path as a normal runner return.
                    persistTerminal(runtimeRun, next)
                }
                runToPayload(next)
            } else {
                val payload = withContext(captureThreadGraphWriteContext()) {
                    threadGraphManager.interruptPersisted(threadId, finalAnswer = "")
                }
                    ?: return@withLock errorPayload("not_found", "Unknown thread_id: $threadId")
                payload
            }
        }
    }

    /**
     * P4-02 — cascade cancellation: cancel every thread started by [rootRunId]
     * in [conversationId]. Called when the parent run is cancelled (user stop
     * or notification stop); replaces the pre-Phase-4 detach policy. Gated by
     * the flag — off keeps the legacy detached behavior.
     */
    suspend fun cancelByRootRun(rootRunId: String, conversationId: String): JsonObject = withContext(Dispatchers.IO) {
        if (!threadGraphEnabled()) {
            return@withContext errorPayload("thread_graph_disabled", "Thread graph is not enabled.")
        }
        val threadGraphWriteContext = captureThreadGraphWriteContext()
        val nodes = withContext(threadGraphWriteContext) {
            threadGraphManager.listByRootRun(rootRunId)
        }
            .filter { it.conversationId == conversationId }
        var cancelled = 0
        for (node in nodes) {
            threadOperationLock(node.threadId).withLock {
                val currentNode = withContext(threadGraphWriteContext) {
                    threadGraphManager.getState(node.threadId)
                }
                val status = currentNode?.status
                    ?: runCatching { SubAgentRunStatus.valueOf(node.status) }.getOrNull()
                if (
                    status == SubAgentRunStatus.RUNNING ||
                    status == SubAgentRunStatus.INTERRUPTED ||
                    status == SubAgentRunStatus.APPROVAL_REQUIRED
                ) {
                    val live = runs[node.threadId]
                    if (live != null) {
                        live.pendingTerminal = SubAgentRunStatus.CANCELLED
                        live.turnRunId?.let(agentRunner::cancel)
                        live.job?.cancel()
                        finishLocked(
                            live,
                            SubAgentResult(
                                status = SubAgentRunStatus.CANCELLED,
                                summary = "Subagent run was cancelled because the parent run was cancelled.",
                            )
                        )
                    } else {
                        val payload = withContext(threadGraphWriteContext) {
                            threadGraphManager.cancelPersisted(node.threadId)
                        }
                        if (payload != null) {
                            syncCancelledTaskSnapshot(node.threadId)
                        }
                    }
                    cancelled++
                } else if (status == SubAgentRunStatus.CANCELLED) {
                    cancelled++
                }
            }
        }
        buildJsonObject {
            put("status", "ok")
            put("root_run_id", rootRunId)
            put("cancelled", cancelled)
        }
    }

    /**
     * P4-02 — UI-facing persisted thread state (status + final answer). Null
     * when the thread is unknown, the flag is off, or the thread is still
     * live (callers use the in-memory snapshot then).
     */
    suspend fun persistedState(threadId: String): ThreadGraphManager.ThreadGraphState? {
        if (!threadGraphEnabled()) return null
        val live = runs[threadId]?.snapshot
        if (live != null) return null // live runs are read from memory
        return threadGraphManager.getState(threadId)
    }

    fun listBuiltIns(): List<SubAgentDefinition> {
        val setting = settingsStore.settingsFlow.value.agentRuntime.subAgent
        val builtIns = if (setting.mode == SubAgentMode.SMART_DYNAMIC) {
            emptyList()
        } else {
            SubAgentDefinitions.builtIns.map { it.applyOverride(setting.overrides[it.id]) }
        }
        val customDefinitions = if (setting.mode == SubAgentMode.SMART_DYNAMIC) {
            setting.customDefinitions.map { custom ->
                custom.copy(
                    toolAllowlist = custom.toolAllowlist.intersect(SubAgentValidator.defaultDynamicReadOnlyTools),
                    dynamic = true,
                )
            }
        } else {
            setting.customDefinitions
        }
        return builtIns + customDefinitions
    }

    /**
     * UI-facing live stream of a subagent's accumulating assistant text. Null = unknown runId.
     *
     * **Completion signal**: this flow does NOT carry a "done" marker. UI should observe
     * [snapshot] (or its status) in parallel; when `status.running == false`, the latest text
     * is the final text. A `combine(liveTextFlow, snapshotFlow)` pattern works well.
     */
    fun liveTextFlow(runId: String): StateFlow<String>? = liveTextFlows[runId]?.asStateFlow()

    fun livePartsFlow(runId: String): StateFlow<List<UIMessagePart>>? = livePartsFlows[runId]?.asStateFlow()

    /**
     * Lifecycle updates for a task card. Create the per-run stream on demand so a card restored
     * from history can subscribe before a later followup starts the same thread in this process.
     */
    fun runStateFlow(runId: String): StateFlow<SubAgentRun?> =
        runStateFlows.getOrPut(runId) { MutableStateFlow(runs[runId]?.snapshot) }.asStateFlow()

    /** Snapshot of a known run, or null if it was never started or was already evicted. */
    fun snapshot(runId: String): SubAgentRun? = runs[runId]?.snapshot

    /** True iff Model Council experimental mode is currently on. Used by SubAgentTools to
     *  decide whether to advertise @council alongside the regular subagent roster. */
    fun isModelCouncilEnabled(): Boolean =
        settingsStore.settingsFlow.value.agentRuntime.modelCouncil.enabled

    fun runtimeMode(): SubAgentMode =
        settingsStore.settingsFlow.value.agentRuntime.subAgent.mode

    /**
     * Keep live UI flows bounded. Iterate the flow keys (not [runs].values) so orphaned
     * entries — flows whose run snapshot was already evicted elsewhere — are also reclaimed.
     * Active runs (status.running) are skipped: the runner is still writing to them.
     *
     * Race note: two concurrent [start] calls can both pass the size check and both insert
     * before this runs, so the cap is soft. Worst case: temporarily 65–66 entries, never an
     * eviction of a still-active run. Acceptable.
     */
    private fun capLiveTextFlows() {
        if (
            liveTextFlows.size <= LIVE_TEXT_CAP &&
            livePartsFlows.size <= LIVE_TEXT_CAP &&
            runStateFlows.size <= LIVE_TEXT_CAP
        ) return
        // Build (runId, lastUpdate) for every live-text key and pick the oldest non-running ones.
        val candidates = (liveTextFlows.keys + livePartsFlows.keys + runStateFlows.keys).mapNotNull { id ->
            val snap = runs[id]?.snapshot
            when {
                (runStateFlows[id]?.subscriptionCount?.value ?: 0) > 0 -> null
                snap == null -> id to 0L
                snap.status.running || snap.status == SubAgentRunStatus.APPROVAL_REQUIRED -> null
                else -> id to snap.updatedAtMs
            }
        }.distinctBy { it.first }.sortedBy { it.second }
        val toDrop = maxOf(liveTextFlows.size, livePartsFlows.size, runStateFlows.size) - LIVE_TEXT_CAP
        candidates.take(toDrop).forEach { (id, _) ->
            liveTextFlows.remove(id)
            livePartsFlows.remove(id)
            runStateFlows.remove(id)
        }
    }

    private fun pruneRestorableTerminalRuns() {
        val terminal = runs.entries.filter { it.value.hasPersistedTerminal }
        if (terminal.size <= MAX_TERMINAL_RUNS) return
        terminal.sortedBy { it.value.snapshot.updatedAtMs }
            .take(terminal.size - MAX_TERMINAL_RUNS)
            .forEach { (id, run) -> runs.remove(id, run) }
    }

    fun runtimeSummary(): JsonObject {
        val setting = settingsStore.settingsFlow.value.agentRuntime.subAgent
        return buildJsonObject {
            put("enabled", setting.enabled)
            put("mode", setting.mode.name.lowercase())
            put("allow_dynamic_subagents", setting.allowDynamicSubAgents)
            put("max_concurrent_runs", setting.maxConcurrentRuns)
            put("dynamic_run_limit", setting.maxConcurrentRuns)
            put("tool_profiles", SubAgentToolProfile.entries.joinToString(",") { it.name.lowercase() })
            put("max_depth", ThreadGraphManager.MAX_THREAD_DEPTH)
            put("timeout_ms", setting.timeoutMs)
            put("max_turns", setting.maxTurns)
            put("output_budget_chars", setting.outputBudgetChars)
            put("running", runs.values.count { it.snapshot.status.running })
        }
    }

    private suspend fun finish(runtimeRun: RuntimeRun, result: SubAgentResult, displayText: String = "") {
        val runId = runtimeRun.snapshot.runId
        threadOperationLock(runId).withLock {
            finishLocked(runtimeRun, result, displayText)
        }
    }

    /** Finish while the caller already owns the per-thread lifecycle lock. */
    private suspend fun finishLocked(runtimeRun: RuntimeRun, result: SubAgentResult, displayText: String = "") {
        val runId = runtimeRun.snapshot.runId
        if (runs[runId] !== runtimeRun) return
        withContext(runtimeRun.writeContext) {
            finishInCapturedContext(runtimeRun, result, displayText)
        }
    }

    private suspend fun finishInCapturedContext(
        runtimeRun: RuntimeRun,
        result: SubAgentResult,
        displayText: String,
    ) {
        val runId = runtimeRun.snapshot.runId
        // The runner may ignore cancellation and return after a followup has
        // installed a newer RuntimeRun for the same public thread id. That old
        // callback must not publish into the new generation.
        if (runs[runId] !== runtimeRun) return
        // P1-03: a step-limited child must never be published as COMPLETED.
        // The generator reported StepLimit via onTerminal; map the runner's
        // "completed" result to TIMED_OUT (thread status + payload).
        val effectiveResult = if (runtimeRun.stepLimited && result.status == SubAgentRunStatus.COMPLETED) {
            result.copy(status = SubAgentRunStatus.TIMED_OUT)
        } else {
            result
        }
        val next = writeTerminalSnapshot(runtimeRun, effectiveResult.status, effectiveResult, displayText)
            ?: return
        persistTerminal(runtimeRun, next)
    }

    /** Persist and close every terminal generation through one lifecycle path. */
    private suspend fun persistTerminal(
        runtimeRun: RuntimeRun,
        next: SubAgentRun,
    ) {
        val result = checkNotNull(next.result)
        var durableReportPersisted = false
        var hasQueuedFollowupOrMessage = false
        var hasChildDescendants = false
        try {
            if (threadGraphEnabled()) {
                if (next.status != SubAgentRunStatus.RUNNING && next.status != SubAgentRunStatus.APPROVAL_REQUIRED) {
                    // Channel delivery is immediate, but only a drain makes the message
                    // part of this turn. Leave unread IDs for the next generation.
                    threadGraphManager.requeueUndrainedMessages(
                        next.runId,
                        takeMailboxMessages(runtimeRun).map { it.messageId },
                    )
                }
                durableReportPersisted = threadGraphManager.finishNode(
                    runId = next.runId,
                    status = result.status,
                    result = result,
                    displayText = next.displayText,
                )
                if (durableReportPersisted && next.status == SubAgentRunStatus.COMPLETED &&
                    next.executionMode == SubAgentExecutionMode.EPHEMERAL
                ) {
                    val (queued, descendants) = threadGraphManager.retentionSignals(next.runId)
                    hasQueuedFollowupOrMessage = queued
                    hasChildDescendants = descendants
                }
            }
        } catch (error: Throwable) {
            if (next.status != SubAgentRunStatus.APPROVAL_REQUIRED) {
                SubAgentEphemeralRetention.clearEphemeral(next.runId)
            }
            throw error
        } finally {
            // The host scope belongs to this generation even when a restore
            // epoch rejects its durable write. Close it by identity before the
            // callback can disappear with the failed persistence attempt.
            if (next.status != SubAgentRunStatus.RUNNING && next.status != SubAgentRunStatus.APPROVAL_REQUIRED) {
                runtimeRun.onRunFinished?.invoke(
                    runtimeRun.webMountScopeId,
                    "generation ${next.status.name.lowercase()}",
                    next.status == SubAgentRunStatus.COMPLETED,
                )
            }
        }
        agentTaskStore.update(
            taskId = next.runId,
            status = next.status.toAgentTaskStatus(),
            summary = result.summary.ifBlank { result.findings.joinToString("; ").take(1_000) },
            error = result.error.takeIf { it.isNotBlank() },
            cancelCapability = result.status == SubAgentRunStatus.APPROVAL_REQUIRED,
            clearError = result.error.isBlank(),
            clearLastErrorCode = true,
        )
        val shouldCleanEphemeralTranscript = durableReportPersisted &&
            next.status == SubAgentRunStatus.COMPLETED &&
            next.executionMode == SubAgentExecutionMode.EPHEMERAL &&
            SubAgentEphemeralRetention.canSafelyCleanUpAfterDelivery(
                runId = next.runId,
                executionMode = next.executionMode,
                status = next.status,
                displayTextLength = maxOf(
                    next.displayText.length,
                    result.summary.length + (result.findings + result.evidence + result.risks +
                        result.recommendedNextSteps).sumOf { it.length },
                ),
                hasQueuedOrPendingFollowup = hasQueuedFollowupOrMessage,
                hasChildDescendants = hasChildDescendants,
                requiresDecision = SubAgentEphemeralRetention.needsDecisionOrFollowup(next.displayText, result),
            )
        val cleaned = shouldCleanEphemeralTranscript &&
            runCatching { File(next.transcriptPath).delete() }.getOrDefault(false)
        if (next.status != SubAgentRunStatus.APPROVAL_REQUIRED) {
            SubAgentEphemeralRetention.clearEphemeral(next.runId)
        }
        if (!cleaned) {
            appendEvent(runtimeRun, "finished", runToPayload(next, includeDisplayText = true))
        }
        if (durableReportPersisted && next.status != SubAgentRunStatus.APPROVAL_REQUIRED) {
            runtimeRun.hasPersistedTerminal = true
            pruneRestorableTerminalRuns()
        }
        capLiveTextFlows()
    }

    /**
     * The single place in-memory state transitions to a terminal status:
     * write the terminal snapshot back under the run lock, carrying the
     * partial/final text produced so far. Returns null when the run is no
     * longer running (e.g. another caller already claimed the terminal
     * state) — the caller must then not persist or report a terminal it
     * does not own.
     */
    private fun writeTerminalSnapshot(
        runtimeRun: RuntimeRun,
        status: SubAgentRunStatus,
        result: SubAgentResult,
        displayText: String,
    ): SubAgentRun? = synchronized(runtimeRun) {
        val current = runtimeRun.snapshot
        val cancellingApproval =
            current.status == SubAgentRunStatus.APPROVAL_REQUIRED && status == SubAgentRunStatus.CANCELLED
        if (!current.status.running && !cancellingApproval) return@synchronized null
        val effectiveDisplayText = terminalDisplayText(runtimeRun, displayText)
            .ifBlank { current.displayText.takeUnless { it == runtimeRun.previousAnswer }.orEmpty() }
        current.copy(
            status = status,
            result = result.withCleanReportFields(),
            displayText = cleanSubAgentReportText(effectiveDisplayText),
            updatedAtMs = Instant.now().toEpochMilli(),
        ).also { runtimeRun.snapshot = it }
            .also { next -> runStateFlows[runtimeRun.snapshot.runId]?.value = next }
    }

    /**
     * A followup seeds its live flow with the previous answer. If the new turn only emits tool
     * parts and a structured report, that seed must not become this turn's terminal transcript.
     * A real Text/Reasoning part keeps the candidate even when its text happens to equal the seed.
     */
    private fun terminalDisplayText(runtimeRun: RuntimeRun, candidate: String): String {
        val previousAnswer = runtimeRun.previousAnswer
        if (previousAnswer.isBlank()) {
            return candidate.ifBlank { runtimeRun.snapshot.displayText }
        }
        val hasCurrentVisiblePart = livePartsFlows[runtimeRun.snapshot.runId]
            ?.value
            .orEmpty()
            .any { part ->
                when (part) {
                    is UIMessagePart.Text -> part.text.isNotBlank()
                    is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
                    else -> false
                }
            }
        if (!hasCurrentVisiblePart && (candidate.isBlank() || candidate == previousAnswer)) return ""
        return candidate.ifBlank { runtimeRun.snapshot.displayText }
    }

    /**
     * P4-02 child onTerminal: only the pause is handled here (terminal states
     * are persisted by [finish] once the runner returns). WAITING_USER =
     * approval pause — the thread stays, its node becomes APPROVAL_REQUIRED so
     * the pause survives a restart. STEP_LIMIT / OUTPUT_LIMIT / GUARD_STOPPED
     * mark the run so [finish] maps it to TIMED_OUT instead of COMPLETED.
     */
    private suspend fun handleChildTerminal(runtimeRun: RuntimeRun, terminal: GenerationTerminal) {
        if (!isCurrentRunning(runtimeRun)) return
        when (terminal) {
            GenerationTerminal.WaitingUser -> {
                if (threadGraphEnabled()) {
                    threadGraphManager.pauseNode(runtimeRun.snapshot.runId)
                }
            }
            GenerationTerminal.StepLimit -> runtimeRun.stepLimited = true
            // Kernel guards, not completions: a truncated or duplicate-stopped
            // child must never be published as COMPLETED either.
            GenerationTerminal.OutputLimit -> runtimeRun.stepLimited = true
            is GenerationTerminal.GuardStopped -> runtimeRun.stepLimited = true
        }
    }

    private fun isCurrentRunning(runtimeRun: RuntimeRun): Boolean = synchronized(runtimeRun) {
        runs[runtimeRun.snapshot.runId] === runtimeRun &&
            runtimeRun.snapshot.status == SubAgentRunStatus.RUNNING
    }

    /** Drain only this generation while serialized with send and terminal settlement. */
    private suspend fun drainMailbox(runtimeRun: RuntimeRun): List<UIMessage> =
        threadOperationLock(runtimeRun.snapshot.runId).withLock {
            if (!isCurrentRunning(runtimeRun)) return@withLock emptyList()
            takeMailboxMessages(runtimeRun).map { UIMessage.user(it.payload) }
        }

    /** Caller holds the thread lifecycle lock; message IDs stay attached until consumption. */
    private fun takeMailboxMessages(runtimeRun: RuntimeRun): List<ThreadMessageRecord> = buildList {
        while (true) {
            add(runtimeRun.mailbox.tryReceive().getOrNull() ?: break)
        }
    }

    private class FollowupRestore(
        val definition: SubAgentDefinition,
        val task: SubAgentTaskSpec,
        val previousAnswer: String,
    )

    /** Restore the thread's definition + task from memory or the persisted node. */
    private suspend fun restoreThreadForFollowup(
        threadId: String,
        live: SubAgentRun?,
        node: ThreadGraphManager.ThreadGraphState?,
    ): FollowupRestore? {
        if (live != null) {
            return FollowupRestore(
                definition = live.definition,
                task = live.task,
                previousAnswer = cleanSubAgentReportText(live.displayText),
            )
        }
        if (node != null) {
            val restore = threadGraphManager.restoreForFollowup(threadId) ?: return null
            return FollowupRestore(
                definition = restore.definition,
                task = restore.task,
                previousAnswer = node.finalAnswer,
            )
        }
        return null
    }

    /**
     * P4-02 — launch a followup generation on an existing (idle) thread. The
     * same threadId stays the thread's identity; the node returns to RUNNING
     * (write-ahead) and the child is seeded with its previous final answer.
     */
    private suspend fun launchFollowupGeneration(
        parentConversationId: Uuid,
        threadId: String,
        definition: SubAgentDefinition,
        task: SubAgentTaskSpec,
        parentTools: List<Tool>,
        parentRunId: String?,
        previousAnswer: String,
        writeContext: CoroutineContext,
        webMountScopeId: String,
        onRunFinished: ((String, String, Boolean) -> Unit)?,
        parentPolicy: ExecutionPolicy?,
    ) {
        val settings = settingsStore.settingsFlow.value
        val now = Instant.now().toEpochMilli()
        val allowedTools = parentTools
            .filterNot { it.name.startsWith("subagent_") || it.isMainPersonaTool() }
            .filter { it.name in definition.toolAllowlist }
        val draftRun = SubAgentRun(
            runId = threadId,
            parentConversationId = parentConversationId,
            definition = definition,
            task = task,
            status = SubAgentRunStatus.RUNNING,
            displayText = previousAnswer,
            transcriptPath = File(runDir, "$threadId.jsonl").absolutePath,
            startedAtMs = withContext(writeContext) {
                threadGraphManager.getState(threadId)?.startedAtMs
            } ?: now,
            updatedAtMs = now,
            executionMode = SubAgentExecutionMode.DURABLE,
        )
        val runtimeRun = RuntimeRun(
            snapshot = draftRun,
            previousAnswer = previousAnswer,
            writeContext = writeContext,
            webMountScopeId = webMountScopeId,
            onRunFinished = onRunFinished,
        )

        val admitted = synchronized(admissionLock) {
            if (pendingAdmissions.remove(threadId) == null) {
                false
            } else {
                if (definition.nickname.isBlank()) {
                    val nickname = assignDqNicknameLocked(parentConversationId, definition)
                    runtimeRun.snapshot = draftRun.copy(definition = definition.copy(nickname = nickname))
                }
                runs[threadId] = runtimeRun
                true
            }
        }
        check(admitted) { "Followup admission was lost for thread $threadId" }
        val run = runtimeRun.snapshot

        // Create all process-local streams before publishing the replacement task snapshot. The
        // dock may open the new generation between register() and the first model chunk.
        val liveText = MutableStateFlow(previousAnswer)
        val liveParts = MutableStateFlow<List<UIMessagePart>>(emptyList())
        liveTextFlows[threadId] = liveText
        livePartsFlows[threadId] = liveParts
        runStateFlows.getOrPut(threadId) { MutableStateFlow(run) }.value = run
        capLiveTextFlows()
        agentTaskStore.register(run.toAgentTaskSnapshot(), cancel = {
            cancel(threadId)
            true
        })
        appendEvent(runtimeRun, "followup_started", runToPayload(run))

        // Write-ahead node + deliver queued messages (followup/send) before
        // the job launches — nothing waits in the void if the process dies.
        withContext(writeContext) {
            threadGraphManager.startNode(run = run, rootRunId = parentRunId ?: parentConversationId.toString())
            threadGraphManager.drainQueued(threadId)
                .filter { it.kind == "message" }
                .forEach { message ->
                    runtimeRun.mailbox.trySend(message)
                }
        }

        if (!launchTurn(
                runtimeRun = runtimeRun,
                settings = settings,
                tools = scopedSubAgentTools(allowedTools),
                liveText = liveText,
                liveParts = liveParts,
                threadGraph = true,
                previousAnswer = previousAnswer,
                parentConversationId = parentConversationId,
                parentRunId = parentRunId,
                followup = true,
                parentPolicy = parentPolicy,
            )
        ) {
            finish(
                runtimeRun,
                SubAgentResult(
                    status = SubAgentRunStatus.FAILED,
                    error = "Sub-agent turn agent is not registered in the kernel.",
                ),
            )
        }
    }

    /**
     * Launch one generation turn of a thread as an [AgentRunner] run. The
     * threadId stays the durable thread identity; the turn gets a FRESH run
     * id so a followup never re-opens a run row that already reached a
     * write-once terminal state. Returns false when the turn agent is not
     * registered (the caller settles the thread as FAILED).
     */
    private fun launchTurn(
        runtimeRun: RuntimeRun,
        settings: Settings,
        tools: List<Tool>,
        liveText: MutableStateFlow<String>,
        liveParts: MutableStateFlow<List<UIMessagePart>>,
        threadGraph: Boolean,
        previousAnswer: String,
        parentConversationId: Uuid,
        parentRunId: String?,
        followup: Boolean,
        parentPolicy: ExecutionPolicy?,
        pauseForDecision: Boolean = false,
    ): Boolean {
        val threadId = runtimeRun.snapshot.runId
        val turnRunId = AgentRunId.new()
        // P4-02: kernelRunId + onTerminal activate the kernel's durable path
        // for this child turn — child tool effects land in the unified
        // ToolEffectLedger under the per-turn run id. onTerminal only handles
        // the pause (approval); terminal states are persisted by finish()
        // once the turn's artifact lands.
        val payload = SubAgentTurnPayloads.Payload(
            threadId = threadId,
            settings = settings,
            definition = runtimeRun.snapshot.definition,
            task = runtimeRun.snapshot.task.let { task ->
                if (!pauseForDecision) task else task.copy(
                    boundaries = task.boundaries + "\n完成前期调查或筛选后停在需要决定的节点。" +
                        "回报关键发现、可选方案及待确认事项，等待用户拍板后再继续深入。",
                )
            },
            tools = tools,
            liveText = liveText,
            liveParts = liveParts,
            kernelRunId = if (threadGraph) turnRunId.value else null,
            onTerminal = if (threadGraph) {
                { terminal -> handleChildTerminal(runtimeRun, terminal) }
            } else {
                null
            },
            consumeSteerMessages = if (threadGraph) {
                { drainMailbox(runtimeRun) }
            } else {
                { emptyList() }
            },
            previousAnswer = previousAnswer,
            parentPolicy = parentPolicy,
        )
        val launchedRunId = turnLauncher.launch(
            requestedRunId = turnRunId,
            input = SubAgentTurnInput(
                threadId = threadId,
                parentConversationId = parentConversationId.toString(),
                parentRunId = parentRunId,
                definitionId = runtimeRun.snapshot.definition.id,
                objective = runtimeRun.snapshot.task.objective,
                followup = followup,
            ),
            payload = payload,
        ) ?: return false
        runtimeRun.turnRunId = launchedRunId
        runtimeRun.job = turnLauncher.observe(
            turnRunId = launchedRunId,
            timeoutMs = runtimeRun.snapshot.definition.timeoutMs,
            onTimeout = { timeout ->
                runtimeRun.pendingTerminal = SubAgentRunStatus.TIMED_OUT
                agentRunner.cancel(launchedRunId)
                finish(
                    runtimeRun,
                    SubAgentResult(
                        status = SubAgentRunStatus.TIMED_OUT,
                        error = timeout.message ?: "Subagent turn timed out.",
                    ),
                    displayText = liveTextFlows[threadId]?.value.orEmpty(),
                )
            },
            onSnapshot = { snapshot -> settleTurnSnapshot(runtimeRun, snapshot) },
        )
        return true
    }

    /** Interpret the turn outcome here; thread identity, terminal claim and persistence stay in Manager. */
    private suspend fun settleTurnSnapshot(runtimeRun: RuntimeRun, snapshot: AgentRunSnapshot) {
        val threadId = runtimeRun.snapshot.runId
        val displayText = liveTextFlows[threadId]?.value.orEmpty()
        when {
            // COMPLETED and a realigned approval pause both carry the
            // result artifact (the runner keeps it on the snapshot when
            // the terminal CAS is rejected by a persisted pause).
            snapshot.artifact is SubAgentResult ->
                finish(runtimeRun, snapshot.artifact as SubAgentResult, displayText)

            snapshot.status == RunStatus.CANCELLED && runtimeRun.pendingTerminal != null -> Unit

            snapshot.status == RunStatus.WAITING_USER ->
                finish(
                    runtimeRun,
                    SubAgentResult(
                        status = SubAgentRunStatus.APPROVAL_REQUIRED,
                        summary = "Subagent requested approval.",
                        risks = listOf("Subagent cannot self-approve sensitive tools."),
                    ),
                    displayText,
                )

            // Defensive: a turn cancelled without the manager initiating
            // it must not leave the thread RUNNING forever.
            snapshot.status == RunStatus.CANCELLED ->
                finish(
                    runtimeRun,
                    SubAgentResult(
                        status = SubAgentRunStatus.CANCELLED,
                        summary = "Subagent run was cancelled.",
                    ),
                    displayText,
                )

            else ->
                finish(
                    runtimeRun,
                    SubAgentResult(
                        status = SubAgentRunStatus.FAILED,
                        error = snapshot.error?.message ?: "Subagent turn ended ${snapshot.status}",
                    ),
                    displayText,
                )
        }
    }

    private fun readMissingRun(runId: String): JsonObject {
        val transcript = File(runDir, "$runId.jsonl")
        return if (transcript.exists()) {
            buildJsonObject {
                put("status", SubAgentRunStatus.INTERRUPTED.name.lowercase())
                put("run_id", runId)
                put("transcript_available", true)
                put("error", "Subagent run is no longer active in memory.")
            }
        } else {
            errorPayload("not_found", "Unknown subagent run_id: $runId")
        }
    }

    /** Keep the process-level task projection in sync after a cold persisted cancellation. */
    private suspend fun syncCancelledTaskSnapshot(taskId: String) {
        agentTaskStore.update(
            taskId = taskId,
            status = AgentTaskStatus.CANCELLED,
            cancelCapability = false,
            clearError = true,
            clearLastErrorCode = true,
        )
    }

    private fun appendEvent(runtimeRun: RuntimeRun, event: String, payload: JsonObject) {
        val line = buildJsonObject {
            put("event", event)
            put("created_at_ms", Instant.now().toEpochMilli())
            put("payload", payload)
        }
        File(runtimeRun.snapshot.transcriptPath).appendText(line.toString() + "\n")
    }

    private fun runToPayload(run: SubAgentRun, includeDisplayText: Boolean = false): JsonObject =
        subAgentRunToPayload(run, json, includeDisplayText)

    private fun startPayload(
        run: SubAgentRun,
        alignment: SubAgentIntentAlignment.Result,
    ): JsonObject {
        val base = runToPayload(run)
        if (!alignment.judged) return base
        return JsonObject(
            base + mapOf(
                "intent_aligned" to kotlinx.serialization.json.JsonPrimitive(alignment.aligned),
            ),
        )
    }

    private fun errorPayload(
        code: String,
        message: String,
        extra: JsonObject = JsonObject(emptyMap()),
    ): JsonObject = buildJsonObject {
        put("status", "failed")
        put("error", message)
        put("code", code)
        extra.forEach { (key, value) -> put(key, value) }
    }

    private class RuntimeRun(
        @Volatile var snapshot: SubAgentRun,
        @Volatile var hasPersistedTerminal: Boolean = false,
        /** Process delivery belongs to this generation, not whichever turn now owns the thread ID. */
        val mailbox: Channel<ThreadMessageRecord> = Channel(Channel.UNLIMITED),
        val previousAnswer: String = "",
        /** Awaits the current turn's terminal/pause and settles the thread. */
        @Volatile var job: Job? = null,
        /** Run id of the in-flight generation turn (null between turns). */
        @Volatile var turnRunId: AgentRunId? = null,
        /**
         * Set by manager-initiated cancel/interrupt/timeout BEFORE the turn
         * is cancelled, so the awaiter knows the manager owns the terminal
         * write (and which status) when the runner reports CANCELLED.
         */
        @Volatile var pendingTerminal: SubAgentRunStatus? = null,
        /** P1-03: the generator reported StepLimit for this run (see [finish]). */
        @Volatile var stepLimited: Boolean = false,
        val writeContext: CoroutineContext = EmptyCoroutineContext,
        val webMountScopeId: String = Uuid.random().toString(),
        val onRunFinished: ((String, String, Boolean) -> Unit)? = null,
    )

    /** Called under [admissionLock] immediately before publishing the runtime run. */
    private fun assignDqNicknameLocked(
        parentConversationId: Uuid,
        definition: SubAgentDefinition,
        explicitNickname: String? = null,
    ): String {
        val siblings = runs.values.map { it.snapshot }.filter { it.parentConversationId == parentConversationId }
        val names = siblings.mapNotNull { it.definition.nickname.takeIf(String::isNotBlank) }.toSet()
        val claimed = if (names.size < SubAgentPixelSpriteCatalog.spriteCount) names else siblings
            .filter { it.status.running || it.status == SubAgentRunStatus.APPROVAL_REQUIRED }
            .map { it.definition.nickname }
            .toSet()
        val explicitDq = listOf(explicitNickname, definition.nickname, definition.name)
            .firstNotNullOfOrNull { candidate ->
                SubAgentPixelSpriteCatalog.spriteIndexForName(candidate)?.let {
                    SubAgentPixelSpriteCatalog.spriteNames[it]
                }
            }
        return if (explicitDq != null && explicitDq !in claimed) {
            explicitDq
        } else {
            SubAgentPixelSpriteCatalog.pickRandomNickname(excluding = claimed)
        }
    }

    private fun SubAgentDefinition.isHistoryReader(): Boolean =
        id == "historian" ||
            toolAllowlist.any { it in HISTORY_FULL_READ_TOOLS }

    private companion object {
        val HISTORY_FULL_READ_TOOLS = setOf("session_read", "session_expand")

        /** Soft cap on how many run-text flows we keep around. Plenty for normal use. */
        const val LIVE_TEXT_CAP = 64

        /** LRU cap on terminal in-memory runs; older persisted runs restore via ThreadGraphManager. */
        const val MAX_TERMINAL_RUNS = 64

        /** send_message payload cap (per message). */
        const val MAX_SEND_MESSAGE_CHARS = 4_000
    }
}
