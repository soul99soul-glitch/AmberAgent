package app.amber.feature.macgateway

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SecretStoreBackend
import app.amber.feature.ui.pages.chat.ChatTopRightDynamicSlotResolver
import app.amber.feature.ui.pages.chat.TopRightDynamicSlot
import app.amber.feature.ui.pages.chat.TopRightSlotInputs
import app.amber.feature.ui.pages.chat.TopRightSlotPriority
import app.amber.feature.ui.pages.setting.toApprovalFeedback
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.*
import org.junit.Test

class CrossDeviceTaskProgressTest {
    private val waiting = CrossDeviceTaskSnapshot(
        taskId = "c1", callId = "c1", conversationId = "chat", originDeviceId = "android",
        targetDeviceId = "mac", workItemId = "work:1", phase = "waiting_approval",
        statusLine = "Mac 正在等你确认", startedAtMs = 1_000, serverTimeMs = 193_000,
        approvalId = "a1", revision = 8,
    )
    private val item = PendingApprovalItem(
        id = "a1", sourceDeviceId = "mac", originDeviceId = "android", originConversationId = "chat",
        callId = "c1", workItemId = "work:1", toolCallId = "tool-1", requiresLocalApproval = true,
    )
    private val entry = CrossDeviceApprovalEntry(GatewayEndpointRole.CLOUD, "Cloud", item, 1)
    private val task = requireNotNull(waiting.mergeTask(null, "android", 10_000))

    @Test
    fun parsesBothIdsAndProjectsOnlyRealStepsInOrder() {
        val wire = """{"items":[{"taskId":"rt","callId":null,"roundtripId":"rt","phase":"running",
          "status":"pending","conversationId":"chat","originDeviceId":"android","targetDeviceId":"mac",
          "revision":6,"statusLine":"正在整理目录","steps":[
          {"stepId":"s1","title":"查看目录","status":"done"},
          {"stepId":"s2","title":"整理文件","status":"running"},
          {"stepId":"s1","title":"重复","status":"done"}]}],"serverTimeMs":100}"""
        val response = MacGatewayJson.decodeFromString<ActiveCrossDeviceTasks>(wire)
        assertEquals(100L, response.serverTimeMs)
        val rt = response.items.single().mergeTask(null, "android", 90)!!
        assertEquals("rt", rt.id)
        assertEquals("正在整理目录", rt.line)
        assertEquals(listOf("查看目录", "整理文件"), rt.snapshot.steps!!.map { it.title })
        assertEquals(listOf("done", "running"), rt.snapshot.steps.map { it.status })
        assertTrue(task.snapshot.steps.isNullOrEmpty())
        assertEquals("c1", task.id)
        assertEquals("pending", task.snapshot.status)
    }

    @Test
    fun rejectsStaleConflictingAndForeignFramesAndFreezesUntilReceipt() {
        for (bad in listOf(
            waiting.copy(revision = 7), waiting.copy(phase = "running"), waiting.copy(taskId = "other"),
            waiting.copy(approvalId = "other"), waiting.copy(targetDeviceId = "other"),
            waiting.copy(originDeviceId = "other"), waiting.copy(conversationId = "other"),
            waiting.copy(callId = null, roundtripId = "c1"),
        )) assertNull(bad.mergeTask(task, "android", 12_000))
        val returning = waiting.copy(phase = "completed", approvalId = null, revision = 9, durationMs = 230_000)
            .mergeTask(task, "android", 13_000)!!
        assertFalse(returning.settled)
        assertEquals("正在带回结果", returning.line)
        assertEquals("▸ 03:50", returning.elapsedLabel(1_000_000))
        assertNull(waiting.copy(revision = 10).mergeTask(returning, "android", 13_000))
        val settled = returning.snapshot.copy(status = "completed", revision = 10).mergeTask(returning, "android", 14_000)!!
        assertTrue(settled.settled)
        assertNull(waiting.copy(revision = 11).mergeTask(settled, "android", 14_000))
        assertTrue(listOf(settled).tasksForChat("chat").isEmpty())
    }

    @Test
    fun timerUsesServerOffsetAndDoesNotRebaseOnReplayedSamples() {
        assertEquals("◷ 03:12", task.elapsedLabel(10_000))
        assertEquals("◷ 03:13", task.elapsedLabel(11_000))
        assertEquals("◷ 1:00:00", task.elapsedLabel(3_418_000))
        assertEquals("◷ 00:00", task.elapsedLabel(-200_000))
        val replay = waiting.copy(serverTimeMs = 140_000).mergeTask(task, "android", 20_000)!!
        assertEquals("◷ 03:22", replay.elapsedLabel(20_000))
        assertEquals("等待接手", waiting.copy(phase = "queued").mergeTask(null, "android", 1)!!.elapsedLabel(100_000))
    }

    @Test
    fun statusAndStepTitlesDropWholeDiagnosticLinesAndSecrets() {
        for (text in listOf("terminal_job_start 搜索词", "执行 mcp_files", "curl https://example.org", "密码\n下一行",
            "Bearer private", "query: 原始参数", """{"token":"secret"}""", "rm -rf /tmp/demo", "sk-test")) {
            val snapshot = waiting.copy(statusLine = text, steps = listOf(OrchestrationStepItem("s", text)))
            val safe = snapshot.mergeTask(null, "android", 1)!!
            assertEquals("正在等你确认", safe.line)
            assertEquals("步骤 1", safe.snapshot.steps!!.single().title)
        }
    }

    @Test
    fun approvalIsUniqueAndBoundToSourceOriginTaskAndChat() {
        assertEquals(entry, task.approval(listOf(entry)))
        assertNull(task.approval(listOf(entry, entry)))
        assertNull(task.approval(listOf(entry.copy(slotRole = GatewayEndpointRole.MAC))))
        for (foreign in listOf(
            item.copy(id = "a2"), item.copy(sourceDeviceId = "other"), item.copy(sourceDeviceId = null),
            item.copy(originDeviceId = "other"), item.copy(callId = "c2"), item.copy(roundtripId = "c1"),
            item.copy(originConversationId = "other"), item.copy(workItemId = "work:2"), item.copy(kind = "ask_user"),
        )) assertNull(task.approval(listOf(entry.copy(item = foreign))))
        assertFalse(entry.belongsInChat("chat", "android", listOf(task)))
        assertFalse(entry.belongsInChat("other", "android", emptyList()))
        assertFalse(entry.copy(item = PendingApprovalItem("other")).belongsInChat("chat", "android", emptyList()))
        val standalone = entry.copy(item = item.copy(callId = null))
        assertTrue(standalone.belongsInChat("CHAT", "android", emptyList()))
        assertFalse(standalone.copy(item = standalone.item.copy(originDeviceId = null))
            .belongsInChat("CHAT", "android", emptyList()))
        assertFalse(standalone.belongsInChat("chat", "third", emptyList()))
        assertTrue(entry.copy(item = item.copy(kind = "ask_user")).belongsInChat("chat", "android", listOf(task)))
    }

    @Test
    fun taskSelectionPrioritizesPendingAndKeepsSignalThroughApprovalAndResume() {
        val running = waiting.copy(taskId = "a", callId = "a", phase = "running", approvalId = null)
            .mergeTask(null, "android", 0)!!
        val tasks = listOf(running, task, task.copy(conversationId = "other"))
        assertEquals(listOf("c1", "a"), tasks.tasksForChat("chat").map { it.id })
        val approved = task.decided("approved")
        assertEquals("已批准，等待 Mac 继续", approved.line)
        assertNull(approved.approval(listOf(entry)))
        assertEquals("已拒绝，等待 Mac 响应", task.decided("rejected").line)
        assertTrue(task.decided("failed").waiting)
        val replay = waiting.mergeTask(approved, "android", 12_000)!!
        assertEquals(approved.decision, replay.decision)
        val resumed = waiting.copy(phase = "running", revision = 9, approvalId = null).mergeTask(replay, "android", 13_000)!!
        assertEquals("Mac 正在继续处理", resumed.line)
        val again = waiting.copy(revision = 10, approvalId = "a2").mergeTask(resumed, "android", 14_000)!!
        assertTrue(again.waiting)
        for (state in listOf(task, approved, resumed, again)) {
            val slot = ChatTopRightDynamicSlotResolver.resolve(TopRightSlotInputs(deviceTask = state)) as TopRightDynamicSlot.Active
            assertEquals(TopRightSlotPriority.L1_DEVICE_TASK, slot.priority)
            assertEquals("device-task:c1", slot.dismissKey)
            assertFalse(slot.dismissible)
        }
        val emergency = ChatTopRightDynamicSlotResolver.resolve(TopRightSlotInputs(
            deviceTask = task, hasActiveVirtualScreenOrControl = true,
        )) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L1_EMERGENCY_STOP, emergency.priority)
    }

    @Test
    fun retryableDirectMacVerificationIsNotReportedAsMandatoryLocalApproval() {
        for (code in listOf("foreground_required", "biometric_required", "native_app_required", "approval_actor_mismatch")) {
            val feedback = MacGatewayException.Forbidden(code, requiresLocalApproval = true).toApprovalFeedback()
            assertEquals("pending", feedback.cardStatus)
            assertFalse(feedback.message.contains("暂挂"))
        }
        assertTrue(MacGatewayException.Forbidden("local_approval_required", true).toApprovalFeedback().message.contains("原设备"))
    }

    @Test
    fun realClientRecoversActiveRoundtripAndAppliesSseApprovalWithoutCrossingTasks() = runBlocking {
        val requests = AtomicInteger()
        val lookups = AtomicInteger()
        val approval = MacGatewayJson.encodeToString(item)
        val call = MacGatewayWireJson.encodeToString(waiting)
        val rt = waiting.copy(taskId = "rt", callId = null, roundtripId = "rt", revision = 1,
            approvalId = null, phase = "queued", statusLine = null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            var status = 200
            val response = when (exchange.requestURI.path) {
                "/v1/pair" -> """{"deviceId":"android","token":"local","gatewayId":"cloud","gatewayName":"Cloud"}"""
                "/v1/status" -> """{"gateway":{"id":"cloud","name":"Cloud"},"device":{"id":"android","name":"Pixel"},"sessions":[]}"""
                "/v2/cross-device/tasks/active" -> """{"items":[$call,${MacGatewayJson.encodeToString(rt)}],"serverTimeMs":200000}"""
                "/v2/handoffs/rt/status" -> {
                    lookups.incrementAndGet()
                    MacGatewayJson.encodeToString(rt.copy(phase = "running", revision = 2, serverTimeMs = 200_001))
                }
                "/v2/devices/calls/c1" -> call
                "/v2/devices/calls/legacy" -> """{"callId":"legacy","status":"completed","result":{"ok":true}}"""
                "/v2/approvals/pending" -> """{"items":[$approval],"serverTimeMs":200000}"""
                "/v2/approvals/a1/resolve" -> {
                    if (requests.incrementAndGet() == 1) {
                        status = 403
                        """{"error":"需要验证","code":"biometric_required","requiresLocalApproval":true}"""
                    } else """{"id":"a1","status":"approved","resolved":true}"""
                }
                else -> { status = 404; "{}" }
            }.toByteArray()
            exchange.sendResponseHeaders(status, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        val root = createTempDirectory("android-task-progress").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val backend = object : SecretStoreBackend {
            val map = mutableMapOf<String, String>()
            override fun get(key: String): String? = map[key]
            override fun put(key: String, value: String) { map[key] = value }
            override fun remove(key: String) { map.remove(key) }
            override fun keys() = map.keys.toSet()
        }
        val cipher = object : SecretCipher {
            override fun encrypt(plaintext: String) = plaintext
            override fun decrypt(stored: String) = stored
        }
        try {
            lateinit var client: MacGatewayClient
            val repo = MacGatewayRepository(
                context = ContextWrapper(null), appScope = scope,
                secretStore = SecretStore(backend, cipher),
                dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(root, "prefs.preferences_pb") },
                foregroundFlow = MutableStateFlow(true),
                nowMs = { 10_000 },
                clientFactory = { connection, token ->
                    MacGatewayClient(connection.addrs, connection.port, connection.fingerprint, token,
                        scheme = "http", endpointRole = connection.role).also { if (token != null) client = it }
                },
            )
            repo.pair(MacGatewayPairingPayload(1, "cloud", "Cloud", listOf("127.0.0.1"), server.address.port,
                "fp", "local", GatewayEndpointRole.CLOUD))
            repo.handleStreamEvent(client, CrossDeviceEventEnvelope(type = "device_call.progress",
                payload = MacGatewayJson.encodeToJsonElement(waiting.copy(taskId = "old", callId = "old"))))
            assertTrue("old" in repo.deviceTasks.value)
            repo.refreshDeviceTasks(client, reset = true)
            assertFalse("old" in repo.deviceTasks.value)
            assertEquals(1, lookups.get())
            assertEquals("running", repo.deviceTasks.value.getValue("rt").snapshot.phase)
            assertEquals("◷ 03:19", repo.deviceTasks.value.getValue("c1").elapsedLabel(10_000))
            val poll = repo.getDeviceCall("c1")
            assertEquals("pending", poll.status)
            assertEquals(8L, poll.progress?.revision)
            assertNull(repo.getDeviceCall("legacy").progress)
            val current = repo.deviceTasks.value.getValue("c1")
            repo.handleStreamEvent(client, CrossDeviceEventEnvelope(type = "approval.status_synced",
                payload = MacGatewayJson.encodeToJsonElement(ApprovalResolvedEventPayload(
                    id = "a1", status = "approved", ownerDeviceId = "other",
                ))))
            assertTrue(repo.deviceTasks.value.getValue("c1").waiting)
            val request = current.approval(repo.crossDeviceApprovals.value)!!
            suspend fun decide() = repo.resolveCrossDeviceApproval(
                entry = request, decision = "approve", task = current, verifyForeground = { true },
            )
            val error = runCatching { decide() }.exceptionOrNull() as MacGatewayException.Forbidden
            assertEquals("biometric_required", error.code)
            assertTrue(repo.deviceTasks.value.getValue("c1").waiting)
            assertTrue(decide().resolved)
            assertEquals("已批准，等待 Mac 继续", repo.deviceTasks.value.getValue("c1").line)
            assertTrue(repo.crossDeviceApprovals.value.isEmpty())
            suspend fun emit(snapshot: CrossDeviceTaskSnapshot) = repo.handleStreamEvent(
                client, CrossDeviceEventEnvelope(type = "device_call.progress", payload = MacGatewayJson.encodeToJsonElement(snapshot)),
            )
            emit(waiting.copy(revision = 9, approvalId = null, phase = "running"))
            emit(waiting)
            assertEquals("Mac 正在继续处理", repo.deviceTasks.value.getValue("c1").line)
            assertTrue(runCatching { decide() }.exceptionOrNull() is MacGatewayException.Conflict)
            assertEquals(2, requests.get())
            repo.handleStreamEvent(client, CrossDeviceEventEnvelope(type = "device_call.completed",
                payload = MacGatewayJson.parseToJsonElement("""{"callId":"c1","status":"completed"}""")))
            assertEquals(listOf("rt"), repo.deviceTasks.value.values.tasksForChat("chat").map { it.id })
        } finally {
            scope.cancel()
            server.stop(0)
            root.deleteRecursively()
        }
    }
}
