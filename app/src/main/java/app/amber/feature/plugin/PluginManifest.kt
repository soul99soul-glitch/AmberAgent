package app.amber.feature.plugin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.Locale

object PluginLimits {
    const val SCHEMA_VERSION = "amber.plugin.v1"
    const val STATE_SCHEMA_VERSION = "amber.plugin.state.v1"
    const val MAX_FILES = 32
    const val MAX_FILE_BYTES = 256 * 1024
    const val MAX_PACKAGE_BYTES = 1024 * 1024
    const val MAX_KV_BYTES = 1024 * 1024
    const val MAX_HTTP_RESPONSE_BYTES = 512 * 1024
    const val DEFAULT_TIMEOUT_MS = 10_000
    const val MIN_TIMEOUT_MS = 1_000
    const val MAX_TIMEOUT_MS = 60_000
    const val DEFAULT_MAX_OUTPUT_CHARS = 10_000
    val PACKAGE_HASH_DOMAIN = "amber.plugin.v1\n".toByteArray(Charsets.UTF_8)
}

object PluginNames {
    private val PLUGIN_ID_REGEX = Regex("^[a-z][a-z0-9_-]{0,47}$")
    private val MEMBER_NAME_REGEX = Regex("^[a-zA-Z_][a-zA-Z0-9_-]{0,63}$")

    fun isValidPluginId(id: String): Boolean = PLUGIN_ID_REGEX.matches(id)

    fun isValidMemberName(name: String): Boolean = MEMBER_NAME_REGEX.matches(name)

    fun dynamicToolName(pluginId: String, toolName: String): String =
        "plugin__${pluginId}__${toolName}"

    fun isPluginToolName(name: String): Boolean = name.startsWith("plugin__")

    fun pluginIdFromToolName(name: String): String? {
        if (!name.startsWith("plugin__")) return null
        val rest = name.removePrefix("plugin__")
        val sep = rest.indexOf("__")
        return if (sep > 0) rest.substring(0, sep) else null
    }

    fun isCanonicalPackagePath(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/") || path.endsWith("/") || '\\' in path) return false
        val segments = path.split('/')
        return segments.none { it.isEmpty() || it == "." || it == ".." }
    }

    fun isAllowedPackagePath(path: String): Boolean =
        path == "plugin.json" ||
            path == "README.md" || path == "index.js" ||
            ((path.startsWith("triggers/") || path.startsWith("hooks/")) && path.endsWith(".js")) ||
            (path.startsWith("recipes/") && path.endsWith(".json")) ||
            (path.startsWith("scripts/") && path.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("js", "sh", "py")) ||
            path.startsWith("assets/")
}

@Serializable
data class PluginCapabilities(
    val workspaceReadPrefixes: List<String> = emptyList(),
    val workspaceWritePrefixes: List<String> = emptyList(),
    val networkDomains: List<String> = emptyList(),
    val webMountActions: List<String> = emptyList(),
    val localRuntimes: List<String> = emptyList(),
    val historyRead: Boolean = false,
    val excludeConversationIds: List<String> = emptyList(),
)

@Serializable
data class PluginToolManifest(
    val name: String,
    val description: String = "",
    val script: String? = null,
    val recipe: String? = null,
    @SerialName("host_tools")
    val hostTools: List<String> = emptyList(),
    val inputs: Map<String, String>? = null,
    @SerialName("input_schema")
    val inputSchema: JsonObject? = null,
    val output: String = "json",
    @SerialName("output_schema")
    val outputSchema: JsonObject? = null,
    @SerialName("timeout_ms")
    val timeoutMs: Int = PluginLimits.DEFAULT_TIMEOUT_MS,
    @SerialName("max_output_chars")
    val maxOutputChars: Int = PluginLimits.DEFAULT_MAX_OUTPUT_CHARS,
)

@Serializable
data class PluginManifest(
    val schema: String = PluginLimits.SCHEMA_VERSION,
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val description: String = "",
    val backgroundAllowed: Boolean = false,
    val capabilities: PluginCapabilities = PluginCapabilities(),
    val tools: List<PluginToolManifest> = emptyList(),
    val triggers: List<PluginEvent> = emptyList(),
    val hooks: List<PluginEvent> = emptyList(),
) {
    val events get() = triggers + hooks

    fun canonicalJsonBytes(): ByteArray {
        val element = PluginJsonCodec.encodeToJsonElement(serializer(), this)
        return canonicalJsonString(element).toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun decode(bytes: ByteArray): PluginManifest =
            PluginJsonCodec.decodeFromString(serializer(), bytes.toString(Charsets.UTF_8))
    }
}

sealed interface PluginToolHandler {
    data class JavaScript(
        val scriptPath: String,
        val source: String,
        val hostTools: List<String>,
    ) : PluginToolHandler
}

data class PluginResolvedTool(
    val pluginId: String,
    val toolName: String,
    val qualifiedName: String,
    val description: String,
    val inputSchema: PluginJsonSchema,
    val outputType: String,
    val outputSchema: PluginJsonSchema,
    val timeoutMs: Int,
    val maxOutputChars: Int,
    val handler: PluginToolHandler,
)

data class PluginPackage(
    val manifest: PluginManifest,
    val tools: List<PluginResolvedTool>,
    val primitiveTools: Set<String>,
    val hash: String,
    val fileHashes: Map<String, String>,
    val files: Map<String, ByteArray>,
)

data class InstalledPlugin(
    val pkg: PluginPackage,
    val isEnabled: Boolean,
    val installedAtMs: Long,
    val updatedAtMs: Long,
    val eventStates: Map<String, PluginEventState> = emptyMap(),
    val historyGranted: Boolean = false,
)

data class UnreadablePlugin(
    val id: String,
    val reason: String,
)

data class PluginInventory(
    val installed: List<InstalledPlugin>,
    val unreadable: List<UnreadablePlugin>,
)

data class PluginApplyReceipt(
    val id: String,
    val hash: String,
    val changed: Boolean,
    val enabled: Boolean,
    val permissionExpanded: Boolean,
)

data class PluginLifecycleReceipt(
    val id: String,
    val hash: String,
    val changed: Boolean,
)

object PluginValidator {
    private val ALLOWED_OUTPUT_TYPES = setOf("json", "object", "array", "string", "number", "integer", "boolean")
    private val ALLOWED_LEGACY_INPUT_TYPES = setOf("string", "number", "integer", "boolean", "array", "object")
    private val DOMAIN_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$")

    data class ValidationResult(
        val issues: List<String>,
        val tools: List<PluginResolvedTool>,
        val primitiveTools: Set<String>,
    ) {
        val isValid: Boolean get() = issues.isEmpty()
    }

    fun validate(
        manifest: PluginManifest,
        scripts: Map<String, String>,
    ): ValidationResult {
        val issues = mutableListOf<String>()
        val resolved = mutableListOf<PluginResolvedTool>()
        val primitives = linkedSetOf<String>()

        if (manifest.schema != PluginLimits.SCHEMA_VERSION) {
            issues += "plugin.json.schema 必须为 ${PluginLimits.SCHEMA_VERSION}。"
        }
        if (!PluginNames.isValidPluginId(manifest.id)) {
            issues += "插件 id「${manifest.id}」无效（须以小写字母开头，仅含小写字母/数字/_/-，最长 48 字符）。"
        }
        if (manifest.name.isBlank()) {
            issues += "plugin.json.name 不能为空。"
        }
        if (manifest.tools.isEmpty() && manifest.events.isEmpty()) {
            issues += "plugin.json.tools/triggers/hooks 至少一项非空。"
        }
        manifest.capabilities.networkDomains.forEach { domain ->
            val normalized = domain.trim().lowercase(Locale.ROOT)
            if (!DOMAIN_REGEX.matches(normalized)) {
                issues += "capabilities.networkDomains 包含非法域名「$domain」。"
            }
        }

        val seenToolNames = mutableSetOf<String>()
        manifest.tools.forEachIndexed { index, tool ->
            val prefix = "tools[$index]"
            if (!PluginNames.isValidMemberName(tool.name)) {
                issues += "$prefix.name「${tool.name}」无效。"
            } else if (!seenToolNames.add(tool.name)) {
                issues += "$prefix.name「${tool.name}」重复声明。"
            }

            if (tool.output !in ALLOWED_OUTPUT_TYPES) {
                issues += "$prefix.output「${tool.output}」不受支持。"
            }

            val hasInputs = !tool.inputs.isNullOrEmpty()
            val hasInputSchema = tool.inputSchema != null
            if (hasInputs && hasInputSchema) {
                issues += "$prefix 不能同时声明非空 inputs 与 input_schema。"
            }

            val parsedInputSchema: PluginJsonSchema? = when {
                hasInputSchema -> runCatching { PluginJsonSchema(tool.inputSchema!!) }
                    .onFailure { issues += "$prefix.input_schema：${it.message}" }
                    .getOrNull()
                    ?.also { schema ->
                        schema.inputSchemaIssues.forEach { issue ->
                            issues += "$prefix.input_schema.$issue"
                        }
                    }
                hasInputs -> {
                    val badTypes = tool.inputs!!.filterValues { it !in ALLOWED_LEGACY_INPUT_TYPES }
                    if (badTypes.isNotEmpty()) {
                        issues += "$prefix.inputs 包含不支持的类型：${badTypes.entries.joinToString { "${it.key}=${it.value}" }}。"
                        null
                    } else {
                        PluginJsonSchema.legacyInputSchema(tool.inputs)
                    }
                }
                else -> PluginJsonSchema.legacyInputSchema(emptyMap())
            }

            val parsedOutputSchema: PluginJsonSchema? = if (tool.outputSchema != null) {
                runCatching { PluginJsonSchema(tool.outputSchema) }
                    .onFailure { issues += "$prefix.output_schema：${it.message}" }
                    .getOrNull()
                    ?.also { schema ->
                        if (!schema.allowsLegacyOutputType(tool.output)) {
                            issues += "$prefix.output_schema 与 output「${tool.output}」冲突。"
                        }
                    }
            } else {
                PluginJsonSchema.legacyOutputSchema(tool.output)
            }

            val scriptPath = tool.script?.trim()?.ifEmpty { null }
            if (scriptPath == null) {
                issues += "$prefix 必须声明 script（例如 scripts/main.js）。"
            } else if (!scriptPath.startsWith("scripts/") || !scriptPath.endsWith(".js") || !PluginNames.isCanonicalPackagePath(scriptPath)) {
                issues += "$prefix.script「$scriptPath」必须位于 scripts/*.js。"
            } else {
                val source = scripts[scriptPath]
                if (source == null) {
                    issues += "$prefix.script 指向的脚本文件不存在：$scriptPath。"
                } else if (parsedInputSchema != null && parsedOutputSchema != null) {
                    val hostTools = tool.hostTools.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    hostTools.forEach { ht ->
                        if (PluginNames.isPluginToolName(ht)) {
                            issues += "$prefix.host_tools 不允许嵌套调用插件工具「$ht」。"
                        } else {
                            primitives += ht
                        }
                    }
                    resolved += PluginResolvedTool(
                        pluginId = manifest.id,
                        toolName = tool.name,
                        qualifiedName = PluginNames.dynamicToolName(manifest.id, tool.name),
                        description = tool.description.ifBlank { "${manifest.name}: ${tool.name}" },
                        inputSchema = parsedInputSchema,
                        outputType = tool.output,
                        outputSchema = parsedOutputSchema,
                        timeoutMs = tool.timeoutMs.coerceIn(PluginLimits.MIN_TIMEOUT_MS, PluginLimits.MAX_TIMEOUT_MS),
                        maxOutputChars = tool.maxOutputChars.coerceIn(256, 65_536),
                        handler = PluginToolHandler.JavaScript(
                            scriptPath = scriptPath,
                            source = source,
                            hostTools = hostTools,
                        ),
                    )
                }
            }
        }

        issues += manifest.eventIssues(scripts)
        return ValidationResult(
            issues = issues,
            tools = resolved,
            primitiveTools = primitives,
        )
    }
}
