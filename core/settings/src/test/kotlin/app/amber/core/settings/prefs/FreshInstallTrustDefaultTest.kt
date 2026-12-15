package app.amber.core.settings.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import app.amber.core.agent.utils.JsonInstant
import app.amber.core.infra.AppScope
import app.amber.core.infra.PreferencesKeys
import app.amber.core.settings.AgentApprovalMode
import app.amber.core.settings.AgentRuntimeSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FreshInstallTrustDefaultTest {

    private lateinit var scope: AppScope

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = AppScope()
    }

    @After
    fun tearDown() {
        runBlocking {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
        Dispatchers.resetMain()
    }

    private fun createAgentPrefs(): AgentPrefs = AgentPrefs(
        dataStore = object : DataStore<Preferences> {
            override val data = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences) = emptyPreferences()
        },
        scope = scope,
    )

    @Test
    fun `fresh install defaults to dailyAuto while existing installs are never silently migrated`() {
        val prefs = createAgentPrefs()

        // 1) Truly fresh install (empty preferences) -> STANDARD_AUTO (dailyAuto)
        val fresh = prefs.readFrom(emptyPreferences())
        assertEquals(AgentApprovalMode.STANDARD_AUTO, fresh.agentRuntime.approvalMode)
        assertTrue(fresh.agentRuntime.autoApproveAllToolCalls)
        assertFalse(fresh.agentRuntime.autoApproveHighRiskToolCalls)

        // 2) Existing install with explicit CAUTIOUS saved -> stays CAUTIOUS
        val existingExplicit = prefs.readFrom(
            mutablePreferencesOf(
                PreferencesKeys.AGENT_RUNTIME to JsonInstant.encodeToString(
                    AgentRuntimeSetting(autoApproveAllToolCalls = false, autoApproveHighRiskToolCalls = false),
                ),
            ),
        )
        assertEquals(AgentApprovalMode.CAUTIOUS, existingExplicit.agentRuntime.approvalMode)

        // 3) Existing legacy JSON omitting autoApproveAllToolCalls -> stays CAUTIOUS (no silent migration)
        val existingLegacyOmitted = prefs.readFrom(
            mutablePreferencesOf(
                PreferencesKeys.AGENT_RUNTIME to """{"maxToolLoopSteps":32}""",
            ),
        )
        assertEquals(AgentApprovalMode.CAUTIOUS, existingLegacyOmitted.agentRuntime.approvalMode)

        // 4) Existing install with other persisted keys (e.g. LAUNCH_COUNT) and no AGENT_RUNTIME -> stays CAUTIOUS
        val existingWithoutAgentKey = prefs.readFrom(
            mutablePreferencesOf(PreferencesKeys.LAUNCH_COUNT to 5),
        )
        assertEquals(AgentApprovalMode.CAUTIOUS, existingWithoutAgentKey.agentRuntime.approvalMode)
    }
}
