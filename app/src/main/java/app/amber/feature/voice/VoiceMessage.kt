package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.feature.tools.MEDIA_PLAYBACK
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.tools.SEND_VOICE_MESSAGE
import java.io.File
import java.util.UUID
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal data class VoiceClip(val text: String, val seconds: Int, val waveform: List<Float> = emptyList()) {
    fun history() = "[语音消息 ${seconds}s] $text"
    fun metadata() = buildJsonObject {
        put("kind", "voice_message")
        put("durationSeconds", seconds)
        put("transcript", text)
        put("listened", false)
        if (waveform.isNotEmpty()) putJsonArray("waveform") { waveform.forEach { add(it) } }
    }
}

internal fun UIMessagePart.Audio.voiceClip(): VoiceClip? {
    val data = metadata ?: return null
    if ((data["kind"] as? JsonPrimitive)?.content != "voice_message") return null
    val seconds = (data["durationSeconds"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..60 } ?: return null
    val text = (data["transcript"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    val wave = (data["waveform"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.floatOrNull }
        ?.takeIf { it.size in 24..32 && it.all { value -> value in .05f..1f } }
    return VoiceClip(text, seconds, wave.orEmpty())
}

private val speechWords = Regex("""\p{IsLatin}+(?:['’]\p{IsLatin}+)*|[\p{L}\p{N}]""")

internal fun fitsVoiceBudget(text: String, speed: Double): Boolean {
    if (text.length !in 1..2000) return false
    // Same units as Cloud DialogueVoiceMessage, adjusted for the selected reading rate.
    val units = speechWords.findAll(text).sumOf {
        if (Character.UnicodeScript.of(it.value.codePointAt(0)) == Character.UnicodeScript.LATIN)
            12 * ((it.value.length + 15) / 16) else 7
    }
    return units > 0 && units <= 1680 * speed.coerceIn(.5, 2.0)
}

internal fun voiceSeconds(ms: Long): Int? = if (ms in 1..60000) ((ms + 999) / 1000).toInt() else null

private fun File.seconds(): Int? {
    val reader = MediaMetadataRetriever()
    return try {
        reader.setDataSource(absolutePath)
        reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let(::voiceSeconds)
    } finally {
        reader.release()
    }
}

internal suspend fun <T> voiceOrNull(block: suspend () -> T): T? = try {
    block()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    null
}

internal fun latestVoice(messages: List<UIMessage>): UIMessagePart.Audio? = messages.asReversed()
    .asSequence().filter { it.role == MessageRole.ASSISTANT }
    .flatMap { it.parts.asReversed().asSequence() }
    .filterIsInstance<UIMessagePart.Audio>()
    .firstOrNull { it.voiceClip() != null }

class VoiceMessageService(
    private val context: Context,
    private val files: FilesManager,
    private val voice: VoiceSettingsStore,
    private val settings: SettingsAggregator,
    private val cloud: CloudTtsSynthesizer,
    internal val readout: VoiceReadout,
) {
    private val cacheLock = Mutex()

    internal fun playbackTool(messages: () -> List<UIMessage>) = Tool(
        name = MEDIA_PLAYBACK,
        description = "应用户要求重播当前对话最近一条助手语音。使用 play 和 voice，无需 URL，不要重新发送。加载中不代表已播放。",
        parameters = { InputSchema.Obj(buildJsonObject {
            putJsonObject("action") { put("type", "string"); putJsonArray("enum") { add("play") } }
            putJsonObject("media_type") { put("type", "string"); putJsonArray("enum") { add("voice") } }
        }, required = listOf("action", "media_type")) },
        execute = { input ->
            val args = input as? JsonObject
            val result = when {
                args?.get("action") != JsonPrimitive("play") || args["media_type"] != JsonPrimitive("voice") ->
                    "仅支持 play 和 voice。"
                else -> {
                    val part = latestVoice(messages())
                    when {
                        part == null -> "当前对话没有可重播的语音。"
                        Uri.parse(part.url).scheme != "file" -> "语音文件不在本机。"
                        else -> withContext(Dispatchers.Main.immediate) {
                            if (VoiceCallRuntimeRegistry.hasActiveCall) "通话中无法重播。"
                            else if (VoiceClipPlayback(context, part.url) {}.play()) "语音加载中。"
                            else "语音暂时无法播放。"
                        }
                    }
                }
            }
            listOf(UIMessagePart.Text(result))
        },
    )

    fun tool(conversation: Uuid) = Tool(
        name = SEND_VOICE_MESSAGE,
        description = "想亲口说几句、哄一哄、叫人、提醒或表达温度时可主动发一条语音，最长60秒。口语化，自然停顿，不念 Markdown、列表或代码。查资料和长文用文字。可先补一句短文字，成功后按设置自动播报，单独发送成功默认结束本轮，若发完仍需继续工作请设 continue_after_send=true，不重复原文。重播请用 media_playback。",
        parameters = { InputSchema.Obj(buildJsonObject {
            putJsonObject("text") { put("type", "string") }
            putJsonObject("continue_after_send") {
                put("type", "boolean")
                put("default", false)
            }
        }, required = listOf("text")) },
        execute = { input ->
            val text = (input.jsonObject["text"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            val profile = voice.activeTtsProfile()
            when {
                !fitsVoiceBudget(text, profile.clampedSpeed) ->
                    listOf(UIMessagePart.Text("语音未发送，内容为空或预计超过60秒，请精简或改发文字。"))
                else -> {
                    val audio = voiceOrNull { synthesize(conversation, text, null) }
                    listOf(audio ?: UIMessagePart.Text("语音未发送，朗读服务未配置、合成失败或实际超过60秒，请改发文字。"))
                }
            }
        },
    )

    suspend fun receive(conversation: Uuid, key: String, text: String, attachment: UIMessagePart.Audio?): UIMessagePart.Audio? =
        withContext(Dispatchers.IO) {
            if (attachment != null) {
                val file = File(Uri.parse(attachment.url).path ?: return@withContext null)
                val seconds = file.seconds() ?: return@withContext null
                attachment.copy(metadata = VoiceClip(text, seconds).metadata())
            } else cacheLock.withLock { synthesize(conversation, text, key) }
        }

    private suspend fun synthesize(conversation: Uuid, text: String, key: String?): UIMessagePart.Audio? =
        withContext(Dispatchers.IO) {
            val dir = files.getChatMediaDir(conversation)
            val id = key?.let { UUID.nameUUIDFromBytes(it.toByteArray()) } ?: UUID.randomUUID()
            val profile = voice.activeTtsProfile()
            val system = profile.provider == TtsProviderKind.SYSTEM
            val target = listOf("wav", "mp3").map { File(dir, "voice-$id.$it") }.firstOrNull { it.isFile }
                ?: File(dir, "voice-$id." + if (system) "wav" else "mp3")
            val seconds = if (target.isFile) target.seconds() else {
                if (!fitsVoiceBudget(text, profile.clampedSpeed)) return@withContext null
                val temp = File.createTempFile("voice-", ".tmp", dir)
                try {
                    if (system) {
                        if (!systemSpeech(text, profile.clampedSpeed.toFloat(), temp)) return@withContext null
                    } else {
                        val providers = settings.settingsFlow.first().providers
                        val apiKey = voice.resolvedTtsApiKey(profile, providers)?.takeIf { it.isNotBlank() }
                            ?: return@withContext null
                        temp.writeBytes(cloud.synthesize(text, profile, apiKey, voice.resolvedTtsBaseUrl(profile, providers)).bytes)
                    }
                    val measured = temp.seconds() ?: return@withContext null
                    files.publishChatMediaFile(temp, target)
                    measured
                } finally {
                    temp.delete()
                }
            }
            seconds?.let {
                UIMessagePart.Audio(Uri.fromFile(target).toString(), target.name,
                    if (target.extension == "wav") "audio/wav" else "audio/mpeg", VoiceClip(text, it).metadata())
            }
        }

    private suspend fun systemSpeech(text: String, speed: Float, file: File): Boolean {
        val ready = CompletableDeferred<Int>()
        val engine = TextToSpeech(context.applicationContext) { ready.complete(it) }
        return try {
            withTimeoutOrNull(60000) {
                if (ready.await() != TextToSpeech.SUCCESS) return@withTimeoutOrNull false
                val result = SystemSpeechResult("voice-message")
                engine.setOnUtteranceProgressListener(result)
                engine.setSpeechRate(speed)
                result.submitted(engine.synthesizeToFile(text, Bundle(), file, result.id))
                result.done.await()
            } == true
        } finally {
            engine.shutdown()
        }
    }
}
