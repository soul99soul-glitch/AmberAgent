package app.amber.feature.macgateway

import android.app.Application
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.transformers.CrossDeviceCardContextTransformer
import app.amber.core.ai.transformers.TransformerContext
import app.amber.core.ai.transformers.toTransformerSettings
import app.amber.core.automation.AccessibilityController
import app.amber.core.automation.ScreenOcrEngine
import app.amber.core.automation.ScreenOcrMode
import app.amber.core.automation.ScreenOcrObservation
import app.amber.core.automation.ScreenSnapshot
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.PhoneDisplayMode
import app.amber.core.automation.display.PhoneDisplaySession
import app.amber.core.automation.display.VirtualDisplayLastFrameCache
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.settings.Settings
import app.amber.core.settings.secret.SecretStore
import app.amber.core.utils.JsonInstant
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.tools.ScreenOperationOwner
import app.amber.feature.tools.CrossDeviceOutboundAuthorization
import app.amber.feature.tools.CrossDeviceToolGateway
import app.amber.feature.tools.CrossDeviceTools
import app.amber.feature.tools.SharedScreenDisplay
import app.amber.feature.tools.SharedScreenDisplays
import app.amber.feature.tools.TOOL_DELEGATE_TO
import app.amber.feature.tools.TOOL_DEVICE_CALL
import app.amber.feature.tools.TOOL_DEVICE_LIST
import app.amber.feature.tools.TOOL_DEVICE_SCREEN_SNAPSHOT
import app.amber.feature.tools.TOOL_DEVICE_SEND_FILE
import app.amber.feature.tools.TOOL_HANDOFF_TO_DEVICE
import app.amber.feature.tools.TOOL_SEND_TO_DEVICE
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.serialization.encodeToString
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrossDeviceUnifiedP0Test {
    private val wireJson = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SharedScreenDisplays.resetForTest()
        VirtualDisplayRunRegistry.clearForTest()
        VirtualDisplayLastFrameCache.clearForTest()
    }

    @After
    fun tearDown() {
        SharedScreenDisplays.resetForTest()
        VirtualDisplayRunRegistry.clearForTest()
        VirtualDisplayLastFrameCache.clearForTest()
        Dispatchers.resetMain()
    }

    // -----------------------------------------------------------------------
    // 1. Contract §2 Wire Protocol + 404 Degradation
    // -----------------------------------------------------------------------

    @Test
    fun unifiedCloudEndpointsRoundTripWithFrozenContractFields() = runBlocking {
        val requests = CopyOnWriteArrayList<Triple<String, String, String>>()
        var approvalReceipt = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val pathWithQuery = exchange.requestURI.rawPath +
                (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            val reqBody = exchange.requestBody.bufferedReader().readText()
            requests += Triple(exchange.requestMethod, pathWithQuery, reqBody)

            val (status, body) = when {
                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/devices/mac-1/calls" ->
                    200 to """{"callId":"call-42","status":"completed","result":{"ok":true,"text":"hello from mac"},"error":null}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/devices/calls/call-42" ->
                    200 to """{"callId":"call-42","status":"completed","result":{"ok":true},"error":null}"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/devices/screen-peek" ->
                    200 to """{"status":"ok","deviceId":"mac-1","deviceName":"Mac Studio","relayId":"rel-screen-1","width":1280,"height":720}"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/approvals/item/resolve" ->
                    200 to approvalReceipt

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/handoff" ->
                    201 to """{"id":"ho-p0","sourceConversationId":"conv-1","sourceDeviceId":"android-1","sourceDeviceName":"Xiaomi 17","sourcePlatform":"android","title":"跨端调试","summary":"测试完整上下文接力","messages":[{"role":"user","text":"帮我看日志"},{"role":"assistant","text":"已定位"}],"pendingTask":"继续修复","createdAtMs":10000,"expiresAtMs":910000}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/cross-device/inbox" ->
                    200 to """{"now":20000,"approvals":[{"id":"apr-10","kind":"tool_approval","toolCallId":"tc-1","toolName":"shell","detail":"执行部署","highRisk":true,"riskLevel":"L3","requiresLocalApproval":true,"sourceDeviceId":"mac-1","sourcePlatform":"macos","createdAtMs":19000,"expiresAtMs":9999999999999}],"handoffs":[{"id":"ho-in-1","sourceDeviceId":"mac-1","sourceDeviceName":"Mac Studio","sourcePlatform":"macos","title":"Mac 接力","summary":"查到关键日志","messages":[{"role":"user","text":"看日志"},{"role":"assistant","text":"找到了"}],"createdAtMs":19500,"expiresAtMs":9999999999999}],"relayItems":[{"id":"rel-pdf","kind":"file","sourceDeviceId":"mac-1","sourceDeviceName":"Mac Studio","sourcePlatform":"macos","mimeType":"application/pdf","filename":"spec.pdf","byteSize":10240,"createdAtMs":19600,"expiresAtMs":9999999999999}],"callReceipts":[{"callId":"call-42","targetDeviceId":"mac-1","targetDeviceName":"Mac Studio","tool":"mac_run_task","status":"completed","summary":"桌面截图已完成","createdAtMs":19700}]}"""

                else -> 404 to """{"error":"not_found"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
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
                token = "tok-p0",
                scheme = "http",
            )

            // §2.1 createDeviceCall & getDeviceCall
            val createdCall = client.createDeviceCall(
                targetDeviceId = "mac-1",
                request = DeviceCallCreateRequest(
                    tool = "mac_run_task",
                    arguments = buildJsonObject { put("task", "ping") },
                    waitSeconds = 15,
                    conversationId = "conv-1",
                ),
            )
            assertEquals("call-42", createdCall.callId)
            assertEquals("completed", createdCall.status)
            assertNull(createdCall.error)

            val polledCall = client.getDeviceCall("call-42")
            assertEquals("call-42", polledCall.callId)

            // §2.2 screen-peek with uploadToRelay=true
            val peek = client.screenPeek(DeviceScreenPeekRequest(deviceId = "mac-1", uploadToRelay = true))
            assertEquals("rel-screen-1", peek.relayId)
            val peekReqJson = wireJson.parseToJsonElement(requests[2].third).jsonObject
            assertEquals("mac-1", peekReqJson["deviceId"]?.jsonPrimitive?.content)
            assertEquals("true", peekReqJson["uploadToRelay"]?.jsonPrimitive?.content)

            // §2.3 handoff with full messages (up to 30) & 800-char summary & pendingTask
            val longSummary = "摘".repeat(900)
            val thirtyFiveMsgs = (1..35).map { i -> HandoffMessageItem(role = if (i % 2 == 1) "user" else "assistant", text = "msg-$i") }
            val handoff = client.createHandoff(
                ConversationHandoffCreateRequest(
                    targetDeviceId = "mac-1",
                    sourceDeviceName = "Xiaomi 17",
                    sourceConversationId = "conv-1",
                    title = "跨端调试",
                    summary = longSummary,
                    messages = thirtyFiveMsgs,
                    pendingTask = "继续修复",
                ),
            )
            assertEquals("ho-p0", handoff.id)
            assertEquals(2, handoff.resolvedMessages().size)
            val handoffReqJson = wireJson.parseToJsonElement(requests[3].third).jsonObject
            assertEquals(800, handoffReqJson["summary"]?.jsonPrimitive?.content?.length)
            assertEquals(30, handoffReqJson["messages"]?.jsonArray?.size)
            assertEquals("msg-6", handoffReqJson["messages"]?.jsonArray?.first()?.jsonObject?.get("text")?.jsonPrimitive?.content)
            assertEquals("继续修复", handoffReqJson["pendingTask"]?.jsonPrimitive?.content)

            // §2.4 unified inbox
            val inbox = client.getCrossDeviceInbox(sinceMs = 1000L)
            assertEquals(20000L, inbox.now)
            assertEquals(1, inbox.approvals.size)
            assertEquals(1, inbox.handoffs.size)
            assertEquals(1, inbox.relayItems.size)
            assertEquals(1, inbox.callReceipts.size)
            assertTrue(requests[4].second.contains("since=1000"))

            suspend fun receipt(id: String, status: String, resolved: Boolean): ApprovalResolveResponse {
                approvalReceipt = buildJsonObject {
                    put("id", id)
                    put("status", status)
                    put("resolved", resolved)
                }.toString()
                return client.resolvePendingApproval("item", ApprovalResolveRequest("approve"))
            }
            assertTrue(receipt("item", "suspended", false).isAwaitingOrSuspended)
            assertEquals("failed", receipt("item", "failed", false).status)
            assertTrue(receipt("item", "rejected", true).isDeniedOrRejected)
            assertTrue(runCatching { receipt("other", "suspended", false) }.exceptionOrNull() is MacGatewayException.InvalidResponse)
            assertTrue(runCatching { receipt("item", "unknown", false) }.exceptionOrNull() is MacGatewayException.InvalidResponse)
            assertTrue(runCatching { receipt("item", "approved", false) }.exceptionOrNull() is MacGatewayException.InvalidResponse)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun repositoryDegradesGracefullyOn404WithoutThrowing() = runBlocking {
        val tempDir = Files.createTempDirectory("xdev-404-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val inboxCalls = AtomicInteger(0)
        val approvalsFallbackCalls = AtomicInteger(0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath
            val (status, body) = when {
                exchange.requestMethod == "POST" && path == "/v1/pair" ->
                    200 to """{"deviceId":"android-1","token":"tok-404","gatewayId":"gw-old","gatewayName":"Old Cloud"}"""
                exchange.requestMethod == "GET" && path == "/v1/status" ->
                    200 to """{"gateway":{"id":"gw-old","name":"Old Cloud"},"device":{"id":"android-1","name":"Android","pushRegistered":false},"serverTime":1000.0,"sessions":[]}"""
                exchange.requestMethod == "GET" && path == "/v2/cross-device/inbox" -> {
                    inboxCalls.incrementAndGet()
                    404 to """{"error":"not_found"}"""
                }
                exchange.requestMethod == "GET" && path == "/v2/approvals/pending" -> {
                    approvalsFallbackCalls.incrementAndGet()
                    200 to """{"items":[],"serverTimeMs":1000}"""
                }
                exchange.requestMethod == "GET" && path == "/v2/handoff/latest" ->
                    200 to """{"items":[],"serverTimeMs":1000}"""
                exchange.requestMethod == "GET" && path == "/v2/relay/items" ->
                    404 to """{"error":"not_found"}"""
                exchange.requestMethod == "POST" && path == "/v2/devices/screen-peek" ->
                    404 to """{"error":"not_found"}"""
                exchange.requestMethod == "POST" && path == "/v2/devices/mac-1/calls" ->
                    404 to """{"error":"not_found"}"""
                else -> 404 to """{"error":"not_found"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
                File(tempDir, "prefs.preferences_pb")
            }
            val repo = MacGatewayRepository(
                context = org.robolectric.RuntimeEnvironment.getApplication(),
                appScope = scope,
                secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher()),
                dataStore = dataStore,
                clientFactory = { conn, token ->
                    MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, token, scheme = "http", endpointRole = conn.role)
                },
            )
            repo.pair(
                MacGatewayPairingPayload(
                    v = 1,
                    id = "gw-old",
                    name = "Old Cloud",
                    addrs = listOf("127.0.0.1"),
                    port = server.address.port,
                    fp = "fp-old",
                    s = "sec",
                    role = GatewayEndpointRole.CLOUD,
                ),
            )
            val cloud = repo.slot(GatewayEndpointRole.CLOUD)

            // 1. /v2/cross-device/inbox returns 404 -> degrades silently & falls back without throwing
            val firstPoll = cloud.pollCrossDeviceInbox()
            assertNotNull(firstPoll)
            assertFalse(cloud.crossDeviceFeatures.value.inboxSupported)
            assertFalse(cloud.crossDeviceFeatures.value.relaySupported)
            assertTrue(approvalsFallbackCalls.get() >= 1)
            val callsAfterFirst = inboxCalls.get()

            // Subsequent poll skips /v2/cross-device/inbox once 404 was observed
            cloud.pollCrossDeviceInbox()
            assertEquals(callsAfterFirst, inboxCalls.get())

            // 2. /v2/devices/screen-peek returns 404 -> marks screenPeekSupported = false
            val peekFailed = runCatching {
                cloud.screenPeek(DeviceScreenPeekRequest(deviceId = "mac-1"))
            }.exceptionOrNull()
            assertTrue(peekFailed is MacGatewayException.NotFound)
            assertFalse(cloud.crossDeviceFeatures.value.screenPeekSupported)

            // 3. /v2/devices/{id}/calls returns 404 -> marks deviceCallsSupported = false
            val callFailed = runCatching {
                cloud.createDeviceCall("mac-1", DeviceCallCreateRequest(tool = "mac_run_task"))
            }.exceptionOrNull()
            assertTrue(callFailed is MacGatewayException.NotFound)
            assertFalse(cloud.crossDeviceFeatures.value.deviceCallsSupported)
        } finally {
            scope.cancel()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    // -----------------------------------------------------------------------
    // 2. Contract §3 Unified Agent Tools (all 6 tools + 404 degradation)
    // -----------------------------------------------------------------------

    @Test
    fun allSixUnifiedCrossDeviceToolsMatchContractSchemaAndReturnCards() = runBlocking {
        val tempDir = Files.createTempDirectory("xdev-tools-test").toFile()
        try {
            val sampleImageBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val fakeGateway = FakeCrossDeviceToolGateway(
                remoteDevices = listOf(
                    DeviceCapabilitiesSnapshot(
                        deviceId = "mac-studio-1",
                        deviceName = "Mac Studio",
                        platform = "macos",
                        tools = listOf("screen.snapshot", "mac_run_task"),
                        live = true,
                        updatedAtMs = 50_000L,
                    ),
                ),
                relayDownloadById = mapOf(
                    "rel-screen-9" to RelayItemDetail(
                        id = "rel-screen-9",
                        kind = RelayContract.KIND_IMAGE,
                        sourceDeviceId = "mac-studio-1",
                        sourceDeviceName = "Mac Studio",
                        sourcePlatform = "macos",
                        mimeType = "image/jpeg",
                        filename = "mac-desktop.jpg",
                        dataBase64 = Base64.getEncoder().encodeToString(sampleImageBytes),
                    ),
                ),
            )
            val context = object : ContextWrapper(null) {
                override fun getCacheDir(): File = tempDir
            }
            val convId = Uuid.random()
            val tools = CrossDeviceTools(
                context = context,
                gateway = fakeGateway,
                conversationStore = null,
                handoffConversation = { id -> app.amber.core.model.Conversation.ofId(id) },
                workspaceManager = null,
                filesManager = null,
                screenAutomationTools = null,
                activityStore = AgentToolActivityStore(),
                localVirtualScreenCaptureOverride = {
                    CrossDeviceTools.LocalVirtualScreenShot(
                        liveSessionId = "vd-session-any",
                        packageName = "com.example.app",
                        imageRef = "file://${File(tempDir, "vd-frame.jpg").absolutePath}",
                        width = 1080,
                        height = 2400,
                    )
                },
                nowMs = { 100_000L },
            ).getTools(conversationId = convId)

            assertEquals(
                setOf(
                    TOOL_DEVICE_LIST,
                    app.amber.feature.tools.TOOL_WATCH_VIDEO,
                    TOOL_SEND_TO_DEVICE,
                    TOOL_DEVICE_CALL,
                    TOOL_DEVICE_SCREEN_SNAPSHOT,
                    app.amber.feature.tools.TOOL_DEVICE_SCREEN_RECORD,
                    TOOL_DEVICE_SEND_FILE,
                    TOOL_DELEGATE_TO,
                ),
                tools.map { it.name }.toSet(),
            )
            assertFalse(tools.any { it.name == TOOL_HANDOFF_TO_DEVICE })
            val byName = tools.associateBy { it.name }
            assertTrue(byName.getValue(TOOL_DEVICE_SEND_FILE).description.contains(TOOL_SEND_TO_DEVICE))
            assertTrue(byName.getValue(TOOL_DEVICE_CALL).description.contains(TOOL_SEND_TO_DEVICE))

            // 1. device_list (no approval)
            assertFalse(byName.getValue(TOOL_DEVICE_LIST).needsApproval)
            val listOut = byName.getValue(TOOL_DEVICE_LIST).execute(JsonObject(emptyMap()))
            val listArr = wireJson.parseToJsonElement((listOut.first() as UIMessagePart.Text).text).jsonArray
            assertEquals(2, listArr.size)
            val macEntry = listArr.first { it.jsonObject["deviceId"]?.jsonPrimitive?.content == "mac-studio-1" }.jsonObject
            assertEquals("Mac Studio", macEntry["name"]?.jsonPrimitive?.content)
            assertEquals("macos", macEntry["platform"]?.jsonPrimitive?.content)
            assertEquals("true", macEntry["online"]?.jsonPrimitive?.content)
            assertTrue(macEntry["capabilities"]!!.jsonArray.any { it.jsonPrimitive.content == "screen.snapshot" })

            // 2. device_call (success + 404 degradation)
            val deviceStatus = buildJsonObject {
                put("deviceId", "mac-studio-1")
                put("tool", "device_status")
            }
            val callOut = byName.getValue(TOOL_DEVICE_CALL).execute(deviceStatus)
            val callJson = wireJson.parseToJsonElement((callOut.first() as UIMessagePart.Text).text).jsonObject
            assertEquals("call-1", callJson["callId"]?.jsonPrimitive?.content)
            assertEquals("completed", callJson["status"]?.jsonPrimitive?.content)

            fakeGateway.failDeviceCallWith404 = true
            val call404Out = byName.getValue(TOOL_DEVICE_CALL).execute(deviceStatus)
            val call404Json = wireJson.parseToJsonElement((call404Out.first() as UIMessagePart.Text).text).jsonObject
            assertEquals("failed", call404Json["status"]?.jsonPrimitive?.content)
            assertEquals("unsupported", call404Json["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

            // 3. device_screen_snapshot (empty deviceId -> local live screen card; non-empty -> remote screen card)
            assertTrue(byName.getValue(TOOL_DEVICE_SCREEN_SNAPSHOT).mandatoryApproval)
            val localSnapOut = byName.getValue(TOOL_DEVICE_SCREEN_SNAPSHOT).execute(JsonObject(emptyMap()))
            val localCard = localSnapOut.filterIsInstance<UIMessagePart.CrossDeviceCard>().single()
            assertEquals(CrossDeviceUnifiedContract.CARD_KIND_SCREEN, localCard.kind)
            assertEquals("vd-session-any", localCard.payload["liveSessionId"]?.jsonPrimitive?.content)
            assertTrue(localSnapOut.any { it is UIMessagePart.Image })

            val remoteSnapOut = byName.getValue(TOOL_DEVICE_SCREEN_SNAPSHOT).execute(
                buildJsonObject { put("deviceId", "mac-studio-1") },
            )
            // Spec §5.2: remote screen snapshot passes the image to the model without inserting a heavy screen card.
            assertTrue(remoteSnapOut.filterIsInstance<UIMessagePart.CrossDeviceCard>().isEmpty())
            val remoteImage = remoteSnapOut.filterIsInstance<UIMessagePart.Image>().single()
            assertTrue(remoteImage.url.startsWith("file://"))

            // 4. send_to_device (requires host outbound authorization, defaults to message-only without history, returns roundtripId)
            assertTrue(byName.getValue(TOOL_SEND_TO_DEVICE).needsApproval)
            val sendOut = kotlinx.coroutines.withContext(
                CrossDeviceOutboundAuthorization.forSendToDevice(
                    conversationId = convId.toString(),
                    targetDeviceId = "mac-studio-1",
                ),
            ) {
                byName.getValue(TOOL_SEND_TO_DEVICE).execute(
                    buildJsonObject {
                        put("deviceId", "mac-studio-1")
                        put("message", "帮我查一下明天北京天气")
                    },
                )
            }
            assertTrue(sendOut.filterIsInstance<UIMessagePart.CrossDeviceCard>().isEmpty())
            val sendJson = wireJson.parseToJsonElement(
                sendOut.filterIsInstance<UIMessagePart.Text>().single().text,
            ).jsonObject
            assertEquals("true", sendJson["ok"]?.jsonPrimitive?.content)
            assertEquals("ho-out-1", sendJson["handoffId"]?.jsonPrimitive?.content)
            assertTrue(sendJson["roundtripId"]?.jsonPrimitive?.content.orEmpty().startsWith("rt_"))
            assertEquals("mac-studio-1", sendJson["targetDeviceId"]?.jsonPrimitive?.content)
            assertEquals("Mac Studio", sendJson["targetDeviceName"]?.jsonPrimitive?.content)
            assertEquals("true", sendJson["awaitingReply"]?.jsonPrimitive?.content)
            val wireReq = requireNotNull(fakeGateway.lastHandoffRequest)
            assertTrue(wireReq.autoReturn)
            assertEquals(CrossDeviceWave2Contract.HANDOFF_KIND_CONTINUE, wireReq.kind)
            assertEquals(null, wireReq.continuity)
            assertEquals(null, wireReq.recentMessages)
            assertEquals(listOf("帮我查一下明天北京天气"), wireReq.messages?.map { it.text })

            // 5. delegate_to (narrowed to cloud only, requires host outbound authorization, returns structured result without card)
            assertTrue(byName.getValue(TOOL_DELEGATE_TO).needsApproval)
            val delegateOut = kotlinx.coroutines.withContext(
                CrossDeviceOutboundAuthorization.forDelegate(
                    conversationId = convId.toString(),
                    target = "cloud",
                ),
            ) {
                byName.getValue(TOOL_DELEGATE_TO).execute(
                    buildJsonObject {
                        put("target", "cloud")
                        put("task", "巡检今晚邮件")
                    },
                )
            }
            assertTrue(delegateOut.filterIsInstance<UIMessagePart.CrossDeviceCard>().isEmpty())
            val delegateJson = wireJson.parseToJsonElement(
                delegateOut.filterIsInstance<UIMessagePart.Text>().single().text,
            ).jsonObject
            assertEquals("云端", delegateJson["targetLabel"]?.jsonPrimitive?.content)
            assertEquals("桌面截图已完成", delegateJson["summary"]?.jsonPrimitive?.content)
            val macDelegateError = runCatching {
                kotlinx.coroutines.withContext(
                    CrossDeviceOutboundAuthorization.forDelegate(convId.toString(), "mac"),
                ) {
                    byName.getValue(TOOL_DELEGATE_TO).execute(
                        buildJsonObject {
                            put("target", "mac")
                            put("task", "整理桌面")
                        },
                    )
                }
            }.exceptionOrNull()
            assertTrue("delegate_to must reject target=mac", macDelegateError != null)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sendToDeviceHandlesSingleDeviceAutoResolveMultiDeviceErrorAndOptionalContext() = runBlocking {
        val convId = Uuid.random()
        val historyConv = app.amber.core.model.Conversation.ofId(convId).copy(
            title = "周末计划",
            messageNodes = List(8) { index ->
                app.amber.core.model.MessageNode.of(UIMessage.user("历史问题 $index"))
            },
        )
        val singlePeerGateway = FakeCrossDeviceToolGateway(
            remoteDevices = listOf(
                DeviceCapabilitiesSnapshot(
                    deviceId = "iphone-18-pro",
                    deviceName = "iPhone 18 Pro",
                    platform = "ios",
                    live = true,
                ),
            ),
        )
        val singleTools = CrossDeviceTools(
            context = ContextWrapper(null),
            gateway = singlePeerGateway,
            conversationStore = null,
            handoffConversation = { id -> historyConv.takeIf { it.id == id } },
            workspaceManager = null,
            filesManager = null,
            screenAutomationTools = null,
            activityStore = AgentToolActivityStore(),
        ).getTools(convId).associateBy { it.name }

        // Omitting deviceId auto-selects the sole paired device & includeContext=true attaches recent history + continuity
        val withCtxOut = kotlinx.coroutines.withContext(
            CrossDeviceOutboundAuthorization.forSendToDevice(conversationId = convId.toString(), targetDeviceId = null),
        ) {
            singleTools.getValue(TOOL_SEND_TO_DEVICE).execute(
                buildJsonObject {
                    put("message", "把刚才讨论的周末计划接着整理成清单")
                    put("includeContext", true)
                },
            )
        }
        val withCtxJson = wireJson.parseToJsonElement(
            withCtxOut.filterIsInstance<UIMessagePart.Text>().single().text,
        ).jsonObject
        assertEquals("true", withCtxJson["ok"]?.jsonPrimitive?.content)
        assertEquals("iphone-18-pro", withCtxJson["targetDeviceId"]?.jsonPrimitive?.content)
        val ctxReq = requireNotNull(singlePeerGateway.lastHandoffRequest)
        assertTrue(ctxReq.autoReturn)
        assertTrue(ctxReq.continuity != null)
        assertEquals(7, ctxReq.messages?.size)
        assertEquals("历史问题 2", ctxReq.messages?.first()?.text)
        assertEquals("把刚才讨论的周末计划接着整理成清单", ctxReq.messages?.last()?.text)
        assertEquals("user", ctxReq.messages?.last()?.role)

        assertFalse("message" in withCtxJson)
        val registry = app.amber.feature.voice.VoiceCallRuntimeRegistry
        registry.activate(convId.toString())
        try {
            val voiceTools = singleTools.keys
            assertTrue(voiceTools.containsAll(listOf("send_to_device", "device_list", "device_call")))
            val spoken = kotlinx.coroutines.withContext(
                CrossDeviceOutboundAuthorization.forSendToDevice(conversationId = convId.toString(), targetDeviceId = null),
            ) {
                singleTools.getValue(TOOL_SEND_TO_DEVICE).execute(buildJsonObject { put("message", "继续整理") })
            }
            val receipt = wireJson.parseToJsonElement(spoken.filterIsInstance<UIMessagePart.Text>().single().text).jsonObject
            assertEquals("true", receipt["awaitingReply"]?.jsonPrimitive?.content)
            assertTrue(receipt.getValue("message").jsonPrimitive.content.contains("自动推送到当前通话"))
        } finally {
            registry.deactivate(convId.toString())
        }

        // Multiple paired devices + omitted deviceId -> friendly device list error without uploading
        val multiPeerGateway = FakeCrossDeviceToolGateway(
            remoteDevices = listOf(
                DeviceCapabilitiesSnapshot(deviceId = "iphone-1", deviceName = "iPhone", platform = "ios", live = true),
                DeviceCapabilitiesSnapshot(deviceId = "mac-1", deviceName = "MacBook Pro", platform = "macos", live = false),
            ),
        )
        val multiTools = CrossDeviceTools(
            context = ContextWrapper(null),
            gateway = multiPeerGateway,
            conversationStore = null,
            handoffConversation = { null },
            workspaceManager = null,
            filesManager = null,
            screenAutomationTools = null,
            activityStore = AgentToolActivityStore(),
        ).getTools(convId).associateBy { it.name }

        val ambiguousOut = kotlinx.coroutines.withContext(
            CrossDeviceOutboundAuthorization.forSendToDevice(conversationId = convId.toString(), targetDeviceId = null),
        ) {
            multiTools.getValue(TOOL_SEND_TO_DEVICE).execute(
                buildJsonObject { put("message", "你好") },
            )
        }
        val ambiguousJson = wireJson.parseToJsonElement(
            ambiguousOut.filterIsInstance<UIMessagePart.Text>().single().text,
        ).jsonObject
        assertEquals("false", ambiguousJson["ok"]?.jsonPrimitive?.content)
        assertEquals("target_device_unresolved", ambiguousJson["error"]?.jsonPrimitive?.content)
        assertEquals(2, ambiguousJson["devices"]?.jsonArray?.size)
        assertEquals(null, multiPeerGateway.lastHandoffRequest)

        multiPeerGateway.failDeviceLookup = true
        val unavailable = kotlinx.coroutines.withContext(
            CrossDeviceOutboundAuthorization.forSendToDevice(conversationId = convId.toString()),
        ) {
            multiTools.getValue(TOOL_SEND_TO_DEVICE).execute(
                buildJsonObject { put("message", "网络故障时不要猜设备") },
            )
        }
        val unavailableJson = wireJson.parseToJsonElement(
            unavailable.filterIsInstance<UIMessagePart.Text>().single().text,
        ).jsonObject
        assertEquals("false", unavailableJson["ok"]?.jsonPrimitive?.content)
        assertEquals(null, multiPeerGateway.lastHandoffRequest)
    }

    // -----------------------------------------------------------------------
    // 3. Contract §4 Card Persistence & Context Readability
    // -----------------------------------------------------------------------

    @Test
    fun allFiveCrossDeviceCardKindsRoundTripThroughJsonAndAreReadableByLocalAgent() = runBlocking {
        val cards = listOf(
            UIMessagePart.CrossDeviceCard(
                kind = "screen",
                cardId = "c-screen",
                sourceDeviceId = "android-1",
                sourceDeviceName = "Xiaomi 17",
                title = "本机虚拟屏",
                status = "running",
                createdAt = 1_000L,
                payload = buildJsonObject {
                    put("liveSessionId", "vd-1")
                    put("imageRef", "file:///tmp/frame.jpg")
                },
            ),
            UIMessagePart.CrossDeviceCard(
                kind = "result",
                cardId = "c-result",
                sourceDeviceId = "mac-1",
                sourceDeviceName = "Mac",
                title = "Mac 执行结果",
                status = "done",
                createdAt = 2_000L,
                payload = buildJsonObject {
                    put("targetLabel", "Mac")
                    put("summary", "桌面截图完成")
                    put("detailText", "已截取 Mac 桌面，窗口包含终端与 Xcode")
                    put(
                        "attachments",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("mimeType", "image/jpeg")
                                    put("localPath", "file:///tmp/mac-shot.jpg")
                                    put("name", "desktop.jpg")
                                },
                            )
                        },
                    )
                },
            ),
            UIMessagePart.CrossDeviceCard(
                kind = "file",
                cardId = "c-file",
                sourceDeviceId = "mac-1",
                sourceDeviceName = "Mac Studio",
                title = "report.pdf",
                status = "done",
                createdAt = 3_000L,
                payload = buildJsonObject {
                    put("name", "report.pdf")
                    put("mimeType", "application/pdf")
                    put("sizeBytes", 20480L)
                    put("relayId", "rel-1")
                },
            ),
            UIMessagePart.CrossDeviceCard(
                kind = "approval",
                cardId = "c-approval",
                sourceDeviceId = "mac-1",
                sourceDeviceName = "Mac",
                title = "来自 Mac 的确认",
                status = "pending",
                createdAt = 4_000L,
                payload = buildJsonObject {
                    put("requestId", "apr-1")
                    put("actionSummary", "删除临时构建目录")
                    put("riskLevel", "L3")
                    put("expiresAt", 9_000L)
                },
            ),
            UIMessagePart.CrossDeviceCard(
                kind = "handoff",
                cardId = "c-handoff",
                sourceDeviceId = "ios-1",
                sourceDeviceName = "iPhone 18 Pro",
                title = "从 iPhone 接力",
                status = "pending",
                createdAt = 5_000L,
                payload = buildJsonObject {
                    put("handoffId", "ho-1")
                    put("direction", "in")
                    put("summary", "刚才讨论到发布计划")
                    put("messageCount", 12)
                },
            ),
        )

        // Exact serialization type discriminator ("crossDeviceCard") & round-trip
        for (card in cards) {
            val encoded = JsonInstant.encodeToString<UIMessagePart>(card)
            assertTrue(encoded.contains("\"type\":\"crossDeviceCard\""))
            val decoded = JsonInstant.decodeFromString<UIMessagePart>(encoded) as UIMessagePart.CrossDeviceCard
            assertEquals(card, decoded)
        }

        // Local Agent context projection via CrossDeviceCardContextTransformer
        val msg = UIMessage(role = MessageRole.ASSISTANT, parts = cards)
        val transformed = CrossDeviceCardContextTransformer.transform(
            ctx = TransformerContext(
                context = ContextWrapper(null),
                model = Model(modelId = "test-model"),
                settings = Settings.dummy().toTransformerSettings(),
            ),
            messages = listOf(msg),
        ).single()

        val projectedText = transformed.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertTrue(projectedText.contains("桌面截图完成"))
        assertTrue(projectedText.contains("report.pdf"))
        assertTrue(projectedText.contains("删除临时构建目录"))
        assertTrue(projectedText.contains("刚才讨论到发布计划"))

        val projectedImages = transformed.parts.filterIsInstance<UIMessagePart.Image>().map { it.url }
        assertTrue("file:///tmp/frame.jpg" in projectedImages)
        assertTrue("file:///tmp/mac-shot.jpg" in projectedImages)
    }

    @Test
    fun inboxCardProjectorBuildsApprovalLocalOnlyHandoffMessagesAndRelayFileCards() {
        val approval = CrossDeviceApprovalEntry(
            slotRole = GatewayEndpointRole.MAC,
            gatewayName = "Mac Studio",
            item = PendingApprovalItem(
                id = "apr-l3",
                toolCallId = "tc-9",
                toolName = "shell_exec",
                detail = "执行高风险命令",
                highRisk = true,
                riskLevel = "L3",
                requiresLocalApproval = true,
                sourceDeviceId = "mac-1",
                sourcePlatform = "macos",
                createdAtMs = 10_000L,
            ),
            connectionGeneration = 1L,
        )
        val approvalCard = CrossDeviceInboxCardProjector.approvalCard(approval)
        assertEquals(CrossDeviceUnifiedContract.CARD_KIND_APPROVAL, approvalCard.kind)
        assertEquals("pending", approvalCard.status)
        assertEquals("true", approvalCard.payload["mustApproveLocally"]?.jsonPrimitive?.content)

        val handoff = CrossDeviceHandoffEntry(
            slotRole = GatewayEndpointRole.CLOUD,
            gatewayName = "Cloud",
            item = ConversationHandoffItem(
                id = "ho-in-99",
                title = "iPhone 排查",
                summary = "查到 2 个问题",
                messages = listOf(
                    HandoffMessageItem(role = "user", text = "帮我看下状态"),
                    HandoffMessageItem(role = "assistant", text = "已确认正常"),
                ),
                pendingTask = "继续验证",
                sourceDeviceId = "ios-1",
                sourceDeviceName = "iPhone 18 Pro",
                sourcePlatform = "ios",
                createdAtMs = 11_000L,
                expiresAtMs = 999_000L,
            ),
            connectionGeneration = 1L,
        )
        val handoffCard = CrossDeviceInboxCardProjector.incomingHandoffCard(handoff)
        assertEquals(CrossDeviceUnifiedContract.CARD_KIND_HANDOFF, handoffCard.kind)
        assertEquals("in", handoffCard.payload["direction"]?.jsonPrimitive?.content)
        assertEquals("2", handoffCard.payload["messageCount"]?.jsonPrimitive?.content)
        assertEquals("继续验证", handoffCard.payload["pendingTask"]?.jsonPrimitive?.content)

        val relayCard = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            RelayItemMeta(
                id = "rel-99",
                kind = RelayContract.KIND_FILE,
                sourceDeviceId = "mac-1",
                sourceDeviceName = "Mac Studio",
                sourcePlatform = "macos",
                mimeType = "application/pdf",
                filename = "design.pdf",
                byteSize = 4096L,
                createdAtMs = 12_000L,
            ),
        )
        assertEquals(CrossDeviceUnifiedContract.CARD_KIND_FILE, relayCard.kind)
        assertEquals("design.pdf", relayCard.payload["name"]?.jsonPrimitive?.content)
        assertEquals("rel-99", relayCard.payload["relayId"]?.jsonPrimitive?.content)
    }

    // -----------------------------------------------------------------------
    // 5. Cloud Review Delta Requirements (2026-12-03 22:30 Changelog)
    // -----------------------------------------------------------------------

    @Test
    fun capabilitiesConsentExplicitlyDeclaresAndRevokesScreenSnapshotWithVirtualScreenToggle() {
        val enabledState = DeviceToolConsentState(enabled = true, virtualScreen = true)
        val enabledMap = enabledState.toConsentMap()
        assertEquals(true, enabledMap[DeviceToolContract.CONSENT_SCREEN_SNAPSHOT])
        assertEquals(true, enabledMap[DeviceToolContract.CONSENT_VIRTUAL_SCREEN])
        assertTrue(DeviceToolContract.TOOL_SCREEN_SNAPSHOT in enabledState.announcedTools())

        val disabledVirtual = enabledState.copy(virtualScreen = false)
        assertEquals(false, disabledVirtual.toConsentMap()[DeviceToolContract.CONSENT_SCREEN_SNAPSHOT])
        assertFalse(DeviceToolContract.TOOL_SCREEN_SNAPSHOT in disabledVirtual.announcedTools())

        val disabledAll = DeviceToolConsentState(enabled = false, virtualScreen = true)
        assertEquals(false, disabledAll.toConsentMap()[DeviceToolContract.CONSENT_SCREEN_SNAPSHOT])
        assertTrue(disabledAll.announcedTools().isEmpty())
    }

    @Test
    fun remoteScreenshotUploadsOnlyToTheCloudBoundRequester() = runBlocking {
        val uploads = mutableListOf<RelayItemCreateRequest>()
        val executor = AndroidDeviceToolExecutor(
            consentProvider = { DeviceToolConsentState(enabled = true, virtualScreen = true) },
            delegate = object : AndroidDeviceToolDelegate {
                override suspend fun readDeviceStatus(isForeground: Boolean) = JsonObject(emptyMap())
                override suspend fun readClipboard(isForeground: Boolean, maxChars: Int) =
                    DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))
                override suspend fun writeClipboard(text: String) =
                    DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))
                override suspend fun searchMedia(type: String, query: String, limit: Int, screenshotsOnly: Boolean) =
                    DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))
                override suspend fun readMedia(
                    path: String,
                    maxEdgePx: Int,
                    uploadToRelay: Boolean,
                    relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
                ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))
                override suspend fun virtualScreenScreenshot(
                    runId: String?,
                    displayId: Int?,
                    maxEdgePx: Int,
                    timeoutMs: Long,
                    relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
                ): DeviceToolExecutionOutcome {
                    relayUploader?.invoke(RelayItemCreateRequest(
                        kind = RelayContract.KIND_IMAGE,
                        mimeType = "image/jpeg",
                        dataBase64 = "AQID",
                    ))
                    return DeviceToolExecutionOutcome(
                        DeviceToolContract.STATUS_OK,
                        buildJsonObject {
                            put("available", true)
                            put("dataBase64", Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)))
                        },
                    )
                }
                override suspend fun virtualScreenRun(
                    args: JsonObject,
                    timeoutMs: Long,
                    relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
                ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))
            },
        )
        val cases = listOf(
            DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT to buildJsonObject { put("uploadToRelay", true) },
            DeviceToolContract.TOOL_SCREEN_SNAPSHOT to buildJsonObject { put("uploadToRelay", true) },
            DeviceToolContract.TOOL_SCREEN_SNAPSHOT to buildJsonObject { put("targetDeviceId", "iphone-requester") },
        )
        cases.forEachIndexed { index, (tool, args) ->
            val result = executor.execute(
                item = DeviceCallPollItem(
                    callId = "call-shot-$index",
                    tool = tool,
                    args = args,
                    deadlineAt = System.currentTimeMillis() + 30_000L,
                ),
                relayUploader = {
                    uploads += it
                    RelayItemMeta(id = "private-relay", kind = RelayContract.KIND_IMAGE)
                },
            )
            assertEquals(DeviceToolContract.STATUS_OK, result.status)
        }
        assertEquals(listOf("iphone-requester"), uploads.map { it.targetDeviceId })
        val upload = uploads.single()
        assertEquals(RelayContract.TOOL_SCREEN_FILENAME, upload.filename)
        assertTrue(RelayContract.isToolScreenImage(upload.kind, upload.mimeType, upload.filename))
        assertFalse(RelayContract.isToolScreenImage(upload.kind, upload.mimeType, "virtual-screen.jpg"))
    }

    @Test
    fun legacyRelayIdIsReadOnlyFromScreenCallReceipts() {
        val receipt = CrossDeviceCallReceipt(
            tool = DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
            result = buildJsonObject {
                put("screenshot", buildJsonObject { put("relayId", "old-frame") })
            },
        )
        assertEquals("old-frame", receipt.screenRelayId())
        assertNull(receipt.copy(tool = DeviceToolContract.TOOL_MEDIA_READ).screenRelayId())
        assertTrue(RelayContract.isToolScreenImage("image", "image/jpeg", null, "amber:tool-screen-capture"))
    }

    @Test
    fun relayInboxKeepsOrdinaryImagesWhileLegacyPeekIsFinishing() = runBlocking {
        val tempDir = Files.createTempDirectory("xdev-screen-inbox").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val workers = Executors.newCachedThreadPool()
        val peekStarted = CompletableDeferred<Unit>()
        val finishPeek = CountDownLatch(1)
        val ordinary = RelayItemMeta(
            id = "user-image", kind = RelayContract.KIND_IMAGE, mimeType = "image/jpeg",
            sourceDeviceId = "xiaomi", targetDeviceId = "android-1", filename = "virtual-screen.jpg",
        )
        val relays = listOf(
            ordinary,
            ordinary.copy(id = "unnamed-image", filename = null),
            ordinary.copy(id = "marked-shot", filename = RelayContract.TOOL_SCREEN_FILENAME),
            ordinary.copy(id = "peek-shot", filename = null),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = workers
        server.createContext("/") { exchange ->
            val (status, body) = when (exchange.requestURI.path) {
                "/v1/pair" -> 200 to """{"deviceId":"android-1","token":"tok","gatewayId":"cloud","gatewayName":"Cloud"}"""
                "/v1/status" -> 200 to """{"gateway":{"id":"cloud","name":"Cloud"},"device":{"id":"android-1","name":"Android"},"sessions":[]}"""
                "/v2/devices/screen-peek" -> {
                    peekStarted.complete(Unit)
                    if (finishPeek.await(10, TimeUnit.SECONDS)) 200 to """{"status":"ok","relayId":"peek-shot"}"""
                    else 504 to "{}"
                }
                "/v2/cross-device/inbox" -> 200 to wireJson.encodeToString(CrossDeviceInboxResponse(relayItems = relays))
                "/v2/relay/items" -> 200 to wireJson.encodeToString(RelayItemListResponse(items = relays))
                else -> 404 to "{}"
            }
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val repo = MacGatewayRepository(
                context = org.robolectric.RuntimeEnvironment.getApplication(),
                appScope = scope,
                secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher()),
                dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(tempDir, "prefs.preferences_pb") },
                clientFactory = { conn, token ->
                    MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, token, scheme = "http", endpointRole = conn.role)
                },
            )
            repo.pair(MacGatewayPairingPayload(
                v = 1, id = "cloud", name = "Cloud", addrs = listOf("127.0.0.1"),
                port = server.address.port, fp = "fp", s = "sec", role = GatewayEndpointRole.CLOUD,
            ))
            val peek = async { repo.screenPeek(DeviceScreenPeekRequest(deviceId = "xiaomi")) }
            try {
                withTimeout(5_000L) { peekStarted.await() }
                repo.pollCrossDeviceInbox()
                assertEquals(listOf("user-image"), repo.incomingRelayItems.value.map { it.id })
                assertEquals(listOf("user-image"), repo.listRelayItems().items.map { it.id })
            } finally {
                finishPeek.countDown()
            }
            assertEquals("peek-shot", peek.await().relayId)
            assertEquals(setOf("user-image", "unnamed-image"), repo.incomingRelayItems.value.map { it.id }.toSet())
            assertTrue(repo.isToolScreenRelay("peek-shot", "image", "image/jpeg", null, null))
        } finally {
            scope.cancel()
            server.stop(0)
            workers.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun crossDeviceSnapshotAndFileTransferRequireApprovalInStandardModeAndWhenUnpaired() {
        val resolver = app.amber.feature.runtime.PermissionDecisionResolver()
        // Standard mode (autoApproveHighRiskTools = false): all cross-device tools still require approval.
        val standardCases = listOf(
            TOOL_DEVICE_SCREEN_SNAPSHOT to JsonObject(emptyMap()),
            TOOL_DEVICE_SEND_FILE to JsonObject(emptyMap()),
            TOOL_DEVICE_CALL to buildJsonObject { put("tool", "screen.snapshot") },
            TOOL_DEVICE_CALL to buildJsonObject { put("tool", "android_virtual_screen_screenshot") },
        )
        standardCases.forEach { (name, input) ->
            val result = resolver.resolve(
                toolDef = app.amber.ai.core.Tool(name = name, description = name, execute = { emptyList() }),
                tool = UIMessagePart.Tool(toolCallId = "call", toolName = name, input = input.toString()),
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
            )
            assertEquals(app.amber.feature.runtime.PermissionDecisionAction.ASK, result.action)
        }
        // Unpaired/missing-deviceId file transfer and device_call still require approval even in full autonomous mode.
        val unpairedCases = listOf(
            TOOL_DEVICE_SEND_FILE to JsonObject(emptyMap()),
            TOOL_DEVICE_CALL to buildJsonObject { put("tool", "screen.snapshot") },
            TOOL_DEVICE_CALL to buildJsonObject { put("tool", "android_virtual_screen_screenshot") },
        )
        unpairedCases.forEach { (name, input) ->
            val result = resolver.resolve(
                toolDef = app.amber.ai.core.Tool(name = name, description = name, execute = { emptyList() }),
                tool = UIMessagePart.Tool(toolCallId = "call", toolName = name, input = input.toString()),
                autoApproveTools = true,
                autoApproveHighRiskTools = true,
            )
            assertEquals(app.amber.feature.runtime.PermissionDecisionAction.ASK, result.action)
        }
    }

    @Test
    fun inboxPollingDeduplicatesCursorMillisecondReplayedEventsById() = runBlocking {
        val tempDir = Files.createTempDirectory("xdev-inbox-dedup").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pollCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath
            val (status, body) = when {
                exchange.requestMethod == "POST" && path == "/v1/pair" ->
                    200 to """{"deviceId":"android-1","token":"tok-dedup","gatewayId":"gw-dedup","gatewayName":"Cloud"}"""
                exchange.requestMethod == "GET" && path == "/v1/status" ->
                    200 to """{"gateway":{"id":"gw-dedup","name":"Cloud"},"device":{"id":"android-1","name":"Android","pushRegistered":false},"serverTime":1000.0,"sessions":[]}"""
                exchange.requestMethod == "GET" && path == "/v2/cross-device/inbox" -> {
                    val n = pollCount.incrementAndGet()
                    // Both polls replay identical events at cursor ms 50000; poll 2 adds one new receipt.
                    val extraReceipt = if (n >= 2) {
                        """,{"callId":"call-2","targetDeviceId":"mac-1","targetDeviceName":"Mac","tool":"mac_run_task","status":"completed","summary":"第二条","createdAtMs":50001}"""
                    } else ""
                    200 to """{"now":50000,"approvals":[{"id":"apr-dup","kind":"tool_approval","toolCallId":"tc-1","toolName":"shell","detail":"操作1","riskLevel":"L1","sourcePlatform":"macos","createdAtMs":50000,"expiresAtMs":9999999999999},{"id":"apr-dup","kind":"tool_approval","toolCallId":"tc-1","toolName":"shell","detail":"操作1","riskLevel":"L1","sourcePlatform":"macos","createdAtMs":50000,"expiresAtMs":9999999999999}],"handoffs":[{"id":"ho-dup","sourceDeviceId":"mac-1","sourceDeviceName":"Mac","sourcePlatform":"macos","title":"接力","summary":"摘要","createdAtMs":50000,"expiresAtMs":9999999999999}],"relayItems":[{"id":"rel-dup","kind":"file","sourceDeviceId":"mac-1","sourceDeviceName":"Mac","sourcePlatform":"macos","mimeType":"application/pdf","filename":"a.pdf","byteSize":100,"createdAtMs":50000,"expiresAtMs":9999999999999}],"callReceipts":[{"callId":"call-1","targetDeviceId":"mac-1","targetDeviceName":"Mac","tool":"mac_run_task","status":"completed","summary":"第一条","createdAtMs":50000}$extraReceipt]}"""
                }
                else -> 404 to """{"error":"not_found"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
                File(tempDir, "prefs.preferences_pb")
            }
            val repo = MacGatewayRepository(
                context = org.robolectric.RuntimeEnvironment.getApplication(),
                appScope = scope,
                secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher()),
                dataStore = dataStore,
                clientFactory = { conn, token ->
                    MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, token, scheme = "http", endpointRole = conn.role)
                },
            )
            repo.pair(
                MacGatewayPairingPayload(
                    v = 1,
                    id = "gw-dedup",
                    name = "Cloud",
                    addrs = listOf("127.0.0.1"),
                    port = server.address.port,
                    fp = "fp-dedup",
                    s = "sec",
                    role = GatewayEndpointRole.CLOUD,
                ),
            )
            val cloud = repo.slot(GatewayEndpointRole.CLOUD)
            cloud.pollCrossDeviceInbox()
            cloud.pollCrossDeviceInbox()

            assertEquals(1, repo.crossDeviceApprovals.value.size)
            assertEquals(1, repo.crossDeviceHandoffs.value.size)
            assertEquals(1, repo.incomingRelayItems.value.size)
            assertEquals(2, repo.incomingCallReceipts.value.size)
            assertEquals(5, repo.recentCrossDeviceActivities.value.size)
        } finally {
            scope.cancel()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    // -----------------------------------------------------------------------
    // 4. Virtual Display Lifecycle Decoupling (5 min idle, user stop, app exit)
    // -----------------------------------------------------------------------

    @Test
    fun virtualDisplaySurvivesTurnAndClosesOnIdleTimeoutUserStopOrAppExit() = runBlocking {
        val fakeClock = AtomicLong(1_000_000L)
        SharedScreenDisplays.clockMs = { fakeClock.get() }
        SharedScreenDisplays.idleTimeoutMs = SharedScreenDisplays.DEFAULT_IDLE_TIMEOUT_MS // 5 min = 300_000L

        val session1 = FakePhoneDisplaySession(displayId = 10)
        val display1 = createFakeSharedDisplay(runId = "run-1", session = session1, now = fakeClock.get())
        SharedScreenDisplays.reserve("run-1")
        SharedScreenDisplays.register(display1)

        // Activity refreshes the idle timer while this run still owns the virtual target.
        SharedScreenDisplays.touch("run-1")
        assertNotNull(SharedScreenDisplays.firstActive())
        assertEquals("run-1", SharedScreenDisplays.getOrFirstActive("different-run-id")?.live?.runId)
        assertFalse(session1.closed)

        // Advance 4 minutes -> still alive!
        fakeClock.addAndGet(4 * 60 * 1_000L)
        assertEquals(0, SharedScreenDisplays.expireIdleSessions())
        assertFalse(session1.closed)

        // Touch resets idle timer -> advance another 4 minutes (8 min total, 4 min since touch) -> still alive!
        SharedScreenDisplays.touch("run-1")
        fakeClock.addAndGet(4 * 60 * 1_000L)
        assertEquals(0, SharedScreenDisplays.expireIdleSessions())
        assertFalse(session1.closed)

        // Advance 1 more minute (5 min since touch) -> expires with idle_timeout!
        fakeClock.addAndGet(60 * 1_000L)
        assertEquals(1, SharedScreenDisplays.expireIdleSessions())
        assertTrue(session1.closed)
        assertEquals("idle_timeout", session1.closeReason)
        assertNull(SharedScreenDisplays.firstActive())

        val owner = ScreenOperationOwner(AgentToolActivityStore())
        var physicalReads = 0
        suspend fun read(run: String) = owner.trackScreenTool("screen_read_ui", "read", JsonObject(emptyMap()), runId = run) {
            physicalReads++
            listOf(UIMessagePart.Text("physical"))
        }
        val paused = read("run-1").filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(paused.contains("SAFE_PAUSED"))
        assertTrue(paused.contains("virtual_display_unavailable"))
        assertEquals(0, physicalReads)
        SharedScreenDisplays.onTurnFinished("run-1")
        assertFalse(SharedScreenDisplays.expectsVirtual("run-1"))
        read("new-physical")
        assertEquals(1, physicalReads)

        // Explicit user stop
        val session2 = FakePhoneDisplaySession(displayId = 11)
        val display2 = createFakeSharedDisplay(runId = "run-2", session = session2, now = fakeClock.get())
        SharedScreenDisplays.reserve("run-2")
        SharedScreenDisplays.register(display2)
        SharedScreenDisplays.onTurnFinished("run-2")
        assertFalse(session2.closed)
        assertFalse(SharedScreenDisplays.expectsVirtual("run-2"))
        SharedScreenDisplays.close("run-2", "user_control")
        assertTrue(session2.closed)
        assertEquals("user_control", session2.closeReason)

        // App exit closes all active displays & last frame cache preserves frozen frame
        val session3 = FakePhoneDisplaySession(displayId = 12)
        val display3 = createFakeSharedDisplay(runId = "run-3", session = session3, now = fakeClock.get())
        SharedScreenDisplays.register(display3)
        VirtualDisplayLastFrameCache.recordJpeg("run-3", byteArrayOf(1, 2, 3, 4))
        SharedScreenDisplays.closeAll("app_exit")
        assertTrue(session3.closed)
        assertEquals("app_exit", session3.closeReason)
        assertNull(SharedScreenDisplays.firstActive())
        assertNotNull(VirtualDisplayLastFrameCache.get("run-3"))
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun createFakeSharedDisplay(
        runId: String,
        session: FakePhoneDisplaySession,
        now: Long,
    ): SharedScreenDisplay {
        val live = ActiveVirtualDisplayRun(
            runId = runId,
            packageName = "com.example.demo",
            goal = "demo",
            session = session,
            frameSource = null,
        )
        return SharedScreenDisplay(
            live = live,
            width = 1080,
            height = 2400,
            ocr = object : ScreenOcrEngine {
                override suspend fun observe(
                    snapshot: ScreenSnapshot?,
                    uiTreeDump: String,
                    mode: ScreenOcrMode,
                    forceReason: String?,
                ): ScreenOcrObservation = ScreenOcrObservation(
                    mode = mode,
                    triggered = false,
                    triggerReason = "test",
                    coverage = app.amber.core.automation.ScreenTreeCoverageAnalyzer.analyzeUiTreeDump(uiTreeDump),
                    blocks = emptyList(),
                    displayWidth = 1080,
                    displayHeight = 2400,
                )
                override fun close() = Unit
            },
            screenshot = { emptyList() },
            sessionFault = { null },
            notifier = null,
            initialActivityAtMs = now,
        )
    }

    private class FakePhoneDisplaySession(
        override val displayId: Int,
    ) : PhoneDisplaySession {
        override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL
        override val generation: Long = 1L
        override val controller: AccessibilityController
            get() = error("unused in lifecycle test")
        var closed: Boolean = false
        var closeReason: String? = null
        override suspend fun launchTarget(): Boolean = true
        override suspend fun close(reason: String) {
            closed = true
            closeReason = reason
        }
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

    private class FakeCrossDeviceToolGateway(
        private val remoteDevices: List<DeviceCapabilitiesSnapshot>,
        private val relayDownloadById: Map<String, RelayItemDetail> = emptyMap(),
    ) : CrossDeviceToolGateway {
        var failDeviceCallWith404 = false
        var lastHandoffRequest: ConversationHandoffCreateRequest? = null

        var failDeviceLookup = false
        override fun cachedOnlineDevices(): List<DeviceCapabilitiesSnapshot> = remoteDevices.filter { it.live }
        override suspend fun listDevices(): List<DeviceCapabilitiesSnapshot> {
            if (failDeviceLookup) error("Device list unavailable")
            return remoteDevices
        }

        override suspend fun createDeviceCall(
            targetDeviceId: String,
            request: DeviceCallCreateRequest,
        ): DeviceCallStatusResponse {
            if (failDeviceCallWith404) throw MacGatewayException.NotFound("not_found")
            return DeviceCallStatusResponse(
                callId = "call-1",
                status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED,
                result = buildJsonObject { put("ok", true) },
            )
        }

        override suspend fun getDeviceCall(callId: String): DeviceCallStatusResponse =
            DeviceCallStatusResponse(callId = callId, status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)

        override suspend fun screenPeek(request: DeviceScreenPeekRequest): DeviceScreenPeekResponse =
            DeviceScreenPeekResponse(
                status = "ok",
                deviceId = request.deviceId,
                deviceName = "Mac Studio",
                relayId = "rel-screen-9",
                width = 1280,
                height = 720,
            )

        override suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta =
            RelayItemMeta(
                id = "rel-up-1",
                kind = request.kind,
                mimeType = request.mimeType,
                filename = request.filename,
                byteSize = 100L,
            )

        override suspend fun getRelayItem(relayId: String): RelayItemDetail =
            relayDownloadById[relayId] ?: throw MacGatewayException.NotFound("relay_missing")

        override suspend fun createHandoff(request: ConversationHandoffCreateRequest): ConversationHandoffItem {
            lastHandoffRequest = request
            return ConversationHandoffItem(
                id = "ho-out-1",
                kind = request.kind ?: CrossDeviceWave2Contract.HANDOFF_KIND_CONTINUE,
                roundtripId = request.roundtripId,
                autoReturn = request.autoReturn,
                title = request.title,
                summary = request.summary,
                messages = request.messages.orEmpty(),
                pendingTask = request.pendingTask,
                sourceDeviceId = "android-self",
                sourceDeviceName = "Xiaomi 17",
                sourcePlatform = "android",
                targetDeviceId = request.targetDeviceId,
                createdAtMs = 100_000L,
                expiresAtMs = 1_000_000L,
            )
        }

        override suspend fun delegateTask(
            target: GatewayEndpointRole,
            conversationId: String,
            task: String,
        ): CrossDeviceToolGateway.DelegateOutcome = CrossDeviceToolGateway.DelegateOutcome(
            status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
            targetLabel = if (target == GatewayEndpointRole.MAC) "Mac" else "云端",
            summary = "桌面截图已完成",
            detailText = "已截取桌面截图并写回对话",
        )

        override fun localDeviceId(): String = "android-self"
        override fun localDeviceName(): String = "Xiaomi 17"
        override fun localCapabilities(): List<String> = listOf("screen.snapshot", "android_virtual_screen_screenshot")
    }
}
