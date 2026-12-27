package app.amber.feature.macgateway

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SecretStoreBackend
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
                context = ContextWrapper(null),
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
