package app.amber.feature.macgateway

import android.graphics.Bitmap
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.VirtualDisplayFrameSource
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplaySession
import app.amber.core.automation.display.VirtualDisplaySessionState
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Authorized remote-run ownership record linking `(domainKey, peerDeviceId, invocationId, runId)`
 * (Contract §4.3 & §6).
 */
data class RemoteVirtualScreenOwnership(
    val domainKey: String,
    val peerDeviceId: String,
    val runId: String,
    val invocationIds: Set<String>,
)

data class EncodedPreviewFrame(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
)

/**
 * Seam for encoding a scaled JPEG preview frame from [VirtualDisplayFrameSource].
 * Never mutates `recordScreenshotSize` or input coordinate space.
 */
fun interface PeerScreenFrameEncoder {
    suspend fun encode(
        frameSource: VirtualDisplayFrameSource,
        maxEdgePx: Int,
        jpegQuality: Int,
    ): EncodedPreviewFrame?
}

object DefaultPeerScreenFrameEncoder : PeerScreenFrameEncoder {
    override suspend fun encode(
        frameSource: VirtualDisplayFrameSource,
        maxEdgePx: Int,
        jpegQuality: Int,
    ): EncodedPreviewFrame? = withContext(Dispatchers.Default) {
        val bitmap = frameSource.copyLatestBitmap() ?: return@withContext null
        try {
            val longest = maxOf(bitmap.width, bitmap.height)
            val target = if (longest > maxEdgePx && longest > 0) {
                val scale = maxEdgePx.toFloat() / longest.toFloat()
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bitmap
            }
            try {
                val out = ByteArrayOutputStream()
                if (!target.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(30, 95), out)) {
                    return@withContext null
                }
                EncodedPreviewFrame(
                    jpegBytes = out.toByteArray(),
                    width = target.width,
                    height = target.height,
                )
            } finally {
                if (target !== bitmap) target.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }
}

/**
 * Adaptive live virtual-screen preview publisher for Android (Contract §4.3).
 *
 * - Strictly checks `(domainKey, peerDeviceId, invocationId, runId)` ownership, active run health,
 *   package allowlist, `virtualScreen` consent, and lockscreen state. Never falls back to first run.
 * - Uses read-only `frameSource.registerPreviewObserver()` and `latestStats` — never overwrites
 *   `setOnFrameListener`, never creates a second `ImageReader`, never touches `recordScreenshotSize`.
 * - Enforces at most 1 in-flight frame + 1 latest pending sequence, adaptive 4-tier ladder,
 *   2s ack timeout (static screens do not time out), and zero-leak observer cleanup.
 */
class PeerScreenPublisher(
    private val scope: CoroutineScope,
    private val ownershipValidator: (domainKey: String, peerDeviceId: String, invocationId: String, runId: String) -> Boolean,
    private val activeRunResolver: (runId: String) -> ActiveVirtualDisplayRun? = { VirtualDisplayRunRegistry.get(it) },
    private val allowedPackagesProvider: () -> List<String>,
    private val consentProvider: () -> DeviceToolConsentState,
    private val isDeviceLockedProvider: () -> Boolean,
    private val frameEncoder: PeerScreenFrameEncoder = DefaultPeerScreenFrameEncoder,
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val ackTimeoutMs: Long = PeerDirectContract.SCREEN_ACK_TIMEOUT_MS,
) {
    data class QualityTier(
        val maxEdgePx: Int,
        val maxFps: Int,
        val jpegQuality: Int,
    )

    companion object {
        val TIERS: List<QualityTier> = listOf(
            QualityTier(maxEdgePx = 480, maxFps = 3, jpegQuality = 50),   // 0: weak
            QualityTier(maxEdgePx = 720, maxFps = 6, jpegQuality = 65),   // 1: start
            QualityTier(maxEdgePx = 960, maxFps = 10, jpegQuality = 75),  // 2: good
            QualityTier(maxEdgePx = 1280, maxFps = 12, jpegQuality = 80), // 3: max
        )
        const val INITIAL_TIER_INDEX = 1
        private const val SLOW_ACK_THRESHOLD_MS = 250L
        private const val FAST_ACK_THRESHOLD_MS = 100L
        private const val SLOW_ACK_STREAK_DOWN = 2
        private const val FAST_ACK_STREAK_UP = 10
        private const val WRITE_STALL_THRESHOLD_MS = 150L
        private const val IDLE_HEALTH_CHECK_INTERVAL_MS = 500L
    }

    private class ActiveSubscription(
        val session: PeerDirectSession,
        val streamId: String,
        val runId: String,
        val invocationId: String,
        val requestedMaxEdgePx: Int,
        val requestedMaxFps: Int,
        val activeRun: ActiveVirtualDisplayRun,
        val frameSource: VirtualDisplayFrameSource,
        val observerToken: Closeable,
        val wakeChannel: Channel<Unit> = Channel(Channel.CONFLATED),
    ) {
        val closed = AtomicBoolean(false)
        val lock = Any()

        var tierIndex: Int = INITIAL_TIER_INDEX
        var slowStreak: Int = 0
        var fastStreak: Int = 0

        var nextWireSeq: Long = 1L
        var lastSentSourceSeq: Long = -1L
        var lastSentMonoMs: Long = 0L

        // Backpressure state: strictly <= 1 in-flight frame + <= 1 pending latest source seq
        var inFlightWireSeq: Long? = null
        var inFlightSentMonoMs: Long = 0L
        var inFlightWriteStalled: Boolean = false
        var pendingLatestSourceSeq: Long? = null

        var collectorJob: Job? = null
        var pumpJob: Job? = null
    }

    private val mutex = Mutex()
    private val byStreamId = ConcurrentHashMap<String, ActiveSubscription>()
    private val streamIdByRunId = ConcurrentHashMap<String, String>()

    // Test/diagnostic inspection helpers
    internal fun activeStreamCount(): Int = byStreamId.size
    internal fun currentTierForStream(streamId: String): Int? = byStreamId[streamId]?.let { synchronized(it.lock) { it.tierIndex } }
    internal fun inFlightSeqForStream(streamId: String): Long? = byStreamId[streamId]?.let { synchronized(it.lock) { it.inFlightWireSeq } }

    suspend fun onSubscribe(
        session: PeerDirectSession,
        frame: PeerDirectWire.ScreenSubscribe,
    ) {
        val denialReason = validateSubscriptionPreconditions(
            domainKey = session.domain.storageKey,
            peerDeviceId = session.peerDeviceId,
            invocationId = frame.invocationId,
            runId = frame.runId,
        )
        if (denialReason != null) {
            runCatching {
                session.sendControlFrame(PeerDirectWire.ScreenUnsubscribe(frame.streamId, denialReason))
            }
            return
        }

        val activeRun = activeRunResolver(frame.runId)
        val frameSource = activeRun?.frameSource
        if (activeRun == null || frameSource == null || frameSource.isClosed) {
            runCatching {
                session.sendControlFrame(PeerDirectWire.ScreenUnsubscribe(frame.streamId, "unavailable"))
            }
            return
        }

        val replaced = mutex.withLock {
            val prevStreamId = streamIdByRunId[frame.runId]
            val prev = prevStreamId?.let { byStreamId.remove(it) }
            if (prevStreamId != null) streamIdByRunId.remove(frame.runId, prevStreamId)

            val observerToken = frameSource.registerPreviewObserver()
            val sub = ActiveSubscription(
                session = session,
                streamId = frame.streamId,
                runId = frame.runId,
                invocationId = frame.invocationId,
                requestedMaxEdgePx = frame.maxEdgePx,
                requestedMaxFps = frame.maxFps,
                activeRun = activeRun,
                frameSource = frameSource,
                observerToken = observerToken,
            )
            byStreamId[frame.streamId] = sub
            streamIdByRunId[frame.runId] = frame.streamId

            sub.collectorJob = scope.launch(Dispatchers.Default) { observeFrameStatsLoop(sub) }
            sub.pumpJob = scope.launch(Dispatchers.Default) { pumpFramesLoop(sub) }
            prev
        }

        // Cleanly tear down replaced stream for the same runId
        if (replaced != null) {
            teardownSubscription(replaced, notifyPeerReason = "ended".takeIf { replaced.streamId != frame.streamId })
        }
    }

    fun onAck(session: PeerDirectSession, frame: PeerDirectWire.ScreenAck) {
        val sub = byStreamId[frame.streamId] ?: return
        if (sub.session.sessionId != session.sessionId) return
        val now = monoMs()
        var wake = false
        synchronized(sub.lock) {
            if (sub.closed.get()) return
            if (sub.inFlightWireSeq != frame.seq) return // Ignore stale/late ack
            val rttMs = (now - sub.inFlightSentMonoMs).coerceAtLeast(0L)
            if (rttMs > SLOW_ACK_THRESHOLD_MS) {
                sub.slowStreak++
                sub.fastStreak = 0
                if (sub.slowStreak >= SLOW_ACK_STREAK_DOWN) {
                    if (sub.tierIndex > 0) sub.tierIndex--
                    sub.slowStreak = 0
                    sub.fastStreak = 0
                }
            } else if (rttMs < FAST_ACK_THRESHOLD_MS && !sub.inFlightWriteStalled) {
                sub.fastStreak++
                sub.slowStreak = 0
                if (sub.fastStreak >= FAST_ACK_STREAK_UP) {
                    if (sub.tierIndex < TIERS.lastIndex) sub.tierIndex++
                    sub.slowStreak = 0
                    sub.fastStreak = 0
                }
            } else {
                sub.slowStreak = 0
                sub.fastStreak = 0
            }
            sub.inFlightWireSeq = null
            sub.inFlightWriteStalled = false
            if (sub.pendingLatestSourceSeq != null) {
                wake = true
            }
        }
        if (wake) sub.wakeChannel.trySend(Unit)
    }

    suspend fun onUnsubscribe(session: PeerDirectSession, frame: PeerDirectWire.ScreenUnsubscribe) {
        val removed = mutex.withLock {
            val sub = byStreamId[frame.streamId] ?: return@withLock null
            if (sub.session.sessionId != session.sessionId) return@withLock null
            byStreamId.remove(frame.streamId)
            streamIdByRunId.remove(sub.runId, frame.streamId)
            sub
        }
        if (removed != null) {
            teardownSubscription(removed, notifyPeerReason = null)
        }
    }

    suspend fun onSessionClosed(sessionId: String) {
        val toClose = mutex.withLock {
            val matches = byStreamId.values.filter { it.session.sessionId == sessionId }
            matches.forEach {
                byStreamId.remove(it.streamId)
                streamIdByRunId.remove(it.runId, it.streamId)
            }
            matches
        }
        toClose.forEach { teardownSubscription(it, notifyPeerReason = null) }
    }

    suspend fun onConsentRevokedOrLocked(reason: String = "denied") {
        val toClose = mutex.withLock {
            val all = byStreamId.values.toList()
            byStreamId.clear()
            streamIdByRunId.clear()
            all
        }
        toClose.forEach { teardownSubscription(it, notifyPeerReason = reason) }
    }

    suspend fun onRunEnded(runId: String, reason: String = "ended") {
        val removed = mutex.withLock {
            val streamId = streamIdByRunId.remove(runId) ?: return@withLock null
            byStreamId.remove(streamId)
        }
        if (removed != null) {
            teardownSubscription(removed, notifyPeerReason = reason)
        }
    }

    private suspend fun observeFrameStatsLoop(sub: ActiveSubscription) {
        try {
            sub.frameSource.latestStats.collect { stats ->
                if (sub.closed.get()) return@collect
                if (stats == null) {
                    if (sub.frameSource.isClosed) {
                        endSubscription(sub, "ended")
                    }
                    return@collect
                }
                if (stats.unobservable) {
                    endSubscription(sub, "unavailable")
                    return@collect
                }
                val invalidReason = checkRuntimeStillValid(sub)
                if (invalidReason != null) {
                    endSubscription(sub, invalidReason)
                    return@collect
                }
                synchronized(sub.lock) {
                    if (stats.sequence > sub.lastSentSourceSeq) {
                        sub.pendingLatestSourceSeq = stats.sequence
                    }
                }
                sub.wakeChannel.trySend(Unit)
            }
        } catch (_: CancellationException) {
            // Normal stop
        }
    }

    private suspend fun pumpFramesLoop(sub: ActiveSubscription) {
        try {
            while (scope.isActive && !sub.closed.get()) {
                val invalidReason = checkRuntimeStillValid(sub)
                if (invalidReason != null) {
                    endSubscription(sub, invalidReason)
                    return
                }

                // Check ack timeout ONLY when a frame is actively in flight (static screen never times out).
                val now = monoMs()
                val timedOut = synchronized(sub.lock) {
                    val inflight = sub.inFlightWireSeq
                    inflight != null && (now - sub.inFlightSentMonoMs >= ackTimeoutMs)
                }
                if (timedOut) {
                    endSubscription(sub, "timeout")
                    return
                }

                // Determine if we can send a pending frame now
                var seqToSend: Long? = null
                var waitDelayMs = 0L
                var effectiveEdge = 720
                var jpegQuality = 65

                synchronized(sub.lock) {
                    val inflight = sub.inFlightWireSeq
                    val pending = sub.pendingLatestSourceSeq
                    val tier = TIERS[sub.tierIndex]
                    val sourceMaxEdge = maxOf(sub.frameSource.width, sub.frameSource.height)
                    effectiveEdge = minOf(tier.maxEdgePx, sub.requestedMaxEdgePx, sourceMaxEdge).coerceAtLeast(1)
                    val effectiveFps = minOf(tier.maxFps, sub.requestedMaxFps).coerceAtLeast(1)
                    jpegQuality = tier.jpegQuality
                    val minIntervalMs = 1_000L / effectiveFps.toLong()

                    if (inflight != null) {
                        waitDelayMs = (ackTimeoutMs - (now - sub.inFlightSentMonoMs)).coerceIn(25L, 250L)
                    } else if (pending != null && pending > sub.lastSentSourceSeq) {
                        val elapsed = now - sub.lastSentMonoMs
                        if (sub.lastSentMonoMs > 0L && elapsed < minIntervalMs) {
                            waitDelayMs = (minIntervalMs - elapsed).coerceAtLeast(10L)
                        } else {
                            seqToSend = pending
                            sub.pendingLatestSourceSeq = null
                        }
                    } else {
                        waitDelayMs = 0L
                    }
                }

                val sourceSeq = seqToSend
                if (sourceSeq == null) {
                    if (waitDelayMs > 0L) {
                        delay(waitDelayMs)
                    } else {
                        // Wait for next frame stat or ack signal, waking periodically to detect lock/close on static screens.
                        val sig = withTimeoutOrNull(IDLE_HEALTH_CHECK_INTERVAL_MS) {
                            sub.wakeChannel.receiveCatching()
                        }
                        if (sig != null && sig.isClosed) break
                    }
                    continue
                }

                // Re-verify unobservable / lock / consent right before encoding
                val latestStats = sub.frameSource.latestStats.value
                if (latestStats == null || latestStats.unobservable) {
                    endSubscription(sub, "unavailable")
                    return
                }
                val preEncodeInvalid = checkRuntimeStillValid(sub)
                if (preEncodeInvalid != null) {
                    endSubscription(sub, preEncodeInvalid)
                    return
                }

                val encoded = frameEncoder.encode(sub.frameSource, effectiveEdge, jpegQuality)
                if (encoded == null) continue
                checkRuntimeStillValid(sub)?.let {
                    endSubscription(sub, it)
                    return
                }

                // Drop frame and step down tier if payload exceeds 512 KiB or dimensions violate negotiated cap
                if (encoded.jpegBytes.isEmpty() ||
                    encoded.jpegBytes.size > PeerDirectWire.MAX_SCREEN_FRAME_PAYLOAD_BYTES ||
                    encoded.width <= 0 ||
                    encoded.height <= 0 ||
                    maxOf(encoded.width, encoded.height) > effectiveEdge
                ) {
                    synchronized(sub.lock) {
                        if (sub.tierIndex > 0) sub.tierIndex--
                        sub.slowStreak = 0
                        sub.fastStreak = 0
                    }
                    continue
                }

                val wireSeq = synchronized(sub.lock) {
                    if (sub.closed.get()) return
                    val s = sub.nextWireSeq++
                    if (s >= 4_294_967_295L) {
                        return@synchronized -1L
                    }
                    sub.inFlightWireSeq = s
                    sub.inFlightSentMonoMs = monoMs()
                    sub.inFlightWriteStalled = false
                    sub.lastSentSourceSeq = sourceSeq
                    sub.lastSentMonoMs = sub.inFlightSentMonoMs
                    s
                }
                if (wireSeq <= 0L) {
                    endSubscription(sub, "ended")
                    return
                }

                val sendStartMono = monoMs()
                try {
                    sub.session.sendScreenFrame(
                        PeerDirectWire.BinaryFrame(
                            kind = PeerDirectWire.BINARY_KIND_SCREEN_FRAME,
                            id = sub.streamId,
                            seq = wireSeq,
                            value = sendStartMono,
                            width = encoded.width,
                            height = encoded.height,
                            payload = encoded.jpegBytes,
                        ),
                    )
                    val writeElapsed = monoMs() - sendStartMono
                    if (writeElapsed >= WRITE_STALL_THRESHOLD_MS) {
                        synchronized(sub.lock) {
                            if (sub.inFlightWireSeq == wireSeq) sub.inFlightWriteStalled = true
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    endSubscription(sub, "ended")
                    return
                }
            }
        } catch (_: CancellationException) {
            // Normal cancel
        }
    }

    private fun validateSubscriptionPreconditions(
        domainKey: String,
        peerDeviceId: String,
        invocationId: String,
        runId: String,
    ): String? {
        if (!consentProvider().isAllowed(DeviceToolContract.CONSENT_VIRTUAL_SCREEN)) return "denied"
        if (isDeviceLockedProvider()) return "denied"
        if (!ownershipValidator(domainKey, peerDeviceId, invocationId, runId)) return "denied"
        val activeRun = activeRunResolver(runId) ?: return "ended"
        if (activeRun.packageName !in allowedPackagesProvider()) return "denied"
        if (activeRun.controlState.value != VirtualDisplayRunControlState.RUNNING) return "ended"
        val vd = activeRun.session as? VirtualDisplaySession
        if (vd != null && (!vd.isGenerationValid || vd.state.value != VirtualDisplaySessionState.OPEN)) {
            return "ended"
        }
        val fs = activeRun.frameSource ?: return "unavailable"
        if (fs.isClosed) return "ended"
        if (fs.latestStats.value?.unobservable == true) return "unavailable"
        return null
    }

    private fun checkRuntimeStillValid(sub: ActiveSubscription): String? {
        if (sub.session.state.value != PeerDirectSessionState.READY) return "ended"
        if (!ownershipValidator(sub.session.domain.storageKey, sub.session.peerDeviceId, sub.invocationId, sub.runId)) return "denied"
        if (!consentProvider().isAllowed(DeviceToolContract.CONSENT_VIRTUAL_SCREEN)) return "denied"
        if (isDeviceLockedProvider()) return "denied"
        val current = activeRunResolver(sub.runId) ?: return "ended"
        if (current !== sub.activeRun) return "ended"
        if (current.packageName !in allowedPackagesProvider()) return "denied"
        if (current.controlState.value != VirtualDisplayRunControlState.RUNNING) return "ended"
        val vd = current.session as? VirtualDisplaySession
        if (vd != null && (!vd.isGenerationValid || vd.state.value != VirtualDisplaySessionState.OPEN)) {
            return "ended"
        }
        if (sub.frameSource.isClosed) return "ended"
        return null
    }

    private suspend fun endSubscription(sub: ActiveSubscription, reason: String) {
        val removed = mutex.withLock {
            val current = byStreamId[sub.streamId]
            if (current === sub) {
                byStreamId.remove(sub.streamId)
                streamIdByRunId.remove(sub.runId, sub.streamId)
                sub
            } else {
                null
            }
        }
        if (removed != null) {
            teardownSubscription(removed, notifyPeerReason = reason)
        }
    }

    private suspend fun teardownSubscription(sub: ActiveSubscription, notifyPeerReason: String?) {
        if (!sub.closed.compareAndSet(false, true)) return
        sub.wakeChannel.close()
        sub.collectorJob?.cancel()
        sub.pumpJob?.cancel()
        runCatching { sub.observerToken.close() }
        if (notifyPeerReason != null && sub.session.state.value == PeerDirectSessionState.READY) {
            withContext(NonCancellable) {
                runCatching {
                    sub.session.sendControlFrame(PeerDirectWire.ScreenUnsubscribe(sub.streamId, notifyPeerReason))
                }
            }
        }
    }
}
