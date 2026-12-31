package app.amber.feature.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import java.net.URI

internal object QwenAudio4AsrProtocol {
    const val MODEL = "qwen-audio-4-asr-streaming"
    const val MISSING_KEY = "未配置百炼 API Key，已改用系统语音识别"
    const val PRE_ROLL_BYTES = 80_000 // 2.5 seconds of mono PCM16 at 16 kHz

    enum class Failure(val retries: Int, val notice: String) {
        AUTH(0, "百炼语音识别密钥无效，已临时切回系统识别"),
        UNSUPPORTED(0, "当前百炼配置暂不支持 Qwen-Audio-4-ASR，已切回系统识别"),
        BUSY(1, "百炼语音识别繁忙，已临时切回系统识别"),
        NETWORK(2, "网络不稳定，已临时切回系统识别"),
        CAPTURE(0, "百炼语音录音中断，已切回系统识别"),
    }

    // Keep the HTTP origin for SecretStore lookup. Only the transport needs ws(s).
    fun target(options: DashScopeVoiceOptions): HttpUrl {
        require(options.baseUrl.none(Char::isISOControl))
        val raw = options.baseUrl.trim().ifEmpty { DashScopeVoiceOptions.DEFAULT_BASE }
        val uri = URI.create(raw)
        require(uri.scheme?.lowercase() in setOf("http", "https", "ws", "wss"))
        require(uri.host != null && uri.rawUserInfo == null)
        val base = realtimeBase(raw.substringBefore('#').substringBefore('?'), DashScopeVoiceOptions.DEFAULT_BASE)
        val workspace = options.workspaceId.trim()
        require(workspace.isEmpty() || DashScopeVoiceOptions.validWorkspace(workspace))
        val builder = base.newBuilder().encodedPath("/api-ws/v1/inference")
        if (workspace.isNotEmpty() && base.host in DashScopeVoiceOptions.shared) {
            val region = options.region.ifBlank { "cn-beijing" }
            require(region in DashScopeVoiceOptions.regions)
            builder.scheme("https").host("$workspace.$region.maas.aliyuncs.com").port(443)
        }
        return builder.build()
    }

    fun socketUrl(target: HttpUrl): String = target.toString().replaceFirst("http", "ws")

    fun headers(apiKey: String, workspaceId: String): Map<String, String> = buildMap {
        require(apiKey.isNotBlank() && apiKey.none(Char::isISOControl))
        put("Authorization", "Bearer $apiKey")
        val workspace = workspaceId.trim()
        if (workspace.isNotEmpty()) {
            require(DashScopeVoiceOptions.validWorkspace(workspace))
            put("X-DashScope-WorkSpace", workspace)
        }
    }

    fun runTask(id: String) = frame("run-task", id)
    fun finishTask(id: String) = frame("finish-task", id)

    private fun frame(action: String, id: String) = buildJsonObject {
        put("header", buildJsonObject {
            put("action", action)
            put("task_id", id)
            put("streaming", "duplex")
        })
        put("payload", buildJsonObject {
            if (action == "run-task") {
                put("task_group", "audio")
                put("task", "asr")
                put("function", "recognition")
                put("model", MODEL)
                put("parameters", buildJsonObject {
                    put("format", "pcm")
                    put("sample_rate", 16000)
                    put("intermediate_result_enabled", true)
                })
            }
            put("input", buildJsonObject {})
        })
    }.toString()

    sealed interface Event {
        data object Started : Event
        data object Finished : Event
        data class Result(val text: String, val final: Boolean, val beginTime: String?) : Event
        data class Failed(val failure: Failure) : Event
    }

    fun parse(raw: String, id: String, apiKey: String): Event? {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val header = obj["header"] as? JsonObject ?: return null
        if (header.string("task_id")?.let { it != id } == true) return null
        return when (header.string("event") ?: header.string("action")) {
            "task-started" -> Event.Started
            "task-finished" -> Event.Finished
            "task-failed" -> {
                val code = header.string("error_code").orEmpty()
                val detail = redact("$code ${header.string("error_message").orEmpty()}", apiKey)
                Event.Failed(classify(code.toIntOrNull(), detail))
            }
            "result-generated" -> {
                val output = (obj["payload"] as? JsonObject)?.get("output") as? JsonObject ?: return null
                val sentence = output["sentence"] as? JsonObject ?: output
                if ((sentence["heartbeat"] as? JsonPrimitive)?.booleanOrNull == true) return null
                val text = (sentence["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return null
                Event.Result(text, (sentence["sentence_end"] as? JsonPrimitive)?.booleanOrNull == true,
                    sentence.string("begin_time"))
            }
            else -> null
        }
    }

    fun redact(text: String, apiKey: String): String =
        if (apiKey.isEmpty()) text else text.replace(apiKey, "••••")

    fun classify(status: Int?, detail: String = ""): Failure {
        val reason = detail.lowercase().filter(Char::isLetterOrDigit)
        return when {
            status == 401 || status == 403 || "invalidapikey" in reason || "unauthorized" in reason -> Failure.AUTH
            status == 429 || "throttling" in reason || "ratelimit" in reason -> Failure.BUSY
            status == 400 || status == 404 || "workspace" in reason || "invalidmodel" in reason ||
                "unsupported" in reason || "invalidparameter" in reason -> Failure.UNSUPPORTED
            else -> Failure.NETWORK
        }
    }
}
