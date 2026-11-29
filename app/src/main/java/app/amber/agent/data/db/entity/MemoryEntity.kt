package app.amber.agent.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    indices = [
        Index(value = ["uid"]),
    ],
)
data class MemoryEntity(
    @PrimaryKey(true)
    val id: Int = 0,
    @ColumnInfo("assistant_id")
    val assistantId: String,
    @ColumnInfo("content")
    val content: String = "",
    @ColumnInfo("scope")
    val scope: String = "long_term",
    @ColumnInfo("kind")
    val kind: String = "note",
    @ColumnInfo("source_conversation_id")
    val sourceConversationId: String? = null,
    @ColumnInfo("source_message_ids_json")
    val sourceMessageIdsJson: String = "[]",
    @ColumnInfo(name = "supersedes_ids_json", defaultValue = "'[]'")
    val supersedesIdsJson: String = "[]",
    @ColumnInfo("expires_at")
    val expiresAt: Long? = null,
    @ColumnInfo("confidence")
    val confidence: Float = 1f,
    @ColumnInfo("pinned")
    val pinned: Boolean = false,
    @ColumnInfo("archived")
    val archived: Boolean = false,
    @ColumnInfo("created_at")
    val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo("updated_at")
    val updatedAt: Long = createdAt,
    @ColumnInfo("last_used_at")
    val lastUsedAt: Long? = null,
    // P2-06: monotonic revision for compare-and-set writes. Every edit/delete
    // is bound to the revision the user approved; a changed revision at apply
    // time rejects the stale approval instead of overwriting.
    @ColumnInfo(name = "revision", defaultValue = "1")
    val revision: Long = 1,
    // P2-06: provenance markers for pollution auditing — which run triggered
    // the write and through which path ("tool" | "auto_extraction" | ...).
    @ColumnInfo("source_run_id")
    val sourceRunId: String? = null,
    @ColumnInfo("source_trigger")
    val sourceTrigger: String? = null,
    // Topic records (kind == "topic"): display title and grouped member ids.
    @ColumnInfo("topic_title")
    val topicTitle: String? = null,
    @ColumnInfo(name = "member_ids_json", defaultValue = "'[]'")
    val memberIdsJson: String = "[]",
    // Reinforcement counter: +1 each recall surfacing or extraction confirm.
    // Promotion requires useCount >= 2 (a single recall is not a stable fact).
    @ColumnInfo(name = "use_count", defaultValue = "0")
    val useCount: Int = 0,
    // C-MEM-V1 cloud memory sync metadata — strictly separate from local CAS `revision`.
    @ColumnInfo(name = "uid")
    val uid: String? = null,
    @ColumnInfo(name = "synced_rev", defaultValue = "0")
    val syncedRev: Long = 0L,
    @ColumnInfo(name = "dirty", defaultValue = "0")
    val dirty: Boolean = false,
    @ColumnInfo(name = "local_only", defaultValue = "0")
    val localOnly: Boolean = false,
    @ColumnInfo(name = "deleted", defaultValue = "0")
    val deleted: Boolean = false,
)
