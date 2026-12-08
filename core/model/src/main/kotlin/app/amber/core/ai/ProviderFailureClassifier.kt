package app.amber.core.ai

import app.amber.ai.util.HttpException
import java.io.IOException

/**
 * Classifies upstream provider failures with HTTP transport status priority:
 * - Never misclassifies network/IO failures or regular HTTP 401/403/429/5xx as content safety.
 * - Maps HTTP 422 / `new_sensitive` / `1027` safety rejections to friendly Chinese copy.
 * - Maps HTTP 422 / 429 (or matching non-transport safety/rate-limit markers) to subagent
 *   model-pool fallback reasons.
 */
object ProviderFailureClassifier {
    const val FRIENDLY_CONTENT_SAFETY_MESSAGE =
        "上游模型触发了内容安全拦截，可换个说法或切换模型重试。"

    enum class PoolFallbackReason(val wireValue: String) {
        CONTENT_MODERATION_422("http_422_moderation"),
        RATE_LIMITED_429("http_429_rate_limit"),
    }

    private val transportStatusRegex = Regex(
        """(?:^|\bhttp(?:/\d+(?:\.\d+)?)?\s+|\b(?:request failed|failed to get response|invalid):\s+|\bstatus(?: code)?:?\s+)([45][0-9]{2})(?:\b|$)""",
        RegexOption.IGNORE_CASE,
    )

    private val contentPolicyJsonRegex = Regex(
        """"(?:code|type)"\s*:\s*"(?:content_filter|content_policy|content_policy_violation)"""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Extracts an HTTP 4xx/5xx transport status from a provider failure message without
     * mistakenly matching unrelated numbers inside upstream JSON bodies.
     */
    fun providerHttpStatus(message: String?): Int? {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val match = transportStatusRegex.find(raw) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()
    }

    fun isTransportNetworkError(error: Throwable?): Boolean {
        if (error == null) return false
        if (typedHttpStatus(error) != null) return false
        return generateSequence(error) { it.cause }.any {
            it is IOException || it.message?.contains("nsurlerrordomain", ignoreCase = true) == true
        }
    }

    fun isContentSafetyRejection(error: Throwable?): Boolean {
        if (error == null || isTransportNetworkError(error)) return false
        val message = collectErrorMessage(error)
        return isContentSafetyRejectionMessage(message, typedHttpStatus(error) ?: providerHttpStatus(message))
    }

    fun isContentSafetyRejectionMessage(message: String?): Boolean =
        isContentSafetyRejectionMessage(message, providerHttpStatus(message))

    private fun isContentSafetyRejectionMessage(message: String?, status: Int?): Boolean {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val lower = raw.lowercase()
        if (lower.contains("nsurlerrordomain")) return false

        // HTTP status-code-first guard: never misclassify 401/403/429/5xx as content safety.
        if (status != null && status != 400 && status != 422) {
            return false
        }

        if (
            lower.contains("new_sensitive") ||
            lower.contains("(1027)") ||
            contentPolicyJsonRegex.containsMatchIn(lower) ||
            lower.contains("blocked by content") ||
            lower.contains("sensitive_content") ||
            lower.contains("data_inspection_failed") ||
            lower.contains("moderation_blocked") ||
            lower.contains("内容安全") ||
            lower.contains("敏感内容")
        ) {
            return true
        }
        if (
            containsIsolatedCode("1027", lower) &&
            (lower.contains("sensitive") || lower.contains("422") || lower.contains("output"))
        ) {
            return true
        }
        if (
            lower.contains("unprocessable_entity_error") &&
            (
                lower.contains("sensitive") ||
                    lower.contains("safety") ||
                    lower.contains("content filter") ||
                    lower.contains("content policy")
                )
        ) {
            return true
        }
        if (
            lower.contains("safety") &&
            (
                lower.contains("block") ||
                    lower.contains("filter") ||
                    lower.contains("violat") ||
                    lower.contains("reject") ||
                    lower.contains("prohibited") ||
                    lower.contains("intercept")
                )
        ) {
            return true
        }
        return false
    }

    fun fallbackReason(error: Throwable?): PoolFallbackReason? {
        if (error == null || isTransportNetworkError(error)) return null
        val message = collectErrorMessage(error)
        return fallbackReasonForMessage(message, typedHttpStatus(error) ?: providerHttpStatus(message))
    }

    fun fallbackReasonForMessage(message: String?): PoolFallbackReason? =
        fallbackReasonForMessage(message, providerHttpStatus(message))

    private fun fallbackReasonForMessage(message: String?, status: Int?): PoolFallbackReason? {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val lower = raw.lowercase()
        if (lower.contains("nsurlerrordomain")) return null

        // HTTP status-code-first classification.
        if (status != null) {
            return when (status) {
                422 -> PoolFallbackReason.CONTENT_MODERATION_422
                429 -> PoolFallbackReason.RATE_LIMITED_429
                else -> null
            }
        }

        if (
            lower.contains("new_sensitive") ||
            lower.contains("content_filter") ||
            lower.contains("content moderation") ||
            lower.contains("inappropriate content") ||
            lower.contains("sensitive_content") ||
            lower.contains("moderation_blocked") ||
            (
                containsIsolatedCode("1027", lower) &&
                    (lower.contains("sensitive") || lower.contains("error") || lower.contains("code") || lower.contains("output"))
                )
        ) {
            return PoolFallbackReason.CONTENT_MODERATION_422
        }
        if (
            lower.contains("rate limit") ||
            lower.contains("rate_limit") ||
            lower.contains("too many requests") ||
            lower.contains("resource_exhausted") ||
            lower.contains("quota exceeded")
        ) {
            return PoolFallbackReason.RATE_LIMITED_429
        }
        return null
    }

    fun userFacingErrorMessage(error: Throwable?, fallback: String = "Unknown error"): String {
        if (error == null) return fallback
        val raw = collectErrorMessage(error).ifBlank { error.javaClass.simpleName }
        if (isContentSafetyRejection(error)) {
            return FRIENDLY_CONTENT_SAFETY_MESSAGE
        }
        return raw
    }

    fun collectErrorMessage(error: Throwable): String =
        generateSequence(error) { it.cause }
            .mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .joinToString(" | ")
            .ifBlank { error.javaClass.simpleName }

    private fun typedHttpStatus(error: Throwable): Int? =
        generateSequence(error) { it.cause }.firstNotNullOfOrNull { (it as? HttpException)?.statusCode }

    private fun containsIsolatedCode(code: String, lowercasedText: String): Boolean {
        var searchStart = 0
        while (searchStart < lowercasedText.length) {
            val idx = lowercasedText.indexOf(code, startIndex = searchStart)
            if (idx < 0) return false
            val beforeOk = idx == 0 || !lowercasedText[idx - 1].isDigit()
            val end = idx + code.length
            val afterOk = end >= lowercasedText.length || !lowercasedText[end].isDigit()
            if (beforeOk && afterOk) return true
            searchStart = end
        }
        return false
    }
}
