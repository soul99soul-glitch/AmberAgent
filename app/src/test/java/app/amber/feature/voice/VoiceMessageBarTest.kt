package app.amber.feature.voice

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import app.amber.agent.R
import org.robolectric.shadows.ShadowMediaPlayer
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

    @Test fun nonVoiceAudioCardRetainsMetadataAndPlaybackControls() {
        val audio = UIMessagePart.Audio("https://example.org/raw.mp3", "raw.mp3",
            metadata = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"app.amber.media.title":"通话原声","app.amber.media.artist":"NASA","app.amber.media.duration":64}"""
            ) as kotlinx.serialization.json.JsonObject)
        compose.setContent { app.amber.feature.ui.components.media.ChatAudioCard(audio) }
        compose.onNodeWithText("通话原声").assertExists()
        compose.onNodeWithText("NASA").assertExists()
        compose.onNodeWithText("1:04").assertExists()
        compose.onNode(hasProgressBarRangeInfo(androidx.compose.ui.semantics.ProgressBarRangeInfo(0f, 0f..64000f))).assertExists()
        assertEquals(null, audio.voiceClip())
    }

    @Test fun preSeekWaitsForCompletionAndPlaybackIsMutuallyExclusive() {
        val created = mutableListOf<ShadowMediaPlayer>()
        ShadowMediaPlayer.setCreateListener { _, shadow ->
            shadow.seekDelay = -1
            created.add(shadow)
        }
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(64000, -1) }
        val clip = VoiceClip("语音", 14, List(24) { .3f })
        val voice = UIMessagePart.Audio("https://example.org/voice.mp3", metadata = clip.metadata())
        val audio = UIMessagePart.Audio("https://example.org/track.mp3", metadata = kotlinx.serialization.json.buildJsonObject {
            put("app.amber.media.duration", kotlinx.serialization.json.JsonPrimitive(64))
        })
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                androidx.compose.foundation.layout.Column {
                    app.amber.feature.ui.components.media.ChatAudioCard(audio)
                    VoiceMessageBar(voice, clip)
                }
            }
        }
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val play = app.getString(R.string.chat_video_play)
        val pause = app.getString(R.string.chat_video_pause)
        val slider = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        fun seek(ms: Float) = slider.performSemanticsAction(SemanticsActions.SetProgress) { it(ms) }
        fun position() = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        try {
            seek(12000f)
            assertTrue(created.isEmpty())
            compose.onNodeWithContentDescription(play).performClick()
            val track = created.single()
            compose.runOnIdle { track.invokePreparedListener() }
            assertEquals(12000, track.pendingSeek)
            compose.mainClock.advanceTimeBy(350)
            assertEquals(12000f, position())
            seek(22000f)
            compose.runOnIdle { track.invokeSeekCompleteListener() }
            assertEquals(22000, track.pendingSeek)
            compose.runOnIdle { track.invokeSeekCompleteListener() }
            compose.onNodeWithContentDescription(pause).performClick()
            seek(30000f)
            compose.runOnIdle { track.invokeSeekCompleteListener() }
            assertEquals(30000f, position())
            assertTrue(!track.isReallyPlaying)
            compose.onNodeWithContentDescription(play).performClick()
            compose.onNodeWithContentDescription("播放语音").performClick()
            assertEquals(ShadowMediaPlayer.State.END, track.state)
            val bar = created.last()
            compose.runOnIdle { bar.invokePreparedListener() }
            compose.onNodeWithContentDescription("暂停语音").assertExists()
            compose.onNodeWithContentDescription(play).performClick()
            assertEquals(ShadowMediaPlayer.State.END, bar.state)
            val preparing = created.last()
            compose.runOnIdle { VoiceCallRuntimeRegistry.activate("audio-test") }
            assertEquals(ShadowMediaPlayer.State.END, preparing.state)
        } finally {
            VoiceCallRuntimeRegistry.deactivate("audio-test")
            ShadowMediaPlayer.resetStaticState()
        }
    }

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
