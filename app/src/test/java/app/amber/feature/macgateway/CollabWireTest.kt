package app.amber.feature.macgateway

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class CollabWireTest {
    @Test fun returnRetriesKeepTheOriginalDeliveryAndBusinessEvent() {
        val record = PendingRoundtripReply("rt", "outbound", "local", "anchor", "origin", "source", "destination",
            replyText = "结果", deliveryId = "sealed")
        val first = CrossDeviceHandoffCoordinator.buildReturnResultRequest(record, "peer")
        val retry = CrossDeviceHandoffCoordinator.buildReturnResultRequest(record.copy(returnAttempts = 2), "peer")
        assertEquals("raw_result", first.messageKind)
        assertEquals("completed", first.phase)
        for (phase in listOf("failed", "cancelled")) {
            val pending = record.copy(isFailureNotice = true, phase = phase)
            val restored = MacGatewayJson.decodeFromString<PendingRoundtripReply>(MacGatewayWireJson.encodeToString(pending))
            val outgoing = CrossDeviceHandoffCoordinator.buildReturnResultRequest(restored, "peer")
            assertEquals(phase, outgoing.phase)
            assertTrue("\"phase\":\"$phase\"" in MacGatewayWireJson.encodeToString(outgoing))
        }
        assertEquals("rt", first.taskId)
        assertEquals("sealed", first.deliveryId)
        assertEquals("return:sealed", first.eventId)
        assertEquals(first, retry)
        val legacy = CrossDeviceHandoffCoordinator.buildReturnResultRequest(record.copy(deliveryId = null), "peer")
        val legacyBody = MacGatewayWireJson.encodeToString(legacy)
        assertFalse("phase" in legacyBody)
        assertFalse("deliveryId" in legacyBody || "taskId" in legacyBody || "eventId" in legacyBody)
    }

    @Test fun negotiatedClientUsesStableCommandAndDisablesOnlyNewClaims() = runBlocking {
        val actions = CopyOnWriteArrayList<Pair<String, DeliveryCommand>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val row = CollabEnvelope("task", "event", CollabOrigin("owner", "chat", "anchor", "run", "ledger"),
            "peer", CollabAliases("request", "work", "call", "roundtrip", "run", "packet", "ledger"),
            revision = 3, resultVersion = 2, deliveryMode = "summary", deliveryId = "delivery",
            claimEpoch = 8, leaseUntilMs = 9_000_000_000L, claimRequestId = "stable")
        server.createContext("/v2/devices/capabilities") { exchange ->
            exchange.responseHeaders.add(COLLAB_HEADER, "other, $COLLAB_FEATURE")
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("[]".toByteArray()) }
        }
        server.createContext("/v2/cross-device/delivery/") { exchange ->
            val action = exchange.requestURI.path.substringAfterLast('/')
            val command = Json.decodeFromString<DeliveryCommand>(exchange.requestBody.bufferedReader().readText())
            actions += action to command
            val bytes = MacGatewayWireJson.encodeToString(row).toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "", "test", "http", GatewayEndpointRole.CLOUD)
            assertTrue(client.negotiateDelivery())
            val command = DeliveryCommand("task", 2, "delivery", 7, "stable")
            repeat(2) { assertEquals(row, client.transition(DeliveryAction.CLAIM, command)) }
            client.collabDeliveryEnabled = false
            assertFalse(client.negotiateDelivery())
            assertTrue(runCatching { client.transition(DeliveryAction.CLAIM, command) }.isFailure)
            for (action in DeliveryAction.entries.drop(1)) {
                val request = command.copy(claimEpoch = 8, answerRef = if (action == DeliveryAction.PREPARE) "candidate" else null)
                assertEquals(row, client.transition(action, request))
            }
            assertEquals(actions[0], actions[1])
            assertEquals(listOf("claim", "claim", "renew", "prepare", "commit", "project", "ack", "fail"), actions.map { it.first })
            assertEquals("candidate", actions.single { it.first == "prepare" }.second.answerRef)
        } finally {
            server.stop(0)
        }
    }

    @Test fun localOnlyLegacyDecisionCannotBeOverriddenByForegroundVerification() = runBlocking {
        val client = MacGatewayClient(listOf("127.0.0.1"), 1, "", "test", "http", GatewayEndpointRole.MAC)
        var requested = false
        val error = runCatching {
            client.decide("session", "tool", true, requiresLocalApproval = true, verifyForeground = { requested = true; true })
        }.exceptionOrNull()
        assertTrue(error is MacGatewayException.Forbidden && error.requiresLocalApproval)
        assertFalse(requested)
    }

    @Test fun racingOwnerClaimsAndStaleWritesRespectAuthorityResponses() = runBlocking {
        // The lease lives on amberd. Model its clock and conditional update on a loopback transport.
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val epoch = AtomicInteger(0)
        val now = AtomicInteger(10)
        val row = CollabEnvelope("task", "result", CollabOrigin("owner", "chat"), "executor",
            deliveryId = "delivery", messageKind = "raw_result", state = "claimed", leaseUntilMs = 20)
        server.createContext("/v2/cross-device/delivery/") { ex ->
            val request = Json.decodeFromString<DeliveryCommand>(ex.requestBody.bufferedReader().readText())
            val owner = ex.requestHeaders.getFirst("Authorization") == "Bearer owner"
            val grant = owner && when (ex.requestURI.path.substringAfterLast('/')) {
                "claim" -> request.claimEpoch == 0L && epoch.compareAndSet(0, 1)
                "commit" -> request.claimEpoch == epoch.get().toLong() && now.get() < 20
                else -> false
            }
            val body = if (grant) Json.encodeToString(row.copy(claimEpoch = 1, claimRequestId = request.claimRequestId))
                else """{"error":"stale_claim"}"""
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(if (grant) 200 else 409, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            fun client(actor: String) = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "", actor,
                "http", GatewayEndpointRole.CLOUD)
            val command = DeliveryCommand("task", 1, "delivery", 0)
            val claims = listOf("owner", "owner", "executor").mapIndexed { i, actor ->
                async(Dispatchers.IO) {
                    runCatching { client(actor).transition(DeliveryAction.CLAIM, command.copy(claimRequestId = "r$i")) }
                }
            }.awaitAll()
            val granted = claims.mapNotNull { it.getOrNull() }.single()
            assertEquals(2, claims.count { it.exceptionOrNull() is MacGatewayException.Conflict })
            assertTrue(claims.last().isFailure)
            val commit = command.copy(claimEpoch = granted.claimEpoch, claimRequestId = granted.claimRequestId, answerRef = "reply")
            suspend fun denied(actor: String, request: DeliveryCommand) = assertTrue(
                runCatching { client(actor).transition(DeliveryAction.COMMIT, request) }.exceptionOrNull() is MacGatewayException.Conflict
            )
            denied("executor", commit)
            denied("owner", commit.copy(claimEpoch = 0))
            now.set(20)
            denied("owner", commit)
        } finally {
            server.stop(0)
        }
    }

    @Test fun capabilitiesBindEachModeToTheActualParticipant() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/devices/capabilities") { exchange ->
            val content = """[{"deviceId":"old"},{"deviceId":"summary","features":["collab_delivery_v1","summary"]},
                {"deviceId":"quiet","features":["collab_delivery_v1","collab_center_v1"]}]""".toByteArray()
            exchange.responseHeaders.add(COLLAB_HEADER, exchange.requestHeaders.getFirst(COLLAB_HEADER))
            exchange.sendResponseHeaders(200, content.size.toLong())
            exchange.responseBody.use { it.write(content) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "", "test", "http", GatewayEndpointRole.CLOUD)
            assertTrue(client.negotiateDelivery())
            assertEquals("raw", client.deliveryMode("old", "summary"))
            assertEquals("raw", client.deliveryMode("missing", "silent"))
            assertEquals("summary", client.deliveryMode("summary", "summary"))
            assertEquals("raw", client.deliveryMode("summary", "silent"))
            assertEquals("silent", client.deliveryMode("quiet", "silent"))
            assertEquals("raw", client.deliveryMode("quiet", "summary"))
        } finally {
            server.stop(0)
        }
    }

    @Test fun onlyCloudAdvertisesFullFeaturesAtPairStatusAndCapabilityRegistration() = runBlocking {
        val seen = CopyOnWriteArrayList<Pair<String, String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            seen += "${exchange.requestMethod} $path" to exchange.requestHeaders.getFirst(COLLAB_HEADER)
            val response = when (path) {
                "/v1/pair" -> """{"deviceId":"phone","token":"test","gatewayId":"g","gatewayName":"Cloud"}"""
                "/v1/status" -> """{"gateway":{"id":"g","name":"Cloud"},"device":{"id":"phone","name":"Android",
                    "pushRegistered":false,"features":["summary"]},"serverTime":1,"sessions":[]}"""
                else -> """{"deviceId":"phone","features":["summary"]}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            fun client(role: GatewayEndpointRole, token: String?) =
                MacGatewayClient(listOf("127.0.0.1"), server.address.port, "", token, "http", role)
            val paired = client(GatewayEndpointRole.CLOUD, null).pair("fixture", "Android")
            val cloud = client(GatewayEndpointRole.CLOUD, paired.token)
            assertEquals("phone", cloud.status().device.id)
            assertEquals(listOf("summary"), cloud.putDeviceCapabilities(DeviceCapabilitiesRequest()).features)
            cloud.collabDeliveryEnabled = false
            cloud.status()
            client(GatewayEndpointRole.MAC, "test").status()
            val header = "collab_delivery_v1,summary,collab_center_v1"
            assertEquals(listOf("POST /v1/pair" to header, "GET /v1/status" to header,
                "PUT /v2/devices/self/capabilities" to header, "GET /v1/status" to null, "GET /v1/status" to null), seen)
        } finally {
            server.stop(0)
        }
    }
}
