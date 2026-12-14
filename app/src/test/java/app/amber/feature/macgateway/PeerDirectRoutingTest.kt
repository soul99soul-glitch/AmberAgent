package app.amber.feature.macgateway

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerDirectRoutingTest {

    private class InMemoryTransportPair(
        clientCert: X509Certificate,
        serverCert: X509Certificate,
        private val dropOnServerReceive: AtomicBoolean = AtomicBoolean(false),
    ) {
        private val c2s = Channel<PeerDirectTransport.RawMessage>(Channel.UNLIMITED)
        private val s2c = Channel<PeerDirectTransport.RawMessage>(Channel.UNLIMITED)
        val clientClosed = AtomicBoolean(false)
        val serverClosed = AtomicBoolean(false)

        val client: PeerDirectTransport = object : PeerDirectTransport {
            override val isClient: Boolean = true
            override val peerCertificate: X509Certificate = serverCert
            override suspend fun sendText(utf8: ByteArray) {
                if (clientClosed.get()) throw java.io.IOException("closed")
                c2s.send(PeerDirectTransport.RawMessage.Text(utf8))
            }
            override suspend fun sendBinary(bytes: ByteArray) {
                if (clientClosed.get()) throw java.io.IOException("closed")
                c2s.send(PeerDirectTransport.RawMessage.Binary(bytes))
            }
            override suspend fun receive(): PeerDirectTransport.RawMessage? =
                s2c.receiveCatching().getOrNull()
            override suspend fun close(code: Int, reason: String) {
                if (clientClosed.compareAndSet(false, true)) {
                    c2s.close()
                    s2c.close()
                }
            }
        }

        val server: PeerDirectTransport = object : PeerDirectTransport {
            override val isClient: Boolean = false
            override val peerCertificate: X509Certificate = clientCert
            override suspend fun sendText(utf8: ByteArray) {
                if (serverClosed.get()) throw java.io.IOException("closed")
                s2c.send(PeerDirectTransport.RawMessage.Text(utf8))
            }
            override suspend fun sendBinary(bytes: ByteArray) {
                if (serverClosed.get()) throw java.io.IOException("closed")
                s2c.send(PeerDirectTransport.RawMessage.Binary(bytes))
            }
            override suspend fun receive(): PeerDirectTransport.RawMessage? {
                val msg = c2s.receiveCatching().getOrNull() ?: return null
                if (dropOnServerReceive.get()) {
                    close(1006, "injected_drop")
                    return null
                }
                return msg
            }
            override suspend fun close(code: Int, reason: String) {
                if (serverClosed.compareAndSet(false, true)) {
                    c2s.close()
                    s2c.close()
                }
            }
        }
    }

    @Test
    fun `offline loopback tls13 hotspot gateway reverse dial supports bidirectional rpc with zero cloud`() = runBlocking {
        val fakeClock = AtomicLong(1_800_000_000_000L)
        val idProvider = InMemoryPeerDirectIdentityProvider(nowMs = { fakeClock.get() })
        val domainIos = PeerDirectDomainKey("cloud-1:fp", "phone-a")
        val domainAndroid = PeerDirectDomainKey("cloud-1:fp", "phone-b")
        val idIos = idProvider.getOrCreateIdentity(domainIos)
        val idAndroid = idProvider.getOrCreateIdentity(domainAndroid)

        val trustIos = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(
                domainIos,
                TrustedPeerRecord(
                    deviceId = "phone-b",
                    spkiSha256 = idAndroid.spkiSha256,
                    name = "Xiaomi",
                    platform = "android",
                    tools = listOf(DeviceToolContract.TOOL_DEVICE_STATUS),
                    consent = mapOf(DeviceToolContract.CONSENT_DEVICE_STATUS to true),
                ),
            )
        }
        val trustAndroid = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(
                domainAndroid,
                TrustedPeerRecord(
                    deviceId = "phone-a",
                    spkiSha256 = idIos.spkiSha256,
                    name = "iPhone",
                    platform = "android",
                    tools = listOf(DeviceToolContract.TOOL_DEVICE_STATUS),
                    consent = mapOf(DeviceToolContract.CONSENT_DEVICE_STATUS to true),
                ),
            )
        }

        val tempDirIos = Files.createTempDirectory("peer-ios").toFile()
        val tempDirAndroid = Files.createTempDirectory("peer-android").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val iosConsent = DeviceToolConsentState(enabled = true, deviceStatus = true)
            val androidConsent = DeviceToolConsentState(enabled = true, deviceStatus = true)
            val iosExecCount = AtomicInteger(0)
            val androidExecCount = AtomicInteger(0)

            val iosRouter = createRouter(
                scope = scope,
                idProvider = idProvider,
                trustStore = trustIos,
                baseDir = tempDirIos,
                consent = { iosConsent },
                name = "iPhone",
                nowMs = { fakeClock.get() },
                executor = {
                    iosExecCount.incrementAndGet()
                    ExecutedToolWithArtifact(
                        DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_OK,
                            result = buildJsonObject { put("from", "iphone") },
                            durationMs = 5L,
                        ),
                    )
                },
            )
            val androidRouter = createRouter(
                scope = scope,
                idProvider = idProvider,
                trustStore = trustAndroid,
                baseDir = tempDirAndroid,
                consent = { androidConsent },
                name = "Xiaomi",
                nowMs = { fakeClock.get() },
                executor = {
                    androidExecCount.incrementAndGet()
                    ExecutedToolWithArtifact(
                        DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_OK,
                            result = buildJsonObject { put("from", "xiaomi") },
                            durationMs = 5L,
                        ),
                    )
                },
            )

            // Real TLS 1.3 mTLS server socket simulating iPhone hotspot gateway (no Cloud, no mDNS!)
            val iosSslCtx = PeerDirectTlsFactory.createMutualTls13Context(idIos, domainIos, trustIos, nowMs = { fakeClock.get() })
            val server = SocketPeerDirectWebSocketTransport.createServerSocket(iosSslCtx, port = 0)
            val port = server.localPort

            iosRouter.bindDomain(domainIos, 1L)
            androidRouter.bindDomain(domainAndroid, 1L)

            val acceptJob = scope.launch(Dispatchers.IO) {
                val raw = server.accept() as javax.net.ssl.SSLSocket
                val transport = SocketPeerDirectWebSocketTransport.acceptTls13(raw, handshakeTimeoutMs = 3_000)
                iosRouter.attachTransport(transport, handshakeTimeoutMs = 3_000L)
            }

            // Android dials iPhone hotspot gateway directly
            val androidSslCtx = PeerDirectTlsFactory.createMutualTls13Context(idAndroid, domainAndroid, trustAndroid, nowMs = { fakeClock.get() })
            val clientTransport = SocketPeerDirectWebSocketTransport.dialTls13(
                host = "127.0.0.1",
                port = port,
                sslContext = androidSslCtx,
                connectTimeoutMs = 3_000,
            )
            androidRouter.attachTransport(clientTransport, handshakeTimeoutMs = 3_000L)
            acceptJob.join()
            server.close()

            assertTrue(androidRouter.isPeerConnected("phone-a"))
            assertTrue(iosRouter.isPeerConnected("phone-b"))

            // Direction 1: iPhone (server/hotspot host) sends RPC to Android (dialer) over the SAME connection!
            val resOnAndroid = iosRouter.routeDeviceCall(
                targetDeviceId = "phone-b",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS),
            )
            assertTrue(resOnAndroid.viaDirect)
            assertEquals(CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED, resOnAndroid.response.status)
            assertEquals(1, androidExecCount.get())

            // Direction 2: Android (dialer) sends RPC to iPhone over the SAME connection!
            val resOnIos = androidRouter.routeDeviceCall(
                targetDeviceId = "phone-a",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS),
            )
            assertTrue(resOnIos.viaDirect)
            assertEquals(CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED, resOnIos.response.status)
            assertEquals(1, iosExecCount.get())

            val pending = iosRouter.routeDeviceCall(
                targetDeviceId = "phone-b",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS, waitSeconds = 0),
            )
            assertEquals("pending", pending.response.status)
            val terminal = requireNotNull(pending.pendingResult).await()
            assertEquals(pending.invocationId, terminal.response.callId)
            assertEquals("completed", terminal.response.status)
            assertEquals(2, androidExecCount.get())
            assertFalse(iosRouter.isExpectingScreenshot("phone-b", pending.invocationId))

            // Unified projection marks peerDirectConnected=true without fabricating cloud live=true!
            val projected = androidRouter.projectDevices(emptyList())
            val iosSnap = projected.first { it.deviceId == "phone-a" }
            assertTrue(iosSnap.peerDirectConnected)
            assertFalse(iosSnap.live)
            assertEquals("直连", iosSnap.displayPresenceLabel)
        } finally {
            scope.cancel()
            tempDirIos.deleteRecursively()
            tempDirAndroid.deleteRecursively()
        }
    }

    @Test
    fun `wrong pin, replayed nonce, and swapped from-to are rejected with zero tool execution`() = runBlocking {
        val now = 1_800_000_000_000L
        val idProvider = InMemoryPeerDirectIdentityProvider(nowMs = { now })
        val domainA = PeerDirectDomainKey("cloud-1:fp", "phone-a")
        val domainB = PeerDirectDomainKey("cloud-1:fp", "phone-b")
        val domainRogue = PeerDirectDomainKey("cloud-1:fp", "rogue")
        val idA = idProvider.getOrCreateIdentity(domainA)
        val idB = idProvider.getOrCreateIdentity(domainB)
        val idRogue = idProvider.getOrCreateIdentity(domainRogue)

        val trustB = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainB, TrustedPeerRecord("phone-a", idA.spkiSha256, "iPhone", "ios"))
        }

        // 1. Rogue cert rejected at TLS 1.3 handshake
        val serverCtx = PeerDirectTlsFactory.createMutualTls13Context(idB, domainB, trustB, nowMs = { now })
        val rogueTrust = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainRogue, TrustedPeerRecord("phone-b", idB.spkiSha256, "Xiaomi", "android"))
        }
        val rogueCtx = PeerDirectTlsFactory.createMutualTls13Context(idRogue, domainRogue, rogueTrust, nowMs = { now })
        val server = SocketPeerDirectWebSocketTransport.createServerSocket(serverCtx, port = 0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val serverJob = scope.launch(Dispatchers.IO) {
                runCatching {
                    val s = server.accept() as javax.net.ssl.SSLSocket
                    SocketPeerDirectWebSocketTransport.acceptTls13(s, 1_500)
                }
            }
            val dialResult = runCatching {
                SocketPeerDirectWebSocketTransport.dialTls13("127.0.0.1", server.localPort, rogueCtx, connectTimeoutMs = 1_500)
            }
            assertTrue("Rogue pin must fail TLS handshake", dialResult.isFailure)
            serverJob.join()
        } finally {
            server.close()
        }

        // 2. Nonce replay rejected within 10 minutes
        val nonceCache = PeerDirectNonceCache(nowMs = { now })
        val nonce = PeerDirectCrypto.generateNonceBase64()
        assertTrue(nonceCache.checkAndConsume("phone-a", nonce))
        assertFalse(nonceCache.checkAndConsume("phone-a", nonce))

        // 3. Swapped from/to in hello fails handshake with zero execution
        val executedCount = AtomicInteger(0)
        val pair = InMemoryTransportPair(idA.certificate, idB.certificate)
        val sessionB = PeerDirectSession(
            domain = domainB,
            identity = idB,
            trustStore = trustB,
            nonceCache = PeerDirectNonceCache(nowMs = { now }),
            transport = pair.server,
            localHelloProvider = {
                PeerDirectLocalHelloConfig("phone-b", "Xiaomi", "android", listOf("rpc", "transfer"), emptyList(), emptyMap())
            },
            callbacks = object : PeerDirectSessionCallbacks {
                override suspend fun onRpcRequest(session: PeerDirectSession, frame: PeerDirectWire.RpcRequest) {
                    executedCount.incrementAndGet()
                }
            },
            scope = scope,
            nowMs = { now },
        )
        val startJob = scope.launch {
            runCatching { sessionB.startAndAwaitReady(800L) }
        }
        // Send hello with swapped from="phone-b", to="phone-a"
        val badHello = PeerDirectWire.encodeTextFrame(
            PeerDirectWire.Hello(
                from = "phone-b",
                to = "phone-a",
                nonce = PeerDirectCrypto.generateNonceBase64(),
                platform = "ios",
                name = "iPhone",
                features = listOf("rpc", "transfer"),
                tools = emptyList(),
                consent = emptyMap(),
            ),
        )
        pair.client.sendText(badHello)
        startJob.join()
        assertEquals(PeerDirectSessionState.CLOSED, sessionB.state.value)
        assertEquals(0, executedCount.get())

        // 4. Mismatched platform in hello against trusted pairing record MUST fail with zero execution
        val pairPlatform = InMemoryTransportPair(idA.certificate, idB.certificate)
        val sessionPlatform = PeerDirectSession(
            domain = domainB,
            identity = idB,
            trustStore = trustB,
            nonceCache = PeerDirectNonceCache(nowMs = { now }),
            transport = pairPlatform.server,
            localHelloProvider = {
                PeerDirectLocalHelloConfig("phone-b", "Xiaomi", "android", listOf("rpc", "transfer"), emptyList(), emptyMap())
            },
            callbacks = object : PeerDirectSessionCallbacks {
                override suspend fun onRpcRequest(session: PeerDirectSession, frame: PeerDirectWire.RpcRequest) {
                    executedCount.incrementAndGet()
                }
            },
            scope = scope,
            nowMs = { now },
        )
        val platformJob = scope.launch { runCatching { sessionPlatform.startAndAwaitReady(800L) } }
        val wrongPlatformHello = PeerDirectWire.encodeTextFrame(
            PeerDirectWire.Hello(
                from = "phone-a",
                to = "phone-b",
                nonce = PeerDirectCrypto.generateNonceBase64(),
                platform = "android", // trustB pins phone-a as "ios"
                name = "iPhone",
                features = listOf("rpc", "transfer"),
                tools = emptyList(),
                consent = emptyMap(),
            ),
        )
        pairPlatform.client.sendText(wrongPlatformHello)
        platformJob.join()
        assertEquals(PeerDirectSessionState.CLOSED, sessionPlatform.state.value)
        assertEquals(0, executedCount.get())
        scope.cancel()
    }

    @Test
    fun `dedup arbiter enforces side-effect count 1 across direct+cloud race, restart UNKNOWN, and conflict rejection`() = runBlocking {
        val fakeClock = AtomicLong(1_800_000_000_000L)
        val ledgerDir = Files.createTempDirectory("arbiter-test").toFile()
        val ledgerFile = File(ledgerDir, "ledger.json")
        val cacheDir = File(ledgerDir, "cache")
        val consent = DeviceToolConsentState(enabled = true, deviceStatus = true, virtualScreen = true)
        val sideEffectCount = AtomicInteger(0)

        try {
            val gate = CompletableDeferred<Unit>()
            val arbiter = PeerDirectInvocationArbiter(
                storageFile = ledgerFile,
                artifactCacheDir = cacheDir,
                consentProvider = { consent },
                nowMs = { fakeClock.get() },
            )

            val invId = "11111111-1111-4111-8111-111111111111"
            val deadline = fakeClock.get() + 30_000L
            val argsOrder1 = buildJsonObject { put("b", 2); put("a", 1) }
            val argsOrder2 = buildJsonObject { put("a", 1); put("b", 2) }

            // Direct and Cloud arrive concurrently with identical K (different JSON key order!)
            val directDeferred = async {
                arbiter.executeOrJoin(
                    request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                        domainKey = "dom1",
                        localDeviceId = "xiaomi",
                        requesterDeviceId = "iphone",
                        invocationId = invId,
                        callId = invId,
                        tool = DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
                        rawArgs = argsOrder1,
                        deadlineAt = deadline,
                        viaDirect = true,
                    ),
                ) {
                    sideEffectCount.incrementAndGet()
                    gate.await()
                    ExecutedToolWithArtifact(
                        result = DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_OK,
                            result = buildJsonObject { put("runId", "remote-vd-1"); put("ok", true) },
                            durationMs = 15L,
                        ),
                        screenshotBytes = byteArrayOf(1, 2, 3, 4),
                        runId = "remote-vd-1",
                    )
                }
            }

            delay(40L)
            val cloudDeferred = async {
                arbiter.executeOrJoin(
                    request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                        domainKey = "dom1",
                        localDeviceId = "xiaomi",
                        requesterDeviceId = "iphone",
                        invocationId = invId,
                        callId = "cloud-call-99",
                        tool = DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
                        rawArgs = argsOrder2,
                        deadlineAt = deadline,
                        viaDirect = false,
                    ),
                ) {
                    sideEffectCount.incrementAndGet()
                    error("Duplicate K must NOT execute!")
                }
            }

            delay(40L)
            gate.complete(Unit)
            val directRes = directDeferred.await()
            val cloudRes = cloudDeferred.await()

            assertEquals(1, sideEffectCount.get())
            assertEquals(DeviceToolContract.STATUS_OK, directRes.result.status)
            assertEquals(DeviceToolContract.STATUS_OK, cloudRes.result.status)

            // Conflicting args for same K MUST return invocation_conflict with zero re-execution
            val conflictRes = arbiter.executeOrJoin(
                request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                    domainKey = "dom1",
                    localDeviceId = "xiaomi",
                    requesterDeviceId = "iphone",
                    invocationId = invId,
                    callId = "cloud-call-100",
                    tool = DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
                    rawArgs = buildJsonObject { put("a", 999) },
                    deadlineAt = deadline,
                    viaDirect = false,
                ),
            ) {
                sideEffectCount.incrementAndGet()
                error("Conflict must NOT execute")
            }
            assertEquals(DeviceToolContract.STATUS_ERROR, conflictRes.result.status)
            assertEquals("invocation_conflict", (conflictRes.result.result as JsonObject)["error"]?.let { (it as JsonPrimitive).content })
            assertEquals(1, sideEffectCount.get())

            // Missing requesterDeviceId when invocationId is present MUST be rejected
            val missingReq = arbiter.executeOrJoin(
                request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                    domainKey = "dom1",
                    localDeviceId = "xiaomi",
                    requesterDeviceId = null,
                    invocationId = "22222222-2222-4222-8222-222222222222",
                    callId = "c2",
                    tool = DeviceToolContract.TOOL_DEVICE_STATUS,
                    rawArgs = JsonObject(emptyMap()),
                    deadlineAt = deadline,
                    viaDirect = false,
                ),
            ) {
                sideEffectCount.incrementAndGet()
                error("Missing requester must NOT execute")
            }
            assertEquals(DeviceToolContract.STATUS_ERROR, missingReq.result.status)
            assertEquals(1, sideEffectCount.get())

            // Simulate process restart while a RUNNING record is on disk -> becomes UNKNOWN, never re-executes!
            val invCrash = "33333333-3333-4333-8333-333333333333"
            val crashGate = CompletableDeferred<Unit>()
            val crashJob = launch {
                arbiter.executeOrJoin(
                    request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                        domainKey = "dom1",
                        localDeviceId = "xiaomi",
                        requesterDeviceId = "iphone",
                        invocationId = invCrash,
                        callId = invCrash,
                        tool = DeviceToolContract.TOOL_DEVICE_STATUS,
                        rawArgs = JsonObject(emptyMap()),
                        deadlineAt = deadline,
                        viaDirect = true,
                    ),
                ) {
                    crashGate.await()
                    ExecutedToolWithArtifact(DeviceCallResultRequest(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()), 1L))
                }
            }
            delay(40L)
            // Create a brand new arbiter reading the same persisted ledger file (simulates crash/restart while RUNNING)
            val restartedArbiter = PeerDirectInvocationArbiter(
                storageFile = ledgerFile,
                artifactCacheDir = cacheDir,
                consentProvider = { consent },
                nowMs = { fakeClock.get() },
            )
            val afterRestart = restartedArbiter.executeOrJoin(
                request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                    domainKey = "dom1",
                    localDeviceId = "xiaomi",
                    requesterDeviceId = "iphone",
                    invocationId = invCrash,
                    callId = "cloud-after-crash",
                    tool = DeviceToolContract.TOOL_DEVICE_STATUS,
                    rawArgs = JsonObject(emptyMap()),
                    deadlineAt = deadline,
                    viaDirect = false,
                ),
            ) {
                error("UNKNOWN invocation must NEVER re-execute!")
            }
            assertEquals(DeviceToolContract.STATUS_ERROR, afterRestart.result.status)
            assertEquals("invocation_unknown", (afterRestart.result.result as JsonObject)["error"]?.let { (it as JsonPrimitive).content })

            // Advance past D (still inside D + 600_000ms retention): TERMINAL replays, UNKNOWN stays unknown, UNSEEN expires!
            fakeClock.set(deadline + 1_000L)
            val lateTerminalReplay = arbiter.executeOrJoin(
                request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                    domainKey = "dom1",
                    localDeviceId = "xiaomi",
                    requesterDeviceId = "iphone",
                    invocationId = invId,
                    callId = "late-replay",
                    tool = DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
                    rawArgs = argsOrder2,
                    deadlineAt = deadline,
                    viaDirect = false,
                ),
            ) { error("Late TERMINAL replay must NOT re-execute") }
            assertEquals(DeviceToolContract.STATUS_OK, lateTerminalReplay.result.status)

            val lateUnknown = restartedArbiter.executeOrJoin(
                request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                    domainKey = "dom1",
                    localDeviceId = "xiaomi",
                    requesterDeviceId = "iphone",
                    invocationId = invCrash,
                    callId = "late-unknown",
                    tool = DeviceToolContract.TOOL_DEVICE_STATUS,
                    rawArgs = JsonObject(emptyMap()),
                    deadlineAt = deadline,
                    viaDirect = false,
                ),
            ) { error("Late UNKNOWN must NOT re-execute") }
            assertEquals("invocation_unknown", (lateUnknown.result.result as JsonObject)["error"]?.let { (it as JsonPrimitive).content })

            val unseenExpired = arbiter.executeOrJoin(
                request = PeerDirectInvocationArbiter.InboundExecutionRequest(
                    domainKey = "dom1",
                    localDeviceId = "xiaomi",
                    requesterDeviceId = "iphone",
                    invocationId = "44444444-4444-4444-8444-444444444444",
                    callId = "unseen-expired",
                    tool = DeviceToolContract.TOOL_DEVICE_STATUS,
                    rawArgs = JsonObject(emptyMap()),
                    deadlineAt = deadline,
                    viaDirect = false,
                ),
            ) { error("Expired unseen call must NOT execute") }
            assertEquals("call_expired", (unseenExpired.result.result as JsonObject)["error"]?.let { (it as JsonPrimitive).content })
            crashJob.cancel()
        } finally {
            ledgerDir.deleteRecursively()
        }
    }

    @Test
    fun `routing falls back to normal cloud on zero-send, single redelivery after write, and never bypasses explicit denial`() = runBlocking {
        val fakeClock = AtomicLong(1_800_000_000_000L)
        val idProvider = InMemoryPeerDirectIdentityProvider(nowMs = { fakeClock.get() })
        val domainA = PeerDirectDomainKey("cloud-1:fp", "phone-a")
        val domainB = PeerDirectDomainKey("cloud-1:fp", "phone-b")
        val idA = idProvider.getOrCreateIdentity(domainA)
        val idB = idProvider.getOrCreateIdentity(domainB)

        val trustA = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainA, TrustedPeerRecord("phone-b", idB.spkiSha256, "Xiaomi", "android"))
        }
        val trustB = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainB, TrustedPeerRecord("phone-a", idA.spkiSha256, "iPhone", "android"))
        }

        val dirA = Files.createTempDirectory("route-a").toFile()
        val dirB = Files.createTempDirectory("route-b").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Case 1: Zero-send fallback when no peer session connects within budget -> calls cloudInitialCall (NOT redelivery)
            val routerNoPeer = createRouter(
                scope = scope,
                idProvider = idProvider,
                trustStore = trustA,
                baseDir = dirA,
                consent = { DeviceToolConsentState(enabled = true, deviceStatus = true) },
                name = "iPhone",
                nowMs = { fakeClock.get() },
                localNetworkPermission = { false }, // denied permission -> immediate cloud initial fallback
            )
            routerNoPeer.bindDomain(domainA, 1L)
            var initialCalls = 0
            var redeliveryCalls = 0
            val zeroSend = routerNoPeer.routeDeviceCall(
                targetDeviceId = "phone-b",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS),
                cloudInitialCall = {
                    initialCalls++
                    DeviceCallStatusResponse("cloud-1", CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED, buildJsonObject { put("via", "cloud") })
                },
                cloudRedeliveryCall = {
                    redeliveryCalls++
                    error("Must not redeliver on confirmed zero-send")
                },
            )
            assertEquals(1, initialCalls)
            assertEquals(0, redeliveryCalls)
            assertFalse(zeroSend.viaDirect)

            // Case 2: Post-write disconnect triggers single Cloud redelivery with exact invocationId & deadlineAt
            val dropServer = AtomicBoolean(false)
            val pair = InMemoryTransportPair(idA.certificate, idB.certificate, dropOnServerReceive = dropServer)
            val routerA = createRouter(
                scope = scope,
                idProvider = idProvider,
                trustStore = trustA,
                baseDir = dirA,
                consent = { DeviceToolConsentState(enabled = true, deviceStatus = true) },
                name = "iPhone",
                nowMs = { fakeClock.get() },
            )
            val routerB = createRouter(
                scope = scope,
                idProvider = idProvider,
                trustStore = trustB,
                baseDir = dirB,
                consent = { DeviceToolConsentState(enabled = true, deviceStatus = true) },
                name = "Xiaomi",
                nowMs = { fakeClock.get() },
                executor = {
                    ExecutedToolWithArtifact(
                        DeviceCallResultRequest(DeviceToolContract.STATUS_DENIED, buildJsonObject { put("error", "consent_denied") }, 1L),
                    )
                },
            )
            routerA.bindDomain(domainA, 1L)
            routerB.bindDomain(domainB, 1L)
            val jB = scope.launch { routerB.attachTransport(pair.server, 2_000L) }
            routerA.attachTransport(pair.client, 2_000L)
            jB.join()

            // First verify explicit denial on direct terminates WITHOUT falling back to Cloud!
            var fallbackAfterDenial = 0
            val deniedResult = routerA.routeDeviceCall(
                targetDeviceId = "phone-b",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS),
                cloudRedeliveryCall = {
                    fallbackAfterDenial++
                    DeviceCallStatusResponse("c", CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)
                },
            )
            assertTrue(deniedResult.viaDirect)
            assertEquals(CrossDeviceUnifiedContract.CALL_STATUS_FAILED, deniedResult.response.status)
            assertEquals("device_denied", deniedResult.response.error?.code)
            assertEquals(0, fallbackAfterDenial)

            // Now inject mid-write drop -> single Cloud redelivery carrying same invocationId
            dropServer.set(true)
            var capturedRedelivery: DeviceCallRedeliveryRequest? = null
            val redelivered = routerA.routeDeviceCall(
                targetDeviceId = "phone-b",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS),
                cloudRedeliveryCall = { req ->
                    capturedRedelivery = req
                    DeviceCallStatusResponse("cloud-re-1", CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED, buildJsonObject { put("re", true) })
                },
            )
            assertNotNull(capturedRedelivery)
            assertEquals(redelivered.invocationId, capturedRedelivery?.invocationId)
            assertEquals(CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED, redelivered.response.status)
            assertTrue(redelivered.redeliveredToCloud)

            // Case 3: Old Cloud gateway rejecting redelivery (404/400) after direct socket write preserves I and returns invocation_unknown
            val pair2 = InMemoryTransportPair(idA.certificate, idB.certificate, dropOnServerReceive = AtomicBoolean(true))
            val jB2 = scope.launch { runCatching { routerB.attachTransport(pair2.server, 2_000L) } }
            val jA2 = scope.launch { runCatching { routerA.attachTransport(pair2.client, 2_000L) } }
            jA2.join()
            jB2.join()
            // Re-establish clean link then drop after write to simulate old cloud rejecting redelivery
            val dropAfterReady = AtomicBoolean(false)
            val pair3 = InMemoryTransportPair(idA.certificate, idB.certificate, dropOnServerReceive = dropAfterReady)
            val jB3 = scope.launch { routerB.attachTransport(pair3.server, 2_000L) }
            routerA.attachTransport(pair3.client, 2_000L)
            jB3.join()
            dropAfterReady.set(true)
            val oldCloudRejected = routerA.routeDeviceCall(
                targetDeviceId = "phone-b",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS),
                cloudRedeliveryCall = { throw MacGatewayException.NotFound("legacy_gateway_rejects_redelivery") },
            )
            assertEquals(CrossDeviceUnifiedContract.CALL_STATUS_FAILED, oldCloudRejected.response.status)
            assertEquals("invocation_unknown", oldCloudRejected.response.error?.code)
            assertEquals(oldCloudRejected.invocationId, oldCloudRejected.response.callId)
        } finally {
            scope.cancel()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun `streaming file transfer verifies 3-byte abc, 8MiB+1 boundary, idempotent re-init, conflict, and bad checksum cleanup`() = runBlocking {
        val now = 1_800_000_000_000L
        val idProvider = InMemoryPeerDirectIdentityProvider(nowMs = { now })
        val domainA = PeerDirectDomainKey("cloud-1:fp", "phone-a")
        val domainB = PeerDirectDomainKey("cloud-1:fp", "phone-b")
        val idA = idProvider.getOrCreateIdentity(domainA)
        val idB = idProvider.getOrCreateIdentity(domainB)
        val trustA = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainA, TrustedPeerRecord("phone-b", idB.spkiSha256, "Xiaomi", "android"))
        }
        val trustB = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainB, TrustedPeerRecord("phone-a", idA.spkiSha256, "iPhone", "ios"))
        }
        val dirA = Files.createTempDirectory("xfer-a").toFile()
        val dirB = Files.createTempDirectory("xfer-b").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val committedList = mutableListOf<PeerDirectTransferManager.CommittedInboundTransfer>()
            val transferA = PeerDirectTransferManager(dirA, nowMs = { now })
            var transferB = PeerDirectTransferManager(
                baseDir = dirB,
                nowMs = { now },
                onTransferCommitted = { committedList += it },
            )
            val pair = InMemoryTransportPair(idA.certificate, idB.certificate)
            lateinit var sessA: PeerDirectSession
            lateinit var sessB: PeerDirectSession

            sessA = PeerDirectSession(
                domain = domainA,
                identity = idA,
                trustStore = trustA,
                nonceCache = PeerDirectNonceCache(nowMs = { now }),
                transport = pair.client,
                localHelloProvider = { PeerDirectLocalHelloConfig("phone-a", "iPhone", "ios", listOf("rpc", "transfer"), emptyList(), emptyMap()) },
                callbacks = object : PeerDirectSessionCallbacks {
                    override suspend fun onTransferAck(session: PeerDirectSession, frame: PeerDirectWire.TransferAck) = transferA.onTransferAck(session, frame)
                    override suspend fun onTransferCancel(session: PeerDirectSession, frame: PeerDirectWire.TransferCancel) = transferA.onTransferCancel(session, frame)
                },
                scope = scope,
                nowMs = { now },
            )
            sessB = PeerDirectSession(
                domain = domainB,
                identity = idB,
                trustStore = trustB,
                nonceCache = PeerDirectNonceCache(nowMs = { now }),
                transport = pair.server,
                localHelloProvider = { PeerDirectLocalHelloConfig("phone-b", "Xiaomi", "android", listOf("rpc", "transfer"), emptyList(), emptyMap()) },
                callbacks = object : PeerDirectSessionCallbacks {
                    override suspend fun onTransferInit(session: PeerDirectSession, frame: PeerDirectWire.TransferInit) = transferB.onTransferInit(session, frame)
                    override suspend fun onTransferCommit(session: PeerDirectSession, frame: PeerDirectWire.TransferCommit) = transferB.onTransferCommit(session, frame)
                    override suspend fun onTransferCancel(session: PeerDirectSession, frame: PeerDirectWire.TransferCancel) = transferB.onTransferCancel(session, frame)
                    override suspend fun onBinaryFrame(session: PeerDirectSession, frame: PeerDirectWire.BinaryFrame) = transferB.onTransferChunk(session, frame)
                },
                scope = scope,
                nowMs = { now },
            )

            val jB = scope.launch { sessB.startAndAwaitReady(2_000L) }
            sessA.startAndAwaitReady(2_000L)
            jB.join()

            // 1. 3-byte "abc" file matches §7 vector SHA-256
            val abcBytes = "abc".toByteArray(Charsets.US_ASCII)
            val tid1 = "00112233-4455-4677-8899-aabbccddeeff"
            val out1 = transferA.sendStream(
                session = sessA,
                kind = "file",
                filename = "abc.txt",
                mimeType = "text/plain",
                sizeBytes = 3L,
                streamProvider = { ByteArrayInputStream(abcBytes) },
                transferId = tid1,
            )
            assertTrue(out1 is PeerDirectTransferManager.OutboundOutcome.Committed)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", (out1 as PeerDirectTransferManager.OutboundOutcome.Committed).sha256)
            assertEquals(1, committedList.size)
            assertEquals("abc", committedList.single().localFile.readText(Charsets.US_ASCII))

            // Recreate the receiver before retrying an init whose commit receipt may have been lost.
            transferB = PeerDirectTransferManager(dirB, nowMs = { now }, onTransferCommitted = { committedList += it })
            val receipt = transferB.recentFiles(domainB.storageKey).single()
            assertEquals("abc", transferB.localInboxFile(receipt.inboxId, domainB.storageKey)?.readText())
            assertNull(transferB.localInboxFile(receipt.inboxId, domainA.storageKey))
            // 2. Duplicate init with same transferId & metadata returns committed with ZERO duplicate registration
            val outDup = transferA.sendStream(
                session = sessA,
                kind = "file",
                filename = "abc.txt",
                mimeType = "text/plain",
                sizeBytes = 3L,
                streamProvider = { ByteArrayInputStream(abcBytes) },
                transferId = tid1,
            )
            assertTrue(outDup is PeerDirectTransferManager.OutboundOutcome.Committed)
            assertEquals(1, committedList.size)

            // 3. Duplicate transferId with different content returns conflict!
            val outConflict = transferA.sendStream(
                session = sessA,
                kind = "file",
                filename = "abc.txt",
                mimeType = "text/plain",
                sizeBytes = 4L,
                streamProvider = { ByteArrayInputStream("abcd".toByteArray(Charsets.US_ASCII)) },
                transferId = tid1,
            )
            assertTrue(outConflict is PeerDirectTransferManager.OutboundOutcome.FailedBeforeCommit)
            assertEquals("conflict", (outConflict as PeerDirectTransferManager.OutboundOutcome.FailedBeforeCommit).code)

            // 4. 8 MiB + 1 byte streaming transfer succeeds over Peer Direct without buffering entire file in JSON!
            val over8MiB = RelayContract.MAX_DECODED_BYTES.toLong() + 1L
            val syntheticProvider: () -> InputStream = { SyntheticByteInputStream(over8MiB, 0x5A) }
            val outLarge = transferA.sendStream(
                session = sessA,
                kind = "file",
                filename = "large.bin",
                mimeType = "application/octet-stream",
                sizeBytes = over8MiB,
                streamProvider = syntheticProvider,
                initReadyTimeoutMs = 3_000L,
            )
            assertTrue(outLarge is PeerDirectTransferManager.OutboundOutcome.Committed)
            assertEquals(over8MiB, (outLarge as PeerDirectTransferManager.OutboundOutcome.Committed).sizeBytes)
            assertEquals(2, committedList.size)
            assertEquals(over8MiB, committedList[1].localFile.length())

            val changed = AtomicBoolean(false)
            val badHash = transferA.sendStream(
                session = sessA, kind = "file", filename = "changed.txt", mimeType = "text/plain",
                sizeBytes = 3L, streamProvider = {
                    ByteArrayInputStream(if (changed.getAndSet(true)) "xyz".toByteArray() else abcBytes)
                },
            ) as PeerDirectTransferManager.OutboundOutcome.FailedBeforeCommit
            assertEquals("checksum", badHash.code)
            assertFalse(badHash.retryableFallback)
            assertEquals(2, committedList.size)

            // 5. > 512 MiB rejected immediately
            val overMax = transferA.sendStream(
                session = sessA,
                kind = "file",
                filename = "too-big.bin",
                mimeType = "application/octet-stream",
                sizeBytes = PeerDirectWire.MAX_TRANSFER_SIZE_BYTES + 1L,
                streamProvider = { ByteArrayInputStream(byteArrayOf(1)) },
            )
            assertTrue(overMax is PeerDirectTransferManager.OutboundOutcome.FailedBeforeCommit)
            assertEquals("invalid", (overMax as PeerDirectTransferManager.OutboundOutcome.FailedBeforeCommit).code)
            // No leaked temp files
            val tmpFiles = File(dirB, "peer-direct-tmp").listFiles().orEmpty()
            assertTrue(tmpFiles.isEmpty())
        } finally {
            scope.cancel()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun `candidate filter accepts local unicast and little-endian hotspot gateway, rejects public and loopback`() {
        // 172.20.10.1 in little-endian int = 0x01_0A_14_AC
        val leGateway = (172) or (20 shl 8) or (10 shl 16) or (1 shl 24)
        val parsed = PeerDirectNetworkCandidates.ipv4FromLittleEndianInt(leGateway)
        assertEquals("172.20.10.1", parsed?.hostAddress)
        assertTrue(PeerDirectNetworkCandidates.isAllowedLocalUnicastAddress(parsed!!))

        // Public, loopback, broadcast, and self addresses MUST be rejected
        assertFalse(PeerDirectNetworkCandidates.isAllowedLocalUnicastAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(PeerDirectNetworkCandidates.isAllowedLocalUnicastAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(PeerDirectNetworkCandidates.isAllowedLocalUnicastAddress(InetAddress.getByName("255.255.255.255")))
        assertFalse(
            PeerDirectNetworkCandidates.isAllowedLocalUnicastAddress(
                InetAddress.getByName("192.168.1.5"),
                localSelfAddresses = setOf(InetAddress.getByName("192.168.1.5")),
            ),
        )
        assertTrue(PeerDirectNetworkCandidates.isAllowedLocalUnicastAddress(InetAddress.getByName("192.168.1.1")))
        assertTrue(PeerDirectNetworkCandidates.isDisallowedInterfaceName("tun0"))
        assertTrue(PeerDirectNetworkCandidates.isDisallowedInterfaceName("rmnet_data0"))
        assertFalse(PeerDirectNetworkCandidates.isDisallowedInterfaceName("wlan0"))
        val fe80 = InetAddress.getByName("fe80::1")
        assertEquals(
            "${fe80.hostAddress}%wlan0",
            PeerDirectNetworkCandidates.formatHostWithScope(fe80, "wlan0"),
        )
    }

    @Test
    fun `offline cloud redelivery failure still completes when direct link remains alive before deadline`() = runBlocking {
        val fakeClock = AtomicLong(1_800_000_000_000L)
        val fakeMono = AtomicLong(10_000L)
        val idProvider = InMemoryPeerDirectIdentityProvider(nowMs = { fakeClock.get() })
        val domainA = PeerDirectDomainKey("cloud-1:fp", "phone-a")
        val domainB = PeerDirectDomainKey("cloud-1:fp", "phone-b")
        val idA = idProvider.getOrCreateIdentity(domainA)
        val idB = idProvider.getOrCreateIdentity(domainB)
        val trustA = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainA, TrustedPeerRecord("phone-b", idB.spkiSha256, "Xiaomi", "android"))
        }
        val trustB = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domainB, TrustedPeerRecord("phone-a", idA.spkiSha256, "iPhone", "android"))
        }
        val dirA = Files.createTempDirectory("offline-race-a").toFile()
        val dirB = Files.createTempDirectory("offline-race-b").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val basePair = InMemoryTransportPair(idA.certificate, idB.certificate)
            val delayInboundRpc = AtomicBoolean(false)
            val delayedServer = object : PeerDirectTransport by basePair.server {
                override suspend fun receive(): PeerDirectTransport.RawMessage? {
                    val msg = basePair.server.receive() ?: return null
                    if (delayInboundRpc.get()) delay(1_350L)
                    return msg
                }
            }
            val routerA = createRouter(
                scope = scope,
                idProvider = idProvider,
                trustStore = trustA,
                baseDir = dirA,
                consent = { DeviceToolConsentState(enabled = true, deviceStatus = true) },
                name = "iPhone",
                nowMs = { fakeClock.get() },
            )
            val routerB = createRouter(
                scope = scope,
                idProvider = idProvider,
                trustStore = trustB,
                baseDir = dirB,
                consent = { DeviceToolConsentState(enabled = true, deviceStatus = true) },
                name = "Xiaomi",
                nowMs = { fakeClock.get() },
                executor = {
                    ExecutedToolWithArtifact(
                        DeviceCallResultRequest(
                            status = DeviceToolContract.STATUS_OK,
                            result = buildJsonObject { put("alive", true) },
                            durationMs = 5L,
                        ),
                    )
                },
            )
            routerA.bindDomain(domainA, 1L)
            routerB.bindDomain(domainB, 1L)
            val jB = scope.launch { routerB.attachTransport(delayedServer, 2_000L) }
            routerA.attachTransport(basePair.client, 2_000L)
            jB.join()

            // Delay inbound rpc.request past the 1,200 ms accept budget so Cloud redelivery is attempted;
            // even when Cloud fails immediately (offline hotspot), still-healthy direct link completes cleanly.
            delayInboundRpc.set(true)
            val cloudAttempts = AtomicInteger(0)
            val res = routerA.routeDeviceCall(
                targetDeviceId = "phone-b",
                request = DeviceCallCreateRequest(tool = DeviceToolContract.TOOL_DEVICE_STATUS, conversationId = "   "),
                cloudRedeliveryCall = {
                    cloudAttempts.incrementAndGet()
                    throw MacGatewayException.Unreachable()
                },
            )
            assertEquals(1, cloudAttempts.get())
            assertTrue(res.viaDirect)
            assertEquals(CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED, res.response.status)
            assertEquals(JsonPrimitive(true), (res.response.result as JsonObject)["alive"])
            assertEquals(10_000L, fakeMono.get())
        } finally {
            scope.cancel()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun `a repeated stop returns its terminal result after the run has closed`() = runBlocking {
        var running = true
        val arbiter = PeerDirectInvocationArbiter(
            storageFile = null, artifactCacheDir = null, nowMs = { 1000L },
            consentProvider = { DeviceToolConsentState(enabled = true, virtualScreen = true) },
            remoteStopValidator = { _, _, _ -> if (running) null else "not_remote_screen_run" },
        )
        val request = PeerDirectInvocationArbiter.InboundExecutionRequest(
            domainKey = "domain", localDeviceId = "here", requesterDeviceId = "peer",
            invocationId = PeerDirectWire.generateUuidV4(), callId = "original",
            tool = DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
            rawArgs = buildJsonObject { put("action", "stop"); put("runId", "screen") },
            deadlineAt = 61000L, viaDirect = true,
        )
        val first = arbiter.executeOrJoin(request) {
            running = false
            ExecutedToolWithArtifact(DeviceCallResultRequest("ok", buildJsonObject { put("stopped", true) }, 1L))
        }
        val replay = arbiter.executeOrJoin(request.copy(viaDirect = false, callId = "cloud")) { error("executed twice") }
        assertEquals(first.result, replay.result)
    }

    @Test
    fun `hotspot candidates must share the subnet and exclude broadcast and self`() {
        val local = InetAddress.getByName("172.20.10.3")
        fun allowed(host: String) = PeerDirectNetworkCandidates.onLink(InetAddress.getByName(host), local, 28)
        assertTrue(allowed("172.20.10.1"))
        assertFalse(allowed("172.20.10.3"))
        assertFalse(allowed("172.20.10.15"))
        assertFalse(allowed("172.20.10.17"))
    }

    @Test
    fun `legacy recording keeps its uploader while peer redelivery cannot request recording`() = runBlocking {
        val dir = Files.createTempDirectory("peer-legacy").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val router = createRouter(
                scope, InMemoryPeerDirectIdentityProvider(), PeerDirectTrustStore(), dir,
                { DeviceToolConsentState(enabled = true, screenRecord = true) }, "Android", { 1000L },
                cloudExecutor = { _, upload ->
                    requireNotNull(upload)(RelayItemCreateRequest(kind = "video", mimeType = "video/mp4", dataBase64 = "YQ=="))
                    ExecutedToolWithArtifact(DeviceCallResultRequest("ok"))
                },
            )
            val domain = PeerDirectDomainKey("cloud", "android")
            val call = DeviceCallPollItem("legacy", "screen.record", deadlineAt = 31000L, requesterDeviceId = "peer")
            var uploads = 0
            val legacy = router.executeCloudInboundCall(call, domain) {
                uploads++
                RelayItemMeta(id = "video", kind = it.kind)
            }
            assertEquals("ok", legacy.status)
            assertEquals(1, uploads)
            val replay = router.executeCloudInboundCall(call.copy(invocationId = PeerDirectWire.generateUuidV4()), domain) {
                error("unexpected recording")
            }
            assertEquals("unsupported", replay.status)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun createRouter(
        scope: CoroutineScope,
        idProvider: PeerDirectIdentityProvider,
        trustStore: PeerDirectTrustStore,
        baseDir: File,
        consent: () -> DeviceToolConsentState,
        name: String,
        nowMs: () -> Long,
        localNetworkPermission: () -> Boolean = { true },
        executor: suspend (DeviceCallPollItem) -> ExecutedToolWithArtifact = {
            ExecutedToolWithArtifact(DeviceCallResultRequest(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()), 1L))
        },
        cloudExecutor: suspend (DeviceCallPollItem, (suspend (RelayItemCreateRequest) -> RelayItemMeta)?) -> ExecutedToolWithArtifact =
            { item, _ -> executor(item) },
    ): PeerDirectRouter {
        val transfer = PeerDirectTransferManager(baseDir = baseDir, nowMs = nowMs)
        val arbiter = PeerDirectInvocationArbiter(
            storageFile = File(baseDir, "inv.json"),
            artifactCacheDir = File(baseDir, "cache"),
            consentProvider = consent,
            nowMs = nowMs,
        )
        val publisher = PeerScreenPublisher(
            scope = scope,
            ownershipValidator = { _, _, _, _ -> false },
            allowedPackagesProvider = { emptyList() },
            consentProvider = consent,
            isDeviceLockedProvider = { false },
        )
        return PeerDirectRouter(
            scope = scope,
            identityProvider = idProvider,
            trustStore = trustStore,
            transferManager = transfer,
            invocationArbiter = arbiter,
            screenPublisher = publisher,
            consentProvider = consent,
            localDeviceNameProvider = { name },
            virtualScreenCapableProvider = { false },
            localNetworkPermissionGrantedProvider = localNetworkPermission,
            inboundToolExecutor = cloudExecutor,
            nowMs = nowMs,
        )
    }

    private class SyntheticByteInputStream(
        private var remaining: Long,
        private val fillByte: Int,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            remaining--
            return fillByte and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val count = minOf(len.toLong(), remaining).toInt()
            java.util.Arrays.fill(b, off, off + count, fillByte.toByte())
            remaining -= count.toLong()
            return count
        }
    }
}
