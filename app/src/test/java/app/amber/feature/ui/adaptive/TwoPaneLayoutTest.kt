package app.amber.feature.ui.adaptive

import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import app.amber.agent.Screen
import app.amber.feature.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoPaneLayoutTest {
    @Test
    fun compactPhoneKeepsFullWidthSheetShell() {
        val portrait = resolveShellLayout(widthDp = 411f, heightDp = 914f)
        assertEquals(ShellTier.COMPACT, portrait.tier)
        assertEquals(StageMode.SHEET, portrait.stageMode)
        assertEquals(411, portrait.readingWidthDp)
        assertEquals(0, portrait.stageWidthDp)
        assertFalse(portrait.compactHeader)
        assertEquals(0, conversationOffsetX(portrait, inlineStageOpen = false))
        assertEquals(0, conversationOffsetX(portrait, inlineStageOpen = true))

        val edgeCompact = resolveShellLayout(widthDp = 599f, heightDp = 640f)
        assertEquals(ShellTier.COMPACT, edgeCompact.tier)
        assertFalse("compact tier never enables compactHeader", edgeCompact.compactHeader)
    }

    @Test
    fun mediumUnfoldedFoldableUsesCompactNonModalInlineSplitPane() {
        val squareFold = resolveShellLayout(widthDp = 750f, heightDp = 780f)
        assertEquals(ShellTier.MEDIUM, squareFold.tier)
        assertEquals(StageMode.INLINE, squareFold.stageMode)
        assertTrue(isInlineSplitPaneLayout(squareFold))
        assertEquals(640, squareFold.readingWidthDp)
        assertEquals(280, squareFold.stageWidthDp) // clamp(750 * 0.33 = 247.5, 280, 340) = 280
        assertFalse(squareFold.compactHeader)
        assertEquals(750, effectiveLeftPaneWidthDp(squareFold, inlineStageOpen = false))
        assertEquals(470, effectiveLeftPaneWidthDp(squareFold, inlineStageOpen = true))
        assertEquals(640, effectiveReadingWidthDp(squareFold, inlineStageOpen = false))
        assertEquals(470, effectiveReadingWidthDp(squareFold, inlineStageOpen = true))
        assertEquals(55, conversationOffsetX(squareFold, inlineStageOpen = false))
        assertEquals(0, conversationOffsetX(squareFold, inlineStageOpen = true))

        val wideMediumFold = resolveShellLayout(widthDp = 880f, heightDp = 780f)
        assertEquals(ShellTier.MEDIUM, wideMediumFold.tier)
        assertEquals(StageMode.INLINE, wideMediumFold.stageMode)
        assertEquals(292, wideMediumFold.stageWidthDp) // snap4(880 * 0.33 = 290.4 -> 292)
        assertTrue(wideMediumFold.stageWidthDp in WIDE_SPLIT_STAGE_MIN_WIDTH_DP..WIDE_SPLIT_STAGE_MAX_WIDTH_DP)

        val smallMedium = resolveShellLayout(widthDp = 600f, heightDp = 680f)
        assertEquals(ShellTier.MEDIUM, smallMedium.tier)
        assertEquals(StageMode.INLINE, smallMedium.stageMode)
        assertEquals(552, smallMedium.readingWidthDp) // min(600 - 48, 640) = 552
        assertEquals(280, smallMedium.stageWidthDp) // clamp(198, 280, 340) = 280
        assertEquals(320, effectiveLeftPaneWidthDp(smallMedium, inlineStageOpen = true))
        assertTrue(smallMedium.compactHeader)
    }

    @Test
    fun expandedWideFoldableAndTabletUseCompactMuseStyleSplitPane() {
        val wideFold = resolveShellLayout(widthDp = 940f, heightDp = 665f)
        assertEquals(ShellTier.EXPANDED, wideFold.tier)
        assertEquals(StageMode.INLINE, wideFold.stageMode)
        assertEquals(680, wideFold.readingWidthDp) // min(940 - 48, 680) = 680
        assertEquals(312, wideFold.stageWidthDp) // snap4(940 * 0.33 = 310.2 -> 312)
        assertTrue("short landscape foldable uses compactHeader", wideFold.compactHeader)
        assertEquals(628, effectiveLeftPaneWidthDp(wideFold, inlineStageOpen = true))
        assertEquals(628, effectiveReadingWidthDp(wideFold, inlineStageOpen = true))
        assertEquals(130, conversationOffsetX(wideFold, inlineStageOpen = false))
        assertEquals(0, conversationOffsetX(wideFold, inlineStageOpen = true))

        val tablet = resolveShellLayout(widthDp = 1280f, heightDp = 800f)
        assertEquals(ShellTier.EXPANDED, tablet.tier)
        assertEquals(StageMode.INLINE, tablet.stageMode)
        assertEquals(680, tablet.readingWidthDp)
        assertEquals(340, tablet.stageWidthDp) // capped at 340dp (never balloons to half-screen)
        assertFalse(tablet.compactHeader)
        assertEquals(940, effectiveLeftPaneWidthDp(tablet, inlineStageOpen = true))
        assertEquals(680, effectiveReadingWidthDp(tablet, inlineStageOpen = true))
        assertEquals(300, conversationOffsetX(tablet, inlineStageOpen = false))
        assertEquals(130, conversationOffsetX(tablet, inlineStageOpen = true))

        val edgeExpanded = resolveShellLayout(widthDp = 920f, heightDp = 720f)
        assertEquals(ShellTier.EXPANDED, edgeExpanded.tier)
        assertEquals(StageMode.INLINE, edgeExpanded.stageMode)
        assertEquals(680, edgeExpanded.readingWidthDp)
        assertEquals(304, edgeExpanded.stageWidthDp) // snap4(920 * 0.33 = 303.6 -> 304)
        assertFalse("height == 720 does not enable compactHeader", edgeExpanded.compactHeader)
    }

    @Test
    fun splitPaneAvatarAndBottomModeTabsVisibilityRulesTrackPersonaSidebarState() {
        val phone = resolveShellLayout(widthDp = 411f, heightDp = 914f)
        val foldable = resolveShellLayout(widthDp = 750f, heightDp = 780f)
        val tablet = resolveShellLayout(widthDp = 1280f, heightDp = 800f)

        val closed = ChatStageState(lastStageMode = StageMode.INLINE)
        val personaTasks = closed.openPersona(PersonaStageTab.TASKS, byUser = true, stageMode = StageMode.INLINE)
        val personaNotes = personaTasks.selectPersonaTab(PersonaStageTab.NOTES)
        val personaArtifacts = personaNotes.selectPersonaTab(PersonaStageTab.ARTIFACTS)
        val standaloneTasks = closed.open(StageContentKind.TASKS, byUser = true, stageMode = StageMode.INLINE)
        val standaloneNotes = closed.open(StageContentKind.NOTES, byUser = true, stageMode = StageMode.INLINE)
        val recapOpen = closed.open(StageContentKind.RECAP, byUser = true, stageMode = StageMode.INLINE)
        val runOpen = closed.openRun(StageRunSubKind.SANDBOX, byUser = true, stageMode = StageMode.INLINE)
        val reopenedClosed = personaArtifacts.close()

        // Compact phone keeps top avatar and bottom tabs visible regardless of stage state.
        assertFalse(isInlineSplitPaneLayout(phone))
        assertFalse(shouldHideTopBarPersonaAvatar(phone, closed))
        assertFalse(shouldHideTopBarPersonaAvatar(phone, personaTasks))
        assertTrue(shouldShowBottomModeTabs(phone, closed))
        assertTrue(shouldShowBottomModeTabs(phone, personaTasks))
        assertTrue(shouldShowBottomModeTabs(phone, standaloneTasks))

        // Unfolded foldable & tablet: closed state shows top avatar and bottom tabs.
        for (wide in listOf(foldable, tablet)) {
            assertTrue(isInlineSplitPaneLayout(wide))
            assertFalse(shouldHideTopBarPersonaAvatar(wide, closed))
            assertTrue(shouldShowBottomModeTabs(wide, closed))

            // Opening Persona split-pane hides top avatar and duplicate bottom mode tabs across all 3 tabs.
            for (personaState in listOf(personaTasks, personaNotes, personaArtifacts)) {
                assertTrue(shouldHideTopBarPersonaAvatar(wide, personaState))
                assertFalse(shouldShowBottomModeTabs(wide, personaState))
            }

            // Legacy/standalone Tasks or Notes stages still hide duplicate bottom mode tabs.
            for (standalone in listOf(standaloneTasks, standaloneNotes)) {
                assertFalse(shouldHideTopBarPersonaAvatar(wide, standalone))
                assertFalse(shouldShowBottomModeTabs(wide, standalone))
            }

            // Non-persona/non-tab right stages (Recap/Run) do not duplicate avatar or Tasks/Notes tabs.
            for (nonPersona in listOf(recapOpen, runOpen)) {
                assertFalse(shouldHideTopBarPersonaAvatar(wide, nonPersona))
                assertTrue(shouldShowBottomModeTabs(wide, nonPersona))
            }

            // Closing the right sidebar restores both top avatar and bottom mode tabs.
            assertFalse(shouldHideTopBarPersonaAvatar(wide, reopenedClosed))
            assertTrue(shouldShowBottomModeTabs(wide, reopenedClosed))
        }
    }

    @Test
    fun nonFiniteOrNonPositiveDimensionsFallbackSafelyToCompact() {
        val nanLayout = resolveShellLayout(Float.NaN, Float.POSITIVE_INFINITY)
        assertEquals(ShellTier.COMPACT, nanLayout.tier)
        assertEquals(0, nanLayout.windowWidthDp)
        assertEquals(0, nanLayout.readingWidthDp)
        assertEquals(0, conversationOffsetX(nanLayout, inlineStageOpen = true))
    }

    @Test
    fun standaloneChatReadingGutterRemainsConsistent() {
        assertEquals(0f, chatReadingGutter(411.dp).value, 0.01f)
        assertEquals(0f, chatReadingGutter(760.dp).value, 0.01f)
        assertEquals(20f, chatReadingGutter(800.dp).value, 0.01f)
    }

    @Test
    fun openingASessionFromHomeReplacesTheDetailInsteadOfStacking() {
        val stack = mutableListOf<NavKey>(Screen.SessionHome, Screen.Chat("a"))
        Navigator(stack).navigate(Screen.Chat("b")) {
            popUpTo(Screen.SessionHome)
            launchSingleTop = true
        }
        assertEquals(listOf(Screen.SessionHome, Screen.Chat("b")), stack)
    }
}
