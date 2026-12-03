package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.safety.isSensitiveMemoryContent
import app.amber.core.memory.store.MemoryRepository
import app.amber.feature.todo.PersonalTodoKind
import app.amber.feature.todo.PersonalTodoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

private val voiceSecretTerms = Regex(
    """api[ _-]?key|access[ _-]?token|refresh[ _-]?token|secret[ _-]?key|密钥|私钥|验证码""",
    RegexOption.IGNORE_CASE,
)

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
 * Pure-Kotlin post-call digest extractor for voice call transcripts:
 * - Distills 2–4 concise bullet key points for the collapsible [VoiceCallSummaryCard]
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

    fun extract(
        lines: List<VoiceCallTranscriptLine>,
        agentName: String = "Amber",
    ): VoiceCallPostCallDigestResult {
        if (!hasGenuineConversation(lines)) {
            return VoiceCallPostCallDigestResult()
        }

        val todos = extractTodos(lines)
        val memories = extractMemories(lines)
        val keyPoints = extractKeyPoints(lines, agentName)

        return VoiceCallPostCallDigestResult(
            keyPoints = keyPoints,
            todos = todos,
            memories = memories,
        )
    }

    private fun extractKeyPoints(
        lines: List<VoiceCallTranscriptLine>,
        agentName: String,
    ): List<String> {
        val points = mutableListOf<String>()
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
            points.add("$prefix$clipped")
            if (points.size >= 4) break
        }
        return points
    }

    private fun extractTodos(lines: List<VoiceCallTranscriptLine>): List<String> {
        val results = mutableListOf<String>()
        val seenKeys = mutableSetOf<String>()
        for (line in lines) {
            if (line.role != MessageRole.USER) continue
            val text = line.text.trim()
            if (text.length < 5) continue
            for (match in todoPattern.findAll(text)) {
                val action = cleanTodoCandidate(match.groupValues[2])
                if (action.length !in 3..42 || isSensitiveVoiceContext(action)) continue
                val time = match.groupValues[1]
                val title = if (time.isEmpty()) action else "$time $action"
                if (seenKeys.add(normalizeKey(title))) results.add(title)
            }
            if (results.size >= 3) break
        }
        return results.take(3)
    }

    private fun extractMemories(lines: List<VoiceCallTranscriptLine>): List<String> {
        val results = mutableListOf<String>()
        val seenKeys = mutableSetOf<String>()
        for (line in lines) {
            if (line.role != MessageRole.USER) continue
            val text = line.text.trim()
            if (text.length < 5) continue
            for (pattern in memoryPatterns) {
                pattern.findAll(text).forEach { match ->
                    val candidate = cleanSentence(match.groupValues.getOrNull(1).orEmpty()).take(60)
                    if (candidate.length >= 4 && !isSensitiveVoiceContext(candidate)) {
                        val key = normalizeKey(candidate)
                        if (key.isNotEmpty() && seenKeys.add(key)) {
                            results.add(candidate)
                        }
                    }
                }
            }
            if (results.size >= 3) break
        }
        return results.take(3)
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

    private fun cleanSentence(raw: String): String {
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

    private fun clipBullet(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take(maxChars - 1).trimEnd() + "…"

    internal fun normalizeKey(text: String): String = text
        .trim()
        .replace(Regex("[\\s，。！？、；：,.!?;:\"'“”‘’]+"), "")
        .lowercase(Locale.ROOT)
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
                val added = runCatching {
                    todoStore.add(
                        title = todoTitle,
                        note = "来自语音通话自动记录",
                        kind = PersonalTodoKind.TODO,
                        conversationId = conversationId,
                        sourceLabel = "语音通话",
                    )
                }.getOrNull()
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
