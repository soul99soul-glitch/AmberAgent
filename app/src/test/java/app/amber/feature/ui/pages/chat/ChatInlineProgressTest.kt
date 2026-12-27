package app.amber.feature.ui.pages.chat

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.SyncedMessageOrigin
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.VIRTUAL_SCREEN_EXECUTOR
import app.amber.core.service.mergingImmediateAck
import app.amber.core.settings.ReplyDeliveryMode
import app.amber.feature.macgateway.CloudDialogueSubmission
import app.amber.feature.macgateway.CloudDialogueUiState
import app.amber.feature.macgateway.CloudInputDisposition
import app.amber.feature.macgateway.CloudSubmissionKind
import app.amber.feature.macgateway.CloudTaskSession
import app.amber.feature.ui.components.message.committedSegmentedReplyPrefix
import app.amber.feature.ui.components.message.splitConversationalAssistantBubbles
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatInlineProgressTest {
    private fun assistant(vararg parts: UIMessagePart) =
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun ackAndTwoBufferedBubblesKeepOneStatusWithoutChangingCommittedProse() {
        val ack = "我来看看。"
        val second = "第二段完整回复。"
        for (body in listOf("第二", second, "$second\n<amber-split/>\n第三段还没写完")) {
            val message = mergingImmediateAck(ack, assistant(UIMessagePart.Text(body)))
            val raw = (message.parts.single() as UIMessagePart.Text).text
            val visible = committedSegmentedReplyPrefix(raw, isStreaming = true)
            assertEquals(
                if ("第三" in body) listOf(ack, second) else listOf(ack),
                splitConversationalAssistantBubbles(visible),
            )
            val header = hasRenderedAssistantMessageHeader(
                message, hasResolvedModel = true, showModelName = true, loading = true,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            )
            assertNull(resolveWaitingIndicatorAgentName(true, header, "琥珀"))
            val status = resolveInlineProgress(true, null, null, null, message.inlineAssistantProgress())
            assertEquals(InlineProgress(writing = true), status)
            assertTrue(resolveTimelineTailIndicatorLoading(true, true, false, 1, status != null))
            assertEquals(raw, committedSegmentedReplyPrefix(raw, isStreaming = false))
        }
    }

    @Test
    fun longWritingPacesUpdatesAndYieldsToActualToolThenStops() = runTest {
        val input = MutableStateFlow<InlineProgress?>(InlineProgress("在想呢"))
        val displayed = mutableListOf<String?>()
        backgroundScope.launch {
            input.collectPacedInlineProgress(
                fallback = { "准备回复" },
                writingLines = { arrayOf("还在写呢", "再理一理细节") },
                clockMs = { testScheduler.currentTime },
                minIntervalMs = InlineStatusMinUpdateIntervalMs,
            ) { displayed += it }
        }
        runCurrent()
        val first = UIMessagePart.Text("第一段\n<amber-split/>\n后续草稿")
        input.value = assistant(first).inlineAssistantProgress()
        advanceTimeBy(2_999)
        assertEquals("在想呢", displayed.last())
        advanceTimeBy(1)
        runCurrent()
        assertEquals("还在写呢", displayed.last())
        repeat(9) {
            input.value = assistant(first.copy(text = first.text + it)).inlineAssistantProgress()
            advanceTimeBy(1_000)
        }
        runCurrent()
        assertEquals("再理一理细节", displayed.last())
        val tool = UIMessagePart.Tool(
            toolCallId = "call", toolName = "device_call", approvalState = ToolApprovalState.Auto,
            input = """{"platform":"mac","tool":"file_read"}""",
        )
        input.value = assistant(first, tool).inlineAssistantProgress()
        runCurrent()
        assertEquals("在 Mac 上查看文件…", displayed.last())
        input.value = assistant(first).inlineAssistantProgress()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("还在写呢", displayed.last())
        input.value = assistant(first, UIMessagePart.Reasoning("隐私思考", finishedAt = null)).inlineAssistantProgress()
        runCurrent()
        assertEquals("正在思考…", displayed.last())
        input.value = assistant(first).inlineAssistantProgress()
        runCurrent()
        input.value = null
        runCurrent()
        val countAtEnd = displayed.size
        advanceTimeBy(30_000)
        assertEquals(countAtEnd, displayed.size)
        input.value = InlineProgress("下一轮")
        runCurrent()
        assertEquals("下一轮", displayed.last())
    }

    @Test
    fun cloudAckBeforeTaskAndBlankProgressStayActiveOnlyUntilSettlement() {
        val pending = CloudDialogueSubmission(
            requestId = "r", eventId = "input", conversationId = "c", kind = CloudSubmissionKind.MESSAGE, text = "用户消息",
        )
        val awaiting = CloudDialogueUiState(submissions = listOf(pending))
        assertTrue(awaiting.inlineTaskProgress("c", true, true)!!.writing)
        assertNull(awaiting.inlineTaskProgress("other", true, true))
        assertNull(awaiting.inlineTaskProgress("c", true, false))
        assertNull(awaiting.copy(submissions = listOf(pending.copy(error = "failed"))).inlineTaskProgress("c", true, true))
        val task = CloudTaskSession("task", "topic", "c", "title", progressText = " ")
        val running = awaiting.copy(
            submissions = listOf(pending.copy(state = CloudInputDisposition.CONSUMED)),
            tasks = listOf(task),
        )
        assertTrue(running.inlineTaskProgress("c", true, true)!!.writing)
        assertNull(running.inlineTaskProgress("c", true, false))
        val tool = running.copy(tasks = listOf(task.copy(progressText = "执行工具：web_search")))
        assertEquals("正在帮你查资料", tool.inlineTaskProgress("c", true, true)?.text)
        val older = task.copy(workItemId = "older", progressText = "旧状态")
        val latest = tool.copy(tasks = tool.tasks + older)
        assertEquals("正在帮你查资料", latest.inlineTaskProgress("c", true, true)?.text)
        val raw = task.copy(progressText = """{"tool":"file_read"}""")
        assertNull(running.copy(tasks = listOf(raw)).inlineTaskProgress("c", true, true)?.text)
        for (outcome in listOf("completed", "cancelled", "failed")) {
            val end = running.copy(tasks = listOf(task.copy(active = false, outcome = outcome)))
            assertNull(end.inlineTaskProgress("c", true, true))
            assertFalse(resolveTimelineTailIndicatorLoading(false, false, false, 1, false))
        }
        val screen = running.copy(tasks = listOf(task.copy(executorKind = VIRTUAL_SCREEN_EXECUTOR)))
        assertNull(screen.inlineTaskProgress("c", false, true))
    }

    @Test
    fun syncedBubbleOwnsItsHeaderButCannotStartLocalWriting() {
        val synced = assistant(UIMessagePart.Text("已收到")).copy(
            syncOrigin = SyncedMessageOrigin("device", "Mac", "client"),
        )
        assertTrue(hasRenderedAssistantMessageHeader(synced, hasResolvedModel = false, showModelName = true))
        assertNull(synced.inlineAssistantProgress())
    }

    @Test
    fun localTaskWritingAndEngineStatusNeverResurrectAfterTeardown() {
        val task = CloudTaskSession("t", "topic", "c", "title", progressText = "正在整理回复")
        val local = CloudDialogueUiState(tasks = listOf(task))
        assertTrue(local.inlineTaskProgress("c", false, true)!!.writing)
        assertEquals("正在整理回复", local.inlineTaskProgress("c", false, false)?.text)
        val writing = InlineProgress(writing = true)
        assertEquals("正在重试", resolveInlineProgress(true, "正在重试", null, "旧短语", writing)?.text)
        assertEquals(writing, resolveInlineProgress(true, null, null, "旧短语", writing))
        assertNull(resolveInlineProgress(false, "旧引擎状态", null, "旧短语", writing))
    }
}
