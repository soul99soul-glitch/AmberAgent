package app.amber.feature.cron

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation3.runtime.NavKey
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenUiStreamReducer
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.settings.Settings
import app.amber.feature.macgateway.CloudDetailTask
import app.amber.feature.macgateway.CloudDetailWorkItem
import app.amber.feature.ui.pages.setting.CloudTaskContent
import app.amber.feature.ui.components.message.CronReportCard
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.context.Navigator
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class CronReportCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun cloudCardKeepsExpandableSettlementAndBadSnapshotShowsMarkdownImmediately() {
        val snapshot = GenUiStreamReducer.fromRenderNativeToolInput(
            """{"nodes":[{"id":"root","type":"Text","bind":"/data/plan"}],"data":{"plan":"封口快照"},"fallback":"摘要"}""",
            "native_report", "work",
        ).snapshot!!
        val sections = listOf("Artifacts", "Sources", "Blockers")
        val task = CloudDetailTask(
            workItem = CloudDetailWorkItem("work", "云端晨报", "COMPLETED"), brief = "检查",
            resultMarkdown = sections.joinToString("\n\n") { "**$it**" }, uiSnapshot = JsonPrimitive(snapshot.toJsonString()),
        )
        val current = mutableStateOf(task)
        val settings = Settings(agentRuntime = AgentRuntimeSetting(generativeUi = GenerativeUiSetting(enabled = true)))
        val open = RuntimeEnvironment.getApplication().getString(R.string.cloud_detail_full_report)
        val close = RuntimeEnvironment.getApplication().getString(R.string.cloud_detail_hide_report)
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings) {
                MaterialTheme { Column { CloudTaskContent(current.value) } }
            }
        }
        compose.onNodeWithText("封口快照").assertIsDisplayed()
        sections.forEach { compose.onNodeWithText(it, substring = true).assertDoesNotExist() }
        compose.onNodeWithText(open).performClick()
        sections.forEach { compose.onNodeWithText(it, substring = true).assertExists() }
        compose.onNodeWithText(close).performClick()
        sections.forEach { compose.onNodeWithText(it, substring = true).assertDoesNotExist() }
        compose.runOnIdle { current.value = task.copy(uiSnapshot = JsonPrimitive("invalid")) }
        compose.onNodeWithText("封口快照").assertDoesNotExist()
        compose.onNodeWithText(open).assertDoesNotExist()
        sections.forEach { compose.onNodeWithText(it, substring = true).assertExists() }
    }

    @Test fun rendersExactlyOneBodyAndOnlyOffersLocalExecutionNavigation() {
        val task = AgentCronTask("test","晨间安排","提醒","0 9 * * *","UTC",Uuid.random().toString(),true,1,2)
        val snapshot = GenUiStreamReducer.fromRenderNativeToolInput(
            """{"nodes":[{"id":"root","type":"Text","bind":"/data/plan"}],"data":{"plan":"今天休假"},"fallback":"**行程摘要**"}""",
            "native_report", "execution",
        ).snapshot!!
        val part = CronUiRun(task,"worker").projectionPart("【晨间安排】\n\n**行程摘要**", snapshot)
        val current = mutableStateOf(part)
        val local = mutableStateOf(true)
        val nav = mutableListOf<NavKey>()
        val settings = Settings(agentRuntime = AgentRuntimeSetting(generativeUi = GenerativeUiSetting(enabled = true)))
        val open = RuntimeEnvironment.getApplication().getString(R.string.cron_view_execution)
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings, LocalNavController provides Navigator(nav)) {
                MaterialTheme { CronReportCard(current.value, local.value) }
            }
        }
        compose.onNodeWithText("晨间安排").assertIsDisplayed()
        compose.onNodeWithText("今天休假").assertIsDisplayed()
        compose.onNodeWithText("行程摘要", substring = true).assertDoesNotExist()
        compose.onNodeWithText(open).performClick()
        assertEquals(task.conversationId, (nav.single() as Screen.Chat).id)
        compose.runOnIdle {
            current.value = part.copy(metadata = JsonObject(part.metadata!! + (GenUiNativeContract.SURFACE_METADATA_KEY to JsonPrimitive("invalid"))))
            local.value = false
        }
        compose.onNodeWithText(open).assertDoesNotExist()
        compose.onNodeWithText("今天休假").assertDoesNotExist()
        compose.onNodeWithText("行程摘要").assertIsDisplayed()
        compose.onNodeWithText("【晨间安排】", substring = true).assertDoesNotExist()
    }
}
