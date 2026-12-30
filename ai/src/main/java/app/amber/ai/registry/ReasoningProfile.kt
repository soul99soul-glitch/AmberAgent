package app.amber.ai.registry

import app.amber.ai.core.ReasoningLevel
import app.amber.ai.core.ReasoningLevel.*

private val fullEffort = listOf(LOW, MEDIUM, HIGH, XHIGH, MAX)

/** The picker and the provider must agree even when a saved level belongs to another model. */
enum class ReasoningProfile(val default: ReasoningLevel, val levels: List<ReasoningLevel>) {
    GENERIC(AUTO, listOf(OFF, AUTO, LOW, MEDIUM, HIGH, XHIGH)),
    GEMINI_4(MEDIUM, listOf(LOW, MEDIUM, HIGH)),
    GEMINI_4_XHIGH(HIGH, listOf(LOW, MEDIUM, HIGH, XHIGH)),
    CLAUDE(MEDIUM, fullEffort),
    CLAUDE_HAIKU_55(MEDIUM, listOf(OFF) + fullEffort),
    FABLE(HIGH, fullEffort),
    GPT_6(MEDIUM, fullEffort),
    TERRA(MEDIUM, listOf(OFF) + fullEffort),
    GLM_54(MAX, listOf(LOW, HIGH, MAX)),
    QWEN_4(HIGH, listOf(OFF, LOW, HIGH, XHIGH)),
    MINIMAX_M4(MAX, fullEffort),
    STEP_5(HIGH, fullEffort),
    KIMI_3(MAX, listOf(LOW, HIGH, MAX)),
    KIMI_32_FLASH(HIGH, listOf(LOW, HIGH, MAX)),
    DEEPSEEK_FLASH(HIGH, listOf(OFF, LOW, HIGH, MAX)),
    GROK_47(HIGH, listOf(LOW, MEDIUM, HIGH, XHIGH));

    fun resolve(requested: ReasoningLevel): ReasoningLevel = when {
        requested in levels -> requested
        requested == AUTO -> default
        requested == OFF -> LOW
        requested == MEDIUM -> HIGH
        else -> levels.last()
    }
}

// Match a complete family/version, including provider prefixes and dated variants.
// In particular, kimi-30 and kimi-k2.3 must not inherit K3 wire fields.
internal fun nativeReasoningProfile(modelId: String): ReasoningProfile? {
    val id = modelId.trim().lowercase().substringAfterLast('/').substringBefore(':')
        .replace('.', '-').replace('_', '-').replace(' ', '-')
    fun family(name: String) = id == name || id.startsWith("$name-")
    return when {
        family("gemini-4-neon") || family("gemini-4-hydrogen") -> ReasoningProfile.GEMINI_4_XHIGH
        family("gemini-4") && !id.contains("-image") -> ReasoningProfile.GEMINI_4
        family("claude-opus-5-6") || family("claude-sonnet-5-6") -> ReasoningProfile.CLAUDE
        family("claude-haiku-5-5") -> ReasoningProfile.CLAUDE_HAIKU_55
        family("claude-fable-5-2") || family("claude-mythos-5-2") -> ReasoningProfile.FABLE
        family("gpt-6-1-terra") -> ReasoningProfile.TERRA
        family("gpt-6") -> ReasoningProfile.GPT_6
        family("glm-5-4") -> ReasoningProfile.GLM_54
        family("qwen4-max") || family("qwen-4-max") -> ReasoningProfile.QWEN_4
        family("minimax-m4") -> ReasoningProfile.MINIMAX_M4
        family("step-5") -> ReasoningProfile.STEP_5
        family("kimi-k3-2-flash") || family("kimi-3-2-flash") ||
            family("kimi3-2-flash") || family("k3-2-flash") -> ReasoningProfile.KIMI_32_FLASH
        family("kimi-k3") || family("kimi-3") || family("kimi3") || family("k3") -> ReasoningProfile.KIMI_3
        family("deepseek-v4-1-flash") || id == "deepseek-flash" -> ReasoningProfile.DEEPSEEK_FLASH
        family("grok-4-7") -> ReasoningProfile.GROK_47
        else -> null
    }
}
