package app.amber.feature.ui.components.message

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.Screen
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.display.VirtualDisplayLastFrameCache
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.feature.macgateway.CrossDeviceInboxCardProjector
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.ui.components.ai.VirtualDisplayOperationPreviewThumbnail
import app.amber.feature.ui.components.media.VideoPlaybackDialog
import app.amber.feature.ui.components.media.rememberVideoCover
import app.amber.feature.ui.components.richtext.ZoomableAsyncImage
import app.amber.feature.ui.components.ui.ImagePreviewDialog
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Laptop
import com.composables.icons.lucide.Layers
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MonitorSmartphone
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.X
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

sealed interface CrossDeviceFileResolveResult {
    data class Ready(val localUri: String) : CrossDeviceFileResolveResult
    data object Expired : CrossDeviceFileResolveResult
    data class Failed(val message: String) : CrossDeviceFileResolveResult
}

sealed interface LocalFileOpenResult {
    data object Opened : LocalFileOpenResult
    data class Failed(val message: String) : LocalFileOpenResult
}

/**
 * Callbacks provided by the hosting chat scaffold for interactive [UIMessagePart.CrossDeviceCard] actions.
 */
data class CrossDeviceCardActions(
    val onScreenRefresh: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onOpenFile: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onQuoteFileToComposer: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onResolveFile: (suspend (card: UIMessagePart.CrossDeviceCard) -> CrossDeviceFileResolveResult)? = null,
    val onPreviewImage: ((localUri: String) -> Unit)? = null,
    val onFileError: ((message: String) -> Unit)? = null,
    val onResolveApproval: (card: UIMessagePart.CrossDeviceCard, decision: String, answer: String?) -> Unit = { _, _, _ -> },
    val onContinueHandoff: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onReturnHandoffResult: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onResolveVideo: (suspend (card: UIMessagePart.CrossDeviceCard) -> String?)? = null,
)

internal fun UIMessagePart.CrossDeviceCard.isInlineHandoffSourceRow(): Boolean {
    if (!kind.equals(CrossDeviceUnifiedContract.CARD_KIND_HANDOFF, ignoreCase = true)) return false
    val direction = payload.str("direction") ?: "in"
    return direction.equals("in", ignoreCase = true) &&
        status.equals(CrossDeviceUnifiedContract.CARD_STATUS_DONE, ignoreCase = true)
}

internal fun app.amber.ai.ui.UIMessage.isInlineHandoffSourceMarker(): Boolean {
    if (role != app.amber.ai.core.MessageRole.ASSISTANT) return false
    val cards = parts.filterIsInstance<UIMessagePart.CrossDeviceCard>()
    if (cards.size != 1 || !cards.single().isInlineHandoffSourceRow()) return false
    return parts.all { part ->
        part is UIMessagePart.CrossDeviceCard || (part is UIMessagePart.Text && part.text.isBlank())
    }
}

internal fun formatHandoffSourceRowLabel(sourceDeviceName: String, topic: String?): String {
    val device = sourceDeviceName.trim().ifEmpty { "其他设备" }
    val cleanTopic = topic?.trim()?.takeIf { it.isNotEmpty() }
    return if (cleanTopic != null) "来自 $device · $cleanTopic" else "来自 $device"
}

val LocalCrossDeviceCardActions = compositionLocalOf { CrossDeviceCardActions() }

private enum class CardBadgeTone {
    NEUTRAL,
    ACCENT,
    SUCCESS,
    WARNING,
    DANGER,
}

private val ScreenViewportShape = RoundedCornerShape(10.dp)
private val CardContainerShape = RoundedCornerShape(14.dp)
private val ScreenViewportBg = Color(0xFF141416)

@Composable
fun CrossDeviceCardView(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    when (card.kind.lowercase()) {
        CrossDeviceUnifiedContract.CARD_KIND_SCREEN -> CrossDeviceScreenCard(card, modifier)
        CrossDeviceUnifiedContract.CARD_KIND_RESULT -> CrossDeviceResultCard(card, modifier)
        CrossDeviceUnifiedContract.CARD_KIND_FILE -> CrossDeviceFileCard(card, modifier)
        CrossDeviceUnifiedContract.CARD_KIND_APPROVAL -> CrossDeviceApprovalCard(card, modifier)
        CrossDeviceUnifiedContract.CARD_KIND_HANDOFF -> CrossDeviceHandoffCard(card, modifier)
        CrossDeviceUnifiedContract.CARD_KIND_ORCHESTRATION -> CrossDeviceOrchestrationCard(card, modifier)
        else -> CrossDeviceResultCard(card, modifier)
    }
}

@Composable
private fun CrossDeviceScreenCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val navController = LocalNavController.current
    val actions = LocalCrossDeviceCardActions.current
    val scope = rememberCoroutineScope()
    val liveSessionId = card.payload.str("liveSessionId")
    val imageRef = card.payload.str("imageRef")
    val videoRef = card.payload.str("videoRef")
    val posterRef = card.payload.str("posterRef")
    val durationMs = card.payload.long("durationMs")
    val activeRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val cacheVersion by VirtualDisplayLastFrameCache.version.collectAsStateWithLifecycle()
    val liveRun = liveSessionId?.let { activeRuns[it] }
    var lastLiveBitmap by remember(liveSessionId) { mutableStateOf<ImageBitmap?>(null) }
    var showFrozenFullScreen by remember(card.cardId) { mutableStateOf(false) }
    var showImageRefFullScreen by remember(card.cardId) { mutableStateOf(false) }
    var playingVideoUrl by remember(card.cardId) { mutableStateOf<String?>(null) }
    var loadingVideo by remember(card.cardId) { mutableStateOf(false) }

    val cachedFrozenBitmap = remember(liveSessionId, cacheVersion, liveRun == null) {
        if (liveRun == null && !liveSessionId.isNullOrBlank()) {
            VirtualDisplayLastFrameCache.decodeImageBitmap(liveSessionId)
        } else null
    }
    // Always prioritize in-memory last frame for ended virtual-screen sessions so transitioning
    // from live -> frozen stays on the exact same 220dp viewport with zero Coil/placeholder flash.
    val frozenBitmap = if (liveRun == null && !liveSessionId.isNullOrBlank()) {
        cachedFrozenBitmap ?: lastLiveBitmap
    } else null

    val isVideoCard = liveRun == null && !videoRef.isNullOrBlank()
    val canRefreshRemoteScreen = !isVideoCard && liveSessionId.isNullOrBlank() && !card.isRelayScreenCard() &&
        !card.payload.str("deviceId").isNullOrBlank()
    val displayPosterRef = posterRef?.takeIf { it.startsWith("file://") || it.startsWith("content://") || it.startsWith("http") }
        ?: imageRef
    val durationText = remember(durationMs) { formatVideoDuration(durationMs) }

    val (statusBadge, badgeTone) = when {
        liveRun != null -> "实时画面" to CardBadgeTone.SUCCESS
        isVideoCard -> (durationText?.let { "录屏 · $it" } ?: "录屏视频") to CardBadgeTone.ACCENT
        !liveSessionId.isNullOrBlank() -> "已结束 · 最后一帧" to CardBadgeTone.NEUTRAL
        card.status == CrossDeviceUnifiedContract.CARD_STATUS_FAILED -> "获取失败" to CardBadgeTone.DANGER
        else -> "屏幕快照" to CardBadgeTone.ACCENT
    }
    val hasPreviewableImage = liveRun == null && !isVideoCard && (frozenBitmap != null || !displayPosterRef.isNullOrBlank())

    fun startVideoPlayback() {
        val raw = videoRef ?: return
        if (raw.startsWith("file://") || raw.startsWith("content://") || raw.startsWith("/")) {
            playingVideoUrl = if (raw.startsWith("/")) android.net.Uri.fromFile(File(raw)).toString() else raw
            return
        }
        val resolver = actions.onResolveVideo ?: return
        if (loadingVideo) return
        loadingVideo = true
        scope.launch {
            try {
                val resolved = resolver(card)
                if (!resolved.isNullOrBlank()) playingVideoUrl = resolved
            } finally {
                loadingVideo = false
            }
        }
    }

    CardShell(
        icon = Lucide.MonitorSmartphone,
        title = card.title.ifBlank { "屏幕画面" },
        sourceLabel = card.sourceDeviceName.ifBlank { "本机" },
        statusBadge = statusBadge,
        badgeTone = badgeTone,
        showLiveDot = liveRun != null,
        modifier = modifier,
    ) {
        when {
            liveRun != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(ScreenViewportShape)
                        .background(ScreenViewportBg)
                        .border(0.5.dp, tokens.line2, ScreenViewportShape)
                        .clickable { navController.navigate(Screen.PhoneUseLive(liveRun.runId)) },
                ) {
                    VirtualDisplayOperationPreviewThumbnail(
                        activeRun = liveRun,
                        badgeText = "",
                        showBadge = false,
                        onFrameBitmap = { lastLiveBitmap = it },
                    )
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 10.dp),
                        shape = RoundedCornerShape(999.dp),
                        color = Color.Black.copy(alpha = 0.62f),
                        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.14f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(workspace.green),
                            )
                            Text(
                                text = "实时 · 点击全屏",
                                color = Color.White.copy(alpha = 0.94f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            isVideoCard -> {
                val localVideoForCover = videoRef?.takeIf { it.startsWith("file://") || it.startsWith("content://") }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(ScreenViewportShape)
                        .background(ScreenViewportBg)
                        .border(0.5.dp, tokens.line2, ScreenViewportShape)
                        .clickable { startVideoPlayback() },
                    contentAlignment = Alignment.Center,
                ) {
                    if (!displayPosterRef.isNullOrBlank()) {
                        ZoomableAsyncImage(
                            model = displayPosterRef,
                            contentDescription = card.title.ifBlank { "录屏封面" },
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (localVideoForCover != null) {
                        rememberVideoCover(localVideoForCover)?.let { cover ->
                            Image(
                                bitmap = cover,
                                contentDescription = card.title.ifBlank { "录屏封面" },
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.60f),
                        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.22f)),
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Lucide.Play,
                                contentDescription = "播放视频",
                                tint = Color.White,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    if (durationText != null) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                            shape = RoundedCornerShape(6.dp),
                            color = Color.Black.copy(alpha = 0.68f),
                        ) {
                            Text(
                                text = durationText,
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            frozenBitmap != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(ScreenViewportShape)
                        .background(ScreenViewportBg)
                        .border(0.5.dp, tokens.line2, ScreenViewportShape)
                        .clickable { showFrozenFullScreen = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = frozenBitmap,
                        contentDescription = "虚拟屏最后一帧",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            !displayPosterRef.isNullOrBlank() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(ScreenViewportShape)
                        .background(ScreenViewportBg)
                        .border(0.5.dp, tokens.line2, ScreenViewportShape),
                    contentAlignment = Alignment.Center,
                ) {
                    ZoomableAsyncImage(
                        model = displayPosterRef,
                        contentDescription = card.title.ifBlank { "屏幕画面" },
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 84.dp)
                        .clip(ScreenViewportShape)
                        .background(tokens.surface2)
                        .border(0.5.dp, tokens.line2, ScreenViewportShape)
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = if (canRefreshRemoteScreen) "暂无画面，点击「刷新画面」获取" else "暂无可查看的画面",
                        color = tokens.ink3,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (liveRun != null) {
                CardPillButton(
                    label = "全屏查看",
                    primary = true,
                    onClick = { navController.navigate(Screen.PhoneUseLive(liveRun.runId)) },
                )
                CardPillButton(
                    label = "停止虚拟屏",
                    primary = false,
                    danger = true,
                    onClick = { scope.launch { liveRun.emergencyStop() } },
                )
            } else if (isVideoCard) {
                CardPillButton(
                    label = if (loadingVideo) "加载中…" else "播放视频",
                    primary = true,
                    enabled = !loadingVideo,
                    onClick = { startVideoPlayback() },
                )
            } else {
                if (hasPreviewableImage) {
                    CardPillButton(
                        label = "查看大图",
                        primary = false,
                        onClick = {
                            if (frozenBitmap != null) showFrozenFullScreen = true
                            else showImageRefFullScreen = true
                        },
                    )
                }
                if (canRefreshRemoteScreen) {
                    CardPillButton(
                        label = "刷新画面",
                        primary = true,
                        onClick = { actions.onScreenRefresh(card) },
                    )
                }
            }
        }
    }

    if (showFrozenFullScreen && frozenBitmap != null) {
        FrozenBitmapPreviewDialog(
            bitmap = frozenBitmap,
            title = card.title.ifBlank { "屏幕画面" },
            onDismiss = { showFrozenFullScreen = false },
        )
    }
    if (showImageRefFullScreen && !displayPosterRef.isNullOrBlank()) {
        ImagePreviewDialog(images = listOf(displayPosterRef)) {
            showImageRefFullScreen = false
        }
    }
    playingVideoUrl?.let { url ->
        VideoPlaybackDialog(url = url, onDismiss = { playingVideoUrl = null })
    }
}

@Composable
private fun FrozenBitmapPreviewDialog(
    bitmap: ImageBitmap,
    title: String,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.96f))
                .clickable(onClick = onDismiss),
        ) {
            Image(
                bitmap = bitmap,
                contentDescription = title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 56.dp),
            )
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = CircleShape,
                    color = Color.White.copy(alpha = 0.16f),
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Lucide.X,
                            contentDescription = "关闭",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CrossDeviceResultCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val context = LocalContext.current
    val actions = LocalCrossDeviceCardActions.current
    val targetLabel = card.payload.str("targetLabel") ?: card.sourceDeviceName.ifBlank { "跨设备" }
    val summary = card.payload.str("summary").orEmpty()
    val detailText = card.payload.str("detailText").orEmpty()
    val attachments = (card.payload["attachments"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
    var expanded by remember(card.cardId) { mutableStateOf(false) }
    val hasExpandableDetail = detailText.isNotBlank() && detailText.trim() != summary.trim()

    val (statusBadge, badgeTone) = when (card.status.lowercase()) {
        CrossDeviceUnifiedContract.CARD_STATUS_RUNNING -> "执行中" to CardBadgeTone.ACCENT
        CrossDeviceUnifiedContract.CARD_STATUS_FAILED -> "未完成" to CardBadgeTone.DANGER
        CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED -> "已过期" to CardBadgeTone.NEUTRAL
        CrossDeviceUnifiedContract.CARD_STATUS_PENDING -> "等待中" to CardBadgeTone.WARNING
        else -> "已完成" to CardBadgeTone.SUCCESS
    }

    CardShell(
        icon = Lucide.Check,
        title = card.title.ifBlank { "${targetLabel}执行结果" },
        sourceLabel = targetLabel,
        statusBadge = statusBadge,
        badgeTone = badgeTone,
        modifier = modifier.animateContentSize(),
    ) {
        val visibleText = if (expanded && detailText.isNotBlank()) detailText else summary.ifBlank { detailText }
        if (visibleText.isNotBlank()) {
            Text(
                text = visibleText,
                color = tokens.ink,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (attachments.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                attachments.forEach { att ->
                    val mime = att.str("mimeType").orEmpty()
                    val localPath = att.str("localPath") ?: att.str("url")
                    val name = att.str("name") ?: "附件"
                    if (mime.startsWith("image/", ignoreCase = true) && !localPath.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = 210.dp)
                                .clip(ScreenViewportShape)
                                .background(ScreenViewportBg)
                                .border(0.5.dp, tokens.line2, ScreenViewportShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            ZoomableAsyncImage(
                                model = localPath,
                                contentDescription = name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else if (!localPath.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = tokens.surface2,
                            border = BorderStroke(0.5.dp, tokens.line2),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { openLocalFileOrNotify(context, actions, localPath, mime) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Icon(
                                    imageVector = Lucide.FileText,
                                    contentDescription = null,
                                    tint = tokens.accent,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = name,
                                    color = tokens.ink,
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (hasExpandableDetail) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { expanded = !expanded }
                    .padding(vertical = 3.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (expanded) "收起全文" else "展开全文",
                    color = tokens.accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Icon(
                    imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                    contentDescription = null,
                    tint = tokens.accent,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

internal enum class CrossDeviceImageLoadState {
    READY,
    LOADING,
    EXPIRED,
    FAILED,
}

internal fun resolveExistingLocalFileUri(localPath: String?): String? {
    val trimmed = localPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.startsWith("content://")) return trimmed
    val file = if (trimmed.startsWith("file://")) {
        runCatching { trimmed.toUri().toFile() }.getOrNull()
    } else {
        File(trimmed)
    }
    if (file == null || !file.isFile || !file.exists()) return null
    return android.net.Uri.fromFile(file).toString()
}

@Composable
private fun CrossDeviceFileCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val name = card.payload.str("name") ?: card.title.ifBlank { "文件" }
    val mimeType = card.payload.str("mimeType").orEmpty()
    val sizeBytes = card.payload.long("sizeBytes") ?: 0L
    if (CrossDeviceInboxCardProjector.isImageFile(mimeType, name)) {
        CrossDeviceImageCard(
            card = card,
            name = name,
            sizeBytes = sizeBytes,
            modifier = modifier,
        )
        return
    }

    val tokens = LocalAmberTokens.current
    val context = LocalContext.current
    val actions = LocalCrossDeviceCardActions.current
    val localPath = card.payload.str("localPath")
    val hasLocalFile = remember(localPath) { resolveExistingLocalFileUri(localPath) != null }
    val isExpired = card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED, ignoreCase = true) && !hasLocalFile
    val sizeText = remember(sizeBytes) {
        if (sizeBytes > 0L) Formatter.formatShortFileSize(context, sizeBytes) else ""
    }
    val metaLine = listOfNotNull(
        humanMimeLabel(mimeType).takeIf { mimeType.isNotBlank() },
        sizeText.takeIf { it.isNotBlank() },
    ).joinToString(" · ")

    CardShell(
        icon = Lucide.FileText,
        title = name,
        sourceLabel = card.sourceDeviceName.ifBlank { "跨设备文件" },
        statusBadge = if (isExpired) "已过期" else "",
        badgeTone = CardBadgeTone.NEUTRAL,
        modifier = modifier,
    ) {
        if (metaLine.isNotBlank()) {
            Text(
                text = metaLine,
                color = tokens.ink3,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isExpired) {
            Text(
                text = "文件已过期，可请来源设备重新发送",
                color = tokens.ink3,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CardPillButton(
                    label = "打开",
                    primary = false,
                    onClick = { actions.onOpenFile(card) },
                )
                CardPillButton(
                    label = "引用到输入框",
                    primary = true,
                    onClick = { actions.onQuoteFileToComposer(card) },
                )
            }
        }
    }
}

@Composable
private fun CrossDeviceImageCard(
    card: UIMessagePart.CrossDeviceCard,
    name: String,
    sizeBytes: Long,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val context = LocalContext.current
    val actions = LocalCrossDeviceCardActions.current
    val sourceLabel = card.sourceDeviceName.ifBlank { "其他设备" }
    val cardLocalPath = card.payload.str("localPath")
    val relayId = card.payload.str("relayId")
    val validCardLocalUri = remember(cardLocalPath) { resolveExistingLocalFileUri(cardLocalPath) }
    val sizeText = remember(sizeBytes) {
        if (sizeBytes > 0L) Formatter.formatShortFileSize(context, sizeBytes) else ""
    }
    val footerMeta = listOfNotNull(
        name.takeIf { it.isNotBlank() },
        sizeText.takeIf { it.isNotBlank() },
    ).joinToString(" · ")

    var resolvedLocalUri by remember(card.cardId, validCardLocalUri) { mutableStateOf(validCardLocalUri) }
    var loadState by remember(card.cardId, validCardLocalUri, card.status) {
        mutableStateOf(
            when {
                validCardLocalUri != null -> CrossDeviceImageLoadState.READY
                card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED, ignoreCase = true) ->
                    CrossDeviceImageLoadState.EXPIRED
                relayId != null && actions.onResolveFile != null -> CrossDeviceImageLoadState.LOADING
                else -> CrossDeviceImageLoadState.EXPIRED
            },
        )
    }
    var retryToken by remember(card.cardId) { mutableIntStateOf(0) }
    var inlinePreviewUri by remember(card.cardId) { mutableStateOf<String?>(null) }

    LaunchedEffect(card.cardId, validCardLocalUri, relayId, card.status, retryToken) {
        if (validCardLocalUri != null) {
            resolvedLocalUri = validCardLocalUri
            loadState = CrossDeviceImageLoadState.READY
            return@LaunchedEffect
        }
        if (card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED, ignoreCase = true) || relayId == null) {
            loadState = CrossDeviceImageLoadState.EXPIRED
            return@LaunchedEffect
        }
        val resolver = actions.onResolveFile
        if (resolver == null) {
            loadState = CrossDeviceImageLoadState.FAILED
            return@LaunchedEffect
        }
        loadState = CrossDeviceImageLoadState.LOADING
        when (val result = resolver(card)) {
            is CrossDeviceFileResolveResult.Ready -> {
                resolvedLocalUri = result.localUri
                loadState = CrossDeviceImageLoadState.READY
            }
            CrossDeviceFileResolveResult.Expired -> {
                loadState = CrossDeviceImageLoadState.EXPIRED
            }
            is CrossDeviceFileResolveResult.Failed -> {
                loadState = CrossDeviceImageLoadState.FAILED
            }
        }
    }

    fun openBuiltInImagePreview(uri: String) {
        val handler = actions.onPreviewImage
        if (handler != null) {
            handler(uri)
        } else {
            inlinePreviewUri = uri
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 320.dp),
        shape = CardContainerShape,
        color = tokens.surface,
        border = BorderStroke(0.75.dp, tokens.line2),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val previewUri = resolvedLocalUri
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(
                        when (loadState) {
                            CrossDeviceImageLoadState.READY -> 196.dp
                            CrossDeviceImageLoadState.LOADING -> 156.dp
                            CrossDeviceImageLoadState.EXPIRED,
                            CrossDeviceImageLoadState.FAILED,
                            -> 124.dp
                        },
                    )
                    .clip(ScreenViewportShape)
                    .background(tokens.surface2)
                    .border(0.5.dp, tokens.line2, ScreenViewportShape)
                    .then(
                        when {
                            loadState == CrossDeviceImageLoadState.READY && previewUri != null ->
                                Modifier.clickable { openBuiltInImagePreview(previewUri) }
                            loadState == CrossDeviceImageLoadState.FAILED && actions.onResolveFile != null ->
                                Modifier.clickable { retryToken += 1 }
                            else -> Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when (loadState) {
                    CrossDeviceImageLoadState.READY -> {
                        if (previewUri != null) {
                            ZoomableAsyncImage(
                                model = previewUri,
                                contentDescription = name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                                onClick = { openBuiltInImagePreview(previewUri) },
                            )
                        }
                    }
                    CrossDeviceImageLoadState.LOADING -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = tokens.accent,
                            )
                            Text(
                                text = "正在加载图片…",
                                color = tokens.ink3,
                                fontSize = 12.sp,
                            )
                        }
                    }
                    CrossDeviceImageLoadState.EXPIRED -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        ) {
                            Icon(
                                imageVector = Lucide.Image,
                                contentDescription = null,
                                tint = tokens.ink3,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "图片已过期，无法预览",
                                color = tokens.ink2,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "可请来源设备重新发送",
                                color = tokens.ink3,
                                fontSize = 11.5.sp,
                            )
                        }
                    }
                    CrossDeviceImageLoadState.FAILED -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        ) {
                            Icon(
                                imageVector = Lucide.Image,
                                contentDescription = null,
                                tint = tokens.ink3,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "图片加载失败，点击重试",
                                color = tokens.ink2,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp),
                    shape = RoundedCornerShape(999.dp),
                    color = if (loadState == CrossDeviceImageLoadState.READY) {
                        Color.Black.copy(alpha = 0.54f)
                    } else {
                        tokens.surface.copy(alpha = 0.92f)
                    },
                    border = if (loadState == CrossDeviceImageLoadState.READY) {
                        null
                    } else {
                        BorderStroke(0.5.dp, tokens.line2)
                    },
                ) {
                    Text(
                        text = "来自 $sourceLabel",
                        color = if (loadState == CrossDeviceImageLoadState.READY) Color.White else tokens.ink2,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = footerMeta.ifBlank { "图片" },
                    color = tokens.ink3,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (loadState != CrossDeviceImageLoadState.EXPIRED) {
                    CardPillButton(
                        label = "引用到输入框",
                        primary = false,
                        enabled = loadState != CrossDeviceImageLoadState.LOADING,
                        onClick = { actions.onQuoteFileToComposer(card) },
                    )
                }
            }
        }
    }

    inlinePreviewUri?.let { uri ->
        ImagePreviewDialog(images = listOf(uri)) {
            inlinePreviewUri = null
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CrossDeviceApprovalCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val actions = LocalCrossDeviceCardActions.current
    val actionSummary = card.payload.str("actionSummary") ?: card.title.ifBlank { "需要确认的操作" }
    val riskLevel = card.payload.str("riskLevel") ?: "L3"
    val highRisk = card.payload.bool("highRisk") == true
    val requiresLocalApproval = card.payload.bool("requiresLocalApproval") == true
    val mustApproveLocally = card.payload.bool("mustApproveLocally")
        ?: (requiresLocalApproval || riskLevel.uppercase() !in setOf("L1", "L2"))
    val isAskUser = card.payload.bool("isAskUser") == true
    val options = (card.payload["options"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
    val sourceLabel = card.sourceDeviceName.ifBlank { "Mac" }

    val isPending = card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_PENDING, ignoreCase = true)
    var confirmHighRisk by remember(card.cardId) { mutableStateOf(false) }
    var answerText by remember(card.cardId) { mutableStateOf("") }

    val (statusBadge, badgeTone) = when (card.status.lowercase()) {
        CrossDeviceUnifiedContract.CARD_STATUS_PENDING -> "待确认" to CardBadgeTone.WARNING
        CrossDeviceUnifiedContract.CARD_STATUS_DONE -> "已处理" to CardBadgeTone.SUCCESS
        CrossDeviceUnifiedContract.CARD_STATUS_FAILED -> "已拒绝" to CardBadgeTone.DANGER
        CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED -> "已过期" to CardBadgeTone.NEUTRAL
        else -> "已更新" to CardBadgeTone.NEUTRAL
    }

    CardShell(
        icon = Lucide.ShieldCheck,
        title = card.title.ifBlank { if (isAskUser) "来自 $sourceLabel 的提问" else "来自 $sourceLabel 的确认" },
        sourceLabel = sourceLabel,
        statusBadge = statusBadge,
        badgeTone = badgeTone,
        modifier = modifier,
    ) {
        Text(
            text = actionSummary,
            color = tokens.ink,
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
        )
        if (isPending) {
            val requiresBiometric = highRisk || mustApproveLocally
            when {
                isAskUser -> {
                    if (options.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            options.take(4).forEach { option ->
                                CardPillButton(
                                    label = option,
                                    primary = false,
                                    onClick = {
                                        actions.onResolveApproval(card, CrossDeviceWave2Contract.DECISION_ANSWER, option)
                                    },
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompactCardTextField(
                            value = answerText,
                            onValueChange = { answerText = it },
                            placeholder = "输入回复…",
                            modifier = Modifier.weight(1f),
                        )
                        CardPillButton(
                            label = "回复",
                            primary = true,
                            enabled = answerText.isNotBlank(),
                            onClick = {
                                actions.onResolveApproval(
                                    card,
                                    CrossDeviceWave2Contract.DECISION_ANSWER,
                                    answerText.trim(),
                                )
                            },
                        )
                    }
                }
                else -> {
                    // Phase 2 D6: allow remote approval for L3 / requiresLocalApproval when foreground + biometric verified.
                    if (requiresBiometric) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = workspace.redContainer,
                            border = BorderStroke(0.5.dp, workspace.red.copy(alpha = 0.28f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Icon(
                                    imageVector = Lucide.ShieldAlert,
                                    contentDescription = null,
                                    tint = workspace.red,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = if (confirmHighRisk) "再次点击后将进行生物识别确认" else "此操作风险较高，批准需本机生物识别确认",
                                    color = workspace.red,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CardPillButton(
                            label = if (requiresBiometric && confirmHighRisk) "确认批准" else "批准",
                            primary = true,
                            onClick = {
                                if (requiresBiometric && !confirmHighRisk) {
                                    confirmHighRisk = true
                                } else {
                                    actions.onResolveApproval(card, CrossDeviceWave2Contract.DECISION_APPROVE, null)
                                }
                            },
                        )
                        CardPillButton(
                            label = "拒绝",
                            primary = false,
                            danger = true,
                            onClick = {
                                confirmHighRisk = false
                                actions.onResolveApproval(card, CrossDeviceWave2Contract.DECISION_DENY, null)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CrossDeviceHandoffCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    if (card.isInlineHandoffSourceRow()) {
        CrossDeviceInlineHandoffSourceRow(card = card, modifier = modifier)
        return
    }
    val tokens = LocalAmberTokens.current
    val actions = LocalCrossDeviceCardActions.current
    val direction = card.payload.str("direction") ?: "in"
    val summary = card.payload.str("summary").orEmpty()
    val messageCount = card.payload.int("messageCount") ?: 0
    val targetDeviceName = card.payload.str("targetDeviceName") ?: "其他设备"
    val sourceLabel = card.sourceDeviceName.ifBlank { "其他设备" }
    val isIncoming = direction.equals("in", ignoreCase = true)
    val isPending = card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_PENDING, ignoreCase = true)

    val statusBadge = when {
        card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED, ignoreCase = true) -> "已过期"
        messageCount > 0 -> "${messageCount} 条上下文"
        isIncoming && isPending -> "可继续"
        isIncoming -> "已接力"
        else -> "已发出"
    }
    val badgeTone = when {
        card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED, ignoreCase = true) -> CardBadgeTone.NEUTRAL
        isIncoming && isPending -> CardBadgeTone.ACCENT
        else -> CardBadgeTone.SUCCESS
    }

    CardShell(
        icon = Lucide.ArrowRightLeft,
        title = if (isIncoming) {
            card.title.ifBlank { "来自 $sourceLabel 的对话接力" }
        } else {
            card.title.ifBlank { "已交给 $targetDeviceName" }
        },
        sourceLabel = if (isIncoming) sourceLabel else targetDeviceName,
        statusBadge = statusBadge,
        badgeTone = badgeTone,
        modifier = modifier,
    ) {
        if (summary.isNotBlank()) {
            Text(
                text = summary,
                color = tokens.ink2,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isIncoming && isPending) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CardPillButton(
                    label = "继续",
                    primary = true,
                    onClick = { actions.onContinueHandoff(card) },
                )
            }
        } else if (!isIncoming) {
            Text(
                text = "已交给 $targetDeviceName，可在对方设备上点击「继续」接着聊",
                color = tokens.ink3,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }
    }
}

/**
 * Compact single-line expandable source row rendered in-timeline above the auto-greet reply
 * (Spec §4.1):
 * - Default collapsed: `[icon] 来自 {sourceDeviceName} · {topic} [v]` (32–36dp, surface2, 0.5dp border, no shadow/badge).
 * - Expanded in-place (~200ms EaseInOut): shows only non-empty summary (≤5 lines), local attachments,
 *   open loops, and optional secondary button "把结果带回 {sourceDeviceName}".
 */
@Composable
private fun CrossDeviceInlineHandoffSourceRow(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val context = LocalContext.current
    val actions = LocalCrossDeviceCardActions.current
    val sourceLabel = card.payload.str("sourceDeviceName")
        ?: card.sourceDeviceName.takeIf { it.isNotBlank() }
        ?: "其他设备"
    val topic = card.payload.str("topic") ?: card.title.takeIf { it.isNotBlank() }
    val summary = card.payload.str("summary").orEmpty()
    val pendingTask = card.payload.str("pendingTask")
    val openLoops = (card.payload["openLoops"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        .ifEmpty { listOfNotNull(pendingTask) }
    val attachments = (card.payload["attachments"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
    val canReturnResult = !card.payload.str("sourceDeviceId").isNullOrBlank() &&
        !card.payload.str("sourceConversationId").isNullOrBlank()
    val hasExpandableContent = summary.isNotBlank() || openLoops.isNotEmpty() || attachments.isNotEmpty() || canReturnResult

    var expanded by remember(card.cardId) { mutableStateOf(false) }
    var previewImageUrl by remember(card.cardId) { mutableStateOf<String?>(null) }

    val rowShape = RoundedCornerShape(10.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 420.dp),
        shape = rowShape,
        color = tokens.surface2,
        border = BorderStroke(0.5.dp, tokens.line2),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 34.dp)
                    .clip(rowShape)
                    .clickable(enabled = hasExpandableContent) { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Lucide.ArrowRightLeft,
                    contentDescription = null,
                    tint = tokens.ink3,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = formatHandoffSourceRowLabel(sourceLabel, topic),
                    color = tokens.ink2,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hasExpandableContent) {
                    Icon(
                        imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = if (expanded) "收起" else "展开",
                        tint = tokens.ink3,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded && hasExpandableContent,
                enter = fadeIn(tween(190, easing = EaseInOut)) + expandVertically(tween(190, easing = EaseInOut)),
                exit = fadeOut(tween(180, easing = EaseInOut)) + shrinkVertically(tween(180, easing = EaseInOut)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(0.5.dp)
                            .background(tokens.line2),
                    )
                    if (summary.isNotBlank()) {
                        Text(
                            text = summary,
                            color = tokens.ink2,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (attachments.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            attachments.forEach { att ->
                                val mime = att.str("mimeType").orEmpty()
                                val localPath = att.str("localPath") ?: att.str("url")
                                val name = att.str("name") ?: "附件"
                                if (mime.startsWith("image/", ignoreCase = true) && !localPath.isNullOrBlank()) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 100.dp, max = 180.dp)
                                            .clip(ScreenViewportShape)
                                            .background(ScreenViewportBg)
                                            .border(0.5.dp, tokens.line2, ScreenViewportShape)
                                            .clickable { previewImageUrl = localPath },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        ZoomableAsyncImage(
                                            model = localPath,
                                            contentDescription = name,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                } else if (!localPath.isNullOrBlank()) {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = tokens.surface,
                                        border = BorderStroke(0.5.dp, tokens.line2),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { openLocalFileOrNotify(context, actions, localPath, mime) },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Icon(
                                                imageVector = Lucide.FileText,
                                                contentDescription = null,
                                                tint = tokens.accent,
                                                modifier = Modifier.size(14.dp),
                                            )
                                            Text(
                                                text = name,
                                                color = tokens.ink,
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (openLoops.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            openLoops.take(4).forEach { loop ->
                                Text(
                                    text = "· $loop",
                                    color = tokens.ink3,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (canReturnResult) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Start,
                        ) {
                            CardPillButton(
                                label = "把结果带回 $sourceLabel",
                                primary = false,
                                onClick = { actions.onReturnHandoffResult(card) },
                            )
                        }
                    }
                }
            }
        }
    }

    previewImageUrl?.let { url ->
        ImagePreviewDialog(images = listOf(url)) {
            previewImageUrl = null
        }
    }
}

/**
 * Contract §4.2 multi-step cross-device orchestration progress card (`kind = "orchestration"`).
 * Renders each device step's live status and final summary/attachments in-place inside the timeline.
 */
@Composable
private fun CrossDeviceOrchestrationCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val context = LocalContext.current
    val actions = LocalCrossDeviceCardActions.current
    val steps = (card.payload["steps"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val finalResult = card.payload["finalResult"] as? JsonObject
    val finalSummary = finalResult?.str("summary").orEmpty()
    val finalAttachments = (finalResult?.get("attachments") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val completedCount = steps.count { it.str("status").equals(CrossDeviceUnifiedContract.ORCH_STEP_DONE, ignoreCase = true) }
    val hasWaitingApproval = steps.any {
        it.str("status").equals(CrossDeviceUnifiedContract.ORCH_STEP_WAITING_APPROVAL, ignoreCase = true)
    }

    val (statusBadge, badgeTone) = when {
        hasWaitingApproval -> "等你确认" to CardBadgeTone.WARNING
        card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_RUNNING, ignoreCase = true) ->
            (if (steps.isNotEmpty()) "进行中 · $completedCount/${steps.size}" else "进行中") to CardBadgeTone.ACCENT
        card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_DONE, ignoreCase = true) -> "已完成" to CardBadgeTone.SUCCESS
        card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_FAILED, ignoreCase = true) -> "未完成" to CardBadgeTone.DANGER
        card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED, ignoreCase = true) -> "已过期" to CardBadgeTone.NEUTRAL
        else -> "排队中" to CardBadgeTone.NEUTRAL
    }

    CardShell(
        icon = Lucide.Layers,
        title = card.title.ifBlank { "跨设备协同任务" },
        sourceLabel = if (steps.isNotEmpty()) "${steps.size} 个步骤" else card.sourceDeviceName.ifBlank { "跨设备" },
        statusBadge = statusBadge,
        badgeTone = badgeTone,
        showLiveDot = card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_RUNNING, ignoreCase = true),
        modifier = modifier.animateContentSize(),
    ) {
        if (steps.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                steps.forEachIndexed { idx, step ->
                    val stStatus = step.str("status")?.lowercase() ?: CrossDeviceUnifiedContract.ORCH_STEP_PENDING
                    val stTitle = step.str("title") ?: "步骤 ${idx + 1}"
                    val stDevice = step.str("targetDeviceName")
                    val stOut = step.str("outputSummary")
                    val (dotColor, statusText) = when (stStatus) {
                        CrossDeviceUnifiedContract.ORCH_STEP_DONE -> workspace.green to "完成"
                        CrossDeviceUnifiedContract.ORCH_STEP_RUNNING -> tokens.accent to "执行中"
                        CrossDeviceUnifiedContract.ORCH_STEP_WAITING_APPROVAL -> workspace.amber to "待确认"
                        CrossDeviceUnifiedContract.ORCH_STEP_FAILED -> workspace.red to "失败"
                        CrossDeviceUnifiedContract.ORCH_STEP_SKIPPED -> tokens.ink3 to "已跳过"
                        else -> tokens.ink3.copy(alpha = 0.55f) to "排队"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .size(16.dp)
                                .clip(CircleShape)
                                .background(dotColor.copy(alpha = if (tokens.isDark) 0.22f else 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            when (stStatus) {
                                CrossDeviceUnifiedContract.ORCH_STEP_DONE -> Icon(
                                    imageVector = Lucide.Check,
                                    contentDescription = null,
                                    tint = dotColor,
                                    modifier = Modifier.size(10.dp),
                                )
                                CrossDeviceUnifiedContract.ORCH_STEP_FAILED -> Icon(
                                    imageVector = Lucide.X,
                                    contentDescription = null,
                                    tint = dotColor,
                                    modifier = Modifier.size(10.dp),
                                )
                                else -> Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stTitle,
                                    color = tokens.ink,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (!stDevice.isNullOrBlank()) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = tokens.surface2,
                                    ) {
                                        Text(
                                            text = stDevice,
                                            color = tokens.ink3,
                                            fontSize = 10.5.sp,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = statusText,
                                    color = dotColor,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                            if (!stOut.isNullOrBlank()) {
                                Text(
                                    text = stOut,
                                    color = tokens.ink2,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (finalSummary.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(tokens.line2),
            )
            Text(
                text = finalSummary,
                color = tokens.ink,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
        if (finalAttachments.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                finalAttachments.forEach { att ->
                    val name = att.str("name") ?: "产出附件"
                    val mime = att.str("mimeType").orEmpty()
                    val localPath = att.str("localPath") ?: att.str("url")
                    if (!localPath.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = tokens.surface2,
                            border = BorderStroke(0.5.dp, tokens.line2),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { openLocalFileOrNotify(context, actions, localPath, mime) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Icon(
                                    imageVector = Lucide.FileText,
                                    contentDescription = null,
                                    tint = tokens.accent,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = name,
                                    color = tokens.ink,
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatVideoDuration(durationMs: Long?): String? {
    val ms = durationMs?.takeIf { it > 0L } ?: return null
    val totalSec = ((ms + 500L) / 1000L).coerceAtLeast(1L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%d:%02d".format(min, sec)
}

@Composable
private fun CardShell(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    sourceLabel: String,
    statusBadge: String,
    badgeTone: CardBadgeTone = CardBadgeTone.NEUTRAL,
    showLiveDot: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val (badgeBg, badgeFg) = when (badgeTone) {
        CardBadgeTone.ACCENT -> tokens.accent.copy(alpha = if (tokens.isDark) 0.20f else 0.12f) to tokens.accent
        CardBadgeTone.SUCCESS -> workspace.green.copy(alpha = if (tokens.isDark) 0.20f else 0.12f) to workspace.green
        CardBadgeTone.WARNING -> workspace.amber.copy(alpha = if (tokens.isDark) 0.20f else 0.13f) to workspace.amber
        CardBadgeTone.DANGER -> workspace.red.copy(alpha = if (tokens.isDark) 0.20f else 0.12f) to workspace.red
        CardBadgeTone.NEUTRAL -> tokens.surface2 to tokens.ink2
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 420.dp),
        shape = CardContainerShape,
        color = tokens.surface,
        border = BorderStroke(0.75.dp, tokens.line2),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    modifier = Modifier.size(30.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = tokens.accent.copy(alpha = if (tokens.isDark) 0.18f else 0.11f),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = tokens.accent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = title,
                        color = tokens.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (sourceLabel.isNotBlank()) {
                        Text(
                            text = sourceLabel,
                            color = tokens.ink3,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (statusBadge.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = badgeBg,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (showLiveDot) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(badgeFg),
                                )
                            }
                            Text(
                                text = statusBadge,
                                color = badgeFg,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            content()
        }
    }
}

@Composable
private fun CompactCardTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(tokens.surface2)
            .border(0.75.dp, tokens.line2, RoundedCornerShape(11.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                color = tokens.ink3,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(
                color = tokens.ink,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            ),
            cursorBrush = SolidColor(tokens.accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun CardPillButton(
    label: String,
    primary: Boolean,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val primaryInk = if (tokens.accent.luminance() < 0.45f) Color.White else tokens.accentInk
    val bgColor = when {
        primary -> tokens.accent
        danger -> workspace.redContainer
        else -> tokens.surface2
    }
    val fgColor = when {
        primary -> primaryInk
        danger -> workspace.red
        else -> tokens.ink
    }
    val border = when {
        primary -> null
        danger -> BorderStroke(0.5.dp, workspace.red.copy(alpha = 0.28f))
        else -> BorderStroke(0.5.dp, tokens.line2)
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        border = border,
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.42f)
            .heightIn(min = 34.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = fgColor,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun openLocalFileOrNotify(
    context: android.content.Context,
    actions: CrossDeviceCardActions,
    pathOrUri: String,
    mimeType: String?,
) {
    val result = openLocalFileUri(context, pathOrUri, mimeType)
    if (result is LocalFileOpenResult.Failed) {
        val onError = actions.onFileError
        if (onError != null) {
            onError(result.message)
        } else {
            Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show()
        }
    }
}

internal fun resolveOpenFileMimeType(mimeType: String?, pathOrUri: String): String {
    val normalized = mimeType?.trim().orEmpty()
    if (normalized.isNotEmpty() && !normalized.equals("application/octet-stream", ignoreCase = true)) {
        return normalized
    }
    val ext = pathOrUri.substringBefore('?').substringAfterLast('.', missingDelimiterValue = "").lowercase()
    if (ext in setOf("md", "markdown", "log")) return "text/plain"
    if (ext.isNotEmpty()) {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return "*/*"
}

internal fun buildOpenLocalFileChooserIntent(
    context: android.content.Context,
    pathOrUri: String,
    mimeType: String?,
): Pair<Intent?, LocalFileOpenResult.Failed?> {
    val trimmed = pathOrUri.trim()
    if (trimmed.isEmpty()) {
        return null to LocalFileOpenResult.Failed("文件不存在或已被清理")
    }
    val contentUri = if (trimmed.startsWith("content://")) {
        trimmed.toUri()
    } else {
        val file = if (trimmed.startsWith("file://")) {
            runCatching { trimmed.toUri().toFile() }.getOrNull()
        } else {
            File(trimmed)
        }
        if (file == null || !file.isFile || !file.exists()) {
            return null to LocalFileOpenResult.Failed("文件不存在或已被清理")
        }
        try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: IllegalArgumentException) {
            return null to LocalFileOpenResult.Failed("无法访问该本地文件")
        }
    }

    val needsNewTask = context !is Activity
    var resolvedMime = resolveOpenFileMimeType(mimeType, trimmed)
    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(contentUri, resolvedMime)
        clipData = ClipData.newRawUri(null, contentUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    val pm = context.packageManager
    fun hasExternalHandler(intent: Intent): Boolean =
        pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .any { it.activityInfo?.packageName != context.packageName }

    if (!hasExternalHandler(viewIntent)) {
        if (resolvedMime != "*/*") {
            resolvedMime = "*/*"
            viewIntent.setDataAndType(contentUri, resolvedMime)
            if (!hasExternalHandler(viewIntent)) {
                return null to LocalFileOpenResult.Failed("手机上暂无可打开此文件的应用")
            }
        } else {
            return null to LocalFileOpenResult.Failed("手机上暂无可打开此文件的应用")
        }
    }

    val chooser = Intent.createChooser(viewIntent, null).apply {
        clipData = ClipData.newRawUri(null, contentUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return chooser to null
}

internal fun openLocalFileUri(
    context: android.content.Context,
    pathOrUri: String,
    mimeType: String?,
): LocalFileOpenResult {
    val (chooser, buildError) = buildOpenLocalFileChooserIntent(context, pathOrUri, mimeType)
    if (buildError != null || chooser == null) {
        return buildError ?: LocalFileOpenResult.Failed("打开文件失败，请稍后重试")
    }
    return try {
        context.startActivity(chooser)
        LocalFileOpenResult.Opened
    } catch (_: ActivityNotFoundException) {
        LocalFileOpenResult.Failed("手机上暂无可打开此文件的应用")
    } catch (_: SecurityException) {
        LocalFileOpenResult.Failed("没有权限打开该文件")
    } catch (_: Exception) {
        LocalFileOpenResult.Failed("打开文件失败，请稍后重试")
    }
}

private fun humanMimeLabel(mime: String): String = when {
    mime.equals("application/pdf", ignoreCase = true) -> "PDF 文档"
    mime.startsWith("image/", ignoreCase = true) -> "图片"
    mime.startsWith("video/", ignoreCase = true) -> "视频"
    mime.startsWith("audio/", ignoreCase = true) -> "音频"
    mime.startsWith("text/", ignoreCase = true) -> "文本文档"
    else -> "文件"
}

private fun JsonObject.str(key: String): String? =
    (get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.long(key: String): Long? =
    (get(key) as? JsonPrimitive)?.longOrNull

private fun JsonObject.int(key: String): Int? =
    (get(key) as? JsonPrimitive)?.intOrNull

private fun JsonObject.bool(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.booleanOrNull
