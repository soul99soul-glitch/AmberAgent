package app.amber.feature.subagent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.amber.ai.core.ReasoningLevel
import app.amber.feature.tools.SSH_PROFILE_WRITE_TOOL_NAMES
import kotlin.uuid.Uuid

const val MAX_SUB_AGENT_CONTEXT_CHARS = 6_000

private const val DEFAULT_TASK_OUTPUT_FORMAT =
    "Brief summary, findings, evidence, risks, and recommended next steps."
private const val DEFAULT_TASK_TOOLS_AND_SOURCES =
    "Use only tools granted to this subagent. If no tools are granted, rely only on the task context."
private const val DEFAULT_TASK_BOUNDARIES =
    "Stay within the assigned objective; do not spawn subagents; report once and stop."

object SubAgentValidator {
    private val genericNameParts = listOf(
        "general", "helper", "all-purpose", "allpurpose", "fullstack", "universal", "万能", "通用", "全能", "全栈"
    )

    fun parseExecutionMode(
        input: JsonObject,
        definition: SubAgentDefinition,
    ): SubAgentExecutionMode {
        val pauseForDecision = pausesForDecision(input)
        if (input.containsKey("execution_mode")) {
            val rawMode = input["execution_mode"]?.jsonPrimitive?.contentOrNull?.trim()
            if (!rawMode.isNullOrEmpty()) {
                val parsed = SubAgentExecutionMode.parseOrNull(rawMode)
                    ?: error("execution_mode must be \"ephemeral\" or \"durable\", got: $rawMode")
                return if (pauseForDecision) SubAgentExecutionMode.DURABLE else parsed
            }
        }
        return SubAgentExecutionMode.DURABLE
    }

    internal fun pausesForDecision(input: JsonObject): Boolean =
        when (val policy = input["checkpoint_policy"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()) {
            null, "", "none" -> false
            "pause_for_decision" -> true
            else -> error("checkpoint_policy must be \"none\" or \"pause_for_decision\", got: $policy")
        }

    val defaultDynamicReadOnlyTools = setOf(
        "miniapp_list", "miniapp_read",
        "tools_list", "file_list", "file_read", "file_search",
        "conversation_search", "conversation_expand",
        "session_list", "session_search",
        "search_web", "scrape_web",
        "apps_list", "apps_installed_list", "permissions_status", "skills_list", "mcp_list",
    )

    fun parseTask(input: JsonObject): SubAgentTaskSpec {
        val task = input["task"]?.jsonObject ?: error("task object is required")
        val spec = SubAgentTaskSpec(
            objective = task.string("objective"),
            miniAppId = task.stringOrBlank("miniapp_id"),
            outputFormat = task.stringOrBlank("output_format").ifBlank { DEFAULT_TASK_OUTPUT_FORMAT },
            toolsAndSources = task.stringOrBlank("tools_and_sources").ifBlank { DEFAULT_TASK_TOOLS_AND_SOURCES },
            boundaries = task.stringOrBlank("boundaries").ifBlank { DEFAULT_TASK_BOUNDARIES },
            context = task.stringOrBlank("context"),
            sessionGrantId = task.stringOrBlank("session_grant_id"),
            sourceSessionIds = task["source_session_ids"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotBlank) }
                .orEmpty(),
            historyQuery = task.stringOrBlank("history_query"),
            shardIndex = task["shard_index"]?.jsonPrimitive?.intOrNull ?: 0,
            shardCount = task["shard_count"]?.jsonPrimitive?.intOrNull ?: 1,
        )
        validateTask(spec)
        return spec
    }

    fun validateTask(task: SubAgentTaskSpec) {
        require(task.objective.isNotBlank()) { "task.objective is required" }
        require(task.outputFormat.isNotBlank()) { "task.output_format is required" }
        require(task.toolsAndSources.isNotBlank()) { "task.tools_and_sources is required" }
        require(task.boundaries.isNotBlank()) { "task.boundaries is required" }
        require(task.context.length <= MAX_SUB_AGENT_CONTEXT_CHARS) {
            "task.context is too large (${task.context.length} chars); keep it under $MAX_SUB_AGENT_CONTEXT_CHARS chars and pass only the minimum evidence needed."
        }
        require(!task.context.looksLikeBulkToolDump()) {
            "task.context must not include raw tool result dumps; summarize the relevant evidence and let the subagent re-read allowed sources."
        }
    }

    fun resolveDefinition(
        input: JsonObject,
        setting: SubAgentRuntimeSetting,
        availableToolNames: Set<String>,
    ): SubAgentValidationResult {
        val requestedSubagentId = input["subagent_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        require(!(requestedSubagentId.isNotBlank() && input["custom_subagent"] is JsonObject)) {
            "Pass either subagent_id or custom_subagent, not both."
        }

        input["custom_subagent"]?.jsonObject?.let { custom ->
            return resolveDynamicDefinition(input, custom, setting, availableToolNames)
        }

        requestedSubagentId.takeIf { it.isNotBlank() }?.let { id ->
            // Match against built-ins, then user-saved custom definitions, applying user overrides for built-ins.
            // Use builtIn.id (canonical) for override lookup — `find()` allows name-fallback,
            // but overrides map is keyed by canonical id only.
            val builtIn = SubAgentDefinitions.find(id)
            if (builtIn != null) {
                require(setting.mode != SubAgentMode.SMART_DYNAMIC) {
                    "Built-in subagents are disabled in smart dynamic mode; use custom_subagent."
                }
                return SubAgentValidationResult(builtIn.applyOverride(setting.overrides[builtIn.id]).cappedBy(setting))
            }
            val custom = setting.customDefinitions.firstOrNull {
                it.id == id || it.name.equals(id, ignoreCase = true)
            } ?: error("Unknown subagent_id: $id")
            return SubAgentValidationResult(custom.cappedBy(setting).safeSavedCustomDefinition(setting, availableToolNames))
        }

        error("subagent_id or custom_subagent is required")
    }

    private fun resolveDynamicDefinition(
        input: JsonObject,
        custom: JsonObject,
        setting: SubAgentRuntimeSetting,
        availableToolNames: Set<String>,
    ): SubAgentValidationResult {
        require(setting.allowDynamicSubAgents) { "Dynamic subagents are disabled in settings" }

        val requestedName = custom.stringOrBlank("name")
        val taskObjective = input["task"]?.jsonObject?.stringOrBlank("objective").orEmpty()
        val rawName = if (requestedName.isBlank() || isGenericName(requestedName)) {
            SmartSubAgentNames.pick(
                seed = listOf(
                    taskObjective,
                    custom.stringOrBlank("description"),
                    custom.stringOrBlank("system_prompt"),
                ).joinToString("|")
            )
        } else {
            requestedName
        }
        val description = normalizeDynamicDescription(
            value = custom.stringOrBlank("description"),
            taskObjective = taskObjective,
            displayName = rawName,
        )
        val systemPrompt = normalizeDynamicSystemPrompt(
            value = custom.stringOrBlank("system_prompt"),
            taskObjective = taskObjective,
            description = description,
        )
        val id = normalizeId(rawName).ifBlank {
            fallbackDynamicId(
                seed = listOf(
                    requestedName,
                    taskObjective,
                    description,
                    systemPrompt,
                ).joinToString("|")
            )
        }
        validateNarrowDynamicRole(id, rawName, description, systemPrompt)

        val explicitTools = custom["tool_allowlist"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?.also { validateToolAllowlist(it, availableToolNames) }
        val toolProfile = parseToolProfile(custom["tool_profile"]?.jsonPrimitive?.contentOrNull)
        val profileTools = toolProfile.allowedToolNames()
            .filter { it in availableToolNames }
            .toSet()
        val requestedTools = explicitTools?.let { profileTools.intersect(it) } ?: profileTools
        validateToolAllowlist(requestedTools, availableToolNames)

        val modelIdRaw = custom["model_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        val parsedModelId = modelIdRaw?.let { raw ->
            runCatching { Uuid.parse(raw) }.getOrElse {
                error("custom_subagent.model_id is not a valid UUID: $raw")
            }
        }
        val temperatureRaw = custom["temperature"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        val parsedTemperature = temperatureRaw?.let { raw ->
            raw.toFloatOrNull() ?: error("custom_subagent.temperature is not a number: $raw")
        }
        val reasoningRaw = custom["reasoning_level"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        val parsedReasoning = reasoningRaw?.let { value ->
            ReasoningLevel.entries.firstOrNull { it.name.equals(value, ignoreCase = true) || it.toString() == value }
                ?: error("custom_subagent.reasoning_level must be one of ${ReasoningLevel.entries.joinToString { it.name.lowercase() }}; got: $value")
        }
        val maxTurnsLimit = setting.maxTurns.coerceAtLeast(1)
        val timeoutLimitMs = setting.timeoutMs.coerceAtLeast(1_000L)
        val outputBudgetLimitChars = setting.outputBudgetChars.coerceAtLeast(1_000)

        val definition = SubAgentDefinition(
            id = id,
            name = rawName,
            description = description,
            systemPrompt = systemPrompt,
            toolAllowlist = requestedTools,
            maxTurns = custom["max_turns"]?.jsonPrimitive?.intOrNull?.coerceIn(1, maxTurnsLimit) ?: maxTurnsLimit,
            timeoutMs = custom["timeout_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?.coerceIn(1_000L, timeoutLimitMs) ?: timeoutLimitMs,
            outputBudgetChars = custom["output_budget_chars"]?.jsonPrimitive?.intOrNull
                ?.coerceIn(1_000, outputBudgetLimitChars) ?: outputBudgetLimitChars,
            dynamic = true,
            modelId = parsedModelId,
            temperature = parsedTemperature,
            reasoningLevel = parsedReasoning,
            routingHint = custom["routing_hint"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
        )
        validateBudgets(definition, setting)
        return SubAgentValidationResult(definition)
    }

    fun validateToolAllowlist(toolAllowlist: Set<String>, availableToolNames: Set<String>) {
        require(toolAllowlist.none { it.startsWith("subagent_") }) {
            "Subagents cannot call subagent_* tools"
        }
        // Belt and braces with RunToolCatalogFactory: the writers are already
        // removed from the catalog a subagent can see, and this rejects an
        // allowlist that names them anyway (a saved custom definition, or a
        // catalog shape that changes later).
        val credentialWriters = toolAllowlist.intersect(SSH_PROFILE_WRITE_TOOL_NAMES)
        require(credentialWriters.isEmpty()) {
            "Subagents cannot change SSH profile credentials; " +
                "${credentialWriters.sorted().joinToString(", ")} is main-conversation only."
        }
        val missing = toolAllowlist.filterNot { it in availableToolNames }
        require(missing.isEmpty()) {
            "Tool allowlist contains unavailable tools: ${missing.sorted().joinToString(", ")}"
        }
    }

    private fun normalizeDynamicDescription(
        value: String,
        taskObjective: String,
        displayName: String,
    ): String {
        val trimmed = value.trim()
        if (trimmed.isBlank()) {
            val subject = taskObjective.ifBlank { displayName.ifBlank { "the assigned subtask" } }
            return "Use when a bounded temporary subagent should handle: $subject."
        }
        if (trimmed.hasInvocationCue() || trimmed.isConciseTemporaryChineseRole()) return trimmed
        return "Use when a bounded temporary subagent should handle this role: ${trimmed.replace('\n', ' ')}"
    }

    private fun normalizeDynamicSystemPrompt(
        value: String,
        taskObjective: String,
        description: String,
    ): String {
        var prompt = value.trim().ifBlank {
            "You are a temporary subagent for: ${taskObjective.ifBlank { description }}."
        }
        if (!prompt.hasBoundaryCue()) {
            prompt += "\n\nBoundaries: stay within the assigned objective; do not spawn subagents; use only granted tools; do not ask the user."
        }
        if (!prompt.hasReportCue()) {
            prompt += "\n\nReport output as: concise summary, findings, evidence, risks, and recommended next steps. Report once and stop."
        }
        if (prompt.length < 80) {
            prompt += "\n\nFocus: produce a narrow, verifiable result for the supervisor and avoid broad commentary."
        }
        return prompt
    }

    fun validateNarrowDynamicRole(id: String, displayName: String, description: String, systemPrompt: String) {
        require(id.isNotBlank()) { "custom_subagent.name must produce a non-empty id" }
        require(!isGenericName(id)) {
            "Dynamic subagent name is too broad: $id"
        }
        require(!isGenericName(displayName)) {
            "Dynamic subagent name is too broad: $displayName"
        }
        require((description.length >= 24 && description.hasInvocationCue()) || description.isConciseTemporaryChineseRole()) {
            "custom_subagent.description must explain when this subagent should be invoked"
        }
        require(systemPrompt.length >= 80) { "custom_subagent.system_prompt is too short" }
        require(systemPrompt.hasBoundaryCue()) {
            "custom_subagent.system_prompt must include explicit boundaries"
        }
        require(systemPrompt.hasReportCue()) {
            "custom_subagent.system_prompt must include report/output instructions"
        }
    }

    fun validateBudgets(definition: SubAgentDefinition, setting: SubAgentRuntimeSetting) {
        require(definition.maxTurns in 1..setting.maxTurns.coerceAtLeast(1)) {
            "custom_subagent.max_turns exceeds setting limit ${setting.maxTurns}"
        }
        require(definition.timeoutMs in 1_000L..setting.timeoutMs.coerceAtLeast(1_000L)) {
            "custom_subagent.timeout_ms exceeds setting limit ${setting.timeoutMs}"
        }
        require(definition.outputBudgetChars in 1_000..setting.outputBudgetChars.coerceAtLeast(1_000)) {
            "custom_subagent.output_budget_chars exceeds setting limit ${setting.outputBudgetChars}"
        }
    }

    fun normalizeId(value: String): String =
        value.lowercase()
            .replace(Regex("[^a-z0-9\\-]+"), "-")
            .replace(Regex("-+"), "-")
            .trim('-')

    private fun fallbackDynamicId(seed: String): String =
        "dynamic-${Integer.toUnsignedString(seed.hashCode(), 36)}"

    private fun isGenericName(id: String): Boolean =
        genericNameParts.any { id.contains(it, ignoreCase = true) }

    private fun parseToolProfile(value: String?): SubAgentToolProfile {
        val normalized = value?.trim()?.lowercase().orEmpty()
        if (normalized.isBlank()) return SubAgentToolProfile.READ_ONLY
        return SubAgentToolProfile.entries.firstOrNull { profile ->
            profile.name.equals(normalized, ignoreCase = true) ||
                profile.name.lowercase() == normalized ||
                profile.name.lowercase().replace("_", "-") == normalized
        } ?: error(
            "custom_subagent.tool_profile must be one of ${
                SubAgentToolProfile.entries.joinToString { it.name.lowercase() }
            }; got: $value"
        )
    }

    private fun SubAgentToolProfile.allowedToolNames(): Set<String> = when (this) {
        SubAgentToolProfile.MINIAPP -> setOf("miniapp_list", "miniapp_read", "miniapp_data_write", "miniapp_update")
        SubAgentToolProfile.NONE -> emptySet()
        SubAgentToolProfile.READ_ONLY -> defaultDynamicReadOnlyTools
        SubAgentToolProfile.WORKSPACE_READ -> setOf(
            "tools_list", "file_list", "file_read", "file_search",
        )
        SubAgentToolProfile.WEB_READ -> setOf(
            "tools_list", "search_web", "scrape_web",
        )
        SubAgentToolProfile.HISTORY_READ -> setOf(
            "tools_list",
            "conversation_search", "conversation_expand",
            "session_list", "session_search",
        )
    }

    private fun SubAgentDefinition.cappedBy(setting: SubAgentRuntimeSetting) = copy(
        maxTurns = maxTurns.coerceAtMost(setting.maxTurns.coerceAtLeast(1)),
        timeoutMs = timeoutMs.coerceAtMost(setting.timeoutMs.coerceAtLeast(1_000L)),
        outputBudgetChars = outputBudgetChars.coerceAtMost(setting.outputBudgetChars.coerceAtLeast(1_000)),
    )

    private fun SubAgentDefinition.safeSavedCustomDefinition(
        setting: SubAgentRuntimeSetting,
        availableToolNames: Set<String>,
    ): SubAgentDefinition {
        val availableTools = toolAllowlist.filter { it in availableToolNames }.toSet()
        validateToolAllowlist(availableTools, availableToolNames)
        if (setting.mode != SubAgentMode.SMART_DYNAMIC) return copy(toolAllowlist = availableTools)
        val smartTools = availableTools.intersect(defaultDynamicReadOnlyTools)
        return copy(
            toolAllowlist = smartTools,
            dynamic = true,
        )
    }

    private fun JsonObject.string(name: String): String =
        this[name]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().also {
            require(it.isNotBlank()) { "$name is required" }
        }

    private fun JsonObject.stringOrBlank(name: String): String =
        this[name]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

    private fun String.hasInvocationCue(): Boolean {
        val lower = lowercase()
        return listOf("when", "invoke", "use for", "用于", "适合", "何时", "调用").any { lower.contains(it) }
    }

    private fun String.isConciseTemporaryChineseRole(): Boolean =
        contains("临时") &&
            count { it in '\u4e00'..'\u9fff' } >= 12 &&
            listOf("写", "创作", "检查", "审阅", "总结", "分析", "整理", "翻译", "生成", "报道")
                .any { contains(it) }

    private fun String.hasBoundaryCue(): Boolean {
        val lower = lowercase()
        return listOf("boundary", "boundaries", "do not", "never", "边界", "不要", "禁止").any { lower.contains(it) }
    }

    private fun String.hasReportCue(): Boolean {
        val lower = lowercase()
        return listOf("report", "output", "return", "summary", "输出", "返回", "报告", "摘要").any { lower.contains(it) }
    }

    private fun String.looksLikeBulkToolDump(): Boolean {
        if (isBlank()) return false
        val lower = lowercase()
        val markerCount = listOf(
            "\"tool_call_id\"",
            "\"toolcallid\"",
            "\"tool_name\"",
            "\"toolname\"",
            "<tool_result",
            "uimessagepart.tool",
        ).count { marker -> lower.contains(marker) }
        return markerCount >= 2 || (
            length > 1_500 &&
                lower.contains("tool_result") &&
                lower.contains("output")
            )
    }
}
