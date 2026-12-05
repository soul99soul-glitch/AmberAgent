package app.amber.feature.ui.pages.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.Eye
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.X

/**
 * Lightweight preview panel opened when tapping the L2 Cross-device Continuity 40dp button.
 * Provides 1-tap "一键接续" / "看屏" without hijacking the conversation timeline.
 */
@Composable
internal fun ColumnScope.ContinuityPreviewPanelContent(
    candidate: ContinuityCandidate,
    busy: Boolean,
    canPeekScreen: Boolean,
    onContinue: () -> Unit,
    onPeekScreen: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val actionLabel = when (candidate) {
        is ContinuityCandidate.Relay -> if (candidate.item.kind == app.amber.feature.macgateway.RelayContract.KIND_CLIPBOARD) {
            "填入文本"
        } else {
            "打开文件"
        }
        else -> "一键接续"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("chat-continuity-preview-panel"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Lucide.ArrowRightLeft,
            contentDescription = null,
            tint = tokens.accent,
            modifier = Modifier.size(17.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "来自 ${candidate.sourceLabel}",
                style = type.meta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = tokens.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = candidate.title,
                style = type.screenTitle.copy(fontSize = 15.5.sp, lineHeight = 21.sp),
                color = tokens.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.X,
                contentDescription = "关闭",
                tint = tokens.ink3,
                modifier = Modifier.size(16.dp),
            )
        }
    }

    if (candidate.summary.isNotBlank()) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = candidate.summary,
            style = type.body.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
            color = tokens.ink2,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }

    if (candidate.remoteRunning) {
        Spacer(Modifier.height(6.dp))
        Text(
            text = "${candidate.sourceLabel} 正在执行任务",
            style = type.meta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
            color = tokens.accent,
        )
    }

    Spacer(Modifier.height(14.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DynamicPanelPillButton(
            label = actionLabel,
            primary = true,
            enabled = !busy,
            onClick = onContinue,
        )
        if (canPeekScreen && onPeekScreen != null && candidate.sourceDeviceId.isNotBlank()) {
            DynamicPanelPillButton(
                label = "看屏",
                primary = false,
                enabled = !busy,
                leadingIcon = Lucide.Eye,
                onClick = onPeekScreen,
            )
        }
    }
}

/**
 * Lightweight floating card for L2 Amber Whisper (proactive.whisper / wakeup / >20s voice call summary),
 * keeping the main conversation stream uninterrupted.
 */
@Composable
internal fun ColumnScope.WhisperFloatingPanelContent(
    whisper: WhisperCandidate,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("chat-whisper-floating-panel"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Lucide.Sparkles,
            contentDescription = null,
            tint = tokens.accent,
            modifier = Modifier.size(17.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = whisper.sourceLabel,
                style = type.meta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = tokens.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = whisper.title,
                style = type.screenTitle.copy(fontSize = 15.5.sp, lineHeight = 21.sp),
                color = tokens.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.X,
                contentDescription = "关闭",
                tint = tokens.ink3,
                modifier = Modifier.size(16.dp),
            )
        }
    }

    Spacer(Modifier.height(8.dp))
    Text(
        text = whisper.body,
        style = type.body.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
        color = tokens.ink2,
        maxLines = 5,
        overflow = TextOverflow.Ellipsis,
    )

    Spacer(Modifier.height(14.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DynamicPanelPillButton(
            label = whisper.actionLabel,
            primary = true,
            enabled = true,
            onClick = onAction,
        )
        DynamicPanelPillButton(
            label = "收起",
            primary = false,
            enabled = true,
            onClick = onDismiss,
        )
    }
}

@Composable
private fun DynamicPanelPillButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val primaryInk = if (tokens.accent.luminance() < 0.45f) Color.White else tokens.accentInk
    val bgColor = if (primary) tokens.accent else tokens.surface2
    val fgColor = if (primary) primaryInk else tokens.ink
    val border = if (primary) null else BorderStroke(0.5.dp, tokens.line2)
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
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = fgColor,
                    modifier = Modifier.size(14.dp),
                )
            }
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
