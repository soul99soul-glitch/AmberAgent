package app.amber.feature.ui.components.message

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_AGENT
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_USER
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReactionState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.agent.R
import app.amber.core.model.MessageNode
import app.amber.core.settings.Settings
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.context.Navigator
import app.amber.feature.ui.pages.chat.canOfferBubbleReaction
import org.junit.Assert.assertEquals
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class ChatMessageLongPressTest {
    @get:Rule
    val compose = createComposeRule()
    private val di = koinApplication { modules(module { single { AgentSoulStore() } }) }

    @After
    fun closeFixture() {
        di.close()
    }

    @Test
    fun explicitSplitRowStaysConsistentAcrossRemountAndWithoutMarkerStaysSingleBubble() {
        var mounted by mutableStateOf(true)
        var messageId by mutableStateOf("first")
        var text by mutableStateOf("one\n<amber-split/>\ntwo")
        compose.setContent {
            val rows = rememberSaveableStateHolder()
            if (mounted) rows.SaveableStateProvider(messageId) {
                androidx.compose.material3.Text(rememberConversationalAssistantBubbles(text).size.toString())
            }
        }
        compose.onNodeWithText("2").assertExists()
        compose.runOnIdle { mounted = false }
        compose.waitForIdle()
        compose.runOnIdle {
            text = "one\n<amber-split/>\ntwo\n\n### Heading\n\nbody\n<amber-split/>\nthree"
            mounted = true
        }
        compose.onNodeWithText("3").assertExists()
        compose.runOnIdle {
            messageId = "fresh"
            text = "one\n\ntwo\n\n### Heading\n\n---"
        }
        compose.onNodeWithText("1").assertExists()
    }

    @Test
    fun assistantMediaInNarrowChatRetainsOriginalLinkAndOnlyOneOpenAction() {
        val id = "Test_123-45"
        val raw = """
            前文

            <amber-split/>

            [演示](https://youtu.be/$id)

            ~~~show-widget
            {"renderer":"html","html":"<iframe src='https://www.youtube.com/embed/$id'></iframe>"}
            ~~~

            结尾
        """.trimIndent()
        val node = MessageNode.of(UIMessage.assistant(raw))
        content {
            Box(Modifier.width(205.dp)) {
                ChatMessage(
                    node = node, onFork = {}, onRegenerate = {}, onEdit = {},
                    onShare = {}, onDelete = {}, onQuote = {}, onUpdate = {},
                )
            }
        }
        compose.onNodeWithText("在 YouTube 打开").assertExists()
        compose.onNodeWithContentDescription("演示").assertDoesNotExist()
        compose.onNodeWithText("结尾", substring = true).assertExists()
        assertEquals(raw, node.currentMessage.toText())
    }

    @Test
    fun longVirtualizedReplyKeepsOnlyTheMatchingNativePlayer() {
        val id = "Test_123-45"
        val raw = "历史段落。".repeat(520) + """

            [演示](https://youtu.be/$id)

            ~~~show-widget
            {"html":"<iframe src='https://www.youtube.com/embed/$id'></iframe>"}
            ~~~
        """.trimIndent()
        val original = UIMessage.assistant(raw)
        val node = MessageNode.of(original.copy(parts = original.parts + listOf(
            UIMessagePart.Audio("file:///first.mp3"), UIMessagePart.Audio("file:///second.mp3"),
        )))
        val item = checkNotNull(buildChatMessageVirtualItems(node, emptyList(), true, false, true))
            .filterIsInstance<ChatMessageVirtualItem.Content>().first { it.block.part is UIMessagePart.Text }
        content {
            Box(Modifier.width(205.dp)) {
                ChatMessageVirtualItemContent(
                    node = node, item = item,
                    onFork = {}, onRegenerate = {}, onEdit = {}, onShare = {}, onDelete = {}, onQuote = {}, onUpdate = {},
                )
            }
        }
        compose.onNodeWithText("在 YouTube 打开").assertExists()
        compose.onNodeWithText("show-widget", substring = true).assertDoesNotExist()
        assertEquals(raw, (node.currentMessage.parts.first() as UIMessagePart.Text).text)
    }

    @Test
    fun completedReplyOpensActionsByLongPressWithoutFooterIcons() {
        val text = "A completed assistant reply."
        val node = MessageNode.of(UIMessage.assistant(text))
        var regenerations = 0
        content {
            ChatMessage(
                node = node,
                onFork = {}, onRegenerate = { regenerations++ }, onEdit = {},
                onShare = {}, onDelete = {}, onQuote = {}, onUpdate = {},
            )
        }
        openMenuAndRegenerate(text)
        assertEquals(1, regenerations)
    }

    @Test
    fun ownBubbleMenuOnlyWithdrawsItsExistingReaction() {
        val text = "My message"
        val own = UIMessage.user(text).copy(
            originRef = MessageOriginRef("chat", "cloud-main", "user-message"),
            originGatewayId = "gw",
            reactions = mapOf(
                MESSAGE_REACTION_ACTOR_USER to MessageReactionState("👍"),
                MESSAGE_REACTION_ACTOR_AGENT to MessageReactionState("🎉"),
            ),
        )
        val toggles = mutableListOf<String>()
        content {
            var message by remember { mutableStateOf(own) }
            val interaction = ChatMessageInteractionCallbacks(
                canReact = { canOfferBubbleReaction(it, true, true, "chat", "gw") },
                onToggleReaction = { target, emoji ->
                    toggles += emoji
                    message = target.copy(reactions = target.reactions - MESSAGE_REACTION_ACTOR_USER)
                },
            )
            CompositionLocalProvider(LocalChatMessageInteraction provides interaction) {
                ChatMessage(
                    node = MessageNode.of(message),
                    onFork = {}, onRegenerate = {}, onEdit = {},
                    onShare = {}, onDelete = {}, onQuote = {}, onUpdate = {},
                )
            }
        }
        compose.onNodeWithText(text).performTouchInput { longClick() }
        compose.onNodeWithTag("chat-reaction-pick-🎉").assertDoesNotExist()
        compose.onNodeWithTag("chat-reaction-pick-👍").performClick()
        compose.waitForIdle()
        assertEquals(listOf("👍"), toggles)
        compose.onNodeWithText(text).performTouchInput { longClick() }
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.copy)).assertExists()
        compose.onNodeWithTag("chat-reaction-picker-bar").assertDoesNotExist()
    }

    @Test
    fun virtualizedParagraphOpensTheFullMessageActions() {
        val heading = "Long answer"
        // Keep this above ChatMessageSingleItemTextMaxChars so the virtualized
        // path is exercised (short plain replies intentionally stay one item).
        val node = MessageNode.of(UIMessage.assistant("# $heading\n\n" + "A longer paragraph. ".repeat(200)))
        val item = buildChatMessageVirtualItems(
            node = node, assistant = emptyList(), showAssistantBubble = false,
            loading = false, lastMessage = false,
        )!!.filterIsInstance<ChatMessageVirtualItem.MarkdownChild>().first()
        var regenerations = 0
        content {
            ChatMessageVirtualItemContent(
                node = node, item = item,
                onFork = {}, onRegenerate = { regenerations++ }, onEdit = {},
                onShare = {}, onDelete = {}, onQuote = {}, onUpdate = {},
            )
        }
        openMenuAndRegenerate(heading)
        assertEquals(1, regenerations)
    }

    @Test
    fun longPressSurfaceDoesNotConsumeRawTapForNestedClickable() {
        var clicks = 0
        content {
            Box(
                modifier = Modifier
                    .size(160.dp)
                    .messageActionsOnLongPress(onLongPress = {}),
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("nested-clickable")
                        .clickable { clicks++ },
                )
            }
        }

        compose.onNodeWithTag("nested-clickable")
            .performTouchInput { click() }

        assertEquals("raw child tap must reach its clickable", 1, clicks)
    }

    @Test
    fun backDismissesOnlyTheMenuWithoutRunningAnAction() {
        val text = "Keep this conversation visible after Back"
        var actions = 0
        content {
            ChatMessage(
                node = MessageNode.of(UIMessage.assistant(text)),
                onFork = { actions++ }, onRegenerate = { actions++ }, onEdit = { actions++ },
                onShare = { actions++ }, onDelete = { actions++ }, onQuote = { actions++ }, onUpdate = {},
            )
        }
        compose.onNodeWithText(text).performTouchInput { longClick() }
        compose.runOnIdle { ShadowDialog.getLatestDialog().onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.copy)).assertDoesNotExist()
        compose.onNodeWithText(text).assertExists()
        assertEquals(0, actions)
    }

    @Test
    fun actionWaitsForExitAnimationAndIgnoresRepeatedTaps() {
        val events = mutableListOf<String>()
        content {
            var visible by remember { mutableStateOf(true) }
            if (visible) {
                ChatMessageActionsSheet(
                    message = UIMessage.assistant("A completed reply"),
                    model = null,
                    onDelete = {}, onEdit = {}, onShare = {}, onFork = {}, onSelectAndCopy = {},
                    onCopy = { events += "copy" },
                    onDismissRequest = {
                        events += "dismiss"
                        visible = false
                    },
                )
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val copy = compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.copy))
        copy.performClick()
        copy.performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), events) }

        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(listOf("dismiss", "copy"), events)
        copy.assertDoesNotExist()
    }

    @Test
    fun tappingScrimDuringExitDoesNotCancelChosenAction() {
        val events = mutableListOf<String>()
        content {
            var visible by remember { mutableStateOf(true) }
            if (visible) {
                ChatMessageActionsSheet(
                    message = UIMessage.assistant("A completed reply"),
                    model = null,
                    onDelete = {}, onEdit = {}, onShare = {}, onFork = {}, onSelectAndCopy = {},
                    onCopy = { events += "copy" },
                    onDismissRequest = { events += "dismiss"; visible = false },
                )
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.copy)).performClick()
        compose.mainClock.advanceTimeByFrame()
        clickOutsideActionsSheet()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()

        assertEquals(listOf("dismiss", "copy"), events)
    }

    @Test
    fun tappingScrimNormallyDismissesWithoutAction() {
        val events = mutableListOf<String>()
        content {
            var visible by remember { mutableStateOf(true) }
            if (visible) {
                ChatMessageActionsSheet(
                    message = UIMessage.assistant("A completed reply"),
                    model = null,
                    onDelete = {}, onEdit = {}, onShare = {}, onFork = {}, onSelectAndCopy = {},
                    onCopy = { events += "copy" },
                    onDismissRequest = { events += "dismiss"; visible = false },
                )
            }
        }
        compose.waitForIdle()
        clickOutsideActionsSheet()
        compose.waitForIdle()
        assertEquals(listOf("dismiss"), events)
    }

    private fun clickOutsideActionsSheet() {
        val copy = RuntimeEnvironment.getApplication().getString(R.string.copy)
        compose.onNode(isRoot() and hasAnyDescendant(hasText(copy)), useUnmergedTree = true)
            .performTouchInput { click(Offset(5f, 5f)) }
    }

    private fun openMenuAndRegenerate(text: String) {
        val context = RuntimeEnvironment.getApplication()
        compose.onNodeWithContentDescription(context.getString(R.string.copy)).assertDoesNotExist()
        compose.onNodeWithText(text).performTouchInput { longClick() }
        compose.onNodeWithText(context.getString(R.string.copy)).assertExists()
        compose.onNodeWithText(context.getString(R.string.regenerate)).performClick()
        compose.waitForIdle()
    }

    private fun content(block: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings(),
                LocalNavController provides Navigator(mutableListOf()),
            ) {
                KoinIsolatedContext(di) { MaterialTheme(content = block) }
            }
        }
    }
}
