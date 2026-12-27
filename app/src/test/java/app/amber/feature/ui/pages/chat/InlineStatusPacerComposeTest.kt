package app.amber.feature.ui.pages.chat

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w400dp-h800dp-xxhdpi")
class InlineStatusPacerComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private fun applyStateAndCompose(block: () -> Unit) {
        compose.runOnIdle(block)
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    @Test
    fun segmentedTailSurvivesPersonaClearAndLeavesAfterTurn() {
        compose.mainClock.autoAdvance = false
        val engine = MutableStateFlow<String?>(null)
        val living = MutableStateFlow<String?>("在想呢")
        val task = MutableStateFlow<InlineProgress?>(null)
        val assistant = MutableStateFlow<InlineProgress?>(null)
        var loading by mutableStateOf(true)
        compose.setContent {
            val status = rememberPacedInlineStatusState(
                loading = loading,
                processingStatusFlow = engine,
                livingStatusFlow = living,
                activeTaskProgressFlow = task,
                assistantProgressFlow = assistant,
                isCloudDialogueActive = false,
                fallbackStatus = "准备回复",
                clockMs = { compose.mainClock.currentTime },
            )
            TimelineTailWorkingIndicator(
                processingStatus = null,
                visible = loading,
                processingStatusProvider = { status.value },
            )
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("在想呢").assertIsDisplayed()
        applyStateAndCompose {
            living.value = null
            assistant.value = InlineProgress(writing = true)
        }
        compose.mainClock.advanceTimeBy(3_500)
        compose.onNodeWithText("还在写呢").assertIsDisplayed()
        compose.onNodeWithText("在想呢").assertDoesNotExist()
        applyStateAndCompose { assistant.value = InlineProgress("正在帮你查资料") }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("正在帮你查资料").assertIsDisplayed()
        applyStateAndCompose { loading = false }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("正在帮你查资料").assertDoesNotExist()
        compose.onNodeWithText("还在写呢").assertDoesNotExist()
    }

    @Test
    fun `rememberPacedInlineStatus holds first status for min interval and coalesces rapid bursts`() {
        compose.mainClock.autoAdvance = false
        var active by mutableStateOf(true)
        var rawStatus by mutableStateOf<String?>(null)
        val observed = mutableListOf<String?>()

        compose.setContent {
            val paced = rememberPacedInlineStatus(
                active = active,
                rawStatus = rawStatus,
                fallbackStatus = "正在准备回复…",
                resetKey = "conv-1",
                minIntervalMs = InlineStatusMinUpdateIntervalMs,
                clockMs = { compose.mainClock.currentTime },
            )
            if (observed.lastOrNull() != paced) {
                observed += paced
            }
            Text(text = paced.orEmpty())
        }

        // Frame 0: displays fallback immediately.
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(listOf("正在准备回复…"), observed)
        compose.onNodeWithText("正在准备回复…").assertIsDisplayed()

        // Rapid burst within < 1s: 3 updates inside the 1200ms dwell window.
        compose.mainClock.advanceTimeBy(150L)
        applyStateAndCompose { rawStatus = "正在思考…" }

        compose.mainClock.advanceTimeBy(300L)
        applyStateAndCompose { rawStatus = "先帮你捋一捋" }

        compose.mainClock.advanceTimeBy(300L)
        applyStateAndCompose { rawStatus = "正在帮你查资料" }

        // Still inside 3000ms dwell window (~800ms elapsed): none of the burst updates should have flashed.
        assertEquals(listOf("正在准备回复…"), observed)
        compose.onNodeWithText("正在准备回复…").assertIsDisplayed()

        // Still held at ~2000ms elapsed (must not switch early at old 1200ms threshold).
        compose.mainClock.advanceTimeBy(1_200L)
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(listOf("正在准备回复…"), observed)
        compose.onNodeWithText("正在准备回复…").assertIsDisplayed()

        // Advance past the 3000ms boundary: timer commits directly to the latest coalesced status.
        compose.mainClock.advanceTimeBy(1_200L)
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(listOf("正在准备回复…", "正在帮你查资料"), observed)
        assertFalse(observed.contains("正在思考…"))
        assertFalse(observed.contains("先帮你捋一捋"))
        compose.onNodeWithText("正在帮你查资料").assertIsDisplayed()
    }

    @Test
    fun `rememberPacedInlineStatus cancels pending update when oscillating back to displayed status`() {
        compose.mainClock.autoAdvance = false
        var rawStatus by mutableStateOf<String?>("正在思考…")
        val observed = mutableListOf<String?>()

        compose.setContent {
            val paced = rememberPacedInlineStatus(
                active = true,
                rawStatus = rawStatus,
                fallbackStatus = "正在准备回复…",
                resetKey = "conv-osc",
                minIntervalMs = InlineStatusMinUpdateIntervalMs,
                clockMs = { compose.mainClock.currentTime },
            )
            if (observed.lastOrNull() != paced) {
                observed += paced
            }
            Text(text = paced.orEmpty())
        }

        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(listOf("正在思考…"), observed)

        // Briefly switch to tool status and back before 1200ms elapses.
        compose.mainClock.advanceTimeBy(200L)
        applyStateAndCompose { rawStatus = "正在翻找文件" }

        compose.mainClock.advanceTimeBy(200L)
        applyStateAndCompose { rawStatus = "正在思考…" }

        // Advancing well past 3000ms must never show the cancelled tool status.
        compose.mainClock.advanceTimeBy(3_500L)
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(listOf("正在思考…"), observed)
        compose.onNodeWithText("正在思考…").assertIsDisplayed()
    }

    @Test
    fun `rememberPacedInlineStatus freezes during fade-out and resets immediately on next turn or conversation switch`() {
        compose.mainClock.autoAdvance = false
        var active by mutableStateOf(true)
        var rawStatus by mutableStateOf<String?>("正在整理回复")
        var resetKey by mutableStateOf("conv-A")
        var latestPaced: String? = null
        val observed = mutableListOf<String?>()

        compose.setContent {
            val paced = rememberPacedInlineStatus(
                active = active,
                rawStatus = rawStatus,
                fallbackStatus = "正在准备回复…",
                resetKey = resetKey,
                minIntervalMs = InlineStatusMinUpdateIntervalMs,
                clockMs = { compose.mainClock.currentTime },
            )
            latestPaced = paced
            if (observed.lastOrNull() != paced) {
                observed += paced
            }
            Text(text = paced.orEmpty())
        }

        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals("正在整理回复", latestPaced)

        // Queue a pending update, then end Turn 1 before 1200ms.
        compose.mainClock.advanceTimeBy(200L)
        applyStateAndCompose { rawStatus = "正在补充细节" }

        compose.mainClock.advanceTimeBy(100L)
        applyStateAndCompose {
            active = false
            rawStatus = null
        }

        // Frozen on last displayed text during fade-out; pending update cancelled.
        compose.mainClock.advanceTimeBy(200L)
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals("正在整理回复", latestPaced)
        compose.onNodeWithText("正在整理回复").assertIsDisplayed()

        // Turn 2 starts immediately (only ~500ms after Turn 1 started): displays immediately without stale flash.
        applyStateAndCompose {
            active = true
            rawStatus = "先帮你看看"
        }
        assertEquals("先帮你看看", latestPaced)
        assertEquals(listOf("正在整理回复", "先帮你看看"), observed)
        compose.onNodeWithText("先帮你看看").assertIsDisplayed()

        // Switching conversation resets immediately too.
        compose.mainClock.advanceTimeBy(100L)
        applyStateAndCompose {
            resetKey = "conv-B"
            rawStatus = "正在帮你查天气"
        }
        assertEquals("正在帮你查天气", latestPaced)
        compose.onNodeWithText("正在帮你查天气").assertIsDisplayed()
    }
}
