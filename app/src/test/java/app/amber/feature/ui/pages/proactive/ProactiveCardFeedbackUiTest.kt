package app.amber.feature.ui.pages.proactive

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.runtime.mutableStateOf
import app.amber.ai.ui.UIMessage
import kotlin.uuid.Uuid
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveEventMeta
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en")
class ProactiveCardFeedbackUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun followDialogKeepsEditsForSameMessageAndClearsErrorsAndNewAnchor() {
        val anchor = mutableStateOf(UIMessage.user("上次聊天的原文"))
        val conversation = Uuid.random()
        compose.setContent {
            FollowPublicTopicDialog(anchor.value, conversation, "device", submit = { error("offline") }, onDismiss = {})
        }
        val inputs = compose.onAllNodes(hasSetTextAction())
        inputs[0].performTextInput("航天")
        inputs[1].performTextInput("发射日期")
        compose.onNodeWithText("交给云端").performClick()
        val error = compose.onNodeWithText("未能确认跟进，请在云端主动关注中核对。")
        error.assertExists()
        inputs[2].performTextInput("公开报道")
        error.assertDoesNotExist()
        compose.runOnIdle { anchor.value = UIMessage.user("更新").copy(id = anchor.value.id) }
        compose.onNodeWithText("航天").assertExists()
        compose.runOnIdle { anchor.value = UIMessage.user("另一条消息") }
        compose.onNodeWithText("航天").assertDoesNotExist()
        compose.onNodeWithText("公开报道").assertDoesNotExist()
    }

    @Test
    fun failedFeedbackCanBeRetriedAndWithdrawingAfterSuccessSendsNoFeedback() {
        var requests = 0
        val card = ProactiveCard(
            gatewayId = "gw", deviceId = "device", eventId = "proactive:hb_1", signalId = "hb_1",
            seq = 7, text = "Release published", receivedAt = 1234,
            meta = ProactiveEventMeta(signalId = "hb_1", topicKey = "release", category = "watchtower", title = "Release", actions = emptyList()),
        )
        compose.setContent {
            MaterialTheme {
                ProactiveCardView(card = card, onPositiveReaction = { ++requests == 2 })
            }
        }
        val reaction = compose.onNodeWithTag("proactive-card-react-up")
        val error = compose.onNodeWithText("Could not update reaction. Check your connection and try again.")
        reaction.performClick()
        error.assertIsDisplayed()
        reaction.performClick()
        error.assertDoesNotExist()
        reaction.performClick()
        compose.onNodeWithTag("proactive-card-react-withdrawn-note").assertIsDisplayed()
        assertEquals(2, requests)
    }

    @Test
    fun rendersMessengerNoteWithPersonaPrimaryActionAndOverflowSecondaryMenu() {
        var acted = 0
        var snoozed = 0
        var muted = 0
        val card = ProactiveCard(
            gatewayId = "gw",
            deviceId = "device",
            eventId = "proactive:insight_1",
            signalId = "insight_1",
            seq = 12,
            text = "13号周日体检记得空腹，身份证带上。",
            receivedAt = 1234,
            meta = ProactiveEventMeta(
                signalId = "insight_1",
                topicKey = "insight:checkup",
                category = "PROACTIVE_INSIGHT",
                title = "13号体检，有两样甭忘",
                sourceLabel = "洞察留言",
                actions = listOf("act", "snooze", "mute"),
            ),
        )
        compose.setContent {
            MaterialTheme {
                ProactiveCardView(
                    card = card,
                    mainPersonaName = "赵匡胤",
                    onOpenDetail = {},
                    onAct = { acted++; true },
                    onSnooze = { snoozed++; true },
                    onMute = { muted++; true },
                    onPositiveReaction = { true },
                    onNegativeReaction = { true },
                )
            }
        }

        // Removed standalone detail text link; primary CTA uses main persona name.
        compose.onNodeWithText("View details").assertDoesNotExist()
        compose.onNodeWithText("brought a note", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Let 赵匡胤 handle").assertIsDisplayed()
        compose.onNodeWithTag("proactive-card-action-act").performClick()
        compose.waitForIdle()
        assertEquals(1, acted)

        // Secondary actions (snooze / mute) live in the overflow menu.
        compose.onNodeWithTag("proactive-card-more-actions").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("proactive-card-action-snooze").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, snoozed)

        compose.onNodeWithTag("proactive-card-more-actions").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("proactive-card-action-mute").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, muted)
    }

    @Test
    fun showsLeadingSecondaryActionWhenCardHasNoActAction() {
        var snoozed = 0
        val card = ProactiveCard(
            gatewayId = "gw",
            deviceId = "device",
            eventId = "proactive:sec_1",
            signalId = "sec_1",
            seq = 15,
            text = "Meeting reminder",
            receivedAt = 1234,
            meta = ProactiveEventMeta(
                signalId = "sec_1",
                topicKey = "prep:event:1",
                category = "SCHEDULE",
                title = "Standup",
                sourceLabel = "日程提醒",
                actions = listOf("snooze", "mute"),
            ),
        )
        compose.setContent {
            MaterialTheme {
                ProactiveCardView(
                    card = card,
                    onSnooze = { snoozed++; true },
                    onMute = { true },
                )
            }
        }

        compose.onNodeWithTag("proactive-card-action-act").assertDoesNotExist()
        compose.onNodeWithTag("proactive-card-action-snooze").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, snoozed)
        compose.onNodeWithTag("proactive-card-more-actions").assertIsDisplayed()
    }
}
