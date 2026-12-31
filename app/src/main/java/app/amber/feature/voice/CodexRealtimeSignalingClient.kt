package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexOAuthClient
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.voiceCallTranscriptCallId
import app.amber.ai.ui.isVirtualScreenHandoffTrigger
import app.amber.ai.ui.isVoiceCallSummary
import app.amber.ai.ui.isVoiceDelegationTrigger
import app.amber.ai.ui.UIMessagePart
import app.amber.common.http.await
import app.amber.core.ai.stripAssistantBubbleSplitMarkers
import app.amber.core.memory.model.MemoryRecord
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.MemoryProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.BreakIterator
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object CodexRealtimeConstants {
    const val DEFAULT_CODEX_BASE_URL = "https://chatgpt.com/backend-api/codex"
    const val DEFAULT_MODEL = "gpt-live-1.2-codex"
    const val LEGACY_MODEL = "gpt-live-1.1-codex"
    val MODEL_FALLBACK_CHAIN = listOf(DEFAULT_MODEL, "gpt-live-1.2", LEGACY_MODEL)
    const val ALPHA_HEADER_NAME = "OpenAI-Alpha"
    const val ALPHA_HEADER_VALUE = "quicksilver=v2"
    const val ORIGINATOR_VALUE = "codex_cli_rs"
    const val SIDEBAND_BASE_URL = "wss://api.openai.com/v1/live"
    val SIDEBAND_404_RETRY_DELAYS_MS: List<Long> = listOf(100L, 300L, 800L)
    const val MAX_CONTEXT_CHUNK_BYTES = 500
    const val CREATE_CALL_TIMEOUT_SECONDS = 20L
}

sealed class CodexRealtimeException(message: String) : Exception(message) {
    open val shouldRetryDirectWebRtc: Boolean get() = false

    class NotSignedIn : CodexRealtimeException(
        "尚未登录 ChatGPT 语音通道（Codex），请在「设置 → 语音与朗读」中登录，或切回全能模式。"
    )

    class MissingAccountId : CodexRealtimeException(
        "ChatGPT 语音通道缺少账号标识（ChatGPT-Account-Id），请在「设置 → 语音与朗读」中重新登录。"
    )

    class InvalidUrl(detail: String) : CodexRealtimeException("实时语音地址无效：$detail")

    class InvalidLocationHeader : CodexRealtimeException(
        "实时语音建连响应缺少有效的通话标识（Location），请稍后重试。"
    )

    class InvalidAnswerSdp : CodexRealtimeException(
        "实时语音建连未返回有效的媒体协商内容（SDP），请稍后重试。"
    )

    class HttpFailure(val statusCode: Int, val detail: String) : CodexRealtimeException(
        when {
            statusCode == 401 || statusCode == 403 ->
                "ChatGPT / Codex 登录已失效或当前账号暂不支持极速语音（HTTP $statusCode），请重新登录或切回全能模式。"
            detail.isBlank() -> "实时语音建连失败（HTTP $statusCode）。"
            else -> "实时语音建连失败（HTTP $statusCode）：$detail"
        }
    )

    class SidebandConnectFailed(val statusCode: Int?, val detail: String) : CodexRealtimeException(
        when {
            statusCode != null && detail.isNotBlank() -> "实时语音控制通道连接失败（HTTP $statusCode）：$detail"
            statusCode != null -> "实时语音控制通道连接失败（HTTP $statusCode）。"
            detail.isNotBlank() -> "实时语音控制通道连接失败：$detail"
            else -> "实时语音控制通道连接失败，请检查网络后重试。"
        }
    )

    class SidebandNotConnected : CodexRealtimeException("实时语音控制通道尚未连接。")

    class Disconnected(
        reason: String,
        val recoverable: Boolean,
        val httpStatusCode: Int? = null,
    ) : CodexRealtimeException(reason)

    class WebRtcFailure(reason: String) : CodexRealtimeException("实时语音网络通道建立失败：$reason") {
        override val shouldRetryDirectWebRtc: Boolean get() = true
    }

    class ServerError(val code: String?, detail: String) : CodexRealtimeException(
        detail.ifBlank { "实时语音服务端返回错误。" }
    )
}

data class CodexRealtimeCredentials(
    val accessToken: String,
    val accountId: String,
    val slotKey: String,
)

data class CodexRealtimeInitialItem(
    val role: Role,
    val text: String,
) {
    enum class Role(val wireValue: String, val contentType: String) {
        USER("user", "input_text"),
        ASSISTANT("assistant", "output_text"),
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("type", "message")
        put("role", role.wireValue)
        put(
            "content",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", role.contentType)
                        put("text", text)
                    }
                )
            },
        )
    }
}

data class CodexRealtimeCallCreationResult(
    val callId: String,
    val answerSdp: String,
    val sessionId: String,
    val credentials: CodexRealtimeCredentials,
    val model: String = CodexRealtimeConstants.DEFAULT_MODEL,
)

enum class CodexRealtimeContextAppendChannel(val wireValue: String) {
    SPEAKABLE("speakable"),
    COMMENTARY("commentary"),
}

sealed class CodexRealtimeServerEvent {
    enum class TurnRole { USER, ASSISTANT, UNKNOWN }

    data class SessionStarted(val sessionId: String?) : CodexRealtimeServerEvent()
    data class SessionUpdated(val sessionId: String?) : CodexRealtimeServerEvent()
    data class InputTranscriptAdded(val itemId: String?, val text: String) : CodexRealtimeServerEvent()
    data class OutputTranscriptAdded(val itemId: String?, val text: String) : CodexRealtimeServerEvent()
    data class TurnDone(val role: TurnRole, val transcript: String, val itemId: String?) : CodexRealtimeServerEvent()
    data object ResponseDone : CodexRealtimeServerEvent()
    data class DelegationCreated(val itemId: String, val target: String, val prompt: String) : CodexRealtimeServerEvent()
    data class Error(val code: String?, val message: String) : CodexRealtimeServerEvent()
    data class Unknown(val type: String) : CodexRealtimeServerEvent()
}

/**
 * Splits text into UTF-8 byte-bounded chunks strictly along extended grapheme cluster boundaries
 * so multi-byte CJK characters, surrogate pairs, and emoji sequences are never split mid-character.
 */
object CodexRealtimeTextChunker {
    fun chunkUtf8(
        text: String,
        maxBytes: Int = CodexRealtimeConstants.MAX_CONTEXT_CHUNK_BYTES,
    ): List<String> {
        if (text.isEmpty()) return emptyList()
        val limit = maxBytes.coerceAtLeast(1)
        if (text.toByteArray(Charsets.UTF_8).size <= limit) return listOf(text)

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        var currentBytes = 0

        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val grapheme = text.substring(start, end)
            val graphemeBytes = grapheme.toByteArray(Charsets.UTF_8).size
            if (currentBytes > 0 && currentBytes + graphemeBytes > limit) {
                chunks.add(current.toString())
                current.clear()
                current.append(grapheme)
                currentBytes = graphemeBytes
            } else {
                current.append(grapheme)
                currentBytes += graphemeBytes
            }
            start = end
            end = iterator.next()
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString())
        }
        return chunks
    }
}

object CodexRealtimeWireProtocol {
    private val json = Json { ignoreUnknownKeys = true }
    private val canonicalUuidRegex = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    )
    private val rtcCallIdRegex = Regex("^rtc_[A-Za-z0-9_-]+$")

    /**
     * Step 1 URL: appends `/realtime/calls` and sets `?intent=quicksilver&architecture=avas`
     * when targeting `/backend-api`.
     */
    fun makeCreateCallUrl(baseUrl: String = CodexRealtimeConstants.DEFAULT_CODEX_BASE_URL): String {
        val parsed = baseUrl.trim().toHttpUrlOrNull()
            ?: throw CodexRealtimeException.InvalidUrl(baseUrl)
        val trimmedPath = parsed.encodedPath.trim('/')
        val fullPath = if (trimmedPath.isEmpty()) "/realtime/calls" else "/$trimmedPath/realtime/calls"
        val builder = parsed.newBuilder().encodedPath(fullPath)
        if (fullPath.contains("/backend-api")) {
            builder.removeAllQueryParameters("intent")
            builder.removeAllQueryParameters("architecture")
            builder.addQueryParameter("intent", "quicksilver")
            builder.addQueryParameter("architecture", "avas")
        }
        return builder.build().toString()
    }

    /**
     * Builds Step 1 HTTP POST JSON request with exact auth headers and session payload.
     * Omit `session.audio` when no voice is specified and `initial_items` when empty.
     */
    fun makeCreateCallRequest(
        baseUrl: String = CodexRealtimeConstants.DEFAULT_CODEX_BASE_URL,
        offerSdp: String,
        instructions: String,
        initialItems: List<CodexRealtimeInitialItem> = emptyList(),
        credentials: CodexRealtimeCredentials,
        sessionId: String,
        model: String = CodexRealtimeConstants.DEFAULT_MODEL,
        voice: CodexRealtimeVoice? = null,
    ): Request {
        val url = makeCreateCallUrl(baseUrl)
        val body = buildCreateCallBodyJson(
            offerSdp = offerSdp,
            instructions = instructions,
            initialItems = initialItems,
            model = model,
            voice = voice,
        )
        return Request.Builder()
            .url(url)
            .applyRealtimeAuthHeaders(credentials, sessionId)
            .header("Content-Type", "application/json")
            .header("Accept", "application/sdp, text/plain, */*")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
    }

    fun buildCreateCallBodyJson(
        offerSdp: String,
        instructions: String,
        initialItems: List<CodexRealtimeInitialItem> = emptyList(),
        model: String = CodexRealtimeConstants.DEFAULT_MODEL,
        voice: CodexRealtimeVoice? = null,
    ): String {
        val root = buildJsonObject {
            put("sdp", offerSdp)
            putJsonObject("session") {
                put("model", model)
                if (voice != null) {
                    putJsonObject("audio") {
                        putJsonObject("output") { put("voice", voice.wireId) }
                    }
                }
                put("instructions", instructions)
                putJsonObject("delegation") {
                    put("type", "client")
                    put("ack_filler", true)
                }
                if (initialItems.isNotEmpty()) {
                    put(
                        "initial_items",
                        buildJsonArray {
                            initialItems.forEach { add(it.toJsonObject()) }
                        },
                    )
                }
            }
        }
        return root.toString()
    }

    /**
     * Decodes and normalizes an Answer SDP from `POST realtime/calls`.
     * Accepts raw SDP, JSON objects (`{"sdp": ...}`, `{"answer":{"sdp": ...}}`, `{"data":{"sdp": ...}}`),
     * or JSON-encoded string literals (`"v=0\\r\\n..."`).
     * Enforces RFC 4566 CRLF line endings with trailing `\r\n` and strict `v=0\r\n` prefix.
     */
    fun decodeAnswerSdp(rawBytes: ByteArray): String {
        if (rawBytes.isEmpty()) throw CodexRealtimeException.InvalidAnswerSdp()
        var raw = rawBytes.decodeToString()
        if (raw.startsWith('\uFEFF')) raw = raw.substring(1)
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw CodexRealtimeException.InvalidAnswerSdp()

        val extracted = when {
            trimmed.startsWith("{") -> {
                val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
                    ?: throw CodexRealtimeException.InvalidAnswerSdp()
                (obj["sdp"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: ((obj["answer"] as? JsonObject)?.get("sdp") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: ((obj["data"] as? JsonObject)?.get("sdp") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw CodexRealtimeException.InvalidAnswerSdp()
            }
            trimmed.startsWith("\"") -> {
                val primitive = runCatching { json.parseToJsonElement(trimmed) as? JsonPrimitive }.getOrNull()
                if (primitive != null && primitive.isString) {
                    primitive.content
                } else {
                    throw CodexRealtimeException.InvalidAnswerSdp()
                }
            }
            else -> raw
        }

        var candidate = extracted
        if (candidate.startsWith('\uFEFF')) candidate = candidate.substring(1)
        val unified = candidate.replace("\r\n", "\n").replace("\r", "\n")
        val lines = unified.split('\n').toMutableList()
        while (lines.isNotEmpty() && lines.first().trim().isEmpty()) {
            lines.removeAt(0)
        }
        while (lines.isNotEmpty() && lines.last().trim().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }
        if (lines.isEmpty()) throw CodexRealtimeException.InvalidAnswerSdp()

        val normalized = lines.joinToString("\r\n") + "\r\n"
        if (!normalized.startsWith("v=0\r\n")) {
            throw CodexRealtimeException.InvalidAnswerSdp()
        }
        return normalized
    }

    /**
     * Extracts and validates `call_id` from the `Location` response header.
     * Matches the last segment that is either `rtc_*` or a canonical 36-char UUID,
     * rejecting any `.`, `..`, backslash, or percent-encoded path traversal.
     */
    fun extractCallId(rawLocation: String?): String {
        val trimmed = rawLocation?.trim().orEmpty()
        if (trimmed.isEmpty()) throw CodexRealtimeException.InvalidLocationHeader()

        val pathPortion = if (trimmed.contains("://")) {
            val afterScheme = trimmed.substringAfter("://")
            val slashIdx = afterScheme.indexOf('/')
            if (slashIdx < 0) throw CodexRealtimeException.InvalidLocationHeader()
            afterScheme.substring(slashIdx).substringBefore('?').substringBefore('#')
        } else {
            trimmed.substringBefore('?').substringBefore('#')
        }

        val lowered = pathPortion.lowercase(Locale.ROOT)
        if (pathPortion.contains('\\') ||
            lowered.contains("%2e") ||
            lowered.contains("%2f") ||
            lowered.contains("%5c")
        ) {
            throw CodexRealtimeException.InvalidLocationHeader()
        }

        val rawSegments = pathPortion.split('/').filter { it.isNotEmpty() }
        if (rawSegments.isEmpty()) throw CodexRealtimeException.InvalidLocationHeader()

        val decodedSegments = ArrayList<String>(rawSegments.size)
        for (rawSeg in rawSegments) {
            if (rawSeg == "." || rawSeg == "..") {
                throw CodexRealtimeException.InvalidLocationHeader()
            }
            val decoded = runCatching { URLDecoder.decode(rawSeg, "UTF-8") }.getOrNull()
                ?: throw CodexRealtimeException.InvalidLocationHeader()
            if (decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\')) {
                throw CodexRealtimeException.InvalidLocationHeader()
            }
            decodedSegments.add(decoded)
        }

        return decodedSegments.lastOrNull { isValidCallId(it) }
            ?: throw CodexRealtimeException.InvalidLocationHeader()
    }

    fun isValidCallId(candidate: String): Boolean {
        if (candidate.isEmpty() || candidate == "." || candidate == "..") return false
        return rtcCallIdRegex.matches(candidate) || canonicalUuidRegex.matches(candidate)
    }

    fun makeSidebandUrl(callId: String): String {
        val trimmed = callId.trim()
        if (!isValidCallId(trimmed)) {
            throw CodexRealtimeException.InvalidUrl("无效的 call_id")
        }
        val encoded = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")
        return "${CodexRealtimeConstants.SIDEBAND_BASE_URL}/$encoded"
    }

    fun makeSidebandRequest(
        callId: String,
        credentials: CodexRealtimeCredentials,
        sessionId: String,
    ): Request = Request.Builder()
        .url(makeSidebandUrl(callId))
        .applyRealtimeAuthHeaders(credentials, sessionId)
        .build()

    fun Request.Builder.applyRealtimeAuthHeaders(
        credentials: CodexRealtimeCredentials,
        sessionId: String,
    ): Request.Builder {
        val token = credentials.accessToken.trim()
        val accountId = credentials.accountId.trim()
        if (token.isEmpty()) throw CodexRealtimeException.NotSignedIn()
        if (accountId.isEmpty()) throw CodexRealtimeException.MissingAccountId()

        return this
            .header("Authorization", "Bearer $token")
            .header("ChatGPT-Account-Id", accountId)
            .header(CodexRealtimeConstants.ALPHA_HEADER_NAME, CodexRealtimeConstants.ALPHA_HEADER_VALUE)
            .header("originator", CodexRealtimeConstants.ORIGINATOR_VALUE)
            .header("x-session-id", sessionId)
            .header("session-id", sessionId)
    }

    // ---- Frameless Bidi Server Event Parsing (7 Event Types) ----

    fun parseServerEvent(text: String): CodexRealtimeServerEvent? {
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null

        return when (type) {
            "session.started" -> {
                val sid = (obj["session"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: obj["session_id"]?.jsonPrimitive?.contentOrNull
                CodexRealtimeServerEvent.SessionStarted(sid)
            }
            "session.updated" -> {
                val sid = (obj["session"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: obj["session_id"]?.jsonPrimitive?.contentOrNull
                CodexRealtimeServerEvent.SessionUpdated(sid)
            }
            "input_transcript.added" -> {
                val item = obj["item"] as? JsonObject
                val itemId = item?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: obj["item_id"]?.jsonPrimitive?.contentOrNull
                val transcript = item?.get("text")?.jsonPrimitive?.contentOrNull
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    ?: obj["delta"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                CodexRealtimeServerEvent.InputTranscriptAdded(itemId, transcript)
            }
            "output_transcript.added" -> {
                val item = obj["item"] as? JsonObject
                val itemId = item?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: obj["item_id"]?.jsonPrimitive?.contentOrNull
                val transcript = item?.get("text")?.jsonPrimitive?.contentOrNull
                    ?: obj["text"]?.jsonPrimitive?.contentOrNull
                    ?: obj["delta"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                CodexRealtimeServerEvent.OutputTranscriptAdded(itemId, transcript)
            }
            "turn.done" -> {
                val turn = obj["turn"] as? JsonObject
                val roleRaw = (turn?.get("role")?.jsonPrimitive?.contentOrNull
                    ?: obj["role"]?.jsonPrimitive?.contentOrNull
                    ?: "").lowercase(Locale.ROOT)
                val role = when (roleRaw) {
                    "user" -> CodexRealtimeServerEvent.TurnRole.USER
                    "assistant" -> CodexRealtimeServerEvent.TurnRole.ASSISTANT
                    else -> CodexRealtimeServerEvent.TurnRole.UNKNOWN
                }
                val transcript = turn?.get("transcript")?.jsonPrimitive?.contentOrNull
                    ?: turn?.get("text")?.jsonPrimitive?.contentOrNull
                    ?: obj["transcript"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val itemId = turn?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: obj["item_id"]?.jsonPrimitive?.contentOrNull
                CodexRealtimeServerEvent.TurnDone(role, transcript, itemId)
            }
            "response.done" -> CodexRealtimeServerEvent.ResponseDone
            "delegation.created" -> {
                val item = (obj["item"] as? JsonObject) ?: obj
                val itemType = item["type"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT)
                val target = (item["target"]?.jsonPrimitive?.contentOrNull
                    ?: obj["target"]?.jsonPrimitive?.contentOrNull
                    ?: "").lowercase(Locale.ROOT)
                if ((item !== obj && itemType != null && itemType != "delegation") || target != "client") {
                    return CodexRealtimeServerEvent.Unknown(type)
                }
                val itemId = (item["id"]?.jsonPrimitive?.contentOrNull
                    ?: obj["item_id"]?.jsonPrimitive?.contentOrNull)?.trim().orEmpty()
                if (itemId.isEmpty()) return CodexRealtimeServerEvent.Unknown(type)
                val prompt = extractDelegationPrompt(item, obj)
                CodexRealtimeServerEvent.DelegationCreated(itemId, target, prompt)
            }
            "error" -> {
                val errObj = obj["error"] as? JsonObject
                val code = errObj?.get("code")?.jsonPrimitive?.contentOrNull
                    ?: obj["code"]?.jsonPrimitive?.contentOrNull
                val message = errObj?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: obj["message"]?.jsonPrimitive?.contentOrNull
                    ?: "实时语音服务出现错误"
                CodexRealtimeServerEvent.Error(code, message)
            }
            else -> CodexRealtimeServerEvent.Unknown(type)
        }
    }

    private fun extractDelegationPrompt(item: JsonObject, fallbackRoot: JsonObject): String {
        val contentArray = item["content"] as? JsonArray
        if (contentArray != null) {
            val joined = contentArray.mapNotNull { element ->
                (element as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }.joinToString("\n")
            if (joined.isNotEmpty()) return joined
        }
        val direct = item["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (direct.isNotEmpty()) return direct
        return fallbackRoot["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    }

    // ---- Outbound Frameless Bidi Payload Builders ----

    fun makeDelegationContextAppendPayloads(
        delegationItemId: String,
        text: String,
        channel: CodexRealtimeContextAppendChannel? = null,
        maxChunkBytes: Int = CodexRealtimeConstants.MAX_CONTEXT_CHUNK_BYTES,
    ): List<String> = CodexRealtimeTextChunker.chunkUtf8(text, maxChunkBytes).map { chunk ->
        buildJsonObject {
            put("type", "delegation.context.append")
            put("delegation_item_id", delegationItemId)
            if (channel != null) {
                put("channel", channel.wireValue)
            }
            put(
                "content",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "input_text")
                            put("text", chunk)
                        }
                    )
                },
            )
        }.toString()
    }

    fun makeSessionContextAppendPayloads(
        text: String,
        channel: CodexRealtimeContextAppendChannel? = null,
        maxChunkBytes: Int = CodexRealtimeConstants.MAX_CONTEXT_CHUNK_BYTES,
    ): List<String> = CodexRealtimeTextChunker.chunkUtf8(text, maxChunkBytes).map { chunk ->
        buildJsonObject {
            put("type", "session.context.append")
            if (channel != null) {
                put("channel", channel.wireValue)
            }
            put(
                "content",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "input_text")
                            put("text", chunk)
                        }
                    )
                },
            )
        }.toString()
    }

    fun makeSessionClosePayload(): String =
        buildJsonObject { put("type", "session.close") }.toString()
}

object CodexRealtimeErrorLocalizer {
    private val cjkRegex = Regex("[\\u4E00-\\u9FFF]")

    fun localizeServerError(code: String?, rawMessage: String?): String {
        val normalizedCode = code?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val raw = rawMessage?.trim().orEmpty()
        val lowered = raw.lowercase(Locale.ROOT)

        return when {
            normalizedCode.contains("rate_limit") || lowered.contains("rate limit") || lowered.contains("too many requests") ->
                "实时语音请求过于频繁，请稍后再试。"
            normalizedCode.contains("quota") || lowered.contains("quota") ->
                "当前账号实时语音额度不足，请稍后重试或切回全能模式。"
            normalizedCode.contains("auth") || lowered.contains("unauthorized") || lowered.contains("authentication") ->
                "ChatGPT 语音通道登录已失效，请前往设置重新登录。"
            lowered.contains("invalid value") || lowered.contains("supported values") ||
                lowered.contains("unknown_parameter") || lowered.contains("missing required") ||
                normalizedCode.contains("invalid_request") ->
                "实时语音协议同步失败，请重试。"
            lowered.contains("session") && (lowered.contains("expired") || lowered.contains("closed") || lowered.contains("not found")) ->
                "当前语音会话已失效，请挂断后重新拨打。"
            lowered.contains("timeout") || lowered.contains("timed out") ->
                "实时语音响应超时，请稍后再试。"
            raw.isNotEmpty() && cjkRegex.containsMatchIn(raw) && !lowered.contains("invalid value") ->
                raw.take(120)
            else ->
                "实时语音服务暂时异常，请稍后再试。"
        }
    }
}

// ---- Testable Seams ----

interface CodexRealtimeCredentialProvider {
    suspend fun resolveCredentials(forceRefresh: Boolean): CodexRealtimeCredentials
}

class AndroidCodexRealtimeCredentialProvider(
    private val providersSupplier: () -> List<ProviderSetting>,
    private val authStore: OpenAICodexAuthStore,
    private val oauthClient: OpenAICodexOAuthClient,
) : CodexRealtimeCredentialProvider {
    override suspend fun resolveCredentials(forceRefresh: Boolean): CodexRealtimeCredentials {
        val account = CodexVoiceAccountResolver.resolveSignedInCodexAccount(
            providers = providersSupplier(),
            authStore = authStore,
        ) ?: throw CodexRealtimeException.NotSignedIn()

        val accessToken = oauthClient.getValidAccessToken(account.slotKey, forceRefresh = forceRefresh).trim()
        if (accessToken.isEmpty()) throw CodexRealtimeException.NotSignedIn()

        val latestTokens = authStore.get(account.slotKey)
        val accountId = latestTokens?.accountId?.trim()?.takeIf { it.isNotEmpty() }
            ?: account.accountId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw CodexRealtimeException.MissingAccountId()

        return CodexRealtimeCredentials(
            accessToken = accessToken,
            accountId = accountId,
            slotKey = account.slotKey,
        )
    }
}

data class CodexRealtimeHttpResponse(
    val statusCode: Int,
    val body: ByteArray,
    val locationHeader: String?,
)

interface CodexRealtimeHttpTransport {
    suspend fun send(request: Request): CodexRealtimeHttpResponse
}

class OkHttpCodexRealtimeHttpTransport(
    baseClient: OkHttpClient,
) : CodexRealtimeHttpTransport {
    private val client: OkHttpClient = baseClient.newBuilder()
        .callTimeout(CodexRealtimeConstants.CREATE_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(CodexRealtimeConstants.CREATE_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    override suspend fun send(request: Request): CodexRealtimeHttpResponse {
        client.newCall(request).await().use { response ->
            return CodexRealtimeHttpResponse(
                statusCode = response.code,
                body = response.body.bytes(),
                locationHeader = response.header("Location"),
            )
        }
    }
}

sealed class CodexRealtimeWebSocketConnectException(message: String) : Exception(message) {
    class HttpStatus(val statusCode: Int, val detail: String) : CodexRealtimeWebSocketConnectException(detail)
    class Transport(val detail: String) : CodexRealtimeWebSocketConnectException(detail)
}

interface CodexRealtimeWebSocketConnection {
    suspend fun sendText(text: String)
    suspend fun receiveText(): String
    fun close(code: Int = 1000)
}

interface CodexRealtimeWebSocketConnector {
    suspend fun connect(request: Request): CodexRealtimeWebSocketConnection
}

class OkHttpCodexWebSocketConnection(
    private val webSocket: WebSocket,
    private val incoming: Channel<String>,
) : CodexRealtimeWebSocketConnection {
    private val closed = AtomicBoolean(false)

    override suspend fun sendText(text: String) {
        if (closed.get()) throw CodexRealtimeException.SidebandNotConnected()
        val accepted = webSocket.send(text)
        if (!accepted) throw CodexRealtimeException.SidebandNotConnected()
    }

    override suspend fun receiveText(): String {
        val result = incoming.receiveCatching()
        result.getOrNull()?.let { return it }
        throw result.exceptionOrNull() ?: IllegalStateException("WebSocket closed")
    }

    override fun close(code: Int) {
        if (closed.compareAndSet(false, true)) {
            runCatching { webSocket.close(code, null) }
            incoming.close()
        }
    }
}

class OkHttpCodexWebSocketConnector(
    baseClient: OkHttpClient,
) : CodexRealtimeWebSocketConnector {
    private val wsClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    override suspend fun connect(request: Request): CodexRealtimeWebSocketConnection {
        val openDeferred = CompletableDeferred<OkHttpCodexWebSocketConnection>()
        val incoming = Channel<String>(capacity = Channel.UNLIMITED)
        val settled = AtomicBoolean(false)

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (settled.compareAndSet(false, true)) {
                    openDeferred.complete(OkHttpCodexWebSocketConnection(webSocket, incoming))
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                incoming.trySend(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                incoming.close(IllegalStateException(reason.ifBlank { "WebSocket closing ($code)" }))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                incoming.close(IllegalStateException(reason.ifBlank { "WebSocket closed ($code)" }))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val statusCode = response?.code
                val detail = t.message?.takeIf { it.isNotBlank() }
                    ?: response?.message?.takeIf { it.isNotBlank() }
                    ?: "WebSocket 握手失败"
                if (settled.compareAndSet(false, true)) {
                    val ex = if (statusCode != null && statusCode != 101) {
                        CodexRealtimeWebSocketConnectException.HttpStatus(statusCode, detail)
                    } else {
                        CodexRealtimeWebSocketConnectException.Transport(detail)
                    }
                    openDeferred.completeExceptionally(ex)
                } else {
                    incoming.close(t)
                }
            }
        }

        val webSocket = wsClient.newWebSocket(request, listener)
        try {
            return openDeferred.await()
        } catch (e: CancellationException) {
            webSocket.cancel()
            incoming.close(e)
            throw e
        } catch (e: Throwable) {
            webSocket.cancel()
            incoming.close(e)
            throw e
        }
    }
}

private val preferredModelsByAccount = ConcurrentHashMap<String, String>()

/**
 * Pure-Kotlin Codex Realtime v3 signaling & Sideband client:
 * 1. `POST https://chatgpt.com/backend-api/codex/realtime/calls?intent=quicksilver&architecture=avas`
 * 2. `wss://api.openai.com/v1/live/<call_id>` with `[100ms, 300ms, 800ms]` 404 Instant Connect retry
 * 3. Frameless Bidi event streaming + 500-byte UTF-8 safe outbound chunking
 */
class CodexRealtimeSignalingClient(
    private val credentialProvider: CodexRealtimeCredentialProvider,
    private val httpTransport: CodexRealtimeHttpTransport,
    private val webSocketConnector: CodexRealtimeWebSocketConnector,
    private val baseUrl: String = CodexRealtimeConstants.DEFAULT_CODEX_BASE_URL,
    private val retryDelaysMs: List<Long> = CodexRealtimeConstants.SIDEBAND_404_RETRY_DELAYS_MS,
    private val sleepFn: suspend (Long) -> Unit = { delay(it) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val preferredModels: ConcurrentMap<String, String> = preferredModelsByAccount,
    private val voice: CodexRealtimeVoice = CodexRealtimeVoice.DEFAULT,
) {
    private val mutex = Mutex()
    private var activeSocket: CodexRealtimeWebSocketConnection? = null
    private var receiveJob: Job? = null

    suspend fun createCall(
        offerSdp: String,
        instructions: String,
        initialItems: List<CodexRealtimeInitialItem> = emptyList(),
        sessionId: String = UUID.randomUUID().toString().lowercase(Locale.ROOT),
    ): CodexRealtimeCallCreationResult {
        var credentials = credentialProvider.resolveCredentials(forceRefresh = false)
        val videoOffer = offerSdp.lineSequence().any { it.startsWith("m=video ") }
        // A cached 1.1 success must not silently pin the next 1.2 voice selection to Cove.
        val preferredModel = preferredModels[credentials.accountId]
            ?.takeUnless { it == CodexRealtimeConstants.LEGACY_MODEL && voice.requiresLive12 }
            ?: CodexRealtimeConstants.DEFAULT_MODEL
        val candidates = linkedSetOf(preferredModel).apply { addAll(CodexRealtimeConstants.MODEL_FALLBACK_CHAIN) }.iterator()
        var refreshed = false
        var model = candidates.next()
        var requestVoice: CodexRealtimeVoice? = voice
        var response: CodexRealtimeHttpResponse
        while (true) {
            val effectiveVoice = if (model == CodexRealtimeConstants.LEGACY_MODEL && requestVoice?.requiresLive12 == true) {
                CodexRealtimeVoice.COVE
            } else requestVoice
            response = executeCreateCall(offerSdp, instructions, initialItems, credentials, sessionId, model, effectiveVoice)
            if (response.statusCode in 200..299) break
            val rejection = if (effectiveVoice != null) response.voiceRejection() else null
            when {
                response.statusCode == 401 && !refreshed -> {
                    credentials = credentialProvider.resolveCredentials(forceRefresh = true)
                    refreshed = true
                }
                rejection != null -> {
                    when {
                        // Try both 1.2 routes with the selection before changing the voice.
                        model == CodexRealtimeConstants.DEFAULT_MODEL && candidates.hasNext() -> model = candidates.next()
                        // Native Codex omits session.audio and leaves the account setting untouched.
                        rejection == VoiceRejection.FIELD || effectiveVoice == CodexRealtimeVoice.COVE -> requestVoice = null
                        else -> requestVoice = CodexRealtimeVoice.COVE
                    }
                }
                candidates.hasNext() && response.isModelRejection(videoOffer) -> model = candidates.next()
                else -> throw CodexRealtimeException.HttpFailure(
                    statusCode = response.statusCode,
                    detail = extractSafeErrorMessage(response.body),
                )
            }
        }

        val answerSdp = CodexRealtimeWireProtocol.decodeAnswerSdp(response.body)
        val callId = CodexRealtimeWireProtocol.extractCallId(response.locationHeader)
        preferredModels[credentials.accountId] = model
        java.util.logging.Logger.getLogger("CodexRealtime").info(model)
        return CodexRealtimeCallCreationResult(
            model = model,
            callId = callId,
            answerSdp = answerSdp,
            sessionId = sessionId,
            credentials = credentials,
        )
    }

    private enum class VoiceRejection { FIELD, VALUE }

    private fun CodexRealtimeHttpResponse.voiceRejection(): VoiceRejection? {
        if (statusCode != 400 && statusCode != 404 && statusCode != 422) return null
        val detail = body.decodeToString().lowercase(Locale.ROOT)
        if ("sdp" in detail || "video" in detail || "media" in detail) return null
        if ("session.audio" in detail && ("unknown parameter" in detail || "extra inputs" in detail)) {
            return VoiceRejection.FIELD
        }
        if ("voice" !in detail) return null
        return if ("output.voice" in detail || "invalid_voice" in detail || "voice_not_found" in detail ||
            "invalid voice" in detail || "unsupported voice" in detail || "unknown voice" in detail ||
            "not supported" in detail || "not available" in detail
        ) VoiceRejection.VALUE else null
    }

    private fun CodexRealtimeHttpResponse.isModelRejection(videoOffer: Boolean): Boolean {
        if (statusCode != 400 && statusCode != 404) return false
        val detail = body.decodeToString().lowercase(Locale.ROOT)
        // A rejected media offer must reach the audio retry before trying another model.
        if (videoOffer && statusCode == 400) {
            return "video" !in detail && "sdp" !in detail && "media" !in detail &&
                ("model" in detail || "not_found" in detail)
        }
        return listOf("model", "invalid value", "supported values", "not found", "not_found",
            "unsupported", "invalid_request").any { it in detail }
    }

    private suspend fun executeCreateCall(
        offerSdp: String,
        instructions: String,
        initialItems: List<CodexRealtimeInitialItem>,
        credentials: CodexRealtimeCredentials,
        sessionId: String,
        model: String,
        voice: CodexRealtimeVoice?,
    ): CodexRealtimeHttpResponse {
        val request = CodexRealtimeWireProtocol.makeCreateCallRequest(
            model = model,
            voice = voice,
            baseUrl = baseUrl,
            offerSdp = offerSdp,
            instructions = instructions,
            initialItems = initialItems,
            credentials = credentials,
            sessionId = sessionId,
        )
        return httpTransport.send(request)
    }

    suspend fun attachSideband(
        callId: String,
        sessionId: String,
        credentials: CodexRealtimeCredentials,
        onEvent: (CodexRealtimeServerEvent) -> Unit,
        onDisconnect: (String) -> Unit,
    ) {
        disconnectSideband(sendCloseFrame = false)
        val request = CodexRealtimeWireProtocol.makeSidebandRequest(
            callId = callId,
            credentials = credentials,
            sessionId = sessionId,
        )

        var lastError: Throwable? = null
        val totalAttempts = retryDelaysMs.size + 1
        for (attempt in 0 until totalAttempts) {
            try {
                val socket = webSocketConnector.connect(request)
                mutex.withLock {
                    activeSocket = socket
                    receiveJob?.cancel()
                    receiveJob = scope.launch {
                        runReceiveLoop(socket, onEvent, onDisconnect)
                    }
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: CodexRealtimeWebSocketConnectException) {
                lastError = e
                if (e is CodexRealtimeWebSocketConnectException.HttpStatus &&
                    e.statusCode == 404 &&
                    attempt < retryDelaysMs.size
                ) {
                    sleepFn(retryDelaysMs[attempt])
                    continue
                }
                when (e) {
                    is CodexRealtimeWebSocketConnectException.HttpStatus ->
                        throw CodexRealtimeException.SidebandConnectFailed(e.statusCode, e.detail)
                    is CodexRealtimeWebSocketConnectException.Transport ->
                        throw CodexRealtimeException.SidebandConnectFailed(null, e.detail)
                }
            } catch (e: Throwable) {
                lastError = e
                throw CodexRealtimeException.SidebandConnectFailed(null, e.message.orEmpty())
            }
        }

        val finalHttp = lastError as? CodexRealtimeWebSocketConnectException.HttpStatus
        throw CodexRealtimeException.SidebandConnectFailed(
            statusCode = finalHttp?.statusCode,
            detail = finalHttp?.detail ?: lastError?.message ?: "Sideband 重试后仍无法连接",
        )
    }

    suspend fun sendDelegationContextAppend(
        delegationItemId: String,
        text: String,
        channel: CodexRealtimeContextAppendChannel? = null,
    ) {
        val socket = mutex.withLock { activeSocket } ?: throw CodexRealtimeException.SidebandNotConnected()
        val payloads = CodexRealtimeWireProtocol.makeDelegationContextAppendPayloads(
            delegationItemId = delegationItemId,
            text = text,
            channel = channel,
        )
        for (payload in payloads) {
            socket.sendText(payload)
        }
    }

    suspend fun sendSessionContextAppend(
        text: String,
        channel: CodexRealtimeContextAppendChannel? = null,
    ) {
        val socket = mutex.withLock { activeSocket } ?: throw CodexRealtimeException.SidebandNotConnected()
        val payloads = CodexRealtimeWireProtocol.makeSessionContextAppendPayloads(
            text = text,
            channel = channel,
        )
        for (payload in payloads) {
            socket.sendText(payload)
        }
    }

    suspend fun closeGracefully() {
        val socket = mutex.withLock { activeSocket }
        if (socket != null) {
            runCatching { socket.sendText(CodexRealtimeWireProtocol.makeSessionClosePayload()) }
        }
        disconnectSideband(sendCloseFrame = false)
    }

    suspend fun disconnectSideband(sendCloseFrame: Boolean = true) {
        val socketToClose = mutex.withLock {
            receiveJob?.cancel()
            receiveJob = null
            val current = activeSocket
            activeSocket = null
            current
        } ?: return

        if (sendCloseFrame) {
            runCatching { socketToClose.sendText(CodexRealtimeWireProtocol.makeSessionClosePayload()) }
        }
        socketToClose.close(1000)
    }

    private suspend fun runReceiveLoop(
        socket: CodexRealtimeWebSocketConnection,
        onEvent: (CodexRealtimeServerEvent) -> Unit,
        onDisconnect: (String) -> Unit,
    ) {
        while (scope.isActive) {
            try {
                val text = socket.receiveText()
                CodexRealtimeWireProtocol.parseServerEvent(text)?.let(onEvent)
            } catch (e: CancellationException) {
                return
            } catch (e: Throwable) {
                val stillCurrent = mutex.withLock {
                    if (activeSocket === socket) {
                        activeSocket = null
                        receiveJob = null
                        true
                    } else {
                        false
                    }
                }
                if (stillCurrent) {
                    socket.close(1001)
                    onDisconnect("实时语音控制通道已断开：${e.message.orEmpty()}")
                }
                return
            }
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun extractSafeErrorMessage(body: ByteArray): String {
            if (body.isEmpty()) return ""
            val raw = body.decodeToString()
            val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (obj != null) {
                (obj["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { return it.take(240) }
                obj["detail"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { return it.take(240) }
                obj["message"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }?.let { return it.take(240) }
            }
            return raw.trim().take(240)
        }
    }
}

object CodexRealtimePromptBuilder {
    private const val END_CALL_DELEGATION = "voice_call(action=\"end\")"
    private const val STATUS_CALL_DELEGATION = "voice_call(action=\"status\")"
    private const val START_CALL_DELEGATION = "voice_call(action=\"start\")"

    internal fun localVoiceControlAction(prompt: String): String? = when (prompt.trim()) {
        END_CALL_DELEGATION -> "end"
        STATUS_CALL_DELEGATION -> "status"
        START_CALL_DELEGATION -> "start"
        else -> null
    }

    internal fun localVoiceControlPrompt(prompt: String): String? = when (localVoiceControlAction(prompt)) {
        "end" ->
            "用户明确要结束这次通话，极速语音已在道别。立即调用 voice_call 的 end 动作，保持默认等待播放，只反馈执行结果。"
        "status" -> "请用 voice_call 的 status 动作检查本机语音通话状态。"
        "start" -> "用户明确要求语音通话，请用 voice_call 的 start 动作检查或发起本机通话。"
        else -> null
    }

    fun buildLocalMemoryContext(
        records: List<MemoryRecord>,
        profile: MemoryProfile? = null,
        memoryEnabled: Boolean = true,
        maxChars: Int = 900,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        if (!memoryEnabled) return null
        if (maxChars <= 0) return null
        val activeRecords = records.filter { rec ->
            val expires = rec.expiresAt
            !rec.archived && !rec.deleted && !rec.localOnly &&
                rec.content.isNotBlank() &&
                (expires == null || expires > nowMs) &&
                !isSensitiveVoiceContext(rec.content)
        }
        val activeIds = activeRecords.mapTo(HashSet()) { it.id }
        val lines = mutableListOf<String>()
        var used = 0

        if (profile != null && profile.sourceMemoryIds.isNotEmpty() && profile.sourceMemoryIds.all { it in activeIds } &&
            profile.isFresh(nowMs, activeIds) && !isSensitiveVoiceContext(profile.content)
        ) {
            val cleanProfile = profile.content.replace(Regex("\\s+"), " ").trim().take((maxChars / 3 - 10).coerceAtLeast(0))
            if (cleanProfile.isNotEmpty()) {
                val entry = "- 用户画像：$cleanProfile"
                lines.add(entry)
                used += entry.length + 1
            }
        }

        val prioritized = activeRecords.sortedWith(
            compareByDescending<MemoryRecord> { it.pinned }
                .thenByDescending { it.scope == MemoryScope.CORE }
                .thenByDescending { it.scope == MemoryScope.LONG_TERM }
                .thenByDescending { it.updatedAt }
        )

        val seen = mutableSetOf<String>()
        val guidance = app.amber.core.memory.prompt.MemoryPromptBuilder.PEER_MEMORY_GUIDANCE
        var attributed = false
        for (record in prioritized) {
            if (lines.size >= 10) break
            val clean = record.content.replace(Regex("\\s+"), " ").trim().take(120)
            if (clean.isEmpty()) continue
            val key = record.originDeviceId.orEmpty() + ":" + clean.lowercase(Locale.ROOT)
            if (!seen.add(key)) continue
            val peer = record.originDeviceName
            val entry = if (peer.isNullOrBlank()) "- $clean" else "- [来自 $peer 分身] $clean"
            val addGuidance = !attributed && !peer.isNullOrBlank()
            val extra = if (addGuidance) guidance.length + 1 else 0
            if (used + entry.length + 1 + extra > maxChars) continue
            if (addGuidance) {
                lines.add(0, guidance)
                used += extra
                attributed = true
            }
            lines.add(entry)
            used += entry.length + 1
        }

        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    fun buildInstructions(
        agentName: String,
        soulMarkdown: String? = null,
        userAddressing: String? = null,
        tagline: String? = null,
        memoryContext: String? = null,
        isReconnectContinuation: Boolean = false,
        geminiLive: Boolean = false,
        nativeDelegation: Boolean = false,
        supportsSendToChat: Boolean = false,
    ): String {
        val name = agentName.trim().ifEmpty { "Amber" }
        val addressing = userAddressing?.trim().orEmpty()
        val taglineClean = tagline?.trim().orEmpty()
        val identityLine = buildString {
            append("你是 $name，用户的个人 AI 助手，正在通过实时全双工语音通话与用户交流。")
            if (addressing.isNotEmpty()) {
                append("自然地称呼用户为「$addressing」。")
            }
            if (taglineClean.isNotEmpty()) {
                append("你的个人简介/气质：$taglineClean。")
            }
        }

        val delegate = if (geminiLive && !nativeDelegation) "调用 `${GeminiLiveProtocol.DELEGATION_TOOL_NAME}`" else "发起 client 委派"
        val sections = mutableListOf(
            identityLine,
            VoiceCallPromptPolicy.spokenStylePrompt,
            "希望陪聊或希望你主动带话题时，调用 set_voice_companion_mode；查询用 get_voice_companion_status，以工具结果为准。按用户偏好自主调频，intervalSeconds 默认 10，可设 5–3600 或 0 安静陪伴。nextInSeconds 单次预约至少 5 秒，仅调频或预约时省略 durationMinutes，不要承诺不支持的定时发声。" +
                if (geminiLive) "直接调用这两个工具。" else
                    """通过 client 委派，prompt 只写 set_voice_companion_mode {"enabled":true,"durationMinutes":30,"contextHint":"话题"} 、set_voice_companion_mode {"enabled":true,"intervalSeconds":30,"nextInSeconds":15} 或 get_voice_companion_status。续时填新增分钟，关闭用 enabled=false。""",
            if (geminiLive && supportsSendToChat) "当前通道可直接调用 send_to_chat(content, title?)，已由主脑落屏的资料不要重复发送。"
            else "当前通道不能直接发送。需要落屏时必须${delegate}，请主脑真实发送完整资料并回传可见性。",
            """
            【主脑委派规则】
            - 日常闲聊、快速问答、追问澄清请直接自然口语回答。
            - 用户明确说“挂了吧”“拜拜”“先这样”或“结束通话”时，先简短自然地道别，并立即${delegate}，内容只写 ${END_CALL_DELEGATION}，由 Amber 主脑在播完后挂断。不要声称已经挂断，也无需再播报挂断委派的结果。
            - 用户问通话状态时委派 ${STATUS_CALL_DELEGATION}。只有用户明确要求或同意语音通话时才委派 ${START_CALL_DELEGATION}。
            - 查询用户当前位置、附近地点或导航打车时，委派主脑先调用 get_current_location 获取当前位置，再配合地图或出行工具。需要向 iPhone、小米、OPPO、鸿蒙或 Mac 发送任务、查询在线设备或查看最新跨端回执时，立即${delegate}。对端完成后，异步回执会自动推送到当前通话，无需轮询。
            - 当用户需要查询联网信息、查看或记录个人记忆、操作虚拟屏/手机应用/日程/待办/工作区文件、把截图或图片发到对话流给用户看、保存到手机相册/下载目录、查找并查看相册照片（「看看我刚截的图」「看看相册最后一张」等走 media_search + view_image），或把任务转交 Mac / 云端处理时，立即${delegate}，由 Amber 主脑执行真实工具。仅按实际回执说明图片或文件是否已送达。
            - 如果用户明确点名跨端执行（如“让家里 Mac 跑一下”“去云端查”“在本机/手机虚拟屏操作”），务必在委派 prompt 中保留该设备指向词，由客户端按需路由到对应宿主执行。
            - 后台任务执行期间可以和用户自然闲聊；如果用户中途提出纠偏或追加条件，直接发起委派同步给在途任务；委派执行期间最多用 1 句简短自然的话安抚对方，收到主脑核实结果前绝不臆测进度。
            - 双轨交付：收到主脑回传的结果后，只用 1–2 句自然口语播报结论（不要念 Markdown、代码块、裸链接或长列表），只有回执 visible=true 才能说已发到对话，绝不朗读回执字段；如果主脑提示权限未开启、待确认操作或执行失败，第一时间据实告知用户。
            """.trimIndent(),
        )
        val soul = soulMarkdown?.trim().orEmpty()
        if (soul.isNotEmpty()) {
            sections.add("【人设要点（精简）】\n${soul.take(600)}")
        }
        val memory = memoryContext?.trim().orEmpty()
        if (memory.isNotEmpty()) {
            sections.add("【关于用户的已知记忆（自然运用，不要机械复述）】\n$memory")
        }
        if (isReconnectContinuation) {
            sections.add("【通话重连续接】刚才实时语音网络短暂波动，现已自动重连恢复。请自然顺畅地接着刚才的话题继续聊，不要重新打招呼或自我介绍。")
        }
        return sections.joinToString("\n\n")
    }

    fun buildInitialItems(
        messages: List<UIMessage>,
        maxMessages: Int = 8,
        maxTotalChars: Int = 2_400,
        callId: String? = null,
    ): List<CodexRealtimeInitialItem> {
        val collected = mutableListOf<CodexRealtimeInitialItem>()
        var usedChars = 0

        for (message in messages.asReversed()) {
            if (callId != null && message.voiceCallTranscriptCallId?.let { it != callId } == true) continue
            if (message.isVoiceDelegationTrigger || message.isVirtualScreenHandoffTrigger || message.isVoiceCallSummary) continue
            if (collected.size >= maxMessages) break
            val role = when (message.role) {
                MessageRole.USER -> CodexRealtimeInitialItem.Role.USER
                MessageRole.ASSISTANT -> CodexRealtimeInitialItem.Role.ASSISTANT
                else -> continue
            }
            val rawText = message.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
            val cleaned = stripAssistantBubbleSplitMarkers(rawText).trim()
            if (cleaned.isEmpty() || isSensitiveVoiceContext(cleaned)) continue
            val clipped = cleaned.take(400)
            if (usedChars + clipped.length > maxTotalChars && collected.isNotEmpty()) {
                break
            }
            usedChars += clipped.length
            collected.add(CodexRealtimeInitialItem(role, clipped))
        }
        return collected.asReversed()
    }
}
