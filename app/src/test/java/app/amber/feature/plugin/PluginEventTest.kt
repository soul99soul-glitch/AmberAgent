package app.amber.feature.plugin

import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.CapabilityPermissionState
import app.amber.feature.runtime.ExecutionPolicy
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.tools.Capability
import app.amber.feature.tools.CapabilityPolicy
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.effectClass
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginEventTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { PluginFileStore(temp.newFolder()) }
    private val history = PluginObservabilityStore()
    private val wakes = mutableListOf<PluginWake>()
    private var now = System.currentTimeMillis()
    private var calls = 0
    private var body: (PluginJsHostBridge) -> PluginJsEvalOutcome = {
        PluginJsEvalOutcome.Success("""{"wake":true,"mode":"feed","dedupeKey":"x"}""", listOf("ok"))
    }
    private val engine = object : PluginJsEngine {
        override fun evaluate(scriptBody: String, inputJson: String, timeoutMs: Int, maxOutputChars: Int,
                              bridge: PluginJsHostBridge): PluginJsEvalOutcome {
            calls++
            return body(bridge)
        }
    }
    private val runtime by lazy {
        PluginEventRuntime(store, history, engine, PluginHttpFetcher(), { _, wake -> wakes.add(wake) }, { now })
    }
    private val tools by lazy {
        PluginToolFactory(store, history, AndroidPluginSourceLoader(null, store), jsEngine = engine, events = runtime)
            .createManagementTools(null) { ToolRegistry.from(emptyList()) }.associateBy { it.name }
    }
    private fun parse(json: String) = PluginJsonCodec.parseToJsonElement(json)
    private suspend fun tool(name: String, json: String): JsonObject {
        val result = tools.getValue(name).execute(parse(json)).single() as UIMessagePart.Text
        return parse(result.text).jsonObject
    }
    private fun files(fields: String) = mapOf(
        "plugin.json" to """{"id":"watch","name":"Watch",$fields}""".toByteArray(),
        "index.js" to "export function check(input, context) { return {wake:false}; }".toByteArray(),
    )
    private val interval = """"triggers":[{"id":"pulse","kind":"interval","intervalMinutes":5,"handler":"check"}]"""
    private fun state(id: String = "pulse") = store.listInstalled().single().eventStates.getValue(id)
    private suspend fun control(action: String, extra: String = "") = tool("plugin_trigger_control",
        """{"plugin_id":"watch","action":"$action","trigger_id":"pulse"$extra}""")

    @Test fun manifestAndSdkTemplate() {
        val template = proactiveSdk().getValue("template").jsonObject.mapValues { (_, v) ->
            (if (v is JsonPrimitive) v.content else v.toString()).toByteArray()
        }
        val pkg = store.validateCandidate(template)
        assertTrue(pkg.tools.isEmpty())
        assertEquals(3000, pkg.manifest.hooks.single().timeoutMs)
        assertEquals(5000, pkg.manifest.triggers.single().timeoutMs)
        assertEquals(30 * 60000L, pkg.manifest.triggers.single().nextAfter(0, ZoneId.of("UTC")))
        assertTrue(store.validateCandidate(files(interval)).manifest.tools.isEmpty())
        fun reject(fields: String, path: String) {
            val error = runCatching { store.validateCandidate(files(fields)) }.exceptionOrNull()
            assertTrue("$path: $error", error?.message?.contains(path) == true)
        }
        reject(""""tools":[]""", "tools/triggers/hooks")
        reject(interval.replace(":5", ":4"), "triggers[0].intervalMinutes")
        reject(interval.replace(":5", ":10081"), "triggers[0].intervalMinutes")
        reject(interval.replace("check", "missing"), "triggers[0].handler")
        reject(interval.replace(""""handler":"check"""", """"entry":"../bad.js""""), "triggers[0].entry")
        reject(""""triggers":[{"kind":"cron","cron":"0 1 * *","id":"x","handler":"check"}]""", "triggers[0].cron")
        reject(""""hooks":[{"event":"after_turn","timeoutMs":5001,"id":"a","handler":"check"}]""", "hooks[0].timeoutMs")
        reject(""""hooks":[{"event":"wrong","id":"a","handler":"check"}]""", "hooks[0].event")
        reject(interval.replace("\"handler\"", """"quietHours":{"start":"27:30","end":"00:00"},"handler""""), "quietHours.start")
        reject("""$interval,"hooks":[{"event":"after_turn","id":"pulse","handler":"check"}]""", "hooks[0].id")
    }

    @Test fun localCronAndQuietWindow() {
        val zone = ZoneId.of("Asia/Shanghai")
        val midnight = Instant.parse("2026-12-20T16:00:00Z").toEpochMilli()
        val window = PluginQuietHours("23:00", "07:30")
        assertTrue(window.contains(midnight - 3600000, zone))
        assertTrue(window.contains(midnight, zone))
        assertFalse(window.contains(midnight + 450 * 60000, zone))
        val cron = PluginEvent(kind = "cron", cron = "*/15 9-10 * * 1-5")
        assertEquals(midnight + 9 * 3600000, cron.nextAfter(midnight, zone))
        val item = cron.copy(quietHours = window)
        val local = Instant.ofEpochMilli(midnight).atZone(zone).withZoneSameLocal(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val wake = PluginWake(wake = true)
        assertEquals("suppressed_quiet_hours", wake.suppression(item, PluginEventState(), local, false))
        assertNull(wake.copy(urgency = "high").suppression(item, PluginEventState(), local, false))
    }

    @Test fun dryRunAndReadDoNotExposeStorageOrTurnBody() = runBlocking {
        val candidate = files("""$interval,"hooks":[{"event":"after_turn","id":"h","handler":"check","input":{"apiKey":"privateValue"}}]""")
        store.applyPlugin(candidate + ("index.js" to (candidate.getValue("index.js").decodeToString() +
            "\nconst secret = 'hardcodedValue';").toByteArray()))
        store.kvStoreFor("watch").set("kv", "\"privateStorage\"")
        body = { bridge ->
            assertNull(bridge.kvStore.get("kv"))
            bridge.kvStore.set("kv", "2")
            val ctx = bridge.eventContext!!
            assertEquals("dry_run", ctx.getValue("source").jsonPrimitive.content)
            assertFalse(ctx.toString().contains("forbidden"))
            PluginJsEvalOutcome.Success("""{"wake":true,"mode":"notify"}""", listOf("sample"))
        }
        for (selector in listOf(""""trigger_id":"pulse"""", """"hook_event":"after_turn"""")) {
            val result = tool("plugin_test", """{"plugin_id":"watch",$selector,"mock_context":{"turn":{"turnId":"t","body":"forbidden"},"apiKey":"forbidden"}}""")
            assertTrue(result.getValue("ok").jsonPrimitive.boolean && result.getValue("dryRun").jsonPrimitive.boolean)
            assertTrue(result.keys.containsAll(listOf("wakeDecision","logs","durationMs","rawResult","wouldSuppressReason")))
        }
        assertEquals("\"privateStorage\"", store.kvStoreFor("watch").get("kv"))
        assertTrue(wakes.isEmpty())
        assertNull(state().lastRunAtMs)
        val read = tool("plugin_read", """{"plugin_id":"watch"}""")
        assertTrue(read.getValue("files").jsonObject.keys.containsAll(listOf("plugin.json", "index.js")))
        for (value in listOf("privateValue","hardcodedValue","privateStorage")) assertFalse(read.toString().contains(value))
    }

    @Test fun controlPersistsAndCoalescesDueWakes() = runBlocking {
        store.applyPlugin(files(interval))
        val due = runtime.nextDue()!!
        now = due - 1
        runtime.dispatch()
        assertEquals(0, calls)
        now = due
        runtime.dispatch()
        runtime.dispatch()
        assertEquals(1, calls)
        assertEquals(now + 300000, runtime.nextDue())
        control("run_now")
        assertEquals("suppressed_dedupe", state().reason)
        body = { PluginJsEvalOutcome.Success("""{"wake":true,"dedupeKey":"y"}""", emptyList()) }
        control("run_now")
        assertEquals("suppressed_cooldown", state().reason)
        assertEquals(1, wakes.size)
        control("update", ""","interval_minutes":9,"cooldown_minutes":0,"quiet_hours":{"start":"01:00","end":"01:00"}""")
        control("run_now")
        assertEquals(2, wakes.size)
        assertEquals(9, PluginFileStore(store.baseDirectory).listInstalled().single().eventStates.getValue("pulse").intervalMinutes)
        control("disable")
        assertNull(runtime.nextDue())
        assertFalse(control("run_now").getValue("ok").jsonPrimitive.boolean)
        control("enable")
        assertNotNull(runtime.nextDue())
        assertEquals(1, control("status").getValue("status").jsonArray.size)
        val controlTool = tools.getValue("plugin_trigger_control")
        assertEquals(ToolEffectClass.READ_ONLY, controlTool.effectClass("""{"action":"status"}"""))
        assertEquals(ToolEffectClass.NON_IDEMPOTENT_WRITE, controlTool.effectClass("""{"action":"run_now"}"""))
    }

    @Test fun backoffAndHotImportPreserveKv() = runBlocking {
        val dir = temp.newFolder()
        files(interval).forEach { (path, bytes) -> dir.resolve(path).writeBytes(bytes) }
        val args = """{"workspace_directory":"${dir.absolutePath}"}"""
        tool("plugin_import", args)
        store.kvStoreFor("watch").set("snapshot", "42")
        body = { PluginJsEvalOutcome.TimedOut(5000) }
        repeat(3) { control("run_now") }
        assertEquals(3, state().consecutiveFailures)
        assertEquals(now + 600000L, runtime.nextDue())
        control("run_now")
        assertEquals(3, calls)
        now += 600000L
        runtime.dispatch()
        assertEquals(now + 1200000L, runtime.nextDue())
        dir.resolve("index.js").appendText("\n// fixed")
        tool("plugin_import", args)
        assertEquals(0, state().consecutiveFailures)
        assertNull(state().backoffUntilMs)
        assertEquals("42", store.kvStoreFor("watch").get("snapshot"))
        control("run_now")
        control("enable")
        assertEquals(0, state().consecutiveFailures)
    }

    @Test fun hooksAreThrottledNonRecursiveAndNeverRequestApproval() = runBlocking {
        val candidate = files(""""tools":[{"name":"audit","script":"scripts/a.js","host_tools":["file_write"]}],
            "hooks":[{"id":"a","event":"after_turn","handler":"audit"},{"id":"f","event":"on_foreground","handler":"audit"}]""")
        store.applyPlugin(candidate + ("scripts/a.js" to "return {};".toByteArray()))
        body = {
            assertTrue(it.callHostTool("file_write", "{}").contains("__error"))
            PluginJsEvalOutcome.Success("""{"wake":true}""", emptyList())
        }
        runtime.dispatch("after_turn", PluginTurn("r", 3, false), true)
        assertEquals("suppressed_recursive", state("a").reason)
        assertTrue(wakes.isEmpty())
        runtime.dispatch("on_foreground")
        now += 59999
        runtime.dispatch("on_foreground")
        assertEquals(2, calls)
        now++
        runtime.dispatch("on_foreground")
        assertEquals(3, calls)
        assertTrue(history.eventsJson().contains("denied"))
    }

    @Test fun reentryAndStaleDeliveryAreRejected() = runBlocking {
        store.applyPlugin(files(interval))
        val started = CompletableDeferred<Unit>()
        store.kvStoreFor("watch").set("snapshot", "1")
        val release = CompletableDeferred<Unit>()
        body = {
            started.complete(Unit)
            runBlocking { release.await() }
            assertNotNull(it.kvStore.set("snapshot", "2"))
            assertFalse(it.kvStore.delete("snapshot"))
            PluginJsEvalOutcome.Success("""{"wake":true}""", emptyList())
        }
        val first = async { control("run_now") }
        started.await()
        try {
            assertEquals("already_running", control("run_now").getValue("result").jsonPrimitive.content)
            store.applyPlugin(files(interval.replace(":5", ":6")))
        } finally {
            release.complete(Unit)
        }
        assertEquals("stale", first.await().getValue("result").jsonPrimitive.content)
        assertEquals("1", store.kvStoreFor("watch").get("snapshot"))
        assertTrue(wakes.isEmpty())
    }

    @Test fun wakeIsExplicitAndBounded() {
        assertFalse(PluginWake.parse(parse("""{"wake":"true"}""")).wake)
        assertFalse(PluginWake.parse(JsonNull).wake)
        val masked = safePluginText("https://name:hidden@example.org?token=hidden&api_key=hidden")
        assertFalse(masked.contains("hidden"))
        val wake = PluginWake.parse(parse("""{"wake":true,"summary":"${"x".repeat(260)}","payload":{"data":"${"汉".repeat(1400)}"}}"""))
        assertEquals(240, wake.summary.length)
        assertTrue(wake.payload.isEmpty())
    }

    @Test fun autoApprovedRunNowUsesDispatcherNetworkPolicy() = runBlocking {
        store.applyPlugin(files("""$interval,"capabilities":{"networkDomains":["example.com"]}"""))
        val requests = mutableListOf<String>()
        val http = PluginHttpFetcher(transport = { url, _, _, _, _ ->
            requests += url.host
            PluginHttpResponse(200, emptyMap(), "ok".toByteArray())
        })
        body = { bridge ->
            val response = bridge.httpFetch("https://api.example.com/check", "{}")
            PluginJsEvalOutcome.Success(response, emptyList())
        }
        val events = PluginEventRuntime(store, history, engine, http, { _, _ -> error("unexpected wake") })
        val control = events.controlTool()
        val dispatcher = AgentToolDispatcher(Json, PermissionDecisionResolver())
        suspend fun execute(action: String, policy: ExecutionPolicy, permissions: CapabilityPermissionState = CapabilityPermissionState()) {
            val result = dispatcher.execute(
                tool = UIMessagePart.Tool(
                    toolCallId = "event-$action-$calls", toolName = control.name,
                    input = """{"plugin_id":"watch","trigger_id":"pulse","action":"$action"}""",
                    approvalState = ToolApprovalState.Auto,
                ),
                toolDef = control, autoApproveTools = action != "status", autoApproveHighRiskTools = false,
                executionPolicy = policy, capabilityPermissions = permissions,
            )
            assertTrue(result?.isExecuted == true)
        }
        val allowed = ExecutionPolicy(allowedDomains = listOf("example.com"))
        execute("status", allowed)
        assertEquals(0, calls)
        execute("run_now", allowed)
        assertEquals(listOf("api.example.com"), requests)
        execute("run_now", allowed.copy(allowedDomains = listOf("elsewhere.test")))
        execute("run_now", allowed.copy(allowedSystemCapabilities = emptySet()))
        execute("run_now", allowed, CapabilityPermissionState(mapOf(Capability.NETWORK_CONNECT to CapabilityPolicy.DISABLED)))
        assertEquals(4, calls)
        assertEquals(1, requests.size)
    }

    @Test fun nullAndBlankOptionalFieldsPreserveOverridesAndDryRunDefaults() = runBlocking {
        store.applyPlugin(files(interval))
        control("update", ""","interval_minutes":9,"cooldown_minutes":2,"quiet_hours":{"start":"23:00","end":"07:00"}""")
        for (absent in listOf("null", "\"  \"")) {
            control("update", ""","interval_minutes":$absent,"cron":$absent,"cooldown_minutes":$absent,"quiet_hours":$absent""")
            assertEquals(9, state().intervalMinutes)
            assertEquals(2, state().cooldownMinutes)
            assertEquals(PluginQuietHours("23:00", "07:00"), state().quietHours)
            val test = tool("plugin_test", """{"plugin_id":"watch","trigger_id":"pulse","hook_event":$absent,
                "input":$absent,"inputs":$absent,"mock_context":$absent}""")
            assertEquals(JsonPrimitive(true), test["ok"])
        }
        assertEquals(2, calls)
        assertTrue(wakes.isEmpty())
    }

    @Test fun failedDeliveryDoesNotConsumeCooldownOrDedupe() = runBlocking {
        store.applyPlugin(files(interval))
        control("run_now")
        val previous = state()
        now += 16 * 60_000L
        body = { PluginJsEvalOutcome.Success("""{"wake":true,"dedupeKey":"new"}""", emptyList()) }
        val failing = PluginEventRuntime(store, history, engine, PluginHttpFetcher(), { _, _ -> error("offline") }, { now })
        val plugin = store.listInstalled().single()
        assertEquals("failed", failing.run(plugin, plugin.pkg.manifest.triggers.single()))
        assertEquals("delivery_failed", state().reason)
        assertEquals(previous.lastWakeAtMs, state().lastWakeAtMs)
        assertEquals(previous.lastDedupeKey, state().lastDedupeKey)
        assertEquals(JsonPrimitive("woke"), control("run_now")["result"])
        assertEquals("new", state().lastDedupeKey)
    }
    @Test fun coalescingAndSkippingAdvanceFromOriginalDeadline() = runBlocking {
        store.applyPlugin(files(interval))
        val first = runtime.nextDue()!!
        val period = 300_000L
        now = first + 3 * period + 42_000
        body = { bridge ->
            assertEquals(first, bridge.eventContext!!.getValue("scheduledForMs").jsonPrimitive.long)
            assertEquals(4, bridge.eventContext!!.getValue("missedCount").jsonPrimitive.int)
            PluginJsEvalOutcome.Success("null", emptyList())
        }
        runtime.dispatch()
        runtime.dispatch()
        assertEquals(1, calls)
        assertEquals(first + 4 * period, runtime.nextDue())
        val updated = control("update", ""","missed_policy":"skip"""")
        assertEquals(JsonPrimitive("skip"), updated["status"]!!.jsonArray.single().jsonObject["missedPolicy"])
        val second = runtime.nextDue()!!
        now = second + 2 * period + 120_000
        runtime.dispatch()
        assertEquals(second + 3 * period, runtime.nextDue())
        assertEquals(1, calls)
        val cron = PluginEvent(kind = "cron", cron = "*/15 * * * *")
        assertEquals(PluginDue(0, 3, 2_700_000), cron.due(0, 2_000_000, ZoneId.of("UTC")))
    }

    @Test fun skipToleratesJitterButSkipsAtGraceAndAcrossPeriods() = runBlocking {
        suspend fun checkWindow(schedule: String, graceMs: Long) {
            store.applyPlugin(files(""""triggers":[{"id":"pulse","handler":"check","missedPolicy":"skip",$schedule}]"""))
            val before = calls
            now = requireNotNull(runtime.nextDue()) + graceMs - 1
            runtime.dispatch()
            assertEquals(before + 1, calls)
            now = requireNotNull(runtime.nextDue()) + graceMs
            runtime.dispatch()
            assertEquals(before + 1, calls)
            assertTrue(requireNotNull(runtime.nextDue()) > now)
        }
        checkWindow(""""kind":"interval","intervalMinutes":5""", 150_000L)
        checkWindow(""""kind":"heartbeat"""", 300_000L)
        checkWindow(""""kind":"cron","cron":"*/10 * * * *"""", 300_000L)

        // A second cron occurrence has arrived even though the first is only one minute late.
        store.applyPlugin(files(""""triggers":[{"id":"pulse","handler":"check","kind":"cron","cron":"* * * * *","missedPolicy":"skip"}]"""))
        now = requireNotNull(runtime.nextDue()) + 60_000L
        runtime.dispatch()
        assertEquals(3, calls)
        assertEquals(now + 60_000L, runtime.nextDue())
    }

    @Test fun excludedConversationsSkipVoiceAndTurnHooksWithoutExposingRoutingId() = runBlocking {
        store.applyPlugin(files(""""capabilities":{"excludeConversationIds":["private"]},"hooks":[
            {"id":"voice","event":"voice_call.ended","handler":"check"},
            {"id":"turn","event":"after_turn","handler":"check"}]"""))
        body = { bridge ->
            assertFalse(bridge.eventContext!!.containsKey("conversationId"))
            PluginJsEvalOutcome.Success("null", emptyList())
        }
        suspend fun dispatchBoth(id: String) {
            val metadata = buildJsonObject { put("conversationId", id); put("callId", "call") }
            runtime.dispatch("voice_call.ended", metadata = metadata)
            runtime.dispatch("after_turn", PluginTurn("t", 0, false), metadata = metadata)
        }
        dispatchBoth("private")
        assertEquals(0, calls)
        assertNull(state("voice").lastRunAtMs)
        assertNull(state("turn").lastRunAtMs)
        dispatchBoth("included")
        assertEquals(2, calls)
    }

    @Test fun v15ValidationAndDailyTemplate() {
        val template = proactiveSdk().getValue("dailyJournal").jsonObject.mapValues { (_, v) ->
            (if (v is JsonPrimitive) v.content else v.toString()).toByteArray()
        }
        val pkg = store.validateCandidate(template)
        assertTrue(pkg.manifest.capabilities.historyRead)
        assertEquals("save", pkg.tools.single().toolName)
        assertFalse(store.canReadHistory(pkg))
        fun reject(fields: String, path: String) {
            val error = runCatching { store.validateCandidate(files(fields)) }.exceptionOrNull()
            assertTrue("$error", error?.message?.contains(path) == true)
        }
        reject("""$interval,"capabilities":{"historyRead":"true"}""", "historyRead")
        reject(interval.replace("\"handler\"", """"missedPolicy":"replay","handler""""), "missedPolicy")
        reject(interval.replace("\"handler\"", """"subagent":{"instructions":"write","maxTurns":11},"handler""""), "subagent.maxTurns")
        assertTrue(runCatching { PluginSubagentSpec(instructions = "x", allowedTools = listOf("subagent_start")).authorized(true) }.isFailure)
    }

    @Test fun newHooksOnlyExposeMetadataAndSubagentDryRunIsInert() = runBlocking {
        val manifest = files(""""hooks":[{"id":"arch","event":"conversation.archived","handler":"check"},
            {"id":"call","event":"voice_call.ended","handler":"check"}],"capabilities":{"historyRead":true}""")
        store.applyPlugin(manifest)
        val result = """{"wake":true,"mode":"subagent","subagent":{"instructions":"write"}}"""
        body = { bridge ->
            val ctx = bridge.eventContext!!
            assertFalse(ctx.toString().contains("forbidden"))
            if (ctx["hookEvent"] == JsonPrimitive("conversation.archived")) {
                assertEquals(JsonPrimitive("episode"), ctx["episodeId"])
                assertNull(ctx["callId"])
            } else {
                assertEquals(JsonPrimitive(3), ctx["turnCount"])
                assertNull(ctx["episodeId"])
            }
            PluginJsEvalOutcome.Success(result, emptyList())
        }
        val meta = """{"conversationId":"c","episodeId":"episode","messageCount":7,"callId":"v","durationSec":20,"turnCount":3,"text":"forbidden"}"""
        val preview = tool("plugin_test", """{"plugin_id":"watch","hook_event":"conversation.archived","mock_context":$meta}""")
        val child = preview["wakeDecision"]!!.jsonObject["subagent"]!!.jsonObject
        assertEquals(JsonPrimitive(6), child["maxTurns"])
        assertEquals(parse("""["plugin_self","history_read"]"""), child["allowedTools"])
        assertTrue(wakes.isEmpty())
        runtime.dispatch("voice_call.ended", metadata = parse(meta).jsonObject)
        assertEquals("subagent", wakes.single().mode)
        val unprivileged = PluginWake.parse(parse(result))
        assertEquals(listOf("plugin_self"), unprivileged.subagent!!.allowedTools)
        assertEquals("suppressed_recursive", unprivileged.suppression(PluginEvent(event = "after_turn"), PluginEventState(), now, true))
        assertTrue(runCatching { PluginWake.parse(parse(result.replace("\"write\"", "\"write\",\"maxTurns\":11"))) }.isFailure)
        assertTrue(runCatching { PluginWake.parse(parse("""{"wake":true,"mode":"subagent"}""")) }.isFailure)
    }
}
