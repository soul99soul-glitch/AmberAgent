package app.amber.feature.tools

import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class VoiceScreenCommandTest {
    private val apps = listOf("calc" to "计算器", "wx" to "微信")
    private val target = VirtualTarget("run", "wx", 9, 2)
    private fun parse(text: String, installed: List<Pair<String, String>> = apps) =
        VoiceScreenCommand.parse(UIMessage.user(text), { installed }, listOf("calc", "wx")) { target }

    @Test fun exactCommandFromPersistedSpokenAnchor() {
        val spoken = UIMessage.user("打开微信").copy(
            annotations = listOf(app.amber.ai.ui.UIMessageAnnotation.VoiceCallTranscript("call")),
        )
        val cmd = VoiceScreenCommand.parse(spoken, { apps }, listOf("wx")) { null }
        assertEquals("screen_open_app", cmd?.tool)
        assertNull(cmd?.round(listOf(UIMessage.user("打开微信"))))
    }

    @Test fun exactSingleCommandOnly() {
        assertEquals("screen_open_app", parse("启动 计算器。")?.tool)
        assertEquals("screen_open_app", parse("打开微信")?.tool)
        assertEquals("screen_back", parse("返回")?.tool)
        assertNull(parse("回到桌面"))
        for (text in listOf("不要打开微信", "别打开微信", "先别", "打开微信吗", "打开微信？",
            "在 Mac 上打开微信", "云端打开微信", "在iPhone上打开微信", "打开微信发消息",
            "打开微信转账", "打开支付宝", "打开微信删除", "打开微信再返回")) {
            assertNull(text, parse(text, apps + ("wx" to text.removePrefix("打开"))))
        }
        assertNull(parse("打开微信", apps + ("other" to "微信")))
        assertNull(parse("打开未知"))
        assertNull(parse("打开浏览器", listOf("browser" to "浏览器")))
        assertNull(VoiceScreenCommand.parse(UIMessage.user("返回"), { apps }, listOf("wx")) { null })
    }

    @Test fun requireSingleMatchingSettledReceipt() {
        val user = UIMessage.user("打开微信")
        val cmd = VoiceScreenCommand.parse(user, { apps }, listOf("wx")) { null }!!
        val proposal = cmd.round(listOf(user))!!
        val call = proposal.getTools().single()
        assertTrue(call.input.contains("virtual"))
        fun result(json: String, state: ToolApprovalState = ToolApprovalState.Auto) =
            proposal.copy(parts = listOf(call.copy(output = listOf(UIMessagePart.Text(json)), approvalState = state)))
        val opened = """{"status":"opened","display_mode":"virtual","display_id":7,"package_name":"wx"}"""
        val success = result(opened)
        val receipt = cmd.round(listOf(user, success))!!
        assertEquals("已在虚拟屏打开微信。", receipt.toText())
        assertNull(cmd.round(listOf(user, success, receipt)))
        assertNull(cmd.round(listOf(user, success, success)))
        assertNull(cmd.round(listOf(user, success, UIMessage.user("先别"))))
        assertNull(cmd.round(listOf(user, proposal)))
        assertNull(cmd.round(listOf(user, result(opened, ToolApprovalState.Pending))))
        assertNull(cmd.round(listOf(user, result(opened, ToolApprovalState.Denied()))))
        for (bad in listOf("{}", "error", """{"success":true}""", opened.replace("wx","calc"),
            opened.replace("opened","failed"), opened.replace("7","0"), opened.replace("virtual","physical"))) {
            assertNull(cmd.round(listOf(user, result(bad))))
        }
    }

    @Test fun backRequiresEvidenceFromBoundDisplay() {
        val user = UIMessage.user("返回")
        val cmd = VoiceScreenCommand.parse(user, { apps }, listOf("wx")) { target }!!
        val proposal = cmd.round(listOf(user))!!
        fun receipt(data: String) = cmd.round(listOf(user, proposal.copy(parts = listOf(
            proposal.getTools().single().copy(output = listOf(UIMessagePart.Text(data))),
        ))))
        val changed = """{"success":true,"display_id":9,"generation":2,"page_changed":true}"""
        assertNotNull(receipt(changed))
        assertNotNull(receipt(changed.replace("page_changed","atRoot")))
        assertNull(receipt(changed.replace("9","8")))
        assertNull(receipt(changed.replace("2","3")))
        assertNull(receipt("""{"success":true}"""))
    }
}
