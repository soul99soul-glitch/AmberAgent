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
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePresenceStatusTest {

    @Test
    fun parsesPushReachableWithLegacyDefaults() {
        val standby = MacGatewayJson.decodeFromString(
            DeviceCapabilitiesSnapshot.serializer(),
            """{"deviceId":"ios-1","deviceName":"iPhone 18 Pro","platform":"ios","live":false,"pushReachable":true,"updatedAtMs":2000}""",
        )
        assertFalse(standby.live)
        assertTrue(standby.pushReachable)
        assertEquals(DevicePresenceState.STANDBY_PUSH_REACHABLE, standby.presenceState)
        assertEquals("待机 · 推送可达", standby.presenceState.label)

        val omitted = MacGatewayJson.decodeFromString(
            DeviceCapabilitiesSnapshot.serializer(),
            """{"deviceId":"mac-1","deviceName":"MacBook Pro","platform":"macos","live":false,"updatedAtMs":1000}""",
        )
        assertFalse(omitted.pushReachable)
        assertEquals(DevicePresenceState.OFFLINE, omitted.presenceState)
        assertEquals("离线", omitted.presenceState.label)

        val nullField = MacGatewayJson.decodeFromString(
            DeviceCapabilitiesSnapshot.serializer(),
            """{"deviceId":"mac-2","platform":"macos","live":false,"pushReachable":null,"updatedAtMs":1000}""",
        )
        assertFalse(nullField.pushReachable)
        assertEquals(DevicePresenceState.OFFLINE, nullField.presenceState)

        val liveWithPush = MacGatewayJson.decodeFromString(
            DeviceCapabilitiesSnapshot.serializer(),
            """{"deviceId":"ios-2","platform":"ios","live":true,"pushReachable":true,"updatedAtMs":500}""",
        )
        assertEquals(DevicePresenceState.ONLINE, liveWithPush.presenceState)
        assertEquals("在线", liveWithPush.presenceState.label)
    }

    @Test
    fun sortsOnlineThenStandbyThenOfflineWithUpdatedAtDescending() {
        val input = listOf(
            DeviceCapabilitiesSnapshot(deviceId = "offline-new", live = false, pushReachable = false, updatedAtMs = 9000L),
            DeviceCapabilitiesSnapshot(deviceId = "standby-old", live = false, pushReachable = true, updatedAtMs = 4000L),
            DeviceCapabilitiesSnapshot(deviceId = "online-old", live = true, pushReachable = false, updatedAtMs = 1000L),
            DeviceCapabilitiesSnapshot(deviceId = "standby-new", live = false, pushReachable = true, updatedAtMs = 8000L),
            DeviceCapabilitiesSnapshot(deviceId = "offline-old", live = false, pushReachable = false, updatedAtMs = 2000L),
            DeviceCapabilitiesSnapshot(deviceId = "online-new", live = true, pushReachable = true, updatedAtMs = 3000L),
        )

        val sortedIds = input.sortedByPresence().map { it.deviceId }
        assertEquals(
            listOf("online-new", "online-old", "standby-new", "standby-old", "offline-new", "offline-old"),
            sortedIds,
        )
    }

    @Test
    fun repositoryListsAndAppliesPresenceSseWithThreeStateSorting() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val method = exchange.requestMethod
            val path = exchange.requestURI.rawPath
            val (status, body) = when {
                method == "PUT" && path == "/v2/devices/self/capabilities" ->
                    200 to """{"deviceId":"dev-self","deviceName":"Android","platform":"android","live":true,"updatedAtMs":1000}"""

                method == "GET" && path == "/v2/devices/capabilities" ->
                    200 to """[
                        {"deviceId":"dev-offline","deviceName":"Old Mac","platform":"macos","live":false,"updatedAtMs":5000},
                        {"deviceId":"dev-standby","deviceName":"iPhone 18 Pro","platform":"ios","live":false,"pushReachable":true,"updatedAtMs":4000},
                        {"deviceId":"dev-online","deviceName":"MacBook Pro","platform":"macos","live":true,"pushReachable":false,"updatedAtMs":2000}
                    ]"""

                else -> 404 to """{"error":"not_found"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val tempDir = Files.createTempDirectory("amber-device-presence-test").toFile()
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val createdClient = AtomicReference<MacGatewayClient?>(null)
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
                        .also { createdClient.set(it) }
                },
                deviceToolConsentStore = InMemoryDeviceToolConsentStore(DeviceToolConsentState(enabled = false)),
                deviceToolDelegate = NoOpDeviceToolDelegate,
                localDeviceNameProvider = { "Android" },
            )
            repo.awaitReady()

            val listed = repo.listPairedDeviceCapabilities()
            assertEquals(listOf("dev-online", "dev-standby", "dev-offline"), listed.map { it.deviceId })
            assertEquals(DevicePresenceState.STANDBY_PUSH_REACHABLE, listed[1].presenceState)

            // SSE update moves dev-offline into standby with pushReachable=true and newer updatedAtMs than dev-standby.
            repo.handleStreamEvent(
                requireNotNull(createdClient.get()),
                CrossDeviceEventEnvelope(
                    type = CrossDeviceEventType.DEVICE_PRESENCE,
                    payload = buildJsonObject {
                        put("deviceId", "dev-offline")
                        put("deviceName", "Old Mac")
                        put("platform", "macos")
                        put("live", false)
                        put("pushReachable", true)
                        put("updatedAtMs", 6000L)
                    },
                ),
            )
            val afterSse = repo.deviceToolLoopState.value.pairedDevices
            assertEquals(listOf("dev-online", "dev-offline", "dev-standby"), afterSse.map { it.deviceId })
            assertEquals(DevicePresenceState.STANDBY_PUSH_REACHABLE, afterSse[1].presenceState)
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
