package app.amber.core.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FactoryPromptSnapshotsTest {

    @Test
    fun frozenSnapshotsMatchAllHistoricalFactorySystemPromptsAndNormalizeCrlfAndWhitespace() {
        val allSystemSnapshots = listOf(
            FROZEN_FACTORY_SYSTEM_PROMPT_LEGACY_V0,
            FROZEN_FACTORY_SYSTEM_PROMPT_V1,
            FROZEN_FACTORY_SYSTEM_PROMPT_V2,
            DEFAULT_AMBER_SYSTEM_PROMPT,
        )
        assertEquals(3, FROZEN_FACTORY_SYSTEM_PROMPT_SNAPSHOTS.size)
        allSystemSnapshots.forEach { snapshot ->
            assertTrue(isFactoryDefaultSystemPrompt(snapshot))
            assertTrue(isFactoryDefaultSystemPrompt("  \r\n" + snapshot.replace("\n", "\r\n") + "\r\n\t "))
            assertFalse(isFactoryDefaultSystemPrompt(snapshot + "。"))
            assertFalse(isFactoryDefaultSystemPrompt(snapshot.dropLast(1)))
        }
        assertFalse(isFactoryDefaultSystemPrompt(""))
        assertFalse(isFactoryDefaultSystemPrompt("   \r\n  "))
    }

    @Test
    fun frozenSnapshotsMatchAllHistoricalFactoryAgentSoulSnapshotsIncludingIndependentV3() {
        assertEquals(4, FROZEN_FACTORY_AGENT_SOUL_SNAPSHOTS.size)
        assertTrue(FROZEN_FACTORY_AGENT_SOUL_V3.contains("图片展示"))
        assertTrue(FROZEN_FACTORY_AGENT_SOUL_V3.contains("wm_zcode_open"))
        assertFalse(FROZEN_FACTORY_AGENT_SOUL_V4.contains("wm_zcode_open"))
        assertNotEquals(FROZEN_FACTORY_AGENT_SOUL_V3, FROZEN_FACTORY_AGENT_SOUL_V4)

        val allSoulSnapshots = listOf(
            FROZEN_FACTORY_AGENT_SOUL_V1,
            FROZEN_FACTORY_AGENT_SOUL_V2,
            FROZEN_FACTORY_AGENT_SOUL_V3,
            FROZEN_FACTORY_AGENT_SOUL_V4,
            PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN,
            PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V2,
            PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V3,
            DEFAULT_AGENT_SOUL_MARKDOWN,
        )
        allSoulSnapshots.forEach { snapshot ->
            assertTrue(isFactoryDefaultAgentSoulMarkdown(snapshot))
            assertTrue(isFactoryDefaultAgentSoulMarkdown("\r\n  " + snapshot.replace("\n", "\r\n") + "  \r\n"))
            assertFalse(isFactoryDefaultAgentSoulMarkdown(snapshot.trim() + "!"))
            assertFalse(isFactoryDefaultAgentSoulMarkdown(snapshot.trim().dropLast(1)))
        }
        assertFalse(isFactoryDefaultAgentSoulMarkdown(""))
        assertFalse(isFactoryDefaultAgentSoulMarkdown("   "))
    }

    @Test
    fun migratedPromptDefaultsKeepsV1UpgradeBehaviorForLegacySnapshotsOnly() {
        val upgradedV3 = Settings(
            systemPrompt = FROZEN_FACTORY_SYSTEM_PROMPT_LEGACY_V0,
            agentRuntime = AgentRuntimeSetting(agentSoulMarkdown = FROZEN_FACTORY_AGENT_SOUL_V3),
        ).withMigratedPromptDefaults()
        assertEquals(DEFAULT_AMBER_SYSTEM_PROMPT, upgradedV3.systemPrompt)
        assertEquals(DEFAULT_AGENT_SOUL_MARKDOWN, upgradedV3.agentRuntime.agentSoulMarkdown)

        val customOneChar = FROZEN_FACTORY_AGENT_SOUL_V3.trim() + "x"
        val preservedCustom = Settings(
            systemPrompt = FROZEN_FACTORY_SYSTEM_PROMPT_V2 + "!",
            agentRuntime = AgentRuntimeSetting(agentSoulMarkdown = customOneChar),
        ).withMigratedPromptDefaults()
        assertEquals(FROZEN_FACTORY_SYSTEM_PROMPT_V2 + "!", preservedCustom.systemPrompt)
        assertEquals(customOneChar, preservedCustom.agentRuntime.agentSoulMarkdown)
    }
}
