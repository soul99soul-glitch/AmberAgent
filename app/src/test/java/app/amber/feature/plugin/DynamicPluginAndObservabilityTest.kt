package app.amber.feature.plugin

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.CapabilityPermissionContext
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class DynamicPluginAndObservabilityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    // ── §2 JSON Schema Vocabulary & Enforcement ─────────────────────────────

    @Test
    fun `json schema validates and enforces minItems maxItems minLength maxLength minimum maximum and default`() {
        val schema = PluginJsonSchema.parse(
            """
            {
              "type": "object",
              "properties": {
                "tags": {
                  "type": "array",
                  "items": { "type": "string", "minLength": 2, "maxLength": 5 },
                  "minItems": 1,
                  "maxItems": 2,
                  "default": ["ok"]
                },
                "score": {
                  "type": "number",
                  "minimum": 0,
                  "maximum": 100,
                  "default": 50
                }
              },
              "required": ["tags"],
              "additionalProperties": false
            }
            """.trimIndent()
        )
        assertTrue(schema.inputSchemaIssues.isEmpty())

        // Valid input passes
        val valid = json.parseToJsonElement("""{"tags":["ab","xyz"],"score":99.5}""")
        assertTrue(schema.validateValue(valid).isEmpty())

        // maxItems violation
        val tooMany = json.parseToJsonElement("""{"tags":["aa","bb","cc"]}""")
        val maxItemsIssues = schema.validateValue(tooMany)
        assertTrue(maxItemsIssues.any { it.path == "$.tags" && "maxItems" in it.message })

        // minItems violation
        val tooFew = json.parseToJsonElement("""{"tags":[]}""")
        assertTrue(schema.validateValue(tooFew).any { it.path == "$.tags" && "minItems" in it.message })

        // minLength & maxLength violations
        val badLen = json.parseToJsonElement("""{"tags":["a","toolong"]}""")
        val lenIssues = schema.validateValue(badLen)
        assertTrue(lenIssues.any { it.path == "$.tags[0]" && "minLength" in it.message })
        assertTrue(lenIssues.any { it.path == "$.tags[1]" && "maxLength" in it.message })

        // minimum & maximum violations
        assertTrue(schema.validateValue(json.parseToJsonElement("""{"tags":["ok"],"score":-1}""")).any { "minimum" in it.message })
        assertTrue(schema.validateValue(json.parseToJsonElement("""{"tags":["ok"],"score":101}""")).any { "maximum" in it.message })

        // Preserves constraints in InputSchema.Obj for provider forwarding
        val wireObj = schema.toInputSchemaObj()
        assertEquals(2, wireObj.properties["tags"]?.jsonObject?.get("maxItems")?.jsonPrimitive?.int)
        assertEquals(50, wireObj.properties["score"]?.jsonObject?.get("default")?.jsonPrimitive?.int)
    }

    @Test
    fun `json schema rejects invalid constraint bounds and unknown keywords`() {
        try {
            PluginJsonSchema.parse("""{"type":"array","minItems":3,"maxItems":1}""")
            fail("Expected invalid maxItems < minItems")
        } catch (e: PluginJsonSchemaException) {
            assertEquals("$.maxItems", e.issue.path)
        }

        try {
            PluginJsonSchema.parse("""{"type":"object","properties":{"a":{"type":"string","pattern":"^x"}}}""")
            fail("Expected unknown keyword rejection")
        } catch (e: PluginJsonSchemaException) {
            assertEquals("$.properties.a.pattern", e.issue.path)
        }
    }

    // ── §1 Plugin Import, Ergonomics, Lifecycle & Dynamic Tools ─────────────

    @Test
    fun `plugin_import accepts empty optional params defaults enable=true and exposes dynamic tool`() = runBlocking {
        val baseDir = tempFolder.newFolder("amber-data")
        val candidateDir = createSamplePluginDir("text_metrics")

        val store = PluginFileStore(baseDir)
        val obs = PluginObservabilityStore()
        val fakeEngine = FakePluginJsEngine { _, inputJson, _, _, bridge ->
            // Verify storage + host.catalog + host.plugins are wired
            bridge.kvStore.set("last_input", inputJson)
            val catalog = json.parseToJsonElement(bridge.catalogJson()).jsonArray
            val result = buildJsonObject {
                put("count", 2)
                put("catalogCount", catalog.size)
                put("kvKeys", buildJsonArray { bridge.kvStore.keys().forEach { add(JsonPrimitive(it)) } })
            }
            PluginJsEvalOutcome.Success(resultJson = result.toString(), logs = listOf("[LOG] ok"))
        }
        val factory = PluginToolFactory(
            store = store,
            observabilityStore = obs,
            sourceLoader = AndroidPluginSourceLoader(workspaceManager = null, store = store),
            jsEngine = fakeEngine,
        )
        val primitives = ToolRegistry.from(
            listOf(
                Tool(
                    name = "get_time_info",
                    description = "Get current time",
                    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
                    execute = { listOf(UIMessagePart.Text("""{"time":"2026-12-20"}""")) },
                )
            )
        )
        val mgmt = factory.createManagementTools(runId = "run-1", primitivesProvider = { primitives })
            .associateBy { it.name }

        // 1. plugin_sdk documents host.* and new JSON Schema keywords
        val sdkText = (mgmt.getValue("plugin_sdk").execute(JsonObject(emptyMap())).first() as UIMessagePart.Text).text
        assertTrue(sdkText.contains("host.executionHistory"))
        assertTrue(sdkText.contains("host.plugins()"))
        assertTrue(sdkText.contains("host.metrics"))
        assertTrue(sdkText.contains("host.events"))
        assertTrue(sdkText.contains("minItems"))
        assertTrue(sdkText.contains("maxItems"))
        assertTrue(sdkText.contains("default"))

        // 2. plugin_import with empty optional archive_path & expected_candidate_hash -> treated as absent, enabled by default
        val importRes = (mgmt.getValue("plugin_import").execute(
            buildJsonObject {
                put("workspace_directory", candidateDir.absolutePath)
                put("archive_path", "")
                put("expected_candidate_hash", "")
            }
        ).first() as UIMessagePart.Text).text
        val importObj = json.parseToJsonElement(importRes).jsonObject
        assertTrue(importObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals("text_metrics", importObj["id"]!!.jsonPrimitive.content)
        assertTrue(importObj["enabled"]!!.jsonPrimitive.boolean)

        // 3. Dynamic tool plugin__text_metrics__summarize is immediately exposed and runnable
        val dynamicTools = factory.createDynamicPluginTools(runId = "run-1", primitivesProvider = { primitives })
        assertEquals(listOf("plugin__text_metrics__summarize"), dynamicTools.map { it.name })
        val callOut = (dynamicTools.first().execute(
            buildJsonObject {
                put("texts", buildJsonArray { add(JsonPrimitive("a")); add(JsonPrimitive("b")) })
            }
        ).first() as UIMessagePart.Text).text
        val callObj = json.parseToJsonElement(callOut).jsonObject
        assertTrue(callObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals(2, callObj["result"]!!.jsonObject["count"]!!.jsonPrimitive.int)
        assertEquals(listOf("last_input"), store.kvStoreFor("text_metrics").keys())

        // 4. plugin_test uses ephemeral KV and does NOT pollute disk KV
        val testOut = (mgmt.getValue("plugin_test").execute(
            buildJsonObject {
                put("workspace_directory", candidateDir.absolutePath)
                put("tool", "summarize")
                put("inputs", buildJsonObject {
                    put("texts", buildJsonArray { add(JsonPrimitive("x")) })
                })
            }
        ).first() as UIMessagePart.Text).text
        val testObj = json.parseToJsonElement(testOut).jsonObject
        assertTrue(testObj["ok"]!!.jsonPrimitive.boolean)
        assertTrue(testObj["candidate_test"]!!.jsonPrimitive.boolean)

        // 5. Disable & delete directly by id (expected_hash omitted)
        mgmt.getValue("plugin_disable").execute(buildJsonObject { put("id", "text_metrics") })
        assertTrue(factory.createDynamicPluginTools("run-1") { primitives }.isEmpty())

        mgmt.getValue("plugin_enable").execute(buildJsonObject { put("id", "text_metrics") })
        assertEquals(1, factory.createDynamicPluginTools("run-1") { primitives }.size)

        mgmt.getValue("plugin_delete").execute(buildJsonObject { put("id", "text_metrics") })
        assertTrue(store.listInstalled().isEmpty())
        assertFalse(File(store.dataDirectory, "text_metrics.json").exists())
    }

    @Test
    fun `plugin file store resolves ancestor symlink cleanly and rejects internal symlinks`() {
        val realParent = tempFolder.newFolder("real-parent")
        val pluginDir = createSamplePluginDir("sym_demo", parentDir = realParent)
        val linkParent = File(tempFolder.root, "link-parent")
        Files.createSymbolicLink(linkParent.toPath(), realParent.toPath())

        val store = PluginFileStore(tempFolder.newFolder("store-base"))
        val viaLinkDir = File(linkParent, "sym_demo")
        val files = store.readPackageFilesFromDirectory(viaLinkDir)
        assertTrue("plugin.json" in files)
        assertTrue("scripts/summarize.js" in files)

        // Symlink inside the package must be rejected
        val outside = tempFolder.newFile("secret.txt").apply { writeText("secret") }
        Files.createSymbolicLink(File(pluginDir, "README.md").toPath(), outside.toPath())
        try {
            store.readPackageFilesFromDirectory(pluginDir)
            fail("Expected internal symlink rejection")
        } catch (e: PluginFileStoreException) {
            assertEquals("invalid_path", e.code)
        }
    }

    // ── §1.3 KV Store & HTTP Domain Whitelist ───────────────────────────────

    @Test
    fun `plugin KV store enforces CRUD empty key non-JSON and 1 MiB quota`() {
        val kv = PluginKVStore.ephemeral()
        assertNull(kv.get("missing"))
        assertNotNull(kv.set("", """"v""""))
        assertNotNull(kv.set("k", "{not-json"))
        assertNull(kv.set("counter", "42"))
        assertEquals("42", kv.get("counter"))
        assertEquals(listOf("counter"), kv.keys())
        assertTrue(kv.delete("counter"))
        assertFalse(kv.delete("counter"))

        val oversized = "\"${"a".repeat(PluginLimits.MAX_KV_BYTES + 16)}\""
        val err = kv.set("big", oversized)
        assertNotNull(err)
        assertTrue(err!!.contains("上限"))
    }

    @Test
    fun `plugin http fetch enforces HTTPS domain whitelist redirects and 512 KiB cap`() {
        val fetcher = PluginHttpFetcher(
            transport = { url, _, _, _, _ ->
                when (url.host) {
                    "api.example.com" -> when (url.encodedPath) {
                        "/ok" -> PluginHttpResponse(
                            statusCode = 200,
                            headers = mapOf("Content-Type" to "application/json"),
                            body = """{"hello":"world"}""".toByteArray(),
                        )
                        "/redirect-evil" -> PluginHttpResponse(
                            statusCode = 302,
                            headers = emptyMap(),
                            body = ByteArray(0),
                            redirectLocation = "https://evil.org/steal",
                        )
                        "/redirect-http" -> PluginHttpResponse(
                            statusCode = 302,
                            headers = emptyMap(),
                            body = ByteArray(0),
                            redirectLocation = "http://api.example.com/downgrade",
                        )
                        "/huge" -> PluginHttpResponse(
                            statusCode = 200,
                            headers = emptyMap(),
                            body = ByteArray(PluginLimits.MAX_HTTP_RESPONSE_BYTES + 10),
                        )
                        else -> PluginHttpResponse(404, emptyMap(), ByteArray(0))
                    }
                    else -> PluginHttpResponse(200, emptyMap(), "ok".toByteArray())
                }
            },
        )
        val deadline = System.currentTimeMillis() + 10_000L
        val allowed = listOf("example.com")

        // Allowed HTTPS subdomain succeeds
        val okRes = json.parseToJsonElement(
            fetcher.fetchJson("https://api.example.com/ok", "{}", allowed, deadline)
        ).jsonObject
        assertTrue(okRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(200, okRes["status"]!!.jsonPrimitive.int)
        assertEquals("world", okRes["json"]!!.jsonObject["hello"]!!.jsonPrimitive.content)

        // Plain HTTP rejected
        val httpRes = json.parseToJsonElement(
            fetcher.fetchJson("http://api.example.com/ok", "{}", allowed, deadline)
        ).jsonObject
        assertTrue(httpRes["__error"]!!.jsonPrimitive.content.contains("HTTPS"))

        // Undeclared domain rejected
        val blockedRes = json.parseToJsonElement(
            fetcher.fetchJson("https://other.org/data", "{}", allowed, deadline)
        ).jsonObject
        assertTrue(blockedRes["__error"]!!.jsonPrimitive.content.contains("networkDomains"))

        // Redirect to undeclared domain rejected
        val redirEvil = json.parseToJsonElement(
            fetcher.fetchJson("https://api.example.com/redirect-evil", "{}", allowed, deadline)
        ).jsonObject
        assertTrue(redirEvil["__error"]!!.jsonPrimitive.content.contains("重定向被拒绝"))

        // Redirect downgrade to HTTP rejected
        val redirHttp = json.parseToJsonElement(
            fetcher.fetchJson("https://api.example.com/redirect-http", "{}", allowed, deadline)
        ).jsonObject
        assertTrue(redirHttp["__error"]!!.jsonPrimitive.content.contains("重定向被拒绝"))

        // >512 KiB response rejected
        val hugeRes = json.parseToJsonElement(
            fetcher.fetchJson("https://api.example.com/huge", "{}", allowed, deadline)
        ).jsonObject
        assertTrue(hugeRes["__error"]!!.jsonPrimitive.content.contains("524288"))

        // Host header override rejected
        val hostOverride = json.parseToJsonElement(
            fetcher.fetchJson("https://api.example.com/ok", """{"headers":{"Host":"evil.org"}}""", allowed, deadline)
        ).jsonObject
        assertTrue(hostOverride["__error"]!!.jsonPrimitive.content.contains("目标主机"))
    }

    // ── §3 Read-Only Self-Observability SDK (host.*) ────────────────────────

    @Test
    fun `observability executionHistory enforces 8 fields run isolation and honest deterministic verificationOf`() {
        var clock = 1_000L
        val obs = PluginObservabilityStore(nowMs = { clock += 10L; clock })

        // Other session/run must NOT leak into run-A
        obs.recordToolCall(
            callId = "other-1",
            toolName = "file_write",
            runId = "run-other",
            status = PluginObservabilityStore.CallStatus.SUCCEEDED,
            durationMs = 12,
            parsedArgs = json.parseToJsonElement("""{"path":"/workspace/notes.md","content":"SECRET_VALUE"}"""),
        )

        // Run A: write -> read same path (deterministic link) -> write another path (unverified)
        obs.recordToolCall(
            callId = "c1",
            toolName = "file_write",
            runId = "run-A",
            status = PluginObservabilityStore.CallStatus.SUCCEEDED,
            durationMs = 20,
            parsedArgs = json.parseToJsonElement("""{"path":"/workspace/a.txt","content":"TOP_SECRET_123"}"""),
        )
        obs.recordToolCall(
            callId = "c2",
            toolName = "file_read",
            runId = "run-A",
            status = PluginObservabilityStore.CallStatus.SUCCEEDED,
            durationMs = 5,
            parsedArgs = json.parseToJsonElement("""{"path":"a.txt"}"""),
        )
        obs.recordToolCall(
            callId = "c3",
            toolName = "file_write",
            runId = "run-A",
            status = PluginObservabilityStore.CallStatus.SUCCEEDED,
            durationMs = 15,
            parsedArgs = json.parseToJsonElement("""{"path":"b.txt"}"""),
        )
        obs.recordToolCall(
            callId = "c4",
            toolName = "file_read",
            runId = "run-A",
            status = PluginObservabilityStore.CallStatus.SUCCEEDED,
            durationMs = 7,
            parsedArgs = json.parseToJsonElement("""{"path":"unrelated.txt"}"""),
        )

        val rawHistory = obs.executionHistoryJson(currentRunId = "run-A", scope = "current_task", limit = 100)
        // Must NEVER leak raw args or secret content or cross-session records
        assertFalse(rawHistory.contains("TOP_SECRET_123"))
        assertFalse(rawHistory.contains("SECRET_VALUE"))
        assertFalse(rawHistory.contains("other-1"))

        val items = json.parseToJsonElement(rawHistory).jsonArray
        assertEquals(4, items.size)

        val expectedKeys = setOf(
            "callId", "toolName", "sequence", "status",
            "durationMs", "errorCode", "verificationStatus", "verificationOf",
        )
        items.forEach { el ->
            assertEquals(expectedKeys, el.jsonObject.keys)
        }

        // c1 was deterministically verified by c2
        assertEquals("c1", items[0].jsonObject["callId"]!!.jsonPrimitive.content)
        assertEquals("verified", items[0].jsonObject["verificationStatus"]!!.jsonPrimitive.content)
        assertEquals("null", items[0].jsonObject["verificationOf"].toString())

        assertEquals("c2", items[1].jsonObject["callId"]!!.jsonPrimitive.content)
        assertEquals("not_applicable", items[1].jsonObject["verificationStatus"]!!.jsonPrimitive.content)
        assertEquals("c1", items[1].jsonObject["verificationOf"]!!.jsonPrimitive.content)

        // c3 was NOT verified by unrelated c4
        assertEquals("c3", items[2].jsonObject["callId"]!!.jsonPrimitive.content)
        assertEquals("unverified", items[2].jsonObject["verificationStatus"]!!.jsonPrimitive.content)
        assertEquals("null", items[3].jsonObject["verificationOf"].toString())
        assertEquals("not_applicable", items[3].jsonObject["verificationStatus"]!!.jsonPrimitive.content)
    }

    @Test
    fun `observability metrics plugins events enforce caps and whitelisted event kinds`() {
        var clock = 10_000L
        val obs = PluginObservabilityStore(nowMs = { clock += 5L; clock })

        // Push > 300 calls to confirm 300-entry ring cap
        repeat(320) { idx ->
            obs.recordToolCall(
                callId = "call-$idx",
                toolName = if (idx % 2 == 0) "file_read" else "file_write",
                runId = "run-cap",
                status = if (idx % 10 == 0) PluginObservabilityStore.CallStatus.FAILED else PluginObservabilityStore.CallStatus.SUCCEEDED,
                durationMs = (idx % 50).toLong() + 10L,
                errorCode = if (idx % 10 == 0) "io_err" else null,
            )
        }

        val metrics = json.parseToJsonElement(obs.metricsJson(currentRunId = "run-cap", scope = "recent")).jsonObject
        assertEquals("recent", metrics["scope"]!!.jsonPrimitive.content)
        assertEquals(300, metrics["windowCount"]!!.jsonPrimitive.int)
        assertEquals(300, metrics["totalCalls"]!!.jsonPrimitive.int)
        assertEquals(270, metrics["succeeded"]!!.jsonPrimitive.int)
        assertEquals(30, metrics["failed"]!!.jsonPrimitive.int)
        assertEquals(0.9, metrics["successRate"]!!.jsonPrimitive.double, 0.0001)
        assertEquals(0.1, metrics["failureRate"]!!.jsonPrimitive.double, 0.0001)
        val byTool = metrics["byTool"]!!.jsonArray
        assertEquals(2, byTool.size)

        // Events: non-whitelisted kinds dropped, URL query stripped, capped at 150
        obs.recordEvent("chat_message", "secret user message", "sent", null)
        repeat(160) { i ->
            obs.recordEvent("plugin", "https://api.example.com/hook?token=SECRET_$i", "imported", null)
        }
        val eventsRaw = obs.eventsJson(limit = 200, kind = "plugin")
        assertFalse(eventsRaw.contains("SECRET_"))
        val eventsArr = json.parseToJsonElement(eventsRaw).jsonArray
        assertEquals(150, eventsArr.size)
        assertEquals("plugin", eventsArr.first().jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("https://api.example.com", eventsArr.first().jsonObject["target"]!!.jsonPrimitive.content)

        // Non-whitelisted filter returns []
        assertEquals("[]", obs.eventsJson(limit = 50, kind = "chat_message"))

        // host.plugins() snapshot
        val store = PluginFileStore(tempFolder.newFolder("obs-plugins"))
        val candidateDir = createSamplePluginDir("obs_demo")
        store.applyPlugin(store.readPackageFilesFromDirectory(candidateDir), enable = true)
        val pluginsArr = json.parseToJsonElement(obs.pluginsJson(store.listInventory())).jsonArray
        assertEquals(1, pluginsArr.size)
        assertEquals("obs_demo", pluginsArr[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertTrue(pluginsArr[0].jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(
            listOf("plugin__obs_demo__summarize"),
            pluginsArr[0].jsonObject["tools"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `dispatcher records sanitized execution metadata and approval events into observability store`() = runBlocking {
        val obs = PluginObservabilityStore()
        val dispatcher = AgentToolDispatcher(
            json = json,
            permissionDecisionResolver = PermissionDecisionResolver(),
            observabilityStore = obs,
        )
        val okTool = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"ok":true,"secret":"NEVER_STORE_THIS"}""")) },
        )
        val permCtx = CapabilityPermissionContext(assistantId = "a", conversationId = "c", sessionId = "run-disp")

        dispatcher.execute(
            tool = UIMessagePart.Tool(
                toolCallId = "tc-1",
                toolName = "get_time_info",
                input = """{"api_key":"RAW_SECRET_ARG"}""",
                output = emptyList(),
                approvalState = ToolApprovalState.Auto,
            ),
            toolDef = okTool,
            autoApproveTools = true,
            permissionContext = permCtx,
        )
        dispatcher.execute(
            tool = UIMessagePart.Tool(
                toolCallId = "tc-2",
                toolName = "file_write",
                input = """{"path":"x.txt","content":"SECRET"}""",
                output = emptyList(),
                approvalState = ToolApprovalState.Denied("no"),
            ),
            toolDef = null,
            permissionContext = permCtx,
        )

        val historyRaw = obs.executionHistoryJson(currentRunId = "run-disp")
        assertFalse(historyRaw.contains("RAW_SECRET_ARG"))
        assertFalse(historyRaw.contains("NEVER_STORE_THIS"))
        val history = json.parseToJsonElement(historyRaw).jsonArray
        assertEquals(2, history.size)
        assertEquals("succeeded", history[0].jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("denied", history[1].jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("user_denied", history[1].jsonObject["errorCode"]!!.jsonPrimitive.contentOrNull)

        val approvalEvents = json.parseToJsonElement(obs.eventsJson(kind = "approval")).jsonArray
        assertEquals(1, approvalEvents.size)
        assertEquals("denied", approvalEvents[0].jsonObject["outcome"]!!.jsonPrimitive.content)
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun createSamplePluginDir(id: String, parentDir: File? = null): File {
        val dir = if (parentDir != null) File(parentDir, id).apply { mkdirs() } else tempFolder.newFolder(id)
        File(dir, "plugin.json").writeText(
            """
            {
              "id": "$id",
              "name": "文本统计",
              "tools": [
                {
                  "name": "summarize",
                  "script": "scripts/summarize.js",
                  "output": "object",
                  "input_schema": {
                    "type": "object",
                    "properties": {
                      "texts": { "type": "array", "items": { "type": "string" }, "minItems": 1, "maxItems": 5 }
                    },
                    "required": ["texts"],
                    "additionalProperties": false
                  }
                }
              ]
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val scriptsDir = File(dir, "scripts").apply { mkdirs() }
        File(scriptsDir, "summarize.js").writeText(
            "return { count: input.texts.length };",
            Charsets.UTF_8,
        )
        return dir
    }

    private class FakePluginJsEngine(
        private val handler: (String, String, Int, Int, PluginJsHostBridge) -> PluginJsEvalOutcome,
    ) : PluginJsEngine {
        override fun evaluate(
            scriptBody: String,
            inputJson: String,
            timeoutMs: Int,
            maxOutputChars: Int,
            bridge: PluginJsHostBridge,
        ): PluginJsEvalOutcome = handler(scriptBody, inputJson, timeoutMs, maxOutputChars, bridge)
    }
}
