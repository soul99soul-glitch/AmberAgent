package app.amber.core.ai.transformers

import app.amber.core.settings.TaskSlot
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.core.model.AssistantRegex
import app.amber.core.model.Lorebook
import app.amber.core.model.PromptInjection
import app.amber.core.settings.Settings
import app.amber.core.settings.enabledModel
import app.amber.core.settings.findProvider
import kotlin.uuid.Uuid

/** Values captured from the run's settings snapshot, shared by input and output transforms. */
data class TransformerSettings(
    val userNickname: String,
    val messageTemplate: String,
    val regexes: List<AssistantRegex>,
    val enabledModeInjectionIds: Set<Uuid>,
    val enabledLorebookIds: Set<Uuid>,
    val modeInjections: List<PromptInjection.ModeInjection>,
    val lorebooks: List<Lorebook>,
    val timeReminderEnabled: Boolean,
    val injectCurrentTimePerTurn: Boolean = true,
    val miniAppEnabled: Boolean,
    val ocr: OcrSettings,
)

/** Missing configuration is checked only when an image actually needs recognition. */
data class OcrSettings(
    val model: Model?,
    val provider: ProviderSetting?,
    val prompt: String,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
)

fun Settings.toOcrSettings(): OcrSettings {
    val model = enabledModel(ocrModelId)
    return OcrSettings(model, model?.findProvider(providers), ocrPrompt, TaskSlot.VISION.resolve(this, model))
}

fun Settings.toTransformerSettings() = TransformerSettings(
    userNickname = displaySetting.userNickname,
    messageTemplate = messageTemplate,
    regexes = regexes,
    enabledModeInjectionIds = enabledModeInjectionIds,
    enabledLorebookIds = enabledLorebookIds,
    modeInjections = modeInjections,
    lorebooks = lorebooks,
    timeReminderEnabled = agentRuntime.enableTimeReminder,
    injectCurrentTimePerTurn = agentRuntime.injectCurrentTimePerTurn,
    miniAppEnabled = agentRuntime.miniApp.enabled,
    ocr = toOcrSettings(),
)
