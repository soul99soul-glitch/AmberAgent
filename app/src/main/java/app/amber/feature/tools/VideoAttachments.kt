package app.amber.feature.tools

import android.content.Context
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.mediaDisplayName
import app.amber.common.http.await
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.runtime.ExecutionPaths
import app.amber.feature.runtime.ExecutionPolicy
import app.amber.feature.runtime.ExecutionPolicyGate
import app.amber.feature.voice.CloudTtsClient
import app.amber.feature.voice.VoiceAsrMode
import app.amber.feature.voice.VoiceSettingsStore
import app.amber.feature.workspace.WorkspaceManager
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal class VideoRunPolicy(val policy: ExecutionPolicy) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VideoRunPolicy>
}

internal fun videoAttachmentPath(messages: List<UIMessage>, id: String): String? {
    for (message in messages.asReversed()) {
        if (message.role != MessageRole.USER) continue
        val matches = message.parts.mapNotNull { part ->
            val (url, name) = when (part) {
                is UIMessagePart.Video -> part.url to part.mediaDisplayName()
                is UIMessagePart.Audio -> part.url to part.mediaDisplayName()
                is UIMessagePart.Document -> part.url to part.fileName
                else -> return@mapNotNull null
            }
            url.takeIf { message.id.toString() == id || it == id || name.equals(id, ignoreCase = true) ||
                it.substringAfterLast('/').equals(id, ignoreCase = true) }
        }
        if (matches.isNotEmpty()) return matches.singleOrNull()
    }
    return null
}

internal class VideoAttachments(
    private val context: Context,
    private val workspace: WorkspaceManager,
    private val voice: VoiceSettingsStore,
    private val settings: SettingsAggregator,
    private val messages: (Uuid) -> List<UIMessage>,
) {
    private val lock = Mutex()

    suspend fun read(request: VideoRequest, chat: String): JsonObject = withContext(Dispatchers.IO) {
        val path = videoAttachmentPath(messages(Uuid.parse(chat)), checkNotNull(request.attachment))
            ?: return@withContext failedReport("请指定当前对话中一个音视频附件的文件名。", "local")
        val policy = currentCoroutineContext()[VideoRunPolicy]?.policy
        val source = SafeMediaSourceResolver(context, workspace).resolve(path, chat)
        policy?.allowedPathRoots?.let { roots ->
            val file = source.localFile?.canonicalPath ?: source.workspaceRelativePath?.let(ExecutionPaths::canonicalPath)
            if (file == null || roots.mapNotNull(ExecutionPaths::canonicalRoot).none { ExecutionPaths.isUnder(file, it) }) {
                return@withContext failedReport("此任务无权读取该附件。", "local")
            }
        }
        val cloud = cloudAsr(policy)
        val models = TinyAsrModels(context)
        val start = request.start ?: ((request.end ?: 60) - 60).coerceAtLeast(0)
        lock.withLock {
            transcribeVideo(request, cloud, models::installed,
                { language, pcm, length -> runTinyAsr(context, models.directory, language, pcm, length) },
                { consume -> decodeVideoAudio(context, source, start, request.end, consume) })
        }
    }

    private fun cloudAsr(policy: ExecutionPolicy?): CloudAsr? {
        val current = voice.current
        // Never turn an unrelated chat API key into permission to upload a recording.
        val providers = if (!current.cloudAsrLinkedProviderId.isNullOrBlank() || current.asrMode == VoiceAsrMode.CLOUD_OPENAI)
            settings.settingsFlow.value.providers else emptyList()
        val (base, key, model) = voice.resolvedCloudAsrConfiguration(providers)
        if (key == null && current.cloudAsrBaseUrl.isBlank()) return null
        val url = CloudTtsClient.httpEndpoint(base, "/audio/transcriptions") ?: return null
        if (policy != null && ExecutionPolicyGate.denialReason(TOOL_WATCH_VIDEO,
                buildJsonObject { put("url", url.toString()) }.toString(), policy, Json) != null) return null
        return CloudAsr(url, key, model)
    }
}

internal class AsrUnavailable : Exception()
internal class UnsafeTranscript : Exception()

internal typealias WindowConsumer = suspend (Int, ByteArray, Int) -> Unit
internal data class AudioCue(val second: Int, val text: String)

internal suspend fun transcribeVideo(
    request: VideoRequest,
    cloud: CloudAsr?,
    installed: suspend () -> Set<String>,
    local: suspend (String, ByteArray, Int) -> List<AudioCue>,
    decode: suspend (WindowConsumer) -> Unit,
): JsonObject {
    // Resolve once, only if local recognition is needed. Only verified packs may enter auto mode.
    suspend fun localLanguage(): String? {
        val languages = installed()
        return if (languages.isEmpty()) null else languages.singleOrNull() ?: "auto"
    }
    var language = if (cloud == null) localLanguage() ?: return failedReport(TINY_ASR_GUIDE, "local") else null
    val transcript = StringBuilder()
    val limitations = mutableListOf<String>()
    if (request.frames == true) limitations += "仅转写音轨，未提取画面。"
    decode { offset, bytes, length ->
        val remote = if (language == null) try {
            checkNotNull(cloud).transcribe(bytes, length)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            language = localLanguage() ?: throw AsrUnavailable()
            limitations += "云端转写未完成，已切换到本机。"
            null
        } else null
        val cues = remote ?: local(checkNotNull(language), bytes, length)
        for (cue in cues) {
            if (cue.text.isBlank()) continue
            if (hasVideoCredentials(JsonPrimitive(cue.text))) throw UnsafeTranscript()
            check(transcript.length + cue.text.length <= 1_048_576)
            val sec = offset + cue.second
            transcript.append(String.format(Locale.ROOT, "[%02d:%02d] ", sec / 60, sec % 60))
                .append(cue.text.trim().replace('\n', ' ')).append('\n')
        }
    }
    val raw = buildJsonObject {
        put("ok", transcript.isNotBlank())
        put("transcript_excerpt", transcript.toString().trimEnd())
        put("evidence", buildJsonArray { if (transcript.isNotBlank()) add("asr") })
        if (transcript.isBlank()) put("error", "未在该时段识别到语音。")
        put("limitations", buildJsonArray { limitations.forEach(::add) })
    }
    return videoReport(raw, request, null)
}

internal class CloudAsr(private val url: HttpUrl, private val key: String?, private val model: String) {
    suspend fun transcribe(bytes: ByteArray, length: Int): List<AudioCue> {
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(length - 8).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(1).putInt(PCM_RATE).putInt(PCM_RATE * 2).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(length - WAV_HEADER)
        }
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("file", "audio.wav", bytes.toRequestBody("audio/wav".toMediaType(), 0, length))
            .build()
        val request = Request.Builder().url(url).post(form)
            .apply { if (!key.isNullOrBlank()) header("Authorization", "Bearer $key") }.build()
        return client.newCall(request).await().use { response ->
            check(response.isSuccessful && !response.body.source().request(1024L * 1024))
            val field = Json.parseToJsonElement(response.body.string()).jsonObject["text"]
            check(field is JsonPrimitive && field.isString) { "Invalid ASR text" }
            val text = field.content
            if (text.isBlank()) return@use emptyList()
            check(key.isNullOrEmpty() || !text.contains(key))
            listOf(AudioCue(0, text))
        }
    }

    private companion object {
        // Keep multipart boundaries and avoid recording the request body in the app's HTTP history.
        val client = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(90, TimeUnit.SECONDS).build()
    }
}

private suspend fun runTinyAsr(context: Context, models: File, language: String, pcm: ByteArray, length: Int): List<AudioCue> {
    val binary = File(context.applicationInfo.nativeLibraryDir, "libtinyasr.so")
    val output = File.createTempFile("tinyasr", ".json", context.cacheDir)
    try {
        val process = ProcessBuilder(binary.path, models.path, language, "--json")
            .redirectOutput(output).redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
        try {
            process.outputStream.use { it.write(pcm, WAV_HEADER, length - WAV_HEADER) }
            while (process.isAlive) delay(50)
            check(process.exitValue() == 0 && output.length() in 1..1_048_576)
            return Json.parseToJsonElement(output.readText()).jsonArray.map { item ->
                AudioCue(item.jsonObject.getValue("start").jsonPrimitive.double.toInt(),
                    item.jsonObject.getValue("text").jsonPrimitive.content)
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    } finally {
        output.delete()
    }
}
