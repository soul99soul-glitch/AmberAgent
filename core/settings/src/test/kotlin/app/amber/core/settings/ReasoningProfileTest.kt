package app.amber.core.settings

import app.amber.ai.core.ReasoningLevel.*
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.registry.ModelRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningProfileTest {
    @Test fun chatAndTasksUseTheSameSupportedLevelsAndDefaults() {
        val five = listOf(LOW, MEDIUM, HIGH, XHIGH, MAX)
        for ((id, levels, default) in listOf(
            Triple("unlisted-chat", listOf(OFF, AUTO, LOW, MEDIUM, HIGH, XHIGH), AUTO),
            Triple("gemini-4-neon", five.dropLast(1), HIGH),
            Triple("gemini-4-argon", five.take(3), MEDIUM),
            Triple("claude-haiku-5-5", listOf(OFF) + five, MEDIUM),
            Triple("claude-fable-5-2", five, HIGH),
            Triple("gpt-6.1-terra", listOf(OFF) + five, MEDIUM),
            Triple("gpt-6.2-sol", five, MEDIUM),
            Triple("glm-5.4", listOf(LOW, HIGH, MAX), MAX),
            Triple("qwen4-max", listOf(OFF, LOW, HIGH, XHIGH), HIGH),
            Triple("minimax-m4", five, MAX),
            Triple("step-5", five, HIGH),
            Triple("k3.2-flash", listOf(LOW, HIGH, MAX), HIGH),
            Triple("kimi-k3.2-flash", listOf(LOW, HIGH, MAX), HIGH),
            Triple("kimi-3.2-flash", listOf(LOW, HIGH, MAX), HIGH),
            Triple("moonshot/k3.2-flash", listOf(LOW, HIGH, MAX), HIGH),
            Triple("kimi-k3.1-pro", listOf(LOW, HIGH, MAX), MAX),
            Triple("deepseek-flash", listOf(OFF, LOW, HIGH, MAX), HIGH),
            Triple("grok-4.7", five.dropLast(1), HIGH),
            Triple("mimo-v2.6-flash", listOf(OFF, AUTO), AUTO),
            Triple("doubao-seed-2-1", listOf(OFF, AUTO), AUTO),
        )) {
            val model = Model(modelId = id, abilities = ModelRegistry.MODEL_ABILITIES.getData(id))
            assertEquals(id, default, model.defaultReasoningLevel())
            assertEquals(id, levels, model.reasoningOptions())
            assertEquals(id, levels, TaskSlot.VOICE.options(model))
        }
    }

    @Test fun haikuKeepsCompressionAndVisionOffWhileOpusRequiresThinking() {
        val haiku = Model(modelId = "claude-haiku-5-5", abilities = listOf(ModelAbility.REASONING))
        val opus = haiku.copy(modelId = "claude-opus-5-6")
        for (slot in listOf(TaskSlot.COMPRESSION, TaskSlot.VISION)) {
            assertEquals(OFF, slot.choice(TaskModels(), slot.options(haiku)))
            assertEquals(LOW, slot.choice(TaskModels(), slot.options(opus)))
        }
    }

    @Test fun staleKimiFlashCatalogCannotExposeInvalidLevels() {
        val model = Model(modelId = "moonshot/k3.2-flash", abilities = listOf(ModelAbility.REASONING),
            supportedReasoningLevels = listOf(MEDIUM, XHIGH))
        assertEquals(listOf(LOW, HIGH, MAX), model.reasoningOptions())
        assertEquals(HIGH, model.defaultReasoningLevel())
        assertTrue(model.copy(abilitiesExplicit = true, abilities = emptyList()).reasoningOptions().isEmpty())
    }

    @Test fun explicitSettingsWinOverInferredDefaults() {
        val model = Model(modelId = "unlisted-chat", abilities = listOf(ModelAbility.TOOL),
            supportedReasoningLevels = listOf(HIGH), abilitiesExplicit = true)
        assertTrue(model.reasoningOptions().isEmpty())
        assertEquals(OFF, model.defaultReasoningLevel())
        assertTrue(TaskSlot.VISION.options(model).isEmpty())
    }
}
