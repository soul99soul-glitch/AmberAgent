package app.amber.feature.ui.components.ai

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import app.amber.core.automation.AccessibilityController
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.PhoneDisplayMode
import app.amber.core.automation.display.PhoneDisplaySession
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.settings.VirtualDisplayWindowMode
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.feature.runtime.ToolActivityStatus
import app.amber.feature.ui.theme.AmberLight
import app.amber.feature.ui.theme.LocalAmberTokens
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w400dp-h800dp-xxhdpi")
class DockedVirtualDisplayPeekBarTest {

    @get:Rule
    val compose = createComposeRule()

    @After
    fun tearDown() {
        VirtualDisplayRunRegistry.clearForTest()
    }

    private fun fakeSession(): PhoneDisplaySession = object : PhoneDisplaySession {
        override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL
        override val displayId: Int = 11
        override val generation: Long = 1L
        override val controller: AccessibilityController
            get() = error("unused in docked peek bar UI test")

        override suspend fun launchTarget(): Boolean = true
        override suspend fun close(reason: String) = Unit
    }

    @Test
    fun dockedPeekBarUsesNineSixteenRatioShowsAppNameOmitsTakeoverBannerAndOpensLiveOnEitherTap() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)
        val pkgName = "com.xiaomi.work.docktest"
        val appInfo = ApplicationInfo().apply {
            packageName = pkgName
            nonLocalizedLabel = "小米办公 Pro"
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkgName
            applicationInfo = appInfo
        }
        shadowPm.installPackage(pkgInfo)

        val run = ActiveVirtualDisplayRun(
            runId = "vd-dock-1",
            packageName = pkgName,
            goal = "查看群消息",
            session = fakeSession(),
            frameSource = null,
            onPauseRequested = {},
            onResumeRequested = {},
            onEmergencyStopRequested = {},
        )
        VirtualDisplayRunRegistry.register(run)

        val openedLiveRunIds = mutableListOf<String>()
        var sheetOpenCalls = 0
        val runningScreenActivity = SandboxActivityUiState(
            toolCallId = "sc-dock-1",
            toolName = "screen_screenshot",
            title = "正在看看页面内容",
            status = ToolActivityStatus.RUNNING,
            stepIndex = 3,
            stepTotal = 3,
        )

        compose.setContent {
            CompositionLocalProvider(LocalAmberTokens provides AmberLight) {
                MaterialTheme {
                    SandboxPeekBar(
                        activity = runningScreenActivity,
                        onOpen = { sheetOpenCalls++ },
                        onCancel = null,
                        onPrevious = null,
                        onNext = null,
                        virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED,
                        onOpenVirtualDisplayLive = { openedLiveRunIds += it },
                    )
                }
            }
        }

        compose.waitForIdle()

        // 1) Takeover banner ("自动操作屏幕中" / "我来操作") is completely removed.
        compose.onNodeWithText("自动操作屏幕中", substring = true).assertDoesNotExist()
        compose.onNodeWithText("我来操作", substring = true).assertDoesNotExist()

        // 2) Docked thumbnail is exact 9:16 portrait ratio.
        val tileBounds = compose.onNodeWithTag("operation-preview-tile").getUnclippedBoundsInRoot()
        val tileAspect = tileBounds.width.value / tileBounds.height.value
        assertEquals(9f / 16f, tileAspect, 0.02f)

        // 3) Bottom label displays smartly truncated App name ("小米办公"), never fixed "虚拟屏" or package ID.
        compose.onNodeWithTag("operation-preview-vd-badge", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("小米办公", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(pkgName, substring = true, useUnmergedTree = true).assertDoesNotExist()

        // 4) Tapping either thumbnail or status pill opens enlarged live view, never engineering JSON sheet.
        compose.onNodeWithTag("operation-preview-tile").performClick()
        compose.onNodeWithTag("operation-preview-status-pill").performClick()
        compose.waitForIdle()
        assertEquals(listOf("vd-dock-1", "vd-dock-1"), openedLiveRunIds)
        assertEquals(0, sheetOpenCalls)
    }
}
