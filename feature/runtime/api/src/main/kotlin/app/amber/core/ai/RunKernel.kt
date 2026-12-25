package app.amber.core.ai

import app.amber.core.ai.transformers.InputMessageTransformer
import app.amber.core.ai.transformers.OutputMessageTransformer
import app.amber.core.model.AssistantMemory
import app.amber.core.model.Conversation
import app.amber.feature.runtime.ToolInvocationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage

/**
 * The consumer-facing entry to the agent tool loop: one [run] executes the
 * full model-round / tool-execution cycle until a terminal condition.
 *
 * Consumers (chat turn, subagent, DeepRead, Novel) describe the run as a
 * [GenerationRunSession] and collect streamed [GenerationChunk]s; loop
 * mechanics (step budget, tool exposure, approval gating, write-ahead ledger,
 * steer drain) live behind this interface in the runtime's kernel
 * implementation. Per-round model streaming is the kernel's own SPI
 * (`GenerationRoundEngine` in :app), never exposed to consumers.
 */
interface RunKernel {

    fun run(session: GenerationRunSession): Flow<GenerationChunk>

}

/** Live execution phase reported by [RunKernel] for fast-path interjection status summaries. */
enum class RunExecutionPhase {
    THINKING,
    EXECUTING_TOOLS,
    WAITING_APPROVAL,
}

/**
 * Runtime hook connecting a live interjection coordinator to an active [RunKernel] turn:
 * - Thinking/streaming preemption via [steerSignal] and [hasPendingSteer]
 * - Tool-batch safe boundary absorption via [hasPendingSteer] and [consumePendingSteer]
 * - Phase/tool progress snapshots via [onPhaseChanged]
 */
interface RunInterjectionController {
    /** Non-consuming check for waiting steer messages. */
    fun hasPendingSteer(): Boolean

    /** Hot signal emitted whenever a new steer interjection arrives for this run. */
    val steerSignal: Flow<Unit>

    /** Atomically consume all waiting steer messages for this run. */
    suspend fun consumePendingSteer(): List<UIMessage>

    /** Report execution phase transitions for instant status replies. */
    fun onPhaseChanged(
        phase: RunExecutionPhase,
        activeToolName: String? = null,
        completedToolCount: Int = 0,
    ) = Unit
}

/**
 * Everything the tool loop needs for one run, packed so the [RunKernel]
 * signature stays stable as loop concerns evolve.
 */
class GenerationRunSession(
    /** Values captured from the caller's final model and settings snapshot. */
    val settings: GenerationSettings,
    val model: Model,
    val messages: List<UIMessage>,
    val inputTransformers: List<InputMessageTransformer> = emptyList(),
    val outputTransformers: List<OutputMessageTransformer> = emptyList(),
    val memories: List<AssistantMemory>? = null,
    val tools: List<Tool> = emptyList(),
    val maxSteps: Int = 256,
    val processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    val autoApproveTools: Boolean = false,
    val autoApproveHighRiskTools: Boolean = false,
    /** Explicit opt-in for Jev risk review / approval triage (default OFF so full-autonomous stays uninterrupted). */
    val smartRiskReviewEnabled: Boolean = false,
    val autoApprovedToolNames: Set<String> = emptySet(),
    val invocationContext: ToolInvocationContext = ToolInvocationContext.Normal,
    val conversation: Conversation? = null,
    val consumeSteerMessages: suspend () -> List<UIMessage> = { emptyList() },
    val interjectionController: RunInterjectionController? = null,
    val runId: String? = null,
    val screenRunId: String? = runId,
    val onTerminal: (suspend (GenerationTerminal) -> Unit)? = null,
    /**
     * Protocol event sink for the tool lifecycle (Step 3): on the durable
     * path the kernel emits `ToolPrepared` after the write-ahead prepare and
     * the dispatcher emits `ToolStarted` / `ToolFinished` around execution,
     * each aligned with the ledger by effectId. Typically the run scope's
     * `AgentEventWriter`; null (tests, bare loops) keeps the loop silent.
     * Emission stays gated by the durable path even when a writer is present.
     */
    val toolLifecycleEvents: app.amber.core.agent.runtime.AgentEventWriter? = null,
    /**
     * Non-null enables server-side stored OpenAI Responses streaming for
     * this run (store=true + cursor persistence + reconnect + recovery).
     * Only the main chat path sets it, under the
     * openai_responses_resume capability flag + user toggle + strict
     * official-endpoint match; other callers keep the default.
     */
    val responsesResume: app.amber.ai.provider.ResponsesResumeRequest? = null,
    /**
     * Step 6 — separate sandbox from approval: the per-run sandbox policy the
     * kernel enforces at the ToolRuntime boundary on every tool execution,
     * independent of approval. Non-null by default
     * ([ExecutionPolicy.permissive]) so v1 production behavior is
     * byte-identical: only an explicitly narrowed policy changes what an
     * approved call may touch.
     */
    val executionPolicy: app.amber.feature.runtime.ExecutionPolicy =
        app.amber.feature.runtime.ExecutionPolicy.permissive(),
    /** Optional ephemeral user trigger sent only to the provider on step 0, never persisted. */
    val transientInternalUserPrompt: String? = null,
    /** Optional per-turn dynamic system instruction appended on every step of this run. */
    val extraSystemPrompt: String? = null,
    val useConversationContinuity: Boolean = true,
    val projectQuoteIds: ((List<UIMessage>) -> List<UIMessage>)? = null,
    val localVoiceRound: ((List<UIMessage>) -> UIMessage?)? = null,
    val backgroundContinuation: BackgroundContinuation? = null,
)


/** Only the chat owner can surrender this run. The kernel supplies its live tool policy. */
interface BackgroundContinuation {
    val atRiskFlow: Flow<Boolean> get() = kotlinx.coroutines.flow.emptyFlow()
    fun atRisk(): Boolean
    suspend fun transfer(messages: List<UIMessage>, mayDelegate: (String) -> Boolean): Boolean
}
