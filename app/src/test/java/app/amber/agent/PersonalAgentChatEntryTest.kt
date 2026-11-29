package app.amber.agent

import android.app.Application
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation3.runtime.NavKey
import app.amber.feature.ui.context.Navigator
import app.amber.feature.ui.pages.sessionhome.homeChatNavigation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonalAgentChatEntryTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun homeNewTopicHistoryAndExternalLinkDeliverTheirPayloadToThePersonalAgentShell() {
        val stack = mutableListOf<NavKey>(Screen.PersonalAgent)
        val navigator = Navigator(stack)
        val topic = Screen.Chat(Uuid.random().toString())
        val history = Screen.Chat(Uuid.random().toString())
        val external = history.copy(
            text = "c2hhcmVk",
            files = listOf("content://test/attachment"),
            nodeId = Uuid.random().toString(),
            messageId = "message",
            toolCallId = "tool",
        )
        val routes = buildList {
            add(stack.last())
            navigator.navigate(topic)
            add(stack.last())
            navigator.navigate(Screen.SessionHome)
            homeChatNavigation(navigator)(history)
            add(stack.last())
            applyExternalChatToBackStack(stack, external, LaunchStartMode.PERSONAL_AGENT)
            add(stack.last())
        }
        val delivered = mutableListOf<Screen.Chat?>()
        val entries = appNavigationEntries { chat -> SideEffect { delivered.add(chat) } }
        compose.setContent {
            routes.forEach { route -> entries(route).Content() }
        }
        compose.runOnIdle { assertEquals(listOf(null, topic, history, external), delivered) }
    }
}
