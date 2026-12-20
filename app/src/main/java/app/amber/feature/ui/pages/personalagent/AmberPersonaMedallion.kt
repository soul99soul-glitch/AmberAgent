package app.amber.feature.ui.pages.personalagent

import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import kotlinx.coroutines.delay
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.prompts.MuseIdleAnimationSchedule
import app.amber.feature.prompts.PersonaAvatarAsset
import app.amber.feature.prompts.PersonaAvatarRuntimeState
import app.amber.feature.prompts.PersonaAvatarStatePack
import app.amber.feature.ui.theme.LocalAmberTokens
import coil3.compose.AsyncImage
import kotlin.math.roundToInt
import org.koin.core.context.GlobalContext

private class DecodedPersonaAvatarCache(
    val bytes: ByteArray,
    val bitmap: ImageBitmap?,
)

@Volatile
private var decodedPersonaAvatarCache: DecodedPersonaAvatarCache? = null

internal fun decodeCachedPersonaAvatar(bytes: ByteArray?): ImageBitmap? {
    if (bytes == null || bytes.isEmpty()) return null
    val cached = decodedPersonaAvatarCache
    if (cached != null && (cached.bytes === bytes || cached.bytes.contentEquals(bytes))) {
        return cached.bitmap
    }
    val decoded = runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
    decodedPersonaAvatarCache = DecodedPersonaAvatarCache(bytes, decoded)
    return decoded
}

@Composable
internal fun savedPersonaAvatarPack(): PersonaAvatarStatePack {
    val store = remember { GlobalContext.getOrNull()?.getOrNull<AgentPersonaAvatarStore>() }
    return store?.statePack?.collectAsStateWithLifecycle()?.value ?: PersonaAvatarStatePack()
}

private sealed interface MedallionAvatarRenderTarget {
    data class StateAsset(val asset: PersonaAvatarAsset) : MedallionAvatarRenderTarget

    data class StaticBytes(val bytes: ByteArray) : MedallionAvatarRenderTarget {
        override fun equals(other: Any?): Boolean =
            this === other || (other is StaticBytes && bytes.contentEquals(other.bytes))
        override fun hashCode(): Int = bytes.contentHashCode()
    }

    data object BuiltInFox : MedallionAvatarRenderTarget
}

/**
 * Warm editorial circular persona medallion aligned with iOS `AmberAgentPersonaMedallionView`
 * and HarmonyOS `AmberPersonaMedallion`.
 *
 * - Keeps the built-in warm editorial Amber Fox mascot 100% unchanged by default.
 * - When the user imports custom state GIF/WebP/static avatars into [AgentPersonaAvatarStore],
 *   resolves the matching slot for [runtimeState] with fallback chain, ~150ms crossfade,
 *   Muse-style idle cadence (6–12s rest on frame 0), and on-demand single-state decoding.
 */
@Composable
fun AmberPersonaMedallion(
    diameter: Dp = 64.dp,
    generating: Boolean = false,
    avatar: ByteArray? = null,
    modifier: Modifier = Modifier,
    interactionSource: InteractionSource? = null,
    animated: Boolean = true,
    runtimeState: PersonaAvatarRuntimeState = if (generating) PersonaAvatarRuntimeState.WORKING else PersonaAvatarRuntimeState.IDLE,
    occluded: Boolean = false,
    avatarPack: PersonaAvatarStatePack? = savedPersonaAvatarPack(),
    idlePreviewTriggerKey: Int = 0,
) {
    val tokens = LocalAmberTokens.current
    val accent = tokens.accent
    val hasStateAvatars = avatarPack?.assets?.isNotEmpty() == true
    val statusAccent = if (hasStateAvatars && runtimeState == PersonaAvatarRuntimeState.BLOCKED) {
        Color(0xFFE5484D)
    } else {
        accent
    }
    val showStatusRing = generating || (hasStateAvatars && runtimeState != PersonaAvatarRuntimeState.IDLE)
    val ringColor = if (tokens.isDark) tokens.floatingOutline else Color.White.copy(alpha = 0.9f)

    val resolvedAsset = remember(avatarPack, runtimeState) {
        avatarPack?.resolveAsset(runtimeState)
    }
    val density = LocalDensity.current
    val prewarmTargetPx = remember(diameter, density) {
        val px = with(density) { (diameter.toPx() * 1.25f).roundToInt() }
        MuseIdleAnimationSchedule.clampedDecodeTargetPx(px)
    }
    LaunchedEffect(avatarPack?.assets, prewarmTargetPx) {
        val assets = avatarPack?.assets?.values ?: return@LaunchedEffect
        prewarmPersonaAvatarFrame0(assets, prewarmTargetPx)
    }
    val legacyAvatar = avatar?.takeIf { it.isNotEmpty() }
        ?: avatarPack?.legacyStaticBytes?.takeIf { it.isNotEmpty() }
    val renderTarget: MedallionAvatarRenderTarget = remember(resolvedAsset, legacyAvatar) {
        when {
            resolvedAsset != null -> MedallionAvatarRenderTarget.StateAsset(resolvedAsset)
            legacyAvatar != null -> MedallionAvatarRenderTarget.StaticBytes(legacyAvatar)
            else -> MedallionAvatarRenderTarget.BuiltInFox
        }
    }
    val consumedPreviewKey = remember { androidx.compose.runtime.mutableIntStateOf(0) }

    val isBuiltInFox = renderTarget is MedallionAvatarRenderTarget.BuiltInFox
    val playbackAllowed = animated && !occluded && isAvatarPlaybackAllowed()
    // Only run continuous 60/120Hz infinite transitions while actively working/generating.
    // When idle, the built-in Amber Fox uses a Muse-style intermittent cadence (rest ~9s with
    // zero Choreographer frames, then a gentle nod) so LTPO displays drop to 1-10Hz and GPU stays cool.
    val continuousActiveAnimation = playbackAllowed && showStatusRing
    val intermittentIdleFox = playbackAllowed && !showStatusRing && isBuiltInFox
    val haloPulseState: State<Float>?
    val activeTiltState: State<Float>?
    if (continuousActiveAnimation) {
        val infiniteTransition = rememberInfiniteTransition(label = "personaMedallion")
        haloPulseState = infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1300, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "personaHaloPulse",
        )
        activeTiltState = if (isBuiltInFox) {
            infiniteTransition.animateFloat(
                initialValue = -3.2f,
                targetValue = 3.2f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1400, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "personaTilt",
            )
        } else {
            null
        }
    } else {
        haloPulseState = null
        activeTiltState = null
    }
    val idleFoxTilt = if (intermittentIdleFox) remember { Animatable(0f) } else null
    if (idleFoxTilt != null) {
        LaunchedEffect(idleFoxTilt) {
            while (true) {
                delay(9_000L)
                idleFoxTilt.animateTo(1.2f, tween(durationMillis = 800, easing = FastOutSlowInEasing))
                idleFoxTilt.animateTo(0f, tween(durationMillis = 800, easing = FastOutSlowInEasing))
            }
        }
    }

    val drawFox: @Composable () -> Unit = {
        AmberFoxCanvas(
            accent = accent,
            cream = if (tokens.isDark) Color(0xFFF5F0E8) else Color(0xFFFBF9F5),
            ink = if (tokens.isDark) Color(0xFF14110E) else tokens.ink,
            tintGlow = accent.copy(alpha = if (generating) 0.18f else 0.10f),
            headTiltDegreesProvider = { activeTiltState?.value ?: idleFoxTilt?.value ?: 0f },
            headBobFractionProvider = {
                val pulse = haloPulseState?.value
                if (pulse != null) (pulse - 0.5f) * 0.028f else 0f
            },
            modifier = Modifier.fillMaxSize().padding(diameter * 0.035f),
        )
    }
    val drawStaticAvatar: @Composable (ByteArray) -> Unit = { bytes ->
        val decodedAvatar = remember(bytes) { decodeCachedPersonaAvatar(bytes) }
        if (decodedAvatar != null) {
            Image(
                bitmap = decodedAvatar,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            var loaded by remember(bytes) { mutableStateOf(false) }
            if (!loaded) drawFox()
            AsyncImage(
                model = bytes,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onSuccess = { loaded = true },
                onError = { loaded = false },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    Box(
        modifier = modifier.size(diameter + if (showStatusRing) 8.dp else 0.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (showStatusRing) {
            Box(
                modifier = Modifier
                    .size(diameter + 8.dp)
                    .graphicsLayer {
                        val pulse = haloPulseState?.value ?: 0.5f
                        val scale = 0.98f + 0.055f * pulse
                        scaleX = scale
                        scaleY = scale
                        alpha = 0.20f + 0.24f * pulse
                    }
                    .clip(CircleShape)
                    .background(statusAccent.copy(alpha = 0.16f))
                    .border(1.25.dp, statusAccent.copy(alpha = 0.48f), CircleShape),
            )
        }

        Box(
            modifier = Modifier
                .size(diameter)
                .then(
                    if (tokens.isDark) {
                        Modifier
                    } else {
                        // Soft ambient + contact shadow instead of a platform elevation, which
                        // leaves a grey crescent under the medallion on paper themes.
                        Modifier
                            .dropShadow(
                                CircleShape,
                                Shadow(9.dp, Color.Black.copy(alpha = 0.045f), offset = DpOffset(0.dp, 3.dp)),
                            )
                            .dropShadow(
                                CircleShape,
                                Shadow(1.5.dp, Color.Black.copy(alpha = 0.04f), offset = DpOffset(0.dp, 0.75.dp)),
                            )
                    },
                )
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            if (tokens.isDark) tokens.surface2 else Color(0xFFFDFBF7),
                            if (tokens.isDark) tokens.surface else Color(0xFFF1EAE0),
                        ),
                    ),
                )
                .border(
                    width = 1.5.dp,
                    color = if (showStatusRing) statusAccent.copy(alpha = 0.55f) else ringColor,
                    shape = CircleShape,
                )
                .border(
                    width = 0.5.dp,
                    color = tokens.floatingOutline,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = renderTarget,
                animationSpec = tween(
                    durationMillis = MuseIdleAnimationSchedule.STATE_CROSSFADE_MS,
                    easing = FastOutSlowInEasing,
                ),
                label = "personaAvatarCrossfade",
            ) { target ->
                when (target) {
                    is MedallionAvatarRenderTarget.StateAsset -> {
                        PersonaSlotMediaView(
                            asset = target.asset,
                            diameter = diameter,
                            loopContinuously = runtimeState.isLoopingState,
                            animated = animated,
                            occluded = occluded || target != renderTarget,
                            idlePreviewTriggerKey = idlePreviewTriggerKey,
                            consumeIdlePreview = { request ->
                                if (request == 0 || request == consumedPreviewKey.intValue) {
                                    false
                                } else {
                                    consumedPreviewKey.intValue = request
                                    true
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (legacyAvatar != null) drawStaticAvatar(legacyAvatar) else drawFox()
                        }
                    }
                    is MedallionAvatarRenderTarget.StaticBytes -> drawStaticAvatar(target.bytes)
                    MedallionAvatarRenderTarget.BuiltInFox -> drawFox()
                }
            }
            if (interactionSource != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .indication(interactionSource, ripple(bounded = true)),
                )
            }
        }
    }
}

@Composable
private fun AmberFoxCanvas(
    accent: Color,
    cream: Color,
    ink: Color,
    tintGlow: Color,
    headTiltDegreesProvider: () -> Float,
    headBobFractionProvider: () -> Float,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier = modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val baseCy = h * 0.53f
            val basePivot = Offset(cx, baseCy)

            val glowCenter = Offset(cx, h * 0.45f)
            val glowRadius = w * 0.48f
            val glowBrush = Brush.radialGradient(
                colors = listOf(tintGlow, Color.Transparent),
                center = glowCenter,
                radius = glowRadius,
            )

            fun buildEarPaths(sign: Float): Pair<Path, Path> {
                val tipX = cx + sign * w * 0.28f
                val tipY = baseCy - h * 0.34f
                val ear = Path().apply {
                    moveTo(cx + sign * w * 0.25f, baseCy - h * 0.04f)
                    quadraticTo(
                        cx + sign * w * 0.32f,
                        baseCy - h * 0.20f,
                        tipX,
                        tipY,
                    )
                    quadraticTo(
                        cx + sign * w * 0.15f,
                        baseCy - h * 0.29f,
                        cx + sign * w * 0.06f,
                        baseCy - h * 0.15f,
                    )
                    close()
                }
                val innerEar = Path().apply {
                    moveTo(cx + sign * w * 0.21f, baseCy - h * 0.10f)
                    lineTo(tipX - sign * w * 0.02f, tipY + h * 0.04f)
                    lineTo(cx + sign * w * 0.11f, baseCy - h * 0.16f)
                    close()
                }
                return ear to innerEar
            }

            val (leftEar, leftInnerEar) = buildEarPaths(-1f)
            val (rightEar, rightInnerEar) = buildEarPaths(1f)
            val innerEarColor = cream.copy(alpha = 0.90f)

            val headW = w * 0.56f
            val headH = h * 0.43f
            val headTopLeft = Offset(cx - headW * 0.5f, baseCy - headH * 0.48f)
            val headSize = Size(headW, headH)
            val headCorner = CornerRadius(headH * 0.46f, headH * 0.46f)

            val cheekW = w * 0.46f
            val cheekH = h * 0.23f
            val cheekTopLeft = Offset(cx - cheekW * 0.5f, baseCy - cheekH * 0.08f)
            val cheekSize = Size(cheekW, cheekH)
            val cheekCorner = CornerRadius(cheekH * 0.48f, cheekH * 0.48f)

            val eyeY = baseCy - h * 0.04f
            val eyeOffset = w * 0.11f
            val eyeR = (w * 0.042f).coerceAtLeast(2.2f)
            val highlightR = (eyeR * 0.36f).coerceAtLeast(1f)
            val highlightColor = Color.White.copy(alpha = 0.92f)
            val leftEyeX = cx - eyeOffset
            val rightEyeX = cx + eyeOffset
            val leftEyeCenter = Offset(leftEyeX, eyeY)
            val rightEyeCenter = Offset(rightEyeX, eyeY)
            val leftHighlightCenter = Offset(leftEyeX - eyeR * 0.28f, eyeY - eyeR * 0.30f)
            val rightHighlightCenter = Offset(rightEyeX - eyeR * 0.28f, eyeY - eyeR * 0.30f)

            val noseR = (w * 0.028f).coerceAtLeast(1.8f)
            val noseCenter = Offset(cx, baseCy + h * 0.045f)

            onDrawBehind {
                // Subtle warm radial glow behind mascot
                drawCircle(
                    brush = glowBrush,
                    radius = glowRadius,
                    center = glowCenter,
                )

                val bobPx = h * headBobFractionProvider()
                val tiltDegrees = headTiltDegreesProvider()

                translate(left = 0f, top = bobPx) {
                    rotate(degrees = tiltDegrees, pivot = basePivot) {
                        // Left & right ears (adapted from iOS AmberAgentPersonaCanvasView)
                        drawPath(leftEar, color = accent)
                        drawPath(leftInnerEar, color = innerEarColor)
                        drawPath(rightEar, color = accent)
                        drawPath(rightInnerEar, color = innerEarColor)

                        // Head silhouette
                        drawRoundRect(
                            color = accent,
                            topLeft = headTopLeft,
                            size = headSize,
                            cornerRadius = headCorner,
                        )

                        // Cream cheek / muzzle
                        drawRoundRect(
                            color = cream,
                            topLeft = cheekTopLeft,
                            size = cheekSize,
                            cornerRadius = cheekCorner,
                        )

                        // Eyes with specular highlight
                        drawCircle(color = ink, radius = eyeR, center = leftEyeCenter)
                        drawCircle(color = highlightColor, radius = highlightR, center = leftHighlightCenter)
                        drawCircle(color = ink, radius = eyeR, center = rightEyeCenter)
                        drawCircle(color = highlightColor, radius = highlightR, center = rightHighlightCenter)

                        // Nose dot
                        drawCircle(color = ink, radius = noseR, center = noseCenter)
                    }
                }
            }
        },
    )
}
