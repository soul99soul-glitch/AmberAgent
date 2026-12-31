package app.amber.feature.voice

import app.amber.feature.tools.SET_VOICE_COMPANION
import app.amber.feature.tools.VOICE_COMPANION_TOOLS
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.arguments(): JsonObject? = when (val args = get("arguments")) {
    is JsonObject -> args
    is JsonPrimitive -> runCatching { Json.parseToJsonElement(args.content) as? JsonObject }.getOrNull()
    else -> null
}

internal data class LiveCaption(val user: Boolean, val id: String, val text: String, val final: Boolean)

/** Session-local state for the Interactions and DashScope protocols. No microphone or persistence ownership. */
internal class RealtimeVoiceWire(
    val dash: DashScopeVoiceOptions?,
    private val prompt: String,
    private val allowChat: Boolean,
    private val companion: Boolean,
) {
    val duplex get() = dash == null
    val acceptsText get() = !duplex
    val live get() = dash?.live == true
    private var updating = false
    private var retriedVad = false
    private val sources = mutableMapOf<String, String>()
    private val interim = mutableSetOf<String>()
    private val captions = mutableMapOf<String, LiveCaption>()
    private val completed = mutableSetOf<String>()

    private fun tools() = buildJsonArray {
        fun function(name: String, description: String, properties: JsonObject, required: String?) {
            val definition = buildJsonObject {
                put("name", name)
                put("description", description)
                putJsonObject("parameters") {
                    put("type", "object")
                    put("properties", properties)
                    if (required != null) putJsonArray("required") { add(required) }
                }
            }
            add(buildJsonObject {
                put("type", "function")
                if (duplex || live) definition.forEach { (k, v) -> put(k, v) } else put("function", definition)
            })
        }
        if (!live) function(GeminiLiveProtocol.DELEGATION_TOOL_NAME, "交给 Amber 主脑异步执行，期间继续自然对话。",
            buildJsonObject { putJsonObject("prompt") { put("type", "string") } }, "prompt")
        if (companion) for (name in VOICE_COMPANION_TOOLS) {
            function(name, companionDescription(name), companionProperties(name), "enabled".takeIf { name == SET_VOICE_COMPANION })
        }
        if (allowChat) function("send_to_chat", VOICE_SEND_DESCRIPTION, voiceChatProperties("string"), "content")
    }

    fun interaction(voice: String) = buildJsonObject {
        put("store", false)
        put("model", GeminiLiveModel.DUPLEX.wireId)
        put("system_instruction", "$prompt\n$DUPLEX_PACING_NOTE")
        put("tools", tools())
        putJsonObject("generation_config") {
            put("thinking_level", "medium")
            putJsonArray("speech_config") { add(buildJsonObject { put("voice", voice) }) }
        }
    }.toString()

    private fun event(type: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put(if (duplex) "event_type" else "type", type)
        if (live) put("event_id", Uuid.random().toString())
        fields()
    }.toString()

    fun connect(id: String) = event("interaction.connect") { put("id", id) }

    fun session(): String {
        val options = checkNotNull(dash)
        updating = true
        return event("session.update") {
            putJsonObject("session") {
                putJsonArray("modalities") { add("text"); add("audio") }
                put("instructions", prompt)
                put("tools", tools())
                putJsonObject("turn_detection") { put("type", if (retriedVad) "server_vad" else options.detection) }
                if (live) {
                    put("model", DashScopeVoiceOptions.LIVE)
                    putJsonObject("delegation") { put("type", "client") }
                }
                if (options.omni) {
                    putJsonObject("audio") {
                        putJsonObject("input") {
                            putJsonObject("format") {
                                put("type", "pcm")
                                put("sample_rate", 16000)
                                put("sample_format", "s16le")
                                put("channels", 1)
                                put("packing", "interleaved")
                                put("channel_layout", "mono")
                            }
                        }
                        putJsonObject("output") {
                            putJsonObject("format") { put("type", "pcm"); put("sample_rate", 24000) }
                            put("voice", options.effectiveVoice)
                        }
                    }
                    putJsonObject("input_audio_transcription") { put("model", "qwen3-asr-flash-realtime") }
                } else {
                    put("voice", options.effectiveVoice)
                    put("input_audio_format", "pcm")
                    put("output_audio_format", "pcm")
                    if (!live) putJsonObject("input_audio_transcription") {}
                }
            }
        }
    }

    fun audio(pcm: ByteArray) = buildJsonObject {
        if (duplex) {
            put("event_type", "input.audio.append")
            put("data", Base64.encode(pcm))
        } else {
            put("type", if (live) "session.input_audio.append" else "input_audio_buffer.append")
            put("audio", Base64.encode(pcm))
        }
    }.toString()

    fun close() = event(if (duplex) "interaction.complete" else "session.close")
    private fun item(fields: JsonObjectBuilder.() -> Unit) =
        event(if (live) "session.item.create" else "conversation.item.create") { putJsonObject("item", fields) }

    fun text(value: String): String {
        check(acceptsText) { "Gemini Duplex 通话仅支持实时音频输入" }
        return item {
            put("type", "message")
            put("role", "user")
            putJsonArray("content") { add(buildJsonObject { put("type", "input_text"); put("text", value) }) }
        }
    }

    fun progress(id: String, status: String) = event("session.thinking.append") {
        put("delegation_id", id)
        put("content", status)
    }

    fun result(id: String, name: String, text: String, ok: Boolean) = when {
        duplex -> event("function_result") {
            put("call_id", id)
            put("name", name)
            put("result", text)
            put("is_error", !ok)
        }
        live && name == GeminiLiveProtocol.DELEGATION_TOOL_NAME -> event("session.commentary.append") {
            put("delegation_id", id)
            put("content", text)
            if (!ok) putJsonObject("error") { put("message", text) }
        }
        else -> item {
            put("type", "function_call_output")
            put("call_id", id)
            put("output", text)
        }
    }

    fun takePending(id: String): LiveCaption? {
        interim.remove(id)
        return captions.remove(id)
    }

    fun pending() = captions.values.toList()

    private fun caption(frame: JsonObject, type: String): GeminiLiveServerMessage? {
        val rawId = frame.string("transcript_id") ?: frame.string("item_id") ?: frame.string("turn_id").orEmpty()
        val user = if (duplex) {
            val source = frame.string("source") ?: sources[rawId] ?: return null
            if (rawId.isBlank() || source !in listOf("user", "model")) return null
            if (type.endsWith(".stop")) sources.remove(rawId) else sources[rawId] = source
            source == "user"
        } else type.startsWith("conversation.") || type == "session.input_transcript.delta"
        val id = (if (user) "user:" else "model:") + rawId
        if (id in completed) return null
        val last = captions[id]?.text.orEmpty()
        // Only the server's completed input transcript can authorize a DashScope command.
        val dashInput = !duplex && user
        val final = if (dashInput) type == "conversation.item.input_audio_transcription.completed"
            else type.endsWith(".done") || type.endsWith(".stop")
        val text = frame.string("text").orEmpty()
        val next = when {
            final && dashInput -> frame.string("transcript") ?: text
            final -> frame.string("transcript").orEmpty().ifEmpty { text.ifEmpty { last } }
            duplex && frame.string("transcription_type") == "interim" -> { interim.add(id); text }
            duplex -> if (interim.remove(id)) text else last + text
            frame["delta"] != null -> last + frame.string("delta").orEmpty()
            else -> text + frame.string("stash").orEmpty()
        }
        val caption = LiveCaption(user, id, next, final)
        if (final) {
            takePending(id)
            if (rawId.isNotBlank()) completed.add(id)
            if (dashInput && next.isBlank()) return null
        } else {
            if (next.isEmpty()) return null
            captions[id] = caption
        }
        return GeminiLiveServerMessage(caption = caption)
    }

    private fun tool(frame: JsonObject): GeminiLiveServerMessage? {
        val id = frame.string("call_id")?.takeIf(String::isNotBlank) ?: return null
        val name = frame.string("name") ?: return null
        return GeminiLiveServerMessage(functionCalls = listOf(GeminiLiveFunctionCall(id, name, frame.arguments())))
    }

    fun parse(raw: String, ready: Boolean): List<GeminiLiveServerMessage> {
        val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
        val events = (root["events"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: listOf(root)
        var connected = ready
        return events.mapNotNull { frame ->
            decode(frame, connected)?.also { if (it.setupComplete) connected = true }
        }
    }

    private fun decode(frame: JsonObject, ready: Boolean): GeminiLiveServerMessage? {
        val type = frame.string(if (duplex) "event_type" else "type") ?: return null
        when (type) {
            "session.created" -> if (!live && !updating && !ready) return GeminiLiveServerMessage(updateSession = true)
            "session.updated" -> if (updating) {
                updating = false
                return GeminiLiveServerMessage(setupComplete = true)
            }
            "interaction.connected" -> return GeminiLiveServerMessage(setupComplete = true)
            "interaction.completed", "interaction.cancelled", "session.closed" -> return GeminiLiveServerMessage(ended = true)
            "interaction.requires_reconnection" -> return GeminiLiveServerMessage(goAwayReceived = true)
            "error" -> {
                val detail = frame["error"] as? JsonObject ?: frame
                if (updating && !live && !retriedVad && dash?.semanticVad == true &&
                    listOf("semantic_vad", "smart_turn", "turn_detection", "unsupported_vad").any { detail.toString().contains(it, true) }
                ) {
                    retriedVad = true
                    return GeminiLiveServerMessage(updateSession = true)
                }
                return GeminiLiveServerMessage(errorMessage = detail.string("message") ?: "实时语音请求失败", errorCode = detail.string("code"))
            }
        }
        if (!ready) return null
        return when (type) {
            "input_audio_buffer.speech_started" -> GeminiLiveServerMessage(serverContent = GeminiLiveServerContent(interrupted = true))
            "output.audio.append", "response.audio.delta", "response.output_audio.delta", "session.output_audio.delta" -> {
                val data = frame.string(if (duplex) "data" else "delta") ?: return null
                val pcm = runCatching { Base64.decode(data) }.getOrNull() ?: return null
                if (pcm.isEmpty() || pcm.size % 2 != 0 || (duplex && pcm.all { it == 0.toByte() })) return null
                GeminiLiveServerMessage(serverContent = GeminiLiveServerContent(audioChunks = listOf(pcm)))
            }
            "output.transcript.start", "output.transcript.delta", "output.transcript.stop",
            "session.input_transcript.delta", "session.output_transcript.delta",
            "conversation.item.input_audio_transcription.delta", "conversation.item.input_audio_transcription.text",
            "conversation.item.input_audio_transcription.completed",
            "response.audio_transcript.delta", "response.audio_transcript.done",
            "response.output_audio_transcript.delta", "response.output_audio_transcript.done" -> caption(frame, type)
            "session.delegation.created" -> {
                val id = frame.string("delegation_id")?.takeIf(String::isNotBlank) ?: return null
                val messages = (frame["context"] as? JsonObject)?.get("messages") as? JsonArray
                val last = messages?.filterIsInstance<JsonObject>()?.lastOrNull { it.string("role") == "user" }
                val task = listOfNotNull(frame.string("summary"), frame.arguments()?.string("summary"), last?.string("content"))
                    .firstOrNull { it.isNotBlank() }.orEmpty()
                val call = GeminiLiveFunctionCall(id, GeminiLiveProtocol.DELEGATION_TOOL_NAME, buildJsonObject { put("prompt", task) })
                GeminiLiveServerMessage(functionCalls = listOf(call))
            }
            "function_call", "response.function_call_arguments.done" -> tool(frame)
            "session.event" -> {
                val inner = frame["event"] as? JsonObject ?: return null
                if (inner.string("type") == "response.function_call_arguments.done") return tool(inner)
                val item = inner["item"] as? JsonObject ?: return null
                if (item.string("type") == "function_call" && (item.string("status") == "completed" ||
                    inner.string("type") in listOf("output_item.done", "response.output_item.done"))) tool(item) else null
            }
            "response.done" -> if ((frame["response"] as? JsonObject)?.string("status") == "failed") {
                GeminiLiveServerMessage(errorMessage = "百炼实时语音回复失败")
            } else GeminiLiveServerMessage(interactionStatus = "IDLE")
            "interaction.status_update" -> when (frame.string("status")) {
                "failed" -> GeminiLiveServerMessage(errorMessage = "Duplex 会话失败")
                "cancelled", "completed" -> GeminiLiveServerMessage(ended = true)
                "idle" -> GeminiLiveServerMessage(interactionStatus = "IDLE")
                else -> null
            }
            else -> null
        }
    }
}
