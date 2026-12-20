package app.amber.feature.ui.pages.phoneuse

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplaySessionState
import app.amber.core.settings.VirtualDisplayWindowMode
import app.amber.feature.ui.pages.personalagent.PersonalAgentTopChromeHeight
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize
import com.composables.icons.lucide.Pause
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Volume2
import com.composables.icons.lucide.VolumeX
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Bounded preview refresh interval (200ms = max 5fps) matching [PhoneUseLivePage]. */
private const val MINI_WINDOW_FRAME_INTERVAL_MS = 200L
internal const val VIRTUAL_DISPLAY_ASPECT_RATIO = 9f / 16f
// 132.dp - 6.dp horizontal padding = 126.dp inner width; 126.dp / (9/16) = 224.dp exact 9:16.
private val MiniWindowWidth = 132.dp
private val MiniWindowEdgeMargin = 12.dp
private val MiniWindowCornerRadius = 12.dp
private val MiniWindowHeaderHeight = 28.dp
internal val MiniWindowDefaultBottomSafePadding = 132.dp
internal val MiniWindowVoiceCallExtraBottomSafePadding = 64.dp

internal fun resolveVirtualDisplayAppLabel(
    context: Context,
    packageName: String,
): String {
    val trimmed = packageName.trim()
    if (trimmed.isEmpty()) return ""
    return runCatching {
        val info = context.packageManager.getApplicationInfo(trimmed, 0)
        context.packageManager.getApplicationLabel(info).toString().trim()
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: trimmed
}

internal fun clampMiniWindowOffset(
    x: Float,
    y: Float,
    windowWidthPx: Float,
    windowHeightPx: Float,
    containerWidthPx: Float,
    containerHeightPx: Float,
    edgeMarginPx: Float,
    topSafePx: Float,
    bottomSafePx: Float,
): Pair<Float, Float> {
    val maxX = (containerWidthPx - windowWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val maxY = (containerHeightPx - windowHeightPx - bottomSafePx).coerceAtLeast(topSafePx)
    return x.coerceIn(edgeMarginPx, maxX) to y.coerceIn(topSafePx, maxY)
}

internal fun snapMiniWindowHorizontalEdge(
    currentX: Float,
    windowWidthPx: Float,
    containerWidthPx: Float,
    edgeMarginPx: Float,
): Float {
    val maxX = (containerWidthPx - windowWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val centerX = currentX + windowWidthPx * 0.5f
    return if (centerX < containerWidthPx * 0.5f) edgeMarginPx else maxX
}

internal fun shouldShowFloatingVirtualDisplayWindow(
    activeRun: ActiveVirtualDisplayRun?,
    windowMode: VirtualDisplayWindowMode,
    dockedRunIds: Set<String>,
    forceFloating: Boolean = false,
    mainDisplayPoweredOff: Boolean = false,
): Boolean {
    if (activeRun == null) return false
    if (mainDisplayPoweredOff) return false
    if (forceFloating) return true
    if (windowMode == VirtualDisplayWindowMode.DOCKED) return false
    if (activeRun.runId in dockedRunIds) return false
    return true
}

internal fun resolveMiniWindowBottomSafePadding(
    navBottom: Dp,
    extraBottomSafePadding: Dp = 0.dp,
): Dp = navBottom + MiniWindowDefaultBottomSafePadding + extraBottomSafePadding.coerceAtLeast(0.dp)

/**
 * In-app draggable Android freeform / picture-in-picture style live preview window for an active
 * virtual display automation run. Renders strictly inside the app window (no `SYSTEM_ALERT_WINDOW`
 * required) so the user can watch the agent operate the target app while scrolling or chatting.
 */
@Composable
fun VirtualDisplayMiniWindowOverlay(
    onOpenLive: (runId: String) -> Unit,
    modifier: Modifier = Modifier,
    activeRunOverride: ActiveVirtualDisplayRun? = null,
    windowMode: VirtualDisplayWindowMode = VirtualDisplayWindowMode.FLOATING,
    dockToPreviewOnMinimize: Boolean = false,
    forceFloating: Boolean = false,
    extraBottomSafePadding: Dp = 0.dp,
) {
    val activeRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val dockedRunIds by VirtualDisplayRunRegistry.dockedRunIds.collectAsStateWithLifecycle()
    val activeRun = activeRunOverride ?: remember(activeRuns) {
        activeRuns.values.lastOrNull()
    }
    val mainDisplayPoweredOff = activeRun?.mainDisplayPoweredOff?.collectAsStateWithLifecycle()?.value == true
    val visibleRun = activeRun?.takeIf {
        shouldShowFloatingVirtualDisplayWindow(
            activeRun = it,
            windowMode = windowMode,
            dockedRunIds = dockedRunIds,
            forceFloating = forceFloating,
            mainDisplayPoweredOff = mainDisplayPoweredOff,
        )
    }

    var lastVisibleRun by remember { mutableStateOf(visibleRun) }
    if (visibleRun != null && lastVisibleRun !== visibleRun) {
        lastVisibleRun = visibleRun
    }

    // Keep BoxWithConstraints (SubcomposeLayout) and WindowInsets reads inside AnimatedVisibility
    // so idle sessions without an active virtual display pay zero subcomposition/layout cost.
    AnimatedVisibility(
        visible = visibleRun != null,
        enter = fadeIn(tween(200)),
        exit = fadeOut(tween(160)),
        modifier = modifier.fillMaxSize(),
    ) {
        val run = visibleRun ?: lastVisibleRun ?: return@AnimatedVisibility
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val containerWidthPx = with(density) { maxWidth.toPx() }
            val containerHeightPx = with(density) { maxHeight.toPx() }
            val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val edgeMarginPx = with(density) { MiniWindowEdgeMargin.toPx() }
            val topSafePx = with(density) { (statusTop + PersonalAgentTopChromeHeight + 10.dp).toPx() }
            val bottomSafePx = with(density) {
                resolveMiniWindowBottomSafePadding(
                    navBottom = navBottom,
                    extraBottomSafePadding = extraBottomSafePadding,
                ).toPx()
            }
            Box(Modifier.fillMaxSize()) {
                VirtualDisplayMiniWindowFloatingHost(
                    activeRun = run,
                    onOpenLive = onOpenLive,
                    dockToPreviewOnMinimize = dockToPreviewOnMinimize,
                    containerWidthPx = containerWidthPx,
                    containerHeightPx = containerHeightPx,
                    edgeMarginPx = edgeMarginPx,
                    topSafePx = topSafePx,
                    bottomSafePx = bottomSafePx,
                )
            }
        }
    }
}

@Composable
private fun VirtualDisplayMiniWindowFloatingHost(
    activeRun: ActiveVirtualDisplayRun,
    onOpenLive: (runId: String) -> Unit,
    dockToPreviewOnMinimize: Boolean,
    containerWidthPx: Float,
    containerHeightPx: Float,
    edgeMarginPx: Float,
    topSafePx: Float,
    bottomSafePx: Float,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val tokens = LocalAmberTokens.current
    val amberType = LocalAmberType.current

    val appLabel = remember(activeRun.packageName, context) {
        resolveVirtualDisplayAppLabel(context, activeRun.packageName)
    }
    var minimized by remember(activeRun.runId, dockToPreviewOnMinimize) { mutableStateOf(false) }
    var previewImage by remember(activeRun.runId) { mutableStateOf<ImageBitmap?>(null) }
    var windowSize by remember { mutableStateOf(IntSize.Zero) }

    val collapse by animateFloatAsState(
        targetValue = if (minimized) 1f else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 400f),
        label = "Mini window collapse",
    )
    // The horizontal position is a fraction of the available travel, so either snapped edge
    // stays fixed as the window changes width.
    val horizontal = remember(activeRun.runId) { Animatable(1f) }
    val offsetY = remember(activeRun.runId) { Animatable(topSafePx) }

    val controlState by activeRun.controlState.collectAsStateWithLifecycle()
    val sessionState = activeRun.sessionState?.collectAsStateWithLifecycle()?.value
        ?: VirtualDisplaySessionState.OPEN
    val frameSource = activeRun.frameSource
    val blankFrames = remember(frameSource) {
        frameSource?.latestStats?.map { it?.unobservable == true }?.distinctUntilChanged()
    }
    val isUnobservable = sessionState == VirtualDisplaySessionState.UNOBSERVABLE ||
        blankFrames?.collectAsStateWithLifecycle(initialValue = false)?.value == true

    val disconnected = sessionState == VirtualDisplaySessionState.SAFE_PAUSED ||
        sessionState == VirtualDisplaySessionState.OUTCOME_UNKNOWN || sessionState == VirtualDisplaySessionState.CLOSED
    val previewVisible = !minimized || collapse < 1f
    val showFrames = previewVisible && !disconnected && !isUnobservable
    LaunchedEffect(lifecycle, frameSource, showFrames) {
        if (frameSource == null || !showFrames) {
            previewImage = null
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            frameSource.collectPreviewBitmaps(MINI_WINDOW_FRAME_INTERVAL_MS) {
                previewImage = it
            }
        }
    }

    val isPaused = controlState == VirtualDisplayRunControlState.PAUSED
    val canStop = isPaused || controlState == VirtualDisplayRunControlState.RUNNING
    val actionsEnabled = canStop && sessionState == VirtualDisplaySessionState.OPEN
    val isRunning = actionsEnabled && !isPaused
    val audioMuted = activeRun.audioMuted?.collectAsStateWithLifecycle()?.value ?: false
    val statusDotColor = when {
        disconnected || isUnobservable || controlState == VirtualDisplayRunControlState.STOPPED ->
            if (tokens.isDark) Color(0xFFEF5350) else Color(0xFFB3261E)
        isPaused -> if (tokens.isDark) Color(0xFFFFB74D) else Color(0xFFD97706)
        else -> tokens.accent
    }
    val stopAccentColor = if (tokens.isDark) Color(0xFFEF5350) else Color(0xFFC62828)

    val image = previewImage
    val displayAspectRatio = activeRun.displayAspectRatio(VIRTUAL_DISPLAY_ASPECT_RATIO)
    val previewHeight = (MiniWindowWidth - 6.dp) / displayAspectRatio
    val width = lerp(MiniWindowWidth, 100.dp, collapse)
    val height = lerp(MiniWindowHeaderHeight + previewHeight + 3.dp, 34.dp, collapse)
    val dragModifier = Modifier
        .offset {
            val travel = (containerWidthPx - width.roundToPx() - 2f * edgeMarginPx).coerceAtLeast(0f)
            val maxY = (containerHeightPx - height.roundToPx() - bottomSafePx).coerceAtLeast(topSafePx)
            IntOffset(
                (edgeMarginPx + horizontal.value * travel).roundToInt(),
                offsetY.value.coerceIn(topSafePx, maxY).roundToInt(),
            )
        }
        .onSizeChanged { windowSize = it }
        .pointerInput(activeRun.runId, containerWidthPx, containerHeightPx, edgeMarginPx, topSafePx, bottomSafePx) {
            var dragX = 0f
            var dragY = 0f
            detectDragGestures(
                onDragStart = {
                    dragX = edgeMarginPx + horizontal.value *
                        (containerWidthPx - windowSize.width - 2f * edgeMarginPx).coerceAtLeast(0f)
                    dragY = offsetY.value.coerceIn(
                        topSafePx, (containerHeightPx - windowSize.height - bottomSafePx).coerceAtLeast(topSafePx),
                    )
                },
                onDrag = { change, delta ->
                    change.consume()
                    val (x, y) = clampMiniWindowOffset(
                        dragX + delta.x, dragY + delta.y, windowSize.width.toFloat(), windowSize.height.toFloat(),
                        containerWidthPx, containerHeightPx, edgeMarginPx, topSafePx, bottomSafePx,
                    )
                    dragX = x
                    dragY = y
                    val travel = (containerWidthPx - windowSize.width - 2f * edgeMarginPx).coerceAtLeast(1f)
                    scope.launch {
                        horizontal.snapTo((x - edgeMarginPx) / travel)
                        offsetY.snapTo(y)
                    }
                },
                onDragEnd = {
                    val edge = snapMiniWindowHorizontalEdge(dragX, windowSize.width.toFloat(), containerWidthPx, edgeMarginPx)
                    scope.launch {
                        horizontal.animateTo(
                            if (edge == edgeMarginPx) 0f else 1f,
                            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 340f),
                        )
                    }
                },
            )
        }

    val shape = RoundedCornerShape(lerp(MiniWindowCornerRadius, 17.dp, collapse))
    Surface(
        modifier = dragModifier
            .size(width, height)
            .testTag(if (minimized) "vd-mini-window-pill" else "vd-mini-window")
            .then(if (minimized) Modifier.clip(shape).clickable(role = Role.Button) { minimized = false } else Modifier),
        shape = shape,
        color = tokens.surface.copy(alpha = 0.96f),
        contentColor = tokens.ink,
        shadowElevation = lerp(10.dp, 8.dp, collapse),
        border = BorderStroke(0.75.dp, tokens.line),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .height(lerp(MiniWindowHeaderHeight, 34.dp, collapse))
                    .padding(start = 6.dp, end = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MiniWindowStatusDot(color = statusDotColor, pulsing = isRunning)
                Text(
                    text = if (disconnected && minimized) "已断开" else appLabel,
                    style = amberType.secondary.copy(fontSize = 11.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 4.dp).testTag("vd-mini-window-title"),
                )
                Box(
                    modifier = Modifier.width(lerp(78.dp, 18.dp, collapse)).clipToBounds(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (collapse < 1f) {
                        Row(Modifier.graphicsLayer { alpha = 1f - collapse }) {
                            MiniWindowAction(
                                tag = "vd-mini-window-pause-resume",
                                label = if (isPaused) "继续虚拟屏任务" else "暂停虚拟屏任务",
                                enabled = actionsEnabled && !minimized,
                                onClick = { if (isPaused) activeRun.resume() else activeRun.pause() },
                            ) {
                                Icon(
                                    if (isPaused) Lucide.Play else Lucide.Pause, null,
                                    Modifier.size(13.dp), tint = if (actionsEnabled) tokens.ink2 else tokens.ink4,
                                )
                            }
                            MiniWindowAction(
                                tag = "vd-mini-window-stop",
                                label = "紧急停止虚拟屏任务",
                                enabled = canStop && !minimized,
                                onClick = { scope.launch { activeRun.emergencyStop() } },
                            ) {
                                Box(
                                    Modifier.size(9.dp).background(
                                        if (canStop) stopAccentColor else tokens.ink4,
                                        RoundedCornerShape(2.dp),
                                    ),
                                )
                            }
                            MiniWindowAction(
                                tag = "vd-mini-window-minimize",
                                label = "最小化虚拟屏小窗",
                                enabled = !minimized,
                                onClick = {
                                    if (dockToPreviewOnMinimize) {
                                        VirtualDisplayRunRegistry.dockToPreview(activeRun.runId)
                                    } else {
                                        minimized = true
                                    }
                                },
                            ) {
                                Icon(Lucide.ChevronDown, null, Modifier.size(14.dp), tint = tokens.ink3)
                            }
                        }
                    }
                    if (collapse > 0f) {
                        Icon(
                            Lucide.Maximize, "展开小窗",
                            Modifier.size(12.dp).graphicsLayer { alpha = collapse }, tint = tokens.ink3,
                        )
                    }
                }
            }

            if (previewVisible) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 3.dp, end = 3.dp, bottom = 3.dp)
                        .aspectRatio(displayAspectRatio)
                        .graphicsLayer { alpha = 1f - collapse }
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color(0xFF141416))
                        .clickable(enabled = !minimized && !disconnected, role = Role.Button) { onOpenLive(activeRun.runId) }
                        .testTag("vd-mini-window-preview"),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        disconnected || isUnobservable -> {
                            Text(
                                text = when {
                                    sessionState == VirtualDisplaySessionState.OUTCOME_UNKNOWN -> "操作结果未知，请重开虚拟屏核对"
                                    disconnected -> "连接已断开，请重开虚拟屏"
                                    else -> "画面受保护"
                                },
                                style = amberType.meta.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                color = Color.White.copy(alpha = 0.78f),
                            )
                        }
                        image != null -> {
                            Image(
                                bitmap = image,
                                contentDescription = "$appLabel 实时画面",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        else -> {
                            Text(
                                text = if (isPaused) "已暂停" else "连接画面…",
                                style = amberType.meta.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                color = Color.White.copy(alpha = 0.72f),
                            )
                        }
                    }
                    if (actionsEnabled && !minimized) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(6.dp)
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.54f))
                                .clickable(role = Role.Button) {
                                    activeRun.setAudioMuted(!audioMuted)
                                }
                                .semantics {
                                    contentDescription = if (audioMuted) "取消虚拟屏静音" else "虚拟屏静音"
                                }
                                .testTag("vd-mini-window-mute"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (audioMuted) Lucide.VolumeX else Lucide.Volume2,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.92f),
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniWindowAction(
    tag: String,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier.size(26.dp, MiniWindowHeaderHeight).clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun MiniWindowStatusDot(
    color: Color,
    pulsing: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!pulsing) {
        Box(
            modifier = modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color),
        )
        return
    }
    val transition = rememberInfiniteTransition(label = "vd_mini_window_dot")
    val pulse by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 720, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse",
    )
    Box(
        modifier = modifier
            .size(6.dp)
            .graphicsLayer {
                alpha = pulse
                val scale = 0.85f + 0.22f * pulse
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(color),
    )
}
