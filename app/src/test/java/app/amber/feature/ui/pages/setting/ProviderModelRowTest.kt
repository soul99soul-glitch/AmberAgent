package app.amber.feature.ui.pages.setting

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import app.amber.agent.R
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class ProviderModelRowTest {
    @get:Rule
    val compose = providerModelComposeRule()

    @Test
    fun swipeZoneHiddenAtRestMenuActionsWorkAndSwipeDeletes() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val delete = context.getString(R.string.delete)
        val moreOptions = context.getString(R.string.more_options)
        val setCurrent = context.getString(R.string.setting_provider_page_model_set_current)
        var currentChanges = 0
        var editorOpens = 0
        var deletions = 0
        val hidden = mutableStateOf(false)

        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp)) {
                        ProviderModelRow(
                            model = Model(modelId = "qwen3.8-flash", type = ModelType.CHAT),
                            modifier = Modifier.testTag("model-row"),
                            isCurrent = false,
                            hidden = hidden.value,
                            onToggleHidden = { hidden.value = !hidden.value },
                            onSetCurrent = { currentChanges += 1 },
                            onDelete = { deletions += 1 },
                            onOpenEditor = { editorOpens += 1 },
                        )
                    }
                }
            }
        }

        // 2026-09-13 fix: the delete zone is not composed while the row is at rest.
        compose.onNodeWithText(delete).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.provider_model_hide)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.provider_model_show)).performClick()
        assertEquals(false, hidden.value)
        assertEquals(0, editorOpens)

        compose.onNodeWithText("qwen3.8-flash").performClick()
        assertEquals(1, editorOpens)

        compose.onNodeWithContentDescription(moreOptions).performClick()
        compose.onNodeWithText(setCurrent).assertIsDisplayed().performClick()
        assertEquals(1, currentChanges)
        assertEquals(1, editorOpens)
        assertEquals(0, deletions)

        compose.onNodeWithTag("model-row").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1, deletions)
        assertEquals(1, editorOpens)
        compose.onNodeWithText(delete).assertDoesNotExist()
    }
}
