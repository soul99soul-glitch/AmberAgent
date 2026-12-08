package app.amber.feature.ui.pages.chat

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatImeStageLayoutTest {

    @Test
    fun floatingDockReservesListEndSpaceWithoutMovingComposerBoundary() {
        val controller = ChatImeInsetsController(
            imeInsets = WindowInsets(bottom = 200),
            imeTargetInsets = WindowInsets(bottom = 240),
            navInsets = WindowInsets(bottom = 24),
            density = Density(1f),
            allowGpuTranslation = mutableStateOf(true),
        )
        controller.composerHeightPx = 80
        controller.bottomOverlayHeightPx = 56

        assertEquals(280.dp, controller.liveInnerPadding.calculateBottomPadding())
        assertEquals(160, controller.settledBottomClearancePx())
        assertEquals(160.dp, controller.restingInnerPadding.calculateBottomPadding())
        assertEquals(-176f, controller.timelineTranslationYPx(), 0.001f)

        controller.bottomOverlayHeightPx = 0
        assertEquals(280.dp, controller.liveInnerPadding.calculateBottomPadding())
        assertEquals(104, controller.settledBottomClearancePx())
    }

    @Test
    fun restingClosedUsesNavigationBarInsetWithZeroTranslation() {
        val g = resolveChatImeTimelineGeometry(
            imeBottomPx = 0,
            imeTargetBottomPx = 0,
            navBottomPx = 60,
            imeSettledFallback = false,
            allowGpuTranslation = true,
        )
        assertEquals(60, g.currentBottomInsetPx)
        assertEquals(60, g.settledBottomInsetPx)
        assertEquals(0f, g.timelineTranslationYPx, 0.001f)
        assertFalse(g.isImeAnimating)
    }

    @Test
    fun navBarOverlapZoneNeverDoubleSubtractsOrBounces() {
        // IME rising from 0 -> 60px while navBar is 60px: composer and timeline stay locked at 60px.
        for (ime in listOf(0, 15, 30, 59, 60)) {
            val g = resolveChatImeTimelineGeometry(
                imeBottomPx = ime,
                imeTargetBottomPx = 1006,
                navBottomPx = 60,
                imeSettledFallback = false,
                allowGpuTranslation = true,
            )
            assertEquals(60, g.currentBottomInsetPx)
            assertEquals(60, g.settledBottomInsetPx)
            assertEquals(0f, g.timelineTranslationYPx, 0.001f)
            assertTrue(g.isImeAnimating)
        }
    }

    @Test
    fun openAnimationKeepsSettledPaddingConstantAndHandsOffWithZeroVisualDelta() {
        val midOpen = resolveChatImeTimelineGeometry(
            imeBottomPx = 540,
            imeTargetBottomPx = 1006,
            navBottomPx = 60,
            imeSettledFallback = false,
            allowGpuTranslation = true,
        )
        assertEquals(540, midOpen.currentBottomInsetPx)
        assertEquals(60, midOpen.settledBottomInsetPx)
        assertEquals(-480f, midOpen.timelineTranslationYPx, 0.001f)
        assertTrue(midOpen.isImeAnimating)

        // Last animated frame vs settled open frame must place item 0 at the exact same Y.
        val lastAnimFrame = resolveChatImeTimelineGeometry(
            imeBottomPx = 1005,
            imeTargetBottomPx = 1006,
            navBottomPx = 60,
            imeSettledFallback = false,
            allowGpuTranslation = true,
        )
        val settledOpen = resolveChatImeTimelineGeometry(
            imeBottomPx = 1006,
            imeTargetBottomPx = 1006,
            navBottomPx = 60,
            imeSettledFallback = false,
            allowGpuTranslation = true,
        )
        val visualOffsetBefore = lastAnimFrame.settledBottomInsetPx - lastAnimFrame.timelineTranslationYPx
        val visualOffsetAfter = settledOpen.settledBottomInsetPx - settledOpen.timelineTranslationYPx
        assertEquals(1005f, visualOffsetBefore, 0.001f)
        assertEquals(1006f, visualOffsetAfter, 0.001f)
        assertEquals(1006, settledOpen.settledBottomInsetPx)
        assertEquals(0f, settledOpen.timelineTranslationYPx, 0.001f)
        assertFalse(settledOpen.isImeAnimating)
    }

    @Test
    fun closeFrameZeroSwitchesSettledPaddingWithZeroVisualJump() {
        val settledOpen = resolveChatImeTimelineGeometry(
            imeBottomPx = 1006,
            imeTargetBottomPx = 1006,
            navBottomPx = 60,
            imeSettledFallback = false,
            allowGpuTranslation = true,
        )
        val closeFrame0 = resolveChatImeTimelineGeometry(
            imeBottomPx = 1006,
            imeTargetBottomPx = 0,
            navBottomPx = 60,
            imeSettledFallback = false,
            allowGpuTranslation = true,
        )
        val visualBefore = settledOpen.settledBottomInsetPx - settledOpen.timelineTranslationYPx
        val visualAfter = closeFrame0.settledBottomInsetPx - closeFrame0.timelineTranslationYPx
        assertEquals(visualBefore, visualAfter, 0.001f)
        assertEquals(60, closeFrame0.settledBottomInsetPx)
        assertEquals(-946f, closeFrame0.timelineTranslationYPx, 0.001f)
        assertTrue(closeFrame0.isImeAnimating)
    }

    @Test
    fun sendStageOrTopClampedFallsBackToDirectLayoutWithoutGpuTranslation() {
        val g = resolveChatImeTimelineGeometry(
            imeBottomPx = 540,
            imeTargetBottomPx = 0,
            navBottomPx = 60,
            imeSettledFallback = false,
            allowGpuTranslation = false,
        )
        assertEquals(540, g.currentBottomInsetPx)
        assertEquals(540, g.settledBottomInsetPx)
        assertEquals(0f, g.timelineTranslationYPx, 0.001f)
    }

    @Test
    fun oemSettledFallbackCommitsRealPaddingWhenTargetNeverMatches() {
        val g = resolveChatImeTimelineGeometry(
            imeBottomPx = 1006,
            imeTargetBottomPx = 0,
            navBottomPx = 60,
            imeSettledFallback = true,
            allowGpuTranslation = true,
        )
        assertEquals(1006, g.currentBottomInsetPx)
        assertEquals(1006, g.settledBottomInsetPx)
        assertEquals(0f, g.timelineTranslationYPx, 0.001f)
        assertFalse(g.isImeAnimating)
    }
}
