package app.amber.feature.ui.pages.setting

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import app.amber.agent.R
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.memory.dream.MemoryDreamApplier
import app.amber.core.memory.dream.MemoryDreamPlanSource
import app.amber.core.memory.dream.MemoryDreamPlanStore
import app.amber.core.memory.dream.MemoryDreamPlanner
import app.amber.core.memory.dream.MemoryDreamScheduler
import app.amber.core.memory.dream.PersistedMemoryDreamPlan
import app.amber.core.memory.export.MemoryImportExportManager
import app.amber.core.memory.model.MemoryCandidateStatus
import app.amber.core.memory.model.MemoryEvent
import app.amber.core.memory.model.MemoryEventType
import app.amber.core.memory.model.MemoryWorkerDreamGate
import app.amber.core.memory.store.bucketForScope
import app.amber.core.memory.store.MemoryStaleException
import app.amber.core.model.AssistantMemory
import app.amber.core.memory.recall.MemoryRecallStore
import app.amber.core.memory.store.MemoryRepository
import java.io.File

internal const val LOW_CONFIDENCE_CANDIDATE_THRESHOLD = 0.60f

internal enum class MemoryMutationOperation {
    CREATE,
    UPDATE,
    DELETE,
}

/**
 * State for the settings page's memory writes. A draft is kept in every
 * non-terminal failure state so the UI never has to reconstruct user input
 * after a database error or a stale revision.
 */
internal sealed interface MemoryMutationState {
    data object Idle : MemoryMutationState

    data class Saving(
        val draft: AssistantMemory,
        val operation: MemoryMutationOperation,
    ) : MemoryMutationState

    data class Deleting(
        val draft: AssistantMemory,
    ) : MemoryMutationState

    data class Saved(
        val memoryId: Int,
        val operation: MemoryMutationOperation,
    ) : MemoryMutationState

    data class Deleted(
        val memoryId: Int,
    ) : MemoryMutationState

    data class Conflict(
        val operation: MemoryMutationOperation,
        val draft: AssistantMemory,
        val latest: AssistantMemory?,
        val expectedRevision: Long,
        val actualRevision: Long,
    ) : MemoryMutationState

    data class Failed(
        val operation: MemoryMutationOperation,
        val draft: AssistantMemory,
        val message: String,
    ) : MemoryMutationState
}

class SettingAgentMemoryVM(
    private val context: Application,
    private val settingsStore: SettingsAggregator,
    private val memoryRepository: MemoryRepository,
    memoryRecallStore: MemoryRecallStore,
    private val memoryDreamPlanner: MemoryDreamPlanner,
    private val memoryDreamApplier: MemoryDreamApplier,
    private val memoryDreamPlanStore: MemoryDreamPlanStore,
    private val memoryDreamScheduler: MemoryDreamScheduler,
    private val memoryImportExportManager: MemoryImportExportManager,
) : ViewModel() {
    private val memoryFlowSharing = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000)

    private val _memoryTaskRunning = MutableStateFlow(false)
    val memoryTaskRunning: StateFlow<Boolean> = _memoryTaskRunning.asStateFlow()

    private val _operationMessage = MutableStateFlow<String?>(null)
    val operationMessage: StateFlow<String?> = _operationMessage.asStateFlow()

    private val _memoryMutation = MutableStateFlow<MemoryMutationState>(MemoryMutationState.Idle)
    internal val memoryMutation: StateFlow<MemoryMutationState> = _memoryMutation.asStateFlow()

    val settings: StateFlow<Settings> = settingsStore.settingsFlow
    val residentUsage = memoryRecallStore.residentUsage

    val memories: StateFlow<List<AssistantMemory>> = memoryRepository.getGlobalMemoriesFlow()
        .stateIn(viewModelScope, memoryFlowSharing, emptyList())

    val shortTermMemories: StateFlow<List<AssistantMemory>> = memoryRepository.getShortTermMemoriesFlow()
        .stateIn(viewModelScope, memoryFlowSharing, emptyList())

    val longTermMemories: StateFlow<List<AssistantMemory>> = memoryRepository.getLongTermMemoriesFlow()
        .stateIn(viewModelScope, memoryFlowSharing, emptyList())

    val memoryCounts: StateFlow<Map<String, Int>> = memoryRepository.getMemoryCountsFlow()
        .stateIn(viewModelScope, memoryFlowSharing, emptyMap())

    val pendingCandidateCount: StateFlow<Int> = memoryRepository.getPendingCandidateCountFlow()
        .stateIn(viewModelScope, memoryFlowSharing, 0)

    val pendingCandidates = memoryRepository.getPendingCandidatesFlow()
        .stateIn(viewModelScope, memoryFlowSharing, emptyList())

    val archivedMemories: StateFlow<List<AssistantMemory>> = memoryRepository.getArchivedMemoriesFlow()
        .stateIn(viewModelScope, memoryFlowSharing, emptyList())

    val recentMemoryEvents = memoryRepository.getRecentEventsFlow()
        .stateIn(viewModelScope, memoryFlowSharing, emptyList())

    val dreamPlan: StateFlow<PersistedMemoryDreamPlan?> = memoryDreamPlanStore.pendingPlanFlow
        .stateIn(viewModelScope, memoryFlowSharing, null)

    fun updateAgentRuntime(update: (AgentRuntimeSetting) -> AgentRuntimeSetting) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(agentRuntime = update(settings.agentRuntime))
            }
        }
    }

    fun addMemory(memory: AssistantMemory, bucket: String = bucketForScope(memory.scope)) {
        if (!beginMemoryMutation(memory, MemoryMutationOperation.CREATE)) return
        viewModelScope.launch {
            try {
                val created = memoryRepository.addMemory(
                    scope = memory.scope,
                    kind = memory.kind,
                    assistantId = bucket,
                    content = memory.content,
                    sourceConversationId = memory.sourceConversationId,
                    sourceMessageIds = memory.sourceMessageIds,
                    supersedesIds = memory.supersedesIds,
                    expiresAt = memory.expiresAt,
                    confidence = memory.confidence,
                    pinned = memory.pinned,
                    sourceRunId = memory.sourceRunId,
                    sourceTrigger = memory.sourceTrigger,
                    localOnly = memory.localOnly,
                )
                _memoryMutation.value = MemoryMutationState.Saved(
                    memoryId = created.id,
                    operation = MemoryMutationOperation.CREATE,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failMemoryMutation(MemoryMutationOperation.CREATE, memory, error)
            }
        }
    }

    fun updateMemory(memory: AssistantMemory) {
        if (!beginMemoryMutation(memory, MemoryMutationOperation.UPDATE)) return
        viewModelScope.launch {
            try {
                val updated = memoryRepository.updateMemoryCas(memory).memory
                _memoryMutation.value = MemoryMutationState.Saved(
                    memoryId = updated.id,
                    operation = MemoryMutationOperation.UPDATE,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: MemoryStaleException) {
                val latest = try {
                    memoryRepository.getMemoryById(memory.id)
                } catch (refreshError: CancellationException) {
                    throw refreshError
                } catch (refreshError: Exception) {
                    failMemoryMutation(MemoryMutationOperation.UPDATE, memory, refreshError)
                    return@launch
                }
                _memoryMutation.value = MemoryMutationState.Conflict(
                    operation = MemoryMutationOperation.UPDATE,
                    draft = memory,
                    latest = latest,
                    expectedRevision = error.expectedRevision,
                    actualRevision = error.actualRevision,
                )
            } catch (error: Exception) {
                failMemoryMutation(MemoryMutationOperation.UPDATE, memory, error)
            }
        }
    }

    fun deleteMemory(memory: AssistantMemory) {
        if (!beginMemoryMutation(memory, MemoryMutationOperation.DELETE)) return
        viewModelScope.launch {
            try {
                memoryRepository.deleteMemoryCas(memory.id, memory.revision)
                _memoryMutation.value = MemoryMutationState.Deleted(memory.id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: MemoryStaleException) {
                val latest = try {
                    memoryRepository.getMemoryById(memory.id)
                } catch (refreshError: CancellationException) {
                    throw refreshError
                } catch (refreshError: Exception) {
                    failMemoryMutation(MemoryMutationOperation.DELETE, memory, refreshError)
                    return@launch
                }
                _memoryMutation.value = MemoryMutationState.Conflict(
                    operation = MemoryMutationOperation.DELETE,
                    draft = memory,
                    latest = latest,
                    expectedRevision = error.expectedRevision,
                    actualRevision = error.actualRevision,
                )
            } catch (error: Exception) {
                failMemoryMutation(MemoryMutationOperation.DELETE, memory, error)
            }
        }
    }

    private fun beginMemoryMutation(
        draft: AssistantMemory,
        operation: MemoryMutationOperation,
    ): Boolean {
        if (_memoryMutation.value is MemoryMutationState.Saving ||
            _memoryMutation.value is MemoryMutationState.Deleting
        ) {
            return false
        }
        _memoryMutation.value = if (operation == MemoryMutationOperation.DELETE) {
            MemoryMutationState.Deleting(draft)
        } else {
            MemoryMutationState.Saving(draft, operation)
        }
        return true
    }

    private fun failMemoryMutation(
        operation: MemoryMutationOperation,
        draft: AssistantMemory,
        error: Exception,
    ) {
        _memoryMutation.value = MemoryMutationState.Failed(
            operation = operation,
            draft = draft,
            message = error.message ?: error::class.simpleName.orEmpty(),
        )
    }

    /** Clear a terminal/conflict state after the page has handled it. */
    fun consumeMemoryMutation() {
        _memoryMutation.value = MemoryMutationState.Idle
    }

    fun acceptCandidate(id: String) {
        viewModelScope.launch {
            // Accept can throw on a raced/double accept or a stale intent
            // target — surface it as a message instead of crashing the scope.
            runCatching {
                withContext(Dispatchers.IO) {
                    memoryRepository.acceptCandidate(id)
                }
            }.onFailure { error ->
                _operationMessage.value = context.getString(
                    R.string.memory_accept_failed,
                    error.message ?: error::class.java.simpleName,
                )
            }
        }
    }

    fun ignoreCandidate(id: String) {
        viewModelScope.launch {
            val candidate = memoryRepository.getAllCandidates().firstOrNull { it.id == id } ?: return@launch
            memoryRepository.updateCandidate(candidate.copy(status = MemoryCandidateStatus.IGNORED))
        }
    }

    fun ignoreLowConfidenceCandidates() {
        viewModelScope.launch {
            val candidates = memoryRepository.getAllCandidates()
                .filter { candidate ->
                    candidate.status == MemoryCandidateStatus.PENDING &&
                        candidate.confidence < LOW_CONFIDENCE_CANDIDATE_THRESHOLD
                }
            candidates.forEach { candidate ->
                memoryRepository.updateCandidate(candidate.copy(status = MemoryCandidateStatus.IGNORED))
            }
            if (candidates.isNotEmpty()) {
                memoryRepository.addEvent(
                    MemoryEvent(
                        type = MemoryEventType.CANDIDATE_IGNORED,
                        message = "Batch ignored ${candidates.size} pending candidates with confidence < " +
                            LOW_CONFIDENCE_CANDIDATE_THRESHOLD,
                    )
                )
            }
            _operationMessage.value = if (candidates.isEmpty()) {
                context.getString(R.string.memory_ignore_low_confidence_none)
            } else {
                context.getString(R.string.memory_ignored_low_confidence, candidates.size)
            }
        }
    }

    /**
     * Restore an archived record CAS-bound to the revision the user saw. A
     * stale revision fails loudly via operationMessage — the flow refresh
     * hands the next attempt the current revision. The in-flight id set keeps
     * a double-tap from firing two CAS writes against one revision.
     */
    private val _restoringMemoryIds = MutableStateFlow<Set<Int>>(emptySet())
    val restoringMemoryIds: StateFlow<Set<Int>> = _restoringMemoryIds.asStateFlow()

    fun restoreMemory(memory: AssistantMemory) {
        if (memory.id in _restoringMemoryIds.value) return
        viewModelScope.launch {
            _restoringMemoryIds.update { it + memory.id }
            try {
                runCatching {
                    withContext(Dispatchers.IO) {
                        memoryRepository.restoreMemory(memory.id, memory.revision)
                    }
                }.onSuccess {
                    _operationMessage.value = context.getString(R.string.memory_restored, memory.id)
                }.onFailure { error ->
                    _operationMessage.value = context.getString(
                        R.string.memory_restore_failed,
                        error.message ?: error::class.java.simpleName,
                    )
                }
            } finally {
                _restoringMemoryIds.update { it - memory.id }
            }
        }
    }

    fun triggerDreamNow() {
        viewModelScope.launch {
            memoryDreamScheduler.runOnce()
            _operationMessage.value = context.getString(R.string.memory_daydream_triggered)
        }
    }

    fun planDream() {
        viewModelScope.launch {
            _memoryTaskRunning.value = true
            runCatching {
                withContext(Dispatchers.IO) {
                    val worker = settings.value.agentRuntime.memoryWorker
                    if (!worker.enabled || !MemoryWorkerDreamGate.isAnyDreamEnabled(worker)) {
                        return@withContext null
                    }
                    val split = memoryDreamPlanner.plan()
                    val appliedMaintenance = if (worker.autoApplyMaintenance && split.maintenance.hasChanges) {
                        memoryDreamApplier.apply(split.maintenance).takeIf { it.hasChanges }
                    } else {
                        null
                    }
                    if (appliedMaintenance != null) {
                        memoryDreamPlanStore.recordAppliedRun(
                            appliedMaintenance,
                            MemoryDreamPlanSource.MANUAL,
                        )
                    }
                    val reviewPlan = if (worker.autoApplyMaintenance) split.model else split.merged()
                    val replacedPending = reviewPlan?.hasChanges == true &&
                        memoryDreamPlanStore.getPendingPlan() != null
                    if (reviewPlan?.hasChanges == true) {
                        memoryDreamPlanStore.savePending(reviewPlan, MemoryDreamPlanSource.MANUAL)
                    }
                    Triple(appliedMaintenance, reviewPlan?.hasChanges == true, replacedPending)
                }
            }.onSuccess { result ->
                if (result == null) {
                    _operationMessage.value = context.getString(R.string.memory_run_unavailable_desc)
                    return@onSuccess
                }
                val (appliedMaintenance, hasPending, replacedPending) = result
                val appliedCount = appliedMaintenance?.let { plan ->
                    plan.mergeSuggestions.size + plan.promoteMemoryIds.size +
                        plan.archiveMemoryIds.size + plan.supersedeSuggestions.size +
                        plan.ignoreCandidateIds.size
                } ?: 0
                _operationMessage.value = when {
                    appliedCount > 0 && hasPending -> context.getString(
                        R.string.memory_dream_auto_applied_pending,
                        appliedCount,
                    )
                    appliedCount > 0 -> context.getString(
                        R.string.memory_dream_auto_applied,
                        appliedCount,
                    )
                    hasPending && replacedPending -> context.getString(R.string.memory_dream_plan_replaced)
                    hasPending -> context.getString(R.string.memory_dream_plan_generated)
                    else -> context.getString(R.string.memory_no_maintenance_needed)
                }
            }.onFailure { error ->
                _operationMessage.value = context.getString(
                    R.string.memory_dream_plan_failed,
                    error.message ?: error::class.java.simpleName,
                )
            }
            _memoryTaskRunning.value = false
        }
    }

    fun applyDreamPlan() {
        val persistedPlan = dreamPlan.value ?: return
        viewModelScope.launch {
            _memoryTaskRunning.value = true
            runCatching {
                withContext(Dispatchers.IO) {
                    val appliedPlan = memoryDreamApplier.apply(persistedPlan.plan)
                    if (appliedPlan.hasChanges) {
                        memoryDreamPlanStore.markApplied(persistedPlan.id)
                    } else {
                        memoryDreamPlanStore.markDismissed(persistedPlan.id)
                    }
                    appliedPlan
                }
            }.onSuccess { appliedPlan ->
                _operationMessage.value = if (appliedPlan.hasChanges) {
                    context.getString(R.string.memory_dream_plan_applied)
                } else {
                    context.getString(R.string.memory_no_safe_dream_plan)
                }
            }.onFailure { error ->
                _operationMessage.value = context.getString(
                    R.string.memory_dream_apply_failed,
                    error.message ?: error::class.java.simpleName,
                )
            }
            _memoryTaskRunning.value = false
        }
    }

    fun dismissDreamPlan() {
        val persistedPlan = dreamPlan.value ?: return
        viewModelScope.launch {
            memoryDreamPlanStore.markDismissed(persistedPlan.id)
        }
    }

    fun exportMemories(directory: File) {
        viewModelScope.launch {
            _memoryTaskRunning.value = true
            runCatching {
                withContext(Dispatchers.IO) {
                    memoryImportExportManager.exportTo(directory)
                }
            }.onSuccess { result ->
                _operationMessage.value = context.getString(
                    R.string.memory_exported,
                    result.memoryCount,
                    result.root.absolutePath,
                )
            }.onFailure { error ->
                _operationMessage.value = context.getString(
                    R.string.memory_export_failed,
                    error.message ?: error::class.java.simpleName,
                )
            }
            _memoryTaskRunning.value = false
        }
    }

    fun importMemories(root: File) {
        viewModelScope.launch {
            _memoryTaskRunning.value = true
            runCatching {
                withContext(Dispatchers.IO) {
                    memoryImportExportManager.importFrom(root)
                }
            }.onSuccess { result ->
                _operationMessage.value = context.getString(
                    R.string.memory_imported,
                    result.importedCount,
                )
            }.onFailure { error ->
                _operationMessage.value = context.getString(
                    R.string.memory_import_failed,
                    error.message ?: error::class.java.simpleName,
                )
            }
            _memoryTaskRunning.value = false
        }
    }

    fun consumeOperationMessage() {
        _operationMessage.value = null
    }
}
