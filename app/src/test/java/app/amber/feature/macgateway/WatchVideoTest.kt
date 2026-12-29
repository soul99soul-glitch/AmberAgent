package app.amber.feature.macgateway

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.amber.ai.core.InputSchema
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SecretStoreBackend
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.ExecutionPolicy
import app.amber.feature.runtime.ExecutionPolicyGate
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.tools.CrossDeviceTools
import app.amber.feature.tools.MacGatewayCrossDeviceToolGateway
import app.amber.feature.tools.WatchVideo
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class WatchVideoTest {
    private val chat = Uuid.random()
    private val url = "https://example.org/v?q=1#part"
    private val input = buildJsonObject { put("url", url) }
    private val ref = "3be59251-3744-4013-8fe6-81afd77ce12a"
    private val material = """{"ok":true,"source":"web","evidence":["subtitles","subtitles"],"transcript_excerpt":"[00:10] 开头\n[02:05] 演示\n[03:00] 结束","source_ref":"$ref"}"""
    private val mac = DeviceCapabilitiesSnapshot(deviceId = "mac", platform = "macos", live = true,
        tools = listOf("video.watch"), consent = mapOf("macRunTask" to true),
        toolSpecs = listOf(DeviceToolSpec("video.watch", "内部工具")))
    @Volatile private var devices = listOf(mac)
    private val submitted = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    private val gets = AtomicInteger()
    private val cancels = AtomicInteger()
    private val projected = CopyOnWriteArrayList<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir = createTempDirectory("watch-video").toFile()
    private lateinit var repo: MacGatewayRepository
    private lateinit var tools: CrossDeviceTools
    @Volatile private var reply: () -> String = { response() }

    // Deliberately attach usable progress, even to old responses with no marker.
    private fun response(status: String = "completed", flag: String? = "true", result: String = material,
                         id: String = "c1", error: String? = null) = buildJsonObject {
        put("callId", id); put("status", status)
        put("phase", if (status == "pending") "running" else status)
        put("revision", gets.get() + 1); put("conversationId", chat.toString())
        put("originDeviceId", "android"); put("targetDeviceId", "mac")
        if (flag != null) put("originToolOnly", Json.parseToJsonElement(flag))
        put("result", Json.parseToJsonElement(result))
        if (error != null) put("error", buildJsonObject { put("code", error); put("message", error) })
    }.toString()

    @Volatile private var inbox = "[]"

    @Before fun setUp() = runBlocking {
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.bufferedReader().use { it.readText() }
            var status = 200
            val text = when {
                path == "/v1/pair" -> """{"deviceId":"android","token":"local","gatewayId":"cloud","gatewayName":"Cloud"}"""
                path == "/v1/status" -> """{"gateway":{"id":"cloud","name":"Cloud"},"device":{"id":"android","name":"Pixel","pushRegistered":false},"serverTime":1,"sessions":[]}"""
                path == "/v2/cross-device/inbox" -> """{"callReceipts":$inbox}"""
                path == "/v2/devices/capabilities" -> MacGatewayJson.encodeToString(devices)
                path.endsWith("/calls/c1/cancel") && exchange.requestMethod == "POST" -> {
                    cancels.incrementAndGet()
                    response("failed", error = "call_cancelled")
                }
                path == "/v2/devices/calls/c1" && exchange.requestMethod == "GET" -> {
                    gets.incrementAndGet()
                    reply()
                }
                path.endsWith("/calls") && exchange.requestMethod == "POST" -> {
                    submitted += path to Json.parseToJsonElement(body).jsonObject
                    reply()
                }
                else -> { status = 404; "{}" }
            }
            val bytes = text.encodeToByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val backend = object : SecretStoreBackend {
            val map = mutableMapOf<String, String>()
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String) { map[key] = value }
            override fun remove(key: String) { map.remove(key) }
            override fun keys() = map.keys.toSet()
        }
        val cipher = object : SecretCipher {
            override fun encrypt(plaintext: String) = plaintext
            override fun decrypt(stored: String) = stored
        }
        repo = MacGatewayRepository(
            context = ContextWrapper(null), appScope = scope, secretStore = SecretStore(backend, cipher),
            dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "prefs.preferences_pb") },
            foregroundFlow = MutableStateFlow(false),
            clientFactory = { c, t -> MacGatewayClient(c.addrs, c.port, c.fingerprint, t, scheme = "http", endpointRole = c.role) },
        )
        repo.pair(MacGatewayPairingPayload(1, "cloud", "Cloud", listOf("127.0.0.1"), server.address.port,
            "fp", "local", GatewayEndpointRole.CLOUD))
        scope.launch(Dispatchers.Unconfined) { repo.deviceTasks.collect { projected.addAll(it.keys) } }
        tools = CrossDeviceTools(ContextWrapper(null), MacGatewayCrossDeviceToolGateway(repo, messagesFor = { emptyList() }),
            null, null, null, null, AgentToolActivityStore())
    }

    @After fun close() {
        scope.cancel()
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun assertSilent() {
        assertEquals(emptyList<String>(), projected.toList())
        assertTrue(repo.deviceTasks.value.isEmpty())
        assertTrue(repo.crossDeviceApprovals.value.isEmpty())
        assertTrue(repo.incomingCallReceipts.value.isEmpty())
        assertFalse(repo.receipts.expects("c1"))
        assertTrue(repo.receipts.diagnostics().values.all { it == 0L })
    }

    private suspend fun read(args: JsonObject = input, owner: Uuid? = chat): JsonObject {
        val tool = tools.getTools(owner).single { it.name == "watch_video" }
        val text = (tool.execute(args).single() as UIMessagePart.Text).text
        assertTrue(text.encodeToByteArray().size <= if (args.keys.any { it.startsWith("focus") }) 49_152 else 12_288)
        assertSilent()
        return Json.parseToJsonElement(text).jsonObject
    }

    @Test fun onlyDedicatedToolCanReadAndOnlyAuthorizedOnlineMacReceivesOriginalChat() = runBlocking {
        val catalog = tools.getTools(chat)
        val schema = catalog.single { it.name == "watch_video" }.parameters() as InputSchema.Obj
        assertEquals(setOf("url", "attachment_id", "question", "include_frames", "focus_start_sec", "focus_end_sec",
            "focus", "source_ref"), schema.properties.keys)
        assertTrue(TurnTaintPolicy.isUntrustedIngestionTool("watch_video"))
        assertFalse(CrossDeviceTools.buildDeviceCallDescription(listOf(mac), "android").contains("video.watch"))
        val generic = catalog.single { it.name == "device_call" }
        val blocked = generic.execute(buildJsonObject {
            put("tool", " video.watch "); put("deviceId", "mac"); put("orchestrationId", "x")
        })
        assertTrue((blocked.single() as UIMessagePart.Text).text.contains("watch_video"))
        devices = listOf(mac.copy(live = false), mac.copy(platform = "ios"), mac.copy(tools = emptyList()),
            mac.copy(consent = emptyMap()), mac.copy(consent = mapOf("mac_run_task" to true, "macRunTask" to false)))
        assertEquals(JsonPrimitive(false), read()["ok"])
        assertTrue(submitted.isEmpty())
        devices = devices + mac.copy(consent = mapOf("mac_run_task" to true))
        val report = read(buildJsonObject {
            put("url", url); put("focus", "time:120-180"); put("include_frames", true)
            put("source_ref", ref); put("question", "问".repeat(2000))
        })
        assertEquals(JsonPrimitive("[02:05] 演示"), report["excerpt"])
        assertEquals(JsonPrimitive(ref), report["source_ref"])
        assertEquals("mac_remote", report["executor"]!!.jsonPrimitive.content)
        assertEquals(1, report["evidence"]!!.jsonArray.size)
        assertTrue(report["outline"]!!.jsonArray.isNotEmpty())
        val call = submitted.single().second
        assertEquals(setOf("tool", "conversationId", "arguments", "waitSeconds"), call.keys)
        assertEquals(JsonPrimitive(chat.toString()), call["conversationId"])
        assertEquals(JsonPrimitive(25), call["waitSeconds"])
        assertEquals(JsonPrimitive("video.watch"), call["tool"])
        val args = call["arguments"]!!.jsonObject
        assertEquals(setOf("url", "question", "focus_start_sec", "focus_end_sec", "include_frames"), args.keys)
        assertEquals(JsonPrimitive(120), args["focus_start_sec"])
        assertEquals(JsonPrimitive(180), args["focus_end_sec"])
        assertTrue(args["question"]!!.jsonPrimitive.content.encodeToByteArray().size <= 4096)
    }

    @Test fun markedPostAndUnmarkedGetsStaySilentAndLoseCachePermission() = runBlocking {
        reply = { if (gets.get() == 0) response("pending") else response(flag = null) }
        val result = read()
        assertEquals(JsonPrimitive(true), result["ok"])
        assertNull(result["source_ref"])
        assertEquals(1, gets.get())
    }

    @Test fun legacyPollingNeverProjectsOrExposesHandle() = runBlocking {
        reply = { response(if (gets.get() < 2) "pending" else "completed", flag = null) }
        val result = read()
        assertEquals(2, gets.get())
        assertEquals(1, submitted.size)
        assertEquals(JsonPrimitive(true), result["ok"])
        assertNull(result["source_ref"])
        assertEquals(0, cancels.get())
    }

    @Test fun failureFalseMarkerAndMismatchedIdNeverSettleAsTask() = runBlocking {
        reply = { response("failed", flag = "false", error = "device_denied") }
        assertTrue(read()["limitations"].toString().contains("device_denied"))
        reply = { response(flag = "\"true\"") }
        assertNull(read()["source_ref"])
        reply = { if (gets.get() == 0) response("pending") else response(id = "foreign") }
        assertEquals(JsonPrimitive(false), read()["ok"])
        assertEquals(0, cancels.get())
    }

    @Test fun timeoutAndStopCancelOncePerPendingId() = runBlocking {
        reply = { response("pending", flag = null) }
        val result = WatchVideo(repo, timeoutMs = 900).read(input, chat.toString())
        assertTrue(result.contains("超时"))
        assertEquals(1, cancels.get())
        assertSilent()
        val job = launch { read() }
        withTimeout(5000) { while (gets.get() < 1) delay(10) }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(2, cancels.get())
        assertEquals(2, submitted.size)
        assertSilent()
    }

    @Test fun onlyTopLevelBooleanSuppressesOrdinaryTask() = runBlocking {
        val request = DeviceCallCreateRequest("device_status", conversationId = chat.toString())
        reply = { response("pending") }
        assertEquals(true, repo.createDeviceCall("mac", request).originToolOnly)
        assertSilent()
        reply = { response("pending", flag = null, result = """{"originToolOnly":true,"text":"video.watch","deliveryMode":"silent"}""") }
        repo.createDeviceCall("mac", request)
        assertEquals("running", repo.deviceTasks.value.getValue("c1").snapshot.phase)
        assertTrue("c1" in projected)
    }

    @Test fun streamAndInboxSuppressOnlyToolReceiptsBeforeProjection() = runBlocking {
        val client = repo.deliveryClient(repo.connectionGeneration.value)
        val hidden = """[{"callId":"old","tool":"video.watch","status":"completed"},
            {"callId":"new","tool":"other","originToolOnly":true,"status":"failed"}]"""
        for (payload in Json.parseToJsonElement(hidden).jsonArray) {
            repo.handleStreamEvent(client, CrossDeviceEventEnvelope(
                type = CrossDeviceEventType.DEVICE_CALL_COMPLETED, payload = payload,
            ))
        }
        assertSilent()
        assertTrue(repo.recentCrossDeviceActivities.value.isEmpty())
        inbox = hidden
        assertTrue(repo.pollCrossDeviceInbox(fullSnapshot = true)!!.callReceipts.isEmpty())
        assertSilent()
        assertTrue(repo.recentCrossDeviceActivities.value.isEmpty())
        inbox = """[{"callId":"ordinary","tool":"device_status","originToolOnly":"true",
            "result":{"originToolOnly":true,"deliveryMode":"silent"},"status":"completed"}]"""
        assertEquals("ordinary", repo.pollCrossDeviceInbox()!!.callReceipts.single().callId)
        assertEquals("ordinary", repo.incomingCallReceipts.value.single().callId)
        assertEquals("call:ordinary", repo.recentCrossDeviceActivities.value.single().id)
    }

    @Test fun missingOrCoercedCallIdAndMissingStatusNeverAuthorizeRetry() = runBlocking {
        val again = buildJsonObject { put("url", url); put("source_ref", ref) }
        read()
        for (fields in listOf(
            """{"status":"failed"}""", """{"status":"failed","callId":null}""",
            """{"status":"failed","callId":" "}""", """{"callId":""}""",
        )) {
            val before = submitted.size
            reply = {
                buildJsonObject {
                    Json.parseToJsonElement(fields).jsonObject.forEach { (key, value) -> put(key, value) }
                    put("error", buildJsonObject { put("code", "invalid_args") })
                }.toString()
            }
            assertEquals(JsonPrimitive(false), read(again)["ok"])
            assertEquals(before + 1, submitted.size)
            assertEquals(JsonPrimitive(ref), submitted.last().second["arguments"]!!.jsonObject["source_ref"])
        }
    }

    @Test fun signedParametersAndEncodedNestedResultsNeverCrossTheBoundary() = runBlocking {
        for (key in listOf("sig", "sessionid", "xsec_token", "auth_key", "X-Amz-Signature")) {
            val question = "进度 50% https://example.org/v?$key%253Dsecret"
            assertEquals(JsonPrimitive(false), read(buildJsonObject {
                put("url", url); put("question", question)
            })["ok"])
            assertEquals(JsonPrimitive(false), read(buildJsonObject { put("url", "$url&$key=secret") })["ok"])
        }
        assertTrue(submitted.isEmpty())
        assertEquals(JsonPrimitive(true), read(buildJsonObject {
            put("url", "https://example.org/cookie?topic=signature&design=1")
            put("question", "Cookie 教程 50% sig 和 sessionid 的区别")
        })["ok"])
        for (item in listOf("""{"text":"50% sig%3Dsecret"}""", """{"text":"auth_key%253Dsecret"}""",
            """{"sessionid":"secret"}""", """{"xsec_token":"secret"}""",
            """{"cookie_header":"secret"}""", """{"text":"?x-api-key=secret"}""")) {
            reply = { response(result = """{"ok":true,"outline":[$item],"evidence":["subtitles"],"excerpt":"正文"}""") }
            assertTrue(read()["limitations"].toString().contains("凭据"))
        }
    }

    @Test fun handleRequiresMatchingOwnerAndOnlyPrequeueRejectionIsRetried() = runBlocking {
        val again = buildJsonObject { put("url", url); put("source_ref", ref) }
        fun sentHandle() = submitted.last().second["arguments"]!!.jsonObject["source_ref"]
        read()
        devices = listOf(mac.copy(deviceId = "other"), mac)
        read(again)
        assertEquals("/v2/devices/mac/calls", submitted.last().first)
        assertEquals(JsonPrimitive(ref), sentHandle())
        reply = { response(result = material.replace(ref, "not-a-reference")) }
        assertNull(read(again, Uuid.random())["source_ref"])
        assertNull(sentHandle())
        read(buildJsonObject { put("url", "$url-2"); put("source_ref", ref) })
        assertNull(sentHandle())
        assertNull(read(again, null)["source_ref"])
        assertNull(sentHandle())
        devices = listOf(mac.copy(deviceId = "other"))
        read(again)
        assertNull(sentHandle())
        devices = listOf(mac)
        val before = submitted.size
        reply = { response("failed", error = "invalid_args") }
        read(again)
        assertEquals(before + 1, submitted.size)
        assertEquals(JsonPrimitive(ref), sentHandle())
        reply = { if (sentHandle() != null) response("failed", id = "", error = "invalid_args") else response(flag = null) }
        assertNull(read(again)["source_ref"])
        assertEquals(before + 3, submitted.size)
        assertNull(sentHandle())
        read(again)
        assertEquals(before + 4, submitted.size)
        assertNull(sentHandle())
    }

    @Test fun pairingChangeInvalidatesOwnershipEvenWhenIdsAreReused() = runBlocking {
        read()
        val previous = repo.connectionGeneration.value
        repo.pair(MacGatewayPairingPayload(1, "cloud", "Cloud", listOf("127.0.0.1"), server.address.port,
            "fp", "again", GatewayEndpointRole.CLOUD))
        assertNotEquals(previous, repo.connectionGeneration.value)
        read(buildJsonObject { put("url", url); put("source_ref", ref) })
        assertNull(submitted.last().second["arguments"]!!.jsonObject["source_ref"])
    }

    @Test fun narrowedRunAppliesDomainAndNetworkCapabilityRestrictions() {
        fun denied(policy: ExecutionPolicy) = ExecutionPolicyGate.denialReason("watch_video", input.toString(), policy, Json)
        assertNotNull(denied(ExecutionPolicy(allowedDomains = listOf("other.example"))))
        assertNotNull(denied(ExecutionPolicy(allowedSystemCapabilities = emptySet())))
        assertNull(denied(ExecutionPolicy(allowedDomains = listOf("example.org"))))
    }

    @Test fun attachmentFocusAndCredentialsStayOnTheLocalBranch() = runBlocking {
        var calls = 0
        val reader = WatchVideo(repo, attachments = { request, owner ->
            calls++
            assertEquals(chat.toString(), owner)
            assertEquals("demo.m4a", request.attachment)
            assertEquals(12, request.start)
            assertEquals(18, request.end)
            buildJsonObject { put("excerpt", "Authorization: Bearer sensitive-value") }
        })
        val args = buildJsonObject { put("attachment_id", "demo.m4a"); put("focus", "time:12-18") }
        val report = reader.read(args, chat.toString())
        assertTrue(report.contains("凭据"))
        assertFalse(report.contains("sensitive-value"))
        reader.read(args, null)
        reader.read(JsonObject(args + ("focus_start_sec" to JsonPrimitive(12))), chat.toString())
        reader.read(JsonObject(args + ("question" to JsonPrimitive("sig%253Dsecret"))), chat.toString())
        assertEquals(1, calls)
        assertTrue(submitted.isEmpty())
        assertSilent()
    }

    @Test fun invalidRequestsAndLocalAttachmentsNeverUseMailbox() = runBlocking {
        for (args in listOf(
            """{"attachment_id":"a1"}""", """{"url":"$url","attachment_id":"a1"}""",
            """{"url":"file:///tmp/a.mp3"}""", """{"url":"https://user@host.example/v"}""",
            """{"url":"https://example.org/v#access%5Ftoken%3Dsecret"}""",
            """{"url":"$url","question":"Cookie: secret"}""",
            """{"url":"$url","prefetched_title":"test"}""", """{"url":"$url","include_frames":"true"}""",
            """{"url":"$url","focus":"chapter:1"}""", """{"url":"$url","focus_start_sec":"2"}""",
            """{"url":"$url","focus":"time:3-3"}""", """{"url":"$url","focus_end_sec":31536001}""",
            """{"url":"$url","focus":"time:3-5","focus_start_sec":1}""",
        )) {
            val result = read(Json.parseToJsonElement(args).jsonObject)
            assertEquals(JsonPrimitive(false), result["ok"])
            assertTrue(result["limitations"]!!.jsonArray.isNotEmpty())
        }
        assertTrue(submitted.isEmpty())
        reply = { response(result = """{"ok":true,"evidence":["metadata"],"title":"Cookie 教程"}""") }
        assertEquals(JsonPrimitive(false), read()["ok"])
        reply = { response(result = """{"ok":false,"error":"没有字幕"}""") }
        assertTrue(read()["limitations"].toString().contains("没有字幕"))
        reply = { response(result = """{"ok":true,"outline":[{"text":"SESSDATA=secret"}]}""") }
        assertFalse(read().toString().contains("secret"))
    }

    @Test fun escapedUtf8BudgetsRetainQuestionHitAndFocusedEvidence() = runBlocking {
        val long = "中文🌕\"\\".repeat(2400)
        val report = buildJsonObject {
            put("ok", true)
            put("transcript_excerpt", "[00:10] 无关\n[02:05] $long\n[02:59] 末尾重点\n[03:00] 禁止越界")
            put("evidence", buildJsonArray { add("subtitles") })
        }
        reply = { response(result = report.toString()) }
        val first = read(buildJsonObject { put("url", url); put("question", "末尾重点") })
        assertTrue(first["excerpt"]!!.jsonPrimitive.content.contains("末尾重点"))
        assertTrue(first["limitations"]!!.jsonArray.isNotEmpty())
        val focused = read(buildJsonObject { put("url", url); put("focus_start_sec", 120); put("focus_end_sec", 180) })
        assertTrue(focused.toString().encodeToByteArray().size > 12_288)
        assertFalse(focused["excerpt"]!!.jsonPrimitive.content.contains("禁止越界"))
        assertFalse(focused["transcript_excerpt"]!!.jsonPrimitive.content.contains("无关"))
        assertFalse(focused.toString().contains('�'))
    }
}
