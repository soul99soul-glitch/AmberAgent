package app.amber.feature.ui.pages.personalagent

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.amber.feature.notes.AgentNoteSourceKind
import app.amber.feature.notes.AgentNotesStore
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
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
}
