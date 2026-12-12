package app.amber.feature.prompts

import app.amber.agent.warmupMacGatewayRepository
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.buildAgentPersonaPrompt
import app.amber.core.ai.buildAgentSoulPrompt
import app.amber.core.ai.tools.AGENT_SOUL_GET_TOOL_NAME
import app.amber.core.ai.tools.AGENT_SOUL_UPDATE_TOOL_NAME
import app.amber.core.ai.tools.createAgentSoulTools
import app.amber.feature.macgateway.AgentSoulCloudSyncCoordinator
import app.amber.feature.macgateway.CloudDialogueCoordinator
import app.amber.feature.macgateway.CloudDialogueTimelineSink
import app.amber.feature.macgateway.MacGatewayClient
import app.amber.feature.macgateway.MacGatewayConnection
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.SoulSyncTarget
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolRegistry
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSoulSyncAndToolsTest {

    @Test
    fun storeCapsHistoryAt8SupportsRollbackResetAndPersistsAcrossReload() {
        val tempDir = Files.createTempDirectory("agent_soul_test").toFile()
        try {
            val storageFile = File(tempDir, "agent_soul_state.json")
            var now = 1_000L
            val store = AgentSoulStore(storageFile = storageFile, clock = {
                now += 100L
                now
            })

            assertTrue(store.state.value.isDefault)
            assertEquals("Amber", store.state.value.displayName)

            // Perform 10 updates; the first transition from default doesn't push empty default,
            // and the subsequent 9 transitions push 9 snapshots capped at 8.
            for (i in 1..10) {
                val changed = store.update(
                    displayName = "Persona-$i",
                    tagline = "Tagline $i",
                    soulMarkdown = "Soul markdown $i",
                    source = AgentSoulStore.SOURCE_ANDROID_UI,
                )
                assertTrue(changed)
            }

            val current = store.state.value
            assertEquals("Persona-10", current.displayName)
            assertEquals("Tagline 10", current.tagline)
            assertFalse(current.isDefault)
            assertEquals(8, current.history.size)
            assertEquals("Persona-9", current.history.first().displayName)
            assertEquals("Persona-2", current.history.last().displayName)

            // Rollback to Persona-5
            val targetSnap = current.history.first { it.displayName == "Persona-5" }
            assertTrue(store.restoreSnapshot(targetSnap.id))
            assertEquals("Persona-5", store.state.value.displayName)
            assertEquals("Persona-10", store.state.value.history.first().displayName)
            assertEquals(8, store.state.value.history.size)

            // Reset to default Amber
            assertTrue(store.resetToDefault())
            assertTrue(store.state.value.isDefault)
            assertEquals("Amber", store.state.value.displayName)
            assertEquals("", store.state.value.tagline)
            assertEquals("", store.state.value.soulMarkdown)
            assertEquals("Persona-5", store.state.value.history.first().displayName)

            // Verify reload from disk preserves state and history
            val reloaded = AgentSoulStore(storageFile = storageFile)
            assertTrue(reloaded.state.value.isDefault)
            assertEquals("Amber", reloaded.state.value.displayName)
            assertEquals("Persona-5", reloaded.state.value.history.first().displayName)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun personaPromptInjectsSelfShapingAuthorizationAndDecouplesFromUnderlyingAgentsMd() {
        val store = AgentSoulStore(storageFile = null)
        val defaultPrompt = buildAgentPersonaPrompt(store.state.value)
        assertTrue(defaultPrompt.contains("当用户要求更换人设、角色身份、性格、说话口吻或称呼时，你拥有且必须直接调用 agent_soul_update 工具持久更新形象人设"))
        assertFalse(defaultPrompt.contains("<agent_soul_persona>"))

        store.update(
            displayName = "小琥珀",
            tagline = "冷静克制但偶尔毒舌的搭档",
            soulMarkdown = "说话短促有力，不讲套话。",
            source = AgentSoulStore.SOURCE_ANDROID_CHAT,
        )
        val customPrompt = buildAgentPersonaPrompt(store.state.value)
        assertTrue(customPrompt.contains("小琥珀"))
        assertTrue(customPrompt.contains("冷静克制但偶尔毒舌的搭档"))
        assertTrue(customPrompt.contains("<agent_soul_persona>"))
        assertTrue(customPrompt.contains("说话短促有力，不讲套话。"))

        // Underlying <agents_md> remains completely untouched
        val underlying = buildAgentSoulPrompt("# Android tool guidance\nUse tools directly.")
        assertTrue(underlying.contains("<agents_md>"))
        assertFalse(underlying.contains("小琥珀"))
    }

    private fun parseToolJsonOutput(parts: List<UIMessagePart>): JsonObject {
        val text = parts.filterIsInstance<UIMessagePart.Text>().first().text
        return Json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun residentSoulToolsAreAlwaysLoadedAndUpdatePersonaInConversation() = runBlocking {
        val store = AgentSoulStore(storageFile = null, clock = { 1700000000000L })
        val tools = createAgentSoulTools(store)
        assertEquals(2, tools.size)

        val registry = ToolRegistry.from(tools)
        val getMeta = registry.metadataFor(AGENT_SOUL_GET_TOOL_NAME)
        val updateMeta = registry.metadataFor(AGENT_SOUL_UPDATE_TOOL_NAME)
        assertNotNull(getMeta)
        assertNotNull(updateMeta)

        // Verify resident exposure (Always-Loaded Core Tools, not hidden behind tool_search)
        assertTrue(ToolExposureState.isResidentTool(AGENT_SOUL_GET_TOOL_NAME, getMeta?.category))
        assertTrue(ToolExposureState.isResidentTool(AGENT_SOUL_UPDATE_TOOL_NAME, updateMeta?.category))

        // Verify approval-free classification
        assertFalse(getMeta!!.needsApproval)
        assertTrue(getMeta.autoApprovable)
        assertFalse(updateMeta!!.needsApproval)
        assertTrue(updateMeta.autoApprovable)

        val updateTool = tools.first { it.name == AGENT_SOUL_UPDATE_TOOL_NAME }
        val getTool = tools.first { it.name == AGENT_SOUL_GET_TOOL_NAME }

        val updateObj = parseToolJsonOutput(
            updateTool.execute(
                buildJsonObject {
                    put("display_name", JsonPrimitive("星野"))
                    put("tagline", JsonPrimitive("温柔的夜间观察员"))
                    put("soul_markdown", JsonPrimitive("语气平和，喜欢用星空比喻。"))
                },
            ),
        )
        assertTrue(updateObj["ok"]!!.jsonPrimitive.boolean)
        assertTrue(updateObj["changed"]!!.jsonPrimitive.boolean)
        assertEquals("星野", store.state.value.displayName)
        assertEquals("温柔的夜间观察员", store.state.value.tagline)
        assertEquals("语气平和，喜欢用星空比喻。", store.state.value.soulMarkdown)
        assertEquals(AgentSoulStore.SOURCE_ANDROID_CHAT, store.state.value.source)

        val getResult = parseToolJsonOutput(getTool.execute(buildJsonObject {}))
        assertEquals("星野", getResult["displayName"]!!.jsonPrimitive.content)
        assertFalse(getResult["isDefault"]!!.jsonPrimitive.boolean)

        // Reset via tool
        val resetResult = parseToolJsonOutput(
            updateTool.execute(
                buildJsonObject {
                    put("reset_to_default", JsonPrimitive(true))
                },
            ),
        )
        assertTrue(resetResult["ok"]!!.jsonPrimitive.boolean)
        assertTrue(store.state.value.isDefault)
        assertEquals("Amber", store.state.value.displayName)
        assertEquals("星野", store.state.value.history.first().displayName)
    }

    @Test
    fun cloudSoulSyncPullsOnHigherRevisionWithoutLoopPutAndUploadsCustomOnZeroRevision() = runBlocking {
        val observedRequests = CopyOnWriteArrayList<Triple<String, String, String>>()
        val serverSoulJson = AtomicReference(
            """
            {
              "revision": 0,
              "updatedAtMs": 0,
              "displayName": "Amber",
              "tagline": "",
              "soulMarkdown": "",
              "isDefault": true,
              "source": "server_init",
              "history": []
            }
            """.trimIndent(),
        )
        val return404ForSoul = AtomicBoolean(false)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.bufferedReader().readText()
            observedRequests += Triple(exchange.requestMethod, path, body)

            val (status, payload) = when {
                return404ForSoul.get() && path == "/v2/soul" ->
                    404 to """{"error":"not_found"}"""
                exchange.requestMethod == "GET" && path == "/v2/soul" ->
                    200 to serverSoulJson.get()
                exchange.requestMethod == "PUT" && path == "/v2/soul" -> {
                    val reqJson = Json.parseToJsonElement(body).jsonObject
                    val name = reqJson["displayName"]!!.jsonPrimitive.content
                    val tagline = reqJson["tagline"]!!.jsonPrimitive.content
                    val soul = reqJson["soulMarkdown"]!!.jsonPrimitive.content
                    val isDef = reqJson["isDefault"]!!.jsonPrimitive.boolean
                    val updatedAt = reqJson["updatedAtMs"]!!.jsonPrimitive.long
                    val source = reqJson["source"]!!.jsonPrimitive.content
                    val nextRev = Json.parseToJsonElement(serverSoulJson.get()).jsonObject["revision"]!!.jsonPrimitive.long + 1L
                    val nextJson = """
                        {
                          "revision": $nextRev,
                          "updatedAtMs": $updatedAt,
                          "displayName": "$name",
                          "tagline": "$tagline",
                          "soulMarkdown": "$soul",
                          "isDefault": $isDef,
                          "source": "$source",
                          "history": []
                        }
                    """.trimIndent()
                    serverSoulJson.set(nextJson)
                    200 to nextJson
                }
                exchange.requestMethod == "GET" && path == "/v2/dialogue/events" ->
                    200 to """{"items":[],"nextCursor":0,"soulRevision":5}"""
                else -> 500 to """{"error":"unexpected"}"""
            }
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused-over-http",
                token = "pair-token-soul",
                scheme = "http",
            )
            val store = AgentSoulStore(storageFile = null, clock = { 1700000001234L })
            // Pre-populate a custom local persona before first connect
            store.update(
                displayName = "小琥珀",
                tagline = "本地预设",
                soulMarkdown = "本地自定义设定",
                source = AgentSoulStore.SOURCE_ANDROID_UI,
            )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val syncCoordinator = AgentSoulCloudSyncCoordinator(
                store = store,
                scope = scope,
                clientProvider = { client },
            )

            // 1. First connect when server revision == 0 and local has custom persona -> uploads once via PUT /v2/soul
            syncCoordinator.syncOnce()
            val putRequestsAfterInit = observedRequests.filter { it.first == "PUT" && it.second == "/v2/soul" }
            assertEquals(1, putRequestsAfterInit.size)
            assertEquals(1L, store.lastSyncedRevision)
            assertEquals(1L, store.state.value.revision)

            // 2. Receive a 20,000-character persona written by another platform.
            val remoteMarkdown = "云端长正文".repeat(4_000)
            observedRequests.clear()
            serverSoulJson.set(
                """
                {
                  "revision": 5,
                  "updatedAtMs": 1700000099000,
                  "displayName": "Nova",
                  "tagline": "跨端同步的新人设",
                  "soulMarkdown": "$remoteMarkdown",
                  "isDefault": false,
                  "source": "ios_chat",
                  "history": [
                    {
                      "id": "snap-1",
                      "displayName": "小琥珀",
                      "tagline": "本地预设",
                      "soulMarkdown": "本地自定义设定",
                      "updatedAtMs": 1700000001234,
                      "source": "android_ui"
                    }
                  ]
                }
                """.trimIndent(),
            )

            val dialogueCoordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = {},
                onSoulRevision = { rev, source -> syncCoordinator.onRemoteSoulRevision(rev, source) },
            )
            dialogueCoordinator.restore(
                enabled = true,
                connection = MacGatewayConnection(
                    gatewayId = "gw-1",
                    name = "Mac",
                    addrs = listOf("127.0.0.1"),
                    port = server.address.port,
                    fingerprint = "unused",
                    deviceId = "dev-1",
                ),
                persisted = null,
            )
            dialogueCoordinator.pollOnce()

            // Verify GET /v2/soul updated local store to Nova (revision 5) WITHOUT triggering any loop PUT /v2/soul!
            assertEquals("Nova", store.state.value.displayName)
            assertEquals("跨端同步的新人设", store.state.value.tagline)
            assertEquals(5L, store.state.value.revision)
            assertEquals(5L, store.lastSyncedRevision)
            assertEquals(1, store.state.value.history.size)
            assertEquals("小琥珀", store.state.value.history.first().displayName)
            assertEquals(1, observedRequests.count { it.first == "GET" && it.second == "/v2/soul" })
            assertEquals(0, observedRequests.count { it.first == "PUT" && it.second == "/v2/soul" })

            // Subsequent poll with same soulRevision=5 makes zero /v2/soul requests
            observedRequests.clear()
            dialogueCoordinator.pollOnce()
            assertEquals(0, observedRequests.count { it.second == "/v2/soul" })

            // 3. Local mutation triggers async PUT /v2/soul
            observedRequests.clear()
            store.update(
                tagline = "安卓端对话修改",
                source = AgentSoulStore.SOURCE_ANDROID_CHAT,
            )
            withTimeout(2_000L) {
                while (store.lastSyncedRevision < 6L) {
                    delay(10L)
                }
            }
            assertEquals(1, observedRequests.count { it.first == "PUT" && it.second == "/v2/soul" })
            val putBody = observedRequests.single { it.first == "PUT" }.third
            val request = Json.parseToJsonElement(putBody).jsonObject
            assertEquals(5L, request["baseRevision"]!!.jsonPrimitive.long)
            assertEquals(remoteMarkdown, request["soulMarkdown"]!!.jsonPrimitive.content)
            assertEquals(remoteMarkdown, store.state.value.soulMarkdown)
            assertEquals(6L, store.state.value.revision)
            assertEquals(6L, store.lastSyncedRevision)

            // 4. Old gateway returning 404 silently degrades without throwing or losing local edit
            return404ForSoul.set(true)
            store.update(
                displayName = "离线人设",
                tagline = "旧网关降级验证",
                soulMarkdown = "保持本地可用。",
                source = AgentSoulStore.SOURCE_ANDROID_UI,
            )
            assertEquals("离线人设", store.state.value.displayName)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun limitsClampLocalInputOnlyAndNeverTruncate20kRemoteSoulOnApplyOrTaglineEdit() {
        val tempDir = Files.createTempDirectory("agent_soul_20k_test").toFile()
        try {
            val storageFile = File(tempDir, "agent_soul_state.json")
            val store = AgentSoulStore(storageFile = storageFile, clock = { 1700000100000L })

            // Local input clamps to unified C-SOUL-V1.1 limits: 64 / 200 / 32_000 / 32 / 48
            store.update(
                displayName = "名".repeat(80),
                tagline = "签".repeat(250),
                soulMarkdown = "文".repeat(35_000),
                userAddressing = "称".repeat(50),
                avatarPresetId = "p".repeat(60),
                source = AgentSoulStore.SOURCE_ANDROID_UI,
            )
            assertEquals(64, store.state.value.displayName.length)
            assertEquals(200, store.state.value.tagline.length)
            assertEquals(32_000, store.state.value.soulMarkdown.length)
            assertEquals(32, store.state.value.userAddressing.length)
            assertEquals(48, store.state.value.avatarPresetId.length)

            // Remote 20,000-char (and even >32,000-char) soul must NEVER be truncated on applyRemoteSoul
            val remote20k = "长人设正文".repeat(4_000) // 20,000 chars
            val remote36k = "超长远端正文".repeat(6_000) // 36,000 chars (>32k local limit)
            store.applyRemoteSoul(
                remote = AgentSoulState(
                    revision = 3L,
                    updatedAtMs = 1700000100500L,
                    displayName = "远程超长名称".repeat(15), // 90 chars > 64
                    tagline = "远程签名",
                    soulMarkdown = remote20k,
                    userAddressing = "师兄",
                    avatarPresetId = "unknown_preset_v9",
                    isDefault = false,
                    source = "macos_ui",
                ),
                gatewayId = "gw-mac",
            )
            assertEquals(90, store.state.value.displayName.length)
            assertEquals(20_000, store.state.value.soulMarkdown.length)
            assertEquals(remote20k, store.state.value.soulMarkdown)
            assertEquals("师兄", store.state.value.userAddressing)
            assertEquals("unknown_preset_v9", store.state.value.avatarPresetId)
            // Unknown avatar preset gracefully resolves to null (default Amber avatar)
            assertNull(AgentSoulStore.resolveAvatarPresetId(store.state.value.avatarPresetId))
            // userAddressing is injected into persona prompt
            val prompt = buildAgentPersonaPrompt(store.state.value)
            assertTrue(prompt.contains("师兄"))

            // Apply >32k remote soul and edit ONLY tagline -> remote soulMarkdown stays completely intact!
            store.applyRemoteSoul(
                remote = AgentSoulState(
                    revision = 4L,
                    updatedAtMs = 1700000100900L,
                    displayName = "远端角色",
                    tagline = "旧签名",
                    soulMarkdown = remote36k,
                    userAddressing = "老板",
                    avatarPresetId = "preset_unknown",
                    isDefault = false,
                    source = "macos_ui",
                ),
                gatewayId = "gw-mac",
            )
            assertEquals(36_000, store.state.value.soulMarkdown.length)

            // Reload from disk also preserves full remote soul without truncation
            val reloaded = AgentSoulStore(storageFile = storageFile)
            assertEquals(36_000, reloaded.state.value.soulMarkdown.length)
            assertEquals(4L, reloaded.syncedRevisionFor("gw-mac"))

            // Edit ONLY tagline -> unspecified soulMarkdown is preserved intact (no truncation)
            reloaded.bindActiveGateway("gw-mac")
            reloaded.update(tagline = "安卓端更新后的签名", source = AgentSoulStore.SOURCE_ANDROID_UI)
            assertEquals("安卓端更新后的签名", reloaded.state.value.tagline)
            assertEquals(36_000, reloaded.state.value.soulMarkdown.length)
            assertEquals(remote36k, reloaded.toPutRequest(baseRevision = 4L).soulMarkdown)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun localAndServerRevisionsStaySeparatedAndPerGatewayMetadataPersists() {
        val tempDir = Files.createTempDirectory("agent_soul_rev_split").toFile()
        try {
            val storageFile = File(tempDir, "agent_soul_state.json")
            val store = AgentSoulStore(storageFile = storageFile, clock = { 1700000200000L })
            store.applyRemoteSoul(
                remote = AgentSoulState(
                    revision = 7L,
                    updatedAtMs = 1700000200000L,
                    displayName = "云端初始",
                    tagline = "v7",
                    soulMarkdown = "内容",
                    isDefault = false,
                    source = "cloud",
                ),
                gatewayId = "gw-a",
            )
            assertEquals(7L, store.state.value.revision)
            assertEquals(7L, store.syncedRevisionFor("gw-a"))
            assertEquals(0L, store.syncedRevisionFor("gw-b"))
            assertEquals(0L, store.localRevision)
            assertFalse(store.pendingPush)

            // Multiple local edits advance ONLY localRevision, NEVER server syncedRevision or state.revision
            repeat(5) { idx ->
                store.update(tagline = "离线改-$idx", source = AgentSoulStore.SOURCE_ANDROID_UI)
            }
            assertEquals(5L, store.localRevision)
            assertEquals(7L, store.state.value.revision)
            assertEquals(7L, store.syncedRevisionFor("gw-a"))
            assertTrue(store.isPendingPushFor("gw-a"))
            assertEquals("gw-a", store.syncedGatewayId)
            assertEquals("gw-a", store.originGatewayId)
            // Foreign gateway does NOT treat gw-a's pending edit as pending push for gw-b
            assertFalse(store.isPendingPushFor("gw-b"))
            assertTrue(store.isForeignOriginFor("gw-b"))

            // Reload from disk preserves separated revisions and pendingPush
            val reloaded = AgentSoulStore(storageFile = storageFile)
            assertEquals(5L, reloaded.localRevision)
            assertEquals(7L, reloaded.syncedRevisionFor("gw-a"))
            assertEquals(0L, reloaded.syncedRevisionFor("gw-b"))
            assertTrue(reloaded.isPendingPushFor("gw-a"))
            assertEquals("gw-a", reloaded.originGatewayId)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun offlineEditPersistsPendingPushAndReconnectPushesBeforePullingWithBaseRevision() = runBlocking {
        val tempDir = Files.createTempDirectory("agent_soul_offline_push").toFile()
        val observedMethods = CopyOnWriteArrayList<Pair<String, JsonObject?>>()
        val failNetwork = AtomicBoolean(false)
        val serverRev = AtomicReference(2L)
        val serverSoul = AtomicReference(
            AgentSoulState(
                revision = 2L,
                updatedAtMs = 1700000300000L,
                displayName = "初始云端",
                tagline = "rev2",
                soulMarkdown = "原始设定",
                isDefault = false,
                source = "ios_ui",
            ),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/soul") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            val bodyJson = body.takeIf { it.isNotBlank() }?.let { json.parseToJsonElement(it).jsonObject }
            observedMethods += exchange.requestMethod to bodyJson
            if (failNetwork.get()) {
                exchange.close()
                return@createContext
            }
            val (code, payload) = when (exchange.requestMethod) {
                "GET" -> 200 to json.encodeToString(AgentSoulState.serializer(), serverSoul.get())
                "PUT" -> {
                    val req = bodyJson!!
                    val baseRev = req["baseRevision"]?.jsonPrimitive?.longOrNull
                    val cur = serverSoul.get()
                    if (baseRev != null && baseRev != cur.revision) {
                        val conflictPayload = """{"error":"soul_revision_conflict","current":${json.encodeToString(AgentSoulState.serializer(), cur)}}"""
                        409 to conflictPayload
                    } else {
                        val nextRev = cur.revision + 1L
                        val updated = AgentSoulState(
                            revision = nextRev,
                            updatedAtMs = req["updatedAtMs"]?.jsonPrimitive?.longOrNull ?: 1700000300500L,
                            displayName = req["displayName"]!!.jsonPrimitive.content,
                            tagline = req["tagline"]!!.jsonPrimitive.content,
                            soulMarkdown = req["soulMarkdown"]!!.jsonPrimitive.content,
                            userAddressing = req["userAddressing"]?.jsonPrimitive?.content.orEmpty(),
                            avatarPresetId = req["avatarPresetId"]?.jsonPrimitive?.content.orEmpty(),
                            isDefault = req["isDefault"]!!.jsonPrimitive.boolean,
                            source = req["source"]!!.jsonPrimitive.content,
                        )
                        serverRev.set(nextRev)
                        serverSoul.set(updated)
                        200 to json.encodeToString(AgentSoulState.serializer(), updated)
                    }
                }
                else -> 405 to """{"error":"method_not_allowed"}"""
            }
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val storageFile = File(tempDir, "agent_soul_state.json")
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused",
                token = "tok",
                scheme = "http",
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            // Initial sync pulls rev=2
            val store1 = AgentSoulStore(storageFile = storageFile, clock = { 1700000301000L })
            store1.bindActiveGateway("gw-1")
            val coord1 = AgentSoulCloudSyncCoordinator(
                store = store1,
                scope = scope,
                targetProvider = { SoulSyncTarget("gw-1", client) },
                debounceMs = 20L,
            )
            coord1.reconcile("cold_start")
            assertEquals(2L, store1.syncedRevisionFor("gw-1"))
            assertFalse(store1.isPendingPushFor("gw-1"))

            // Go offline and edit locally -> PUT fails -> pendingPush remains true on disk!
            failNetwork.set(true)
            observedMethods.clear()
            store1.update(
                displayName = "离线新名称",
                tagline = "断网编辑",
                userAddressing = "掌柜",
                source = AgentSoulStore.SOURCE_ANDROID_UI,
            )
            delay(80L)
            assertTrue(store1.isPendingPushFor("gw-1"))
            assertEquals(2L, store1.syncedRevisionFor("gw-1"))

            // Simulate process restart & network recovery -> reconnect MUST push PUT(baseRevision=2) first, NOT GET!
            failNetwork.set(false)
            observedMethods.clear()
            val store2 = AgentSoulStore(storageFile = storageFile, clock = { 1700000302000L })
            assertTrue(store2.isPendingPushFor("gw-1"))
            val coord2 = AgentSoulCloudSyncCoordinator(
                store = store2,
                scope = scope,
                targetProvider = { SoulSyncTarget("gw-1", client) },
                debounceMs = 20L,
            )
            // Even when hint == 2 (equals syncedRevision), pendingPush MUST still push first!
            coord2.reconcile(trigger = "network_recovered", hint = 2L)

            assertEquals(1, observedMethods.size)
            assertEquals("PUT", observedMethods.first().first)
            assertEquals(2L, observedMethods.first().second!!["baseRevision"]!!.jsonPrimitive.long)
            assertEquals("掌柜", observedMethods.first().second!!["userAddressing"]!!.jsonPrimitive.content)
            assertEquals(3L, store2.syncedRevisionFor("gw-1"))
            assertFalse(store2.isPendingPushFor("gw-1"))
            assertEquals("离线新名称", serverSoul.get().displayName)
            assertEquals(3L, serverSoul.get().revision)
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun conflict409SavesIndependentConflictBackupDoesNotLoopAndOneClickRestorePushesWithLatestBaseRevision() = runBlocking {
        val tempDir = Files.createTempDirectory("agent_soul_409_test").toFile()
        val observedPuts = CopyOnWriteArrayList<JsonObject>()
        val serverSoul = AtomicReference(
            AgentSoulState(
                revision = 10L,
                updatedAtMs = 1700000400000L,
                displayName = "Mac新版人设",
                tagline = "Mac 刚改的",
                soulMarkdown = "来自 Mac 端 rev=10",
                userAddressing = "船长",
                isDefault = false,
                source = "macos_ui",
                history = listOf(
                    AgentSoulSnapshot(
                        id = "remote-h1",
                        displayName = "更早云端版本",
                        tagline = "old",
                        soulMarkdown = "old md",
                        updatedAtMs = 1700000399000L,
                        source = "ios_ui",
                    ),
                ),
            ),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/soul") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            val (code, payload) = when (exchange.requestMethod) {
                "GET" -> 200 to json.encodeToString(AgentSoulState.serializer(), serverSoul.get())
                "PUT" -> {
                    val req = json.parseToJsonElement(body).jsonObject
                    observedPuts += req
                    val baseRev = req["baseRevision"]?.jsonPrimitive?.longOrNull
                    val cur = serverSoul.get()
                    if (baseRev != null && baseRev != cur.revision) {
                        409 to """{"error":"soul_revision_conflict","current":${json.encodeToString(AgentSoulState.serializer(), cur)}}"""
                    } else {
                        val updated = AgentSoulState(
                            revision = cur.revision + 1L,
                            updatedAtMs = req["updatedAtMs"]?.jsonPrimitive?.longOrNull ?: 1700000405000L,
                            displayName = req["displayName"]!!.jsonPrimitive.content,
                            tagline = req["tagline"]!!.jsonPrimitive.content,
                            soulMarkdown = req["soulMarkdown"]!!.jsonPrimitive.content,
                            userAddressing = req["userAddressing"]?.jsonPrimitive?.content.orEmpty(),
                            avatarPresetId = req["avatarPresetId"]?.jsonPrimitive?.content.orEmpty(),
                            isDefault = req["isDefault"]!!.jsonPrimitive.boolean,
                            source = req["source"]!!.jsonPrimitive.content,
                            history = cur.history,
                        )
                        serverSoul.set(updated)
                        200 to json.encodeToString(AgentSoulState.serializer(), updated)
                    }
                }
                else -> 405 to """{"error":"method_not_allowed"}"""
            }
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val storageFile = File(tempDir, "agent_soul_state.json")
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused",
                token = "tok",
                scheme = "http",
            )
            val store = AgentSoulStore(storageFile = storageFile, clock = { 1700000401000L })
            // Seed synced state at rev=9 before Mac concurrently moved cloud to rev=10
            store.applyRemoteSoul(
                remote = AgentSoulState(
                    revision = 9L,
                    displayName = "共同基线",
                    tagline = "rev9",
                    soulMarkdown = "baseline",
                    isDefault = false,
                ),
                gatewayId = "gw-1",
            )
            // User edits locally while stale at syncedRevision=9
            store.update(
                displayName = "Android本地草稿",
                tagline = "本机并发修改",
                soulMarkdown = "本机并发正文",
                userAddressing = "搭档",
                source = AgentSoulStore.SOURCE_ANDROID_UI,
            )
            assertTrue(store.isPendingPushFor("gw-1"))

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val coord = AgentSoulCloudSyncCoordinator(
                store = store,
                scope = scope,
                targetProvider = { SoulSyncTarget("gw-1", client) },
                debounceMs = 20L,
            )

            // Reconcile sends PUT(baseRevision=9) -> gets 409 -> adopts cloud rev=10 & writes conflictBackup
            coord.reconcile("foreground")
            delay(80L) // Verify I1: 409 backup NEVER auto-repushes!

            assertEquals(1, observedPuts.size)
            assertEquals(9L, observedPuts[0]["baseRevision"]!!.jsonPrimitive.long)
            assertEquals("Mac新版人设", store.state.value.displayName)
            assertEquals(10L, store.syncedRevisionFor("gw-1"))
            assertFalse(store.isPendingPushFor("gw-1"))

            // Verify conflictBackup lives in independent slot (not in remote history)
            val backup = store.conflictBackup.value
            assertNotNull(backup)
            assertEquals("Android本地草稿", backup!!.displayName)
            assertEquals("本机并发正文", backup.soulMarkdown)
            assertEquals("搭档", backup.userAddressing)
            assertEquals(AgentSoulStore.CONFLICT_REASON_REVISION, backup.reason)
            assertTrue(store.state.value.history.none { it.displayName == "Android本地草稿" })

            // Even if another remote pull overwrites history, conflictBackup MUST survive!
            store.applyRemoteSoul(
                remote = serverSoul.get().copy(
                    history = listOf(AgentSoulSnapshot(id = "remote-h2", displayName = "新远端历史")),
                ),
                gatewayId = "gw-1",
            )
            assertEquals("Android本地草稿", store.conflictBackup.value?.displayName)

            // One-click "恢复本机版本" writes conflictBackup back to local, sets pending, and pushes with baseRevision=10 -> rev=11!
            val restored = coord.restoreConflictBackupAndReconcile(source = AgentSoulStore.SOURCE_ANDROID_UI)
            assertNotNull(restored)
            assertEquals(2, observedPuts.size)
            assertEquals(10L, observedPuts[1]["baseRevision"]!!.jsonPrimitive.long)
            assertEquals("Android本地草稿", store.state.value.displayName)
            assertEquals("本机并发正文", store.state.value.soulMarkdown)
            assertEquals("搭档", store.state.value.userAddressing)
            assertEquals(11L, store.syncedRevisionFor("gw-1"))
            assertFalse(store.isPendingPushFor("gw-1"))
            assertNull(store.conflictBackup.value)
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun http400ClearsPendingPushToPreventLoopAnd401TriggersRevocationCallback() = runBlocking {
        val statusToReturn = AtomicInteger(400)
        val putCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/soul") { exchange ->
            exchange.requestBody.bufferedReader().readText()
            if (exchange.requestMethod == "PUT") putCount.incrementAndGet()
            val status = statusToReturn.get()
            val payload = if (status == 400) {
                """{"error":"invalid_soul_payload"}"""
            } else {
                """{"error":"unauthorized"}"""
            }
            val bytes = payload.toByteArray()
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
                token = "tok",
                scheme = "http",
            )
            val store = AgentSoulStore(storageFile = null, clock = { 1700000500000L })
            store.applyRemoteSoul(AgentSoulState(revision = 2), "gw-1")
            val revoked = AtomicBoolean(false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val coord = AgentSoulCloudSyncCoordinator(
                store = store,
                scope = scope,
                targetProvider = { SoulSyncTarget("gw-1", client) },
                onAuthFailure = { _, error ->
                    if (error is MacGatewayException.Unauthorized) revoked.set(true)
                },
                debounceMs = 60_000L,
            )

            // 1. 400 clears pendingPush so subsequent reconcile with same hint doesn't spin in a PUT loop
            store.update(displayName = "非法载荷", source = AgentSoulStore.SOURCE_ANDROID_UI)
            assertTrue(store.isPendingPushFor("gw-1"))
            coord.reconcile("manual")
            assertFalse(store.isPendingPushFor("gw-1"))
            assertEquals(1, putCount.get())

            // 2. 401 invokes revocation callback
            statusToReturn.set(401)
            store.update(displayName = "吊销测试", source = AgentSoulStore.SOURCE_ANDROID_UI)
            coord.reconcile("manual")
            assertTrue(revoked.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun firstConnectRulesProtectForeignGatewayOriginAndRemoteExistingSoul() = runBlocking {
        val observedRequests = CopyOnWriteArrayList<String>()
        val serverSoul = AtomicReference(
            AgentSoulState(
                revision = 4L,
                updatedAtMs = 1700000600000L,
                displayName = "网关B云端人设",
                tagline = "from gw-b",
                soulMarkdown = "云端已有内容",
                isDefault = false,
                source = "macos_ui",
            ),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/soul") { exchange ->
            exchange.requestBody.bufferedReader().readText()
            observedRequests += exchange.requestMethod
            val payload = json.encodeToString(AgentSoulState.serializer(), serverSoul.get())
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused",
                token = "tok",
                scheme = "http",
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            // Rule 2: local persona came from gw-a (even with pendingPush=true) -> connecting to gw-b MUST NOT PUT!
            val storeForeign = AgentSoulStore(storageFile = null, clock = { 1700000601000L })
            storeForeign.applyRemoteSoul(
                remote = AgentSoulState(
                    revision = 3L,
                    displayName = "网关A旧人设",
                    tagline = "from gw-a",
                    soulMarkdown = "来自A",
                    isDefault = false,
                ),
                gatewayId = "gw-a",
            )
            storeForeign.update(tagline = "在A下离线改过", source = AgentSoulStore.SOURCE_ANDROID_UI)
            storeForeign.bindActiveGateway("gw-b")
            storeForeign.update(tagline = "配对 B 后首次 GET 前的修改")
            assertEquals("gw-a", storeForeign.originGatewayId)
            val coordForeign = AgentSoulCloudSyncCoordinator(
                store = storeForeign,
                scope = scope,
                targetProvider = { SoulSyncTarget("gw-b", client) },
                debounceMs = 60_000L,
            )
            coordForeign.reconcile("pairing")
            assertEquals(listOf("GET"), observedRequests)
            assertEquals("网关B云端人设", storeForeign.state.value.displayName)
            assertEquals("gw-b", storeForeign.originGatewayId)
            assertTrue(storeForeign.state.value.history.isEmpty())
            assertEquals("配对 B 后首次 GET 前的修改", storeForeign.conflictBackup.value?.tagline)
            assertEquals("网关A旧人设", storeForeign.conflictBackup.value?.displayName)
            assertEquals(AgentSoulStore.CONFLICT_REASON_DIFFERENT_GATEWAY, storeForeign.conflictBackup.value?.reason)

            storeForeign.bindActiveGateway("gw-c")
            assertNull(storeForeign.conflictBackup.value)
            assertFalse(storeForeign.restoreConflictBackup())
            storeForeign.bindActiveGateway("gw-b")
            assertNotNull(storeForeign.conflictBackup.value)

            // Rule 3: local custom persona never synced with gw-b (origin==null, with an unpaired pending edit) & cloud rev > 0 -> adopt cloud + conflictBackup
            observedRequests.clear()
            val storeFresh = AgentSoulStore(storageFile = null, clock = { 1700000602000L })
            storeFresh.update(displayName = "本地未同步自定义", tagline = "local", soulMarkdown = "local md")
            storeFresh.bindActiveGateway("gw-b")
            val coordFresh = AgentSoulCloudSyncCoordinator(
                store = storeFresh,
                scope = scope,
                targetProvider = { SoulSyncTarget("gw-b", client) },
                debounceMs = 60_000L,
            )
            coordFresh.reconcile("pairing")
            assertEquals(listOf("GET"), observedRequests)
            assertEquals("网关B云端人设", storeFresh.state.value.displayName)
            assertEquals("本地未同步自定义", storeFresh.conflictBackup.value?.displayName)
            assertEquals(AgentSoulStore.CONFLICT_REASON_FIRST_CONNECT, storeFresh.conflictBackup.value?.reason)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun legacyUnacknowledgedEditsMigrateWithTheLastServerRevision() {
        val dir = Files.createTempDirectory("soul-v1").toFile()
        try {
            val file = File(dir, "soul.json")
            file.writeText("""{"state":{"revision":9,"displayName":"离线人设","isDefault":false},"lastSyncedRevision":7}""")
            val orphanFile = File(dir, "unpaired.json")
            file.copyTo(orphanFile)
            val orphan = AgentSoulStore(orphanFile)
            orphan.bindActiveGateway(null)
            orphan.bindActiveGateway("new")
            orphan.update(tagline = "仍来自旧网关")
            assertTrue(orphan.isForeignOriginFor("new"))
            assertFalse(orphan.isPendingPushFor("new"))
            assertNull(orphan.acceptPull(AgentSoulState(), "new"))
            assertEquals("离线人设", orphan.conflictBackup.value?.displayName)

            val store = AgentSoulStore(file)
            store.bindActiveGateway("g", restoreLegacyPairing = true)
            assertEquals(2L, store.localRevision)
            assertEquals(7L, store.state.value.revision)
            assertEquals(7L, store.syncedRevision)
            assertTrue(store.pendingPush)
            val reloaded = AgentSoulStore(file)
            assertTrue(reloaded.pendingPush)
            assertEquals("离线人设", reloaded.state.value.displayName)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun restoringCloudHistoryPreservesOversizedFields() {
        val text = "远".repeat(35_000)
        val store = AgentSoulStore()
        store.applyRemoteSoul(
            AgentSoulState(
                revision = 8,
                history = listOf(AgentSoulSnapshot("previous", displayName = "old", soulMarkdown = text)),
            ),
            gatewayId = "g",
        )
        assertTrue(store.restoreSnapshot("previous"))
        assertEquals(text, store.toPutRequest().soulMarkdown)
        assertEquals(8L, store.syncedRevision)
        assertTrue(store.pendingPush)
    }

    @Test
    fun pullAndPutResponsesPreserveEditsMadeWhileRequestWasInFlight() = runBlocking {
        val store = AgentSoulStore()
        store.applyRemoteSoul(AgentSoulState(revision = 4, displayName = "基线", isDefault = false), "g")
        val puts = mutableListOf<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/soul") { exchange ->
            val (code, response) = if (exchange.requestMethod == "GET") {
                store.update(tagline = "GET 在途时编辑")
                200 to """{"revision":5,"displayName":"云端改名","isDefault":false}"""
            } else {
                val body = Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject
                puts.add(body)
                if (puts.size == 1) {
                    store.update(tagline = "400 返回前编辑")
                    400 to """{"error":"invalid_soul_payload"}"""
                } else {
                    store.update(tagline = "200 返回前编辑")
                    200 to """{"revision":6,"tagline":"已接收","isDefault":false}"""
                }
            }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "unused", "token", scheme = "http")
            val sync = AgentSoulCloudSyncCoordinator(
                store, scope, targetProvider = { SoulSyncTarget("g", client) }, debounceMs = 60_000L,
            )
            sync.syncOnce()
            assertEquals("GET 在途时编辑", puts.single()["tagline"]!!.jsonPrimitive.content)
            assertEquals(4L, puts.single()["baseRevision"]!!.jsonPrimitive.long)
            assertEquals("400 返回前编辑", store.state.value.tagline)
            assertTrue(store.pendingPush)
            sync.syncOnce()
            assertEquals("400 返回前编辑", puts.last()["tagline"]!!.jsonPrimitive.content)
            assertEquals("200 返回前编辑", store.state.value.tagline)
            assertEquals(6L, store.state.value.revision)
            assertEquals(6L, store.syncedRevision)
            assertTrue(store.pendingPush)
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun soulSyncTreatsGatewayRedirectAsAnError() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            paths += exchange.requestURI.path
            exchange.requestBody.use { it.readBytes() }
            if (exchange.requestURI.path == "/v2/soul") {
                exchange.responseHeaders.add("Location", "/moved")
                exchange.sendResponseHeaders(307, -1)
            } else {
                exchange.sendResponseHeaders(204, -1)
            }
            exchange.close()
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "unused", "token", scheme = "http")
            val readError = runCatching { client.getSoul() }.exceptionOrNull() as? MacGatewayException.Server
            val writeError = runCatching { client.putSoul(AgentSoulStore().toPutRequest(baseRevision = 0L)) }
                .exceptionOrNull() as? MacGatewayException.Server
            assertEquals(307, readError?.statusCode)
            assertEquals(307, writeError?.statusCode)
            assertEquals(listOf("/v2/soul", "/v2/soul"), paths)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rejectedSeedIsNotRetriedAcrossRestartUntilAnotherEdit() {
        val dir = Files.createTempDirectory("soul-rejected-seed").toFile()
        try {
            val file = File(dir, "soul.json")
            val store = AgentSoulStore(file)
            store.bindActiveGateway("g")
            store.update(soulMarkdown = "seed")
            assertEquals(0L, store.acceptPull(AgentSoulState(), "g"))
            store.rejectPendingRequest("g", store.localRevision)
            val reloaded = AgentSoulStore(file)
            reloaded.bindActiveGateway("g")
            assertNull(reloaded.acceptPull(AgentSoulState(), "g"))
            assertFalse(reloaded.pendingPush)
            assertEquals("seed", reloaded.state.value.soulMarkdown)
            reloaded.update(soulMarkdown = "corrected")
            assertEquals(0L, reloaded.acceptPull(AgentSoulState(), "g"))
            assertTrue(reloaded.pendingPush)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun coldStartWarmupBindsSoulListenerBeforeChatPageOpens() = runBlocking {
        val observedPuts = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/soul") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            if (exchange.requestMethod == "PUT") observedPuts += body
            val resp = """
                {
                  "revision": 1,
                  "updatedAtMs": 1700000700000,
                  "displayName": "冷启直改",
                  "tagline": "不进聊天页",
                  "soulMarkdown": "冷启动预热验证",
                  "userAddressing": "",
                  "avatarPresetId": "",
                  "isDefault": false,
                  "source": "android_ui",
                  "history": []
                }
            """.trimIndent()
            val bytes = resp.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused",
                token = "tok",
                scheme = "http",
            )
            val store = AgentSoulStore(storageFile = null, clock = { 1700000700000L })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            // Simulate lazy singleton MacGatewayRepository warmed up by AmberAgentApp.onCreate
            store.applyRemoteSoul(AgentSoulState(), "gw-cold")
            val lazyCoordinator = lazy {
                AgentSoulCloudSyncCoordinator(
                    store = store,
                    scope = scope,
                    targetProvider = { SoulSyncTarget("gw-cold", client) },
                    debounceMs = 20L,
                )
            }
            assertFalse(lazyCoordinator.isInitialized())

            val warmupJob = warmupMacGatewayRepository(
                scope = scope,
                resolve = { lazyCoordinator.value },
            )
            warmupJob.join()
            assertTrue(lazyCoordinator.isInitialized())

            // User edits persona directly without opening chat page -> listener is already bound and pushes PUT /v2/soul
            store.update(
                displayName = "冷启直改",
                tagline = "不进聊天页",
                soulMarkdown = "冷启动预热验证",
                source = AgentSoulStore.SOURCE_ANDROID_UI,
            )
            withTimeout(2_000L) {
                while (store.isPendingPushFor("gw-cold")) {
                    delay(10L)
                }
            }
            assertEquals(1, observedPuts.size)
            assertEquals(1L, store.syncedRevisionFor("gw-cold"))
            assertFalse(store.isPendingPushFor("gw-cold"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun resetAndSnapshotRetryFailedWritesWithoutNewRevision() = runBlocking {
        val root = Files.createTempDirectory("soul_restore_retry").toFile()
        try {
            val file = File(root, "state.json")
            val store = AgentSoulStore(storageFile = file, asyncPersist = true)
            assertTrue(store.update(displayName = "one"))
            assertTrue(store.awaitFlushed())
            assertTrue(store.update(displayName = "two"))
            assertTrue(store.awaitFlushed())
            val snapshot = store.state.value.history.first().id
            val temp = File(root, "state.json.tmp")
            suspend fun verifyRetry(expected: String, change: () -> Boolean) {
                assertTrue(temp.mkdir())
                assertTrue(change())
                assertFalse(store.awaitFlushed())
                val revision = store.localRevision
                assertTrue(temp.delete())
                assertFalse(change())
                assertTrue(store.awaitFlushed())
                val reloaded = AgentSoulStore(storageFile = file)
                assertEquals(expected, reloaded.state.value.displayName)
                assertEquals(revision, reloaded.localRevision)
            }
            verifyRetry("one") { store.restoreSnapshot(snapshot) }
            verifyRetry(AgentSoulStore.DEFAULT_DISPLAY_NAME) { store.resetToDefault() }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedPersonaSaveReportsFailureAndKeepsTheLatestPendingDraft() = runBlocking {
        val root = Files.createTempDirectory("soul_write_failure").toFile()
        try {
            val parent = File(root, "blocked").apply { writeText("not a directory") }
            val file = File(parent, "state.json")
            val store = AgentSoulStore(storageFile = file, asyncPersist = true)
            val tool = createAgentSoulTools(store).single { it.name == AGENT_SOUL_UPDATE_TOOL_NAME }
            suspend fun save(name: String) = parseToolJsonOutput(tool.execute(buildJsonObject {
                put("display_name", JsonPrimitive(name))
            }))
            assertFalse(save("first").getValue("ok").jsonPrimitive.boolean)
            assertFalse(store.awaitFlushed())
            assertTrue(store.hasPendingPush())
            assertEquals("first", store.state.value.displayName)
            assertFalse(save("latest").getValue("ok").jsonPrimitive.boolean)
            val revision = store.localRevision
            assertTrue(parent.delete())
            assertTrue(save("latest").getValue("ok").jsonPrimitive.boolean)
            assertTrue(store.awaitFlushed())
            val reloaded = AgentSoulStore(storageFile = file)
            assertEquals("latest", reloaded.state.value.displayName)
            assertEquals(revision, reloaded.localRevision)
            assertTrue(reloaded.hasPendingPush())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun asyncPersistOffloadsDiskWriteAndCoalescesFinalSoulState() = runBlocking {
        val tempDir = Files.createTempDirectory("agent_soul_async_test").toFile()
        try {
            val storageFile = File(tempDir, "agent_soul_state.json")
            var now = 1_000L
            val store = AgentSoulStore(
                storageFile = storageFile,
                clock = {
                    now += 10L
                    now
                },
                asyncPersist = true,
            )
            for (i in 1..15) {
                store.update(displayName = "异步角色-$i", tagline = "签名-$i")
            }
            assertEquals("异步角色-15", store.state.value.displayName)
            store.awaitFlushed()

            val reloaded = AgentSoulStore(storageFile = storageFile)
            assertEquals("异步角色-15", reloaded.state.value.displayName)
            assertEquals("签名-15", reloaded.state.value.tagline)
            assertEquals(8, reloaded.state.value.history.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
