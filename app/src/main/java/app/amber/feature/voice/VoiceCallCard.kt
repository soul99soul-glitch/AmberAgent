package app.amber.feature.voice

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Phone
import kotlinx.datetime.LocalDateTime
import java.util.Locale

internal val LocalOpenVoiceCallDetail = compositionLocalOf<(UIMessageAnnotation.VoiceCallSummary) -> Unit> { {} }

/**
 * Upgraded timeline call summary card shown once a voice call ends.
 * Displays call duration, turn count, and up to 2 truncated lines of original spoken transcript.
 * Tapping opens [VoiceCallTranscriptSheet] with the complete chronological dialogue.
 */
@Composable
fun VoiceCallSummaryCard(
    summary: UIMessageAnnotation.VoiceCallSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val durationSeconds = summary.durationSeconds
    val turnCount = summary.turnCount
    val keyPoints = summary.keyPoints.take(MAX_VOICE_CALL_DIGEST_KEY_POINTS)
    val previewLines = summary.previewLines.take(2)
    val hasDigest = keyPoints.isNotEmpty() || summary.extractedTodos.isNotEmpty() || summary.extractedMemories.isNotEmpty()
    var digestExpanded by remember(summary.callId) { mutableStateOf(false) }
    val metaText = buildString {
        append(VoiceCallSummaryFormatter.formatDuration(durationSeconds))
        if (turnCount > 0) {
            append(" · ")
            append("$turnCount 轮")
        }
    }

    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick),
        shape = shape,
        color = tokens.surface,
        contentColor = tokens.ink,
        border = BorderStroke(0.5.dp, tokens.floatingOutline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(tokens.accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Lucide.Phone,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = if (hasDigest) "语音通话纪要" else "语音通话",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = metaText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = tokens.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (keyPoints.size > 2) {
                    Surface(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(role = Role.Button) { digestExpanded = !digestExpanded },
                        shape = CircleShape,
                        color = tokens.accent.copy(alpha = 0.10f),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = if (digestExpanded) "收起" else "展开",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = tokens.accent,
                            )
                            Icon(
                                imageVector = if (digestExpanded) Lucide.ChevronUp else Lucide.ChevronDown,
                                contentDescription = if (digestExpanded) "收起纪要" else "展开纪要",
                                tint = tokens.accent,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }
                Icon(
                    imageVector = Lucide.ChevronRight,
                    contentDescription = "查看通话记录",
                    tint = tokens.ink3,
                    modifier = Modifier.size(16.dp),
                )
            }

            if (hasDigest) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = tokens.floatingOutline.copy(alpha = 0.65f),
                )
                val visiblePoints = if (digestExpanded) keyPoints else keyPoints.take(2)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    visiblePoints.forEach { point ->
                        Text(
                            text = "• $point",
                            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                            color = tokens.ink2,
                            maxLines = if (digestExpanded) 2 else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (summary.extractedTodos.isNotEmpty() || summary.extractedMemories.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (summary.extractedTodos.isNotEmpty()) {
                            VoiceDigestMetaBadge(text = "待办 +${summary.extractedTodos.size}")
                        }
                        if (summary.extractedMemories.isNotEmpty()) {
                            VoiceDigestMetaBadge(text = "记忆 +${summary.extractedMemories.size}")
                        }
                    }
                }
            } else if (previewLines.isNotEmpty()) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = tokens.floatingOutline.copy(alpha = 0.65f),
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    previewLines.forEach { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                            color = tokens.ink2,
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
private fun VoiceDigestMetaBadge(text: String) {
    val tokens = LocalAmberTokens.current
    Surface(
        shape = CircleShape,
        color = tokens.accent.copy(alpha = 0.10f),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
            color = tokens.accent,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

/**
 * Bottom modal sheet displaying every original utterance of a voice call in chronological order.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceCallTranscriptSheet(
    summary: UIMessageAnnotation.VoiceCallSummary,
    transcriptLines: List<VoiceCallTranscriptLine>?,
    agentDisplayName: String,
    onDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val resolvedAgentName = agentDisplayName.trim().ifEmpty { "Amber" }
    val metaText = buildString {
        append("时长 ")
        append(VoiceCallSummaryFormatter.formatDuration(summary.durationSeconds))
        if (summary.turnCount > 0) {
            append(" · ")
            append("${summary.turnCount} 轮对话")
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.raised,
        contentColor = tokens.ink,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(tokens.accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Lucide.Phone,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "语音通话记录",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                    )
                    Text(
                        text = metaText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = tokens.ink3,
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = tokens.floatingOutline.copy(alpha = 0.7f),
            )

            if (summary.keyPoints.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = tokens.surface,
                    border = BorderStroke(0.5.dp, tokens.floatingOutline.copy(alpha = 0.7f)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = "通话要点",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = tokens.accent,
                        )
                        summary.keyPoints.take(MAX_VOICE_CALL_DIGEST_KEY_POINTS).forEach { point ->
                            Text(
                                text = "• $point",
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                                color = tokens.ink2,
                            )
                        }
                        if (summary.extractedTodos.isNotEmpty()) {
                            Text(
                                text = "已记入待办：${summary.extractedTodos.joinToString("；")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.ink3,
                            )
                        }
                        if (summary.extractedMemories.isNotEmpty()) {
                            Text(
                                text = "已沉淀记忆：${summary.extractedMemories.joinToString("；")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.ink3,
                            )
                        }
                    }
                }
            }

            when {
                transcriptLines == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            color = tokens.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                transcriptLines.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "本次通话暂无文字转写记录",
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.ink3,
                        )
                    }
                }
                else -> {
                    SelectionContainer {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 480.dp),
                            contentPadding = PaddingValues(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(
                                items = transcriptLines,
                                key = { _, item -> item.messageId.toString() },
                            ) { index, line ->
                                val isUser = line.role == MessageRole.USER
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (isUser) {
                                        tokens.accent.copy(alpha = 0.08f)
                                    } else {
                                        tokens.surface
                                    },
                                    border = BorderStroke(
                                        0.5.dp,
                                        if (isUser) {
                                            tokens.accent.copy(alpha = 0.22f)
                                        } else {
                                            tokens.floatingOutline.copy(alpha = 0.7f)
                                        },
                                    ),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = if (isUser) "我" else resolvedAgentName,
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = if (isUser) tokens.accent else tokens.ink2,
                                            )
                                            Text(
                                                text = formatTranscriptTime(line.createdAt),
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                color = tokens.ink3,
                                            )
                                        }
                                        Text(
                                            text = line.text,
                                            style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                                            color = tokens.ink,
                                        )
                                    }
                                }
                                if (index == transcriptLines.lastIndex) {
                                    Spacer(Modifier.size(4.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatTranscriptTime(dateTime: LocalDateTime): String =
    String.format(Locale.US, "%02d:%02d:%02d", dateTime.hour, dateTime.minute, dateTime.second)
