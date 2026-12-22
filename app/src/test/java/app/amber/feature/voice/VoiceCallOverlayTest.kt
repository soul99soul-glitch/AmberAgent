package app.amber.feature.voice

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.amber.ai.core.MessageRole
import app.amber.feature.ui.theme.AmberDark
import app.amber.feature.ui.theme.LocalAmberTokens
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class VoiceCallOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun overlayInterceptsBlankTouchesAndKeepsLyricsSeparateFromHeaderDrag() {
        val state = mutableStateOf(VoiceCallUiState(
            phase = VoiceCallPhase.SPEAKING, agentName = "赵匡胤", showLiveTranscript = false,
            readingTitle = "夜行记", readingChunks = List(18) { "第${it + 1}段，沿着河岸一直往前走。" },
            readingCount = 18, readingIndex = 10, readingState = VoiceReadingState.READING,
        ))
        val levels = MutableStateFlow(VoiceAudioLevels(outputLevel = 0.6f))
        val scroll = ScrollState(0)
        var behind = 0
        var collapsed = 0
        var interrupted = 0
        compose.setContent {
            CompositionLocalProvider(LocalAmberTokens provides AmberDark) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(Color.Magenta).verticalScroll(scroll)
                        .clickable { behind++ }) { Spacer(Modifier.height(2000.dp)) }
                    VoiceCallImmersiveOrbOverlay(
                        uiState = state.value,
                        onCollapseToBar = { collapsed++ }, onInterrupt = { interrupted++ },
                        onToggleMute = {}, onToggleSpeaker = {}, onTogglePushToTalk = {},
                        onToggleTranscript = { state.value = state.value.copy(showLiveTranscript = true) },
                        onInterruptMode = {}, onReadingCommand = {}, onReadingSpeed = {},
                        onReadingJump = { state.value = state.value.copy(readingIndex = it) },
                        onEndCall = {}, attachments = VoiceCallVisualLaunchers({}, {}), audioLevelsFlow = levels,
                    )
                }
            }
        }
        compose.onRoot().performTouchInput {
            click(Offset(width * 0.1f, height * 0.4f))
            swipe(Offset(width * 0.1f, height * 0.6f), Offset(width * 0.1f, height * 0.2f))
        }
        compose.onNodeWithContentDescription("打断").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, interrupted) }
        export("dock")
        compose.onNodeWithText("字幕").performTouchInput { click() }
        compose.onNodeWithText("第11段，沿着河岸一直往前走。").assertIsDisplayed()
        compose.onNodeWithContentDescription("回到当前").assertDoesNotExist()
        compose.onRoot().performTouchInput {
            swipe(Offset(centerX, height * 0.26f), Offset(centerX, height * 0.65f), 650)
        }
        export("lyrics")
        compose.onNodeWithContentDescription("回到当前").assertIsDisplayed()
        compose.onNodeWithContentDescription("回到当前").performTouchInput { click() }
        compose.onNodeWithContentDescription("回到当前").assertDoesNotExist()
        compose.onNodeWithText("第10段，沿着河岸一直往前走。").performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(9, state.value.readingIndex)
            assertEquals(0, collapsed)
        }
        compose.onNodeWithText("赵匡胤").performTouchInput { swipe(center, center + Offset(0f, 130.dp.toPx())) }
        compose.runOnIdle { assertEquals(1, collapsed); assertEquals(0, behind); assertEquals(0, scroll.value) }
        compose.onNodeWithContentDescription("收起回到聊天").assertTouchHeightIsEqualTo(48.dp).performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(2, collapsed)
            compose.activity.onBackPressedDispatcher.onBackPressed()
            assertEquals(3, collapsed)
        }
    }

    @Test fun returnArrowSharesStatusRowOnlyAfterManualScroll() {
        val sentences = List(20) { "现在念第${it + 1}句。" }
        val state = mutableStateOf(VoiceCallUiState(
            phase = VoiceCallPhase.SPEAKING,
            transcriptHistory = listOf(VoiceCaption(MessageRole.USER, "开始吧。")),
            liveAgentCaption = sentences.joinToString(""),
            playingSentence = VoiceSentence(8, sentences[8]),
        ))
        val levels = MutableStateFlow(VoiceAudioLevels())
        compose.setContent {
            CompositionLocalProvider(LocalAmberTokens provides AmberDark) {
                VoiceCallImmersiveOrbOverlay(
                    uiState = state.value, onCollapseToBar = {}, onInterrupt = {}, onToggleMute = {},
                    onToggleSpeaker = {}, onTogglePushToTalk = {}, onToggleTranscript = {},
                    onInterruptMode = {}, onReadingCommand = {}, onReadingSpeed = {}, onReadingJump = {},
                    onEndCall = {}, attachments = VoiceCallVisualLaunchers({}, {}), audioLevelsFlow = levels,
                )
            }
        }
        val arrow = compose.onNodeWithContentDescription("回到当前")
        compose.onNodeWithText(sentences[8]).assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(playingSentence = VoiceSentence(9, sentences[9])) }
        compose.onNodeWithText(sentences[9]).assertIsDisplayed()
        arrow.assertDoesNotExist()
        export("playing-sentence")
        compose.onRoot().performTouchInput {
            swipe(Offset(centerX, height * 0.26f), Offset(centerX, height * 0.62f), 650)
        }
        compose.onNodeWithText("回到当前").assertDoesNotExist()
        val button = arrow.assertIsDisplayed().assertWidthIsEqualTo(36.dp).assertHeightIsEqualTo(36.dp)
            .fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithText(state.value.callStatus).fetchSemanticsNode().boundsInRoot
        assertTrue(button.left > status.right)
        assertEquals(status.center.y, button.center.y, 1f)
        assertTrue(button.bottom < compose.onNodeWithContentDescription("挂断").fetchSemanticsNode().boundsInRoot.top)
        export("return-arrow")
        arrow.performTouchInput { click() }
        arrow.assertDoesNotExist()
        compose.onNodeWithText(sentences[9]).assertIsDisplayed()
        compose.onRoot().performTouchInput {
            swipe(Offset(centerX, height * 0.62f), Offset(centerX, height * 0.26f), 650)
        }
        arrow.assertIsDisplayed()
        export("return-up")
        compose.onRoot().performTouchInput {
            swipe(Offset(centerX, height * 0.26f), Offset(centerX, height * 0.62f), 650)
        }
        arrow.assertDoesNotExist()
    }

    @Test fun narrowBarKeepsClockAndHangupOnOneRow() {
        compose.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides AmberDark,
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                Box(Modifier.width(288.dp).background(AmberDark.bg)) {
                    VoiceCallTalkBar(
                        VoiceCallUiState(phase = VoiceCallPhase.SPEAKING, durationSeconds = 45,
                            liveAgentCaption = "不应在上方显示", activeStatusLine = "正在整理回复",
                            interruptMode = VoiceCallInterruptMode.PUSH_TO_TALK),
                        onExpandOrb = {}, onInterrupt = {}, onToggleMute = {}, onTogglePushToTalk = {},
                        onEndCall = {}, onRetry = {}, onOpenSettings = {}, onDismissFailed = {},
                        onPickDocument = {}, onSubmitCallText = { _, _ -> true },
                    )
                }
            }
        }
        compose.onNodeWithText("正在整理回复").assertDoesNotExist()
        compose.onNodeWithText("不应在上方显示").assertDoesNotExist()
        val clock = compose.onNodeWithText("00:45", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val hangup = compose.onNodeWithContentDescription("挂断").assertIsDisplayed().fetchSemanticsNode()
        assertTrue(clock.size.height <= hangup.size.height)
        assertTrue(clock.boundsInRoot.right < hangup.boundsInRoot.left)
        export("compact")
    }

    private fun export(name: String) {
        compose.waitForIdle()
        val root = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { root.draw(Canvas(bitmap)) }
        File("build/reports/voice-call/$name.png").apply { parentFile?.mkdirs() }
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
