package app.amber.feature.ui.pages.chat

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.max

@Immutable
internal data class ChatImeTimelineGeometry(
    val currentBottomInsetPx: Int,
    val settledBottomInsetPx: Int,
    val timelineTranslationYPx: Float,
    val isImeAnimating: Boolean,
)

/**
 * Computes layout-phase vs GPU-layer IME geometry for a reverseLayout chat timeline.
 *
 * - The composer and bottom overlays always track [currentBottomInsetPx] = `max(ime, navBars)`
 *   so the 0..navBar overlap zone has zero double-subtraction or secondary bounce.
 * - While an IME transition is in flight (and GPU translation is safe), [settledBottomInsetPx]
 *   stays anchored to `navBottomPx` so `LazyColumn` does not re-measure across all 120Hz frames;
 *   [timelineTranslationYPx] shifts the timeline GPU layer 1:1 with the IME edge and hands off
 *   with 0px delta on the single settled frame.
 */
internal fun resolveChatImeTimelineGeometry(
    imeBottomPx: Int,
    imeTargetBottomPx: Int,
    navBottomPx: Int,
    imeSettledFallback: Boolean,
    allowGpuTranslation: Boolean,
): ChatImeTimelineGeometry {
    val safeIme = imeBottomPx.coerceAtLeast(0)
    val safeTarget = imeTargetBottomPx.coerceAtLeast(0)
    val safeNav = navBottomPx.coerceAtLeast(0)
    val currentBottom = max(safeIme, safeNav)
    val isAnimating = !imeSettledFallback && safeIme != safeTarget
    val settledBottom = when {
        !allowGpuTranslation -> currentBottom
        isAnimating -> safeNav
        else -> currentBottom
    }
    val translationY = -(currentBottom - settledBottom).toFloat()
    return ChatImeTimelineGeometry(
        currentBottomInsetPx = currentBottom,
        settledBottomInsetPx = settledBottom,
        timelineTranslationYPx = translationY,
        isImeAnimating = isAnimating,
    )
}

@Stable
internal class ChatImeInsetsController(
    private val imeInsets: WindowInsets,
    private val imeTargetInsets: WindowInsets,
    private val navInsets: WindowInsets,
    private val density: Density,
    private val allowGpuTranslation: State<Boolean>,
) {
    internal var composerHeightPx by mutableIntStateOf(0)
    internal var bottomOverlayHeightPx by mutableIntStateOf(0)
    internal var imeSettledFallback by mutableStateOf(false)

    private val settledBottomInsetPxState: State<Int> = derivedStateOf {
        resolveChatImeTimelineGeometry(
            imeBottomPx = imeInsets.getBottom(density),
            imeTargetBottomPx = imeTargetInsets.getBottom(density),
            navBottomPx = navInsets.getBottom(density),
            imeSettledFallback = imeSettledFallback,
            allowGpuTranslation = allowGpuTranslation.value,
        ).settledBottomInsetPx
    }

    private val restingBottomClearancePxState: State<Int> = derivedStateOf {
        composerHeightPx + bottomOverlayHeightPx + navInsets.getBottom(density).coerceAtLeast(0)
    }

    /**
     * Bottom clearance committed to LazyColumn's `contentPadding` and `ChatSendStage`.
     * Reserve room for the floating dock at the end of the list without clipping the viewport there.
     * Backed by [derivedStateOf] so 120Hz in-flight IME frames do not invalidate LazyColumn measure.
     */
    fun settledBottomClearancePx(): Int =
        composerHeightPx + bottomOverlayHeightPx + settledBottomInsetPxState.value

    /** Resting clearance for the timeline controls floating above the dock. */
    fun restingBottomClearancePx(): Int = restingBottomClearancePxState.value

    /** Current unified `max(ime, navigationBars)` bottom inset in pixels (read in layout/draw only). */
    fun currentBottomInsetPx(): Int = max(
        imeInsets.getBottom(density).coerceAtLeast(0),
        navInsets.getBottom(density).coerceAtLeast(0),
    )

    /** Live upward translation (<= 0f) for LazyColumn GPU layer; 0f whenever settled. */
    fun timelineTranslationYPx(): Float {
        val current = currentBottomInsetPx()
        val settled = settledBottomInsetPxState.value
        return -(current - settled).toFloat()
    }

    /** Live upward offset (>= 0f) above the resting navigation bar for bottom-docked overlays. */
    fun imeAboveNavPx(): Float {
        val nav = navInsets.getBottom(density).coerceAtLeast(0)
        val current = currentBottomInsetPx()
        return (current - nav).coerceAtLeast(0).toFloat()
    }

    /**
     * Deferred [PaddingValues] exposing the live bottom clearance for overlays/volume scroll
     * without reading IME insets during composition.
     */
    val liveInnerPadding: PaddingValues = object : PaddingValues {
        override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = 0.dp
        override fun calculateTopPadding(): Dp = 0.dp
        override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = 0.dp
        override fun calculateBottomPadding(): Dp = with(density) {
            (composerHeightPx + currentBottomInsetPx()).toDp()
        }
    }

    /** Deferred [PaddingValues] anchored at the resting bottom bar height (for GPU-translated overlays). */
    val restingInnerPadding: PaddingValues = object : PaddingValues {
        override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = 0.dp
        override fun calculateTopPadding(): Dp = 0.dp
        override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = 0.dp
        override fun calculateBottomPadding(): Dp = with(density) {
            restingBottomClearancePx().toDp()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberChatImeInsetsController(
    listState: LazyListState,
    sendStage: ChatSendStageState?,
): ChatImeInsetsController {
    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    val navInsets = WindowInsets.navigationBars
    val density = LocalDensity.current
    val allowGpuTranslation = remember(listState, sendStage) {
        derivedStateOf {
            val sendStageBusy = sendStage?.isActive == true || sendStage?.isPending == true
            val clampedAtTopOfLongChat = listState.canScrollBackward && !listState.canScrollForward
            !sendStageBusy && !clampedAtTopOfLongChat
        }
    }
    val controller = remember(imeInsets, imeTargetInsets, navInsets, density, allowGpuTranslation) {
        ChatImeInsetsController(
            imeInsets = imeInsets,
            imeTargetInsets = imeTargetInsets,
            navInsets = navInsets,
            density = density,
            allowGpuTranslation = allowGpuTranslation,
        )
    }
    // Bulletproof fallback for OEMs where imeAnimationTarget never matches ime after settling:
    // if imeBottom stays non-zero and unchanged while differing from imeTarget for >120ms,
    // commit the settled layout so hit-testing and scroll bounds never remain offset.
    LaunchedEffect(controller, imeInsets, imeTargetInsets, density) {
        snapshotFlow {
            imeInsets.getBottom(density) to imeTargetInsets.getBottom(density)
        }.collectLatest { (bottom, target) ->
            if (bottom == target) {
                controller.imeSettledFallback = false
            } else {
                controller.imeSettledFallback = false
                delay(IME_SETTLE_FALLBACK_MS)
                controller.imeSettledFallback = true
            }
        }
    }
    return controller
}

/**
 * Chat stage that measures the composer and floating dock independently:
 * 1. [timeline]: full-screen message list (constant viewport height; never re-measured by Scaffold).
 * 2. [topOverlay]: full-screen floating header & top panels (0 re-measures on IME frames).
 * 3. [bottomOverlay]: floats directly above the composer; its height only reserves space at the end of the timeline.
 * 4. [composer]: measured at its natural height and placed in layout-placement phase at
 *    `height - composerHeight - max(ime, navBars)` with a solid [backdropColor] skirt beneath it.
 *    The input box itself owns its opaque surface so floating suggestion chips stay over the timeline.
 */
@Composable
internal fun ChatImeStageLayout(
    imeController: ChatImeInsetsController,
    backdropColor: Color,
    modifier: Modifier = Modifier,
    timeline: @Composable () -> Unit,
    topOverlay: @Composable () -> Unit,
    bottomOverlay: @Composable () -> Unit,
    composer: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            timeline()
            topOverlay()
            Box(
                modifier = Modifier.drawBehind {
                    val skirtHeight = imeController.currentBottomInsetPx().toFloat()
                    if (skirtHeight > 0f) {
                        drawRect(
                            color = backdropColor,
                            topLeft = Offset(0f, size.height),
                            size = Size(size.width, skirtHeight),
                        )
                    }
                },
            ) {
                composer()
            }
            Box { bottomOverlay() }
        },
    ) { measurables, constraints ->
        val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val composerConstraints = constraints.copy(minHeight = 0)
        val composerPlaceable = measurables[2].measure(composerConstraints)
        val bottomOverlayPlaceable = measurables[3].measure(
            composerConstraints.copy(maxHeight = (constraints.maxHeight - composerPlaceable.height).coerceAtLeast(0)),
        )
        // Publish both heights before the timeline measures its content padding.
        imeController.composerHeightPx = composerPlaceable.height
        imeController.bottomOverlayHeightPx = bottomOverlayPlaceable.height
        val timelinePlaceable = measurables[0].measure(constraints)
        val topOverlayPlaceable = measurables[1].measure(looseConstraints)

        val layoutWidth = constraints.maxWidth
        val layoutHeight = constraints.maxHeight
        layout(layoutWidth, layoutHeight) {
            timelinePlaceable.placeRelative(0, 0)
            // Reading IME/nav insets ONLY in placement keeps composer measure count at 0
            // across every single 120Hz IME animation frame.
            val bottomInsetPx = imeController.currentBottomInsetPx()
            val composerY = (layoutHeight - composerPlaceable.height - bottomInsetPx)
                .coerceAtLeast(0)
            bottomOverlayPlaceable.placeRelative(0, (composerY - bottomOverlayPlaceable.height).coerceAtLeast(0))
            topOverlayPlaceable.placeRelative(0, 0)
            composerPlaceable.placeRelative(0, composerY)
        }
    }
}

private const val IME_SETTLE_FALLBACK_MS = 140L
