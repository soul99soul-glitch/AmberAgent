package app.amber.feature.ui.adaptive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy

/**
 * Legacy permanent two-pane session-list scene has been retired for Personal Agent foldables.
 *
 * Navigation routes now always compose in a single-pane stack so the unfolded screen never
 * pins a permanent left session list beside the Personal Agent conversation; instead,
 * [resolveShellLayout] + [FoldableShellContext] drive the centered breathing reading column,
 * on-demand left workspace drawer (320dp), and unified right companion stage.
 */
internal val ChatReadingWidth: Dp = 760.dp

/**
 * Extra horizontal gutter for standalone chat surfaces not already constrained by
 * [LocalFoldableShellContext]. Inside Personal Agent's wide reading column, width is already
 * fixed to [ShellLayout.readingWidthDp], so extra gutter is zero.
 */
internal fun chatReadingGutter(paneWidth: Dp): Dp =
    ((paneWidth - ChatReadingWidth) / 2).coerceAtLeast(0.dp)

@Composable
internal fun currentChatPaneWidth(): Dp {
    LocalFoldableShellContext.current?.let { shell ->
        if (shell.isWide) return shell.effectiveReadingWidthDp.dp
    }
    val width = LocalWindowInfo.current.containerSize.width
    return with(LocalDensity.current) { width.toDp() }
}

/** Scene strategies for [androidx.navigation3.ui.NavDisplay]: always single-pane. */
@Composable
internal fun rememberAdaptiveSceneStrategies(): List<SceneStrategy<NavKey>> =
    remember { listOf(SinglePaneSceneStrategy()) }
