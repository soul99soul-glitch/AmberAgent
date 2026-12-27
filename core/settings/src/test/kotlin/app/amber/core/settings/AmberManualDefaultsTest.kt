package app.amber.core.settings

import app.amber.core.settings.prefs.applyBackfillAndSeed
import org.junit.Assert.assertTrue
import org.junit.Test

class AmberManualDefaultsTest {
    @Test
    fun newSettingsAndBothUpgradePathsIncludeManualAndKeepCustomSkills() {
        assertTrue("amber-manual" in Settings().enabledSkills)
        val custom = setOf("my-skill")
        val expected = custom + "amber-manual"
        val restored = applyBackfillAndSeed(Settings(enabledSkills = custom))
        assertTrue(restored.enabledSkills.containsAll(expected))
        val legacy = LegacyAssistantProfile(enabledSkills = custom).canonicalizedForAmberAgent()
        assertTrue(legacy.enabledSkills.containsAll(expected))
    }
}
