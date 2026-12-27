package app.amber.feature.prompts

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import android.util.Size
import androidx.annotation.RequiresApi
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.size.Scale
import coil3.toBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val AvatarMaxPixels = 384
internal const val MaxAnimatedImportBytes = 16 * 1024 * 1024 // 16 MB safety guard
private const val MaxAnimatedSourcePixels = 4_194_304L // Legacy Movie decoding uses the source canvas.

@Serializable
private data class PersonaAvatarManifestEntry(
    val slot: String,
    val fileName: String,
    val mimeType: String,
    val isAnimated: Boolean,
    val updatedAtEpochMs: Long,
    val byteSize: Long,
)

@Serializable
private data class PersonaAvatarManifest(
    val version: Int = 1,
    val entries: List<PersonaAvatarManifestEntry> = emptyList(),
)

internal data class ImportedSlotAvatar(
    val bytes: ByteArray,
    val mimeType: String,
    val extension: String,
    val isAnimated: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ImportedSlotAvatar) return false
        return bytes.contentEquals(other.bytes) &&
            mimeType == other.mimeType &&
            extension == other.extension &&
            isAnimated == other.isAnimated
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + extension.hashCode()
        result = 31 * result + isAnimated.hashCode()
        return result
    }
}

/**
 * Local-only persona avatar storage (never synced to `/v2/soul`, zero Room schema changes).
 *
 * Persists 4 optional state slots (`idle`, `working`, `handoff`, `searching`) under
 * `noBackupFilesDir/persona_avatars/` with a lightweight `manifest.json` index, preserving full
 * backward compatibility with legacy single static `agent_persona_avatar.png`.
 */
internal class AgentPersonaAvatarStore(
    private val context: Context,
    scope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val baseDirProvider: (() -> File)? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val rootDir: File
        get() = baseDirProvider?.invoke() ?: context.noBackupFilesDir

    private val legacyFile: AtomicFile
        get() = AtomicFile(File(rootDir, "agent_persona_avatar.png"))

    private val slotsDir: File
        get() = File(rootDir, "persona_avatars")

    private val manifestFile: AtomicFile
        get() = AtomicFile(File(slotsDir, "manifest.json"))

    private val writeMutex = Mutex()
    private val savedAvatar = MutableStateFlow<ByteArray?>(null)
    val avatar = savedAvatar.asStateFlow()

    private val savedPack = MutableStateFlow(PersonaAvatarStatePack())
    val statePack = savedPack.asStateFlow()

    private val loadJob: Job = (scope ?: CoroutineScope(SupervisorJob() + ioDispatcher)).launch(ioDispatcher) {
        writeMutex.withLock {
            val loadedPack = readPackFromDiskLocked()
            savedPack.value = loadedPack
            savedAvatar.value = deriveLegacyAvatarPreviewLocked(loadedPack)
        }
    }

    internal suspend fun awaitLoaded() {
        loadJob.join()
    }

    /** Imports a static photo via Coil (legacy single-avatar API). */
    suspend fun importPhoto(uri: Uri): ByteArray = withContext(ioDispatcher) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        decodeStaticPortraitPng(uri)
    }

    /**
     * Imports a GIF, animated WebP, or static image for one state slot.
     * - Animated GIF / WebP bytes are preserved verbatim on disk (never expanded into frame Bitmaps).
     * - Static images are downsampled to <= [AvatarMaxPixels] PNG.
     */
    suspend fun importSlotMedia(uri: Uri): ImportedSlotAvatar = withContext(ioDispatcher) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        importSlotBytes(readBoundedContentBytes(uri, MaxAnimatedImportBytes))
    }

    internal suspend fun importSlotBytes(rawBytes: ByteArray): ImportedSlotAvatar = withContext(ioDispatcher) {
        require(rawBytes.size in 1..MaxAnimatedImportBytes)
        val detected = detectAvatarMediaFormat(rawBytes)
        if (detected != null && detected.isAnimated) {
            validateAnimatedFrame(rawBytes, detected.mimeType)
            return@withContext ImportedSlotAvatar(
                bytes = rawBytes,
                mimeType = detected.mimeType,
                extension = detected.extension,
                isAnimated = true,
            )
        }
        val staticPng = decodeStaticPortraitPng(rawBytes)
        ImportedSlotAvatar(
            bytes = staticPng,
            mimeType = "image/png",
            extension = "png",
            isAnimated = false,
        )
    }

    /**
     * Imports raw bytes directly (primarily for unit tests and local file testing without ContentResolver).
     */
    internal fun importSlotRawBytesForTest(rawBytes: ByteArray): ImportedSlotAvatar {
        if (rawBytes.isEmpty() || rawBytes.size > MaxAnimatedImportBytes) {
            throw IOException("Persona avatar payload out of bounds")
        }
        val detected = detectAvatarMediaFormat(rawBytes)
            ?: throw IOException("Unsupported persona avatar format")
        return ImportedSlotAvatar(
            bytes = rawBytes,
            mimeType = detected.mimeType,
            extension = detected.extension,
            isAnimated = detected.isAnimated,
        )
    }

    /** Saves a single state slot atomically to private local storage. */
    suspend fun saveSlot(slot: PersonaAvatarSlot, imported: ImportedSlotAvatar): PersonaAvatarAsset =
        withContext(ioDispatcher) {
            awaitLoaded()
            writeMutex.withLock {
                ensureSlotsDirLocked()
                val now = System.currentTimeMillis()
                val fileName = "slot_${slot.key}_${UUID.randomUUID()}.${imported.extension}"
                val targetFile = File(slotsDir, fileName)
                val atomic = AtomicFile(targetFile)
                val out = atomic.startWrite()
                try {
                    out.write(imported.bytes)
                    atomic.finishWrite(out)
                } catch (error: Throwable) {
                    atomic.failWrite(out)
                    throw error
                }

                val asset = PersonaAvatarAsset(
                    slot = slot,
                    filePath = targetFile.absolutePath,
                    mimeType = imported.mimeType,
                    isAnimated = imported.isAnimated,
                    updatedAtEpochMs = now,
                    byteSize = imported.bytes.size.toLong(),
                )
                val previousPack = savedPack.value
                val nextAssets = previousPack.assets + (slot to asset)
                try {
                    writeManifestLocked(nextAssets)
                } catch (error: Throwable) {
                    atomic.delete()
                    throw error
                }
                previousPack.assets[slot]?.let { File(it.filePath).delete() }
                if (slot == PersonaAvatarSlot.IDLE) legacyFile.delete()
                val nextPack = PersonaAvatarStatePack(
                    assets = nextAssets,
                    legacyStaticBytes = previousPack.legacyStaticBytes.takeUnless { slot == PersonaAvatarSlot.IDLE },
                )
                savedPack.value = nextPack
                savedAvatar.value = deriveLegacyAvatarPreviewLocked(nextPack)
                asset
            }
        }

    /** Clears a single state slot and removes its private file. */
    suspend fun clearSlot(slot: PersonaAvatarSlot) = withContext(ioDispatcher) {
        awaitLoaded()
        writeMutex.withLock {
            val previousPack = savedPack.value
            val previous = previousPack.assets[slot]
            val nextAssets = previousPack.assets - slot
            if (previous != null) {
                writeManifestLocked(nextAssets)
                File(previous.filePath).delete()
            }
            if (slot == PersonaAvatarSlot.IDLE) {
                legacyFile.delete()
            }
            val nextPack = PersonaAvatarStatePack(
                assets = nextAssets,
                legacyStaticBytes = previousPack.legacyStaticBytes.takeUnless { slot == PersonaAvatarSlot.IDLE },
            )
            savedPack.value = nextPack
            savedAvatar.value = deriveLegacyAvatarPreviewLocked(nextPack)
        }
    }

    /** Clears all 4 slots + legacy portrait, restoring the built-in default Amber Fox. */
    suspend fun clearAllSlots() = withContext(ioDispatcher) {
        awaitLoaded()
        writeMutex.withLock {
            val assets = savedPack.value.assets
            if (assets.isNotEmpty()) {
                writeManifestLocked(emptyMap())
                assets.values.forEach { File(it.filePath).delete() }
            }
            legacyFile.delete()
            savedPack.value = PersonaAvatarStatePack()
            savedAvatar.value = null
        }
    }

    /** Legacy single-avatar save API (kept compatible with existing callers/tests). */
    suspend fun save(image: ByteArray?) = withContext(ioDispatcher) {
        if (image == null || image.isEmpty()) return@withContext clearSlot(PersonaAvatarSlot.IDLE)
        awaitLoaded()
        writeMutex.withLock {
            val output = legacyFile.startWrite()
            try {
                output.write(image)
                legacyFile.finishWrite(output)
            } catch (error: Throwable) {
                legacyFile.failWrite(output)
                throw error
            }
            val nextPack = savedPack.value.copy(legacyStaticBytes = image)
            savedPack.value = nextPack
            savedAvatar.value = image
        }
    }

    private fun ensureSlotsDirLocked() {
        if (!slotsDir.exists() && !slotsDir.mkdirs()) {
            throw IOException("Could not create persona_avatars directory")
        }
    }

    private fun readPackFromDiskLocked(): PersonaAvatarStatePack {
        val legacyBytes = runCatching { legacyFile.readFully() }.getOrNull()?.takeIf { it.isNotEmpty() }
        val manifestBytes = runCatching { manifestFile.readFully() }.getOrNull()?.takeIf { it.isNotEmpty() }
        val assets = mutableMapOf<PersonaAvatarSlot, PersonaAvatarAsset>()
        if (manifestBytes != null) {
            val parsed = runCatching {
                json.decodeFromString<PersonaAvatarManifest>(manifestBytes.toString(Charsets.UTF_8))
            }.getOrNull()
            parsed?.entries.orEmpty().forEach { entry ->
                val slot = PersonaAvatarSlot.fromKey(entry.slot) ?: return@forEach
                val file = File(slotsDir, entry.fileName)
                if (file.isFile && file.length() > 0L) {
                    assets[slot] = PersonaAvatarAsset(
                        slot = slot,
                        filePath = file.absolutePath,
                        mimeType = entry.mimeType,
                        isAnimated = entry.isAnimated,
                        updatedAtEpochMs = entry.updatedAtEpochMs,
                        byteSize = file.length(),
                    )
                }
            }
        }
        return PersonaAvatarStatePack(
            assets = assets.toMap(),
            legacyStaticBytes = legacyBytes,
        )
    }

    private fun writeManifestLocked(assets: Map<PersonaAvatarSlot, PersonaAvatarAsset>) {
        ensureSlotsDirLocked()
        val manifest = PersonaAvatarManifest(
            version = 1,
            entries = assets.values
                .sortedBy { it.slot.ordinal }
                .map { asset ->
                    PersonaAvatarManifestEntry(
                        slot = asset.slot.key,
                        fileName = File(asset.filePath).name,
                        mimeType = asset.mimeType,
                        isAnimated = asset.isAnimated,
                        updatedAtEpochMs = asset.updatedAtEpochMs,
                        byteSize = asset.byteSize,
                    )
                },
        )
        val encoded = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
        val out = manifestFile.startWrite()
        try {
            out.write(encoded)
            manifestFile.finishWrite(out)
        } catch (error: Throwable) {
            manifestFile.failWrite(out)
            throw error
        }
    }

    /**
     * Produces a tiny static preview thumbnail (first frame / static image) for legacy consumers
     * (`AgentReactionMiniAvatar`, `PersonalNotesWallPanel`, etc.) without holding full GIFs in RAM.
     */
    private fun deriveLegacyAvatarPreviewLocked(pack: PersonaAvatarStatePack): ByteArray? {
        val preferred = pack.resolveAsset(PersonaAvatarRuntimeState.IDLE)
            ?: pack.resolveAsset(PersonaAvatarRuntimeState.WORKING)
            ?: pack.assets.values.firstOrNull()
        if (preferred != null) {
            val file = File(preferred.filePath)
            if (file.isFile) {
                if (!preferred.isAnimated) {
                    return runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
                }
                val thumb = runCatching { decodeDownsampledFirstFramePng(file, 160) }.getOrNull()
                if (thumb != null) return thumb
            }
        }
        return pack.legacyStaticBytes
    }

    private fun readBoundedContentBytes(uri: Uri, maxBytes: Int): ByteArray {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open persona avatar URI")
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Persona avatar exceeds maximum allowed size ($maxBytes bytes)")
                }
                out.write(buf, 0, read)
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) throw IOException("Empty persona avatar media")
            bytes
        }
    }

    private fun validateAnimatedFrame(bytes: ByteArray, mimeType: String) {
        val targetPx = MuseIdleAnimationSchedule.TARGET_DECODE_MIN_PX
        val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                checkAnimatedSourceSize(info.size.width, info.size.height)
                decoder.setPersonaAvatarTarget(info.size, targetPx)
            }
        } else {
            if (mimeType != "image/gif") throw IOException("Animated WebP requires Android 9 or later")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            checkAnimatedSourceSize(bounds.outWidth, bounds.outHeight)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds.sampledPersonaAvatarOptions(targetPx))
                ?: throw IOException("Could not decode GIF")
        }
        frame.recycle()
    }

    private fun checkAnimatedSourceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0 || width.toLong() * height > MaxAnimatedSourcePixels) {
            throw IOException("Invalid or oversized animated persona avatar canvas")
        }
    }

    private suspend fun decodeStaticPortraitPng(source: Any): ByteArray {
        val request = ImageRequest.Builder(context)
            .data(source)
            .size(AvatarMaxPixels)
            .scale(Scale.FIT)
            .precision(Precision.EXACT)
            .allowHardware(false)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED)
            .build()
        val image = (context.imageLoader.execute(request) as? SuccessResult)?.image
            ?: throw IOException("Could not decode persona portrait")
        if (image.width !in 1..AvatarMaxPixels || image.height !in 1..AvatarMaxPixels) {
            throw IOException("Unexpected persona portrait dimensions")
        }
        val bitmap = image.toBitmap()
        try {
            val output = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                throw IOException("Could not encode persona portrait")
            }
            return output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeDownsampledFirstFramePng(file: File, maxDim: Int): ByteArray? {
        val bmp = decodePersonaAvatarFrame(file, maxDim) ?: return null
        return try {
            val output = ByteArrayOutputStream()
            if (bmp.compress(Bitmap.CompressFormat.PNG, 90, output)) output.toByteArray() else null
        } finally {
            bmp.recycle()
        }
    }
}

internal fun decodePersonaAvatarFrame(file: File, targetPx: Int): Bitmap? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            decoder.setPersonaAvatarTarget(info.size, targetPx)
        }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    return BitmapFactory.decodeFile(file.absolutePath, bounds.sampledPersonaAvatarOptions(targetPx))
}

@RequiresApi(Build.VERSION_CODES.P)
internal fun ImageDecoder.setPersonaAvatarTarget(sourceSize: Size, targetPx: Int) {
    val longSide = maxOf(sourceSize.width, sourceSize.height)
    if (longSide > targetPx) {
        val scale = targetPx.toFloat() / longSide
        setTargetSize(
            (sourceSize.width * scale).roundToInt().coerceAtLeast(1),
            (sourceSize.height * scale).roundToInt().coerceAtLeast(1),
        )
    }
    allocator = ImageDecoder.ALLOCATOR_SOFTWARE
}

private fun BitmapFactory.Options.sampledPersonaAvatarOptions(targetPx: Int): BitmapFactory.Options {
    val longSide = maxOf(outWidth, outHeight)
    var sample = 1
    while ((longSide - 1) / sample >= targetPx) sample *= 2
    return BitmapFactory.Options().apply { inSampleSize = sample }
}
