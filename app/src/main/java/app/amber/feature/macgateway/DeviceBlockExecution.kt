package app.amber.feature.macgateway

import app.amber.feature.recipe.*
import app.amber.feature.tools.ToolRegistry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

private val blockName = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")

// A sender always replaces model-supplied depth. Only an authenticated mailbox supplies a parent depth.
internal fun blockArguments(args: JsonObject, hostDepth: Int? = null): JsonObject? {
    if (args.keys.any { it !in setOf("name", "inputs", "depth") }) return null
    if (!blockName.matches(args.stringField("name") ?: return null) || args["inputs"] !is JsonObject) return null
    val depth = hostDepth ?: if ("depth" !in args) 1 else
        (args["depth"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
    if (depth !in 1..4) return null
    return JsonObject(args + ("depth" to JsonPrimitive(depth)))
}

internal fun blockSpec() = DeviceToolSpec(
    name = DeviceToolContract.TOOL_BLOCK_RUN,
    description = "运行已在本机授权跨端的 recipe__ 或 script__，仅传名称和输入",
    parameters = Json.parseToJsonElement("""{"type":"object","properties":{"name":{"type":"string"},"inputs":{"type":"object"},"depth":{"type":"integer","minimum":1,"maximum":4}},"required":["name","inputs"],"additionalProperties":false}""").jsonObject,
)

internal suspend fun AndroidDeviceToolExecutor.executeBlock(
    item: DeviceCallPollItem,
    records: suspend () -> List<RecipeRecord>,
    jsEnabled: suspend () -> Boolean,
    allowed: () -> Boolean,
): DeviceToolExecutionOutcome {
    fun denied(reason: String) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_DENIED, blockFailure(reason))
    if (!allowed()) return denied("denied")
    if (item.requesterDeviceId.isNullOrBlank() || item.callId.isBlank()) return denied("missing_requester")
    val args = blockArguments(item.args) ?: return denied("invalid_args")
    val depth = args.getValue("depth").jsonPrimitive.int
    val used = mutableSetOf<String>()
    val catalog = BlockCatalog(records(), ToolRegistry.from(emptyList()), null, jsEnabled()) { name, input ->
        currentCoroutineContext().ensureActive()
        if (!allowed()) return@BlockCatalog blockFailure("denied")
        used += name
        // Keep the original requester, call identity and deadline. No relay or local-chat authority.
        val leaf = execute(item.copy(tool = name, args = input))
        val result = leaf.result as? JsonObject
        when {
            leaf.status != DeviceToolContract.STATUS_OK -> blockFailure(leaf.status)
            result == null -> blockFailure("invalid_result")
            name == DeviceToolContract.TOOL_DEVICE_WAKE && (result["woken"] != JsonPrimitive(true) ||
                result["unlocked"] == JsonPrimitive(false)) -> blockFailure("wake_failed")
            else -> result
        }
    }
    val result = withContext(BlockPath(List(depth - 1) { "remote" })) {
        catalog.call(args.getValue("name").jsonPrimitive.content, args.getValue("inputs").jsonObject)
    }
    if (!allowed() || used.any { recheckConsent(item.copy(tool = it), DeviceCallResultRequest("ok")).status != "ok" }) {
        return denied("denied")
    }
    if (result["ok"] != JsonPrimitive(true) || blockFailureCode(result) != null) {
        val reason = result.stringField("error_code") ?: result["steps"]?.jsonObject?.values
            ?.firstNotNullOfOrNull { (it as? JsonObject)?.stringField("error") } ?: "block_failed"
        return if (reason in setOf("denied", "unavailable", "disabled", "approval_required")) denied(reason)
        else DeviceToolExecutionOutcome(DeviceToolContract.STATUS_ERROR, blockFailure(reason))
    }
    // A private intermediate must never be exported by the runner's local diagnostic trace.
    val reply = if ("outputs" in result) buildJsonObject {
        put("ok", true)
        put("outputs", result.getValue("outputs"))
        put("status", "completed")
        val steps = result.getValue("steps").jsonObject
        val skipped = steps.filterValues { it.jsonObject.stringField("status") == "skipped" }.keys
        put("steps", JsonArray((steps.keys - skipped).map(::JsonPrimitive)))
        if (skipped.isNotEmpty()) {
            put("skipped", JsonArray(skipped.map(::JsonPrimitive)))
            put("errors", JsonObject(emptyMap()))
        }
    } else result
    if (reply.toString().toByteArray().size > DeviceToolContract.SAFE_RESULT_PAYLOAD_BYTES - 128) {
        return DeviceToolExecutionOutcome(DeviceToolContract.STATUS_ERROR, blockFailure("output_too_large"))
    }
    return DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, reply)
}
