package app.amber.agent.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "collab_event_receipt", primaryKeys = ["realm", "event_id"],
    indices = [Index("realm", "task_id", "result_version")])
data class CollabReceipt(
    val realm: String, val event_id: String, val task_id: String, val result_version: Int,
    val revision: Long, val message_kind: String, val scope: String, val source_device_id: String,
    val target_conversation_id: String, val anchor_message_id: String?, val delivery_id: String?,
    val payload_ref: String?, val status: String, val error_code: String?,
    val created_at_ms: Long, val updated_at_ms: Long,
)

@Entity(tableName = "collab_delivery_projection", primaryKeys = ["realm", "task_id", "result_version"],
    indices = [Index("delivery_id", unique = true)])
data class CollabProjection(
    val realm: String, val task_id: String, val result_version: Int, val delivery_id: String,
    val owner_device_id: String, val origin_device_id: String, val origin_ledger_id: String?,
    val target_conversation_id: String, val anchor_message_id: String?, val delivery_mode: String,
    val claim_epoch: Long, val lease_until_ms: Long?, val state: String, val raw_result_ref: String?,
    val answer_ref: String?, val visible_message_id: String?, val card_message_id: String?,
    val committed_at_ms: Long?, val projected_at_ms: Long?, val acked_at_ms: Long?,
    val created_at_ms: Long, val updated_at_ms: Long,
)

@Entity(tableName = "collab_task_alias", primaryKeys = ["realm", "alias_type", "alias_value"])
data class CollabAlias(
    val realm: String, val alias_type: String, val alias_value: String, val task_id: String,
    val origin_device_id: String, val target_conversation_id: String, val anchor_message_id: String?,
    val conflict_flag: Boolean, val created_at_ms: Long, val updated_at_ms: Long,
)

@Entity(tableName = "collab_participant_view_state", primaryKeys = ["realm", "participant_id", "task_id"])
data class CollabViewState(
    val realm: String, val participant_id: String, val task_id: String, val unread: Boolean,
    val archived_at_ms: Long?, val last_viewed_at_ms: Long?, val updated_at_ms: Long,
)

@Entity(tableName = "collab_sync_cursor", primaryKeys = ["realm", "participant_id", "stream_key"])
data class CollabSyncCursor(
    val realm: String, val participant_id: String, val stream_key: String, val cursor_value: Long, val updated_at_ms: Long,
)

@Dao
interface CollabDao {
    @Upsert suspend fun save(row: CollabViewState)
    @Upsert suspend fun save(row: CollabSyncCursor)

    @Query("SELECT * FROM collab_participant_view_state WHERE realm=:realm AND participant_id=:device")
    suspend fun views(realm: String, device: String): List<CollabViewState>

    @Query("SELECT * FROM collab_sync_cursor WHERE realm=:realm AND participant_id=:device AND stream_key=:stream")
    suspend fun cursor(realm: String, device: String, stream: String): CollabSyncCursor?

    @Query("SELECT * FROM collab_event_receipt WHERE realm=:realm ORDER BY created_at_ms")
    suspend fun events(realm: String): List<CollabReceipt>

    @Query("SELECT * FROM collab_task_alias WHERE realm=:realm")
    suspend fun aliases(realm: String): List<CollabAlias>

    @Query("SELECT * FROM collab_delivery_projection WHERE realm=:realm")
    suspend fun deliveries(realm: String): List<CollabProjection>

    @Insert suspend fun insert(row: CollabReceipt)
    @Insert suspend fun insert(row: CollabProjection)
    @Insert suspend fun insert(row: CollabAlias)
    @Update suspend fun update(row: CollabReceipt)
    @Update suspend fun update(row: CollabProjection)
    @Update suspend fun update(row: CollabAlias)

    @Query("SELECT * FROM collab_event_receipt WHERE realm=:realm AND event_id=:event")
    suspend fun receipt(realm: String, event: String): CollabReceipt?

    @Query("SELECT * FROM collab_task_alias WHERE realm=:realm AND alias_type=:type AND alias_value=:value")
    suspend fun alias(realm: String, type: String, value: String): CollabAlias?

    @Query("SELECT * FROM collab_delivery_projection WHERE realm=:realm AND task_id=:task AND result_version=:version")
    suspend fun projection(realm: String, task: String, version: Int): CollabProjection?

    @Query("""SELECT error_code FROM collab_event_receipt WHERE realm=:realm AND task_id=:task
        AND result_version=:version AND error_code IN ('failed', 'cancelled') LIMIT 1""")
    suspend fun resultError(realm: String, task: String, version: Int): String?

    @Query("SELECT * FROM collab_delivery_projection WHERE delivery_id=:id")
    suspend fun delivery(id: String): CollabProjection?

    @Query("SELECT * FROM collab_delivery_projection WHERE realm=:realm AND task_id=:task ORDER BY result_version DESC LIMIT 1")
    suspend fun latest(realm: String, task: String): CollabProjection?

    @Query("""SELECT * FROM collab_event_receipt WHERE realm=:realm AND task_id=:task
        AND result_version=:version AND message_kind IN ('execute','progress','raw_result','final')
        ORDER BY revision DESC LIMIT 1""")
    suspend fun lastEvent(realm: String, task: String, version: Int): CollabReceipt?

    @Query("""SELECT * FROM collab_event_receipt WHERE realm='cloud' AND message_kind='execute'
        AND status='processing' AND payload_ref IS NOT NULL ORDER BY created_at_ms""")
    suspend fun pending(): List<CollabReceipt>

    @Query("""SELECT * FROM collab_delivery_projection WHERE realm='cloud' AND owner_device_id=:device
        AND state='projected' AND delivery_id NOT LIKE 'local:%'""")
    suspend fun pendingAck(device: String): List<CollabProjection>
}

private fun SupportSQLiteDatabase.table(name: String, columns: String, key: String) {
    execSQL("CREATE TABLE IF NOT EXISTS $name ($columns, PRIMARY KEY ($key))")
    val existing = query("PRAGMA table_info($name)").use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
    }
    // A partially initialized empty extension may be resumed. Never invent missing identities.
    for (column in columns.split(',').map(String::trim)) {
        if (column.substringBefore(' ') !in existing) execSQL("ALTER TABLE $name ADD COLUMN $column")
    }
}

internal fun createCollabCenterTables(db: SupportSQLiteDatabase) {
    db.table("collab_participant_view_state", """
        realm TEXT NOT NULL, participant_id TEXT NOT NULL, task_id TEXT NOT NULL, unread INTEGER NOT NULL,
        archived_at_ms INTEGER, last_viewed_at_ms INTEGER, updated_at_ms INTEGER NOT NULL
    """, "realm, participant_id, task_id")
    db.table("collab_sync_cursor", """
        realm TEXT NOT NULL, participant_id TEXT NOT NULL, stream_key TEXT NOT NULL, cursor_value INTEGER NOT NULL,
        updated_at_ms INTEGER NOT NULL
    """, "realm, participant_id, stream_key")
}

internal fun createCollabTables(db: SupportSQLiteDatabase) {
    db.table("collab_event_receipt", """
        realm TEXT NOT NULL, event_id TEXT NOT NULL, task_id TEXT NOT NULL, result_version INTEGER NOT NULL,
        revision INTEGER NOT NULL, message_kind TEXT NOT NULL, scope TEXT NOT NULL, source_device_id TEXT NOT NULL,
        target_conversation_id TEXT NOT NULL, anchor_message_id TEXT, delivery_id TEXT, payload_ref TEXT,
        status TEXT NOT NULL, error_code TEXT, created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL
    """, "realm, event_id")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_collab_event_receipt_realm_task_id_result_version " +
        "ON collab_event_receipt(realm, task_id, result_version)")
    db.table("collab_delivery_projection", """
        realm TEXT NOT NULL, task_id TEXT NOT NULL, result_version INTEGER NOT NULL, delivery_id TEXT NOT NULL,
        owner_device_id TEXT NOT NULL, origin_device_id TEXT NOT NULL, origin_ledger_id TEXT,
        target_conversation_id TEXT NOT NULL, anchor_message_id TEXT, delivery_mode TEXT NOT NULL,
        claim_epoch INTEGER NOT NULL, lease_until_ms INTEGER, state TEXT NOT NULL, raw_result_ref TEXT,
        answer_ref TEXT, visible_message_id TEXT, card_message_id TEXT, committed_at_ms INTEGER,
        projected_at_ms INTEGER, acked_at_ms INTEGER, created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL
    """, "realm, task_id, result_version")
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_collab_delivery_projection_delivery_id " +
        "ON collab_delivery_projection(delivery_id)")
    db.table("collab_task_alias", """
        realm TEXT NOT NULL, alias_type TEXT NOT NULL, alias_value TEXT NOT NULL, task_id TEXT NOT NULL,
        origin_device_id TEXT NOT NULL, target_conversation_id TEXT NOT NULL, anchor_message_id TEXT,
        conflict_flag INTEGER NOT NULL, created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL
    """, "realm, alias_type, alias_value")
}
