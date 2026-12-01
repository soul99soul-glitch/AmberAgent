package app.amber.agent

import android.app.Application
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.serializer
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
class ScreenSerializationTest {

    @get:Rule
    val compose = createComposeRule()

    private val allScreenRoutes: List<Screen> = listOf(
        Screen.Chat(
            id = "11111111-1111-1111-1111-111111111111",
            text = "hello",
            files = listOf("/tmp/a.txt"),
            nodeId = "node-1",
            messageId = "msg-1",
            toolCallId = "tool-1",
        ),
        Screen.CouncilRoom(conversationId = "council-1"),
        Screen.ShareHandler(
            text = "shared",
            streamUri = "content://example/1",
            streamUris = listOf("content://example/1"),
            sourceAction = "android.intent.action.SEND",
            declaredMimeType = "text/plain",
            deliveryId = "delivery-1",
        ),
        Screen.History,
        Screen.PersonalAgent,
        Screen.SessionHome,
        Screen.Profile,
        Screen.Favorite,
        Screen.LiveCompanion,
        Screen.Setting,
        Screen.Backup,
        Screen.WebView(url = "https://example.com", content = "<html></html>"),
        Screen.WebMountSession(sessionId = "wm-1", reopen = true),
        Screen.SettingDisplay,
        Screen.SettingAppearance,
        Screen.SettingProvider,
        Screen.SettingProviderDetail(providerId = "provider-1"),
        Screen.SettingModels,
        Screen.SettingAbout,
        Screen.SettingAgentMemory,
        Screen.SettingAgentMemoryRecall,
        Screen.SettingAgentMemoryWorker,
        Screen.SettingAgentMemoryCompaction,
        Screen.SettingAgentMemoryLibrary,
        Screen.SettingAgentExtensions,
        Screen.SettingSlidesFonts,
        Screen.SettingCronTasks,
        Screen.SettingAgentRuntimeTasks,
        Screen.PersonalAgentTasks,
        Screen.SettingAgentExecution,
        Screen.SettingTts,
        Screen.SettingAgentPermissions,
        Screen.SettingCapabilityPermissions,
        Screen.SettingSearch,
        Screen.SettingJev,
        Screen.PhoneUseLive(runId = "run-1"),
        Screen.SettingPhoneUseDisplay,
        Screen.SettingMcp,
        Screen.SettingFiles,
        Screen.SettingChatStorage,
        Screen.SettingStorage,
        Screen.SettingSandbox,
        Screen.SettingExperimental,
        Screen.SettingExperimentalICloud,
        Screen.SettingExperimentalMacGateway,
        Screen.CloudProactiveCenter,
        Screen.SettingExperimentalSubAgent,
        Screen.SettingExperimentalModelCouncil,
        Screen.SettingExperimentalWebMount,
        Screen.SettingSystemAccess,
        Screen.Developer,
        Screen.Debug,
        Screen.Log,
        Screen.Extensions,
        Screen.QuickMessages,
        Screen.Prompts,
        Screen.Skills,
        Screen.SkillDetail(skillName = "skill-1"),
        Screen.MessageSearch,
        Screen.Stats,
        Screen.MiniAppList,
        Screen.MiniAppRunner(appId = "app-1"),
        Screen.MiniAppSettings,
        Screen.MiniAppSettingsDetail(group = "general"),
    )

    @OptIn(InternalSerializationApi::class)
    @Test
    fun `every declared Screen subtype has a resolvable serializer and is covered`() {
        val declaredSubtypes = Screen::class.java.declaredClasses
            .filter { Screen::class.java.isAssignableFrom(it) && !it.isInterface }
            .toSet()
        assertTrue("Expected Screen subtypes to be discovered", declaredSubtypes.isNotEmpty())

        val coveredSubtypes = allScreenRoutes.map { it::class.java }.toSet()
        val missingFromSamples = declaredSubtypes - coveredSubtypes
        assertEquals(
            "Add newly declared Screen subtypes to ScreenSerializationTest.allScreenRoutes",
            emptySet<Class<*>>(),
            missingFromSamples,
        )

        declaredSubtypes.forEach { subtype ->
            subtype.kotlin.serializer()
        }
    }

    @Test
    fun `rememberNavBackStack saves and restores SettingTts and every Screen route`() {
        val savedState = StateRestorationTester(compose)
        lateinit var stack: MutableList<NavKey>

        // Start from the exact SettingTts OAuth backgrounding path, then append all Screen routes.
        savedState.setContent {
            stack = rememberNavBackStack(Screen.PersonalAgent, Screen.Setting, Screen.SettingTts)
        }
        compose.runOnIdle {
            allScreenRoutes.forEach { route ->
                if (route !in stack) stack.add(route)
            }
        }

        val expected = compose.runOnIdle { stack.toList() }
        savedState.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(expected, stack.toList())
        }
    }
}
