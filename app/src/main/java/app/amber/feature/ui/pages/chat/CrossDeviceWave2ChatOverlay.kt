package app.amber.feature.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.Lucide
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
): ConversationHandoffCreateRequest {
    val snippets = conversation.messageNodes
        .map { it.currentMessage }
        .filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
        .mapNotNull { msg ->
            val text = msg.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text.trim() }
                .trim()
                .take(CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPET_CHARS)
            if (text.isEmpty()) null else HandoffMessageSnippet(
                role = if (msg.role == MessageRole.USER) "user" else "assistant",
                text = text,
            )
        }
        .takeLast(CrossDeviceWave2Contract.MAX_HANDOFF_SNIPPETS)

    val host = when (dialogueRole) {
        GatewayEndpointRole.CLOUD -> CrossDeviceWave2Contract.HANDOFF_HOST_CLOUD
        GatewayEndpointRole.MAC -> CrossDeviceWave2Contract.HANDOFF_HOST_MAC
        null -> CrossDeviceWave2Contract.HANDOFF_HOST_LOCAL
    }
    val title = conversation.title.trim()
        .takeIf { it.isNotEmpty() }
        ?.take(CrossDeviceWave2Contract.MAX_HANDOFF_TITLE_CHARS)
    val latestText = snippets.lastOrNull()?.text.orEmpty()
    val summary = buildString {
        if (!title.isNullOrBlank()) {
            append(title)
            if (latestText.isNotBlank()) append("：")
        }
        if (latestText.isNotBlank()) {
            append(latestText)
        } else if (title.isNullOrBlank()) {
            append("继续当前的 Amber 对话")
        }
    }.take(CrossDeviceWave2Contract.MAX_HANDOFF_SUMMARY_CHARS)

    return ConversationHandoffCreateRequest(
        conversationId = conversation.id.toString(),
        workItemId = workItemId?.takeIf { it.isNotBlank() },
        host = host,
        title = title,
        summary = summary,
        recentMessages = snippets.takeIf { it.isNotEmpty() },
    )
}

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
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible && (approval != null || handoff != null),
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
    val item = entry.item
    var answerText by remember(entry) { mutableStateOf("") }
    var confirmHighRisk by remember(entry) { mutableStateOf(false) }
    val sourceLabel = CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
        .takeIf { it != "其他设备" } ?: entry.gatewayName.ifBlank { "其他设备" }
    val title = if (item.isAskUser) "来自 $sourceLabel 的提问" else "来自 $sourceLabel 的确认请求"
    val detail = if (item.isAskUser) {
        item.question?.takeIf { it.isNotBlank() } ?: item.detail.ifBlank { "等待你的回答" }
    } else {
        item.detail.takeIf { it.isNotBlank() } ?: item.toolName.ifBlank { "等待确认操作" }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = tokens.surface.copy(alpha = 0.96f),
        border = BorderStroke(0.8.dp, tokens.floatingOutline),
        shadowElevation = 6.dp,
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
            if (item.isAskUser && !item.mustApproveLocally) {
                val options = item.options.orEmpty().filter { it.isNotBlank() }
                if (options.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                    OutlinedTextField(
                        value = answerText,
                        onValueChange = { answerText = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("输入回复…", fontSize = 13.sp) },
                    )
                    BannerPillButton(
                        label = "回复",
                        primary = true,
                        enabled = !busy && answerText.isNotBlank(),
                        onClick = { onResolve(CrossDeviceWave2Contract.DECISION_ANSWER, answerText.trim()) },
                    )
                }
            } else if (item.mustApproveLocally) {
                Text(
                    text = "高风险操作，请在 $sourceLabel 本机亲自确认",
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BannerPillButton(
                        label = "拒绝",
                        primary = false,
                        enabled = !busy,
                        onClick = { onResolve(CrossDeviceWave2Contract.DECISION_DENY, null) },
                    )
                }
            } else {
                if (item.highRisk) {
                    Text(
                        text = if (confirmHighRisk) "再次点击以确认批准高风险操作" else "此操作风险较高，请核对后批准",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BannerPillButton(
                        label = if (item.highRisk && confirmHighRisk) "确认批准" else "批准",
                        primary = true,
                        enabled = !busy,
                        onClick = {
                            if (item.highRisk && !confirmHighRisk) {
                                confirmHighRisk = true
                            } else {
                                onResolve(CrossDeviceWave2Contract.DECISION_APPROVE, null)
                            }
                        },
                    )
                    BannerPillButton(
                        label = "拒绝",
                        primary = false,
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
        shape = RoundedCornerShape(18.dp),
        color = tokens.surface.copy(alpha = 0.96f),
        border = BorderStroke(0.8.dp, tokens.floatingOutline),
        shadowElevation = 6.dp,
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
    enabled: Boolean,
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
            overflow = TextOverflow.Ellipsis,
        )
    }
}
