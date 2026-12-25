package app.amber.feature.ui.pages.proactive

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import app.amber.ai.ui.UIMessage
import app.amber.feature.macgateway.CloudStoryline
import app.amber.feature.macgateway.StorylineRequest
import com.composables.icons.lucide.Ellipsis
import com.composables.icons.lucide.Lucide
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun StorylineMenu(line: CloudStoryline, busy: Boolean, stop: (CloudStoryline, Boolean) -> Unit) {
    var expanded by remember(line.id) { mutableStateOf(false) }
    Box {
        IconButton(enabled = !busy, onClick = { expanded = true }) { Icon(Lucide.Ellipsis, "管理跟进") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("停止跟进") }, onClick = { expanded = false; stop(line, false) })
            DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                onClick = { expanded = false; stop(line, true) })
        }
    }
}

@Composable
internal fun FollowPublicTopicDialog(
    anchor: UIMessage, conversation: Uuid, device: String,
    submit: suspend (StorylineRequest) -> Unit, onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var subject by remember(anchor.id) { mutableStateOf("") }
    var angle by remember(anchor.id) { mutableStateOf("") }
    var fact by remember(anchor.id) { mutableStateOf("") }
    var error by remember(anchor.id) { mutableStateOf<String?>(null) }
    var busy by remember(anchor.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("跟进公开消息") },
        text = {
            Column {
                Text("只发送你填写的公开信息。再次提交这条消息可更新跟进。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(subject, { subject = it; error = null }, enabled = !busy, label = { Text("公开主题") }, singleLine = true)
                OutlinedTextField(angle, { angle = it; error = null }, enabled = !busy, label = { Text("想跟进的角度") }, singleLine = true)
                OutlinedTextField(fact, { fact = it; error = null }, enabled = !busy, label = { Text("已知进展（可选）") }, singleLine = true)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = !busy && subject.isNotBlank() && angle.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    try {
                        submit(StorylineRequest.explicit(subject, angle, fact, device, conversation, anchor))
                        onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IllegalArgumentException) {
                        error = "请用简短的公开关键词，别填聊天原话、隐私或凭据。"
                    } catch (_: Exception) {
                        error = "未能确认跟进，请在云端主动关注中核对。"
                    } finally {
                        busy = false
                    }
                }
            }) { Text("交给云端") }
        },
    )
}
