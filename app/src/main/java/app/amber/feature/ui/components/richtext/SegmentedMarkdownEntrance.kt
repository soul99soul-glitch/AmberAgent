package app.amber.feature.ui.components.richtext

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.amber.core.service.ConversationPresentationRevealTracker
import app.amber.feature.ui.components.message.UIGenerationMotion
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Scopes UI reveal-lease acquisition to the active conversation timeline. */
internal data class ConversationPresentationRevealHost(
    val conversationId: Uuid,
    val tracker: ConversationPresentationRevealTracker,
)

internal val LocalConversationPresentationReveal =
    staticCompositionLocalOf<ConversationPresentationRevealHost?> { null }

/**
 * Motion constants for per-block segmented reply delivery (`ReplyDeliveryMode.SEGMENTED_BLOCKS`).
 * Calibrated for an unhurried, editorial fade + soft upward float (460ms ease-out + critically
 * damped spring glide over 12dp) with a guaranteed opacity=0 first frame.
 */
internal const val SegmentedBlockEntranceAlphaDurationMs = 460
internal const val SegmentedBlockEntranceReducedAlphaDurationMs = 150
internal val SegmentedBlockEntranceSlideDistance = 12.dp
internal const val SegmentedBlockEntranceSpringDampingRatio = Spring.DampingRatioNoBouncy
internal const val SegmentedBlockEntranceSpringStiffness = 220f
internal const val SegmentedBlockEntranceSpringVisibilityThreshold = 0.005f
internal const val SegmentedBlockEntranceStaggerStepMs = 60
internal const val SegmentedBlockEntranceMaxStaggerMs = 180
internal val SegmentedBlockEntranceAlphaEasing: Easing = CubicBezierEasing(0.22f, 0.61f, 0.36f, 1f)

internal fun computeSegmentedBlockEntranceDelayMs(staggerIndex: Int): Int =
    (staggerIndex.coerceAtLeast(0) * SegmentedBlockEntranceStaggerStepMs)
        .coerceAtMost(SegmentedBlockEntranceMaxStaggerMs)

/**
 * Tracks which top-level Markdown / widget blocks within a single live assistant message have
 * already entered so:
 * - Each newly committed segmented block animates in once with a smooth fade + upward float.
 * - Previously committed blocks stay rock-solid and never re-animate when new blocks append or
 *   when LazyColumn recycles and recomposes the message.
 * - When [skipInitialMountBatch] is true (single-bubble mode where the outer Surface already runs
 *   `assistantBubbleEntrance` for the first visible commit), the initial mount batch is seeded
 *   without double-animating, and every subsequent committed block animates individually inside
 *   the smoothly expanding bubble.
 */
class SegmentedBlockEntranceScope(
    private val skipInitialMountBatch: Boolean = false,
) {
    private val seenKeys = LinkedHashSet<String>()
    private var initialBatchSealed = !skipInitialMountBatch

    /**
     * Pure read during composition: returns true if [blockKey] should render settled immediately
     * (either already seen earlier or part of the skipped frame-0 outer-bubble mount batch).
     */
    fun shouldSkipEntrance(blockKey: String): Boolean {
        if (blockKey in seenKeys) return true
        return !initialBatchSealed
    }

    /**
     * Pure read during composition: returns the 0-based stagger index of [blockKey] among the
     * unseen keys in [batchKeys] so multiple blocks flushed in the same commit ripple gently.
     */
    fun peekBatchStaggerIndex(blockKey: String, batchKeys: List<String>): Int {
        if (shouldSkipEntrance(blockKey)) return 0
        var unseenOrder = 0
        for (candidate in batchKeys) {
            if (candidate == blockKey) return unseenOrder
            if (candidate !in seenKeys) {
                unseenOrder++
            }
        }
        return unseenOrder
    }

    /**
     * Called from a Compose `SideEffect` after a real (non-placeholder) render pass commits.
     * Records all rendered [keys] as seen and seals the initial mount batch.
     */
    fun commitRenderedKeys(keys: List<String>) {
        if (keys.isEmpty()) return
        seenKeys.addAll(keys)
        initialBatchSealed = true
    }

    fun hasSeen(blockKey: String): Boolean = blockKey in seenKeys
}

/**
 * Bounded per-message registry keeping [SegmentedBlockEntranceScope] alive across LazyColumn
 * scroll-out/in cycles for active turns without unbounded memory growth.
 */
internal class SegmentedBlockEntranceRegistry(
    private val maxEntries: Int = 48,
) {
    private val lock = Any()
    private val scopes = object : LinkedHashMap<String, SegmentedBlockEntranceScope>(
        maxEntries,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, SegmentedBlockEntranceScope>?,
        ): Boolean = size > maxEntries
    }

    fun obtain(
        scopeId: String,
        skipInitialMountBatch: Boolean,
    ): SegmentedBlockEntranceScope = synchronized(lock) {
        scopes.getOrPut(scopeId) {
            SegmentedBlockEntranceScope(skipInitialMountBatch = skipInitialMountBatch)
        }
    }

    fun clear() = synchronized(lock) {
        scopes.clear()
    }
}

internal val GlobalSegmentedBlockEntranceRegistry = SegmentedBlockEntranceRegistry()

/**
 * Per-block entrance modifier used in `ReplyDeliveryMode.SEGMENTED_BLOCKS`:
 * commits frame 0 at `alpha = 0f` (waiting one frame via [withFrameNanos] so Markdown layout
 * completes before frame 0 ticks), then gently fades in over [SegmentedBlockEntranceAlphaDurationMs]
 * while gliding upward from [SegmentedBlockEntranceSlideDistance]. Respects system reduce-motion.
 */
internal fun Modifier.segmentedBlockEntrance(
    animate: Boolean,
    staggerIndex: Int = 0,
): Modifier = composed {
    if (!animate) return@composed this
    val revealHost = LocalConversationPresentationReveal.current
    val context = LocalContext.current
    val reduceMotion = remember(context) { UIGenerationMotion.isReduceMotionEnabled(context) }
    val alphaProgress = remember { Animatable(0f) }
    val motionProgress = remember { Animatable(if (reduceMotion) 1f else 0f) }
    var entranceFinished by remember { mutableStateOf(false) }
    val activeLease = remember { AtomicReference<ConversationPresentationRevealTracker.Lease?>(null) }
    DisposableEffect(revealHost, entranceFinished) {
        val lease = if (!entranceFinished) {
            revealHost?.tracker?.acquireReveal(revealHost.conversationId)
        } else {
            null
        }
        activeLease.getAndSet(lease)?.release()
        onDispose {
            activeLease.compareAndSet(lease, null)
            lease?.release()
        }
    }
    LaunchedEffect(Unit) {
        try {
            if (alphaProgress.value < 1f || motionProgress.value < 1f) {
                withFrameNanos { }
                val delayMs = if (reduceMotion) 0 else computeSegmentedBlockEntranceDelayMs(staggerIndex)
                if (delayMs > 0) {
                    delay(delayMs.toLong())
                }
                if (reduceMotion) {
                    alphaProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = SegmentedBlockEntranceReducedAlphaDurationMs,
                            easing = SegmentedBlockEntranceAlphaEasing,
                        ),
                    )
                } else {
                    coroutineScope {
                        launch {
                            alphaProgress.animateTo(
                                targetValue = 1f,
                                animationSpec = tween(
                                    durationMillis = SegmentedBlockEntranceAlphaDurationMs,
                                    easing = SegmentedBlockEntranceAlphaEasing,
                                ),
                            )
                        }
                        launch {
                            motionProgress.animateTo(
                                targetValue = 1f,
                                animationSpec = spring(
                                    dampingRatio = SegmentedBlockEntranceSpringDampingRatio,
                                    stiffness = SegmentedBlockEntranceSpringStiffness,
                                    visibilityThreshold = SegmentedBlockEntranceSpringVisibilityThreshold,
                                ),
                            )
                        }
                    }
                }
            }
        } finally {
            entranceFinished = true
            activeLease.getAndSet(null)?.release()
        }
    }
    this.graphicsLayer {
        alpha = alphaProgress.value
        translationY = if (reduceMotion) {
            0f
        } else {
            SegmentedBlockEntranceSlideDistance.toPx() * (1f - motionProgress.value)
        }
    }
}
