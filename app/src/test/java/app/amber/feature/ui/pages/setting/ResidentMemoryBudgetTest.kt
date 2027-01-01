package app.amber.feature.ui.pages.setting

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import app.amber.agent.R
import app.amber.core.memory.recall.ResidentMemoryUsage
import app.amber.core.settings.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN")
class ResidentMemoryBudgetTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun presetCustomLockAndResetReevaluateTheLastInjection() {
        val context = RuntimeEnvironment.getApplication()
        val settings = mutableStateOf(Settings())
        val usage = mutableStateOf(ResidentMemoryUsage(2200, 4000, truncated = false))
        fun label(id: Int) = compose.onNodeWithText(context.getString(id))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MemoryRecallSubpage(settings.value, usage.value) { update ->
                        settings.value = settings.value.copy(agentRuntime = update(settings.value.agentRuntime))
                    }
                }
            }
        }
        label(R.string.memory_resident_over).assertDoesNotExist()
        label(R.string.memory_resident_budget).performClick()
        compose.onNodeWithText("2000").performClick()
        label(R.string.common_save).performClick()
        label(R.string.memory_resident_over).assertIsDisplayed()
        label(R.string.memory_resident_truncated).assertDoesNotExist()
        compose.onAllNodes(isToggleable())[1].performClick()
        compose.runOnIdle { assertTrue(settings.value.agentRuntime.memoryRecall.residentBudgetLocked) }
        label(R.string.memory_resident_budget).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("12001")
        label(R.string.common_save).assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("7051")
        label(R.string.common_save).performClick()
        label(R.string.memory_resident_over).assertDoesNotExist()
        compose.runOnIdle { assertEquals(7051, settings.value.agentRuntime.memoryRecall.residentBudget) }
        label(R.string.memory_resident_budget).performClick()
        label(R.string.setting_model_page_reset_to_default).performClick()
        compose.runOnIdle {
            assertEquals(4000, settings.value.agentRuntime.memoryRecall.residentBudget)
            assertTrue(settings.value.agentRuntime.memoryRecall.residentBudgetLocked)
            usage.value = usage.value.copy(truncated = true)
        }
        label(R.string.memory_resident_over).assertDoesNotExist()
        label(R.string.memory_resident_truncated).assertIsDisplayed()
    }
}
