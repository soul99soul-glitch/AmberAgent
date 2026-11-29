package app.amber.core.automation

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.feature.ui.pages.chat.collectShelfItems
import app.amber.feature.ui.pages.chat.screenCaptureRuns
import java.io.File
import kotlin.uuid.Uuid
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScreenProcessCapturesTest {
    @get:Rule val temp = TemporaryFolder()
    private val cache by lazy { temp.newFolder("cache") }
    private val runs by lazy { temp.newFolder("screen-process") }
    private val saved by lazy { temp.newFolder("saved") }
    private fun store() = ScreenProcessCaptures(runs, saved, cache)

    private fun capture(file: File, run: String? = null): UIMessagePart.Tool {
        val runField = run?.let { ""","run_id":"$it"""" }.orEmpty()
        return UIMessagePart.Tool(file.name, "screen_screenshot", "{}", listOf(
            UIMessagePart.Text("""{"display_mode":"virtual","status":"captured","path":"${file.path}"$runField}"""),
            UIMessagePart.Image(file.toPath().toUri().toString()),
        ))
    }
    private fun conversation(vararg parts: UIMessagePart) = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(MessageNode(messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())))),
    )

    @Test fun screenshotFloodIsGroupedByRunAndOnlyExplicitlySavedFramesEnterShelf() {
        val store = store()
        val shots = List(130) { store.capture("run", byteArrayOf(it.toByte())) }
        val chat = conversation(*shots.map { capture(it, "run") }.toTypedArray())
        assertTrue(chat.collectShelfItems().isEmpty())
        assertEquals(shots, chat.screenCaptureRuns().single().files)
        assertEquals(130, store.frames("run", null).size)
        assertTrue(store.frames("other", null).isEmpty())
        val keep = shots[31]
        store.save(keep)
        store.save(keep)
        store.prune(shots.maxOf { it.lastModified() } + screenCaptureLifetimeMs)
        val reloaded = store()
        assertTrue(shots.none(File::exists))
        assertTrue(reloaded.frames("run", null).isEmpty())
        val item = chat.collectShelfItems(savedCaptures = reloaded.savedImages()).single()
        assertArrayEquals(byteArrayOf(31), item.target.localImageFile()!!.readBytes())
    }

    @Test fun legacyMigrationLeavesOriginalInPlaceAndExpiresOnlyEnrolledFilesAfterSevenDays() {
        val store = store()
        val old = File(cache, "virtual-screen-123.jpg").apply { writeText("frame"); setLastModified(1L) }
        val unrelated = File(cache, "virtual-screen-456.jpg").apply { writeText("upload") }
        val open = UIMessagePart.Tool("open", "screen_open_app", "{}", listOf(
            UIMessagePart.Text("""{"status":"opened","display_mode":"virtual","run_id":"old-run"}""")))
        val chat = conversation(open, capture(old), UIMessagePart.Image(unrelated.toPath().toUri().toString()))
        val group = chat.screenCaptureRuns().single()
        assertEquals("old-run", group.id)
        assertEquals(listOf(old), group.files)
        assertEquals(unrelated.name, chat.collectShelfItems().single().label)
        store.migrate(group.files.associateWith { group.id })
        assertEquals("frame", old.readText())
        val marker = runs.walkTopDown().single { it.extension == "ref" }
        val expiry = marker.lastModified() + screenCaptureLifetimeMs
        assertFalse(store.needsMigration(group.id, old))
        store.migrate(mapOf(old to group.id))
        assertEquals(expiry, marker.lastModified() + screenCaptureLifetimeMs)
        val reloaded = store()
        assertEquals(old, reloaded.frames(null, old, expiry - 1).single().image)
        reloaded.prune(expiry - 1)
        assertTrue(old.isFile)
        reloaded.prune(expiry)
        assertFalse(old.exists())
        assertEquals("upload", unrelated.readText())
    }

    @Test fun legacySaveSurvivesMigrationAndExpiryAndUnrelatedToolImagesArePreserved() {
        val store = store()
        val old = File(cache, "virtual-screen-222.jpg").apply { writeText("pinned") }
        val other = File(cache, "virtual-screen-333.jpg").apply { writeText("other") }
        val ordinaryTool = capture(other).copy(toolName = "generate_image")
        val mismatch = capture(old).copy(output = capture(old).output.take(1) + ordinaryTool.output.last())
        assertNull(processCaptureFile(mismatch.toolName, mismatch.output))
        assertEquals(other.name, conversation(ordinaryTool).collectShelfItems().single().label)
        store.save(old)
        store.migrate(mapOf(old to "run"))
        store.prune(System.currentTimeMillis() + screenCaptureLifetimeMs)
        assertFalse(old.exists())
        assertEquals("pinned", store().savedImages().getValue(old).readText())
        assertTrue(other.isFile)
    }
}
