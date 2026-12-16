package app.amber.feature.macgateway

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.data.db.fts.MessageFtsManager
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.model.Conversation
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.service.ChatErrorStore
import app.amber.core.service.ConversationPresentationRevealTracker
import app.amber.core.service.ConversationStore
import app.amber.core.service.PendingMessageQueue
import app.amber.core.service.PendingMessageStore
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.secret.SecretStore
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.review.ReflectionFixture
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Targeted unit tests for the Android cross-device `return_result` Timing Gate:
 * 1. Busy local generation defers without persisting or sending cloud DELETE ACK, deduplicates
 *    repeated deliveries by `roundtripId ?: handoffId`, and flushes in strict FIFO order on completion.
 * 2. Segmented / bubble / streaming presentation reveal keeps the gate closed after generation
 *    finishes, and flushes immediately once the final reveal completes.
 * 3. An idle target conversation C is never blocked by another busy conversation D.
 * 4. Cancelled and failed generation terminal states both flush deferred items (including when the
 *    user has already switched away to another conversation).
 * 5. Background HandoffPushWorker path (`ingestPushedHandoff`, idle conversation) persists & ACKs
 *    immediately without false blocking.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrossDeviceReturnResultTimingGateTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private class Harness(
        val convC: Uuid,
        val convD: Uuid,
        val scope: CoroutineScope,
        val db: AppDatabase,
        val server: HttpServer,
        val tempDir: File,
        val convRepo: ConversationRepository,
        val convStore: ConversationStore,
        val pendingQueue: PendingMessageQueue,
        val macRepo: MacGatewayRepository,
        val revealTracker: ConversationPresentationRevealTracker,
        val coordinator: CrossDeviceHandoffCoordinator,
        val foreground: MutableStateFlow<Boolean>,
        val currentHandoffsJson: AtomicReference<String>,
        val deletedIds: CopyOnWriteArrayList<String>,
        val generation: Long,
    ) {
        fun close() {
            convStore.cleanup()
            pendingQueue.cleanup()
            scope.cancel()
            db.close()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    private suspend fun createHarness(
        initialForeground: Boolean = true,
        postGenerationRevealGraceMs: Long = 0L,
        startCoordinator: Boolean = true,
    ): Harness {
        val convC = Uuid.random()
        val convD = Uuid.random()
        val tempDir = Files.createTempDirectory("amber-timing-gate").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val foreground = MutableStateFlow(initialForeground)
        val deletedIds = CopyOnWriteArrayList<String>()
        val currentHandoffsJson = AtomicReference("[]")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/events/stream") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/v2/devices/self/events") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/v2/approvals/pending") { ex ->
            val body = """{"items":[],"serverTimeMs":2000}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2/relay/items") { ex ->
            val body = """{"items":[],"serverTimeMs":2000}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2/handoff/latest") { ex ->
            val body = """{"items":${currentHandoffsJson.get()},"serverTimeMs":2000}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2/handoff") { ex ->
            if (ex.requestMethod == "DELETE") {
                deletedIds += ex.requestURI.rawPath.substringAfterLast('/')
                ex.sendResponseHeaders(204, -1)
                ex.close()
            } else {
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
        }
        server.start()

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TABLE IF NOT EXISTS message_fts(text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at TEXT)",
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TABLE IF NOT EXISTS conversation_title_fts(title TEXT, conversation_id TEXT, update_at TEXT)",
        )
        val gate = SyncRestoreWriteGate()
        val files = FilesManager(context, FilesRepository(db.managedFileDao()), AppScope(), gate)
        val convRepo = ConversationRepository(
            conversationDAO = db.conversationDao(),
            messageNodeDAO = db.messageNodeDao(),
            messageStatsDAO = db.messageStatsDao(),
            favoriteDAO = db.favoriteDao(),
            database = db,
            filesManager = files,
            messageFtsManager = MessageFtsManager(db),
            restoreWriteGate = gate,
        )
        convRepo.insertConversation(Conversation.ofId(convC).copy(title = "对话 C"))
        convRepo.insertConversation(Conversation.ofId(convD).copy(title = "对话 D"))

        val aggregator = ReflectionFixture.allocate<SettingsAggregator>()
        ReflectionFixture.set(aggregator, "_settingsFlow", MutableStateFlow(Settings()))
        val pendingStore = PendingMessageStore(
            object : ContextWrapper(context) {
                override fun getFilesDir() = tempDir
            },
            Json,
        )
        val pendingQueue = PendingMessageQueue(scope, pendingStore, gate)
        val convStore = ConversationStore(convRepo, aggregator, scope, files, pendingQueue, ChatErrorStore(), gate)

        val prefsFile = File(tempDir, "mac_gw_timing_gate.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { prefsFile }
        val secretStore = SecretStore(
            object : app.amber.core.settings.secret.SecretStoreBackend {
                private val m = LinkedHashMap<String, String>()
                override fun get(key: String) = m[key]
                override fun put(key: String, value: String) {
                    m[key] = value
                }
                override fun remove(key: String) {
                    m.remove(key)
                }
                override fun keys() = m.keys.toSet()
            },
            object : app.amber.core.settings.secret.SecretCipher {
                override fun encrypt(plaintext: String) = plaintext
                override fun decrypt(stored: String) = stored
            },
        )
        GatewayTokenVault(secretStore).write("gw-1", "tok-1")
        val conn = MacGatewayConnection(
            gatewayId = "gw-1",
            deviceId = "xiaomi-15",
            name = "Amber Cloud",
            addrs = listOf("127.0.0.1"),
            port = server.address.port,
            fingerprint = "unused",
            role = GatewayEndpointRole.CLOUD,
        )
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("connection")] =
                MacGatewayJson.encodeToString(MacGatewayConnection.serializer(), conn)
        }
        val macRepo = MacGatewayRepository(
            context = context,
            appScope = scope,
            secretStore = secretStore,
            dataStore = dataStore,
            foregroundFlow = foreground,
            clientFactory = { c, token ->
                MacGatewayClient(
                    addrs = c.addrs,
                    port = c.port,
                    fingerprint = c.fingerprint,
                    token = token,
                    scheme = "http",
                    endpointRole = c.role ?: GatewayEndpointRole.CLOUD,
                )
            },
            backgroundDispatcher = Dispatchers.IO,
            todoSyncStateStore = InMemoryTodoSyncStateStore(),
            deviceContextPrefStore = InMemoryDeviceContextPreferenceStore(),
        )
        macRepo.awaitReady()
        val generation = macRepo.connectionGeneration.value

        val revealTracker = ConversationPresentationRevealTracker()
        val mainStore = ReflectionFixture.allocate<PersonalAgentMainSessionStore>()
        val coordinator = CrossDeviceHandoffCoordinator(
            context = context,
            appScope = scope,
            macGatewayRepository = macRepo,
            conversationStore = convStore,
            filesManager = files,
            mainSessionStore = mainStore,
            chatServiceProvider = { error("not used in timing-gate unit test") },
            localDeviceNameProvider = { "小米 15" },
            triggerRoundtripReplyOverride = { _, _ -> true },
            revealTracker = revealTracker,
            postGenerationRevealGraceMs = postGenerationRevealGraceMs,
        )
        if (startCoordinator) coordinator.start()

        return Harness(
            convC = convC,
            convD = convD,
            scope = scope,
            db = db,
            server = server,
            tempDir = tempDir,
            convRepo = convRepo,
            convStore = convStore,
            pendingQueue = pendingQueue,
            macRepo = macRepo,
            revealTracker = revealTracker,
            coordinator = coordinator,
            foreground = foreground,
            currentHandoffsJson = currentHandoffsJson,
            deletedIds = deletedIds,
            generation = generation,
        )
    }

    private fun returnResultJson(
        id: String,
        targetConversationId: Uuid,
        text: String,
        roundtripId: String? = null,
        createdAtMs: Long = 3000L,
    ): String {
        val rtField = roundtripId?.let { """"roundtripId": "$it",""" } ?: ""
        return """
            {
              "id": "$id",
              "kind": "return_result",
              $rtField
              "autoReturn": false,
              "summary": "$text",
              "messages": [
                { "role": "assistant", "text": "$text" }
              ],
              "sourceDeviceId": "iphone-18-pro",
              "sourceDeviceName": "iPhone 18 Pro",
              "sourcePlatform": "ios",
              "targetDeviceId": "xiaomi-15",
              "targetConversationId": "$targetConversationId",
              "createdAtMs": $createdAtMs,
              "expiresAtMs": 9999999999999
            }
        """.trimIndent()
    }

    @Test
    fun `busy generation defers without persist or ack deduplicates repeats and flushes fifo on completion`() = runBlocking {
        val h = createHarness()
        try {
            val spoken = CopyOnWriteArrayList<String>()
            h.macRepo.receipts.voice = { spoken.add(it.key) }
            // Conversation C is actively generating.
            val finishGeneration = CompletableDeferred<Unit>()
            val genJob = h.scope.launch { finishGeneration.await() }
            h.convStore.session(h.convC).setJob(genJob)
            assertTrue(h.coordinator.isConversationBusyForReturnResult(h.convC))

            // 1. First return_result (rt-1) arrives while C is busy.
            h.currentHandoffsJson.set(
                "[${returnResultJson("hnd_1", h.convC, "第一条结果", roundtripId = "rt_1", createdAtMs = 3001)}]",
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            withTimeout(2_000L) {
                while (h.coordinator.deferredReturnResultKeys(h.convC) != listOf("rt_1")) delay(15L)
            }

            // 2. Duplicate poll of hnd_1 + distinct handoffId hnd_1_dup sharing rt_1 + second result rt_2 arrive while still busy.
            h.currentHandoffsJson.set(
                """
                [
                  ${returnResultJson("hnd_1", h.convC, "第一条结果", roundtripId = "rt_1", createdAtMs = 3001)},
                  ${returnResultJson("hnd_1_dup", h.convC, "第一条结果", roundtripId = "rt_1", createdAtMs = 3002)},
                  ${returnResultJson("hnd_2", h.convC, "第二条结果", roundtripId = "rt_2", createdAtMs = 3003)}
                ]
                """.trimIndent(),
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            // Also simulate HandoffPushWorker hitting ingestPushedHandoff for the same busy handoff.
            assertTrue(h.coordinator.ingestPushedHandoff("hnd_1", h.generation))
            withTimeout(2_000L) {
                while (h.coordinator.deferredReturnResultKeys(h.convC) != listOf("rt_1", "rt_2")) delay(15L)
            }

            // While busy: ZERO messages persisted in C, ZERO DELETE ACKs sent to cloud!
            delay(120L)
            assertEquals(0, h.convRepo.getConversationById(h.convC)!!.currentMessages.size)
            assertTrue(h.deletedIds.isEmpty())
            assertEquals(listOf("rt_1", "rt_2"), h.coordinator.deferredReturnResultKeys(h.convC))

            assertTrue(spoken.isEmpty())
            // 3. Complete local generation -> deferred queue flushes immediately in strict FIFO order & ACKs all handoff IDs.
            finishGeneration.complete(Unit)
            genJob.join()
            withTimeout(3_000L) {
                while (!h.deletedIds.containsAll(listOf("hnd_1", "hnd_1_dup", "hnd_2"))) delay(20L)
            }
            val messages = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(listOf("rt_1", "rt_2"), spoken.toList())
            assertEquals(2, messages.size)
            assertEquals(MessageRole.ASSISTANT, messages[0].role)
            assertEquals("第一条结果", (messages[0].parts.single() as UIMessagePart.Text).text)
            assertEquals("第二条结果", (messages[1].parts.single() as UIMessagePart.Text).text)
            assertTrue(h.coordinator.deferredReturnResultKeys(h.convC).isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun `segmented reveal tail holds gate past generation end and flushes once reveal finishes`() = runBlocking {
        val h = createHarness(postGenerationRevealGraceMs = 80L)
        try {
            val mountLease = h.revealTracker.acquireMount(h.convC)
            val finishGeneration = CompletableDeferred<Unit>()
            val genJob = h.scope.launch { finishGeneration.await() }
            h.convStore.session(h.convC).setJob(genJob)

            // Result #1 arrives during active generation.
            h.currentHandoffsJson.set(
                "[${returnResultJson("hnd_seg_1", h.convC, "分段后第一条", roundtripId = "rt_seg_1", createdAtMs = 4001)}]",
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            withTimeout(2_000L) {
                while (h.coordinator.deferredReturnResultKeys(h.convC) != listOf("rt_seg_1")) delay(15L)
            }

            // Generation ends, and Compose mounts the final segmented bubble entrance within the frame grace window.
            finishGeneration.complete(Unit)
            genJob.join()
            delay(15L)
            val revealLease = h.revealTracker.acquireReveal(h.convC)

            // Wait past the 80ms grace window: gate MUST stay closed because segmented reveal is still active.
            delay(160L)
            assertEquals(0, h.convRepo.getConversationById(h.convC)!!.currentMessages.size)
            assertTrue(h.deletedIds.isEmpty())

            // Result #2 arrives when generation is already done, ONLY segmented reveal is still running.
            h.currentHandoffsJson.set(
                """
                [
                  ${returnResultJson("hnd_seg_1", h.convC, "分段后第一条", roundtripId = "rt_seg_1", createdAtMs = 4001)},
                  ${returnResultJson("hnd_seg_2", h.convC, "分段后第二条", roundtripId = "rt_seg_2", createdAtMs = 4002)}
                ]
                """.trimIndent(),
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            withTimeout(2_000L) {
                while (h.coordinator.deferredReturnResultKeys(h.convC) != listOf("rt_seg_1", "rt_seg_2")) delay(15L)
            }
            delay(80L)
            assertEquals(0, h.convRepo.getConversationById(h.convC)!!.currentMessages.size)
            assertTrue(h.deletedIds.isEmpty())

            // Segmented reveal finishes -> both flush immediately in FIFO order and ACK!
            revealLease.release()
            withTimeout(3_000L) {
                while (!h.deletedIds.containsAll(listOf("hnd_seg_1", "hnd_seg_2"))) delay(20L)
            }
            val messages = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(2, messages.size)
            assertEquals("分段后第一条", (messages[0].parts.single() as UIMessagePart.Text).text)
            assertEquals("分段后第二条", (messages[1].parts.single() as UIMessagePart.Text).text)
            mountLease.release()
        } finally {
            h.close()
        }
    }

    @Test
    fun `idle target conversation is not blocked when another conversation is busy`() = runBlocking {
        val h = createHarness()
        try {
            // User is viewing conversation D, which is actively generating AND revealing.
            h.coordinator.setActiveConversation(h.convD)
            val finishD = CompletableDeferred<Unit>()
            val jobD = h.scope.launch { finishD.await() }
            h.convStore.session(h.convD).setJob(jobD)
            val revealD = h.revealTracker.acquireReveal(h.convD)

            // return_result targets idle conversation C -> must land & ACK immediately!
            h.currentHandoffsJson.set(
                "[${returnResultJson("hnd_idle_c", h.convC, "给空闲对话C的结果", roundtripId = "rt_idle_c", createdAtMs = 5001)}]",
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            withTimeout(3_000L) {
                while ("hnd_idle_c" !in h.deletedIds) delay(20L)
            }
            val cMessages = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(1, cMessages.size)
            assertEquals("给空闲对话C的结果", (cMessages.single().parts.single() as UIMessagePart.Text).text)
            assertTrue(h.coordinator.isConversationBusyForReturnResult(h.convD))

            revealD.release()
            finishD.complete(Unit)
            jobD.join()
        } finally {
            h.close()
        }
    }

    @Test
    fun `cancelled and failed terminal states flush even after switching to another conversation`() = runBlocking {
        val h = createHarness(postGenerationRevealGraceMs = 80L)
        try {
            // Case A: Cancelled generation after user switched away from C to D.
            val mountC = h.revealTracker.acquireMount(h.convC)
            val gateCancel = CompletableDeferred<Unit>()
            val cancelledJob = h.scope.launch { gateCancel.await() }
            h.convStore.session(h.convC).setJob(cancelledJob)

            h.currentHandoffsJson.set(
                "[${returnResultJson("hnd_cancel", h.convC, "取消后应落盘", roundtripId = "rt_cancel", createdAtMs = 6001)}]",
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            withTimeout(2_000L) {
                while (h.coordinator.deferredReturnResultKeys(h.convC) != listOf("rt_cancel")) delay(15L)
            }

            // User switches away from C to D while C is still generating.
            h.coordinator.setActiveConversation(h.convD)
            mountC.release()
            delay(50L)
            assertEquals(0, h.convRepo.getConversationById(h.convC)!!.currentMessages.size)
            assertTrue(h.deletedIds.isEmpty())

            // Generation in C is cancelled -> immediately flushes into C and ACKs!
            cancelledJob.cancel()
            cancelledJob.join()
            withTimeout(3_000L) {
                while ("hnd_cancel" !in h.deletedIds) delay(20L)
            }
            assertEquals(1, h.convRepo.getConversationById(h.convC)!!.currentMessages.size)
            assertEquals(
                "取消后应落盘",
                (h.convRepo.getConversationById(h.convC)!!.currentMessages.single().parts.single() as UIMessagePart.Text).text,
            )

            // Case B: Failed generation (exception termination) also flushes & ACKs.
            val failTrigger = CompletableDeferred<Unit>()
            val ignoredHandler = CoroutineExceptionHandler { _, _ -> }
            val failedJob = h.scope.launch(ignoredHandler) {
                failTrigger.await()
                throw IllegalStateException("simulated generation failure")
            }
            h.convStore.session(h.convC).setJob(failedJob)

            h.currentHandoffsJson.set(
                "[${returnResultJson("hnd_fail", h.convC, "失败后应落盘", roundtripId = "rt_fail", createdAtMs = 6002)}]",
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            withTimeout(2_000L) {
                while (h.coordinator.deferredReturnResultKeys(h.convC) != listOf("rt_fail")) delay(15L)
            }
            assertTrue("hnd_fail" !in h.deletedIds)

            failTrigger.complete(Unit)
            failedJob.join()
            withTimeout(3_000L) {
                while ("hnd_fail" !in h.deletedIds) delay(20L)
            }
            val allC = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(2, allC.size)
            assertEquals("失败后应落盘", (allC[1].parts.single() as UIMessagePart.Text).text)
        } finally {
            h.close()
        }
    }

    @Test
    fun `background handoff push worker persists and acks idle conversation without false gating`() = runBlocking {
        // Pure background: foreground = false, coordinator.start() not even invoked yet.
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            h.currentHandoffsJson.set(
                "[${returnResultJson("hnd_bg_ret", h.convC, "后台推送直接落盘", roundtripId = "rt_bg_ret", createdAtMs = 7001)}]",
            )
            assertNotNull(h.macRepo.pollCrossDeviceInbox(expectedGeneration = h.generation, fullSnapshot = true))
            assertTrue(h.coordinator.ingestPushedHandoff("hnd_bg_ret", h.generation))

            val messages = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(1, messages.size)
            assertEquals("后台推送直接落盘", (messages.single().parts.single() as UIMessagePart.Text).text)
            assertTrue("hnd_bg_ret" in h.deletedIds)
        } finally {
            h.close()
        }
    }

    @Test
    fun `reveal tracker handles overlapping leases idempotent release and clearReveals`() {
        val tracker = ConversationPresentationRevealTracker()
        val id = Uuid.random()
        assertFalse(tracker.isRevealing(id))
        assertFalse(tracker.isMounted(id))

        val mount = tracker.acquireMount(id)
        assertTrue(tracker.isMounted(id))

        val lease1 = tracker.acquireReveal(id)
        val lease2 = tracker.acquireReveal(id)
        assertTrue(tracker.isRevealing(id))

        lease1.release()
        lease1.release() // idempotent
        assertTrue(tracker.isRevealing(id))

        tracker.clearReveals(id)
        assertFalse(tracker.isRevealing(id))

        // Releasing a previously cleared lease must not affect a freshly acquired lease.
        val lease3 = tracker.acquireReveal(id)
        lease2.release()
        assertTrue(tracker.isRevealing(id))

        lease3.release()
        assertFalse(tracker.isRevealing(id))

        mount.release()
        mount.release()
        assertFalse(tracker.isMounted(id))
    }
}
