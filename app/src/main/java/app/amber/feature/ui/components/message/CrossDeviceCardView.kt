package app.amber.feature.ui.components.message

import android.content.Intent
import android.text.format.Formatter
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.Screen
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.display.VirtualDisplayLastFrameCache
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.ui.components.ai.VirtualDisplayOperationPreviewThumbnail
import app.amber.feature.ui.components.richtext.ZoomableAsyncImage
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MonitorSmartphone
import com.composables.icons.lucide.ShieldCheck
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Callbacks provided by the hosting chat scaffold for interactive [UIMessagePart.CrossDeviceCard] actions.
 */
data class CrossDeviceCardActions(
    val onScreenRefresh: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onOpenFile: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onSendFileToAgent: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
    val onResolveApproval: (card: UIMessagePart.CrossDeviceCard, decision: String, answer: String?) -> Unit = { _, _, _ -> },
    val onContinueHandoff: (card: UIMessagePart.CrossDeviceCard) -> Unit = {},
)

val LocalCrossDeviceCardActions = compositionLocalOf { CrossDeviceCardActions() }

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
        else -> CrossDeviceResultCard(card, modifier)
    }
}

@Composable
private fun CrossDeviceScreenCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val navController = LocalNavController.current
    val actions = LocalCrossDeviceCardActions.current
    val scope = rememberCoroutineScope()
    val liveSessionId = card.payload.str("liveSessionId")
    val imageRef = card.payload.str("imageRef")
    val activeRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val cacheVersion by VirtualDisplayLastFrameCache.version.collectAsStateWithLifecycle()
    val liveRun = liveSessionId?.let { activeRuns[it] }
    val frozenBitmap = remember(liveSessionId, cacheVersion, liveRun == null) {
        if (liveRun == null && !liveSessionId.isNullOrBlank()) {
            VirtualDisplayLastFrameCache.decodeImageBitmap(liveSessionId)
        } else null
    }
    val statusBadge = when {
        liveRun != null -> "实时画面"
        !liveSessionId.isNullOrBlank() -> "已结束 · 最后一帧"
        card.status == CrossDeviceUnifiedContract.CARD_STATUS_FAILED -> "获取失败"
        else -> "屏幕快照"
    }

    CardShell(
        icon = Lucide.MonitorSmartphone,
        title = card.title.ifBlank { "屏幕画面" },
        sourceLabel = card.sourceDeviceName.ifBlank { "本机" },
        statusBadge = statusBadge,
        modifier = modifier,
    ) {
        if (liveRun != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { navController.navigate(Screen.PhoneUseLive(liveRun.runId)) },
            ) {
                VirtualDisplayOperationPreviewThumbnail(
                    activeRun = liveRun,
                    badgeText = "点击全屏查看",
                )
            }
        } else if (frozenBitmap != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF141416))
                    .clickable {
                        if (!liveSessionId.isNullOrBlank()) {
                            navController.navigate(Screen.PhoneUseLive(liveSessionId))
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = frozenBitmap,
                    contentDescription = "虚拟屏最后一帧",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else if (!imageRef.isNullOrBlank()) {
            ZoomableAsyncImage(
                model = imageRef,
                contentDescription = card.title.ifBlank { "屏幕画面" },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 140.dp, max = 260.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )
        } else {
            Text(
                text = "画面已结束，点击下方「再看一次」重新获取",
                color = tokens.ink3,
                fontSize = 12.5.sp,
            )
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
                    onClick = { scope.launch { liveRun.emergencyStop() } },
                )
            } else {
                CardPillButton(
                    label = "再看一次",
                    primary = true,
                    onClick = { actions.onScreenRefresh(card) },
                )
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
    val targetLabel = card.payload.str("targetLabel") ?: card.sourceDeviceName.ifBlank { "跨设备" }
    val summary = card.payload.str("summary").orEmpty()
    val detailText = card.payload.str("detailText").orEmpty()
    val attachments = (card.payload["attachments"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
    var expanded by remember(card.cardId) { mutableStateOf(false) }
    val hasExpandableDetail = detailText.isNotBlank() && detailText.trim() != summary.trim()

    val statusBadge = when (card.status.lowercase()) {
        CrossDeviceUnifiedContract.CARD_STATUS_RUNNING -> "执行中"
        CrossDeviceUnifiedContract.CARD_STATUS_FAILED -> "未完成"
        CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED -> "已过期"
        CrossDeviceUnifiedContract.CARD_STATUS_PENDING -> "等待中"
        else -> "已完成"
    }

    CardShell(
        icon = Lucide.Check,
        title = card.title.ifBlank { "${targetLabel}执行结果" },
        sourceLabel = targetLabel,
        statusBadge = statusBadge,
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
                        ZoomableAsyncImage(
                            model = localPath,
                            contentDescription = name,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .clip(RoundedCornerShape(10.dp)),
                        )
                    } else if (!localPath.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = tokens.surface2,
                            border = BorderStroke(0.5.dp, tokens.floatingOutline),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { openLocalFileUri(context, localPath, mime) },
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
                    .padding(vertical = 2.dp),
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

@Composable
private fun CrossDeviceFileCard(
    card: UIMessagePart.CrossDeviceCard,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val context = LocalContext.current
    val actions = LocalCrossDeviceCardActions.current
    val name = card.payload.str("name") ?: card.title.ifBlank { "文件" }
    val mimeType = card.payload.str("mimeType").orEmpty()
    val sizeBytes = card.payload.long("sizeBytes") ?: 0L
    val sizeText = remember(sizeBytes) {
        if (sizeBytes > 0L) Formatter.formatShortFileSize(context, sizeBytes) else ""
    }

    CardShell(
        icon = Lucide.FileText,
        title = name,
        sourceLabel = card.sourceDeviceName.ifBlank { "跨设备文件" },
        statusBadge = sizeText.ifBlank { "文件" },
        modifier = modifier,
    ) {
        if (mimeType.isNotBlank()) {
            Text(
                text = humanMimeLabel(mimeType),
                color = tokens.ink3,
                fontSize = 12.sp,
            )
        }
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
                label = "交给 Agent 处理",
                primary = true,
                onClick = { actions.onSendFileToAgent(card) },
            )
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

    val statusBadge = when (card.status.lowercase()) {
        CrossDeviceUnifiedContract.CARD_STATUS_PENDING -> "待确认"
        CrossDeviceUnifiedContract.CARD_STATUS_DONE -> "已处理"
        CrossDeviceUnifiedContract.CARD_STATUS_FAILED -> "已拒绝"
        CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED -> "已过期"
        else -> "已更新"
    }

    CardShell(
        icon = Lucide.ShieldCheck,
        title = card.title.ifBlank { if (isAskUser) "来自 $sourceLabel 的提问" else "来自 $sourceLabel 的确认" },
        sourceLabel = sourceLabel,
        statusBadge = statusBadge,
        modifier = modifier,
    ) {
        Text(
            text = actionSummary,
            color = tokens.ink,
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
        )
        if (isPending) {
            when {
                isAskUser && !mustApproveLocally -> {
                    if (options.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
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
                        OutlinedTextField(
                            value = answerText,
                            onValueChange = { answerText = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            placeholder = { Text("输入回复…", fontSize = 13.sp) },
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
                mustApproveLocally -> {
                    Text(
                        text = "请到 $sourceLabel 上处理",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CardPillButton(
                            label = "拒绝",
                            primary = false,
                            onClick = {
                                actions.onResolveApproval(card, CrossDeviceWave2Contract.DECISION_DENY, null)
                            },
                        )
                    }
                }
                else -> {
                    if (highRisk) {
                        Text(
                            text = if (confirmHighRisk) "再次点击后将进行生物识别确认" else "此操作风险较高，批准需本机生物识别确认",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CardPillButton(
                            label = if (highRisk && confirmHighRisk) "确认批准" else "批准",
                            primary = true,
                            onClick = {
                                if (highRisk && !confirmHighRisk) {
                                    confirmHighRisk = true
                                } else {
                                    actions.onResolveApproval(card, CrossDeviceWave2Contract.DECISION_APPROVE, null)
                                }
                            },
                        )
                        CardPillButton(
                            label = "拒绝",
                            primary = false,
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
    val tokens = LocalAmberTokens.current
    val actions = LocalCrossDeviceCardActions.current
    val direction = card.payload.str("direction") ?: "in"
    val summary = card.payload.str("summary").orEmpty()
    val messageCount = card.payload.int("messageCount") ?: 0
    val targetDeviceName = card.payload.str("targetDeviceName") ?: "其他设备"
    val sourceLabel = card.sourceDeviceName.ifBlank { "其他设备" }
    val isIncoming = direction.equals("in", ignoreCase = true)
    val isPending = card.status.equals(CrossDeviceUnifiedContract.CARD_STATUS_PENDING, ignoreCase = true)

    CardShell(
        icon = Lucide.ArrowRightLeft,
        title = if (isIncoming) {
            card.title.ifBlank { "来自 $sourceLabel 的对话接力" }
        } else {
            card.title.ifBlank { "已交给 $targetDeviceName" }
        },
        sourceLabel = if (isIncoming) sourceLabel else targetDeviceName,
        statusBadge = if (messageCount > 0) "${messageCount} 条上下文" else if (isIncoming) "可继续" else "已发出",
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
            )
        }
    }
}

@Composable
private fun CardShell(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    sourceLabel: String,
    statusBadge: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 420.dp),
        shape = RoundedCornerShape(16.dp),
        color = tokens.surface,
        border = BorderStroke(0.75.dp, tokens.floatingOutline),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tokens.accent,
                    modifier = Modifier.size(16.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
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
                        color = tokens.surface2,
                    ) {
                        Text(
                            text = statusBadge,
                            color = tokens.ink2,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            maxLines = 1,
                        )
                    }
                }
            }
            content()
        }
    }
}

@Composable
private fun CardPillButton(
    label: String,
    primary: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (primary) tokens.accent else tokens.surface2,
        border = if (primary) null else BorderStroke(0.5.dp, tokens.floatingOutline),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (primary) tokens.accentInk else tokens.ink,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            maxLines = 1,
        )
    }
}

internal fun openLocalFileUri(context: android.content.Context, pathOrUri: String, mimeType: String?) {
    runCatching {
        val uri = if (pathOrUri.startsWith("file://") || pathOrUri.startsWith("content://")) {
            pathOrUri.toUri()
        } else {
            android.net.Uri.fromFile(File(pathOrUri))
        }
        val contentUri = if (uri.scheme == "file") {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", uri.toFile())
        } else {
            uri
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mimeType?.takeIf { it.isNotBlank() } ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
