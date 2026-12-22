package app.amber.feature.voice

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Phone
import java.util.Locale
import kotlinx.datetime.LocalDateTime

internal val LocalOpenVoiceCallDetail = compositionLocalOf<(UIMessageAnnotation.VoiceCallSummary) -> Unit> { {} }

internal val LocalActiveVoiceDigests = compositionLocalOf<Set<String>> { emptySet() }

internal val UIMessageAnnotation.VoiceCallSummary.hasTranscript: Boolean
    get() = turnCount > 0 || previewLines.isNotEmpty() || cascadedTranscript.isNotEmpty()

internal val LocalRetryVoiceDigest = compositionLocalOf<(UIMessageAnnotation.VoiceCallSummary) -> Unit> { {} }

internal val UIMessageAnnotation.VoiceCallSummary.status: String
    get() = digestStatus ?: if (keyPoints.isEmpty()) "idle" else "ready"

internal val UIMessageAnnotation.VoiceCallSummary.heading: String
    get() = if (status == "ready") title?.takeIf { it.isNotBlank() } ?: "通话纪要" else "语音通话"

private val UIMessageAnnotation.VoiceCallSummary.actions get() = actionItems ?: extractedTodos

internal fun UIMessageAnnotation.VoiceCallSummary.markdown() = buildString {
    appendLine("# $heading")
    overview?.takeIf { it.isNotBlank() }?.let { appendLine("\n$it") }
    if (keyPoints.isNotEmpty()) {
        appendLine("\n## 核心要点")
        keyPoints.forEach { appendLine("- $it") }
    }
    if (actions.isNotEmpty()) {
        appendLine("\n## 待办与后续")
        actions.forEach { appendLine("- $it") }
    }
}.trimEnd()

@Composable
private fun DigestControls(
    summary: UIMessageAnnotation.VoiceCallSummary,
    running: Boolean,
    hasTranscript: Boolean,
    detail: Boolean = false,
    onRetry: () -> Unit,
) {
    val context = LocalContext.current
    val ready = summary.status == "ready"
    if (!ready && !hasTranscript && !running) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (ready && detail) {
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText(summary.heading, summary.markdown()))
                Toast.makeText(context, "纪要已复制", Toast.LENGTH_SHORT).show()
            }) { Text("复制纪要") }
        }
        if (running) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            if (detail) {
                TextButton(enabled = false, onClick = onRetry) { Text("正在整理…") }
            } else {
                Text("正在整理纪要…", style = MaterialTheme.typography.bodySmall)
            }
        } else if (hasTranscript) {
            // A generating record without a live job was interrupted by process death.
            if (summary.status == "failed" || summary.status == "generating") {
                Text("纪要暂未生成", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onRetry) { Text(if (ready) "重新整理" else "整理纪要") }
        }
    }
}

@Composable
fun VoiceCallSummaryCard(
    summary: UIMessageAnnotation.VoiceCallSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val durationSeconds = summary.durationSeconds
    val turnCount = summary.turnCount
    val retry = LocalRetryVoiceDigest.current
    val running = summary.callId in LocalActiveVoiceDigests.current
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
                        text = summary.heading,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                    )
                    Text(
                        text = metaText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = tokens.ink3,
                    )
                }
                Icon(
                    imageVector = Lucide.ChevronRight,
                    contentDescription = "查看通话记录",
                    tint = tokens.ink3,
                    modifier = Modifier.size(16.dp),
                )
            }

            if (summary.status == "ready") {
                if (!summary.overview.isNullOrBlank()) {
                    Text(summary.overview.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = tokens.ink2)
                } else {
                    summary.keyPoints.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, color = tokens.ink2) }
                }
                if (summary.actions.isNotEmpty() || summary.extractedMemories.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (summary.actions.isNotEmpty()) VoiceDigestMetaBadge("待办 ${summary.actions.size}")
                        if (summary.extractedMemories.isNotEmpty()) VoiceDigestMetaBadge("记忆 +${summary.extractedMemories.size}")
                    }
                }
            } else {
                summary.previewLines.take(2).forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.ink2,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
            if (running || summary.status != "ready") {
                DigestControls(summary, running, summary.hasTranscript) { retry(summary) }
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
    activeDigests: Set<String>,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val running = summary.callId in activeDigests
    val hasTranscript = transcriptLines?.isNotEmpty() ?: summary.hasTranscript
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val resolvedAgentName = agentDisplayName.trim().ifEmpty { "Amber" }
    val metaText = buildString {
        transcriptLines?.firstOrNull()?.createdAt?.let { append("${it.date} ${formatTranscriptTime(it)} · ") }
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
                        text = summary.heading,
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

            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (summary.status == "ready" || hasTranscript || running) {
                    item {
                        Surface(shape = RoundedCornerShape(14.dp), color = tokens.surface) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (summary.status == "ready") {
                                    SelectionContainer {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            summary.overview?.takeIf { it.isNotBlank() }?.let {
                                                Text(it, style = MaterialTheme.typography.bodyMedium)
                                            }
                                            if (summary.keyPoints.isNotEmpty()) {
                                                Text("核心要点", style = MaterialTheme.typography.labelLarge, color = tokens.accent)
                                                summary.keyPoints.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
                                            }
                                            if (summary.actions.isNotEmpty()) {
                                                Text("待办与后续", style = MaterialTheme.typography.labelLarge, color = tokens.accent)
                                                summary.actions.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
                                            }
                                        }
                                    }
                                }
                                DigestControls(summary, running, hasTranscript, detail = true, onRetry = onRetry)
                            }
                        }
                    }
                }
                item { Text("通话原文", style = MaterialTheme.typography.labelLarge, color = tokens.ink2) }
                when {
                    transcriptLines == null -> item {
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        }
                    }
                    transcriptLines.isEmpty() -> item {
                        Text("本次通话暂无文字转写记录", color = tokens.ink3)
                    }
                    else -> {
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
                                    SelectionContainer {
                                        Text(
                                            text = line.text,
                                            style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                                            color = tokens.ink,
                                        )
                                    }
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

private fun formatTranscriptTime(dateTime: LocalDateTime): String =
    String.format(Locale.US, "%02d:%02d:%02d", dateTime.hour, dateTime.minute, dateTime.second)
