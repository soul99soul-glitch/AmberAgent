package app.amber.feature.ui.pages.setting

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.agent.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Graphite's production manifest omits the Compose test host. Register it only
// in Robolectric before the rule launches the activity.
internal fun providerModelComposeRule() = createComposeRule().also {
    val app = ApplicationProvider.getApplicationContext<Application>()
    shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class ModelPickerSheetTest {
    @get:Rule
    val compose = providerModelComposeRule()

    @Test
    fun confirmAppliesBatchSelectionOnceWithCompleteFinalModels() {
        val selected = listOf(model("keep"), model("remove"))
        val available = selected + listOf(model("add-a"), model("add-b"))
        var callbackCount = 0
        var applied = emptyList<Model>()
        val context = ApplicationProvider.getApplicationContext<Application>()

        compose.setContent {
            ModelPickerSheet(
                models = available,
                selectedModels = selected,
                parentProvider = ProviderSetting.OpenAI(),
                onApplyModels = {
                    callbackCount += 1
                    applied = it
                },
                onCreateBlank = {},
                onDismiss = {},
            )
        }

        compose.onNodeWithText("remove").performClick()
        compose.onNodeWithText("add-a").performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(3)
        compose.onNodeWithText("add-b").performClick()
        compose.onNodeWithText(context.getString(R.string.confirm)).performClick()

        assertEquals(1, callbackCount)
        assertEquals(listOf("keep", "add-a", "add-b"), applied.map { it.modelId })
    }

    @Test
    fun magpieSearchExpandsGroupAndSelectsOnlyMatchesWithServerMetadata() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val route = model("group/main")
        val first = model("vendor/one").copy(displayName = "Fast A", contextWindowTokens = 512000)
        val second = model("vendor/two").copy(displayName = "Fast B")
        val available = listOf(route, first, second, model("vendor/three"))
        var applied = emptyList<Model>()
        compose.setContent {
            ModelPickerSheet(
                models = available,
                selectedModels = listOf(route),
                parentProvider = ProviderSetting.OpenAI(),
                preserveMetadata = true,
                onApplyModels = { applied = it },
                onDismiss = {},
            )
        }

        compose.onNodeWithText("group/main").assertIsDisplayed()
        compose.onNodeWithText("Fast A").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("fast")
        compose.onNodeWithText("Fast A").assertIsDisplayed()
        compose.onNodeWithText("vendor/three").assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.provider_model_select_group)).performClick()
        compose.onNodeWithText("2/2").assertIsDisplayed()
        assertEquals(emptyList<Model>(), applied)
        compose.onNodeWithText(context.getString(R.string.confirm)).performClick()
        assertEquals(listOf(route, first, second), applied)
    }

    private fun model(modelId: String) = Model(
        modelId = modelId,
        displayName = modelId,
    )
}
