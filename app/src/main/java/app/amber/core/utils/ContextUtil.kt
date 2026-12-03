package app.amber.core.utils

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.webmount.login.InlineLoginActivity

import java.io.File
import java.io.FileOutputStream

private const val TAG = "ContextUtil"

/**
 * Read clipboard data as text
 */
fun Context.readClipboardText(): String {
    val clipboardManager =
        getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    val clip = clipboardManager.primaryClip ?: return ""
    val item = clip.getItemAt(0) ?: return ""
    return item.text?.toString().orEmpty()
}


/**
 * Write text into clipboard
 */
fun Context.writeClipboardText(text: String): Boolean {
    val clipboardManager =
        getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    return try {
        clipboardManager.setPrimaryClip(android.content.ClipData.newPlainText("text", text))
        true
    } catch (_: Exception) {
        Log.w(TAG, "Clipboard write failed")
        Toast.makeText(this, "Failed to write text into clipboard", Toast.LENGTH_SHORT).show()
        false
    }
}

/**
 * Open a url
 */
fun Context.openUrl(url: String) {
    val normalizedUrl = normalizeExternalUrl(url)
    Log.i(TAG, "openUrl: $normalizedUrl")
    if (normalizedUrl.isBlank()) return
    val parsedUri = normalizedUrl.toUri()
    if (parsedUri.scheme == "amberagent" && parsedUri.host == "webmount" && parsedUri.path == "/login") {
        startActivity(
            Intent(this, InlineLoginActivity::class.java)
                .setData(parsedUri)
                .withContextLaunchFlags(this)
        )
        return
    }
    val bilibiliLink = parsedUri.toBilibiliLink()
    val fallbackUri = bilibiliLink?.webUri ?: parsedUri

    if (bilibiliLink != null) {
        if (tryOpenBilibiliUrl(bilibiliLink.appUris)) return
        if (tryOpenExternalUrl(fallbackUri)) return
    }

    runCatching {
        val intent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .build()
        intent.launchUrl(this, fallbackUri)
    }.onFailure {
        runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW, fallbackUri)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .withContextLaunchFlags(this)
            )
        }.onFailure { fallbackError ->
            fallbackError.printStackTrace()
            Toast.makeText(this, "Failed to open URL: $normalizedUrl", Toast.LENGTH_SHORT).show()
        }
    }
}

internal fun normalizeExternalUrl(rawUrl: String): String {
    val trimmed = rawUrl
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#34;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("\\&", "&")
        .replace("\\(", "(")
        .replace("\\)", ")")
        .replace("\u200B", "")
        .replace("\u200C", "")
        .replace("\u200D", "")
        .replace("\uFEFF", "")
        .trim()
        .trim('<', '>', '"', '\'', '`')
        .trimMarkdownUrlTail()
    if (trimmed.isBlank()) return ""
    return when {
        trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("bilibili://", ignoreCase = true) -> trimmed

        trimmed.startsWith("www.", ignoreCase = true) ||
            trimmed.startsWith("m.", ignoreCase = true) ||
            trimmed.startsWith("b23.tv", ignoreCase = true) -> "https://$trimmed"

        else -> trimmed
    }
}

private fun String.trimMarkdownUrlTail(): String {
    var result = this
    while (result.startsWith("(") && result.endsWith(")") && result.count { it == '(' } < result.count { it == ')' } + 1) {
        result = result.substring(1, result.lastIndex).trim()
    }
    while (result.isNotEmpty()) {
        val last = result.last()
        val shouldTrim = when (last) {
            ')' -> result.count { it == ')' } > result.count { it == '(' }
            ']' -> result.count { it == ']' } > result.count { it == '[' }
            '}' -> result.count { it == '}' } > result.count { it == '{' }
            '>' -> true
            '。', '，', '、', ',', ';' -> true
            else -> false
        }
        if (!shouldTrim) break
        result = result.dropLast(1).trimEnd()
    }
    return result
}

private fun Context.tryOpenBilibiliUrl(uris: List<Uri>): Boolean {
    val appCandidates = listOf(
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "com.bilibili.app.blue",
    )
    appCandidates.forEach { packageName ->
        uris.forEach { uri ->
            val intent = Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(packageName)
                .withContextLaunchFlags(this)
            if (runCatching { startActivity(intent) }.isSuccess) {
                return true
            }
        }
    }
    return false
}

private fun Context.tryOpenExternalUrl(uri: Uri): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, uri)
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .withContextLaunchFlags(this)
    return runCatching { startActivity(intent) }.isSuccess
}

private data class BilibiliLink(
    val appUris: List<Uri>,
    val webUri: Uri,
)

private fun Uri.toBilibiliLink(): BilibiliLink? {
    val scheme = scheme?.lowercase()
    if (scheme == "bilibili") {
        val webUri = toBilibiliDeepLinkWebUri() ?: return BilibiliLink(appUris = listOf(this), webUri = this)
        return BilibiliLink(appUris = listOf(webUri, this).distinct(), webUri = webUri)
    }
    if (scheme != "http" && scheme != "https") return null
    val host = host?.lowercase()?.removePrefix("www.") ?: return null
    if (host == "b23.tv") return BilibiliLink(appUris = listOf(this), webUri = this)
    if (host != "bilibili.com" && host != "m.bilibili.com") return null

    val videoId = pathSegments
        .dropWhile { !it.equals("video", ignoreCase = true) }
        .drop(1)
        .firstOrNull()
        ?.takeIf { it.startsWith("BV", ignoreCase = true) || it.startsWith("av", ignoreCase = true) }

    if (videoId != null) {
        val webUri = buildBilibiliVideoWebUri(videoId)
        return BilibiliLink(
            appUris = listOf(webUri, buildBilibiliVideoAppUri(videoId)).distinct(),
            webUri = webUri,
        )
    }
    return BilibiliLink(appUris = listOf(this), webUri = this)
}

private fun Uri.toBilibiliDeepLinkWebUri(): Uri? {
    val host = host?.lowercase() ?: return null
    val firstPath = pathSegments.firstOrNull()
    return when (host) {
        "video" -> {
            val rawVideoId = firstPath ?: return null
            val videoId = when {
                rawVideoId.startsWith("BV", ignoreCase = true) -> rawVideoId
                rawVideoId.startsWith("av", ignoreCase = true) -> rawVideoId
                rawVideoId.all { it.isDigit() } -> "av$rawVideoId"
                else -> return null
            }
            buildBilibiliVideoWebUri(videoId)
        }

        "space" -> {
            val mid = firstPath?.takeIf { it.all { char -> char.isDigit() } } ?: return null
            buildUpon()
                .scheme("https")
                .authority("space.bilibili.com")
                .path(null)
                .appendPath(mid)
                .build()
        }

        else -> null
    }
}

private fun Uri.buildBilibiliVideoAppUri(videoId: String): Uri {
    val builder = Uri.Builder()
        .scheme("bilibili")
        .authority("video")
        .appendPath(videoId)
    encodedQuery?.let { builder.encodedQuery(it) }
    encodedFragment?.let { builder.encodedFragment(it) }
    return builder.build()
}

private fun Uri.buildBilibiliVideoWebUri(videoId: String): Uri {
    val builder = Uri.Builder()
        .scheme("https")
        .authority("www.bilibili.com")
        .appendPath("video")
        .appendPath(videoId)
    encodedQuery?.let { builder.encodedQuery(it) }
    encodedFragment?.let { builder.encodedFragment(it) }
    return builder.build()
}

private fun Intent.withContextLaunchFlags(context: Context): Intent {
    if (context !is Activity) {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return this
}

fun Context.getActivity(): Activity? {
    var context = this
    while (context is ContextWrapper) {
        if (context is Activity) {
            return context
        }
        context = context.baseContext
    }
    return null
}


fun Context.exportImage(
    activity: Activity,
    bitmap: Bitmap,
    fileName: String = "AmberAgent_${System.currentTimeMillis()}.png"
): Boolean {
    // 检查存储权限（Android 9及以下需要）
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            activity.runOnUiThread {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1
                )
            }
            return false
        }
    }

    // 保存到相册
    var insertedUri: Uri? = null
    var createdLegacyFile: File? = null
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10及以上使用MediaStore API
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
            }
            val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues))
                .also { insertedUri = it }
            checkNotNull(contentResolver.openOutputStream(uri)).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Failed to encode image" }
            }
        } else {
            // Android 9及以下直接写入文件
            val imagesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val image = File(imagesDir, fileName).also {
                if (!it.exists()) createdLegacyFile = it
            }
            FileOutputStream(image).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Failed to encode image" }
            }

            // 通知图库更新
            val mediaScanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
            mediaScanIntent.data = Uri.fromFile(image)
            sendBroadcast(mediaScanIntent)
        }
        Log.i(TAG, "Image saved successfully: $fileName")
        true
    } catch (e: Exception) {
        insertedUri?.let { uri -> runCatching { contentResolver.delete(uri, null, null) } }
        createdLegacyFile?.let { file -> runCatching { file.delete() } }
        Log.e(TAG, "Failed to save image", e)
        false
    }
}

fun Context.exportJpegImage(
    activity: Activity,
    bitmap: Bitmap,
    fileName: String = "AmberAgent_Widget_${System.currentTimeMillis()}.jpg"
): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            activity.runOnUiThread {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1
                )
            }
            return false
        }
    }

    var insertedUri: Uri? = null
    var createdLegacyFile: File? = null
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
            }
            val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues))
                .also { insertedUri = it }
            checkNotNull(contentResolver.openOutputStream(uri)).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, output)) { "Failed to encode image" }
            }
        } else {
            val imagesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val image = File(imagesDir, fileName).also {
                if (!it.exists()) createdLegacyFile = it
            }
            FileOutputStream(image).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, output)) { "Failed to encode image" }
            }

            val mediaScanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
            mediaScanIntent.data = Uri.fromFile(image)
            sendBroadcast(mediaScanIntent)
        }
        Log.i(TAG, "JPEG image saved successfully: $fileName")
        true
    } catch (e: Exception) {
        insertedUri?.let { uri -> runCatching { contentResolver.delete(uri, null, null) } }
        createdLegacyFile?.let { file -> runCatching { file.delete() } }
        Log.e(TAG, "Failed to save JPEG image", e)
        false
    }
}

fun Context.exportImageFile(
    activity: Activity,
    file: File,
): Boolean {
    // 检查存储权限（Android 9及以下需要）
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            activity.runOnUiThread {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1
                )
            }
            return false
        }
    }

    // 保存到相册
    var insertedUri: Uri? = null
    var createdLegacyFile: File? = null
    return try {
        val mimeType = SafeMediaSourceResolver.guessMimeType(file.name, file)
        val extension = SafeMediaSourceResolver.extensionForMime(mimeType)
        require(mimeType.startsWith("image/") && extension != null) { "Unsupported image file" }
        val fileName = "AmberAgent_${System.currentTimeMillis()}.$extension"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10及以上使用MediaStore API
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues))
                .also { insertedUri = it }
            checkNotNull(contentResolver.openOutputStream(uri)).use { output ->
                file.inputStream().use { it.copyTo(output) }
            }
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(contentResolver.update(uri, published, null, null) == 1) { "Failed to publish image" }
        } else {
            // Android 9及以下直接写入文件
            val imagesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val image = File(imagesDir, fileName).also {
                if (!it.exists()) createdLegacyFile = it
            }
            file.copyTo(image, overwrite = true)

            // 通知图库更新
            val mediaScanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
            mediaScanIntent.data = Uri.fromFile(image)
            sendBroadcast(mediaScanIntent)
        }
        Log.i(TAG, "Image file saved successfully: $fileName")
        true
    } catch (e: Exception) {
        insertedUri?.let { uri -> runCatching { contentResolver.delete(uri, null, null) } }
        createdLegacyFile?.let { file -> runCatching { file.delete() } }
        Log.e(TAG, "Failed to save image file", e)
        false
    }
}
