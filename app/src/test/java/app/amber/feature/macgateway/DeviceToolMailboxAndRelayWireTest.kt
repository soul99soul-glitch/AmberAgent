package app.amber.feature.macgateway

import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.MediaSourceKind
import app.amber.feature.tools.ResolvedMediaSource
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceToolMailboxAndRelayWireTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun deviceToolMailboxAndRelayHttpWireContractRoundTripsCleanly() = runBlocking {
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
                exchange.requestMethod == "PUT" && exchange.requestURI.rawPath == "/v2/devices/self/capabilities" ->
                    200 to """{"deviceId":"dev-android-1","deviceName":"Xiaomi 17","platform":"android","protocol":"device-tool/1","appVersion":"2.6.8","tools":["device_status","device_clipboard_read"],"consent":{"deviceStatus":true,"clipboard":true},"live":true,"updatedAtMs":1000}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/devices/self/calls" ->
                    200 to """[{"callId":"call-1","tool":"device_status","args":{},"deadlineAt":9999999999999}]"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/devices/self/calls/call-1/result" ->
                    200 to """{"ok":true,"replayed":false,"status":"ok"}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/devices/capabilities" ->
                    200 to """[{"deviceId":"dev-mac-1","deviceName":"Mac Studio","platform":"macos","protocol":"device-tool/1","appVersion":"2.6.8","tools":["device_status"],"consent":{"deviceStatus":true},"live":true,"updatedAtMs":2000}]"""

                exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/v2/relay/items" ->
                    201 to """{"id":"rel-1","kind":"image","sourceDeviceId":"dev-android-1","sourceDeviceName":"Xiaomi 17","sourcePlatform":"android","targetPlatform":"macos","mimeType":"image/png","filename":"shot.png","byteSize":4,"createdAtMs":1000,"expiresAtMs":901000}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/relay/items" ->
                    200 to """{"items":[{"id":"rel-1","kind":"clipboard","sourceDeviceId":"dev-mac-1","sourceDeviceName":"Mac Studio","sourcePlatform":"macos","mimeType":"text/plain","byteSize":5,"textPreview":"hello","createdAtMs":1000,"expiresAtMs":901000}],"serverTimeMs":2000}"""

                exchange.requestMethod == "GET" && exchange.requestURI.rawPath == "/v2/relay/items/rel-1" ->
                    200 to """{"id":"rel-1","kind":"clipboard","sourceDeviceId":"dev-mac-1","sourceDeviceName":"Mac Studio","sourcePlatform":"macos","mimeType":"text/plain","byteSize":5,"text":"hello","createdAtMs":1000,"expiresAtMs":901000}"""

                exchange.requestMethod == "DELETE" && exchange.requestURI.rawPath == "/v2/relay/items/rel-1" ->
                    200 to """{"deleted":true,"id":"rel-1"}"""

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
                token = "tok-1",
                scheme = "http",
            )
            val snap = client.putDeviceCapabilities(
                DeviceCapabilitiesRequest(
                    appVersion = "2.6.8",
                    tools = listOf(DeviceToolContract.TOOL_DEVICE_STATUS, DeviceToolContract.TOOL_CLIPBOARD_READ),
                    consent = mapOf("deviceStatus" to true, "clipboard" to true),
                ),
            )
            assertEquals("android", snap.platform)
            assertTrue(snap.live)

            val calls = client.pollDeviceCalls(waitSeconds = 25)
            assertEquals(1, calls.size)
            assertEquals("call-1", calls.single().callId)
            assertEquals("/v2/devices/self/calls?wait=25", captured[1].second)

            val ack = client.submitDeviceCallResult(
                callId = "call-1",
                request = DeviceCallResultRequest(
                    status = DeviceToolContract.STATUS_OK,
                    result = buildJsonObject { put("batteryPercent", 85) },
                    durationMs = 12L,
                ),
            )
            assertTrue(ack.ok)
            assertEquals("ok", ack.status)

            val paired = client.listDeviceCapabilities()
            assertEquals(1, paired.size)
            assertEquals("macos", paired.single().platform)

            val created = client.createRelayItem(
                RelayItemCreateRequest(
                    kind = RelayContract.KIND_IMAGE,
                    targetPlatform = "mac",
                    mimeType = "image/png",
                    filename = "shot.png",
                    ttlSeconds = 5_000,
                    dataBase64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)),
                ),
            )
            assertEquals("rel-1", created.id)
            val createdReqJson = json.parseToJsonElement(captured[4].third).jsonObject
            assertEquals("macos", createdReqJson["targetPlatform"]?.jsonPrimitive?.content)
            assertEquals("3600", createdReqJson["ttlSeconds"]?.jsonPrimitive?.content)

            val listResp = client.listRelayItems(sinceMs = 500L, targetSelf = true)
            assertEquals(1, listResp.items.size)
            assertTrue(captured[5].second.contains("since=500"))
            assertTrue(captured[5].second.contains("targetSelf=true"))

            val detail = client.getRelayItem("rel-1")
            assertEquals("hello", detail.text)

            val deleted = client.deleteRelayItem("rel-1")
            assertTrue(deleted.deleted)
            assertEquals("rel-1", deleted.id)
            assertEquals(List(8) { "Bearer tok-1" }, authHeaders)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun relayClientRejectsPayloadOverEightMegabytes() = runBlocking {
        val client = MacGatewayClient(
            addrs = listOf("127.0.0.1"),
            port = 1,
            fingerprint = "unused",
            token = "tok-1",
            scheme = "http",
        )
        val oversizedBase64 = "A".repeat((RelayContract.MAX_DECODED_BYTES / 3 + 100) * 4)
        val err = runCatching {
            client.createRelayItem(
                RelayItemCreateRequest(
                    kind = RelayContract.KIND_FILE,
                    mimeType = "application/octet-stream",
                    dataBase64 = oversizedBase64,
                ),
            )
        }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
    }

    @Test
    fun dialogueMessagesAndInputsSendAttachmentsV1FeatureAndPayload() = runBlocking {
        val captured = CopyOnWriteArrayList<Triple<String, String?, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            if (exchange.requestMethod == "GET") {
                val page = """{"items":[],"nextCursor":0}""".toByteArray()
                exchange.responseHeaders.add(CloudDialogueContract.FEATURES_HEADER, "attachments-v1")
                exchange.sendResponseHeaders(200, page.size.toLong())
                exchange.responseBody.use { it.write(page) }
                return@createContext
            }
            captured += Triple(
                exchange.requestURI.rawPath,
                exchange.requestHeaders.getFirst(CloudDialogueContract.FEATURES_HEADER),
                body,
            )
            val resp = """{"eventId":"evt-1","requestId":"req-1","topicId":"t-1","workItemIds":["w-1"],"state":"received","conversationId":"conv-1","schemaVersion":1}"""
            val bytes = resp.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add(
                CloudDialogueContract.FEATURES_HEADER,
                "reply-ref-v1,reaction-v1,attachments-v1",
            )
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused",
                token = "tok-1",
                scheme = "http",
            )
            val attachments = listOf(
                DialogueAttachmentWire(
                    relayId = "rel-img-1",
                    mimeType = "image/jpeg",
                    filename = "photo.jpg",
                    caption = "front",
                ),
            )
            client.messages(
                requestId = "req-1",
                text = "看看这张图",
                conversationId = "conv-1",
                attachments = attachments,
            )
            client.inputs(
                workItemId = "w-1",
                requestId = "req-1",
                text = "补充一张图",
                conversationId = "conv-1",
                attachments = attachments,
            )
            assertTrue(client.supportsDialogueFeature(CloudDialogueContract.FEATURE_ATTACHMENTS_V1))
            assertEquals(2, captured.size)
            captured.forEach { (_, featureHeader, body) ->
                assertTrue(featureHeader.orEmpty().contains("attachments-v1"))
                val obj = json.parseToJsonElement(body).jsonObject
                val arr = obj["attachments"]?.jsonArray
                assertNotNull(arr)
                assertEquals(1, arr!!.size)
                assertEquals("rel-img-1", arr[0].jsonObject["relayId"]?.jsonPrimitive?.content)
                assertEquals("image/jpeg", arr[0].jsonObject["mimeType"]?.jsonPrimitive?.content)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun oldGatewayStillAcceptsTextButNeverReceivesAnUnnegotiatedAttachment() = runBlocking {
        val submitted = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val response = if (exchange.requestMethod == "GET") {
                """{"items":[],"nextCursor":0}"""
            } else {
                submitted += exchange.requestBody.bufferedReader().readText()
                """{"eventId":"evt","requestId":"text-only","topicId":"t","workItemIds":[],"state":"received"}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val attachment = DialogueAttachmentWire(relayId = "rel-1", mimeType = "image/png")
            val error = runCatching { client.messages("with-image", "带图", attachments = listOf(attachment)) }.exceptionOrNull()
            assertEquals("dialogue_attachments_unavailable", error?.message)
            assertTrue(submitted.isEmpty())
            assertEquals("evt", client.messages("text-only", "纯文本").eventId)
            assertFalse(submitted.single().contains("attachments"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cancellingLongPollDoesNotWaitForHttpResponseBody() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/devices/self/calls") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { body ->
                body.write('['.code)
                body.flush()
                started.complete(Unit)
                release.await(10, TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val poll = launch { client.pollDeviceCalls() }
            withTimeout(5_000L) { started.await() }
            withTimeout(2_000L) { poll.cancelAndJoin() }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun attachmentUploaderUsesRelayFirstAndFallsBackInlineWhenServerReturns404() = runBlocking {
        val sampleBytes = byteArrayOf(10, 20, 30, 40)
        val mediaPart = UIMessagePart.Image(url = "file:///fake/photo.png")
        val fakeResolver: suspend (String) -> ResolvedMediaSource = { raw ->
            ResolvedMediaSource(
                rawInput = raw,
                sourceKind = MediaSourceKind.CHAT_IMAGE,
                displayName = "photo.png",
                mimeType = "image/png",
                sizeBytes = sampleBytes.size.toLong(),
                streamOpener = { ByteArrayInputStream(sampleBytes) },
            )
        }

        // 1. Relay supported -> gets relayId without inline dataBase64.
        val relayPrepared = CloudDialogueAttachmentUploader.prepareWith(
            parts = listOf(mediaPart),
            resolver = fakeResolver,
            relayUploader = { req ->
                assertEquals(RelayContract.KIND_IMAGE, req.kind)
                RelayItemMeta(id = "rel-99", kind = req.kind, mimeType = req.mimeType, filename = req.filename)
            },
        )
        assertEquals("（发送了 1 张图片）", relayPrepared.effectiveText)
        assertEquals(1, relayPrepared.attachments.size)
        assertEquals("rel-99", relayPrepared.attachments.single().relayId)
        assertNull(relayPrepared.attachments.single().dataBase64)

        // 2. Older server returns 404 for /v2/relay/items -> gracefully falls back to inline dataBase64.
        val fallbackPrepared = CloudDialogueAttachmentUploader.prepareWith(
            parts = listOf(UIMessagePart.Text("帮我看看"), mediaPart),
            resolver = fakeResolver,
            relayUploader = { throw MacGatewayException.NotFound("not_found") },
        )
        assertEquals("帮我看看", fallbackPrepared.effectiveText)
        assertEquals(1, fallbackPrepared.attachments.size)
        assertNull(fallbackPrepared.attachments.single().relayId)
        assertEquals(Base64.getEncoder().encodeToString(sampleBytes), fallbackPrepared.attachments.single().dataBase64)
    }

    @Test
    fun executorEnforcesLocalConsentUnknownToolsAnd64KbPayloadCap() = runBlocking {
        val consentStore = InMemoryDeviceToolConsentStore(
            DeviceToolConsentState(
                enabled = true,
                deviceStatus = true,
                clipboard = false,
                mediaBridge = true,
                virtualScreen = true,
            ),
        )
        val hugeString = "X".repeat(90_000)
        val delegate = FakeDeviceToolDelegate(
            mediaReadOutcome = DeviceToolExecutionOutcome(
                status = DeviceToolContract.STATUS_OK,
                result = buildJsonObject {
                    put("relayId", "rel-big-1")
                    put("filename", "big.jpg")
                    put("thumbnailBase64", hugeString)
                },
            ),
        )
        val executor = AndroidDeviceToolExecutor(
            consentProvider = { consentStore.state.value },
            delegate = delegate,
        )

        val caps = executor.buildCapabilitiesRequest("2.6.8")
        assertTrue(DeviceToolContract.TOOL_DEVICE_STATUS in caps.tools)
        assertFalse(DeviceToolContract.TOOL_CLIPBOARD_READ in caps.tools)
        assertFalse(DeviceToolContract.TOOL_CLIPBOARD_WRITE in caps.tools)

        // Denied when local consent is off.
        val denied = executor.execute(DeviceCallPollItem("c-1", DeviceToolContract.TOOL_CLIPBOARD_READ))
        assertEquals(DeviceToolContract.STATUS_DENIED, denied.status)

        // Unsupported for unknown tool.
        val unsupported = executor.execute(DeviceCallPollItem("c-2", "nonexistent_tool"))
        assertEquals(DeviceToolContract.STATUS_UNSUPPORTED, unsupported.status)

        // Oversized result is capped <= 64 KB while keeping relayId intact.
        val capped = executor.execute(
            DeviceCallPollItem(
                callId = "c-3",
                tool = DeviceToolContract.TOOL_MEDIA_READ,
                args = buildJsonObject { put("path", "content://media/external/images/media/1") },
            ),
        )
        assertEquals(DeviceToolContract.STATUS_OK, capped.status)
        val wireBytes = MacGatewayWireJson.encodeToString(DeviceCallResultRequest.serializer(), capped)
            .toByteArray(Charsets.UTF_8).size
        assertTrue("Expected wire bytes <= 64KB, got $wireBytes", wireBytes <= DeviceToolContract.MAX_RESULT_PAYLOAD_BYTES)
        assertEquals("rel-big-1", capped.result.jsonObject["relayId"]?.jsonPrimitive?.content)
        assertNull(capped.result.jsonObject["thumbnailBase64"])
        assertEquals("true", capped.result.jsonObject["truncated"]?.jsonPrimitive?.content)
    }

    @Test
    fun mailboxDeduplicatesCallsKeepsOneVirtualSlotAndSettlesRevocation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val consentStore = InMemoryDeviceToolConsentStore(DeviceToolConsentState(enabled = true, virtualScreen = true))
            val runStarted = CompletableDeferred<Unit>()
            val denied = AndroidDeviceToolExecutor({ DeviceToolConsentState() }, FakeDeviceToolDelegate()).execute(
                DeviceCallPollItem("denied-by-default", DeviceToolContract.TOOL_CLIPBOARD_READ),
            )
            assertEquals(DeviceToolContract.STATUS_DENIED, denied.status)
            val releaseRun = CompletableDeferred<Unit>()
            val delegate = FakeDeviceToolDelegate(
                onVirtualScreenRun = {
                    runStarted.complete(Unit)
                    releaseRun.await()
                    DeviceToolExecutionOutcome(
                        DeviceToolContract.STATUS_OK,
                        buildJsonObject { put("done", true) },
                    )
                },
            )
            val executor = AndroidDeviceToolExecutor({ consentStore.state.value }, delegate)

            val submitted = CopyOnWriteArrayList<Pair<String, DeviceCallResultRequest>>()
            val secondSubmitted = CompletableDeferred<Unit>()
            val firstSubmitted = CompletableDeferred<Unit>()
            val revoked = CompletableDeferred<CloudDeviceToolTransport>()
            var pollRound = 0
            val transport = object : CloudDeviceToolTransport {
                override suspend fun putDeviceCapabilities(request: DeviceCapabilitiesRequest) =
                    DeviceCapabilitiesSnapshot(deviceId = "d1", platform = "android", live = true)

                override suspend fun pollDeviceCalls(waitSeconds: Int): List<DeviceCallPollItem> {
                    return when (pollRound++) {
                        0 -> listOf(
                            DeviceCallPollItem("vs-1", DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN, buildJsonObject { put("action", "status") }),
                            DeviceCallPollItem("vs-1", DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN, buildJsonObject { put("action", "status") }),
                            DeviceCallPollItem("vs-2", DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN, buildJsonObject { put("action", "status") }),
                        )
                        else -> {
                            firstSubmitted.await()
                            throw MacGatewayException.Unauthorized()
                        }
                    }
                }

                override suspend fun submitDeviceCallResult(
                    callId: String,
                    request: DeviceCallResultRequest,
                ): DeviceCallResultAck {
                    submitted += callId to request
                    if (callId == "vs-2") secondSubmitted.complete(Unit)
                    if (callId == "vs-1") firstSubmitted.complete(Unit)
                    return DeviceCallResultAck(ok = true, status = request.status)
                }

                override suspend fun listDeviceCapabilities(): List<DeviceCapabilitiesSnapshot> = emptyList()

                override suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta =
                    RelayItemMeta(id = "rel-x", kind = request.kind, mimeType = request.mimeType)
            }

            val loop = CloudDeviceToolLoop(
                scope = scope,
                executor = executor,
                consentStore = consentStore,
                appVersion = "2.6.8",
                pollWaitSeconds = 1,
                initialBackoffMs = 50L,
                onUnauthorized = {
                    delay(1)
                    revoked.complete(it)
                },
            )
            loop.attach(transport)
            withTimeout(5_000L) {
                runStarted.await()
                secondSubmitted.await()
            }
            val busySubmission = submitted.first { it.first == "vs-2" }.second
            assertEquals(DeviceToolContract.STATUS_ERROR, busySubmission.status)
            assertEquals("device_busy", busySubmission.result.jsonObject["reason"]?.jsonPrimitive?.content)

            releaseRun.complete(Unit)
            withTimeout(5_000L) { firstSubmitted.await() }
            val okSubmission = submitted.single { it.first == "vs-1" }.second
            assertEquals(DeviceToolContract.STATUS_OK, okSubmission.status)
            assertEquals(transport, withTimeout(5_000L) { revoked.await() })
            assertEquals(CloudDeviceToolConnectionState.REVOKED, loop.state.value.connectionState)
            loop.detach()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun blockMailboxRetainsCallerAndEnforcesExportLeafConsentAndDepth() = runBlocking {
        var consent = DeviceToolConsentState(enabled = true, blocks = true, deviceStatus = true)
        fun record(name: String, tool: String, key: String, export: Boolean = true): app.amber.feature.recipe.RecipeRecord {
            val doc = """{"schema":"amber.recipe.v2","name":"$name","version":"1","description":"test",
                "inputs":{},"allow_remote":$export,"steps":[{"id":"read","tool":"$tool","arguments":{}}],
                "outputs":{"battery":"${'$'}{step.read.output.$key}"}}"""
            return app.amber.feature.recipe.RecipeRecord(name, doc, app.amber.feature.runtime.ContentDigest.sha256(doc))
        }
        var records = listOf(record("status", "device_status", "batteryPercent"),
            record("wrapper", "recipe__status", "outputs.battery"))
        val executor = AndroidDeviceToolExecutor({ consent }, FakeDeviceToolDelegate(), nowMs = { 1_000_000L }, blockRecords = { records })
        val caps = executor.buildCapabilitiesRequest("1")
        assertTrue("block_run" in caps.tools && caps.consent["block_run"] == true)
        assertTrue(caps.toolSpecs.orEmpty().any { it.name == "block_run" })
        var clock = 1_000_000L
        val arbiter = PeerDirectInvocationArbiter(consentProvider = { consent }, nowMs = { clock })
        suspend fun run(depth: String, requester: String? = "cloud", extra: String = ""): DeviceCallResultRequest {
            val args = Json.parseToJsonElement("""{"name":"recipe__wrapper","inputs":{},"depth":$depth$extra}""").jsonObject
            return arbiter.executeOrJoin(PeerDirectInvocationArbiter.InboundExecutionRequest(
                "domain", "local", requester, null, "id", "block_run", args, 0L, false,
            )) { executor.executeWithArtifact(it) }.result
        }
        val success = run("3")
        assertEquals(success.toString(), "ok", success.status)
        assertEquals("90", success.result.jsonObject.getValue("outputs").jsonObject.getValue("battery").jsonPrimitive.content)
        assertFalse(success.result.toString().contains("foreground"))
        assertTrue(run("4").status != "ok")
        assertTrue(run("\"1\"").status != "ok")
        assertTrue(run("1", extra = ",\"source\":\"untrusted\"").status != "ok")
        assertTrue(run("1", null).status != "ok")
        clock += 61_000L
        consent = consent.copy(deviceStatus = false)
        assertEquals("denied", run("1").status)
        consent = consent.copy(deviceStatus = true)
        records = listOf(record("status", "device_status", "batteryPercent", false), records.last())
        assertEquals("denied", run("1").status)
        consent = consent.copy(blocks = false)
        assertTrue("block_run" !in executor.buildCapabilitiesRequest("1").tools)
        assertTrue(run("1").status != "ok")
    }

    @Test
    fun blockStopsOnWakeFailureForbiddenLeafAndRevocation() = runBlocking {
        var consent = DeviceToolConsentState(enabled = true, blocks = true, remoteWake = true, clipboard = true)
        var first = "device_wake"
        var writes = 0
        var wakes = 0
        val delegate = object : AndroidDeviceToolDelegate by FakeDeviceToolDelegate() {
            override suspend fun wakeDevice(bringToForeground: Boolean, isForeground: Boolean): DeviceToolExecutionOutcome {
                wakes++
                return DeviceToolExecutionOutcome("ok", buildJsonObject { put("woken", true); put("unlocked", false) })
            }
            override suspend fun readClipboard(isForeground: Boolean, maxChars: Int): DeviceToolExecutionOutcome {
                consent = consent.copy(clipboard = false)
                return DeviceToolExecutionOutcome("ok", buildJsonObject { put("text", "must-not-escape") })
            }
            override suspend fun writeClipboard(text: String): DeviceToolExecutionOutcome {
                writes++
                return DeviceToolExecutionOutcome("ok", buildJsonObject { put("written", true) })
            }
        }
        val executor = AndroidDeviceToolExecutor({ consent }, delegate, blockRecords = {
            val doc = """{"schema":"amber.recipe.v2","name":"guard","version":"1","description":"test",
                "inputs":{},"allow_remote":true,"steps":[{"id":"first","tool":"$first","onError":"continue"},
                {"id":"write","tool":"device_clipboard_write","arguments":{"text":"side effect"}}],"outputs":{}}"""
            listOf(app.amber.feature.recipe.RecipeRecord("guard", doc, app.amber.feature.runtime.ContentDigest.sha256(doc)))
        })
        val call = DeviceCallPollItem("request", "block_run", buildJsonObject {
            put("name", "guard"); put("inputs", buildJsonObject {})
        }, requesterDeviceId = "cloud")
        val wake = executor.execute(call)
        assertEquals(1, wakes)
        assertEquals("error", wake.status)
        assertTrue(wake.result.toString().contains("wake_failed"))
        first = "terminal_execute"
        assertEquals("denied", executor.execute(call).status)
        first = "device_clipboard_read"
        val revoked = executor.execute(call)
        assertFalse(consent.clipboard)
        assertEquals("denied", revoked.status)
        assertFalse(revoked.result.toString().contains("must-not-escape"))
        assertEquals(0, writes)
    }

    @Test
    fun executorHonorsCloudMediaIdAndRejectsExpiredCallBeforeReading() = runBlocking {
        val paths = mutableListOf<String>()
        val delegate = FakeDeviceToolDelegate(onMediaRead = { paths += it })
        val executor = AndroidDeviceToolExecutor(
            consentProvider = { DeviceToolConsentState(enabled = true, mediaBridge = true) },
            delegate = delegate,
            nowMs = { 1_000 },
        )
        val call = DeviceCallPollItem(
            "read", DeviceToolContract.TOOL_MEDIA_READ,
            buildJsonObject { put("mediaId", "content://media/external/images/media/22") },
        )
        assertEquals(DeviceToolContract.STATUS_ERROR, executor.execute(call.copy(deadlineAt = 1_000)).status)
        assertTrue(paths.isEmpty())
        assertEquals(DeviceToolContract.STATUS_OK, executor.execute(call).status)
        assertEquals(listOf("content://media/external/images/media/22"), paths)
    }

    private class FakeDeviceToolDelegate(
        private val onMediaRead: (String) -> Unit = {},
        private val mediaReadOutcome: DeviceToolExecutionOutcome = DeviceToolExecutionOutcome(
            DeviceToolContract.STATUS_OK,
            buildJsonObject { put("ok", true) },
        ),
        private val onVirtualScreenRun: suspend () -> DeviceToolExecutionOutcome = {
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("ok", true) })
        },
    ) : AndroidDeviceToolDelegate {
        override suspend fun readDeviceStatus(isForeground: Boolean): JsonObject =
            buildJsonObject { put("batteryPercent", 90); put("foreground", isForeground) }

        override suspend fun readClipboard(isForeground: Boolean, maxChars: Int) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("text", "clip") })

        override suspend fun writeClipboard(text: String) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("written", true) })

        override suspend fun searchMedia(type: String, query: String, limit: Int, screenshotsOnly: Boolean) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("count", 0) })

        override suspend fun readMedia(
            path: String,
            maxEdgePx: Int,
            uploadToRelay: Boolean,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ): DeviceToolExecutionOutcome {
            onMediaRead(path)
            return mediaReadOutcome
        }

        override suspend fun virtualScreenScreenshot(
            runId: String?,
            displayId: Int?,
            maxEdgePx: Int,
            timeoutMs: Long,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("available", false) })

        override suspend fun virtualScreenRun(
            args: JsonObject,
            timeoutMs: Long,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = onVirtualScreenRun()
    }
}
