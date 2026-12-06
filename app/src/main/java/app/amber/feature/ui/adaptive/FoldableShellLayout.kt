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
 * - [ShellTier.MEDIUM] (`600 <= widthDp < 920`): unfolded book-style foldable non-modal split-pane
 *   ([StageMode.INLINE]) with a compact right sidebar (`clamp(w * 0.33, 280, 340)` snapped to 4dp)
 *   and an interactive left conversation column that smoothly adapts via `weight(1f)`.
 * - [ShellTier.EXPANDED] (`widthDp >= 920`): landscape foldable / tablet non-modal split-pane
 *   ([StageMode.INLINE]) with the same compact Muse-style right sidebar (`clamp(w * 0.33, 280, 340)`)
 *   and comfortable reading column (`min(w - 48, 680)` snapped to 4dp).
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
const val WIDE_SPLIT_STAGE_FRACTION: Float = 0.33f
const val WIDE_SPLIT_STAGE_MIN_WIDTH_DP: Int = 280
const val WIDE_SPLIT_STAGE_MAX_WIDTH_DP: Int = 340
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
    val stageWidth = snap4(
        (safeW * WIDE_SPLIT_STAGE_FRACTION).coerceIn(
            WIDE_SPLIT_STAGE_MIN_WIDTH_DP.toFloat(),
            WIDE_SPLIT_STAGE_MAX_WIDTH_DP.toFloat(),
        ),
    )

    if (safeW < EXPANDED_MIN_WIDTH_DP) {
        val readingWidth = snap4(min((safeW - 48).toFloat(), 640f))
        return ShellLayout(
            tier = ShellTier.MEDIUM,
            windowWidthDp = safeW,
            windowHeightDp = safeH,
            readingWidthDp = readingWidth,
            stageMode = StageMode.INLINE,
            stageWidthDp = stageWidth,
            compactHeader = compactHeader,
        )
    }

    val readingWidth = snap4(min((safeW - 48).toFloat(), 680f))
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

internal fun isInlineSplitPaneLayout(layout: ShellLayout): Boolean =
    layout.tier != ShellTier.COMPACT && layout.stageMode == StageMode.INLINE

/**
 * Hides the centered top-bar Personal Agent avatar when the right split-pane already renders
 * the Persona Avatar Hero, avoiding duplicate avatars side-by-side (aligned with Muse macOS).
 */
internal fun shouldHideTopBarPersonaAvatar(
    layout: ShellLayout,
    stageState: ChatStageState,
): Boolean = isInlineSplitPaneLayout(layout) &&
    stageState.isOpen &&
    stageState.content == StageContentKind.PERSONA

/**
 * Hides the redundant bottom-left `对话 / 任务 / 动态` pill when the right split-pane already
 * hosts Tasks/Notes (via the Muse-style Persona sidebar or standalone Tasks/Notes stage);
 * smoothly restores it whenever the right sidebar closes.
 */
internal fun shouldShowBottomModeTabs(
    layout: ShellLayout,
    stageState: ChatStageState,
): Boolean = !(isInlineSplitPaneLayout(layout) &&
    stageState.isOpen &&
    (stageState.content == StageContentKind.PERSONA ||
        stageState.content == StageContentKind.TASKS ||
        stageState.content == StageContentKind.NOTES))

internal fun effectiveLeftPaneWidthDp(layout: ShellLayout, inlineStageOpen: Boolean): Int {
    if (layout.tier == ShellTier.COMPACT) return layout.windowWidthDp
    if (layout.stageMode == StageMode.INLINE && inlineStageOpen) {
        return max(0, layout.windowWidthDp - layout.stageWidthDp)
    }
    return layout.windowWidthDp
}

internal fun effectiveReadingWidthDp(layout: ShellLayout, inlineStageOpen: Boolean): Int {
    val paneWidth = effectiveLeftPaneWidthDp(layout, inlineStageOpen)
    if (layout.tier == ShellTier.COMPACT) return paneWidth
    return min(layout.readingWidthDp, paneWidth)
}

/**
 * Horizontal offset of the conversation column inside the window:
 * - [ShellTier.COMPACT]: always `0`
 * - [StageMode.INLINE] with stage open: centered within the remaining left split pane (`windowWidth - stageWidth`)
 * - Otherwise: centered in the full window.
 */
internal fun conversationOffsetX(layout: ShellLayout, inlineStageOpen: Boolean): Int {
    if (layout.tier == ShellTier.COMPACT) return 0
    val paneWidth = effectiveLeftPaneWidthDp(layout, inlineStageOpen)
    val readingWidth = effectiveReadingWidthDp(layout, inlineStageOpen)
    return max(0, ((paneWidth - readingWidth) / 2f).roundToInt())
}

@Immutable
internal data class FoldableShellContext(
    val layout: ShellLayout,
    val inlineStageOpen: Boolean,
    val conversationOffsetXDp: Int,
    val effectiveReadingWidthDp: Int = effectiveReadingWidthDp(layout, inlineStageOpen),
) {
    val isWide: Boolean get() = layout.tier != ShellTier.COMPACT
}

internal val LocalFoldableShellContext = staticCompositionLocalOf<FoldableShellContext?> { null }

/**
 * Lightweight process-local tracker reporting whether Personal Agent is currently displayed
 * in an unfolded wide inline split-pane, so [app.amber.core.automation.display.PhoneDisplaySessionFactory]
 * can pick the `720x1008` (`1:1.4`) docked virtual display size without coupling DI to Compose.
 */
object FoldableViewportTracker {
    @Volatile
    var isInlineSplitPane: Boolean? = null
}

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
