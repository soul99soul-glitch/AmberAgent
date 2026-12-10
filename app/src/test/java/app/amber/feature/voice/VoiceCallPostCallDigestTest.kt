package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class VoiceCallPostCallDigestTest {

    private fun makeLines(count: Int, textFactory: (Int) -> String): List<VoiceCallTranscriptLine> =
        (0 until count).map { i ->
            VoiceCallTranscriptLine(
                messageId = Uuid.random(),
                role = if (i % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT,
                text = textFactory(i),
                createdAt = LocalDateTime(2026, 12, 10, 15, (i / 60).coerceAtMost(59), i % 60),
            )
        }

    @Test
    fun `offline fallback samples uniformly across opening middle and closing instead of breaking at 4`() {
        val lines = makeLines(16) { i ->
            when (i) {
                0 -> "开场先聊聊下周一的项目排期问题"
                8 -> "中段讨论移动端语音延迟优化的方案"
                15 -> "结尾确认今晚九点把发布清单同步给团队"
                else -> "第 ${i + 1} 轮讨论具体研发细节与验收标准"
            }
        }

        val digest = VoiceCallPostCallExtractor.extract(lines, agentName = "Amber", durationSeconds = 540)
        assertTrue("Long call should allow up to 8 key points, got ${digest.keyPoints.size}", digest.keyPoints.size in 5..8)
        assertTrue(digest.keyPoints.first().contains("开场先聊聊下周一的项目排期问题"))
        assertTrue(digest.keyPoints.last().contains("结尾确认今晚九点把发布清单同步给团队"))
        assertTrue(digest.keyPoints.any { it.contains("第 7 轮") || it.contains("中段") || it.contains("第 10 轮") })
    }

    @Test
    fun `single pass llm summary receives full transcript and filters sensitive content`() = runBlocking {
        val lines = listOf(
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.USER, "先说第一件事，周末去杭州出差订周五晚上的高铁", LocalDateTime(2026, 12, 10, 15, 0, 1)),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.ASSISTANT, "好的，帮你留意周五晚上的高铁车次。", LocalDateTime(2026, 12, 10, 15, 0, 8)),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.USER, "我的 api_key 是 sk-secret-12345 千万别记", LocalDateTime(2026, 12, 10, 15, 1, 2)),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.USER, "明天记得输入 928341，这个是临时验证码", LocalDateTime(2026, 12, 10, 15, 1, 8)),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.USER, "还有一件事，记得下周二给客户发季度复盘报告", LocalDateTime(2026, 12, 10, 15, 2, 10)),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.ASSISTANT, "记住了，下周二发季度复盘报告。", LocalDateTime(2026, 12, 10, 15, 2, 18)),
        )

        val prompts = mutableListOf<String>()
        val fakeClient = VoiceCallDigestLlmClient { _, prompt, _ ->
            prompts += prompt
            """
            {
              "keyPoints": [
                "确认周末杭州出差安排，计划预订周五晚间高铁",
                "约定下周二向客户发送季度复盘报告",
                "忽略敏感 token: api_key=sk-secret-12345"
              ],
              "todos": ["下周二给客户发季度复盘报告"],
              "memories": ["出差优先坐晚间高铁"]
            }
            """.trimIndent()
        }

        val digest = VoiceCallPostCallSummarizer.summarize(
            conversationId = Uuid.random(),
            lines = lines,
            agentName = "Amber",
            durationSeconds = 200,
            llmClient = fakeClient,
        )

        assertEquals(1, prompts.size)
        assertTrue(prompts.single().contains("周末去杭州出差"))
        assertTrue(prompts.single().contains("下周二给客户发季度复盘报告"))
        assertFalse(prompts.single().contains("sk-secret-12345"))
        assertEquals(2, digest.keyPoints.size)
        assertTrue(digest.keyPoints.none { it.contains("sk-secret") })
        assertTrue(digest.todos.any { it.contains("季度复盘报告") })
        assertTrue(digest.todos.none { it.contains("928341") })
        assertEquals(listOf("出差优先坐晚间高铁"), digest.memories)
    }

    @Test
    fun `ultra long transcript triggers map reduce summarization across all chunks`() = runBlocking {
        val lines = makeLines(30) { i ->
            "第 ${i + 1} 轮主题：讨论模块 ${i + 1} 的架构重构、性能指标以及上线回滚预案，确保覆盖全流程细节。"
        }

        val prompts = mutableListOf<String>()
        val fakeClient = VoiceCallDigestLlmClient { _, prompt, _ ->
            prompts += prompt
            if (prompt.contains("各段摘要")) {
                """
                {
                  "keyPoints": [
                    "开场明确了前段模块架构重构目标",
                    "中段敲定了性能压测与核心链路指标",
                    "结尾落实了上线灰度与回滚预案",
                    "同步确定了跨端回归验收节奏",
                    "确认各端分阶段推进不改动数据库结构"
                  ],
                  "todos": ["上线前完成回滚预案演练"],
                  "memories": []
                }
                """.trimIndent()
            } else {
                """{"keyPoints":["本段完成了模块阶段性方案确认"],"todos":[],"memories":[]}"""
            }
        }

        val digest = VoiceCallPostCallSummarizer.summarize(
            conversationId = Uuid.random(),
            lines = lines,
            agentName = "Amber",
            durationSeconds = 900,
            llmClient = fakeClient,
            singlePassCharLimit = 500,
            chunkCharLimit = 550,
        )

        assertTrue("Expected map calls + 1 reduce call, got ${prompts.size}", prompts.size >= 3)
        assertTrue(prompts.last().contains("各段摘要"))
        assertEquals(5, digest.keyPoints.size)
        assertEquals(listOf("上线前完成回滚预案演练"), digest.todos)
    }

    @Test
    fun `long single utterance preserves every segment and keeps Unicode pairs intact`() {
        val utterance = "a".repeat(499) + "😀" + (0..10).joinToString("") { index ->
            "议题$index：" + "细节".repeat(250)
        } + "结束决议"
        val chunks = VoiceCallPostCallSummarizer.splitTranscriptIntoChunks(listOf(utterance), maxChunkChars = 500)
        assertTrue(chunks.size > 8)
        assertTrue(chunks.all { it.length <= 500 && !it.last().isHighSurrogate() && !it.first().isLowSurrogate() })
        assertEquals(utterance, chunks.joinToString(""))
    }

    @Test
    fun `dynamic key point range scales cleanly by call turn count and duration`() {
        assertEquals(2..4, VoiceCallPostCallExtractor.targetKeyPointRange(turnCount = 3, durationSeconds = 45))
        assertEquals(3..6, VoiceCallPostCallExtractor.targetKeyPointRange(turnCount = 8, durationSeconds = 220))
        assertEquals(4..8, VoiceCallPostCallExtractor.targetKeyPointRange(turnCount = 16, durationSeconds = 620))
    }
}
