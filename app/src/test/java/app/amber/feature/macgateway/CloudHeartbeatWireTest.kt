package app.amber.feature.macgateway

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudHeartbeatWireTest {
    // ProactiveRoutes encodes default-valued settings in the restraint snapshot.
    private val heartbeat = """
        {
          "quietHoursEnabled":true,"quietHoursStart":"23:00","quietHoursEnd":"08:00","zoneId":"UTC",
          "dailyMaxPushes":5,"pushesToday":1,"remainingToday":4,"bufferedPulseCount":0,"mutedTopicsCount":0,
          "autoReactionsEnabled":true,"heartbeatIntervalMinutes":0,"heartbeatMaxDigsPerDay":8,"heartbeatMaxTokensPerDay":60000,
          "heartbeatMaxDeliveriesPerDay":2,"heartbeatDigsToday":3,"heartbeatTokensUsedToday":1234,
          "heartbeatTokensReservedToday":800,"heartbeatDeliveriesToday":1,"heartbeatConfigVersion":7
        }
    """.trimIndent()

    @Test
    fun summaryAndSparsePatchesUseDaemonHeartbeatAndAutoReactionsFields() {
        val requests = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<String>()
        var restraint = Json.parseToJsonElement(heartbeat).jsonObject
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI.path}"
            bodies += exchange.requestBody.bufferedReader().use { it.readText() }
            val response = when (exchange.requestURI.path) {
                "/v2/proactive/summary" ->
                    """{"monitors":[],"webhooks":[],"restraint":$restraint,"recentRuns":[],"wakeups":[],"openLoopsCount":2,"mailWatches":[]}"""
                else -> {
                    val patch = Json.parseToJsonElement(bodies.last()).jsonObject
                    val supported = patch.filterKeys { it == "heartbeatMaxDigsPerDay" || it == "autoReactionsEnabled" }
                    restraint = JsonObject(restraint + supported)
                    """{"restraint":$restraint}"""
                }
            }.toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            runBlocking {
                val snapshot = client.proactiveSummary().restraint
                assertTrue(snapshot.supportsHeartbeat)
                assertEquals(0, snapshot.heartbeatIntervalMinutes)
                assertEquals(3, snapshot.heartbeatDigsToday)
                assertEquals(1234, snapshot.heartbeatTokensUsedToday)
                assertEquals(800, snapshot.heartbeatTokensReservedToday)
                assertEquals(1, snapshot.heartbeatDeliveriesToday)
                assertEquals(true, snapshot.autoReactionsEnabled)
                val updated = client.proactivePatchRestraint(CloudProactiveRestraintPatch(heartbeatMaxDigsPerDay = 0))
                assertEquals(0, updated.heartbeatMaxDigsPerDay)
                val disabled = client.proactivePatchRestraint(CloudProactiveRestraintPatch(autoReactionsEnabled = false))
                assertEquals(false, disabled.autoReactionsEnabled)
                assertEquals(false, client.proactiveSummary().restraint.autoReactionsEnabled)
            }
            assertEquals(
                listOf("GET /v2/proactive/summary", "PATCH /v2/proactive/restraint", "PATCH /v2/proactive/restraint", "GET /v2/proactive/summary"),
                requests,
            )
            assertEquals(mapOf("heartbeatMaxDigsPerDay" to JsonPrimitive(0)), Json.parseToJsonElement(bodies[1]).jsonObject)
            assertEquals(mapOf("autoReactionsEnabled" to JsonPrimitive(false)), Json.parseToJsonElement(bodies[2]).jsonObject)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun oldSummaryExposesNoM3ControlsAndIgnoredPatchCannotReportSavedEvenWhenSettingDefaults() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = """{"restraint":{"quietHoursEnabled":false,"dailyMaxPushes":3}}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            val snapshot = runBlocking { client.proactiveSummary().restraint }
            assertFalse(snapshot.quietHoursEnabled)
            assertFalse(snapshot.supportsHeartbeat)
            assertNull(snapshot.autoReactionsEnabled)
            listOf(
                CloudProactiveRestraintPatch(heartbeatIntervalMinutes = 0),
                CloudProactiveRestraintPatch(heartbeatMaxDigsPerDay = 8),
                CloudProactiveRestraintPatch(autoReactionsEnabled = true),
            ).forEach { patch ->
                assertThrows(MacGatewayException.MutationUnconfirmed::class.java) {
                    runBlocking { client.proactivePatchRestraint(patch) }
                }
            }
            runBlocking { client.proactivePatchRestraint(CloudProactiveRestraintPatch(dailyMaxPushes = 3)) }
        } finally {
            server.stop(0)
        }
    }
}
