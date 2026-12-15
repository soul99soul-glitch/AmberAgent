package app.amber.core.service

import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.BuiltInTools
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.prompts.SoulPromptV2Catalog
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmediateAckBypassTest {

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
        assertNotNull(SoulPromptV2Catalog.IMMEDIATE_ACK_CONTRACT)
    }
}
