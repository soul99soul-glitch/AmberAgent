package app.amber.ai.provider.magpie

import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.registry.ModelRegistry
import app.amber.ai.util.json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

internal fun parseMagpieModels(body: String): List<Model> {
    val data = json.parseToJsonElement(body).jsonObject["data"] as? JsonArray ?: error("模型列表格式无效")
    return data.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        fun text(name: String) = (obj[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        fun number(name: String) = text(name)?.toIntOrNull()?.takeIf { it > 0 }
        fun flag(name: String) = (obj[name] as? JsonPrimitive)?.booleanOrNull
        val id = text("id") ?: return@mapNotNull null
        val inputs = (obj["modalities"] as? JsonObject)?.get("input") as? JsonArray
        val levels = sequenceOf("reasoning_levels", "supported_reasoning_levels").mapNotNull { field ->
            (obj[field] as? JsonArray)?.mapNotNull {
                val value = (it as? JsonPrimitive)?.contentOrNull?.lowercase()
                ReasoningLevel.entries.find { level -> level.effort == value || level.name.lowercase() == value }
            }?.distinct()?.takeIf { it.isNotEmpty() }
        }.firstOrNull().orEmpty()
        val defaults = ModelRegistry.MODEL_ABILITIES.getData(id)
        Model(
            modelId = id,
            type = ModelRegistry.registrationType(id),
            displayName = text("display_name") ?: text("magpie_label") ?: id,
            contextWindowTokens = number("context_length") ?: number("context_window")
                ?: ModelRegistry.MODEL_CONTEXT_WINDOW.getData(id),
            inputModalities = if (inputs == null) ModelRegistry.MODEL_INPUT_MODALITIES.getData(id) else buildList {
                add(Modality.TEXT)
                if (JsonPrimitive("image") in inputs) add(Modality.IMAGE)
                if (JsonPrimitive("video") in inputs) add(Modality.VIDEO)
            },
            abilities = buildList {
                if (flag("tool_call") ?: (ModelAbility.TOOL in defaults)) add(ModelAbility.TOOL)
                if (flag("reasoning") ?: (levels.any { it.isEnabled } || ModelAbility.REASONING in defaults)) {
                    add(ModelAbility.REASONING)
                }
            },
            supportedReasoningLevels = levels,
        )
    }.distinctBy { it.modelId }.sortedBy {
        when {
            it.modelId.startsWith("group/") -> 0
            it.modelId.startsWith("auto/") -> 1
            else -> 2
        }
    }
}
