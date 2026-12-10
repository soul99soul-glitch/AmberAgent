package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.ui.UIMessage
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.safety.isSensitiveMemoryContent
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.settings.findProvider
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.resolveTaskChatModel
import app.amber.feature.todo.PersonalTodoKind
import app.amber.feature.todo.PersonalTodoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

internal const val MAX_VOICE_CALL_DIGEST_KEY_POINTS = 8
internal const val VOICE_DIGEST_SINGLE_PASS_CHAR_LIMIT = 12_000
internal const val VOICE_DIGEST_MAP_CHUNK_CHAR_LIMIT = 9_500
private const val VOICE_DIGEST_SINGLE_TIMEOUT_MS = 18_000L
private const val VOICE_DIGEST_CHUNK_TIMEOUT_MS = 14_000L
private const val VOICE_DIGEST_TOTAL_TIMEOUT_MS = 60_000L
private const val MAX_DIGEST_TODOS = 5
private const val MAX_DIGEST_MEMORIES = 5

private val voiceSecretTerms = Regex(
    """api[ _-]?key|access[ _-]?token|refresh[ _-]?token|secret[ _-]?key|密钥|私钥|验证码""",
    RegexOption.IGNORE_CASE,
)
private val voiceCredentialFragment = Regex("""\p{Nd}{4,}|[A-Za-z0-9+/=_-]{16,}""")

internal fun isSensitiveVoiceContext(text: String): Boolean =
    isSensitiveMemoryContent(text) || voiceSecretTerms.containsMatchIn(text)

data class VoiceCallPostCallDigestResult(
    val keyPoints: List<String> = emptyList(),
    val todos: List<String> = emptyList(),
    val memories: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = keyPoints.isEmpty() && todos.isEmpty() && memories.isEmpty()
}

/**
 * Lightweight LLM text-completion seam for full-call post-call summarization.
 */
fun interface VoiceCallDigestLlmClient {
    suspend fun complete(
        conversationId: Uuid,
        prompt: String,
        maxTokens: Int,
    ): String?
}

/**
 * Production lightweight helper-model client for voice call digests.
 * Reuses the configured lightweight/task chat model (falling back to the current chat model),
 * with reasoning disabled.
 */
class ProviderVoiceCallDigestLlmClient(
    private val settingsStore: SettingsAggregator,
    private val providerCatalog: ProviderCatalog,
) : VoiceCallDigestLlmClient {
    override suspend fun complete(
        conversationId: Uuid,
        prompt: String,
        maxTokens: Int,
    ): String? {
        val settings = settingsStore.settingsFlow.first()
        val model = settings.resolveTaskChatModel(settings.suggestionModelId) ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        val handler = providerCatalog.text(provider)
        val result = handler.complete(
            providerSetting = provider,
            messages = listOf(UIMessage.user(prompt)),
            params = TextGenerationParams(
                model = model,
                temperature = 0.2f,
                maxTokens = maxTokens,
                reasoningLevel = ReasoningLevel.OFF,
                customHeaders = model.customHeaders,
                customBody = model.customBodies,
                sessionId = "voice-digest-$conversationId",
            ),
        )
        return result.choices.firstOrNull()?.message?.toText()?.trim()
    }
}

/**
 * Pure-Kotlin post-call digest extractor for voice call transcripts:
 * - Distills 2–8 concise bullet key points covering opening/middle/ending of the call
 * - Extracts casual spoken todos ("待会儿记得… / 明天要… / 别忘了…")
 * - Extracts long-term personal preferences & stable facts ("我喜欢… / 我不吃… / 以后叫我…")
 *
 * Only runs when the call has genuine dialogue content, filters sensitive data, and deduplicates.
 */
object VoiceCallPostCallExtractor {
    private val todoPattern = Regex(
        """(?:^|[。！？!?，,;；])\s*(?:我)?\s*(待会儿|待会|回头|一会儿|一会|今天|今晚|明天|后天|下周|周末|晚点)?\s*(?:要记得|记得|别忘了|别忘|提醒我|帮我记一下|记个待办|记一下待办|得去|要去|需要去|todo|remind me to|don't forget to)\s*([^。！？!?，,;；\n]{3,42})""",
        RegexOption.IGNORE_CASE,
    )
    private val testCallPhrases = setOf(
        "你好", "你好你好", "喂喂喂", "能听见吗", "听得见吗", "能听到吗", "听得到吗", "测试通话", "测试一下",
        "hello", "hellothere", "canyouhearme", "testing",
    )

    private val memoryPatterns = listOf(
        Regex("(我(?:平时|一般|比较|最|以后)?(?:喜欢|不喜欢|爱吃|不爱吃|不吃|忌口|习惯|讨厌|偏好|常用|住在|在[^，,。]+工作|对[^，,。]+过敏)[^。！？!?，,;；\\n]{2,42})"),
        Regex("(以后(?:直接)?叫我[^。！？!?，,;；\\n]{1,24})"),
        Regex("(以后回复我[^。！？!?，,;；\\n]{2,36})"),
        Regex("(我的(?:名字|生日|邮箱|城市|职业|习惯|偏好)是[^。！？!?，,;；\\n]{2,36})"),
    )

    private val fillerPrefixes = listOf(
        "那个", "就是", "然后", "其实", "嗯", "啊", "喂", "你好", "好的", "行吧", "对了",
    )

    fun hasGenuineConversation(lines: List<VoiceCallTranscriptLine>): Boolean =
        lines.any { line ->
            val cleaned = cleanSentence(line.text)
            val key = normalizeKey(cleaned)
            line.role == MessageRole.USER && key.length >= 3 &&
                key !in testCallPhrases && !VoiceBargeInPolicy.isLightweightBackchannel(cleaned)
        }

    /**
     * Dynamically scales key-point budget based on call turn count & duration:
     * - Short calls: 2–4 points
     * - Medium calls: 4–6 points
     * - Long calls: 4–8 points
     */
    fun targetKeyPointRange(turnCount: Int, durationSeconds: Int): IntRange = when {
        turnCount >= 12 || durationSeconds >= 480 -> 4..MAX_VOICE_CALL_DIGEST_KEY_POINTS
        turnCount >= 6 || durationSeconds >= 180 -> 3..6
        else -> 2..4
    }

    fun extract(
        lines: List<VoiceCallTranscriptLine>,
        agentName: String = "Amber",
        durationSeconds: Int = 0,
    ): VoiceCallPostCallDigestResult {
        if (!hasGenuineConversation(lines)) {
            return VoiceCallPostCallDigestResult()
        }

        val todos = extractTodos(lines)
        val memories = extractMemories(lines)
        val maxKeyPoints = targetKeyPointRange(countVoiceCallTurns(lines), durationSeconds).last
        val keyPoints = extractKeyPoints(lines, agentName, maxPoints = maxKeyPoints)

        return VoiceCallPostCallDigestResult(
            keyPoints = keyPoints,
            todos = todos,
            memories = memories,
        )
    }

    internal fun extractKeyPoints(
        lines: List<VoiceCallTranscriptLine>,
        agentName: String,
        maxPoints: Int = 4,
    ): List<String> {
        val targetCount = maxPoints.coerceIn(2, MAX_VOICE_CALL_DIGEST_KEY_POINTS)
        val candidates = mutableListOf<String>()
        val seenKeys = mutableSetOf<String>()
        val resolvedAgent = agentName.trim().ifEmpty { "Amber" }

        for (line in lines) {
            val cleaned = cleanSentence(line.text)
            if (cleaned.length < 3 || isSensitiveVoiceContext(cleaned) ||
                VoiceBargeInPolicy.isLightweightBackchannel(cleaned)
            ) continue
            val firstClause = cleaned
                .split(Regex("[。！？!?\\n]+"))
                .map { it.trim() }
                .firstOrNull { it.length >= 4 }
                ?: cleaned
            val clipped = clipBullet(firstClause, maxChars = 42)
            val dedupKey = normalizeKey(clipped)
            if (dedupKey.isEmpty() || !seenKeys.add(dedupKey)) continue

            val prefix = if (line.role == MessageRole.USER) "讨论：" else "${resolvedAgent}："
            candidates.add("$prefix$clipped")
        }

        if (candidates.size <= targetCount) {
            return candidates
        }
        return sampleUniformlyAcrossCall(candidates, targetCount)
    }

    /**
     * Uniformly samples indices across [items] so opening (0), middle, and closing (lastIndex)
     * are always represented instead of truncating to only the first few utterances.
     */
    internal fun <T> sampleUniformlyAcrossCall(items: List<T>, count: Int): List<T> {
        if (items.size <= count || count <= 0) return items.take(count.coerceAtLeast(0))
        if (count == 1) return listOf(items.first())
        val lastIndex = items.lastIndex
        val pickedIndices = linkedSetOf<Int>()
        for (i in 0 until count) {
            val idx = ((i.toDouble() * lastIndex) / (count - 1)).roundToInt().coerceIn(0, lastIndex)
            pickedIndices.add(idx)
        }
        return pickedIndices.map { items[it] }
    }

    private fun extractTodos(lines: List<VoiceCallTranscriptLine>): List<String> {
        val results = mutableListOf<String>()
        val seenKeys = mutableSetOf<String>()
        for (line in lines) {
            if (line.role != MessageRole.USER) continue
            val text = line.text.trim()
            if (text.length < 5) continue
            val sensitiveSource = isSensitiveVoiceContext(text)
            for (match in todoPattern.findAll(text)) {
                val action = cleanTodoCandidate(match.groupValues[2])
                if (action.length !in 3..42 || isSensitiveVoiceContext(action) ||
                    (sensitiveSource && voiceCredentialFragment.containsMatchIn(action))
                ) continue
                val time = match.groupValues[1]
                val title = if (time.isEmpty()) action else "$time $action"
                if (seenKeys.add(normalizeKey(title))) results.add(title)
                if (results.size >= MAX_DIGEST_TODOS) return results
            }
        }
        return results
    }

    private fun extractMemories(lines: List<VoiceCallTranscriptLine>): List<String> {
        val results = mutableListOf<String>()
        val seenKeys = mutableSetOf<String>()
        for (line in lines) {
            if (line.role != MessageRole.USER) continue
            val text = line.text.trim()
            if (text.length < 5) continue
            val sensitiveSource = isSensitiveVoiceContext(text)
            for (pattern in memoryPatterns) {
                pattern.findAll(text).forEach { match ->
                    val cleaned = cleanSentence(match.groupValues.getOrNull(1).orEmpty())
                    if (cleaned.length >= 4 && !isSensitiveVoiceContext(cleaned) &&
                        !(sensitiveSource && voiceCredentialFragment.containsMatchIn(cleaned))
                    ) {
                        val candidate = cleaned.take(60)
                        val key = normalizeKey(candidate)
                        if (key.isNotEmpty() && seenKeys.add(key)) {
                            results.add(candidate)
                            if (results.size >= MAX_DIGEST_MEMORIES) return results
                        }
                    }
                }
            }
        }
        return results
    }

    private fun cleanTodoCandidate(raw: String): String {
        var s = raw
            .trim()
            .trimStart('，', ',', '：', ':', '、', '去', '要', '把')
            .trimEnd('。', '！', '？', '!', '?', '，', ',', '啊', '呀', '哦', '哈', '吧', '呢')
            .trim()
        if (s.startsWith("一下")) s = s.removePrefix("一下").trim()
        return s
    }

    internal fun cleanSentence(raw: String): String {
        var s = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        for (prefix in fillerPrefixes) {
            if (s.startsWith("$prefix，") || s.startsWith("$prefix,") || s.startsWith("$prefix ")) {
                s = s.substring(prefix.length + 1).trim()
            }
        }
        return s
    }

    internal fun clipBullet(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take(maxChars - 1).trimEnd() + "…"

    internal fun normalizeKey(text: String): String = text
        .trim()
        .replace(Regex("[\\s，。！？、；：,.!?;:\"'“”‘’]+"), "")
        .lowercase(Locale.ROOT)
}

/**
 * Full-call voice digest generator:
 * 1. Feeds the complete sanitized transcript to the lightweight helper LLM when <= 12,000 chars.
 * 2. Automatically runs time-ordered Map-Reduce chunk summarization for ultra-long calls (> 12,000 chars)
 *    so opening, middle, and closing topics are all preserved.
 * 3. Falls back seamlessly to [VoiceCallPostCallExtractor.extract] (uniform head/mid/tail sampling)
 *    whenever offline, unconfigured, timed out, or unparseable.
 */
object VoiceCallPostCallSummarizer {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Serializable
    private data class LlmDigestPayload(
        val keyPoints: List<String> = emptyList(),
        val todos: List<String> = emptyList(),
        val memories: List<String> = emptyList(),
    )

    suspend fun summarize(
        conversationId: Uuid,
        lines: List<VoiceCallTranscriptLine>,
        agentName: String = "Amber",
        durationSeconds: Int = 0,
        llmClient: VoiceCallDigestLlmClient? = null,
        singlePassCharLimit: Int = VOICE_DIGEST_SINGLE_PASS_CHAR_LIMIT,
        chunkCharLimit: Int = VOICE_DIGEST_MAP_CHUNK_CHAR_LIMIT,
    ): VoiceCallPostCallDigestResult {
        if (!VoiceCallPostCallExtractor.hasGenuineConversation(lines)) {
            return VoiceCallPostCallDigestResult()
        }

        val localFallback = VoiceCallPostCallExtractor.extract(
            lines = lines,
            agentName = agentName,
            durationSeconds = durationSeconds,
        )
        if (llmClient == null) return localFallback

        val formattedLines = formatTranscriptEntries(lines, agentName)
        if (formattedLines.isEmpty()) return localFallback

        val turnCount = countVoiceCallTurns(lines)
        val pointRange = VoiceCallPostCallExtractor.targetKeyPointRange(turnCount, durationSeconds)
        val fullTranscript = formattedLines.joinToString("\n")

        val llmDigest = if (fullTranscript.length <= singlePassCharLimit) {
            runSinglePassSummary(
                conversationId = conversationId,
                transcript = fullTranscript,
                pointRange = pointRange,
                durationSeconds = durationSeconds,
                turnCount = turnCount,
                llmClient = llmClient,
            )
        } else withTimeoutOrNull(VOICE_DIGEST_TOTAL_TIMEOUT_MS) {
            runMapReduceSummary(
                conversationId = conversationId,
                formattedLines = formattedLines,
                pointRange = pointRange,
                durationSeconds = durationSeconds,
                turnCount = turnCount,
                chunkCharLimit = chunkCharLimit,
                llmClient = llmClient,
            )
        }

        if (llmDigest == null || llmDigest.keyPoints.isEmpty()) {
            return localFallback
        }

        return mergeDigestWithLocalFallback(
            llmDigest = llmDigest,
            localFallback = localFallback,
            maxKeyPoints = pointRange.last,
        )
    }

    internal fun formatTranscriptEntries(
        lines: List<VoiceCallTranscriptLine>,
        agentName: String,
    ): List<String> {
        val resolvedAgent = agentName.trim().ifEmpty { "Amber" }
        return lines.mapNotNull { line ->
            val cleaned = line.text
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isEmpty() || isSensitiveVoiceContext(cleaned)) return@mapNotNull null
            val speaker = if (line.role == MessageRole.USER) "我" else resolvedAgent
            val hh = line.createdAt.hour.toString().padStart(2, '0')
            val mm = line.createdAt.minute.toString().padStart(2, '0')
            "[$hh:$mm] $speaker：$cleaned"
        }
    }

    internal fun splitTranscriptIntoChunks(
        formattedLines: List<String>,
        maxChunkChars: Int = VOICE_DIGEST_MAP_CHUNK_CHAR_LIMIT,
    ): List<String> {
        val safeChunkLimit = maxChunkChars.coerceAtLeast(500)
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (line in formattedLines) {
            var start = 0
            while (line.length - start > safeChunkLimit) {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString())
                    current.clear()
                }
                var end = start + safeChunkLimit
                if (line[end - 1].isHighSurrogate() && line[end].isLowSurrogate()) end--
                chunks.add(line.substring(start, end))
                start = end
            }
            if (current.isNotEmpty() && current.length + (line.length - start) + 1 > safeChunkLimit) {
                chunks.add(current.toString())
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(line, start, line.length)
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString())
        }
        return chunks
    }

    private suspend fun runSinglePassSummary(
        conversationId: Uuid,
        transcript: String,
        pointRange: IntRange,
        durationSeconds: Int,
        turnCount: Int,
        llmClient: VoiceCallDigestLlmClient,
    ): VoiceCallPostCallDigestResult? {
        val prompt = buildFullCallDigestPrompt(
            transcript = transcript,
            pointRange = pointRange,
            durationSeconds = durationSeconds,
            turnCount = turnCount,
        )
        val raw = safeComplete(
            conversationId = conversationId,
            prompt = prompt,
            maxTokens = 650,
            timeoutMs = VOICE_DIGEST_SINGLE_TIMEOUT_MS,
            llmClient = llmClient,
        ) ?: return null
        return parseLlmDigestResponse(raw, maxKeyPoints = pointRange.last)
    }

    private suspend fun runMapReduceSummary(
        conversationId: Uuid,
        formattedLines: List<String>,
        pointRange: IntRange,
        durationSeconds: Int,
        turnCount: Int,
        chunkCharLimit: Int,
        llmClient: VoiceCallDigestLlmClient,
    ): VoiceCallPostCallDigestResult? {
        val chunks = splitTranscriptIntoChunks(formattedLines, maxChunkChars = chunkCharLimit)
        if (chunks.isEmpty()) return null
        if (chunks.size == 1) {
            return runSinglePassSummary(
                conversationId = conversationId,
                transcript = chunks.single(),
                pointRange = pointRange,
                durationSeconds = durationSeconds,
                turnCount = turnCount,
                llmClient = llmClient,
            )
        }

        val segmentDigests = mutableListOf<Pair<Int, VoiceCallPostCallDigestResult>>()
        for ((index, chunk) in chunks.withIndex()) {
            val mapPrompt = buildMapChunkPrompt(
                segmentIndex = index + 1,
                totalSegments = chunks.size,
                chunkTranscript = chunk,
            )
            val raw = safeComplete(
                conversationId = conversationId,
                prompt = mapPrompt,
                maxTokens = 420,
                timeoutMs = VOICE_DIGEST_CHUNK_TIMEOUT_MS,
                llmClient = llmClient,
            )
            val parsed = raw?.let { parseLlmDigestResponse(it, maxKeyPoints = 5) }
                ?.takeUnless { it.isEmpty } ?: return null
            segmentDigests.add((index + 1) to parsed)
        }
        if (segmentDigests.isEmpty()) return null

        val reducePrompt = buildReducePrompt(
            segmentDigests = segmentDigests,
            totalSegments = chunks.size,
            pointRange = pointRange,
            durationSeconds = durationSeconds,
            turnCount = turnCount,
        )
        val reducedRaw = safeComplete(
            conversationId = conversationId,
            prompt = reducePrompt,
            maxTokens = 700,
            timeoutMs = VOICE_DIGEST_SINGLE_TIMEOUT_MS,
            llmClient = llmClient,
        )
        val reduced = reducedRaw?.let { parseLlmDigestResponse(it, maxKeyPoints = pointRange.last) }
        if (reduced != null && reduced.keyPoints.isNotEmpty()) {
            return reduced
        }

        // If the reduce call fails, uniformly combine the already-summarized map segments.
        val combinedKeyPoints = dedupeSanitized(
            segmentDigests.flatMap { it.second.keyPoints },
            maxItems = Int.MAX_VALUE,
            maxChars = 64,
        )
        val sampledKeyPoints = VoiceCallPostCallExtractor.sampleUniformlyAcrossCall(
            combinedKeyPoints,
            pointRange.last,
        )
        val combinedTodos = dedupeSanitized(
            segmentDigests.flatMap { it.second.todos },
            maxItems = MAX_DIGEST_TODOS,
            maxChars = 48,
        )
        val combinedMemories = dedupeSanitized(
            segmentDigests.flatMap { it.second.memories },
            maxItems = MAX_DIGEST_MEMORIES,
            maxChars = 64,
        )
        return VoiceCallPostCallDigestResult(
            keyPoints = sampledKeyPoints,
            todos = combinedTodos,
            memories = combinedMemories,
        )
    }

    private suspend fun safeComplete(
        conversationId: Uuid,
        prompt: String,
        maxTokens: Int,
        timeoutMs: Long,
        llmClient: VoiceCallDigestLlmClient,
    ): String? = try {
        withTimeoutOrNull(timeoutMs) {
            llmClient.complete(conversationId, prompt, maxTokens)
        }?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun buildFullCallDigestPrompt(
        transcript: String,
        pointRange: IntRange,
        durationSeconds: Int,
        turnCount: Int,
    ): String = """
        请阅读以下整场语音通话的完整转写（共 $turnCount 轮，时长 ${VoiceCallSummaryFormatter.formatDuration(durationSeconds)}），生成覆盖开场、中段到结尾全部议题的结构化纪要。
        要求：
        1. keyPoints：按主题归纳 ${pointRange.first} 到 ${pointRange.last} 条简洁中文要点（每条 12–48 字），必须覆盖整场通话的所有关键议题与结论，不可只总结开头或结尾几句。
        2. todos：提取用户明确提到的待办事项（0–$MAX_DIGEST_TODOS 条，没有则输出空数组）。
        3. memories：提取用户表达的长期偏好、身份或稳定事实（0–$MAX_DIGEST_MEMORIES 条，没有则输出空数组）。
        4. 严禁输出任何密钥、Token、验证码、密码等敏感信息；不要编造转写中没有的事实。
        5. 只输出合法 JSON，不要 Markdown 代码块或额外解释：
        {"keyPoints":["..."],"todos":[],"memories":[]}

        完整转写：
        $transcript
    """.trimIndent()

    private fun buildMapChunkPrompt(
        segmentIndex: Int,
        totalSegments: Int,
        chunkTranscript: String,
    ): String = """
        这是一场长语音通话的第 $segmentIndex/$totalSegments 段转写。请提炼本段核心议题与结论，不要遗漏重要信息。
        只输出合法 JSON（不要 Markdown 代码块或解释）：
        {"keyPoints":["2到4条本段要点，每条12-45字"],"todos":["本段提到的待办，无则空"],"memories":["本段提到的长期偏好/事实，无则空"]}

        第 $segmentIndex/$totalSegments 段转写：
        $chunkTranscript
    """.trimIndent()

    private fun buildReducePrompt(
        segmentDigests: List<Pair<Int, VoiceCallPostCallDigestResult>>,
        totalSegments: Int,
        pointRange: IntRange,
        durationSeconds: Int,
        turnCount: Int,
    ): String {
        val segmentsText = buildString {
            for ((index, digest) in segmentDigests) {
                appendLine("【第 $index/$totalSegments 段】")
                digest.keyPoints.forEach { appendLine("- 要点：$it") }
                digest.todos.forEach { appendLine("- 待办：$it") }
                digest.memories.forEach { appendLine("- 记忆：$it") }
            }
        }
        return """
            请将以下整场语音通话（共 $turnCount 轮，时长 ${VoiceCallSummaryFormatter.formatDuration(durationSeconds)}）各时间段的分段摘要合并为一份最终全量纪要。
            要求：
            1. keyPoints：按主题合并去重，输出 ${pointRange.first} 到 ${pointRange.last} 条简洁中文要点（每条 12–48 字），完整覆盖开场、中段、结尾全部议题。
            2. todos：合并去重后的待办（最多 $MAX_DIGEST_TODOS 条）。
            3. memories：合并去重后的长期偏好/稳定事实（最多 $MAX_DIGEST_MEMORIES 条）。
            4. 严禁包含密钥、验证码、密码等敏感内容。
            5. 只输出合法 JSON，不要 Markdown 代码块或额外解释：
            {"keyPoints":["..."],"todos":[],"memories":[]}

            各段摘要：
            $segmentsText
        """.trimIndent()
    }

    internal fun parseLlmDigestResponse(
        raw: String,
        maxKeyPoints: Int = MAX_VOICE_CALL_DIGEST_KEY_POINTS,
    ): VoiceCallPostCallDigestResult? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val jsonCandidate = extractJsonObject(trimmed)
        if (jsonCandidate != null) {
            val decoded = runCatching { json.decodeFromString<LlmDigestPayload>(jsonCandidate) }.getOrNull()
            if (decoded != null) {
                val keyPoints = dedupeSanitized(decoded.keyPoints, maxKeyPoints, maxChars = 64)
                val todos = dedupeSanitized(decoded.todos, MAX_DIGEST_TODOS, maxChars = 48)
                val memories = dedupeSanitized(decoded.memories, MAX_DIGEST_MEMORIES, maxChars = 64)
                if (keyPoints.isNotEmpty() || todos.isNotEmpty() || memories.isNotEmpty()) {
                    return VoiceCallPostCallDigestResult(
                        keyPoints = keyPoints,
                        todos = todos,
                        memories = memories,
                    )
                }
            }
        }

        // Tolerant bullet fallback when a lightweight model replies with plain markdown bullets.
        val bulletLines = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("- ") || it.startsWith("• ") || it.startsWith("* ") || Regex("^\\d+[.、)]\\s*").containsMatchIn(it) }
            .map { it.replace(Regex("^(?:[-•*]|\\d+[.、)])\\s*"), "").trim() }
            .toList()
        val sanitizedBullets = dedupeSanitized(bulletLines, maxKeyPoints, maxChars = 64)
        return if (sanitizedBullets.isNotEmpty()) {
            VoiceCallPostCallDigestResult(keyPoints = sanitizedBullets)
        } else {
            null
        }
    }

    private fun extractJsonObject(text: String): String? {
        val fenced = Regex("```(?:json)?\\s*(\\{[\\s\\S]*?})\\s*```", RegexOption.IGNORE_CASE)
            .find(text)
            ?.groupValues
            ?.getOrNull(1)
        if (!fenced.isNullOrBlank()) return fenced.trim()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) return text.substring(start, end + 1)
        return null
    }

    private fun mergeDigestWithLocalFallback(
        llmDigest: VoiceCallPostCallDigestResult,
        localFallback: VoiceCallPostCallDigestResult,
        maxKeyPoints: Int,
    ): VoiceCallPostCallDigestResult {
        val keyPoints = dedupeSanitized(llmDigest.keyPoints, maxKeyPoints, maxChars = 64)
            .ifEmpty { localFallback.keyPoints }
        val todos = dedupeSanitized(llmDigest.todos + localFallback.todos, MAX_DIGEST_TODOS, maxChars = 48)
        val memories = dedupeSanitized(llmDigest.memories + localFallback.memories, MAX_DIGEST_MEMORIES, maxChars = 64)
        return VoiceCallPostCallDigestResult(
            keyPoints = keyPoints,
            todos = todos,
            memories = memories,
        )
    }

    private fun dedupeSanitized(
        items: List<String>,
        maxItems: Int,
        maxChars: Int,
    ): List<String> {
        val result = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (raw in items) {
            val cleaned = raw
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
                .trimStart('-', '•', '*', ' ')
                .trim()
            if (cleaned.length < 3 || isSensitiveVoiceContext(cleaned)) continue
            val clipped = VoiceCallPostCallExtractor.clipBullet(cleaned, maxChars)
            val key = VoiceCallPostCallExtractor.normalizeKey(clipped)
            if (key.isEmpty() || !seen.add(key)) continue
            result.add(clipped)
            if (result.size >= maxItems) break
        }
        return result
    }
}

/**
 * Deduplicated, fail-silent persistence helper for post-call todos and long-term memories.
 */
object VoiceCallPostCallSettler {
    private val settleMutex = Mutex()

    suspend fun persistExtractedItems(
        digest: VoiceCallPostCallDigestResult,
        conversationId: String,
        todoStore: PersonalTodoStore?,
        memoryRepository: MemoryRepository?,
        memoryWriteEnabled: () -> Boolean,
    ): Pair<List<String>, List<String>> = settleMutex.withLock {
        val savedTodos = mutableListOf<String>()
        if (todoStore != null && digest.todos.isNotEmpty()) {
            val existingKeys = todoStore.list().asSequence()
                .filter { !it.isDoneBucket && it.kind == PersonalTodoKind.TODO }
                .map { VoiceCallPostCallExtractor.normalizeKey(it.title) }
                .toMutableSet()
            for (todoTitle in digest.todos) {
                val key = VoiceCallPostCallExtractor.normalizeKey(todoTitle)
                if (key.isEmpty() || existingKeys.any { it.length >= 3 && (it.endsWith(key) || key.endsWith(it)) }) {
                    continue
                }
                val added = try {
                    todoStore.add(
                        title = todoTitle,
                        note = "来自语音通话自动记录",
                        kind = PersonalTodoKind.TODO,
                        conversationId = conversationId,
                        sourceLabel = "语音通话",
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (added != null) {
                    existingKeys.add(key)
                    savedTodos.add(added.title)
                }
            }
        }

        val savedMemories = mutableListOf<String>()
        if (memoryWriteEnabled() && memoryRepository != null && digest.memories.isNotEmpty()) {
            val existingKeys = try {
                memoryRepository.getActiveRecords(setOf(MemoryScope.CORE, MemoryScope.LONG_TERM))
                    .map { VoiceCallPostCallExtractor.normalizeKey(it.content) }
                    .toMutableSet()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock savedTodos to savedMemories
            }
            for (memoryContent in digest.memories) {
                if (!memoryWriteEnabled()) break
                if (isSensitiveVoiceContext(memoryContent)) continue
                val key = VoiceCallPostCallExtractor.normalizeKey(memoryContent)
                if (key.isEmpty() || existingKeys.any { it.isNotEmpty() && (it.contains(key) || key.contains(it)) }) {
                    continue
                }
                val saved = try {
                    memoryRepository.addMemory(
                        scope = MemoryScope.LONG_TERM,
                        kind = MemoryKind.USER,
                        content = memoryContent,
                        sourceConversationId = conversationId,
                        confidence = 0.85f,
                        sourceTrigger = "voice_call_digest",
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (saved != null) {
                    existingKeys.add(key)
                    savedMemories.add(saved.content)
                }
            }
        }

        savedTodos to savedMemories
    }
}
