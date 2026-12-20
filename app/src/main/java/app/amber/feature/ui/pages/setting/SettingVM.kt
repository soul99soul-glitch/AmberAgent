package app.amber.feature.ui.pages.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.magpie.MagpieRoute
import app.amber.core.ai.mcp.McpServerConfig
import app.amber.core.ai.mcp.publishMcpImport

class SettingVM(
    private val settingsStore: SettingsAggregator,
) :
    ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow

    fun updateSettings(transform: (Settings) -> Settings) {
        viewModelScope.launch {
            settingsStore.update(transform)
        }
    }

    suspend fun saveMagpie(
        draft: ProviderSetting.OpenAI,
        route: MagpieRoute,
        fetched: List<Model>?,
        adding: Boolean,
    ) {
        settingsStore.update { current ->
            val existing = current.providers.find { it.id == draft.id } as? ProviderSetting.OpenAI
            check(adding == (existing == null))
            val previous = existing?.models.orEmpty()
            val byId = previous.groupBy { it.modelId }
            val refreshed = fetched.orEmpty().flatMap { model ->
                byId[model.modelId]?.map { old ->
                    old.copy(
                        displayName = model.displayName,
                        inputModalities = model.inputModalities,
                        abilities = model.abilities,
                        contextWindowTokens = model.contextWindowTokens,
                        supportedReasoningLevels = model.supportedReasoningLevels,
                    )
                } ?: listOf(model)
            }
            val received = refreshed.mapTo(mutableSetOf()) { it.modelId }
            val saved = draft.copy(models = refreshed + previous.filterNot { it.modelId in received })
            current.copy(
                providers = if (adding) listOf(saved) + current.providers
                    else current.providers.map { if (it.id == draft.id) saved else it },
                magpieRoutes = current.magpieRoutes + (draft.id.toString() to route),
            )
        }
    }

    suspend fun importProviders(providers: List<ProviderSetting>) {
        settingsStore.update { current ->
            current.copy(providers = providers + current.providers)
        }
    }

    suspend fun importMcpServers(configs: List<McpServerConfig>) {
        settingsStore.publishMcpImport(configs)
    }
}
