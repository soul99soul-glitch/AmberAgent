package app.amber.feature.ui.pages.setting

import app.amber.ai.provider.Model

internal fun Model.vendorPrefix(): String = modelId.substringBefore('/', "")

internal data class ProviderModelGroup(
    val prefix: String?,
    val title: String,
    val models: List<Model>,
) {
    fun expanded(query: String, toggled: Set<String>): Boolean =
        prefix == null || ((query.isNotBlank() || prefix == "group") != (prefix in toggled))
}

internal fun groupProviderModels(
    models: List<Model>,
    labels: Map<String, String>,
): List<ProviderModelGroup> {
    if (models.isEmpty()) return emptyList()
    if (models.size <= 8 && models.none { '/' in it.modelId }) {
        return listOf(ProviderModelGroup(null, "", models))
    }
    return models.groupBy { it.vendorPrefix() }
        .map { (prefix, entries) -> ProviderModelGroup(prefix, labels[prefix] ?: prefix, entries) }
        .sortedWith(compareBy<ProviderModelGroup> {
            when (it.prefix) {
                "group" -> 0
                "auto" -> 1
                "" -> 3
                else -> 2
            }
        }.thenBy { it.prefix?.lowercase() })
}

internal fun List<ProviderModelGroup>.matchingModels(query: String): List<ProviderModelGroup> {
    val terms = query.split(' ').filter { it.isNotBlank() }
    if (terms.isEmpty()) return this
    return mapNotNull { group ->
        val matches = group.models.filter { model ->
            terms.all { term ->
                model.modelId.contains(term, ignoreCase = true) ||
                    model.displayName.contains(term, ignoreCase = true) ||
                    group.title.contains(term, ignoreCase = true)
            }
        }
        if (matches.isEmpty()) null else group.copy(models = matches)
    }
}
