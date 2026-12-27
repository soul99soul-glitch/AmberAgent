package app.amber.core.service.tools

import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.settings.Settings
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.runtime.DurableRuntimeTestBase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Executes the run-bound tools against Room, including their repository CAS boundary. */
class MemoryRunToolFactoryTest : DurableRuntimeTestBase() {
    private fun repository() = MemoryRepository(
        memoryDAO = database.memoryDao(),
        candidateDAO = database.memoryCandidateDao(),
        eventDAO = database.memoryEventDao(),
        appDatabase = database,
    )

    private fun tools(repository: MemoryRepository, settings: Settings = Settings()): List<Tool> =
        MemoryRunToolFactory(context, Json, repository).createTools(settings, runId = "catalog-run")

    private suspend fun List<Tool>.execute(name: String, input: String): JsonObject {
        val output = single { it.name == name }.execute(Json.parseToJsonElement(input))
        return Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject
    }

    @Test
    fun `tool write binds source and run while stale edit never overwrites Room`() = runBlocking {
        val repository = repository()
        val tools = tools(repository)
        val created = tools.execute(
            "memory_write",
            """{"type":"short_term","content":"Release owner","source":"conversation note"}""",
        )
        val id = created.getValue("id").jsonPrimitive.int
        val row = repository.getMemoryById(id)!!
        assertEquals(MemoryScope.SHORT_TERM, row.scope)
        assertEquals("Release owner\nSource: conversation note", row.content)
        assertEquals("catalog-run", row.sourceRunId)
        assertEquals(MemoryRepository.TRIGGER_TOOL, row.sourceTrigger)
        assertEquals(1L, row.revision)

        repository.updateContentCas(id, "Newer user edit", expectedRevision = 1L)
        val conflict = tools.execute(
            "memory_tool",
            """{"action":"edit","id":$id,"revision":1,"content":"Stale tool edit"}""",
        )
        assertEquals("conflict", conflict.getValue("status").jsonPrimitive.content)
        assertEquals("Newer user edit", repository.getMemoryById(id)!!.content)
        assertEquals(2L, repository.getMemoryById(id)!!.revision)

        tools.execute(
            "memory_tool",
            """{"action":"edit","id":$id,"revision":2,"content":"Accepted tool edit"}""",
        )
        val accepted = repository.getMemoryById(id)!!
        assertEquals("Accepted tool edit", accepted.content)
        assertEquals(3L, accepted.revision)
        assertEquals("catalog-run", accepted.sourceRunId)
        assertEquals(MemoryRepository.TRIGGER_TOOL, accepted.sourceTrigger)
    }

    @Test
    fun botToolCreationIsVisibleOnlyToItsOwner() = runBlocking {
        val bots = SpecialistBotStore()
        val bot = bots.create("编辑", "编辑文稿")
        val other = bots.create("翻译", "翻译文稿")
        val repo = MemoryRepository(database.memoryDao(), database.memoryCandidateDao(), database.memoryEventDao(),
            database, specialistBots = bots)
        val factory = MemoryRunToolFactory(context, Json, repo)
        fun session(id: String?) = factory.createTools(Settings(), conversationId = id)
        val created = session(bot.conversationId).execute("memory_write", """{"type":"long_term","content":"文稿偏好"}""")
        val id = created.getValue("id").jsonPrimitive.int
        val row = repo.getDirtyMemories().single()
        assertEquals("bot:${bot.id}", row.assistantId)
        assertEquals(bot.conversationId, row.sourceConversationId)
        suspend fun listed(conversation: String?) =
            session(conversation).execute("memory_list", "{}").getValue("memories").jsonArray.map {
                it.jsonObject.getValue("id").jsonPrimitive.int
            }
        assertEquals(listOf(id), listed(bot.conversationId))
        assertTrue(listed(other.conversationId).isEmpty())
        assertTrue(listed(null).isEmpty())
    }

    @Test
    fun `listing hides expired and archived records without losing other scopes`() = runBlocking {
        val repository = repository()
        val core = repository.addMemory(MemoryScope.CORE, MemoryKind.NOTE, "Visible core")
        val short = repository.addMemory(MemoryScope.SHORT_TERM, MemoryKind.PROJECT, "Visible project")
        repository.addMemory(
            MemoryScope.LONG_TERM,
            MemoryKind.NOTE,
            "Expired",
            expiresAt = System.currentTimeMillis() - 1_000,
        )
        val archived = repository.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "Archived")
        repository.archiveMemoryCas(archived.id, archived.revision)

        val result = tools(repository).execute("memory_list", """{"type":"all"}""")
        val ids = result.getValue("memories").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.int }
        assertEquals(listOf(core.id, short.id), ids)
        assertEquals(2, result.getValue("total_count").jsonPrimitive.int)
        assertEquals(4, repository.getAllRecords().size)
    }

    @Test
    fun `disabling all memory scopes removes the writable tool surface`() {
        val settings = Settings().let {
            it.copy(agentRuntime = it.agentRuntime.copy(
                enableCoreMemory = false,
                enableShortTermMemory = false,
                enableLongTermMemory = false,
            ))
        }
        assertTrue(tools(repository(), settings).isEmpty())
    }

    @Test
    fun batchArchiveAndRestoreKeepIdentityAndDoNotResurrectTombstones() = runBlocking {
        val repo = repository()
        val tools = tools(repo)
        val row = repo.addMemory(MemoryScope.CORE, MemoryKind.NOTE, "Archive me", expiresAt = 1, pinned = true)
        val other = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "Other")
        val id = row.id
        suspend fun call(input: String) = tools.execute("memory_tool", input)
        suspend fun result(input: String) = call(input).getValue("results").jsonArray.first().jsonObject
        val preview = result("""{"action":"archive","dry_run":true,"id":$id}""")
        assertEquals("would_change", preview["status"]?.jsonPrimitive?.content)
        assertEquals(1L, repo.memoryRevision(id))
        val batch = call("""{"action":"archive","items":[{"id":$id,"revision":1},{"id":${other.id},"revision":9}]}""")
            .getValue("results").jsonArray
        assertEquals("updated", batch[0].jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals("disabled", batch[0].jsonObject["sync"]?.jsonPrimitive?.content)
        assertEquals("conflict", batch[1].jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals(1L, repo.memoryRevision(other.id))
        assertEquals("unchanged", result("""{"action":"archive","id":$id}""")["status"]?.jsonPrimitive?.content)
        assertEquals(2L, repo.memoryRevision(id))
        assertEquals(0, call("""{"action":"search","query":"Archive"}""").getValue("count").jsonPrimitive.int)
        assertEquals(1, call("""{"action":"search","query":"archive","state":"archived"}""").getValue("count").jsonPrimitive.int)
        assertEquals(2, call("""{"action":"list","state":"all"}""").getValue("count").jsonPrimitive.int)
        val archived = database.memoryDao().getMemoryById(id)!!
        assertTrue(archived.archived && !archived.deleted && archived.pinned)
        assertTrue(row.uid != null && row.uid == archived.uid)
        result("""{"action":"unarchive","id":$id,"revision":2}""")
        val restored = database.memoryDao().getMemoryById(id)!!
        assertEquals(archived.uid, restored.uid)
        assertTrue(!restored.archived && restored.pinned && restored.expiresAt == null)
        result("""{"action":"unarchive","id":$id}""")
        assertEquals(3L, repo.memoryRevision(id))
        call("""{"action":"edit","id":$id,"revision":3,"scope":"long_term","confidence":0.6,"pinned":false,"expiresAt":9999999999999}""")
        val edited = repo.getMemoryById(id)!!
        assertEquals(MemoryScope.LONG_TERM, edited.scope)
        assertEquals(0.6f, edited.confidence)
        assertTrue(!edited.pinned && edited.expiresAt == 9999999999999L)
        result("""{"action":"pin","id":$id}""")
        assertTrue(repo.getMemoryById(id)!!.pinned)
        repo.deleteMemory(id)
        assertEquals("not_found", result("""{"action":"unarchive","id":$id}""")["status"]?.jsonPrimitive?.content)
        assertTrue(database.memoryDao().getMemoryByIdIncludingDeleted(id)!!.deleted)
    }

    @Test
    fun specialistCannotModifySharedMemoryOrAnotherBot() = runBlocking {
        val bots = SpecialistBotStore()
        val owner = bots.create("编辑", "负责编辑")
        val other = bots.create("校对", "负责校对")
        val repo = MemoryRepository(database.memoryDao(), database.memoryCandidateDao(), database.memoryEventDao(),
            database, specialistBots = bots)
        val session = MemoryRunToolFactory(context, Json, repo).createTools(Settings(), conversationId = owner.conversationId)
        for (source in listOf(null, other.conversationId)) {
            val row = repo.addMemory(MemoryScope.CORE, MemoryKind.NOTE, "protected", sourceConversationId = source)
            val result = session.execute("memory_tool", """{"action":"archive","id":${row.id}}""")
            assertEquals("not_found", result.getValue("results").jsonArray.first().jsonObject["status"]?.jsonPrimitive?.content)
            assertTrue(runCatching { repo.deleteMemoryCas(row.id, 1L, "bot:${owner.id}") }.isFailure)
            assertEquals(1L, repo.memoryRevision(row.id))
        }
    }

    @Test
    fun mergeIsAtomicKeepsIdentityAndArchivesSources() = runBlocking {
        val repo = repository()
        val target = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "alpha", pinned = true)
        val source = repo.addMemory(MemoryScope.LONG_TERM, MemoryKind.NOTE, "beta")
        val tools = tools(repo)
        suspend fun call(text: String) = tools.execute("memory_tool", text)
        suspend fun merge(revision: Long, preview: Boolean = false) = call(
            """{"action":"merge","dry_run":$preview,"content":"alpha beta","items":[{"id":${target.id},"revision":1},{"id":${source.id},"revision":$revision}]}"""
        ).getValue("results").jsonArray
        assertEquals("conflict", merge(9)[1].jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals("would_change", merge(1, true)[0].jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals("alpha", repo.getMemoryById(target.id)?.content)
        assertEquals(1L, repo.memoryRevision(source.id))
        assertEquals(2, merge(1).size)
        val live = database.memoryDao().getMemoryById(target.id)!!
        val archived = database.memoryDao().getMemoryById(source.id)!!
        assertEquals(target.uid, live.uid)
        assertEquals("alpha beta", live.content)
        assertTrue(live.pinned && !live.archived)
        assertTrue(archived.archived && !archived.deleted && archived.uid == source.uid)
        assertEquals("beta", archived.content)
        assertEquals(1, call("""{"action":"history","id":${source.id}}""").getValue("events").jsonArray.size)
        val edit = call("""{"action":"edit","id":${target.id},"revision":2,"kind":"project","local_only":true}""")
        assertEquals("local_only", edit["sync"]?.jsonPrimitive?.content)
        assertTrue(repo.getMemoryById(target.id)!!.localOnly)
        assertEquals(MemoryKind.PROJECT, repo.getMemoryById(target.id)?.kind)
        val unsupported = call("""{"action":"edit","id":${target.id},"revision":3,"tags":["x"],"content":"bad"}""")
        assertEquals("unsupported", unsupported["status"]?.jsonPrimitive?.content)
        assertEquals(3L, repo.memoryRevision(target.id))
    }

    @Test
    fun mergeDoesNotPublishPrivateSourceOrAllowCrossBotChanges() = runBlocking {
        val repo = repository()
        val a = repo.addMemory(MemoryScope.CORE, MemoryKind.NOTE, "primary")
        val b = repo.addMemory(MemoryScope.CORE, MemoryKind.NOTE, "private", localOnly = true)
        val owner = MemoryRepository.GLOBAL_MEMORY_ID
        val targets = listOf(a.id to 1L, b.id to 1L)
        assertTrue(repo.mergeForTool(targets, "combined", false, "bot:other", true, null).all { it.status == "not_found" })
        assertEquals("local_only", repo.mergeForTool(targets, "combined", false, owner, true, null).first().sync)
        assertTrue(repo.getMemoryById(a.id)!!.localOnly)
        assertTrue(repo.getMemoryById(b.id)!!.archived)
        assertTrue(repo.getDirtyMemories().none { !it.deleted })
    }
}
