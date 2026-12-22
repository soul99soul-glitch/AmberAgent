package app.amber.core.service

import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.BuiltInTools
import app.amber.ai.provider.Model
import app.amber.ai.ui.MessageChunk
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageChoice
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.prompts.SoulPromptV2Catalog
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmediateAckBypassTest {

    @Test
    fun `discard truncated ack even if the terminal chunk follows a newline`() = runBlocking {
        val model = Model(modelId = "mini", displayName = "Mini")
        fun chunk(text: String?, reason: String? = null) = MessageChunk(
            "ack", model.modelId, listOf(UIMessageChoice(0, text?.let { UIMessage.assistant(it) }, null, reason))
        )
        val partial = "成，俺这就去跟太"
        assertEquals(partial, cleanImmediateAck(partial))
        for (reason in listOf("length", " MAX_TOKENS ", "max_output_tokens")) {
            assertNull(collectImmediateAckFromStream(flowOf(chunk(partial, reason)), model))
            assertNull(collectImmediateAckFromStream(flowOf(chunk("$partial\n"), chunk(null, reason)), model))
        }
        val complete = "我先去问问"
        assertEquals(complete, collectImmediateAckFromStream(flowOf(chunk("$complete\n"), chunk(null, "stop")), model))
        assertEquals(complete, collectImmediateAckFromStream(flowOf(chunk(complete)), model))
    }

    @Test
    fun `immediateAckParams uses 64 tokens, zero tools, and OFF or LOW reasoning`() {
        val model = Model(
            modelId = "gpt-5-mini",
            displayName = "Mini",
            tools = setOf(BuiltInTools.Search),
        )
        val offParams = buildImmediateAckGenerationParams(model = model, conversationId = Uuid.random())
        assertEquals(64, offParams.maxTokens)
        assertEquals(2_000L, IMMEDIATE_ACK_TIMEOUT_MS)
        assertTrue(offParams.tools.isEmpty())
        assertTrue(offParams.model.tools.isEmpty())
        assertEquals(ReasoningLevel.OFF, offParams.reasoningLevel)

        val lowParams = buildImmediateAckGenerationParams(
            model = model,
            conversationId = Uuid.random(),
            reasoningLevel = ReasoningLevel.LOW,
        )
        assertEquals(ReasoningLevel.LOW, lowParams.reasoningLevel)
    }

    @Test
    fun `cleanImmediateAck allows natural intent and deterministically rejects tools, completion wording, and numbers`() {
        assertEquals("我先看看软路由现在的配置", cleanImmediateAck("我先看看软路由现在的配置"))
        assertEquals("这个得掰开讲，我先把两边成本算清楚", cleanImmediateAck("「这个得掰开讲，我先把两边成本算清楚」"))
        assertEquals("收到，改成只看不改", cleanImmediateAck("应承：收到，改成只看不改"))
        assertEquals("Let me check your router config first.", cleanImmediateAck("Let me check your router config first."))
        assertEquals("我先查一下今天的安排", cleanImmediateAck("<think>组织一下口吻</think>\n我先查一下今天的安排"))

        val rejected = listOf(
            null,
            "",
            "   ",
            "无",
            "null",
            "skip",
            "空字符串",
            "空字符串。",
            "「空字符串」",
            "empty string",
            "SKIP",
            "SKIP.",
            "无需回复",
            "No Ack！",
            "跳过；",
            "我用 health_summary_read 查一下",
            "已完成修改，稍后给你看",
            "帮你改好了",
            "我已经帮你发过去了",
            "I've updated your calendar.",
            "All set, moving on.",
            "今天步数是 9420 步",
            "大概需要 3 分钟",
            "我先看看\n<amber-split/>\n再给你总结",
            "```text\n我先看看\n```",
            "<think>还没结束",
            "好",
        )
        for (sample in rejected) {
            assertNull("cleanImmediateAck must reject: $sample", cleanImmediateAck(sample))
        }
    }

    @Test
    fun `ImmediateAckSlot cancels in-flight ack when main prose arrives first`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val published = AtomicReference<EmittedImmediateAck?>(null)
        val generator = ImmediateAckGenerator(
            client = ImmediateAckClient { _, _, _ ->
                started.complete(Unit)
                allowFinish.await()
                "我先帮你查一下"
            },
            timeoutMs = 500L,
            dispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher] ?: kotlinx.coroutines.Dispatchers.Default,
        )
        val slot = ImmediateAckSlot()
        val req = ImmediateAckRequest(
            conversationId = Uuid.random(),
            assistantName = "Amber",
            personaPrompt = "",
            latestUserMessage = "帮我查一下今天的日程",
        )

        slot.beginInitial(this, generator, req) { published.set(it) }
        started.await()

        // Main visible prose arrives before immediate ack completes -> cancels in-flight ack.
        val mainMsg = UIMessage.assistant("你今天下午三点有个会。")
        val result = slot.applyToStreamedMessages(listOf(mainMsg), preExistingAssistantIds = emptySet())
        allowFinish.complete(Unit)
        delay(30)

        assertNull(published.get())
        assertNull(slot.currentEmitted)
        assertEquals(listOf(mainMsg), result)
    }

    @Test
    fun `ack arriving after the first non prose chunk keeps its existing message identity`() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val slot = ImmediateAckSlot()
        val generator = ImmediateAckGenerator(client = ImmediateAckClient { _, _, _ ->
            finish.await()
            "我先查一下"
        })
        val published = CompletableDeferred<EmittedImmediateAck>()
        val request = ImmediateAckRequest(Uuid.random(), "Amber", "", latestUserMessage = "查一下")
        slot.beginInitial(this, generator, request) { published.complete(it) }
        val first = UIMessage.assistant("")
        slot.applyToStreamedMessages(listOf(first), emptySet())
        finish.complete(Unit)
        val ack = kotlinx.coroutines.withTimeout(2000) { published.await() }
        assertEquals(first.id, ack.messageId)
        val body = first.copy(parts = listOf(UIMessagePart.Text("结果")))
        val merged = slot.applyToStreamedMessages(listOf(body), emptySet()).single()
        assertEquals(first.id, merged.id)
        assertTrue(merged.toText().contains("结果"))
    }

    @Test
    fun `ImmediateAckSlot times out cleanly and falls back without emitting bubble`() = runBlocking {
        val published = AtomicReference<EmittedImmediateAck?>(null)
        val generator = ImmediateAckGenerator(
            client = ImmediateAckClient { _, _, _ ->
                delay(200)
                "我先查一下"
            },
            timeoutMs = 30L,
        )
        val slot = ImmediateAckSlot()
        val req = ImmediateAckRequest(
            conversationId = Uuid.random(),
            assistantName = "Amber",
            personaPrompt = "",
            latestUserMessage = "帮我查一下邮件",
        )
        slot.beginInitial(this, generator, req) { published.set(it) }
        delay(100)
        assertNull(published.get())
        assertNull(slot.currentEmitted)
    }

    @Test
    fun `mergingImmediateAck prepends ack into current turn assistant without touching history and stays idempotent`() {
        val ack = "我先看看今天的睡眠和心率"
        val historical = UIMessage.assistant("昨天的历史回复")
        val currentTurn = UIMessage.assistant("昨晚总睡眠 7 小时 32 分。")
        val merged = mergingImmediateAck(ack, into = currentTurn)
        assertEquals("$ack\n\n<amber-split/>\n\n昨晚总睡眠 7 小时 32 分。", merged.toText())
        // Idempotent on subsequent streaming chunks
        assertEquals(merged, mergingImmediateAck(ack, into = merged))
        // Historical message untouched
        assertEquals("昨天的历史回复", historical.toText())
    }

    @Test
    fun `SoulPromptV2Catalog renderOperatingGuide injects host notice when immediate ack bypass is enabled`() {
        val standard = SoulPromptV2Catalog.renderOperatingGuide(hostImmediateAckEnabled = false)
        assertFalse(standard.contains(SoulPromptV2Catalog.IMMEDIATE_ACK_HOST_NOTICE))

        val bypass = SoulPromptV2Catalog.renderOperatingGuide(hostImmediateAckEnabled = true)
        assertTrue(bypass.contains(SoulPromptV2Catalog.IMMEDIATE_ACK_HOST_NOTICE))
        assertTrue(SoulPromptV2Catalog.IMMEDIATE_ACK_CONTRACT.contains("必须只输出 SKIP"))
    }

    @Test
    fun `unmerged provisional ack is returned by clear for retraction and cleared once absorbed`() = runBlocking {
        val generator = ImmediateAckGenerator(client = ImmediateAckClient { _, _, _ -> "我先看看" })
        val request = ImmediateAckRequest(Uuid.random(), "Amber", "", latestUserMessage = "帮我查一下")

        // 1) Main run fails before emitting any assistant message -> clear() returns provisional id to retract.
        val failedSlot = ImmediateAckSlot()
        val failedPublished = CompletableDeferred<EmittedImmediateAck>()
        failedSlot.beginInitial(this, generator, request) { ack ->
            assertTrue(failedSlot.claimProvisionalPublish(ack))
            failedPublished.complete(ack)
        }
        val orphanAck = kotlinx.coroutines.withTimeout(2000) { failedPublished.await() }
        assertEquals(orphanAck.messageId, failedSlot.clear())
        assertNull(failedSlot.clear())

        // 2) Main stream absorbs the provisional ack -> clear() returns null (keep real message).
        val mergedSlot = ImmediateAckSlot()
        val mergedPublished = CompletableDeferred<EmittedImmediateAck>()
        mergedSlot.beginInitial(this, generator, request) { ack ->
            assertTrue(mergedSlot.claimProvisionalPublish(ack))
            mergedPublished.complete(ack)
        }
        val mergedAck = kotlinx.coroutines.withTimeout(2000) { mergedPublished.await() }
        val merged = mergedSlot.applyToStreamedMessages(listOf(UIMessage.assistant("查到了。")), emptySet()).single()
        assertEquals(mergedAck.messageId, merged.id)
        assertNull(mergedSlot.clear())
    }

    @Test
    fun `steer preemption retracts remapped ack id and pre-round steer keeps post-steer reply below steer`() = runBlocking {
        val generator = ImmediateAckGenerator(client = ImmediateAckClient { _, _, _ -> "我先查一下" })
        val request = ImmediateAckRequest(Uuid.random(), "Amber", "", latestUserMessage = "查一下配置")

        // 1) Mid-round steer preemption retracts bound assistant -> remapped ack id is retracted too.
        val u1 = UIMessage.user("查一下配置")
        val u2 = UIMessage.user("算了改查天气")
        val slot1 = ImmediateAckSlot()
        val pub1 = CompletableDeferred<EmittedImmediateAck>()
        slot1.beginInitial(this, generator, request, anchorMessageId = u1.id) { ack ->
            slot1.claimProvisionalPublish(ack)
            pub1.complete(ack)
        }
        val ack1 = kotlinx.coroutines.withTimeout(2000) { pub1.await() }
        val abortedAssistant = UIMessage.assistant("")
        val patched1 = slot1.applyToStreamedChunk(listOf(u1, abortedAssistant), emptySet())
        assertEquals(ack1.messageId, patched1.messages.last().id)

        val retractedPatch = slot1.applyToStreamedChunk(
            messages = listOf(u1, u2),
            preExistingAssistantIds = emptySet(),
            retractedMessageIds = setOf(abortedAssistant.id),
        )
        assertTrue(ack1.messageId in retractedPatch.retractedMessageIds)
        val postSteerAssistant = UIMessage.assistant("今天晴。")
        val afterSteer = slot1.applyToStreamedChunk(listOf(u1, u2, postSteerAssistant), emptySet())
        assertEquals(postSteerAssistant.id, afterSteer.messages.last().id)

        // 2) Pre-round steer lands before any assistant chunk -> post-steer reply does not teleport onto ack id.
        val slot2 = ImmediateAckSlot()
        val pub2 = CompletableDeferred<EmittedImmediateAck>()
        slot2.beginInitial(this, generator, request, anchorMessageId = u1.id) { ack ->
            slot2.claimProvisionalPublish(ack)
            pub2.complete(ack)
        }
        val ack2 = kotlinx.coroutines.withTimeout(2000) { pub2.await() }
        val replyAfterSteer = UIMessage.assistant("今天晴，22度。")
        val patch2 = slot2.applyToStreamedChunk(listOf(u1, u2, replyAfterSteer), emptySet())
        assertEquals(replyAfterSteer.id, patch2.messages.last().id)
        assertFalse(patch2.messages.last().id == ack2.messageId)
        assertEquals("今天晴，22度。", patch2.messages.last().toText())
        assertNull(slot2.clear())
    }
}
