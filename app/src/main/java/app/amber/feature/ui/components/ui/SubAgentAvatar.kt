package app.amber.feature.ui.components.ui

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.amber.feature.subagent.SubAgentPixelSpriteCatalog
import app.amber.feature.subagent.SubAgentRunStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.coroutines.coroutineContext

/**
 * 16×16 Dragon-Quest RPG pixel character avatar (24 distinct characters) with
 * character-matched HSB palettes, subtle identity hue drift, and per-character
 * `HOP` / `BREATHE` / `FLOAT` run-cycle motion while [SubAgentRunStatus.RUNNING].
 */
@Composable
fun SubAgentAvatar(
    id: String,
    name: String,
    modifier: Modifier = Modifier,
    avatarSize: Dp = 20.dp,
    status: SubAgentRunStatus? = null,
    showBadgeBackground: Boolean = false,
) {
    val identity = remember(id, name) {
        when {
            SubAgentPixelSpriteCatalog.spriteIndexForName(name) != null -> {
                if (id.isNotBlank()) "dq:${name.trim()}|$id" else "dq:${name.trim()}"
            }
            SubAgentPixelSpriteCatalog.spriteIndexForName(id) != null -> id
            id.isNotBlank() -> id
            else -> name.ifBlank { "dynamic:subagent" }
        }
    }
    val spriteIndex = remember(identity) { SubAgentPixelSpriteCatalog.spriteIndex(identity) }
    val art = remember(spriteIndex) { SubAgentPixelSpriteCatalog.arts[spriteIndex] }
    val colors = remember(spriteIndex, identity) { resolveSpriteColors(art, identity) }
    val backgroundTint = remember(spriteIndex, identity) { resolveBackgroundColor(art, identity) }

    val animating = status == SubAgentRunStatus.RUNNING
    val phase = remember(identity) { SubAgentPixelSpriteCatalog.animationPhase(identity) }
    val intervalMs = remember(identity) { SubAgentPixelSpriteCatalog.frameIntervalMs(identity) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    var step by remember(identity, animating) { mutableIntStateOf(0) }
    LaunchedEffect(animating, identity, intervalMs, lifecycle) {
        if (!animating) return@LaunchedEffect
        val motionScale = coroutineContext[MotionDurationScale]
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { (motionScale?.scaleFactor ?: 1f) > 0f }.collectLatest { allowMotion ->
                if (!allowMotion) return@collectLatest
                step = phase
                try {
                    while (true) {
                        delay(intervalMs)
                        step = (step + 1) % SubAgentPixelSpriteCatalog.ANIMATION_STEP_COUNT
                    }
                } finally {
                    step = 0
                }
            }
        }
    }

    val alpha = when (status) {
        SubAgentRunStatus.FAILED,
        SubAgentRunStatus.CANCELLED,
        SubAgentRunStatus.TIMED_OUT,
        SubAgentRunStatus.INTERRUPTED -> 0.54f
        else -> 1f
    }

    val canvasContent: @Composable (Modifier) -> Unit = { canvasModifier ->
        Canvas(modifier = canvasModifier) {
            if (size.width <= 0f || size.height <= 0f) return@Canvas
            val sequence = art.motion.stepSequence
            val frame = if (animating) sequence[step % sequence.size] else 0
            val rowShift = when (frame) {
                1 -> 1
                2 -> -1
                else -> 0
            }
            val grid = SubAgentPixelSpriteCatalog.GRID_SIZE
            val cell = minOf(size.width, size.height) / grid
            val left = (size.width - cell * grid) / 2f
            val top = (size.height - cell * grid) / 2f

            for (dstRow in 0 until grid) {
                val srcRow = dstRow - rowShift
                if (srcRow !in 0 until art.rows.size) continue
                val row = art.rows[srcRow]
                val maxCol = minOf(row.length, grid)
                for (col in 0 until maxCol) {
                    val color = when (row[col]) {
                        '@' -> colors.ink
                        '#' -> colors.body
                        '+' -> colors.accent
                        '*' -> colors.highlight
                        else -> null
                    } ?: continue
                    drawRect(
                        color = color.copy(alpha = color.alpha * alpha),
                        topLeft = Offset(left + col * cell, top + dstRow * cell),
                        // Slight overlap prevents hairline gaps on non-integer density scaling.
                        size = Size(cell + 0.35f, cell + 0.35f),
                    )
                }
            }
        }
    }

    if (showBadgeBackground) {
        val cornerRadius = (avatarSize.value * 0.26f).coerceIn(4f, 8f).dp
        Box(
            modifier = modifier
                .size(avatarSize)
                .clip(RoundedCornerShape(cornerRadius))
                .background(backgroundTint),
            contentAlignment = Alignment.Center,
        ) {
            canvasContent(Modifier.size(avatarSize).padding((avatarSize.value * 0.08f).dp))
        }
    } else {
        canvasContent(modifier.size(avatarSize))
    }
}

private data class ResolvedSpriteColors(
    val ink: Color,
    val body: Color,
    val accent: Color,
    val highlight: Color,
)

private fun resolveSpriteColors(
    art: SubAgentPixelSpriteCatalog.SpriteArt,
    identity: String,
): ResolvedSpriteColors {
    val palette = art.palette
    val drift = SubAgentPixelSpriteCatalog.hueDrift(identity)
    val hue = SubAgentPixelSpriteCatalog.wrappedHue(palette.hue + drift)
    val accentHue = SubAgentPixelSpriteCatalog.wrappedHue(palette.accentHue + drift)
    return ResolvedSpriteColors(
        ink = hsbColor(hue, (palette.saturation + 0.15).coerceAtMost(1.0), 0.24),
        body = hsbColor(hue, palette.saturation, 0.80),
        accent = hsbColor(accentHue, palette.accentSaturation, 0.88),
        highlight = hsbColor(hue, palette.saturation.coerceAtMost(0.10), 0.99),
    )
}

private fun resolveBackgroundColor(
    art: SubAgentPixelSpriteCatalog.SpriteArt,
    identity: String,
): Color {
    val palette = art.palette
    val hue = SubAgentPixelSpriteCatalog.wrappedHue(palette.hue + SubAgentPixelSpriteCatalog.hueDrift(identity))
    return hsbColor(hue, palette.saturation * 0.30, 0.96)
}

private fun hsbColor(hue: Double, saturation: Double, brightness: Double): Color {
    val hsv = floatArrayOf(
        (hue * 360.0).toFloat().coerceIn(0f, 360f),
        saturation.toFloat().coerceIn(0f, 1f),
        brightness.toFloat().coerceIn(0f, 1f),
    )
    return Color(AndroidColor.HSVToColor(hsv))
}
