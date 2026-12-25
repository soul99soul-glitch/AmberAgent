package app.amber.feature.recipe

import app.amber.feature.jscell.JsCellEngine
import app.amber.feature.jscell.JsCellLimits
import app.amber.feature.jscell.JsEvalOutcome
import app.amber.feature.jscell.QuickJsCellEngine
import app.amber.feature.plugin.redactPluginData
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class ScriptPackage(
    val schema: String, val name: String, val runtime: String, val source: String,
    val inputs: JsonObject = JsonObject(emptyMap()), val version: String? = null,
    val description: String? = null, val allow_remote: Boolean = false,
)

internal fun parseScript(text: String): ScriptPackage {
    require(text.length <= MAX_RECIPE_MANIFEST_CHARS)
    val script = Json.decodeFromString<ScriptPackage>(text)
    require(script.schema == "amber.script.v1" && RECIPE_NAME_REGEX.matches(script.name))
    require(script.source.isNotBlank() && script.runtime in setOf("js", "shell"))
    require(!script.allow_remote || script.runtime == "js")
    blockInputs(script.inputs)
    return script
}

// QuickJS is thread-confined and its native evaluate cannot be interrupted.
// Bound runaway workers and invalidate their host bridge immediately on cancellation.
private val workers = ThreadPoolExecutor(0, 16, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
    Thread(task, "amber-block").apply { isDaemon = true }
}
private val slots = Semaphore(4)

internal suspend fun runScript(
    script: ScriptPackage, args: JsonObject, engine: JsCellEngine = QuickJsCellEngine(),
    invoke: suspend (String, JsonObject) -> JsonElement,
): JsonObject {
    val inputs = normalizeBlockInputs(blockInputs(script.inputs), args)
    return withTimeoutOrNull(30_000) {
        if (script.runtime == "shell") {
            val quoted = inputs.toString().replace("'", "'\\''")
            val value = invoke("terminal_execute", buildJsonObject {
                put("runtime", "builtin_alpine")
                put("command", "export AMBER_INPUTS='$quoted'\n" + script.source)
                put("timeout_ms", 29_000)
            })
            val output = (value as? JsonObject)?.stringField("output")
            if (value is JsonObject && value["fatal"] == JsonPrimitive(true)) return@withTimeoutOrNull value
            if (output == null || value["exit_code"] != JsonPrimitive(0) || blockFailureCode(value) != null) {
                return@withTimeoutOrNull blockFailure("shell_failed")
            }
            scriptResult(output, emptyList())
        } else {
            val parent = currentCoroutineContext().minusKey(ContinuationInterceptor)
            val root = (parent[BlockPath]?.names?.size ?: 0) <= 1
            if (root && !slots.tryAcquire()) return@withTimeoutOrNull blockFailure("busy")
            try {
                suspendCancellableCoroutine { continuation ->
                    workers.execute {
                        if (!continuation.isActive) return@execute
                        val logs = mutableListOf<String>()
                        var stopped: JsonObject? = null
                        val result = try {
                            engine.createSession(JsCellLimits(), { line ->
                                if (logs.size < 32) logs.add(line.take(512))
                            }) { tool, raw ->
                                if (!continuation.isActive || stopped != null) {
                                    (stopped ?: blockFailure("cancelled")).toString()
                                } else {
                                    val fields = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                                    if (fields == null) {
                                        stopped = blockFailure("invalid_args")
                                        return@createSession stopped.toString()
                                    }
                                    val value = try {
                                        runBlocking(parent) { invoke(tool, fields) }
                                    } catch (_: Exception) { blockFailure("tool_failed") }
                                    blockFailureCode(value)?.let { stopped = blockFailure(it) }
                                    (stopped ?: value).toString()
                                }
                            }.use { session ->
                                val literal = JsonPrimitive(inputs.toString())
                                val code = """
                                    JSON.stringify((function(inputs,amber){
                                    ${script.source}
                                    })(JSON.parse($literal),{call:(n,a)=>JSON.parse(js_call_tool(n,JSON.stringify(a==null?{}:a)))}))
                                """.trimIndent()
                                when (val evaluated = session.evaluate(code)) {
                                    is JsEvalOutcome.Completed -> stopped ?: scriptResult(evaluated.result, logs)
                                    is JsEvalOutcome.Failed -> stopped ?: blockFailure("script_failed")
                                }
                            }
                        } catch (_: Exception) {
                            blockFailure("script_failed")
                        } catch (_: LinkageError) {
                            blockFailure("unavailable")
                        }
                        continuation.resume(result)
                    }
                }
            } catch (_: RejectedExecutionException) {
                blockFailure("busy")
            } finally {
                if (root) slots.release()
            }
        }
    } ?: blockFailure("timeout")
}

private fun scriptResult(output: String, logs: List<String>): JsonObject {
    if (output.length > 32_000) return blockFailure("output_too_large")
    val value = runCatching { Json.parseToJsonElement(output) }.getOrElse { JsonPrimitive(output) }
    blockFailureCode(value)?.let { return blockFailure(it) }
    return redactPluginData(buildJsonObject {
        put("ok", true)
        put("result", value)
        put("logs", JsonArray(logs.map(::JsonPrimitive)))
    }).jsonObject
}
