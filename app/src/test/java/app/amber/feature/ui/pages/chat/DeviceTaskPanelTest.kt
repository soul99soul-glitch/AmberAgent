package app.amber.feature.ui.pages.chat

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.drawToBitmap
import app.amber.feature.macgateway.ApprovalResolveResponse
import app.amber.feature.macgateway.CrossDeviceApprovalEntry
import app.amber.feature.macgateway.CrossDeviceTaskSnapshot
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.OrchestrationStepItem
import app.amber.feature.macgateway.PendingApprovalItem
import app.amber.feature.macgateway.mergeTask
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xxhdpi")
class DeviceTaskPanelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun opensSwitchesAndApprovesWithoutDismissingThePanel() {
        val now = System.currentTimeMillis()
        val first = CrossDeviceTaskSnapshot(
            callId = "call", targetDeviceId = "mac", conversationId = "chat",
            startedAtMs = now - 192_000, phase = "running", statusLine = "Mac 正在整理目录", revision = 1,
            steps = listOf(
                OrchestrationStepItem("check", "检查目录中的文件", status = "done"),
                OrchestrationStepItem("clean", "删除重复文件", status = "running"),
                OrchestrationStepItem("report", "汇总整理结果"),
            ),
        )
        val second = first.copy(callId = "other", statusLine = "正在核对账单", steps = emptyList())
            .mergeTask(null, "phone", now)!!
        val detail = "rm -- ./重复文件.txt"
        val entry = CrossDeviceApprovalEntry(GatewayEndpointRole.CLOUD, "Cloud",
            PendingApprovalItem("approval", callId = "call", sourceDeviceId = "mac",
                sourcePlatform = "macOS", toolName = "terminal_exec", detail = detail), 1)
        var current by mutableStateOf(first.mergeTask(null, "phone", now)!!)
        var submitted: String? = null
        compose.setContent {
            var open by remember { mutableStateOf(false) }
            var selected by remember { mutableStateOf("call") }
            val task = if (selected == "call") current else second
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.End) {
                DeviceTaskTimerButton(task, Color.DarkGray, true, { open = !open }, {})
                ChatTopPanel(open, { open = false }, 0.92f) {
                    DeviceTaskPanel(task, listOf(current, second), task.approval(listOf(entry)),
                        onResolve = { approval, decision ->
                            submitted = "${approval.item.id}:$decision"
                            current = current.decided("approved")
                            ApprovalResolveResponse(true, approval.item.id, "approved")
                        },
                        onSelect = { selected = it }, onClose = { open = false })
                }
            }
        }
        compose.onNodeWithTag("personal-agent-dynamic-slot").performClick()
        compose.onNodeWithText("Mac 正在整理目录").assertIsDisplayed()
        compose.onNodeWithText("1/2 ›").performClick()
        compose.onNodeWithText("正在核对账单").assertIsDisplayed()
        compose.onNodeWithText("2/2 ›").performClick()
        compose.runOnIdle {
            current = first.copy(revision = 2, phase = "waiting_approval", approvalId = "approval",
                statusLine = "Mac 正等你确认删除重复文件",
                steps = first.steps!!.map { if (it.stepId == "clean") it.copy(status = "waiting_approval") else it },
            ).mergeTask(current, "phone", now)!!
        }
        compose.onNodeWithText("2、").assertIsDisplayed()
        compose.onNodeWithText("待确认").assertIsDisplayed()
        compose.onNodeWithText("macOS · mac").assertIsDisplayed()
        compose.onNodeWithText("L3 · terminal_exec").assertIsDisplayed()
        compose.onNodeWithText("高风险，需在原设备批准或在此验证身份").assertIsDisplayed()
        compose.onNodeWithText(detail).assertIsDisplayed()
        compose.onNodeWithText("拒绝").assertIsDisplayed()
        System.getenv("AMBER_TASK_PANEL_SCREENSHOT")?.let { path ->
            compose.runOnIdle {
                File(path).outputStream().use {
                    compose.activity.window.decorView.drawToBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
        }
        compose.onNodeWithText("验证并批准").performClick()
        compose.onNodeWithText("已批准，等待 Mac 继续").assertIsDisplayed()
        compose.onNodeWithText(detail).assertDoesNotExist()
        assertEquals("approval:approve", submitted)
        compose.runOnIdle { current = first.copy(revision = 3).mergeTask(current, "phone", now)!! }
        compose.onNodeWithText("Mac 正在继续处理").assertIsDisplayed()
        compose.onNodeWithText("拒绝").assertDoesNotExist()
    }
}
