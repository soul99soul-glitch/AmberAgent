package app.amber.feature.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Pure-Kotlin wire protocol, custom vocabulary sanitizer, and error classifier for
 * `gemini-transcribe-live-1` over Gemini Live API (`v1beta` `BidiGenerateContent`).
 *
 * Strictly enforces the frozen cross-platform contract:
 * - Model: `models/gemini-transcribe-live-1`
 * - `generationConfig.responseModalities`: `["TEXT"]`
 * - `inputAudioTranscription.languageCodes`: `[]`
 * - Default `VERBATIM` mode (omits `mode`; never emits `SMART`, `wordTimestamp`, `diarization`, `sourceText`)
 * - Hybrid VAD: `realtimeInputConfig.automaticActivityDetection.disabled = false` + `realtimeInput.audioStreamEnd = true`
 * - Never emits deprecated `realtimeInput.media` / `mediaChunks`
 */
internal object GeminiTranscribeProtocol {
    const val MODEL_ID = "gemini-transcribe-live-1"
    const val MODEL_RESOURCE = "models/$MODEL_ID"
    const val INPUT_AUDIO_MIME_TYPE = GeminiLiveProtocol.INPUT_AUDIO_MIME_TYPE
    const val INPUT_SAMPLE_RATE_HZ = GeminiLiveProtocol.INPUT_SAMPLE_RATE_HZ
    const val CHUNK_DURATION_MS = 80
    const val CHUNK_BYTES = 2_560 // 80 ms @ 16 kHz, 16-bit signed LE mono
    const val PRE_ROLL_HANDSHAKE_MAX_BYTES = 48_000 // 1.5 s @ 16 kHz PCM16 mono
    const val BARGE_IN_PRE_ROLL_BYTES = 9_600 // 300 ms @ 16 kHz PCM16 mono
    const val SETUP_TIMEOUT_MS = 10_000L
    const val SERVER_FINAL_MERGE_WINDOW_MS = 250L
    const val SERVER_FINAL_FALLBACK_TIMEOUT_MS = 600L
    const val SESSION_ROLLOVER_MS = (9 * 60 + 20) * 1_000L // 9m20s (< 10m server cap)
    const val MAX_PROTOCOL_VOCABULARY = 1_000
    const val DEFAULT_CLIENT_VOCABULARY_LIMIT = 100

    val RECONNECT_BACKOFF_MS: List<Long> = listOf(1_000L, 2_500L, 5_000L)

    const val NOTICE_MISSING_API_KEY = "未配置 Gemini API Key，已改用系统语音识别"
    const val NOTICE_AUTH_INVALID = "Gemini 语音识别密钥无效，已临时切回系统识别"
    const val NOTICE_UNSUPPORTED_ENDPOINT = "当前接口暂不支持 Gemini 语音识别，已切回系统识别"
    const val NOTICE_RATE_LIMITED = "Gemini 语音识别繁忙，已临时切回系统识别"
    const val NOTICE_NETWORK_UNSTABLE = "网络不稳定，已临时切回系统识别"
    const val NOTICE_CAPTURE_FAILED = "Gemini 语音录音中断，已切回系统识别"
    const val NOTICE_ASR_UNAVAILABLE = "语音识别暂不可用，请检查网络或系统语音权限"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val strippableVersionSegments = setOf("models", "v1beta", "v1", "v1alpha")
    private val versionedBidiMethod = Regex("""google\.ai\.generativelanguage\.(v1alpha|v1)\.GenerativeService\.BidiGenerateContent""")

    /**
     * Resolves the `v1beta` `BidiGenerateContent` WebSocket URL by stripping trailing
     * `/v1beta`, `/v1`, `/v1alpha`, `/models` segments and delegating to [GeminiLiveEndpointResolver].
     */
    fun buildWebSocketUrl(baseUrl: String, apiKey: String): String {
        val raw = baseUrl.trim().ifEmpty { GeminiLiveCredentialResolver.DEFAULT_BASE_URL }
        val normalized = normalizeBaseUrlForV1Beta(raw)
        return GeminiLiveEndpointResolver.buildWebSocketUrl(normalized, apiKey)
    }

    private fun normalizeBaseUrlForV1Beta(raw: String): String {
        val isWs = raw.startsWith("ws://", ignoreCase = true)
        val isWss = raw.startsWith("wss://", ignoreCase = true)
        val httpUrl = when {
            isWss -> "https://" + raw.substring(6)
            isWs -> "http://" + raw.substring(5)
            "://" !in raw -> "https://$raw"
            else -> raw
        }
        val parsed = httpUrl.toHttpUrlOrNull() ?: return raw
        val segments = parsed.encodedPathSegments.dropLastWhile(String::isEmpty)
        val lastSegment = segments.lastOrNull().orEmpty()
        val normalizedSegments = when {
            versionedBidiMethod.matches(lastSegment) ->
                segments.dropLast(1) + "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
            lastSegment.endsWith(".BidiGenerateContent", ignoreCase = true) -> return raw
            else -> segments.dropLastWhile { it.lowercase(Locale.ROOT) in strippableVersionSegments }
        }
        val path = normalizedSegments.joinToString("/", prefix = "/")
        val rebuilt = parsed.newBuilder()
            .fragment(null)
            .encodedPath(path)
            .build()
            .toString()
        return when {
            isWss -> "wss://" + rebuilt.substring(8)
            isWs -> "ws://" + rebuilt.substring(7)
            else -> rebuilt
        }
    }

    fun buildSetupFrame(
        customVocabulary: List<String> = emptyList(),
        resumptionHandle: String? = null,
    ): String {
        val sanitizedVocab = CustomVocabularyBuilder.sanitize(
            terms = customVocabulary,
            maxEntries = MAX_PROTOCOL_VOCABULARY,
        )
        return buildJsonObject {
            put("setup", buildJsonObject {
                put("model", MODEL_RESOURCE)
                put("generationConfig", buildJsonObject {
                    put("responseModalities", buildJsonArray { add(JsonPrimitive("TEXT")) })
                })
                put("inputAudioTranscription", buildJsonObject {
                    put("languageCodes", buildJsonArray {})
                    if (sanitizedVocab.isNotEmpty()) {
                        put("customVocabulary", buildJsonArray {
                            for (term in sanitizedVocab) {
                                add(JsonPrimitive(term))
                            }
                        })
                    }
                })
                put("realtimeInputConfig", buildJsonObject {
                    put("automaticActivityDetection", buildJsonObject {
                        put("disabled", false)
                    })
                })
                put("sessionResumption", buildJsonObject {
                    val handle = resumptionHandle?.trim().orEmpty()
                    if (handle.isNotEmpty()) {
                        put("handle", handle)
                    }
                })
            })
        }.toString()
    }

    fun buildRealtimeAudioFrame(pcm16LeBytes: ByteArray): String =
        GeminiLiveProtocol.buildRealtimeAudioFrame(pcm16LeBytes)

    fun buildAudioStreamEndFrame(): String =
        GeminiLiveProtocol.buildAudioStreamEndFrame()

    fun parseServerMessage(rawJson: String): GeminiTranscribeServerMessage? =
        runCatching { parseServerMessage(json.parseToJsonElement(rawJson).jsonObject) }.getOrNull()

    private fun parseServerMessage(obj: JsonObject): GeminiTranscribeServerMessage {
        val setupComplete = (obj["setupComplete"] ?: obj["setup_complete"]) is JsonObject

        val goAwayObj = (obj["goAway"] ?: obj["go_away"]) as? JsonObject
        val goAwayTimeLeft = goAwayObj?.get("timeLeft")?.jsonPrimitive?.contentOrNull
            ?: goAwayObj?.get("time_left")?.jsonPrimitive?.contentOrNull

        val resumptionObj = (obj["sessionResumptionUpdate"] ?: obj["session_resumption_update"]) as? JsonObject
        val resumptionUpdate = resumptionObj?.let { res ->
            GeminiLiveResumptionUpdate(
                newHandle = res["newHandle"]?.jsonPrimitive?.contentOrNull
                    ?: res["new_handle"]?.jsonPrimitive?.contentOrNull,
                resumable = res["resumable"]?.jsonPrimitive?.booleanOrNull ?: true,
            )
        }

        val serverContentObj = (obj["serverContent"] ?: obj["server_content"]) as? JsonObject
        val serverContent = serverContentObj?.let(::parseServerContent)

        val errorObj = obj["error"] as? JsonObject
        val errorCode = errorObj?.get("code")?.jsonPrimitive?.contentOrNull
        val errorStatus = errorObj?.get("status")?.jsonPrimitive?.contentOrNull
        val errorMessage = errorObj?.get("message")?.jsonPrimitive?.contentOrNull

        return GeminiTranscribeServerMessage(
            setupComplete = setupComplete,
            serverContent = serverContent,
            resumptionUpdate = resumptionUpdate,
            goAwayReceived = goAwayObj != null,
            goAwayTimeLeft = goAwayTimeLeft,
            errorCode = errorCode,
            errorStatus = errorStatus,
            errorMessage = errorMessage,
        )
    }

    private fun parseServerContent(obj: JsonObject): GeminiTranscribeServerContent {
        val interimObj = (obj["interimInputTranscription"] ?: obj["interim_input_transcription"]) as? JsonObject
        val interimText = interimObj?.let { it["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }

        val finalObj = (obj["inputTranscription"] ?: obj["input_transcription"]) as? JsonObject
        val finalText = finalObj?.let { it["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
        val languageCode = finalObj?.let {
            it["languageCode"]?.jsonPrimitive?.contentOrNull
                ?: it["language_code"]?.jsonPrimitive?.contentOrNull
        }

        val turnComplete = (obj["turnComplete"] ?: obj["turn_complete"])?.jsonPrimitive?.booleanOrNull == true
        val generationComplete = (obj["generationComplete"] ?: obj["generation_complete"])?.jsonPrimitive?.booleanOrNull == true

        return GeminiTranscribeServerContent(
            interimInputTranscription = interimText,
            inputTranscription = finalText,
            languageCode = languageCode,
            turnComplete = turnComplete,
            generationComplete = generationComplete,
        )
    }

    fun joinTranscriptParts(accumulatedFinal: String, segment: String): String {
        val left = accumulatedFinal.trim()
        val right = segment.trim()
        if (left.isEmpty()) return right
        if (right.isEmpty()) return left
        val needsSpace = left.last().isAsciiWordChar() && right.first().isAsciiWordChar()
        return if (needsSpace) "$left $right" else "$left$right"
    }

    private fun Char.isAsciiWordChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    fun classifyError(
        httpStatusCode: Int? = null,
        wsCloseCode: Int? = null,
        errorCode: String? = null,
        errorStatus: String? = null,
        errorMessage: String? = null,
    ): GeminiTranscribeErrorClassification {
        val codeInt = httpStatusCode ?: errorCode?.trim()?.toIntOrNull()
        val statusUpper = errorStatus?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val messageUpper = errorMessage?.trim()?.uppercase(Locale.ROOT).orEmpty()

        val isAuthFailure = codeInt == 401 || codeInt == 403 ||
            wsCloseCode == 1008 || wsCloseCode == 4401 || wsCloseCode == 4403 ||
            statusUpper == "UNAUTHENTICATED" || statusUpper == "PERMISSION_DENIED" ||
            "API KEY NOT VALID" in messageUpper || "UNAUTHENTICATED" in messageUpper ||
            "PERMISSION_DENIED" in messageUpper
        if (isAuthFailure) {
            return GeminiTranscribeErrorClassification(
                disposition = GeminiTranscribeErrorDisposition.FALLBACK_IMMEDIATELY,
                userNotice = NOTICE_AUTH_INVALID,
            )
        }

        val isUnsupported = codeInt == 404 || codeInt == 400 ||
            statusUpper == "INVALID_ARGUMENT" || statusUpper == "NOT_FOUND" ||
            "INVALID_ARGUMENT" in messageUpper || "NOT_FOUND" in messageUpper
        if (isUnsupported) {
            return GeminiTranscribeErrorClassification(
                disposition = GeminiTranscribeErrorDisposition.FALLBACK_IMMEDIATELY,
                userNotice = NOTICE_UNSUPPORTED_ENDPOINT,
            )
        }

        val isRateLimited = codeInt == 429 ||
            statusUpper == "RESOURCE_EXHAUSTED" ||
            "RESOURCE_EXHAUSTED" in messageUpper || "RATE LIMIT" in messageUpper
        if (isRateLimited) {
            return GeminiTranscribeErrorClassification(
                disposition = GeminiTranscribeErrorDisposition.RETRY_ONCE_THEN_FALLBACK,
                userNotice = NOTICE_RATE_LIMITED,
            )
        }

        return GeminiTranscribeErrorClassification(
            disposition = GeminiTranscribeErrorDisposition.RECONNECT_WITH_BACKOFF,
            userNotice = NOTICE_NETWORK_UNSTABLE,
        )
    }

    fun redactSecrets(text: String, apiKey: String?): String {
        var sanitized = text.replace(Regex("""([?&]key=)[^&\s]+""", RegexOption.IGNORE_CASE), "$1[redacted]")
        if (!apiKey.isNullOrBlank()) {
            sanitized = sanitized.replace(apiKey, "[redacted]")
        }
        return sanitized
    }
}

internal data class GeminiTranscribeServerContent(
    val interimInputTranscription: String? = null,
    val inputTranscription: String? = null,
    val languageCode: String? = null,
    val turnComplete: Boolean = false,
    val generationComplete: Boolean = false,
)

internal data class GeminiTranscribeServerMessage(
    val setupComplete: Boolean = false,
    val serverContent: GeminiTranscribeServerContent? = null,
    val resumptionUpdate: GeminiLiveResumptionUpdate? = null,
    val goAwayReceived: Boolean = false,
    val goAwayTimeLeft: String? = null,
    val errorCode: String? = null,
    val errorStatus: String? = null,
    val errorMessage: String? = null,
)

internal enum class GeminiTranscribeErrorDisposition {
    FALLBACK_IMMEDIATELY,
    RETRY_ONCE_THEN_FALLBACK,
    RECONNECT_WITH_BACKOFF,
}

internal data class GeminiTranscribeErrorClassification(
    val disposition: GeminiTranscribeErrorDisposition,
    val userNotice: String,
)

/**
 * Builds and sanitizes the minimal safe `customVocabulary` biasing list for
 * `gemini-transcribe-live-1` per Section 3 of the frozen contract.
 */
internal object CustomVocabularyBuilder {
    private val whitespaceRegex = Regex("""\s+""")
    private val eightOrMoreDigitsRegex = Regex("""\d{8,}""")
    private val caseInsensitiveSecretMarkers = listOf("sk-", "ghp_", "gho_", "xox", "bearer ")
    private val caseSensitiveSecretMarkers = listOf("AIza", "eyJ")
    private val forbiddenChars = setOf('{', '}', '[', ']', '/', '\\', '=', '@')

    fun build(
        agentDisplayName: String? = null,
        agentAliases: List<String> = emptyList(),
        userNickname: String? = null,
        extraTerms: List<String> = emptyList(),
        maxEntries: Int = GeminiTranscribeProtocol.DEFAULT_CLIENT_VOCABULARY_LIMIT,
    ): List<String> {
        val raw = buildList {
            add("Amber")
            agentDisplayName?.let { add(it) }
            addAll(agentAliases)
            userNickname?.let { add(it) }
            addAll(extraTerms)
        }
        return sanitize(raw, maxEntries = maxEntries)
    }

    fun sanitize(
        terms: List<String>,
        maxEntries: Int = GeminiTranscribeProtocol.DEFAULT_CLIENT_VOCABULARY_LIMIT,
    ): List<String> {
        val cap = maxEntries.coerceIn(0, GeminiTranscribeProtocol.MAX_PROTOCOL_VOCABULARY)
        if (cap == 0 || terms.isEmpty()) return emptyList()

        val seen = HashSet<String>()
        val result = ArrayList<String>(minOf(terms.size, cap))
        for (raw in terms) {
            if (result.size >= cap) break
            if ('\n' in raw || '\r' in raw) continue
            val normalized = raw.trim().replace(whitespaceRegex, " ")
            if (normalized.length < 2 || normalized.length > 40) continue
            if (isBlacklisted(normalized)) continue
            val dedupeKey = normalized.lowercase(Locale.ROOT)
            if (seen.add(dedupeKey)) {
                result.add(normalized)
            }
        }
        return result
    }

    private fun isBlacklisted(term: String): Boolean {
        if (term.any { it in forbiddenChars }) return true
        if ("://" in term) return true
        if (eightOrMoreDigitsRegex.containsMatchIn(term)) return true
        if (caseSensitiveSecretMarkers.any { it in term }) return true
        val lowered = term.lowercase(Locale.ROOT)
        if ("http://" in lowered || "https://" in lowered) return true
        if (caseInsensitiveSecretMarkers.any { it in lowered }) return true
        return false
    }
}
