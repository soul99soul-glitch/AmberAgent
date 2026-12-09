package app.amber.feature.ui.pages.personalagent

import android.content.Context
import android.database.ContentObserver
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.amber.feature.prompts.MuseIdleAnimationSchedule
import app.amber.feature.prompts.PersonaAvatarAsset
import app.amber.feature.prompts.decodePersonaAvatarFrame
import app.amber.feature.prompts.setPersonaAvatarTarget
import coil3.compose.AsyncImage
import coil3.gif.onAnimationEnd
import coil3.gif.repeatCount
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private data class AvatarFrame0CacheKey(
    val filePath: String,
    val updatedAtEpochMs: Long,
    val targetPx: Int,
)

/**
 * Lightweight bounded in-memory cache of slot frame-0 bitmaps keyed by
 * `(filePath, updatedAtEpochMs, targetPx)` so Crossfade transitions render
 * the incoming slot's first frame immediately without flashing the default fox.
 */
internal object PersonaAvatarFrame0Cache {
    private const val MAX_ENTRIES = 16
    private val lock = Any()
    private val entries = object : LinkedHashMap<AvatarFrame0CacheKey, ImageBitmap>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AvatarFrame0CacheKey, ImageBitmap>?): Boolean =
            size > MAX_ENTRIES
    }

    fun get(filePath: String, updatedAtEpochMs: Long, targetPx: Int): ImageBitmap? = synchronized(lock) {
        entries[AvatarFrame0CacheKey(filePath, updatedAtEpochMs, targetPx)]
    }

    fun put(filePath: String, updatedAtEpochMs: Long, targetPx: Int, bitmap: ImageBitmap) = synchronized(lock) {
        entries[AvatarFrame0CacheKey(filePath, updatedAtEpochMs, targetPx)] = bitmap
    }

    fun trimMemory() = synchronized(lock) {
        entries.clear()
    }

    fun clearForTest() = synchronized(lock) {
        entries.clear()
    }
}

internal suspend fun prewarmPersonaAvatarFrame0(
    assets: Collection<PersonaAvatarAsset>,
    targetPx: Int,
) {
    if (assets.isEmpty()) return
    withContext(Dispatchers.IO) {
        for (asset in assets) {
            if (PersonaAvatarFrame0Cache.get(asset.filePath, asset.updatedAtEpochMs, targetPx) != null) continue
            val decoded = runCatching {
                decodePersonaAvatarFrame(File(asset.filePath), targetPx)?.asImageBitmap()
            }.getOrNull()
            if (decoded != null) {
                PersonaAvatarFrame0Cache.put(asset.filePath, asset.updatedAtEpochMs, targetPx, decoded)
            }
        }
    }
}

/** Renders one slot at a medallion-sized target, with a separate first frame for resting. */
@Composable
internal fun PersonaSlotMediaView(
    asset: PersonaAvatarAsset,
    diameter: Dp,
    loopContinuously: Boolean,
    animated: Boolean,
    occluded: Boolean,
    idlePreviewTriggerKey: Int,
    consumeIdlePreview: (Int) -> Boolean,
    modifier: Modifier = Modifier,
    fallback: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val targetPx = remember(diameter, density) {
        val px = with(density) { (diameter.toPx() * 1.25f).roundToInt() }
        MuseIdleAnimationSchedule.clampedDecodeTargetPx(px)
    }
    val canPlay = animated && asset.isAnimated && !occluded && isAvatarPlaybackAllowed()

    key(asset, targetPx) {
        val file = remember { File(asset.filePath) }
        val cachedFrame0 = remember(asset.filePath, asset.updatedAtEpochMs, targetPx) {
            PersonaAvatarFrame0Cache.get(asset.filePath, asset.updatedAtEpochMs, targetPx)
        }
        val frame0 by produceState<ImageBitmap?>(cachedFrame0, asset.filePath, asset.updatedAtEpochMs, targetPx) {
            if (value != null) return@produceState
            val decoded = withContext(Dispatchers.IO) {
                runCatching { decodePersonaAvatarFrame(file, targetPx)?.asImageBitmap() }.getOrNull()
            }
            if (decoded != null) {
                PersonaAvatarFrame0Cache.put(asset.filePath, asset.updatedAtEpochMs, targetPx, decoded)
                value = decoded
            }
        }

        Box(modifier = modifier.fillMaxSize()) {
            val frame = frame0
            when {
                frame == null -> fallback()
                !canPlay -> AvatarFirstFrame(frame)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> AnimatedImageDrawablePlayer(
                    file = file,
                    targetPx = targetPx,
                    loopContinuously = loopContinuously,
                    idlePreviewTriggerKey = idlePreviewTriggerKey,
                    consumeIdlePreview = consumeIdlePreview,
                    frame0 = frame,
                )
                else -> LegacyCoilAnimatedAvatarPlayer(
                    file = file,
                    targetPx = targetPx,
                    loopContinuously = loopContinuously,
                    idlePreviewTriggerKey = idlePreviewTriggerKey,
                    consumeIdlePreview = consumeIdlePreview,
                    frame0 = frame,
                )
            }
        }
    }
}

@Composable
internal fun isAvatarPlaybackAllowed(): Boolean {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var resumed by remember(lifecycle) {
        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var animatorScale by remember(context) { mutableStateOf(readAnimatorDurationScale(context)) }

    DisposableEffect(lifecycle, context) {
        val resolver = context.contentResolver
        val durationScaleObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                animatorScale = readAnimatorDurationScale(context)
            }
        }
        val observing = runCatching {
            resolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
                false,
                durationScaleObserver,
            )
        }.isSuccess
        val lifecycleObserver = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (resumed) animatorScale = readAnimatorDurationScale(context)
        }
        lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            if (observing) resolver.unregisterContentObserver(durationScaleObserver)
        }
    }

    return MuseIdleAnimationSchedule.shouldAnimate(
        isForeground = resumed,
        isOccluded = !windowFocused,
        animatorDurationScale = animatorScale,
    )
}

@RequiresApi(Build.VERSION_CODES.P)
@Composable
private fun AnimatedImageDrawablePlayer(
    file: File,
    targetPx: Int,
    loopContinuously: Boolean,
    idlePreviewTriggerKey: Int,
    consumeIdlePreview: (Int) -> Boolean,
    frame0: ImageBitmap,
) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var activeDrawable by remember { mutableStateOf<AnimatedImageDrawable?>(null) }
    var drawTick by remember { mutableLongStateOf(0L) }
    val drawableCallback = remember(mainHandler) {
        object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) {
                drawTick += 1L
            }

            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
                mainHandler.postAtTime(what, who, `when`)
            }

            override fun unscheduleDrawable(who: Drawable, what: Runnable) {
                mainHandler.removeCallbacks(what, who)
            }
        }
    }

    LaunchedEffect(loopContinuously, idlePreviewTriggerKey) {
        var playNow = loopContinuously || consumeIdlePreview(idlePreviewTriggerKey)
        while (true) {
            if (!playNow) delay(nextIdleRestMs())
            playNow = false

            val decoded = withContext(Dispatchers.IO) { decodeAnimatedDrawableP(file, targetPx) }
                ?: return@LaunchedEffect
            val finished = CompletableDeferred<Unit>()
            try {
                decoded.repeatCount = if (loopContinuously) AnimatedImageDrawable.REPEAT_INFINITE else 0
                decoded.callback = drawableCallback
                if (!loopContinuously) {
                    decoded.registerAnimationCallback(object : Animatable2.AnimationCallback() {
                        override fun onAnimationEnd(drawable: Drawable?) {
                            finished.complete(Unit)
                        }
                    })
                }
                activeDrawable = decoded
                decoded.start()
                if (loopContinuously) awaitCancellation()

                // A missed end callback must not keep a stopped drawable on its last frame.
                // Observe actual playback rather than imposing a duration on the imported GIF.
                do {
                    withTimeoutOrNull(5_000L) { finished.await() }
                } while (!finished.isCompleted && decoded.isRunning)
            } finally {
                decoded.clearAnimationCallbacks()
                decoded.stop()
                decoded.callback = null
                mainHandler.removeCallbacksAndMessages(decoded)
                if (activeDrawable === decoded) activeDrawable = null
            }
        }
    }

    val live = activeDrawable
    if (live == null) {
        AvatarFirstFrame(frame0)
        return
    }
    Canvas(modifier = Modifier.fillMaxSize()) {
        // Read in draw so frame invalidations do not recompose the medallion.
        drawTick
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val iw = live.intrinsicWidth.takeIf { it > 0 }?.toFloat() ?: size.width
        val ih = live.intrinsicHeight.takeIf { it > 0 }?.toFloat() ?: size.height
        val scale = max(size.width / iw, size.height / ih)
        val drawW = (iw * scale).roundToInt().coerceAtLeast(1)
        val drawH = (ih * scale).roundToInt().coerceAtLeast(1)
        val left = ((size.width - drawW) / 2f).roundToInt()
        val top = ((size.height - drawH) / 2f).roundToInt()
        drawIntoCanvas { canvas ->
            live.setBounds(left, top, left + drawW, top + drawH)
            live.draw(canvas.nativeCanvas)
        }
    }
}

/** Android 8.0–8.1 uses Coil's registered GifDecoder. */
@Composable
private fun LegacyCoilAnimatedAvatarPlayer(
    file: File,
    targetPx: Int,
    loopContinuously: Boolean,
    idlePreviewTriggerKey: Int,
    consumeIdlePreview: (Int) -> Boolean,
    frame0: ImageBitmap,
) {
    val context = LocalContext.current
    var idleBurst by remember { mutableStateOf<CompletableDeferred<Unit>?>(null) }

    LaunchedEffect(loopContinuously, idlePreviewTriggerKey) {
        if (loopContinuously) return@LaunchedEffect
        var playNow = consumeIdlePreview(idlePreviewTriggerKey)
        while (true) {
            if (!playNow) delay(nextIdleRestMs())
            playNow = false
            val finished = CompletableDeferred<Unit>()
            try {
                idleBurst = finished
                finished.await()
            } finally {
                if (idleBurst === finished) idleBurst = null
            }
        }
    }

    val burst = idleBurst
    if (loopContinuously || burst != null) {
        val request = remember(context, loopContinuously, burst) {
            ImageRequest.Builder(context)
                .data(file)
                .size(targetPx)
                .repeatCount(if (loopContinuously) AnimatedImageDrawable.REPEAT_INFINITE else 0)
                .apply { if (burst != null) onAnimationEnd { burst.complete(Unit) } }
                .crossfade(false)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
        }
        val firstFrame = remember(frame0) { BitmapPainter(frame0) }
        AsyncImage(
            model = request,
            placeholder = firstFrame,
            error = firstFrame,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            onError = { burst?.complete(Unit) },
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        AvatarFirstFrame(frame0)
    }
}

@Composable
private fun AvatarFirstFrame(frame: ImageBitmap) {
    Image(
        bitmap = frame,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
    )
}

@RequiresApi(Build.VERSION_CODES.P)
private fun decodeAnimatedDrawableP(file: File, targetPx: Int): AnimatedImageDrawable? = runCatching {
    ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
        decoder.setPersonaAvatarTarget(info.size, targetPx)
    } as? AnimatedImageDrawable
}.getOrNull()

private fun nextIdleRestMs(): Long =
    MuseIdleAnimationSchedule.nextIdleRestDelayMs(Random.nextFloat())

private fun readAnimatorDurationScale(context: Context): Float = runCatching {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
}.getOrDefault(1f)
