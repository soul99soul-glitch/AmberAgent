package app.amber.feature.macgateway

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Bidirectional streaming file & single-screenshot transfer engine over a [PeerDirectSession]
 * (Contract §4.4).
 *
 * - Max 1 outbound & 1 inbound active transfer per session direction.
 * - Pre-computes streaming SHA-256 on background dispatcher; streams 65,536-byte chunks with
 *   window <= 4 unacked chunks.
 * - Atomic commit with 10-minute receipt ledger so duplicate `transfer.init` / `transfer.commit`
 *   never create duplicate files or cards, and mismatches return `conflict`.
 * - Clearly separates `BEFORE_COMMIT` failures (safe to fallback to cloud relay when <= 8 MiB)
 *   from `COMMIT_ACK_UNCONFIRMED` (must reconcile by same `transferId`, NEVER re-send via relay).
 */
class PeerDirectTransferManager(
    private val baseDir: File,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val stallTimeoutMs: Long = PeerDirectContract.TRANSFER_STALL_TIMEOUT_MS,
    private val commitRetentionMs: Long = PeerDirectContract.TRANSFER_COMMIT_RETENTION_MS,
    private val freeSpaceProvider: (File) -> Long = { dir -> dir.usableSpace },
    private val isFileReceiptAllowed: (peerDeviceId: String) -> Boolean = { true },
    private val isScreenshotExpected: (PeerDirectSession, String) -> Boolean = { _, _ -> true },
    private val onTransferCommitted: suspend (CommittedInboundTransfer) -> Unit = {},
) {
    private val tmpDir = File(baseDir, "peer-direct-tmp").apply { mkdirs() }
    private val filesDir = File(baseDir, "peer-direct-files").apply { mkdirs() }
    private val screenshotsDir = File(baseDir, "peer-direct-screenshots").apply { mkdirs() }

    private val outboundLockBySession = ConcurrentHashMap<String, Mutex>()
    private val inboundLockBySession = ConcurrentHashMap<String, Mutex>()

    private val activeOutboundBySession = ConcurrentHashMap<String, OutboundTransferState>()
    private val activeInboundBySession = ConcurrentHashMap<String, InboundTransferState>()

    private val ledgerLock = Any()
    private val committedLedger = LinkedHashMap<String, CommittedReceipt>()
    private var lastDiskPruneMs: Long = Long.MIN_VALUE
    private val screenshotByInvocation = ConcurrentHashMap<String, CommittedInboundTransfer>()

    data class CommittedInboundTransfer(
        val domainKey: String,
        val peerDeviceId: String,
        val transferId: String,
        val kind: String,
        val filename: String,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256: String,
        val invocationId: String?,
        val localFile: File,
        val committedAtMs: Long,
    ) {
        val inboxId: String get() = "peer-direct:${requireNotNull(localFile.parentFile).name}"
    }

    @Serializable
    private data class CommittedReceipt(
        val domainKey: String,
        val peerDeviceId: String,
        val transferId: String,
        val kind: String,
        val filename: String,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256: String,
        val invocationId: String?,
        val committedAtMs: Long,
    ) {
        fun transfer(dir: File) = CommittedInboundTransfer(
            domainKey, peerDeviceId, transferId, kind, filename, mimeType, sizeBytes, sha256,
            invocationId, File(dir, "payload"), committedAtMs,
        )
    }

    // A receipt and its bytes become visible in the same directory rename, including after process death.
    private fun receiptDir(root: File, key: String) = File(root, PeerDirectCrypto.sha256Hex(key.toByteArray()))

    private fun readReceipt(dir: File): CommittedReceipt? = runCatching {
        val meta = File(dir, "receipt.json")
        if (!meta.isFile) return@runCatching null
        val receipt = MacGatewayWireJson.decodeFromString<CommittedReceipt>(meta.readText())
        receipt.takeIf { File(dir, "payload").length() == it.sizeBytes }
    }.getOrNull()

    internal fun recentFiles(domainKey: String): List<CommittedInboundTransfer> =
        filesDir.listFiles().orEmpty().mapNotNull { dir ->
            val r = runCatching { readReceipt(dir) }.getOrNull() ?: return@mapNotNull null
            if (r.domainKey != domainKey || nowMs() - r.committedAtMs >= 86_400_000L) null else r.transfer(dir)
        }.sortedByDescending { it.committedAtMs }.take(50)

    internal fun localInboxFile(id: String, domainKey: String): File? {
        val hash = id.removePrefix("peer-direct:")
        if (hash.length != 64 || hash.any { it !in "0123456789abcdef" }) return null
        val dir = File(filesDir, hash)
        val receipt = readReceipt(dir) ?: return null
        return receipt.transfer(dir).localFile.takeIf { receipt.domainKey == domainKey }
    }

    private fun committedReceipt(key: String): CommittedReceipt? {
        val cached = synchronized(ledgerLock) {
            pruneExpiredReceiptsLocked()
            committedLedger[key]
        }
        if (cached != null) return cached
        val receipt = readReceipt(receiptDir(filesDir, key)) ?: readReceipt(receiptDir(screenshotsDir, key))
        return receipt?.takeIf { nowMs() - it.committedAtMs < commitRetentionMs }
    }

    sealed interface OutboundOutcome {
        data class Committed(val transferId: String, val sizeBytes: Long, val sha256: String) : OutboundOutcome
        data class FailedBeforeCommit(val transferId: String, val code: String, val retryableFallback: Boolean) : OutboundOutcome
        data class CommitAckUnconfirmed(val transferId: String) : OutboundOutcome
    }

    private class OutboundTransferState(
        val transferId: String,
        val sizeBytes: Long,
    ) {
        val readyDeferred = CompletableDeferred<Long>()
        val committedDeferred = CompletableDeferred<Long>()
        val cancelledDeferred = CompletableDeferred<String>()
        @Volatile var ackedOffset: Long = 0L
        @Volatile var disconnected: Boolean = false
        private val ackWaiters = mutableListOf<Pair<Long, CompletableDeferred<Long>>>()

        @Synchronized
        fun onAck(state: String, nextOffset: Long) {
            when (state) {
                "ready" -> if (nextOffset == 0L) readyDeferred.complete(0L) else onCancel("invalid")
                "received" -> {
                    if (nextOffset > sizeBytes) return onCancel("invalid")
                    if (nextOffset > ackedOffset) ackedOffset = nextOffset
                    val it = ackWaiters.iterator()
                    while (it.hasNext()) {
                        val (target, def) = it.next()
                        if (ackedOffset >= target) {
                            def.complete(ackedOffset)
                            it.remove()
                        }
                    }
                }
                "committed" -> {
                    if (nextOffset > ackedOffset) ackedOffset = nextOffset
                    if (nextOffset != sizeBytes) return onCancel("invalid")
                    committedDeferred.complete(nextOffset)
                    readyDeferred.complete(nextOffset)
                    ackWaiters.forEach { it.second.complete(ackedOffset) }
                    ackWaiters.clear()
                }
            }
        }

        @Synchronized
        fun onCancel(code: String) {
            if (!cancelledDeferred.isCompleted) cancelledDeferred.complete(code)
            val ex = TransferCancelledException(code)
            if (!readyDeferred.isCompleted) readyDeferred.completeExceptionally(ex)
            if (!committedDeferred.isCompleted) committedDeferred.completeExceptionally(ex)
            ackWaiters.forEach { it.second.completeExceptionally(ex) }
            ackWaiters.clear()
        }

        @Synchronized
        fun onDisconnected() {
            disconnected = true
            val ex = TransferDisconnectedException()
            if (!readyDeferred.isCompleted) readyDeferred.completeExceptionally(ex)
            if (!committedDeferred.isCompleted) committedDeferred.completeExceptionally(ex)
            ackWaiters.forEach { it.second.completeExceptionally(ex) }
            ackWaiters.clear()
        }

        suspend fun awaitAckAtLeast(targetOffset: Long, timeoutMs: Long): Long {
            val existing = synchronized(this) {
                if (ackedOffset >= targetOffset) return ackedOffset
                if (cancelledDeferred.isCompleted) throw TransferCancelledException(cancelledDeferred.getCompleted())
                if (disconnected) throw TransferDisconnectedException()
                val def = CompletableDeferred<Long>()
                ackWaiters.add(targetOffset to def)
                def
            }
            return withTimeoutOrNull(timeoutMs) { existing.await() } ?: throw TransferCancelledException("timeout")
        }
    }

    private class InboundTransferState(
        val sessionId: String,
        val domainKey: String,
        val peerDeviceId: String,
        val init: PeerDirectWire.TransferInit,
        val safeFilename: String,
        val tempFile: File,
        val output: FileOutputStream,
        val digest: MessageDigest,
        var expectedSeq: Long = 1L,
        var writtenBytes: Long = 0L,
        var verifiedSha256: Boolean = false,
        var lastActivityMs: Long,
    ) {
        var timeout: Job? = null

        fun closeAndDeleteTemp() {
            timeout?.cancel()
            runCatching { output.close() }
            runCatching { tempFile.delete() }
        }
    }

    class TransferCancelledException(val code: String) : Exception("Transfer cancelled: $code")
    class TransferDisconnectedException : Exception("Transfer session disconnected")

    /**
     * Streams a file or screenshot to [session]. Computes SHA-256 on [Dispatchers.IO] before sending `transfer.init`.
     */
    suspend fun sendStream(
        session: PeerDirectSession,
        kind: String,
        filename: String,
        mimeType: String,
        sizeBytes: Long,
        streamProvider: () -> InputStream,
        transferId: String = PeerDirectWire.generateUuidV4(),
        invocationId: String? = null,
        initReadyTimeoutMs: Long = PeerDirectContract.ROUTE_CONNECT_BUDGET_MS,
    ): OutboundOutcome {
        if (sizeBytes !in 1L..PeerDirectWire.MAX_TRANSFER_SIZE_BYTES) {
            return OutboundOutcome.FailedBeforeCommit(transferId, "invalid", retryableFallback = false)
        }
        val safeName = sanitizeFilename(filename)
            ?: return OutboundOutcome.FailedBeforeCommit(transferId, "invalid", retryableFallback = false)
        if (!isValidMimeType(mimeType)) {
            return OutboundOutcome.FailedBeforeCommit(transferId, "invalid", retryableFallback = false)
        }
        if (kind == "screenshot" && (invocationId == null || mimeType != "image/jpeg")) {
            return OutboundOutcome.FailedBeforeCommit(transferId, "invalid", retryableFallback = false)
        }

        // Pre-compute streaming SHA-256 on background dispatcher before starting the 1,200ms init-to-ready timer.
        val (actualSize, sha256Hex) = withContext(Dispatchers.IO) {
            computeStreamDigest(streamProvider)
        }
        if (actualSize != sizeBytes || actualSize !in 1L..PeerDirectWire.MAX_TRANSFER_SIZE_BYTES) {
            return OutboundOutcome.FailedBeforeCommit(transferId, "invalid", retryableFallback = false)
        }

        val mutex = outboundLockBySession.computeIfAbsent(session.sessionId) { Mutex() }
        return mutex.withLock {
            val state = OutboundTransferState(transferId, sizeBytes)
            activeOutboundBySession[session.sessionId] = state
            var commitSent = false
            try {
                val init = PeerDirectWire.TransferInit(
                    transferId = transferId,
                    kind = kind,
                    filename = safeName,
                    mimeType = mimeType,
                    sizeBytes = sizeBytes,
                    sha256 = sha256Hex,
                    invocationId = invocationId,
                )
                val readyOffset = try {
                    withTimeout(initReadyTimeoutMs.coerceAtLeast(1L)) {
                        session.sendControlFrame(init)
                        state.readyDeferred.await()
                    }
                } catch (e: TransferCancelledException) {
                    return@withLock OutboundOutcome.FailedBeforeCommit(
                        transferId = transferId,
                        code = e.code,
                        retryableFallback = e.code !in NON_FALLBACK_CANCEL_CODES,
                    )
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    runCatching { session.sendControlFrame(PeerDirectWire.TransferCancel(transferId, "timeout")) }
                    return@withLock OutboundOutcome.FailedBeforeCommit(transferId, "timeout", retryableFallback = true)
                }

                // Already committed on receiver (idempotent re-init reconciliation)
                if (state.committedDeferred.isCompleted && readyOffset == sizeBytes) {
                    return@withLock OutboundOutcome.Committed(transferId, sizeBytes, sha256Hex)
                }

                // Stream 65,536-byte chunks sequentially with max window of 4 unacked chunks.
                withContext(Dispatchers.IO) {
                    streamProvider().use { input ->
                        val buffer = ByteArray(PeerDirectWire.MAX_TRANSFER_CHUNK_BYTES)
                        var seq = 1L
                        var offset = 0L
                        val inflightEnds = ArrayDeque<Long>()

                        while (offset < sizeBytes) {
                            val toRead = minOf(buffer.size.toLong(), sizeBytes - offset).toInt()
                            val n = readChunkExactOrEof(input, buffer, toRead)
                            if (n <= 0) throw IllegalStateException("Premature EOF while streaming transfer")
                            val chunk = if (n == buffer.size) buffer.copyOf() else buffer.copyOf(n)

                            while (inflightEnds.size >= MAX_INFLIGHT_CHUNKS) {
                                val oldestEnd = inflightEnds.removeFirst()
                                state.awaitAckAtLeast(oldestEnd, stallTimeoutMs)
                            }

                            session.sendTransferChunk(
                                PeerDirectWire.BinaryFrame(
                                    kind = PeerDirectWire.BINARY_KIND_TRANSFER_CHUNK,
                                    id = transferId,
                                    seq = seq,
                                    value = offset,
                                    width = 0,
                                    height = 0,
                                    payload = chunk,
                                ),
                            )
                            offset += n.toLong()
                            seq++
                            inflightEnds.addLast(offset)
                        }

                        // Wait for cumulative received(sizeBytes) before sending transfer.commit
                        state.awaitAckAtLeast(sizeBytes, stallTimeoutMs)
                    }
                }

                // Send transfer.commit — once handed to socket write, NEVER fallback to cloud relay!
                commitSent = true
                session.sendControlFrame(PeerDirectWire.TransferCommit(transferId))
                val committedOffset = withTimeoutOrNull(stallTimeoutMs) {
                    state.committedDeferred.await()
                }
                if (committedOffset == sizeBytes) {
                    OutboundOutcome.Committed(transferId, sizeBytes, sha256Hex)
                } else {
                    OutboundOutcome.CommitAckUnconfirmed(transferId)
                }
            } catch (cancelled: CancellationException) {
                if (!commitSent) {
                    runCatching { session.sendControlFrame(PeerDirectWire.TransferCancel(transferId, "cancelled")) }
                }
                throw cancelled
            } catch (e: TransferCancelledException) {
                if (!commitSent && e.code == "timeout") {
                    runCatching { session.sendControlFrame(PeerDirectWire.TransferCancel(transferId, "timeout")) }
                }
                if (commitSent && e.code !in setOf("denied", "checksum", "no_space", "invalid", "conflict")) {
                    OutboundOutcome.CommitAckUnconfirmed(transferId)
                } else {
                    OutboundOutcome.FailedBeforeCommit(
                        transferId = transferId,
                        code = e.code,
                        retryableFallback = !commitSent && e.code !in NON_FALLBACK_CANCEL_CODES,
                    )
                }
            } catch (_: Exception) {
                if (commitSent) {
                    OutboundOutcome.CommitAckUnconfirmed(transferId)
                } else {
                    OutboundOutcome.FailedBeforeCommit(transferId, "disconnected", retryableFallback = true)
                }
            } finally {
                activeOutboundBySession.remove(session.sessionId, state)
            }
        }
    }

    suspend fun sendFile(
        session: PeerDirectSession,
        file: File,
        filename: String,
        mimeType: String,
        transferId: String = PeerDirectWire.generateUuidV4(),
        initReadyTimeoutMs: Long = PeerDirectContract.ROUTE_CONNECT_BUDGET_MS,
    ): OutboundOutcome = sendStream(
        session = session,
        kind = "file",
        filename = filename,
        mimeType = mimeType,
        sizeBytes = file.length(),
        streamProvider = { FileInputStream(file) },
        transferId = transferId,
        invocationId = null,
        initReadyTimeoutMs = initReadyTimeoutMs,
    )

    suspend fun sendScreenshotBytes(
        session: PeerDirectSession,
        jpegBytes: ByteArray,
        invocationId: String,
        filename: String = "virtual-screen.jpg",
        transferId: String = PeerDirectWire.generateUuidV4(),
        initReadyTimeoutMs: Long = PeerDirectContract.ROUTE_CONNECT_BUDGET_MS,
    ): OutboundOutcome = sendStream(
        session = session,
        kind = "screenshot",
        filename = filename,
        mimeType = "image/jpeg",
        sizeBytes = jpegBytes.size.toLong(),
        streamProvider = { jpegBytes.inputStream() },
        transferId = transferId,
        invocationId = invocationId,
        initReadyTimeoutMs = initReadyTimeoutMs,
    )

    // -------------------------------------------------------------------------
    // Inbound Frame Handlers
    // -------------------------------------------------------------------------

    suspend fun onTransferInit(session: PeerDirectSession, frame: PeerDirectWire.TransferInit) {
        val mutex = inboundLockBySession.computeIfAbsent(session.sessionId) { Mutex() }
        mutex.withLock {
            val peerId = session.peerDeviceId
            val domainKey = session.domain.storageKey
            val key = receiptKey(domainKey, peerId, frame.transferId)

            // Check 10-minute commit ledger for idempotent re-init or metadata conflict
            val existingReceipt = committedReceipt(key)
            if (existingReceipt != null) {
                val matches = existingReceipt.kind == frame.kind &&
                    existingReceipt.filename == frame.filename.trim() &&
                    existingReceipt.sizeBytes == frame.sizeBytes &&
                    existingReceipt.sha256 == frame.sha256 &&
                    existingReceipt.mimeType == frame.mimeType &&
                    existingReceipt.invocationId == frame.invocationId
                if (matches) {
                    session.sendControlFrame(
                        PeerDirectWire.TransferAck(frame.transferId, "committed", existingReceipt.sizeBytes),
                    )
                } else {
                    session.sendControlFrame(PeerDirectWire.TransferCancel(frame.transferId, "conflict"))
                }
                return@withLock
            }

            // Validate filename, MIME, and authorization
            val safeName = sanitizeFilename(frame.filename)
            if (safeName == null || !isValidMimeType(frame.mimeType)) {
                session.sendControlFrame(PeerDirectWire.TransferCancel(frame.transferId, "invalid"))
                return@withLock
            }
            val authorized = when (frame.kind) {
                "file" -> isFileReceiptAllowed(peerId)
                "screenshot" -> frame.invocationId != null && isScreenshotExpected(session, frame.invocationId)
                else -> false
            }
            if (!authorized) {
                session.sendControlFrame(PeerDirectWire.TransferCancel(frame.transferId, "denied"))
                return@withLock
            }

            // Max 1 inbound transfer per session direction
            val existingInbound = activeInboundBySession[session.sessionId]
            if (existingInbound != null) {
                if (existingInbound.init.transferId == frame.transferId) {
                    // Restart same transferId cleanly from offset 0
                    existingInbound.closeAndDeleteTemp()
                    activeInboundBySession.remove(session.sessionId)
                } else {
                    session.sendControlFrame(PeerDirectWire.TransferCancel(frame.transferId, "busy"))
                    return@withLock
                }
            }

            val freeSpace = freeSpaceProvider(tmpDir)
            if (freeSpace < frame.sizeBytes + FREE_SPACE_MARGIN_BYTES) {
                session.sendControlFrame(PeerDirectWire.TransferCancel(frame.transferId, "no_space"))
                return@withLock
            }

            val tempFile = try {
                File.createTempFile("peer-", ".part", tmpDir)
            } catch (_: java.io.IOException) {
                session.sendControlFrame(PeerDirectWire.TransferCancel(frame.transferId, "no_space"))
                return@withLock
            }
            val output = FileOutputStream(tempFile)
            val state = InboundTransferState(
                sessionId = session.sessionId,
                domainKey = domainKey,
                peerDeviceId = peerId,
                init = frame,
                safeFilename = safeName,
                tempFile = tempFile,
                output = output,
                digest = MessageDigest.getInstance("SHA-256"),
                lastActivityMs = nowMs(),
            )
            activeInboundBySession[session.sessionId] = state
            state.timeout = CoroutineScope(currentCoroutineContext()).launch {
                var remaining = stallTimeoutMs
                while (remaining > 0) {
                    delay(remaining)
                    mutex.withLock {
                        if (activeInboundBySession[session.sessionId] !== state) return@launch
                        remaining = stallTimeoutMs - (nowMs() - state.lastActivityMs)
                        if (remaining <= 0) {
                            state.timeout = null
                            abortInboundLocked(session, state, "timeout")
                        }
                    }
                }
            }
            session.sendControlFrame(PeerDirectWire.TransferAck(frame.transferId, "ready", 0L))
        }
    }

    suspend fun onTransferChunk(session: PeerDirectSession, frame: PeerDirectWire.BinaryFrame) {
        val mutex = inboundLockBySession.computeIfAbsent(session.sessionId) { Mutex() }
        mutex.withLock {
            val state = activeInboundBySession[session.sessionId]
            if (state == null || state.init.transferId != frame.id) {
                // Unknown or cross-session transferId
                session.sendControlFrame(PeerDirectWire.TransferCancel(frame.id, "invalid"))
                return@withLock
            }
            val now = nowMs()
            if (now - state.lastActivityMs > stallTimeoutMs) {
                abortInboundLocked(session, state, "timeout")
                return@withLock
            }
            if (frame.seq != state.expectedSeq ||
                frame.value != state.writtenBytes ||
                frame.payload.size.toLong() != minOf(PeerDirectWire.MAX_TRANSFER_CHUNK_BYTES.toLong(), state.init.sizeBytes - state.writtenBytes)
            ) {
                abortInboundLocked(session, state, "invalid")
                return@withLock
            }

            try {
                withContext(Dispatchers.IO) {
                    state.output.write(frame.payload)
                }
            } catch (_: Exception) {
                abortInboundLocked(session, state, "no_space")
                return@withLock
            }

            state.digest.update(frame.payload)
            state.writtenBytes += frame.payload.size.toLong()
            state.expectedSeq++
            state.lastActivityMs = now

            if (state.writtenBytes == state.init.sizeBytes) {
                withContext(Dispatchers.IO) {
                    runCatching { state.output.flush() }
                }
                val actualHex = state.digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                if (actualHex != state.init.sha256) {
                    abortInboundLocked(session, state, "checksum")
                    return@withLock
                }
                state.verifiedSha256 = true
            }

            session.sendControlFrame(
                PeerDirectWire.TransferAck(state.init.transferId, "received", state.writtenBytes),
            )
        }
    }

    suspend fun onTransferCommit(session: PeerDirectSession, frame: PeerDirectWire.TransferCommit) {
        val mutex = inboundLockBySession.computeIfAbsent(session.sessionId) { Mutex() }
        mutex.withLock {
            val peerId = session.peerDeviceId
            val domainKey = session.domain.storageKey
            val key = receiptKey(domainKey, peerId, frame.transferId)

            val existing = committedReceipt(key)
            if (existing != null) {
                session.sendControlFrame(
                    PeerDirectWire.TransferAck(frame.transferId, "committed", existing.sizeBytes),
                )
                return@withLock
            }

            val state = activeInboundBySession[session.sessionId]
            if (state == null || state.init.transferId != frame.transferId) {
                session.sendControlFrame(PeerDirectWire.TransferCancel(frame.transferId, "invalid"))
                return@withLock
            }
            if (state.writtenBytes != state.init.sizeBytes || !state.verifiedSha256) {
                abortInboundLocked(session, state, "invalid")
                return@withLock
            }

            // Re-check authorization before committing to final storage
            val authorized = when (state.init.kind) {
                "file" -> isFileReceiptAllowed(peerId)
                "screenshot" -> state.init.invocationId != null && isScreenshotExpected(session, state.init.invocationId)
                else -> false
            }
            if (!authorized) {
                abortInboundLocked(session, state, "denied")
                return@withLock
            }

            val receipt = CommittedReceipt(
                domainKey, peerId, frame.transferId, state.init.kind, state.safeFilename,
                state.init.mimeType, state.init.sizeBytes, state.init.sha256, state.init.invocationId, nowMs(),
            )
            val root = if (state.init.kind == "screenshot") screenshotsDir else filesDir
            val destination = receiptDir(root, key)
            val staged = File(tmpDir, state.tempFile.name + ".commit")
            try {
                state.output.fd.sync()
                state.output.close()
                if (!staged.mkdir() || !state.tempFile.renameTo(File(staged, "payload"))) throw java.io.IOException()
                File(staged, "receipt.json").writeText(MacGatewayWireJson.encodeToString(receipt))
                if (!staged.renameTo(destination)) throw java.io.IOException()
            } catch (_: java.io.IOException) {
                staged.deleteRecursively()
                abortInboundLocked(session, state, if (destination.exists()) "conflict" else "no_space")
                return@withLock
            }
            state.timeout?.cancel()
            activeInboundBySession.remove(session.sessionId, state)
            val transferRecord = receipt.transfer(destination)
            synchronized(ledgerLock) {
                committedLedger[key] = receipt
            }
            if (state.init.kind == "screenshot" && state.init.invocationId != null) {
                screenshotByInvocation["${state.init.invocationId}:${frame.transferId}"] = transferRecord
            }

            onTransferCommitted(transferRecord)
            session.sendControlFrame(
                PeerDirectWire.TransferAck(frame.transferId, "committed", state.init.sizeBytes),
            )
        }
    }

    fun onTransferAck(session: PeerDirectSession, frame: PeerDirectWire.TransferAck) {
        val out = activeOutboundBySession[session.sessionId] ?: return
        if (out.transferId == frame.transferId) {
            out.onAck(frame.state, frame.nextOffset)
        }
    }

    suspend fun onTransferCancel(session: PeerDirectSession, frame: PeerDirectWire.TransferCancel) {
        activeOutboundBySession[session.sessionId]?.let { out ->
            if (out.transferId == frame.transferId) out.onCancel(frame.code)
        }
        val mutex = inboundLockBySession.computeIfAbsent(session.sessionId) { Mutex() }
        mutex.withLock {
            val inbound = activeInboundBySession[session.sessionId]
            if (inbound != null && inbound.init.transferId == frame.transferId) {
                inbound.closeAndDeleteTemp()
                activeInboundBySession.remove(session.sessionId, inbound)
            }
        }
    }

    /**
     * Cleans up any uncommitted temp files when a session disconnects (NEVER publishes partial files).
     */
    suspend fun onSessionClosed(sessionId: String) {
        activeOutboundBySession.remove(sessionId)?.onDisconnected()
        val mutex = inboundLockBySession.remove(sessionId)
        if (mutex != null) {
            mutex.withLock {
                activeInboundBySession.remove(sessionId)?.closeAndDeleteTemp()
            }
        } else {
            activeInboundBySession.remove(sessionId)?.closeAndDeleteTemp()
        }
        outboundLockBySession.remove(sessionId)
    }

    fun consumeCommittedScreenshot(invocationId: String, transferId: String): CommittedInboundTransfer? =
        screenshotByInvocation.remove("$invocationId:$transferId")

    fun peekCommittedScreenshot(invocationId: String, transferId: String): CommittedInboundTransfer? =
        screenshotByInvocation["$invocationId:$transferId"]

    private suspend fun abortInboundLocked(
        session: PeerDirectSession,
        state: InboundTransferState,
        code: String,
    ) {
        state.closeAndDeleteTemp()
        activeInboundBySession.remove(session.sessionId, state)
        runCatching { session.sendControlFrame(PeerDirectWire.TransferCancel(state.init.transferId, code)) }
    }

    private fun pruneExpiredReceiptsLocked() {
        val now = nowMs()
        val it = committedLedger.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.committedAtMs >= commitRetentionMs) {
                it.remove()
            }
        }
        if (lastDiskPruneMs == Long.MIN_VALUE || now - lastDiskPruneMs >= commitRetentionMs) {
            lastDiskPruneMs = now
            pruneExpiredDirLocked(screenshotsDir, now, commitRetentionMs)
            pruneExpiredDirLocked(filesDir, now, INBOX_RETENTION_MS)
        }
    }

    private fun pruneExpiredDirLocked(root: File, now: Long, maxAgeMs: Long) {
        root.listFiles().orEmpty().forEach { dir ->
            if (!dir.isDirectory) return@forEach
            val receipt = readReceipt(dir)
            if (receipt != null && now - receipt.committedAtMs >= maxAgeMs) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    private fun receiptKey(domainKey: String, peerId: String, transferId: String): String =
        "$domainKey|$peerId|$transferId"

    companion object {
        private const val MAX_INFLIGHT_CHUNKS = 4
        private const val INBOX_RETENTION_MS = 86_400_000L
        private const val FREE_SPACE_MARGIN_BYTES = 16L * 1024L * 1024L
        private val MIME_REGEX = Regex("^[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+$")
        private val NON_FALLBACK_CANCEL_CODES = setOf("denied", "checksum", "no_space", "conflict", "invalid", "cancelled")

        fun sanitizeFilename(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 200) return null
            if ('/' in trimmed || '\\' in trimmed || trimmed == "." || trimmed == "..") return null
            if (trimmed.any { it.isISOControl() || it == '\u0000' }) return null
            return trimmed
        }

        fun isValidMimeType(mime: String): Boolean {
            val trimmed = mime.trim()
            return trimmed.length in 3..128 && MIME_REGEX.matches(trimmed)
        }

        fun computeStreamDigest(streamProvider: () -> InputStream): Pair<Long, String> {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val buf = ByteArray(65_536)
            streamProvider().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buf, 0, n)
                    total += n.toLong()
                    if (total > PeerDirectWire.MAX_TRANSFER_SIZE_BYTES) {
                        throw IllegalArgumentException("File exceeds 512 MiB limit")
                    }
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            return total to hex
        }

        private fun readChunkExactOrEof(input: InputStream, buf: ByteArray, limit: Int): Int {
            var total = 0
            while (total < limit) {
                val n = input.read(buf, total, limit - total)
                if (n < 0) break
                total += n
            }
            return total
        }
    }
}
