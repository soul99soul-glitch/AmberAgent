package app.amber.feature.macgateway

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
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
}
