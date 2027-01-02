package app.amber.core.files

import android.app.Application
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.tools.createSkillTools
import app.amber.core.context.PreparedContextEditor
import app.amber.core.settings.AMBER_MANUAL
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.workspace.WorkspaceManager
import app.amber.review.ReflectionFixture
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AmberManualTest {
    @Test
    fun upgradeReplacesChangedChapterAndRemovesRetiredFilesOnlyAfterSuccessfulRead() {
        val root = RuntimeEnvironment.getApplication().noBackupFilesDir
        val chapter = "references/one.md"
        val retired = "references/retired.md"
        fun install(resources: String, body: String) = installAmberManual(root) { path ->
            when (path) {
                "SKILL.md" -> "---\nname: amber-manual\nread-resources: $resources\n---\n"
                chapter -> body
                retired -> "obsolete"
                else -> error("missing chapter")
            }.encodeToByteArray()
        }
        val old = install("$chapter $retired", "old")
        assertTrue(runCatching { install("$chapter missing.md", "new") }.isFailure)
        assertEquals("old", old.resolve(chapter).readText())
        val current = install(chapter, "new")
        assertFalse(old.exists())
        assertFalse(current.resolve(retired).exists())
        assertEquals("new", current.resolve(chapter).readText())
        assertEquals(current, install(chapter, "new"))
        assertEquals("revised", install(chapter, "revised").resolve(chapter).readText())
    }

    @Test
    fun bundledManualIsReadOnlyAndUseSkillOnlyReadsDeclaredChapters() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val settings = ReflectionFixture.allocate<SettingsAggregator>()
        val manager = SkillManager(context, settings)
        val custom = manager.getSkillsDir().resolve(AMBER_MANUAL).apply { mkdirs() }.resolve("SKILL.md")
        custom.writeText("---\nname: amber-manual\ndescription: local\n---\ncustom")
        manager.installBuiltinSkillsIfMissing()
        assertFalse(manager.saveSkillFile(AMBER_MANUAL, "SKILL.md", "changed"))
        assertFalse(manager.deleteSkill(AMBER_MANUAL))
        assertTrue(custom.readText().endsWith("custom"))
        val manual = manager.listSkills().single { it.name == AMBER_MANUAL }
        assertNotEquals(custom, manual.skillFile)
        val tools = createSkillTools(Settings().enabledSkills, listOf(manual), manager, settings, WorkspaceManager(context))
        val prompt = tools.single { it.name == "skills_list" }.systemPrompt(Model(), emptyList())
        assertTrue(prompt.contains(manual.description))
        assertFalse(prompt.contains("references/"))
        val tool = tools.single { it.name == "use_skill" }
        suspend fun read(path: String? = null): String = (tool.execute(buildJsonObject {
            put("name", "amber-manual")
            if (path != null) put("path", path)
        }).single() as UIMessagePart.Text).text
        val chapters = SkillFrontmatterParser.readResources(SkillFrontmatterParser.parse(manual.skillFile.readText()))
        assertEquals(9, chapters.size)
        val index = read()
        chapters.forEach { path ->
            assertTrue(index.contains(path))
            assertTrue(read(path).contains(manual.skillDir.resolve(path).readText().trim()))
        }
        listOf("../SKILL.md", "references/../SKILL.md", "/SKILL.md", "references/extra.md").forEach { path ->
            assertTrue(path, runCatching { read(path) }.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test
    fun nearTenThousandCharChapterSurvivesUseSkillAndPreparedContextEditor() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val chapter = "references/04-proactive-and-tasks.md"
        val sentinel = "MANUAL_TAIL_SENTINEL_10K"
        val body = "手册长章节内容含参数与端间差异说明。".repeat(540) + sentinel
        assertTrue(body.length in 9_500..10_000)

        val settings = ReflectionFixture.allocate<SettingsAggregator>()
        val manager = SkillManager(context, settings)
        val manual = manager.listSkills().single { it.name == AMBER_MANUAL }
        manual.skillDir.resolve(chapter).writeText(body)
        val tools = createSkillTools(Settings().enabledSkills, listOf(manual), manager, settings, WorkspaceManager(context))
        val useSkill = tools.single { it.name == "use_skill" }
        val output = (useSkill.execute(buildJsonObject {
            put("name", AMBER_MANUAL)
            put("path", chapter)
        }).single() as UIMessagePart.Text).text
        assertTrue(output.contains(body))
        assertTrue(output.endsWith(sentinel))

        val assistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "manual-10k",
                    toolName = "use_skill",
                    input = """{"name":"amber-manual","path":"$chapter"}""",
                    output = listOf(UIMessagePart.Text(output)),
                )
            ),
        )
        val edited = PreparedContextEditor.edit(listOf(assistant), keepRecentMessages = 0)
        val surviving = (edited.messages.single().getTools().single().output.single() as UIMessagePart.Text).text
        assertEquals(output, surviving)
        assertTrue(surviving.endsWith(sentinel))
    }
}
