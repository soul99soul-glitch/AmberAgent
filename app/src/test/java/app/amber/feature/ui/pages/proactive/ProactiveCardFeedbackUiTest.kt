package app.amber.feature.ui.pages.proactive

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
}
