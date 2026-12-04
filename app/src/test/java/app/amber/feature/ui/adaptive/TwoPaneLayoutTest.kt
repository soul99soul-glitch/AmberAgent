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
    fun mediumSquareFoldableUsesCenteredReadingColumnAndOverlayStage() {
        val squareFold = resolveShellLayout(widthDp = 750f, heightDp = 780f)
        assertEquals(ShellTier.MEDIUM, squareFold.tier)
        assertEquals(StageMode.OVERLAY, squareFold.stageMode)
        assertEquals(600, squareFold.readingWidthDp)
        assertEquals(436, squareFold.stageWidthDp) // snap4(750 * 0.58 = 435 -> 436)
        assertFalse(squareFold.compactHeader)
        assertEquals(75, conversationOffsetX(squareFold, inlineStageOpen = false))
        assertEquals(75, conversationOffsetX(squareFold, inlineStageOpen = true))

        val smallMedium = resolveShellLayout(widthDp = 600f, heightDp = 680f)
        assertEquals(ShellTier.MEDIUM, smallMedium.tier)
        assertEquals(552, smallMedium.readingWidthDp) // min(600 - 48, 600) = 552
        assertEquals(380, smallMedium.stageWidthDp) // clamp(348, 380, 480) = 380
        assertTrue(smallMedium.compactHeader)
    }

    @Test
    fun expandedWideFoldableAndTabletUseZeroReflowInlineStage() {
        val wideFold = resolveShellLayout(widthDp = 940f, heightDp = 665f)
        assertEquals(ShellTier.EXPANDED, wideFold.tier)
        assertEquals(StageMode.INLINE, wideFold.stageMode)
        assertEquals(560, wideFold.readingWidthDp) // clamp(940 - 380 = 560, 480, 560)
        assertEquals(380, wideFold.stageWidthDp) // max(360, 940 - 560)
        assertTrue("short landscape foldable uses compactHeader", wideFold.compactHeader)

        // Zero-reflow check: readingWidthDp is constant, only offsetX shifts from centered to 0.
        assertEquals(190, conversationOffsetX(wideFold, inlineStageOpen = false))
        assertEquals(0, conversationOffsetX(wideFold, inlineStageOpen = true))

        val tablet = resolveShellLayout(widthDp = 1280f, heightDp = 800f)
        assertEquals(ShellTier.EXPANDED, tablet.tier)
        assertEquals(StageMode.INLINE, tablet.stageMode)
        assertEquals(560, tablet.readingWidthDp)
        assertEquals(720, tablet.stageWidthDp)
        assertFalse(tablet.compactHeader)
        assertEquals(360, conversationOffsetX(tablet, inlineStageOpen = false))
        assertEquals(0, conversationOffsetX(tablet, inlineStageOpen = true))

        val edgeExpanded = resolveShellLayout(widthDp = 920f, heightDp = 720f)
        assertEquals(ShellTier.EXPANDED, edgeExpanded.tier)
        assertEquals(540, edgeExpanded.readingWidthDp) // snap4(920 - 380 = 540)
        assertEquals(380, edgeExpanded.stageWidthDp)
        assertFalse("height == 720 does not enable compactHeader", edgeExpanded.compactHeader)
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
