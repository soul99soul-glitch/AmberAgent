package app.amber.feature.tools

import android.content.Context
import app.amber.common.http.await
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal const val TINY_ASR_GUIDE = "可配置在线转写（Whisper、百炼或 Gemini）并选择允许联网的转写模式，或在「设置 → Agent 运行环境 → 离线转写」安装 TinyASR 语言包，或在 Alpine 执行 tinyasr download zh / tinyasr download en。"

internal class TinyAsrModels(val directory: File, catalog: List<String>) {
    constructor(context: Context) : this(
        context.noBackupFilesDir.resolve("tinyasr"),
        context.assets.open("amberagent-terminal/tinyasr-models.txt").bufferedReader().use { it.readLines() },
    )

    private data class Model(
        val group: String, val name: String, val gzipSize: Long, val gzipSha: String,
        val size: Long, val sha: String,
    )

    private val base = catalog.first()
    private val models = catalog.drop(1).map {
        val fields = it.split(' ')
        Model(fields[0], fields[1], fields[2].toLong(), fields[3], fields[4].toLong(), fields[5])
    }

    suspend fun installed(): Set<String> = withContext(Dispatchers.IO) {
        val valid = models.filter { directory.resolve(it.name).matches(it.size, it.sha) }
        if (models.any { it.group == "common" && it !in valid &&
                (it.name != "tinypar.tpar" || directory.resolve(it.name).exists()) }) emptySet()
        else valid.map { it.group }.filter { it != "common" }.toSet()
    }

    suspend fun install(language: String) = withContext(Dispatchers.IO) {
        require(language == "zh" || language == "en")
        installLock.withLock {
            directory.mkdirs()
            models.filter { it.group == "common" || it.group == language }.forEach { model ->
                val file = directory.resolve(model.name)
                if (file.matches(model.size, model.sha)) return@forEach
                val part = directory.resolve("${model.name}.gz.part")
                // Only incomplete transfers survive for a Range retry. Never expose an unverified file.
                if (part.length() > model.gzipSize) part.delete()
                if (part.length() < model.gzipSize) {
                    val offset = part.length()
                    val request = Request.Builder().url("$base/${model.name}.gz")
                        .header("Accept-Encoding", "identity")
                        .apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
                    client.newCall(request).await().use { response ->
                        val append = response.code == 206 && offset > 0 &&
                            response.header("Content-Range")?.startsWith("bytes $offset-") == true
                        if (!append && response.code != 200) {
                            if (response.code == 416 || response.code == 206) part.delete()
                            error("下载语言包失败")
                        }
                        response.body.byteStream().writeLimited(part, model.gzipSize, append)
                    }
                }
                val tmp = File.createTempFile("asr", ".tmp", directory)
                try {
                    check(part.matches(model.gzipSize, model.gzipSha))
                    part.inputStream().buffered().use { input ->
                        GZIPInputStream(input).use { it.writeLimited(tmp, model.size, false) }
                    }
                    check(tmp.matches(model.size, model.sha))
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    tmp.delete()
                    part.delete()
                }
            }
        }
    }

    private suspend fun InputStream.writeLimited(file: File, limit: Long, append: Boolean) {
        var count = if (append) file.length() else 0L
        val buffer = ByteArray(65536)
        FileOutputStream(file, append).use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = read(buffer)
                if (n < 0) break
                count += n
                if (count > limit) {
                    file.delete()
                    error("模型大小不符")
                }
                out.write(buffer, 0, n)
            }
        }
    }

    private suspend fun File.matches(size: Long, sha: String): Boolean {
        if (!isFile || length() != size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == sha
    }

    private companion object {
        val installLock = Mutex()
        val client by lazy { OkHttpClient.Builder().readTimeout(45, TimeUnit.SECONDS).followSslRedirects(false).build() }
    }
}
