package app.amber.core.memory.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import androidx.room.withTransaction
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.data.db.dao.MemoryCandidateDAO
import app.amber.agent.data.db.dao.MemoryDAO
import app.amber.agent.data.db.dao.MemoryEventDAO
import app.amber.agent.data.db.entity.MemoryCandidateEntity
import app.amber.agent.data.db.entity.MemoryEntity
import app.amber.agent.data.db.entity.MemoryEventEntity
import app.amber.core.memory.model.MemoryCandidate
import app.amber.core.memory.model.MemoryCandidateStatus
import app.amber.core.memory.model.MemoryEvent
import app.amber.core.memory.model.MemoryEventType
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryRecord
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.safety.isSensitiveMemoryContent
import app.amber.core.model.AssistantMemory
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.core.utils.JsonInstant
import app.amber.feature.runtime.ContentDigest
import java.util.UUID

data class MemoryToolChange(
    val id: Int,
    val revision: Long?,
    val archived: Boolean? = null,
    val pinned: Boolean? = null,
    val scope: MemoryScope? = null,
    val content: String? = null,
    val confidence: Float? = null,
    val expiresAt: Long? = null,
    val clearExpiry: Boolean = false,
    val kind: MemoryKind? = null,
    val localOnly: Boolean? = null,
    val dryRun: Boolean = false,
)

data class MemoryToolResult(
    val status: String,
    val memory: AssistantMemory? = null,
    val sync: String = "failed",
    val oldDigest: String? = null,
)

open class MemoryRepository(
    private val memoryDAO: MemoryDAO,
    private val candidateDAO: MemoryCandidateDAO,
    private val eventDAO: MemoryEventDAO,
    // 生产路径经 DI 恒为非 null；默认 null 仅兼容构造纯 Fake DAO 的单元测试
    private val appDatabase: AppDatabase? = null,
    private val restoreWriteGate: SyncRestoreWriteGate? = null,
    private val specialistBots: app.amber.feature.bot.SpecialistBotStore? = null,
) {
    companion object {
        const val GLOBAL_MEMORY_ID = "__global__"
        const val SHORT_TERM_MEMORY_ID = "__short_term__"
        const val LONG_TERM_MEMORY_ID = "__long_term__"
        /** Cross-platform C-MEM-V1 global agent scope identifier. */
        const val GLOBAL_MEMORY_AGENT_ID = "global"

        /** Trigger label for tool-driven writes (P2-06 provenance). */
        const val TRIGGER_TOOL = "tool"

        /** Trigger label for automatic extraction writes (P2-06 provenance). */
        const val TRIGGER_AUTO_EXTRACTION = "auto_extraction"
        const val TRIGGER_DREAM = "dream"
        /** Trigger label for remote C-MEM-V1 cloud sync writes. */
        const val TRIGGER_CLOUD_SYNC = "cloud_sync"

        val SYNC_ALLOWED_SCOPES: Set<String> = setOf(
            MemoryScope.CORE.wireName,
            MemoryScope.LONG_TERM.wireName,
        )

        val SYNC_ALLOWED_KINDS: Set<String> = setOf(
            MemoryKind.USER.wireName,
            MemoryKind.FEEDBACK.wireName,
            MemoryKind.PROJECT.wireName,
            MemoryKind.REFERENCE.wireName,
            MemoryKind.ROUTINE.wireName,
            MemoryKind.NOTE.wireName,
        )

        val SYNC_GLOBAL_ASSISTANT_IDS: Set<String> = setOf(
            GLOBAL_MEMORY_ID,
            LONG_TERM_MEMORY_ID,
            GLOBAL_MEMORY_AGENT_ID,
        )

        fun isBotBucket(id: String): Boolean = id.startsWith("bot:") && id.length > 4

        internal fun normalizeSyncAgentId(id: String): String = when {
            id.isBlank() || id == GLOBAL_MEMORY_AGENT_ID -> GLOBAL_MEMORY_AGENT_ID
            id.startsWith("bot:") -> id
            else -> "bot:$id" // Older clients used a bare specialist ID.
        }

        fun isGlobalLibraryBucket(assistantId: String): Boolean =
            assistantId in SYNC_GLOBAL_ASSISTANT_IDS || assistantId == SHORT_TERM_MEMORY_ID

        /**
         * C-MEM-V1 eligibility check (I6): only global or specialist bot core/long_term records in the allowed
         * kind set are eligible for cloud synchronization. Excludes short_term, topic,
         * localOnly, sensitive content, and Hub/isolated agent memories.
         */
        fun isSyncEligibleBucketAndClassification(
            assistantId: String,
            scope: String,
            kind: String,
        ): Boolean =
            (assistantId in SYNC_GLOBAL_ASSISTANT_IDS || isBotBucket(assistantId)) &&
                scope in SYNC_ALLOWED_SCOPES &&
                kind in SYNC_ALLOWED_KINDS

        fun isSyncEligibleForUpload(entity: MemoryEntity): Boolean {
            if (entity.localOnly) return false
            if (!isSyncEligibleBucketAndClassification(entity.assistantId, entity.scope, entity.kind)) {
                return false
            }
            if (!entity.deleted && isSensitiveMemoryContent(entity.content)) {
                return false
            }
            return true
        }

        /**
         * Prefix MemoryExtractor puts on a pending candidate's reason to carry
         * the model's intent toward an existing record. acceptCandidate parses
         * it back: "updates" supersedes (archive old + new version),
         * "invalidates" archives the target, "confirms" reinforces it.
         */
        private val INTENT_TARGET_REASON = Regex("^(updates|invalidates|confirms) memory #(\\d+)")
    }

    @Volatile
    private var localMutationListener: (() -> Unit)? = null

    /**
     * Registers a callback invoked only on local sync-eligible memory writes.
     * Remote `fromSync` writes never invoke this listener (C-MEM-V1 invariant I2).
     */
    fun setLocalMutationListener(listener: (() -> Unit)?) {
        localMutationListener = listener
    }

    private fun notifyLocalMutationIfEligible(entity: MemoryEntity?) {
        if (entity == null) return
        if (!isSyncEligibleForUpload(entity)) return
        if (entity.deleted && entity.uid.isNullOrBlank()) return
        localMutationListener?.invoke()
    }

    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<AssistantMemory>> =
        memoryDAO.getMemoriesOfAssistantFlow(assistantId).map { entities ->
            entities.map { it.toAssistantMemory() }
        }.flowOn(Dispatchers.Default)

    suspend fun getMemoriesOfAssistant(assistantId: String): List<AssistantMemory> =
        memoryDAO.getMemoriesOfAssistant(assistantId).map { it.toAssistantMemory() }

    fun getGlobalMemoriesFlow(): Flow<List<AssistantMemory>> = libraryFlow(GLOBAL_MEMORY_ID, MemoryScope.CORE)

    private fun libraryFlow(bucket: String, scope: MemoryScope): Flow<List<AssistantMemory>> =
        memoryDAO.getAllMemoriesFlow().map { entities ->
            entities.filter { it.assistantId == bucket || (isBotBucket(it.assistantId) && it.scope == scope.wireName) }
                .reconciledMemories().map { it.toAssistantMemory() }
        }.flowOn(Dispatchers.Default)

    fun getMemoryCountsFlow(): Flow<Map<String, Int>> =
        memoryDAO.getMemoryCountsFlow().map { rows ->
            rows.associate { it.assistantId to it.count }
        }

    suspend fun getGlobalMemories(): List<AssistantMemory> =
        memoryDAO.getMemoriesOfAssistant(GLOBAL_MEMORY_ID).map { it.toAssistantMemory() }

    /**
     * Read one memory for an edit/delete conflict without asking callers to
     * scan every bucket. The returned revision is the value a subsequent CAS
     * must bind to.
     */
    suspend fun getMemoryById(id: Int): AssistantMemory? =
        memoryDAO.getMemoryById(id)?.toAssistantMemory()

    fun getShortTermMemoriesFlow(): Flow<List<AssistantMemory>> = libraryFlow(SHORT_TERM_MEMORY_ID, MemoryScope.SHORT_TERM)

    suspend fun getShortTermMemories(): List<AssistantMemory> =
        memoryDAO.getMemoriesOfAssistant(SHORT_TERM_MEMORY_ID).map { it.toAssistantMemory() }

    fun getLongTermMemoriesFlow(): Flow<List<AssistantMemory>> = libraryFlow(LONG_TERM_MEMORY_ID, MemoryScope.LONG_TERM)

    suspend fun getLongTermMemories(): List<AssistantMemory> =
        memoryDAO.getMemoriesOfAssistant(LONG_TERM_MEMORY_ID).map { it.toAssistantMemory() }

    open suspend fun getActiveRecords(scopes: Set<MemoryScope>, now: Long = System.currentTimeMillis()): List<MemoryRecord> {
        if (scopes.isEmpty()) return emptyList()
        return memoryDAO.getActiveMemoriesByScopes(scopes.map { it.wireName }, now).filterNot { isBotBucket(it.assistantId) }
            .reconciledMemories().map { it.toRecord() }
    }

    internal fun botBucket(conversationId: String?): String? =
        specialistBots?.findByConversationId(conversationId)?.let { "bot:${it.id}" }

    internal fun syncAgentId(row: MemoryEntity): String =
        row.assistantId.takeIf(::isBotBucket) ?: botBucket(row.sourceConversationId) ?: GLOBAL_MEMORY_AGENT_ID

    internal suspend fun recordsForConversation(scopes: Set<MemoryScope>, now: Long, conversationId: String?): List<MemoryRecord> {
        val shared = getActiveRecords(scopes, now)
        val bot = botBucket(conversationId) ?: return shared
        return shared + memoryDAO.getMemoriesOfAssistant(bot)
            .filter { !it.archived && (it.expiresAt ?: Long.MAX_VALUE) > now && MemoryScope.fromWireName(it.scope) in scopes }
            .reconciledMemories().map { it.toRecord() }
    }

    suspend fun getAllActiveRecords(now: Long = System.currentTimeMillis()): List<MemoryRecord> =
        memoryDAO.getActiveMemories(now).filterNot { isBotBucket(it.assistantId) }
            .reconciledMemories().map { it.toRecord() }

    suspend fun getAllRecords(): List<MemoryRecord> =
        memoryDAO.getAllMemories().map { it.toRecord() }

    suspend fun deleteMemoriesOfAssistant(assistantId: String) = withMemoryWriter {
        val existing = memoryDAO.getMemoriesOfAssistant(assistantId)
        val now = System.currentTimeMillis()
        memoryDAO.softDeleteMemoriesOfAssistant(assistantId, now)
        if (existing.any { !it.uid.isNullOrBlank() && isSyncEligibleForUpload(it.copy(deleted = true)) }) {
            localMutationListener?.invoke()
        }
    }

    suspend fun updateContent(
        id: Int,
        content: String,
        expectedRevision: Long? = null,
    ): AssistantMemory {
        if (expectedRevision != null) {
            return updateContentCas(
                id = id,
                content = content,
                expectedRevision = expectedRevision,
            ).memory
        }
        return withMemoryWriter {
            val old = memoryDAO.getMemoryById(id) ?: error("Memory record #$id not found")
            val affected = memoryDAO.updateContentBlind(
                id = id,
                content = content,
                updatedAt = System.currentTimeMillis(),
            )
            check(affected > 0) { "Memory record #$id not found" }
            val updatedEntity = memoryDAO.getMemoryById(id)
                ?: error("Memory record #$id not found after update")
            finishLocalEdit(old, updatedEntity).toAssistantMemory()
        }
    }

    suspend fun addMemory(assistantId: String, content: String): AssistantMemory {
        val scope = scopeForBucket(assistantId)
        val kind = if (scope == MemoryScope.SHORT_TERM) MemoryKind.PROJECT else MemoryKind.NOTE
        return addMemory(
            scope = scope,
            kind = kind,
            content = content,
            assistantId = assistantId,
        ).toAssistantMemory()
    }

    suspend fun addMemory(
        scope: MemoryScope,
        kind: MemoryKind,
        content: String,
        assistantId: String = bucketForScope(scope),
        sourceConversationId: String? = null,
        sourceMessageIds: List<String> = emptyList(),
        supersedesIds: List<Int> = emptyList(),
        expiresAt: Long? = null,
        confidence: Float = 1f,
        pinned: Boolean = false,
        sourceRunId: String? = null,
        sourceTrigger: String? = null,
        topicTitle: String? = null,
        memberIds: List<Int> = emptyList(),
        localOnly: Boolean = false,
    ): MemoryRecord = withMemoryWriter {
        addMemoryInternal(
            scope = scope,
            kind = kind,
            content = content,
            assistantId = assistantId,
            sourceConversationId = sourceConversationId,
            sourceMessageIds = sourceMessageIds,
            supersedesIds = supersedesIds,
            expiresAt = expiresAt,
            confidence = confidence,
            pinned = pinned,
            sourceRunId = sourceRunId,
            sourceTrigger = sourceTrigger,
            topicTitle = topicTitle,
            memberIds = memberIds,
            localOnly = localOnly,
        )
    }

    private suspend fun addMemoryInternal(
        scope: MemoryScope,
        kind: MemoryKind,
        content: String,
        assistantId: String,
        sourceConversationId: String? = null,
        sourceMessageIds: List<String> = emptyList(),
        supersedesIds: List<Int> = emptyList(),
        expiresAt: Long? = null,
        confidence: Float = 1f,
        pinned: Boolean = false,
        sourceRunId: String? = null,
        sourceTrigger: String? = null,
        topicTitle: String? = null,
        memberIds: List<Int> = emptyList(),
        lastUsedAt: Long? = null,
        useCount: Int = 0,
        localOnly: Boolean = false,
    ): MemoryRecord {
        val now = System.currentTimeMillis()
        // Resolve ownership before assigning a UID, including automatic extraction and reviewed candidates.
        val owner = if (isGlobalLibraryBucket(assistantId)) botBucket(sourceConversationId) ?: assistantId else assistantId
        val eligibleForSync = !localOnly &&
            isSyncEligibleBucketAndClassification(owner, scope.wireName, kind.wireName) &&
            !isSensitiveMemoryContent(content)
        val assignedUid = if (eligibleForSync) UUID.randomUUID().toString() else null
        val id = memoryDAO.insertMemory(
            MemoryEntity(
                assistantId = owner,
                content = content,
                scope = scope.wireName,
                kind = kind.wireName,
                sourceConversationId = sourceConversationId,
                sourceMessageIdsJson = JsonInstant.encodeToString(sourceMessageIds),
                supersedesIdsJson = JsonInstant.encodeToString(supersedesIds.distinct()),
                expiresAt = expiresAt,
                confidence = confidence.coerceIn(0f, 1f),
                pinned = pinned,
                archived = false,
                createdAt = now,
                updatedAt = now,
                revision = 1,
                sourceRunId = sourceRunId,
                sourceTrigger = sourceTrigger,
                topicTitle = topicTitle,
                memberIdsJson = JsonInstant.encodeToString(memberIds.distinct()),
                lastUsedAt = lastUsedAt,
                useCount = useCount,
                uid = assignedUid,
                syncedRev = 0L,
                dirty = eligibleForSync,
                localOnly = localOnly,
                deleted = false,
            )
        ).toInt()
        val createdEntity = memoryDAO.getMemoryById(id) ?: error("Created memory #$id not found")
        notifyLocalMutationIfEligible(createdEntity)
        return createdEntity.toRecord()
    }

    suspend fun upsertRecord(record: MemoryRecord): MemoryRecord = withMemoryWriter {
        upsertRecordInternal(record)
    }

    private suspend fun upsertRecordInternal(record: MemoryRecord): MemoryRecord {
        val baseEntity = record.toEntity()
        if (record.id == 0) {
            val eligibleForSync = !baseEntity.localOnly &&
                !baseEntity.deleted &&
                isSyncEligibleBucketAndClassification(baseEntity.assistantId, baseEntity.scope, baseEntity.kind) &&
                !isSensitiveMemoryContent(baseEntity.content)
            val entityToInsert = baseEntity.copy(
                uid = if (eligibleForSync) UUID.randomUUID().toString() else null,
                syncedRev = 0L,
                dirty = eligibleForSync,
            )
            val id = memoryDAO.insertMemory(entityToInsert).toInt()
            val created = memoryDAO.getMemoryById(id)
            notifyLocalMutationIfEligible(created)
            return created?.toRecord() ?: record.copy(id = id)
        }
        val old = memoryDAO.getMemoryById(baseEntity.id)
            ?: throw MemoryStaleException(baseEntity.id, baseEntity.revision, 0)
        val updatedAt = System.currentTimeMillis()
        val affected = memoryDAO.updateRecordCas(
            id = baseEntity.id,
            assistantId = baseEntity.assistantId,
            content = baseEntity.content,
            scope = baseEntity.scope,
            kind = baseEntity.kind,
            sourceConversationId = baseEntity.sourceConversationId,
            sourceMessageIdsJson = baseEntity.sourceMessageIdsJson,
            supersedesIdsJson = baseEntity.supersedesIdsJson,
            expiresAt = baseEntity.expiresAt,
            confidence = baseEntity.confidence,
            pinned = baseEntity.pinned,
            archived = baseEntity.archived,
            createdAt = baseEntity.createdAt,
            updatedAt = updatedAt,
            lastUsedAt = baseEntity.lastUsedAt,
            sourceRunId = baseEntity.sourceRunId,
            sourceTrigger = baseEntity.sourceTrigger,
            topicTitle = baseEntity.topicTitle,
            memberIdsJson = baseEntity.memberIdsJson,
            useCount = baseEntity.useCount,
            expectedRevision = baseEntity.revision,
            localOnly = baseEntity.localOnly,
        )
        if (affected == 0) {
            val current = memoryDAO.getMemoryById(record.id)
            throw MemoryStaleException(record.id, baseEntity.revision, current?.revision ?: 0)
        }
        val updated = memoryDAO.getMemoryById(record.id)
        return updated?.let { finishLocalEdit(old, it).toRecord() } ?: record
    }

    /** Room commits a dream suggestion's record changes and events together, or none of them. */
    internal suspend fun applyDreamMerge(
        target: MemoryRecord,
        duplicates: List<MemoryRecord>,
        mergedContent: String,
    ): List<MemoryRecord> = withMemoryWriter {
        applyDreamMergeInternal(target, duplicates, mergedContent)
    }

    private suspend fun applyDreamMergeInternal(
        target: MemoryRecord,
        duplicates: List<MemoryRecord>,
        mergedContent: String,
    ): List<MemoryRecord> {
        val localOnly = target.localOnly || duplicates.any { it.localOnly || isSensitiveMemoryContent(it.content) } ||
            isSensitiveMemoryContent(target.content)
        val updated = mutableListOf(upsertRecordInternal(target.copy(content = mergedContent, localOnly = localOnly)))
        addDreamEvent(MemoryEventType.MEMORY_UPDATED, target.id, "Updated by dream merge.")
        duplicates.forEach { duplicate ->
            updated += upsertRecordInternal(duplicate.copy(archived = true))
            addDreamEvent(MemoryEventType.MEMORY_ARCHIVED, duplicate.id, "Archived duplicate by dream merge.")
        }
        return updated
    }

    internal suspend fun applyDreamSupersede(
        oldRecords: List<MemoryRecord>,
        existingReplacement: MemoryRecord?,
        newContent: String,
        scope: MemoryScope,
        kind: MemoryKind,
        confidence: Float,
    ): List<MemoryRecord> = withMemoryWriter {
        applyDreamSupersedeInternal(oldRecords, existingReplacement, newContent, scope, kind, confidence)
    }

    private suspend fun applyDreamSupersedeInternal(
        oldRecords: List<MemoryRecord>,
        existingReplacement: MemoryRecord?,
        newContent: String,
        scope: MemoryScope,
        kind: MemoryKind,
        confidence: Float,
    ): List<MemoryRecord> {
        val localOnly = oldRecords.any { it.localOnly || isSensitiveMemoryContent(it.content) }
        val replacement = if (existingReplacement != null && localOnly && !existingReplacement.localOnly) {
            upsertRecordInternal(existingReplacement.copy(localOnly = true))
        } else if (existingReplacement != null) {
            existingReplacement
        } else {
            addMemoryInternal(
                scope = scope,
                kind = kind,
                assistantId = bucketForScope(scope),
                content = newContent,
                sourceConversationId = oldRecords.firstNotNullOfOrNull { it.sourceConversationId },
                sourceMessageIds = oldRecords.flatMap { it.sourceMessageIds }.distinct(),
                supersedesIds = oldRecords.map { it.id }.distinct(),
                localOnly = localOnly,
                confidence = confidence,
            ).also { created ->
                addDreamEvent(
                    MemoryEventType.MEMORY_CREATED,
                    created.id,
                    "Superseded memories: ${oldRecords.joinToString(",") { it.id.toString() }}.",
                )
            }
        }
        val updated = mutableListOf(replacement)
        oldRecords.forEach { oldRecord ->
            updated += upsertRecordInternal(oldRecord.copy(archived = true))
            addDreamEvent(
                MemoryEventType.MEMORY_ARCHIVED,
                oldRecord.id,
                "Archived by dream supersede -> new #${replacement.id}.",
            )
        }
        return updated
    }

    private suspend fun addDreamEvent(type: MemoryEventType, memoryId: Int, message: String) {
        eventDAO.insert(MemoryEvent(type = type, memoryId = memoryId, message = message).toEntity())
    }

    suspend fun deleteMemory(id: Int) = withMemoryWriter {
        val old = memoryDAO.getMemoryById(id) ?: return@withMemoryWriter
        memoryDAO.softDeleteMemory(id, System.currentTimeMillis())
        notifyLocalMutationIfEligible(old.copy(deleted = true))
    }

    // ---- P2-06 memory write CAS and pollution audit ----

    /**
     * Compare-and-set content update. The revision the approval was bound to
     * must still match: otherwise the write is rejected (0 rows affected) and
     * the caller must re-generate the diff instead of overwriting. The
     * provenance markers record which run/trigger performed the write. The
     * result carries old/new content digests (hashes only) for the audit.
     */
    suspend fun updateContentCas(
        id: Int,
        content: String,
        expectedRevision: Long,
        sourceRunId: String? = null,
        sourceTrigger: String? = null,
        toolBucket: String? = null,
    ): MemoryCasUpdateResult = withMemoryWriter {
        updateContentCasInternal(
            toolBucket = toolBucket,
            id = id,
            content = content,
            expectedRevision = expectedRevision,
            sourceRunId = sourceRunId,
            sourceTrigger = sourceTrigger,
        )
    }

    private suspend fun updateContentCasInternal(
        id: Int,
        content: String,
        expectedRevision: Long,
        sourceRunId: String?,
        sourceTrigger: String?,
        toolBucket: String?,
    ): MemoryCasUpdateResult {
        // A record that vanished since the caller's snapshot is "stale" in the
        // same sense as a revision mismatch — surface it uniformly so callers
        // can fall back to review instead of aborting a batch.
        val old = memoryDAO.getMemoryById(id)
            ?: throw MemoryStaleException(id, expectedRevision, actualRevision = 0)
        old.requireToolAccess(toolBucket)
        // Topic content is dream-synthesized; a by-id content rewrite would let
        // it drift from the member set. Topics change only via the dream applier.
        require(old.kind != MemoryKind.TOPIC.wireName) {
            "Memory record #$id is a dream-managed topic; content edits are rejected."
        }
        val updatedAt = System.currentTimeMillis()
        val affected = memoryDAO.updateContentCas(
            id = id,
            content = content,
            expectedRevision = expectedRevision,
            updatedAt = updatedAt,
            sourceRunId = sourceRunId,
            sourceTrigger = sourceTrigger,
        )
        if (affected == 0) {
            val current = memoryDAO.getMemoryById(id)
            throw MemoryStaleException(id, expectedRevision, current?.revision ?: 0)
        }
        val updatedEntity = memoryDAO.getMemoryById(id)
            ?: error("Memory record #$id not found after update")
        val updated = finishLocalEdit(old, updatedEntity).toAssistantMemory()
        return MemoryCasUpdateResult(
            memory = updated,
            oldDigest = ContentDigest.sha256(old.content),
            newDigest = ContentDigest.sha256(updated.content),
        )
    }

    /**
     * Settings-page edit: replace content and its editable classification in
     * one full-record CAS. Moving scope also moves the assistant bucket so
     * the three library flows stay consistent with the stored scope.
     */
    suspend fun updateMemoryCas(memory: AssistantMemory): MemoryCasUpdateResult = withMemoryWriter {
        updateMemoryCasInternal(memory)
    }

    private suspend fun updateMemoryCasInternal(
        memory: AssistantMemory,
        toolChange: MemoryToolChange? = null,
        runId: String? = null,
    ): MemoryCasUpdateResult {
        val old = memoryDAO.getMemoryById(memory.id) ?: error("Memory record #${memory.id} not found")
        val updatedAt = System.currentTimeMillis()
        val nextAssistantId = if (isGlobalLibraryBucket(old.assistantId)) {
            bucketForScope(memory.scope)
        } else {
            old.assistantId
        }
        val affected = memoryDAO.updateRecordCas(
            id = old.id,
            assistantId = nextAssistantId,
            content = memory.content,
            scope = memory.scope.wireName,
            kind = toolChange?.kind?.wireName ?: old.kind,
            sourceConversationId = old.sourceConversationId,
            sourceMessageIdsJson = old.sourceMessageIdsJson,
            supersedesIdsJson = old.supersedesIdsJson,
            expiresAt = if (toolChange?.clearExpiry == true) null else toolChange?.expiresAt ?: old.expiresAt,
            confidence = toolChange?.confidence ?: old.confidence,
            pinned = memory.pinned,
            archived = old.archived,
            createdAt = old.createdAt,
            updatedAt = updatedAt,
            lastUsedAt = old.lastUsedAt,
            sourceRunId = runId ?: old.sourceRunId,
            sourceTrigger = if (toolChange?.content != null) TRIGGER_TOOL else old.sourceTrigger,
            topicTitle = old.topicTitle,
            memberIdsJson = old.memberIdsJson,
            useCount = old.useCount,
            expectedRevision = memory.revision,
            localOnly = memory.localOnly,
        )
        if (affected == 0) {
            val current = memoryDAO.getMemoryById(memory.id)
            throw MemoryStaleException(memory.id, memory.revision, current?.revision ?: 0)
        }
        val updatedEntity = memoryDAO.getMemoryById(memory.id)
            ?: error("Memory record #${memory.id} not found after update")
        val updated = finishLocalEdit(old, updatedEntity).toAssistantMemory()
        return MemoryCasUpdateResult(
            memory = updated,
            oldDigest = ContentDigest.sha256(old.content),
            newDigest = ContentDigest.sha256(updated.content),
        )
    }

    /** Keep the local ID and history when a previously shareable record becomes private. */
    private suspend fun finishLocalEdit(old: MemoryEntity, updated: MemoryEntity): MemoryEntity {
        val peer = updated.peerSource()
        val edited = if (peer != null && old.content != updated.content) {
            // Attribute the new text to this device without losing the original source message IDs.
            updated.copy(sourceMessageIdsJson = JsonInstant.encodeToString(peer.messageIds)).also {
                memoryDAO.updateMemory(it)
            }
        } else updated
        if (isSyncEligibleForUpload(edited)) {
            val uid = edited.uid ?: UUID.randomUUID().toString()
            if (!edited.dirty || edited.uid == null || edited.syncedRev < 0L) {
                memoryDAO.updateSyncMetadata(edited.id, uid, edited.acceptedRev, dirty = true)
            }
            localMutationListener?.invoke()
            return edited.copy(uid = uid, syncedRev = edited.acceptedRev, dirty = true)
        }

        // A first upload can already have arrived even if its acknowledgment was lost.
        // Retire the old UID with a content-free delete. Re-sharing gets a fresh UID
        // because the server always gives an existing tombstone precedence.
        if (edited.uid != null || edited.dirty || edited.syncedRev != 0L) {
            memoryDAO.updateSyncMetadata(edited.id, null, 0L, dirty = false)
        }
        if (old.uid != null && (isGlobalLibraryBucket(old.assistantId) || isBotBucket(old.assistantId)) &&
            (isSyncEligibleForUpload(old) || old.acceptedRev > 0L)
        ) {
            memoryDAO.insertMemory(
                MemoryEntity(
                    assistantId = old.assistantId,
                    uid = old.uid,
                    syncedRev = old.acceptedRev,
                    deleted = true,
                    dirty = true,
                )
            )
            localMutationListener?.invoke()
        }
        return edited.copy(uid = null, syncedRev = 0L, dirty = false)
    }

    /**
     * Compare-and-set delete. The revision the approval was bound to must
     * still match, otherwise the delete is rejected (no blind removal).
     * Persists a C-MEM-V1 tombstone (`deleted = true, dirty = true`) instead of
     * immediate physical deletion so the deletion propagates across devices.
     * Returns the digest of the removed content for the audit trail.
     */
    suspend fun deleteMemoryCas(id: Int, expectedRevision: Long, toolBucket: String? = null): MemoryCasDeleteResult = withMemoryWriter {
        deleteMemoryCasInternal(id, expectedRevision, toolBucket)
    }

    // UI edits have no tool bucket. Tool writes must respect the same bot boundary as memory_list.
    private fun MemoryEntity.requireToolAccess(toolBucket: String?) {
        require(toolBucket == null || writableBy(toolBucket)) {
            "Memory is unavailable in this conversation"
        }
    }

    private fun MemoryEntity.writableBy(bucket: String) =
        if (bucket == GLOBAL_MEMORY_ID) isGlobalLibraryBucket(assistantId) else assistantId == bucket

    internal suspend fun archivedForTool(bucket: String): List<AssistantMemory> =
        memoryDAO.getArchivedMemoriesFlow().first()
            .filter { isGlobalLibraryBucket(it.assistantId) || it.assistantId == bucket }
            .map { it.toAssistantMemory() }

    // Resolve optional revisions and check ownership inside the same writer as the SQL CAS.
    internal suspend fun changeForTool(
        change: MemoryToolChange,
        bucket: String,
        syncEnabled: Boolean,
        runId: String? = null,
    ): MemoryToolResult = withMemoryWriter {
        val old = memoryDAO.getMemoryById(change.id)?.takeIf { it.writableBy(bucket) }
            ?: return@withMemoryWriter MemoryToolResult("not_found")
        val before = old.toAssistantMemory()
        if (change.revision != null && change.revision != old.revision) {
            return@withMemoryWriter MemoryToolResult("conflict", before, "conflict")
        }
        if ((change.content != null || change.kind != null) && before.kind == MemoryKind.TOPIC) {
            return@withMemoryWriter MemoryToolResult("unsupported")
        }
        val next = before.copy(
            archived = change.archived ?: old.archived,
            kind = change.kind ?: before.kind,
            // Editing a non-uploadable record must not silently opt it into sync.
            localOnly = change.localOnly ?: !isSyncEligibleForUpload(old),
            pinned = change.pinned ?: old.pinned,
            content = change.content ?: old.content,
            confidence = change.confidence ?: old.confidence,
            expiresAt = if (change.clearExpiry) null else change.expiresAt ?: old.expiresAt,
            scope = change.scope ?: before.scope,
        )
        val status = when {
            next == before -> "unchanged"
            change.dryRun -> "would_change"
            else -> {
                when (change.archived) {
                    true -> archiveInternal(old.copy(localOnly = next.localOnly), old.revision, null, null)
                    false -> restoreInternal(old.copy(localOnly = next.localOnly), old.revision)
                    null -> updateMemoryCasInternal(next, change, runId.takeIf { change.content != null })
                }
                addDreamEvent(if (change.archived == true) MemoryEventType.MEMORY_ARCHIVED else MemoryEventType.MEMORY_UPDATED,
                    old.id, if (change.archived == false) "Restored by memory tool." else "Changed by memory tool.")
                "updated"
            }
        }
        val row = if (status == "updated") checkNotNull(memoryDAO.getMemoryById(old.id)) else old
        toolResult(row, status, syncEnabled, old.content)
    }

    private fun toolResult(row: MemoryEntity, status: String, syncEnabled: Boolean, previous: String): MemoryToolResult {
        val sync = when {
            !isSyncEligibleForUpload(row) -> "local_only"
            !syncEnabled -> "disabled"
            row.dirty || row.syncedRev == 0L -> "pending"
            row.syncedRev < 0L -> "failed"
            else -> "synced"
        }
        return MemoryToolResult(status, row.toAssistantMemory(), sync, ContentDigest.sha256(previous))
    }

    internal suspend fun historyForTool(id: Int, bucket: String): List<MemoryEvent>? {
        if (memoryDAO.getMemoryById(id)?.writableBy(bucket) != true) return null
        return getRecentEvents(500).filter { it.memoryId == id }.take(50)
    }

    // Read and validate the entire set before any write. Room rolls the whole merge back on a failed CAS.
    internal suspend fun mergeForTool(
        targets: List<Pair<Int, Long?>>, content: String, dryRun: Boolean,
        bucket: String, syncEnabled: Boolean, runId: String?,
    ): List<MemoryToolResult> = withMemoryWriter {
        require(targets.size in 2..50 && targets.distinctBy { it.first }.size == targets.size && content.isNotBlank())
        val rows = targets.map { (id, _) -> memoryDAO.getMemoryById(id)?.takeIf { it.writableBy(bucket) } }
        val issues = rows.mapIndexed { index, row ->
            val revision = targets[index].second
            when {
                row == null -> MemoryToolResult("not_found")
                revision != null && revision != row.revision -> MemoryToolResult("conflict", row.toAssistantMemory(), "conflict")
                row.archived || row.kind == MemoryKind.TOPIC.wireName -> MemoryToolResult("unsupported")
                else -> null
            }
        }
        if (issues.any { it != null }) return@withMemoryWriter issues.mapIndexed { i, issue ->
            issue ?: toolResult(checkNotNull(rows[i]), "skipped", syncEnabled, rows[i]!!.content)
        }
        val records = rows.filterNotNull()
        val primary = records.first()
        val privateMerge = records.any { it.localOnly || isSensitiveMemoryContent(it.content) ||
            it.scope == MemoryScope.SHORT_TERM.wireName && primary.scope != it.scope }
        records.mapIndexed { index, row ->
            if (dryRun) return@mapIndexed toolResult(row, "would_change", syncEnabled, row.content)
            if (index == 0) {
                val change = MemoryToolChange(row.id, row.revision, content = content, localOnly = privateMerge)
                updateMemoryCasInternal(row.toAssistantMemory().copy(content = content, localOnly = privateMerge), change, runId)
                addDreamEvent(MemoryEventType.MEMORY_UPDATED, row.id, "Merged records: " + records.drop(1).joinToString { it.id.toString() })
            } else {
                archiveInternal(row, row.revision, null, null)
                addDreamEvent(MemoryEventType.MEMORY_ARCHIVED, row.id, "Merged into #${primary.id}.")
            }
            toolResult(checkNotNull(memoryDAO.getMemoryById(row.id)), "updated", syncEnabled, row.content)
        }
    }

    private suspend fun deleteMemoryCasInternal(id: Int, expectedRevision: Long, toolBucket: String?): MemoryCasDeleteResult {
        val old = memoryDAO.getMemoryById(id) ?: error("Memory record #$id not found")
        old.requireToolAccess(toolBucket)
        if (old.revision != expectedRevision) {
            throw MemoryStaleException(id, expectedRevision, old.revision)
        }
        val affected = memoryDAO.softDeleteCas(id, expectedRevision, System.currentTimeMillis())
        if (affected == 0) {
            val current = memoryDAO.getMemoryById(id)
            throw MemoryStaleException(id, expectedRevision, current?.revision ?: 0)
        }
        notifyLocalMutationIfEligible(old.copy(deleted = true))
        return MemoryCasDeleteResult(
            memoryId = id,
            oldDigest = ContentDigest.sha256(old.content),
        )
    }

    /** Current revision of a memory record, or null when it does not exist. */
    suspend fun memoryRevision(id: Int): Long? = memoryDAO.revisionOf(id)

    open suspend fun touchMemories(ids: List<Int>, usedAt: Long = System.currentTimeMillis()) = withMemoryWriter {
        if (ids.isNotEmpty()) {
            memoryDAO.touchMemories(ids, usedAt)
        }
    }

    /** Reinforce a memory without rewriting it (extraction "confirm" action). */
    suspend fun reinforceMemory(id: Int, usedAt: Long = System.currentTimeMillis()) =
        touchMemories(listOf(id), usedAt)

    /** Archived records visible to the library's 已归档 section. */
    fun getArchivedMemoriesFlow(): Flow<List<AssistantMemory>> =
        memoryDAO.getArchivedMemoriesFlow().map { entities ->
            entities.map { it.toAssistantMemory() }
        }.flowOn(Dispatchers.Default)

    /**
     * Archive one record with a CAS bound to [expectedRevision]; a revision
     * mismatch throws [MemoryStaleException] instead of touching the newer row.
     */
    suspend fun archiveMemoryCas(
        id: Int,
        expectedRevision: Long,
        sourceRunId: String? = null,
        sourceTrigger: String? = null,
    ): MemoryRecord = withMemoryWriter {
        val old = memoryDAO.getMemoryById(id)
            ?: throw MemoryStaleException(id, expectedRevision, actualRevision = 0)
        if (old.archived) return@withMemoryWriter old.toRecord()
        archiveInternal(old, expectedRevision, sourceRunId, sourceTrigger).toRecord()
    }

    /**
     * Restore an archived record. A stale expiresAt is cleared on restore so
     * the revived row is not re-archived by the next maintenance pass.
     */
    suspend fun restoreMemory(id: Int, expectedRevision: Long): MemoryRecord = withMemoryWriter {
        val old = memoryDAO.getMemoryById(id)
            ?: throw MemoryStaleException(id, expectedRevision, actualRevision = 0)
        restoreInternal(old, expectedRevision).toRecord()
    }

    private suspend fun restoreInternal(old: MemoryEntity, expectedRevision: Long): MemoryEntity {
        val id = old.id
        val now = System.currentTimeMillis()
        val affected = memoryDAO.updateRecordCas(
            id = old.id,
            assistantId = old.assistantId,
            content = old.content,
            scope = old.scope,
            kind = old.kind,
            sourceConversationId = old.sourceConversationId,
            sourceMessageIdsJson = old.sourceMessageIdsJson,
            supersedesIdsJson = old.supersedesIdsJson,
            expiresAt = old.expiresAt?.takeIf { it > now },
            confidence = old.confidence,
            pinned = old.pinned,
            archived = false,
            createdAt = old.createdAt,
            updatedAt = now,
            lastUsedAt = old.lastUsedAt,
            sourceRunId = old.sourceRunId,
            sourceTrigger = old.sourceTrigger,
            topicTitle = old.topicTitle,
            memberIdsJson = old.memberIdsJson,
            useCount = old.useCount,
            expectedRevision = expectedRevision,
            localOnly = old.localOnly,
        )
        if (affected == 0) {
            val current = memoryDAO.getMemoryById(id)
            throw MemoryStaleException(id, expectedRevision, current?.revision ?: 0)
        }
        val restored = memoryDAO.getMemoryById(id) ?: error("Memory record #$id not found after restore")
        return finishLocalEdit(old, restored)
    }

    /**
     * Supersede-style update: archive the old record and insert a new version
     * linked through supersedesIds, so the previous wording stays recoverable
     * in the archive. The archive is CAS-bound to the snapshot the caller saw;
     * a stale snapshot throws [MemoryStaleException] before any row changes.
     */
    suspend fun supersedeMemory(
        targetId: Int,
        newContent: String,
        expectedRevision: Long,
        confidence: Float? = null,
        expiresAt: Long? = null,
        sourceConversationId: String? = null,
        sourceMessageIds: List<String>? = null,
        sourceRunId: String? = null,
        sourceTrigger: String? = null,
    ): MemoryRecord = withMemoryWriter {
        supersedeInternal(
            targetId, newContent, expectedRevision, confidence, expiresAt,
            sourceConversationId, sourceMessageIds, sourceRunId, sourceTrigger,
        )
    }

    private suspend fun supersedeInternal(
        targetId: Int,
        newContent: String,
        expectedRevision: Long,
        confidence: Float?,
        expiresAt: Long?,
        sourceConversationId: String?,
        sourceMessageIds: List<String>?,
        sourceRunId: String?,
        sourceTrigger: String?,
        localOnly: Boolean = false,
    ): MemoryRecord {
        val old = memoryDAO.getMemoryById(targetId)
            ?: throw MemoryStaleException(targetId, expectedRevision, actualRevision = 0)
        require(old.kind != MemoryKind.TOPIC.wireName) {
            "Memory record #$targetId is a dream-managed topic; supersede is rejected."
        }
        require(!old.archived) { "Memory record #$targetId is already archived." }
        // Reject the stale snapshot before any write — outside a transaction
        // (test fakes without AppDatabase) an inserted-then-failed archive
        // would orphan the replacement.
        if (old.revision != expectedRevision) {
            throw MemoryStaleException(targetId, expectedRevision, old.revision)
        }
        val created = addMemoryInternal(
            scope = MemoryScope.fromWireName(old.scope),
            kind = MemoryKind.fromWireName(old.kind),
            content = newContent,
            assistantId = old.assistantId,
            sourceConversationId = sourceConversationId ?: old.sourceConversationId,
            sourceMessageIds = sourceMessageIds ?: decodeStringList(old.sourceMessageIdsJson),
            supersedesIds = listOf(old.id),
            // A superseded record whose expiry already passed must not birth
            // a newborn zombie — the new version is fresh information.
            expiresAt = expiresAt ?: old.expiresAt?.takeIf { it > System.currentTimeMillis() },
            confidence = confidence ?: old.confidence,
            pinned = old.pinned,
            sourceRunId = sourceRunId ?: old.sourceRunId,
            sourceTrigger = sourceTrigger ?: old.sourceTrigger,
            // The replacement inherits the old record's reinforcement evidence:
            // promotion credit must survive a version rewrite.
            lastUsedAt = old.lastUsedAt,
            useCount = old.useCount,
            localOnly = localOnly || old.localOnly || isSensitiveMemoryContent(old.content),
        )
        archiveInternal(old, expectedRevision, sourceRunId, sourceTrigger)
        return created
    }

    private suspend fun archiveInternal(
        old: MemoryEntity,
        expectedRevision: Long,
        sourceRunId: String?,
        sourceTrigger: String?,
    ): MemoryEntity {
        val affected = memoryDAO.updateRecordCas(
            id = old.id,
            assistantId = old.assistantId,
            content = old.content,
            scope = old.scope,
            kind = old.kind,
            sourceConversationId = old.sourceConversationId,
            sourceMessageIdsJson = old.sourceMessageIdsJson,
            supersedesIdsJson = old.supersedesIdsJson,
            expiresAt = old.expiresAt,
            confidence = old.confidence,
            pinned = old.pinned,
            archived = true,
            createdAt = old.createdAt,
            updatedAt = System.currentTimeMillis(),
            lastUsedAt = old.lastUsedAt,
            sourceRunId = sourceRunId ?: old.sourceRunId,
            sourceTrigger = sourceTrigger ?: old.sourceTrigger,
            topicTitle = old.topicTitle,
            memberIdsJson = old.memberIdsJson,
            useCount = old.useCount,
            expectedRevision = expectedRevision,
            localOnly = old.localOnly,
        )
        if (affected == 0) {
            val current = memoryDAO.getMemoryById(old.id)
            throw MemoryStaleException(old.id, expectedRevision, current?.revision ?: 0)
        }
        val archivedEntity = memoryDAO.getMemoryById(old.id) ?: old
        return finishLocalEdit(old, archivedEntity)
    }

    fun getPendingCandidatesFlow(): Flow<List<MemoryCandidate>> =
        candidateDAO.getCandidatesByStatusFlow(MemoryCandidateStatus.PENDING.wireName).map { list ->
            list.map { it.toCandidate() }
        }.flowOn(Dispatchers.Default)

    fun getPendingCandidateCountFlow(): Flow<Int> =
        candidateDAO.countCandidatesByStatusFlow(MemoryCandidateStatus.PENDING.wireName)

    suspend fun getPendingCandidates(): List<MemoryCandidate> =
        candidateDAO.getCandidatesByStatus(MemoryCandidateStatus.PENDING.wireName).map { it.toCandidate() }

    suspend fun getAllCandidates(): List<MemoryCandidate> =
        candidateDAO.getAllCandidates().map { it.toCandidate() }

    suspend fun addCandidate(candidate: MemoryCandidate) = withMemoryWriter {
        candidateDAO.insert(candidate.toEntity())
    }

    suspend fun addCandidates(candidates: List<MemoryCandidate>) = withMemoryWriter {
        if (candidates.isNotEmpty()) {
            candidateDAO.insertAll(candidates.map { it.toEntity() })
        }
    }

    suspend fun updateCandidate(candidate: MemoryCandidate) = withMemoryWriter {
        updateCandidateInternal(candidate)
    }

    private suspend fun updateCandidateInternal(candidate: MemoryCandidate) {
        candidateDAO.update(candidate.copy(updatedAt = System.currentTimeMillis()).toEntity())
    }

    /** Null means an invalidation was already satisfied because its target was deleted. */
    suspend fun acceptCandidate(id: String): MemoryRecord? = withMemoryWriter {
        acceptCandidateInternal(id)
    }

    private suspend fun acceptCandidateInternal(id: String): MemoryRecord? {
            val candidate = candidateDAO.getCandidateById(id)?.toCandidate()
                ?: error("Memory candidate #$id not found")
            check(candidate.status == MemoryCandidateStatus.PENDING) {
                "Memory candidate #$id is already ${candidate.status.wireName}"
            }
            // A candidate carrying an intent prefix ("updates|invalidates|
            // confirms memory #N: ...", emitted by MemoryExtractor) is applied
            // to the target so accepting it cannot duplicate the still-live
            // record. The target's current revision is used because the
            // reviewer's approval applies to the record as it stands now; a
            // stale write aborts and keeps the candidate pending instead of
            // inserting a duplicate.
            val intent = INTENT_TARGET_REASON.find(candidate.reason)
            val intentSource = intent
                ?.groupValues?.get(2)?.toIntOrNull()
                ?.let { memoryDAO.getMemoryByIdIncludingDeleted(it) }
            val owner = botBucket(candidate.sourceConversationId)
            val intentTarget = intentSource?.takeUnless { it.deleted ||
                (owner != null || isBotBucket(it.assistantId)) && owner != it.assistantId
            }
            suspend fun insertReviewedCandidate(): MemoryRecord = addMemoryInternal(
                scope = candidate.scope,
                kind = candidate.kind,
                content = candidate.content,
                assistantId = owner ?: intentSource?.assistantId?.takeUnless { isGlobalLibraryBucket(it) || isBotBucket(it) }
                    ?: bucketForScope(candidate.scope),
                sourceConversationId = candidate.sourceConversationId,
                sourceMessageIds = candidate.sourceMessageIds,
                expiresAt = candidate.expiresAt,
                confidence = candidate.confidence,
                localOnly = candidate.sensitive || intentSource?.let { it.localOnly || isSensitiveMemoryContent(it.content) } == true,
            )
            val targetMutable = intentTarget != null &&
                !intentTarget.archived &&
                intentTarget.scope != MemoryScope.CORE.wireName &&
                intentTarget.kind != MemoryKind.TOPIC.wireName
            val record = when (intent?.groupValues?.get(1)) {
                "invalidates" -> if (targetMutable) {
                    archiveInternal(intentTarget!!, intentTarget.revision, candidate.sourceConversationId, TRIGGER_AUTO_EXTRACTION)
                        .toRecord()
                } else {
                    // The target is gone or already archived — the invalidation
                    // outcome holds without a new record.
                    intentTarget?.toRecord()
                }

                "confirms" -> {
                    // Reinforce only a live mutable target; an archived or
                    // immutable target gets the fact re-added as a new record.
                    if (targetMutable) {
                        memoryDAO.touchMemories(listOf(intentTarget!!.id), System.currentTimeMillis())
                        memoryDAO.getMemoryById(intentTarget.id)!!.toRecord()
                    } else {
                        insertReviewedCandidate()
                    }
                }

                else -> if (targetMutable) {
                    // "updates" (or an unrecognized prefix on a valid target)
                    // supersedes: new version linked to the archived old one.
                    supersedeInternal(
                        targetId = intentTarget!!.id,
                        newContent = candidate.content,
                        expectedRevision = intentTarget.revision,
                        confidence = candidate.confidence,
                        expiresAt = candidate.expiresAt,
                        sourceConversationId = candidate.sourceConversationId,
                        sourceMessageIds = candidate.sourceMessageIds,
                        sourceRunId = candidate.sourceConversationId,
                        sourceTrigger = TRIGGER_AUTO_EXTRACTION,
                        localOnly = candidate.sensitive,
                    )
                } else {
                    insertReviewedCandidate()
                }
            }
        updateCandidateInternal(candidate.copy(status = MemoryCandidateStatus.ACCEPTED))
        eventDAO.insert(
            MemoryEvent(
                type = MemoryEventType.CANDIDATE_ACCEPTED,
                conversationId = candidate.sourceConversationId,
                memoryId = record?.id,
                candidateId = candidate.id,
                message = "Candidate accepted.",
            ).toEntity()
        )
        return record
    }

    fun getRecentEventsFlow(limit: Int = 100): Flow<List<MemoryEvent>> =
        eventDAO.getRecentEventsFlow(limit).map { list -> list.map { it.toEvent() } }

    suspend fun getRecentEvents(limit: Int = 100): List<MemoryEvent> =
        eventDAO.getRecentEvents(limit).map { it.toEvent() }

    suspend fun countEventsSince(type: MemoryEventType, createdAfter: Long): Int =
        eventDAO.countEventsSince(type.wireName, createdAfter)

    suspend fun addEvent(event: MemoryEvent) = withMemoryWriter {
        eventDAO.insert(event.toEntity())
    }

    // ---- C-MEM-V1 cloud sync helpers (`fromSync` never touches `revision` or local listener) ----

    suspend fun getDirtyMemories(): List<MemoryEntity> = memoryDAO.getDirtyMemories()

    suspend fun hasDirtyMemories(): Boolean = memoryDAO.hasDirtyMemories()

    suspend fun getAllMemoriesIncludingDeleted(): List<MemoryEntity> =
        memoryDAO.getAllMemoriesIncludingDeleted()

    suspend fun getMemoryByUidIncludingDeleted(uid: String): MemoryEntity? =
        memoryDAO.getMemoryByUidIncludingDeleted(uid)

    /**
     * Backfills UUIDs and sets `dirty = true` on existing sync-eligible local records when cloud
     * memory sync is enabled for the first time (or after switching gateways). Never increments
     * `MemoryEntity.revision` and never triggers the local mutation listener.
     */
    suspend fun backfillSyncEligibleRecordsForFirstSync(resetSyncedRev: Boolean = false): Int = withMemoryWriter {
        if (resetSyncedRev) {
            memoryDAO.resetAllSyncedRev()
        }
        var updatedCount = 0
        val all = memoryDAO.getAllMemoriesIncludingDeleted()
        for (entity in all) {
            if (!isSyncEligibleForUpload(entity)) continue
            if (entity.deleted) {
                if (resetSyncedRev && !entity.uid.isNullOrBlank()) {
                    // The previous gateway confirmed the delete. A re-paired gateway may still have the live row.
                    memoryDAO.updateSyncMetadata(entity.id, entity.uid, 0L, dirty = true)
                    updatedCount++
                }
                continue
            }
            val needsUid = entity.uid.isNullOrBlank()
            val needsDirty = resetSyncedRev || entity.syncedRev == 0L || needsUid
            if (needsUid || needsDirty) {
                val uid = entity.uid?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
                val nextSyncedRev = if (resetSyncedRev) 0L else entity.syncedRev
                memoryDAO.updateSyncMetadata(
                    id = entity.id,
                    uid = uid,
                    syncedRev = nextSyncedRev,
                    dirty = true,
                )
                updatedCount++
            }
        }
        updatedCount
    }

    suspend fun ensureUidForSync(entity: MemoryEntity): MemoryEntity? = withMemoryWriter {
        val current = memoryDAO.getMemoryByIdIncludingDeleted(entity.id) ?: return@withMemoryWriter null
        if (!current.dirty) return@withMemoryWriter null
        if (!current.uid.isNullOrBlank() || current.deleted || !isSyncEligibleForUpload(current)) {
            return@withMemoryWriter current.copy(syncedRev = current.acceptedRev)
        }
        val uid = UUID.randomUUID().toString()
        memoryDAO.updateSyncMetadata(current.id, uid, current.syncedRev, dirty = true)
        current.copy(uid = uid)
    }

    /** Acknowledges only the mutation that was sent. A newer edit still needs its own push. */
    suspend fun markPushResultApplied(
        pushed: MemoryEntity,
        newRev: Long,
        confirmedAtMs: Long = System.currentTimeMillis(),
    ) = withMemoryWriter {
        val current = memoryDAO.getMemoryByIdIncludingDeleted(pushed.id) ?: return@withMemoryWriter
        if (current.uid != pushed.uid) return@withMemoryWriter
        // amberd confirms an already absent UID with unchanged/rev=0.
        val confirmedRev = maxOf(current.acceptedRev, newRev)
        if (current.deleted && current.dirty && pushed.deleted && current.revision == pushed.revision) {
            // Once confirmed, updatedAt measures local retention, including offline deletes.
            memoryDAO.confirmTombstone(current.id, confirmedRev, confirmedAtMs)
        } else {
            memoryDAO.updateSyncMetadata(
                current.id, current.uid, confirmedRev,
                dirty = current.revision != pushed.revision && current.dirty,
            )
        }
    }

    /** The canonical row may have a pending mutation of its own. */
    suspend fun markPushResultDuplicate(
        pushed: MemoryEntity,
        canonicalUid: String,
        newRev: Long,
    ) = withMemoryWriter {
        remapDuplicate(pushed, canonicalUid, newRev)
    }

    private suspend fun remapDuplicate(pushed: MemoryEntity, canonicalUid: String, newRev: Long): Boolean {
        val current = memoryDAO.getMemoryByIdIncludingDeleted(pushed.id) ?: return false
        if (current.uid != pushed.uid) return false
        val canonical = memoryDAO.getMemoryByUidIncludingDeleted(canonicalUid)
        if (canonical != null && canonical.id != current.id) {
            if (current.peerSource()?.originDeviceId != canonical.peerSource()?.originDeviceId ||
                syncAgentId(current) != syncAgentId(canonical)
            ) {
                if (current.revision == pushed.revision) memoryDAO.updateSyncMetadata(current.id, current.uid, current.syncedRev, false)
                return false
            }
            if (current.revision == pushed.revision || current.deleted) {
                memoryDAO.deleteMemory(current.id)
            }
            // An edit made to the second row while the request was in flight
            // remains a distinct pending write under its original UID.
        } else {
            memoryDAO.updateSyncMetadata(
                current.id, canonicalUid, maxOf(current.acceptedRev, newRev),
                dirty = current.revision != pushed.revision && current.dirty,
            )
        }
        return true
    }

    /**
     * Applies an authoritative remote `SyncMemory` record (`fromSync`) for pull or push-conflict overwrite.
     * Strictly satisfies C-MEM-V1 invariants:
     * - sets `dirty = false`
     * - does NOT touch `MemoryEntity.revision`
     * - does NOT invoke [localMutationListener] (I2)
     */
    suspend fun applyRemoteMemoryFromSync(
        uid: String,
        rev: Long,
        scopeWire: String,
        kindWire: String,
        content: String,
        pinned: Boolean,
        archived: Boolean,
        deleted: Boolean,
        expiresAt: Long?,
        confidence: Float,
        createdAtMs: Long,
        updatedAtMs: Long,
        expectedPush: MemoryEntity? = null,
        pushAccepted: Boolean = false,
        duplicateOf: MemoryEntity? = null,
        confirmedAtMs: Long = System.currentTimeMillis(),
        agentId: String = GLOBAL_MEMORY_AGENT_ID,
        originDeviceId: String? = null,
        originDeviceName: String? = null,
    ) = withMemoryWriter {
        if (uid.isBlank() || scopeWire !in SYNC_ALLOWED_SCOPES || kindWire !in SYNC_ALLOWED_KINDS) return@withMemoryWriter
        val owner = normalizeSyncAgentId(agentId)
        if (owner != GLOBAL_MEMORY_AGENT_ID && !isBotBucket(owner)) return@withMemoryWriter
        val bucket = if (isBotBucket(owner)) owner else bucketForScope(MemoryScope.fromWireName(scopeWire))
        if (duplicateOf != null && !remapDuplicate(duplicateOf, uid, rev)) return@withMemoryWriter
        val target = memoryDAO.getMemoryByUidIncludingDeleted(uid)
        if (expectedPush != null && (target == null || expectedPush.id != target.id || expectedPush.uid != uid)) {
            return@withMemoryWriter
        }
        if (target != null) {
            if (!isSyncEligibleForUpload(target) || rev < target.acceptedRev || (target.deleted && !deleted)) return@withMemoryWriter
            if (target.syncedRev < 0L && rev == target.acceptedRev && !pushAccepted) return@withMemoryWriter
            if (target.dirty && (expectedPush == null || target.revision != expectedPush.revision)) {
                if (pushAccepted && expectedPush != null) {
                    memoryDAO.updateSyncMetadata(target.id, uid, rev, dirty = true)
                }
                return@withMemoryWriter
            }
        }
        val base = target ?: MemoryEntity(assistantId = bucket, uid = uid, sourceTrigger = TRIGGER_CLOUD_SYNC)
        val created = createdAtMs.takeIf { it > 0L } ?: base.createdAt
        val retainedAt = if (base.deleted && !base.dirty) base.updatedAt else confirmedAtMs
        val synced = base.copy(
            // An explicit bot scope also applies to self acknowledgements. Legacy responses may omit it.
            assistantId = if (isBotBucket(bucket)) bucket else base.assistantId.takeIf(::isBotBucket) ?: bucket,
            sourceMessageIdsJson = if (originDeviceId == null) base.sourceMessageIdsJson else
                sourceJson(decodeStringList(base.sourceMessageIdsJson), originDeviceId, originDeviceName),
            content = if (deleted) "" else content,
            scope = scopeWire,
            kind = kindWire,
            expiresAt = expiresAt,
            confidence = confidence.coerceIn(0f, 1f),
            pinned = pinned,
            archived = archived,
            deleted = deleted,
            createdAt = created,
            updatedAt = if (deleted) retainedAt else updatedAtMs.takeIf { it > 0L } ?: created,
            syncedRev = rev,
            dirty = false,
        )
        if (target == null) memoryDAO.insertMemory(synced) else memoryDAO.updateMemory(synced)
    }

    // A rejected revision is stored inverted so even base revision zero survives a retry.
    private val MemoryEntity.acceptedRev: Long get() = if (syncedRev < 0L) syncedRev.inv() else syncedRev

    suspend fun clearDirtyWithoutSync(snapshot: MemoryEntity, rejected: Boolean = false) = withMemoryWriter {
        val current = memoryDAO.getMemoryByIdIncludingDeleted(snapshot.id) ?: return@withMemoryWriter
        if (!current.dirty || current.uid != snapshot.uid || current.revision != snapshot.revision) return@withMemoryWriter
        memoryDAO.updateSyncMetadata(
            id = current.id,
            uid = current.uid,
            syncedRev = if (rejected) current.acceptedRev.inv() else current.acceptedRev,
            dirty = false,
        )
    }

    /**
     * `resetRequired` recovery: after full pull from `since = 0`, marks any sync-eligible active
     * local record missing from the snapshot dirty. Preserve its last synced revision so the
     * server can distinguish a pruned tombstone from a never-synced UID.
     */
    suspend fun markUnknownLocalMemoriesDirtyForReset(knownRemoteUids: Set<String>): Int = withMemoryWriter {
        var marked = 0
        val all = memoryDAO.getAllMemoriesIncludingDeleted()
        for (entity in all) {
            if (entity.deleted || entity.localOnly) continue
            if (!isSyncEligibleBucketAndClassification(entity.assistantId, entity.scope, entity.kind)) continue
            if (isSensitiveMemoryContent(entity.content)) continue
            val existingUid = entity.uid?.takeIf { it.isNotBlank() }
            if (existingUid == null || existingUid !in knownRemoteUids) {
                val uid = existingUid ?: UUID.randomUUID().toString()
                memoryDAO.updateSyncMetadata(
                    id = entity.id,
                    uid = uid,
                    syncedRev = entity.syncedRev,
                    dirty = true,
                )
                marked++
            }
        }
        marked
    }

    /** Physically deletes clean tombstones after the local retention period. */
    suspend fun purgeConfirmedTombstones(cutoffMs: Long): Int = withMemoryWriter {
        memoryDAO.purgeConfirmedTombstones(cutoffMs)
    }

    private suspend fun <T> withMemoryWriter(block: suspend () -> T): T {
        suspend fun write(): T {
            val db = appDatabase ?: return block()
            return db.withTransaction(block)
        }
        val gate = restoreWriteGate
        return if (gate == null) write() else gate.withCurrentWriterOrCancel { write() }
    }

    private fun MemoryEntity.toAssistantMemory() = AssistantMemory(
        originDeviceName = peerSource()?.originDeviceName,
        id = id,
        content = content,
        scope = MemoryScope.fromWireName(scope),
        kind = MemoryKind.fromWireName(kind),
        expiresAt = expiresAt,
        confidence = confidence,
        pinned = pinned,
        archived = archived,
        revision = revision,
        sourceRunId = sourceRunId,
        sourceTrigger = sourceTrigger,
        topicTitle = topicTitle,
        memberIds = decodeIntList(memberIdsJson),
        sourceConversationId = sourceConversationId,
        sourceMessageIds = decodeStringList(sourceMessageIdsJson),
        supersedesIds = decodeIntList(supersedesIdsJson),
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastUsedAt = lastUsedAt,
        useCount = useCount,
        localOnly = localOnly,
    )

    private fun MemoryRecord.toAssistantMemory() = AssistantMemory(
        originDeviceName = originDeviceName,
        id = id,
        content = content,
        scope = scope,
        kind = kind,
        expiresAt = expiresAt,
        confidence = confidence,
        pinned = pinned,
        archived = archived,
        revision = revision,
        sourceRunId = sourceRunId,
        sourceTrigger = sourceTrigger,
        topicTitle = topicTitle,
        memberIds = memberIds,
        sourceConversationId = sourceConversationId,
        sourceMessageIds = sourceMessageIds,
        supersedesIds = supersedesIds,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastUsedAt = lastUsedAt,
        useCount = useCount,
        localOnly = localOnly,
    )

    private fun MemoryEntity.toRecord(source: SyncedMemorySource? = peerSource()) = MemoryRecord(
        originDeviceName = source?.originDeviceName,
        originDeviceId = source?.originDeviceId,
        id = id,
        content = content,
        scope = MemoryScope.fromWireName(scope),
        kind = MemoryKind.fromWireName(kind),
        assistantId = assistantId,
        sourceConversationId = sourceConversationId,
        sourceMessageIds = source?.messageIds ?: decodeStringList(sourceMessageIdsJson),
        supersedesIds = decodeIntList(supersedesIdsJson),
        expiresAt = expiresAt,
        confidence = confidence,
        pinned = pinned,
        archived = archived,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastUsedAt = lastUsedAt,
        topicTitle = topicTitle,
        memberIds = decodeIntList(memberIdsJson),
        revision = revision,
        sourceRunId = sourceRunId,
        sourceTrigger = sourceTrigger,
        useCount = useCount,
        uid = uid,
        syncedRev = syncedRev,
        dirty = dirty,
        localOnly = localOnly,
        deleted = deleted,
    )

    private fun MemoryRecord.toEntity() = MemoryEntity(
        id = id,
        assistantId = assistantId.ifBlank { bucketForScope(scope) },
        content = content,
        scope = scope.wireName,
        kind = kind.wireName,
        sourceConversationId = sourceConversationId,
        sourceMessageIdsJson = sourceJson(sourceMessageIds, originDeviceId, originDeviceName),
        supersedesIdsJson = JsonInstant.encodeToString(supersedesIds.distinct()),
        expiresAt = expiresAt,
        confidence = confidence.coerceIn(0f, 1f),
        pinned = pinned,
        archived = archived,
        createdAt = createdAt.takeIf { it > 0 } ?: System.currentTimeMillis(),
        // Inserts keep the record's timestamp (imports preserve file state);
        // the update path overrides updatedAt via its own DAO parameter.
        updatedAt = updatedAt.takeIf { it > 0 } ?: System.currentTimeMillis(),
        lastUsedAt = lastUsedAt,
        topicTitle = topicTitle,
        memberIdsJson = JsonInstant.encodeToString(memberIds.distinct()),
        revision = revision.takeIf { it > 0 } ?: 1,
        sourceRunId = sourceRunId,
        sourceTrigger = sourceTrigger,
        useCount = useCount,
        uid = uid,
        syncedRev = syncedRev,
        dirty = dirty,
        localOnly = localOnly,
        deleted = deleted,
    )

    private fun MemoryCandidateEntity.toCandidate() = MemoryCandidate(
        id = id,
        content = content,
        scope = MemoryScope.fromWireName(scope),
        kind = MemoryKind.fromWireName(kind),
        sourceConversationId = sourceConversationId,
        sourceMessageIds = decodeStringList(sourceMessageIdsJson),
        expiresAt = expiresAt,
        confidence = confidence,
        reason = reason,
        sensitive = sensitive,
        status = MemoryCandidateStatus.fromWireName(status),
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun MemoryCandidate.toEntity() = MemoryCandidateEntity(
        id = id,
        content = content,
        scope = scope.wireName,
        kind = kind.wireName,
        sourceConversationId = sourceConversationId,
        sourceMessageIdsJson = JsonInstant.encodeToString(sourceMessageIds),
        expiresAt = expiresAt,
        confidence = confidence.coerceIn(0f, 1f),
        reason = reason,
        sensitive = sensitive,
        status = status.wireName,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun MemoryEventEntity.toEvent() = MemoryEvent(
        id = id,
        type = MemoryEventType.entries.firstOrNull { it.wireName == eventType } ?: MemoryEventType.EXTRACTION_SKIPPED,
        conversationId = conversationId,
        memoryId = memoryId,
        candidateId = candidateId,
        modelId = modelId,
        message = message,
        durationMs = durationMs,
        messageCount = messageCount,
        createdAt = createdAt,
    )

    private fun MemoryEvent.toEntity() = MemoryEventEntity(
        id = id,
        eventType = type.wireName,
        conversationId = conversationId,
        memoryId = memoryId,
        candidateId = candidateId,
        modelId = modelId,
        message = message.take(2_000),
        durationMs = durationMs,
        messageCount = messageCount,
        createdAt = createdAt,
    )

    private fun decodeStringList(raw: String): List<String> =
        raw.syncedMemorySource()?.messageIds ?: runCatching { JsonInstant.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())

    private fun decodeIntList(raw: String): List<Int> =
        runCatching { JsonInstant.decodeFromString<List<Int>>(raw) }.getOrDefault(emptyList())

    private fun scopeForBucket(assistantId: String): MemoryScope = when (assistantId) {
        GLOBAL_MEMORY_ID -> MemoryScope.CORE
        SHORT_TERM_MEMORY_ID -> MemoryScope.SHORT_TERM
        LONG_TERM_MEMORY_ID -> MemoryScope.LONG_TERM
        else -> MemoryScope.LONG_TERM
    }
}

fun bucketForScope(scope: MemoryScope): String = when (scope) {
    MemoryScope.CORE -> MemoryRepository.GLOBAL_MEMORY_ID
    MemoryScope.SHORT_TERM -> MemoryRepository.SHORT_TERM_MEMORY_ID
    MemoryScope.LONG_TERM -> MemoryRepository.LONG_TERM_MEMORY_ID
}

/**
 * P2-06: the memory record changed (revision bumped) after the approval was
 * granted. The stale approval must not overwrite the newer version; the caller
 * re-reads and re-generates the diff instead.
 */
class MemoryStaleException(
    val memoryId: Int,
    val expectedRevision: Long,
    val actualRevision: Long,
) : IllegalStateException(
    "Memory record #$memoryId changed (revision $expectedRevision -> $actualRevision) after approval; " +
        "re-read the record and retry with the current revision"
)

/** P2-06: result of a CAS delete; [oldDigest] is a hash only, never content. */
data class MemoryCasDeleteResult(
    val memoryId: Int,
    val oldDigest: String,
)

/** P2-06: result of a CAS update with old/new content digests (hashes only). */
data class MemoryCasUpdateResult(
    val memory: AssistantMemory,
    val oldDigest: String,
    val newDigest: String,
)
