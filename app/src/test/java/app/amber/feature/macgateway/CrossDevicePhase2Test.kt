package app.amber.feature.macgateway

import app.amber.core.service.DialogueNodeAppendResult

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.transformers.CrossDeviceCardContextTransformer
import app.amber.core.automation.display.VirtualDisplayScreenRecorder
import app.amber.core.settings.secret.SecretStore
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.runtime.ToolInvocationContext
import app.amber.feature.tools.CrossDeviceOutboundAuthorization
import app.amber.feature.tools.CrossDeviceToolGateway
import app.amber.feature.tools.CrossDeviceTools
import app.amber.feature.tools.TOOL_DEVICE_CALL
import app.amber.feature.tools.TOOL_DEVICE_LIST
import app.amber.feature.tools.TOOL_DEVICE_SCREEN_RECORD
import app.amber.feature.tools.TOOL_DEVICE_SCREEN_SNAPSHOT
import app.amber.feature.tools.TOOL_HANDOFF_TO_DEVICE
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.io.path.createTempDirectory
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Targeted JVM unit tests for Cross-Device Phase 2 Contract (2026-12-03 + 2026-12-04 Addendum):
 * - B: SSE frame parser, backoff, 404 degradation to 10s polling, DELETE /v1/push-token, FCM data pushes
 * - C: D6 biometric remote L3 approval, LAN acceleration streaming upload & 1.5s fallback
 * - §1: Handoff `kind="return_result"`, targetConversationId, HandoffOriginStore
 * - §4: Cross-device orchestration card sequential in-place updates & context summary
 * - D-lite: `toolSpecs` in capabilities request & dynamic `device_call` description
 * - F-lite: `screen.record` consent/profile/executor, `device_screen_record` tool & video card poster fallback
 */
class CrossDevicePhase2Test {

    @Test
    fun sseFrameParserHandlesHeartbeatMultiLineDataAndEnvelopes() {
        val parser = SseFrameParser()
        assertNull(parser.feedLine(": ping 1733238020123"))
        assertNull(parser.feedLine("id: 1042"))
        assertNull(parser.feedLine("event: approval.created"))
        assertNull(
            parser.feedLine(
                """data: {"eventSeq":1042,"eventId":"evt_1","type":"approval.created","occurredAtMs":1000,"payload":{"id":"apr-1"}}""",
            ),
        )
        val frame = parser.feedLine("")
        assertNotNull(frame)
        val env = SseFrameParser.decodeEnvelope(frame!!)
        assertNotNull(env)
        assertEquals(1042L, env!!.eventSeq)
        assertEquals(CrossDeviceEventType.APPROVAL_CREATED, env.type)
        assertEquals("apr-1", env.payload.jsonObject["id"]?.jsonPrimitive?.content)

        // Backoff progression with +/- 20% jitter bounds.
        assertEquals(1_000L, CrossDeviceEventStreamContract.backoffDelayMs(0, jitterUnit = 0.0))
        assertEquals(2_000L, CrossDeviceEventStreamContract.backoffDelayMs(1, jitterUnit = 0.0))
        assertEquals(4_000L, CrossDeviceEventStreamContract.backoffDelayMs(2, jitterUnit = 0.0))
        assertEquals(8_000L, CrossDeviceEventStreamContract.backoffDelayMs(3, jitterUnit = 0.0))
        assertEquals(15_000L, CrossDeviceEventStreamContract.backoffDelayMs(4, jitterUnit = 0.0))
        assertEquals(18_000L, CrossDeviceEventStreamContract.backoffDelayMs(10, jitterUnit = 1.0))
        assertEquals(12_000L, CrossDeviceEventStreamContract.backoffDelayMs(10, jitterUnit = -1.0))
    }

    @Test
    fun sseCoordinatorDegradesSilentlyOn404AndResumesCursorOnReconnect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var unsupportedCalled = false
            val coordinator404 = CrossDeviceEventStreamCoordinator(
                scope = scope,
                onEvent = { _, _ -> },
                onUnsupported = { unsupportedCalled = true },
                backoffProvider = { 10L },
            )
            coordinator404.attach(
                object : CrossDeviceEventStreamTransport {
                    override suspend fun streamEvents(
                        afterSeq: Long?,
                        deviceState: String,
                        onConnected: suspend () -> Unit,
                        onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
                    ) {
                        throw MacGatewayException.NotFound("not_found")
                    }
                },
                isForeground = true,
            )
            delay(150L)
            assertTrue(unsupportedCalled)
            assertEquals(CrossDeviceStreamConnectionState.UNSUPPORTED, coordinator404.status.value.state)
            assertTrue(coordinator404.status.value.shouldFallbackPoll(System.currentTimeMillis()))
            coordinator404.detach()

            // Cursor resumption across reconnect
            val seenAfter = CopyOnWriteArrayList<Long?>()
            val received = CopyOnWriteArrayList<Long>()
            val attempt = AtomicInteger(0)
            val coordinator = CrossDeviceEventStreamCoordinator(
                scope = scope,
                onEvent = { _, env -> received.add(env.eventSeq) },
                backoffProvider = { 20L },
            )
            coordinator.attach(
                object : CrossDeviceEventStreamTransport {
                    override suspend fun streamEvents(
                        afterSeq: Long?,
                        deviceState: String,
                        onConnected: suspend () -> Unit,
                        onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
                    ) {
                        seenAfter.add(afterSeq)
                        onConnected()
                        if (attempt.getAndIncrement() == 0) {
                            onEvent(CrossDeviceEventEnvelope(eventSeq = 10L, type = CrossDeviceEventType.RELAY_CREATED))
                            // EOF triggers reconnect with afterSeq = 10
                        } else {
                            onEvent(CrossDeviceEventEnvelope(eventSeq = 11L, type = CrossDeviceEventType.HANDOFF_CREATED))
                            delay(5_000L)
                        }
                    }
                },
                isForeground = true,
            )
            delay(250L)
            assertEquals(listOf(0L, 10L), seenAfter.take(2))
            assertEquals(listOf(10L, 11L), received.toList())
            assertTrue(coordinator.status.value.isConnected)
            assertFalse(coordinator.status.value.shouldFallbackPoll(System.currentTimeMillis()))

            // Background immediately closes SSE
            coordinator.setForeground(false)
            delay(80L)
            assertEquals(CrossDeviceStreamConnectionState.DISCONNECTED, coordinator.status.value.state)
            coordinator.detach()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun clientSseStreamAndPushTokenLifecycleOverLocalHttp() = runBlocking {
        val lastEventIdHeader = AtomicReference<String?>(null)
        val registeredBody = AtomicReference<String?>(null)
        val deletePushCalled = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/events/stream") { ex ->
            lastEventIdHeader.set(ex.requestHeaders.getFirst("Last-Event-ID"))
            val body = buildString {
                append(": ping 1000\n\n")
                append("id: 55\n")
                append("event: handoff.created\n")
                append("""data: {"eventSeq":55,"eventId":"e55","type":"handoff.created","occurredAtMs":1001,"payload":{"id":"ho-55","kind":"return_result","summary":"done","createdAtMs":1001,"expiresAtMs":9999999999999}}""")
                append("\n\n")
            }.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/push-token") { ex ->
            if (ex.requestMethod == "POST") {
                registeredBody.set(ex.requestBody.bufferedReader().readText())
            } else if (ex.requestMethod == "DELETE") {
                deletePushCalled.incrementAndGet()
            }
            val resp = "{}".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused-for-http",
                token = "tok-1",
                scheme = "http",
            )
            client.registerPushToken("fcm-tok-abc", provider = "fcm", appId = "app.amber.agent")
            val regJson = Json.parseToJsonElement(registeredBody.get()!!).jsonObject
            assertEquals("fcm", regJson["provider"]?.jsonPrimitive?.content)
            assertEquals("app.amber.agent", regJson["appId"]?.jsonPrimitive?.content)

            client.unregisterPushToken()
            assertEquals(1, deletePushCalled.get())

            val events = mutableListOf<CrossDeviceEventEnvelope>()
            client.openEventStream(after = 42L, onEvent = { events.add(it) })
            assertEquals("42", lastEventIdHeader.get())
            assertEquals(1, events.size)
            assertEquals(55L, events.single().eventSeq)
            assertEquals(CrossDeviceEventType.HANDOFF_CREATED, events.single().type)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cancellingSilentSseClosesTheInFlightRead() = runBlocking {
        val releaseServer = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/events/stream") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use {
                it.write(": ping 1\n\n".toByteArray())
                it.flush()
                releaseServer.await(10, TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused-for-http",
                token = "test-token",
                scheme = "http",
            )
            val connected = CompletableDeferred<Unit>()
            val stream = launch {
                client.openEventStream(onConnected = { connected.complete(Unit) }, onEvent = {})
            }
            withTimeout(2_000L) { connected.await() }
            delay(50L)
            withTimeout(2_000L) { stream.cancelAndJoin() }
        } finally {
            releaseServer.countDown()
            server.stop(0)
        }
    }

    @Test
    fun sseRetriesFailedResetBeforeMovingCursorAndDropsDuplicates() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cursors = CopyOnWriteArrayList<Long?>()
        val processed = CopyOnWriteArrayList<Long>()
        val resetAttempts = AtomicInteger()
        val delivered = CompletableDeferred<Unit>()
        val coordinator = CrossDeviceEventStreamCoordinator(
            scope = scope,
            backoffProvider = { 10L },
            onEvent = { _, event ->
                if (event.type == CrossDeviceEventType.STREAM_RESET && resetAttempts.incrementAndGet() == 1) {
                    error("inbox snapshot unavailable")
                }
                processed += event.eventSeq
            },
        )
        try {
            coordinator.attach(object : CrossDeviceEventStreamTransport {
                override suspend fun streamEvents(
                    afterSeq: Long?,
                    deviceState: String,
                    onConnected: suspend () -> Unit,
                    onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
                ) {
                    cursors += afterSeq
                    onConnected()
                    if (afterSeq == 0L) {
                        onEvent(CrossDeviceEventEnvelope(eventSeq = 100, type = CrossDeviceEventType.RELAY_CREATED))
                    }
                    onEvent(CrossDeviceEventEnvelope(
                        eventSeq = 4,
                        type = CrossDeviceEventType.STREAM_RESET,
                        payload = buildJsonObject { put("latestEventSeq", 4) },
                    ))
                    val event = CrossDeviceEventEnvelope(eventSeq = 5, type = CrossDeviceEventType.RELAY_CREATED)
                    onEvent(event)
                    onEvent(event)
                    delivered.complete(Unit)
                    delay(5_000L)
                }
            }, isForeground = true)
            withTimeout(2_000L) { delivered.await() }
            assertEquals(listOf(0L, 100L), cursors.toList())
            assertEquals(listOf(100L, 4L, 5L), processed.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pushMessageParsesPhase2TypesDeepLinksAndHighRiskPrivacyRedline() {
        val handoffPush = ProactivePushMessage.parse(
            mapOf(
                "amber_v" to "1",
                "type" to "handoff",
                "title" to "来自 MacBook Pro 的对话接力",
                "body" to "对方已返回处理结果，点击查看",
                "gateway_id" to "gw-1",
                "device_id" to "dev-android",
                "handoff_id" to "ho-123",
                "handoff_kind" to "return_result",
            ),
        )
        assertNotNull(handoffPush)
        assertEquals(ProactivePushType.HANDOFF, handoffPush!!.type)
        assertEquals("amber://handoff/ho-123", handoffPush.resolvedDeepLink())
        assertEquals("return_result", handoffPush.handoffKind)

        val relayPush = ProactivePushMessage.parse(
            mapOf(
                "amber_v" to "1",
                "type" to "relay",
                "title" to "收到来自 Mac 的文件",
                "body" to "点击查看并处理",
                "gateway_id" to "gw-1",
                "device_id" to "dev-android",
                "relay_id" to "rly-9",
            ),
        )
        assertNotNull(relayPush)
        assertEquals(ProactivePushType.RELAY, relayPush!!.type)
        assertEquals("amber://relay/rly-9", relayPush.resolvedDeepLink())

        val cloudReplyPush = ProactivePushMessage.parse(
            mapOf(
                "amber_v" to "1",
                "type" to "cloud_reply",
                "title" to "Amber 任务有新进展",
                "body" to "点击查看最新结果",
                "gateway_id" to "gw-1",
                "device_id" to "dev-android",
                "work_item_id" to "wi-7",
                "conversation_id" to "conv-7",
            ),
        )
        assertNotNull(cloudReplyPush)
        assertEquals(ProactivePushType.CLOUD_REPLY, cloudReplyPush!!.type)
        assertEquals("amber://cloud-dialogue", cloudReplyPush.resolvedDeepLink())

        // High-risk approval parses routing fields & deep link cleanly (notification shade never exposes quick-approve).
        val highRiskApproval = ProactivePushMessage.parse(
            mapOf(
                "amber_v" to "1",
                "type" to "approval",
                "title" to "Amber 需要确认",
                "body" to "高风险操作，请在 App 内核对",
                "gateway_id" to "gw-1",
                "device_id" to "dev-android",
                "approval_id" to "apr-l3",
                "high_risk" to "true",
            ),
        )
        assertNotNull(highRiskApproval)
        assertTrue(highRiskApproval!!.highRisk)
        assertNull(highRiskApproval.category)
        assertNull(highRiskApproval.toolCallId)
        assertEquals("amber://approval/apr-l3", highRiskApproval.resolvedDeepLink())
    }

    @Test
    fun composerMacTaskUsesTheConsentingCloudMacAndSettlesAsNormalAttributedReply() = runBlocking {
        val cloudPost = AtomicReference<JsonObject>()
        val cards = linkedMapOf<String, Pair<String, UIMessagePart.CrossDeviceCard>>()
        val remoteReplies = mutableListOf<Triple<String, String, String>>() // (conversationId, sourceLabel, text)
        val echoed = mutableListOf<String>()
        var rejectWrite = false
        val sink = object : CloudDialogueTimelineSink by CloudDialogueTimelineSink.NoOp {
            override fun scopedToHost(hostRole: GatewayEndpointRole) = this

            override suspend fun appendLocalUserMessage(conversationId: String, text: String, eventId: String?, requestId: String) {
                echoed += text
            }

            override suspend fun upsertCrossDeviceCard(conversationId: String, card: UIMessagePart.CrossDeviceCard) {
                cards[card.cardId] = conversationId to card
            }

            override suspend fun findCrossDeviceCard(cardId: String) = cards[cardId]

            override suspend fun appendRemoteAssistantReply(
                conversationId: String,
                deterministicKey: String,
                sourceLabel: String,
                text: String,
                attachmentParts: List<UIMessagePart>,
            ): DialogueNodeAppendResult {
                if (rejectWrite) return DialogueNodeAppendResult.Rejected
                remoteReplies += Triple(conversationId, sourceLabel, text)
                return DialogueNodeAppendResult.Inserted
            }
        }
        fun server(id: String) = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            fun route(path: String, json: String, read: (String) -> Unit = {}) {
                createContext(path) { exchange ->
                    read(exchange.requestBody.bufferedReader().readText())
                    val bytes = json.toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            route("/v1/pair", """{"deviceId":"dev-android","token":"tok-$id","gatewayId":"$id","gatewayName":"$id"}""")
            route("/v1/status", """{"gateway":{"id":"$id","name":"$id"},"device":{"id":"dev-android","name":"Pixel"},"sessions":[]}""")
            if (id == "cloud") {
                route("/v2/devices/capabilities", """{"devices":[
                    {"deviceId":"mac-unconsented","platform":"macos","live":true,"tools":["mac_run_task"],"consent":{"mac_run_task":false}},
                    {"deviceId":"mac-ready","platform":"macos","live":true,"tools":["mac_run_task"],"consent":{"mac_run_task":true}}
                ]}""")
                route("/v2/devices/mac-ready/calls", """{"callId":"call-1","status":"accepted"}""") { body ->
                    cloudPost.set(Json.parseToJsonElement(body).jsonObject)
                }
            }
            start()
        }
        val legacy = server("legacy")
        val cloud = server("cloud")
        val root = createTempDirectory("composer-mac-route").toFile()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun getCacheDir(): File = root
            override fun getPackageName(): String = "app.amber.agent"
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val source = AtomicReference<MacGatewayClient>()
        try {
            val repo = MacGatewayRepository(
                context = context,
                appScope = scope,
                timelineSink = sink,
                secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher()),
                dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(root, "prefs.preferences_pb") },
                foregroundFlow = MutableStateFlow(false),
                deviceToolConsentStore = InMemoryDeviceToolConsentStore(),
                deviceToolDelegate = SystemAndroidDeviceToolDelegate(
                    context,
                    app.amber.feature.tools.SafeMediaSourceResolver(context, workspaceManager = null),
                    virtualScreenBridgeProvider = { null },
                ),
                clientFactory = { connection, token ->
                    MacGatewayClient(
                        connection.addrs, connection.port, connection.fingerprint, token,
                        scheme = "http", endpointRole = connection.role,
                    ).also { if (connection.role == GatewayEndpointRole.CLOUD && token != null) source.set(it) }
                },
            )
            fun pairing(id: String, server: HttpServer, role: GatewayEndpointRole) =
                MacGatewayPairingPayload(1, id, id, listOf("127.0.0.1"), server.address.port, "fp", "sec", role)
            repo.slot(GatewayEndpointRole.MAC).pair(pairing("legacy", legacy, GatewayEndpointRole.MAC))
            assertFalse(repo.shouldPreferCloudForMac())
            repo.pair(pairing("cloud", cloud, GatewayEndpointRole.CLOUD))
            val generation = repo.connectionGeneration.value
            repo.listPairedDeviceCapabilities(generation)
            assertTrue(repo.shouldPreferCloudForMac())
            val target = checkNotNull(repo.onlineCloudMacDevice(requireTaskConsent = true))
            assertEquals("mac-ready", target.deviceId)

            val conversationId = Uuid.random().toString()
            val spoken = mutableListOf<DeviceReceipt>()
            repo.receipts.voice = { spoken.add(it); false }
            val requestId = Uuid.random().toString()
            repo.sendComposerMacTask(
                target, conversationId, listOf(UIMessagePart.Text("整理报告")), requestId, null, generation,
            )
            val request = checkNotNull(cloudPost.get())
            assertEquals("mac_run_task", request["tool"]?.jsonPrimitive?.content)
            assertEquals(conversationId, request["conversationId"]?.jsonPrimitive?.content)
            assertEquals("整理报告", request["arguments"]?.jsonObject?.get("task")?.jsonPrimitive?.content)
            assertEquals(listOf("整理报告"), echoed)
            // Spec §5.2: no heavy pending result card is inserted; completion lands as a normal attributed reply.
            assertTrue(cards.isEmpty())
            assertTrue(remoteReplies.isEmpty())

            suspend fun emit(status: String, text: String, accepted: Boolean = false, external: Boolean = false) {
                repo.handleStreamEvent(checkNotNull(source.get()), CrossDeviceEventEnvelope(
                    type = CrossDeviceEventType.DEVICE_CALL_COMPLETED,
                    conversationId = conversationId,
                    payload = buildJsonObject {
                        put("callId", "call-1")
                        if (external) {
                            put("scope", "external")
                            put("messageKind", "receipt")
                        }
                        put("status", status)
                        put("result", buildJsonObject {
                            put("summary", text)
                            if (accepted) put("accepted", true)
                        })
                    },
                ))
            }
            emit("completed", "外部回灌", external = true)
            assertTrue(remoteReplies.isEmpty())
            emit("accepted", "已经接手")
            emit("completed", "已经接手", accepted = true)
            emit("running", "还有一步")
            emit("completed", """{"workItemId":"work"}""")
            emit("completed", "")
            assertTrue(remoteReplies.isEmpty())
            assertTrue(repo.receipts.expects("device-call:call-1"))
            assertFalse(repo.deviceTasks.value.getValue("call-1").settled)
            repo.handleStreamEvent(checkNotNull(source.get()), CrossDeviceEventEnvelope(
                type = CrossDeviceEventType.DEVICE_CALL_PROGRESS,
                payload = MacGatewayJson.encodeToJsonElement(CrossDeviceTaskSnapshot.serializer(),
                    CrossDeviceTaskSnapshot(callId = "call-1", phase = "completed", status = "completed", revision = 1)),
            ))
            rejectWrite = true
            emit("completed", "报告已整理")
            assertTrue(repo.receipts.expects("device-call:call-1"))
            assertFalse(repo.deviceTasks.value.getValue("call-1").settled)
            assertTrue(spoken.isEmpty())
            rejectWrite = false
            repeat(11) { emit("completed", "报告已整理") }
            val (owner, sourceLabel, body) = remoteReplies.single()
            assertEquals("device-call:call-1", spoken.single().key)
            assertEquals(conversationId, spoken.single().conversationId.toString())
            assertEquals(body, spoken.single().body)
            assertEquals(conversationId, owner)
            assertEquals("Mac", sourceLabel)
            assertEquals("报告已整理", body)
            assertEquals(requestId, spoken.single().requestAnchor)
            assertFalse(repo.receipts.expects("device-call:call-1"))
            assertTrue(repo.deviceTasks.value.getValue("call-1").settled)
            assertEquals(0L, repo.receipts.diagnostics()["report_start"])
            assertEquals(1L, repo.receipts.diagnostics()["final_visible_insert"])
            assertEquals(10L, repo.receipts.diagnostics()["duplicate_suppressed"])
            assertTrue(cards.isEmpty())
        } finally {
            scope.cancel()
            legacy.stop(0)
            cloud.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun internalCreateDeviceCallNeverProjectsReceiptBubbleIntoChatTimeline() = runBlocking {
        val remoteReplies = CopyOnWriteArrayList<Triple<String, String, String>>()
        val sink = object : CloudDialogueTimelineSink by CloudDialogueTimelineSink.NoOp {
            override fun scopedToHost(hostRole: GatewayEndpointRole) = this
            override suspend fun appendRemoteAssistantReply(
                conversationId: String,
                deterministicKey: String,
                sourceLabel: String,
                text: String,
                attachmentParts: List<UIMessagePart>,
            ): DialogueNodeAppendResult {
                remoteReplies += Triple(conversationId, sourceLabel, text)
                return DialogueNodeAppendResult.Inserted
            }
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            fun route(path: String, json: String) {
                createContext(path) { exchange ->
                    exchange.requestBody.bufferedReader().readText()
                    val bytes = json.toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            route("/v1/pair", """{"deviceId":"dev-android","token":"tok-cloud","gatewayId":"cloud","gatewayName":"Cloud"}""")
            route("/v1/status", """{"gateway":{"id":"cloud","name":"Cloud"},"device":{"id":"dev-android","name":"Pixel"},"sessions":[]}""")
            route("/v2/devices/x9u/calls", """{"callId":"call-internal-1","status":"accepted"}""")
            start()
        }
        val root = createTempDirectory("internal-device-call-no-receipt").toFile()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun getCacheDir(): File = root
            override fun getPackageName(): String = "app.amber.agent"
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val source = AtomicReference<MacGatewayClient>()
        try {
            val repo = MacGatewayRepository(
                context = context,
                appScope = scope,
                timelineSink = sink,
                secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher()),
                dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(root, "prefs.preferences_pb") },
                foregroundFlow = MutableStateFlow(true),
                deviceToolConsentStore = InMemoryDeviceToolConsentStore(),
                deviceToolDelegate = SystemAndroidDeviceToolDelegate(
                    context,
                    app.amber.feature.tools.SafeMediaSourceResolver(context, workspaceManager = null),
                    virtualScreenBridgeProvider = { null },
                ),
                clientFactory = { connection, token ->
                    MacGatewayClient(
                        connection.addrs, connection.port, connection.fingerprint, token,
                        scheme = "http", endpointRole = connection.role,
                    ).also { if (connection.role == GatewayEndpointRole.CLOUD && token != null) source.set(it) }
                },
            )
            repo.pair(MacGatewayPairingPayload(1, "cloud", "Cloud", listOf("127.0.0.1"), server.address.port, "fp", "sec", GatewayEndpointRole.CLOUD))
            val generation = repo.connectionGeneration.value
            val conversationId = Uuid.random().toString()

            // Agent internal CrossDeviceTools call carrying conversationId must NOT be tracked as a composer Mac task.
            val created = repo.createDeviceCall(
                targetDeviceId = "x9u",
                request = DeviceCallCreateRequest(
                    tool = DeviceToolContract.TOOL_DEVICE_STATUS,
                    arguments = JsonObject(emptyMap()),
                    waitSeconds = 5,
                    conversationId = conversationId,
                ),
                expectedGeneration = generation,
            )
            assertEquals("call-internal-1", created.callId)

            val activeClient = checkNotNull(source.get())
            // Structured JSON completion with originConversationId must never emit a fallback "已完成操作" bubble.
            repo.handleStreamEvent(
                activeClient,
                CrossDeviceEventEnvelope(
                    type = CrossDeviceEventType.DEVICE_CALL_COMPLETED,
                    conversationId = conversationId,
                    payload = buildJsonObject {
                        put("callId", "call-internal-1")
                        put("status", "completed")
                        put("targetDeviceName", "OPPO Find X9 Ultra")
                        put("result", buildJsonObject {
                            put("batteryPercent", 88)
                            put("keyguardLocked", false)
                        })
                    },
                ),
            )
            // Untracked call with originConversationId must also be ignored.
            repo.handleStreamEvent(
                activeClient,
                CrossDeviceEventEnvelope(
                    type = CrossDeviceEventType.DEVICE_CALL_COMPLETED,
                    conversationId = conversationId,
                    payload = buildJsonObject {
                        put("callId", "call-untracked-2")
                        put("status", "completed")
                        put("targetDeviceName", "OPPO Find X9 Ultra")
                        put("result", buildJsonObject { put("woken", true) })
                    },
                ),
            )
            assertTrue(remoteReplies.isEmpty())
        } finally {
            scope.cancel()
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun composerMacTaskReceiptDefersWhileConversationIsGeneratingAndAppendsAfterIdle() = runBlocking {
        val generating = MutableStateFlow(true)
        val idleGate = CompletableDeferred<Unit>()
        val replyAppended = CompletableDeferred<Unit>()
        val remoteReplies = CopyOnWriteArrayList<Triple<String, String, String>>()
        val sink = object : CloudDialogueTimelineSink by CloudDialogueTimelineSink.NoOp {
            override fun scopedToHost(hostRole: GatewayEndpointRole) = this
            override fun isConversationGenerating(conversationId: String): Boolean = generating.value
            override suspend fun awaitConversationIdle(conversationId: String) {
                idleGate.await()
            }
            override suspend fun appendRemoteAssistantReply(
                conversationId: String,
                deterministicKey: String,
                sourceLabel: String,
                text: String,
                attachmentParts: List<UIMessagePart>,
            ): DialogueNodeAppendResult {
                remoteReplies += Triple(conversationId, sourceLabel, text)
                replyAppended.complete(Unit)
                return DialogueNodeAppendResult.Inserted
            }
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            fun route(path: String, json: String) {
                createContext(path) { exchange ->
                    exchange.requestBody.bufferedReader().readText()
                    val bytes = json.toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            route("/v1/pair", """{"deviceId":"dev-android","token":"tok-cloud","gatewayId":"cloud","gatewayName":"Cloud"}""")
            route("/v1/status", """{"gateway":{"id":"cloud","name":"Cloud"},"device":{"id":"dev-android","name":"Pixel"},"sessions":[]}""")
            route("/v2/devices/capabilities", """{"devices":[{"deviceId":"mac-ready","deviceName":"Mac Studio","platform":"macos","live":true,"tools":["mac_run_task"],"consent":{"mac_run_task":true}}]}""")
            route("/v2/devices/mac-ready/calls", """{"callId":"call-mac-defer-1","status":"accepted"}""")
            start()
        }
        val root = createTempDirectory("composer-mac-defer-generating").toFile()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun getCacheDir(): File = root
            override fun getPackageName(): String = "app.amber.agent"
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val source = AtomicReference<MacGatewayClient>()
        try {
            val repo = MacGatewayRepository(
                context = context,
                appScope = scope,
                timelineSink = sink,
                secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher()),
                dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(root, "prefs.preferences_pb") },
                foregroundFlow = MutableStateFlow(true),
                deviceToolConsentStore = InMemoryDeviceToolConsentStore(),
                deviceToolDelegate = SystemAndroidDeviceToolDelegate(
                    context,
                    app.amber.feature.tools.SafeMediaSourceResolver(context, workspaceManager = null),
                    virtualScreenBridgeProvider = { null },
                ),
                clientFactory = { connection, token ->
                    MacGatewayClient(
                        connection.addrs, connection.port, connection.fingerprint, token,
                        scheme = "http", endpointRole = connection.role,
                    ).also { if (connection.role == GatewayEndpointRole.CLOUD && token != null) source.set(it) }
                },
            )
            repo.pair(MacGatewayPairingPayload(1, "cloud", "Cloud", listOf("127.0.0.1"), server.address.port, "fp", "sec", GatewayEndpointRole.CLOUD))
            val generation = repo.connectionGeneration.value
            repo.listPairedDeviceCapabilities(generation)
            val mac = checkNotNull(repo.onlineCloudMacDevice(requireTaskConsent = true))
            val conversationId = Uuid.random().toString()

            val requestId = Uuid.random().toString()
            val voice = CompletableDeferred<DeviceReceipt>()
            repo.receipts.voice = { voice.complete(it) }
            repo.sendComposerMacTask(
                mac, conversationId, listOf(UIMessagePart.Text("整理周报")), requestId, null, generation,
            )

            // SSE receipt arrives while local generation is active: must return promptly without injecting mid-turn.
            withTimeout(2_000L) {
                repo.handleStreamEvent(
                    checkNotNull(source.get()),
                    CrossDeviceEventEnvelope(
                        type = CrossDeviceEventType.DEVICE_CALL_COMPLETED,
                        conversationId = conversationId,
                        payload = buildJsonObject {
                            put("callId", "call-mac-defer-1")
                            put("status", "completed")
                            put("result", buildJsonObject { put("summary", "周报已整理完毕") })
                        },
                    ),
                )
            }
            delay(100L)
            assertTrue("Receipt must wait until active local generation completes", remoteReplies.isEmpty())

            assertFalse(repo.deviceTasks.value.getValue("call-mac-defer-1").settled)
            assertFalse(voice.isCompleted)
            // Release local generation -> deferred composer Mac receipt flushes cleanly afterward.
            generating.value = false
            idleGate.complete(Unit)
            withTimeout(3_000L) { replyAppended.await() }
            val delivered = withTimeout(3_000L) { voice.await() }
            assertEquals("device-call:call-mac-defer-1", delivered.key)
            assertEquals(requestId, delivered.requestAnchor)
            val (owner, sourceLabel, body) = remoteReplies.single()
            assertEquals(conversationId, owner)
            assertEquals("Mac Studio", sourceLabel)
            assertEquals("周报已整理完毕", body)
        } finally {
            scope.cancel()
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun d6AllowsRemoteL3ApprovalWithForegroundBiometricHeadersAndBlocksWithout() = runBlocking {
        val capturedHeaders = CopyOnWriteArrayList<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/pair") { ex ->
            val resp = """{"deviceId":"dev-android","token":"tok-d6","gatewayId":"gw-cloud","gatewayName":"Cloud"}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/v1/status") { ex ->
            val resp = """{"gateway":{"id":"gw-cloud","name":"Cloud"},"device":{"id":"dev-android","name":"Pixel","pushRegistered":false},"serverTime":1733238000,"sessions":[]}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/v2/approvals/pending") { ex ->
            val resp = """{"items":[{"id":"apr-l3","kind":"tool_approval","toolCallId":"tc-l3","toolName":"shell_exec","detail":"rm -rf build","highRisk":true,"riskLevel":"L3","requiresLocalApproval":true,"sourceDeviceId":"mac-1","sourcePlatform":"macos","createdAtMs":1000,"expiresAtMs":9999999999999}],"serverTimeMs":2000}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/v2/approvals/apr-l3/resolve") { ex ->
            val hdrs = mapOf(
                "surface" to ex.requestHeaders.getFirst("X-Amber-Surface").orEmpty(),
                "fg" to ex.requestHeaders.getFirst("X-Amber-Trusted-Foreground").orEmpty(),
                "bio" to ex.requestHeaders.getFirst("X-Amber-Biometric-Verified").orEmpty(),
            )
            capturedHeaders.add(hdrs)
            val resp = """{"resolved":true,"id":"apr-l3","status":"approved"}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.start()

        val tempDir = createTempDirectory("d6-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = PreferenceDataStoreFactory.create(scope = scope) { File(tempDir, "prefs.preferences_pb") }
            val foreground = MutableStateFlow(true)
            val repo = MacGatewayRepository(
                context = ContextWrapper(null),
                appScope = scope,
                secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher()),
                dataStore = ds,
                foregroundFlow = foreground,
                clientFactory = { conn, token ->
                    MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, token, scheme = "http", endpointRole = conn.role)
                },
            )
            // Missing Firebase config does not crash or throw!
            assertFalse(repo.isFirebaseMessagingConfigured())
            repo.pair(
                MacGatewayPairingPayload(
                    v = 1,
                    id = "gw-cloud",
                    name = "Cloud",
                    addrs = listOf("127.0.0.1"),
                    port = server.address.port,
                    fp = "fp",
                    s = "sec",
                    role = GatewayEndpointRole.CLOUD,
                ),
            )
            val entries = repo.refreshAllPendingApprovals()
            val l3 = entries.single { it.item.id == "apr-l3" }
            assertTrue(l3.item.requiresBiometricApproval)

            // 1) Missing biometric verification -> rejected with Forbidden
            try {
                repo.resolveCrossDeviceApproval(l3, CrossDeviceWave2Contract.DECISION_APPROVE)
                fail("Expected Forbidden when biometric verification is missing")
            } catch (expected: MacGatewayException.Forbidden) {
                assertTrue(expected.requiresLocalApproval)
            }
            assertTrue(capturedHeaders.isEmpty())

            // 2) Foreground + biometric verified -> succeeds with trusted headers
            val ok = repo.resolveCrossDeviceApproval(
                entry = l3,
                decision = CrossDeviceWave2Contract.DECISION_APPROVE,
                verifyForeground = { true },
            )
            assertEquals(CrossDeviceWave2Contract.STATUS_APPROVED, ok.status)
            assertEquals(1, capturedHeaders.size)
            assertEquals("app", capturedHeaders.single()["surface"])
            assertEquals("true", capturedHeaders.single()["fg"])
            assertEquals("true", capturedHeaders.single()["bio"])
        } finally {
            scope.cancel()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun lanAccelClientStreamsUploadFetchesScreenAndRejectsInvalidTicket() = runBlocking {
        val receivedTicketHeader = AtomicReference<String?>(null)
        val receivedBytes = AtomicReference<ByteArray?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/lan/v1/transfers/lan_1") { ex ->
            val hdr = ex.requestHeaders.getFirst(LanAccelClient.HEADER_LAN_TICKET)
            receivedTicketHeader.set(hdr)
            if (hdr != "lan_1.sec_abc") {
                ex.sendResponseHeaders(401, -1)
                ex.close()
                return@createContext
            }
            receivedBytes.set(ex.requestBody.readBytes())
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.close()
        }
        server.createContext("/lan/v1/screen/lan_2") { ex ->
            val hdr = ex.requestHeaders.getFirst(LanAccelClient.HEADER_LAN_TICKET)
            if (hdr != "lan_2.sec_xyz") {
                ex.sendResponseHeaders(401, -1)
                ex.close()
                return@createContext
            }
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
            ex.responseHeaders.add("Content-Type", "image/jpeg")
            ex.sendResponseHeaders(200, jpeg.size.toLong())
            ex.responseBody.use { it.write(jpeg) }
        }
        server.start()

        val tempDir = createTempDirectory("lan-test").toFile()
        try {
            val client = LanAccelClient(scheme = "http", connectTimeoutMs = 1_500L)
            val payloadFile = File(tempDir, "sample.bin").apply { writeBytes("hello-lan-stream".toByteArray()) }
            val lanInfo = LanAccelInfo(enabled = true, addresses = listOf("127.0.0.1"), port = server.address.port, spkiFingerprint = "fp")

            // Valid upload
            val ok = client.uploadFile(
                ticket = LanTicketResponse(ticketId = "lan_1", secret = "sec_abc", expiresAtMs = 9999999999999L, lanAccel = lanInfo),
                file = payloadFile,
                mimeType = "application/octet-stream",
            )
            assertTrue(ok)
            assertEquals("lan_1.sec_abc", receivedTicketHeader.get())
            assertEquals("hello-lan-stream", receivedBytes.get()?.decodeToString())

            // Wrong secret -> 401 -> false
            val bad = client.uploadFile(
                ticket = LanTicketResponse(ticketId = "lan_1", secret = "wrong", expiresAtMs = 9999999999999L, lanAccel = lanInfo),
                file = payloadFile,
                mimeType = "application/octet-stream",
            )
            assertFalse(bad)

            // Screen peek over LAN
            val frame = client.fetchScreenFrame(
                ticket = LanTicketResponse(ticketId = "lan_2", secret = "sec_xyz", expiresAtMs = 9999999999999L, lanAccel = lanInfo),
                maxEdgePx = 1280,
            )
            assertNotNull(frame)
            assertEquals(6, frame!!.size)
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun lanSendsTicketOnlyToThePinnedTlsPeer() = runBlocking {
        val directory = createTempDirectory("amber-lan-tls-test").toFile()
        val keyFile = File(directory, "peer.p12")
        val password = "test-only"
        val receivedTicket = AtomicReference<String?>(null)
        try {
            val keygen = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").absolutePath,
                "-genkeypair", "-alias", "peer", "-keyalg", "EC", "-dname", "CN=amber-test-peer",
                "-keystore", keyFile.absolutePath, "-storetype", "PKCS12",
                "-storepass", password, "-validity", "1",
            ).redirectErrorStream(true).start()
            assertTrue("keytool timed out", keygen.waitFor(15, TimeUnit.SECONDS))
            assertEquals(keygen.inputStream.bufferedReader().readText(), 0, keygen.exitValue())
            val store = KeyStore.getInstance("PKCS12").apply {
                keyFile.inputStream().use { load(it, password.toCharArray()) }
            }
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(store, password.toCharArray())
            }
            val tls = SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
            val certSpki = store.getCertificate("peer").publicKey.encoded
            val goodPin = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(certSpki))
            val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.httpsConfigurator = HttpsConfigurator(tls)
            server.createContext("/lan/v1/screen/ticket") { exchange ->
                receivedTicket.set(exchange.requestHeaders.getFirst(LanAccelClient.HEADER_LAN_TICKET))
                val frame = byteArrayOf(1, 2, 3)
                exchange.sendResponseHeaders(200, frame.size.toLong())
                exchange.responseBody.use { it.write(frame) }
            }
            server.start()
            try {
                val ticket = LanTicketResponse(
                    ticketId = "ticket",
                    secret = "test-secret",
                    lanAccel = LanAccelInfo(
                        enabled = true,
                        addresses = listOf("127.0.0.1"),
                        port = server.address.port,
                        spkiFingerprint = goodPin,
                    ),
                )
                val wrongPin = Base64.getEncoder().encodeToString(ByteArray(32))
                val client = LanAccelClient()
                val wrongTicket = ticket.copy(lanAccel = ticket.lanAccel!!.copy(spkiFingerprint = wrongPin))
                assertNull(client.fetchScreenFrame(wrongTicket))
                assertNull(receivedTicket.get())
                assertEquals(listOf<Byte>(1, 2, 3), client.fetchScreenFrame(ticket)?.toList())
                assertEquals("ticket.test-secret", receivedTicket.get())
            } finally {
                server.stop(0)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun dLiteToolSpecsAndFLiteScreenRecordConsentBudgetAndToolWork() = runBlocking {
        // 1) F-lite consent & D-lite toolSpecs
        val consentWithRecord = DeviceToolConsentState(enabled = true, virtualScreen = true, screenRecord = true)
        assertTrue(DeviceToolContract.TOOL_SCREEN_RECORD in consentWithRecord.announcedTools())
        assertEquals(true, consentWithRecord.toConsentMap()[DeviceToolContract.CONSENT_SCREEN_RECORD])

        val consentNoRecord = DeviceToolConsentState(enabled = true, virtualScreen = true, screenRecord = false)
        assertFalse(DeviceToolContract.TOOL_SCREEN_RECORD in consentNoRecord.announcedTools())
        assertEquals(false, consentNoRecord.toConsentMap()[DeviceToolContract.CONSENT_SCREEN_RECORD])

        val recordCalled = AtomicInteger(0)
        val executor = AndroidDeviceToolExecutor(
            consentProvider = { consentWithRecord },
            delegate = object : AndroidDeviceToolDelegate {
                override suspend fun readDeviceStatus(isForeground: Boolean) = buildJsonObject {}
                override suspend fun readClipboard(isForeground: Boolean, maxChars: Int) = DeviceToolExecutionOutcome("ok", buildJsonObject {})
                override suspend fun writeClipboard(text: String) = DeviceToolExecutionOutcome("ok", buildJsonObject {})
                override suspend fun searchMedia(type: String, query: String, limit: Int, screenshotsOnly: Boolean) = DeviceToolExecutionOutcome("ok", buildJsonObject {})
                override suspend fun readMedia(path: String, maxEdgePx: Int, uploadToRelay: Boolean, relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?) = DeviceToolExecutionOutcome("ok", buildJsonObject {})
                override suspend fun virtualScreenScreenshot(runId: String?, displayId: Int?, maxEdgePx: Int, timeoutMs: Long, relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?) = DeviceToolExecutionOutcome("ok", buildJsonObject {})
                override suspend fun virtualScreenRun(args: JsonObject, timeoutMs: Long, relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?) = DeviceToolExecutionOutcome("ok", buildJsonObject {})
                override suspend fun virtualScreenRecord(
                    runId: String?,
                    displayId: Int?,
                    seconds: Int,
                    timeoutMs: Long,
                    relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
                ): DeviceToolExecutionOutcome {
                    recordCalled.set(seconds)
                    return DeviceToolExecutionOutcome(
                        DeviceToolContract.STATUS_OK,
                        buildJsonObject {
                            put("relayId", "rly-vid-1")
                            put("posterRef", "rly-poster-1")
                            put("durationMs", seconds * 1_000L)
                            put("sizeBytes", 1_024_000L)
                        },
                    )
                }
            },
        )
        val caps = executor.buildCapabilitiesRequest("2.0")
        assertNotNull(caps.toolSpecs)
        assertTrue(caps.toolSpecs!!.any { it.name == DeviceToolContract.TOOL_SCREEN_RECORD })
        val specsJsonBytes = MacGatewayWireJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(DeviceToolSpec.serializer()),
            caps.toolSpecs!!,
        ).toByteArray(Charsets.UTF_8).size
        assertTrue("toolSpecs must stay under 16 KiB", specsJsonBytes <= DeviceToolContract.MAX_TOOL_SPECS_BYTES)

        val badCall = DeviceCallPollItem(
            callId = "c-rec",
            tool = DeviceToolContract.TOOL_SCREEN_RECORD,
            args = buildJsonObject { put("seconds", 99); put("targetDeviceId", "source-device") },
        )
        assertEquals(DeviceToolContract.STATUS_ERROR, executor.execute(badCall).status)
        assertEquals(0, recordCalled.get())
        val recordingArgs = buildJsonObject { put("seconds", 30); put("targetDeviceId", "source-device") }
        val execResp = executor.execute(badCall.copy(args = recordingArgs)) { error("fake delegate returns a relay ID") }
        assertEquals(DeviceToolContract.STATUS_OK, execResp.status)
        assertEquals(30, recordCalled.get())
        assertEquals("rly-poster-1", execResp.result.jsonObject["posterRef"]?.jsonPrimitive?.content)
        assertEquals("video", RelayContract.normalizeKind(RelayContract.KIND_VIDEO))

        // 2) VirtualDisplayScreenRecorder bitrate budget strictly under 8 MiB
        val profile30 = VirtualDisplayScreenRecorder.computeProfile(1080, 2400, requestedSeconds = 99)
        assertEquals(30, profile30.durationSeconds)
        assertEquals(0, profile30.width % 16)
        assertEquals(0, profile30.height % 16)
        val estimatedMaxBytes = (profile30.bitrateBps.toLong() * profile30.durationSeconds) / 8L
        assertTrue("30s recording budget must stay safely under 8 MiB", estimatedMaxBytes < VirtualDisplayScreenRecorder.MAX_VIDEO_BYTES)

        // 3) PermissionDecisionResolver enforces per-call approval on device_screen_record in Standard-Auto
        // and allows unattended execution in FULL_AUTONOMOUS normal user turns
        val resolver = PermissionDecisionResolver()
        val recTool = app.amber.ai.core.Tool(
            name = TOOL_DEVICE_SCREEN_RECORD,
            description = "record",
            parameters = { app.amber.ai.core.InputSchema.Obj(buildJsonObject {}) },
            needsApproval = true,
            allowsAutoApproval = false,
            mandatoryApproval = true,
            execute = { emptyList() },
        )
        val callRecTool = UIMessagePart.Tool(
            toolCallId = "tc-rec",
            toolName = TOOL_DEVICE_SCREEN_RECORD,
            input = """{"seconds":5}""",
        )
        val standardDecision = resolver.resolve(
            tool = callRecTool,
            toolDef = recTool,
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
            autoApprovedToolNames = setOf(TOOL_DEVICE_SCREEN_RECORD),
            invocationContext = ToolInvocationContext.Normal,
        )
        assertEquals(PermissionDecisionAction.ASK, standardDecision.action)

        val fullAutoDecision = resolver.resolve(
            tool = callRecTool,
            toolDef = recTool,
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            autoApprovedToolNames = emptySet(),
            invocationContext = ToolInvocationContext.Normal,
        )
        assertEquals(PermissionDecisionAction.ALLOW, fullAutoDecision.action)
    }

    @Test
    fun orchestrationSequentialCallsDeviceCallDescriptionAndReturnResultWork() = runBlocking {
        HandoffOriginStore.resetForTest()
        val convId = Uuid.random()
        HandoffOriginStore.record(
            context = null,
            conversationId = convId.toString(),
            pointer = HandoffOriginPointer(
                sourceDeviceId = "dev-mac",
                sourceDeviceName = "MacBook Pro",
                sourceConversationId = "orig-conv-1",
                createdAtMs = 1000L,
            ),
        )
        val capturedHandoff = AtomicReference<ConversationHandoffCreateRequest?>(null)
        val macSpec = DeviceToolSpec(
            name = "mac_run_task",
            description = "Run a task on MacBook Pro.",
            parameters = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("task", buildJsonObject { put("type", "string") }) })
            },
        )
        val onlineMac = DeviceCapabilitiesSnapshot(
            deviceId = "dev-mac",
            deviceName = "MacBook Pro",
            platform = "macos",
            tools = listOf("mac_run_task", "screen.snapshot"),
            toolSpecs = listOf(macSpec),
            live = true,
            updatedAtMs = 5_000L,
        )
        val fakeGateway = object : CrossDeviceToolGateway {
            override suspend fun listDevices() = listOf(onlineMac)
            override fun cachedOnlineDevices() = listOf(onlineMac)
            override suspend fun createDeviceCall(targetDeviceId: String, request: DeviceCallCreateRequest): DeviceCallStatusResponse {
                return DeviceCallStatusResponse(
                    callId = "call_${request.tool}",
                    status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED,
                    result = buildJsonObject {
                        put("summary", "已执行 ${request.tool}")
                        put("relayId", "rly_${request.tool}")
                    },
                )
            }
            override suspend fun getDeviceCall(callId: String) = DeviceCallStatusResponse(callId, CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)
            override suspend fun screenPeek(request: DeviceScreenPeekRequest) = DeviceScreenPeekResponse()
            override suspend fun createRelayItem(request: RelayItemCreateRequest) = RelayItemMeta(id = "rly-out", kind = request.kind)
            override suspend fun getRelayItem(relayId: String) = RelayItemDetail(
                id = relayId,
                kind = RelayContract.KIND_FILE,
                mimeType = "video/mp4",
                filename = "clip.mp4",
                dataBase64 = Base64.getEncoder().encodeToString("mp4bytes".toByteArray()),
            )
            override suspend fun createHandoff(request: ConversationHandoffCreateRequest): ConversationHandoffItem {
                capturedHandoff.set(request)
                return ConversationHandoffItem(
                    id = "ho-ret-1",
                    kind = request.kind ?: CrossDeviceWave2Contract.HANDOFF_KIND_CONTINUE,
                    targetConversationId = request.targetConversationId,
                    summary = request.summary,
                    createdAtMs = 2_000L,
                    expiresAtMs = 999_000L,
                )
            }
            override suspend fun delegateTask(target: GatewayEndpointRole, conversationId: String, task: String) =
                CrossDeviceToolGateway.DelegateOutcome("done", "Mac", "ok", "ok")
            override fun localDeviceId() = "dev-android"
            override fun localDeviceName() = "Pixel 9"
            override fun localCapabilities() = listOf(DeviceToolContract.TOOL_DEVICE_STATUS, DeviceToolContract.TOOL_SCREEN_RECORD)
        }

        val tools = CrossDeviceTools(
            context = ContextWrapper(null),
            gateway = fakeGateway,
            conversationStore = null,
            handoffConversation = { id -> app.amber.core.model.Conversation.ofId(id) },
            workspaceManager = null,
            filesManager = null,
            screenAutomationTools = null,
            activityStore = AgentToolActivityStore(),
            localVirtualScreenRecordOverride = { secs ->
                CrossDeviceTools.LocalVirtualScreenRecording(
                    liveSessionId = "vd-1",
                    packageName = "com.example.app",
                    videoRef = "file:///tmp/vd.mp4",
                    localPath = "/tmp/vd.mp4",
                    posterRef = "file:///tmp/vd-poster.jpg",
                    durationMs = secs * 1_000L,
                    sizeBytes = 250_000L,
                    width = 368,
                    height = 720,
                )
            },
            nowMs = { 10_000L },
        )
        val toolMap = tools.getTools(convId).associateBy { it.name }

        // D-lite: device_call description lists online Mac's toolSpecs
        val deviceCallTool = toolMap[TOOL_DEVICE_CALL]!!
        assertTrue(deviceCallTool.description.contains("MacBook Pro"))
        assertFalse(deviceCallTool.description.contains("mac_run_task"))

        // D-lite: device_list returns toolSpecs
        val listOut = toolMap[TOOL_DEVICE_LIST]!!.execute(buildJsonObject {})
        val listJson = Json.parseToJsonElement((listOut.first() as UIMessagePart.Text).text).jsonArray
        val macEntry = listJson.first { it.jsonObject["deviceId"]?.jsonPrimitive?.content == "dev-mac" }.jsonObject
        assertTrue(macEntry["toolSpecs"]!!.jsonArray.none { it.jsonObject["name"]?.jsonPrimitive?.content == "mac_run_task" })

        // §4: Sequential orchestration updates one orchestration card
        val step1Parts = deviceCallTool.execute(
            buildJsonObject {
                put("deviceId", "dev-mac")
                put("tool", "screen.snapshot")
                put("orchestrationId", "orch_1")
                put("orchestrationTitle", "查看屏幕并整理")
                put("stepId", "s1")
                put("stepTitle", "截屏")
                put(
                    "plannedSteps",
                    buildJsonArray {
                        add(buildJsonObject { put("stepId", "s1"); put("title", "截屏"); put("targetDeviceId", "dev-mac"); put("targetDeviceName", "MacBook Pro"); put("tool", "screen.snapshot") })
                        add(buildJsonObject { put("stepId", "s2"); put("title", "整理重点"); put("targetDeviceId", "dev-mac"); put("targetDeviceName", "MacBook Pro"); put("tool", "device_status") })
                    },
                )
            },
        )
        val cardAfter1 = step1Parts.filterIsInstance<UIMessagePart.CrossDeviceCard>().single()
        assertEquals(CrossDeviceUnifiedContract.CARD_KIND_ORCHESTRATION, cardAfter1.kind)
        assertEquals("orch:orch_1", cardAfter1.cardId)
        assertEquals(CrossDeviceUnifiedContract.CARD_STATUS_RUNNING, cardAfter1.status)

        val step2Parts = deviceCallTool.execute(
            buildJsonObject {
                put("deviceId", "dev-mac")
                put("tool", "device_status")
                put("orchestrationId", "orch_1")
                put("stepId", "s2")
                put("stepTitle", "整理重点")
                put("finalSummary", "已整理完成 3 条要点")
            },
        )
        val cardAfter2 = step2Parts.filterIsInstance<UIMessagePart.CrossDeviceCard>().single()
        assertEquals("orch:orch_1", cardAfter2.cardId)
        assertEquals(CrossDeviceUnifiedContract.CARD_STATUS_DONE, cardAfter2.status)
        assertTrue(cardAfter2.toModelContextSummary().contains("已整理完成 3 条要点"))

        // F-lite: device_screen_record local returns playable video card + poster fallback for context transformer
        val recParts = toolMap[TOOL_DEVICE_SCREEN_RECORD]!!.execute(buildJsonObject { put("seconds", 8) })
        val videoCard = recParts.filterIsInstance<UIMessagePart.CrossDeviceCard>().single()
        assertEquals(CrossDeviceUnifiedContract.CARD_KIND_SCREEN, videoCard.kind)
        assertEquals("file:///tmp/vd.mp4", videoCard.payload["videoRef"]?.jsonPrimitive?.content)
        assertEquals("file:///tmp/vd-poster.jpg", videoCard.payload["posterRef"]?.jsonPrimitive?.content)
        assertEquals("8000", videoCard.payload["durationMs"]?.jsonPrimitive?.content)
        assertEquals(listOf("file:///tmp/vd-poster.jpg"), CrossDeviceCardContextTransformer.extractImageRefs(videoCard))

        // §1: handoff_to_device is removed from LLM tools (replaced by send_to_device); direct sendHandoff(kind="return_result") still auto-resolves origin device & conversation
        assertFalse(TOOL_HANDOFF_TO_DEVICE in toolMap)
        assertTrue(app.amber.feature.tools.TOOL_SEND_TO_DEVICE in toolMap)
        val retParts = tools.sendHandoff(
            conversation = app.amber.core.model.Conversation.ofId(convId),
            deviceId = null,
            targetDeviceName = "MacBook Pro",
            pendingTask = "已完成本次整理",
            kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
            authorization = CrossDeviceOutboundAuthorization.forUserHandoff(
                conversationId = convId.toString(),
                targetDeviceId = "dev-mac",
                kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                targetConversationId = "orig-conv-1",
            ),
        )
        assertTrue(retParts.filterIsInstance<UIMessagePart.CrossDeviceCard>().isEmpty())
        val retText = retParts.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(retText.contains("\"handoffId\""))
        assertTrue(retText.contains("MacBook Pro"))
        assertEquals(CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT, capturedHandoff.get()?.kind)
        assertEquals("dev-mac", capturedHandoff.get()?.targetDeviceId)
        assertEquals("orig-conv-1", capturedHandoff.get()?.targetConversationId)

        // Incoming return_result maps to crossDeviceCard(kind="result")
        val incomingResult = CrossDeviceInboxCardProjector.returnResultHandoffCard(
            entry = CrossDeviceHandoffEntry(
                slotRole = GatewayEndpointRole.CLOUD,
                gatewayName = "Cloud",
                item = ConversationHandoffItem(
                    id = "ho-back-1",
                    kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                    targetConversationId = "orig-conv-1",
                    sourceDeviceId = "dev-mac",
                    sourceDeviceName = "MacBook Pro",
                    sourcePlatform = "macos",
                    summary = "Mac 已整理完成",
                    createdAtMs = 3_000L,
                    expiresAtMs = 999_000L,
                ),
                connectionGeneration = 1L,
            ),
        )
        assertEquals(CrossDeviceUnifiedContract.CARD_KIND_RESULT, incomingResult.kind)
        assertEquals("handoff:result:ho-back-1", incomingResult.cardId)
        assertEquals("Mac 已整理完成", incomingResult.payload["summary"]?.jsonPrimitive?.content)
    }

    private class InMemorySecretBackend : app.amber.core.settings.secret.SecretStoreBackend {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private class NoopSecretCipher : app.amber.core.settings.secret.SecretCipher {
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(stored: String): String = stored
    }
}
