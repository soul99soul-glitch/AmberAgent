package app.amber.core.settings.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.core.IOException
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import app.amber.ai.provider.magpie.MagpieRoute
import app.amber.ai.provider.ProviderSetting
import app.amber.core.infra.AppScope
import app.amber.core.settings.DEFAULT_PROVIDERS
import app.amber.core.infra.PreferencesKeys
import app.amber.core.settings.secret.SecretRedactor
import app.amber.core.settings.secret.SecretStore
import app.amber.core.agent.utils.JsonInstant
import app.amber.core.settings.shareSettingsRawFlow
import app.amber.core.settings.toMutableStateFlow

data class ProviderPrefsData(
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val magpieRoutes: Map<String, MagpieRoute> = emptyMap(),
    val hiddenModelIds: Map<String, Set<String>> = emptyMap(),
    val imageModelsSeededVersion: Int = 0,
)

class ProviderPrefs(
    private val dataStore: DataStore<Preferences>,
    scope: AppScope,
    private val secretStore: SecretStore,
) {
    private val redactor = SecretRedactor(secretStore)

    internal val rawFlow: SharedFlow<ProviderPrefsData> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { readFrom(it) }
        .distinctUntilChanged()
        .shareSettingsRawFlow(scope)

    val flow: StateFlow<ProviderPrefsData> = rawFlow
        .toMutableStateFlow(scope, ProviderPrefsData())

    suspend fun update(transform: (ProviderPrefsData) -> ProviderPrefsData) {
        dataStore.edit { p ->
            val current = readFrom(p)
            val next = transform(current)
            if (next == current) return@edit
            writeTo(p, next)
        }
    }

    internal fun readFrom(p: Preferences): ProviderPrefsData {
        val refs = redactor.readRefs(p)
        return ProviderPrefsData(
            providers = p[PreferencesKeys.PROVIDERS]?.let { raw ->
                raw.decodeJsonOrNull<List<ProviderSetting>>()?.let {
                    redactor.rehydrateProviders(it, refs)
                }
            } ?: DEFAULT_PROVIDERS,
            magpieRoutes = p[PreferencesKeys.MAGPIE_ROUTES]?.decodeJsonOrNull<Map<String, MagpieRoute>>().orEmpty(),
            hiddenModelIds = p[PreferencesKeys.HIDDEN_MODEL_IDS]?.decodeJsonOrNull<Map<String, Set<String>>>().orEmpty(),
            imageModelsSeededVersion = if (p[PreferencesKeys.SEEDED_IMAGE_MODELS_V1] == true) 1 else 0,
        )
    }

    private fun writeTo(p: MutablePreferences, data: ProviderPrefsData) {
        // P1-01: redaction 由 SettingsAggregator.writeSettings 统一执行
        p[PreferencesKeys.PROVIDERS] = JsonInstant.encodeToString(data.providers)
        p.writeMagpieRoutes(data.providers, data.magpieRoutes)
        p.writeHiddenModelIds(data.providers, data.hiddenModelIds)
        if (data.imageModelsSeededVersion > 0) {
            p[PreferencesKeys.SEEDED_IMAGE_MODELS_V1] = true
        }
    }
}

internal fun MutablePreferences.writeMagpieRoutes(providers: List<ProviderSetting>, routes: Map<String, MagpieRoute>) {
    val active = routes.filterKeys { id -> providers.any { it is ProviderSetting.OpenAI && it.id.toString() == id } }
    if (active.isEmpty()) remove(PreferencesKeys.MAGPIE_ROUTES)
    else this[PreferencesKeys.MAGPIE_ROUTES] = JsonInstant.encodeToString(active)
}

internal fun MutablePreferences.writeHiddenModelIds(
    providers: List<ProviderSetting>,
    hidden: Map<String, Set<String>>,
) {
    val active = buildMap {
        for (provider in providers) {
            val key = provider.id.toString()
            val ids = hidden[key] ?: continue
            val kept = provider.models.mapNotNullTo(mutableSetOf()) { it.modelId.takeIf(ids::contains) }
            if (kept.isNotEmpty()) put(key, kept)
        }
    }
    if (active.isEmpty()) remove(PreferencesKeys.HIDDEN_MODEL_IDS)
    else this[PreferencesKeys.HIDDEN_MODEL_IDS] = JsonInstant.encodeToString(active)
}
