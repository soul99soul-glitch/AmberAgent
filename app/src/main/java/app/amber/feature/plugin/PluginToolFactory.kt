package app.amber.feature.plugin

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.tools.effectClass
import app.amber.feature.workspace.WorkspacePaths
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.workspace.WorkspaceManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Source loader bridging Android's SAF-backed [WorkspaceManager] (and local paths when given
 * directly in tests or local mirrors) into [PluginFileStore].
 */
interface PluginSourceLoader {
    suspend fun loadDirectory(workspaceDirectory: String): Map<String, ByteArray>
    suspend fun loadArchive(archivePath: String): ByteArray
}

class AndroidPluginSourceLoader(
    private val workspaceManager: WorkspaceManager?,
    private val store: PluginFileStore,
) : PluginSourceLoader {
    override suspend fun loadDirectory(workspaceDirectory: String): Map<String, ByteArray> {
        val localDir = File(workspaceDirectory)
        if (workspaceManager == null && localDir.isAbsolute && localDir.exists() && localDir.isDirectory) {
            return store.readPackageFilesFromDirectory(localDir)
        }
        val wm = workspaceManager
            ?: throw PluginFileStoreException("missing", "未配置 Workspace，无法读取目录：$workspaceDirectory")
        val relativeRoot = WorkspacePaths.normalize(workspaceDirectory)
        val files = linkedMapOf<String, ByteArray>()
        var totalBytes = 0

        suspend fun walk(dirRel: String, packagePrefix: String) {
            val entries = wm.list(dirRel).sortedBy { it.name }
            for (entry in entries) {
                val entryRel = if (dirRel == "." || dirRel.isEmpty()) entry.name else "$dirRel/${entry.name}"
                val pkgPath = if (packagePrefix.isEmpty()) entry.name else "$packagePrefix/${entry.name}"
                if (entry.directory) {
                    walk(entryRel, pkgPath)
                } else {
                    if (!PluginNames.isCanonicalPackagePath(pkgPath) || !PluginNames.isAllowedPackagePath(pkgPath)) {
                        throw PluginFileStoreException("invalid_path", "插件路径不安全或不受支持：$pkgPath。")
                    }
                    if (files.size >= PluginLimits.MAX_FILES) {
                        throw PluginFileStoreException("file_budget_exceeded", "插件包超过最大文件数上限。")
                    }
                    val bytes = wm.readBytesCapped(entryRel, PluginLimits.MAX_FILE_BYTES + 1)
                    if (bytes.size > PluginLimits.MAX_FILE_BYTES) {
                        throw PluginFileStoreException("file_budget_exceeded", "文件超过单文件大小上限：$pkgPath。")
                    }
                    totalBytes += bytes.size
                    if (totalBytes > PluginLimits.MAX_PACKAGE_BYTES) {
                        throw PluginFileStoreException("file_budget_exceeded", "插件包超过总大小上限。")
                    }
                    files[pkgPath] = bytes
                }
            }
        }

        walk(relativeRoot, "")
        return files
    }

    override suspend fun loadArchive(archivePath: String): ByteArray {
        val localFile = File(archivePath)
        if (workspaceManager == null && localFile.isAbsolute && localFile.exists() && localFile.isFile) {
            require(localFile.length() <= PluginLimits.MAX_PACKAGE_BYTES && !java.nio.file.Files.isSymbolicLink(localFile.toPath()))
            val bytes = localFile.readBytes()
            if (bytes.size > PluginLimits.MAX_PACKAGE_BYTES) {
                throw PluginFileStoreException("file_budget_exceeded", "插件归档超过总大小上限。")
            }
            return bytes
        }
        val wm = workspaceManager
            ?: throw PluginFileStoreException("missing", "未配置 Workspace，无法读取归档：$archivePath")
        val relativePath = WorkspacePaths.normalize(archivePath)
        val bytes = wm.readBytesCapped(relativePath, PluginLimits.MAX_PACKAGE_BYTES + 1)
        if (bytes.size > PluginLimits.MAX_PACKAGE_BYTES) {
            throw PluginFileStoreException("file_budget_exceeded", "插件归档超过总大小上限。")
        }
        return bytes
    }
}

/** Supplied by the active dispatcher, never by script arguments or an installed plugin. */
internal class PluginInvocation(
    val runId: String?,
    val dryRun: Boolean,
    val allowedDomains: List<String>?,
    val dispatch: suspend (UIMessagePart.Tool, Tool) -> UIMessagePart.Tool?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PluginInvocation>
}

/**
 * Builds plugin management tools (`plugins_list`, `plugin_sdk`, `plugin_validate`,
 * `plugin_read`, `plugin_trigger_control`, `plugin_test`, `plugin_import`, `plugin_enable`, `plugin_disable`, `plugin_delete`)
 * plus one dynamic `plugin__<id>__<tool>` [Tool] per enabled plugin tool (§1-§3).
 */
class PluginToolFactory(
    private val store: PluginFileStore,
    private val observabilityStore: PluginObservabilityStore,
    private val sourceLoader: PluginSourceLoader,
    private val httpFetcher: PluginHttpFetcher = PluginHttpFetcher(),
    private val jsEngine: PluginJsEngine = QuickJsPluginEngine(),
    private val events: PluginEventRuntime = PluginEventRuntime(store, observabilityStore, jsEngine, httpFetcher,
        deliver = { _, _ -> error("Plugin wake delivery unavailable") }),
) {
    fun createManagementTools(
        runId: String?,
        catalogProvider: (() -> ToolRegistry)? = null,
        primitivesProvider: () -> ToolRegistry,
    ): List<Tool> = listOf(
        pluginsListTool(),
        pluginSdkTool(),
        events.readTool(),
        events.controlTool(),
        pluginValidateTool(),
        pluginTestTool(runId, catalogProvider, primitivesProvider),
        pluginImportTool(),
        pluginEnableTool(enable = true),
        pluginEnableTool(enable = false),
        pluginDeleteTool(),
    )

    fun createDynamicPluginTools(
        runId: String?,
        catalogProvider: (() -> ToolRegistry)? = null,
        primitivesProvider: () -> ToolRegistry,
    ): List<Tool> {
        val enabledPlugins = store.listEnabled()
        return enabledPlugins.flatMap { installed ->
            installed.pkg.tools.map { resolved ->
                buildDynamicPluginTool(
                    pkg = installed.pkg,
                    resolved = resolved,
                    runId = runId,
                    catalogProvider = catalogProvider,
                    primitivesProvider = primitivesProvider,
                )
            }
        }
    }

    internal fun recordBackgroundDenial(pkg: PluginPackage) {
        observabilityStore.recordEvent("plugin", pkg.manifest.id, "denied", "background_approval")
    }

    internal fun subagentTools(pkg: PluginPackage, spec: PluginSubagentSpec): List<Tool> = buildList {
        store.requireEnabled(pkg)
        val allowed = spec.authorized(store.canReadHistory(pkg)).allowedTools.orEmpty()
        val historyRead = "history_read" in allowed
        if (historyRead) addAll(events.conversations?.tools(pkg).orEmpty())
        if ("plugin_self" in allowed) {
            for (resolved in pkg.tools) {
                val tool = buildDynamicPluginTool(pkg, resolved, null,
                    primitivesProvider = { ToolRegistry.from(emptyList()) }, historyRead = historyRead)
                if (tool.needsApproval || tool.mandatoryApproval) recordBackgroundDenial(pkg) else add(tool)
            }
        }
    }

    private fun buildDynamicPluginTool(
        pkg: PluginPackage,
        resolved: PluginResolvedTool,
        runId: String?,
        catalogProvider: (() -> ToolRegistry)? = null,
        primitivesProvider: () -> ToolRegistry,
        historyRead: Boolean = true,
    ): Tool {
        val jsHandler = resolved.handler as PluginToolHandler.JavaScript
        val hasNetwork = pkg.manifest.capabilities.networkDomains.isNotEmpty()
        val hasHostTools = jsHandler.hostTools.isNotEmpty()
        val requiresApproval = hasNetwork || hasHostTools
        return Tool(
            name = resolved.qualifiedName,
            description = "${resolved.description} (plugin=${pkg.manifest.id} v${pkg.manifest.version})",
            parameters = { resolved.inputSchema.toInputSchemaObj() },
            needsApproval = requiresApproval,
            allowsAutoApproval = !hasNetwork,
            mandatoryApproval = hasNetwork,
            execute = { input ->
                store.requireEnabled(pkg)
                val obj = input as? JsonObject ?: error("插件输入必须是 JSON 对象。")
                val outputText = executePluginTool(
                    pkg = pkg,
                    resolved = resolved,
                    arguments = obj,
                    runId = runId,
                    catalogProvider = catalogProvider,
                    primitivesProvider = primitivesProvider,
                    kvStore = store.kvStoreFor(pkg.manifest.id),
                    historyRead = historyRead,
                )
                listOf(UIMessagePart.Text(outputText))
            },
        )
    }

    internal suspend fun executePluginTool(
        pkg: PluginPackage,
        resolved: PluginResolvedTool,
        arguments: JsonObject,
        runId: String?,
        catalogProvider: (() -> ToolRegistry)? = null,
        primitivesProvider: () -> ToolRegistry,
        kvStore: PluginKVStore,
        historyRead: Boolean = true,
    ): String {
        val inputIssues = resolved.inputSchema.validateValue(arguments)
        if (inputIssues.isNotEmpty()) {
            return PluginOutputFormatter.formatFailure(
                toolName = resolved.qualifiedName,
                reason = "插件输入不符合 input_schema：${inputIssues.joinToString("；")}",
            ).toString()
        }
        val jsHandler = resolved.handler as PluginToolHandler.JavaScript
        val caller = coroutineContext
        val invocation = caller[PluginInvocation]
        val activeRun = if (invocation == null) runId else invocation.runId
        val allowedDomains = pkg.manifest.capabilities.networkDomains
        val deadlineMs = System.currentTimeMillis() + resolved.timeoutMs
        val hostToolsAllowed = jsHandler.hostTools.toSet()

        val bridge = PluginJsHostBridge(
            hostToolNames = jsHandler.hostTools,
            readHistory = if (historyRead) events.conversations?.jsReader(pkg) else null,
            callHostTool = { name, argsJson ->
                if (name !in hostToolsAllowed) {
                    buildJsonObject { put("__error", "主机工具 $name 未在 host_tools 中声明。") }.toString()
                } else {
                    invokeDeclaredHostTool(name, argsJson, primitivesProvider, caller, deadlineMs)
                }
            },
            kvStore = kvStore,
            httpFetch = { url, optionsJson ->
                httpFetcher.fetchJson(
                    rawUrl = url,
                    optionsJson = optionsJson,
                    allowedDomains = allowedDomains,
                    deadlineMs = deadlineMs,
                    runDomains = if (invocation == null) emptyList() else invocation.allowedDomains,
                )
            },
            catalogJson = { hostCatalogJson((catalogProvider ?: primitivesProvider)()) },
            pluginsJson = { observabilityStore.pluginsJson(store.listInventory()) },
            executionHistoryJson = { scope, limit ->
                observabilityStore.executionHistoryJson(
                    currentRunId = activeRun,
                    scope = scope,
                    limit = limit,
                )
            },
            metricsJson = { scope, sinceMs ->
                observabilityStore.metricsJson(
                    currentRunId = activeRun,
                    scope = scope,
                    sinceMs = sinceMs,
                )
            },
            eventsJson = { limit, kind, sinceMs ->
                observabilityStore.eventsJson(
                    limit = limit,
                    kind = kind,
                    sinceMs = sinceMs,
                )
            },
            isAborted = { !caller.isActive || System.currentTimeMillis() >= deadlineMs },
        )

        val outcome = runInterruptible(Dispatchers.IO) {
            jsEngine.evaluate(
                scriptBody = jsHandler.source,
                inputJson = arguments.toString(),
                timeoutMs = resolved.timeoutMs,
                maxOutputChars = resolved.maxOutputChars,
                bridge = bridge,
            )
        }
        return when (outcome) {
            is PluginJsEvalOutcome.Success -> {
                val formatted = PluginOutputFormatter.formatSuccess(
                    tool = resolved,
                    rawResultJson = outcome.resultJson,
                    logs = outcome.logs,
                )
                PluginOutputFormatter.capOutputText(formatted, resolved.maxOutputChars)
            }
            is PluginJsEvalOutcome.Failure -> {
                PluginOutputFormatter.formatFailure(
                    toolName = resolved.qualifiedName,
                    reason = "插件脚本失败：${outcome.message}",
                ).toString()
            }
            is PluginJsEvalOutcome.TimedOut -> {
                PluginOutputFormatter.formatFailure(
                    toolName = resolved.qualifiedName,
                    reason = "插件脚本在 ${outcome.timeoutMs} ms 后超时；本次结果已丢弃。",
                    status = "timeout",
                ).toString()
            }
        }
    }

    internal fun invokeDeclaredHostTool(
        name: String,
        argsJson: String,
        primitivesProvider: () -> ToolRegistry,
        caller: CoroutineContext,
        deadlineMs: Long,
    ): String {
        fun failed(message: String) = buildJsonObject { put("__error", message) }.toString()
        val invocation = caller[PluginInvocation] ?: return failed("缺少宿主工具调度上下文。")
        val registry = primitivesProvider()
        val tool = registry.tools().firstOrNull { it.name == name }
            ?: return buildJsonObject { put("__error", "主机工具不存在或当前不可用：$name") }.toString()
        val parsedArgs = runCatching {
            PluginJsonCodec.parseToJsonElement(argsJson.ifBlank { "{}" })
        }.getOrElse {
            return buildJsonObject { put("__error", "主机工具 $name 参数不是合法 JSON。") }.toString()
        }
        if (parsedArgs !is JsonObject) return failed("主机工具参数必须是 JSON 对象。")
        if (invocation.dryRun && tool.effectClass(argsJson) != ToolEffectClass.READ_ONLY) {
            return failed("plugin_test 不能执行有副作用的工具。")
        }
        val call = UIMessagePart.Tool(
            toolCallId = "plugin:${Uuid.random()}",
            toolName = name,
            input = parsedArgs.toString(),
        )
        return runCatching {
            // Only the QuickJS worker waits. Keep cancellation and conversation bindings,
            // but never dispatch back to the thread waiting for the script to finish.
            val result = runBlocking(caller.minusKey(ContinuationInterceptor).minusKey(PluginInvocation)) {
                withTimeout(deadlineMs - System.currentTimeMillis()) { invocation.dispatch(call, tool) }
            }
            if (result == null || !result.isExecuted) return failed("主机工具 $name 需要单独审批，请直接调用该工具。")
            val text = result.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val payload = runCatching { PluginJsonCodec.parseToJsonElement(text) as? JsonObject }.getOrNull()
            val status = (payload?.get("status") as? JsonPrimitive)?.contentOrNull
            if (status in setOf("failed", "denied", "policy_denied", "approval_stale", "cancelled")) {
                return failed("主机工具 $name 未执行成功（$status）。")
            }
            text.ifBlank { "{}" }
        }.getOrElse { failed("主机工具 $name 执行失败或超时。") }
    }

    private fun pluginsListTool() = Tool(
        name = "plugins_list",
        description = "List all installed dynamic Amber plugins, their enabled state, version, package hash, and exposed plugin__<id>__<tool> names.",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = {
            val inventory = store.listInventory()
            val payload = buildJsonObject {
                put("ok", true)
                put("count", inventory.installed.size)
                put(
                    "plugins",
                    buildJsonArray {
                        inventory.installed.forEach { item ->
                            add(
                                buildJsonObject {
                                    put("id", item.pkg.manifest.id)
                                    put("name", item.pkg.manifest.name)
                                    put("version", item.pkg.manifest.version)
                                    put("description", item.pkg.manifest.description)
                                    put("enabled", item.isEnabled)
                                    put("package_hash", item.pkg.hash)
                                    put("tools", buildJsonArray {
                                        item.pkg.tools.forEach { t -> add(JsonPrimitive(t.qualifiedName)) }
                                    })
                                    put("network_domains", buildJsonArray {
                                        item.pkg.manifest.capabilities.networkDomains.forEach { add(JsonPrimitive(it)) }
                                    })
                                }
                            )
                        }
                    },
                )
                if (inventory.unreadable.isNotEmpty()) {
                    put(
                        "unreadable",
                        buildJsonArray {
                            inventory.unreadable.forEach { broken ->
                                add(
                                    buildJsonObject {
                                        put("id", broken.id)
                                        put("reason", broken.reason)
                                    }
                                )
                            }
                        },
                    )
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun pluginSdkTool() = Tool(
        name = "plugin_sdk",
        description = "Return the Amber dynamic plugin SDK specification, supported JSON Schema keywords, JS sandbox APIs (tools, storage, http.fetch), and read-only host.* self-observability APIs.",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = {
            listOf(UIMessagePart.Text(buildSdkDocumentationJson()))
        },
    )

    private fun pluginValidateTool() = Tool(
        name = "plugin_validate",
        description = "Validate a candidate dynamic plugin package from workspace_directory or archive_path without installing it. Returns candidate_hash and resolved tool contracts.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("workspace_directory", stringProp("Optional workspace directory path containing plugin.json and scripts/*.js."))
                    put("archive_path", stringProp("Optional .zip archive path containing the plugin package."))
                    put("wake", buildJsonObject {
                        put("type", "object")
                        put("description", "Optional sample wake result including subagent for static validation.")
                    })
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            val obj = input as? JsonObject ?: JsonObject(emptyMap())
            val files = loadCandidateFiles(obj)
            val pkg = store.validateCandidate(files)
            obj.optionalPluginArg("wake")?.let { PluginWake.parse(it, pkg.manifest.capabilities.historyRead) }
            val payload = buildJsonObject {
                put("ok", true)
                put("id", pkg.manifest.id)
                put("name", pkg.manifest.name)
                put("version", pkg.manifest.version)
                put("candidate_hash", pkg.hash)
                put("historyRead", pkg.manifest.capabilities.historyRead)
                put("historyGranted", store.canReadHistory(pkg))
                put(
                    "tools",
                    buildJsonArray {
                        pkg.tools.forEach { t ->
                            add(
                                buildJsonObject {
                                    put("name", t.toolName)
                                    put("qualified_name", t.qualifiedName)
                                    put("description", t.description)
                                }
                            )
                        }
                    },
                )
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun pluginTestTool(
        runId: String?,
        catalogProvider: (() -> ToolRegistry)? = null,
        primitivesProvider: () -> ToolRegistry,
    ) = Tool(
        name = "plugin_test",
        description = "Dry-run a tool, trigger_id or hook_event from a candidate plugin package (workspace_directory or archive_path) or an installed plugin (plugin_id) using ephemeral in-memory storage without mutating live plugins.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("workspace_directory", stringProp("Optional candidate plugin directory."))
                    put("archive_path", stringProp("Optional candidate plugin .zip archive path."))
                    put("plugin_id", stringProp("Optional already-installed plugin id to test."))
                    put("tool", stringProp("Tool name declared in plugin.json tools[].name."))
                    put("trigger_id", stringProp("Trigger id instead of tool."))
                    put("hook_event", stringProp("after_turn, on_foreground, conversation.archived or voice_call.ended instead of tool."))
                    put("hook_id", stringProp("Choose a hook if several match hook_event."))
                    put("mock_context", buildJsonObject { put("type", "object") })
                    put("input", buildJsonObject { put("type", "object") })
                    put("inputs", buildJsonObject {
                        put("type", "object")
                        put("description", "JSON object passed as `input` to the plugin tool.")
                    })
                    put("expected_result", buildJsonObject {
                        put("description", "Optional expected JSON result value for assertion.")
                    })
                },
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            val obj = input as? JsonObject ?: JsonObject(emptyMap())
            val toolName = obj.optionalString("tool")
            val trigger = obj.optionalString("trigger_id")
            val hook = obj.optionalString("hook_event")
            require(listOfNotNull(toolName, trigger, hook).size == 1) { "Choose tool, trigger_id or hook_event" }
            val pluginId = obj.optionalString("plugin_id") ?: obj.optionalString("id")
            val pkg = if (pluginId != null && obj.optionalString("workspace_directory") == null && obj.optionalString("archive_path") == null) {
                store.readLivePlugin(pluginId)
            } else {
                store.validateCandidate(loadCandidateFiles(obj))
            }
            val inputArg = obj.optionalPluginArg("input")
            val inputsArg = obj.optionalPluginArg("inputs")
            if (toolName == null) {
                val hookId = obj.optionalString("hook_id")
                val spec = if (trigger != null) pkg.manifest.triggers.singleOrNull { it.id == trigger }
                    else pkg.manifest.hooks.singleOrNull { it.event == hook && (hookId == null || hookId == it.id) }
                requireNotNull(spec) { "Unknown or ambiguous trigger_id / hook_event. Specify hook_id for duplicate events." }
                val sample = (inputArg ?: inputsArg)?.jsonObject ?: spec.input
                val result = events.dryRun(pkg, spec.copy(input = sample), obj.optionalPluginArg("mock_context")?.jsonObject)
                return@Tool listOf(UIMessagePart.Text(result.toString()))
            }
            val resolved = pkg.tools.firstOrNull { it.toolName == toolName || it.qualifiedName == toolName }
                ?: error("插件 ${pkg.manifest.id} 中找不到工具：$toolName")
            val inputsObj = (inputsArg ?: inputArg)?.let { it as? JsonObject ?: error("inputs 必须是 JSON 对象。") }
                ?: JsonObject(emptyMap())
            val rawOutput = executePluginTool(
                pkg = pkg,
                resolved = resolved,
                arguments = inputsObj,
                runId = runId,
                catalogProvider = catalogProvider,
                primitivesProvider = primitivesProvider,
                kvStore = PluginKVStore.ephemeral(),
            )
            val parsedOut: MutableMap<String, JsonElement> = runCatching {
                PluginJsonCodec.parseToJsonElement(rawOutput).jsonObject.toMutableMap()
            }.getOrElse {
                mutableMapOf("ok" to JsonPrimitive(false), "raw" to JsonPrimitive(rawOutput))
            }
            parsedOut["candidate_hash"] = JsonPrimitive(pkg.hash)
            parsedOut["candidate_test"] = JsonPrimitive(true)
            parsedOut["registered"] = JsonPrimitive(false)

            val expected = obj["expected_result"]
            if (expected != null && (parsedOut["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
                val actual = parsedOut["result"] ?: JsonNull
                val matched = canonicalJsonString(actual) == canonicalJsonString(expected)
                parsedOut["expected_match"] = JsonPrimitive(matched)
                if (!matched) {
                    parsedOut["ok"] = JsonPrimitive(false)
                    parsedOut["status"] = JsonPrimitive("test_failed")
                    parsedOut["error"] = JsonPrimitive("实际结果与 expected_result 不一致。")
                }
            }
            listOf(UIMessagePart.Text(JsonObject(parsedOut).toString()))
        },
    )

    private fun pluginImportTool() = Tool(
        name = "plugin_import",
        description = "Import a dynamic plugin from workspace_directory or archive_path. Approval grants any declared historyRead for this package. Empty optional parameters are ignored, expected_candidate_hash is optional, and enable defaults to true (1-step import & enable).",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("workspace_directory", stringProp("Optional workspace directory containing plugin.json and scripts/*.js."))
                    put("archive_path", stringProp("Optional .zip archive path containing the plugin package."))
                    put("expected_candidate_hash", stringProp("Optional SHA-256 package hash from plugin_validate."))
                    put("expected_base_hash", stringProp("Optional existing installed package hash for CAS update."))
                    put("enable", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Whether to enable immediately after import. Defaults to true.")
                        put("default", true)
                    })
                },
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            val obj = input as? JsonObject ?: JsonObject(emptyMap())
            val files = loadCandidateFiles(obj)
            val enable = (obj["enable"] as? JsonPrimitive)?.booleanOrNull ?: true
            val expectedCandidate = obj.optionalString("expected_candidate_hash")
            val expectedBase = obj.optionalString("expected_base_hash")
            val receipt = store.applyPlugin(
                files = files,
                enable = enable,
                expectedBaseHash = expectedBase,
                expectedCandidateHash = expectedCandidate,
            )
            observabilityStore.recordEvent(
                kind = "plugin",
                target = receipt.id,
                outcome = "imported",
                code = null,
            )
            val installedPkg = store.readLivePlugin(receipt.id)
            val payload = buildJsonObject {
                put("ok", true)
                put("id", receipt.id)
                put("package_hash", receipt.hash)
                put("historyRead", installedPkg.manifest.capabilities.historyRead)
                put("historyGranted", store.canReadHistory(installedPkg))
                put("changed", receipt.changed)
                put("enabled", receipt.enabled)
                put("permission_expanded", receipt.permissionExpanded)
                put("tools", buildJsonArray {
                    installedPkg.tools.forEach { add(JsonPrimitive(it.qualifiedName)) }
                })
                put("note", if (receipt.enabled && installedPkg.tools.isEmpty()) "插件已安装并启用，使用 plugin_trigger_control 查询状态。" else if (receipt.enabled) "插件已安装并启用，下一轮即可通过 tool_search 调用 plugin__${receipt.id}__*。" else "插件已安装（未启用）。")
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun pluginEnableTool(enable: Boolean) = Tool(
        name = if (enable) "plugin_enable" else "plugin_disable",
        description = if (enable) {
            "Enable an installed dynamic plugin by id (expected_hash optional)."
        } else {
            "Disable an installed dynamic plugin by id (expected_hash optional)."
        },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("id", stringProp("Installed plugin id."))
                    put("expected_hash", stringProp("Optional expected package hash."))
                },
                required = listOf("id"),
            )
        },
        needsApproval = true,
        allowsAutoApproval = true,
        execute = { input ->
            val obj = input as? JsonObject ?: JsonObject(emptyMap())
            val id = obj.optionalString("id") ?: error("id is required")
            val expectedHash = obj.optionalString("expected_hash")
            val receipt = store.setPluginEnabled(id = id, enabled = enable, expectedHash = expectedHash)
            observabilityStore.recordEvent(
                kind = "plugin",
                target = receipt.id,
                outcome = if (enable) "enabled" else "disabled",
                code = null,
            )
            val payload = buildJsonObject {
                put("ok", true)
                put("id", receipt.id)
                put("package_hash", receipt.hash)
                put("enabled", enable)
                put("changed", receipt.changed)
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun pluginDeleteTool() = Tool(
        name = "plugin_delete",
        description = "Delete an installed dynamic plugin and its KV storage by id (expected_hash optional).",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("id", stringProp("Installed plugin id."))
                    put("expected_hash", stringProp("Optional expected package hash."))
                },
                required = listOf("id"),
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            val obj = input as? JsonObject ?: JsonObject(emptyMap())
            val id = obj.optionalString("id") ?: error("id is required")
            val expectedHash = obj.optionalString("expected_hash")
            val receipt = store.deletePlugin(id = id, expectedHash = expectedHash)
            observabilityStore.recordEvent(
                kind = "plugin",
                target = receipt.id,
                outcome = "deleted",
                code = null,
            )
            val payload = buildJsonObject {
                put("ok", true)
                put("id", receipt.id)
                put("package_hash", receipt.hash)
                put("deleted", true)
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private suspend fun loadCandidateFiles(obj: JsonObject): Map<String, ByteArray> {
        val workspaceDir = obj.optionalString("workspace_directory")
        val archivePath = obj.optionalString("archive_path")
        if (workspaceDir != null && archivePath != null) {
            throw PluginFileStoreException("invalid_args", "workspace_directory 与 archive_path 只能二选一。")
        }
        return when {
            workspaceDir != null -> sourceLoader.loadDirectory(workspaceDir)
            archivePath != null -> store.decodeZipArchive(sourceLoader.loadArchive(archivePath))
            else -> throw PluginFileStoreException("invalid_args", "请提供 workspace_directory 或 archive_path。")
        }
    }

    companion object {
        val MANAGEMENT_TOOL_NAMES: Set<String> = setOf(
            "plugins_list",
            "plugin_sdk",
            "plugin_read",
            "plugin_trigger_control",
            "plugin_validate",
            "plugin_test",
            "plugin_import",
            "plugin_enable",
            "plugin_disable",
            "plugin_delete",
        )

        fun hostCatalogJson(registry: ToolRegistry): String {
            val tools = registry.tools().sortedBy { it.name }.distinctBy { it.name }
            return buildJsonArray {
                tools.forEach { tool ->
                    val schema = tool.parameters()
                    val paramsElement: JsonElement = if (schema != null) {
                        PluginJsonCodec.encodeToJsonElement(schema)
                    } else {
                        JsonNull
                    }
                    val requiredList = (schema as? InputSchema.Obj)?.required.orEmpty()
                    val source = when {
                        tool.name.startsWith("mcp__") -> "mcp"
                        PluginNames.isPluginToolName(tool.name) -> "plugin"
                        tool.name.startsWith("recipe_") -> "recipe"
                        else -> "builtin"
                    }
                    val needsApproval = registry.metadataFor(tool.name)?.needsApproval ?: (tool.needsApproval || source == "mcp")
                    add(
                        buildJsonObject {
                            put("name", tool.name)
                            put("description", PluginObservabilityStore.safeMetadata(tool.description))
                            put("parameters", catalogParameters(paramsElement))
                            put("required", buildJsonArray { requiredList.forEach { add(JsonPrimitive(it)) } })
                            put("needsApproval", needsApproval)
                            put("source", source)
                        }
                    )
                }
            }.toString()
        }

        private fun catalogParameters(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.filterKeys { it != "default" && it != "examples" }
                .mapValues { (key, element) ->
                    if (key == "properties" && element is JsonObject) {
                        JsonObject(element.mapValues { catalogParameters(it.value) })
                    } else catalogParameters(element)
                })
            is JsonArray -> JsonArray(value.map(::catalogParameters))
            is JsonPrimitive -> if (value.isString) JsonPrimitive(PluginObservabilityStore.safeMetadata(value.content)) else value
        }

        fun buildSdkDocumentationJson(): String = buildJsonObject {
            put("ok", true)
            put("schema", PluginLimits.SCHEMA_VERSION)
            put("proactive", proactiveSdk())
            put("workflow", buildJsonArray {
                add(JsonPrimitive("先用 tool_search / plugins_list 检查已有能力。需要持久复用工具时，在 /workspace 下创建 plugin.json 和 scripts/*.js。"))
                add(JsonPrimitive("plugin_validate 校验候选包，plugin_test 用样例输入试运行（使用内存 KV，只允许只读宿主工具，不开放 http.fetch）。"))
                add(JsonPrimitive("调用 plugin_import(workspace_directory) 一步安装并默认启用（enable 默认 true，expected_candidate_hash 可选），下一模型轮即可通过 tool_search 调用 plugin__<id>__<tool>。"))
                add(JsonPrimitive("支持 plugin_enable / plugin_disable / plugin_delete 直接按 id 管理（expected_hash 可选）。"))
            })
            put("contract", buildJsonObject {
                put("required_manifest_fields", buildJsonArray {
                    listOf("id", "name").forEach { add(JsonPrimitive(it)) }
                })
                put("optional_manifest_fields", buildJsonObject {
                    put("schema", "默认 amber.plugin.v1")
                    put("version", "默认 1.0.0")
                    put("description", "默认空字符串")
                    put("backgroundAllowed", "默认 false")
                    put("capabilities", "默认全空数组：workspaceReadPrefixes / workspaceWritePrefixes / networkDomains / webMountActions / localRuntimes / excludeConversationIds；historyRead 默认 false")
                })
                put("json_schema_keywords", buildJsonArray {
                    PluginJsonSchema.ALLOWED_KEYWORDS.sorted().forEach { add(JsonPrimitive(it)) }
                })
                put("javascript", "scripts/*.js 是接收 input 对象的同步函数体，直接 return 可 JSON 序列化的值（宿主包装为 {ok,result,logs}）。禁用 eval/Function/require/DOM。")
                put("sandbox_globals", buildJsonObject {
                    put("tools.<name>(args)", "调用在 manifest tools[].host_tools 声明的宿主工具（同步桥接，遵守宿主审批与超时）。")
                    put("storage.{get,set,delete,keys}", "插件专属持久化 KV（上限 1 MiB，无需 Workspace 权限；plugin_test 使用内存临时库）。")
                    put("http.fetch(url, options?)", "仅允许 HTTPS 且主机名（含重定向目标）匹配 capabilities.networkDomains；options={method?,headers?,body?,timeoutMs?}；响应体上限 512 KiB；返回 {ok,status,headers,text,json}。")
                    put("host.catalog()", "只读深冻结快照：[{name,description,parameters,required,needsApproval,source}]。")
                    put("host.plugins()", "只读深冻结快照：[{id,name,version,enabled,tools,packageHash,errorCode}]。")
                    put("host.executionHistory({ scope, limit })", "只读深冻结当前任务执行元数据（scope 默认 current_task，不跨会话，limit 默认 100 限制 1..200）：[{callId,toolName,sequence,status,durationMs,errorCode,verificationStatus,verificationOf}]，不含原始参数/输出/密钥/聊天正文。")
                    put("host.metrics(options?)", "只读深冻结滚动统计（options={sinceMs?,scope?:'recent'|'current_task'}，上限 300 条）：{scope,windowCount,totalCalls,succeeded,failed,denied,cancelled,successRate,failureRate,avgDurationMs,p95DurationMs,byTool}。")
                    put("host.events(options?)", "只读深冻结白名单生命周期事件（options={limit?,kind?,sinceMs?}，limit 默认 50 限制 1..150，kind 仅限 approval|plugin|mcp|cross_device|lifecycle）：[{ts,kind,target,outcome,code}]。")
                })
                put("limits", buildJsonObject {
                    put("max_files", PluginLimits.MAX_FILES)
                    put("max_file_bytes", PluginLimits.MAX_FILE_BYTES)
                    put("max_package_bytes", PluginLimits.MAX_PACKAGE_BYTES)
                    put("max_kv_bytes", PluginLimits.MAX_KV_BYTES)
                    put("max_http_response_bytes", PluginLimits.MAX_HTTP_RESPONSE_BYTES)
                    put("max_execution_history_entries", PluginObservabilityStore.MAX_EXECUTION_ENTRIES)
                    put("max_event_entries", PluginObservabilityStore.MAX_EVENT_ENTRIES)
                })
            })
        }.toString()

        private fun JsonObject.optionalString(key: String): String? =
            (get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }

        private fun stringProp(description: String) = buildJsonObject {
            put("type", "string")
            put("description", description)
        }
    }
}
