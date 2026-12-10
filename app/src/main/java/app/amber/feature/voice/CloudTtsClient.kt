package app.amber.feature.voice

import app.amber.common.http.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class CloudTtsAudioChunk(
    val bytes: ByteArray,
    val formatHint: String = "mp3",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CloudTtsAudioChunk) return false
        return formatHint == other.formatHint && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + formatHint.hashCode()
}

sealed class CloudTtsException(message: String) : Exception(message) {
    class MissingApiKey(providerName: String) : CloudTtsException("$providerName 尚未配置 API Key")
    class InvalidUrl(url: String) : CloudTtsException("语音服务地址无效：$url")
    class HttpError(val statusCode: Int, detail: String) : CloudTtsException(
        formatHttpError(statusCode, detail)
    ) {
        companion object {
            internal fun formatHttpError(statusCode: Int, detail: String): String {
                val base = when (statusCode) {
                    401, 403 -> "语音服务凭据无效或权限不足，请检查 API Key"
                    429 -> "语音合成请求过于频繁，请稍后再试"
                    in 500..599 -> "语音合成服务暂时不可用，请稍后重试"
                    else -> "语音合成请求未能完成，请稍后重试"
                }
                return if (detail.isBlank()) base else "$base：$detail"
            }
        }
    }
    class InvalidResponse(detail: String) : CloudTtsException("语音合成返回格式异常：$detail")
    class EmptyAudio : CloudTtsException("语音合成返回了空音频")
}

interface CloudTtsSynthesizer {
    suspend fun synthesize(
        text: String,
        profile: TtsEngineProfile,
        apiKey: String?,
        resolvedBaseUrl: String,
    ): CloudTtsAudioChunk
}

/**
 * OkHttp-based cloud streaming TTS client aligned with iOS CloudTTSProviders:
 * - OpenAI-compatible `/v1/audio/speech` (`gpt-4o-mini-tts` + `instructions` / `tts-1`)
 * - MiniMax Speech T2A v2 (`/v1/t2a_v2`, `speech-2.6-turbo` / `speech-2.8-hd`)
 * - CosyVoice (SiliconFlow OpenAI-compatible `/audio/speech` or DashScope native HTTPS API)
 */
class CloudTtsClient(
    baseClient: OkHttpClient,
    requestTimeoutSeconds: Long = 18L,
) : CloudTtsSynthesizer {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .callTimeout(requestTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(requestTimeoutSeconds, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun synthesize(
        text: String,
        profile: TtsEngineProfile,
        apiKey: String?,
        resolvedBaseUrl: String,
    ): CloudTtsAudioChunk {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) throw CloudTtsException.EmptyAudio()

        val trimmedKey = apiKey?.trim().orEmpty()
        if (trimmedKey.isEmpty()) {
            val label = profile.name.ifBlank { profile.provider.displayName }
            throw CloudTtsException.MissingApiKey(label)
        }

        return when (profile.provider) {
            TtsProviderKind.SYSTEM ->
                throw CloudTtsException.InvalidResponse("系统 TTS 应直接走本机 TextToSpeech")
            TtsProviderKind.COSYVOICE -> {
                val dashScopeUrl = buildDashScopeSpeechEndpoint(resolvedBaseUrl)
                if (dashScopeUrl != null) {
                    synthesizeDashScope(trimmedText, profile, trimmedKey, dashScopeUrl)
                } else {
                    synthesizeOpenAICompatible(trimmedText, profile, trimmedKey, resolvedBaseUrl)
                }
            }
            TtsProviderKind.OPENAI_COMPATIBLE ->
                synthesizeOpenAICompatible(trimmedText, profile, trimmedKey, resolvedBaseUrl)
            TtsProviderKind.MINIMAX ->
                synthesizeMiniMax(trimmedText, profile, trimmedKey, resolvedBaseUrl)
        }
    }

    private suspend fun synthesizeOpenAICompatible(
        text: String,
        profile: TtsEngineProfile,
        apiKey: String,
        baseUrl: String,
    ): CloudTtsAudioChunk {
        val url = buildOpenAISpeechEndpoint(baseUrl)
            ?: throw CloudTtsException.InvalidUrl(baseUrl)
        val model = profile.model.ifBlank { profile.provider.defaultModel }
        val voice = profile.voiceId.ifBlank { profile.provider.defaultVoiceId }
        val instructions = profile.instructions.trim()

        val payload = buildJsonObject {
            put("model", model)
            put("input", text)
            put("voice", voice)
            put("speed", profile.clampedSpeed)
            put("response_format", "mp3")
            if (profile.provider == TtsProviderKind.OPENAI_COMPATIBLE &&
                instructions.isNotEmpty() &&
                model != "tts-1" &&
                model != "tts-1-hd"
            ) {
                put("instructions", instructions)
            }
        }

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", JSON_MEDIA_TYPE)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        httpClient.newCall(request).await().use { response ->
            val bytes = response.body.bytes()
            if (!response.isSuccessful) {
                val msg = extractServerErrorMessage(bytes).replace(apiKey, "••••")
                throw CloudTtsException.HttpError(response.code, msg)
            }
            if (bytes.isEmpty()) throw CloudTtsException.EmptyAudio()
            return CloudTtsAudioChunk(bytes = bytes, formatHint = "mp3")
        }
    }

    private suspend fun synthesizeMiniMax(
        text: String,
        profile: TtsEngineProfile,
        apiKey: String,
        baseUrl: String,
    ): CloudTtsAudioChunk {
        val url = buildMiniMaxEndpoint(baseUrl, profile.groupId)
            ?: throw CloudTtsException.InvalidUrl(baseUrl)
        val model = profile.model.ifBlank { profile.provider.defaultModel }
        val voice = profile.voiceId.ifBlank { profile.provider.defaultVoiceId }
        val emotion = profile.instructions.trim().lowercase()

        val payload = buildJsonObject {
            put("model", model)
            put("text", text)
            put("stream", false)
            put("output_format", "hex")
            putJsonObject("voice_setting") {
                put("voice_id", voice)
                put("speed", profile.clampedSpeed)
                put("vol", 1.0)
                put("pitch", 0)
                if (emotion in MINIMAX_EMOTIONS) {
                    put("emotion", emotion)
                }
            }
            putJsonObject("audio_setting") {
                put("sample_rate", 32000)
                put("bitrate", 128000)
                put("format", "mp3")
                put("channel", 1)
            }
        }

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", JSON_MEDIA_TYPE)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        httpClient.newCall(request).await().use { response ->
            val bytes = response.body.bytes()
            if (!response.isSuccessful) {
                val msg = extractServerErrorMessage(bytes).replace(apiKey, "••••")
                throw CloudTtsException.HttpError(response.code, msg)
            }
            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
            if (contentType.contains("audio/") || contentType.contains("application/octet-stream")) {
                if (bytes.isEmpty()) throw CloudTtsException.EmptyAudio()
                return CloudTtsAudioChunk(bytes = bytes, formatHint = "mp3")
            }
            val decoded = decodeMiniMaxT2AResponse(bytes, apiKey)
            return CloudTtsAudioChunk(bytes = decoded, formatHint = "mp3")
        }
    }

    private suspend fun synthesizeDashScope(
        text: String,
        profile: TtsEngineProfile,
        apiKey: String,
        url: HttpUrl,
    ): CloudTtsAudioChunk {
        val model = if (profile.model.isBlank() || profile.model == TtsProviderKind.COSYVOICE.defaultModel) {
            "cosyvoice-v2"
        } else {
            profile.model
        }
        val voice = if (profile.voiceId.isBlank() || profile.voiceId.startsWith("FunAudioLLM/")) {
            if (model == "cosyvoice-v2") "longxiaochun_v2" else "longanyang"
        } else {
            profile.voiceId
        }
        val payload = buildJsonObject {
            put("model", model)
            putJsonObject("input") {
                put("text", text)
                put("voice", voice)
                put("format", "mp3")
                put("rate", profile.clampedSpeed)
            }
        }
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", JSON_MEDIA_TYPE)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        val audioUrl = httpClient.newCall(request).await().use { response ->
            val bytes = response.body.bytes()
            if (!response.isSuccessful) {
                val msg = extractServerErrorMessage(bytes).replace(apiKey, "••••")
                throw CloudTtsException.HttpError(response.code, msg)
            }
            val root = runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
            val rawUrl = root?.get("output")?.jsonObject
                ?.get("audio")?.jsonObject
                ?.get("url")?.jsonPrimitive?.contentOrNull
            val parsed = rawUrl?.toHttpUrlOrNull()
                ?: throw CloudTtsException.InvalidResponse(
                    extractServerErrorMessage(bytes).replace(apiKey, "••••").ifBlank { "CosyVoice 未返回音频链接" }
                )
            if (parsed.scheme == "http" && parsed.host.endsWith(".aliyuncs.com")) {
                parsed.newBuilder().scheme("https").build()
            } else {
                parsed
            }
        }
        if (!audioUrl.isHttps) {
            throw CloudTtsException.InvalidResponse("CosyVoice 音频链接无效")
        }

        val audioRequest = Request.Builder().url(audioUrl).get().build()
        httpClient.newCall(audioRequest).await().use { response ->
            val audioBytes = response.body.bytes()
            if (!response.isSuccessful) {
                throw CloudTtsException.HttpError(response.code, extractServerErrorMessage(audioBytes))
            }
            if (audioBytes.isEmpty()) throw CloudTtsException.EmptyAudio()
            return CloudTtsAudioChunk(bytes = audioBytes, formatHint = "mp3")
        }
    }

    private fun extractServerErrorMessage(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val text = bytes.decodeToString()
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (obj != null) {
            obj["error"]?.let { err ->
                (err as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull?.let { if (it.isNotBlank()) return it }
            }
            obj["base_resp"]?.let { resp ->
                (resp as? JsonObject)?.get("status_msg")?.jsonPrimitive?.contentOrNull?.let { if (it.isNotBlank()) return it }
            }
            obj["message"]?.jsonPrimitive?.contentOrNull?.let { if (it.isNotBlank()) return it }
        }
        return text.trim().take(200)
    }

    companion object {
        private const val JSON_MEDIA_TYPE = "application/json"
        private val MINIMAX_EMOTIONS = setOf("happy", "sad", "angry", "fearful", "disgusted", "surprised", "neutral")
        private val V1_DEFAULT_HOSTS = setOf(
            "api.openai.com",
            "api.minimax.io",
            "api.minimaxi.com",
            "api.siliconflow.cn",
        )

        fun buildOpenAISpeechEndpoint(baseUrl: String): HttpUrl? =
            httpEndpoint(baseUrl, "/audio/speech")

        fun buildMiniMaxEndpoint(baseUrl: String, groupId: String?): HttpUrl? {
            val base = httpEndpoint(baseUrl, "/t2a_v2") ?: return null
            val cleanGroup = groupId?.trim().orEmpty()
            if (cleanGroup.isEmpty() || base.queryParameter("GroupId") != null) return base
            return base.newBuilder().addQueryParameter("GroupId", cleanGroup).build()
        }

        fun buildDashScopeSpeechEndpoint(baseUrl: String): HttpUrl? {
            val base = httpEndpoint(baseUrl, "") ?: return null
            if (!base.isHttps) return null
            val host = base.host.lowercase()
            if (host != "dashscope.aliyuncs.com" && !host.endsWith(".cn-beijing.maas.aliyuncs.com")) {
                return null
            }
            return base.newBuilder()
                .encodedPath("/api/v1/services/audio/tts/SpeechSynthesizer")
                .query(null)
                .build()
        }

        fun isValidBaseUrl(provider: TtsProviderKind, baseUrl: String): Boolean {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) return false
            return when (provider) {
                TtsProviderKind.SYSTEM -> true
                TtsProviderKind.OPENAI_COMPATIBLE -> buildOpenAISpeechEndpoint(trimmed) != null
                TtsProviderKind.MINIMAX -> buildMiniMaxEndpoint(trimmed, null) != null
                TtsProviderKind.COSYVOICE -> {
                    val endpoint = httpEndpoint(trimmed, "") ?: return false
                    val host = endpoint.host.lowercase()
                    if (host == "dashscope.aliyuncs.com" || host.endsWith(".cn-beijing.maas.aliyuncs.com")) {
                        buildDashScopeSpeechEndpoint(trimmed) != null
                    } else {
                        buildOpenAISpeechEndpoint(trimmed) != null
                    }
                }
            }
        }

        fun httpEndpoint(baseUrl: String, suffix: String): HttpUrl? {
            val trimmed = baseUrl.trim()
            val parsed = trimmed.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "https" && parsed.scheme != "http") return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null) return null
            var path = parsed.encodedPath.trimEnd('/')
            if (suffix.isNotEmpty() && !path.endsWith(suffix)) {
                if (path.isEmpty() && parsed.host.lowercase() in V1_DEFAULT_HOSTS) {
                    path = "/v1"
                }
                path += suffix
            }
            return parsed.newBuilder()
                .encodedPath(if (path.isEmpty()) "/" else path)
                .build()
        }

        fun decodeMiniMaxT2AResponse(data: ByteArray, apiKey: String? = null): ByteArray {
            val root = runCatching { Json.parseToJsonElement(data.decodeToString()).jsonObject }.getOrNull()
                ?: throw CloudTtsException.InvalidResponse("无法解析 MiniMax 响应 JSON")
            val baseResp = root["base_resp"] as? JsonObject
            val statusCode = baseResp?.get("status_code")?.jsonPrimitive?.intOrNull
            if (statusCode != null && statusCode != 0) {
                val rawMsg = baseResp["status_msg"]?.jsonPrimitive?.contentOrNull ?: "MiniMax 返回错误码 $statusCode"
                val safeMsg = if (apiKey != null) rawMsg.replace(apiKey, "••••") else rawMsg
                throw CloudTtsException.HttpError(statusCode, safeMsg)
            }
            val hexAudio = (root["data"] as? JsonObject)?.get("audio")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (hexAudio.isEmpty()) throw CloudTtsException.EmptyAudio()
            return decodeHexString(hexAudio)
                ?: throw CloudTtsException.InvalidResponse("MiniMax 音频 hex 解码失败")
        }

        fun decodeHexString(hex: String): ByteArray? {
            val cleaned = hex.trim()
            if (cleaned.length < 2 || cleaned.length % 2 != 0) return null
            val out = ByteArray(cleaned.length / 2)
            for (i in out.indices) {
                val hi = cleaned[i * 2].digitToIntOrNull(16) ?: return null
                val lo = cleaned[i * 2 + 1].digitToIntOrNull(16) ?: return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
