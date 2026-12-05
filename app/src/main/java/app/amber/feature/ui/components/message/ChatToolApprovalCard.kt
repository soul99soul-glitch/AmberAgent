package app.amber.feature.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.theme.LocalThemeDesign
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert

/**
 * Compact Personal Agent / Duet style inline approval card shown while a tool call waits
 * for explicit confirmation.
 *
 * Visually aligned with [CrossDeviceCardView]'s `CardShell` & `CardPillButton`: never renders
 * raw engineering identifiers (`toolName`) or `工具 ·` prefixes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatToolApprovalCard(
    title: String,
    @Suppress("UNUSED_PARAMETER") toolName: String,
    @Suppress("UNUSED_PARAMETER") kindLabel: String,
    icon: ImageVector,
    statusLabel: String,
    detailsLabel: String,
    denyLabel: String,
    approveLabel: String,
    onDetails: () -> Unit,
    onDeny: () -> Unit,
    onApprove: () -> Unit,
    actionsEnabled: Boolean = true,
    approveEnabled: Boolean = actionsEnabled,
    /** 给普通人看的一句话摘要（如发给谁、发什么、多久有效）。 */
    summary: String? = null,
    /** 补充提示（如 Jev 复核暂停自动批准原因）。 */
    notice: String? = null,
    /** 置顶高风险警示横幅（如无障碍 L3 跨应用代操作），始终位于卡片顶部不被长详情挤出。 */
    riskBanner: String? = null,
    /** 高风险审批态：抬升卡片警示边框并克制批准按钮权重，降低误触风险。 */
    highRisk: Boolean = false,
    extraContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val scheme = MaterialTheme.colorScheme
    val components = LocalThemeDesign.current?.components
    val cardShape = RoundedCornerShape((components?.cardRadius?.toFloat()?.coerceAtMost(18f) ?: 16f).dp)
    val borderWidth = if (highRisk) 1.dp else (components?.borderWidth?.toFloat()?.coerceAtMost(1f) ?: 0.75f).dp
    val cardBorderColor = if (highRisk) scheme.error.copy(alpha = 0.45f) else tokens.line2
    val inlineStatusBadge = statusLabel.isNotBlank() && statusLabel.length <= 8
    val badgeBg = tokens.accent.copy(alpha = if (tokens.isDark) 0.20f else 0.11f)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = cardShape,
        color = tokens.surface,
        contentColor = tokens.ink,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = borderWidth.takeIf { it > 0.dp }?.let { BorderStroke(it, cardBorderColor) },
    ) {
        Column(
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!riskBanner.isNullOrBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = scheme.errorContainer,
                    contentColor = scheme.onErrorContainer,
                    border = BorderStroke(1.dp, scheme.error.copy(alpha = 0.35f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Lucide.ShieldAlert,
                            contentDescription = null,
                            tint = scheme.onErrorContainer,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(15.dp),
                        )
                        Text(
                            text = riskBanner,
                            style = type.secondary.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    modifier = Modifier.size(30.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = badgeBg,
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

                Text(
                    text = title,
                    style = type.body.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = tokens.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (inlineStatusBadge) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = badgeBg,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(tokens.accent),
                            )
                            Text(
                                text = statusLabel,
                                color = tokens.accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (!inlineStatusBadge && statusLabel.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(tokens.accent),
                    )
                    Text(
                        text = statusLabel,
                        style = type.secondary.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = tokens.accent,
                    )
                }
            }

            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = type.body.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = tokens.ink2,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (!notice.isNullOrBlank() && notice != summary) {
                Text(
                    text = notice,
                    style = type.secondary.copy(fontSize = 12.sp, lineHeight = 17.sp),
                    color = tokens.ink3,
                )
            }

            if (extraContent != null) {
                extraContent()
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button, onClick = onDetails)
                        .padding(end = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = detailsLabel,
                        style = type.secondary.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = tokens.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ApprovalCompactPillButton(
                        label = denyLabel,
                        primary = false,
                        highRisk = highRisk,
                        enabled = actionsEnabled,
                        onClick = onDeny,
                    )
                    if (approveEnabled) {
                        ApprovalCompactPillButton(
                            label = approveLabel,
                            primary = true,
                            highRisk = highRisk,
                            enabled = actionsEnabled && approveEnabled,
                            onClick = onApprove,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Compact Duet pill button (34dp visual height) wrapped in a 48dp accessible hit target so
 * approval cards stay airy and light without sacrificing tap reliability.
 */
@Composable
private fun ApprovalCompactPillButton(
    label: String,
    primary: Boolean,
    highRisk: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val scheme = MaterialTheme.colorScheme
    val primaryInk = if (tokens.accent.luminance() < 0.45f) Color.White else tokens.accentInk

    val containerColor = when {
        primary && highRisk -> scheme.errorContainer
        primary -> tokens.accent
        else -> tokens.surface2
    }
    val contentColor = when {
        primary && highRisk -> scheme.onErrorContainer
        primary -> primaryInk
        else -> tokens.ink
    }
    val border = when {
        primary && highRisk -> BorderStroke(1.dp, scheme.error.copy(alpha = 0.55f))
        primary -> null
        highRisk -> BorderStroke(1.dp, tokens.line2)
        else -> BorderStroke(0.75.dp, tokens.line2)
    }

    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = containerColor,
            contentColor = contentColor,
            border = border,
            modifier = Modifier.heightIn(min = 34.dp),
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = contentColor,
                    fontSize = 13.sp,
                    fontWeight = if (primary || highRisk) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
