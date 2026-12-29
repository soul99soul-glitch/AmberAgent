package app.amber.feature.tools

import app.amber.ai.core.InputSchema
import app.amber.feature.macgateway.DeviceCallCreateRequest
import app.amber.feature.macgateway.DeviceCallError
import app.amber.feature.macgateway.DeviceCallStatusResponse
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.MacGatewayWireJson
import app.amber.feature.macgateway.VIDEO_WATCH_RPC
import app.amber.feature.runtime.ContentDigest
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

private val videoFields = mapOf(
    "url" to "string", "attachment_id" to "string", "question" to "string",
    "include_frames" to "boolean", "focus_start_sec" to "integer", "focus_end_sec" to "integer",
    "focus" to "string", "source_ref" to "string",
)

internal fun videoInputSchema() = InputSchema.Obj(
    properties = buildJsonObject {
        videoFields.forEach { (key, type) ->
            put(key, buildJsonObject {
                put("type", type)
                if (key == "focus") put("description", "例如 time:120-180，左闭右开，不能与旧秒字段同时使用。")
                if (type == "integer") {
                    put("minimum", if (key == "focus_end_sec") 1 else 0)
                    put("maximum", MAX_SECONDS)
                }
            })
        }
    },
    additionalProperties = false,
)

internal const val MAX_SECONDS = 31_536_000
private val sourceRef = Regex("(?i)[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private const val credentialName =
    """sessdata|bili[_-]?jct|dedeuserid|(?:access[_-]?|refresh[_-]?|auth[_-]?|xsec[_-]?)?token|""" +
    """(?:proxy-)?authorization|(?:set-)?cookie|sig|sign|signature|x-amz-signature|session[_-]?id|(?:x-)?(?:api|auth)[_-]?key"""
// Structured keys can include a container name (e.g. cookie_header). Keep short names like sig exact.
private val credentialKey = Regex("(?i)(?:$credentialName)")
private val credentialField = Regex("cookie|sessdata|authorization|bilijct|accesstoken|dedeuserid|apikey|signature")
private val credential = Regex(
    """(?i)(?:^|[^a-z0-9_-])(?:(?:$credentialName)\s*=|(?:set-)?cookie\s*:|authorization\s*:\s*(?:bearer|basic)\s+\S+)""",
)
private val barePercent = Regex("%(?![a-fA-F0-9]{2})")

internal fun matchesReadingSecret(text: String, matches: (String) -> Boolean): Boolean {
    var value = text
    if (matches(value)) return true
    repeat(2) {
        if ('%' !in value) return false
        value = URLDecoder.decode(value.replace(barePercent, "%25"), "UTF-8")
        if (matches(value)) return true
    }
    return false
}

internal fun hasVideoCredentials(value: JsonElement): Boolean = when (value) {
    is JsonObject -> value.keys.any { key ->
        matchesReadingSecret(key) {
            credentialKey.matches(it) || credentialField.containsMatchIn(it.filter(Char::isLetterOrDigit).lowercase())
        }
    } || value.values.any(::hasVideoCredentials)
    is JsonArray -> value.any(::hasVideoCredentials)
    is JsonPrimitive -> value.isString && matchesReadingSecret(value.content, credential::containsMatchIn)
}

internal val videoFocus = Regex("""time:([0-9]+)-([0-9]+)""")

internal data class VideoRequest(
    val url: String, val question: String?, val frames: Boolean?, val start: Int?, val end: Int?, val ref: String?,
    val attachment: String? = null,
) {
    val focused get() = start != null || end != null

    fun call(conversationId: String?, handle: String?) = DeviceCallCreateRequest(
        tool = VIDEO_WATCH_RPC, waitSeconds = 25, conversationId = conversationId,
        arguments = buildJsonObject {
            put("url", url)
            question?.let { put("question", it) }
            frames?.let { put("include_frames", it) }
            start?.let { put("focus_start_sec", it) }
            end?.let { put("focus_end_sec", it) }
            handle?.let { put("source_ref", it) }
        },
    )
}

private fun parseVideo(input: JsonObject): VideoRequest {
    for ((key, value) in input) {
        require(value is JsonPrimitive && when (videoFields[key]) {
            "string" -> value.isString && value.content.isNotBlank()
            "boolean" -> !value.isString && value.booleanOrNull != null
            "integer" -> !value.isString && value.intOrNull != null
            else -> false
        }) { "媒体参数或类型无效。" }
    }
    require(("url" in input) xor ("attachment_id" in input)) { "请在公开链接和当前对话附件中选一个。" }
    val url = input.string("url")?.trim().orEmpty()
    val attachment = input.string("attachment_id")?.trim()
    if (attachment == null) {
        val uri = runCatching { URI(url) }.getOrNull()
        require(uri != null && uri.scheme?.lowercase() in setOf("https", "http") &&
            !uri.host.isNullOrBlank() && uri.userInfo == null && !url.isPrivateNetworkTarget() &&
            !hasVideoCredentials(input)
        ) { "仅支持不含凭据的公开 HTTP(S) 链接和问题。" }
    } else {
        require(!hasVideoCredentials(input)) { "附件参数含凭据，已忽略。" }
    }
    var start = input["focus_start_sec"]?.jsonPrimitive?.int
    var end = input["focus_end_sec"]?.jsonPrimitive?.int
    val focus = input["focus"]?.jsonPrimitive?.content
    if (focus != null) {
        require(start == null && end == null) { "focus 与起止秒数不能同时使用。" }
        val range = videoFocus.matchEntire(focus) ?: throw IllegalArgumentException("请使用目录中的 time: 起止时间。")
        start = range.groupValues[1].toIntOrNull()
        end = range.groupValues[2].toIntOrNull()
        require(start != null && end != null) { "精读时间超出范围。" }
    }
    require((start ?: 0) in 0..MAX_SECONDS && (end == null || end in 1..MAX_SECONDS && end > (start ?: 0))) {
        "精读起点须非负，终点须晚于起点并在可读范围内。"
    }
    return VideoRequest(url, input["question"]?.jsonPrimitive?.content?.utf8Prefix(4096),
        input["include_frames"]?.jsonPrimitive?.boolean, start, end, input["source_ref"]?.jsonPrimitive?.content, attachment)
}

/** Web materials and source handles stay on the paired Mac. Attachments never use that mailbox. */
internal class WatchVideo(
    private val cloud: MacGatewayRepository,
    private val timeoutMs: Long = 180_000,
    private val attachments: (suspend (VideoRequest, String) -> JsonObject)? = null,
) {
    private data class Owner(val generation: Long, val conversation: String, val urlDigest: String)
    private data class Binding(val owner: Owner, val mac: String, val created: Long)
    private val bindings = LinkedHashMap<String, Binding>(32, 0.75f, true)

    @Synchronized
    private fun lookup(ref: String?, owner: Owner?): String? {
        if (ref == null || owner == null) return null
        val binding = bindings[ref] ?: return null
        if (System.nanoTime() - binding.created >= TimeUnit.MINUTES.toNanos(30)) {
            bindings.remove(ref)
            return null
        }
        return binding.mac.takeIf { binding.owner == owner }
    }

    @Synchronized
    private fun remember(ref: String, owner: Owner, mac: String) {
        bindings[ref] = Binding(owner, mac, System.nanoTime())
        if (bindings.size > 32) bindings.remove(bindings.keys.first())
    }

    suspend fun read(input: JsonObject, conversationId: String?): String {
        return try {
            val timeout = if ("attachment_id" in input) TimeUnit.MINUTES.toMillis(30) else timeoutMs
            withTimeoutOrNull(timeout) {
                val request = try {
                    parseVideo(input)
                } catch (error: IllegalArgumentException) {
                    return@withTimeoutOrNull videoFailure(error.message.orEmpty(), if ("attachment_id" in input) "local" else "web")
                }
                val chat = conversationId?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl) }
                if (request.attachment == null) return@withTimeoutOrNull remote(request, chat)
                if (attachments == null || chat == null) {
                    return@withTimeoutOrNull videoFailure("请提供当前对话的音视频附件。", "local")
                }
                val report = attachments(request, chat)
                if (hasVideoCredentials(report)) videoFailure("转写结果含凭据，已忽略。", "local") else report.toString()
            } ?: if ("attachment_id" in input) videoFailure("转写超时，请指定较短时段。", "local")
                else videoFailure("等待 Mac 读取超时。")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsafeTranscript) {
            videoFailure("转写结果含凭据，已忽略。", "local")
        } catch (_: AsrUnavailable) {
            videoFailure("云端转写失败。$TINY_ASR_GUIDE", "local")
        } catch (_: MacGatewayException.NotFound) {
            videoFailure("当前云端不支持媒体读取，或请求已失效。")
        } catch (_: MacGatewayException.Forbidden) {
            videoFailure("目标设备未授权读取。")
        } catch (_: MacGatewayException.InvalidResponse) {
            videoFailure("无法解析设备返回的阅读结果。")
        } catch (_: Exception) {
            if ("attachment_id" in input) videoFailure("无法转写，请检查音轨或转写配置。", "local")
            else videoFailure("未能从已配对的 Mac 取得材料，请检查连接。")
        }
    }

    private suspend fun remote(request: VideoRequest, chat: String?): String {
        val generation = cloud.connectionGeneration.value
        val owner = chat?.let { Owner(generation, it, ContentDigest.sha256(request.url)) }
        val previous = lookup(request.ref, owner)
        val candidates = cloud.listPairedDeviceCapabilities(generation).filter {
            it.live && it.deviceId.isNotBlank() && it.platform.equals("macos", true) && VIDEO_WATCH_RPC in it.tools &&
                (it.consent["macRunTask"] ?: it.consent["mac_run_task"]) == true && it.consent["mac_run_task"] != false
        }
        val target = candidates.firstOrNull { it.deviceId == previous } ?: candidates.firstOrNull()
            ?: return videoFailure("没有在线、已授权且支持媒体读取的 Mac。")
        val handle = request.ref?.takeIf { target.deviceId == previous }
        suspend fun submit(ref: String?): DeviceCallStatusResponse {
            val call = request.call(chat, ref)
            if (MacGatewayWireJson.encodeToString(call).encodeToByteArray().size > 65_536) {
                return DeviceCallStatusResponse(error = DeviceCallError("too_large", "媒体请求过大。"))
            }
            return cloud.createDeviceCall(target.deviceId, call, generation)
        }
        var response = submit(handle)
        if (handle != null && response.rejectedBeforeQueue && response.error?.code == "invalid_args") {
            synchronized(this) {
                if (bindings[handle]?.owner == owner && bindings[handle]?.mac == target.deviceId) bindings.remove(handle)
            }
            response = submit(null)
        }
        val callId = response.callId
        val supportsRef = response.originToolOnly == true
        if (callId.isBlank() && response.status != "failed") return videoFailure("设备未返回有效的调用编号。")
        try {
            while (response.status == "pending") {
                delay(2_000)
                val next = cloud.getDeviceCall(callId, generation, originToolOnly = true)
                if (next.callId != callId) return videoFailure("设备返回的调用编号不匹配。")
                response = next
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                withTimeoutOrNull(2_000) { runCatching { cloud.cancelDeviceCall(callId, generation) } }
            }
            throw cancelled
        }
        if (cloud.connectionGeneration.value != generation) return videoFailure("配对已变更，已丢弃原结果。")
        val result = response.result as? JsonObject
        if (result != null && hasVideoCredentials(result)) return videoFailure("设备返回的材料含凭据，已忽略。")
        if (response.status != "completed" || result == null) {
            val reason = response.error?.let { it.message.ifBlank { it.code } } ?: result?.string("error")
            return videoFailure(reason?.takeUnless { hasVideoCredentials(JsonPrimitive(it)) } ?: "未取得可用的媒体报告。")
        }
        val ref = result.string("source_ref")?.takeIf {
            owner != null && supportsRef && response.originToolOnly == true && sourceRef.matches(it)
        }
        val report = videoReport(result, request, ref)
        if (owner != null && ref != null && "source_ref" in report) remember(ref, owner, target.deviceId)
        return report.toString()
    }
}
