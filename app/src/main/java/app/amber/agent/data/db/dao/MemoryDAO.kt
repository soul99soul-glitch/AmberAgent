package app.amber.agent.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import app.amber.agent.data.db.entity.MemoryEntity

@Dao
interface MemoryDAO {
    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId AND deleted = 0")
    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId AND deleted = 0")
    suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity WHERE deleted = 0 AND archived = 0 AND (:now IS NULL OR expires_at IS NULL OR expires_at > :now)")
    suspend fun getActiveMemories(now: Long? = null): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity WHERE deleted = 0 AND scope IN (:scopes) AND archived = 0 AND (:now IS NULL OR expires_at IS NULL OR expires_at > :now)")
    suspend fun getActiveMemoriesByScopes(scopes: List<String>, now: Long? = null): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity WHERE deleted = 0")
    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>>

    @Query("SELECT assistant_id AS assistantId, COUNT(*) AS count FROM memoryentity WHERE deleted = 0 GROUP BY assistant_id")
    fun getMemoryCountsFlow(): Flow<List<MemoryCount>>

    @Query("SELECT * FROM memoryentity WHERE deleted = 0")
    suspend fun getAllMemories(): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity WHERE id = :id AND deleted = 0")
    suspend fun getMemoryById(id: Int): MemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemory(memory: MemoryEntity): Long

    @Update
    suspend fun updateMemory(memory: MemoryEntity)

    /**
     * Blind content write used by legacy/manual callers. The SQL-side
     * revision increment is intentional: a model approval bound to the old
     * revision must become stale even when the caller did not provide CAS
     * metadata.
     */
    @Query(
        "UPDATE memoryentity SET content = :content, revision = revision + 1, " +
            "updated_at = :updatedAt, dirty = CASE WHEN local_only = 0 THEN 1 ELSE 0 END " +
            "WHERE id = :id AND deleted = 0"
    )
    suspend fun updateContentBlind(
        id: Int,
        content: String,
        updatedAt: Long,
    ): Int

    /**
     * Full-record compare-and-set used by Dream/import/settings paths. Every
     * mutable field is replaced only when the row still has the revision read
     * by the caller; conflicts affect zero rows and must be surfaced to the caller.
     */
    @Query(
        "UPDATE memoryentity SET assistant_id = :assistantId, content = :content, " +
            "scope = :scope, kind = :kind, source_conversation_id = :sourceConversationId, " +
            "source_message_ids_json = :sourceMessageIdsJson, supersedes_ids_json = :supersedesIdsJson, " +
            "expires_at = :expiresAt, confidence = :confidence, pinned = :pinned, " +
            "archived = :archived, created_at = :createdAt, updated_at = :updatedAt, " +
            "last_used_at = :lastUsedAt, revision = revision + 1, source_run_id = :sourceRunId, " +
            "source_trigger = :sourceTrigger, topic_title = :topicTitle, " +
            "member_ids_json = :memberIdsJson, use_count = :useCount, " +
            "local_only = :localOnly, dirty = CASE WHEN :localOnly = 0 THEN 1 ELSE 0 END " +
            "WHERE id = :id AND revision = :expectedRevision AND deleted = 0"
    )
    suspend fun updateRecordCas(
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
        localOnly: Boolean = false,
    ): Int

    // ---- P2-06 compare-and-set writes ----
    // The WHERE revision = :expectedRevision guard makes the write atomic:
    // it affects 0 rows when another writer bumped the revision in between,
    // and the caller must then reject the stale approval instead of
    // overwriting. Both return the number of affected rows.

    @Query(
        "UPDATE memoryentity SET content = :content, revision = revision + 1, " +
            "updated_at = :updatedAt, dirty = CASE WHEN local_only = 0 THEN 1 ELSE 0 END, " +
            "source_run_id = CASE WHEN :sourceRunId IS NULL THEN source_run_id ELSE :sourceRunId END, " +
            "source_trigger = CASE WHEN :sourceTrigger IS NULL THEN source_trigger ELSE :sourceTrigger END " +
            "WHERE id = :id AND revision = :expectedRevision AND deleted = 0"
    )
    suspend fun updateContentCas(
        id: Int,
        content: String,
        expectedRevision: Long,
        updatedAt: Long,
        sourceRunId: String?,
        sourceTrigger: String?,
    ): Int

    @Query(
        "UPDATE memoryentity SET deleted = 1, dirty = CASE WHEN local_only = 0 THEN 1 ELSE 0 END, " +
            "updated_at = :updatedAt, revision = revision + 1 " +
            "WHERE id = :id AND revision = :expectedRevision AND deleted = 0"
    )
    suspend fun softDeleteCas(id: Int, expectedRevision: Long, updatedAt: Long): Int

    @Query("DELETE FROM memoryentity WHERE id = :id AND revision = :expectedRevision")
    suspend fun deleteCas(id: Int, expectedRevision: Long): Int

    @Query("SELECT revision FROM memoryentity WHERE id = :id AND deleted = 0")
    suspend fun revisionOf(id: Int): Long?

    @Query("SELECT * FROM memoryentity WHERE deleted = 0 AND archived = 1 ORDER BY updated_at DESC")
    fun getArchivedMemoriesFlow(): Flow<List<MemoryEntity>>

    /**
     * Reinforcement touch: recall surfacing or an extraction confirm bumps the
     * use counter so lifecycle rules can require repeated use before promoting.
     * Does NOT set `dirty` because usage stats are not synced over C-MEM-V1.
     */
    @Query("UPDATE memoryentity SET last_used_at = :usedAt, use_count = use_count + 1 WHERE id IN (:ids) AND deleted = 0")
    suspend fun touchMemories(ids: List<Int>, usedAt: Long)

    @Query(
        "UPDATE memoryentity SET deleted = 1, dirty = CASE WHEN local_only = 0 THEN 1 ELSE 0 END, " +
            "updated_at = :updatedAt, revision = revision + 1 " +
            "WHERE id = :id AND deleted = 0"
    )
    suspend fun softDeleteMemory(id: Int, updatedAt: Long): Int

    @Query(
        "UPDATE memoryentity SET deleted = 1, dirty = CASE WHEN local_only = 0 THEN 1 ELSE 0 END, " +
            "updated_at = :updatedAt, revision = revision + 1 " +
            "WHERE assistant_id = :assistantId AND deleted = 0"
    )
    suspend fun softDeleteMemoriesOfAssistant(assistantId: String, updatedAt: Long): Int

    @Query("DELETE FROM memoryentity WHERE id = :id")
    suspend fun deleteMemory(id: Int)

    @Query("DELETE FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun deleteMemoriesOfAssistant(assistantId: String)

    // ---- C-MEM-V1 cloud sync surface (never mutates local CAS `revision`) ----

    @Query("SELECT * FROM memoryentity WHERE uid = :uid LIMIT 1")
    suspend fun getMemoryByUidIncludingDeleted(uid: String): MemoryEntity?

    @Query("SELECT * FROM memoryentity WHERE id = :id LIMIT 1")
    suspend fun getMemoryByIdIncludingDeleted(id: Int): MemoryEntity?

    @Query("SELECT * FROM memoryentity WHERE dirty = 1 ORDER BY updated_at ASC, id ASC")
    suspend fun getDirtyMemories(): List<MemoryEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM memoryentity WHERE dirty = 1)")
    suspend fun hasDirtyMemories(): Boolean

    @Query("SELECT * FROM memoryentity")
    suspend fun getAllMemoriesIncludingDeleted(): List<MemoryEntity>

    @Query("UPDATE memoryentity SET uid = :uid, synced_rev = :syncedRev, dirty = :dirty WHERE id = :id")
    suspend fun updateSyncMetadata(id: Int, uid: String?, syncedRev: Long, dirty: Boolean): Int

    @Query(
        "UPDATE memoryentity SET assistant_id = :assistantId, content = :content, " +
            "scope = :scope, kind = :kind, expires_at = :expiresAt, confidence = :confidence, " +
            "pinned = :pinned, archived = :archived, deleted = :deleted, " +
            "created_at = :createdAt, updated_at = :updatedAt, " +
            "uid = :uid, synced_rev = :syncedRev, dirty = 0 " +
            "WHERE id = :id"
    )
    suspend fun updateFromSync(
        id: Int,
        assistantId: String,
        content: String,
        scope: String,
        kind: String,
        expiresAt: Long?,
        confidence: Float,
        pinned: Boolean,
        archived: Boolean,
        deleted: Boolean,
        createdAt: Long,
        updatedAt: Long,
        uid: String,
        syncedRev: Long,
    ): Int

    @Query("UPDATE memoryentity SET content = '', dirty = 0, synced_rev = :rev, updated_at = :confirmedAt WHERE id = :id AND deleted = 1")
    suspend fun confirmTombstone(id: Int, rev: Long, confirmedAt: Long)

    @Query("UPDATE memoryentity SET synced_rev = 0")
    suspend fun resetAllSyncedRev(): Int

    @Query(
        "DELETE FROM memoryentity WHERE deleted = 1 AND dirty = 0 " +
            "AND updated_at <= :cutoffMs"
    )
    suspend fun purgeConfirmedTombstones(cutoffMs: Long): Int

}

data class MemoryCount(
    val assistantId: String,
    val count: Int,
)
