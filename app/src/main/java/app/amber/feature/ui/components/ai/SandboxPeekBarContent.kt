package app.amber.feature.ui.components.ai

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.amber.agent.R
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplaySessionState
import app.amber.core.settings.VirtualDisplayWindowMode
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.feature.runtime.ToolActivityStatus
import app.amber.feature.ui.components.ui.workspaceColors
import coil3.compose.AsyncImage
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.ArrowRight
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Clock
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val DOCKED_VD_FRAME_INTERVAL_MS = 200L
private val DOCKED_APP_LABEL_CACHE = ConcurrentHashMap<String, String>()
private val PACKAGE_NAME_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
private val TRAILING_PARENS_REGEX = Regex("\\s*[（(\\[【][^）)\\]】]*[）)\\]】]\\s*$")
private val TRAILING_SUBTITLE_REGEX = Regex("\\s*[-—–|:：]\\s*.+$")
private val TRAILING_EDITION_SUFFIX_REGEX = Regex(
    "(?:(?:\\s+[-·•]?\\s*|\\s*[-·•]\\s*|(?<=[\\u4E00-\\u9FFF\\u3400-\\u4DBF\\uF900-\\uFAFF]))" +
        "(?:Pro|Plus|Max|Lite|Mini|HD|Beta|Alpha|Dev|App|Office|Edition)|" +
        "\\s*(?:极速版|国际版|青春版|概念版|专业版|企业版|标准版|测试版|精简版|手机版|客户端|最新版))+$",
    RegexOption.IGNORE_CASE,
)

internal enum class VirtualDisplayPreviewTapAction {
    OPEN_LIVE,
    UNDOCK_TO_FLOATING,
    NONE,
}

internal fun shouldRenderVirtualDisplayInPreview(
    activeRun: ActiveVirtualDisplayRun?,
    windowMode: VirtualDisplayWindowMode,
    dockedRunIds: Set<String>,
    toolName: String,
): Boolean {
    if (activeRun == null) return false
    return windowMode == VirtualDisplayWindowMode.DOCKED ||
        activeRun.runId in dockedRunIds ||
        toolName.startsWith("screen_") ||
        toolName == "vlm_task"
}

internal fun resolveVirtualDisplayPreviewTapAction(
    activeRun: ActiveVirtualDisplayRun?,
    windowMode: VirtualDisplayWindowMode,
    dockedRunIds: Set<String>,
): VirtualDisplayPreviewTapAction {
    if (activeRun == null) return VirtualDisplayPreviewTapAction.NONE
    return when {
        windowMode == VirtualDisplayWindowMode.DOCKED -> VirtualDisplayPreviewTapAction.OPEN_LIVE
        activeRun.runId in dockedRunIds -> VirtualDisplayPreviewTapAction.OPEN_LIVE
        else -> VirtualDisplayPreviewTapAction.OPEN_LIVE
    }
}

internal fun formatDockedVirtualDisplayAppLabel(
    rawLabel: String?,
    fallback: String = "虚拟屏",
): String {
    val normalized = rawLabel
        ?.trim()
        ?.replace(Regex("\\s+"), " ")
        .orEmpty()
    if (normalized.isEmpty()) return fallback
    if (PACKAGE_NAME_REGEX.matches(normalized)) return fallback

    var core = normalized
        .replace(TRAILING_PARENS_REGEX, "")
        .trim()
    val withoutSubtitle = core.replace(TRAILING_SUBTITLE_REGEX, "").trim()
    if (withoutSubtitle.length >= 2) {
        core = withoutSubtitle
    }
    val withoutEdition = core.replace(TRAILING_EDITION_SUFFIX_REGEX, "").trim()
    if (withoutEdition.length >= 2) {
        core = withoutEdition
    }
    if (core.isEmpty() || PACKAGE_NAME_REGEX.matches(core)) return fallback

    val hasCjk = core.any { ch ->
        val code = ch.code
        code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code in 0xF900..0xFAFF ||
            code in 0x3040..0x30FF ||
            code in 0xAC00..0xD7AF
    }
    if (hasCjk) {
        val compact = core.replace(" ", "")
        return if (compact.length <= 4) compact else compact.take(4)
    }

    return if (core.length <= 8) {
        core
    } else {
        core.take(7).trimEnd() + "…"
    }
}

private fun resolveDockedVirtualDisplayRawAppLabel(
    context: Context,
    packageName: String,
): String? {
    val trimmed = packageName.trim()
    if (trimmed.isEmpty()) return null
    val cached = DOCKED_APP_LABEL_CACHE[trimmed]
    if (cached != null) return cached.ifEmpty { null }
    val resolved = runCatching {
        val info = context.packageManager.getApplicationInfo(trimmed, 0)
        context.packageManager.getApplicationLabel(info).toString().trim()
    }.getOrNull()?.takeIf { it.isNotEmpty() && it != trimmed }
    DOCKED_APP_LABEL_CACHE[trimmed] = resolved.orEmpty()
    return resolved
}

@Composable
internal fun AgentOperationPreviewPeek(
    activity: SandboxActivityUiState,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    virtualDisplayWindowMode: VirtualDisplayWindowMode = VirtualDisplayWindowMode.FLOATING,
    onOpenVirtualDisplayLive: ((runId: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val previewUrl = activity.operationPreviewUrl()
    val workspace = workspaceColors()
    val activeRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val dockedRunIds by VirtualDisplayRunRegistry.dockedRunIds.collectAsStateWithLifecycle()
    val activeRun = activity.virtualScreenRunId?.let(activeRuns::get) ?: activeRuns.values.lastOrNull()
    val showVirtualDisplay = shouldRenderVirtualDisplayInPreview(
        activeRun = activeRun,
        windowMode = virtualDisplayWindowMode,
        dockedRunIds = dockedRunIds,
        toolName = activity.toolName,
    )
    val tapAction = resolveVirtualDisplayPreviewTapAction(
        activeRun = activeRun,
        windowMode = virtualDisplayWindowMode,
        dockedRunIds = dockedRunIds,
    )
    val fallbackLabel = stringResource(R.string.phone_use_vd_dock_label_fallback)
    val resolvedBadgeLabel = remember(activeRun?.packageName, context, fallbackLabel) {
        val raw = activeRun?.packageName?.let { resolveDockedVirtualDisplayRawAppLabel(context, it) }
        formatDockedVirtualDisplayAppLabel(raw, fallback = fallbackLabel)
    }
    var lastRenderedBadgeLabel by remember { mutableStateOf(fallbackLabel) }
    if (activeRun != null) {
        lastRenderedBadgeLabel = resolvedBadgeLabel
    }
    val handleTileClick: () -> Unit = {
        when (tapAction) {
            VirtualDisplayPreviewTapAction.OPEN_LIVE -> {
                activeRun?.runId?.let { runId ->
                    onOpenVirtualDisplayLive?.invoke(runId)
                }
            }
            VirtualDisplayPreviewTapAction.UNDOCK_TO_FLOATING -> {
                activeRun?.runId?.let(VirtualDisplayRunRegistry::undockToFloating)
            }
            VirtualDisplayPreviewTapAction.NONE -> Unit
        }
    }

    Surface(
        modifier = modifier
            .testTag("operation-preview-tile")
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = activeRun != null) { handleTileClick() },
        shape = RoundedCornerShape(10.dp),
        color = workspace.paper,
        contentColor = workspace.ink,
        shadowElevation = 1.dp,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        when {
            showVirtualDisplay && activeRun != null -> {
                VirtualDisplayOperationPreviewThumbnail(
                    activeRun = activeRun,
                    badgeText = resolvedBadgeLabel,
                )
            }
            previewUrl != null -> {
                WebOperationPreviewThumbnail(
                    url = previewUrl,
                    toolCallId = activity.toolCallId,
                    live = activity.status == ToolActivityStatus.RUNNING ||
                        activity.status == ToolActivityStatus.WAITING_FOR_PERMISSION,
                    onOpen = onOpen,
                )
            }
            !activity.previewImageUrl.isNullOrBlank() -> {
                AsyncImage(
                    model = activity.previewImageUrl,
                    contentDescription = activity.sandboxStepDisplayTitle(),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("operation-preview-screenshot"),
                )
            }
            else -> {
                // During AnimatedVisibility exit after the virtual display run ends, keep a calm
                // dark 9:16 surface with the last app badge instead of flashing fallback text.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF141416)),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.Black.copy(alpha = 0.48f))
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = lastRenderedBadgeLabel,
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White.copy(alpha = 0.92f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun VirtualDisplayOperationPreviewThumbnail(
    activeRun: ActiveVirtualDisplayRun,
    badgeText: String,
    modifier: Modifier = Modifier,
    showBadge: Boolean = true,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var previewImage by remember(activeRun.runId) { mutableStateOf<ImageBitmap?>(null) }
    val controlState by activeRun.controlState.collectAsStateWithLifecycle()
    val sessionState = activeRun.sessionState?.collectAsStateWithLifecycle()?.value
        ?: VirtualDisplaySessionState.OPEN
    val frameSource = activeRun.frameSource
    val blankFrames = remember(frameSource) {
        frameSource?.latestStats?.map { it?.unobservable == true }?.distinctUntilChanged()
    }
    val isUnobservable = sessionState == VirtualDisplaySessionState.UNOBSERVABLE ||
        blankFrames?.collectAsStateWithLifecycle(initialValue = false)?.value == true

    LaunchedEffect(lifecycle, frameSource, isUnobservable) {
        if (frameSource == null || isUnobservable) {
            previewImage = null
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var lastSequence = -1L
            try {
                while (isActive && !frameSource.isClosed) {
                    val stats = frameSource.latestStats.value
                    if (stats?.unobservable == true) {
                        previewImage = null
                    } else if (stats != null && stats.sequence != lastSequence) {
                        previewImage = withContext(Dispatchers.Default) {
                            frameSource.copyLatestBitmap()?.let { bmp ->
                                app.amber.core.automation.display.VirtualDisplayLastFrameCache.recordBitmap(
                                    activeRun.runId,
                                    bmp,
                                )
                                bmp.asImageBitmap()
                            }
                        }
                        lastSequence = stats.sequence
                    }
                    delay(DOCKED_VD_FRAME_INTERVAL_MS)
                }
            } finally {
                previewImage = null
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF141416))
            .testTag("operation-preview-vd-live"),
        contentAlignment = Alignment.Center,
    ) {
        val image = previewImage
        when {
            isUnobservable -> {
                Text(
                    text = "画面受保护",
                    fontSize = 9.5.sp,
                    color = Color.White.copy(alpha = 0.78f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            image != null -> {
                Image(
                    bitmap = image,
                    contentDescription = "虚拟屏实时预览",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            else -> {
                Text(
                    text = if (controlState == VirtualDisplayRunControlState.PAUSED) "已暂停" else "连接画面…",
                    fontSize = 9.5.sp,
                    color = Color.White.copy(alpha = 0.76f),
                    maxLines = 1,
                )
            }
        }
        if (showBadge && badgeText.isNotBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.48f))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = badgeText,
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White.copy(alpha = 0.92f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("operation-preview-vd-badge"),
                )
            }
        }
    }
}

@Composable
internal fun SandboxStepPeek(
    activity: SandboxActivityUiState,
    onOpen: () -> Unit,
    onCancel: (() -> Unit)?,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val workspace = workspaceColors()
    val theme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
    val displayTitle = remember(activity.toolCallId, activity.toolName, activity.title, activity.status, activity.inputPreview) {
        activity.sandboxStepDisplayTitle()
    }
    Surface(
        modifier = modifier
            .testTag("operation-preview-status-pill")
            .heightIn(min = 28.dp)
            .clip(CircleShape)
            .clickable { onOpen() },
        shape = CircleShape,
        color = theme.toolPillBg,
        contentColor = workspace.ink,
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        border = BorderStroke(1.dp, theme.toolPillEdge),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 10.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SandboxStepStatusIcon(
                status = activity.status,
                statusDescription = if (activity.toolName == "agent_idle") stringResource(R.string.chat_preview_standby) else null,
            )
            AnimatedContent(
                targetState = displayTitle,
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
                transitionSpec = {
                    (
                        fadeIn(
                            animationSpec = tween(
                                durationMillis = 150,
                                delayMillis = 90,
                                easing = FastOutSlowInEasing,
                            ),
                        ) togetherWith fadeOut(
                            animationSpec = tween(
                                durationMillis = 90,
                                easing = FastOutSlowInEasing,
                            ),
                        )
                    ).using(null)
                },
                label = "sandbox_step_peek_title",
            ) { label ->
                Text(
                    text = label,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.15.sp,
                    color = theme.toolLabelInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onCancel != null) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.size(18.dp),
                ) {
                    Icon(
                        imageVector = Lucide.X,
                        contentDescription = stringResource(R.string.stop),
                        tint = workspace.amber,
                        modifier = Modifier.size(10.dp),
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SandboxStepArrow(
                    enabled = onPrevious != null,
                    onClick = onPrevious,
                    left = true,
                )
                Text(
                    text = activity.stepProgressText(context),
                    fontSize = 10.sp,
                    letterSpacing = 0.3.sp,
                    color = theme.inkSoft,
                    maxLines = 1,
                )
                SandboxStepArrow(
                    enabled = onNext != null,
                    onClick = onNext,
                    left = false,
                )
            }
        }
    }
}

@Composable
internal fun SandboxStepArrow(
    enabled: Boolean,
    onClick: (() -> Unit)?,
    left: Boolean,
) {
    val theme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
    Box(
        modifier = Modifier
            .size(16.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled && onClick != null) { onClick?.invoke() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (left) Lucide.ArrowLeft else Lucide.ArrowRight,
            contentDescription = null,
            modifier = Modifier.size(9.dp),
            tint = theme.inkSoft.copy(alpha = if (enabled) 1f else 0.28f),
        )
    }
}

@Composable
internal fun SandboxStepStatusIcon(status: ToolActivityStatus, statusDescription: String? = null) {
    val context = LocalContext.current
    val theme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
    val workspace = workspaceColors()
    val (bg, ink) = when (status) {
        ToolActivityStatus.SUCCEEDED -> theme.toolDoneBg to theme.toolDoneBadgeInk
        ToolActivityStatus.FAILED -> workspace.red to Color.White
        ToolActivityStatus.TIMED_OUT -> workspace.red to Color.White
        ToolActivityStatus.INTERRUPTED -> workspace.amber to Color(0xFF1B1C20)
        ToolActivityStatus.CANCELLED -> workspace.muted to Color.White
        else -> theme.toolDoneBg to theme.toolDoneBadgeInk
    }
    Surface(
        modifier = Modifier
            .size(16.dp)
            .semantics { stateDescription = statusDescription ?: sandboxStatusLabel(context, status) },
        shape = CircleShape,
        color = bg,
        contentColor = ink,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = when (status) {
                    ToolActivityStatus.SUCCEEDED -> Lucide.Check
                    ToolActivityStatus.FAILED,
                    ToolActivityStatus.TIMED_OUT,
                    ToolActivityStatus.CANCELLED -> Lucide.X
                    ToolActivityStatus.INTERRUPTED -> Lucide.Clock
                    else -> Lucide.Check
                },
                contentDescription = null,
                tint = ink,
                modifier = Modifier.size(10.dp),
            )
        }
    }
}
