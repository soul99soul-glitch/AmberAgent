package app.amber.feature.macgateway

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SecretStoreBackend
import app.amber.feature.ui.pages.setting.deviceRemovalError
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDeviceNameResolverTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun xiaomiMarketNamePropertyWinsOverOtherGlobalDeviceName() {
        val props = mapOf(
            "ro.product.marketname" to "Xiaomi 18",
            "ro.product.odm.marketname" to "Xiaomi 18",
        )
        val resolved = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                systemProperty = { props[it] },
                globalDeviceName = { "阿奎尔的备用机" },
                globalDeviceNameKey = { "阿奎尔的备用机" },
                secureBluetoothName = { "M261DB" },
                buildModel = { "M261DB" },
            ),
        )
        assertEquals("Xiaomi 18", resolved)
    }

    @Test
    fun oppoSkipsModelCodeInGlobalDeviceNameAndHitsOplusMarketName() {
        val props = mapOf(
            "ro.product.marketname" to "pma110", // equals Build.MODEL ignoring case -> must skip
            "ro.vendor.oplus.market.name" to "OPPO Find X9 Ultra",
        )
        val resolved = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                systemProperty = { props[it] },
                globalDeviceName = { "PMA110" },
                globalDeviceNameKey = { "PMA110" },
                secureBluetoothName = { "PMA110" },
                buildModel = { "PMA110" },
            ),
        )
        assertEquals("OPPO Find X9 Ultra", resolved)
    }

    @Test
    fun fallsBackToGlobalDeviceNameAndBluetoothNameWhenMarketPropertiesUnavailable() {
        val fromGlobal = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                systemProperty = { throw SecurityException("selinux_denied") },
                globalDeviceName = { "Xiaomi 18" },
                buildModel = { "M261DB" },
            ),
        )
        assertEquals("Xiaomi 18", fromGlobal)

        val fromBluetooth = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                systemProperty = { null },
                globalDeviceName = { "PMA110" },
                globalDeviceNameKey = { "pma110" },
                secureBluetoothName = { "OPPO Find X9 Ultra" },
                buildModel = { "PMA110" },
            ),
        )
        assertEquals("OPPO Find X9 Ultra", fromBluetooth)
    }

    @Test
    fun fallsBackToGlobalDeviceNameThenBuildModelThenAndroid() {
        val fallbackGlobal = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                globalDeviceName = { "PMA110" },
                buildModel = { "pma110" },
            ),
        )
        assertEquals("PMA110", fallbackGlobal)

        val fallbackModel = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                buildModel = { "M261DB" },
            ),
        )
        assertEquals("M261DB", fallbackModel)

        val fallbackAndroid = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                systemProperty = { "   " },
                globalDeviceName = { "\n\t" },
                globalDeviceNameKey = { "" },
                secureBluetoothName = { null },
                buildModel = { "  " },
            ),
        )
        assertEquals("Android", fallbackAndroid)
    }

    @Test
    fun normalizesWhitespaceNewlinesAndTruncatesTo64Chars() {
        val raw = "  OPPO\tFind\n  X9   Ultra   " + "A".repeat(80)
        val resolved = AndroidDeviceNameResolver.resolve(
            AndroidDeviceNameSources(
                systemProperty = { key -> if (key == "ro.vendor.oplus.market.name") raw else null },
                buildModel = { "PMA110" },
            ),
        )
        assertEquals(64, resolved.length)
        assertFalse(resolved.contains('\n'))
        assertFalse(resolved.contains('\t'))
        assertFalse(resolved.contains("  "))
        assertEquals(("OPPO Find X9 Ultra " + "A".repeat(80)).take(64), resolved)
    }

    @Test
    fun executorAndClientPutDeviceCapabilitiesIncludeNormalizedDeviceName() = runBlocking {
        val capturedBodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/devices/self/capabilities") { exchange ->
            capturedBodies += exchange.requestBody.bufferedReader().readText()
            val resp = """{"deviceId":"dev-android-1","deviceName":"OPPO Find X9 Ultra","platform":"android","protocol":"device-tool/1","appVersion":"2.6.8","tools":["device_status"],"consent":{"deviceStatus":true},"live":true,"updatedAtMs":1000}"""
            val bytes = resp.toByteArray(Charsets.UTF_8)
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
                token = "tok-1",
                scheme = "http",
            )
            val executor = AndroidDeviceToolExecutor(
                consentProvider = { DeviceToolConsentState(enabled = true, deviceStatus = true) },
                delegate = NoOpDeviceToolDelegate,
                deviceNameProvider = { "  OPPO  Find\nX9 Ultra  " },
            )
            val built = executor.buildCapabilitiesRequest(appVersion = "2.6.8")
            assertEquals("OPPO Find X9 Ultra", built.deviceName)

            val snap = client.putDeviceCapabilities(built)
            assertEquals("OPPO Find X9 Ultra", snap.deviceName)

            // Direct optional deviceName override on MacGatewayClient.putDeviceCapabilities
            client.putDeviceCapabilities(
                request = DeviceCapabilitiesRequest(appVersion = "2.6.8"),
                deviceName = "  Xiaomi   18 ",
            )

            // Blank/null deviceName is omitted from JSON body
            client.putDeviceCapabilities(
                request = DeviceCapabilitiesRequest(appVersion = "2.6.8", deviceName = "   "),
            )

            assertEquals(3, capturedBodies.size)
            val firstJson = json.parseToJsonElement(capturedBodies[0]).jsonObject
            assertEquals("OPPO Find X9 Ultra", firstJson["deviceName"]?.jsonPrimitive?.content)

            val secondJson = json.parseToJsonElement(capturedBodies[1]).jsonObject
            assertEquals("Xiaomi 18", secondJson["deviceName"]?.jsonPrimitive?.content)

            val thirdJson = json.parseToJsonElement(capturedBodies[2]).jsonObject
            assertNull(thirdJson["deviceName"])
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun clientRenameDeviceSendsPatchWithNormalizedNameAndRejectsInvalidInput() = runBlocking {
        val captured = CopyOnWriteArrayList<Triple<String, String, String>>()
        val authHeaders = CopyOnWriteArrayList<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val reqBody = exchange.requestBody.bufferedReader().readText()
            captured += Triple(exchange.requestMethod, exchange.requestURI.rawPath, reqBody)
            authHeaders += exchange.requestHeaders.getFirst("Authorization")
            val resp = """{"ok":true,"deviceId":"dev-oppo-1","deviceName":"OPPO Find X9 Ultra"}"""
            val bytes = resp.toByteArray(Charsets.UTF_8)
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
                token = "tok-rename",
                scheme = "http",
            )

            val blankErr = runCatching { client.renameDevice("dev-oppo-1", "   \n\t ") }.exceptionOrNull()
            assertTrue(blankErr is IllegalArgumentException)
            val badIdErr = runCatching { client.renameDevice("../evil", "Xiaomi 18") }.exceptionOrNull()
            assertTrue(badIdErr is IllegalArgumentException)
            assertTrue(captured.isEmpty())

            val renamed = client.renameDevice("dev-oppo-1", "  OPPO   Find\nX9 Ultra  ")
            assertEquals("OPPO Find X9 Ultra", renamed)
            assertEquals(1, captured.size)
            assertEquals("PATCH", captured[0].first)
            assertEquals("/v2/devices/dev-oppo-1", captured[0].second)
            assertEquals("Bearer tok-rename", authHeaders.single())
            val reqJson = json.parseToJsonElement(captured[0].third).jsonObject
            assertEquals("OPPO Find X9 Ultra", reqJson["name"]?.jsonPrimitive?.content)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun removeDeviceChecksBearerReceiptAndDistinguishesLegacyRoutesFromMissingDevices() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val reply = AtomicReference(200 to """{"ok":true,"deviceId":"peer","removed":true}""")
        val calls = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            calls += listOf(exchange.requestMethod, exchange.requestURI.rawPath,
                exchange.requestHeaders.getFirst("Authorization")).joinToString(" ")
            val (status, body) = reply.get()
            val bytes = body.encodeToByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            assertTrue(runCatching { client.removeDevice("../other") }.exceptionOrNull() is IllegalArgumentException)
            client.removeDevice("peer")
            assertEquals("DELETE /v2/devices/peer Bearer token", calls.single())
            suspend fun failure(code: Int, body: String): Exception {
                reply.set(code to body)
                return runCatching { client.removeDevice("peer") }.exceptionOrNull() as? Exception
                    ?: error("expected failure for $code: $body")
            }
            for (status in listOf(404, 405)) {
                assertEquals("当前云端暂不支持移除设备", deviceRemovalError(failure(status, "Not Found")))
            }
            assertEquals("请用「断开连接」解绑本机",
                deviceRemovalError(failure(400, """{"error":"cannot_remove_self"}""")))
            assertTrue(failure(200, """{"ok":true,"deviceId":"other","removed":true}""") is MacGatewayException.InvalidResponse)
            assertTrue(failure(200, """{"ok":true,"deviceId":"peer","removed":false}""") is MacGatewayException.InvalidResponse)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun removeOtherDeviceRefreshesCacheAndRevokesOnlyItsDirectTrustEvenWhenRefreshFails() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<String>()
        // The first refresh races replication and still lists "a". The second fails offline.
        val listed = CopyOnWriteArrayList(listOf("a", "b", "c"))
        val expected = listed.toMutableSet()
        val offline = AtomicBoolean(false)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath
            val id = path.substringAfterLast('/')
            requests += "${exchange.requestMethod} $path"
            val (code, body) = when (exchange.requestMethod) {
                "PUT" -> 200 to """{"deviceId":"dev-self","platform":"android"}"""
                "GET" -> if (offline.get()) 500 to "{}" else 200 to listed.joinToString(",", "[", "]") {
                    """{"deviceId":"$it","deviceName":"$it","platform":"android"}"""
                }
                "DELETE" -> {
                    if (id == "b") 404 to """{"error":"device_not_found"}"""
                    else 200 to """{"ok":true,"deviceId":"$id","removed":true}"""
                }
                else -> 405 to "{}"
            }
            val bytes = body.encodeToByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val tempDir = Files.createTempDirectory("amber-remove-device-test").toFile()
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = connectedRepository(server, tempDir, ioScope)
            val state = repo.state.value
            val connection = requireNotNull(state.connection)
            assertFalse(connection.isOtherDevice("dev-self"))
            assertTrue(connection.isOtherDevice("a"))
            assertTrue(runCatching { repo.removeDevice("dev-self", state.generation) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { repo.removeDevice("a", state.generation + 1) }.exceptionOrNull() is MacGatewayException.Conflict)
            assertFalse(requests.any { it.startsWith("DELETE") })
            assertEquals(3, repo.listPairedDeviceCapabilities().size)
            val trust = requireNotNull(repo.peerDirectRouter).trustStore
            val domain = PeerDirectDomainKey.fromConnection(connection)
            val identities = InMemoryPeerDirectIdentityProvider()
            for (id in listOf("b", "c")) {
                val pin = identities.getOrCreateIdentity(domain.copy(localDeviceId = id)).spkiSha256
                trust.putTrustedPeerForTest(domain, TrustedPeerRecord(id, pin))
            }
            for (id in listOf("a", "b")) {
                offline.set(id == "b")
                val remaining = repo.removeDevice(id, state.generation)
                expected.remove(id)
                assertEquals(expected, remaining.map { it.deviceId }.toSet())
                assertEquals(expected, repo.deviceToolLoopState.value.pairedDevices.map { it.deviceId }.toSet())
                assertEquals(listOf("DELETE /v2/devices/$id", "GET /v2/devices/capabilities"), requests.takeLast(2))
            }
            assertEquals(listOf("c"), repo.projectPairedDevices().map { it.deviceId })
            assertEquals(listOf("c"), trust.peersFor(domain).map { it.deviceId })
            offline.set(false)
            listed.retainAll(expected)
            assertEquals("c", repo.listPairedDeviceCapabilities().single().deviceId)
            listed += "a"
            assertEquals(setOf("a", "c"), repo.listPairedDeviceCapabilities().map { it.deviceId }.toSet())
        } finally {
            ioScope.cancel()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun removalSurvivesCallerCancellationAndRejectsLateListsAndPresence() = runBlocking<Unit> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val deleteStarted = CompletableDeferred<Unit>()
        val releaseDelete = CountDownLatch(1)
        val refreshStarted = CompletableDeferred<Unit>()
        val releaseRefresh = CountDownLatch(1)
        val blockRefresh = AtomicBoolean(false)
        val list = AtomicReference("""[{"deviceId":"initial"}]""")
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = when {
                exchange.requestMethod == "DELETE" -> {
                    val id = path.substringAfterLast('/')
                    if (id == "a") {
                        deleteStarted.complete(Unit)
                        releaseDelete.await(10, TimeUnit.SECONDS)
                    } else blockRefresh.set(true)
                    """{"ok":true,"deviceId":"$id","removed":true}"""
                }
                path == "/v2/devices/capabilities" -> {
                    val response = list.get()
                    if (blockRefresh.getAndSet(false)) {
                        refreshStarted.complete(Unit)
                        releaseRefresh.await(10, TimeUnit.SECONDS)
                    }
                    exchange.responseHeaders.add(PeerDirectContract.HEADER_PEER_DIRECT, "1")
                    response
                }
                else -> """{"deviceId":"dev-self","platform":"android"}"""
            }.encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val dir = Files.createTempDirectory("amber-membership").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = connectedRepository(server, dir, scope)
            val generation = repo.state.value.generation
            val client = repo.deliveryClient(generation)
            val router = requireNotNull(repo.peerDirectRouter)
            val domain = PeerDirectDomainKey.fromConnection(requireNotNull(repo.state.value.connection))
            val peers = InMemoryPeerDirectIdentityProvider()
            val self = DeviceCapabilitiesSnapshot("dev-self", peerDirect = router.currentLocalPeerDirectInfo())
            val members = listOf(self) + listOf("a", "b", "c").map { id ->
                val pin = peers.getOrCreateIdentity(domain.copy(localDeviceId = id)).spkiSha256
                DeviceCapabilitiesSnapshot(id, peerDirect = PeerDirectInfo(1, pin))
            }
            withTimeout(10_000) { repo.deviceToolLoopState.first { it.pairedDevices.any { d -> d.deviceId == "initial" } } }
            list.set(MacGatewayJson.encodeToString(members))
            val old = client.listDeviceCapabilitiesWithPeerDirect()
            repo.commitDeviceList(client, old)
            assertEquals(3, router.trustStore.peersFor(domain).size)

            val page = async { repo.removeDevice("a", generation) }
            withTimeout(10_000) { deleteStarted.await() }
            page.cancelAndJoin()
            releaseDelete.countDown()
            withTimeout(10_000) { repo.deviceToolLoopState.first { state -> state.pairedDevices.none { it.deviceId == "a" } } }
            val stale = runCatching { repo.commitDeviceList(client, old) }.exceptionOrNull()
            assertEquals("device_list_changed", (stale as? MacGatewayException.Conflict)?.code)
            assertNull(router.trustStore.findByDeviceId(domain, "a"))

            val removal = async { repo.removeDevice("b", generation) }
            withTimeout(10_000) { refreshStarted.await() }
            client.applyPresence("a") { error("pending removal accepted a late presence") }
            list.set(MacGatewayJson.encodeToString(listOf(self)))
            repo.handleStreamEvent(client, CrossDeviceEventEnvelope(type = "device.removed",
                payload = buildJsonObject { put("deviceId", "c") }))
            assertEquals("c", router.trustStore.peersFor(domain).single().deviceId)
            releaseRefresh.countDown()
            assertFalse(removal.await().any { it.deviceId == "b" })
            withTimeout(10_000) { repo.deviceToolLoopState.first { it.pairedDevices == listOf(self) } }
            assertTrue(router.trustStore.peersFor(domain).isEmpty())

            // A presence after the verified removal must not repopulate the missing member, either.
            val renamed = self.copy(deviceName = "new")
            list.set(MacGatewayJson.encodeToString(listOf(renamed)))
            repo.handleStreamEvent(client, CrossDeviceEventEnvelope(type = "device.presence",
                payload = buildJsonObject { put("deviceId", "a"); put("live", true) }))
            assertFalse(repo.deviceToolLoopState.value.pairedDevices.any { it.deviceId == "a" })
            withTimeout(10_000) { repo.deviceToolLoopState.first { it.pairedDevices == listOf(renamed) } }
        } finally {
            releaseDelete.countDown()
            releaseRefresh.countDown()
            scope.cancel()
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    private suspend fun connectedRepository(server: HttpServer, tempDir: File, ioScope: CoroutineScope): MacGatewayRepository {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = ioScope,
            produceFile = { File(tempDir, "mac_gateway.preferences_pb") },
        )
        val connection = MacGatewayConnection(
            gatewayId = "gw-cloud",
            name = "Amber Cloud",
            addrs = listOf("127.0.0.1"),
            port = server.address.port,
            fingerprint = "fp",
            deviceId = "dev-self",
            role = GatewayEndpointRole.CLOUD,
        )
        val secretStore = SecretStore(InMemorySecretBackend(), NoopSecretCipher())
        GatewayTokenVault(secretStore).write("gw-cloud", "tok-cloud")
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("connection")] =
                MacGatewayJson.encodeToString(MacGatewayConnection.serializer(), connection)
        }
        val repo = MacGatewayRepository(
            context = object : ContextWrapper(null) {
                override fun getNoBackupFilesDir(): File = tempDir
            },
            appScope = ioScope,
            secretStore = secretStore,
            dataStore = dataStore,
            foregroundFlow = MutableStateFlow(false),
            clientFactory = { conn, tok ->
                MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, tok, scheme = "http", endpointRole = conn.role)
            },
            deviceToolConsentStore = InMemoryDeviceToolConsentStore(DeviceToolConsentState(enabled = false)),
            deviceToolDelegate = NoOpDeviceToolDelegate,
            localDeviceNameProvider = { "Xiaomi 18" },
        )
        repo.awaitReady()
        return repo
    }

    @Test
    fun repositoryRenameDeviceUpdatesLocalCacheAndRefreshesCloudDevices() = runBlocking {
        val currentOppoName = AtomicReference("PMA110")
        val failNextList = AtomicBoolean(false)
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val method = exchange.requestMethod
            val path = exchange.requestURI.rawPath
            val reqBody = exchange.requestBody.bufferedReader().readText()
            requests += method to path

            val (status, respBody) = when {
                method == "PUT" && path == "/v2/devices/self/capabilities" ->
                    200 to """{"deviceId":"dev-self","deviceName":"Xiaomi 18","platform":"android","live":true,"updatedAtMs":1000}"""

                method == "GET" && path == "/v2/devices/capabilities" -> {
                    if (failNextList.getAndSet(false)) {
                        500 to """{"error":"temporary_unavailable"}"""
                    } else {
                        200 to """[{"deviceId":"dev-oppo-1","deviceName":"${currentOppoName.get()}","platform":"android","live":true,"updatedAtMs":2000}]"""
                    }
                }

                method == "PATCH" && path == "/v2/devices/dev-oppo-1" -> {
                    val newName = json.parseToJsonElement(reqBody).jsonObject["name"]!!.jsonPrimitive.content
                    currentOppoName.set(newName)
                    200 to """{"ok":true,"deviceId":"dev-oppo-1","deviceName":"$newName"}"""
                }

                else -> 404 to """{"error":"not_found"}"""
            }
            val bytes = respBody.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val tempDir = Files.createTempDirectory("amber-rename-device-test").toFile()
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = connectedRepository(server, tempDir, ioScope)
            val initial = repo.listPairedDeviceCapabilities()
            assertEquals("PMA110", initial.single().deviceName)
            assertEquals("PMA110", repo.deviceToolLoopState.value.pairedDevices.single().deviceName)

            val refreshed = repo.renameDevice("dev-oppo-1", "  OPPO Find X9 Ultra ")
            assertEquals("OPPO Find X9 Ultra", refreshed.single().deviceName)
            assertEquals("OPPO Find X9 Ultra", repo.deviceToolLoopState.value.pairedDevices.single().deviceName)
            assertTrue(requests.any { it.first == "PATCH" && it.second == "/v2/devices/dev-oppo-1" })

            // Even if the follow-up GET /v2/devices/capabilities fails transiently, the local cache stays updated.
            failNextList.set(true)
            val optimistic = repo.renameDevice("dev-oppo-1", "我的主力机")
            assertEquals("我的主力机", optimistic.single().deviceName)
            assertEquals("我的主力机", repo.deviceToolLoopState.value.pairedDevices.single().deviceName)

            val manager = app.amber.core.ai.tools.DataManageTool(
                app.amber.feature.todo.PersonalTodoStore(), app.amber.feature.notes.AgentNotesStore(),
                app.amber.feature.bot.SpecialistBotStore(), { app.amber.core.settings.Settings() }, "main", repo,
            )
            val receipt = manager.run(buildJsonObject {
                put("domain", "device")
                put("action", "rename")
                put("id", "dev-oppo-1")
                put("name", "备用机")
            })
            assertEquals("ok", receipt["status"]?.jsonPrimitive?.content)
            assertEquals("备用机", currentOppoName.get())
            repo.updateDeviceToolConsent { it.copy(enabled = true, clipboard = true, blocks = true) }
            suspend fun revoke(id: String) = manager.run(buildJsonObject {
                put("domain", "device")
                put("action", "revoke")
                put("id", id)
            })
            assertEquals("unsupported", revoke("dev-oppo-1")["status"]?.jsonPrimitive?.content)
            assertTrue(repo.deviceToolConsent.value.enabled)
            assertEquals("revoked", revoke("dev-self")["status"]?.jsonPrimitive?.content)
            assertFalse(repo.deviceToolConsent.value.enabled)
            assertFalse(repo.deviceToolConsent.value.clipboard)
            assertFalse(repo.deviceToolConsent.value.blocks)
        } finally {
            ioScope.cancel()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    private object NoOpDeviceToolDelegate : AndroidDeviceToolDelegate {
        override suspend fun readDeviceStatus(isForeground: Boolean): JsonObject =
            buildJsonObject { put("ok", true) }

        override suspend fun readClipboard(isForeground: Boolean, maxChars: Int) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("ok", true) })

        override suspend fun writeClipboard(text: String) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("ok", true) })

        override suspend fun searchMedia(type: String, query: String, limit: Int, screenshotsOnly: Boolean) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("ok", true) })

        override suspend fun readMedia(
            path: String,
            maxEdgePx: Int,
            uploadToRelay: Boolean,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("ok", true) })

        override suspend fun virtualScreenScreenshot(
            runId: String?,
            displayId: Int?,
            maxEdgePx: Int,
            timeoutMs: Long,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("ok", true) })

        override suspend fun virtualScreenRun(
            args: JsonObject,
            timeoutMs: Long,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, buildJsonObject { put("ok", true) })
    }

    private class InMemorySecretBackend : SecretStoreBackend {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private class NoopSecretCipher : SecretCipher {
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(stored: String): String = stored
    }
}
