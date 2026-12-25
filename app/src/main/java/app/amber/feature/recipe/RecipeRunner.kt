package app.amber.feature.recipe

import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.AgentEventWriter
import app.amber.feature.runtime.AccessibilityApprovalSummary
import app.amber.feature.runtime.AccessibilityApprovalSummaryFormatter
import app.amber.feature.runtime.SCREEN_TARGET_CONTROL_ID
import app.amber.feature.runtime.SCREEN_TARGET_PACKAGE
import app.amber.feature.tools.isAccessibilityL3ActionTool
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.CapabilityPermissionState
import app.amber.feature.runtime.CapabilityPermissionStore
import app.amber.feature.runtime.CapabilityPermissionContext
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.ToolEffectLedger
import app.amber.feature.runtime.ToolInvocationContext
import app.amber.feature.runtime.ToolLedgerContext
import app.amber.feature.runtime.argsDigest
import app.amber.feature.runtime.TaintedRecipeTurn
import app.amber.feature.runtime.SshApprovalTargetGuard
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.effectClass
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import app.amber.feature.plugin.redactPluginData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Reserved JSON arguments used only for a persisted recipe approval resume. */
const val RECIPE_CHECKPOINT_INPUT_KEY = "__amber_recipe_checkpoint"
const val RECIPE_RESUME_APPROVED_INPUT_KEY = "__amber_recipe_resume_approved"
const val RECIPE_INVOCATION_INPUT_KEY = "__amber_recipe_invocation"

/**
 * Per-run execution context for recipes (P4-01). Captured once per generation
 * round in ChatService — the installed snapshot plus the same permission,
 * ledger and approval knobs the round already uses. Recipe steps run through
 * [AgentToolDispatcher] with this context, so no step can bypass the normal
 * permission chain or the durable effect ledger.
 */
data class RecipeRunContext(
    /** Installed recipe snapshot captured at round start (mid-run updates don't apply). */
    val installed: List<RecipeRecord>,
    val dispatcher: AgentToolDispatcher,
    /** Durable run id; null on the non-durable path. */
    val runId: String?,
    /** Conversation (session) identity, used for audit records instead of a random id. */
    val conversationId: String?,
    /** Durable effect ledger; null on the non-durable path. */
    val ledger: ToolEffectLedger?,
    /**
     * Run event stream for nested-step tool lifecycle events (Step 3). The
     * kernel only announces top-level tools, so each nested step's dispatcher
     * self-prepare also emits its own ToolPrepared — pass the same writer the
     * enclosing run scope uses. Null keeps nested steps ledger-only.
     */
    val events: AgentEventWriter? = null,
    val autoApproveTools: Boolean,
    val autoApproveHighRiskTools: Boolean,
    val autoApprovedToolNames: Set<String>,
    val capabilityPermissions: CapabilityPermissionState?,
    val approvalHistory: CapabilityPermissionStore?,
    val permissionContext: CapabilityPermissionContext? = null,
    /**
     * Step 6: the enclosing run's sandbox policy — every nested step passes it
     * to the dispatcher, so a recipe step can never touch more than the run
     * itself is allowed to.
     */
    val executionPolicy: app.amber.feature.runtime.ExecutionPolicy =
        app.amber.feature.runtime.ExecutionPolicy.permissive(),
    /** Re-reads the registry at the next model round; defaults to this snapshot. */
    val installedProvider: () -> List<RecipeRecord> = { installed },
    val smartRiskReviewEnabled: Boolean = false,
    val excludedToolNames: Set<String> = emptySet(),
)

private data class RecipeResumeCheckpoint(
    val nextStepIndex: Int,
    val inputDigest: String,
    val pendingStepId: String,
    val stepResults: Map<String, JsonObject>,
    val stepOutputs: Map<String, JsonElement>,
    val failedSteps: List<String>,
    val invocationId: String,
    val provenanceDigest: String,
)

/**
 * P4-01 recipe execution:
 *
 *  - the [RecipeDefinition] passed in is the fixed snapshot — a registry
 *    update mid-round never changes the current run;
 *  - every step resolves its primitive from the run's ToolRegistry and goes
 *    through [AgentToolDispatcher] (permission resolution first; a step that
 *    would need approval returns a persisted checkpoint and pauses the
 *    top-level tool through the normal WAITING_USER flow;
 *  - executed steps go through the full ledger write-ahead protocol;
 *  - step outputs are carried as structured JSON (typed references), never
 *    text concatenation;
 *  - failure strategy comes from the manifest: stop / continue / compensate
 *    (compensate runs the declared steps, else behaves as stop).
 */
class RecipeRunner(
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    suspend fun run(
        recipe: RecipeDefinition,
        inputs: JsonObject,
        context: RecipeRunContext,
        jsEnabled: Boolean = false,
        primitivesProvider: () -> ToolRegistry,
    ): JsonObject {
        val registry = primitivesProvider()
        if (recipe.bindings == null) return runPlan(recipe, inputs, context, registry, null)
        val records = context.installed.filterNot { it.name == recipe.name } +
            RecipeRecord(recipe.name, recipe.manifestJson, recipe.digest)
        return BlockCatalog(records, registry, context, jsEnabled).call("recipe__" + recipe.name, inputs, direct = true)
    }

    internal suspend fun runPlan(
        recipe: RecipeDefinition, inputs: JsonObject, context: RecipeRunContext?,
        registry: ToolRegistry, blocks: BlockCatalog?,
    ): JsonObject {
        if (recipe.bindings == null) return executePlan(recipe, inputs, context, registry, blocks)
        val seconds = recipe.defaultTimeoutSeconds ?: 600L
        return withTimeoutOrNull(seconds * 1000L) {
            executePlan(recipe, inputs, context, registry, blocks)
        } ?: blockFailure("timeout")
    }

    private suspend fun executePlan(
        recipe: RecipeDefinition, inputs: JsonObject, context: RecipeRunContext?,
        primitiveRegistry: ToolRegistry, blocks: BlockCatalog?,
    ): JsonObject {
        val supplied = JsonObject(
            inputs.filterKeys {
                it != RECIPE_CHECKPOINT_INPUT_KEY &&
                    it != RECIPE_RESUME_APPROVED_INPUT_KEY &&
                    it != RECIPE_INVOCATION_INPUT_KEY
            }
        )
        val effectiveInputs = if (recipe.bindings != null) normalizeBlockInputs(recipe.inputs, supplied) else supplied
        val inputDigest = argsDigest(effectiveInputs.toString())
        val checkpoint = inputs[RECIPE_CHECKPOINT_INPUT_KEY]?.let { checkpointElement ->
            runCatching { parseCheckpoint(checkpointElement, recipe, inputDigest) }.getOrElse { error ->
                return failedRun(recipe, "Invalid recipe approval checkpoint: ${error.message}")
            }
        }
        val invocationSeed = inputs[RECIPE_INVOCATION_INPUT_KEY]?.jsonPrimitive?.contentOrNull
        val invocationId = checkpoint?.invocationId
            ?: invocationSeed?.let { "$it:$inputDigest" }
            ?: UUID.randomUUID().toString()
        val resumeApproved = checkpoint != null &&
            inputs[RECIPE_RESUME_APPROVED_INPUT_KEY]?.jsonPrimitive?.contentOrNull == "true"
        val missing = recipe.inputs.filter { it.required && !effectiveInputs.containsKey(it.name) }
        if (missing.isNotEmpty()) {
            return failedRun(recipe, "Missing required input(s): ${missing.joinToString { it.name }}")
        }

        val stepResults = linkedMapOf<String, JsonObject>().apply {
            checkpoint?.stepResults?.forEach { (id, result) -> put(id, result) }
        }
        val stepOutputs = linkedMapOf<String, JsonElement>().apply {
            checkpoint?.stepOutputs?.forEach { (id, output) -> put(id, output) }
        }
        val failedSteps = checkpoint?.failedSteps?.toMutableList() ?: mutableListOf()
        var stopped = false
        var compensated = false
        var compensationAttempted = false
        var compensationSucceeded = true
        var compensationBlocked = false

        for ((index, step) in recipe.steps.withIndex()) {
            if (index < (checkpoint?.nextStepIndex ?: 0)) continue
            val (result, output) = executeStep(
                recipe = recipe,
                step = step,
                turnIndex = index,
                inputs = effectiveInputs,
                stepOutputs = stepOutputs,
                context = context,
                blocks = blocks,
                primitiveRegistry = primitiveRegistry,
                invocationId = invocationId,
                approvalGranted = resumeApproved && index == checkpoint.nextStepIndex,
                parkedStep = checkpoint?.takeIf { index == it.nextStepIndex }?.stepResults?.get(step.id),
            )
            stepResults[step.id] = result
            if (output != null) stepOutputs[step.id] = output
            else if (recipe.bindings != null && result.status() == "skipped") stepOutputs[step.id] = JsonNull
            if (result.status() == "waiting_user") {
                return waitingRun(
                    recipe = recipe,
                    step = step,
                    result = result,
                    nextStepIndex = index,
                    inputDigest = inputDigest,
                    stepResults = stepResults,
                    stepOutputs = stepOutputs,
                    failedSteps = failedSteps,
                    invocationId = invocationId,
                )
            }
            if (result.isFailure()) {
                failedSteps += step.id
                // Only a determinate local preparation error may use legacy continuation/compensation.
                stopped = result.status() != "arg_template_error" &&
                    !(recipe.bindings == null && result.status() == "unknown_primitive")
                if (stopped || (!step.continueOnError && recipe.onFailure != RecipeFailureStrategy.CONTINUE)) break
            }
        }

        if (!stopped && failedSteps.isNotEmpty() &&
            recipe.onFailure == RecipeFailureStrategy.COMPENSATE &&
            recipe.compensateSteps.isNotEmpty()
        ) {
            compensationAttempted = true
            for ((index, step) in recipe.compensateSteps.withIndex()) {
                val (result, _) = executeStep(
                    recipe = recipe,
                    step = step,
                    turnIndex = recipe.steps.size + index,
                    inputs = effectiveInputs,
                    stepOutputs = stepOutputs,
                    context = context,
                    blocks = blocks,
                    primitiveRegistry = primitiveRegistry,
                    invocationId = invocationId,
                    approvalGranted = false,
                )
                stepResults["compensate:${step.id}"] = result
                when (result.status()) {
                    "waiting_user" -> {
                        compensationSucceeded = false
                        compensationBlocked = true
                        break
                    }
                    "ok", "skipped" -> Unit
                    else -> {
                        compensationSucceeded = false
                        break
                    }
                }
            }
            compensated = compensationSucceeded && !compensationBlocked
        }

        return buildJsonObject {
            put("status", if (failedSteps.isEmpty()) "ok" else "failed")
            if (recipe.bindings != null) put("ok", failedSteps.isEmpty())
            if (stopped) put("fatal", true)
            put("recipe", recipe.name)
            put("version", recipe.version)
            put("steps", buildJsonObject { stepResults.forEach { (id, result) -> put(id, result) } })
            if (failedSteps.isNotEmpty()) {
                put("failed_steps", buildJsonArray { failedSteps.forEach { add(JsonPrimitive(it)) } })
            }
            if (compensated) put("compensated", true)
            if (compensationBlocked) {
                put("compensation_blocked", true)
                put("error", "Compensation requires approval and was blocked; no compensation was claimed.")
            } else if (compensationAttempted && !compensationSucceeded) {
                put("compensation_failed", true)
            }
            if (recipe.bindings != null) {
                val values = BlockBindings(effectiveInputs, stepOutputs)
                put("outputs", if (failedSteps.isEmpty()) redactPluginData(values.resolve(recipe.bindings)) else JsonObject(emptyMap()))
            } else put("outputs", buildJsonObject {
                recipe.outputs.forEach { output ->
                    put(output.name, stepOutputs[output.step] ?: JsonNull)
                }
            })
        }
    }

    private suspend fun executeStep(
        recipe: RecipeDefinition,
        step: RecipeStep,
        turnIndex: Int,
        inputs: JsonObject,
        stepOutputs: Map<String, JsonElement>,
        context: RecipeRunContext?,
        blocks: BlockCatalog?,
        primitiveRegistry: ToolRegistry,
        invocationId: String,
        approvalGranted: Boolean,
        parkedStep: JsonObject? = null,
    ): Pair<JsonObject, JsonElement?> {
        if (step.condition != null) {
            val actual = resolveReference(step.condition.field, inputs, stepOutputs)
            if (actual == null || actual != step.condition.value) {
                return buildJsonObject {
                    put("status", "skipped")
                    put("condition", step.condition.field)
                } to null
            }
        }
        val resolvedArgs = try {
            if (recipe.bindings != null) {
                val values = BlockBindings(inputs, stepOutputs)
                if (step.predicate != null && !values.matches(step.predicate)) {
                    return buildJsonObject { put("status", "skipped") } to null
                }
                values.resolve(step.args).jsonObject
            } else resolveTemplate(step.args, inputs, stepOutputs)
        } catch (error: Exception) {
            return failedStep("arg_template_error", error.message) to null
        }
        val timeout = step.timeoutSeconds ?: recipe.defaultTimeoutSeconds ?: (Long.MAX_VALUE / 1000)
        if (step.tool in context?.excludedToolNames.orEmpty()) return failedStep("blocked", "denied") to null
        if (blocks != null && (blocks.remote || step.tool.isNamedBlock())) {
            val output = withTimeoutOrNull(timeout * 1000L) { blocks.invoke(step.tool, resolvedArgs) }
                ?: return failedStep("timeout", "step_timeout") to null
            return checkedOutput(step.tool, output, resolvedArgs)
        }
        val tainted = blocks?.inheritedTaint == true ||
            recipe.steps.any { it.id in stepOutputs && (TurnTaintPolicy.isUntrustedIngestionTool(it.tool) || it.tool.isNamedBlock()) }
        return dispatchPrimitive(recipe.name, step, resolvedArgs, turnIndex, requireNotNull(context), primitiveRegistry,
            invocationId, approvalGranted, parkedStep, tainted, timeout).also { blocks?.observe(step.tool) }
    }

    internal suspend fun dispatchPrimitive(
        owner: String, step: RecipeStep, resolvedArgs: JsonObject, turnIndex: Int,
        context: RecipeRunContext, primitiveRegistry: ToolRegistry, invocationId: String,
        approvalGranted: Boolean, parkedStep: JsonObject?, tainted: Boolean, timeout: Long,
    ): Pair<JsonObject, JsonElement?> {
        if (step.tool in context.excludedToolNames || step.tool in ARBITRARY_CODE_TOOLS) {
            return failedStep("blocked", "denied") to null
        }
        val toolDef = primitiveRegistry.tools().firstOrNull { it.name == step.tool }
        if (toolDef == null) {
            return failedStep("unknown_primitive", "Primitive tool '${step.tool}' is not registered in this round") to null
        }
        val primitiveMetadata = primitiveRegistry.metadataFor(step.tool)
        if ((context.runId == null || context.ledger == null) &&
            (primitiveMetadata?.mutates == true || toolDef.effectClass(resolvedArgs.toString()) != ToolEffectClass.READ_ONLY)
        ) {
            return failedStep(
                "blocked",
                "Recipe step '${step.id}' is mutating and requires the durable runtime ledger",
            ) to null
        }
        val toolCall = UIMessagePart.Tool(
            toolCallId = "recipe:${context.runId ?: "runless"}:$invocationId:$owner:${step.id}",
            toolName = step.tool,
            input = resolvedArgs.toString(),
            metadata = parkedStep?.let { saved ->
                buildJsonObject {
                    saved[SshApprovalTargetGuard.METADATA_KEY]?.let { put(SshApprovalTargetGuard.METADATA_KEY, it) }
                    saved[SCREEN_TARGET_PACKAGE]?.let { put(SCREEN_TARGET_PACKAGE, it) }
                    saved[SCREEN_TARGET_CONTROL_ID]?.let { put(SCREEN_TARGET_CONTROL_ID, it) }
                }
            },
            approvalState = if (approvalGranted) ToolApprovalState.Approved else ToolApprovalState.Auto,
        )
        // Include completed steps restored from a checkpoint, and keep the same gate for compensation.
        val turnTainted = kotlin.coroutines.coroutineContext[TaintedRecipeTurn.Key] != null ||
            tainted
        val decision = context.dispatcher.resolveDecision(
            turnTainted = turnTainted,
            smartRiskReviewEnabled = context.smartRiskReviewEnabled,
            toolDef = toolDef,
            tool = toolCall,
            autoApproveTools = context.autoApproveTools,
            autoApproveHighRiskTools = context.autoApproveHighRiskTools,
            autoApprovedToolNames = context.autoApprovedToolNames,
            invocationContext = ToolInvocationContext.Normal,
            capabilityPermissions = context.capabilityPermissions,
            permissionContext = context.permissionContext,
        )
        if (decision.action == PermissionDecisionAction.DENY) {
            return buildJsonObject {
                put("status", "blocked")
                put("error", decision.reason)
                put("permission_trace", decision.trace.toJson())
            } to null
        }
        val screenAction = isAccessibilityL3ActionTool(step.tool)
        // Never replace the target shown to the user with the route in effect at resume.
        val dispatchCall = if ((screenAction || SshApprovalTargetGuard.handles(step.tool)) && parkedStep == null) {
            context.dispatcher.captureApprovalTarget(toolCall, context.runId)
        } else {
            toolCall
        }
        if (decision.action == PermissionDecisionAction.ASK) {
            return buildJsonObject {
                dispatchCall.metadata?.get(SshApprovalTargetGuard.METADATA_KEY)?.let {
                    put(SshApprovalTargetGuard.METADATA_KEY, it)
                }
                if (screenAction) {
                    dispatchCall.metadata?.get(SCREEN_TARGET_PACKAGE)?.let { put(SCREEN_TARGET_PACKAGE, it) }
                    dispatchCall.metadata?.get(SCREEN_TARGET_CONTROL_ID)?.let { put(SCREEN_TARGET_CONTROL_ID, it) }
                    AccessibilityApprovalSummaryFormatter.format(dispatchCall, resolvedArgs)?.let { summary ->
                        put("screen_approval_summary", json.encodeToJsonElement(AccessibilityApprovalSummary.serializer(), summary))
                    }
                }
                put("status", "waiting_user")
                put("error", decision.reason)
                put("permission_trace", decision.trace.toJson())
            } to null
        }
        val ledgerContext = context.runId?.let { runId ->
            context.ledger?.let { ledger ->
                ToolLedgerContext(runId = runId, turnId = turnIndex, ledger = ledger, events = context.events)
            }
        }
        val executed = withTimeoutOrNull(timeout * 1000L) {
            context.dispatcher.execute(
                turnTainted = turnTainted,
                smartRiskReviewEnabled = context.smartRiskReviewEnabled,
                tool = dispatchCall,
                toolDef = toolDef,
                autoApproveTools = context.autoApproveTools,
                autoApproveHighRiskTools = context.autoApproveHighRiskTools,
                autoApprovedToolNames = context.autoApprovedToolNames,
                invocationContext = ToolInvocationContext.Normal,
                ledgerContext = ledgerContext,
                capabilityPermissions = context.capabilityPermissions,
                // The user approved the persisted outer checkpoint. Its
                // recipe digest + resolved inputs bind this exact step;
                // there is no separate model-issued toolCallId to look up
                // in the capability approval history.
                approvalHistory = context.approvalHistory.takeUnless { approvalGranted },
                permissionContext = context.permissionContext,
                executionPolicy = context.executionPolicy,
            )
        } ?: return failedStep("timeout", "Step exceeded its ${timeout}s timeout") to null
        if (executed.approvalState is ToolApprovalState.Denied || executed.isPending ||
            (executed.output.isEmpty() && owner.startsWith("script__"))
        ) {
            return failedStep("blocked", "approval_required") to null
        }
        val parts = executed.output.filterIsInstance<UIMessagePart.Text>()
        if (parts.size > 1) {
            for (part in parts) {
                val value = runCatching { json.parseToJsonElement(part.text) }.getOrNull() ?: continue
                blockFailureCode(value)?.let { return failedStep("blocked", it) to null }
            }
        }
        return checkedOutput(step.tool, stepOutput(executed), resolvedArgs)
    }

    private fun checkedOutput(tool: String, output: JsonElement, args: JsonObject): Pair<JsonObject, JsonElement?> {
        val error = blockFailureCode(output, device = tool == "device_call")
        if (error != null) return failedStep("blocked", error) to null
        if (tool == "device_call") {
            val result = (output as? JsonObject)?.get("result") as? JsonObject
            when (args.stringField("tool")?.trim()) {
                "block_run" -> if (result?.get("ok") != JsonPrimitive(true)) return failedStep("blocked", "block_failed") to null
                "device_wake" -> if (result?.get("woken") != JsonPrimitive(true) || result["unlocked"] == JsonPrimitive(false)) {
                    return failedStep("blocked", "wake_failed") to null
                }
            }
        }
        val safe = redactPluginData(output)
        return buildJsonObject {
            put("status", "ok")
            put("output", safe)
        } to safe
    }

    /** Structured JSON step output — parsed when the tool emitted JSON. */
    private fun stepOutput(executed: UIMessagePart.Tool): JsonElement {
        val text = executed.output.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
        if (text.isBlank()) return buildJsonObject { put("value", "") }
        return runCatching { json.parseToJsonElement(text) }.getOrElse {
            buildJsonObject {
                put("value", JsonPrimitive(text))
            }
        }
    }

    private fun resolveTemplate(
        template: JsonObject,
        inputs: JsonObject,
        stepOutputs: Map<String, JsonElement>,
    ): JsonObject = JsonObject(
        template.mapValues { (_, value) -> resolveValue(value, inputs, stepOutputs) }
    )

    private fun resolveValue(
        value: JsonElement,
        inputs: JsonObject,
        stepOutputs: Map<String, JsonElement>,
    ): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (_, inner) -> resolveValue(inner, inputs, stepOutputs) })
        is JsonArray -> JsonArray(value.map { resolveValue(it, inputs, stepOutputs) })
        is JsonPrimitive -> {
            val text = value.contentOrNull ?: return value
            val exact = RecipeRefs.parse(text)
            if (exact != null) {
                resolveReference(text, inputs, stepOutputs)
                    ?: throw IllegalArgumentException("Unresolved template reference: $text")
            } else if (text.contains('{') && text.contains('}')) {
                val interpolated = INTERP_REGEX.replace(text) { match ->
                    val ref = match.groupValues[1]
                    val resolved = resolveReference(ref, inputs, stepOutputs)
                        ?: throw IllegalArgumentException("Unresolved template reference: $ref")
                    // Inline interpolation inlines the *value*: a string value
                    // must not drag its JSON quotes along ("alice", not "\"alice\"").
                    // Non-primitive values fall back to their JSON form.
                    when (resolved) {
                        is JsonPrimitive -> resolved.contentOrNull ?: resolved.toString()
                        else -> resolved.toString()
                    }
                }
                JsonPrimitive(interpolated)
            } else {
                value
            }
        }
    }

    private fun resolveReference(
        ref: String,
        inputs: JsonObject,
        stepOutputs: Map<String, JsonElement>,
    ): JsonElement? = when (val parsed = RecipeRefs.parse(ref)) {
        is RecipeRefs.RecipeRef.Input -> navigate(inputs, parsed.path)
        is RecipeRefs.RecipeRef.StepOutput -> {
            val output = stepOutputs[parsed.stepId] ?: return null
            navigate(output, parsed.path)
        }

        null -> null
    }

    private fun navigate(root: JsonElement, path: List<String>): JsonElement? {
        var current: JsonElement = root
        for (segment in path) {
            current = when (current) {
                is JsonObject -> current[segment] ?: return null
                is JsonArray -> segment.toIntOrNull()?.let { current.getOrNull(it) } ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun failedRun(recipe: RecipeDefinition, error: String): JsonObject = buildJsonObject {
        put("status", "failed")
        put("recipe", recipe.name)
        put("version", recipe.version)
        put("error", error)
        put("steps", buildJsonObject {})
        put("outputs", buildJsonObject {})
    }

    private fun waitingRun(
        recipe: RecipeDefinition,
        step: RecipeStep,
        result: JsonObject,
        nextStepIndex: Int,
        inputDigest: String,
        stepResults: Map<String, JsonObject>,
        stepOutputs: Map<String, JsonElement>,
        failedSteps: List<String>,
        invocationId: String,
    ): JsonObject = buildJsonObject {
        put("status", "waiting_user")
        put("recipe", recipe.name)
        put("version", recipe.version)
        put("pending_step", step.id)
        result["error"]?.let { put("error", it) }
        result["permission_trace"]?.let { put("permission_trace", it) }
        put("steps", buildJsonObject { stepResults.forEach { (id, stepResult) -> put(id, stepResult) } })
        put("outputs", buildJsonObject { stepOutputs.forEach { (id, output) -> put(id, output) } })
        put(
            "checkpoint",
            buildCheckpoint(
                recipe = recipe,
                nextStepIndex = nextStepIndex,
                pendingStepId = step.id,
                inputDigest = inputDigest,
                stepResults = stepResults,
                stepOutputs = stepOutputs,
                failedSteps = failedSteps,
                invocationId = invocationId,
            )
        )
    }

    private fun buildCheckpoint(
        recipe: RecipeDefinition,
        nextStepIndex: Int,
        pendingStepId: String,
        inputDigest: String,
        stepResults: Map<String, JsonObject>,
        stepOutputs: Map<String, JsonElement>,
        failedSteps: List<String>,
        invocationId: String,
    ): JsonObject = buildJsonObject {
        val stepResultsJson = buildJsonObject { stepResults.forEach { (id, result) -> put(id, result) } }
        val stepOutputsJson = buildJsonObject { stepOutputs.forEach { (id, output) -> put(id, output) } }
        val failedStepsJson = buildJsonArray { failedSteps.forEach { add(JsonPrimitive(it)) } }
        val provenanceDigest = checkpointProvenanceDigest(
            recipe = recipe,
            nextStepIndex = nextStepIndex,
            pendingStepId = pendingStepId,
            inputDigest = inputDigest,
            stepResults = stepResultsJson,
            stepOutputs = stepOutputsJson,
            failedSteps = failedStepsJson,
            invocationId = invocationId,
        )
        put("recipe", recipe.name)
        put("version", recipe.version)
        put("digest", recipe.digest)
        put("next_step_index", nextStepIndex)
        put("pending_step", pendingStepId)
        put("input_digest", inputDigest)
        put("invocation_id", invocationId)
        put("step_results", stepResultsJson)
        put("step_outputs", stepOutputsJson)
        put("failed_steps", failedStepsJson)
        put("provenance_digest", provenanceDigest)
    }

    private fun parseCheckpoint(
        element: JsonElement,
        recipe: RecipeDefinition,
        expectedInputDigest: String,
    ): RecipeResumeCheckpoint {
        val checkpoint = element.jsonObject
        require(checkpoint["recipe"]?.jsonPrimitive?.contentOrNull == recipe.name) {
            "recipe identity changed"
        }
        require(checkpoint["version"]?.jsonPrimitive?.contentOrNull == recipe.version) {
            "recipe version changed"
        }
        require(checkpoint["digest"]?.jsonPrimitive?.contentOrNull == recipe.digest) {
            "recipe digest changed"
        }
        val nextStepIndex = checkpoint["next_step_index"]?.jsonPrimitive?.intOrNull
            ?: error("missing next_step_index")
        require(nextStepIndex in recipe.steps.indices) { "next_step_index is out of range" }
        val pendingStepId = checkpoint["pending_step"]?.jsonPrimitive?.contentOrNull
            ?: error("missing pending_step")
        require(pendingStepId == recipe.steps[nextStepIndex].id) { "pending step changed" }
        val inputDigest = checkpoint["input_digest"]?.jsonPrimitive?.contentOrNull
            ?: error("missing input_digest")
        require(inputDigest == expectedInputDigest) { "recipe inputs changed" }
        val invocationId = checkpoint["invocation_id"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: error("missing invocation_id")
        val stepResults = checkpoint["step_results"]?.jsonObject.orEmpty()
            .mapValues { (_, value) -> value.jsonObject }
        val stepOutputs = checkpoint["step_outputs"]?.jsonObject.orEmpty()
        val failedSteps = checkpoint["failed_steps"]?.jsonArray.orEmpty().map { value ->
            value.jsonPrimitive.contentOrNull ?: error("invalid failed_steps entry")
        }
        val knownStepIds = recipe.steps.mapTo(linkedSetOf()) { it.id }
        require(stepResults.keys.all { it in knownStepIds }) { "unknown step result in checkpoint" }
        require(stepOutputs.keys.all { it in knownStepIds }) { "unknown step output in checkpoint" }
        require(failedSteps.all { it in knownStepIds }) { "unknown failed step in checkpoint" }
        val provenanceDigest = checkpoint["provenance_digest"]?.jsonPrimitive?.contentOrNull
            ?: error("missing provenance_digest")
        require(
            provenanceDigest == checkpointProvenanceDigest(
                recipe = recipe,
                nextStepIndex = nextStepIndex,
                pendingStepId = pendingStepId,
                inputDigest = inputDigest,
                stepResults = checkpoint["step_results"]?.jsonObject ?: JsonObject(emptyMap()),
                stepOutputs = checkpoint["step_outputs"]?.jsonObject ?: JsonObject(emptyMap()),
                failedSteps = checkpoint["failed_steps"]?.jsonArray ?: JsonArray(emptyList<JsonElement>()),
                invocationId = invocationId,
            )
        ) { "recipe checkpoint provenance changed" }
        return RecipeResumeCheckpoint(
            nextStepIndex = nextStepIndex,
            inputDigest = inputDigest,
            pendingStepId = pendingStepId,
            stepResults = stepResults,
            stepOutputs = stepOutputs,
            failedSteps = failedSteps,
            invocationId = invocationId,
            provenanceDigest = provenanceDigest,
        )
    }

    private fun checkpointProvenanceDigest(
        recipe: RecipeDefinition,
        nextStepIndex: Int,
        pendingStepId: String,
        inputDigest: String,
        stepResults: JsonObject,
        stepOutputs: JsonObject,
        failedSteps: JsonArray,
        invocationId: String,
    ): String = argsDigest(
        buildJsonObject {
            put("recipe", recipe.name)
            put("version", recipe.version)
            put("digest", recipe.digest)
            put("next_step_index", nextStepIndex)
            put("pending_step", pendingStepId)
            put("input_digest", inputDigest)
            put("invocation_id", invocationId)
            put("step_results", stepResults)
            put("step_outputs", stepOutputs)
            put("failed_steps", failedSteps)
        }.toString()
    )

    companion object {
        /** Injects an opaque checkpoint into the next top-level tool call. */
        fun resumeInput(inputs: JsonObject, checkpoint: JsonObject): String = buildJsonObject {
            inputs.forEach { (key, value) ->
                if (key != RECIPE_CHECKPOINT_INPUT_KEY && key != RECIPE_RESUME_APPROVED_INPUT_KEY) {
                    put(key, value)
                }
            }
            put(RECIPE_CHECKPOINT_INPUT_KEY, checkpoint)
        }.toString()

        private val INTERP_REGEX = Regex("""\{(\$(?:input|steps)\.[a-zA-Z0-9_.-]+)\}""")
    }

    private fun failedStep(status: String, error: String?): JsonObject = buildJsonObject {
        put("status", status)
        if (error != null) put("error", error)
    }

    private fun JsonObject.status(): String? =
        this["status"]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.isFailure(): Boolean =
        status() !in setOf("ok", "skipped", "waiting_user")

}
