package app.amber.core.automation

import android.content.Context
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isVirtualScreenHandoffTrigger
import app.amber.ai.ui.isVoiceDelegationTrigger
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val captureName = Regex("""virtual-screen--?\d+\.jpg""")
private const val LEGACY_MARKER = ".ref"
internal val screenCaptureLifetimeMs = TimeUnit.DAYS.toMillis(7)

internal fun List<UIMessagePart>.screenReceipt(): JsonObject? {
    val text = filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text ?: return null
    return runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
}

internal fun JsonObject.stringField(key: String) = (this[key] as? JsonPrimitive)?.content

/** The matching local image and the capture receipt must both come from the screenshot tool. */
internal fun processCaptureFile(toolName: String, output: List<UIMessagePart>): File? {
    if (toolName != "screen_screenshot") return null
    val receipt = output.screenReceipt() ?: return null
    if (receipt.stringField("display_mode") != "virtual" || receipt.stringField("status") != "captured") return null
    val file = receipt.stringField("path")?.let(::File) ?: return null
    if (!file.isAbsolute || !captureName.matches(file.name)) return null
    if (file.parentFile?.name != "cache" && file.parentFile?.parentFile?.name != "screen-process") return null
    return file.takeIf {
        output.filterIsInstance<UIMessagePart.Image>().any { image -> image.url.localImageFile() == file }
    }
}

internal fun String.localImageFile(): File? =
    if (startsWith("file:")) runCatching { File(URI(this)) }.getOrNull() else null

private val MAIN_CHAT_VISIBLE_MEDIA_TOOLS = setOf("send_to_chat", "generate_image")

internal fun UIMessagePart.Tool.isVisibleMainChatMediaDelivery(): Boolean =
    isExecuted &&
        !isPending &&
        approvalState !is app.amber.ai.ui.ToolApprovalState.Denied &&
        when {
            toolName in MAIN_CHAT_VISIBLE_MEDIA_TOOLS -> output.any {
                it is UIMessagePart.Image ||
                    it is UIMessagePart.Video ||
                    it is UIMessagePart.Audio ||
                    it is UIMessagePart.Document
            }
            toolName == "device_call" || toolName == "relay_receive_item" -> output.any {
                it is UIMessagePart.Image && it.url.isNotBlank()
            }
            else -> false
        }

/** Keep the full tool transcript in storage for approvals, resumption and the run detail. */
internal fun UIMessage.mainChatScreenProjection(showPending: Boolean): UIMessage? {
    if (isVoiceDelegationTrigger) {
        return null
    }
    if (isVirtualScreenHandoffTrigger) {
        if (showPending) return null
        val handoff = annotations.filterIsInstance<UIMessageAnnotation.VirtualScreenHandoff>().lastOrNull()
        val label = handoff?.title?.trim().orEmpty().ifBlank { "后台任务" }
        val statusText = if (handoff?.outcome == "failed") "失败" else "完成"
        return copy(parts = listOf(UIMessagePart.Text("后台虚拟屏任务「$label」已$statusText。")))
    }
    if (virtualScreenRunId == null) return this
    val pending = parts.filterIsInstance<UIMessagePart.Tool>().filter { it.isPending }
    val deliveredMediaTools = parts.filterIsInstance<UIMessagePart.Tool>().filter { it.isVisibleMainChatMediaDelivery() }
    if (pending.isNotEmpty()) {
        return if (showPending) copy(parts = deliveredMediaTools + pending) else deliveredMediaTools.takeIf { it.isNotEmpty() }?.let { copy(parts = it) }
    }
    if (annotations.any { it is UIMessageAnnotation.GenerationInterrupted }) {
        return if (deliveredMediaTools.isNotEmpty()) copy(parts = deliveredMediaTools) else copy(parts = emptyList())
    }
    if (!virtualScreenResult) {
        return deliveredMediaTools.takeIf { it.isNotEmpty() }?.let { copy(parts = it) }
    }
    val answer = parts.drop(parts.indexOfLast { it is UIMessagePart.Tool } + 1)
        .filterNot { it is UIMessagePart.Reasoning }
    val projected = deliveredMediaTools + answer
    return if (projected.isEmpty()) null else copy(parts = projected)
}

internal data class ProcessFrame(val source: File, val image: File, val saved: Boolean)

/** New frames live under their host run. A legacy marker enrolls an existing cache file
 * in that run's retention without moving it or changing its conversation URL. */
class ScreenProcessCaptures internal constructor(
    private val runs: File,
    private val saved: File,
    private val cache: File,
) {
    constructor(context: Context) : this(
        File(context.noBackupFilesDir, "screen-process"),
        File(context.filesDir, "saved-screen-captures"),
        context.cacheDir,
    )

    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val savedChanges = MutableStateFlow(0L)
    val savedRevision = savedChanges.asStateFlow()

    private fun runFolder(id: String) = File(runs, UUID.nameUUIDFromBytes(id.toByteArray()).toString())

    @Synchronized
    fun capture(runId: String, bytes: ByteArray): File {
        val dir = runFolder(runId)
        dir.mkdirs()
        val file = File.createTempFile("virtual-screen-", ".jpg", dir)
        try {
            file.writeBytes(bytes)
        } catch (error: IOException) {
            file.delete()
            throw error
        }
        changes.value++
        return file
    }

    fun isLegacy(file: File) = file.parentFile == cache && captureName.matches(file.name)

    private fun marker(dir: File, source: File) = File(dir, source.name + LEGACY_MARKER)

    @Synchronized
    fun needsMigration(runId: String, file: File): Boolean =
        isLegacy(file) && file.isFile && !marker(runFolder(runId), file).exists()

    @Synchronized
    fun migrate(legacy: Map<File, String>) {
        try {
            for ((source, runId) in legacy) {
                if (!needsMigration(runId, source)) continue
                val dir = runFolder(runId)
                dir.mkdirs()
                marker(dir, source).createNewFile()
            }
        } finally {
            changes.value++
        }
    }

    private fun savedCopy(source: File): File {
        val parent = source.parentFile
        require(captureName.matches(source.name) && (isLegacy(source) || parent?.parentFile == runs))
        val group = if (isLegacy(source)) "legacy" else requireNotNull(parent).name
        return File(File(saved, group), source.name)
    }

    @Synchronized
    fun save(source: File) {
        val dest = savedCopy(source)
        if (dest.isFile) return
        dest.parentFile!!.mkdirs()
        val temp = File.createTempFile("saving-", ".tmp", dest.parentFile)
        try {
            source.copyTo(temp, overwrite = true)
            if (!temp.renameTo(dest)) throw IOException("Could not save screenshot")
            savedChanges.value++
            changes.value++
        } finally {
            temp.delete()
        }
    }

    @Synchronized
    fun savedImages(): Map<File, File> = buildMap {
        for (group in saved.listFiles().orEmpty()) {
            val parent = if (group.name == "legacy") cache else File(runs, group.name)
            for (file in group.listFiles().orEmpty()) {
                if (captureName.matches(file.name)) put(File(parent, file.name), file)
            }
        }
    }

    @Synchronized
    internal fun frames(runId: String?, source: File?, now: Long = System.currentTimeMillis()): List<ProcessFrame> {
        val dir = when {
            runId != null -> runFolder(runId)
            source == null -> return emptyList()
            source.parentFile?.parentFile == runs -> source.parentFile
            isLegacy(source) -> runs.listFiles()?.firstOrNull { marker(it, source).isFile }
            else -> return emptyList()
        }
        val sources = dir?.listFiles().orEmpty().mapNotNull { entry ->
            if (entry.lastModified() <= now - screenCaptureLifetimeMs) return@mapNotNull null
            val name = entry.name.removeSuffix(LEGACY_MARKER)
            if (!captureName.matches(name)) return@mapNotNull null
            if (entry.name == name) entry else File(cache, name)
        }
        val visible = if (dir == null && source != null) listOf(source) else sources
        return visible.mapNotNull { original ->
            val pin = savedCopy(original).takeIf(File::isFile)
            val image = pin ?: original.takeIf(File::isFile) ?: return@mapNotNull null
            ProcessFrame(original, image, pin != null)
        }.sortedBy { it.source.lastModified() }
    }

    @Synchronized
    fun prune(now: Long = System.currentTimeMillis()) {
        var changed = false
        for (group in runs.listFiles().orEmpty()) {
            for (entry in group.listFiles().orEmpty()) {
                if (entry.lastModified() > now - screenCaptureLifetimeMs) continue
                val name = entry.name.removeSuffix(LEGACY_MARKER)
                if (!captureName.matches(name)) continue
                if (entry.name != name) {
                    val old = File(cache, name)
                    if (old.exists() && !old.delete()) continue
                }
                if (entry.delete()) changed = true
            }
            if (group.list()?.isEmpty() == true) group.delete()
        }
        if (changed) changes.value++
    }
}
