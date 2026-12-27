package app.amber.feature.macgateway

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.settings.secret.SecretStore
import app.amber.core.utils.base64Decode
import app.amber.feature.todo.PersonalTodoStore
import app.amber.feature.ui.pages.chat.buildConversationHandoffRequest
import app.amber.feature.voice.VoiceDecisionMatch
import app.amber.feature.voice.VoiceInteractiveDecisionMatcher
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CrossDeviceWave2WireAndSyncTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun wave2WireContractEndpointsRoundTripWithLockedFields() = runBlocking {
        val captured = CopyOnWriteArrayList<Triple<String, String, String>>()
        val authHeaders = CopyOnWriteArrayList<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val pathWithQuery = exchange.requestURI.rawPath +
                (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            val reqBody = exchange.requestBody.bufferedReader().readText()
            captured += Triple(exchange.requestMethod, pathWithQuery, reqBody)
            authHeaders += exchange.requestHeaders.getFirst("Authorization")

            val (status, respBody) = when {
                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/approvals/pending" ->
                    200 to """{"items":[{"id":"apr-1","kind":"tool_approval","sessionId":"sess-1","workItemId":"wi-1","toolCallId":"tc-1","toolName":"shell_exec","detail":"运行测试脚本","highRisk":false,"riskLevel":"L1","requiresLocalApproval":false,"sourceDeviceId":"mac-1","sourcePlatform":"macos","createdAtMs":1000,"expiresAtMs":9999999999999},{"id":"apr-2","kind":"ask_user","toolCallId":"tc-2","toolName":"ask_user","detail":"选择分支","highRisk":false,"riskLevel":"L1","requiresLocalApproval":false,"sourcePlatform":"cloud","question":"要合并到哪个分支？","options":["main","dev"],"createdAtMs":2000}],"serverTimeMs":3000}"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/approvals/apr-1/resolve" ->
                    200 to """{"resolved":true,"id":"apr-1","status":"approved"}"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/approvals/apr-2/resolve" ->
                    200 to """{"resolved":true,"id":"apr-2","status":"answered"}"""

                exchange.requestMethod == "PUT" && exchange.requestURI.rawPath == "/v2/device-context/snapshot" ->
                    200 to """{"status":"active","notificationBatchSupported":true,"platform":"android","foregroundState":"active","batteryPercent":82,"charging":true,"networkType":"wifi","lastActiveAtMs":4000,"ttlSeconds":43200}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/device-context/snapshot" ->
                    200 to """{"status":"active","deviceId":"android-1","platform":"android","capturedAtEpochMs":4000,"expiresAtEpochMs":64000,"domains":["calendarUpcoming"],"foregroundState":"active","batteryPercent":82,"charging":true,"networkType":"wifi","lastActiveAtMs":4000}"""

                exchange.requestMethod == "DELETE" && exchange.requestURI.rawPath == "/v2/device-context/snapshot" ->
                    200 to """{"deleted":true}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/todos" ->
                    200 to """{"items":[{"id":"t-1","title":"整理周报","notes":"附指标","status":"open","dueAtMs":9000,"priority":3,"sourceDeviceId":"ios-1","updatedAtMs":5000}],"serverTimeMs":5100}"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/todos/batch" ->
                    200 to """{"items":[{"id":"t-2","title":"买咖啡","status":"done","updatedAtMs":5200}],"mergedCount":1,"serverTimeMs":5300}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/rules" ->
                    200 to """{"rules":[{"id":"r-1","title":"简洁回复","instruction":"回答尽量精炼","status":"active"}]}"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/handoff" ->
                    201 to """{"id":"ho-1","conversationId":"conv-1","host":"cloud","title":"架构讨论","summary":"讨论 Wave 2 线协议","recentMessages":[{"role":"user","text":"继续"}],"sourceDeviceId":"android-1","sourceDeviceName":"Xiaomi 17","sourcePlatform":"android","createdAtMs":6000,"expiresAtMs":906000}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/handoff/latest" ->
                    200 to """{"items":[{"id":"ho-2","conversationId":"conv-2","host":"mac","title":"代码排查","summary":"在 Mac 上查完日志","recentMessages":[{"role":"assistant","text":"已定位根因"}],"sourceDeviceId":"mac-1","sourceDeviceName":"Mac Studio","sourcePlatform":"macos","createdAtMs":6100,"expiresAtMs":906100}],"serverTimeMs":6200}"""

                exchange.requestMethod == "DELETE" && exchange.requestURI.rawPath == "/v2/handoff/ho-2" ->
                    200 to """{"deleted":true,"id":"ho-2"}"""

                else -> 404 to """{"error":"not_found"}"""
            }
            val bytes = respBody.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused",
                token = "tok-w2",
                scheme = "http",
                endpointRole = GatewayEndpointRole.CLOUD,
            )

            // #3 Approvals
            val pending = client.getPendingApprovals()
            assertEquals(2, pending.items.size)
            assertEquals("apr-1", pending.items[0].id)
            assertTrue(pending.items[1].isAskUser)
            assertEquals(listOf("main", "dev"), pending.items[1].options)

            val resolved1 = client.resolvePendingApproval(
                "apr-1",
                ApprovalResolveRequest(decision = "approve", actorDeviceId = "android-1"),
            )
            assertTrue(resolved1.resolved)
            assertEquals("approved", resolved1.status)

            val resolved2 = client.resolvePendingApproval(
                "apr-2",
                ApprovalResolveRequest(decision = "answer", answer = "main", actorDeviceId = "android-1"),
            )
            assertEquals("answered", resolved2.status)

            // #4 DeviceContextSnapshot
            val putCtx = client.putDeviceContextSnapshot(
                DeviceContextSnapshotUpload(
                    capturedAtEpochMs = 4000L,
                    foregroundState = "active",
                    batteryPercent = 82,
                    charging = true,
                    networkType = "wifi",
                    lastActiveAtMs = 4000L,
                    activeSummary = "正在使用 Amber",
                ),
            )
            assertEquals("active", putCtx.foregroundState)
            assertTrue(putCtx.notificationBatchSupported)
            val item = NotificationInsightFilter.filter(
                "app.amber.agent", "com.example.calendar", "raw-private-key", 4000, "项目评审改期", "今天 15 点改至 14 点，请确认",
            )!!
            client.putDeviceContextSnapshot(DeviceContextSnapshotUpload(4001L, notificationBatch = listOf(item)))
            client.putDeviceContextSnapshot(DeviceContextSnapshotUpload(4002L, notificationBatch = emptyList()))
            val getCtx = client.getDeviceContextSnapshot()
            assertFalse(getCtx.notificationBatchSupported)
            assertEquals("android-1", getCtx.deviceId)
            assertEquals(64_000L, getCtx.expiresAtEpochMs)
            client.deleteDeviceContextSnapshot()

            // #5 Todos & Rules
            val todos = client.getTodos(sinceMs = 100L)
            assertEquals(1, todos.items.size)
            assertEquals(3, todos.items[0].priority)
            val batch = client.postTodosBatch(
                TodoSyncBatchRequest(
                    items = listOf(SyncTodoItem(id = "t-2", title = "买咖啡", status = "done", priority = 3, updatedAtMs = 5200L)),
                ),
            )
            assertEquals(1, batch.mergedCount)
            val rules = client.getRules()
            assertEquals(1, rules.rules.size)

            // #7 Handoff
            val createdHandoff = client.createHandoff(
                ConversationHandoffCreateRequest(
                    conversationId = "conv-1",
                    host = "cloud",
                    title = "架构讨论",
                    summary = "讨论 Wave 2 线协议",
                    recentMessages = listOf(HandoffMessageSnippet("user", "继续")),
                ),
            )
            assertEquals("ho-1", createdHandoff.id)
            val latest = client.listLatestHandoffs(sinceMs = 5000L)
            assertEquals(1, latest.items.size)
            assertEquals("Mac Studio", latest.items[0].sourceLabel())
            val deleted = client.deleteHandoff("ho-2")
            assertTrue(deleted.deleted)

            // Verify Authorization header & exact wire fields sent
            assertTrue(authHeaders.all { it == "Bearer tok-w2" })
            val resolveBody = json.parseToJsonElement(captured.first { it.second == "/v2/approvals/apr-1/resolve" }.third).jsonObject
            assertEquals("approve", resolveBody["decision"]?.jsonPrimitive?.content)
            assertEquals("android", resolveBody["actorPlatform"]?.jsonPrimitive?.content)

            val ctxBody = json.parseToJsonElement(captured.first { it.first == "PUT" && it.second == "/v2/device-context/snapshot" }.third).jsonObject
            assertEquals("android", ctxBody["platform"]?.jsonPrimitive?.content)
            assertEquals("active", ctxBody["foregroundState"]?.jsonPrimitive?.content)
            assertEquals(82, ctxBody["batteryPercent"]?.jsonPrimitive?.int)
            assertEquals(true, ctxBody["charging"]?.jsonPrimitive?.boolean)
            assertEquals("wifi", ctxBody["networkType"]?.jsonPrimitive?.content)
            assertEquals(4000L, ctxBody["lastActiveAtMs"]?.jsonPrimitive?.long)
            assertNotNull(ctxBody["capturedAtEpochMs"])
            assertNull(ctxBody["domains"])
            assertFalse("notificationBatch" in ctxBody)
            val snapshots = captured.filter { it.first == "PUT" && it.second == "/v2/device-context/snapshot" }
            assertEquals(3, snapshots.size)
            val extended = json.parseToJsonElement(snapshots[1].third).jsonObject
            assertEquals(ctxBody.keys.minus(setOf("batteryPercent", "charging", "lastActiveAtMs", "activeSummary")) + "notificationBatch", extended.keys)
            val entry = extended.getValue("notificationBatch").jsonArray.single().jsonObject
            assertEquals(setOf("id", "packageName", "postedAtMs", "title", "text"), entry.keys)
            assertEquals("项目评审改期", entry.getValue("title").jsonPrimitive.content)
            assertFalse("raw-private-key" in snapshots[1].third)
            assertTrue(json.parseToJsonElement(snapshots[2].third).jsonObject.getValue("notificationBatch").jsonArray.isEmpty())
            val todoBody = json.parseToJsonElement(captured.first { it.second == "/v2/todos/batch" }.third)
                .jsonObject["items"]!!.jsonArray.single().jsonObject
            assertFalse(todoBody["priority"]!!.jsonPrimitive.isString)

            assertTrue(captured.any { it.first == "GET" && it.second == "/v2/todos?since=100" })
            assertTrue(captured.any { it.first == "GET" && it.second == "/v2/handoff/latest?since=5000" })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun snapshotErrorExposesRetryDelayButNeverEchoesTheRejectedPayload() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val body = """{"error":"private-notification-body"}""".toByteArray()
            exchange.responseHeaders.add("Retry-After", "125")
            exchange.sendResponseHeaders(429, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "unused", "test", "http")
            try {
                client.putDeviceContextSnapshot(DeviceContextSnapshotUpload(5000, notificationBatch = emptyList()))
                fail("Expected a rate limit")
            } catch (error: MacGatewayException.Server) {
                assertEquals(429, error.statusCode)
                assertEquals(125_000L, error.retryAfterMs)
                assertFalse(error.toString().contains("private-notification-body"))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun deviceContextReporterThrottlesUploadsTransitionsAndDegradesOn404And403() = runBlocking {
        val clock = AtomicLong(100_000L)
        var fg = true
        val uploads = CopyOnWriteArrayList<DeviceContextSnapshotUpload>()
        val unauthorizedCount = AtomicInteger(0)
        val deletes = AtomicInteger(0)
        var nextError: Throwable? = null

        val reporter = DeviceContextSnapshotReporter(
            collector = object : DeviceContextPresenceCollector {
                override fun sample(isForeground: Boolean) = DeviceContextPresenceSample(
                    foregroundState = if (isForeground) "active" else "background",
                    batteryPercent = 76,
                    charging = false,
                    networkType = "wifi",
                    activeSummary = if (isForeground) "正在使用 Amber" else "Amber 在后台待命",
                )
            },
            prefStore = InMemoryDeviceContextPreferenceStore(initialEnabled = true),
            transportProvider = {
                object : DeviceContextTransport {
                    override suspend fun putDeviceContextSnapshot(request: DeviceContextSnapshotUpload): DeviceContextSnapshotResponse {
                        nextError?.let { throw it }
                        uploads += request
                        return DeviceContextSnapshotResponse(status = "active")
                    }

                    override suspend fun getDeviceContextSnapshot(): DeviceContextSnapshotResponse =
                        DeviceContextSnapshotResponse(status = "active")

                    override suspend fun deleteDeviceContextSnapshot() {
                        deletes.incrementAndGet()
                    }
                }
            },
            isForegroundProvider = { fg },
            onUnauthorized = { unauthorizedCount.incrementAndGet() },
            minIntervalMs = 60_000L,
            nowMs = { clock.get() },
            elapsedMs = { clock.get() },
        )

        // First report succeeds
        assertTrue(reporter.reportIfNeeded())
        assertEquals(1, uploads.size)
        assertEquals("active", uploads.last().foregroundState)

        // Within 60s without state change -> throttled
        clock.addAndGet(30_000L)
        assertFalse(reporter.reportIfNeeded())
        assertEquals(1, uploads.size)

        // Foreground -> background transition bypasses 60s throttle
        fg = false
        assertTrue(reporter.reportIfNeeded(stateTransition = true))
        assertEquals(2, uploads.size)
        assertEquals("background", uploads.last().foregroundState)

        // After >= 60s -> periodic upload fires
        clock.addAndGet(60_000L)
        assertTrue(reporter.reportIfNeeded())
        assertEquals(3, uploads.size)

        // Toggle off prevents further uploads
        reporter.setEnabled(false)
        clock.addAndGet(120_000L)
        assertFalse(reporter.reportIfNeeded(force = true))
        assertEquals(3, uploads.size)
        assertEquals(1, deletes.get())

        // Older server 403 unsupported degrades cleanly without revoking auth
        nextError = MacGatewayException.Forbidden("unsupported_platform")
        reporter.setEnabled(true)
        assertTrue(reporter.state.value.unsupported)
        assertEquals(0, unauthorizedCount.get())

        // Reset session & test 404 degradation
        reporter.resetConnectionSession()
        nextError = MacGatewayException.NotFound("not_found")
        assertFalse(reporter.reportIfNeeded(force = true))
        assertTrue(reporter.state.value.unsupported)
        assertEquals(0, unauthorizedCount.get())
    }

    @Test
    fun backgroundSnapshotFollowsInFlightForegroundSnapshot() = runBlocking {
        var foreground = true
        val uploads = mutableListOf<DeviceContextSnapshotUpload>()
        val foregroundStarted = CompletableDeferred<Unit>()
        val finishForeground = CompletableDeferred<Unit>()
        val transport = object : DeviceContextTransport {
            override suspend fun putDeviceContextSnapshot(request: DeviceContextSnapshotUpload): DeviceContextSnapshotResponse {
                uploads += request
                if (request.foregroundState == "active") {
                    foregroundStarted.complete(Unit)
                    finishForeground.await()
                }
                return DeviceContextSnapshotResponse(status = "active")
            }
            override suspend fun getDeviceContextSnapshot() = DeviceContextSnapshotResponse(status = "active")
            override suspend fun deleteDeviceContextSnapshot() = Unit
        }
        val reporter = DeviceContextSnapshotReporter(
            collector = object : DeviceContextPresenceCollector {
                override fun sample(isForeground: Boolean) = DeviceContextPresenceSample(
                    if (isForeground) "active" else "background", null, null, "wifi", "private conversation text",
                )
            },
            prefStore = InMemoryDeviceContextPreferenceStore(),
            transportProvider = { transport },
            isForegroundProvider = { foreground },
        )
        val first = async { reporter.reportIfNeeded() }
        foregroundStarted.await()
        foreground = false
        val transition = async(start = CoroutineStart.UNDISPATCHED) { reporter.reportIfNeeded(stateTransition = true) }
        finishForeground.complete(Unit)

        assertTrue(first.await())
        assertTrue(transition.await())
        assertEquals(listOf("active", "background"), uploads.map { it.foregroundState })
        assertTrue(uploads.all { it.activeSummary == null })
        assertEquals("background", reporter.state.value.lastSnapshot?.foregroundState)
    }

    @Test
    fun personalTodoSyncPerformsLwwMergeSoftDeletesAndZeroFeedbackLoop() = runBlocking {
        val clock = AtomicLong(1_000L)
        val todoStore = PersonalTodoStore(storageFile = null, clock = { clock.get() })
        val stateStore = InMemoryTodoSyncStateStore()
        val remoteById = linkedMapOf<String, SyncTodoItem>()
        val pushedBatches = CopyOnWriteArrayList<List<SyncTodoItem>>()
        val pullCursors = CopyOnWriteArrayList<Long>()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var simulate404 = false

        val transport = object : TodoSyncTransport {
            override suspend fun getTodos(sinceMs: Long): TodoSyncListResponse {
                if (simulate404) throw MacGatewayException.NotFound("not_found")
                pullCursors += sinceMs
                val changed = remoteById.values.filter { maxOf(it.updatedAtMs, it.deletedAtMs ?: 0L) > sinceMs }
                return TodoSyncListResponse(items = changed, serverTimeMs = clock.get() + 100_000L)
            }

            override suspend fun postTodosBatch(request: TodoSyncBatchRequest): TodoSyncBatchResponse {
                if (simulate404) throw MacGatewayException.NotFound("not_found")
                pushedBatches += request.items
                val merged = mutableListOf<SyncTodoItem>()
                for (incoming in request.items) {
                    val existing = remoteById[incoming.id]
                    val incomingTs = maxOf(incoming.updatedAtMs, incoming.deletedAtMs ?: 0L)
                    val existingTs = existing?.let { maxOf(it.updatedAtMs, it.deletedAtMs ?: 0L) } ?: -1L
                    val winner = if (incomingTs > existingTs ||
                        (incomingTs == existingTs && incoming.deletedAtMs != null && existing?.deletedAtMs == null)
                    ) incoming else existing!!
                    remoteById[winner.id] = winner
                    merged += winner
                }
                return TodoSyncBatchResponse(items = merged, mergedCount = merged.size, serverTimeMs = clock.get())
            }
        }

        try {
            val coordinator = PersonalTodoCloudSyncCoordinator(
                store = todoStore,
                stateStore = stateStore,
                scope = testScope,
                targetProvider = { TodoSyncTarget("gw-1", "android-1", transport) },
                debounceMs = 60_000L,
                nowMs = { clock.get() },
            )

            // 1. Seed a remote todo from iOS + create a local todo on Android
            remoteById["remote-ios-1"] = SyncTodoItem(
                id = "remote-ios-1",
                title = "回复设计评审",
                notes = "带截图",
                status = "open",
                dueAtMs = 99_000L,
                priority = 3,
                sourceDeviceId = "ios-1",
                updatedAtMs = 1_500L,
            )
            clock.set(2_000L)
            val localItem = todoStore.add(title = "准备 Android 发布说明", note = "含 Wave 2")

            val firstSync = coordinator.syncTodos()
            assertTrue(firstSync.synced)
            assertEquals(1, firstSync.pushedCount)
            assertNotNull(todoStore.findById("remote-ios-1"))
            assertEquals("回复设计评审", todoStore.findById("remote-ios-1")!!.title)
            assertNotNull(remoteById[localItem.id])

            // 2. Complete remote-ios-1 locally and ensure dueAtMs/priority metadata round-trips cleanly
            clock.set(1_400L)
            todoStore.setCompleted("remote-ios-1", true)
            val secondSync = coordinator.syncTodos()
            assertTrue(secondSync.synced)
            val pushedRemote = remoteById["remote-ios-1"]!!
            assertEquals("done", pushedRemote.status)
            assertEquals(99_000L, pushedRemote.dueAtMs)
            assertEquals(3, pushedRemote.priority)
            assertEquals(1_501L, pushedRemote.updatedAtMs)

            remoteById["remote-ios-1"] = pushedRemote.copy(status = "archived", updatedAtMs = 2_500L)
            assertTrue(coordinator.syncTodos().synced)
            val archived = todoStore.findById("remote-ios-1")!!
            assertTrue(archived.archived && !archived.isDoneBucket)
            clock.set(3_000L)
            todoStore.update(archived.id, note = "still archived")
            assertTrue(coordinator.syncTodos().synced)
            assertEquals("archived", remoteById[archived.id]!!.status)
            assertNull(remoteById[archived.id]!!.deletedAtMs)
            clock.set(3_500L)
            todoStore.update(archived.id, archived = false)
            assertTrue(coordinator.syncTodos().synced)
            assertEquals("open", remoteById[archived.id]!!.status)

            // 3. Delete localItem locally -> soft-delete tombstone pushes deletedAtMs to server
            clock.set(4_000L)
            todoStore.delete(localItem.id)
            val thirdSync = coordinator.syncTodos()
            assertTrue(thirdSync.synced)
            assertEquals(4_000L, remoteById[localItem.id]?.deletedAtMs)
            assertNull(todoStore.findById(localItem.id))

            // 4. Remote LWW newer edit wins over older local; remote soft-delete removes older local
            remoteById["remote-ios-1"] = remoteById["remote-ios-1"]!!.copy(
                title = "回复设计评审（已更新）",
                status = "open",
                updatedAtMs = 5_000L,
            )
            clock.set(5_100L)
            assertTrue(coordinator.syncTodos().synced)
            assertEquals("回复设计评审（已更新）", todoStore.findById("remote-ios-1")?.title)
            assertFalse(todoStore.findById("remote-ios-1")!!.completed)

            remoteById["remote-ios-1"] = remoteById["remote-ios-1"]!!.copy(
                updatedAtMs = 6_000L,
                deletedAtMs = 6_000L,
            )
            clock.set(6_100L)
            assertTrue(coordinator.syncTodos().synced)
            assertNull(todoStore.findById("remote-ios-1"))

            // 5. Older server 404 degrades silently without crashing or dropping local items
            clock.set(7_000L)
            val keptLocal = todoStore.add(title = "本地离线待办")
            simulate404 = true
            val degraded = coordinator.syncTodos()
            assertFalse(degraded.synced)
            assertFalse(degraded.supported)
            assertNotNull(todoStore.findById(keptLocal.id))
            assertTrue(pullCursors.all { it == 0L })
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun todoDeletionSurvivesStalePullAndRestartAfterPartialFailure() = runBlocking {
        val directory = Files.createTempDirectory("wave2-todo-deletion").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val file = File(directory, "todos.json")
            var store = PersonalTodoStore(file, clock = { 100L })
            val id = store.add("保留离线删除").id
            val stateStore = InMemoryTodoSyncStateStore()
            var remote: SyncTodoItem? = null
            var deleteDuringPull = true
            var failPull = false
            val transport = object : TodoSyncTransport {
                override suspend fun getTodos(sinceMs: Long): TodoSyncListResponse {
                    if (failPull) throw IOException("network interrupted")
                    val beforeDelete = listOfNotNull(remote)
                    if (deleteDuringPull) {
                        deleteDuringPull = false
                        store.delete(id)
                    }
                    return TodoSyncListResponse(items = beforeDelete, serverTimeMs = 10_000)
                }
                override suspend fun postTodosBatch(request: TodoSyncBatchRequest): TodoSyncBatchResponse {
                    remote = request.items.single()
                    return TodoSyncBatchResponse(items = listOfNotNull(remote), mergedCount = 1)
                }
            }
            fun coordinator() = PersonalTodoCloudSyncCoordinator(
                store = store, stateStore = stateStore, scope = scope,
                targetProvider = { TodoSyncTarget("test-gateway", "android-1", transport) },
                debounceMs = 60_000L,
            )
            val initial = coordinator()
            assertTrue(initial.syncTodos().synced)
            assertNull(store.findById(id))
            assertTrue(id in store.state.value.pendingSyncDeletions)
            failPull = true
            assertFalse(initial.syncTodos().synced)
            assertTrue(id in store.state.value.pendingSyncDeletions)

            store = PersonalTodoStore(file)
            assertTrue(id in store.state.value.pendingSyncDeletions)
            failPull = false
            assertTrue(coordinator().syncTodos().synced)
            assertEquals(100L, remote?.deletedAtMs)
            assertNull(store.findById(id))
            assertTrue(store.state.value.pendingSyncDeletions.isEmpty())
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun voiceCrossDeviceApprovalEnforcesLocalOnlyAndHighRiskBoundaries() {
        val l1Approval = PendingApprovalItem(
            id = "a-l1",
            kind = "tool_approval",
            toolName = "calendar_read",
            detail = "读取本周日程",
            highRisk = false,
            riskLevel = "L1",
            requiresLocalApproval = false,
            sourcePlatform = "macos",
        )
        val l2HighRisk = PendingApprovalItem(
            id = "a-l2",
            kind = "tool_approval",
            toolName = "ssh_exec",
            detail = "重启测试容器",
            highRisk = true,
            riskLevel = "L2",
            requiresLocalApproval = false,
            sourcePlatform = "cloud",
        )
        val l3LocalOnly = PendingApprovalItem(
            id = "a-l3",
            kind = "tool_approval",
            toolName = "shell_exec",
            detail = "修改系统配置",
            highRisk = true,
            riskLevel = "L3",
            requiresLocalApproval = true,
            sourcePlatform = "macos",
        )
        val askUser = PendingApprovalItem(
            id = "a-ask",
            kind = "ask_user",
            toolName = "ask_user",
            riskLevel = "L1",
            question = "要发到哪个群？",
            options = listOf("产品群", "研发群"),
            sourcePlatform = "cloud",
        )

        // L1 approves in one turn
        assertTrue(VoiceInteractiveDecisionMatcher.matchCrossDevice("同意", l1Approval) is VoiceDecisionMatch.Approve)
        // A server-declared high-risk approval requires a foreground biometric check.
        assertTrue(VoiceInteractiveDecisionMatcher.matchCrossDevice("同意", l2HighRisk) is VoiceDecisionMatch.RequireExplicitConfirm)
        assertTrue(
            VoiceInteractiveDecisionMatcher.matchCrossDevice("确认执行", l2HighRisk, setOf(l2HighRisk.id))
                is VoiceDecisionMatch.RequireExplicitConfirm,
        )
        val voiceClassifiedHighRisk = l2HighRisk.copy(highRisk = false)
        assertTrue(VoiceInteractiveDecisionMatcher.matchCrossDevice("确认执行", voiceClassifiedHighRisk) is VoiceDecisionMatch.RequireExplicitConfirm)
        assertTrue(
            VoiceInteractiveDecisionMatcher.matchCrossDevice("确认执行", voiceClassifiedHighRisk, setOf(voiceClassifiedHighRisk.id))
                is VoiceDecisionMatch.Approve,
        )
        // L3 / requiresLocalApproval NEVER approves by voice even after prompt, only denies
        assertTrue(
            VoiceInteractiveDecisionMatcher.matchCrossDevice("确认执行", l3LocalOnly, setOf(l3LocalOnly.id))
                is VoiceDecisionMatch.RequireExplicitConfirm,
        )
        assertTrue(VoiceInteractiveDecisionMatcher.matchCrossDevice("取消", l3LocalOnly) is VoiceDecisionMatch.Deny)

        // ask_user selects option and extracts plain answer text
        val answered = VoiceInteractiveDecisionMatcher.matchCrossDevice("选第二个", askUser)
        assertTrue(answered is VoiceDecisionMatch.AnswerAskUser)
        val plain = VoiceInteractiveDecisionMatcher.extractPlainAnswerText((answered as VoiceDecisionMatch.AnswerAskUser).answerJson)
        assertEquals("研发群", plain)
    }

    @Test
    fun repositoryAggregatesApprovalsHandoffsGuardsL3AndRunsUnifiedSync() = runBlocking {
        val tempDir = Files.createTempDirectory("wave2-repo-test").toFile()
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val resolvedIds = CopyOnWriteArrayList<String>()
        val deletedHandoffIds = CopyOnWriteArrayList<String>()
        val cloudApprovalChanged = AtomicBoolean()
        val macRevoked = AtomicBoolean()
        val rulesStatus = AtomicInteger(200)

        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath
            val mac = exchange.requestHeaders.getFirst("Authorization") == "Bearer tok-mac"
            val (status, body) = when {
                mac && exchange.requestMethod == "GET" && path == "/v2/approvals/pending" -> {
                    if (macRevoked.get()) 401 to """{"error":"unauthorized"}"""
                    else 200 to """{"items":[{"id":"apr-ok","kind":"tool_approval","toolCallId":"tc-mac","toolName":"read_file","detail":"Mac 读取","highRisk":false,"riskLevel":"L1","requiresLocalApproval":false,"createdAtMs":1000}],"serverTimeMs":5000}"""
                }

                exchange.requestMethod == "GET" && path == "/v2/approvals/pending" ->
                    200 to """{"items":[{"id":"apr-ok","kind":"tool_approval","toolCallId":"tc-1","toolName":"read_file","detail":"读取报告","highRisk":${cloudApprovalChanged.get()},"riskLevel":"L1","requiresLocalApproval":false,"sourcePlatform":"macos","createdAtMs":1000,"expiresAtMs":9999999999999},{"id":"apr-l3","kind":"tool_approval","toolCallId":"tc-2","toolName":"shell_exec","detail":"高危系统写入","highRisk":true,"riskLevel":"L3","requiresLocalApproval":true,"sourcePlatform":"macos","createdAtMs":2000,"expiresAtMs":9999999999999},{"id":"apr-expired","kind":"tool_approval","toolCallId":"tc-3","toolName":"read_file","detail":"已过期","createdAtMs":500,"expiresAtMs":100}],"serverTimeMs":5000}"""

                exchange.requestMethod == "POST" && path == "/v2/approvals/apr-ok/resolve" -> {
                    resolvedIds += if (mac) "mac:apr-ok" else "cloud:apr-ok"
                    if (mac) 404 to """{"error":"approval_not_found"}"""
                    else 200 to """{"resolved":true,"id":"apr-ok","status":"approved"}"""
                }

                mac && exchange.requestMethod == "GET" && path == "/v2/handoff/latest" ->
                    200 to """{"items":[],"serverTimeMs":5000}"""

                exchange.requestMethod == "GET" && path == "/v2/handoff/latest" ->
                    200 to """{"items":[{"id":"ho-self","host":"local","summary":"本机发起","sourceDeviceId":"dev-android","sourcePlatform":"android","createdAtMs":1000,"expiresAtMs":5500},{"id":"ho-mac","host":"cloud","title":"继续写文档","summary":"刚写完第一章","sourceDeviceId":"dev-mac","sourceDeviceName":"Mac Studio","sourcePlatform":"macos","createdAtMs":2000,"expiresAtMs":5500},{"id":"ho-expired","host":"cloud","summary":"已过期","sourceDeviceId":"dev-ios","createdAtMs":2000,"expiresAtMs":4999}],"serverTimeMs":5000}"""

                exchange.requestMethod == "DELETE" && path == "/v2/handoff/ho-mac" -> {
                    deletedHandoffIds += if (mac) "mac:ho-mac" else "cloud:ho-mac"
                    503 to """{"error":"temporarily_unavailable"}"""
                }

                exchange.requestMethod == "GET" && path == "/v2/todos" ->
                    200 to """{"items":[{"id":"t-sync-1","title":"云端待办","status":"open","updatedAtMs":4000}],"serverTimeMs":5000}"""

                exchange.requestMethod == "POST" && path == "/v2/todos/batch" ->
                    200 to """{"items":[],"mergedCount":0,"serverTimeMs":5000}"""

                exchange.requestMethod == "GET" && path == "/v2/rules" ->
                    if (rulesStatus.get() != 200) rulesStatus.get() to """{"error":"rules_unavailable"}"""
                    else 200 to """{"rules":[{"id":"r-1","title":"规则1","instruction":"指令","status":"active"},{"id":"r-2","title":"规则2","instruction":"待审核","status":"proposed"}]}"""

                else -> 404 to """{"error":"not_found"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = ioScope,
                produceFile = { File(tempDir, "mac_gateway.preferences_pb") },
            )
            val connection = MacGatewayConnection(
                gatewayId = "gw-cloud",
                name = "Cloud",
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "fp",
                deviceId = "dev-android",
                role = GatewayEndpointRole.CLOUD,
            )
            val secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher())
            GatewayTokenVault(secretStore).write("gw-cloud", "tok-cloud")
            GatewayTokenVault(secretStore).write("gw-mac", "tok-mac")
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey("connection")] =
                    MacGatewayJson.encodeToString(MacGatewayConnection.serializer(), connection)
                prefs[stringPreferencesKey("mac_connection")] = MacGatewayJson.encodeToString(
                    MacGatewayConnection.serializer(),
                    connection.copy(gatewayId = "gw-mac", deviceId = "dev-android-mac", name = "Mac", role = GatewayEndpointRole.MAC),
                )
            }
            val todoStore = PersonalTodoStore(storageFile = null)
            val localClock = AtomicLong(50_000L)
            fun repository() = MacGatewayRepository(
                context = ContextWrapper(null),
                appScope = ioScope,
                secretStore = secretStore,
                dataStore = dataStore,
                foregroundFlow = MutableStateFlow(false),
                clientFactory = { conn, tok ->
                    MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, tok, scheme = "http", endpointRole = conn.role)
                },
                nowMs = { localClock.get() },
                personalTodoStore = todoStore,
                todoSyncStateStore = InMemoryTodoSyncStateStore(),
                deviceContextPrefStore = InMemoryDeviceContextPreferenceStore(),
            )
            val repo = repository()
            repo.awaitReady()

            // #3 Approvals: expired filtered, L3 approve blocked locally, L1 approve succeeds & clears card
            val approvals = repo.refreshAllPendingApprovals()
            assertEquals(3, approvals.size)
            assertFalse(approvals.any { it.item.id == "apr-expired" })

            val l3Entry = approvals.first { it.item.id == "apr-l3" }
            try {
                repo.resolveCrossDeviceApproval(l3Entry, CrossDeviceWave2Contract.DECISION_APPROVE)
                fail("Expected Forbidden when approving local-only L3 approval remotely")
            } catch (expected: MacGatewayException.Forbidden) {
                assertTrue(expected.requiresLocalApproval)
            }

            val l1Entry = approvals.first { it.item.id == "apr-ok" && it.slotRole == GatewayEndpointRole.CLOUD }
            val macEntry = approvals.first { it.item.id == "apr-ok" && it.slotRole == GatewayEndpointRole.MAC }
            try {
                repo.resolveCrossDeviceApproval(macEntry, CrossDeviceWave2Contract.DECISION_APPROVE)
                fail("Missing Mac approval must not retry on Cloud")
            } catch (_: MacGatewayException.NotFound) {
                assertEquals(listOf("mac:apr-ok"), resolvedIds)
                assertTrue(l1Entry in repo.crossDeviceApprovals.value)
            }
            macRevoked.set(true)
            repo.refreshAllPendingApprovals()
            assertNull(repo.slot(GatewayEndpointRole.MAC).state.value.connection)
            assertNotNull(repo.state.value.connection)
            cloudApprovalChanged.set(true)
            repo.refreshPendingApprovals()
            try {
                repo.resolveCrossDeviceApproval(l1Entry, CrossDeviceWave2Contract.DECISION_APPROVE)
                fail("A risk change must invalidate the earlier approval")
            } catch (_: MacGatewayException.Conflict) {
                assertEquals(listOf("mac:apr-ok"), resolvedIds)
            }
            cloudApprovalChanged.set(false)
            repo.refreshPendingApprovals()
            val resolveResult = repo.resolveCrossDeviceApproval(l1Entry, CrossDeviceWave2Contract.DECISION_APPROVE)
            assertTrue(resolveResult.resolved)
            assertEquals(listOf("mac:apr-ok", "cloud:apr-ok"), resolvedIds)
            assertFalse(repo.crossDeviceApprovals.value.any { it.item.id == "apr-ok" })

            // #7 Handoff: self-originated filtered, remote item visible, dismiss removes & calls DELETE
            val handoffs = repo.refreshAllLatestHandoffs()
            assertEquals(1, handoffs.size)
            assertEquals("ho-mac", handoffs[0].item.id)
            assertEquals("Mac Studio", handoffs[0].item.sourceLabel())
            assertTrue(repo.dismissHandoff(handoffs[0]))
            assertEquals(listOf("cloud:ho-mac"), deletedHandoffIds)
            assertTrue(repo.crossDeviceHandoffs.value.isEmpty())
            assertTrue(repository().refreshAllLatestHandoffs().isEmpty())

            // #5 Unified sync pulls todos + rules and updates human-readable summary
            val summary = repo.syncAllCrossDeviceData()
            assertFalse(summary.syncing)
            assertEquals(true, summary.todoSynced)
            assertEquals(true, summary.rulesSynced)
            assertEquals(2, summary.rulesCount)
            assertEquals(1, summary.activeRulesCount)
            assertNotNull(todoStore.findById("t-sync-1"))
            localClock.addAndGet(60_000)
            rulesStatus.set(503)
            val partial = repo.syncAllCrossDeviceData()
            assertEquals(true, partial.todoSynced)
            assertEquals(false, partial.rulesSynced)
            assertTrue(partial.lastError.orEmpty().contains("规则"))
            assertEquals(summary.lastSyncAtMs, partial.lastSyncAtMs)
            rulesStatus.set(404)
            val olderServer = repo.syncAllCrossDeviceData()
            assertFalse(olderServer.rulesSupported)
            assertNull(olderServer.lastError)
        } finally {
            ioScope.cancel()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun handoffBuilderCapsSnippetsAndMapsHostRole() {
        val convId = Uuid.random()
        val nodes = (1..10).map { idx ->
            MessageNode(
                id = Uuid.random(),
                messages = listOf(
                    UIMessage(
                        id = Uuid.random(),
                        role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("消息 #$idx " + "x".repeat(500))),
                    ),
                ),
                selectIndex = 0,
            )
        }
        val conversation = Conversation(
            id = convId,
            assistantId = Uuid.random(),
            title = "Wave 2 联调",
            messageNodes = nodes,
        )
        val req = buildConversationHandoffRequest(conversation, GatewayEndpointRole.CLOUD)
        assertEquals(convId.toString(), req.conversationId)
        assertEquals("cloud", req.host)
        assertEquals("Wave 2 联调", req.title)
        assertEquals(CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPETS, req.recentMessages?.size)
        assertTrue(req.recentMessages!!.all { it.text.length <= CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPET_CHARS })
        assertTrue(req.summary.length <= CrossDeviceWave2Contract.MAX_HANDOFF_SUMMARY_CHARS)
    }

    private class InMemorySecretBackend : app.amber.core.settings.secret.SecretStoreBackend {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private class NoopSecretCipher : app.amber.core.settings.secret.SecretCipher {
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(stored: String): String = stored
    }
}
