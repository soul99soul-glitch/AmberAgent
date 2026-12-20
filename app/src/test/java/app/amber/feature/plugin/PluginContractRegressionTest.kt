package app.amber.feature.plugin

import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.tools.createTimeTool
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.CapabilityPermissionContext
import app.amber.feature.runtime.ExecutionPolicy
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.tools.effectClass
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.createToolSearchTool
import kotlin.coroutines.EmptyCoroutineContext
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginContractRegressionTest {
    @get:Rule val folder = TemporaryFolder()
    private val obs = PluginObservabilityStore()
    private val dispatcher = AgentToolDispatcher(Json, PermissionDecisionResolver(), observabilityStore = obs)
    private val permissions = CapabilityPermissionContext(assistantId = "a", conversationId = "c", sessionId = "run")
    private val history get() = Json.parseToJsonElement(obs.executionHistoryJson("run")).jsonArray.map { it.jsonObject }

    private fun record(id: String, tool: String, args: String, status: PluginObservabilityStore.CallStatus =
        PluginObservabilityStore.CallStatus.SUCCEEDED) {
        obs.recordToolCall(id, tool, "run", status, 1, parsedArgs = Json.parseToJsonElement(args))
    }

    private fun files() = mapOf(
        "plugin.json" to """{"id":"real","name":"Example","tools":[{"name":"now","script":"scripts/main.js"}]}""".toByteArray(),
        "scripts/main.js" to "return 42;".toByteArray(),
    )

    @Test fun importUsesReceiptIdNotDirectoryName() = runBlocking {
        val store = PluginFileStore(folder.newFolder("store"))
        val source = folder.newFolder("other")
        files().forEach { (name, bytes) -> File(source, name).apply { parentFile?.mkdirs(); writeBytes(bytes) } }
        val factory = PluginToolFactory(store, obs, AndroidPluginSourceLoader(null, store))
        val importTool = factory.createManagementTools("run") { ToolRegistry.from(emptyList()) }.single { it.name == "plugin_import" }
        val result = dispatcher.execute(
            tool = UIMessagePart.Tool(toolCallId = "install", toolName = importTool.name,
                input = JsonObject(mapOf("workspace_directory" to JsonPrimitive(source.path))).toString(),
                approvalState = ToolApprovalState.Approved),
            toolDef = importTool, permissionContext = permissions,
        )
        assertTrue(result!!.isExecuted)
        assertEquals("real", store.listEnabled().single().pkg.manifest.id)
        record("other", "plugin__other__now", "{}")
        record("check", "plugin__real__now", "{}")
        assertEquals(JsonNull, history[1]["verificationOf"])
        assertEquals(JsonPrimitive("install"), history[2]["verificationOf"])
    }

    @Test fun candidateTestLinksToValidationWithoutMakingValidationAWrite() {
        record("validate", "plugin_validate", """{"workspace_directory":"./docs/demo/"}""")
        record("test", "plugin_test", """{"workspace_directory":"/workspace/docs/demo"}""")
        assertEquals(JsonPrimitive("validate"), history.last()["verificationOf"])
        assertEquals(JsonPrimitive("not_applicable"), history.first()["verificationStatus"])
    }

    @Test fun verificationRequiresAnActualMutationAndSpecificTarget() {
        record("denied", "file_write", """{"path":"a"}""", PluginObservabilityStore.CallStatus.DENIED)
        record("read", "file_read", """{"path":"a"}""")
        record("click", "screen_click", "{}")
        record("readScreen", "screen_screenshot", "{}")
        record("write", "file_write", """{"path":"file..txt"}""")
        record("list", "file_list", """{"path":"/workspace"}""")
        assertEquals(JsonNull, history[1]["verificationOf"])
        assertEquals(JsonNull, history[3]["verificationOf"])
        assertEquals(JsonPrimitive("write"), history.last()["verificationOf"])
    }

    @Test fun unsafeMetadataIsNotRecoverableInHostSnapshots() {
        obs.recordToolCall("https://site.invalid/?token=privateData", "file_read", "run",
            PluginObservabilityStore.CallStatus.FAILED, 5, "Bearer privateData")
        obs.recordEvent("mcp", "Bearer privateData", "failed", "token=privateData")
        assertFalse((obs.executionHistoryJson("run") + obs.metricsJson("run") + obs.eventsJson()).contains("privateData"))
    }

    @Test fun corruptStateCannotReactivateDisabledScripts() {
        val store = PluginFileStore(folder.newFolder("store"))
        store.applyPlugin(files(), enable = false)
        store.stateFile.writeText("{")
        assertTrue(store.listEnabled().isEmpty())
    }

    @Test fun persistentKvCannotFollowSymlinkedDataDirectory() {
        val store = PluginFileStore(folder.newFolder("store"))
        store.applyPlugin(files())
        val outside = folder.newFolder("outside")
        Files.createSymbolicLink(store.dataDirectory.toPath(), outside.toPath())
        assertNotNull(store.kvStoreFor("real").set("k", "1"))
        assertFalse(File(outside, "real.json").exists())
    }

    @Test fun cappedOutputIsStillAJsonEnvelope() {
        val raw = PluginOutputFormatter.capOutputText(Json.parseToJsonElement(
            """{"ok":true,"result":"${"x".repeat(512)}","logs":[]}""").jsonObject, 256)
        assertTrue(raw.length <= 256)
        assertEquals(JsonPrimitive(false), Json.parseToJsonElement(raw).jsonObject["ok"])
    }

    @Test fun stringLimitsCountUnicodeCodePoints() {
        val schema = PluginJsonSchema.parse("""{"type":"string","maxLength":1}""")
        assertTrue(schema.validateValue(JsonPrimitive("🌙")).isEmpty())
    }

    @Test fun numericLimitsDoNotRoundLongIds() {
        val schema = PluginJsonSchema.parse("""{"type":"integer","maximum":9007199254740992}""")
        assertTrue(schema.validateValue(JsonPrimitive(9007199254740993L)).isNotEmpty())
    }

    @Test fun nestedCallsUseTheActualDispatcherAndRefuseMissingOrExpiredContext() {
        val store = PluginFileStore(folder.newFolder("store"))
        val factory = PluginToolFactory(store, obs, AndroidPluginSourceLoader(null, store))
        val time = createTimeTool()
        val registry = ToolRegistry.from(listOf(time))
        val invocation = PluginInvocation("run", false, null) { call, primitive ->
            dispatcher.execute(call, primitive, permissionContext = permissions)
        }
        fun invoke(context: kotlin.coroutines.CoroutineContext, deadline: Long) =
            Json.parseToJsonElement(factory.invokeDeclaredHostTool(time.name, "{}", { registry }, context, deadline)).jsonObject
        val deadline = System.currentTimeMillis() + 5000L
        assertTrue("__error" in invoke(EmptyCoroutineContext, deadline))
        assertTrue("__error" in invoke(invocation, 0L))
        assertTrue(history.isEmpty())
        assertTrue("timestamp_ms" in invoke(invocation, deadline))
        assertEquals(JsonPrimitive(time.name), history.single()["toolName"])
    }

    @Test fun searchExposesNewPluginAndDisableInvalidatesCapturedTool() = runBlocking {
        val store = PluginFileStore(folder.newFolder("store"))
        val factory = PluginToolFactory(store, obs, AndroidPluginSourceLoader(null, store))
        fun plugins() = factory.createDynamicPluginTools("run") { ToolRegistry.from(emptyList()) }
        val search = createToolSearchTool(ToolRegistry.from(emptyList()), registryProvider = {
            ToolRegistry.from(plugins())
        }).copy(dynamicToolsProvider = ::plugins)
        val exposure = ToolExposureState.from(listOf(search))
        store.applyPlugin(files())
        exposure.refreshDynamicTools()
        val tool = exposure.toolsForStep().single { it.name == "plugin__real__now" }
        val raw = search.execute(JsonObject(mapOf("query" to JsonPrimitive(tool.name))))
        assertTrue((raw.single() as UIMessagePart.Text).text.contains(tool.name))
        assertEquals(ToolEffectClass.NON_IDEMPOTENT_WRITE, tool.effectClass())
        store.setPluginEnabled("real", false)
        exposure.refreshDynamicTools()
        assertFalse(exposure.toolsForStep().any { it.name == tool.name })
        val error = runCatching { tool.execute(JsonObject(emptyMap())) }.exceptionOrNull()
        assertEquals("plugin_changed", (error as? PluginFileStoreException)?.code)
    }

    @Test fun networkUsesTheRunAllowlistAndRejectsPrivateAddressesBeforeConnecting() {
        val fetcher = PluginHttpFetcher()
        val deadline = System.currentTimeMillis() + 5000L
        val url = "https://127.0.0.1/"
        val allowed = listOf("127.0.0.1")
        val blocked = fetcher.fetchJson(url, "{}", allowed, deadline, runDomains = emptyList())
        assertTrue(blocked.contains("当前任务"))
        assertTrue(fetcher.fetchJson(url, "{}", allowed, deadline).contains("非公网"))
    }

    @Test fun candidatePathsFollowRunPolicyWithEmptySourceTreatedAsAbsent() {
        val policy = ExecutionPolicy(allowedPathRoots = listOf("/workspace/candidates"))
        fun denied(source: String) = app.amber.feature.runtime.ExecutionPolicyGate.denialReason(
            "plugin_import", source, policy, Json,
        )
        assertNull(denied("""{"workspace_directory":"candidates/demo","archive_path":""}"""))
        assertNotNull(denied("""{"workspace_directory":"","archive_path":"elsewhere/pkg.zip"}"""))
    }

    @Test fun legacyFieldsSurviveImportAndReread() {
        val store = PluginFileStore(folder.newFolder("store"))
        val pkg = files().toMutableMap()
        val raw = pkg.getValue("plugin.json").decodeToString().dropLast(1) + ""","legacy":{"value":123}}"""
        pkg["plugin.json"] = raw.toByteArray()
        val receipt = store.applyPlugin(pkg)
        val live = store.readLivePlugin(receipt.id)
        assertTrue(live.files.getValue("plugin.json").decodeToString().contains("legacy"))
        assertEquals(receipt.hash, live.hash)
    }

    @Test fun aSearchInTheImportBatchExposesThePluginOnTheVeryNextLazyRound() = runBlocking {
        val store = PluginFileStore(folder.newFolder("store"))
        val factory = PluginToolFactory(store, obs, AndroidPluginSourceLoader(null, store))
        val initial = files().toMutableMap()
        val members = (0..app.amber.feature.tools.TOOL_SEARCH_AUTO_THRESHOLD).joinToString(",") {
            """{"name":"item$it","script":"scripts/main.js"}"""
        }
        initial["plugin.json"] = """{"id":"initial","name":"Collection","tools":[$members]}""".toByteArray()
        store.applyPlugin(initial)
        fun plugins() = factory.createDynamicPluginTools("run") { ToolRegistry.from(emptyList()) }
        val search = createToolSearchTool(ToolRegistry.from(plugins()), registryProvider = {
            ToolRegistry.from(plugins())
        }).copy(dynamicToolsProvider = ::plugins)
        val exposure = ToolExposureState.from(plugins() + search)
        assertTrue(exposure.enabled)
        store.applyPlugin(files())
        val query = """{"query":"plugin__real__now"}"""
        val result = search.execute(Json.parseToJsonElement(query))
        exposure.observeExecutedTools(listOf(UIMessagePart.Tool("search", search.name, query, result)))
        exposure.refreshDynamicTools()
        assertTrue(exposure.toolsForStep().any { it.name == "plugin__real__now" })
        store.setPluginEnabled("real", false)
        exposure.refreshDynamicTools()
        assertFalse(exposure.toolsForStep().any { it.name == "plugin__real__now" })
    }

    @Test fun nestedApprovalCannotRunAWriteWithoutPermissionOrInDryRun() {
        val store = PluginFileStore(folder.newFolder("store"))
        store.applyPlugin(files())
        val factory = PluginToolFactory(store, obs, AndroidPluginSourceLoader(null, store))
        val registry = ToolRegistry.from(factory.createManagementTools("run") { ToolRegistry.from(emptyList()) })
        for (dryRun in listOf(false, true)) {
            val invocation = PluginInvocation("run", dryRun, null) { call, primitive ->
                dispatcher.execute(call, primitive, autoApproveHighRiskTools = dryRun, permissionContext = permissions)
            }
            val result = factory.invokeDeclaredHostTool(
                "plugin_disable", """{"id":"real"}""", { registry }, invocation, System.currentTimeMillis() + 5000,
            )
            assertTrue("__error" in Json.parseToJsonElement(result).jsonObject)
            assertEquals("real", store.listEnabled().single().pkg.manifest.id)
        }
    }
}
