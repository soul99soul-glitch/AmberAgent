package app.amber.feature.runtime

import android.util.Log
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

class AgentToolActivityStore(
    private val titleResolver: ToolActivityTitleResolver = ToolActivityTitleResolver { _, rawTitle, _ -> rawTitle },
) {
    private val _sandboxActivity = MutableStateFlow<SandboxActivityUiState?>(null)
    val sandboxActivity: StateFlow<SandboxActivityUiState?> = _sandboxActivity.asStateFlow()
    private val activeExecutionsLock = Any()
    private val activeExecutionsByConversation = mutableMapOf<String, MutableList<String>>()
    private val _executingToolsByConversation = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val executingToolsByConversation: StateFlow<Map<String, List<String>>> =
        _executingToolsByConversation.asStateFlow()
    private val conversationScope = ThreadLocal<String?>()

    fun recordToolExecutionStarted(conversationId: String?, toolName: String) {
        val scopeId = conversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val normalizedName = toolName.trim().takeIf { it.isNotEmpty() } ?: return
        synchronized(activeExecutionsLock) {
            activeExecutionsByConversation
                .getOrPut(scopeId) { mutableListOf() }
                .add(normalizedName)
            _executingToolsByConversation.value = snapshotExecutingToolsLocked()
        }
    }

    fun recordToolExecutionFinished(conversationId: String?, toolName: String) {
        val scopeId = conversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val normalizedName = toolName.trim().takeIf { it.isNotEmpty() } ?: return
        synchronized(activeExecutionsLock) {
            val list = activeExecutionsByConversation[scopeId] ?: return
            val index = list.indexOfLast { it == normalizedName }
            if (index < 0) return
            list.removeAt(index)
            if (list.isEmpty()) {
                activeExecutionsByConversation.remove(scopeId)
            }
            _executingToolsByConversation.value = snapshotExecutingToolsLocked()
        }
    }

    fun activeExecutingToolsFlow(conversationId: String): Flow<List<String>> =
        executingToolsByConversation
            .map { it[conversationId].orEmpty() }
            .distinctUntilChanged()

    private fun snapshotExecutingToolsLocked(): Map<String, List<String>> =
        if (activeExecutionsByConversation.isEmpty()) {
            emptyMap()
        } else {
            activeExecutionsByConversation.mapValues { (_, tools) -> tools.toList() }
        }

    fun start(activity: SandboxActivityUiState) {
        _sandboxActivity.value = activity.copy(
            title = titleResolver.resolve(
                toolName = activity.toolName,
                rawTitle = activity.title,
                inputPreview = activity.inputPreview,
            ),
        ).withCurrentConversation()
    }

    suspend fun <T> withConversation(conversationId: String?, block: suspend () -> T): T {
        if (conversationId.isNullOrBlank()) {
            return block()
        }
        return withContext(conversationScope.asContextElement(conversationId)) {
            block()
        }
    }

    fun appendOutput(toolCallId: String, line: String) {
        _sandboxActivity.update { current ->
            if (current?.toolCallId == toolCallId) {
                current.copy(outputTail = current.outputTail.appendTailLine(line))
            } else {
                current
            }
        }
    }

    fun startTool(
        toolName: String,
        title: String,
        inputPreview: String = "",
        runtime: String = "",
        workspace: String = "",
        canCancel: Boolean = false,
        conversationId: String? = null,
    ): String {
        val toolCallId = "${toolName}_${System.currentTimeMillis()}"
        start(
            SandboxActivityUiState(
                toolCallId = toolCallId,
                toolName = toolName,
                title = title,
                status = ToolActivityStatus.RUNNING,
                inputPreview = inputPreview.take(MAX_INPUT_PREVIEW_CHARS),
                runtime = runtime,
                workspace = workspace,
                startedAtEpochMillis = System.currentTimeMillis(),
                canCancel = canCancel,
                conversationId = conversationId ?: conversationScope.get(),
            )
        )
        return toolCallId
    }

    fun complete(
        toolCallId: String,
        exitCode: Int,
        output: String,
        explicitStatus: ToolActivityStatus? = null,
    ) {
        _sandboxActivity.update { current ->
            if (current?.toolCallId == toolCallId) {
                current.copy(
                    status = explicitStatus
                        ?: if (exitCode == 0) ToolActivityStatus.SUCCEEDED else ToolActivityStatus.FAILED,
                    outputTail = output.trim().takeLast(MAX_OUTPUT_TAIL_CHARS),
                    endedAtEpochMillis = System.currentTimeMillis(),
                    canCancel = false,
                )
            } else {
                current
            }
        }
    }

    fun complete(toolCallId: String, output: String = "") {
        _sandboxActivity.update { current ->
            if (current?.toolCallId == toolCallId) {
                current.copy(
                    status = ToolActivityStatus.SUCCEEDED,
                    outputTail = output.trim().takeLast(MAX_OUTPUT_TAIL_CHARS),
                    endedAtEpochMillis = System.currentTimeMillis(),
                    canCancel = false,
                )
            } else {
                current
            }
        }
    }

    fun fail(toolCallId: String, error: Throwable) {
        Log.e(TAG, "Tool activity failed: $toolCallId", error)
        _sandboxActivity.update { current ->
            if (current?.toolCallId == toolCallId) {
                current.copy(
                    status = ToolActivityStatus.FAILED,
                    outputTail = error.toAgentToolFailureJson().takeLast(MAX_OUTPUT_TAIL_CHARS),
                    endedAtEpochMillis = System.currentTimeMillis(),
                    canCancel = false,
                )
            } else {
                current
            }
        }
    }

    fun cancel(toolCallId: String, output: String = "") {
        _sandboxActivity.update { current ->
            if (current?.toolCallId == toolCallId) {
                current.copy(
                    status = ToolActivityStatus.CANCELLED,
                    outputTail = output.trim().takeLast(MAX_OUTPUT_TAIL_CHARS),
                    endedAtEpochMillis = System.currentTimeMillis(),
                    canCancel = false,
                )
            } else {
                current
            }
        }
    }

    fun clear(toolCallId: String) {
        _sandboxActivity.update { current ->
            if (current?.toolCallId == toolCallId) null else current
        }
    }

    private fun String.appendTailLine(line: String): String =
        buildString {
            if (isNotBlank()) {
                append(this@appendTailLine)
                append('\n')
            }
            append(line)
        }.takeLast(MAX_OUTPUT_TAIL_CHARS)

    private fun SandboxActivityUiState.withCurrentConversation(): SandboxActivityUiState {
        return if (conversationId != null) {
            this
        } else {
            copy(conversationId = conversationScope.get())
        }
    }

    companion object {
        private const val TAG = "AgentToolActivityStore"
        private const val MAX_INPUT_PREVIEW_CHARS = 800
        private const val MAX_OUTPUT_TAIL_CHARS = 1_600
    }
}
