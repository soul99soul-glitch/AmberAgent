package app.amber.feature.miniapp

import android.app.Application
import androidx.room.Room
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.data.db.entity.MiniAppEntity
import app.amber.core.utils.JsonInstant
import kotlinx.serialization.json.*
import app.amber.core.ai.tools.DataManageTool
import app.amber.core.ai.tools.ManagedRecords
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.repository.FilesRepository
import app.amber.core.settings.Settings
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.todo.PersonalTodoStore
import app.amber.review.ReflectionFixture
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MiniAppSourceVersionConcurrencyTest {
    private lateinit var db: AppDatabase
    private lateinit var repository: MiniAppRepository

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = MiniAppRepository(context, db, db.miniAppDao(), db.miniAppGrantDao(),
            db.miniAppVersionDao(), db.miniAppAuditLogDao(), db.miniAppSharedDataDao(), JsonInstant)
    }

    @After
    fun tearDown() { db.close() }

    @Test
    fun agentReadsMaskKeysAndValuesBeforePagingWithoutChangingPageDataOrEtags() = runBlocking {
        val app = savedApp()
        suspend fun read(key: String, page: Boolean, offset: Int = 0) = repository.request(
            MiniAppCaller(), "miniapp_read", buildJsonObject {
                put("appId", app.id); put("store", "storage"); put("view", "data")
                put("key", key); put("offset", offset)
            }, page = page)
        val storage = MiniAppStorage(RuntimeEnvironment.getApplication())
        storage.set(app.id, "auth.token", JsonPrimitive("opaque").toString())
        assertEquals(JsonPrimitive("[redacted]"), read("auth.token", false)["value"])
        assertEquals(JsonPrimitive("opaque"), read("auth.token", true)["value"])
        assertEquals(read("auth.token", true)["etag"], read("auth.token", false)["etag"])
        val raw = "x".repeat(5960) + "-----BEGIN PRIVATE KEY-----" + "secret".repeat(400) +
            "-----END PRIVATE KEY-----" + "y".repeat(100)
        storage.set(app.id, "memo", JsonPrimitive(raw).toString())
        val first = read("memo", false)
        val next = read("memo", false, first.getValue("nextOffset").jsonPrimitive.int)
        assertEquals(JsonPrimitive("x".repeat(5960) + "[redacted]" + "y".repeat(100)).toString(),
            first.getValue("chunk").jsonPrimitive.content + next.getValue("chunk").jsonPrimitive.content)
    }

    @Test
    fun managedMiniAppRenameExportAndDeleteUseTheExistingApp() = runBlocking {
        val original = savedApp()
        val app = repository.saveNewVersion(original, "<html>token=hidden </html>")
        repository.upsert(original.copy(id = "other", title = "Taken"))
        val scope = AppScope()
        try {
            val files = FilesManager(RuntimeEnvironment.getApplication(), FilesRepository(db.managedFileDao()), scope)
            val records = ManagedRecords(ReflectionFixture.allocate(), { error("unexpected chat") },
                ReflectionFixture.allocate(), files, ReflectionFixture.allocate(), repository)
            val tool = DataManageTool(PersonalTodoStore(), AgentNotesStore(), SpecialistBotStore(), { Settings() },
                "main", delegates = MiniAppTools(repository, MiniAppCaller()).tools(), records = records)
            suspend fun runAction(action: String, title: String? = null) = tool.run(buildJsonObject {
                put("domain", "miniapp")
                put("appId", app.id)
                put("action", action)
                title?.let { put("title", it) }
            }).getValue("status").jsonPrimitive.content
            assertEquals("already_exists", runAction("rename", " taken "))
            assertEquals("ok", runAction("rename", "Current"))
            assertEquals("Current", repository.getById(app.id)!!.title)
            assertEquals(app.version, repository.getById(app.id)!!.version)
            assertEquals("exported", runAction("export"))
            assertEquals("<html>token=[redacted] </html>", files.getFile(files.list().single()).readText())
            assertEquals("deleted", runAction("delete"))
            assertNull(repository.getById(app.id))
            assertEquals("not_found", runAction("delete"))
            assertEquals("Taken", repository.getById("other")!!.title)
        } finally { scope.cancel() }
    }

    private suspend fun savedApp(): MiniAppEntity {
        val app = MiniAppEntity("source-app", "initial", "description", "<html><body>v1</body></html>",
            permissionsJson = "[\"storage\"]", createdAt = 1, updatedAt = 1)
        repository.upsert(app)
        return app
    }

    @Test
    fun savingSourcePreservesMetadataChangedAfterEditorOpened() = runBlocking {
        val editorSnapshot = savedApp()
        repository.rename(editorSnapshot.id, "renamed", "new description")
        repository.setPinned(editorSnapshot.id, true)
        repository.markRun(editorSnapshot.id)
        repository.updateBoardSummary(editorSnapshot.id, "new summary")
        val before = repository.getById(editorSnapshot.id)!!
        repository.saveNewVersion(editorSnapshot, "<html><body>edited</body></html>")
        val after = repository.getById(editorSnapshot.id)!!
        assertEquals(before.title, after.title)
        assertEquals(before.description, after.description)
        assertEquals(before.pinned, after.pinned)
        assertEquals(before.runCount, after.runCount)
        assertEquals(before.lastRunAt, after.lastRunAt)
        assertEquals(before.boardSummary, after.boardSummary)
        assertEquals(before.permissionsJson, after.permissionsJson)
    }

    @Test
    fun savingCapturedSourceCannotResurrectDeletedApp() = runBlocking {
        val editorSnapshot = savedApp()
        repository.delete(editorSnapshot.id)
        try {
            repository.saveNewVersion(editorSnapshot, "<html><body>edited</body></html>")
            fail("Missing MiniApp must be rejected")
        } catch (_: IllegalArgumentException) {
            assertNull(repository.getById(editorSnapshot.id))
        }
    }

    @Test
    fun staleSourceEditCannotOverwriteANewerHtmlVersion() = runBlocking {
        val editorSnapshot = savedApp()
        val newer = repository.saveNewVersion(editorSnapshot, "<html><body>v2</body></html>")
        try {
            repository.saveNewVersion(editorSnapshot, "<html><body>stale edit</body></html>")
            fail("Stale editor version must be rejected")
        } catch (_: IllegalArgumentException) {
            assertEquals(newer, repository.getById(editorSnapshot.id))
        }
    }

    @Test
    fun agentRestoreChecksBaseVersionAndKeepsAppId() = runBlocking {
        val v1 = savedApp()
        val v2 = repository.saveNewVersion(v1, "<html><body>second</body></html>")
        val v3 = repository.saveNewVersion(v2, "<html><body>third</body></html>")
        val error = runCatching { repository.restoreVersion(v1.id, v2.version, v2.version, MiniAppCaller()) }.exceptionOrNull()
        assertEquals("conflict", (error as MiniAppBridgeException).code)
        val restored = repository.restoreVersion(v1.id, v2.version, v3.version, MiniAppCaller())!!
        assertEquals(v1.id, restored.id)
        assertEquals(v2.htmlContent, restored.htmlContent)
        assertEquals(v3.version + 1, restored.version)
    }
}
