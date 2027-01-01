package app.amber.core.memory.recall

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.core.settings.Settings
import app.amber.core.ai.toMemoryRecallSettings
import app.amber.core.memory.model.MemoryRecallSettings
import app.amber.core.jev.MemorySemanticReranker
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryRecord
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.prompt.MemoryPromptBuilder
import app.amber.core.memory.prompt.isResident
import app.amber.core.memory.store.MemoryProfileStore
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.memory.time.MemoryFreshness
import app.amber.core.memory.time.MemoryTimeAnchorParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import java.util.Locale

data class ResidentMemoryUsage(val chars: Int, val budget: Int, val truncated: Boolean) {
    val overBudget: Boolean get() = chars > budget
}

class MemoryRecallStore(
    private val memoryRepository: MemoryRepository,
    private val semanticReranker: MemorySemanticReranker? = null,
    private val profileStore: MemoryProfileStore? = null,
) {
    /**
     * buildPrompt runs once per tool-loop round, so the same records would be
     * re-touched several times per user turn and farm useCount into promotion.
     * A record touched within the cooldown counts as already reinforced.
     */
    private val recentTouches = HashMap<Int, Long>()
    private val latestUsage = MutableStateFlow<ResidentMemoryUsage?>(null)
    val residentUsage = latestUsage.asStateFlow()

    suspend fun buildPrompt(
        settings: Settings,
        messages: List<UIMessage>,
        locale: Locale = Locale.ENGLISH,
        runKey: String? = null,
    ): String = buildPrompt(settings.toMemoryRecallSettings(), messages, locale, runKey)

    suspend fun buildPrompt(
        settings: MemoryRecallSettings,
        messages: List<UIMessage>,
        locale: Locale = Locale.ENGLISH,
        runKey: String? = null,
        allowSemantic: Boolean = true,
        conversationId: String? = null,
        recordUsage: Boolean = true,
    ): String {
        val scopes = enabledScopes(settings)
        val budget = settings.recall.effectiveResidentBudget
        if (scopes.isEmpty()) {
            if (recordUsage) latestUsage.value = ResidentMemoryUsage(0, budget, truncated = false)
            return ""
        }
        val recallTime = System.currentTimeMillis()
        val active = memoryRepository.recordsForConversation(scopes, recallTime, conversationId)
        val scored = scoreAll(messages, active, recallTime)
        val eligibleCore = scored.selections.filter { it.record.isResident }
        val ranked = rankedSelections(messages, scored, runKey, allowSemantic, eligibleCore)
        val (core, dynamic) = ranked.partition { it.record.isResident }
        // A semantic reranker may reorder or omit candidates. Keep every eligible core record once.
        val resident = if (core.size == eligibleCore.size) core else (core + eligibleCore).distinctBy { it.record.id }
        val selections = resident + budgeted(dynamic, settings)
        val records = selections.map { it.record }
        val touchNow = System.currentTimeMillis()
        val freshTouchIds = synchronized(recentTouches) {
            selections.map { it.record.id }
                .filter { (recentTouches[it] ?: 0L) < touchNow - TOUCH_COOLDOWN_MS }
                .also { ids -> ids.forEach { recentTouches[it] = touchNow } }
        }
        if (freshTouchIds.isNotEmpty()) {
            memoryRepository.touchMemories(freshTouchIds, touchNow)
        }
        // The dream-synthesized profile rides along only while fresh — a stale
        // or heavily-drifted profile injects nothing rather than misleading.
        val now = System.currentTimeMillis()
        val userProfile = profileStore?.get()?.takeIf { profile ->
            val activeIds = memoryRepository.getAllRecords()
                .filter { !it.archived && it.scope in scopes && (it.expiresAt?.let { expiry -> expiry > now } != false) }
                .mapTo(HashSet()) { it.id }
            // A mixed profile can contain facts from disabled or inactive
            // sources. Source-less legacy profiles require every scope.
            profile.isFresh(now, activeIds) && if (profile.sourceMemoryIds.isEmpty()) {
                scopes.size == MemoryScope.entries.size
            } else {
                profile.sourceMemoryIds.all { it in activeIds }
            }
        }
        return MemoryPromptBuilder.buildMemoryContext(
            records = records,
            debug = settings.recall.debug,
            debugDetails = if (settings.recall.debug) {
                selections.associate { selection ->
                    selection.record.id to selection.score.toDebugText()
                }
            } else {
                emptyMap()
            },
            locale = locale,
            userProfile = userProfile?.content,
            onResidentChars = { chars ->
                if (recordUsage) {
                    latestUsage.value = ResidentMemoryUsage(chars, budget, truncated = resident.size < eligibleCore.size)
                }
            },
        )
    }

    suspend fun recall(settings: Settings, messages: List<UIMessage>, runKey: String? = null): List<MemoryRecord> =
        recall(settings.toMemoryRecallSettings(), messages, runKey)

    suspend fun recall(settings: MemoryRecallSettings, messages: List<UIMessage>, runKey: String? = null): List<MemoryRecord> {
        val scopes = enabledScopes(settings)
        if (scopes.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val records = memoryRepository.recordsForConversation(scopes, now, null)
        if (semanticReranker == null) return rankRecords(settings, messages, records, now).map { it.record }
        val ranked = rankedSelections(messages, scoreAll(messages, records, now), runKey, allowSemantic = true)
        return budgeted(ranked, settings).map { it.record }
    }

    private suspend fun rankedSelections(
        messages: List<UIMessage>,
        scored: ScoredMemories,
        runKey: String?,
        allowSemantic: Boolean,
        resident: List<MemoryRecallSelection> = emptyList(),
    ): List<MemoryRecallSelection> {
        val baseline = scored.baselineEligible()
        val reranker = semanticReranker
        if (!allowSemantic || reranker == null) return baseline

        // 候选独立于词面 >0 过滤：词面/强保留池 + 新近补充——语义召回的价值
        // 恰恰在零词面命中的候选上，不能先过滤再指望重排。
        // Reserve the existing candidate pools for dynamic recall. Spare slots can still order core lines.
        val pool = if (resident.isEmpty()) scored.selections else scored.selections.filterNot { it.record.isResident }
        val lexicalPool = pool.take(SEMANTIC_CANDIDATE_LEXICAL_POOL)
        val recentPool = pool
            .sortedByDescending { it.record.updatedAt }
            .take(SEMANTIC_CANDIDATE_RECENT_POOL)
            .filterNot { candidate -> lexicalPool.any { it.record.id == candidate.record.id } }
        val spare = SEMANTIC_CANDIDATE_LEXICAL_POOL + SEMANTIC_CANDIDATE_RECENT_POOL - lexicalPool.size - recentPool.size
        val candidates = (lexicalPool + recentPool + resident.take(spare)).distinctBy { it.record.id }
        if (candidates.isEmpty()) return baseline

        val taskText = messages.lastOrNull { it.role == MessageRole.USER }?.toText().orEmpty()
        val semantic = reranker.rerank(candidates.map { it.record }, taskText, runKey)
        val rankedIds = semantic.rankedIds?.takeIf { semantic.applied } ?: return baseline

        // 置顶等强保留语义继续满足：Jev 未选中的置顶记忆仍然保留在前部。
        val selectionById = scored.selections.associateBy { it.record.id }
        val pinnedFirst = candidates.filter { it.record.pinned }.mapNotNull { selectionById[it.record.id] }
        val ordered = rankedIds.mapNotNull { selectionById[it] }
        return (pinnedFirst + ordered).distinctBy { it.record.id }
    }

    private fun enabledScopes(settings: MemoryRecallSettings): Set<MemoryScope> = buildSet {
        if (settings.enableCoreMemory) add(MemoryScope.CORE)
        if (settings.enableShortTermMemory) add(MemoryScope.SHORT_TERM)
        if (settings.enableLongTermMemory) add(MemoryScope.LONG_TERM)
    }

    companion object {
        internal const val USER_ALWAYS_ELIGIBLE_CONFIDENCE = 0.70f
        private const val TIME_DECAY_MULTIPLIER = 0.35
        /** Same record re-surfaced inside a turn counts as one reinforcement. */
        internal const val TOUCH_COOLDOWN_MS: Long = 60_000
        internal const val SEMANTIC_CANDIDATE_LEXICAL_POOL = 24
        internal const val SEMANTIC_CANDIDATE_RECENT_POOL = 16

        internal fun rankRecords(
            settings: MemoryRecallSettings,
            messages: List<UIMessage>,
            records: List<MemoryRecord>,
            now: Long = System.currentTimeMillis(),
        ): List<MemoryRecallSelection> {
            val scored = scoreAll(messages, records, now)
            return budgeted(scored.baselineEligible(), settings)
        }

        /**
         * 全量打分排序（不做 >0 过滤与预算截断），一次计算供基线与语义候选共用。
         * [baselineEligible] 恢复原 rankRecords 的词面过滤语义。
         */
        internal fun scoreAll(
            messages: List<UIMessage>,
            records: List<MemoryRecord>,
            now: Long = System.currentTimeMillis(),
        ): ScoredMemories {
            if (records.isEmpty()) return ScoredMemories(emptyList(), hasQueryTerms = false)
            val queryText = messages.takeLast(16).joinToString("\n") { it.toText() }
            val currentText = messages.lastOrNull()?.toText().orEmpty()
            val terms = tokenize("$currentText\n$queryText")
            val selections = records
                .map { record -> MemoryRecallSelection(record, score(record, terms, currentText, now)) }
                .sortedWith(
                    compareByDescending<MemoryRecallSelection> { it.record.pinned }
                        .thenByDescending { it.score.value }
                        .thenByDescending { it.record.updatedAt }
                )
            return ScoredMemories(selections = selections, hasQueryTerms = terms.isNotEmpty())
        }

        internal fun budgeted(
            selections: List<MemoryRecallSelection>,
            settings: MemoryRecallSettings,
        ): List<MemoryRecallSelection> {
            val maxItems = settings.recall.maxItems.coerceIn(1, 40)
            val maxChars = settings.recall.maxPromptChars.coerceIn(256, 12_000)
            return selections.asSequence().takeBudget(maxItems, maxChars).toList()
        }

        internal fun score(
            record: MemoryRecord,
            terms: Set<String>,
            currentText: String,
            now: Long,
        ): MemoryRecallScore {
            val reasons = mutableListOf<String>()
            val content = record.content.lowercase()
            var relevance = 0.0
            if (currentText.isNotBlank() && content.contains(currentText.lowercase().take(60))) {
                relevance += 30.0
                reasons += "current-exact"
            }
            terms.forEach { term ->
                if (term.length >= 2 && content.contains(term)) {
                    relevance += max(2.0, term.length.coerceAtMost(12).toDouble())
                    if ("term-match" !in reasons) reasons += "term-match"
                }
            }

            val alwaysEligibleReasons = alwaysEligibleReasons(record)
            if (relevance <= 0.0 && alwaysEligibleReasons.isEmpty()) {
                return MemoryRecallScore(
                    value = 0.0,
                    reasons = listOf("no-match"),
                    freshness = MemoryRecallFreshness.CURRENT,
                )
            }
            reasons += alwaysEligibleReasons

            var score = 0.0
            if (record.pinned) score += 100.0
            score += when (record.kind) {
                MemoryKind.FEEDBACK -> 52.0
                MemoryKind.USER -> 44.0
                MemoryKind.PROJECT -> 24.0
                MemoryKind.ROUTINE -> 18.0
                MemoryKind.REFERENCE -> 12.0
                MemoryKind.NOTE -> 6.0
                // Synthesized topic docs score near raw facts but are never
                // always-eligible — they surface only on genuine term match.
                MemoryKind.TOPIC -> 30.0
            }
            score += when (record.scope) {
                MemoryScope.CORE -> 26.0
                MemoryScope.LONG_TERM -> 18.0
                MemoryScope.SHORT_TERM -> 14.0
            }
            score += relevance
            record.lastUsedAt?.let { lastUsed ->
                val ageDays = ((now - lastUsed).coerceAtLeast(0L) / 86_400_000.0)
                score += (8.0 / (1.0 + ageDays)).coerceAtMost(8.0)
            }
            val updateAgeDays = ((now - record.updatedAt).coerceAtLeast(0L) / 86_400_000.0)
            score += (10.0 / (1.0 + updateAgeDays)).coerceAtMost(10.0)
            val freshness = when (MemoryTimeAnchorParser.classifyFreshness(record.content, now)) {
                MemoryFreshness.CURRENT -> MemoryRecallFreshness.CURRENT
                MemoryFreshness.TIME_DECAYED -> MemoryRecallFreshness.TIME_DECAYED
            }
            if (freshness == MemoryRecallFreshness.TIME_DECAYED) {
                score *= TIME_DECAY_MULTIPLIER
                reasons += "time-decayed"
            }
            score *= record.confidence.coerceIn(0.1f, 1f)
            return MemoryRecallScore(
                value = score,
                reasons = reasons.distinct(),
                freshness = freshness,
            )
        }

        internal fun tokenize(text: String): Set<String> {
            val normalized = text.lowercase()
            val wordTerms = Regex("[\\p{L}\\p{N}_-]{2,}")
                .findAll(normalized)
                .map { it.value }
                .filterNot { it.length > 48 }
                .toSet()
            val compact = normalized.filter { it.isLetterOrDigit() }
            val cjkHints = if (compact.length >= 4) {
                compact.windowed(size = 4, step = 2, partialWindows = false).take(80).toSet()
            } else {
                emptySet()
            }
            return (wordTerms + cjkHints).take(160).toSet()
        }

        private fun alwaysEligibleReasons(record: MemoryRecord): List<String> = buildList {
            if (record.pinned) add("pinned")
            if (record.scope == MemoryScope.CORE) add("core")
            if (record.kind == MemoryKind.FEEDBACK) add("feedback")
            if (
                record.scope == MemoryScope.LONG_TERM &&
                record.kind == MemoryKind.USER &&
                record.confidence >= USER_ALWAYS_ELIGIBLE_CONFIDENCE
            ) {
                add("durable-user")
            }
        }

        private fun Sequence<MemoryRecallSelection>.takeBudget(
            maxItems: Int,
            maxChars: Int,
        ): List<MemoryRecallSelection> {
            val selected = mutableListOf<MemoryRecallSelection>()
            var used = 0
            for (selection in this) {
                val cost = selection.record.content.length + 32
                // Skip records that exceed the remaining prompt budget; this
                // also covers an oversized first record without mutating it.
                if (used + cost > maxChars) continue
                selected += selection
                used += cost
                if (selected.size >= maxItems) break
            }
            return selected
        }

    }
}

internal data class MemoryRecallSelection(
    val record: MemoryRecord,
    val score: MemoryRecallScore,
)

/** scoreAll 的产物：全量排序 + 是否存在查询词，供基线过滤与语义候选共用一次计算。 */
internal class ScoredMemories(
    val selections: List<MemoryRecallSelection>,
    val hasQueryTerms: Boolean,
) {
    /** 原词面过滤语义：有查询词时丢弃零相关且非 always-eligible 的记录。 */
    fun baselineEligible(): List<MemoryRecallSelection> =
        if (!hasQueryTerms) selections else selections.filter { it.score.value > 0.0 }
}

internal data class MemoryRecallScore(
    val value: Double,
    val reasons: List<String>,
    val freshness: MemoryRecallFreshness,
)

internal enum class MemoryRecallFreshness(val wireName: String) {
    CURRENT("current"),
    TIME_DECAYED("time-decayed"),
}

internal fun MemoryRecallScore.toDebugText(): String =
    "score=${"%.1f".format(value)}, reasons=${reasons.joinToString("|")}, freshness=${freshness.wireName}"
