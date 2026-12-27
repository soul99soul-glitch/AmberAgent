package app.amber.feature.recipe

import app.amber.ai.ui.UIMessagePart
import app.amber.feature.jscell.JsCellEngine
import app.amber.feature.jscell.QuickJsCellEngine
import app.amber.feature.runtime.ContentDigest
import app.amber.feature.runtime.TaintedRecipeTurn
import app.amber.feature.macgateway.DeviceToolContract
import app.amber.feature.plugin.redactPluginData
import app.amber.feature.tools.ToolRegistry
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

// No remote shell, relay, virtual-screen sessions or second device hops.
internal val DEVICE_BLOCK_LEAVES = with(DeviceToolContract) {
    setOf(TOOL_DEVICE_STATUS, TOOL_DEVICE_WAKE, TOOL_CLIPBOARD_READ, TOOL_CLIPBOARD_WRITE,
        TOOL_MEDIA_SEARCH, TOOL_MEDIA_LATEST, TOOL_MEDIA_READ)
}

internal fun String.isNamedBlock() = this == "block_call" || startsWith("recipe__") || startsWith("script__")

internal class BlockPath(val names: List<String>) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BlockPath>
}

/** Host-only grant. Never accept an approval flag from the block's JSON inputs. */
internal class DirectScriptApproval(private val tool: UIMessagePart.Tool) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DirectScriptApproval> {
        const val KEY = "script_approval_target"
        fun target(tool: UIMessagePart.Tool, digest: String) =
            ContentDigest.bind(digest, ContentDigest.sha256(tool.toolCallId + ":" + tool.input))
    }

    fun matches(name: String, digest: String) = tool.toolName == name &&
        tool.metadata?.get(KEY) == JsonPrimitive(target(tool, digest))
}

internal fun blockFailure(code: String) = buildJsonObject {
    put("ok", false)
    put("fatal", true)
    put("status", "failed")
    put("error_code", code)
}

internal fun JsonObject.stringField(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun blockFailureCode(output: JsonElement, device: Boolean = false): String? {
    val fields = output as? JsonObject ?: return if (device) "invalid_device_result" else null
    val state = fields.stringField("status")
    val error = fields["error"]
    val code = (error as? JsonObject)?.stringField("code") ?: fields.stringField("error_code")
        ?: fields.stringField("code") ?: fields.stringField("error")
    if (fields["may_have_applied"] == JsonPrimitive(true) || fields["running"] == JsonPrimitive(true) ||
        state in setOf("outcome_unknown", "pending", "unknown_after_action", "unknown", "running", "queued")
    ) return "outcome_unknown"
    if (listOf("fatal", "denied", "cancelled", "timed_out").any { fields[it] == JsonPrimitive(true) } ||
        fields["ok"] == JsonPrimitive(false) || fields["success"] == JsonPrimitive(false) ||
        error != null && error != JsonNull || fields["error_code"] != null && fields["error_code"] != JsonNull ||
        fields["exit_code"]?.let { (it as? JsonPrimitive)?.intOrNull != 0 } == true ||
        fields.stringField("state") in blocked || state in blocked || code in blocked ||
        code?.endsWith("_denied") == true || code?.endsWith("_forbidden") == true ||
        fields["exitCode"]?.let { (it as? JsonPrimitive)?.intOrNull != 0 } == true ||
        state == "partial" && fields["ok"] != JsonPrimitive(true) || fields.stringField("reason") in blocked || fields.stringField("message") in blocked
    ) return code?.takeIf { it in blocked } ?: state?.takeIf { it in blocked } ?: "tool_failed"
    if (device && state != "completed") return "invalid_device_result"
    if (fields["truncated"] == JsonPrimitive(true)) return "truncated"
    val result = fields["result"]
    if (state == "completed" && device && result !is JsonObject) return "invalid_device_result"
    return if (result is JsonObject) blockFailureCode(result) else null
}

private val blocked = setOf("expired", "stale", "input_pending", "ledger_failure", "denied", "permission_denied", "capability_denied", "approval_denied", "approval_required",
    "cancelled", "canceled", "timeout", "timed_out", "cycle_detected", "depth_exceeded", "pending_confirmation",
    "device_denied", "device_timeout", "device_tool_forbidden", "call_cancelled", "call_failed", "call_timeout",
    "egress_authorization_required", "ledger_failed", "forbidden", "unauthorized", "ledger_write_failed",
    "durability_failure", "unavailable", "disabled", "blocked", "policy_denied", "failed", "error", "not_sent",
    "approval_stale", "abandoned", "waiting_user", "device_locked", "unsupported", "outcome_unknown", "pending",
    "unknown_after_action", "unknown", "running", "queued", "approvedTargetChanged", "wake_failed",
    "invalid_device_result", "invalid_args", "script_failed", "shell_failed", "block_failed", "tool_failed")

/** One immutable catalog per invocation. A mailbox has no local chat context or dispatcher. */
internal class BlockCatalog(
    private val records: List<RecipeRecord>,
    private val primitives: ToolRegistry,
    private val context: RecipeRunContext?,
    private val jsEnabled: Boolean,
    private val engine: JsCellEngine = QuickJsCellEngine(),
    private val remoteLeaf: (suspend (String, JsonObject) -> JsonElement)? = null,
) {
    init { require((context == null) == (remoteLeaf != null)) }

    private val excluded = context?.excludedToolNames.orEmpty()
    val recipes = records.filterNot { !it.enabled || it.name.startsWith("script:") }.mapNotNull { record ->
        runCatching {
            val manifest = RecipeManifestParser.parse(record.manifestJson)
            require(record.name == manifest.name)
            manifest.toDefinition(record.manifestJson, primitives)
        }.getOrNull()?.takeUnless { it.toolId in excluded || "recipe__" + it.name in excluded }
    }
    val scripts = records.filter { it.name.startsWith("script:") && "script__" + it.name.removePrefix("script:") !in excluded }.mapNotNull { record ->
        runCatching { parseScript(record.manifestJson).also { require(record.name == "script:" + it.name) } }.getOrNull()
    }
    val remote get() = remoteLeaf != null
    private val runner = RecipeRunner()
    private val names = recipes.map { "recipe__" + it.name } + scripts.map { "script__" + it.name }
    private var tainted = false

    suspend fun call(name: String, supplied: JsonObject, direct: Boolean = false): JsonObject {
        val id = names.singleOrNull { it == name || it.substringAfter("__") == name }
            ?: return blockFailure("unavailable")
        val path = currentCoroutineContext()[BlockPath]?.names.orEmpty()
        if (id in path) return blockFailure("cycle_detected")
        if (path.size >= 4) return blockFailure("depth_exceeded")
        if (path.isNotEmpty() && !remote && (context?.runId == null || context.ledger == null)) return blockFailure("ledger_required")
        if (!direct && supplied.keys.any { it.startsWith("__amber_") }) return blockFailure("invalid_inputs")
        return try {
            withContext(BlockPath(path + id)) {
                val recipe = recipes.singleOrNull { id == "recipe__" + it.name }
                if (recipe != null) {
                    if (remote && !recipe.allowRemote) return@withContext blockFailure("denied")
                    val result = runner.runPlan(recipe, supplied, context, primitives, this@BlockCatalog)
                    if (!direct && result.stringField("status") == "waiting_user") blockFailure("approval_required") else result
                } else {
                    val script = scripts.single { id == "script__" + it.name }
                    if (remote && (!script.allow_remote || script.runtime != "js")) return@withContext blockFailure("denied")
                    if (!jsEnabled && script.runtime == "js") return@withContext blockFailure("disabled")
                    val approval = currentCoroutineContext()[DirectScriptApproval]
                    val directApproval = approval != null && path.isEmpty() && !remote
                    if (directApproval && !approval.matches(id, records.single { it.name == "script:" + script.name }.digest)) {
                        return@withContext blockFailure("approval_stale")
                    }
                    val approvedShell = directApproval && script.runtime == "shell" && !tainted &&
                        currentCoroutineContext()[TaintedRecipeTurn.Key] == null
                    runScript(script, supplied, engine) { tool, args ->
                        if (tool.isNamedBlock() || remote) invoke(tool, args)
                        else {
                            val local = requireNotNull(context)
                            val grant = approvedShell && tool == "terminal_execute" && args.stringField("runtime") == "builtin_alpine"
                            val (status, output) = runner.dispatchPrimitive(id, RecipeStep("script", tool), args, 0,
                                local, primitives, java.util.UUID.randomUUID().toString(), grant, null, tainted, 30)
                            observe(tool)
                            output ?: blockFailure(status.stringField("error")?.takeIf { it in blocked }
                                ?: status.stringField("status") ?: "tool_failed")
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            blockFailure("invalid_block")
        }
    }

    fun observe(tool: String) {
        tainted = tainted || app.amber.feature.runtime.TurnTaintPolicy.isUntrustedIngestionTool(tool)
    }

    val inheritedTaint get() = tainted

    suspend fun invoke(tool: String, args: JsonObject): JsonElement {
        currentCoroutineContext().ensureActive()
        if (tool in excluded) return blockFailure("denied")
        if (tool == "block_call") {
            val name = args.stringField("name") ?: return blockFailure("invalid_args")
            if (args.keys != setOf("name", "inputs")) return blockFailure("invalid_args")
            return call(name, args["inputs"] as? JsonObject ?: return blockFailure("invalid_args"))
        }
        if (tool.isNamedBlock()) return call(tool, args)
        if (tool !in DEVICE_BLOCK_LEAVES || remoteLeaf == null) return blockFailure("denied")
        return redactPluginData(remoteLeaf.invoke(tool, args))
    }
}
