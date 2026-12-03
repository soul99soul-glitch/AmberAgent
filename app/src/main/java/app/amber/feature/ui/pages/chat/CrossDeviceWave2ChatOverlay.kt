package app.amber.feature.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import app.amber.agent.Screen
import app.amber.core.model.Conversation
import app.amber.core.utils.base64Encode
import app.amber.feature.macgateway.ConversationHandoffCreateRequest
import app.amber.feature.macgateway.CrossDeviceApprovalEntry
import app.amber.feature.macgateway.CrossDeviceHandoffEntry
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.HandoffMessageSnippet
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.Laptop
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.X
import kotlin.uuid.Uuid

/**
 * Pure helper that builds a bounded [ConversationHandoffCreateRequest] from the active Android
 * [Conversation] for `POST /v2/handoff`.
 */
internal fun buildConversationHandoffRequest(
    conversation: Conversation,
    dialogueRole: GatewayEndpointRole?,
    workItemId: String? = null,
    targetDeviceId: String? = null,
    pendingTask: String? = null,
    sourceDeviceName: String = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android",
): ConversationHandoffCreateRequest =
    app.amber.feature.tools.CrossDeviceTools.buildUnifiedHandoffRequest(
        conversation = conversation,
        sourceDeviceName = sourceDeviceName,
        targetDeviceId = targetDeviceId,
        pendingTask = pendingTask,
        dialogueRole = dialogueRole,
        workItemId = workItemId,
    )

/**
 * Formats a clean continuation prompt when continuing a handoff received from another device.
 */
internal fun formatHandoffContinuationPrompt(entry: CrossDeviceHandoffEntry): String {
    val item = entry.item
    return buildString {
        append("继续我在 ${item.sourceLabel()} 上的对话")
        item.title?.takeIf { it.isNotBlank() }?.let { append("「").append(it).append("」") }
        append("。")
        if (item.summary.isNotBlank()) {
            append("\n摘要：").append(item.summary.take(300))
        }
        val tail = item.recentMessages.takeLast(2)
        if (tail.isNotEmpty()) {
            append("\n最近上下文：")
            tail.forEach { snippet ->
                val speaker = when (snippet.role.lowercase()) {
                    "user" -> "我"
                    "assistant" -> "Amber"
                    else -> "上下文"
                }
                append("\n- ").append(speaker).append("：").append(snippet.text.take(160))
            }
        }
    }
}

internal fun handoffChatRoute(entry: CrossDeviceHandoffEntry): Screen.Chat =
    Screen.Chat(
        id = entry.item.conversationId
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?.toString() ?: Uuid.random().toString(),
        text = formatHandoffContinuationPrompt(entry).base64Encode(),
    )

/**
 * Compact floating banners below the chat top chrome for:
 * - #3 Cross-device pending approval / ask_user card (one-tap approve / deny / answer)
 * - #7 Incoming conversation handoff banner ("继续来自 XX 的对话")
 */
@Composable
internal fun CrossDeviceWave2ChatOverlay(
    visible: Boolean,
    approval: CrossDeviceApprovalEntry?,
    handoff: CrossDeviceHandoffEntry?,
    busy: Boolean,
    onResolveApproval: (entry: CrossDeviceApprovalEntry, decision: String, answer: String?) -> Unit,
    onContinueHandoff: (entry: CrossDeviceHandoffEntry) -> Unit,
    onDismissHandoff: (entry: CrossDeviceHandoffEntry) -> Unit,
    handoffOrigin: app.amber.feature.macgateway.HandoffOriginPointer? = null,
    onReturnHandoffResult: ((app.amber.feature.macgateway.HandoffOriginPointer) -> Unit)? = null,
    onDismissHandoffOrigin: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val showReturnBar = handoffOrigin != null && onReturnHandoffResult != null
    AnimatedVisibility(
        visible = visible && (approval != null || handoff != null || showReturnBar),
        enter = fadeIn() + slideInVertically { -it / 3 },
        exit = fadeOut() + slideOutVertically { -it / 3 },
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (approval != null) {
                CrossDeviceApprovalBannerCard(
                    entry = approval,
                    busy = busy,
                    onResolve = { decision, answer -> onResolveApproval(approval, decision, answer) },
                )
            }
            if (handoff != null) {
                CrossDeviceHandoffBannerCard(
                    entry = handoff,
                    busy = busy,
                    onContinue = { onContinueHandoff(handoff) },
                    onDismiss = { onDismissHandoff(handoff) },
                )
            }
            if (handoffOrigin != null && onReturnHandoffResult != null) {
                HandoffReturnResultBannerCard(
                    origin = handoffOrigin,
                    busy = busy,
                    onReturnResult = { onReturnHandoffResult(handoffOrigin) },
                    onDismiss = onDismissHandoffOrigin,
                )
            }
        }
    }
}

@Composable
private fun HandoffReturnResultBannerCard(
    origin: app.amber.feature.macgateway.HandoffOriginPointer,
    busy: Boolean,
    onReturnResult: () -> Unit,
    onDismiss: (() -> Unit)?,
) {
    val tokens = LocalAmberTokens.current
    val sourceName = origin.sourceDeviceName.ifBlank { "原设备" }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = tokens.surface.copy(alpha = 0.97f),
        border = BorderStroke(0.75.dp, tokens.line2),
        shadowElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Lucide.ArrowRightLeft,
                contentDescription = null,
                tint = tokens.accent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "来自 $sourceName 的接力会话",
                color = tokens.ink2,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            BannerPillButton(
                label = "带回结果",
                primary = true,
                enabled = !busy,
                onClick = onReturnResult,
            )
            if (onDismiss != null) {
                Icon(
                    imageVector = Lucide.X,
                    contentDescription = "关闭",
                    tint = tokens.ink3,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(enabled = !busy, onClick = onDismiss)
                        .padding(6.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CrossDeviceApprovalBannerCard(
    entry: CrossDeviceApprovalEntry,
    busy: Boolean,
    onResolve: (decision: String, answer: String?) -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val item = entry.item
    var answerText by remember(entry) { mutableStateOf("") }
    var confirmHighRisk by remember(entry) { mutableStateOf(false) }
    val sourceLabel = CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
        .takeIf { it != "其他设备" } ?: entry.gatewayName.ifBlank { "其他设备" }
    val title = if (item.isAskUser) "来自 $sourceLabel 的提问" else "来自 $sourceLabel 的确认请求"
    val detail = if (item.isAskUser) {
        item.question?.takeIf { it.isNotBlank() } ?: item.detail.ifBlank { "等待你的回答" }
    } else {
        item.detail.ifBlank { "等待确认操作" }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = tokens.surface.copy(alpha = 0.97f),
        border = BorderStroke(0.75.dp, tokens.line2),
        shadowElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Lucide.ShieldCheck,
                    contentDescription = null,
                    tint = tokens.accent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = title,
                    color = tokens.ink,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = detail,
                color = tokens.ink2,
                fontSize = 13.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.isAskUser) {
                val options = item.options.orEmpty().filter { it.isNotBlank() }
                if (options.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        options.take(4).forEach { option ->
                            BannerPillButton(
                                label = option,
                                primary = false,
                                enabled = !busy,
                                onClick = { onResolve(CrossDeviceWave2Contract.DECISION_ANSWER, option) },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 38.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(tokens.surface2)
                            .border(0.75.dp, tokens.line2, RoundedCornerShape(11.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (answerText.isEmpty()) {
                            Text(
                                text = "输入回复…",
                                color = tokens.ink3,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = answerText,
                            onValueChange = { answerText = it },
                            singleLine = true,
                            textStyle = TextStyle(color = tokens.ink, fontSize = 13.sp, lineHeight = 18.sp),
                            cursorBrush = SolidColor(tokens.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    BannerPillButton(
                        label = "回复",
                        primary = true,
                        enabled = !busy && answerText.isNotBlank(),
                        onClick = { onResolve(CrossDeviceWave2Contract.DECISION_ANSWER, answerText.trim()) },
                    )
                }
            } else {
                // Phase 2 D6: allow remote approval for L3 / requiresLocalApproval with foreground biometric verification.
                val needsBiometric = item.requiresBiometricApproval
                if (needsBiometric) {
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
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BannerPillButton(
                        label = if (needsBiometric && confirmHighRisk) "确认批准" else "批准",
                        primary = true,
                        enabled = !busy,
                        onClick = {
                            if (needsBiometric && !confirmHighRisk) {
                                confirmHighRisk = true
                            } else {
                                onResolve(CrossDeviceWave2Contract.DECISION_APPROVE, null)
                            }
                        },
                    )
                    BannerPillButton(
                        label = "拒绝",
                        primary = false,
                        danger = true,
                        enabled = !busy,
                        onClick = {
                            confirmHighRisk = false
                            onResolve(CrossDeviceWave2Contract.DECISION_DENY, null)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CrossDeviceHandoffBannerCard(
    entry: CrossDeviceHandoffEntry,
    busy: Boolean,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val item = entry.item
    val subtitle = item.title?.takeIf { it.isNotBlank() } ?: item.summary.take(64)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = tokens.surface.copy(alpha = 0.97f),
        border = BorderStroke(0.75.dp, tokens.line2),
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Lucide.ArrowRightLeft,
                contentDescription = null,
                tint = tokens.accent,
                modifier = Modifier.size(16.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "继续来自 ${item.sourceLabel()} 的对话",
                    color = tokens.ink,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        color = tokens.ink3,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            BannerPillButton(
                label = "继续",
                primary = true,
                enabled = !busy,
                onClick = onContinue,
            )
            Icon(
                imageVector = Lucide.X,
                contentDescription = "关闭",
                tint = tokens.ink3,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(enabled = !busy, onClick = onDismiss)
                    .padding(6.dp),
            )
        }
    }
}

@Composable
private fun BannerPillButton(
    label: String,
    primary: Boolean,
    danger: Boolean = false,
    enabled: Boolean,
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
