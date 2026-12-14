package app.amber.feature.macgateway

import android.app.Application
import android.os.Handler
import android.view.Surface
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.FrameReaderPort
import app.amber.core.automation.display.PhoneDisplayMode
import app.amber.core.automation.display.PhoneDisplaySession
import app.amber.core.automation.display.RawRgbaPlane
import app.amber.core.automation.display.VirtualDisplayAccessibilityController
import app.amber.core.automation.display.VirtualDisplayCompatibility
import app.amber.core.automation.display.VirtualDisplayFrameSource
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.jev.ScreenshotAttempt
import app.amber.feature.tools.VirtualScreenRemoteBridge
import app.amber.feature.tools.VirtualScreenRemoteResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PeerScreenPublisherTest {

    private class FakeFrameReaderPort(
        private val width: Int,
        private val height: Int,
    ) : FrameReaderPort {
        override val maxImages: Int = VirtualDisplayFrameSource.MAX_IMAGES
        override val surface: Surface get() = throw UnsupportedOperationException("JVM test")
        private var listener: (() -> Unit)? = null
        private var nextPlane: RawRgbaPlane? = null

        override fun setListener(handler: Handler?, listener: (() -> Unit)?) {
            this.listener = listener
        }

        fun pushFrame(bright: Boolean, seed: Int = 1) {
            val bytes = ByteArray(width * height * 4)
            if (bright) {
                // Multi-color pattern so analyzeFrame marks unobservable = false
                for (i in 0 until width * height) {
                    val idx = i * 4
                    bytes[idx] = ((i + seed) and 0xFF).toByte()
                    bytes[idx + 1] = (((i * 3) + seed) and 0xFF).toByte()
                    bytes[idx + 2] = (((i * 7) + seed) and 0xFF).toByte()
                    bytes[idx + 3] = 0xFF.toByte()
                }
            }
            nextPlane = RawRgbaPlane(
                width = width,
                height = height,
                rowStride = width * 4,
                pixelStride = 4,
                timestampNanos = System.nanoTime(),
                buffer = ByteBuffer.wrap(bytes),
            )
            listener?.invoke()
        }

        override fun acquireLatestPlane(block: (RawRgbaPlane) -> Unit): Boolean {
            val p = nextPlane ?: return false
            nextPlane = null
            block(p)
            return true
        }

        override fun dropLatestFrame() {
            nextPlane = null
        }

        override fun close() {
            listener = null
            nextPlane = null
        }
    }

    private class DummyPhoneDisplaySession : PhoneDisplaySession {
        override val displayId: Int = 7
        override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL
        override val generation: Long = 1L
        override val controller: VirtualDisplayAccessibilityController
            get() = throw UnsupportedOperationException("Not needed for publisher preview test")
        override suspend fun launchTarget(): Boolean = true
        override suspend fun close(reason: String) = Unit
    }

    private class LoopbackPair(
        clientCert: X509Certificate,
        serverCert: X509Certificate,
    ) {
        private val c2s = Channel<PeerDirectTransport.RawMessage>(Channel.UNLIMITED)
        private val s2c = Channel<PeerDirectTransport.RawMessage>(Channel.UNLIMITED)
        val client: PeerDirectTransport = object : PeerDirectTransport {
            override val isClient = true
            override val peerCertificate = serverCert
            override suspend fun sendText(utf8: ByteArray) { c2s.send(PeerDirectTransport.RawMessage.Text(utf8)) }
            override suspend fun sendBinary(bytes: ByteArray) { c2s.send(PeerDirectTransport.RawMessage.Binary(bytes)) }
            override suspend fun receive() = s2c.receiveCatching().getOrNull()
            override suspend fun close(code: Int, reason: String) { c2s.close(); s2c.close() }
        }
        val server: PeerDirectTransport = object : PeerDirectTransport {
            override val isClient = false
            override val peerCertificate = clientCert
            override suspend fun sendText(utf8: ByteArray) { s2c.send(PeerDirectTransport.RawMessage.Text(utf8)) }
            override suspend fun sendBinary(bytes: ByteArray) { s2c.send(PeerDirectTransport.RawMessage.Binary(bytes)) }
            override suspend fun receive() = c2s.receiveCatching().getOrNull()
            override suspend fun close(code: Int, reason: String) { c2s.close(); s2c.close() }
        }
    }

    @Test
    fun `slow consumer pushes 100 frames with at most 1 in-flight, drops observer to 0 on unsubscribe, and denies unauthorized owner`() = runBlocking {
        val fakeMono = AtomicLong(1_000L)
        val now = 1_800_000_000_000L
        val idProvider = InMemoryPeerDirectIdentityProvider(nowMs = { now })
        val domIos = PeerDirectDomainKey("cloud-1:fp", "phone-a")
        val domAndroid = PeerDirectDomainKey("cloud-1:fp", "phone-b")
        val idIos = idProvider.getOrCreateIdentity(domIos)
        val idAndroid = idProvider.getOrCreateIdentity(domAndroid)

        val trustIos = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domIos, TrustedPeerRecord("phone-b", idAndroid.spkiSha256, "Xiaomi", "android"))
        }
        val trustAndroid = PeerDirectTrustStore().apply {
            putTrustedPeerForTest(domAndroid, TrustedPeerRecord("phone-a", idIos.spkiSha256, "iPhone", "ios"))
        }

        val readerPort = FakeFrameReaderPort(width = 720, height = 1280)
        val frameSource = VirtualDisplayFrameSource(
            width = 720,
            height = 1280,
            readerPort = readerPort,
            ownWorkerThread = false,
            throttleEnabled = false,
        )
        val activeRun = ActiveVirtualDisplayRun(
            runId = "remote-vd-1",
            packageName = "example.test",
            goal = "remote preview",
            session = DummyPhoneDisplaySession(),
            frameSource = frameSource,
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val encodeCount = AtomicInteger(0)
        val receivedScreenFrames = CopyOnWriteArrayList<PeerDirectWire.BinaryFrame>()
        val receivedUnsubs = CopyOnWriteArrayList<PeerDirectWire.ScreenUnsubscribe>()
        val locked = AtomicBoolean(false)

        val publisher = PeerScreenPublisher(
            scope = scope,
            ownershipValidator = { domKey, peerId, invId, runId ->
                domKey == domAndroid.storageKey &&
                    peerId == "phone-a" &&
                    invId == "11111111-1111-4111-8111-111111111111" &&
                    runId == "remote-vd-1"
            },
            activeRunResolver = { id -> if (id == "remote-vd-1") activeRun else null },
            allowedPackagesProvider = { listOf("example.test") },
            consentProvider = { DeviceToolConsentState(enabled = true, virtualScreen = true) },
            isDeviceLockedProvider = { locked.get() },
            frameEncoder = { _, maxEdge, _ ->
                encodeCount.incrementAndGet()
                val w = (maxEdge * 9 / 16).coerceAtLeast(1)
                val h = maxEdge
                EncodedPreviewFrame(jpegBytes = ByteArray(1024) { 0x42 }, width = w, height = h)
            },
            monoMs = { fakeMono.get() },
            ackTimeoutMs = 2_000L,
        )

        val pair = LoopbackPair(idIos.certificate, idAndroid.certificate)
        val sessIos = PeerDirectSession(
            domain = domIos,
            identity = idIos,
            trustStore = trustIos,
            nonceCache = PeerDirectNonceCache(nowMs = { now }),
            transport = pair.client,
            localHelloProvider = { PeerDirectLocalHelloConfig("phone-a", "iPhone", "ios", listOf("rpc", "transfer"), emptyList(), emptyMap()) },
            callbacks = object : PeerDirectSessionCallbacks {
                override suspend fun onBinaryFrame(session: PeerDirectSession, frame: PeerDirectWire.BinaryFrame) {
                    if (frame.kind == PeerDirectWire.BINARY_KIND_SCREEN_FRAME) {
                        receivedScreenFrames += frame
                    }
                }
                override suspend fun onScreenUnsubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenUnsubscribe) {
                    receivedUnsubs += frame
                }
            },
            scope = scope,
            nowMs = { now },
        )
        val sessAndroid = PeerDirectSession(
            domain = domAndroid,
            identity = idAndroid,
            trustStore = trustAndroid,
            nonceCache = PeerDirectNonceCache(nowMs = { now }),
            transport = pair.server,
            localHelloProvider = { PeerDirectLocalHelloConfig("phone-b", "Xiaomi", "android", listOf("rpc", "transfer", "screen"), emptyList(), emptyMap()) },
            callbacks = object : PeerDirectSessionCallbacks {
                override suspend fun onScreenSubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenSubscribe) =
                    publisher.onSubscribe(session, frame)
                override suspend fun onScreenAck(session: PeerDirectSession, frame: PeerDirectWire.ScreenAck) =
                    publisher.onAck(session, frame)
                override suspend fun onScreenUnsubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenUnsubscribe) =
                    publisher.onUnsubscribe(session, frame)
            },
            scope = scope,
            nowMs = { now },
        )

        try {
            val jA = scope.launch { sessAndroid.startAndAwaitReady(2_000L) }
            sessIos.startAndAwaitReady(2_000L)
            jA.join()

            // 1. Unauthorized invocationId MUST be rejected with screen.unsubscribe("denied") and 0 observers
            val badStream = "33333333-3333-4333-8333-333333333333"
            sessIos.sendControlFrame(
                PeerDirectWire.ScreenSubscribe(
                    streamId = badStream,
                    runId = "remote-vd-1",
                    invocationId = "99999999-9999-4999-8999-999999999999",
                    maxEdgePx = 960,
                    maxFps = 10,
                ),
            )
            delay(80L)
            assertEquals(0, frameSource.activePreviewObserverCount)
            assertTrue(receivedUnsubs.any { it.streamId == badStream && it.reason == "denied" })

            // 2. Valid subscription registers exactly 1 preview observer
            val streamId = "22222222-2222-4222-8222-222222222222"
            sessIos.sendControlFrame(
                PeerDirectWire.ScreenSubscribe(
                    streamId = streamId,
                    runId = "remote-vd-1",
                    invocationId = "11111111-1111-4111-8111-111111111111",
                    maxEdgePx = 960,
                    maxFps = 10,
                ),
            )
            delay(80L)
            assertEquals(1, frameSource.activePreviewObserverCount)

            // 3. Push frame 1 so it becomes the single in-flight frame, then burst 99 more frames WITHOUT acking ->
            // backpressure must keep strictly 1 in-flight encode + 1 pending latest candidate (skipping frames 2..99)!
            readerPort.pushFrame(bright = true, seed = 1)
            delay(100L)
            assertEquals(1, encodeCount.get())
            assertEquals(1, receivedScreenFrames.size)
            assertEquals(1L, publisher.inFlightSeqForStream(streamId))

            for (i in 2..100) {
                readerPort.pushFrame(bright = true, seed = i)
            }
            delay(120L)
            assertEquals("Slow consumer must encode at most 1 frame while unacked", 1, encodeCount.get())
            assertEquals(1, receivedScreenFrames.size)
            assertEquals(1L, publisher.inFlightSeqForStream(streamId))
            assertEquals(PeerScreenPublisher.INITIAL_TIER_INDEX, publisher.currentTierForStream(streamId))

            // 4. First slow ack (> 250 ms) immediately releases the pending latest candidate (seq 100) as wire seq 2
            fakeMono.addAndGet(300L)
            sessIos.sendControlFrame(PeerDirectWire.ScreenAck(streamId, 1L))
            delay(150L)
            assertEquals(2, receivedScreenFrames.size)
            assertEquals(2, encodeCount.get())

            // Second slow ack (> 250 ms) steps down quality tier from 1 -> 0
            fakeMono.addAndGet(300L)
            sessIos.sendControlFrame(PeerDirectWire.ScreenAck(streamId, 2L))
            delay(100L)
            assertEquals("Two >250ms acks must step down quality tier to 0", 0, publisher.currentTierForStream(streamId))

            // 5. Unsubscribe cleanly drops observer count back to 0!
            sessIos.sendControlFrame(PeerDirectWire.ScreenUnsubscribe(streamId, "hidden"))
            delay(100L)
            assertEquals(0, frameSource.activePreviewObserverCount)
            assertEquals(0, publisher.activeStreamCount())

            // 6. Unobservable (blank/FLAG_SECURE) frame unsubscribes & drops observer count to 0!
            val streamId2 = "44444444-4444-4444-8444-444444444444"
            readerPort.pushFrame(bright = true, seed = 200)
            sessIos.sendControlFrame(
                PeerDirectWire.ScreenSubscribe(
                    streamId = streamId2,
                    runId = "remote-vd-1",
                    invocationId = "11111111-1111-4111-8111-111111111111",
                    maxEdgePx = 960,
                    maxFps = 10,
                ),
            )
            delay(80L)
            assertEquals(1, frameSource.activePreviewObserverCount)
            readerPort.pushFrame(bright = false, seed = 201) // all-black unobservable frame
            delay(120L)
            assertEquals(0, frameSource.activePreviewObserverCount)
            assertTrue(receivedUnsubs.any { it.streamId == streamId2 && it.reason == "unavailable" })

            // 7. Static screen + device lock MUST still unsubscribe and release observer without needing a new frame!
            val streamId3 = "55555555-5555-4555-8555-555555555555"
            readerPort.pushFrame(bright = true, seed = 300)
            sessIos.sendControlFrame(
                PeerDirectWire.ScreenSubscribe(
                    streamId = streamId3,
                    runId = "remote-vd-1",
                    invocationId = "11111111-1111-4111-8111-111111111111",
                    maxEdgePx = 960,
                    maxFps = 10,
                ),
            )
            delay(80L)
            assertEquals(1, frameSource.activePreviewObserverCount)
            sessIos.sendControlFrame(PeerDirectWire.ScreenAck(streamId3, 1L))
            delay(50L)
            // Lock device while screen is completely static (no new frames pushed)
            locked.set(true)
            delay(650L)
            assertEquals(0, frameSource.activePreviewObserverCount)
            assertTrue(receivedUnsubs.any { it.streamId == streamId3 && it.reason == "denied" })
            locked.set(false)

            // 8. Static screen + frameSource.close() MUST immediately emit ended and release observer!
            val streamId4 = "66666666-6666-4666-8666-666666666666"
            sessIos.sendControlFrame(
                PeerDirectWire.ScreenSubscribe(
                    streamId = streamId4,
                    runId = "remote-vd-1",
                    invocationId = "11111111-1111-4111-8111-111111111111",
                    maxEdgePx = 960,
                    maxFps = 10,
                ),
            )
            delay(80L)
            assertEquals(1, frameSource.activePreviewObserverCount)
            frameSource.close()
            delay(120L)
            assertEquals(0, frameSource.activePreviewObserverCount)
            assertTrue(receivedUnsubs.any { it.streamId == streamId4 && it.reason == "ended" })
        } finally {
            scope.cancel()
            frameSource.close()
        }
    }

    @Test
    fun `old run stop is denied and preview scaling never mutates control screenshot coordinate space`() = runBlocking {
        val bridge = VirtualScreenRemoteBridge(
            context = null,
            toolsProvider = { emptyList() },
            screenshotCapturer = { ScreenshotAttempt.Skipped("unused") },
            isOperationActiveProvider = { false },
            hasJevPhoneConfigurationProvider = { false },
            withScreenLockProvider = { block -> true to block() },
            accessibilityAvailableProvider = { true },
            virtualDisplayAllowedProvider = { true },
            virtualDisplayEnabledProvider = { true },
            virtualDisplayScreenOffEnabledProvider = { false },
            compatibilityProvider = { VirtualDisplayCompatibility.VERIFIED },
            allowedPackagesProvider = { listOf("example.test") },
        )

        // Record authoritative control screenshot coordinate space (1080x2400)
        bridge.recordScreenshotSize("remote-vd-active", 1080, 2400)
        bridge.authorizeRemoteRun("dom1", "phone-a", "11111111-1111-4111-8111-111111111111", "remote-vd-active")
        bridge.authorizeRemoteRun("dom1", "phone-other", "22222222-2222-4222-8222-222222222222", "remote-vd-active")
        assertFalse(bridge.isRemoteRunOwnedByPeer("dom1", "phone-other", "remote-vd-active"))
        assertTrue(bridge.isRemoteRunOwnedBy("dom1", "phone-a", "11111111-1111-4111-8111-111111111111", "remote-vd-active"))
        assertFalse(bridge.isRemoteRunOwnedBy("dom1", "phone-other", "11111111-1111-4111-8111-111111111111", "remote-vd-active"))

        // Stopping an old/non-matching runId MUST be denied and cannot stop the active run
        val stopOld = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "stop")
                put("runId", "remote-vd-old")
            },
            timeoutMs = 5_000L,
            remoteOwner = "dom1" to "phone-a",
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_DENIED, stopOld.status)
        assertEquals("not_remote_screen_run", (stopOld.payload["reason"] as JsonPrimitive).content)

        // Broad stop without runId from a remote owner MUST be denied
        val stopWithoutRunId = bridge.runVirtualScreenTask(
            args = buildJsonObject { put("action", "stop") },
            timeoutMs = 5_000L,
            remoteOwner = "dom1" to "phone-a",
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_DENIED, stopWithoutRunId.status)
        assertEquals("run_id_required", (stopWithoutRunId.payload["reason"] as JsonPrimitive).content)

        // Readiness summary retains original 1080x2400 coordinate space unaffected by preview scaling (e.g. 480p/720p)
        val readerPort = FakeFrameReaderPort(width = 720, height = 1280)
        val frameSource = VirtualDisplayFrameSource(
            width = 720,
            height = 1280,
            readerPort = readerPort,
            ownWorkerThread = false,
            throttleEnabled = false,
        )
        val activeRun = ActiveVirtualDisplayRun(
            runId = "remote-vd-active",
            packageName = "example.test",
            goal = "preview",
            session = DummyPhoneDisplaySession(),
            frameSource = frameSource,
        )
        VirtualDisplayRunRegistry.register(activeRun)
        try {
            val readiness = bridge.readinessSummary()
            val cs = readiness["coordinateSpace"] as JsonObject
            assertEquals(1080, (cs["width"] as JsonPrimitive).content.toInt())
            assertEquals(2400, (cs["height"] as JsonPrimitive).content.toInt())
        } finally {
            VirtualDisplayRunRegistry.unregister("remote-vd-active")
            frameSource.close()
        }
    }
}
