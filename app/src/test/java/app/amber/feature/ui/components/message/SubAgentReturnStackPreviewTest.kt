package app.amber.feature.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.Settings
import app.amber.feature.ui.context.LocalSettings
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class SubAgentReturnStackPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun switchingBetweenShortAndLongReportsKeepsThePreviewHeight() {
        val steps = listOf(
            returned("short", "勇者", "一行报告"),
            returned("long", "幽灵", (1..16).joinToString("\n\n") { "第 $it 段报告正文。" }),
        )
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme { SubAgentReturnStackCapsule(steps) }
            }
        }

        compose.onNodeWithText("查看过程", substring = true).performClick()
        val preview = compose.onNodeWithTag("subagent-report-preview")
        preview.assertHeightIsEqualTo(168.dp)
        compose.onNodeWithText("幽灵").performClick()
        preview.assertHeightIsEqualTo(168.dp)
    }

    private fun returned(runId: String, nickname: String, text: String): ThinkingStep.SubAgentTaskStep {
        val output = buildJsonObject {
            put("run_id", runId)
            put("status", "completed")
            put("nickname", nickname)
            put("display_text", text)
        }
        return ThinkingStep.SubAgentTaskStep(runId, listOf(UIMessagePart.Tool(
            toolCallId = runId,
            toolName = "subagent_wait",
            input = "{}",
            output = listOf(UIMessagePart.Text(output.toString())),
        )))
    }
}
