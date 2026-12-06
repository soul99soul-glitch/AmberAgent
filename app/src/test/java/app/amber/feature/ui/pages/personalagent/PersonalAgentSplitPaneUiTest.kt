package app.amber.feature.ui.pages.personalagent

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.ui.adaptive.ChatStageController
import app.amber.feature.ui.adaptive.ChatStageState
import app.amber.feature.ui.adaptive.PersonaStageTab
import app.amber.feature.ui.adaptive.StageMode
import app.amber.feature.ui.adaptive.resolveShellLayout
import app.amber.feature.ui.adaptive.shouldHideTopBarPersonaAvatar
import app.amber.feature.ui.adaptive.shouldShowBottomModeTabs
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w750dp-h780dp-xhdpi")
class PersonalAgentSplitPaneUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun foldableSplitPane_opensCompactRightSidebar_hidesTopAvatarAndBottomTabs_keepsLeftInteractive_andRestoresOnClose() {
        stopKoin()
        startKoin {
            modules(module { single { AgentPersonaAvatarStore(ApplicationProvider.getApplicationContext()) } })
        }
        try {
            val layout = resolveShellLayout(widthDp = 750f, heightDp = 780f)
            assertEquals(StageMode.INLINE, layout.stageMode)
            assertEquals(280, layout.stageWidthDp)

            var leftChatClicks = 0
            var personaEdits = 0

            compose.setContent {
                val controller = remember {
                    ChatStageController(ChatStageState(lastStageMode = layout.stageMode))
                }
                val stageState = controller.state
                val hideAvatar = shouldHideTopBarPersonaAvatar(layout, stageState)
                val showBottomTabs = shouldShowBottomModeTabs(layout, stageState)

                Row(modifier = Modifier.width(750.dp).height(780.dp)) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .testTag("personal-agent-split-left-pane"),
                    ) {
                        Column(modifier = Modifier.fillMaxSize()) {
                            PersonalAgentTopChrome(
                                topicLabel = "Amber",
                                generating = false,
                                shelfOpen = false,
                                shelfItemCount = 2,
                                onOpenWorkspace = {},
                                onOpenAgentSoul = {
                                    controller.openPersona(byUser = true, stageMode = layout.stageMode)
                                },
                                onTopicClick = {},
                                onStop = {},
                                onToggleShelf = {},
                                compactHeader = layout.compactHeader,
                                hideCenterPersonaAvatar = hideAvatar,
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .testTag("split-pane-left-chat-area")
                                    .clickable { leftChatClicks++ },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("对话区域")
                            }
                            PersonalAgentBottomBar(
                                selectedTab = PersonalAgentModeTab.CHAT,
                                activeTaskCount = 2,
                                selectedRole = null,
                                cloud = MacGatewayRepository.State(loaded = true),
                                mac = MacGatewayRepository.State(loaded = true),
                                onSelectChat = { controller.close() },
                                onOpenTasks = {
                                    controller.openPersona(PersonaStageTab.TASKS, byUser = true, stageMode = layout.stageMode)
                                },
                                onOpenCenter = {
                                    controller.openPersona(PersonaStageTab.NOTES, byUser = true, stageMode = layout.stageMode)
                                },
                                onSelectHost = {},
                                onOpenGatewayPairing = {},
                                showModeTabs = showBottomTabs,
                            )
                        }
                    }

                    PersonalAgentInlineSplitPane(
                        stageState = stageState,
                        stageMode = layout.stageMode,
                        stageWidthDp = layout.stageWidthDp,
                        heroInfo = PersonaStageHeroInfo(
                            displayName = "Amber",
                            statusText = "本机",
                            isLiveReady = true,
                            generating = false,
                        ),
                        activeTaskCount = 2,
                        unreadNotesCount = 1,
                        artifactCount = 3,
                        recapNodeCount = 0,
                        recapLoading = false,
                        selectedArtifact = null,
                        onClose = { controller.close() },
                        onTogglePin = {},
                        onOpenPersonaEditor = { personaEdits++ },
                        onSelectPersonaTab = { controller.selectPersonaTab(it) },
                        onBackToArtifactShelf = { controller.backToArtifactShelf() },
                        onOpenProactiveSettings = {},
                        onRefreshRecap = {},
                        tasksBody = { Text("任务列表内容", modifier = Modifier.testTag("split-body-tasks")) },
                        notesBody = { Text("动态列表内容", modifier = Modifier.testTag("split-body-notes")) },
                        artifactsShelfBody = { Text("产物列表内容", modifier = Modifier.testTag("split-body-artifacts")) },
                        artifactDetailBody = {},
                        recapBody = {},
                        runBody = {},
                    )
                }
            }

            // 1. Closed state: full-width left pane, top avatar visible, bottom mode tabs visible, no sidebar.
            compose.waitForIdle()
            val closedLeftBounds = compose.onNodeWithTag("personal-agent-split-left-pane").getUnclippedBoundsInRoot()
            val closedMenuBounds = compose.onNodeWithTag("personal-agent-more").getUnclippedBoundsInRoot()
            assertTrue("expected 750dp left pane when closed, got ${closedLeftBounds.width}", abs(closedLeftBounds.width.value - 750f) <= 1f)
            compose.onNodeWithTag("chat-header-agent-soul").assertIsDisplayed()
            compose.onNodeWithTag("personal-agent-mode-tabs").assertIsDisplayed()
            compose.onNodeWithTag("personal-agent-host-pill").assertIsDisplayed()
            compose.onNodeWithTag("personal-agent-stage-inline").assertDoesNotExist()
            compose.onNodeWithTag("personal-agent-stage-scrim").assertDoesNotExist()

            // 2. Tap top-bar Personal Agent avatar -> compact 280dp non-modal split-pane opens on right.
            compose.onNodeWithTag("chat-header-agent-soul").performClick()
            compose.waitForIdle()

            // Top-left menu button remains vertically stationary (zero 4dp jump when center avatar hides).
            val openMenuBounds = compose.onNodeWithTag("personal-agent-more").getUnclippedBoundsInRoot()
            assertTrue(
                "expected top-left menu button y to remain stationary (closed=${closedMenuBounds.top}, open=${openMenuBounds.top})",
                abs(openMenuBounds.top.value - closedMenuBounds.top.value) <= 0.5f,
            )

            // No modal scrim; right fixed sidebar is 280dp with 1dp divider; left pane shrinks smoothly to 470dp.
            compose.onNodeWithTag("personal-agent-stage-scrim").assertDoesNotExist()
            compose.onNodeWithTag("personal-agent-stage-inline").assertIsDisplayed()
            compose.onNodeWithTag("personal-agent-stage-divider").assertIsDisplayed()
            val openLeftBounds = compose.onNodeWithTag("personal-agent-split-left-pane").getUnclippedBoundsInRoot()
            val rightPaneBounds = compose.onNodeWithTag("personal-agent-stage-inline").getUnclippedBoundsInRoot()
            val dividerBounds = compose.onNodeWithTag("personal-agent-stage-divider").getUnclippedBoundsInRoot()
            assertTrue("expected 470dp left pane when open, got ${openLeftBounds.width}", abs(openLeftBounds.width.value - 470f) <= 1f)
            assertTrue("expected 280dp right sidebar, got ${rightPaneBounds.width}", abs(rightPaneBounds.width.value - 280f) <= 1f)
            assertTrue("expected 1dp vertical divider, got ${dividerBounds.width}", abs(dividerBounds.width.value - 1f) <= 0.5f)
            assertTrue("left and right panes must not overlap", openLeftBounds.right <= rightPaneBounds.left + 0.5.dp)

            // Top-bar avatar smoothly hid; duplicate bottom-left tabs hid; host pill stays visible.
            compose.onNodeWithTag("chat-header-agent-soul").assertDoesNotExist()
            compose.onNodeWithTag("personal-agent-mode-tabs").assertDoesNotExist()
            compose.onNodeWithTag("personal-agent-host-pill").assertIsDisplayed()

            // Left conversation area remains fully interactive with sidebar open.
            compose.onNodeWithTag("split-pane-left-chat-area").performClick()
            assertEquals(1, leftChatClicks)

            // Right sidebar hero + 3 tabs (任务 / 动态 / 产物) render and switch cleanly.
            compose.onNodeWithTag("persona-stage-hero-avatar").assertIsDisplayed()
            compose.onNodeWithTag("persona-stage-edit-pencil").assertIsDisplayed().performClick()
            assertEquals(1, personaEdits)
            compose.onNodeWithText("Amber").assertIsDisplayed()
            compose.onNodeWithTag("split-body-tasks").assertIsDisplayed()

            compose.onNodeWithTag("persona-stage-tab-notes").assertIsDisplayed().performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("split-body-notes").assertIsDisplayed()

            compose.onNodeWithTag("persona-stage-tab-artifacts").assertIsDisplayed().performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("split-body-artifacts").assertIsDisplayed()

            // 3. Tap × close button -> sidebar closes, left expands back to 750dp, top avatar & bottom tabs restore.
            compose.onNodeWithTag("stage-close-button").assertIsDisplayed().performClick()
            compose.waitForIdle()

            compose.onNodeWithTag("personal-agent-stage-inline").assertDoesNotExist()
            val restoredLeftBounds = compose.onNodeWithTag("personal-agent-split-left-pane").getUnclippedBoundsInRoot()
            assertTrue("expected 750dp left pane after close, got ${restoredLeftBounds.width}", abs(restoredLeftBounds.width.value - 750f) <= 1f)
            compose.onNodeWithTag("chat-header-agent-soul").assertIsDisplayed()
            compose.onNodeWithTag("personal-agent-mode-tabs").assertIsDisplayed()
            compose.onNodeWithTag("personal-agent-host-pill").assertIsDisplayed()

            // 4. Tap bottom "动态" tab -> opens split-pane directly on 动态 tab and hides top avatar + bottom tabs.
            compose.onNodeWithTag("personal-agent-tab-center").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("personal-agent-stage-inline").assertIsDisplayed()
            compose.onNodeWithTag("split-body-notes").assertIsDisplayed()
            compose.onNodeWithTag("chat-header-agent-soul").assertDoesNotExist()
            compose.onNodeWithTag("personal-agent-mode-tabs").assertDoesNotExist()
        } finally {
            stopKoin()
        }
    }

    @Test
    fun compactPhoneLayout_neverOpensInlineSplitPane_andKeepsTopAvatarAndBottomModeTabsVisible() {
        stopKoin()
        startKoin {
            modules(module { single { AgentPersonaAvatarStore(ApplicationProvider.getApplicationContext()) } })
        }
        try {
            val phoneLayout = resolveShellLayout(widthDp = 411f, heightDp = 914f)
            assertEquals(StageMode.SHEET, phoneLayout.stageMode)

            var directSoulClicks = 0
            compose.setContent {
                val controller = remember {
                    ChatStageController(ChatStageState(lastStageMode = phoneLayout.stageMode))
                }
                val stageState = controller.state
                Row(modifier = Modifier.width(411.dp).height(780.dp)) {
                    Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        PersonalAgentTopChrome(
                            topicLabel = "Amber",
                            generating = false,
                            shelfOpen = false,
                            shelfItemCount = 0,
                            onOpenWorkspace = {},
                            onOpenAgentSoul = { directSoulClicks++ },
                            onTopicClick = {},
                            onStop = {},
                            onToggleShelf = {},
                            compactHeader = phoneLayout.compactHeader,
                            hideCenterPersonaAvatar = shouldHideTopBarPersonaAvatar(phoneLayout, stageState),
                        )
                        Spacer(Modifier.weight(1f))
                        PersonalAgentBottomBar(
                            selectedTab = PersonalAgentModeTab.CHAT,
                            activeTaskCount = 1,
                            selectedRole = null,
                            cloud = MacGatewayRepository.State(loaded = true),
                            mac = MacGatewayRepository.State(loaded = true),
                            onSelectChat = {},
                            onOpenTasks = {},
                            onOpenCenter = {},
                            onSelectHost = {},
                            onOpenGatewayPairing = {},
                            showModeTabs = shouldShowBottomModeTabs(phoneLayout, stageState),
                        )
                    }
                    PersonalAgentInlineSplitPane(
                        stageState = stageState,
                        stageMode = phoneLayout.stageMode,
                        stageWidthDp = phoneLayout.stageWidthDp,
                        heroInfo = PersonaStageHeroInfo("Amber", "本机", isLiveReady = true, generating = false),
                        activeTaskCount = 1,
                        unreadNotesCount = 0,
                        artifactCount = 0,
                        recapNodeCount = 0,
                        recapLoading = false,
                        selectedArtifact = null,
                        onClose = {},
                        onTogglePin = {},
                        onOpenPersonaEditor = {},
                        onSelectPersonaTab = {},
                        onBackToArtifactShelf = {},
                        onOpenProactiveSettings = {},
                        onRefreshRecap = {},
                        tasksBody = {},
                        notesBody = {},
                        artifactsShelfBody = {},
                        artifactDetailBody = {},
                        recapBody = {},
                        runBody = {},
                    )
                }
            }

            compose.waitForIdle()
            compose.onNodeWithTag("chat-header-agent-soul").assertIsDisplayed().performClick()
            assertEquals(1, directSoulClicks)
            compose.onNodeWithTag("personal-agent-mode-tabs").assertIsDisplayed()
            compose.onNodeWithTag("personal-agent-stage-inline").assertDoesNotExist()
        } finally {
            stopKoin()
        }
    }

    @Test
    fun compactRightSidebar_at280dpWithLargeFontScale_rendersAllTabsAndBadgesWithoutClipping() {
        stopKoin()
        startKoin {
            modules(module { single { AgentPersonaAvatarStore(ApplicationProvider.getApplicationContext()) } })
        }
        try {
            val layout = resolveShellLayout(widthDp = 750f, heightDp = 780f)
            compose.setContent {
                val baseDensity = LocalDensity.current
                val controller = remember {
                    ChatStageController(
                        ChatStageState(lastStageMode = layout.stageMode)
                            .openPersona(PersonaStageTab.TASKS, byUser = true, stageMode = layout.stageMode),
                    )
                }
                CompositionLocalProvider(
                    LocalDensity provides Density(baseDensity.density, fontScale = 1.5f),
                ) {
                    Row(modifier = Modifier.width(750.dp).height(780.dp)) {
                        Spacer(modifier = Modifier.weight(1f).fillMaxHeight())
                        PersonalAgentInlineSplitPane(
                            stageState = controller.state,
                            stageMode = layout.stageMode,
                            stageWidthDp = layout.stageWidthDp,
                            heroInfo = PersonaStageHeroInfo("Amber", "云端 · MacBook Pro", isLiveReady = true, generating = false),
                            activeTaskCount = 12,
                            unreadNotesCount = 8,
                            artifactCount = 120,
                            recapNodeCount = 0,
                            recapLoading = false,
                            selectedArtifact = null,
                            onClose = { controller.close() },
                            onTogglePin = {},
                            onOpenPersonaEditor = {},
                            onSelectPersonaTab = { controller.selectPersonaTab(it) },
                            onBackToArtifactShelf = {},
                            onOpenProactiveSettings = {},
                            onRefreshRecap = {},
                            tasksBody = { Text("任务列表") },
                            notesBody = { Text("动态列表") },
                            artifactsShelfBody = { Text("产物列表") },
                            artifactDetailBody = {},
                            recapBody = {},
                            runBody = {},
                        )
                    }
                }
            }

            compose.waitForIdle()
            val sidebarBounds = compose.onNodeWithTag("personal-agent-stage-inline").getUnclippedBoundsInRoot()
            val tasksTab = compose.onNodeWithTag("persona-stage-tab-tasks").assertIsDisplayed().getUnclippedBoundsInRoot()
            val notesTab = compose.onNodeWithTag("persona-stage-tab-notes").assertIsDisplayed().getUnclippedBoundsInRoot()
            val artifactsTab = compose.onNodeWithTag("persona-stage-tab-artifacts").assertIsDisplayed().getUnclippedBoundsInRoot()

            assertTrue("expected tabs to fit within 280dp sidebar", artifactsTab.right <= sidebarBounds.right + 0.5.dp)
            assertTrue("expected segmented tabs to expand cleanly at 1.5x font scale (>= 28dp)", tasksTab.height >= 28.dp)
            assertTrue("expected equal tab heights across all 3 chips", abs(tasksTab.height.value - notesTab.height.value) <= 1f)
            assertTrue("expected equal tab heights across all 3 chips", abs(notesTab.height.value - artifactsTab.height.value) <= 1f)
            compose.onNodeWithText("12").assertIsDisplayed()
            compose.onNodeWithText("8").assertIsDisplayed()
            compose.onNodeWithText("99+").assertIsDisplayed()
        } finally {
            stopKoin()
        }
    }

    @Test
    fun compactRightSidebar_withVirtualScreen4thTab_fitsWithin280dpAndRendersWideStageBody() {
        stopKoin()
        startKoin {
            modules(module { single { AgentPersonaAvatarStore(ApplicationProvider.getApplicationContext()) } })
        }
        try {
            val layout = resolveShellLayout(widthDp = 750f, heightDp = 780f)
            compose.setContent {
                val controller = remember {
                    ChatStageController(
                        ChatStageState(lastStageMode = layout.stageMode)
                            .attachVirtualScreen("run-wide-1", layout.stageMode),
                    )
                }
                Row(modifier = Modifier.width(750.dp).height(780.dp)) {
                    Spacer(modifier = Modifier.weight(1f).fillMaxHeight())
                    PersonalAgentInlineSplitPane(
                        stageState = controller.state,
                        stageMode = layout.stageMode,
                        stageWidthDp = layout.stageWidthDp,
                        heroInfo = PersonaStageHeroInfo("Amber", "本机", isLiveReady = true, generating = true),
                        activeTaskCount = 2,
                        unreadNotesCount = 1,
                        artifactCount = 3,
                        recapNodeCount = 0,
                        recapLoading = false,
                        selectedArtifact = null,
                        onClose = { controller.close() },
                        onTogglePin = {},
                        onOpenPersonaEditor = {},
                        onSelectPersonaTab = { controller.selectPersonaTab(it) },
                        onBackToArtifactShelf = {},
                        onOpenProactiveSettings = {},
                        onRefreshRecap = {},
                        tasksBody = { Text("任务列表", modifier = Modifier.testTag("split-body-tasks")) },
                        notesBody = { Text("动态列表") },
                        artifactsShelfBody = { Text("产物列表") },
                        artifactDetailBody = {},
                        recapBody = {},
                        runBody = {},
                        showVirtualScreenTab = true,
                        virtualScreenBody = { Text("虚拟屏内容", modifier = Modifier.testTag("wide-stage-vd-live")) },
                    )
                }
            }

            compose.waitForIdle()
            val sidebarBounds = compose.onNodeWithTag("personal-agent-stage-inline").getUnclippedBoundsInRoot()
            val tasksTab = compose.onNodeWithTag("persona-stage-tab-tasks").assertIsDisplayed().getUnclippedBoundsInRoot()
            val notesTab = compose.onNodeWithTag("persona-stage-tab-notes").assertIsDisplayed().getUnclippedBoundsInRoot()
            val artifactsTab = compose.onNodeWithTag("persona-stage-tab-artifacts").assertIsDisplayed().getUnclippedBoundsInRoot()
            val vdTab = compose.onNodeWithTag("persona-stage-tab-virtual_screen").assertIsDisplayed().getUnclippedBoundsInRoot()

            assertTrue("4th virtual_screen tab must fit inside 280dp sidebar", vdTab.right <= sidebarBounds.right + 0.5.dp)
            assertTrue("4 tabs must not overlap horizontally", tasksTab.right <= notesTab.left + 0.5.dp && notesTab.right <= artifactsTab.left + 0.5.dp && artifactsTab.right <= vdTab.left + 0.5.dp)
            compose.onNodeWithTag("wide-stage-vd-live").assertIsDisplayed()

            // Switching to Tasks works cleanly and hides virtual screen body.
            compose.onNodeWithTag("persona-stage-tab-tasks").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("split-body-tasks").assertIsDisplayed()
            compose.onNodeWithTag("wide-stage-vd-live").assertDoesNotExist()
        } finally {
            stopKoin()
        }
    }
}
