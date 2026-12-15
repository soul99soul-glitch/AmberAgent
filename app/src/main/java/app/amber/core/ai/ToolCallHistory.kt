package app.amber.core.ai

import app.amber.ai.ui.UIMessagePart
import app.amber.feature.runtime.ToolEffect
import app.amber.feature.runtime.ToolEffectStatus
import app.amber.feature.runtime.argsDigest
import java.security.MessageDigest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * GUI 操控（无障碍/adb 自动化）工具族前缀。这类工具的执行结果取决于外部屏幕状态：
 * 同参数跨步重复是长任务的正常形态（连续滑动、逐屏读取、滚动直到目标出现），
 * 不计入重复守卫的跨步签名计数，失控上界交给 maxSteps 步数预算（用户可配）。
 * 同批双胞胎与已计数 callId 的重发仍照常守卫。
 * （iOS ToolLoopGuard 对齐在 Android 侧放宽，双端契约以本注释为准。）
 */
private const val SCREEN_AUTOMATION_TOOL_PREFIX = "screen_"

/**
 * 显式等待/轮询类观察工具：同一句柄或页面加载等待期间参数与输出可能连续不变，
 * 不作为空转拦截，上界由 maxSteps 与超时预算约束。
 */
private val WAIT_OBSERVATION_TOOLS = setOf(
    "terminal_job_wait",
    "subagent_wait",
    "model_council_wait",
    "js_cell_wait",
    "webview_wait_for_load",
    "wm_wait",
)

// Dynamic read-only observations whose output may legitimately change between model steps.
// Progress is judged by effective output digest: changing output resets stagnation;
// identical args + unchanged output rejects only the single call on attempts 3..4 (keeping
// batch siblings and the run alive) and hard-stops on the 5th consecutive no-progress attempt.
private val DYNAMIC_OBSERVATION_TOOLS = setOf(
    "file_read", "file_list", "file_search",
    "terminal_job_read", "terminal_session_read", "terminal_job_list",
    "subagent_read", "model_council_read",
    "webview_read", "webview_find_text", "webview_links",
    "wm_observe", "wm_state", "wm_extract", "wm_get", "wm_find", "wm_network_inspect",
    "wm_screenshot", "wm_visual_snapshot", "wm_zcode_read",
    "icloud_read", "icloud_list", "icloud_search",
    "device_screen_snapshot",
)

private const val OBSERVATION_SKIP_AT_STAGNANT_COUNT = 2
private const val OBSERVATION_STOP_AT_STAGNANT_COUNT = 4

/** Volatile telemetry keys stripped when hashing structured observation outputs for progress. */
private val VOLATILE_OBSERVATION_KEYS = setOf(
    "timestamp", "timestamp_ms", "elapsed_ms", "duration_ms", "latency_ms",
    "checked_at", "fetched_at", "updated_at", "now_ms",
)

/** Failure-class tool-output statuses — mirrors the UI failure classifier (ChatMessageTools.toolHasFailure). */
private val FAILURE_TOOL_STATUSES = setOf("failed", "error", "denied", "timed_out", "interrupted", "policy_denied")
private const val OUTCOME_UNKNOWN_STATUS = "outcome_unknown"

/** Duplicate-call history for one kernel invocation, seeded from its durable run. */
internal class ToolCallHistory(
    private val duplicateSameBatchMessage: String,
    private val duplicateExistingMessage: String,
) {
    private data class ObservationProgress(
        val lastOutputHash: String,
        val stagnantCount: Int,
    )

    private val executedSignatures = mutableMapOf<Pair<String, String>, Int>()
    private val countedToolCallIds = mutableSetOf<String>()
    private val observationProgress = mutableMapOf<Pair<String, String>, ObservationProgress>()
    private val unknownOutcomeSignatures = mutableSetOf<Pair<String, String>>()

    fun seed(effects: List<ToolEffect>) {
        effects.forEach { effect ->
            if (effect.toolCallId in countedToolCallIds) return@forEach
            val signature = effect.toolName to effect.argsDigest
            if (effect.status == ToolEffectStatus.OUTCOME_UNKNOWN) {
                countedToolCallIds += effect.toolCallId
                unknownOutcomeSignatures += signature
                executedSignatures.merge(signature, 1, Int::plus)
                observationProgress.remove(signature)
                return@forEach
            }
            if (effect.status != ToolEffectStatus.FINISHED) return@forEach
            val output = ledgerEffectOutput(effect)
            if (output.isEmpty() || toolOutputIsFailure(output)) return@forEach
            recordSettledSignature(effect.toolCallId, effect.toolName, signature, output)
        }
    }

    // Feed the duplicate guard table: every settled non-failure
    // result counts as one occurrence — including guard-skipped
    // duplicates (their structured "skipped" output is not
    // failure-class), so the signature table sees execute AND
    // skip as occurrences and the stop gate fires on the third
    // occurrence even when the second was never executed. The
    // same toolCallId re-running (approval resume, ledger reuse)
    // is the same emission, never a second count; failure-class
    // outputs (same standard as the UI failure classifier) and
    // user/policy denials don't count either, so a failed or
    // denied call may retry with identical args.
    fun recordSettled(tools: List<UIMessagePart.Tool>) {
        for (tool in tools) {
            if (tool.toolCallId in countedToolCallIds) continue
            if (tool.output.isEmpty() || toolOutputIsFailure(tool.output)) continue
            val signature = tool.toolName to argsDigest(tool.input)
            recordSettledSignature(tool.toolCallId, tool.toolName, signature, tool.output)
        }
    }

    private fun recordSettledSignature(
        toolCallId: String,
        toolName: String,
        signature: Pair<String, String>,
        output: List<UIMessagePart>,
    ) {
        countedToolCallIds += toolCallId
        executedSignatures.merge(signature, 1, Int::plus)

        if (toolOutputIsOutcomeUnknown(output)) {
            unknownOutcomeSignatures += signature
            observationProgress.remove(signature)
            return
        }

        if (toolName in DYNAMIC_OBSERVATION_TOOLS && signature !in unknownOutcomeSignatures) {
            val previous = observationProgress[signature]
            if (toolOutputIsDuplicateSkip(output)) {
                if (previous != null) {
                    observationProgress[signature] = previous.copy(stagnantCount = previous.stagnantCount + 1)
                }
            } else {
                val digest = effectiveOutputDigest(output)
                observationProgress[signature] = if (previous != null && previous.lastOutputHash == digest) {
                    previous.copy(stagnantCount = previous.stagnantCount + 1)
                } else {
                    ObservationProgress(lastOutputHash = digest, stagnantCount = 1)
                }
            }
            return
        }

        // Any non-observation settled execution (e.g. file_edit, terminal_execute, screen_*)
        // may have changed external state; reset observation stagnation so subsequent reads
        // can observe the new state cleanly.
        if (!toolOutputIsDuplicateSkip(output) && toolName !in WAIT_OBSERVATION_TOOLS) {
            observationProgress.clear()
        }
    }

    /**
     * Classifies one step's tool calls against the duplicate-signature table,
     * in batch order.
     *
     * - Writes, unknown-outcome signatures, same-batch twins, and re-emitted
     *   already-counted callIds keep the strict hard-stop gate:
     *   occurrence 1 executes, occurrence 2 is skipped with a reminder,
     *   occurrence >= 3 stops the run.
     * - Dynamic read-only observations ([DYNAMIC_OBSERVATION_TOOLS]) with fresh
     *   callIds judge progress by effective output digest: changing output never
     *   trips the guard; unchanged consecutive outputs skip only that single call
     *   on attempts 3..4 (without killing batch siblings or the run) and hard-stop
     *   on the 5th consecutive no-progress attempt.
     * - Explicit wait tools ([WAIT_OBSERVATION_TOOLS]) and `screen_*` automation
     *   calls remain exempt across steps (same-batch twins and counted-callId
     *   re-emissions stay guarded).
     */
    class Classification(
        val toExecute: List<UIMessagePart.Tool>,
        val skipped: List<UIMessagePart.Tool>,
        val stopping: UIMessagePart.Tool?,
    )

    fun classify(tools: List<UIMessagePart.Tool>): Classification {
        val toExecute = mutableListOf<UIMessagePart.Tool>()
        val skipped = mutableListOf<UIMessagePart.Tool>()
        var stopping: UIMessagePart.Tool? = null
        val batchSeenCounts = mutableMapOf<Pair<String, String>, Int>()
        for (tool in tools) {
            val signature = tool.toolName to argsDigest(tool.input)
            val batchSeen = batchSeenCounts[signature] ?: 0
            val isFreshCallId = tool.toolCallId !in countedToolCallIds
            val isUnknownOutcome = signature in unknownOutcomeSignatures

            if (isFreshCallId && !isUnknownOutcome && batchSeen == 0 && tool.toolName in DYNAMIC_OBSERVATION_TOOLS) {
                val stagnant = observationProgress[signature]?.stagnantCount ?: 0
                val occurrence = stagnant + 1
                when {
                    stagnant < OBSERVATION_SKIP_AT_STAGNANT_COUNT -> {
                        batchSeenCounts[signature] = 1
                        toExecute += tool
                    }
                    stagnant < OBSERVATION_STOP_AT_STAGNANT_COUNT -> {
                        batchSeenCounts[signature] = 1
                        skipped += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    duplicateSkipOutput(
                                        occurrence = occurrence,
                                        message = duplicateExistingMessage,
                                    ),
                                ),
                            ),
                        )
                    }
                    else -> {
                        stopping = tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    duplicateSkipOutput(
                                        occurrence = occurrence,
                                        message = duplicateExistingMessage,
                                    ),
                                ),
                            ),
                        )
                        break
                    }
                }
                continue
            }

            val crossStepExempt = isFreshCallId && !isUnknownOutcome && (
                tool.toolName in DYNAMIC_OBSERVATION_TOOLS ||
                    tool.toolName in WAIT_OBSERVATION_TOOLS ||
                    tool.toolName.startsWith(SCREEN_AUTOMATION_TOOL_PREFIX)
                )
            val priorOccurrences = if (crossStepExempt) 0 else executedSignatures[signature] ?: 0
            val occurrence = priorOccurrences + batchSeen + 1
            when {
                occurrence == 1 -> {
                    batchSeenCounts[signature] = batchSeen + 1
                    toExecute += tool
                }
                // Second occurrence: a same-batch twin of a call executing in
                // this very batch, or the cross-step repeat of an already
                // counted execution — either way it never reaches
                // executeBatch.
                occurrence == 2 -> {
                    batchSeenCounts[signature] = batchSeen + 1
                    skipped += tool.copy(
                        output = listOf(
                            UIMessagePart.Text(
                                duplicateSkipOutput(
                                    occurrence = 2,
                                    message = if (batchSeen > 0) {
                                        duplicateSameBatchMessage
                                    } else {
                                        duplicateExistingMessage
                                    },
                                ),
                            ),
                        ),
                    )
                }
                else -> {
                    stopping = tool.copy(
                        output = listOf(
                            UIMessagePart.Text(
                                duplicateSkipOutput(
                                    occurrence = occurrence,
                                    message = duplicateExistingMessage,
                                ),
                            ),
                        ),
                    )
                    break
                }
            }
        }
        return Classification(toExecute, skipped, stopping)
    }

    /**
     * Structured output attached to a guard-skipped duplicate call. `skipped`
     * is an established status (RecipeRunner, UI classification) — outside the
     * failure set, so the model reads the reminder and self-corrects.
     * [message] distinguishes the same-batch twin (never executed at all)
     * from the cross-step repeat (already executed with identical args).
     */
    private fun duplicateSkipOutput(
        occurrence: Int,
        message: String,
    ): String = buildJsonObject {
        put("status", "skipped")
        put("reason", "duplicate_tool_call")
        put("occurrence", occurrence)
        put("message", message)
    }.toString()

    /**
     * Best-effort reconstruction of a FINISHED effect's output for the guard
     * rebuild: decode the persisted payload, falling back to the retained
     * summary as plain text (the payload is dropped once the result has landed
     * in the conversation). An empty result counts as "no output" — the same
     * not-counted treatment the in-run rule gives empty outputs.
     */
    private fun ledgerEffectOutput(effect: ToolEffect): List<UIMessagePart> {
        val payload = effect.resultPayload
        if (payload != null) {
            runCatching { Json.decodeFromString<List<UIMessagePart>>(payload) }.getOrNull()?.let { return it }
        }
        return effect.resultSummary?.let { listOf(UIMessagePart.Text(it)) } ?: emptyList()
    }
}

internal fun effectiveOutputDigest(output: List<UIMessagePart>): String {
    val canonical = output.joinToString("\u0000") { part ->
        when (part) {
            is UIMessagePart.Text -> "text:${canonicalizeObservationText(part.text)}"
            is UIMessagePart.Image -> "image:${part.url}"
            else -> part.toString()
        }
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

private fun canonicalizeObservationText(raw: String): String {
    val trimmed = raw.trim()
    val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() ?: return trimmed
    return stripVolatileObservationKeys(parsed).toString()
}

private fun stripVolatileObservationKeys(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(
        element.entries
            .filterNot { (key, _) -> key.lowercase() in VOLATILE_OBSERVATION_KEYS }
            .sortedBy { it.key }
            .associate { (key, value) -> key to stripVolatileObservationKeys(value) },
    )
    is JsonArray -> JsonArray(element.map(::stripVolatileObservationKeys))
    else -> element
}

private fun toolOutputIsDuplicateSkip(output: List<UIMessagePart>): Boolean {
    val obj = output.filterIsInstance<UIMessagePart.Text>()
        .firstNotNullOfOrNull { part ->
            runCatching { Json.parseToJsonElement(part.text).jsonObject }.getOrNull()
        } ?: return false
    val status = runCatching { obj["status"]?.jsonPrimitive?.contentOrNull?.lowercase() }.getOrNull()
    val reason = runCatching { obj["reason"]?.jsonPrimitive?.contentOrNull?.lowercase() }.getOrNull()
    return status == "skipped" && reason == "duplicate_tool_call"
}

private fun toolOutputIsOutcomeUnknown(output: List<UIMessagePart>): Boolean {
    val obj = output.filterIsInstance<UIMessagePart.Text>()
        .firstNotNullOfOrNull { part ->
            runCatching { Json.parseToJsonElement(part.text).jsonObject }.getOrNull()
        } ?: return false
    val status = runCatching { obj["status"]?.jsonPrimitive?.contentOrNull?.lowercase() }.getOrNull()
    return status == OUTCOME_UNKNOWN_STATUS
}

/**
 * Whether a tool's structured output is failure-class — the SAME standard
 * as the UI failure classifier (ChatMessageTools.toolHasFailure): a status
 * in its failure set, or a non-blank `error` field. Plain-text or
 * unparseable output is not failure-class.
 */
internal fun toolOutputIsFailure(output: List<UIMessagePart>): Boolean {
    val obj = output.filterIsInstance<UIMessagePart.Text>()
        .firstNotNullOfOrNull { part ->
            runCatching { Json.parseToJsonElement(part.text).jsonObject }.getOrNull()
        } ?: return false
    val status = runCatching { obj["status"]?.jsonPrimitive?.contentOrNull?.lowercase() }.getOrNull()
    if (status != null && status in FAILURE_TOOL_STATUSES) return true
    val error = runCatching { obj["error"]?.jsonPrimitive?.contentOrNull }.getOrNull()
    return !error.isNullOrBlank()
}
