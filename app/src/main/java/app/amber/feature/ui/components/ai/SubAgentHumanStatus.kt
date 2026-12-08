package app.amber.feature.ui.components.ai

import app.amber.ai.ui.UIMessagePart
import app.amber.feature.subagent.SubAgentRunStatus

/**
 * Maps raw runtime statuses, tool names, or engineering step strings into
 * lively 3–8 character plain-language Chinese phrases for the pixel activity rail.
 */
object SubAgentHumanStatus {
    private val defaultRunningPhrases = listOf(
        "正在查资料…",
        "忙活任务中…",
        "整理思路中…",
        "核对信息中…",
    )

    private val semanticRules: List<Pair<List<String>, String>> = listOf(
        listOf("web_search", "search_web", "tavily", "serp", "search", "query", "搜索", "检索", "查资料", "查找") to "正在查资料…",
        listOf("wm_", "web_fetch", "scrape_web", "fetch_url", "open_url", "browser", "browse", "网页", "页面", "浏览", "核对") to "翻网页核对中…",
        listOf("memory_", "episode", "session_read", "session_expand", "file_read", "read_file", "history", "记忆", "回忆", "翻记录", "读取") to "翻旧记录中…",
        listOf("phone_", "device_", "virtual_display", "tap", "swipe", "screen", "手机", "屏幕", "虚拟屏") to "操控页面中…",
        listOf("calendar", "eventkit", "mail", "email", "reminder", "contact", "日程", "邮件", "提醒", "备忘") to "翻日程邮件中…",
        listOf("bash", "shell", "ssh_", "terminal", "exec", "compile", "test", "code", "代码", "脚本", "终端") to "跑命令验证中…",
        listOf("write", "edit", "save", "summary", "draft", "organize", "report", "整理", "汇总", "总结", "撰写") to "整理结果中…",
        listOf("image", "vision", "ocr", "photo", "图片", "识图") to "看图辨认中…",
        listOf("subagent", "spawn_agent", "followup_task", "council", "议会", "协同") to "拉帮手商量中…",
        listOf("mcp_", "skill", "plugin", "tool") to "调工具忙活中…",
    )

    private val stepNoisePatterns = listOf(
        Regex("""第\s*[\d一二三四五六七八九十百]+\s*(?:/\s*\d+\s*)?步[:：·\s]*"""),
        Regex("""\bstep\s*\d+(?:\s*/\s*\d+)?[:：·\s]*""", RegexOption.IGNORE_CASE),
        Regex("""\b\d+\s*/\s*\d+\b[:：·\s]*"""),
    )

    private val forbiddenChars = setOf('_', ':', '/', '\\', '{', '}', '[', ']', '(', ')', '<', '>', '|', '"', '\'', '`')

    fun latestRunningToolName(parts: List<UIMessagePart>): String? =
        parts.asReversed().firstNotNullOfOrNull { part ->
            (part as? UIMessagePart.Tool)?.takeUnless { it.isExecuted }?.toolName
        }

    fun phrase(
        status: SubAgentDockStatus,
        rawDetail: String? = null,
        latestToolOrStep: String? = null,
        identity: String = "",
    ): String = when (status) {
        SubAgentDockStatus.COMPLETED -> "刚交卷"
        SubAgentDockStatus.FAILED -> "遇到点状况"
        SubAgentDockStatus.TIMED_OUT -> "超时收队了"
        SubAgentDockStatus.CANCELLED -> "先撤回了"
        SubAgentDockStatus.INTERRUPTED -> "中途暂停了"
        SubAgentDockStatus.APPROVAL_REQUIRED -> "等你点个头"
        SubAgentDockStatus.QUEUED -> {
            val combined = "${latestToolOrStep.orEmpty()} ${rawDetail.orEmpty()}".lowercase()
            when {
                "恢复" in combined || "resum" in combined -> "准备接着干"
                "外部" in combined || "external" in combined -> "等那边回信"
                "确认" in combined || "unknown" in combined -> "核对结果中"
                else -> "排队准备中…"
            }
        }
        SubAgentDockStatus.RUNNING -> runningPhrase(rawDetail, latestToolOrStep, identity)
    }

    fun phrase(
        status: SubAgentRunStatus,
        rawDetail: String? = null,
        latestToolOrStep: String? = null,
        identity: String = "",
    ): String = phrase(
        status = when (status) {
            SubAgentRunStatus.RUNNING -> SubAgentDockStatus.RUNNING
            SubAgentRunStatus.APPROVAL_REQUIRED -> SubAgentDockStatus.APPROVAL_REQUIRED
            SubAgentRunStatus.COMPLETED -> SubAgentDockStatus.COMPLETED
            SubAgentRunStatus.FAILED -> SubAgentDockStatus.FAILED
            SubAgentRunStatus.CANCELLED -> SubAgentDockStatus.CANCELLED
            SubAgentRunStatus.TIMED_OUT -> SubAgentDockStatus.TIMED_OUT
            SubAgentRunStatus.INTERRUPTED -> SubAgentDockStatus.INTERRUPTED
        },
        rawDetail = rawDetail,
        latestToolOrStep = latestToolOrStep,
        identity = identity,
    )

    private fun runningPhrase(
        rawDetail: String?,
        latestToolOrStep: String?,
        identity: String,
    ): String {
        val candidates = listOfNotNull(latestToolOrStep, rawDetail)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        for (candidate in candidates) {
            val cleaned = stripStepCounterNoise(candidate)
            if (isCleanShortChinesePhrase(cleaned)) return cleaned
            mappedSemanticPhrase(cleaned)?.let { return it }
        }

        val seed = identity.encodeToByteArray().fold(0) { acc, b -> acc * 31 + (b.toInt() and 0xFF) }
        val index = kotlin.math.abs(seed) % defaultRunningPhrases.size
        return defaultRunningPhrases[index]
    }

    private fun mappedSemanticPhrase(raw: String): String? {
        val lower = raw.lowercase()
        for ((needles, label) in semanticRules) {
            if (needles.any { it in lower }) return label
        }
        return null
    }

    private fun stripStepCounterNoise(raw: String): String {
        var cleaned = raw
        for (pattern in stepNoisePatterns) {
            cleaned = cleaned.replace(pattern, "")
        }
        return cleaned.trim()
    }

    private fun isCleanShortChinesePhrase(text: String): Boolean {
        if (text.length !in 2..8) return false
        if (text.any { it in forbiddenChars }) return false
        if (text.any { it.code < 128 && it.isLetterOrDigit() }) return false
        return text.any { ch ->
            val code = ch.code
            code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
        }
    }
}

/**
 * Formats compact stacked pixel-avatar return capsule headlines for consecutive
 * returned subagent reports (`>= 2` items).
 */
object SubAgentReturnBatchFormatter {
    fun previewNames(displayNames: List<String>, limit: Int = 2): List<String> {
        if (limit <= 0) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = ArrayList<String>(limit)
        for (raw in displayNames) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || !seen.add(trimmed)) continue
            result.add(trimmed)
            if (result.size == limit) break
        }
        return result
    }

    fun stackedAvatarIdentities(identities: List<String>, limit: Int = 4): List<String> {
        if (limit <= 0) return emptyList()
        return identities.take(limit)
    }

    fun expandedTitle(displayNames: List<String>): String {
        if (displayNames.isEmpty()) return ""
        val names = previewNames(displayNames, limit = 2)
        if (displayNames.size == 1) {
            val name = names.firstOrNull() ?: "帮手"
            return "${name}已归队"
        }
        val joined = names.joinToString("、")
        return if (displayNames.size > names.size) {
            "${joined}等 ${displayNames.size} 位帮手已归队"
        } else {
            "$joined ${displayNames.size} 位帮手已归队"
        }
    }

    fun headline(displayNames: List<String>): String {
        val base = expandedTitle(displayNames)
        if (base.isEmpty()) return ""
        return "$base · 查看过程"
    }
}
