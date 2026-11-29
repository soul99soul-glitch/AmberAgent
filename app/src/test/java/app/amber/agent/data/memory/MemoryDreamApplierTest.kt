package app.amber.core.memory

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import app.amber.agent.data.db.dao.MemoryCandidateDAO
import app.amber.agent.data.db.dao.MemoryCount
import app.amber.agent.data.db.dao.MemoryDAO
import app.amber.agent.data.db.dao.MemoryEventDAO
import app.amber.agent.data.db.entity.MemoryCandidateEntity
import app.amber.agent.data.db.entity.MemoryEntity
import app.amber.agent.data.db.entity.MemoryEventEntity
import app.amber.core.memory.dream.MemoryDreamApplier
import app.amber.core.memory.dream.MemoryMergeSuggestion
import app.amber.core.memory.dream.MemoryDreamPlan
import app.amber.core.memory.dream.MemoryProfileSuggestion
import app.amber.core.memory.dream.MemorySupersedeSuggestion
import app.amber.core.memory.dream.MemoryTopicSuggestion
import app.amber.core.memory.model.MemoryEventType
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.MemoryProfileStore
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.memory.telemetry.MemoryEventLogger
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryDreamApplierTest {
    @Test
    fun mergeThenPromoteUsesTheRevisionReturnedByTheMerge() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(
                    id = 1,
                    assistantId = MemoryRepository.SHORT_TERM_MEMORY_ID,
                    content = "用户偏好中文回复。",
                    scope = MemoryScope.SHORT_TERM,
                    kind = MemoryKind.PROJECT,
                    confidence = 0.9f,
                ),
                entity(
                    id = 2,
                    assistantId = MemoryRepository.SHORT_TERM_MEMORY_ID,
                    content = "用户偏好简洁回复。",
                    scope = MemoryScope.SHORT_TERM,
                    kind = MemoryKind.PROJECT,
                    confidence = 0.8f,
                ),
            )
        )
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), FakeMemoryEventDao())
        val applier = MemoryDreamApplier(repository, MemoryEventLogger(repository))

        val applied = applier.apply(
            MemoryDreamPlan(
                mergeSuggestions = listOf(
                    MemoryMergeSuggestion(
                        targetMemoryId = 1,
                        duplicateMemoryIds = listOf(2),
                        mergedContent = "用户偏好中文简洁回复。",
                    )
                ),
                promoteMemoryIds = listOf(1),
            )
        )

        val records = repository.getAllRecords().associateBy { it.id }
        assertEquals(1, applied.mergeSuggestions.size)
        assertEquals(listOf(1), applied.promoteMemoryIds)
        assertEquals("用户偏好中文简洁回复。", records.getValue(1).content)
        assertEquals(MemoryScope.LONG_TERM, records.getValue(1).scope)
        assertEquals(MemoryRepository.LONG_TERM_MEMORY_ID, records.getValue(1).assistantId)
        assertEquals(3, records.getValue(1).revision)
        assertTrue(records.getValue(2).archived)
        assertEquals(2, records.getValue(2).revision)
    }

    @Test
    fun supersedeCreatesNewRecordArchivesOldAndLogsEvents() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(
                    id = 1,
                    assistantId = MemoryRepository.LONG_TERM_MEMORY_ID,
                    content = "用户偏好中文简洁回复。",
                    scope = MemoryScope.LONG_TERM,
                    kind = MemoryKind.USER,
                    sourceConversationId = "conversation-1",
                    sourceMessageIdsJson = """["message-1"]""",
                )
            )
        )
        val eventDao = FakeMemoryEventDao()
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), eventDao)
        val applier = MemoryDreamApplier(repository, MemoryEventLogger(repository))

        val applied = applier.apply(
            MemoryDreamPlan(
                supersedeSuggestions = listOf(
                    MemorySupersedeSuggestion(
                        oldMemoryIds = listOf(1),
                        newContent = "用户现在偏好英文详细解释。",
                        scope = MemoryScope.LONG_TERM,
                        kind = MemoryKind.USER,
                        confidence = 0.86f,
                        reason = "Newer preference conflicts with older preference.",
                    )
                )
            )
        )

        val records = repository.getAllRecords().associateBy { it.id }
        val newRecord = records.values.single { it.id != 1 }
        assertEquals(1, applied.supersedeSuggestions.size)
        assertTrue(records.getValue(1).archived)
        assertEquals(2, records.getValue(1).revision)
        assertEquals("用户现在偏好英文详细解释。", newRecord.content)
        assertEquals(MemoryRepository.LONG_TERM_MEMORY_ID, newRecord.assistantId)
        assertEquals(listOf(1), newRecord.supersedesIds)
        assertEquals("conversation-1", newRecord.sourceConversationId)
        assertEquals(listOf("message-1"), newRecord.sourceMessageIds)
        assertTrue(eventDao.events.any { it.eventType == MemoryEventType.MEMORY_CREATED.wireName })
        assertTrue(eventDao.events.any { it.eventType == MemoryEventType.MEMORY_ARCHIVED.wireName })
        assertTrue(eventDao.events.any { it.eventType == MemoryEventType.DREAM_APPLIED.wireName })
    }

    @Test
    fun supersedeRejectsCorePinnedSensitiveNoteLowConfidenceAndShortContent() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(1, "__global__", "核心记忆", MemoryScope.CORE, MemoryKind.USER),
                entity(2, "__long_term__", "用户偏好中文简洁回复。", MemoryScope.LONG_TERM, MemoryKind.USER, pinned = true),
                entity(3, "__long_term__", "用户的密码是 123456。", MemoryScope.LONG_TERM, MemoryKind.USER),
                entity(4, "__long_term__", "用户偏好中文简洁回复。", MemoryScope.LONG_TERM, MemoryKind.USER),
            )
        )
        val eventDao = FakeMemoryEventDao()
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), eventDao)
        val applier = MemoryDreamApplier(repository, MemoryEventLogger(repository))

        val applied = applier.apply(
            MemoryDreamPlan(
                supersedeSuggestions = listOf(
                    supersede(oldId = 1),
                    supersede(oldId = 2),
                    supersede(oldId = 3),
                    supersede(oldId = 4, kind = MemoryKind.NOTE),
                    supersede(oldId = 4, confidence = 0.69f),
                    supersede(oldId = 4, newContent = "太短"),
                    supersede(oldId = 4, newContent = "用户的密码是 123456。"),
                )
            )
        )

        assertTrue(applied.supersedeSuggestions.isEmpty())
        assertEquals(4, repository.getAllRecords().size)
        assertFalse(repository.getAllRecords().any { it.archived })
        assertTrue(eventDao.events.isEmpty())
    }

    @Test
    fun topicSuggestionCreatesTopicRecordAndUpdatesExistingByTitle() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(1, "__long_term__", "用户偏好中文回复。", MemoryScope.LONG_TERM, MemoryKind.USER),
                entity(2, "__long_term__", "用户偏好简洁分点。", MemoryScope.LONG_TERM, MemoryKind.FEEDBACK),
            )
        )
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), FakeMemoryEventDao())
        val applier = MemoryDreamApplier(repository, MemoryEventLogger(repository))
        val suggestion = MemoryTopicSuggestion(
            title = "回复风格",
            memberMemoryIds = listOf(1, 2),
            content = "用户偏好中文简洁分点回复。",
        )

        applier.apply(MemoryDreamPlan(topicSuggestions = listOf(suggestion)))

        var records = repository.getAllRecords()
        val topic = records.single { it.kind == MemoryKind.TOPIC }
        assertEquals(MemoryScope.LONG_TERM, topic.scope)
        assertEquals("回复风格", topic.topicTitle)
        assertEquals(listOf(1, 2), topic.memberIds)

        // Re-applying the same suggestion updates in place — no duplicate topic.
        applier.apply(
            MemoryDreamPlan(
                topicSuggestions = listOf(suggestion.copy(content = "更新后的主题摘要。"))
            )
        )
        records = repository.getAllRecords()
        val topics = records.filter { it.kind == MemoryKind.TOPIC }
        assertEquals(1, topics.size)
        assertEquals("更新后的主题摘要。", topics.single().content)
        assertEquals(2L, topics.single().revision)
        // Members are never archived by a topic write.
        assertFalse(records.first { it.id == 1 }.archived)
        assertFalse(records.first { it.id == 2 }.archived)
    }

    @Test
    fun topicMembersArchivedInSamePassAreDroppedFromMembership() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(1, "__long_term__", "同一条事实", MemoryScope.LONG_TERM, MemoryKind.USER),
                entity(2, "__long_term__", "同一条事实", MemoryScope.LONG_TERM, MemoryKind.USER),
                entity(3, "__long_term__", "另一条事实。", MemoryScope.LONG_TERM, MemoryKind.USER),
            )
        )
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), FakeMemoryEventDao())
        val applier = MemoryDreamApplier(repository, MemoryEventLogger(repository))

        val applied = applier.apply(
            MemoryDreamPlan(
                mergeSuggestions = listOf(
                    MemoryMergeSuggestion(targetMemoryId = 1, duplicateMemoryIds = listOf(2))
                ),
                topicSuggestions = listOf(
                    MemoryTopicSuggestion(
                        title = "聚合主题",
                        memberMemoryIds = listOf(1, 2, 3),
                        content = "聚合这两条事实的主题。",
                    )
                ),
            )
        )

        // #2 wins the merge (newer updatedAt) -> #1 is archived this pass and
        // the topic keeps only the live members.
        val records = repository.getAllRecords()
        val topic = records.single { it.kind == MemoryKind.TOPIC }
        assertEquals(listOf(2, 3), applied.topicSuggestions.single().memberMemoryIds)
        assertEquals(listOf(2, 3), topic.memberIds)
        assertTrue(records.first { it.id == 1 }.archived)
    }

    @Test
    fun userProfileSuggestionIsPersistedWithDurableSourceIds() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(1, "__long_term__", "用户偏好中文回复。", MemoryScope.LONG_TERM, MemoryKind.USER),
                entity(2, "__long_term__", "回复要简洁分点。", MemoryScope.LONG_TERM, MemoryKind.FEEDBACK),
                entity(3, "__global__", "用户是 AmberAgent 的开发者。", MemoryScope.CORE, MemoryKind.USER),
                entity(4, "__short_term__", "本周在做记忆系统改造。", MemoryScope.SHORT_TERM, MemoryKind.PROJECT),
                entity(5, "__long_term__", "一条已归档的旧事实。", MemoryScope.LONG_TERM, MemoryKind.USER, archived = true),
            )
        )
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), FakeMemoryEventDao())
        val profileFile = File.createTempFile("memory-profile", ".json")
        val profileStore = MemoryProfileStore(profileFile)
        val applier = MemoryDreamApplier(
            repository,
            MemoryEventLogger(repository),
            profileStore = profileStore,
        )

        applier.apply(
            MemoryDreamPlan(
                userProfile = MemoryProfileSuggestion(content = "偏好中文简洁回复的长期用户画像。")
            )
        )

        val profile = profileStore.get()!!
        assertEquals("偏好中文简洁回复的长期用户画像。", profile.content)
        // Only live core / user / feedback records stamp the derived profile —
        // short-term project work and archived rows are not profile sources.
        assertEquals(setOf(1, 2, 3), profile.sourceMemoryIds.toSet())
        assertTrue(profile.isFresh(System.currentTimeMillis(), setOf(1, 2)))

        // Too-short output is filtered before it can overwrite the store.
        profileStore.clear()
        applier.apply(MemoryDreamPlan(userProfile = MemoryProfileSuggestion(content = "太短")))
        val stored = profileStore.get()
        profileFile.delete()
        assertNull(stored)
    }

    @Test
    fun promotedRecordIsNotAlsoArchivedInTheSamePass() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(
                    1,
                    "__short_term__",
                    "反复被用的短期项目事实。",
                    MemoryScope.SHORT_TERM,
                    MemoryKind.PROJECT,
                ),
            )
        )
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), FakeMemoryEventDao())
        val applier = MemoryDreamApplier(repository, MemoryEventLogger(repository))

        val applied = applier.apply(
            MemoryDreamPlan(promoteMemoryIds = listOf(1), archiveMemoryIds = listOf(1))
        )

        val record = repository.getAllRecords().single()
        assertEquals(MemoryScope.LONG_TERM, record.scope)
        assertFalse(record.archived)
        assertEquals(listOf(1), applied.promoteMemoryIds)
        assertTrue(applied.archiveMemoryIds.isEmpty())
    }

    @Test
    fun oneRacedWriteDoesNotAbortTheRestOfThePlan() = runBlocking {
        val memoryDao = FakeMemoryDao(
            listOf(
                entity(1, "__short_term__", "会被并发改动的记录。", MemoryScope.SHORT_TERM, MemoryKind.PROJECT),
                entity(2, "__short_term__", "正常归档的记录。", MemoryScope.SHORT_TERM, MemoryKind.PROJECT),
            )
        )
        // Record 1 loses every CAS race.
        memoryDao.failCasIds += 1
        val repository = MemoryRepository(memoryDao, FakeMemoryCandidateDao(), FakeMemoryEventDao())
        val applier = MemoryDreamApplier(repository, MemoryEventLogger(repository))

        val applied = applier.apply(MemoryDreamPlan(archiveMemoryIds = listOf(1, 2)))

        val records = repository.getAllRecords().associateBy { it.id }
        assertFalse(records.getValue(1).archived)
        assertTrue(records.getValue(2).archived)
        assertEquals(listOf(2), applied.archiveMemoryIds)
    }

    private fun supersede(
        oldId: Int,
        newContent: String = "用户现在偏好英文详细解释。",
        kind: MemoryKind = MemoryKind.USER,
        confidence: Float = 0.86f,
    ) = MemorySupersedeSuggestion(
        oldMemoryIds = listOf(oldId),
        newContent = newContent,
        scope = MemoryScope.LONG_TERM,
        kind = kind,
        confidence = confidence,
    )

    private fun entity(
        id: Int,
        assistantId: String,
        content: String,
        scope: MemoryScope,
        kind: MemoryKind,
        sourceConversationId: String? = null,
        sourceMessageIdsJson: String = "[]",
        confidence: Float = 0.9f,
        pinned: Boolean = false,
        archived: Boolean = false,
    ) = MemoryEntity(
        id = id,
        assistantId = assistantId,
        content = content,
        scope = scope.wireName,
        kind = kind.wireName,
        sourceConversationId = sourceConversationId,
        sourceMessageIdsJson = sourceMessageIdsJson,
        confidence = confidence,
        pinned = pinned,
        archived = archived,
        createdAt = 1_000L + id,
        updatedAt = 1_000L + id,
    )
}

private class FakeMemoryDao(
    initial: List<MemoryEntity> = emptyList(),
) : MemoryDAO {
    private val memories = initial.toMutableList()
    private var nextId = (initial.maxOfOrNull { it.id } ?: 0) + 1

    /** Ids whose CAS writes always lose — simulates a raced concurrent edit. */
    val failCasIds = mutableSetOf<Int>()

    override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
        flowOf(memories.filter { !it.deleted && it.assistantId == assistantId })

    override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
        memories.filter { !it.deleted && it.assistantId == assistantId }

    override suspend fun getActiveMemories(now: Long?): List<MemoryEntity> =
        memories.filter { !it.deleted && !it.archived && (now == null || it.expiresAt == null || it.expiresAt > now) }

    override suspend fun getActiveMemoriesByScopes(scopes: List<String>, now: Long?): List<MemoryEntity> =
        getActiveMemories(now).filter { it.scope in scopes }

    override fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = flowOf(memories.filter { !it.deleted })

    override fun getMemoryCountsFlow(): Flow<List<MemoryCount>> =
        flowOf(memories.filter { !it.deleted }.groupBy { it.assistantId }.map { (assistantId, rows) -> MemoryCount(assistantId, rows.size) })

    override suspend fun getAllMemories(): List<MemoryEntity> = memories.filter { !it.deleted }

    override suspend fun getMemoryById(id: Int): MemoryEntity? = memories.firstOrNull { !it.deleted && it.id == id }

    override suspend fun insertMemory(memory: MemoryEntity): Long {
        val id = memory.id.takeIf { it != 0 } ?: nextId++
        memories.removeAll { it.id == id }
        memories += memory.copy(id = id)
        return id.toLong()
    }

    override suspend fun updateMemory(memory: MemoryEntity) {
        memories.replaceAll { if (it.id == memory.id) memory else it }
    }

    override suspend fun updateContentBlind(id: Int, content: String, updatedAt: Long): Int {
        val index = memories.indexOfFirst { it.id == id }
        if (index < 0) return 0
        memories[index] = memories[index].copy(
            content = content,
            revision = memories[index].revision + 1,
            updatedAt = updatedAt,
        )
        return 1
    }

    override suspend fun updateRecordCas(
        id: Int,
        assistantId: String,
        content: String,
        scope: String,
        kind: String,
        sourceConversationId: String?,
        sourceMessageIdsJson: String,
        supersedesIdsJson: String,
        expiresAt: Long?,
        confidence: Float,
        pinned: Boolean,
        archived: Boolean,
        createdAt: Long,
        updatedAt: Long,
        lastUsedAt: Long?,
        sourceRunId: String?,
        sourceTrigger: String?,
        topicTitle: String?,
        memberIdsJson: String,
        useCount: Int,
        expectedRevision: Long,
        localOnly: Boolean,
    ): Int {
        val index = memories.indexOfFirst { !it.deleted && it.id == id }
        if (index < 0) return 0
        val current = memories[index]
        if (id in failCasIds || current.revision != expectedRevision) return 0
        memories[index] = current.copy(
            assistantId = assistantId,
            content = content,
            scope = scope,
            kind = kind,
            sourceConversationId = sourceConversationId,
            sourceMessageIdsJson = sourceMessageIdsJson,
            supersedesIdsJson = supersedesIdsJson,
            expiresAt = expiresAt,
            confidence = confidence,
            pinned = pinned,
            archived = archived,
            createdAt = createdAt,
            updatedAt = updatedAt,
            lastUsedAt = lastUsedAt,
            revision = current.revision + 1,
            sourceRunId = sourceRunId,
            sourceTrigger = sourceTrigger,
            topicTitle = topicTitle,
            memberIdsJson = memberIdsJson,
            useCount = useCount,
            localOnly = localOnly,
            dirty = !localOnly,
        )
        return 1
    }

    // P2-06 CAS surface: no-op fakes with the SQL guard semantics.
    override suspend fun updateContentCas(
        id: Int,
        content: String,
        expectedRevision: Long,
        updatedAt: Long,
        sourceRunId: String?,
        sourceTrigger: String?,
    ): Int {
        val index = memories.indexOfFirst { it.id == id }
        if (index < 0) return 0
        val current = memories[index]
        if (current.revision != expectedRevision) return 0
        memories[index] = current.copy(
            content = content,
            revision = expectedRevision + 1,
            updatedAt = updatedAt,
            sourceRunId = sourceRunId,
            sourceTrigger = sourceTrigger,
        )
        return 1
    }

    override suspend fun softDeleteCas(id: Int, expectedRevision: Long, updatedAt: Long): Int {
        val index = memories.indexOfFirst { !it.deleted && it.id == id }
        if (index < 0) return 0
        val current = memories[index]
        if (current.revision != expectedRevision) return 0
        memories[index] = current.copy(deleted = true, dirty = !current.localOnly, updatedAt = updatedAt, revision = current.revision + 1)
        return 1
    }

    override suspend fun deleteCas(id: Int, expectedRevision: Long): Int {
        val current = memories.firstOrNull { it.id == id } ?: return 0
        if (current.revision != expectedRevision) return 0
        memories.removeAll { it.id == id }
        return 1
    }

    override suspend fun revisionOf(id: Int): Long? = memories.firstOrNull { !it.deleted && it.id == id }?.revision

    override fun getArchivedMemoriesFlow(): Flow<List<MemoryEntity>> =
        flowOf(memories.filter { !it.deleted && it.archived })

    override suspend fun touchMemories(ids: List<Int>, usedAt: Long) {
        memories.replaceAll {
            if (!it.deleted && it.id in ids) it.copy(lastUsedAt = usedAt, useCount = it.useCount + 1) else it
        }
    }

    override suspend fun softDeleteMemory(id: Int, updatedAt: Long): Int {
        val index = memories.indexOfFirst { !it.deleted && it.id == id }
        if (index < 0) return 0
        val current = memories[index]
        memories[index] = current.copy(deleted = true, dirty = !current.localOnly, updatedAt = updatedAt, revision = current.revision + 1)
        return 1
    }

    override suspend fun softDeleteMemoriesOfAssistant(assistantId: String, updatedAt: Long): Int {
        var count = 0
        memories.replaceAll {
            if (!it.deleted && it.assistantId == assistantId) {
                count++
                it.copy(deleted = true, dirty = !it.localOnly, updatedAt = updatedAt, revision = it.revision + 1)
            } else it
        }
        return count
    }

    override suspend fun deleteMemory(id: Int) {
        memories.removeAll { it.id == id }
    }

    override suspend fun deleteMemoriesOfAssistant(assistantId: String) {
        memories.removeAll { it.assistantId == assistantId }
    }

    override suspend fun getMemoryByUidIncludingDeleted(uid: String): MemoryEntity? = memories.firstOrNull { it.uid == uid }
    override suspend fun getMemoryByIdIncludingDeleted(id: Int): MemoryEntity? = memories.firstOrNull { it.id == id }
    override suspend fun getDirtyMemories(): List<MemoryEntity> = memories.filter { it.dirty }
    override suspend fun hasDirtyMemories(): Boolean = memories.any { it.dirty }
    override suspend fun getAllMemoriesIncludingDeleted(): List<MemoryEntity> = memories.toList()
    override suspend fun updateSyncMetadata(id: Int, uid: String?, syncedRev: Long, dirty: Boolean): Int {
        val index = memories.indexOfFirst { it.id == id }
        if (index < 0) return 0
        memories[index] = memories[index].copy(uid = uid, syncedRev = syncedRev, dirty = dirty)
        return 1
    }
    override suspend fun updateFromSync(
        id: Int, assistantId: String, content: String, scope: String, kind: String,
        expiresAt: Long?, confidence: Float, pinned: Boolean, archived: Boolean, deleted: Boolean,
        createdAt: Long, updatedAt: Long, uid: String, syncedRev: Long,
    ): Int {
        val index = memories.indexOfFirst { it.id == id }
        if (index < 0) return 0
        memories[index] = memories[index].copy(
            assistantId = assistantId, content = content, scope = scope, kind = kind,
            expiresAt = expiresAt, confidence = confidence, pinned = pinned, archived = archived,
            deleted = deleted, createdAt = createdAt, updatedAt = updatedAt,
            uid = uid, syncedRev = syncedRev, dirty = false,
        )
        return 1
    }
    override suspend fun confirmTombstone(id: Int, rev: Long, confirmedAt: Long) {
        val row = getMemoryByIdIncludingDeleted(id) ?: return
        if (row.deleted) updateMemory(row.copy(content = "", dirty = false, syncedRev = rev, updatedAt = confirmedAt))
    }

    override suspend fun resetAllSyncedRev(): Int {
        memories.replaceAll { it.copy(syncedRev = 0L) }
        return memories.size
    }
    override suspend fun purgeConfirmedTombstones(cutoffMs: Long): Int {
        val before = memories.size
        memories.removeAll { it.deleted && !it.dirty && it.updatedAt <= cutoffMs }
        return before - memories.size
    }
}

private class FakeMemoryCandidateDao : MemoryCandidateDAO {
    private val candidates = mutableListOf<MemoryCandidateEntity>()

    override fun getCandidatesFlow(): Flow<List<MemoryCandidateEntity>> = flowOf(candidates.toList())

    override fun getCandidatesByStatusFlow(status: String): Flow<List<MemoryCandidateEntity>> =
        flowOf(candidates.filter { it.status == status })

    override fun countCandidatesByStatusFlow(status: String): Flow<Int> =
        flowOf(candidates.count { it.status == status })

    override suspend fun getCandidatesByStatus(status: String): List<MemoryCandidateEntity> =
        candidates.filter { it.status == status }

    override suspend fun getAllCandidates(): List<MemoryCandidateEntity> = candidates.toList()

    override suspend fun getCandidateById(id: String): MemoryCandidateEntity? = candidates.firstOrNull { it.id == id }

    override suspend fun insert(candidate: MemoryCandidateEntity) {
        candidates.removeAll { it.id == candidate.id }
        candidates += candidate
    }

    override suspend fun insertAll(candidates: List<MemoryCandidateEntity>) {
        candidates.forEach { insert(it) }
    }

    override suspend fun update(candidate: MemoryCandidateEntity) {
        candidates.replaceAll { if (it.id == candidate.id) candidate else it }
    }
}

private class FakeMemoryEventDao : MemoryEventDAO {
    val events = mutableListOf<MemoryEventEntity>()

    override fun getRecentEventsFlow(limit: Int): Flow<List<MemoryEventEntity>> =
        flowOf(events.sortedByDescending { it.createdAt }.take(limit))

    override suspend fun getRecentEvents(limit: Int): List<MemoryEventEntity> =
        events.sortedByDescending { it.createdAt }.take(limit)

    override suspend fun getEventsOfConversation(conversationId: String, limit: Int): List<MemoryEventEntity> =
        events.filter { it.conversationId == conversationId }.sortedByDescending { it.createdAt }.take(limit)

    override suspend fun countEventsSince(eventType: String, createdAfter: Long): Int =
        events.count { it.eventType == eventType && it.createdAt >= createdAfter }

    override suspend fun insert(event: MemoryEventEntity) {
        events.removeAll { it.id == event.id }
        events += event
    }
}
