package app.amber.agent

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.amber.agent.data.db.AppDatabase
import app.amber.feature.runtime.ConversationActivityCenter
import app.amber.feature.runtime.ConversationActivityKind
import app.amber.feature.runtime.PauseReason
import app.amber.feature.runtime.RoomRunTerminalStore
import app.amber.feature.runtime.RunOwnershipRegistry
import app.amber.feature.runtime.RunTerminalState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated Room activity-center device coverage. Does not touch the user database or launch UI. */
@RunWith(AndroidJUnit4::class)
class ConversationActivityStoreDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun excludePriorityOpenAsReadColdStartAndUpgradeBaseline() = runBlocking {
        val dbName = "amber_s9_activity_${System.nanoTime()}.db"
        fun openDb() = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()

        var now = 1_000L
        val firstDb = openDb()
        try {
            val store = RoomRunTerminalStore(firstDb.runTerminalDao(), now = { now })
            val registry = RunOwnershipRegistry()
            val center = ConversationActivityCenter(registry, store, now = { now }) { id -> "title-$id" }

            store.begin("hist-done", "hist", "a")
            now = 1_100L
            store.finish("hist-done", RunTerminalState.COMPLETED)
            assertEquals(5_000L, store.ensureActivityBaseline(5_000L))

            now = 6_000L
            store.begin("wait-run", "conv-wait", "a")
            store.pause("wait-run", RunTerminalState.WAITING_USER, PauseReason.ASK_USER)
            now = 6_100L
            store.begin("fail-run", "conv-fail", "a")
            store.finish("fail-run", RunTerminalState.FAILED)
            now = 6_200L
            store.begin("done-run", "conv-done", "a")
            store.finish("done-run", RunTerminalState.COMPLETED)
            registry.register("a", "conv-run", "live-run", Job())

            val all = center.notices(excluding = null).first()
            assertEquals(
                listOf("conv-wait", "conv-fail", "conv-done", "conv-run"),
                all.map { it.conversationId },
            )
            assertEquals(
                listOf(
                    ConversationActivityKind.AWAITING_USER,
                    ConversationActivityKind.FAILED,
                    ConversationActivityKind.COMPLETED,
                    ConversationActivityKind.RUNNING,
                ),
                all.map { it.kind },
            )
            assertTrue("upgrade must not resurrect history completed", all.none { it.runId == "hist-done" })

            val excluded = center.notices(excluding = "conv-wait").first()
            assertFalse(excluded.any { it.conversationId == "conv-wait" })
            assertEquals("conv-fail", excluded.first().conversationId)

            val opened = all.first { it.conversationId == "conv-done" }
            assertTrue(center.markSeen(opened))
            assertTrue(center.notices(excluding = null).first().none { it.conversationId == "conv-done" })
        } finally {
            firstDb.close()
        }

        val restarted = openDb()
        try {
            val store = RoomRunTerminalStore(restarted.runTerminalDao(), now = { 9_000L })
            val center = ConversationActivityCenter(RunOwnershipRegistry(), store, now = { 9_000L }) { id -> "title-$id" }
            val cold = center.notices(excluding = null).first()
            assertTrue(cold.any { it.conversationId == "conv-wait" && it.kind == ConversationActivityKind.AWAITING_USER })
            assertTrue(cold.any { it.conversationId == "conv-fail" && it.kind == ConversationActivityKind.FAILED })
            assertTrue("open-as-read must survive process-equivalent store restart", cold.none { it.conversationId == "conv-done" })
            assertTrue("historical completed before baseline stays quiet", cold.none { it.runId == "hist-done" })
            assertEquals(5_000L, store.ensureActivityBaseline(12_000L))
        } finally {
            restarted.close()
            context.deleteDatabase(dbName)
        }
    }
}
