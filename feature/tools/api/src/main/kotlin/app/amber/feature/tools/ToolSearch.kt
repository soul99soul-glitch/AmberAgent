package app.amber.feature.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MainAgentToolProfile
import java.util.Locale

const val TOOL_SEARCH_TOOL_NAME = "tool_search"
const val TOOL_SEARCH_AUTO_THRESHOLD = 40
const val TOOL_SEARCH_DEFAULT_LIMIT = 5
/** 语义重排的候选上限；与判断服务的候选上限一致，超限按词面+类别优先截断。 */
const val TOOL_SEARCH_SEMANTIC_CANDIDATE_CAP = 64
/** 同会话跨轮自动延续最近已展开按需工具的上限（不含常驻工具），防止上下文膨胀。 */
const val TOOL_SEARCH_CARRYOVER_MAX_TOOLS = 16
/** 跨轮延续时向前最多回看的已完成助手轮次数。 */
const val TOOL_SEARCH_CARRYOVER_HISTORY_TURNS = 2

private val toolSearchJson = Json { ignoreUnknownKeys = true }

/** 语义重排的候选工具元数据（已过 profile/scope 硬过滤的合法集合）。 */
data class SemanticToolCandidate(
    val name: String,
    val category: String,
    val description: String,
)

/** applied=false 时调用方保持词面结果（off/shadow/失败回退）；rankedNames 为语义排序后的工具名。 */
data class SemanticToolRankResult(
    val rankedNames: List<String>,
    val applied: Boolean,
)

/** 由宿主注入的语义搜索能力；实现负责模式/范围/预算判断，返回 null 视为回退。 */
fun interface ToolSemanticSearch {
    suspend fun rerank(
        query: String,
        category: String?,
        limit: Int,
        candidates: List<SemanticToolCandidate>,
    ): SemanticToolRankResult?
}

fun createToolSearchTool(
    registry: ToolRegistry,
    profile: MainAgentToolProfile? = null,
    registryProvider: () -> ToolRegistry = { registry },
    semanticSearch: ToolSemanticSearch? = null,
) = Tool(
    name = TOOL_SEARCH_TOOL_NAME,
    description = "Search AmberAgent's full tool catalog by intent/category and expose the best matching tool schemas for the next step.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", stringProp("Required. What capability you need, e.g. \"read PDF\", \"call Feishu MCP\", \"webview click\", \"截图\", or an exact tool name from tools_list."))
                put("category", stringProp("Optional category filter, e.g. workspace, terminal, web, webview, webmount, screen, system, memory, context, cron, subagent, model_council, mcp, office, skill."))
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum tools to expose. Defaults to 5; capped at 20.")
                })
                put("display_title", stringProp("Optional short user-facing action title in Chinese, e.g. 查找写作工具."))
            },
            required = listOf("query")
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    systemPrompt = { _, _ ->
        val currentRegistry = registryProvider()
        val index = ToolSearchIndex(currentRegistry, profile)
        val categories = index.categoryCounts().entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .joinToString(", ") { "${it.key}:${it.value}" }
        val residentCount = currentRegistry.tools().count { tool ->
            val metadata = currentRegistry.metadataFor(tool.name)
            ToolExposureState.isResidentTool(tool.name, metadata?.category)
        }
        """
        Tool discovery:
        - This run has ${currentRegistry.metadata.size} generated tools across categories: $categories.
        - If the needed tool is not currently visible, call `$TOOL_SEARCH_TOOL_NAME` with a concrete query. It exposes the best matching schemas for the next generation step.
        - `tools_list` is only a debug/catalog view. A hidden tool listed by `tools_list` is not callable until `$TOOL_SEARCH_TOOL_NAME` exposes it.
        - If you used `tools_list` to identify a tool name, call `$TOOL_SEARCH_TOOL_NAME` again with that exact tool name, then execute a name from `expanded_tools` on the next step.
        - For app theme generation or refinement (主题、换肤), search for theme_pack tools, read theme_pack_status, then prepare via theme_pack_import. Use base_id=current and only changed fields for refinements; the user confirms 套用 to save a try-on.
        - For on-device proactive tasks (主动任务、定时任务、定时提醒、自动巡检、自驱心跳), search category `cron` to expose `cron_task_*` (fixed schedules) and `proactive_checkin_*` (interval auto check-in).
        - Resident tools currently stay visible without search: $residentCount core tools plus discovered tools.
        """.trimIndent()
    },
    execute = { input ->
        val currentRegistry = registryProvider()
        val query = input.jsonObject["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val category = input.jsonObject["category"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
        val limit = input.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: TOOL_SEARCH_DEFAULT_LIMIT
        val index = ToolSearchIndex(currentRegistry, profile)
        listOf(UIMessagePart.Text(index.searchPayloadWithSemantic(query, category, limit, semanticSearch).toString()))
    },
)

class ToolSearchIndex(
    private val registry: ToolRegistry,
    private val profile: MainAgentToolProfile? = null,
) {
    private val toolsByName = registry.tools().associateBy { it.name }

    fun categoryCounts(): Map<String, Int> =
        registry.metadata.groupingBy { it.category }.eachCount()

    fun searchPayload(
        query: String,
        category: String?,
        limit: Int,
    ): JsonObject = buildPayload(query, category, limit, search(query, normalized(category), limit.coerceIn(1, 20)), semanticTrace = null)

    /** 语义入口：active 时以 Jev 排序替换词面匹配；off/shadow/回退保持词面结果。 */
    suspend fun searchPayloadWithSemantic(
        query: String,
        category: String?,
        limit: Int,
        semanticSearch: ToolSemanticSearch?,
    ): JsonObject {
        val normalizedCategory = normalized(category)
        val boundedLimit = limit.coerceIn(1, 20)
        var matches = search(query, normalizedCategory, boundedLimit)
        var semanticTrace: JsonObject? = null
        // 语义重排仅在 lazy 目录（>阈值）且非精确名查询时尝试；词面精确命中零额外网络。
        if (semanticSearch != null && registry.metadata.size > TOOL_SEARCH_AUTO_THRESHOLD &&
            toolsByName.keys.none { it.equals(query.trim(), ignoreCase = true) }
        ) {
            val candidates = semanticCandidates(query, normalizedCategory)
            if (candidates.isNotEmpty()) {
                val semantic = semanticSearch.rerank(query, normalizedCategory, boundedLimit, candidates)
                if (semantic != null && semantic.applied && semantic.rankedNames.isNotEmpty()) {
                    matches = semantic.rankedNames.mapNotNull { name -> scoredToolFor(name) }
                    semanticTrace = buildJsonObject {
                        put("mode", "applied")
                        put("candidates", candidates.size)
                        put("catalog", registry.metadata.size)
                        put("coverage", candidates.size.toDouble() / registry.metadata.size)
                    }
                } else if (semantic != null) {
                    semanticTrace = buildJsonObject {
                        put("mode", "shadow")
                        put("candidates", candidates.size)
                        put("catalog", registry.metadata.size)
                    }
                }
            }
        }
        return buildPayload(query, category, limit, matches, semanticTrace)
    }

    private fun normalized(category: String?): String? =
        category?.trim()?.lowercase(Locale.ROOT)?.ifBlank { null }

    private fun buildPayload(
        query: String,
        category: String?,
        limit: Int,
        matches: List<ScoredTool>,
        semanticTrace: JsonObject?,
    ): JsonObject {
        val normalizedCategory = normalized(category)
        val boundedLimit = limit.coerceIn(1, 20)
        val expandedTools = matches.map { it.metadata.name }
        val fullSchemaChars = registry.tools().sumOf { it.schemaFootprintChars() }
        val residentSchemaChars = registry.tools()
            .filter { tool -> ToolExposureState.isResidentTool(tool.name, registry.metadataFor(tool.name)?.category) }
            .sumOf { it.schemaFootprintChars() }
        val expandedSchemaChars = matches.sumOf { it.tool.schemaFootprintChars() }
        return buildJsonObject {
            put("status", "ok")
            put("query", query)
            normalizedCategory?.let { put("category", it) }
            put("limit", boundedLimit)
            put("total_tools", registry.metadata.size)
            put("resident_tools", registry.tools().count { tool ->
                ToolExposureState.isResidentTool(tool.name, registry.metadataFor(tool.name)?.category)
            })
            put("matches_count", matches.size)
            put("expanded_tools", buildJsonArray { expandedTools.forEach(::add) })
            put("callability_note", "Only tools in expanded_tools are newly callable on the next model step. tools_list is catalog/debug only and does not expose hidden schemas.")
            put("trace", buildJsonObject {
                put("mode", if (registry.metadata.size > TOOL_SEARCH_AUTO_THRESHOLD) "lazy" else "bypass")
                put("query", query)
                profile?.let {
                    put("profile", it.name.lowercase(Locale.ROOT))
                    put("profile_filtered", it != MainAgentToolProfile.FULL)
                }
                put("hit_tools", buildJsonArray { expandedTools.forEach(::add) })
                put("expanded_tools", buildJsonArray { expandedTools.forEach(::add) })
                put("estimated_full_schema_chars", fullSchemaChars)
                put("estimated_resident_schema_chars", residentSchemaChars)
                put("estimated_expanded_schema_chars", expandedSchemaChars)
                put("estimated_schema_savings_chars", (fullSchemaChars - residentSchemaChars - expandedSchemaChars).coerceAtLeast(0))
            })
            semanticTrace?.let { put("semantic", it) }
            put("tools", buildJsonArray { matches.forEach { add(it.toJson()) } })
            if (matches.isEmpty()) {
                put("category_candidates", buildJsonArray {
                    categoryCounts().entries
                        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                        .take(16)
                        .forEach { (name, count) ->
                            add(buildJsonObject {
                                put("category", name)
                                put("count", count)
                            })
                        }
                })
                put("debug_hint", "No matching tool was expanded. Try a more concrete Chinese/English query, or use tools_list only to identify an exact tool name and then call tool_search(query=\"<exact_tool_name>\").")
            } else {
                put("next_step", "On the next model step, call one of expanded_tools exactly. Do not call tools only seen in tools_list unless you first expose them with tool_search(query=\"<exact_tool_name>\"). Permissions still apply.")
            }
        }
    }

    private fun search(
        query: String,
        category: String?,
        limit: Int,
    ): List<ScoredTool> {
        val normalizedQuery = query.trim().lowercase(Locale.ROOT)
        val tokens = normalizedQuery
            .split(Regex("""\s+"""))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return registry.metadata
            .asSequence()
            .filter { it.name != TOOL_SEARCH_TOOL_NAME }
            .filter { category == null || it.category.lowercase(Locale.ROOT) == category }
            .mapNotNull { metadata ->
                val tool = toolsByName[metadata.name] ?: return@mapNotNull null
                val score = scoreTool(metadata, tool, normalizedQuery, tokens, category)
                if (score <= 0) null else ScoredTool(metadata, tool, score)
            }
            .sortedWith(compareByDescending<ScoredTool> { it.score }.thenBy { it.metadata.name })
            .take(limit)
            .toList()
    }

    /** 语义候选：词面前 20 ∪ 类别匹配 ∪（不足 16 时）目录补充，上限 [TOOL_SEARCH_SEMANTIC_CANDIDATE_CAP]。 */
    private fun semanticCandidates(query: String, category: String?): List<SemanticToolCandidate> {
        val names = LinkedHashSet<String>()
        search(query, category, 20).forEach { names += it.metadata.name }
        if (category != null) {
            registry.metadata
                .filter { it.name != TOOL_SEARCH_TOOL_NAME && it.category.lowercase(Locale.ROOT) == category }
                .take(20)
                .forEach { names += it.name }
        }
        if (names.size < 16) {
            registry.metadata
                .asSequence()
                .filter { it.name != TOOL_SEARCH_TOOL_NAME }
                .forEach { names += it.name }
        }
        return names.take(TOOL_SEARCH_SEMANTIC_CANDIDATE_CAP).mapNotNull { semanticCandidateFor(it) }
    }

    private fun semanticCandidateFor(name: String): SemanticToolCandidate? {
        val metadata = registry.metadataFor(name) ?: return null
        val tool = toolsByName[name] ?: return null
        return SemanticToolCandidate(name = name, category = metadata.category, description = tool.description.take(200))
    }

    /** 语义排序结果的按名还原（词面分不再参与排序；payload 的 trace 标注 semantic）。 */
    private fun scoredToolFor(name: String): ScoredTool? {
        val metadata = registry.metadataFor(name) ?: return null
        val tool = toolsByName[name] ?: return null
        return ScoredTool(metadata, tool, 0)
    }

    private fun scoreTool(
        metadata: ToolMetadata,
        tool: Tool,
        query: String,
        tokens: List<String>,
        category: String?,
    ): Int {
        var score = 0
        if (category != null && metadata.category.lowercase(Locale.ROOT) == category) score += 25
        if (tokens.isEmpty()) return if (category != null) score + 1 else 0
        val name = metadata.name.lowercase(Locale.ROOT)
        val description = tool.description.lowercase(Locale.ROOT)
        val categoryText = metadata.category.lowercase(Locale.ROOT)
        if (query == name) score += 240
        if (tokens.any { it == name }) score += 180
        tokens.forEach { token ->
            score += when {
                name == token -> 120
                name.startsWith(token) -> 80
                name.contains(token) -> 55
                categoryText == token -> 35
                categoryText.contains(token) -> 24
                description.contains(token) -> 16
                else -> 0
            }
        }
        searchAliases(metadata).forEach { alias ->
            val normalizedAlias = alias.lowercase(Locale.ROOT)
            score += when {
                query == normalizedAlias -> 100
                query.contains(normalizedAlias) -> 55
                normalizedAlias.contains(query) && query.length >= 2 -> 32
                tokens.any { it == normalizedAlias } -> 80
                tokens.any { normalizedAlias.contains(it) && it.length >= 2 } -> 24
                else -> 0
            }
        }
        if (tokens.any { token -> name.split('_').contains(token) }) score += 30
        if (score > 0 && !metadata.mutates && metadata.risk == ToolRisk.Normal) score += 2
        return score
    }

    private fun searchAliases(metadata: ToolMetadata): List<String> = buildList {
        val name = metadata.name
        val category = metadata.category
        when {
            name == "screen_screenshot" -> addAll(listOf("截图", "截屏", "屏幕截图", "看屏幕", "screenshot"))
            name == "screen_read_ui" -> addAll(listOf("读屏幕", "读取屏幕", "ui 树", "UI 树", "当前页面", "看页面"))
            name == "screen_run_goal" -> addAll(
                listOf(
                    "jev", "Jev", "无障碍", "accessibility", "批量", "batch",
                    "目标", "goal", "屏幕", "screen", "屏幕自动化", "screen automation",
                ),
            )
            name.startsWith("screen_click") || name.startsWith("screen_tap") -> addAll(listOf("点击", "点一下", "点击屏幕", "tap"))
            name.startsWith("screen_") -> addAll(listOf("屏幕", "手机屏幕", "滑动", "输入"))
        }
        if (name.startsWith("wm_") || category.contains("webmount")) {
            addAll(listOf("网页", "浏览器", "webview", "WebView", "webmount", "打开网页", "点击网页", "读取网页"))
        }
        when (name) {
            "wm_observe" -> addAll(listOf("观察网页", "页面状态", "网页摘要", "网页节点"))
            "wm_visual_snapshot", "wm_visual_read" -> addAll(listOf("网页截图", "读图", "视觉读取", "图片识别", "看网页图片"))
            "wm_network_inspect", "wm_fetch_replay" -> addAll(listOf("网络请求", "接口", "XHR", "fetch", "重放请求"))
        }
        if (name.startsWith("feishu_docs_") || category.contains("feishu")) {
            addAll(listOf("飞书", "云文档", "飞书云文档", "wiki", "知识库", "文档", "表格", "会议纪要"))
        }
        if (name.startsWith("subagent_")) {
            addAll(listOf("子代理", "subagent", "副 agent", "副代理"))
        }
        if (name.startsWith("model_council_")) {
            addAll(listOf("议会", "多模型", "council", "模型会议"))
        }
        if (name.startsWith("file_")) {
            addAll(listOf("文件", "工作区", "搜索文件", "读文件", "写文件"))
        }
        if (name.startsWith("terminal_")) {
            addAll(listOf("终端", "命令", "脚本", "运行命令", "terminal", "ssh", "SSH", "远程服务器"))
        }
        if (name.startsWith("mcp_") || category == "mcp") {
            addAll(listOf("mcp", "MCP", "外部工具"))
        }
        if (name.startsWith("provider_") || name == "settings_set_model_slot") {
            addAll(listOf("配置提供商", "提供商", "provider", "API Key", "api key", "密钥", "默认模型", "模型槽位", "刷新模型列表", "模型列表", "provider 配置", "模型设置"))
        }
        if (name.startsWith("theme_pack_")) {
            addAll(listOf("主题", "生成主题", "修改主题", "微调主题", "换肤", "配色", "外观", "试穿", "theme", "appearance", "skin"))
        }
        if (name.startsWith("agent_soul_")) {
            addAll(listOf("形象人设", "人设", "角色", "性格", "称呼", "口吻", "soul", "persona"))
        }
        if (name.startsWith("bot_")) {
            addAll(listOf("专职助手", "专职bot", "小助手", "机器人", "bot", "多助手", "协作", "分身"))
            when (name) {
                "miniapp_list" -> addAll(listOf("小应用", "账簿"))
                "miniapp_read" -> addAll(listOf("查账", "小应用数据", "小应用源码"))
                "miniapp_data_write" -> addAll(listOf("记账", "改账", "更新小应用数据"))
                "miniapp_update" -> addAll(listOf("修改小应用", "更新界面"))
                "miniapp_bind" -> addAll(listOf("绑定小应用", "授权助手"))
                "bot_set_avatar" -> addAll(listOf("助手头像", "更换头像", "恢复默认头像"))
                "app_config" -> addAll(listOf("设置", "模型", "思考等级", "朗读", "隐私", "巡检", "同步"))
                "data_manage" -> addAll(listOf("待办", "动态", "便签", "专职助手", "设备改名", "归档", "恢复"))
                "bot_create" -> addAll(listOf("创建助手", "新建助手", "创建bot", "新建bot"))
                "bot_list" -> addAll(listOf("助手列表", "查看助手", "bot列表"))
                "bot_send_message" -> addAll(listOf("给助手发消息", "转告助手", "派活", "bot发消息"))
            }
        }
        if (name.startsWith("todo_")) {
            addAll(listOf("待办", "任务清单", "事项", "备忘", "建议", "回顾", "todo", "task", "inbox"))
            when (name) {
                "todo_add" -> addAll(listOf("添加待办", "记待办", "记录任务", "新增建议", "记录回顾"))
                "todo_complete" -> addAll(listOf("完成待办", "勾选待办", "办结任务", "标记完成"))
                "todo_list" -> addAll(listOf("查看待办", "待办列表", "列出待办", "回顾任务"))
            }
        }
        if (name == "leave_note") {
            addAll(listOf("便签", "留言", "留便签", "动态", "发现", "提醒卡", "note", "sticky note", "leave note"))
        }
        when (name) {
            "send_to_chat" -> addAll(listOf("发图", "发截图", "发到对话", "发给我看", "展示图片", "发文件", "聊天图片", "send image", "send file", "show screenshot"))
            "save_to_gallery" -> addAll(listOf("保存相册", "存相册", "存到相册", "保存图片", "保存截图", "导出相册", "save photo", "save gallery", "gallery"))
            "save_to_downloads" -> addAll(listOf("保存下载", "存到下载", "导出文件", "下载目录", "save downloads", "export file"))
            "view_image" -> addAll(listOf("看图", "查看图片", "看相册", "读图", "识图", "inspect image", "view photo"))
            "share_file" -> addAll(listOf("分享文件", "分享图片", "分享截图", "发给微信", "转发", "share"))
            "ocr_image" -> addAll(listOf("文字识别", "图片文字", "提取文字", "ocr", "OCR"))
            "media_search" -> addAll(listOf("找照片", "搜相册", "查相册", "相册图片", "找图片", "search photos", "gallery"))
        }
        if (name.startsWith("cron_task_")) {
            addAll(
                listOf(
                    "主动任务", "定时任务", "定时提醒", "计划任务", "周期任务", "闹钟任务",
                    "每天提醒", "定时执行", "定时汇报", "晨报", "简报", "复盘",
                    "cron", "schedule", "scheduled task", "proactive", "recurring",
                ),
            )
            when (name) {
                "cron_task_list" -> addAll(listOf("查看定时任务", "列出定时任务", "定时任务列表"))
                "cron_task_create" -> addAll(listOf("新建定时任务", "创建定时任务", "设置定时任务", "添加定时任务", "设个定时任务"))
                "cron_task_update" -> addAll(listOf("修改定时任务", "更新定时任务", "暂停定时任务", "开启定时任务", "关闭定时任务"))
                "cron_task_delete" -> addAll(listOf("删除定时任务", "移除定时任务", "取消定时任务"))
                "cron_task_run_now" -> addAll(listOf("立即运行定时任务", "立刻执行定时任务", "手动运行定时任务", "run now"))
            }
        }
        if (name.startsWith("proactive_checkin_")) {
            addAll(
                listOf(
                    "主动任务", "自动巡检", "自驱心跳", "定时巡检", "后台巡检", "主动巡检", "定期巡检",
                    "心跳", "免打扰", "静默时段", "每日上限", "电量保护", "巡检指令", "巡检频率",
                    "proactive", "check-in", "checkin", "heartbeat", "auto check-in", "schedule",
                ),
            )
            when (name) {
                "proactive_checkin_status" -> addAll(listOf("查看自动巡检", "巡检状态", "自动巡检状态", "心跳状态"))
                "proactive_checkin_configure" -> addAll(listOf("打开自动巡检", "开启自动巡检", "关闭自动巡检", "设置自动巡检", "配置自动巡检", "修改自动巡检", "调整自动巡检"))
                "proactive_checkin_run_now" -> addAll(listOf("立即巡检", "马上巡检", "立即运行自动巡检", "触发自动巡检", "手动巡检", "run now"))
            }
        }
    }

    private fun ScoredTool.toJson(): JsonObject = buildJsonObject {
        put("name", metadata.name)
        put("category", metadata.category)
        put("description", tool.description.take(360))
        put("score", score)
        put("mutates", metadata.mutates)
        put("sensitive_read", metadata.sensitiveRead)
        put("needs_approval", metadata.needsApproval)
        put("allows_auto_approval", metadata.autoApprovable)
        put("risk", metadata.risk.name.lowercase(Locale.ROOT))
        put("output_budget_chars", metadata.outputBudgetChars)
        put("schema", tool.parameters()?.toString().orEmpty())
    }

    private data class ScoredTool(
        val metadata: ToolMetadata,
        val tool: Tool,
        val score: Int,
    )
}

class ToolExposureState private constructor(
    private var allTools: List<Tool>,
    private val lazyMode: Boolean,
    initialExposedNames: Set<String>,
    private val dynamicProviders: List<() -> List<Tool>>,
) {
    private var toolsByName = allTools.associateBy { it.name }
    private var lastDynamicNames: Set<String> =
        allTools.map { it.name }.filterTo(mutableSetOf()) { it.startsWith("plugin__") }
    private val exposedNames = initialExposedNames.toMutableSet()

    val enabled: Boolean
        get() = lazyMode

    fun toolsForStep(): List<Tool> =
        if (!lazyMode) allTools else allTools.filter { it.name in exposedNames }

    /** Refreshes dynamic catalogs without exposing newly-added tools implicitly. */
    fun refreshDynamicTools() {
        if (dynamicProviders.isEmpty()) return
        val dynamicTools = dynamicProviders.flatMap { provider ->
            runCatching { provider() }.getOrDefault(emptyList())
        }
        val merged = LinkedHashMap<String, Tool>()
        allTools.forEach { tool ->
            if (tool.name !in lastDynamicNames) merged[tool.name] = tool
        }
        dynamicTools.forEach { tool -> merged[tool.name] = tool }
        allTools = merged.values.toList()
        toolsByName = allTools.associateBy { it.name }
        lastDynamicNames = dynamicTools.mapTo(linkedSetOf()) { it.name }
    }

    fun exposeToolNames(names: Iterable<String>) {
        if (!lazyMode) return
        names
            .filter { it in toolsByName }
            .forEach { exposedNames += it }
    }

    fun observeExecutedTools(executedTools: List<UIMessagePart.Tool>) {
        if (!lazyMode) return
        val expandedNames = executedTools
            .filter { it.toolName == TOOL_SEARCH_TOOL_NAME }
            .flatMap { it.expandedToolNames() }
        // An import and search can share a single batch. Only a real definition returned
        // by the next round's provider can make a discovered plugin callable.
        expandedNames.filterTo(exposedNames) { it.startsWith("plugin__") }
        exposeToolNames(expandedNames)
    }

    /**
     * Restores recently expanded/used non-resident tools from the current conversation's
     * recent assistant turns so follow-up turns do not immediately fail `tool_lookup`.
     *
     * Tools that are no longer present in [allTools] or disallowed by [isToolAllowed]
     * (e.g. disabled capabilities or narrowed profiles) are filtered out. Emitted tool
     * ordering remains deterministic because [toolsForStep] filters [allTools] in place.
     */
    fun restoreFromHistory(
        messages: List<UIMessage>,
        maxHistoryTurns: Int = TOOL_SEARCH_CARRYOVER_HISTORY_TURNS,
        maxCarriedTools: Int = TOOL_SEARCH_CARRYOVER_MAX_TOOLS,
        isToolAllowed: (Tool) -> Boolean = { true },
    ) {
        if (!lazyMode || maxCarriedTools <= 0 || messages.isEmpty()) return
        val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
        val currentTurnAssistants = if (lastUserIndex >= 0 && lastUserIndex + 1 < messages.size) {
            messages.subList(lastUserIndex + 1, messages.size)
                .filter { it.role == MessageRole.ASSISTANT }
        } else {
            emptyList()
        }
        val priorAssistants = if (maxHistoryTurns > 0) {
            val historyScope = if (lastUserIndex >= 0) messages.subList(0, lastUserIndex) else messages
            historyScope
                .filter { it.role == MessageRole.ASSISTANT }
                .takeLast(maxHistoryTurns)
        } else {
            emptyList()
        }

        val carried = LinkedHashSet<String>()
        val recentAssistants = (priorAssistants + currentTurnAssistants).asReversed()
        for (message in recentAssistants) {
            for (tool in message.getTools().asReversed()) {
                if (!tool.isExecuted || tool.approvalState is ToolApprovalState.Denied || tool.isFailedCarryoverToolOutput()) {
                    continue
                }
                val candidateNames = if (tool.toolName == TOOL_SEARCH_TOOL_NAME) {
                    tool.expandedToolNames()
                } else {
                    listOf(tool.toolName)
                }
                for (name in candidateNames) {
                    if (name in exposedNames || name in carried) continue
                    val toolDef = toolsByName[name] ?: continue
                    if (!isToolAllowed(toolDef)) continue
                    carried += name
                    if (carried.size >= maxCarriedTools) {
                        exposedNames.addAll(carried)
                        return
                    }
                }
            }
        }
        exposedNames.addAll(carried)
    }

    companion object {
        fun from(tools: List<Tool>): ToolExposureState {
            val toolCount = tools.count { it.name !in DISCOVERY_UTILITY_TOOLS }
            val hasSearch = tools.any { it.name == TOOL_SEARCH_TOOL_NAME }
            if (toolCount <= TOOL_SEARCH_AUTO_THRESHOLD || !hasSearch) {
                return ToolExposureState(
                    tools,
                    lazyMode = false,
                    initialExposedNames = tools.map { it.name }.toSet(),
                    dynamicProviders = tools.mapNotNull { it.dynamicToolsProvider },
                )
            }
            val registry = runCatching { ToolRegistry.from(tools) }.getOrNull()
            val initial = tools.filter { tool ->
                isResidentTool(tool.name, registry?.metadataFor(tool.name)?.category)
            }.map { it.name }.toSet()
            return ToolExposureState(
                tools,
                lazyMode = true,
                initialExposedNames = initial,
                dynamicProviders = tools.mapNotNull { it.dynamicToolsProvider },
            )
        }

        fun isResidentTool(name: String, category: String?): Boolean = when {
            name in DISCOVERY_UTILITY_TOOLS -> true
            name in RESIDENT_EXACT_TOOLS -> true
            name.startsWith("subagent_") -> true
            name in RESIDENT_MODEL_COUNCIL_TOOLS -> true
            name.startsWith("agent_task_") -> name in setOf("agent_task_list", "agent_task_read")
            category == "context" -> name in RESIDENT_CONTEXT_TOOLS
            else -> false
        }

        private val DISCOVERY_UTILITY_TOOLS = setOf(
            TOOL_SEARCH_TOOL_NAME,
            "tools_list",
            "tool_policy_explain",
        )

        private val RESIDENT_EXACT_TOOLS = setOf(
            "get_time_info",
            "get_current_location",
            "ask_user",
            "permissions_status",
            "agent_runtime_status",
            "jev_status",
            "agent_soul_get",
            "agent_soul_update",
            SEND_VOICE_MESSAGE, MEDIA_PLAYBACK, VOICE_CALL_TOOL_NAME, SET_VOICE_COMPANION, GET_VOICE_COMPANION,
            "react_to_message", "quote_reply", CLOUD_STORYLINE_MANAGE,
            "miniapp_list",
            "bot_create", "bot_set_avatar",
            "bot_list",
            "bot_send_message",
            "todo_add",
            "todo_complete",
            "todo_list",
            "leave_note",
            "file_list",
            "file_read",
            "file_write",
            "file_edit",
            "file_search",
            "file_move",
            "terminal_execute",
            "terminal_job_start",
            "terminal_job_read",
            "terminal_job_wait",
            "terminal_job_stop",
            "terminal_session_start",
            "terminal_session_exec",
            "terminal_session_read",
            "terminal_session_stop",
            "mcp_list",
            "mcp_call_tool",
            "generate_image",
            "send_to_chat",
            "save_to_gallery",
            "view_image",
        )

        private val RESIDENT_CONTEXT_TOOLS = setOf(
            "conversation_context_status",
            "conversation_search",
            "conversation_expand",
        )

        private val RESIDENT_MODEL_COUNCIL_TOOLS = setOf(
            "model_council_status",
            "model_council_start",
            "model_council_read",
            "model_council_wait",
            "model_council_cancel",
        )
    }
}

private fun UIMessagePart.Tool.expandedToolNames(): List<String> =
    output.filterIsInstance<UIMessagePart.Text>().flatMap { part ->
        runCatching {
            val payload = toolSearchJson.parseToJsonElement(part.text) as? JsonObject
                ?: return@runCatching emptyList()
            val names = payload["expanded_tools"] as? JsonArray ?: return@runCatching emptyList()
            names.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        }.getOrDefault(emptyList())
    }

private val CARRYOVER_FAILED_STATUSES = setOf(
    "failed",
    "error",
    "denied",
    "timed_out",
    "interrupted",
    "policy_denied",
    "disabled",
    "busy",
    "stale_snapshot",
    "cancelled",
    "rejected",
    "no_scope",
)

private fun UIMessagePart.Tool.isFailedCarryoverToolOutput(): Boolean =
    output.filterIsInstance<UIMessagePart.Text>().any { part ->
        val payload = runCatching { toolSearchJson.parseToJsonElement(part.text) as? JsonObject }.getOrNull()
            ?: return@any false
        val status = (payload["status"] as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ROOT)
        val error = (payload["error"] as? JsonPrimitive)?.contentOrNull
        val failed = (payload["failed"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == true
        val successFalse = (payload["success"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == false
        val exitCode = (payload["exit_code"] as? JsonPrimitive)?.intOrNull
        !error.isNullOrBlank() ||
            failed ||
            successFalse ||
            (exitCode != null && exitCode != 0) ||
            status in CARRYOVER_FAILED_STATUSES
    }

private fun Tool.schemaFootprintChars(): Int =
    name.length + description.length + (parameters()?.toString()?.length ?: 0)

private fun stringProp(description: String) = buildJsonObject {
    put("type", "string")
    put("description", description)
}
