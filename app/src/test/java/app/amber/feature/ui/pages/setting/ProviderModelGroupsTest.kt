package app.amber.feature.ui.pages.setting

import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Model
import app.amber.feature.ui.components.ai.resolveComposerReasoningState
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.ModelType
import app.amber.ai.provider.ProviderSetting
import app.amber.feature.ui.components.ai.buildModelProviderIndex
import app.amber.feature.ui.components.ai.pickerModelsByProvider
import app.amber.feature.ui.components.ai.visibleForPicker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelGroupsTest {
    private val labels = mapOf("group" to "路由组", "auto" to "智能路由", "" to "其他")

    @Test
    fun routesBeforeVendorsAndServerOrderPreservedWithinGroup() {
        val models = listOf("z/a", "openai/two", "auto/b", "group/c", "openai/one", "basic")
            .map { Model(modelId = it) }
        val groups = groupProviderModels(models, labels)
        assertEquals(listOf("路由组", "智能路由", "openai", "z", "其他"), groups.map { it.title })
        assertEquals(listOf(models[1], models[4]), groups[2].models)
        assertEquals(listOf("group"), groups.filter { it.expanded("", emptySet()) }.map { it.prefix })
        assertFalse(groups.first().expanded("", setOf("group")))
        assertTrue(groups[1].expanded("", setOf("auto")))
    }

    @Test
    fun smallPlainCatalogStaysFlatAndLongPlainCatalogCanCollapse() {
        val entries = List(9) { Model(modelId = "model-$it") }
        val flat = groupProviderModels(entries.take(8), labels).single()
        assertNull(flat.prefix)
        assertTrue(flat.expanded("", emptySet()))
        assertEquals("其他", groupProviderModels(entries, labels).single().title)
    }

    @Test
    fun searchMatchesDisplayNameIdAndLocalizedLabelAndExpandsHits() {
        val hit = Model(modelId = "auto/v1", displayName = "Swift Vision")
        val groups = groupProviderModels(listOf(hit, Model(modelId = "auto/v2"), Model(modelId = "group/v1")), labels)
        val query = "智能路由 V1 vision"
        val group = groups.matchingModels(query).single()
        assertEquals(listOf(hit), group.models)
        assertTrue(group.expanded(query, emptySet()))
        assertTrue(groups.matchingModels("unlisted").isEmpty())
    }

    @Test
    fun hiddenModelsLeaveRowsAndFavoritesOnlyAfterSwitchingAway() {
        val hidden = Model(modelId = "vendor/one")
        val visible = Model(modelId = "vendor/two")
        val sameName = Model(modelId = hidden.modelId)
        val first = ProviderSetting.OpenAI(models = listOf(hidden, visible))
        val other = ProviderSetting.OpenAI(models = listOf(sameName))
        val providers = listOf(first, other)
        val hiddenIds = mapOf(first.id.toString() to setOf(hidden.modelId))
        val current = providers.visibleForPicker(hiddenIds, hidden.id)
        assertEquals(hidden, current.buildModelProviderIndex(ModelType.CHAT)[hidden.id]?.model)
        assertEquals(first.models, current.pickerModelsByProvider(ModelType.CHAT, null)[first.id])
        for (selection in listOf(visible.id, null)) {
            val choices = providers.visibleForPicker(hiddenIds, selection)
            assertFalse(choices.buildModelProviderIndex(ModelType.CHAT).containsKey(hidden.id))
            val rows = choices.pickerModelsByProvider(ModelType.CHAT, null)
            assertEquals(listOf(visible), rows[first.id])
            assertEquals(listOf(sameName), rows[other.id])
        }
        assertEquals(listOf(hidden, visible), first.models)
    }

    @Test
    fun magpieCatalogRefreshOnlyUpdatesMetadataOfExistingModels() {
        val catalog = List(97) { Model(modelId = "vendor/$it") } +
            Model(modelId = "group/main", displayName = "Main", contextWindowTokens = 120000)
        assertTrue(refreshMagpieSelection(emptyList(), catalog).isEmpty())
        val saved = Model(modelId = "group/main", displayName = "Old")
        val manual = Model(modelId = "custom")
        val selection = listOf(manual, saved, catalog.first())
        assertEquals(
            listOf(manual, saved.copy(displayName = "Main", contextWindowTokens = 120000), catalog.first()),
            refreshMagpieSelection(selection, catalog),
        )
        assertEquals(selection, refreshMagpieSelection(selection, emptyList()))
    }

    @Test fun refreshingMagpiePreservesManuallyDisabledReasoning() {
        val saved = Model(modelId = "new-chat", abilitiesExplicit = true, abilities = listOf(ModelAbility.TOOL))
        val fetched = saved.copy(abilitiesExplicit = false, abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))
        assertEquals(saved, refreshMagpieSelection(listOf(saved), listOf(fetched)).single())
    }

    @Test fun composerUsesLegalLevelsForSavedGeminiFourPreferences() {
        val model = Model(modelId = "gemini-4-hydrogen", abilities = listOf(ModelAbility.REASONING))
        assertEquals(ReasoningLevel.LOW, resolveComposerReasoningState(model, ReasoningLevel.OFF).selectedLevel)
        assertEquals(ReasoningLevel.HIGH, resolveComposerReasoningState(model, ReasoningLevel.AUTO).selectedLevel)
    }
}
