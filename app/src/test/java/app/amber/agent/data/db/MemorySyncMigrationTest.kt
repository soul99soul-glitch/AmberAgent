package app.amber.agent.data.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import app.amber.core.memory.model.MemoryCandidate
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.MemoryRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * JVM Room migration & SQLite DAO verification for `MIGRATION_23_24` (C-MEM-V1).
 *
 * Verifies:
 * - v23 -> v24 adds `uid`, `synced_rev`, `dirty`, `local_only`, `deleted` and `index_MemoryEntity_uid`;
 * - legacy rows keep their original primary key `id` and local CAS `revision` untouched;
 * - Room `MemoryDAO` filters tombstones (`deleted = 1`) from active reads, keeps `revision` untouched on
 *   `updateFromSync`, and physically purges confirmed tombstones past the 30-day cutoff.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemorySyncMigrationTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun migration23To24AddsSyncColumnsIndexAndPreservesLocalRevision() {
        val dbName = "mig-23-24-${System.nanoTime()}.db"
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(23) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `MemoryEntity` (" +
                                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "`assistant_id` TEXT NOT NULL, " +
                                "`content` TEXT NOT NULL, " +
                                "`scope` TEXT NOT NULL, " +
                                "`kind` TEXT NOT NULL, " +
                                "`source_conversation_id` TEXT, " +
                                "`source_message_ids_json` TEXT NOT NULL, " +
                                "`supersedes_ids_json` TEXT NOT NULL DEFAULT '[]', " +
                                "`expires_at` INTEGER, " +
                                "`confidence` REAL NOT NULL, " +
                                "`pinned` INTEGER NOT NULL, " +
                                "`archived` INTEGER NOT NULL, " +
                                "`created_at` INTEGER NOT NULL, " +
                                "`updated_at` INTEGER NOT NULL, " +
                                "`last_used_at` INTEGER, " +
                                "`revision` INTEGER NOT NULL DEFAULT 1, " +
                                "`source_run_id` TEXT, " +
                                "`source_trigger` TEXT, " +
                                "`topic_title` TEXT, " +
                                "`member_ids_json` TEXT NOT NULL DEFAULT '[]', " +
                                "`use_count` INTEGER NOT NULL DEFAULT 0)"
                        )
                        db.execSQL(
                            "INSERT INTO `MemoryEntity` (" +
                                "id, assistant_id, content, scope, kind, source_conversation_id, " +
                                "source_message_ids_json, supersedes_ids_json, expires_at, confidence, " +
                                "pinned, archived, created_at, updated_at, last_used_at, revision, " +
                                "source_run_id, source_trigger, topic_title, member_ids_json, use_count" +
                                ") VALUES (" +
                                "42, '__long_term__', 'User prefers pour-over coffee', 'long_term', 'user', NULL, " +
                                "'[]', '[]', NULL, 0.9, 1, 0, 1000, 2000, NULL, 7, " +
                                "NULL, 'manual', NULL, '[]', 3)"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_23_24.migrate(db)

            val columns = mutableSetOf<String>()
            db.query("PRAGMA table_info(`MemoryEntity`)").use { cursor ->
                while (cursor.moveToNext()) {
                    columns += cursor.getString(1)
                }
            }
            for (expected in listOf("uid", "synced_rev", "dirty", "local_only", "deleted")) {
                assertTrue("missing column $expected", expected in columns)
            }

            db.query(
                "SELECT COUNT(*) FROM sqlite_master " +
                    "WHERE type = 'index' AND name = 'index_MemoryEntity_uid'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }

            db.query(
                "SELECT id, content, revision, uid, synced_rev, dirty, local_only, deleted " +
                    "FROM `MemoryEntity` WHERE id = 42"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(42, cursor.getInt(0))
                assertEquals("User prefers pour-over coffee", cursor.getString(1))
                assertEquals(7L, cursor.getLong(2))
                assertTrue(cursor.isNull(3))
                assertEquals(0L, cursor.getLong(4))
                assertEquals(0, cursor.getInt(5))
                assertEquals(0, cursor.getInt(6))
                assertEquals(0, cursor.getInt(7))
            }
        } finally {
            helper.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun privateEditWithdrawsPreviousUidAndPreservesLocalIdOnReshare() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MemoryRepository(db.memoryDao(), db.memoryCandidateDao(), db.memoryEventDao(), db)
            val shared = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.USER, "Likes tea")
            val firstUpload = repo.getDirtyMemories().single()
            val privateMemory = repo.updateMemoryCas(repo.getMemoryById(shared.id)!!.copy(
                localOnly = true, content = "A personal preference",
            )).memory
            // Response to the first upload arrives after the user chose Local only.
            repo.markPushResultApplied(firstUpload, newRev = 9L)
            val local = db.memoryDao().getMemoryById(shared.id)!!
            assertEquals(privateMemory.revision, local.revision)
            assertNull(local.uid)
            assertFalse(local.dirty)
            assertTrue(local.localOnly)
            val withdrawal = repo.getDirtyMemories().single()
            assertEquals(firstUpload.uid, withdrawal.uid)
            assertTrue(withdrawal.deleted)
            assertEquals("", withdrawal.content)
            assertEquals(listOf(shared.id), repo.getAllActiveRecords().map { it.id })

            repo.markPushResultApplied(withdrawal, newRev = 10L)
            val published = repo.updateMemoryCas(privateMemory.copy(localOnly = false, content = "Likes coffee")).memory
            val republished = repo.getDirtyMemories().single()
            assertEquals(shared.id, published.id)
            assertTrue(republished.uid != null && republished.uid != firstUpload.uid)
            assertEquals(0L, republished.syncedRev)

            // The blind legacy content editor has the same privacy boundary.
            repo.updateContent(shared.id, "My passport is private")
            assertTrue(repo.getDirtyMemories().single().deleted)
            assertEquals(republished.uid, repo.getDirtyMemories().single().uid)
            assertFalse(db.memoryDao().getMemoryById(shared.id)!!.dirty)
        } finally {
            db.close()
        }
    }

    @Test
    fun privateDerivedMemoriesAndHubSettingsEditsRetainTheirPrivacy() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MemoryRepository(db.memoryDao(), db.memoryCandidateDao(), db.memoryEventDao(), db)
            val privateMemory = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.USER, "Private preference", localOnly = true)
            val replacement = repo.supersedeMemory(privateMemory.id, "Revised preference", privateMemory.revision)
            assertTrue(replacement.localOnly)
            val core = repo.addMemory(MemoryScope.CORE, MemoryKind.USER, "Initial preference", localOnly = true)
            val candidate = MemoryCandidate(
                content = "Reviewed preference", scope = MemoryScope.LONG_TERM, kind = MemoryKind.USER,
                reason = "updates memory #${core.id}: revised wording",
            )
            repo.addCandidate(candidate)
            assertTrue(repo.acceptCandidate(candidate.id)!!.localOnly)
            val sharedMemory = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.USER, "Public preference")
            val merged = repo.applyDreamMerge(sharedMemory, listOf(replacement), "Combined preference").first()
            assertTrue(merged.localOnly)
            val superseded = repo.applyDreamSupersede(
                listOf(merged), null, "Updated preference", MemoryScope.LONG_TERM, MemoryKind.USER, 0.9f,
            ).first()
            assertTrue(superseded.localOnly)
            val hub = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.PROJECT, "Isolated plan", assistantId = "hub-isolated")
            repo.updateMemoryCas(repo.getMemoryById(hub.id)!!.copy(content = "Revised plan"))
            assertEquals("hub-isolated", db.memoryDao().getMemoryById(hub.id)!!.assistantId)
            assertEquals(listOf(sharedMemory.uid), repo.getDirtyMemories().map { it.uid })
            assertTrue(repo.getDirtyMemories().single().deleted)
        } finally {
            db.close()
        }
    }

    @Test
    fun roomDaoEnforcesTombstoneVisibilityAndPreservesRevisionAcrossSyncWrites() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MemoryRepository(
                memoryDAO = db.memoryDao(),
                candidateDAO = db.memoryCandidateDao(),
                eventDAO = db.memoryEventDao(),
                appDatabase = db,
            )

            val created = repo.addMemory(
                scope = MemoryScope.LONG_TERM,
                kind = MemoryKind.USER,
                content = "Prefers Kotlin over Java",
            )
            assertEquals(1L, created.revision)
            assertNotNull(created.uid)
            assertTrue(created.dirty)

            // Local CAS edit bumps local revision to 2
            val edited = repo.updateContentCas(created.id, "Prefers Kotlin coroutines", expectedRevision = 1L)
            assertEquals(2L, edited.memory.revision)

            // Sync push confirmation updates syncedRev without changing local revision
            val dirtyRow = repo.getDirtyMemories().single()
            repo.markPushResultApplied(dirtyRow, newRev = 15L)
            val afterAck = repo.getMemoryByUidIncludingDeleted(created.uid!!)!!
            assertEquals(2L, afterAck.revision)
            assertEquals(15L, afterAck.syncedRev)
            assertFalse(afterAck.dirty)

            // Remote sync overwrite updates content & syncedRev without changing local revision
            repo.applyRemoteMemoryFromSync(
                uid = created.uid!!,
                rev = 20L,
                scopeWire = MemoryScope.LONG_TERM.wireName,
                kindWire = MemoryKind.USER.wireName,
                content = "Prefers Kotlin coroutines and Flow",
                pinned = true,
                archived = false,
                deleted = false,
                expiresAt = null,
                confidence = 0.95f,
                createdAtMs = afterAck.createdAt,
                updatedAtMs = afterAck.updatedAt + 500L,
            )
            val afterRemote = repo.getMemoryById(created.id)!!
            assertEquals("Prefers Kotlin coroutines and Flow", afterRemote.content)
            assertTrue(afterRemote.pinned)
            assertEquals(2L, afterRemote.revision)
            val afterRemoteEntity = repo.getMemoryByUidIncludingDeleted(created.uid!!)!!
            assertEquals(20L, afterRemoteEntity.syncedRev)
            assertFalse(afterRemoteEntity.dirty)

            // Soft-delete CAS turns into tombstone: hidden from visible reads, still present for sync
            repo.deleteMemoryCas(created.id, expectedRevision = 2L)
            assertNull(repo.getMemoryById(created.id))
            assertNull(repo.memoryRevision(created.id))
            assertTrue(repo.getAllRecords().isEmpty())

            val tombstone = repo.getMemoryByUidIncludingDeleted(created.uid!!)!!
            assertTrue(tombstone.deleted)
            assertTrue(tombstone.dirty)
            assertEquals(3L, tombstone.revision)

            // Confirm tombstone sync and verify 30-day purge gate
            val confirmedAt = tombstone.updatedAt + 45L * 24 * 60 * 60 * 1000
            repo.markPushResultApplied(tombstone, newRev = 25L, confirmedAtMs = confirmedAt)
            val confirmed = repo.getMemoryByUidIncludingDeleted(created.uid!!)!!
            assertFalse(confirmed.dirty)
            assertEquals(25L, confirmed.syncedRev)
            assertEquals(confirmedAt, confirmed.updatedAt)

            // Not yet older than cutoff -> preserved
            assertEquals(0, repo.purgeConfirmedTombstones(cutoffMs = confirmed.updatedAt - 1_000L))
            assertNotNull(repo.getMemoryByUidIncludingDeleted(created.uid!!))

            // Older than cutoff -> physically purged
            assertEquals(1, repo.purgeConfirmedTombstones(cutoffMs = confirmed.updatedAt + 1_000L))
            assertNull(repo.getMemoryByUidIncludingDeleted(created.uid!!))
        } finally {
            db.close()
        }
    }
}
