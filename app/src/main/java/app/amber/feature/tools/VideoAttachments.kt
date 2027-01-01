package app.amber.feature.tools

import android.content.Context
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.mediaDisplayName
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.runtime.ExecutionPaths
import app.amber.feature.runtime.ExecutionPolicy
import app.amber.feature.voice.MediaAsrMode
import app.amber.feature.voice.VoiceSettingsStore
import app.amber.feature.workspace.WorkspaceManager
import java.io.File
import java.util.Locale
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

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
        val start = request.start ?: ((request.end ?: 60) - 60).coerceAtLeast(0)
        lock.withLock {
            withVideoExtractor(context, source) { extractor ->
                val subtitles = extractor.subtitles(start, request.end)
                if (subtitles.isNotEmpty()) {
                    val transcript = StringBuilder()
                    subtitles.forEach { transcript.appendCue(0, it) }
                    return@withVideoExtractor videoReport(buildJsonObject {
                        put("ok", true)
                        put("evidence", buildJsonArray { add("subtitles") })
                        put("transcript_excerpt", transcript.toString().trimEnd())
                        if (request.frames == true) put("limitations", buildJsonArray { add("仅读取字幕，未提取画面。") })
                    }, request, null)
                }
                val models by lazy { TinyAsrModels(context) }
                transcribeVideo(request, voice.current.mediaAsrMode,
                    { voice.videoOnlineAsr(settings.settingsFlow.value.providers, policy) },
                    { models.installed() },
                    { language, pcm, length -> runTinyAsr(context, models.directory, language, pcm, length) },
                    { consume -> decodeVideoAudio(extractor, start, request.end, consume) })
            }
        }
    }
}

internal class AsrUnavailable : Exception()
internal class UnsafeTranscript : Exception()

internal typealias WindowConsumer = suspend (Int, ByteArray, Int) -> Unit
internal data class AudioCue(val second: Int, val text: String)

private fun StringBuilder.appendCue(offset: Int, cue: AudioCue) {
    if (cue.text.isBlank()) return
    if (hasVideoCredentials(JsonPrimitive(cue.text))) throw UnsafeTranscript()
    check(length + cue.text.length <= 1_048_576)
    val sec = offset + cue.second
    append(String.format(Locale.ROOT, "[%02d:%02d] ", sec / 60, sec % 60))
        .append(cue.text.trim().replace('\n', ' ')).append('\n')
}

internal suspend fun transcribeVideo(
    request: VideoRequest,
    mode: MediaAsrMode,
    online: () -> List<VideoAsr>,
    installed: suspend () -> Set<String>,
    local: suspend (String, ByteArray, Int) -> List<AudioCue>,
    decode: suspend (WindowConsumer) -> Unit,
): JsonObject {
    // Resolve each group only when reached. A failed engine stays out for later windows.
    val tiny: suspend () -> List<VideoAsr> = {
        val languages = try {
            installed()
        } catch (_: java.io.IOException) {
            emptySet()
        }
        if (languages.isEmpty()) emptyList() else {
            val language = languages.singleOrNull() ?: "auto"
            listOf(VideoAsr("tinyasr") { bytes, length -> local(language, bytes, length) })
        }
    }
    val remote: suspend () -> List<VideoAsr> = { online() }
    val groups = when (mode) {
        MediaAsrMode.ONLINE_FIRST -> listOf(remote, tiny)
        MediaAsrMode.LOCAL_FIRST -> listOf(tiny, remote)
        MediaAsrMode.LOCAL_ONLY -> listOf(tiny)
    }.iterator()
    val sources = ArrayDeque<VideoAsr>()
    suspend fun next(): VideoAsr? {
        while (sources.isEmpty() && groups.hasNext()) {
            val resolve = groups.next()
            sources.addAll(resolve())
        }
        return sources.removeFirstOrNull()
    }
    var engine = next() ?: return failedReport(TINY_ASR_GUIDE, "local")
    val used = linkedSetOf<String>()
    val transcript = StringBuilder()
    val limitations = mutableListOf<String>()
    if (request.frames == true) limitations += "仅转写音轨，未提取画面。"
    decode { offset, bytes, length ->
        while (true) {
            val cues = try {
                engine.transcribe(bytes, length)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                engine = next() ?: throw AsrUnavailable()
                if (engine.source == "tinyasr") limitations += "云端转写未完成，已切换到本机。"
                continue
            }
            if (cues.any { it.text.isNotBlank() }) used += engine.source
            cues.forEach { transcript.appendCue(offset, it) }
            break
        }
    }
    val raw = buildJsonObject {
        put("ok", transcript.isNotBlank())
        put("transcript_excerpt", transcript.toString().trimEnd())
        put("evidence", buildJsonArray { if (transcript.isNotBlank()) add("asr") })
        if (used.isNotEmpty()) put("asr_source", used.joinToString(","))
        if (transcript.isBlank()) put("error", "未在该时段识别到语音。")
        put("limitations", buildJsonArray { limitations.forEach(::add) })
    }
    return videoReport(raw, request, null)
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
