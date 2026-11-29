package app.amber.feature.ui.pages.proactive

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.navigation3.runtime.NavKey
import app.amber.agent.Screen
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.core.settings.Settings
import app.amber.feature.proactive.heartbeat.InMemoryLocalHeartbeatStorage
import app.amber.feature.proactive.heartbeat.LocalHeartbeatAlarmOperations
import app.amber.feature.proactive.heartbeat.LocalHeartbeatConfig
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduler
import app.amber.feature.proactive.heartbeat.LocalHeartbeatSnapshot
import app.amber.feature.proactive.heartbeat.LocalHeartbeatStore
import app.amber.feature.proactive.heartbeat.LocalHeartbeatWorkOperations
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.Navigator
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [34], application = Application::class, qualifiers = "en")
class LocalHeartbeatSettingsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun missingChatModelRoutesToASettingsPageWhereItCanBeConfigured() {
        val model = Model(modelId = "chat")
        val provider = ProviderSetting.OpenAI(models = listOf(model))
        val settings = mutableStateOf(Settings.dummy())
        val stack = mutableListOf<NavKey>(Screen.SettingCronTasks)
        val navigator = Navigator(stack)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalNavController provides navigator) {
                    LocalProactiveModelSetup(settings.value)
                }
            }
        }

        val providersAction = compose.onNodeWithText("Providers")
        val chooseAction = compose.onNodeWithText("Choose model")
        providersAction.assertDoesNotExist()
        chooseAction.assertDoesNotExist()
        compose.runOnIdle { settings.value = Settings(providers = emptyList()) }
        providersAction.performClick()
        compose.runOnIdle {
            assertEquals(Screen.SettingProvider, stack.last())
            settings.value = settings.value.copy(providers = listOf(provider))
        }
        chooseAction.performClick()
        compose.runOnIdle {
            assertEquals(Screen.SettingModels, stack.last())
            settings.value = settings.value.copy(chatModelId = model.id)
        }
        providersAction.assertDoesNotExist()
        chooseAction.assertDoesNotExist()
    }

    @Test
    fun checkNowRequiresAnInstructionAndDispatchesWithTheEditedPrompt() {
        val config = LocalHeartbeatConfig(enabled = true, quietHoursEnabled = false)
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage(LocalHeartbeatSnapshot(config = config)))
        var dispatchedConfig: LocalHeartbeatConfig? = null
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = object : LocalHeartbeatAlarmOperations {
                override fun scheduleExact(triggerAtEpochMs: Long) = Unit
                override fun cancel() = Unit
            },
            workOperations = object : LocalHeartbeatWorkOperations {
                override suspend fun scheduleDelayedFallback(delayMs: Long) = Unit
                override suspend fun cancelFallback() = Unit
                override suspend fun enqueueImmediateTick(reason: String) {
                    dispatchedConfig = store.readSnapshot().config
                }
            },
            exactAlarmAllowed = { false },
        )
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalHeartbeatSettingsSection(onOpenConversation = {}, store = store, scheduler = scheduler)
                }
            }
        }

        compose.onNodeWithContentDescription("Periodic check-in (Optional)").performScrollTo().performClick()
        val checkNow = compose.onNodeWithText("Check now")
        checkNow.assertIsNotEnabled()
        compose.onNodeWithText("Save local heartbeat").assertIsNotEnabled()
        assertFalse(runBlocking { store.readSnapshot().config.periodicCheckInEnabled })

        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("Review my tasks")
        checkNow.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(config.copy(periodicCheckInEnabled = true, periodicCheckInPrompt = "Review my tasks"), dispatchedConfig)
        }
    }
}
