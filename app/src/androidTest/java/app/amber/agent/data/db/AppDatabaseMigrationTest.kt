package app.amber.agent.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migration_4_5_adds_memory_supersede_columns_and_preserves_rows() {
        val createdAt = 3_000L
        val version4 = helper.createDatabase(TEST_DB, 4)
        version4.execSQL(
            """
            INSERT INTO memoryentity (
                id, assistant_id, content, scope, kind, source_conversation_id,
                source_message_ids_json, expires_at, confidence, pinned, archived,
                created_at, updated_at, last_used_at
            ) VALUES (
                1, '__long_term__', '用户偏好中文简洁回复。', 'long_term', 'user', NULL,
                '[]', NULL, 0.9, 0, 0, $createdAt, $createdAt, NULL
            )
            """.trimIndent()
        )
        version4.execSQL(
            """
            INSERT INTO memory_dream_plan (
                id, plan_json, status, source, merge_count, promote_count,
                archive_count, ignore_candidate_count, created_at, applied_at, dismissed_at
            ) VALUES (
                'plan-1', '{}', 'pending', 'auto', 0, 0, 0, 0, $createdAt, NULL, NULL
            )
            """.trimIndent()
        )
        version4.close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            5,
            true,
            AppDatabase.MIGRATION_4_5,
        )

        assertEquals(1, db.countRows("memoryentity", "id = 1"))
        assertEquals("[]", db.stringValue("memoryentity", "supersedes_ids_json", "id = 1"))
        assertEquals(1, db.countRows("memory_dream_plan", "id = 'plan-1'"))
        assertEquals(0, db.intValue("memory_dream_plan", "supersede_count", "id = 'plan-1'"))
        db.close()
    }

    @Test
    fun migration_15_16_folds_profile_history_without_touching_memory_buckets() {
        val oldProfile = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e"
        val customProfile = "11111111-1111-1111-1111-111111111111"
        val amberAgentId = "7def1f55-3dd9-4a09-a95a-7d0c2554b346"
        val version15 = helper.createDatabase(TEST_DB, 15)
        version15.execSQL(
            "INSERT INTO conversationentity " +
                "(id, assistant_id, title, nodes, create_at, update_at, suggestions, is_pinned, auto_approve_tools, council_state) " +
                "VALUES ('old-conversation', '$oldProfile', 'old', '[]', 1, 2, '[]', 0, 0, " +
                "'{\"host_assistant_id\":\"$oldProfile\",\"objective\":\"keep\"}')"
        )
        version15.execSQL(
            "INSERT INTO conversationentity " +
                "(id, assistant_id, title, nodes, create_at, update_at, suggestions, is_pinned, auto_approve_tools, council_state) " +
                "VALUES ('custom-conversation', '$customProfile', 'custom', '[]', 3, 4, '[]', 1, 0, NULL)"
        )
        listOf(customProfile, "__global__", "__short_term__", "__long_term__")
            .forEachIndexed { index, owner ->
                version15.execSQL(
                    "INSERT INTO memoryentity " +
                        "(id, assistant_id, content, scope, kind, source_conversation_id, " +
                        "source_message_ids_json, supersedes_ids_json, expires_at, confidence, pinned, archived, " +
                        "created_at, updated_at, last_used_at, revision, source_run_id, source_trigger) " +
                        "VALUES (${index + 1}, '$owner', 'memory-$index', 'long_term', 'note', NULL, " +
                        "'[]', '[]', NULL, 1.0, 0, 0, 1, 1, NULL, 1, NULL, NULL)"
                )
            }
        version15.close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            16,
            true,
            AppDatabase.MIGRATION_15_16,
        )

        assertEquals(2, db.countRows("conversationentity", "assistant_id = '$amberAgentId'"))
        assertEquals(0, db.countRows("conversationentity", "assistant_id != '$amberAgentId'"))
        val council = db.stringValue("conversationentity", "council_state", "id = 'old-conversation'")
        assertTrue(council.contains(amberAgentId))
        assertTrue(council.contains("keep"))
        assertEquals(1, db.countRows("memoryentity", "assistant_id = '$amberAgentId'"))
        assertEquals(1, db.countRows("memoryentity", "assistant_id = '__global__'"))
        assertEquals(1, db.countRows("memoryentity", "assistant_id = '__short_term__'"))
        assertEquals(1, db.countRows("memoryentity", "assistant_id = '__long_term__'"))
        db.close()
    }

    @Test
    fun migration_16_17_adds_continue_projection_columns_without_changing_rows() {
        val version16 = helper.createDatabase(TEST_DB, 16)
        version16.execSQL(
            "INSERT INTO deep_read_cache " +
                "(topic_id, title, output_json, created_at, expires_at, updated_at, pinned) " +
                "VALUES ('topic-1', 'Topic', '{}', 1, 2, 1, 0)"
        )
        version16.execSQL(
            "INSERT INTO mini_app " +
                "(id, title, description, htmlContent, sourceConversationId, sourceMessageId, " +
                "iconEmoji, category, permissionsJson, pinned, runCount, boardSummary, version, " +
                "htmlHash, createdAt, updatedAt) " +
                "VALUES ('app-1', 'App', 'desc', '<p>app</p>', NULL, NULL, NULL, NULL, '[]', " +
                "0, 0, NULL, 1, NULL, 1, 1)"
        )
        version16.close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            17,
            true,
            AppDatabase.MIGRATION_16_17,
        )

        assertEquals(1, db.countRows("deep_read_cache", "topic_id = 'topic-1'"))
        assertTrue(db.isNullValue("deep_read_cache", "source_url", "topic_id = 'topic-1'"))
        assertEquals(1, db.countRows("mini_app", "id = 'app-1'"))
        assertTrue(db.isNullValue("mini_app", "lastRunAt", "id = 'app-1'"))
        db.close()
    }

    @Test
    fun migration_17_18_adds_topic_columns_and_preserves_rows() {
        val createdAt = 3_000L
        val version17 = helper.createDatabase(TEST_DB, 17)
        version17.execSQL(
            "INSERT INTO memoryentity " +
                "(id, assistant_id, content, scope, kind, source_conversation_id, " +
                "source_message_ids_json, supersedes_ids_json, expires_at, confidence, pinned, archived, " +
                "created_at, updated_at, last_used_at, revision, source_run_id, source_trigger) " +
                "VALUES (1, '__long_term__', '用户偏好中文简洁回复。', 'long_term', 'user', NULL, " +
                "'[]', '[]', NULL, 0.9, 0, 0, $createdAt, $createdAt, NULL, 1, NULL, NULL)"
        )
        version17.close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            18,
            true,
            AppDatabase.MIGRATION_17_18,
        )

        assertEquals(1, db.countRows("memoryentity", "id = 1"))
        assertTrue(db.isNullValue("memoryentity", "topic_title", "id = 1"))
        assertEquals("[]", db.stringValue("memoryentity", "member_ids_json", "id = 1"))
        db.close()
    }

    @Test
    fun migration_18_19_creates_live_card_table() {
        helper.createDatabase(TEST_DB, 18).close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            19,
            true,
            AppDatabase.MIGRATION_18_19,
        )

        db.execSQL(
            "INSERT INTO live_card (package_name, app_label, title, action_label, watching, " +
                "key_points_json, suggestions_json, screen_signature, created_at) " +
                "VALUES ('com.tencent.mm', '微信', '群聊', '写回复', '结论', '[]', '[]', 'sig', 1000)"
        )
        assertEquals(1, db.countRows("live_card", "package_name = 'com.tencent.mm'"))
        assertEquals("结论", db.stringValue("live_card", "watching", "package_name = 'com.tencent.mm'"))
        db.close()
    }

    @Test
    fun migration_20_21_adds_template_and_structured_columns() {
        val version20 = helper.createDatabase(TEST_DB, 20)
        version20.execSQL(
            "INSERT INTO hot_topic_cache " +
                "(topic_id, title, sources_json, source_count, best_rank, latest_fetched_at, updated_at) " +
                "VALUES ('t-1', 'Topic 1', '[]', 2, 1, 1000, 1000)"
        )
        version20.execSQL(
            "INSERT INTO deep_read_cache " +
                "(topic_id, title, output_json, created_at, expires_at, updated_at, pinned, source_url) " +
                "VALUES ('t-1', 'Topic 1', '{}', 1000, 2000, 1000, 0, 'https://example.com')"
        )
        version20.close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            21,
            true,
            AppDatabase.MIGRATION_20_21,
        )

        assertEquals(1, db.countRows("hot_topic_cache", "topic_id = 't-1'"))
        assertTrue(db.isNullValue("hot_topic_cache", "template_id", "topic_id = 't-1'"))
        assertEquals(1, db.countRows("deep_read_cache", "topic_id = 't-1'"))
        assertTrue(db.isNullValue("deep_read_cache", "template_id", "topic_id = 't-1'"))
        assertTrue(db.isNullValue("deep_read_cache", "structured_json", "topic_id = 't-1'"))
        db.close()
    }

    @Test
    fun migration_21_22_creates_activity_watermark_tables() {
        helper.createDatabase(TEST_DB, 21).close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            22,
            true,
            AppDatabase.MIGRATION_21_22,
        )

        db.execSQL(
            "INSERT INTO conversation_activity_seen (run_id, conversation_id, version_ms) " +
                "VALUES ('run-1', 'conv-1', 1000)"
        )
        db.execSQL(
            "INSERT INTO conversation_activity_baseline (id, established_at_ms) VALUES (1, 2000)"
        )
        assertEquals(1, db.countRows("conversation_activity_seen", "run_id = 'run-1'"))
        assertEquals(2000, db.intValue("conversation_activity_baseline", "established_at_ms", "id = 1"))
        db.close()
    }

    @Test
    fun migration_22_23_creates_proactive_cards_table_and_preserves_existing_rows() {
        val version22 = helper.createDatabase(TEST_DB, 22)
        version22.execSQL(
            "INSERT INTO conversation_activity_seen (run_id, conversation_id, version_ms) " +
                "VALUES ('run-keep', 'conv-keep', 5000)"
        )
        version22.execSQL(
            "INSERT INTO conversation_activity_baseline (id, established_at_ms) VALUES (1, 6000)"
        )
        version22.close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            23,
            true,
            AppDatabase.MIGRATION_22_23,
        )

        assertEquals(1, db.countRows("conversation_activity_seen", "run_id = 'run-keep'"))
        assertEquals(6000, db.intValue("conversation_activity_baseline", "established_at_ms", "id = 1"))

        db.execSQL(
            "INSERT INTO proactive_cards (" +
                "gateway_id, device_id, event_id, signal_id, seq, text, meta_json, " +
                "received_at, notified_at, feedback_state" +
                ") VALUES (" +
                "'gw-1', 'dev-1', 'proactive:sig_1', 'sig_1', 42, 'Release v2.0 is out', " +
                "'{\"signalId\":\"sig_1\",\"topicKey\":\"github:amber\",\"category\":\"WATCHTOWER\",\"title\":\"New release\"}', " +
                "10001, NULL, NULL)"
        )
        assertEquals(1, db.countRows("proactive_cards", "gateway_id = 'gw-1' AND signal_id = 'sig_1'"))
        assertEquals("Release v2.0 is out", db.stringValue("proactive_cards", "text", "event_id = 'proactive:sig_1'"))
        assertTrue(db.isNullValue("proactive_cards", "notified_at", "event_id = 'proactive:sig_1'"))
        assertTrue(db.isNullValue("proactive_cards", "feedback_state", "event_id = 'proactive:sig_1'"))

        // Verify index exists on (gateway_id, signal_id)
        db.query(
            "SELECT COUNT(*) FROM sqlite_master " +
                "WHERE type = 'index' AND name = 'index_proactive_cards_gateway_id_signal_id'"
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }
        db.close()
    }

    @Test
    fun migration_23_24_adds_memory_sync_columns_and_preserves_revision() {
        val version23 = helper.createDatabase(TEST_DB, 23)
        version23.execSQL(
            "INSERT INTO MemoryEntity (" +
                "id, assistant_id, content, scope, kind, source_conversation_id, " +
                "source_message_ids_json, supersedes_ids_json, expires_at, confidence, " +
                "pinned, archived, created_at, updated_at, last_used_at, revision, " +
                "source_run_id, source_trigger, topic_title, member_ids_json, use_count" +
                ") VALUES (" +
                "1, '__long_term__', 'User likes black coffee', 'long_term', 'user', NULL, " +
                "'[]', '[]', NULL, 1.0, 1, 0, 1000, 2000, NULL, 7, " +
                "NULL, 'manual', NULL, '[]', 2)"
        )
        version23.close()

        val db = helper.runMigrationsAndValidate(
            TEST_DB,
            24,
            true,
            AppDatabase.MIGRATION_23_24,
        )

        assertEquals(1, db.countRows("MemoryEntity", "id = 1"))
        assertEquals(7, db.intValue("MemoryEntity", "revision", "id = 1"))
        assertTrue(db.isNullValue("MemoryEntity", "uid", "id = 1"))
        assertEquals(0, db.intValue("MemoryEntity", "synced_rev", "id = 1"))
        assertEquals(0, db.intValue("MemoryEntity", "dirty", "id = 1"))
        assertEquals(0, db.intValue("MemoryEntity", "local_only", "id = 1"))
        assertEquals(0, db.intValue("MemoryEntity", "deleted", "id = 1"))

        db.query(
            "SELECT COUNT(*) FROM sqlite_master " +
                "WHERE type = 'index' AND name = 'index_MemoryEntity_uid'"
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }
        db.close()
    }

    private fun SupportSQLiteDatabase.countRows(table: String, where: String): Int {
        query("SELECT COUNT(*) FROM $table WHERE $where").use { cursor ->
            assertTrue(cursor.moveToFirst())
            return cursor.getInt(0)
        }
    }

    private fun SupportSQLiteDatabase.stringValue(table: String, column: String, where: String): String {
        query("SELECT $column FROM $table WHERE $where LIMIT 1").use { cursor ->
            assertTrue(cursor.moveToFirst())
            return cursor.getString(0)
        }
    }

    private fun SupportSQLiteDatabase.intValue(table: String, column: String, where: String): Int {
        query("SELECT $column FROM $table WHERE $where LIMIT 1").use { cursor ->
            assertTrue(cursor.moveToFirst())
            return cursor.getInt(0)
        }
    }

    private fun SupportSQLiteDatabase.isNullValue(table: String, column: String, where: String): Boolean {
        query("SELECT $column FROM $table WHERE $where LIMIT 1").use { cursor ->
            assertTrue(cursor.moveToFirst())
            return cursor.isNull(0)
        }
    }

    companion object {
        private const val TEST_DB = "app-database-migration-test"
    }
}
