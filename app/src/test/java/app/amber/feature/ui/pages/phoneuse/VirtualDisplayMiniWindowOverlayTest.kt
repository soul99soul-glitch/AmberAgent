package app.amber.feature.ui.pages.phoneuse

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.amber.core.automation.AccessibilityController
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.VirtualDisplaySessionStateTest
import app.amber.core.automation.display.VirtualDisplaySession
import app.amber.core.automation.display.VirtualDisplaySessionState
import app.amber.core.automation.display.VirtualDisplayFrameSource
import app.amber.core.automation.display.PhoneDisplayMode
import app.amber.core.automation.display.PhoneDisplaySession
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.settings.VirtualDisplayWindowMode
import app.amber.feature.ui.theme.AmberLight
import app.amber.feature.ui.theme.LocalAmberTokens
import org.junit.After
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
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w400dp-h800dp-xxhdpi")
class VirtualDisplayMiniWindowOverlayTest {

    @get:Rule
    val compose = createComposeRule()

    @After
    fun tearDown() {
        VirtualDisplayRunRegistry.clearForTest()
    }

    private fun fakeSession(): PhoneDisplaySession = object : PhoneDisplaySession {
        override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL
        override val displayId: Int = 7
        override val generation: Long = 1L
        override val controller: AccessibilityController
            get() = error("unused in mini window UI test")

        override suspend fun launchTarget(): Boolean = true
        override suspend fun close(reason: String) = Unit
    }

    @Test
    fun disconnectDisablesResumeButRetainsStop() = assertDisconnected(VirtualDisplaySessionState.SAFE_PAUSED)

    @Test
    fun interruptedOperationShowsUnknownWithoutReplay() = assertDisconnected(VirtualDisplaySessionState.OUTCOME_UNKNOWN)

    private fun assertDisconnected(fault: VirtualDisplaySessionState) {
        val port = VirtualDisplaySessionStateTest.StubFrameReaderPort()
        val session = VirtualDisplaySession(
            "test", "test.app", 7, 1, 90, 160, 320,
            VirtualDisplaySessionStateTest.FakeConnectedBridge(),
            VirtualDisplayFrameSource(90, 160, port, ownWorkerThread = false),
        )
        var stops = 0
        val run = ActiveVirtualDisplayRun("test", "test.app", "task", session,
            onResumeRequested = { error("must not resume an invalid session") },
            onEmergencyStopRequested = { stops++ },
        )
        VirtualDisplayRunRegistry.register(run)
        compose.setContent {
            CompositionLocalProvider(LocalAmberTokens provides AmberLight) {
                VirtualDisplayMiniWindowOverlay(onOpenLive = { error("invalid preview") })
            }
        }
        compose.onNodeWithTag("vd-mini-window-pause-resume").performClick()
        compose.runOnIdle { session.invalidate("disconnected", fault) }
        compose.onNodeWithText("请重开虚拟屏", substring = true).assertIsDisplayed()
        if (fault == VirtualDisplaySessionState.OUTCOME_UNKNOWN) {
            compose.onNodeWithText("结果未知", substring = true).assertIsDisplayed()
        }
        compose.onNodeWithTag("vd-mini-window-pause-resume").assertIsNotEnabled()
        compose.onNodeWithTag("vd-mini-window-preview").assertIsNotEnabled()
        compose.onNodeWithTag("vd-mini-window-mute").assertDoesNotExist()
        assertTrue(port.closed)
        run.resume()
        assertEquals(VirtualDisplayRunControlState.PAUSED, run.controlState.value)
        compose.onNodeWithTag("vd-mini-window-stop").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, stops) }
    }

    @Test
    fun clampAndEdgeSnapKeepMiniWindowWithinSafeBounds() {
        val (clampedX, clampedY) = clampMiniWindowOffset(
            x = -100f,
            y = 10f,
            windowWidthPx = 400f,
            windowHeightPx = 700f,
            containerWidthPx = 1080f,
            containerHeightPx = 2400f,
            edgeMarginPx = 36f,
            topSafePx = 200f,
            bottomSafePx = 360f,
        )
        assertEquals(36f, clampedX, 0.01f)
        assertEquals(200f, clampedY, 0.01f)

        val leftSnap = snapMiniWindowHorizontalEdge(
            currentX = 120f,
            windowWidthPx = 400f,
            containerWidthPx = 1080f,
            edgeMarginPx = 36f,
        )
        val rightSnap = snapMiniWindowHorizontalEdge(
            currentX = 520f,
            windowWidthPx = 400f,
            containerWidthPx = 1080f,
            edgeMarginPx = 36f,
        )
        assertEquals(36f, leftSnap, 0.01f)
        assertEquals(644f, rightSnap, 0.01f)
    }

    @Test
    fun miniWindowHidesWithoutRun_showsOnRegister_andControlsPauseMinimizeExpandStop() {
        VirtualDisplayRunRegistry.clearForTest()
        var openedLiveRunId: String? = null
        var pauseCount = 0
        var resumeCount = 0
        var stopCount = 0

        compose.setContent {
            CompositionLocalProvider(LocalAmberTokens provides AmberLight) {
                MaterialTheme {
                    VirtualDisplayMiniWindowOverlay(
                        onOpenLive = { openedLiveRunId = it },
                    )
                }
            }
        }

        // 1) Hidden when no active run exists.
        compose.waitForIdle()
        compose.onNodeWithTag("vd-mini-window").assertDoesNotExist()
        compose.onNodeWithTag("vd-mini-window-pill").assertDoesNotExist()

        // 2) Appears automatically when a virtual display run registers.
        val run = ActiveVirtualDisplayRun(
            runId = "vd-run-xhs",
            packageName = "com.xingin.xhs",
            goal = "刷一下 GPT6.2 的相关内容",
            session = fakeSession(),
            frameSource = null,
            onPauseRequested = { pauseCount++ },
            onResumeRequested = { resumeCount++ },
            onEmergencyStopRequested = { stopCount++ },
        )
        VirtualDisplayRunRegistry.register(run)
        compose.waitForIdle()

        compose.onNodeWithTag("vd-mini-window").assertIsDisplayed()
        compose.onNodeWithText("com.xingin.xhs").assertIsDisplayed()

        // 2b) Floating preview viewport matches exact 9:16 portrait ratio (no 212dp clamp / pillarbox).
        val previewBounds = compose.onNodeWithTag("vd-mini-window-preview").getUnclippedBoundsInRoot()
        val previewAspect = previewBounds.width.value / previewBounds.height.value
        assertEquals(9f / 16f, previewAspect, 0.02f)

        // 3) Pause / Resume controls update run controlState cleanly.
        compose.onNodeWithTag("vd-mini-window-pause-resume").performClick()
        compose.waitForIdle()
        assertEquals(VirtualDisplayRunControlState.PAUSED, run.controlState.value)
        assertEquals(1, pauseCount)

        compose.onNodeWithTag("vd-mini-window-pause-resume").performClick()
        compose.waitForIdle()
        assertEquals(VirtualDisplayRunControlState.RUNNING, run.controlState.value)
        assertEquals(1, resumeCount)

        // 4) Expand navigates to PhoneUseLive(runId).
        compose.onNodeWithTag("vd-mini-window-expand").assertDoesNotExist()
        val previewCenter = compose.onNodeWithTag("vd-mini-window-preview").fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput { click(previewCenter) }
        assertEquals("vd-run-xhs", openedLiveRunId)

        // 5) Minimize collapses into floating pill; tapping pill restores mini window.
        val expanded = compose.onNodeWithTag("vd-mini-window").getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("vd-mini-window-minimize").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(80)
        compose.waitForIdle()
        val midway = compose.onNodeWithTag("vd-mini-window-pill").getUnclippedBoundsInRoot()
        assertEquals(expanded.right.value, midway.right.value, 1f)
        assertTrue(midway.height < expanded.height && midway.height.value > 34f)
        compose.onNodeWithTag("vd-mini-window-preview", useUnmergedTree = true).assertExists()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithTag("vd-mini-window").assertDoesNotExist()
        compose.onNodeWithTag("vd-mini-window-pill").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("vd-mini-window").assertIsDisplayed()

        val title = compose.onNodeWithTag("vd-mini-window-title").fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput { swipe(title, Offset(40f, title.y), 250) }
        compose.waitForIdle()
        val left = compose.onNodeWithTag("vd-mini-window").getUnclippedBoundsInRoot().left
        assertEquals(12f, left.value, 1f)
        compose.onNodeWithTag("vd-mini-window-minimize").performClick()
        compose.waitForIdle()
        assertEquals(left.value, compose.onNodeWithTag("vd-mini-window-pill").getUnclippedBoundsInRoot().left.value, 1f)
        compose.onNodeWithTag("vd-mini-window-pill").performClick()
        compose.waitForIdle()

        // 6) Emergency stop invokes stop callback and sets STOPPED state.
        compose.onNodeWithTag("vd-mini-window-stop").performClick()
        compose.waitForIdle()
        assertEquals(VirtualDisplayRunControlState.STOPPED, run.controlState.value)
        assertTrue(stopCount == 1)

        // 7) Unregistering hides the floating mini window cleanly.
        VirtualDisplayRunRegistry.unregister(run.runId, run)
        compose.waitForIdle()
        compose.onNodeWithTag("vd-mini-window").assertDoesNotExist()
    }

    @Test
    fun voiceCallForceFloatingShowsDockedRun_minimizesToFloatingPill_andRaisesBottomSafePadding() {
        assertEquals(156.dp, resolveMiniWindowBottomSafePadding(navBottom = 24.dp))
        assertEquals(
            220.dp,
            resolveMiniWindowBottomSafePadding(
                navBottom = 24.dp,
                extraBottomSafePadding = MiniWindowVoiceCallExtraBottomSafePadding,
            ),
        )

        VirtualDisplayRunRegistry.clearForTest()
        val run = ActiveVirtualDisplayRun(
            runId = "vd-run-voice",
            packageName = "com.xingin.xhs",
            goal = "查一下实时路况",
            session = fakeSession(),
            frameSource = null,
            onPauseRequested = {},
            onResumeRequested = {},
            onEmergencyStopRequested = {},
        )
        VirtualDisplayRunRegistry.register(run)
        VirtualDisplayRunRegistry.dockToPreview(run.runId)

        compose.setContent {
            CompositionLocalProvider(LocalAmberTokens provides AmberLight) {
                MaterialTheme {
                    VirtualDisplayMiniWindowOverlay(
                        onOpenLive = {},
                        windowMode = VirtualDisplayWindowMode.DOCKED,
                        dockToPreviewOnMinimize = false,
                        forceFloating = true,
                        extraBottomSafePadding = MiniWindowVoiceCallExtraBottomSafePadding,
                    )
                }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithTag("vd-mini-window").assertIsDisplayed()

        // Minimizing during voice call collapses into floating pill rather than vanishing into hidden dock.
        compose.onNodeWithTag("vd-mini-window-minimize").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("vd-mini-window").assertDoesNotExist()
        compose.onNodeWithTag("vd-mini-window-pill").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("vd-mini-window").assertIsDisplayed()
    }

    @Test
    fun floatingMiniWindowHidesDuringHardwareScreenOffAndRestoresWhenScreenTurnsOn() {
        val run = ActiveVirtualDisplayRun(
            runId = "vd-run-screen-off",
            packageName = "com.xingin.xhs",
            goal = "息屏运行测试",
            session = fakeSession(),
        )
        assertTrue(
            shouldShowFloatingVirtualDisplayWindow(
                activeRun = run,
                windowMode = VirtualDisplayWindowMode.FLOATING,
                dockedRunIds = emptySet(),
                forceFloating = true,
                mainDisplayPoweredOff = false,
            ),
        )
        assertTrue(
            !shouldShowFloatingVirtualDisplayWindow(
                activeRun = run,
                windowMode = VirtualDisplayWindowMode.FLOATING,
                dockedRunIds = emptySet(),
                forceFloating = true,
                mainDisplayPoweredOff = true,
            ),
        )
    }
}
