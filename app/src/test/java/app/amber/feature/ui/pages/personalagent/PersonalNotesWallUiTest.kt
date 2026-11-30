package app.amber.feature.ui.pages.personalagent

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import app.amber.core.settings.Settings
import app.amber.feature.notes.AgentNoteSourceKind
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.ui.context.LocalSettings
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class PersonalNotesWallUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun rendersFocusPostcardAndStaggeredGridWithZeroSettingsControlsAndOpensDetailActions() {
        var now = 50_000L
        val store = AgentNotesStore(storageFile = null, clock = { now })
        val botConvId = Uuid.random().toString()
        val olderNote = store.add(
            title = "本月餐饮预算提醒",
            body = "截至今天已经花了预算的 80%，周末聚餐可以稍微留意一下。",
            authorBotId = "bot-1",
            authorName = "管钱助手",
            authorAvatarEmoji = "💰",
            isMainPersona = false,
            conversationId = botConvId,
            sourceKind = AgentNoteSourceKind.BOT_NOTE,
        )
        now = 90_000L
        val latestNote = store.add(
            title = "今日晨报亮点",
            body = "帮你把昨晚关注的 3 条动态提炼好了，最重要的一条已经标在最前面。",
            authorName = "Amber",
            isMainPersona = true,
            conversationId = Uuid.random().toString(),
            sourceKind = AgentNoteSourceKind.CRON,
        )

        val continued = mutableListOf<NotesWallEntry>()

        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                val state by store.state.collectAsState()
                val projection = buildNotesWallProjection(
                    notesState = state,
                    cloudCards = emptyList(),
                    mainPersonaName = "Amber",
                )
                PersonalNotesWallContent(
                    projection = projection,
                    personaAvatar = null,
                    onMarkRead = { store.markRead(it.rawId) },
                    onTogglePin = { store.togglePinned(it.rawId) },
                    onArchive = { store.archive(it.rawId) },
                    onContinueInChat = { continued += it },
                    onOpenProactiveSettings = {},
                    nowMs = 100_000L,
                )
            }
        }

        // Focus postcard + 2-column staggered grid card render cleanly.
        compose.onNodeWithTag("notes-focus-card").assertIsDisplayed()
        compose.onNodeWithTag("notes-grid-card-note:${olderNote.id}").assertIsDisplayed()
        compose.onNodeWithText("今日晨报亮点").assertIsDisplayed()
        compose.onNodeWithText("本月餐饮预算提醒").assertIsDisplayed()

        // Zero settings/switch/form controls inside the Notes wall body.
        compose.onNodeWithText("自动巡检", substring = true).assertDoesNotExist()
        compose.onNodeWithText("静默时段", substring = true).assertDoesNotExist()
        compose.onNodeWithText("cron", substring = true, ignoreCase = true).assertDoesNotExist()

        // Tapping the focus postcard marks it read and opens the detail sheet.
        compose.onNodeWithTag("notes-focus-card").performClick()
        compose.waitForIdle()
        assertTrue(store.findById(latestNote.id)!!.read)
        compose.onNodeWithTag("note-detail-sheet").assertIsDisplayed()

        // Pin toggle works inside detail sheet.
        compose.onNodeWithTag("note-detail-toggle-pin").performClick()
        compose.waitForIdle()
        assertTrue(store.findById(latestNote.id)!!.pinned)

        // "接着聊" triggers callback with the selected note and dismisses detail.
        compose.onNodeWithTag("note-detail-continue-chat").performClick()
        compose.waitForIdle()
        assertEquals(listOf("note:${latestNote.id}"), continued.map { it.id })

        // Tapping the grid card and pressing "知道了" archives it permanently.
        compose.onNodeWithTag("notes-grid-card-note:${olderNote.id}").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("note-detail-archive").performClick()
        compose.waitForIdle()
        assertTrue(store.findById(olderNote.id)!!.archived)
        compose.onNodeWithTag("notes-grid-card-note:${olderNote.id}").assertDoesNotExist()
    }

    @Test
    fun emptyWallShowsSettingsCtaThatNavigatesToProactiveSettings() {
        var openedSettings = 0
        compose.setContent {
            PersonalNotesWallContent(
                projection = NotesWallProjection(),
                personaAvatar = null,
                onMarkRead = {},
                onTogglePin = {},
                onArchive = {},
                onContinueInChat = {},
                onOpenProactiveSettings = { openedSettings++ },
            )
        }

        compose.onNodeWithTag("personal-notes-empty").assertIsDisplayed()
        compose.onNodeWithTag("notes-empty-open-settings").assertIsDisplayed().performClick()
        assertEquals(1, openedSettings)
    }

    @Test
    fun formatNotePreviewMarkdownStripsRawMarkersAndAppliesInlineStyles() {
        val raw = """
            ### 今日重点

            **摘要**: 建议关注 *背屏应用卡* 与 `API_V2` 的 [评审文档](https://example.com/doc)
            - 核对 snake_case_field 字段
            - [x] 已对齐日程
        """.trimIndent()

        val preview = formatNotePreviewMarkdown(raw)
        val plain = preview.text
        assertFalse("must not leak raw bold markers: $plain", plain.contains("**"))
        assertFalse("must not leak raw heading markers: $plain", plain.contains("###"))
        assertFalse("must not leak raw backticks: $plain", plain.contains("`"))
        assertFalse("must not leak raw link URL: $plain", plain.contains("https://example.com/doc"))
        assertTrue(plain.contains("摘要: 建议关注 背屏应用卡 与 API_V2 的 评审文档"))
        assertTrue(plain.contains("• 核对 snake_case_field 字段"))
        assertTrue(plain.contains("✓ 已对齐日程"))

        val boldStart = plain.indexOf("摘要")
        assertTrue(
            preview.spanStyles.any {
                it.start == boldStart && it.end == boldStart + 2 && it.item.fontWeight == FontWeight.SemiBold
            },
        )
        val italicStart = plain.indexOf("背屏应用卡")
        assertTrue(
            preview.spanStyles.any {
                it.start == italicStart && it.end == italicStart + 5 && it.item.fontStyle == FontStyle.Italic
            },
        )
        val codeStart = plain.indexOf("API_V2")
        assertTrue(
            preview.spanStyles.any {
                it.start == codeStart && it.end == codeStart + 6 && it.item.fontFamily == FontFamily.Monospace
            },
        )

        assertEquals("会前主动准备 · Q2/Q5", stripNoteMarkdownSyntax("### **会前主动准备** · `Q2/Q5`"))
    }

    @Test
    fun noteCardsAndDetailSheetRenderMarkdownWithoutRawAsterisks() {
        val store = AgentNotesStore(storageFile = null, clock = { 80_000L })
        store.add(
            title = "**会前主动准备** · Q2/Q5背屏AI应用卡日会",
            body = "**摘要**: 1. 明确今日议程，确认 1-2 个结论。\n2. 准备卡点清单并同步 [进展表](https://example.com)。",
            authorName = "赵匡胤",
            isMainPersona = true,
            conversationId = Uuid.random().toString(),
            sourceKind = AgentNoteSourceKind.CLOUD_PROACTIVE,
        )

        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                val state by store.state.collectAsState()
                val projection = buildNotesWallProjection(
                    notesState = state,
                    cloudCards = emptyList(),
                    mainPersonaName = "赵匡胤",
                )
                PersonalNotesWallContent(
                    projection = projection,
                    personaAvatar = null,
                    onMarkRead = { store.markRead(it.rawId) },
                    onTogglePin = { store.togglePinned(it.rawId) },
                    onArchive = { store.archive(it.rawId) },
                    onContinueInChat = {},
                    onOpenProactiveSettings = {},
                    nowMs = 100_000L,
                )
            }
        }

        // Card preview renders clean title and body without raw Markdown markers.
        compose.onNodeWithText("会前主动准备 · Q2/Q5背屏AI应用卡日会").assertIsDisplayed()
        compose.onNodeWithText("摘要:", substring = true).assertIsDisplayed()
        compose.onNodeWithText("**", substring = true).assertDoesNotExist()
        compose.onNodeWithText("https://example.com", substring = true).assertDoesNotExist()

        // Opening the detail sheet renders full Markdown via MarkdownBlock without raw `**`.
        compose.onNodeWithTag("notes-focus-card").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("note-detail-sheet").assertIsDisplayed()
        compose.onNodeWithTag("note-detail-markdown-body").assertIsDisplayed()
        compose.onNodeWithText("**", substring = true).assertDoesNotExist()
    }

    @Test
    fun buildNotesWallProjectionPrecomputesPreviewBodyAndBodyDiffersFromTitle() {
        val store = AgentNotesStore(storageFile = null, clock = { 100_000L })
        store.add(
            title = "今日要点",
            body = "**今日要点**",
            authorName = "Amber",
            isMainPersona = true,
        )
        store.add(
            title = "评审结论",
            body = "**关键项**: 补齐 `previewBody` 预计算",
            authorName = "Amber",
            isMainPersona = true,
        )

        val projection = buildNotesWallProjection(
            notesState = store.state.value,
            cloudCards = emptyList(),
            mainPersonaName = "Amber",
        )
        val all = listOfNotNull(projection.focusNote) + projection.gridNotes
        val sameAsTitle = all.first { it.title == "今日要点" }
        val distinctBody = all.first { it.title == "评审结论" }

        assertFalse(sameAsTitle.bodyDiffersFromTitle)
        assertTrue(distinctBody.bodyDiffersFromTitle)
        assertFalse(distinctBody.previewBody.text.contains("**"))
        assertTrue(distinctBody.previewBody.text.contains("关键项: 补齐 previewBody 预计算"))
        assertTrue(distinctBody.previewBody.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        assertTrue(distinctBody.previewBody.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
    }
}
