package app.amber.feature.tools

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import app.amber.feature.workspace.WorkspaceManager
import app.amber.feature.workspace.WorkspacePaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

enum class MediaSourceKind(val wireName: String) {
    VIRTUAL_SCREEN_CAPTURE("virtual_screen_capture"),
    PHYSICAL_SCREEN_CAPTURE("physical_screen_capture"),
    WEBVIEW_SCREENSHOT("webview_screenshot"),
    CHAT_IMAGE("chat_image"),
    CHAT_MEDIA("chat_media"),
    CHAT_UPLOAD("chat_upload"),
    WORKSPACE_FILE("workspace_file"),
    SYSTEM_MEDIA("system_media"),
}

data class ResolvedMediaSource(
    val rawInput: String,
    val sourceKind: MediaSourceKind,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long?,
    val localFile: File? = null,
    val contentUri: Uri? = null,
    val workspaceRelativePath: String? = null,
    private val streamOpener: () -> InputStream,
) {
    val isImage: Boolean get() = mimeType.startsWith("image/", ignoreCase = true)
    val isVideo: Boolean get() = mimeType.startsWith("video/", ignoreCase = true)
    val isAudio: Boolean get() = mimeType.startsWith("audio/", ignoreCase = true)

    suspend fun readBytesCapped(maxBytes: Int): ByteArray = withContext(Dispatchers.IO) {
        ByteArrayOutputStream().use { output ->
            copyTo(output, maxBytes.toLong())
            output.toByteArray()
        }
    }

    fun openInputStream(): InputStream = streamOpener()

    fun requireSizeWithin(maxBytes: Long) {
        require(sizeBytes == null || sizeBytes <= maxBytes) {
            "File '$displayName' exceeds the $maxBytes byte limit"
        }
    }

    suspend fun copyTo(output: OutputStream, maxBytes: Long): Long {
        require(maxBytes > 0)
        requireSizeWithin(maxBytes)
        val coroutine = currentCoroutineContext()
        return openInputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                coroutine.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                require(total <= maxBytes - read) {
                    "File '$displayName' exceeds the $maxBytes byte limit"
                }
                output.write(buffer, 0, read)
                total += read
            }
            total
        }
    }
}

/**
 * Unified allow-list source resolver for media and files across screenshots,
 * chat media, WebView captures, SAF workspace files, and MediaStore URIs.
 *
 * Strictly default-deny: every local path is canonicalized and checked against
 * explicit safe roots so private databases, SharedPreferences, DataStore, and
 * keystore directories can never be read or escaped via `..` / symlinks.
 */
class SafeMediaSourceResolver(
    private val filesDir: File,
    private val noBackupFilesDir: File,
    private val cacheDir: File,
    private val packageName: String,
    private val workspaceManager: WorkspaceManager?,
    private val contentResolverProvider: (() -> android.content.ContentResolver)?,
) {
    constructor(
        context: Context,
        workspaceManager: WorkspaceManager?,
    ) : this(
        filesDir = context.filesDir,
        noBackupFilesDir = context.noBackupFilesDir,
        cacheDir = context.cacheDir,
        packageName = context.packageName,
        workspaceManager = workspaceManager,
        contentResolverProvider = { context.contentResolver },
    )

    suspend fun resolve(
        rawPath: String,
        conversationId: String? = null,
    ): ResolvedMediaSource = withContext(Dispatchers.IO) {
        val trimmed = rawPath.trim()
        require(trimmed.isNotEmpty()) { "path is required and must not be blank" }

        when {
            trimmed.startsWith("content://", ignoreCase = true) -> resolveContentUri(trimmed)
            trimmed.startsWith("file:", ignoreCase = true) -> {
                val file = parseFileUri(trimmed)
                    ?: throw SecurityException("Invalid file URI: $trimmed")
                resolveLocalFile(trimmed, file, conversationId)
            }
            trimmed.startsWith("/workspace/") || trimmed == "/workspace" -> resolveWorkspaceFile(trimmed)
            trimmed.startsWith("/") -> {
                resolveLocalFile(trimmed, File(trimmed), conversationId)
            }
            else -> {
                resolveWorkspaceFile(trimmed)
            }
        }
    }

    /**
     * Checks whether [file] falls strictly within an allow-listed local root.
     * Returns the matched [MediaSourceKind] or null when denied.
     */
    fun classifyAllowedLocalFile(
        file: File,
        conversationId: String? = null,
    ): MediaSourceKind? {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (isExplicitlyForbiddenPath(canonical)) return null

        val canonicalFiles = runCatching { filesDir.canonicalFile }.getOrNull() ?: return null
        val canonicalNoBackup = runCatching { noBackupFilesDir.canonicalFile }.getOrNull() ?: return null
        val canonicalCache = runCatching { cacheDir.canonicalFile }.getOrNull() ?: return null

        // 1. Virtual screen captures:
        //    - noBackupFilesDir/screen-process/<run>/virtual-screen-*.jpg
        //    - filesDir/saved-screen-captures/<group>/virtual-screen-*.jpg
        //    - cacheDir/virtual-screen-*.jpg (legacy direct cache capture only)
        val screenProcessRoot = File(canonicalNoBackup, "screen-process")
        if (isInsideDirectory(canonical, screenProcessRoot) && VIRTUAL_SCREEN_FILE_REGEX.matches(canonical.name)) {
            return MediaSourceKind.VIRTUAL_SCREEN_CAPTURE
        }
        val savedCapturesRoot = File(canonicalFiles, "saved-screen-captures")
        if (isInsideDirectory(canonical, savedCapturesRoot) && VIRTUAL_SCREEN_FILE_REGEX.matches(canonical.name)) {
            return MediaSourceKind.VIRTUAL_SCREEN_CAPTURE
        }
        if (canonical.parentFile == canonicalCache && VIRTUAL_SCREEN_FILE_REGEX.matches(canonical.name)) {
            return MediaSourceKind.VIRTUAL_SCREEN_CAPTURE
        }

        // 2. Physical screen captures:
        val physicalCaptureRoots = listOf(
            File(canonicalFiles, "amberagent/artifacts/screenshots"),
            File(canonicalFiles, "screen_captures"),
            File(canonicalCache, "screen_captures"),
        )
        if (physicalCaptureRoots.any { isInsideDirectory(canonical, it) }) {
            return MediaSourceKind.PHYSICAL_SCREEN_CAPTURE
        }

        // 3. WebView / WebMount screenshots:
        val webViewRoots = listOf(
            File(canonicalCache, WEBVIEW_SCREENSHOT_DIR),
            File(canonicalCache, "webview_screenshots"),
        )
        if (webViewRoots.any { isInsideDirectory(canonical, it) }) {
            return MediaSourceKind.WEBVIEW_SCREENSHOT
        }

        // 4. Conversation-scoped chat images & chat media:
        val chatImagesRoot = File(canonicalFiles, "chat_images")
        if (isInsideConversationScopedDir(canonical, chatImagesRoot, conversationId)) {
            val sentMedia = File(chatImagesRoot, "$conversationId/chat_media")
            return if (isInsideDirectory(canonical, sentMedia)) MediaSourceKind.CHAT_MEDIA else MediaSourceKind.CHAT_IMAGE
        }
        val chatMediaRoot = File(canonicalFiles, "chat_media")
        if (isInsideConversationScopedDir(canonical, chatMediaRoot, conversationId)) {
            return MediaSourceKind.CHAT_MEDIA
        }

        // 5. Global generated images & user uploads:
        val globalImagesRoot = File(canonicalFiles, "images")
        if (isInsideDirectory(canonical, globalImagesRoot)) {
            return MediaSourceKind.CHAT_IMAGE
        }
        val uploadRoot = File(canonicalFiles, "upload")
        if (isInsideDirectory(canonical, uploadRoot)) {
            return MediaSourceKind.CHAT_UPLOAD
        }

        // 6. Workspace mirror under filesDir:
        val workspaceMirrorRoot = File(canonicalFiles, "amberagent/workspace-mirror")
        if (isInsideDirectory(canonical, workspaceMirrorRoot)) {
            return MediaSourceKind.WORKSPACE_FILE
        }

        return null
    }

    fun isAllowedContentUri(uri: Uri): Boolean {
        if (!uri.scheme.equals("content", ignoreCase = true)) return false
        val authority = uri.authority?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return false
        if (authority == packageName.lowercase(Locale.ROOT) ||
            authority.startsWith("${packageName.lowercase(Locale.ROOT)}.")
        ) {
            return false
        }
        return authority in ALLOWED_CONTENT_AUTHORITIES
    }

    private fun resolveLocalFile(
        rawInput: String,
        file: File,
        conversationId: String?,
    ): ResolvedMediaSource {
        val canonical = file.canonicalFile
        val kind = classifyAllowedLocalFile(canonical, conversationId)
            ?: throw SecurityException("Access denied: '$rawInput' is outside the allowed media/file directories.")
        require(canonical.exists() && canonical.isFile && canonical.canRead()) {
            "File not found or unreadable: $rawInput"
        }
        val displayName = sanitizeDisplayName(canonical.name)
        val open = {
            require(canonical.canonicalFile == canonical && canonical.isFile) {
                "Media file changed or is no longer available: $rawInput"
            }
            Files.newInputStream(canonical.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
        val mime = guessMimeTypeFromExtension(displayName)
            ?: open().use { sniffMagicMime(readHeader(it)) }
            ?: "application/octet-stream"
        return ResolvedMediaSource(
            rawInput = rawInput,
            sourceKind = kind,
            displayName = displayName,
            mimeType = mime,
            sizeBytes = canonical.length(),
            localFile = canonical,
            streamOpener = open,
        )
    }

    private fun resolveWorkspaceFile(rawInput: String): ResolvedMediaSource {
        val manager = workspaceManager
            ?: error("Workspace is unavailable for relative path: $rawInput")
        val normalized = WorkspacePaths.normalize(rawInput)
        require(normalized != ".") { "A workspace file path is required" }
        val displayName = sanitizeDisplayName(normalized.substringAfterLast('/'))
        val open = { manager.openInputStream("/workspace/$normalized") }
        val mime = guessMimeTypeFromExtension(displayName)
            ?: open().use { sniffMagicMime(readHeader(it)) }
            ?: "application/octet-stream"
        return ResolvedMediaSource(
            rawInput = rawInput,
            sourceKind = MediaSourceKind.WORKSPACE_FILE,
            displayName = displayName,
            mimeType = mime,
            sizeBytes = null,
            workspaceRelativePath = normalized,
            streamOpener = open,
        )
    }

    private fun resolveContentUri(rawInput: String): ResolvedMediaSource {
        val uri = Uri.parse(rawInput).normalizeScheme()
        if (!isAllowedContentUri(uri)) {
            throw SecurityException("Access denied: content URI authority '${uri.authority}' is not allowed.")
        }
        val resolver = contentResolverProvider?.invoke()
            ?: error("ContentResolver is unavailable")
        var displayName: String? = null
        var sizeBytes: Long? = null
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx).takeIf { it >= 0L }
                    }
                }
            }
        }
        val resolverMime = runCatching { resolver.getType(uri) }.getOrNull()
            ?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val fallbackName = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "media"
        val resolvedName = sanitizeDisplayName(
            ensureExtension(displayName ?: fallbackName, resolverMime),
        )
        val mime = resolverMime
            ?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: guessMimeTypeFromExtension(resolvedName)
            ?: "application/octet-stream"

        return ResolvedMediaSource(
            rawInput = rawInput,
            sourceKind = MediaSourceKind.SYSTEM_MEDIA,
            displayName = resolvedName,
            mimeType = mime,
            sizeBytes = sizeBytes,
            contentUri = uri,
            streamOpener = {
                resolver.openInputStream(uri)
                    ?: error("Unable to open content URI: $rawInput (check media permissions)")
            },
        )
    }

    private fun isInsideConversationScopedDir(
        canonicalFile: File,
        rootDir: File,
        conversationId: String?,
    ): Boolean {
        val safeConvId = conversationId?.takeIf { CONVERSATION_ID_REGEX.matches(it) } ?: return false
        return isInsideDirectory(canonicalFile, File(rootDir, safeConvId))
    }

    private fun isExplicitlyForbiddenPath(canonical: File): Boolean {
        val normalized = canonical.path.replace('\\', '/').lowercase(Locale.ROOT)
        if (FORBIDDEN_SEGMENTS.any { seg -> normalized.contains("/$seg/") || normalized.endsWith("/$seg") }) {
            return true
        }
        val ext = canonical.extension.lowercase(Locale.ROOT)
        return ext in FORBIDDEN_SENSITIVE_EXTENSIONS
    }

    private fun isInsideDirectory(file: File, dir: File): Boolean {
        val dirPath = dir.path.trimEnd(File.separatorChar)
        val filePath = file.path
        return filePath.startsWith("$dirPath${File.separatorChar}")
    }

    companion object {
        const val WEBVIEW_SCREENSHOT_DIR = "wm-screenshots"

        private val VIRTUAL_SCREEN_FILE_REGEX = Regex("""virtual-screen--?\d+\.(jpg|jpeg|png|webp)""", RegexOption.IGNORE_CASE)
        private val CONVERSATION_ID_REGEX = Regex("[A-Za-z0-9_-]+")

        private val ALLOWED_CONTENT_AUTHORITIES = setOf(
            "media",
            "com.android.providers.media.documents",
            "com.android.externalstorage.documents",
            "com.android.providers.downloads.documents",
        )

        private val FORBIDDEN_SEGMENTS = setOf(
            "databases",
            "shared_prefs",
            "datastore",
            "code_cache",
            "app_webview",
            "no_backup/androidx.work.workdb",
        )

        private val FORBIDDEN_SENSITIVE_EXTENSIONS = setOf(
            "keystore",
            "jks",
            "p12",
            "pfx",
            "pem",
            "key",
            "db",
            "db-wal",
            "db-shm",
            "preferences_pb",
        )

        fun sanitizeDisplayName(name: String): String {
            val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
            val cleaned = base.replace(Regex("[\\u0000-\\u001F<>:\"|?*]"), "_").trim('.').ifBlank { "file.bin" }
            val ext = cleaned.substringAfterLast('.', "").takeIf { it.length in 1..10 }
            val suffix = ext?.let { ".$it" }.orEmpty()
            var stem = cleaned.removeSuffix(suffix).take(120)
            while (stem.toByteArray(Charsets.UTF_8).size > 160 || stem.lastOrNull()?.isHighSurrogate() == true) {
                stem = stem.dropLast(1)
            }
            return stem + suffix
        }

        fun ensureExtension(name: String, mimeType: String?): String {
            val ext = extensionForMime(mimeType) ?: return name
            val existingMime = guessMimeTypeFromExtension(name)
            if (existingMime == mimeType || name.endsWith(".$ext", ignoreCase = true)) return name
            val stem = if (existingMime != null) name.substringBeforeLast('.') else name
            return "$stem.$ext"
        }

        fun parseFileUri(raw: String): File? =
            runCatching { File(URI(raw)) }.getOrNull()
                // Older generated-image results stored literal spaces in file URLs.
                ?: raw.takeIf { it.startsWith("file:///", ignoreCase = true) && ' ' in it && '?' !in it && '#' !in it }
                    ?.drop(7)?.let(::File)

        fun extensionForMime(mimeType: String?): String? {
            val lower = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (lower) {
                "image/jpeg", "image/jpg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "video/mp4" -> "mp4"
                "video/quicktime" -> "mov"
                "audio/mpeg" -> "mp3"
                "audio/mp4", "audio/m4a" -> "m4a"
                "audio/wav", "audio/x-wav" -> "wav"
                "audio/ogg" -> "ogg"
                "application/pdf" -> "pdf"
                "text/plain" -> "txt"
                "text/markdown" -> "md"
                "application/json" -> "json"
                "application/zip" -> "zip"
                "application/octet-stream" -> null
                else -> runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(lower) }.getOrNull()
            }
        }

        fun guessMimeTypeFromExtension(fileName: String): String? {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext.isBlank() || ext == fileName.lowercase(Locale.ROOT)) return null
            return when (ext) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "mp4" -> "video/mp4"
                "mov" -> "video/quicktime"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "wav" -> "audio/wav"
                "ogg" -> "audio/ogg"
                "flac" -> "audio/flac"
                "pdf" -> "application/pdf"
                "md", "markdown" -> "text/markdown"
                "txt" -> "text/plain"
                "csv" -> "text/csv"
                "json" -> "application/json"
                "html", "htm" -> "text/html"
                "zip" -> "application/zip"
                "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
                else -> runCatching {
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                }.getOrNull()
            }
        }

        fun guessMimeType(fileName: String, file: File): String {
            guessMimeTypeFromExtension(fileName)?.let { return it }
            val header = runCatching { FileInputStream(file).use(::readHeader) }.getOrNull()
            return sniffMagicMime(header) ?: "application/octet-stream"
        }

        private fun readHeader(input: InputStream): ByteArray {
            val header = ByteArray(16)
            var count = 0
            while (count < header.size) {
                val read = input.read(header, count, header.size - count)
                if (read <= 0) break
                count += read
            }
            return header.copyOf(count)
        }

        private fun sniffMagicMime(header: ByteArray?): String? {
            if (header == null || header.size < 4) return null
            fun matches(vararg bytes: Int): Boolean =
                header.size >= bytes.size && bytes.indices.all { (header[it].toInt() and 0xFF) == bytes[it] }
            return when {
                matches(0x89, 0x50, 0x4E, 0x47) -> "image/png"
                matches(0xFF, 0xD8, 0xFF) -> "image/jpeg"
                matches(0x47, 0x49, 0x46, 0x38) -> "image/gif"
                header.size >= 12 &&
                    matches(0x52, 0x49, 0x46, 0x46) &&
                    header[8] == 'W'.code.toByte() &&
                    header[9] == 'E'.code.toByte() &&
                    header[10] == 'B'.code.toByte() &&
                    header[11] == 'P'.code.toByte() -> "image/webp"
                matches(0x25, 0x50, 0x44, 0x46) -> "application/pdf"
                matches(0x50, 0x4B, 0x03, 0x04) -> "application/zip"
                header.size >= 12 &&
                    header[4] == 'f'.code.toByte() &&
                    header[5] == 't'.code.toByte() &&
                    header[6] == 'y'.code.toByte() &&
                    header[7] == 'p'.code.toByte() -> "video/mp4"
                else -> null
            }
        }

    }
}
