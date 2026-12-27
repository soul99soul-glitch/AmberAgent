package app.amber.feature.macgateway

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.data.db.entity.MemoryEntity
import app.amber.core.memory.model.MemoryCandidate
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.memory.prompt.MemoryPromptBuilder
import app.amber.feature.bot.SpecialistBotStore
import kotlinx.coroutines.flow.first
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Targeted JVM tests for `C-MEM-V1` bidirectional memory sync (`MemoryCloudSyncCoordinator`,
 * `MacGatewayClient` `/v2/memory/changes` + `/v2/memory/batch`, and `memoryRev` hint parsing).
 *
 * Covers:
 * - `duplicate` canonicalUid remapping & collision merge
 * - `conflict` overwrite with server `current`
 * - Tombstone sync (local delete -> push delete -> 30-day purge; remote delete -> local tombstone)
 * - Anti-loop invariant I2 (`fromSync` does not set `dirty`, does not invoke local mutation listener)
 * - Scope/privacy filter I6 (`localOnly`, sensitive content, `short_term`, `topic`, Hub isolated agent never uploaded)
 * - `resetRequired` full-pull recovery and re-push of unknown local records
 * - Local CAS `MemoryEntity.revision` isolation across all sync paths
 * - `rejected` clears `dirty`, network failure preserves `dirty`, batch chunking (<=50 ops / <=128 KiB)
 * - Backward-compatible `memoryRev` decoding in `/v1/status` and `CloudDialogueEventsPage`
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryCloudSyncTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()

    private suspend fun enabledState(gateway: String) =
        InMemoryMemorySyncStateStore().apply { setEnabledFor(gateway, true) }

    private fun newRepository(db: AppDatabase): MemoryRepository =
        MemoryRepository(
            memoryDAO = db.memoryDao(),
            candidateDAO = db.memoryCandidateDao(),
            eventDAO = db.memoryEventDao(),
            appDatabase = db,
        )

    private data class RecordedBatch(
        val rawBody: String,
        val request: MemoryBatchRequestDto,
    )

    private class FakeMemorySyncServer(
        private val batchHandler: (MemoryBatchRequestDto) -> Pair<Int, String> = {
            200 to MemorySyncWireJson.encodeToString(
                MemoryBatchResponseDto.serializer(),
                MemoryBatchResponseDto(results = emptyList(), memoryRev = 0L),
            )
        },
        private val changesHandler: (since: Long, limit: Int) -> Pair<Int, String> = { since, _ ->
            200 to MemorySyncWireJson.encodeToString(
                MemoryChangesResponseDto.serializer(),
                MemoryChangesResponseDto(items = emptyList(), nextRev = since, hasMore = false, resetRequired = false),
            )
        },
    ) : AutoCloseable {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val batches = CopyOnWriteArrayList<RecordedBatch>()
        val changesQueries = CopyOnWriteArrayList<Pair<Long, Int>>()
        val failNetwork = AtomicBoolean(false)

        private fun isBotAgent(id: String) = id.startsWith("bot:") && id.removePrefix("bot:").isNotBlank()

        init {
            server.createContext("/v2/memory/batch") { exchange ->
                val raw = exchange.requestBody.bufferedReader().readText()
                if (failNetwork.get()) {
                    exchange.close()
                    return@createContext
                }
                val parsed = MemorySyncWireJson.decodeFromString(MemoryBatchRequestDto.serializer(), raw)
                batches += RecordedBatch(raw, parsed)
                val invalid = parsed.ops.mapNotNull { it.record?.agentId }.any { it != "global" && !isBotAgent(it) }
                val (code, payload) = if (invalid) 400 to """{"error":"agent_scope_forbidden"}""" else batchHandler(parsed)
                val bytes = payload.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.createContext("/v2/memory/changes") { exchange ->
                if (failNetwork.get()) {
                    exchange.close()
                    return@createContext
                }
                val params = exchange.requestURI.rawQuery.orEmpty()
                    .split('&')
                    .filter { it.isNotBlank() }
                    .associate {
                        val idx = it.indexOf('=')
                        if (idx < 0) it to "" else it.substring(0, idx) to it.substring(idx + 1)
                    }
                val since = params["since"]?.toLongOrNull() ?: 0L
                val limit = params["limit"]?.toIntOrNull() ?: 200
                changesQueries += since to limit
                val (code, payload) = changesHandler(since, limit)
                val bytes = payload.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        fun client(): MacGatewayClient = MacGatewayClient(
            addrs = listOf("127.0.0.1"),
            port = server.address.port,
            fingerprint = "unused",
            token = "tok",
            scheme = "http",
        )

        override fun close() {
            server.stop(0)
        }
    }

    @Test
    fun editsCannotPromotePrivateDataUnlessLocalOnlyIsExplicitlyCleared() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        try {
            for ((scope, content) in listOf(MemoryScope.SHORT_TERM to "fleeting", MemoryScope.LONG_TERM to "密码是私密的")) {
                val row = repo.addMemory(scope, MemoryKind.NOTE, content)
                val patch = app.amber.core.memory.store.MemoryToolChange(row.id, null,
                    content = "ordinary $scope", scope = MemoryScope.LONG_TERM)
                val result = repo.changeForTool(patch, MemoryRepository.GLOBAL_MEMORY_ID, true)
                assertEquals("local_only", result.sync)
                val local = db.memoryDao().getMemoryById(row.id)!!
                assertTrue(local.localOnly)
                assertNull(local.uid)
                assertFalse(local.dirty)
                assertEquals("pending", repo.changeForTool(patch.copy(localOnly = false), MemoryRepository.GLOBAL_MEMORY_ID, true).sync)
            }
        } finally { db.close() }
    }

    @Test
    fun archivedShortTermRecordStaysPrivateAndRepeatedArchiveIsIdempotent() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        try {
            val row = repo.addMemory(MemoryScope.SHORT_TERM, MemoryKind.NOTE, "short")
            suspend fun change(archive: Boolean) = repo.changeForTool(
                app.amber.core.memory.store.MemoryToolChange(row.id, null, archived = archive),
                MemoryRepository.GLOBAL_MEMORY_ID, true)
            val archived = change(true).memory!!
            assertTrue(archived.localOnly)
            assertEquals(archived.revision, change(true).memory!!.revision)
            assertTrue(change(false).memory!!.localOnly)
        } finally { db.close() }
    }

    @Test
    fun rejectedEditIsFailedAndRetryUsesLastAcceptedRevision() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = FakeMemorySyncServer(batchHandler = { batch ->
            val results = batch.ops.map { MemoryBatchResultItemDto(it.opId, it.uid, "rejected", 0) }
            200 to MemorySyncWireJson.encodeToString(MemoryBatchResponseDto(results, 8))
        })
        try {
            val state = enabledState("gw")
            val target = MemorySyncTarget("gw", "android", server.client(), "Android")
            val sync = MemoryCloudSyncCoordinator(repo, state, scope, { target }, debounceMs = 60_000L)
            val row = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "first")
            repo.markPushResultApplied(db.memoryDao().getMemoryById(row.id)!!, 8L)
            suspend fun edit(content: String) = repo.changeForTool(
                app.amber.core.memory.store.MemoryToolChange(row.id, null, content = content),
                MemoryRepository.GLOBAL_MEMORY_ID, true)
            assertEquals("pending", edit("second").sync)
            assertTrue(sync.syncMemory())
            assertEquals("failed", edit("second").sync)
            assertFalse(db.memoryDao().getMemoryById(row.id)!!.dirty)
            assertEquals("pending", edit("third").sync)
            assertTrue(sync.syncMemory())
            assertEquals(listOf(8L, 8L), server.batches.map { it.request.ops.single().baseRev })
        } finally { scope.cancel(); server.close(); db.close() }
    }

    @Test
    fun toolArchiveAndRestoreUseUpsertsOnlyWhenEnabled() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val state = InMemoryMemorySyncStateStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = FakeMemorySyncServer(batchHandler = { batch ->
            val results = batch.ops.map { MemoryBatchResultItemDto(it.opId, it.uid, "applied", it.baseRev + 1) }
            200 to MemorySyncWireJson.encodeToString(MemoryBatchResponseDto(results, 2))
        })
        try {
            val target = MemorySyncTarget("gw", "android", server.client(), "Android")
            val sync = MemoryCloudSyncCoordinator(repo, state, scope, { target }, debounceMs = 60_000L)
            val row = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "portable fact")
            suspend fun change(archive: Boolean) = repo.changeForTool(
                app.amber.core.memory.store.MemoryToolChange(row.id, null, archived = archive),
                MemoryRepository.GLOBAL_MEMORY_ID, state.isEnabledFor("gw"),
            )
            assertEquals("disabled", change(true).sync)
            assertFalse(sync.syncMemory())
            assertTrue(server.batches.isEmpty() && server.changesQueries.isEmpty())
            state.setEnabledFor("gw", true)
            assertTrue(sync.syncMemory())
            assertEquals("synced", change(true).sync)
            assertEquals("pending", change(false).sync)
            assertTrue(sync.syncMemory())
            val ops = server.batches.map { it.request.ops.single() }
            assertEquals(listOf(true, false), ops.map { it.record?.archived })
            assertTrue(ops.all { it.op == "upsert" && it.uid == row.uid && it.record?.deleted == false })
        } finally {
            scope.cancel()
            server.close()
            db.close()
        }
    }

    @Test
    fun fullSnapshotPreservesPeerAndBotScopeAcrossReplayAndTombstones() = runBlocking {
        val db = openInMemoryDb()
        val bots = SpecialistBotStore()
        val bot = bots.create("校对", "校对文稿")
        val repo = MemoryRepository(db.memoryDao(), db.memoryCandidateDao(), db.memoryEventDao(), db, specialistBots = bots)
        val state = InMemoryMemorySyncStateStore()
        assertFalse(state.isEnabledFor("gw"))
        state.setEnabledFor("gw", true)
        state.setCursor("gw", 66)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val legacy = MemorySyncWireJson.decodeFromString<SyncMemoryDto>(
            """{"uid":"old","kind":"note","scope":"core","content":"legacy"}""")
        assertEquals("global", legacy.agentId)
        assertEquals("", legacy.originDeviceName)
        val base = legacy.copy(uid = "peer", rev = 7, originDeviceId = "ios", originDeviceName = "iPhone", content = "常用 笔记")
        val snapshot = listOf(
            base, base.copy(uid = "same", content = " 常用  笔记 "),
            base.copy(uid = "other", originDeviceId = "mac", originDeviceName = "Mac"),
            base.copy(uid = "self", originDeviceId = "android", content = "本机事实"),
            base.copy(uid = "bot", agentId = "bot:${bot.id}", content = "专职记忆"),
            base.copy(uid = "gone", deleted = true), base.copy(uid = "gone", rev = 6),
        )
        val server = FakeMemorySyncServer(
            batchHandler = { batch ->
                val results = batch.ops.map { MemoryBatchResultItemDto(it.opId, it.uid, "applied", 5) }
                200 to MemorySyncWireJson.encodeToString(MemoryBatchResponseDto(results, 5))
            },
            changesHandler = { _, _ -> 200 to MemorySyncWireJson.encodeToString(MemoryChangesResponseDto(snapshot, 7)) },
        )
        try {
            val local = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "本地文稿", sourceConversationId = bot.conversationId)
            assertEquals("bot:${bot.id}", local.assistantId)
            val target = MemorySyncTarget("gw", "android", server.client(), "小米")
            val coordinator = MemoryCloudSyncCoordinator(repo, state, scope, { target })
            assertTrue(coordinator.syncMemory())
            assertTrue(coordinator.syncMemory())
            assertEquals(listOf(0L, 7L), server.changesQueries.map { it.first })
            val sent = server.batches.single().request.ops.single().record!!
            assertEquals("bot:${bot.id}", sent.agentId)
            assertEquals("小米", sent.originDeviceName)
            val shared = repo.getActiveRecords(setOf(MemoryScope.CORE))
            assertEquals(3, shared.size)
            val prompt = MemoryPromptBuilder.buildMemoryContext(shared)
            assertTrue(prompt.contains("[来自 iPhone 分身] 常用 笔记"))
            assertTrue(prompt.contains("[来自 Mac 分身] 常用 笔记"))
            assertTrue(prompt.contains("以本机最新事实为准"))
            assertFalse(prompt.contains("专职记忆"))
            assertNull(shared.single { it.uid == "self" }.originDeviceName)
            assertTrue(repo.recordsForConversation(setOf(MemoryScope.CORE), System.currentTimeMillis(), bot.conversationId)
                .any { it.content == "专职记忆" })
            val scoped = repo.getMemoryByUidIncludingDeleted("bot")!!
            assertTrue(runCatching {
                repo.updateContentCas(scoped.id, "错写", scoped.revision, toolBucket = "bot:other")
            }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching {
                repo.deleteMemoryCas(scoped.id, scoped.revision, toolBucket = MemoryRepository.GLOBAL_MEMORY_ID)
            }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(scoped, repo.getMemoryByUidIncludingDeleted("bot"))
            assertTrue(repo.getGlobalMemoriesFlow().first().any { it.originDeviceName == "iPhone" })
            assertTrue(repo.getMemoryByUidIncludingDeleted("gone")!!.deleted)
            assertFalse(repo.hasDirtyMemories())
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun botWritesCandidatesAndSelfEchoStayInTheirOriginalBucket() = runBlocking {
        val db = openInMemoryDb()
        try {
            val bots = SpecialistBotStore()
            val bot = bots.create("文编", "编辑")
            val other = bots.create("翻译", "翻译")
            val repo = MemoryRepository(db.memoryDao(), db.memoryCandidateDao(), db.memoryEventDao(), db, specialistBots = bots)
            val owner = "bot:${bot.id}"
            val created = listOf(MemoryRepository.TRIGGER_TOOL, MemoryRepository.TRIGGER_AUTO_EXTRACTION).map {
                repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, it, sourceConversationId = bot.conversationId, sourceTrigger = it)
            }
            val candidate = MemoryCandidate(content = "候选", scope = MemoryScope.CORE, kind = MemoryKind.NOTE,
                sourceConversationId = bot.conversationId)
            repo.addCandidate(candidate)
            val records = created + requireNotNull(repo.acceptCandidate(candidate.id))
            assertTrue(records.all { it.assistantId == owner })
            val sent = repo.getDirtyMemories().first()
            repo.applyRemoteMemoryFromSync(sent.uid!!, 4, sent.scope, sent.kind, sent.content,
                false, false, false, null, 1f, 1, 2, expectedPush = sent, pushAccepted = true,
                agentId = owner, originDeviceId = "")
            val scopes = MemoryScope.entries.toSet()
            assertEquals(records.map { it.id }.toSet(), repo.recordsForConversation(scopes, 3, bot.conversationId).map { it.id }.toSet())
            assertTrue(repo.getActiveRecords(scopes).isEmpty())
            assertTrue(repo.recordsForConversation(scopes, 3, other.conversationId).isEmpty())
            for (caller in listOf(MemoryRepository.GLOBAL_MEMORY_ID, "bot:${other.id}")) {
                assertTrue(runCatching { repo.updateContentCas(sent.id, "越界", sent.revision, toolBucket = caller) }
                    .exceptionOrNull() is IllegalArgumentException)
                assertTrue(runCatching { repo.deleteMemoryCas(sent.id, sent.revision, toolBucket = caller) }
                    .exceptionOrNull() is IllegalArgumentException)
            }
            assertEquals(sent.content, repo.getMemoryById(sent.id)!!.content)
        } finally {
            db.close()
        }
    }

    @Test
    fun localContentEditsDropPeerBadgeAndSendLocalIdentity() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = FakeMemorySyncServer(batchHandler = { batch ->
            val results = batch.ops.map { MemoryBatchResultItemDto(it.opId, it.uid, "applied", 8) }
            200 to MemorySyncWireJson.encodeToString(MemoryBatchResponseDto(results, 8))
        })
        try {
            for (uid in listOf("tool", "settings")) {
                repo.applyRemoteMemoryFromSync(uid, 7, "core", "note", "原文", false, false, false,
                    null, 1f, 1, 2, originDeviceId = "ios", originDeviceName = "iPhone")
                val row = repo.getMemoryByUidIncludingDeleted(uid)!!
                val before = repo.getMemoryById(row.id)!!
                assertEquals("iPhone", before.originDeviceName)
                val after = if (uid == "tool") repo.updateContentCas(row.id, "新内容", row.revision).memory
                    else repo.updateMemoryCas(before.copy(content = "新内容")).memory
                assertNull(after.originDeviceName)
                assertNull(repo.getMemoryById(row.id)!!.originDeviceName)
            }
            val target = MemorySyncTarget("gw", "local", server.client(), "小米")
            val sync = MemoryCloudSyncCoordinator(repo, enabledState("gw"), scope, { target })
            assertTrue(sync.syncMemory())
            val uploaded = server.batches.single().request.ops.map { it.record!! }
            assertEquals(2, uploaded.size)
            assertTrue(uploaded.all { it.originDeviceId == "local" && it.originDeviceName == "小米" })
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun duplicateRemapsUidConflictOverwritesAndPreservesLocalRevisionAndAntiLoopI2() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val stateStore = enabledState("gw-1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val dupLocal = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.USER, "User lives in Shanghai")
        val dupAfterEdit = repo.updateContentCas(dupLocal.id, "User lives in Shanghai Pudong", expectedRevision = 1L)
        assertEquals(2L, dupAfterEdit.memory.revision)

        val conflictLocal = repo.addMemory(MemoryScope.CORE, MemoryKind.FEEDBACK, "Local draft preference")
        val conflictAfterEdit = repo.updateContentCas(conflictLocal.id, "Local edited preference", expectedRevision = 1L)
        val conflictAfterEdit2 = repo.updateContentCas(conflictLocal.id, "Local edited preference v2", expectedRevision = 2L)
        assertEquals(3L, conflictAfterEdit2.memory.revision)

        val rejectedLocal = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "Placeholder secret rejected by server")

        val server = FakeMemorySyncServer(
            batchHandler = { req ->
                val results = req.ops.map { op ->
                    when (op.uid) {
                        dupLocal.uid -> MemoryBatchResultItemDto(
                            opId = op.opId,
                            uid = op.uid,
                            status = "duplicate",
                            rev = 11L,
                            canonicalUid = "canonical-uid-shanghai",
                            current = op.record!!.copy(
                                uid = "canonical-uid-shanghai", rev = 11L, pinned = true, confidence = 0.98f,
                            ),
                        )
                        conflictLocal.uid -> MemoryBatchResultItemDto(
                            opId = op.opId,
                            uid = op.uid,
                            status = "conflict",
                            rev = 12L,
                            current = SyncMemoryDto(
                                uid = op.uid,
                                rev = 12L,
                                scope = "core",
                                kind = "feedback",
                                content = "Cloud authoritative preference",
                                pinned = true,
                                archived = false,
                                deleted = false,
                                confidence = 0.95f,
                                createdAtMs = 1_000L,
                                updatedAtMs = 9_999L,
                                originDeviceId = "ios-1",
                            ),
                        )
                        rejectedLocal.uid -> MemoryBatchResultItemDto(
                            opId = op.opId,
                            uid = op.uid,
                            status = "rejected",
                            rev = 12L,
                            reason = "placeholder_credential_rejected",
                        )
                        else -> MemoryBatchResultItemDto(opId = op.opId, uid = op.uid, status = "applied", rev = 13L)
                    }
                }
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(),
                    MemoryBatchResponseDto(results = results, memoryRev = 12L),
                )
            },
            changesHandler = { _, _ ->
                200 to MemorySyncWireJson.encodeToString(
                    MemoryChangesResponseDto.serializer(),
                    MemoryChangesResponseDto(
                        items = listOf(
                            SyncMemoryDto(
                                uid = "remote-pulled-uid",
                                rev = 14L,
                                scope = "long_term",
                                kind = "project",
                                content = "Working on Amber fusion",
                                pinned = false,
                                archived = false,
                                deleted = false,
                                confidence = 1.0f,
                                createdAtMs = 5_000L,
                                updatedAtMs = 6_000L,
                                originDeviceId = "mac-1",
                            ),
                        ),
                        nextRev = 14L,
                        hasMore = false,
                        resetRequired = false,
                    ),
                )
            },
        )

        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(
                repository = repo,
                stateStore = stateStore,
                scope = scope,
                targetProvider = { MemorySyncTarget("gw-1", "android-1", client) },
                debounceMs = 0L,
            )

            // Replace local listener with a counter to verify I2: sync writes MUST NOT trigger it!
            val localListenerCalls = AtomicInteger(0)
            repo.setLocalMutationListener { localListenerCalls.incrementAndGet() }

            assertTrue(coordinator.syncMemory("manual"))

            // 1. I2 anti-loop: fromSync writes must not trigger local mutation listener or leave dirty rows
            assertEquals(0, localListenerCalls.get())
            assertFalse(repo.hasDirtyMemories())

            // 2. duplicate: uid remapped to canonicalUid, syncedRev=11, local CAS revision stays 2!
            assertNull(repo.getMemoryByUidIncludingDeleted(dupLocal.uid!!))
            val dupResolved = repo.getMemoryByUidIncludingDeleted("canonical-uid-shanghai")
            assertNotNull(dupResolved)
            assertEquals(dupLocal.id, dupResolved!!.id)
            assertEquals(11L, dupResolved.syncedRev)
            assertEquals(2L, dupResolved.revision)
            assertFalse(dupResolved.dirty)
            assertTrue(dupResolved.pinned)
            assertEquals(0.98f, dupResolved.confidence, 0.0001f)

            // 3. conflict: overwritten by cloud current, syncedRev=12, local CAS revision stays 3!
            val conflictResolved = repo.getMemoryByUidIncludingDeleted(conflictLocal.uid!!)!!
            assertEquals("Cloud authoritative preference", conflictResolved.content)
            assertTrue(conflictResolved.pinned)
            assertEquals(12L, conflictResolved.syncedRev)
            assertEquals(3L, conflictResolved.revision)
            assertFalse(conflictResolved.dirty)

            // 4. rejected: dirty cleared to prevent retry loop, revision unchanged
            val rejectedRow = repo.getMemoryByUidIncludingDeleted(rejectedLocal.uid!!)!!
            assertFalse(rejectedRow.dirty)
            assertEquals(1L, rejectedRow.revision)

            // 5. pulled remote record inserted with dirty=false, syncedRev=14
            val pulled = repo.getMemoryByUidIncludingDeleted("remote-pulled-uid")!!
            assertEquals("Working on Amber fusion", pulled.content)
            assertEquals(MemoryRepository.LONG_TERM_MEMORY_ID, pulled.assistantId)
            assertEquals(14L, pulled.syncedRev)
            assertFalse(pulled.dirty)
            assertEquals(14L, stateStore.cursorFor("gw-1"))

            // 6. Steady-state hint <= cursor issues zero HTTP requests
            val batchesBefore = server.batches.size
            val changesBefore = server.changesQueries.size
            coordinator.onRemoteMemoryRev(14L, source = client)
            assertEquals(batchesBefore, server.batches.size)
            assertEquals(changesBefore, server.changesQueries.size)
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun localOnlySensitiveShortTermTopicAndHubIsolatedAreNeverUploaded() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val stateStore = enabledState("gw-1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Allowed record
        val eligible = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.USER, "Drinks oat milk latte")
        // Local-only record (must NOT upload)
        repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "Local only personal diary", localOnly = true)
        // Sensitive content (hits MemoryContentSafety: "身份证" / "password")
        repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "我的身份证号是 110101199001011234")
        repo.addMemory(MemoryScope.CORE, MemoryKind.REFERENCE, "wifi password is hunter2")
        // Disallowed scope: short_term
        repo.addMemory(MemoryScope.SHORT_TERM, MemoryKind.PROJECT, "Working on PR today")
        // Disallowed kind: topic
        repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.TOPIC, "Synthesized topic summary")
        // Disallowed Hub-isolated agentId (I6)
        db.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = "hub-isolated-work",
                content = "Hub secret project detail",
                scope = MemoryScope.LONG_TERM.wireName,
                kind = MemoryKind.PROJECT.wireName,
                uid = "hub-uid-1",
                dirty = true,
            ),
        )

        val server = FakeMemorySyncServer(
            batchHandler = { req ->
                val results = req.ops.map { op ->
                    MemoryBatchResultItemDto(opId = op.opId, uid = op.uid, status = "applied", rev = 3L)
                }
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(),
                    MemoryBatchResponseDto(results = results, memoryRev = 3L),
                )
            },
        )

        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(
                repository = repo,
                stateStore = stateStore,
                scope = scope,
                targetProvider = { MemorySyncTarget("gw-1", "android-1", client) },
                debounceMs = 0L,
            )

            assertTrue(coordinator.syncMemory("manual"))
            assertEquals(1, server.batches.size)
            val pushedOps = server.batches.single().request.ops
            assertEquals(1, pushedOps.size)
            assertEquals(eligible.uid, pushedOps.single().uid)
            assertEquals("Drinks oat milk latte", pushedOps.single().record?.content)
            assertEquals("android-1", pushedOps.single().record?.originDeviceId)
            assertFalse(repo.hasDirtyMemories())
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun tombstoneSyncPushesDeletePullsRemoteDeleteAndPurgesAfter30Days() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val stateStore = enabledState("gw-1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clockMs = AtomicLong(1_700_000_000_000L)

        // Seed 2 already-synced records
        val localDeleteTarget = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.USER, "Will be deleted locally")
        val remoteDeleteTarget = repo.addMemory(MemoryScope.CORE, MemoryKind.ROUTINE, "Will be deleted remotely")
        val revRef = AtomicLong(10L)
        val emitRemoteDelete = AtomicBoolean(false)

        val server = FakeMemorySyncServer(
            batchHandler = { req ->
                val results = req.ops.map { op ->
                    val next = revRef.incrementAndGet()
                    MemoryBatchResultItemDto(opId = op.opId, uid = op.uid, status = "applied", rev = next)
                }
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(),
                    MemoryBatchResponseDto(results = results, memoryRev = revRef.get()),
                )
            },
            changesHandler = { since, _ ->
                if (emitRemoteDelete.get() && since < 30L) {
                    200 to MemorySyncWireJson.encodeToString(
                        MemoryChangesResponseDto.serializer(),
                        MemoryChangesResponseDto(
                            items = listOf(
                                SyncMemoryDto(
                                    uid = remoteDeleteTarget.uid!!,
                                    rev = 30L,
                                    scope = "core",
                                    kind = "routine",
                                    content = "Will be deleted remotely",
                                    deleted = true,
                                    createdAtMs = 1_000L,
                                    updatedAtMs = clockMs.get(),
                                    originDeviceId = "ios-1",
                                ),
                            ),
                            nextRev = 30L,
                            hasMore = false,
                        ),
                    )
                } else {
                    200 to MemorySyncWireJson.encodeToString(
                        MemoryChangesResponseDto.serializer(),
                        MemoryChangesResponseDto(items = emptyList(), nextRev = since, hasMore = false),
                    )
                }
            },
        )

        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(
                repository = repo,
                stateStore = stateStore,
                scope = scope,
                targetProvider = { MemorySyncTarget("gw-1", "android-1", client) },
                debounceMs = 0L,
                nowMs = { clockMs.get() },
            )

            repo.setLocalMutationListener(null) // Each sync boundary in this retention test is explicit.

            // Initial sync pushes both upserts
            assertTrue(coordinator.syncMemory("initial"))
            val syncedBeforeDelete = repo.getMemoryByUidIncludingDeleted(localDeleteTarget.uid!!)!!
            assertTrue(syncedBeforeDelete.syncedRev > 0L)

            // Local UI delete -> tombstone (deleted=true, dirty=true)
            repo.deleteMemoryCas(localDeleteTarget.id, expectedRevision = syncedBeforeDelete.revision)
            assertNull(repo.getMemoryById(localDeleteTarget.id))
            val pendingTombstone = repo.getMemoryByUidIncludingDeleted(localDeleteTarget.uid!!)!!
            assertTrue(pendingTombstone.deleted)
            assertTrue(pendingTombstone.dirty)

            // Sync pushes op="delete" AND pulls remote tombstone for remoteDeleteTarget
            server.batches.clear()
            emitRemoteDelete.set(true)
            assertTrue(coordinator.syncMemory("after_delete"))

            val deleteOp = server.batches.single().request.ops.single()
            assertEquals("delete", deleteOp.op)
            assertEquals(localDeleteTarget.uid, deleteOp.uid)
            assertEquals(syncedBeforeDelete.syncedRev, deleteOp.baseRev)
            assertNull(deleteOp.record)

            // Confirmed locally as clean tombstone; remoteDeleteTarget also soft-deleted without bumping revision
            val confirmedLocal = repo.getMemoryByUidIncludingDeleted(localDeleteTarget.uid!!)!!
            assertTrue(confirmedLocal.deleted)
            assertFalse(confirmedLocal.dirty)
            assertTrue(confirmedLocal.syncedRev > syncedBeforeDelete.syncedRev)

            assertNull(repo.getMemoryById(remoteDeleteTarget.id))
            val remoteDeletedRow = repo.getMemoryByUidIncludingDeleted(remoteDeleteTarget.uid!!)!!
            assertTrue(remoteDeletedRow.deleted)
            assertFalse(remoteDeletedRow.dirty)
            assertEquals(1L, remoteDeletedRow.revision)

            // Advance clock 29 days -> tombstones retained; advance past 30 days -> physically purged
            clockMs.set(confirmedLocal.updatedAt + (29L * 24L * 60L * 60L * 1_000L))
            assertTrue(coordinator.syncMemory("day_29"))
            assertNotNull(repo.getMemoryByUidIncludingDeleted(localDeleteTarget.uid!!))

            clockMs.set(confirmedLocal.updatedAt + (31L * 24L * 60L * 60L * 1_000L))
            assertTrue(coordinator.syncMemory("day_31"))
            assertNull(repo.getMemoryByUidIncludingDeleted(localDeleteTarget.uid!!))
            assertNull(repo.getMemoryByUidIncludingDeleted(remoteDeleteTarget.uid!!))
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun resetRequiredRebuildsFromZeroAndRepushesUnknownLocalMemories() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val stateStore = enabledState("gw-1")
        stateStore.setInitializedFor("gw-1", true)
        stateStore.setLastSyncedGatewayId("gw-1")
        stateStore.setCursor("gw-1", 50L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // The full snapshot contains one known UID and omits both a pruned UID and a new local UID.
        db.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = MemoryRepository.LONG_TERM_MEMORY_ID,
                content = "Known on cloud (stale local copy)",
                scope = MemoryScope.LONG_TERM.wireName,
                kind = MemoryKind.USER.wireName,
                revision = 4L,
                uid = "uid-known",
                syncedRev = 40L,
                dirty = false,
            ),
        )
        db.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = MemoryRepository.LONG_TERM_MEMORY_ID,
                content = "Offline copy whose cloud tombstone was pruned",
                scope = MemoryScope.LONG_TERM.wireName,
                kind = MemoryKind.NOTE.wireName,
                revision = 5L,
                uid = "uid-pruned",
                syncedRev = 45L,
                dirty = false,
            ),
        )

        db.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = MemoryRepository.LONG_TERM_MEMORY_ID,
                content = "Never uploaded",
                scope = MemoryScope.LONG_TERM.wireName,
                kind = MemoryKind.NOTE.wireName,
                uid = "uid-never-synced",
                syncedRev = 0L,
                dirty = false,
            ),
        )

        val failSecondPage = AtomicBoolean(true)
        val server = FakeMemorySyncServer(
            batchHandler = { req ->
                val results = req.ops.map { op ->
                    if (op.baseRev in 1L..55L) {
                        MemoryBatchResultItemDto(
                            opId = op.opId, uid = op.uid, status = "conflict", rev = 55L,
                            current = SyncMemoryDto(op.uid, 55L, "long_term", "note", "", deleted = true),
                            reason = "deleted_wins",
                        )
                    } else {
                        MemoryBatchResultItemDto(opId = op.opId, uid = op.uid, status = "applied", rev = 102L)
                    }
                }
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(),
                    MemoryBatchResponseDto(results = results, memoryRev = 102L),
                )
            },
            changesHandler = { since, _ ->
                if (since == 50L) {
                    200 to MemorySyncWireJson.encodeToString(
                        MemoryChangesResponseDto.serializer(),
                        MemoryChangesResponseDto(items = emptyList(), nextRev = 0L, hasMore = false, resetRequired = true),
                    )
                } else if (since == 0L) {
                    200 to MemorySyncWireJson.encodeToString(
                        MemoryChangesResponseDto.serializer(),
                        MemoryChangesResponseDto(
                            items = listOf(SyncMemoryDto("first-page", 60L, "core", "user", "First page")),
                            nextRev = 60L,
                            hasMore = true,
                        ),
                    )
                } else if (failSecondPage.getAndSet(false)) {
                    503 to "{}"
                } else {
                    200 to MemorySyncWireJson.encodeToString(
                        MemoryChangesResponseDto.serializer(),
                        MemoryChangesResponseDto(
                            items = listOf(
                                SyncMemoryDto(
                                    uid = "uid-known",
                                    rev = 100L,
                                    scope = "long_term",
                                    kind = "user",
                                    content = "Known on cloud (updated)",
                                    createdAtMs = 1_000L,
                                    updatedAtMs = 2_000L,
                                ),
                                SyncMemoryDto(
                                    uid = "uid-brand-new",
                                    rev = 101L,
                                    scope = "core",
                                    kind = "user",
                                    content = "New record from cloud",
                                    createdAtMs = 3_000L,
                                    updatedAtMs = 4_000L,
                                ),
                            ),
                            nextRev = 101L,
                            hasMore = false,
                            resetRequired = false,
                        ),
                    )
                }
            },
        )

        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(
                repository = repo,
                stateStore = stateStore,
                scope = scope,
                targetProvider = { MemorySyncTarget("gw-1", "android-1", client) },
                debounceMs = 0L,
            )

            assertFalse(coordinator.syncMemory("foreground"))
            assertEquals(50L, stateStore.cursorFor("gw-1"))
            assertTrue(server.batches.isEmpty())

            assertTrue(coordinator.syncMemory("network_recovered"))
            assertEquals(listOf(50L, 0L, 60L, 50L, 0L, 60L), server.changesQueries.map { it.first })
            assertEquals(101L, stateStore.cursorFor("gw-1"))

            // Known record updated from cloud without touching revision=4
            val known = repo.getMemoryByUidIncludingDeleted("uid-known")!!
            assertEquals("Known on cloud (updated)", known.content)
            assertEquals(100L, known.syncedRev)
            assertEquals(4L, known.revision)

            // New cloud record inserted
            assertNotNull(repo.getMemoryByUidIncludingDeleted("uid-brand-new"))

            val ops = server.batches.single().request.ops
            assertEquals(mapOf("uid-pruned" to 45L, "uid-never-synced" to 0L), ops.associate { it.uid to it.baseRev })
            val pruned = repo.getMemoryByUidIncludingDeleted("uid-pruned")!!
            assertTrue(pruned.deleted)
            assertFalse(pruned.dirty)
            assertEquals(55L, pruned.syncedRev)
            assertEquals(5L, pruned.revision)
            val created = repo.getMemoryByUidIncludingDeleted("uid-never-synced")!!
            assertFalse(created.deleted)
            assertFalse(created.dirty)
            assertEquals(102L, created.syncedRev)
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun firstEnableBackfillBatchChunkingNetworkFailureAndToggleRespectLimits() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val stateStore = enabledState("gw-1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Seed 65 legacy rows without uid (migrated from v23) to test first-enable backfill + 50-op chunking
        for (i in 1..65) {
            db.memoryDao().insertMemory(
                MemoryEntity(
                    assistantId = MemoryRepository.LONG_TERM_MEMORY_ID,
                    content = "Legacy memory item #$i",
                    scope = MemoryScope.LONG_TERM.wireName,
                    kind = MemoryKind.NOTE.wireName,
                    revision = 3L,
                    uid = null,
                    syncedRev = 0L,
                    dirty = false,
                ),
            )
        }

        val revCounter = AtomicLong(0L)
        val server = FakeMemorySyncServer(
            batchHandler = { req ->
                val results = req.ops.map { op ->
                    MemoryBatchResultItemDto(opId = op.opId, uid = op.uid, status = "applied", rev = revCounter.incrementAndGet())
                }
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(),
                    MemoryBatchResponseDto(results = results, memoryRev = revCounter.get()),
                )
            },
        )

        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(
                repository = repo,
                stateStore = stateStore,
                scope = scope,
                targetProvider = { MemorySyncTarget("gw-1", "android-1", client) },
                debounceMs = 0L,
            )

            // This fixture explicitly opts in.
            assertTrue(stateStore.isEnabledFor("gw-1"))

            // When disabled, syncMemory issues zero requests
            stateStore.setEnabledFor("gw-1", false)
            assertFalse(coordinator.syncMemory("manual"))
            assertTrue(server.batches.isEmpty())
            assertTrue(server.changesQueries.isEmpty())

            // Re-enable, simulate network failure -> backfill runs, dirty preserved!
            stateStore.setEnabledFor("gw-1", true)
            server.failNetwork.set(true)
            assertFalse(coordinator.syncMemory("toggle_enabled"))
            assertTrue(repo.hasDirtyMemories())
            assertEquals(65, repo.getDirtyMemories().size)
            assertTrue(repo.getDirtyMemories().all { !it.uid.isNullOrBlank() && it.revision == 3L })

            // Network recovers -> pushes in 2 batches (50 + 15), each <= 128 KiB
            server.failNetwork.set(false)
            assertTrue(coordinator.syncMemory("network_recovered"))
            assertEquals(2, server.batches.size)
            assertEquals(50, server.batches[0].request.ops.size)
            assertEquals(15, server.batches[1].request.ops.size)
            assertTrue(server.batches.all { it.rawBody.toByteArray(Charsets.UTF_8).size <= MemoryCloudSyncCoordinator.MAX_BATCH_BYTES })
            assertFalse(repo.hasDirtyMemories())
            assertTrue(repo.getAllRecords().all { it.revision == 3L })
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun eachBatchUsesCurrentPrivacyAndStopsWhenSyncIsDisabled() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val settings = enabledState("gw")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val text = "长".repeat(6_000)
        val rows = (1..24).map { index ->
            repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "$index $text")
        }
        val privateRow = rows[10]
        val batchCount = AtomicInteger()
        val server = FakeMemorySyncServer(batchHandler = { request ->
            runBlocking {
                when (batchCount.incrementAndGet()) {
                    1 -> {
                        val memory = repo.getMemoryById(privateRow.id)!!
                        repo.updateMemoryCas(memory.copy(localOnly = true))
                    }
                    2 -> settings.setEnabledFor("gw", false)
                    else -> Unit
                }
            }
            val results = request.ops.map { op ->
                MemoryBatchResultItemDto(op.opId, op.uid, "applied", rev = 1L)
            }
            200 to MemorySyncWireJson.encodeToString(
                MemoryBatchResponseDto.serializer(), MemoryBatchResponseDto(results),
            )
        })

        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(repo, settings, scope, { MemorySyncTarget("gw", "dev", client) })
            repo.setLocalMutationListener(null)
            assertFalse(coordinator.syncMemory())
            assertEquals(2, server.batches.size)
            assertTrue(server.changesQueries.isEmpty())
            assertTrue(repo.hasDirtyMemories())
            settings.setEnabledFor("gw", true)
            assertTrue(coordinator.syncMemory())

            assertTrue(server.batches.all { it.rawBody.toByteArray(Charsets.UTF_8).size <= 128 * 1024 })
            assertTrue(server.batches.first().request.ops.size < 24)
            assertFalse(server.batches.flatMap { it.request.ops }.any { it.record?.uid == privateRow.uid })
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun newerLocalEditSurvivesConflictAcknowledgementAndEchoedPull() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val local = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "Initial draft")
        val cloud = SyncMemoryDto(local.uid!!, 8, "long_term", "note", "Other device")
        val first = AtomicBoolean(true)
        val server = FakeMemorySyncServer(
            batchHandler = { request ->
                val op = request.ops.single()
                val result = if (first.getAndSet(false)) {
                    runBlocking { repo.updateContentCas(local.id, "Edited during request", expectedRevision = 1L) }
                    MemoryBatchResultItemDto(op.opId, op.uid, "conflict", rev = 8, current = cloud)
                } else {
                    MemoryBatchResultItemDto(op.opId, op.uid, "applied", rev = 9, current = op.record!!.copy(rev = 9))
                }
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(), MemoryBatchResponseDto(listOf(result)),
                )
            },
            changesHandler = { since, _ ->
                val items = if (since < 8) listOf(cloud) else emptyList()
                200 to MemorySyncWireJson.encodeToString(
                    MemoryChangesResponseDto.serializer(), MemoryChangesResponseDto(items, nextRev = 8),
                )
            },
        )
        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(
                repo, enabledState("gw"), scope, { MemorySyncTarget("gw", "dev", client) },
            )
            repo.setLocalMutationListener(null)
            assertTrue(coordinator.syncMemory())
            val pending = repo.getDirtyMemories().single()
            assertEquals("Edited during request", pending.content)
            assertEquals(0L, pending.syncedRev)
            assertTrue(coordinator.syncMemory())
            val retry = server.batches.last().request.ops.single()
            assertEquals("Edited during request", retry.record!!.content)
            assertEquals(0L, retry.baseRev)
            assertFalse(repo.hasDirtyMemories())
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun localMutationDebouncePreservesAnInFlightAcknowledgement() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = AtomicBoolean(true)
        val finished = CompletableDeferred<Unit>()
        val server = FakeMemorySyncServer(
            batchHandler = { request ->
                val op = request.ops.single()
                val rev = if (first.getAndSet(false)) {
                    runBlocking {
                        val row = repo.getMemoryByUidIncludingDeleted(op.uid)!!
                        repo.updateContentCas(row.id, "New edit", expectedRevision = row.revision)
                    }
                    1L
                } else 2L
                val result = MemoryBatchResultItemDto(op.opId, op.uid, "applied", rev)
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(), MemoryBatchResponseDto(listOf(result)),
                )
            },
            changesHandler = { _, _ ->
                if (runBlocking { !repo.hasDirtyMemories() }) finished.complete(Unit)
                200 to """{"items":[],"nextRev":0,"hasMore":false}"""
            },
        )
        try {
            val client = server.client()
            MemoryCloudSyncCoordinator(
                repo, enabledState("gw"), scope, { MemorySyncTarget("gw", "dev", client) },
                debounceMs = 1,
            )
            repo.addMemory(MemoryScope.CORE, MemoryKind.NOTE, "First edit")
            withTimeout(15_000) { finished.await() }
            assertEquals(listOf(0L, 1L), server.batches.map { it.request.ops.single().baseRev })
            assertEquals("New edit", server.batches.last().request.ops.single().record!!.content)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            server.close()
            db.close()
        }
    }

    @Test
    fun lostFirstUpsertResponseStillSendsBodylessDelete() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val local = repo.addMemory(MemoryScope.CORE, MemoryKind.USER, "Former preference")
        val server = FakeMemorySyncServer(batchHandler = { request ->
            val op = request.ops.single()
            if (op.op == "upsert") {
                // The request arrived, but the client never received a successful acknowledgement.
                503 to "{}"
            } else {
                val result = MemoryBatchResultItemDto(op.opId, op.uid, "applied", rev = 2)
                200 to MemorySyncWireJson.encodeToString(
                    MemoryBatchResponseDto.serializer(), MemoryBatchResponseDto(listOf(result)),
                )
            }
        })
        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(
                repo, enabledState("gw"), scope, { MemorySyncTarget("gw", "dev", client) },
            )
            repo.setLocalMutationListener(null)
            assertFalse(coordinator.syncMemory())
            repo.deleteMemoryCas(local.id, expectedRevision = 1L)
            assertTrue(coordinator.syncMemory())
            val delete = server.batches.last().request.ops.single()
            assertEquals("delete", delete.op)
            assertEquals(local.uid, delete.uid)
            assertNull(delete.record)
            assertEquals(0L, delete.baseRev)
            assertFalse(repo.hasDirtyMemories())
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun returningToAPreviouslyInitializedGatewayUsesItsOwnRevisionHistory() = runBlocking {
        val db = openInMemoryDb()
        val repo = newRepository(db)
        val settings = enabledState("A")
        settings.setInitializedFor("A", true)
        settings.setLastSyncedGatewayId("B")
        settings.setCursor("A", 99L)
        val local = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.USER, "Last synced to B")
        repo.markPushResultApplied(repo.getDirtyMemories().single(), newRev = 500L)
        val deleted = repo.addMemory(MemoryScope.CORE, MemoryKind.NOTE, "Deleted on B")
        repo.markPushResultApplied(repo.getDirtyMemories().single(), newRev = 501L)
        repo.deleteMemoryCas(deleted.id, expectedRevision = 1L)
        repo.markPushResultApplied(repo.getDirtyMemories().single(), newRev = 502L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = FakeMemorySyncServer(batchHandler = { request ->
            val results = request.ops.map { op ->
                MemoryBatchResultItemDto(op.opId, op.uid, "applied", rev = 100L)
            }
            200 to MemorySyncWireJson.encodeToString(
                MemoryBatchResponseDto.serializer(), MemoryBatchResponseDto(results),
            )
        })
        try {
            val client = server.client()
            val coordinator = MemoryCloudSyncCoordinator(repo, settings, scope, { MemorySyncTarget("A", "dev", client) })
            assertTrue(coordinator.syncMemory())
            val operations = server.batches.single().request.ops
            assertEquals(setOf(local.uid, deleted.uid), operations.map { it.uid }.toSet())
            assertTrue(operations.all { it.baseRev == 0L })
            val deletion = operations.single { it.uid == deleted.uid }
            assertEquals("delete", deletion.op)
            assertNull(deletion.record)
            assertEquals(0L, server.changesQueries.single().first)
            assertEquals(100L, repo.getMemoryByUidIncludingDeleted(local.uid!!)!!.syncedRev)
        } finally {
            server.close()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun memoryEndpointsReturnRedirectAsAnHttpError() = runBlocking {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v2/memory/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.add("Location", "/moved")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        http.start()
        try {
            val client = MacGatewayClient(
                addrs = listOf("127.0.0.1"), port = http.address.port,
                fingerprint = "unused", token = null, scheme = "http",
            )
            val pull = runCatching { client.getMemoryChanges(0) }.exceptionOrNull()
            val push = runCatching { client.postMemoryBatch(MemoryBatchRequestDto(emptyList())) }.exceptionOrNull()
            assertEquals(302, (pull as? MacGatewayException.Server)?.statusCode)
            assertEquals(302, (push as? MacGatewayException.Server)?.statusCode)
        } finally {
            http.stop(0)
        }
    }

    @Test
    fun statusAndDialoguePageDecodeOptionalMemoryRevBackwardCompatibly() {
        val legacyStatusJson = """
            {"gateway":{"id":"gw-1","name":"Cloud"},"device":{"id":"dev-1","name":"Android","pushRegistered":false},"serverTime":1.0,"sessions":[]}
        """.trimIndent()
        val legacyStatus = MacGatewayJson.decodeFromString(MacGatewayStatus.serializer(), legacyStatusJson)
        assertEquals(0L, legacyStatus.memoryRev)

        val newStatusJson = """
            {"gateway":{"id":"gw-1","name":"Cloud"},"device":{"id":"dev-1","name":"Android","pushRegistered":false},"serverTime":1.0,"memoryRev":42,"sessions":[]}
        """.trimIndent()
        val newStatus = MacGatewayJson.decodeFromString(MacGatewayStatus.serializer(), newStatusJson)
        assertEquals(42L, newStatus.memoryRev)

        val legacyPageJson = """{"items":[],"nextCursor":10}"""
        val legacyPage = MacGatewayJson.decodeFromString(CloudDialogueEventsPage.serializer(), legacyPageJson)
        assertEquals(0L, legacyPage.memoryRev)

        val newPageJson = """{"items":[],"nextCursor":10,"memoryRev":77}"""
        val newPage = MacGatewayJson.decodeFromString(CloudDialogueEventsPage.serializer(), newPageJson)
        assertEquals(77L, newPage.memoryRev)
    }
}
