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
import app.amber.ai.ui.UIMessage
import app.amber.core.model.toMessageNode
import app.amber.core.service.DialogueNodeAppendResult
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.datastore.preferences.core.longPreferencesKey
import app.amber.feature.bot.SpecialistBotStore
import app.amber.core.context.PreparedContextEditor
import kotlinx.coroutines.flow.first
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
        concurrentHttp: Boolean = false,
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
            if (ex.requestMethod == "POST") {
                val request = MacGatewayJson.decodeFromString<ConversationHandoffCreateRequest>(ex.requestBody.bufferedReader().readText())
                val body = """{"id":"out-${request.roundtripId}","createdAtMs":1000,"expiresAtMs":9999999999999}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else if (ex.requestMethod == "DELETE") {
                deletedIds += ex.requestURI.rawPath.substringAfterLast('/')
                ex.sendResponseHeaders(204, -1)
                ex.close()
            } else {
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
        }
        if (concurrentHttp) server.executor = java.util.concurrent.ForkJoinPool.commonPool()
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
            timelineSink = ConversationStoreCloudDialogueSink(convStore),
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
              "createdAtMs": ${System.currentTimeMillis() - 10_000 + createdAtMs},
              "expiresAtMs": 9999999999999
            }
        """.trimIndent()
    }

    @Test fun legacySilentReturnUsesLockedModeUpdatesOnlyTheAnchoredCard() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        val prefs = CollabPreferences(context)
        try {
            val user = UIMessage.user("原始请求")
            val conversation = h.convC.toString()
            h.convStore.appendDialogueNode(h.convC, user.toMessageNode())
            prefs.mode = "silent"
            h.macRepo.createHandoff(ConversationHandoffCreateRequest(roundtripId = "quiet", autoReturn = true,
                sourceConversationId = conversation, targetDeviceId = "iphone-18-pro", summary = "原始请求"),
                requestAnchor = user.id.toString())
            prefs.mode = "raw"
            h.macRepo.receipts.voice = { error("must not speak") }
            val before = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals("pending", before.flatMap { it.parts }.filterIsInstance<UIMessagePart.CrossDeviceCard>().single().status)
            h.currentHandoffsJson.set("[${returnResultJson("quiet_result", h.convC, "原文", "quiet")}]")
            h.macRepo.refreshLatestHandoffs()
            assertTrue(h.coordinator.ingestPushedHandoff("quiet_result", h.generation))
            val after = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(before.map { it.id }, after.map { it.id })
            assertEquals("done", after.flatMap { it.parts }.filterIsInstance<UIMessagePart.CrossDeviceCard>().single().status)
            val entry = h.convStore.collab.center("cloud", "xiaomi-15").single()
            assertEquals("silent", entry.deliveryMode)
            assertEquals("原文", entry.branches.single().text)
            assertTrue(entry.unread)
            assertEquals(0L, h.macRepo.receipts.diagnostics()["final_visible_insert"])
        } finally {
            prefs.mode = "raw"
            h.close()
        }
    }

    @Test fun nativeResultCannotSwitchConversationOrReappearWithNewEventId() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val sink = ConversationStoreCloudDialogueSink(h.convStore, GatewayEndpointRole.CLOUD, "gateway")
            suspend fun deliver(event: String, conversation: Uuid) = sink.projectTaskResult(
                "owner", conversation.toString(), "work", CloudDialogueEvent(id = event, kind = "task_result",
                    workItemId = "work", conversationId = conversation.toString()), "同文", null, null, emptyMap(),
                emptyList()) { true }
            assertTrue(deliver("first", h.convC))
            assertFalse(deliver("second", h.convC))
            assertFalse(deliver("other", h.convD))
            assertEquals(1, h.convRepo.countConversationNodes(h.convC))
            assertEquals(0, h.convRepo.countConversationNodes(h.convD))
            assertEquals(null, h.db.collabDao().receipt("cloud", "other"))
            assertEquals(null, h.convRepo.getConversationById(h.convC)!!.currentMessages.single().chatUpload("primary", "test"))
        } finally {
            h.close()
        }
    }

    @Test fun projectionFailureRollsBackMessageCardAndReceiptThenResumes() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val store = h.convStore
            val dao = h.db.collabDao()
            val card = UIMessagePart.CrossDeviceCard("task", "mac-task:gw-1:call", status = "pending")
            assertTrue(store.upsertCrossDeviceCard(h.convC, card))
            val target = CollabTarget("cloud", "owner", "peer", h.convC.toString())
            val event = CollabEnvelope("call", "event", CollabOrigin("owner", target.conversation), "peer",
                CollabAliases(callId = "call"), messageKind = "raw_result")
            val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("结果")))
            val sql = h.db.openHelper.writableDatabase
            sql.execSQL("""CREATE TRIGGER interrupt_projection BEFORE INSERT ON collab_event_receipt
                BEGIN SELECT RAISE(ABORT, 'simulated crash'); END""")
            suspend fun project() = store.projectDelivery(target, event, message.toMessageNode(), card.copy(status = "done"))
            assertTrue(runCatching { project() }.isFailure)
            assertEquals(1, h.convRepo.countConversationNodes(h.convC))
            assertEquals("pending", store.findCrossDeviceCard(card.cardId)?.second?.status)
            assertEquals("pending", (h.convRepo.getConversationById(h.convC)!!.currentMessages.single()
                .parts.single() as UIMessagePart.CrossDeviceCard).status)
            assertEquals(null, dao.projection("cloud", "call", 1))
            assertEquals(null, dao.receipt("cloud", "event"))
            assertEquals(null, dao.alias("cloud", "call_id", "call"))
            sql.execSQL("DROP TRIGGER interrupt_projection")
            dao.insert(app.amber.agent.data.db.CollabReceipt("cloud", "event", "call", 1, 0, "raw_result",
                "collaboration", "peer", target.conversation, null, null, null, "processing", null, 1, 1))
            assertEquals(DialogueNodeAppendResult.Inserted, project())
            repeat(10) { assertEquals(DialogueNodeAppendResult.AlreadyPresent, project()) }
            assertEquals("completed", dao.receipt("cloud", "event")?.status)
            assertEquals("done", store.findCrossDeviceCard(card.cardId)?.second?.status)
            assertEquals(message.id.toString(), dao.projection("cloud", "call", 1)?.visible_message_id)
            assertEquals(2, h.convRepo.countConversationNodes(h.convC))
        } finally {
            h.close()
        }
    }

    @Test fun negotiatedRecoveryReadsSealedBodyAndRetriesOnlyAckAfterLostResponse() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val calls = CopyOnWriteArrayList<String>()
            val packet = returnResultJson("packet", h.convC, "封存原文", "rt")
            val origin = CollabOrigin("xiaomi-15", h.convC.toString(), "anchor")
            val report = CollabEnvelope("rt", "sealed", origin, "iphone-18-pro",
                CollabAliases(roundtripId = "rt"), messageKind = "raw_result", state = "committed",
                deliveryId = "d", result = Json.parseToJsonElement(packet).jsonObject)
            fun route(path: String, reply: (String) -> String?) {
                h.server.createContext(path) { exchange ->
                    val raw = exchange.requestBody.bufferedReader().readText()
                    calls += exchange.requestMethod + " " + path + " " + exchange.requestHeaders.getFirst(COLLAB_HEADER)
                    val body = reply(raw)?.toByteArray()
                    if (body == null) {
                        exchange.sendResponseHeaders(503, -1)
                        exchange.close()
                    } else {
                        exchange.responseHeaders.add(COLLAB_HEADER, COLLAB_FEATURE)
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                }
            }
            route("/v2/devices/capabilities") { "[]" }
            h.server.removeContext("/v2/handoff")
            val post = AtomicReference<String>()
            route("/v2/handoff") { raw ->
                post.set(raw)
                if ("taskId" in Json.parseToJsonElement(raw).jsonObject)
                    """{"id":"out","taskId":"rt","roundtripId":"rt","deliveryId":"d","createdAtMs":1,"expiresAtMs":9999999999999}"""
                else """{"id":"out2","roundtripId":"legacy","createdAtMs":2,"expiresAtMs":9999999999999}"""
            }
            val base = "/v2/cross-device/delivery"
            fun encode(row: CollabEnvelope) = MacGatewayWireJson.encodeToString(CollabEnvelope.serializer(), row)
            route(base) { encode(if (calls.any { it.startsWith("POST $base/project") }) report.copy(state = "projected") else report) }
            route("$base/project") { encode(report.copy(state = "projected", result = null)) }
            var failAck = true
            route("$base/ack") { if (failAck) null else encode(report.copy(state = "acked", result = null)) }
            route("/v2/cross-device/tasks/active") { """{"items":[]}""" }
            val repo = h.macRepo
            repo.recoverHandoff = h.coordinator::applyReturnResultHandoff
            repo.createHandoff(ConversationHandoffCreateRequest(roundtripId = "rt", autoReturn = true,
                sourceConversationId = h.convC.toString(), targetDeviceId = "iphone-18-pro", summary = "同文"),
                requestAnchor = "anchor")
            val sent = Json.parseToJsonElement(post.get()).jsonObject
            assertEquals("execute:rt", sent["eventId"]?.jsonPrimitive?.content)
            assertEquals("raw", sent["deliveryMode"]?.jsonPrimitive?.content)
            assertTrue("POST /v2/handoff $COLLAB_FEATURE" in calls)
            val client = repo.deliveryClient(h.generation)
            client.collabDeliveryEnabled = false
            repo.refreshDeviceTasks(client)
            assertEquals("projected", h.db.collabDao().delivery("d")?.state)
            failAck = false
            repo.refreshDeviceTasks(client)
            assertEquals("acked", h.db.collabDao().delivery("d")?.state)
            assertEquals(2, calls.count { it == "GET $base $COLLAB_FEATURE" })
            assertEquals(1, calls.count { it == "POST $base/project $COLLAB_FEATURE" })
            assertEquals(2, calls.count { it == "POST $base/ack $COLLAB_FEATURE" })
            assertEquals(1, h.convRepo.countConversationNodes(h.convC))
            assertEquals(1L, repo.receipts.diagnostics()["final_visible_insert"])
            assertEquals(0L, repo.receipts.diagnostics()["report_start"])
            repo.createHandoff(ConversationHandoffCreateRequest(roundtripId = "legacy", autoReturn = true,
                sourceConversationId = h.convC.toString(), targetDeviceId = "iphone-18-pro", summary = "同文"))
            assertFalse("taskId" in Json.parseToJsonElement(post.get()).jsonObject)
            assertTrue("POST /v2/handoff null" in calls)
            assertEquals("legacy", h.convStore.collab.start("cloud", "legacy")?.state)
        } finally {
            h.close()
        }
    }

    @Test
    fun matchedRawReturnsInterleaveAndReplayWithoutReportingAgain() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val receipts = h.macRepo.receipts
            val offered = CopyOnWriteArrayList<Pair<String, String?>>()
            receipts.voice = { offered.add(it.key to it.requestAnchor); false }
            val keys = listOf("rt-a", "rt-b")
            keys.forEach { key ->
                h.macRepo.createHandoff(ConversationHandoffCreateRequest(
                    roundtripId = key, autoReturn = true, sourceConversationId = h.convC.toString(),
                    targetDeviceId = "iphone-18-pro", summary = "同文请求",
                ), requestAnchor = "run-$key")
                assertTrue(receipts.expects(key))
            }
            val gate = CompletableDeferred<Unit>()
            val job = h.scope.launch { gate.await() }
            h.convStore.session(h.convC).setJob(job)
            val ids = listOf("rt-b", "rt-a") + List(10) { "rt-a" }
            h.currentHandoffsJson.set(ids.mapIndexed { index, key ->
                returnResultJson("hnd_$index", h.convC, "同文结果", key)
            }.joinToString(prefix = "[", postfix = "]"))
            assertEquals(ids.size, h.macRepo.refreshLatestHandoffs().size)
            suspend fun deliver(index: Int) {
                assertTrue(h.coordinator.ingestPushedHandoff("hnd_$index", h.generation))
            }
            deliver(0)
            deliver(1)
            assertEquals(keys.reversed(), h.coordinator.deferredReturnResultKeys(h.convC))
            assertTrue(h.convRepo.getConversationById(h.convC)!!.currentMessages.isEmpty())
            assertTrue(keys.none { h.macRepo.deviceTasks.value.getValue(it).settled })
            gate.complete(Unit)
            job.join()
            withTimeout(3_000) { while (h.deletedIds.size < 2) delay(10) }
            assertTrue(keys.none(receipts::expects))
            // Simulate a stale expectation left at the commit/ack boundary.
            receipts.expect("rt-a", h.convC.toString(), "iphone-18-pro", "run-rt-a")
            repeat(10) { deliver(it + 2) }
            assertFalse(receipts.expects("rt-a"))
            assertEquals(12, h.deletedIds.size)
            val messages = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(keys.reversed().map { CrossDeviceHandoffCoordinator.returnResultMessageId(it) }, messages.map { it.id })
            assertEquals(listOf("rt-b" to "run-rt-b", "rt-a" to "run-rt-a"), offered.toList())
            assertTrue(keys.all { h.macRepo.deviceTasks.value.getValue(it).settled })
            assertEquals(2, h.db.openHelper.readableDatabase.query(
                "SELECT COUNT(*) FROM collab_delivery_projection WHERE state='projected' AND visible_message_id IS NOT NULL"
            ).use { it.moveToFirst(); it.getInt(0) })
            assertEquals(mapOf(
                "execute_start" to 0L, "report_start" to 0L, "delivery_commit" to 2L,
                "final_visible_insert" to 2L, "duplicate_suppressed" to 10L,
                "stale_claim_rejected" to 0L, "sync_export" to 0L, "memory_source" to 0L, "speak" to 0L,
            ),
                receipts.diagnostics())
        } finally {
            h.close()
        }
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

    @Test fun externalReceiptCannotEnterAutomaticHandoffOrReturnQueue() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val receipt = MacGatewayJson.decodeFromString<ConversationHandoffItem>(
                returnResultJson("external", h.convC, "同文", "rt")
            ).copy(scope = "external", messageKind = "receipt")
            val replay = receipt.copy(id = "replay", kind = "continue")
            val direct = replay.copy(id = "direct", scope = "chat", messageKind = "user_direct")
            val legacy = direct.copy(id = "legacy", scope = null, messageKind = null)
            val packets = listOf(receipt, replay, replay.copy(id = "again", autoReturn = true), direct, legacy)
            h.currentHandoffsJson.set(MacGatewayJson.encodeToString(packets))
            h.macRepo.refreshLatestHandoffs()
            assertEquals(setOf("direct", "legacy"), h.macRepo.crossDeviceHandoffs.value.map { it.item.id }.toSet())
            assertTrue(h.macRepo.incomingReturnResultHandoffs.value.isEmpty())
            assertFalse(h.coordinator.continueHandoffInConversation(h.convC,
                CrossDeviceHandoffEntry(GatewayEndpointRole.CLOUD, "Cloud", replay, h.generation)))
            assertTrue(h.convRepo.getConversationById(h.convC)!!.currentMessages.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun tenDeliveriesAcrossSseAndPullProduceOneReply() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val repo = h.macRepo
            repo.createHandoff(ConversationHandoffCreateRequest(roundtripId = "rt", autoReturn = true,
                sourceConversationId = h.convC.toString(), targetDeviceId = "iphone-18-pro", summary = "任务"),
                requestAnchor = "anchor")
            val spoken = mutableListOf<String>()
            repo.receipts.voice = { spoken.add(it.key) }
            repeat(10) { index ->
                val id = "packet-$index"
                val packet = returnResultJson(id, h.convC, "原文", "rt")
                if (index % 2 == 0) {
                    repo.handleStreamEvent(repo.deliveryClient(h.generation), CrossDeviceEventEnvelope(
                        type = CrossDeviceEventType.HANDOFF_CREATED, payload = Json.parseToJsonElement(packet)))
                    assertTrue(h.coordinator.applyReturnResultHandoff(repo.incomingReturnResultHandoffs.value.single()))
                } else {
                    h.currentHandoffsJson.set("[$packet]")
                    repo.refreshLatestHandoffs()
                    assertTrue(h.coordinator.ingestPushedHandoff(id, h.generation))
                }
            }
            assertEquals(10, h.deletedIds.size)
            assertEquals("原文", h.convRepo.getConversationById(h.convC)!!.currentMessages.single().toText())
            assertEquals(listOf("rt"), spoken)
            assertEquals(1L, repo.receipts.diagnostics()["delivery_commit"])
            assertEquals(9L, repo.receipts.diagnostics()["duplicate_suppressed"])
            assertEquals(0L, repo.receipts.diagnostics()["report_start"])
        } finally {
            h.close()
        }
    }

    private enum class History { OFF, FIRST, LAST }

    @Test fun interleavedWithSyncOff() = interleaved(History.OFF)
    @Test fun interleavedWithHistoryFirst() = interleaved(History.FIRST)
    @Test fun interleavedWithResultsFirst() = interleaved(History.LAST)

    private fun interleaved(history: History) = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val receipts = h.macRepo.receipts
            val spoken = mutableListOf<Pair<String, String?>>()
            receipts.voice = { spoken.add(it.key to it.requestAnchor) }
            val local = "xiaomi-15"
            val keys = listOf("a", "b")
            val peers = mapOf("a" to "mac", "b" to "iphone-18-pro")
            val prefs = PreferenceDataStoreFactory.create(scope = h.scope) { File(h.tempDir, "history.preferences_pb") }
            val main = PersonalAgentMainSessionStore.createForTesting(
                context.getSharedPreferences("main-${h.convC}", Context.MODE_PRIVATE)
            ) { h.convC.toString() }
            val sync = ChatSyncConversations(h.convStore, h.convRepo, main, SpecialistBotStore())
            val target = MemorySyncTarget("gw-1", local, h.macRepo.deliveryClient(h.generation))
            val now = System.currentTimeMillis()
            val exports = CopyOnWriteArrayList<String>()
            val pulls = CopyOnWriteArrayList<String>()
            val replay = keys.mapIndexed { i, key ->
                ChatSyncMessage(key, "primary", "assistant", "同文", createdAtMs = now, seq = i + 1L,
                    originDeviceId = peers.getValue(key), scope = "collaboration", messageKind = "raw_result")
            }
            h.server.createContext("/v2/sync/messages") { ex ->
                val body = if (ex.requestMethod == "POST") {
                    val batch = Json.decodeFromString<ChatSyncBatch>(ex.requestBody.bufferedReader().readText())
                    exports.addAll(batch.messages.map { it.clientMessageId })
                    val ack = batch.messages.map { ChatSyncResult(it.clientMessageId, 3, "accepted") }
                    Json.encodeToString(ChatSyncResponse(ack.size, 0, 3, ack))
                } else {
                    pulls += ex.requestURI.rawQuery
                    Json.encodeToString(ChatSyncPage(replay, 2, 2, false))
                }.toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            suspend fun pull() = sync.sync(prefs, target, now) { history != History.OFF }
            h.convStore.ensureInitialized(h.convC)
            val chat = UIMessage.user("同文")
            h.convStore.appendUserNode(h.convC, chat.toMessageNode())
            for (key in keys) {
                h.macRepo.createHandoff(ConversationHandoffCreateRequest(
                    roundtripId = key, autoReturn = true, sourceConversationId = h.convC.toString(),
                    targetDeviceId = peers.getValue(key), summary = "同文",
                ), requestAnchor = "run-$key")
            }
            if (history == History.FIRST) pull()
            val order = listOf("a", "b", "a", "b", "a")
            val packets = order.mapIndexed { index, key ->
                MacGatewayJson.decodeFromString<ConversationHandoffItem>(returnResultJson("h$index", h.convC, "同文", key))
                    .copy(sourceDeviceId = peers.getValue(if (index == 0) "b" else key))
            }
            h.currentHandoffsJson.set(MacGatewayJson.encodeToString(packets))
            assertEquals(order.size, h.macRepo.refreshLatestHandoffs().size)
            assertFalse(h.coordinator.ingestPushedHandoff("h0", h.generation))
            assertTrue(keys.all(receipts::expects))
            for (index in 1..4) assertTrue(h.coordinator.ingestPushedHandoff("h$index", h.generation))
            if (history != History.FIRST) pull()
            val nodes = h.convRepo.getConversationById(h.convC)!!.messageNodes
            nodes.drop(1).forEach { sync.enqueue(prefs, target, h.convC, it) }
            pull()
            val messages = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(listOf(chat.id) + keys.reversed().map { CrossDeviceHandoffCoordinator.returnResultMessageId(it) },
                messages.map { it.id })
            assertEquals(listOf(chat.id), PreparedContextEditor.memorySources(messages).map { it.id })
            assertEquals(listOf("b" to "run-b", "a" to "run-a"), spoken)
            assertEquals(2L, receipts.diagnostics()["speak"])
            assertEquals(2L, receipts.diagnostics()["final_visible_insert"])
            assertEquals(0L, receipts.diagnostics()["report_start"])
            assertEquals(if (history == History.OFF) emptyList() else listOf(chat.id.toString()), exports.toList())
            assertEquals(if (history == History.OFF) null else 2L, prefs.data.first()[longPreferencesKey("chat_seq_gw-1_$local")])
            if (history == History.OFF) assertTrue(pulls.isEmpty()) else assertTrue(pulls.last().startsWith("afterSeq=2&"))
        } finally {
            h.close()
        }
    }

    private fun com.sun.net.httpserver.HttpExchange.respond(json: String, code: Int = 200) {
        val bytes = json.toByteArray()
        responseHeaders.add(COLLAB_HEADER, "$COLLAB_FEATURE,summary,collab_center_v1")
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun Harness.capabilities() {
        server.createContext("/v2/devices/capabilities") {
            it.respond("""[{"deviceId":"iphone-18-pro","features":["collab_delivery_v1","summary","collab_center_v1"]}]""")
        }
    }

    @Test fun centerSyncAndDetailCatchUpQueuedTaskWithoutReplayingProgress() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val repo = h.macRepo
            val client = repo.deliveryClient(h.generation)
            val ledger = checkNotNull(repo.collab).ledger
            val device = "xiaomi-15"
            val chat = h.convC.toString()
            val origin = CollabOrigin(device, chat)
            val entry = CenterEntry("cloud", "rt", device, "peer", origin, "d", 1, "raw",
                "waiting", "running", 12_000, false)
            ledger.register(CollabEnvelope("rt", "execute:rt", origin, "peer", CollabAliases(roundtripId = "rt")), true)
            val queued = CrossDeviceTaskSnapshot(roundtripId = "rt", taskId = "rt", conversationId = chat,
                originDeviceId = device, targetDeviceId = "peer", phase = "queued", revision = -1)
            suspend fun emit(snapshot: CrossDeviceTaskSnapshot) = repo.handleStreamEvent(client,
                CrossDeviceEventEnvelope(type = "device_call.progress", payload = MacGatewayWireJson.encodeToJsonElement(snapshot)))
            emit(queued)
            fun task() = repo.deviceTasks.value.getValue("rt")
            assertEquals("等待接手", task().elapsedLabel(12_000))
            val running = queued.copy(phase = "running", revision = 3, startedAtMs = 1_000,
                serverTimeMs = 12_000, eventId = "stream-3", steps = listOf(OrchestrationStepItem("s", "整理材料")))
            assertTrue(ledger.acceptProgress(running.mergeTask(null, device, 12_000)!!))
            fun detail(snap: CrossDeviceTaskSnapshot) = entry.copy(phase = snap.phase, branches = listOf(
                CenterBranch(timeline = listOf(snap, queued.copy(revision = 0)).map {
                    MacGatewayWireJson.encodeToJsonElement(it).jsonObject
                })))
            val response = AtomicReference(detail(running.copy(eventId = "detail-3")))
            h.server.createContext("/v2/cross-device/sync") {
                it.respond(MacGatewayWireJson.encodeToString(CenterPage(listOf(entry), 1, false, "tasks")))
            }
            h.server.createContext("/v2/cross-device/sync/cursor") { it.respond("""{"streamKey":"tasks","cursor":1}""") }
            h.server.createContext("/v2/cross-device/tasks/detail") { it.respond(MacGatewayWireJson.encodeToString(response.get())) }
            repo.syncCollabCenter(client, device)
            assertEquals("running", ledger.center("cloud", device).single().phase)
            assertEquals("running", task().snapshot.phase)
            assertEquals("整理材料", task().snapshot.steps?.single()?.title)
            assertEquals("▸ 00:11", task().elapsedLabel(12_000 - task().clockOffsetMs))
            assertEquals(1, ledger.dao.events("cloud").count { it.message_kind == "progress" })
            response.set(detail(running.copy(revision = 4, eventId = "detail-4", phase = "waiting_approval", approvalId = "a")))
            repo.collabDetail(client, entry)
            assertTrue(task().waiting)
            assertTrue(task().rawDelivery)
            emit(running)
            assertTrue(task().waiting)
            val completed = running.copy(phase = "completed", status = "completed", revision = 5, eventId = "detail-5")
            response.set(detail(completed.copy(originDeviceId = "other")))
            repo.collabDetail(client, entry)
            assertTrue(task().waiting)
            response.set(detail(completed))
            repo.collabDetail(client, entry)
            assertEquals("正在带回结果", task().line)
            val result = CollabEnvelope("rt", "result:rt", origin, "peer", CollabAliases(roundtripId = "rt"),
                messageKind = "raw_result", deliveryId = "d", state = "committed")
            val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("结果")))
            h.convStore.projectDelivery(CollabTarget("cloud", device, "peer", chat), result, message.toMessageNode(), null)
            repo.collabDetail(client, entry)
            assertTrue(task().settled)
            response.set(detail(running.copy(revision = 6, eventId = "detail-6")))
            repo.collabDetail(client, entry)
            assertTrue(repo.deviceTasks.value.values.tasksForChat(chat).isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun legacySummaryPreferenceDefaultsNewTasksToRawUntilSilentIsEnabled() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        val storage = context.getSharedPreferences("amber_collaboration", Context.MODE_PRIVATE)
        val old = storage.getString("mode", null)
        try {
            h.capabilities()
            val repo = h.macRepo
            val session = checkNotNull(repo.collab)
            val client = repo.deliveryClient(h.generation)
            val connection = checkNotNull(repo.state.value.connection)
            val prefs = CollabPreferences(context)
            suspend fun prepare(id: String) = session.prepare(client, connection, id, h.convC.toString(),
                "iphone-18-pro", null, CollabAliases(roundtripId = id))?.deliveryMode

            storage.edit().remove("mode").apply()
            assertEquals("raw", prefs.mode)
            storage.edit().putString("mode", "summary").apply()
            assertEquals("raw", prefs.mode)
            assertEquals("raw", prepare("legacy"))
            assertEquals("summary", storage.getString("mode", null))
            prefs.mode = "silent"
            assertEquals("silent", prepare("quiet"))
            prefs.mode = "raw"
            assertEquals("raw", prepare("normal"))
            assertEquals("silent", prepare("quiet"))
        } finally {
            storage.edit().putString("mode", old).apply()
            h.close()
        }
    }

    @Test fun roundtripSummaryFromEarlyTerminalProgress() = earlyDelivery(false, "summary")
    @Test fun roundtripSilentFromEarlyTerminalProgress() = earlyDelivery(false, "silent")
    @Test fun composerSummaryFromConcurrentTerminalEvents() = earlyDelivery(true, "summary")
    @Test fun composerSilentFromCompletedProgressOnly() = earlyDelivery(true, "silent")

    private fun earlyDelivery(composer: Boolean, mode: String) = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false, concurrentHttp = true)
        val prefs = CollabPreferences(context)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            prefs.mode = mode
            val repo = h.macRepo
            val client = repo.deliveryClient(h.generation)
            repo.recoverHandoff = h.coordinator::applyReturnResultHandoff
            repo.summarizeDelivery = { delay(50); "唯一汇总" }
            repo.receipts.voice = { true }
            val post = CompletableDeferred<CollabEnvelope>()
            val events = CopyOnWriteArrayList<String>()
            val conversation = h.convC.toString()
            val peer = "iphone-18-pro"
            h.capabilities()
            if (!composer) h.server.removeContext("/v2/handoff")
            h.server.createContext(if (composer) "/v2/devices/$peer/calls" else "/v2/handoff") { ex ->
                val start = MacGatewayJson.decodeFromString<CollabEnvelope>(ex.requestBody.bufferedReader().readText())
                post.complete(start)
                release.await(8, java.util.concurrent.TimeUnit.SECONDS)
                ex.respond(if (composer) """{"callId":"${start.taskId}","status":"pending"}"""
                    else """{"id":"out","taskId":"rt","roundtripId":"rt","deliveryId":"d","createdAtMs":1,"expiresAtMs":9999999999999}""")
            }
            val user = UIMessage.user("请求")
            if (!composer) h.convStore.appendDialogueNode(h.convC, user.toMessageNode())
            if (mode == "summary") {
                // Resume a previously negotiated summary after the default has changed to raw.
                val id = if (composer) Uuid.random().toString() else "rt"
                val aliases = if (composer) CollabAliases(callId = id, requestId = user.id.toString())
                    else CollabAliases(roundtripId = id)
                val locked = checkNotNull(repo.collab).prepare(client, checkNotNull(repo.state.value.connection),
                    id, conversation, peer, user.id.toString(), aliases, "请求", preference = mode)
                assertEquals("summary", locked?.deliveryMode)
            }
            val sending = async(Dispatchers.IO) {
                if (composer) repo.sendComposerMacTask(DeviceCapabilitiesSnapshot(peer, "Mac"), conversation,
                    user.parts, user.id.toString(), null, h.generation)
                else repo.createHandoff(ConversationHandoffCreateRequest(roundtripId = "rt", autoReturn = true,
                    sourceConversationId = conversation, targetDeviceId = peer, summary = "请求"), requestAnchor = user.id.toString())
            }
            val start = withTimeout(5000) { post.await() }
            val id = start.taskId
            assertEquals(mode, start.deliveryMode)
            val raw = Json.parseToJsonElement(if (composer)
                """{"callId":"$id","status":"completed","result":{"text":"原文"}}"""
                else returnResultJson("reply", h.convC, "原文", id)).jsonObject
            val silent = mode == "silent"
            var row = start.copy(eventId = "result:$id", messageKind = if (silent) "receipt" else "raw_result",
                deliveryId = "d", state = if (silent) "committed" else "ready", result = raw.takeUnless { silent })
            h.server.createContext("/v2/cross-device/tasks/detail") { ex ->
                ex.respond(MacGatewayWireJson.encodeToString(CenterEntry("cloud", id, "xiaomi-15", peer, start.origin,
                    "d", 1, mode, "committed", "completed", 20, true, branches = listOf(CenterBranch(result = raw)))))
            }
            h.server.createContext("/v2/cross-device/delivery") { ex ->
                val action = ex.requestURI.path.substringAfterLast('/')
                events += action
                if (ex.requestMethod == "POST") {
                    val cmd = MacGatewayJson.decodeFromString<DeliveryCommand>(ex.requestBody.bufferedReader().readText())
                    row = when (action) {
                        "claim" -> row.copy(state = "claimed", claimEpoch = 1, claimRequestId = cmd.claimRequestId,
                            leaseUntilMs = System.currentTimeMillis() + 60000)
                        "prepare" -> row.copy(state = "prepared", answerRef = cmd.answerRef)
                        "commit" -> row.copy(state = "committed", eventId = "final:d", messageKind = "final", result = null)
                        "project" -> row.copy(state = "projected")
                        "ack" -> row.copy(state = "acked")
                        else -> error(action)
                    }
                }
                ex.respond(MacGatewayWireJson.encodeToString(row))
            }
            suspend fun emit(type: String, json: String) = repo.handleStreamEvent(client,
                CrossDeviceEventEnvelope(type = type, payload = Json.parseToJsonElement(json)))
            val key = if (composer) "callId" else "roundtripId"
            val progress = """{"$key":"$id","taskId":"$id","scope":"collaboration","messageKind":"progress",
                "phase":"completed","status":"completed","revision":2,"originDeviceId":"xiaomi-15",
                "conversationId":"$conversation","targetDeviceId":"$peer"}"""
            if (!composer || !silent) emit(CrossDeviceEventType.DEVICE_CALL_PROGRESS, progress)
            if (composer) emit(CrossDeviceEventType.DEVICE_CALL_COMPLETED,
                """{"callId":"$id","scope":"collaboration","status":"completed","messageKind":"progress"}""")
            prefs.mode = "raw"
            delay(100)
            assertEquals(if (composer) 0 else 1, h.convRepo.countConversationNodes(h.convC))
            assertTrue(events.isEmpty())
            release.countDown()
            sending.await()
            withTimeout(5000) { while (h.db.collabDao().delivery("d")?.state != "acked") delay(15) }
            emit(CrossDeviceEventType.DEVICE_CALL_PROGRESS, progress)
            val messages = h.convRepo.getConversationById(h.convC)!!.currentMessages
            assertEquals(if (silent) 2 else 3, messages.size)
            assertEquals(MessageRole.USER, messages[0].role)
            assertEquals("done", (messages[1].parts.single() as UIMessagePart.CrossDeviceCard).status)
            if (!silent) assertEquals("唯一汇总", messages[2].toText())
            assertEquals(if (silent) 0L else 1L, repo.receipts.diagnostics()["speak"])
            assertEquals(if (silent) 0 else 1, events.count { it == "claim" })
            assertEquals(1, events.count { it == "delivery" })
            assertEquals(1L, repo.receipts.diagnostics()["delivery_commit"])
            assertTrue(repo.deviceTasks.value.getValue(id).settled)
            assertTrue(repo.incomingCallReceipts.value.isEmpty())
        } finally {
            release.countDown()
            prefs.mode = "raw"
            h.close()
        }
    }


    @Test fun deferredHandoffProjectConflictDoesNotBlockNextTask() = confirmFailure(false)
    @Test fun deferredComposerLostAckDoesNotBlockNextTask() = confirmFailure(true)

    private fun confirmFailure(composer: Boolean) = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val repo = h.macRepo
            val client = repo.deliveryClient(h.generation)
            repo.recoverHandoff = h.coordinator::applyReturnResultHandoff
            val rows = java.util.concurrent.ConcurrentHashMap<String, CollabEnvelope>()
            val transitions = CopyOnWriteArrayList<String>()
            for (key in listOf("a", "b")) {
                val start = CollabEnvelope(key, "execute:$key", CollabOrigin("xiaomi-15", h.convC.toString()),
                    "iphone-18-pro", if (composer) CollabAliases(callId = key) else CollabAliases(roundtripId = key))
                h.convStore.collab.register(start, true)
                val body = if (composer) """{"callId":"$key","status":"completed","result":{"text":"$key"}}"""
                    else returnResultJson("r-$key", h.convC, key, key)
                rows[key] = start.copy(eventId = "result:$key", messageKind = "raw_result",
                    state = "committed", deliveryId = "d-$key", result = Json.parseToJsonElement(body).jsonObject)
            }
            val fail = java.util.concurrent.atomic.AtomicBoolean(true)
            h.server.createContext("/v2/cross-device/tasks/active") { it.respond("""{"items":[]}""") }
            h.server.createContext("/v2/cross-device/delivery") { ex ->
                val cmd = if (ex.requestMethod == "POST")
                    MacGatewayJson.decodeFromString<DeliveryCommand>(ex.requestBody.bufferedReader().readText()) else null
                val key = cmd?.taskId ?: ex.requestURI.query.substringAfter("taskId=").substringBefore('&')
                val action = ex.requestURI.path.substringAfterLast('/')
                if (cmd != null) transitions += "$key:$action"
                val broken = key == "a" && fail.get()
                if (broken && !composer && action == "project") ex.respond("""{"error":"stale_claim"}""", 409)
                else {
                    if (cmd != null) rows[key] = rows.getValue(key).copy(state = if (action == "project") "projected" else "acked")
                    if (broken && composer && action == "ack") ex.respond("{}", 503)
                    else ex.respond(MacGatewayWireJson.encodeToString(rows.getValue(key)))
                }
            }
            val unblock = CompletableDeferred<Unit>()
            val generating = h.scope.launch { unblock.await() }
            h.convStore.session(h.convC).setJob(generating)
            repo.receipts.voice = { true }
            repo.refreshDeviceTasks(client)
            assertEquals(0, h.convRepo.countConversationNodes(h.convC))
            unblock.complete(Unit)
            generating.join()
            withTimeout(5000L) { while (h.db.collabDao().delivery("d-b")?.state != "acked") delay(15) }
            assertEquals("projected", h.db.collabDao().delivery("d-a")?.state)
            assertEquals(1, transitions.count { it == "a:project" })
            assertEquals(listOf("a", "b"), h.convRepo.getConversationById(h.convC)!!.currentMessages.map { it.toText() })
            fail.set(false)
            repo.refreshDeviceTasks(client)
            assertEquals("acked", h.db.collabDao().delivery("d-a")?.state)
            assertEquals(if (composer) 1 else 2, transitions.count { it == "a:project" })
            assertEquals(1, transitions.count { it == "a:ack" })
            assertEquals(2L, repo.receipts.diagnostics()["speak"])
            assertEquals(2, h.convRepo.countConversationNodes(h.convC))
        } finally {
            h.close()
        }
    }

    @Test fun missingMediaIsNeitherAcknowledgedNorAllowedToStarveTheQueue() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            h.server.createContext("/v2/relay/items/media") { it.respond("{}", 404) }
            val unblock = CompletableDeferred<Unit>()
            val generating = h.scope.launch { unblock.await() }
            h.convStore.session(h.convC).setJob(generating)
            h.macRepo.createHandoff(ConversationHandoffCreateRequest(roundtripId = "a", autoReturn = true,
                sourceConversationId = h.convC.toString(), targetDeviceId = "iphone-18-pro", summary = "请求"))
            val first = MacGatewayJson.decodeFromString<ConversationHandoffItem>(returnResultJson("a", h.convC, "A", "a"))
                .copy(messages = listOf(HandoffMessageItem("assistant", "A", listOf(HandoffAttachmentRef("media", "text/plain", "a.txt")))))
            suspend fun accept(item: ConversationHandoffItem) {
                h.currentHandoffsJson.set(MacGatewayWireJson.encodeToString(listOf(item)))
                h.macRepo.refreshLatestHandoffs()
                assertTrue(h.coordinator.ingestPushedHandoff(item.id, h.generation))
            }
            accept(first)
            accept(MacGatewayJson.decodeFromString(returnResultJson("b", h.convC, "B", "b")))
            assertEquals(listOf("a", "b"), h.coordinator.deferredReturnResultKeys(h.convC))
            unblock.complete(Unit)
            generating.join()
            withTimeout(5000) { while ("b" !in h.deletedIds) delay(15) }
            assertTrue(h.coordinator.deferredReturnResultKeys(h.convC).isEmpty())
            assertFalse("a" in h.deletedIds)
            assertEquals("missing_attachment", h.db.collabDao().receipt("cloud", "execute:a")?.error_code)
            accept(MacGatewayJson.decodeFromString(returnResultJson("c", h.convC, "C", "c")))
            assertTrue("c" in h.deletedIds)
            h.server.removeContext("/v2/relay/items/media")
            h.server.createContext("/v2/relay/items/media") {
                it.respond("""{"id":"media","kind":"file","mimeType":"text/plain","dataBase64":"YWJj"}""")
            }
            accept(first)
            assertTrue("a" in h.deletedIds)
            assertEquals(null, h.db.collabDao().receipt("cloud", "execute:a")?.error_code)
            assertEquals(3L, h.macRepo.receipts.diagnostics()["final_visible_insert"])
            assertEquals(3, h.convRepo.countConversationNodes(h.convC))
        } finally {
            h.close()
        }
    }


    @Test fun definitiveRejectionsNeverLeaveAPendingTaskOrUserEchoButUncertainPostsRemainRecoverable() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            h.capabilities()
            val repo = h.macRepo
            val peer = "iphone-18-pro"
            val response = AtomicReference(200 to "")
            h.server.removeContext("/v2/handoff")
            for (path in listOf("/v2/devices/$peer/calls", "/v2/handoff")) {
                h.server.createContext(path) { ex ->
                    ex.requestBody.use { it.readBytes() }
                    val (status, json) = response.get()
                    ex.respond(json, status)
                }
            }
            val cases = listOf(200 to "device_denied", 200 to "rate_limited", 400 to "invalid_body",
                403 to "forbidden", 404 to "not_found", 413 to "too_large", 409 to "delivery_disabled",
                409 to "delivery_not_negotiated", 409 to "roundtrip_conflict", 503 to "unavailable", 409 to "uncertain")
            val uncertain = mutableListOf<String>()
            for ((status, code) in cases) {
                response.set(status to if (status == 200)
                    """{"callId":"","status":"failed","error":{"code":"$code","message":"未受理 $code"}}"""
                    else """{"error":"$code"}""")
                val request = Uuid.random().toString()
                val failure = runCatching {
                    repo.sendComposerMacTask(DeviceCapabilitiesSnapshot(peer), h.convC.toString(),
                        listOf(UIMessagePart.Text("任务")), request, null, h.generation)
                }.exceptionOrNull()
                assertTrue(failure is MacGatewayException)
                if (status == 200) assertEquals("未受理 $code", failure?.message)
                val ids = mutableListOf(h.db.collabDao().alias("cloud", "request_id", request)!!.task_id)
                if (status != 200) {
                    assertTrue(runCatching {
                        repo.createHandoff(ConversationHandoffCreateRequest(roundtripId = code, autoReturn = true,
                            sourceConversationId = h.convC.toString(), targetDeviceId = peer, summary = "任务"))
                    }.isFailure)
                    ids += code
                }
                for (id in ids) {
                    val row = h.db.collabDao().receipt("cloud", "execute:$id")!!
                    if (status == 503 || code == "uncertain") {
                        uncertain += id
                        assertEquals("processing", row.status)
                    } else {
                        assertEquals("rejected", row.status)
                        assertEquals(code, row.error_code)
                    }
                }
            }
            val reopened = CollabLedger(h.db)
            assertEquals(uncertain.toSet(), reopened.waiting("xiaomi-15").map { it.taskId }.toSet())
            for (entry in reopened.center("cloud", "xiaomi-15").filterNot { it.taskId in uncertain }) {
                assertEquals("failed", entry.phase)
                assertFalse("running" in entry.folders("xiaomi-15"))
            }
            assertEquals(0, h.convRepo.countConversationNodes(h.convC))
        } finally {
            h.close()
        }
    }

    @Test fun unsupportedAuthorityCannotPoisonRecoverySseInboxOrHandoff() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val repo = h.macRepo
            val client = repo.deliveryClient(h.generation)
            val ledger = h.convStore.collab
            val rows = java.util.concurrent.ConcurrentHashMap<String, CollabEnvelope>()
            val reads = CopyOnWriteArrayList<String>()
            h.server.createContext("/v2/cross-device/tasks/active") { it.respond("""{"items":[]}""") }
            h.server.createContext("/v2/cross-device/delivery") { ex ->
                val cmd = if (ex.requestMethod == "POST")
                    MacGatewayJson.decodeFromString<DeliveryCommand>(ex.requestBody.bufferedReader().readText()) else null
                val key = cmd?.taskId ?: ex.requestURI.query.substringAfter("taskId=").substringBefore('&')
                if (cmd == null) reads += key
                val row = rows.getValue(key)
                ex.respond(MacGatewayWireJson.encodeToString(when (ex.requestURI.path.substringAfterLast('/')) {
                    "project" -> row.copy(state = "projected")
                    "ack" -> row.copy(state = "acked")
                    else -> row
                }))
            }
            suspend fun register(key: String, handoff: Boolean = false) {
                val start = CollabEnvelope(key, "execute:$key", CollabOrigin("xiaomi-15", h.convC.toString()),
                    "iphone-18-pro", if (handoff) CollabAliases(roundtripId = key) else CollabAliases(callId = key))
                ledger.register(start, true)
                rows[key] = start.copy(eventId = "result:$key", messageKind = "raw_result", state = "committed",
                    deliveryId = "d-$key", requiredVersion = if (key.startsWith("bad")) 9 else 1,
                    result = Json.parseToJsonElement("""{"callId":"$key","status":"completed","result":{"text":"$key"}}""").jsonObject)
            }
            register("bad-refresh")
            register("ok-refresh")
            repo.refreshDeviceTasks(client)
            register("bad-sse")
            register("ok-sse")
            for (key in listOf("bad-sse", "ok-sse")) {
                repo.handleStreamEvent(client, CrossDeviceEventEnvelope(type = CrossDeviceEventType.DEVICE_CALL_COMPLETED,
                    payload = Json.parseToJsonElement("""{"callId":"$key","status":"completed"}""")))
            }
            register("bad-inbox")
            register("ok-inbox")
            h.server.createContext("/v2/cross-device/inbox") {
                it.respond("""{"now":67,"callReceipts":[{"callId":"bad-inbox","status":"completed"},{"callId":"ok-inbox","status":"completed"}]}""")
            }
            assertNotNull(repo.pollCrossDeviceInbox(h.generation, fullSnapshot = true))
            register("bad-handoff", true)
            val item = MacGatewayJson.decodeFromString<ConversationHandoffItem>(returnResultJson("p", h.convC, "x", "bad-handoff"))
            assertFalse(h.coordinator.applyReturnResultHandoff(CrossDeviceHandoffEntry(GatewayEndpointRole.CLOUD, "Cloud", item, h.generation)))
            assertTrue(ledger.waiting("xiaomi-15").isEmpty())
            repo.refreshDeviceTasks(client)
            for (id in rows.keys.filter { it.startsWith("bad") }) {
                assertEquals(1, reads.count { it == id })
                assertEquals("unsupported_version", ledger.dao.receipt("cloud", "execute:$id")?.error_code)
                assertEquals("rejected", ledger.dao.receipt("cloud", "result:$id")?.status)
                assertEquals(null, ledger.dao.latest("cloud", id))
            }
            assertEquals(3, h.convRepo.countConversationNodes(h.convC))
            assertEquals(3L, repo.receipts.diagnostics()["delivery_commit"])
        } finally {
            h.close()
        }
    }

    @Test fun unsupportedNativeResultAdvancesCursorAndLaterOutcomesKeepTheirPhase() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val repo = h.macRepo
            val client = repo.deliveryClient(h.generation)
            for ((i, phase) in listOf("unsupported", "failed", "cancelled", "completed").withIndex()) {
                val event = CloudDialogueEvent(seq = i + 1L, id = "e-$i", kind = "task_result", text = "结果",
                    workItemId = "w-$i", outcome = phase, conversationId = h.convC.toString(), requiredVersion = if (i == 0) 9 else 1)
                repo.handleStreamEvent(client, CrossDeviceEventEnvelope(type = CrossDeviceEventType.DIALOGUE_EVENT,
                    payload = Json.parseToJsonElement(MacGatewayWireJson.encodeToString(event))))
                assertEquals(i + 1L, repo.cloudDialogueState.value.cursor)
            }
            assertEquals("unsupported_version", h.db.collabDao().receipt("cloud", "e-0")?.error_code)
            assertEquals(3, h.convRepo.countConversationNodes(h.convC))
            val entries = h.convStore.collab.center("cloud", "xiaomi-15").associateBy { it.taskId }
            assertEquals("failed", entries.getValue("w-1").phase)
            assertTrue(entries.getValue("w-1").pending)
            assertEquals("cancelled", entries.getValue("w-2").phase)
            assertFalse(entries.getValue("w-2").pending)
            assertEquals("completed", entries.getValue("w-3").phase)
        } finally {
            h.close()
        }
    }


    @Test fun phaseOnlyReturnsRepairAPendingCardWithoutReinsertingTheAnswer() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        try {
            val repo = h.macRepo
            repo.receipts.voice = { true }
            val user = UIMessage.user("委派")
            h.convStore.appendDialogueNode(h.convC, user.toMessageNode())
            for (phase in listOf("cancelled", "failed", "completed")) {
                repo.createHandoff(ConversationHandoffCreateRequest(roundtripId = phase, autoReturn = true,
                    sourceConversationId = h.convC.toString(), targetDeviceId = "iphone-18-pro", summary = "委派"),
                    requestAnchor = null)
                val cardId = "collab:cloud:$phase"
                val pending = UIMessagePart.CrossDeviceCard("result", cardId, status = "pending")
                suspend fun receive(packet: String) {
                    val item = MacGatewayJson.decodeFromString<ConversationHandoffItem>(returnResultJson(
                        packet, h.convC, if (phase == "completed") "结果" else "", phase)).copy(phase = phase)
                    h.currentHandoffsJson.set(MacGatewayWireJson.encodeToString(listOf(item)))
                    repo.refreshLatestHandoffs()
                    assertTrue(h.coordinator.ingestPushedHandoff(packet, h.generation))
                }
                receive("r-$phase")
                val expected = if (phase == "completed") "done" else phase
                assertEquals(null, h.convStore.findCrossDeviceCard(cardId))
                // Simulate a card inserted after an old build had already projected the answer.
                assertTrue(h.convStore.upsertCrossDeviceCard(h.convC, pending))
                assertEquals("pending", h.convStore.findCrossDeviceCard(cardId)!!.second.status)
                receive("dup-$phase")
                assertEquals(expected, h.convStore.findCrossDeviceCard(cardId)!!.second.status)
                assertFalse(h.convStore.upsertCrossDeviceCard(h.convC, pending))
                val entry = h.convStore.collab.center("cloud", "xiaomi-15").single { it.taskId == phase }
                assertEquals(phase, entry.phase)
                assertEquals(phase == "failed", entry.pending)
                assertEquals(phase, repo.deviceTasks.value.getValue(phase).snapshot.phase)
            }
            assertEquals(3L, repo.receipts.diagnostics()["speak"])
            assertEquals(7, h.convRepo.countConversationNodes(h.convC))
        } finally {
            h.close()
        }
    }

    @Test fun conflictingAdmissionAndUnpairPreventPendingExecution() = runBlocking {
        val h = createHarness(initialForeground = false, startCoordinator = false)
        val store = CrossDeviceRoundtripReplyStore
        store.resetForTest()
        try {
            val repo = h.macRepo
            val ledger = h.convStore.collab
            suspend fun receive(key: String): Boolean {
                val input = ConversationHandoffItem(id = "packet-$key", roundtripId = key, autoReturn = true,
                    sourceConversationId = "remote", sourceDeviceId = "iphone-18-pro", targetDeviceId = "xiaomi-15",
                    summary = "任务", createdAtMs = System.currentTimeMillis(), expiresAtMs = 9999999999999)
                h.currentHandoffsJson.set(MacGatewayWireJson.encodeToString(listOf(input)))
                repo.refreshLatestHandoffs()
                return h.coordinator.continueHandoffInConversation(h.convC, repo.crossDeviceHandoffs.value.single { it.item.id == input.id })
            }
            val sql = h.db.openHelper.writableDatabase
            sql.execSQL("""CREATE TRIGGER fail_admission BEFORE INSERT ON collab_event_receipt
                BEGIN SELECT RAISE(ABORT, 'interrupted'); END""")
            assertTrue(runCatching { receive("blocked") }.isFailure)
            assertTrue(store.pendingReplies(context).isEmpty())
            sql.execSQL("DROP TRIGGER fail_admission")
            assertTrue(receive("blocked"))
            val pending = store.get(context, "blocked")!!
            val alias = ledger.dao.alias("cloud", "roundtrip_id", "blocked")!!
            ledger.dao.update(alias.copy(conflict_flag = true))
            suspend fun attempt(record: PendingRoundtripReply) = h.coordinator.admitRoundtrip(record) {
                if (store.tryBeginReplying(context, record.roundtripId, expected = record) == null) false
                else {
                    repo.receipts.record(CrossDeviceReceipts.Event.EXECUTE_START)
                    true
                }
            }
            assertFalse(attempt(pending))
            assertTrue(receive("stable"))
            val valid = store.get(context, "stable")!!
            assertFalse(h.coordinator.admitRoundtrip(valid.copy(pairingDeviceId = "old")) { true })
            assertFalse(h.coordinator.admitRoundtrip(valid.copy(endpointRole = "mac")) { true })
            assertFalse(h.coordinator.admitRoundtrip(valid.copy(anchorMessageId = Uuid.random().toString())) { true })
            assertEquals(0L, repo.receipts.diagnostics()["execute_start"])
            assertTrue(attempt(valid))
            assertFalse(attempt(valid))
            assertEquals(1L, repo.receipts.diagnostics()["execute_start"])
            assertTrue(receive("retire"))
            val retired = store.get(context, "retire")!!
            h.server.createContext("/v1/unpair") { it.respond("{}") }
            assertTrue(repo.unpair(h.generation))
            assertTrue(store.pendingReplies(context).isEmpty())
            assertFalse(attempt(retired))
            assertEquals(1L, repo.receipts.diagnostics()["execute_start"])
        } finally {
            store.resetForTest()
            h.close()
        }
    }

}
