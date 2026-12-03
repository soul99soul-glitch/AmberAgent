package app.amber.feature.tools

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.serialization.json.put
import app.amber.ai.core.Tool
import app.amber.feature.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

fun createShareTextTool(context: Context, deps: SystemAccessDeps): Tool = Tool(
    name = "share_text",
    description = "Open Android share sheet with plain text. Requires approval because it sends data outside AmberAgent.",
    parameters = {
        obj(
            "text" to accessStringProp("Text to share."),
            "title" to accessStringProp("Optional chooser title."),
            required = listOf("text")
        )
    },
    needsApproval = true,
    allowsAutoApproval = false,
    execute = { input ->
        deps.trackSystemTool("share_text", "分享文本", "apps", input.safePreview()) {
            val intent = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, input.requiredString("text"))
            val chooser = Intent.createChooser(intent, input.string("title") ?: "Share from AmberAgent")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            textJson { put("success", true) }
        }
    }
)

fun createShareFileTool(
    context: Context,
    workspaceManager: WorkspaceManager,
    deps: SystemAccessDeps,
    conversationId: String? = null,
): Tool {
    val resolver = SafeMediaSourceResolver(context, workspaceManager)
    return Tool(
        name = "share_file",
        description = "Share a file or image through the Android share sheet (e.g. send to WeChat, save to Drive). " +
            "Supports /workspace files, virtual/physical screen captures, chat media/images, WebView screenshots, " +
            "and MediaStore content:// URIs. " +
            "Use only when the user explicitly asks to share/send/export/forward the file to another app or person. " +
            "To show an image or file inside the current Amber chat timeline, use send_to_chat instead.",
        parameters = {
            obj(
                "path" to accessStringProp("File/image path (/workspace relative path, absolute capture/chat path, file:// URI, or content://media/... URI)."),
                "title" to accessStringProp("Optional chooser title."),
                required = listOf("path")
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        execute = { input ->
            deps.trackSystemTool("share_file", "分享文件", "apps", input.safePreview()) {
                val path = input.requiredString("path")
                val resolved = resolver.resolve(path, conversationId)
                val file = cacheResolvedFileForSharing(context, resolved)
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                val mime = resolved.mimeType
                val intent = Intent(Intent.ACTION_SEND)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val chooser = Intent.createChooser(intent, input.string("title") ?: "Share from AmberAgent")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
                textJson {
                    put("success", true)
                    put("path", path)
                    put("source_kind", resolved.sourceKind.wireName)
                    put("name", resolved.displayName)
                    put("mime_type", mime)
                    put("size_bytes", file.length())
                }
            }
        }
    )
}

suspend fun cacheResolvedFileForSharing(
    context: Context,
    resolved: ResolvedMediaSource,
): File = withContext(Dispatchers.IO) {
    val safeName = SafeMediaSourceResolver.ensureExtension(resolved.displayName, resolved.mimeType)
    val dir = File(context.cacheDir, "agent-share/${UUID.randomUUID()}").apply { mkdirs() }
    val file = File(dir, safeName)
    try {
        file.outputStream().use { resolved.copyTo(it, MAX_SHARE_FILE_BYTES) }
        file
    } catch (error: Throwable) {
        file.delete()
        dir.delete()
        throw error
    }
}

private const val MAX_SHARE_FILE_BYTES = 128L * 1024 * 1024
