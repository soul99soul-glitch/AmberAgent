package app.amber.feature.ui.pages.proactive

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import org.junit.Assert.assertTrue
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

    private fun createTestHarness(
        config: LocalHeartbeatConfig,
        onDispatched: (LocalHeartbeatConfig) -> Unit = {},
    ): Pair<LocalHeartbeatStore, LocalHeartbeatScheduler> {
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage(LocalHeartbeatSnapshot(config = config)))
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
                    onDispatched(store.readSnapshot().config)
                }
            },
            exactAlarmAllowed = { false },
        )
        return store to scheduler
    }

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

        val setupAction = compose.onNodeWithText("Set up")
        val chooseAction = compose.onNodeWithText("Choose model")
        setupAction.assertDoesNotExist()
        chooseAction.assertDoesNotExist()

        compose.runOnIdle { settings.value = Settings(providers = emptyList()) }
        setupAction.performClick()
        compose.runOnIdle {
            assertEquals(Screen.SettingProvider, stack.last())
            settings.value = settings.value.copy(providers = listOf(provider))
        }

        chooseAction.performClick()
        compose.runOnIdle {
            assertEquals(Screen.SettingModels, stack.last())
            settings.value = settings.value.copy(chatModelId = model.id)
        }
        setupAction.assertDoesNotExist()
        chooseAction.assertDoesNotExist()
    }

    @Test
    fun disabledAutoCheckInCollapsesDetailsUntilEnabled() {
        val (store, scheduler) = createTestHarness(LocalHeartbeatConfig(enabled = false))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalHeartbeatSettingsSection(onOpenConversation = {}, store = store, scheduler = scheduler)
                }
            }
        }

        compose.onNodeWithText("Check-in prompt").assertDoesNotExist()
        compose.onNodeWithText("Frequency").assertDoesNotExist()
        compose.onNodeWithText("More settings").assertDoesNotExist()
        compose.onNodeWithTag("local-heartbeat-run-now").assertDoesNotExist()

        compose.onNodeWithContentDescription("Auto check-in").performClick()
        compose.waitForIdle()

        assertTrue(runBlocking { store.readSnapshot().config.enabled })
        compose.onNodeWithText("Check-in prompt").assertIsDisplayed()
        compose.onNodeWithText("Frequency").assertIsDisplayed()
        compose.onNodeWithText("More settings").assertIsDisplayed()
        compose.onNodeWithTag("local-heartbeat-run-now").assertIsDisplayed()
    }

    @Test
    fun selectingFrequencyPersistsImmediatelyWithoutSaveButton() {
        val (store, scheduler) = createTestHarness(LocalHeartbeatConfig(enabled = true, intervalMinutes = 60))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalHeartbeatSettingsSection(onOpenConversation = {}, store = store, scheduler = scheduler)
                }
            }
        }

        compose.onNodeWithText("Save local heartbeat").assertDoesNotExist()
        compose.onNodeWithText("2 hours").performClick()
        compose.waitForIdle()

        assertEquals(120, runBlocking { store.readSnapshot().config.intervalMinutes })
    }

    @Test
    fun runNowWithBlankPromptPromptsForInstructionAndDispatchesOnSave() {
        val config = LocalHeartbeatConfig(enabled = true, quietHoursEnabled = false)
        var dispatchedConfig: LocalHeartbeatConfig? = null
        val (store, scheduler) = createTestHarness(config) { dispatchedConfig = it }

        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalHeartbeatSettingsSection(onOpenConversation = {}, store = store, scheduler = scheduler)
                }
            }
        }

        compose.onNodeWithTag("local-heartbeat-run-now").performClick()
        compose.waitForIdle()

        val saveAndRun = compose.onNodeWithText("Save & run")
        saveAndRun.assertIsNotEnabled()

        compose.onNodeWithTag("local-heartbeat-prompt-input").performTextInput("Review my tasks")
        saveAndRun.performClick()
        compose.waitForIdle()

        assertEquals(
            config.copy(periodicCheckInEnabled = true, periodicCheckInPrompt = "Review my tasks"),
            dispatchedConfig,
        )
    }

    @Test
    fun runNowWithExistingPromptDispatchesImmediately() {
        val config = LocalHeartbeatConfig(
            enabled = true,
            quietHoursEnabled = false,
            periodicCheckInEnabled = true,
            periodicCheckInPrompt = "Check today's reminders",
        )
        var dispatchedConfig: LocalHeartbeatConfig? = null
        val (store, scheduler) = createTestHarness(config) { dispatchedConfig = it }

        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalHeartbeatSettingsSection(onOpenConversation = {}, store = store, scheduler = scheduler)
                }
            }
        }

        compose.onNodeWithTag("local-heartbeat-run-now").performClick()
        compose.waitForIdle()

        assertEquals(config, dispatchedConfig)
    }
}
