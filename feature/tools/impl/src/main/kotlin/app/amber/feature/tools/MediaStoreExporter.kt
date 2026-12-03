package app.amber.feature.tools

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class MediaExportTarget {
    GALLERY,
    DOWNLOADS,
}

data class MediaExportResult(
    val uri: String,
    val displayName: String,
    val relativePath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val width: Int? = null,
    val height: Int? = null,
)

/**
 * Exports allow-listed media or files to Android system Gallery
 * (`Pictures/Amber`, `Movies/Amber`) or public Downloads (`Downloads/Amber`)
 * via modern MediaStore API on Android 10+ (no legacy storage permission
 * required), with clean legacy fallback on Android 9 and below.
 */
class MediaStoreExporter(
    private val context: Context,
) {
    suspend fun export(
        source: ResolvedMediaSource,
        target: MediaExportTarget,
        requestedFileName: String? = null,
        albumSubdir: String? = null,
    ): MediaExportResult = withContext(Dispatchers.IO) {
        val mime = source.mimeType
        if (target == MediaExportTarget.GALLERY) {
            require(source.isImage || source.isVideo) {
                "save_to_gallery only supports image or video files (got $mime). Use save_to_downloads for documents or other files."
            }
        }
        source.requireSizeWithin(MAX_EXPORT_BYTES)

        val safeSubdir = sanitizeAlbumSubdir(albumSubdir)
        val baseDir = when {
            target == MediaExportTarget.DOWNLOADS -> Environment.DIRECTORY_DOWNLOADS
            source.isVideo -> Environment.DIRECTORY_MOVIES
            else -> Environment.DIRECTORY_PICTURES
        }
        val relativePath = "$baseDir/$safeSubdir"
        val fileName = buildExportFileName(
            requestedFileName = requestedFileName,
            sourceDisplayName = source.displayName,
            mimeType = mime,
            target = target,
        )

        val dimensions = if (source.isImage) probeImageDimensions(source) else null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStoreQ(
                source = source,
                target = target,
                fileName = fileName,
                mimeType = mime,
                relativePath = relativePath,
                dimensions = dimensions,
            )
        } else {
            exportLegacy(
                source = source,
                baseDir = baseDir,
                safeSubdir = safeSubdir,
                relativePath = relativePath,
                fileName = fileName,
                mimeType = mime,
                dimensions = dimensions,
            )
        }
    }

    private suspend fun exportWithMediaStoreQ(
        source: ResolvedMediaSource,
        target: MediaExportTarget,
        fileName: String,
        mimeType: String,
        relativePath: String,
        dimensions: Pair<Int, Int>?,
    ): MediaExportResult {
        val collection: Uri = when {
            target == MediaExportTarget.DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            source.isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val insertedUri = resolver.insert(collection, values)
            ?: error("Failed to create MediaStore entry in $relativePath")

        val writtenBytes = try {
            val size = resolver.openOutputStream(insertedUri)?.use { output ->
                source.copyTo(output, MAX_EXPORT_BYTES)
            } ?: error("Failed to open MediaStore output stream for $insertedUri")

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            currentCoroutineContext().ensureActive()
            check(resolver.update(insertedUri, publishValues, null, null) == 1) {
                "Failed to publish MediaStore entry in $relativePath"
            }
            size
        } catch (error: Throwable) {
            runCatching { resolver.delete(insertedUri, null, null) }
            throw error
        }

        val publishedName = runCatching {
            resolver.query(insertedUri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()
        return MediaExportResult(
            uri = insertedUri.toString(),
            displayName = publishedName ?: fileName,
            relativePath = relativePath,
            mimeType = mimeType,
            sizeBytes = writtenBytes,
            width = dimensions?.first,
            height = dimensions?.second,
        )
    }

    @Suppress("DEPRECATION")
    private suspend fun exportLegacy(
        source: ResolvedMediaSource,
        baseDir: String,
        safeSubdir: String,
        relativePath: String,
        fileName: String,
        mimeType: String,
        dimensions: Pair<Int, Int>?,
    ): MediaExportResult {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        require(granted) {
            "On Android 9 or earlier, allow Amber storage access in Android Settings > Apps > Amber > Permissions."
        }
        val rootDir = Environment.getExternalStoragePublicDirectory(baseDir).canonicalFile
        val targetDir = File(rootDir, safeSubdir)
        require(targetDir.canonicalFile == targetDir) { "Invalid export directory: $relativePath" }
        check(targetDir.isDirectory || targetDir.mkdirs() || targetDir.isDirectory) {
            "Could not create export directory: $relativePath"
        }
        val targetFile = reserveLegacyFile(targetDir, fileName)
        val writtenBytes = try {
            FileOutputStream(targetFile).use { output ->
                source.copyTo(output, MAX_EXPORT_BYTES)
            }
        } catch (error: Throwable) {
            runCatching { targetFile.delete() }
            throw error
        }

        MediaScannerConnection.scanFile(
            context,
            arrayOf(targetFile.absolutePath),
            arrayOf(mimeType),
            null,
        )

        return MediaExportResult(
            uri = Uri.fromFile(targetFile).toString(),
            displayName = targetFile.name,
            relativePath = relativePath,
            mimeType = mimeType,
            sizeBytes = writtenBytes,
            width = dimensions?.first,
            height = dimensions?.second,
        )
    }

    private fun probeImageDimensions(source: ResolvedMediaSource): Pair<Int, Int>? =
        runCatching {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            source.openInputStream().use { input ->
                BitmapFactory.decodeStream(input, null, options)
            }
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth to options.outHeight
            } else {
                null
            }
        }.getOrNull()

    private fun reserveLegacyFile(dir: File, preferredName: String): File {
        val preferred = File(dir, preferredName)
        if (preferred.createNewFile()) return preferred
        val suffix = preferred.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        for (i in 1..999) {
            val candidate = File(dir, "${preferred.nameWithoutExtension}_$i$suffix")
            if (candidate.createNewFile()) return candidate
        }
        return File.createTempFile("Amber-", suffix, dir)
    }

    companion object {
        private const val DEFAULT_SUBDIR = "Amber"
        private const val MAX_EXPORT_BYTES = 256L * 1024 * 1024

        fun sanitizeAlbumSubdir(album: String?): String {
            val raw = album?.trim().orEmpty()
            if (raw.isEmpty()) return DEFAULT_SUBDIR
            val cleaned = raw
                .replace('\\', '/')
                .split('/')
                .map { segment ->
                    segment.replace(Regex("[^A-Za-z0-9\\u4E00-\\u9FFF._ -]"), "")
                        .take(80).trim { it.isWhitespace() || it == '.' }
                }
                .filter { it.isNotEmpty() && it != "." && it != ".." }
                .take(2)
                .joinToString("/")
            return cleaned.ifBlank { DEFAULT_SUBDIR }
        }

        fun buildExportFileName(
            requestedFileName: String?,
            sourceDisplayName: String,
            mimeType: String,
            target: MediaExportTarget,
            timestampMillis: Long = System.currentTimeMillis(),
        ): String {
            val raw = requestedFileName?.trim()?.takeIf { it.isNotEmpty() }
            if (raw != null) {
                val safe = SafeMediaSourceResolver.sanitizeDisplayName(raw)
                return SafeMediaSourceResolver.ensureExtension(safe, mimeType)
            }
            val cleanedSource = SafeMediaSourceResolver.sanitizeDisplayName(sourceDisplayName)
            val isGenericCapture = cleanedSource.startsWith("virtual-screen-", ignoreCase = true) ||
                cleanedSource.startsWith("screenshot-", ignoreCase = true) ||
                cleanedSource.startsWith("wm-shot-", ignoreCase = true)
            if (isGenericCapture || cleanedSource == "file.bin") {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMillis))
                val ext = SafeMediaSourceResolver.extensionForMime(mimeType)
                    ?: cleanedSource.substringAfterLast('.', "").takeIf { it.length in 1..6 }
                    ?: if (target == MediaExportTarget.GALLERY) "jpg" else "bin"
                val prefix = if (cleanedSource.startsWith("virtual-screen-", ignoreCase = true)) {
                    "Amber_Screen"
                } else {
                    "Amber"
                }
                return "${prefix}_$stamp.$ext"
            }
            return SafeMediaSourceResolver.ensureExtension(cleanedSource, mimeType)
        }

    }
}
