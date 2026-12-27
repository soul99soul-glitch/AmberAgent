package app.amber.feature.ui.pages.chat

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.feature.macgateway.CrossDeviceApprovalEntry
import app.amber.feature.macgateway.CrossDeviceTask
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.ApprovalResolveResponse
import app.amber.feature.ui.components.ds.AmberGlassRole
import app.amber.feature.ui.components.ds.amberGlass
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.pages.personalagent.TopBarCircleButtonSize
import app.amber.feature.ui.pages.setting.toApprovalFeedback
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

@Composable
internal fun DeviceTaskTimerButton(
    task: CrossDeviceTask,
    tint: Color,
    interactive: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    // Keep the 1 Hz invalidation local to the visible pill, independent of the chat timeline.
    val ticking = task.snapshot.startedAtMs != null && task.snapshot.phase != "queued" && !task.snapshot.terminal
    val clock = remember(ticking) {
        flow {
            do {
                emit(System.currentTimeMillis())
                if (ticking) delay(1_000)
            } while (ticking)
        }
    }
    val now by clock.collectAsStateWithLifecycle(initialValue = System.currentTimeMillis())
    val label = task.elapsedLabel(now)
    Box(
        modifier = Modifier
            .height(TopBarCircleButtonSize)
            .testTag("personal-agent-dynamic-slot")
            .amberGlass(CircleShape, AmberGlassRole.Control, highlighted = task.waiting)
            .combinedClickable(enabled = interactive, role = Role.Button, onClick = onClick, onLongClick = onLongClick)
            .semantics { contentDescription = task.line }
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = tint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
    }
}

@Composable
internal fun DeviceTaskPanel(
    task: CrossDeviceTask,
    tasks: List<CrossDeviceTask>,
    approval: CrossDeviceApprovalEntry?,
    onResolve: suspend (CrossDeviceApprovalEntry, String) -> ApprovalResolveResponse,
    onSelect: (String) -> Unit,
    onClose: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var feedback by remember(task.id, approval?.key) { mutableStateOf<String?>(null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(task.line, Modifier.weight(1f), color = tokens.ink, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (tasks.size > 1) {
            val index = tasks.indexOfFirst { it.id == task.id }
            TextButton(
                onClick = { onSelect(tasks[(index + 1) % tasks.size].id) },
                modifier = Modifier.size(46.dp, 40.dp).semantics { contentDescription = "切换到下一个任务" },
                contentPadding = PaddingValues(0.dp),
            ) {
                Text("${index + 1}/${tasks.size} ›",
                    color = if (tasks.any { it.waiting && it.id != task.id }) workspace.amber else tokens.accent)
            }
        }
        IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
            Icon(Lucide.X, contentDescription = "收起任务", tint = tokens.ink3, modifier = Modifier.size(17.dp))
        }
    }
    task.snapshot.steps.orEmpty().forEachIndexed { index, step ->
        val (color, state) = when (step.status) {
            CrossDeviceUnifiedContract.ORCH_STEP_DONE -> workspace.green to "完成"
            CrossDeviceUnifiedContract.ORCH_STEP_RUNNING -> tokens.accent to "执行中"
            CrossDeviceUnifiedContract.ORCH_STEP_WAITING_APPROVAL -> workspace.amber to when (task.decision) {
                "approved" -> "已批准"
                "denied" -> "已拒绝"
                null -> "待确认"
                else -> "已结束"
            }
            CrossDeviceUnifiedContract.ORCH_STEP_FAILED -> workspace.red to "失败"
            CrossDeviceUnifiedContract.ORCH_STEP_SKIPPED -> tokens.ink3 to "已跳过"
            else -> tokens.ink3 to "待办"
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("${index + 1}、", color = tokens.ink3, fontSize = 13.sp)
            Text(step.title, Modifier.weight(1f), color = tokens.ink, fontSize = 13.sp)
            Text(state, color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
    if (approval == null) return
    fun resolve(decision: String) {
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                val result = onResolve(approval, decision)
                if (!result.resolved || result.isAwaitingOrSuspended) feedback = result.toApprovalFeedback().message
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                feedback = error.toApprovalFeedback().message
            } finally {
                busy = false
            }
        }
    }
    val item = approval.item
    Text(approval.sourceSummary, color = tokens.ink2, fontSize = 12.sp)
    Text(approval.riskAndTool, color = tokens.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    if (item.detail.isNotBlank()) Text(item.detail, color = tokens.ink, fontSize = 13.sp)
    if (item.requiresBiometricApproval) {
        val warning = if (item.mustApproveLocally) "高风险，需在原设备批准或在此验证身份" else "高风险，批准前需验证身份"
        Text(warning, color = workspace.red, fontSize = 12.sp)
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
        TextButton(enabled = !busy, onClick = { resolve(CrossDeviceWave2Contract.DECISION_DENY) }) {
            Text("拒绝", color = workspace.red)
        }
        Button(
            enabled = !busy,
            colors = ButtonDefaults.buttonColors(containerColor = tokens.accent, contentColor = tokens.accentInk),
            onClick = { resolve(CrossDeviceWave2Contract.DECISION_APPROVE) },
        ) {
            Text(if (approval.item.requiresBiometricApproval) "验证并批准" else "批准")
        }
    }
    feedback?.let { Text(it, color = tokens.ink2, fontSize = 12.sp) }
}
