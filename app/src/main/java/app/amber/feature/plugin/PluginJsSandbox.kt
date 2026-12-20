package app.amber.feature.plugin

import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.JSObject
import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSException
import com.whl.quickjs.wrapper.QuickJSObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host bindings passed into one JS plugin invocation.
 * Every callback is synchronous (blocking on the dedicated JS worker thread) and respects [isAborted].
 */
data class PluginJsHostBridge(
    val hostToolNames: List<String>,
    val callHostTool: (toolName: String, argsJson: String) -> String,
    val kvStore: PluginKVStore,
    val httpFetch: (url: String, optionsJson: String) -> String,
    val catalogJson: () -> String,
    val pluginsJson: () -> String,
    val executionHistoryJson: (scope: String?, limit: Int?) -> String,
    val metricsJson: (scope: String?, sinceMs: Long?) -> String,
    val eventsJson: (limit: Int?, kind: String?, sinceMs: Long?) -> String,
    val isAborted: () -> Boolean,
    val eventContext: JsonObject? = null,
    val readHistory: ((String, String) -> String)? = null,
)

sealed class PluginJsEvalOutcome {
    data class Success(val resultJson: String, val logs: List<String>) : PluginJsEvalOutcome()
    data class Failure(val message: String) : PluginJsEvalOutcome()
    data class TimedOut(val timeoutMs: Int) : PluginJsEvalOutcome()
}

interface PluginJsEngine {
    fun evaluate(
        scriptBody: String,
        inputJson: String,
        timeoutMs: Int,
        maxOutputChars: Int,
        bridge: PluginJsHostBridge,
    ): PluginJsEvalOutcome
}

/**
 * QuickJS-backed plugin sandbox engine (Android production runtime).
 *
 * Exposes strictly:
 * - `input`: parsed JSON input object
 * - `console.{log,info,warn,error}`: captured to bounded logs
 * - `tools.<name>(args)`: declared `host_tools` only
 * - `storage.{get,set,delete,keys}`: plugin-scoped 1 MiB KV store
 * - `http.fetch(url, options?)`: HTTPS domain-whitelisted fetcher
 * - `host.{catalog,plugins,executionHistory,metrics,events}`: deep-frozen read-only observability SDK
 *
 * Removes `eval` and `Function`; no `require`, no filesystem, no DOM.
 */
class QuickJsPluginEngine : PluginJsEngine {
    override fun evaluate(
        scriptBody: String,
        inputJson: String,
        timeoutMs: Int,
        maxOutputChars: Int,
        bridge: PluginJsHostBridge,
    ): PluginJsEvalOutcome {
        val aborted = AtomicBoolean(false)
        val effectiveBridge = bridge.copy(isAborted = { aborted.get() || bridge.isAborted() })
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "amber-plugin-js").apply { isDaemon = true }
        }
        val future = executor.submit<PluginJsEvalOutcome> {
            runOnWorkerThread(scriptBody, inputJson, maxOutputChars, effectiveBridge)
        }
        return try {
            future.get(timeoutMs.toLong().coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            aborted.set(true)
            future.cancel(true)
            PluginJsEvalOutcome.TimedOut(timeoutMs)
        } catch (err: InterruptedException) {
            aborted.set(true)
            future.cancel(true)
            throw err
        } catch (err: Throwable) {
            aborted.set(true)
            PluginJsEvalOutcome.Failure(err.cause?.message ?: err.message ?: "插件脚本执行失败")
        } finally {
            executor.shutdownNow()
        }
    }

    private fun runOnWorkerThread(
        scriptBody: String,
        inputJson: String,
        maxOutputChars: Int,
        bridge: PluginJsHostBridge,
    ): PluginJsEvalOutcome {
        val logs = mutableListOf<String>()
        var logChars = 0
        fun appendLog(prefix: String, raw: String?) {
            if (logs.size >= MAX_LOG_ENTRIES || logChars >= maxOutputChars) return
            val entry = "[$prefix] ${raw.orEmpty()}".take((maxOutputChars - logChars).coerceAtLeast(0))
            if (entry.isNotEmpty()) {
                logs += entry
                logChars += entry.length
            }
        }

        val context = QuickJSContext.create()
        return try {
            context.setMemoryLimit(MEMORY_LIMIT_BYTES)
            context.setMaxStackSize(MAX_STACK_BYTES)
            context.setConsole(object : QuickJSContext.Console {
                override fun log(info: String?) = appendLog("LOG", info)
                override fun info(info: String?) = appendLog("INFO", info)
                override fun warn(info: String?) = appendLog("WARN", info)
                override fun error(info: String?) = appendLog("ERROR", info)
            })

            val global = context.globalObject
            installNativeBridges(global, bridge)
            context.evaluate(buildBootstrapJs(bridge.hostToolNames, bridge.eventContext))

            val wrappedScript = buildWrappedScript(scriptBody, inputJson, bridge.eventContext != null)
            val evaluated = context.evaluate(wrappedScript)
            val resultJson = when (evaluated) {
                null -> "null"
                is QuickJSObject -> evaluated.stringify()
                is String -> evaluated
                else -> evaluated.toString()
            }
            PluginJsEvalOutcome.Success(resultJson = resultJson, logs = logs.toList())
        } catch (err: QuickJSException) {
            PluginJsEvalOutcome.Failure(err.message ?: err.toString())
        } catch (err: Throwable) {
            PluginJsEvalOutcome.Failure(err.message ?: err.toString())
        } finally {
            runCatching { context.close() }
        }
    }

    private fun installNativeBridges(global: JSObject, bridge: PluginJsHostBridge) {
        global.setProperty(
            "__amberPluginCallTool",
            JSCallFunction { args ->
                if (bridge.isAborted()) return@JSCallFunction errorEnvelope("plugin execution timed out or cancelled")
                val name = args.getOrNull(0)?.toString().orEmpty()
                val argsJson = args.getOrNull(1)?.toString() ?: "{}"
                bridge.callHostTool(name, argsJson)
            },
        )
        global.setProperty(
            "__amberKVGet",
            JSCallFunction { args ->
                val key = args.getOrNull(0)?.toString().orEmpty()
                bridge.kvStore.get(key)
            },
        )
        global.setProperty(
            "__amberKVSet",
            JSCallFunction { args ->
                if (bridge.isAborted()) return@JSCallFunction "storage unavailable"
                val key = args.getOrNull(0)?.toString().orEmpty()
                val valueJson = args.getOrNull(1)?.toString().orEmpty()
                bridge.kvStore.set(key, valueJson)
            },
        )
        global.setProperty(
            "__amberKVDelete",
            JSCallFunction { args ->
                if (bridge.isAborted()) return@JSCallFunction false
                val key = args.getOrNull(0)?.toString().orEmpty()
                bridge.kvStore.delete(key)
            },
        )
        global.setProperty(
            "__amberKVKeys",
            JSCallFunction {
                buildJsonArray { bridge.kvStore.keys().forEach { add(JsonPrimitive(it)) } }.toString()
            },
        )
        global.setProperty(
            "__amberHttpFetch",
            JSCallFunction { args ->
                if (bridge.isAborted()) return@JSCallFunction errorEnvelope("http.fetch unavailable after timeout/cancel")
                val url = args.getOrNull(0)?.toString().orEmpty()
                val optionsJson = args.getOrNull(1)?.toString() ?: "{}"
                bridge.httpFetch(url, optionsJson)
            },
        )
        bridge.readHistory?.let { read ->
            global.setProperty("__amberHistory", JSCallFunction { args ->
                if (bridge.isAborted()) return@JSCallFunction errorEnvelope("history unavailable")
                read(args.getOrNull(0)?.toString().orEmpty(), args.getOrNull(1)?.toString() ?: "{}")
            })
        }
        global.setProperty(
            "__amberHostCatalog",
            JSCallFunction { bridge.catalogJson() },
        )
        global.setProperty(
            "__amberHostPlugins",
            JSCallFunction { bridge.pluginsJson() },
        )
        global.setProperty(
            "__amberHostExecutionHistory",
            JSCallFunction { args ->
                val opts = parseOptionsObject(args.getOrNull(0)?.toString())
                val scope = (opts["scope"] as? JsonPrimitive)?.contentOrNull
                val limit = (opts["limit"] as? JsonPrimitive)?.intOrNull
                bridge.executionHistoryJson(scope, limit)
            },
        )
        global.setProperty(
            "__amberHostMetrics",
            JSCallFunction { args ->
                val opts = parseOptionsObject(args.getOrNull(0)?.toString())
                val scope = (opts["scope"] as? JsonPrimitive)?.contentOrNull
                val sinceMs = (opts["sinceMs"] as? JsonPrimitive)?.longOrNull
                bridge.metricsJson(scope, sinceMs)
            },
        )
        global.setProperty(
            "__amberHostEvents",
            JSCallFunction { args ->
                val opts = parseOptionsObject(args.getOrNull(0)?.toString())
                val limit = (opts["limit"] as? JsonPrimitive)?.intOrNull
                val kind = (opts["kind"] as? JsonPrimitive)?.contentOrNull
                val sinceMs = (opts["sinceMs"] as? JsonPrimitive)?.longOrNull
                bridge.eventsJson(limit, kind, sinceMs)
            },
        )
    }

    companion object {
        private const val MEMORY_LIMIT_BYTES = 16 * 1024 * 1024
        private const val MAX_STACK_BYTES = 512 * 1024
        private const val MAX_LOG_ENTRIES = 256

        private fun parseOptionsObject(raw: String?): JsonObject {
            if (raw.isNullOrBlank()) return JsonObject(emptyMap())
            return runCatching { PluginJsonCodec.parseToJsonElement(raw) as? JsonObject }
                .getOrNull() ?: JsonObject(emptyMap())
        }

        private fun errorEnvelope(message: String): String =
            buildJsonObject { put("__error", message) }.toString()

        internal fun buildBootstrapJs(hostToolNames: List<String>, eventContext: JsonObject? = null): String {
            val whitelistLiteral = buildJsonArray { hostToolNames.forEach { add(JsonPrimitive(it)) } }.toString()
            return """
            (function () {
              const stringify = JSON.stringify;
              const parse = JSON.parse;
              const deepFreeze = function (value) {
                if (value !== null && typeof value === 'object') {
                  Object.keys(value).forEach(function (k) { deepFreeze(value[k]); });
                  Object.freeze(value);
                }
                return value;
              };

              // Declared host tools
              const callToolNative = globalThis.__amberPluginCallTool;
              const whitelist = $whitelistLiteral;
              const toolsObj = {};
              for (let i = 0; i < whitelist.length; i++) {
                const name = whitelist[i];
                toolsObj[name] = function (args) {
                  const raw = callToolNative(name, stringify(args === undefined ? {} : args));
                  let parsed;
                  try { parsed = parse(raw); } catch (e) { return raw; }
                  if (parsed && typeof parsed === 'object' && typeof parsed.__error === 'string') {
                    throw new Error(parsed.__error);
                  }
                  return parsed;
                };
              }
              Object.defineProperty(globalThis, 'tools', {
                value: Object.freeze(toolsObj),
                writable: false,
                configurable: false,
                enumerable: true
              });

              // Plugin-scoped KV storage (max 1 MiB)
              const kvGet = globalThis.__amberKVGet;
              const kvSet = globalThis.__amberKVSet;
              const kvDelete = globalThis.__amberKVDelete;
              const kvKeys = globalThis.__amberKVKeys;
              Object.defineProperty(globalThis, 'storage', {
                value: Object.freeze({
                  get: function (key) {
                    if (typeof key !== 'string' || !key) { return null; }
                    const raw = kvGet(key);
                    if (raw === null || raw === undefined) { return null; }
                    try { return parse(raw); } catch (e) { return null; }
                  },
                  set: function (key, value) {
                    if (typeof key !== 'string' || !key) { throw new Error('storage.set: key must be a non-empty string'); }
                    const encoded = stringify(value);
                    if (typeof encoded !== 'string') { throw new Error('storage.set: value must be JSON-serializable'); }
                    const err = kvSet(key, encoded);
                    if (err) { throw new Error('storage.set: ' + err); }
                  },
                  delete: function (key) {
                    if (typeof key !== 'string' || !key) { return false; }
                    return Boolean(kvDelete(key));
                  },
                  keys: function () {
                    try { return parse(kvKeys()) || []; } catch (e) { return []; }
                  }
                }),
                writable: false,
                configurable: false,
                enumerable: true
              });

              // Domain-whitelisted HTTPS http.fetch
              const nativeFetch = globalThis.__amberHttpFetch;
              Object.defineProperty(globalThis, 'http', {
                value: Object.freeze({
                  fetch: function (url, options) {
                    if (typeof url !== 'string' || !url.trim()) {
                      throw new Error('http.fetch: url must be a non-empty string');
                    }
                    const optsJson = stringify(options && typeof options === 'object' ? options : {});
                    const raw = nativeFetch(url, optsJson);
                    const parsed = parse(raw);
                    if (parsed && typeof parsed.__error === 'string') {
                      throw new Error(parsed.__error);
                    }
                    return parsed;
                  }
                }),
                writable: false,
                configurable: false,
                enumerable: true
              });

              // Deep-frozen read-only self-observability SDK: host.*
              const nativeHistoryRead = globalThis.__amberHistory;
              const history = {};
              if (nativeHistoryRead) {
                for (const method of ['list_days', 'read_range', 'delta', 'search']) {
                  history[method] = function(options) {
                    const result = parse(nativeHistoryRead(method, stringify(options || {})));
                    if (result.__error) throw new Error(result.__error);
                    return deepFreeze(result);
                  };
                }
              }
              const nativeCatalog = globalThis.__amberHostCatalog;
              const nativePlugins = globalThis.__amberHostPlugins;
              const nativeHistory = globalThis.__amberHostExecutionHistory;
              const nativeMetrics = globalThis.__amberHostMetrics;
              const nativeEvents = globalThis.__amberHostEvents;
              const parseFrozen = function (raw, fallback) {
                try { return deepFreeze(parse(raw)); } catch (e) { return deepFreeze(fallback); }
              };
              const event = parseFrozen(${JsonPrimitive(eventContext.toString())}, null);
              Object.defineProperty(globalThis, 'host', {
                value: Object.freeze({
                  history: nativeHistoryRead ? Object.freeze(history) : undefined,
                  eventContext: function () { return event; },
                  catalog: function () { return parseFrozen(nativeCatalog(), []); },
                  plugins: function () { return parseFrozen(nativePlugins(), []); },
                  executionHistory: function (options) {
                    const optsJson = stringify(options && typeof options === 'object' ? options : {});
                    return parseFrozen(nativeHistory(optsJson), []);
                  },
                  metrics: function (options) {
                    const optsJson = stringify(options && typeof options === 'object' ? options : {});
                    return parseFrozen(nativeMetrics(optsJson), {});
                  },
                  events: function (options) {
                    const optsJson = stringify(options && typeof options === 'object' ? options : {});
                    return parseFrozen(nativeEvents(optsJson), []);
                  }
                }),
                writable: false,
                configurable: false,
                enumerable: true
              });

              delete globalThis.__amberPluginCallTool;
              delete globalThis.__amberKVGet;
              delete globalThis.__amberKVSet;
              delete globalThis.__amberKVDelete;
              delete globalThis.__amberKVKeys;
              delete globalThis.__amberHttpFetch;
              delete globalThis.__amberHistory;
              delete globalThis.__amberHostCatalog;
              delete globalThis.__amberHostPlugins;
              delete globalThis.__amberHostExecutionHistory;
              delete globalThis.__amberHostMetrics;
              delete globalThis.__amberHostEvents;

              // Sandbox hardening: disable dynamic code generation
              for (const fn of [function(){}, async function(){}, function*(){}, async function*(){}]) {
                Object.defineProperty(Object.getPrototypeOf(fn), 'constructor', {
                  value: undefined, writable: false, configurable: false
                });
              }
              globalThis.eval = undefined;
              globalThis.Function = undefined;
            })();
            """.trimIndent()
        }

        internal fun buildWrappedScript(scriptBody: String, inputJson: String, event: Boolean = false): String {
            val encodedInputLiteral = PluginJsonCodec.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(inputJson))
            return """
            (function () {
              'use strict';
              const input = JSON.parse($encodedInputLiteral);
              const out = (function (input${if (event) ", context" else ""}) {
            $scriptBody
              })(input${if (event) ", host.eventContext()" else ""});
              if (out === undefined) return 'null';
              const serialized = JSON.stringify(out);
              if (serialized === undefined) {
                throw new Error('插件脚本返回值必须可 JSON 序列化。');
              }
              return serialized;
            })()
            """.trimIndent()
        }
    }
}

/**
 * Helper to format the host-wrapped JS plugin output `{ ok, result, logs }` and enforce `output_schema`.
 */
object PluginOutputFormatter {
    fun formatSuccess(
        tool: PluginResolvedTool,
        rawResultJson: String,
        logs: List<String>,
    ): JsonObject {
        val parsed: JsonElement = runCatching { PluginJsonCodec.parseToJsonElement(rawResultJson) }
            .getOrElse { err ->
                return formatFailure(tool.qualifiedName, "插件脚本返回值不是合法 JSON：${err.message}")
            }
        val schemaIssues = tool.outputSchema.validateValue(parsed)
        if (schemaIssues.isNotEmpty()) {
            return formatFailure(
                tool.qualifiedName,
                "插件返回值不符合 output_schema：${schemaIssues.joinToString("；")}",
            )
        }
        return buildJsonObject {
            put("ok", true)
            put("result", parsed)
            put("logs", buildJsonArray { logs.forEach { add(JsonPrimitive(it)) } })
        }
    }

    fun formatFailure(
        toolName: String,
        reason: String,
        status: String = "failed",
    ): JsonObject = buildJsonObject {
        put("ok", false)
        put("tool", toolName)
        put("status", status)
        put("error", reason)
    }

    fun capOutputText(payload: JsonObject, maxChars: Int): String {
        val raw = payload.toString()
        val limit = maxChars.coerceAtLeast(256)
        if (raw.length <= limit) return raw
        // Never send a partial JSON token as a successful result.
        return buildJsonObject {
            put("ok", false)
            put("status", "failed")
            put("code", "output_too_large")
            put("max_output_chars", limit)
        }.toString()
    }
}
