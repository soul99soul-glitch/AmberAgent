package app.amber.feature.voice

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.Settings
import app.amber.feature.ui.components.message.VoiceMessageBar
import app.amber.feature.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VoiceMessageBarTest {
    @get:Rule val compose = createComposeRule()

    @Test fun iconAndLongPressShareTranscriptAndMoveNextItem() {
        val clip = VoiceClip("早点休息", 14, List(24) { .3f })
        val audio = UIMessagePart.Audio("file:///voice.mp3", metadata = clip.metadata())
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                LazyColumn {
                    item { VoiceMessageBar(audio, clip) }
                    item { Text("下一条") }
                }
            }
        }

        fun nextTop() = compose.onNodeWithText("下一条").fetchSemanticsNode().boundsInRoot.top
        val initial = nextTop()
        compose.onNodeWithText(clip.text).assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription("转文字").performClick()
        repeat(9) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val middle = nextTop()
        compose.mainClock.advanceTimeBy(300)
        compose.mainClock.autoAdvance = true
        val opened = nextTop()
        assertTrue("next item: $initial -> $middle -> $opened", initial < middle && middle < opened)
        assertTrue(compose.onNodeWithText(clip.text).fetchSemanticsNode().boundsInRoot.bottom <= opened)
        compose.onNodeWithContentDescription("收起文字").assertIsDisplayed()
        compose.onNodeWithContentDescription("播放语音").performTouchInput { longClick() }
        compose.onNodeWithText("收起文字").performClick()
        compose.onNodeWithText(clip.text).assertDoesNotExist()
        assertEquals(initial, nextTop(), 1f)
        compose.onNodeWithContentDescription("转文字").assertIsDisplayed()
    }
}
