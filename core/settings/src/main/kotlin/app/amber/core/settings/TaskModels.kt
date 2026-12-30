package app.amber.core.settings

import app.amber.ai.registry.ModelRegistry
import app.amber.ai.registry.ReasoningProfile
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** A null level follows chat. Keep the saved preference when temporarily switching models. */
@Serializable
data class TaskModels(
    val voiceModelId: Uuid = DEFAULT_AUTO_MODEL_ID,
    val voice: ReasoningLevel? = null,
    val compression: ReasoningLevel? = ReasoningLevel.OFF,
    val vision: ReasoningLevel? = ReasoningLevel.OFF,
)

fun Settings.voiceModel(): Model? = resolveTaskChatModel(taskModels.voiceModelId)

/** Use the same family defaults as the chat composer, with catalog levels taking precedence. */
fun Model.reasoningOptions(): List<ReasoningLevel> {
    if (abilitiesExplicit && ModelAbility.REASONING !in abilities) return emptyList()
    val profile = ModelRegistry.reasoningProfile(modelId)
    // Older catalogs advertised unsupported medium and xhigh levels for K3.2 Flash.
    if (profile == ReasoningProfile.KIMI_32_FLASH) return profile.levels
    if (supportedReasoningLevels.isNotEmpty()) return supportedReasoningLevels.distinct()
    profile?.let { return it.levels }
    val id = modelId.lowercase()
    return when {
        ModelRegistry.GEMINI_3_SERIES.match(id) || ModelRegistry.GEMINI_4.match(id) -> buildList {
            val pro = ModelRegistry.GEMINI_3_PRO.match(id) || ModelRegistry.GEMINI_3_1_PRO.match(id)
            if (!pro) add(ReasoningLevel.OFF)
            add(ReasoningLevel.AUTO)
            add(ReasoningLevel.LOW)
            if (!pro || ModelRegistry.GEMINI_3_1_PRO.match(id)) add(ReasoningLevel.MEDIUM)
            add(ReasoningLevel.HIGH)
        }
        ModelRegistry.GEMINI_2_5_PRO.match(id) -> ReasoningLevel.entries.drop(1)
        ModelRegistry.GEMINI_2_5_FLASH.match(id) -> ReasoningLevel.entries
        "deepseek" in id -> listOf(ReasoningLevel.OFF, ReasoningLevel.HIGH, ReasoningLevel.MAX)
        "claude" in id -> ReasoningLevel.entries.drop(1)
        listOf("gpt", "codex", "o1", "o3", "o4").any { it in id } ->
            listOf(ReasoningLevel.LOW, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH, ReasoningLevel.XHIGH)
        else -> listOf(ReasoningLevel.OFF, ReasoningLevel.AUTO)
    }
}

enum class TaskSlot {
    VOICE, COMPRESSION, VISION;

    fun options(model: Model?): List<ReasoningLevel> =
        if (model != null && ModelAbility.REASONING in model.abilities) model.reasoningOptions() else emptyList()

    private fun minimum(levels: List<ReasoningLevel>) =
        levels.minByOrNull { if (it == ReasoningLevel.AUTO) Int.MAX_VALUE else it.ordinal } ?: ReasoningLevel.OFF

    fun choice(saved: TaskModels, levels: List<ReasoningLevel>): ReasoningLevel? {
        val selected = when (this) {
            VOICE -> saved.voice
            COMPRESSION -> saved.compression
            VISION -> saved.vision
        }
        return if (selected == null || selected in levels) selected else if (this == VOICE) null else minimum(levels)
    }

    fun resolve(settings: Settings, model: Model?): ReasoningLevel {
        val levels = options(model)
        if (levels.isEmpty()) return ReasoningLevel.OFF
        choice(settings.taskModels, levels)?.let { return it }
        val chat = settings.getCurrentChatModel()?.let { settings.resolveSessionDefaults(it).reasoningLevel }
            ?: settings.reasoningLevel
        return chat.takeIf { it in levels } ?: minimum(levels)
    }
}
