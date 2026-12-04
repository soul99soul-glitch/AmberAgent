package app.amber.feature.ui.adaptive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Three-tier foldable / wide-screen adaptive layout engine for Personal Agent ("Dialogue + Unfold"):
 *
 * - [ShellTier.COMPACT] (`widthDp < 600`): 100% preserves phone single-column shell & sheets.
 * - [ShellTier.MEDIUM] (`600 <= widthDp < 920`): centered comfortable reading column
 *   (`min(w - 48, 600)` snapped to 4dp) + right-side on-demand overlay stage (`clamp(w * 0.58, 380, 480)`).
 * - [ShellTier.EXPANDED] (`widthDp >= 920`): fixed reading column (`clamp(w - 380, 480, 560)` snapped to 4dp)
 *   + right-side inline companion stage (`max(360, w - readingWidth)`). Opening/closing the inline stage
 *   never alters [ShellLayout.readingWidthDp] — it translates purely via `translationX` for zero reflow.
 * - [ShellLayout.compactHeader]: wide & short screens (`heightDp < 720 && tier != COMPACT`) tighten the top bar
 *   to preserve vertical reading space.
 */
enum class ShellTier {
    COMPACT,
    MEDIUM,
    EXPANDED,
}

enum class StageMode {
    SHEET,
    OVERLAY,
    INLINE,
}

@Immutable
data class ShellLayout(
    val tier: ShellTier,
    val windowWidthDp: Int,
    val windowHeightDp: Int,
    val readingWidthDp: Int,
    val stageMode: StageMode,
    val stageWidthDp: Int,
    val compactHeader: Boolean,
)

const val COMPACT_MAX_WIDTH_DP: Int = 600
const val EXPANDED_MIN_WIDTH_DP: Int = 920
const val COMPACT_HEADER_MAX_HEIGHT_DP: Int = 720
const val WIDE_DRAWER_WIDTH_DP: Int = 320
const val WIDE_STAGE_PINNED_PREF_KEY: String = "wide_stage_pinned"

internal fun snap4(value: Float): Int = (value / 4f).roundToInt() * 4

internal fun resolveShellLayout(widthDp: Float, heightDp: Float): ShellLayout {
    val safeW = if (widthDp.isFinite() && widthDp > 0f) widthDp.roundToInt() else 0
    val safeH = if (heightDp.isFinite() && heightDp > 0f) heightDp.roundToInt() else 0

    if (safeW < COMPACT_MAX_WIDTH_DP) {
        return ShellLayout(
            tier = ShellTier.COMPACT,
            windowWidthDp = safeW,
            windowHeightDp = safeH,
            readingWidthDp = safeW,
            stageMode = StageMode.SHEET,
            stageWidthDp = 0,
            compactHeader = false,
        )
    }

    val compactHeader = safeH > 0 && safeH < COMPACT_HEADER_MAX_HEIGHT_DP

    if (safeW < EXPANDED_MIN_WIDTH_DP) {
        val readingWidth = snap4(min((safeW - 48).toFloat(), 600f))
        val stageWidth = snap4((safeW * 0.58f).coerceIn(380f, 480f))
        return ShellLayout(
            tier = ShellTier.MEDIUM,
            windowWidthDp = safeW,
            windowHeightDp = safeH,
            readingWidthDp = readingWidth,
            stageMode = StageMode.OVERLAY,
            stageWidthDp = stageWidth,
            compactHeader = compactHeader,
        )
    }

    // Expanded (w >= 920): conversation reading width stays invariant across inline stage open/close
    // (e.g. 940dp -> 560dp reading + 380dp stage); only translationX shifts for zero reflow.
    val readingWidth = snap4((safeW - 380).coerceIn(480, 560).toFloat())
    val stageWidth = max(360, safeW - readingWidth)
    return ShellLayout(
        tier = ShellTier.EXPANDED,
        windowWidthDp = safeW,
        windowHeightDp = safeH,
        readingWidthDp = readingWidth,
        stageMode = StageMode.INLINE,
        stageWidthDp = stageWidth,
        compactHeader = compactHeader,
    )
}

/**
 * Zero-reflow horizontal offset for the conversation column:
 * - [ShellTier.COMPACT]: always `0`
 * - [StageMode.INLINE] with stage open: slides flush-left to `0`
 * - Otherwise (medium or expanded with stage closed): centered in window.
 */
internal fun conversationOffsetX(layout: ShellLayout, inlineStageOpen: Boolean): Int {
    if (layout.tier == ShellTier.COMPACT) return 0
    if (layout.stageMode == StageMode.INLINE && inlineStageOpen) return 0
    return max(0, ((layout.windowWidthDp - layout.readingWidthDp) / 2f).roundToInt())
}

@Immutable
internal data class FoldableShellContext(
    val layout: ShellLayout,
    val inlineStageOpen: Boolean,
    val conversationOffsetXDp: Int,
) {
    val isWide: Boolean get() = layout.tier != ShellTier.COMPACT
}

internal val LocalFoldableShellContext = staticCompositionLocalOf<FoldableShellContext?> { null }

@Composable
internal fun rememberWindowShellLayout(): ShellLayout {
    val windowInfo = LocalWindowInfo.current
    val density = LocalDensity.current
    val layout by remember(windowInfo, density) {
        derivedStateOf {
            val size = windowInfo.containerSize
            with(density) {
                resolveShellLayout(
                    widthDp = size.width.toDp().value,
                    heightDp = size.height.toDp().value,
                )
            }
        }
    }
    return layout
}
