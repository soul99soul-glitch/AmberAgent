package app.amber.feature.ui.pages.personalagent

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.amber.agent.R
import app.amber.core.settings.Settings
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayConnection
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.theme.AmberArquielThemePresets
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class PersonalAgentWorkspaceSheetTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun gatewayUsesSelectedSlotAndDistinguishesPairingFromReachability() {
        val empty = MacGatewayRepository.State(loaded = true)
        val paired = empty.copy(connection = MacGatewayConnection("g", "Long name", emptyList(), 443, "", "d"))
        val online = paired.copy(reachable = true)
        assertNull(workspaceGatewayStatus(null, empty, empty))
        assertEquals(R.string.personal_agent_drawer_paired, workspaceGatewayStatus(null, paired, empty))
        assertEquals(R.string.personal_agent_drawer_offline, workspaceGatewayStatus(null, paired.copy(reachable = false), empty))
        assertEquals(R.string.personal_agent_drawer_cloud, workspaceGatewayStatus(null, online, online))
        assertEquals(R.string.personal_agent_drawer_mac, workspaceGatewayStatus(GatewayEndpointRole.MAC, online, online))
    }

    @Test
    fun drawerKeepsBadgesAndGatesConversationTools() = checkWorkspace(useSideDrawer = true)

    @Test
    fun bottomSheetKeepsBadgesAndGatesConversationTools() = checkWorkspace(useSideDrawer = false)

    private fun checkWorkspace(useSideDrawer: Boolean) {
        val id = Uuid.random()
        val status = mutableStateOf<Int?>(null)
        val messages = mutableStateOf(false)
        var applied: String? = null
        val settings = Settings()
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings) {
                PersonalAgentWorkspaceSheet(
                    currentConversationId = id, mainConversationId = id, soulDisplayName = "Amber",
                    pairedGatewayStatus = status.value, hasTaskAttention = true, hasMessages = messages.value,
                    proactiveBadgeCount = 12, specialistBots = emptyList(), runningConversationIds = emptySet(),
                    onDismiss = {}, onOpenSearch = {}, onOpenSettings = {}, onOpenAgentSoul = {},
                    onSelectMainConversation = {}, onSelectSpecialistBot = {}, onCreateSpecialistBot = {},
                    onOpenPhoneAutomation = {}, onOpenTasks = {}, onOpenProactiveCenter = {},
                    onOpenPairedGateway = {}, onOpenCouncil = {}, onOpenMiniApps = {}, onOpenWebMount = {},
                    onApplyTheme = { applied = it }, onToggleShelf = {}, onHandoffConversation = {},
                    useSideDrawer = useSideDrawer,
                )
            }
        }
        fun text(label: String) = compose.onNodeWithText(label, useUnmergedTree = true)
        listOf("手机自动化", "任务看板", "跨端动态与后台任务", "主动任务", "12", "多终端与连接").forEach {
            text(it).assertIsDisplayed()
        }
        compose.onNodeWithContentDescription("有待查看的任务", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("personal-agent-menu-proactive-center", useUnmergedTree = true).assertExists()
        text("议会讨论").assertDoesNotExist()
        text("更多工具与主题配色").performScrollTo().performClick()
        val preset = AmberArquielThemePresets.all.first()
        text(preset.displayName).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(preset.id, applied) }
        listOf("议会讨论", "小应用", "网页浏览").forEach { text(it).performScrollTo().assertIsDisplayed() }
        text("对话产物").assertDoesNotExist()
        compose.runOnIdle { messages.value = true }
        text("对话产物").performScrollTo().assertIsDisplayed()
        text("接力到其他设备").assertDoesNotExist()
        compose.runOnIdle { status.value = R.string.personal_agent_drawer_cloud }
        text("接力到其他设备").performScrollTo().assertIsDisplayed()
        text("更多工具与主题配色").performScrollTo().performClick()
        text("议会讨论").assertDoesNotExist()
        text("云端提醒与监控").performScrollTo().assertIsDisplayed()
        text("12").assertIsDisplayed()
    }
}
